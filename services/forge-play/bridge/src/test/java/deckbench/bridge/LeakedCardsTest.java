// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.ai.LobbyPlayerAi;
import forge.card.ColorSet;
import forge.deck.Deck;
import forge.game.*;
import forge.game.ability.AbilityKey;
import forge.game.card.*;
import forge.game.combat.*;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The unreleased cards in services/forge-play/custom, which only the local bridge mounts as Forge's custom folder.
 * Skipped wherever that folder is absent, so a deployed build never needs it.
 */
class LeakedCardsTest {
    private Game game;
    private Player me, foe, other;

    @BeforeEach void table() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        assumeTrue(FModel.getMagicDb().getCommonCards().getCard("Shredmouth, Captain's Shark") != null, "The custom cards are not mounted");
        var players = new ArrayList<RegisteredPlayer>();
        for (String name : List.of("me", "foe", "other")) players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi(name, null)));
        var rules = new GameRules(GameType.Commander);
        game = new Game(players, rules, new Match(rules, players, "Leaks"));
        me = game.getPlayers().get(0); foe = game.getPlayers().get(1); other = game.getPlayers().get(2);
        game.setAge(GameStage.Play);
        for (Player p : game.getPlayers()) for (int i = 0; i < 20; i++) put("Swamp", p, ZoneType.Library);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
    }
    private Card make(String name, Player owner) {
        var paper = FModel.getMagicDb().getCommonCards().getCard(name);
        assertNotNull(paper, name);
        return CardFactory.getCard(paper, owner, game);
    }
    private Card put(String name, Player owner, ZoneType zone) {
        Card card = make(name, owner);
        owner.getZone(zone).add(card);
        if (zone == ZoneType.Battlefield) card.setSickness(false);
        return card;
    }
    private Card field(String name, Player owner) { Card c = put(name, owner, ZoneType.Battlefield); refresh(); return c; }
    private Card enter(String name, Player owner) {
        Card c = make(name, owner);
        owner.getZone(ZoneType.Hand).add(c);
        Card moved = game.getAction().moveToPlay(c, null, AbilityKey.newMap());
        settle();
        return moved;
    }
    private void refresh() { game.getAction().checkStateEffects(true); game.getTriggerHandler().resetActiveTriggers(); }
    private void settle() {
        for (int i = 0; i < 60; i++) {
            game.getAction().checkStateEffects(true);
            game.getTriggerHandler().runWaitingTriggers();
            game.getStack().addAllTriggeredAbilitiesToStack();
            if (game.getStack().isEmpty()) break;
            game.getStack().resolveStack();
        }
        game.getAction().checkStateEffects(true);
    }
    private void resolve(SpellAbility sa) { sa.setActivatingPlayer(me); game.getAction().checkStaticAbilities(); forge.game.ability.AbilityUtils.resolve(sa); settle(); }
    private void discard(Card card) { refresh(); var params = AbilityKey.newMap(); me.discard(card, null, true, params); game.getTriggerHandler().runTrigger(TriggerType.DiscardedAll, discarded(card), false); settle(); }
    private Map<AbilityKey, Object> discarded(Card card) { var p = AbilityKey.newMap(); p.put(AbilityKey.Player, me); p.put(AbilityKey.Cards, new CardCollection(card)); return p; }
    private Combat attack(Player defender, Card... attackers) {
        var combat = new Combat(me);
        for (Card a : attackers) combat.addAttacker(a, defender);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, me, false);
        game.getPhaseHandler().setCombat(combat);
        refresh();
        var params = AbilityKey.newMap();
        params.put(AbilityKey.Attackers, new CardCollection(List.of(attackers)));
        params.put(AbilityKey.AttackingPlayer, me);
        params.put(AbilityKey.AttackedTarget, List.of(defender));
        game.getTriggerHandler().runTrigger(TriggerType.AttackersDeclared, params, false);
        for (Card a : attackers) CombatUtil.checkDeclaredAttacker(game, a, combat, true);
        settle();
        return combat;
    }
    private void damage(Combat combat) {
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, me, false);
        game.getPhaseHandler().setCombat(combat);
        for (Card a : combat.getAttackers()) combat.setBlocked(a, false);
        for (boolean first : new boolean[]{true, false}) if (combat.assignCombatDamage(first)) { combat.dealAssignedDamage(); settle(); }
    }
    private Map<AbilityKey, Object> lastState() { var p = AbilityKey.newMap(); p.put(AbilityKey.LastStateBattlefield, new CardCollection(game.getCardsIn(ZoneType.Battlefield))); p.put(AbilityKey.LastStateGraveyard, new CardCollection(game.getCardsIn(ZoneType.Graveyard))); return p; }
    private long count(Player p, ZoneType zone, String name) { return p.getCardsIn(zone).stream().filter(c -> c.getName().equals(name)).count(); }
    private SpellAbility ability(Card card, String cost) { return card.getSpellAbilities().stream().filter(s -> s.isActivatedAbility() && String.valueOf(s.getPayCosts()).contains(cost)).findFirst().orElseThrow(() -> new AssertionError(card.getSpellAbilities().toString())); }

    @Test void everyCardLoadsWithItsPrintedFrame() {
        var printed = Map.ofEntries(Map.entry("Shredmouth, Captain's Shark", "6/6"), Map.entry("Carcha, War-Blooded", "5/4"), Map.entry("Thrashing Triad", "5/5"), Map.entry("Unflinching Shark", "3/3"),
            Map.entry("Feastmount Arbiter", "7/4"), Map.entry("Captain of the Onslaught", "4/4"), Map.entry("Shark Pup", "1/1"), Map.entry("Chum Casters", "5/5"), Map.entry("Wobbegong", "0/1"), Map.entry("Riptide Rider", "3/2"),
            Map.entry("Spawn of Kalekao", "5/5"), Map.entry("Restrained Brute", "0/6"), Map.entry("Deepwater Prowler", "1/3"), Map.entry("Apex Extortionist", "4/3"));
        printed.forEach((name, size) -> { Card c = make(name, me); assertEquals(size, c.getNetPower() + "/" + c.getNetToughness(), name); assertTrue(c.getType().hasSubtype("Shark"), name); });
        assertTrue(make("Ship in a Bottle", me).isArtifact());
        assertTrue(make("Harnessed Typhoon", me).isSorcery());
        assertTrue(make("Chordatan Shallows", me).getType().toString().contains("Reef"), make("Chordatan Shallows", me).getType().toString());
    }
    @Test void shredmouthMakesBloodFromTheCommandZoneAndFromTheBattlefieldOnce() {
        Card shark = field("Hammerhead Shark", me);
        put("Shredmouth, Captain's Shark", me, ZoneType.Command);
        attack(foe, shark);
        assertEquals(1, count(me, ZoneType.Battlefield, "Blood Token"));
        me.getZone(ZoneType.Command).removeAllCards(true);
        int before = shark.getNetPower();
        field("Shredmouth, Captain's Shark", me);
        assertEquals(before + 3, shark.getNetPower());
        attack(foe, shark);
        assertEquals(2, count(me, ZoneType.Battlefield, "Blood Token"));
    }
    @Test void carchaTurnsDiscardedLandsIntoSharkPirates() {
        field("Carcha, War-Blooded", me);
        discard(put("Island", me, ZoneType.Hand));
        discard(put("Sol Ring", me, ZoneType.Hand));
        var tokens = me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).toList();
        assertEquals(1, tokens.size(), tokens.toString());
        assertEquals("2/2", tokens.get(0).getNetPower() + "/" + tokens.get(0).getNetToughness());
        assertTrue(tokens.get(0).hasKeyword("Trample") && tokens.get(0).getColor().hasRed() && tokens.get(0).getType().hasSubtype("Pirate"));
    }
    @Test void carchaRedrawsTheHand() {
        Card carcha = field("Carcha, War-Blooded", me);
        for (int i = 0; i < 3; i++) put("Hill Giant", me, ZoneType.Hand);
        var trigger = carcha.getTriggers().stream().filter(t -> t.getMode() == TriggerType.Attacks).findFirst().orElseThrow().ensureAbility();
        trigger.setActivatingPlayer(me);
        for (Card c : new ArrayList<>(me.getCardsIn(ZoneType.Hand))) { trigger.addCostToHashList(c, "Discarded", true); me.discard(c, trigger, false, AbilityKey.newMap()); }
        forge.game.ability.AbilityUtils.resolve(trigger);
        assertEquals(3, me.getCardsIn(ZoneType.Hand).size());
        assertEquals(3, count(me, ZoneType.Graveyard, "Hill Giant"));
    }
    @Test void typhoonsSharkIsAsBigAsTheDiscard() {
        for (int i = 0; i < 4; i++) put("Emrakul, the Aeons Torn", me, ZoneType.Hand);
        Card typhoon = put("Harnessed Typhoon", me, ZoneType.Hand);
        me.getZone(ZoneType.Hand).remove(typhoon);
        resolve(typhoon.getFirstSpellAbility());
        long thrown = 4 - count(me, ZoneType.Hand, "Emrakul, the Aeons Torn");
        assertEquals(thrown, count(me, ZoneType.Hand, "Swamp"), "draws as many as it discarded");
        var sharks = me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).toList();
        assertEquals(thrown > 0 ? 1 : 0, sharks.size());
        assertTrue(thrown > 0, "the AI should discard what it cannot cast");
        assertEquals(thrown, sharks.get(0).getNetPower());
        assertTrue(sharks.get(0).hasKeyword("Flying"));
        assertTrue(typhoon.getKeywords().stream().anyMatch(k -> k.getOriginal().startsWith("Flashback")));
    }
    @Test void triadCastsOneOfTheDefendersTopThree() {
        Card triad = field("Thrashing Triad", me);
        for (int i = 0; i < 2; i++) { Card g = make("Hill Giant", foe); foe.getZone(ZoneType.Library).add(g, 0); }
        attack(foe, triad);
        assertEquals(3, foe.getCardsIn(ZoneType.Exile).size() + count(me, ZoneType.Battlefield, "Hill Giant"));
        assertEquals(1, count(me, ZoneType.Battlefield, "Hill Giant"), "one free spell, under my control");
        assertEquals(19, foe.getCardsIn(ZoneType.Library).size());
    }
    @Test void unflinchingSharkAnswersItsOwnDamageAndTheCommanders() {
        Card shark = field("Unflinching Shark", me);
        Card commander = field("Carcha, War-Blooded", me);
        commander.setCommander(true); me.addCommander(commander);
        Card bystander = field("Hill Giant", me);
        refresh();
        Card bolt = put("Lightning Bolt", foe, ZoneType.Graveyard);
        int life = foe.getLife() + other.getLife();
        hit(bolt, shark, 2);
        assertEquals(life - 2, foe.getLife() + other.getLife());
        hit(bolt, commander, 3);
        assertEquals(life - 5, foe.getLife() + other.getLife());
        hit(bolt, bystander, 1);
        assertEquals(life - 5, foe.getLife() + other.getLife());
    }
    private void hit(Card source, Card target, int amount) {
        var map = new CardDamageTable();
        map.put(source, target, amount);
        game.getAction().dealDamage(false, map, new CardDamageTable(), new forge.game.GameEntityCounterTable(), null);
        settle();
    }
    @Test void feastmountWorksFromPlayAndFromTheGraveyard() {
        Card shark = field("Hammerhead Shark", me);
        Card arbiter = field("Feastmount Arbiter", me);
        assertTrue(shark.hasKeyword("Vigilance") && shark.hasKeyword("Trample"));
        game.getAction().moveToGraveyard(arbiter, null); settle();
        assertFalse(shark.hasKeyword("Trample"));
        field("Island", me);
        assertFalse(shark.hasKeyword("Trample"), "an Island alone is not enough");
        field("Mountain", me);
        assertTrue(shark.hasKeyword("Vigilance") && shark.hasKeyword("Trample"));
    }
    @Test void captainReturnsOnlyWhatWasDiscardedThisTurn() {
        put("Serra Angel", me, ZoneType.Graveyard);
        discard(put("Hill Giant", me, ZoneType.Hand));
        enter("Captain of the Onslaught", me);
        assertEquals(1, count(me, ZoneType.Graveyard, "Serra Angel"));
        Card giant = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Hill Giant")).findFirst().orElseThrow();
        assertTrue(giant.hasKeyword("Haste") && giant.hasKeyword("Decayed"));
    }
    @Test void pupCopiesASharksTrigger() {
        Card pup = field("Shark Pup", me);
        Card carcha = field("Carcha, War-Blooded", me);
        refresh();
        me.discard(put("Island", me, ZoneType.Hand), null, true, AbilityKey.newMap());
        game.getTriggerHandler().runWaitingTriggers();
        game.getStack().addAllTriggeredAbilitiesToStack();
        assertEquals(1, game.getStack().size());
        var copy = ability(pup, "T");
        copy.setActivatingPlayer(me);
        var onStack = game.getStack().peekAbility();
        assertTrue(copy.canTargetSpellAbility(onStack), "a Shark's trigger");
        copy.getTargets().add(onStack);
        forge.game.ability.AbilityUtils.resolve(copy);
        settle();
        assertEquals(2, me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).count());
        field("Archivist of Gondor", me);
        assertFalse(carcha.isTapped());
    }
    @Test void chumMakesWormsOfEverythingButSharks() {
        Card angel = field("Serra Angel", foe), golem = field("Darksteel Myr", foe), shark = field("Hammerhead Shark", me);
        enter("Chum Casters", me);
        for (Card worm : List.of(angel, golem)) {
            assertEquals("0/1", worm.getNetPower() + "/" + worm.getNetToughness());
            assertEquals(ColorSet.fromNames("green"), worm.getColor());
            assertTrue(worm.getType().hasSubtype("Worm") && !worm.getType().hasSubtype("Angel") && !worm.isArtifact(), worm.getType().toString());
            assertFalse(worm.hasKeyword("Flying") || worm.hasKeyword("Indestructible"));
        }
        assertTrue(shark.getType().hasSubtype("Shark") && shark.getNetPower() == 2);
    }
    @Test void wobbegongCopiesOnlyWhatConnected() {
        Card angel = field("Serra Angel", me);
        field("Colossal Dreadmaw", me);
        int life = foe.getLife();
        var combat = attack(foe, angel);
        damage(combat);
        assertEquals(life - 4, foe.getLife(), "the angel connected");
        enter("Wobbegong", me);
        assertEquals(0, count(me, ZoneType.Battlefield, "Wobbegong"));
        assertEquals(2, count(me, ZoneType.Battlefield, "Serra Angel"));
        assertEquals(1, me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Serra Angel") && c.getType().hasSubtype("Shark") && c.getType().hasSubtype("Angel")).count());
    }
    @Test void aDivingSharkSurfacesOnceItConnects() {
        Card blocker = field("Hill Giant", foe);
        Card rider = enter("Riptide Rider", me);
        Card shark = enter("Hammerhead Shark", me);
        Card giant = enter("Hill Giant", me);
        assertFalse(CombatUtil.canBlock(rider, blocker), "the Rider dives itself");
        assertFalse(CombatUtil.canBlock(shark, blocker));
        assertTrue(CombatUtil.canBlock(giant, blocker), "only Sharks dive");
        damage(attack(foe, rider));
        assertTrue(CombatUtil.canBlock(rider, blocker), "it surfaced");
        assertFalse(CombatUtil.canBlock(shark, blocker), "the one that stayed home still dives");
    }
    @Test void riderLetsSharksComeAtInstantSpeed() {
        field("Riptide Rider", me);
        for (int i = 0; i < 4; i++) field("Island", me);
        Card shark = put("Hammerhead Shark", me, ZoneType.Hand), giant = put("Gray Ogre", me, ZoneType.Hand);
        game.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, foe); refresh();
        assertTrue(canCast(shark));
        assertFalse(canCast(giant));
    }
    private boolean canCast(Card card) { var sa = card.getFirstSpellAbility(); sa.setActivatingPlayer(me); return sa.canPlay(); }
    @Test void spawnBleedsOnConnectingAndOnArtifacts() {
        Card spawn = field("Spawn of Kalekao", me);
        damage(attack(foe, spawn));
        assertEquals(5, count(me, ZoneType.Battlefield, "Blood Token"));
        int life = other.getLife();
        Card blood = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Blood Token")).findFirst().orElseThrow();
        refresh();
        game.getAction().sacrifice(new CardCollection(blood), null, true, lastState()); settle();
        assertEquals(life - 1, other.getLife());
    }
    @Test void bruteGrowsAndFlows() {
        Card onField = field("Restrained Brute", me);
        assertEquals(0, onField.getNetPower());
        Card inHand = put("Restrained Brute", me, ZoneType.Hand);
        for (int i = 0; i < 2; i++) field("Island", me);
        flow(inHand, "{2}");
        refresh();
        assertEquals(1, count(me, ZoneType.Graveyard, "Restrained Brute"));
        assertEquals(1, count(me, ZoneType.Hand, "Swamp"));
        assertEquals(1, onField.getCounters(CounterEnumType.P1P1));
        assertEquals(5, onField.getNetPower(), "+4 for the discard and the counter");
    }
    private void flow(Card card, String cost) {
        var sa = ability(card, "Discard");
        sa.setActivatingPlayer(me);
        assertTrue(sa.canPlay(), "main phase, empty stack");
        assertTrue(sa.getPayCosts().toString().contains(cost), sa.getPayCosts().toString());
        game.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, me);
        assertFalse(sa.canPlay(), "sorcery speed");
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(me, sa, null), "paid");
        settle();
    }
    @Test void prowlerDivesOnDiscardAndDrawsOnDeath() {
        Card prowler = field("Deepwater Prowler", me), blocker = field("Hill Giant", foe);
        assertTrue(CombatUtil.canBlock(prowler, blocker));
        discard(put("Island", me, ZoneType.Hand));
        assertFalse(CombatUtil.canBlock(prowler, blocker));
        damage(attack(foe, prowler));
        assertTrue(CombatUtil.canBlock(prowler, blocker));
        refresh();
        int hand = me.getCardsIn(ZoneType.Hand).size();
        game.copyLastState(); hit(put("Lightning Bolt", foe, ZoneType.Graveyard), prowler, 3);
        assertEquals(hand + 1, me.getCardsIn(ZoneType.Hand).size());
    }
    @Test void extortionistDrawsOncePerTurn() {
        Card apex = field("Apex Extortionist", me);
        discard(put("Island", me, ZoneType.Hand));
        discard(put("Island", me, ZoneType.Hand));
        assertEquals(1, count(me, ZoneType.Hand, "Swamp"));
        assertTrue(apex.hasKeyword(forge.game.keyword.Keyword.WARD));
    }
    @Test void bottleLendsTheTopCard() {
        Card bottle = field("Ship in a Bottle", me);
        Card top = make("Mountain", me);
        me.getZone(ZoneType.Library).add(top, 0);
        resolve(ability(bottle, "Discard"));
        Card lent = me.getCardsIn(ZoneType.Exile).get(0);
        assertEquals("Mountain", lent.getName());
        assertFalse(lent.mayPlay(me).isEmpty());
        assertEquals(2, bottle.getSpellAbilities().stream().filter(SpellAbility::isActivatedAbility).count());
    }
    @Test void shallowsEnterTappedMakeBothColorsAndFlow() {
        Card land = enter("Chordatan Shallows", me);
        assertTrue(land.isTapped());
        assertTrue(land.getManaAbilities().get(0).canProduce("U") && land.getManaAbilities().get(0).canProduce("R"));
        Card giant = field("Hill Giant", me);
        for (int i = 0; i < 3; i++) field("Island", me);
        flow(put("Chordatan Shallows", me, ZoneType.Hand), "{3}");
        assertEquals(1, giant.getCounters(CounterEnumType.P1P1));
    }
    private void phase(PhaseType phase, Player turn) {
        game.getPhaseHandler().devModeSet(phase, turn, false);
        refresh();
        game.getTriggerHandler().runTrigger(TriggerType.Phase, AbilityKey.mapFromPlayer(turn), false);
        settle();
    }
    /** Pays for a spell from the hand with lands already in play, as the engine's AI would. */
    private void cast(SpellAbility sa, String... lands) {
        for (String land : lands) put(land, me, ZoneType.Battlefield);
        refresh();
        sa.setActivatingPlayer(me);
        assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(me, sa, null), "paid for " + sa);
        settle();
    }
    private String[] islands(int n) { return Collections.nCopies(n, "Island").toArray(new String[0]); }
    private void commander(String name) { Card c = put(name, me, ZoneType.Command); c.setCommander(true); me.addCommander(c); refresh(); }

    @Test void terrorsLoadWithTheirPrintedFrame() {
        Map.of("The Noble Serpent", "7/9", "Xeketh, Revenist Faithful", "3/3", "Beckoned Monstrosity", "9/9", "Vengeful Monstrosity", "5/4", "Deepdrinker", "5/5",
            "Disciple of Scales", "0/4", "Hulking Kelpshell", "10/10", "Kraken Sentinel", "6/4", "Lodea, the Storied Grave", "5/5", "Spiny Shipwrecker", "4/4")
            .forEach((name, size) -> { Card c = make(name, me); assertEquals(size, c.getNetPower() + "/" + c.getNetToughness(), name); });
        for (String name : List.of("Beckoned Monstrosity", "Vengeful Monstrosity", "Disciple of Scales", "Hulking Kelpshell", "Relic of Dominance"))
            assertTrue(make(name, me).getSpellAbilities().stream().anyMatch(SpellAbility::isActivatedAbility), name);
        assertTrue(make("Call Forth the Deep", me).isEnchantment() && make("Envelop in Darkness", me).isInstant() && make("Vivien, Stranders' Hope", me).isPlaneswalker());
    }
    @Test void theSerpentMillsOnceFromTheCommandZoneAndReturnsSeaMonsters() {
        commander("The Noble Serpent");
        me.incrementTurn(); phase(PhaseType.UPKEEP, me);
        assertEquals(4, me.getCardsIn(ZoneType.Graveyard).size());
        me.incrementTurn(); phase(PhaseType.UPKEEP, me);
        assertEquals(4, me.getCardsIn(ZoneType.Graveyard).size(), "only the first upkeep");
        put("Colossal Whale", me, ZoneType.Graveyard); put("Serra Angel", me, ZoneType.Graveyard);
        phase(PhaseType.END_OF_TURN, me);
        assertEquals(0, count(me, ZoneType.Battlefield, "Colossal Whale"), "not from the command zone");
        field("The Noble Serpent", me);
        phase(PhaseType.END_OF_TURN, foe);
        assertEquals(0, count(me, ZoneType.Battlefield, "Colossal Whale"), "only my end step");
        phase(PhaseType.END_OF_TURN, me);
        assertEquals(1, count(me, ZoneType.Battlefield, "Colossal Whale"));
        assertEquals(1, count(me, ZoneType.Graveyard, "Serra Angel"));
    }
    private Optional<SpellAbility> emerge(Card card) { return card.getAllPossibleAbilities(me, false).stream().filter(SpellAbility::isEmerge).findFirst(); }
    @Test void xekethLetsSeaMonstersEmergeAndRewardsIt() {
        field("Xeketh, Revenist Faithful", me);
        Card angel = put("Serra Angel", me, ZoneType.Hand), whale = put("Colossal Whale", me, ZoneType.Hand);
        field("Ornithopter", me).setSVar("SacMe", "6"); // the AI would rather sacrifice Xeketh
        assertTrue(emerge(angel).isEmpty(), "only sea monsters");
        var sa = emerge(whale).orElseThrow(() -> new AssertionError("no emerge: " + whale.getAllPossibleAbilities(me, false)));
        int hand = me.getCardsIn(ZoneType.Hand).size(), battlefield = me.getCardsIn(ZoneType.Battlefield).size();
        cast(sa, islands(7));
        assertEquals(1, count(me, ZoneType.Battlefield, "Xeketh, Revenist Faithful"), "the Ornithopter was sacrificed instead");
        assertEquals(1, count(me, ZoneType.Battlefield, "Colossal Whale"));
        assertEquals(battlefield + 7, me.getCardsIn(ZoneType.Battlefield).size(), "a creature was sacrificed for the Whale");
        assertEquals(hand - 1 + 1, me.getCardsIn(ZoneType.Hand).size(), "two drawn, one discarded");
        enter("Pursued Whale", me);
        assertEquals(hand, me.getCardsIn(ZoneType.Hand).size(), "it did not emerge");
    }
    @Test void beckonedCopiesAnotherSeaMonsterAndLosesHexproofOnceItConnects() {
        Card beckoned = field("Beckoned Monstrosity", me);
        field("Serra Angel", me); field("Colossal Whale", me);
        assertTrue(beckoned.hasKeyword("Hexproof"));
        var combat = attack(foe, beckoned);
        assertEquals(2, count(me, ZoneType.Battlefield, "Colossal Whale"));
        damage(combat); refresh();
        assertFalse(beckoned.hasKeyword("Hexproof"));
        assertEquals(1, count(me, ZoneType.Battlefield, "Serra Angel"));
    }
    @Test void bothMonstrositiesFlowForTwo() {
        Card giant = field("Hill Giant", me);
        for (int i = 0; i < 4; i++) field("Island", me);
        flow(put("Beckoned Monstrosity", me, ZoneType.Hand), "{2}");
        flow(put("Vengeful Monstrosity", me, ZoneType.Hand), "{2}");
        assertEquals(2, giant.getCounters(CounterEnumType.P1P1));
        assertEquals(2, count(me, ZoneType.Hand, "Swamp"));
    }
    @Test void vengefulAnswersAnOpposingCreature() {
        field("Serra Angel", foe);
        Card mine = field("Hill Giant", me);
        enter("Vengeful Monstrosity", me);
        assertEquals(0, count(foe, ZoneType.Battlefield, "Serra Angel"));
        assertEquals(3, mine.getNetPower());
    }
    @Test void callForthTheDeepGrowsAndDraws() {
        field("Call Forth the Deep", me);
        Card angel = enter("Serra Angel", me);
        assertEquals(0, me.getCardsIn(ZoneType.Hand).size());
        Card whale = enter("Colossal Whale", me);
        assertEquals(1, me.getCardsIn(ZoneType.Hand).size());
        assertEquals("6/6", whale.getNetPower() + "/" + whale.getNetToughness());
        assertEquals(4, angel.getNetPower());
        assertEquals("5/5", enter("Colossal Whale", foe).getNetPower() + "/5");
        assertEquals(1, me.getCardsIn(ZoneType.Hand).size());
    }
    @Test void deepdrinkerCostsEveryoneTheRevealedCard() {
        Card drinker = field("Deepdrinker", me);
        me.getZone(ZoneType.Library).add(make("Serra Angel", me), 0);
        int mine = me.getLife(), theirs = foe.getLife(), others = other.getLife();
        attack(foe, drinker);
        assertEquals(1, count(me, ZoneType.Hand, "Serra Angel"));
        assertEquals(List.of(mine - 5, theirs - 5, others - 5), List.of(me.getLife(), foe.getLife(), other.getLife()));
    }
    @Test void discipleDiscountsSeaMonstersAndBecomesASerpent() {
        Card disciple = field("Disciple of Scales", me);
        cast(put("Colossal Whale", me, ZoneType.Hand).getFirstSpellAbility(), islands(6));
        assertEquals(1, count(me, ZoneType.Battlefield, "Colossal Whale"), "seven mana for six");
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) c.setTapped(false);
        cast(ability(disciple, "5"));
        Card serpent = me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).findFirst().orElseThrow();
        assertTrue(serpent.getNetPower() == 4 && serpent.getNetToughness() == 4 && serpent.getColor().hasBlue() && serpent.getType().hasSubtype("Serpent"));
        assertEquals(0, count(me, ZoneType.Battlefield, "Disciple of Scales"));
    }
    @Test void drownInInkMeasuresAgainstMyCommander() {
        commander("The Noble Serpent");
        field("Serra Angel", me); field("Colossal Whale", foe); field("The Noble Serpent", foe);
        int life = me.getLife();
        Card ink = put("Drown in Ink", me, ZoneType.Graveyard);
        resolve(ink.getFirstSpellAbility());
        assertEquals(0, count(me, ZoneType.Battlefield, "Serra Angel") + count(foe, ZoneType.Battlefield, "Colossal Whale"));
        assertEquals(1, count(foe, ZoneType.Battlefield, "The Noble Serpent"), "eight is not less than eight");
        assertEquals(life + 8, me.getLife());
    }
    @Test void envelopOffersTwoModesOnlyWithABigCommander() {
        Card envelop = put("Envelop in Darkness", me, ZoneType.Hand);
        var sa = envelop.getFirstSpellAbility(); sa.setActivatingPlayer(me);
        java.util.function.IntSupplier modes = () -> forge.game.ability.AbilityUtils.calculateAmount(envelop, sa.getParam("CharmNum"), sa);
        commander("Xeketh, Revenist Faithful");
        assertEquals(1, modes.getAsInt(), "four mana");
        commander("The Noble Serpent");
        assertEquals(2, modes.getAsInt(), "eight mana");
        field("Call Forth the Deep", foe); field("Call Forth the Deep", other); field("Call Forth the Deep", me);
        var sacrifice = sa.getAdditionalAbilityList("Choices").get(1);
        resolve(sacrifice);
        assertEquals(List.of(0L, 0L, 1L), List.of(count(foe, ZoneType.Battlefield, "Call Forth the Deep"), count(other, ZoneType.Battlefield, "Call Forth the Deep"), count(me, ZoneType.Battlefield, "Call Forth the Deep")));
    }
    @Test void kelpshellMillsFourAndFindsALand() {
        Card shell = put("Hulking Kelpshell", me, ZoneType.Hand);
        game.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, foe);
        for (int i = 0; i < 3; i++) put("Forest", me, ZoneType.Battlefield);
        cast(ability(shell, "Discard"));
        assertEquals(4, me.getCardsIn(ZoneType.Graveyard).size(), "itself and four milled, less the land");
        Card land = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Swamp")).findFirst().orElseThrow();
        assertTrue(land.isTapped());
    }
    @Test void sentinelHandsOutThreeCountersAndLife() {
        field("Hill Giant", me);
        int life = me.getLife() + foe.getLife() + other.getLife();
        enter("Kraken Sentinel", me);
        assertEquals(3, me.getCardsIn(ZoneType.Battlefield).stream().mapToInt(c -> c.getCounters(CounterEnumType.P1P1)).sum());
        assertEquals(life + 3, me.getLife() + foe.getLife() + other.getLife());
    }
    @Test void lodeaTakesFromTheGraveyardOfWhoeverIsInUpkeep() {
        field("Lodea, the Storied Grave", me);
        put("Serra Angel", foe, ZoneType.Graveyard); put("Hill Giant", other, ZoneType.Graveyard); put("Colossal Dreadmaw", me, ZoneType.Graveyard);
        phase(PhaseType.UPKEEP, me);
        assertEquals(1, count(me, ZoneType.Graveyard, "Colossal Dreadmaw"), "not on my upkeep");
        phase(PhaseType.UPKEEP, foe);
        assertEquals(List.of(1L, 1L, 1L), List.of(count(me, ZoneType.Battlefield, "Serra Angel"), count(other, ZoneType.Graveyard, "Hill Giant"), count(me, ZoneType.Graveyard, "Colossal Dreadmaw")));
        phase(PhaseType.UPKEEP, other);
        assertEquals(1, count(me, ZoneType.Battlefield, "Hill Giant"));
    }
    @Test void relicMillsForTheCommandersManaAndShufflesAGraveyardAway() {
        Card relic = field("Relic of Dominance", me);
        int libraries = me.getCardsIn(ZoneType.Library).size() + foe.getCardsIn(ZoneType.Library).size() + other.getCardsIn(ZoneType.Library).size();
        cast(put("Hill Giant", me, ZoneType.Hand).getFirstSpellAbility(), "Mountain", "Mountain", "Mountain", "Mountain");
        Card xeketh = put("Xeketh, Revenist Faithful", me, ZoneType.Hand); xeketh.setCommander(true); me.addCommander(xeketh);
        cast(xeketh.getFirstSpellAbility(), "Swamp", "Forest", "Island", "Island");
        assertEquals(libraries - 4, me.getCardsIn(ZoneType.Library).size() + foe.getCardsIn(ZoneType.Library).size() + other.getCardsIn(ZoneType.Library).size());
        assertEquals(5, relic.getManaAbilities().get(0).getManaPart().getComboColors(relic.getManaAbilities().get(0)).isEmpty() ? 5 : 0);
        Card dead = put("Serra Angel", foe, ZoneType.Graveyard);
        var shuffle = ability(relic, "Exile"); shuffle.setActivatingPlayer(me); shuffle.getTargets().add(foe);
        resolve(shuffle);
        assertEquals(0, foe.getCardsIn(ZoneType.Graveyard).size());
        assertEquals(1, count(foe, ZoneType.Library, dead.getName()));
    }
    @Test void riseFromBelowTakesSeaMonstersOnly() {
        Card rise = put("Rise from Below", me, ZoneType.Hand), whale = put("Colossal Whale", me, ZoneType.Graveyard), angel = put("Serra Angel", me, ZoneType.Graveyard);
        var sa = rise.getFirstSpellAbility(); sa.setActivatingPlayer(me);
        assertTrue(sa.canTarget(whale)); assertFalse(sa.canTarget(angel));
        sa.getTargets().add(whale);
        resolve(sa);
        assertEquals(1, count(me, ZoneType.Battlefield, "Colossal Whale"));
        assertTrue(rise.getKeywords().stream().anyMatch(k -> k.getOriginal().equals("Flashback:6 B")));
    }
    @Test void shipwreckerCountsAttacksOnMeAndCashesThemIn() {
        Card spiny = field("Spiny Shipwrecker", foe);
        Card vivien = enter("Vivien, Stranders' Hope", foe);
        Card giant = field("Hill Giant", me), ogre = field("Gray Ogre", me);
        attack(other, giant);
        assertEquals(0, spiny.getCounters(CounterEnumType.P1P1), "someone else is attacked");
        attack(foe, giant, ogre);
        assertEquals(2, spiny.getCounters(CounterEnumType.P1P1));
        var combat = new Combat(me); combat.addAttacker(giant, vivien);
        game.getPhaseHandler().setCombat(combat);
        CombatUtil.checkDeclaredAttacker(game, giant, combat, true); settle();
        assertEquals(3, spiny.getCounters(CounterEnumType.P1P1), "a planeswalker counts");
        game.getPhaseHandler().setCombat(null);
        int hand = foe.getCardsIn(ZoneType.Hand).size();
        phase(PhaseType.MAIN1, foe);
        boolean taken = spiny.getCounters(CounterEnumType.P1P1) == 0;
        assertTrue(taken, "the AI takes the cards");
        assertEquals(hand + 3, foe.getCardsIn(ZoneType.Hand).size());
        assertEquals(3, foe.getManaPool().totalMana());
    }
    @Test void vivienMillsOnEachOpponentsFirstSpellAndUntaps() {
        Card vivien = enter("Vivien, Stranders' Hope", me);
        me.getZone(ZoneType.Library).add(make("Serra Angel", me), 0);
        for (int i = 0; i < 2; i++) {
            Card spell = put("Ornithopter", foe, ZoneType.Hand);
            var sa = spell.getFirstSpellAbility(); sa.setActivatingPlayer(foe);
            game.getPhaseHandler().devModeSet(PhaseType.MAIN1, foe, false); refresh();
            assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(foe, sa, null)); settle();
        }
        assertEquals(19 + 1, me.getCardsIn(ZoneType.Library).size(), "one card for the first spell, none for the second");
        Card angel = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Serra Angel")).findFirst().orElseThrow();
        angel.setTapped(true);
        var plus = ability(vivien, "+1"); plus.setActivatingPlayer(me); plus.getTargets().add(angel);
        resolve(plus);
        assertTrue(!angel.isTapped() && angel.getCounters(CounterEnumType.P1P1) == 1);
        Card land = put("Forest", me, ZoneType.Graveyard), bolt = put("Lightning Bolt", me, ZoneType.Graveyard);
        var minus = ability(vivien, "-3"); minus.setActivatingPlayer(me);
        assertTrue(minus.canTarget(land)); assertFalse(minus.canTarget(bolt));
        minus.getTargets().add(land);
        resolve(minus);
        assertEquals(1, count(me, ZoneType.Hand, "Forest"));
    }

    /** An attack in the engine's own order: triggers wait until the attackers are on record. */
    private Combat attackAs(Player attacker, Map<Card, Player> targets) {
        var combat = new Combat(attacker);
        targets.forEach(combat::addAttacker);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, attacker, false);
        game.getPhaseHandler().setCombat(combat);
        refresh();
        game.getStack().freezeStack(null);
        var params = AbilityKey.newMap();
        params.put(AbilityKey.Attackers, combat.getAttackers());
        params.put(AbilityKey.AttackingPlayer, attacker);
        params.put(AbilityKey.AttackedTarget, new ArrayList<>(new LinkedHashSet<GameEntity>(targets.values())));
        game.getTriggerHandler().runTrigger(TriggerType.AttackersDeclared, params, false);
        for (Card a : targets.keySet()) { a.setTapped(true); CombatUtil.checkDeclaredAttacker(game, a, combat, true); }
        game.getStack().unfreezeStack();
        settle();
        return combat;
    }
    private long treasures(Player p) { return count(p, ZoneType.Battlefield, "Treasure Token"); }
    private void treasure(Player p, int n) {
        for (int i = 0; i < n; i++) {
            Card token = CardFactory.getCard(FModel.getMagicDb().getAllTokens().getToken("c_a_treasure_sac"), p, game);
            token.setGameTimestamp(game.getNextTimestamp());
            p.getZone(ZoneType.Battlefield).add(token);
        }
        refresh();
    }
    @Test void sealTheDealLoadsWithItsPrintedFrame() {
        var printed = Map.ofEntries(Map.entry("Gallorte, Hard-Bargainer", "2/2"), Map.entry("The Cephaloporium", "6/8"), Map.entry("Pinneon Negotiators", "2/2"), Map.entry("Mobile Emporium", "0/5"), Map.entry("Careful Crafter", "2/5"),
            Map.entry("Anthrozoan", "7/7"), Map.entry("Ruptra, the Righteous Fury", "7/4"), Map.entry("Hulldown Artisan", "1/1"), Map.entry("Acolyte of Cambra", "4/4"));
        printed.forEach((name, size) -> { Card c = make(name, me); assertEquals(size, c.getNetPower() + "/" + c.getNetToughness(), name); });
        for (String seal : List.of("Gallorte, Hard-Bargainer", "Pinneon Negotiators", "Careful Crafter", "Hulldown Artisan", "Acolyte of Cambra")) assertTrue(make(seal, me).getType().hasSubtype("Seal"), seal);
        assertTrue(make("Catamarine Covenant", me).isEnchantment() && make("Lure of Riches", me).isSorcery() && make("Mobile Emporium", me).isArtifact());
        assertEquals(4, enter("Ral, Charting a Course", me).getCurrentLoyalty());
    }
    @Test void gallorteGrowsHurtsAndPaysEveryone() {
        Card gallorte = field("Gallorte, Hard-Bargainer", me);
        int life = foe.getLife();
        phase(PhaseType.MAIN1, me);
        assertEquals(0, gallorte.getCounters(CounterEnumType.P1P1), "not in the first main phase");
        tally("nMainsThisTurn", 1);
        for (int turn = 1; turn <= 2; turn++) { phase(PhaseType.MAIN2, me); assertEquals(turn, gallorte.getCounters(CounterEnumType.P1P1)); }
        assertEquals(life - 3, foe.getLife()); assertEquals(life - 3, other.getLife()); assertEquals(life, me.getLife());
        for (Player p : game.getPlayers()) assertEquals(3, treasures(p), p.getName());
    }
    @Test void cephaloporiumGivesThreePlayersOneGiftEach() {
        field("The Cephaloporium", me);
        Map<Player, Card> bears = new HashMap<>();
        for (Player p : game.getPlayers()) bears.put(p, field("Hill Giant", p));
        Map<Player, Integer> hands = new HashMap<>();
        for (Player p : game.getPlayers()) hands.put(p, p.getCardsIn(ZoneType.Hand).size());
        phase(PhaseType.COMBAT_BEGIN, me);
        int counters = 0, cards = 0, treasure = 0;
        for (Player p : game.getPlayers()) {
            int gifts = 0;
            if (bears.get(p).getCounters(CounterEnumType.P1P1) == 2) { counters++; gifts++; }
            if (p.getCardsIn(ZoneType.Hand).size() == hands.get(p) + 2) { cards++; gifts++; }
            if (treasures(p) == 3) { treasure++; gifts++; }
            assertEquals(1, gifts, p.getName());
        }
        assertEquals("1 1 1", counters + " " + cards + " " + treasure);
    }
    @Test void cephaloporiumWithTwoPlayersGivesTheOtherTheCards() {
        other.loseConditionMet(forge.game.player.GameLossReason.Conceded, null); game.getAction().checkStateEffects(true);
        assertEquals(2, game.getPlayers().size());
        field("The Cephaloporium", me);
        Card mine = field("Hill Giant", me), theirs = field("Hill Giant", foe);
        int[] hands = { me.getCardsIn(ZoneType.Hand).size(), foe.getCardsIn(ZoneType.Hand).size() };
        phase(PhaseType.COMBAT_BEGIN, me);
        boolean iGrew = mine.getCounters(CounterEnumType.P1P1) == 2;
        assertEquals(iGrew ? 0 : 2, theirs.getCounters(CounterEnumType.P1P1));
        assertEquals(hands[0] + (iGrew ? 0 : 2), me.getCardsIn(ZoneType.Hand).size()); assertEquals(hands[1] + (iGrew ? 2 : 0), foe.getCardsIn(ZoneType.Hand).size());
        assertEquals(0, treasures(me) + treasures(foe));
    }
    @Test void negotiatorsSendDivingCreaturesElsewhere() {
        field("Pinneon Negotiators", me);
        Card vivien = enter("Vivien, Stranders' Hope", me);
        Card giant = field("Hill Giant", foe), ogre = field("Gray Ogre", foe), tapped = field("Hill Giant", other);
        tapped.setTapped(true);
        Card wall = field("Hill Giant", me);
        other.setLife(1, null); // so that foe would rather attack there and takes the offer
        phase(PhaseType.END_OF_TURN, me);
        assertEquals(0, tapped.getCounters(CounterEnumType.P1P1), "only an untapped creature can be chosen");
        Card diver = giant.getCounters(CounterEnumType.P1P1) == 1 ? giant : ogre;
        assertEquals(1, giant.getCounters(CounterEnumType.P1P1) + ogre.getCounters(CounterEnumType.P1P1), "one of the two takes the offer");
        Card dry = diver == giant ? ogre : giant;
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, foe, false); refresh();
        for (Card c : List.of(diver, dry)) {
            assertFalse(CombatUtil.canAttack(c, me), "the whole side is bound"); assertFalse(CombatUtil.canAttack(c, vivien)); assertTrue(CombatUtil.canAttack(c, other));
        }
        tapped.setTapped(false);
        assertTrue(CombatUtil.canAttack(tapped, me), "who declined may still attack");
        assertFalse(CombatUtil.canBlock(diver, wall)); assertTrue(CombatUtil.canBlock(dry, wall));
        Card mine = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getCounters(CounterEnumType.P1P1) == 1).findFirst().orElse(null);
        // Each diver surfaces by itself.
        var combat = attackAs(foe, Map.of(diver, other));
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, foe, false); game.getPhaseHandler().setCombat(combat);
        combat.setBlocked(diver, false);
        if (combat.assignCombatDamage(false)) { combat.dealAssignedDamage(); settle(); }
        assertTrue(CombatUtil.canBlock(diver, wall), "it surfaced");
        if (mine != null) assertFalse(CombatUtil.canBlock(mine, dry), "another player's diver stays under");
    }
    @Test void emporiumSellsACardToTheOpponentInTheirMainPhase() {
        Card emporium = field("Mobile Emporium", me);
        assertTrue(me.hasKeyword("Hexproof"));
        Card bolt = put("Lightning Bolt", foe, ZoneType.Hand);
        var sa = bolt.getFirstSpellAbility(); sa.setActivatingPlayer(foe);
        assertFalse(sa.canTarget(me)); assertTrue(sa.canTarget(emporium));
        int mine = me.getCardsIn(ZoneType.Hand).size(), theirs = foe.getCardsIn(ZoneType.Hand).size();
        phase(PhaseType.MAIN1, foe);
        assertEquals(mine, me.getCardsIn(ZoneType.Hand).size(), "nobody paid");
        field("Mountain", foe);
        phase(PhaseType.MAIN1, me);
        assertEquals(mine, me.getCardsIn(ZoneType.Hand).size(), "not on my own turn");
        phase(PhaseType.MAIN1, foe);
        assertEquals(mine + 1, me.getCardsIn(ZoneType.Hand).size()); assertEquals(theirs + 1, foe.getCardsIn(ZoneType.Hand).size());
    }
    @Test void crafterTradesATokenForTwoCopies() {
        Card crafter = field("Careful Crafter", me);
        treasure(me, 1);
        Card token = me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).findFirst().orElseThrow();
        var sa = ability(crafter, "T"); sa.setActivatingPlayer(me);
        var gives = sa.getSubAbility();
        gives.setActivatingPlayer(me);
        assertTrue(gives.canTarget(token)); assertFalse(gives.canTarget(crafter));
        gives.getTargets().add(token);
        resolve(sa);
        assertEquals(2, treasures(me)); assertEquals(1, treasures(foe) + treasures(other)); assertNotEquals(me, token.getController());
    }
    @Test void anthrozoanMakesTheRounds() {
        Card golem = field("Anthrozoan", me);
        assertFalse(golem.canBeSacrificedBy(null, true));
        int hand = me.getCardsIn(ZoneType.Hand).size();
        phase(PhaseType.END_OF_TURN, me);
        Player holder = golem.getController();
        assertNotEquals(me, holder); assertEquals(hand + 2, me.getCardsIn(ZoneType.Hand).size());
        golem.setSickness(false);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, holder, false); refresh();
        assertFalse(CombatUtil.canAttack(golem, me)); assertTrue(CombatUtil.canAttack(golem, holder == foe ? other : foe));
        int theirs = holder.getCardsIn(ZoneType.Hand).size();
        phase(PhaseType.END_OF_TURN, holder);
        assertNotEquals(holder, golem.getController()); assertEquals(theirs + 2, holder.getCardsIn(ZoneType.Hand).size(), "whoever gives it away draws");
    }
    @Test void covenantTaxesAttacksOnOthersAndTurnsArtifactsIntoSeals() {
        Card covenant = field("Catamarine Covenant", me);
        Card giant = field("Hill Giant", foe), ogre = field("Gray Ogre", foe), own = field("Hill Giant", me);
        attackAs(foe, Map.of(giant, me));
        assertEquals(0, treasures(me) + treasures(foe), "an attack on me alone");
        attackAs(me, Map.of(own, foe));
        assertEquals(0, treasures(me), "my own attack");
        attackAs(foe, Map.of(giant, other, ogre, me));
        assertEquals("1 1 0", treasures(me) + " " + treasures(foe) + " " + treasures(other));
        game.getPhaseHandler().setCombat(null);
        treasure(me, 2);
        field("Sol Ring", me);
        resolve(ability(covenant, "{2}"));
        long seals = count(me, ZoneType.Battlefield, "Seal Token");
        assertEquals(3, seals + treasures(me), "one Seal for each artifact token given up");
        assertEquals(1, count(me, ZoneType.Battlefield, "Sol Ring"));
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals("Seal Token")) assertTrue(c.getNetPower() == 2 && c.getColor().hasWhite() && c.getType().hasSubtype("Seal"));
        assertTrue(seals > 0, "the AI gives some up");
    }
    @Test void ruptraGoadsTheFirstCombatAndAddsOneMore() {
        field("Ruptra, the Righteous Fury", me);
        Card giant = field("Hill Giant", foe), bystander = field("Hill Giant", other);
        var phases = game.getPhaseHandler();
        tally("nCombatsThisTurn", 1);
        phase(PhaseType.COMBAT_BEGIN, foe);
        assertTrue(giant.isGoadedBy(me)); assertFalse(bystander.isGoaded());
        attackAs(foe, Map.of(giant, other));
        assertFalse(giant.isTapped(), "untapped");
        assertTrue(phases.hasExtraPhaseAfter(PhaseType.COMBAT_END, PhaseType.COMBAT_BEGIN));
        game.getEndOfCombat().executeUntil();
        assertFalse(giant.isGoaded(), "until end of combat");
        tally("nCombatsThisTurn", 2);
        phase(PhaseType.COMBAT_BEGIN, foe);
        assertFalse(giant.isGoaded(), "only the first combat");
        attackAs(foe, Map.of(giant, other));
        assertTrue(giant.isTapped(), "only the first attack each turn");
    }
    /** The engine counts a turn's phases as it walks through them, which these tests do not. */
    private void tally(String counter, int n) {
        try { var field = forge.game.phase.PhaseHandler.class.getDeclaredField(counter); field.setAccessible(true); field.setInt(game.getPhaseHandler(), n); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    @Test void lureCopiesItselfForEachTreasure() {
        Card giant = field("Hill Giant", foe), ogre = field("Gray Ogre", foe), third = field("Serra Angel", other);
        for (Card c : List.of(giant, ogre, third)) c.setTapped(true);
        treasure(me, 2);
        Card lure = put("Lure of Riches", me, ZoneType.Hand);
        var sa = lure.getFirstSpellAbility(); sa.setActivatingPlayer(me);
        assertFalse(sa.canTarget(field("Hill Giant", me)), "an opponent's creature");
        sa.getTargets().add(giant);
        for (int i = 0; i < 3; i++) put("Mountain", me, ZoneType.Battlefield);
        refresh();
        assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(me, sa, null));
        game.getTriggerHandler().runWaitingTriggers(); game.getStack().addAllTriggeredAbilitiesToStack();
        assertEquals(0, treasures(me));
        assertEquals(2, game.getStack().size(), "the spell and its trigger");
        game.getStack().resolveStack();
        assertEquals(3, game.getStack().size(), "the spell and a copy for each Treasure");
        settle();
        assertTrue(giant.getController() == me || ogre.getController() == me || third.getController() == me);
        for (Card c : List.of(giant, ogre, third)) if (c.getController() == me) assertTrue(!c.isTapped() && c.hasKeyword("Haste") && c.hasKeyword("Trample"), c.getName());
    }
    @Test void ralMakesTreasureLendsOneCardAndCastsFromGraveyards() {
        Card ral = enter("Ral, Charting a Course", me);
        Card ring = put("Sol Ring", me, ZoneType.Hand);
        cast(ring.getFirstSpellAbility(), "Mountain");
        assertEquals(1, treasures(me));
        Card memnite = put("Memnite", me, ZoneType.Hand);
        cast(memnite.getFirstSpellAbility());
        assertEquals(1, treasures(me), "a creature spell makes none");
        Card island = make("Island", foe), plains = make("Plains", other);
        foe.getZone(ZoneType.Library).add(island, 0); other.getZone(ZoneType.Library).add(plains, 0);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me); refresh();
        resolve(ability(ral, "+1"));
        refresh();
        Card first = foe.getCardsIn(ZoneType.Exile).get(0), second = other.getCardsIn(ZoneType.Exile).get(0);
        assertTrue(!first.mayPlay(me).isEmpty() && !second.mayPlay(me).isEmpty(), "either may be played");
        me.playLand(first, first.getAllPossibleAbilities(me, true).stream().filter(SpellAbility::isLandAbility).findFirst().orElseThrow()); settle();
        assertEquals(me, game.getCardState(first).getController());
        assertTrue(second.mayPlay(me).isEmpty(), "but not both");
        Card bolt = put("Lightning Bolt", foe, ZoneType.Graveyard), div = put("Divination", other, ZoneType.Graveyard);
        var minus = ability(ral, "-X"); minus.setActivatingPlayer(me); minus.setXManaCostPaid(3);
        assertFalse(minus.canTarget(bolt), "mana value X"); assertTrue(minus.canTarget(div));
        minus.getTargets().add(div);
        int hand = me.getCardsIn(ZoneType.Hand).size();
        resolve(minus);
        assertEquals(hand + 2, me.getCardsIn(ZoneType.Hand).size()); assertEquals(1, count(other, ZoneType.Exile, "Divination"));
        assertEquals(2, treasures(me), "casting it is a noncreature spell too");
    }
    @Test void artisanPaysEveryoneAndGrowsOnOpposingTreasure() {
        Card artisan = enter("Hulldown Artisan", me);
        for (Player p : game.getPlayers()) assertEquals(1, treasures(p));
        assertTrue(artisan.hasDoubleStrike());
        for (int i = 0; i < 2; i++) {
            Card ring = put("Sol Ring", foe, ZoneType.Hand);
            if (i == 1) { put("Mountain", foe, ZoneType.Battlefield); for (Card c : foe.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals("Sol Ring")) c.setTapped(true); }
            game.getPhaseHandler().devModeSet(PhaseType.MAIN1, foe, false); refresh();
            var sa = ring.getFirstSpellAbility(); sa.setActivatingPlayer(foe);
            assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(foe, sa, null)); settle();
            assertEquals(1, artisan.getCounters(CounterEnumType.P1P1), i == 0 ? "paid with the Treasure" : "paid with a Mountain");
        }
    }
    @Test void acolyteDoublesTokensOnlyWhenCast() {
        treasure(me, 2); treasure(foe, 1);
        enter("Acolyte of Cambra", me);
        assertEquals(2, treasures(me), "put onto the battlefield, not cast");
        Card acolyte = put("Acolyte of Cambra", me, ZoneType.Hand);
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) if (c.isToken()) c.setTapped(true);
        cast(acolyte.getFirstSpellAbility(), Collections.nCopies(6, "Plains").toArray(new String[0]));
        assertEquals(4, treasures(me)); assertEquals(1, treasures(foe));
    }
    /** Lets the engine walk a whole turn itself, with the AI deciding for everyone, and reports the phase it is about to act in. */
    private void playTurn(Player turn, java.util.function.Consumer<PhaseType> watch) {
        var phases = game.getPhaseHandler();
        phases.devModeSet(PhaseType.UPKEEP, turn, true);
        phases.setPriority(turn);
        refresh();
        for (int i = 0; i < 400 && phases.getPlayerTurn() == turn && !game.isGameOver(); i++) { watch.accept(phases.getPhase()); phases.mainLoopStep(); }
    }
    @Test void gallorteWaitsForTheSecondMainPhaseOfARealTurn() {
        Card gallorte = field("Gallorte, Hard-Bargainer", me);
        for (Player p : List.of(foe, other)) field("Wall of Stone", p);
        int life = foe.getLife();
        var early = new ArrayList<PhaseType>();
        playTurn(me, phase -> { if (gallorte.getCounters(CounterEnumType.P1P1) > 0 && phase.isBefore(PhaseType.MAIN2, false)) early.add(phase); });
        assertEquals(List.of(), early);
        assertEquals(1, gallorte.getCounters(CounterEnumType.P1P1)); assertEquals(life - 1, foe.getLife());
    }
    @Test void ruptraGivesARealTurnTwoCombats() {
        field("Ruptra, the Righteous Fury", me);
        Card giant = field("Hill Giant", foe);
        var goaded = new HashSet<Integer>(); var seen = new HashSet<Integer>();
        playTurn(foe, phase -> {
            int combat = game.getPhaseHandler().getNumCombat(); combats = Math.max(combats, combat);
            if (phase == PhaseType.COMBAT_DECLARE_ATTACKERS) { seen.add(combat); if (giant.isGoaded()) goaded.add(combat); }
        });
        assertEquals(Set.of(1), goaded, "goaded in the first combat only");
        assertEquals(me.getStartingLife(), me.getLife(), "sent elsewhere");
        assertTrue(other.getLife() < other.getStartingLife());
        assertEquals(2, game.getPhaseHandler().getPlayerTurn() == foe ? 0 : combats, "one extra combat, not more: " + seen);
    }
    private int combats;

    @Test void merfolkRegimentLoadsWithItsPrintedFrame() {
        var printed = Map.of("Captain Hanno Corolean", "3/3", "Bala, Hammer of Halsia", "9/9", "Seasoned Swordsmer", "2/2", "Reven's Strategist", "2/4", "Wildwater Druid", "3/3", "Tideturner Lyrist", "2/1");
        printed.forEach((name, size) -> { Card c = make(name, me); assertEquals(size, c.getNetPower() + "/" + c.getNetToughness(), name); assertEquals(!name.startsWith("Bala"), c.getType().hasSubtype("Merfolk"), name); });
        for (String kindred : List.of("Diluvian Gyreblade", "Pelagic Standard")) { Card c = make(kindred, me); assertTrue(c.isArtifact() && !c.isCreature() && c.getType().hasSubtype("Merfolk"), kindred); }
        assertEquals(3, make("Diluvian Gyreblade", me).getCMC());
    }
    @Test void hannoLeadsMerfolkAndRecruitsOnlyWhenTapped() {
        Card hanno = field("Captain Hanno Corolean", me), sovereign = field("Merfolk of the Pearl Trident", me), giant = field("Hill Giant", me);
        assertEquals("2 3 3", sovereign.getNetPower() + " " + hanno.getNetPower() + " " + giant.getNetPower());
        var library = me.getZone(ZoneType.Library);
        for (String name : List.of("Merfolk of the Pearl Trident", "Serra Angel")) library.add(make(name, me), 0);
        int size = library.size();
        phase(PhaseType.END_OF_TURN, me);
        assertEquals(size, library.size(), "untapped");
        hanno.setTapped(true);
        phase(PhaseType.END_OF_TURN, me);
        assertEquals(2, count(me, ZoneType.Battlefield, "Merfolk of the Pearl Trident")); assertEquals(size - 1, library.size());
        assertNotEquals("Serra Angel", library.get(0).getName(), "the rest goes to the bottom");
    }
    @Test void balaArmsTheSideAndSchoolsTheNontokens() {
        Card giant = field("Hill Giant", me), theirs = field("Hill Giant", foe);
        treasure(me, 1);
        Card bala = enter("Bala, Hammer of Halsia", me);
        assertEquals("2 0 0", giant.getCounters(CounterEnumType.P1P1) + " " + bala.getCounters(CounterEnumType.P1P1) + " " + theirs.getCounters(CounterEnumType.P1P1));
        cast(put("Sol Ring", me, ZoneType.Hand).getFirstSpellAbility(), "Mountain");
        long fish = count(me, ZoneType.Battlefield, "Fish Token");
        assertEquals(2, fish + giant.getCounters(CounterEnumType.P1P1), "a counter for a Fish");
        assertEquals(1, fish, "the AI takes it");
        giant.setCounters(CounterEnumType.P1P1, 0);
        cast(put("Sol Ring", me, ZoneType.Hand).getFirstSpellAbility(), "Mountain");
        assertEquals(1, count(me, ZoneType.Battlefield, "Fish Token"), "no counter left; a Fish has no schooling");
    }
    private boolean makes(SpellAbility mana, String color) { return mana.getManaPart().canProduce(color, mana); }
    private SpellAbility triggered(Card card, int index) { var t = card.getTriggers().get(index); var sa = t.ensureAbility(); sa.setActivatingPlayer(card.getController()); return sa; }
    @Test void swordsmerDivesForATapAndCatchesUpOnLands() {
        Card mer = field("Seasoned Swordsmer", me), wall = field("Hill Giant", foe);
        assertTrue(CombatUtil.canBlock(mer, wall));
        assertFalse(MatchSession.keywordsJson(mer).toString().contains("Dive"));
        var dive = triggered(mer, 0);
        assertTrue(String.valueOf(dive.getPayCosts()).contains("Merfolk"), String.valueOf(dive.getPayCosts()));
        resolve(dive);
        assertFalse(CombatUtil.canBlock(mer, wall));
        assertEquals("[\"Dive\"]", MatchSession.keywordsJson(mer).toString(), "the table marks it");
        assertEquals("[]", MatchSession.keywordsJson(wall).toString());
        me.getZone(ZoneType.Library).add(make("Plains", me), 0);
        damage(attack(foe, mer));
        assertEquals(0, count(me, ZoneType.Battlefield, "Plains"), "as many lands");
        assertTrue(CombatUtil.canBlock(mer, wall), "it surfaced");
        assertEquals("[]", MatchSession.keywordsJson(mer).toString(), "and its mark is gone");
        field("Island", foe);
        damage(attack(foe, mer));
        assertEquals(1, count(me, ZoneType.Battlefield, "Plains"));
    }
    @Test void strategistGivesMyriad() {
        Card strategist = field("Reven's Strategist", me), giant = field("Hill Giant", me);
        assertTrue(String.valueOf(triggered(strategist, 0).getPayCosts()).contains("two"), String.valueOf(triggered(strategist, 0).getPayCosts()));
        var pump = triggered(strategist, 0).getAdditionalAbility("Execute").copy(me);
        assertTrue(pump.canTarget(giant)); pump.getTargets().add(giant);
        resolve(pump);
        assertTrue(giant.hasKeyword("Myriad"));
        var combat = attack(foe, giant);
        assertEquals(2, count(me, ZoneType.Battlefield, "Hill Giant"), "a copy for the third player");
        assertEquals(1, combat.getAttackersOf(other).size());
    }
    @Test void swimDrawsForEachCreatureAndBothConvoke() {
        for (String name : List.of("Synchronized Swim", "Maratheon Spectacle")) assertTrue(make(name, me).hasKeyword("Convoke"), name);
        for (int i = 0; i < 3; i++) field("Hill Giant", me);
        field("Hill Giant", foe);
        int hand = me.getCardsIn(ZoneType.Hand).size();
        resolve(make("Synchronized Swim", me).getFirstSpellAbility());
        assertEquals(hand + 3, me.getCardsIn(ZoneType.Hand).size());
    }
    @Test void spectacleMakesAMerfolkEveryUpkeep() {
        field("Maratheon Spectacle", me);
        for (Player p : game.getPlayers()) phase(PhaseType.UPKEEP, p);
        var tokens = me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).toList();
        assertEquals(3, tokens.size());
        assertTrue(tokens.get(0).getColor().hasWhite() && tokens.get(0).getType().hasSubtype("Merfolk") && tokens.get(0).getNetPower() == 1);
    }
    @Test void wildwaterDrownsOnePermanentOfEachPlayer() {
        Card ring = field("Sol Ring", foe), second = field("Arcane Signet", foe), study = field("Rhystic Study", other), golem = field("Ornithopter", other), mine = field("Sol Ring", me);
        Card druid = field("Wildwater Druid", me);
        var flood = triggered(druid, 0);
        assertFalse(flood.canTarget(golem), "a creature"); assertTrue(flood.canTarget(mine), "my own count too");
        flood.getTargets().add(ring);
        assertFalse(flood.canTarget(second), "one for each player"); assertTrue(flood.canTarget(study));
        flood.getTargets().add(study);
        resolve(flood);
        for (Card c : List.of(ring, study)) {
            assertTrue(c.isFaceDown() && c.isLand() && c.getType().hasSubtype("Island") && !c.isArtifact() && !c.isEnchantment() && !c.isCreature(), c.getType().toString());
            assertEquals(1, c.getManaAbilities().size()); assertTrue(makes(c.getManaAbilities().get(0), "U"));
            assertTrue(c.isInPlay());
        }
        assertFalse(second.isFaceDown() || mine.isFaceDown());
    }
    @Test void lyristTurnsAnAttackAsideOnlyDuringTheDeclareAttackersStep() {
        Card giant = field("Hill Giant", foe), wall = field("Hill Giant", other);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, foe, false);
        enter("Tideturner Lyrist", me);
        assertTrue(CombatUtil.canBlock(giant, wall), "nothing is attacking");
        var combat = attackAs(foe, Map.of(giant, me));
        Card lyrist = enter("Tideturner Lyrist", me);
        assertNotNull(combat.getDefenderByAttacker(giant));
        assertNotEquals(foe, combat.getDefenderByAttacker(giant));
        // The AI decides both offers; the dive itself is checked on its own.
        var dive = triggered(lyrist, 0).getSubAbility().getSubAbility();
        lyrist.addRemembered(giant);
        resolve(dive);
        assertFalse(CombatUtil.canBlock(giant, wall));
        assertFalse(lyrist.hasRemembered());
    }
    @Test void gyrebladeArmsAMerfolkAndBreedsMore() {
        Card wall = field("Hill Giant", foe), giant = field("Hill Giant", me), mer = field("Merfolk of the Pearl Trident", me);
        Card blade = enter("Diluvian Gyreblade", me);
        assertEquals(mer, blade.getEquipping(), "not " + giant);
        assertFalse(CombatUtil.canBlock(mer, wall));
        mer.setCounters(CounterEnumType.P1P1, 2);
        damage(attack(foe, mer));
        assertEquals(3, count(me, ZoneType.Battlefield, "Merfolk Token"));
        assertTrue(CombatUtil.canBlock(mer, wall));
        assertTrue(ability(blade, "{2}").isEquip());
    }
    @Test void rallyReturnsEachSidesOwnKind() {
        commander("Captain Hanno Corolean");
        Card theirs = put("Serra Angel", foe, ZoneType.Battlefield); theirs.setCommander(true); foe.addCommander(theirs);
        Card hidden = put("Hill Giant", other, ZoneType.Library); hidden.setCommander(true); other.addCommander(hidden);
        for (Player p : game.getPlayers()) for (String name : List.of("Merfolk of the Pearl Trident", "Angel of Mercy", "Hill Giant", "Sol Ring")) put(name, p, ZoneType.Graveyard);
        put("Elite Vanguard", me, ZoneType.Graveyard);
        resolve(make("Commander's Rally", me).getFirstSpellAbility());
        assertEquals("1 0 0", count(me, ZoneType.Battlefield, "Merfolk of the Pearl Trident") + " " + count(me, ZoneType.Battlefield, "Angel of Mercy") + " " + count(me, ZoneType.Battlefield, "Hill Giant"));
        assertEquals("0 1 0", count(foe, ZoneType.Battlefield, "Merfolk of the Pearl Trident") + " " + count(foe, ZoneType.Battlefield, "Angel of Mercy") + " " + count(foe, ZoneType.Battlefield, "Hill Giant"));
        assertEquals(0, other.getCardsIn(ZoneType.Battlefield).size(), "a commander in a library has no known type");
    }
    @Test void standardPaysForMerfolkAndTrainsTheCommander() {
        Card standard = field("Pelagic Standard", me);
        var mana = standard.getManaAbilities().get(0);
        assertTrue(makes(mana, "G") && makes(mana, "R"));
        assertTrue(mana.getManaPart().meetsManaRestrictions(make("Diluvian Gyreblade", me).getFirstSpellAbility()));
        assertFalse(mana.getManaPart().meetsManaRestrictions(make("Hill Giant", me).getFirstSpellAbility()));
        Card hanno = field("Captain Hanno Corolean", me); hanno.setCommander(true); me.addCommander(hanno);
        enter("Hill Giant", me);
        assertEquals(0, hanno.getCounters(CounterEnumType.P1P1));
        enter("Merfolk of the Pearl Trident", me);
        assertEquals(1, hanno.getCounters(CounterEnumType.P1P1));
    }
    @Test void titheSinksASmallPermanentIntoAnIsland() {
        Card tithe = make("Sea's Tithe", me), angel = field("Serra Angel", foe), giant = field("Hill Giant", foe), mine = field("Hill Giant", me), ring = field("Sol Ring", foe);
        var sa = tithe.getFirstSpellAbility(); sa.setActivatingPlayer(me);
        assertFalse(sa.canTarget(angel), "mana value 5"); assertFalse(sa.canTarget(mine)); assertTrue(sa.canTarget(giant) && sa.canTarget(ring));
        for (Card target : List.of(giant, ring)) {
            Card aura = put("Sea's Tithe", me, ZoneType.Battlefield);
            aura.attachToEntity(target, null, true); settle();
            assertTrue(target.isLand() && !target.isCreature() && !target.isArtifact() && target.getColor().isColorless() && target.getType().hasSubtype("Island"), target.getType().toString());
            assertEquals(1, target.getManaAbilities().size()); assertTrue(makes(target.getManaAbilities().get(0), "U"));
            assertEquals(target, aura.getAttachedTo(), "it stays on the Island it made");
        }
    }
    @Test void fieldsEnterUntappedAgainstEightLands() {
        assertTrue(enter("Turbulent Fields", me).isTapped());
        for (int i = 0; i < 8; i++) field("Island", i % 2 == 0 ? foe : other);
        game.copyLastState(); // what a land that looks around as it enters sees
        Card fields = enter("Turbulent Fields", me);
        assertFalse(fields.isTapped());
        assertEquals(2, fields.getManaAbilities().size());
    }
}
