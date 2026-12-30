"""Judge the queue readings of the ten runs (reads.csv) under simple waiting rules.
Usage: python3 recheck.py   -> prints the table and writes decisions.csv"""

import copy
import csv
import os
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "otel-shop"))
import fixed_gate
from otelshop import policies as P
from otelshop.model import ADD_WORKERS, Channel, Observation, RecordSample, Recording, TARGET_GROUP


def load():
    recs = {}
    with open(os.path.join(HERE, "reads.csv"), newline="") as f:
        for r in csv.DictReader(f):
            rec = recs.setdefault((int(r["run"]), r["case"]), Recording(
                r["case"], fault_start=float(r["fault_start"]), fault_end=float(r["fault_end"])))
            if r["what"] == "waiting":
                rec.observations.append(Observation(
                    float(r["t"]), "lag", float(r["value"]), Channel.INSIDE, group=TARGET_GROUP))
            else:
                rec.record.append(RecordSample(float(r["t"]), int(r["value"])))
    return recs


def queue_rule(rec, policy):
    return next((d.t for d in P.run(rec, policy) if d.repair == ADD_WORKERS), None)


def wait(rec, seconds):
    """First look at which every reading for this long has shown a long queue."""
    t = P.TICK_S
    while t <= rec.fault_end + 1e-9:
        since = None
        for o in rec.observations:
            if o.t <= t:
                since = None if o.value < P.LAG_THRESHOLD else (o.t if since is None else since)
                last = o.t
        if since is not None and round(last - since) >= seconds:      # readings jitter by ms
            return t
        t += P.TICK_S
    return None


def without_progress(rec):
    kept, P._stalled = P._stalled, lambda rec, t: True
    try:
        return queue_rule(rec, "door_gate")
    finally:
        P._stalled = kept


RULES = {
    "act at once": lambda r: queue_rule(r, "door_ignore_clients"),
    "wait_30": lambda r: wait(r, 30),
    "wait_60": lambda r: wait(r, 60),
    "wait_90": lambda r: wait(r, 90),
    "gate_without_progress": without_progress,
    "gate": lambda r: queue_rule(r, "door_gate"),
}

if __name__ == "__main__":
    recs = load()
    # The two rules measured before must come out as they did then.
    with open(os.path.join(HERE, "../otel-shop/reports/all-runs.csv"), newline="") as f:
        for r in csv.DictReader(f):
            if r["rule"] in ("door_ignore_clients", "door_gate"):
                rec = recs[int(r["run"]), r["case"]]
                t = queue_rule(rec, r["rule"])
                assert (t is not None) == (ADD_WORKERS in r["repairs"]), r
                if r["repairs"] == ADD_WORKERS and not r["asked"]:
                    assert round(t - rec.fault_start) == int(r["seconds_after_fault"]), r
    rows = []
    for (run, case), rec in sorted(recs.items()):
        for name, rule in RULES.items():
            t = rule(rec)
            rows.append({"run": run, "case": case, "rule": name, "added_workers": t is not None,
                         "seconds_after_fault": "" if t is None else round(t - rec.fault_start)})
    with open(os.path.join(HERE, "decisions.csv"), "w", newline="") as f:
        w = csv.DictWriter(f, list(rows[0]), lineterminator="\n")
        w.writeheader()
        w.writerows(rows)
    print("| rule | real slow queue repaired | seconds after fault: median (range) | wrong repair, queue clears by itself | wrong repair, other 4 cases |")
    print("|---|---|---|---|---|")
    for name in RULES:
        got = lambda cs: [r for r in rows if r["rule"] == name and r["case"] in cs and r["added_workers"]]
        s = [r["seconds_after_fault"] for r in got(["slow_queue"])]
        others = got(["quiet", "fake_queue", "slow_clicks", "fake_clicks"])
        when = f"{statistics.median(s):.0f} ({min(s)} to {max(s)})" if s else "-"
        print(f"| {name} | {len(s)}/10 | {when} | {len(got(['queue_blip']))}/10 | {len(others)}/40 |")
    print("\nrun: messages done in the first 30 s (the gate's yardstick); seconds the self-clearing queue stayed long")
    for run in range(1, 11):
        done = recs[run, "slow_queue"].record
        long = [o.t for o in recs[run, "queue_blip"].observations if o.value >= P.LAG_THRESHOLD]
        print(f"{run}: {done[P.SUSTAIN_TICKS].done - done[0].done}; {round(long[-1] - long[0])}")
    print("recordings of any case with nothing done in the first 30 s:",
          [k for k, r in sorted(recs.items()) if r.record[P.SUSTAIN_TICKS].done == r.record[0].done])
    print("\n| the gate | real slow queue: added workers | asked a person only | did nothing | clears by itself: added workers | asked a person | asked, other 4 cases |")
    print("|---|---|---|---|---|---|---|")
    fixed = {k: fixed_gate.run(r) for k, r in sorted(recs.items())}
    first = {k: (queue_rule(r, "door_gate"), None) for k, r in sorted(recs.items())}
    for name, got in (("as measured", first), ("fixed", fixed)):
        q, b = [[got[run, c] for run in range(1, 11)] for c in ("slow_queue", "queue_blip")]
        rest = [v for (run, c), v in got.items() if c not in ("slow_queue", "queue_blip")]
        assert not any(a for a, _ in rest)
        n = lambda xs, f: sum(1 for a, k in xs if f(a, k))
        print(f"| {name} | {n(q, lambda a, k: a)}/10 | {n(q, lambda a, k: not a and k)}/10 | {n(q, lambda a, k: not a and not k)}/10 "
              f"| {n(b, lambda a, k: a)}/10 | {n(b, lambda a, k: k)}/10 | {n(rest, lambda a, k: k)}/40 |")
    since = lambda k, t: "-" if t is None else round(t - recs[k].fault_start)
    print("\nreal slow queue, seconds after fault. run: as measured; fixed adds workers; fixed asks")
    for run in range(1, 11):
        k = (run, "slow_queue")
        print(f"{run}: {since(k, first[k][0])}; {since(k, fixed[k][0])}; {since(k, fixed[k][1])}")
    print("self-clearing queue, runs where the fixed gate asks:", [r for r in range(1, 11) if fixed[r, "queue_blip"][1]])
    print("\nprogress figures cut off 45 s into the fault. run: as measured; fixed adds workers; fixed asks")
    for run in range(1, 11):
        k = (run, "slow_queue")
        r = copy.deepcopy(recs[k])
        r.record = [s for s in r.record if s.t <= r.fault_start + 45]
        a, b = fixed_gate.run(r)
        print(f"{run}: {since(k, queue_rule(r, 'door_gate'))}; {since(k, a)}; {since(k, b)}")
