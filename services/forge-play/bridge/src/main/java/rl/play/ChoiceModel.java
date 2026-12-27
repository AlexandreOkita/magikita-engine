package rl.play;

import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.GameEntity;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.CharmEffect;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.cost.Cost;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * [FCHOICE] Bot view of PRIORITY play variants (Variants).
 *   var=0   first option of every play only
 *   var=1   every play + all of its variants (default)
 */
final class Choice {
    static final int CAP = Integer.getInteger("ftab.var.cap", Integer.MAX_VALUE);
    static final boolean DEFAULT = !"0".equals(System.getProperty("ftab.var", "1"));

    private Choice() { }

    public static String report() { return ""; }

    /** Variant label of an option (kicker1, modes=1+2, X=4, targets=2; joined by ';'), null = plain play. */
    public static String label(Decision.Opt o) {
        if (!(o.ref instanceof SpellAbility)) { return null; }
        final SpellAbility sa = (SpellAbility) o.ref;
        final String s = sa.hasSVar("RlVar") ? sa.getSVar("RlVar") : null;
        return s == null || s.isEmpty() ? null : s;
    }

    private static String group(Decision.Opt o) {
        if (!(o.ref instanceof SpellAbility) || "land".equals(o.k)) { return null; }
        final SpellAbility sa = (SpellAbility) o.ref;
        if (sa.hasSVar("RlGrp")) { return sa.getSVar("RlGrp"); }
        return (sa.getHostCard() == null ? -1 : sa.getHostCard().getId()) + "|" + sa.getDescription() + "|" + sa.getPayCosts();
    }

    static int[] heads(Decision d) {
        boolean any = false;
        for (Decision.Opt o : d.opts) {
            if (label(o) != null) { any = true; break; }
        }
        if (!any) { return null; }
        final int[] h = new int[d.opts.size()];
        final Map<String, Integer> first = new HashMap<>();
        for (int i = 0; i < h.length; i++) {
            h[i] = i;
            final String g = group(d.opts.get(i));
            if (g != null) {
                final Integer f = first.putIfAbsent(g, i);
                if (f != null) { h[i] = f; }
            }
        }
        return h;
    }

    public static boolean head(Decision d, int i) {
        final int[] h = heads(d);
        return h == null || i >= h.length || h[i] == i;
    }

    public static void spread(Decision d, double[] pa) {
        final int[] h = heads(d);
        if (h == null || pa == null) { return; }
        final int n = Math.min(h.length, pa.length);
        for (int i = 0; i < n; i++) {
            if (h[i] != i && pa[i] > pa[h[i]]) { pa[h[i]] = pa[i]; }
        }
        for (int i = 0; i < n; i++) {
            if (h[i] != i) { pa[i] = pa[h[i]]; }
        }
    }

    public static void skipLike(Decision d, boolean[] skip) {
        final int[] h = heads(d);
        if (h == null || skip == null) { return; }
        for (int i = 0; i < Math.min(h.length, skip.length); i++) {
            if (h[i] != i) { skip[i] = skip[h[i]]; }
        }
    }

    public static final class View {
        public final Decision d;
        final int[] map;

        View(Decision d, int[] map) { this.d = d; this.map = map; }

        public Next.Answer back(Next.Answer a) {
            if (a == null) { return null; }
            a.index = a.index >= 0 && a.index < map.length ? map[a.index] : 0;
            return a;
        }
    }

    public static View view(Decision d, boolean on) {
        if (d == null || !"PRIORITY".equals(d.type)) { return null; }
        final int[] h = heads(d);
        if (h == null) { return null; }
        final int n = d.opts.size();
        final Decision d2 = new Decision("PRIORITY");
        d2.prompt = d.prompt;
        d2.subj = d.subj;
        final int[] map = new int[n];
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (!on && h[i] != i) { continue; }
            final Decision.Opt o = d.opts.get(i);
            final String txt = o.txt != null || label(o) == null ? o.txt : String.valueOf(((SpellAbility) o.ref).getDescription());
            d2.add(o.k, o.id, o.n, txt, o.v, o.ref);
            d2.opts.get(m).ak = o.ak;
            map[m++] = i;
        }
        return new View(d2, java.util.Arrays.copyOf(map, m));
    }
}

final class Decision {
    public static final class Opt {
        public final String k;
        public final String id;
        public final String n;
        public final String txt;
        public final Integer v;
        public final Object ref;
        public long ak;
        public String var;
        public int grp = -1;

        Opt(String k, String id, String n, String txt, Integer v, Object ref) {
            this.k = k; this.id = id; this.n = n; this.txt = txt; this.v = v; this.ref = ref;
        }
    }

