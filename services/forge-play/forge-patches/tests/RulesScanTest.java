import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Table;
import deckbench.bridge.HeadlessPlatform;
import forge.card.CardType;
import forge.card.CardStateName;
import forge.card.mana.ManaCost;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.GameAction;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardStateProperty;
import forge.game.combat.CombatUtil;
import forge.game.combat.CombatView;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityCantPreventDamage;
import forge.game.staticability.StaticAbilityContinuous;
import forge.game.staticability.StaticAbilityLayer;
import forge.game.staticability.StaticAbilityMode;
import forge.game.staticability.StaticAbilityTurnPhaseReversed;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Run with the patched jars first on the classpath, following README.md. */
public final class RulesScanTest {
    private final Game game = new Match(new GameRules(GameType.Commander), List.of(), "rules").createGame();
    private final Player owner = new Player("owner", game, 1);
    private final Player other = new Player("other", game, 2);
    private final Card artifact = card(101, "Artifact");
    private final Card creature = card(102, "Creature");

    private RulesScanTest() {
        game.getPlayers().add(owner);
        game.getPlayers().add(other);
        owner.getZone(ZoneType.Battlefield).setCards(List.of(artifact, creature));
    }

    private Card card(int id, String type) {
        Card c = new Card(id, game);
        c.setName("Probe " + id);
        c.setOwner(owner);
        c.setController(owner, 0);
        c.setGameTimestamp(id);
        c.addType(type);
        return c;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void attachmentFilter() {
        artifact.addType("Equipment");
        creature.addAttachedCard(artifact);
        check(creature.isValid("Creature.AttachedBy Valid Equipment", owner, creature, null), "equipment filter");
        check(!creature.isValid("Creature.AttachedBy Valid Aura", owner, creature, null), "wrong attachment type");
        check(creature.isValid("Creature.EquippedBy", owner, artifact, null), "source attachment");
    }

    private void dependencies(String firstType, boolean cycle) throws Exception {
        StaticAbility first = artifact.addStaticAbility("Mode$ Continuous | Affected$ Creature | AddType$ " + firstType);
        StaticAbility second = creature.addStaticAbility("Mode$ Continuous | Affected$ Artifact | AddType$ Creature");
        var choose = GameAction.class.getDeclaredMethod("findStaticAbilityToApply", StaticAbilityLayer.class,
                List.class, CardCollectionView.class, Map.class, Table.class);
        choose.setAccessible(true);
        Table<StaticAbility, StaticAbility, Set<StaticAbilityLayer>> deps = HashBasedTable.create();
        Object selected = choose.invoke(game.getAction(), StaticAbilityLayer.TYPE, List.of(first, second),
                CardCollection.EMPTY, new HashMap<>(), deps);
        check(deps.contains(first, second), "first effect must wait for second");
        check(deps.contains(second, first) == cycle, "reverse dependency");
        check(selected == (cycle ? first : second), "timestamp after resolving dependencies");
        check(!artifact.isCreature() && !creature.isArtifact(), "temporary types leaked");
        creature.getCurrentState().removeStaticAbility(second);
        StaticAbility independent = creature.addStaticAbility("Mode$ Continuous | Affected$ Artifact | AddType$ Land");
        deps.clear();
        selected = choose.invoke(game.getAction(), StaticAbilityLayer.TYPE, List.of(first, independent),
                CardCollection.EMPTY, new HashMap<>(), deps);
        check(selected == first && deps.isEmpty(), "independent first effect");
    }

    private void legends() throws Exception {
        var conflict = GameAction.class.getDeclaredMethod("mayHaveLegendConflict", CardCollection.class);
        conflict.setAccessible(true);
        CardCollection cards = new CardCollection(artifact);
        check(!(boolean) conflict.invoke(null, cards), "only one");
        cards.add(creature);
        check(!(boolean) conflict.invoke(null, cards), "distinct names");
        creature.setName(artifact.getName());
        check((boolean) conflict.invoke(null, cards), "duplicate name");
        creature.setName("");
        artifact.setName("");
        check(!(boolean) conflict.invoke(null, cards), "nameless");
        creature.addChangedName(null, true, 2, 1);
        check((boolean) conflict.invoke(null, cards), "all nonlegendary creature names");
        creature.removeChangedName(2, 1);
        check(!(boolean) conflict.invoke(null, cards), "removed name change");
    }

    private void queries() {
        check(owner.isValid("You", owner, artifact, null), "self");
        check(!other.isValid("You", owner, artifact, null), "other");
        for (String type : List.of("Player", "Any", "You", "Opponent")) {
            check(!owner.isValid(type + "Extra", owner, artifact, null), "prefix " + type);
        }
        check(owner.isValid("Player.You+You", owner, artifact, null), "player properties");
        check(!other.isValid("Player.You", owner, artifact, null), "player property mismatch");
        check(!owner.isValid("Creature.YouCtrl", owner, artifact, null), "card restriction");
        for (ZoneType z : ZoneType.values()) {
            var list = ZoneType.listValueOf(z.name());
            check(list.equals(List.of(z)), "zone " + z);
            list.clear();
            check(ZoneType.listValueOf(z.name()).equals(List.of(z)), "mutable result leaked");
        }
        check(ZoneType.listValueOf("Hand, exile  Hand,").equals(List.of(ZoneType.Hand, ZoneType.Exile, ZoneType.Hand)),
                "mixed separators and order");
        check(ZoneType.listValueOf("All").size() == 7, "all zones");
        try {
            ZoneType.listValueOf("bad zone");
            throw new AssertionError("unknown zone accepted");
        } catch (IllegalArgumentException expected) { }

        var affected = artifact.addStaticAbility("Mode$ Continuous | Affected$ Artifact,Creature | AffectedZone$ Battlefield | AddPower$ 1");
        var result = StaticAbilityContinuous.getAffectedCards(affected, CardCollection.EMPTY);
        check(result.size() == 2 && result.get(0) == artifact && result.get(1) == creature, "zone order");
        var overlay = card(101, "Creature");
        overlay.setLastKnownZone(owner.getZone(ZoneType.Battlefield));
        var replaced = StaticAbilityContinuous.getAffectedCards(affected, new CardCollection(overlay));
        check(replaced.size() == 2 && replaced.get(0) == overlay, "entry overlay identity");
        var defined = artifact.addStaticAbility("Mode$ Continuous | AffectedDefined$ Self | Affected$ Artifact | AddPower$ 1");
        var self = StaticAbilityContinuous.getAffectedCards(defined, CardCollection.EMPTY);
        check(self.size() == 1 && self.get(0) == artifact, "defined self");
    }

    private void commandCandidates() throws Exception {
        var command = owner.getZone(ZoneType.Command);
        var first = card(111, "Creature");
        first.setCommander(true);
        first.setZone(command);
        var second = card(112, "Creature");
        second.setCommander(true);
        second.setZone(command);
        var effect = new forge.game.ability.effects.DetachedCardEffect(owner, "Commander Effect");
        effect.setZone(command);
        command.setCards(List.of(effect, first, second));
        var permission = effect.addStaticAbility("Mode$ Continuous | EffectZone$ Command | MayPlay$ True"
                + " | Affected$ Card.IsCommander+YouOwn | AffectedZone$ Command");
        var root = GameMemento.capture(game);
        var direct = StaticAbilityContinuous.getAffectedCards(permission, CardCollection.EMPTY);
        check(direct.size() == 2 && direct.get(0) == first && direct.get(1) == second, "partners");
        var overlay = card(second.getId(), "Creature");
        overlay.setLastKnownZone(command);
        var replaced = StaticAbilityContinuous.getAffectedCards(permission, new CardCollection(overlay));
        check(replaced.size() == 1 && replaced.get(0) == first, "filter after deduplication");
        overlay.setCommander(true);
        var repeated = effect.addStaticAbility("Mode$ Continuous | MayPlay$ True"
                + " | Affected$ Card.IsCommander+YouOwn | AffectedZone$ Command,Hand,Command");
        var result = StaticAbilityContinuous.getAffectedCards(repeated, new CardCollection(overlay));
        check(result.size() == 2 && result.get(0) == overlay && result.get(1) == first, "command overlay order");
        command.setCards(List.of(effect, second));
        check(root.restore() && root.problems.isEmpty(), "restore command candidates");
        var restored = StaticAbilityContinuous.getAffectedCards(permission, CardCollection.EMPTY);
        check(restored.size() == 2 && restored.get(0) == first && restored.get(1) == second, "restored order");

        var players = StaticAbilityContinuous.class.getDeclaredMethod("getAffectedPlayers", StaticAbility.class);
        players.setAccessible(true);
        check(((List<?>) players.invoke(null, permission)).isEmpty(), "card-only selector");
        var mixed = effect.addStaticAbility("Mode$ Continuous | Affected$ Card.Self,You | AddPower$ 1");
        check(players.invoke(null, mixed).equals(List.of(owner)), "mixed selector");
        var override = new Player("override", game, 3) {
            @Override public boolean isValid(String[] restrictions, Player controller, Card source, CardTraitBase ability) {
                restrictions[0] = "Player";
                return false;
            }
        };
        game.getPlayers().add(1, override);
        check(players.invoke(null, permission).equals(List.of(other)), "override edits shared selector array");
        check(forge.game.ability.effects.DetachedCardEffect.class.getMethod("isValid",
                String[].class, Player.class, Card.class, CardTraitBase.class).getDeclaringClass()
                == forge.game.GameObject.class, "review detached effect predicates");
    }

    private void sourceSnapshots() {
        var first = artifact.addStaticAbility("Mode$ CantBlock | ValidCard$ Artifact");
        var last = artifact.addStaticAbility("Mode$ CantAttack | ValidCard$ Creature");
        check(!StaticAbilityCantPreventDamage.cantPreventDamage(creature, true), "unexpected source");
        var mark = GameMemento.capture(game);
        last.getMode().add(StaticAbilityMode.CantPreventDamage);
        check(StaticAbilityCantPreventDamage.cantPreventDamage(creature, true), "live mode change");
        check(mark.restore() && mark.problems.isEmpty(), "mode restore");
        check(!StaticAbilityCantPreventDamage.cantPreventDamage(creature, true), "stale mode");
        // A caller-supplied Set must observe exactly the original probes. Its
        // first lookup removes a later source and changes the saved ability.
        int[] probes = {0};
        first.setMode(new java.util.HashSet<>(first.getMode()) {
            @Override public boolean contains(Object key) {
                if (key == StaticAbilityMode.CantPreventDamage && ++probes[0] == 1) {
                    artifact.getCurrentState().removeStaticAbility(last);
                    last.getMode().add(StaticAbilityMode.CantPreventDamage);
                }
                return super.contains(key);
            }
        });
        check(StaticAbilityCantPreventDamage.cantPreventDamage(creature, true), "nested mode change");
        check(probes[0] == 1, "duplicate membership probe");
        check(!StaticAbilityCantPreventDamage.cantPreventDamage(creature, true), "removed source");
        artifact.addStaticAbility("Mode$ TurnReversed");
        check(StaticAbilityTurnPhaseReversed.isTurnReversed(owner), "odd reversal count");
        creature.addStaticAbility("Mode$ TurnReversed");
        check(!StaticAbilityTurnPhaseReversed.isTurnReversed(owner), "even reversal count");
    }

    private void hiddenSources() {
        var affected = new java.util.HashSet<Card>();
        var mark = GameMemento.capture(game);
        check(creature.setSuspected(true), "could not suspect");
        var hidden = creature.getHiddenStaticAbilities();
        check(hidden.contains(creature.getSuspectedStatic()), "missing suspected source");
        hidden.clear();
        game.getAction().checkStaticAbilities(false, affected, CardCollection.EMPTY);
        check(creature.hasKeyword("Menace"), "hidden source not applied");
        check(mark.restore() && mark.problems.isEmpty(), "hidden restore");
        affected.clear();
        game.getAction().checkStaticAbilities(false, affected, CardCollection.EMPTY);
        check(creature.getHiddenStaticAbilities().isEmpty() && !creature.hasKeyword("Menace"),
                "hidden source leaked into sibling");
    }

    private void forecastScope() {
        artifact.addStaticAbility("Mode$ CantBlock | ValidCard$ Creature");
        try {
            CombatUtil.forecast(game, trigger -> true, () -> {
                check(CombatUtil.staticSources(game).size() == 1, "only static sources");
                check(StaticAbilityCantAttackBlock.cantBlock(creature), "forecast sees restriction");
                check(!StaticAbilityCantAttackBlock.cantBlock(artifact), "restriction still checks its target");
                var sources = CombatUtil.staticSources(game);
                CombatUtil.forecast(game, trigger -> false, () -> null);
                check(CombatUtil.staticSources(game) == sources, "outer forecast restored");
                throw new IllegalStateException("abort forecast");
            });
        } catch (IllegalStateException expected) {
            check("abort forecast".equals(expected.getMessage()), "unexpected forecast failure");
        }
        creature.addStaticAbility("Mode$ CantBlock | ValidCard$ Artifact");
        check(StaticAbilityCantAttackBlock.cantBlock(artifact), "fresh sources after abort");

        var tracker = game.getTracker();
        var snapshot = new CombatView(tracker);
        tracker.putObj(forge.trackable.TrackableTypes.CombatViewType, snapshot.getId(), snapshot);
        check(!tracker.hasObj(forge.trackable.TrackableTypes.CombatViewType, snapshot.getId()), "retained temporary combat");
    }

    private void staticSources() {
        var state = artifact.getCurrentState();
        var a = artifact.addStaticAbility("Mode$ CantBlock | ValidCard$ Artifact");
        var b = artifact.addStaticAbility("Mode$ CantBlock | ValidCard$ Creature");
        check(StaticAbilityCantAttackBlock.cantBlock(creature), "second source");
        var seen = new ArrayList<StaticAbility>();
        var found = state.firstApplicableStatic(StaticAbilityMode.CantBlock, ability -> {
            seen.add(ability);
            if (ability == a) {
                state.removeStaticAbility(b);
                check(!artifact.getStaticAbilities().contains(b), "nested refresh");
            }
            return ability == b;
        });
        check(seen.equals(List.of(a, b)) && found == b, "ordered snapshot");
        check(!StaticAbilityCantAttackBlock.cantBlock(creature), "removed source visible");
        var raise = artifact.addStaticAbility("Mode$ RaiseCost | Amount$ 2");
        var mark = GameMemento.capture(game);
        var costs = new ArrayList<StaticAbility>();
        state.collectStaticMode(StaticAbilityMode.RaiseCost, costs);
        check(costs.equals(List.of(raise)), "cost source");
        state.removeStaticAbility(raise);
        costs.clear();
        state.collectStaticMode(StaticAbilityMode.RaiseCost, costs);
        check(costs.isEmpty(), "stale cost");
        check(mark.restore() && mark.problems.isEmpty(), "restore");
        state.collectStaticMode(StaticAbilityMode.RaiseCost, costs);
        check(costs.size() == 1 && costs.get(0) == raise, "restored cost identity");
    }

    private void staticListRollback() {
        var state = artifact.getCurrentState();
        Runnable empty = () -> {
            for (int i = 0; i < 4; i++) check(artifact.getStaticAbilities().isEmpty(), "empty static list");
        };
        empty.run();
        var root = GameMemento.capture(game);
        var cant = artifact.addStaticAbility("Mode$ CantAttack | ValidCard$ Creature");
        for (int i = 0; i < 4; i++) check(state.hasStaticMode(StaticAbilityMode.CantAttack), "new restriction");
        var retained = artifact.getStaticAbilities();
        var child = GameMemento.capture(game);
        state.removeStaticAbility(cant);
        empty.run();
        check(retained.contains(cant), "older list must stay intact");
        check(child.restore() && child.problems.isEmpty(), "restore populated static cache");
        check(artifact.getStaticAbilities().get(0) == cant, "empty sibling hid a restored restriction");
        artifact.addAlternateState(CardStateName.Flipped, false);
        check(artifact.setState(CardStateName.Flipped, false), "change face");
        empty.run();
        check(child.restore() && child.problems.isEmpty(), "restore face");
        check(state.hasStaticMode(StaticAbilityMode.CantAttack), "restored face lost restriction");
        check(root.restore() && root.problems.isEmpty(), "restore empty parent");
        empty.run();
        artifact.addAlternateState(CardStateName.LeftSplit, false);
        artifact.getState(CardStateName.LeftSplit).addStaticAbility(cant);
        check(artifact.getStaticAbilities().contains(cant), "split half missed");
        check(root.restore() && root.problems.isEmpty(), "restore split");
        empty.run();
        var grant = artifact.addChangedCardTraits(List.of(), List.of(), List.of(), List.of(cant),
                ignored -> false, 15L, 23L, false);
        check(artifact.getStaticAbilities().contains(cant), "trait grant missed");
        var table = artifact.getChangedCardTraits();
        check(root.restore() && root.problems.isEmpty(), "restore exposed input");
        empty.run();
        table.put(15L, 23L, grant);
        check(artifact.getStaticAbilities().contains(cant), "retained table mutated in sibling");
        table.clear();
        empty.run();
    }

    private void propertyOrder() {
        check(creature.isValid("Creature.YouCtrl+Other", owner, artifact, null), "common properties");
        check(creature.isValid("Creature.Self", owner, creature, null), "self");
        check(!creature.isValid("Creature.noName", owner, artifact, null), "name");
        check(!creature.isValid("Creature.Enchanted", owner, artifact, null), "attachment");
        check(!creature.isValid("Creature.DiscardedThisTurn", owner, artifact, null), "history");
        check(!creature.isValid("Creature.IsUnearthed", owner, artifact, null), "not unearthed");
        creature.setUnearthed(true);
        check(creature.isValid("Creature.IsUnearthed", owner, artifact, null), "unearthed");
        creature.setPhasedOut(owner);
        check(!creature.isValid("Creature.YouCtrl", owner, artifact, null)
                && creature.isValid("Creature.phasedOutYouCtrl", owner, artifact, null), "phase prefix");
        creature.setPhasedOut(null);
        var ability = artifact.addStaticAbility("Mode$ Continuous | Affected$ Creature.untapped | AddPower$ 1");
        var initial = StaticAbilityContinuous.getAffectedCards(ability, CardCollection.EMPTY);
        var mark = GameMemento.capture(game);
        creature.setTapped(true);
        check(StaticAbilityContinuous.getAffectedCards(ability, CardCollection.EMPTY).isEmpty(), "changed state");
        check(mark.restore() && mark.problems.isEmpty(), "restore selector input");
        check(initial.size() == 1 && initial.get(0) == creature
                && StaticAbilityContinuous.getAffectedCards(ability, CardCollection.EMPTY).get(0) == creature,
                "restored state");

        var custom = new Card(creature.getId(), game) {
            @Override public boolean isValid(String[] scripts, Player controller, Card source, CardTraitBase trait) {
                return false;
            }
        };
        custom.setOwner(owner);
        custom.setController(owner, 0);
        custom.addType("Creature");
        custom.setLastKnownZone(owner.getZone(ZoneType.Battlefield));
        check(custom.isValid("Creature.untapped", owner, artifact, ability), "single script");
        // GameEntity equality includes the concrete class. This subclass
        // shares an ID with the live creature but is a distinct candidate.
        var matches = StaticAbilityContinuous.getAffectedCards(ability, new CardCollection(custom));
        check(matches.size() == 1 && matches.get(0) == creature, "entry snapshot must use the array overload");
        var tapped = card(creature.getId(), "Creature");
        tapped.setLastKnownZone(owner.getZone(ZoneType.Battlefield));
        tapped.setTapped(true);
        check(StaticAbilityContinuous.getAffectedCards(ability, new CardCollection(tapped)).isEmpty(),
                "an equal live card must stay hidden even when the entry snapshot fails the selector");
    }

    private void parsedRestrictions() {
        // Reuse each script after changing the object and after restoring it.
        var start = GameMemento.capture(game);
        for (int pass = 0; pass < 3; pass++) {
            if (pass == 1) {
                artifact.setBoon(true);
                artifact.setEmblem(true);
                artifact.addChangedCardTypes(new CardType(List.of("Creature"), true), null,
                        false, Set.of(), 2, 1, false, false);
            }
            if (pass == 2) check(start.restore() && start.problems.isEmpty(), "restore selector inputs");
            check(artifact.isCreature() == (pass == 1), "selector input type");
            for (Card c : List.of(artifact, creature)) {
                for (String type : List.of("Spell", "Permanent", "Effect", "Emblem", "Boon", "Card",
                        "card", "Any", "Creature", "Artifact", "CARD", "Goblin", "Legendary", "")) {
                    boolean match = switch (type) {
                        case "Spell" -> c.isSpell();
                        case "Permanent" -> c.isPermanent();
                        case "Effect" -> c.isImmutable();
                        case "Emblem" -> c.isEmblem();
                        case "Boon" -> c.isBoon();
                        case "Card", "card" -> !c.isImmutable();
                        case "Any" -> c.isCreature() || c.isPlaneswalker() || c.isBattle();
                        default -> c.getType().hasStringType(type);
                    };
                    check(c.isValid(type, owner, artifact, null) == match, "type " + type);
                    check(c.isValid("!" + type, owner, artifact, null) == (!match && !type.equals("Any")),
                            "negated type " + type);
                    check(c.isValid(type + ".YouOwn", owner, artifact, null) == match, "owned " + type);
                    check(!c.isValid(type + ".YouOwn", other, artifact, null), "changed player " + type);
                }
            }
        }
    }

    private void wordHistory() {
        var words = new forge.game.card.CardChangedWords();
        var entries = words.entrySet();
        words.put("Forest", "Island");
        check(!words.remove(Long.valueOf(1), 2L) && words.isEmpty() && entries.isEmpty(), "refresh after absent removal");
        words.add(3, 1, "Island", "Swamp");
        words.add(1, 1, "Forest", "Island");
        check("Swamp".equals(words.get("Forest")) && entries.size() == 2, "ordered word changes");
        words.addEmpty(2, 1);
        check(words.equals(Map.of("Island", "Swamp")), "reset between changes");
        check(words.remove(Long.valueOf(2), 1L) && "Swamp".equals(words.get("Forest")), "remove reset");
        words.clear();
        check(entries.isEmpty(), "retained word view");

        artifact.addChangedTextColorWord("red", "blue", 1L, 1);
        artifact.addChangedTextTypeWord("Forest", "Island", 2L, 1);
        var copy = forge.game.card.CardCopyService.getLKICopy(artifact);
        artifact.removeChangedTextTypeWord(2L, 1);
        copy.removeChangedTextColorWord(1L, 1);
        check(artifact.getChangedTextTypeWords().isEmpty() && copy.getChangedTextColorWords().isEmpty()
                && "Blue".equals(artifact.getChangedTextColorWords().get("Red"))
                && "Island".equals(copy.getChangedTextTypeWords().get("Forest")), "independent LKI words");
        copy.copyChangedTextFrom(creature);
        check(copy.getChangedTextTypeWords().isEmpty(), "clear populated history from fresh source");
    }

    private void typeQueries() {
        var type = new CardType(List.of("Creature", "Goblin", "Assembly-Worker"), false);
        for (String name : List.of("Goblin", "goblin", "Elf", "Assembly-Worker", "assembly-worker",
                "Artifact", "Zombie", "", "GobLin")) {
            boolean expected = type.hasCreatureType(name) || type.getSubtypes().contains(name);
            check(type.hasSubtype(name) == expected, "subtype " + name);
        }
        creature.addChangedCardTypes(null, null, true, Set.of(), 1, 1, false, false);
        check(creature.getType().hasSubtype("Elf"), "all creature types");
        creature.removeChangedCardTypes(1, 1, false);
        check(!creature.getType().hasSubtype("Elf"), "removed all types");

        check(artifact.hasProperty("Artifact", owner, artifact, null), "warm property");
        check(!creature.hasProperty("Artifact", owner, artifact, null), "other recipient");
        var mark = GameMemento.capture(game);
        creature.addChangedCardTypes(new CardType(List.of("Artifact"), true), null, false,
                Set.of(), 2, 1, false, false);
        check(creature.hasProperty("Artifact", owner, artifact, null), "added type");
        check(mark.restore() && mark.problems.isEmpty(), "restore type");
        check(!creature.hasProperty("Artifact", owner, artifact, null), "restored type");
        artifact.setChosenType("Creature");
        check(creature.hasProperty("ChosenType", owner, artifact, null), "chosen type");
        artifact.setChosenType("Artifact");
        check(!creature.hasProperty("ChosenType", owner, artifact, null), "changed choice");

        var custom = new Card(103, game) {
            int colorChecks;
            @Override public boolean hasChangedCardColors() {
                colorChecks++;
                return super.hasChangedCardColors();
            }
        };
        custom.addType("Artifact");
        custom.colorChecks = 0;
        check(CardStateProperty.hasProperty(custom.getCurrentState(), owner, artifact, "Artifact", null)
                && custom.colorChecks > 0, "custom color lookup");
    }

    private void keywordGrants() {
        artifact.setManaCost(ManaCost.get(2));
        creature.setManaCost(ManaCost.get(4));
        creature.setColor("red", "blue");
        artifact.addStaticAbility("Mode$ Continuous | Affected$ Card | AddKeyword$ Vigilance");
        creature.addStaticAbility("Mode$ Continuous | Affected$ Card | AddKeyword$ Ward:ConvertedManaCost & Reach");
        artifact.addStaticAbility("Mode$ Continuous | Affected$ Card | AddKeyword$ Hexproof:CardColors");
        creature.addStaticAbility("Mode$ Continuous | Affected$ Card | AddKeyword$ Protection from cardColors");
        artifact.addStaticAbility("Mode$ Continuous | Affected$ Card | AddKeyword$ Unearth:CardManaCost");
        for (int pass = 0; pass < 2; pass++) {
            game.getAction().checkStaticAbilities(false, new java.util.HashSet<>(), CardCollection.EMPTY);
            var first = artifact.getKeywords(Keyword.VIGILANCE);
            var second = creature.getKeywords(Keyword.VIGILANCE);
            check(first.size() == 1 && second.size() == 1 && first.iterator().next() != second.iterator().next(),
                    "each recipient owns one keyword");
            check(artifact.hasKeyword("Ward:2") && !artifact.hasKeyword("Ward:4")
                    && creature.hasKeyword("Ward:4") && !creature.hasKeyword("Ward:2"), "mana value expansion");
            check(artifact.hasKeyword("Reach") && creature.hasKeyword("Reach"), "mixed grant");
            check(artifact.hasKeyword("Unearth:2") && creature.hasKeyword("Unearth:4"), "mana cost expansion");
            check(artifact.getKeywords(Keyword.HEXPROOF).isEmpty() && creature.hasKeyword("Hexproof:Red")
                    && creature.hasKeyword("Hexproof:Blue"), "multicolor and colorless recipients");
            check(!artifact.hasKeyword("Protection from red") && creature.hasKeyword("Protection from red")
                    && creature.hasKeyword("Protection from blue"), "lowercase color expansion");
        }
    }

    private void sourceOrder() throws Exception {
        var prior = card(creature.getId(), "Creature");
        var graveyard = card(103, "Land");
        var command = card(104, "Enchantment");
        other.getZone(ZoneType.Graveyard).setCards(List.of(graveyard));
        other.getZone(ZoneType.Command).setCards(List.of(command));
        var expected = new CardCollection(prior);
        expected.addAll(game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES));
        check(expected.get(0) == prior && expected.size() == 4, "source precedence");
        try {
            var method = Game.class.getMethod("addStaticAbilitySources", CardCollection.class);
            var merged = new CardCollection(prior);
            method.invoke(game, merged);
            check(merged.size() == expected.size(), "duplicate static sources");
            for (int i = 0; i < expected.size(); i++) check(merged.get(i) == expected.get(i), "source order " + i);
        } catch (NoSuchMethodException beforeMergePatch) {
            // The control still uses the two-collection expression above.
        }
        creature.addStaticAbility("Mode$ CantBlock | ValidCard$ Creature");
        check(StaticAbilityCantAttackBlock.cantBlock(creature), "live source");
        check(!StaticAbilityCantAttackBlock.cantBlock(prior), "last-known source takes precedence");
    }

