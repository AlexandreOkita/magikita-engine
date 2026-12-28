// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A flagged bot mistake keeps the game as Forge can set it up again, the bots' thinking, the log, the decks and the comment. */
class BotFlagTest {
    private static List<MatchSession.Seat> plains() {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, true, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        return seats;
    }
    @Test @Timeout(120) void aFlagKeepsWhatTheCaseNeeds() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        boolean was = DevReveal.on();
        try {
            DevReveal.setOn(false);
            try (var match = new MatchSession(plains())) {
                assertThrows(IllegalStateException.class, () -> match.flag(0, "x"), "Without the reveal there is nothing to flag");
            }
            DevReveal.setOn(true);
            try (var match = new MatchSession(plains())) {
                match.start();
                long until = System.currentTimeMillis() + 60000;
                // Forge dumps a game only once it has a phase, after the opening hands.
                while (("created".equals(match.status()) || match.game().getPhaseHandler().getPhase() == null) && System.currentTimeMillis() < until) {
                    assertNotEquals("failed", match.status(), match.failure());
                    Thread.sleep(5);
                }
                assertNotEquals("failed", match.status(), match.failure());
                assertNotNull(match.game().getPhaseHandler().getPhase(), "The game reached its first phase");
                var flag = match.flag(0, "  Ghalta should not have been sacrificed  ");
                assertEquals("Ghalta should not have been sacrificed", flag.get("comment").getAsString());
                assertEquals(0, flag.get("by").getAsInt());
                assertEquals(4, flag.getAsJsonArray("seats").size());
                var bot = flag.getAsJsonArray("seats").get(1).getAsJsonObject();
                assertTrue(bot.get("bot").getAsBoolean());
                assertEquals("99 Plains", bot.getAsJsonArray("main").get(0).getAsString());
                assertEquals("Isamaru, Hound of Konda", bot.getAsJsonArray("commanders").get(0).getAsString());
                String state = flag.get("state").getAsString();
                assertFalse(state.startsWith("#"), state);
                assertTrue(state.contains("Plains"), "The dump holds the cards: " + state);
                assertTrue(flag.has("thoughts") && flag.has("log") && flag.has("turn"));
                assertThrows(IllegalArgumentException.class, () -> match.flag(7, ""));
            }
        } finally { DevReveal.setOn(was); }
    }
}
