package rl.play;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for modularized {@code rl.play} classes extracted from {@link TabAgent}. */
class ExtractedModulesTest {

    @Test
    void tabAgentParsesSeatSelections() {
        assertNull(TabAgent.parseSeats(null));
        assertNull(TabAgent.parseSeats(""));
        assertNull(TabAgent.parseSeats("all"));
        assertEquals(Set.of(0, 2), TabAgent.parseSeats("0,2"));
        assertEquals(Set.of(1, 3), TabAgent.parseSeats("3;1"));
    }

    @Test
    void speedStepComputesTopSecondAndGap() {
        final Decision d = new Decision("PRIORITY");
        d.add("pass");
        d.add("land", "1", "Forest", null, null, null);
        d.add("cast", "2", "Llanowar Elves", null, null, null);
        final String[] why = new String[3];
        final double[] pa = new double[]{-1.0, 0.80, 0.35};
        final Speed.Step s = Speed.step(d, why, true, pa, 0.20, 0.25);
        assertEquals(2, s.legal);
        assertEquals(2, s.scored);
        assertEquals(0, s.unscored);
        assertEquals(1, s.j);
        assertEquals(0.60, s.top, 1e-9);
        assertEquals(0.10, s.second, 1e-9);
        assertEquals(0.50, s.gap(), 1e-9);
    }

    @Test
    void searchFixXvalsRetainsAtMostThreeNonZeroValues() {
        final List<Integer> vals = new ArrayList<>(Arrays.asList(10, 8, 5, 3, 1, 0));
        SearchFix.xvals(vals);
        assertTrue(vals.size() <= 3);
        assertFalse(vals.contains(0));
        assertTrue(vals.contains(10));
        assertTrue(vals.contains(1));
    }

    @Test
    void lineWeightDefaultsAreConsistent() {
        assertEquals(1.0, Lines.LINE_W + Lines.LINE_W_END, 1e-12);
        assertTrue(Lines.LINE_W >= 0.0 && Lines.LINE_W <= 1.0);
    }
}
