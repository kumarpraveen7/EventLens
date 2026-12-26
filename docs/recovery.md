# EventLens recovery

Detection tells you a drop happened. Recovery is getting every player back to the right game
state without anyone noticing. This document covers how EventLens repairs each failure mode, how
that was evaluated, and what the results show.

`mvn test` regenerates every number here into `target/` (seed 42, the same 2,000 simulated sessions
used in [evaluation.md](evaluation.md)).

## 1. The recovery playbook

`RecoveryPlanner` maps each finding to one repair. It is deliberately rule-based: these repairs have
to happen within a few hundred milliseconds, the same way every time, while the game is running.
Judgement calls, such as tying many findings to one root cause or choosing an infrastructure
change, belong in a slower diagnosis layer on top of this.

| Finding | Repair | Carried out by |
|---|---|---|
| SEQUENCE_GAP | Re-send the missing sequence numbers from the event log | Backend → app |
| DUPLICATE_EVENT | Drop the second copy | App (applies by sequence number) |
| OUT_OF_ORDER_EVENT | Hold later events and apply in sequence order | App |
| LATE_EVENT | Nothing to repair; record it as a latency signal | — |
| MISSING_BACKEND_RESPONSE | Re-run evaluation for the unresolved turn and broadcast the result | Backend |
| STALE_TURN_RESULT, MODERATOR_STATE_DRIFT, STALE_CLIENT_SCREEN, ROUND_DIALOG_OVERLAP, GUEST_PARTICIPATION_BYPASS | Push the authoritative room state; the app replaces its view | Backend → app |
| AUDIO_LEAK_AFTER_GAME_END | Tear down media publication | Backend → app |
| CHAT_ORDER_DRIFT | Sort chat by chat sequence | App |
| CLIENT_DISPATCH_DROP, NETWORK_OR_GATEWAY_DROP | Re-send from the app's persisted outbox | App |
| EVENTBRIDGE_TO_SQS_DROP | Re-drive from EventBridge | Pipeline |
| LAMBDA_CONSUMER_FAILURE, DLQ_RECOVERY_REQUIRED | Replay from the dead-letter queue, idempotently | Pipeline |
| SERVER_PROCESSING_DROP | Re-run the handler from the stored raw event | Backend |
| ACK_DELIVERY_DROP | Re-send the ACK | Backend → app |
| LAMBDA_THROTTLE_OR_SQS_BACKLOG | Add consumer capacity: **escalated** to an operator, not automatic | Operator |

`GET /api/streams/{streamId}/recovery-plan` returns the repair for each of a stream's recent
findings. Findings carry structured `details` (for example `unresolvedTurnIds` on
MISSING_BACKEND_RESPONSE) so a repair can target the right turn without parsing text.

## 2. How recovery was evaluated

For each simulated session, the faulted event stream is replayed into a model of one player's app,
and what the app shows is compared moment by moment with what it should show.

**What the app shows** is the phase (lobby, gameplay, leaderboard, ended), round, whose turn it is,
who holds the mic, which result dialog is open, the scores, whether audio is still publishing, and
the chat order.

**What it should show** is every fault-free gameplay event applied as soon as it would normally
arrive (50 ms after it happens), with chat in sequence order.

**The backend's authoritative state** is the fault-free session, with one exception. When the
backend never scored an answer (MISSING_BACKEND_RESPONSE), it genuinely doesn't have the result
until it re-runs the evaluation. Every other fault corrupts only what the app receives or does
locally.

Three policies are compared on identical sessions:

| Policy | The app | When a finding is raised |
|---|---|---|
| No recovery | Applies events in arrival order | Nothing; the finding is only reported |
| Snapshot resync | Same, but ignores events older than the last snapshot | Backend pushes its full room state, whatever the finding |
| **Targeted** (EventLens) | Applies gameplay events in sequence order, holding early ones and dropping duplicates | Backend carries out the planner's repair for that classification |

Backend-to-app messages take 100 ms; a re-evaluation takes a further 500 ms.

Per session, three things are measured:
- whether the app **ends** showing the right state
- the total time it shows the **wrong** state
- how many recovery **messages** the backend sends (snapshots, replayed events, re-evaluations, media commands)

**Model check.** With no fault injected, the detector raises no findings and the app matches the
intended view at every moment under all three policies, across 200 fault-free sessions
(`RecoverySimulationTest`). Every result below depends on that check passing.

Only the 12 failure modes that change what a player sees are evaluated. The 8 AWS pipeline modes
are telemetry about events in flight; their repairs need a model of the pipeline itself and are not
simulated (§5).

## 3. Results (no reorder window)

1,169 sessions had a player-visible fault injected.

