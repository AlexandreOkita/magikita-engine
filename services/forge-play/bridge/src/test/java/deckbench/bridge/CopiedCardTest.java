// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A Clone that took after another creature tells the table which card it really is, for as long as it is a copy. */
class CopiedCardTest {
    @Test @Timeout(180) void aCloneSaysWhatItReallyIs() throws Exception {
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
            java.util.function.Function<String, Card> enter = name -> {
                var card = CardFactory.getCard(db.getCard(name), me, game);
                me.getZone(ZoneType.Battlefield).add(card);
                return card;
            };
            var elves = enter.apply("Llanowar Elves");
            var clone = enter.apply("Clone");
            assertNull(MatchSession.realName(elves));
            assertNull(MatchSession.realName(clone), "A Clone that copied nothing is itself");

            long when = game.getNextTimestamp();
            clone.addCloneState(CardFactory.getCloneStates(elves, clone, clone.getReplacementEffects().get(0)), when);
            assertEquals("Llanowar Elves", clone.getName());
            assertEquals("Clone", MatchSession.realName(clone));
            assertNull(MatchSession.realName(elves), "The original is no copy");

            clone.removeCloneState(when);
            assertNull(MatchSession.realName(clone));
        }
    }
}
