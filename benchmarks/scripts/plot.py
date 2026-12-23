#!/usr/bin/env python3
"""Draws the README charts from the text run_all.sh saved.

Usage: plot.py <results dir> <image dir> <scale factor>
"""
import re
import sys
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

BLUE, ORANGE, AQUA, YELLOW = "#257de0", "#f47230", "#00b894", "#f2a600"
TEXT, MUTED, GRID = "#191919", "#666666", "#e5e5e5"
MEDIAN = r"\s+median\s+([\d.]+) ms"


def style(ax, title, ylabel):
    ax.set_title(title, loc="left", color=TEXT, fontsize=12)
    ax.set_ylabel(ylabel, color=MUTED)
    ax.tick_params(colors=MUTED, length=0)
    ax.grid(axis="y", color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    for side in ("top", "right", "left"):
        ax.spines[side].set_visible(False)
    ax.spines["bottom"].set_color(GRID)


def end_labels(ax, labels, gap):
    """Writes each line's name at its end, nudged apart so none overlap."""
    placed = []
    for y, x, text, colour in sorted(labels):
        y_text = max([y] + [p + gap for p in placed[-1:]])
        placed.append(y_text)
        ax.annotate(text, (x, y), xytext=(x, y_text), textcoords="data", va="center", color=colour,
                    annotation_clip=False)


def medians(text, pattern):
    return {m.groups()[:-1]: float(m.group(m.lastindex)) for m in re.finditer(pattern, text, re.M)}


def engines(results, out, sf):
    times = medians((results / "e1-engines.txt").read_text(), r"^(\S+) (ROW_BOXED|ROW_TUNED|VECTOR)" + MEDIAN)
    queries = list(dict.fromkeys(q for q, _ in times))
    fig, ax = plt.subplots(figsize=(8, 3.6), dpi=150)
    width = 0.38
    for i, (engine, colour) in enumerate((("ROW_BOXED", ORANGE), ("ROW_TUNED", BLUE))):
        ratios = [times[(q, engine)] / times[(q, "VECTOR")] for q in queries]
        xs = [k + (i - 0.5) * (width + 0.02) for k in range(len(queries))]
        ax.bar(xs, ratios, width, color=colour, label=f"vs {engine}")
        for x, r in zip(xs, ratios):
            ax.text(x, r + 0.3, f"{r:.1f}x", ha="center", fontsize=7, color=TEXT)
    ax.set_xticks(range(len(queries)), queries)
    style(ax, f"How many times faster VECTOR runs, one thread, SF{sf}", "times faster")
    ax.legend(frameon=False, labelcolor=TEXT, loc="upper right")
    fig.tight_layout()
    fig.savefig(out / "e1-engines.png")


def batch_sizes(results, out):
    times = medians((results / "e2-batch-size.txt").read_text(), r"^(\S+) batch (\d+)" + MEDIAN)
    fig, ax = plt.subplots(figsize=(8, 3.6), dpi=150)
    for q, colour in (("Q1", BLUE), ("Q6", ORANGE), ("Q3", AQUA)):
        sizes = sorted(int(s) for qq, s in times if qq == q)
        best = min(times[(q, str(s))] for s in sizes)
        ys = [times[(q, str(s))] / best for s in sizes]
        ax.plot(sizes, ys, color=colour, linewidth=2, marker="o", markersize=5, label=q)
    ax.legend(frameon=False, labelcolor=TEXT)
    ax.set_xscale("log", base=2)
    ax.set_yscale("log")
    ax.minorticks_off()
    ax.set_xticks(sizes, [str(s) for s in sizes])
    ax.set_yticks([1, 2, 5, 10, 20, 50], ["1x", "2x", "5x", "10x", "20x", "50x"])
    ax.set_xlabel("rows per batch", color=MUTED)
    style(ax, "Run time relative to each query's best batch size, SF0.1", "slower than best")
    fig.tight_layout()
    fig.savefig(out / "e2-batch-size.png")


def scaling(results, out, sf):
    times = medians((results / "e6-scaling-memory.txt").read_text(), r"^(.+?) (\d)t" + MEDIAN)
    fig, ax = plt.subplots(figsize=(8, 3.6), dpi=150)
    threads = [1, 2, 4, 8]
    ax.plot(threads, threads, color=MUTED, linewidth=1, linestyle="--")
    labels = [(8, 8.25, "linear", MUTED)]
    for q, colour in (("Q1", BLUE), ("Q6", ORANGE), ("Q14", AQUA), ("group 1.5M keys", YELLOW)):
        ys = [times[(q, "1")] / times[(q, str(t))] for t in threads]
        ax.plot(threads, ys, color=colour, linewidth=2, marker="o", markersize=5)
        labels.append((ys[-1], 8.25, q, TEXT))
    end_labels(ax, labels, 0.45)
    ax.set_xticks(threads)
    ax.set_xlabel("threads", color=MUTED)
    ax.set_xlim(0.8, 9.8)
    style(ax, f"Speedup over one thread, in memory, SF{sf}", "times faster")
    fig.tight_layout()
    fig.savefig(out / "e6-scaling.png")


def main():
    results, out, sf = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
    out.mkdir(parents=True, exist_ok=True)
    engines(results, out, sf)
    batch_sizes(results, out)
    scaling(results, out, sf)


if __name__ == "__main__":
    main()
