// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class BotAgentTest {
    @Test @Timeout(60) void snapshotsDoNotLockForgeOrPublishAResultAfterClose() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to run the engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false,
                List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var match = new MatchSession(seats);
        try (match) {
            match.start();
            while (java.util.stream.IntStream.range(0, seats.size()).noneMatch(i -> match.channel(i).pending() != null)) {
                assertTrue(Set.of("created", "running").contains(match.status()), match.failure());
                Thread.sleep(5);
            }
            // Forge holds this lock when it calls back into the session at game end.
            synchronized (match.game()) {
                CompletableFuture.runAsync(match::capture).get(5, TimeUnit.SECONDS);
            }
        }
        match.capture();
        assertFalse(match.view(0).has("result"), "Closing the table must not publish a draw");
    }

    @Test void anAgentIsNamedByClass() {
        assertInstanceOf(GoldfishBot.class, BotAgent.load("deckbench.bridge.GoldfishBot"));
        assertInstanceOf(GoldfishBot.class, BotAgent.load("deckbench.bridge.GoldfishBot:ignored"));
        assertInstanceOf(rl.play.TabAgent.class, BotAgent.load("rl.play.TabAgent:mode=full"));
        assertThrows(IllegalArgumentException.class, () -> BotAgent.load("deckbench.bridge.NoSuchAgent"));
        assertThrows(IllegalArgumentException.class, () -> BotAgent.load("java.lang.String"), "A class that is not a BotAgent is refused");
    }
    /** With the lab bot switched off in the admin, the match never asks the agent: its bots are Forge's AI from the moment it is created. */
    @Test @Timeout(120) void aMatchAskedForForgeAiLeavesTheAgentOut() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i != 0, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var asked = Collections.synchronizedList(new ArrayList<Integer>());
        var goldfish = new GoldfishBot();
        MatchSession.setBotAgent((game, player, lobby, table) -> { asked.add(table.seat()); return goldfish.controller(game, player, lobby, table); });
        try {
            try (var match = new MatchSession(seats, MatchSession.Clock.TABLE, true)) {
                assertEquals(List.of(), List.copyOf(asked), "No bot seat goes to the agent");
            }
            try (var match = new MatchSession(seats, MatchSession.Clock.TABLE, false)) {
                assertEquals(List.of(1, 2, 3), asked.stream().sorted().toList(), "Without the switch, the agent gets every bot seat");
            }
        } finally { MatchSession.setBotAgent(null); }
    }

    /** The agent gets every bot seat once and no human seat; with the goldfish, no bot ever puts a card on the battlefield. */
    @Test @Timeout(120) void anAgentPlaysTheBotSeats() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i != 0, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var asked = Collections.synchronizedList(new ArrayList<Integer>());
        var goldfish = new GoldfishBot();
        MatchSession.setBotAgent((game, player, lobby, table) -> { asked.add(table.seat()); return goldfish.controller(game, player, lobby, table); });
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0, turn = 0;
            long until = System.currentTimeMillis() + 100000;
            while (turn < 9 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var view = match.view(0);
                if (view.has("turn")) turn = view.get("turn").getAsInt();
                var decision = match.channel(0).pending();
                if (decision == null) { Thread.sleep(5); continue; }
                String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
            }
            assertTrue(turn >= 9, "Every seat has had two turns: " + turn);
            assertEquals(List.of(1, 2, 3), asked.stream().sorted().toList(), "Each bot seat is asked once, on the real game only");
            var players = match.view(0).getAsJsonArray("players");
            for (int seat = 1; seat < 4; seat++)
                assertEquals(0, players.get(seat).getAsJsonObject().getAsJsonObject("Battlefield").get("count").getAsInt(), "The goldfish in seat " + seat + " played a card");
        } finally { MatchSession.setBotAgent(null); }
    }
    /** Free-for-all: every seat is its own team, and a concession takes out that seat only. */
    @Test @Timeout(120) void freeForAllHasFourTeams() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i != 0, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var teams = Collections.synchronizedSet(new TreeSet<Integer>());
        var goldfish = new GoldfishBot();
        MatchSession.setBotAgent((game, player, lobby, table) -> new BotController(game, player, lobby, table) {
            @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                for (var seated : game.getRegisteredPlayers()) teams.add(seated.getTeam());
                return null;
            }
        });
        MatchSession.setFreeForAll(true);
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0, turn = 0;
            long until = System.currentTimeMillis() + 100000;
            while (turn < 5 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var view = match.view(0);
                if (view.has("turn")) turn = view.get("turn").getAsInt();
                var decision = match.channel(0).pending();
                if (decision == null) { Thread.sleep(5); continue; }
                String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
            }
            assertEquals(4, teams.size(), "Every seat is its own team: " + teams);
            // Concede while the engine waits for this seat, never while it is changing the game.
            while (match.channel(0).pending() == null && System.currentTimeMillis() < until) Thread.sleep(5);
            match.concede(0);
            var result = match.view(0).getAsJsonObject("result");
            assertTrue(result.get("freeForAll").getAsBoolean());
            assertEquals(1, result.get("B").getAsInt(), "Only seat 0 conceded: the seat across plays on");
        } finally { MatchSession.setBotAgent(null); MatchSession.setFreeForAll(false); }
    }
    /** What an agent tries inside an unseen search never reaches the table: the human's view stays as published and the events are kept back. */
    @Test @Timeout(120) void anUnseenSearchLeavesTheTableAsItWas() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i != 0, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        var session = new java.util.concurrent.atomic.AtomicReference<MatchSession>();
        var seen = Collections.synchronizedList(new ArrayList<String>());
        MatchSession.setBotAgent((game, player, lobby, seat) -> new BotController(game, player, lobby, seat) {
            @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                if (seat.seat() != 1 || !seen.isEmpty() || game.getPhaseHandler().getTurn() < 1) return super.chooseSpellAbilityToPlay();
                String before = session.get().view(0).get("players").toString();
                String during = seat.unseen(() -> {
                    int life = player.getLife();
                    player.setLife(1, null);
                    String shown = session.get().view(0).get("players").toString();
                    player.setLife(life, null);
                    return shown;
                });
                seen.add(before); seen.add(during); seen.add(session.get().view(0).get("players").toString());
                return super.chooseSpellAbilityToPlay();
            }
        });
        try (var match = new MatchSession(seats)) {
            session.set(match);
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (seen.size() < 3 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var decision = match.channel(0).pending();
                if (decision == null) { Thread.sleep(5); continue; }
                String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
            }
            assertEquals(3, seen.size(), "The bot in seat 1 searched once");
            assertEquals(seen.get(0), seen.get(1), "The table showed the trial life total during the search");
            assertEquals(seen.get(0), seen.get(2), "The table changed after a search that took everything back");
            long[] counts = match.unseenCounts();
            assertEquals(1, counts[0], "One search");
            assertTrue(counts[1] >= 2, "Both life changes were kept from the table: " + counts[1]);
        } finally { MatchSession.setBotAgent(null); }
    }
}
