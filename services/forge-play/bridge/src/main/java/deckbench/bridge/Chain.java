// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.card.*;
import forge.game.event.*;
import forge.game.player.Player;
import forge.game.spellability.*;
import forge.game.zone.ZoneType;
import java.util.*;

/**
 * What went on the stack lately and what each spell or ability did, for the table to look back at, and how long the engine
 * should stand still after each step so a chain nobody has to answer can be followed. Like Hits, whatever happens while an
 * item resolves, and in the state-based actions after it, is put down to that item until a player gets priority.
 *
 * A chain runs from the first item on an empty stack until a player gets priority with the stack empty again: a board wipe
 * and the death triggers it sets off are one chain. Everything here is public, as the stack and the battlefield are.
 */
final class Chain {
    /** How long a step stays up, in ms, at the normal pace. */
    static final long TRIGGER_MS = 1000, SOURCE_MS = 1000, DAMAGE_MS = 1200, RESULT_MS = 500, DEATHS_MS = 1200;
    /** The most one chain may add in all: past it the rest plays at the engine's speed, so a loop never stalls the table. */
    static final long CHAIN_MS = 15_000;
    private static final int KEPT = 30, NAMES = 40, RESULTS = 12;

    private static final class Result {
        final String effect; final Integer amount; final List<String> names = new ArrayList<>();
        Result(String effect, Integer amount) { this.effect = effect; this.amount = amount; }
    }
    private static final class Step {
        final int id, chain, seat, card; final String kind, name, text, from;
        String state = "stack";
        final List<Result> results = new ArrayList<>();
        Step(int id, int chain, int seat, int card, String kind, String name, String text, String from) {
            this.id = id; this.chain = chain; this.seat = seat; this.card = card; this.kind = kind; this.name = name; this.text = text; this.from = from;
        }
    }

    private final Game game;
    private final Deque<Step> steps = new ArrayDeque<>();
    /** How often each kind of step was already shown in this chain: the tenth Soul Warden trigger needs no second to be read. */
    private final Map<String, Integer> shown = new HashMap<>();
    private Step acting;
    private boolean open, died;
    private int chains;
    private long spent;

    Chain(Game game) { this.game = game; }

    /** Takes in one event, on the engine's thread, and says how long to stand still once the table shows it. */
    synchronized long observe(GameEvent event) {
        var stack = game.getStack();
        if (event instanceof GameEventSpellAbilityCast cast && cast.si() != null) {
            for (var item : stack) if (item.getId() == cast.si().getId()) {
                Step step = track(item);
                return step != null && step.kind.equals("trigger") ? pause("on " + step.name, TRIGGER_MS) : 0;
            }
            return 0;
        }
        SpellAbility resolving = stack.isResolving() ? stack.getResolvingAbility() : null;
        if (resolving != null) {
            var item = stack.getInstanceMatchingSpellAbilityID(resolving);
            Step now = item == null ? null : find(item.getId());
            if (now != null && now != acting) { acting = now; died = false; }
        }
        if (event instanceof GameEventSpellResolved resolved) {
            if (acting == null || !acting.state.equals("stack")) return 0;
            acting.state = resolved.hasFizzled() ? "countered" : "resolved";
            boolean damage = acting.results.stream().anyMatch(r -> r.effect.equals("damage"));
            return acting.results.isEmpty() ? 0 : pause("did " + acting.name, damage ? DAMAGE_MS : RESULT_MS);
        }
        if (event instanceof GameEventPlayerPriority) {
            boolean deaths = died && acting != null;
            String by = acting == null ? "" : acting.name;
            acting = null; died = false;
            settle();
            return deaths ? pause("died " + by, DEATHS_MS) : 0;
        }
        if (acting == null) return 0;
        if (event instanceof GameEventCardDamaged hit && resolving != null && hit.card() != null && hit.amount() > 0) add("damage", hit.amount(), name(hit.card()));
        else if (event instanceof GameEventPlayerLivesChanged life && resolving != null && life.newLives() != life.oldLives()) add("life", life.newLives() - life.oldLives(), life.player().getName());
        else if (event instanceof GameEventCardChangeZone move && move.card() != null && move.to() != null) return moved(move);
        return 0;
    }

    private long moved(GameEventCardChangeZone move) {
        var card = move.card();
        ZoneType from = move.from() == null ? null : move.from().zoneType(), to = move.to().zoneType();
        if (from == to) return 0;
        if (from == ZoneType.Battlefield) {
            String effect = switch (to) {
                case Graveyard -> card.getCurrentState() != null && card.getCurrentState().isCreature() ? "died" : "graveyard";
                case Exile -> "exiled";
                case Hand -> "returned";
                default -> null;
            };
            if (effect == null) return 0;
            add(effect, null, name(card));
            // What leaves while the item resolves is shown when it is done; only the deaths after it need their own moment.
            if (acting.state.equals("resolved")) died = true;
            return 0;
        }
        if (to == ZoneType.Battlefield) { add("entered", null, name(card)); return 0; }
        // The card itself leaving the zone it acted from: Kozilek's Return exiled from the graveyard.
        if (card.getId() == acting.card && acting.from != null && to == ZoneType.Exile) {
            add("exiled", null, acting.name);
            return pause("source " + acting.name, SOURCE_MS);
        }
        return 0;
    }

