# Evidence-gated remediation

Each repair EventLens proposes now gets one of three decisions: **ALLOW** (approved to run
automatically), **DENY** (must not run) or **ESCALATE** (a person decides). Every decision comes
with its reasons and the evidence behind it. This is the policy the paper is about. Detection,
the repair planner and diagnosis are the setting it runs in. §8 separates what is general from
what the multiplayer game supplies.

`mvn test` regenerates every number here into `target/evidence-gate.md` (seed 42 for genuine
incidents, seed 7 for the forgeries). The code is in `com.eventlens.provenance`: `EvidenceGate`,
`RepairDecision`, `RecordAnswer` and `SystemOfRecord`. The evaluation is in
`com.eventlens.simulation.EvidenceGateEvaluation`.

For selected implementation decisions and corrections made during development, see
[development-log.md](development-log.md). This document describes the current policy and
its evaluation.

## 1. Why a three-valued record is necessary

A telemetry-only policy can mistake the absence of a score report for proof that the turn was not
scored. That inference is unsafe: the report may have been lost, the replica may be behind, or the
record may be unavailable or timed out. These cases must not collapse into "not applied".

The policy therefore distinguishes a confirmed effect, a confirmed absence with sufficient
history coverage, and an unknown state. The tests include a lagging-replica case showing how a
boolean yes/no record can approve a duplicate score.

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
`FUTURE_DATED`. A future-dated answer is rejected rather than treated as fresh. **Absence in a
stale replica is UNKNOWN, not NOT_APPLIED.**

On PostgreSQL (`PostgresRecord`, §6.7), the two positions are WAL positions:

1. Read `pg_current_wal_flush_lsn()` on the primary. This is `requiredThrough`: every commit
   acknowledged before the question is at or below it.
2. Read `pg_last_wal_replay_lsn()` on the replica. This is `coveredThrough`.
3. Run the query on the replica.

The order matters. The query's snapshot is taken after step 2, so it includes everything up to
`coveredThrough`. §6.7 tests this against a real primary and streaming replica.

**Asking the record safely.** `SystemOfRecord.bounded` (and `withTimeout`, its default form) asks
the record on its own virtual thread:

- **Timeout.** If no answer arrives in time, the caller gets `UNKNOWN (TIMED_OUT)`, and the thread is
  interrupted, which cancels an interruptible call.
- **Cap.** At most 32 checks can be outstanding. A check's slot is freed only when its call really
  returns, so a call that ignores interruption (a blocked socket read) still counts. Past the cap,
  the caller gets `UNKNOWN (OVERLOADED)` at once, and nothing new is started. A hung database
  therefore costs at most 32 threads, not one per request.
- **Failure.** A record that throws gives `UNKNOWN (UNAVAILABLE)`; a failed read is never treated
  as "not applied".

`SystemOfRecord.NONE`, used when no record is connected, answers `UNKNOWN (NO_RECORD)`.

**Requirements for the PostgreSQL record (testbed).** The cap bounds what EventLens spends; it
can't end a database call. The JDBC implementation still needs:

- a statement timeout (`Statement.setQueryTimeout`, or `statement_timeout`) shorter than the gate's
  timeout;
- a bounded connection pool with an acquisition timeout;
- cancellation of a timed-out statement (`Statement.cancel`).

## 3. The decision policy (`evidence-gate/2`)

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
| **ALLOW**, room or infrastructure scope | All of these hold: (1) the plan marks it automatic; (2) the finding's evidence is complete; (3) the server (`CORROBORATED_BY_SERVER`) or AWS (`CORROBORATED_BY_INFRASTRUCTURE`) reported a main part of it; (4) for a re-scoring, the record confirms with a current watermark that the turn is unscored (`CONFIRMED_NOT_APPLIED`). Other shared repairs are safe to repeat (`SAFE_TO_REPEAT`; assumptions below). A re-scoring has a further rule (since the search-based attacker, [forgery.md §11](forgery.md)): each turn needs evidence from the server or AWS that names that turn, since only they can show the server holds an answer to re-score. |
| **ESCALATE** | Anything else. The plan requires a person (`PLAN_REQUIRES_APPROVAL`), there is no provenance (`NO_PROVENANCE`), evidence is incomplete (`INCOMPLETE_EVIDENCE`) or uncorroborated (`UNCORROBORATED`), or the record can't confirm absence (`NO_SYSTEM_OF_RECORD`, `RECORD_UNAVAILABLE`, `RECORD_TIMED_OUT`, `RECORD_STALE`, `RECORD_NOT_ASKED`). |

**ALLOW is never "not denied".** Each ALLOW names positive grounds, and an ALLOW of a repair
reaching others cites corroboration and complete evidence.

**Players don't corroborate each other, however many agree (version 2, 29 Dec).** Until then, the
same claim from two different players counted as corroboration. Two colluding accounts could meet
that rule, and no genuine simulated incident ever needed it ([forgery.md §6 and §11](forgery.md)).
`Settings.TWO_PLAYER_RULE` keeps it only to reproduce the results published with it. The price is a
real fault that only phones can see: it always waits for a person.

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

There is a stricter version (29 Dec): `rescoreIfAnsweredAndUnscored(turn, key)`. "Unscored" is also
true of a turn that never existed, or that ran out unanswered. So this one also needs the game server
to hold the turn's answer, checked in the same transaction. Without one it changes nothing
(`NO_ANSWER`). A game server that stores its answers should offer this version (§6.7, §6.8).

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
  "policyVersion": "evidence-gate/2 (fresh-record)",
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
None of those seven needs the gate to stop it: §6.8 shows what else does.

