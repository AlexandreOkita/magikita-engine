import deckbench.bridge.HeadlessPlatform;
import com.google.common.collect.TreeBasedTable;
import forge.card.CardStateName;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCopyService;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordCollection;
import forge.game.keyword.KeywordInterface;
import forge.game.keyword.KeywordsChange;
import forge.game.player.Player;
import forge.game.spellability.LandAbility;
import forge.game.trigger.TriggerHandler;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.trackable.TrackableProperty;
import forge.util.Lang;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Exercises public behavior on both the original and deferred representations. */
public final class DeferredStateTest {
    private final Game game = new Match(new GameRules(GameType.Commander), List.of(), "branches").createGame();
    private final Player owner = new Player("owner", game, 1);
    private final Card card = new Card(101, game);
    private final LandAbility ability;

    private DeferredStateTest() {
        game.getPlayers().add(owner);
        card.setName("Test land");
        card.setOwner(owner);
        card.setController(owner, 0);
        card.addType("Land");
        card.setZone(owner.getZone(ZoneType.Battlefield));
        card.getZone().setCards(List.of(card));
        ability = new LandAbility(card, card.getCurrentState());
        ability.setActivatingPlayer(owner);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void restore(GameMemento snapshot) {
        check(snapshot.restore() && snapshot.problems.isEmpty(), "restore " + snapshot.problems);
    }

    private static void nicknames() {
        var lang = Lang.getEnglishInstance();
        for (String name : List.of("Forest", "Elvish Mystic", "A B:C, D", "A B: C", "A,,B", " A", ":A", ",A", "")) {
            String delimiter = name.contains(",") ? "," : name.contains(":") ? ":" : " ";
            check(lang.getNickName(name).equals(name.split(delimiter)[0]), "nickname " + name);
        }
        for (String name : List.of("  ", "::", ",,")) {
            try {
                lang.getNickName(name);
                throw new AssertionError("all-delimiter name");
            } catch (ArrayIndexOutOfBoundsException expected) { }
        }
    }

    private void keywordBranches() {
        var first = Keyword.getInstance("Flying");
        var second = Keyword.getInstance("Flying");
        var keywords = new KeywordCollection();
        var live = keywords.getValues(Keyword.FLYING);
        check(keywords.insert(first) && !keywords.insert(second) && live.iterator().next() == first,
                "first grant, duplicate and live view");
        new KeywordsChange(List.of(), List.of(first), false).applyKeywords(keywords);
        check(live.isEmpty(), "instance-only removal");
        keywords.insert(first);
        new KeywordsChange(List.of(second), List.of("Flying"), false).applyKeywords(keywords);
        check(live.size() == 1 && live.iterator().next() == second, "remove before adding");
        new KeywordsChange(List.of(), List.<String>of(), true).applyKeywords(keywords);
        check(live.isEmpty() && keywords.isEmpty(), "remove all");
        live.add(first);
        check(keywords.contains(Keyword.FLYING), "live write after clear");

        card.getChangedCardKeywordsByText().put(1L, 1L,
                new KeywordsChange(List.of(first), List.<String>of(), false));
        card.updateKeywordsCache();
        var parent = GameMemento.capture(card);
        var original = card.getCurrentState().getCachedKeywords();
        card.getChangedCardKeywords().put(2L, 1L,
                new KeywordsChange(List.of(Keyword.getInstance("Reach")), List.of("Flying"), false));
        card.updateKeywordsCache();
        var child = card.getCurrentState().getCachedKeywords();
        check(child.contains(Keyword.REACH) && !child.contains(Keyword.FLYING), "layer order");
        restore(parent);
        check(card.getCurrentState().getCachedKeywords() == original && original.contains(Keyword.FLYING)
                && !original.contains(Keyword.REACH), "independent layer caches");
        card.updateKeywordsCache();
        check(card.hasKeyword(Keyword.FLYING) && !card.hasKeyword(Keyword.REACH), "sibling rebuild");

        class Observed extends KeywordCollection {
            String calls = "";
            @Override public boolean removeAll(Iterable<String> keys) { calls += "names"; return false; }
            @Override public boolean removeInstances(Iterable<KeywordInterface> keys) { calls += "instances"; return false; }
            @Override public boolean insertAll(Iterable<KeywordInterface> keys) { calls += "add"; return false; }
        }
        var custom = new Observed();
        new KeywordsChange(List.of(), List.<String>of(), false).applyKeywords(custom);
        check(custom.calls.equals("namesinstancesadd"), "empty inputs observable on custom target");

        Card overridden = new Card(102, game) {
            @Override public Iterable<KeywordsChange> getChangedCardKeywordsList(forge.game.card.CardState state) {
                return List.of(new KeywordsChange(List.of(Keyword.getInstance("Reach")), List.<String>of(), true));
            }
        };
        overridden.getChangedCardKeywords().put(3L, 1L,
                new KeywordsChange(List.of(first), List.<String>of(), false));
        overridden.updateKeywordsCache();
        check(overridden.hasKeyword(Keyword.REACH) && !overridden.hasKeyword(Keyword.FLYING),
                "card override controls layer order");
    }

    private void spellViews() {
        var first = ability.copy(card, true).getView();
        var second = ability.copy(card, true).getView();
        check(first != second && first.getHostCard() == card.getView(), "detached host");
        String original = second.getDescription();
        first.set(TrackableProperty.Description, "updated");
        first.set(TrackableProperty.SA_IsSpell, true);
        first.set(TrackableProperty.PromptIfOnlyPossibleAbility, true);
        check(first.getDescription().equals("updated") && first.isSpell()
                && first.promptIfOnlyPossibleAbility(), "spell view values");
        check(second.getDescription().equals(original), "other view changed");
        first.set(TrackableProperty.Description, null);
        first.set(TrackableProperty.Description, "saved");
        var root = GameMemento.capture(first);
        var props = first.getProps();
        check(props instanceof EnumMap && props.get(TrackableProperty.HostCard) == card.getView(), "export");
        first.set(TrackableProperty.CanPlay, true);
        props.remove(TrackableProperty.Description);
        restore(root);
        check(first.getProps() == props && !first.canPlay() && first.getDescription().equals("saved"),
                "map identity and contents on restore");
        var entries = props.entrySet();
        var next = GameMemento.capture(first);
        entries.removeIf(e -> e.getKey() == TrackableProperty.HostCard);
        check(first.getHostCard() == null, "live entry set");
        restore(next);
        check(first.getHostCard() == card.getView(), "entry set rollback");
        second.set(TrackableProperty.CanPlay, true);
        check(second.canPlay() && second.getHostCard() == card.getView()
                && second.getDescription().equals(original), "uncommon property");
    }

    private void customPayments() throws ReflectiveOperationException {
        // The fast copy path relies on the pinned classes inheriting both methods.
        for (var type : List.of(LandAbility.class, forge.game.spellability.SpellPermanent.class,
                forge.game.spellability.AbilitySub.class, forge.game.ability.AbilityApiBased.class,
                forge.game.ability.SpellApiBased.class)) {
            check(type.getMethod("getPaidHash").getDeclaringClass() == forge.game.spellability.SpellAbility.class
                    && type.getMethod("setPaidHash", TreeBasedTable.class).getDeclaringClass()
                    == forge.game.spellability.SpellAbility.class, "payment methods changed for " + type);
        }
        var reads = new int[1];
        var writes = new int[1];
        var source = new LandAbility(card, card.getCurrentState()) {
            @Override public TreeBasedTable<String, Boolean, CardCollection> getPaidHash() {
                reads[0]++;
                var payments = TreeBasedTable.<String, Boolean, CardCollection>create();
                payments.put("Custom", true, new CardCollection(getHostCard()));
                return payments;
            }
        };
        source.setActivatingPlayer(owner);
        var copied = source.copy(card, true);
        check(reads[0] == 1 && copied.getPaidList("Custom", true).getFirst() == card,
                "copy uses overridden payment getter");
        var target = new LandAbility(card, card.getCurrentState()) {
            @Override public void setPaidHash(TreeBasedTable<String, Boolean, CardCollection> payments) {
                writes[0]++;
                super.setPaidHash(payments);
            }
        };
        target.setActivatingPlayer(owner);
        target.copy(card, true);
        check(writes[0] == 1, "copy uses overridden payment setter");
    }

    private void payments() {
        var copy = ability.copy(card, true);
        var shallow = (LandAbility) ability.clone();
        var root = GameMemento.capture(ability);
        var exposed = ability.getPaidHash();
        var live = ability.getPaidList("Exiled");
        shallow.addCostToHashList(card, "Exiled", true);
        check(shallow.getPaidHash() == exposed && live.iterator().next() == card, "shallow payment clone");
        check(copy.getPaidList("Exiled", true) == null, "independent empty payment copy");
        var populated = ability.copy(card, true);
        check(populated.getPaidHash() != exposed && populated.getPaidList("Exiled", true)
                == ability.getPaidList("Exiled", true), "payment copy keeps collection identity");
        restore(root);
        check(exposed == ability.getPaidHash() && exposed.isEmpty()
                && !ability.getPaidList("Exiled").iterator().hasNext(),
                "payment table rollback after first write");
        // Guava's previously read row retains its backing map across table.clear().
        // Compare against an ordinary table using the same read and clear sequence.
        TreeBasedTable<String, Boolean, CardCollection> control = TreeBasedTable.create();
        var oldRow = control.row("Exiled").values();
        control.put("Exiled", true, new CardCollection(card));
        check(oldRow.iterator().next().get(0) == card, "control payment row");
        control.clear();
        check(live.iterator().hasNext() == oldRow.iterator().hasNext(), "retained row behavior");
        TreeBasedTable<String, Boolean, CardCollection> reverse = TreeBasedTable.create(
                java.util.Comparator.reverseOrder(), java.util.Comparator.reverseOrder());
        ability.setPaidHash(reverse);
        ability.addCostToHashList(card, "A", false);
        ability.addCostToHashList(card, "Z", true);
        check(ability.getPaidHash().rowKeySet().first().equals("Z"), "empty custom table comparator");
        var mark = GameMemento.capture(ability);
        ability.resetPaidHash();
        restore(mark);
        check(ability.getPaidHash().size() == 2, "populated payments restored");
    }

    private void optionalAmounts() {
        card.addIntrinsicKeyword("Flying");
        var kw = card.getKeywords().get(0);
        var key = kw.getKeyword();
        var shallow = (LandAbility) ability.clone();
        var empty = ability.copy(card, true);
        var root = GameMemento.capture(ability);
        check(!ability.hasOptionalKeywordAmount(key) && ability.getOptionalKeywordAmount(kw) == 0,
                "empty keyword amount");
        var live = shallow.getOptionalKeywords();
        ability.setOptionalKeywordAmount(kw, 3);
        check(live.contains(key) && shallow.getOptionalKeywordAmount(key) == 3
                && !empty.hasOptionalKeywordAmount(kw), "first write after clone");
        var populated = GameMemento.capture(ability);
        var lki = ability.copy(card, true);
        var normal = ability.copy(card, false);
        ability.clearOptionalKeywordAmount();
        check(live.isEmpty() && lki.getOptionalKeywordAmount(kw) == 3
                && normal.getOptionalKeywordAmount(key) == 3, "independent keyword amounts");
        restore(populated);
        check(live.contains(key) && shallow.getOptionalKeywordAmount(kw) == 3, "restored amount");
        restore(root);
        check(live.isEmpty() && !ability.hasOptionalKeywordAmount(kw), "restore before first payment");
    }

    private void missingPrinting() {
        check(card.getPaperCard() == null, "expected no printing");
        var lki = CardCopyService.getLKICopy(card);
        check(lki.getPaperCard() == null && !lki.getView().isSplitCard()
                && !lki.getView().isDoubleFacedCard() && !lki.getView().canSpecialize(), "unprinted view");
        card.setName("Island");
        check(card.getPaperCard() != null, "miss must not survive a name change");
        var printed = CardCopyService.getLKICopy(card);
        check(printed.getPaperCard() != null && printed.getName().equals("Island")
                && lki.getName().equals("Test land"), "independent LKI names");
        card.setName("Island+");
        check(card.getPaperCard() != null && card.getPaperCard().isFoil(), "foil request");
        card.setName("Island|LEA");
        check(card.getPaperCard() != null && card.getPaperCard().getName().equals("Island"),
                "embedded edition request");
        card.setName("Test land");
        card.setSetCode("LEA");
        check(card.getPaperCard() == null && CardCopyService.getLKICopy(card).getPaperCard() == null,
                "unprinted name with a real edition");
        card.setName("island");
        check(card.getPaperCard() != null, "case-insensitive lookup after miss");
    }

    private void splitWithoutPrinting() {
        card.addAlternateState(CardStateName.LeftSplit, false);
        card.addAlternateState(CardStateName.RightSplit, false);
        card.getState(CardStateName.LeftSplit).setName("Left");
        card.getState(CardStateName.RightSplit).setName("Right");
        var lki = CardCopyService.getLKICopy(card);
        check(lki.getPaperCard() == null && lki.isSplitCard() && lki.getView().isSplitCard(),
                "split clone with no printing");
        check(lki.getState(CardStateName.LeftSplit).getName().equals("Left")
                && lki.getState(CardStateName.RightSplit).getName().equals("Right"), "split states lost");
    }

    private static void growingCapture() {
        var root = new Object[6000];
        for (int i = 0; i < root.length; i++) {
            // Equal lists are distinct targets. Every list also points back to the root.
            var list = new java.util.ArrayList<>();
            list.add(root);
            root[i] = list;
        }
        var snapshot = GameMemento.capture(root);
        check(snapshot.objectCount() == root.length + 1, "lost identity during capture growth");
        for (Object item : root) ((List<?>) item).clear();
        java.util.Arrays.fill(root, null);
        restore(snapshot);
        for (Object item : root) check(((List<?>) item).get(0) == root, "broken cycle");
    }

    private void parameters() {
        var shallow = (LandAbility) ability.clone();
        var lki = ability.copy(card, true);
        var normal = ability.copy(card, false);
        var root = GameMemento.capture(new Object[]{ability, lki, normal, shallow});
        ability.setTriggeringObject(AbilityKey.Card, null);
        check(ability.hasTriggeringObject(AbilityKey.Card) && shallow.hasTriggeringObject(AbilityKey.Card),
                "present null after shallow copy");
        check(!lki.hasTriggeringObject(AbilityKey.Card) && !normal.hasTriggeringObject(AbilityKey.Card),
                "trigger objects must belong to each copy");
        lki.setReplacingObject(AbilityKey.Card, card);
        check(ability.getReplacingObject(AbilityKey.Card) == card && normal.getReplacingObject(AbilityKey.Card) == null,
                "only LKI shares replacement parameters");
        Map<AbilityKey, Object> live = ability.getTriggeringObjects();
        check(live instanceof EnumMap && live == shallow.getTriggeringObjects(), "live map identity");
        live.put(AbilityKey.Player, owner);
        var filled = GameMemento.capture(ability);
        var copied = ability.copy(card, true);
        ability.resetTriggeringObjects();
        check(!ability.hasTriggeringObject(AbilityKey.Player) && copied.getTriggeringObject(AbilityKey.Player) == owner,
                "copy of populated map");
        restore(root);
        check(!ability.hasTriggeringObject(AbilityKey.Card) && live.isEmpty() && lki.getReplacingObjects().isEmpty(),
                "first write survived restore");
        restore(filled);
        check(live == ability.getTriggeringObjects() && live.containsKey(AbilityKey.Card)
                && live.get(AbilityKey.Player) == owner, "lost identity or contents");
    }

    private void commands() {
        var root = GameMemento.capture(card);
        StringBuilder log = new StringBuilder();
        card.addUntapCommand(() -> log.append('a'));
        card.addUntapCommand(() -> log.append('b'));
        card.addUnattachCommand(() -> log.append('c'));
        card.addFaceupCommand(() -> log.append('d'));
        card.addFacedownCommand(() -> log.append('e'));
        card.addChangeControllerCommand(() -> log.append('f'));
        card.addPhaseOutCommand(() -> log.append('g'));
        var queued = GameMemento.capture(card);
        for (int i = 0; i < 2; i++) {
            log.setLength(0);
            restore(root);
            card.runUntapCommands();
            card.runPhaseOutCommands();
            check(log.length() == 0, "commands leaked into sibling");
            restore(queued);
            card.runUntapCommands();
            card.runUntapCommands();
            card.runUnattachCommands();
            card.runFaceupCommands();
            card.runFacedownCommands();
            card.runChangeControllerCommands();
            card.runPhaseOutCommands();
            check("abcdefg".contentEquals(log), "command order or clearing");
        }
    }

    private void history() {
        var root = GameMemento.capture(card);
        card.addChosenModes(ability, "first", true);
        card.addAbilityActivated(ability);
        card.addAbilityResolved(ability);
        var modes = card.getChosenModes(ability, "ThisTurn");
        var filled = GameMemento.capture(card);
        card.onEndOfCombat(owner);
        check(card.getChosenModes(ability, "YourLastCombat").equals(List.of("first")), "combat rollover");
        card.addChosenModes(ability, "second", false);
        card.resetChosenModeTurn();
        check(card.getChosenModes(ability, "ThisTurn") == null
                && card.getChosenModes(ability, "ThisGame").size() == 2, "turn rollover");
        var copy = CardCopyService.getLKICopy(card);
        check(copy.getAbilityActivatedThisTurn(ability) == 1 && copy.getAbilityActivatedThisGame(ability) == 1
                && copy.getAbilityResolvedThisTurn(ability) == 1, "missing LKI history");
        copy.resetActivationsPerTurn();
        copy.resetAbilityResolvedThisTurn();
        check(card.activatedThisTurn() && card.getAbilityResolvedThisTurn(ability) == 1, "shared LKI table");
        restore(root);
        check(!card.activatedThisTurn() && card.getAbilityActivatedThisGame(ability) == 0
                && card.getChosenModes(ability, "ThisGame") == null, "history survived restore");
        restore(filled);
        check(modes == card.getChosenModes(ability, "ThisTurn") && modes.equals(List.of("first")),
                "mode list identity or content");
        var granted = ability.copy(card, true);
        granted.setGrantorStatic(card.addStaticAbility("Mode$ RaiseCost | Amount$ 1"));
        card.addChosenModes(granted, "third", false);
        check(card.getChosenModes(granted, "ThisGame").equals(List.of("third")), "granted mode");
        restore(filled);
        check(card.getChosenModes(granted, "ThisGame") == null, "granted mode survived restore");
    }

    private void triggers() throws Exception {
        var handler = game.getTriggerHandler();
        var field = TriggerHandler.class.getDeclaredField("activeTriggers");
        field.setAccessible(true);
        handler.resetActiveTriggers();
        var root = GameMemento.capture(game);
        var trigger = TriggerHandler.parseTrigger("Mode$ Always | TriggerZones$ Battlefield", card, true);
        card.addChangedCardTraits(null, List.of(trigger), null, null, null, 1L, 1L, false);
        handler.resetActiveTriggers();
        check(((List<?>) field.get(handler)).contains(trigger), "granted trigger skipped");
        restore(root);
        handler.resetActiveTriggers();
        check(!((List<?>) field.get(handler)).contains(trigger), "stale granted trigger");
        card.addAlternateState(CardStateName.LeftSplit, false);
        card.getState(CardStateName.LeftSplit).addTrigger(trigger);
        handler.resetActiveTriggers();
        check(((List<?>) field.get(handler)).contains(trigger), "split face trigger skipped");
        restore(root);
        card.addIntrinsicKeyword("Ward:2");
        card.updateStateForView();
        handler.resetActiveTriggers();
        check(card.getView().getCurrentState().hasWard() && !card.getTriggers().isEmpty()
                && ((List<?>) field.get(handler)).containsAll(card.getTriggers()), "keyword trigger skipped");
        restore(root);
        card.addTrigger(trigger);
        handler.resetActiveTriggers();
        check(((List<?>) field.get(handler)).contains(trigger), "intrinsic trigger skipped");
    }

    public static void main(String[] args) throws Exception {
        HeadlessPlatform.initialize(args[0]);
        nicknames();
        new DeferredStateTest().keywordBranches();
        new DeferredStateTest().spellViews();
        new DeferredStateTest().payments();
        new DeferredStateTest().customPayments();
        growingCapture();
        new DeferredStateTest().optionalAmounts();
        new DeferredStateTest().missingPrinting();
        new DeferredStateTest().splitWithoutPrinting();
        new DeferredStateTest().parameters();
        new DeferredStateTest().commands();
        new DeferredStateTest().history();
        new DeferredStateTest().triggers();
        System.out.println("Deferred state checks passed");
    }
}
