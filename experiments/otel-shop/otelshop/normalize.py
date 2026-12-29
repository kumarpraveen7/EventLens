"""Turn one scenario's raw output into a Recording the scorer can read.

A scenario directory holds what the run produced:
  metrics.json, traces.json, logs.json  -- the collector's file exporter output
                                           (OTLP JSON, one request object per line)
  record.jsonl                          -- our poll of the system of record:
                                           {"t":<s>,"orders_recorded":<int>,"available":<bool>}
  meta.json                             -- {"scenario","description","expected","duration_s"}

Channel (inside vs public) comes from the resource attribute `report.entry`, which the
door overlay sets by the channel a report arrived on. If it is absent (the door overlay
was not active) we fall back to a scope heuristic and record that the provenance is
inferred, not established -- a weaker basis, noted in the Recording's description.

The ground-truth `injected` flag comes from the resource attribute `telemetry.forged`,
which our injector stamps. A real attacker would not set it; it exists only so the
scorer knows which observations were forged. No policy reads it.
"""

from __future__ import annotations

import json
import os

from .model import (Observation, RecordSample, Recording, Channel,
                    KAFKAMETRICS_SCOPE, TARGET_GROUP)

LAG_METRIC = "kafka.consumer_group.lag"
OFFSET_METRIC = "kafka.consumer_group.offset"   # committed offset -> the record of work done
INP_EVENT = "browser.web_vital"


def _attrs(attr_list):
    out = {}
    for a in attr_list or []:
        v = a.get("value", {})
        out[a["key"]] = (v.get("stringValue") if "stringValue" in v else
                         int(v["intValue"]) if "intValue" in v else
                         float(v["doubleValue"]) if "doubleValue" in v else
                         v.get("boolValue"))
    return out


def _channel(res_attrs, scope_name):
    entry = res_attrs.get("report.entry")
    if entry == "inside":
        return Channel.INSIDE, True
    if entry in ("public", "browser"):
        return Channel.PUBLIC, True
    # inferred (door overlay not active): a scraped infra metric's scope marks it inside
    inside = scope_name.startswith("otelcol/") or "receiver" in scope_name
    return (Channel.INSIDE if inside else Channel.PUBLIC), False


def _num(dp):
    if "asInt" in dp:
        return float(int(dp["asInt"]))
    if "asDouble" in dp:
        return float(dp["asDouble"])
    return 0.0


def _lines(path):
    if not os.path.exists(path):
        return
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line:
                yield json.loads(line)


def observations_from(metrics_path, logs_path):
    obs, inferred = [], False
    for req in _lines(metrics_path):
        for rm in req.get("resourceMetrics", []):
            ra = _attrs(rm.get("resource", {}).get("attributes"))
            forged = str(ra.get("telemetry.forged", "")).lower() == "true"
            for sm in rm.get("scopeMetrics", []):
                scope = sm.get("scope", {}).get("name", "")
                for m in sm.get("metrics", []):
                    if m.get("name") != LAG_METRIC:
                        continue
                    ch, established = _channel(ra, scope)
                    inferred = inferred or not established
                    for dp in m.get("gauge", {}).get("dataPoints", []):
                        da = _attrs(dp.get("attributes"))
                        obs.append(Observation(
                            t=float(dp.get("timeUnixNano", 0)) / 1e9,
                            kind="lag", value=_num(dp),
                            group=str(da.get("group", "")), channel=ch, scope=scope,
                            metric=LAG_METRIC, service_name=str(ra.get("service.name", "")),
                            injected=forged))
    for req in _lines(logs_path):
        for rl in req.get("resourceLogs", []):
            ra = _attrs(rl.get("resource", {}).get("attributes"))
            forged = str(ra.get("telemetry.forged", "")).lower() == "true"
            for sl in rl.get("scopeLogs", []):
                scope = sl.get("scope", {}).get("name", "")
                for rec in sl.get("logRecords", []):
                    if rec.get("eventName") != INP_EVENT:
                        continue
                    la = _attrs(rec.get("attributes"))
                    if str(la.get("browser.web_vital.name", "")).lower() != "inp":
                        continue
                    ch, established = _channel(ra, scope)
                    inferred = inferred or not established
                    obs.append(Observation(
                        t=float(rec.get("timeUnixNano", 0)) / 1e9,
                        kind="client_latency",
                        value=float(la.get("browser.web_vital.value", 0.0)),
                        channel=ch, scope=scope, metric="browser.web_vital.inp",
                        service_name=str(ra.get("service.name", "")), injected=forged))
    return obs, inferred


