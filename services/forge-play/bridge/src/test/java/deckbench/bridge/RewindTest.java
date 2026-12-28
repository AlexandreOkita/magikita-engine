// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Going back to an earlier moment. Four people play an Island a turn. Once Seat1's turn has begun, Seat1 asks to go back to
 * the start of Seat0's turn: first Seat2 says no and nothing changes; then everyone agrees and the game is back at Seat0's
 * turn, with the Island Seat0 played that turn back in its hand and the log telling who asked.
 */
class RewindTest {
    private static int islands(JsonObject view, int seat) {
        int count = 0;
        for (var card : view.getAsJsonArray("players").get(seat).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
            if ("Island".equals(card.getAsJsonObject().get("name").getAsString())) count++;
        return count;
    }
    private static boolean asking(JsonObject view) { return view.has("rewind") && view.getAsJsonObject("rewind").has("request"); }
    private static Integer point(JsonObject view, String label) {
        if (!view.has("rewind")) return null;
        for (var p : view.getAsJsonObject("rewind").getAsJsonArray("points"))
            if (p.getAsJsonObject().get("label").getAsString().equals(label)) return p.getAsJsonObject().get("id").getAsInt();
        return null;
    }
    private static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }

    @Test @Timeout(170) void goesBackOnlyWhenTheTableAgrees() throws Exception {
        engine();
        var deck = List.of(new MatchSession.CardEntry("Island", 99));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0;
        var lastLand = new int[] {-1, -1, -1, -1};
        try (var match = new MatchSession(seats)) {
            match.start();
            int seat0Turn = -1, islandsBefore = -1, stage = 0;
            long until = System.currentTimeMillis() + 160000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var view = match.view(0);
                if (view.has("turn") && view.get("turn").getAsInt() >= 1) {
                    int active = view.get("activeSeat").getAsInt(), turn = view.get("turn").getAsInt();
                    // Seat0's first turn (after the first table round, so a land is played before it): remember it.
                    if (seat0Turn < 0 && active == 0 && turn >= 5) { seat0Turn = turn; islandsBefore = islands(view, 0); }
                    if (seat0Turn > 0 && stage == 0 && active == 1 && "MAIN1".equals(view.get("phase").getAsString())) {
                        assertEquals(islandsBefore + 1, islands(view, 0), "Seat0 played an Island on its turn");
                        Integer start = point(view, "Start of Seat0's turn");
                        assertNotNull(start, "The start of Seat0's turn can be gone back to: " + view.get("rewind"));
                        match.rewind(1, "ask", start);
                        assertTrue(asking(match.view(0)));
                        assertThrows(IllegalStateException.class, () -> match.rewind(0, "ask", start), "One request at a time");
                        match.rewind(0, "accept", null);
                        match.rewind(2, "decline", null);
                        var after = match.view(0);
                        assertFalse(asking(after));
                        assertEquals("declined", after.getAsJsonObject("rewind").getAsJsonObject("ended").get("outcome").getAsString());
                        assertEquals(1, after.get("activeSeat").getAsInt(), "A request someone declined changes nothing");
                        match.rewind(1, "ask", start);
                        for (int seat : new int[] {0, 2, 3}) match.rewind(seat, "accept", null);
                        stage = 1;
                    }
                    if (stage == 1 && active == 0 && turn == seat0Turn) {
                        assertEquals(islandsBefore, islands(view, 0), "The Island Seat0 played is back in its hand");
                        var log = view.getAsJsonArray("log");
                        assertEquals("Rewound to start of Seat0's turn, asked by Seat1.", log.get(log.size() - 1).getAsString());
                        assertNotNull(point(view, "Start of Seat0's turn"), "The moment gone back to stays available");
                        assertNull(point(view, "Start of Seat1's turn"), "Moments after it never happened");
                        return;
                    }
                }
                for (int index = 0; index < 4; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null || asking(view)) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (decision.prompt().startsWith("Priority:")) {
                        int turn = match.view(index).get("turn").getAsInt();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        if (land.isPresent() && lastLand[index] != turn) { lastLand[index] = turn; choice = land.get().id(); }
                    }
                    var answer = decision.min() > 1 ? decision.options().stream().map(DecisionChannel.Option::id).limit(decision.min()).toList() : List.of(choice);
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), answer)); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            fail("The game never went back (stage " + stage + ")");
        }
    }
}
