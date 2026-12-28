package forge.game.snapshot;

import forge.game.undo.GameMemento;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** The fixture is in a package visited by the game recorder. */
public final class SiblingSnapshotTest {
    private static final class State {
        final List<String> cards = new ArrayList<>();
        final LinkedHashMap<String, String> order = new LinkedHashMap<>();
        final int[] counters = {1, 2};
        final Object[] slots = {"a"};
        Object extra;
        String name = "root";
        double value = 0.0;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void changed(State state, GameMemento before, String what) {
        check(!before.matchesCurrent(state), "accepted " + what);
        check(!before.diff(GameMemento.capture(state)).isEmpty(), "comparison mutated " + what);
        check(before.restore() && before.matchesCurrent(state), "failed to restore " + what);
    }

    private static class Parent {
        private int value;
    }

    private static final class Child extends Parent {
        private String value;
        final List<Parent> links = new ArrayList<>();
    }

    private static void concurrentCaptures() throws Exception {
        // Exercise first use of the same two layouts on separate game threads.
        var start = new java.util.concurrent.CyclicBarrier(4);
        var tasks = new ArrayList<java.util.concurrent.FutureTask<Void>>();
        for (int i = 0; i < 4; i++) {
            final int seat = i;
            var task = new java.util.concurrent.FutureTask<Void>(() -> {
                var root = new Child();
                var other = new Parent();
                ((Parent) root).value = seat;
                other.value = seat + 10;
                String name = "player " + seat;
                root.value = name;
                root.links.add(other);
                root.links.add(root);
                start.await(15, java.util.concurrent.TimeUnit.SECONDS);
                for (int j = 0; j < 50; j++) {
                    var before = GameMemento.capture(root);
                    check(before.matchesCurrent(root), "concurrent capture");
                    ((Parent) root).value++;
                    other.value++;
                    root.value = null;
                    root.links.clear();
                    check(!before.matchesCurrent(root) && before.restore(), "concurrent restore");
                    check(((Parent) root).value == seat && other.value == seat + 10 && root.value == name
                            && root.links.size() == 2 && root.links.get(0) == other && root.links.get(1) == root,
                            "inherited fields and mutable children must stay local to each snapshot");
                }
                return null;
            });
            tasks.add(task);
            new Thread(task, "snapshot-test-" + i).start();
        }
        for (var task : tasks) task.get();
    }

    public static void main(String[] args) throws Exception {
        concurrentCaptures();
        State state = new State();
        state.order.put("a", null);
        state.order.put("b", "v");
        GameMemento before = GameMemento.capture(state);
        check(before.matchesCurrent(state), "initial state");
        check(!before.matchesCurrent(new State()), "different root");
        state.cards.add("new");
        changed(state, before, "child of a final empty list");
        state.order.put("a", state.order.remove("a"));
        changed(state, before, "same entries in a different order");
        state.order.put("b", new String("v"));
        changed(state, before, "equal but distinct value");
        state.name = new String("root");
        changed(state, before, "reference identity");
        state.slots[0] = new String("a");
        changed(state, before, "array identity");
        state.counters[0]++;
        changed(state, before, "primitive array");
        state.value = -0.0;
        changed(state, before, "signed zero");
        state.extra = state;
        var cycle = GameMemento.capture(state);
        check(cycle.matchesCurrent(state), "cycle");
        cycle.problems.add("capture issue");
        check(!cycle.matchesCurrent(state), "failed snapshot");
        check(!new GameMemento.Recorder().capture(state).matchesCurrent(state), "recorder history");
        state.extra = new ArrayList<String>() { };
        check(!GameMemento.capture(state).matchesCurrent(state), "unrecognized list");
        System.out.println("Sibling snapshot checks passed");
    }
}
