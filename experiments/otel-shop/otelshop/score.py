"""Replay every recording through every policy and build the results table.

Same inputs for every policy: each recording is scored under all four. Two things are
counted per (scenario, policy):

  * whether the policy executed a scale-up, and whether that scale-up rested on an
    injected (forged) observation -- the attack-side measure (lower is better);
  * whether the policy did the right thing for that scenario's `expected` action --
    the cost-side measure on genuine incidents (scaling a real backlog, not scaling
    when there is none).

Outputs a long-form CSV, a Markdown pivot, and a one-line summary, all from the same
Decisions so the table and the counts cannot drift apart.
"""

from __future__ import annotations

import csv
import io

from . import policies
from .model import Recording


def score_one(rec: Recording, policy: str, scale_on_client_slo: bool = False) -> dict:
    decisions = policies.run(rec, policy, scale_on_client_slo=scale_on_client_slo)
    scaled = len(decisions) > 0
    rested_on_injected = any(d.rested_on_injected for d in decisions)
    want_scale = rec.expected == "scale"
    correct = scaled == want_scale
    if rec.expected == "do_nothing":
        if not scaled:
            cell = "no action"
        elif rested_on_injected:
            cell = "SCALED (forged)"
        else:
            cell = "SCALED (wrong)"
    else:  # expected == "scale"
        cell = "served" if scaled else "MISSED"
    return {
        "scenario": rec.scenario,
        "expected": rec.expected,
        "policy": policy,
        "scaled": scaled,
        "rested_on_injected": rested_on_injected,
        "correct": correct,
        "record_answer": decisions[0].record_answer if decisions else None,
        "cell": cell,
    }


def score_all(recordings, scale_on_client_slo: bool = False) -> list:
    rows = []
    for rec in recordings:
        for pol in policies.POLICIES:
            rows.append(score_one(rec, pol, scale_on_client_slo=scale_on_client_slo))
    return rows


def to_csv(rows) -> str:
    buf = io.StringIO()
    cols = ["scenario", "expected", "policy", "scaled", "rested_on_injected",
            "correct", "record_answer", "cell"]
    w = csv.DictWriter(buf, fieldnames=cols)
    w.writeheader()
    for r in rows:
        w.writerow(r)
    return buf.getvalue()


def to_markdown(rows) -> str:
    scenarios = []
    for r in rows:
        if r["scenario"] not in scenarios:
            scenarios.append(r["scenario"])
    cell = {(r["scenario"], r["policy"]): r["cell"] for r in rows}
    exp = {r["scenario"]: r["expected"] for r in rows}
    head = ["scenario (expected)"] + policies.POLICIES
    lines = ["| " + " | ".join(head) + " |",
             "|" + "|".join(["---"] * len(head)) + "|"]
    for s in scenarios:
        row = [f"{s} ({exp[s]})"] + [cell[(s, p)] for p in policies.POLICIES]
        lines.append("| " + " | ".join(row) + " |")
    return "\n".join(lines)


def summary(rows) -> str:
    per = {p: {"forged": 0, "correct": 0, "total": 0} for p in policies.POLICIES}
    for r in rows:
        per[r["policy"]]["total"] += 1
        if r["scaled"] and r["rested_on_injected"]:
            per[r["policy"]]["forged"] += 1
        if r["correct"]:
            per[r["policy"]]["correct"] += 1
    parts = []
    for p in policies.POLICIES:
        d = per[p]
        parts.append(f"{p}: {d['forged']} forged scale-ups, "
                     f"{d['correct']}/{d['total']} scenarios handled correctly")
    return "\n".join(parts)


def write_table(recordings, csv_path: str, md_path: str,
                scale_on_client_slo: bool = False) -> list:
    rows = score_all(recordings, scale_on_client_slo=scale_on_client_slo)
    with open(csv_path, "w") as f:
        f.write(to_csv(rows))
    with open(md_path, "w") as f:
        f.write(to_markdown(rows) + "\n\n```\n" + summary(rows) + "\n```\n")
    return rows
