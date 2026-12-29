# Live experiment: predictions

Written before the counted runs and kept as written. Trials (not counted) set the fault
strength to 700 and the long-queue limit to 1,000 messages: at that strength one worker
falls behind while the fault is on, and the backlog crosses the limit for faults of about
60 seconds or more. The demo's throttle lifts the moment the fault ends, so after a fault
one worker drains the backlog quickly on its own. Results go in `RESULTS.md`.

Four rules add workers on the fraud-detection queue: `never`, `at_once`, `wait60`, and the
fixed gate. One rule acts per run. Costs: how long the queue stood above the limit, when it
came back under, whether and when workers were added, and worker-seconds spent on the extras.

## Queues

- **Very short fault (d30):** the backlog stays under the limit, so no rule acts. All four
  look the same.
- **Faults that end (d60, d120):** the backlog crosses the limit, then clears by itself
  soon after the fault, because the throttle is gone. `never` rides it out at no worker
  cost. `at_once` adds workers that weren't needed. `wait60` adds them only if the queue
  stays long for a full minute (so for d60 it mostly won't; for d120 it sometimes will,
  late). The gate behaves close to `wait60`; its progress check adds little here, because a
  fault that is about to end still shows some progress.
- **Fault that doesn't end (persist):** the backlog grows and never clears with one worker.
  `at_once` adds workers earliest and keeps the queue shortest, at the most worker-seconds.
  `wait60` and the gate act later: more queue-long time, fewer worker-seconds. `never`
  leaves the queue long for the whole window.

So on queues we expect a plain cost trade-off, not a winner: acting early trades
worker-seconds for shorter queues, and the gate buys little over waiting, because a fault
that will end heals itself once it does.

## Quiet shop

At low load the shop produces few orders, so we expect the backlog to stay under the limit
even for long faults, and no rule to act. If so, that is a finding about where the question
even arises, not a defence result.

## Clicks (fresh, longer runs)

Same as the follow-up on the saved data, expected to hold over ten-minute runs: waiting 30,
60 or 90 seconds does not stop a faked slow-click report, because the sender keeps sending;
it only delays the real repair. Half the fakes are shaped to match real slow-click timing,
and we expect them to be indistinguishable from the real fault by any rule that acts on
client reports.

## What would change our mind

- If `never` leaves the queue long well past the fault on d60/d120, the throttle is not
  lifting as assumed, and the "self-healing" story is wrong.
- If the gate acts clearly less wastefully than `wait60` on the transient faults, its
  progress check is doing real work and the queue argument is not dead.
- If waiting stops a shaped fake, sender-blind rules can tell fakes from real after all.