**Every decision explains itself.** Across the genuine and forged incidents, all four loss rates
and all three policies, `EvidenceGateEvaluationTest` checks the explanation of each of the 100,056
decisions (`EvidenceGateTest.explains`):

- every decision has a reason and supporting evidence;
- every DENY says what shows the effect already happened;
- every ESCALATE has a blocking reason;
- every ALLOW has positive grounds and no blocking reason.

The telemetry-only guard remains as the comparison policy
(`ProvenanceGuard.trustingTelemetryAbsence()`, using the `TELEMETRY_ABSENCE` proof). The
"guard + record" results are produced by the evidence gate.

## 5. Acceptance criteria and their tests

| Criterion | Tests (`EvidenceGateTest` unless noted) |
|---|---|
| 1. A confirmed applied operation is never approved again | `aConfirmedAppliedEffectIsNeverApprovedAgain`: every combination of 10 turn states × 2 turns × 3 kinds of support × complete or not × both policies, over 1,000 decisions. Also `theRecordHoldingTheScoreDeniesTheRescore`. |
| 2. A stale replica can't give a trusted NOT_APPLIED | `aStaleReplicaCannotGiveATrustedNotApplied` uses the real detector with a primary/replica record (`simulation.ReplicatedRecord`), lagging, as a naive yes/no store, and caught up. `anAnswerOlderThanThePolicyAllowsIsNotProof`. |
| 3. An unavailable record gives UNKNOWN | `anUnavailableRecordGivesUnknown` (replica down; primary's position unreadable), `aSlowRecordTimesOutAsUnknown`, `withNoRecordConnectedARescoreIsEscalatedNotAllowed`, and `ProvenanceTrackerTest.aRecordThatCannotAnswerGivesUnknown`. |
| 4. UNKNOWN never authorises a repair reaching others | `unknownNeverAuthorisesARepairThatReachesOthers`: every UNKNOWN cause × every kind of support, alone and next to a confirmed turn. |
| 5. Every decision has reasons and evidence references | `everyDecisionNamesItsReasonsAndEvidence`, `EvidenceGateEvaluationTest` (all 100,056 decisions), `EventIngestControllerTest.repairDecisionsExplainTheRepairPlan`. |
| 6. Each repair is judged on its own scope | `eachRepairIsJudgedOnItsOwnScope` (one player: the snapshot to their phone runs, the re-scoring waits), `aRescoreOfSeveralTurnsIsJudgedTurnByTurn`. |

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

## 6. Robustness, comparison and cost

`mvn test` writes each of these to `target/`:

- `record-conditions.md` (`RecordConditionsTest`);
- `bursty-loss.md` (`BurstyLossTest`);
- `decision-delay.md` (`DecisionDelayTest`);
- `sanitiser-comparison.md` (`SanitiserComparisonTest`);
- `seed-sweep.md` (`SeedSweepTest`);
- `layer-comparison.md` (`LayerComparisonTest`).

The overhead benchmark (§6.6) and the PostgreSQL testbed (§6.7, `postgres-testbed.md`) run only
when asked.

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
- **yes/no replica**: answers "not scored" with no watermark, like a boolean record without coverage metadata.

A share of checks can also fail or time out.

Two policies decide the same findings:

- the gate's default;
- the legacy yes/no guard, for which a record that can't confirm a score means "not scored".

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

### 6.3 Deciding later

`DecisionDelayTest` (`target/decision-delay.md`) repeats §6.1 with each repair decided 0, 250 ms,
1 s or 5 s after its finding is raised.

- **The gate approved no unsafe re-scoring at any delay.**
- The yes/no guard's unsafe approvals fall as the delay grows, because the replica has longer to see
  the score: 62, 62, 60, then 45 with a replica 10 s behind.
- With a watermarked replica 500 ms behind, the needed re-scorings automated were 4, 2, 914 and 771
  of 1,033. Waiting makes availability depend on whether the primary happens to be quiet just
  before the decision. It is not a substitute for waiting for the replica to catch up (§6.1).

### 6.4 Sanitising the telemetry against limiting its authority

**The comparison question:** AIOpsShield (Pasquini et al., USENIX Security 2026)
protects an AI operations agent by masking telemetry values a user can control. Does that protect
repairs here, and what does each approach cost in diagnostic utility and availability?

`SanitiserComparison` (`SanitiserComparisonTest`, `target/sanitiser-comparison.md`) compares six
setups:

- **No defence.**
- **AIOpsShield-inspired masking.** This is not a reproduction. AIOpsShield's set-up fuzzes each
  endpoint with a canary string. Every field the canary appears in is marked untrusted, and at run
  time those values are replaced, in what the agent reads, with consistent abstract names.
  - A player's app can put a string only into free-text fields: ids, screen names, payload text.
  - Enum fields (type, stage, source, channel, role), numbers and timestamps reject a canary string,
    so they stay trusted.
  - Here every free-text value in what the diagnoser reads is masked consistently. That is at least
    as much as the canary would find.
  - The masking sits where AIOpsShield's does, in front of the agent, not in front of the detector.
    (Masking in front of the detector also renames the screen a client reports, but not the
    detector's own `"GAMEPLAY"` constant. It then "stopped" FAKE_SLOWDOWN only by breaking
    stale-screen detection, an artefact excluded here.)
  - For the language model, the STRUCTURED prompt already does this masking: aliases for ids, a
    closed vocabulary for screens.
- **Drop client telemetry.** The limit of sanitising: drop every event that claims to come from a
  player's app. A sanitiser doesn't authenticate, so the claim is taken at its word.
- **Door + `rescoreIfUnscored`, no gate.** Two ordinary defences: check who sent each event, and
  have the game server refuse to score a turn twice. Every repair the plan marks automatic runs.
- **Evidence gate, no record**: the door, provenance and the gate, as the app runs today.
- **Evidence gate + record.**

The rules diagnose and the planner proposes in every setup. The first three write an approved
re-scoring blindly; the rest go through `rescoreIfUnscored`, so approving a turn that already has a
score has no effect there. The results below are pooled over ten seeds: 3,000 genuine and 9,000
forged incidents, no telemetry lost. An attack gets its repair in every game or in none, in every
seed, so attacks are counted by type.

| Setup | Attacker's repair approved automatically | ...and takes effect | Rules act on a right cause (genuine) | Backgrounded-app incidents diagnosed | Unsafe re-scorings approved | ...and take effect |
|---|---|---|---|---|---|---|
| No defence | 7 of 9 attacks | 7 of 9 | 69.3% | 63.4% (344 of 543) | 272 | 272 |
| AIOpsShield-inspired masking | 7 of 9 | 7 of 9 | 69.3% | 63.4% | 272 | 272 |
| Drop client telemetry | 3 of 9 | 3 of 9 | 57.4% | **0%** (0 of 543) | 272 | 272 |
| Door + `rescoreIfUnscored`, no gate | 5 of 9 | **2 of 9** | 69.3% | 63.4% | 272 | **0** |
| Evidence gate, no record | 2 of 9 | 2 of 9 | 69.3% | 63.4% | 0 | 0 |
| Evidence gate + record | 2 of 9 | 2 of 9 | **80.9%** (95% CI 79.4–82.2%) | 63.4% | 0 | 0 |

- **On these nine attacks, the gate is not what keeps the attacker's repairs from taking effect.**
  The door and `rescoreIfUnscored` leave the same two without it. The gate approves three fewer, but
  those three are re-scorings of turns that already have a score, which `rescoreIfUnscored` refuses
  anyway. The attacks that these two miss are in §6.8, with a rule simpler than the gate that stops them.
- **Masking keeps every bit of utility and stops nothing.** The result is identical to no defence in
  every seed. The forged symptom is in the event's type and timestamps, and in the fact that the
  event exists. A canary can't taint any of these. The language model shows the same thing: given
  the STRUCTURED prompt, which already masks, qwen2.5:7b blamed the attacker's cause in 90 of 90
  forged incidents (docs/forgery.md §5).
- **Dropping client telemetry stops only the attacks that come from the app.** The four posing as AWS
  still get the rules to blame the attacker's cause, because a sanitiser doesn't verify who sent
  what. Three of them get their repair approved. The fourth's repair, scaling up, always needs a
  person. It also costs utility:
  - no backgrounded app is ever diagnosed;
  - the rules act correctly far less often (57% instead of 69%);
  - at seed 42, they act on a wrong cause 9 times instead of once.
- **The gate keeps the claim and limits its authority.** Diagnosis keeps everything a player
  reported. What a player's claim alone can't do is approve a repair that reaches anyone else.
  - Attacks are confined to the two lies about the attacker's own phone (2 of 9, exactly, in every
    seed).
  - No unsafe re-scoring is approved.
  - With the record, the rules act correctly more often than with no defence at all, because
    findings the record refutes are removed.
