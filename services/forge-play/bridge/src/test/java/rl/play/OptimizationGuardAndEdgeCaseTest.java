package rl.play;

import forge.game.ability.ApiType;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression & optimization-guard unit tests covering TURNPASS staging,
 * Pod.api Animate classification, NoopEot deferral detection, OwnBeam step
 * disambiguation and root forced-target retention, zeroAmountPaidTrigger guards,
 * and DeltaRanker auto-resolution.
 */
class OptimizationGuardAndEdgeCaseTest {

    @BeforeAll
    static void initForgeLocalizer() {
        final String assets = System.getProperty("forge.assets");
        final String langDir = assets != null && !assets.isEmpty()
                ? (assets.endsWith("/") || assets.endsWith("\\") ? assets : assets + "/") + "res/languages/"
                : "";
        forge.util.Localizer.getInstance().initialize("en-US", langDir);
    }

    @Test
    void turnpassStageKeepsMain1AndMain2DistinctWhenNoAttackers() {
        final String m1 = Reuse.tpStage(PhaseType.MAIN1, true, false, false);
        final String m2 = Reuse.tpStage(PhaseType.MAIN2, true, false, false);
        assertNotEquals(m1, m2, "MAIN1 and MAIN2 must never share a TURNPASS stage");
        assertEquals("main1", m1);
        assertEquals("main2", m2);

        // Preceding opponent's END_OF_TURN stays distinct from idle opponent steps
        assertEquals("eot_next", Reuse.tpStage(PhaseType.END_OF_TURN, false, false, true));
        assertEquals("other_idle", Reuse.tpStage(PhaseType.MAIN1, false, false, false));

        // Own UPKEEP/DRAW stay distinct from MAIN1/MAIN2
        assertEquals("pre", Reuse.tpStage(PhaseType.UPKEEP, true, false, false));
        assertEquals("pre", Reuse.tpStage(PhaseType.DRAW, true, false, false));
    }

    @Test
    void podApiClassifiesAbilityGrantingAnimateAsHelpAndTransformCursesAsUnknownOrHarm() {
        // Banishing Knack / Retraction Helix: Animate granting Abilities$ without overwriting P/T or stripping abilities
        final SpellAbility grantAbil = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        grantAbil.putParam("Abilities", "ABChangeZone");
        assertEquals(Pod.HELP, Pod.api(grantAbil), "Animate granting an activated ability must be HELP");

        // Animate granting Keywords$ (e.g. Flying) without P/T overwrite
        final SpellAbility grantKw = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        grantKw.putParam("Keywords", "Flying");
        assertEquals(Pod.HELP, Pod.api(grantKw));

        // Animate granting Triggers$ without P/T overwrite
        final SpellAbility grantTrig = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        grantTrig.putParam("Triggers", "TrigDraw");
        assertEquals(Pod.HELP, Pod.api(grantTrig));

        // Turn to Frog / Ovinize: strips abilities or overwrites Power/Toughness -> must NOT be HELP
        final SpellAbility frog = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        frog.putParam("Abilities", "ABDummy");
        frog.putParam("RemoveAllAbilities", "True");
        frog.putParam("Power", "1");
        frog.putParam("Toughness", "1");
        assertEquals(Pod.UNKNOWN, Pod.api(frog), "Animate with RemoveAllAbilities/P/T overwrite must not be HELP");

        // Animate granting Defender / can't -> HARM
        final SpellAbility defender = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        defender.putParam("Keywords", "Defender");
        assertEquals(Pod.HARM, Pod.api(defender));

        // Curse Animate -> HARM
        final SpellAbility curse = new SpellAbility.EmptySa(ApiType.Animate, null, null);
        curse.putParam("IsCurse", "True");
        curse.putParam("Abilities", "ABDummy");
        assertEquals(Pod.HARM, Pod.api(curse));
    }

