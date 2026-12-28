// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import java.util.List;

/** A seat's list names cards this Forge build cannot play. The names are public catalog data, so the site may show them. */
public class DeckRefused extends IllegalArgumentException {
    public final int seat;
    public final List<String> cards;
    public DeckRefused(int seat, List<String> cards) {
        super("Seat " + seat + " has cards Forge cannot play: " + String.join(", ", cards));
        this.seat = seat; this.cards = List.copyOf(cards);
    }
}
