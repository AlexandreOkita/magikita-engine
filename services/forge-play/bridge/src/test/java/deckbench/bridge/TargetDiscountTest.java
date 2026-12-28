// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Strong Back makes equipping the creature it enchants cost {3} less. Forge prices an ability before its target is chosen,
 * so Pip-Boy 3000 (equip {2}) looked unaffordable to a player without mana, and auto-pass could pass the main phase.
 */
class TargetDiscountTest {
    @Test @Timeout(170) void anEquipFreeOnOneCreatureIsOfferedWithoutMana() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0, stage = 0;
            Card creature = null, pipBoy = null;
            long until = System.currentTimeMillis() + 160000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var first = decision.options().get(0).id();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : first;
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    if (seat == 0) {
                        var view = match.view(0);
                        var me = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
                        var cards = forge.model.FModel.getMagicDb().getCommonCards();
                        var field = me.getZone(ZoneType.Battlefield);
                        boolean ownMain = decision.prompt().startsWith("Priority:") && view.get("activeSeat").getAsInt() == 0 && String.valueOf(view.get("phase")).contains("MAIN");
                        if (stage == 3) {
                            if (pipBoy.getEquipping() == creature) return;
                            assertFalse(decision.prompt().contains("Pay Mana"), "The equip is free: " + decision.prompt());
                            String target = "card:" + creature.getId();
                            if (!decision.prompt().startsWith("Priority:") && decision.options().stream().anyMatch(o -> o.id().equals(target) && !Boolean.TRUE.equals(o.selected()))) choice = target;
                        } else if (ownMain && stage == 0) {
                            creature = Card.fromPaperCard(cards.getCard("Memnite"), me);
                            pipBoy = Card.fromPaperCard(cards.getCard("Pip-Boy 3000"), me);
                            field.add(creature);
                            field.add(pipBoy);
                            // A second creature, where the equip still costs {2}.
                            field.add(Card.fromPaperCard(cards.getCard("Ornithopter"), me));
                            stage = 1;
                        } else if (ownMain) {
                            String id = "card:" + pipBoy.getId();
                            var offer = decision.options().stream().filter(o -> o.id().equals(id)).findFirst();
                            assertTrue(offer.isPresent(), "Pip-Boy has an ability to activate: " + decision.options());
                            if (stage == 1) {
                                assertEquals(Boolean.FALSE, offer.get().playable(), "Without mana or Strong Back, equip {2} cannot be paid");
                                var aura = Card.fromPaperCard(cards.getCard("Strong Back"), me);
                                field.add(aura);
                                aura.attachToEntity(creature, null, true);
                                stage = 2;
                            } else {
                                assertEquals(Boolean.TRUE, offer.get().playable(), "On the enchanted creature the equip costs nothing");
                                choice = id;
                                stage = 3;
                            }
                        }
                    }
                    try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            fail("Stopped at stage " + stage);
        }
    }
}
