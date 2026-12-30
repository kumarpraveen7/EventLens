#!/usr/bin/env python3
"""The fewest fake click reports that make a waiting rule act, from the healthy shoppers
already recorded. No new runs: everything comes from reports/click-reports.csv.

The rule looks every 10 s at the last 60 s of browser reports. It calls clicks slow when at
least 10 sessions reported and the 75th percentile of each session's slowest click is over
500 ms, and it acts once that has held for the waiting time. The cheapest attack adds just
enough slow fake sessions to every look, each as late as it can still count. It assumes an
attacker who times this perfectly, so it is a floor. Busier shops are made by laying the
healthy recordings over each other.

Writes reports/attack-price.csv and reports/attack_price.png. Needs numpy, pandas, matplotlib.
"""
import math
import os
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [os.path.join(HERE, "..", "otel-shop-followup"), os.path.join(HERE, "..", "otel-shop")]
import recheck_clicks as RC
from otelshop import policies as P
from otelshop.model import Channel, Observation, Recording

END, WAITS, TRAFFIC = 600, list(range(0, 181, 10)), (1, 3, 10)
CHECK_EVERY = 97          # try this share of the attacks on the project's own rule


def needed(sessions, slow):
    """Fewest extra slow sessions that make one look read as slow."""
    f = 0
    while not (sessions + f >= P.MIN_SESSIONS and
               slow + f > sessions + f - math.ceil(.75 * (sessions + f))):
        f += 1
    return f


def cheapest(looks, need, window):
    """Cover every look: add what is missing at the last moment that still counts."""
    sent = []
    for t, f in zip(looks, need):
        have = sum(n for u, n in sent if u > t - window)
        if have < f:
            sent.append((t, f - have))
    return sent


def acts(crowd, sent, end, wait):
    obs = [Observation(t, "slow_click", ms, Channel.PUBLIC, session=s) for t, ms, s in crowd if t <= end]
    obs += [Observation(t, "slow_click", 900.0, Channel.PUBLIC, session=f"fake-{t}-{i}") for t, n in sent for i in range(n)]
    return RC.wait(Recording("attack", obs, fault_end=end), wait) is not None


def main():
    q = pd.read_csv(os.path.join(HERE, "reports", "click-reports.csv"))
    healthy = [g[["t", "ms", "session"]] for _, g in q[q.case.str.startswith("fake") & (q.fake == 0)].groupby(["case", "run"])]
    rng, rows, tried = np.random.default_rng(1), [], 0
    for m in TRAFFIC:
        picks = [(i,) for i in range(len(healthy))] if m == 1 else [tuple(range(10))] if m == 10 else \
            [tuple(rng.choice(len(healthy), m, replace=False)) for _ in range(10)]
        for pick, ids in enumerate(picks):
            g = pd.concat([healthy[i].assign(session=[f"{j}-{s}" for s in healthy[i].session]) for j, i in enumerate(ids)])
            crowd = [(float(t), float(ms), s) for t, ms, s in g.itertuples(index=False)]
            for window in (30, 60, 120) if m == 1 else (60,):
                looks = np.arange(math.ceil(window / 10) * 10, END + 1, 10.0)
                seen = []
                for t in looks:
                    w = g[(g.t > t - window) & (g.t <= t)].groupby("session").ms.max()
                    seen.append((len(w), int((w > P.SLOW_CLICK_MS).sum())))
                need = [needed(*x) for x in seen]
                for wait in WAITS:
                    n = wait // 10 + 1
                    for a in range(len(looks) - n + 1):
                        sent = cheapest(looks[a:a + n], need[a:a + n], window)
                        fakes, end = sum(x for _, x in sent), looks[a + n - 1]
                        rows.append((m, pick, window, wait, looks[a], seen[a][0], fakes))
                        if window == P.CLICK_WINDOW_S and fakes and len(rows) % CHECK_EVERY == 0:
                            tried += 1
                            assert acts(crowd, sent, end, wait), "the attack should work"
                            assert not acts(crowd, [(sent[0][0], sent[0][1] - 1)] + sent[1:], end, wait), "one fewer should not"
    o = pd.DataFrame(rows, columns=["traffic", "pick", "window", "wait", "start", "real_sessions", "fakes"])
    s = o.groupby(["window", "traffic", "wait"]).agg(real_sessions=("real_sessions", "median"), fakes=("fakes", "median"),
                                                    fakes_95=("fakes", lambda x: x.quantile(.95))).round(0).astype(int)
    s.to_csv(os.path.join(HERE, "reports", "attack-price.csv"))
    print(f"{tried} attacks tried on the project's own rule: all worked, and none with one fake fewer")
    print(s.loc[60].fakes.unstack("wait")[[0, 30, 50, 60, 90, 120, 180]].to_string())
    print(s.loc[60].fakes_95.unstack("wait")[[0, 30, 50, 60, 90, 120, 180]].to_string())
    print(s.loc[(slice(None), 1), :].fakes.unstack("wait")[[0, 30, 50, 60, 90, 120, 180]].to_string())

    plt.rcParams.update({"font.size": 8, "axes.labelsize": 9, "axes.titlesize": 9, "xtick.labelsize": 7, "ytick.labelsize": 7,
                         "axes.spines.top": False, "axes.spines.right": False, "axes.titlelocation": "left"})
    fig, ax = plt.subplots(1, 2, figsize=(7.05, 2.8), layout="constrained")
    look = {1: ("#1F5FA8", "-"), 3: ("#B4500F", "--"), 10: ("#444444", "-.")}
    for m, (col, line) in look.items():
        y = s.loc[(60, m)].fakes
        ax[0].plot(y.index, y, line, color=col, lw=1.6, marker="o", ms=2.5)
        ax[0].text(184, y.iloc[-1], f"{m}× traffic" if m > 1 else "shop as\nrecorded", color=col, va="center")
    ax[0].set(xlabel="Wait before acting (s)", ylabel="Fewest fake reports needed", title="Rule looks back 60 s",
              xticks=range(0, 181, 30), xlim=(-5, 232), ylim=(0, 600))
    for w, (col, line) in zip((30, 60, 120), look.values()):
        y = s.loc[(w, 1)].fakes
        ax[1].plot(y.index, y, line, color=col, lw=1.6, marker="o", ms=2.5, label=f"looks back {w} s")
    ax[1].set(xlabel="Wait before acting (s)", ylabel="Fewest fake reports needed", title="Shop as recorded",
              xticks=range(0, 181, 30), xlim=(-5, 185), ylim=(0, 65))
    ax[1].legend(frameon=False, loc="upper left")
    for a, letter in zip(ax, "ab"):
        a.text(-.14, 1.03, letter, transform=a.transAxes, fontweight="bold", fontsize=10)
    fig.savefig(os.path.join(HERE, "reports", "attack_price.png"), dpi=400, bbox_inches="tight")
    return fig


if __name__ == "__main__":
    main()
