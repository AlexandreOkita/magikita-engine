// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A Vampire that Clavileño made a Demon tells the table the type and the ability it gained, and who gave them. */
class GrantedAbilitiesTest {
    @Test @Timeout(180) void clavilenosGiftIsTold() throws Exception {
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
                var card = forge.game.card.CardFactory.getCard(db.getCard(name), me, game);
                me.getZone(ZoneType.Battlefield).add(card);
                return card;
            };
            var clavileno = enter.apply("Clavileño, First of the Blessed");
            var vampire = enter.apply("Vampire of the Dire Moon");
            var none = new TreeMap<Long, String>();
            assertEquals(0, MatchSession.grantedJson(vampire, none).size());
            assertEquals(0, MatchSession.gainedTypesJson(vampire).size());

            var gift = clavileno.getTriggers().get(0).ensureAbility();
            gift.setActivatingPlayer(me);
            gift.getTargets().add(vampire);
            gift.resolve();

            var granted = MatchSession.grantedJson(vampire, none);
            assertEquals(1, granted.size(), granted.toString());
            var ability = granted.get(0).getAsJsonObject();
            assertEquals("Clavileño, First of the Blessed", ability.get("source").getAsString());
            assertTrue(ability.get("text").getAsString().startsWith("When this creature dies, draw a card"), ability.toString());
            assertEquals("[\"Demon\"]", MatchSession.gainedTypesJson(vampire).toString());
            assertEquals(0, MatchSession.grantedJson(clavileno, none).size(), "Its own text is printed, not granted");
        }
    }
}
