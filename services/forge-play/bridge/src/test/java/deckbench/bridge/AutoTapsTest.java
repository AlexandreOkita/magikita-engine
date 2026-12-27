// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A payment's Auto button says which cards it would use. Think Twice ({1}{U}) with three Islands: two are named, tapping one
 * of them by hand leaves one to name, and pressing Auto then taps exactly that one.
 */
class AutoTapsTest {
    private static Set<Integer> islands(JsonObject view, boolean tapped) {
        var out = new HashSet<Integer>();
        for (var element : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards")) {
            var card = element.getAsJsonObject();
            if (card.get("tapped").getAsBoolean() == tapped) out.add(card.get("id").getAsInt());
        }
        return out;
    }
    @Test @Timeout(170) void autoNamesTheCardsItThenTaps() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Think Twice", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0, lastLandTurn = -1;
        List<Integer> first = null, second = null;
        Integer byHand = null;
        Set<Integer> tapped = null;
        try (var match = new MatchSession(seats)) {
            match.start();
            long until = System.currentTimeMillis() + 160000;
            while (tapped == null && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && tapped == null; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    var ok = decision.options().stream().filter(o -> o.id().equals("ok")).findFirst();
                    String choice = ok.isPresent() ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var view = match.view(0);
                        if (decision.prompt().contains("Pay Mana Cost")) {
                            assertTrue(ok.isPresent(), "Auto can pay this");
                            if (first == null) { first = ok.get().taps(); assertNotNull(first, "Auto names its cards"); byHand = first.get(0); choice = "card:" + byHand; }
                            else second = ok.get().taps();
                        } else {
                            assertTrue(ok.isEmpty() || ok.get().taps() == null, "Only a payment names cards");
                            if (second != null) { tapped = islands(view, true); break; }
                            if (decision.prompt().startsWith("Priority:") && view.get("activeSeat").getAsInt() == 0 && String.valueOf(view.get("phase")).contains("MAIN")) {
                                int turn = view.get("turn").getAsInt();
                                var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                                var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && "Think Twice".equals(o.label())).findFirst();
                                if (islands(view, false).size() >= 3 && spell.isPresent()) choice = spell.get().id();
                                else if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertNotNull(tapped, "The spell was cast");
            assertEquals(2, first.size(), "Two Islands pay {1}{U}: " + first);
            assertEquals(1, second.size(), "One is left to pay after tapping one by hand: " + second);
            assertFalse(second.contains(byHand), "The Island already tapped is not named again");
            assertEquals(Set.of(byHand, second.get(0)), tapped, "Auto tapped what it named");
        }
    }
}
