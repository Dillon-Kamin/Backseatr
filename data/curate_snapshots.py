#!/usr/bin/env python3
"""Curate Backseatr snapshots: view snapshot_1.png, then include or skip.

Included snapshots are copied to a curated folder as sample_001, sample_002, ...
containing the metadata json, snapshot_1.json, and snapshot_1.png. The original
folders are never modified or deleted.

Progress is saved after every decision in <dst>/curation_log.json, so you can quit
and rerun any time; only snapshots you have not decided on yet are shown (new
snapshots you collect later will show up automatically).

Keys:  Y / Enter = include    N / Space = skip    B / Left = undo last    Q / Esc = quit

Usage:
  pip install pillow
  python curate_snapshots.py --src "C:\\Users\\you\\.runelite\\backseatr\\snapshots" --dst curated
"""
import argparse
import json
import os
import shutil
import sys
import tkinter as tk
from pathlib import Path

try:
    from PIL import Image, ImageTk
except ImportError:
    sys.exit("This script needs Pillow. Install it with:  pip install pillow")

DEFAULT_SRC = Path.home() / ".runelite" / "backseatr" / "snapshots"
LOG_NAME = "curation_log.json"


def find_snapshot_dirs(src: Path, dst: Path) -> list[Path]:
    """Every folder under src that has snapshot_1.json and snapshot_1.png, oldest first."""
    dst = dst.resolve()
    dirs = []
    for json_path in src.rglob("snapshot_1.json"):
        d = json_path.parent
        resolved = d.resolve()
        if resolved == dst or dst in resolved.parents:
            continue  # ignore the curated folder itself
        if (d / "snapshot_1.png").exists():
            dirs.append(d)
    return sorted(dirs, key=lambda d: (d.name, str(d)))


def summarize(d: Path) -> str:
    """Best-effort one-line summary from snapshot_1.json (fields are skipped if missing)."""
    try:
        data = json.loads((d / "snapshot_1.json").read_text(encoding="utf-8"))
        parts = []
        loc = data.get("location") or {}
        if loc.get("regionId") is not None:
            parts.append(f"region {loc['regionId']}")
        target = ((data.get("player") or {}).get("interacting") or {}).get("name")
        if target:
            parts.append(f"target: {target}")
        xp = data.get("xpDeltaSinceLastSnapshot") or {}
        if xp:
            parts.append(f"top xp: {max(xp, key=xp.get)}")
        return " | ".join(parts)
    except Exception:
        return ""


def files_to_copy(d: Path) -> list[Path]:
    metadata = [f for f in d.glob("*.json") if "metadata" in f.name.lower()]
    return metadata + [d / "snapshot_1.json", d / "snapshot_1.png"]


class Curator:
    def __init__(self, root, src, dst, pending, log):
        self.root, self.src, self.dst = root, src, dst
        self.pending, self.log = pending, log
        self.index = 0
        self.history: list[str] = []  # keys decided this session, for undo
        self.photo = None
        self.max_size = (int(root.winfo_screenwidth() * 0.9), int(root.winfo_screenheight() * 0.72))

        root.title("Backseatr snapshot curation")
        self.info = tk.Label(root, font=("Segoe UI", 11), justify="left")
        self.info.pack(pady=(8, 0))
        self.summary = tk.Label(root, font=("Segoe UI", 10), fg="#555")
        self.summary.pack()
        self.image_label = tk.Label(root)
        self.image_label.pack(pady=6, expand=True)
        buttons = tk.Frame(root)
        buttons.pack(pady=8)
        tk.Button(buttons, text="Include (Y)", width=14, command=lambda: self.decide(True)).pack(side="left", padx=6)
        tk.Button(buttons, text="Skip (N)", width=14, command=lambda: self.decide(False)).pack(side="left", padx=6)
        tk.Button(buttons, text="Undo (B)", width=14, command=self.undo).pack(side="left", padx=6)
        root.bind("<Key>", self.on_key)
        self.show()

    # ---- helpers -------------------------------------------------------
    def key_for(self, d: Path) -> str:
        return d.relative_to(self.src).as_posix()

    def next_sample_number(self) -> int:
        numbers = [int(e["sample"].split("_")[1]) for e in self.log.values() if e["decision"] == "include"]
        return max(numbers, default=0) + 1

    def save_log(self) -> None:
        path = self.dst / LOG_NAME
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.log, indent=2), encoding="utf-8")
        os.replace(tmp, path)

    def counts(self) -> tuple[int, int]:
        included = sum(1 for e in self.log.values() if e["decision"] == "include")
        return included, len(self.log) - included

    # ---- display -------------------------------------------------------
    def show(self) -> None:
        included, skipped = self.counts()
        if self.index >= len(self.pending):
            self.image_label.configure(image="", text="All done!", font=("Segoe UI", 20))
            self.info.configure(text=f"No more snapshots. Included: {included}   Skipped: {skipped}")
            self.summary.configure(text="")
            return
        d = self.pending[self.index]
        img = Image.open(d / "snapshot_1.png")
        img.thumbnail(self.max_size)
        self.photo = ImageTk.PhotoImage(img)
        self.image_label.configure(image=self.photo, text="")
        remaining = len(self.pending) - self.index
        self.info.configure(
            text=f"{d.name}    |    remaining: {remaining}    included: {included}    skipped: {skipped}"
        )
        self.summary.configure(text=summarize(d))

    # ---- actions -------------------------------------------------------
    def decide(self, include: bool) -> None:
        if self.index >= len(self.pending):
            return
        d = self.pending[self.index]
        key = self.key_for(d)
        if include:
            sample = f"sample_{self.next_sample_number():03d}"
            target = self.dst / sample
            target.mkdir(parents=True, exist_ok=False)
            for f in files_to_copy(d):
                if f.exists():
                    shutil.copy2(f, target / f.name)
            self.log[key] = {"decision": "include", "sample": sample, "source": key}
        else:
            self.log[key] = {"decision": "skip", "sample": None, "source": key}
        self.save_log()
        self.history.append(key)
        self.index += 1
        self.show()

    def undo(self) -> None:
        if not self.history:
            return
        key = self.history.pop()
        entry = self.log.pop(key)
        if entry["decision"] == "include":
            shutil.rmtree(self.dst / entry["sample"], ignore_errors=True)  # removes the copy only
        self.save_log()
        self.index -= 1
        self.show()

    def on_key(self, event) -> None:
        k = event.keysym.lower()
        if k in ("y", "return"):
            self.decide(True)
        elif k in ("n", "space"):
            self.decide(False)
        elif k in ("b", "left"):
            self.undo()
        elif k in ("q", "escape"):
            self.root.destroy()


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--src", type=Path, default=DEFAULT_SRC, help="Folder containing snapshot folders")
    ap.add_argument("--dst", type=Path, default=Path("curated"), help="Where curated samples are copied")
    args = ap.parse_args()

    if not args.src.exists():
        sys.exit(f"Source folder not found: {args.src}")
    args.dst.mkdir(parents=True, exist_ok=True)

    log_path = args.dst / LOG_NAME
    log = json.loads(log_path.read_text(encoding="utf-8")) if log_path.exists() else {}

    all_dirs = find_snapshot_dirs(args.src, args.dst)
    pending = [d for d in all_dirs if d.relative_to(args.src).as_posix() not in log]
    print(f"Found {len(all_dirs)} snapshots, {len(log)} already decided, {len(pending)} to review.")
    if not pending:
        return

    root = tk.Tk()
    Curator(root, args.src, args.dst, pending, log)
    root.mainloop()


if __name__ == "__main__":
    main()
