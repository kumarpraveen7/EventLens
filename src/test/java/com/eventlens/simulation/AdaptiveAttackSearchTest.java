package com.eventlens.simulation;

import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.simulation.AdaptiveAttackSearch.Base;
import com.eventlens.simulation.AdaptiveAttackSearch.Capability;
import com.eventlens.simulation.AdaptiveAttackSearch.Goal;
import com.eventlens.simulation.AdaptiveAttackSearch.Result;
import com.eventlens.simulation.AdaptiveAttackSearch.Summary;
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

        StringBuilder report = new StringBuilder("# A search-based attacker against the defence\n\n")
                .append(healthy.size()).append(" healthy games (integrity: every finding comes from the attack) and ").append(genuine.size())
                .append(" genuine incidents in which the gate, with the record, approves a repair that reaches others (availability). Up to ")
                .append(String.format("%,d", BUDGET)).append(" attacks per game, each 1 to 6 forged events with every field chosen; seed 11.\n\n")
                .append(AdaptiveAttackSearch.table(summaries)).append('\n')
                .append("The same two players against the two-player rule, the policy until 29 Dec:\n\n")
                .append(AdaptiveAttackSearch.table(List.of(pairBefore))).append('\n');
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

    /** One line of the new-seeds table: an attacker and a goal, against a policy. */
    private record Setting(String attacker, String policy, Capability capability, Goal goal, boolean twoPlayerRule, boolean expectWins) {
    }

    private static final List<Setting> NEW_SEED_SETTINGS = List.of(
            new Setting("One player's own app", "now", Capability.OWN_APP, Goal.INTEGRITY, false, false),
            new Setting("One player's own app", "now", Capability.OWN_APP, Goal.AVAILABILITY, false, false),
            new Setting("Two colluding players", "now", Capability.COLLUDING_PAIR, Goal.INTEGRITY, false, false),
            new Setting("Two colluding players", "now", Capability.COLLUDING_PAIR, Goal.AVAILABILITY, false, false),
            new Setting("Two colluding players", "two-player rule (until 29 Dec)", Capability.COLLUDING_PAIR, Goal.INTEGRITY, true, true),
            new Setting("One player, door off", "now", Capability.DOOR_OFF, Goal.INTEGRITY, false, true));

    /**
     * The attacks in {@link com.eventlens.provenance.SearchFoundAttacksTest} were found and fixed on seed 11, so a
     * clean result on that seed alone could mean the defence was fitted to it. These seeds were first run after
     * the last change to the defence, dropping the two-player rule. Each brings its own healthy games, genuine
     * incidents and search. The last two settings are ones the search should win, which shows it can still find
     * an attack where one exists.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "EVENTLENS_ATTACK_SEEDS", matches = ".+")
    void theDefenceHoldsOnSeedsItWasNotTunedOn() throws Exception {
        List<Long> seeds = SeedSpec.parse(System.getenv("EVENTLENS_ATTACK_SEEDS"));
        assertThat(seeds).as("seed 11 is the one the defence was tuned on").doesNotContain(11L);
        // Seeds are independent and each is deterministic, so running them side by side changes nothing but the time.
        List<List<Summary>> bySeed = seeds.parallelStream().map(seed -> {
            AdaptiveAttackSearch search = new AdaptiveAttackSearch(seed);
            AdaptiveAttackSearch againstTwoPlayerRule = new AdaptiveAttackSearch(seed, twoPlayerRule());
            List<Base> healthy = search.healthyGames(GAMES);
            List<Base> genuine = search.genuineIncidents(new IncidentSimulator().generate(600, 5_000L + seed), GAMES);
            return NEW_SEED_SETTINGS.stream().map(s -> (s.twoPlayerRule() ? againstTwoPlayerRule : search)
                    .search(s.goal() == Goal.INTEGRITY ? healthy : genuine, s.capability(), s.goal(), BUDGET)).toList();
        }).toList();

        StringBuilder report = new StringBuilder("# The search-based attacker on seeds the defence wasn't tuned on\n\nSeeds ")
                .append(seeds.stream().map(String::valueOf).collect(Collectors.joining(", "))).append(". Each has its own ").append(GAMES)
                .append(" healthy games (integrity), ").append(GAMES).append(" genuine incidents (availability) and search, with up to ")
                .append(String.format("%,d", BUDGET)).append(" attacks per game.\n\n")
                .append("| Attacker | Goal | Policy | Attacks tried | Games won | Per seed |\n|---|---|---|---|---|---|\n");
        for (int i = 0; i < NEW_SEED_SETTINGS.size(); i++) {
            Setting s = NEW_SEED_SETTINGS.get(i);
            int k = i;
            List<Summary> pooled = bySeed.stream().map(l -> l.get(k)).toList();
            int won = pooled.stream().mapToInt(Summary::succeeded).sum(), games = pooled.stream().mapToInt(Summary::games).sum();
            long tried = pooled.stream().mapToLong(Summary::candidates).sum();
            report.append("| ").append(s.attacker()).append(" | ").append(s.goal().name().toLowerCase()).append(" | ").append(s.policy())
                    .append(" | ").append(String.format("%,d", tried)).append(" | ").append(Stats.withInterval(won, games)).append(" | ")
                    .append(pooled.stream().map(p -> String.valueOf(p.succeeded())).collect(Collectors.joining(", "))).append(" |\n");
            String at = s.attacker() + ", " + s.goal() + ", " + s.policy();
            if (s.expectWins()) {
                assertThat(won).as(at + ": the search finds attacks where they exist").isGreaterThan(0);
                assertThat(s.twoPlayerRule() && pooled.stream().flatMap(p -> p.results().stream())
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
