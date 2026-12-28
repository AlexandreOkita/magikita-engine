// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BotBenchTest {
    /** Six 2v2 games make every two decks team mates twice, and every deck plays every game. */
    @Test void sixGamesCoverEveryPairing() {
        var mates = new TreeMap<String, Integer>();
        for (int g = 0; g < 6; g++) {
            int[] seats = BotBench.arrangement(g, false);
            assertEquals(Set.of(0, 1, 2, 3), new HashSet<>(List.of(seats[0], seats[1], seats[2], seats[3])), "Every deck plays game " + g);
            for (int team = 0; team < 2; team++) {
                int a = seats[team], b = seats[team + 2];
                mates.merge(Math.min(a, b) + "+" + Math.max(a, b), 1, Integer::sum);
            }
        }
        assertEquals(6, mates.size(), "Each of the six pairs of decks is a team");
        assertTrue(mates.values().stream().allMatch(n -> n == 2), "Each pair is a team twice in six games: " + mates);
    }

    @Test void freeForAllRotatesTheSeats() {
        for (int g = 0; g < 4; g++) assertEquals(g, BotBench.arrangement(g, true)[0]);
    }

    @Test void quantilesAndBoards() {
        long[] v = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        assertEquals(5, BotBench.quantile(v, 0.5));
        assertEquals(10, BotBench.quantile(v, 0.95));
        assertEquals("quiet", BotBench.board(29));
        assertEquals("busy", BotBench.board(30));
        assertEquals("crowded", BotBench.board(60));
        assertEquals("2 answers", BotBench.answers(2));
        assertEquals("3-4 answers", BotBench.answers(4));
        assertEquals("9+ answers", BotBench.answers(12));
    }
}
