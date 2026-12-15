package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import com.eventlens.simulation.RecoverySimulation.Outcome;
import com.eventlens.simulation.RecoverySimulation.Policy;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recovery outcomes per failure mode and policy, over the 12 modes that change what a player sees.
 * Per session: did the player's app end up showing the right state, how long did it show the wrong
 * state, and how many recovery messages did the backend send.
 */
public final class RecoveryReport {

    public static final Set<DropClassification> PLAYER_VISIBLE = EnumSet.of(
            DropClassification.SEQUENCE_GAP, DropClassification.DUPLICATE_EVENT, DropClassification.OUT_OF_ORDER_EVENT,
            DropClassification.LATE_EVENT, DropClassification.MISSING_BACKEND_RESPONSE, DropClassification.STALE_TURN_RESULT,
            DropClassification.MODERATOR_STATE_DRIFT, DropClassification.STALE_CLIENT_SCREEN,
            DropClassification.ROUND_DIALOG_OVERLAP, DropClassification.AUDIO_LEAK_AFTER_GAME_END,
            DropClassification.CHAT_ORDER_DRIFT, DropClassification.GUEST_PARTICIPATION_BYPASS);

    public static final class Cell {
        private final List<Outcome> outcomes = new ArrayList<>();

        public int sessions() {
            return outcomes.size();
        }

        /** Sessions in which the player saw wrong state at any point, or was still seeing it at the end. */
        public int playerAffected() {
            return (int) outcomes.stream().filter(o -> o.inconsistentMs() > 0 || !o.consistentAtEnd()).count();
        }

        public double endsCorrectShare() {
            return outcomes.isEmpty() ? Double.NaN
                    : outcomes.stream().filter(Outcome::consistentAtEnd).count() / (double) outcomes.size();
        }

        /** Mean seconds per session that the player's app showed the wrong state. */
        public double meanWrongStateSeconds() {
            return outcomes.stream().mapToLong(Outcome::inconsistentMs).average().orElse(Double.NaN) / 1000.0;
        }

        public double recoveryMessagesPerSession() {
            return outcomes.stream().mapToInt(Outcome::recoveryMessages).average().orElse(Double.NaN);
        }

        public double replayedEventsPerSession() {
            return outcomes.stream().mapToInt(Outcome::replayedEvents).average().orElse(Double.NaN);
        }
    }

    private final Map<DropClassification, Map<Policy, Cell>> cells = new EnumMap<>(DropClassification.class);
    private final Map<Policy, Cell> overall = new EnumMap<>(Policy.class);

    void add(DropClassification injected, Policy policy, Outcome outcome) {
        if (!PLAYER_VISIBLE.contains(injected)) {
            return;
        }
        cells.computeIfAbsent(injected, k -> new EnumMap<>(Policy.class)).computeIfAbsent(policy, k -> new Cell()).outcomes.add(outcome);
        overall.computeIfAbsent(policy, k -> new Cell()).outcomes.add(outcome);
    }

    public Cell cell(DropClassification injected, Policy policy) {
        return cells.getOrDefault(injected, Map.of()).getOrDefault(policy, new Cell());
    }

    public Cell overall(Policy policy) {
        return overall.getOrDefault(policy, new Cell());
    }

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("| Failure mode | Sessions | Player affected | Ends correct: none / snapshot / targeted ")
                .append("| Wrong-state s/session: none / snapshot / targeted | Messages/session: snapshot / targeted |\n");
        sb.append("|---|---|---|---|---|---|\n");
        for (DropClassification c : DropClassification.values()) {
            if (!cells.containsKey(c)) continue;
            row(sb, c.name(), c);
        }
        row(sb, "**All player-visible modes**", null);
        return sb.toString();
    }

    private void row(StringBuilder sb, String label, DropClassification c) {
        Cell none = c == null ? overall(Policy.NO_RECOVERY) : cell(c, Policy.NO_RECOVERY);
        Cell snap = c == null ? overall(Policy.SNAPSHOT_RESYNC) : cell(c, Policy.SNAPSHOT_RESYNC);
        Cell targ = c == null ? overall(Policy.TARGETED) : cell(c, Policy.TARGETED);
        sb.append("| ").append(label).append(" | ").append(none.sessions())
                .append(" | ").append(pct(none.playerAffected() / (double) none.sessions()))
                .append(" | ").append(pct(none.endsCorrectShare())).append(" / ").append(pct(snap.endsCorrectShare()))
                .append(" / ").append(pct(targ.endsCorrectShare()))
                .append(" | ").append(secs(none.meanWrongStateSeconds())).append(" / ").append(secs(snap.meanWrongStateSeconds()))
                .append(" / ").append(secs(targ.meanWrongStateSeconds()))
                .append(" | ").append(num(snap.recoveryMessagesPerSession())).append(" / ").append(num(targ.recoveryMessagesPerSession()))
                .append(" |\n");
    }

    public String toCsv() {
        StringBuilder sb = new StringBuilder("failure_mode,policy,sessions,player_affected,ends_correct_share,"
                + "mean_wrong_state_s,recovery_messages_per_session,replayed_events_per_session\n");
        for (DropClassification c : DropClassification.values()) {
            if (!cells.containsKey(c)) continue;
            for (Policy p : Policy.values()) {
                csvRow(sb, c.name(), p, cell(c, p));
            }
        }
        for (Policy p : Policy.values()) {
            csvRow(sb, "ALL_PLAYER_VISIBLE", p, overall(p));
        }
        return sb.toString();
    }

    private static void csvRow(StringBuilder sb, String mode, Policy p, Cell cell) {
        sb.append(mode).append(',').append(p).append(',').append(cell.sessions()).append(',').append(cell.playerAffected())
                .append(',').append("%.3f".formatted(cell.endsCorrectShare()))
                .append(',').append("%.2f".formatted(cell.meanWrongStateSeconds()))
                .append(',').append("%.2f".formatted(cell.recoveryMessagesPerSession()))
                .append(',').append("%.2f".formatted(cell.replayedEventsPerSession())).append('\n');
    }

    private static String pct(double v) {
        return Double.isNaN(v) ? "" : "%.0f%%".formatted(v * 100);
    }

    private static String secs(double v) {
        return Double.isNaN(v) ? "" : "%.1f".formatted(v);
    }

    private static String num(double v) {
        return Double.isNaN(v) ? "" : "%.1f".formatted(v);
    }
}
