package com.eventlens.simulation;

import com.eventlens.model.GameEventRequest;

import java.util.List;

/**
 * A fault-free, chronologically ordered event stream for one simulated Antakshari game room,
 * as it would look if nothing ever dropped, duplicated, or drifted.
 */
public record CleanSession(String streamId, List<GameEventRequest> events) {
}
