// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.util.*;

/**
 * Legal amounts for one target when an amount is split one target at a time.
 * The rules mirror Forge's own dialogs (VAssignCombatDamage, VAssignGenericAmount); only the presentation differs.
 */
final class AmountSplit {
    private AmountSplit() {}
    private static List<Integer> range(int low, int high) {
        var values = new ArrayList<Integer>();
        for (int value = low; value <= high; value++) values.add(value);
        return values;
    }
    /**
     * Combat damage for the target at index, never the last one: the last target takes what remains.
     * Forge's current rules pass overrideOrder for ordinary blocks: order is free among blockers, and a trampling defender,
     * always last, only receives damage once every blocker has lethal. Legacy order is kept for what Forge still asks that way:
     * a target needs lethal damage before the next one can receive any, so anything below lethal must use up the rest.
     *
     * @param lethal lethal damage of each target, in order
     * @param assigned amounts already given to the targets before index
     * @param hasDefender the last target is the attacked player or planeswalker
     * @param overrideOrder the attacker may ignore blocker order ("as though it weren't blocked")
     * @param divide the attacker may divide damage freely, including to the defender
     */
    static List<Integer> combat(int[] lethal, int[] assigned, int index, int remaining, boolean hasDefender, boolean overrideOrder, boolean divide) {
        if (overrideOrder && divide) return range(0, remaining);
        int atLeast = Math.min(lethal[index], remaining);
        if (!overrideOrder) return range(atLeast, remaining);
        // Order is free among blockers. Only the last blocker guards the defender.
        if (!hasDefender || index < lethal.length - 2) return range(0, remaining);
        for (int before = 0; before < index; before++) if (assigned[before] < lethal[before]) return List.of(remaining);
        return range(atLeast, remaining);
    }
    /** A whole combat damage split, one amount per target in order, checked target by target with the rules above. */
    static boolean combatValid(int[] lethal, int[] amounts, int damage, boolean hasDefender, boolean overrideOrder, boolean divide) {
        if (amounts.length != lethal.length) return false;
        int remaining = damage;
        int[] assigned = new int[lethal.length];
        for (int i = 0; i < lethal.length - 1; i++) {
            if (!combat(lethal, assigned, i, remaining, hasDefender, overrideOrder, divide).contains(amounts[i])) return false;
            assigned[i] = amounts[i];
            remaining -= amounts[i];
        }
        return amounts[lethal.length - 1] == remaining;
    }
    /** A generic amount: every target has a maximum, optionally at least one, and the whole amount must be used. */
    static List<Integer> generic(int[] maximum, int index, int remaining, boolean atLeastOne) {
        int floor = atLeastOne ? 1 : 0, laterMaximum = 0, later = maximum.length - index - 1;
        for (int next = index + 1; next < maximum.length; next++) laterMaximum += maximum[next];
        int low = Math.max(floor, remaining - laterMaximum), high = Math.min(maximum[index], remaining - later * floor);
        return low > high ? List.of() : range(low, high);
    }
}
