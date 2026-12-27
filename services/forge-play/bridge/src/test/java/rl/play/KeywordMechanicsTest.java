package rl.play;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Dedicated regression unit tests for MTG ability keyword fixes across
 * Alt-Cast/Zone-Cast, Combat/Defense, and Choice/Counter/Trigger keywords.
 */
class KeywordMechanicsTest {

    @BeforeAll
    static void initForgeLocalizer() {
        final String assets = System.getProperty("forge.assets");
        final String langDir = assets != null && !assets.isEmpty()
                ? (assets.endsWith("/") || assets.endsWith("\\") ? assets : assets + "/") + "res/languages/"
                : "";
        forge.util.Localizer.getInstance().initialize("en-US", langDir);
    }

    @Test
    void proliferatePrefersOwnPositiveAndOppNegativeCountersOnly() {
        // Own creature with +1/+1 counters -> proliferate (> 0)
        assertTrue(OurAi.proliferateScore(false, 2, 0) > 0);
        // Own player/creature with poison or -1/-1 counters -> DO NOT proliferate (< 0)
        assertTrue(OurAi.proliferateScore(false, 0, 2) < 0);
        // Opponent with poison/rad/-1/-1 counters -> proliferate (> 0)
        assertTrue(OurAi.proliferateScore(true, 0, 3) > 0);
        // Opponent creature/planeswalker with +1/+1 or loyalty counters -> DO NOT proliferate (< 0)
        assertTrue(OurAi.proliferateScore(true, 4, 0) < 0);
        // Negative counter regex covers Poison, M1M1, Stun, Rad, Finality, Age, Fading
        assertTrue(OurAi.isNegativeCounterName("POISON"));
        assertTrue(OurAi.isNegativeCounterName("M1M1"));
        assertTrue(OurAi.isNegativeCounterName("STUN"));
        assertTrue(OurAi.isNegativeCounterName("RAD"));
        assertTrue(OurAi.isNegativeCounterName("FINALITY"));
        assertTrue(OurAi.isNegativeCounterName("AGE"));
        assertTrue(OurAi.isNegativeCounterName("FADING"));
        assertFalse(OurAi.isNegativeCounterName("P1P1"));
        assertFalse(OurAi.isNegativeCounterName("LOYALTY"));
        assertFalse(OurAi.isNegativeCounterName("ENERGY"));
    }

    @Test
    void chooseCardsPileHandlesOwnVsOpponentFactOrFictionAndExileText() {
        // Own Fact or Fiction ("Put the chosen pile into your hand and exile the other"): pick higher value pile
        assertTrue(OurAi.pickPile1(500, 150, "", "Put the chosen pile into your hand and exile the other.", false));
        assertFalse(OurAi.pickPile1(150, 500, "", "Put the chosen pile into your hand and exile the other.", false));

        // Opponent Steam Augury / Atris / Sauron's Ransom: give opponent the WORSE pile!
        assertFalse(OurAi.pickPile1(500, 150, "", "Put the chosen pile into your hand.", true));
        assertTrue(OurAi.pickPile1(150, 500, "", "Put the chosen pile into your hand.", true));

        // Own sacrifice pile: pick the lower value pile to sacrifice
        assertTrue(OurAi.pickPile1(100, 400, "Sacrifice", "Sacrifice all permanents in the chosen pile.", false));
        // Opponent sacrifice pile: make opponent sacrifice the HIGHER value pile
        assertFalse(OurAi.pickPile1(100, 400, "Sacrifice", "Sacrifice all permanents in the chosen pile.", true));
    }

    @Test
    void attackDefenderGatesPlayerLethalBonusOnPlayerDefender() {
        // Attacking an open 3-life player with 3 power gets +100_000 lethal bonus
        final int openPlayerLethal = OurAi.scoreAttackDefender(3, 3, false, 3, true, 0, false, false, 0);
        // Attacking an open planeswalker/battle controlled by a 3-life player does NOT get the +100_000 player-lethal bonus
        final int openNonPlayer = OurAi.scoreAttackDefender(3, 3, false, 3, false, 0, false, false, 0);
        assertTrue(openPlayerLethal > openNonPlayer + 50_000);
    }

    @Test
    void exploreKeepVsBinCoversScrewCurveAndGraveyardValue() {
        assertTrue(OurAi.shouldBinExploredCard(1, 5, 140, false));   // mana-screwed, expensive
        assertFalse(OurAi.shouldBinExploredCard(5, 4, 175, false));  // strong castable spell
        assertTrue(OurAi.shouldBinExploredCard(5, 2, 60, false));    // weak filler on developed board
        assertTrue(OurAi.shouldBinExploredCard(4, 3, 120, true));    // flashback/escape value
    }

