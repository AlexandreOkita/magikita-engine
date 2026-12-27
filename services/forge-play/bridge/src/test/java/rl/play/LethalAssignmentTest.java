package rl.play;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LethalAssignmentTest {
    // Independent exhaustive reference for the one-blocker-per-attacker model.
    private static int enumerate(int[][] stop, int blocker, boolean[] used) {
        if (blocker == stop.length) { return 0; }
        int best = enumerate(stop, blocker + 1, used);
        for (int i = 0; i < used.length; i++) {
            if (used[i] || stop[blocker][i] < 0) { continue; }
            used[i] = true;
            best = Math.max(best, stop[blocker][i] + enumerate(stop, blocker + 1, used));
            used[i] = false;
        }
        return best;
    }

    @Test void matchesExhaustiveAssignments() {
        final Random random = new Random(42);
        for (int m = 0; m <= 8; m++) {
            for (int n = 0; n <= 6; n++) {
                for (int trial = 0; trial < 32; trial++) {
                    final int[][] stop = new int[m][n];
                    for (int[] row : stop) {
                        for (int i = 0; i < n; i++) {
                            row[i] = random.nextBoolean() ? -1 : random.nextInt(12);
                        }
                    }
                    assertEquals(enumerate(stop, 0, new boolean[n]), Lethal.best(stop));
                }
            }
        }
    }

    @Test void wideAttackUsesEachBlockerAndAttackerAtMostOnce() {
        final int[][] stop = new int[8][40];
        for (int[] row : stop) {
            for (int i = 0; i < row.length; i++) { row[i] = i + 1; }
        }
        assertEquals(40 + 39 + 38 + 37 + 36 + 35 + 34 + 33, Lethal.best(stop));
        assertEquals(19, Lethal.best(new int[][] {{10, 9}, {10, -1}}));
    }
}
