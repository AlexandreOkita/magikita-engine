// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Proliferate opens with the team's permanents picked, and nothing but its button confirms it. */
class ProliferateTest {
    private static Card put(MatchSession match, Player player, String name, CounterEnumType counter) {
        var card = Card.fromPaperCard(forge.model.FModel.getMagicDb().getCommonCards().getCard(name), player);
        player.getZone(ZoneType.Hand).add(card);
        card = match.game().getAction().moveToPlay(card, null, null);
        if (counter != null) card.setCounters(counter, 1);
        return card;
    }
    private static Set<String> picked(DecisionChannel.Decision decision) {
        var ids = new TreeSet<String>();
        for (var option : decision.options()) if (Boolean.TRUE.equals(option.selected())) ids.add(option.id());
        return ids;
    }
    private static String second(DecisionChannel.Decision decision) {
        return decision.options().stream().filter(o -> o.id().equals("cancel")).map(DecisionChannel.Option::label).findFirst().orElse(null);
    }
    @Test @Timeout(120) void opensWithTheTeamPicked() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0, asked = 0;
            Card grown = null, stunned = null, allys = null, foes = null;
            Player foe = null;
            Set<String> usual = null, everything = null;
            var seen = new ArrayList<String>();
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt(), first = decision.options().get(0).id();
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    if (seen.size() < 80) seen.add(seat + " " + phase + ": " + prompt.substring(0, Math.min(90, prompt.length())).replace("\n", " "));
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : first;
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    var players = new ArrayList<>(match.game().getRegisteredPlayers());
                    // The engine is parked on this decision, so the board can be set up without racing it.
                    if (grown == null && seat == 0 && phase.equals("MAIN1") && prompt.startsWith("Priority:")) {
                        var me = players.get(0);
                        foe = players.stream().filter(p -> p.isOpponentOf(me)).findFirst().orElseThrow();
                        var ally = players.stream().filter(p -> p != me && !p.isOpponentOf(me)).findFirst().orElseThrow();
                        grown = put(match, me, "Grizzly Bears", CounterEnumType.P1P1);
                        stunned = put(match, me, "Runeclaw Bear", CounterEnumType.STUN);
                        allys = put(match, ally, "Grizzly Bears", CounterEnumType.P1P1);
                        foes = put(match, foe, "Grizzly Bears", CounterEnumType.P1P1);
                        foe.setCounters(CounterEnumType.POISON, 1);
                        var ability = put(match, me, "Karn's Bastion", null).getSpellAbilities().stream().filter(sa -> sa.getApi() == ApiType.Proliferate).findFirst().orElseThrow();
                        ability.setActivatingPlayer(me);
                        match.game().getStack().add(ability);
                    }
                    else if (prompt.contains("for proliferate")) {
                        // The words lib/play/proliferate.ts knows the question by.
                        assertTrue(prompt.contains("permanents and/or players for proliferate"), prompt);
                        assertEquals(0, seat);
                        switch (asked++) {
                            case 0 -> {
                                usual = new TreeSet<>(List.of("card:" + grown.getId(), "card:" + allys.getId()));
                                assertEquals(usual, picked(decision), "Only the team's permanents with a helpful counter start picked");
                                assertEquals("Clear", second(decision));
                                choice = "cancel";
                            }
                            case 1 -> { assertEquals(Set.of(), picked(decision)); assertEquals("Pick my team", second(decision)); choice = "cancel"; }
                            case 2 -> { assertEquals(usual, picked(decision)); choice = "player:" + foe.getId(); }
                            case 3 -> {
                                everything = new TreeSet<>(usual); everything.add("player:" + foe.getId());
                                assertEquals(everything, picked(decision), "A picked player is marked too");
                                choice = "card:" + stunned.getId();
                            }
                            case 4 -> choice = "card:" + foes.getId();
                            case 5 -> { assertEquals(5, picked(decision).size(), "Picking the last one does not confirm by itself"); choice = "card:" + foes.getId(); }
                            case 6 -> choice = "card:" + stunned.getId();
                            default -> { assertEquals(everything, picked(decision)); choice = "ok"; }
                        }
                    }
                    else if (asked > 7) {
                        assertEquals(List.of(2, 1, 2, 1), List.of(grown.getCounters(CounterEnumType.P1P1), stunned.getCounters(CounterEnumType.STUN), allys.getCounters(CounterEnumType.P1P1), foes.getCounters(CounterEnumType.P1P1)));
                        assertEquals(2, foe.getPoisonCounters());
                        return;
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("The proliferate was not answered (asked " + asked + "): " + seen);
        }
    }
}
