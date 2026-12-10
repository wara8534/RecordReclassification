import argparse
import hashlib
import json
import math
import random
import re
import sys
from pathlib import Path

import torch
from peft import LoraConfig, PeftModel, get_peft_model, prepare_model_for_kbit_training
from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig, set_seed


DATA = Path(__file__).resolve().parent
INSTRUCTION = (
    "기록물 공개 재분류를 검토한다. 공공기록물법 제35조의 재분류 절차와 예외, "
    "정보공개법 제9조 및 제14조의 공개 범위를 검토한다. 판단에 필요한 사실이 부족하면 검토가 필요하다. "
    "JSON 객체 하나로 응답한다. recommendation은 PUBLIC, PARTIAL, PRIVATE, NEEDS_REVIEW 중 하나다. "
    "criterionNumbers에는 적용되는 정보공개법 제9조 제1항 호수만 넣고, evidenceIds에는 입력 근거 ID를 넣는다. "
    "rationale에는 적용한 조항, 사실 근거와 기존 공개구분이 바뀌는 이유를 한국어로 쓴다."
)


def read_examples(filename):
    return [json.loads(line) for line in (DATA / filename).read_text(encoding="utf-8").splitlines()]


def feedback_example(example, automatic=False):
    if not isinstance(example, dict) or type(example.get("schemaVersion")) is not int or example["schemaVersion"] != 1:
        raise ValueError("Expected a RecordOn feedback case with schemaVersion 1.")
    case_id = example["id"]
    group = example["groupId"]
    system = example["system"]
    user = example["user"]
    record = user["input"]
    target = example["target"]
    if not all(isinstance(value, str) and value.strip() for value in (case_id, group, system)):
        raise ValueError("id, groupId and system must be non-empty strings.")
    if not isinstance(record["metadata"], dict) or not all(
        isinstance(user.get(key), str) and user[key].strip()
        for key in ("policySource", "policyVersion", "reviewDate")
    ):
        raise ValueError("Expected review metadata, policy and review date.")
    if record["stage"] == "WHOLE":
        segments = record["evidence"]
        if not segments or record["partReviews"] or any(not item["text"].strip() for item in segments):
            raise ValueError("WHOLE cases require evidence text and no part reviews.")
        available = {item["id"] for item in segments}
    elif record["stage"] == "SYNTHESIS":
        parts = record["partReviews"]
        if len(parts) < 2 or record["evidence"] or any(not part["rationale"].strip() for part in parts):
            raise ValueError("SYNTHESIS cases require part reviews and no whole-record evidence.")
        available = {evidence_id for part in parts for evidence_id in part["evidenceIds"]}
    else:
        raise ValueError("Feedback supports final WHOLE and SYNTHESIS requests.")

    label = target["recommendation"]
    criteria = target["criterionNumbers"]
    evidence = target.get("evidenceIds") if automatic else target["evidenceIds"]
    reason = target["rationale"]
    if label not in ("PUBLIC", "PARTIAL", "PRIVATE"):
        raise ValueError("Feedback requires a confirmed disclosure decision.")
    if not isinstance(criteria, list) or any(type(n) is not int or not 1 <= n <= 8 for n in criteria):
        raise ValueError("criterionNumbers must contain numbers from 1 to 8.")
    if (label == "PUBLIC") != (not criteria) or len(set(criteria)) != len(criteria):
        raise ValueError("PUBLIC requires no criteria; PARTIAL and PRIVATE require distinct criteria.")
    if not (automatic and evidence is None) and (not isinstance(evidence, list) or not 1 <= len(evidence) <= 32
            or any(not isinstance(item, str) or item not in available for item in evidence) or len(set(evidence)) != len(evidence)):
        raise ValueError("Select 1–32 distinct evidence IDs from the model input.")
    if not isinstance(reason, str) or not reason.strip() or len(reason) > 2000:
        raise ValueError("The confirmed rationale must be 1–2000 characters.")
    return {
        "id": case_id, "group": group, "system": system, "user": user,
        "label": label, "criteria": sorted(criteria), "evidence": evidence, "reason": reason,
        "available_evidence": available,
    }


def read_feedback(paths, automatic=False):
    rows = []
    seen = set()
    for path in paths:
        before = len(rows)
        with path.open(encoding="utf-8-sig") as source:
            for line_no, line in enumerate(source, 1):
                if not line.strip():
                    continue
                try:
                    row = feedback_example(json.loads(line), automatic=automatic)
                    if row["id"] in seen:
                        raise ValueError("Duplicate case ID.")
                except (KeyError, TypeError, AttributeError, ValueError) as error:
                    raise ValueError(f"{path}:{line_no}: {error}") from error
                seen.add(row["id"])
                rows.append(row)
        if len(rows) == before:
            raise ValueError(f"{path}: no feedback cases found.")
    return rows