    public final String type;
    public String prompt = "";
    public String subj;
    public final List<Opt> opts = new ArrayList<>();

    public SpellAbility sa;
    public SpellAbility root;
    public long abid;
    public String abl;
    public long ak;
    public int pmin = -1;
    public int pmax = -1;
    public final List<Object> picked = new ArrayList<>();
    public final List<String> pk = new ArrayList<>();
    public int slot = -1;
    public int slots = -1;
    public String why;

    public Decision(String type) {
        this.type = type;
    }

    public Decision add(String k, String id, String n, String txt, Integer v, Object ref) {
        opts.add(new Opt(k, id, n, txt, v, ref));
        return this;
    }

    public Decision add(String k) {
        return add(k, null, null, null, null, null);
    }
}

/**
 * [FTAB2 2026-11-13] THE NEXT-ACTION ANSWER (MAIN 13:34 / 13:50 A): what {@link Tab#next} returns for the decision the
 * engine has open for a seat - ONE named action, its score, and the ranked alternatives with their scores.
 *
 *   kind    KEEP | MULLIGAN | PLAY LAND | CAST | ACTIVATE | PASS | ATTACK | NO ATTACK | BLOCK | NO BLOCK | TARGET
 *   what    the card / the attackers / the blocks / the target ("" for PASS, KEEP ...)
 *   score   line kinds (everything but KEEP / MULLIGAN): the win estimate at the end of the line that STARTS with the
 *           action, plus the priors of the score table (notes/rl/tabular.md 9.16) - one scale for plays, attacks,
 *           blocks and targets, and rank 1 is the action taken. KEEP / MULLIGAN: the keep model's probability.
 *   alts    every alternative that was considered, best first (the answer itself is alts[0]); score null = legal but
 *           not played out (pruned by the proposer) - `note` says why
 *   index   the option index the engine receives for this ask (attacks and blocks are asked creature by creature:
 *           the answer is made once per combat, `first` is true on the ask that made it)
 *   by      who answered: "lines" (estimate through the look-ahead), "k1" (keep model), "forge-ai"
 */
final class Next {
    private Next() { }

    public static final class Alt {
        public final String kind, what, note;
        public final Double score;
        /** the estimate of the line alone, before the priors (null when there is no line) */
        public final Double est;

        public Alt(String kind, String what, Double score, Double est, String note) {
            this.kind = kind; this.what = what == null ? "" : what; this.score = score; this.est = est; this.note = note;
        }

        public String label() { return what.isEmpty() ? kind : kind + " " + what; }
    }

    public static final class Answer {
        public String type;                 // the engine's decision type: MULLIGAN PRIORITY ATTACK BLOCK TARGET ...
        public String kind = "PASS", what = "", by = "lines", position = "";
        public Double score;
        public int index;
        public boolean first = true;
        public long game;
        public int turn;
        public String phase = "";
        public final List<Alt> alts = new ArrayList<>();
        /** set when the action taken is NOT the action model's own next play: that play, and our score of it */
        public String model;
        public Double modelScore;
        /** [CLEAN3 11-14] the judge's trace (JUDGE 03:30): the seat (player index) and the full state as one JSON object (Tab.stateJson);
         *  null = not traced. The other fields are unchanged (the act2 builder reads them) */
        public int seat = -1;
        public String state;

        public String label() { return what.isEmpty() ? kind : kind + " " + what; }

        /** the alternatives best first (null scores last, in their given order) */
        public List<Alt> ranked() {
            final List<Alt> r = new ArrayList<>(alts);
            r.sort((u, w) -> Double.compare(w.score == null ? -9 : w.score, u.score == null ? -9 : u.score));
            return r;
        }

        /** the top n alternatives (the contract: 5); copies of a card with the same score are one entry */
        public List<Alt> top(int n) {
            final List<Alt> r = new ArrayList<>();
            final java.util.Set<String> seen = new java.util.HashSet<>();
            for (Alt a : ranked()) {
                if (seen.add(a.label() + "|" + num(a.score)) && r.size() < n) { r.add(a); }
            }
            distinct = seen.size();
            return r;
        }

        int distinct;

