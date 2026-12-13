#!/usr/bin/env python3
"""Backseatr rating tool (Streamlit).

Run:
  pip install streamlit
  streamlit run rate_candidates.py -- --curated curated

Reads  <curated>/candidates.jsonl, <curated>/split.json, <curated>/sample_###/snapshot_1.png
Writes <curated>/ratings.jsonl  (append-only; for a re-rated item the latest record wins)

Two modes (chosen in the sidebar):

  Train: pick & edit   (train samples)
    Pick the best candidate, optionally edit it into a "gold" line, and tag problems on any
    candidate. The gold lines become SFT data; tagged candidates become rejected examples for DPO.

  Eval: full rubric    (test samples)
    Every setup's comments for a sample are shown shuffled with the setup hidden. Type one short
    code per comment, e.g. "4534 h":
        four digits 1-5 in this order: context, accuracy, tone, humor
        (format is not rated by hand: parse rate and length are measured automatically)
        optional letters: h = the comment states something false (hallucination)
                          d = the description in parentheses does not match the screenshot
    Then judge once per sample whether the retrieved wiki context was relevant.
    Test samples can't be rated in Train mode, so the held-out set stays clean.

Record types written to ratings.jsonl:
  train_pick   {sample, chosen, gold{tone,summary,banter}, edited, tags{candidate_id: [..]}, activity, ...}
  eval_rating  {sample, candidate_id, scores{...}, hallucination, description_wrong, ...}
  eval_sample  {sample, retrieval, activity, ...}
"""
import argparse
import json
import random
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

import streamlit as st

LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
PLACEHOLDER = "__choose__"
NONE_USABLE = "__none__"
UNLABELED = "(unlabeled)"
TRAIN_MODE = "Train: pick & edit"
EVAL_MODE = "Eval: full rubric"
TONES = ["NEUTRAL", "ANGRY", "HAPPY", "SMUG", "SURPRISED"]
DIMENSIONS = ("context", "accuracy", "tone", "humor")
TAGS = ["hallucinated fact", "wrong description", "off-topic", "repetitive", "too long",
        "not funny", "wrong tone", "bad format"]
ACTIVITIES = ["idle / banking", "combat (slayer)", "bossing", "skilling (gathering)",
              "skilling (artisan)", "questing", "minigame", "clue scrolls", "traveling", "other"]
RETRIEVAL_OPTIONS = ["relevant", "mixed", "irrelevant"]

RUBRIC_MD = """
| Dimension | 1 looks like | 5 looks like |
|---|---|---|
| **Context** | Ignores or misreads the situation | Reacts to the most interesting thing that happened |
| **Accuracy** | States something false about the game | Everything stated is correct, or avoids unsupported claims |
| **Tone** | Generic or out of character | Unmistakably the backseater voice |
| **Humor** | Flat or cliché | Made you laugh or surprised you |

Code = four digits in the order **context accuracy tone humor**, then optional letters:
**h** = states something false, **d** = description doesn't match the screenshot. Example: `4534 h`
"""


# ----------------------------------------------------------------------------
# Pure helpers (no Streamlit calls)
# ----------------------------------------------------------------------------
def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def read_jsonl(path: Path) -> list:
    if not path.exists():
        return []
    records = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line:
            try:
                records.append(json.loads(line))
            except ValueError:
                pass  # ignore a partially written line
    return records


def append_jsonl(path: Path, records: list) -> None:
    with path.open("a", encoding="utf-8") as f:
        for record in records:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")


def load_split(curated: Path) -> dict:
    path = curated / "split.json"
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}


def latest_by(records: list, rtype: str, key: str) -> dict:
    """Latest record of a type per key (later lines override earlier ones)."""
    out = {}
    for r in records:
        if r.get("type") == rtype and key in r:
            out[r[key]] = r
    return out


def current_activity(records: list, sample: str):
    activity = None
    for r in records:
        if r.get("sample") == sample and r.get("type") in ("train_pick", "eval_sample") and r.get("activity"):
            activity = r["activity"]
    return activity


def shuffled(candidates: list, seed_text: str) -> list:
    """Stable shuffle: the same sample always shows candidates in the same order."""
    items = sorted(candidates, key=lambda c: c["candidate_id"])
    random.Random(seed_text).shuffle(items)
    return items


