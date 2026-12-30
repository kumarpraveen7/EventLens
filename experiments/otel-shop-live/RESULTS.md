# Live experiment: results

Queue runs: Actions run 52762536730. Click runs: 52762536770. Both at commit e85e925, with
every setting frozen in `PREDICTIONS.md` before they started. Full tables:
`reports/summary.md`. Every reading: `reports/*.csv`.

**All 225 queue runs and all 20 click runs are in, and none was refused.** One group of five
(quiet shop, 30 s fault, `at_once`) did not start the first time, because Kafka failed its
start-up check on that machine. It was run again at the same commit (attempt 2 of the run).

![What waiting costs](reports/cost_of_waiting.png)

**Waiting avoids needless repairs when a fault ends by itself, but does not stop fake reports
that keep coming.** (a) Seconds the queue stood at 400 messages or more, busy shop, fault that
never ends, strength 100; dots are five runs, bars the mean and its 95% interval. (b) Extra
worker time spent on faults that ended by themselves; labels count the runs that added
workers. (c) Slow-click reports, ten real and ten fake recordings; estimated from when each
rule would have acted, bands show the lowest and highest.

## Queues

**Faults that end by themselves.** The queue was back under the limit 4 to 15 seconds after
the fault ended, whatever the rule. We saw no sign that extra workers brought it sooner: at
once against nothing, the queue was long for 2 seconds less to 2 seconds more on average. The
intervals reach 16 to 27 seconds either way, so a benefit of that size is not ruled out.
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

**A fault that even four workers cannot handle.** No rule cleared the queue. Adding workers
still helped: they handled more, and far fewer messages were left after 300 seconds.

| rule | messages waiting at the end, mean | arriving a second | handled a second | what it did |
|---|---|---|---|---|
| do nothing | 11,049 | 40.4 | 5.0 | |
| at once | 7,177 | 43.2 | 19.0 | added workers, 5 of 5 |
| wait 60 s | 6,847 | 35.7 | 15.1 | added workers, 5 of 5 |
| capacity | 10,998 | 40.7 | 5.0 | asked a person, 5 of 5 |
| gate | 11,491 | 44.2 | 5.0 | nothing |

That is about 35% fewer left for at once and 38% for wait 60. Arrivals differed between
groups, so the two should not be ranked against each other. The capacity rule was right that
four workers were not enough, but by only asking, it gave up this relief. Whether asking was
the better choice depends on how fast a person answers, which was not measured.

**Quiet shop.** The queue never reached the limit and no rule acted, in 100 of 100 runs. These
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
  a group shared one machine, and each rule ran on a different one, so a slow or fast machine
  could shift a whole group. The intervals treat runs as independent and may be too narrow.
- Extra worker time is worked out from when the rule decided, not from metering the workers.
- With this fault, the slowdown vanishes when the fault ends, so a repair could not have ended
  a short fault sooner. A fault that leaves a lasting backlog may reward acting early.
- The fakes in these runs never stopped. Shorter bursts were not run live; the next section works
  them out from the recordings.
- The click minutes are estimates. Nothing was switched off by a rule, and each recording is
  judged under every wait, so the sample is 20 recordings.
- The capacity rule was written after the first attempt and tried on the trials. It takes four
  workers to do four times the work of one, and reads the queue as a total, so it would miss
  one stuck part.
- `costs.csv` has a longest-wait column that is not used, for the same reason. The code that made it
  has since been removed.

## Added afterwards: how few fakes are enough?

Not predicted beforehand, and no new runs: `attack_price.py` works this out from the healthy
shoppers in the ten fake-click recordings.

![The price of an attack](reports/attack_price.png)

**Waiting less than the rule's own look-back costs an attacker nothing.** (a) Fewest fake
reports that make the rule act, by waiting time, for a rule that looks back 60 seconds. (b)
The same for the shop as recorded, with three look-back times. Medians over starting moments.

| shop | real sessions in view | wait 0 to 50 s | wait 60 s | wait 120 s |
|---|---|---|---|---|
| as recorded | 39 | 14 | 28 | 42 |
| 10 times the traffic | 405 | 135 to 136 | 271 | 406 |

- One burst stays in view for the whole 60-second look-back, so it also satisfies a wait of up
  to 50 seconds. The price goes up by one burst each time the wait passes another look-back.
- A burst has to be about a third as many sessions as the real ones in view, because the rule
  reads the 75th percentile. Real traffic therefore raises the price.
- 189 of these attacks were tried on the project's own rule. All worked, and none did with one
  fake fewer.
- This is a floor: it assumes perfect timing and free session names, and one rule, not a
  product. A look-back that forgets sooner, or a limit on new sessions, was not tested.
