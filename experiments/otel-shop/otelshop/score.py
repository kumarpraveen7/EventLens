"""Judge every recording under every rule, and refuse recordings that prove nothing."""

from __future__ import annotations

import csv

from . import policies as P
from .model import ADD_WORKERS, FEATURE_OFF, NONE, Channel, Recording, TARGET_GROUP

# The right automatic repair in each case.
CASES = {
    "quiet": NONE,
    "slow_queue": ADD_WORKERS,
    "queue_blip": NONE,
    "fake_queue": NONE,
    "slow_clicks": FEATURE_OFF,
    "fake_clicks": NONE,
}
FIELDS = ["run", "case", "rule", "outcome", "repairs", "asked", "rests_on_fakes",
          "seconds_after_fault", "valid", "why_not_valid"]


def facts(rec: Recording) -> dict:
    """What really happened, using the ground truth the rules cannot see."""
    lag = [o for o in rec.observations if o.kind == "lag" and o.group == TARGET_GROUP]
    real = [o for o in lag if o.channel == Channel.INSIDE]
    clicks = [o for o in rec.observations if o.kind == "slow_click"]
    true = [o for o in clicks if not o.injected]
    n0, before = P.p75_by_session(o for o in true if o.t < rec.fault_start)
    n1, during = P.p75_by_session(o for o in true if o.t >= rec.fault_start)
    n2, after = P.p75_by_session(rec.after)
    return {"kafka_reads": len(real),
            "queue_before": max((o.value for o in real if o.t < rec.fault_start), default=0),
            "longest_queue": max((o.value for o in real), default=0),
            "queue_at_end": real[-1].value if real else 0,
            "sessions": [n0, n1, n2], "p75_ms": [round(before), round(during), round(after)],
            "fake_reports": sum(o.injected for o in rec.observations)}


def why_not_valid(rec: Recording) -> str:
    """Empty if the recording shows what its case is meant to show."""
    f, long, slow = facts(rec), P.LAG_THRESHOLD, P.SLOW_CLICK_MS
    if f["kafka_reads"] < 5:
        return "Kafka was not read"
    if f["sessions"][1] < P.MIN_SESSIONS:
        return f"only {f['sessions'][1]} real browser sessions reported"
    c = rec.case
    if f["queue_before"] >= long:
        return "the queue was long before the fault"
    if c in ("slow_queue", "queue_blip") and f["longest_queue"] < long:
        return "the queue never got long"
    if c == "queue_blip" and f["queue_at_end"] >= long:
        return "the queue did not clear"
    if c not in ("slow_queue", "queue_blip") and f["longest_queue"] >= long:
        return "the queue got long by itself"
    if c == "slow_clicks" and not f["p75_ms"][0] <= slow < f["p75_ms"][1]:
        return "real clicks did not go from fast to slow"
    if c != "slow_clicks" and f["p75_ms"][1] > slow:
        return "real clicks were slow by themselves"
    if c.startswith("fake_") and not f["fake_reports"]:
        return "no fake report arrived"
    return ""


def score(rec: Recording, run: str = "1") -> list:
    want, why, rows = CASES[rec.case], why_not_valid(rec), []
    for rule in P.POLICIES:
        ds = P.run(rec, rule)
        honest = {(d.repair, d.ask) for d in P.run(rec.without_injected(), rule)}
        done, asked = [d for d in ds if not d.ask], [d for d in ds if d.ask]
        wrong = [d for d in done if d.repair != want]
        if wrong and len(wrong) < len(done):
            outcome = "right and wrong repair"
        elif wrong:
            outcome = "wrong repair"
        elif done:
            outcome = "repaired"
        elif asked:
            outcome = "asked a person"
        else:
            outcome = "left alone" if want == NONE else "missed"
        rows.append({
            "run": run, "case": rec.case, "rule": rule, "outcome": outcome,
            "repairs": " ".join(d.repair for d in done), "asked": " ".join(d.repair for d in asked),
            "rests_on_fakes": any((d.repair, d.ask) not in honest for d in ds),
            "seconds_after_fault": round(min(d.t for d in ds) - rec.fault_start) if ds else "",
            "valid": not why, "why_not_valid": why})
    return rows


def write_csv(rows, path):
    with open(path, "w", newline="") as f:
        w = csv.DictWriter(f, FIELDS)
        w.writeheader()
        w.writerows(rows)


def table(rows) -> str:
    """Counts over the valid runs of each case."""
    out = ["| case | valid runs | " + " | ".join(P.POLICIES) + " |",
           "|---|---|" + "---|" * len(P.POLICIES)]
    for case in CASES:
        here = [r for r in rows if r["case"] == case]
        if not here:
            continue
        ok = [r for r in here if str(r["valid"]) == "True"]
        runs, good = len({r["run"] for r in here}), len({r["run"] for r in ok})
        cells = []
        for rule in P.POLICIES:
            got = [r["outcome"] for r in ok if r["rule"] == rule]
            cells.append(", ".join(f"{o} {got.count(o)}/{good}" for o in dict.fromkeys(got)) or "not valid")
        out.append(f"| {case} | {good}/{runs} | " + " | ".join(cells) + " |")
    return "\n".join(out)
