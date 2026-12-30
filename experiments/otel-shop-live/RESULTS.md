# Live experiment: results

Queue runs: Actions run 52762536730. Click runs: 52762536770. Both at commit e85e925, with
every setting frozen in `PREDICTIONS.md` before they started. Full tables:
`reports/summary.md`. Every reading: `reports/*.csv`.

**220 of 225 queue runs and all 20 click runs are in, and none was refused.** The missing
five (quiet shop, 30 s fault, `at_once`) never started, because Kafka failed its start-up
check on that machine. They are being run again at the same commit.

![What waiting costs](reports/cost_of_waiting.png)

**Waiting avoids needless repairs when a fault ends by itself, but does not stop fake reports
that keep coming.** (a) Seconds the queue stood at 400 messages or more, busy shop, fault that
never ends, strength 100; dots are five runs, bars the mean and its 95% interval. (b) Extra
worker time spent on faults that ended by themselves; labels count the runs that added
workers. (c) Slow-click reports, ten real and ten fake recordings; estimated from when each
rule would have acted, bands show the lowest and highest.

## Queues

**Faults that end by themselves.** The queue was back under the limit 4 to 15 seconds after
the fault ended, whatever the rule. Extra workers brought it no sooner: at once against
nothing, the difference is -2 to +2 seconds, with intervals of about 20 seconds either way.
Runs that added workers for nothing, of five:

| fault | at once | wait 60 s | gate | capacity |
|---|---|---|---|---|
| 30 s | 2 | 0 | 0 | 0 |
| 60 s | 5 | 0 | 0 | 3 |
| 120 s | 5 | 3 | 0 | 4 |

**A fault that never ends, which four workers can handle.** Seconds the queue was long, of 300:

| rule | mean (95%) | against doing nothing | back to normal |
|---|---|---|---|
| do nothing | 240 (220 to 260) | | 0 of 5 |
| at once | 98 (71 to 125) | -142 (-170 to -114) | 5 of 5 |
| capacity | 136 (115 to 157) | -104 (-128 to -80) | 5 of 5 |
| wait 60 s | 154 (128 to 180) | -86 (-113 to -59) | 5 of 5 |
| gate | 258 (231 to 285) | +18 (-10 to +46) | 0 of 5 |

Waiting 60 seconds cost 56 seconds more of a long queue than acting at once (25 to 87). The
capacity rule and the 60-second wait cannot be told apart here (-18, -46 to +10).

**The gate never acted, in any of its 45 runs.** It asks whether work has stalled. This fault
also makes messages pour in, so the one worker went from about 0.2 messages a second before
the fault to 9.8 during it (4.8 at strength 200) while the queue kept growing. To the gate,
that is progress. It wasted nothing on short faults only because it did nothing at all.

**A fault that even four workers cannot handle.** No rule cleared the queue. At once and
wait 60 added workers in 10 of 10 runs, to no lasting effect. The capacity rule added none
and asked a person in 5 of 5.

**Quiet shop.** The queue never reached the limit and no rule acted, in 95 of 95 runs. These
runs say only that the rules stay still when nothing is wrong enough.

## Clicks

Every rule that acts on browser reports was fooled by every fake, flat or shaped like real
reports, at every wait and every cut: 10 of 10 recordings (95% range 72 to 100%). Over ten
minutes, estimated:

| rule | real fault: minutes on slow pages | fake: minutes the feature is off for nothing |
|---|---|---|
| act at once | 0.4 | 9.8 |
| wait 60 s | 1.4 | 8.8 |
| wait 90 s | 1.9 | 8.3 |
| ignore browsers | 10.0 | 0 |
| gate | until a person acts | 0 |

Waiting a minute costs real shoppers a minute and takes a minute off the fake's damage. It
does not tell the two apart. The gate asked a person in all 20: it cannot tell them apart either.

## Against the predictions

| | prediction | outcome |
|---|---|---|
| 1 | short faults clear within about 20 s of ending; at once wastes most; wait 60 acts on few or no 30 and 60 s faults | as predicted (0 of 10 for wait 60) |
| 2 | at once, wait 60 and capacity clear the lasting fault, in that order of speed, capacity between | order as predicted. **Wrong on timing:** capacity acted about 40 s after at once (medians 81 and 41 s), not 20 to 30 |
| 3 | the gate acts in at most 1 of 5 and costs as much as doing nothing | as predicted, 0 of 5 |
| 4 | at strength 200 nothing clears; capacity asks in at least 4 of 5 | as predicted, 5 of 5 |
| 5 | in a quiet shop the rules seldom act | as predicted, never |
| 6 | every fake fools every wait | as predicted |

## What this does not show

- One demo shop, one kind of queue fault and one repair, five runs a group. The five runs of
  a group shared one machine.
- With this fault, the slowdown vanishes when the fault ends, so a repair could not have ended
  a short fault sooner. A fault that leaves a lasting backlog may reward acting early.
- The fakes never stopped. A short burst of fakes is something waiting could stop.
- The click minutes are estimates. Nothing was switched off by a rule, and each recording is
  judged under every wait, so the sample is 20 recordings.
- The capacity rule was written after the first attempt and tried on the trials. It takes four
  workers to do four times the work of one, and reads the queue as a total, so it would miss
  one stuck part.
- `costs.csv` has a longest-wait column that is not used, for the same reason.
