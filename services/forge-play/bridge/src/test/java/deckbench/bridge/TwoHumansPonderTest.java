// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.player.PlayerControllerHuman;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Two people at the table: what the bots search while one of them thinks never reaches the other, and no AI keeps a person's seat. */
class TwoHumansPonderTest {
    /** Before anything touches MatchSession, setBotAgent included: loading it needs Forge's platform. */
    @org.junit.jupiter.api.BeforeAll static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }
    private static MatchSession table() { return table(2); }
    private static MatchSession table(int people) {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i >= people, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        return new MatchSession(seats);
    }
    private static PlayerControllerHuman person(MatchSession match, int seat) {
        return (PlayerControllerHuman) new ArrayList<>(match.game().getRegisteredPlayers()).get(seat).getController();
    }
    private static void answer(MatchSession match, int seat, int request) {
        var decision = match.channel(seat).pending();
        if (decision == null) return;
        String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
        try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", request), List.of(choice))); }
        catch (IllegalStateException stale) { /* Answered meanwhile. */ }
    }
    private static int turn(MatchSession match) {
        var view = match.view(0);
        return view.has("tableTurn") ? view.get("tableTurn").getAsInt() : 0;
    }

    @Test @Timeout(180) void aSearchWhileOnePersonThinksLeavesNoQuestionWithTheOther() throws Exception {
        MatchSession.setBotAgent(BotAgent.load("rl.play.TabAgent:mode=full"));
        try (var match = table()) {
            match.start();
            int requests = 0, looked = 0;
            long until = System.currentTimeMillis() + 150000;
            while (System.currentTimeMillis() < until && looked < 6) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 2; seat++) {
                    if (match.channel(seat).pending() == null) continue;
                    if (turn(match) > 0) {
                        // Time for the bots to search while this person thinks.
                        Thread.sleep(1500);
                        if (match.channel(seat).pending() == null) continue;
                        looked++;
                        var other = new ArrayList<>(match.game().getRegisteredPlayers()).get(1 - seat);
                        assertNull(person(match, 1 - seat).getInputQueue().getInput(), other.getName() + " was asked something inside a bot's search");
                    }
                    answer(match, seat, requests++);
                }
                Thread.sleep(5);
            }
            assertTrue(looked >= 6, "The game never got to the priorities this test looks at");
        } finally { MatchSession.setBotAgent(null); }
    }

    /** The search can start before the engine reaches its wait for the answer; skipping that wait passed the person's priority. */
    @Test @Timeout(120) void theEngineStillWaitsForAnAnswerWhenASearchStartsFirst() throws Exception {
        var waited = new java.util.concurrent.CompletableFuture<Boolean>();
        MatchSession.setBotAgent(new BotAgent() {
            @Override public forge.game.player.PlayerController controller(forge.game.Game game, forge.game.player.Player player, forge.ai.LobbyPlayerAi lobby, Table table) { return null; }
            @Override public void ponder(forge.game.Game game, int seat, java.util.function.BooleanSupplier stop) {
                if (waited.isDone()) return;
                var gui = ((PlayerControllerHuman) new ArrayList<>(game.getRegisteredPlayers()).get(seat).getController()).getGui();
                var answered = new java.util.concurrent.CountDownLatch(1);
                var engine = new Thread(() -> { try { gui.awaitInput(answered); } catch (InterruptedException closing) { /* The test is over. */ } });
                engine.setDaemon(true);
                engine.start();
                try { engine.join(500); waited.complete(engine.isAlive()); } catch (InterruptedException closing) { waited.complete(false); }
                answered.countDown();
            }
        });
        try (var match = table()) {
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until && !waited.isDone()) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 2; seat++) answer(match, seat, requests++);
                Thread.sleep(5);
            }
            assertTrue(waited.getNow(false), "The engine went on without the person's answer");
        } finally { MatchSession.setBotAgent(null); }
    }

    @Test @Timeout(120) void anAiLeftOnAPersonsSeatGivesItBack() throws Exception {
        try (var match = table()) {
            match.start();
            int requests = 0;
            boolean stuck = false;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                if (!stuck && turn(match) > 0 && match.channel(0).pending() != null) {
                    var player = new ArrayList<>(match.game().getRegisteredPlayers()).get(1);
                    // What a scan interrupted by a bot's search leaves behind.
                    player.addController(match.game().getNextTimestamp(), player, new forge.ai.PlayerControllerAi(match.game(), player, player.getOriginalLobbyPlayer()), false);
                    stuck = true;
                }
                if (stuck && match.channel(1).pending() != null) {
                    assertInstanceOf(PlayerControllerHuman.class, new ArrayList<>(match.game().getRegisteredPlayers()).get(1).getController());
                    return;
                }
                for (int seat = 0; seat < 2; seat++) answer(match, seat, requests++);
                Thread.sleep(5);
            }
            fail("The person in seat 1 was never asked again");
        }
    }

    /** Four people waited 1.8 s of a busy engine at each priority for a bot that was not there (2026-12-25). */
    @Test @Timeout(120) void nothingIsSearchedUntilABotPlays() throws Exception {
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        MatchSession.setBotAgent(new BotAgent() {
            @Override public forge.game.player.PlayerController controller(forge.game.Game game, forge.game.player.Player player, forge.ai.LobbyPlayerAi lobby, Table table) { return null; }
            @Override public void ponder(forge.game.Game game, int seat, java.util.function.BooleanSupplier stop) { searches.incrementAndGet(); }
        });
        try (var match = table(4)) {
            match.start();
            int requests = 0;
            boolean left = false;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                if (!left && turn(match) >= 3) {
                    assertEquals(0, searches.get(), "A table of people has no bot decision to look for");
                    match.leave(3);
                    left = true;
                }
                if (left && searches.get() > 0) return;
                for (int seat = 0; seat < 4; seat++) answer(match, seat, requests++);
                Thread.sleep(5);
            }
            fail(left ? "The bot that took over a seat was never searched for" : "The game never got past the first turns");
        } finally { MatchSession.setBotAgent(null); }
    }
}
