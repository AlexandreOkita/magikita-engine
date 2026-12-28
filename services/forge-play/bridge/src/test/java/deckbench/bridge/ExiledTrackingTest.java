// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A card in exile is tucked under the permanent that exiled it only when that permanent's text keeps track of it.
 * Amphin Mutineer exiles a creature for good, so the creature goes to its owner's exile on its own.
 */
class ExiledTrackingTest {
    @Test @Timeout(60) void onlyPermanentsThatTrackWhatTheyExiledKeepIt() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 99));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            long until = System.currentTimeMillis() + 50000;
            while (match.channel(0).pending() == null && System.currentTimeMillis() < until) Thread.sleep(5);
            var game = match.game();
            var me = game.getRegisteredPlayers().get(0);
            var db = forge.model.FModel.getMagicDb().getCommonCards();
            java.util.function.Function<String, Card> card = name -> forge.game.card.CardFactory.getCard(db.getCard(name), me, game);
            var exiled = card.apply("Llanowar Elves");
            assertFalse(MatchSession.tracksExiled(card.apply("Amphin Mutineer"), exiled), "Amphin Mutineer exiles for good");
            assertTrue(MatchSession.tracksExiled(card.apply("Oblivion Ring"), exiled), "Oblivion Ring returns the exiled card");
            assertTrue(MatchSession.tracksExiled(card.apply("Banishing Light"), exiled), "Banishing Light exiles until it leaves");
            assertTrue(MatchSession.tracksExiled(card.apply("Currency Converter"), exiled), "Currency Converter counts what it exiled");
            var hunter = card.apply("Fiend Hunter");
            assertFalse(MatchSession.tracksExiled(hunter, exiled), "Fiend Hunter remembers nothing yet");
            hunter.addRemembered(exiled);
            assertTrue(MatchSession.tracksExiled(hunter, exiled), "Fiend Hunter remembers the creature it exiled");
        }
    }
}
