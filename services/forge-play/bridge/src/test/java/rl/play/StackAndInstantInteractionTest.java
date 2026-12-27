package rl.play;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave-4 stack/counterspell DeltaRanker option features and
 * instant-speed interaction guards.
 */
class StackAndInstantInteractionTest {

    private static final String V8_SAMPLE_JSON = "{"
        + "\"format\":\"mtg-delta-ranker-v1\","
        + "\"base_weight\":1.0,"
        + "\"w_first\":0.5,"
        + "\"features\":[{\"name\":\"me_lands\",\"kind\":\"col\",\"weight\":0.20,\"idx\":6}],"
        + "\"option_weights\":{"
        + "  \"is_cmd_to_command_zone\":0.08,"
        + "  \"opt_spent_no_effect\":-0.55,"
        + "  \"opt_pre_main_deferrable\":-0.55,"
        + "  \"opt_is_lethal_attack\":0.55,"
        + "  \"opt_is_own_main_play\":0.03,"
        + "  \"opt_counters_opp_cmc\":0.18,"
        + "  \"opt_counters_ally_spell\":-0.80,"
        + "  \"opt_ally_harm_only\":-0.80"
        + "}}";

    @Test
    void counterspellOptionWeightsRewardHighCmcOppAndPenalizeAllyCounter() {
        final DeltaRanker r = DeltaRanker.fromJson(V8_SAMPLE_JSON, 1.0);
        assertTrue(r.hasOptionWeight("opt_counters_opp_cmc"));
        assertTrue(r.hasOptionWeight("opt_counters_ally_spell"));
        assertTrue(r.hasOptionWeight("opt_ally_harm_only"));

        // Continuous CMC scale: min(8.0, cmc) / 4.0
        final double c1 = r.optDelta("opt_counters_opp_cmc", 1.0 / 4.0);
        final double c4 = r.optDelta("opt_counters_opp_cmc", 4.0 / 4.0);
        final double c6 = r.optDelta("opt_counters_opp_cmc", 6.0 / 4.0);
        assertEquals(0.045, c1, 1e-9);
        assertEquals(0.180, c4, 1e-9);
        assertEquals(0.270, c6, 1e-9);
        assertTrue(c6 > c4 && c4 > c1);

        // Countering an ally's spell or casting ally-only harm is strongly penalized
        assertEquals(-0.80, r.optDelta("opt_counters_ally_spell", 1.0), 1e-9);
        assertEquals(-0.80, r.optDelta("opt_ally_harm_only", 1.0), 1e-9);

        final float[] f = new float[16];
        f[6] = 4.0f;
        final double sPass = r.score(0.50, 0.50, f);
        final double sCounterHigh = r.score(0.50, 0.50, f, Map.of("opt_counters_opp_cmc", 6.0 / 4.0));
        final double sCounterAlly = r.score(0.50, 0.50, f, Map.of("opt_counters_ally_spell", 1.0));
        assertTrue(sCounterHigh > sPass + 0.25);
        assertTrue(sCounterAlly < sPass - 0.75);
    }

    @Test
    void stackHelperMethodsHandleNullSafely() {
        assertEquals(0.0, Tab.maxCounterableOppStackCmc(null, null, null), 1e-12);
        assertFalse(Tab.countersOnlyAllyOnStack(null, null, null));
    }

    @Test
    void ponderTakeRejectsNonPriorityDecisions() {
        final Decision atk = new Decision("ATTACK");
        assertNull(Ponder.take(null, null, atk));
    }

    @Test
    void tappedAndAttackingDefenderPrefersOpenOpponentOverLethalBlocker() {
        // Satya 1/3 token: open 31-life opponent vs 40-life opponent with 4/4 free-eat blocker
        final int openOpp31 = OurAi.scoreAttackDefender(1, 3, false, 31, 0, false, false, 0);
        final int blockedOpp40 = OurAi.scoreAttackDefender(1, 3, false, 40, 1, true, true, 4);
        assertTrue(openOpp31 > blockedOpp40, "Open opponent must beat opponent with 4/4 free-eat blocker");

        // Among two open opponents, prefer lower life (and strictly prioritize lethal)
        final int openOpp25 = OurAi.scoreAttackDefender(3, 3, false, 25, 0, false, false, 0);
        final int openOpp35 = OurAi.scoreAttackDefender(3, 3, false, 35, 0, false, false, 0);
        final int openLethal = OurAi.scoreAttackDefender(3, 3, false, 3, 0, false, false, 0);
        assertTrue(openLethal > openOpp25 && openOpp25 > openOpp35);

        // Trade (2/2 into 2/2) beats free-eat (2/2 into 4/4), and chump/survive beats trade
        final int survBlk = OurAi.scoreAttackDefender(2, 2, false, 30, 1, false, false, 1);
        final int tradeBlk = OurAi.scoreAttackDefender(2, 2, false, 30, 1, true, false, 2);
        final int freeEatBlk = OurAi.scoreAttackDefender(2, 2, false, 30, 1, true, true, 4);
        assertTrue(survBlk > tradeBlk && tradeBlk > freeEatBlk);
    }

    @Test
    void auditCornerCaseHelpersHandleNullAndBoundsSafely() {
        assertFalse(OurAi.isAttackDefenderChoice(null, null, java.util.List.of(), null, "Choose a player to attack"));
        assertEquals("noop3: unreadable", SearchFix.noVerdict3(null));
        assertFalse(SearchFix.touchesLibrary(null));
        assertNull(SearchFix.stackInert(null, null));
        assertTrue(Pod.playOk(null, null));
    }

    @Test
    void exploreKeepVsBinEvaluatesManaAndCardQuality() {
        // Mana-screwed (2 lands) with 6-CMC spell -> bin to dig for lands
        assertTrue(OurAi.shouldBinExploredCard(2, 6, 150, false));
        // Developed board (6 lands) with strong castable threat -> keep on top
        assertFalse(OurAi.shouldBinExploredCard(6, 4, 180, false));
        // Developed board (6 lands) with weak filler nonland -> bin
        assertTrue(OurAi.shouldBinExploredCard(6, 2, 70, false));
        // Flashback/graveyard-value card with moderate value -> bin for free value
        assertTrue(OurAi.shouldBinExploredCard(5, 3, 110, true));
        // Castable curve play on 3 lands -> keep on top
        assertFalse(OurAi.shouldBinExploredCard(3, 3, 120, false));
    }

    @Test
    void look1SideOfHandlesSpellAbilityAndCounterRejectsEmptyStack() {
        final String assets = System.getProperty("forge.assets");
        final String langDir = assets != null && !assets.isEmpty()
                ? (assets.endsWith("/") || assets.endsWith("\\") ? assets : assets + "/") + "res/languages/"
                : "";
        forge.util.Localizer.getInstance().initialize("en-US", langDir);

        final forge.game.spellability.SpellAbility sa = new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Counter, null, null);
        assertNull(Look1.sideOf(sa)); // null activator -> null
        assertTrue(OurAi.counterHasNoOppTarget(null, null, sa), "Optional counterspell with empty/null stack has no opponent target");
        assertFalse(OurAi.counterHasNoOppTarget(null, null, new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.Draw, null, null)));
    }
}
