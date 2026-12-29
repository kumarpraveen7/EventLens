#!/usr/bin/env python3
"""Watch the queue live and, when the chosen rule says so, really add workers.

Unlike the follow-up, which judged finished recordings, this runs beside the shop: every
10 seconds it reads the recorder's metrics file for the fraud-detection group's lag and
committed offset so far, applies ONE rule, and when the rule fires it runs the repair
command (which starts the extra workers). It then keeps watching so the recovery is
recorded. The rules are the same code the follow-up used, so a live decision matches the
one the recordings would give.

Usage:
  controller.py --policy never|at_once|wait60|gate --metrics FILE --fault-start EPOCH \\
                --until EPOCH --out FILE [--repair 'shell command']
"""

import argparse
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop-followup"))

from otelshop import normalize as N
from otelshop.model import Channel, Observation, RecordSample, Recording, TARGET_GROUP
import fixed_gate
from recheck import wait as queue_wait
from otelshop import policies as P

if os.environ.get("LAG_THRESHOLD"):
    P.LAG_THRESHOLD = int(os.environ["LAG_THRESHOLD"])

LAG = "kafka.consumer_group.lag"
OFFSET = "kafka.consumer_group.offset"      # committed offset = the record of work done


def recording_so_far(metrics_path, fault_start, now):
    """Build a Recording from the recorder's metrics file, rebased so t=0 is the fault
    start, keeping only readings up to 'now'. Inside-channel lag for the target group
    becomes the observations; the group's committed offset becomes the record.
    """
    horizon = now - fault_start
    obs, done = [], {}
    for ra, m in N._walk(metrics_path, "resourceMetrics", "scopeMetrics", "metrics"):
        name = m.get("name")
        if name not in (LAG, OFFSET):
            continue
        ch = Channel(ra.get("report.entry", "public"))
        for p in next((m[k]["dataPoints"] for k in ("gauge", "sum") if k in m), []):
            a = N._attrs(p.get("attributes"))
            if a.get("group") != TARGET_GROUP or ch != Channel.INSIDE:
                continue
            t = int(p["timeUnixNano"]) / 1e9 - fault_start
            if t > horizon:
                continue
            v = float(p.get("asInt", p.get("asDouble", 0)))
            if name == LAG:
                obs.append(Observation(t, "lag", v, ch, group=TARGET_GROUP))
            else:
                done[round(t, 1)] = done.get(round(t, 1), 0) + int(v)
    return Recording(TARGET_GROUP, sorted(obs, key=lambda o: o.t),
                     [RecordSample(t, d) for t, d in sorted(done.items())],
                     fault_start=0.0, fault_end=horizon)


def decide(policy, rec):
    """(fire_workers, ask_person) for the recording so far."""
    if policy == "never":
        return False, False
    if policy == "at_once":
        return queue_wait(rec, 0) is not None, False
    if policy == "wait60":
        return queue_wait(rec, 60) is not None, False
    if policy == "gate":
        act, ask = fixed_gate.run(rec)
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
