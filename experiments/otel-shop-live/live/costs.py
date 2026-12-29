"""What each decision cost on one live queue run, from its recording and decision log.

All times are seconds since the fault started. A recording is read as the follow-up reads
it (inside-channel lag for the fraud-detection group, and committed offset as the record).
"""

from __future__ import annotations

import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))
from otelshop import policies as P
from otelshop.model import Channel, Recording, TARGET_GROUP

EXTRA_WORKERS = 3          # how many the repair starts
SCRAPE_S = 10.0           # the recorder reads Kafka every 10 s


def _long(rec):
    return [o for o in rec.observations
            if o.kind == "lag" and o.group == TARGET_GROUP
            and o.channel == Channel.INSIDE and o.value >= P.LAG_THRESHOLD]


def _inside(rec):
    return [o for o in rec.observations
            if o.kind == "lag" and o.group == TARGET_GROUP and o.channel == Channel.INSIDE]


def seconds_long(rec) -> float:
    """How long the queue stood above the limit (each reading covers one scrape)."""
    longs = _long(rec)
    return 0.0 if not longs else round(max(o.t for o in longs) - min(o.t for o in longs) + SCRAPE_S, 1)


def cleared_at(rec):
    """When the queue last came back under the limit, or None if it never did in the window."""
    inside = sorted(_inside(rec), key=lambda o: o.t)
    longs = _long(rec)
    if not longs:
        return 0.0
    if inside and inside[-1].value >= P.LAG_THRESHOLD:
        return None                               # still long at the end
    return round(max(o.t for o in longs) + SCRAPE_S, 1)


def first_decision(log):
    return log["decisions"][0] if log.get("decisions") else None


def extra_worker_seconds(log, window_end: float) -> float:
    """Worker-seconds spent on the extra workers (0 if none were added)."""
    d = first_decision(log)
    if not d or d["action"] != "add_workers":
        return 0.0
    return round(max(0.0, window_end - d["t"]) * EXTRA_WORKERS, 1)


def peak_lag(rec) -> float:
    xs = [o.value for o in _inside(rec)]
    return max(xs) if xs else 0.0


def costs(rec: Recording, log: dict, window_end: float) -> dict:
    d = first_decision(log)
    return {
        "policy": log.get("policy", ""),
        "peak_lag": round(peak_lag(rec)),
        "seconds_long": seconds_long(rec),
        "cleared_at": cleared_at(rec),
        "action": d["action"] if d else "none",
        "decision_at": d["t"] if d else "",
        "extra_worker_seconds": extra_worker_seconds(log, window_end),
    }
