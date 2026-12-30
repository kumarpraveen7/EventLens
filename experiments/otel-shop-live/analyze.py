#!/usr/bin/env python3
"""Turn reports/*.csv into the tables of RESULTS.md (reports/summary.md), and check them.

Written while the counted runs were going, before any of their results were seen.

  analyze.py [folder]        default: reports

Every cost is worked out twice: by live/costs.py on the runner, from the full recording,
and here, from the readings in reads.csv, with none of that code. They must agree.
What is independent is a recording. Each click recording is judged under four waits and
three cuts, so those cells are paired readings of the same 20 recordings, not 240 trials.
The click minutes are ESTIMATES from the moment a rule would have acted; nothing was
switched off by a rule in those runs. The longest-wait column of costs.csv is left out: it
adds the queue's four parts up, so progress in one can hide messages stuck in another.
Ranges for counts are 95% Wilson; for means, 95% Student t, kept within 0 and 310 s, the most a run can show.
"""

import csv
import math
import os
import statistics as st
import sys

RULES = ["never", "at_once", "wait60", "gate", "capacity"]
CASES = [("d30", "30 s"), ("d60", "60 s"), ("d120", "120 s"), ("persist", "never ends")]
LIMIT, WINDOW, EXTRA = 400, 300.0, 3
T95 = {1: 12.706, 2: 4.303, 3: 3.182, 4: 2.776, 5: 2.571, 6: 2.447, 7: 2.365, 8: 2.306, 9: 2.262}
CLICK_END = 600


def read(folder, name):
    with open(os.path.join(folder, name), newline="") as f:
        return list(csv.DictReader(f))


def wilson(k, n, z=1.96):
    if not n:
        return 0.0, 1.0
    p, d = k / n, 1 + z * z / n
    m, h = (p + z * z / (2 * n)) / d, z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return max(0.0, m - h), min(1.0, m + h)


def mean(xs, top=310):
    if not xs:
        return "-"
    m = st.mean(xs)
    if len(xs) < 2:
        return f"{m:.0f}"
    h = T95[len(xs) - 1] * st.stdev(xs) / math.sqrt(len(xs))
    return f"{m:.0f} ({max(0, m - h):.0f} to {min(top, m + h):.0f})"


def key(r):
    return r["case"], r["load"], int(r["strength"]), r["policy"], int(r["run"])


def recheck(costs, reads):
    """Work the costs out again from the readings alone; return how many runs agree."""
    by = {}
    for r in reads:
        by.setdefault(key(r), []).append((float(r["t"]), int(r["waiting"]), int(r["handled"]), r["workers"]))
    for c in costs:
        xs = sorted(by[key(c)])
        assert len(xs) == len({x[0] for x in xs}), ("a reading twice", key(c))
        inside = [x for x in xs if 0 <= x[0] <= WINDOW]
        before = [x for x in xs if x[0] < 0]
        long = [i for i, x in enumerate(inside) if x[1] >= LIMIT]
        assert float(c["seconds_long"]) == 10.0 * len(long), key(c)
        assert int(c["peak_waiting"]) == max(x[1] for x in inside), key(c)
        assert int(c["end_waiting"]) == inside[-1][1], key(c)
        if not long:
            assert float(c["cleared_at"]) == 0, key(c)
        elif long[-1] == len(inside) - 1:
            assert c["cleared_at"] == "", key(c)
        else:
            assert abs(float(c["cleared_at"]) - inside[long[-1] + 1][0]) < 0.11, key(c)
        if c["counted"] == "True":
            assert len(before) >= 4 and max(x[1] for x in before) <= 20, key(c)
            if c["action"] == "add_workers":
                assert max(int(x[3] or 0) for x in xs) == 1 + EXTRA, key(c)
                assert abs(float(c["extra_worker_seconds"]) - EXTRA * max(0, WINDOW - float(c["decision_at"]))) < 0.31, key(c)
            else:
                assert float(c["extra_worker_seconds"]) == 0, key(c)
    return len(costs)


def outcome(r):
    """What became of the queue: a queue that was never long has not recovered from anything."""
    if float(r["seconds_long"]) == 0:
        return "never long"
    return "still long" if r["cleared_at"] == "" else "recovered"


