// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A card Forge cannot finish is skipped: it does nothing, goes to exile, its owner draws, everyone is told, and the game goes on. */
class BrokenCardTest {
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        if (decision.options().stream().anyMatch(o -> o.id().equals("split")))
            return String.join(",", java.util.stream.Stream.concat(decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")), java.util.stream.Stream.of("split")).toList());
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    private static List<String> names(JsonObject view, int seat, String zone) {
        var names = new ArrayList<String>();
        var player = view.getAsJsonArray("players").get(seat).getAsJsonObject();
        if (!player.has(zone)) return names;
        for (var card : player.getAsJsonObject(zone).getAsJsonArray("cards")) names.add(card.getAsJsonObject().get("name").getAsString());
        return names;
    }
    @Test @Timeout(170) void aSpellForgeCannotFinishIsExiledAndReplaced() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Opt", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        boolean cast = false, done = false;
        int lastLandTurn = -1, requests = 0, handBefore = -1;
        var incidents = new ArrayList<Incident>();
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    boolean priority = decision.prompt().startsWith("Priority:");
                    String choice = fallback(decision);
                    if (index == 0) {
                        var view = match.view(0);
                        boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN");
                        if (cast && priority && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        if (!cast && priority && main) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Opt")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent()) {
                                cast = true; choice = spell.get().id();
                                handBefore = names(view, 0, "Hand").size();
                                // Opt's scry asks seat 0 while it resolves: here that question breaks, as an unsupported one would.
                                var game = match.game();
                                match.gui(0).failing = method -> Thread.currentThread().getName().equals("forge-match")
                                    && game.getStack().isResolving() && !game.getStack().isEmpty() && game.getStack().peekAbility().getHostCard().getName().equals("Opt");
                            }
                        }
                    }
                    match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(","))));
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The game went on after the broken spell");
            var view = match.view(0);
            assertTrue(names(view, 0, "Exile").contains("Opt"), "The broken Opt is in exile: " + names(view, 0, "Exile"));
            assertFalse(names(view, 0, "Graveyard").contains("Opt"), "It did not stay in the graveyard");
            assertEquals(handBefore, names(view, 0, "Hand").size(), "Opt left the hand and a replacement was drawn");
            for (int seat = 0; seat < 4; seat++) {
                var notices = match.view(seat).getAsJsonArray("notices");
                assertTrue(notices.toString().contains("Opt is not fully supported by Forge, so it did nothing. Opt was exiled and Seat0 drew a card to replace it."), "Seat " + seat + " is told: " + notices);
            }
            assertTrue(view.getAsJsonArray("log").toString().contains("Opt is not fully supported"), "The table log keeps it");
            // The site's incident log gets the skip with where it happened and why, which the table never shows.
            assertEquals(1, incidents.size(), "One incident: " + incidents);
            var incident = incidents.get(0);
            assertEquals("skipped", incident.kind());
            assertEquals("Opt", incident.card());
            assertNotNull(incident.turn());
            assertFalse(incident.trace().isEmpty(), "The trace says where Forge failed");
            assertFalse(incident.log().isEmpty(), "The end of the table log comes along to reproduce it");
        }
    }
}
