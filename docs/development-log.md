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
retained as regression tests. Two colluding players can still influence a shared-cause diagnosis,
but the gate does not authorise a repair that affects other players on that evidence alone.
Independent red-team review remains an open validation step.

## Reproducibility and research scope

The test workflow runs the Java 21 test suite and PostgreSQL testbed on a fresh runner and attaches
reports named for the tested commit. The ten-seed evaluations vary incidents, forgeries and loss;
they do not independently validate the simulator's design.

The research principles are intended to apply beyond the game, but the present code and evaluation
remain game-specific. The payments/refunds mapping in `evidence-gate.md` is illustrative only.
