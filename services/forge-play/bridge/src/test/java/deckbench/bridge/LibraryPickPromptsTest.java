// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The table's library picker reads Forge's questions (lib/play/libraryPick.ts): the first question of an effect carries the
 * card's text after its name, which places the boxes; later questions name one place each; the last place is filled by
 * Forge without asking. A search is answered a click at a time. If Forge words these differently, the picker loses its boxes.
 */
class LibraryPickPromptsTest {
    @Test @Timeout(170) void cultivateAndExpressiveIterationAskInTheShapeThePickerReads() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Forest", 30), new MatchSession.CardEntry("Island", 30), new MatchSession.CardEntry("Mountain", 30),
            new MatchSession.CardEntry("Cultivate", 4), new MatchSession.CardEntry("Expressive Iteration", 5));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        int requests = 0;
        boolean arranged = false, done = false;
        List<String> toCast = new ArrayList<>(List.of("Cultivate", "Expressive Iteration"));
        var asked = new ArrayList<DecisionChannel.Decision>();
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        boolean main = String.valueOf(view.get("phase")).contains("MAIN");
                        if (!priority && arranged) {
                            if (decision.options().stream().noneMatch(o -> "Pay mana with card".equals(o.hint()))) asked.add(decision);
                            boolean paying = decision.options().stream().anyMatch(o -> "Pay mana with card".equals(o.hint()));
                            var free = decision.options().stream().filter(o -> "Choose this card".equals(o.hint()) && !Boolean.TRUE.equals(o.selected())).map(DecisionChannel.Option::id).toList();
                            long picked = decision.options().stream().filter(o -> Boolean.TRUE.equals(o.selected())).count();
                            var numbered = decision.options().stream().filter(o -> o.card() != null && !o.id().startsWith("card:")).map(DecisionChannel.Option::id).limit(Math.max(1, Math.min(2, decision.max()))).toList();
                            if (paying) choice = "ok";
                            else if (!free.isEmpty() && picked < 2) choice = free.get(0);
                            else if (!numbered.isEmpty()) choice = String.join(",", numbered);
                        }
                        if (priority && main && !arranged) {
                            // The engine waits on this question, so the table can be arranged: five lands in play, both spells in hand.
                            var me = match.game().getRegisteredPlayers().get(0);
                            for (String land : List.of("Forest", "Forest", "Forest", "Island", "Mountain", "Island", "Mountain")) {
                                Card card = me.getCardsIn(ZoneType.Library).stream().filter(c -> c.getName().equals(land)).findFirst().orElseThrow();
                                match.game().getAction().moveToPlay(card, null, null);
                            }
                            for (String name : List.of("Cultivate", "Expressive Iteration")) {
                                Card card = me.getCardsIn(ZoneType.Library).stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
                                match.game().getAction().moveToHand(card, null);
                            }
                            arranged = true;
                            continue;
                        }
                        if (priority && main && arranged) {
                            if (toCast.isEmpty() && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && !toCast.isEmpty() && o.label().equals(toCast.get(0))).findFirst();
                            if (spell.isPresent() && view.getAsJsonArray("stack").isEmpty()) { toCast.remove(0); choice = spell.get().id(); }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertTrue(done, "Both spells resolved");
            var prompts = asked.stream().map(d -> d.prompt().replaceAll("\\s+", " ").trim()).distinct().toList();
            assertEquals(4, prompts.size(), "Two questions each, the last place filled by Forge: " + prompts);
            assertTrue(prompts.get(0).matches("Cultivate \\(\\d+\\) - Search your library for up to two basic land cards, reveal those cards, put one onto the battlefield tapped and the other into your hand, then shuffle\\. Select up to 2 cards from your library"), prompts.get(0));
            assertTrue(prompts.get(1).matches("Cultivate \\(\\d+\\) - Select a card to put onto the battlefield"), prompts.get(1));
            assertTrue(prompts.get(2).matches("Expressive Iteration \\(\\d+\\) - Look at the top three cards of your library\\. Put one of them into your hand, put one of them on the bottom of your library, and exile one of them\\. You may play the exiled card this turn\\. Choose card\\(s\\) to put into hand"), prompts.get(2));
            assertTrue(prompts.get(3).matches("Expressive Iteration \\(\\d+\\) - Choose card\\(s\\) to put on the bottom of Seat0 library"), prompts.get(3));
            // A search is a click at a time: each card its own option, and the chosen ones come back marked.
            var search = asked.get(0);
            assertTrue(search.options().stream().filter(o -> "Choose this card".equals(o.hint())).count() > 20, "The library's basics are offered one by one");
            assertTrue(asked.stream().anyMatch(d -> d.prompt().equals(search.prompt()) && d.options().stream().anyMatch(o -> Boolean.TRUE.equals(o.selected()))), "A pick comes back selected");
        }
    }
}
