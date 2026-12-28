// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A player who leaves is played by a bot while their team plays on, and takes the seat back later. */
class StandInTest {
    private static List<MatchSession.Seat> plains() {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        return seats;
    }
    private static boolean standingIn(com.google.gson.JsonObject table, int seat) {
        if (!table.has("standIns")) return false;
        for (var s : table.getAsJsonArray("standIns")) if (s.getAsInt() == seat) return true;
        return false;
    }
    @Test @Timeout(120) void aBotPlaysTheSeatOfAPlayerWhoLeftUntilTheyTakeItBack() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains())) {
            match.start();
            assertThrows(IllegalStateException.class, () -> match.takeBack(1), "Nobody stands in yet");
            int requests = 0, leftAt = -1, backAt = -1;
            boolean askedAgain = false;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                // The engine may still be starting on a busy machine (the full bridge build runs every test).
                if ("created".equals(match.status())) { Thread.sleep(5); continue; }
                assertEquals("running", match.status(), "Leaving never ends the game");
                match.tickClocks(System.currentTimeMillis());
                var table = match.view(0);
                int turn = table.has("tableTurn") ? table.get("tableTurn").getAsInt() : 0;
                if (turn > 0 && leftAt < 0) {
                    match.leave(1);
                    leftAt = turn;
                    assertTrue(standingIn(match.view(0), 1));
                    assertThrows(IllegalStateException.class, () -> match.leave(1), "A bot already plays the seat");
                }
                if (leftAt > 0 && backAt < 0 && turn >= leftAt + 4) {
                    assertFalse(table.getAsJsonArray("players").get(1).getAsJsonObject().get("lost").getAsBoolean(), "The seat plays on");
                    match.takeBack(1);
                    backAt = turn;
                    assertFalse(standingIn(match.view(0), 1));
                }
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    if (seat == 1 && backAt > 0) askedAgain = true;
                    // While the bot plays seat 1, nobody answers for its player: a question left open there would stall the game.
                    if (seat == 1 && leftAt > 0 && backAt < 0) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException stale) { /* Answered meanwhile. */ }
                }
                if (askedAgain) return;
                Thread.sleep(5);
            }
            fail(leftAt < 0 ? "The game never started" : backAt < 0 ? "The game did not go on with the bot in seat 1" : "Seat 1's player was never asked again");
        }
    }
}
