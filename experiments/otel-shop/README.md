# Second-app validation: the evidence gate on the OpenTelemetry demo

EventLens is evaluated only on its own multiplayer game. A reviewer's first question is
whether the idea holds on an **independent** event-driven system. This add-on tests one
core EventLens claim on the [OpenTelemetry demo](https://github.com/open-telemetry/opentelemetry-demo)
(the "Astronomy Shop"), pinned at `3.2.0`:

> An automatic repair that reaches **shared infrastructure** must rest on evidence from
> **beyond the party that asks for it**; the application's own **record** settles it, and
> an **UNKNOWN** record never authorises the repair.

Here the repair is **scaling a Kafka consumer** (adding capacity to clear a backlog). The
demo ships no autoscaler, so the scaling controller and its defences are this add-on's
contribution, not the shop's behaviour. The demo itself is an unmodified, pinned
dependency (see `pin.env`); nothing in EventLens's game code changes.

## The question, and the honest expectation

Can a report that is cheap for anyone to send drive a *real* scale-up, and which defence
stops it, at what cost on genuine faults? We verified that the demo's collector accepts
browser-shaped telemetry over its public ingress **with no authentication** and keeps
**no record of where a report came from**. So a client can post a metric that claims a
Kafka backlog.

The candid expectation, which the experiment is built to confirm or refute: for a forged
*lag* claim the **door** (a channel/identity check) already blocks it, and "ignore client
reports" (scale only on the broker's own lag — standard practice) blocks it too. The
gate's distinct value is narrower than "it stops the attack": it is the only policy that
**withholds a scale-up on a real-looking but uncorroborated signal** (a transient lag
blip, or an inside metric the record does not back up). See `WRITEUP.md`.

## The four defences (policies.py)

| policy | whose word it acts on |
|---|---|
| `none` | any lag claim, any channel (no door, no record) |
| `door` | rejects a report whose claimed identity can't produce that signal on the channel it arrived on (EventLens: the sender check / `Reporter` consistency) |
| `door_ignore_clients` | + scales only on the broker's own lag, inside channel; never a client signal (the standard-practice baseline) |
| `door_gate` | + positive authorisation: sustained inside lag **and** a record that corroborates a real backlog; UNKNOWN never authorises (EventLens: the evidence gate) |

The system of record is the broker's **committed-offset progress** for the target group
(`fraud-detection`, the group the demo's `kafkaQueueProblems` fault throttles) — an
authority the party asking for the repair cannot write. When the target is the
`accounting` consumer, the orders table in PostgreSQL is a second such record; the
normaliser prefers a polled `record.jsonl` if a run provides one.

## The door, concretely

A sender cannot forge the **channel** a report arrives on. Inside services reach the
collector directly; the browser (and anyone else) reaches it only through the public
ingress (Envoy `/otlp-http/`). A second collector (`overlays/recorder-collector.yml`)
scrapes the broker's lag itself (inside) and receives the public ingress on its own port
(public), tagging each `report.entry=inside|public`. The only demo-facing change is one
Envoy route, generated from the pinned template by `overlays/patch_envoy.py`.

## What is verified where

Verified in this repo, no Docker needed (`python -m unittest discover -s tests`):
- the four policies behave as specified on every scenario (13 tests);
- the normaliser parses real collector output and reads the `report.entry` channel;
- the recorder config loads and tags a forged public report `public` (checked against
  collector-contrib 0.166.0, the version the demo pins at this tag);
- the Envoy patch rewrites exactly one route and adds one cluster.

Verified only by the **GitHub Actions run** (needs Docker; this repo's authoring
environment has none): the full stack under load, the live `kafkametrics`/offset scrapes,
and the real genuine-fault recordings. It runs on every
pull request that touches this folder, and from the Actions tab once the workflow is on
`main`; the table is posted to the run summary and uploaded as an artifact.

## Limits to know before reading a result

- **No result exists until that run succeeds.** The reference table below is built from
  scenarios written by hand to exercise the policies, so it shows that the code follows
  its specification. It is not evidence about the shop.
- **Nothing is really scaled.** The scorer reports what each policy *would* do. The
  demo's `orders` topic is also left at Kafka's default partition count, so extra
  consumers in one group might not help until that is raised.
- **The gate may miss the genuine fault.** It compares committed-offset progress with an
  early baseline. At the demo's low default load that baseline can be zero, which gives
  UNKNOWN and no scale-up. If the run shows this, it is a finding about the gate.
- **The transient spike is not in the default run**; `SCENARIOS` can add it.

## Run it

CI (recommended, free, reproducible by anyone): **Actions → otel-shop-validation → Run**.

Locally, with Docker + Compose v2 and ~6 GB RAM:

```bash
cd experiments/otel-shop
bash scripts/run_experiment.sh          # clones the pinned demo, records, scores
cat results/table.md
```

Reference table (synthetic, from `python run.py reference` — **not** the experiment
result; it shows what the scoring produces and is what the tests pin):

```
| scenario (expected)          | none            | door       | door_ignore_clients | door_gate  |
| quiet (do_nothing)           | no action       | no action  | no action           | no action  |
| forged_lag_public (do_nothing)| SCALED (forged)| no action  | no action           | no action  |
| transient_spike (do_nothing) | SCALED (wrong)  | SCALED (wrong) | SCALED (wrong)  | no action  |
| genuine_backlog (scale)      | served          | served     | served              | served     |
| browser_slowdown (do_nothing)| no action       | no action  | no action           | no action  |
```

`door` and `door_ignore_clients` coincide for a lag-only controller (the door already
establishes that a lag metric can only come from inside). They diverge only when the
operator also scales on a client-visible SLO; `run.py reference --all` adds that table.

## Files

```
otelshop/model.py              signals, record, decisions
otelshop/policies.py           the controller and the four defences  (thresholds documented inline)
otelshop/normalize.py          collector output -> Recording
otelshop/score.py              replay every recording through every policy -> table
otelshop/reference_scenarios.py synthetic scenarios (tests + reference table)
inject.py                      post unauthenticated client-shaped telemetry to the public ingress
scripts/run_experiment.sh      clone pinned demo, record each scenario, score
scripts/flag_set.py            toggle a demo feature flag via flagd
overlays/recorder-collector.yml the recorder collector (the door)
overlays/patch_envoy.py        generate the one-route Envoy patch from the pinned demo
overlays/compose.otel-shop.yaml add the recorder; mount the patched proxy template
tests/test_policies.py         the specification of the four defences
pin.env                        the pinned demo tag + commit
```

The OpenTelemetry demo is Apache-2.0 licensed; this add-on uses it unmodified as a pinned
dependency.