def md_escape(text) -> str:
    return re.sub(r"([\\`*_\[\]$~#<>])", r"\\\1", str(text or ""))


def parse_scores(text: str):
    """'4534 hd' -> ({'context': 4, ...}, {'h', 'd'}). Raises ValueError with a helpful message."""
    cleaned = (text or "").strip().lower().replace(" ", "")
    if not cleaned:
        raise ValueError("empty")
    m = re.fullmatch(r"([1-5]{4})([hd]*)", cleaned)
    if not m:
        raise ValueError("expected four digits 1-5 (context accuracy tone humor), then optional h/d")
    scores = {dim: int(ch) for dim, ch in zip(DIMENSIONS, m.group(1))}
    return scores, set(m.group(2))


def scores_to_code(record: dict) -> str:
    scores = record.get("scores") or {}
    code = "".join(str(scores.get(d, "")) for d in DIMENSIONS)
    flags = ("h" if record.get("hallucination") else "") + ("d" if record.get("description_wrong") else "")
    return f"{code} {flags}".strip()


def cand_md(letter: str, c: dict) -> str:
    if c.get("parse_ok"):
        return (f"**{letter}.** **\\[{md_escape(c.get('tone'))}\\]**  \n"
                f"*Description:* {md_escape(c.get('summary'))}  \n"
                f"*Comment:* {md_escape(c.get('banter'))}")
    return f"**{letter}.** ⚠️ *Format miss, raw output:*  \n{md_escape(c.get('raw') or '(empty)')}"


# ----------------------------------------------------------------------------
# Streamlit helpers
# ----------------------------------------------------------------------------
def rerun() -> None:
    (getattr(st, "rerun", None) or st.experimental_rerun)()


def show_image(path: Path) -> None:
    try:
        st.image(str(path), use_container_width=True)
    except TypeError:  # older Streamlit
        st.image(str(path), use_column_width=True)


def set_pos(key: str, value: int) -> None:
    st.session_state[key] = value


def activity_select(key: str, current):
    options = [UNLABELED] + ACTIVITIES
    index = options.index(current) if current in options else 0
    choice = st.selectbox("Activity label (optional)", options, index=index, key=key)
    return None if choice == UNLABELED else choice


def show_context(sample: str, cands: list, curated: Path) -> None:
    image = curated / sample / "snapshot_1.png"
    if image.exists():
        show_image(image)
    else:
        st.warning(f"No screenshot found at {image}")
    # Show retrieval from a setup that used it (setups normally share one cached retrieval).
    ref = next((c for c in cands if c.get("rag_context")), cands[0])
    st.markdown(f"**Why this snapshot:** {md_escape(ref.get('reason'))}")
    per_term = ref.get("rag_per_term") or []
    if per_term:
        st.markdown("**Wiki lookups:**")
        for item in per_term:
            sources = ", ".join(item.get("sources") or []) or "(nothing)"
            st.markdown(f"- {md_escape(item.get('term'))} → {md_escape(sources)}")
    elif ref.get("rag_sources"):
        st.markdown("**Wiki sources:** " + md_escape(", ".join(ref["rag_sources"])))
    with st.expander("Retrieved wiki text"):
        st.text(ref.get("rag_context") or "(none)")
    with st.expander("Full prompt the model saw (state + wiki)"):
        st.code(ref.get("user_prompt") or "", language=None)


