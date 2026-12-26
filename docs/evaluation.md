# EventLens evaluation

How well does `EventDropDetector` catch the failures in the taxonomy, how often does it raise
alarms that aren't real, and how quickly? This document describes the fault-injection harness used
to answer that, the results, what the evaluation uncovered, and the limits of what it shows.

All numbers are reproducible: `mvn test` regenerates every table here into `target/`
(seed 42, 2,000 simulated sessions per configuration).

## 1. Method

### Simulated sessions

`GameSessionGenerator` produces fault-free Antakshari-style game rooms: session and room creation,
3–4 participants joining the lobby, game start, then 3–5 rounds in which every participant takes a
turn (`TURN_ASSIGNED → TURN_STARTED → TRANSCRIPT_CHUNK → ANSWER_SUBMITTED → ANSWER_VALIDATED →
SCORE_UPDATED`), viewer chat interleaved at random, a round leaderboard, and game end. Consecutive
events are 0.2–3.2 s apart.

Gameplay events carry a per-room sequence number, the backend's authoritative ordering. Chat
messages carry their own independent sequence, matching how the detector tracks them (gameplay gaps
via `lastSequence`, chat ordering via `lastChatSequence`).

### Fault injection

`FaultInjector` introduces **exactly one** fault into each session, chosen uniformly from the 20
failure modes in `DropClassification` (all except `HEALTHY`), and records the ground truth: which
classification the detector should raise, which event should reveal it, and when the fault
effectively happened. One fault per session keeps each failure mode's precision and recall
measurable in isolation.

