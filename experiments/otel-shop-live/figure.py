#!/usr/bin/env python3
"""Draw reports/cost_of_waiting.png and print the comparisons quoted in RESULTS.md.

Needs numpy, pandas, scipy and matplotlib. Reads reports/costs.csv, reads.csv and
click-costs.csv. Differences are of means, with 95% Welch intervals.
"""
import os

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd
from scipy import stats

D = os.path.join(os.path.dirname(os.path.abspath(__file__)), "reports")
c, r, k = (pd.read_csv(os.path.join(D, n + ".csv")) for n in ("costs", "reads", "click-costs"))
c = c[c.counted]
BUSY, ENDS = c[c.load == "busy"], {"d30": 30, "d60": 60, "d120": 120}
RULES = ["never", "at_once", "wait60", "gate", "capacity"]


def long(case, rule, strength=100):
    return BUSY[(BUSY.case == case) & (BUSY.strength == strength) & (BUSY.policy == rule)].seconds_long


def diff(a, b):
    q = stats.ttest_ind(a, b, equal_var=False).confidence_interval()
    return f"{a.mean() - b.mean():+.0f} s ({q.low:+.0f} to {q.high:+.0f})"


print("queue long, never-ending fault, strength 100")
for a, b in (("at_once", "never"), ("wait60", "never"), ("capacity", "never"), ("gate", "never"),
             ("wait60", "at_once"), ("capacity", "at_once"), ("capacity", "wait60")):
    print(f"  {a} against {b}: {diff(long('persist', a), long('persist', b))}")
for case in ENDS:
    print(f"  {case}, at_once against never: {diff(long(case, 'at_once'), long(case, 'never'))}")
e = BUSY[BUSY.case.isin(ENDS)].copy()
back = e[e.seconds_long > 0]
after = back.cleared_at - back.case.map(ENDS)
print(f"back to normal after the fault ended: {after.min():.1f} to {after.max():.1f} s, {len(back)} of {len(e)} runs")

pace = []
for key, g in r[(r.load == "busy") & (r.case == "persist")].groupby(["strength", "policy", "run"]):
    g = g.sort_values("t")
    rate = lambda x: (x.handled.iloc[-1] - x.handled.iloc[0]) / (x.t.iloc[-1] - x.t.iloc[0])
    pace.append(key + (rate(g[g.t < 0]), rate(g[(g.t >= 0) & (g.t <= 300)])))
pace = pd.DataFrame(pace, columns=["strength", "policy", "run", "before", "during"])
print("messages the one worker handled a second, gate runs\n",
      pace[pace.policy == "gate"].groupby("strength")[["before", "during"]].median().round(2))

plt.rcParams.update({"font.size": 8, "axes.titlesize": 9, "axes.labelsize": 9, "xtick.labelsize": 7, "ytick.labelsize": 7,
                     "legend.fontsize": 8, "legend.frameon": False, "axes.spines.top": False, "axes.spines.right": False,
                     "axes.titlelocation": "left"})
BLUE, ORANGE = "#1F5FA8", "#B4500F"
fig, ax = plt.subplots(1, 3, figsize=(7.05, 3.0), layout="constrained", gridspec_kw={"width_ratios": [1.12, 1.12, 1]})
for i, p in enumerate(RULES):
    v = np.sort(long("persist", p).to_numpy(float))
    ax[0].plot(i - .09 + (np.arange(len(v)) - (len(v) - 1) / 2) * .055, v, "o", ms=3, color=BLUE)
    h = stats.t.ppf(.975, len(v) - 1) * v.std(ddof=1) / len(v) ** .5
    ax[0].errorbar(i + .2, v.mean(), yerr=h, fmt="_", ms=7, mew=1.6, color="black", elinewidth=1)
ax[0].set(ylabel="Time the queue was long (s, of 300)", ylim=(-12, 325), title="Fault that never ends")
look = {"d30": (-.25, "o", "white", "30 s fault"), "d60": (0, "s", "#E9A777", "60 s fault"), "d120": (.25, "^", ORANGE, "120 s fault")}
for case, (dx, mark, face, name) in look.items():
    ax[1].plot([], [], mark, ms=4.5, mfc=face, mec=ORANGE, mew=.8, label=name)
    for i, p in enumerate(RULES):
        v = e[(e.case == case) & (e.policy == p)].extra_worker_seconds / 60
        ax[1].plot(i + dx, v.mean(), mark, ms=4.5, mfc=face, mec=ORANGE, mew=.8)
        if (v > 0).any():
            first = p == "at_once"
            at = (-3, 5, "right") if first and case == "d60" else (1, -11, "center") if first and case == "d120" else (0, 5, "center")
            ax[1].annotate(f"{(v > 0).sum()}/{len(v)}", (i + dx, v.mean()), xytext=at[:2], textcoords="offset points", ha=at[2], fontsize=7)
ax[1].set(ylim=(-.6, 19), yticks=[0, 5, 10, 15], ylabel="Extra worker-minutes per run (mean)", title="Faults that end alone")
ax[1].legend(loc="upper right", handletextpad=.2, borderaxespad=0)
for a in ax[:2]:
    a.set_xticks(range(5), ["Do\nnothing", "Act at\nonce", "Wait\n60 s", "Gate", "Capa-\ncity rule"])
    a.set_xlim(-.5, 4.5)
f = k[k.cut == 600].copy()
f["fake"] = f.case.str.startswith("fake")
f["cost"] = np.where(f.fake, 600 - f.fired_at, f.fired_at) / 60
for fake, col, mark, line in ((True, ORANGE, "D", "-"), (False, BLUE, "o", "--")):
    g = f[f.fake == fake].groupby("wait").cost.agg(["mean", "min", "max"])
    ax[2].plot(g.index, g["mean"], line, marker=mark, color=col, ms=4.5)
    ax[2].fill_between(g.index, g["min"], g["max"], color=col, alpha=.2, lw=0)
ax[2].text(45, 7.2, "Fake reports: feature\noff for nothing", color=ORANGE, ha="center", va="top")
ax[2].text(45, 3.2, "Real fault: shoppers\nstill on slow pages", color=BLUE, ha="center", va="center")
ax[2].set(ylim=(0, 10.6), xticks=[0, 30, 60, 90], xlim=(-6, 96), xlabel="Wait before acting (s)",
          ylabel="Estimated minutes, of 10", title="Slow-click reports")
for a, letter in zip(ax, "abc"):
    a.text(-.2, 1.02, letter, transform=a.transAxes, fontweight="bold", fontsize=10)
fig.savefig(os.path.join(D, "cost_of_waiting.png"), dpi=400, bbox_inches="tight")
