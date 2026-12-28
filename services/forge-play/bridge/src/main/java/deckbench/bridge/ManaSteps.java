// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import java.util.ArrayDeque;

/**
 * One player's recent priority steps, as far as Undo is concerned. Forge's Undo goes back one priority step whatever happened
 * in it (a pass, a cast, a whole phase against a bot), so the table offers it only to take back mana just made: while the
 * steps since the player last did anything else include one in which they made mana.
 *
 * A cast the player starts and cancels leaves an empty step in Forge's history: undoing it changes nothing visible. Undo goes
 * on past such steps until it has taken back mana, so one press still untaps the source.
 */
final class ManaSteps {
    /** Newest first: true for a step that made mana, false for an empty one (a cancelled cast). */
    private ArrayDeque<Boolean> steps = new ArrayDeque<>();
    /** The steps as they were when the player chose a spell or ability, until it is played or cancelled. */
    private ArrayDeque<Boolean> beforeCast;

    synchronized boolean undoable() { return steps.contains(Boolean.TRUE); }

    /** The player passed priority, or the game went back by a rewind: nothing made so far can be undone. */
    synchronized void reset() { steps.clear(); beforeCast = null; }

    /** The player chose these at priority: only mana abilities adds a step; anything else starts over unless it is cancelled. */
    synchronized void chose(boolean manaOnly) {
        if (manaOnly) { steps.push(Boolean.TRUE); return; }
        beforeCast = steps.clone();
        steps.clear();
    }

    /** The spell or ability chosen last was not played after all: the steps are as before, with an empty one on top. */
    synchronized void cancelled() {
        if (beforeCast == null) return;
        steps = beforeCast;
        beforeCast = null;
        steps.push(Boolean.FALSE);
    }

    /** Forge undid one step. Returns how many more steps it must undo to have taken back mana. */
    synchronized int undone() {
        if (steps.isEmpty()) return 0;
        if (steps.pop()) return 0;
        int more = 0;
        while (!steps.isEmpty()) { more++; if (steps.pop()) break; }
        return more;
    }
}
