package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.ProvenanceProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * What the defence costs in time: the door per event, ingest with provenance tracking, and the
 * gate's decision per incident, with no record, a direct record and a record behind
 * {@link SystemOfRecord#bounded}. Timing depends on the machine, so this runs only when asked:
 *
 * <pre>EVENTLENS_BENCH=1 mvn test -Dtest=OverheadBenchmarkTest</pre>
 *
 * Writes target/overhead.md. The record here answers from memory; a real database adds its own
 * round trip, which dominates.
 */
@EnabledIfEnvironmentVariable(named = "EVENTLENS_BENCH", matches = ".+")
class OverheadBenchmarkTest {
    private static final int ROUNDS = 7, WARMUP = 3;

    @Test
    void measure() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        EventLensProperties properties = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        long events = incidents.stream().mapToLong(si -> si.session().events().size()).sum();

        // The door, enforcing keys and player tokens.
        String secret = "bench-secret";
        ProvenanceDoor door = new ProvenanceDoor(new ProvenanceProperties(true, "server-key", "aws-key", secret));
        List<Object[]> requests = new ArrayList<>();
        for (SimulatedIncident si : incidents) {
            for (GameEventRequest e : si.session().events()) {
                Reporter r = Reporter.impliedBy(e);
                String key = r == Reporter.SERVER ? "server-key" : r == Reporter.INFRASTRUCTURE ? "aws-key" : null;
                String token = r == Reporter.APP && e.participantId() != null ? ProvenanceDoor.playerToken(secret, e.roomId(), e.participantId()) : null;
                requests.add(new Object[]{e, key, token});
            }
        }
        double[] doorNs = new double[ROUNDS];
        for (int round = -WARMUP; round < ROUNDS; round++) {
            long t0 = System.nanoTime();
            int refused = 0;
            for (Object[] q : requests) {
                try {
                    door.admit((GameEventRequest) q[0], (String) q[1], (String) q[2]);
                } catch (ProvenanceDoor.Refused e) {
                    refused++;
                }
            }
            if (round >= 0) doorNs[round] = (System.nanoTime() - t0) / (double) requests.size();
        }

        // Ingest (detection and provenance tracking), then one gate decision per incident.
        Function<SimulatedIncident, SystemOfRecord> none = si -> SystemOfRecord.NONE;
        Function<SimulatedIncident, SystemOfRecord> direct = si -> TelemetryLossEvaluation.recordOf(si.session().events(), java.util.Set.of());
        Function<SimulatedIncident, SystemOfRecord> bounded = si -> SystemOfRecord.bounded(direct.apply(si), Duration.ofSeconds(2), 32,
                Clock.systemUTC());
        StringBuilder sb = new StringBuilder("Machine: " + Runtime.getRuntime().availableProcessors() + " CPUs, Java "
                + System.getProperty("java.version") + ". Workload: the 300 genuine incidents (seed 42), " + events + " events. Median of "
                + ROUNDS + " rounds after " + WARMUP + " warm-up rounds. Indicative only: one machine, in-memory record.\n\n");
        sb.append("| Step | Cost |\n|---|---|\n");
        sb.append("| Door (key or player token checked, per event) | ").append(us(median(doorNs))).append(" per event |\n");

        String[] names = {"no record", "record, direct", "record behind SystemOfRecord.bounded"};
        List<Function<SimulatedIncident, SystemOfRecord>> records = List.of(none, direct, bounded);
        EvidenceGate gate = new EvidenceGate();
        RecoveryPlanner planner = new RecoveryPlanner();
        for (int v = 0; v < records.size(); v++) {
            double[] ingestNs = new double[ROUNDS];
            List<Long> decisionNs = new ArrayList<>();
            long findingsTotal = 0;
            for (int round = -WARMUP; round < ROUNDS; round++) {
                long ingestTotal = 0;
                for (SimulatedIncident si : incidents) {
                    List<GameEventRequest> evs = si.session().events();
                    List<Instant> arrivals = EvaluationRunner.arrivalTimes(si.session());
                    SystemOfRecord record = records.get(v).apply(si);
                    EventDropDetector detector = new EventDropDetector(properties, new SuggestionCatalog(), new ScriptedClock(arrivals), 0,
                            RetentionProperties.DEFAULT, room -> record);
                    List<EventFinding> findings = new ArrayList<>();
                    long t0 = System.nanoTime();
                    for (GameEventRequest e : evs) {
                        findings.addAll(detector.ingest(e, Reporter.impliedBy(e), null));
                    }
                    ingestTotal += System.nanoTime() - t0;
                    String room = evs.get(0).streamId();
                    long t1 = System.nanoTime();
                    List<FindingProvenance> provenance = detector.provenanceFor(room);
                    gate.decide(planner.planFor(findings), provenance);
                    long took = System.nanoTime() - t1;
                    if (round >= 0) {
                        decisionNs.add(took);
                        findingsTotal += findings.size();
                    }
                }
                if (round >= 0) ingestNs[round] = ingestTotal / (double) events;
            }
            long[] sorted = decisionNs.stream().mapToLong(Long::longValue).sorted().toArray();
            if (v == 0) {
                sb.append("| Ingest: detection and provenance tracking (per event) | ").append(us(median(ingestNs)))
                        .append(" per event, about ").append(Math.round(1e9 / median(ingestNs) / 1000)).append("k events/s on one thread |\n");
            }
            sb.append("| Decision for one incident: provenance resolved and every repair decided, ").append(names[v]).append(" | p50 ")
                    .append(us(pct(sorted, 0.50))).append(", p95 ").append(us(pct(sorted, 0.95))).append(", p99 ").append(us(pct(sorted, 0.99)))
                    .append(", max ").append(us(sorted[sorted.length - 1])).append(" (").append(String.format("%.1f", findingsTotal / (double) sorted.length))
                    .append(" findings per incident) |\n");
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "overhead.md"), sb.toString());
        System.out.println(sb);
    }

    private static double median(double[] xs) {
        double[] s = xs.clone();
        Arrays.sort(s);
        return s[s.length / 2];
    }

    private static long pct(long[] sorted, double q) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(q * sorted.length) - 1)];
    }

    private static String us(double ns) {
        double us = ns / 1000;
        return us < 10 ? String.format("%.1f µs", us) : us < 1000 ? String.format("%.0f µs", us) : String.format("%.1f ms", us / 1000);
    }
}
