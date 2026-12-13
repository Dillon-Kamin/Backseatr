#!/usr/bin/env python3
"""Generate candidate Backseatr comments for curated samples with an Ollama model.

This mirrors the plugin's AiResponder + ContextMode so the prompts match what the live
pipeline builds. For each sample_### folder in the curated directory it:

  1. Formats snapshot_1.json into context text (same as the plugin's ContextMode).
  2. Runs the upstream stage ONCE per sample (wiki search-term extraction, then RAG
     retrieval) and caches it in <curated>/upstream/. Later runs with other models reuse
     the cache, so every model sees identical retrieved context (use the same
     --extract-model each time).
  3. Samples N final replies in the plugin's "[TONE] (summary) banter" format.
  4. Appends one line per candidate to <curated>/candidates.jsonl. The file is
     append-only and resumable: rerunning skips candidates that already exist.

Examples:
  python generate_candidates.py --model <teacher tag> --no-think --limit 2     # quick test
  python generate_candidates.py --model <teacher tag> --n 3
  python generate_candidates.py --model <student tag> --extract-model <teacher tag> --n 2

Differences from live play: the "recent replies" memory section is left empty, because
there is no live history when generating offline.
"""
import argparse
import copy
import hashlib
import json
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

DEFAULT_SYSTEM_PROMPT = "\n".join([
    "You are Backseatr, a sharp-eyed, sarcastic backseat gamer watching an Old School RuneScape player over their shoulder.",
    "You are given the reason a snapshot was taken, a JSON dump of the player's game state, and your own recent replies.",
    "",
    "Reply with EXACTLY ONE LINE in this format:",
    "[TONE] (short description of what the player is doing and anything interesting about it) banter message",
    "",
    "Rules:",
    "- TONE must be one of: NEUTRAL, ANGRY, HAPPY, SMUG, SURPRISED. Uppercase, in square brackets.",
    "- The description in parentheses is one short factual sentence based only on the data: where the player is, what they are fighting or training, notable gear, supplies, HP, recent XP or loot. Do not guess beyond the data.",
    "- The banter message is 1-2 short sentences spoken directly to the player, in the tone you chose. Make it specific to what is happening right now. Teasing is fine; cruelty is not.",
    "- Choose the tone that fits: SMUG for risky or foolish choices, ANGRY for avoidable mistakes or deaths, HAPPY for good loot or progress, SURPRISED for rare or unexpected events, NEUTRAL when little is happening.",
    "- Do not repeat jokes, phrasing or tones from your recent replies unless the situation really demands it.",
    "- Never mention JSON, fields, snapshots, or that you are an AI. Output nothing except the single line.",
])

RAG_EXTRACT_SYSTEM_PROMPT = "\n".join([
    "You extract Old School RuneScape Wiki search terms from a player's live game state.",
    "Output ONLY one line of at most 4 comma-separated wiki page names, most important first.",
    "Prefer the NPC or boss being fought, the skill being trained or the activity, and the location.",
    "Include a piece of gear or an item only if it is the focus of the situation (a rare drop, a special item being used), never a general list of equipment.",
    "Do not explain, do not use brackets, and do not guess anything not in the data.",
])

REPLY = re.compile(r"^\s*\[\s*([A-Za-z]+)\s*\]\s*\((.*?)\)\s*(.*)$", re.DOTALL)
THINK = re.compile(r"<think>.*?</think>", re.DOTALL)
DEFAULT_REASON_KEYS = ("reason", "reasonText", "reason_text", "triggerReason")


# ----------------------------------------------------------------------------
# Port of ContextMode.java
# ----------------------------------------------------------------------------
def compact(value) -> str:
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False)


def readable(value) -> str:
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return str(value)
    if isinstance(value, str):
        return value
    if isinstance(value, dict):
        return ", ".join(f"{k}={readable(v)}" for k, v in value.items())
    return compact(value)


def obj(parent, key):
    value = parent.get(key) if isinstance(parent, dict) else None
    return value if isinstance(value, dict) else None


def arr(parent, key):
    value = parent.get(key) if isinstance(parent, dict) else None
    return value if isinstance(value, list) else None


def format_full(state: dict) -> str:
    return compact(state)


