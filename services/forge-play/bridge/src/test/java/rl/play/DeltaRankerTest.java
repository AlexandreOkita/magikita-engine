package rl.play;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for {@link DeltaRanker} ({@code mtg-delta-ranker-v1} JSON parsing and O(K) scoring). */
class DeltaRankerTest {

    private static final String SAMPLE_JSON = "{"
        + "\"format\":\"mtg-delta-ranker-v1\","
        + "\"base_weight\":1.0,"
        + "\"w_first\":0.25,"
        + "\"features\":["
        + "  {\"name\":\"me_lands\",\"kind\":\"col\",\"weight\":0.10,\"idx\":6},"
        + "  {\"name\":\"card_econ\",\"kind\":\"linear\",\"weight\":0.05,\"terms\":[{\"idx\":35,\"coef\":1.0},{\"idx\":2,\"coef\":-1.0}]},"
        + "  {\"name\":\"mb_engine\",\"kind\":\"prod_sum\",\"weight\":0.20,\"count_idx\":240,\"mean_idxs\":[268,269]}"
        + "]}";

    @Test
    void evaluatesColLinearAndProdSumExactly() {
        final DeltaRanker r = DeltaRanker.fromJson(SAMPLE_JSON, 1.0);
        assertEquals(3, r.features.size());
        final float[] f = new float[300];
        f[6] = 4.0f;     // me_lands -> 0.10 * 4 = 0.40
        f[35] = 3.0f;    // card_econ -> 0.05 * (3 - 5) = -0.10
        f[2] = 5.0f;
        f[240] = 2.0f;   // mb_engine -> 0.20 * 2 * (0.5 + 0.25) = 0.30
        f[268] = 0.5f;
        f[269] = 0.25f;
        // delta = 0.25 * 0.60 + 0.40 - 0.10 + 0.30 = 0.15 + 0.60 = 0.75
        assertEquals(0.75, r.delta(0.60, f), 1e-9);
        // score = 1.0 * 0.50 + 1.0 * 0.75 = 1.25
        assertEquals(1.25, r.score(0.50, 0.60, f), 1e-9);
    }

    @Test
    void respectsScaleAndRejectsUnknownFormat() {
        final DeltaRanker r = DeltaRanker.fromJson(SAMPLE_JSON, 0.5);
        assertTrue(r.optionWeights.isEmpty());
        assertFalse(r.hasOptionWeight("is_cmd_to_command_zone"));
        assertEquals(0.0, r.optDelta("is_cmd_to_command_zone", 1.0), 1e-12);
        final float[] f = new float[300];
        f[6] = 2.0f; // 0.20
        assertEquals(0.50 + 0.5 * (0.25 * 0.40 + 0.20), r.score(0.50, 0.40, f), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> DeltaRanker.fromJson("{\"format\":\"wrong\",\"features\":[]}", 1.0));
    }

    @Test
    void parsesAndScoresOptionalOptionWeights() {
        final String v3Json = "{"
            + "\"format\":\"mtg-delta-ranker-v1\","
            + "\"base_weight\":1.0,"
            + "\"w_first\":0.25,"
            + "\"features\":[{\"name\":\"me_lands\",\"kind\":\"col\",\"weight\":0.10,\"idx\":6}],"
            + "\"option_weights\":{"
            + "  \"is_cmd_to_command_zone\":0.12,"
            + "  \"opt_spent_no_effect\":-0.25,"
            + "  \"opt_pre_main_deferrable\":-0.15,"
            + "  \"opt_is_lethal_attack\":0.20,"
            + "  \"opt_is_own_main_play\":0.03"
            + "}}";
        final DeltaRanker r = DeltaRanker.fromJson(v3Json, 0.5);
        assertTrue(r.hasOptionWeight("is_cmd_to_command_zone"));
        assertTrue(r.hasOptionWeight("opt_spent_no_effect"));
        assertTrue(r.hasOptionWeight("opt_pre_main_deferrable"));
        assertTrue(r.hasOptionWeight("opt_is_lethal_attack"));
        assertTrue(r.hasOptionWeight("opt_is_own_main_play"));
        assertEquals(0.015, r.optDelta("opt_is_own_main_play", 1.0), 1e-9);
        assertEquals(0.06, r.optDelta("is_cmd_to_command_zone", 1.0), 1e-9);
        assertEquals(-0.125, r.optDelta("opt_spent_no_effect", 1.0), 1e-9);
        final float[] f = new float[16];
        f[6] = 2.0f;
        final double base = r.score(0.50, 0.40, f);
        final double withOpt = r.score(0.50, 0.40, f, java.util.Map.of("opt_is_lethal_attack", 1.0, "opt_pre_main_deferrable", 1.0));
        assertEquals(base + 0.5 * (0.20 - 0.15), withOpt, 1e-9);
    }

    @Test
    void bundledDefaultDeltaRankerV8LoadsCleanly() throws Exception {
        final java.nio.file.Path bundled = java.nio.file.Paths.get(BotConfig.DEFAULT_DELTA_RANKER);
        assertTrue(java.nio.file.Files.exists(bundled), "Bundled default delta_ranker.json must exist");
        final DeltaRanker r = DeltaRanker.load(bundled, 1.0);
        assertEquals(33, r.features.size());
        assertEquals(23, r.optionWeights.size());
        for (String feature : new String[]{"opt_goader", "opt_opponent_out", "opt_team_power",
                "opt_activation_card_gain", "opt_sequence_triggers"}) {
            assertTrue(r.optDelta(feature, 1) > 0, feature);
        }
        for (String feature : new String[]{"opt_attack_trade_risk", "opt_chump_block",
                "opt_exchange_cost", "opt_lost_response", "opt_activation_mana_spent"}) {
            assertTrue(r.optDelta(feature, 1) < 0, feature);
        }
        assertEquals(0.25, r.optDelta("opt_land_unlocks_cast", 1.0), 1e-9);
        assertTrue(r.hasOptionWeight("is_cmd_to_command_zone"));
        assertTrue(r.hasOptionWeight("opt_spent_no_effect"));
        assertTrue(r.hasOptionWeight("opt_pre_main_deferrable"));
        assertTrue(r.hasOptionWeight("opt_is_lethal_attack"));
        assertTrue(r.hasOptionWeight("opt_is_own_main_play"));
        assertTrue(r.hasOptionWeight("opt_counters_opp_cmc"));
        assertTrue(r.hasOptionWeight("opt_counters_ally_spell"));
        assertTrue(r.hasOptionWeight("opt_ally_harm_only"));
    }
}
