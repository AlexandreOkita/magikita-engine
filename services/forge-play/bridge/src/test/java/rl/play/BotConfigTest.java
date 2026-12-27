package rl.play;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for typed {@link BotConfig} defaults, overrides, and {@code bot.legacy=1} rollback. */
class BotConfigTest {
    @Test
    void sharedSwitchesRespectLegacyAndExplicitOverrides() {
        for (boolean legacy : new boolean[]{false, true}) {
            Map<String, String> properties = new HashMap<>();
            properties.put("bot.legacy", Boolean.toString(legacy));
            BotConfig config = new BotConfig(properties::get);
            assertEquals(!legacy, config.ponderEnabled());
            assertEquals(!legacy, config.on("play.ponder.read"));
            assertEquals(!legacy, config.fixTrigtgt());
            properties.put("play.ponder", " OFF ");
            properties.put("play.ponder.read", " yes ");
            properties.put("ftab.fix.trigtgt", "1");
            assertFalse(config.ponderEnabled());
            assertTrue(config.on("play.ponder.read"));
            assertTrue(config.fixTrigtgt());
        }
    }

    @Test
    void currentDefaultsMatchValidatedSwitches() {
        final BotConfig cfg = new BotConfig(k -> null);
        assertFalse(cfg.isLegacy());
        assertTrue(cfg.isRulesOff());
        assertEquals(BotConfig.DEFAULT_DELTA_RANKER, cfg.deltaRankerPath());
        assertEquals(0.30, cfg.lineWeight(), 1e-9);
        assertEquals(0.70, cfg.lineWeightEnd(), 1e-9);
        assertTrue(cfg.ponderEnabled());
        assertEquals(16, cfg.ponderMax());
        assertTrue(cfg.skipSafe());
        assertTrue(cfg.skipSafeFilter());
        assertTrue(cfg.reuseShare());
        assertTrue(cfg.reusePlanExec());
        assertTrue(cfg.reuseTurnPass());
        assertTrue(cfg.fixAnchor());
        assertTrue(cfg.fixCache());
        assertEquals(4, cfg.fixLookcap());
        assertTrue(cfg.inBlk2());
        assertTrue(cfg.fixNumlook());
        // The bundled ranker handles preferences by default.
        assertFalse(cfg.fixLethal());
        assertFalse(cfg.fixNoop());
        assertFalse(cfg.fixNoopEot());
        assertFalse(cfg.fixOptfree());
        assertTrue(cfg.fixTgtinert());
        assertEquals(15_000L, cfg.watchMs());
        assertEquals(6, cfg.degradeLimit());
        assertEquals(5, cfg.minOptLines());
    }

    @Test
    void legacyRollbackRestoresMainDefaults() {
        final Map<String, String> props = new HashMap<>();
        props.put("bot.legacy", "1");
        final BotConfig cfg = new BotConfig(props::get);
        assertTrue(cfg.isLegacy());
        assertFalse(cfg.isRulesOff());
        assertEquals("", cfg.deltaRankerPath());
        assertEquals(0.15, cfg.lineWeight(), 1e-9);
        assertEquals(0.85, cfg.lineWeightEnd(), 1e-9);
        assertFalse(cfg.ponderEnabled());
        assertFalse(cfg.skipSafe());
        assertFalse(cfg.reuseShare());
        assertFalse(cfg.reusePlanExec());
        assertFalse(cfg.reuseTurnPass());
        assertFalse(cfg.fixCache());
        assertEquals(0, cfg.fixLookcap());
        assertFalse(cfg.fixLethal());
        assertEquals(0.05, cfg.fixLethalMargin(), 1e-9);
        assertFalse(cfg.inBlk2());
        // Switches already on before bot.legacy stay on
        assertTrue(cfg.fixMust());
        assertTrue(cfg.fixCmdzone());
        assertTrue(cfg.fastPlan());
    }

    @Test
    void explicitPropertiesOverrideDefaultsAndLegacy() {
        final Map<String, String> props = new HashMap<>();
        props.put("bot.legacy", "true");
        props.put("ftab.line.w", "0.50");
        props.put("ftab.fix.cache", "1");
        props.put("ftab.fix.lookcap", "6");
        props.put("play.budget.events", "26000");
        props.put("play.ponder.max", "8");
        final BotConfig cfg = new BotConfig(props::get);
        assertEquals(0.50, cfg.lineWeight(), 1e-9);
        assertEquals(0.50, cfg.lineWeightEnd(), 1e-9);
        assertTrue(cfg.fixCache());
        assertEquals(6, cfg.fixLookcap());
        assertEquals(26_000L, cfg.budgetEvents());
        assertEquals(120_000L, cfg.watchMs());
        assertEquals(8, cfg.ponderMax());
    }

    @Test
    void invalidNumericPropertiesFallBackGracefully() {
        final Map<String, String> props = new HashMap<>();
        props.put("ftab.line.w", "not-a-number");
        props.put("ftab.fix.lookcap", "bad");
        props.put("play.budget.events", "xyz");
        final BotConfig cfg = new BotConfig(props::get);
        assertEquals(0.30, cfg.lineWeight(), 1e-9);
        assertEquals(4, cfg.fixLookcap());
        assertEquals(0L, cfg.budgetEvents());
    }

    @Test
    void rulesOffDisablesCategoryBWhileKeepingCategoryA() {
        final Map<String, String> props = new HashMap<>();
        props.put("bot.rules.off", "1");
        final BotConfig cfg = new BotConfig(props::get);
        assertTrue(cfg.isRulesOff());
        // Category B handwritten gameplay rules: OFF
        assertFalse(cfg.fixNoop());
        assertFalse(cfg.fixNoop2());
        assertFalse(cfg.fixNoopEot());
        assertFalse(cfg.fixDefer());
        assertFalse(cfg.fixLethal());
        assertFalse(cfg.fixCmdzone());
        assertFalse(cfg.fixMust());
        assertFalse(cfg.fixOpttake());
        assertFalse(cfg.fixOptfree());
        assertTrue(cfg.fixTgtinert());
        assertFalse(cfg.fixLooktie());
        assertFalse(cfg.fixTrigmore());
        assertFalse(cfg.fixCardlook2());
        // Category A engine safety / search infrastructure / perf / candidate gen: STILL ON
        assertTrue(cfg.skipSafe());
        assertTrue(cfg.inBlk2());
        assertTrue(cfg.ponderEnabled());
        assertTrue(cfg.reuseShare());
        assertTrue(cfg.fixCache());
        assertTrue(cfg.fixDblblk());
        assertTrue(cfg.fixSplit());
        assertTrue(cfg.fixLethal3());
        assertTrue(cfg.fixCardlook());
        assertTrue(cfg.fixTrigtgt());
        assertTrue(cfg.fixSrchtgt());
        assertEquals(4, cfg.fixLookcap());
    }
}