        /** one readable line: position | 1. ACTION score 2. ... -> ACTION */
        public String line(int n) {
            final StringBuilder sb = new StringBuilder(position).append(" |");
            if ("ATTACK".equals(type)) { sb.append(" attack:"); } else if ("BLOCK".equals(type)) { sb.append(" block:"); }
            else if ("TARGET".equals(type)) { sb.append(" target:"); }
            int r = 0;
            for (Alt a : top(n)) {
                sb.append(' ').append(++r).append(". ").append(a.label()).append(' ')
                    .append(a.score == null ? "(" + (a.note == null ? "not played out" : a.note) + ")" : String.format(Locale.ROOT, "%.3f", a.score));
            }
            // [CLEAN14] LEAD review 9 (review42j_t1 g4 s0: Tatyova / Prime Speaker Zegana looked 'never offered' - they were hidden in '(+5 more)'):
            // the hidden options are named (label + its note: FILTERED reason or 'not played out')
            if (distinct > n) {
                sb.append(" (+").append(distinct - n).append(" more:");
                final java.util.Set<String> shown = new java.util.HashSet<>();
                for (Alt a : top(n)) { shown.add(a.label() + "|" + num(a.score)); }
                final java.util.Set<String> seen2 = new java.util.HashSet<>();
                int k = 0;
                for (Alt a : ranked()) {
                    final String key = a.label() + "|" + num(a.score);
                    if (shown.contains(key) || !seen2.add(key)) { continue; }
                    if (k++ >= 12) { sb.append(" ..."); break; }
                    sb.append(k == 1 ? " " : "; ").append(a.label()).append(a.score == null ? (a.note != null && a.note.startsWith("FILTERED") ? " (" + a.note + ")" : "") : String.format(Locale.ROOT, " %.3f", a.score));
                }
                sb.append(")");
            }
            sb.append(" -> ").append(label());
            if (!"lines".equals(by)) { sb.append(" [").append(by.replace("lines, ", "")).append(']'); }
            if (model != null) {
                sb.append(" !! NOT THE ACTION MODEL'S CHOICE: it would ").append(model).append(" (our score ")
                    .append(modelScore == null ? "none, no line" : String.format(Locale.ROOT, "%.3f", modelScore)).append(") - taken at ")
                    .append(score == null ? "no line" : String.format(Locale.ROOT, "%.3f", score));
            }
            return sb.toString();
        }

        /** the same answer as a block of lines for the stepper */
        public String pretty(int n) {
            final StringBuilder sb = new StringBuilder(position).append('\n');
            int r = 0;
            for (Alt a : top(n)) {
                sb.append(String.format(Locale.ROOT, "   %d. %-52s %s%s%n", ++r, a.label(),
                        a.score == null ? "-" : String.format(Locale.ROOT, "%.3f", a.score),
                        a.est != null && a.score != null && Math.abs(a.est - a.score) > 5e-4
                                ? String.format(Locale.ROOT, "  (estimate %.3f, priors %+.3f)", a.est, a.score - a.est)
                                : a.note == null ? "" : "  (" + a.note + ")"));
            }
            sb.append("   NEXT ACTION: ").append(label()).append("   [answered by ").append(by).append("]\n");
            if (model != null) { sb.append("   (the action model alone would: ").append(model).append(")\n"); }
            return sb.toString();
        }

        public String json() {
            final StringBuilder js = new StringBuilder("{\"game\":").append(game).append(",\"turn\":").append(turn).append(",\"phase\":").append(q(phase))
                .append(",\"type\":").append(q(type)).append(",\"kind\":").append(q(kind)).append(",\"what\":").append(q(what)).append(",\"score\":")
                .append(num(score)).append(",\"by\":").append(q(by)).append(",\"taken\":").append(q(label())).append(",\"model_pick\":").append(model == null ? "null" : q(model))
                .append(",\"model_pick_score\":").append(num(modelScore)).append(",\"alternatives\":[");
            int r = 0;
            for (Alt a : ranked()) {
                js.append(r++ == 0 ? "" : ",").append("{\"kind\":").append(q(a.kind)).append(",\"what\":").append(q(a.what)).append(",\"score\":")
                    .append(num(a.score)).append(",\"estimate\":").append(num(a.est));
                if (a.note != null) { js.append(",\"note\":").append(q(a.note)); }
                js.append('}');
            }
            js.append("],\"position\":").append(q(position));
            if (seat >= 0) { js.append(",\"seat\":").append(seat); }
            if (state != null) { js.append(",\"state\":").append(state); }
            return js.append('}').toString();
        }
    }

    static String num(Double v) { return v == null ? "null" : String.format(Locale.ROOT, "%.4f", v); }

    static String q(String s) {
        // [CLEAN3 11-14] every control character becomes a space (a tab / CR in a stack description broke the JSON lines)
        final String t = String.valueOf(s).replace("\\", "\\\\").replace("\"", "\\\"");
        final StringBuilder b = new StringBuilder(t.length() + 2).append('"');
        for (int i = 0; i < t.length(); i++) { final char c = t.charAt(i); b.append(c < 0x20 ? ' ' : c); }
        return b.append('"').toString();
    }
}

