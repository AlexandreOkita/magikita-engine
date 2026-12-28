package rl.play;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.function.Function;

/**
 * Typed configuration for the deckbench RL bot, replacing scattered raw {@code System.getProperty}
 * calls across {@code rl.play}. Accepts an injectable property source for tests
 * and {@code -Dbot.legacy=1} for the earlier switch defaults.
 */
public final class BotConfig {
    public static final BotConfig CURRENT = new BotConfig(System::getProperty);

    /** Default first-turn-end line weight (M1 line_weight.md: 0.30 improves regress 144 -> 148/199 with 0 combat/lethal/passivity regressions). */
    public static final double DEFAULT_LINE_W = 0.30;
    public static final double LEGACY_LINE_W = 0.15;
    /** Default bundled pairwise delta-ranker model (v6: 166/199 PosLab with 0 Category B handwritten rules). */
    public static final String DEFAULT_DELTA_RANKER = "data/models/delta_ranker.json";

    private final Function<String, String> source;
    private final boolean legacy;
    private final boolean rulesOff;

    public BotConfig(Function<String, String> source) {
        this.source = source;
        this.legacy = isTrue(source.apply("bot.legacy"));
        final String ro = source.apply("bot.rules.off");
        this.rulesOff = ro != null ? isTrue(ro) : !this.legacy;
    }

    public String banner() {
        return "BOTDEFAULTS " + (legacy ? "legacy (bot.legacy=1: flipped switches off unless set)" : "current (validated switches on; -Dbot.legacy=1 rolls back)");
    }

    public boolean isLegacy() {
        return legacy;
    }

    /** {@code -Dbot.rules.off=1}: disables Category (B) handwritten gameplay rules/filters/tie-breaks while keeping Category (A) safety/legality intact. */
    public boolean isRulesOff() {
        return rulesOff;
    }

    /** Category (B) gameplay rule switch: ON by default, OFF under {@code bot.legacy=1} or {@code bot.rules.off=1}; explicit property always wins. */
    public boolean ruleOn(String key) {
        final String v = source.apply(key);
        return v == null ? (!legacy && !rulesOff) : isTrue(v);
    }

    /** Category (B) rule switch that was ON even before {@code bot.legacy}: OFF under {@code bot.rules.off=1}; explicit property always wins. */
    public boolean ruleDefaultTrue(String key) {
        final String v = source.apply(key);
        if (v != null) { return !"0".equals(v.trim()) && !"false".equalsIgnoreCase(v.trim()); }
        return !rulesOff;
    }

    public static boolean isTrue(String v) {
        if (v == null) { return false; }
        final String s = v.trim().toLowerCase(Locale.ROOT);
        return s.equals("1") || s.equals("true") || s.equals("on") || s.equals("yes");
    }

    /** Switch ON by default (OFF under {@code bot.legacy=1}); explicit property always wins. */
    public boolean on(String key) {
        final String v = source.apply(key);
        return v == null ? !legacy : isTrue(v);
    }

    /** Switch OFF by default; explicit {@code 1/true/on/yes} enables it. */
    public boolean flag(String key) {
        return isTrue(source.apply(key));
    }

    /** Switch ON by default (unaffected by {@code bot.legacy}); {@code false} or {@code 0} disables it. */
    public boolean defaultTrue(String key) {
        final String v = source.apply(key);
        if (v == null) { return true; }
        final String s = v.trim().toLowerCase(Locale.ROOT);
        return !(s.equals("0") || s.equals("false") || s.equals("off") || s.equals("no"));
    }

    public String str(String key, String defaultValue) {
        final String v = source.apply(key);
        return v != null ? v : defaultValue;
    }

    public String str(String key, String now, String legacyVal) {
        final String v = source.apply(key);
        return v != null ? v : (legacy ? legacyVal : now);
    }

    public int intVal(String key, int defaultValue) {
        final String v = source.apply(key);
        if (v == null || v.trim().isEmpty()) { return defaultValue; }
        try { return Integer.parseInt(v.trim()); }
        catch (NumberFormatException e) { return defaultValue; }
    }