def format_trimmed(state: dict) -> str:
    c = copy.deepcopy(state)
    c.pop("skills", None)
    c.pop("meta", None)
    nearby = obj(c, "nearby")
    if nearby is not None:
        for key in ("npcs", "players", "objects", "groundItems"):
            entries = arr(nearby, key)
            if entries is not None and len(entries) > 10:
                nearby[key] = entries[:10]
    return compact(c)


def items_line(title: str, items) -> str:
    values = [
        f"{readable(i.get('name'))} x{readable(i.get('quantity'))}"
        for i in (items or []) if isinstance(i, dict)
    ]
    return f"{title}: " + (", ".join(values) if values else "none")


def nearby_line(nearby, key: str, title: str, is_npc: bool) -> str:
    values = []
    for e in (arr(nearby, key) or []):
        if not isinstance(e, dict):
            continue
        text = f"{readable(e.get('name'))} ({readable(e.get('distance'))})"
        if is_npc and ("isDead" in e or "targetingPlayer" in e):
            flags = []
            if "isDead" in e:
                flags.append("isDead: " + readable(e["isDead"]))
            if "targetingPlayer" in e:
                flags.append("targetingPlayer: " + readable(e["targetingPlayer"]))
            text += " [" + ", ".join(flags) + "]"
        values.append(text)
    return f"  {title}: " + ("; ".join(values) if values else "none")


def format_custom(state: dict) -> str:
    lines = []
    meta = obj(state, "meta")
    if meta is not None and "captureId" in meta:
        lines.append("Capture ID: " + readable(meta["captureId"]))

    lines.append("Player:")
    player = obj(state, "player")
    if player is not None:
        for k, v in player.items():
            if k not in ("location", "inInstance", "animationId", "interacting"):
                lines.append(f"  {k}: {readable(v)}")

    lines.append("Skills:")
    skills = obj(state, "skills")
    if skills is not None:
        for k, v in skills.items():
            if isinstance(v, dict):
                lines.append(f"  {k}: {readable(v.get('boosted'))}/{readable(v.get('level'))}")

    lines.append(items_line("Inventory", arr(state, "inventory")))

    lines.append("Equipment:")
    equipment = obj(state, "equipment")
    if not equipment:
        lines.append("  none")
    else:
        for slot, item in equipment.items():
            if isinstance(item, dict):
                lines.append(f"  {slot}: {readable(item.get('name'))}")

    lines.append("Nearby:")
    nearby = obj(state, "nearby")
    lines.append(nearby_line(nearby, "npcs", "NPCs", True))
    lines.append(nearby_line(nearby, "players", "Players", False))
    lines.append(nearby_line(nearby, "objects", "Objects", False))
    lines.append(nearby_line(nearby, "groundItems", "Ground items", False))

    lines.append("Activity:")
    activity = obj(state, "activity")
    for key in ("inCombatRecently", "bankOpen"):
        if activity is not None and key in activity:
            lines.append(f"  {key}: {readable(activity[key])}")

    lines.append("Recent events:")
    events = arr(state, "recentEvents")
    if not events:
        lines.append("  none")
    else:
        any_event = False
        for event in events:
            if not isinstance(event, dict):
                continue
            etype = readable(event.get("type"))
            if etype.lower() == "animation":
                continue
            any_event = True
            lines.append(
                f"  {etype} ({readable(event.get('secondsAgo'))} seconds ago | {compact(event.get('data'))})"
            )
        if not any_event:
            lines.append("  none")

    return "\n".join(lines).strip()


CONTEXT_MODES = {"FULL": format_full, "TRIMMED": format_trimmed, "CUSTOM": format_custom}


# ----------------------------------------------------------------------------
# Prompts and parsing (port of AiResponder.java)
# ----------------------------------------------------------------------------
def build_user_prompt(recent, reason, context, wiki) -> str:
    parts = []
    if recent:
        parts.append("Your recent replies (oldest first):\n")
        parts.extend(f"{i + 1}. {r}\n" for i, r in enumerate(recent))
        parts.append("\n")
    parts.append(f"Why this snapshot was taken: {reason}\n\n")
    if wiki:
        parts.append("Relevant OSRS Wiki Reference (background facts only; do not mention the wiki):\n")
        parts.append(wiki + "\n\n")
    parts.append("Current game state:\n" + context)
    return "".join(parts)


def direct_rag_query(reason: str, context: str) -> str:
    text = ""
    if reason and reason.strip():
        text += "Event: " + reason.strip() + "\n"
    if context and context.strip():
        text += context.strip()
    return text.strip()[:1000]


