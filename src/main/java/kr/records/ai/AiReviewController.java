package kr.records.ai;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import kr.records.ClassificationService;
import kr.records.Models.RecordItem;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;

import static kr.records.ai.AiReviewModels.*;

@RestController
@RequestMapping("/api/records/ai")
class AiReviewController {
    private static final int MAX_ATTACHMENTS = 20;
    private static final long MAX_ATTACHMENT_SIZE = 25L * 1024 * 1024;
    private static final long MAX_TOTAL_ATTACHMENT_SIZE = 100L * 1024 * 1024;
    private static final Map<String, AttachmentType> TYPES = Map.ofEntries(
        Map.entry("pdf", AttachmentType.PDF),
        Map.entry("png", AttachmentType.IMAGE), Map.entry("jpg", AttachmentType.IMAGE), Map.entry("jpeg", AttachmentType.IMAGE),
        Map.entry("wav", AttachmentType.AUDIO), Map.entry("mp3", AttachmentType.AUDIO), Map.entry("m4a", AttachmentType.AUDIO),
        Map.entry("flac", AttachmentType.AUDIO), Map.entry("mp4", AttachmentType.VIDEO), Map.entry("mov", AttachmentType.VIDEO),
        Map.entry("mkv", AttachmentType.VIDEO), Map.entry("webm", AttachmentType.VIDEO));

    private final ClassificationService classification;
    private final AiReviewPipeline pipeline;
    private final FeedbackTraining training;
    private final Semaphore slot = new Semaphore(1);

    AiReviewController(ClassificationService classification, ObjectProvider<AiReviewPipeline> configuredPipeline,
                       ObjectProvider<FeedbackTraining> configuredTraining) {
        this.classification = classification;
        this.pipeline = configuredPipeline.getIfAvailable();
        this.training = configuredTraining.getIfAvailable();
    }

    @GetMapping("/status")
    Map<String, Boolean> status() { return Map.of("enabled", pipeline != null); }

    record FeedbackRequest(@NotNull @Pattern(regexp = "[a-f0-9]{64}") String id,
                           @NotNull @Pattern(regexp = "[a-f0-9]{64}") String groupId,
                           @NotNull @Valid RecordItem record, ModelUserInput capturedInput, boolean requiresAttachments) {}

