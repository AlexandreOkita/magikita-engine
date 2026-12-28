// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ManaStepsTest {
    @Test void undoIsOfferedOnlyForManaJustMade() {
        var steps = new ManaSteps();
        assertFalse(steps.undoable());
        steps.chose(true);
        assertTrue(steps.undoable());
        steps.chose(false);
        assertFalse(steps.undoable(), "A spell cast puts nothing back in the hand by Undo");
        steps.chose(true);
        steps.reset();
        assertFalse(steps.undoable(), "Passing priority ends what can be undone");
    }
    @Test void eachUndoTakesBackOneManaStep() {
        var steps = new ManaSteps();
        steps.chose(true); steps.chose(true);
        assertEquals(0, steps.undone());
        assertTrue(steps.undoable());
        assertEquals(0, steps.undone());
        assertFalse(steps.undoable());
    }
    @Test void aCancelledCastLeavesTheManaUndoableInOnePress() {
        var steps = new ManaSteps();
        steps.chose(true);
        steps.chose(false);
        steps.cancelled();
        assertTrue(steps.undoable());
        assertEquals(1, steps.undone(), "The empty step the cancel left, then the mana");
        assertFalse(steps.undoable());
    }
    @Test void manaMadeAfterACancelledCastIsUndoneFirst() {
        var steps = new ManaSteps();
        steps.chose(true);
        steps.chose(false); steps.cancelled();
        steps.chose(true);
        assertEquals(0, steps.undone());
        assertTrue(steps.undoable());
        assertEquals(1, steps.undone());
        assertFalse(steps.undoable());
    }
    @Test void aCancelledCastWithNoManaOffersNoUndo() {
        var steps = new ManaSteps();
        steps.chose(false); steps.cancelled();
        assertFalse(steps.undoable());
    }
}
