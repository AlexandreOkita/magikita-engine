// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Admiral Brass, Unsinkable mills four as she enters; Ghost of Ramirez DePietro then connects and can return one of them.
 * The question names the Ghost and offers the milled cards, and the chosen one goes to its owner's hand.
 */
class MilledCardTargetTest {
    private static final String BRASS = "Admiral Brass, Unsinkable", GHOST = "Ghost of Ramirez DePietro";

    @Test @Timeout(90) void aCardTheCommanderMilledThisTurnComesBackFromCombatDamage() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false,
                List.of(new MatchSession.CardEntry("Island", 99)), List.of(BRASS)));
        try (var match = new MatchSession(seats)) {
            match.setReadTime(0);
            match.start();
            OwnMains.only(match, seats.size());
            int request = 0, chosen = -1;
            boolean placed = false, targetChosen = false, attackerChosen = false;
            var milled = new HashSet<Integer>();
            var seen = new ArrayList<String>();
            long deadline = System.currentTimeMillis() + 80000;
            while (System.currentTimeMillis() < deadline) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var channel = match.channel(seat);
                    var decision = channel.pending();
                    if (decision == null) continue;
                    var options = decision.options();
                    String prompt = decision.prompt();
                    String choice = options.stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : options.get(0).id();
                    if (choice.startsWith("team:")) choice = "team:0";
                    if (choice.startsWith("seat:")) choice = "seat:0";
                    if (choice.startsWith("direction:")) choice = "direction:clockwise";
                    var me = match.game().getRegisteredPlayers().isEmpty() ? null : match.game().getRegisteredPlayers().get(0);
                    boolean priority = prompt.startsWith("Priority:");
                    if (seat == 0 && priority && chosen >= 0 && match.game().getStack().isEmpty()) {
                        int id = chosen;
                        assertTrue(me.getCardsIn(ZoneType.Hand).stream().anyMatch(c -> c.getId() == id), "The chosen card is in hand");
                        return;
                    }
                    if (seat == 0 && priority) {
                        var view = match.view(0);
                        if (view.has("phase") && "MAIN1".equals(view.get("phase").getAsString())) {
                            if (!placed) {
                                var cards = FModel.getMagicDb().getCommonCards();
                                for (String name : List.of("Island", "Swamp", "Mountain", "Island", "Island"))
                                    me.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(cards.getCard(name), me));
                                Card ghost = CardFactory.getCard(cards.getCard(GHOST), me, match.game());
                                match.game().getAction().moveToPlay(ghost, null, null).setSickness(false);
                                placed = true;
                            }
                            choice = options.stream().filter(o -> BRASS.equals(o.label()))
                                    .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                        }
                    } else if (seat == 0 && prompt.contains("Pay Mana Cost:")) {
                        choice = options.stream().filter(o -> o.id().startsWith("card:") && !Boolean.FALSE.equals(o.playable()))
                                .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                    } else if (seat == 0 && decision.trigger() != null) {
                        if (decision.trigger().name().equals(GHOST)) {
                            for (Card c : me.getCardsIn(ZoneType.Graveyard)) milled.add(c.getId());
                            assertEquals(4, milled.size(), "Brass milled four");
                            var offered = new HashSet<Integer>();
                            for (var o : options) if (o.id().startsWith("card:")) offered.add(Integer.parseInt(o.id().substring(5)));
                            assertEquals(milled, offered, "Every milled card is offered");
                            chosen = offered.iterator().next();
                            choice = "card:" + chosen;
                        }
                    } else if (seat == 0 && placed && prompt.toLowerCase().contains("attack")) {
                        var target = options.stream().filter(o -> o.id().startsWith("player:") && o.label().equals("Seat1")).findFirst();
                        var ghost = options.stream().filter(o -> GHOST.equals(o.label())).findFirst();
                        if (target.isPresent() && !targetChosen) { choice = target.get().id(); targetChosen = true; }
                        else if (ghost.isPresent() && !attackerChosen) { choice = ghost.get().id(); attackerChosen = true; }
                    }
                    if (decision.trigger() == null && prompt.contains("discard")) choice = options.stream().filter(o -> o.id().startsWith("card:") && !Boolean.TRUE.equals(o.selected()))
                            .map(DecisionChannel.Option::id).findFirst().orElse(choice);
                    if (seat == 0 && placed) {
                        seen.add(prompt.replace("\n", " ") + " -> " + choice);
                        if (chosen < 0 && prompt.contains("End step")) fail("The Ghost should have asked for a milled card. Saw " + String.join("\n", seen));
                    }
                    var answer = decision.min() > 1 ? options.stream().limit(decision.min()).map(DecisionChannel.Option::id).toList() : List.of(choice);
                    try { channel.submit(new DecisionChannel.Reply(decision.id(), decision.version(), "milled-target-test-" + String.format("%06d", request++), answer)); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            fail("The Ghost should have asked for a milled card. Saw " + seen);
        }
    }
}
