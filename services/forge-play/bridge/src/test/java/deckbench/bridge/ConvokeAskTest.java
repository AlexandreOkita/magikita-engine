// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Which creatures to tap for convoke is asked only while casting. The bot's log also rates a human's own plays, at each main
 * phase, land and spell of their turn, and pricing a convoke spell in their hand used to put that question to them.
 */
class ConvokeAskTest {
    @Test @Timeout(180) void convokeIsNotAskedAboutWithoutCasting() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var mine = List.of(new MatchSession.CardEntry("Island", 33), new MatchSession.CardEntry("Memnite", 33), new MatchSession.CardEntry("Meeting of Minds", 33));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i > 0, i == 0 ? mine : List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        MatchSession.setBotAgent(BotAgent.fromEnvironment());
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0;
            boolean rated = false;
            long until = System.currentTimeMillis() + 160000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var decision = match.channel(0).pending();
                if (decision == null) { Thread.sleep(5); continue; }
                assertFalse(decision.prompt().contains("Convoke"), "Asked without casting: " + decision.prompt());
                var first = decision.options().get(0).id();
                String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : first;
                if (first.startsWith("team:")) choice = "team:0";
                if (first.startsWith("seat:")) choice = "seat:0";
                if (first.startsWith("direction:")) choice = "direction:clockwise";
                if (decision.prompt().startsWith("Priority:")) {
                    // The question came before the next priority, so reaching one after that land is enough.
                    if (rated) return;
                    var me = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
                    var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                    var creature = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Memnite")).findFirst();
                    if (creature.isPresent()) choice = creature.get().id();
                    else if (land.isPresent()) {
                        choice = land.get().id();
                        rated = !me.getCreaturesInPlay().isEmpty() && me.getCardsIn(ZoneType.Hand).stream().anyMatch(c -> c.getName().equals("Meeting of Minds"));
                    }
                }
                try { match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                catch (IllegalStateException withdrawn) { rated = false; /* The question left while this test answered it: look again. */ }
            }
            fail("No land was played with a creature out and a convoke spell in hand");
        } finally { MatchSession.setBotAgent(null); }
    }
}