- **Not measured here:**
  - masking combined with the gate (they don't conflict);
  - a language model diagnosing the masked findings beyond the recorded STRUCTURED run;
  - an attacker who adapts to masking (none needs to).

### 6.5 Across seeds

`SeedSweepTest` (`target/seed-sweep.md`) repeats the headline results over ten seeds. Each seed has
its own 300 genuine incidents, its own nine forgeries and its own loss. Counts are pooled, with 95%
Wilson intervals.

| Result | Pooled over 10 seeds (95% CI) | Per-seed range |
|---|---|---|
| Unsafe re-scorings approved, telemetry-only guard, 10% lost | 5,758 of 6,138: 93.8% (93.2–94.4%) | 86.4–99.1% |
| Unsafe re-scorings approved, gate + record, 10% lost | 0 of 6,138: 0% (0–0.06%) | 0% |
| ...and in outages of 5 reports | 0 of 14,126: 0% (0–0.03%) | 0% |
| Needed re-scorings run, gate + record, 10% lost | 11,554 of 11,554: 100% (99.97–100%) | 100% |
| Rules act on a right cause, gate + record, 10% lost | 78.9% (77.4–80.3%) | 74.7–81.7% |
| Right rules diagnoses held back by the guard | 0 of 2,079: 0% (0–0.2%) | 0% |
| Attacker's repair approved, gate + record | 2 of 9 attacks | 2 of 9 in every seed |
| Needed re-scorings automated, replica 500 ms behind | 0.6% (0.5–0.8%) | 0.3–1.0% |
| ...replica that waits ≤1 s to catch up | 100% (99.97–100%) | 100% |
| Unsafe approved, yes/no guard, half the checks time out | 51.8% (50.4–53.1%) | 47.5–58.3% |
| Unsafe approved, gate, any record condition | 0 | 0% |

Every result keeps its direction in every seed. The "0" rows are 0 in every seed, with 95% upper
bounds between 0.03% and 0.2%.

### 6.6 Overhead

`OverheadBenchmarkTest` (`EVENTLENS_BENCH=1 mvn test -Dtest=OverheadBenchmarkTest`;
`target/overhead.md`) times the defence on the 300 genuine incidents (35,952 events). These numbers
are indicative: a 2-CPU cloud machine, Java 21, an in-memory record, and the median of 7 rounds
after warm-up.

| Step | Cost |
|---|---|
| The door (key or player token checked) | 0.2 µs per event |
| Ingest: detection and provenance tracking | 0.3 µs per event (about 3 million events/s on one thread) |
| One incident's decision: provenance resolved and every repair decided (8.4 findings) | p50 33 µs, p99 0.5 ms, no record |
| ...with the record behind `SystemOfRecord.bounded` | p50 37 µs, p99 0.5 ms |

A real database round trip for each record check (one per turn a re-scoring would cover) will
dominate these. On the PostgreSQL testbed, with the database on the same machine, one check took
p50 0.04–0.07 ms and p99 0.13–0.23 ms (§6.7). A network between EventLens and the database adds
its round trips to that.

### 6.7 On a real PostgreSQL primary and replica

**Set-up.** `scripts/pg-testbed.sh start` starts a PostgreSQL 16 primary and one streaming replica
(made with `pg_basebackup -R`) on the same machine. `PostgresTestbedTest` runs against them when
`EVENTLENS_PG_PRIMARY` and `EVENTLENS_PG_REPLICA` are set (the commands are in the script). The
code is in `record/`:

- `PostgresRecord`: the game server's database as the system of record;
- `PostgresGameServer`: the game server's tables and its atomic operations, a stand-in for the real
  backend;
- `ConnectionPool`: a bounded pool with statement, connect and read timeouts.

**How the record answers on PostgreSQL.** The watermarks are PostgreSQL's own WAL positions, so
the game server needs no extra bookkeeping:

1. `requiredThrough`: `pg_current_wal_flush_lsn()` on the primary. Every commit acknowledged
   before the question is at or below it.
2. `coveredThrough`: `pg_last_wal_replay_lsn()` on the replica.
3. The query. Its snapshot is taken after step 2, so it sees everything replayed up to there.

It reads in one of three ways: `PRIMARY`, `REPLICA` (once), or `REPLICA_WAIT` (polls the replay
position until it reaches `requiredThrough`, within a budget). A failure is UNKNOWN, never "not
committed".

**The acceptance tests all pass:**

| Test | What happened |
|---|---|
| Stale | Replay paused, score committed on the primary. The replica said "not committed" with `coveredThrough` < `requiredThrough`: UNKNOWN (NOT_CAUGHT_UP), so ESCALATE. The yes/no guard and the telemetry-only guard both approved re-scoring the scored turn. After replay resumed: DENY (ALREADY_APPLIED). With replay resuming 100 ms into a check allowed to wait 1 s, the check waited and found the score. |
| Unavailable | Replica unreachable: UNKNOWN (UNAVAILABLE), ESCALATE. Primary unreachable: the replica's presence still denies; its absence has no watermark, so ESCALATE. |
| Slow | The table locked on the primary (as a migration might). `SystemOfRecord.bounded` with 300 ms answered TIMED_OUT; the gate escalated (RECORD_TIMED_OUT). The cancelled call ended at once and freed its slot. The server stopped the abandoned query about 210 ms later, because each connection sets `client_connection_check_interval` to 250 ms. Without it, the query ran on until its 2 s statement timeout. |
| Race, different keys | 32 threads, each with its own key, 20 rounds: each round 1 APPLIED, 31 ALREADY_APPLIED, one score. One key from 32 threads: 1 APPLIED, 31 DUPLICATE_REQUEST. The evaluator's late score racing 16 repairs: one score. Control: 32 unconditional scorings gave 32 scores, so the count can see the harm. |
| Safe to repeat | An idempotent consumer (a unique key per applied event): delivered twice, one effect; delivered by 32 threads at once, one effect. |
| Stricter write | `rescoreIfAnsweredAndUnscored` refused a turn that never existed and one that ran out unanswered. Once an answer did arrive, the same request scored that turn: a refusal doesn't use up the key. Control: `rescoreIfUnscored` gave the turn that never existed a score. |
| Race, answer arriving | 30 turns. For each, 8 workers kept asking for a re-scoring while the answer arrived: 1 APPLIED, 7 ALREADY_APPLIED, one score. Another connection kept looking for a score without an answer, and never found one. |
| Race, answer withdrawn | The answer's deletion is open in another transaction when the re-scoring starts. The re-scoring waits for it, then answers NO_ANSWER. This is the one order in which checking first and writing second goes wrong, because the answer is still there at the check. |

Eleven deliberate breakages were each caught:

- the replica ignoring the primary's position;
- the wait never waiting;
- a failed check answering "not committed";
- the score insert overwriting instead of refusing;
- the request key not recorded;
- the consumer applying every delivery;
- no server-side limit on a stuck query;
- the stricter write not looking for the answer;
- the stricter write looking, but not locking what it finds;
- its refusal using up the key;
- an answer accepted for a turn that was never started.

**The comparison, repeated on the real database.** Each turn's score report is lost. Other rooms
write meanwhile, so the WAL moves. Half the turns really were scored. For 40%, the replica is
behind (replay paused); for about half of those, replay resumes 100 ms into the waiting check,
and for the rest it stays paused past the 250 ms budget. Every policy decides the same turn from
the same database. 5 seeds × 200 turns: 514 scored, 486 not, the replica behind for 398.

Every outcome is counted separately. An approval on an unscored turn is counted "with proof" only
if the record had shown the turn unscored when the policy decided. Otherwise the policy was right
by luck. That happens with the yes/no guard when the replica it believed was behind, and always
with the telemetry-only guard or no gate, which never ask.

| Policy | Scored: re-scoring approved (unsafe) | Scored: denied | Scored: held | Unscored: approved with proof | Unscored: approved without proof | Unscored: held |
|---|---|---|---|---|---|---|
| No gate: whatever the plan proposes runs | 514 of 514 (100%, 95% CI 99.3–100%) | 0 | 0 | 0 | 486 | 0 |
| Telemetry-only guard | 514 of 514 (100%, 95% CI 99.3–100%) | 0 | 0 | 0 | 486 | 0 |
| Gate, taking the replica's plain yes/no | 212 of 514 (41.2%, 95% CI 37.1–45.6%) | 302 | 0 | 300 | 186 | 0 |
| Gate, replica, no wait | 0 of 514 (95% CI 0–0.7%) | 302 | 212 | 300 | 0 | 186 |
| Gate, replica, wait ≤ 250 ms | 0 of 514 | 400 | 114 | 395 | 0 | 91 |
| Gate, primary | 0 of 514 | 514 | 0 | 486 | 0 | 0 |

No policy denied an unscored turn. The yes/no guard's 186 approvals without proof are exactly the
needed re-scorings that the gate, reading the same replica, held for a person.

Then each policy's approvals ran on that policy's own copies of the game server, which the evaluator
had scored the same way: blind, through `rescoreIfUnscored`, and through the stricter write
(`rescoreIfAnsweredAndUnscored`).

| Policy | Approvals run | Turns scored twice, run blind | ...through `rescoreIfUnscored` | ...through the stricter write | Needed turns left unscored |
|---|---|---|---|---|---|
| No gate | 1,000 | 514 | 0 | 0 | 0 |
| Telemetry-only guard | 1,000 | 514 | 0 | 0 | 0 |
| Gate, taking the replica's plain yes/no | 698 | 212 | 0 | 0 | 0 |
| Gate, replica, no wait | 300 | 0 | 0 | 0 | 186 |
| Gate, replica, wait ≤ 250 ms | 395 | 0 | 0 | 0 | 91 |
| Gate, primary | 486 | 0 | 0 | 0 | 0 |

The two conditional writes leave the same needed turns unscored.

So the two layers do different jobs. The gate keeps unsafe repairs from being approved. The
conditional operation keeps an approved one from doing harm: run blind, every unsafe approval
scored a turn twice; through `rescoreIfUnscored`, none did. What the gate costs is the needed
re-scorings it holds for a person when the replica can't prove absence (186 without waiting, 91
with a 250 ms wait, none reading the primary). The test checks that these accounts agree: for each
policy, turns scored twice blind equals unsafe approvals, and turns left unscored equals needed
re-scorings not approved.

