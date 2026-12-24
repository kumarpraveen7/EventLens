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
 */
@ConfigurationProperties(prefix = "eventlens.provenance")
public record ProvenanceProperties(boolean enforce, String serverKey, String infrastructureKey) {
}
