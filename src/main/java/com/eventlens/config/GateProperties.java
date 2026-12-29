package com.eventlens.config;

import com.eventlens.provenance.EvidenceGate;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The evidence gate on /recovery-plan and /repair-decisions.
 *
 * <p>The live app always uses the default policy: an effect counts as absent only when a current
 * system of record confirms it. No record is connected yet, so every re-scoring is escalated to a
 * person with the reason {@code NO_SYSTEM_OF_RECORD}. The weaker telemetry-absence policy and the
 * two-player rule are only for reproducing earlier results and are not available here.
 *
 * @param maxRecordAnswerAgeMs oldest record answer accepted as proof of absence. 0 or unset means 5000
 * @param maxClockSkewMs       how far in the future a record answer may be dated. 0 or unset means 1000
 */
@ConfigurationProperties(prefix = "eventlens.gate")
public record GateProperties(long maxRecordAnswerAgeMs, long maxClockSkewMs) {
    public static final GateProperties DEFAULT = new GateProperties(0, 0);

    public EvidenceGate.Settings settings() {
        return new EvidenceGate.Settings(EvidenceGate.Settings.DEFAULT.minIndependentApps(), EvidenceGate.Proof.FRESH_RECORD,
                maxRecordAnswerAgeMs > 0 ? Duration.ofMillis(maxRecordAnswerAgeMs) : EvidenceGate.Settings.DEFAULT.maxRecordAnswerAge(),
                maxClockSkewMs > 0 ? Duration.ofMillis(maxClockSkewMs) : EvidenceGate.Settings.DEFAULT.maxClockSkew());
    }
}
