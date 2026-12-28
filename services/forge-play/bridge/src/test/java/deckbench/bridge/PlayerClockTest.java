// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Each player's own clock: it runs only while that player has a question open, and at zero only that player is out. */
class PlayerClockTest {
    private static List<MatchSession.Seat> plains() {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        return seats;
    }
    @Test void clockModesAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> new MatchSession.Clock("sometimes", 30, 0).checked());
        assertThrows(IllegalArgumentException.class, () -> new MatchSession.Clock("player", 0, 0).checked());
        assertThrows(IllegalArgumentException.class, () -> new MatchSession.Clock("table", 60, -1).checked());
        assertDoesNotThrow(() -> new MatchSession.Clock("none", 0, 0).checked());
    }
    @Test @Timeout(120) void aPlayerOutOfTimeLosesAloneAndTheGameGoesOn() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(), "player", 4000, 0)) {
            match.start();
            int requests = 0;
            boolean out = false;
            int turnWhenOut = -1;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                long now = System.currentTimeMillis();
                match.tickClocks(now);
                var table = match.view(0);
                // Seat 1 answers nothing once the first turn has begun; everyone else answers at once.
                int turn = table.has("tableTurn") ? table.get("tableTurn").getAsInt() : 0;
                boolean started = turn > 0;
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null || (seat == 1 && started)) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException stale) { /* The clock answered it first. */ }
                }
                // The opening has no players to read yet.
                if (!table.has("players") || !table.has("clocks")) { Thread.sleep(5); continue; }
                var clocks = table.getAsJsonArray("clocks");
                assertNotNull(clocks, "Each human seat has a clock");
                assertEquals(4, clocks.size());
                var seatOne = clocks.get(1).getAsJsonObject();
                boolean lost = table.getAsJsonArray("players").get(1).getAsJsonObject().get("lost").getAsBoolean();
                if (!out && lost) {
                    out = true;
                    turnWhenOut = turn;
                    assertEquals(0, seatOne.get("remainingMs").getAsLong(), "Out of time");
                    assertFalse(seatOne.get("running").getAsBoolean());
                    assertFalse(table.has("clock"), "No table clock in this mode");
                }
                if (out && turn >= turnWhenOut + 2) {
                    assertEquals("running", match.status(), "Seat 1's ally plays on");
                    for (int seat : new int[] {0, 2, 3}) assertFalse(table.getAsJsonArray("players").get(seat).getAsJsonObject().get("lost").getAsBoolean());
                    // Seat 0 answered at once all game, so its clock barely moved.
                    assertTrue(clocks.get(0).getAsJsonObject().get("remainingMs").getAsLong() > 1000);
                    return;
                }
                Thread.sleep(5);
            }
            fail(out ? "The game did not go on after seat 1 ran out of time" : "Seat 1 never ran out of time");
        }
    }
}