    public int intVal(String key, int now, int legacyVal) {
        try { return Integer.parseInt(str(key, String.valueOf(now), String.valueOf(legacyVal)).trim()); }
        catch (NumberFormatException e) { return legacy ? legacyVal : now; }
    }

    public long longVal(String key, long defaultValue) {
        final String v = source.apply(key);
        if (v == null || v.trim().isEmpty()) { return defaultValue; }
        try { return Long.parseLong(v.trim()); }
        catch (NumberFormatException e) { return defaultValue; }
    }

    public double doubleVal(String key, double defaultValue) {
        final String v = source.apply(key);
        if (v == null || v.trim().isEmpty()) { return defaultValue; }
        try { return Double.parseDouble(v.trim()); }
        catch (NumberFormatException e) { return defaultValue; }
    }

    public double doubleVal(String key, double now, double legacyVal) {
        try { return Double.parseDouble(str(key, String.valueOf(now), String.valueOf(legacyVal)).trim()); }
        catch (NumberFormatException e) { return legacy ? legacyVal : now; }
    }

    // --- Core agent & runtime ---
    public Path logPath() { return Paths.get(str("play.log", "data/play/last_game.log")); }
    public boolean adviceEnabled() { return !"0".equals(str("play.advice", "1")); }
    public String playKeys(String fallback) { return str("play.keys", fallback); }
    public String playExtra() { return str("play.extra", "var=1+propose=0+tgt=99+filt=d"); }
    public String playSeats() { return str("play.seats", ""); }
    public String playSeedGame() { return str("play.seed.game", ""); }
    public long budgetEvents() { return longVal("play.budget.events", 0L); }
    public long watchMs() { return longVal("play.watch.ms", budgetEvents() > 0 ? 120_000L : 15_000L); }
    public int degradeLimit() { return intVal("play.degrade", 6); }

    // --- Line search & scoring ---
    /** Weight of the line's first turn-end score; end part gets {@code 1 - w}. */
    public double lineWeight() { return doubleVal("ftab.line.w", DEFAULT_LINE_W, LEGACY_LINE_W); }
    public double lineWeightEnd() {
        final double w = lineWeight();
        return w == 0.15 ? 0.85 : 1.0 - w;
    }
    public long lineMs() { return longVal("ftab.line.ms", 0L); }
    public boolean lineAtkFix() { return !"0".equals(str("ftab.line.atkfix", "1")); }
    public boolean lineBlkFix() { return !"0".equals(str("ftab.line.blkfix", "1")); }
    public boolean lineSkip() { return !"0".equals(str("ftab.line.skip", "1")); }
    public boolean inBlk2() { return on("ftab.fix.inblk2"); }
    public boolean fastPlan() { return defaultTrue("play.fastplan"); }
    public boolean tokGroup() { return !"0".equals(str("ftab.tokgroup", "1")); }
    public int minOptLines() { return intVal("ftab.minopt", 5); }
    public String modelPath() { return str("ftab.model", ""); }
    public String standingPath() { return str("ftab.standing", ""); }
    public String ratingsPath() { return str("ftab.ratings", ""); }
    public String podClass() { return str("ftab.pod.class", ""); }
    public String deltaRankerPath() { return str("ftab.delta.ranker", DEFAULT_DELTA_RANKER, ""); }
    public double deltaRankerScale() { return doubleVal("ftab.delta.ranker.scale", 1.0); }

    // --- Reuse & safe skip (Category A perf optimization: skips search on clear step-model plays) ---
    public boolean skipSafe() { return on("play.skip.safe"); }
    public boolean skipSafeFilter() { return !"false".equals(str("play.skip.safe.filter", "true")); }
    public boolean reuseLog() { return flag("play.reuse.log"); }
    public boolean reusePlanExec() { return on("play.reuse.plan.exec"); }
    public boolean reusePlan() { return reusePlanExec() || flag("play.reuse.plan"); }
    public double reusePlanLead() { return doubleVal("play.reuse.plan.lead", 0.03); }
    public double reusePlanGap() { return doubleVal("play.reuse.plan.gap", 0.1); }
    public boolean reuseShare() { return on("play.reuse.share"); }
    public boolean reuseTurnPass() { return on("play.reuse.turnpass"); }
    public boolean fixAnchor() { return on("ftab.fix.anchor"); }