    private void externalActions() throws Exception {
        var grant = creature.addStaticAbility("Mode$ Continuous | Affected$ Card.Self | MayPlay$ True");
        var allowed = new forge.game.player.PlayerCollection(owner);
        Card top = card(211, "Creature"), buried = card(212, "Land"), command = card(213, "Creature");
        Card exile = card(214, "Artifact"), hand = card(215, "Land");
        for (Card c : List.of(top, buried, command, exile, hand)) {
            c.setMayPlay(allowed, false, null, false, true, grant);
        }
        owner.getZone(ZoneType.Library).setCards(List.of(top, buried));
        owner.getZone(ZoneType.Command).setCards(List.of(command));
        exile.setOwner(other);
        exile.setController(other, 3);
        other.getZone(ZoneType.Exile).setCards(List.of(exile));
        hand.setOwner(other);
        hand.setController(other, 3);
        hand.setZone(other.getZone(ZoneType.Hand));
        // No controller for hand sorting on the synthetic player.
        ((CardCollection) other.getCardsIn(ZoneType.Hand)).add(hand);
        var first = owner.getCardsActivatableInExternalZones(true);
        check(first.size() == 4 && first.get(0) == top && first.get(1) == command
                && first.get(2) == exile && first.get(3) == hand, "external order and top only");
        var state = GameMemento.capture(game);
        top.removeMayPlay(grant);
        exile.removeMayPlay(grant);
        var branch = owner.getCardsActivatableInExternalZones(false);
        check(branch.size() == 1 && branch.get(0) == hand, "hidden second card and revoked permissions");
        check(state.restore() && state.problems.isEmpty(), "external zone restore");
        var sibling = owner.getCardsActivatableInExternalZones(false);
        check(sibling.size() == 3 && sibling.get(0) == top && sibling.get(1) == exile && sibling.get(2) == hand,
                "sibling permissions without command");
        check(first.size() == 4 && branch.size() == 1, "independent external results");

        var custom = new forge.game.zone.PlayerZone(ZoneType.Exile, other) {
            @Override public Iterable<Card> getCardsPlayerCanActivate(Player who) {
                return List.of(buried, top);
            }
        };
        var merged = new CardCollection(top);
        try {
            var add = forge.game.zone.PlayerZone.class.getMethod("addCardsPlayerCanActivate", Player.class, CardCollection.class);
            add.invoke(custom, owner, merged);
        } catch (NoSuchMethodException control) {
            merged.addAll(custom.getCardsPlayerCanActivate(owner));
        }
        check(merged.size() == 2 && merged.get(0) == top && merged.get(1) == buried, "custom zone merge");
    }

