// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Seat0's creatures explore, and every seat and a spectator are told which creature it was, the card and what came of it. */
class ExploresTest {
    private static Card make(MatchSession match, String name) {
        return Card.fromPaperCard(forge.model.FModel.getMagicDb().getCommonCards().getCard(name), match.game().getRegisteredPlayers().get(0));
    }
    private static Card enter(MatchSession match, String name) {
        Card card = make(match, name);
        match.game().getAction().moveToPlay(card, null, null);
        return card;
    }
    /** Puts these on top of Seat0's library, the first one on top. */
    private static void stack(MatchSession match, String... names) {
        var library = match.game().getRegisteredPlayers().get(0).getZone(ZoneType.Library);
        for (int i = names.length - 1; i >= 0; i--) library.add(make(match, names[i]), 0);
    }
    private static long draws(MatchSession match) {
        return match.view(1).getAsJsonArray("sounds").asList().stream().filter(s -> s.getAsJsonObject().get("kind").getAsString().equals("draw")).count();
    }
    private static List<String> told(MatchSession match, int seat) {
        var list = new ArrayList<String>();
        for (var entry : match.view(seat).getAsJsonArray("explores")) {
            var e = entry.getAsJsonObject();
            list.add(e.get("seat").getAsInt() + " " + e.get("creatureId").getAsInt() + " " + e.get("creature").getAsString() + ": " + e.get("name").getAsString() + " > " + e.get("to").getAsString() + (e.get("counter").getAsBoolean() ? " +1" : ""));
        }
        return list;
    }

    /** Four Merfolk explore from Hakbal's one trigger: nothing in the reveals themselves says which of them turned up which land. */
    @Test @Timeout(90) void everyExploreNamesItsCreatureItsCardAndTheOutcome() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var asked = new ArrayList<String>();
        var team = new HashMap<Integer, String>();
        int asking = -1;
        boolean ready = false, done = false, choseOpt = false;
        int requests = 0;
        long drawn = 0;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 60000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + asked);
                for (int seat = 0; seat < 4 && !done; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    String prompt = decision.prompt();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok"
                        : String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
                    if (ready && asked.size() < 40) asked.add(seat + ": " + prompt.replace('\n', ' ') + " " + decision.options().stream().map(DecisionChannel.Option::id).toList());
                    // Opt goes to the graveyard, Sol Ring stays on top.
                    if (prompt.contains("Put Opt in your graveyard")) {
                        choice = "ok"; choseOpt = true;
                        var exploring = match.view(0).getAsJsonObject("exploring");
                        assertNotNull(exploring, "The question says which creature explores");
                        asking = exploring.get("creatureId").getAsInt();
                        assertEquals(team.get(asking), exploring.get("creature").getAsString());
                        for (int viewer : List.of(0, 1)) assertFalse(match.view(viewer).getAsJsonArray("notices").toString().contains("Opt"), "The question and the table show the card, not a notice");
                    }
                    if (prompt.contains("Put Sol Ring in your graveyard")) choice = "cancel";
                    if (seat == 0 && prompt.startsWith("Priority:")) {
                        // The engine waits on this question, so the table can be arranged.
                        if (!ready && String.valueOf(match.view(0).get("phase")).contains("MAIN1")) {
                            stack(match, "Forest", "Island", "Opt", "Sol Ring");
                            for (String name : List.of("Hakbal of the Surging Soul", "Kumena's Speaker", "Merfolk Mistbinder", "Merfolk Branchwalker")) team.put(enter(match, name).getId(), name);
                            match.game().getTriggerHandler().resetActiveTriggers();
                            drawn = draws(match);
                            ready = true;
                        }
                        else if (ready && told(match, 0).size() >= 4) { done = true; break; }
                    }
                    try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    catch (IllegalArgumentException refused) { fail("Seat" + seat + " could not answer " + prompt + " " + decision.min() + "-" + decision.max() + " " + decision.options() + " with " + choice); }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "Every Merfolk explored: " + told(match, 0) + " " + asked);
            assertTrue(choseOpt, "Its controller chose where Opt went: " + asked);
            match.capture();
            var list = told(match, 0);
            var explorers = new HashMap<Integer, String>();
            var outcomes = new ArrayList<String>();
            for (String line : list) {
                var parts = line.split(" ", 3);
                assertEquals("0", parts[0]);
                explorers.put(Integer.valueOf(parts[1]), parts[2].substring(0, parts[2].indexOf(": ")));
                outcomes.add(line.substring(line.indexOf(": ") + 2));
            }
            assertTrue(list.get(2).startsWith("0 " + asking + " "), "The creature asked about is the one that explored Opt: " + asking + " " + list);
            assertFalse(match.view(0).has("exploring"), "Nothing explores once it is over");
            assertEquals(team, explorers, "Each Merfolk explored once: " + list);
            assertEquals(List.of("Forest > hand", "Island > hand", "Opt > graveyard +1", "Sol Ring > library +1"), outcomes);
            for (int other : List.of(1, 2, 3, MatchSession.SPECTATOR)) assertEquals(list, told(match, other), "Seat " + other + " is told the same");
            assertFalse(match.view(1).getAsJsonArray("notices").toString().contains("Forest"), "No second notice of it");
            assertTrue(match.view(1).getAsJsonArray("reveals").toString().contains("Forest"), "It stays in the list of revealed cards");
            assertEquals(drawn, draws(match), "An explored land was not drawn");
        }
    }
}
