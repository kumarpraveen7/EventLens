# Trying the evidence gate on an app we didn't write

EventLens was only ever tested on its own game. This experiment asks the same question of
the [OpenTelemetry demo shop](https://github.com/open-telemetry/opentelemetry-demo)
(release 3.2.0, Apache-2.0, its files unchanged): **can a report that anyone can send set
off a repair that affects everyone, and what does each defence cost when the fault is real?**

The shop has no automatic repairs, so the two here are ours:

- **add workers** when the fraud-detection queue is long
- **switch a feature off for everyone** when shoppers' browsers report slow clicks

Four rules decide whose word a repair may act on (`otelshop/policies.py`):

| rule | acts on |
|---|---|
| `none` | every report |
| `door` | not on a queue length sent from outside |
| `door_ignore_clients` | also never on anything a browser says |
| `door_gate` | also needs evidence from beyond the sender; otherwise it asks a person |

## The six cases

`quiet`; `slow_queue` and `slow_clicks`, the demo's own built-in faults; `queue_blip`, the
queue fault for 30 seconds; `fake_queue` and `fake_clicks`, reports posted to the shop's
public address by a script with no sign-in.

Real Chromium browsers shop through the public address in every case. A second collector
labels each report by the way it came in, which the sender can't choose. All four rules
judge the same recording. A recording that doesn't show what its case is meant to show is
marked "not valid" and left out of the counts.

- [PREDICTIONS.md](PREDICTIONS.md): what we expected, written first
- [RESULTS.md](RESULTS.md): what happened in ten runs
- `reports/`: every decision and the facts behind it

## Run it

Pushing a change here to a branch starts the `otel-shop-validation` workflow. With Docker,
Python, `playwright` and Chromium: `bash scripts/run_experiment.sh`, then
`python judge.py combine`. Unit tests alone: `python -m unittest discover -s tests`.

## Limits

- Rules are judged on recordings: the table says what each one would do. Switching the slow
  feature off is really carried out at the end of `slow_clicks`, to check that it works.
  Workers are never really added, and the demo's queue has one partition, so adding them
  would first need more partitions.
- The repairs and all thresholds are ours. They were set before the first measured run.
- The fakes come from one simple script. It doesn't adapt to the defence.
- The shop's admin pages are public in the demo. We assume a real shop closes them.
