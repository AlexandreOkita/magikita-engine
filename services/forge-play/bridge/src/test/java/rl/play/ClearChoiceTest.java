// SPDX-License-Identifier: GPL-3.0-or-later
package rl.play;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClearChoiceTest {
    private static final String[] NONE = new String[4];

    /** A play the step model scores far above passing and the other plays is answered without a search. */
    @Test void aClearPlayIsTaken() {
        assertEquals(2, Tab.clearPick(0.2, new double[]{-1, 0.3, 0.9, 0.1}, NONE, true, 0.3));
    }

    /** Passing far above every play is answered by passing. */
    @Test void aClearPassIsTaken() {
        assertEquals(0, Tab.clearPick(0.8, new double[]{-1, 0.2, 0.4, 0.1}, NONE, true, 0.3));
    }

    /** Two answers close to each other go to the search. */
    @Test void aCloseChoiceIsSearched() {
        assertEquals(-1, Tab.clearPick(0.5, new double[]{-1, 0.6, 0.1, 0.1}, NONE, true, 0.3));
        assertEquals(-1, Tab.clearPick(0.1, new double[]{-1, 0.7, 0.6, 0.1}, NONE, true, 0.3));
    }

    /** A play the filters removed is not the clear choice and does not count as the runner-up. */
    @Test void filteredPlaysAreLeftOut() {
        String[] why = {null, "the same card as another option", null, null};
        assertEquals(2, Tab.clearPick(0.2, new double[]{-1, 0.85, 0.9, 0.1}, why, true, 0.3));
        assertEquals(-1, Tab.clearPick(0.2, new double[]{-1, 0.85, 0.9, 0.1}, why, false, 0.3));
    }
}
