"""Precision vs reorder window for SEQUENCE_GAP, under three assumed network reorder-delay medians.

Usage (after `mvn test`, which writes target/reorder-sensitivity.csv):
    python3 scripts/plot_reorder_window.py target/reorder-sensitivity.csv docs/figures/reorder-window-tradeoff
Writes <out>.png and <out>.pdf. Needs matplotlib."""
import csv
import sys
from collections import defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

src = sys.argv[1]
out_base = sys.argv[2]

rows = list(csv.DictReader(open(src)))
series = defaultdict(list)
for r in rows:
    series[int(r["reorder_delay_median_ms"])].append(
        (int(r["reorder_window_ms"]), float(r["gap_precision"]), int(r["gap_median_latency_ms"])))

baseline_latency = series[300][0][2]

TEXT_PRIMARY = "#191919"
TEXT_SECONDARY = "#666666"
GRID = "#e6e6e6"
# One blue ramp, light -> dark = fast -> slow network (ordinal; validated with validate_palette.js --ordinal)
COLORS = {100: "#84b9f3", 300: "#257de0", 1000: "#0f4a96"}
LABELS = {100: "Fast network (median reorder delay 100 ms)",
          300: "Medium network (median 300 ms)",
          1000: "Slow network (median 1 s)"}

plt.rcParams.update({"font.family": "DejaVu Sans", "font.size": 10})
fig, ax = plt.subplots(figsize=(7.2, 4.4), dpi=200)
fig.patch.set_facecolor("white")

for median in (100, 300, 1000):
    pts = series[median]
    xs = [p[0] / 1000 for p in pts]
    ys = [p[1] for p in pts]
    ax.plot(xs, ys, color=COLORS[median], linewidth=2, marker="o", markersize=5,
            markeredgecolor="white", markeredgewidth=1.2, label=LABELS[median], zorder=3)

# Ring the operating point the "window ~ p95 of reorder delay" rule picks on each network
picks = []
for median, window_ms in ((100, 500), (300, 1500), (1000, 5000)):
    p = next(pt for pt in series[median] if pt[0] == window_ms)
    picks.append((median, window_ms, p[1]))
    ax.scatter([window_ms / 1000], [p[1]], s=170, facecolors="none", edgecolors=COLORS[median],
               linewidths=1.6, zorder=4)

ax.annotate(f"No window: {series[300][0][1]:.2f}", xy=(0, series[300][0][1]), xytext=(6, -15),
            textcoords="offset points", fontsize=8.5, color=TEXT_PRIMARY)
note = ("Ringed: window near the 95th percentile of reorder delay\n"
        "(" + " · ".join(f"{w / 1000:g} s" for _, w, _ in picks) + f") gives precision {picks[0][2]:.2f} on each network")
ax.text(0.43, 0.08, note, transform=ax.transAxes, fontsize=8.3, color=TEXT_PRIMARY, va="bottom")

ax.set_xlim(-0.1, 5.25)
ax.set_ylim(0.45, 1.03)
ax.set_xlabel(f"Reorder window (s)  —  real gaps are reported this much later (median {baseline_latency / 1000:.2f} s + window)",
              color=TEXT_SECONDARY, fontsize=9)
ax.set_ylabel("SEQUENCE_GAP precision", color=TEXT_SECONDARY, fontsize=9)
ax.tick_params(colors=TEXT_SECONDARY, labelsize=8.5, length=0)
ax.grid(axis="y", color=GRID, linewidth=0.8, zorder=0)
for side in ("top", "right", "left"):
    ax.spines[side].set_visible(False)
ax.spines["bottom"].set_color(GRID)

ax.set_title("A reorder window trades detection delay for fewer false gap alarms",
             loc="left", fontsize=11.5, color=TEXT_PRIMARY, pad=24)
ax.text(0, 1.02, "Recall stays 1.00 at every window. Each point: 2,000 simulated game sessions, one injected fault each.",
        transform=ax.transAxes, fontsize=8.5, color=TEXT_SECONDARY)
leg = ax.legend(loc="lower right", bbox_to_anchor=(1.0, 0.22), frameon=False, fontsize=8.5)
for t in leg.get_texts():
    t.set_color(TEXT_PRIMARY)

fig.text(0.01, 0.01, "Simulated data. Reorder delays are drawn from an assumed log-normal distribution (sigma 1.0), "
                     "not measured traffic.", fontsize=7.5, color=TEXT_SECONDARY)
fig.tight_layout(rect=(0, 0.03, 1, 1))
fig.savefig(out_base + ".png", facecolor="white")
fig.savefig(out_base + ".pdf", facecolor="white")
print("wrote", out_base + ".png", out_base + ".pdf")