# ----------------------------------------------------------------------------
# Train mode
# ----------------------------------------------------------------------------
def train_ui(sample, cands, prev, ratings, curated, rating_path, rater, pos_key, pos):
    order = shuffled(cands, sample)
    letters = {c["candidate_id"]: LETTERS[i] for i, c in enumerate(order)}
    by_id = {c["candidate_id"]: c for c in order}
    prev_tags = (prev or {}).get("tags", {})

    left, right = st.columns([5, 6])
    with left:
        show_context(sample, cands, curated)
    with right:
        tags = {}
        for c in order:
            cid = c["candidate_id"]
            st.markdown(cand_md(letters[cid], c))
            tags[cid] = st.multiselect(
                f"Problems with {letters[cid]}", TAGS,
                default=[t for t in prev_tags.get(cid, []) if t in TAGS], key=f"tags_{sample}_{cid}",
            )
            st.divider()

        options = [PLACEHOLDER] + list(letters) + [NONE_USABLE]
        default_index = 0
        if prev:
            target = prev.get("chosen") or NONE_USABLE
            default_index = options.index(target) if target in options else 0

        def fmt(option):
            if option == PLACEHOLDER:
                return "— choose —"
            if option == NONE_USABLE:
                return "None usable"
            return f"Pick {letters.get(option, '?')}"

        choice = st.radio("Best candidate", options, index=default_index, format_func=fmt,
                          key=f"best_{sample}", horizontal=True)

        gold = None
        original = None
        if choice not in (PLACEHOLDER, NONE_USABLE):
            c = by_id[choice]
            original = {"tone": c.get("tone") or "NEUTRAL", "summary": c.get("summary") or "",
                        "banter": c.get("banter") or ""}
            prev_gold = prev.get("gold") if prev and prev.get("chosen") == choice else None
            base = prev_gold or original
            k = f"{sample}_{choice}"
            st.markdown("**Edit the winner** (optional, this becomes the training example)")
            tone = st.selectbox("Tone", TONES, index=TONES.index(base["tone"]) if base["tone"] in TONES else 0,
                                key=f"gtone_{k}")
            summary = st.text_input("Description", value=base["summary"], key=f"gsum_{k}")
            banter = st.text_area("Comment", value=base["banter"], key=f"gban_{k}", height=100)
            gold = {"tone": tone, "summary": summary.strip(), "banter": banter.strip()}

        activity = activity_select(f"act_train_{sample}", current_activity(ratings, sample))

        if st.button("Save & next ▶", type="primary", disabled=(choice == PLACEHOLDER), key=f"save_{sample}"):
            if gold is not None and not gold["banter"]:
                st.error("The comment is empty.")
            else:
                record = {
                    "type": "train_pick", "sample": sample, "rater": rater, "timestamp": now_iso(),
                    "chosen": None if choice == NONE_USABLE else choice, "gold": gold,
                    "edited": bool(gold) and gold != original,
                    "tags": tags, "candidate_ids": list(letters), "activity": activity,
                }
                append_jsonl(rating_path, [record])
                st.session_state["flash"] = f"Saved {sample}"
                st.session_state[pos_key] = pos + 1
                rerun()


# ----------------------------------------------------------------------------
# Eval mode
# ----------------------------------------------------------------------------
def eval_ui(sample, cands, eval_ratings, eval_samples, ratings, curated, rating_path, rater, pos_key, pos):
    order = shuffled(cands, sample)
    letters = {c["candidate_id"]: LETTERS[i] for i, c in enumerate(order)}
    prev_sample = eval_samples.get(sample)

    with st.expander("Rubric and code format", expanded=False):
        st.markdown(RUBRIC_MD)

    left, right = st.columns([5, 6])
    with left:
        show_context(sample, cands, curated)
    with right:
        with st.form(f"evalform_{sample}"):
            codes = {}
            for c in order:
                cid = c["candidate_id"]
                st.markdown(cand_md(letters[cid], c))
                previous = eval_ratings.get(cid)
                codes[cid] = st.text_input(
                    f"Scores for {letters[cid]}", value=scores_to_code(previous) if previous else "",
                    key=f"score_{sample}_{cid}", placeholder="4534 h",
                )
                st.divider()
            retrieval_options = [PLACEHOLDER] + RETRIEVAL_OPTIONS
            prev_retrieval = (prev_sample or {}).get("retrieval")
            retrieval = st.radio(
                "Was the retrieved wiki context relevant?", retrieval_options,
                index=retrieval_options.index(prev_retrieval) if prev_retrieval in retrieval_options else 0,
                format_func=lambda o: "— choose —" if o == PLACEHOLDER else o,
                key=f"retr_{sample}", horizontal=True,
            )
            activity = activity_select(f"act_eval_{sample}", current_activity(ratings, sample))
            submitted = st.form_submit_button("Save & next ▶", type="primary")

        if submitted:
            parsed, errors = {}, []
            for c in order:
                cid = c["candidate_id"]
                try:
                    parsed[cid] = parse_scores(codes[cid])
                except ValueError as e:
                    errors.append(f"{letters[cid]}: {e}")
            if retrieval == PLACEHOLDER:
                errors.append("choose whether the retrieved context was relevant")
            if errors:
                st.error("Not saved. " + "; ".join(errors))
            else:
                stamp = now_iso()
                records = []
                for c in order:
                    cid = c["candidate_id"]
                    scores, flags = parsed[cid]
                    records.append({
                        "type": "eval_rating", "sample": sample, "candidate_id": cid, "rater": rater,
                        "timestamp": stamp, "scores": scores,
                        "hallucination": "h" in flags, "description_wrong": "d" in flags,
                    })
                records.append({"type": "eval_sample", "sample": sample, "rater": rater, "timestamp": stamp,
                                "retrieval": retrieval, "activity": activity})
                append_jsonl(rating_path, records)
                st.session_state["flash"] = f"Saved {sample}"
                st.session_state[pos_key] = pos + 1
                rerun()