    // --- Ponder & pacing ---
    public boolean ponderEnabled() { return on("play.ponder"); }
    public int ponderMax() { return intVal("play.ponder.max", 16); }

    // --- Validated filters & one-step look-ahead switches ---
    public boolean fixFirst() { return on("ftab.fix.first"); }
    public boolean fixBlksym() { return on("ftab.fix.blksym"); }
    public boolean fixCache() { return on("ftab.fix.cache"); }
    public int fixLookcap() { return intVal("ftab.fix.lookcap", 4, 0); }
    public boolean fixNoop() { return ruleOn("ftab.fix.noop"); }
    public boolean fixNoop2() { return ruleOn("ftab.fix.noop2"); }
    public boolean fixNoop3() { return ruleOn("ftab.fix.noop3"); }
    public boolean fixNoopPertgt() { return !"0".equals(str("ftab.fix.noop.pertgt", "1")); }
    public boolean fixNoopVisible() { return !"0".equals(str("ftab.fix.noop.visible", "1")); }
    public boolean fixNoopEot() { return ruleOn("ftab.fix.noopeot"); }
    public boolean fixXvar() { return on("ftab.fix.xvar"); }
    public boolean fixXtgt() { return on("ftab.fix.xtgt"); }
    public boolean fixGorerun() { return on("ftab.fix.gorerun"); }
    public boolean fixDefer() { return ruleOn("ftab.fix.defer"); }
    public boolean fixDefer2() { return ruleOn("ftab.fix.defer2"); }
    public boolean fixDefer3() { return ruleOn("ftab.fix.defer3"); }
    public boolean fixTrigtgt() { return on("ftab.fix.trigtgt"); }
    public boolean fixSrchtgt() { return on("ftab.fix.srchtgt"); }
    public boolean fixSrchtgtCmp() { return !"0".equals(str("ftab.fix.srchtgt.cmp", "1")); }
    public boolean fixTrigmore() { return ruleOn("ftab.fix.trigmore"); }
    public boolean fixTgtall() { return on("ftab.fix.tgtall"); }
    public int fixTgtallMax() { return intVal("ftab.fix.tgtall.max", 12); }
    public boolean fixCardlook() { return on("ftab.fix.cardlook"); }
    public boolean fixCardlook2() { return ruleOn("ftab.fix.cardlook2"); }
    public boolean fixCardlook2Scan() { return ruleOn("ftab.fix.cardlook2.scan"); }
    public boolean fixOpttake() { return ruleOn("ftab.fix.opttake"); }
    public boolean fixOptfree() { return ruleOn("ftab.fix.optfree"); }
    public boolean fixModelook() { return on("ftab.fix.modelook"); }
    public boolean fixModelook2() { return on("ftab.fix.modelook2"); }
    public boolean fixLooktie() { return ruleOn("ftab.fix.looktie"); }
    public boolean fixLooktieRule() { return ruleOn("ftab.fix.looktie.rule"); }
    public boolean fixLethal() { return ruleOn("ftab.fix.lethal"); }
    public double fixLethalMargin() { return doubleVal("ftab.fix.lethal.margin", 0.15, 0.05); }
    public boolean fixLethal2() { return on("ftab.fix.lethal2"); }
    public boolean fixLethal3() { return on("ftab.fix.lethal3"); }
    public boolean fixDblblk() { return on("ftab.fix.dblblk"); }
    public boolean fixSplit() { return on("ftab.fix.split"); }
    public int fixSplitMax() { return intVal("ftab.fix.split.max", 3); }
    public boolean fixSplit2() { return on("ftab.fix.split2"); }
    public boolean fixHzdead() { return on("ftab.fix.hzdead"); }
    public boolean fixHzdeadCrn() { return !"0".equals(str("ftab.fix.hzdead.crn", "1")); }
    public boolean fixMust() { return ruleDefaultTrue("ftab.fix.must"); }
    public boolean fixCmdzone() { return ruleDefaultTrue("ftab.fix.cmdzone"); }
    public boolean fixTgtinert() { return on("ftab.fix.tgtinert"); }   // a target on which the effect does nothing is never a preference: on without the rule set too
    public boolean fixNumlook() { return on("ftab.fix.numlook"); }
}
