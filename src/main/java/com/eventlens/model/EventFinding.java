package com.eventlens.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * @param details structured context for the finding, so recovery (and any later diagnosis) can act
 *                on it without parsing {@code reason}. For example MISSING_BACKEND_RESPONSE carries
 *                {@code unresolvedTurnIds}; STALE_TURN_RESULT carries {@code reportedTurnId} and
 *                {@code activeTurnId}. Empty when there is nothing beyond the other fields.
 */
public record EventFinding(
        DropClassification classification,
        EventSeverity severity,
        String streamId,
        String eventId,
        long sequence,
        List<Long> missingSequences,
        String reason,
        String suggestedFix,
        Instant detectedAt,
        Map<String, Object> details
) {
}
