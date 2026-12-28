package rl.play;

import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.spellability.SpellAbility;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for switch-gated fixes from the 328-game pilot review:
 * KeepCmd risk-adjusted EV, self-sac fetchland tie-breaking, lethal guard, and FFA leader targeting.
 */
class PilotFixesTest {

    @Test
    void keepCmdRiskMultiplierIsPositive() {
        assertTrue(KeepCmd.RISK_K > 0.0 && KeepCmd.RISK_K <= 1.0, "KeepCmd.RISK_K should be in (0, 1]");
        assertEquals(0.0, Tab.blockThreatDelta(null, null, null, null), 1e-9);
    }

    @Test
    void onlyReplaySkipsTheUnrelatedOpeningHand() {
        assertTrue(new PosLab.LabTable(0, null, true).keepHand(() -> fail("placeholder hand reached the policy")));
        assertFalse(new PosLab.LabTable(0, null, false).keepHand(() -> false));
    }

    @Test
    void commanderMulliganReturnsTheControllerOptionIndex() {
        final Next.Answer mull = Tab.commanderMulligan(new Next.Answer(), 1.367, 6.994);
        assertEquals("MULLIGAN", mull.kind);
        assertEquals(1, mull.index);
        final Next.Answer keep = Tab.commanderMulligan(new Next.Answer(), 6.994, 6.994);
        assertEquals("KEEP", keep.kind);
        assertEquals(0, keep.index);
    }

    @Test
    void selfSacLandCostExcludesPaidOrNonLandAbilities() {
        final Card land = new Card(1, null);
        land.getCurrentState().setType(forge.card.CardType.parse("Land", false));
        final SpellAbility freeFetch = new SpellAbility.EmptySa(ApiType.ChangeZone, land, null) {
            @Override
            public boolean isActivatedAbility() { return true; }
        };
        freeFetch.putParam("Origin", "Library");
        freeFetch.putParam("Destination", "Battlefield");
        freeFetch.putParam("ChangeType", "Land.Basic");
        freeFetch.setPayCosts(new Cost("T Sac<1/CARDNAME>", true));
        assertTrue(Tab.selfSacLandCost(freeFetch, 40), "Free {T}, Sac basic land fetch (Evolving Wilds / Escape Tunnel) should match");

        freeFetch.setPayCosts(new Cost("T PayLife<1> Sac<1/CARDNAME>", true));
        assertTrue(Tab.selfSacLandCost(freeFetch, 2));
        assertFalse(Tab.selfSacLandCost(freeFetch, 1));
        freeFetch.setPayCosts(new Cost("T Sac<1/Land>", true));
        assertFalse(Tab.selfSacLandCost(freeFetch, 40));

        final SpellAbility paidFetch = new SpellAbility.EmptySa(ApiType.ChangeZone, land, null) {
            @Override
            public boolean isActivatedAbility() { return true; }
        };
        paidFetch.putParam("Origin", "Library");
        paidFetch.putParam("Destination", "Battlefield");
        paidFetch.putParam("ChangeType", "Land.Basic");
        paidFetch.setPayCosts(new Cost("2 T Sac<1/CARDNAME>", true));
        assertFalse(Tab.selfSacLandCost(paidFetch, 40), "Paid {2}, {T}, Sac fetch (Myriad Landscape) should not match free fetch tie-break");

        final Card nonLand = new Card(2, null);
        nonLand.getCurrentState().setType(forge.card.CardType.parse("Creature", false));
        final SpellAbility creatureFetch = new SpellAbility.EmptySa(ApiType.ChangeZone, nonLand, null) {
            @Override
            public boolean isActivatedAbility() { return true; }
        };
        creatureFetch.putParam("Origin", "Library");
        creatureFetch.putParam("Destination", "Battlefield");
        creatureFetch.putParam("ChangeType", "Land.Basic");
        creatureFetch.setPayCosts(new Cost("T Sac<1/CARDNAME>", true));
        assertFalse(Tab.selfSacLandCost(creatureFetch, 40), "Non-land sacrifice (Sakura-Tribe Elder) should not match land fetch");
    }
}
