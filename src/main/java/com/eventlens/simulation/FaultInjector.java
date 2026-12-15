package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Mutates a clean simulated session to deliberately introduce exactly one of the failure modes
 * EventDropDetector is meant to catch, and records the ground-truth label that goes with it.
 *
 * Each injector method either succeeds (returns a SimulatedSession with one InjectedFault) or
 * decides this particular clean session isn't a good fit for that fault type (too few chat
 * messages for CHAT_ORDER_DRIFT, last turn of the game for MISSING_BACKEND_RESPONSE, etc.) and
 * returns empty so the caller tries a different session.
 *
 * Where a fault needs a brand-new "telemetry probe" event that doesn't correspond to a real
 * gameplay action, it is stamped with stage=CLIENT_CREATED unless the fault specifically needs
 * a different stage to trigger (the AWS-pipeline lifecycle drops below). CLIENT_CREATED is the
 * one stage EventDropDetector's sequence/duplicate tracking never looks at, so inserting these
 * probes cannot accidentally create a second, unintended finding on the main gameplay counter.
 */
public final class FaultInjector {
    /** Network delay applied to every simulated event: it reaches the detector at occurredAt + this. */
    public static final long BASE_ARRIVAL_DELAY_MS = 50;

    private final long lateArrivalDelayMs;
    private final double reorderDelayMedianMs;
    private final double reorderDelaySigma;

    /**
     * Defaults: late events arrive 7 s after they occur (above the evaluation's 5 s threshold);
     * reordered events turn up a log-normally distributed time after the event that overtook them,
     * median 300 ms, sigma 1.0 (≈1.1 s at p90, ≈3 s at p99). The reorder distribution is an
     * assumption, not a measurement — the reorder-window results should be read as a sensitivity
     * analysis against it, and re-run with measured delays once real traffic is available.
     */
    public FaultInjector() {
        this(7_000, 300, 1.0);
    }

    public FaultInjector(long lateArrivalDelayMs, double reorderDelayMedianMs, double reorderDelaySigma) {
        this.lateArrivalDelayMs = lateArrivalDelayMs;
        this.reorderDelayMedianMs = reorderDelayMedianMs;
        this.reorderDelaySigma = reorderDelaySigma;
    }

    /** When an unfaulted event reaches the detector. */
    public static Instant arrivalOf(GameEventRequest event) {
        return event.occurredAt().plusMillis(BASE_ARRIVAL_DELAY_MS);
    }

