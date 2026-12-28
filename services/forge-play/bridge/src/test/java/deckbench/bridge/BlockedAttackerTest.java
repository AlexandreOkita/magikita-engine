// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** An attacker stays blocked for the rest of combat, and the table is told so after its blockers are gone. */
class BlockedAttackerTest {
    @Test @Timeout(120) void anAttackerStaysBlockedOnceItsBlockersLeave() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    if (seat == 0 && decision.prompt().startsWith("Priority:") && phase.equals("MAIN1")) {
                        var players = new ArrayList<>(match.game().getRegisteredPlayers());
                        check(players);
                        return;
                    }
                    var first = decision.options().get(0).id();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : first;
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(10);
            }
            fail("Seat 0 never reached its main phase");
        }
    }
    private static void check(List<forge.game.player.Player> players) {
        var me = players.get(0); var them = players.get(1);
        var giant = put(me, "Hill Giant", ZoneType.Battlefield);
        var bears = put(me, "Grizzly Bears", ZoneType.Battlefield);
        var wall = put(them, "Wall of Stone", ZoneType.Battlefield);
        var combat = new Combat(me);
        combat.addAttacker(giant, them);
        combat.addAttacker(bears, them);
        // Being declared: a block can still be taken back.
        combat.addBlocker(giant, wall);
        assertEquals("[{\"attacker\":" + giant.getId() + ",\"defenderSeat\":1,\"blockers\":[" + wall.getId() + "]},{\"attacker\":" + bears.getId() + ",\"defenderSeat\":1,\"blockers\":[]}]", MatchSession.attacks(combat, players).toString());
        // Declared, as Forge records it, and then the only blocker leaves combat.
        combat.setBlocked(giant, true);
        combat.setBlocked(bears, false);
        combat.removeFromCombat(wall);
        var attacks = MatchSession.attacks(combat, players);
        assertEquals(0, attacks.get(0).getAsJsonObject().getAsJsonArray("blockers").size());
        assertTrue(attacks.get(0).getAsJsonObject().get("blocked").getAsBoolean(), "Still blocked with no blocker left");
        assertFalse(attacks.get(1).getAsJsonObject().has("blocked"), "Never blocked");
    }
    private static Card put(forge.game.player.Player me, String name, ZoneType zone) {
        var paper = forge.model.FModel.getMagicDb().getCommonCards().getCard(name);
        assertNotNull(paper, name);
        var card = Card.fromPaperCard(paper, me);
        me.getZone(zone).add(card);
        return card;
    }
}
