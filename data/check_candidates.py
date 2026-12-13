#!/usr/bin/env python3
"""Summarize candidates.jsonl, optionally as figures.

Usage:
  python check_candidates.py                           # text report for curated/candidates.jsonl
  python check_candidates.py --figs figs               # text report + PNG figures in ./figs
  python check_candidates.py path/to/candidates.jsonl --figs figs --split test

Figures need matplotlib (pip install matplotlib). Written to the folder you give:
  overview.png            all panels in one image
  parse_rate.png          share of replies in the "[TONE] (description) comment" format
  banter_length.png       comment length per candidate (bubble limit 140 chars)
  variety.png             how similar the candidates for one snapshot are (lower = more variety)
  tone_mix.png            which tones each setup uses
  distinct_openings.png   share of comments with a unique first three words
  prompt_tokens.png       prompt size against the context window
  latency.png             median seconds per candidate
"""
import argparse
import json
import statistics
import sys
from collections import Counter, defaultdict
from itertools import combinations
from pathlib import Path

TONE_ORDER = ["NEUTRAL", "ANGRY", "HAPPY", "SMUG", "SURPRISED"]
# Fixed categorical order: a setup (or tone) always keeps its color across every figure.
COLORS = ["#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac", "#008a17", "#6a4ce2", "#ec4647"]
INK, INK2, GRID, SURFACE = "#191919", "#666666", "#e6e6e6", "#ffffff"


def words(text: str) -> set:
    return set((text or "").lower().split())


def jaccard(a: set, b: set) -> float:
    return len(a & b) / len(a | b) if (a | b) else 1.0


def opening(text: str) -> str:
    return " ".join((text or "").lower().split()[:3])


def load(path: Path, split):
    records = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    if split:
        records = [r for r in records if r.get("split") == split]
    by_setup = defaultdict(list)
    for r in records:
        by_setup[r["setup_name"]].append(r)
    return dict(sorted(by_setup.items()))


def per_sample(rows):
    samples = defaultdict(list)
    for r in rows:
        samples[r["sample"]].append(r)
    return samples


def similarities(rows):
    sims = []
    for cands in per_sample(rows).values():
        for a, b in combinations(cands, 2):
            sims.append(jaccard(words(a.get("banter")), words(b.get("banter"))))
    return sims


def text_report(by_setup) -> None:
    for setup, rows in by_setup.items():
        print("=" * 70)
        print(f"Setup: {setup}")
        samples = per_sample(rows)
        print(f"  candidates: {len(rows)}   samples: {len(samples)}")

        ok = sum(1 for r in rows if r.get("parse_ok"))
        print(f"  parsed OK: {ok}/{len(rows)} ({100 * ok / len(rows):.0f}%)")
        print(f"  reason source: {dict(Counter(r.get('reason_source') for r in rows))}")
        print(f"  tones: {dict(Counter(r.get('tone') for r in rows).most_common())}")

        banters = [r.get("banter") or "" for r in rows if r.get("parse_ok")]
        if banters:
            lengths = [len(b) for b in banters]
            print(f"  banter length: median {statistics.median(lengths):.0f}, max {max(lengths)} chars")
            empty = sum(1 for b in banters if not b.strip())
            if empty:
                print(f"  WARNING: {empty} empty banters")

        sims = similarities(rows)
        if sims:
            mean_sim = statistics.mean(sims)
            note = "  <- candidates are very similar; consider a higher temperature" if mean_sim > 0.6 else ""
            print(f"  candidate similarity within a sample (0-1): {mean_sim:.2f}{note}")

        openings = Counter(opening(b) for b in banters)
        print(f"  most common openings: {openings.most_common(5)}")

        prompt_tokens = [r["prompt_eval_count"] for r in rows if r.get("prompt_eval_count")]
        num_ctx = (rows[0].get("setup") or {}).get("num_ctx")
        if prompt_tokens:
            line = f"  prompt tokens: median {statistics.median(prompt_tokens):.0f}, max {max(prompt_tokens)}"
            if num_ctx:
                line += f"  (num_ctx {num_ctx})"
                if max(prompt_tokens) > 0.9 * num_ctx:
                    line += "  <- WARNING: prompts near the context limit may be silently truncated"
            print(line)

        no_rag = sum(1 for r in rows if (r.get("setup") or {}).get("rag") and not r.get("rag_context"))
        if no_rag:
            print(f"  WARNING: {no_rag} candidates had empty RAG context")

        latencies = [r["latency_ms"] for r in rows if r.get("latency_ms")]
        if latencies:
            print(f"  latency: median {statistics.median(latencies) / 1000:.1f}s per candidate")
    print("=" * 70)