# ----------------------------------------------------------------------------
# App
# ----------------------------------------------------------------------------
def parse_args():
    ap = argparse.ArgumentParser()
    ap.add_argument("--curated", default="curated", help="Folder with sample_###, candidates.jsonl, split.json")
    args, _ = ap.parse_known_args(sys.argv[1:])
    return args


def main() -> None:
    args = parse_args()
    curated = Path(args.curated)
    st.set_page_config(page_title="Backseatr rating", layout="wide")

    candidates = read_jsonl(curated / "candidates.jsonl")
    if not candidates:
        st.error(f"No candidates found in {curated / 'candidates.jsonl'}. Run generate_candidates.py first.")
        return
    rating_path = curated / "ratings.jsonl"
    ratings = read_jsonl(rating_path)
    splits = load_split(curated)

    st.sidebar.title("Backseatr rating")
    rater = st.sidebar.text_input("Rater", value="me")
    mode = st.sidebar.radio("Mode", [TRAIN_MODE, EVAL_MODE])
    all_setups = sorted({c["setup_name"] for c in candidates})
    setups = st.sidebar.multiselect("Setups to include", all_setups, default=all_setups)

    by_sample = defaultdict(list)
    for c in candidates:
        if c["setup_name"] in setups:
            by_sample[c["sample"]].append(c)
    want = "train" if mode == TRAIN_MODE else "test"
    eligible = sorted(s for s in by_sample if splits.get(s, "train") == want)

    picks = latest_by(ratings, "train_pick", "sample")
    eval_ratings = latest_by(ratings, "eval_rating", "candidate_id")
    eval_samples = latest_by(ratings, "eval_sample", "sample")

    def is_rated(sample: str) -> bool:
        if mode == TRAIN_MODE:
            return sample in picks
        return sample in eval_samples and all(c["candidate_id"] in eval_ratings for c in by_sample[sample])

    if not eligible:
        st.info(f"No {want} samples with candidates yet."
                + ("" if splits else " (No split.json found, so every sample counts as train.)"))
        return

    done = sum(1 for s in eligible if is_rated(s))
    st.sidebar.progress(done / len(eligible))
    st.sidebar.caption(f"{done} of {len(eligible)} {want} samples rated")

    pos_key = "pos_train" if mode == TRAIN_MODE else "pos_eval"
    if pos_key not in st.session_state:
        st.session_state[pos_key] = next((i for i, s in enumerate(eligible) if not is_rated(s)), 0)
    pos = min(max(st.session_state[pos_key], 0), len(eligible) - 1)
    sample = eligible[pos]

    def next_unrated() -> int:
        for step in range(1, len(eligible) + 1):
            i = (pos + step) % len(eligible)
            if not is_rated(eligible[i]):
                return i
        return pos

    nav = st.columns([1, 1, 1, 4])
    nav[0].button("◀ Prev", on_click=set_pos, args=(pos_key, pos - 1), disabled=pos == 0)
    nav[1].button("Next ▶", on_click=set_pos, args=(pos_key, pos + 1), disabled=pos >= len(eligible) - 1)
    nav[2].button("Next unrated", on_click=set_pos, args=(pos_key, next_unrated()))

    flash = st.session_state.pop("flash", None)
    if flash:
        st.success(flash)
    st.subheader(f"{sample}   ({pos + 1} of {len(eligible)})   {'✓ rated' if is_rated(sample) else ''}")

    cands = by_sample[sample]
    if mode == TRAIN_MODE:
        train_ui(sample, cands, picks.get(sample), ratings, curated, rating_path, rater, pos_key, pos)
    else:
        eval_ui(sample, cands, eval_ratings, eval_samples, ratings, curated, rating_path, rater, pos_key, pos)


if __name__ == "__main__":
    main()