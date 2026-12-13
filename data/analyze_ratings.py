#!/usr/bin/env python3
"""Turn Eval-mode ratings into figures, tables and confidence intervals.

Reads   <curated>/ratings.jsonl  <curated>/candidates.jsonl  <curated>/split.json
Writes  <out>/*.png   <out>/results_summary.csv   and prints a text report

Usage:
  pip install matplotlib numpy
  python analyze_ratings.py --curated curated --out figs_ratings
  python analyze_ratings.py --contrasts "2-1,3-2,6-3,5-2,6-5,6-4"

How the statistics work
- The unit of analysis is the snapshot (test sample), not the comment. Each setup's candidates for
  one snapshot are averaged first, so every snapshot counts equally.
- 95% intervals come from a bootstrap that resamples snapshots with replacement.
- Comparisons between setups are paired: the difference is computed per snapshot, then bootstrapped.
  A comparison is called clear only when its interval excludes zero.
- Only snapshots rated for EVERY setup are used, so all setups are judged on identical snapshots.

Setup names starting with a number (1_..., 2_...) can be referred to by that number in --contrasts.
A contrast "a-b" means setup a minus setup b.
"""
import argparse
import csv
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

DIMS = ("context", "accuracy", "tone", "humor")
COLORS = ["#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac", "#008a17", "#6a4ce2", "#ec4647"]
SCORE_RAMP = ["#cfe3fa", "#9ec7f4", "#5ea3ec", "#257de0", "#134e8f"]  # one hue, light to dark = 1..5
INK, INK2, GRID, SURFACE = "#191919", "#666666", "#e6e6e6", "#ffffff"
RELEVANCE = ["relevant", "mixed", "irrelevant"]
DEFAULT_CONTRASTS = [
    ("2-1", "Refined prompt vs original prompt (no retrieval)"),
    ("3-2", "Adding retrieval (base model)"),
    ("6-3", "Fine-tuned vs base (both with retrieval)"),
    ("5-2", "Fine-tuned vs base (both without retrieval)"),
    ("6-5", "Adding retrieval (fine-tuned model)"),
    ("6-4", "Fine-tuned 4B vs teacher (both with retrieval)"),
]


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


# ----------------------------------------------------------------------------
# Loading
# ----------------------------------------------------------------------------
def load(curated: Path, split_name: str, rater):
    cands = {c["candidate_id"]: c for c in read_jsonl(curated / "candidates.jsonl")}
    split_path = curated / "split.json"
    splits = json.loads(split_path.read_text(encoding="utf-8")) if split_path.exists() else {}

    history = defaultdict(list)   # candidate_id -> ratings in file order
    relevance = {}                # sample -> latest retrieval judgement
    for r in read_jsonl(curated / "ratings.jsonl"):
        if rater is not None and r.get("rater") != rater:
            continue
        if r.get("type") == "eval_rating":
            history[r["candidate_id"]].append(r)
        elif r.get("type") == "eval_sample":
            relevance[r["sample"]] = r.get("retrieval")

    rows = []
    for cid, recs in history.items():
        c = cands.get(cid)
        if c is None:
            continue
        if splits and splits.get(c["sample"]) != split_name:
            continue
        last = recs[-1]
        scores = last.get("scores") or {}
        if not all(d in scores for d in DIMS):
            continue
        rows.append({
            "setup": c["setup_name"], "sample": c["sample"], "cid": cid,
            "scores": {d: int(scores[d]) for d in DIMS},
            "hall": bool(last.get("hallucination")), "desc": bool(last.get("description_wrong")),
            "rag": bool((c.get("setup") or {}).get("rag")),
        })
    return rows, relevance, history


def build_matrices(rows):
    setups = sorted({r["sample_setup"] if "sample_setup" in r else r["setup"] for r in rows})
    per_setup_samples = {s: {r["sample"] for r in rows if r["setup"] == s} for s in setups}
    common = sorted(set.intersection(*per_setup_samples.values())) if setups else []
    dropped = sorted(set.union(*per_setup_samples.values()) - set(common)) if setups else []
    rows = [r for r in rows if r["sample"] in common]
    index = {s: i for i, s in enumerate(setups)}
    sidx = {s: i for i, s in enumerate(common)}
    metrics = list(DIMS) + ["hall", "desc"]
    sums = {m: np.zeros((len(setups), len(common))) for m in metrics}
    counts = np.zeros((len(setups), len(common)))
    for r in rows:
        i, j = index[r["setup"]], sidx[r["sample"]]
        counts[i, j] += 1
        for d in DIMS:
            sums[d][i, j] += r["scores"][d]
        sums["hall"][i, j] += r["hall"]
        sums["desc"][i, j] += r["desc"]
    matrices = {m: sums[m] / np.maximum(counts, 1) for m in metrics}
    return setups, common, dropped, rows, matrices