    @Test
    void noopEotPassUsedHostDetectsWhenPassAlsoActivatedOrCastHost() {
        final NoopEot.T root = new NoopEot.T();
        final NoopEot.T pass = new NoopEot.T();
        root.hand.add(new HashSet<>(Arrays.asList(10, 20)));
        pass.hand.add(new HashSet<>(Collections.singletonList(20))); // card 10 was cast in PASS

        // Battlefield permanent 100 tapped in PASS (e.g. Lux Cannon activated during PASS rollout)
        root.bf.put(100, "0|Lux Cannon k{} kw0");
        root.tapped.put(100, false);
        pass.bf.put(100, "0|Lux Cannon k{CHARGE=1} kw0");
        pass.tapped.put(100, true);

        // Battlefield permanent 101 completely unchanged in PASS
        root.bf.put(101, "0|Homeward Path k{} kw0");
        root.tapped.put(101, false);
        pass.bf.put(101, "0|Homeward Path k{} kw0");
        pass.tapped.put(101, false);

        // Battlefield permanent 102 sacrificed in PASS (e.g. Terramorphic Expanse)
        root.bf.put(102, "0|Terramorphic Expanse k{} kw0");
        root.tapped.put(102, false);

        assertTrue(NoopEot.passUsedHost(root, pass, 100, 0), "Tapped/counter-changed host in PASS must return true");
        assertFalse(NoopEot.passUsedHost(root, pass, 101, 0), "Unchanged host in PASS must return false");
        assertTrue(NoopEot.passUsedHost(root, pass, 102, 0), "Sacrificed/left-bf host in PASS must return true");
        assertTrue(NoopEot.passUsedHost(root, pass, 10, 0), "Hand card cast in PASS must return true");
        assertFalse(NoopEot.passUsedHost(root, pass, 20, 0), "Hand card still in hand in PASS must return false");
        assertFalse(NoopEot.passUsedHost(null, pass, 100, 0));
        assertFalse(NoopEot.passUsedHost(root, null, 100, 0));
        assertFalse(NoopEot.passUsedHost(root, pass, -1, 0));
    }

    @Test
    void ownBeamStepDisambiguatesMultiAbilityHostsAndRetainsRootForcedTarget() {
        // Two activated abilities on the same host with the same ApiType but different descriptions must have distinct keys
        final OwnBeam.Step s1 = new OwnBeam.Step(42, false, ApiType.PutCounter, "+1: Put a loyalty counter", -1, "PW[+1]");
        final OwnBeam.Step s2 = new OwnBeam.Step(42, false, ApiType.PutCounter, "-2: Put two +1/+1 counters", -1, "PW[-2]");
        assertNotEquals(s1.key(), s2.key(), "Multi-ability hosts with same ApiType must have distinct Step keys");

        // Same ability with different forced targets must also have distinct keys
        final OwnBeam.Step b1 = new OwnBeam.Step(77, false, ApiType.ChangeZone, "Return target nonland permanent", -1, "Bounce");
        final OwnBeam.Step b2 = new OwnBeam.Step(77, false, ApiType.ChangeZone, "Return target nonland permanent", 99, "Bounce->Mox Amber");
        assertNotEquals(b1.key(), b2.key(), "Self-bounce step must be distinct from untargeted bounce step");

        // recordChosen handles null player safely
        assertEquals(-1, OwnBeam.recordChosen(null, null, 1, PhaseType.MAIN1, 1, null));
        assertNull(OwnBeam.takeForcedTarget(null, null));

        // Seq.describe formats multi-step chain cleanly
        final OwnBeam.Seq seq = new OwnBeam.Seq(0, 1, Arrays.asList(b2, s1), 1.5);
        assertEquals("Bounce->Mox Amber -> PW[+1]", seq.describe());
    }

    private static forge.game.card.Card dummyCard() {
        return new forge.game.card.Card(1, null);
    }

