package com.eventlens.provenance;

import com.eventlens.config.ProvenanceProperties;
import com.eventlens.model.GameEventRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Decides who actually sent an event, from the credentials it arrived with, and refuses it if its own
 * claims say otherwise. A request without a recognised key comes from a player's app.
 */
@Component
public class ProvenanceDoor {
    public static final String KEY_HEADER = "X-EventLens-Key";

    private final ProvenanceProperties properties;

    public ProvenanceDoor(ProvenanceProperties properties) {
        this.properties = properties;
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
     * @param key the request's {@value #KEY_HEADER} header, or null
     * @return the channel the event arrived on
     * @throws Refused if enforcing and the event claims to come from someone its key doesn't belong to
     */
    public Reporter admit(GameEventRequest event, String key) {
        if (!properties.enforce()) {
            return Reporter.impliedBy(event);
        }
        Reporter channel = matches(key, properties.serverKey()) ? Reporter.SERVER
                : matches(key, properties.infrastructureKey()) ? Reporter.INFRASTRUCTURE
                : Reporter.APP;
        if (!Reporter.consistent(event, channel)) {
            throw new Refused(event.eventId(), "Event %s claims to come from %s (source %s, stage %s) but was sent with %s credentials."
                    .formatted(event.eventId(), describe(Reporter.impliedBy(event)), event.source(), event.stage(), describe(channel)));
        }
        return channel;
    }

    public boolean enforcing() {
        return properties.enforce();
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
