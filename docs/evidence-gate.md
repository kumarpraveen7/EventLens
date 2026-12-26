# Evidence-gated remediation

Each repair EventLens proposes now gets one of three decisions: **ALLOW** (approved to run
automatically), **DENY** (must not run) or **ESCALATE** (a person decides). Every decision comes
with its reasons and the evidence behind it. This is the policy the paper is about. Detection,
the repair planner and diagnosis are the setting it runs in.

`mvn test` regenerates every number here into `target/evidence-gate.md` (seed 42 for genuine
incidents, seed 7 for the forgeries). The code is in `com.eventlens.provenance`: `EvidenceGate`,
`RepairDecision`, `RecordAnswer` and `SystemOfRecord`. The evaluation is in
`com.eventlens.simulation.EvidenceGateEvaluation`.

## 1. Why the guard needed changing

The guard of 23–24 Dec (docs/forgery.md §6–9) let a re-scoring run automatically if nothing in
telemetry showed the turn had been scored. Its system of record answered only yes or no. Four
situations all came out as "no":

- the turn really wasn't scored;
- the score report was lost on its way to EventLens;
- the database replica asked was behind the primary;
- the record was down or timed out (the tracker treated a failure as no answer).

The first is a reason to re-score. The other three are reasons to wait. With the old yes/no
answers, a lagging replica approves scoring the same turn twice
(`EvidenceGateTest.aStaleReplicaCannotGiveATrustedNotApplied` shows the old policy doing it). An
outside review (26 Dec) pointed this out and set six acceptance criteria (§5).

## 2. The system of record answers in three ways

`SystemOfRecord.scored(turn)` and `applied(sequence)` return a `RecordAnswer`:

| Answer | Meaning | What the gate does with it |
|---|---|---|
| `APPLIED` | The effect is committed. | DENY repeating it. |
| `NOT_APPLIED` | Confirmed absent, by a copy that covers enough of the committed history. | Can count towards ALLOW, if everything else holds. |
| `UNKNOWN` | Can't be established: no record, unavailable, timed out, behind, no watermark, or too old. | ESCALATE. |

**Presence and absence are not equally strong.** A score found on a replica was committed, however
far behind that replica is. Absence proves nothing unless the answer says how much history it
covers. So a `NOT_APPLIED` answer carries two commit positions:

- `coveredThrough`: the last commit the answering copy had applied;
- `requiredThrough`: the primary's position when the question was asked.

The gate trusts the absence only if all of these hold (`RecordAnswer.trusted`):

- both positions are present, and `coveredThrough >= requiredThrough`;
- the answer is no older than 5 s;
- it is dated no more than 1 s in the future (clock skew; settings `max-record-answer-age-ms` and
  `max-clock-skew-ms`).

Otherwise it is `UNKNOWN`, with the reason: `NOT_CAUGHT_UP`, `NO_WATERMARK`, `TOO_OLD` or
`FUTURE_DATED`. Before the fourth review (26 Dec), a future-dated answer had a negative age and
passed. **Absence in a stale replica is UNKNOWN, not NOT_APPLIED.**

For the PostgreSQL testbed (planned for 18–31 Jan), the two positions map onto WAL positions:

1. Read `pg_current_wal_lsn()` on the primary. This is `requiredThrough`.
2. Read `pg_last_wal_replay_lsn()` on the replica. This is `coveredThrough`.
3. Run the query on the replica.

The order matters. The query's snapshot is taken after step 2, so it includes everything up to
`coveredThrough`. This is the design; it hasn't been run against PostgreSQL yet.

**Asking the record safely.** `SystemOfRecord.bounded` (and `withTimeout`, its default form) asks
the record on its own virtual thread:

- **Timeout.** If no answer arrives in time, the caller gets `UNKNOWN (TIMED_OUT)`, and the thread is
  interrupted, which cancels an interruptible call.
- **Cap.** At most 32 checks can be outstanding. A check's slot is freed only when its call really
  returns, so a call that ignores interruption (a blocked socket read) still counts. Past the cap,
  the caller gets `UNKNOWN (OVERLOADED)` at once, and nothing new is started. A hung database
  therefore costs at most 32 threads, not one per request.
- **Failure.** A record that throws gives `UNKNOWN (UNAVAILABLE)`. Before 26 Dec, a failure read as
  "not applied".

