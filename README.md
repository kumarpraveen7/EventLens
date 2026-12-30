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

## Start here

The project has two parts. The newer one is the shop experiments, on an application this project
didn't write.

| To see | Open |
|---|---|
| What was found | [Live experiment results](experiments/otel-shop-live/RESULTS.md) |
| What was expected beforehand | [Predictions](experiments/otel-shop-live/PREDICTIONS.md) |
| How the rules decide | [`policies.py`](experiments/otel-shop/otelshop/policies.py), [`recheck_clicks.py`](experiments/otel-shop-followup/recheck_clicks.py), [`capacity.py`](experiments/otel-shop-live/live/capacity.py) |
| How few fake reports are enough | [`attack_price.py`](experiments/otel-shop-live/attack_price.py) |
| What went wrong the first time | [First attempt](experiments/otel-shop-live/FIRST-ATTEMPT.md) |

The three experiment folders, in order: [`otel-shop`](experiments/otel-shop) (ten measured runs),
[`otel-shop-followup`](experiments/otel-shop-followup) (waiting rules judged on those recordings) and
[`otel-shop-live`](experiments/otel-shop-live) (repairs really carried out). The code exactly as it
ran for the results is commit
[`a79d5ee`](https://github.com/kumarpraveen7/EventLens/tree/a79d5ee); later clean-ups changed no result.

**In short:** waiting before acting avoids needless repairs when a fault ends by itself. It doesn't
stop fake browser reports, and a wait shorter than the time a rule looks back adds nothing to what
an attacker needs. The project's own evidence gate failed on queues here: it never acted in 45 runs.

The rest of this page covers the first part, a multiplayer game.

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

An approved repair carries preconditions and an idempotency key. Re-scoring must use an atomic
operation: `rescoreIfUnscored(turn, key)`, or the stricter `rescoreIfAnsweredAndUnscored(turn, key)`
where the game server stores its answers. An earlier `ALLOW` is not a guarantee that the operation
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
  to score a turn twice already leave an attacker only 2 of the 9 original repairs, both on the
  attacker's own phone. They miss a faked slowdown: two backdated screen reports from one phone get
  scaling recommended, with nobody asked, in all 1,000 games. Requiring evidence from the server or
  AWS stops it. The gate is one way to require that. Ignoring phones for every decision that reaches
  others is a simpler one, and it stops the same attacks. They differ on 3,000 genuine incidents, with
  the same record behind both: the gate leaves every count as it was, while ignoring phones acts on
  more right causes (2,526 against 2,426) and on more wrong ones that affect everyone (39 against 7).
  Scaling is counted as a recommendation, because the app leaves it to a person
  ([§6.8](docs/evidence-gate.md#68-what-each-layer-stops-by-itself)).
- **Against an AIOpsShield-inspired masking baseline (ten seeds):** masking stopped none of the nine
  attacks. With the simulated record, the rules acted on a right cause in 80.9% of genuine incidents,
  against 69.3% with masking. Backgrounded-app diagnosis was equal (63.4%). This is an inspired
  baseline, not a reproduction of AIOpsShield.
- **PostgreSQL 16 testbed:** across five seeds and 1,000 turns, a telemetry-only guard approved all
  514 re-scorings of turns already scored; a plain yes/no replica guard approved 212. The
  watermark-aware gate approved none. Run through `rescoreIfUnscored`, none of these approvals scored
  a turn twice, with or without the gate. What that operation can't refuse is a score for a turn that
  should have none: without the gate all 200 such claims got one, and with it none did. A stricter
  write, which also looks for the turn's answer in the same transaction, refused all 200 without the
  gate and still gave every needed score. The testbed also checks concurrent execution and duplicate
  delivery.
- **Search-based attacker:** up to 100,000 attempts per setting found five attack patterns absent
  from the initial hand-built suite. Those patterns were fixed and retained as tests. With both the
  provenance door and the `evidence-gate/2` policy on, neither one player's app nor two colluding
  players then won any of 1,000 healthy games or 1,000 genuine incidents, on ten seeds that played no
  part in the fixes (95% CI 0–0.4%). With the door on and no gate, one player's app won all 1,000
  healthy games.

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
The GitHub Actions workflow runs the test suite, the PostgreSQL reproduction and the search-based
attacker (seeds 301–310) on fresh Java 21 / PostgreSQL 16 runners, for every pull request and every
push to `main`, and attaches commit-specific reports.

## Scope and limitations

- The Java implementation and its evaluation use one domain: the multiplayer game case study.
  Payments/refunds are an illustrative mapping, not a second implementation or experiment. The shop
  experiments use separate Python rules, not this code, and have
  [limits of their own](experiments/otel-shop-live/RESULTS.md#what-this-does-not-show).
- The simulator and initial hand-built attacks were developed by the project author. Multiple
  seeds vary incidents and loss, but do not make the simulator independent.
- The PostgreSQL testbed uses one local primary and one streaming replica, with lag injected by
  pausing replay. It is not a production workload or the original game backend.
- `PostgresRecord` and `PostgresGameServer` are not configured in the running application, and the
  PostgreSQL driver is a test dependency only.
- A fault that only players' apps report, however many of them, always waits for a person. The
  simulated incidents contain none, so how often that would matter is not measured.
- Every attack that the gate stops is also stopped by a simpler rule, ignoring phones for decisions
  that reach others. What the gate adds to that rule is measured only on simulated genuine incidents.
- The search-based attacker result assumes the provenance door is on, so that each event is tied to
  the channel and player that sent it. The door is opt-in. With it off, the attacker won all 100
  healthy games ([forgery.md §11](docs/forgery.md)).
- Queue redrive and replay safety still depend on the receiving consumer enforcing idempotency.

## How AI was used

The idea, the original game system and the foundation of this project are the author's own. AI
assistants were then used heavily, above all in the later work:

- **Code:** most of the code of the shop experiments, and part of the rest, was written with AI.
- **Design:** AI suggested much of the experiment design, including the capacity rule and the
  predictions, and drafted the analysis.
- **Text:** AI drafted much of the documentation and the results.
- **Review:** the outside reviews that found faults in the first live attempt were written by AI, not
  by independent people.

The results come from recorded runs, not from an AI: the readings are in the repository, and the
tables can be worked out again from them. The author chose what to pursue and is responsible for
everything here.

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
