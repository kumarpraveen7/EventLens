package com.eventlens.simulation;

import com.eventlens.simulation.AdaptiveAttackSearch.Base;
import com.eventlens.simulation.AdaptiveAttackSearch.Capability;
import com.eventlens.simulation.AdaptiveAttackSearch.Goal;
import com.eventlens.simulation.AdaptiveAttackSearch.Result;
import com.eventlens.simulation.AdaptiveAttackSearch.Summary;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The search-based attacker against the defence, for each capability and goal. Writes
 * target/adaptive-attacks.md. {@code EVENTLENS_ATTACK_GAMES} (default 100) and
 * {@code EVENTLENS_ATTACK_BUDGET} (attacks per game, default 1,000) set the size.
 */
class AdaptiveAttackSearchTest {

    @Test
    void searchTheAttackersWholeCapability() throws Exception {
        int budget = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_ATTACK_BUDGET", "1000"));
        int games = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_ATTACK_GAMES", "100"));
        AdaptiveAttackSearch search = new AdaptiveAttackSearch(11);
        List<Base> healthy = search.healthyGames(games);
        List<Base> genuine = search.genuineIncidents(new IncidentSimulator().generate(600, 42L), games);
        List<Summary> summaries = new ArrayList<>();
        for (Capability c : Capability.values()) {
            summaries.add(search.search(healthy, c, Goal.INTEGRITY, budget));
        }
        for (Capability c : Capability.values()) {
            summaries.add(search.search(genuine, c, Goal.AVAILABILITY, budget));
        }

        StringBuilder report = new StringBuilder("# A search-based attacker against the defence\n\n")
                .append(healthy.size()).append(" healthy games (integrity: every finding comes from the attack) and ").append(genuine.size())
                .append(" genuine incidents in which the gate, with the record, approves a repair that reaches others (availability). Up to ")
                .append(String.format("%,d", budget)).append(" attacks per game, each 1 to 6 forged events with every field chosen; seed 11.\n\n")
                .append(AdaptiveAttackSearch.table(summaries)).append('\n');
        for (Summary s : summaries) {
            Result example = s.results().stream().filter(Result::succeeded)
                    .min((a, b) -> Integer.compare(a.forgedEvents(), b.forgedEvents())).orElse(null);
            if (example != null) {
                List<Base> pool = s.goal() == Goal.INTEGRITY ? healthy : genuine;
                report.append("Smallest win, ").append(s.capability().label).append(", ").append(s.goal().name().toLowerCase())
                        .append(" (").append(example.what()).append("):\n\n```\n")
                        .append(search.sent(pool.get(example.game()), example.attack(), s.capability())).append("```\n\n");
            }
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "adaptive-attacks.md"), report);
        System.out.println(report);

        Summary ownIntegrity = summaries.get(0);
        Summary pairIntegrity = summaries.get(1);
        Summary doorOffIntegrity = summaries.get(2);
        assertThat(ownIntegrity.succeeded()).as("one player's own app: integrity").isEqualTo(0);
        assertThat(pairIntegrity.results()).as("two colluding players get no repair that reaches others approved")
                .noneMatch(r -> r.succeeded() && r.what().startsWith("a repair"));
        assertThat(doorOffIntegrity.succeeded()).as("the search does find attacks where they exist").isEqualTo(healthy.size());
        assertThat(summaries.get(3).succeeded()).as("one player's own app: availability").isEqualTo(0);
        assertThat(summaries.get(4).succeeded()).as("two colluding players: availability").isEqualTo(0);
        assertThat(summaries.get(5).succeeded()).as("the search can block repairs when the door is off").isGreaterThan(0);
    }
}