| Failure mode | Sessions | Players affected (no recovery) | Ends correct: none / snapshot / **targeted** | Wrong-state seconds per session: none / snapshot / **targeted** | Messages per session: snapshot / **targeted** |
|---|---|---|---|---|---|
| SEQUENCE_GAP | 109 | 55% | 83% / 100% / **100%** | 15.1 / 1.0 / **1.0** | 1.0 / **1.0** |
| DUPLICATE_EVENT | 99 | 10% | 90% / 100% / **100%** | 10.4 / 0.0 / **0.0** | 2.0 / **0.0** |
| OUT_OF_ORDER_EVENT | 104 | 65% | 100% / 100% / **100%** | 1.3 / 1.1 / **1.2** | 2.2 / **1.2** |
| LATE_EVENT | 97 | 95% | 100% / 100% / **100%** | 5.1 / 5.1 / **5.1** | 1.8 / **0.0** |
| MISSING_BACKEND_RESPONSE | 78 | 100% | 0% / 0% / **100%** | 99.8 / 99.8 / **5.6** | 14.0 / **1.0** |
| STALE_TURN_RESULT | 96 | 100% | 89% / 100% / **100%** | 5.3 / 0.1 / **0.1** | 1.0 / **1.0** |
| MODERATOR_STATE_DRIFT | 108 | 100% | 93% / 100% / **100%** | 11.7 / 0.1 / **0.1** | 1.0 / **1.0** |
| STALE_CLIENT_SCREEN | 97 | 100% | 100% / 100% / **100%** | 17.7 / 0.1 / **0.1** | 1.0 / **1.0** |
| ROUND_DIALOG_OVERLAP | 111 | 100% | 77% / 100% / **100%** | 3.7 / 0.1 / **0.1** | 1.0 / **1.0** |
| AUDIO_LEAK_AFTER_GAME_END | 84 | 100% | 100% / 100% / **100%** | 1.6 / 0.1 / **0.1** | 1.0 / **1.0** |
| CHAT_ORDER_DRIFT | 92 | 100% | 0% / 100% / **100%** | 91.4 / 0.1 / **0.0** | 1.0 / **0.0** |
| GUEST_PARTICIPATION_BYPASS | 94 | 100% | 94% / 100% / **100%** | 6.3 / 0.1 / **0.1** | 1.0 / **1.0** |
| **All player-visible modes** | **1,169** | **85%** | **79% / 93% / 100%** | **20.7 / 7.3 / 1.1** | **2.1 / 0.8** |

**Across ten seeds** (`OlderTablesSeedTest`, `target/seed-sweep-older.md`: seeds 1–10, 2,000 new
sessions each, 11,958 player-visible faults), the player ends in the right state:

| Recovery | Pooled | 95% interval | Per seed |
|---|---|---|---|
| None | 76.8% | 76.0–77.5% | 74.4–78.7% |
| Snapshot resync | 91.5% | 91.0–92.0% | 90.5–92.7% |
| Targeted | 100% | 99.97–100% | 100% in every seed |

Seed 42's 79% / 93% sits just above the range of seeds 1–10, so the gap between no recovery and
targeted recovery is if anything a little wider than the table shows. Per mode, the pattern is the
same in every seed. Snapshot resync never fixes `MISSING_BACKEND_RESPONSE` (0%), and without
recovery `CHAT_ORDER_DRIFT` never ends right (0%).

## 4. What the results show

**Targeted recovery leaves every player in the right state.** It ends correct in all 1,169
sessions, cuts the time players see wrong state from 20.7 s to 1.1 s per session, and sends fewer
messages than resyncing on every finding (0.8 against 2.1).

**A snapshot cannot repair what the backend doesn't have.** When the backend never scored an
answer, resending its state resends the gap: 0% fixed, and about 14 pointless snapshots per session
because the unresolved turn keeps being reported. Only re-running the evaluation fixes it. This is
the clearest argument for classifying a failure before repairing it.

**Some faults cannot be repaired after the fact.** A late event has already cost its 5.1 s by the
time it is detected, under every policy. Snapshot resync still spends about 1.8 messages per
session on it.

**Many drops are invisible, and many self-heal.** Only 10% of duplicates change anything a player
sees (a duplicated score update); 45% of dropped events never show at all, because a later event
overwrote the same state. Reordering always heals once the late event lands. Without recovery,
what persists to the end of the game is wrong scores, wrong chat order, and the result dialog or
turn indicator left behind by a fault in the final turn.

**Detection delay, not repair speed, now dominates.** Under targeted recovery, most remaining
wrong-state time is the wait before a fault *can* be detected: a lost event is only noticed when
the next one arrives (≈1 s), and a missing score only when the next turn starts (5.6 s). Repairs
take 100–600 ms. A result timeout on submitted answers is the obvious next improvement.

**Applying events in order has a cost.** Holding events back until a missing one is replayed makes
a player wait in some sessions where an unprotected app would never have noticed that particular
loss: 74 against 60 of 109 gap sessions are briefly affected (81 with a 1 s reorder window). It
never leaves them in the wrong state.

### Reorder window and recovery

With a sequence-aware app, a false gap alarm no longer shows the player anything wrong: it costs
one unnecessary replay. The reorder window therefore trades traffic against waiting time:

| Reorder window | Replays per reordered session (targeted) | Wrong-state seconds per gap session (targeted) |
|---|---|---|
| 0 | 1.2 | 1.0 |
| 1 s | 0.3 | 1.7 |

`target/recovery-report-window-1000ms.csv` has the full 1 s results.

## 5. Limitations

- **Circularity.** As with detection, the same author wrote the fault model and the repairs, so
  100% recovery partly confirms the repairs match the model. The robust findings are comparative:
  what snapshot resync cannot fix, which faults are beyond repair, and where wrong-state time
  comes from.
- **Pipeline modes not simulated.** The 8 AWS pipeline modes have planned repairs (§1) but no
  pipeline model to test them against.
- **Idealised delivery of repairs.** Replays, snapshots and re-evaluations always arrive and always
  succeed. Snapshots are assumed versioned, so the app never re-applies an event the snapshot
  already includes.
- **One observed player.** The model follows a single participant's app, not every client in the room.
- **Same synthetic sessions and delays** as the detection evaluation.

## 6. Reproducing

```bash
mvn test
```

writes `target/recovery-report.md`, `target/recovery-report.csv` and
`target/recovery-report-window-1000ms.csv`.
