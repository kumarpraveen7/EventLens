package com.eventlens.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The provenance door on the ingest API.
 *
 * @param enforce           when true, each event is judged by the credentials it arrives with (the
 *                          X-EventLens-Key header), and an event whose own claims don't match them is
 *                          refused: a player's app can't send events claiming to come from the game
 *                          server or AWS. When false (the default), an event's claims are taken at
 *                          face value; the provenance guard still checks every diagnosis and repair.
 * @param serverKey         the game server's key. Set it through an environment variable, never in
 *                          the repository.
 * @param infrastructureKey the key AWS-side reporters (EventBridge, the SQS consumer, the DLQ
 *                          reprocessor, IVS) send with. Same rule.
 * @param playerTokenSecret the secret the game server signs each player's per-room token with
 *                          (see ProvenanceDoor#playerToken). When set and enforcing, a player's app
 *                          must send its token, and the player it names is who sent the event. When
 *                          not set, players' apps can't be told apart, so their reports all count as
 *                          a single reporter. Same rule as the keys: environment only.
 */
@ConfigurationProperties(prefix = "eventlens.provenance")
public record ProvenanceProperties(boolean enforce, String serverKey, String infrastructureKey, String playerTokenSecret) {
}
