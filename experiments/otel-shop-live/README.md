# Live runs: adding workers is really carried out

The follow-up judged recordings. Here the repair really happens: when a rule decides to
add workers, extra fraud-detection consumers are started, and the recovery is recorded. So
this measures what each choice costs, not just what it would decide.

The shop is the OpenTelemetry demo 3.2.0, unchanged. Two small, documented additions
(`overlays/compose.live.yaml`): the broker's topics get four partitions, so more than one
consumer in a group shares the work; and `fraud-worker`, extra consumers that join the
`fraud-detection` group and start only when a rule adds them.

## What varies

- **Fault length:** 30, 60, 120 seconds, and one that doesn't end (`persist`). The fault is
  the demo's own `kafkaQueueProblems`, at a strength set in trials so one worker falls
  behind and four catch up.
- **Load:** quiet or busy shop (fewer or more simulated shoppers).
- **Rule:** `never`, `at_once`, `wait60`, and the fixed gate (`../otel-shop-followup/fixed_gate.py`).
  One rule acts per run (`live/controller.py`), watching Kafka's own lag and committed
  offset live and starting the workers itself.

## What is measured (`live/costs.py`)

Per run: seconds the queue stood above the limit, when it came back under, whether and when
workers were added (or a person was asked), and worker-seconds spent on the extra workers.

## Run it

Manual, on GitHub's free machines: **Actions → otel-shop-live → Run**, after a small trial
to set the strength. Locally, with Docker + Compose v2, Playwright and Chromium:

```bash
POLICY=gate CASE=d30 LOAD=busy STRENGTH=20 RUN=1 bash scripts/run_live.sh
python3 measure.py one
```

Unit tests alone (no Docker): `python3 -m unittest discover -s tests`.

## Limits

- Workers are really added, but the shop's queue and worker counts are small; the numbers
  show direction, not production capacity.
- The fault strength, the limits and the rules are ours, frozen before the counted runs
  (`PREDICTIONS.md`, written at that step).
- "Asked a person" is counted, not timed; a made-up human reply time would drive the result.
