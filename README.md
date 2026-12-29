# EventLens

[![Reproduce the results](https://github.com/kumarpraveen7/EventLens/actions/workflows/reproduce.yml/badge.svg)](https://github.com/kumarpraveen7/EventLens/actions/workflows/reproduce.yml)

EventLens is a Spring Boot research prototype for **evidence-gated remediation in event-driven
systems**. Before a proposed corrective action is authorised, it checks who supplied the evidence,
whether the evidence is complete and corroborated, and what the application's own record says has
already happened.

Each repair receives one of three decisions:

| Decision | Meaning |
|---|---|
| **ALLOW** | Positive evidence supports authorising the repair; execution must still satisfy its preconditions. |
| **DENY** | Authoritative evidence shows that the effect has already happened. |
| **ESCALATE** | Evidence is incomplete, conflicting or insufficient; a person must decide. |

The research question is how to authorise corrective actions safely when telemetry may be missing,
delayed, inconsistent or deliberately forged. EventLens plans and authorises repairs; **the running
application does not execute live repairs**.

## First evaluated case study

The current implementation uses a real-time multiplayer Antakshari game built around Amazon IVS
Stage, IVS chat/custom events, EventBridge, SQS, Lambda and a backend moderator that is authoritative
for Android and iOS clients. Detection rules, repair types, reporter roles and the system-of-record
question are game-specific. [The evidence-gate design, §8](docs/evidence-gate.md#8-what-is-general-and-what-the-game-supplies)
separates the general principles from the four inputs supplied by a domain.

## How the evidence gate works

For each proposed repair, EventLens checks provenance and completeness, requires corroboration
appropriate to the repair's scope, and consults an authoritative record when safety depends on
whether an effect has already happened. A repair that reaches other players or shared infrastructure
needs evidence from the server or AWS; players agreeing with each other never replaces it.

The record returns `APPLIED`, `NOT_APPLIED` or `UNKNOWN`. A `NOT_APPLIED` answer counts only when its
watermark covers the relevant committed history. A stale replica, timeout, unavailable record or
missing watermark produces `UNKNOWN`, not proof of absence.

An approved repair carries preconditions and an idempotency key. Re-scoring must use the atomic
`rescoreIfUnscored(turn, key)` operation; an earlier `ALLOW` is not a guarantee that the operation
remains safe indefinitely.

**Current integration boundary:** the running app has no system of record connected, so it
escalates re-scoring decisions that need authoritative confirmation. `PostgresRecord` and
`PostgresGameServer` are exercised in a separate PostgreSQL 16 primary/replica testbed; they are
not wired into the running application or the original game backend.

## Evaluation highlights

The detailed methods, confidence intervals, per-seed tables and threats to validity are in the
research documents. These are headline results, not claims of production performance.

- **300 genuine simulated incidents:** with 10% telemetry loss, a telemetry-only guard approved
  524 unsafe re-scorings; the evidence gate approved none. Without an authoritative record, needed
  re-scorings were held for a person; with the simulated record, they were automated.
- **What the gate adds to simpler defences (ten seeds):** checking who sent each event and refusing
  to score a turn twice already leave an attacker only 2 of the 9 original repairs, the same two as
  with the gate. Both reach only the attacker's own phone. The gate is needed for what those checks
  can't see. If adding capacity were automatic, two backdated screen reports from one phone would
  trigger it in all 1,000 games without the gate and in none with it, and genuine slowdowns would
  get it as often (406 of 591 with the gate, 403 without). This part is modelled: the running plan
  leaves capacity to a person. For re-scoring alone, a stricter conditional write does as well as
  the gate ([§6.8](docs/evidence-gate.md#68-what-each-layer-stops-by-itself)).
- **Against an AIOpsShield-inspired masking baseline (ten seeds):** masking stopped none of the nine
  attacks. With the simulated record, the rules acted on a right cause in 80.9% of genuine incidents,
  against 69.3% with masking. Backgrounded-app diagnosis was equal (63.4%). This is an inspired
  baseline, not a reproduction of AIOpsShield.
- **PostgreSQL 16 testbed:** across five seeds and 1,000 turns, a telemetry-only guard approved all
  514 re-scorings of turns already scored; a plain yes/no replica guard approved 212. The
  watermark-aware gate approved none. Run through `rescoreIfUnscored`, none of these approvals scored
  a turn twice, with or without the gate. What that operation can't refuse is a score for a turn that
  should have none: without the gate all 200 such claims got one, and with it none did. The testbed
  also checks concurrent execution and duplicate delivery.
- **Search-based attacker:** up to 100,000 attempts per setting found five attack patterns absent
  from the initial hand-built suite. Those patterns were fixed and retained as tests. With the
  provenance door on, neither one player's app nor two colluding players then won any of 1,000
  healthy games or 1,000 genuine incidents, on ten seeds that played no part in the fixes
  (95% CI 0–0.4%).

Full results are in [docs/forgery.md](docs/forgery.md) and
[docs/evidence-gate.md](docs/evidence-gate.md).

## Run it

Requirements: Java 21 and Maven. Python 3 is needed for the demo. The standalone database testbed
needs PostgreSQL 16's server tools (`initdb`, `pg_ctl`, `pg_basebackup`) on the `PATH`.

Run the tests:

```bash
mvn test
```

Start the application in one terminal:

```bash
mvn spring-boot:run
```

Run the demo in a second terminal:

```bash
python3 scripts/demo.py
```

Reproduce the PostgreSQL primary/replica tests with:

```bash
./scripts/reproduce-pg-testbed.sh
```

See [docs/usage.md](docs/usage.md) for API examples, demo scenarios and event lifecycle details.
The GitHub Actions workflow runs the test suite and PostgreSQL reproduction on a fresh Java 21 /
PostgreSQL 16 runner and attaches commit-specific reports.

## Scope and limitations

- The implementation and empirical evaluation use one domain: the multiplayer game case study.
  Payments/refunds are an illustrative mapping, not a second implementation or experiment.
- The simulator and initial hand-built attacks were developed by the project author. Multiple
  seeds vary incidents and loss, but do not make the simulator independent.
- The PostgreSQL testbed uses one local primary and one streaming replica, with lag injected by
  pausing replay. It is not a production workload or the original game backend.
- `PostgresRecord` and `PostgresGameServer` are not configured in the running application, and the
  PostgreSQL driver is a test dependency only.
- A fault that only players' apps report, however many of them, always waits for a person. The
  simulated incidents contain none, so how often that would matter is not measured.
- The search-based attacker result assumes the provenance door is on, so that each event is tied to
  the channel and player that sent it. The door is opt-in. With it off, the attacker won all 100
  healthy games ([forgery.md §11](docs/forgery.md)).
- Queue redrive and replay safety still depend on the receiving consumer enforcing idempotency.

## Documentation

- [Evidence-gated remediation: policy, implementation and results](docs/evidence-gate.md)
- [Evaluation methodology and detection results](docs/evaluation.md)
- [Recovery experiments](docs/recovery.md)
- [Diagnosis experiments](docs/diagnosis.md)
- [Forgery and search-based attacker](docs/forgery.md)
- [Red-team brief](docs/red-team.md)
- [Antakshari event model](docs/antakshari-event-model.md)
- [Usage, API and demo](docs/usage.md)
- [Selected development history](docs/development-log.md)