| Fault family | How it is injected |
|---|---|
| Sequence gap | Remove a gameplay event (never the stream's first or last, see §5). |
| Duplicate | Deliver a gameplay event twice. |
| Out of order | Hold one gameplay event up in the network until a randomly drawn time after the next gameplay event has overtaken it (see *Arrival model*). |
| Late event | Deliver an event 7 s after it occurred (threshold 5 s), stalling the events behind it. |
| AWS pipeline drops (8 modes) | Insert lifecycle telemetry for an event that never reaches the next stage, e.g. `EVENTBRIDGE_RECEIVED` with no `SQS_ENQUEUED`. |
| Missing backend response | Remove a turn's `ANSWER_VALIDATED` and `SCORE_UPDATED`, and renumber what follows, because a backend that never evaluated the answer never used those sequence numbers. |
| Stale turn result | Relabel a turn's result with an earlier turn's ID. |
| Moderator drift, stale screen | Insert a client snapshot or resume event that disagrees with the backend's turn or phase. |
| Round dialog overlap | Start the next round while the leaderboard is still open. |
| Audio leak | Publish audio after `GAME_ENDED`. |
| Chat order drift | Deliver a chat message behind a newer one. |
| Guest bypass | A guest token sends `BUZZ_IN`. |

### Arrival model

Every event reaches the detector 50 ms after it occurs, unless a fault changes that. The detector's
clock never runs backwards: an event cannot be processed before the one ahead of it.

Reordering is modelled as a delay. The held-up event turns up a log-normally distributed time
after the event that overtook it: **median 300 ms, σ = 1.0** (≈1.1 s at p90, ≈3 s at p99). This
distribution is an **assumption**, not a measurement; §4 shows how the conclusions move when it
changes.

### Scoring

All counts are per session, so true and false positives share a unit:

- **Trials(C)**: sessions injected with failure mode C.
- **True positive**: a C-injected session in which the detector raised at least one C finding.
- **False positive for C**: a session injected with some *other* mode in which the detector raised C.
- **Detection latency**: time from when the fault effectively happened to the earliest matching
  finding. For delivery faults (late, out of order) this is dominated by the delay itself.
- **Cross-trigger matrix**: for each injected mode, which other classifications also fired. Every
  false positive appears here, so each can be explained rather than averaged away.

## 2. Baseline results (no reorder window)

1,998 of 2,000 sessions received a fault (2 were too short for the mode drawn and were skipped).

| Failure mode | Trials | Precision | Recall | Median latency |
|---|---|---|---|---|
| SEQUENCE_GAP | 109 | **0.514** | 1.000 | 1,663 ms |
| DUPLICATE_EVENT | 99 | 1.000 | 1.000 | 50 ms |
| OUT_OF_ORDER_EVENT | 104 | 1.000 | 1.000 | 2,285 ms |
| LATE_EVENT | 97 | 0.980 | 1.000 | 7,000 ms |
| CLIENT_DISPATCH_DROP | 120 | 1.000 | 1.000 | 50 ms |
| EVENTBRIDGE_TO_SQS_DROP | 92 | 1.000 | 1.000 | 50 ms |
| LAMBDA_THROTTLE_OR_SQS_BACKLOG | 103 | 1.000 | 1.000 | 50 ms |
| LAMBDA_CONSUMER_FAILURE | 109 | 1.000 | 1.000 | 50 ms |
| DLQ_RECOVERY_REQUIRED | 101 | 1.000 | 1.000 | 50 ms |
| NETWORK_OR_GATEWAY_DROP | 99 | 1.000 | 1.000 | 50 ms |
| SERVER_PROCESSING_DROP | 96 | 1.000 | 1.000 | 50 ms |
| ACK_DELIVERY_DROP | 109 | 1.000 | 1.000 | 50 ms |
| MISSING_BACKEND_RESPONSE | 78 | 1.000 | 1.000 | 5,974 ms |
| STALE_TURN_RESULT | 96 | 0.881 | 1.000 | 50 ms |
| MODERATOR_STATE_DRIFT | 108 | 1.000 | 1.000 | 50 ms |
| STALE_CLIENT_SCREEN | 97 | 1.000 | 1.000 | 50 ms |
| ROUND_DIALOG_OVERLAP | 111 | 0.917 | 1.000 | 50 ms |
| AUDIO_LEAK_AFTER_GAME_END | 84 | 1.000 | 1.000 | 50 ms |
| CHAT_ORDER_DRIFT | 92 | 1.000 | 1.000 | 50 ms |
| GUEST_PARTICIPATION_BYPASS | 94 | 1.000 | 1.000 | 50 ms |

Macro-averaged: precision 0.965, recall 1.000, F1 0.978.

On fault-free traffic the detector raises nothing: 200 sessions with no injected fault produce zero
findings (`RecoverySimulationTest`).

What happens *after* detection — whether players end up seeing the right game — is evaluated in
[recovery.md](recovery.md).

**Read the recall column with §5 in mind.** Recall of 1.000 shows the detector's rules do what they
were written to do on the faults the injector produces. It does not show they catch failures in
real traffic.

## 3. Where the false positives come from

Every false positive traces to one of five cross-triggers:

| Injected | Also raised | Sessions | Explanation |
|---|---|---|---|
| OUT_OF_ORDER_EVENT | SEQUENCE_GAP | 103 / 104 | **Detector limitation.** When sequence *n+1* arrives before *n*, the detector cannot yet tell a loss from a delay. It declares a gap immediately and never retracts it. Addressed by the reorder window (§4). The one exception is a reorder at the very start of a stream, where there is no earlier sequence to compare against. |
| OUT_OF_ORDER_EVENT | STALE_TURN_RESULT | 13 / 104 | **Genuine symptom.** A turn's `SCORE_UPDATED` delivered after the next turn's `TURN_ASSIGNED` really does show the previous player's result to a client applying events in arrival order. This is the production Antakshari bug. |
| OUT_OF_ORDER_EVENT | ROUND_DIALOG_OVERLAP | 6 / 104 | **Genuine symptom.** `ROUND_LEADERBOARD_CLOSED` arriving after the next `ROUND_STARTED` (or after its own `ROUND_LEADERBOARD_SHOWN`) leaves the dialog open when the round starts. |
| SEQUENCE_GAP | ROUND_DIALOG_OVERLAP | 4 / 109 | **Genuine symptom.** Losing `ROUND_LEADERBOARD_CLOSED` leaves the dialog open when the next round starts. |
| OUT_OF_ORDER_EVENT | LATE_EVENT | 2 / 104 | **Genuine symptom.** The held-up event was delayed past the 5 s lateness threshold (the tail of the delay distribution). |

Only the first row is a detector error. The others are real client-visible consequences of the
injected delivery fault. They are counted as false positives above because the ground truth labels
only the injected cause; a scoring scheme that accepted known consequences would report them as
correct.

## 4. The reorder window

`eventlens.reorder-window-ms` makes the detector hold a suspected gap for a fixed time before
declaring it. If the missing sequence arrives within the window, the gap is cancelled and only
`OUT_OF_ORDER_EVENT` is reported. Otherwise the gap is declared when the window closes, either on
the next ingest for that stream or by `PendingGapSweeper` (every `gap-sweep-interval-ms`, default
100 ms) when no further event arrives. The default of 0 keeps the original behaviour.

Under the default network assumption (median 300 ms):

| Window | Gap precision | Gap recall | Median gap latency | p95 gap latency | Reorders raising a false gap |
|---|---|---|---|---|---|
| 0 | 0.514 | 1.000 | 1,663 ms | 3,168 ms | 103 / 104 |
| 250 ms | 0.649 | 1.000 | 1,913 ms | 3,418 ms | 59 / 104 |
| 500 ms | 0.801 | 1.000 | 2,163 ms | 3,668 ms | 27 / 104 |
| 1 s | 0.932 | 1.000 | 2,663 ms | 4,168 ms | 8 / 104 |
| 1.5 s | 0.965 | 1.000 | 3,163 ms | 4,668 ms | 4 / 104 |
| 2 s | 0.991 | 1.000 | 3,663 ms | 5,168 ms | 1 / 104 |
| 3 s | 1.000 | 1.000 | 4,663 ms | 6,168 ms | 0 / 104 |

Recall never drops, and gap latency rises by exactly the window: the cost is that real gaps are
reported later. Latencies assume gaps are declared the moment the window closes; in production add
up to one sweep interval.

### Sensitivity to the network assumption

![SEQUENCE_GAP precision against reorder window for three assumed networks](figures/reorder-window-tradeoff.png)

The window that works depends entirely on how long reordered events are held up. Repeating the sweep
with median reorder delays of 100 ms, 300 ms and 1 s shows the knee moving with the network. In
each case, a window near the **95th percentile of the reorder delay** (≈5.2 × the median under this
distribution: 0.5 s, 1.5 s, 5 s) gives the same gap precision of 0.96.

That gives a design rule: **measure the reorder delays your transport actually produces, and set
the window near their 95th percentile.** It also motivates an adaptive window that learns that
percentile per stream from observed `OUT_OF_ORDER_EVENT` delays rather than using a fixed
configuration.

For a turn-based game where a singing turn lasts several seconds, a 1–1.5 s window is a reasonable
price for removing most false gap alarms on a medium network.

### Across ten seeds

The tables above are seed 42. `OlderTablesSeedTest` (`target/seed-sweep-older.md`) repeats them for
seeds 1–10, with 2,000 new sessions each. Figures are pooled, with 95% Wilson intervals:

| | Seed 42 (above) | Seeds 1–10, pooled | Per-seed range |
|---|---|---|---|
| Recall, every mode | 1.000 | 1.000 (every mode, every seed) | |
| Gap precision, no window | 0.514 | 0.499 (0.477–0.521) | 0.460–0.562 |
| Gap precision, 1.5 s window | 0.965 | 0.956 (0.942–0.967) | 0.938–0.980 |
| Reorders raising a false gap, 1.5 s window | 4 / 104 | 45 / 990 (4.5%) | |
| Macro-averaged precision | 0.965 | | 0.960–0.969 |

In every seed, gap precision rises with the window. The other imperfect modes are:

- `STALE_TURN_RESULT`: 0.898 pooled, 0.839–0.932 per seed;
- `ROUND_DIALOG_OVERLAP`: 0.915, 0.861–0.946;
- `LATE_EVENT`: 0.975, 0.932–1.000.

Seed 42 is typical. The recall stays circular (§6).

## 5. What the evaluation uncovered

**Detector defect, fixed.** An earlier run (adjacent-swap reorder model) showed 6 of 105 reorder
sessions raising `MISSING_BACKEND_RESPONSE`. The cause: when a turn's own `TRANSCRIPT_CHUNK`
arrived before its `TURN_STARTED`, the detector saw a pending evaluation and reported "a new turn
started while a previous answer was unresolved", even though the pending answer belonged to the
turn now starting. The check now only fires for pending evaluations from *other* turns, with
regression tests for both cases. False positives for this mode fell to 0 with recall unchanged.

**Simulator defects, fixed before the results above.** Two bugs in the harness initially made the
detector look far worse than it is. They are worth recording as threats any similar evaluation must
guard against:

1. A single sequence counter shared between gameplay and chat made every interleaved chat message
   look like a lost gameplay event (gap precision 0.008).
2. Removing a missing backend response without renumbering left a hole the detector correctly
   reported as a sequence gap. The fix distinguishes *emitted but lost* (`SEQUENCE_GAP`) from
   *never emitted* (`MISSING_BACKEND_RESPONSE`).

## 6. Threats to validity

- **Circularity.** The detector rules and the fault injector encode the same understanding of the
  failure modes, written by the same author. High recall therefore confirms the rules are
  implemented as intended; it is not evidence that real failures look like this. The findings that
  do not depend on this are the false-positive analysis (§3) and the reorder-window trade-off (§4).
  Evaluation on recorded production traffic is the necessary next step.
- **Assumed delay distribution.** §4's absolute numbers depend on the log-normal reorder model. The
  sensitivity analysis shows the shape of the trade-off and the p95 rule hold across a 10×
  range of medians, but the right window for a real system needs measured delays.
- **One fault per session.** Real incidents compound: a reconnect storm produces gaps, duplicates
  and reorders together. Compound faults are not evaluated.
- **Idealised telemetry.** The AWS pipeline modes assume every stage emits telemetry reliably. In
  practice telemetry is itself lossy, and missing telemetry is indistinguishable from a dropped event.
- **Undetectable by design.** Losing the very first event of a stream cannot be detected from
  sequence numbers alone, since there is no earlier number to compare against. Those cases are
  excluded from the `SEQUENCE_GAP` trials rather than counted as misses.
- **Synthetic sessions.** Session shape, timing and chat rate are plausible, not measured.
- **Seeds vary the sessions, not the simulator.** The ten seeds (§4) give new sessions, faults and
  delays from the same generator and the same delay model, so they bound sampling noise, not
  modelling error.

## 7. Reproducing

```bash
mvn test
```

writes to `target/`:

| File | Contents |
|---|---|
| `evaluation-report.md`, `evaluation-report.csv` | §2 baseline table |
| `evaluation-cross-triggers.csv` | §3 cross-trigger matrix |
| `reorder-window-sweep.csv` | §4 sweep under the default network |
| `reorder-sensitivity.csv` | §4 sweep under three network assumptions |
| `seed-sweep-older.md` | §4 "Across ten seeds", and the same for recovery, rule-based diagnosis and the forgeries |

Regenerate the figure with:

```bash
python3 scripts/plot_reorder_window.py target/reorder-sensitivity.csv docs/figures/reorder-window-tradeoff
```
