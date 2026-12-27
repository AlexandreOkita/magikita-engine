// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Auto-pass and convoke: a spell castable only by tapping creatures does not stop the table (HumanGui.onlyByTapping). */
class AutoPassTest {
    @Test @Timeout(120) void aConvokeSpellTheManaAloneCannotCastDoesNotStopTheTable() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String phase = view.has("phase") && !view.get("phase").isJsonNull() ? view.get("phase").getAsString() : "";
                    if (seat == 0 && decision.prompt().startsWith("Priority:") && phase.equals("MAIN1")) { check(new ArrayList<>(match.game().getRegisteredPlayers()).get(0)); return; }
                    var first = decision.options().get(0).id();
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : first;
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(10);
            }
            fail("Seat 0 never reached its main phase");
        }
    }
    private static void check(forge.game.player.Player me) {
        // Meeting of Minds costs {3}{U}. Four Plains are four mana but no blue: only the Merfolk can pay that.
        for (int i = 0; i < 4; i++) put(me, "Plains", ZoneType.Battlefield);
        put(me, "Merfolk of the Pearl Trident", ZoneType.Battlefield).setSickness(false);
        int meeting = put(me, "Meeting of Minds", ZoneType.Hand).getId(), lions = put(me, "Savannah Lions", ZoneType.Hand).getId();
        var offered = new HashSet<Integer>();
        for (var card : forge.ai.AvailableActions.collectActionable(me, 5000)) offered.add(card.getId());
        assertTrue(offered.contains(meeting), "Forge offers it, with the Merfolk tapped for blue");
        assertEquals(Set.of(meeting), HumanGui.onlyByTapping(me, Set.of(meeting, lions)), "It needs the Merfolk; the Lions need only a Plains");
        // With an Island the mana alone casts it, so the table stops as for any instant.
        put(me, "Island", ZoneType.Battlefield);
        assertEquals(Set.of(), HumanGui.onlyByTapping(me, Set.of(meeting, lions)));
        // Asking left nothing tapped.
        assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped));
    }
    private static Card put(forge.game.player.Player me, String name, ZoneType zone) {
        var card = Card.fromPaperCard(forge.model.FModel.getMagicDb().getCommonCards().getCard(name), me);
        me.getZone(zone).add(card);
        return card;
    }
}