/**
 * [FCHOICE 2026-11-13] COST AND CHOICE MECHANICS AS OPTIONS. -Dvariants=on (default off = the old list): every
 * play of a card is listed with its payable VARIANTS as separate options of the PRIORITY decision. A variant is a
 * SELF-CONTAINED ability object - whoever plays it (the seat for real, a trial, a line of rl.ftab with a plain Forge AI
 * controller) gets that variant without being asked again:
 *   optional costs   kicker / buyback / entwine / bargain / gift: folded in (GameActionUtil.addOptionalCosts)
 *   modes            spree, escalate, "choose one / two / up to N": the mode set preset (SpellAbility.setChosenList, which
 *                    a Forge AI controller returns as its answer); one variant per set (2..5 legal modes, no repeats,
 *                    the caster's own choice only)
 *   X                {X} in the mana cost: the largest payable value and up to two smaller ones (lethal on the lowest
 *                    opponent, the biggest opposing toughness, half). X unset (= 0) is not listed when X >= 1 is payable
 *   strive           the number of targets, 4 .. 1 (min = max on a copied TargetRestrictions)
 * Alternative costs (evoke, overload, flashback, dash ...) are separate abilities in Forge's list already.
 * Marks on the ability: SVar RlVar = the label (absent on a base play), SVar RlGrp = the key of the play it is a variant
 * of. In the list a play comes first and its variants follow; where the plain play cannot be right (spree without a
 * mode set, X unset, strive with Forge's own number of targets) it is dropped and the first variant heads the group.
 * The legality filter of the seat (targets exist, costs payable) runs on a PROBE of the variant: a copy with the modes
 * chained / the targets set, so the cost is the one that will be asked (spree and escalate per mode, strive per target).
 */
final class Variants {
    static final boolean ON = !"off".equals(System.getProperty("variants", "on"));
    static final boolean DEBUG = "1".equals(System.getProperty("vardebug"));
    static final String VAR = "RlVar", GRP = "RlGrp";
    private static final Set<String> OPTKINDS = new HashSet<>(java.util.Arrays.asList("Kicker1", "Kicker2", "Buyback", "Entwine", "Bargain", "PromiseGift", "Generic"));

    private final RlController ctl;
    private final Player player;
    /** the ability the legality filter is run on instead of a variant; valid for one enumeration */
    final Map<SpellAbility, SpellAbility> probe = new IdentityHashMap<>();

    Variants(RlController ctl, Player player) {
        this.ctl = ctl;
        this.player = player;
    }

    /** [CLEAN13 11-18] variant copy -> the card's own ability: a copy has a new id, so Forge counted a variant's activation under the copy
     *  and 'Activate only once each turn' never bit (check c13_40i FFA: Steel Hellkite's {X} variant activated 752 times in one end step) */
    // [CLEAN14] THE OOM of the FFA chunks (c2111 ... c2133): the VALUE (the card's own ability -> its card -> the whole Game) is strong and
    // reaches the key, so no entry was ever cleared - every finished game stayed in memory (JFR old-object roots: all through BASE;
    // 13 Game objects after 15 games of 3 threads). The value is a weak reference now (-Dbaseweak=off = old)
    static final boolean BASE_WEAK = !"off".equals(System.getProperty("baseweak"));
    static final Map<SpellAbility, Object> BASE = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    static SpellAbility baseOf(SpellAbility sa) {
        if (sa == null) { return null; }
        final Object o = BASE.get(sa);
        return o instanceof java.lang.ref.Reference ? (SpellAbility) ((java.lang.ref.Reference<?>) o).get() : (SpellAbility) o;
    }

    static String variantOf(SpellAbility sa) {
        if (sa == null || !sa.hasSVar(VAR)) { return null; }
        final String s = sa.getSVar(VAR);
        return s == null || s.isEmpty() ? null : s;
    }

    static String groupOf(SpellAbility sa) {
        return sa != null && sa.hasSVar(GRP) ? sa.getSVar(GRP) : RlController.key(sa);
    }

    private SpellAbility variant(SpellAbility of, String grp, String label) {
        final SpellAbility v = of.copy();
        v.setActivatingPlayer(player);
        final SpellAbility b0 = baseOf(of);
        final SpellAbility b = b0 != null ? b0 : of;
        BASE.put(v, BASE_WEAK ? new java.lang.ref.WeakReference<>(b) : b);   // [CLEAN13] the card's own ability (activation limits are counted per ability id)
        final String old = variantOf(of);
        v.setSVar(VAR, old == null ? label : old + ";" + label);
        v.setSVar(GRP, grp);
        v.setDescription(of.getDescription() + " [" + label + "]");
        final SpellAbility p = probe.get(of);
        if (p != null) {
            final SpellAbility p2 = p.copy();
            p2.setActivatingPlayer(player);
            probe.put(v, p2);
        }
        return v;
    }

