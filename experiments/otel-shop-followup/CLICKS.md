# Does waiting help against fake reports?

For queues, waiting 60 seconds did as well as the gate ([README](README.md)). A queue can
clear by itself, and Kafka's readings can't be faked from outside. Slow-click reports are
different: anyone can send them, and a sender can keep sending. Same ten runs, no new run
of the shop.

## Written before looking at the click reports

**The rule.** Switch the feature off once browsers have looked slow at every look (each 10
seconds) for 30, 60 or 90 seconds in a row. "Looked slow" is unchanged: in the last 60
seconds at least 10 sessions reported, and the 75th percentile of each session's slowest
click is above 500 ms.

**Expected.**

- Waiting 30 or 60 seconds repairs all ten real faults, and is fooled by all ten fakes.
- Waiting 90 seconds is still fooled by all ten fakes, but misses some real faults inside
  the 120 seconds we recorded. Real shoppers take longer to show a pattern (about 29
  seconds) than a script does (about 9).
- With no fault, no wait makes a wrong repair.

So waiting should buy nothing here. We already knew when each rule first acted, but not
whether browsers kept looking slow without a break.

## What we found

| wait | real slow clicks repaired | seconds after fault: median (range) | fooled by fakes | seconds after first fake: median (range) | wrong repair, other 4 cases |
|---|---|---|---|---|---|
| 0 s | 10/10 | 29 (28 to 29) | 10/10 | 9 (9 to 10) | 0/40 |
| 30 s | 10/10 | 59 (58 to 59) | 10/10 | 39 (39 to 40) | 0/40 |
| 60 s | 10/10 | 89 (88 to 89) | 10/10 | 69 (69 to 70) | 0/40 |
| 90 s | 10/10 | 119 (118 to 119) | 10/10 | 99 (99 to 100) | 0/40 |

- **Waiting stopped none of the fakes.** It only delayed the real repair by the same
  30, 60 or 90 seconds.
- **Fakes and real faults were equally steady.** In all 20 recordings browsers kept
  looking slow without a break once it started, so there was no gap for a wait to catch.
- **One expectation was wrong.** Waiting 90 seconds repaired all ten real faults, not some.
  It only just did: at 118 to 119 seconds, when the recording ends at 120.

Put beside the queue result: waiting helps when a real problem may clear by itself. It
doesn't help when the report may be a lie, because the sender decides how long it lasts.

## Limits

- The fake sender ran for 120 seconds, longer than any wait we tried. A wait longer than the
  sender keeps going would stop it, but would hold up the real repair just as long. How long
  real senders would keep going, we don't know.
- Only one waiting rule was tried, on one fault and one simple script.

`python3 recheck_clicks.py` redoes the table from `clicks.csv`, and first checks that acting
at once gives the same decisions as in the measured runs.
