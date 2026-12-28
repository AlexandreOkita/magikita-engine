// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The site's requests on a real match, without a server in between. */
class TableProtocolTest {
    @BeforeAll static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }
    private static String seats() {
        var seats = new StringBuilder("[");
        for (int i = 0; i < 4; i++) seats.append(i == 0 ? "" : ",").append("{\"name\":\"Seat").append(i)
            .append("\",\"bot\":false,\"main\":[{\"name\":\"Island\",\"count\":99}],\"commanders\":[\"Isamaru, Hound of Konda\"]}");
        return seats.append("]").toString();
    }
    private static void act(MatchSession match, int seat, String action, String body) throws Exception { TableProtocol.act(match, seat, action, () -> body); }

    /** Every player keeps and passes, through the protocol, until the first turn has begun. */
    private static void firstTurn(MatchSession match) throws Exception {
        int requests = 0;
        for (long until = System.currentTimeMillis() + 60_000; System.currentTimeMillis() < until; Thread.sleep(5)) {
            assertNotEquals("failed", match.status(), match.failure());
            var view = match.view(0);
            if (view.has("turn") && view.get("turn").getAsInt() >= 1) return;
            for (int seat = 0; seat < 4; seat++) {
                var asked = match.channel(seat).pending();
                if (asked == null) continue;
                String choice = asked.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : asked.options().get(0).id();
                try { act(match, seat, "decisions", "{\"decisionId\":\"" + asked.id() + "\",\"version\":" + asked.version() + ",\"requestId\":\"protocol_request_" + requests++ + "\",\"choices\":[\"" + choice + "\"]}"); }
                catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
            }
        }
        fail("The first turn never began");
    }

    @Test @Timeout(90) void playersActWithTheSitesOwnRequests() throws Exception {
        try (var match = TableProtocol.open("{\"seats\":" + seats() + ",\"clock\":{\"mode\":\"none\",\"minutes\":0,\"overtime\":0},\"bots\":\"forge\",\"mode\":null}")) {
            match.start();
            firstTurn(match);
            assertThrows(IllegalStateException.class, () -> act(match, 0, "rewind", "{\"action\":\"ask\",\"point\":999}"), "No such moment");

            act(match, 0, "stops", "{\"own\":[\"UPKEEP\"],\"others\":[]}");
            assertEquals("[\"UPKEEP\"]", match.view(0).getAsJsonObject("stops").get("own").toString());
            act(match, 0, "autopass", "{\"on\":true}");
            assertTrue(match.view(0).get("autoPass").getAsBoolean());
            assertThrows(IllegalArgumentException.class, () -> act(match, 0, "surrender", "{}"));

            act(match, 0, "concede", "never read");
            for (long until = System.currentTimeMillis() + 20_000; match.status().equals("running") && System.currentTimeMillis() < until; ) Thread.sleep(20);
            assertEquals("finished", match.status());
        }
    }
    @Test void aBareListOfSeatsIsACommanderGame() {
        try (var match = TableProtocol.open(seats())) { assertEquals("created", match.status()); }
    }
}
