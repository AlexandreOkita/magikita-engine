// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What the Auto button taps: Signets before lands, filter lands and Signets in a chain, and the colors the hand needs left alone. */
class AutoPayTest {
    @Test @Timeout(120) void aSignetIsSpentBeforeASecondLand() throws Exception {
        var tapped = tapped("Mind Stone", List.of(), "Island", "Swamp", "Swamp", "Dimir Signet");
        assertEquals(2, tapped.size(), tapped.toString());
        assertTrue(tapped.contains("Dimir Signet"), tapped.toString());
    }
    @Test @Timeout(120) void theColorTheHandNeedsStaysOpen() throws Exception {
        assertEquals(List.of("Plains", "Swamp"), tapped("Mind Stone", List.of("Opt"), "Island", "Plains", "Swamp"));
        assertEquals(List.of("Island", "Swamp"), tapped("Mind Stone", List.of("Swords to Plowshares"), "Island", "Plains", "Swamp"));
    }
    @Test @Timeout(120) void aSignetStaysWhenOnlyItsColorsCastTheNextSpell() throws Exception {
        // Plains and Plains pay Mind Stone, so Mountain and Signet still make the {U}{B} of Baleful Strix.
        assertEquals(List.of("Plains", "Plains"), tapped("Mind Stone", List.of("Baleful Strix"), "Mountain", "Plains", "Plains", "Dimir Signet"));
    }
    @Test @Timeout(120) void aLandOfEveryColorIsKeptOverABasic() throws Exception {
        assertEquals(List.of("Island"), tapped("Sol Ring", List.of("Shock"), "Command Tower", "Island"));
    }
    @Test @Timeout(120) void aFilterLandIsPaidByAnotherLand() throws Exception {
        assertEquals(List.of("Skycloud Expanse", "Wastes"), tapped("Deputy of Acquittals", List.of(), "Wastes", "Skycloud Expanse"));
    }
    @Test @Timeout(120) void aSignetStartsAFilterLand() throws Exception {
        // Wastes pays the Signet, its {U} pays Cascade Bluffs, and {B}{R}{R} is there.
        assertEquals(List.of("Cascade Bluffs", "Dimir Signet", "Wastes"), tapped("Lightning Skelemental", List.of(), "Wastes", "Cascade Bluffs", "Dimir Signet"));
    }
    @Test @Timeout(120) void solRingPaysForTwoSignets() throws Exception {
        assertEquals(List.of("Azorius Signet", "Dimir Signet", "Sol Ring"), tapped("Architects of Will", List.of("Shock"), "Mountain", "Sol Ring", "Azorius Signet", "Dimir Signet"));
    }
    @Test @Timeout(120) void solRingPaysASignetAndTheRest() throws Exception {
        assertEquals(List.of("Azorius Signet", "Sol Ring"), tapped("Soulherder", List.of("Shock"), "Mountain", "Sol Ring", "Azorius Signet", "Dimir Signet"));
    }
    @Test @Timeout(120) void aTreasureOrLifeIsTheLastResort() throws Exception {
        assertEquals(List.of("Island", "Swamp"), tapped("Mind Stone", List.of(), "Lotus Petal", "Mana Confluence", "Island", "Swamp"));
    }
    @Test @Timeout(120) void aFullTableIsStillQuick() throws Exception {
        var tapped = tapped("Soulherder", List.of("Counterspell", "Swords to Plowshares", "Baleful Strix", "Shock", "Lightning Skelemental"),
            "Island", "Plains", "Swamp", "Mountain", "Forest", "Command Tower", "Watery Grave", "Shivan Reef", "City of Brass", "Cascade Bluffs", "Skycloud Expanse", "Dimir Signet", "Azorius Signet", "Sol Ring", "Gilded Lotus", "Mana Confluence");
        assertFalse(tapped.isEmpty());
        assertFalse(tapped.contains("City of Brass") || tapped.contains("Mana Confluence"), tapped.toString());
    }

    /** Puts the sources on the table and the cards in hand, casts the spell in the main phase and presses Auto. */
    private static List<String> tapped(String spell, List<String> hand, String... sources) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Wastes", 99));
        var seats = List.of(new MatchSession.Seat("Seat0", false, deck, List.of("Niv-Mizzet, Parun")), new MatchSession.Seat("Seat1", false, deck, List.of("Niv-Mizzet, Parun")));
        int requests = 0;
        boolean set = false, cast = false, paid = false;
        var asked = new ArrayList<String>();
        var placed = new ArrayList<Card>();
        List<Integer> named = null;
        var log = new ArrayDeque<String>();
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 25000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 2; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0) {
                        var me = new ArrayList<>(match.game().getRegisteredPlayers()).get(0);
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        if (paid && !decision.prompt().contains("Pay Mana")) {
                            assertTrue(me.getManaPool().isEmpty(), "Nothing floats: " + me.getManaPool().totalMana());
                            assertEquals(new TreeSet<>(named), new TreeSet<>(placed.stream().filter(Card::isTapped).map(Card::getId).toList()), "Auto taps the cards it named");
                            return placed.stream().filter(Card::isTapped).map(Card::getName).sorted().toList();
                        }
                        if (paid) { asked.add(decision.prompt().replace('\n', ' ')); assertTrue(asked.size() < 5, "Auto did not finish paying: " + asked); }
                        if (priority && !set && view.get("activeSeat").getAsInt() == 1) {
                            var cards = forge.model.FModel.getMagicDb().getCommonCards();
                            for (String name : sources) { var card = Card.fromPaperCard(cards.getCard(name), me); me.getZone(ZoneType.Battlefield).add(card); placed.add(card); }
                            var held = new ArrayList<>(hand); held.add(spell);
                            for (String name : held) me.getZone(ZoneType.Hand).add(Card.fromPaperCard(cards.getCard(name), me));
                            set = true;
                        } else if (priority && set && !cast) {
                            var option = decision.options().stream().filter(o -> o.label().equals(spell) && "cast spell".equals(o.hint())).findFirst();
                            if (String.valueOf(view.get("phase")).contains("MAIN") && option.isPresent()) { choice = option.get().id(); cast = true; }
                        } else if (cast && !paid && decision.prompt().contains("Pay Mana")) {
                            assertTrue(decision.options().stream().anyMatch(o -> o.id().equals("ok")), "Auto is offered: " + decision.options());
                            named = decision.options().stream().filter(o -> o.id().equals("ok")).findFirst().orElseThrow().taps();
                            paid = true;
                        }
                    }
                    if (log.size() > 12) log.removeFirst();
                    log.add(index + " " + decision.prompt().replace('\n', ' ') + " -> " + choice);
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
        }
        return fail("Auto was never pressed: set " + set + ", cast " + cast + ", paid " + paid + ", last asked " + log);
    }
}
