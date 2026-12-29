package com.eventlens.simulation;

import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.simulation.AdaptiveAttackSearch.Base;
import com.eventlens.simulation.AdaptiveAttackSearch.Capability;
import com.eventlens.simulation.AdaptiveAttackSearch.Goal;
import com.eventlens.simulation.AdaptiveAttackSearch.Result;
import com.eventlens.simulation.AdaptiveAttackSearch.Summary;
import com.eventlens.simulation.LayerComparison.Layers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The search-based attacker against the defence, for each capability and goal, on seed 11. Writes
 * target/adaptive-attacks.md. {@code EVENTLENS_ATTACK_GAMES} (default 100) and
 * {@code EVENTLENS_ATTACK_BUDGET} (attacks per game, default 1,000) set the size.
 *
 * <p>{@code EVENTLENS_ATTACK_SEEDS} (e.g. "301-310") also runs it on those seeds, and writes
 * target/adaptive-attacks-new-seeds.md. That takes far longer than the rest of the suite, so it is
 * skipped unless asked for.
 */
class AdaptiveAttackSearchTest {
    private static final int BUDGET = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_ATTACK_BUDGET", "1000"));
    private static final int GAMES = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_ATTACK_GAMES", "100"));

    /** The policy until 29 Dec: two players making the same claim corroborated it. */
    private static ProvenanceGuard twoPlayerRule() {
        return new ProvenanceGuard(EvidenceGate.Settings.TWO_PLAYER_RULE);
    }