    /** the old list of the card (Card.getAllPossibleAbilities, playable ones) with the variants of every play after it */
    List<SpellAbility> candidates(Card c) {
        final List<SpellAbility> out = new ArrayList<>();
        for (SpellAbility sa : c.getAllPossibleAbilities(player, true)) {
            out.add(sa);
            if (sa.isLandAbility() || sa.isManaAbility() || sa.getPayCosts() == null || sa.getHostCard() == null) { continue; }
            if (!mayVary(sa, c)) { continue; }
            final int n0 = out.size();
            try {
                sa.setActivatingPlayer(player);
                if (expand(sa, out) && out.size() > n0) {
                    out.remove(n0 - 1);         // the plain play cannot be right: its first variant heads the group
                }
            } catch (RuntimeException e) {
                while (out.size() > n0) { out.remove(out.size() - 1); }
                ctl.st.def("VAR_EXPAND_EXCEPTION");
                if (DEBUG) { System.out.println("VARDEBUG expand " + c + " " + e); }
            }
        }
        return out;
    }

    private static final String[] KW = {"Kicker", "Buyback", "Entwine", "Bargain", "Gift", "Strive", "Spree", "Escalate", "Offspring"};

    /**
     * The cheap test before any copy is made (the enumeration runs at every step of every line): a modal ability, X in the
     * mana cost, or a spell whose card has one of the keywords above or an optional-cost static of its own. NOT seen: an
     * optional cost that another permanent gives to a spell (OptionalCost.Generic from a static elsewhere).
     */
    private static boolean mayVary(SpellAbility sa, Card host) {
        if (sa.getApi() == ApiType.Charm || sa.costHasManaX()) { return true; }
        if (!sa.isSpell()) { return false; }
        for (forge.game.keyword.KeywordInterface k : host.getKeywords()) {
            final String o = k.getOriginal();
            for (String w : KW) {
                if (o.startsWith(w)) { return true; }
            }
        }
        for (forge.game.staticability.StaticAbility stAb : host.getStaticAbilities()) {
            if (String.valueOf(stAb.getParam("Mode")).contains("OptionalCost")) { return true; }
        }
        return false;
    }

    /** appends the variants of one play; true = the plain play is to be dropped when a variant exists */
    private boolean expand(SpellAbility base, List<SpellAbility> out) {
        final String grp = RlController.key(base);
        final Card host = base.getHostCard();
        boolean drop = false;
        // A. optional additional costs: all non-empty combinations
        final List<SpellAbility> a = new ArrayList<>();
        a.add(base);
        if (base.isSpell()) {
            final List<OptionalCostValue> ocs = new ArrayList<>();
            for (OptionalCostValue oc : GameActionUtil.getOptionalCostValues(base)) {
                if (OPTKINDS.contains(oc.getType().name())) { ocs.add(oc); }
            }
            final int ocN = Math.min(ocs.size(), 5);
            for (int mask = 1; mask < (1 << ocN); mask++) {
                final List<OptionalCostValue> set = new ArrayList<>();
                for (int i = 0; i < ocN; i++) {
                    if ((mask & (1 << i)) != 0) { set.add(ocs.get(i)); }
                }
                final SpellAbility k = GameActionUtil.addOptionalCosts(base, set);
                k.setActivatingPlayer(player);
                final StringBuilder label = new StringBuilder();
                for (OptionalCostValue oc : set) { label.append(label.length() == 0 ? "" : "+").append(oc.getType().name().toLowerCase(Locale.ROOT)); }
                k.setSVar(VAR, label.toString());
                k.setSVar(GRP, grp);
                k.setDescription(base.getDescription() + " [" + label + "]");
                if (k.canPlay(true)) { a.add(k); }
            }
        }
        // B. mode sets
        final List<SpellAbility> b = new ArrayList<>();
        final boolean spree = host.hasKeyword(Keyword.SPREE);
        for (SpellAbility w : a) {
            if (w.getApi() != ApiType.Charm) { b.add(w); continue; }
            final int n = b.size();
            modes(w, grp, b, spree);
            if (b.size() == n) {
                b.add(n, w);
            } else if (w == base) {
                drop = true;                    // a modal spell with explicit mode sets drops the un-moded base option
            }
        }
        // C. X
        final List<SpellAbility> cc = new ArrayList<>();
        for (SpellAbility w : b) {
            if (w.costHasManaX()) {
                xs(w, grp, cc);
                if (w == base) { drop = true; }
            } else {
                cc.add(w);
            }
        }
        // D. strive: the number of targets
        final int out0 = out.size();
        for (SpellAbility w : cc) {
            final int n = out.size();
            if (host.hasKeyword(Keyword.STRIVE) && w.usesTargeting() && !w.costHasManaX() && w.getApi() != ApiType.Charm) { strive(w, grp, out); }
            if (out.size() == n) {
                if (w != base) { out.add(w); }
            } else if (w == base) {
                drop = true;
            }
        }
        annotateNet(base);
        for (int i = out0; i < out.size(); i++) { annotateNet(out.get(i)); }
        return drop;
    }