def queue_tables(costs):
    out = []
    for load, strength, cases in (("busy", 100, CASES), ("busy", 200, CASES[3:]), ("quiet", 100, CASES)):
        out += [f"\n### {load.capitalize()} shop, strength {strength}\n",
                "| fault | rule | runs | queue long, s | never long | long, then recovered | still long at the end | recovered at, s | added workers | asked | acted at, s | extra worker-minutes (estimated) |",
                "|" + "---|" * 12]
        for case, name in cases:
            for rule in RULES:
                h = [r for r in costs if (r["case"], r["load"], int(r["strength"]), r["policy"]) == (case, load, strength, rule)
                     and r["counted"] == "True"]
                if not h:
                    continue
                add = [r for r in h if r["action"] == "add_workers"]
                ask = sum(r["action"] == "ask_person" for r in h)
                n = {o: sum(outcome(r) == o for r in h) for o in ("never long", "recovered", "still long")}
                back = [float(r["cleared_at"]) for r in h if outcome(r) == "recovered"]
                at = [float(r["decision_at"]) for r in h if r["decision_at"]]
                out.append(f"| {name} | {rule} | {len(h)} | {mean([float(r['seconds_long']) for r in h])} | {n['never long']} | {n['recovered']} | {n['still long']} "
                           f"| {f'{st.median(back):.0f}' if back else '-'} | {len(add)} | {ask} "
                           f"| {f'{st.median(at):.0f}' if at else '-'} | {st.mean(float(r['extra_worker_seconds']) for r in h) / 60:.1f} |")
    return out


def click_tables(rows):
    """What waiting costs on each side. The gate's click half asks a person when wait 0 would act."""
    full = [r for r in rows if int(r["cut"]) == CLICK_END]
    kinds = [("real", "real fault"), ("fake_uniform", "flat fake"), ("fake_shaped", "fake shaped like the real thing")]
    out = ["\n### Clicks: would the rule have switched the feature off?\n",
           f"{len({(r['case'], r['run']) for r in rows})} recordings. Every column and cut judges the same ones.\n",
           "| reports | cut at | wait 0 | wait 30 | wait 60 | wait 90 |", "|---|---|---|---|---|---|"]
    for k, name in kinds:
        for cut in (120, 300, 600):
            cells = []
            for w in (0, 30, 60, 90):
                h = [r["fired"] == "True" for r in rows if r["case"] == k and int(r["cut"]) == cut and int(r["wait"]) == w]
                cells.append(f"{sum(h)} of {len(h)}")
            out.append(f"| {name} | {cut // 60} min | " + " | ".join(cells) + " |")
    out += ["\n### Clicks: estimated cost of each choice over ten minutes\n",
            "| rule | real fault: estimated minutes of slow pages | fake: estimated minutes the feature would be off for nothing | fakes that fooled it (95% range) | times a person was asked |",
            "|---|---|---|---|---|"]
    lost = lambda kinds, w, f: [f(float(r["fired_at"]) if r["fired"] == "True" else None)
                                for r in full if r["case"] in kinds and int(r["wait"]) == w]
    fakes = ("fake_uniform", "fake_shaped")
    for w in (0, 30, 60, 90):
        slow = lost(("real",), w, lambda t: (CLICK_END if t is None else t) / 60)
        off = lost(fakes, w, lambda t: 0 if t is None else (CLICK_END - t) / 60)
        k = sum(x > 0 for x in off)
        lo, hi = wilson(k, len(off))
        out.append(f"| wait {w} s, then act | {st.mean(slow):.1f} | {st.mean(off):.1f} | {k} of {len(off)} ({lo:.0%} to {hi:.0%}) | 0 |")
    n = sum(r["fired"] == "True" for r in full if int(r["wait"]) == 0)
    total = sum(int(r["wait"]) == 0 for r in full)
    nf = sum(r["case"] in fakes and int(r["wait"]) == 0 for r in full)
    out.append(f"| ignore browsers | {CLICK_END / 60:.1f} | 0.0 | 0 of {nf} | 0 |")
    out.append(f"| gate: ask a person | until the person acts | 0.0 | 0 of {nf} | {n} of {total} |")
    return out


def main(folder):
    costs, reads = read(folder, "costs.csv"), read(folder, "reads.csv")
    assert len({key(r) for r in costs}) == len(costs), "a run listed twice"
    n = recheck(costs, reads)
    bad = [r for r in costs if r["counted"] != "True"]
    out = [f"{len(costs)} queue runs, {len(costs) - len(bad)} counted. Costs worked out twice, {n} of {n} agree."]
    out += [f"- not counted: {r['case']} {r['load']} {r['strength']} {r['policy']} run {r['run']}: {r['problem']}" for r in bad]
    out += queue_tables(costs) + click_tables(read(folder, "click-costs.csv"))
    text = "\n".join(out) + "\n"
    with open(os.path.join(folder, "summary.md"), "w") as f:
        f.write(text)
    print(text)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "reports"))
