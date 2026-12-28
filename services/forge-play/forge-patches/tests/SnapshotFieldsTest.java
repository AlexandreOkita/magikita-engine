// The memento only visits game objects under its tracked package prefixes.
package forge.game.snapshot;

import deckbench.bridge.HeadlessPlatform;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.LandAbility;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityCondition;
import forge.game.spellability.SpellAbilityRestriction;
import forge.game.spellability.SpellAbilityVariables;
import forge.game.spellability.SpellPermanent;
import forge.game.undo.GameMemento;
import org.apache.commons.lang3.tuple.Pair;

import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/** Probe each fast comparison against a real standalone snapshot. */
public final class SnapshotFieldsTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void additionalAbilities(Card card, Card other, Player player) throws Exception {
        var spell = new SpellPermanent(card);
        var empty = compareCapture(spell);
        var single = new AbilitySub(ApiType.Draw, card, null, null);
        var listed = new AbilitySub(ApiType.Draw, card, null, null);
        spell.setAdditionalAbility("One", single);
        spell.setAdditionalAbilityList("Many", List.of(listed));
        spell.setHostCard(other);
        spell.setActivatingPlayer(player);
        spell.setIntrinsic(false);
        spell.setIntrinsic(true);
        for (var child : List.of(single, listed)) {
            check(child.getHostCard() == other && child.getActivatingPlayer() == player
                    && child.isIntrinsic(), "additional ability propagation");
        }
        var populated = compareCapture(spell);
        var copy = spell.copy(card, true);
        var one = (AbilitySub) copy.getAdditionalAbilities().get("One");
        var many = copy.getAdditionalAbilityList("Many").get(0);
        check(one != single && many != listed && one.getParent() == copy && many.getParent() == copy
                && one.getHostCard() == card && many.getHostCard() == card, "additional ability copy");
        check(empty.restore() && spell.getAdditionalAbilities().isEmpty()
                && spell.getAdditionalAbilityLists().isEmpty(), "empty sibling");
        check(populated.restore() && spell.getAdditionalAbilities().get("One") == single
                && spell.getAdditionalAbilityList("Many").get(0) == listed, "populated sibling");

