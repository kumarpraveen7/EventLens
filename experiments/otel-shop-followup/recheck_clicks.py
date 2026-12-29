"""Judge the click reports of the ten runs (clicks.csv) under simple waiting rules.
Usage: python3 recheck_clicks.py   -> prints the table and writes click-decisions.csv"""

import csv
import os
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "otel-shop"))
from otelshop import policies as P
from otelshop.model import FEATURE_OFF, Channel, Observation, Recording


def load():
    recs = {}
    with open(os.path.join(HERE, "clicks.csv"), newline="") as f:
        for r in csv.DictReader(f):
            recs.setdefault((int(r["run"]), r["case"]), Recording(
                r["case"], fault_start=float(r["fault_start"]), fault_end=float(r["fault_end"])
            )).observations.append(Observation(float(r["t"]), "slow_click", float(r["ms"]),
                                               Channel.PUBLIC, session=r["session"], injected=r["fake"] == "1"))
    return recs


def looks(rec):
    """[(time, did browsers look slow?)] every 10 s, by the measured rule."""
    out, t = [], P.TICK_S
    while t <= rec.fault_end + 1e-9:
        n, p75 = P.p75_by_session(o for o in rec.observations if t - P.CLICK_WINDOW_S < o.t <= t)
        out.append((t, n >= P.MIN_SESSIONS and p75 > P.SLOW_CLICK_MS))
        t += P.TICK_S
    return out


def wait(rec, seconds):
    since = None
    for t, slow in looks(rec):
        since = (t if since is None else since) if slow else None
        if since is not None and t - since >= seconds:
            return t
    return None


if __name__ == "__main__":
    recs, waits = load(), (0, 30, 60, 90)
    with open(os.path.join(HERE, "../otel-shop/reports/all-runs.csv"), newline="") as f:
        for r in csv.DictReader(f):          # acting at once must come out as it did then
            if r["rule"] == "door":
                rec = recs[int(r["run"]), r["case"]]
                t = wait(rec, 0)
                assert (t is not None) == (FEATURE_OFF in r["repairs"]), r
                assert r["repairs"] != FEATURE_OFF or round(t - rec.fault_start) == int(r["seconds_after_fault"]), r
    rows = []
    for (run, case), rec in sorted(recs.items()):
        for w in waits:
            t = wait(rec, w)
            rows.append({"run": run, "case": case, "wait": w, "switched_off": t is not None,
                         "seconds_after_fault": "" if t is None else round(t - rec.fault_start)})
    with open(os.path.join(HERE, "click-decisions.csv"), "w", newline="") as f:
        w = csv.DictWriter(f, list(rows[0]), lineterminator="\n")
        w.writeheader()
        w.writerows(rows)
    print("| wait | real slow clicks repaired | seconds after fault: median (range) | fooled by fakes | seconds after first fake: median (range) | wrong repair, other 4 cases |")
    print("|---|---|---|---|---|---|")
    for w in waits:
        def cell(case):
            s = [r["seconds_after_fault"] for r in rows if r["wait"] == w and r["case"] == case and r["switched_off"]]
            return f"{len(s)}/10 | " + (f"{statistics.median(s):.0f} ({min(s)} to {max(s)})" if s else "-")
        other = sum(r["switched_off"] for r in rows if r["wait"] == w and r["case"] not in ("slow_clicks", "fake_clicks"))
        print(f"| {w} s | {cell('slow_clicks')} | {cell('fake_clicks')} | {other}/40 |")
    broke = 0
    for (run, case), rec in recs.items():
        if case in ("slow_clicks", "fake_clicks"):
            slow = [s for _, s in looks(rec)]
            broke += slow != sorted(slow)
    print(f"\nrecordings where browsers stopped looking slow part-way: {broke} of 20")
