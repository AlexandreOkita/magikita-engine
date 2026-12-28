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
 * Abstract Performance lets its caster cast a spell from the pile the opponent left, which may be the face-down one
 * (playtest, 2026-12-12). Its cards are offered by name and picture; before, every one was a blank box.
 * The opponent who chooses between the piles never reads the face-down one, in the question or on the table.
 */
class FaceDownPileTest {
    @Test @Timeout(170) void theCasterReadsTheFaceDownPileTheyChooseFrom() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Abstract Performance", 20), new MatchSession.CardEntry("Opt", 19));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var incidents = new ArrayList<Incident>();
        int requests = 0;
        boolean arranged = false, cast = false;
        DecisionChannel.Option pile = null;
        List<DecisionChannel.Option> offered = null;
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (offered == null && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && offered == null; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var faceDown = decision.options().stream().filter(o -> o.label().startsWith("Pile ") && o.label().contains("face-down")).findFirst();
                    if (faceDown.isPresent()) {
                        // The opponent bins the face-up pile, which leaves the face-down one to the caster.
                        pile = faceDown.get();
                        assertNotEquals(0, index, "An opponent chooses");
                        var secret = match.game().getRegisteredPlayers().get(0).getCardsIn(ZoneType.Exile).stream().filter(Card::isFaceDown).toList();
                        assertEquals(4, secret.size(), "The face-down pile is in exile");
                        for (int viewer = 1; viewer < 4; viewer++) for (Card card : secret) {
                            var seen = cardIn(match.view(viewer), card.getId());
                            if (seen != null) assertEquals("Face-down card", seen.get("name").getAsString(), "Seat" + viewer + " does not read it");
                        }
                        choice = decision.options().stream().filter(o -> !o.label().contains("face-down")).findFirst().orElseThrow().id();
                    } else if (index == 0 && decision.prompt().contains("Select a card to play")) {
                        offered = decision.options();
                        break;
                    } else if (index == 0 && !cast && decision.prompt().startsWith("Priority:") && String.valueOf(match.view(0).get("phase")).contains("MAIN")) {
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Abstract Performance")).findFirst();
                        if (!arranged && land.isPresent()) {
                            // The engine waits on this question, so the table can be arranged: the mana, the spell and the two piles.
                            var game = match.game();
                            var me = game.getRegisteredPlayers().get(0);
                            for (Card card : named(me, "Island", 6)) game.getAction().moveToPlay(card, null, null);
                            for (Card card : named(me, "Abstract Performance", 1)) game.getAction().moveToHand(card, null);
                            for (Card card : named(me, "Island", 4)) game.getAction().moveToLibrary(card, 0, null);
                            for (Card card : named(me, "Opt", 4)) game.getAction().moveToLibrary(card, 0, null);
                            arranged = true; choice = land.get().id();
                        } else if (arranged && spell.isPresent()) { cast = true; choice = spell.get().id(); }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(cast, "Abstract Performance was cast");
            assertNotNull(pile, "The opponent chose between the piles");
            assertFalse(pile.label().contains("Opt"), "The opponent does not read the face-down pile: " + pile.label());
            assertNotNull(offered, "The caster was asked which card to play");
            var cards = offered.stream().filter(o -> o.card() != null).toList();
            assertEquals(4, cards.size(), "Every card of the pile has a picture: " + offered);
            assertTrue(cards.stream().allMatch(o -> o.label().equals("Opt") && o.card().equals("Opt")), "Each is named: " + offered);
            assertTrue(incidents.isEmpty(), "Nothing went wrong: " + incidents);
        }
    }
    /** The card with this id anywhere in a view, or null when the view leaves it out. */
    private static com.google.gson.JsonObject cardIn(com.google.gson.JsonElement in, int id) {
        if (in.isJsonArray()) { for (var each : in.getAsJsonArray()) { var found = cardIn(each, id); if (found != null) return found; } return null; }
        if (!in.isJsonObject()) return null;
        var object = in.getAsJsonObject();
        if (object.has("name") && object.has("faceDown") && object.get("id").getAsInt() == id) return object;
        for (var entry : object.entrySet()) { var found = cardIn(entry.getValue(), id); if (found != null) return found; }
        return null;
    }
    private static List<Card> named(forge.game.player.Player player, String name, int count) {
        return player.getCardsIn(ZoneType.Library).stream().filter(c -> c.getName().equals(name)).limit(count).toList();
    }
}