        // Overridden getters may provide a custom map with observable traversal.
        class ObservedMap<T> extends java.util.HashMap<String, T> {
            int visits;
            @Override public boolean isEmpty() { throw new AssertionError("custom map shortcut"); }
            @Override public java.util.Set<Map.Entry<String, T>> entrySet() {
                visits++;
                return super.entrySet();
            }
        }
        var singles = new ObservedMap<SpellAbility>();
        var lists = new ObservedMap<List<AbilitySub>>();
        var custom = new SpellPermanent(card) {
            @Override public Map<String, SpellAbility> getAdditionalAbilities() { return singles; }
            @Override public Map<String, List<AbilitySub>> getAdditionalAbilityLists() { return lists; }
        };
        custom.copy(card, true);
        check(singles.visits == 1 && lists.visits == 1, "custom map traversal");
    }

    private static Object field(Object o, String name) throws Exception {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static int probe(Object target, BiPredicate<Object[], long[]> matches) throws Exception {
        GameMemento m = compareCapture(target);
        int i = 0;
        Object[] targets = (Object[]) field(m, "targets");
        while (targets[i] != target) i++;
        Object snapshot = ((Object[]) field(m, "snaps"))[i];
        Object guard = field(field(snapshot, "ci"), "check");
        check(guard != null, "unexpected fallback " + target.getClass());
        if (matches == null) {
            var method = guard.getClass().getDeclaredMethod("matches", Object.class, Object[].class, long[].class);
            method.setAccessible(true);
            matches = (r, p) -> {
                try { return (boolean) method.invoke(guard, target, r, p); }
                catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            };
        }
        Object[] refs = ((Object[]) field(snapshot, "refs")).clone();
        long[] prims = ((long[]) field(snapshot, "prims")).clone();
        check(matches.test(refs, prims), "initial " + target.getClass());
        for (int k = 0; k < refs.length; k++) {
            Object saved = refs[k];
            refs[k] = saved instanceof String s ? new String(s) : new Object();
            check(!matches.test(refs, prims), "reference " + k);
            refs[k] = saved;
        }
        for (int k = 0; k < prims.length; k++) {
            prims[k] ^= 1;
            check(!matches.test(refs, prims), "primitive " + k);
            prims[k] ^= 1;
        }
        check(matches.test(refs, prims), "restored");
        return refs.length + prims.length;
    }

    private static GameMemento compareCapture(Object target) {
        var actual = GameMemento.capture(target);
        var reference = new GameMemento.Recorder().captureStandalone(target);
        check(actual.problems.isEmpty() && reference.problems.isEmpty(), "capture failed");
        check(actual.diff(reference).isEmpty() && reference.diff(actual).isEmpty(),
                "direct capture differs from original reader " + actual.diff(reference));
        return actual;
    }

    private static void variableSnapshots(SpellAbilityVariables variables) throws Exception {
        var original = compareCapture(variables);
        var types = variables.getGameTypes();
        types.add(GameType.Commander);
        int bits = 0;
        for (var f : SpellAbilityVariables.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            if (f.getType() == String.class) f.set(variables, f.getName());
        }
        var modified = compareCapture(variables);
        for (var f : SpellAbilityVariables.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType() != boolean.class) continue;
            f.setAccessible(true);
            boolean before = f.getBoolean(variables);
            f.setBoolean(variables, !before);
            var branch = compareCapture(variables);
            check(modified.restore() && f.getBoolean(variables) == before, "default " + f);
            check(branch.restore() && f.getBoolean(variables) != before, "branch " + f);
            check(modified.restore() && f.getBoolean(variables) == before, "repeat " + f);
            bits++;
        }
        check(bits == 25, "review ability flag layout");
        check(original.restore() && variables.getGameTypes() == types && types.isEmpty(), "original set");
        check(original.diff(compareCapture(variables)).isEmpty(), "original references and flags");
        check(modified.restore() && types.contains(GameType.Commander), "modified set");
    }

    public static void main(String[] args) throws Exception {
        HeadlessPlatform.initialize(args[0]);
        variableSnapshots(new SpellAbilityCondition());
        variableSnapshots(new SpellAbilityRestriction());
        var game = new Match(new GameRules(GameType.Commander), List.of(), "probe").createGame();
        Player player = new Player("owner", game, 1);
        game.getPlayers().add(player);
        Card c = new Card(11, game);
        c.setOwner(player);
        c.setController(player, 0);
        c.setName("Probe");
        c.setSetCode("M10");
        c.addType("Creature");
        c.setBasePower(2);
        c.setBaseToughness(3);
        var state = c.getCurrentState();
        var ability = new LandAbility(c, state);
        c.addSpellAbility(ability);
        var view = c.getView();
        var face = view.getCurrentState();
        var spellView = ability.getView();
        int viewSlots = 0;
        if (java.util.Arrays.stream(forge.trackable.TrackableObject.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("matchesViewUndo"))) {
            viewSlots = probe(view, null) + probe(face, null) + probe(spellView, null);
            check(viewSlots == 14, "review card, face and spell view layouts");
        }
        Object[] views = {view, face, spellView};
        var parent = compareCapture(views);
        int version = face.getVersion();
        int foil = face.getFoilIndex();
        var tracker = spellView.getTracker();
        face.setFoilIndexOverride(foil + 1);
        // Versions only advance while this particular object has a consumer.
        face.registerConsumer(123);
        face.set(forge.trackable.TrackableProperty.Name, "Changed face");
        view.registerConsumer(123);
        spellView.setTracker(null);
        var modified = compareCapture(views);
        check(parent.restore() && parent.problems.isEmpty() && !view.hasConsumer(123)
                && !face.hasConsumer(123) && face.getVersion() == version && face.getFoilIndex() == foil
                && spellView.getTracker() == tracker, "restore original views");
        check(modified.restore() && modified.problems.isEmpty() && view.hasConsumer(123)
                && face.hasConsumer(123) && face.getVersion() > version && face.getFoilIndex() == foil + 1
                && spellView.getTracker() == null, "restore changed views");
        check(parent.restore() && parent.problems.isEmpty(), "restore sibling views");
        int count = probe(c, c::matchesCardUndo) + probe(state, state::matchesCardStateUndo)
                + probe(ability, ability::matchesSpellAbilityUndo);
        boolean deferred = java.util.Arrays.stream(Card.class.getDeclaredFields())
                .anyMatch(f -> f.getName().equals("grantedTraits") || f.getName().equals("storedTraits"));
        check(count == (deferred ? 284 : 283), "review changed layouts");
        GameMemento root = compareCapture(new Object[]{game, c, ability});
        String swap = "CARDNAME's power and toughness are switched";
        c.addNewPT(5, null, 1, 1);
        c.addNewPT(null, 7, 2, 1);
        c.addPTBoost(2, -1, 3, 1);
        c.addHiddenExtrinsicKeywords(4, 1, List.of(swap, swap));
        check(c.getAmountOfKeyword(swap) == 2 && c.getNetPower() == 7 && c.getNetToughness() == 6, "layers");
        c.addHiddenExtrinsicKeywords(5, 1, List.of(swap));
        check(c.getNetPower() == 6 && c.getNetToughness() == 7, "switch");
        c.setTapped(true);
        state.setBasePower(10);
        ability.setActivatingPlayer(player);
        Card copy = CardCopyService.getLKICopy(c);
        // Forge locks in current P/T after overrides and before temporary boosts.
        check(copy.getBasePower() == 5 && copy.getBaseToughness() == 7, "copy layers");
        check(root.restore() && root.problems.isEmpty(), "restore " + root.problems);
        check(!c.isTapped() && c.getNetPower() == 2 && c.getNetToughness() == 3
                && c.getAmountOfKeyword(swap) == 0 && ability.getActivatingPlayer() == null, "branch isolation");
        check(copy.isTapped() && copy.getBasePower() == 5 && copy.getBaseToughness() == 7, "copy changed on restore");
        additionalAbilities(c, copy, player);
        // An extra subclass field must still be restored when every inherited field matches.
        var sub = new AbilitySub(ApiType.Draw, c, null, null);
        var nested = compareCapture(sub);
        sub.setParent(ability);
        check(nested.restore() && nested.problems.isEmpty() && sub.getParent() == null, "extra ability field");
        var spell = new SpellPermanent(c);
        spell.setSubAbility(sub);
        var front = compareCapture(spell);
        spell.setCastFaceDown(true);
        sub.setParent(ability);
        var faceDown = compareCapture(new Object[]{spell, sub});
        if (java.util.Arrays.stream(AbilitySub.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("matchesSubUndo"))) {
            // Probe the actual registered checks, including each inherited slot.
            int extra = probe(spell, null) + probe(sub, null);
            check(extra == 144, "review spell and sub-ability layouts");
            count += extra;
        }
        check(front.restore() && front.problems.isEmpty()
                && !spell.isCastFaceDown() && sub.getParent() == spell, "restore original spell");
        check(faceDown.restore() && faceDown.problems.isEmpty()
                && spell.isCastFaceDown() && sub.getParent() == ability, "restore nested spell");
        check(front.restore() && !spell.isCastFaceDown() && sub.getParent() == spell, "restore sibling spell");
        c.addIntrinsicKeyword("Flying");
        c.addHiddenExtrinsicKeywords(6, 1, List.of("Flying"));
        check(c.getAmountOfKeyword("Flying") == 2, "visible and hidden keywords");
        check(root.restore() && c.getAmountOfKeyword("Flying") == 0, "keyword rollback");
        var grant = c.addStaticAbility("Mode$ Continuous | Affected$ Creature | AddKeyword$ Flying");
        var flying = forge.game.keyword.Keyword.getInstance("Flying");
        var replacements = c.getStoredReplacements();
        var before = compareCapture(c);
        var first = c.getKeywordForStaticAbilityByText(flying, grant, 1L);
        String bonus = "Mode$ Continuous | Affected$ Card.Self | AddPower$ 1";
        var effect = c.getStaticAbilityForStaticAbility(bonus, grant);
        var child = compareCapture(c);
        var later = c.getKeywordForStaticAbilityByText(flying, grant, 2L);
        var granted = c.getSpellAbilityForStaticAbilityByText(ability, grant);
        var lki = CardCopyService.getLKICopy(c);
        check(lki.getStaticAbilityForStaticAbility(bonus, grant) != effect, "LKI shared a granted ability");
        check(child.restore() && child.problems.isEmpty(), "restore populated trait cache");
        check(c.getStaticAbilityForStaticAbility(bonus, grant) == effect, "lost cached static ability");
        check(c.getSpellAbilityForStaticAbilityByText(ability, grant) != granted, "late spell grant leaked");
        check(c.getKeywordForStaticAbilityByText(flying, grant, 1L) == first, "lost cached grant");
        check(c.getKeywordForStaticAbilityByText(flying, grant, 2L) != later, "late grant leaked");
        check(before.restore() && before.problems.isEmpty(), "restore before first grant");
        check(c.getStaticAbilityForStaticAbility(bonus, grant) != effect, "static grant leaked to sibling");
        check(c.getKeywordForStaticAbilityByText(flying, grant, 1L) != first, "grant leaked to sibling");
        check(child.restore() && child.problems.isEmpty()
                && c.getKeywordForStaticAbilityByText(flying, grant, 1L) == first, "restore child again");
        check(c.getStaticAbilityForStaticAbility(bonus, grant) == effect, "lost child static ability");
        check(c.getStoredReplacements() == replacements, "exposed table identity changed");
        Card custom = new Card(12, game) {
            @Override public Iterable<Pair<Integer, Integer>> getPTIterable() {
                return List.of(Pair.of(4, 9));
            }
        };
        check(custom.getCurrentPower() == 4 && custom.getCurrentToughness() == 9, "custom stats");
        class CustomSpell extends SpellPermanent {
            private String note = "before";
            private int number = 17;
            CustomSpell(Card host) { super(host); }
        }
        var customSpell = new CustomSpell(custom);
        var fallback = compareCapture(customSpell);
        customSpell.note = "after";
        customSpell.number = 18;
        customSpell.setCastFaceDown(true);
        check(fallback.restore() && fallback.problems.isEmpty() && !customSpell.isCastFaceDown()
                && customSpell.number == 17 && customSpell.note.equals("before"), "custom spell layout");
        System.out.println("Snapshot checks passed for " + (count + viewSlots) + " fields");
    }
}
