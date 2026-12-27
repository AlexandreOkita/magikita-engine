// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ferrous Lake's mana ability costs {1}. Paying a spell with it asks for that {1} first; once another land pays it, the
 * spell's cost is complete and its old payment question must leave the screen instead of catching the next click.
 */
class ManaAbilityCostTest {
    private static List<String> battlefield(JsonObject view) {
        var out = new ArrayList<String>();
        for (var card : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
            out.add(card.getAsJsonObject().get("name").getAsString());
        return out;
    }
    @Test @Timeout(170) void aLandPaidByAnotherLandLeavesNoStalePaymentBehind() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 30), new MatchSession.CardEntry("Ferrous Lake", 30), new MatchSession.CardEntry("Opt", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var after = new ArrayList<String>();
        int requests = 0, lastLandTurn = -1;
        boolean cast = false, lakePaid = false, done = false;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var view = match.view(0);
                        var lands = battlefield(view);
                        if (lakePaid) {
                            after.add(decision.prompt().replace('\n', ' '));
                            // Opt is on the stack once both lands are tapped; the next questions are Opt's scry and priority.
                            if (decision.prompt().startsWith("Priority:") || after.size() >= 4) { done = true; break; }
                            if (!decision.prompt().contains("Pay Mana")) choice = String.join(",", decision.options().stream().map(DecisionChannel.Option::id).toList());
                        }
                        if (!cast && decision.prompt().startsWith("Priority:") && String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint()) && o.label().equals(lands.contains("Island") ? "Ferrous Lake" : "Island")).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Opt")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent() && lands.contains("Island") && lands.contains("Ferrous Lake")) { cast = true; choice = spell.get().id(); }
                        }
                        if (cast && !lakePaid && decision.prompt().contains("Pay Mana")) {
                            boolean forLake = decision.prompt().startsWith("Ferrous Lake");
                            var pick = decision.options().stream().filter(o -> o.label().equals(forLake ? "Island" : "Ferrous Lake")).findFirst();
                            if (pick.isPresent()) choice = pick.get().id();
                            if (forLake) lakePaid = true;
                        }
                    }
                    if (decision.options().stream().anyMatch(o -> o.id().equals("split")) && index == 0) choice = String.join(",", decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")).toList()) + ",split";
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    // Give the engine time to finish the Lake's payment, where a stale question used to stay behind.
                    if (lakePaid && index == 0) Thread.sleep(300);
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The scenario finished: " + after);
            assertTrue(after.stream().noneMatch(prompt -> prompt.contains("Pay Mana Cost")), "No payment question is left once the Lake's {1} is paid: " + after);
        }
    }
    /**
     * Forge's own check of what can be paid skips mana abilities that cost mana, so Think Twice ({1}{U}) looked unaffordable
     * with an Island and a Ferrous Lake out, and auto-pass could pass it by. The Island pays the Lake's {1} and the Lake makes {U}{R}.
     */
    @Test @Timeout(170) void aLandWhoseManaCostsManaCountsTowardWhatCanBeCast() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 30), new MatchSession.CardEntry("Ferrous Lake", 30), new MatchSession.CardEntry("Think Twice", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0, lastLandTurn = -1;
        Boolean withIsland = null, withBoth = null;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (withBoth == null && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0 && decision.prompt().startsWith("Priority:")) {
                        var view = match.view(0);
                        var lands = battlefield(view);
                        boolean ownMain = view.get("activeSeat").getAsInt() == 0 && String.valueOf(view.get("phase")).contains("MAIN");
                        var spell = decision.options().stream().filter(o -> "Think Twice".equals(o.label()) && o.id().startsWith("card:")).findFirst();
                        if (spell.isPresent() && lands.equals(List.of("Island"))) withIsland = spell.get().playable();
                        if (spell.isPresent() && lands.size() == 2 && lands.contains("Island") && lands.contains("Ferrous Lake")) withBoth = spell.get().playable();
                        int turn = view.get("turn").getAsInt();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint()) && o.label().equals(lands.contains("Island") ? "Ferrous Lake" : "Island")).findFirst();
                        // A shuffled hand may only draw the spell after both lands. Observe one source first.
                        boolean ready = lands.isEmpty() || withIsland != null;
                        if (ownMain && ready && lands.size() < 2 && land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertEquals(Boolean.FALSE, withIsland, "One Island cannot pay {1}{U}");
            assertEquals(Boolean.TRUE, withBoth, "An Island and a Ferrous Lake pay {1}{U}");
        }
    }
    /**
     * Every source used to count as one mana, so with Sol Ring and Skycloud Expanse out Monastery Mentor ({2}{W}) looked
     * unaffordable and auto-pass passed the main phase (playtest, 2026-11-10). Here Ancient Tomb makes {C}{C}: one pays
     * Ferrous Lake's {1}, the Lake makes {U}{R}, and the other {C} with them pays Divination ({2}{U}).
     */
    @Test @Timeout(170) void aSourceCountsAllTheManaItMakes() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Ancient Tomb", 30), new MatchSession.CardEntry("Ferrous Lake", 30), new MatchSession.CardEntry("Divination", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0, lastLandTurn = -1;
        Boolean withTomb = null, withBoth = null;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (withBoth == null && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0 && decision.prompt().startsWith("Priority:")) {
                        var view = match.view(0);
                        var lands = battlefield(view);
                        boolean ownMain = view.get("activeSeat").getAsInt() == 0 && String.valueOf(view.get("phase")).contains("MAIN");
                        var spell = decision.options().stream().filter(o -> "Divination".equals(o.label()) && o.id().startsWith("card:")).findFirst();
                        if (spell.isPresent() && lands.equals(List.of("Ancient Tomb"))) withTomb = spell.get().playable();
                        if (spell.isPresent() && lands.size() == 2 && lands.contains("Ancient Tomb") && lands.contains("Ferrous Lake")) withBoth = spell.get().playable();
                        int turn = view.get("turn").getAsInt();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint()) && o.label().equals(lands.contains("Ancient Tomb") ? "Ferrous Lake" : "Ancient Tomb")).findFirst();
                        // A shuffled hand may only draw the spell after both lands. Observe one source first.
                        boolean ready = lands.isEmpty() || withTomb != null;
                        if (ownMain && ready && lands.size() < 2 && land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertEquals(Boolean.FALSE, withTomb, "Ancient Tomb alone cannot pay {2}{U}");
            assertEquals(Boolean.TRUE, withBoth, "Ancient Tomb and Ferrous Lake pay {2}{U}");
        }
    }
}
