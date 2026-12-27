package rl.play;

import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for long multi-step play chains: OwnBeam multi-ply sequence
 * representation/keys, Landfall/draw pre-land guards, and pre-turn EOT
 * deferral across chained sub-abilities.
 */
class LongPlayChainsTest {

    private static Card dummyCard(int id) {
        return new Card(id, null);
    }

    @Test
    void ownBeamFourStepChainFormatsAndDistinguishesForcedTargets() {
        final OwnBeam.Step s1 = new OwnBeam.Step(101, true, ApiType.Mana, "Dark Ritual", -1, "CAST Dark Ritual");
        final OwnBeam.Step s2 = new OwnBeam.Step(102, true, ApiType.ChangeZone, "Retract", 201, "CAST Retract->Mox Amber");
        final OwnBeam.Step s2Alt = new OwnBeam.Step(102, true, ApiType.ChangeZone, "Retract", 202, "CAST Retract->Sol Ring");
        final OwnBeam.Step s3 = new OwnBeam.Step(201, true, ApiType.PermanentNoncreature, "Mox Amber", -1, "CAST Mox Amber");
        final OwnBeam.Step s4 = new OwnBeam.Step(103, true, ApiType.DealDamage, "Grapeshot", -1, "CAST Grapeshot");

        assertNotEquals(s2.key(), s2Alt.key(), "Same bounce spell with different forcedTargetId must have distinct keys");
        assertNotEquals(s1.key(), s3.key(), "Distinct hosts must have distinct keys");

        final OwnBeam.Seq seq = new OwnBeam.Seq(1, 2, Arrays.asList(s1, s2, s3, s4), 1.75);
        assertEquals(4, seq.steps.size());
        assertEquals(
                "CAST Dark Ritual -> CAST Retract->Mox Amber -> CAST Mox Amber -> CAST Grapeshot",
                seq.describe(),
                "4-step Seq.describe() should render full arrow-delimited chain");
    }

    @Test
    void ownBeamRecordChosenHandlesNullPlayerAndSingleStepSequences() {
        final OwnBeam.Step s1 = new OwnBeam.Step(10, true, ApiType.Draw, "Opt", 42, "CAST Opt");
        final Map<Integer, OwnBeam.Seq> map = new HashMap<>();
        map.put(3, new OwnBeam.Seq(1, 3, Collections.singletonList(s1), 0.5));
        assertEquals(-1, OwnBeam.recordChosen(null, null, 1, null, 3, map),
                "Null player should safely return -1 without throwing");
    }

    @Test
    void landfallAndDigChainGuardDetectsChainedSubAbilities() {
        final Card h = dummyCard(1);

        // Chained spell: Destroy -> Scry (e.g., removal with scry sub-ability)
        final SpellAbility destroyThenScry = new SpellAbility.EmptySa(ApiType.Destroy, h, null);
        destroyThenScry.setSubAbility(new AbilitySub(ApiType.Scry, h, null, null));
        assertTrue(Speed.isDrawDigOrLandfall(destroyThenScry),
                "Spell with chained Scry sub-ability should block blind land-before-cast skipSafe");

        // Chained spell: Ramp (ChangeZone Origin=Library) -> Shuffle
        final SpellAbility librarySearch = new SpellAbility.EmptySa(ApiType.ChangeZone, h, null);
        librarySearch.putParam("Origin", "Library");
        librarySearch.setSubAbility(new AbilitySub(ApiType.Shuffle, h, null, null));
        assertTrue(Speed.isDrawDigOrLandfall(librarySearch),
                "Library search chain should block blind land-before-cast skipSafe");

        // Chained spell: DealDamage -> GainLife (no draw/dig/scry/search/landfall)
        final SpellAbility burnAndGain = new SpellAbility.EmptySa(ApiType.DealDamage, h, null);
        burnAndGain.setSubAbility(new AbilitySub(ApiType.GainLife, h, null, null));
        assertFalse(Speed.isDrawDigOrLandfall(burnAndGain),
                "Damage + GainLife chain should not trigger draw/landfall guard");
    }

    @Test
    void preTurnEotDeferralHandlesChainedSubAbilitiesAndZeroManaAbilities() {
        final Card h = dummyCard(2);

        // Pure multi-step value chain: Scry -> Draw (Opt / Preordain / Consider)
        final SpellAbility scryThenDraw = new SpellAbility.EmptySa(ApiType.Scry, h, null);
        scryThenDraw.setSubAbility(new AbilitySub(ApiType.Draw, h, null, null));
        assertTrue(Tab.isPreTurnEotDeferrable(scryThenDraw),
                "Untargeted Scry -> Draw chain should defer on non-final opponent EOT");

        // Mixed interaction + value chain: Destroy -> Draw (must NOT defer!)
        final SpellAbility destroyThenDraw = new SpellAbility.EmptySa(ApiType.Destroy, h, null);
        destroyThenDraw.setSubAbility(new AbilitySub(ApiType.Draw, h, null, null));
        assertFalse(Tab.isPreTurnEotDeferrable(destroyThenDraw),
                "Chain containing Destroy must NOT defer on non-final opponent EOT");

        // Mixed value + interaction chain: Draw -> DealDamage (must NOT defer!)
        final SpellAbility drawThenBurn = new SpellAbility.EmptySa(ApiType.Draw, h, null);
        drawThenBurn.setSubAbility(new AbilitySub(ApiType.DealDamage, h, null, null));
        assertFalse(Tab.isPreTurnEotDeferrable(drawThenBurn),
                "Chain containing DealDamage must NOT defer on non-final opponent EOT");

        // 0-mana activated fetchland ({T}, Sac: Search Library) must NOT defer on earlier opp EOT
        final SpellAbility zeroManaFetch = new SpellAbility.EmptySa(ApiType.ChangeZone, h, null) {
            @Override
            public boolean isActivatedAbility() { return true; }
        };
        zeroManaFetch.putParam("Origin", "Library");
        zeroManaFetch.setPayCosts(new Cost("T Sac<1/CARDNAME>", true));
        assertFalse(Tab.isPreTurnEotDeferrable(zeroManaFetch),
                "0-mana activated fetchland does not tie up mana and must NOT defer");
    }

    @Test
    void hasCastableLandfallSafelyHandlesNullAndEmptyDecisions() {
        assertFalse(Tab.hasCastableLandfall(null, null, true));
        final Decision d = new Decision("PRIORITY");
        d.opts.add(new Decision.Opt("pass", "PASS", "", "", null, null));
        assertFalse(Tab.hasCastableLandfall(d, new String[1], true));
    }

    @Test
    void chooseLookDetectsSacrificePromptsAndHandlesNullSafely() {
        assertTrue(ChooseLook.isSacrificePrompt("Choose a creature to sacrifice", null));
        final SpellAbility sacSa = new SpellAbility.EmptySa(ApiType.Sacrifice, dummyCard(3), null);
        assertTrue(ChooseLook.isSacrificePrompt("Select a permanent", sacSa));
        final SpellAbility drawSa = new SpellAbility.EmptySa(ApiType.Draw, dummyCard(4), null);
        assertFalse(ChooseLook.isSacrificePrompt("Choose a card to reveal", drawSa));
        assertNull(ChooseLook.pickLeastCostlyLoss(null, Collections.emptyList(), true));
    }
}