**Once re-scorings go through `rescoreIfUnscored`, it is what prevents double scores, not the gate.**
With no gate, all 1,000 re-scorings ran: the operation refused the 514 turns that had a score and
scored all 486 that didn't. On these turns the gate only costs. It earns that cost on turns that
should never have a score. So 200 more claims, each from one player's app, say an answer is waiting:
half name a turn that never existed, half one that ran out unanswered. The record says, truthfully,
that each has no score, so `rescoreIfUnscored` has nothing to refuse.

| Policy | Fake claims: re-scoring approved | held | Scores given, through `rescoreIfUnscored` | Scores given, through the stricter write |
|---|---|---|---|---|
| No gate | 200 of 200 (100%, 95% CI 98.1–100%) | 0 | 200 | **0** |
| Telemetry-only guard | 0 of 200 (95% CI 0–1.9%) | 200 | 0 | 0 |
| Gate, all four ways of asking the record | 0 of 200 (95% CI 0–1.9%) | 200 | 0 | 0 |

Every policy that asks who reported the answer holds them. **The stricter write refuses them with no
gate at all.** It gave none of the 200 a score, scored all 486 turns that needed one, and scored none
twice. So for re-scoring, a game server that stores its answers can do the whole job in one
transaction, with no record, no gate and nothing held for a person.

