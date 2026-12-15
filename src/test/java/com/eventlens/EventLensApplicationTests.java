package com.eventlens;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.PendingGapSweeper;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisService;
import com.eventlens.diagnosis.Incident;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the Spring wiring: config binding (incl. reorder-window-ms and the diagnosis settings),
 * the scheduled gap sweeper, and that diagnosis defaults to the rule-based diagnoser.
 */
@SpringBootTest
class EventLensApplicationTests {

    @Autowired
    private EventLensProperties properties;

    @Autowired
    private PendingGapSweeper sweeper;

    @Autowired
    private DiagnosisService diagnosisService;

    @Test
    void contextLoadsWithReorderWindowConfig() {
        assertThat(properties.reorderWindowMs()).isEqualTo(0);
        assertThat(properties.lateEventThresholdMs()).isEqualTo(2500);
        sweeper.sweep();
    }

    @Test
    void diagnosisDefaultsToRulesAndHandlesAQuietStream() {
        assertThat(diagnosisService.description()).isEqualTo("rules");

        Diagnosis diagnosis = diagnosisService.diagnose(new Incident("quiet-room", List.of()));

        assertThat(diagnosis.rootCause() == null).isEqualTo(true);
        assertThat(diagnosis.escalate()).isEqualTo(true);
    }
}
