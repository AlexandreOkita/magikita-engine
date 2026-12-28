// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Playing the top card of the library. Augur of Autumn shows it to its controller only and lets a land there be played as
 * the land drop; Future Sight shows it to everyone and lets it be cast, an instant at instant speed; Thundermane Dragon
 * shows it to its controller only and lets a creature with power 4 or more be cast. Without such a card the top card is
 * never offered.
 */
class TopOfLibraryTest {
    private static List<String> libraryNames(JsonObject view, int seat) {
        var names = new ArrayList<String>();
        for (var card : view.getAsJsonArray("players").get(seat).getAsJsonObject().getAsJsonObject("Library").getAsJsonArray("cards")) names.add(card.getAsJsonObject().get("name").getAsString());
        return names;
    }

    @Test @Timeout(120) void augurAndFutureSightOfferTheTopCard() throws Exception { landThenInstantFromTheTop("Augur of Autumn"); }
    /** Glarb also casts spells there, but only with mana value 4 or more: that limit is not about the land. */
    @Test @Timeout(120) void glarbPlaysALandFromTheTop() throws Exception { landThenInstantFromTheTop("Glarb, Calamity's Augur"); }
    private static void landThenInstantFromTheTop(String allower) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0, stage = 0;
            int forest = -1;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    var me = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
                    var cards = forge.model.FModel.getMagicDb().getCommonCards();
                    var library = me.getZone(forge.game.zone.ZoneType.Library);
                    if (seat == 0 && prompt.startsWith("Priority:")) {
                        String top = "card:" + library.getCards().get(0).getId();
                        if (stage == 0 && phase.equals("MAIN1")) {
                            assertTrue(decision.options().stream().noneMatch(o -> o.id().equals(top)), "Without " + allower + " the top card is not offered");
                            assertTrue(libraryNames(view, 0).isEmpty(), "Nor seen");
                            me.getZone(forge.game.zone.ZoneType.Battlefield).add(forge.game.card.Card.fromPaperCard(cards.getCard(allower), me));
                            var land = forge.game.card.Card.fromPaperCard(cards.getCard("Forest"), me);
                            library.add(land, 0);
                            forest = land.getId();
                            stage = 1;
                        } else if (stage == 1) {
                            // A fresh priority, after that card arrived: the Forest is seen by its controller alone and offered as the land drop.
                            assertEquals(List.of("Forest"), libraryNames(view, 0), allower + "'s controller sees the top card");
                            assertTrue(libraryNames(match.view(MatchSession.SPECTATOR), 0).isEmpty(), "Nobody else does");
                            assertTrue(libraryNames(match.view(1), 0).isEmpty(), "Nor an opponent");
                            String id = "card:" + forest;
                            var offer = decision.options().stream().filter(o -> o.id().equals(id)).findFirst();
                            assertTrue(offer.isPresent(), "The Forest on top is offered: " + decision.options());
                            assertEquals("play land", offer.get().hint());
                            choice = id;
                            stage = 2;
                        } else if (stage == 2) {
                            assertTrue(me.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream().anyMatch(c -> c.getId() == forest_(decision, me)), "The Forest was played from the top");
                            me.getZone(forge.game.zone.ZoneType.Battlefield).add(forge.game.card.Card.fromPaperCard(cards.getCard("Future Sight"), me));
                            me.getZone(forge.game.zone.ZoneType.Battlefield).add(forge.game.card.Card.fromPaperCard(cards.getCard("Island"), me));
                            library.add(forge.game.card.Card.fromPaperCard(cards.getCard("Opt"), me), 0);
                            stage = 3;
                        } else if (stage == 3) {
                            // Future Sight plays with the top card revealed, and an instant there can be cast on another turn.
                            assertEquals(List.of("Opt"), libraryNames(match.view(MatchSession.SPECTATOR), 0), "Everyone sees the top card");
                            assertTrue(decision.options().stream().anyMatch(o -> o.id().equals(top) && "Opt".equals(o.label())), "Opt on top is offered: " + decision.options());
                            return;
                        }
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("Stopped at stage " + stage);
        }
    }
    /**
     * Thundermane Dragon: its controller alone sees the top card at any time, and a creature with power 4 or more there is
     * offered and cast; a smaller creature on top is seen but not offered.
     */
    @Test @Timeout(120) void thundermaneShowsTheTopCardAndCastsABigCreature() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0, stage = 0, angel = -1;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    var me = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
                    var cards = forge.model.FModel.getMagicDb().getCommonCards();
                    var library = me.getZone(forge.game.zone.ZoneType.Library);
                    var battlefield = me.getZone(forge.game.zone.ZoneType.Battlefield);
                    if (seat == 0 && prompt.startsWith("Priority:")) {
                        String top = "card:" + library.getCards().get(0).getId();
                        if (stage == 0 && phase.equals("MAIN1")) {
                            assertTrue(libraryNames(view, 0).isEmpty(), "Without Thundermane the top card is not seen");
                            battlefield.add(forge.game.card.Card.fromPaperCard(cards.getCard("Thundermane Dragon"), me));
                            for (int i = 0; i < 5; i++) battlefield.add(forge.game.card.Card.fromPaperCard(cards.getCard("Plains"), me));
                            library.add(forge.game.card.Card.fromPaperCard(cards.getCard("Savannah Lions"), me), 0);
                            stage = 1;
                        } else if (stage == 1) {
                            assertEquals(List.of("Savannah Lions"), libraryNames(view, 0), "Thundermane's controller sees the top card");
                            assertTrue(libraryNames(match.view(MatchSession.SPECTATOR), 0).isEmpty(), "Nobody else does");
                            assertTrue(libraryNames(match.view(1), 0).isEmpty(), "Nor an opponent");
                            assertTrue(decision.options().stream().noneMatch(o -> o.id().equals(top)), "A 2-power creature is not offered: " + decision.options());
                            var big = forge.game.card.Card.fromPaperCard(cards.getCard("Serra Angel"), me);
                            library.add(big, 0);
                            angel = big.getId();
                            // Tapping a Plains for mana keeps priority in this main phase, so the next decision sees the Angel.
                            choice = decision.options().stream().filter(o -> "Plains".equals(o.label()) && "activate ability".equals(o.hint())).findFirst().orElseThrow().id();
                            stage = 2;
                        } else if (stage == 2) {
                            assertEquals(List.of("Serra Angel"), libraryNames(view, 0), "The new top card is seen");
                            String id = "card:" + angel;
                            assertTrue(decision.options().stream().anyMatch(o -> o.id().equals(id)), "Serra Angel on top is offered: " + decision.options());
                            choice = id;
                            stage = 3;
                        } else if (stage == 3) {
                            int cast = angel;
                            assertTrue(library.getCards().stream().noneMatch(c -> c.getId() == cast), "Serra Angel left the library");
                            boolean onStack = false;
                            for (var item : match.game().getStack()) onStack |= item.getSourceCard() != null && item.getSourceCard().getId() == cast;
                            assertTrue(onStack || battlefield.getCards().stream().anyMatch(c -> c.getId() == cast), "Serra Angel was cast from the top");
                            return;
                        }
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("Stopped at stage " + stage);
        }
    }
    /** The Forest's id, found again on the battlefield by name: the card keeps its id when it moves. */
    private static int forest_(DecisionChannel.Decision decision, forge.game.player.Player me) {
        return me.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Forest")).mapToInt(forge.game.card.Card::getId).findFirst().orElse(-2);
    }
}