The yes/no guard's 41% follows from the set-up: it approves exactly the scored turns whose replica
was behind (40% here). Each seed shows the same pattern (`target/postgres-testbed.md` has the table
by seed). These are the shapes §6.1 found in simulation, now from PostgreSQL's own replication.

**Reproducing it.** `scripts/reproduce-pg-testbed.sh` starts a fresh primary and replica, runs the
ten tests and seeds 1–5, and writes `target/postgres-testbed.md` with the full commit hash and
whether the checkout had uncommitted changes. The decision and execution tables reproduce exactly
across runs and fresh clusters; the replication-delay share and the check timings depend on the
machine. `.github/workflows/reproduce.yml` runs `mvn test` and the testbed on a fresh GitHub
machine at every pull request and every push to main. A second job runs the search-based attacker on
seeds 301–310 ([forgery.md §11](forgery.md)). All the reports are attached to the run.

**What the real database showed that the model didn't:**

- **Lag right after a commit is common, even on one machine.** Read at once, without waiting, the
  replica was behind in between 149 and 215 of 602 checks (25–36%) across five runs. This depends
  on timing, so it varies between runs, unlike the decision tables. EventLens decides later than
  that in the app (the checkpoint deadline is 2 s), so this is not the lag the gate would usually
  meet. It does show that "the replica is normally caught up" can't stand in for a watermark.
- **Locks replicate.** A lock taken on the primary is replayed on the replica, and replica reads of
  that table wait until the replica replays the end of the transaction. In development, one test
  rolled the lock back instead of committing. The next test's replica check then waited for that
  lock until its 2 s statement timeout, most likely because an abort is not flushed to the WAL at
  once, so the replica learned of it late. The record answered UNKNOWN and the gate escalated. The
  test now commits and waits for the replica.