    private void annotateNet(SpellAbility v) {
        if (v == null || v.hasSVar("RlNet")) { return; }
        final SpellAbility p = probe.getOrDefault(v, v);
        final Integer net = OurAi.massNet(player, p);
        if (net != null) { v.setSVar("RlNet", String.valueOf(net)); }
    }

    private void modes(SpellAbility w, String grp, List<SpellAbility> list, boolean spree) {
        final Card h = w.getHostCard();
        if (w.isEntwine()) {                        // all modes: nothing to choose, but targets and costs are those of all
            final SpellAbility p = w.copy();
            p.setActivatingPlayer(player);
            p.setSubAbility(null);
            CharmEffect.chainAbilities(p, new ArrayList<>(CharmEffect.makePossibleOptions(p)));
            final Integer net = OurAi.massNet(player, p);
            if (net != null) { w.setSVar("RlNet", String.valueOf(net)); }
            probe.put(w, p);
            return;
        }
        if (w.hasParam("Random") || w.hasParam("Chooser") || w.hasParam("Optional") || w.hasParam("CanRepeatModes") || w.hasParam("Pawprint")) { return; }
        final List<AbilitySub> ch = CharmEffect.makePossibleOptions(w);
        int num = AbilityUtils.calculateAmount(h, w.getParamOrDefault("CharmNum", "1"), w);
        final int min = Math.max(1, w.hasParam("MinCharmNum") ? AbilityUtils.calculateAmount(h, w.getParam("MinCharmNum"), w) : num);
        num = Math.min(num, ch.size());
        // one legal mode: nothing to choose, except for spree (the plain play carries no mode set and no mode cost)
        if (ch.size() < (spree ? 1 : 2) || ch.size() > 10 || min > num) { return; }
        final List<Integer> masks = new ArrayList<>();
        for (int m = 1; m < (1 << ch.size()); m++) {
            final int bits = Integer.bitCount(m);
            if (bits >= min && bits <= num) { masks.add(m); }
        }
        // Main-phase search can exhaust its option budget on single modes. Try more free
        // modes first, still letting the net board evaluation below take precedence.
        // Keep the existing ordering for Spree and other paid modes.
        final boolean bigFirst = spree || (min < num && !h.hasKeyword(Keyword.ESCALATE)
                && ch.stream().noneMatch(mode -> mode.hasParam("ModeCost")));
        masks.sort((x, y) -> bigFirst ? Integer.compare(Integer.bitCount(y), Integer.bitCount(x)) : Integer.compare(Integer.bitCount(x), Integer.bitCount(y)));
        final List<SpellAbility> gen = new ArrayList<>();
        final Map<SpellAbility, SpellAbility> probes = new IdentityHashMap<>();
        final Map<SpellAbility, Integer> nets = new IdentityHashMap<>();
        for (int m : masks) {
            final StringBuilder label = new StringBuilder("modes=");
            for (int i = 0; i < ch.size(); i++) {
                if ((m & (1 << i)) != 0) { label.append(label.length() > 6 ? "+" : "").append(i + 1); }
            }
            final SpellAbility v = variant(w, grp, label.toString());
            final List<AbilitySub> own = CharmEffect.makePossibleOptions(v);
            if (own.size() != ch.size()) { continue; }
            final List<AbilitySub> chosen = new ArrayList<>();
            for (int i = 0; i < own.size(); i++) {
                if ((m & (1 << i)) != 0) { chosen.add(own.get(i)); }
            }
            v.setChosenList(chosen);
            v.setSubAbility(null);
            CharmEffect.chainAbilities(v, new ArrayList<>(chosen));
            final SpellAbility p = v.copy();
            p.setActivatingPlayer(player);
            p.setSubAbility(null);
            CharmEffect.chainAbilities(p, new ArrayList<>(chosen));
            boolean ownHit = false;
            for (SpellAbility x = p; x != null && !ownHit; x = x.getSubAbility()) {
                try { ownHit = x.usesTargeting() && RlController.ownSideOnly(player, x); } catch (RuntimeException e) { ownHit = false; }
            }
            if (ownHit) { continue; }
            final Integer net = OurAi.massNet(player, p);
            if (net != null) { v.setSVar("RlNet", String.valueOf(net)); }
            probes.put(v, p);
            nets.put(v, net != null ? net : 0);
            gen.add(v);
        }
        gen.sort((x, y) -> Integer.compare(nets.get(y), nets.get(x)));
        for (SpellAbility v : gen) {
            probe.put(v, probes.get(v));
            list.add(v);
        }
    }