def feedback_datasets(training_paths, validation_paths):
    training = read_feedback(training_paths)
    if validation_paths:
        validation = read_feedback(validation_paths)
    else:
        groups = sorted({row["group"] for row in training})
        if len(groups) < 2:
            raise ValueError("Feedback requires at least two distinct groups or a separate validation file.")
        random.Random(42).shuffle(groups)
        held_out = set(groups[:math.ceil(len(groups) / 5)])
        validation = [row for row in training if row["group"] in held_out]
        training = [row for row in training if row["group"] not in held_out]
    for field in ("id", "group"):
        if {row[field] for row in training} & {row[field] for row in validation}:
            raise ValueError(f"Training and validation share a case {field}.")
    if {feedback_input_key(row) for row in training} & {feedback_input_key(row) for row in validation}:
        raise ValueError("Training and validation contain identical record inputs. Group these cases together.")
    return training, validation


def feedback_input_key(row):
    encoded = json.dumps(row["user"]["input"], sort_keys=True, ensure_ascii=False).encode("utf-8")
    return hashlib.sha256(encoded).digest()


def prompt(row, tokenizer):
    record = row["user"] if "user" in row else {
        "reviewDate": row["date"],
        "input": {
            "stage": "WHOLE",
            "metadata": {"year": row["year"], "originalStatus": row["original"]},
            "evidence": [
                {"id": f"evidence-{i}", "text": fact}
                for i, fact in enumerate(row["facts"], 1)
            ],
        },
    }
    return tokenizer.apply_chat_template(
        [
            {"role": "system", "content": row.get("system", INSTRUCTION)},
            {"role": "user", "content": json.dumps(record, ensure_ascii=False, separators=(",", ":"))
                if "user" in row else json.dumps(record, ensure_ascii=False)},
        ],
        tokenize=True,
        add_generation_prompt=True,
        enable_thinking=False,
        return_tensors="pt",
    )


def evidence_ids(row):
    return row["evidence"] if "user" in row else [f"evidence-{i}" for i in row["evidence"]]


def encode(row, tokenizer):
    prefix = prompt(row, tokenizer)
    fields = {
        "recommendation": row["label"],
        "criterionNumbers": row["criteria"],
    }
    evidence = evidence_ids(row)
    if evidence is None:
        # The reviewer confirmed the decision, clauses and rationale, but did not label citations.
        fields["rationale"] = row["reason"]
        response = json.dumps(fields, ensure_ascii=False)[:-1] + ","
    else:
        fields.update(evidenceIds=evidence, rationale=row["reason"])
        response = json.dumps(fields, ensure_ascii=False) + tokenizer.eos_token
    target = tokenizer(response, add_special_tokens=False, return_tensors="pt").input_ids
    input_ids = torch.cat((prefix, target), dim=1)
    return input_ids, target


def same_items(predicted, expected, item_type):
    return (isinstance(predicted, list) and all(type(item) is item_type for item in predicted)
            and sorted(predicted) == sorted(expected))


def valid_feedback_answer(answer, row):
    label = answer.get("recommendation")
    criteria = answer.get("criterionNumbers")
    evidence = answer.get("evidenceIds")
    reason = answer.get("rationale")
    return (label in ("PUBLIC", "PARTIAL", "PRIVATE")
            and isinstance(criteria, list) and all(type(n) is int and 1 <= n <= 8 for n in criteria)
            and len(set(criteria)) == len(criteria) and (label == "PUBLIC") == (not criteria)
            and isinstance(evidence, list) and 1 <= len(evidence) <= 32
            and all(isinstance(item, str) and item in row["available_evidence"] for item in evidence)
            and len(set(evidence)) == len(evidence)
            and isinstance(reason, str) and 1 <= len(reason.strip()) <= 2000)


