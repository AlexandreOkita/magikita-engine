package rl.play;

import deckbench.bridge.HeadlessPlatform;
import forge.StaticData;
import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityFactory;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetChoices;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Positions from the Massimo 2v2 review, using the actual Forge card scripts and targeting restrictions. */
class MassimoDecisionsTest {
    private Player me, ally, opponent;
    private OurAi ai;

    @BeforeAll static void initialize() {
        final String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to run Forge integration tests");
        HeadlessPlatform.initialize(assets);
    }

    @BeforeEach void setup() {
        final List<RegisteredPlayer> seats = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final RegisteredPlayer seat = new RegisteredPlayer(new Deck("Deck" + i));
            seat.setPlayer(new LobbyPlayerAi("P" + i, Set.of()));
            seat.setTeamNumber(i % 2);
            seats.add(seat);
        }
        final Game game = new Match(new GameRules(GameType.Commander), seats, "Massimo").createGame();
        me = game.getRegisteredPlayers().get(0);
        opponent = game.getRegisteredPlayers().get(1);
        ally = game.getRegisteredPlayers().get(2);
        ai = new OurAi(game, me, me.getLobbyPlayer());
        me.setStartingLife(40);
    }

    private Card put(Player p, String name, ZoneType zone) {
        final Card c = Card.fromPaperCard(StaticData.instance().getCommonCards().getCard(name), p);
        p.getZone(zone).add(c);
        c.setSickness(false);
        return c;
    }

    private SpellAbility spell(Player player, String name) {
        final SpellAbility sa = put(player, name, ZoneType.Hand).getFirstSpellAbility();
        sa.setActivatingPlayer(player);
        return sa;
    }

    private List<Integer> modeCounts(String name) {
        me.getGame().getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 13);
        final Card card = put(me, name, ZoneType.Hand);
        final RlController ctl = new RlController(me.getGame(), me, me.getLobbyPlayer(), null, new RlController.Stats());
        return new Variants(ctl, me).candidates(card).stream()
                .filter(sa -> sa.getApi() == ApiType.Charm)
                .map(sa -> sa.getChosenList().size()).toList();
    }

    @Test void freeRemovalModesReachSearchBeforeTheMainPhaseCutoff() {
        put(opponent, "Sol Ring", ZoneType.Battlefield);
        put(opponent, "Llanowar Elves", ZoneType.Battlefield);
        put(opponent, "Rhystic Study", ZoneType.Battlefield);
        put(opponent, "Island", ZoneType.Battlefield);
        put(ally, "Jace Beleren", ZoneType.Battlefield);
        // The ally's planeswalker must stay out, and smaller combinations remain available.
        assertEquals(List.of(4, 3, 3, 3, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1), modeCounts("Casualties of War"));
        assertEquals(List.of(2, 1, 1), modeCounts("Crush Contraband"));
    }

    @Test void escalateStillTriesSingleModesFirst() {
        put(opponent, "Llanowar Elves", ZoneType.Battlefield);
        final List<Integer> counts = modeCounts("Collective Brutality");
        assertTrue(counts.contains(3));
        assertEquals(1, counts.get(0));
    }

    private SpellAbility fetch(String name) {
        return activation(name, ApiType.ChangeZone);
    }

    private SpellAbility activation(String name, ApiType api) {
        for (SpellAbility sa : put(me, name, ZoneType.Battlefield).getSpellAbilities()) {
            if (sa.getApi() == api) {
                sa.setActivatingPlayer(me);
                return sa;
            }
        }
        throw new AssertionError(name);
    }

    private void addTokenTrigger(Player controller) {
        final Card host = put(controller, "Scute Swarm", ZoneType.Battlefield);
        final var trigger = host.getTriggers().get(0);
        final SpellAbility effect = AbilityFactory.getAbility(host.getSVar(trigger.getParam("Execute")), host);
        final SpellAbility ability = new WrappedAbility(trigger, effect, controller);
        ability.setActivatingPlayer(controller);
        controller.getGame().getStack().add(ability);
    }

    @Test void repeatedTriggersRequireOneNewTokenAndTheSameResponseWindow() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, ally, false, 9);
        final SpellAbility response = spell(me, "Opt");
        final Decision d = new Decision("PRIORITY").add("pass").add("cast", "1", "Opt", null, null, response);
        for (int i = 0; i < 3; i++) { addTokenTrigger(ally); }
        final var before = Tab.TriggerPass.capture(game, me, d, new String[2]);
        assertNotNull(before);
        assertNull(Tab.TriggerPass.capture(game, opponent, d, new String[2]));
        game.getStack().remove(game.getStack().peek());
        assertFalse(before.continues(game, me, Tab.TriggerPass.capture(game, me, d, new String[2])));
        final Card token = put(ally, "Scute Swarm", ZoneType.Battlefield);
        token.setGamePieceType(forge.card.GamePieceType.TOKEN);
        final var after = Tab.TriggerPass.capture(game, me, d, new String[2]);
        assertTrue(before.continues(game, me, after));
        assertFalse(before.continues(game, me, Tab.TriggerPass.capture(game, me, d, new String[]{null, "filtered"})));
        put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        assertFalse(before.continues(game, me, Tab.TriggerPass.capture(game, me, d, new String[2])));
        game.getStack().remove(game.getStack().peek());
        assertNull(Tab.TriggerPass.capture(game, me, d, new String[2]));
    }

    @Test void triggerPassNeverDiscardsAComparison() {
        assertTrue(Tab.TriggerPass.unopposedPass(java.util.Arrays.asList(101.0, null), false));
        assertTrue(Tab.TriggerPass.unopposedPass(java.util.Arrays.asList(null, null), true));
        assertFalse(Tab.TriggerPass.unopposedPass(java.util.Arrays.asList(0.5, null), false));
        assertFalse(Tab.TriggerPass.unopposedPass(List.of(101.0, 100.0), false));
        assertFalse(Tab.TriggerPass.unopposedPass(List.of(0.5, 0.3), true));
    }

    @Test void stackInteractionInterruptsTriggerPasses() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 9);
        addTokenTrigger(me);
        addTokenTrigger(me);
        final Decision d = new Decision("PRIORITY").add("pass").add("cast", "1", "Stifle", null, null, spell(me, "Stifle"));
        assertNull(Tab.TriggerPass.capture(game, me, d, new String[2]));
        game.getStack().add(spell(opponent, "Opt"));
        assertNull(Tab.TriggerPass.capture(game, me, new Decision("PRIORITY").add("pass"), new String[1]));
    }

    @Test void gangBlocksCompareTheDamageLeftForTheSecondBlocker() {
        final Game game = me.getGame();
        me.setLife(40, null);
        final Card attacker = put(opponent, "Centaur Courser", ZoneType.Battlefield);
        final Card small = put(me, "Llanowar Elves", ZoneType.Battlefield);
        final Card first = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final Card second = put(me, "Grizzly Bears", ZoneType.Battlefield);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opponent, false, 9);
        final Combat combat = new Combat(opponent);
        game.getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, me);

        assertTrue(OurAi.gangLoss(me, attacker, List.of(small, first), combat)
                > OurAi.gangLoss(me, attacker, List.of(first, second), combat));
        OurAi.block2(me, combat);
        assertEquals(Set.of(first, second), Set.copyOf(combat.getBlockers(attacker)));
    }

    @Test void testingAnotherBlockerKeepsExistingAssignmentsAndChecksWither() {
        final Game game = me.getGame();
        final Card attacker = put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        final Card wall = put(me, "Wall of Omens", ZoneType.Battlefield);
        final Card wither = put(me, "Boggart Ram-Gang", ZoneType.Battlefield);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opponent, false, 9);
        final Combat combat = new Combat(opponent);
        game.getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, me);
        combat.addBlocker(attacker, wall);
        assertTrue(OurAi.gangKills(me, attacker, wall, wither, combat));
        assertEquals(List.of(wall), List.copyOf(combat.getBlockers(attacker)));
    }

    @Test void temporaryEvasionUsesTheGrantedEffectEvenWithoutAnAiHint() {
        assertTrue(Tab.evasionOnly(activation("Rogue's Passage", ApiType.Effect)));
        final SpellAbility evade = activation("Jefferies Tube", ApiType.Effect);
        assertTrue(Tab.evasionOnly(evade));
        evade.putParam("Triggers", "OtherEffect");
        assertFalse(Tab.evasionOnly(evade));
        assertFalse(Tab.evasionOnly(activation("Jefferies Tube", ApiType.Draw)));
    }

    @Test void chargeNeedsAnOutletAndPrefersTheArtifactThatUsesIt() {
        final SpellAbility place = activation("Jefferies Tube", ApiType.PutCounter);
        final Card rock = put(me, "Sol Ring", ZoneType.Battlefield);
        assertFalse(TgtInert.usesCharge(place.getHostCard()));
        assertFalse(TgtInert.usesCharge(rock));
        assertTrue(TgtInert.unusedCharge(me, place));
        final Card ship = put(me, "Starship Enterprise", ZoneType.Battlefield);
        assertFalse(TgtInert.unusedCharge(me, place));
        assertTrue(TgtInert.usesCharge(ship));
        assertTrue(TgtInert.usesCharge(put(me, "Everflowing Chalice", ZoneType.Battlefield)));
        assertTrue(TgtInert.usesCharge(put(me, "Magistrate's Scepter", ZoneType.Battlefield)));
        assertTrue(RlController.safeTargets(me, place));
        assertTrue(TgtInert.usesCharge(place.getTargets().getFirstTargetedCard()));
    }

    @Test void unrelatedSpellsDoNotGiveCountersAUse() {
        final SpellAbility place = activation("Coretapper", ApiType.PutCounter);
        me.getGame().getStack().add(spell(ally, "Arcane Signet"));
        assertTrue(TgtInert.unusedCharge(me, place));
        me.getGame().getStack().add(spell(opponent, "Opt"));
        assertFalse(TgtInert.unusedCharge(me, place));
    }

    @Test void countersCanPayForOtherAbilitiesAndPowerCountersWorkOnTheirOwn() {
        final SpellAbility place = activation("Coretapper", ApiType.PutCounter);
        assertTrue(TgtInert.unusedCharge(me, place));
        put(me, "Power Conduit", ZoneType.Battlefield);
        assertFalse(TgtInert.unusedCharge(me, place));
        assertFalse(TgtInert.placesCharge(activation("Gavony Township", ApiType.PutCounterAll)));
    }

    @Test void equipDrawsDependOnTheOtherBearersAndWhoCanAttack() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 9);
        final Card first = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final Card second = put(me, "Serra Angel", ZoneType.Battlefield);
        final Card left = put(me, "Starfleet Communicator", ZoneType.Battlefield);
        final Card right = put(me, "Starfleet Communicator", ZoneType.Battlefield);
        // Use an unqualified attachment check so the fixture also runs on stock Forge.
        // RulesScanTest covers the qualified filter in the patched engine.
        left.setSVar("X", "Count$Valid Creature.Other+YouCtrl+equipped");
        right.setSVar("X", "Count$Valid Creature.Other+YouCtrl+equipped");
        left.attachToEntity(first, null);
        right.attachToEntity(first, null);
        game.getAction().checkStaticAbilities();
        assertEquals(0, Lines.Resources.attackDraws(me));
        right.attachToEntity(second, null);
        game.getAction().checkStaticAbilities();
        assertEquals(2, Lines.Resources.attackDraws(me));
        second.setSickness(true);
        assertEquals(1, Lines.Resources.attackDraws(me));
    }

    @Test void flashCountersKeepTheirResponseValueBeforeAnOpponentCasts() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 9);
        final SpellAbility dragon = spell(me, "Transcendent Dragon");
        final SpellAbility snake = spell(me, "Mystic Snake");
        assertEquals(1, Tab.reservedCounters(me, dragon));
        assertEquals(1, Tab.reservedCounters(me, snake));
        assertEquals(0, Tab.reservedCounters(me, spell(me, "Snapcaster Mage")));
        assertEquals(2, Tab.reservedCounters(me, spell(me, "Sublime Epiphany")));
        assertEquals(1, Tab.reservedCounters(me, spell(me, "Cryptic Command")));

        assertTrue(PosLab.restoreStack(game, "2|S|Serra Angel|-1||spell"));
        assertTrue(Tab.countersOnlyAllyOnStack(game, me, dragon));
        assertEquals(0, Tab.maxCounterableOppStackCmc(game, me, dragon));
        assertTrue(PosLab.restoreStack(game, "1|S|Wrath of God|-1||spell"));
        assertFalse(Tab.countersOnlyAllyOnStack(game, me, dragon));
        assertEquals(4, Tab.maxCounterableOppStackCmc(game, me, dragon));
        assertEquals(4, Tab.maxCounterableOppStackCmc(game, me, snake));
    }

    @Test void uncounterableSpellsDoNotIncreaseTheValueOfAFlashCounter() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, opponent, false, 9);
        assertTrue(PosLab.restoreStack(game, "1|S|Carnage Tyrant|-1||spell"));
        assertEquals(0, Tab.maxCounterableOppStackCmc(game, me, spell(me, "Transcendent Dragon")));
    }

    @Test void modalSpellsOnlyGetCreditForCardsActuallyReplaced() {
        me.getGame().getPhaseHandler().setPlayerTurn(me);
        final SpellAbility epiphany = spell(me, "Sublime Epiphany");
        final SpellAbility other = spell(me, "Izzet Charm");
        final int id = epiphany.getHostCard().getId();
        final Lines.Resources before = Lines.Resources.measure(me, id);
        me.getZone(ZoneType.Hand).remove(epiphany.getHostCard());
        put(me, "Transcendent Dragon", ZoneType.Battlefield).setGamePieceType(forge.card.GamePieceType.TOKEN);
        final Lines.Resources copy = Lines.Resources.measure(me, id);
        assertEquals(1, before.exchangeCost(copy, 0, epiphany));
        assertEquals(0, before.exchangeCost(copy, 0, other));
        put(me, "Island", ZoneType.Hand);
        assertEquals(0, before.exchangeCost(Lines.Resources.measure(me, id), 0, epiphany));
    }

    @Test void castingAPermanentDoesNotAuthorizeAPassOverItsAbilities() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 9);
        final Card walker = put(me, "Jace, Multiverse Architect", ZoneType.Battlefield);
        final Decision cast = new Decision("PRIORITY").add("pass")
                .add("cast", "1", walker.getName(), null, null, walker.getFirstSpellAbility());
        final Decision next = new Decision("PRIORITY").add("pass");
        for (SpellAbility ability : walker.getSpellAbilities()) {
            if (ability.isPwAbility()) { next.add("act", "1", walker.getName(), null, null, ability); }
        }
        assertEquals(3, next.opts.size());
        assertNotEquals(Reuse.planOption(next.opts.get(1)), Reuse.planOption(next.opts.get(2)));
        assertTrue(next.opts.stream().skip(1).anyMatch(o -> Tab.revealsPermanent((SpellAbility) o.ref)));
        final var plan = List.<Object[]>of(new Object[]{"MAIN1", -1, false, Reuse.stateSig(me)});
        final Object[] saved = Reuse.PLANS.put(me.getId(), new Object[]{plan, 0, game.getPhaseHandler().getTurn(),
                Double.POSITIVE_INFINITY, 2, Set.of(Reuse.planOption(cast.opts.get(1)))});
        try {
            assertEquals(0, Reuse.execIdx(game, me, cast, new String[2], true, null));
            assertEquals(-1, Reuse.execIdx(game, me, next, new String[3], true, null));
        } finally {
            if (saved == null) { Reuse.PLANS.remove(me.getId()); }
            else { Reuse.PLANS.put(me.getId(), saved); }
        }
    }

    @Test void earlyManaNeedsUsableLandsAndCastableFixing() {
        me.addCommander(put(me, "Commander Spock", ZoneType.Command));
        final List<Card> hand = new ArrayList<>();
        for (String name : List.of("Plains", "Plains", "Temple of the False God", "Sol Ring",
                "Starfleet Communicator", "Cultivate", "Reality Shift")) {
            hand.add(put(me, name, ZoneType.Hand));
        }
        final Trees model = Trees.get(TabAgent.modelPath("data/models/mulligan_cmd_value.txt").toString()).require(KeepCmd.NAMES);
        final KeepCmd.DeckCtx deck = KeepCmd.deckCtx(me, hand);
        final int[] rows = hand.stream().mapToInt(c -> K2.rowOf(c.getName())).toArray();
        final float[] f = KeepCmd.row(rows, false, deck);
        final var columns = java.util.Arrays.asList(KeepCmd.NAMES);
        assertEquals(2, f[columns.indexOf("hand_lands")]);
        assertEquals(2, f[columns.indexOf("cmd_colors_missing")]);
        final double stranded = KeepCmd.openingValue(model, rows, false, deck);
        hand.set(4, put(me, "Arcane Signet", ZoneType.Hand));
        rows[4] = K2.rowOf(hand.get(4).getName());
        final KeepCmd.DeckCtx fixed = KeepCmd.deckCtx(me, hand);
        assertEquals(0, KeepCmd.row(rows, false, fixed)[columns.indexOf("cmd_colors_missing")]);
        assertTrue(KeepCmd.openingValue(model, rows, false, fixed) > stranded);
    }

    @Test void aConfidentStepScoreCannotBypassSpellEvaluation() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 9);
        put(opponent, "Sakura-Tribe Elder", ZoneType.Battlefield);
        final SpellAbility removal = spell(me, "Mortify");
        final Decision d = new Decision("PRIORITY").add("pass")
                .add("cast", "1", removal.getHostCard().getName(), null, null, removal);
        final Tab tab = new Tab("clr=0.3");
        final String[] why = new String[2];
        final double[] scores = {-1, 0.9};
        final Speed.Step step = Speed.step(d, why, true, scores, 0.1, 0.1);
        assertTrue(Speed.skipFiltered(step, d, why, game, me));
        assertEquals(-1, tab.clearChoice(me, game, d, why, true, scores, 0.1, 0.1));
        assertEquals(-1, tab.clearChoice(me, game, d, why, true, new double[]{-1, 0.1}, 0.9, 0.9));
    }

    @Test void castingRestrictionsFollowTheActivePlayerDuringCombat() {
        final Game game = me.getGame();
        final RlController ctl = new RlController(game, me, me.getLobbyPlayer(), null, new RlController.Stats());
        put(opponent, "Voice of Victory", ZoneType.Battlefield);
        put(me, "Third Path Iconoclast", ZoneType.Battlefield);
        for (int i = 0; i < 4; i++) { put(me, "Plains", ZoneType.Battlefield); }
        final SpellAbility protection = spell(me, "Clever Concealment");
        final SpellAbility removal = spell(me, "Swords to Plowshares");
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opponent, false, 1);
        game.getPhaseHandler().setPriority(me);
        game.getAction().checkStaticAbilities();
        assertTrue(ctl.legalPlays().stream().noneMatch(SpellAbility::isSpell));
        assertFalse(ctl.playChosenSpellAbility(protection));
        assertTrue(protection.getHostCard().isInZone(ZoneType.Hand));
        assertTrue(game.getStack().isEmpty());
        assertNull(protection.getHostCard().getCastSA());
        assertNull(protection.getHostCard().getCastFrom());

        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, ally, false, 2);
        game.getPhaseHandler().setPriority(me);
        final List<SpellAbility> legal = ctl.legalPlays();
        assertTrue(legal.stream().anyMatch(sa -> sa.getHostCard() == protection.getHostCard()));
        assertTrue(legal.stream().anyMatch(sa -> sa.getHostCard() == removal.getHostCard()));
    }

    @Test void castingRestrictionsDistinguishHandFromFlashback() {
        final Game game = me.getGame();
        final RlController ctl = new RlController(game, me, me.getLobbyPlayer(), null, new RlController.Stats());
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 1);
        game.getPhaseHandler().setPriority(me);
        for (int i = 0; i < 3; i++) { put(me, "Island", ZoneType.Battlefield); }
        final Card hand = put(me, "Think Twice", ZoneType.Hand);
        final Card grave = put(me, "Think Twice", ZoneType.Graveyard);
        game.getAction().checkStaticAbilities();
        assertTrue(ctl.legalPlays().stream().anyMatch(sa -> sa.getHostCard() == grave));

        put(opponent, "Drannith Magistrate", ZoneType.Battlefield);
        game.getAction().checkStaticAbilities();
        final List<SpellAbility> legal = ctl.legalPlays();
        assertTrue(legal.stream().anyMatch(sa -> sa.getHostCard() == hand));
        assertFalse(legal.stream().anyMatch(sa -> sa.getHostCard() == grave));
        assertNull(hand.getCastFrom());
        assertNull(grave.getCastFrom());
    }

    @Test void dependencyBudgetRestoresTheParentAndDoesNotLeakIntoSiblingOrLivePlay() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        put(me, "Levitation", ZoneType.Battlefield);
        put(me, "Levitation", ZoneType.Battlefield);
        final Card bear = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final RlController ctl = new RlController(game, me, me.getLobbyPlayer(), null, new RlController.Stats());
        final boolean[] broken = { false };
        final var snapshot = forge.game.undo.GameMemento.capture(game);
        final boolean patched = Lines.DependencyBudget.LISTENER != null && Lines.DependencyBudget.LIMIT > 0;
        final long cuts = Lines.DependencyBudget.CUTS.get();
        final int before = me.getLife();
        Double result = Lines.trial(game, me, ctl, snapshot, 1, ai, () -> {
            me.setLife(before - 1, null);
            try (var outer = Lines.DependencyBudget.begin()) {
                if (outer != null) outer.accept(Lines.DependencyBudget.LIMIT);
                try (var nested = Lines.DependencyBudget.begin()) {
                    game.getAction().checkStaticAbilities();
                }
                game.getAction().checkStaticAbilities();
                return 1.0;
            }
        }, broken);
        if (patched) assertNull(result);
        else assertEquals(1.0, result);
        assertEquals(cuts + (patched ? 1 : 0), Lines.DependencyBudget.CUTS.get());
        assertFalse(game.getTracker().isFrozen());
        assertFalse(broken[0]);
        assertEquals(before, me.getLife());
        assertEquals(2.0, Lines.trial(game, me, ctl, snapshot, 2, ai, () -> {
            try (var sibling = Lines.DependencyBudget.begin()) {
                game.getAction().checkStaticAbilities();
                return 2.0;
            }
        }, broken));
        assertFalse(broken[0]);
        assertNull(Lines.DependencyBudget.begin());
        game.getAction().checkStaticAbilities();
        assertTrue(bear.hasKeyword(forge.game.keyword.Keyword.FLYING));
    }

    @Test void oversizedManaExpansionDiscardsOnlyTheSpeculativeLine() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final RlController ctl = new RlController(game, me, me.getLobbyPlayer(), null, new RlController.Stats());
        final int before = me.getLife();
        final boolean[] broken = { false };
        final var snapshot = forge.game.undo.GameMemento.capture(game);
        final long caps = Lines.MANA_CAPS.get();
        Double cut = Lines.trial(game, me, ctl, snapshot, 1, ai, () -> {
            me.setLife(before - 1, null);
            Lines.checkManaExpansion(Lines.MANA_CHARS + 1);
            return 100.0;
        }, broken);
        assertNull(cut);
        assertEquals(caps + 1, Lines.MANA_CAPS.get());
        assertFalse(broken[0]);
        assertEquals(before, me.getLife());
        assertFalse(Lines.active());
        assertFalse(Lines.active(game));
        assertEquals(2.0, Lines.trial(game, me, ctl, snapshot, 2, ai, () -> {
            Lines.checkManaExpansion(Lines.MANA_CHARS);
            return 2.0;
        }, broken));
        assertFalse(broken[0]);
    }

    @Test void aNearTieCannotLowerThePassScoreForAnotherActivation() {
        // An earlier fetch can be accepted below pass. The paid option
        // between those two scores must lose in either enumeration order.
        assertFalse(Tab.activationImproves(4.557588, 4.542038, 4.565226));
        assertFalse(Tab.activationImproves(4.557588, 4.565226, 4.565226));
        assertFalse(Tab.activationImproves(-0.920728, -0.933777, -0.911286));
        assertTrue(Tab.activationImproves(4.60, 4.54, 4.57));
        assertFalse(Tab.activationImproves(4.60, 4.61, 4.57));
        assertTrue(Tab.activationImproves(-1.0, -2.0, Double.NEGATIVE_INFINITY));
    }

    @Test void protectionAddsCoverageWhenThePreferredColorIsAlreadyPresent() {
        final Card source = put(me, "Mother of Runes", ZoneType.Battlefield);
        final Card target = put(me, "Vega, the Watcher", ZoneType.Battlefield);
        put(opponent, "Merfolk Looter", ZoneType.Battlefield);
        put(opponent, "Faerie Mastermind", ZoneType.Battlefield);
        put(opponent, "Goblin Guide", ZoneType.Battlefield);
        final SpellAbility sa = source.getSpellAbilities().stream()
                .filter(a -> a.getApi() == ApiType.Protection).findFirst().orElseThrow();
        sa.setActivatingPlayer(me);
        sa.getTargets().add(target);
        final List<String> choices = List.of("blue", "red", "green");
        assertEquals("blue", ai.chooseProtectionType(sa, choices));
        target.addChangedCardKeywords(List.of("Protection from blue"), null, false, me.getGame().getNextTimestamp(), null);
        assertEquals("red", ai.chooseProtectionType(sa, choices));
        assertEquals("blue", ai.chooseProtectionType(sa, List.of("blue")));
        assertEquals("blue", ai.chooseProtectionType(sa, List.of("blue", "green")));
        final Card aura = put(me, "Dragon Mantle", ZoneType.Battlefield);
        aura.attachToEntity(target, null);
        assertTrue(target.getAttachedCards().contains(aura));
        assertEquals("blue", ai.chooseProtectionType(sa, choices));
        assertEquals("green", ai.chooseProtectionType(sa, List.of("green")));
    }

    @Test void replayPreservesExplicitXAndReadsOldStackRows() {
        final Game game = me.getGame();
        assertTrue(PosLab.restoreStack(game, "1|S|Torment of Hailfire|-1||spell|6"));
        assertEquals(6, game.getStack().peekAbility().getXManaCostPaid());
        assertTrue(PosLab.restoreStack(game, "0|S|Opt|-1||spell"));
        assertEquals("Opt", game.getStack().peekAbility().getHostCard().getName());
    }

    @Test void counterTargetsAnOpposingSpellAndProtectsTheOriginalSpell() {
        final Game game = me.getGame();
        assertTrue(PosLab.restoreStack(game, "0|S|Lightning Bolt|-1|0:p1|spell"));
        SpellAbility original = game.getStack().peekAbility();
        assertTrue(PosLab.restoreStack(game, "1|S|Counterspell|-1|0:stack@0|spell"));
        SpellAbility counter = game.getStack().peekAbility();
        SpellAbility reply = spell(me, "Negate");
        final RlController ctl = new RlController(game, me, me.getLobbyPlayer(), null, new RlController.Stats());
        Decision targets = ctl.targetDecision(reply);
        assertEquals(2, targets.opts.size());
        assertTrue(targets.opts.stream().allMatch(o -> o.ref instanceof SpellAbility));
        assertTrue(targets.opts.stream().anyMatch(o -> o.ref == counter));
        assertTrue(RlController.safeTargets(me, reply));
        assertEquals(counter, reply.getTargets().getTargetSpells().iterator().next());
        assertFalse(reply.getTargets().getTargetCards().iterator().hasNext());
        assertEquals(original, counter.getTargets().getTargetSpells().iterator().next());
    }

    @Test void replayPreservesTargetsBelowTheTopOfTheStack() {
        final Game game = me.getGame();
        assertTrue(PosLab.restoreStack(game, "1|S|Opt|-1||spell"));
        SpellAbility original = game.getStack().peekAbility();
        assertTrue(PosLab.restoreStack(game, "0|S|Counterspell|-1|0:stack@0|spell"));
        SpellAbility counter = game.getStack().peekAbility();
        assertEquals(original, counter.getTargets().getTargetSpells().iterator().next());
        assertTrue(PosLab.restoreStack(game, "0|S|Opt|-1||spell"));
        assertTrue(PosLab.restoreStack(game, "1|S|Negate|-1|0:stack@1|spell"));
        assertEquals(counter, game.getStack().peekAbility().getTargets().getTargetSpells().iterator().next());
        StringBuilder saved = new StringBuilder();
        PosLab.extras2(game, saved);
        assertTrue(saved.toString().contains("|0:stack@1|"));
        assertFalse(PosLab.restoreStack(game, "1|S|Negate|-1|0:stack@4|spell"));
        assertFalse(PosLab.restoreStack(game, "1|S|Negate|-1|0:stack|spell"));
    }

    @Test void replayRestoresCombatStatsAndGrantedKeywords() {
        final Card bear = put(me, "Grizzly Bears", ZoneType.Battlefield);
        PosLab.restoreLate(me.getGame(), List.of("untilEOT=0~Battlefield~Grizzly Bears~0|3|1||Trample"), null);
        assertEquals(5, bear.getNetPower());
        assertEquals(3, bear.getNetToughness());
        assertTrue(bear.hasKeyword(forge.game.keyword.Keyword.TRAMPLE));
    }

    @Test void protectionWaitsWhenOnlyOurTeammateIsInCombat() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(opponent);
        final Card attacker = put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        put(ally, "Wall of Omens", ZoneType.Battlefield);
        put(me, "Massimo, the Magician", ZoneType.Battlefield);
        put(me, "Third Path Iconoclast", ZoneType.Battlefield);
        PosLab.restoreLate(game, List.of("atk=1~Battlefield~Grizzly Bears~0|p2",
                "blk=2~Battlefield~Wall of Omens~0|1~Battlefield~Grizzly Bears~0"),
                PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        final SpellAbility phase = spell(me, "Clever Concealment");
        final NoopEot.T pass = NoopEot.snap(game);
        final NoopEot.T same = NoopEot.snap(game);
        assertTrue(Tab.protectionCanWait(game, me, phase, pass, same));
        assertTrue(Tab.protectionCanWait(game, me, spell(me, "Blessed Breath"), pass, same));
        assertFalse(Tab.protectionCanWait(game, me, phase, pass, null));
        attacker.setBasePower(4);
        assertFalse(Tab.protectionCanWait(game, me, phase, pass, NoopEot.snap(game)));
        attacker.setBasePower(2);
        opponent.setLife(opponent.getLife() - 2, null);
        assertFalse(Tab.protectionCanWait(game, me, phase, pass, NoopEot.snap(game)));
        assertFalse(Tab.protectionCanWait(game, me, spell(me, "Gods Willing"), pass, same));
        assertFalse(Tab.protectionCanWait(game, me, spell(me, "Slip Out the Back"), pass, same));
        assertFalse(Tab.protectionCanWait(game, me, spell(me, "March of Swirling Mist"), pass, same));
        assertTrue(PosLab.restoreStack(game, "1|S|Wrath of God|-1||spell"));
        assertFalse(Tab.protectionCanWait(game, me, phase, pass, same));
    }

    @Test void phasingCanSaveOurBlockerDuringCombat() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(opponent);
        put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        put(me, "Third Path Iconoclast", ZoneType.Battlefield);
        PosLab.restoreLate(game, List.of("atk=1~Battlefield~Grizzly Bears~0|p0",
                "blk=0~Battlefield~Third Path Iconoclast~0|1~Battlefield~Grizzly Bears~0"),
                PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        final NoopEot.T pass = NoopEot.snap(game);
        assertFalse(Tab.protectionCanWait(game, me, spell(me, "Clever Concealment"), pass, pass));
    }

    @Test void priorityReplayRestoresBlockedAndUnblockedAttackers() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final Card blocked = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final Card free = put(me, "Llanowar Elves", ZoneType.Battlefield);
        final Card lostBlocker = put(me, "Elvish Mystic", ZoneType.Battlefield);
        put(opponent, "Wall of Omens", ZoneType.Battlefield);
        PosLab.restoreLate(game, List.of("atk=0~Battlefield~Grizzly Bears~0|p1",
                "atk=0~Battlefield~Llanowar Elves~0|p1", "atk=0~Battlefield~Elvish Mystic~0|p1|blocked",
                "blk=1~Battlefield~Wall of Omens~0|0~Battlefield~Grizzly Bears~0"),
                PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        assertTrue(game.getCombat().isBlocked(blocked));
        assertTrue(game.getCombat().isUnblocked(free));
        assertTrue(game.getCombat().isBlocked(lostBlocker));
        assertTrue(game.getCombat().getBlockers(lostBlocker).isEmpty());
    }

    @Test void reachRequiresEnoughDamageOnALegalOpponent() {
        opponent.setStartingLife(4);
        final SpellAbility bolt = spell(me, "Lightning Bolt");
        assertFalse(Tab.hasReach(me, bolt, null));
        opponent.setLife(3, null);
        assertTrue(Tab.hasReach(me, bolt, null));
        assertFalse(Tab.hasReach(me, spell(me, "Opt"), null));
    }

    @Test void activationCostTracksOwnAvailableSourcesAndTheManaPool() {
        final Card land = put(me, "Forest", ZoneType.Battlefield);
        final Card rock = put(me, "Sol Ring", ZoneType.Battlefield);
        put(ally, "Forest", ZoneType.Battlefield);
        put(opponent, "Forest", ZoneType.Battlefield);
        final int id = land.getId();
        assertEquals(2, Lines.Resources.measure(me, id).mana());
        land.setTapped(true);
        rock.setTapped(true);
        assertEquals(0, Lines.Resources.measure(me, id).mana());
        me.getManaPool().addMana(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, land, null, me));
        assertEquals(1, Lines.Resources.measure(me, id).mana());
    }

    @Test void losingAnAuraTargetCountsOnlyOpposingSpells() {
        final Card bear = put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        final Game game = me.getGame();
        assertTrue(PosLab.restoreStack(game, "1|S|Holy Strength|-1|0:1~Battlefield~Grizzly Bears~0|aura"));
        assertEquals(1, Lines.Resources.committed(me));
        assertEquals(0, Lines.Resources.committed(opponent));
        opponent.getZone(ZoneType.Battlefield).remove(bear);
        opponent.getZone(ZoneType.Graveyard).add(bear);
        assertEquals(0, Lines.Resources.committed(me));
    }

    @Test void exposureDistinguishesCoverageFromLethalDamage() {
        final Card bear = put(me, "Grizzly Bears", ZoneType.Battlefield);
        put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        assertEquals(0, Tab.exposure(me, Set.of()));
        assertEquals(2.0 / me.getLife(), Tab.exposure(me, Set.of(bear)));
        put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        assertEquals(0.5, Tab.exposure(me, Set.of(bear)));
        assertEquals(4.0 / me.getLife(), Tab.exposure(me, Set.of(bear), false));
    }

    @Test void destructionWaitsForThisSourceToDealCombatDamageToAPlayer() {
        final Card dragon = put(me, "Steel Hellkite", ZoneType.Battlefield);
        final Card elf = put(opponent, "Arbor Elf", ZoneType.Battlefield);
        final SpellAbility sweep = dragon.getSpellAbilities().stream()
                .filter(sa -> sa.getApi() == ApiType.DestroyAll).findFirst().orElseThrow();
        sweep.setActivatingPlayer(me);
        sweep.setXManaCostPaid(1);
        assertTrue(RlController.emptyDestruction(sweep));
        final var lki = new java.util.HashMap<Integer, Card>();
        dragon.getDamageHistory().registerDamage(1, false, dragon, opponent, lki);
        dragon.getDamageHistory().registerDamage(1, true, dragon, elf, lki);
        assertTrue(RlController.emptyDestruction(sweep));
        dragon.getDamageHistory().registerDamage(1, true, dragon, opponent, lki);
        assertFalse(RlController.emptyDestruction(sweep));
        sweep.setXManaCostPaid(2);
        assertTrue(RlController.emptyDestruction(sweep), "No matching mana value");
    }

    @Test void destructionUsesForgeRestrictionsAndPreservesNonManaCosts() {
        final Card source = put(me, "Forest", ZoneType.Battlefield);
        final SpellAbility sweep = AbilityFactory.getAbility("AB$ DestroyAll | Cost$ 2 | ValidCards$ Enchantment", source);
        sweep.setActivatingPlayer(me);
        assertTrue(RlController.emptyDestruction(sweep));
        final SpellAbility sacrifice = AbilityFactory.getAbility(
                "AB$ DestroyAll | Cost$ Sac<1/CARDNAME> | ValidCards$ Enchantment", source);
        sacrifice.setActivatingPlayer(me);
        assertFalse(RlController.emptyDestruction(sacrifice));
        put(opponent, "Rhystic Study", ZoneType.Battlefield);
        assertFalse(RlController.emptyDestruction(sweep));
    }

    @Test void manaProbeRestoresUnsetActivators() {
        final Card nykthos = put(me, "Nykthos, Shrine to Nyx", ZoneType.Hand);
        for (SpellAbility sa : nykthos.getManaAbilities()) { sa.setActivatingPlayer(null); }
        OurAi.landColorMask(nykthos);
        for (SpellAbility sa : nykthos.getManaAbilities()) { assertNull(sa.getActivatingPlayer()); }
    }

    @Test void positionReloadRestoresDrawCountWithoutDrawingCards() {
        final Card top = put(me, "Island", ZoneType.Library);
        PosLab.restoreDrawCounts(me.getGame(), java.util.Map.of("p0.drawnThisTurn", "1"));
        assertEquals(1, me.getNumDrawnThisTurn());
        assertEquals(1, me.getView().getNumDrawnThisTurn());
        assertSame(top, me.getCardsIn(ZoneType.Library).get(0));
        assertTrue(me.getCardsIn(ZoneType.Hand).isEmpty());
    }

    @Test void fetchNeedsAnActualHitAndSpareLife() {
        final SpellAbility misty = fetch("Misty Rainforest");
        put(me, "Mountain", ZoneType.Library);
        assertFalse(Tab.isSelfSacLandFetch(misty, me));
        put(me, "Steam Vents", ZoneType.Library);
        assertTrue(Tab.isSelfSacLandFetch(misty, me));
        assertFalse(Tab.isSelfSacLandFetch(fetch("Myriad Landscape"), me));
        me.setStartingLife(1);
        assertFalse(Tab.isSelfSacLandFetch(misty, me));
        assertTrue(Tab.isSelfSacLandFetch(fetch("Evolving Wilds"), me));
    }

    @Test void removalWithCompensationIsNotBlink() {
        final SpellAbility path = spell(me, "Path to Exile");
        assertFalse(OurAi.helpful(path));
        assertEquals(Pod.HARM, Pod.api(path));
        final Card elf = put(ally, "Arbor Elf", ZoneType.Battlefield);
        final Card enemy = put(opponent, "Shock Brigade", ZoneType.Battlefield);
        assertEquals(1, Look1.teamPick(me, path, List.of(elf, enemy), new double[]{0.247, 0.243}, null));
        assertEquals(0, Look1.teamPick(me, path, List.of(elf, enemy), new double[]{0.8, 0.1}, null));
        final SpellAbility blink = spell(me, "Ephemerate");
        assertTrue(OurAi.helpful(blink));
        assertNotEquals(Pod.HARM, Pod.api(blink));
    }

    @Test void observedOutcomesBreakCloseTiesWithoutCrossingTeams() {
        final Card first = put(opponent, "Vampire Gourmand", ZoneType.Battlefield);
        final Card second = put(opponent, "Fae Flight", ZoneType.Battlefield);
        final Card own = put(me, "Opt", ZoneType.Hand);
        assertEquals(1, TgtInert.preferObservedEffect(me, List.of(first, second, own),
                new double[]{0.488, 0.487, 0.489}, new boolean[]{true, false, false}, 0));
        assertEquals(0, TgtInert.preferObservedEffect(me, List.of(first, second, own),
                new double[]{0.9, 0.4, 0.9}, new boolean[]{true, false, false}, 0));
        assertEquals(1, TgtInert.preferObservedEffect(me, List.of(ally, me, opponent),
                new double[]{0.33, 0.325, 0.33}, new boolean[]{true, false, false}, 0));
        assertEquals(0, TgtInert.preferObservedEffect(me, List.of(ally, me, opponent),
                new double[]{0.33, 0.325, 0.33}, new boolean[]{true, true, false}, 0));
    }

    @Test void restrictedActionsCanStillWaitIfTheirWindowExtendsIntoCombat() {
        final SpellAbility trick = spell(me, "Berserk");
        assertTrue(Tab.canWaitForCombat(trick, PhaseType.UPKEEP, false));
        assertTrue(Tab.canWaitForCombat(trick, PhaseType.MAIN1, false));
        assertTrue(Tab.canWaitForCombat(trick, PhaseType.COMBAT_BEGIN, false));
        assertFalse(Tab.canWaitForCombat(trick, PhaseType.COMBAT_DECLARE_ATTACKERS, false));
        assertFalse(Tab.canWaitForCombat(trick, PhaseType.MAIN2, false));
        assertFalse(Tab.canWaitForCombat(trick, PhaseType.UPKEEP, true));
        final SpellAbility shortWindow = AbilityFactory.getAbility(
                "SP$ Pump | Cost$ G | ValidTgts$ Creature | NumAtt$ +2 | ActivationPhases$ Upkeep->Main1", trick.getHostCard());
        assertFalse(Tab.canWaitForCombat(shortWindow, PhaseType.UPKEEP, false));
        final SpellAbility arrangeDraw = AbilityFactory.getAbility(
                "SP$ Scry | Cost$ U | ScryNum$ 1 | ActivationPhases$ Upkeep->Declare Blockers", trick.getHostCard());
        assertFalse(Tab.canWaitForCombat(arrangeDraw, PhaseType.UPKEEP, false));
    }

    private Card blockedAttacker(String attacker, String blocker) {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final Card card = put(me, attacker, ZoneType.Battlefield);
        put(opponent, blocker, ZoneType.Battlefield);
        final String ref = "0~Battlefield~" + attacker + "~0";
        PosLab.restoreLate(game, List.of("atk=" + ref + "|p1",
                "blk=1~Battlefield~" + blocker + "~0|" + ref), PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        return card;
    }

    @Test void withdrawingAnAttackerSparesItsBlocker() {
        final Card attacker = blockedAttacker("Leonin Warleader", "Arbor Elf");
        final Lines.Resources before = Lines.Resources.measure(me, -1);
        assertEquals(4, before.projectedPower());
        assertEquals(1, before.enemy());
        me.getGame().getCombat().removeFromCombat(attacker);
        assertEquals(3, Lines.Resources.measure(me, -1).projectedPower());
    }

    @Test void withdrawingCanAlsoSaveTheAttacker() {
        final Card attacker = blockedAttacker("Llanowar Elves", "Serra Angel");
        assertEquals(-4, Lines.Resources.measure(me, -1).projectedPower());
        me.getGame().getCombat().removeFromCombat(attacker);
        assertEquals(-3, Lines.Resources.measure(me, -1).projectedPower());
    }

    @Test void combatProjectionRespectsDeathtouchAndEndsAtDamage() {
        blockedAttacker("Grizzly Bears", "Typhoid Rats");
        assertEquals(0, Lines.Resources.measure(me, -1).projectedPower());
        me.getGame().getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, me, false, 1);
        assertEquals(1, Lines.Resources.measure(me, -1).projectedPower());
    }

    @Test void multiBlockDoesNotAssumeDamageAssignment() {
        final Card attacker = blockedAttacker("Grizzly Bears", "Llanowar Elves");
        me.getGame().getCombat().addBlocker(attacker, put(opponent, "Arbor Elf", ZoneType.Battlefield));
        assertTrue(Lines.Resources.combatLosses(me.getGame().getCombat()).isEmpty());
    }

    @Test void splitAttackCanMeetGoadAndStillEliminateTheOtherDefender() {
        final Game game = me.getGame();
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, me, false, 1);
        final Player other = game.getRegisteredPlayers().get(3);
        opponent.setLife(6, null);
        other.setLife(30, null);
        final Card forced = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final Card finisher = put(me, "Colossal Dreadmaw", ZoneType.Battlefield);
        forced.addGoad(game.getNextTimestamp(), opponent);
        final var combat = new forge.game.combat.Combat(me);
        game.getPhaseHandler().setCombat(combat);
        assertFalse(forge.game.combat.CombatUtil.canAttack(forced, opponent));
        assertTrue(forge.game.combat.CombatUtil.canAttack(forced, other));
        final var plans = Split.plans(me, combat, List.of(forced, finisher));
        assertTrue(plans.stream().anyMatch(p -> p.get(forced) == other && p.get(finisher) == opponent));
        assertFalse(plans.stream().anyMatch(p -> p.get(forced) == opponent));
        combat.addAttacker(forced, other);
        combat.addAttacker(finisher, opponent);
        assertTrue(forge.game.combat.CombatUtil.validateAttackers(combat));
    }

    private List<Card> trampleBlocks(int life) {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(opponent);
        me.setLife(life, null);
        final Card attacker = put(opponent, "Colossal Dreadmaw", ZoneType.Battlefield);
        final Card lethalBlocker = put(me, "Typhoid Rats", ZoneType.Battlefield);
        final Card spare = put(me, "Grizzly Bears", ZoneType.Battlefield);
        PosLab.restoreLate(game, List.of("atk=1~Battlefield~Colossal Dreadmaw~0|p0"),
                PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        game.getCombat().addBlocker(attacker, lethalBlocker);
        OurAi.trySurvivalBlocks(me, game.getCombat(), List.of(attacker), List.of(lethalBlocker, spare));
        return game.getCombat().getBlockers(attacker);
    }

    @Test void killingATramplerDoesNotStopExcessDamage() {
        // Five damage gets through a lone deathtouch blocker. Three gets through both.
        assertEquals(2, trampleBlocks(4).size());
    }

    @Test void anUnsurvivableAlternativeRestoresTheExistingTrade() {
        final List<Card> blockers = trampleBlocks(3);
        assertEquals(1, blockers.size());
        assertEquals("Typhoid Rats", blockers.get(0).getName());
    }

    @Test void aSurvivingBlockDoesNotSpendExtraDefenders() {
        assertEquals(1, trampleBlocks(6).size());
    }

    @Test void spendingFloatingManaInvalidatesARepeatedActivation() {
        final Card source = put(me, "Forest", ZoneType.Battlefield);
        final var pool = me.getManaPool();
        final var empty = Tab.loopRes(me);
        final var mana = new forge.game.mana.Mana(forge.card.MagicColor.GREEN, source, null, me);
        pool.addMana(mana);
        final var funded = Tab.loopRes(me);
        assertTrue(funded.preserves(empty));
        assertTrue(funded.preserves(funded));
        assertTrue(pool.removeMana(mana));
        assertFalse(Tab.loopRes(me).preserves(funded));
    }

    @Test void losingATokenRequiresANewSearchButMakingOneDoesNot() {
        final Tab.LoopResources start = Tab.loopRes(me);
        final Card token = put(me, "Grizzly Bears", ZoneType.Battlefield);
        token.setGamePieceType(forge.card.GamePieceType.TOKEN);
        final Tab.LoopResources made = Tab.loopRes(me);
        assertTrue(made.preserves(start));
        assertTrue(made.preserves(made));
        me.getZone(ZoneType.Battlefield).remove(token);
        assertFalse(Tab.loopRes(me).preserves(made));
    }

    @Test void aNewTokenCannotHideAnotherPermanentLeaving() {
        final Card creature = put(me, "Grizzly Bears", ZoneType.Battlefield);
        final Tab.LoopResources start = Tab.loopRes(me);
        me.getZone(ZoneType.Battlefield).remove(creature);
        put(me, "Grizzly Bears", ZoneType.Battlefield).setGamePieceType(forge.card.GamePieceType.TOKEN);
        assertFalse(Tab.loopRes(me).preserves(start));
    }

    @Test void ordinaryAndDoubleStrikeTokensStillHaveDamagePendingAfterFirstStrike() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final List<String> rows = new ArrayList<>();
        for (String name : List.of("Grizzly Bears", "White Knight", "Fencing Ace")) {
            final Card card = put(me, name, ZoneType.Battlefield);
            card.setGamePieceType(forge.card.GamePieceType.TOKEN);
            final String ref = "0~Battlefield~" + name + "~0";
            rows.add("atk=" + ref + "|p1");
            if (card.hasFirstStrike() || card.hasDoubleStrike()) { rows.add("struck=" + ref); }
        }
        PosLab.restoreLate(game, rows, PhaseType.COMBAT_FIRST_STRIKE_DAMAGE, true);
        assertEquals(2, Lines.Resources.measure(me, -1).pendingTokenHits());
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, me, false, 1);
        assertEquals(0, Lines.Resources.measure(me, -1).pendingTokenHits());
    }

    @Test void aCreatureThatLostFirstStrikeCannotHitTwiceOnReplay() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final Card token = put(me, "Grizzly Bears", ZoneType.Battlefield);
        token.setGamePieceType(forge.card.GamePieceType.TOKEN);
        final String ref = "0~Battlefield~Grizzly Bears~0";
        PosLab.restoreLate(game, List.of("atk=" + ref + "|p1", "struck=" + ref),
                PhaseType.COMBAT_FIRST_STRIKE_DAMAGE, true);
        assertFalse(token.hasFirstStrike());
        assertEquals(0, Lines.Resources.measure(me, -1).pendingTokenHits());
        final StringBuilder snapshot = new StringBuilder();
        PosLab.extras2(game, snapshot);
        assertTrue(snapshot.toString().contains("# x.struck=" + ref));
    }

    @Test void exchangingAnUnblockedTokenForADrawCanWaitUntilAfterDamage() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final Card token = put(me, "Grizzly Bears", ZoneType.Battlefield);
        token.setGamePieceType(forge.card.GamePieceType.TOKEN);
        PosLab.restoreLate(game, List.of("atk=0~Battlefield~Grizzly Bears~0|p1"),
                PhaseType.COMBAT_DECLARE_BLOCKERS, true);
        final Lines.Resources before = Lines.Resources.measure(me, -1);
        assertEquals(1, before.pendingTokenHits());
        game.getCombat().setBlocked(token, true);
        assertEquals(0, Lines.Resources.measure(me, -1).pendingTokenHits());
        game.getCombat().setBlocked(token, false);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, me, false, 1);
        final Lines.Resources dealt = Lines.Resources.measure(me, -1);
        game.getCombat().removeFromCombat(token);
        me.getZone(ZoneType.Battlefield).remove(token);
        put(me, "Island", ZoneType.Hand);
        final Lines.Resources drew = Lines.Resources.measure(me, -1);
        assertEquals(0, before.cardGain(drew));
        assertEquals(1, dealt.cardGain(drew));
        put(me, "Forest", ZoneType.Hand);
        assertEquals(1, before.cardGain(Lines.Resources.measure(me, -1)));
    }

    @Test void tokenAttackHasValueWhileWaitingForBlockers() {
        final Game game = me.getGame();
        game.getPhaseHandler().setPlayerTurn(me);
        final Card token = put(me, "Grizzly Bears", ZoneType.Battlefield);
        token.setGamePieceType(forge.card.GamePieceType.TOKEN);
        PosLab.restoreLate(game, List.of("atk=0~Battlefield~Grizzly Bears~0|p1"),
                PhaseType.COMBAT_DECLARE_ATTACKERS, false);
        assertEquals(1, Lines.Resources.measure(me, -1).pendingTokenHits());
        game.getCombat().setBlocked(token, true);
        assertEquals(0, Lines.Resources.measure(me, -1).pendingTokenHits());
    }

    @Test void manaSourceMustActuallyEnableANewSpellAfterPayment() {
        me.getGame().getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 1);
        put(me, "Island", ZoneType.Battlefield);
        final Card land = put(me, "Mountain", ZoneType.Battlefield);
        final Card source = put(me, "Sol Ring", ZoneType.Hand);
        final Card available = put(me, "Opt", ZoneType.Hand);
        final Card newlyPlayable = put(me, "Divination", ZoneType.Hand);
        put(me, "Jace Beleren", ZoneType.Hand);
        final Lines.Resources before = Lines.Resources.measure(me, source.getId());
        assertTrue(before.unavailable().contains(newlyPlayable));
        assertFalse(before.unavailable().contains(available));
        land.setTapped(true);
        me.getZone(ZoneType.Hand).remove(source);
        me.getZone(ZoneType.Battlefield).add(source);
        assertTrue(before.unlockedSpell(me));
        me.getZone(ZoneType.Hand).remove(newlyPlayable);
        me.getZone(ZoneType.Graveyard).add(newlyPlayable);
        assertFalse(newlyPlayable.isInZone(ZoneType.Hand));
        assertFalse(before.unlockedSpell(me), "Generic mana cannot supply another blue pip");
    }

    @Test void repeatedActivationsChargeOnlyDiscardedCardsThatWereNotReplaced() {
        final Card a = put(me, "Forest", ZoneType.Hand);
        final Card b = put(me, "Island", ZoneType.Hand);
        final int start = me.getCardsIn(ZoneType.Hand).size();
        final int before = me.getDiscardedThisTurn().size();
        me.getZone(ZoneType.Hand).remove(a);
        assertEquals(0, Lines.Resources.lostDiscards(me, start, before));
        me.getDiscardedThisTurn().add(a);
        assertEquals(1, Lines.Resources.lostDiscards(me, start, before));
        me.getZone(ZoneType.Hand).remove(b);
        me.getDiscardedThisTurn().add(b);
        assertEquals(2, Lines.Resources.lostDiscards(me, start, before));
        assertEquals(1, Lines.Resources.lostDiscards(me, start - 1, before + 1));
        put(me, "Swamp", ZoneType.Hand);
        assertEquals(0, Lines.Resources.lostDiscards(me, start - 1, before + 1));
    }

    @Test void variableAdditionalCostIsRecheckedAfterChoosingTargets() {
        final SpellAbility spell = spell(me, "Firestorm");
        final Card first = put(opponent, "Llanowar Elves", ZoneType.Battlefield);
        final Card second = put(opponent, "Elvish Mystic", ZoneType.Battlefield);
        final Card payment = put(me, "Forest", ZoneType.Hand);
        put(me, "Mountain", ZoneType.Battlefield);
        spell.getTargets().add(first);
        spell.getTargets().add(second);
        spell.getTargets().add(opponent);
        assertFalse(spell.getPayCosts().canPay(spell, me, false));
        RlController.targetCostFix(me, spell);
        assertEquals(List.of(first), new ArrayList<>(spell.getTargets()));
        assertTrue(spell.getPayCosts().canPay(spell, me, false));
        assertTrue(me.getCardsIn(ZoneType.Hand).contains(payment));
        me.getZone(ZoneType.Hand).remove(payment);
        RlController.targetCostFix(me, spell);
        assertTrue(spell.getTargets().isEmpty());
        assertTrue(spell.isTargetNumberValid());
    }

    @Test void affordableTargetsAndCopiesKeepTheirOriginalChoices() {
        final SpellAbility sa = spell(me, "Firestorm");
        put(me, "Mountain", ZoneType.Battlefield);
        put(me, "Forest", ZoneType.Hand);
        put(me, "Island", ZoneType.Hand);
        final Card c = put(opponent, "Elvish Mystic", ZoneType.Battlefield);
        sa.getTargets().add(c);
        sa.getTargets().add(opponent);
        RlController.targetCostFix(me, sa);
        assertEquals(2, sa.getTargets().size());
        sa.setCopied(true);
        sa.getTargets().add(ally);
        RlController.targetCostFix(me, sa);
        assertEquals(3, sa.getTargets().size());
    }

    @Test void onlyIndependentAgreementCanConfirmAnOriginalTarget() {
        assertTrue(Tab.confirmedTarget(-0.28, -0.28, -0.89));
        assertFalse(Tab.confirmedTarget(1, 1, 1));
        assertFalse(Tab.confirmedTarget(1, 0.2, 0.5));
        assertFalse(Tab.confirmedTarget(0.2, 1, 0.5));
        assertFalse(Tab.confirmedTarget(1, Double.NEGATIVE_INFINITY, 0.5));
        assertFalse(Tab.confirmedTarget(1, 1, Double.NEGATIVE_INFINITY));
    }

    @Test void recordedTargetSurvivesResetWithoutConflatingMultipleTargetsOrPlayers() {
        final Card raptor = put(me, "Hulking Raptor", ZoneType.Battlefield);
        final SpellAbility shield = spell(me, "Tamiyo's Safekeeping");
        shield.getTargets().add(raptor);
        final SearchFix.TargetPlan plan = SearchFix.recTargets(shield);
        shield.resetTargets();
        assertSame(raptor, plan.singleCard());
        assertEquals(shield.getHostCard().getId(), plan.hostId());
        assertNull(SearchFix.recTargets(shield));
        final SpellAbility multi = spell(me, "Frost Breath");
        multi.getTargets().add(raptor);
        multi.getTargets().add(put(opponent, "Elvish Mystic", ZoneType.Battlefield));
        assertNull(SearchFix.recTargets(multi).singleCard());
        final SpellAbility burn = spell(me, "Lightning Bolt");
        burn.getTargets().add(opponent);
        assertNull(SearchFix.recTargets(burn).singleCard());
    }

    @Test void pendingSearchTargetsAreRevalidatedAndConsumedOnlyByTheirHost() {
        final Card target = put(me, "Hulking Raptor", ZoneType.Battlefield);
        final SpellAbility shield = spell(me, "Tamiyo's Safekeeping");
        shield.getTargets().add(target);
        final SearchFix.TargetPlan plan = SearchFix.recTargets(shield);
        shield.resetTargets();
        try {
            SearchFix.PEND.put(me.getId(), plan);
            assertFalse(SearchFix.applyPending(me, spell(me, "Giant Growth")));
            assertTrue(SearchFix.applyPending(me, shield));
            assertSame(target, shield.getTargetCard());
            assertFalse(SearchFix.PEND.containsKey(me.getId()));
            shield.resetTargets();
            me.getZone(ZoneType.Battlefield).remove(target);
            me.getZone(ZoneType.Graveyard).add(target);
            SearchFix.PEND.put(me.getId(), plan);
            assertFalse(SearchFix.applyPending(me, shield));
            assertTrue(shield.getTargets().isEmpty());
        } finally {
            SearchFix.PEND.remove(me.getId());
        }
    }

    @Test void aTappedCreatureCanStillReceiveAConditionalFollowUp() {
        final Card tapped = put(opponent, "Llanowar Elves", ZoneType.Battlefield);
        tapped.setTapped(true);
        final SpellAbility conditional = spell(me, "Icy Blast");
        conditional.setXManaCostPaid(1);
        assertNotNull(TgtInert.why(me, conditional, tapped));
        put(ally, "Cityscape Leveler", ZoneType.Battlefield);
        assertNotNull(TgtInert.why(me, conditional, tapped));
        put(me, "Serra Angel", ZoneType.Battlefield);
        assertNull(TgtInert.why(me, conditional, tapped));
        assertNull(TgtInert.why(me, spell(me, "Frost Breath"), tapped));
        assertTrue(conditional.getTargets().isEmpty());
    }

    @Test void inertReplacementPreservesIntentAndRanksRemainingLegalTargets() {
        final SpellAbility tap = spell(me, "Twiddle");
        final SpellAbility harm = AbilityFactory.getAbility("SP$ Tap | Cost$ U | ValidTgts$ Creature", tap.getHostCard());
        harm.setActivatingPlayer(me);
        final Card exhausted = put(opponent, "Arbor Elf", ZoneType.Battlefield);
        exhausted.setTapped(true);
        final Card friendly = put(ally, "Cityscape Leveler", ZoneType.Battlefield);
        final Card own = put(me, "Harmonic Prodigy", ZoneType.Battlefield);
        assertEquals(-1, TgtInert.alternative(me, harm, List.of(exhausted, friendly, own), new double[]{1, 2, 3}, 0));
        final Card a = put(opponent, "Llanowar Elves", ZoneType.Battlefield);
        final Card b = put(opponent, "Elvish Mystic", ZoneType.Battlefield);
        assertEquals(3, TgtInert.alternative(me, harm, List.of(exhausted, friendly, a, b), new double[]{1, 5, 2, 3}, 0));
        final SpellAbility help = AbilityFactory.getAbility("SP$ Untap | Cost$ U | ValidTgts$ Creature", tap.getHostCard());
        help.setActivatingPlayer(me);
        assertEquals(-1, TgtInert.alternative(me, help, List.of(own, exhausted), new double[]{1, 2}, 0));
        friendly.setTapped(true);
        assertEquals(2, TgtInert.alternative(me, help, List.of(own, exhausted, friendly), new double[]{1, 3, 2}, 0));
    }

    @Test void tapGrantsPreferReadyCreaturesOnOurTeam() {
        final Card allyCard = put(ally, "Tegwyll, Duke of Splendor", ZoneType.Battlefield);
        final Card own = put(me, "Harmonic Prodigy", ZoneType.Battlefield);
        put(opponent, "Arbor Elf", ZoneType.Battlefield);
        for (String name : List.of("Retraction Helix", "Banishing Knack")) {
            final SpellAbility sa = spell(me, name);
            allyCard.setTapped(true);
            own.setSickness(false);
            assertTrue(RlController.grantsTapAbility(sa));
            assertTrue(RlController.safeTargets(me, sa));
            assertSame(own, sa.getTargetCard());
            own.setSickness(true);
            allyCard.setTapped(false);
            assertTrue(RlController.safeTargets(me, sa));
            assertSame(allyCard, sa.getTargetCard());
        }
    }

    @Test void redirectPreservesOriginalTargetsOnFailureAndRespectsFilter() {
        final SpellAbility chain = spell(opponent, "Chain of Vapor");
        final Card friend = put(ally, "Alela, Cunning Conqueror", ZoneType.Battlefield);
        final Card enemy = put(opponent, "Edgar Markov", ZoneType.Battlefield);
        final Card land = put(opponent, "Forest", ZoneType.Battlefield);
        final TargetChoices old = chain.getTargets();
        old.add(friend);
        assertNull(ai.chooseNewTargetsFor(chain, e -> e == land, false));
        assertSame(old, chain.getTargets());
        assertSame(friend, chain.getTargetCard());
        assertSame(enemy, ai.chooseNewTargetsFor(chain, null, false).get(0));
        assertSame(enemy, chain.getTargetCard());
        assertSame(friend, old.get(0));
        assertNull(ai.chooseNewTargetsFor(chain, null, true));
        assertSame(enemy, chain.getTargetCard());
    }

    private SpellAbility imprint(Card host) {
        final SpellAbility effect = AbilityFactory.getAbility(host.getSVar("TrigExile"), host);
        final SpellAbility trigger = new WrappedAbility(host.getTriggers().get(0), effect, me);
        trigger.setActivatingPlayer(me);
        return trigger;
    }

    @Test void reserveOnlyWhenTheLaterTriggerTakesTheCardAndImprovesCombat() {
        assertEquals(0, Look1.imprintChoice(new double[]{0.2, 0.4}, new boolean[]{true, false}));
        assertEquals(0, Look1.imprintChoice(new double[]{0.2, 0.2}, new boolean[]{true, true}));
        assertEquals(1, Look1.imprintChoice(new double[]{0.2, 0.4}, new boolean[]{true, true}));
        assertEquals(1, Look1.imprintChoice(new double[]{0.2, 0.4, 0.4}, new boolean[]{true, true, true}));
    }

    private Game combatGame() {
        Game game = me.getGame();
        game.setAge(forge.game.GameStage.Play);
        for (Player p : game.getPlayers()) {
            p.setLife(40, null);
            put(p, "Island", ZoneType.Library);
        }
        game.getPhaseHandler().setupFirstTurn(me, () -> { });
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 15);
        return game;
    }

    private Look1.Cx preview(Game game) {
        Look1.Cx x = new Look1.Cx();
        x.game = game;
        x.tab = new Tab("clr=0.3");
        x.ctl = new TabAgent.Ctl(game, me, (LobbyPlayerAi) me.getLobbyPlayer(), null, null,
                new PosLab.LabTable(0, new Game[]{game}, true));
        return x;
    }

    private void checkSequence(String blocker, boolean mana, boolean response, boolean win) {
        Game game = combatGame();
        opponent.setLife(7, null);
        game.getRegisteredPlayers().get(3).setLife(0, null);
        game.getAction().checkStateEffects(true);
        put(me, "Serra Angel", ZoneType.Battlefield);
        put(opponent, blocker, ZoneType.Battlefield);
        put(opponent, "Colossal Dreadmaw", ZoneType.Battlefield);
        put(me, "Island", ZoneType.Battlefield);
        put(me, "Island", ZoneType.Battlefield);
        if (mana) { put(me, "Island", ZoneType.Battlefield); }
        put(me, "Mountain", ZoneType.Battlefield);
        if (response) {
            put(opponent, "Island", ZoneType.Battlefield);
            put(opponent, "Island", ZoneType.Battlefield);
            spell(opponent, "Counterspell");
        }
        SpellAbility burn = spell(me, "Lightning Bolt");
        SpellAbility bounce = spell(me, "Man-o'-War");
        game.getTriggerHandler().resetActiveTriggers();
        Decision d = new Decision("PRIORITY").add("pass")
                .add("cast", "1", burn.getHostCard().getName(), null, null, burn)
                .add("cast", "2", bounce.getHostCard().getName(), null, null, bounce);
        Look1.Cx x = preview(game);
        String before = Ponder.state(game);
        List<Double> original = List.of(0.2, 0.4, 0.3);
        List<Double> scores = new ArrayList<>(original);
        forge.game.GameObject[] targets = new forge.game.GameObject[3];
        Look1.Sequence.refine(x.tab, me, x.ctl, d, new String[3], scores, targets);
        if (win) {
            assertTrue(scores.get(2) >= 1.0, scores::toString);
            if (scores.get(1) >= 1.0) { assertSame(opponent, targets[1]); }
            assertNull(targets[2]); // The creature's trigger chooses its own target on resolution.
        } else {
            assertEquals(original, scores);
            assertNull(targets[1]);
            assertNull(targets[2]);
        }
        assertEquals(before, Ponder.state(game));
        assertTrue(game.getStack().isEmpty());
        assertTrue(game.getStack().getSpellsCastThisTurn().isEmpty());
        assertFalse(x.tab.linesBroken[0]);
        assertTrue(burn.getTargets().isEmpty());
    }

    @Test void sequenceCombinesAnEnterTriggerWithDirectDamageBeforeCombat() {
        checkSequence("Wall of Air", true, false, true);
    }

    @Test void sequenceCanLeaveRemovalInHandUntilTheBlockerIsGone() {
        checkSequence("Fog Bank", true, false, true);
    }

    @Test void sequenceRejectsTwoSpellsThatAreOnlyIndividuallyAffordable() {
        checkSequence("Wall of Air", false, false, false);
    }

    @Test void sequenceRespectsAStackResponseThatPreventsTheWin() {
        checkSequence("Wall of Air", true, true, false);
    }

    @Test void removingTheOnlyFlyingBlockerWinsAndRestoresTheLiveAttack() {
        Game game = combatGame();
        opponent.setLife(4, null);
        game.getRegisteredPlayers().get(3).setLife(0, null);
        game.getAction().checkStateEffects(true);
        Card angel = put(me, "Serra Angel", ZoneType.Battlefield);
        Card spider = put(opponent, "Giant Spider", ZoneType.Battlefield);
        Card dinosaur = put(opponent, "Colossal Dreadmaw", ZoneType.Battlefield);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, me, false, 15);
        Combat combat = new Combat(me);
        game.getPhaseHandler().setCombat(combat);
        combat.addAttacker(angel, opponent);
        game.getTriggerHandler().resetActiveTriggers();

        String before = Ponder.state(game);
        assertTrue(Look1.combatWindow(game, 3));
        boolean[] inert = new boolean[3];
        double[] values = Look1.eval0(preview(game), me, List.of(
                () -> game.getAction().moveToHand(spider, null),
                () -> game.getAction().moveToHand(dinosaur, null),
                () -> { }), inert, Look1.Horizon.COMBAT);
        assertNotNull(values);
        assertEquals(1.0, values[0]);
        assertTrue(values[0] > values[1]);
        assertArrayEquals(new boolean[]{false, false, true}, inert);
        assertEquals(before, Ponder.state(game));
        assertSame(opponent, game.getCombat().getDefenderByAttacker(angel));
    }

    @Test void defensivePreviewStopsTheUnblockedAttackerAfterBlocksAreDeclared() {
        Game game = combatGame();
        me.setLife(2, null);
        ally.setLife(0, null);
        game.getAction().checkStateEffects(true);
        Card attacker = put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        Card reserve = put(opponent, "Colossal Dreadmaw", ZoneType.Battlefield);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opponent, false, 15);
        Combat combat = new Combat(opponent);
        game.getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, me);
        combat.setBlocked(attacker, false);
        game.getTriggerHandler().resetActiveTriggers();

        String before = Ponder.state(game);
        double[] values = Look1.eval0(preview(game), me, List.of(
                () -> game.getAction().moveToHand(reserve, null),
                () -> game.getAction().moveToHand(attacker, null)), null, Look1.Horizon.COMBAT);
        assertNotNull(values);
        assertEquals(0.0, values[0]);
        assertTrue(values[1] > values[0]);
        assertEquals(before, Ponder.state(game));
    }

    private Game unblockedAttack() {
        Game game = combatGame();
        opponent.setLife(5, null);
        game.getRegisteredPlayers().get(3).setLife(0, null);
        game.getAction().checkStateEffects(true);
        Card attacker = put(me, "Grizzly Bears", ZoneType.Battlefield);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, me, false, 15);
        Combat combat = new Combat(me);
        game.getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, opponent);
        combat.setBlocked(attacker, false);
        put(me, "Forest", ZoneType.Battlefield);
        put(me, "Giant Growth", ZoneType.Hand);
        game.getTriggerHandler().resetActiveTriggers();
        return game;
    }

    @Test void additionalSpellAfterBlocksFindsLethalAndRestoresTheGame() {
        Game game = unblockedAttack();
        String before = Ponder.state(game);
        double[] values = Look1.eval0(preview(game), me, List.of(() -> { }), null, Look1.Horizon.COMBAT);
        assertNotNull(values);
        assertEquals(1.0, values[0]);
        assertEquals(before, Ponder.state(game));
        assertTrue(game.getStack().isEmpty());
    }

    @Test void previewCannotSpendTheManaStillOwedForTheOriginalAction() {
        Game game = unblockedAttack();
        Look1.Cx x = preview(game);
        x.pending = spell(me, "Blossoming Defense");
        x.pending.setHostCard(game.getAction().moveToStack(x.pending.getHostCard(), x.pending));
        String before = Ponder.state(game);
        boolean[] inert = new boolean[1];
        double[] values = Look1.eval0(x, me, List.of(() -> { }), inert, Look1.Horizon.COMBAT);
        assertNotNull(values);
        assertTrue(values[0] < 1.0);
        assertTrue(inert[0]);
        assertEquals(before, Ponder.state(game));
    }

    @Test void defenderCanCounterACombatTrickBeforeDamage() {
        Game game = unblockedAttack();
        put(opponent, "Island", ZoneType.Battlefield);
        put(opponent, "Island", ZoneType.Battlefield);
        put(opponent, "Counterspell", ZoneType.Hand);
        Look1.CombatPriority.play(preview(game), null);
        assertEquals(3, opponent.getLife());
        assertEquals(2, game.getStack().getSpellsCastThisTurn().size());
        assertTrue(game.getStack().isEmpty());
        assertTrue(game.getPhaseHandler().is(PhaseType.MAIN2));
    }

    @Test void counteringTheResponseRestoresLethal() {
        Game game = unblockedAttack();
        for (Player p : List.of(me, opponent)) {
            put(p, "Island", ZoneType.Battlefield);
            put(p, "Island", ZoneType.Battlefield);
            put(p, "Counterspell", ZoneType.Hand);
        }
        Look1.CombatPriority.play(preview(game), null);
        assertEquals(3, game.getStack().getSpellsCastThisTurn().size());
        assertTrue(game.isGameOver());
        assertTrue(opponent.hasLost());
    }

    @Test void combatPreviewsStayWithinTheCurrentCombatAndBranchBudget() {
        Game game = combatGame();
        assertTrue(Look1.combatWindow(game, 2));
        assertFalse(Look1.combatWindow(game, Look1.MAXC + 1));
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opponent, false, 15);
        assertTrue(Look1.combatWindow(game, 2));
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, me, false, 15);
        assertFalse(Look1.combatWindow(game, 2));
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, false, 16);
        for (int i = 0; i < 30; i++) { put(me, "Forest", ZoneType.Battlefield); }
        assertFalse(Look1.combatWindow(game, 2));
    }

    @Test void decliningAnImprintLetsAnIncomingAttackerCastTheCopyThisCombat() {
        Game game = combatGame();
        Card host = put(me, "Massimo, the Magician", ZoneType.Battlefield);
        me.addCommander(host);
        host.setSickness(true);
        put(me, "Loyal Apprentice", ZoneType.Battlefield);
        Card path = put(me, "Path to Exile", ZoneType.Graveyard);
        Card threat = put(opponent, "Sheoldred, the Apocalypse", ZoneType.Battlefield);
        game.getTriggerHandler().resetActiveTriggers();
        SpellAbility trigger = imprint(host);
        trigger.setTriggeringObject(forge.game.ability.AbilityKey.Card, host);
        trigger.getTargets().add(path);
        Look1.Cx x = preview(game);
        Lines.withAi(game, new ArrayList<>(game.getPlayers()), 0, () -> {
            Look1.resolveImprint(trigger, null);
            Look1.CombatPriority.play(x, null);
        });
        assertTrue(me.getCardsIn(ZoneType.Exile).contains(path), () -> game.getPhaseHandler().getPhase()
                + " " + game.getAge() + " " + me.getCardsIn(ZoneType.Battlefield) + " " + me.getCardsIn(ZoneType.Graveyard));
        assertTrue(opponent.getCardsIn(ZoneType.Exile).contains(threat));
        assertSame(path, trigger.getTargetCard());
    }

    @Test void doubledTriggerReservesDistinctCardsThenDeclinesOptionalTarget() {
        final Card host = put(me, "Massimo, the Magician", ZoneType.Battlefield);
        final Card path = put(me, "Path to Exile", ZoneType.Graveyard);
        final Card ponder = put(me, "Ponder", ZoneType.Graveyard);
        put(opponent, "Lightning Bolt", ZoneType.Graveyard);
        final SpellAbility first = imprint(host), second = imprint(host), extra = imprint(host);
        ai.orderAndPlaySimultaneousSa(List.of(first, second, extra));
        assertEquals(Set.of(path, ponder), Set.of(first.getTargetCard(), second.getTargetCard()));
        assertTrue(extra.getTargets().isEmpty());
        assertTrue(extra.isTargetNumberValid());
    }

    @Test void mandatoryTriggerKeepsItsOnlyLegalTarget() {
        final Card host = put(me, "Massimo, the Magician", ZoneType.Battlefield);
        final Card path = put(me, "Path to Exile", ZoneType.Graveyard);
        final SpellAbility mandatory = AbilityFactory.getAbility(
                "DB$ ChangeZone | Origin$ Graveyard | Destination$ Exile | ValidTgts$ Instant.YouOwn", host);
        mandatory.setActivatingPlayer(me);
        mandatory.getTargets().add(path);
        OurAi.avoidDuplicateImprint(mandatory, Set.of(path));
        assertSame(path, mandatory.getTargetCard());
        assertTrue(mandatory.isTargetNumberValid());
    }

    private Card freeSpell(Card... options) {
        final Card source = put(me, "Llanowar Elves", ZoneType.Battlefield);
        final SpellAbility play = AbilityFactory.getAbility(
                "AB$ Play | Cost$ 0 | ValidSA$ Spell | CopyCard$ True | WithoutManaCost$ True | Optional$ True", source);
        play.setActivatingPlayer(me);
        return ai.chooseSingleEntityForEffect(new forge.game.card.CardCollection(List.of(options)),
                null, play, "", true, me, java.util.Map.of());
    }

    @Test void freeSpellPrefersAnAvailableTarget() {
        final Card counter = put(me, "An Offer You Can't Refuse", ZoneType.Exile);
        final Card bounce = put(me, "Into the Flood Maw", ZoneType.Exile);
        put(opponent, "Grizzly Bears", ZoneType.Battlefield);
        assertSame(bounce, freeSpell(counter, bounce));
    }

    @Test void freeSpellKeepsUntargetedOptions() {
        final Card removal = put(me, "Shatter", ZoneType.Exile);
        final Card draw = put(me, "Divination", ZoneType.Exile);
        assertSame(draw, freeSpell(removal, draw));
    }

    @Test void freeSpellCanCounterASpellOnTheStack() {
        final Card counter = put(me, "Negate", ZoneType.Exile);
        final Card removal = put(me, "Shatter", ZoneType.Exile);
        me.getGame().getStack().add(spell(opponent, "Divination"));
        assertSame(counter, freeSpell(removal, counter));
    }
}