# ----------------------------------------------------------------------------
# Figures
# ----------------------------------------------------------------------------
def make_figures(by_setup, out_dir: Path) -> None:
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        sys.exit("Figures need matplotlib:  pip install matplotlib")

    out_dir.mkdir(parents=True, exist_ok=True)
    plt.rcParams.update({
        "figure.facecolor": SURFACE, "axes.facecolor": SURFACE, "savefig.facecolor": SURFACE,
        "axes.edgecolor": GRID, "axes.labelcolor": INK2, "xtick.color": INK2, "ytick.color": INK2,
        "text.color": INK, "axes.titlecolor": INK, "axes.titleweight": "bold", "axes.titlesize": 11,
        "axes.titlelocation": "left", "font.size": 9, "axes.grid": True, "grid.color": GRID,
        "grid.linewidth": 0.8, "axes.axisbelow": True, "axes.spines.top": False,
        "axes.spines.right": False, "axes.spines.left": False,
    })

    setups = list(by_setup)
    color = {s: COLORS[i % len(COLORS)] for i, s in enumerate(setups)}
    ypos = list(range(len(setups)))[::-1]  # first setup on top

    def hbar(ax, values, fmt, title, xlabel, xmax=None):
        ax.barh(ypos, values, color=[color[s] for s in setups], height=0.6, edgecolor=SURFACE)
        ax.set_yticks(ypos)
        ax.set_yticklabels(setups)
        ax.set_title(title)
        ax.set_xlabel(xlabel)
        ax.grid(axis="y", visible=False)
        top = xmax if xmax is not None else (max(values) * 1.18 if values and max(values) > 0 else 1)
        ax.set_xlim(0, top)
        for y, v in zip(ypos, values):
            ax.text(v + top * 0.01, y, fmt(v), va="center", fontsize=8.5, color=INK)

    def dist(ax, data, title, xlabel, refline=None, refname=None):
        """One strip of points per setup plus a median tick (shows every value, not just a summary)."""
        import random
        rng = random.Random(0)
        for y, s in zip(ypos, setups):
            vals = data[s]
            if not vals:
                continue
            ax.scatter(vals, [y + rng.uniform(-0.22, 0.22) for _ in vals], s=14, color=color[s],
                       alpha=0.7, linewidths=0)
            med = statistics.median(vals)
            ax.plot([med, med], [y - 0.32, y + 0.32], color=INK, linewidth=2)
        ax.set_yticks(ypos)
        ax.set_yticklabels(setups)
        ax.set_title(title)
        ax.set_xlabel(xlabel)
        ax.grid(axis="y", visible=False)
        if refline is not None:
            ax.axvline(refline, color=INK2, linewidth=1, linestyle="--")
            ax.text(refline, len(setups) - 0.45, f" {refname}", color=INK2, fontsize=8, va="bottom")

    parse_pct = [100 * sum(1 for r in rows if r.get("parse_ok")) / len(rows) for rows in by_setup.values()]
    lengths = {s: [len(r.get("banter") or "") for r in rows if r.get("parse_ok")] for s, rows in by_setup.items()}
    sim_by_sample = {}
    for s, rows in by_setup.items():
        vals = []
        for cands in per_sample(rows).values():
            pairs = [jaccard(words(a.get("banter")), words(b.get("banter"))) for a, b in combinations(cands, 2)]
            if pairs:
                vals.append(statistics.mean(pairs))
        sim_by_sample[s] = vals
    distinct = []
    for rows in by_setup.values():
        ops = [opening(r.get("banter")) for r in rows if r.get("parse_ok")]
        distinct.append(100 * len(set(ops)) / len(ops) if ops else 0)
    tokens = {s: [r["prompt_eval_count"] for r in rows if r.get("prompt_eval_count")] for s, rows in by_setup.items()}
    num_ctx = next(((rows[0].get("setup") or {}).get("num_ctx") for rows in by_setup.values()
                    if (rows[0].get("setup") or {}).get("num_ctx")), None)
    latency = [statistics.median([r["latency_ms"] / 1000 for r in rows if r.get("latency_ms")] or [0])
               for rows in by_setup.values()]

    def tone_mix(ax):
        counts = {s: Counter((r.get("tone") or "FORMAT MISS") for r in rows) for s, rows in by_setup.items()}
        tones = TONE_ORDER + sorted({t for c in counts.values() for t in c} - set(TONE_ORDER))
        left = [0.0] * len(setups)
        for i, tone in enumerate(tones):
            shares = [100 * counts[s][tone] / sum(counts[s].values()) for s in setups]
            if not any(shares):
                continue
            c = "#999999" if tone == "FORMAT MISS" else COLORS[i % len(COLORS)]
            ax.barh(ypos, shares, left=left, color=c, height=0.6, edgecolor=SURFACE, linewidth=2, label=tone)
            left = [a + b for a, b in zip(left, shares)]
        ax.set_yticks(ypos)
        ax.set_yticklabels(setups)
        ax.set_xlim(0, 100)
        ax.set_title("Tone mix per setup")
        ax.set_xlabel("% of candidates")
        ax.grid(axis="y", visible=False)
        ax.legend(ncol=3, fontsize=8, frameon=False, loc="upper center", bbox_to_anchor=(0.5, -0.22))

    panels = [
        ("parse_rate", lambda ax: hbar(ax, parse_pct, lambda v: f"{v:.0f}%", "Replies in the expected format",
                                       "% of candidates", xmax=108)),
        ("banter_length", lambda ax: dist(ax, lengths, "Comment length (one dot per candidate)",
                                          "characters", 140, "140 limit")),
        ("variety", lambda ax: dist(ax, sim_by_sample, "Similarity of candidates for the same snapshot",
                                    "word overlap, 0 = different, 1 = identical")),
        ("tone_mix", tone_mix),
        ("distinct_openings", lambda ax: hbar(ax, distinct, lambda v: f"{v:.0f}%", "Comments with a unique opening",
                                              "% unique first three words", xmax=108)),
        ("prompt_tokens", lambda ax: dist(ax, tokens, "Prompt size (one dot per candidate)", "tokens",
                                          num_ctx, f"context window {num_ctx}" if num_ctx else None)),
        ("latency", lambda ax: hbar(ax, latency, lambda v: f"{v:.1f}s", "Median time per candidate", "seconds")),
    ]

    height = max(2.6, 0.55 * len(setups) + 1.6)
    for name, draw in panels:
        fig, ax = plt.subplots(figsize=(8, height + (0.5 if name == "tone_mix" else 0)))
        draw(ax)
        fig.tight_layout()
        fig.savefig(out_dir / f"{name}.png", dpi=150)
        plt.close(fig)

    ncols = 2
    nrows = (len(panels) + ncols - 1) // ncols
    fig, axes = plt.subplots(nrows, ncols, figsize=(16, (height + 0.6) * nrows))
    for ax, (_, draw) in zip(axes.flat, panels):
        draw(ax)
    for ax in list(axes.flat)[len(panels):]:
        ax.axis("off")
    fig.tight_layout(h_pad=4.5)
    fig.savefig(out_dir / "overview.png", dpi=130)
    plt.close(fig)
    print(f"Figures written to {out_dir.resolve()}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("path", nargs="?", type=Path, default=Path("curated/candidates.jsonl"))
    ap.add_argument("--figs", type=Path, help="Also write PNG figures to this folder (needs matplotlib)")
    ap.add_argument("--split", choices=["train", "test"], help="Only candidates from this split")
    ap.add_argument("--no-text", action="store_true", help="Skip the text report")
    args = ap.parse_args()

    if not args.path.exists():
        sys.exit(f"Not found: {args.path}")
    by_setup = load(args.path, args.split)
    if not by_setup:
        sys.exit("No candidates found" + (f" for split '{args.split}'" if args.split else "") + ".")
    if not args.no_text:
        text_report(by_setup)
    if args.figs:
        make_figures(by_setup, args.figs)


if __name__ == "__main__":
    main()