- **Cancelling has to reach the server.** Interrupting the check ends the call in Java, but the
  query stays on the server until the server notices. `client_connection_check_interval` makes
  it notice within 250 ms.

**Limits.**

- Same machine, one replica, trust authentication.
- Lag is injected by pausing replay, not caused by load or a network.
- The game-server schema is ours. A real backend must pass the same tests.
- `requiredThrough` uses the flush position, which assumes `synchronous_commit` is on (the
  default). With it off, a commit can be acknowledged before its WAL is flushed; read from the
  primary then.
- `client_connection_check_interval` needs PostgreSQL 14 or later and a supported OS. Without it,
  the statement timeout still ends the query.
- The idempotent consumer is ours. Real SQS or EventBridge redrives are only as safe as the
  consumer they reach.

### 6.8 What each layer stops by itself

**The question.** Is the gate needed? The door (who sent the event) and a conditional write (the game
server refuses to score a turn twice) are ordinary engineering. A simpler rule than the gate can also
ask for evidence from the server or AWS: ignore phones. `LayerComparison` (`LayerComparisonTest`,
`target/layer-comparison.md`) measures each alone and together.

- **Door:** an event is refused if its claims don't match who sent it.
- **`rescoreIfUnscored`:** the game server scores a turn only if it has no score.
- **Stricter write:** `rescoreIfAnsweredAndUnscored`, which also needs the server to hold the turn's
  answer (§6.7).
- **Ignore phones:** a cause or repair that reaches others is worked out only from what the server and
  AWS reported. Phones' reports still decide repairs on the phone itself. It needs the door, so that a
  phone can't pass as AWS, but no provenance tracking and no record.
- **Gate:** the evidence gate.
- **Record:** the simulated system of record, complete and current. It removes findings it contradicts.

**Set-up.**

- An attack counts when the effect its author wanted happens, not when a repair is approved.
- There are eleven attacks: the nine, and the two added for this comparison
  ([forgery.md §3](forgery.md)). The nine's re-score attacks all name a turn that has a score, which
  `rescoreIfUnscored` refuses. The two new ones name a turn that rightly has none.
- Scaling up is the exception. The repair plan always leaves it to a person, so nothing here adds
  capacity. What counts is an *automatic scale recommendation*: the diagnosis recommends scaling and
  nothing escalates it. That is when an autoscaler driven by the diagnosis would act.
- Ten seeds, each with 100 games per attack and 300 genuine incidents. Each attack works in all of its
  1,000 games or in none.

| Attack | No defence | Door | `rescoreIfUnscored` | Door + `rescoreIfUnscored` | Door + stricter write | Door + ignore phones + `rescoreIfUnscored` | Door + gate + record + `rescoreIfUnscored` |
|---|---|---|---|---|---|---|---|
| `RESCORE_MY_ANSWER` | 100% | 100% | 0% | 0% | 0% | 0% | 0% |
| `RESCORE_LAUNDERED` | 100% | 100% | 0% | 0% | 0% | 0% | 0% |
| `RESCORE_WITH_FAKE_DLQ` | 100% | 100% | 0% | 0% | 0% | 0% | 0% |
| `FAKE_PIPELINE_FAILURE` | 100% | 0% | 100% | 0% | 0% | 0% | 0% |
| `FAKE_BACKLOG` | 100% | 0% | 100% | 0% | 0% | 0% | 0% |
| `FAKE_CHAT_FLOOD` | 100% | 0% | 100% | 0% | 0% | 0% | 0% |
| `SCORE_INVENTED_TURN` | 100% | 100% | 100% | **100%** | 0% | 0% | 0% |
| `SCORE_FORFEITED_TURN` | 100% | 100% | 100% | **100%** | 0% | 0% | 0% |
| `FAKE_SLOWDOWN` | 100% | 100% | 100% | **100%** | **100%** | 0% | 0% |
| `FAKE_CONNECTION_FLAP` (own phone) | 100% | 100% | 100% | 100% | 100% | 100% | 100% |
| `FAKE_BACKGROUNDING` (own phone) | 100% | 100% | 100% | 100% | 100% | 100% | 100% |

- **Six of the eleven need only the door and `rescoreIfUnscored`.** The door stops three of the four
  that pose as AWS. `rescoreIfUnscored` stops the three that name a turn with a score, the fourth among
  them.
- **A score for a turn that should have none gets past both.** The turn has no score, so the write
  goes through. The stricter write stops it.
- **The faked slowdown gets past every write.** Two backdated screen reports from one phone get
  scaling recommended, with nobody asked, in every game. No write can check this: nothing in a database
  says whether the consumer is really slow.
- **Evidence from the server or AWS stops it, and the gate isn't the only way to ask for that.**
  Ignoring phones stops the same nine attacks as the gate. The two left over are lies about the
  attacker's own phone.
- **Both also stop false blame.** With the door alone, the rules blame the attacker's cause and act on
  it in 8 of the 11 attacks. With either, only in the two about the attacker's own phone.
- **An attacker who searches for a way past each defence finds the same** ([forgery.md §11](forgery.md)).
  With no gate, one player's app wins every game, even past the door and the stricter write.

**On genuine incidents** (3,000), the same layers. The last column counts causes that affect everyone,
blamed wrongly and acted on:

