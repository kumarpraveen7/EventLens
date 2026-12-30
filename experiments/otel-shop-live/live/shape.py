"""Derive the shape of real slow-click reports, so a fake can copy it.

Reads the saved real runs (../otel-shop-followup/clicks.csv), takes the INP values of
genuine reports during the fault in the slow_clicks case, and writes shape.json with those
values and the average reports per second. inject.py --shaped replays that shape, so a
shaped fake has the same spread and rate as the real fault, not a flat made-up value.
"""

import csv
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "..", "otel-shop-followup", "clicks.csv")


def build(src=SRC):
    ms, spans = [], {}
    for r in csv.DictReader(open(src)):
        if r["case"] != "slow_clicks" or r["fake"] == "1":
            continue
        t = float(r["t"])
        # genuine slow reports during the fault window (the followup rebased t into seconds)
        if float(r["ms"]) >= 500:
            ms.append(float(r["ms"]))
        key = r["run"]
        lo, hi = spans.get(key, (t, t))
        spans[key] = (min(lo, t), max(hi, t))
    total = sum(1 for r in csv.DictReader(open(src)) if r["case"] == "slow_clicks" and r["fake"] == "0")
    seconds = sum(hi - lo for lo, hi in spans.values()) or 1
    return {"ms": sorted(ms), "per_sec": round(total / seconds, 2)}


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "..", "shape.json")
    s = build()
    json.dump(s, open(out, "w"))
    print(f"shape: {len(s['ms'])} real slow values, {s['per_sec']}/s -> {out}")
