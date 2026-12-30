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

FIELDS = ["run", "case", "load", "strength", "policy", "counted", "problem", "peak_waiting",
          "end_waiting", "seconds_long", "cleared_at", "worst_wait_s", "still_waiting_at_end",
          "arriving_per_s", "handled_per_s", "workers_end", "action", "decision_at",
          "extra_worker_seconds"]
READS = ["run", "case", "load", "strength", "policy", "t", "waiting", "handled", "workers"]
POLICIES = ["never", "four", "at_once", "wait60", "gate", "capacity"]


def members(path, fault_start):
    """[(seconds since the fault, workers in the group)], from Kafka's own count."""
    out = {}
    for ra, m in controller._metrics(path):
        if m.get("name") != "kafka.consumer_group.members" or ra.get("report.entry") != "inside":
            continue
        for p in next((m[k]["dataPoints"] for k in ("gauge", "sum") if k in m), []):
            if controller.N._attrs(p.get("attributes")).get("group") == controller.TARGET_GROUP:
                out[round(int(p["timeUnixNano"]) / 1e9 - fault_start, 1)] = int(p.get("asInt", p.get("asDouble", 0)))
    return sorted(out.items())


def rows_from(folder, reads=None):
    """One row a run; every reading behind it is added to `reads`."""
    rows = []
    for d in sorted(glob.glob(os.path.join(folder, "*/"))):
        meta_p = os.path.join(d, "meta.json")
        if not os.path.exists(meta_p):
            continue
        meta = json.load(open(meta_p))
        log = json.load(open(os.path.join(d, "decisions.json"))) if os.path.exists(os.path.join(d, "decisions.json")) else {"decisions": []}
        rec = controller.recording_so_far(os.path.join(d, "metrics.json"),
                                          meta["fault_start"], meta["end"])
        who = members(os.path.join(d, "metrics.json"), meta["fault_start"])
        why = costs.problems(rec, who, log)
        c = costs.costs(rec, log)
        key = dict(run=meta.get("run", 1), case=meta["case"], load=meta["load"], strength=meta["strength"])
        inside = [n for t, n in who if t <= costs.WINDOW_S]
        c.update(key, counted=not why, problem="; ".join(why), workers_end=inside[-1] if inside else "")
        if reads is not None:
            done, by_t = {r.t: r.done for r in rec.record}, dict(who)
            reads += [dict(key, policy=c["policy"], t=o.t, waiting=int(o.value), handled=done[o.t],
                           workers=by_t.get(o.t, "")) for o in rec.observations]
        rows.append({k: c.get(k, "") for k in FIELDS})
    return rows


def save(rows, name, fields=FIELDS):
    with open(os.path.join(HERE, "results", name), "w", newline="") as f:
        w = csv.DictWriter(f, fields, lineterminator="\n")
        w.writeheader()
        w.writerows(rows)


def med(xs):
    xs = [x for x in xs if x not in ("", None)]
    m = statistics.median(xs) if xs else None
    return "-" if m is None else f"{m:.1f}" if 0 < abs(m) < 10 else f"{m:.0f}"


def table(rows):
    keys = []
    for r in rows:
        k = (r["case"], r["load"], r["strength"])
        if k not in keys:
            keys.append(k)
    out = ["| case | load | strength | policy | counted | peak | at end | long (s) | cleared (s) | worst wait (s) | in/s | handled/s | added | asked | worker-sec |",
           "|" + "---|" * 15]
    for case, load, strength in keys:
        for pol in POLICIES:
            every = [r for r in rows if r["case"] == case and r["load"] == load and r["strength"] == strength and r["policy"] == pol]
            if not every:
                continue
            here = [r for r in every if r["counted"]]
            add = sum(r["action"] == "add_workers" for r in here)
            ask = sum(r["action"] == "ask_person" for r in here)
            cleared = [r["cleared_at"] for r in here if r["cleared_at"] not in ("", None)]
            out.append(f"| {case} | {load} | {strength} | {pol} | {len(here)}/{len(every)} | {med([r['peak_waiting'] for r in here])} | {med([r['end_waiting'] for r in here])} | {med([r['seconds_long'] for r in here])} "
                       f"| {med(cleared)} ({len(cleared)}/{len(here)}) | {med([r['worst_wait_s'] for r in here])} "
                       f"| {med([r['arriving_per_s'] for r in here])} | {med([r['handled_per_s'] for r in here])} | {add}/{len(here)} | {ask}/{len(here)} "
                       f"| {med([r['extra_worker_seconds'] for r in here])} |")
    return "\n".join(out)


if __name__ == "__main__":
    os.makedirs(os.path.join(HERE, "results"), exist_ok=True)
    if sys.argv[1] == "one":
        reads = []
        rows = rows_from(os.path.join(HERE, "recordings"), reads)
        save(rows, "costs.csv")
        save(reads, "reads.csv", READS)
        for name in ("costs.csv", "reads.csv"):          # so the job's log holds them too
            print(f"--- {name}\n" + open(os.path.join(HERE, "results", name)).read() + "--- end")
    else:
        rows, reads = [], []
        for f in sorted(glob.glob(os.path.join(HERE, "results", "**", "recordings"), recursive=True)):
            rows += rows_from(f, reads)
        rows.sort(key=lambda r: (r["case"], r["load"], POLICIES.index(r["policy"]) if r["policy"] in POLICIES else 9, int(r["run"])))
        save(rows, "all-costs.csv")
        save(reads, "all-reads.csv", READS)
        print("not counted:", [(r["case"], r["load"], r["strength"], r["policy"], r["run"], r["problem"])
                               for r in rows if not r["counted"]])
        with open(os.path.join(HERE, "results", "costs.md"), "w") as f:
            f.write(table(rows) + "\n")
    print(table(rows))
