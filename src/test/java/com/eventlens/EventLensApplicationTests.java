package com.eventlens;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.PendingGapSweeper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the Spring wiring: config binding (incl. reorder-window-ms) and the scheduled gap sweeper. */
@SpringBootTest
class EventLensApplicationTests {

    @Autowired
    private EventLensProperties properties;

    @Autowired
    private PendingGapSweeper sweeper;

    @Test
    void contextLoadsWithReorderWindowConfig() {
        assertThat(properties.reorderWindowMs()).isEqualTo(0);
        assertThat(properties.lateEventThresholdMs()).isEqualTo(2500);
        sweeper.sweep();
    }
}
