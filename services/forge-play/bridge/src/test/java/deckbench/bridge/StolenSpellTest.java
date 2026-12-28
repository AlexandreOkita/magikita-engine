// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A spell castable only by spending mana as though it were another color keeps the player's priority (ConvertedMana). */
class StolenSpellTest {
    @Test @Timeout(120) void aStolenSpellPaidWithAnyColorCountsAsUsable() throws Exception {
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
                        var gui = new HumanGui((forge.player.PlayerControllerHuman) players.get(0).getController(), new DecisionChannel(), () -> {}, () -> {}, error -> {}, step -> false, () -> false);
                        assertEquals(true, steal(players.get(0), players.get(1), "Gonti, Lord of Luxury", null, "Divination", false, card -> gui.responses().contains("Divination")), "The table counts it too");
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
        for (int i = 0; i < 4; i++) put(me, "Plains", ZoneType.Battlefield);
        for (boolean faceDown : new boolean[] {false, true}) {
            String how = faceDown ? " face down" : " face up";
            // Any type and any color, said by the card that stole it.
            for (String thief : List.of("Gonti, Lord of Luxury", "Siphon Insight")) {
                assertEquals(true, usable(me, them, thief, null, "Divination", faceDown), thief + how);
                assertEquals(true, usable(me, them, thief, null, "Hill Giant", faceDown), thief + how);
                assertEquals(false, usable(me, them, thief, null, "Air Elemental", faceDown), "Four lands do not pay five" + how);
                assertEquals(false, usable(me, them, thief, null, "Doom Blade", faceDown), "No creature to target" + how);
            }
            // Praetor's Grasp lets the card be cast but not with any color.
            assertEquals(false, usable(me, them, "Praetor's Grasp", null, "Divination", faceDown), "Plains make no blue" + how);
            // Said by a permanent, which asks for cards its player controls but does not own.
            assertEquals(true, usable(me, them, "Praetor's Grasp", "Nathan Drake, Treasure Hunter", "Divination", faceDown), "Nathan Drake" + how);
            // Said for one kind of card only.
            assertEquals(true, usable(me, them, "Praetor's Grasp", "Vizier of the Menagerie", "Hill Giant", faceDown), "Vizier" + how);
            assertEquals(false, usable(me, them, "Praetor's Grasp", "Vizier of the Menagerie", "Divination", faceDown), "Vizier converts for creatures" + how);
        }
        // A card of the player's own, in hand.
        var divination = put(me, "Divination", ZoneType.Hand);
        assertEquals(Set.of(), ConvertedMana.usable(me, List.of(divination)));
        var lattice = put(me, "Mycosynth Lattice", ZoneType.Battlefield);
        assertEquals(Set.of(divination.getId()), ConvertedMana.usable(me, List.of(divination)));
        lattice.getZone().remove(lattice);
        // Looking left no conversion behind, nothing tapped, and the player's own controller in place.
        assertEquals(Set.of(), ConvertedMana.usable(me, List.of(divination)));
        assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped));
        assertNull(me.getControllingPlayer());
    }
    /** Steals this card with the effect the thief leaves, and tells whether it counts as something the player can use. */
    private static boolean usable(forge.game.player.Player me, forge.game.player.Player them, String thief, String helper, String stolen, boolean faceDown) {
        return steal(me, them, thief, helper, stolen, faceDown, card -> ConvertedMana.usable(me, List.of(card)).contains(card.getId()));
    }
    private static boolean steal(forge.game.player.Player me, forge.game.player.Player them, String thief, String helper, String stolen, boolean faceDown, java.util.function.Predicate<Card> check) {
        var made = new ArrayList<Card>();
        if (helper != null) made.add(put(me, helper, ZoneType.Battlefield));
        var card = put(them, stolen, ZoneType.Exile);
        made.add(card);
        if (faceDown) { card.turnFaceDown(true); card.addMayLookFaceDownExile(me); }
        // Gone once it has done its part: in play it would be a target.
        var host = put(me, thief, ZoneType.Exile);
        made.add(host);
        host.addRemembered(card);
        var effect = forge.game.ability.AbilityFactory.getAbility(host, "DBEffect");
        effect.setActivatingPlayer(me);
        effect.setSubAbility(null);
        forge.game.ability.AbilityUtils.resolve(effect);
        me.getGame().getAction().checkStaticAbilities();
        assertTrue(me.getCardsIn(ZoneType.Flashback).contains(card), "The effect lets the player cast " + stolen);
        boolean result = check.test(card);
        for (var each : made) each.getZone().remove(each);
        for (var each : new ArrayList<>(me.getCardsIn(ZoneType.Command))) if (each.isImmutable() && each.getName().contains("Effect")) each.getZone().remove(each);
        me.getGame().getAction().checkStaticAbilities();
        return result;
    }
    private static Card put(forge.game.player.Player me, String name, ZoneType zone) {
        var paper = forge.model.FModel.getMagicDb().getCommonCards().getCard(name);
        assertNotNull(paper, name);
        var card = Card.fromPaperCard(paper, me);
        me.getZone(zone).add(card);
        return card;
    }
}
