// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.cost.CostAdjustment;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Undoing (a bot trying a line on the real game, or the table going back in time) keeps what died this turn: Grim Reaper's
 * Sprint, which costs {3} less with morbid, costs the same before and after a turn that was tried and taken back.
 */
class UndoDeathsTest {
    private static int cost(Player me, Card sprint) {
        var spell = sprint.getFirstSpellAbility();
        spell.setActivatingPlayer(me);
        var cost = new ManaCostBeingPaid(spell.getPayCosts().getTotalMana());
        CostAdjustment.adjust(cost, spell, me, null, true, false);
        return cost.getConvertedManaCost();
    }
    private static void undo(GameMemento memento) {
        assertTrue(memento.restore());
        assertTrue(memento.problems.isEmpty(), () -> "" + memento.problems);
    }

    @Test @Timeout(180) void whatDiedThisTurnSurvivesAnUndo() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Mountain", 99));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            long until = System.currentTimeMillis() + 50000;
            while (IntStream.range(0, 4).allMatch(i -> match.channel(i).pending() == null) && System.currentTimeMillis() < until) Thread.sleep(5);
            var game = match.game();
            var me = game.getRegisteredPlayers().get(0);
            var foe = game.getRegisteredPlayers().get(1);
            var db = forge.model.FModel.getMagicDb().getCommonCards();
            var sprint = CardFactory.getCard(db.getCard("Grim Reaper's Sprint"), me, game);
            me.getZone(ZoneType.Hand).add(sprint);
            var bears = game.getAction().moveToPlay(CardFactory.getCard(db.getCard("Grizzly Bears"), foe, game), null, null);
            assertEquals(5, cost(me, sprint));

            var alive = GameMemento.capture(game);
            game.getAction().moveToGraveyard(bears, null);
            assertEquals(2, cost(me, sprint), "A creature that died, whoever owned it, counts for morbid");

            var dead = GameMemento.capture(game);
            for (var player : game.getRegisteredPlayers()) player.onCleanupPhase();
            assertEquals(5, cost(me, sprint), "The next turn starts without deaths");
            undo(dead);
            assertEquals(2, cost(me, sprint), "The turn taken back still has its death");
            assertEquals(1, foe.getZone(ZoneType.Graveyard).getCardsAddedThisTurn(ZoneType.Battlefield).size());

            undo(alive);
            assertEquals(5, cost(me, sprint), "A death that was taken back never happened");

            // The same undo brings back the effects waiting for a later phase, kept in the same kind of map.
            var ran = new int[1];
            alive = GameMemento.capture(game);
            game.getCleanup().addUntil(me, () -> ran[0]++);
            undo(alive);
            game.getCleanup().executeUntil(me);
            assertEquals(0, ran[0], "An effect that was taken back does not end later");
        }
    }
}
