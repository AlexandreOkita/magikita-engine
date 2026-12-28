// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import static org.junit.jupiter.api.Assertions.*;
class BridgeServerTest {
    @Test void privateHealthDoesNotClaimPlayable() throws Exception {
        String token = "development-test-token-0000000000000000";
        try (var server = new BridgeServer("127.0.0.1", 0, token)) {
            server.start(); var client = HttpClient.newHttpClient(); var uri = URI.create("http://127.0.0.1:" + server.port() + "/health");
            assertEquals(401, client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            var response = client.send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode()); assertTrue(response.body().contains("\"playableTeamUp\":false"));
            assertEquals(403, client.send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token).header("Origin", "http://localhost").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }
    @Test void anUnusedServiceAsksToExitOnlyPastItsLimits() throws Exception {
        String token = "development-test-token-0000000000000000";
        long now = System.currentTimeMillis();
        try (var server = new BridgeServer("127.0.0.1", 0, token, new BridgeServer.Limits(60_000, 600_000, 0, 0, 0), () -> {})) {
            assertNull(server.tick(now));
            assertEquals("idle", server.tick(now + 61_000));
        }
        try (var server = new BridgeServer("127.0.0.1", 0, token, new BridgeServer.Limits(0, 600_000, 0, 0, 0), () -> {})) {
            assertNull(server.tick(now + 61_000));
            assertEquals("lifetime", server.tick(now + 601_000));
        }
        try (var server = new BridgeServer("127.0.0.1", 0, token)) {
            assertNull(server.tick(now + 86_400_000), "A developer's service has no limits");
        }
    }
    @Test void combatDamageFollowsBlockerOrderAndLethal() {
        int[] bears = {2, 2, 0};
        assertEquals(java.util.List.of(2, 3, 4, 5, 6), AmountSplit.combat(bears, new int[3], 0, 6, true, false, false));
        assertEquals(java.util.List.of(1), AmountSplit.combat(bears, new int[3], 0, 1, true, false, false), "Too little for lethal: all of it stays on the first blocker");
        assertEquals(java.util.List.of(0, 1, 2, 3), AmountSplit.combat(bears, new int[3], 0, 3, false, true, true), "Dividing freely has no minimum");
        assertEquals(java.util.List.of(0, 1, 2, 3), AmountSplit.combat(new int[]{2, 2, 2, 0}, new int[4], 0, 3, true, true, false), "Order is free among blockers");
        assertEquals(java.util.List.of(4), AmountSplit.combat(bears, new int[]{1, 0, 0}, 1, 4, true, true, false), "No damage reaches the defender while a blocker lacks lethal");
        assertEquals(java.util.List.of(2, 3, 4), AmountSplit.combat(bears, new int[]{2, 0, 0}, 1, 4, true, true, false));
    }
    @Test void wholeCombatSplitIsCheckedTargetByTarget() {
        int[] elvesSpiderRafa = {1, 4, 0};
        assertTrue(AmountSplit.combatValid(elvesSpiderRafa, new int[]{1, 4, 1}, 6, true, true, false));
        assertTrue(AmountSplit.combatValid(elvesSpiderRafa, new int[]{0, 6, 0}, 6, true, true, false), "Order is free among blockers");
        assertFalse(AmountSplit.combatValid(elvesSpiderRafa, new int[]{0, 4, 2}, 6, true, true, false), "No trample damage while a blocker lacks lethal");
        assertFalse(AmountSplit.combatValid(elvesSpiderRafa, new int[]{1, 4, 0}, 6, true, true, false), "Every point of damage is assigned");
        assertTrue(AmountSplit.combatValid(new int[]{2, 2}, new int[]{2, 1}, 3, false, false, false));
        assertFalse(AmountSplit.combatValid(new int[]{2, 2}, new int[]{1, 2}, 3, false, false, false), "Legacy order: lethal to the first before the next");
        assertTrue(AmountSplit.combatValid(elvesSpiderRafa, new int[]{0, 0, 6}, 6, true, true, true), "Dividing freely");
    }
    @Test void genericAmountsRespectLimitsAndUseEverything() {
        assertEquals(java.util.List.of(0, 1, 2, 3), AmountSplit.generic(new int[]{3, 3}, 0, 3, false));
        assertEquals(java.util.List.of(1, 2), AmountSplit.generic(new int[]{3, 3}, 0, 3, true), "Leaves at least one for the next target");
        assertEquals(java.util.List.of(2, 3), AmountSplit.generic(new int[]{3, 1}, 0, 3, false), "The next target cannot take more than one");
        assertEquals(java.util.List.of(3), AmountSplit.generic(new int[]{3, 3}, 1, 3, false), "The last target takes what remains");
        assertEquals(java.util.List.of(), AmountSplit.generic(new int[]{1, 1}, 0, 3, false), "An impossible split offers nothing");
    }
}
