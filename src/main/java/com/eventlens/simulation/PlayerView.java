package com.eventlens.simulation;

import com.eventlens.model.GameEventRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Mutable game view plus the rules for how each event type changes it. Used for the player's app,
 * for the backend's authoritative state, and for the intended state the app should be showing.
 */
final class PlayerView {
    String phase = "LOBBY";
    Integer round;
    String activeTurnId;
    String activeParticipantId;
    String shownResultTurnId;
    final TreeMap<String, Integer> scores = new TreeMap<>();
    boolean audioPublishing;
    final List<String> chat = new ArrayList<>();

    /** Applies one non-chat event. Chat placement depends on the client, so callers handle it. */
    void apply(GameEventRequest e) {
        switch (e.type()) {
            case SESSION_CREATED, ROOM_CREATED -> phase = "LOBBY";
            case LOBBY_JOINED -> {
                phase = "LOBBY";
                if (e.participantId() != null) {
                    scores.putIfAbsent(e.participantId(), 0);
                }
            }
            case GAME_STARTED, ROUND_STARTED -> {
                phase = "GAMEPLAY";
                if (e.roundNumber() != null) {
                    round = e.roundNumber();
                }
                shownResultTurnId = null;
            }
            case TURN_ASSIGNED, TURN_STARTED -> {
                activeTurnId = e.turnId();
                activeParticipantId = e.participantId();
                shownResultTurnId = null;
            }
            case BUZZ_IN -> activeParticipantId = e.participantId();
            case ANSWER_VALIDATED -> shownResultTurnId = e.turnId();
            case SCORE_UPDATED -> scores.merge(e.participantId(), points(e), Integer::sum);
            case ROUND_ENDED, ROUND_LEADERBOARD_SHOWN -> phase = "ROUND_LEADERBOARD";
            case ROUND_LEADERBOARD_CLOSED -> phase = "GAMEPLAY";
            case GAME_ENDED, SESSION_ENDED -> {
                phase = "ENDED";
                if (e.roundNumber() != null) {
                    round = e.roundNumber();
                }
                audioPublishing = false;
            }
            case AUDIO_STARTED, PARTICIPANT_PUBLISHED -> audioPublishing = true;
            case AUDIO_STOPPED -> audioPublishing = false;
            // The app's own local state, reported or acted on without the backend.
            case APP_FOREGROUNDED, SCREEN_SNAPSHOT -> {
                if (e.screen() != null) {
                    phase = e.screen();
                }
            }
            case CLIENT_MODERATOR_SNAPSHOT -> {
                Object turn = e.payload() == null ? null : e.payload().get("moderatorTurnId");
                if (turn != null) {
                    activeTurnId = turn.toString();
                }
            }
            default -> {
            }
        }
    }

    static int points(GameEventRequest e) {
        Object points = e.payload() == null ? null : e.payload().get("points");
        return points instanceof Number n ? n.intValue() : 0;
    }

    void replaceWith(GameView view) {
        phase = view.phase();
        round = view.round();
        activeTurnId = view.activeTurnId();
        activeParticipantId = view.activeParticipantId();
        shownResultTurnId = view.shownResultTurnId();
        scores.clear();
        scores.putAll(view.scores());
        audioPublishing = view.audioPublishing();
        chat.clear();
        chat.addAll(view.chat());
    }

    GameView snapshot() {
        return new GameView(phase, round, activeTurnId, activeParticipantId, shownResultTurnId,
                Map.copyOf(scores), audioPublishing, List.copyOf(chat));
    }
}
