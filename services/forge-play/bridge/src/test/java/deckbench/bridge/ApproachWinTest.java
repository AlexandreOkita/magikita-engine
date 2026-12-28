// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Approach of the Second Sun: the second one cast from hand wins the game. Reported not ending a Team-Up game (2026-12-09).
 * Seat0 gets fourteen Plains and casts two Approaches in one turn; the game ends and Team A wins with both opponents out.
 */
class ApproachWinTest {
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        if (decision.options().stream().anyMatch(o -> o.id().equals("split")))
            return String.join(",", java.util.stream.Stream.concat(decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")), java.util.stream.Stream.of("split")).toList());
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    @Test @Timeout(170) void theSecondApproachWinsTheGameForTheTeam() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Plains", 60), new MatchSession.CardEntry("Approach of the Second Sun", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var asked = new ArrayList<String>();
        int requests = 0, casts = 0;
        boolean arranged = false;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!match.status().equals("finished") && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + asked);
                for (int index = 0; index < 4; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = fallback(decision);
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Approach of the Second Sun")).findFirst();
                        if (arranged) asked.add(decision.prompt().replace('\n', ' ') + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList());
                        if (!arranged && priority && land.isPresent() && String.valueOf(view.get("phase")).contains("MAIN")) {
                            // The engine waits on this question, so the table can be arranged: mana for two Approaches.
                            var game = match.game();
                            var me = game.getRegisteredPlayers().get(0);
                            for (int i = 0; i < 14; i++) {
                                var plains = forge.game.card.CardFactory.getCard(forge.model.FModel.getMagicDb().getCommonCards().getCard("Plains"), me, game);
                                game.getAction().moveToPlay(plains, null, null);
                            }
                            for (int i = 0; i < 2; i++) {
                                var approach = forge.game.card.CardFactory.getCard(forge.model.FModel.getMagicDb().getCommonCards().getCard("Approach of the Second Sun"), me, game);
                                game.getAction().moveToHand(approach, null);
                            }
                            arranged = true; choice = land.get().id();
                        } else if (arranged && priority && spell.isPresent() && view.getAsJsonArray("stack").isEmpty() && casts < 2) {
                            casts++; choice = spell.get().id();
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    catch (IllegalArgumentException refused) { fail("Seat" + index + " could not answer " + decision.prompt() + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList() + " min " + decision.min() + " with " + choice + "; asked " + asked); }
                }
                Thread.sleep(5);
            }
            var players = match.game().getRegisteredPlayers();
            String state = "casts " + casts + " lost " + players.stream().map(p -> p.getName() + "=" + p.hasLost() + "/" + p.getOutcome()).toList()
                + " effects " + players.get(0).getCardsIn(ZoneType.Command).stream().map(c -> c.getName()).toList() + " asked " + asked;
            assertEquals(2, casts, state);
            assertEquals("finished", match.status(), state);
            assertFalse(players.get(0).hasLost(), state);
            assertFalse(players.get(2).hasLost(), state);
            assertTrue(players.get(1).hasLost() && players.get(3).hasLost(), state);
            var result = match.view(0).getAsJsonObject("result");
            assertNotNull(result, state);
            assertEquals(2, result.get("A").getAsInt(), state);
            assertEquals(0, result.get("B").getAsInt(), state);
        }
    }
}
