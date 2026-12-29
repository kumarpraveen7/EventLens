# Selected development history

This file records selected design changes so the research and implementation history does not
interrupt the current policy description. Current behaviour and results are defined in
[evidence-gate.md](evidence-gate.md) and the linked evaluation documents.

## From telemetry absence to an explicit unknown state

An early guard treated the absence of a score report as evidence that a turn had not been scored.
That conflated a genuinely absent score with a lost report, a lagging replica or an unavailable
record. The policy changed to three record answers:

- `APPLIED`: the effect is known to have happened;
- `NOT_APPLIED`: absence is established by a sufficiently current record with adequate coverage;
- `UNKNOWN`: the record cannot establish either conclusion.

The watermark requirement prevents a stale replica from proving absence.

## Closing the decision-to-execution gap

A repair can become unsafe after it is authorised. The implementation therefore added execution
preconditions and a stable idempotency key. Re-scoring must use an atomic
`rescoreIfUnscored(turn, key)` operation so the check and effect happen in the same transaction.

Record checks were bounded: a caller receives `UNKNOWN` on timeout, outstanding checks are capped,
and a slot remains occupied until the underlying call actually returns. Future-dated
`NOT_APPLIED` answers are rejected rather than treated as fresh.

## Moving the record checks onto PostgreSQL

The testbed exercises a PostgreSQL 16 primary and streaming replica using WAL positions as coverage
watermarks. It tests stale reads, unavailable and slow records, conditional rescoring, concurrent
requests and duplicate delivery.

During development, the first policy comparison executed all policies against one shared
game-server state. The test was changed so each policy uses its own state; this makes the per-policy
execution counts independent. The request-key constraint is scoped to the room's game server.

## Expanding the attack evaluation

The original hand-built attack suite was written by the project author. A search-based attacker
then found five additional attack patterns that were not in that suite. Those cases were fixed and
retained as regression tests. Two colluding players could still get a shared cause blamed, because
the same claim from two players counted as corroboration, though no repair affecting other players
was authorised on it. Independent red-team review remains an open validation step.

## Comparing the gate with what works without it

Until 29 Dec, the gate was compared with no defence, with sanitising the telemetry and with weaker
versions of itself, but never with its own simpler layers: the door, and a game server that refuses
to score a turn twice. On the original nine attacks, those two alone leave the attacker the same two
repairs as the gate does. What they miss is a faked slowdown, false causes acted on, and scores for
turns that never had an answer. Two attacks were added for the last of these, and results are now
counted by the effect an attack has, not only by what was approved
([evidence-gate.md §6.8](evidence-gate.md#68-what-each-layer-stops-by-itself)).

The first version of that comparison concluded that only the gate stops the faked slowdown. That was
wrong: it had left out the simplest rule, ignoring phones for any decision that reaches others, which
stops the same attacks. With that rule added, the gate's case is narrower. It stops the attacks and
leaves decisions on genuine incidents as they were, where ignoring phones changes them both ways.

A review of the same version led to three more changes. The stricter write is now one PostgreSQL
transaction, `rescoreIfAnsweredAndUnscored`, tested while answers arrive and while one is withdrawn.
The search-based attacker also runs against the door with no gate, and wins every game. And what was
called "capacity added" is now called an automatic scale recommendation, because nothing here scales
anything.

The same day, the two-player rule was dropped. No genuine simulated incident had ever needed it, and
two colluding accounts could meet it. A cause or repair that affects everyone now needs evidence
from the server or AWS.

## Reproducibility and research scope

The test workflow runs the Java 21 test suite, the PostgreSQL testbed and the search-based attacker on
fresh runners, for every pull request and every push to main, and attaches reports named for the
tested commit. The ten-seed evaluations vary incidents, forgeries and loss;
they do not independently validate the simulator's design.

The research principles are intended to apply beyond the game, but the present code and evaluation
remain game-specific. The payments/refunds mapping in `evidence-gate.md` is illustrative only.