    @GetMapping("/training/status")
    FeedbackTraining.TrainingStatus trainingStatus() throws IOException {
        if (training == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return training.status();
    }

    @PostMapping("/training/feedback")
    Map<String, FeedbackTraining.Change> feedback(@Valid @RequestBody FeedbackRequest feedback) throws IOException {
        if (training == null || pipeline == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        RecordItem record = feedback.record();
        if (!record.reviewed()) return Map.of("change", training.remove(feedback.id()));
        Recommendation label = switch (record.decision()) {
            case "공개" -> Recommendation.PUBLIC;
            case "부분공개" -> Recommendation.PARTIAL;
            case "비공개" -> Recommendation.PRIVATE;
            default -> throw new IllegalArgumentException("학습에 쓰려면 공개구분을 확정해 주세요.");
        };
        List<Integer> criteria = label == Recommendation.PUBLIC ? List.of() : record.nonDisclosureGrades().stream().distinct().sorted().toList();
        if ((label != Recommendation.PUBLIC && criteria.isEmpty()) || record.reason().isBlank()) {
            throw new IllegalArgumentException("학습에 쓰려면 판단근거와 적용한 비공개호수를 입력해 주세요.");
        }
        var policy = classification.policy();
        var context = pipeline.policyContext(policy);
        var captured = feedback.capturedInput();
        if (captured != null) validateCapturedInput(captured, context);
        var fallback = captured == null && !feedback.requiresAttachments() ? pipeline.manualTrainingInput(record, policy) : null;
        var target = new FeedbackTraining.Target(label, criteria, record.reason().trim());
        return Map.of("change", training.save(feedback.id(), feedback.groupId(), LocalInference.systemPrompt(context),
            captured, fallback, target));
    }

    private void validateCapturedInput(ModelUserInput captured, PolicyContext policy) {
        var input = captured.input();
        boolean validDate = false;
        try {
            validDate = captured.reviewDate() != null && !LocalDate.parse(captured.reviewDate()).isAfter(policy.reviewDate());
        } catch (DateTimeParseException e) {
            // Reject malformed review dates before writing feedback.
        }
        if (!validDate || !Objects.equals(captured.policySource(), policy.source()) || !Objects.equals(captured.policyVersion(), policy.version())
            || input == null || input.metadata() == null || input.evidence() == null || input.partReviews() == null || input.signals() == null) {
            throw new IllegalArgumentException("학습할 검토 입력을 확인할 수 없습니다. AI 검토를 다시 실행해 주세요.");
        }
        boolean whole = input.stage() == ReviewStage.WHOLE && input.partReviews().isEmpty()
            && !input.evidence().isEmpty() && input.evidence().size() <= AiReviewPipeline.PART_SEGMENTS
            && input.evidence().stream().allMatch(item -> item != null && item.id() != null && item.text() != null && !item.text().isBlank())
            && input.evidence().stream().mapToLong(item -> item.text().length()).sum() <= AiReviewPipeline.PART_CHARS;
        boolean synthesis = input.stage() == ReviewStage.SYNTHESIS && input.evidence().isEmpty()
            && input.partReviews().size() >= 2 && input.partReviews().size() <= AiReviewPipeline.MAX_PARTS
            && input.partReviews().stream().allMatch(part -> part != null && part.rationale() != null && !part.rationale().isBlank()
                    && part.rationale().length() <= AiReviewPipeline.PART_RATIONALE_LENGTH
                    && part.evidenceIds() != null && part.criterionNumbers() != null && part.recommendation() != null);
        if (!whole && !synthesis) throw new IllegalArgumentException("학습할 전체 또는 종합 검토 입력을 확인할 수 없습니다.");
    }

    @PostMapping(value = "/review", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ReviewResult review(@Valid @RequestPart("record") RecordItem record,
                        @RequestParam(name = "completeRecord", defaultValue = "false") boolean completeRecord,
                        @RequestParam(name = "captureTraining", defaultValue = "false") boolean captureTraining,
                        @RequestPart(name = "attachments", required = false) List<MultipartFile> uploads) throws IOException {
        if (pipeline == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var policy = classification.policy();
        if (record.reviewed()) return pipeline.review(record, List.of(), policy);
        if (!completeRecord) return new ReviewResult(Status.SOURCE_INCOMPLETE, policy.version(), null, List.of(), null);
        List<MultipartFile> files = uploads == null ? List.of() : uploads;
        if (files.size() > MAX_ATTACHMENTS || files.stream().mapToLong(MultipartFile::getSize).sum() > MAX_TOTAL_ATTACHMENT_SIZE
            || files.stream().anyMatch(file -> file.isEmpty() || file.getSize() > MAX_ATTACHMENT_SIZE)) {
            throw new IllegalArgumentException("기록물당 첨부 20개, 파일당 25MB, 전체 100MB까지 올릴 수 있습니다. 빈 파일도 확인해 주세요.");
        }
        List<AttachmentType> types = files.stream().map(this::type).toList();
        if (!slot.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        List<Path> temporaryFiles = new ArrayList<>();
        try {
            List<Attachment> attachments = new ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                Path temporary = Files.createTempFile("record-on-review-", ".upload");
                temporaryFiles.add(temporary);
                files.get(i).transferTo(temporary);
                attachments.add(new Attachment("attachment-" + (i + 1), types.get(i), temporary));
            }
            return pipeline.review(record, attachments, policy, captureTraining);
        } finally {
            try {
                for (Path temporary : temporaryFiles) Files.deleteIfExists(temporary);
            } finally {
                slot.release();
            }
        }
    }

    private AttachmentType type(MultipartFile file) {
        String name = file.getOriginalFilename();
        int dot = name == null ? -1 : name.lastIndexOf('.');
        AttachmentType type = dot < 0 ? null : TYPES.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (type == null) throw new IllegalArgumentException("지원하는 PDF, 이미지, 음성 또는 영상 파일을 첨부해 주세요.");
        return type;
    }
}
