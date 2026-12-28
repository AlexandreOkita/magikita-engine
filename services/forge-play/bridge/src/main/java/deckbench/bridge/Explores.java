// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.Game;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.event.*;
import forge.game.player.PlayerView;
import forge.game.replacement.*;
import forge.game.zone.ZoneType;
import java.util.*;

/**
 * What each explore turned up: the creature, the card its controller revealed, and what came of it. Forge has no event for
 * an explore and its reveal does not say whose it is, which matters when several creatures explore at once (Hakbal). It does
 * ask, before every single one, whether something replaces it, naming the creature: that question starts an explore here, and
 * the events after it tell the rest. Every player sees the revealed card, so all of it is public.
 */
final class Explores {
    /** to is the zone the card ended up in: hand (a land), library (kept on top), graveyard or exile (replaced on its way). */
    public record Explore(int id, int seat, int creatureId, String creature, String name, String to, boolean counter) {}
    /** The creature exploring right now, for the question of where its card goes. */
    public record Exploring(int seat, int creatureId, String creature) {}
    /** The site reads at most this many (lib/play/matches.ts). */
    private static final int KEPT = 20;
    private final java.util.function.ToIntFunction<PlayerView> seatOf;
    private final Deque<Explore> explores = new ArrayDeque<>();
    private int ids;

    /** The explore going on. */
    private boolean open, land, counter;
    private int seat, creatureId, cardId;
    private String creature, name, to;

    /** unseen is true while a bot tries lines out on this same game: none of those explores happened. */
    Explores(Game game, java.util.function.ToIntFunction<PlayerView> seatOf, java.util.function.BooleanSupplier unseen) {
        this.seatOf = seatOf;
        try {
            var field = Game.class.getDeclaredField("replacementHandler");
            field.setAccessible(true);
            field.set(game, new ReplacementHandler(game) {
                @Override public ReplacementResult run(ReplacementType event, Map<AbilityKey, Object> params) {
                    var result = super.run(event, params);
                    if (event == ReplacementType.Explore && result == ReplacementResult.NotReplaced && !unseen.getAsBoolean()
                        && params.get(AbilityKey.Affected) instanceof Card explorer)
                        try { begin(explorer); } catch (RuntimeException ignored) { /* Showing an explore is never worth stopping the game. */ }
                    return result;
                }
            });
        } catch (ReflectiveOperationException unreachable) {
            System.err.println("Explores are not shown: Forge's replacement handler cannot be reached (" + unreachable + ")");
        }
    }

    synchronized List<Explore> list() { return new ArrayList<>(explores); }

    private synchronized void begin(Card explorer) {
        finish();
        var top = explorer.getController().getTopXCardsFromLibrary(1);
        if (top.isEmpty()) return;
        Card card = top.getFirst();
        open = true; counter = false; to = "library";
        seat = seatOf.applyAsInt(explorer.getController().getView());
        creatureId = explorer.getId();
        creature = explorer.isFaceDown() ? "Face-down creature" : explorer.getName();
        cardId = card.getId(); name = card.getName(); land = card.isLand();
    }

    /** Whether this is the card being explored right now: it goes to the hand without having been drawn. */
    synchronized boolean turnedUp(int card) { return open && card == cardId; }

    /**
     * Whether a card is being explored right now. The table shows it by itself, to whoever must choose between the library and
     * the graveyard with that question and to everyone once it is settled, so a notice would say it twice.
     */
    synchronized boolean showing() { return open; }
    synchronized Exploring now() { return open && seat >= 0 ? new Exploring(seat, creatureId, creature) : null; }

    synchronized void observe(GameEvent event) {
        if (!open) return;
        if (event instanceof GameEventCardChangeZone move && move.card() != null && move.card().getId() == cardId && move.to() != null) {
            to = switch (move.to().zoneType()) {
                case Hand -> "hand";
                case Library -> "library";
                case Graveyard -> "graveyard";
                case Exile -> "exile";
                default -> null;
            };
            if (land) finish();
        }
        // The counter goes on last, once the card is where it stays.
        else if (event instanceof GameEventCardCounters counters && counters.card() != null && counters.card().getId() == creatureId
            && counters.type() == CounterEnumType.P1P1 && counters.newValue() > counters.oldValue()) { counter = true; finish(); }
        // No counter came: the creature had left, or something stopped it.
        else if (event instanceof GameEventSpellResolved || event instanceof GameEventSpellRemovedFromStack) finish();
    }

    private void finish() {
        if (!open) return;
        open = false;
        if (to == null || seat < 0) return;
        explores.addLast(new Explore(++ids, seat, creatureId, creature, name, to, counter));
        while (explores.size() > KEPT) explores.removeFirst();
    }
}
