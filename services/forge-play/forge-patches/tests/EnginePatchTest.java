import deckbench.bridge.HeadlessPlatform;
import forge.card.CardRules;
import forge.card.CardStateName;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardState;
import forge.game.card.CounterEnumType;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordCollectionView;
import forge.game.keyword.SimpleKeyword;
import forge.game.player.Player;
import forge.game.replacement.ReplaceMoved;
import forge.game.replacement.ReplaceTap;
import forge.game.replacement.ReplacementEffect;
import forge.game.replacement.ReplacementLayer;
import forge.game.replacement.ReplacementType;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityLayer;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.Lang;
import forge.util.collect.FCollection;
import forge.util.SimMark;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Run with the patched jars ahead of the bridge dependencies. See README.md. */
public final class EnginePatchTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    // A negative answer may never hide a matching effect, including mode overrides.
    private static void compare(CardState state) {
        var all = state.getReplacementEffects();
        for (ReplacementType event : ReplacementType.values()) {
            var indexed = state.replacementCandidates(event);
            if (indexed == null) {
                for (ReplacementEffect effect : all) {
                    check(!effect.modeCheck(event, Map.of()), "lost " + event);
                    check(!effect.modeCheck(event, Map.of(AbilityKey.CounterMap, Map.of())), "lost counter " + event);
                }
            } else {
                check(all.size() == indexed.size(), "effect count for " + event);
                for (int i = 0; i < all.size(); i++) {
                    check(all.get(i) == indexed.get(i), "effect identity/order for " + event);
                }
                indexed.clear();
            }
        }
        check(all.size() == state.getReplacementEffects().size(), "cache escaped");
    }

    private static void checkLayers() {
        var game = new Match(new GameRules(GameType.Commander), java.util.List.of(), "probe").createGame();
        Card host = new Card(102, game);
        game.getStackZone().setCards(java.util.List.of(host));
        var calls = new java.util.ArrayList<ReplacementLayer>();
        class Probe extends ReplaceTap {
            Probe(ReplacementLayer layer) {
                super(Map.of(), host, true);
                setLayer(layer);
            }

            @Override public boolean modeCheck(ReplacementType event, Map<AbilityKey, Object> params) {
                return event == ReplacementType.Tap;
            }

            @Override public boolean requirementsCheck(forge.game.Game ignored) {
                return true; // No players in this fixture.
            }

            @Override public boolean canReplace(Map<AbilityKey, Object> params) {
                calls.add(getLayer());
                // The first predicate changes the list. The rest of the layers
                // must scan again, even though no replacement actually ran.
                if (getLayer() == ReplacementLayer.Copy) {
                    host.addReplacementEffect(new Probe(ReplacementLayer.Other));
                }
                return false;
            }
        }
        host.addReplacementEffect(new Probe(ReplacementLayer.Copy));
        game.getReplacementHandler().run(ReplacementType.Tap, Map.of(AbilityKey.Affected, host));
        check(calls.equals(java.util.List.of(ReplacementLayer.Copy, ReplacementLayer.Other)), "layer order " + calls);
    }

    private static void checkReplacementMisses() throws ReflectiveOperationException {
        var game = new Match(new GameRules(GameType.Commander), List.of(), "misses").createGame();
        var first = new Card(501, game);
        var second = new Card(502, game);
        game.getStackZone().setCards(List.of(first, second));
        var handler = game.getReplacementHandler();
        var params = AbilityKey.mapFromAffected(second);
        Runnable scan = () -> handler.getReplacementList(ReplacementType.Tap, params, ReplacementLayer.Other);
        Runnable warm = () -> { scan.run(); scan.run(); };
        warm.run();
        var root = GameMemento.capture(game);
        var calls = new java.util.ArrayList<Card>();
        var appended = new Card(503, game);
        class Probe extends ReplaceTap {
            Probe(Card card) {
                super(Map.of(), card, true);
                setLayer(ReplacementLayer.Other);
            }
            @Override public boolean modeCheck(ReplacementType event, Map<AbilityKey, Object> ignored) {
                return event == ReplacementType.Tap;
            }
            @Override public boolean requirementsCheck(forge.game.Game ignored) { return true; }
            @Override public boolean canReplace(Map<AbilityKey, Object> ignored) {
                calls.add(getHostCard());
                if (getHostCard() == first) {
                    // Both the warmed miss and the zone length change during
                    // this callback. The same scan must see the new sources.
                    second.addReplacementEffect(new Probe(second));
                    appended.addReplacementEffect(new Probe(appended));
                    game.getStackZone().setCards(List.of(first, second, appended));
                }
                return false;
            }
        }
        first.addReplacementEffect(new Probe(first));
        scan.run();
        check(calls.equals(List.of(first, second, appended)), "changed sources visited out of order " + calls);
        check(root.restore() && root.problems.isEmpty(), "source restore");
        check(game.getStackZone().size() == 2 && !game.getStackZone().contains(appended),
                "appended source leaked into sibling");
        calls.clear();
        warm.run();
        check(calls.isEmpty(), "effect leaked to sibling");
        // Also run the behavior checks above against the previous build.
        java.lang.reflect.Method misses;
        try {
            misses = Card.class.getMethod("missesReplacement", long.class);
        } catch (NoSuchMethodException olderBuild) {
            return;
        }
        long tap = 1L << ReplacementType.Tap.ordinal();
        check((boolean) misses.invoke(second, tap), "ordinary miss was not cached");
        var counters = second.getCounters();
        counters.add(CounterEnumType.STUN);
        check(!(boolean) misses.invoke(second, 1L << ReplacementType.Untap.ordinal()), "mutable counters");
        counters.setCount(CounterEnumType.STUN, Integer.MAX_VALUE);
        counters.add(CounterEnumType.FINALITY);
        check(second.hasCounters(), "total exceeding Integer.MAX_VALUE");
        counters.remove(CounterEnumType.STUN, Integer.MAX_VALUE);
        check(second.hasCounters(), "second counter disappeared");
        counters.elementSet().remove(CounterEnumType.FINALITY);
        check(!second.hasCounters(), "empty after removing via live view");
        counters.add(CounterEnumType.STUN);
        check(root.restore(), "counter restore");
        check(!second.hasCounters(), "restored empty counters");
        warm.run();
        var state = second.getCurrentState();
        state.setCachedKeywords(state.getCachedKeywords());
        check(!(boolean) misses.invoke(second, tap), "keyword write");
        warm.run();
        state.addType("Saga");
        check(!(boolean) misses.invoke(second, tap), "type change");
        check(root.restore(), "type restore");
        warm.run();
        second.addAlternateState(CardStateName.LeftSplit, false);
        check(!(boolean) misses.invoke(second, tap), "split half");
        check(root.restore(), "split restore");
        second.addAlternateState(CardStateName.Flipped, false);
        second.addReplacementEffect(new Probe(second));
        var withEffect = GameMemento.capture(game);
        check(second.setState(CardStateName.Flipped, false), "switch to empty face");
        warm.run();
        check((boolean) misses.invoke(second, tap), "empty face did not warm");
        check(withEffect.restore() && withEffect.problems.isEmpty(), "restore face with effect");
        scan.run();
        check(calls.equals(List.of(second)), "child miss hid restored effect");
        calls.clear();
        check(root.restore(), "face restore");
        first.getCloneStates();
        first.getChangedCardTraitsByText();
        check(root.restore(), "restore with exposed maps");
        warm.run();
        check(!(boolean) misses.invoke(first, tap), "mutable maps escaped");
        check((boolean) misses.invoke(second, tap), "unrelated card disabled");
        second.addChangedCardTraits(List.of(), List.of(), List.of(new Probe(second)), List.of(),
                x -> false, 1, 2, false);
        check(!(boolean) misses.invoke(second, tap), "trait change");
        scan.run();
        check(calls.equals(List.of(second)), "missing trait effect");
        var table = second.getChangedCardTraits();
        var trait = table.get(1L, 2L);
        check(root.restore(), "trait restore");
        calls.clear();
        warm.run();
        check(!(boolean) misses.invoke(second, tap), "escaped table across sibling restore");
        table.put(1L, 2L, trait);
        scan.run();
        check(calls.equals(List.of(second)), "retained alias changed later branch");
    }

    private static void checkSimultaneousMove() {
        var game = new Match(new GameRules(GameType.Commander), List.of(), "probe").createGame();
        Card unnamed = new Card(200, game);
        unnamed.setName("");
        check(unnamed.getPaperCard() == null, "unnamed card has no printing");
        Card live = new Card(201, game);
        Card before = new Card(201, game);
        game.getStackZone().setCards(List.of(live));
        before.setLastKnownZone(game.getStackZone());
        live.addReplacementEffect(ReplacementType.Tap.createReplacement(Map.of(), live, true));
        var effect = new ReplaceMoved(Map.of(), before, true) {
            @Override public boolean modeCheck(ReplacementType event, Map<AbilityKey, Object> params) {
                return event == ReplacementType.Moved;
            }
            @Override public boolean requirementsCheck(forge.game.Game ignored) { return true; }
            @Override public boolean canReplace(Map<AbilityKey, Object> params) { return true; }
        };
        effect.setLayer(ReplacementLayer.Other);
        before.addReplacementEffect(effect);
        var previous = new CardCollection();
        previous.add(before);
        var params = AbilityKey.mapFromAffected(live);
        params.put(AbilityKey.Destination, ZoneType.Graveyard);
        params.put(AbilityKey.LastStateBattlefield, previous);
        var handler = game.getReplacementHandler();
        // The live object misses on Moved, the previous object with the same
        // ID hits. Exercise the cold cache and subsequent guarded reads.
        for (int i = 0; i < 4; i++) {
            var hits = handler.getReplacementList(ReplacementType.Moved, params, ReplacementLayer.Other);
            check(hits.size() == 1 && hits.get(0) == effect, "live miss hid last-known effect");
        }
        previous.clear();
        check(handler.getReplacementList(ReplacementType.Moved, params, ReplacementLayer.Other).isEmpty(),
                "stale last-known hit");
        previous.add(before);
        var again = handler.getReplacementList(ReplacementType.Moved, params, ReplacementLayer.Other);
        check(again.size() == 1 && again.get(0) == effect, "last-known source reinserted after a miss");
        params.remove(AbilityKey.LastStateBattlefield);
        check(handler.getReplacementList(ReplacementType.Moved, params, ReplacementLayer.Other).isEmpty(),
                "previous battlefield leaked to a later move");
    }

    private static void checkDevotion() {
        var game = new Match(new GameRules(GameType.Commander), List.of(), "probe").createGame();
        Player owner = new Player("owner", game, 1);
        Player opponent = new Player("opponent", game, 2);
        game.getPlayers().add(owner);
        game.getPlayers().add(opponent);
        Card card = new Card(202, game);
        card.setOwner(owner);
        card.setController(owner, 0);
        owner.getZone(ZoneType.Battlefield).setCards(List.of(card));
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.TEXT);
        var effect = card.addStaticAbility("Mode$ Devotion | ValidPlayer$ You | Value$ 2");
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.TEXT);
        check(owner.getDevotionMod() == 2 && opponent.getDevotionMod() == 0, "per-player devotion");
        effect.setSuppressed(true);
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.TEXT);
        check(owner.getDevotionMod() == 0, "suppressed devotion");
        effect.setSuppressed(false);
        card.setController(opponent, 1);
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.TEXT);
        check(owner.getDevotionMod() == 0 && opponent.getDevotionMod() == 2, "controller change");
        card.getCurrentState().removeStaticAbility(effect);
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.RULES);
        check(opponent.getDevotionMod() == 2, "wrong layer");
        Player.afterStaticAbilityLayer(game, StaticAbilityLayer.TEXT);
        check(opponent.getDevotionMod() == 0, "last source removed");
    }

    private static void checkCopiedViews() {
        Card card = new Card(203, null);
        card.setName("Missing printing probe");
        card.addIntrinsicKeyword("Flying");
        card.addIntrinsicKeyword("Haste");
        card.updateStateForView();
        var keywords = card.getCurrentState().getCachedKeywords();
        var view = keywords.getView();
        var expected = new KeywordCollectionView(keywords.getValues().stream().map(k -> k.getView()).toList());
        check(view.equals(expected) && new java.util.ArrayList<>(view.getValues())
                .equals(new java.util.ArrayList<>(expected.getValues())), "keyword view contents and order");
        view.getValues().clear();
        check(keywords.getView().size() == 2, "shared keyword view");
        var landwalk = Keyword.getInstance("Landwalk:Island:Island");
        check(landwalk.getReminderText().contains(Lang.nounWithNumeralExceptOne("1", "Island")), "noun placeholder");
        class Reminder extends SimpleKeyword {
            private final String text;
            Reminder(String text) {
                this.text = text;
                initialize("Flying", Keyword.FLYING, "");
            }
            @Override protected String formatReminderText(String ignored) { return text; }
        }
        check(new Reminder("{W} {other").getReminderText().equals("{W} {other"), "literal braces");
        String both = Lang.nounWithNumeralExceptOne("2", "card") + " and "
                + Lang.nounWithNumeralExceptOne("1", "creature");
        check(new Reminder("{2:card} and {1:creature}").getReminderText().equals(both), "two placeholders");
        check(!card.getView().isDoubleFacedCard() && !card.getView().isSplitCard(), "unknown printing");
    }

    private static void checkFaceChanges() {
        class Token extends Card {
            CardRules rules;
            Token() { super(204, null); }
            @Override public CardRules getRules() { return rules; }
        }
        Token token = new Token();
        token.setName("Face probe");
        for (String mode : List.of("Transform", "Meld", "Modal", "Split")) {
            if (mode.equals("Split")) {
                token.addAlternateState(CardStateName.LeftSplit, false);
                token.addAlternateState(CardStateName.RightSplit, false);
            }
            token.rules = CardRules.fromScript(List.of("Name:Probe front", "ManaCost:1", "Types:Artifact",
                    "AlternateMode:" + mode, "ALTERNATE", "Name:Probe back", "ManaCost:1", "Types:Artifact"));
            token.updateStateForView();
            check(token.getView().isDoubleFacedCard() == !mode.equals("Split"), mode + " double face");
            check(token.getView().isModalCard() == mode.equals("Modal"), mode + " modal");
            check(token.getView().isSplitCard() == mode.equals("Split"), mode + " split");
        }
        token.rules = null;
        token.updateStateForView();
        check(token.getView().isSplitCard(), "copied split states without a printing");
    }

    private static void checkViewsAndStatics() {
        class TestCard extends Card {
            int calls;
            TestCard() { super(103, null); }

            @Override public String getAbilityText(CardState state) {
                return "text " + ++calls;
            }
        }
        TestCard card = new TestCard();
        card.updateAbilityTextForView();
        check("text 1".equals(card.getView().getCurrentState().getAbilityText()), "live view");
        try {
            SimMark.depth(1);
            card.updateAbilityTextForView();
            check(card.calls == 1, "speculative text formatting");
        } finally {
            SimMark.depth(0);
        }
        card.updateAbilityTextForView();
        check("text 2".equals(card.getView().getCurrentState().getAbilityText()), "view after search");

        CardState state = card.getCurrentState();
        var effect = card.addStaticAbility("Mode$ Continuous | CharacteristicDefining$ True | SetPower$ 3");
        FCollection<StaticAbility> abilities = new FCollection<>();
        card.getStaticAbilities().clear();
        state.collectContinuousAbilities(abilities);
        check(abilities.size() == 1 && abilities.get(0) == effect, "static cache escaped");
        abilities.clear();
        effect.setSuppressed(true);
        state.collectContinuousAbilities(abilities);
        check(abilities.isEmpty(), "suppressed effect");
        effect.setSuppressed(false);
        state.removeStaticAbility(effect);
        state.collectContinuousAbilities(abilities);
        check(abilities.isEmpty(), "removed effect");
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        HeadlessPlatform.initialize(args[0]);
        checkLayers();
        checkReplacementMisses();
        checkSimultaneousMove();
        checkDevotion();
        checkCopiedViews();
        checkFaceChanges();
        checkViewsAndStatics();
        Card card = new Card(101, null);
        CardState state = card.getCurrentState();
        compare(state);
        check(state.replacementCandidates(ReplacementType.Tap) == null, "empty card");
        card.addReplacementEffect(ReplacementType.Tap.createReplacement(Map.of(), card, true));
        compare(state);
        check(state.replacementCandidates(ReplacementType.Moved) == null, "tap-only card");
        GameMemento snapshot = GameMemento.capture(card);
        card.addReplacementEffect(ReplacementType.AddCounter.createReplacement(Map.of(), card, true));
        compare(state);
        check(state.replacementCandidates(ReplacementType.Moved) != null, "counter on entry");
        check(snapshot.restore() && snapshot.problems.isEmpty(), "restore failed");
        check(state.replacementCandidates(ReplacementType.Moved) == null, "index survived rollback");
        compare(state);
        for (CounterEnumType counter : new CounterEnumType[] {
                CounterEnumType.STUN, CounterEnumType.FINALITY, CounterEnumType.SHIELD }) {
            ReplacementType event = counter == CounterEnumType.STUN ? ReplacementType.Untap
                    : counter == CounterEnumType.FINALITY ? ReplacementType.Moved : ReplacementType.DamageDone;
            check(state.replacementCandidates(event) == null, "expected initial miss for " + counter);
            card.getCounters().add(counter);
            // Query before any full-list read can refresh the cache.
            check(state.replacementCandidates(event) != null, "miss after adding " + counter);
            check(state.getReplacementEffects().size() > 1, "missing " + counter);
            compare(state);
            check(snapshot.restore() && snapshot.problems.isEmpty(), "counter restore failed");
            check(state.replacementCandidates(event) == null, "counter leaked into sibling " + counter);
            card.getCounters().add(counter);
            check(state.replacementCandidates(event) != null, "stale sibling miss for " + counter);
            card.getCounters().clear();
            check(state.getReplacementEffects().size() == 1, "stale " + counter);
            compare(state);
        }
        state.addType("Saga");
        check(state.getReplacementEffects().size() > 1, "type change");
        compare(state);
        state.setType(new forge.card.CardType(false));
        check(state.getReplacementEffects().size() == 1, "stale type");
        compare(state);
        card.addReplacementEffect(new ReplaceTap(Map.of(), card, true) {
            @Override public boolean modeCheck(ReplacementType event, Map<AbilityKey, Object> params) {
                return event == ReplacementType.Draw;
            }
        });
        compare(state);
        check(!SimMark.active(), "initial depth");
        try {
            SimMark.depth(2);
            check(SimMark.active(), "nested search");
            check(!CompletableFuture.supplyAsync(SimMark::active).join(), "cross-thread leak");
            SimMark.depth(1);
            check(SimMark.active(), "outer search");
        } finally {
            SimMark.depth(0);
        }
        check(!SimMark.active(), "depth leaked");
        System.out.println("Engine patch checks passed");
    }
}
