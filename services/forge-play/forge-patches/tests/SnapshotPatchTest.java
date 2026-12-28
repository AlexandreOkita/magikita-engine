import deckbench.bridge.HeadlessPlatform;
import forge.card.ColorSet;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCopyService;
import forge.game.card.CounterEnumType;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.undo.GameMemento;
import forge.util.collect.FCollection;
import forge.util.collect.FSnapshotTable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;

/** Independent regression checks for the one-shot recorder and last-known information. */
public final class SnapshotPatchTest {
    private enum Key { A, B, C }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void restore(GameMemento m) {
        check(m.restore() && m.problems.isEmpty(), "restore " + m.problems);
    }

    private static void checkEmptyCollections() {
        var game = new Match(new GameRules(GameType.Commander), List.of(), "empty").createGame();
        var player = new Player("p", game, 1);
        var card = new Card(7, game);
        card.setOwner(player);
        var players = new PlayerCollection();
        var cards = new CardCollection();
        var flags = EnumSet.noneOf(Key.class);
        var keywords = EnumSet.noneOf(Keyword.class);
        var items = new FCollection<Key>();
        Object[] root = {players, cards, flags, keywords, items};
        var empty = GameMemento.capture(root);
        restore(empty);
        players.add(player);
        cards.add(card);
        flags.add(Key.B);
        keywords.add(Keyword.FLYING);
        items.add(Key.C);
        var full = GameMemento.capture(root);
        for (int i = 0; i < 2; i++) {
            restore(empty);
            for (Object value : root) check(((java.util.Collection<?>) value).isEmpty(), "branch left contents");
            restore(full);
            check(players.get(0) == player && cards.get(0) == card && items.get(0) == Key.C
                    && flags.contains(Key.B) && keywords.contains(Keyword.FLYING), "missing sibling contents");
        }
    }

    private static void checkMemento() {
        EnumMap<Key, Object> map = new EnumMap<>(Key.class);
        Object value = new String("value");
        map.put(Key.A, null);
        map.put(Key.B, value);
        long[] numbers = {42L};
        Object[] root = {map, numbers, map, null};
        root[3] = root;
        GameMemento first = GameMemento.capture(root);
        check(first.objectCount() == 3, "cycle and alias traversal");
        map.remove(Key.A);
        map.put(Key.C, null);
        map.put(Key.B, new String("value"));
        numbers[0] = 7;
        root[2] = null;
        GameMemento second = GameMemento.capture(root);
        for (int i = 0; i < 3; i++) {
            restore(first);
            check(map.containsKey(Key.A) && !map.containsKey(Key.C) && map.get(Key.B) == value,
                    "null entry or reference identity");
            check(root[2] == map && root[3] == root && numbers[0] == 42, "shared data");
            restore(second);
            check(map.containsKey(Key.C) && !map.containsKey(Key.A) && map.get(Key.B) != value,
                    "independent snapshots");
            check(root[2] == null && numbers[0] == 7, "nested snapshot");
        }
        class InterruptedList extends ArrayList<Object> {
            @Override public Iterator<Object> iterator() { throw new IllegalStateException("probe"); }
        }
        try {
            GameMemento.capture(new Object[] { map, new InterruptedList() });
            throw new AssertionError("iterator failure lost");
        } catch (IllegalStateException expected) {
            check("probe".equals(expected.getMessage()), "unexpected exception");
        }
        class InterruptedCards extends CardCollection {
            @Override public Iterator<Card> iterator() { throw new IllegalStateException("cards"); }
        }
        try {
            GameMemento.capture(new InterruptedCards());
            throw new AssertionError("custom empty collection was skipped");
        } catch (IllegalStateException expected) {
            check("cards".equals(expected.getMessage()), "unexpected collection exception");
        }
        restore(first);
        GameMemento next = GameMemento.capture(root);
        check(first.diff(next).isEmpty(), "recorder after failure");
        class NestedList extends ArrayList<Object> {
            @Override public Iterator<Object> iterator() {
                check(GameMemento.capture(numbers).objectCount() == 1, "nested capture");
                return super.iterator();
            }
        }
        NestedList nested = new NestedList();
        nested.add(numbers);
        GameMemento outer = GameMemento.capture(nested);
        nested.clear();
        numbers[0] = 0;
        restore(outer);
        check(nested.get(0) == numbers && numbers[0] == 42, "reentrant capture");
    }

    private static void checkTables(boolean sorted) {
        FSnapshotTable<Integer, Integer, String> left = sorted
                ? FSnapshotTable.createTree() : FSnapshotTable.createHash();
        FSnapshotTable<Integer, Integer, String> right = sorted
                ? FSnapshotTable.createTree() : FSnapshotTable.createHash();
        Object initial = left.version();
        var view = left.values();
        left.put(1, 2, "card");
        check(view.isEmpty() && right.isEmpty() && initial != left.version(), "table write");
        Object filled = left.version();
        left.clear();
        check(initial != left.version() && filled != left.version(), "clear version");
        right.put(1, 2, "other");
        check(left.isEmpty() && "other".equals(right.get(1, 2)), "table isolation");
    }

    private static Card card(Game game, Player owner, int id) {
        Card card = new Card(id, game);
        card.setName("Probe " + id);
        card.setOwner(owner);
        card.setController(owner, 0);
        card.addType("Creature");
        card.setBasePower(2);
        card.setBaseToughness(3);
        card.setColor(ColorSet.fromNames("R"));
        return card;
    }

    private static void checkCopies() {
        Game game = new Match(new GameRules(GameType.Commander), List.of(), "probe").createGame();
        Player player = new Player("owner", game, 1);
        Card source = card(game, player, 101);
        Card other = card(game, player, 102);
        Card empty = CardCopyService.getLKICopy(source);
        check(empty != source && empty.getCounters() != source.getCounters(), "shared counters");
        check(empty.getAllAttachedCards().isEmpty() && empty.getColor() == source.getColor(), "plain card");
        source.setAttachedCards(List.of(other));
        other.setEntityAttachedTo(source);
        source.getCounters().add(CounterEnumType.SHIELD);
        source.addIntrinsicKeyword("Flying");
        var copies = new HashMap<Integer, Card>();
        Card copy = CardCopyService.getLKICopy(source, copies);
        Card attachment = copy.getAttachedCards().get(0);
        check(copy == copies.get(101) && attachment == copies.get(102), "copy map");
        check(attachment != other && attachment.getEntityAttachedTo() == copy, "attachment cycle");
        check(copy.hasKeyword(Keyword.FLYING) && copy.getView().getCurrentState().hasKeyword(Keyword.FLYING),
                "keyword cache and view");
        source.getCounters().clear();
        source.clearAttachedCards();
        check(copy.getCounters(CounterEnumType.SHIELD) == 1 && copy.getAttachedCards().size() == 1,
                "copy changed with source");
        check(!empty.hasCounters() && !empty.hasKeyword(Keyword.FLYING), "old snapshot changed");
    }

    public static void main(String[] args) {
        checkMemento();
        checkTables(false);
        checkTables(true);
        HeadlessPlatform.initialize(args[0]);
        checkEmptyCollections();
        checkCopies();
        System.out.println("Snapshot patch checks passed");
    }
}
