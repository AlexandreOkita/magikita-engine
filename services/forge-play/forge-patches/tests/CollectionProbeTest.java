import forge.util.collect.FCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Random;

/** Exercise membership and representative identity with collisions and resizes. */
public final class CollectionProbeTest {
    private record Key(int id, int mask) {
        @Override public int hashCode() {
            return mask < 0 ? (id << 12) ^ id : id & mask;
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void test(int mask) {
        var actual = new FCollection<Key>();
        var expected = new LinkedHashMap<Integer, Key>();
        Random random = new Random(409);
        for (int i = 0; i < 15000; i++) {
            var key = new Key(random.nextInt(1300), mask);
            if (i < 900 || random.nextBoolean()) {
                check(actual.add(key) == (expected.putIfAbsent(key.id(), key) == null), "duplicate");
            } else {
                check(actual.remove(key) == (expected.remove(key.id()) != null), "remove");
            }
            if (i % 67 != 0 && i != 14999) continue;
            int n = 0;
            for (Key stored : expected.values()) {
                check(stored == actual.get(n++), "insertion order");
                check(stored == actual.get(new Key(stored.id(), mask)), "representative");
            }
            check(actual.size() == expected.size(), "size");
            check(actual.contains(key) == expected.containsKey(key.id()), "membership");
            check(actual.get(key) == expected.getOrDefault(key.id(), key), "miss must return argument");
            var copy = actual.shareCopy();
            var extra = new Key(55555, mask);
            copy.add(extra);
            check(!actual.contains(extra) && copy.contains(extra), "write leaked from copy");
            check(actual.size() + 1 == copy.size(), "copy size");
        }
    }

    private static volatile Object sink;

    private static void benchmark(int mask) {
        var src = new ArrayList<Key>();
        for (int i = 0; i < 256; i++) src.add(new Key(i, mask));
        Collections.shuffle(src, new Random(7));
        var first = src.subList(0, 84);
        var rest = src.subList(84, 256);
        long[] times = new long[11];
        for (int n = -12; n < times.length; n++) {
            long start = System.nanoTime();
            for (int j = 0; j < 3000; j++) {
                var merged = new FCollection<Key>();
                merged.addAll(first);
                merged.contains(src.get(0)); // build the table before the next batch
                merged.addAll(rest);
                sink = merged;
            }
            if (n >= 0) times[n] = (System.nanoTime() - start) / 3000;
        }
        Arrays.sort(times);
        System.out.println("mask " + mask + " median " + times[times.length / 2] + " ns");
    }

    public static void main(String[] args) {
        for (int mask : new int[]{0, 15, 255, -1}) test(mask);
        System.out.println("60000 operations passed");
        if (args.length != 0 && args[0].equals("--bench")) {
            for (int mask : new int[]{-1, 127, 31}) benchmark(mask);
        }
    }
}
