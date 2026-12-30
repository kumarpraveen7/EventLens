#!/usr/bin/env python3
"""Watch the queue live and, when the chosen rule says so, really add workers.

Unlike the follow-up, which judged finished recordings, this runs beside the shop: every
10 seconds it reads the recorder's metrics file for the fraud-detection group's lag and
committed offset so far, applies ONE rule, and when the rule fires it runs the repair
command (which starts the extra workers). It then keeps watching so the recovery is
recorded. The rules are the same code the follow-up used, so a live decision matches the
one the recordings would give.

Usage:
  controller.py --policy never|at_once|wait60|gate|capacity|four --metrics FILE --fault-start EPOCH \\
                --until EPOCH --out FILE [--repair 'shell command']
"""

import argparse
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop-followup"))

from otelshop import normalize as N
from otelshop.model import Channel, Observation, RecordSample, Recording, TARGET_GROUP
import fixed_gate
from recheck import wait as queue_wait
from live import capacity
from otelshop import policies as P

if os.environ.get("LAG_THRESHOLD"):
    P.LAG_THRESHOLD = int(os.environ["LAG_THRESHOLD"])

LAG = "kafka.consumer_group.lag"
OFFSET = "kafka.consumer_group.offset"      # committed offset = the record of work done
BEFORE_S = 60.0                             # healthy minute before the fault


def _metrics(path):
    """Every metric in the file. The recorder may still be writing its last line; skip it."""
    with open(path) as f:
        for line in f:
            try:
                data = json.loads(line)
            except ValueError:
                continue
            for r in data.get("resourceMetrics", []):
                ra = N._attrs(r.get("resource", {}).get("attributes"))
                for s in r.get("scopeMetrics", []):
                    for m in s.get("metrics", []):
                        yield ra, m


def recording_so_far(metrics_path, fault_start, now, before=BEFORE_S):
    """Build a Recording from the recorder's metrics file, rebased so t=0 is the fault
    start, keeping readings from `before` seconds ahead of the fault up to 'now' (what the
    shop did while starting is not a normal pace). Inside-channel lag for the target group
    becomes the observations; the group's committed offset becomes the record.

    The queue has four parts. One reading is their TOTAL at one moment, never one part. A
    moment at which a part is missing from either figure is dropped, not counted as zero.
    """
    horizon = now - fault_start
    waiting, done = {}, {}
    for ra, m in _metrics(metrics_path):
        name = m.get("name")
        if name not in (LAG, OFFSET):
            continue
        ch = Channel(ra.get("report.entry", "public"))
        for p in next((m[k]["dataPoints"] for k in ("gauge", "sum") if k in m), []):
            a = N._attrs(p.get("attributes"))
            if a.get("group") != TARGET_GROUP or ch != Channel.INSIDE:
                continue
            t = int(p["timeUnixNano"]) / 1e9 - fault_start
            if t > horizon or t < -before:
                continue
            v = float(p.get("asInt", p.get("asDouble", 0)))
            part = str(a.get("partition", ""))
            (waiting if name == LAG else done).setdefault(round(t, 1), {})[part] = max(v, 0.0)
    parts = max((len(x) for x in waiting.values()), default=0)
    times = [t for t in sorted(waiting) if len(waiting[t]) == parts == len(done.get(t, {}))]
    return Recording(TARGET_GROUP,
                     [Observation(t, "lag", sum(waiting[t].values()), Channel.INSIDE, group=TARGET_GROUP)
                      for t in times],
                     [RecordSample(t, int(sum(done[t].values()))) for t in times],
                     fault_start=0.0, fault_end=horizon)


def decide(policy, rec):
    """(fire_workers, ask_person) for the recording so far."""
    if policy in ("never", "four"):          # "four" starts with the extra workers; no rule acts
        return False, False
    if policy == "at_once":
        return queue_wait(rec, 0) is not None, False
    if policy == "wait60":
        return queue_wait(rec, 60) is not None, False
    if policy == "gate":
        act, ask = fixed_gate.run(rec)
        return act is not None, ask is not None
    if policy == "capacity":
        act, ask = capacity.run(rec)
        return act is not None, ask is not None
    raise SystemExit("unknown policy " + policy)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--policy", required=True)
    ap.add_argument("--metrics", required=True)
    ap.add_argument("--fault-start", type=float, required=True)
    ap.add_argument("--until", type=float, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--repair", default="")
    a = ap.parse_args()

    log = {"policy": a.policy, "fault_start": a.fault_start, "decisions": []}
    acted = False
    while time.time() < a.until:
        now = time.time()
        fire = ask = False
        if os.path.exists(a.metrics):
            rec = recording_so_far(a.metrics, a.fault_start, now)
            fire, ask = decide(a.policy, rec)
        if not acted and (fire or ask):
            when = round(now - a.fault_start, 1)
            if fire:
                if a.repair:
                    subprocess.run(a.repair, shell=True, check=False)
                log["decisions"].append({"t": when, "action": "add_workers"})
                print(f"[{a.policy}] added workers at +{when}s", flush=True)
            else:
                log["decisions"].append({"t": when, "action": "ask_person"})
                print(f"[{a.policy}] asked a person at +{when}s (no action taken)", flush=True)
            acted = True        # one decision per run, then keep watching recovery
        time.sleep(10)

    with open(a.out, "w") as f:
        json.dump(log, f, indent=2)
    print(f"[{a.policy}] done; {len(log['decisions'])} decision(s) -> {a.out}", flush=True)


if __name__ == "__main__":
    main()
