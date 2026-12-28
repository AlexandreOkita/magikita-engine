package rl.play;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RankedTreesTest {
    @TempDir Path dir;

    private Trees model(String name, int count) throws IOException {
        var file = dir.resolve(name);
        var text = new StringBuilder("ftab-trees 2 2 " + count + " " + (count * 3) + "\nx\ty\n");
        var roots = new StringBuilder("roots");
        String[] thresholds = {"-0.0", "0", "-0.1", "0.1", "3.5", "1e-50", "1e50"};
        for (int i = 0; i < count; i++) {
            int n = i * 3;
            roots.append(' ').append(n);
            text.append(i % 2).append(' ').append(thresholds[i % thresholds.length])
                    .append(' ').append(n + 1).append(' ').append(n + 2).append(" 0 ").append(i % 3).append('\n');
            text.append("-1 0 0 0 ").append((i + 1) * 0.00001).append(" 0\n");
            text.append("-1 0 0 0 ").append(-(i + 1) * 0.000012).append(" 0\n");
        }
        Files.writeString(file, text.append(roots).append('\n'));
        return Trees.get(file.toString());
    }

    private static void compare(Trees model, float[][] xs) {
        double[] scores = new double[xs.length];
        model.probBatch(xs, scores);
        for (int i = 0; i < xs.length; i++) {
            double expected = 1.0 / (1.0 + Math.exp(-model.raw(xs[i])));
            assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(scores[i]));
        }
    }

    @Test void exactAtBoundariesAndAcrossMutableRows() throws IOException {
        float[] values = {Float.NEGATIVE_INFINITY, -0.1f, Math.nextUp(-0.1f), -Float.MIN_VALUE, -0f, 0f,
                Float.MIN_VALUE, Math.nextDown(0.1f), 0.1f, 3.5f, Math.nextUp(3.5f), Float.MAX_VALUE,
                Float.POSITIVE_INFINITY, Float.NaN};
        for (int size : new int[]{511, 512}) {
            Trees trees = model("test" + size, size);
            float[][] rows = new float[values.length][2];
            for (float v : values) {
                for (int i = 0; i < rows.length; i++) {
                    rows[i][0] = v;
                    rows[i][1] = values[i];
                }
                compare(trees, rows);
                compare(trees, rows);
            }
            var calls = new AtomicInteger();
            trees.pre = x -> { calls.incrementAndGet(); x[0] = -x[0]; };
            compare(trees, rows);
            compare(trees, rows);
            assertEquals(rows.length * 2, calls.get());
        }
    }

    @Test void workersAndModelsHaveIndependentCaches() throws IOException {
        Trees a = model("a", 512), b = model("b", 513);
        Runnable check = () -> {
            Random random = new Random(Thread.currentThread().getId());
            for (int i = 0; i < 1000; i++) {
                float[][] xs = {{Float.intBitsToFloat(random.nextInt()), Float.intBitsToFloat(random.nextInt())}};
                compare(a, xs);
                compare(b, xs);
            }
        };
        var other = CompletableFuture.runAsync(check);
        check.run();
        other.join();
    }
}
