// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Zara, Renegade Recruiter looks at the defending player's whole hand and may take a creature from it. The question lists
 * only the creatures, so the rest of the hand has to be told beside it, and to the attacker alone.
 */
class HandLookTest {
    private static List<String> told(com.google.gson.JsonObject view) {
        var names = new ArrayList<String>();
        if (view.has("reveals")) for (var reveal : view.getAsJsonArray("reveals")) for (var card : reveal.getAsJsonObject().getAsJsonArray("cards"))
            names.add(card.getAsJsonObject().get("name").getAsString());
        return names;
    }
    @Test @Timeout(120) void zaraShowsTheWholeHandAndOffersItsCreatures() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            boolean placed = false, targetChosen = false, attackerChosen = false, taken = false;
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
                    if (seen.size() < 80) seen.add(seat + " " + phase + ": " + prompt.substring(0, Math.min(90, prompt.length())).replace("\n", " "));
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    var players = new ArrayList<>(match.game().getRegisteredPlayers());
                    // The engine is parked on this decision, so the board can be set up without racing it.
                    if (!placed && seat == 0 && phase.equals("MAIN1") && prompt.startsWith("Priority:")) {
                        var cards = forge.model.FModel.getMagicDb().getCommonCards();
                        var zara = Card.fromPaperCard(cards.getCard("Zara, Renegade Recruiter"), players.get(0));
                        players.get(0).getZone(ZoneType.Hand).add(zara);
                        match.game().getAction().moveToPlay(zara, null, null).setSickness(false);
                        for (String name : List.of("Grizzly Bears", "Runeclaw Bear", "Giant Growth"))
                            players.get(1).getZone(ZoneType.Hand).add(Card.fromPaperCard(cards.getCard(name), players.get(1)));
                        placed = true;
                    }
                    var bears = decision.options().stream().filter(o -> "Grizzly Bears".equals(o.label())).findFirst();
                    if (seat == 0 && !taken && bears.isPresent()) {
                        assertTrue(decision.options().stream().noneMatch(o -> List.of("Giant Growth", "Plains").contains(o.label())), "Only creatures may be taken: " + decision.options());
                        var hand = players.get(1).getCardsIn(ZoneType.Hand).stream().map(Card::getName).sorted().toList();
                        assertEquals(hand, told(view).stream().sorted().toList(), "The attacker is shown the whole hand once");
                        var notices = view.getAsJsonArray("notices");
                        assertEquals(hand.size(), notices.get(notices.size() - 1).getAsJsonObject().getAsJsonArray("cards").size(), "And told so as the question comes: " + notices);
                        for (int other = 1; other < 4; other++) assertEquals(List.of(), told(match.view(other)), "Nobody else is shown the hand");
                        choice = bears.get().id(); taken = true;
                    }
                    else if (placed && seat == 0 && !taken && !prompt.startsWith("Priority:") && prompt.toLowerCase().contains("attack")) {
                        var target = decision.options().stream().filter(o -> o.id().startsWith("player:") && o.label().equals("Seat1")).findFirst();
                        var zara = decision.options().stream().filter(o -> "Zara, Renegade Recruiter".equals(o.label())).findFirst();
                        if (target.isPresent() && !targetChosen) { choice = target.get().id(); targetChosen = true; }
                        else if (zara.isPresent() && !attackerChosen) { choice = zara.get().id(); attackerChosen = true; }
                    }
                    if (taken && players.get(0).getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getName().equals("Grizzly Bears"))) return;
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("Zara never took the creature (asked: " + taken + "): " + seen);
        }
    }
}
