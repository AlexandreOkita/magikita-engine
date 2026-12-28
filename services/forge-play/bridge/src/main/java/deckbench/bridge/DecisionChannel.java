// SPDX-License-Identifier: GPL-3.0-or-later
// DeckBench adapter, 2026-11-04. No automatic decisions for human seats.
package deckbench.bridge;

import java.util.*;
import java.util.concurrent.*;

/** One pending engine decision per seat. Only immutable, explicit DTOs cross HTTP. */
public final class DecisionChannel implements AutoCloseable {
    /** card names a public or owner-visible face to draw; hint is Forge's description of what selecting it does. */
    /** playable: false for a card Forge offers that this player cannot afford or use right now; absent when nobody checked. */
    /** taps: on the Auto button of a payment, the cards it would use, by id. */
    public record Option(String id, String label, String card, String hint, Boolean selected, Boolean playable, List<Integer> taps) {
        public Option(String id, String label, String card, String hint, Boolean selected, Boolean playable) { this(id, label, card, hint, selected, playable, null); }
        public Option(String id, String label) { this(id, label, null, null, null, null); }
        public Option(String id, String label, String card, String hint) { this(id, label, card, hint, null, null); }
        public Option(String id, String label, String card, String hint, Boolean selected) { this(id, label, card, hint, selected, null); }
    }
    /** Target counts in the game. A bridge reply still carries one click at a time. */
    public record EntryTargets(String source, String description, boolean self, int min, int max, int selected) {}
    /** The triggered ability asking for its targets, not on the stack yet: its card, its text, and the other card that set it off, if any. */
    public record AskingTrigger(int card, String name, String text, String by) {}
    public record Decision(String id, long version, String prompt, int min, int max, List<Option> options, EntryTargets entryTargets, AskingTrigger trigger) {}
    public record Reply(String decisionId, long version, String requestId, List<String> choices) {}
    private record Receipt(Reply reply) {}
    private final Map<String, Receipt> receipts = new LinkedHashMap<>();
    private Decision current;
    private CompletableFuture<List<String>> answer;
    /** Whether the open question is still wanted, when it was asked for an input that can finish without it. */
    private java.util.function.BooleanSupplier currentWanted;
    private long version;
    private boolean closed;

    public synchronized Decision pending() { return current; }

    /** A question taken back because the engine moved on without it; whoever asked simply stops waiting. */
    public static final class Withdrawn extends CancellationException {
        Withdrawn() { super("The engine no longer needs this answer"); }
    }
    /**
     * Asks, and takes the question back as soon as it is no longer wanted: a prompt published a moment before its input
     * finished (a mana ability paid with another land completes the spell's cost) must not stay on screen and catch the
     * next click.
     */
    /** [PAR 11-27] Called once per prompt that waits for this player (the one with a "wanted" check), with a "the answer is in" test. */
    volatile java.util.function.Consumer<java.util.function.BooleanSupplier> idle;
    /** [HOLD 11-27] -Dplay.ponder.read: run before a prompt is shown (waits for a reading hold the engine ran past). */
    volatile Runnable gate;
    private void gate() { Runnable g = gate; if (g != null) try { g.run(); } catch (RuntimeException ignored) { /* never stops a prompt */ } }

    public List<String> ask(String prompt, List<Option> options, int min, int max, java.util.function.BooleanSupplier wanted) {
        return ask(prompt, options, min, max, wanted, null, null);
    }

