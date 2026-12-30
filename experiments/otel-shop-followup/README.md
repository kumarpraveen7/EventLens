# Follow-up: is the gate better than just waiting, and why did it miss one queue?

This page is about queues. For fake click reports, see [CLICKS.md](CLICKS.md).

This looks again at the ten measured runs in `../otel-shop`. No new run of the shop.

## Written before looking at the queue readings

**The new rules.** All use only Kafka's own readings, so none can be fooled from outside.

- `wait_30`, `wait_60`, `wait_90`: add workers once every reading for 30, 60 or 90 seconds
  in a row shows 5,000 or more messages waiting.
- `gate_without_progress`: the gate with its check on Kafka's progress taken out.

**Expected.** `wait_30` makes the wrong repair on some of the queues that clear by
themselves. `wait_60` leaves all of them alone and repairs all ten real slow queues, so it
does at least as well as the gate. `wait_90` misses some real ones, because the fault lasts
only 120 seconds. For run 1, we expect the group's early pace was zero, which leaves the
gate nothing to compare with.

These rules were thought up after the main results were known, so this is a check on our
own claim and not a fresh test.

## What we found

| rule | real slow queue repaired | seconds after fault: median (range) | wrong repair, queue clears by itself | wrong repair, other 4 cases |
|---|---|---|---|---|
| act at once | 10/10 | 29 (19 to 40) | 10/10 | 0/40 |
| wait_30 | 10/10 | 59 (39 to 70) | 3/10 | 0/40 |
| wait_60 | 10/10 | 84 (69 to 100) | 0/10 | 0/40 |
| wait_90 | 8/10 | 110 (99 to 119) | 0/10 | 0/40 |
| gate_without_progress | 10/10 | 49 (39 to 60) | 10/10 | 0/40 |
| gate | 9/10 | 69 (49 to 88) | 0/10 | 0/40 |

- **Waiting 60 seconds beat the gate here.** It repaired all ten real slow queues, against
  nine, and left all ten self-clearing ones alone. It acted later: 84 seconds after the
  fault at the median, against 69. With ten runs, 10 against 9 is no proof of a difference.
  What matters is that the gate's extra check bought nothing that waiting didn't.
- **Why the gate missed run 1.** It learns the group's normal pace from the first 30
  seconds. In run 1 no order was processed in that time, so it had nothing to compare with
  and could never act. This happened in 4 of the 60 recordings.
- **Two of the gate's ten right answers were luck.** In runs 6 and 7 of the self-clearing
  queue it was blind in the same way, so it would have left any queue alone.
- **The progress check does all the gate's work on this case.** Without it, the gate makes
  the wrong repair all ten times. Its "three looks in a row" is weaker than it sounds: each
  look covers 30 seconds, so a single long reading can count three times.

All four expectations held.

## Two faults in the gate, fixed

An AI-written review pointed out two faults in the queue half of the gate. The ten measured runs
stand as they were; `fixed_gate.py` is a separate, corrected version, checked on the same
recordings.

1. **One long reading could count three times.** The fixed gate needs three separate long
   readings in a row. This moved one decision: run 7, ten seconds later.
2. **Out-of-date progress counted as current.** With the progress figures cut off 45 seconds
   into the fault, the measured gate still added workers in two of ten runs, once 30 seconds
   earlier than with full data. The fixed gate asks a person in all ten.

It also asks a person when it has no normal pace to compare with, where the measured gate
did nothing:

| the gate | real slow queue: added workers | asked a person only | did nothing | clears by itself: added workers | asked a person | asked, other 4 cases |
|---|---|---|---|---|---|---|
| as measured | 9/10 | 0/10 | 1/10 | 0/10 | 0/10 | 0/40 |
| fixed | 9/10 | 1/10 | 0/10 | 0/10 | 2/10 | 0/40 |

So the queue that was missed in run 1 now reaches a person, 49 seconds after the fault. The
price is that a person is also asked about two queues that cleared by themselves. Waiting 60
seconds still did better on these recordings: all ten repaired, and nobody asked.

## Limits

- 60 seconds suits this fault, which lasts 30. A queue that stays long for longer before
  clearing would fool it, and might fool the gate too. We didn't test other lengths.
- The recordings stop 120 seconds after the fault, so `wait_90` may only be late, not wrong,
  in the two it missed.

`python3 recheck.py` redoes the table from `reads.csv`, and first checks that the two rules
measured before give the same decisions as then.
