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
 * Another seat's face-down permanent can be a target, as a manifested card was for Petty Theft (playtest, 2026-11-07).
 * It is offered without its name or picture, and choosing it plays on; before, building the question stopped the game.
 */
class HiddenTargetTest {
    @Test @Timeout(170) void aFaceDownPermanentIsOfferedAsATargetWithoutItsName() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Unsummon", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var incidents = new ArrayList<Incident>();
        int requests = 0, lastLandTurn = -1;
        boolean cast = false, done = false;
        DecisionChannel.Option offered = null;
        Card hidden = null;
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        // The channel can offer priority before the published table
                        // shows the spell. Check the engine stack at this pause too.
                        if (offered != null && priority && match.game().getStack().isEmpty()
                                && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        if (hidden != null && offered == null) {
                            String id = "card:" + hidden.getId();
                            offered = decision.options().stream().filter(o -> o.id().equals(id)).findFirst().orElse(null);
                            if (offered != null) choice = id;
                        }
                        if (!cast && priority && String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Unsummon")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent()) {
                                // The engine waits on this question, so the table can be arranged: Seat1 gets a face-down 2/2.
                                var game = match.game();
                                var other = game.getRegisteredPlayers().get(1);
                                Card card = other.getCardsIn(ZoneType.Library).get(0);
                                card.turnFaceDown(true);
                                hidden = game.getAction().moveToPlay(card, null, null);
                                cast = true; choice = spell.get().id();
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertNotNull(offered, "Unsummon offered the face-down 2/2 as a target");
            assertEquals("Face-down card", offered.label());
            assertNull(offered.card(), "No name for a picture either");
            assertTrue(done, "The game went on after Unsummon resolved");
            assertTrue(match.game().getRegisteredPlayers().get(1).getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isFaceDown), "The face-down card went back to its owner's hand");
            int hiddenId = hidden.getId();
            assertTrue(match.game().getRegisteredPlayers().get(1).getCardsIn(ZoneType.Hand).stream()
                    .anyMatch(card -> card.getId() == hiddenId), "The selected card is in its owner's hand");
            assertTrue(incidents.isEmpty(), "Nothing went wrong: " + incidents);
        }
    }
}