# ----------------------------------------------------------------------------
# Statistics
# ----------------------------------------------------------------------------
class Boot:
    def __init__(self, n: int, reps: int, seed: int = 0):
        self.idx = np.random.default_rng(seed).integers(0, n, size=(reps, n))

    def ci(self, vec):
        means = vec[self.idx].mean(axis=1)
        return float(vec.mean()), float(np.percentile(means, 2.5)), float(np.percentile(means, 97.5))


def resolve_setup(token: str, setups):
    token = token.strip()
    if token in setups:
        return token
    hits = [s for s in setups if s.startswith(token + "_")]
    return hits[0] if len(hits) == 1 else None


def get_contrasts(spec, setups):
    labels = dict(DEFAULT_CONTRASTS)
    if spec:
        pairs = [(p.strip(), labels.get(p.strip())) for p in spec.split(",") if p.strip()]
    elif all(resolve_setup(a, setups) for pair, _ in DEFAULT_CONTRASTS for a in pair.split("-")):
        pairs = DEFAULT_CONTRASTS
    else:  # generic fallback: each setup against the one before it
        pairs = [(f"{setups[i]}|{setups[i - 1]}", None) for i in range(1, len(setups))]
    out = []
    for pair, label in pairs:
        a, b = pair.split("|") if "|" in pair else pair.split("-", 1)
        sa, sb = resolve_setup(a, setups), resolve_setup(b, setups)
        if sa is None or sb is None:
            print(f"Skipping contrast '{pair}': setup not found")
            continue
        out.append((sa, sb, label or f"{sa} vs {sb}"))
    return out


# ----------------------------------------------------------------------------
# Figures
# ----------------------------------------------------------------------------
def style(plt):
    plt.rcParams.update({
        "figure.facecolor": SURFACE, "axes.facecolor": SURFACE, "savefig.facecolor": SURFACE,
        "axes.edgecolor": GRID, "axes.labelcolor": INK2, "xtick.color": INK2, "ytick.color": INK2,
        "text.color": INK, "axes.titlecolor": INK, "axes.titleweight": "bold", "axes.titlesize": 11,
        "axes.titlelocation": "left", "font.size": 9, "axes.grid": True, "grid.color": GRID,
        "grid.linewidth": 0.8, "axes.axisbelow": True, "axes.spines.top": False,
        "axes.spines.right": False, "axes.spines.left": False,
    })