    /** At each priority: what was copied or put on the stack unannounced is taken in, and what left it unresolved was countered. */
    private void settle() {
        var there = new HashSet<Integer>();
        var items = new ArrayList<SpellAbilityStackInstance>();
        for (var item : game.getStack()) { items.add(item); there.add(item.getId()); }
        // The stack reads from its top.
        Collections.reverse(items);
        for (var item : items) track(item);
        for (Step step : steps) if (step.state.equals("stack") && !there.contains(step.id)) step.state = "countered";
        if (items.isEmpty()) open = false;
    }

    private Step track(SpellAbilityStackInstance item) {
        Step known = find(item.getId());
        if (known != null) return known;
        if (!open) { open = true; chains++; spent = 0; shown.clear(); }
        Card source = item.getSourceCard();
        boolean hidden = source == null || source.isFaceDown();
        String name = hidden ? "Face-down card" : source.getName();
        String from = source == null || item.isSpell() || source.getZone() == null ? null : switch (source.getZone().getZoneType()) {
            case Graveyard -> "Graveyard"; case Exile -> "Exile"; case Command -> "Command"; default -> null;
        };
        Player player = item.getActivatingPlayer();
        int seat = player == null ? -1 : new ArrayList<>(game.getRegisteredPlayers()).indexOf(player);
        if (seat < 0) return null;
        String text = hidden ? "" : Objects.requireNonNullElse(item.getStackDescription(), "");
        var step = new Step(item.getId(), chains, seat, source == null ? -1 : source.getId(), item.isSpell() ? "spell" : item.isTrigger() ? "trigger" : "ability",
            name, text.length() > 1900 ? text.substring(0, 1900) : text, from);
        steps.addLast(step);
        while (steps.size() > KEPT) steps.removeFirst();
        // Forge's line says what triggered; it does not say the card was in a graveyard, where nobody was looking.
        if (from != null && !from.equals("Command") && !hidden)
            game.getGameLog().add(GameLogEntryType.ZONE_CHANGE, player.getName() + "'s " + name + " acts from the " + (from.equals("Exile") ? "exile zone" : "graveyard") + ".");
        return step;
    }
    private Step find(int id) { for (Step step : steps) if (step.id == id) return step; return null; }

    private void add(String effect, Integer amount, String name) {
        for (Result known : acting.results) if (known.effect.equals(effect) && Objects.equals(known.amount, amount)) {
            if (known.names.size() < NAMES) known.names.add(name);
            return;
        }
        if (acting.results.size() >= RESULTS) return;
        var result = new Result(effect, amount);
        result.names.add(name);
        acting.results.add(result);
    }
    private static String name(CardView card) {
        String name = card.isFaceDown() || card.getCurrentState() == null ? null : card.getCurrentState().getName();
        return name == null || name.isBlank() ? "Face-down card" : name;
    }

    private long pause(String what, long ms) {
        long next = Math.min(paceOf(ms, shown.merge(what, 1, Integer::sum)), CHAIN_MS - spent);
        spent += Math.max(0, next);
        return Math.max(0, next);
    }
    /** The first time in full, then half, then a quarter, so a row of the same trigger speeds up. */
    static long paceOf(long ms, int time) { return ms >> Math.min(time - 1, 3); }

    /** The game went back to an earlier moment: what happened since no longer did. */
    synchronized void clear() { steps.clear(); shown.clear(); acting = null; open = false; died = false; }

    synchronized JsonArray json() {
        JsonArray out = new JsonArray();
        for (Step step : steps) {
            JsonObject s = new JsonObject();
            s.addProperty("id", step.id); s.addProperty("chain", step.chain); s.addProperty("seat", step.seat);
            s.addProperty("kind", step.kind); s.addProperty("name", step.name); s.addProperty("text", step.text);
            if (step.from != null) s.addProperty("from", step.from);
            s.addProperty("state", step.state);
            JsonArray results = new JsonArray();
            for (Result result : step.results) {
                JsonObject r = new JsonObject();
                r.addProperty("effect", result.effect);
                if (result.amount != null) r.addProperty("amount", result.amount);
                JsonArray names = new JsonArray(); result.names.forEach(names::add); r.add("names", names);
                results.add(r);
            }
            s.add("results", results);
            out.add(s);
        }
        return out;
    }
}
