import deckbench.bridge.HeadlessPlatform;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.spellability.SpellAbilityCondition;
import forge.game.spellability.SpellAbilityRestriction;
import forge.game.spellability.SpellAbilityVariables;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.trackable.TrackableProperty;
import forge.util.collect.FSnapshotTable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/** Exercise changes that ordinary rollouts rarely make. */
public final class BranchRollbackTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void restore(GameMemento m) {
        check(m.restore() && m.problems.isEmpty(), "restore " + m.problems);
    }

    private static void variables(SpellAbilityVariables v) throws Exception {
        GameMemento root = GameMemento.capture(v);
        int count = 0;
        for (Field f : SpellAbilityVariables.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) continue;
            f.setAccessible(true);
            Object old = f.get(v);
            Class<?> type = f.getType();
            if (type == boolean.class) f.setBoolean(v, !(Boolean) old);
            else if (type == String.class) f.set(v, new String(old == null ? "new" : old.toString()));
            else if (type == Set.class) f.set(v, new HashSet<>());
            else if (type == List.class) f.set(v, new ArrayList<>());
            else if (type == ZoneType.class) f.set(v, ZoneType.Hand);
            else throw new AssertionError("add mutation for " + f);
            GameMemento child = GameMemento.capture(v);
            check(!root.diff(child).isEmpty(), "unchanged probe " + f);
            restore(root);
            check(type == boolean.class ? old.equals(f.get(v)) : old == f.get(v), "field " + f);
            restore(child);
            check(child.diff(GameMemento.capture(v)).isEmpty(), "second branch " + f);
            restore(root);
            count++;
        }
        check(count == 55, "review changed ability layout");
        v.getPhases().add(PhaseType.MAIN1);
        restore(root);
        check(v.getPhases().isEmpty(), "same set reference, changed contents");
    }

    private static void containers() {
        var table = FSnapshotTable.<String, String, String>createHash();
        List<Collection<Integer>> collections = List.of(new ArrayList<>(), new HashSet<>(), new LinkedHashSet<>());
        List<Map<Integer, Integer>> maps = List.of(new HashMap<>(), new TreeMap<>());
        Object[] root = {table, collections.toArray(), maps.toArray()};
        GameMemento empty = GameMemento.capture(root);
        table.put("a", "b", "c");
        collections.forEach(c -> c.add(1));
        maps.forEach(m -> m.put(1, 2));
        GameMemento filled = GameMemento.capture(root);
        for (int i = 0; i < 3; i++) {
            restore(empty);
            check(table.isEmpty() && collections.stream().allMatch(Collection::isEmpty)
                    && maps.stream().allMatch(Map::isEmpty), "empty branch");
            restore(filled);
            check("c".equals(table.get("a", "b")) && collections.stream().allMatch(c -> c.contains(1))
                    && maps.stream().allMatch(m -> m.get(1) == 2), "populated branch");
        }
    }

    private static void emptyTargets() {
        var targets = new forge.game.spellability.TargetChoices();
        var list = new forge.trackable.TrackableCollection<forge.game.card.CardView>();
        var counters = com.google.common.collect.HashMultiset.<String>create();
        var words = new forge.game.card.CardChangedWords();
        Object[] root = {targets, list, counters, words};
        var empty = GameMemento.capture(root);
        var card = new Card(203, null);
        targets.add(card);
        list.add(card.getView());
        counters.add("charge", 3);
        words.add(1, 2, "Forest", "Island");
        var filled = GameMemento.capture(root);
        check(filled.diff(new GameMemento.Recorder().captureStandalone(root)).isEmpty(), "populated capture");
        for (int i = 0; i < 3; i++) {
            restore(empty);
            check(targets.isEmpty() && list.isEmpty() && counters.isEmpty() && words.isEmpty(), "clear targets");
            restore(filled);
            check(targets.get(0) == card && list.get(0) == card.getView() && counters.count("charge") == 3
                    && "Island".equals(words.get("Forest")), "restore targets and words");
        }
        var custom = new forge.game.spellability.TargetChoices() {
            @Override public boolean isEmpty() { throw new AssertionError("custom target shortcut"); }
        };
        var saved = GameMemento.capture(custom);
        custom.add(card);
        restore(saved);
        check(custom.size() == 0, "custom targets");
        var alternate = new forge.game.spellability.TargetChoices() {
            private final List<forge.game.GameObject> other = new ArrayList<>();
            @Override protected List<forge.game.GameObject> delegate() { return other; }
        };
        var prior = GameMemento.capture(alternate);
        alternate.add(card);
        check(!alternate.isEmpty(), "alternate delegate");
        restore(prior);
        check(alternate.isEmpty(), "restored alternate delegate");
    }

    private static void properties() throws Exception {
        var state = new Card(101, null).getView().getCurrentState();
        var key = TrackableProperty.Name;
        String first = new String("same");
        String second = new String("same");
        state.set(key, first);
        GameMemento root = GameMemento.capture(state);
        state.set(key, second);
        GameMemento sibling = GameMemento.capture(state);
        restore(root);
        check(state.getName() == first, "equal values with different identities");
        restore(sibling);
        check(state.getName() == second, "nested view capture");

        var map = GameMemento.newViewProperties();
        List<String> nested = new ArrayList<>();
        map.put(key, nested);
        var before = GameMemento.capture(map);
        nested.add("child");
        var after = GameMemento.capture(map);
        restore(before);
        check(nested.isEmpty(), "cached map must still visit its values");
        restore(after);
        check(nested.equals(List.of("child")), "nested value");

        var keys = TrackableProperty.values();
        for (int count : new int[]{63, 64, 65}) {
            var fields = GameMemento.newViewProperties();
            for (int i = 0; i < count; i++) fields.put(keys[i], first);
            fields.put(keys[0], null);
            fields.put(keys[1], nested);
            fields.put(keys[2], nested);
            var last = new ArrayList<String>();
            var array = new Object[]{last};
            fields.put(keys[count - 1], array);
            var parent = GameMemento.capture(fields);
            last.add("only in child");
            nested.add("alias");
            var child = GameMemento.capture(fields);
            array[0] = null;
            fields.put(keys[3], last);
            var changed = GameMemento.capture(fields);
            last.clear();
            restore(changed);
            check(fields.get(keys[3]) == last && last.size() == 1, "new mutable property");
            restore(parent);
            check(array[0] == last && last.isEmpty() && nested.size() == 1, "parent " + count);
            restore(child);
            check(fields.get(keys[3]) == first && last.equals(List.of("only in child"))
                    && fields.get(keys[1]) == fields.get(keys[2]) && nested.size() == 2,
                    "cached property at " + count);
            restore(parent);
        }
        map.clear();
        map.put(key, first);
        var cached = GameMemento.capture(map);
        var entry = map.entrySet().iterator().next();
        var exposed = GameMemento.capture(map);
        entry.setValue(second);
        restore(exposed);
        check(map.get(key) == first, "retained entry");
        map.keySet().remove(key);
        restore(cached);
        check(map.get(key) == first, "keySet removal");
        map.values().clear();
        restore(cached);
        check(map.get(key) == first, "values clear");

        var props = GameMemento.newViewProperties();
        props.put(key, first);
        var history = new GameMemento.Recorder();
        var start = history.capture(props);
        props.putAll(Map.of(key, second));
        history.capture(props);
        var independent = GameMemento.capture(props);
        restore(start);
        check(props.get(key) == first, "history rewind");
        restore(independent);
        check(props.get(key) == second, "history modified standalone data");
        props.put(key, null);
        var withNull = GameMemento.capture(props);
        props.remove(key);
        restore(withNull);
        check(props.containsKey(key) && props.get(key) == null, "null entry");
        var bytes = new ByteArrayOutputStream();
        try (var out = new ObjectOutputStream(bytes)) { out.writeObject(props); }
        try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            Object read = in.readObject();
            check(read.getClass() == EnumMap.class && props.equals(read), "view serialization");
        }
    }

    public static void main(String[] args) throws Exception {
        HeadlessPlatform.initialize(args[0]);
        variables(new SpellAbilityCondition());
        variables(new SpellAbilityRestriction());
        containers();
        emptyTargets();
        properties();
        System.out.println("Branch rollback checks passed");
    }
}