    public Optional<SimulatedSession> inject(CleanSession clean, DropClassification type, Random rng) {
        List<GameEventRequest> events = new ArrayList<>(clean.events());
        return switch (type) {
            case SEQUENCE_GAP -> injectSequenceGap(clean.streamId(), events, rng);
            case DUPLICATE_EVENT -> injectDuplicate(clean.streamId(), events, rng);
            case OUT_OF_ORDER_EVENT -> injectOutOfOrder(clean.streamId(), events, rng);
            case LATE_EVENT -> injectLateEvent(clean.streamId(), events, rng);
            case CLIENT_DISPATCH_DROP -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.CLIENT_QUEUED, EventSource.ANDROID_CLIENT, EventChannel.CUSTOM_WEBSOCKET,
                    DropClassification.CLIENT_DISPATCH_DROP);
            case EVENTBRIDGE_TO_SQS_DROP -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.EVENTBRIDGE_RECEIVED, EventSource.IVS_EVENTBRIDGE, EventChannel.EVENTBRIDGE,
                    DropClassification.EVENTBRIDGE_TO_SQS_DROP);
            case LAMBDA_THROTTLE_OR_SQS_BACKLOG -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.SQS_ENQUEUED, EventSource.LAMBDA_CONSUMER, EventChannel.SQS,
                    DropClassification.LAMBDA_THROTTLE_OR_SQS_BACKLOG);
            case LAMBDA_CONSUMER_FAILURE -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.LAMBDA_STARTED, EventSource.LAMBDA_CONSUMER, EventChannel.LAMBDA,
                    DropClassification.LAMBDA_CONSUMER_FAILURE);
            case DLQ_RECOVERY_REQUIRED -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.DLQ_WRITTEN, EventSource.SQS_DLQ_REPROCESSOR, EventChannel.SQS,
                    DropClassification.DLQ_RECOVERY_REQUIRED);
            case NETWORK_OR_GATEWAY_DROP -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.CLIENT_SENT, EventSource.ANDROID_CLIENT, EventChannel.CUSTOM_WEBSOCKET,
                    DropClassification.NETWORK_OR_GATEWAY_DROP);
            case SERVER_PROCESSING_DROP -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.SERVER_RECEIVED, EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND,
                    DropClassification.SERVER_PROCESSING_DROP);
            case ACK_DELIVERY_DROP -> injectOrphanStage(clean.streamId(), events, rng,
                    EventStage.ACK_SENT, EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND,
                    DropClassification.ACK_DELIVERY_DROP);
            case MISSING_BACKEND_RESPONSE -> injectMissingBackendResponse(clean.streamId(), events, rng);
            case STALE_TURN_RESULT -> injectStaleTurnResult(clean.streamId(), events, rng);
            case MODERATOR_STATE_DRIFT -> injectModeratorDrift(clean.streamId(), events, rng);
            case STALE_CLIENT_SCREEN -> injectStaleClientScreen(clean.streamId(), events, rng);
            case ROUND_DIALOG_OVERLAP -> injectRoundDialogOverlap(clean.streamId(), events, rng);
            case AUDIO_LEAK_AFTER_GAME_END -> injectAudioLeak(clean.streamId(), events, rng);
            case CHAT_ORDER_DRIFT -> injectChatOrderDrift(clean.streamId(), events, rng);
            case GUEST_PARTICIPATION_BYPASS -> injectGuestBypass(clean.streamId(), events, rng);
            case HEALTHY -> Optional.empty();
        };
    }

    private Optional<SimulatedSession> injectSequenceGap(String streamId, List<GameEventRequest> events, Random rng) {
        List<Integer> processed = processedIndices(events);
        // Never drop the stream's first processed event: with no earlier sequence number to
        // compare against, losing it is undetectable by sequence tracking alone. That is a
        // limitation of the approach to state explicitly, not a recall failure to measure here.
        // Also never drop the last one: a later processed event must exist to reveal the gap.
        if (processed.size() < 3) return Optional.empty();
        List<Integer> candidates = new ArrayList<>(processed.subList(1, processed.size() - 1));
        int i = candidates.get(rng.nextInt(candidates.size()));
        GameEventRequest dropped = events.remove(i);
        // The gap is revealed by the next SERVER_PROCESSED event, which may not be the very next
        // event in the list (an interleaved chat message doesn't advance the gameplay sequence).
        GameEventRequest revealer = events.subList(i, events.size()).stream()
                .filter(e -> e.stage() == EventStage.SERVER_PROCESSED)
                .findFirst()
                .orElseThrow();
        InjectedFault fault = new InjectedFault(streamId, revealer.eventId(), DropClassification.SEQUENCE_GAP,
                dropped.occurredAt(), "dropped " + dropped.eventId() + " (seq " + dropped.sequence() + ")");
        return Optional.of(new SimulatedSession(streamId, events, List.of(fault)));
    }

    private Optional<SimulatedSession> injectDuplicate(String streamId, List<GameEventRequest> events, Random rng) {
        List<Integer> candidates = processedIndices(events);
        if (candidates.isEmpty()) return Optional.empty();
        int i = candidates.get(rng.nextInt(candidates.size()));
        GameEventRequest original = events.get(i);
        events.add(i + 1, original);
        InjectedFault fault = new InjectedFault(streamId, original.eventId(), DropClassification.DUPLICATE_EVENT,
                original.occurredAt(), "duplicated " + original.eventId());
        return Optional.of(new SimulatedSession(streamId, events, List.of(fault)));
    }

    /**
     * Reordering is modelled as one event being held up in the network while the next gameplay event
     * overtakes it. The held-up event arrives a randomly drawn delay after the event that overtook
     * it, and is delivered wherever that arrival time puts it — possibly behind several events.
     * How long it is held up relative to the overtaking event is exactly what a reorder window has
     * to cover, so this is what makes the window trade-off measurable.
     */
    private Optional<SimulatedSession> injectOutOfOrder(String streamId, List<GameEventRequest> events, Random rng) {
        List<Integer> processed = processedIndices(events);
        if (processed.size() < 2) return Optional.empty();
        int pick = rng.nextInt(processed.size() - 1);
        GameEventRequest delayed = events.get(processed.get(pick));
        GameEventRequest overtaker = events.get(processed.get(pick + 1));

        long holdUpMs = Math.max(1, Math.round(reorderDelayMedianMs * Math.exp(reorderDelaySigma * rng.nextGaussian())));
        Instant arrival = arrivalOf(overtaker).plusMillis(holdUpMs);

        events.remove(delayed);
        int insertAt = events.size();
        for (int j = 0; j < events.size(); j++) {
            if (arrivalOf(events.get(j)).isAfter(arrival)) {
                insertAt = j;
                break;
            }
        }
        events.add(insertAt, delayed);

        InjectedFault fault = new InjectedFault(streamId, delayed.eventId(), DropClassification.OUT_OF_ORDER_EVENT,
                delayed.occurredAt(), "delayed " + delayed.eventId() + " until " + holdUpMs + " ms after "
                + overtaker.eventId() + " overtook it", arrival);
        return Optional.of(new SimulatedSession(streamId, events, List.of(fault)));
    }

    /**
     * A late event is held up without being overtaken (an ordered transport stalling), so events
     * behind it are held up too. That keeps LATE_EVENT distinct from reordering.
     */
    private Optional<SimulatedSession> injectLateEvent(String streamId, List<GameEventRequest> events, Random rng) {
        if (events.size() < 2) return Optional.empty();
        int i = 1 + rng.nextInt(events.size() - 1);
        GameEventRequest event = events.get(i);
        InjectedFault fault = new InjectedFault(streamId, event.eventId(), DropClassification.LATE_EVENT,
                event.occurredAt(), "delayed arrival of " + event.eventId(),
                event.occurredAt().plusMillis(lateArrivalDelayMs));
        return Optional.of(new SimulatedSession(streamId, events, List.of(fault)));
    }

    private Optional<SimulatedSession> injectOrphanStage(
            String streamId, List<GameEventRequest> events, Random rng,
            EventStage stage, EventSource source, EventChannel channel, DropClassification classification
    ) {
        if (events.isEmpty()) return Optional.empty();
        int insertAt = 1 + rng.nextInt(events.size());
        GameEventRequest neighbor = events.get(Math.min(insertAt, events.size() - 1));
        String eventId = "telemetry-" + classification.name().toLowerCase() + "-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, neighbor.roomId(), "telemetry", GameEventType.ACK, source, channel,
                ParticipantRole.MODERATOR, stage, eventId, neighbor.sequence(), neighbor.gameId(),
                neighbor.participantId(), neighbor.turnId(), neighbor.roundNumber(), neighbor.screen(),
                neighbor.occurredAt(), Map.of()
        );
        events.add(insertAt, probe);
        InjectedFault fault = new InjectedFault(streamId, eventId, classification, probe.occurredAt(),
                "orphaned telemetry at stage " + stage);
        return Optional.of(new SimulatedSession(streamId, events, List.of(fault)));
    }

    private Optional<SimulatedSession> injectMissingBackendResponse(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> submissions = events.stream()
                .filter(e -> e.type() == GameEventType.ANSWER_SUBMITTED)
                .collect(Collectors.toCollection(ArrayList::new));
        Collections.shuffle(submissions, rng);

        for (GameEventRequest submitted : submissions) {
            String turnId = submitted.turnId();
            boolean hasResolution = events.stream().anyMatch(e -> turnId.equals(e.turnId())
                    && (e.type() == GameEventType.ANSWER_VALIDATED || e.type() == GameEventType.SCORE_UPDATED));
            GameEventRequest nextTurnStart = events.stream()
                    .filter(e -> e.sequence() > submitted.sequence()
                            && e.turnId() != null && !e.turnId().equals(turnId)
                            && (e.type() == GameEventType.TURN_ASSIGNED || e.type() == GameEventType.TURN_STARTED))
                    .min(Comparator.comparingLong(GameEventRequest::sequence))
                    .orElse(null);
            if (!hasResolution || nextTurnStart == null) continue;

            // The backend never evaluated this answer, so it never emitted ANSWER_VALIDATED or
            // SCORE_UPDATED and never consumed sequence numbers for them. Deleting the events but
            // keeping the original numbering would leave a hole that looks like a transport loss
            // (SEQUENCE_GAP) — a different failure. Renumbering keeps the two distinct:
            // SEQUENCE_GAP = emitted but lost in transit; MISSING_BACKEND_RESPONSE = never emitted.
            Set<Long> removedSequences = events.stream()
                    .filter(e -> isResolutionOf(e, turnId))
                    .map(GameEventRequest::sequence)
                    .collect(Collectors.toSet());
            List<GameEventRequest> mutated = new ArrayList<>();
            for (GameEventRequest e : events) {
                if (isResolutionOf(e, turnId)) continue;
                if (e.type() == GameEventType.CHAT_MESSAGE) {
                    mutated.add(e); // chat lives in its own sequence space
                    continue;
                }
                long shift = removedSequences.stream().filter(s -> s < e.sequence()).count();
                mutated.add(shift == 0 ? e : withSequence(e, e.sequence() - shift));
            }

            InjectedFault fault = new InjectedFault(streamId, nextTurnStart.eventId(), DropClassification.MISSING_BACKEND_RESPONSE,
                    submitted.occurredAt(), "no ANSWER_VALIDATED/SCORE_UPDATED ever arrived for " + turnId);
            return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
        }
        return Optional.empty();
    }

    private Optional<SimulatedSession> injectStaleTurnResult(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> validations = events.stream()
                .filter(e -> e.type() == GameEventType.ANSWER_VALIDATED)
                .collect(Collectors.toCollection(ArrayList::new));
        Collections.shuffle(validations, rng);

        for (GameEventRequest validated : validations) {
            String staleTurnId = events.stream()
                    .filter(e -> e.turnId() != null && e.sequence() < validated.sequence() && !e.turnId().equals(validated.turnId()))
                    .findFirst()
                    .map(GameEventRequest::turnId)
                    .orElse(null);
            if (staleTurnId == null) continue;

            GameEventRequest mutatedFinding = withTurnId(validated, staleTurnId);
            List<GameEventRequest> mutated = replace(events, validated, mutatedFinding);

            InjectedFault fault = new InjectedFault(streamId, validated.eventId(), DropClassification.STALE_TURN_RESULT,
                    validated.occurredAt(), "result for " + validated.turnId() + " mislabeled as " + staleTurnId);
            return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
        }
        return Optional.empty();
    }

    private Optional<SimulatedSession> injectModeratorDrift(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> turnStarts = events.stream()
                .filter(e -> e.type() == GameEventType.TURN_STARTED)
                .toList();
        if (turnStarts.isEmpty()) return Optional.empty();
        GameEventRequest anchor = turnStarts.get(rng.nextInt(turnStarts.size()));
        int anchorIdx = events.indexOf(anchor);

        String eventId = "telemetry-moderator-drift-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, anchor.roomId(), anchor.participantId(), GameEventType.CLIENT_MODERATOR_SNAPSHOT,
                EventSource.ANDROID_CLIENT, EventChannel.MOBILE_STATE, ParticipantRole.PARTICIPANT,
                EventStage.CLIENT_CREATED, eventId, anchor.sequence(), anchor.gameId(), anchor.participantId(),
                anchor.turnId(), anchor.roundNumber(), anchor.screen(), anchor.occurredAt().plusMillis(500),
                Map.of("moderatorTurnId", "stale-turn-reference")
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(anchorIdx + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.MODERATOR_STATE_DRIFT,
                probe.occurredAt(), "client moderator snapshot reports stale turn after " + anchor.turnId());
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private Optional<SimulatedSession> injectStaleClientScreen(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> gameplayMoments = events.stream()
                .filter(e -> "GAMEPLAY".equals(e.screen()))
                .toList();
        if (gameplayMoments.isEmpty()) return Optional.empty();
        GameEventRequest anchor = gameplayMoments.get(rng.nextInt(gameplayMoments.size()));
        int anchorIdx = events.indexOf(anchor);

        String eventId = "telemetry-stale-screen-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, anchor.roomId(), anchor.participantId(), GameEventType.APP_FOREGROUNDED,
                EventSource.ANDROID_CLIENT, EventChannel.MOBILE_STATE, ParticipantRole.PARTICIPANT,
                EventStage.CLIENT_CREATED, eventId, anchor.sequence(), anchor.gameId(), anchor.participantId(),
                anchor.turnId(), anchor.roundNumber(), "LOBBY", anchor.occurredAt().plusMillis(500), Map.of()
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(anchorIdx + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.STALE_CLIENT_SCREEN,
                probe.occurredAt(), "client resumed showing LOBBY while backend phase was GAMEPLAY");
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private Optional<SimulatedSession> injectRoundDialogOverlap(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> leaderboardShown = events.stream()
                .filter(e -> e.type() == GameEventType.ROUND_LEADERBOARD_SHOWN)
                .toList();
        if (leaderboardShown.isEmpty()) return Optional.empty();
        GameEventRequest anchor = leaderboardShown.get(rng.nextInt(leaderboardShown.size()));
        int anchorIdx = events.indexOf(anchor);

        String eventId = "telemetry-round-overlap-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, anchor.roomId(), "backend", GameEventType.ROUND_STARTED,
                EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR,
                EventStage.CLIENT_CREATED, eventId, anchor.sequence(), anchor.gameId(), null, null,
                anchor.roundNumber() == null ? null : anchor.roundNumber() + 1,
                "GAMEPLAY", anchor.occurredAt().plusMillis(200), Map.of()
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(anchorIdx + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.ROUND_DIALOG_OVERLAP,
                probe.occurredAt(), "next round started while leaderboard was still open");
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private Optional<SimulatedSession> injectAudioLeak(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> gameEnded = events.stream()
                .filter(e -> e.type() == GameEventType.GAME_ENDED)
                .toList();
        if (gameEnded.isEmpty()) return Optional.empty();
        GameEventRequest anchor = gameEnded.get(0);
        int anchorIdx = events.indexOf(anchor);

        String eventId = "telemetry-audio-leak-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, anchor.roomId(), "player", GameEventType.AUDIO_STARTED,
                EventSource.IVS_STAGE, EventChannel.IVS_STAGE, ParticipantRole.PARTICIPANT,
                EventStage.CLIENT_CREATED, eventId, anchor.sequence(), anchor.gameId(), null, null,
                anchor.roundNumber(), "ENDED", anchor.occurredAt().plusMillis(800), Map.of()
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(anchorIdx + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.AUDIO_LEAK_AFTER_GAME_END,
                probe.occurredAt(), "audio continued publishing after GAME_ENDED");
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private Optional<SimulatedSession> injectChatOrderDrift(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> chats = events.stream()
                .filter(e -> e.type() == GameEventType.CHAT_MESSAGE)
                .sorted(Comparator.comparingLong(GameEventRequest::sequence))
                .toList();
        if (chats.size() < 2) return Optional.empty();
        int laterIdx = 1 + rng.nextInt(chats.size() - 1);
        GameEventRequest later = chats.get(laterIdx);
        GameEventRequest earlier = chats.get(laterIdx - 1);
        int insertAfter = events.indexOf(later);

        String eventId = "telemetry-chat-drift-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, later.roomId(), "viewer-drift", GameEventType.CHAT_MESSAGE,
                EventSource.IVS_CHAT, EventChannel.IVS_CHAT, ParticipantRole.VIEWER,
                EventStage.CLIENT_CREATED, eventId, earlier.sequence(), later.gameId(), "viewer-drift",
                later.turnId(), later.roundNumber(), later.screen(), later.occurredAt().plusMillis(50), Map.of()
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(insertAfter + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.CHAT_ORDER_DRIFT,
                probe.occurredAt(), "chat message arrived behind sequence " + later.sequence());
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private Optional<SimulatedSession> injectGuestBypass(String streamId, List<GameEventRequest> events, Random rng) {
        List<GameEventRequest> gameplayMoments = events.stream()
                .filter(e -> "GAMEPLAY".equals(e.screen()))
                .toList();
        if (gameplayMoments.isEmpty()) return Optional.empty();
        GameEventRequest anchor = gameplayMoments.get(rng.nextInt(gameplayMoments.size()));
        int anchorIdx = events.indexOf(anchor);

        String eventId = "telemetry-guest-bypass-" + rng.nextInt(1_000_000);
        GameEventRequest probe = new GameEventRequest(
                streamId, anchor.roomId(), "guest-intruder", GameEventType.BUZZ_IN,
                EventSource.CUSTOM_WEBSOCKET, EventChannel.CUSTOM_WEBSOCKET, ParticipantRole.GUEST,
                EventStage.CLIENT_CREATED, eventId, anchor.sequence(), anchor.gameId(), "guest-intruder",
                anchor.turnId(), anchor.roundNumber(), anchor.screen(), anchor.occurredAt().plusMillis(300), Map.of()
        );
        List<GameEventRequest> mutated = new ArrayList<>(events);
        mutated.add(anchorIdx + 1, probe);

        InjectedFault fault = new InjectedFault(streamId, eventId, DropClassification.GUEST_PARTICIPATION_BYPASS,
                probe.occurredAt(), "guest token attempted BUZZ_IN");
        return Optional.of(new SimulatedSession(streamId, mutated, List.of(fault)));
    }

    private List<Integer> processedIndices(List<GameEventRequest> events) {
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).stage() == EventStage.SERVER_PROCESSED) {
                indices.add(i);
            }
        }
        return indices;
    }

    private boolean isResolutionOf(GameEventRequest e, String turnId) {
        return turnId.equals(e.turnId())
                && (e.type() == GameEventType.ANSWER_VALIDATED || e.type() == GameEventType.SCORE_UPDATED);
    }

    private GameEventRequest withSequence(GameEventRequest e, long sequence) {
        return new GameEventRequest(e.streamId(), e.roomId(), e.producerId(), e.type(), e.source(), e.channel(),
                e.role(), e.stage(), e.eventId(), sequence, e.gameId(), e.participantId(), e.turnId(),
                e.roundNumber(), e.screen(), e.occurredAt(), e.payload());
    }

    private GameEventRequest withTurnId(GameEventRequest e, String turnId) {
        return new GameEventRequest(e.streamId(), e.roomId(), e.producerId(), e.type(), e.source(), e.channel(),
                e.role(), e.stage(), e.eventId(), e.sequence(), e.gameId(), e.participantId(), turnId,
                e.roundNumber(), e.screen(), e.occurredAt(), e.payload());
    }

    private List<GameEventRequest> replace(List<GameEventRequest> events, GameEventRequest oldEvent, GameEventRequest newEvent) {
        List<GameEventRequest> copy = new ArrayList<>(events);
        copy.set(copy.indexOf(oldEvent), newEvent);
        return copy;
    }
}
