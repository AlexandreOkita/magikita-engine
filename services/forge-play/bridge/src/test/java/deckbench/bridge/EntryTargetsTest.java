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

class EntryTargetsTest {
    private static final String RISHKAR = "Rishkar, Peema Renegade";

    @Test @Timeout(90) void rishkarReportsLiveTargetCountsAndCanContinueWithNone() throws Exception {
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
            int request = 0, targetSteps = 0;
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
                        assertNull(decision.entryTargets());
                        if (targetSteps == 3) return;
                        var view = match.view(seat);
                        if (view.has("phase") && "MAIN1".equals(view.get("phase").getAsString())) {
                            if (!placed) {
                                var player = match.game().getRegisteredPlayers().get(0);
                                var cards = FModel.getMagicDb().getCommonCards();
                                for (String name : List.of("Forest", "Forest", "Forest", "Elvish Mystic"))
                                    player.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(cards.getCard(name), player));
                                placed = true;
                            }
                            choice = decision.options().stream().filter(o -> RISHKAR.equals(o.label()) && !Boolean.FALSE.equals(o.playable()))
                                    .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                        }
                    }
                    if (decision.prompt().contains("Pay Mana Cost:") && decision.prompt().startsWith(RISHKAR)) {
                        assertNull(decision.entryTargets());
                        choice = decision.options().stream().filter(o -> "Forest".equals(o.label()) && !Boolean.FALSE.equals(o.playable()))
                                .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                    }
                    if (seat == 0 && decision.entryTargets() != null) {
                        var entry = decision.entryTargets();
                        assertEquals(RISHKAR, entry.source());
                        assertTrue(entry.self());
                        assertTrue(entry.description().contains("+1/+1"), entry.description());
                        assertEquals(0, entry.min());
                        assertEquals(2, entry.max());
                        assertEquals(targetSteps == 1 ? 1 : 0, entry.selected());
                        assertTrue(decision.options().stream().anyMatch(o -> o.id().equals("ok")));
                        if (targetSteps < 2) {
                            var target = decision.options().stream().filter(o -> o.id().startsWith("card:") && RISHKAR.equals(o.label())).findFirst().orElseThrow();
                            assertEquals(targetSteps == 1, Boolean.TRUE.equals(target.selected()));
                            choice = target.id();
                        } else choice = "ok";
                        targetSteps++;
                    }
                    channel.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "entry-targets-test-" + request++, List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("Rishkar’s targeting step did not finish. Saw " + targetSteps + " targeting prompts.");
        }
    }
}
