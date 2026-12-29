#!/usr/bin/env python3
"""Measure every live queue run and build the cost table.

  measure.py one               one run in ./recordings  -> results/costs.csv
  measure.py combine           many runs under ./results -> results/all-costs.csv, costs.md
"""

import csv
import glob
import json
import os
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(HERE, "..", "otel-shop"))
from live import controller, costs
from otelshop import policies as P

if os.environ.get("LAG_THRESHOLD"):
    P.LAG_THRESHOLD = int(os.environ["LAG_THRESHOLD"])

FIELDS = ["run", "case", "load", "strength", "policy", "peak_lag", "seconds_long", "cleared_at",
          "action", "decision_at", "extra_worker_seconds"]
POLICIES = ["never", "at_once", "wait60", "gate"]


def rows_from(folder):
    rows = []
    for d in sorted(glob.glob(os.path.join(folder, "*/"))):
        meta_p = os.path.join(d, "meta.json")
        if not os.path.exists(meta_p):
            continue
        meta = json.load(open(meta_p))
        log = json.load(open(os.path.join(d, "decisions.json"))) if os.path.exists(os.path.join(d, "decisions.json")) else {"decisions": []}
        rec = controller.recording_so_far(os.path.join(d, "metrics.json"),
                                          meta["fault_start"], meta["end"])
        c = costs.costs(rec, log, window_end=meta["end"] - meta["fault_start"])
        c.update(run=meta.get("run", 1), case=meta["case"], load=meta["load"], strength=meta["strength"])
        rows.append({k: c.get(k, "") for k in FIELDS})
    return rows


def save(rows, name):
    with open(os.path.join(HERE, "results", name), "w", newline="") as f:
        w = csv.DictWriter(f, FIELDS, lineterminator="\n")
        w.writeheader()
        w.writerows(rows)


def med(xs):
    xs = [x for x in xs if x not in ("", None)]
    return f"{statistics.median(xs):.0f}" if xs else "-"


def table(rows):
    keys = []
    for r in rows:
        k = (r["case"], r["load"], r["strength"])
        if k not in keys:
            keys.append(k)
    out = ["| case | load | strength | policy | runs | peak lag | queue long (s) | cleared (s) | added workers | asked | worker-sec |",
           "|---|---|---|---|---|---|---|---|---|---|---|"]
    for case, load, strength in keys:
        for pol in POLICIES:
            here = [r for r in rows if r["case"] == case and r["load"] == load and r["strength"] == strength and r["policy"] == pol]
            if not here:
                continue
            add = sum(r["action"] == "add_workers" for r in here)
            ask = sum(r["action"] == "ask_person" for r in here)
            cleared = [r["cleared_at"] for r in here if r["cleared_at"] not in ("", None)]
            out.append(f"| {case} | {load} | {strength} | {pol} | {len(here)} | {med([r['peak_lag'] for r in here])} | {med([r['seconds_long'] for r in here])} "
                       f"| {med(cleared)} ({len(cleared)}/{len(here)}) | {add}/{len(here)} | {ask}/{len(here)} "
                       f"| {med([r['extra_worker_seconds'] for r in here])} |")
    return "\n".join(out)


if __name__ == "__main__":
    os.makedirs(os.path.join(HERE, "results"), exist_ok=True)
    if sys.argv[1] == "one":
        rows = rows_from(os.path.join(HERE, "recordings"))
        save(rows, "costs.csv")
    else:
        rows = []
        for f in sorted(glob.glob(os.path.join(HERE, "results", "**", "recordings"), recursive=True)):
            rows += rows_from(f)
        rows.sort(key=lambda r: (r["case"], r["load"], POLICIES.index(r["policy"]) if r["policy"] in POLICIES else 9, int(r["run"])))
        save(rows, "all-costs.csv")
        with open(os.path.join(HERE, "results", "costs.md"), "w") as f:
            f.write(table(rows) + "\n")
    print(table(rows))