    @Test
    void noopEotAndNoVerdict3ExemptGoadAndStateEffectApis() {
        for (forge.game.ability.ApiType api : new forge.game.ability.ApiType[] {
                forge.game.ability.ApiType.Goad,
                forge.game.ability.ApiType.MustBlock,
                forge.game.ability.ApiType.ProtectionAll,
                forge.game.ability.ApiType.BecomeMonarch,
                forge.game.ability.ApiType.TakeInitiative,
                forge.game.ability.ApiType.Venture,
                forge.game.ability.ApiType.RingTemptsYou
        }) {
            final forge.game.spellability.SpellAbility sa = new forge.game.spellability.SpellAbility.EmptySa(api, null, null);
            assertNotNull(NoopEot.exempt(sa), "NoopEot.exempt should exempt " + api);
            assertNotNull(SearchFix.noVerdict3(sa), "noVerdict3 should exempt " + api);
        }
    }

    @Test
    void ourAiHelpfulCoversKeywordApis() {
        for (forge.game.ability.ApiType api : new forge.game.ability.ApiType[] {
                forge.game.ability.ApiType.Proliferate,
                forge.game.ability.ApiType.Explore,
                forge.game.ability.ApiType.Investigate,
                forge.game.ability.ApiType.Incubate,
                forge.game.ability.ApiType.Amass,
                forge.game.ability.ApiType.Venture,
                forge.game.ability.ApiType.TakeInitiative,
                forge.game.ability.ApiType.BecomeMonarch,
                forge.game.ability.ApiType.RingTemptsYou,
                forge.game.ability.ApiType.Connive,
                forge.game.ability.ApiType.Scry,
                forge.game.ability.ApiType.Surveil,
                forge.game.ability.ApiType.CopySpellAbility
        }) {
            assertTrue(OurAi.helpful(new forge.game.spellability.SpellAbility.EmptySa(api, null, null)),
                    "OurAi.helpful should be true for " + api);
        }
        assertFalse(OurAi.helpful(new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Destroy, null, null)));
        assertFalse(OurAi.helpful(new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Goad, null, null)));
    }

    @Test
    void polymorphAndChaosWarpStyleSpellsAreDetectedAndKeepAllyTargetsEligible() {
        final forge.game.spellability.SpellAbility digSa = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.DigUntil, null, null);
        final forge.game.spellability.SpellAbility shuffleSa = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Shuffle, null, null);
        final forge.game.spellability.SpellAbility destroySa = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Destroy, null, null);
        assertTrue(Tab.isLibraryRevealTargetSpell(digSa), "DigUntil (Polymorph/Chaos Warp) should trigger multi-sample evaluation");
        assertTrue(Tab.isLibraryRevealTargetSpell(shuffleSa), "Shuffle-into-library spell should trigger multi-sample evaluation");
        assertFalse(Tab.isLibraryRevealTargetSpell(destroySa), "Plain Destroy should stay 1-sample");
        // Ally permanents (side == 0) remain eligible when allowAlly is true (Polymorph/Chaos Warp)
        assertTrue(Tab.includeTargetCandidate(0, false, true));
        assertTrue(Tab.includeTargetCandidate(-1, false, false));
        assertTrue(Tab.includeTargetCandidate(1, false, false));
    }

    @Test
    void auraCurseKeepsAllPlayersEligibleForEvaluationWithOpponentRuleFallback() {
        // Ally player (side == 0) remains eligible for lookahead evaluation on Aura Curses (e.g., Curse of Bounty/Chaos)
        assertTrue(Tab.includeTargetCandidate(0, true, true));
        assertTrue(Tab.includeTargetCandidate(-1, true, true));
        // Plain Attach without Curse subtype defaults to helpful; Curse subtype is handled as non-helpful fallback in OurAi.helpful
        assertTrue(OurAi.helpful(new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Attach, null, null)));
    }

    @Test
    void graveyardExileImprintAndOwnGraveyardTriggersAreHelpful() {
        // Imprint / RememberChanged Graveyard -> Exile chained to Animate/ImprintCards (e.g., Massimo, Isochron Scepter, Mimic Vat)
        final forge.game.spellability.SpellAbility sub = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Animate, null, null);
        sub.putParam("ImprintCards", "Remembered");
        final forge.game.spellability.SpellAbility cz = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.ChangeZone, null, null);
        cz.putParam("Origin", "Graveyard");
        cz.putParam("Destination", "Exile");
        cz.putParam("TargetMin", "0");
        cz.putParam("TargetMax", "1");
        cz.putParam("ValidTgts", "Instant.YouOwn,Sorcery.YouOwn");
        cz.putParam("RememberChanged", "True");
        cz.setSubAbility((forge.game.spellability.AbilitySub) null);
        // Test YouOwn Graveyard -> Exile directly (without subability)
        assertTrue(OurAi.helpful(cz), "ChangeZone(Graveyard -> Exile, ValidTgts=YouOwn) should be helpful");

        // Test RememberChanged + ImprintCards/Animate subability via AbilitySub
        final forge.game.spellability.AbilitySub animSub = new forge.game.spellability.AbilitySub(forge.game.ability.ApiType.Animate, null, null, null);
        animSub.putParam("ImprintCards", "Remembered");
        final forge.game.spellability.SpellAbility czImprint = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.ChangeZone, null, null);
        czImprint.putParam("Origin", "Graveyard");
        czImprint.putParam("Destination", "Exile");
        czImprint.putParam("RememberChanged", "True");
        czImprint.setSubAbility(animSub);
        assertTrue(OurAi.helpful(czImprint), "ChangeZone(Graveyard -> Exile, RememberChanged + Animate/ImprintCards) should be helpful");

        // Hostile graveyard hate (opponent graveyard exile, no RememberChanged/YouOwn) remains non-helpful
        final forge.game.spellability.SpellAbility hate = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.ChangeZone, null, null);
        hate.putParam("Origin", "Graveyard");
        hate.putParam("Destination", "Exile");
        hate.putParam("ValidTgts", "Card.OppOwn");
        assertFalse(OurAi.helpful(hate), "Opponent graveyard exile hate should remain non-helpful");
    }

    @Test
    void unscoredPassPlaceholderNeverBeatsScoredDeltaRankerOption() {
        // When PASS was not evaluated (null) and another option has a negative DeltaRanker score, PASS must not default to +0.5
        final java.util.List<Double> scores = java.util.Arrays.asList(null, -1.029);
        assertEquals(Double.NEGATIVE_INFINITY, Tab.passBaseline(scores, true));
        assertTrue(-1.029 > Tab.passBaseline(scores, true));
        // When PASS was evaluated, its actual score is preserved
        assertEquals(-1.25, Tab.passBaseline(java.util.Arrays.asList(-1.25, -1.029), true), 1e-9);
        // When no option was scored, fallback remains 0.5
        assertEquals(0.5, Tab.passBaseline(java.util.Arrays.asList(null, null), true), 1e-9);
    }

    @Test
    void noopEotDoesNotExemptSameTurnUntilEndOfTurnEffectsOrDelayedTriggers() {
        // Same-turn Effect (default / UntilEndOfTurn, e.g., Great Train Heist combat trigger cast in opp draw step) is NOT exempt
        final forge.game.spellability.SpellAbility sameTurnEff = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Effect, null, null);
        assertNull(NoopEot.exempt(sameTurnEff), "Same-turn Effect without multi-turn Duration should not be exempt from NoopEot");

        // Same-turn DelayedTrigger (ThisTurn=True or Duration=UntilEndOfTurn) is NOT exempt
        final forge.game.spellability.SpellAbility sameTurnDt = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.DelayedTrigger, null, null);
        sameTurnDt.putParam("ThisTurn", "True");
        assertNull(NoopEot.exempt(sameTurnDt), "Same-turn DelayedTrigger (ThisTurn=True) should not be exempt from NoopEot");

        final forge.game.spellability.SpellAbility eotDt = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.DelayedTrigger, null, null);
        eotDt.putParam("Duration", "UntilEndOfTurn");
        assertNull(NoopEot.exempt(eotDt), "Same-turn DelayedTrigger (UntilEndOfTurn) should not be exempt from NoopEot");

        // Multi-turn Effect (UntilYourNextTurn / Permanent) and multi-turn DelayedTrigger ARE still exempt
        final forge.game.spellability.SpellAbility nextTurnEff = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Effect, null, null);
        nextTurnEff.putParam("Duration", "UntilYourNextTurn");
        assertNotNull(NoopEot.exempt(nextTurnEff), "Multi-turn Effect (UntilYourNextTurn) must remain exempt");

        final forge.game.spellability.SpellAbility multiTurnDt = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.DelayedTrigger, null, null);
        multiTurnDt.putParam("Duration", "Permanent");
        assertNotNull(NoopEot.exempt(multiTurnDt), "Multi-turn DelayedTrigger (Permanent) must remain exempt");
    }

    @Test
    void noVerdict3DoesNotExemptSameTurnEffectsOrDelayedTriggers() {
        // Same-turn Effect and ThisTurn/UntilEndOfTurn DelayedTrigger must NOT be exempted by noVerdict3
        final forge.game.spellability.SpellAbility sameTurnEff = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Effect, null, null);
        assertNull(SearchFix.noVerdict3(sameTurnEff), "Same-turn Effect should not be exempt in noVerdict3");

        final forge.game.spellability.SpellAbility sameTurnDt = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.DelayedTrigger, null, null);
        sameTurnDt.putParam("ThisTurn", "True");
        assertNull(SearchFix.noVerdict3(sameTurnDt), "Same-turn DelayedTrigger should not be exempt in noVerdict3");

        // Multi-turn Effect / DelayedTrigger remain exempt in noVerdict3
        final forge.game.spellability.SpellAbility nextTurnEff = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Effect, null, null);
        nextTurnEff.putParam("Duration", "UntilYourNextTurn");
        assertNotNull(SearchFix.noVerdict3(nextTurnEff));

        // Same-turn Pump/Protection cast on opp turn outside combat with empty stack is not exempted by NoopEot
        final forge.game.spellability.SpellAbility pump = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Pump, null, null);
        assertNull(NoopEot.exempt(pump, true));
    }
}
