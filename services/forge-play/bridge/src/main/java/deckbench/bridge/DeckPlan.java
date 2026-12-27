package deckbench.bridge;

import java.util.List;
import java.util.Set;

/**
 * A deck's plan, written by Claude from the list and sent by the site with each seat (lib/deck-plan/schema.ts on the site,
 * docs/bot-deck-plan.md). The bots read it to bias what they already compute: card roles and priorities, combos, what an
 * opening hand needs, the posture and plays to hold back. A seat without a plan plays as before.
 *
 * Roles, postures and the avoid conditions stay strings, so a value the bridge does not know yet is ignored, not fatal.
 */
public record DeckPlan(int version, String listHash, String source, String posture, String summary, Focus focus, List<Card> cards,
                       List<Combo> combos, List<Step> curve, OpeningHand openingHand, List<Avoid> avoid) {
    /**
     * Every deck takes one opponent out first, so the game becomes two against one. opponent: lowest_life, weakest_board or
     * biggest_threat.
     */
    public record Focus(String opponent, String note) {}
    /** roles: engine, win_condition, ramp, removal, board_wipe, protection, tutor. priority: 5 is the plan itself, 1 a filler. */
    public record Card(String name, List<String> roles, int priority) {}
    public record Combo(List<String> cards, String result) {}
    /** A turn the deck aims for: a play of manaValue, one of cards in order of preference, or any card of that value when empty. */
    public record Step(int turn, int manaValue, List<String> cards, String note) {}
    public record Range(int min, int max) {}
    public record Need(String role, int atLeast) {}
    public record OpeningHand(Range lands, List<Need> needs, List<String> keepers) {}
    /** when: ally_ahead, team_ahead or early. role or card names what is held back. */
    public record Avoid(String role, String card, String when, String note) {}

    public static final Set<String> POSTURES = Set.of("aggro", "midrange", "control", "combo");

    /** The plan's entry for a card by its name, or null when the plan gives it no role. */
    public Card card(String name) {
        if (cards == null || name == null) return null;
        for (var card : cards) if (card.name().equals(name)) return card;
        // A card of two faces is one name in the list ("Brazen Borrower // Petty Theft") and its front face's in the game.
        String front = front(name);
        for (var card : cards) if (front(card.name()).equals(front)) return card;
        return null;
    }

    static String front(String name) {
        int split = name.indexOf(" // ");
        return split < 0 ? name : name.substring(0, split);
    }

    /** True when the card is one of these names, a card of two faces by either full or front name. */
    static boolean named(String name, List<String> names) {
        if (names == null || name == null) return false;
        for (var n : names) if (n.equals(name) || front(n).equals(front(name))) return true;
        return false;
    }

    /** How much the plan needs a card, 0 when it is not in the plan. */
    public int priority(String name) {
        var card = card(name);
        return card == null ? 0 : card.priority();
    }

    public boolean hasRole(String name, String role) {
        var card = card(name);
        return card != null && card.roles() != null && card.roles().contains(role);
    }

    /** One line for the logs: posture and how much the plan covers. */
    public String describe() {
        return posture + ", " + (cards == null ? 0 : cards.size()) + " cards, " + (combos == null ? 0 : combos.size()) + " combos, "
            + (avoid == null ? 0 : avoid.size()) + " holds";
    }
}
