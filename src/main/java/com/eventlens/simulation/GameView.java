package com.eventlens.simulation;

import java.util.List;
import java.util.Map;

/**
 * What a player's app shows: the part of the room's state a player can actually see. Recovery is
 * judged by whether this matches what the player should be seeing.
 *
 * @param phase               LOBBY, GAMEPLAY, ROUND_LEADERBOARD or ENDED
 * @param round               current round number
 * @param activeTurnId        whose turn the app thinks it is
 * @param activeParticipantId who the app thinks holds the mic
 * @param shownResultTurnId   the turn whose result dialog is on screen, or null
 * @param scores              score per participant
 * @param audioPublishing     whether audio is still being published
 * @param chat                chat message ids in display order
 */
public record GameView(
        String phase,
        Integer round,
        String activeTurnId,
        String activeParticipantId,
        String shownResultTurnId,
        Map<String, Integer> scores,
        boolean audioPublishing,
        List<String> chat
) {
}
