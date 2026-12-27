// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Caldera Pyremaw: whenever you cast an instant or sorcery, it gets a +1/+1 counter, then deals damage equal to its power
 * to target opponent. Reported not working at a table (2026-11-09). Seat0 casts Opt with the Pyremaw out.
 */
class CastTriggerTest {
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        if (decision.options().stream().anyMatch(o -> o.id().equals("split")))
            return String.join(",", java.util.stream.Stream.concat(decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")), java.util.stream.Stream.of("split")).toList());
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    @Test @Timeout(170) void calderaPyremawGrowsAndHitsAnOpponentWhenAnInstantIsCast() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Opt", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var incidents = new ArrayList<Incident>();
        var asked = new ArrayList<String>();
        int requests = 0, lastLandTurn = -1;
        boolean cast = false, done = false;
        Card dragon = null;
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + asked);
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = fallback(decision);
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        if (cast) {
                            asked.add(decision.prompt().replace('\n', ' ') + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList());
                            // The trigger's target: the first opponent offered.
                            var opponent = decision.options().stream().filter(o -> o.id().startsWith("player:") && (o.label().equals("Seat1") || o.label().equals("Seat3"))).findFirst();
                            if (opponent.isPresent()) choice = opponent.get().id();
                            if (priority && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        }
                        if (!cast && priority && String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Opt")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent()) {
                                // The engine waits on this question, so the table can be arranged: Seat0 gets the Pyremaw.
                                var game = match.game();
                                var me = game.getRegisteredPlayers().get(0);
                                Card card = me.getCardsIn(ZoneType.Library).get(0);
                                var pyremaw = forge.game.card.CardFactory.getCard(forge.model.FModel.getMagicDb().getCommonCards().getCard("Caldera Pyremaw"), me, game);
                                game.getAction().moveToPlay(pyremaw, null, null);
                                dragon = pyremaw;
                                assertNotNull(card);
                                cast = true; choice = spell.get().id();
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    catch (IllegalArgumentException refused) { fail("Seat" + index + " could not answer " + decision.prompt() + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList() + " min " + decision.min() + " with " + choice + "; asked " + asked); }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The cast finished: " + asked + " incidents " + incidents);
            assertTrue(incidents.isEmpty(), "Nothing skipped: " + incidents);
            assertEquals(1, dragon.getCounters(CounterEnumType.P1P1), "The Pyremaw got its counter: " + asked);
            var players = match.game().getRegisteredPlayers();
            int hit = 0;
            for (int seat : List.of(1, 3)) hit += 40 - players.get(seat).getLife();
            assertEquals(4, hit, "An opponent took 4: " + asked);
        }
    }
}
