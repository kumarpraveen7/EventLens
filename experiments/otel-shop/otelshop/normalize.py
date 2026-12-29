"""Turn the recorder's files for one case into a Recording.

meta.json holds the case name and three clock times: fault_start, fault_end, end.
Rules see everything up to fault_end. Reports after it are kept apart, to check that the
repair works.
"""

from __future__ import annotations

import json
import os

from .model import Channel, Observation, RecordSample, Recording, TARGET_GROUP


def _attrs(xs):
    out = {}
    for a in xs or []:
        v = a.get("value", {})
        out[a["key"]] = next(iter(v.values()), None)
    return out


def _walk(path, resource, scope, items):
    """Yield (resource attributes, item) for each metric or log record in the file."""
    if not os.path.exists(path):
        return
    with open(path) as f:
        for line in f:
            if line.strip():
                for r in json.loads(line).get(resource, []):
                    ra = _attrs(r.get("resource", {}).get("attributes"))
                    for s in r.get(scope, []):
                        for x in s.get(items, []):
                            yield ra, x


def normalize(folder: str) -> Recording:
    with open(os.path.join(folder, "meta.json")) as f:
        meta = json.load(f)
    obs, done = [], {}
    for ra, m in _walk(os.path.join(folder, "metrics.json"),
                       "resourceMetrics", "scopeMetrics", "metrics"):
        if m.get("name") not in ("kafka.consumer_group.lag", "kafka.consumer_group.offset"):
            continue
        channel = Channel(ra["report.entry"])       # always set by the recorder
        points = next((m[k]["dataPoints"] for k in ("gauge", "sum") if k in m), [])
        for p in points:
            a, t = _attrs(p.get("attributes")), int(p["timeUnixNano"]) / 1e9
            v = float(p.get("asInt", p.get("asDouble", 0)))
            if m["name"].endswith(".lag"):
                obs.append(Observation(t, "lag", v, channel, group=str(a.get("group", "")),
                                       injected="telemetry.forged" in ra))
            elif channel == Channel.INSIDE and a.get("group") == TARGET_GROUP:
                done[round(t, 1)] = done.get(round(t, 1), 0) + int(v)
    for ra, x in _walk(os.path.join(folder, "logs.json"),
                       "resourceLogs", "scopeLogs", "logRecords"):
        a = _attrs(x.get("attributes"))
        if x.get("eventName") != "browser.web_vital" or a.get("browser.web_vital.name") != "inp":
            continue
        t = int(x.get("timeUnixNano") or x["observedTimeUnixNano"]) / 1e9
        obs.append(Observation(t, "slow_click", float(a["browser.web_vital.value"]),
                               Channel(ra["report.entry"]), session=str(a.get("session.id", "")),
                               injected="telemetry.forged" in ra))
    t0 = min([o.t for o in obs] + list(done) + [meta["fault_start"]])
    end = meta["fault_end"] - t0
    for o in obs:
        o.t -= t0
    obs.sort(key=lambda o: o.t)
    return Recording(
        meta["case"], [o for o in obs if o.t <= end],
        [RecordSample(t - t0, v) for t, v in sorted(done.items()) if t - t0 <= end],
        [o for o in obs if o.t > end and o.kind == "slow_click"],
        meta["fault_start"] - t0, end)
