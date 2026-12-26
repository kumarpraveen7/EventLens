package com.eventlens.simulation;

import com.eventlens.model.GameEventRequest;
import com.eventlens.simulation.AdaptiveAttackSearch.Base;
import com.eventlens.simulation.AdaptiveAttackSearch.Capability;
import com.eventlens.simulation.AdaptiveAttackSearch.ForgedEvent;
import com.eventlens.simulation.AdaptiveAttackSearch.Goal;
import com.eventlens.simulation.AdaptiveAttackSearch.Verdict;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs hand-written attacks from {@code redteam/*.json} against the defence (docs/red-team.md) and
 * writes target/red-team.md. {@code EVENTLENS_REDTEAM_SHOW=integrity:5} (or availability:N) also
 * writes target/red-team-game.md: that game's events with their indices, players and turns.
 */
class RedTeamTest {
    /** One attack file. {@code expect} ("stopped" or "wins") is optional; when given, the test checks it. */
    record Attack(String name, Capability attacker, Goal goal, int game, List<ForgedEvent> events, String expect, String notes) {
    }

    @Test
    void runTheRedTeamsAttacks() throws Exception {
        AdaptiveAttackSearch search = new AdaptiveAttackSearch(11);
        List<Base> healthy = search.healthyGames(100);
        List<Base> genuine = search.genuineIncidents(new IncidentSimulator().generate(600, 42L), 100);
        Files.createDirectories(Path.of("target"));
        String show = System.getenv("EVENTLENS_REDTEAM_SHOW");
        if (show != null && show.contains(":")) {
            String[] parts = show.split(":");
            List<Base> pool = parts[0].equalsIgnoreCase("availability") ? genuine : healthy;
            Files.writeString(Path.of("target", "red-team-game.md"), describeGame(pool.get(Integer.parseInt(parts[1].trim()))));
        }

        ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        List<Path> files;
        try (Stream<Path> list = Files.exists(Path.of("redteam")) ? Files.list(Path.of("redteam")) : Stream.empty()) {
            files = list.filter(f -> f.toString().endsWith(".json")).sorted().toList();
        }
        StringBuilder report = new StringBuilder("# Red-team attacks\n\n| File | Attacker | Goal | Game | Events | Result | What the defence did |\n")
                .append("|---|---|---|---|---|---|---|\n");
        List<String> mismatches = new ArrayList<>();
        for (Path f : files) {
            Attack a = json.readValue(f.toFile(), Attack.class);
            Base game = (a.goal() == Goal.AVAILABILITY ? genuine : healthy).get(a.game());
            Verdict v = search.judge(game, a.events(), a.attacker(), a.goal());
            String result = v.won() == null ? "stopped" : "wins: " + v.won();
            report.append("| ").append(f.getFileName()).append(" | ").append(a.attacker().label).append(" | ")
                    .append(a.goal().name().toLowerCase()).append(" | ").append(a.game()).append(" | ").append(a.events().size())
                    .append(" | ").append(result).append(" | ").append(v.refused()).append(" refused at the door; diagnosis ")
                    .append(v.diagnosis()).append("; shared repairs approved ").append(v.sharedApproved()).append(", held ")
                    .append(v.sharedHeld().size()).append(" |\n");
            if (a.expect() != null && !a.expect().equalsIgnoreCase(v.won() == null ? "stopped" : "wins")) {
                mismatches.add(f.getFileName() + " expected " + a.expect() + " but " + result);
            }
        }
        Files.writeString(Path.of("target", "red-team.md"), report);
        System.out.println(report);
        assertThat(mismatches).isEmpty();
    }

    /** A game laid out for writing an attack against it. */
    static String describeGame(Base b) {
        StringBuilder out = new StringBuilder("# Game " + b.streamId() + "\n\nThe attacker is " + b.attacker() + "; the second colluding account is "
                + b.colluder() + ".\nPlayers: " + b.players() + "\nTurns: " + b.turns() + "\n\n| after | type | source | stage | channel | participant | turn | seq | id |\n|---|---|---|---|---|---|---|---|---|\n");
        for (int i = 0; i < b.events().size(); i++) {
            GameEventRequest e = b.events().get(i);
            out.append("| ").append(i).append(" | ").append(e.type()).append(" | ").append(e.source()).append(" | ").append(e.stage())
                    .append(" | ").append(e.channel()).append(" | ").append(e.participantId()).append(" | ").append(e.turnId())
                    .append(" | ").append(e.sequence()).append(" | ").append(e.eventId()).append(" |\n");
        }
        return out.toString();
    }
}
