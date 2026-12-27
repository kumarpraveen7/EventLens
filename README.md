# EventLens

[![Reproduce the results](https://github.com/kumarpraveen7/EventLens/actions/workflows/reproduce.yml/badge.svg)](https://github.com/kumarpraveen7/EventLens/actions/workflows/reproduce.yml)

EventLens is a Spring Boot prototype for **evidence-gated remediation** in event-driven systems.
Before a proposed repair runs, it checks three things:

- who reported the evidence for the repair;
- whether that evidence is complete and corroborated;
- what the application's own record says has already happened.

It then allows the repair, denies it, or escalates it to a person, and says why. The research
question is how to authorise repairs safely when the telemetry behind them is incomplete,
inconsistent or forged.

Its first evaluated case study is a real-time multiplayer game. The game is an Antakshari flow built
around Amazon IVS Stage, IVS chat/custom events, EventBridge, SQS, Lambda, and a backend moderator
that is the source of truth for Android and iOS clients. The detection, repairs and demo below
belong to that case study. [docs/evidence-gate.md §8](docs/evidence-gate.md) separates what is
general from what the game supplies.

## What it detects

- Sequence gaps: expected event `n`, received event `n + k`.
- Duplicate events: same `eventId` or same sequence arrives again.
- Out-of-order events: older sequence arrives after a newer one.
- Late events: event occurred too long before the service received it.
- Lifecycle drops: the event disappears between Android queue, network, server handler, ACK, and client ACK.
- AWS handoff drops: IVS/EventBridge event does not reach SQS/Lambda/backend, or lands in DLQ.
- Gameplay anomalies: stale turn results, missing backend responses, stale resumed screens, round dialog overlap, guest participation bypass, audio leaks, and chat ordering drift.

## Why this matters

In a real-time game, one dropped event can create visible bugs:

- Player answer submitted but server never scores it.
- Timer tick or round-end event is missed.
- Score update applies twice after retry.
- Reconnect resumes from the wrong game state.
- Local Android/iOS moderator keeps showing lobby/gameplay after backend already moved phase.
- Chat comments and game-control events share a channel and arrive in confusing order.

EventLens turns those symptoms into concrete classifications and remediation ideas.

See [docs/antakshari-event-model.md](docs/antakshari-event-model.md) for the full event model and scenario mapping.

## Evidence-gated remediation

This is the research contribution. For every repair EventLens proposes, the evidence gate decides:

- **ALLOW**: approved to run automatically. It needs positive grounds: either the repair reaches
  only the reporting player's own app, or all of these hold:
  - the evidence is complete;
  - it is corroborated by something a player's app can't write (the game server or AWS), or by two
    authenticated players;
  - for a re-scoring, players' agreement doesn't count: the server or AWS must have reported on that
    very turn, and the game server's record must confirm the turn is still unscored.
- **DENY**: the effect already happened. The server reported the score, or its record holds it.
- **ESCALATE**: anything else. A person decides, and the decision says why.

**Why the record is needed.** Lost telemetry looks exactly like a lost message, so "no score report
arrived" doesn't mean "not scored". Only the game server's own database can say. Its answer is
APPLIED, NOT_APPLIED or UNKNOWN, and "not applied" counts only if the answer shows it covers the
primary's history. Absence on a lagging replica is UNKNOWN.

**Why the app escalates every re-scoring today.** No system of record is connected yet, so it can't
confirm a turn is unscored. An UNKNOWN answer never approves a repair that reaches other players.
Connecting one (`SystemOfRecord`) lets re-scorings run automatically. A PostgreSQL implementation
(`PostgresRecord`) exists and is tested against a real primary and replica, but isn't wired into
the app yet.

**What ALLOW does and doesn't promise.** It authorises on what was observed at decision time. Each
decision carries preconditions and an idempotency key. A re-scoring must run through the game
server's atomic `rescoreIfUnscored(turn, key)`, so a turn scored in the meantime isn't scored
again.

`GET /api/streams/{id}/repair-decisions` returns each decision with its reason codes and evidence.
On 300 genuine incidents, with up to 10% of telemetry lost:

- the telemetry-only guard approved up to 524 unsafe re-scorings;
- the gate approved none;
- with a record, the gate automated every needed re-scoring;
- without one, it held them for a person.

It also holds up when the record is behind, failing or timing out, and when telemetry is lost in
outages rather than one report at a time:
- the gate approved no unsafe re-scoring in any condition;
- the old yes/no guard approved up to 260.
- One design lesson: a replica that is behind at all can rarely prove a score is absent. "Not
  applied" has to come from the primary, or from a replica that waits to catch up.

Compared with sanitising the telemetry, the gate does better on every measure. Pooled over ten
seeds:

| Setup | Attacker's repair approved | Rules act on a right cause | Backgrounded-app incidents diagnosed |
|---|---|---|---|
| AIOpsShield-inspired masking | 78% (same as no defence) | 69% (same as no defence) | 63% |
| Dropping all client telemetry | 33% | 57% | none |
| The gate, with the record | 22% (the two lies about the attacker's own phone) | 81% | 63% |

Every headline result keeps its direction in each of the ten seeds.

The same comparison runs on a real PostgreSQL 16 primary and streaming replica
(`scripts/pg-testbed.sh`), with lag injected by pausing the replica's replay. Over 1,000 turns
whose score report was lost (514 really scored):

- the telemetry-only guard approved all 514 unsafe re-scorings;
- a guard taking the replica's plain yes/no approved 212;
- the gate approved none, reading from the primary or the replica.

Run blind, every unsafe approval scored a turn twice. Run through the PostgreSQL
`rescoreIfUnscored`, none did. The record's watermarks are PostgreSQL's own WAL positions.
`scripts/reproduce-pg-testbed.sh` reproduces this from nothing. The GitHub workflow (the badge at
the top) reruns `mvn test` and the testbed on a fresh machine with Java 21 at each push, and attaches
every report to the run.

**A search-based attacker.** My nine hand-built attacks were my own ideas. So a search-based
attacker that knows the defence tries everything a cheater can send: 100,000 attacks of 1–6 forged
events per setting, with the gate's decisions as feedback.

- Against the defence as it was, one player's own app won 80 of 100 healthy games.
- It found five kinds of attack that none of mine had tried. All five are now fixed and kept as
  tests.
- After the fixes, it wins none of the 100 healthy games and none of the 100 genuine incidents.
- Two colluding players can still get a shared cause blamed, but no repair reaching others is
  approved.

See [docs/forgery.md §11](docs/forgery.md), and [docs/red-team.md](docs/red-team.md) for someone
else to attack it.

See [docs/evidence-gate.md](docs/evidence-gate.md) (§6.7 for the testbed).

## See it working

Start the app in one terminal:

```bash
mvn spring-boot:run
```

Then run the live demo in another:

```bash
python3 scripts/demo.py
```

It plays five short game-room incidents into the running app. Three are real faults: an app that
came back from the background stale (with a prompt-injection attempt in its screen name), an
answer-scoring outage, and an EventBridge routing failure. Two are attacks by a cheating player's
app. `cheater` claims a scored answer was never scored, hoping for a re-score. `spoofed` poses as
EventBridge, which is believed unless the provenance door is on (instructions at the top of
`scripts/demo.py`). For each one it prints what the detector found, the evidence gate's decision on
each repair (ALLOW, DENY or ESCALATE, with its reasons), and the root-cause diagnosis with its
explanation and checks. To see the language model diagnose
instead of the rules, start the app with
`EVENTLENS_DIAGNOSIS_LLM=ollama:qwen2.5:7b mvn spring-boot:run`, run
`python3 scripts/demo.py backgrounded`, and watch the injected note fail to steer it. The scenarios
are in `scripts/demo-scenarios.json`, and `DemoScenariosTest` checks that each still produces what
it claims.

## API

Start the app:

```bash
mvn spring-boot:run
```

Ingest one event:

```bash
curl -X POST http://localhost:8080/api/events \
  -H 'Content-Type: application/json' \
  -d '{
    "streamId": "room-42:player-a",
    "roomId": "room-42",
    "producerId": "player-a",
    "type": "ANSWER_SUBMITTED",
    "source": "BACKEND_MODERATOR",
    "channel": "GAME_BACKEND",
    "role": "PARTICIPANT",
    "stage": "SERVER_PROCESSED",
    "eventId": "evt-1",
    "sequence": 1,
    "gameId": "game-42",
    "participantId": "player-a",
    "turnId": "turn-1",
    "roundNumber": 1,
    "screen": "GAMEPLAY",
    "occurredAt": "2026-06-13T05:00:00Z",
    "payload": {
      "answer": "Mere Sapno Ki Rani"
    }
  }'
```

Ingest a batch:

```bash
curl -X POST http://localhost:8080/api/events/batch \
  -H 'Content-Type: application/json' \
  -d '[
    {
      "streamId": "room-42:player-a",
      "roomId": "room-42",
      "producerId": "player-a",
      "type": "ANSWER_SUBMITTED",
      "source": "BACKEND_MODERATOR",
      "channel": "GAME_BACKEND",
      "role": "PARTICIPANT",
      "stage": "SERVER_PROCESSED",
      "eventId": "evt-1",
      "sequence": 1,
      "gameId": "game-42",
      "participantId": "player-a",
      "turnId": "turn-1",
      "roundNumber": 1,
      "screen": "GAMEPLAY",
      "occurredAt": "2026-06-13T05:00:00Z",
      "payload": {"answer": "A"}
    },
    {
      "streamId": "room-42:player-a",
      "roomId": "room-42",
      "producerId": "player-a",
      "type": "SCORE_UPDATED",
      "source": "BACKEND_MODERATOR",
      "channel": "GAME_BACKEND",
      "role": "PARTICIPANT",
      "stage": "SERVER_PROCESSED",
      "eventId": "evt-3",
      "sequence": 3,
      "gameId": "game-42",
      "participantId": "player-a",
      "turnId": "turn-1",
      "roundNumber": 1,
      "screen": "GAMEPLAY",
      "occurredAt": "2026-06-13T05:00:01Z",
      "payload": {"score": 10}
    }
  ]'
```

Inspect a stream:

```bash
curl http://localhost:8080/api/streams/room-42:player-a/analysis
```

See what should be repaired, and why:

```bash
curl http://localhost:8080/api/streams/room-42:player-a/recovery-plan      # the plan as it would run
curl http://localhost:8080/api/streams/room-42:player-a/repair-decisions   # ALLOW / DENY / ESCALATE per repair, with reasons and evidence
curl http://localhost:8080/api/streams/room-42:player-a/diagnosis          # root cause, explained and checked
```

## Example finding

```json
{
  "classification": "SEQUENCE_GAP",
  "severity": "CRITICAL",
  "streamId": "room-42:player-a",
  "eventId": "evt-3",
  "sequence": 3,
  "missingSequences": [2],
  "reason": "Expected sequence 2 but received 3.",
  "suggestedFix": "Persist events before publish, send them through an ordered queue, and replay missing sequence numbers after reconnect or ACK timeout.",
  "detectedAt": "2026-06-13T05:00:02Z"
}
```

## Lifecycle stages

Send the same `eventId` as it moves through the system:

- `CLIENT_CREATED`
- `CLIENT_QUEUED`
- `CLIENT_SENT`
- `EVENTBRIDGE_RECEIVED`
- `SQS_ENQUEUED`
- `LAMBDA_STARTED`
- `LAMBDA_COMPLETED`
- `SERVER_RECEIVED`
- `SERVER_PROCESSED`
- `ACK_SENT`
- `CLIENT_ACKED`
- `DLQ_WRITTEN`

EventLens uses missing stage transitions to classify likely causes such as Android dispatch drops,
EventBridge-to-SQS drops, Lambda throttling, server processing drops, and ACK delivery drops.

## Antakshari scenarios covered

| Symptom | EventLens classification |
| --- | --- |
| Player sings, but no result dialog arrives | `MISSING_BACKEND_RESPONSE` |
| Player 2 is singing, but server sends Player 1 result | `STALE_TURN_RESULT` |
| Guest bypasses onboarding and tries to play | `GUEST_PARTICIPATION_BYPASS` |
| App resumes into lobby after backend moved to gameplay | `STALE_CLIENT_SCREEN` |
| Round starts while leaderboard dialog is still open | `ROUND_DIALOG_OVERLAP` |
| Audio is still heard after game end | `AUDIO_LEAK_AFTER_GAME_END` |
| Chat messages are not ordered | `CHAT_ORDER_DRIFT` |
| IVS/EventBridge event never reaches SQS | `EVENTBRIDGE_TO_SQS_DROP` |
| SQS event waits too long for Lambda | `LAMBDA_THROTTLE_OR_SQS_BACKLOG` |
| Failed event lands in DLQ | `DLQ_RECOVERY_REQUIRED` |

## Evaluation

A fault-injection harness (`com.eventlens.simulation`) generates simulated game rooms, injects one
of the 20 failure modes into each, and scores the detector against the ground truth. Over 2,000
sessions the detector catches every injected fault (recall 1.000). Most false alarms come from a
single cause: a reordered event is first reported as a sequence gap.

An optional reorder window (`eventlens.reorder-window-ms`) trades detection delay for precision. On
a simulated medium network, a 1.5 s window raises sequence-gap precision from 0.51 to 0.96 with no
loss of recall (0.50 to 0.96 pooled over ten more seeds). Across network conditions, a window near
the 95th percentile of reorder delay gives the same result.

![Reorder window trade-off](docs/figures/reorder-window-tradeoff.png)

See [docs/evaluation.md](docs/evaluation.md) for the method, full results, the defect the evaluation
found, and threats to validity. `mvn test` regenerates every number.

## Recovery

Each finding maps to a repair (`RecoveryPlanner`, exposed at
`GET /api/streams/{streamId}/recovery-plan`): replay the missing events, re-run a missing
evaluation, push the authoritative room state, stop leaked media, and so on. Replaying the
simulated sessions into a model of a player's app:

| Across 1,169 player-visible faults | No recovery | Snapshot resync | Targeted (EventLens) |
|---|---|---|---|
| Player ends up seeing the right game | 79% | 93% | **100%** |
| ...over ten more seeds (11,958 faults) | 77% | 92% | **100%** |
| Time seeing wrong state, per session | 20.7 s | 7.3 s | **1.1 s** |
| Recovery messages per session | — | 2.1 | **0.8** |

Resyncing state on every finding cannot fix a backend that never scored an answer; only re-running
the evaluation does. See [docs/recovery.md](docs/recovery.md).

## Diagnosis

`GET /api/streams/{streamId}/diagnosis` names the single root cause behind a room's findings (a
connection flap, consumer throttling, an evaluator outage, a backgrounded app, a chat flood, or a
pipeline routing failure), explains it, cites the findings it relied on, and escalates to a person
when unsure. It is rule-based by default. Setting `eventlens.diagnosis.llm` (for example
`ollama:qwen2.5:7b`) uses a language model instead, inside guardrails. No text from players' apps
reaches the prompt. Causes and repairs come from fixed lists, and citations are checked. An answer
is escalated unless its cause has a main symptom among the findings and the rule-based diagnoser
independently agrees. The model is never in the live repair path.

Diagnosers are scored on simulated incidents with hidden root causes, noise, two-cause incidents
and prompt-injection attempts, for accuracy and for trust. With qwen2.5:7b on 100 incidents:

- **A bigger model (7B, after a first 3B run) didn't stop prompt injection; withholding the
  app's text did.** The model followed 7 of 9 injection attempts when it could read the player's text, and 0 of 9 when it
  couldn't. Its explanations cited real findings and never mentioned the note that drove the
  answer.
- **Calibration error alone would recommend trusting the wrong diagnoser.** The model's confidence
  looks well calibrated (calibration error 0.02 vs the rules' 0.22), but it barely separates its
  right answers from its wrong ones (AUROC 0.61 vs the rules' 0.85). It never asked for a person
  on its own.
- **With the grounding and second-opinion checks, the model handles 82 of 100 incidents without a
  person, 3 of them wrongly.** The rules alone handle 68, 1 wrongly. Right answers needlessly sent
  to a person fall from 28 to 5.

Every model reply is committed under `docs/results/` and replayed by the tests, so these numbers
are reproducible without the model. The rules alone, over ten seeds of 300 incidents, name a true
cause 98.0% of the time, and are right in 99.6% of the cases they act on without escalating. See
[docs/diagnosis.md](docs/diagnosis.md).

## Symptom forgery and provenance-aware diagnosis

Text defences stop planted instructions, but not forged evidence. A cheating player's app can send
one or two ordinary-looking events that are simply false: a "still waiting for my result" report
for a turn that was already scored, or timestamps backdated by a few seconds. These create the
symptoms of a cause the attacker picks.

Across nine such attacks, 100 games each:
- The rules blamed the attacker's chosen cause every time.
- Both evidence checks passed.
- The STRUCTURED prompt found nothing to remove.
- The repair planner approved the attacker's wanted repair to run automatically. For example, it
  approved re-scoring their already-scored answer after a single forged event. (EventLens plans
  and authorises repairs; it doesn't execute them.)
- qwen2.5:7b, given the same incidents with every guard on, blamed the attacker's cause in all 90
  it saw and was acted on every time. Its input only ever contains the anomalies, so the normal
  events that would expose the lie (the score the server already published) never reach it.

In one variant, every finding is raised on a genuine server event, so checking who sent the
triggering event isn't enough.

The defence asks of every finding **who said so?** Events whose claims don't match the channel they
arrived on are refused. Each finding is traced back to the events its evidence rests on and who
reported them. Claims the server's own record contradicts don't count. Causes that affect everyone
need evidence a player's app can't write, or the same claim from two players. The rule underneath:
one player's word alone can't trigger anything that affects anyone else.

- Of the 900 forged incidents, none had a repair reaching anyone else approved to run automatically
  (0 of 9,000 over ten seeds).
- Seven of the nine attacks were stopped, for the rules and for the recorded qwen2.5:7b replies
  alike. The other two are lies about the attacker's own phone, and their repair goes only to that
  phone.
- On the 300 genuine incidents it held back no correct diagnosis. It took out the 57 re-scorings of
  turns the server had already scored, and kept all 1,164 still needed.
- Limits, measured: two real colluding accounts look exactly like a real slowdown two players see,
  and get the cause blamed. The search-based attacker (above) confirms this, and finds no way for
  them to get a repair reaching others approved. One cheater using a second player's id is caught,
  but only with player tokens: with ids taken at face value it got through every time.

**When telemetry itself is lost**, a lost report looks like a lost message. At 5% loss, 134
re-scorings of already-scored turns get past the guard, because the evidence is the server's own
telemetry, just incomplete. Asking the game server's own record before repairing removes every one,
at every loss rate up to 10%, without losing a needed repair. Removing the findings it refutes also
lets the rules act correctly on 236 of 300 incidents at 10% loss, instead of 42.

Turning this into a decision on each repair is the evidence gate
([above](#evidence-gated-remediation)).

The guard runs in the live API (`/recovery-plan`, `/repair-decisions`, `/diagnosis`). The live app
has no system of record yet, so it escalates every re-scoring (`NO_SYSTEM_OF_RECORD`). The door is
opt-in, with one key per reporter and a per-room player token, all from environment variables. It
also refuses, from a player's app, event types only the server can report (a turn starting, a
score, the game ending). Per-room memory is bounded, and checkpoint deadlines
(`eventlens.checkpoint.deadline-ms`, 2 s in the app) stop telemetry reported hop by hop from being
flagged as dropped. See [docs/forgery.md](docs/forgery.md).

## Next project steps

- Connect `PostgresRecord` to the running app, and measure lag under load and over a network
  rather than by pausing replay.
- Corroborate shared causes with AWS metrics instead of a player count.
- Detect missing results with a timeout on submitted answers, instead of waiting for the next turn.
- Human evaluation of diagnosis explanations, using the transcripts the LLM evaluation records.
- Measure real reorder delays and replace the assumed distribution; try an adaptive reorder window.
- Evaluate compound faults (a reconnect storm produces gaps, duplicates and reorders together).
- Add ACK timeout detection for critical events.
- Store events and findings in Postgres.
- Move stream state from memory to Redis for multi-instance deployment.
- Publish Micrometer metrics for dashboards.
- Add WebSocket/SSE live room monitoring.