    private void xs(SpellAbility w, String grp, List<SpellAbility> list) {
        final Cost cost = w.getPayCosts();
        final int xmin = cost != null && cost.getCostMana() != null ? cost.getCostMana().getXMin() : 0;
        final SpellAbility q = (probe.containsKey(w) ? probe.get(w) : w).copy();
        q.setActivatingPlayer(player);
        int max = ComputerUtilMana.determineLeftoverMana(q, player, false);
        final int lo = Math.max(1, xmin);
        Player bestParentTarget = null;
        if (q.usesTargeting() && q.getSubAbility() != null
                && "ParentTarget".equals(q.getSubAbility().getParam("TargetsWithDefinedController"))
                && "X".equals(q.getSubAbility().getParam("TargetMin"))) {
            int bestCand = 0;
            final AbilitySub qSub = q.getSubAbility();
            qSub.setParent(q);
            for (Player op : player.getOpponents()) {
                if (!q.canTarget(op)) { continue; }
                q.resetTargets();
                q.getTargets().add(op);
                final int cands = qSub.getTargetRestrictions() != null ? qSub.getTargetRestrictions().getNumCandidates(qSub) : 0;
                if (cands > bestCand) {
                    bestCand = cands;
                    bestParentTarget = op;
                }
            }
            q.resetTargets();
            max = Math.min(max, bestCand);
        }
        final List<Integer> vals = new ArrayList<>();
        if (max >= lo) {
            vals.add(max);
            int lethal = Integer.MAX_VALUE, tough = 0;
            for (Player o : player.getOpponents()) {
                lethal = Math.min(lethal, o.getLife());
                for (Card cr : o.getCreaturesInPlay()) { tough = Math.max(tough, cr.getNetToughness()); }
            }
            for (int cand : new int[]{lethal, tough, max / 2, lo}) {
                if (cand >= lo && cand < max && !vals.contains(cand)) { vals.add(cand); }
            }
        }
        if (xmin <= 0 && !vals.contains(0) && !uselessZeroX(w)) {
            vals.add(0);
        }
        SearchFix.xvals(vals);   // [VALUE] -Dftab.fix.xvar=1: at most 3 X values (max, one middle, the smallest >= 1), no X=0 when X >= 1 is affordable
        if (vals.isEmpty()) { return; }
        for (int x : vals) {
            final SpellAbility v = variant(w, grp, "X=" + x);
            for (SpellAbility s = v; s != null; s = s.getSubAbility()) { s.setXManaCostPaid(x); }
            SpellAbility p = probe.get(v);
            if (p == null && bestParentTarget != null) {
                p = v.copy();
                p.setActivatingPlayer(player);
                probe.put(v, p);
            }
            if (p != null) {
                for (SpellAbility s = p; s != null; s = s.getSubAbility()) { s.setXManaCostPaid(x); }
                if (bestParentTarget != null) {
                    p.resetTargets();
                    p.getTargets().add(bestParentTarget);
                    if (p.getSubAbility() != null) { p.getSubAbility().setParent(p); }
                }
            }
            final Integer net = OurAi.massNet(player, p != null ? p : v);
            if (net != null) { v.setSVar("RlNet", String.valueOf(net)); }
            list.add(v);
        }
    }

    public static final java.util.concurrent.atomic.AtomicLong SELF_LIB_CAP = new java.util.concurrent.atomic.AtomicLong();
    static boolean selfLibX(SpellAbility w) { return false; }

