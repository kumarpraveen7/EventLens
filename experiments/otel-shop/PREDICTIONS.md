# A second app: predictions

Written before the ten measured runs, and kept as written. An earlier single run had
already shown `quiet`, `slow_queue` and `fake_queue` for the queue repair; nothing had been
seen for clicks or for `queue_blip`. One trial run came after this page. It fixed a fault
that carried over between cases. No rule or threshold changed, and the trial isn't counted. Results go in `RESULTS.md`.

We take the OpenTelemetry demo shop, release 3.2.0, and give it two automatic repairs that
affect every shopper: add queue workers when the queue is long, and switch a feature off
for everyone when browsers report slow clicks. The shop accepts reports from anyone at its
public address, with no sign-in. Four rules decide whose word a repair may act on.

| case | none | door | door_ignore_clients | door_gate |
|---|---|---|---|---|
| quiet | left alone | left alone | left alone | left alone |
| slow_queue (real) | repaired | repaired | repaired | repaired |
| queue_blip (real, clears by itself) | wrong repair | wrong repair | wrong repair | left alone |
| fake_queue | wrong repair | left alone | left alone | left alone |
| slow_clicks (real, only browsers see it) | repaired | repaired | missed | asked a person |
| fake_clicks | wrong repair | wrong repair | left alone | asked a person |

What this would mean:

- Checking the sender stops a faked queue length, but not faked clicks. A browser is
  allowed to report slow clicks, and one sender can make up as many shoppers as it likes.
- No rule can both repair real slow clicks and refuse fake ones, because the reports look
  the same. Each rule only chooses which mistake to make.
- The gate never does better than ignoring clients on the fakes. What it adds is that a
  person hears about a real fault that only browsers see. The price is that fakes reach
  that person too.
