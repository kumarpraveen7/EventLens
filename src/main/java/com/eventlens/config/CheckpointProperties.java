package com.eventlens.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param deadlineMs how long an event may sit at one lifecycle stage (say, in SQS) before the missing
 *                   next stage is reported as a drop. 0 (the default) reports it the moment the stage
 *                   arrives without the next one, which suits telemetry sent once a message's journey
 *                   is complete. Telemetry reported hop by hop as the message moves needs a positive
 *                   deadline, or every message in flight is reported as dropped.
 */
@ConfigurationProperties(prefix = "eventlens.checkpoint")
public record CheckpointProperties(long deadlineMs) {
}