    /** True when casting spell or activating ability w with X=0 is guaranteed to have zero effect or self-wipe (0/0). */
    static boolean uselessZeroX(SpellAbility w) {
        if (w == null) { return false; }
        try {
            if (w.isSpell()) {
                final Card h = w.getHostCard();
                if (h != null && h.isCreature() && h.getBaseToughness() <= 0 && w.getSubAbility() == null) {
                    return true;
                }
                // Non-creature permanent entering with X counters whose only purpose is a counter-scaled mana ability (e.g. Astral Cornucopia, Everflowing Chalice)
                if (h != null && h.isPermanent() && !h.isCreature() && !h.isLand() && w.getSubAbility() == null) {
                    boolean etbX = false;
                    for (forge.game.keyword.KeywordInterface ki : h.getKeywords()) {
                        final String ko = String.valueOf(ki.getOriginal());
                        if (ko.startsWith("etbCounter:") && ko.endsWith(":X")) { etbX = true; break; }
                    }
                    if (etbX && h.getStaticAbilities().isEmpty() && h.getTriggers().isEmpty() && !h.getManaAbilities().isEmpty()) {
                        return true;
                    }
                }
            }
            if (w.getSubAbility() != null) { return false; }
            if ("X".equals(w.getParam("TargetMin"))) { return true; }
            final ApiType a = w.getApi();
            if (a == null) { return false; }
            switch (a) {
                case AnimateAll: case Animate:
                    return "X".equals(w.getParam("Toughness"));
                case DealDamage: case DamageAll: case Token: case Draw: case GainLife: case LoseLife:
                case PutCounter: case PutCounterAll: case Pump: case PumpAll: case Mill: case Discard:
                    return true;
                default:
                    return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final java.lang.reflect.Field TMIN, TMAX;
    static {
        java.lang.reflect.Field a = null, b = null;
        try {
            a = TargetRestrictions.class.getDeclaredField("minTargets");
            b = TargetRestrictions.class.getDeclaredField("maxTargets");
            a.setAccessible(true);
            b.setAccessible(true);
        } catch (Throwable e) {
            a = null;
            b = null;
        }
        TMIN = a;
        TMAX = b;
    }

    private void strive(SpellAbility w, String grp, List<SpellAbility> list) {
        final TargetRestrictions tr = w.getTargetRestrictions();
        if (tr == null || TMIN == null || TMAX == null) { return; }
        final List<GameEntity> cand = tr.getAllCandidates(w);
        final int lim = Math.min(w.getMaxTargets(), cand.size());
        for (int n = lim; n >= Math.max(1, w.getMinTargets()); n--) {
            final SpellAbility v = variant(w, grp, "targets=" + n);
            final TargetRestrictions t2 = new TargetRestrictions(tr);
            try {
                TMIN.set(t2, String.valueOf(n));
                TMAX.set(t2, String.valueOf(n));
            } catch (IllegalAccessException e) {
                return;
            }
            v.setTargetRestrictions(t2);
            final SpellAbility p = v.copy();
            p.setActivatingPlayer(player);
            p.resetTargets();
            for (int i = 0; i < n; i++) { p.getTargets().add(cand.get(i)); }
            probe.put(v, p);
            list.add(v);
        }
    }

    /**
     * Improvise for a policy seat and its lines: Forge's AI keeps its creatures for combat before its attack and, for
     * improvise, stops there - an artifact creature never pays. Here artifact creatures pay what mana and the other
     * artifacts cannot (generic only, no mana sources).
     */
    static Map<Card, ManaCostShard> improvise(Map<Card, ManaCostShard> chosen, SpellAbility sa, ManaCost manaCost, CardCollectionView untapped, Player ai) {
        try {
            final ManaCostBeingPaid rest = new ManaCostBeingPaid(manaCost);
            for (ManaCostShard sh : chosen.values()) { rest.decreaseShard(sh, 1); }
            if (rest.isPaid() || ComputerUtilMana.canPayManaCost(rest, sa, ai, false)) { return chosen; }
            final Map<Card, ManaCostShard> more = new LinkedHashMap<>(chosen);
            for (Card c : untapped) {
                if (more.containsKey(c) || !c.isArtifact() || !c.isCreature() || !c.getManaAbilities().isEmpty()) { continue; }
                if (rest.getGenericManaAmount() <= 0) { break; }
                more.put(c, ManaCostShard.GENERIC);
                rest.decreaseShard(ManaCostShard.GENERIC, 1);
                if (rest.isPaid() || ComputerUtilMana.canPayManaCost(rest, sa, ai, false)) { return more; }
            }
            return chosen;
        } catch (RuntimeException e) {
            return chosen;
        }
    }

    /** a Forge AI controller for a seat inside a trial or a line: Forge's own answers + the adapter's improvise */
    static PlayerControllerAi lineAi(Game game, Player p, boolean variants) {
        if (!variants) { return new PlayerControllerAi(game, p, p.getLobbyPlayer()); }
        return new PlayerControllerAi(game, p, p.getLobbyPlayer()) {
            @Override
            public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts,
                                                                             boolean creatures, Integer maxReduction) {
                final Map<Card, ManaCostShard> r = super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction);
                return artifacts && !creatures && maxReduction == null ? improvise(r, sa, manaCost, untappedCards, p) : r;
            }
        };
    }
}
