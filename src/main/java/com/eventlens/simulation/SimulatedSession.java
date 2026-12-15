package com.eventlens.simulation;

import com.eventlens.model.GameEventRequest;

import java.util.List;

/**
 * A clean session after exactly one fault has been injected, plus the ground-truth label(s)
 * for what was injected. In practice {@link #faults()} holds a single entry — each simulated
 * session is deliberately kept to one injected fault so failure modes can be scored in
 * isolation without one fault's side effects muddying another's precision/recall.
 */
public record SimulatedSession(
        String streamId,
        List<GameEventRequest> events,
        List<InjectedFault> faults
) {
}
