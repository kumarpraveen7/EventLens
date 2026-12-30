"""What each decision cost on one live queue run, from its recording and decision log.

All times are seconds since the fault started. Every run is measured over the same stretch,
from the fault's start to WINDOW_S later; what happened before the fault only decides
whether the run may be counted at all (`problems`). One reading is the whole queue, all
parts added up (see controller.recording_so_far).
"""

from __future__ import annotations

import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))
from otelshop import policies as P
from otelshop.model import Channel, Recording, TARGET_GROUP

EXTRA_WORKERS = 3          # how many the repair starts
SCRAPE_S = 10.0            # the recorder reads Kafka every 10 s
WINDOW_S = 300.0
HEALTHY_MAX = 20           # most messages that may be waiting before the fault
HEALTHY_READINGS = 4       # readings needed in the minute before it


def _inside(rec, a=0.0, b=WINDOW_S):
    return sorted((o for o in rec.observations
                   if o.kind == "lag" and o.group == TARGET_GROUP
                   and o.channel == Channel.INSIDE and a <= o.t <= b), key=lambda o: o.t)


def problems(rec, members=None, log=None) -> list:
    """Why this run may not be counted; empty when it may."""
    why = []
    before = [o for o in _inside(rec, -1e9, 0.0) if o.t < 0]
    if len(before) < HEALTHY_READINGS:
        why.append(f"only {len(before)} readings before the fault")
    elif max(o.value for o in before) > HEALTHY_MAX:
        why.append(f"{max(o.value for o in before):.0f} already waiting before the fault")
    if len(_inside(rec)) < 0.8 * WINDOW_S / SCRAPE_S:
        why.append("readings missing during the run")
    d = first_decision(log or {})
    if members is not None:
        early = [n for t, n in members if t < 0]
        want = 1 + EXTRA_WORKERS if (log or {}).get("policy") == "four" else 1
        if not early or early[-1] != want:
            why.append(f"workers before the fault: {early[-1] if early else 'unknown'}, not {want}")
        if d and d["action"] == "add_workers" and max(n for _, n in members) < 1 + EXTRA_WORKERS:
            why.append("the extra workers never joined")
    return why


def seconds_long(rec) -> float:
    """How long the queue stood at or above the limit (each reading covers one scrape)."""
    return SCRAPE_S * sum(o.value >= P.LAG_THRESHOLD for o in _inside(rec))


def cleared_at(rec):
    """First reading back under the limit for good; 0 if never long, None if still long."""
    xs = _inside(rec)
    longs = [i for i, o in enumerate(xs) if o.value >= P.LAG_THRESHOLD]
    if not longs:
        return 0.0
    return None if longs[-1] == len(xs) - 1 else round(xs[longs[-1] + 1].t, 1)


def worst_wait(rec):
    """(longest time a message waited to be handled, was it still waiting at the end).

    A message that arrived by time t is handled once Kafka's committed count reaches the
    count of all messages that had arrived by t.
    """
    wait = {o.t: o.value for o in _inside(rec)}
    rows = [(r.t, r.done, r.done + wait[r.t]) for r in rec.record if r.t in wait]
    worst, open_end = 0.0, False
    for i, (t, _, arrived) in enumerate(rows):
        end = next((u for u, done, _ in rows[i:] if done >= arrived), None)
        d = (rows[-1][0] if end is None else end) - t
        if d > worst:
            worst, open_end = d, end is None
    return round(worst, 1), open_end


def rates(rec, a, b):
    """(arriving, handled) messages per second between the readings nearest a and b."""
    wait = {o.t: o.value for o in _inside(rec)}
    rows = [(r.t, r.done, r.done + wait[r.t]) for r in rec.record if r.t in wait and a <= r.t <= b]
    if len(rows) < 2:
        return None, None
    dt = rows[-1][0] - rows[0][0]
    return round((rows[-1][2] - rows[0][2]) / dt, 2), round((rows[-1][1] - rows[0][1]) / dt, 2)


def first_decision(log):
    return log["decisions"][0] if log.get("decisions") else None


def extra_worker_seconds(log) -> float:
    """Worker-seconds spent on the extra workers inside the window (0 if none were added)."""
    if log.get("policy") == "four":
        return WINDOW_S * EXTRA_WORKERS
    d = first_decision(log)
    if not d or d["action"] != "add_workers":
        return 0.0
    return round(max(0.0, WINDOW_S - d["t"]) * EXTRA_WORKERS, 1)


def costs(rec: Recording, log: dict) -> dict:
    d, xs = first_decision(log), _inside(rec)
    wait, still = worst_wait(rec)
    arriving, handled = rates(rec, 60.0, WINDOW_S)
    return {
        "policy": log.get("policy", ""),
        "peak_waiting": round(max((o.value for o in xs), default=0)),
        "end_waiting": round(xs[-1].value) if xs else "",
        "seconds_long": seconds_long(rec),
        "cleared_at": cleared_at(rec),
        "worst_wait_s": wait,
        "still_waiting_at_end": still,
        "arriving_per_s": arriving,
        "handled_per_s": handled,
        "action": d["action"] if d else "none",
        "decision_at": d["t"] if d else "",
        "extra_worker_seconds": extra_worker_seconds(log),
    }
