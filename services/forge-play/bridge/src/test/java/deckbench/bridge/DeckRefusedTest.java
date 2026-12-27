// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A list with cards this Forge build lacks is refused with its seat and every missing name, not a bare "invalid". */
class DeckRefusedTest {
    @Test void namesTheSeatAndEveryMissingCard() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var good = List.of(new MatchSession.CardEntry("Plains", 99));
        var bad = List.of(new MatchSession.CardEntry("Plains", 97), new MatchSession.CardEntry("Not A Card Anywhere", 1), new MatchSession.CardEntry("Another Missing Card", 1));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, i == 2 ? bad : good, List.of("Isamaru, Hound of Konda")));
        var refused = assertThrows(DeckRefused.class, () -> new MatchSession(seats));
        assertEquals(2, refused.seat);
        assertEquals(List.of("Not A Card Anywhere", "Another Missing Card"), refused.cards);
    }
}