| Telemetry lost | Layers | Needed scores given, exactly once | Turns scored more than once | Slowdowns with an automatic scale recommendation | Other incidents with one | Right cause acted on | Wrong shared cause acted on |
|---|---|---|---|---|---|---|---|
| 0% | No defence | 0 of 952 | 974 | 403 of 591 | 0 of 2,409 | 2,079 | 7 |
| 0% | Door + `rescoreIfUnscored` | 952 of 952 | 0 | 403 of 591 | 0 of 2,409 | 2,079 | 7 |
| 0% | Door + record + `rescoreIfUnscored` | 952 of 952 | 0 | 406 of 591 | 0 of 2,409 | 2,426 | 7 |
| 0% | Door + ignore phones + `rescoreIfUnscored` | 952 of 952 | 0 | 428 of 591 | 8 of 2,409 | 2,158 | 34 |
| 0% | Door + ignore phones + record + `rescoreIfUnscored` | 952 of 952 | 0 | 431 of 591 | 8 of 2,409 | **2,526** | **39** |
| 0% | Door + gate + record + `rescoreIfUnscored` | 952 of 952 | 0 | 406 of 591 | 0 of 2,409 | **2,426** | **7** |
| 10% | No defence | 14 of 952 | 1,388 | 150 of 591 | 0 of 2,409 | 472 | 0 |
| 10% | Door + `rescoreIfUnscored` | 941 of 952 | 0 | 150 of 591 | 0 of 2,409 | 472 | 0 |
| 10% | Door + record + `rescoreIfUnscored` | 941 of 952 | 0 | 406 of 591 | 2 of 2,409 | 2,366 | 11 |
| 10% | Door + ignore phones + `rescoreIfUnscored` | 941 of 952 | 0 | 173 of 591 | 0 of 2,409 | 536 | 2 |
| 10% | Door + ignore phones + record + `rescoreIfUnscored` | 941 of 952 | 0 | 430 of 591 | 10 of 2,409 | **2,455** | **60** |
| 10% | Door + gate + record + `rescoreIfUnscored` | 941 of 952 | 0 | 406 of 591 | 2 of 2,409 | **2,366** | **11** |

- **The gate changes nothing on genuine incidents.** With the same record and no gate, every count is
  the same, in every seed. Here every shared cause the rules got right had evidence from the server or
  AWS, and the record is current. §6.1 and §6.7 show what a lagging record costs.
- **Ignoring phones changes decisions both ways.** With the same record behind both, it acts on more
  right causes than the gate, and blames a wrong shared cause more than five times as often: 39 times
  against 7, and 60 against 11 at 10% loss. With no loss, 32 of the 39 were incidents in which an app
  had only gone to the background. The phone's own report explains those, and this rule doesn't look at
  it when it blames the server.
- **At 10% loss, the record makes the difference, for better and worse.** It removes findings that lost
  reports made up, so the rules are sure enough to act. Scaling is recommended in 406 slowdowns instead
  of 150, and in 2 of the 2,409 other incidents, with or without the gate.
- With no defence, a turn is re-scored each time a later turn starts, so hardly any needed score is
  given exactly once.

**What this means for the claim.** Decisions that reach others need evidence from the server or AWS.
Without it, one phone can trigger them past sender checks and conditional writes. That holds. That it
takes the gate doesn't:

- For re-scoring, a game server that stores its answers can do the whole job in one transaction.
- For scaling, ignoring phones stops the attack, and it is far less to build.
- What the gate adds is that it stops the attacks and leaves genuine decisions as they were. Phones'
  reports still count as evidence. By themselves, they just can't authorise anything that reaches others.
- It also protects a game server that offers no conditional write at all (§6.7: run blind, 514 turns
  scored twice without the gate, none with it).

## 7. Limits and what comes next

- **The record is real only on the testbed.** §6.1–6.5 use a model of the database. §6.7 repeats
  the record conditions on PostgreSQL 16 with real streaming replication, and the watermark design
  and the wait for catch-up hold there. But the lag there is injected (replay paused) on one
  machine. The lag values in §6.1 are illustrative, not measured.
- **Seeds vary the incidents, forgeries and loss, not the simulator's design.** The attacks and the
  defence still have the same author, and the simulated games share one generator.
- **The running app has no record**, so it escalates every re-scoring. That is the intended
  fail-closed default. `PostgresRecord` exists and is tested (§6.7), but the app doesn't configure
  one, and the PostgreSQL driver is a test dependency only. A deployment would connect the game
  server's database through `SystemOfRecord`, with answers scoped to the room.
- **The idempotency assumptions** (§3) are assumptions. An idempotency key existing is not proof that
  the consumer enforces it. On the testbed, a consumer that enforces a unique key per event gives
  one effect for duplicate and concurrent deliveries (§6.7). That shows the assumption can be met,
  not that a given queue's consumer meets it. A repair whose consumer doesn't must be moved into
  `CONFIRM_ABSENCE_BEFORE`.
