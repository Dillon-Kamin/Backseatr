#!/usr/bin/env python3
"""QLoRA fine-tune of Qwen3-4B-Instruct-2507 on the Backseatr SFT export, with checkpoint/resume.

Setup (a fresh venv; install the CUDA build of torch first from pytorch.org):
  pip install transformers trl peft datasets bitsandbytes accelerate

Train (resumes automatically from the newest checkpoint if the run crashed):
  python train_sft.py train --data curated/export --out runs/sft_v1

Merge the adapter into full weights (needed before GGUF conversion):
  python train_sft.py merge --out runs/sft_v1

Notes
- Loss is computed on the completion only (the "[TONE] (description) comment" line), not the prompt.
- Your prompts are long (wiki text + state). If you run out of VRAM, lower --max-length first
  (check that it still exceeds your longest example, or examples get truncated and lose the answer).
"""
import argparse
import json
import sys
from pathlib import Path

BASE = "Qwen/Qwen3-4B-Instruct-2507"


def latest_checkpoint(out: Path):
    ckpts = sorted(out.glob("checkpoint-*"), key=lambda p: int(p.name.split("-")[1]))
    return str(ckpts[-1]) if ckpts else None


def train(args):
    import torch
    from datasets import load_dataset
    from peft import LoraConfig
    from transformers import AutoTokenizer, BitsAndBytesConfig
    from trl import SFTConfig, SFTTrainer

    data = Path(args.data)
    ds = load_dataset("json", data_files={"train": str(data / "sft_train.jsonl"),
                                          "validation": str(data / "sft_val.jsonl")})
    ds = ds.remove_columns([c for c in ds["train"].column_names if c not in ("prompt", "completion")])

    tok = AutoTokenizer.from_pretrained(BASE)
    longest = 0
    for row in ds["train"]:
        text = tok.apply_chat_template(row["prompt"] + row["completion"], tokenize=False)
        longest = max(longest, len(tok(text)["input_ids"]))
    print(f"Longest training example: {longest} tokens (max-length {args.max_length})")
    if longest > args.max_length:
        sys.exit("Some examples exceed --max-length and would be truncated. Raise it or shorten prompts.")

    bf16 = torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    dtype = torch.bfloat16 if bf16 else torch.float16
    quant = BitsAndBytesConfig(load_in_4bit=True, bnb_4bit_quant_type="nf4", bnb_4bit_use_double_quant=True,
                               bnb_4bit_compute_dtype=dtype)
    lora = LoraConfig(r=args.rank, lora_alpha=args.rank * 2, lora_dropout=0.05, task_type="CAUSAL_LM",
                      target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"])

    out = Path(args.out)
    cfg = SFTConfig(
        output_dir=str(out),
        num_train_epochs=args.epochs,
        learning_rate=args.lr,
        lr_scheduler_type="cosine",
        warmup_steps=2,  # fixed step count: newer versions dropped warmup_ratio
        per_device_train_batch_size=1,
        gradient_accumulation_steps=args.grad_accum,
        gradient_checkpointing=True,
        max_length=args.max_length,
        bf16=bf16, fp16=not bf16,
        logging_steps=2,
        eval_strategy="steps", eval_steps=args.save_steps,
        save_strategy="steps", save_steps=args.save_steps, save_total_limit=3,
        load_best_model_at_end=False,
        report_to="none",
        model_init_kwargs={"quantization_config": quant, "dtype": dtype},
        # prompt-completion data: loss on the completion only (default)
    )
    trainer = SFTTrainer(model=BASE, args=cfg, train_dataset=ds["train"], eval_dataset=ds["validation"],
                         peft_config=lora, processing_class=tok)
    resume = latest_checkpoint(out)
    print("Resuming from", resume if resume else "scratch")
    trainer.train(resume_from_checkpoint=resume)
    trainer.save_model(str(out / "adapter"))
    json.dump(trainer.state.log_history, open(out / "log_history.json", "w"), indent=1)
    print("Adapter saved to", out / "adapter")


def merge(args):
    import torch
    from peft import AutoPeftModelForCausalLM
    from transformers import AutoTokenizer

    out = Path(args.out)
    model = AutoPeftModelForCausalLM.from_pretrained(str(out / "adapter"), dtype=torch.bfloat16)
    merged = model.merge_and_unload()
    merged.save_pretrained(str(out / "merged"), safe_serialization=True)
    AutoTokenizer.from_pretrained(BASE).save_pretrained(str(out / "merged"))
    print("Merged model saved to", out / "merged")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("train")
    t.add_argument("--data", default="curated/export")
    t.add_argument("--out", default="runs/sft_v1")
    t.add_argument("--epochs", type=float, default=3)
    t.add_argument("--lr", type=float, default=1e-4)
    t.add_argument("--rank", type=int, default=16)
    t.add_argument("--grad-accum", type=int, default=8)
    t.add_argument("--max-length", type=int, default=4096)
    t.add_argument("--save-steps", type=int, default=10)
    m = sub.add_parser("merge")
    m.add_argument("--out", default="runs/sft_v1")
    args = ap.parse_args()
    train(args) if args.cmd == "train" else merge(args)


if __name__ == "__main__":
    main()