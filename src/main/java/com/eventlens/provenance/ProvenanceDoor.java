package com.eventlens.provenance;

import com.eventlens.config.ProvenanceProperties;
import com.eventlens.model.GameEventRequest;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Decides who actually sent an event, from the credentials it arrived with, and refuses it if its own
 * claims say otherwise.
 *
 * <ul>
 *   <li><b>Which reporter:</b> the {@value #KEY_HEADER} header carries the game server's key or AWS's
 *       key; a request with neither comes from a player's app.</li>
 *   <li><b>Which player:</b> a player's app sends the {@value #PLAYER_HEADER} token the game server
 *       issued it for this room ({@link #playerToken}). The player it names is who sent the event,
 *       whatever participant id the event itself carries, and an event claiming to be a different
 *       player is refused. Corroboration counts these players, so one cheater can't pose as two.</li>
 * </ul>
 *
 * <p>With the door off, every claim is taken at face value, the participant id included.
 */
@Component
public class ProvenanceDoor {
    public static final String KEY_HEADER = "X-EventLens-Key";
    public static final String PLAYER_HEADER = "X-EventLens-Player";

    private final ProvenanceProperties properties;

    public ProvenanceDoor(ProvenanceProperties properties) {
        this.properties = properties;
    }

    /**
     * Who sent an event.
     *
     * @param channel the reporter its credentials belong to
     * @param player  for a player's app, the authenticated player; null when the app wasn't
     *                identified (such reports all count as a single reporter for corroboration)
     */
    public record Admission(Reporter channel, String player) {
    }

    /** An event its credentials don't allow it to claim. */
    public static final class Refused extends RuntimeException {
        private final String eventId;

        Refused(String eventId, String reason) {
            super(reason);
            this.eventId = eventId;
        }

        public String eventId() {
            return eventId;
        }
    }

    /**
     * @param key         the request's {@value #KEY_HEADER} header, or null
     * @param playerToken the request's {@value #PLAYER_HEADER} header, or null
     * @throws Refused if enforcing and the event claims to come from a reporter or player its
     *                 credentials don't belong to, or a player's app sent no valid token while
     *                 player tokens are configured
     */
    public Admission admit(GameEventRequest event, String key, String playerToken) {
        if (!properties.enforce()) {
            Reporter claimed = Reporter.impliedBy(event);
            return new Admission(claimed, claimed == Reporter.APP ? event.participantId() : null);
        }
        Reporter channel = matches(key, properties.serverKey()) ? Reporter.SERVER
                : matches(key, properties.infrastructureKey()) ? Reporter.INFRASTRUCTURE
                : Reporter.APP;
        String player = null;
        if (channel == Reporter.APP && hasPlayerTokens()) {
            player = verify(playerToken, event);
            if (player == null) {
                throw new Refused(event.eventId(), "Event %s comes from a player's app without a valid player token for room %s."
                        .formatted(event.eventId(), event.roomId()));
            }
        }
        String refusal = check(event, channel, player);
        if (refusal != null) {
            throw new Refused(event.eventId(), refusal);
        }
        return new Admission(channel, player);
    }

    /**
     * Why an event can't be admitted from this sender, or null if it can. Shared with the
     * evaluation, which models the same door without tokens.
     *
     * @param player the authenticated player for a player's app, or null if not identified
     */
    public static String check(GameEventRequest event, Reporter channel, String player) {
        if (!Reporter.consistent(event, channel)) {
            return "Event %s claims to come from %s (source %s, stage %s) but was sent with %s credentials."
                    .formatted(event.eventId(), describe(Reporter.impliedBy(event)), event.source(), event.stage(), describe(channel));
        }
        if (channel == Reporter.APP && Reporter.SERVER_ONLY_TYPES.contains(event.type())) {
            return "Event %s is a %s, which only the game server can report, but was sent by a player's app."
                    .formatted(event.eventId(), event.type());
        }
        if (channel == Reporter.APP && player != null && event.participantId() != null && !event.participantId().equals(player)) {
            return "Event %s claims to be from player %s but was sent by player %s."
                    .formatted(event.eventId(), event.participantId(), player);
        }
        return null;
    }

    /**
     * The token the game server gives a player's app for one room: the player's id and an HMAC of
     * the room and player under the shared secret. EventLens only verifies it.
     */
    public static String playerToken(String secret, String roomId, String participantId) {
        return participantId + "." + hmac(secret, roomId + "\n" + participantId);
    }

    public boolean enforcing() {
        return properties.enforce();
    }

    private boolean hasPlayerTokens() {
        return properties.playerTokenSecret() != null && !properties.playerTokenSecret().isBlank();
    }

    /** The player a token names, if it is valid for the event's room; otherwise null. */
    private String verify(String token, GameEventRequest event) {
        if (token == null || event.roomId() == null) {
            return null;
        }
        int dot = token.lastIndexOf('.');
        if (dot <= 0) {
            return null;
        }
        String player = token.substring(0, dot);
        String expected = playerToken(properties.playerTokenSecret(), event.roomId(), player);
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8)) ? player : null;
    }

    private static String hmac(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static boolean matches(String key, String expected) {
        if (key == null || expected == null || expected.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    private static String describe(Reporter reporter) {
        return switch (reporter) {
            case APP -> "a player's app";
            case SERVER -> "the game server";
            case INFRASTRUCTURE -> "AWS";
        };
    }
}
