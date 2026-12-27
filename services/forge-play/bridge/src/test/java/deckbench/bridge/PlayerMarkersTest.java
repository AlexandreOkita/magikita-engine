// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Energy, rad counters, the city's blessing, the monarch and the initiative reach every seat's view and a spectator's, as public table state. */
class PlayerMarkersTest {
    @Test @Timeout(120) void energyMonarchAndInitiativeArePublic() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    // The engine is parked on this decision, so the game can be changed without racing it.
                    if (decision.prompt().startsWith("Priority:") && view.has("turn") && view.get("turn").getAsInt() >= 1) {
                        var players = new ArrayList<>(match.game().getRegisteredPlayers());
                        players.get(2).setCounters(forge.game.card.CounterEnumType.ENERGY, 3);
                        players.get(1).setCounters(forge.game.card.CounterEnumType.RAD, 4);
                        match.game().setMonarch(players.get(1));
                        match.game().setHasInitiative(players.get(3));
                        players.get(2).setBlessing(true, "RIX");
                        match.capture();
                        for (int viewer = 0; viewer <= MatchSession.SPECTATOR; viewer++) {
                            JsonObject seen = match.view(viewer);
                            assertEquals(1, seen.get("monarchSeat").getAsInt(), "Viewer " + viewer + " sees the monarch");
                            assertEquals(3, seen.get("initiativeSeat").getAsInt(), "Viewer " + viewer + " sees the initiative");
                            var energy = new ArrayList<Integer>();
                            for (var player : seen.getAsJsonArray("players")) energy.add(player.getAsJsonObject().get("energy").getAsInt());
                            assertEquals(List.of(0, 0, 3, 0), energy, "Viewer " + viewer + " sees every player's energy");
                            var rad = new ArrayList<Integer>();
                            for (var player : seen.getAsJsonArray("players")) rad.add(player.getAsJsonObject().get("rad").getAsInt());
                            assertEquals(List.of(0, 4, 0, 0), rad, "Viewer " + viewer + " sees every player's rad counters");
                            var blessed = new ArrayList<Boolean>();
                            for (var player : seen.getAsJsonArray("players")) blessed.add(player.getAsJsonObject().get("blessing").getAsBoolean());
                            assertEquals(List.of(false, false, true, false), blessed, "Viewer " + viewer + " sees who has the city's blessing");
                        }
                        return;
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("No priority reached to set the markers");
        }
    }

    /** The table waits on whoever has a question open, which is not always the player with priority. */
    @Test @Timeout(120) void everyoneSeesWhoIsDeciding() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            long until = System.currentTimeMillis() + 60000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    // The opening asks one seat which team starts; the others wait on it.
                    if (match.channel(seat).pending() == null) continue;
                    for (int viewer = 0; viewer <= MatchSession.SPECTATOR; viewer++) {
                        var deciding = new ArrayList<Integer>();
                        for (var entry : match.view(viewer).getAsJsonArray("deciding")) deciding.add(entry.getAsInt());
                        assertEquals(List.of(seat), deciding, "Viewer " + viewer + " waits on the seat with the question");
                    }
                    return;
                }
                Thread.sleep(5);
            }
            fail("No seat was asked anything");
        }
    }

    /** A token is looked up by the printing that made it, so Rendmaw's black Bird is never another set's blue one. */
    @Test @Timeout(120) void tokensCarryTheirPrinting() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            var player = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
            var tokens = forge.StaticData.instance().getAllTokens();
            var rendmaw = forge.game.card.Card.fromPaperCard(tokens.getToken("b_2_2_bird_flying", "DSC"), player);
            assertEquals("token:tdsc/5|Bird Token|B|2|2", MatchSession.tokenArt(rendmaw));
            var blue = forge.game.card.Card.fromPaperCard(tokens.getToken("u_1_1_bird_flying"), player);
            assertNotEquals(MatchSession.tokenArt(rendmaw), MatchSession.tokenArt(blue), "Two different Birds never share a picture");
            var copy = forge.game.card.Card.fromPaperCard(forge.model.FModel.getMagicDb().getCommonCards().getCard("Grizzly Bears"), player);
            assertNull(MatchSession.tokenArt(copy), "A real card keeps its own name and art");
        }
    }
}