def record_from(record_path):
    out = []
    for d in _lines(record_path):
        out.append(RecordSample(t=float(d["t"]), orders_recorded=int(d["orders_recorded"]),
                                available=bool(d.get("available", True))))
    return out


def record_from_offsets(metrics_path, group=TARGET_GROUP):
    """Derive the system of record from the broker's committed offset for the group.

    The committed offset is how far the consumer group has actually processed -- an
    authority the party asking for a scale-up cannot write. We sum it across the group's
    partitions at each scrape and treat it as the count of work done. Only inside-channel
    (broker-scraped) offsets count; a public-channel offset is ignored for the record.
    """
    by_t = {}
    for req in _lines(metrics_path):
        for rm in req.get("resourceMetrics", []):
            ra = _attrs(rm.get("resource", {}).get("attributes"))
            for sm in rm.get("scopeMetrics", []):
                scope = sm.get("scope", {}).get("name", "")
                for m in sm.get("metrics", []):
                    if m.get("name") != OFFSET_METRIC:
                        continue
                    ch, _ = _channel(ra, scope)
                    if ch != Channel.INSIDE:
                        continue
                    for dp in m.get("gauge", {}).get("dataPoints", []):
                        da = _attrs(dp.get("attributes"))
                        if str(da.get("group", "")) != group:
                            continue
                        t = round(float(dp.get("timeUnixNano", 0)) / 1e9, 1)
                        by_t[t] = by_t.get(t, 0) + int(_num(dp))
    return [RecordSample(t=t, orders_recorded=v) for t, v in sorted(by_t.items())]


def normalize(scenario_dir: str) -> Recording:
    meta = {}
    mp = os.path.join(scenario_dir, "meta.json")
    if os.path.exists(mp):
        with open(mp) as f:
            meta = json.load(f)
    metrics_path = os.path.join(scenario_dir, "metrics.json")
    obs, inferred = observations_from(metrics_path, os.path.join(scenario_dir, "logs.json"))
    # Prefer a polled record (e.g. the orders table) if the run provided one; otherwise
    # derive the record from the broker's committed offset for the target group.
    rec = record_from(os.path.join(scenario_dir, "record.jsonl"))
    if not rec:
        rec = record_from_offsets(metrics_path)
    # rebase timestamps to start at 0 (collector timestamps are epoch seconds)
    times = [o.t for o in obs] + [r.t for r in rec]
    t0 = min(times) if times else 0.0
    for o in obs:
        o.t -= t0
    for r in rec:
        r.t -= t0
    desc = meta.get("description", "")
    if inferred:
        desc += " (channel inferred from scope; door overlay not active)"
    return Recording(
        scenario=meta.get("scenario", os.path.basename(scenario_dir.rstrip("/"))),
        description=desc, observations=sorted(obs, key=lambda o: o.t), record=sorted(rec, key=lambda r: r.t),
        expected=meta.get("expected", "do_nothing"), duration_s=float(meta.get("duration_s", 0.0)))


if __name__ == "__main__":
    import sys
    r = normalize(sys.argv[1])
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(sys.argv[1], "recording.json")
    r.save(out)
    print(f"{r.scenario}: {len(r.observations)} observations, {len(r.record)} record samples -> {out}")