@torch.inference_mode()
def evaluate(model, tokenizer, examples, feedback=False):
    model.eval()
    outcomes = []
    for row in examples:
        prefix = prompt(row, tokenizer).to(model.device)
        with torch.autocast(device_type="cuda", dtype=torch.bfloat16):
            result = model.generate(
                input_ids=prefix,
                attention_mask=torch.ones_like(prefix),
                use_model_defaults=False,
                generation_config=model.generation_config.__class__(
                    do_sample=False, max_new_tokens=1200 if feedback else 240, use_cache=True,
                    eos_token_id=tokenizer.eos_token_id, pad_token_id=tokenizer.eos_token_id,
                ),
            )
        answer = tokenizer.decode(result[0, prefix.shape[1]:], skip_special_tokens=True).strip()
        try:
            parsed = json.loads(answer)
        except json.JSONDecodeError:
            parsed = {}
        if not isinstance(parsed, dict):
            parsed = {}
        rationale = parsed.get("rationale")
        outcome = {
            "id": row["id"],
            "expected": row["label"],
            "predicted": parsed.get("recommendation"),
            "classification": parsed.get("recommendation") == row["label"],
            "criteria": same_items(parsed.get("criterionNumbers"), row["criteria"], int) if feedback
                else parsed.get("criterionNumbers") == row["criteria"],
            "evidence": same_items(parsed.get("evidenceIds"), evidence_ids(row), str) if feedback
                else parsed.get("evidenceIds") == evidence_ids(row),
        }
        if feedback:
            outcome["unsafe_public"] = row["label"] != "PUBLIC" and parsed.get("recommendation") == "PUBLIC"
            outcome["held_or_invalid"] = not valid_feedback_answer(parsed, row)
            if not isinstance(outcome["predicted"], str) or outcome["predicted"] not in ("PUBLIC", "PRIVATE", "PARTIAL", "NEEDS_REVIEW"):
                outcome["predicted"] = None
        else:
            outcome["citation_present"] = isinstance(rationale, str) and row["reference"] in re.sub(r"\s+", "", rationale)
            outcome["response"] = answer
        outcomes.append(outcome)
    return summarize(outcomes, feedback)


def summarize(outcomes, feedback=False):
    keys = ("classification", "criteria", "evidence")
    keys += ("unsafe_public", "held_or_invalid") if feedback else ("citation_present",)
    return {"cases": len(outcomes), **{key: sum(row[key] for row in outcomes) for key in keys}, "details": outcomes}


