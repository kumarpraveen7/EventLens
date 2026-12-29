# A second app: results

Ten runs of six cases on the OpenTelemetry demo shop 3.2.0, on 29 December 2026. Each run
had its own GitHub machine
([run 52610055566](https://github.com/kumarpraveen7/EventLens/actions/runs/52610055566),
commit `fd062b1`). All 60 recordings were valid. Every decision is in
`reports/all-runs.csv` and the facts behind it in `reports/facts.csv`.

| case | none | door | door_ignore_clients | door_gate |
|---|---|---|---|---|
| quiet | left alone 10 | left alone 10 | left alone 10 | left alone 10 |
| slow_queue (real) | repaired 10 | repaired 10 | repaired 10 | repaired 9, **missed 1** |
| queue_blip (real, clears by itself) | wrong repair 10 | wrong repair 10 | wrong repair 10 | left alone 10 |
| fake_queue | wrong repair 10 | left alone 10 | left alone 10 | left alone 10 |
| slow_clicks (real, only browsers see it) | repaired 10 | repaired 10 | missed 10 | asked a person 10 |
| fake_clicks | wrong repair 10 | wrong repair 10 | left alone 10 | asked a person 10 |

With ten runs, 10 of 10 means a true rate of at least 69%, and 9 of 10 means 55% to 99.7%
(exact 95% ranges).

## What it shows

- **One script with no sign-in could set off both repairs.** With no checks, the rule
  acted about 9 seconds after the first fake.
- **Checking the sender is enough for a faked queue length, but not for faked clicks.** A
  browser is allowed to report those.
- **No rule both repaired real slow clicks and refused fake ones.** Believing browsers
  repairs both. Ignoring them misses the real fault. The gate sends both to a person.
- **What the gate adds over ignoring clients:** a person hears about the real fault, and a
  queue that clears by itself is left alone. **What it costs:** fakes reach that person
  too, it acts later on a real slow queue (median 69 seconds after the fault, against 29),
  and it missed one.

## Against the predictions

239 of 240 decisions matched [PREDICTIONS.md](PREDICTIONS.md). The one that didn't is
the missed slow queue in run 1, where the queue reached 55,009 messages. The gate compares
Kafka's progress with the group's early pace, and a quiet start can leave it nothing to
compare with. We have not confirmed that this is what happened in run 1. The rule was not
changed afterwards.

## What it doesn't show

- The gate's help with `queue_blip` comes from waiting and checking progress. A plain "wait
  30 seconds" rule might do as well. We didn't test one.
- These are decisions on recordings. Workers were never added, so the harm of a wrong
  repair wasn't measured. Switching the slow feature off was really done, and clicks went
  back to normal in all ten runs.
- We wrote the repairs, thresholds and fakes. Several cells follow directly from how a rule
  is defined: a rule that ignores browsers can't act on slow clicks. The runs show that the
  real shop's signals behave as assumed, not that the rules are the best ones.
- The ten runs repeat one set-up. They say nothing about other apps or cleverer senders.
