# Live experiment: predictions

Written after the trials and before any counted run, then left as written. Results go in
`RESULTS.md`. An earlier attempt and its predictions are in `FIRST-ATTEMPT.md`.

## What the trials showed (not counted, `reports/trials/`)

56 queue runs with a fault that never ends: one worker against four from the start, seven
strengths, quiet and busy, two runs each. All 56 started healthy.

| busy shop | messages in, a second | one worker handles | four handle | verdict |
|---|---|---|---|---|
| strength 50 | 11 to 14 | 12 to 14 | 11 | one worker keeps up |
| strength 75 | 11 to 18 | 11 to 13 | 12 to 14 | borderline |
| **strength 100** | 19 to 27 | 10 | 20 to 22 | **one falls behind, four keep up** |
| strength 125 | 22 to 30 | 8 | 21 to 26 | four only just keep up |
| **strength 200** | 36 to 47 | 5 | 20 | **even four fall behind** |

At strength 100 a quiet shop's single worker roughly keeps up. With four workers, bursts of
orders still put up to 478 messages in the queue for a moment, and 95% of readings are at
313 or fewer.

## Frozen settings

- Strength 100 for faults of 30, 60 and 120 seconds and one that never ends, quiet and
  busy. Strength 200 for one that never ends, busy only.
- A queue is long at 400 messages, all four parts added up.
- Rules: `never`, `at_once`, `wait60`, `gate` (as fixed in the follow-up), `capacity`
  (20-second window, as tried). One rule acts per run. Five runs of each: 225 queue runs.
- A run is refused if `live/costs.py` says so. Refused runs are listed, never counted. A
  group left with fewer than four counted runs is run again in full.
- Clicks: ten real faults, five flat fakes, five fakes copying the timing and spread of real
  reports, ten minutes each. Decisions are read from the recording at 2, 5 and 10 minutes.

`capacity` was written after the first attempt and tried on the trials, so its results here
are a first test, not an independent one.

## Queues

1. **Faults that end (30, 60, 120 s):** the queue clears within about 20 seconds of the
   fault ending, whatever the rule. Extra workers bring no earlier end. `at_once` spends the
   most extra worker time for nothing. `wait60` acts on few or none of the 30 and 60 s
   faults.
2. **Never ends, strength 100, busy:** `never` stays long to the end. `at_once`, `wait60`
   and `capacity` add workers and the queue comes back under the limit within the window in
   most runs. `at_once` has the shortest long queue, `wait60` the longest of the three.
   `capacity` acts 20 to 30 seconds after `at_once`.
3. **The gate mostly does nothing here.** The fault makes messages pour in, so a worker that
   is falling behind still handles more than it did before the fault, and the gate reads
   that as progress. We expect it to act in at most 1 of 5 runs, and so to cost as much as
   `never`. This is a flaw in the gate, not a strength.
4. **Never ends, strength 200:** nothing clears the queue. `at_once` and `wait60` add
   workers in all runs, and the queue is still long at the end. `capacity` asks a person in
   at least 4 of 5.
5. **Quiet shop:** the queue seldom reaches the limit and rules seldom act.

## Clicks

6. Every rule that acts on browser reports is fooled by every fake, flat or shaped, at every
   wait (0, 30, 60, 90 s) and every cut. Waiting delays the real repair by as long.

## What would change our mind

- Extra workers end a short fault's queue clearly sooner: then acting early has a value this
  account denies.
- `capacity` adds workers at strength 200, or asks at 100, in 2 or more of 5 runs: then its
  comparison is too noisy to use.
- The gate acts in most never-ending faults: then point 3 is wrong.
- Waiting stops any fake that keeps going.
