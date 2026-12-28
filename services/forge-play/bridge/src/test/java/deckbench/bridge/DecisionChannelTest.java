// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionChannelTest {
    @BeforeAll static void threads() { Threads.use(new ServerThreads()); }
    static DecisionChannel.Decision await(DecisionChannel channel) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (channel.pending() == null && System.nanoTime() < until) Thread.sleep(5);
        assertNotNull(channel.pending()); return channel.pending();
    }
    @Test void validatesReplaysAndSeparatesPlayers() throws Exception {
        try (var a = new DecisionChannel(); var b = new DecisionChannel()) {
            var result = CompletableFuture.supplyAsync(() -> a.ask("Keep?", List.of(new DecisionChannel.Option("keep", "Keep")), 1, 1));
            var decision = await(a);
            var reply = new DecisionChannel.Reply(decision.id(), decision.version(), "request_00000001", List.of("keep"));
            assertThrows(IllegalStateException.class, () -> b.submit(reply));
            assertThrows(IllegalArgumentException.class, () -> a.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "request_00000002", List.of("invented"))));
            assertFalse(result.isDone());
            a.submit(reply); assertEquals(List.of("keep"), result.get(1, TimeUnit.SECONDS));
            a.submit(reply);
            assertThrows(IllegalArgumentException.class, () -> a.submit(new DecisionChannel.Reply(decision.id(), decision.version(), reply.requestId(), List.of())));
            var next = CompletableFuture.supplyAsync(() -> a.ask("Again?", List.of(new DecisionChannel.Option("keep", "Keep")), 1, 1));
            await(a); a.submit(reply); assertFalse(next.isDone());
            assertThrows(IllegalStateException.class, () -> a.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "request_00000003", List.of("keep"))));
            a.close(); assertThrows(ExecutionException.class, () -> next.get(1, TimeUnit.SECONDS));
        }
    }
    /**
     * The engine asks its next question (here, the order of Caldera Pyremaw's trigger and another) the instant a spell
     * finishes casting, before the watcher has taken back the screen's stale question. The stale one leaves, the new one is asked.
     */
    @Test void aStaleQuestionGivesWayToTheEnginesNextOne() throws Exception {
        try (var channel = new DecisionChannel()) {
            var wanted = new java.util.concurrent.atomic.AtomicBoolean(true);
            var stale = CompletableFuture.supplyAsync(() -> channel.ask("Pay Mana Cost", List.of(new DecisionChannel.Option("ok", "Auto")), 1, 1, wanted::get));
            await(channel);
            wanted.set(false);
            var order = CompletableFuture.supplyAsync(() -> channel.ask("Order the triggers", List.of(new DecisionChannel.Option("a", "Caldera Pyremaw"), new DecisionChannel.Option("b", "Another")), 2, 2));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((channel.pending() == null || !channel.pending().prompt().equals("Order the triggers")) && System.nanoTime() < until) Thread.sleep(2);
            var decision = channel.pending();
            assertEquals("Order the triggers", decision.prompt());
            var error = assertThrows(ExecutionException.class, () -> stale.get(1, TimeUnit.SECONDS));
            assertInstanceOf(DecisionChannel.Withdrawn.class, error.getCause());
            channel.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "request_00000010", List.of("a", "b")));
            assertEquals(List.of("a", "b"), order.get(1, TimeUnit.SECONDS));
        }
    }
    /** A question still wanted is not thrown away: the next one waits for its answer. */
    @Test void aWantedQuestionIsAnsweredBeforeTheNextIsAsked() throws Exception {
        try (var channel = new DecisionChannel()) {
            var first = CompletableFuture.supplyAsync(() -> channel.ask("Target", List.of(new DecisionChannel.Option("p1", "Seat1")), 1, 1, () -> true));
            var asked = await(channel);
            var next = CompletableFuture.supplyAsync(() -> channel.ask("Order", List.of(new DecisionChannel.Option("a", "A")), 1, 1));
            Thread.sleep(100);
            assertEquals(asked.id(), channel.pending().id(), "The first question stays");
            channel.submit(new DecisionChannel.Reply(asked.id(), asked.version(), "request_00000011", List.of("p1")));
            assertEquals(List.of("p1"), first.get(1, TimeUnit.SECONDS));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((channel.pending() == null || !channel.pending().prompt().equals("Order")) && System.nanoTime() < until) Thread.sleep(2);
            var order = channel.pending();
            channel.submit(new DecisionChannel.Reply(order.id(), order.version(), "request_00000012", List.of("a")));
            assertEquals(List.of("a"), next.get(1, TimeUnit.SECONDS));
        }
    }
}