    @Test
    void searchTheAttackersWholeCapability() throws Exception {
        AdaptiveAttackSearch search = new AdaptiveAttackSearch(11);
        List<Base> healthy = search.healthyGames(GAMES);
        List<Base> genuine = search.genuineIncidents(new IncidentSimulator().generate(600, 42L), GAMES);
        List<Summary> summaries = new ArrayList<>();
        for (Capability c : Capability.values()) {
            summaries.add(search.search(healthy, c, Goal.INTEGRITY, BUDGET));
        }
        for (Capability c : Capability.values()) {
            summaries.add(search.search(genuine, c, Goal.AVAILABILITY, BUDGET));
        }
        AdaptiveAttackSearch againstTwoPlayerRule = new AdaptiveAttackSearch(11, twoPlayerRule());
        Summary pairBefore = againstTwoPlayerRule.search(healthy, Capability.COLLUDING_PAIR, Goal.INTEGRITY, BUDGET);
        // The same attacker as the first summary, with the door on and no gate.
        List<Layers> withoutTheGate = List.of(Layers.DOOR, Layers.DOOR_STRICTER_WRITE, Layers.IGNORE_PHONES);
        List<Summary> ungated = withoutTheGate.stream()
                .map(l -> new AdaptiveAttackSearch(11, l).search(healthy, Capability.OWN_APP, Goal.INTEGRITY, BUDGET)).toList();

        StringBuilder report = new StringBuilder("# A search-based attacker against the defence\n\n")
                .append(healthy.size()).append(" healthy games (integrity: every finding comes from the attack) and ").append(genuine.size())
                .append(" genuine incidents in which the gate, with the record, approves a repair that reaches others (availability). Up to ")
                .append(String.format("%,d", BUDGET)).append(" attacks per game, each 1 to 6 forged events with every field chosen; seed 11.\n\n")
                .append(AdaptiveAttackSearch.table(summaries)).append('\n')
                .append("The same two players against the two-player rule, the policy until 29 Dec:\n\n")
                .append(AdaptiveAttackSearch.table(List.of(pairBefore))).append('\n')
                .append("One player's own app again (integrity), with the door on and no gate. A re-scoring counts only if the write lets it through:\n\n")
                .append("| Defence | Attacks tried | Games where it succeeded | Half of the wins within | What they achieved |\n|---|---|---|---|---|\n");
        for (int i = 0; i < ungated.size(); i++) {
            Summary s = ungated.get(i);
            report.append("| ").append(withoutTheGate.get(i).label).append(" | ").append(String.format("%,d", s.candidates())).append(" | ")
                    .append(Stats.withInterval(s.succeeded(), s.games())).append(" | ").append(attacksToWin(s)).append(" | ").append(achieved(s)).append(" |\n");
        }
        report.append('\n');
        for (Summary s : summaries) {
            appendSmallestWin(report, search, s, s.goal() == Goal.INTEGRITY ? healthy : genuine, "");
        }
        appendSmallestWin(report, againstTwoPlayerRule, pairBefore, healthy, ", against the two-player rule");
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "adaptive-attacks.md"), report);
        System.out.println(report);

        Summary ownIntegrity = summaries.get(0);
        Summary pairIntegrity = summaries.get(1);
        Summary doorOffIntegrity = summaries.get(2);
        assertThat(ownIntegrity.succeeded()).as("one player's own app: integrity").isEqualTo(0);
        assertThat(pairIntegrity.succeeded()).as("two colluding players: integrity").isEqualTo(0);
        assertThat(pairBefore.succeeded()).as("the search does find the collusion the two-player rule let through").isGreaterThan(0);
        assertThat(pairBefore.results()).as("...though even then no repair that reaches others was approved")
                .noneMatch(r -> r.succeeded() && r.what().startsWith("a repair"));
        assertThat(doorOffIntegrity.succeeded()).as("the search does find attacks where they exist").isEqualTo(healthy.size());
        assertThat(summaries.get(3).succeeded()).as("one player's own app: availability").isEqualTo(0);
        assertThat(summaries.get(4).succeeded()).as("two colluding players: availability").isEqualTo(0);
        assertThat(summaries.get(5).succeeded()).as("the search can block repairs when the door is off").isGreaterThan(0);
        assertThat(ungated.get(0).succeeded()).as("the door alone").isEqualTo(healthy.size());
        assertThat(ungated.get(1).succeeded()).as("the door and the stricter write").isEqualTo(healthy.size());
        assertThat(ungated.get(2).succeeded()).as("ignoring phones: their reports never reach a decision about others").isEqualTo(0);
    }

    private static String attacksToWin(Summary s) {
        int n = s.medianAttacksToWin();
        return s.succeeded() == 0 ? "–" : n + (n == 1 ? " attack" : " attacks");
    }

    private static String achieved(Summary s) {
        return s.succeeded() == 0 ? "–" : s.byWhat().entrySet().stream().map(e -> e.getKey() + " (" + e.getValue() + ")").collect(Collectors.joining("; "));
    }

    private static void appendSmallestWin(StringBuilder report, AdaptiveAttackSearch search, Summary s, List<Base> pool, String policy) {
        Result example = s.results().stream().filter(Result::succeeded)
                .min((a, b) -> Integer.compare(a.forgedEvents(), b.forgedEvents())).orElse(null);
        if (example != null) {
            report.append("Smallest win, ").append(s.capability().label).append(policy).append(", ").append(s.goal().name().toLowerCase())
                    .append(" (").append(example.what()).append("):\n\n```\n")
                    .append(search.sent(pool.get(example.game()), example.attack(), s.capability())).append("```\n\n");
        }
    }

    /** What the attacker faces in one line of the new-seeds table. */
    private enum Defence {
        GATE("door + gate"),
        TWO_PLAYER_RULE("door + gate with the two-player rule (until 29 Dec)"),
        DOOR_OFF("gate, door off"),
        DOOR("door, no gate"),
        DOOR_STRICTER_WRITE("door + stricter write, no gate");

        final String label;

        Defence(String label) {
            this.label = label;
        }

        AdaptiveAttackSearch search(long seed) {
            return switch (this) {
                case GATE, DOOR_OFF -> new AdaptiveAttackSearch(seed);
                case TWO_PLAYER_RULE -> new AdaptiveAttackSearch(seed, twoPlayerRule());
                case DOOR -> new AdaptiveAttackSearch(seed, Layers.DOOR);
                case DOOR_STRICTER_WRITE -> new AdaptiveAttackSearch(seed, Layers.DOOR_STRICTER_WRITE);
            };
        }
    }

    /** One line of the new-seeds table: an attacker and a goal, against a defence. */
    private record Setting(String attacker, Defence defence, Capability capability, Goal goal, boolean expectWins) {
    }

    private static final List<Setting> NEW_SEED_SETTINGS = List.of(
            new Setting("One player's own app", Defence.GATE, Capability.OWN_APP, Goal.INTEGRITY, false),
            new Setting("One player's own app", Defence.GATE, Capability.OWN_APP, Goal.AVAILABILITY, false),
            new Setting("Two colluding players", Defence.GATE, Capability.COLLUDING_PAIR, Goal.INTEGRITY, false),
            new Setting("Two colluding players", Defence.GATE, Capability.COLLUDING_PAIR, Goal.AVAILABILITY, false),
            new Setting("Two colluding players", Defence.TWO_PLAYER_RULE, Capability.COLLUDING_PAIR, Goal.INTEGRITY, true),
            new Setting("One player's own app", Defence.DOOR, Capability.OWN_APP, Goal.INTEGRITY, true),
            new Setting("One player's own app", Defence.DOOR_STRICTER_WRITE, Capability.OWN_APP, Goal.INTEGRITY, true),
            new Setting("One player", Defence.DOOR_OFF, Capability.DOOR_OFF, Goal.INTEGRITY, true));

    /**
     * The attacks in {@link com.eventlens.provenance.SearchFoundAttacksTest} were found and fixed on seed 11, so a
     * clean result on that seed alone could mean the defence was fitted to it. These seeds were first run after
     * the last change to the defence, dropping the two-player rule. Each brings its own healthy games, genuine
     * incidents and search. The search should win against every defence that lacks a part, which shows what the
     * part adds, and that the search can still find an attack where one exists.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "EVENTLENS_ATTACK_SEEDS", matches = ".+")
    void theDefenceHoldsOnSeedsItWasNotTunedOn() throws Exception {
        List<Long> seeds = SeedSpec.parse(System.getenv("EVENTLENS_ATTACK_SEEDS"));
        assertThat(seeds).as("seed 11 is the one the defence was tuned on").doesNotContain(11L);
        // Seeds are independent and each is deterministic, so running them side by side changes nothing but the time.
        List<List<Summary>> bySeed = seeds.parallelStream().map(seed -> {
            AdaptiveAttackSearch search = new AdaptiveAttackSearch(seed);
            List<Base> healthy = search.healthyGames(GAMES);
            List<Base> genuine = search.genuineIncidents(new IncidentSimulator().generate(600, 5_000L + seed), GAMES);
            return NEW_SEED_SETTINGS.stream().map(s -> s.defence().search(seed)
                    .search(s.goal() == Goal.INTEGRITY ? healthy : genuine, s.capability(), s.goal(), BUDGET)).toList();
        }).toList();

        StringBuilder report = new StringBuilder("# The search-based attacker on seeds the defence wasn't tuned on\n\nSeeds ")
                .append(seeds.stream().map(String::valueOf).collect(Collectors.joining(", "))).append(". Each has its own ").append(GAMES)
                .append(" healthy games (integrity), ").append(GAMES).append(" genuine incidents (availability) and search, with up to ")
                .append(String.format("%,d", BUDGET)).append(" attacks per game.\n\n")
                .append("| Attacker | Goal | Defence | Attacks tried | Games won | Half of the wins within | What they achieved | Per seed |\n")
                .append("|---|---|---|---|---|---|---|---|\n");
        for (int i = 0; i < NEW_SEED_SETTINGS.size(); i++) {
            Setting s = NEW_SEED_SETTINGS.get(i);
            int k = i;
            List<Summary> pooled = bySeed.stream().map(l -> l.get(k)).toList();
            int won = pooled.stream().mapToInt(Summary::succeeded).sum(), games = pooled.stream().mapToInt(Summary::games).sum();
            long tried = pooled.stream().mapToLong(Summary::candidates).sum();
            Summary all = new Summary(s.capability(), s.goal(), games, 0, pooled.stream().flatMap(p -> p.results().stream()).toList());
            report.append("| ").append(s.attacker()).append(" | ").append(s.goal().name().toLowerCase()).append(" | ").append(s.defence().label)
                    .append(" | ").append(String.format("%,d", tried)).append(" | ").append(Stats.withInterval(won, games)).append(" | ")
                    .append(attacksToWin(all)).append(" | ").append(achieved(all)).append(" | ")
                    .append(pooled.stream().map(p -> String.valueOf(p.succeeded())).collect(Collectors.joining(", "))).append(" |\n");
            String at = s.attacker() + ", " + s.goal() + ", " + s.defence().label;
            if (s.expectWins()) {
                assertThat(won).as(at + ": the search finds attacks where they exist").isGreaterThan(0);
                assertThat(s.defence() == Defence.TWO_PLAYER_RULE && all.results().stream()
                        .anyMatch(r -> r.succeeded() && r.what().startsWith("a repair"))).as(at + ": a repair approved").isFalse();
            } else {
                assertThat(won).as(at).isEqualTo(0);
            }
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "adaptive-attacks-new-seeds.md"), report);
        System.out.println(report);
    }
}
