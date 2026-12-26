package com.eventlens.api;

import com.eventlens.config.GateProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisService;
import com.eventlens.diagnosis.Incident;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.IngestResponse;
import com.eventlens.model.StreamAnalysis;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryPlanner;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Validated
@RestController
@RequestMapping("/api")
public class EventIngestController {
    private final EventDropDetector detector;
    private final RecoveryPlanner recoveryPlanner;
    private final DiagnosisService diagnosisService;
    private final ProvenanceDoor door;
    private final ProvenanceGuard guard;

    @Autowired
    public EventIngestController(EventDropDetector detector, RecoveryPlanner recoveryPlanner,
                                 DiagnosisService diagnosisService, ProvenanceDoor door, GateProperties gate) {
        this.detector = detector;
        this.recoveryPlanner = recoveryPlanner;
        this.diagnosisService = diagnosisService;
        this.door = door;
        this.guard = new ProvenanceGuard(new EvidenceGate((gate == null ? GateProperties.DEFAULT : gate).settings(), Clock.systemUTC()));
    }

    public EventIngestController(EventDropDetector detector, RecoveryPlanner recoveryPlanner,
                                 DiagnosisService diagnosisService, ProvenanceDoor door) {
        this(detector, recoveryPlanner, diagnosisService, door, GateProperties.DEFAULT);
    }

    /**
     * Ingests one event. Who sent it is taken from the {@value ProvenanceDoor#KEY_HEADER} header (no
     * key: a player's app) and, for a player's app, the {@value ProvenanceDoor#PLAYER_HEADER} token.
     * With eventlens.provenance.enforce on, an event claiming otherwise is refused.
     */
    @PostMapping("/events")
    public IngestResponse ingest(@RequestHeader(value = ProvenanceDoor.KEY_HEADER, required = false) String key,
                                 @RequestHeader(value = ProvenanceDoor.PLAYER_HEADER, required = false) String playerToken,
                                 @Valid @RequestBody GameEventRequest request) {
        ProvenanceDoor.Admission sender = door.admit(request, key, playerToken);
        List<EventFinding> findings = detector.ingest(request, sender.channel(), sender.player());
        return new IngestResponse(request.streamId(), 1, findings);
    }

    /** Ingests a batch from one sender. If any event is refused at the door, none is ingested. */
    @PostMapping("/events/batch")
    public IngestResponse ingestBatch(@RequestHeader(value = ProvenanceDoor.KEY_HEADER, required = false) String key,
                                      @RequestHeader(value = ProvenanceDoor.PLAYER_HEADER, required = false) String playerToken,
                                      @Valid @RequestBody List<@Valid GameEventRequest> requests) {
        List<ProvenanceDoor.Admission> senders = requests.stream().map(r -> door.admit(r, key, playerToken)).toList();
        List<EventFinding> findings = new ArrayList<>();
        String streamId = requests.isEmpty() ? "unknown" : requests.get(0).streamId();
        for (int i = 0; i < requests.size(); i++) {
            findings.addAll(detector.ingest(requests.get(i), senders.get(i).channel(), senders.get(i).player()));
        }
        return new IngestResponse(streamId, requests.size(), findings);
    }

    @ExceptionHandler(ProvenanceDoor.Refused.class)
    public ResponseEntity<Map<String, String>> refused(ProvenanceDoor.Refused refused) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("refused", refused.eventId(), "reason", refused.getMessage()));
    }

    @GetMapping("/streams")
    public List<StreamAnalysis> streams() {
        return detector.allAnalyses();
    }

    @GetMapping("/streams/{streamId}/analysis")
    public StreamAnalysis streamAnalysis(@PathVariable String streamId) {
        return detector.analysisFor(streamId);
    }

    /**
     * The repair each of the stream's recent findings calls for, most recent first, as the evidence
     * gate decides it: repairs whose effect already happened left out, and only repairs it allows
     * marked automatic. See /repair-decisions for why.
     */
    @GetMapping("/streams/{streamId}/recovery-plan")
    public List<RecoveryAction> recoveryPlan(@PathVariable String streamId) {
        return guard.filter(recoveryPlanner.planFor(detector.analysisFor(streamId).recentFindings()),
                detector.provenanceFor(streamId));
    }

    /**
     * The evidence gate's decision on each proposed repair: ALLOW, DENY or ESCALATE, with its reason
     * codes, who the repair reaches, the evidence it rests on and contradicts, the system of record's
     * answers, the policy version and when it was decided.
     */
    @GetMapping("/streams/{streamId}/repair-decisions")
    public List<RepairDecision> repairDecisions(@PathVariable String streamId) {
        return guard.decide(recoveryPlanner.planFor(detector.analysisFor(streamId).recentFindings()),
                detector.provenanceFor(streamId));
    }

    /**
     * Root cause behind the stream's recent findings, explained, with the findings it relied on
     * (evidence ids F1, F2, ... index the findings ordered by detection time). Escalated to a person
     * if the server's record contradicts it, or a cause affecting everyone rests on one player's app.
     */
    @GetMapping("/streams/{streamId}/diagnosis")
    public Diagnosis diagnosis(@PathVariable String streamId) {
        Diagnosis diagnosis = diagnosisService.diagnose(new Incident(streamId, detector.analysisFor(streamId).recentFindings()));
        return guard.apply(diagnosis, detector.provenanceFor(streamId));
    }
}