    private void pairedCounts() {
        var st = creature.addStaticAbility("Mode$ Continuous | Affected$ Card.Self | SetPower$ X | SetToughness$ X");
        st.setSVar("X", "Count$Valid Artifact.YouCtrl");
        Runnable apply = () -> {
            game.getStaticEffects().removeStaticEffect(st, StaticAbilityLayer.SETPT, true);
            st.applyContinuousAbilityBefore(StaticAbilityLayer.SETPT, CardCollection.EMPTY);
        };
        apply.run();
        check(creature.getCurrentPower() == 1 && creature.getCurrentToughness() == 1, "paired count");
        Card prior = card(artifact.getId(), "Artifact");
        prior.setController(other, 2);
        game.addChangeZoneLKIInfo(prior);
        apply.run();
        check(creature.getCurrentPower() == 0 && creature.getCurrentToughness() == 0, "use last controller");
        game.clearChangeZoneLKIInfo();
        var snapshot = GameMemento.capture(game);
        owner.getZone(ZoneType.Battlefield).setCards(List.of(creature));
        apply.run();
        check(creature.getCurrentPower() == 0 && creature.getCurrentToughness() == 0, "recount each branch");
        check(snapshot.restore(), "restore paired count");
        apply.run();
        check(creature.getCurrentPower() == 1 && creature.getCurrentToughness() == 1, "restored count");

        st.setIntrinsic(true);
        creature.addChangedTextTypeWord("Artifact", "Land", 19L, 7);
        apply.run();
        check(creature.getCurrentPower() == 0 && creature.getCurrentToughness() == 0, "changed type word");
        creature.removeChangedTextTypeWord(19L, 7);

        var custom = new Card(888, game) {
            int visits;
            @Override public boolean isValid(String[] scripts, Player controller, Card source, CardTraitBase trait) {
                return ++visits == 1;
            }
        };
        custom.setOwner(owner);
        custom.setController(owner, 1);
        owner.getZone(ZoneType.Battlefield).setCards(List.of(creature, custom));
        apply.run();
        check(custom.visits == 2 && creature.getCurrentPower() == 1 && creature.getCurrentToughness() == 0,
                "custom predicate must run twice");
        owner.getZone(ZoneType.Battlefield).setCards(List.of(artifact, creature));
        st.setSVar("X", "Count$Valid Artifact.YouCtrl/Plus.2");
        apply.run();
        check(creature.getCurrentPower() == 3 && creature.getCurrentToughness() == 3, "operator");
        st.setSVar("X", "Count$Random.1.100");
        var original = forge.util.MyRandom.getRandom();
        var expected = new java.util.Random(17);
        try {
            forge.util.MyRandom.setRandom(new java.util.Random(17));
            apply.run();
            check(creature.getCurrentPower() == expected.nextInt(100) + 1
                    && creature.getCurrentToughness() == expected.nextInt(100) + 1
                    && forge.util.MyRandom.getRandom().nextInt() == expected.nextInt(), "independent rolls");
        } finally {
            forge.util.MyRandom.setRandom(original);
        }
    }