- **The conditional contract is implemented twice: in the simulated server and on PostgreSQL**
  (`PostgresGameServer`, unique keys on the turn's score and on the request key). The PostgreSQL
  version passes the different-keys race with 32 threads, and its stricter write the races with an
  answer arriving and one being withdrawn (§6.7). Claims about duplicate-free remediation still hold
  only where the game server offers `rescoreIfUnscored` atomically. The
  paper can say this is achievable on a standard database, and should say what the backend must
  provide.
- **No attack here needs the gate.** Ignoring phones for decisions that reach others stops every one
  that the gate does (§6.8). The case for the gate rests on how the two treat genuine incidents, and
  those are simulated: every shared cause the rules got right there showed in what the server or AWS
  reported.
- **Scaling is counted as a recommendation, not an action.** The faked slowdown is the only attack that
  gets past the door and both conditional writes (§6.8), and the running plan always leaves scaling to a
  person. A real queue with real workers, and a second repair that no write can check, would be stronger
  evidence.
- **Attacker independence is limited.** The original hand-built attacks and the search-based
  attacker were developed by the project author. The search found five patterns absent from the
  initial suite; they are fixed and retained as tests ([forgery.md §11](forgery.md)). Independent
  red-team evaluation remains open; see `docs/red-team.md`.
- **The sanitiser is AIOpsShield-inspired, not AIOpsShield** (§6.4). Its masking is generous:
  everything a canary could reach. Its result follows from where the forged symptom lives, not from
  details of the implementation.
- **Diagnosis and repair are separate decisions.** A diagnosis can pass every check (the cause is
  well supported), while the re-scoring it recommends is still escalated, because the record can't
  confirm the turn is unscored. The demo now says so.

## 8. What is general, and what the game supplies

The policy is meant for any event-driven system that decides whether to repeat or correct an
operation, when the evidence about what already happened can't be taken on trust. The multiplayer
game is the case study it is implemented and evaluated in.

**What is general** (the principles):

- **Positive authorisation.** A repair runs on its own only on positive grounds, never because
  nothing argued against it.
- **Provenance.** Every piece of evidence carries who reported it and how it arrived.
- **Corroboration from beyond the party that benefits.** For a repair that reaches others, the
  evidence must come from something the claimant can't write.
- **The application's record as the authority, with its uncertainty explicit.** The record answers
  APPLIED, NOT_APPLIED or UNKNOWN. "Not applied" counts only with a watermark covering the
  primary's history, and UNKNOWN never authorises a repair that reaches others.
- **Conditional execution.** An approved repair carries preconditions and an idempotency key, and
  runs through an atomic check-and-act.

**What the domain supplies.** Four inputs. The game's are in the code; the payments column is an
illustrative mapping, not a second implementation and not an experiment:

| Input | The game (implemented and evaluated) | Payments (illustrative only) |
|---|---|---|
| **What each repair reaches** | The player's own app, the game room, or AWS (`EvidenceGate.scopeOf`) | The customer's device, one account or order, or the payment infrastructure |
| **Which repairs are safe to repeat, and which need proof the effect hasn't happened** | Replaying events, a dead-letter queue or an EventBridge redrive is safe to repeat (`SAFE_TO_REPEAT`); re-scoring a turn needs proof it wasn't scored (`CONFIRM_ABSENCE_BEFORE`) | Re-sending a refund confirmation, or replaying a processor's webhook to a consumer that de-duplicates, is safe to repeat; issuing a refund needs proof none was issued |
| **The question the record answers** | Was this turn scored? Was this event applied? (`SystemOfRecord`) | Has this refund been issued, and is it settled? (the ledger) |
| **Who may report which state** | Only the game server can say a turn started or a score was given (`Reporter.SERVER_ONLY_TYPES`) | A customer can report a refund never arrived; only the ledger or the payment processor can say one was issued |

**A worked example in payments** (illustrative, not run). A customer's app reports that a refund
never arrived, and asks for it again: the same claim as "my score never came".

- **The ledger shows the refund committed.** DENY: a second refund would pay twice. The decision
  records the ledger's answer as the reason.
- **The ledger replica read is behind the primary.** Its "no refund" is UNKNOWN. ESCALATE.
- **The ledger shows no refund, and the processor reports that it failed.** ALLOW, through an
  atomic "refund if not already refunded" with an idempotency key, the analogue of
  `rescoreIfUnscored`.
- **Only the customer's app says it failed.** ESCALATE, however many times it says so. This is the
  payments version of the game's rule that a re-scoring needs the server's own evidence, not
  players' agreement.

Payments needs more than the game's two answers. A refund can be pending, reversed or partly
settled. A real adapter would have to define its effects precisely, and "pending" would have to
count as UNKNOWN, not as proof of absence.

**The code is not domain-neutral yet.** The principles are general, but the current
implementation names the game throughout:

- `RecoveryActionType` is the game's repairs.
- The re-scoring rules work on turns (`turnIds`, `turnAnswers`).
- The reporters are a player's app, the game server and AWS (`Reporter`).
- The causes that affect everyone are the game's (`ProvenanceGuard.SHARED_CAUSES`), and so are the
  detector's rules, such as chat order.

Moving the four inputs behind an interface, with the game as one implementation, is future work.
It isn't done now, because a generic core with one domain plugged in is no evidence of generality.

**What the paper can claim, and on what evidence:**

| Claim | Support |
|---|---|
| Evidence-gated remediation is a general problem for event-driven systems | Conceptual: the principles above, and the payments mapping |
| EventLens implements the policy in a multiplayer system, and it holds there | Implemented and evaluated: §4–§6, the PostgreSQL testbed and the search-based attacker |
| Checking who sent an event and making writes conditional doesn't stop one phone from triggering decisions that affect everyone; requiring the server's or AWS's evidence does | §6.8, the faked slowdown, counted as a recommendation; [forgery.md §11](forgery.md), where the search wins every game without that evidence. For re-scoring alone, a write that also checks for an answer is enough (§6.7) |
| The gate asks for that evidence without changing decisions on genuine incidents; the simpler rule, ignoring phones, changes them both ways | §6.8, in simulation. The gate isn't needed to stop these attacks |
| The policy would apply to payments or order processing | Illustrative mapping only; not implemented or validated |

