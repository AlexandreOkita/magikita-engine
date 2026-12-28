// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.card.Card;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A trigger asking for its targets is named with the question, with what set it off, before it is on the stack. */
class AskingTriggerTest {
    private static final String RISHKAR = "Rishkar, Peema Renegade", SURGE = "Warstorm Surge";

    @Test @Timeout(90) void twoTriggersOfOneEntryEachSayWhoAsksAndWhatSetThemOff() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false,
                List.of(new MatchSession.CardEntry("Forest", 99)), List.of(RISHKAR)));
        try (var match = new MatchSession(seats)) {
            match.setReadTime(0);
            match.start();
            OwnMains.only(match, seats.size());
            int request = 0;
            var asked = new TreeSet<String>();
            Card surge = null;
            var answered = new ArrayList<String>();
            boolean placed = false;
            long deadline = System.currentTimeMillis() + 80000;
            while (System.currentTimeMillis() < deadline) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var channel = match.channel(seat);
                    var decision = channel.pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().filter(o -> o.id().equals("ok")).findFirst()
                            .orElse(decision.options().get(0)).id();
                    if (choice.startsWith("team:")) choice = "team:0";
                    if (choice.startsWith("seat:")) choice = "seat:0";
                    if (choice.startsWith("direction:")) choice = "direction:clockwise";
                    if (seat == 0 && decision.prompt().startsWith("Priority:")) {
                        assertNull(decision.trigger());
                        if (asked.size() == 2) return;
                        var view = match.view(seat);
                        if (view.has("phase") && "MAIN1".equals(view.get("phase").getAsString())) {
                            if (!placed) {
                                var player = match.game().getRegisteredPlayers().get(0);
                                var cards = FModel.getMagicDb().getCommonCards();
                                for (String name : List.of("Forest", "Forest", "Forest", "Elvish Mystic"))
                                    player.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(cards.getCard(name), player));
                                surge = forge.game.card.CardFactory.getCard(cards.getCard(SURGE), player, match.game());
                                match.game().getAction().moveToPlay(surge, null, null);
                                placed = true;
                            }
                            choice = decision.options().stream().filter(o -> RISHKAR.equals(o.label()) && !Boolean.FALSE.equals(o.playable()))
                                    .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                        }
                    }
                    if (decision.prompt().contains("Pay Mana Cost:") && decision.prompt().startsWith(RISHKAR)) {
                        assertNull(decision.trigger());
                        choice = decision.options().stream().filter(o -> "Forest".equals(o.label()) && !Boolean.FALSE.equals(o.playable()))
                                .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                    }
                    if (seat == 0 && decision.trigger() != null) {
                        var trigger = decision.trigger();
                        if (trigger.name().equals(RISHKAR)) {
                            assertNull(trigger.by(), "A card's own entering is not something else setting it off");
                            assertTrue(trigger.text().contains("+1/+1"), trigger.text());
                            choice = "ok";
                        } else {
                            assertEquals(SURGE, trigger.name());
                            assertEquals(RISHKAR, trigger.by());
                            assertEquals(surge.getId(), trigger.card());
                            assertTrue(trigger.text().startsWith("Whenever a creature you control enters"), trigger.text());
                            choice = decision.options().stream().map(DecisionChannel.Option::id).filter(id -> id.startsWith("player:")).findFirst().orElseThrow();
                        }
                        asked.add(trigger.name());
                    }
                    // Forge asks which of the two triggers goes first: any order will do.
                    var choices = decision.min() > 1 ? decision.options().stream().limit(decision.min()).map(DecisionChannel.Option::id).toList() : List.of(choice);
                    answered.add(decision.prompt().lines().findFirst().orElse("") + " " + decision.min() + "-" + decision.max() + " -> " + choices);
                    try { channel.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "entry-targets-test-" + request++, choices)); }
                    catch (IllegalArgumentException refused) { fail(answered.get(answered.size() - 1)); }
                }
                Thread.sleep(5);
            }
            fail("Both triggers should have asked for targets. Saw " + asked);
        }
    }
}
