// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.card.Card;
import forge.game.event.*;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.util.*;

/**
 * Another player's spell or ability acting on your permanents: destroying, exiling, bouncing, tapping or taking one. Forge's
 * events do not say what caused a move, so whatever happens while a spell or ability resolves, and in the state-based
 * actions right after it (a creature dealt lethal damage, one shrunk to 0 toughness), is put down to that spell or ability,
 * until the next player gets priority. A player's own cards acting on their own permanents are not news.
 *
 * Every hit is public, as the battlefield is: the table points at the permanent it struck. Its controller is told in one
 * notice per spell or ability, and the shared log keeps one line for each player it hit.
 */
final class Hits {
    /**
     * One permanent struck. seat is its controller's; effect is destroyed, sacrificed, exiled, bounced, library, command
     * (a commander sent back to the command zone), tapped or stolen. source is the card whose spell or ability did it, sourceCard its id when it is a permanent, so the table can draw
     * from it, and sourceSeat the player who cast or activated it. asking is true while a struck commander's owner is asked
     * whether it goes to the command zone instead, and null otherwise: until they answer, the table shows it nowhere.
     */
    public record Hit(int id, int card, String name, int seat, String effect, String source, Integer sourceCard, int sourceSeat, Boolean asking) {
        Hit(int id, int card, String name, int seat, String effect, String source, Integer sourceCard, int sourceSeat) { this(id, card, name, seat, effect, source, sourceCard, sourceSeat, null); }
        Hit as(String effect, Boolean asking) { return new Hit(id, card, name, seat, effect, source, sourceCard, sourceSeat, asking); }
    }
    private record Cause(int stackId, String name, Integer card, int seat) {}
    /** What each permanent was before the cause began: its controller, and the name everyone could see. */
    private record Seen(int seat, String name) {}

    private static final int KEPT = 40;
    private final Game game;
    /** Tells one seat, naming the cards in it; the session sends it to that player's notices. */
    interface Notify { void tell(int seat, String text, List<String> cards); }
    private final Notify notify;
    private final java.util.function.Function<Integer, String> playerName;
    private final Deque<Hit> hits = new ArrayDeque<>();
    private final List<Hit> pending = new ArrayList<>();
    private Map<Integer, Seen> seen = Map.of();
    private Cause cause;
    private int ids;

    Hits(Game game, Notify notify, java.util.function.Function<Integer, String> playerName) {
        this.game = game; this.notify = notify; this.playerName = playerName;
    }

    synchronized List<Hit> list() { return new ArrayList<>(hits); }

    synchronized void observe(GameEvent event) {
        // A commander moved: wherever it went, its owner has answered.
        if (event instanceof GameEventCardChangeZone move && move.card() != null) settled(move.card().getId());
        var stack = game.getStack();
        SpellAbility resolving = stack.isResolving() ? stack.getResolvingAbility() : null;
        if (resolving != null) {
            Cause now = causeOf(resolving);
            if (cause == null || cause.stackId != now.stackId) { finish(); cause = now; }
        }
        if (cause == null) { seen = battlefield(); return; }
        if (event instanceof GameEventCardChangeZone move && move.card() != null && move.from() != null && move.to() != null
            && move.from().zoneType() == ZoneType.Battlefield && move.to().zoneType() != ZoneType.Battlefield) {
            String effect = switch (move.to().zoneType()) {
                case Graveyard -> "destroyed";
                case Exile -> "exiled";
                case Hand -> "bounced";
                case Library -> "library";
                // A commander leaving for the command zone: Forge has already replaced where it was going.
                case Command -> "command";
                default -> null;
            };
            Seen was = seen.get(move.card().getId());
            if (effect != null && was != null && !(effect.equals("command") && wentInstead(move.card().getId()))) hit(move.card().getId(), was, effect);
        }
        // Forge says a permanent was sacrificed after it left: the hit already recorded becomes a sacrifice.
        else if (event instanceof GameEventCardSacrificed sacrificed && sacrificed.card() != null) retag(sacrificed.card().getId(), "destroyed", "sacrificed");
        else if (event instanceof GameEventCardTapped tapped && tapped.tapped() && tapped.card() != null) {
            Seen was = seen.get(tapped.card().getId());
            if (was != null) hit(tapped.card().getId(), was, "tapped");
        }
        stolen();
        if (resolving == null && event instanceof GameEventPlayerPriority) { finish(); seen = battlefield(); }
    }

