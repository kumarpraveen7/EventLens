package com.eventlens.diagnosis;

/** Names the root cause behind an incident and explains it. */
public interface Diagnoser {
    Diagnosis diagnose(Incident incident);
}
