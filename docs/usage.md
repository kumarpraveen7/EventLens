# Usage

This guide covers the multiplayer-game case study, the demo and the HTTP API. The event schema,
sources and game-specific invariants are in [antakshari-event-model.md](antakshari-event-model.md).

## Requirements

- Java 21 and Maven
- Python 3 for the demo
- PostgreSQL 16's server tools (`initdb`, `pg_ctl`, `pg_basebackup`) on the `PATH` for the separate
  primary/replica testbed; `scripts/reproduce-pg-testbed.sh` has the install commands

## Run the application and demo

Start the application in one terminal:

```bash
mvn spring-boot:run
```

Run the demo in another:

```bash
python3 scripts/demo.py
```

The demo sends five incidents: a stale app after returning from the background (including a
prompt-injection attempt in a screen name), an answer-scoring outage, an EventBridge routing
failure, a forged claim that an already-scored answer was not scored (`cheater`), and a forged
event posing as EventBridge (`spoofed`). It prints findings, proposed repairs, evidence-gate
decisions and diagnosis. Scenarios are in `scripts/demo-scenarios.json` and checked by
`DemoScenariosTest`.

For optional language-model diagnosis, set the model when starting the app:

```bash
EVENTLENS_DIAGNOSIS_LLM=ollama:qwen2.5:7b mvn spring-boot:run
```

Then run `python3 scripts/demo.py backgrounded` in another terminal. The model is used for
diagnosis only; it is not in the live repair path.

## HTTP API

The application listens on `http://localhost:8080`.

### Ingest an event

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
    "payload": {"answer": "A"}
  }'
```

For batch ingestion, use `POST /api/events/batch`.

### Inspect a stream

```bash
curl http://localhost:8080/api/streams/room-42:player-a/analysis
curl http://localhost:8080/api/streams/room-42:player-a/recovery-plan
curl http://localhost:8080/api/streams/room-42:player-a/repair-decisions
curl http://localhost:8080/api/streams/room-42:player-a/diagnosis
```

`repair-decisions` returns one `ALLOW`, `DENY` or `ESCALATE` decision per proposed repair,
with reason codes, evidence references, record answers, preconditions and an idempotency key.
The endpoint reports authorisation; it does not execute live repairs.

## Event lifecycle

The same `eventId` can be followed through:

```text
CLIENT_CREATED
CLIENT_QUEUED
CLIENT_SENT
EVENTBRIDGE_RECEIVED
SQS_ENQUEUED
LAMBDA_STARTED
LAMBDA_COMPLETED
SERVER_RECEIVED
SERVER_PROCESSED
ACK_SENT
CLIENT_ACKED
DLQ_WRITTEN
```

Missing transitions help distinguish client dispatch, AWS hand-off, Lambda, backend processing
and acknowledgement failures.

## Game-specific scenarios

| Symptom | Classification |
|---|---|
| Answer submitted but no result arrives | `MISSING_BACKEND_RESPONSE` |
| Result for an earlier turn appears during the current turn | `STALE_TURN_RESULT` |
| Guest attempts to participate | `GUEST_PARTICIPATION_BYPASS` |
| App resumes on an outdated screen | `STALE_CLIENT_SCREEN` |
| New round overlaps the leaderboard dialog | `ROUND_DIALOG_OVERLAP` |
| Audio continues after the game ends | `AUDIO_LEAK_AFTER_GAME_END` |
| Chat messages arrive out of order | `CHAT_ORDER_DRIFT` |
| IVS/EventBridge event does not reach SQS | `EVENTBRIDGE_TO_SQS_DROP` |
| SQS backlog delays Lambda processing | `LAMBDA_THROTTLE_OR_SQS_BACKLOG` |
| Failed event reaches the dead-letter queue | `DLQ_RECOVERY_REQUIRED` |

See [antakshari-event-model.md](antakshari-event-model.md) for the full event-source model,
invariants, detection matrix and architecture.