    public List<String> ask(String prompt, List<Option> options, int min, int max, java.util.function.BooleanSupplier wanted, EntryTargets entryTargets, AskingTrigger trigger) {
        CompletableFuture<List<String>> waiting;
        String id;
        gate();      // [HOLD 11-27]
        if (!wanted.getAsBoolean()) throw new Withdrawn();
        synchronized (this) {
            if (closed) throw new CancellationException("Match closed");
            makeRoom();
            if (current != null) throw new IllegalStateException("Overlapping engine decisions");
            if (min < 0 || max < min || max > options.size()) throw new IllegalArgumentException("Invalid choice bounds");
            if (options.stream().map(Option::id).distinct().count() != options.size()) throw new IllegalArgumentException("Duplicate options");
            current = new Decision(UUID.randomUUID().toString(), ++version, prompt, min, max, List.copyOf(options), entryTargets, trigger);
            currentWanted = wanted;
            id = current.id();
            waiting = answer = new CompletableFuture<>();
        }
        try (var watch = Threads.current().every(50, "decision-watch", () -> { if (!wanted.getAsBoolean()) withdraw(id); })) {
            // [PAR 11-27] -Dplay.ponder: the time this player takes may be used by a bot search; it stops as soon as the answer is in
            var idleUse = idle;
            if (idleUse != null) {
                try { idleUse.accept(waiting::isDone); }
                catch (RuntimeException | Error ignored) { /* Pondering is never worth a player's prompt. */ }
            }
            return Threads.current().result(waiting);
        }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException("Interrupted"); }
        catch (ExecutionException e) { throw e.getCause() instanceof Withdrawn withdrawn ? withdrawn : new CancellationException("Match closed"); }
        // Newer versions of Java wrap the cancellation in another one.
        catch (CancellationException e) { throw e.getCause() instanceof Withdrawn withdrawn ? withdrawn : e; }
    }
    private synchronized void withdraw(String id) {
        if (current == null || !current.id().equals(id)) return;
        var waiting = answer;
        current = null; answer = null; currentWanted = null;
        waiting.completeExceptionally(new Withdrawn());
        notifyAll();
    }
    /**
     * The engine can ask its next question a moment before the open one is taken back: a prompt's watcher looks every
     * 50 ms, and an order of simultaneous triggers is asked the instant a spell finishes casting (Caldera Pyremaw after
     * Compulsive Research, 2026-11-08). A question its input no longer wants leaves at once; one still wanted gets up to
     * a second to be answered or taken back before the two count as overlapping.
     */
    private void makeRoom() {
        long until = System.currentTimeMillis() + 1000;
        while (current != null && !closed) {
            if (currentWanted != null && !currentWanted.getAsBoolean()) { withdraw(current.id()); return; }
            long left = until - System.currentTimeMillis();
            if (left <= 0) return;
            try { Threads.current().waitOn(this, Math.min(left, 20)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException("Interrupted"); }
        }
    }
    public List<String> ask(String prompt, List<Option> options, int min, int max) {
        CompletableFuture<List<String>> waiting;
        gate();      // [HOLD 11-27]
        synchronized (this) {
            if (closed) throw new CancellationException("Match closed");
            makeRoom();
            if (current != null) throw new IllegalStateException("Overlapping engine decisions");
            if (min < 0 || max < min || max > options.size()) throw new IllegalArgumentException("Invalid choice bounds");
            if (options.stream().map(Option::id).distinct().count() != options.size()) throw new IllegalArgumentException("Duplicate options");
            current = new Decision(UUID.randomUUID().toString(), ++version, prompt, min, max, List.copyOf(options), null, null);
            waiting = answer = new CompletableFuture<>();
        }
        try { return Threads.current().result(waiting); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException("Interrupted"); }
        catch (ExecutionException e) { throw new CancellationException("Match closed"); }
    }

    /** Duplicate request IDs replay only identical payloads; stale choices never advance a later prompt. */
    public synchronized void submit(Reply reply) {
        if (closed) throw new IllegalStateException("Match closed");
        if (reply == null || reply.requestId() == null || !reply.requestId().matches("[A-Za-z0-9_-]{16,80}") || reply.choices() == null)
            throw new IllegalArgumentException("Invalid reply");
        reply = new Reply(reply.decisionId(), reply.version(), reply.requestId(), List.copyOf(reply.choices()));
        Receipt previous = receipts.get(reply.requestId());
        if (previous != null) {
            if (!previous.reply().equals(reply)) throw new IllegalArgumentException("Request ID reused");
            return;
        }
        if (current == null || !current.id().equals(reply.decisionId()) || current.version() != reply.version())
            throw new IllegalStateException("Stale decision");
        var choices = reply.choices();
        var allowed = new HashSet<>(current.options().stream().map(Option::id).toList());
        if (choices.size() < current.min() || choices.size() > current.max() || new HashSet<>(choices).size() != choices.size() || !allowed.containsAll(choices))
            throw new IllegalArgumentException("Choices not allowed by engine");
        receipts.put(reply.requestId(), new Receipt(reply));
        if (receipts.size() > 256) receipts.remove(receipts.keySet().iterator().next());
        var completed = answer;
        current = null; answer = null; currentWanted = null;
        completed.complete(choices);
        notifyAll();
    }

    @Override public synchronized void close() {
        closed = true; current = null; currentWanted = null;
        notifyAll();
        if (answer != null) answer.completeExceptionally(new CancellationException("Match closed"));
        answer = null; receipts.clear();
    }
}