`SystemOfRecord.NONE`, used when no record is connected, answers `UNKNOWN (NO_RECORD)`.

**Requirements for the PostgreSQL record (testbed).** The cap bounds what EventLens spends; it
can't end a database call. The JDBC implementation still needs:

- a statement timeout (`Statement.setQueryTimeout`, or `statement_timeout`) shorter than the gate's
  timeout;
- a bounded connection pool with an acquisition timeout;
- cancellation of a timed-out statement (`Statement.cancel`).

## 3. The decision policy (`evidence-gate/1`)

Each proposed repair is judged on its own, by who it reaches:

| Scope | Repairs |
|---|---|
| none | `NO_ACTION` |
| client (one player's own app) | `PUSH_STATE_SNAPSHOT`, `STOP_MEDIA`, `DISCARD_DUPLICATE`, `RESEQUENCE`, `RESEQUENCE_CHAT`, `RETRY_FROM_CLIENT_OUTBOX`, `RESEND_ACK` |
| room (other players, scores) | `REQUEST_REEVALUATION`, `REPLAY_EVENTS`, `REPROCESS_EVENT` |
| infrastructure | `REPLAY_FROM_DLQ`, `REDRIVE_EVENTBRIDGE`, `SCALE_CONSUMER` |

| Decision | When |
|---|---|
| **DENY** | The effect already happened: the server reported it, or the record holds it (`ALREADY_APPLIED`). Parts of a repair that already happened are removed (`PARTLY_APPLIED`); if nothing is left, it is denied. |
| **ALLOW**, client scope | The plan marks it automatic. The lie, if it is one, reaches only the liar's own phone (`CLIENT_SCOPE`). |
| **ALLOW**, room or infrastructure scope | All of these hold: (1) the plan marks it automatic; (2) the finding's evidence is complete; (3) it is corroborated by the server (`CORROBORATED_BY_SERVER`), AWS (`CORROBORATED_BY_INFRASTRUCTURE`) or at least 2 authenticated players (`CORROBORATED_BY_PLAYERS`); (4) for a re-scoring, the record confirms with a current watermark that the turn is unscored (`CONFIRMED_NOT_APPLIED`). Other shared repairs are safe to repeat (`SAFE_TO_REPEAT`; assumptions below). |
| **ESCALATE** | Anything else. The plan requires a person (`PLAN_REQUIRES_APPROVAL`), there is no provenance (`NO_PROVENANCE`), evidence is incomplete (`INCOMPLETE_EVIDENCE`) or uncorroborated (`UNCORROBORATED`), or the record can't confirm absence (`NO_SYSTEM_OF_RECORD`, `RECORD_UNAVAILABLE`, `RECORD_TIMED_OUT`, `RECORD_STALE`, `RECORD_NOT_ASKED`). |

**ALLOW is never "not denied".** Each ALLOW names positive grounds, and an ALLOW of a repair
reaching others cites corroboration and complete evidence.

**What ALLOW means, and doesn't.** ALLOW authorises a repair on the evidence as observed at
`evaluatedAt`. It is not a guarantee that running it later can't repeat an effect. A race shows why:

1. The gate checks turn 42, and the record says NOT_APPLIED.
2. Another worker scores turn 42.
3. An executor acting on the earlier ALLOW scores it again.

The 5 s freshness window narrows this gap but doesn't close it
(`anAllowRunBlindlyCanStillScoreATurnTwice` shows the double score). So each decision also carries:

- **`preconditions`**: what must still hold when the repair runs. For a re-scoring, that is "turn T
  is NOT_APPLIED", with what the gate observed.
- **`idempotencyKey`**: a stable key derived from the room, the repair, the finding and exactly what
  the repair touches. The same repair proposed again gets the same key.

A repair with preconditions must run through an operation that checks them in the same transaction
as the effect, at the game server. That operation is `GameServerRepairs.rescoreIfUnscored(turn,
key)`. It does nothing if the turn already has a score (`ALREADY_APPLIED`) or the key was already
used (`DUPLICATE_REQUEST`). `GameServerRepairs.run` runs a decision this way: it refuses a DENY, and
runs an ESCALATE only once a person has approved it.

In PostgreSQL this is one transaction, with a unique constraint on the turn's score and one on the
key. A conflict on either changes nothing. The simulated server (`simulation.ReplicatedRecord`)
implements the contract; the real game server would have to. EventLens itself still only plans and
authorises. A re-scoring of several turns is judged
turn by turn. When the record confirms some turns and not others, the result is two decisions: ALLOW
for the confirmed turns, ESCALATE for the rest.

Every decision (`GET /api/streams/{id}/repair-decisions`) carries:

- the outcome;
- the repair as it would run (trimmed, and marked automatic only on ALLOW);
- its scope and reason codes, each with a line of detail;
- the supporting event ids;
- the evidence that it already happened;
- the record's answers;
- whether the evidence is complete, and whether a person must approve;
- the policy version and the time of the decision.

For example, the live `evaluator` demo returns this for the re-scoring (abridged):

```json
{
  "outcome": "ESCALATE",
  "action": { "type": "REQUEST_REEVALUATION", "turnIds": ["turn-1"], "automatic": false, "...": "..." },
  "scope": "ROOM",
  "reasons": [
    { "code": "NO_SYSTEM_OF_RECORD", "detail": "can't confirm it hasn't been scored: turn-1 (no system of record is connected)" },
    { "code": "CORROBORATED_BY_SERVER", "detail": "the game server's own reports support it" },
    { "code": "CORROBORATED_BY_INFRASTRUCTURE", "detail": "AWS-side reports support it" }
  ],
  "evidenceComplete": true,
  "requiresHumanApproval": true,
  "policyVersion": "evidence-gate/1 (fresh-record, k=2)",
  "preconditions": [ { "target": "turn turn-1", "mustBe": "NOT_APPLIED", "observed": "record (unnamed): UNKNOWN (NO_RECORD)" } ],
  "idempotencyKey": "eventlens-…"
}
```

For the `cheater` demo, it returns DENY with `ALREADY_APPLIED`, and lists as contradicting evidence
"turn turn-1: server report …-e4": the server's own score report, by event id.

**Assumptions, stated so they can be checked.**

- Apps apply events by sequence number, so a repeated replay is harmless.
- DLQ replays, EventBridge redrives and server reprocessing carry the event's idempotency key.
- Re-scoring is the effect whose repeat changes a result, so it is the one the record must confirm
  absent (`EvidenceGate.CONFIRM_ABSENCE_BEFORE`). A deployment where another repair isn't idempotent
  must add it there.
- Client-scope repairs run on the player's own word. This is by design (the blast-radius rule), and
  it is why the two lies about the attacker's own phone still get their repair.

## 4. Results

**Re-scorings on 300 genuine incidents, counted per turn.** "Unsafe" means the server had already
scored the turn. All three policies decide the same plans, with the same telemetry lost.

| Telemetry lost | Telemetry-only guard: unsafe approved | needed approved | Gate, no record: unsafe approved | needed approved | needed held for a person | Gate + record: unsafe approved | needed approved | needed held |
|---|---|---|---|---|---|---|---|---|
| 0% | 0 | 1164 | 0 | 0 | 1164 | 0 | 1164 | 0 |
| 1% | 0 | 1150 | 0 | 0 | 1150 | 0 | 1150 | 0 |
| 5% | 134 | 1110 | 0 | 0 | 1110 | 0 | 1110 | 0 |
| 10% | 524 | 1033 | 0 | 0 | 1033 | 0 | 1033 | 0 |

- **This is the security–availability trade-off, measured.** The telemetry-only guard automates
  every needed re-scoring, but under loss it also approves unsafe ones.
- The gate with no record approves nothing unsafe and nothing needed: every re-scoring goes to a
  person. That is what the running app does today.
- With a complete, current record, the gate keeps all of them and approves nothing unsafe.
- The record in this experiment is perfect. A lagging or unavailable one is the next experiment (§6).

**All repairs on genuine incidents, no loss.** 2,532 decisions.

| Decision | Gate, no record | Gate + record |
|---|---|---|
| ALLOW | 1,487 | 2,238 |
| DENY | 37 | 186 |
| ESCALATE | 1,008 | 108 |

- Without a record, 900 re-scoring decisions are escalated for `NO_SYSTEM_OF_RECORD`.
- The 108 escalations left with the record are all `SCALE_CONSUMER`, which the plan never automates.
- The record adds 149 denials: replays of events it shows were already applied.

**Attacks** (the nine forgeries, 100 each). The share of incidents where the attacker's wanted
repair is approved automatically is 22% under all three policies, at every loss rate up to 10%.
That is exactly the two lies about the attacker's own phone (2 of 9). The stricter policy doesn't
change what the attacks get, because the guard's earlier checks already stopped the other seven.

**Every decision explains itself.** Across the genuine and forged incidents, all four loss rates
and all three policies, `EvidenceGateEvaluationTest` checks the explanation of each of the 100,056
decisions (`EvidenceGateTest.explains`):

- every decision has a reason and supporting evidence;
- every DENY says what shows the effect already happened;
- every ESCALATE has a blocking reason;
- every ALLOW has positive grounds and no blocking reason.

**Earlier results are unchanged.** All 16 reports `mvn test` wrote before this change are
byte-identical after it. The published "guard" column is the same policy, kept as
`ProvenanceGuard.trustingTelemetryAbsence()` (the `TELEMETRY_ABSENCE` proof). The "guard + record"
column is now produced by the gate, with identical numbers.

## 5. Acceptance criteria and their tests

| Criterion | Tests (`EvidenceGateTest` unless noted) |
|---|---|
| 1. A confirmed applied operation is never approved again | `aConfirmedAppliedEffectIsNeverApprovedAgain`: every combination of 10 turn states × 2 turns × 3 kinds of support × complete or not × both policies, over 1,000 decisions. Also `theRecordHoldingTheScoreDeniesTheRescore`. |
| 2. A stale replica can't give a trusted NOT_APPLIED | `aStaleReplicaCannotGiveATrustedNotApplied` uses the real detector with a primary/replica record (`simulation.ReplicatedRecord`), lagging, as a naive yes/no store, and caught up. `anAnswerOlderThanThePolicyAllowsIsNotProof`. |
| 3. An unavailable record gives UNKNOWN | `anUnavailableRecordGivesUnknown` (replica down; primary's position unreadable), `aSlowRecordTimesOutAsUnknown`, `withNoRecordConnectedARescoreIsEscalatedNotAllowed`, and `ProvenanceTrackerTest.aRecordThatCannotAnswerGivesUnknown`. |
| 4. UNKNOWN never authorises a repair reaching others | `unknownNeverAuthorisesARepairThatReachesOthers`: every UNKNOWN cause × every kind of support, alone and next to a confirmed turn. |
| 5. Every decision has reasons and evidence references | `everyDecisionNamesItsReasonsAndEvidence`, `EvidenceGateEvaluationTest` (all 100,056 decisions), `EventIngestControllerTest.repairDecisionsExplainTheRepairPlan`. |
| 6. Each repair is judged on its own scope | `eachRepairIsJudgedOnItsOwnScope` (one player: the snapshot to their phone runs, the re-scoring waits), `aRescoreOfSeveralTurnsIsJudgedTurnByTurn`. |

The fourth review (26 Dec) raised four findings. Three are fixed and tested; the fourth is for the
testbed.

| Finding | Tests (`EvidenceGateTest`) |
|---|---|
| A. Time of check vs time of use | `anAllowRunBlindlyCanStillScoreATurnTwice` (the race, shown happening), `theConditionalOperationClosesTheRace`, `runningTheSameAllowManyTimesAtOnceHasOneEffect` (32 executors, one key), `differentRepairsRacingOnOneTurnStillScoreItOnce` (32 executors with different keys, 20 rounds), `decisionsCarryWhatMustStillHoldAndAStableKey`, `anEscalatedRepairRunsOnlyOnceAPersonApproves`. Every decision in the evaluation also carries a key, and a precondition per turn for re-scorings. |
| B. A timeout didn't cancel the call | `aTimedOutCheckIsCancelled`, `outstandingChecksAreCapped` (a call that ignores interruption keeps its slot until it ends; past the cap, UNKNOWN at once) |
| C. Future-dated answers passed | `anAnswerDatedInTheFutureIsNotProof`; future-dated answers are also in the criterion 1, 4 and 5 sweeps. |
| D. Idempotency assumptions unverified | Not testable in the simulation. It is a testbed acceptance test (§6). |

**Do the tests catch real mistakes?** Eleven deliberate breakages were each tried, then reverted:

- trusting a lagging replica;
- letting UNKNOWN turns through;
- not trimming scored turns;
- skipping corroboration;
- reading a record failure as "not applied";
- allowing a whole re-scoring when any turn is confirmed;
- removing the clock-skew check;
- not cancelling a timed-out call;
- freeing a slot at the timeout instead of when the call ends;
- a server operation that doesn't check the score at run time;
- a server whose check and effect aren't one atomic step.

Each was caught by at least one of the tests above. The last needed the different-keys test: with
one shared key, the key check alone hid it.

## 6. When the record is behind, down or slow, and when telemetry is lost in outages

`mvn test` writes these to `target/record-conditions.md` (`RecordConditionsTest`) and
`target/bursty-loss.md` (`BurstyLossTest`).

### 6.1 The record behind, down or slow

**Set-up.** §4 decides at the end of each incident, after all its telemetry has arrived. A running
system decides when a finding is raised, and that is when a lagging replica can miss a score
committed a moment earlier. So here each finding's repairs are decided as soon as it is raised,
with no delay (`RecordConditionsEvaluation.decideAsRaised`).

The game server's database commits each effect when it happens, whether or not its telemetry
arrives. It answers one of four ways:

- **primary**: never behind;
- **replica**: some time behind, with both watermarks;
- **replica that waits**: up to 1 s for the replica to reach the primary's position before
  answering;
- **yes/no replica**: answers "not scored" with no watermark, like the record before 26 Dec.

A share of checks can also fail or time out.

Two policies decide the same findings:

- the gate's default;
- the 23–24 Dec yes/no guard, for which a record that can't confirm a score means "not scored".

Re-scorings are counted per turn. "Unsafe" means the server had already scored the turn when the
repair was decided. The incidents are the 300 genuine ones (seed 42) and the nine forgeries, with
10% of telemetry lost independently. At 5% the pattern is the same, with smaller numbers.

| Record | Yes/no guard: unsafe approved | Gate: unsafe approved | Gate: needed approved | Gate: needed held for a person |
|---|---|---|---|---|
| primary | 0 | 0 | 1033 | 0 |
| replica, 50 ms behind | 0 | 0 | 1033 | 0 |
| replica, 500 ms behind | 1 | 0 | 4 | 1029 |
| replica, 2 s behind | 2 | 0 | 0 | 1033 |
| replica, 20 ms behind, 3 s behind on 5% of checks | 0 | 0 | 989 | 44 |
| replica that waits ≤1 s, 500 ms behind | 0 | 0 | 1033 | 0 |
| replica that waits ≤1 s, 20 ms behind, 3 s on 5% of checks | 0 | 0 | 989 | 44 |
| yes/no replica, 500 ms behind | 1 | 0 | 0 | 1033 |
| yes/no replica, 10 s behind | 62 | 0 | 0 | 1033 |
| primary, 10% of checks fail | 45 | 0 | 945 | 88 |
| primary, 50% of checks time out | 260 | 0 | 546 | 487 |

- **The gate approved no unsafe re-scoring in any condition.** All 564,621 decisions passed the
  explanation check (§4).
- **The yes/no guard did approve unsafe re-scorings.** It approved up to 62 with a replica 10 s
  behind and 260 when half the checks time out. Each was a turn whose score report was lost while
  the record couldn't show the score. The gate held every one of them for a person.
- **A replica behind at all can rarely prove absence.** The primary is busy: some commit lands in
  almost any 500 ms window, so a replica 500 ms behind is nearly always short of the primary's
  position. The gate then held 1,029 of 1,033 needed re-scorings. This is the watermark rule doing
  its job, and it is costly.
  - Waiting up to 1 s for the replica to catch up restores all of them.
  - So does asking the primary.
  - Only spikes longer than the wait remain: 3 s spikes on 5% of checks held 4.3%.
- **For the testbed:** answer "not applied" from the primary, or from a replica that is polled until
  its replay position (`pg_last_wal_replay_lsn()`) reaches the primary's position read first, within
  a budget. A plain replica read can prove presence, never absence.
- **Failures cost what they fail.** 10% of checks failing held 8.5% of needed re-scorings; half
  timing out held 47%. Nothing unsafe got through.
- **Attacks:** 22% everywhere, the two lies about the attacker's own phone. The early re-score
  attack is still stopped, because its claim rests on one player.

### 6.2 Telemetry lost in outages

**Set-up.** Earlier tables lose each report independently. Here a reporter goes offline (a
Gilbert–Elliott model) and everything it sends is lost until it comes back. A reporter is a player's
app, the game server, or an AWS source. The average share lost is the same as before. The outages
are either per reporter, lasting 5 or 20 reports on average, or all reporters at once (EventLens's
own network failing). Decisions are at the end of each incident, as in docs/forgery.md §9.

| Lost | How | Unsafe re-scorings approved: telemetry-only guard | gate + record | Needed run: gate + record | Rules right: telemetry-only guard | gate + record |
|---|---|---|---|---|---|---|
| 1% | independent | 0 | 0 | all 1150 | 172 | 243 |
| 1% | per reporter, outages of 5 | 155 | 0 | all 1157 | 184 | 241 |
| 5% | independent | 134 | 0 | all 1110 | 89 | 239 |
| 5% | per reporter, outages of 5 | 652 | 0 | all 1068 | 150 | 241 |
| 5% | all at once, outages of 20 | 216 | 0 | all 1114 | 180 | 238 |
| 10% | independent | 524 | 0 | all 1033 | 42 | 236 |
| 10% | per reporter, outages of 5 | 1232 | 0 | all 1003 | 125 | 238 |
| 10% | per reporter, outages of 20 | 380 | 0 | all 991 | 161 | 232 |
| 10% | all at once, outages of 20 | 392 | 0 | all 980 | 160 | 230 |

The full table, with every combination, is in `target/bursty-loss.md`.

- **Outages defeat the telemetry-only guard far more than independent loss at the same rate.** At 1%
  it approved no unsafe re-scorings; with short outages it approved 155. At 10%, 524 became 1,232.
  The reason is redundancy. The server reports each score twice, in a row (`ANSWER_VALIDATED`, then
  `SCORE_UPDATED`). Independent loss rarely loses both; an outage loses them together.
- **With the record, the gate approved none unsafe in any loss pattern, and ran every needed
  re-scoring.** The rules act correctly on 230–243 of 300 incidents throughout, with at most 3 wrong.
- Longer outages hurt the telemetry-only guard less than short ones at the same rate (380 against
  1,232 at 10%). Why hasn't been analysed yet.

## 7. Limits and what comes next

- **The record is still simulated.** §6 measures what a lagging, naive, down or slow record and
  outage-style loss cost, but with a model of the database. The PostgreSQL primary/replica testbed
  (18–31 Jan) must check two things against real replication lag:
  - the watermark design;
  - the "wait for catch-up" answer that §6.1 shows is needed for availability.

  The lag values are illustrative, not measured.
- **Decisions in §6.1 have no delay.** Acting the moment a finding is raised is the worst case for a
  lagging replica. Deciding later gives a replica more time to catch up.
- **The running app has no record**, so it escalates every re-scoring. That is the intended
  fail-closed default. A deployment would connect the game server's database through
  `SystemOfRecord`, with answers scoped to the room.
- **The idempotency assumptions** (§3) are assumptions. An idempotency key existing is not proof that
  the consumer enforces it. The testbed must deliver each "safe to repeat" repair twice, and
  concurrently, and show one business effect. A repair that fails must be moved into
  `CONFIRM_ABSENCE_BEFORE`.
- **The conditional contract exists only in the simulated server.** Claims about duplicate-free
  remediation hold only where the game server offers `rescoreIfUnscored` atomically. Until the
  testbed's PostgreSQL implementation passes `differentRepairsRacingOnOneTurnStillScoreItOnce`,
  the paper should say ALLOW authorises on a recent observation, not that EventLens makes
  duplicate remediation safe.
- **Comparison with taint-based sanitisation is planned, not done** (11–17 Jan).
  - AIOpsShield (Pasquini et al., USENIX Security 2026) masks the telemetry fields its set-up finds
    a user can control.
  - The gate keeps a player's claim, and so its use for diagnosis, but limits its authority. The
    claim alone can't approve a repair that reaches others.
  - The planned comparison measures both protection and diagnostic utility, against an
    "AIOpsShield-inspired" baseline (not a reproduction).
- **Diagnosis and repair are separate decisions.** A diagnosis can pass every check (the cause is
  well supported), while the re-scoring it recommends is still escalated, because the record can't
  confirm the turn is unscored. The demo now says so.
