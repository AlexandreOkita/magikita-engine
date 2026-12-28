// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Passing until a moment set from the keyboard. Every seat plays an Island a turn and holds Opt, an instant, so with an Island
 * out seat0 always has something it could cast and auto-pass alone would never pass its priority. Once seat0 sets a moment,
 * its priority must pass by itself until that moment, where the game stops for it.
 */
class HoldsTest {
    private static boolean on(JsonObject view, String key) { return view.has(key) && !view.get(key).isJsonNull(); }
    private static boolean hasIsland(JsonObject view) {
        for (var card : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
            if ("Island".equals(card.getAsJsonObject().get("name").getAsString())) return true;
        return false;
    }

    /** Plays the four seats, sets `holds` for seat0 during another seat's main phase, and returns seat0's next priority. */
    private static JsonObject playUntilStopped(MatchSession.Holds holds) throws Exception {
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Opt", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0;
        var lastLand = new int[] {-1, -1, -1, -1};
        try (var match = new MatchSession(seats)) {
            match.start();
            long armedAt = 0;
            String openWhenArmed = null;
            long until = System.currentTimeMillis() + 160000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                // Set during another player's main phase once seat0 could cast Opt, so the moment is still ahead.
                if (armedAt == 0) {
                    var view = match.view(0);
                    if (view.has("turn") && view.get("turn").getAsInt() >= 1 && view.get("activeSeat").getAsInt() != 0 && "MAIN1".equals(view.get("phase").getAsString()) && hasIsland(view)) {
                        var open = match.channel(0).pending();
                        openWhenArmed = open == null ? null : open.id();
                        match.setHolds(0, holds); armedAt = System.currentTimeMillis();
                    }
                }
                for (int index = 0; index < 4; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (decision.prompt().startsWith("Priority:")) {
                        var view = match.view(index);
                        // A priority already open when the moment was set is passed by the bridge itself; leave it to it.
                        if (index == 0 && armedAt > 0) { if (decision.id().equals(openWhenArmed)) continue; return view; }
                        int turn = view.get("turn").getAsInt();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var opt = decision.options().stream().filter(o -> "Opt".equals(o.label()) && o.id().startsWith("card:") && !Boolean.FALSE.equals(o.playable())).findFirst();
                        if (land.isPresent() && lastLand[index] != turn) { lastLand[index] = turn; choice = land.get().id(); }
                        // The others cast Opt when they can; seat0 never does, so its Opt stays in hand and castable.
                        else if (index != 0 && opt.isPresent() && view.getAsJsonArray("stack").isEmpty()) choice = opt.get().id();
                    }
                    // Opt's scry asks for the whole order at once.
                    var answer = decision.min() > 1 ? decision.options().stream().map(DecisionChannel.Option::id).limit(decision.min()).toList() : List.of(choice);
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), answer)); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    catch (IllegalArgumentException refused) { throw new AssertionError("Seat" + index + " could not answer \"" + decision.prompt() + "\" with " + choice + " from " + decision.options(), refused); }
                }
                Thread.sleep(5);
            }
            fail("Seat0 never got a priority after setting its moment");
            return null;
        }
    }
    private static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }

    @Test @Timeout(170) void passesUntilAnotherPlayerCasts() throws Exception {
        engine();
        var view = playUntilStopped(new MatchSession.Holds(false, false, true));
        assertEquals("react", on(view, "held") ? view.get("held").getAsString() : null, "The first priority after setting it is the spell");
        assertFalse(view.getAsJsonArray("stack").isEmpty(), "Another player's spell is on the stack");
        assertFalse(view.getAsJsonObject("holds").get("react").getAsBoolean(), "The hold is used up");
    }

    @Test @Timeout(170) void passesUntilTheEndStepBeforeMyTurn() throws Exception {
        engine();
        var view = playUntilStopped(new MatchSession.Holds(false, true, false));
        assertEquals("beforeTurn", on(view, "held") ? view.get("held").getAsString() : null, "The first priority after setting it is the end step");
        assertEquals("END_OF_TURN", view.get("phase").getAsString());
        assertEquals(3, view.get("activeSeat").getAsInt(), "Seat3 plays right before Seat0");
    }

    @Test @Timeout(170) void passesUntilTheEndOfThisTurn() throws Exception {
        engine();
        var view = playUntilStopped(new MatchSession.Holds(true, false, false));
        assertEquals("endOfTurn", on(view, "held") ? view.get("held").getAsString() : null, "The first priority after setting it is the end step");
        assertEquals("END_OF_TURN", view.get("phase").getAsString());
    }
}