    @Test
    void zeroAmountPaidTriggerDoesNotDeclineXCostOrOpponentUnlessPayer() {
        final forge.game.card.Card h = dummyCard();
        // Paid trigger with X mana cost (e.g. Well of Lost Dreams / Numa): must NEVER be auto-declined
        final SpellAbility xDraw = new SpellAbility.EmptySa(ApiType.Draw, h, null);
        xDraw.putParam("NumCards", "X");
        xDraw.setPayCosts(new Cost("X", true));
        final WrappedAbility wX = new WrappedAbility(null, xDraw, null);
        assertFalse(OurAi.zeroAmountPaidTrigger(wX), "X-cost paid trigger must not be declined as zero-amount");

        // Trigger referencing xPaid/TimesPaid directly in param: must NEVER be auto-declined
        final SpellAbility timesPaid = new SpellAbility.EmptySa(ApiType.Token, h, null);
        timesPaid.putParam("TokenAmount", "Count$xPaid");
        timesPaid.setPayCosts(new Cost("1", true));
        final WrappedAbility wTp = new WrappedAbility(null, timesPaid, null);
        assertFalse(OurAi.zeroAmountPaidTrigger(wTp), "xPaid trigger must not be declined as zero-amount");

        // Opponent UnlessPayer with 0 amount is not our cost: must return false
        final SpellAbility oppTax = new SpellAbility.EmptySa(ApiType.Draw, h, null);
        oppTax.putParam("NumCards", "0");
        oppTax.putParam("UnlessCost", "2");
        oppTax.putParam("UnlessPayer", "Opponent");
        final WrappedAbility wOpp = new WrappedAbility(null, oppTax, null);
        assertFalse(OurAi.zeroAmountPaidTrigger(wOpp), "Opponent UnlessPayer must not be treated as our paid cost");

        // Concrete paid trigger with literal 0 amount (no X, our cost): MUST be declined
        final SpellAbility zeroPaid = new SpellAbility.EmptySa(ApiType.Token, h, null);
        zeroPaid.putParam("TokenAmount", "0");
        zeroPaid.setPayCosts(new Cost("PayLife<4>", true));
        final WrappedAbility wZero = new WrappedAbility(null, zeroPaid, null);
        assertTrue(OurAi.zeroAmountPaidTrigger(wZero), "Paid trigger with calculated amount 0 must be declined");

        // Free trigger (no cost) with 0 amount: not a paid trigger -> false
        final SpellAbility freeZero = new SpellAbility.EmptySa(ApiType.Token, h, null);
        freeZero.putParam("TokenAmount", "0");
        final WrappedAbility wFree = new WrappedAbility(null, freeZero, null);
        assertFalse(OurAi.zeroAmountPaidTrigger(wFree), "Free trigger must not be flagged as zeroAmountPaidTrigger");
    }