    private Cause causeOf(SpellAbility ability) {
        Card host = ability.getHostCard();
        Player activator = ability.getActivatingPlayer();
        int seat = activator == null ? -1 : seatOf(activator);
        boolean hidden = host == null || host.isFaceDown();
        String name = hidden ? "A face-down permanent" : host.getName();
        Integer card = host != null && host.isInPlay() ? host.getId() : null;
        var instance = game.getStack().getInstanceMatchingSpellAbilityID(ability);
        return new Cause(instance == null ? -ability.getId() : instance.getId(), name, card, seat);
    }

    /** Control changing hands lands after the spell itself, as the game applies its effects again; any check until priority sees it. */
    private void stolen() {
        for (Player player : game.getRegisteredPlayers()) for (Card card : player.getCardsIn(ZoneType.Battlefield)) {
            Seen was = seen.get(card.getId());
            if (was != null && was.seat != cause.seat && seatOf(card.getController()) == cause.seat) hit(card.getId(), was, "stolen");
        }
    }

    private void hit(int card, Seen was, String effect) {
        if (cause.seat < 0 || was.seat == cause.seat) return;
        // A permanent struck once per effect: a second look at one already taken changes nothing.
        for (Hit known : pending) if (known.card() == card && known.effect().equals(effect)) return;
        Hit hit = new Hit(++ids, card, was.name, was.seat, effect, cause.name, cause.card, cause.seat);
        pending.add(hit);
        hits.addLast(hit);
        while (hits.size() > KEPT) hits.removeFirst();
    }

    /**
     * The owner of a commander is asked whether it goes to the command zone. Bound for a hand or library it has not moved yet,
     * so it is struck here, before the answer; in a graveyard or exile its hit is already known. One no other player's card
     * ever struck has nothing to mark.
     */
    synchronized void asking(int card, ZoneType to) {
        Seen was = seen.get(card);
        if (cause != null && was != null && (to == ZoneType.Hand || to == ZoneType.Library)) hit(card, was, to == ZoneType.Hand ? "bounced" : "library");
        // Its spell may be done and told by now: the last hit on the card is the one.
        Hit last = null;
        for (Hit known : hits) if (known.card() == card) last = known;
        if (last != null) replace(last, last.as(last.effect(), true));
    }
    /** The question about a commander is answered, or it moved. */
    synchronized void settled(int card) {
        for (Hit known : new ArrayList<>(hits)) if (known.card() == card && known.asking() != null) replace(known, known.as(known.effect(), null));
    }
    /** A commander that was to be bounced or put into the library and went to the command zone: the table keeps what struck it, the notice says where it went. */
    private boolean wentInstead(int card) {
        for (int i = 0; i < pending.size(); i++) {
            Hit known = pending.get(i);
            if (known.card() != card || !known.effect().equals("bounced") && !known.effect().equals("library")) continue;
            pending.set(i, known.as("command", null));
            return true;
        }
        return false;
    }
    private void replace(Hit known, Hit changed) {
        pending.replaceAll(h -> h.id() == known.id() ? new Hit(h.id(), h.card(), h.name(), h.seat(), h.effect().equals(known.effect()) ? changed.effect() : h.effect(), h.source(), h.sourceCard(), h.sourceSeat(), changed.asking()) : h);
        var all = new ArrayList<>(hits);
        all.replaceAll(h -> h.id() == known.id() ? changed : h);
        hits.clear(); hits.addAll(all);
    }

    private void retag(int card, String from, String to) {
        for (Hit known : new ArrayList<>(pending)) if (known.card() == card && known.effect().equals(from)) replace(known, known.as(to, known.asking()));
    }

