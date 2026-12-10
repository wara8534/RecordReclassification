package kr.records.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static kr.records.ai.AiReviewModels.*;
import static kr.records.ai.PatternSensitiveDataScreen.maskForTraining;

@Service
@ConditionalOnProperty(name = "recordon.ai.enabled", havingValue = "true")
class FeedbackTraining {
    private static final Logger LOG = LoggerFactory.getLogger(FeedbackTraining.class);
    private static final int GPU_BUSY = 75;
    private static final Duration GPU_RETRY = Duration.ofMinutes(2);
    private static final Duration ERROR_RETRY = Duration.ofMinutes(5);
    private final ObjectMapper json;
    private final Path root, cases, python, base, script;
    private final Duration quietPeriod;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "recordon-feedback-training");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Instant nextAttempt = Instant.EPOCH;
    private volatile Stage stage = Stage.IDLE;
    private long changes;

    enum Stage { IDLE, QUEUED, WAITING_GPU, RUNNING, READY, SETUP_REQUIRED, FAILED }
    enum Change { SAVED, UNCHANGED, REMOVED, MISSING_SOURCE }
    record Target(Recommendation recommendation, List<Integer> criterionNumbers, String rationale) {}
    record Example(int schemaVersion, String id, String groupId, String system, ModelUserInput user, Target target) {}
    record Latest(String revision, String adapter) {}
    record TrainingStatus(Stage stage, int cases, String latestAdapter) {}

    FeedbackTraining(ObjectMapper json,
                     @Value("${recordon.training.root}") Path root,
                     @Value("${recordon.training.python}") Path python,
                     @Value("${recordon.training.base}") Path base,
                     @Value("${recordon.training.script}") Path script,
                     @Value("${recordon.training.quiet-seconds}") long quietSeconds) {
        this.json = json;
        this.root = root.toAbsolutePath().normalize();
        this.cases = this.root.resolve("cases");
        this.python = python.toAbsolutePath().normalize();
        this.base = base.toAbsolutePath().normalize();
        this.script = script.toAbsolutePath().normalize();
        this.quietPeriod = Duration.ofSeconds(Math.max(0, quietSeconds));
    }

    @PostConstruct
    void start() {
        worker.scheduleWithFixedDelay(this::runPending, 0, 5, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    synchronized Change save(String id, String groupId, String system, ModelUserInput captured, ModelUserInput fallback,
                             Target target) throws IOException {
        Path destination = casePath(id);
        Example previous = Files.isRegularFile(destination) ? json.readValue(destination.toFile(), Example.class) : null;
        ModelUserInput user = captured != null ? captured : previous == null ? fallback : previous.user();
        if (user == null) return Change.MISSING_SOURCE;

        ModelUserInput masked = maskInput(user);
        var sanitizedTarget = new Target(target.recommendation(), target.criterionNumbers(), maskForTraining(target.rationale()));
        var example = new Example(1, id, groupId, system, masked, sanitizedTarget);
        if (example.equals(previous)) return Change.UNCHANGED;
        Files.createDirectories(cases);
        replace(destination, json.writeValueAsBytes(example));
        enqueue();
        return Change.SAVED;
    }

    synchronized Change remove(String id) throws IOException {
        if (!Files.deleteIfExists(casePath(id))) return Change.UNCHANGED;
        enqueue();
        return Change.REMOVED;
    }

    TrainingStatus status() throws IOException {
        Latest latest = latest();
        return new TrainingStatus(stage, caseFiles().size(), latest == null ? null : latest.adapter());
    }

    private Path casePath(String id) {
        return cases.resolve(id + ".json");
    }

    private void enqueue() {
        changes++;
        nextAttempt = Instant.now().plus(quietPeriod);
        if (stage != Stage.RUNNING) stage = Stage.QUEUED;
    }

    private Latest latest() throws IOException {
        Path pointer = root.resolve("latest.json");
        return Files.isRegularFile(pointer) ? json.readValue(pointer.toFile(), Latest.class) : null;
    }

    private List<Path> caseFiles() throws IOException {
        if (!Files.isDirectory(cases)) return List.of();
        try (var paths = Files.list(cases)) {
            return paths.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList();
        }
    }

    private void runPending() {
        if (Instant.now().isBefore(nextAttempt)) return;
        try {
            if (!Files.isDirectory(cases) || caseFiles().isEmpty()) {
                stage = Stage.IDLE;
                return;
            }
            try (var channel = FileChannel.open(root.resolve("worker.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock != null) trainSnapshot();
            } catch (OverlappingFileLockException e) {
                // A second app instance sharing this directory is handling the queue.
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.warn("RecordOn could not run automatic feedback training ({})", e.getClass().getSimpleName());
            delay(Stage.FAILED, ERROR_RETRY);
        }
    }

    private void trainSnapshot() throws IOException, InterruptedException {
        Path dataset = Files.createTempFile(root, "feedback-", ".jsonl");
        try {
            String revision;
            long capturedChanges;
            synchronized (this) {
                revision = snapshot(dataset);
                capturedChanges = changes;
            }
            if (revision == null) {
                stage = Stage.IDLE;
                return;
            }
            Latest latest = latest();
            if (latest != null && latest.revision().equals(revision)) {
                stage = Stage.READY;
                return;
            }
            if (!Files.isRegularFile(python) || !Files.isRegularFile(script) || !Files.isRegularFile(base.resolve("config.json"))) {
                delay(Stage.SETUP_REQUIRED, GPU_RETRY);
                return;
            }
            runTrainer(dataset, revision, capturedChanges);
        } finally {
            Files.deleteIfExists(dataset);
        }
    }

    private String snapshot(Path dataset) throws IOException {
        var digest = sha256();
        var paths = caseFiles();
        if (paths.isEmpty()) return null;
        try (OutputStream output = Files.newOutputStream(dataset)) {
            for (Path path : paths) {
                if (!Files.isRegularFile(path)) continue;
                byte[] bytes = Files.readAllBytes(path);
                output.write(bytes);
                output.write('\n');
                digest.update(bytes);
                digest.update((byte) '\n');
            }
        }
        return Files.size(dataset) == 0 ? null : HexFormat.of().formatHex(digest.digest());
    }

    private void runTrainer(Path dataset, String revision, long capturedChanges) throws IOException, InterruptedException {
        Path runs = Files.createDirectories(root.resolve("runs"));
        Path adapter = runs.resolve(UUID.randomUUID().toString());
        stage = Stage.RUNNING;
        var process = new ProcessBuilder(python.toString(), "-u", script.toString(), "--base", base.toString(),
            "--output", adapter.toString(), "--feedback", dataset.toString(), "--automatic", "--epochs", "1")
            .redirectErrorStream(true).redirectOutput(root.resolve("training.log").toFile()).start();
        int exit;
        try {
            exit = process.waitFor();
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw e;
        }
        if (exit == GPU_BUSY) {
            delay(Stage.WAITING_GPU, GPU_RETRY);
        } else if (exit != 0 || !Files.isRegularFile(adapter.resolve("evaluation.json"))
                || !Files.isRegularFile(adapter.resolve("adapter_model.safetensors"))) {
            delay(Stage.FAILED, ERROR_RETRY);
        } else {
            var latest = new Latest(revision, root.relativize(adapter).toString().replace('\\', '/'));
            replace(root.resolve("latest.json"), json.writeValueAsBytes(latest));
            synchronized (this) {
                stage = changes == capturedChanges ? Stage.READY : Stage.QUEUED;
            }
        }
    }

    private void delay(Stage newStage, Duration duration) {
        stage = newStage;
        nextAttempt = Instant.now().plus(duration);
    }

    private static void replace(Path path, byte[] contents) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".save-", ".tmp");
        try {
            Files.write(temporary, contents);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ModelUserInput maskInput(ModelUserInput user) {
        var input = user.input();
        var meta = input.metadata();
        var metadata = new Metadata(maskNullable(meta.title()), maskNullable(meta.department()), maskNullable(meta.year()),
            maskNullable(meta.category()), maskNullable(meta.keywords()), maskNullable(meta.originalStatus()), meta.sourceType());
        var evidence = input.evidence().stream().map(item -> new MaskedEvidence(item.id(), maskForTraining(item.text()))).toList();
        var parts = input.partReviews().stream().map(item -> new Proposal(item.recommendation(), item.criterionNumbers(),
            item.evidenceIds(), maskForTraining(item.rationale()))).toList();
        return new ModelUserInput(user.policySource(), user.policyVersion(), user.reviewDate(), new ReviewInput(metadata, evidence,
            input.signals(), input.stage(), input.partNumber(), input.totalParts(), parts));
    }

    private static String maskNullable(String value) {
        return value == null ? "" : maskForTraining(value);
    }
}
