package deckbench.bridge;

import forge.game.phase.PhaseType;
import java.util.Set;

/**
 * For tests that play their cards at the first main phase they are asked in: no seat is asked at another player's Main 1,
 * where the stop is on by default, so that phase is always the seat's own turn, with its land to play.
 */
final class OwnMains {
    private OwnMains() {}
    static void only(MatchSession match, int seats) {
        for (int seat = 0; seat < seats; seat++) match.setStops(seat, new MatchSession.Stops(
            Set.of(PhaseType.MAIN1, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.MAIN2),
            Set.of(PhaseType.COMBAT_BEGIN, PhaseType.COMBAT_DECLARE_ATTACKERS, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.END_OF_TURN)));
    }
}