    /** The cause is over: one notice to each player it hit, one log line each, for everything it did. */
    private void finish() {
        if (cause != null && !pending.isEmpty()) {
            var bySeat = new TreeMap<Integer, List<Hit>>();
            for (Hit hit : pending) bySeat.computeIfAbsent(hit.seat(), seat -> new ArrayList<>()).add(hit);
            String whose = playerName.apply(cause.seat) + "'s " + cause.name;
            for (var entry : bySeat.entrySet()) {
                var cards = new ArrayList<String>(List.of(cause.name));
                for (Hit hit : entry.getValue()) if (cards.size() < 30 && !cards.contains(hit.name())) cards.add(hit.name());
                notify.tell(entry.getKey(), whose + " " + sentence(entry.getValue(), "your") + ".", cards);
                String owner = playerName.apply(entry.getKey()) + "'s";
                game.getGameLog().add(GameLogEntryType.ZONE_CHANGE, whose + " " + sentence(entry.getValue(), owner) + ".");
            }
        }
        for (Hit hit : new ArrayList<>(pending)) settled(hit.card());
        pending.clear();
        cause = null;
    }

    /** "destroyed your Llanowar Elves and Sol Ring, and tapped your Forest". */
    static String sentence(List<Hit> struck, String whose) {
        var byEffect = new LinkedHashMap<String, List<String>>();
        for (Hit hit : struck) byEffect.computeIfAbsent(hit.effect(), effect -> new ArrayList<>()).add(hit.name());
        var parts = new ArrayList<String>();
        for (var entry : byEffect.entrySet()) {
            String cards = whose + " " + names(entry.getValue());
            parts.add(switch (entry.getKey()) {
                case "sacrificed" -> "made " + (whose.equals("your") ? "you" : whose.substring(0, whose.length() - 2)) + " sacrifice " + names(entry.getValue());
                case "bounced" -> "returned " + cards + " to " + (whose.equals("your") ? "your" : "their") + " hand";
                case "library" -> "put " + cards + " into " + (whose.equals("your") ? "your" : "their") + " library";
                case "stolen" -> "took control of " + cards;
                case "command" -> "sent " + cards + " to " + (whose.equals("your") ? "your" : "their") + " command zone";
                default -> entry.getKey() + " " + cards;
            });
        }
        if (parts.size() == 1) return parts.get(0);
        return String.join(", ", parts.subList(0, parts.size() - 1)) + ", and " + parts.get(parts.size() - 1);
    }

    /** Up to three names, then how many more: a board wipe is one line, not twenty. */
    static String names(List<String> names) {
        var counted = new LinkedHashMap<String, Integer>();
        for (String name : names) counted.merge(name, 1, Integer::sum);
        var shown = new ArrayList<String>();
        int listed = 0;
        for (var entry : counted.entrySet()) {
            if (shown.size() == 3) break;
            shown.add(entry.getValue() > 1 ? entry.getValue() + " " + entry.getKey() : entry.getKey());
            listed += entry.getValue();
        }
        int more = names.size() - listed;
        if (more > 0) return String.join(", ", shown) + " and " + more + " more";
        if (shown.size() == 1) return shown.get(0);
        return String.join(", ", shown.subList(0, shown.size() - 1)) + " and " + shown.get(shown.size() - 1);
    }

    private Map<Integer, Seen> battlefield() {
        var out = new HashMap<Integer, Seen>();
        for (Player player : game.getRegisteredPlayers()) for (Card card : player.getCardsIn(ZoneType.Battlefield)) {
            if (card.isImmutable()) continue;
            out.put(card.getId(), new Seen(seatOf(card.getController()), card.isFaceDown() ? "face-down permanent" : card.getName()));
        }
        return out;
    }

    private List<Player> players;
    private int seatOf(Player player) {
        if (players == null) players = new ArrayList<>(game.getRegisteredPlayers());
        return players.indexOf(player);
    }
}