TONE_PREFIX = re.compile(r"^\s*\[\s*([A-Za-z]+)\s*\]\s*\(")


def parse_reply(content: str) -> dict:
    """Parse "[TONE] (summary) banter". The summary ends at its MATCHING close paren, so
    parentheses inside the description (e.g. "Gemstone Crab (west)") don't split it early."""
    m = TONE_PREFIX.match(content)
    if m:
        depth, start = 1, m.end()
        for i in range(start, len(content)):
            if content[i] == "(":
                depth += 1
            elif content[i] == ")":
                depth -= 1
                if depth == 0:
                    banter = content[i + 1:].strip()
                    if banter:
                        return {"ok": True, "tone": m.group(1).upper(),
                                "summary": content[start:i].strip(), "banter": banter}
                    break
    m = REPLY.fullmatch(content)  # fallback: unbalanced parentheses
    if m and m.group(3).strip():
        return {"ok": True, "tone": m.group(1).upper(), "summary": m.group(2).strip(), "banter": m.group(3).strip()}
    return {"ok": False, "tone": None, "summary": None, "banter": content.strip()}


# ----------------------------------------------------------------------------
# HTTP helpers
# ----------------------------------------------------------------------------
def http_json(url: str, payload=None, timeout: float = 300):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(
        url, data=data, headers={"Content-Type": "application/json"},
        method="POST" if payload is not None else "GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"HTTP {e.code} from {url}: {e.read().decode('utf-8', 'replace')[:300]}") from e
    except OSError as e:
        raise RuntimeError(f"Cannot reach {url}: {e}") from e


def chat(endpoint, model, system, user, temperature, num_predict, num_ctx, seed=None, think=None):
    options = {"temperature": temperature, "num_predict": num_predict, "num_ctx": num_ctx}
    if seed is not None:
        options["seed"] = seed
    payload = {
        "model": model, "stream": False, "keep_alive": "30m",
        "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
        "options": options,
    }
    if think is not None:
        payload["think"] = think
    resp = http_json(endpoint.rstrip("/") + "/api/chat", payload)
    content = THINK.sub("", resp["message"]["content"])
    if "</think>" in content:  # leaked closing tag without an opening one
        content = content.split("</think>")[-1]
    return content.strip(), resp


def check_models(endpoint: str, models) -> None:
    try:
        tags = http_json(endpoint.rstrip("/") + "/api/tags", timeout=10)
    except RuntimeError as e:
        sys.exit(f"{e}\nIs Ollama running?")
    names = {m["name"] for m in tags.get("models", [])}
    for model in models:
        if model not in names and f"{model}:latest" not in names:
            sys.exit(f"Model '{model}' not found on {endpoint}. Available:\n  " + "\n  ".join(sorted(names)))


# ----------------------------------------------------------------------------
# Samples, upstream cache, output
# ----------------------------------------------------------------------------
def slug(text: str) -> str:
    return re.sub(r"[^A-Za-z0-9]+", "_", text).strip("_")


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def load_sample(d: Path, reason_keys):
    snap = json.loads((d / "snapshot_1.json").read_text(encoding="utf-8"))
    state = snap["state"] if isinstance(snap.get("state"), dict) else snap
    meta = {}
    for f in sorted(d.glob("*metadata*.json")):
        try:
            meta.update(json.loads(f.read_text(encoding="utf-8")))
        except (OSError, ValueError):
            pass
    for source in (meta, snap):
        for key in reason_keys:
            value = source.get(key) if isinstance(source, dict) else None
            if isinstance(value, str) and value.strip():
                return state, value.strip(), "found", meta, snap
    return state, "Manual snapshot", "fallback", meta, snap


def split_terms(text: str, max_terms: int) -> list:
    """Split the extractor's line into clean, de-duplicated terms, keeping the first max_terms."""
    terms, seen = [], set()
    for part in re.split(r"[,;\n]+", text):
        term = part.strip().strip("\"'`*-. ").strip()
        if term and term.lower() not in seen:
            seen.add(term.lower())
            terms.append(term)
    return terms[:max_terms]


def retrieve_per_term(args, terms: list):
    """One RAG call per term so each topic gets its own results instead of one blended embedding."""
    contexts, sources, per_term = [], [], []
    for term in terms:
        rag = http_json(args.rag_endpoint, {"query": term, "top_k": args.per_term_k}, timeout=60)
        term_sources = rag.get("sources", [])
        term_context = rag.get("context", "")
        new_sources = [s for s in term_sources if s not in sources]
        per_term.append({"term": term, "sources": term_sources, "context": term_context})
        if term_context and (new_sources or not term_sources):  # skip results already covered
            contexts.append(term_context)
        sources.extend(new_sources)
    return "\n\n".join(contexts), sources, per_term


def get_upstream(args, sample, state_context, reason):
    two_pass = not args.single_pass_rag
    if args.retrieval == "per-term":
        retrieval_tag = f"terms{args.max_terms}x{args.per_term_k}"
    else:
        retrieval_tag = f"single.k{args.top_k}"
    cache = args.curated / "upstream" / (
        f"{sample}.{args.context_mode.lower()}.{'two' if two_pass else 'direct'}"
        f".{retrieval_tag}.{slug(args.extract_model)}.json"
    )
    if cache.exists() and not args.refresh_upstream:
        return json.loads(cache.read_text(encoding="utf-8"))

    extracted = ""
    if two_pass:
        user = f"Trigger: {reason}\n\nGame state:\n{state_context}"
        extracted, _ = chat(args.endpoint, args.extract_model, RAG_EXTRACT_SYSTEM_PROMPT, user,
                            0.1, 45, args.num_ctx, think=False if args.no_think else None)
        extracted = re.sub(r"\s+", " ", extracted).strip()
    terms = split_terms(extracted, args.max_terms) if extracted else []
    if args.retrieval == "per-term" and terms:
        query = ", ".join(terms)
        context, sources, per_term = retrieve_per_term(args, terms)
    else:  # single blended query (also the fallback when extraction returned nothing)
        query = extracted or direct_rag_query(reason, state_context)
        rag = http_json(args.rag_endpoint, {"query": query, "top_k": args.top_k}, timeout=60)
        context, sources, per_term = rag.get("context", ""), rag.get("sources", []), []
        if len(sources) > args.top_k:
            print(f"  note: RAG server returned {len(sources)} sources for top_k={args.top_k}; "
                  "it may be ignoring top_k")
    upstream = {
        "created_at": now_iso(), "extract_model": args.extract_model, "context_mode": args.context_mode,
        "two_pass": two_pass, "retrieval": args.retrieval, "extracted_query": extracted,
        "rag_terms": terms, "rag_query": query, "rag_per_term": per_term,
        "rag_context": context, "rag_sources": sources,
    }
    cache.parent.mkdir(parents=True, exist_ok=True)
    cache.write_text(json.dumps(upstream, indent=2, ensure_ascii=False), encoding="utf-8")
    return upstream


def load_done(path: Path) -> set:
    done = set()
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                r = json.loads(line)
                done.add((r["sample"], r["setup_name"], r["index"]))
    return done


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--curated", type=Path, default=Path("curated"), help="Folder with sample_### folders")
    ap.add_argument("--model", required=True, help="Model that writes the final comments (see `ollama list`)")
    ap.add_argument("--extract-model", help="Model for the wiki search-term step (default: same as --model)")
    ap.add_argument("--endpoint", default="http://127.0.0.1:11434", help="Ollama base URL")
    ap.add_argument("--rag-endpoint", default="http://127.0.0.1:8000/retrieve")
    ap.add_argument("--top-k", type=int, default=3, help="Results for a single blended query")
    ap.add_argument("--retrieval", choices=["per-term", "single"], default="per-term",
                    help="per-term: one RAG call per extracted term (default); single: one blended query")
    ap.add_argument("--max-terms", type=int, default=4, help="Max extracted terms to look up (per-term mode)")
    ap.add_argument("--per-term-k", type=int, default=2, help="Results per term (per-term mode)")
    ap.add_argument("-n", "--n", type=int, default=3, help="Candidates per sample")
    ap.add_argument("--temperature", type=float, default=0.9)
    ap.add_argument("--max-tokens", type=int, default=200)
    ap.add_argument("--num-ctx", type=int, default=8192)
    ap.add_argument("--seed", type=int, default=1000, help="Base seed; candidate i uses seed+i")
    ap.add_argument("--context-mode", choices=sorted(CONTEXT_MODES), default="CUSTOM")
    ap.add_argument("--system-prompt-file", type=Path, help="Use the same file the plugin reads")
    ap.add_argument("--no-rag", action="store_true", help="Skip retrieval (for ablation runs)")
    ap.add_argument("--single-pass-rag", action="store_true", help="Skip extraction; query RAG with state text")
    ap.add_argument("--refresh-upstream", action="store_true", help="Ignore cached extraction/retrieval")
    ap.add_argument("--upstream-only", action="store_true",
                    help="Only run extraction + retrieval and fill the cache; write no candidates")
    ap.add_argument("--no-think", action="store_true", help="Send think=false (for reasoning models)")
    ap.add_argument("--reason-key", help="Metadata/snapshot key holding the snapshot reason text")
    ap.add_argument("--setup-name", help="Label for this setup (default: built from the settings)")
    ap.add_argument("--split", choices=["train", "test", "all"],
                    help="Only samples in this split of <curated>/split.json. Defaults to train when "
                         "split.json exists (to protect the test set), otherwise all.")
    ap.add_argument("--split-file", type=Path, help="Path to split.json (default: <curated>/split.json)")
    ap.add_argument("--samples", nargs="*", help="Only these sample folder names")
    ap.add_argument("--limit", type=int, help="Only the first N samples")
    args = ap.parse_args()
    args.extract_model = args.extract_model or args.model

    sample_dirs = sorted(p for p in args.curated.glob("sample_*") if p.is_dir())

    split_path = args.split_file or (args.curated / "split.json")
    splits = {}
    if split_path.exists():
        splits = json.loads(split_path.read_text(encoding="utf-8"))
    elif args.split in ("train", "test"):
        sys.exit(f"--split {args.split} needs a split file, but {split_path} does not exist.")
    wanted = args.split or ("train" if splits else "all")
    if wanted != "all":
        unlisted = [d.name for d in sample_dirs if d.name not in splits]
        if unlisted:
            print(f"Note: {len(unlisted)} samples are not in the split file and are treated as train "
                  f"(e.g. {unlisted[0]}).")
        sample_dirs = [d for d in sample_dirs if splits.get(d.name, "train") == wanted]
        print(f"Split: {wanted} ({len(sample_dirs)} samples)")
    elif splits:
        print("Split: all (ignoring split.json; excluded samples included)")
    if args.samples:
        sample_dirs = [d for d in sample_dirs if d.name in args.samples]
    if args.limit:
        sample_dirs = sample_dirs[: args.limit]
    if not sample_dirs:
        sys.exit(f"No sample_* folders found in {args.curated}")

    check_models(args.endpoint, {args.model, args.extract_model})

    if args.system_prompt_file:
        system_prompt = args.system_prompt_file.read_text(encoding="utf-8").strip() or DEFAULT_SYSTEM_PROMPT
    else:
        system_prompt = DEFAULT_SYSTEM_PROMPT
    prompt_id = hashlib.sha1(system_prompt.encode("utf-8")).hexdigest()[:8]
    prompt_path = args.curated / "prompts" / f"{prompt_id}.txt"
    if not prompt_path.exists():
        prompt_path.parent.mkdir(parents=True, exist_ok=True)
        prompt_path.write_text(system_prompt, encoding="utf-8")

    use_rag = not args.no_rag
    if not use_rag:
        variant = "norag"
    elif args.single_pass_rag:
        variant = "ragdirect"
    elif args.retrieval == "per-term":
        variant = f"ragterms{args.max_terms}x{args.per_term_k}"
    else:
        variant = "rag"
    extractor_tag = f"_x{slug(args.extract_model)}" if use_rag and args.extract_model != args.model else ""
    setup_name = args.setup_name or (
        f"{slug(args.model)}_{args.context_mode.lower()}_{variant}{extractor_tag}_t{args.temperature}"
    )
    setup = {
        "model": args.model, "extract_model": args.extract_model if use_rag else None,
        "context_mode": args.context_mode, "rag": use_rag, "two_pass_rag": use_rag and not args.single_pass_rag,
        "retrieval": args.retrieval if use_rag else None,
        "top_k": args.top_k if use_rag else None, "max_terms": args.max_terms if use_rag else None,
        "per_term_k": args.per_term_k if use_rag else None, "temperature": args.temperature, "num_ctx": args.num_ctx,
        "max_tokens": args.max_tokens, "base_seed": args.seed, "system_prompt_id": prompt_id,
        "think_disabled": args.no_think,
    }

    reason_keys = (args.reason_key,) if args.reason_key else DEFAULT_REASON_KEYS
    out_path = args.curated / "candidates.jsonl"
    done = load_done(out_path)
    warned_reason = False
    written = failed = 0
    print(f"Setup: {setup_name}\nSamples: {len(sample_dirs)}   candidates each: {args.n}\n")

    try:
        for si, d in enumerate(sample_dirs, 1):
            sample = d.name
            todo = [i for i in range(args.n) if (sample, setup_name, i) not in done]
            if not todo and not args.upstream_only:
                continue
            if not (d / "snapshot_1.json").exists():
                print(f"[{si}/{len(sample_dirs)}] {sample}: no snapshot_1.json, skipping")
                continue

            state, reason, reason_source, meta, snap = load_sample(d, reason_keys)
            if reason_source == "fallback" and not warned_reason:
                warned_reason = True
                print("WARNING: no reason text found; using 'Manual snapshot'.")
                print(f"  metadata keys: {sorted(meta)}\n  snapshot keys: {sorted(snap)}")
                print("  If the reason lives under another key, rerun with --reason-key <key>\n")

            context = CONTEXT_MODES[args.context_mode](state)
            if use_rag:
                try:
                    upstream = get_upstream(args, sample, context, reason)
                except RuntimeError as e:
                    sys.exit(f"Upstream (extraction/RAG) failed for {sample}: {e}\n"
                             "Is the RAG server running? (Use --no-rag to skip retrieval.)")
            else:
                upstream = {"extracted_query": None, "rag_terms": [], "rag_query": None, "rag_per_term": [],
                            "rag_context": "", "rag_sources": []}

            if args.upstream_only:
                print(f"[{si}/{len(sample_dirs)}] {sample}: upstream cached  terms={upstream.get('rag_terms')}")
                continue

            user_prompt = build_user_prompt([], reason, context, upstream["rag_context"])

            for i in todo:
                start = time.time()
                try:
                    raw, resp = chat(args.endpoint, args.model, system_prompt, user_prompt, args.temperature,
                                     args.max_tokens, args.num_ctx, seed=args.seed + i,
                                     think=False if args.no_think else None)
                except RuntimeError as e:
                    failed += 1
                    print(f"[{si}/{len(sample_dirs)}] {sample} #{i}: FAILED ({e})")
                    continue
                latency_ms = int((time.time() - start) * 1000)
                parsed = parse_reply(raw)
                record = {
                    "schema_version": 1, "candidate_id": f"{sample}__{setup_name}__{i}",
                    "sample": sample, "split": splits.get(sample), "setup_name": setup_name, "index": i, "setup": setup,
                    "created_at": now_iso(), "reason": reason, "reason_source": reason_source,
                    "tone": parsed["tone"], "summary": parsed["summary"], "banter": parsed["banter"],
                    "parse_ok": parsed["ok"], "raw": raw,
                    "extracted_query": upstream["extracted_query"], "rag_terms": upstream.get("rag_terms", []),
                    "rag_per_term": upstream.get("rag_per_term", []), "rag_query": upstream["rag_query"],
                    "rag_sources": upstream["rag_sources"], "rag_context": upstream["rag_context"],
                    "user_prompt": user_prompt, "latency_ms": latency_ms,
                    "eval_count": resp.get("eval_count"), "prompt_eval_count": resp.get("prompt_eval_count"),
                }
                with out_path.open("a", encoding="utf-8") as f:
                    f.write(json.dumps(record, ensure_ascii=False) + "\n")
                written += 1
                head = f"[{si}/{len(sample_dirs)}] {sample} #{i} ({latency_ms / 1000:.1f}s)"
                if parsed["ok"]:
                    print(f"{head} [{parsed['tone']}]\n    summary: {parsed['summary']}\n    banter:  {parsed['banter']}")
                else:
                    print(f"{head} FORMAT MISS, raw output:\n    {raw or '(empty)'}")
    except KeyboardInterrupt:
        print("\nStopped. Rerun the same command to resume.")

    print(f"\nWrote {written} candidates ({failed} failed) to {out_path}")


if __name__ == "__main__":
    main()