def make_figures(out: Path, setups, common, rows, matrices, boot, contrasts, relevance):
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        sys.exit("Figures need matplotlib:  pip install matplotlib")
    style(plt)
    out.mkdir(parents=True, exist_ok=True)
    S = len(setups)
    color = {s: COLORS[i % len(COLORS)] for i, s in enumerate(setups)}
    ypos = list(range(S))[::-1]
    n = len(common)
    h = max(3.0, 0.6 * S + 1.8)

    def save(fig, name):
        fig.savefig(out / name, dpi=150, bbox_inches="tight")
        plt.close(fig)

    # 1. mean scores with intervals ------------------------------------------------
    fig, axes = plt.subplots(1, 4, figsize=(15, h), sharey=True)
    for ax, d in zip(axes, DIMS):
        for y, s in zip(ypos, setups):
            m, lo, hi = boot.ci(matrices[d][setups.index(s)])
            ax.plot([lo, hi], [y, y], color=color[s], linewidth=2.5, solid_capstyle="round")
            ax.scatter([m], [y], s=46, color=color[s], edgecolor=SURFACE, linewidth=1.5, zorder=3)
            ax.text(m, y + 0.28, f"{m:.2f}", ha="center", fontsize=8, color=INK)
        ax.set_xlim(1, 5)
        ax.set_xticks([1, 2, 3, 4, 5])
        ax.set_title(d.capitalize())
        ax.grid(axis="y", visible=False)
    axes[0].set_yticks(ypos)
    axes[0].set_yticklabels(setups)
    axes[0].set_ylim(-0.6, S - 0.3)
    fig.suptitle(f"Mean rating per setup, 1 to 5 (95% interval, {n} test snapshots)", x=0.01, ha="left",
                 fontweight="bold", fontsize=12)
    fig.tight_layout()
    save(fig, "scores_by_setup.png")

    # 2. hallucination and wrong-description rates ---------------------------------
    fig, axes = plt.subplots(1, 2, figsize=(11, h), sharey=True)
    for ax, key, title in zip(axes, ("hall", "desc"),
                              ("Comments stating something false", "Descriptions that don't match the screen")):
        stats = [boot.ci(100 * matrices[key][setups.index(s)]) for s in setups]
        top = max(10.0, max(hi for _, _, hi in stats) * 1.3)
        for y, s, (m, lo, hi) in zip(ypos, setups, stats):
            ax.barh(y, m, color=color[s], height=0.6, edgecolor=SURFACE)
            ax.plot([lo, hi], [y, y], color=INK, linewidth=1.4)
            ax.text(max(hi, m) + top * 0.015, y, f"{m:.0f}%", va="center", fontsize=8.5)
        ax.set_xlim(0, top)
        ax.set_title(title)
        ax.set_xlabel("% of comments (lower is better; line = 95% interval)")
        ax.grid(axis="y", visible=False)
    axes[0].set_yticks(ypos)
    axes[0].set_yticklabels(setups)
    fig.tight_layout()
    save(fig, "error_rates.png")

    # 3. paired comparisons ---------------------------------------------------------
    if contrasts:
        panels = [(d, 1.0, f"{d.capitalize()} (higher is better)") for d in DIMS] + \
                 [("hall", 100.0, "False claims, points (lower is better)")]
        fig, axes = plt.subplots(1, len(panels), figsize=(16, max(3.2, 0.62 * len(contrasts) + 1.8)), sharey=True)
        cy = list(range(len(contrasts)))[::-1]
        for ax, (key, scale, title) in zip(axes, panels):
            for y, (a, b, _) in zip(cy, contrasts):
                diff = scale * (matrices[key][setups.index(a)] - matrices[key][setups.index(b)])
                m, lo, hi = boot.ci(diff)
                clear = lo > 0 or hi < 0
                ax.plot([lo, hi], [y, y], color=COLORS[0], linewidth=2.5, solid_capstyle="round")
                ax.scatter([m], [y], s=52, zorder=3, color=COLORS[0] if clear else SURFACE,
                           edgecolor=COLORS[0], linewidth=1.8)
            ax.axvline(0, color=INK2, linewidth=1)
            ax.set_title(title, fontsize=10)
            ax.grid(axis="y", visible=False)
        axes[0].set_yticks(cy)
        axes[0].set_yticklabels([lab for _, _, lab in contrasts])
        axes[0].set_ylim(-0.6, len(contrasts) - 0.4)
        fig.suptitle("Difference between setups on the same snapshots (95% interval; "
                     "filled dot = interval excludes zero)", x=0.01, ha="left", fontweight="bold", fontsize=12)
        fig.tight_layout()
        save(fig, "paired_differences.png")

    # 4. full score distributions ---------------------------------------------------
    fig, axes = plt.subplots(1, 4, figsize=(15, h + 0.4), sharey=True)
    for ax, d in zip(axes, DIMS):
        for y, s in zip(ypos, setups):
            vals = [r["scores"][d] for r in rows if r["setup"] == s]
            left = 0.0
            for score in range(1, 6):
                share = 100 * vals.count(score) / len(vals)
                ax.barh(y, share, left=left, color=SCORE_RAMP[score - 1], height=0.62,
                        edgecolor=SURFACE, linewidth=1.5)
                left += share
        ax.set_xlim(0, 100)
        ax.set_title(d.capitalize())
        ax.set_xlabel("% of comments")
        ax.grid(axis="y", visible=False)
    axes[0].set_yticks(ypos)
    axes[0].set_yticklabels(setups)
    handles = [plt.Rectangle((0, 0), 1, 1, color=SCORE_RAMP[i]) for i in range(5)]
    fig.legend(handles, ["1", "2", "3", "4", "5"], title="Score", ncol=5, frameon=False,
               loc="lower center", bbox_to_anchor=(0.5, -0.08))
    fig.tight_layout()
    save(fig, "score_distributions.png")

    # 5. retrieval relevance --------------------------------------------------------
    rated = {s: relevance.get(s) for s in common if relevance.get(s) in RELEVANCE}
    rag_rows = [r for r in rows if r["rag"] and rated.get(r["sample"])]
    if rated:
        fig, axes = plt.subplots(1, 2 if rag_rows else 1, figsize=(10 if rag_rows else 5, 3.4))
        axes = np.atleast_1d(axes)
        counts = Counter(rated.values())
        axes[0].bar(RELEVANCE, [counts[k] for k in RELEVANCE], color=COLORS[0], width=0.55, edgecolor=SURFACE)
        for i, k in enumerate(RELEVANCE):
            axes[0].text(i, counts[k] + 0.2, str(counts[k]), ha="center", fontsize=9)
        axes[0].set_title("Was the retrieved wiki text relevant?")
        axes[0].set_ylabel("snapshots")
        axes[0].grid(axis="x", visible=False)
        if rag_rows:
            rates, ns = [], []
            for k in RELEVANCE:
                sel = [r for r in rag_rows if rated[r["sample"]] == k]
                ns.append(len(sel))
                rates.append(100 * sum(r["hall"] for r in sel) / len(sel) if sel else 0)
            axes[1].bar(RELEVANCE, rates, color=COLORS[1], width=0.55, edgecolor=SURFACE)
            for i, (rate, cnt) in enumerate(zip(rates, ns)):
                axes[1].text(i, rate + 1, f"{rate:.0f}%\nn={cnt}", ha="center", fontsize=8.5)
            axes[1].set_ylim(0, max(rates + [10]) * 1.35)
            axes[1].set_title("False claims by retrieval quality (retrieval setups)")
            axes[1].set_ylabel("% of comments")
            axes[1].grid(axis="x", visible=False)
        fig.tight_layout()
        save(fig, "retrieval_relevance.png")

    # 6. tone vs humor --------------------------------------------------------------
    grid = np.zeros((5, 5), dtype=int)
    for r in rows:
        grid[r["scores"]["tone"] - 1, r["scores"]["humor"] - 1] += 1
    from matplotlib.colors import LinearSegmentedColormap
    cmap = LinearSegmentedColormap.from_list("blues", [SURFACE, COLORS[0]])
    fig, ax = plt.subplots(figsize=(4.6, 4.2))
    ax.imshow(grid, cmap=cmap, origin="lower")
    for i in range(5):
        for j in range(5):
            ax.text(j, i, grid[i, j], ha="center", va="center", fontsize=9,
                    color=SURFACE if grid[i, j] > grid.max() * 0.6 else INK)
    ax.set_xticks(range(5))
    ax.set_xticklabels([1, 2, 3, 4, 5])
    ax.set_yticks(range(5))
    ax.set_yticklabels([1, 2, 3, 4, 5])
    ax.set_xlabel("humor score")
    ax.set_ylabel("tone score")
    ax.grid(False)
    ax.set_title(f"Tone vs humor ({len(rows)} comments)")
    fig.tight_layout()
    save(fig, "tone_vs_humor.png")
    print(f"Figures written to {out.resolve()}")


