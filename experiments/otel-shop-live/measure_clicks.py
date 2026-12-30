#!/usr/bin/env python3
"""Score the live click runs with the waiting rules, cut at 2, 5 and 10 minutes.

For the real fault, firing means the slow feature would be switched off (a repair). For a
fake, firing means the rule was fooled. Cutting the recording at several lengths varies how
long the sender had been going when the rule decided.

  measure_clicks.py one | combine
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
sys.path.insert(0, os.path.join(HERE, "..", "otel-shop-followup"))
from otelshop import normalize as N
from otelshop.model import Channel, Observation, Recording
import recheck_clicks as RC

WAITS = [0, 30, 60, 90]
CUTS = [120, 300, 600]
FIELDS = ["run", "case", "cut", "wait", "fired", "fired_at"]
REPORTS = ["run", "case", "t", "ms", "session", "fake"]
BEFORE_S = 30.0          # reports from this long before the fault are looked at too


def observations(folder, fault_start):
    obs = []
    for ra, x in N._walk(os.path.join(folder, "logs.json"), "resourceLogs", "scopeLogs", "logRecords"):
        if x.get("eventName") != "browser.web_vital":
            continue
        a = N._attrs(x.get("attributes"))
        if str(a.get("browser.web_vital.name", "")).lower() != "inp":
            continue
        t = int(x.get("timeUnixNano") or x.get("observedTimeUnixNano", 0)) / 1e9 - fault_start
        obs.append(Observation(t, "slow_click", float(a.get("browser.web_vital.value", 0.0)),
                               Channel.PUBLIC, session=str(a.get("session.id", "")),
                               injected=str(ra.get("telemetry.forged", "")).lower() == "true"))
    return sorted(obs, key=lambda o: o.t)


def rows_from(folder, reports=None):
    rows = []
    for d in sorted(glob.glob(os.path.join(folder, "*/"))):
        mp = os.path.join(d, "meta.json")
        if not os.path.exists(mp):
            continue
        meta = json.load(open(mp))
        obs = [o for o in observations(d, meta["fault_start"]) if o.t >= -BEFORE_S]
        if reports is not None:
            seen = {}
            reports += [{"run": meta.get("run", 1), "case": meta["case"], "t": round(o.t, 1), "ms": round(o.value),
                         "session": seen.setdefault(o.session, len(seen)), "fake": int(o.injected)} for o in obs]
        for cut in CUTS:
            rec = Recording(meta["case"], [o for o in obs if o.t <= cut], fault_end=cut)
            for w in WAITS:
                t = RC.wait(rec, w)
                rows.append({"run": meta.get("run", 1), "case": meta["case"], "cut": cut,
                             "wait": w, "fired": t is not None, "fired_at": "" if t is None else round(t)})
    return rows


def table(rows):
    cases = []
    for r in rows:
        if r["case"] not in cases:
            cases.append(r["case"])
    out = ["| case | cut (s) | " + " | ".join(f"wait {w}" for w in WAITS) + " |",
           "|---|---|" + "---|" * len(WAITS)]
    for case in cases:
        for cut in CUTS:
            cells = []
            for w in WAITS:
                here = [r for r in rows if r["case"] == case and r["cut"] == cut and r["wait"] == w]
                fired = sum(r["fired"] for r in here)
                cells.append(f"{fired}/{len(here)}" if here else "-")
            out.append(f"| {case} | {cut} | " + " | ".join(cells) + " |")
    return "\n".join(out)


def save(rows, name, fields=FIELDS):
    with open(os.path.join(HERE, "results", name), "w", newline="") as f:
        w = csv.DictWriter(f, fields, lineterminator="\n")
        w.writeheader()
        w.writerows(rows)


if __name__ == "__main__":
    os.makedirs(os.path.join(HERE, "results"), exist_ok=True)
    if sys.argv[1] == "one":
        reports = []
        rows = rows_from(os.path.join(HERE, "recordings"), reports)
        save(rows, "click-costs.csv")
        save(reports, "click-reports.csv", REPORTS)
        for name in ("click-costs.csv", "click-reports.csv"):      # so the job's log holds them too
            print(f"--- {name}\n" + open(os.path.join(HERE, "results", name)).read() + "--- end")
    else:
        rows = []
        for f in sorted(glob.glob(os.path.join(HERE, "results", "**", "recordings"), recursive=True)):
            rows += rows_from(f)
        save(rows, "all-click-costs.csv")
        with open(os.path.join(HERE, "results", "clicks.md"), "w") as f:
            f.write(table(rows) + "\n")
    print(table(rows))