    @Test
    void deltaRankerActiveLoadsAutomatically() {
        assertNotNull(DeltaRanker.ACTIVE, "DeltaRanker.ACTIVE should load automatically from bridge or repo root");
        assertTrue(DeltaRanker.ACTIVE.hasOptionWeight("is_cmd_to_command_zone"));
        assertTrue(DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect"));
        assertTrue(DeltaRanker.ACTIVE.hasOptionWeight("opt_counters_opp_cmc"));
    }

    @Test
    void ownBeamConfigDefaultsStayBroadForAccuracy() {
        assertTrue(OwnBeam.MAX_DEPTH >= 4, "OwnBeam depth should stay >= 4 for multi-step combos");
        assertTrue(OwnBeam.WIDTH >= 4, "OwnBeam width should stay >= 4");
        assertTrue(OwnBeam.BRANCH >= 5, "OwnBeam branch factor should stay >= 5");
        assertTrue(OwnBeam.EVAL_TOP >= 3, "OwnBeam full-rollout top-K should stay >= 3");
    }

    @Test
    void noopEotDoesNotExemptCombatTricksOnOppEmptyMainButExemptsMultiTurn() {
        final SpellAbility pump = new SpellAbility.EmptySa(ApiType.Pump, null, null);
        pump.putParam("KW", "Flying");
        assertNull(NoopEot.exempt(pump, true), "Same-turn combat trick on opp non-combat empty stack is not exempt");

        final SpellAbility perm = new SpellAbility.EmptySa(ApiType.Effect, null, null);
        perm.putParam("Duration", "Permanent");
        assertNotNull(NoopEot.exempt(perm, true), "Permanent-duration effect must stay exempt");
    }

    @Test
    void chainWithSubAbilityStillChecksHelpfulAndZeroAmountSafely() {
        final forge.game.card.Card h = dummyCard();
        // LoseLife (our cost) -> Token (0 tokens) must be caught as zeroAmountPaidTrigger
        final AbilitySub tokSub = new AbilitySub(ApiType.Token, h, null, null);
        tokSub.putParam("TokenAmount", "0");
        final SpellAbility loseLife = new SpellAbility.EmptySa(ApiType.LoseLife, h, null);
        loseLife.putParam("Defined", "You");
        loseLife.putParam("LifeAmount", "4");
        loseLife.setSubAbility(tokSub);
        final WrappedAbility w = new WrappedAbility(null, loseLife, null);
        assertTrue(OurAi.zeroAmountPaidTrigger(w), "LoseLife(You) -> Token(0) chain must be declined");
    }

    @Test
    void spellImprintRankingPrefersRemovalAndCantripsOverCountersAndRituals() {
        final forge.game.card.Card h = dummyCard();
        final AbilitySub exileSub = new AbilitySub(ApiType.Animate, h, null, null);
        exileSub.putParam("ImprintCards", "Remembered");
        final SpellAbility trig = new SpellAbility.EmptySa(ApiType.ChangeZone, h, null);
        trig.putParam("ValidTgts", "Instant.cmcEQ1+YouOwn,Sorcery.cmcEQ1+YouOwn");
        trig.putParam("Origin", "Graveyard");
        trig.putParam("Destination", "Exile");
        trig.putParam("RememberChanged", "True");
        trig.setSubAbility(exileSub);
        assertTrue(RlController.isSpellImprintOrCopy(trig), "Spell-carrier GY exile+imprint trigger must be detected");

        final SpellAbility exSa = new SpellAbility.EmptySa(ApiType.ChangeZone, h, null);
        exSa.putParam("Origin", "Battlefield");
        exSa.putParam("Destination", "Exile");

        final SpellAbility drawSa = new SpellAbility.EmptySa(ApiType.Draw, h, null);
        final SpellAbility ritualSa = new SpellAbility.EmptySa(ApiType.Mana, h, null);
        final SpellAbility counterSa = new SpellAbility.EmptySa(ApiType.Counter, h, null);

        final int sRm = RlController.proactiveSpellScore(exSa);
        final int sDraw = RlController.proactiveSpellScore(drawSa);
        final int sRitual = RlController.proactiveSpellScore(ritualSa);
        final int sCounter = RlController.proactiveSpellScore(counterSa);
        assertTrue(sRm > sDraw, "Removal (" + sRm + ") should outrank cantrip (" + sDraw + ")");
        assertTrue(sDraw > sRitual, "Cantrip (" + sDraw + ") should outrank ritual (" + sRitual + ")");
        assertTrue(sRitual > sCounter, "Ritual (" + sRitual + ") should outrank dead counterspell (" + sCounter + ")");
    }

    @Test
    void multiPartDefensiveIndestructibleChainIsDeferredOutsideCombat() {
        final forge.game.card.Card h = dummyCard();
        // Flare-style chain: PumpAll (Indestructible & Hexproof) -> Effect (CantChangeLife)
        final AbilitySub effSub = new AbilitySub(ApiType.Effect, h, null, null);
        effSub.putParam("StaticAbilities", "CantChangeLife");
        final SpellAbility pumpAll = new SpellAbility.EmptySa(ApiType.PumpAll, h, null);
        pumpAll.putParam("KW", "Indestructible & Hexproof");
        pumpAll.setSubAbility(effSub);
        assertTrue(Tab.indestructibleOrRegenOnly(pumpAll), "Purely defensive Indestructible+Hexproof+CantChangeLife chain should defer outside combat");

        // Adding a non-defensive sub-ability (Draw) must NOT be deferred
        final AbilitySub drawSub = new AbilitySub(ApiType.Draw, h, null, null);
        effSub.setSubAbility(drawSub);
        assertFalse(Tab.indestructibleOrRegenOnly(pumpAll), "Defensive chain with Draw subability must NOT be deferred");
    }

    @Test
    void keepCmdModelLoadsAndRanksLandCountsSanely() {
        final java.nio.file.Path p = TabAgent.modelPath("data/models/mulligan_cmd_value.txt");
        assertTrue(java.nio.file.Files.exists(p), "mulligan_cmd_value.txt should exist");
        final Trees m = Trees.get(p.toString()).require(KeepCmd.NAMES);
        // Synthetic 7-card hands on a 36-land 3-color Commander deck: 0 lands vs 1 land vs 3 lands
        final float[] x0 = new float[]{7, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.25f, 0.08f, 0.02f, 3, 0, 3, 3, 0, 0, 0, 0, 0, 7, 3, 2.5f, 1, 0.1f, 7, 36, 0.36f, 2.8f};
        final float[] x1 = new float[]{7, 1, 1, 1, 0, 1, 0, 0, 0, 0, 1, 0.72f, 0.39f, 0.17f, 3, 1, 2, 3, 0, 1, 2, 2, 2, 6, 2, 2.4f, 1, 0.1f, 4, 36, 0.36f, 2.8f};
        final float[] x3 = new float[]{7, 1, 3, 3, 0, 3, 0, 0, 0, 1, 1, 1.0f, 1.0f, 0.85f, 3, 3, 0, 3, 1, 1, 2, 4, 4, 4, 2, 2.5f, 1, 0.1f, 0, 36, 0.36f, 2.8f};
        final double v0 = m.raw(x0), v1 = m.raw(x1), v3 = m.raw(x3);
        assertTrue(v3 > v1 + 1.5, "3-land hand (" + v3 + ") should clearly outrank 1-land hand (" + v1 + ")");
        assertTrue(v1 > v0 + 1.5, "1-land hand (" + v1 + ") should clearly outrank 0-land hand (" + v0 + ")");
    }

    @Test
    void drawDigAndPreTurnEotHelpersAreAccurate() {
        final forge.game.card.Card h = dummyCard();
        final SpellAbility drawSa = new SpellAbility.EmptySa(ApiType.Draw, h, null);
        final SpellAbility digSa = new SpellAbility.EmptySa(ApiType.Dig, h, null);
        final SpellAbility destroySa = new SpellAbility.EmptySa(ApiType.Destroy, h, null);
        assertTrue(Speed.isDrawDigOrLandfall(drawSa), "Draw spell should block blind land-before-cast skipSafe");
        assertTrue(Speed.isDrawDigOrLandfall(digSa), "Dig spell should block blind land-before-cast skipSafe");
        assertFalse(Speed.isDrawDigOrLandfall(destroySa), "Plain destroy spell should not trigger draw/landfall guard");

        assertTrue(Tab.isPreTurnEotDeferrable(drawSa), "Untargeted Draw should defer on non-final opp EOT");
        assertTrue(Tab.isPreTurnEotDeferrable(digSa), "Untargeted Dig should defer on non-final opp EOT");
        assertFalse(Tab.isPreTurnEotDeferrable(destroySa), "Destroy spell must NOT defer on non-final opp EOT");
    }
}