# ----------------------------------------------------------------------------
# Text report and CSV
# ----------------------------------------------------------------------------
def report(setups, common, dropped, rows, matrices, boot, contrasts, history, relevance, out: Path):
    print(f"\nSnapshots rated for every setup: {len(common)}" +
          (f"   (excluded, not rated for all setups: {', '.join(dropped)})" if dropped else ""))
    print(f"Setups: {len(setups)}   Comments: {len(rows)}\n")

    header = f"{'setup':<30}" + "".join(f"{d:>19}" for d in DIMS) + f"{'false claims':>14}{'wrong desc':>12}"
    print(header)
    csv_rows = []
    for s in setups:
        i = setups.index(s)
        cells, record = [], {"setup": s, "snapshots": len(common),
                             "comments": sum(1 for r in rows if r["setup"] == s)}
        for d in DIMS:
            m, lo, hi = boot.ci(matrices[d][i])
            cells.append(f"{m:.2f} [{lo:.2f},{hi:.2f}]")
            record.update({f"{d}_mean": round(m, 3), f"{d}_lo": round(lo, 3), f"{d}_hi": round(hi, 3)})
        extra = []
        for key in ("hall", "desc"):
            m, lo, hi = boot.ci(100 * matrices[key][i])
            extra.append(f"{m:.0f}% [{lo:.0f},{hi:.0f}]")
            record.update({f"{key}_pct": round(m, 2), f"{key}_lo": round(lo, 2), f"{key}_hi": round(hi, 2)})
        print(f"{s:<30}" + "".join(f"{c:>19}" for c in cells) + f"{extra[0]:>14}{extra[1]:>12}")
        csv_rows.append(record)

    if contrasts:
        print("\nPaired differences (first minus second), mean [95% interval]; * = interval excludes zero")
        for a, b, label in contrasts:
            parts = []
            for key, scale, name in [(d, 1.0, d) for d in DIMS] + [("hall", 100.0, "false claims (pts)")]:
                diff = scale * (matrices[key][setups.index(a)] - matrices[key][setups.index(b)])
                m, lo, hi = boot.ci(diff)
                parts.append(f"{name} {m:+.2f} [{lo:+.2f},{hi:+.2f}]{'*' if lo > 0 or hi < 0 else ''}")
            print(f"  {label}\n    ({a} - {b})  " + "   ".join(parts))

    tone = np.array([r["scores"]["tone"] for r in rows], dtype=float)
    humor = np.array([r["scores"]["humor"] for r in rows], dtype=float)
    if len(rows) > 2 and tone.std() > 0 and humor.std() > 0:
        r = np.corrcoef(tone, humor)[0, 1]
        within = 100 * np.mean(np.abs(tone - humor) <= 1)
        print(f"\nTone vs humor: correlation {r:.2f}; within one point on {within:.0f}% of comments")

    # rater self-consistency from comments rated more than once
    again = [(recs[0], recs[-1]) for recs in history.values() if len(recs) > 1]
    if again:
        print(f"\nSelf-consistency on {len(again)} comments rated more than once (first vs latest rating):")
        for d in DIMS:
            diffs = np.array([abs(a["scores"][d] - b["scores"][d]) for a, b in again if d in a.get("scores", {})])
            print(f"  {d:<9} exact {100 * np.mean(diffs == 0):.0f}%   within 1: {100 * np.mean(diffs <= 1):.0f}%")
        hall = np.mean([bool(a.get("hallucination")) == bool(b.get("hallucination")) for a, b in again])
        print(f"  false-claim flag agreed on {100 * hall:.0f}%")

    rated = Counter(v for s, v in relevance.items() if s in set(common) and v)
    if rated:
        print("\nRetrieval relevance (snapshots): " + ", ".join(f"{k} {rated[k]}" for k in RELEVANCE))

    out.mkdir(parents=True, exist_ok=True)
    fields = list(csv_rows[0].keys())
    with (out / "results_summary.csv").open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=fields)
        w.writeheader()
        w.writerows(csv_rows)
    print(f"\nWrote {out / 'results_summary.csv'}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--curated", type=Path, default=Path("curated"))
    ap.add_argument("--out", type=Path, default=Path("figs_ratings"))
    ap.add_argument("--split", default="test", help="Which split's ratings to analyze")
    ap.add_argument("--rater", help="Only ratings by this rater (default: all)")
    ap.add_argument("--contrasts", help='Comparisons like "2-1,3-2,6-3" (a-b = setup a minus setup b)')
    ap.add_argument("--boot", type=int, default=5000, help="Bootstrap resamples")
    ap.add_argument("--no-figs", action="store_true")
    args = ap.parse_args()

    rows, relevance, history = load(args.curated, args.split, args.rater)
    if not rows:
        sys.exit("No Eval ratings found. Rate test samples in Eval mode first (and check --split/--rater).")
    setups, common, dropped, rows, matrices = build_matrices(rows)
    if len(common) < 2:
        sys.exit("Fewer than 2 snapshots are rated for every setup, so there is nothing to compare yet.")
    if len(common) < 15:
        print(f"Note: only {len(common)} snapshots; intervals will be wide.")
    boot = Boot(len(common), args.boot)
    contrasts = get_contrasts(args.contrasts, setups)
    report(setups, common, dropped, rows, matrices, boot, contrasts, history, relevance, args.out)
    if not args.no_figs:
        make_figures(args.out, setups, common, rows, matrices, boot, contrasts, relevance)


if __name__ == "__main__":
    main()