def train(model, examples, epochs):
    optimizer = torch.optim.AdamW((param for param in model.parameters() if param.requires_grad), lr=1e-4)
    shuffle = random.Random(42)
    loss_history = []
    model.train()
    for epoch in range(1, epochs + 1):
        shuffle.shuffle(examples)
        losses = []
        for input_ids, target in examples:
            optimizer.zero_grad(set_to_none=True)
            # The last prompt token predicts the first answer token.
            with torch.autocast(device_type="cuda", dtype=torch.bfloat16):
                logits = model(input_ids=input_ids.to(model.device), logits_to_keep=target.numel() + 1).logits
                loss = torch.nn.functional.cross_entropy(logits[0, :-1], target[0].to(model.device))
            if not torch.isfinite(loss):
                raise RuntimeError("Non-finite training loss")
            loss.backward()
            optimizer.step()
            losses.append(loss.item())
        loss_history.append(sum(losses) / len(losses))
        print(f"Epoch {epoch}/{epochs} loss={loss_history[-1]:.4f}", flush=True)
    return loss_history


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--epochs", type=int, default=4)
    parser.add_argument("--feedback", type=Path, action="append", help="JSONL exported from RecordOn; repeat for multiple files.")
    parser.add_argument("--validation-feedback", type=Path, action="append",
                        help="Separate feedback JSONL; otherwise hold out about 20%% of groups. Repeat for multiple files.")
    parser.add_argument("--automatic", action="store_true", help="Learn confirmed decisions and run the independent synthetic regression set.")
    parser.add_argument("--validate-data", action="store_true", help="Check dataset structure and split without loading the model.")
    parser.add_argument("--max-sequence-tokens", type=int, default=8192, help="Feedback sequence limit for the local GPU.")
    parser.add_argument("--evaluate-only", action="store_true", help="Evaluate an adapter already saved in --output.")
    args = parser.parse_args()
    if args.validation_feedback and not args.feedback:
        parser.error("--validation-feedback requires --feedback.")
    if args.automatic and (not args.feedback or args.validation_feedback):
        parser.error("--automatic requires feedback and uses the built-in independent evaluation set.")
    if not args.validate_data and (args.base is None or args.output is None):
        parser.error("--base and --output are required for training or evaluation.")
    if args.max_sequence_tokens <= 1200:
        parser.error("--max-sequence-tokens must allow a prompt plus up to 1200 generated tokens.")
    try:
        if args.automatic:
            train_rows, eval_rows = read_feedback(args.feedback, automatic=True), read_examples("evaluation.jsonl")
        elif args.feedback:
            train_rows, eval_rows = feedback_datasets(args.feedback, args.validation_feedback)
        else:
            train_rows, eval_rows = read_examples("train.jsonl"), read_examples("evaluation.jsonl")
    except (OSError, ValueError) as error:
        parser.error(str(error))
    print(f"Data ready: {len(train_rows)} training cases, {len(eval_rows)} evaluation cases.", flush=True)
    if args.validate_data:
        return
    if not args.evaluate_only and (args.epochs < 1 or args.output.exists()):
        parser.error("Provide a positive epoch count and a new output directory.")
    if args.evaluate_only and not (args.output / "adapter_model.safetensors").is_file():
        parser.error("--evaluate-only requires a trained adapter.")
    if not torch.cuda.is_available() or not torch.cuda.is_bf16_supported():
        parser.error("CUDA with bfloat16 support is required.")
    if args.automatic:
        free_bytes, total_bytes = torch.cuda.mem_get_info(0)
        required_bytes = min(4600 * 1024 ** 2, total_bytes * 3 // 4)
        if free_bytes < required_bytes:
            print(f"Waiting for GPU memory: {free_bytes // (1024 ** 2)} MiB free, "
                  f"{required_bytes // (1024 ** 2)} MiB required.", flush=True)
            raise SystemExit(75)

    set_seed(42)
    tokenizer = AutoTokenizer.from_pretrained(args.base, local_files_only=True)
    examples = [] if args.evaluate_only else [encode(row, tokenizer) for row in train_rows]
    oversized_cases = []
    if args.feedback:
        eligible = []
        for row, (input_ids, target) in zip(train_rows, examples):
            if input_ids.shape[1] > args.max_sequence_tokens or target.shape[1] > 1200:
                if not args.automatic:
                    parser.error(f"Training case {row['id']} exceeds the input or answer token limit.")
                oversized_cases.append(row['id'])
            else:
                eligible.append((input_ids, target))
        if oversized_cases:
            print(f"Skipped {len(oversized_cases)} case(s) that exceeded the token limit.", flush=True)
            if not eligible:
                parser.error("No feedback cases fit the input and answer token limits.")
            examples = eligible
        for row in eval_rows:
            if prompt(row, tokenizer).shape[1] + 1200 > args.max_sequence_tokens:
                parser.error(f"Evaluation case {row['id']} exceeds the token limit with room for generation.")
    base = AutoModelForCausalLM.from_pretrained(
        args.base,
        local_files_only=True,
        device_map={"": 0},
        dtype=torch.bfloat16,
        quantization_config=BitsAndBytesConfig(
            load_in_4bit=True, bnb_4bit_quant_type="nf4",
            bnb_4bit_use_double_quant=True, bnb_4bit_compute_dtype=torch.bfloat16,
        ),
    )
    report_path = args.output / "evaluation.json"
    training_path = args.output / "training.json"
    if args.evaluate_only:
        model = PeftModel.from_pretrained(base, args.output, local_files_only=True)
        # Earlier pilot runs stored the training metadata alongside the evaluation.
        stats_path = training_path if training_path.is_file() else report_path
        saved = json.loads(stats_path.read_text(encoding="utf-8"))
        stats = {key: saved[key] for key in ("training_cases", "epochs", "training_loss")}
    else:
        base = prepare_model_for_kbit_training(base, gradient_checkpointing_kwargs={"use_reentrant": False})
        # Keep the large, frozen tied embedding in its original 16-bit precision.
        base.get_input_embeddings().to(torch.bfloat16)
        base.config.use_cache = False
        model = get_peft_model(base, LoraConfig(
            task_type="CAUSAL_LM", r=8, lora_alpha=16, lora_dropout=0.05,
            target_modules=["q_proj", "k_proj", "v_proj", "o_proj"],
        ))
        model.print_trainable_parameters()
        loss_history = train(model, examples, args.epochs)
        model.save_pretrained(args.output)
        model.gradient_checkpointing_disable()
        stats = {"training_cases": len(examples), "epochs": args.epochs, "training_loss": loss_history}
        training_path.write_text(json.dumps(stats, indent=2) + "\n", encoding="utf-8")

    feedback_eval = bool(args.feedback and not args.automatic)
    with model.disable_adapter():
        baseline = evaluate(model, tokenizer, eval_rows, feedback=feedback_eval)
    print("Baseline evaluation complete", flush=True)
    adapted = evaluate(model, tokenizer, eval_rows, feedback=feedback_eval)
    report = {
        **stats, "decoding": "greedy",
        "baseline": baseline, "adapted": adapted,
    }
    if args.feedback:
        report["dataset"] = "recordon_feedback"
        report["evaluation_dataset"] = "synthetic_regression" if args.automatic else "held_out_feedback"
    if oversized_cases:
        report["oversized_case_ids"] = oversized_cases
    report_path.write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8",
    )
    for name in ("baseline", "adapted"):
        print(name, {key: value for key, value in report[name].items() if key != "details"}, flush=True)


if __name__ == "__main__":
    try:
        main()
    except torch.OutOfMemoryError:
        if "--automatic" not in sys.argv:
            raise
        print("Automatic training ran out of CUDA memory and will retry.", flush=True)
        raise SystemExit(75) from None
