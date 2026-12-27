// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * After blockers are declared, the defending player gets priority on the attacker's turn with the default stops, so a combat
 * trick in hand can still be cast before damage. Seat0 attacks Seat1, who holds Giant Growth with an untapped Forest.
 */
class BlockersPriorityTest {
    @Test @Timeout(120) void theDefenderGetsPriorityAfterBlocks() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            boolean placed = false, targetChosen = false, attackerChosen = false, attacked = false;
            var seen = new ArrayList<String>();
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt();
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    if (seen.size() < 80) seen.add(seat + " " + phase + ": " + prompt.substring(0, Math.min(60, prompt.length())).replace("\n", " "));
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    // The engine is parked on this decision, so the board can be set up without racing it.
                    if (!placed && seat == 0 && phase.equals("MAIN1") && prompt.startsWith("Priority:")) {
                        var players = new ArrayList<>(match.game().getRegisteredPlayers());
                        var cards = forge.model.FModel.getMagicDb().getCommonCards();
                        var attacker = forge.game.card.Card.fromPaperCard(cards.getCard("Colossal Dreadmaw"), players.get(0));
                        attacker.setSickness(false);
                        players.get(0).getZone(forge.game.zone.ZoneType.Battlefield).add(attacker);
                        placed = true;
                    }
                    if (placed && seat == 0 && !prompt.startsWith("Priority:") && prompt.toLowerCase().contains("attack")) {
                        // The trick arrives with the attack, so no discard before then can take it.
                        if (!targetChosen) {
                            var players = new ArrayList<>(match.game().getRegisteredPlayers());
                            var cards = forge.model.FModel.getMagicDb().getCommonCards();
                            players.get(1).getZone(forge.game.zone.ZoneType.Battlefield).add(forge.game.card.Card.fromPaperCard(cards.getCard("Forest"), players.get(1)));
                            players.get(1).getZone(forge.game.zone.ZoneType.Hand).add(forge.game.card.Card.fromPaperCard(cards.getCard("Giant Growth"), players.get(1)));
                        }
                        var target = decision.options().stream().filter(o -> o.id().startsWith("player:") && o.label().equals("Seat1")).findFirst();
                        var dreadmaw = decision.options().stream().filter(o -> "Colossal Dreadmaw".equals(o.label())).findFirst();
                        if (target.isPresent() && !targetChosen) { choice = target.get().id(); targetChosen = true; }
                        else if (dreadmaw.isPresent() && !attackerChosen) { choice = dreadmaw.get().id(); attackerChosen = true; }
                        else if (attackerChosen) attacked = true;
                    }
                    if (attacked && seat == 1 && phase.equals("COMBAT_DECLARE_BLOCKERS") && prompt.startsWith("Priority:")) return;
                    if (attacked && view.has("players") && view.getAsJsonArray("players").get(1).getAsJsonObject().get("life").getAsInt() < 40)
                        fail("Combat damage was dealt before Seat1 got priority after blocks: " + seen);
                    // Discards pick one card at a time.
                    if (prompt.contains("discard")) choice = decision.options().stream().filter(o -> o.id().startsWith("card:") && !Boolean.TRUE.equals(o.selected()) && !"Giant Growth".equals(o.label())).findFirst().map(DecisionChannel.Option::id).orElse(choice);
                    var answer = List.of(choice);
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), answer));
                }
                Thread.sleep(5);
            }
            fail("Seat1 never got priority after blocks: " + seen);
        }
    }
}
