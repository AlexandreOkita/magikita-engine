// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A creature that enters prepared (Prudent Fateseer) names the copy of its spell waiting in exile, so the table can mark it
 * and cast that spell from the creature. Casting the spell leaves the creature unprepared.
 */
class PreparedTest {
    /** Seat 0's battlefield card by name, as the table sees it. */
    private static JsonObject onField(JsonObject view, String name) {
        for (var p : view.getAsJsonArray("players")) {
            var player = p.getAsJsonObject();
            if (player.get("seat").getAsInt() != 0) continue;
            for (var c : player.getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (c.getAsJsonObject().get("name").getAsString().equals(name)) return c.getAsJsonObject();
        }
        return null;
    }

    @Test @Timeout(230) void aPreparedCreatureNamesItsSpellUntilTheSpellIsCast() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Prudent Fateseer", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var incidents = new ArrayList<Incident>();
        int requests = 0, lastLandTurn = -1, lastCastTurn = -1;
        Integer spellId = null;
        boolean castSpell = false, unprepared = false;
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 220000;
            while (!unprepared && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !unprepared; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        var fateseer = onField(view, "Prudent Fateseer");
                        if (spellId == null && fateseer != null && fateseer.has("prepared")) spellId = fateseer.get("prepared").getAsInt();
                        if (castSpell && priority && view.getAsJsonArray("stack").isEmpty() && fateseer != null && !fateseer.has("prepared")) { unprepared = true; break; }
                        if (priority && String.valueOf(view.get("phase")).contains("MAIN") && view.getAsJsonArray("stack").isEmpty()) {
                            int turn = view.get("turn").getAsInt();
                            String spell = spellId == null ? null : "card:" + spellId;
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var creature = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Prudent Fateseer") && !Boolean.FALSE.equals(o.playable())).findFirst();
                            var prepared = decision.options().stream().filter(o -> o.id().equals(spell)).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (!castSpell && prepared.isPresent() && !Boolean.FALSE.equals(prepared.get().playable())) { castSpell = true; choice = prepared.get().id(); }
                            else if (spellId == null && creature.isPresent() && lastCastTurn != turn) { lastCastTurn = turn; choice = creature.get().id(); }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertNotNull(spellId, "Prudent Fateseer entered prepared and named its spell");
            assertTrue(castSpell, "Peer Review was offered from exile");
            assertTrue(unprepared, "Casting Peer Review left Prudent Fateseer unprepared");
            assertTrue(incidents.isEmpty(), "Nothing went wrong: " + incidents);
        }
    }
}