    private void libraryIds() {
        Card source = card(127, "Creature");
        Card collision = card(191, "Creature"); // Same bit as 127, including the sign bit.
        Card sibling = card(202, "Creature");
        owner.getZone(ZoneType.Library).setCards(List.of(source, collision, sibling));
        String rule = "Mode$ Continuous | CharacteristicDefining$ True | EffectZone$ Library"
                + " | Affected$ Card.Self | SetPower$ 7";
        Runnable scan = () -> game.getAction().checkStaticAbilities(false,
                new java.util.HashSet<>(), CardCollection.EMPTY);
        var initial = GameMemento.capture(game);
        source.addStaticAbility(rule);
        scan.run();
        check(source.getCurrentPower() == 7, "library static missing");
        var indexed = GameMemento.capture(game);
        // The original index is fixed by the first scan. A later addition
        // must not be admitted by the filter just because its bit matches.
        collision.addStaticAbility(rule);
        scan.run();
        check(source.getCurrentPower() == 7 && collision.getCurrentPower() != 7, "library ID collision");
        check(initial.restore() && initial.problems.isEmpty(), "restore before library indexing");
        sibling.addStaticAbility(rule);
        scan.run();
        check(sibling.getCurrentPower() == 7 && source.getCurrentPower() != 7, "sibling library index");
        check(indexed.restore() && indexed.problems.isEmpty(), "restore populated library index");
        scan.run();
        check(source.getCurrentPower() == 7 && sibling.getCurrentPower() != 7, "restored library index");
    }

    public static void main(String[] args) throws Exception {
        HeadlessPlatform.initialize(args[0]);
        new RulesScanTest().dependencies("Enchantment", false);
        new RulesScanTest().dependencies("Artifact", true);
        new RulesScanTest().legends();
        new RulesScanTest().queries();
        new RulesScanTest().commandCandidates();
        new RulesScanTest().forecastScope();
        new RulesScanTest().staticSources();
        new RulesScanTest().staticListRollback();
        new RulesScanTest().sourceSnapshots();
        new RulesScanTest().hiddenSources();
        new RulesScanTest().attachmentFilter();
        new RulesScanTest().propertyOrder();
        new RulesScanTest().typeQueries();
        new RulesScanTest().parsedRestrictions();
        new RulesScanTest().wordHistory();
        new RulesScanTest().keywordGrants();
        new RulesScanTest().sourceOrder();
        new RulesScanTest().pairedCounts();
        new RulesScanTest().externalActions();
        new RulesScanTest().libraryIds();
        System.out.println("Rules scan checks passed");
    }
}
