#!/usr/bin/env python3
"""Export your rated TRAIN samples into fine-tuning files.

Reads   <curated>/ratings.jsonl, candidates.jsonl, split.json, prompts/<id>.txt
Writes  <curated>/export/sft_train.jsonl   training examples
        <curated>/export/sft_val.jsonl     small validation set (to watch for overfitting)
        <curated>/export/dpo_pairs.jsonl   chosen/rejected pairs (optional, for a later DPO stage)

Each SFT example is one line in TRL's conversational prompt-completion format:
  {"sample": ..., "prompt": [system, user], "completion": [assistant]}
where the assistant text is the line the model must learn to write:
  [TONE] (description) comment
The system and user messages are exactly what the model saw when the candidates were generated
(including the retrieved wiki text), so training matches the live prompt.

Only samples in the TRAIN split are exported. Test samples are never touched.

Usage:
  python export_training_data.py --curated curated
"""
import argparse
import json
import re
import sys
from collections import Counter
from pathlib import Path

TONES = {"NEUTRAL", "ANGRY", "HAPPY", "SMUG", "SURPRISED"}


def read_jsonl(path: Path) -> list:
    if not path.exists():
        return []
    out = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            try:
                out.append(json.loads(line))
            except ValueError:
                pass
    return out


def one_line(text: str) -> str:
    return re.sub(r"\s+", " ", text or "").strip()


def format_line(tone: str, summary: str, banter: str) -> str:
    return f"[{tone}] ({one_line(summary)}) {one_line(banter)}"


def candidate_line(c: dict) -> str:
    if c.get("parse_ok"):
        return format_line(c["tone"], c.get("summary"), c.get("banter"))
    return one_line(c.get("raw") or c.get("banter") or "")


def write_jsonl(path: Path, rows: list) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as f:
        for row in rows:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--curated", type=Path, default=Path("curated"))
    ap.add_argument("--out", type=Path, help="Output folder (default: <curated>/export)")
    ap.add_argument("--val-block", type=int, default=4, help="Hold out validation samples in blocks of this size")
    ap.add_argument("--val-every", type=int, default=8, help="Hold out every Nth block (0 = no validation set)")
    ap.add_argument("--no-edit-pairs", action="store_true",
                    help="Don't use a winner's unedited original as a rejected example")
    args = ap.parse_args()
    out_dir = args.out or (args.curated / "export")

    candidates = read_jsonl(args.curated / "candidates.jsonl")
    ratings = read_jsonl(args.curated / "ratings.jsonl")
    if not candidates or not ratings:
        sys.exit("Need candidates.jsonl and ratings.jsonl in the curated folder.")
    split_path = args.curated / "split.json"
    splits = json.loads(split_path.read_text(encoding="utf-8")) if split_path.exists() else {}
    by_id = {c["candidate_id"]: c for c in candidates}

    picks = {}
    for r in ratings:
        if r.get("type") == "train_pick":
            picks[r["sample"]] = r  # latest record wins

    examples, skipped = [], Counter()
    for sample in sorted(picks):
        pick = picks[sample]
        if splits.get(sample, "train") != "train":
            skipped["not in train split"] += 1
            continue
        if not pick.get("chosen") or not pick.get("gold"):
            skipped["none usable"] += 1
            continue
        chosen = by_id.get(pick["chosen"])
        gold = pick["gold"]
        if chosen is None:
            skipped["candidate missing from candidates.jsonl"] += 1
            continue
        if gold.get("tone") not in TONES or not one_line(gold.get("summary")) or not one_line(gold.get("banter")):
            skipped["gold line incomplete (tone/description/comment)"] += 1
            continue
        prompt_id = (chosen.get("setup") or {}).get("system_prompt_id")
        prompt_file = args.curated / "prompts" / f"{prompt_id}.txt"
        if not prompt_id or not prompt_file.exists():
            skipped["system prompt file missing"] += 1
            continue
        examples.append({
            "sample": sample, "pick": pick, "chosen": chosen,
            "prompt": [
                {"role": "system", "content": prompt_file.read_text(encoding="utf-8")},
                {"role": "user", "content": chosen["user_prompt"]},
            ],
            "gold_line": format_line(gold["tone"], gold["summary"], gold["banter"]),
        })

    # Validation = whole blocks of neighbouring samples, so near-duplicates don't leak into training.
    train, val = [], []
    for i, ex in enumerate(examples):
        block = i // args.val_block
        is_val = args.val_every > 0 and block % args.val_every == args.val_every - 1
        (val if is_val else train).append(ex)

    def sft_row(ex):
        return {"sample": ex["sample"], "prompt": ex["prompt"],
                "completion": [{"role": "assistant", "content": ex["gold_line"]}]}

    pairs, pair_kinds = [], Counter()
    for ex in train:
        pick, chosen = ex["pick"], ex["chosen"]
        rejected = []
        for cid, tags in (pick.get("tags") or {}).items():
            cand = by_id.get(cid)
            if tags and cand and cid != pick["chosen"]:
                rejected.append((cand, "tagged: " + ", ".join(tags)))
        if pick.get("edited") and not args.no_edit_pairs:
            rejected.append((chosen, "unedited original of the winner"))
        seen = {ex["gold_line"]}
        for cand, why in rejected:
            line = candidate_line(cand)
            if not line or line in seen or cand.get("user_prompt") != chosen["user_prompt"]:
                continue
            seen.add(line)
            pair_kinds["edited original" if why.startswith("unedited") else "tagged"] += 1
            pairs.append({
                "sample": ex["sample"], "prompt": ex["prompt"],
                "chosen": [{"role": "assistant", "content": ex["gold_line"]}],
                "rejected": [{"role": "assistant", "content": line}], "why": why,
            })

    write_jsonl(out_dir / "sft_train.jsonl", [sft_row(e) for e in train])
    write_jsonl(out_dir / "sft_val.jsonl", [sft_row(e) for e in val])
    write_jsonl(out_dir / "dpo_pairs.jsonl", pairs)

    edited = sum(1 for e in examples if e["pick"].get("edited"))
    tag_counts = Counter(t for e in examples for tags in (e["pick"].get("tags") or {}).values() for t in tags)
    approx_tokens = [len(e["prompt"][0]["content"] + e["prompt"][1]["content"]) // 4 for e in examples]
    print(f"Rated train samples found: {len(picks)}")
    print(f"Exported: {len(train)} train + {len(val)} validation examples  ->  {out_dir}")
    for reason, n in skipped.items():
        print(f"  skipped {n}: {reason}")
    if examples:
        print(f"Winners you edited: {edited}/{len(examples)}")
        print(f"Approx prompt length: median {sorted(approx_tokens)[len(approx_tokens) // 2]} tokens, "
              f"max {max(approx_tokens)} (rough chars/4 estimate)")
    print(f"DPO pairs: {len(pairs)} {dict(pair_kinds)}")
    if tag_counts:
        print(f"Problem tags across all candidates: {dict(tag_counts.most_common())}")
    if len(train) < 40:
        print("Note: fewer than 40 training examples; expect style/format gains only.")


if __name__ == "__main__":
    main()
