# Follow-up: is the gate better than just waiting, and why did it miss one queue?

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
