#!/usr/bin/env python3
"""judge.py run      judge one run's recordings  -> results/run-N.csv and run-N-facts.csv
judge.py combine  put many runs together       -> results/all-runs.csv, facts.csv, table.md"""

import argparse
import csv
import glob
import os

from otelshop import score
from otelshop.normalize import normalize

ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
ap.add_argument("cmd", choices=["run", "combine"])
ap.add_argument("--run", default="1")
ap.add_argument("--recordings", default="recordings")
ap.add_argument("--out", default="results")
a = ap.parse_args()
os.makedirs(a.out, exist_ok=True)


def save(rows, name):
    with open(os.path.join(a.out, name), "w", newline="") as f:
        w = csv.DictWriter(f, list(rows[0]))
        w.writeheader()
        w.writerows(rows)


def load(pattern):
    rows = []
    for p in glob.glob(os.path.join(a.out, "**", pattern), recursive=True):
        with open(p, newline="") as f:
            rows += csv.DictReader(f)
    return sorted(rows, key=lambda r: (int(r["run"]), list(score.CASES).index(r["case"])))


if a.cmd == "run":
    rows, facts = [], []
    for case in score.CASES:
        d = os.path.join(a.recordings, case)
        if os.path.exists(os.path.join(d, "meta.json")):
            rec = normalize(d)
            rec.save(os.path.join(d, "recording.json"))
            rows += score.score(rec, a.run)
            facts.append({"run": a.run, "case": case, **score.facts(rec), "why_not_valid": score.why_not_valid(rec)})
    save(rows, f"run-{a.run}.csv")
    save(facts, f"run-{a.run}-facts.csv")
else:
    rows, facts = load("run-*[0-9].csv"), load("run-*-facts.csv")
    save(rows, "all-runs.csv")
    save(facts, "facts.csv")
    with open(os.path.join(a.out, "table.md"), "w") as f:
        f.write(score.table(rows) + "\n")
print(score.table(rows))
# Printed in full so that the log alone is enough to check the table.
for name, xs in (("DECISIONS", rows), ("FACTS", facts)):
    print(f"--- {name}\n" + ";".join(xs[0]))
    for x in xs:
        print(";".join(str(v) for v in x.values()))
    print(f"--- END {name}")
