package com.eventlens.provenance;

import com.eventlens.model.DropClassification;
import com.eventlens.provenance.RepairDecision.Code;
import com.eventlens.provenance.RepairDecision.Outcome;
import com.eventlens.provenance.RepairDecision.Reason;
import com.eventlens.provenance.RepairDecision.Scope;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Evidence-gated remediation: decides, for each proposed repair on its own, whether the evidence
 * behind it is trustworthy enough to run it automatically.
 *
 * <p>Every repair gets one of three outcomes, each with its reasons and the evidence it rests on
 * ({@link RepairDecision}):
 * <ul>
 *   <li><b>DENY</b> when the evidence shows the effect already happened (the server reported the
 *       score, the record holds the event). Parts of a repair that already happened are removed;
 *       if nothing is left, it is denied.</li>
 *   <li><b>ALLOW</b> only on positive grounds, never as "not denied":
 *     <ul>
 *       <li>a repair reaching one player's own app ({@link Scope#CLIENT}) is allowed as planned: a
 *           player can lie about their own phone, but the lie stops there;</li>
 *       <li>a repair reaching others ({@link Scope#ROOM}, {@link Scope#INFRASTRUCTURE}) needs all of:
 *           the plan marks it automatic; the finding's evidence is complete; the server or AWS
 *           reported a main part of it (players agreeing don't corroborate it, however many they
 *           are); and, where repeating the effect would do harm
 *           ({@link #CONFIRM_ABSENCE_BEFORE}), the system of record confirms with a current
 *           watermark that it hasn't happened.</li>
 *     </ul></li>
 *   <li><b>ESCALATE</b> otherwise: missing or incomplete evidence, no corroboration, or a
 *       record that is absent, down, slow, behind or too old to confirm the effect is missing.
 *       Under the default policy an UNKNOWN record answer can never approve such a repair.</li>
 * </ul>
 *
 * <p>A re-scoring of several turns is judged turn by turn: the turns the record confirms unscored
 * can be allowed while the ones it can't confirm are escalated, as two decisions.
 *
 * <p>Assumptions, stated so they can be checked: apps apply events by sequence number, so replaying
 * one twice is harmless; DLQ replays, EventBridge redrives and server reprocessing carry the event's
 * idempotency key, so repeating them is harmless. Re-scoring is the effect whose repeat changes a
 * result, so it is the one the record must confirm absent. A deployment where another repair isn't
 * idempotent should add it to {@link #CONFIRM_ABSENCE_BEFORE}.
 */
public final class EvidenceGate {
    /** Version 2 (29 Dec) dropped the two-player rule: see {@link Settings#TWO_PLAYER_RULE}. */
    public static final String VERSION = "evidence-gate/2";

    /** Repairs whose effect must be confirmed absent before they run: repeating them changes a result. */
    public static final Set<RecoveryActionType> CONFIRM_ABSENCE_BEFORE = EnumSet.of(RecoveryActionType.REQUEST_REEVALUATION);

    /** Repairs whose effect may be repeated harmlessly (see the assumptions above). */
    public static final Set<RecoveryActionType> SAFE_TO_REPEAT = EnumSet.of(RecoveryActionType.REPLAY_EVENTS,
            RecoveryActionType.REPLAY_FROM_DLQ, RecoveryActionType.REDRIVE_EVENTBRIDGE, RecoveryActionType.REPROCESS_EVENT);

    /** What counts as proof that an effect hasn't happened yet. */
    public enum Proof {
        /** Only the system of record, with a watermark covering the primary's history, and recent. The default. */
        FRESH_RECORD,
        /**
         * Also the absence of any report of it in telemetry, when the finding's evidence is complete.
         * Weaker: lost telemetry looks the same. Kept to reproduce the telemetry-only guard and as an
         * ablation; it lets an UNKNOWN record answer through, so it must not be the live default.
         */
        TELEMETRY_ABSENCE
    }

    /**
     * @param minIndependentApps different authenticated players whose agreement corroborates a claim that
     *                           reaches others. {@link #PLAYERS_NEVER_CORROBORATE}, the default: no number
     *                           of them does, so it needs evidence from the server or AWS
     * @param proof              what proves an effect is absent
     * @param maxRecordAnswerAge oldest record answer accepted as proof of absence
     * @param maxClockSkew       how far in the future a record answer may be dated (clocks differ a
     *                           little); later than that, it is not proof
     */
    public record Settings(int minIndependentApps, Proof proof, Duration maxRecordAnswerAge, Duration maxClockSkew) {
        public static final Duration DEFAULT_MAX_AGE = Duration.ofSeconds(5);
        public static final Duration DEFAULT_MAX_CLOCK_SKEW = Duration.ofSeconds(1);
        public static final int PLAYERS_NEVER_CORROBORATE = 0;
        /**
         * The rule until 29 Dec: the same claim from two different players corroborated it. Two colluding
         * accounts could meet it, and no genuine simulated incident ever needed it (docs/forgery.md §6).
         * Kept to reproduce the results published with it; it must not be the live default.
         */
        public static final int TWO_PLAYER_RULE = 2;
        public static final Settings DEFAULT = new Settings(PLAYERS_NEVER_CORROBORATE, Proof.FRESH_RECORD,
                DEFAULT_MAX_AGE, DEFAULT_MAX_CLOCK_SKEW);

        public Settings {
            minIndependentApps = Math.max(PLAYERS_NEVER_CORROBORATE, minIndependentApps);
            proof = proof == null ? Proof.FRESH_RECORD : proof;
            maxRecordAnswerAge = maxRecordAnswerAge == null ? DEFAULT_MAX_AGE : maxRecordAnswerAge;
            maxClockSkew = maxClockSkew == null ? DEFAULT_MAX_CLOCK_SKEW : maxClockSkew;
        }

        public Settings(int minIndependentApps, Proof proof, Duration maxRecordAnswerAge) {
            this(minIndependentApps, proof, maxRecordAnswerAge, null);
        }

        public Settings withProof(Proof p) {
            return new Settings(minIndependentApps, p, maxRecordAnswerAge, maxClockSkew);
        }

        /** Whether this many different authenticated players, with nothing from the server or AWS, corroborate a claim. */
        boolean playersCorroborate(int players) {
            return minIndependentApps != PLAYERS_NEVER_CORROBORATE && players >= minIndependentApps;
        }
    }

    private final Settings settings;
    private final Clock clock;

    public EvidenceGate() {
        this(Settings.DEFAULT, Clock.systemUTC());
    }

    public EvidenceGate(Settings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    public Settings settings() {
        return settings;
    }

    public String policyVersion() {
        return VERSION + " (" + (settings.proof() == Proof.FRESH_RECORD ? "fresh-record" : "telemetry-absence")
                + (settings.minIndependentApps() == Settings.PLAYERS_NEVER_CORROBORATE ? "" : ", k=" + settings.minIndependentApps()) + ")";
    }

    /** Who a repair reaches. */
    public static Scope scopeOf(RecoveryActionType type) {
        return switch (type) {
            case NO_ACTION -> Scope.NONE;
            case PUSH_STATE_SNAPSHOT, STOP_MEDIA, DISCARD_DUPLICATE, RESEQUENCE, RESEQUENCE_CHAT, RETRY_FROM_CLIENT_OUTBOX,
                 RESEND_ACK -> Scope.CLIENT;
            case REQUEST_REEVALUATION, REPLAY_EVENTS, REPROCESS_EVENT -> Scope.ROOM;
            case REPLAY_FROM_DLQ, REDRIVE_EVENTBRIDGE, SCALE_CONSUMER -> Scope.INFRASTRUCTURE;
        };
    }

    /** Decisions for a whole plan, in plan order. A repair may yield two decisions (see the class comment). */
    public List<RepairDecision> decide(List<RecoveryAction> plan, List<FindingProvenance> provenance) {
        Instant now = clock.instant();
        List<RepairDecision> decisions = new ArrayList<>();
        for (RecoveryAction action : plan) {
            decisions.addAll(decide(action, provenance, now));
        }
        return decisions;
    }

    public List<RepairDecision> decide(RecoveryAction action, List<FindingProvenance> provenance) {
        return decide(action, provenance, clock.instant());
    }

    /** The plan as it would run: allowed repairs automatic, escalated ones held for a person, denied ones gone. */
    public static List<RecoveryAction> plan(List<RepairDecision> decisions) {
        return decisions.stream().filter(d -> d.outcome() != Outcome.DENY).map(RepairDecision::action).toList();
    }

    private List<RepairDecision> decide(RecoveryAction action, List<FindingProvenance> provenance, Instant now) {
        Scope scope = scopeOf(action.type());
        List<FindingProvenance> sameEvent = provenance.stream()
                .filter(x -> x.finding().classification() == action.trigger() && x.finding().eventId().equals(action.eventId()))
                .toList();
        // Two findings can name the same event id: a player's app can send an event under an id the server
        // later uses. Take the one that names what this repair touches, so one can't stand in for the other.
        // If several name exactly the same repair, judge it on the one with evidence beyond the players:
        // the repair is the same either way, and a player copying the id mustn't be able to hold it back.
        List<FindingProvenance> same = sameEvent.stream().filter(x -> touchesSame(action, x.finding())).toList();
        FindingProvenance p = same.stream().filter(x -> !x.appOnly()).findFirst()
                .orElse(!same.isEmpty() ? same.get(0) : sameEvent.isEmpty() ? null : sameEvent.get(0));
        Decider d = new Decider(action, p, scope, now);

        if (scope == Scope.NONE) {
            return List.of(d.decision(Outcome.ALLOW, action, List.of(new Reason(Code.NO_EFFECT, "nothing runs"))));
        }
        if (p != null && p.contradicted()) {
            return List.of(d.decision(Outcome.DENY, action, List.of(new Reason(Code.ALREADY_APPLIED, p.contradiction()))));
        }
        RecoveryAction trimmed = p == null ? action : withoutSettledParts(action, p);
        if (trimmed.turnIds().isEmpty() && !action.turnIds().isEmpty()
                || trimmed.sequences().isEmpty() && !action.sequences().isEmpty()) {
            return List.of(d.decision(Outcome.DENY, action,
                    List.of(new Reason(Code.ALREADY_APPLIED, "everything it would repeat has already happened"))));
        }
        List<Reason> partly = trimmed.equals(action) ? List.of()
                : List.of(new Reason(Code.PARTLY_APPLIED, "already done, so left out: " + settledParts(action, p)));

        // What would stop it running on its own, and what supports it.
        List<Reason> blockers = new ArrayList<>();
        List<Reason> basis = new ArrayList<>(partly);
        boolean heldOnPlayersWord = false;
        if (!action.automatic()) {
            blockers.add(new Reason(Code.PLAN_REQUIRES_APPROVAL, action.rationale()));
        }
        if (scope == Scope.CLIENT) {
            basis.add(new Reason(Code.CLIENT_SCOPE, "reaches only the reporting player's own app"));
            return List.of(d.finish(trimmed, basis, blockers, false));
        }
        if (p == null) {
            blockers.add(new Reason(Code.NO_PROVENANCE, "where the finding's evidence came from isn't known"));
            return List.of(d.finish(trimmed, basis, blockers, false));
        }
        if (p.incomplete()) {
            blockers.add(new Reason(Code.INCOMPLETE_EVIDENCE, "some of the evidence was forgotten (memory limit), so who reported it can't be shown"));
            heldOnPlayersWord = true;
        }
        List<FindingProvenance.Evidence> fullClaim = p.claim();
        List<FindingProvenance.Evidence> claim = fullClaim;
        if (trimmed.type() == RecoveryActionType.REQUEST_REEVALUATION && !p.incomplete() && namesTurns(fullClaim)) {
            // The server's report about one turn doesn't corroborate re-scoring another: each turn needs
            // evidence from beyond the players that names it.
            List<String> unbacked = trimmed.turnIds().stream().filter(t -> !backedByOthers(fullClaim, t)).toList();
            if (!unbacked.isEmpty() && unbacked.size() < trimmed.turnIds().size()) {
                List<String> backed = trimmed.turnIds().stream().filter(t -> !unbacked.contains(t)).toList();
                List<RepairDecision> out = new ArrayList<>(decide(withTurns(trimmed, backed, ""), provenance, now));
                List<Reason> held = new ArrayList<>(blockers);
                held.add(new Reason(Code.UNCORROBORATED, "nothing the server or AWS reported names " + unbacked
                        + "; only a player's claim does"));
                out.add(d.finish(withTurns(trimmed, unbacked, ""), basis, held, true));
                return out;
            }
            claim = fullClaim.stream().filter(e -> e.turnId() == null || trimmed.turnIds().contains(e.turnId())).toList();
        }
        Set<Reporter> others = p.incomplete() ? Set.of() : claim.stream().map(FindingProvenance.Evidence::reporter)
                .filter(r -> r != Reporter.APP).collect(Collectors.toCollection(() -> EnumSet.noneOf(Reporter.class)));
        if (!others.isEmpty()) {
            if (others.contains(Reporter.SERVER)) {
                basis.add(new Reason(Code.CORROBORATED_BY_SERVER, "the game server's own reports support it"));
            }
            if (others.contains(Reporter.INFRASTRUCTURE)) {
                basis.add(new Reason(Code.CORROBORATED_BY_INFRASTRUCTURE, "AWS-side reports support it"));
            }
        } else if (!p.incomplete() && trimmed.type() == RecoveryActionType.REQUEST_REEVALUATION) {
            // Re-scoring re-evaluates an answer the server holds, and only the server (or the pipeline that
            // carried the answer) can show it holds one. Players agreeing that a turn was never scored can't.
            blockers.add(new Reason(Code.UNCORROBORATED, "only the server or AWS can show it received an answer to re-score; "
                    + "this rests on claims from " + describe(p.appReporters())));
            heldOnPlayersWord = true;
        } else if (!p.incomplete()) {
            // Only players' claims, or no reporter shown at all: held, unless the two-player rule is on and met.
            Set<String> apps = p.appOnly() ? appsReporting(action.trigger(), provenance) : Set.of();
            if (settings.playersCorroborate(apps.size())) {
                basis.add(new Reason(Code.CORROBORATED_BY_PLAYERS, apps.size() + " different authenticated players report it: " + apps));
            } else {
                blockers.add(new Reason(Code.UNCORROBORATED, "it reaches others but rests only on claims from " + describe(p.appReporters())));
                heldOnPlayersWord = true;
            }
        }

        if (!CONFIRM_ABSENCE_BEFORE.contains(trimmed.type())) {
            if (SAFE_TO_REPEAT.contains(trimmed.type())) {
                basis.add(new Reason(Code.SAFE_TO_REPEAT, "repeating it is harmless (idempotent by sequence or event id)"));
            }
            return List.of(d.finish(trimmed, basis, blockers, heldOnPlayersWord));
        }

        // Re-scoring: each remaining turn needs proof it hasn't been scored.
        List<String> confirmed = new ArrayList<>();
        Map<String, RecordAnswer> unconfirmed = new LinkedHashMap<>();
        for (String turn : trimmed.turnIds()) {
            RecordAnswer asked = p.turnAnswers().get(turn);
            RecordAnswer answer = (asked == null
                    ? RecordAnswer.unknown(RecordAnswer.Unknown.NOT_ASKED, null, null, "the record wasn't asked")
                    : asked).trusted(now, settings.maxRecordAnswerAge(), settings.maxClockSkew());
            d.record(turn, answer);
            if (answer.status() == ApplyStatus.NOT_APPLIED) {
                confirmed.add(turn);
            } else {
                unconfirmed.put(turn, answer);
            }
        }
        if (settings.proof() == Proof.TELEMETRY_ABSENCE) {
            List<Reason> b = new ArrayList<>(basis);
            if (!confirmed.isEmpty()) {
                b.add(new Reason(Code.CONFIRMED_NOT_APPLIED, "the record confirms unscored: " + confirmed));
            }
            if (!unconfirmed.isEmpty()) {
                b.add(new Reason(Code.ABSENT_FROM_TELEMETRY, "no report of a score for " + unconfirmed.keySet()
                        + " (the record couldn't confirm it)"));
            }
            return List.of(d.finish(trimmed, b, blockers, heldOnPlayersWord));
        }
        List<Reason> recordReasons = recordReasons(unconfirmed);
        if (!blockers.isEmpty() || confirmed.isEmpty()) {
            List<Reason> all = new ArrayList<>(blockers);
            all.addAll(recordReasons);
            List<Reason> b = new ArrayList<>(basis);
            if (!confirmed.isEmpty()) {
                b.add(new Reason(Code.CONFIRMED_NOT_APPLIED, "the record confirms unscored: " + confirmed));
            }
            return List.of(d.finish(trimmed, b, all, heldOnPlayersWord));
        }
        List<Reason> allowBasis = new ArrayList<>(basis);
        allowBasis.add(new Reason(Code.CONFIRMED_NOT_APPLIED, "the record confirms unscored: " + confirmed));
        if (unconfirmed.isEmpty()) {
            return List.of(d.finish(trimmed, allowBasis, List.of(), false));
        }
        // Some turns confirmed, some not: two repairs, judged separately.
        RecoveryAction confirmedPart = withTurns(trimmed, confirmed, "");
        RecoveryAction unconfirmedPart = withTurns(trimmed, List.copyOf(unconfirmed.keySet()), "");
        return List.of(d.finish(confirmedPart, allowBasis, List.of(), false),
                d.finish(unconfirmedPart, basis, recordReasons, false));
    }

    /** Whether a finding names the turns and events this repair would touch. */
    private static boolean touchesSame(RecoveryAction action, com.eventlens.model.EventFinding finding) {
        List<Long> missing = finding.missingSequences() == null ? List.of() : finding.missingSequences();
        Object turns = finding.details() == null ? null : finding.details().get("unresolvedTurnIds");
        List<String> named = turns instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
        // A repair can be a trimmed part of its finding's (turns already scored left out), so a subset matches.
        return missing.containsAll(action.sequences()) && named.containsAll(action.turnIds());
    }

    /** Whether any of the claim's evidence says which turn it is about. */
    private static boolean namesTurns(List<FindingProvenance.Evidence> claim) {
        return claim.stream().anyMatch(e -> e.turnId() != null);
    }

    /** Whether something other than a player's app reported about this turn. */
    private static boolean backedByOthers(List<FindingProvenance.Evidence> claim, String turn) {
        return claim.stream().anyMatch(e -> e.reporter() != Reporter.APP && turn.equals(e.turnId()));
    }

    /** Builds decisions with the evidence common to one repair. */
    private final class Decider {
        private final RecoveryAction proposed;
        private final FindingProvenance p;
        private final Scope scope;
        private final Instant now;
        private final List<String> recordEvidence = new ArrayList<>();
        private final Map<String, String> observed = new LinkedHashMap<>();

        Decider(RecoveryAction proposed, FindingProvenance p, Scope scope, Instant now) {
            this.proposed = proposed;
            this.p = p;
            this.scope = scope;
            this.now = now;
            if (p != null) {
                p.sequenceAnswers().forEach((q, a) -> recordEvidence.add("event #" + q + ": "
                        + a.trusted(now, settings.maxRecordAnswerAge(), settings.maxClockSkew()).reference()));
            }
        }

        void record(String turn, RecordAnswer answer) {
            recordEvidence.add("turn " + turn + ": " + answer.reference());
            observed.put(turn, answer.reference());
        }

        RepairDecision finish(RecoveryAction action, List<Reason> basis, List<Reason> blockers, boolean heldOnPlayersWord) {
            if (blockers.isEmpty()) {
                return decision(Outcome.ALLOW, action, basis);
            }
            // A repair the plan already holds for a person keeps the plan's own explanation.
            String rationale = !proposed.automatic() ? action.rationale()
                    : heldOnPlayersWord ? action.rationale() + " Held for a person: it rests only on claims from "
                    + describe(p == null ? Set.of() : p.appReporters()) + "."
                    : action.rationale() + " Held for a person: " + blockers.stream().filter(r -> r.code() != Code.PLAN_REQUIRES_APPROVAL)
                    .map(Reason::detail).collect(Collectors.joining("; ")) + ".";
            RecoveryAction held = new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(),
                    action.sequences(), action.turnIds(), false, rationale);
            List<Reason> reasons = new ArrayList<>(blockers);
            reasons.addAll(basis);
            return decision(Outcome.ESCALATE, held, reasons);
        }

        RepairDecision decision(Outcome outcome, RecoveryAction action, List<Reason> reasons) {
            RecoveryAction runs = outcome == Outcome.ALLOW ? action
                    : outcome == Outcome.DENY ? new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(),
                    action.sequences(), action.turnIds(), false, action.rationale())
                    : action;
            List<String> supporting = p == null ? List.of(proposed.eventId()) : p.supportingEventIds();
            List<String> contradicting = p == null ? List.of()
                    : p.settledBy().entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).toList();
            List<RepairDecision.Precondition> preconditions = outcome == Outcome.DENY || !CONFIRM_ABSENCE_BEFORE.contains(runs.type())
                    ? List.of()
                    : runs.turnIds().stream().map(t -> new RepairDecision.Precondition("turn " + t, ApplyStatus.NOT_APPLIED,
                    observed.getOrDefault(t, "not asked"))).toList();
            return new RepairDecision(outcome, runs, scope, reasons, supporting, contradicting, recordEvidence,
                    p != null && !p.incomplete(), outcome == Outcome.ESCALATE, policyVersion(), now, preconditions,
                    idempotencyKey(runs));
        }
    }

    /**
     * A stable key for a repair: the room, the repair, the finding it answers, and exactly what it
     * would touch. The same repair proposed again (a later request, another instance) gets the same
     * key; a repair of different turns gets a different one.
     */
    public static String idempotencyKey(RecoveryAction a) {
        String identity = String.join("|", String.valueOf(a.streamId()), a.type().name(), String.valueOf(a.eventId()),
                String.join(",", a.turnIds()), a.sequences().stream().map(String::valueOf).collect(Collectors.joining(",")));
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "eventlens-" + java.util.HexFormat.of().formatHex(digest, 0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private static List<Reason> recordReasons(Map<String, RecordAnswer> unconfirmed) {
        Map<Code, List<String>> byCode = new LinkedHashMap<>();
        unconfirmed.forEach((turn, a) -> byCode.computeIfAbsent(codeFor(a), c -> new ArrayList<>()).add(turn + " (" + a.detail() + ")"));
        return byCode.entrySet().stream()
                .map(e -> new Reason(e.getKey(), "can't confirm it hasn't been scored: " + String.join("; ", e.getValue())))
                .toList();
    }

    private static Code codeFor(RecordAnswer a) {
        if (a.unknown() == null) {
            return Code.RECORD_NOT_ASKED;
        }
        return switch (a.unknown()) {
            case NO_RECORD -> Code.NO_SYSTEM_OF_RECORD;
            case UNAVAILABLE, OVERLOADED -> Code.RECORD_UNAVAILABLE;
            case TIMED_OUT -> Code.RECORD_TIMED_OUT;
            case NOT_CAUGHT_UP, NO_WATERMARK, TOO_OLD, FUTURE_DATED -> Code.RECORD_STALE;
            case NOT_ASKED -> Code.RECORD_NOT_ASKED;
        };
    }

    private static RecoveryAction withTurns(RecoveryAction a, List<String> turns, String note) {
        return new RecoveryAction(a.type(), a.trigger(), a.streamId(), a.eventId(), a.sequences(), List.copyOf(turns), a.automatic(),
                a.rationale() + note);
    }

    /** A re-scoring or replay without the turns already scored and the events already applied. */
    static RecoveryAction withoutSettledParts(RecoveryAction action, FindingProvenance p) {
        if (action.type() == RecoveryActionType.REQUEST_REEVALUATION && !p.settledTurns().isEmpty()) {
            List<String> turns = action.turnIds().stream().filter(t -> !p.settledTurns().contains(t)).toList();
            return new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(), action.sequences(),
                    turns, action.automatic(), action.rationale() + " Not re-scoring " + p.settledTurns()
                    + ": the server has already scored them.");
        }
        if (action.type() == RecoveryActionType.REPLAY_EVENTS && !p.settledSequences().isEmpty()) {
            List<Long> sequences = action.sequences().stream().filter(q -> !p.settledSequences().contains(q)).toList();
            return new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(), sequences,
                    action.turnIds(), action.automatic(), action.rationale() + " Not replaying " + p.settledSequences()
                    + ": the server has already applied them.");
        }
        return action;
    }

    private static String settledParts(RecoveryAction action, FindingProvenance p) {
        return action.type() == RecoveryActionType.REQUEST_REEVALUATION ? "turns " + p.settledTurns() : "events " + p.settledSequences();
    }

    static Set<String> appsReporting(DropClassification type, List<FindingProvenance> provenance) {
        return reporters(provenance.stream().filter(x -> x.finding().classification() == type && x.appOnly() && !x.contradicted()).toList());
    }

    static Set<String> reporters(List<FindingProvenance> provenance) {
        return provenance.stream().flatMap(x -> x.appReporters().stream()).collect(Collectors.toCollection(TreeSet::new));
    }

    static String describe(Set<String> apps) {
        if (apps.isEmpty()) {
            return "evidence past the memory limit, whose reporter can't be shown";
        }
        return apps.size() == 1 ? "one player's app (" + apps.iterator().next() + ")" : apps.size() + " players' apps " + apps;
    }
}
