// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.game.*;
import forge.game.ability.AbilityFactory;
import forge.game.card.*;
import forge.game.player.*;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PlayerPickTest {
    private Player me, foe;
    private Card gluntch;

    @BeforeEach void table() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var players = new ArrayList<RegisteredPlayer>();
        for (String name : List.of("Ana", "Bia")) players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi(name, null)));
        var rules = new GameRules(GameType.Commander);
        var game = new Game(players, rules, new Match(rules, players, "Picks"));
        me = game.getPlayers().get(0); foe = game.getPlayers().get(1);
        gluntch = CardFactory.getCard(FModel.getMagicDb().getCommonCards().getCard("Gluntch, the Bestower"), me, game);
        me.getZone(ZoneType.Battlefield).add(gluntch);
    }
    private String told(String step, Player chosen, Player viewer) {
        var sa = AbilityFactory.getAbility(gluntch, step);
        sa.setActivatingPlayer(me);
        gluntch.setChosenPlayer(chosen);
        gluntch.addRemembered(chosen);
        return PlayerPick.told(sa, viewer);
    }
    @Test void aPickSaysWhatItIsFor() {
        String counters = "put two +1/+1 counters on a creature they control";
        assertEquals("You chose yourself to " + counters, told("TrigChoosePlayer1", me, me));
        assertEquals("Ana chose themselves to " + counters, told("TrigChoosePlayer1", me, foe));
        gluntch.clearRemembered();
        assertEquals("Ana chose you to " + counters, told("TrigChoosePlayer1", foe, foe));
        assertEquals("You chose Bia to " + counters, told("TrigChoosePlayer1", foe, me));
    }
    @Test void thePlayerLeftOverIsNamedThoughNobodyWasAsked() {
        gluntch.addRemembered(me);
        assertEquals("Bia was the only player left to draw a card", told("TrigChoosePlayer2", foe, me));
        assertEquals("You were the only player left to draw a card", told("TrigChoosePlayer2", foe, foe));
    }
    @Test void aQuestionWithoutAPurposeKeepsForgesWords() {
        var sa = AbilityFactory.getAbility("DB$ ChoosePlayer | Choices$ Player.Opponent | ChoiceTitle$ Choose an opponent", gluntch);
        sa.setActivatingPlayer(me); gluntch.setChosenPlayer(foe);
        assertNull(PlayerPick.told(sa, me)); assertNull(PlayerPick.told(null, me));
    }
}
