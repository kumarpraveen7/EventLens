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
