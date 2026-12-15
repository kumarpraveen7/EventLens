package com.eventlens.api;

import com.eventlens.detection.EventDropDetector;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisService;
import com.eventlens.diagnosis.Incident;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.IngestResponse;
import com.eventlens.model.StreamAnalysis;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryPlanner;
import jakarta.validation.Valid;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

@Validated
@RestController
@RequestMapping("/api")
public class EventIngestController {
    private final EventDropDetector detector;
    private final RecoveryPlanner recoveryPlanner;
    private final DiagnosisService diagnosisService;

    public EventIngestController(EventDropDetector detector, RecoveryPlanner recoveryPlanner,
                                 DiagnosisService diagnosisService) {
        this.detector = detector;
        this.recoveryPlanner = recoveryPlanner;
        this.diagnosisService = diagnosisService;
    }

    @PostMapping("/events")
    public IngestResponse ingest(@Valid @RequestBody GameEventRequest request) {
        List<EventFinding> findings = detector.ingest(request);
        return new IngestResponse(request.streamId(), 1, findings);
    }

    @PostMapping("/events/batch")
    public IngestResponse ingestBatch(@Valid @RequestBody List<@Valid GameEventRequest> requests) {
        List<EventFinding> findings = new ArrayList<>();
        String streamId = requests.isEmpty() ? "unknown" : requests.get(0).streamId();
        for (GameEventRequest request : requests) {
            findings.addAll(detector.ingest(request));
        }
        return new IngestResponse(streamId, requests.size(), findings);
    }

    @GetMapping("/streams")
    public List<StreamAnalysis> streams() {
        return detector.allAnalyses();
    }

    @GetMapping("/streams/{streamId}/analysis")
    public StreamAnalysis streamAnalysis(@PathVariable String streamId) {
        return detector.analysisFor(streamId);
    }

    /** The repair each of the stream's recent findings calls for, most recent first. */
    @GetMapping("/streams/{streamId}/recovery-plan")
    public List<RecoveryAction> recoveryPlan(@PathVariable String streamId) {
        return recoveryPlanner.planFor(detector.analysisFor(streamId).recentFindings());
    }

    /**
     * Root cause behind the stream's recent findings, explained, with the findings it relied on
     * (evidence ids F1, F2, ... index the findings ordered by detection time).
     */
    @GetMapping("/streams/{streamId}/diagnosis")
    public Diagnosis diagnosis(@PathVariable String streamId) {
        return diagnosisService.diagnose(new Incident(streamId, detector.analysisFor(streamId).recentFindings()));
    }
}
