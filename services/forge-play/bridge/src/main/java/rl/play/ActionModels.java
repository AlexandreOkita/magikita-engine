package rl.play;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.phase.Phase;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.io.BufferedReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [FTAB3 2026-11-13] The STEP-WISE action model of agent ACT (rl/act2, notes/rl/act_steps.md section 3) on the engine side:
 * a port of rl/act2/steps.py step_rows + rl/act2/qv.py turn_of on CARD NAMES, so the engine and the parity vectors
 * (data/act2/models/sN.parity.json) go through the same code. One row per (step, candidate next action); PASS is a
 * candidate (kind 5); the model file names its columns and every column is written BY NAME (act2-v1 = 129 columns,
 * v2 = +13; a column the model does not have is skipped, so one class serves s2, s3 and later lists).
 * Card table: data/ftab/act2/cardtab.bin + cardtab.names.tsv (rl/ftab/act2_export.py from ACT's cardtab_v4.npz).
 * No Forge type in here: Act2Live builds the Turn from the game.
 *   java Act2 MODEL.txt PARITY.txt     PARITY.txt from rl/ftab/act2_parity.py
 */
final class Act2 {
    public static final int LAND = 0, CAST = 1, ATTACK = 2, KEEP = 4, PASS = 5, NONE = Integer.MIN_VALUE;
    static final String[] ASTATE = {"turn", "on_play", "mulls", "me_life", "op_life", "me_hand", "op_hand", "me_lands", "op_lands", "me_cre",
        "op_cre", "me_pow", "op_pow", "me_tou", "op_tou", "me_max_pow", "op_max_pow", "me_max_tou", "op_max_tou", "me_pow_evasive",
        "op_pow_evasive", "me_fliers", "op_fliers", "me_nonland", "op_nonland", "me_cmc_sum", "op_cmc_sum", "h_lands", "h_nonlands",
        "h_creatures", "h_cmc", "h_min_cmc", "d_life", "d_pow", "d_cre", "d_hand", "d_lands", "clock_me", "clock_opp", "mb_q_sum", "ob_q_sum",
        "h_q_sum", "mb_cv_n", "ob_cv_n"};   // = Cand.ASTATE = rl/act2/steps.py ASTATE (no Forge class is loaded by this file)
    static final int NS = ASTATE.length;
    static final int F_LAND = 1, F_LANDFACE = 2, F_PURE = 4, F_CRE = 8, F_PERM = 16, F_FLY = 32, F_REACH = 64, F_EVAS = 128, F_BASIC = 256,
        F_TAPPED = 512, F_KNOWN = 1024, F_LFALL = 2048, F_TOK = 4096;
    static final String TABDIR = System.getProperty("ftab.act2.tab", "data/models/card_tables/card_table");

    // ------------------------------------------------------------------ the card table
    static final class CardTab {
        final int rows, width, n0, nc;
        final float[] m;
        final int[] fl;
        final String[] cnames;
        final Map<String, Integer> by = new HashMap<>();
        final int iPow, iTou, iInst, iSorc;

        CardTab(String base) {
            try {
                final ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(TabAgent.modelPath(base + ".bin"))).order(ByteOrder.LITTLE_ENDIAN);
                if (b.getInt() != 0xAC72) { throw new IllegalArgumentException("not an act2 card table: " + base); }
                rows = b.getInt(); width = b.getInt(); n0 = b.getInt();
                m = new float[rows * width];
                b.asFloatBuffer().get(m);
                fl = new int[rows];
                for (int i = 0; i < rows; i++) { fl[i] = (int) m[i * width + 6]; }
                try (BufferedReader r = Files.newBufferedReader(TabAgent.modelPath(base + ".names.tsv"), StandardCharsets.UTF_8)) {
                    cnames = r.readLine().substring(1).split("\t");
                    for (String l = r.readLine(); l != null; l = r.readLine()) {
                        final int t = l.lastIndexOf('\t');
                        if (t > 0) { by.put(l.substring(0, t), Integer.parseInt(l.substring(t + 1))); }
                    }
                }
                nc = cnames.length;
                if (nc + 7 != width) { throw new IllegalArgumentException(base + ": width " + width + " for " + nc + " card columns"); }
                final List<String> cn = Arrays.asList(cnames);
                iPow = cn.indexOf("c_pow"); iTou = cn.indexOf("c_tou"); iInst = cn.indexOf("c_instant"); iSorc = cn.indexOf("c_sorcery");
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("cannot read " + base + ": " + e, e);
            }
        }

        /** cardtab.Tab.by_name: lower case, full name or front face; 0 = no row */
        final Map<String, Integer> seen = new ConcurrentHashMap<>();

        int row(String name) { return seen.computeIfAbsent(name, this::row0); }

        private int row0(String name) {
            final String low = name.toLowerCase(java.util.Locale.ROOT);
            Integer r = by.get(low);
            if (r == null || r == 0) {
                final int k = low.indexOf(" // ");
                r = k > 0 ? by.get(low.substring(0, k)) : null;
            }
            return r == null ? 0 : r;
        }

        /** [FA] twins: a creature that shares its name with another of a different live size has an ALIAS id =
         *  the card's row | k << ZSHIFT (its own candidate, the same row of the tables); z = the row of the tables */
        static int z(int id) { return id > 0 ? id & ZMASK : 0; }
        float mv(int id) { return m[z(id) * width]; }
        float pw(int id) { return m[z(id) * width + 1]; }
        float tg(int id) { return m[z(id) * width + 2]; }
        float q(int id) { return m[z(id) * width + 3]; }
        int cmask(int id) { return (int) m[z(id) * width + 4]; }
        int lmask(int id) { return (int) m[z(id) * width + 5]; }
        boolean is(int id, int flag) { return (fl[z(id)] & flag) != 0; }
        float c(int id, int j) { return m[z(id) * width + 7 + j]; }
        /** the id as the frozen snapshots know it: a token row or an unknown card = 0 */
        int b(int id) { final int r = z(id); return r > 0 && r < n0 ? r : 0; }
        boolean inso(int id) { return c(id, iInst) == 1f || c(id, iSorc) == 1f; }
    }

    private static volatile CardTab tabInst;

    static CardTab tab() {
        CardTab t = tabInst;
        if (t == null) {
            synchronized (Act2.class) {
                if (tabInst == null) { tabInst = new CardTab(TABDIR); }
                t = tabInst;
            }
        }
        return t;
    }

    // ------------------------------------------------------------------ [FWIRE] agent KW's mechanic table (act2-v5)
    /** data/ftab/act2/kwtab.bin + kwtab.names.tsv (rl/ftab/act2_kw_export.py): the 62 k_* columns, the SAME rows as the card table */
    static final class KTab {
        final int rows, nk;
        final float[] m;
        final String[] names;
        final Map<String, Integer> col = new HashMap<>();

        KTab(String base) {
            try {
                final ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(TabAgent.modelPath(base + ".bin"))).order(ByteOrder.LITTLE_ENDIAN);
                if (b.getInt() != 0xAC73) { throw new IllegalArgumentException("not an act2 mechanic table: " + base); }
                rows = b.getInt(); nk = b.getInt();
                m = new float[rows * nk];
                b.asFloatBuffer().get(m);
                names = Files.readAllLines(TabAgent.modelPath(base + ".names.tsv"), StandardCharsets.UTF_8).get(0).split("\t");
                if (names.length != nk || rows != tab().rows) { throw new IllegalArgumentException(base + ": " + rows + " x " + nk + " against the card table's " + tab().rows + " rows"); }
                for (int j = 0; j < nk; j++) { col.put(names[j], j); }
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("cannot read " + base + ": " + e, e);
            }
        }

        int j(String n) { final Integer i = col.get(n); if (i == null) { throw new IllegalStateException("mechanic table without " + n); } return i; }
        float v(int id, int j) { return m[CardTab.z(id) * nk + j]; }
        /** steps.kv: the column is 1 (missing = false) */
        boolean is(int id, int j) { return m[CardTab.z(id) * nk + j] == 1f; }
    }

    private static volatile KTab ktabInst;
    /** [FSL8] act2-v7: the per-colour pips W U B R G of the first face (data/act2/pips_v1.npz -> rl/ftab/act2_pips_export.py), same rows */
    private static volatile KTab ptabInst;

    static KTab ptab() {
        KTab t = ptabInst;
        if (t == null) {
            synchronized (Act2.class) {
                if (ptabInst == null) { ptabInst = new KTab(System.getProperty("ftab.act2.ptab", "data/models/card_tables/mana_pips_table")); }
                t = ptabInst;
            }
        }
        return t;
    }

    static KTab ktab() {
        KTab t = ktabInst;
        if (t == null) {
            synchronized (Act2.class) {
                if (ktabInst == null) { ktabInst = new KTab(System.getProperty("ftab.act2.ktab", "data/models/card_tables/keyword_table")); }
                t = ktabInst;
            }
        }
        return t;
    }

    /** [FWIRE] live=1: the engine's CURRENT values of one creature on the battlefield (Act2Live fills it; null lists = printed values) */
    public static final int ZSHIFT = 22, ZMASK = (1 << ZSHIFT) - 1;
    /** the separator of an alias name: NAME + TWIN + k (k = 1 .. 255), Ids.of gives it the alias id */
    public static final char TWIN = '\u0001';
    public static String twinName(String n, int k) { return n + TWIN + Math.min(255, k); }

    public static final class Lv {
        public float pw, tg;
        public int kw;
    }
    public static final int L_FLY = 1, L_REACH = 2, L_MENACE = 4, L_TRAMPLE = 8, L_DT = 16, L_FS = 32, L_DS = 64, L_LIFE = 128, L_VIG = 256,
        L_HASTE = 512, L_DEF = 1024, L_HEX = 2048, L_INDES = 4096, L_UNBLK = 8192, L_NOBLOCK = 16384, L_EVAS = 32768;
    // the opposing creatures' bits by the two tables (printed values); live=1 sets both families from the engine
    static final int O_FLY = 1, O_REACH = 2, O_DT = 4, O_FS = 8, O_KFLY = 16, O_KREACH = 32, O_KNOBLOCK = 64, O_KINDES = 128;

    /** names of one position -> card ids (qv.Ids): a negative id per unknown name */
    public static final class Ids {
        final Map<String, Integer> id = new HashMap<>();
        final Map<Integer, String> name = new HashMap<>();
        /** false = the model was fitted on the table without token rows (s2, s3): a token is a card without a row */
        final boolean tok;

        Ids(boolean tok) { this.tok = tok; }

        public int of(String n) {
            Integer r = id.get(n);
            if (r == null) {
                final int at = n.indexOf(TWIN);
                int x;
                if (at >= 0) {
                    final int base = of(n.substring(0, at));
                    x = base > 0 ? base | Integer.parseInt(n.substring(at + 1)) << ZSHIFT : 0;
                } else {
                    x = tab().row(n);
                    if (!tok && x >= tab().n0) { x = 0; }
                }
                if (x == 0 || (name.containsKey(x) && !name.get(x).equals(n))) { x = -(id.size() + 1); }
                id.put(n, x);
                name.put(x, n);
                r = x;
            }
            return r;
        }

        public int[] of(List<String> l) {
            final int[] o = new int[l.size()];
            for (int i = 0; i < o.length; i++) { o[i] = of(l.get(i)); }
            return o;
        }
    }

    /** the seat's previous own turn (v2 columns); ids as the frozen snapshots know them (token / unknown = 0) */
    public static final class Hist {
        public final Set<Integer> att = new HashSet<>(), cre = new HashSet<>(), hand = new HashSet<>();
        public int lands;
        public float meLife, opLife;
        /** [FWIRE] mem=1: the DISTINCT names behind att / cre (training counts ids before tokens and unknown cards fold into 0); -1 = the set sizes */
        public int nAtt = -1, nCre = -1;
    }

    /** a position as steps.Turn has it. Parity: the START of the turn + St rolls it forward. Live: the state NOW + the St counters x*. */
    public static final class Turn {
        public final float[] base = new float[NS];
        public int[] hand, pool;
        public int lands0, lmask0, lfBoard;
        public final float[] lcol = new float[5];
        public float[] oppP, oppT;
        public boolean oppAir, lfx;
        public Hist hist;
        // [FWIRE] act2-v4 / v5: the opposing creatures behind oppP / oppT (bits O_*), the own permanents with k_mana_source,
        // the creatures that came this turn and can attack (live: haste as the engine has it)
        public int[] oppIds = new int[0], ownIds = new int[0], poolNew = new int[0];
        /** live=1 only: the bits O_* of the opposing creatures as the engine has them (null = from the tables by oppIds) */
        public int[] oppKw;
        // [FWIRE] live=1 (null / NaN = printed values): my creatures on the battlefield by card id, the mana the engine can produce
        public Map<Integer, Lv> lv;
        public float liveMana = Float.NaN;
        /** [FSL8] live=1: my UNTAPPED lands that make each colour W U B R G now (act2-v7 c_k_col_short, act_steps.md 16.6 ENGINE); null = lcol */
        public float[] lcolNow;
        /** [FA] life20=1: starting life / 20 (Pod.lifeK: 2 at a Commander table). The SCALE columns of the rows (me_life, op_life,
         *  d_life, st_dlife_me, st_dlife_op) are divided by it; base[] and every comparison of power against life stay real */
        public float lifeK = 1f;
    }

    public static final class St {
        public int phase, land = NONE;
        public boolean ldone;
        /** [FTAB4, ACT contract act_steps.md 9] a land arrived in hand mid-turn, none played: the land step is run again */
        public boolean reopen;
        public final List<Integer> casts = new ArrayList<>(), atts = new ArrayList<>();
        // live mode: what was done earlier this turn and is ALREADY in the Turn's state
        public int xCast, xCastCre;
        public float xSpent;
        public boolean xLand;
        /** [ENG2 11-14] u1 (act2-v8 + ot_* + u_dk): u_dk = 0 own turn / 2 opponent's turn; st_blk_n / st_unblk = after blocks only (NaN otherwise) */
        public int udk;
        public float blkN = Float.NaN, unblk = Float.NaN;

        /** [FWIRE] steps.St.copy (the plan of the order layer is rolled on copies) */
        public St copy() {
            final St s = new St();
            s.phase = phase; s.land = land; s.ldone = ldone; s.reopen = reopen;
            s.casts.addAll(casts); s.atts.addAll(atts);
            s.xCast = xCast; s.xCastCre = xCastCre; s.xSpent = xSpent; s.xLand = xLand;
            s.udk = udk; s.blkN = blkN; s.unblk = unblk;
            return s;
        }
    }

    /** [FWIRE] steps.apply: the state after one action; null = the turn is passed. (reopen: the reopened land step closes with its answer) */
    public static St apply(Turn tu, St st, int kind, int card) {
        final boolean lstep = landStep(tu, st);
        final St s = st.copy();
        if (kind == LAND) { s.land = card; s.ldone = true; s.reopen = false; }
        else if (kind == CAST) { s.casts.add(card); }
        else if (kind == ATTACK) { s.atts.add(card); s.phase = 1; }
        else if (lstep) { s.ldone = true; s.reopen = false; }
        else if (s.phase == 1) { s.phase = 2; }
        else { return null; }
        return s;
    }

    public static final class Rows {
        public int[] kind, card;
        public float[][] x;
        public double[] p;
        public boolean landStep;

        public int n() { return kind.length; }
        public int find(int k, int c) {
            for (int i = 0; i < kind.length; i++) { if (kind[i] == k && (k == PASS || card[i] == c)) { return i; } }
            return -1;
        }
        public double pass() { return p[kind.length - 1]; }
        public double stopCast() { return stopCast(null); }
        public double stopCast(Act2 m) {
            final double ma = m == null ? 0.2 : m.mAtt, mc = m == null ? 0.0 : m.mCast;
            double s = p[kind.length - 1];
            for (int i = 0; i < kind.length - 1; i++) {
                if (kind[i] == ATTACK) { s = Math.max(s, p[i] - ma); }
            }
            return s + mc;
        }
    }

    // ------------------------------------------------------------------ the model
    public final Trees trees;
    public final int w;
    private final Map<String, Integer> ix = new HashMap<>();
    private final int[] sIx = new int[NS], cIx;
    public double mAtt = 0.2, mCast = 0.0;
    private static final Map<String, Act2> CACHE = new ConcurrentHashMap<>();
    static final ThreadLocal<Boolean> SKIP_SCORE = new ThreadLocal<>();

    public static Act2 get(String path) { return CACHE.computeIfAbsent(path, Act2::new); }

    // [FWIRE] the ORDER layer (act_steps.md 14.4; null = none), live=1 (the engine's current values of the permanents) and the
    // appended lists: v4 = the model has c_haste_new (haste pool rule), v5 = it has the k_* columns
    public final Trees ord;
    final int[] ordSrc;
    public final boolean live, v4, v5;
    /** [FWIRE] mem=1: the previous own turn is closed at its cleanup (VSKEW D1); mask=1: rows only for actions the engine offers (D2, D4) */
    public final boolean mem, mask;
    /** [FA] life20 (@life1 / -Dftab.act2.life20=1): Act2Live sets Turn.lifeK at a table that starts above 20 life (pods_team.md 2) */
    public final boolean life20;
    /** [FA] twin (@twin0 / -Dftab.act2.twin=0 = off; on by default, acts under live=1 only): Act2Live gives same-named creatures
     *  of different live size / keywords their own attack candidate (alias ids) */
    public final boolean twin;
    public final String spec;
    private final int[] kIx;
    static final String[] OEXT = {"o_p", "o_p_pass", "o_n_grp", "o_grp_att", "o_grp_cast", "o_grp_mv", "o_mana_after", "o_mv_rank", "o_p_rank",
        "o_att_p_max", "o_grp_cre"};
    /** 0 real decisions, 1 order layer consulted, 2 it changed the first action, 3 real decisions with a haste creature cast this
     *  turn in the pool, 4 of them with its score above PASS + the attack margin, 5 plans rolled, 6 plan steps, 7 real decisions
     *  before combat with an attack candidate, 8 changed: attack -> cast first, 9 changed: cast -> attack first, 10 cast -> other cast */
    public final java.util.concurrent.atomic.AtomicLongArray cnt = new java.util.concurrent.atomic.AtomicLongArray(16);

    /** the value of the key act= when the order layer / live are separate keys: BASE[@ORDER][@live1] */
    public static String spec(String act, String ordName, String liveVal) {
        if (act == null) { return null; }
        final boolean txt = act.endsWith(".txt");
        String s = txt ? act.substring(0, act.length() - 4) : act;
        if (ordName != null && !ordName.isEmpty() && !"0".equals(ordName)) { s += "@" + ordName; }
        if ("1".equals(liveVal)) { s += "@live1"; }
        return txt ? s + ".txt" : s;
    }

    static boolean on1(String v) { return v != null && (v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on")); }

    private Act2(String path0) {
        // 'DIR/BASE@ORDER@live1.txt': the base model's dump is DIR/BASE.txt, the order model's DIR/ORDER.txt
        final int sl = Math.max(path0.lastIndexOf('/'), path0.lastIndexOf('\\'));
        final String dir = path0.substring(0, sl + 1), file = path0.substring(sl + 1);
        final String[] part = (file.endsWith(".txt") ? file.substring(0, file.length() - 4) : file).split("@");
        final String path = dir + part[0] + ".txt";
        String on = null;
        boolean lv = false, me = false, mk = false, l20 = on1(System.getProperty("ftab.act2.life20", "0")),
            tw = on1(System.getProperty("ftab.act2.twin", "1"));
        for (int i = 1; i < part.length; i++) {
            if (part[i].startsWith("live")) { lv = part[i].equals("live1") || part[i].equals("live"); }
            else if (part[i].equals("mem1") || part[i].equals("mem0")) { me = part[i].equals("mem1"); }
            else if (part[i].equals("mask1") || part[i].equals("mask0")) { mk = part[i].equals("mask1"); }
            else if (part[i].equals("life1") || part[i].equals("life0")) { l20 = part[i].equals("life1"); }
            else if (part[i].equals("twin1") || part[i].equals("twin0")) { tw = part[i].equals("twin1"); }
            else if (!part[i].isEmpty() && !part[i].equals("0")) { on = part[i]; }
        }
        live = lv; mem = me; mask = mk; life20 = l20; twin = tw && lv;
        spec = part[0] + (on == null ? "" : "@" + on) + (lv ? "@live1" : "") + (me ? "@mem1" : "") + (mk ? "@mask1" : "");
        trees = Trees.get(path);
        w = trees.nFeatures;
        ord = on == null ? null : Trees.get(dir + on + ".txt");
        for (int i = 0; i < w; i++) { ix.put(trees.names[i], i); }
        for (int i = 0; i < NS; i++) { sIx[i] = ix("s_" + ASTATE[i]); }
        final CardTab t = tab();
        cIx = new int[t.nc];
        for (int j = 0; j < t.nc; j++) { cIx[j] = ix(t.cnames[j]); }
        if (ix("c_kind") < 0 || ix("st_phase") < 0) { throw new IllegalArgumentException(path + " is not an act2 model"); }
        // the margins of the hand-over (sl5: ATTACK .1, CAST 0; sl6: .2, -.1). The player reads "att" itself; "cast" is read here
        try {
            final String js = new String(Files.readAllBytes(TabAgent.modelPath(path.replace(".txt", ".handover.json"))), StandardCharsets.UTF_8);
            final java.util.regex.Matcher ma = java.util.regex.Pattern.compile("\"att\":\\s*([0-9.eE+-]+)").matcher(js);
            if (ma.find()) { mAtt = Double.parseDouble(ma.group(1)); }
            final java.util.regex.Matcher mc = java.util.regex.Pattern.compile("\"cast\":\\s*([0-9.eE+-]+)").matcher(js);
            if (mc.find()) { mCast = Double.parseDouble(mc.group(1)); }
        } catch (java.io.IOException | RuntimeException e) {
            // no hand-over file: the defaults
        }
        v4 = ix("c_haste_new") >= 0;
        v5 = ix("k_flying") >= 0;
        if (v5) {
            final KTab kt = ktab();
            kIx = new int[kt.nk];
            for (int j = 0; j < kt.nk; j++) { kIx[j] = ix(kt.names[j]); }
            K_FLY = kt.j("k_flying"); K_REACH = kt.j("k_reach"); K_MEN = kt.j("k_menace"); K_UNB = kt.j("k_unblockable"); K_TRA = kt.j("k_trample");
            K_NOBLOCK = kt.j("k_cant_block"); K_INDES = kt.j("k_indestructible"); K_MSRC = kt.j("k_mana_source"); K_INST = kt.j("k_instant_speed");
            K_DMGN = kt.j("k_rm_damage_n"); K_MINN = kt.j("k_rm_minus_n"); K_DMG = kt.j("k_rm_damage"); K_X = kt.j("k_x_cost"); K_XN = kt.j("k_x_count");
            K_DESTROY = kt.j("k_rm_destroy"); K_EXILE = kt.j("k_rm_exile"); K_BOUNCE = kt.j("k_rm_bounce"); K_PACIFY = kt.j("k_rm_pacify");
            K_FIGHT = kt.j("k_rm_fight"); K_KICK = kt.j("k_kicker"); K_KICKC = kt.j("k_kicker_cost"); K_SWEEP = kt.j("k_rm_sweeper");
        } else { kIx = new int[0]; }
        v6 = v5 && ix("st_k_all_margin") >= 0;
        v7 = v5 && ix("c_k_col_short") >= 0;
        if (v7) {
            final KTab kt = ktab();
            K_FLASH = kt.j("k_flash"); K_RMINST = kt.j("k_removal_instant"); K_TRICK = kt.j("k_trick"); K_COUNTER = kt.j("k_counterspell");
            ptab();
        }
        final List<String> cn = Arrays.asList(t.cnames);
        iDt = cn.indexOf("c_deathtouch"); iStrike = cn.indexOf("c_strike"); iHaste = cn.indexOf("c_haste");
        fCKind = ix("c_kind"); fCNCands = ix("c_n_cands"); fCCreature = ix("c_creature"); fCLand = ix("c_land");
        fCInstant = ix("c_instant"); fCSorcery = ix("c_sorcery"); fCUnknown = ix("c_unknown"); fCLfall = ix("c_lfall");
        fCToken = ix("c_token"); fCCopies = ix("c_copies"); fCHeld = ix("c_held"); fCHeldAff = ix("c_held_aff");
        fCAffordable = ix("c_affordable"); fCManaLeft = ix("c_mana_left"); fCAffLand = ix("c_aff_land"); fCOffColors = ix("c_off_colors");
        fCKRmHits = ix("c_k_rm_hits"); fCKRmBest = ix("c_k_rm_best"); fCKKickAff = ix("c_k_kick_aff"); fCKXRoom = ix("c_k_x_room");
        fCKSweepGain = ix("c_k_sweep_gain"); fCKKeepsOpen = ix("c_k_keeps_open"); fCKDmgMinusLife = ix("c_k_dmg_minus_life");
        fCKColShort = ix("c_k_col_short"); fCKColOk = ix("c_k_col_ok"); fCLandNew = ix("c_land_new"); fCLandFix = ix("c_land_fix");
        fCLandEnables = ix("c_land_enables"); fCLandNcol = ix("c_land_ncol"); fCLandTapped = ix("c_land_tapped");
        fCLandSpell = ix("c_land_spell"); fCLandBasic = ix("c_land_basic"); fCLandNeed = ix("c_land_need"); fCLandHave = ix("c_land_have");
        fCAttPrev = ix("c_att_prev"); fCCreNew = ix("c_cre_new"); fCHasteNew = ix("c_haste_new"); fCKFree = ix("c_k_free");
        fCKTrampleOver = ix("c_k_trample_over"); fCPowMinusOppMaxtou = ix("c_pow_minus_opp_maxtou"); fCTouMinusOppMaxpow = ix("c_tou_minus_opp_maxpow");
        fCOppCanKill = ix("c_opp_can_kill"); fCOppDies = ix("c_opp_dies"); fCOppWalls = ix("c_opp_walls"); fCEvasiveFree = ix("c_evasive_free");
        fCPow = ix("c_pow"); fCTou = ix("c_tou"); fCStrike = ix("c_strike");
        fSTurn = ix("s_turn"); fSOnPlay = ix("s_on_play"); fSMulls = ix("s_mulls"); fSMeHand = ix("s_me_hand");
        fSHLands = ix("s_h_lands"); fSHNonlands = ix("s_h_nonlands"); fSHCreatures = ix("s_h_creatures"); fSHCmc = ix("s_h_cmc");
        fSHMinCmc = ix("s_h_min_cmc"); fMNColors = ix("m_n_colors"); fMCheap = ix("m_cheap"); fStPhase = ix("st_phase"); fUDk = ix("u_dk");
        liveKwIx = new int[LIVE_KW.length][];
        for (int b = 0; b < LIVE_KW.length; b++) {
            liveKwIx[b] = new int[LIVE_KW[b].length];
            for (int k = 0; k < LIVE_KW[b].length; k++) { liveKwIx[b][k] = ix(LIVE_KW[b][k]); }
        }
        if (ord == null) { ordSrc = null; } else {
            ordSrc = new int[ord.nFeatures];
            for (int i = 0; i < ordSrc.length; i++) {
                final int b = ix(ord.names[i]), e = Arrays.asList(OEXT).indexOf(ord.names[i]);
                if (b < 0 && e < 0) { throw new IllegalArgumentException("order model " + on + ": column " + ord.names[i] + " is neither in " + part[0] + " nor an order column"); }
                ordSrc[i] = b >= 0 ? b : -(e + 1);
            }
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (cnt.get(0) > 0) { System.out.println(stat()); } }));
    }

    private int K_FLY, K_REACH, K_MEN, K_UNB, K_TRA, K_NOBLOCK, K_INDES, K_MSRC, K_INST, K_DMGN, K_MINN, K_DMG, K_X, K_XN, K_DESTROY, K_EXILE, K_BOUNCE,
        K_PACIFY, K_FIGHT, K_KICK, K_KICKC, K_SWEEP;
    /** [FSL8] act2-v6 (act_steps.md 16.3: lethal on board) / act2-v7 (16.6: held instants, colour-castable) - read by column name */
    public final boolean v6, v7;
    private int K_FLASH = -1, K_RMINST = -1, K_TRICK = -1, K_COUNTER = -1;
    private final int iDt, iStrike, iHaste;
    private final int fCKind, fCNCands, fCCreature, fCLand, fCInstant, fCSorcery, fCUnknown, fCLfall, fCToken, fCCopies,
        fCHeld, fCHeldAff, fCAffordable, fCManaLeft, fCAffLand, fCOffColors, fCKRmHits, fCKRmBest, fCKKickAff, fCKXRoom,
        fCKSweepGain, fCKKeepsOpen, fCKDmgMinusLife, fCKColShort, fCKColOk, fCLandNew, fCLandFix, fCLandEnables, fCLandNcol,
        fCLandTapped, fCLandSpell, fCLandBasic, fCLandNeed, fCLandHave, fCAttPrev, fCCreNew, fCHasteNew, fCKFree, fCKTrampleOver,
        fCPowMinusOppMaxtou, fCTouMinusOppMaxpow, fCOppCanKill, fCOppDies, fCOppWalls, fCEvasiveFree, fCPow, fCTou, fCStrike,
        fSTurn, fSOnPlay, fSMulls, fSMeHand, fSHLands, fSHNonlands, fSHCreatures, fSHCmc, fSHMinCmc, fMNColors, fMCheap, fStPhase, fUDk;
    private final int[][] liveKwIx;

    public String stat() {
        final long r = Math.max(1, cnt.get(0)), c = Math.max(1, cnt.get(1));
        return String.format(java.util.Locale.ROOT, "ACT2STAT act=%s real_decisions=%d order_consulted=%d (%.1f%%) order_changed_first_action=%d (%.1f%% of consulted, %.2f%% of"
            + " decisions; attack->cast first %d, cast->attack first %d, other %d) plans=%d plan_steps=%d haste_new_in_pool=%d haste_new_attack_scored=%d (%.1f%%)"
            + " precombat_with_attack_candidate=%d mask: steps=%d top_row_not_offered=%d (%.1f%%) rows_removed=%d", spec, cnt.get(0), cnt.get(1), 100.0 * cnt.get(1) / r, cnt.get(2), 100.0 * cnt.get(2) / c, 100.0 * cnt.get(2) / r,
            cnt.get(8), cnt.get(9), cnt.get(10), cnt.get(5), cnt.get(6), cnt.get(3), cnt.get(4), 100.0 * cnt.get(4) / Math.max(1, cnt.get(3)), cnt.get(7),
            cnt.get(13), cnt.get(11), 100.0 * cnt.get(11) / Math.max(1, cnt.get(13)), cnt.get(12))
            + " | all models of the JVM: token_copy_as_card=" + Act2Live.FIX.get(0) + " positions_with_own_spell_on_stack=" + Act2Live.FIX.get(1) + " (spells " + Act2Live.FIX.get(2) + ")"
            + " reequip_filtered=" + Tab.G_REEQUIP.get() + " line_timeouts=" + Lines.LINE_TIMEOUTS.get() + " line_errors=" + Tab.G_LINE_ERR.get() + " lookahead_sections=" + Lines.SIM_OPENED.get() + " inline_attack_invalid=" + Lines.ATK_INVALID;
    }

    public Ids ids() { return new Ids(ix("c_token") >= 0); }

    int ix(String n) { final Integer i = ix.get(n); return i == null ? -1 : i; }

    private void set(float[] x, String n, double v) { final int i = ix(n); if (i >= 0) { x[i] = (float) v; } }
    private static void setI(float[] x, int i, double v) { if (i >= 0) { x[i] = (float) v; } }

    static int sx(String n) { for (int i = 0; i < NS; i++) { if (ASTATE[i].equals(n)) { return i; } } throw new IllegalStateException(n); }
    static final int S_TURN = sx("turn"), S_ONPLAY = sx("on_play"), S_MULLS = sx("mulls"), S_MELIFE = sx("me_life"), S_OPLIFE = sx("op_life"),
        S_MEHAND = sx("me_hand"), S_OPHAND = sx("op_hand"), S_MELANDS = sx("me_lands"), S_OPLANDS = sx("op_lands"), S_MECRE = sx("me_cre"),
        S_OPCRE = sx("op_cre"), S_MEPOW = sx("me_pow"), S_OPPOW = sx("op_pow"), S_METOU = sx("me_tou"), S_MEMAXP = sx("me_max_pow"),
        S_MEMAXT = sx("me_max_tou"), S_OPMAXT = sx("op_max_tou"), S_MEEVAS = sx("me_pow_evasive"), S_MEFLY = sx("me_fliers"), S_MENONL = sx("me_nonland"),
        S_MECMC = sx("me_cmc_sum"), S_HLANDS = sx("h_lands"), S_HNONL = sx("h_nonlands"), S_HCRE = sx("h_creatures"), S_HCMC = sx("h_cmc"),
        S_HMIN = sx("h_min_cmc"), S_DLIFE = sx("d_life"), S_DPOW = sx("d_pow"), S_DCRE = sx("d_cre"), S_DHAND = sx("d_hand"),
        S_DLANDS = sx("d_lands"), S_CLME = sx("clock_me"), S_CLOP = sx("clock_opp"), S_MBQ = sx("mb_q_sum"), S_OBQ = sx("ob_q_sum"),
        S_HQ = sx("h_q_sum"), S_MBN = sx("mb_cv_n"), S_OBN = sx("ob_cv_n");
    static final int[] LIFE_SCALE = {S_MELIFE, S_OPLIFE, S_DLIFE};

    static float clock(float life, float power) {
        if (!(life > 0)) { return life == life ? 0f : Float.NaN; }
        if (!(power > 0)) { return 20f; }
        return (float) Math.min(20.0, Math.ceil(life / power));
    }

    /** qv.turn_of: the position from name lists. opLands = their land count. turn = 2 * own turn number - (1 on the play). */
    public static Turn turn(Ids ids, int turnN, boolean onPlay, int mulls, List<String> hand, List<String> myLands, List<String> myCre,
            List<String> myOther, int opLands, List<String> opCre, List<String> opOther, float meLife, float opLife, int opHand,
            List<String> pool, Hist hist) {
        return turn(ids, turnN, onPlay, mulls, hand, myLands, myCre, myOther, opLands, opCre, opOther, meLife, opLife, opHand, pool, hist, null, null);
    }

    /** [FWIRE] the same with live=1: myLv / opLv = the engine's current values of myCre / opCre (same order); null = printed values */
    public static Turn turn(Ids ids, int turnN, boolean onPlay, int mulls, List<String> hand, List<String> myLands, List<String> myCre,
            List<String> myOther, int opLands, List<String> opCre, List<String> opOther, float meLife, float opLife, int opHand,
            List<String> pool, Hist hist, List<Lv> myLv, List<Lv> opLv) {
        final CardTab t = tab();
        final Turn tu = new Turn();
        final float[] s = tu.base;
        Arrays.fill(s, Float.NaN);
        s[S_TURN] = 2 * turnN - (onPlay ? 1 : 0);
        s[S_ONPLAY] = onPlay ? 1 : 0;
        s[S_MULLS] = mulls;
        s[S_MELIFE] = meLife; s[S_OPLIFE] = opLife;
        s[S_OPHAND] = opHand;
        int lfb = 0;
        final List<Float> op = new ArrayList<>(), ot = new ArrayList<>();
        final List<Integer> oi = new ArrayList<>(), okw = new ArrayList<>(), own = new ArrayList<>();
        final Map<Integer, Lv> lvm = new HashMap<>();
        for (int side = 0; side < 2; side++) {
            final List<String> cl = side == 0 ? myCre : opCre, ol = side == 0 ? myOther : opOther;
            final int o = side;   // every op_ column is the me_ column + 1 in ASTATE
            float pw = 0, tg = 0, mp = 0, mt = 0, ev = 0, cmc = 0, q = 0;
            int fly = 0, qn = 0;
            final List<Lv> ll = side == 0 ? myLv : opLv;
            int li = 0;
            for (String n : cl) {
                final int raw = ids.of(n), c = t.b(raw);
                final Lv l = ll == null ? null : ll.get(li++);
                cmc += t.mv(c);
                if (t.q(c) == t.q(c)) { q += t.q(c); qn++; }
                if (side == 0 && t.is(c, F_LFALL)) { lfb++; }
                if (side == 0) { own.add(c); }
                if (l != null) {
                    // [FWIRE] live=1: every creature (tokens and cards without a row too) with the engine's current size and keywords
                    pw += l.pw; tg += l.tg; mp = Math.max(mp, l.pw); mt = Math.max(mt, l.tg);
                    if ((l.kw & L_FLY) != 0) { fly++; }
                    if ((l.kw & L_EVAS) != 0) { ev += l.pw; }
                    if (side == 0) { lvm.putIfAbsent(raw, l); } else {
                        if ((l.kw & (L_FLY | L_REACH)) != 0) { tu.oppAir = true; }
                        op.add(l.pw); ot.add(l.tg); oi.add(c);
                        okw.add(((l.kw & L_FLY) != 0 ? O_FLY | O_KFLY : 0) | ((l.kw & L_REACH) != 0 ? O_REACH | O_KREACH : 0) | ((l.kw & L_DT) != 0 ? O_DT : 0)
                            | ((l.kw & (L_FS | L_DS)) != 0 ? O_FS : 0) | ((l.kw & L_NOBLOCK) != 0 ? O_KNOBLOCK : 0) | ((l.kw & L_INDES) != 0 ? O_KINDES : 0));
                    }
                    continue;
                }
                pw += t.pw(c); tg += t.tg(c); mp = Math.max(mp, t.pw(c)); mt = Math.max(mt, t.tg(c));
                if (t.is(c, F_FLY)) { fly++; }
                if (t.is(c, F_EVAS)) { ev += t.pw(c); }
                if (side == 1 && t.is(c, F_KNOWN) && t.is(c, F_CRE)) {
                    if (t.is(c, F_FLY) || t.is(c, F_REACH)) { tu.oppAir = true; }
                    if (t.c(c, t.iPow) == t.c(c, t.iPow)) { op.add(t.c(c, t.iPow)); ot.add(t.c(c, t.iTou)); oi.add(c); }
                }
            }
            if (side == 0) { for (String n : ol) { own.add(t.b(ids.of(n))); } }
            for (String n : ol) {
                final int c = t.b(ids.of(n));
                cmc += t.mv(c);
                if (t.q(c) == t.q(c)) { q += t.q(c); qn++; }
                if (side == 0 && t.is(c, F_LFALL)) { lfb++; }
            }
            s[S_MELANDS + o] = side == 0 ? myLands.size() : opLands;
            s[S_MECRE + o] = cl.size();
            s[S_MEPOW + o] = pw; s[S_METOU + o] = tg; s[S_MEMAXP + o] = mp; s[S_MEMAXT + o] = mt;
            s[S_MEFLY + o] = fly; s[S_MEEVAS + o] = ev;
            s[S_MENONL + o] = cl.size() + ol.size();
            s[S_MECMC + o] = cmc;
            s[side == 0 ? S_MBQ : S_OBQ] = q;
            s[side == 0 ? S_MBN : S_OBN] = qn;
        }
        s[S_DLIFE] = s[S_MELIFE] - s[S_OPLIFE];
        s[S_DPOW] = s[S_MEPOW] - s[S_OPPOW];
        s[S_DCRE] = s[S_MECRE] - s[S_OPCRE];
        s[S_CLME] = clock(s[S_OPLIFE], s[S_MEPOW]);
        s[S_CLOP] = clock(s[S_MELIFE], s[S_OPPOW]);
        for (String n : myLands) {
            final int l = t.lmask(ids.of(n));
            tu.lmask0 |= l;
            for (int b = 0; b < 5; b++) { tu.lcol[b] += l >> b & 1; }
        }
        tu.lands0 = myLands.size();
        tu.lfBoard = lfb;
        tu.hand = ids.of(hand);
        tu.pool = ids.of(pool);
        tu.oppP = new float[op.size()]; tu.oppT = new float[op.size()];
        for (int i = 0; i < op.size(); i++) { tu.oppP[i] = op.get(i); tu.oppT[i] = ot.get(i); }
        tu.oppIds = new int[oi.size()];
        for (int i = 0; i < oi.size(); i++) { tu.oppIds[i] = oi.get(i); }
        tu.ownIds = new int[own.size()];
        for (int i = 0; i < own.size(); i++) { tu.ownIds[i] = own.get(i); }
        if (opLv != null) { tu.oppKw = new int[okw.size()]; for (int i = 0; i < okw.size(); i++) { tu.oppKw[i] = okw.get(i); } }
        if (myLv != null) { tu.lv = lvm; }
        tu.hist = hist;
        boolean lff = false, hl = false;
        for (int c : tu.hand) {
            if (c > 0 && t.is(c, F_LFALL) && !t.is(c, F_PURE) && t.mv(c) <= tu.lands0) { lff = true; }
            if (t.is(c, F_LANDFACE)) { hl = true; }
        }
        tu.lfx = lff && hl;
        return tu;
    }

    /** steps.start: the land decision is open only when the hand holds a land */
    public static St start(Turn tu) {
        final St st = new St();
        st.ldone = true;
        for (int c : tu.hand) { if (tab().is(c, F_LANDFACE)) { st.ldone = false; } }
        return st;
    }

    public static boolean landStep(Turn tu, St st) {
        return !tu.lfx && !st.ldone && (st.reopen || (st.phase == 0 && st.casts.isEmpty() && st.atts.isEmpty() && st.xCast == 0));
    }

    private static List<Integer> minus(int[] full, List<Integer> taken) {
        final List<Integer> o = new ArrayList<>(full.length);
        for (int c : full) { o.add(c); }
        for (Integer c : taken) { o.remove(c); }
        return o;
    }

    private static List<Integer> distinct(List<Integer> l) {
        final List<Integer> o = new ArrayList<>();
        for (Integer c : l) { if (!o.contains(c)) { o.add(c); } }
        return o;
    }

    /** copies by the card's row: twins (alias ids) are copies of one card, as in training */
    private static int countZ(List<Integer> l, int c) {
        if (c <= 0) { return count(l, c); }
        int n = 0;
        for (int v : l) { if (CardTab.z(v) == CardTab.z(c)) { n++; } }
        return n;
    }

    private static int count(List<Integer> l, int c) { int n = 0; for (int v : l) { if (v == c) { n++; } } return n; }

    /** steps.step_rows without the legality filter (a row does not depend on which other candidates are legal): every
     *  candidate of the step, PASS last, scored. */
    public Rows rows(Turn tu, St st) {
        final CardTab t = tab();
        final List<Integer> taken = new ArrayList<>();
        if (st.land != NONE) { taken.add(st.land); }
        taken.addAll(st.casts);
        final List<Integer> hand = minus(tu.hand, taken);
        final boolean lp = st.land != NONE || st.xLand;
        final int lands = tu.lands0 + (st.land != NONE ? 1 : 0);
        final int lmask = tu.lmask0 | (st.land != NONE ? t.lmask(st.land) : 0);
        float spent = st.xSpent;
        for (int c : st.casts) { spent += t.mv(c); }
        // [FWIRE] live=1: the mana the engine can produce NOW (what was spent before is already in it); the plan's land and casts on top
        final float mana = tu.liveMana == tu.liveMana ? tu.liveMana + (st.land != NONE ? 1 : 0) - (spent - st.xSpent) : lands - spent;
        final boolean main = st.phase != 1, lstep = landStep(tu, st);
        final List<Integer> hLf = new ArrayList<>(), hCast = new ArrayList<>();
        final float[] s = tu.base.clone();
        int hLands = 0, hNonl = 0, hCre = 0;
        float hCmc = 0, hMin = Float.MAX_VALUE, hQ = 0;
        for (int c : hand) {
            if (t.is(c, F_LANDFACE)) { hLf.add(c); }
            if (!t.is(c, F_PURE)) { hCast.add(c); }
            if (t.is(c, F_LAND)) { hLands++; } else {
                hNonl++;
                if (t.is(c, F_CRE)) { hCre++; }
                hCmc += t.mv(c); hMin = Math.min(hMin, t.mv(c));
                if (t.q(c) == t.q(c)) { hQ += t.q(c); }
            }
        }
        final int landAvail = (!hLf.isEmpty() && !st.ldone && (lstep || (tu.lfx && main))) ? 1 : 0;
        final List<Integer> pool = new ArrayList<>();
        if (st.phase <= 1) {
            for (int c : tu.pool) { pool.add(c); }
            if (v4) {
                // [FWIRE] act2-v4: a haste creature that came this turn joins the attack pool (live: the engine's word; in a plan: c_haste)
                for (int c : tu.poolNew) { pool.add(c); }
                for (int c : st.casts) { if (c > 0 && t.is(c, F_CRE) && t.c(c, iHaste) == 1f) { pool.add(c); } }
            }
            for (Integer c : st.atts) { pool.remove(c); }
        }
        s[S_MEHAND] = hand.size();
        s[S_DHAND] = hand.size() - s[S_OPHAND];
        s[S_MELANDS] = lands;
        s[S_DLANDS] = lands - s[S_OPLANDS];
        s[S_HLANDS] = hLands; s[S_HNONL] = hNonl; s[S_HCRE] = hCre; s[S_HCMC] = hCmc; s[S_HMIN] = hNonl > 0 ? hMin : -1; s[S_HQ] = hQ;
        int lfBoard = tu.lfBoard, castCre = st.xCastCre;
        boolean anyCre = false;
        for (int c : st.casts) {
            if (t.is(c, F_CRE)) { castCre++; }
            if (!t.is(c, F_PERM)) { continue; }
            if (t.is(c, F_LFALL)) { lfBoard++; }
            s[S_MENONL] += 1; s[S_MECMC] += t.mv(c);
            if (t.q(c) == t.q(c)) { s[S_MBQ] += t.q(c); s[S_MBN] += 1; }
            if (t.is(c, F_CRE)) {
                anyCre = true;
                s[S_MECRE] += 1; s[S_MEPOW] += t.pw(c); s[S_METOU] += t.tg(c);
                s[S_MEMAXP] = s[S_MEMAXP] == s[S_MEMAXP] ? Math.max(s[S_MEMAXP], t.pw(c)) : t.pw(c);
                s[S_MEMAXT] = s[S_MEMAXT] == s[S_MEMAXT] ? Math.max(s[S_MEMAXT], t.tg(c)) : t.tg(c);
                if (t.is(c, F_FLY)) { s[S_MEFLY] += 1; }
                if (t.is(c, F_EVAS)) { s[S_MEEVAS] += t.pw(c); }
            }
        }
        if (anyCre) {
            s[S_DPOW] = s[S_MEPOW] - s[S_OPPOW];
            s[S_DCRE] = s[S_MECRE] - s[S_OPCRE];
            s[S_CLME] = clock(s[S_OPLIFE], s[S_MEPOW]);
        }
        final List<Integer> cLand = landAvail == 1 ? distinct(hLf) : new ArrayList<>();
        final List<Integer> cCast = (main && !lstep) ? distinct(hCast) : new ArrayList<>();
        final List<Integer> cAtt = (st.phase <= 1 && !lstep) ? distinct(pool) : new ArrayList<>();
        final int nAll = cLand.size() + cCast.size() + cAtt.size(), n = nAll + 1;
        int aff = 0, affl = 0, lfHand = 0, affP = 0, affI = 0, affS = 0;
        float maxAff = -1, attPow = 0;
        for (int c : hCast) {
            final float mv = t.mv(c);
            if (mv <= mana) {
                aff++;
                if (t.is(c, F_LFALL)) { lfHand++; }
                // act2-v3 (s7): the affordable cards of the hand by type (first face)
                if (t.is(c, F_PERM)) { affP++; }
                if (t.c(c, t.iInst) == 1f) { affI++; }
                if (t.c(c, t.iSorc) == 1f) { affS++; }
            }
            if (mv <= mana + landAvail) { affl++; maxAff = Math.max(maxAff, mv); }
        }
        for (int c : st.atts) { attPow += mpw(tu, c); }
        float poolPow = 0;
        for (int c : tu.pool) { poolPow += mpw(tu, c); }
        final float[] x0 = new float[w];
        Arrays.fill(x0, Float.NaN);
        for (int i = 0; i < NS; i++) { if (sIx[i] >= 0) { x0[sIx[i]] = s[i]; } }
        final float lk = tu.lifeK;
        if (lk != 1f) { for (int i : LIFE_SCALE) { if (sIx[i] >= 0) { x0[sIx[i]] = s[i] / lk; } } }
        set(x0, "u_dk", st.udk); set(x0, "st_blk_n", st.blkN); set(x0, "st_unblk", st.unblk);
        set(x0, "st_phase", st.phase); set(x0, "st_land_played", lp ? 1 : 0); set(x0, "st_n_cast", st.casts.size() + st.xCast);
        set(x0, "st_mana_spent", spent); set(x0, "st_mana_left", mana); set(x0, "st_n_att", st.atts.size()); set(x0, "st_att_pow", attPow);
        set(x0, "st_att_left", pool.size()); set(x0, "st_h_aff", aff); set(x0, "st_h_aff_perm", affP); set(x0, "st_h_aff_inst", affI); set(x0, "st_h_aff_sorc", affS); set(x0, "st_h_aff_land", affl); set(x0, "st_h_max_aff_mv", maxAff);
        set(x0, "st_cast_cre", castCre); set(x0, "st_land_avail", landAvail); set(x0, "st_n_cands", n); set(x0, "st_land_step", lstep ? 1 : 0);
        set(x0, "st_lfall_hand", lfHand); set(x0, "st_lfall_board", lfBoard);
        set(x0, "st_pool_pow", poolPow); set(x0, "st_pool_minus_opp", tu.pool.length - s[S_OPCRE]); set(x0, "st_pool_pow_minus_life", poolPow - s[S_OPLIFE]);
        final Hist h = tu.hist;
        if (h != null) {
            set(x0, "st_prev_n_att", h.nAtt >= 0 ? h.nAtt : h.att.size()); set(x0, "st_prev_pool", h.nCre >= 0 ? h.nCre : h.cre.size());
            set(x0, "st_dlife_me", (s[S_MELIFE] - h.meLife) / lk); set(x0, "st_dlife_op", (s[S_OPLIFE] - h.opLife) / lk);
        }
        // ---- [FWIRE] act2-v4 (act_steps.md 15.2): the keyword creatures of both sides as step columns
        final int[] okw = tu.oppKw != null ? tu.oppKw : oppBits(tu.oppIds);
        if (v4) {
            int ofn = 0, oair = 0, odt = 0, ofs = 0, mair = 0, hh = 0;
            float ofp = 0, mfp = 0;
            for (int j = 0; j < okw.length; j++) {
                if ((okw[j] & O_FLY) != 0) { ofn++; ofp += tu.oppP[j]; }
                if ((okw[j] & (O_FLY | O_REACH)) != 0) { oair++; }
                if ((okw[j] & O_DT) != 0) { odt++; }
                if ((okw[j] & O_FS) != 0) { ofs++; }
            }
            for (int c : tu.pool) {
                final int b = myBits(tu, c);
                if ((b & M_FLY) != 0) { mfp += mpw(tu, c); }
                if ((b & (M_FLY | M_REACH)) != 0) { mair++; }
            }
            for (int c : hCast) { if (t.is(c, F_CRE) && t.c(c, iHaste) == 1f && t.mv(c) <= mana) { hh++; } }
            set(x0, "st_opp_fly_n", ofn); set(x0, "st_opp_fly_pow", ofp); set(x0, "st_opp_air_def", oair); set(x0, "st_opp_dt_n", odt);
            set(x0, "st_opp_fs_n", ofs); set(x0, "st_me_fly_pow", mfp); set(x0, "st_me_air_def", mair); set(x0, "st_haste_hand", hh);
        }
        // ---- [FWIRE] act2-v5 (15.3): the step columns on KW's table
        int blockers = 0, big = -1;
        boolean kair = false;
        final KTab kt = v5 ? ktab() : null;
        final List<Integer> inst = new ArrayList<>();
        if (v5) {
            for (int j = 0; j < okw.length; j++) {
                if ((okw[j] & O_KNOBLOCK) == 0) { blockers++; }
                if ((okw[j] & (O_KFLY | O_KREACH)) != 0) { kair = true; }
                if (big < 0 || tu.oppP[j] > tu.oppP[big]) { big = j; }
            }
            int msrc = 0;
            for (int c : tu.ownIds) { if (kt.is(c, K_MSRC)) { msrc++; } }
            float pf = 0, af = 0;
            for (int c : pool) { if (free(tu, c, blockers, kair)) { pf += mpw(tu, c); } }
            for (int c : st.atts) { if (free(tu, c, blockers, kair)) { af += mpw(tu, c); } }
            for (int c : hCast) { if (kt.is(c, K_INST)) { inst.add(c); } }
            set(x0, "sk_op_blockers", blockers); set(x0, "sk_me_mana_src", msrc);
            // live=1: st_mana_left IS what the engine can produce, the sources are in it already
            set(x0, "st_k_mana_x", tu.liveMana == tu.liveMana ? mana : mana + msrc);
            set(x0, "st_k_pool_free_pow", pf); set(x0, "st_k_lethal_free", pf + af >= s[S_OPLIFE] ? 1 : 0);
        }
        // ---- [FSL8] act2-v6 (16.3): lethal on board - the whole attack pool (undeclared + declared) against the opposing life
        if (v6) {
            final List<Integer> allc = new ArrayList<>(pool);
            allc.addAll(st.atts);
            float all = 0, thru = 0;
            final List<Float> nonfree = new ArrayList<>();
            for (int c : allc) {
                final float p = mpw(tu, c), pw = p == p ? p : 0f;
                all += pw;
                if (free(tu, c, blockers, kair)) { thru += pw; } else { nonfree.add(pw); }
            }
            nonfree.sort(java.util.Collections.reverseOrder());
            for (int j = blockers; j < nonfree.size(); j++) { thru += nonfree.get(j); }
            set(x0, "st_k_all_margin", all - s[S_OPLIFE]); set(x0, "st_k_thru_margin", thru - s[S_OPLIFE]);
        }
        // ---- [FSL8] act2-v7 (16.6): what a PASS still holds for the opponent's turn; the colours the remaining sources make
        float[] avail = null;
        if (v7) {
            int hf = 0, hr = 0, ht = 0, hc = 0;
            for (int c : hCast) {
                if (t.mv(c) > mana) { continue; }
                if (kt.is(c, K_FLASH) && t.is(c, F_CRE)) { hf++; }
                if (kt.is(c, K_RMINST)) { hr++; }
                if (kt.is(c, K_TRICK)) { ht++; }
                if (kt.is(c, K_COUNTER)) { hc++; }
            }
            set(x0, "st_k_h_flash", hf); set(x0, "st_k_h_rm_inst", hr); set(x0, "st_k_h_trick", ht); set(x0, "st_k_h_counter", hc);
            // training: own lands making the colour (+ the land played) - pips of this turn's casts; engine: the UNTAPPED lands now
            // (what was cast before is already paid) + the plan's land - the plan's casts
            final KTab pt = ptab();
            avail = tu.lcolNow != null ? tu.lcolNow.clone() : tu.lcol.clone();
            final int ll = st.land != NONE ? t.lmask(st.land) : 0;
            for (int b = 0; b < 5; b++) {
                float a = avail[b] + (ll >> b & 1);
                for (int c : st.casts) { a -= pt.v(c, b); }
                avail[b] = Math.max(0f, Math.min(a, mana));
            }
        }
        final Rows r = new Rows();
        r.kind = new int[n]; r.card = new int[n]; r.x = new float[n][]; r.p = new double[n]; r.landStep = lstep;
        int k = 0;
        for (int c : cLand) { r.kind[k] = LAND; r.card[k++] = c; }
        for (int c : cCast) { r.kind[k] = CAST; r.card[k++] = c; }
        for (int c : cAtt) { r.kind[k] = ATTACK; r.card[k++] = c; }
        r.kind[k] = PASS;
        float oMaxT = Float.NEGATIVE_INFINITY, oMaxP = Float.NEGATIVE_INFINITY;
        for (int j = 0; j < tu.oppP.length; j++) { oMaxT = Math.max(oMaxT, tu.oppT[j]); oMaxP = Math.max(oMaxP, tu.oppP[j]); }
        for (int i = 0; i < n; i++) {
            final float[] x = x0.clone();
            r.x[i] = x;
            final int kind = r.kind[i], c = r.card[i];
            setI(x, fCKind, kind);
            if (kind == PASS) { setI(x, fCNCands, nAll); continue; }
            for (int j = 0; j < t.nc; j++) { if (cIx[j] >= 0) { x[cIx[j]] = t.c(c, j); } }
            for (int j = 0; j < kIx.length; j++) { if (kIx[j] >= 0) { x[kIx[j]] = kt.v(c, j); } }
            final Lv lv = kind == ATTACK && tu.lv != null ? tu.lv.get(c) : null;
            if (lv != null) {
                liveRow(x, lv);
                // a creature without a card row (face-down, a token copy): the creature it is
                if (!t.is(c, F_KNOWN)) { setI(x, fCCreature, 1); setI(x, fCLand, 0); setI(x, fCInstant, 0); setI(x, fCSorcery, 0); }
            }
            final boolean kn = t.is(c, F_KNOWN);
            setI(x, fCUnknown, kn ? 0 : 1); setI(x, fCLfall, t.is(c, F_LFALL) ? 1 : 0); setI(x, fCToken, t.is(c, F_TOK) ? 1 : 0);
            final List<Integer> lst = kind == LAND ? cLand : kind == CAST ? cCast : cAtt, src = kind == LAND ? hLf : kind == CAST ? hCast : pool;
            setI(x, fCNCands, lst.size()); setI(x, fCCopies, kind == ATTACK ? countZ(src, c) : count(src, c));
            if (h != null && kind != ATTACK) {
                final boolean held = h.hand.contains(t.b(c));
                setI(x, fCHeld, held ? 1 : 0);
                if (kind == CAST) { setI(x, fCHeldAff, held && t.mv(c) <= h.lands ? 1 : 0); }
            }
            if (kind == CAST) {
                final float mv = t.mv(c);
                setI(x, fCAffordable, mv <= mana ? 1 : 0); setI(x, fCManaLeft, mana - mv); setI(x, fCAffLand, mv <= mana + landAvail ? 1 : 0);
                if (kn) { setI(x, fCOffColors, Integer.bitCount(t.cmask(c) & ~lmask & 31)); }
                if (v5) {
                    // removal: how many opposing creatures it hits, and whether it hits their largest (first case that applies)
                    final float dn = kt.v(c, K_DMGN), mn = kt.v(c, K_MINN), nn = dn != dn ? mn : mn != mn ? dn : Math.max(dn, mn);
                    int mode = 0;
                    float lim = 0;
                    if (nn == nn) { mode = 1; lim = nn; }
                    else if (kt.is(c, K_DMG) && kt.is(c, K_X)) { mode = 1; lim = mana - mv; }
                    else if (kt.is(c, K_DESTROY)) { mode = 2; }
                    else if (kt.is(c, K_EXILE) || kt.is(c, K_BOUNCE) || kt.is(c, K_PACIFY)) { mode = 3; }
                    else if (kt.is(c, K_FIGHT)) { mode = 1; lim = s[S_MEMAXP]; }
                    if (mode != 0) {
                        int hits = 0;
                        boolean best = false;
                        for (int j = 0; j < okw.length; j++) {
                            final boolean hit = mode == 1 ? tu.oppT[j] <= lim : mode == 2 ? (okw[j] & O_KINDES) == 0 : true;
                            if (hit) { hits++; if (j == big) { best = true; } }
                        }
                        setI(x, fCKRmHits, hits); setI(x, fCKRmBest, best ? 1 : 0);
                    }
                    if (kt.is(c, K_KICK)) { final float kc = kt.v(c, K_KICKC); setI(x, fCKKickAff, mana >= mv + (kc == kc ? kc : 0) ? 1 : 0); }
                    if (kt.is(c, K_X)) { final float xn = kt.v(c, K_XN); setI(x, fCKXRoom, (mana - mv) / Math.max(1f, xn == xn ? xn : 1f)); }
                    if (kt.is(c, K_SWEEP)) { setI(x, fCKSweepGain, s[S_OPCRE] - s[S_MECRE]); }
                    float cheap = Float.MAX_VALUE;
                    boolean self = false;
                    for (int hc : inst) {
                        if (hc == c && !self) { self = true; continue; }
                        cheap = Math.min(cheap, t.mv(hc));
                    }
                    if (cheap != Float.MAX_VALUE) { setI(x, fCKKeepsOpen, cheap <= mana - mv ? 1 : 0); }
                    if (v6 && kt.is(c, K_DMG)) {
                        float dn6 = kt.v(c, K_DMGN);
                        if (dn6 != dn6 && kt.is(c, K_X)) { dn6 = mana - mv; }
                        setI(x, fCKDmgMinusLife, dn6 - s[S_OPLIFE]);
                    }
                    if (avail != null && CardTab.z(c) > 0) {
                        final KTab pt = ptab();
                        float short7 = 0;
                        for (int b = 0; b < 5; b++) { short7 += Math.max(0f, pt.v(c, b) - avail[b]); }
                        setI(x, fCKColShort, short7); setI(x, fCKColOk, short7 == 0f ? 1 : 0);
                    }
                }
            } else if (kind == LAND) {
                final int lm = t.lmask(c) & 31, nw = lm & ~lmask & 31;
                int fix = 0, en = 0, need = 0;
                for (int hc : hCast) {
                    final int cm = t.cmask(hc);
                    if ((cm & nw) != 0) { fix++; }
                    if (t.mv(hc) <= mana + 1 && (cm & ~(lmask | lm) & 31) == 0) { en++; }
                    if ((cm & lm) != 0) { need++; }
                }
                setI(x, fCLandNew, Integer.bitCount(nw)); setI(x, fCLandFix, fix); setI(x, fCLandEnables, en);
                setI(x, fCLandNcol, Integer.bitCount(lm)); setI(x, fCLandTapped, t.is(c, F_TAPPED) ? 1 : 0);
                setI(x, fCLandSpell, t.is(c, F_PURE) ? 0 : 1); setI(x, fCLandBasic, t.is(c, F_BASIC) ? 1 : 0); setI(x, fCLandNeed, need);
                if (lm != 0) {
                    float mn = Float.MAX_VALUE;
                    for (int b = 0; b < 5; b++) { if ((lm >> b & 1) != 0) { mn = Math.min(mn, tu.lcol[b]); } }
                    setI(x, fCLandHave, mn);
                }
            } else {
                if (h != null) { setI(x, fCAttPrev, h.att.contains(t.b(c)) ? 1 : 0); setI(x, fCCreNew, h.cre.contains(t.b(c)) ? 0 : 1); }
                if (v4) {
                    int inPool = 0;
                    for (int pc : tu.pool) { if (pc == c) { inPool++; } }
                    setI(x, fCHasteNew, inPool - count(st.atts, c) <= 0 ? 1 : 0);
                }
                if (v5) {
                    setI(x, fCKFree, free(tu, c, blockers, kair) ? 1 : 0);
                    if (lv != null ? (lv.kw & L_TRAMPLE) != 0 : kt.is(c, K_TRA)) { setI(x, fCKTrampleOver, mpw(tu, c) - s[S_OPMAXT]); }
                }
                final float pw = lv != null ? lv.pw : t.c(c, t.iPow), tg = lv != null ? lv.tg : t.c(c, t.iTou);
                if (lv != null || (kn && t.is(c, F_CRE) && pw == pw)) {
                    if (tu.oppP.length > 0) { setI(x, fCPowMinusOppMaxtou, pw - oMaxT); setI(x, fCTouMinusOppMaxpow, tg - oMaxP); }
                    int kill = 0, dies = 0, walls = 0;
                    for (int j = 0; j < tu.oppP.length; j++) {
                        if (tu.oppP[j] >= tg) { kill++; }
                        if (tu.oppT[j] <= pw) { dies++; }
                        if (tu.oppT[j] > pw && tu.oppP[j] >= tg) { walls++; }
                    }
                    setI(x, fCOppCanKill, kill); setI(x, fCOppDies, dies); setI(x, fCOppWalls, walls);
                    setI(x, fCEvasiveFree, (lv != null ? (lv.kw & L_FLY) != 0 : t.is(c, F_FLY)) && !tu.oppAir ? 1 : 0);
                }
            }
        }
        if (!Boolean.TRUE.equals(SKIP_SCORE.get())) { trees.probBatch(r.x, r.p); }
        return r;
    }

    // ------------------------------------------------------------------ [FWIRE] helpers of the appended lists and of live=1
    static final int M_FLY = 1, M_REACH = 2, M_KFLY = 4, M_KUNB = 8, M_KMEN = 16;

    private static float mpw(Turn tu, int c) {
        final Lv l = tu.lv == null ? null : tu.lv.get(c);
        return l != null ? l.pw : tab().pw(c);
    }

    /** one of my creatures: flying / reach by the card table, flying / unblockable / menace by KW's table; live=1: the engine's */
    private int myBits(Turn tu, int c) {
        final Lv l = tu.lv == null ? null : tu.lv.get(c);
        if (l != null) {
            return ((l.kw & L_FLY) != 0 ? M_FLY | M_KFLY : 0) | ((l.kw & L_REACH) != 0 ? M_REACH : 0) | ((l.kw & L_UNBLK) != 0 ? M_KUNB : 0)
                | ((l.kw & L_MENACE) != 0 ? M_KMEN : 0);
        }
        final CardTab t = tab();
        int b = (t.is(c, F_FLY) ? M_FLY : 0) | (t.is(c, F_REACH) ? M_REACH : 0);
        if (v5) { final KTab kt = ktab(); b |= (kt.is(c, K_FLY) ? M_KFLY : 0) | (kt.is(c, K_UNB) ? M_KUNB : 0) | (kt.is(c, K_MEN) ? M_KMEN : 0); }
        return b;
    }

    /** steps.free: the creature cannot be blocked now */
    private boolean free(Turn tu, int c, int blockers, boolean air) {
        final int b = myBits(tu, c);
        return blockers == 0 || ((b & M_KFLY) != 0 && !air) || (b & M_KUNB) != 0 || ((b & M_KMEN) != 0 && blockers <= 1);
    }

    private int[] oppBits(int[] oi) {
        final CardTab t = tab();
        final KTab kt = v5 ? ktab() : null;
        final int[] o = new int[oi.length];
        for (int j = 0; j < oi.length; j++) {
            final int c = oi[j];
            o[j] = (t.is(c, F_FLY) ? O_FLY : 0) | (t.is(c, F_REACH) ? O_REACH : 0) | (t.c(c, iDt) == 1f ? O_DT : 0) | (t.c(c, iStrike) == 1f ? O_FS : 0);
            if (kt != null) {
                o[j] |= (kt.is(c, K_FLY) ? O_KFLY : 0) | (kt.is(c, K_REACH) ? O_KREACH : 0) | (kt.is(c, K_NOBLOCK) ? O_KNOBLOCK : 0) | (kt.is(c, K_INDES) ? O_KINDES : 0);
            }
        }
        return o;
    }

    /** the columns of an ATTACK row that take the engine's current values under live=1, by the bit of Lv.kw (a column the model
     *  lacks is skipped); c_pow, c_tou and c_strike besides */
    static final String[][] LIVE_KW = {{"c_flying", "k_flying"}, {"c_reach", "k_reach"}, {"c_menace", "k_menace"}, {"c_trample", "k_trample"},
        {"c_deathtouch", "k_deathtouch"}, {"k_first_strike"}, {"k_double_strike"}, {"c_lifelink", "k_lifelink"}, {"c_vigilance", "k_vigilance"},
        {"c_haste", "k_haste"}, {"c_defender"}, {}, {"k_indestructible"}, {"k_unblockable"}, {"k_cant_block"}, {"k_evasive"}};

    private void liveRow(float[] x, Lv l) {
        setI(x, fCPow, l.pw); setI(x, fCTou, l.tg);
        for (int b = 0; b < liveKwIx.length; b++) {
            final float v = (l.kw >> b & 1) != 0 ? 1f : 0f;
            for (int idx : liveKwIx[b]) { if (idx >= 0) { x[idx] = v; } }
        }
        setI(x, fCStrike, (l.kw & (L_FS | L_DS)) != 0 ? 1 : 0);
    }

    /** steps.keep_rows, one hand: P(a human keeps); mulligan below 0.5 */
    public float[] keepRow(boolean onPlay, int mulls, List<String> handNames) {
        final CardTab t = tab();
        int lands = 0, nonl = 0, cre = 0, cheap = 0, cols = 0;
        float cmc = 0, mn = Float.MAX_VALUE;
        for (String nme : handNames) {
            final int c = Math.max(t.row(nme), 0);
            if (t.is(c, F_LAND)) { lands++; continue; }
            nonl++;
            if (t.is(c, F_CRE)) { cre++; }
            cmc += t.mv(c); mn = Math.min(mn, t.mv(c));
            if (t.mv(c) <= 2) { cheap++; }
            cols |= t.cmask(c);
        }
        final float[] x = new float[w];
        Arrays.fill(x, Float.NaN);
        setI(x, fSTurn, 0); setI(x, fSOnPlay, onPlay ? 1 : 0); setI(x, fSMulls, mulls); setI(x, fSMeHand, handNames.size());
        setI(x, fSHLands, lands); setI(x, fSHNonlands, nonl); setI(x, fSHCreatures, cre); setI(x, fSHCmc, cmc);
        setI(x, fSHMinCmc, nonl > 0 ? mn : -1); setI(x, fMNColors, 0 /* as in ACT vectors (no colour info in the mulligan records); unverified, MAIN 15:38 */); setI(x, fMCheap, cheap);
        setI(x, fCKind, KEEP); setI(x, fStPhase, -1); setI(x, fUDk, 0);
        return x;
    }

    public double margin(int kind) { return kind == ATTACK ? mAtt : kind == CAST ? mCast : 0; }

    // ------------------------------------------------------------------ parity (rl/ftab/act2_parity.py writes the file)
    public static void main(String[] a) throws Exception {
        final Act2 m = get(a[0]);
        final List<String> lines = Files.readAllLines(Paths.get(a[1]), StandardCharsets.UTF_8);
        Act2Ord.FULL_PLAN = true;   // [ENG3] the parity compares the order layer's plan too
        final Map<String, List<String>> L = new HashMap<>();
        String[] I = null, S = null, H = null, K = null;
        String cat = "";
        Rows rows = null;
        Ids ids = null;
        // [FWIRE] the order model's vectors (rl/ftab/act2_oparity.py): the C lines are the LEGAL candidates of the state
        Turn curTu = null;
        St curSt = null;
        final Set<Long> legal = new HashSet<>();
        final List<String[]> G = new ArrayList<>(), P = new ArrayList<>();
        String[] O = null;
        long oStates = 0, oBase = 0, oPlan = 0, oGroup = 0, oChosen = 0, oCells = 0, oBad = 0;
        double oWorst = 0;
        long cells = 0, bad = 0, cands = 0, missing = 0;
        double worst = 0;
        final Map<String, Integer> badCol = new java.util.TreeMap<>();
        final Map<String, String> badEx = new HashMap<>();
        for (String ln : lines) {
            final String[] f = ln.split("\t", -1);
            switch (f[0]) {
            case "STATE": cat = f[1] + " " + f[2]; L.clear(); I = S = H = K = null; rows = null; legal.clear(); G.clear(); P.clear(); O = null; break;
            case "O": O = f; break;
            case "P": P.add(f); break;
            case "G": G.add(f); break;
            case "E": {
                if (m.ord == null || O == null || rows == null) { break; }
                final Ids id = ids;
                final Act2Ord.Res o = Act2Ord.choose(m, curTu, curSt, rows, (kind, card) -> legal.contains(Act2Ord.key(kind, card)));
                oStates++;
                final int wj = rows.find(Integer.parseInt(O[1]), Integer.parseInt(O[1]) == PASS ? 0 : id.of(O[2]));
                final int wc = rows.find(Integer.parseInt(O[3]), Integer.parseInt(O[3]) == PASS ? 0 : id.of(O[4]));
                if (o.j == wj) { oBase++; } else { System.out.println("ORDER base choice differs in " + cat + ": want row " + wj + " have " + o.j); }
                if (o.chosen == wc) { oChosen++; } else { System.out.println("ORDER chosen differs in " + cat + ": want row " + wc + " have " + o.chosen); }
                final Set<Long> wp = new HashSet<>();
                for (String[] pl : P) { wp.add(Act2Ord.key(Integer.parseInt(pl[1]), id.of(pl[2]))); }
                if (P.isEmpty() || wp.equals(o.plan)) { oPlan++; } else { System.out.println("ORDER plan differs in " + cat + ": want " + wp.size() + " actions, have " + o.plan.size()); }
                boolean same = G.size() == o.group.length;
                for (int gi = 0; same && gi < G.size(); gi++) { same = o.group[gi] == rows.find(Integer.parseInt(G.get(gi)[1]), id.of(G.get(gi)[2])); }
                if (!same) { System.out.println("ORDER group differs in " + cat + ": want " + G.size() + " rows, have " + o.group.length); continue; }
                oGroup++;
                for (int gi = 0; gi < G.size(); gi++) {
                    oWorst = Math.max(oWorst, Math.abs(o.score[gi] - Double.parseDouble(G.get(gi)[3])));
                    for (int e = 0; e < OEXT.length; e++) {
                        final String v = G.get(gi)[4 + e];
                        final float have = o.ext[gi][e];
                        oCells++;
                        if (v.equals("nan") ? have == have : !(Math.abs(have - Float.parseFloat(v)) <= 2e-5f)) {
                            oBad++;
                            System.out.println("ORDER column " + OEXT[e] + " in " + cat + " row " + o.group[gi] + ": want " + v + " have " + have);
                        }
                    }
                }
                break;
            }
            case "I": I = f; break;
            case "S": S = f; break;
            case "H": H = f; break;
            case "K": K = f; break;
            case "L": L.put(f[1], new ArrayList<>(Arrays.asList(f).subList(2, f.length))); break;
            case "C": {
                float[] x;
                double p;
                if (K != null) {
                    x = m.keepRow(K[1].equals("1"), Integer.parseInt(K[2]), L.get("hand"));
                    p = m.trees.prob(x);
                } else {
                    if (rows == null) {
                        ids = m.ids();
                        Hist h = null;
                        if (H[1].equals("1")) {
                            h = new Hist();
                            h.lands = Integer.parseInt(H[2]); h.meLife = Float.parseFloat(H[3]); h.opLife = Float.parseFloat(H[4]);
                        }
                        final Turn tu = turn(ids, Integer.parseInt(I[1]), I[2].equals("1"), Integer.parseInt(I[3]), L.get("hand"), L.get("mylands"),
                            L.get("mycre"), L.get("myother"), L.get("oplands").size(), L.get("opcre"), L.get("opother"), Float.parseFloat(I[4]),
                            Float.parseFloat(I[5]), Integer.parseInt(I[6]), L.get("pool"), h);
                        if (h != null) {
                            for (String n : L.get("hatt")) { h.att.add(tab().b(ids.of(n))); }
                            for (String n : L.get("hcre")) { h.cre.add(tab().b(ids.of(n))); }
                            for (String n : L.get("hhand")) { h.hand.add(tab().b(ids.of(n))); }
                        }
                        final St st = new St();
                        curTu = tu; curSt = st;
                        st.phase = Integer.parseInt(S[1]);
                        st.land = S[2].equals("-") ? NONE : ids.of(S[2]);
                        st.ldone = S[3].equals("1");
                        for (String n : L.get("casts")) { st.casts.add(ids.of(n)); }
                        for (String n : L.get("atts")) { st.atts.add(ids.of(n)); }
                        if (tu.lfx != S[4].equals("1")) { System.out.println("LFX differs in " + cat); }
                        rows = m.rows(tu, st);
                    }
                    final int kind = Integer.parseInt(f[1]);
                    final int i = rows.find(kind, kind == PASS ? 0 : ids.of(f[2]));
                    if (i < 0) { missing++; System.out.println("NO CANDIDATE " + cat + " " + f[1] + " " + f[2]); break; }
                    legal.add(Act2Ord.key(kind, rows.card[i]));
                    x = rows.x[i];
                    p = rows.p[i];
                }
                cands++;
                worst = Math.max(worst, Math.abs(p - Double.parseDouble(f[3])));
                for (int j = 0; j < m.w; j++) {
                    final String v = f[4 + j];
                    final boolean nan = v.equals("nan");
                    cells++;
                    if (nan ? x[j] == x[j] : !(Math.abs(x[j] - Float.parseFloat(v)) <= 2e-5f)) {
                        bad++;
                        badCol.merge(m.trees.names[j], 1, Integer::sum);
                        badEx.putIfAbsent(m.trees.names[j], cat + " " + f[1] + " " + f[2] + ": want " + v + " have " + x[j]);
                    }
                }
                break;
            }
            default: break;
            }
        }
        System.out.println("PARITY model=" + a[0] + " candidates=" + cands + " not_found=" + missing + " cells=" + cells + " matching=" + (cells - bad)
            + " mismatching=" + bad + " max_abs_score_diff=" + worst);
        for (Map.Entry<String, Integer> e : badCol.entrySet()) { System.out.println("  " + e.getKey() + " " + e.getValue() + "  e.g. " + badEx.get(e.getKey())); }
        if (m.ord != null) {
            System.out.println("ORDER_PARITY states=" + oStates + " base_choice=" + oBase + " plan=" + oPlan + " group=" + oGroup + " chosen=" + oChosen
                + " order_cells=" + oCells + " matching=" + (oCells - oBad) + " max_abs_order_score_diff=" + oWorst);
        }
    }
}

/**
 * [FTAB3 2026-11-13] The step-wise action model (Act2) on a live Forge game: the position of `me` NOW as an Act2.Turn
 * (card names -> ACT's card table), the turn so far as Act2.St counters (land played, spells cast this turn, attackers),
 * every candidate of the step scored. Legality stays with the caller: the model only ranks what Forge offers.
 * Phase: 0 until attackers are declared (upkeep / draw / first main / beginning of combat), 2 afterwards.
 * Opponent ("op_" columns): the one opponent; in a pod the opponent with the most creature power (untested).
 */
final class Act2Live {
    private Act2Live() { }

    /** what the seat remembers of its PREVIOUS own turn (act2-v2 columns), kept by the Tab object from the real decisions it sees */
    static final class Mem {
        int turn = -1;
        java.util.Set<Integer> cre = new java.util.HashSet<>(), hand = new java.util.HashSet<>();
        /** [FTAB4] the names that attacked on this own turn as last seen (Forge's list holds the attackers that died too) */
        java.util.Set<Integer> att = new java.util.HashSet<>();
        /** a land could be played at an EARLIER real decision of this turn / at any real decision of it so far */
        boolean landPrev, landAny;
        int lands;
        float meLife, opLife;
        /** [FA] pods: the life of EVERY opponent at the start of my turn (the model opponent can change between decisions) */
        final java.util.Map<Player, Float> opLifeBy = new java.util.HashMap<>(), prevOpLifeBy = new java.util.HashMap<>();
        Act2.Hist prev;
        int prevTurn = -1;
        /** [FWIRE] counters of Act2.cnt: the first model call after a REAL decision on the real game counts as that decision */
        Game realGame;
        boolean fresh;
        int hasteTurn = -1, hasteAttTurn = -1;
        /** [FWIRE] mem=1 (VSKEW D1): my own turns as they ENDED - written at the engine's cleanup step by a listener on the real game.
         *  Lines replay cleanups on the same game object, always BEFORE the real one of that turn: the last record of a turn stands. */
        final java.util.Map<Integer, Object[]> closed = new java.util.HashMap<>();
        Object closer;
        java.util.Set<String> creNames = new java.util.HashSet<>();
        int prevCre = -1;

        public static final class Closer {
            final Mem mem;
            final Game g;
            final Player me;

            Closer(Mem mem, Game g, Player me) { this.mem = mem; this.g = g; this.me = me; }

            @com.google.common.eventbus.Subscribe
            public void on(forge.game.event.GameEventTurnPhase e) {
                final PhaseHandler ph = g.getPhaseHandler();
                if (ph.getPhase() != PhaseType.CLEANUP || ph.getPlayerTurn() != me) { return; }
                final List<String> att = new ArrayList<>(), hand = new ArrayList<>();
                for (Card c : me.getCreaturesAttackedThisTurn()) { att.add(name(c)); }
                for (Card c : me.getCardsIn(ZoneType.Hand)) { hand.add(name(c)); }
                mem.closed.put(ph.getTurn(), new Object[]{att, hand, me.getLandsInPlay().size()});
            }
        }

        /** called at every REAL decision of the seat (never inside a line) */
        void see(Act2 m, Game g, Player me) {
            final PhaseHandler ph = g.getPhaseHandler();
            final Act2.CardTab t = Act2.tab();
            final boolean mine = ph.getPlayerTurn() == me;
            realGame = g; fresh = true;
            if (m.mem && closer == null) { closer = new Closer(this, g, me); g.subscribeToEvents(closer); }
            if (mine && ph.getTurn() != turn) {
                if (turn >= 0) {
                    prev = new Act2.Hist();
                    prev.cre.addAll(cre); prev.hand.addAll(hand); prev.att.addAll(att); prev.lands = lands; prev.meLife = meLife; prev.opLife = opLife;
                    prevOpLifeBy.clear(); prevOpLifeBy.putAll(opLifeBy);
                    final Object[] end = m.mem ? closed.remove(turn) : null;
                    if (end != null) {
                        // the turn as it ended: every attacker declared (dead ones too), the hand and the lands after the last action
                        final Act2.Ids id = m.ids();
                        prev.att.clear(); prev.hand.clear();
                        for (Object n : (List<?>) end[0]) { prev.att.add(t.b(id.of((String) n))); }
                        for (Object n : (List<?>) end[1]) { prev.hand.add(t.b(id.of((String) n))); }
                        prev.nAtt = new java.util.HashSet<Object>((List<?>) end[0]).size();
                        prev.lands = (Integer) end[2];
                    }
                    if (m.mem) { prev.nCre = creNames.size(); closed.clear(); }
                    prevTurn = turn;
                }
                turn = ph.getTurn();
                att.clear();
                landPrev = false; landAny = false;
                cre.clear();
                creNames.clear();
                for (Card c : me.getCreaturesInPlay()) { if (c.getTurnInZone() != turn) { cre.add(t.b(row(m, c))); creNames.add(name(c)); } }
                meLife = me.getLife();
                final Player o = opp(g, me);
                opLife = o == null ? 0 : o.getLife();
                opLifeBy.clear();
                for (Player p : g.getPlayers()) { if (isOpp(me, p)) { opLifeBy.put(p, (float) p.getLife()); } }
            }
            if (turn < 0) { return; }
            // the hand and the lands as last seen = at the end of my turn (a card cast later at instant speed just leaves the set)
            hand.clear();
            for (Card c : me.getCardsIn(ZoneType.Hand)) { hand.add(t.b(row(m, c))); }
            if (mine) {
                lands = me.getLandsInPlay().size();
                for (Card c : me.getCreaturesAttackedThisTurn()) { att.add(t.b(row(m, c))); }
                boolean can = false;
                for (Card c : me.getCardsIn(ZoneType.Hand)) {
                    if (c.isLand() && c.getFirstSpellAbility() != null && me.canPlayLand(c, false, c.getFirstSpellAbility())) { can = true; break; }
                }
                landPrev = landAny;
                landAny |= can;
            }
        }

        /** the history for a position of `me` at turn `turnNow` (null: no previous own turn known for it) */
        Act2.Hist hist(Game g, Player me) { return hist(g, me, null); }

        /** o = the opponent the rows show: st_dlife_op is ITS life against ITS life a turn ago */
        Act2.Hist hist(Game g, Player me, Player o) {
            if (prev == null || g.getPhaseHandler().getPlayerTurn() != me || g.getPhaseHandler().getTurn() != turn) { return null; }
            final Act2.Hist h = new Act2.Hist();
            h.cre.addAll(prev.cre); h.hand.addAll(prev.hand); h.att.addAll(prev.att); h.lands = prev.lands; h.meLife = prev.meLife; h.opLife = prev.opLife;
            h.nAtt = prev.nAtt; h.nCre = prev.nCre;
            final Float ol = o == null ? null : prevOpLifeBy.get(o);
            if (ol != null) { h.opLife = ol; }
            return h;
        }
    }

    static final class Pos {
        Act2.Turn tu;
        Act2.St st;
        Act2.Ids ids;
        Act2.Rows rows;
        boolean canLand, landStep;
        /** [FWIRE] the order layer's answer at this position (null: no order model, or not my turn) */
        Act2Ord.Res ord;
        /** legality oracle for mask and Act2Ord */
        Act2Ord.Legal now;
        /** [FA] twins: card id -> alias name of my creatures that share a name but not the live size / keywords (null = none) */
        java.util.Map<Integer, String> alias;

        /** the name of one of MY creatures on the battlefield in this position (its alias when it is a twin) */
        String nm(Card c) { final String a = alias == null ? null : alias.get(c.getId()); return a != null ? a : name(c); }

        /** the id of one of my creatures as an ATTACK candidate / in st.atts: use this, not ids.of(name(c)) */
        int attId(Card c) { return ids.of(nm(c)); }

        /** the score of (kind, card); -1 when the step has no such candidate */
        double p(int kind, Card c) {
            final int i = rows.find(kind, kind == Act2.PASS ? 0 : kind == Act2.ATTACK ? attId(c) : ids.of(name(c)));
            return i < 0 ? -1 : rows.p[i];
        }
    }

    /** [FINT 11-13] -Dftab.act2.tokcopy=0 / -Dftab.act2.stack=0 switch the two corrections below off (both on by default) */
    static final boolean TOKCOPY = !"0".equals(System.getProperty("ftab.act2.tokcopy")), STACK = !"0".equals(System.getProperty("ftab.act2.stack"));
    /** counters: 0 token copies named as the copied card, 1 positions with an own permanent spell on the stack, 2 such spells added */
    static final java.util.concurrent.atomic.AtomicLongArray FIX = new java.util.concurrent.atomic.AtomicLongArray(3);

    static boolean playableFromHand(Player me, Card card, int kind) {
        for (SpellAbility sa : card.getSpellAbilities()) {
            if (kind == Act2.LAND) {
                if (card.isLand() && sa.isLandAbility() && me.canPlayLand(card, false, sa) && sa.canPlay()) { return true; }
            } else if (sa.isSpell()) {
                if (sa.getActivatingPlayer() == null) { sa.setActivatingPlayer(me); }
                if (sa.canPlay() && forge.ai.ComputerUtilMana.canPayManaCost(sa, me, 0, false)) { return true; }
            }
        }
        return false;
    }

    static String name(Card c) {
        final String n = c.getName();
        if (c.isToken() && !n.toLowerCase(java.util.Locale.ROOT).endsWith(" token")) {
            // [FINT] a token COPY of a real card (the table has no token of that name and has the card): the copied card's row
            if (TOKCOPY && !n.isEmpty()) {
                final Act2.CardTab t = Act2.tab();
                if (t.row(n + " token") == 0 && t.row(n) != 0) { FIX.incrementAndGet(0); return n; }
            }
            return n + " token";
        }
        return n;
    }

    private static int row(Act2 m, Card c) {
        return m.ids().of(name(c));
    }

    static boolean isOpp(Player me, Player q) { return q != null && q != me && me.isOpponentOf(q); }

    static float lifeK(Player p) {
        final int s = p.getStartingLife();
        return s <= 20 ? 1f : s / 20f;
    }

    static Player opp(Game g, Player me) {
        Player best = null;
        int bp = -1;
        for (Player q : g.getPlayers()) {
            if (!isOpp(me, q) || q.hasLost()) { continue; }   // [FA] FPOD hook (a): the team mate is no opponent
            int pw = 0;
            for (Card c : q.getCreaturesInPlay()) { pw += Math.max(0, c.getNetPower()); }
            if (pw > bp) { bp = pw; best = q; }
        }
        return best;
    }

    /** phase0 = force the state "attackers not declared yet" (the attack declaration itself) */
    static Pos pos(Act2 m, Game g, Player me, int mulls, Mem mem, boolean phase0) {
        if (!(m.live || m.mask || m.ord != null)) { return pos0(m, g, me, mulls, mem, phase0); }
        // [FWIRE] the engine is ASKED here (legality, the mana estimate): the game's random generator is put aside meanwhile
        final java.util.Random keep = forge.util.MyRandom.getRandom();
        forge.util.MyRandom.setRandom(new java.util.Random(0x5EEDL));
        try { return pos0(m, g, me, mulls, mem, phase0); } finally { forge.util.MyRandom.setRandom(keep); }
    }

    private static Pos pos0(Act2 m, Game g, Player me, int mulls, Mem mem, boolean phase0) {
        final PhaseHandler ph = g.getPhaseHandler();
        final Act2.CardTab t = Act2.tab();
        final Pos q = new Pos();
        q.ids = m.ids();
        final Act3.Ctx c3 = Act3.CTX.get();
        final Player o = (c3 != null && c3.o1Set) ? c3.o1 : Act3.modelOpp(g, me, phase0);   // [FA] FPOD hook (a): the ONE opposing player the rows show
        final List<String> hand = new ArrayList<>(), ml = new ArrayList<>(), mc = new ArrayList<>(), mo = new ArrayList<>(), oc = new ArrayList<>(),
            oo = new ArrayList<>(), pool = new ArrayList<>();
        final int turn = ph.getTurn();
        // [FWIRE] live=1: the engine's CURRENT size and keywords of the creatures on the battlefield, the attack pool = what the
        // engine lets attack now (+ what has attacked this turn), the mana it can produce; cards in hand stay by name
        final boolean live = m.live;
        final List<Act2.Lv> myLv = live ? new ArrayList<>() : null, opLv = live ? new ArrayList<>() : null;
        final List<String> poolNew = new ArrayList<>(), fresh = new ArrayList<>();
        final List<Card> attacked = live ? me.getCreaturesAttackedThisTurn() : null;
        for (Card c : me.getCardsIn(ZoneType.Hand)) { hand.add(name(c)); }
        final java.util.Map<Integer, Act2.Lv> lvOf = live && m.twin ? twins(q, me, o) : null;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isCreature()) {
                final String cn = q.nm(c);
                mc.add(cn);
                if (live) { myLv.add(lvOf != null ? lvOf.get(c.getId()) : lv(c, o, true)); }
                // the attack pool: in play since the turn began (tapped ones included), or able to attack anyway (haste);
                // act2-v4 keeps the second kind apart (c_haste_new)
                final boolean old = c.getTurnInZone() != turn;
                final boolean in = live ? (CombatUtil.canAttack(c) || attacked.contains(c)) : (old || !c.isSick());
                if (in) { (old || !m.v4 ? pool : poolNew).add(cn); }
                if (in && !old) { fresh.add(cn); }
            } else if (c.isLand()) { ml.add(name(c)); } else { mo.add(name(c)); }
        }
        // [FINT 11-13] MY OWN PERMANENT SPELL ON THE STACK is in no zone read above; training's row (start of turn + my plays)
        // has it on the battlefield: count it there (creature: with its size, not in the attack pool; never a land)
        if (STACK && live && !g.getStack().isEmpty()) {
            int nst = 0;
            for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
                final Card c = si.getSourceCard();
                if (c == null || !si.isSpell() || si.getActivatingPlayer() != me || !c.isPermanent() || c.isLand() || !c.isInZone(ZoneType.Stack)) { continue; }
                if (c.isCreature()) { mc.add(name(c)); myLv.add(lv(c, o, true)); } else { mo.add(name(c)); }
                nst++;
            }
            if (nst > 0) { FIX.incrementAndGet(1); FIX.addAndGet(2, nst); }
        }
        int ol = 0;
        if (o != null) {
            for (Card c : o.getCardsIn(ZoneType.Battlefield)) {
                if (c.isCreature()) { oc.add(name(c)); if (live) { opLv.add(lv(c, me, false)); } } else if (c.isLand()) { ol++; } else { oo.add(name(c)); }
            }
        }
        final boolean onPlay = g.getStartingPlayer() == me;
        // two players: my own turn number on my turn; [FA] more seats: the turns I have begun
        final int own = g.getRegisteredPlayers().size() > 2 ? me.getTurn() : (turn + (onPlay ? 1 : 0)) / 2;
        final Act2.Hist h = mem == null ? null : mem.hist(g, me, o);
        if (h != null && h.nAtt < 0) {
            for (Card c : me.getCreaturesInPlay()) {
                if (c.getDamageHistory().getCreatureAttackedLastTurnOf(me)) { h.att.add(t.b(q.ids.of(name(c)))); }
            }
        }
        q.tu = Act2.turn(q.ids, Math.max(1, own), onPlay, mulls, hand, ml, mc, mo, ol, oc, oo, me.getLife(), o == null ? 0 : o.getLife(),
            o == null ? 0 : o.getCardsIn(ZoneType.Hand).size(), pool, h, myLv, opLv);
        q.tu.poolNew = q.ids.of(poolNew);
        if (m.life20) { q.tu.lifeK = lifeK(me); }   // [FA] Commander: 40 life on the fitted 20-life scale (scale columns only)
        if (live) { q.tu.liveMana = (c3 != null && c3.availMana >= 0) ? c3.availMana : forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); }
        if (live && m.v7) {
            // [FSL8] act2-v7 (act_steps.md 16.6 ENGINE): my untapped lands that make each colour (by the card table's land colours)
            final float[] lc = new float[5];
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (!c.isLand() || c.isTapped()) { continue; }
                final int l = t.lmask(q.ids.of(name(c)));
                for (int b = 0; b < 5; b++) { lc[b] += l >> b & 1; }
            }
            q.tu.lcolNow = lc;
        }
        final Act2.St st = new Act2.St();
        q.st = st;
        st.xLand = !me.getPlayedLandsThisTurn().isEmpty();
        for (SpellAbility sa : g.getStack().getSpellsCastThisTurn()) {
            if (sa.getActivatingPlayer() != me || sa.getHostCard() == null) { continue; }
            final int id = q.ids.of(name(sa.getHostCard()));
            st.xCast++;
            st.xSpent += t.mv(id);
            if (t.is(id, Act2.F_CRE)) { st.xCastCre++; }
        }
        final boolean ownMain1 = ph.getPlayerTurn() == me && ph.getPhase() == PhaseType.MAIN1 && g.getStack().isEmpty();
        st.phase = (phase0 || ownMain1) ? 0 : 2;
        if (st.phase == 2 && ph.getPlayerTurn() == me) {
            for (Card c : me.getCreaturesAttackedThisTurn()) { st.atts.add(q.attId(c)); }
        }
        if (st.phase == 2 && ph.getPlayerTurn() == me) { blockFacts(g, me, st, turn); }     // [ENG2] u1's st_blk_n / st_unblk
        // [FWIRE] c3 already fetched at top of pos0
        if (Act3Live.CMDCAND && c3 != null && !c3.cmdIds.isEmpty() && ph.getPlayerTurn() == me) {
            final List<Integer> add = new ArrayList<>();
            for (int id : c3.cmdIds) {
                boolean in = false;
                for (int h0 : q.tu.hand) { in |= h0 == id; }
                if (!in && !add.contains(id)) { add.add(id); }
            }
            if (!add.isEmpty()) {
                final int[] h2 = java.util.Arrays.copyOf(q.tu.hand, q.tu.hand.length + add.size());
                for (int i = 0; i < add.size(); i++) { h2[q.tu.hand.length + i] = add.get(i); }
                q.tu.hand = h2;
                Act3.CNT.incrementAndGet(3);
            }
        }
        if (c3 != null && c3.liveLfallBoard > q.tu.lfBoard) {
            q.tu.lfBoard = c3.liveLfallBoard;
        }
        for (Card c : me.getCardsIn(ZoneType.Hand)) {
            if (c.isLand() && c.getFirstSpellAbility() != null && me.canPlayLand(c, false, c.getFirstSpellAbility())) { q.canLand = true; break; }
        }
        if (q.canLand && ph.getPlayerTurn() == me && (ph.getPhase() == PhaseType.MAIN1 || ph.getPhase() == PhaseType.MAIN2) && g.getStack().isEmpty()) {
            boolean castableLfall = false;
            for (Card c : me.getCardsIn(ZoneType.Hand)) {
                if (!c.isLand() && Tab.hasLandfallTrigger(c) && Tab.playableSpellOrLand(me, c) != null) { castableLfall = true; break; }
            }
            if (!castableLfall) {
                try {
                    for (Card c0 : me.getCommanders()) {
                        final Card c = g.getCardState(c0);
                        if (c != null && c.isInZone(ZoneType.Command) && Tab.hasLandfallTrigger(c) && Tab.playableSpellOrLand(me, c) != null) {
                            castableLfall = true;
                            break;
                        }
                    }
                } catch (RuntimeException e) { /* hand only */ }
            }
            if (castableLfall) { q.tu.lfx = true; }
        }
        st.ldone = !q.canLand;
        // a land that was not there at the earlier decisions of this turn (drawn mid-turn), none played: the land step again
        st.reopen = q.canLand && mem != null && mem.turn == turn && ph.getPlayerTurn() == me && !mem.landPrev
            && (st.xCast > 0 || st.phase != 0 || !st.atts.isEmpty());
        q.landStep = Act2.landStep(q.tu, st);
        // a land that can still be played outside the land step (something was cast first, or after combat): it competes by score
        if (q.canLand && !q.landStep) { q.tu.lfx = true; }
        final boolean real = mem != null && mem.fresh && mem.realGame == g;
        final boolean deferScore = m.mask && !real && ph.getPlayerTurn() == me && !Boolean.TRUE.equals(Act2.SKIP_SCORE.get());
        if (deferScore) {
            Act2.SKIP_SCORE.set(Boolean.TRUE);
            try { q.rows = m.rows(q.tu, st); } finally { Act2.SKIP_SCORE.remove(); }
        } else {
            q.rows = m.rows(q.tu, st);
        }
        if (q.alias != null && TWINLOG && TWINLOGN.incrementAndGet() <= 40) { twinLog(m, q); }
        if (real) { mem.fresh = false; }
        if (ph.getPlayerTurn() != me) { return q; }
        if (real) { m.cnt.incrementAndGet(0); }
        // ---- [FWIRE] the order layer: its first action is written into the scores (Act2Ord.write), the player's rules do the rest
        final List<Card> poss = new ArrayList<>();
        final boolean[] possDone = {false};
        final java.util.Map<Long, Boolean> memo = new java.util.HashMap<>();
        final Act2Ord.Legal now = (kind, card) -> memo.computeIfAbsent(Act2Ord.key(kind, card), k -> {
            if (kind == Act2.CAST && c3 != null && c3.cmdIds.contains(card)) { return true; }
            if (kind == Act2.ATTACK) {
                if (!possDone[0]) {
                    possDone[0] = true;
                    poss.addAll((c3 != null && c3.possAttackers != null) ? c3.possAttackers : CombatUtil.getPossibleAttackers(me));
                }
                for (Card c : poss) { if (q.attId(c) == card) { return true; } }
                return false;
            }
            for (Card c : me.getCardsIn(ZoneType.Hand)) {
                if (q.ids.of(name(c)) != card) { continue; }
                if (Act2Live.playableFromHand(me, c, kind)) { return true; }
            }
            return false;
        });
        q.now = now;
        if (m.mask) {
            // ---- [FWIRE] mask=1 (VSKEW D2 / D4): a row exists only for an action the engine offers now, before any rule reads the scores
            final int n = q.rows.n();
            final boolean[] ok = new boolean[n];
            ok[n - 1] = true;
            int kept = 1, top = -1;
            double tq = 0;
            for (int i = 0; i < n - 1; i++) {
                ok[i] = now.ok(q.rows.kind[i], q.rows.card[i]);
                if (ok[i]) { kept++; }
                if (!deferScore) {
                    final double v = q.rows.p[i] - m.margin(q.rows.kind[i]);
                    if (top < 0 || v > tq) { top = i; tq = v; }
                }
            }
            if (real && !q.landStep) {
                m.cnt.incrementAndGet(13);
                if (top >= 0 && tq > q.rows.pass() && !ok[top]) { m.cnt.incrementAndGet(11); }
                m.cnt.addAndGet(12, n - kept);
            }
            if (kept < n) {
                final Act2.Rows r = new Act2.Rows();
                r.kind = new int[kept]; r.card = new int[kept]; r.x = new float[kept][]; r.p = new double[kept]; r.landStep = q.rows.landStep;
                for (int i = 0, k = 0; i < n; i++) {
                    if (ok[i]) { r.kind[k] = q.rows.kind[i]; r.card[k] = q.rows.card[i]; r.x[k] = q.rows.x[i]; r.p[k++] = q.rows.p[i]; }
                }
                q.rows = r;
            }
            if (deferScore) { m.trees.probBatch(q.rows.x, q.rows.p); }
        }
        if (m.ord != null && !q.landStep && st.phase != 1) {
            q.ord = Act2Ord.choose(m, q.tu, st, q.rows, now);
            m.cnt.incrementAndGet(5);
            m.cnt.addAndGet(6, q.ord.steps);
            if (real && q.ord.consulted) {
                m.cnt.incrementAndGet(1);
                if (q.ord.chosen != q.ord.j) {
                    final int kj = q.rows.kind[q.ord.j], kc = q.rows.kind[q.ord.chosen];
                    m.cnt.incrementAndGet(2);
                    m.cnt.incrementAndGet(kj == Act2.ATTACK && kc == Act2.CAST ? 8 : kj == Act2.CAST && kc == Act2.ATTACK ? 9 : 10);
                }
            }
            Act2Ord.write(m, q.rows, q.ord);
        }
        // ---- counters: a haste creature that came this turn as an attack candidate (once per turn), and its score against PASS
        if (real && st.phase == 0 && !q.landStep) {
            boolean any = false, hasteIn = false, hasteAtt = false;
            final int[] fr = q.ids.of(fresh);
            for (int r = 0; r < q.rows.n(); r++) {
                if (q.rows.kind[r] != Act2.ATTACK) { continue; }
                any = true;
                boolean isNew = false;
                for (int f : fr) { isNew |= f == q.rows.card[r]; }
                if (!isNew || !now.ok(Act2.ATTACK, q.rows.card[r])) { continue; }
                hasteIn = true;
                hasteAtt |= q.rows.p[r] - m.mAtt > q.rows.pass();
            }
            if (any) { m.cnt.incrementAndGet(7); }
            if (hasteIn && mem.hasteTurn != turn) { mem.hasteTurn = turn; m.cnt.incrementAndGet(3); }
            if (hasteAtt && mem.hasteAttTurn != turn) { mem.hasteAttTurn = turn; m.cnt.incrementAndGet(4); }
        }
        return q;
    }

    /** [FA] twins: the live values of my creatures by card id; q.alias gets an alias name for every creature whose NAME is shared
     *  by creatures of different live power / toughness / keywords (all of them: the plain name is then no candidate, so a
     *  caller that still adds ids.of(name(c)) to st.atts removes nothing instead of the wrong twin) */
    static java.util.Map<Integer, Act2.Lv> twins(Pos q, Player me, Player o) {
        final java.util.Map<Integer, Act2.Lv> lvOf = new java.util.HashMap<>();
        final java.util.Map<String, List<String>> sigs = new java.util.HashMap<>();
        final List<Card> cs = new ArrayList<>();
        final List<String> sg = new ArrayList<>();
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (!c.isCreature()) { continue; }
            final Act2.Lv l = lv(c, o, true);
            lvOf.put(c.getId(), l);
            final String s = l.pw + "/" + l.tg + "/" + l.kw;
            final List<String> of = sigs.computeIfAbsent(name(c), k -> new ArrayList<>());
            if (!of.contains(s)) { of.add(s); }
            cs.add(c); sg.add(s);
        }
        for (int i = 0; i < cs.size(); i++) {
            final String n = name(cs.get(i));
            final List<String> of = sigs.get(n);
            if (of.size() < 2) { continue; }
            if (q.alias == null) { q.alias = new java.util.HashMap<>(); TWINS.incrementAndGet(); }
            q.alias.put(cs.get(i).getId(), Act2.twinName(n, of.indexOf(sg.get(i)) + 1));
        }
        return lvOf;
    }

    /** the log of a position with twins: the ATTACK rows of the declaration (a probe state: phase 0, no land step), then the
     *  rows after the best of them has attacked */
    private static void twinLog(Act2 m, Pos q) {
        final StringBuilder sb = new StringBuilder("TWINROWS pool=" + q.tu.pool.length);
        final Act2.St s0 = new Act2.St();
        s0.ldone = true; s0.xLand = q.st.xLand; s0.xCast = q.st.xCast; s0.xSpent = q.st.xSpent; s0.xCastCre = q.st.xCastCre;
        for (int step = 0; step < 2; step++) {
            final Act2.Rows rs = m.rows(q.tu, s0);
            int best = -1;
            sb.append(step == 0 ? " DECLARE" : " THEN");
            for (int r = 0; r < rs.n(); r++) {
                if (rs.kind[r] != Act2.ATTACK) { continue; }
                if (best < 0 || rs.p[r] > rs.p[best]) { best = r; }
                final Act2.Lv l = q.tu.lv.get(rs.card[r]);
                sb.append(" | ").append(String.valueOf(q.ids.name.get(rs.card[r])).replace(Act2.TWIN, '#')).append(' ')
                    .append(l == null ? "?" : (int) l.pw + "/" + (int) l.tg).append(String.format(java.util.Locale.ROOT, " p=%.3f", rs.p[r]));
            }
            sb.append(String.format(java.util.Locale.ROOT, " | pass=%.3f", rs.pass()));
            if (best < 0) { break; }
            s0.atts.add(rs.card[best]); s0.phase = 1;
        }
        sb.append(System.lineSeparator());
        try {
            java.nio.file.Files.write(java.nio.file.Paths.get(TWINLOGF), sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException e) { /* a log only */ }
    }

    /** -Dftab.act2.twin.log=FILE: the attack candidates of the first 40 positions with twins (TWINROWS lines appended) */
    static final String TWINLOGF = System.getProperty("ftab.act2.twin.log");
    static final boolean TWINLOG = TWINLOGF != null && !TWINLOGF.isEmpty();
    static final java.util.concurrent.atomic.AtomicLong TWINLOGN = new java.util.concurrent.atomic.AtomicLong();
    /** positions with twins */
    static final java.util.concurrent.atomic.AtomicLong TWINS = new java.util.concurrent.atomic.AtomicLong();

    /** [FWIRE] live=1: one creature as the engine has it now. `other` = the player across (blockers for mine, the attacker for theirs) */
    static Act2.Lv lv(Card c, Player other, boolean mine) {
        final Act2.Lv l = new Act2.Lv();
        l.pw = c.getNetPower(); l.tg = c.getNetToughness();
        int k = 0;
        if (c.hasKeyword(Keyword.FLYING)) { k |= Act2.L_FLY; }
        if (c.hasKeyword(Keyword.REACH)) { k |= Act2.L_REACH; }
        if (c.hasKeyword(Keyword.MENACE)) { k |= Act2.L_MENACE; }
        if (c.hasKeyword(Keyword.TRAMPLE)) { k |= Act2.L_TRAMPLE; }
        if (c.hasKeyword(Keyword.DEATHTOUCH)) { k |= Act2.L_DT; }
        if (c.hasFirstStrike()) { k |= Act2.L_FS; }
        if (c.hasDoubleStrike()) { k |= Act2.L_DS; }
        if (c.hasKeyword(Keyword.LIFELINK)) { k |= Act2.L_LIFE; }
        if (c.hasKeyword(Keyword.VIGILANCE)) { k |= Act2.L_VIG; }
        if (c.hasKeyword(Keyword.HASTE)) { k |= Act2.L_HASTE; }
        if (c.hasKeyword(Keyword.DEFENDER)) { k |= Act2.L_DEF; }
        if (c.hasKeyword(Keyword.HEXPROOF)) { k |= Act2.L_HEX; }
        if (c.hasKeyword(Keyword.INDESTRUCTIBLE)) { k |= Act2.L_INDES; }
        final boolean unb = mine && other != null && (!CombatUtil.canBeBlocked(c, null, other) || !canAnyOppCreatureBlock(c, other));
        if (unb) { k |= Act2.L_UNBLK; }
        // mine: the printed sense of "can't block"; theirs: cannot block NOW (tapped ones too) - the column sk_op_blockers
        if (mine ? (c.hasKeyword("CARDNAME can't block.") || c.hasKeyword("CARDNAME can't attack or block.")) : !CombatUtil.canBlock(c)) { k |= Act2.L_NOBLOCK; }
        if (unb || (k & (Act2.L_FLY | Act2.L_MENACE)) != 0 || c.hasKeyword(Keyword.INTIMIDATE) || c.hasKeyword(Keyword.FEAR) || c.hasKeyword(Keyword.SKULK)
            || c.hasKeyword(Keyword.SHADOW) || c.hasKeyword(Keyword.HORSEMANSHIP) || c.hasKeyword(Keyword.PROTECTION) || c.hasKeyword(Keyword.LANDWALK)) { k |= Act2.L_EVAS; }
        l.kw = k;
        return l;
    }

    private static boolean canAnyOppCreatureBlock(Card attacker, Player defender) {
        try {
            final int needBlk = (attacker.hasKeyword(Keyword.MENACE) || attacker.hasStartOfKeyword("CantBeBlockedByAmount LT2")) ? 2 : 1;
            int canBlk = 0;
            for (Card b : defender.getCreaturesInPlay()) {
                if (!b.isTapped() && CombatUtil.canBlock(b) && CombatUtil.canBlock(attacker, b)) {
                    if (++canBlk >= needBlk) { return true; }
                }
            }
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** [ENG2 11-14] u1 (act_steps.md 17.2): after blocks on my turn, the blockers declared against my attack and my unblocked
     *  attackers (0 / 0 when nothing attacked; NaN before blocks); remembered per player for the rest of the turn (main 2) */
    static final java.util.Map<Player, float[]> BLK = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    static void blockFacts(Game g, Player me, Act2.St st, int turn) {
        final forge.game.combat.Combat cb = g.getCombat();
        final PhaseType p = g.getPhaseHandler().getPhase();
        if (cb != null && p != null && !p.isBefore(PhaseType.COMBAT_DECLARE_BLOCKERS) && !p.isAfter(PhaseType.COMBAT_END)) {
            int blk = 0, unb = 0;
            final java.util.Set<Card> bs = new java.util.HashSet<>();
            for (Card a : cb.getAttackers()) {
                if (a.getController() != me) { continue; }
                final List<Card> b = cb.getBlockers(a);
                if (b.isEmpty()) { unb++; } else { bs.addAll(b); }
            }
            blk = bs.size();
            BLK.put(me, new float[] {turn, blk, unb});
        }
        final float[] f = BLK.get(me);
        if (f != null && (int) f[0] == turn) { st.blkN = f[1]; st.unblk = f[2]; }
        else if (me.getCreaturesAttackedThisTurn().isEmpty() && (p == null || p.isAfter(PhaseType.COMBAT_DECLARE_ATTACKERS))) { st.blkN = 0; st.unblk = 0; }
    }
}

/**
 * [FWIRE 2026-11-13] The ORDER layer of the step-wise model (notes/rl/act_steps.md 14.4, data/act2/models/oN.handover.json; a
 * port of rl/act2/ofit.py Pol.choose / rollout / ext). At a decision of my own turn that is not the land step and not inside
 * the declaration of attackers: (1) the base model scores the legal candidates, j = its choice (best score - margin of its
 * kind); PASS -> PASS. (2) PLAN = j, then the base model rolled ON THE RECORD (Act2.St) until it passes the turn; inside the
 * plan a candidate must be legal NOW and a cast must have c_mv <= st_mana_left of the simulated state. (3) GROUP = the legal
 * non-PASS candidates of the real state that are in the plan; fewer than two, or attackers only -> j. (4) the group
 * candidate with the best order-model score (the base row + the 11 columns Act2.OEXT). No Forge type in here.
 */
final class Act2Ord {
    private Act2Ord() { }

    /** is the candidate of the REAL state legal now (the engine's word; asked lazily, the caller memoises) */
    interface Legal { boolean ok(int kind, int card); }

    static final class Res {
        /** rows of the real step: the base choice, the answer (= j when the order model was not consulted) */
        int j = -1, chosen = -1;
        boolean consulted;
        int[] group = new int[0];
        double[] score = new double[0];
        float[][] ext = new float[0][];
        final Set<Long> plan = new HashSet<>();
        int steps;
    }

    static long key(int kind, int card) { return ((long) kind << 32) ^ (card & 0xffffffffL); }

    /** ofit.Pol.base_choice on the legal rows: the land step's rule, else the best (score - margin of the kind), PASS included */
    static int baseChoice(Act2 m, Act2.Rows r, boolean[] legal) {
        final int n = r.n();
        int best = -1;
        if (r.landStep) {
            if (r.p[n - 1] >= 0.5) { return n - 1; }
            for (int i = 0; i < n - 1; i++) { if (legal[i] && (best < 0 || r.p[i] > r.p[best])) { best = i; } }
            return best < 0 ? n - 1 : best;
        }
        double bq = 0;
        for (int i = 0; i < n; i++) {
            if (!legal[i]) { continue; }
            final double q = r.p[i] - m.margin(r.kind[i]);
            if (best < 0 || q > bq) { best = i; bq = q; }
        }
        return best;
    }

    static boolean[] legalRows(Act2 m, Act2.Rows r, Legal now, boolean planStep) {
        final int n = r.n(), iMana = m.ix("st_mana_left");
        final Act2.CardTab t = Act2.tab();
        final boolean[] lg = new boolean[n];
        lg[n - 1] = true;
        for (int i = 0; i < n - 1; i++) {
            lg[i] = now.ok(r.kind[i], r.card[i]) && (!planStep || r.kind[i] != Act2.CAST || t.mv(r.card[i]) <= r.x[i][iMana]);
        }
        return lg;
    }

    /** the decision at (tu, st) with rows r (scored by the base model). */
    static volatile boolean FULL_PLAN;
    static final java.util.concurrent.atomic.AtomicLong SHORT = new java.util.concurrent.atomic.AtomicLong();
    static Res choose(Act2 m, Act2.Turn tu, Act2.St st, Act2.Rows r, Legal now) {
        final Res o = new Res();
        final int n = r.n();
        final boolean[] lg = legalRows(m, r, now, false);
        o.j = baseChoice(m, r, lg);
        o.chosen = o.j;
        if (m.ord == null || r.landStep || st.phase == 1 || r.kind[o.j] == Act2.PASS) { return o; }
        // [ENG3 11-14] SPEED: the group below is a subset of the legal non-PASS rows and needs 2+ of them, one not an attack;
        // without that the answer is the base choice whatever the plan: skip the plan rollout (up to 40 rows() calls).
        // FULL_PLAN (the order parity test) keeps the plan, which the test compares.
        if (!FULL_PLAN) {
            int nl = 0;
            boolean nonAtk = false;
            for (int i = 0; i < n - 1; i++) { if (lg[i]) { nl++; nonAtk |= r.kind[i] != Act2.ATTACK; } }
            if (nl < 2 || !nonAtk) { SHORT.incrementAndGet(); return o; }
        }
        // ---- the plan: the base model rolled on the record from the state after j
        o.plan.add(key(r.kind[o.j], r.card[o.j]));
        Act2.St s2 = Act2.apply(tu, st, r.kind[o.j], r.card[o.j]);
        for (int it = 0; it < 40 && s2 != null; it++) {
            final Act2.Rows r2;
            Act2.SKIP_SCORE.set(Boolean.TRUE);
            try { r2 = m.rows(tu, s2); } finally { Act2.SKIP_SCORE.remove(); }
            final boolean[] lg2 = r2.n() > 1 ? legalRows(m, r2, now, true) : null;
            if (lg2 != null) {
                int cnt = 1;
                for (int k = 0; k < r2.n() - 1; k++) { if (lg2[k]) { cnt++; } }
                final float[][] lx = new float[cnt][];
                final int[] lidx = new int[cnt];
                int p = 0;
                for (int k = 0; k < r2.n() - 1; k++) { if (lg2[k]) { lx[p] = r2.x[k]; lidx[p++] = k; } }
                lx[p] = r2.x[r2.n() - 1]; lidx[p] = r2.n() - 1;
                final double[] lp = new double[cnt];
                m.trees.probBatch(lx, lp);
                for (int k = 0; k < cnt; k++) { r2.p[lidx[k]] = lp[k]; }
            }
            final int j2 = r2.n() > 1 ? baseChoice(m, r2, lg2) : 0;
            if (r2.kind[j2] != Act2.PASS) { o.plan.add(key(r2.kind[j2], r2.card[j2])); }
            s2 = Act2.apply(tu, s2, r2.kind[j2], r2.card[j2]);
            o.steps++;
        }
        // ---- the group
        final List<Integer> g = new ArrayList<>();
        boolean other = false;
        for (int i = 0; i < n - 1; i++) {
            if (lg[i] && o.plan.contains(key(r.kind[i], r.card[i]))) { g.add(i); other |= r.kind[i] != Act2.ATTACK; }
        }
        if (g.size() < 2 || !other) { return o; }
        // ---- ofit.ext: the 11 order columns from the rows and base scores of this step
        final int iMv = m.ix("c_mv"), iCre = m.ix("c_creature"), iMana = m.ix("st_mana_left");
        int ga = 0, gc = 0, gcre = 0;
        float gmv = 0;
        double attMax = Double.NaN;
        for (int i : g) {
            if (r.kind[i] == Act2.ATTACK) { ga++; }
            if (r.kind[i] == Act2.CAST) {
                gc++;
                final float mv = r.x[i][iMv];
                if (mv == mv) { gmv += mv; }
                if (r.x[i][iCre] == 1f) { gcre++; }
            }
        }
        for (int i = 0; i < n - 1; i++) { if (lg[i] && r.kind[i] == Act2.ATTACK && !(r.p[i] <= attMax)) { attMax = r.p[i]; } }
        o.consulted = true;
        o.group = new int[g.size()]; o.score = new double[g.size()]; o.ext = new float[g.size()][];
        int best = 0;
        for (int a = 0; a < g.size(); a++) {
            final int i = g.get(a);
            final float[] e = new float[Act2.OEXT.length];
            e[0] = (float) r.p[i]; e[1] = (float) r.p[n - 1]; e[2] = g.size(); e[3] = ga; e[4] = gc; e[5] = gmv; e[6] = r.x[0][iMana] - gmv;
            e[7] = Float.NaN;
            int pr = 0, mr = 0;
            for (int b : g) {
                if (r.p[b] > r.p[i]) { pr++; }
                if (r.kind[b] == Act2.CAST && r.x[b][iMv] > r.x[i][iMv]) { mr++; }
            }
            if (r.kind[i] == Act2.CAST) { e[7] = mr; }
            e[8] = pr; e[9] = (float) attMax; e[10] = gcre;
            final float[] x = new float[m.ordSrc.length];
            for (int c = 0; c < x.length; c++) { x[c] = m.ordSrc[c] >= 0 ? r.x[i][m.ordSrc[c]] : e[-m.ordSrc[c] - 1]; }
            o.group[a] = i; o.ext[a] = e; o.score[a] = m.ord.prob(x);
            if (o.score[a] > o.score[best]) { best = a; }
        }
        o.chosen = o.group[best];
        return o;
    }

    /**
     * The answer written INTO the base scores, so the player's own rules (best score - margin of its kind; a cast must beat
     * stopping = PASS or, before combat, the best attack minus its margin) give the order model's first action: the chosen row
     * gets the score that puts it just above the base choice, nothing else moves.
     */
    static void write(Act2 m, Act2.Rows r, Res o) {
        if (!o.consulted || o.chosen == o.j) { return; }
        r.p[o.chosen] = r.p[o.j] - m.margin(r.kind[o.j]) + m.margin(r.kind[o.chosen]) + 1e-6;
    }
}

/**
 * [ALLFMT 2026-11-14] u2, the FORMAT-GENERAL step model: u1's 271 columns (built by Act2 / Act2Live, untouched) + the M3 block
 * (rl/act3/u2.py has the names and the meaning; notes/rl/allfmt.md). Act2 writes a row BY THE MODEL'S NAMES and leaves the
 * columns it does not know NaN; this class fills the M3 block in a pre-hook of the model's Trees (Trees.pre), from a context
 * of the position (Ctx: every opponent, the team mate, the commanders) that Act3Live captures with each position.
 * Two players: the M3 block is a function of the row's own u1 columns (u2.from_u1 in Python), so the 17lands rows train it.
 * A model without the column m3_fmt never gets the hook: u1 and every older model score exactly as before.
 */
final class Act3 {
    static final String[] M3 = {"m3_fmt", "m3_seats", "m3_opp_alive", "m3_has_mate", "m3_o1_cmd_to_me", "m3_o1_cmd_from_me",
        "m3_o2_life", "m3_o2_pow", "m3_o2_cre", "m3_o2_maxpow", "m3_o2_evpow", "m3_o2_hand", "m3_o2_lands", "m3_o2_clock_on_me", "m3_o2_clock_on_them",
        "m3_o2_cmd_to_me", "m3_o2_cmd_from_me",
        "m3_o3_life", "m3_o3_pow", "m3_o3_cre", "m3_o3_maxpow", "m3_o3_evpow", "m3_o3_hand", "m3_o3_lands", "m3_o3_clock_on_me", "m3_o3_clock_on_them",
        "m3_o3_cmd_to_me", "m3_o3_cmd_from_me",
        "m3_all_pow_sum", "m3_all_pow_max", "m3_all_life_min", "m3_all_life_sum", "m3_all_cre_sum", "m3_all_hand_sum", "m3_all_evpow_sum",
        "m3_all_clock_on_me", "m3_n_can_kill_me",
        "m3_mt_life", "m3_mt_cre", "m3_mt_pow", "m3_mt_lands", "m3_mt_hand", "m3_mt_cmd_bf",
        "m3_cmd_cz", "m3_cmd_castable", "m3_cmd_tax", "m3_cmd_cost", "m3_cmd_bf", "m3_cmd_dmg_dealt_max", "m3_cmd_dmg_taken_max",
        "c3_is_cmd", "c3_rm_hits_all", "c3_sweep_net", "c3_free_any",
        "m3_lib_turns", "m3_fetch_ready", "m3_crackback_lethal", "m3_lethal_on_board", "m3_sweeper_losing", "m3_land_screw",
        "c3_draws_cards", "c3_net_lib_after", "c3_enters_tapped_tight", "c3_sweep_pow_net",
        "c3_trig_copy", "c3_trig_rm", "c3_trig_val"};
    static final int NM = M3.length;
    static int mx(String n) { for (int i = 0; i < NM; i++) { if (M3[i].equals(n)) { return i; } } throw new IllegalStateException(n); }
    static final int FMT = mx("m3_fmt"), SEATS = mx("m3_seats"), ALIVE = mx("m3_opp_alive"), MATE = mx("m3_has_mate"), O1TO = mx("m3_o1_cmd_to_me"),
        O1FROM = mx("m3_o1_cmd_from_me"), O2 = mx("m3_o2_life"), O3 = mx("m3_o3_life"), PSUM = mx("m3_all_pow_sum"), PMAX = mx("m3_all_pow_max"),
        LMIN = mx("m3_all_life_min"), LSUM = mx("m3_all_life_sum"), CSUM = mx("m3_all_cre_sum"), HSUM = mx("m3_all_hand_sum"), ESUM = mx("m3_all_evpow_sum"),
        CLK = mx("m3_all_clock_on_me"), KILL = mx("m3_n_can_kill_me"), MT = mx("m3_mt_life"), CMD = mx("m3_cmd_cz"), ISCMD = mx("c3_is_cmd"),
        RMALL = mx("c3_rm_hits_all"), SWEEP = mx("c3_sweep_net"), FREE = mx("c3_free_any"),
        LIBT = mx("m3_lib_turns"), FETCHR = mx("m3_fetch_ready"), CRK = mx("m3_crackback_lethal"), LETHAL = mx("m3_lethal_on_board"),
        SWLOSE = mx("m3_sweeper_losing"), SCREW = mx("m3_land_screw"), DRAWS = mx("c3_draws_cards"), LIBA = mx("c3_net_lib_after"),
        TAPT = mx("c3_enters_tapped_tight"), SWPOW = mx("c3_sweep_pow_net"),
        TCOPY = mx("c3_trig_copy"), TRM = mx("c3_trig_rm"), TVAL = mx("c3_trig_val");
    /** the per-opponent block of o2 / o3 (u2.OF): life pow cre maxpow evpow hand lands clock_on_me clock_on_them cmd_to_me cmd_from_me */
    static final int OFW = 11;

    /** the position's context: the M3 position values + what the row columns need about the other opponents */
    static final class Ctx {
        final float[] pv = new float[NM];
        float meLife;
        Player o1;
        boolean o1Set;
        int availMana = -1;
        java.util.Collection<Card> possAttackers;
        float liveLibTurns = Float.NaN, liveFetchReady = 0f, liveDrawEng = 0f, livePermDelta = 0f;
        boolean liveCrackback = false, liveLethal = false;
        /** the living opponents other than the model opponent: power, 20-scale life, creatures, hand, evasive power */
        float[] oPow = new float[0], oLife = new float[0], oCre = new float[0], oHand = new float[0], oEv = new float[0];
        /** their creatures (toughness, indestructible) for removal; per opponent: creatures able to block, any flier / reach */
        float[] tT = new float[0];
        boolean[] tInd = new boolean[0];
        int[] oBlk = new int[0];
        boolean[] oAir = new boolean[0];
        int mateCre;
        /** my castable commanders in the command zone: their card-table rows (to recognise the commander's CAST row) */
        final List<Integer> cmdIds = new ArrayList<>();
        /** card-table row IDs of cards in my hand whose removal sub-ability condition is currently NOT met on the live board */
        final java.util.Set<Integer> unmetRmIds = new java.util.HashSet<>();
        /** card-table row IDs of my creatures in play that cannot be legally blocked by at least one opponent q in opps */
        final java.util.Set<Integer> freeAtkIds = new java.util.HashSet<>();
        /** per card-table row ID in hand/command/battlefield: exact draw count, mass board value delta, tapland/karoo tightness, lethal kill-shot hits */
        final Map<Integer, Float> cardDraws = new HashMap<>(), cardSweepNet = new HashMap<>(), cardSweepCount = new HashMap<>(),
            cardTappedTight = new HashMap<>(), cardKillHits = new HashMap<>(),
            cardTrigCopy = new HashMap<>(), cardTrigRm = new HashMap<>(), cardTrigVal = new HashMap<>(), cardTrigRmBest = new HashMap<>();
        /** live mechanic flags detected from Forge cards in hand/command zone (even if missing in static keyword_table / card_table) */
        final java.util.Set<Integer> liveAttackTrigIds = new java.util.HashSet<>(), liveLfallIds = new java.util.HashSet<>(),
            liveEtbIds = new java.util.HashSet<>(), liveHasteIds = new java.util.HashSet<>();
        int liveLfallBoard = 0;
        { Arrays.fill(pv, Float.NaN); }
    }

    static final ThreadLocal<Ctx> CTX = new ThreadLocal<>();
    private static final Map<Trees, Act3> BY = new java.util.concurrent.ConcurrentHashMap<>();
    /** counters: 0 rows filled with a context, 1 rows filled without one (two-player mapping), 2 commander rows recognised */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(4);

    final int[] mIx = new int[NM];
    final int iOpPow, iOpLife, iOpCre, iOpHand, iOpEv, iClkOpp, iMeLife, iKind, iRmHits, iRmBest, iSweep, iFree, iDmgN, iMinN, iDmg, iX, iDestroy, iExile, iBounce,
        iPacify, iFight, iManaLeft, iMeMaxP, iFly, iUnb, iMen, iOpMaxP,
        iTurn, iMePow, iMeLands, iHLands, iLethalFree, iLandTapped, iHAff, iHAffLand, iCvDraw, iMv, iRmSweeper,
        iKEtb, iKTok, iKProw, iKTgt, iCre, iStNCast,
        iKAttTrig, iCHaste, iCLfall, iStPhase, iStLandAvail;
    /** the model's index of every card-table column (the CAST row's card columns), -1 = not in the model */
    final int[] cIx;
    /** compact active card-table column pairs (cIxActive[k] -> model feature idx, cTabJ[k] -> CardTab col idx) */
    final int[] cIxActive, cTabJ;

    private Act3(Trees t) {
        final Map<String, Integer> ix = new HashMap<>();
        for (int i = 0; i < t.names.length; i++) { ix.put(t.names[i], i); }
        for (int i = 0; i < NM; i++) { final Integer j = ix.get(M3[i]); mIx[i] = j == null ? -1 : j; }
        final java.util.function.ToIntFunction<String> g = n -> { final Integer j = ix.get(n); return j == null ? -1 : j; };
        iOpPow = g.applyAsInt("s_op_pow"); iOpLife = g.applyAsInt("s_op_life"); iOpCre = g.applyAsInt("s_op_cre"); iOpHand = g.applyAsInt("s_op_hand");
        iOpEv = g.applyAsInt("s_op_pow_evasive"); iClkOpp = g.applyAsInt("s_clock_opp"); iMeLife = g.applyAsInt("s_me_life"); iKind = g.applyAsInt("c_kind");
        iRmHits = g.applyAsInt("c_k_rm_hits"); iRmBest = g.applyAsInt("c_k_rm_best"); iSweep = g.applyAsInt("c_k_sweep_gain"); iFree = g.applyAsInt("c_k_free");
        iDmgN = g.applyAsInt("k_rm_damage_n"); iMinN = g.applyAsInt("k_rm_minus_n"); iDmg = g.applyAsInt("k_rm_damage"); iX = g.applyAsInt("k_x_cost");
        iDestroy = g.applyAsInt("k_rm_destroy"); iExile = g.applyAsInt("k_rm_exile"); iBounce = g.applyAsInt("k_rm_bounce"); iPacify = g.applyAsInt("k_rm_pacify");
        iFight = g.applyAsInt("k_rm_fight"); iManaLeft = g.applyAsInt("c_mana_left"); iMeMaxP = g.applyAsInt("s_me_max_pow");
        iFly = g.applyAsInt("k_flying"); iUnb = g.applyAsInt("k_unblockable"); iMen = g.applyAsInt("k_menace"); iOpMaxP = g.applyAsInt("s_op_max_pow");
        iTurn = g.applyAsInt("s_turn"); iMePow = g.applyAsInt("s_me_pow"); iMeLands = g.applyAsInt("s_me_lands"); iHLands = g.applyAsInt("s_h_lands");
        iLethalFree = g.applyAsInt("st_k_lethal_free"); iLandTapped = g.applyAsInt("c_land_tapped"); iHAff = g.applyAsInt("st_h_aff");
        iHAffLand = g.applyAsInt("st_h_aff_land"); iCvDraw = g.applyAsInt("c_cv_r_card_draw"); iMv = g.applyAsInt("c_mv");
        iRmSweeper = g.applyAsInt("k_rm_sweeper");
        iKEtb = g.applyAsInt("k_etb"); iKTok = g.applyAsInt("k_token_maker"); iKProw = g.applyAsInt("k_prowess");
        iKTgt = g.applyAsInt("k_targets"); iCre = g.applyAsInt("c_creature"); iStNCast = g.applyAsInt("st_n_cast");
        iKAttTrig = g.applyAsInt("k_attack_trig"); iCHaste = g.applyAsInt("c_haste"); iCLfall = g.applyAsInt("c_lfall");
        iStPhase = g.applyAsInt("st_phase"); iStLandAvail = g.applyAsInt("st_land_avail");
        final Act2.CardTab ct = Act2.tab();
        cIx = new int[ct.nc];
        int nAct = 0;
        for (int j = 0; j < ct.nc; j++) { cIx[j] = g.applyAsInt(ct.cnames[j]); if (cIx[j] >= 0) { nAct++; } }
        cIxActive = new int[nAct];
        cTabJ = new int[nAct];
        for (int j = 0, k = 0; j < ct.nc; j++) { if (cIx[j] >= 0) { cIxActive[k] = cIx[j]; cTabJ[k] = j; k++; } }
    }

    /** the M3 helper of a model; null (and no hook) when the model has no M3 block */
    static Act3 of(Act2 m) {
        if (m == null) { return null; }
        final Trees t = m.trees;
        final Act3 have = BY.get(t);
        if (have != null) { return have; }
        boolean u2 = false;
        for (String n : t.names) { if ("m3_fmt".equals(n)) { u2 = true; break; } }
        if (!u2) { return null; }
        return BY.computeIfAbsent(t, k -> { final Act3 a = new Act3(k); k.pre = a::fill; return a; });
    }

    private static float g(float[] x, int i) { return i < 0 ? Float.NaN : x[i]; }
    private void put(float[] x, int m, float v) { final int i = mIx[m]; if (i >= 0) { x[i] = v; } }
    private static float nz(float v) { return v == v ? v : 0f; }

    private boolean matchesId(float[] x, Iterable<Integer> ids) {
        return matchId(x, ids) != null;
    }

    private Integer matchId(float[] x, Iterable<Integer> ids) {
        final Act2.CardTab t = Act2.tab();
        final float[] tm = t.m;
        final int w = t.width;
        final int[] xa = cIxActive, tj = cTabJ;
        final int len = xa.length;
        for (int id : ids) {
            final int base = Act2.CardTab.z(id) * w + 7;
            boolean same = true;
            for (int k = 0; k < len; k++) {
                final float a = x[xa[k]], b = tm[base + tj[k]];
                if (a != b && (a == a || b == b)) { same = false; break; }
            }
            if (same) { return id; }
        }
        return null;
    }

    private Float matchMap(float[] x, Map<Integer, Float> map) {
        if (map == null || map.isEmpty()) { return null; }
        final Integer id = matchId(x, map.keySet());
        return id == null ? null : map.get(id);
    }

    private static boolean isRemovalSubApi(SpellAbility s) {
        if (s == null || s.getApi() == null) { return false; }
        final forge.game.ability.ApiType api = s.getApi();
        if (api == forge.game.ability.ApiType.Destroy || api == forge.game.ability.ApiType.DealDamage
                || api == forge.game.ability.ApiType.Sacrifice || api == forge.game.ability.ApiType.DestroyAll
                || api == forge.game.ability.ApiType.DamageAll) {
            return true;
        }
        if (api == forge.game.ability.ApiType.ChangeZone || api == forge.game.ability.ApiType.ChangeZoneAll) {
            return "Battlefield".equals(s.getParam("Origin"));
        }
        if (api == forge.game.ability.ApiType.Pump || api == forge.game.ability.ApiType.PumpAll) {
            final String nd = s.getParam("NumDef");
            return nd != null && nd.startsWith("-");
        }
        return false;
    }

    static boolean hasUnmetRemovalSubCondition(Card c, Player me) {
        if (c == null || me == null) { return false; }
        try {
            final SpellAbility sa = c.getFirstSpellAbility();
            if (sa == null || isRemovalSubApi(sa)) { return false; }
            sa.setActivatingPlayer(me);
            for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
                s.setActivatingPlayer(me);
                if (s.getConditions() != null && isRemovalSubApi(s) && !s.getConditions().areMet(s)) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /** Trees.pre: the M3 block of one row (idempotent; reads only u1 columns of the row and the thread's context) */
    void fill(float[] x) {
        final Ctx c = CTX.get();
        if (c == null) { CNT.incrementAndGet(1); fill2p(x); return; }
        CNT.incrementAndGet(0);
        for (int m = 0; m < NM; m++) { if (m < PSUM || (m >= MT && m < ISCMD)) { put(x, m, c.pv[m]); } }
        // ---- aggregates: the model opponent from the row's own columns, the others from the context
        final float p1 = g(x, iOpPow), l1 = g(x, iOpLife);
        float psum = p1, pmax = p1, lmin = l1, lsum = l1, csum = g(x, iOpCre), hsum = g(x, iOpHand), esum = g(x, iOpEv);
        int kill = p1 >= c.meLife ? 1 : 0;
        for (int k = 0; k < c.oPow.length; k++) {
            psum = nz(psum) + c.oPow[k]; pmax = Math.max(nz(pmax), c.oPow[k]); lmin = lmin == lmin ? Math.min(lmin, c.oLife[k]) : c.oLife[k];
            lsum = nz(lsum) + c.oLife[k]; csum = nz(csum) + c.oCre[k]; hsum = nz(hsum) + c.oHand[k]; esum = nz(esum) + c.oEv[k];
            if (c.oPow[k] >= c.meLife) { kill++; }
        }
        put(x, PSUM, psum); put(x, PMAX, pmax); put(x, LMIN, lmin); put(x, LSUM, lsum); put(x, CSUM, csum); put(x, HSUM, hsum); put(x, ESUM, esum);
        put(x, CLK, c.oPow.length == 0 ? g(x, iClkOpp) : Act2.clock(c.meLife, psum)); put(x, KILL, kill);
        // ---- row columns
        final float kind = g(x, iKind);
        boolean cmd = false;
        if (kind == Act2.CAST && !c.cmdIds.isEmpty()) {
            cmd = matchesId(x, c.cmdIds);
            if (cmd) { CNT.incrementAndGet(2); }
        }
        put(x, ISCMD, cmd ? 1 : 0);
        if (kind == Act2.CAST) {
            if (iKAttTrig >= 0 && !c.liveAttackTrigIds.isEmpty() && matchesId(x, c.liveAttackTrigIds)) { x[iKAttTrig] = 1f; }
            if (iCLfall >= 0 && !c.liveLfallIds.isEmpty() && matchesId(x, c.liveLfallIds)) { x[iCLfall] = 1f; }
            if (iKEtb >= 0 && !c.liveEtbIds.isEmpty() && matchesId(x, c.liveEtbIds)) { x[iKEtb] = 1f; }
            if (iCHaste >= 0 && !c.liveHasteIds.isEmpty() && matchesId(x, c.liveHasteIds)) { x[iCHaste] = 1f; }
        }
        if (kind == Act2.CAST && !c.unmetRmIds.isEmpty() && matchesId(x, c.unmetRmIds)) {
            if (iRmHits >= 0) { x[iRmHits] = 0f; }
            if (iExile >= 0) { x[iExile] = 0f; }
            if (iDestroy >= 0) { x[iDestroy] = 0f; }
            put(x, RMALL, 0f);
        } else {
            final float hits = g(x, iRmHits);
            final Float kh = kind == Act2.CAST ? matchMap(x, c.cardKillHits) : null;
            final Float trm = kind == Act2.CAST ? matchMap(x, c.cardTrigRm) : null;
            final Float trmBest = kind == Act2.CAST ? matchMap(x, c.cardTrigRmBest) : null;
            if (kind == Act2.CAST && trm != null && trm > 0f && hits != hits && iRmHits >= 0) {
                x[iRmHits] = trm;
                if (iRmBest >= 0 && trmBest != null) { x[iRmBest] = trmBest; }
            }
            final float extraRm = (kh != null ? kh : 0f) + (trm != null ? trm : 0f);
            if (hits == hits && kind == Act2.CAST) {
                float extra = 0;
                final float dn = g(x, iDmgN), mn = g(x, iMinN), nn = dn != dn ? mn : mn != mn ? dn : Math.max(dn, mn);
                int mode = 0;
                float lim = 0;
                if (nn == nn) { mode = 1; lim = nn; }
                else if (g(x, iDmg) == 1f && g(x, iX) == 1f) { mode = 1; lim = g(x, iManaLeft); }
                else if (g(x, iDestroy) == 1f) { mode = 2; }
                else if (g(x, iExile) == 1f || g(x, iBounce) == 1f || g(x, iPacify) == 1f) { mode = 3; }
                else if (g(x, iFight) == 1f) { mode = 1; lim = g(x, iMeMaxP); }
                for (int j = 0; j < c.tT.length && mode != 0; j++) {
                    if (mode == 1 ? c.tT[j] <= lim : mode == 2 ? !c.tInd[j] : true) { extra++; }
                }
                put(x, RMALL, hits + extra + extraRm);
            } else if (extraRm > 0f) {
                put(x, RMALL, (hits == hits ? hits : 0f) + extraRm);
            } else { put(x, RMALL, hits); }
        }
        final float sw = g(x, iSweep);
        float oc = 0;
        for (float v : c.oCre) { oc += v; }
        final Float swCnt = kind == Act2.CAST ? matchMap(x, c.cardSweepCount) : null;
        put(x, SWEEP, swCnt != null ? swCnt : (sw == sw ? sw + oc - c.mateCre : sw));
        final float fr = g(x, iFree);
        if (fr == fr && fr < 1f && kind == Act2.ATTACK) {
            final boolean fly = g(x, iFly) == 1f, unb = g(x, iUnb) == 1f, men = g(x, iMen) == 1f;
            boolean any = !c.freeAtkIds.isEmpty() && matchesId(x, c.freeAtkIds);
            for (int k = 0; k < c.oBlk.length && !any; k++) { any = c.oBlk[k] == 0 || (fly && !c.oAir[k]) || unb || (men && c.oBlk[k] <= 1); }
            put(x, FREE, any ? 1 : 0);
        } else { put(x, FREE, fr); }
        fillRules(x, c, psum, kind);
    }

    /** u2.from_u1: a row of a two-player game (or with no context) */
    void fill2p(float[] x) {
        put(x, FMT, 0); put(x, SEATS, 2); put(x, ALIVE, 1); put(x, MATE, 0); put(x, O1TO, 0); put(x, O1FROM, 0);
        for (int m = O2; m < O2 + 2 * OFW; m++) { put(x, m, Float.NaN); }
        final float p = g(x, iOpPow), l = g(x, iOpLife);
        put(x, PSUM, p); put(x, PMAX, p); put(x, LMIN, l); put(x, LSUM, l); put(x, CSUM, g(x, iOpCre)); put(x, HSUM, g(x, iOpHand)); put(x, ESUM, g(x, iOpEv));
        put(x, CLK, g(x, iClkOpp)); put(x, KILL, p >= g(x, iMeLife) ? 1 : 0);
        for (int m = MT; m < ISCMD; m++) { put(x, m, 0); }
        put(x, ISCMD, 0); put(x, RMALL, g(x, iRmHits)); put(x, SWEEP, g(x, iSweep)); put(x, FREE, g(x, iFree));
        fillRules(x, null, p, g(x, iKind));
    }

    /** fills the 10 rule-derived M3 columns; at 2p Limited (c == null || c.pv[SEATS] == 2 && c.pv[FMT] == 0) uses pure u1 formulas so parity.py matches bit for bit */
    void fillRules(float[] x, Ctx c, float psum, float kind) {
        final boolean is2pLim = c == null || (c.pv[SEATS] == 2f && c.pv[FMT] == 0f);
        final float turn = nz(g(x, iTurn));
        final float meLife = is2pLim ? g(x, iMeLife) : c.meLife;
        final float mePow = nz(g(x, iMePow)), mtPow = is2pLim ? 0f : nz(c.pv[MT + 2]);
        final float effOurPow = mePow + 0.35f * mtPow;
        final float libTurns = (!is2pLim && c.liveLibTurns == c.liveLibTurns) ? c.liveLibTurns : Math.max(0f, 33f - turn);
        final float fetchReady = is2pLim ? 0f : c.liveFetchReady;
        final float crackback = (!is2pLim && c.liveCrackback) || (psum >= meLife) ? 1f : 0f;
        final float lethal = (g(x, iLethalFree) >= 1f || (!is2pLim && c.liveLethal)) ? 1f : 0f;
        final float permDelta = is2pLim ? 0f : c.livePermDelta;
        final float swLose = Math.max(0f, (psum - effOurPow + permDelta) / Math.max(5f, meLife));
        final float targetMana = Math.min(7f, Math.max(3f, (turn + 1f) * 0.5f));
        final float effMana = nz(g(x, iMeLands)) + Math.min(2f, nz(g(x, iHLands)) + 0.5f * fetchReady);
        final float screw = Math.max(0f, (targetMana - effMana) / targetMana);
        put(x, LIBT, libTurns);
        put(x, FETCHR, fetchReady);
        put(x, CRK, crackback);
        put(x, LETHAL, lethal);
        put(x, SWLOSE, swLose);
        put(x, SCREW, screw);
        float draws = 0f;
        if (kind == Act2.CAST) {
            final Float exactDraws = !is2pLim ? matchMap(x, c.cardDraws) : null;
            if (exactDraws != null) {
                draws = exactDraws;
            } else {
                final float cvd = g(x, iCvDraw), mv = nz(g(x, iMv));
                if (cvd == cvd && cvd > 0.35f) { draws += Math.max(1f, (float) Math.round(mv * 0.5f)); }
                if (!is2pLim) { draws += c.liveDrawEng; }
            }
        } else if (!is2pLim && (kind == Act2.LAND || kind == Act2.ATTACK)) {
            final Float exactDraws = matchMap(x, c.cardDraws);
            if (exactDraws != null) { draws = exactDraws; }
        }
        put(x, DRAWS, draws);
        put(x, LIBA, Math.max(0f, libTurns - draws));
        float tapt = (kind == Act2.LAND && g(x, iLandTapped) == 1f && g(x, iHAffLand) > g(x, iHAff)) ? 1f : 0f;
        if (!is2pLim && kind == Act2.LAND) {
            final Float exactTapt = matchMap(x, c.cardTappedTight);
            if (exactTapt != null) { tapt = Math.max(tapt, exactTapt); }
        }
        put(x, TAPT, tapt);
        final float swGain = g(x, iSweep);
        float swPow = (kind == Act2.CAST && (g(x, iRmSweeper) == 1f || swGain == swGain)) ? (psum - effOurPow) : 0f;
        if (!is2pLim && kind == Act2.CAST) {
            final Float exactSw = matchMap(x, c.cardSweepNet);
            if (exactSw != null) { swPow = exactSw; }
        }
        put(x, SWPOW, swPow);
        final float rmAll = nz(g(x, mIx[RMALL]));
        final boolean isEtbOrCmd = g(x, iKEtb) == 1f || g(x, mIx[ISCMD]) == 1f || g(x, iCre) == 1f;
        float trigRm = (kind == Act2.CAST && isEtbOrCmd) ? rmAll : 0f;
        final float nCast = nz(g(x, iStNCast)), cmdBf = nz(g(x, mIx[CMD + 4])), hAff = nz(g(x, iHAff));
        final boolean isTgt = g(x, iKTgt) == 1f, isCmd = g(x, mIx[ISCMD]) == 1f;
        float trigCopy = kind == Act2.CAST
                ? (((nCast >= 1f && cmdBf >= 1f && isTgt) || (isCmd && hAff >= 2f)) ? 1f : (nCast == 0f && cmdBf >= 1f && hAff >= 2f ? 0.5f : 0f))
                : 0f;
        final boolean isPhase0 = nz(g(x, iStPhase)) == 0f;
        final boolean hasCombatTrig = isPhase0 && (g(x, iKAttTrig) == 1f || g(x, iCHaste) == 1f);
        final boolean hasLfallTrig = g(x, iCLfall) == 1f && g(x, iStLandAvail) == 1f;
        float trigVal = kind == Act2.CAST
                ? (nz(g(x, iKEtb)) + nz(g(x, iKTok)) + nz(g(x, iKProw)) + nz(g(x, mIx[ISCMD])) + 0.5f * cmdBf
                    + (hasCombatTrig ? 1.2f : 0f) + (hasLfallTrig ? 1.2f : 0f))
                : 0f;
        if (!is2pLim && kind == Act2.CAST) {
            final Float liveCopy = matchMap(x, c.cardTrigCopy);
            if (liveCopy != null) { trigCopy = Math.max(trigCopy, liveCopy); }
            final Float liveRm = matchMap(x, c.cardTrigRm);
            if (liveRm != null) { trigRm = Math.max(trigRm, liveRm); }
            final Float liveVal = matchMap(x, c.cardTrigVal);
            if (liveVal != null) { trigVal = Math.max(trigVal, liveVal); }
        }
        put(x, TCOPY, trigCopy);
        put(x, TRM, trigRm);
        put(x, TVAL, trigVal);
    }

    // ------------------------------------------------------------------ the context of a position
    static boolean isOpp(Player me, Player q) { return q != null && q != me && me.isOpponentOf(q); }
    static boolean isMate(Player me, Player q) { return q != null && q != me && !me.isOpponentOf(q); }
    static int power(Player q) {
        int pw = 0;
        for (Card c : q.getCreaturesInPlay()) { pw += Math.max(0, c.getNetPower()); }
        return pw;
    }
    static boolean moreThreat(Player a, Player b) {
        final int pa = power(a), pb = power(b);
        return pa != pb ? pa > pb : a.getLife() > b.getLife();
    }
    static float lifeK(Player p) {
        final int s = p.getStartingLife();
        return s <= 20 ? 1f : s / 20f;
    }
    static float life20(Player q) { return q.getLife() / lifeK(q); }

    static List<Player> opps(Player me) {
        final List<Player> r = new ArrayList<>();
        final List<Player> all = new ArrayList<>(me.getGame().getPlayers());
        final int at = all.indexOf(me);
        for (int k = 1; k <= all.size(); k++) {
            final Player q = all.get(((at < 0 ? 0 : at) + k) % all.size());
            if (q == me || q.hasLost() || r.contains(q)) { continue; }
            if (me.isOpponentOf(q)) { r.add(q); }
        }
        return r;
    }

    static List<Player> mates(Player me) {
        final List<Player> r = new ArrayList<>();
        final List<Player> all = new ArrayList<>(me.getGame().getPlayers());
        final int at = all.indexOf(me);
        for (int k = 1; k <= all.size(); k++) {
            final Player q = all.get(((at < 0 ? 0 : at) + k) % all.size());
            if (q == me || q.hasLost() || r.contains(q)) { continue; }
            if (!me.isOpponentOf(q)) { r.add(q); }
        }
        return r;
    }

    static int reach(Player me, Player q, java.util.Collection<Card> atts, boolean[] dead) {
        final List<Card> as = new ArrayList<>();
        for (Card a : atts) {
            if (CombatUtil.canAttack(a, q)) { as.add(a); }
        }
        as.sort((x, y) -> Math.max(0, y.getNetPower()) != Math.max(0, x.getNetPower())
            ? Math.max(0, y.getNetPower()) - Math.max(0, x.getNetPower()) : x.getId() - y.getId());
        final List<Card> bs = new ArrayList<>();
        for (Card b : q.getCreaturesInPlay()) {
            if (!b.isTapped() && CombatUtil.canBlock(b)) { bs.add(b); }
        }
        final boolean[] used = new boolean[bs.size()];
        // who can block whom, asked once: the loops below asked CombatUtil.canBlock (a walk over every static ability in the game)
        // about attackers x blockers x attackers times - a fifth of the CPU on boards with a dozen tokens a side
        final boolean[][] can = new boolean[as.size()][bs.size()];
        for (int i = 0; i < as.size(); i++) { for (int j = 0; j < bs.size(); j++) { can[i][j] = CombatUtil.canBlock(as.get(i), bs.get(j)); } }
        int dmg = 0;
        boolean cmd = false;
        for (int i = 0; i < as.size(); i++) {
            final Card a = as.get(i);
            final int need = a.hasKeyword(Keyword.MENACE) ? 2 : 1;
            final int[] pick = new int[need];
            int got = 0, soak = 0;
            for (int n = 0; n < need; n++) {
                int best = -1, bestFlex = Integer.MAX_VALUE;
                for (int j = 0; j < bs.size(); j++) {
                    if (used[j] || (n == 1 && j == pick[0]) || !can[i][j]) { continue; }
                    int flex = 0;
                    for (int k = i + 1; k < as.size(); k++) {
                        if (can[k][j]) { flex++; }
                    }
                    if (flex < bestFlex) { bestFlex = flex; best = j; }
                }
                if (best < 0) { break; }
                pick[n] = best;
                got++;
            }
            int hit = a.hasKeyword(Keyword.INFECT) ? 0 : Math.max(0, a.getNetPower()) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
            if (got == need) {
                for (int n = 0; n < need; n++) { used[pick[n]] = true; soak += Math.max(0, bs.get(pick[n]).getNetToughness()); }
                hit = a.hasKeyword(Keyword.TRAMPLE) ? Math.max(0, hit - soak) : 0;
            }
            dmg += hit;
            if (hit > 0 && a.isCommander() && q.getCommanderDamage(a) + hit >= 21) { cmd = true; }
        }
        if (dead != null) { dead[0] = cmd || (dmg > 0 && dmg >= q.getLife()); }
        return dmg;
    }

    static boolean crackBackPod(Player me, Player dead, java.util.Collection<Card> atts) {
        int home = 0;
        for (Card c : me.getCreaturesInPlay()) {
            final boolean goes = atts.contains(c) && CombatUtil.canAttack(c, dead);
            if (goes ? c.hasKeyword(Keyword.VIGILANCE) : !c.isTapped()) { home++; }
        }
        final List<Integer> pows = new ArrayList<>();
        for (Player q : opps(me)) {
            if (q == dead) { continue; }
            for (Card c : q.getCreaturesInPlay()) {
                final int pw = Math.max(0, c.getNetPower());
                if (pw > 0 && !c.hasKeyword(Keyword.DEFENDER)) {
                    final boolean cmd = c.isCommander() && me.getCommanderDamage(c) + Math.max(0, c.getNetCombatDamage()) >= 21;
                    pows.add(pw + (cmd ? 1000 : 0));
                }
            }
        }
        pows.sort(java.util.Collections.reverseOrder());
        int dmg = 0;
        boolean cmdKill = false;
        for (int i = home; i < pows.size(); i++) { dmg += pows.get(i) % 1000; cmdKill |= pows.get(i) >= 1000; }
        return dmg >= me.getLife() || cmdKill;
    }

    static Player kill(Player me, java.util.Collection<Card> atts) {
        Player kill = null;
        final boolean[] dead = new boolean[1];
        for (Player q : opps(me)) {
            reach(me, q, atts, dead);
            if (dead[0] && !crackBackPod(me, q, atts) && (kill == null || q.getLife() < kill.getLife() || (q.getLife() == kill.getLife() && moreThreat(q, kill)))) { kill = q; }
        }
        return kill;
    }

    static int loss(Player me, Player q, java.util.Collection<Card> atts) {
        final List<Card> bs = new ArrayList<>();
        for (Card b : q.getCreaturesInPlay()) { if (!b.isTapped() && CombatUtil.canBlock(b)) { bs.add(b); } }
        bs.sort((x, y) -> Math.max(0, y.getNetPower()) != Math.max(0, x.getNetPower())
            ? Math.max(0, y.getNetPower()) - Math.max(0, x.getNetPower()) : x.getId() - y.getId());
        final List<Card> left = new ArrayList<>();
        for (Card a : atts) { if (CombatUtil.canAttack(a, q)) { left.add(a); } }
        int lost = 0;
        for (Card b : bs) {
            Card take = null;
            int tv = -1;
            final int bpw = Math.max(0, b.getNetPower());
            for (Card a : left) {
                if (a.hasKeyword(Keyword.INDESTRUCTIBLE) || !CombatUtil.canBlock(a, b)) { continue; }
                final boolean kills = bpw > 0 && (b.hasKeyword(Keyword.DEATHTOUCH) || bpw >= a.getNetToughness() - a.getDamage());
                final int v = Math.max(0, a.getNetPower()) + Math.max(0, a.getNetToughness());
                if (kills && v > tv) { tv = v; take = a; }
            }
            if (take != null) { left.remove(take); lost += tv; }
        }
        return lost;
    }

    static Player defender(Player me, java.util.Collection<Card> atts) {
        final Player kill = kill(me, atts);
        if (kill != null) { return kill; }
        Player best = null;
        int bestLoss = 0;
        for (Player q : opps(me)) {
            boolean any = false;
            for (Card a : atts) { any |= CombatUtil.canAttack(a, q); }
            if (!any) { continue; }
            final int l = loss(me, q, atts);
            if (best == null || l < bestLoss || (l == bestLoss && moreThreat(q, best))) { best = q; bestLoss = l; }
        }
        return best;
    }

    static Player modelOpp(Game g, Player me, boolean phase0) {
        final forge.game.phase.PhaseHandler ph = g.getPhaseHandler();
        final forge.game.combat.Combat combat = g.getCombat();
        final Player turn = ph.getPlayerTurn();
        if (turn == me) {
            if (combat != null && !phase0) {
                Player best = null;
                int bn = 0;
                for (Player q : opps(me)) {
                    int n = 0;
                    for (Card a : combat.getAttackers()) {
                        if (a.getController() == me && combat.getDefenderPlayerByAttacker(a) == q) { n++; }
                    }
                    if (n > bn) { bn = n; best = q; }
                }
                if (best != null) { return best; }
            }
            final forge.game.phase.PhaseType p = ph.getPhase();
            if (phase0 || p == forge.game.phase.PhaseType.COMBAT_BEGIN || p == forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS) {
                final Player d = defender(me, CombatUtil.getPossibleAttackers(me));
                if (d != null) { return d; }
            }
        } else if (combat != null && turn != null && isOpp(me, turn) && !turn.hasLost()) {
            for (Card a : combat.getAttackers()) {
                if (combat.getDefenderPlayerByAttacker(a) == me) { return turn; }
            }
        }
        Player best = null;
        for (Player q : opps(me)) {
            if (best == null || moreThreat(q, best)) { best = q; }
        }
        return best;
    }

    static int fmt(Game g) {
        for (Player p : g.getRegisteredPlayers()) { if (!p.getCommanders().isEmpty()) { return 2; } }
        try {
            final String t = String.valueOf(g.getRules().getGameType()).toLowerCase(java.util.Locale.ROOT);
            if (t.contains("sealed") || t.contains("draft") || t.contains("limited")) { return 0; }
        } catch (RuntimeException e) { return 0; }
        return 1;
    }

    private static int cmdDmg(Player victim, Player from) {
        int d = 0;
        for (Card c : from.getCommanders()) { d = Math.max(d, victim.getCommanderDamage(c)); }
        return d;
    }

    /** the context of `me` now; o1 = the model opponent of the rows (Pod.modelOpp with the same phase0) */
    static Ctx ctx(Act2 m, Game g, Player me, boolean phase0) {
        final Ctx c = new Ctx();
        final float[] v = c.pv;
        c.meLife = me.getLife();
        final int myPow = Pod.power(me);
        final Player o1 = Pod.modelOpp(g, me, phase0);
        c.o1 = o1;
        c.o1Set = true;
        final List<Player> opps = new ArrayList<>(), mates = new ArrayList<>();
        for (Player q : g.getPlayers()) {
            if (q == me || q.hasLost()) { continue; }
            if (Pod.isOpp(me, q)) { if (q != o1) { opps.add(q); } } else { mates.add(q); }
        }
        opps.sort((a, b) -> Pod.moreThreat(a, b) ? -1 : Pod.moreThreat(b, a) ? 1 : 0);
        v[FMT] = fmt(g);
        v[SEATS] = g.getRegisteredPlayers().size();
        v[ALIVE] = opps.size() + (o1 != null ? 1 : 0);
        boolean mate = false;
        for (Player q : g.getRegisteredPlayers()) { if (Pod.isMate(me, q)) { mate = true; } }
        v[MATE] = mate ? 1 : 0;
        v[O1TO] = o1 == null ? 0 : cmdDmg(me, o1);
        v[O1FROM] = o1 == null ? 0 : cmdDmg(o1, me);
        final int n = opps.size();
        c.oPow = new float[n]; c.oLife = new float[n]; c.oCre = new float[n]; c.oHand = new float[n]; c.oEv = new float[n];
        c.oBlk = new int[n]; c.oAir = new boolean[n];
        final List<Float> tt = new ArrayList<>();
        final List<Boolean> ti = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            final Player q = opps.get(k);
            float pw = 0, mp = 0, ev = 0;
            int cre = 0, blk = 0;
            boolean air = false;
            for (Card cr : q.getCreaturesInPlay()) {
                final float p = Math.max(0, cr.getNetPower());
                cre++; pw += p; mp = Math.max(mp, p);
                final Act2.Lv l = Act2Live.lv(cr, me, false);
                boolean crEv = (l.kw & Act2.L_EVAS) != 0;
                if (!crEv) {
                    try {
                        final int needBlk = cr.hasKeyword(Keyword.MENACE) ? 2 : 1;
                        int canBlk = 0;
                        for (Card mb : me.getCreaturesInPlay()) {
                            if (!mb.isTapped() && CombatUtil.canBlock(mb) && CombatUtil.canBlock(cr, mb)) {
                                if (++canBlk >= needBlk) { break; }
                            }
                        }
                        if (canBlk < needBlk) { crEv = true; }
                    } catch (RuntimeException ignored) { }
                }
                if (crEv) { ev += p; }
                if (!cr.isTapped() && CombatUtil.canBlock(cr)) {
                    blk++;
                    if (cr.hasKeyword(Keyword.FLYING) || cr.hasKeyword(Keyword.REACH)) { air = true; }
                }
                tt.add((float) cr.getNetToughness()); ti.add(cr.hasKeyword(Keyword.INDESTRUCTIBLE));
            }
            if (m != null) {
                for (Card mc : me.getCreaturesInPlay()) {
                    try {
                        final int needBlk = mc.hasKeyword(Keyword.MENACE) ? 2 : 1;
                        int canBlk = 0;
                        for (Card cr : q.getCreaturesInPlay()) {
                            if (!cr.isTapped() && CombatUtil.canBlock(cr) && CombatUtil.canBlock(mc, cr)) {
                                if (++canBlk >= needBlk) { break; }
                            }
                        }
                        if (canBlk < needBlk) { c.freeAtkIds.add(m.ids().of(Act2Live.name(mc))); }
                    } catch (RuntimeException ignored) { }
                }
            }
            c.oPow[k] = pw; c.oLife[k] = Pod.life20(q); c.oCre[k] = cre; c.oHand[k] = q.getCardsIn(ZoneType.Hand).size(); c.oEv[k] = ev;
            c.oBlk[k] = blk; c.oAir[k] = air;
            if (k < 2) {
                final int b = k == 0 ? O2 : O3;
                v[b] = c.oLife[k]; v[b + 1] = pw; v[b + 2] = cre; v[b + 3] = mp; v[b + 4] = ev; v[b + 5] = c.oHand[k]; v[b + 6] = q.getLandsInPlay().size();
                v[b + 7] = Act2.clock(c.meLife, pw); v[b + 8] = Act2.clock(q.getLife(), myPow); v[b + 9] = cmdDmg(me, q); v[b + 10] = cmdDmg(q, me);
            }
        }
        c.tT = new float[tt.size()]; c.tInd = new boolean[tt.size()];
        for (int j = 0; j < tt.size(); j++) { c.tT[j] = tt.get(j); c.tInd[j] = ti.get(j); }
        // ---- the team mate (the first one alive; zeros without one)
        for (int j = MT; j < MT + 6; j++) { v[j] = 0; }
        if (!mates.isEmpty()) {
            final Player q = mates.get(0);
            int cre = 0, pw = 0;
            for (Card cr : q.getCreaturesInPlay()) { cre++; pw += Math.max(0, cr.getNetPower()); }
            boolean cbf = false;
            for (Card cm : q.getCommanders()) { final Card s = g.getCardState(cm); if (s != null && s.isInZone(ZoneType.Battlefield)) { cbf = true; } }
            v[MT] = Pod.life20(q); v[MT + 1] = cre; v[MT + 2] = pw; v[MT + 3] = q.getLandsInPlay().size(); v[MT + 4] = q.getCardsIn(ZoneType.Hand).size();
            v[MT + 5] = cbf ? 1 : 0;
            for (Player q2 : mates) { c.mateCre += q2.getCreaturesInPlay().size(); }
        }
        // ---- my commanders & hand conditional removal
        final int availMana;
        {
            int am = 0;
            try { am = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); } catch (RuntimeException e) { am = me.getLandsInPlay().size(); }
            availMana = am;
        }
        c.availMana = availMana;
        int cz = 0, bf = 0, castable = 0, tax = Integer.MAX_VALUE, cost = Integer.MAX_VALUE, dealt = 0, taken = 0;
        final boolean myMain = g.getPhaseHandler().getPlayerTurn() == me && g.getPhaseHandler().getPhase() != null && g.getPhaseHandler().getPhase().isMain()
            && g.getStack().isEmpty();
        for (Card cm0 : me.getCommanders()) {
            final Card cm = g.getCardState(cm0);
            if (cm == null) { continue; }
            if (cm.isInZone(ZoneType.Battlefield)) { bf++; }
            if (!cm.isInZone(ZoneType.Command)) { continue; }
            cz++;
            int t;
            try { t = Pod.commanderTax(me, cm0); } catch (RuntimeException e) { t = 0; }
            tax = Math.min(tax, t);
            cost = Math.min(cost, cm.getCMC() + t);
            if (myMain) {
                // the command-zone cast is a separate play ability (the card's first ability answers canPlay false there): mana
                // estimate >= mana value + tax at sorcery timing (colours: the deck's identity makes them rare blockers)
                final SpellAbility sa = cm.getFirstSpellAbility();
                final boolean ok = sa != null && (cm.isCreature() || cm.isPlaneswalker() || sa.isSpell()) && availMana >= cm.getCMC() + t;
                if (ok && m != null) {
                    castable++;
                    final int cid = m.ids().of(Act2Live.name(cm));
                    c.cmdIds.add(cid);
                    scoreHandOrCmdCard(c, me, g, cm, sa, cid, availMana);
                }
            }
        }
        for (Player q : g.getRegisteredPlayers()) {
            if (q == me) { continue; }
            dealt = Math.max(dealt, cmdDmg(q, me));
            taken = Math.max(taken, cmdDmg(me, q));
        }
        v[CMD] = cz; v[CMD + 1] = castable > 0 ? 1 : 0; v[CMD + 2] = cz > 0 ? tax : 0; v[CMD + 3] = cz > 0 ? cost : 0; v[CMD + 4] = bf;
        v[CMD + 5] = dealt; v[CMD + 6] = taken;
        // ---- rule-derived live signals (library turns, fetch ready, crack-back lethality, lethal attack on board)
        int eng = 0, fetch = 0, myNonl = 0, oppNonl = 0;
        for (Card bc : me.getCardsIn(ZoneType.Battlefield)) {
            if (!bc.isLand()) {
                myNonl++;
                if (Tab.hasLandfallTrigger(bc)) { c.liveLfallBoard++; }
            }
            for (forge.game.trigger.Trigger t : bc.getTriggers()) {
                final SpellAbility sa = t.getOverridingAbility();
                if (sa != null ? Feat.selfDrawMill(sa) : t.hasParam("Execute") && Feat.selfDrawMill(bc.getSVar(t.getParam("Execute")))) { eng++; }
            }
            if (bc.isLand() && !bc.isTapped()) {
                for (SpellAbility sa : bc.getSpellAbilities()) {
                    if (Tab.fetchKind(sa, me) > 0) { fetch++; break; }
                }
            }
            if (m != null && bc.isCreature()) {
                try {
                    final int ad = Pod.attackDraw(me, bc);
                    if (ad > 0) { c.cardDraws.merge(m.ids().of(Act2Live.name(bc)), (float) ad, Math::max); }
                } catch (RuntimeException ignored) { }
            }
        }
        for (Player q : g.getPlayers()) {
            if (q == me || q.hasLost()) { continue; }
            int qnl = 0;
            for (Card qc : q.getCardsIn(ZoneType.Battlefield)) { if (!qc.isLand()) { qnl++; } }
            if (Pod.isOpp(me, q)) { oppNonl += qnl; } else { myNonl += qnl; }
        }
        c.livePermDelta = Math.max(0f, oppNonl - myNonl - 2f);
        try {
            final int extraRate = OurAi.extraDrawRate(me);
            eng = Math.max(eng, extraRate);
        } catch (RuntimeException ignored) { }
        c.liveDrawEng = eng;
        c.liveFetchReady = fetch;
        c.liveLibTurns = me.getCardsIn(ZoneType.Library).size() / (1f + eng);
        if (m != null) {
            boolean hasUntappedNonKarooLand = false, needExactMana = false, needPlusOneMana = false;
            if (cost < Integer.MAX_VALUE && cost == availMana) { needExactMana = true; }
            if (cost < Integer.MAX_VALUE && cost == availMana + 1) { needPlusOneMana = true; }
            for (Card hc : me.getCardsIn(ZoneType.Hand)) {
                if (hc.isLand()) {
                    if (!Tab.entersTapped(hc) && !Tab.isKarooText(hc)) { hasUntappedNonKarooLand = true; }
                } else if (!hc.isInstant() && !hc.hasKeyword(Keyword.FLASH)) {
                    final int hcmc = hc.getCMC();
                    if (hcmc >= 1 && hcmc == availMana) { needExactMana = true; }
                    if (hcmc >= 1 && hcmc == availMana + 1) { needPlusOneMana = true; }
                }
            }
            for (Card hc : me.getCardsIn(ZoneType.Hand)) {
                final int hid = m.ids().of(Act2Live.name(hc));
                if (hasUnmetRemovalSubCondition(hc, me)) { c.unmetRmIds.add(hid); }
                final SpellAbility hsa = hc.getFirstSpellAbility();
                if (hc.isLand()) {
                    try {
                        final int ld = hsa != null ? Pod.landDraw(me, hsa) : 0;
                        if (ld > 0) { c.cardDraws.merge(hid, (float) ld, Math::max); }
                        final boolean isKaroo = Tab.isKarooText(hc), isTap = Tab.entersTapped(hc) || isKaroo;
                        final boolean noGain = (hsa != null && (Tab.bounceLandAlone(hsa, me) || Tab.karooNoGain(hsa, me) || Tab.noManaNow(hsa, me)))
                            || (hsa == null && (Tab.bounceLandAlone(hc, me) || Tab.karooNoGain(hc, me)));
                        if (noGain || (isKaroo && needExactMana) || (isTap && needPlusOneMana && hasUntappedNonKarooLand)) {
                            c.cardTappedTight.put(hid, 1f);
                        }
                    } catch (RuntimeException ignored) { }
                } else if (hsa != null) {
                    scoreHandOrCmdCard(c, me, g, hc, hsa, hid, availMana);
                }
            }
        }
        try {
            c.liveLethal = Tab.lethalAttackOn(me, g) || Pod.kill(me, CombatUtil.getPossibleAttackers(me)) != null;
        } catch (RuntimeException e) { c.liveLethal = false; }
        try {
            final java.util.Collection<Card> poss = CombatUtil.getPossibleAttackers(me);
            c.liveCrackback = (o1 != null && Pod.crackBack(me, o1, poss)) || Tab.crackBack(poss, me, g);
        } catch (RuntimeException e) { c.liveCrackback = false; }
        return c;
    }

    private static void scoreHandOrCmdCard(Ctx c, Player me, Game g, Card hc, SpellAbility sa, int cid, int availMana) {
        try {
            sa.setActivatingPlayer(me);
            final int dr = Math.max(
                Pod.ownDraw(me, sa) + Pod.engineDraw(me, sa) + Pod.etbEngineDraw(me, sa) + Pod.putDraw(me, sa)
                    + Math.max(Tab.isSweeper(sa) ? Pod.deathDraw(me, sa) : 0, Pod.killDraw(me, sa)),
                Tab.bigDraw(me, sa)
            );
            if (dr > 0) { c.cardDraws.merge(cid, (float) dr, Math::max); }
        } catch (RuntimeException ignored) { }
        try {
            Float bestVal = null, bestCnt = null;
            for (SpellAbility mode : Pod.modes(sa)) {
                if (mode instanceof forge.game.spellability.AbilitySub && !Tab.choiceAffordable(sa, (forge.game.spellability.AbilitySub) mode)) {
                    continue;
                }
                if (Tab.massCondFails(mode)) { continue; }
                final int[] w = Pod.wipe(me, mode);
                if (w != null && (w[0] + w[1] + w[2] + w[3]) > 0) {
                    final float valNet = w[1] - w[0];
                    final float cntNet = w[3] - w[2];
                    if (bestVal == null || valNet > bestVal) { bestVal = valNet; bestCnt = cntNet; }
                }
            }
            try {
                final int[] swn = OurAi.sweepN(me, sa, 0, 20);
                if (swn != null) {
                    final float valNet = swn[1] - swn[2];
                    if (bestVal == null || valNet > bestVal) { bestVal = valNet; }
                }
            } catch (RuntimeException ignored) { }
            // Check symmetric land sacrifice (e.g. Planetary Annihilation)
            int keep = -1; boolean sac = false;
            for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                if (x.getApi() == forge.game.ability.ApiType.ChooseCard && String.valueOf(x.getParam("Choices")).startsWith("Land")) {
                    try { keep = Integer.parseInt(x.getParamOrDefault("Amount", "1")); } catch (NumberFormatException e) { keep = -1; }
                }
                if (x.getApi() == forge.game.ability.ApiType.SacrificeAll && String.valueOf(x.getParam("ValidCards")).startsWith("Land")) { sac = true; }
            }
            if (sac) {
                final int k = Math.max(0, keep);
                final boolean team = !Pod.mates(me).isEmpty();
                int mine = 0, oppMax = 0, oppSum = 0;
                for (Player q : g.getPlayers()) {
                    if (q.hasLost()) { continue; }
                    final int loss = Math.max(0, q.getLandsInPlay().size() - k);
                    if (Pod.isOpp(me, q)) { oppMax = Math.max(oppMax, loss); oppSum += loss; } else if (q == me || team) { mine += loss; }
                }
                final int theirs = team ? oppSum : oppMax;
                final float landNet = (theirs - mine) * 2f;
                bestVal = bestVal == null ? landNet : bestVal + landNet;
                bestCnt = bestCnt == null ? (float) (theirs - mine) : bestCnt + (theirs - mine);
            }
            if (bestVal != null) { c.cardSweepNet.put(cid, bestVal); }
            if (bestCnt != null) { c.cardSweepCount.put(cid, bestCnt); }
        } catch (RuntimeException ignored) { }
        try {
            // Direct lethal burn / kill-shot reach
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                final forge.game.ability.ApiType api = s.getApi();
                if (api != forge.game.ability.ApiType.DealDamage && api != forge.game.ability.ApiType.LoseLife && api != forge.game.ability.ApiType.DamageAll) { continue; }
                final String amtStr = api == forge.game.ability.ApiType.LoseLife ? s.getParamOrDefault("LifeAmount", "") : s.getParamOrDefault("NumDmg", "");
                int dmg = 0;
                if (!amtStr.isEmpty() && amtStr.chars().allMatch(Character::isDigit)) {
                    dmg = Integer.parseInt(amtStr);
                } else if ("X".equals(amtStr) && sa.costHasManaX()) {
                    final int cmc = sa.getPayCosts() != null && sa.getPayCosts().getTotalMana() != null ? sa.getPayCosts().getTotalMana().getCMC() : hc.getCMC();
                    final int xCnt = sa.getPayCosts() != null && sa.getPayCosts().getTotalMana() != null ? Math.max(1, sa.getPayCosts().getTotalMana().countX()) : 1;
                    dmg = Math.max(0, (availMana - cmc) / xCnt);
                }
                if (dmg <= 0 || !Tab.lifeCostOk(sa, me)) { continue; }
                for (Player q : g.getPlayers()) {
                    if (q == me || q.hasLost() || !Pod.isOpp(me, q) || q.getLife() <= 0 || q.getLife() > dmg || !q.canLoseLife()) { continue; }
                    if (s.usesTargeting() ? s.canTarget(q) : (String.valueOf(s.getParam("Defined")).contains("Opponent") || String.valueOf(s.getParam("ValidPlayers")).contains("Opponent") || String.valueOf(s.getParam("ValidPlayers")).equals("Player"))) {
                        c.cardKillHits.merge(cid, 3f, Math::max);
                        c.liveLethal = true;
                        break;
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        try {
            scoreLiveTriggers(c, me, g, hc, sa, cid, availMana);
        } catch (RuntimeException ignored) { }
    }

    private static int[] countTriggerRemovalHits(Player me, Game g, Card host, SpellAbility over, String svar) {
        int mode = 0, lim = 0;
        if (over != null) {
            for (SpellAbility s = over; s != null; s = s.getSubAbility()) {
                final forge.game.ability.ApiType api = s.getApi();
                if (api == forge.game.ability.ApiType.Destroy) {
                    if (!"Self".equals(s.getParam("Defined")) && !String.valueOf(s.getParam("ValidTgts")).contains("YouCtrl")) { mode = Math.max(mode, 2); }
                } else if (api == forge.game.ability.ApiType.ChangeZone) {
                    final String orig = String.valueOf(s.getParam("Origin")), dst = String.valueOf(s.getParam("Destination"));
                    if (orig.contains("Battlefield") && (dst.contains("Exile") || dst.contains("Hand") || dst.contains("Library") || dst.contains("Graveyard"))
                            && !"Self".equals(s.getParam("Defined")) && !String.valueOf(s.getParam("ValidTgts")).contains("YouCtrl")) {
                        mode = Math.max(mode, 3);
                    }
                } else if (api == forge.game.ability.ApiType.Sacrifice) {
                    final String def = String.valueOf(s.getParam("Defined")), vt = String.valueOf(s.getParam("ValidTgts"));
                    if (def.contains("Opponent") || def.contains("Targeted") || vt.contains("Opponent") || vt.contains("Player")) { mode = Math.max(mode, 3); }
                } else if (api == forge.game.ability.ApiType.Fight) {
                    mode = Math.max(mode, 1);
                    lim = Math.max(lim, host != null ? Math.max(0, host.getNetPower()) : 0);
                } else if (api == forge.game.ability.ApiType.DealDamage) {
                    final String nd = s.getParamOrDefault("NumDmg", "");
                    if (!nd.isEmpty() && nd.chars().allMatch(Character::isDigit)) { mode = Math.max(mode, 1); lim = Math.max(lim, Integer.parseInt(nd)); }
                } else if (api == forge.game.ability.ApiType.Pump) {
                    final String nd = s.getParamOrDefault("NumDef", "");
                    if (nd.startsWith("-") && nd.substring(1).chars().allMatch(Character::isDigit) && nd.length() > 1) {
                        mode = Math.max(mode, 1);
                        lim = Math.max(lim, Integer.parseInt(nd.substring(1)));
                    }
                }
            }
        } else if (svar != null && !svar.isEmpty()) {
            final boolean hitsSelf = svar.contains("Defined$ Self") || svar.contains("ValidTgts$ Creature.YouCtrl") || svar.contains("ValidTgts$ Permanent.YouCtrl");
            if (!hitsSelf) {
                if (svar.contains("$ Destroy") && !svar.contains("$ DestroyAll")) { mode = 2; }
                else if (svar.contains("$ ChangeZone") && svar.contains("Origin$ Battlefield")
                        && (svar.contains("Destination$ Exile") || svar.contains("Destination$ Hand") || svar.contains("Destination$ Library") || svar.contains("Destination$ Graveyard"))) {
                    mode = 3;
                } else if (svar.contains("$ Sacrifice") && (svar.contains("Opponent") || svar.contains("ValidTgts$"))) {
                    mode = 3;
                } else if (svar.contains("$ Fight")) {
                    mode = 1;
                    lim = host != null ? Math.max(0, host.getNetPower()) : 0;
                } else if (svar.contains("$ DealDamage") || (svar.contains("$ Pump") && svar.contains("NumDef$ -"))) {
                    mode = 1;
                    lim = 3;
                }
            }
        }
        if (mode == 0) { return new int[]{0, 0}; }
        int hits = 0, bestPow = -1, hitBest = 0;
        for (Player q : g.getPlayers()) {
            if (q == me || q.hasLost() || !Pod.isOpp(me, q)) { continue; }
            for (Card cr : q.getCreaturesInPlay()) {
                bestPow = Math.max(bestPow, cr.getNetPower());
            }
        }
        for (Player q : g.getPlayers()) {
            if (q == me || q.hasLost() || !Pod.isOpp(me, q)) { continue; }
            for (Card cr : q.getCreaturesInPlay()) {
                final boolean hit = mode == 1 ? cr.getNetToughness() <= lim : mode == 2 ? !cr.hasKeyword(Keyword.INDESTRUCTIBLE) : true;
                if (hit) {
                    hits++;
                    if (cr.getNetPower() >= bestPow && bestPow > 0) { hitBest = 1; }
                }
            }
        }
        return new int[]{hits, hitBest};
    }

    private static void scoreLiveTriggers(Ctx c, Player me, Game g, Card hc, SpellAbility sa, int cid, int availMana) {
        if (hc == null || hc.isLand()) { return; }
        if (hc.isCreature() && hc.hasKeyword(Keyword.HASTE)) { c.liveHasteIds.add(cid); }
        if (Tab.hasLandfallTrigger(hc)) { c.liveLfallIds.add(cid); }
        int myCasts = 0;
        for (SpellAbility s0 : g.getStack().getSpellsCastThisTurn()) {
            if (s0.getActivatingPlayer() == me) { myCasts++; }
        }
        boolean hasLandInHand = false;
        for (Card h0 : me.getCardsIn(ZoneType.Hand)) {
            if (h0.isLand() && h0.getFirstSpellAbility() != null && me.canPlayLand(h0, false, h0.getFirstSpellAbility())) {
                hasLandInHand = true;
                break;
            }
        }
        final boolean hasTarget = Tab.chainUsesTargeting(sa);
        final int[] spellRm = countTriggerRemovalHits(me, g, hc, sa, null);
        float trigCopy = 0f, trigRm = 0f, trigVal = 0f;
        int trigRmBest = spellRm[1];
        if (c.liveLfallIds.contains(cid) && (hasLandInHand || c.liveFetchReady > 0f)) {
            trigVal += 1.8f;
        }
        // 1. Check hc's own triggers (ETB, SpellCast, Attacks, AttackersDeclared, BeginCombat, Landfall)
        for (forge.game.trigger.Trigger tr : hc.getTriggers()) {
            final forge.game.trigger.TriggerType mode = tr.getMode();
            final SpellAbility over = tr.getOverridingAbility();
            final String svar = over == null && tr.hasParam("Execute") ? hc.getSVar(tr.getParam("Execute")) : "";
            final boolean isBeginCombat = mode == forge.game.trigger.TriggerType.Phase && "BeginCombat".equals(tr.getParam("Phase"))
                    && !String.valueOf(tr.getParam("ValidPlayer")).contains("Opponent");
            if (mode == forge.game.trigger.TriggerType.ChangesZone && "Battlefield".equals(tr.getParam("Destination"))
                    && String.valueOf(tr.getParam("ValidCard")).startsWith("Card.Self")) {
                c.liveEtbIds.add(cid);
            }
            if (isBeginCombat || mode == forge.game.trigger.TriggerType.AttackersDeclared
                    || (mode == forge.game.trigger.TriggerType.Attacks && !String.valueOf(tr.getParam("ValidCard")).contains("Opponent"))) {
                c.liveAttackTrigIds.add(cid);
            }
            if (mode == forge.game.trigger.TriggerType.ChangesZone || mode == forge.game.trigger.TriggerType.SpellCast
                    || mode == forge.game.trigger.TriggerType.Attacks || mode == forge.game.trigger.TriggerType.AttackersDeclared
                    || isBeginCombat) {
                if (mode == forge.game.trigger.TriggerType.ChangesZone && !"Battlefield".equals(tr.getParam("Destination"))) { continue; }
                final int[] rm = countTriggerRemovalHits(me, g, hc, over, svar);
                if (rm[0] > 0) {
                    trigRm += rm[0];
                    trigRmBest = Math.max(trigRmBest, rm[1]);
                    trigVal += 1.5f;
                }
                if ((over != null && Feat.selfDrawMill(over)) || Feat.selfDrawMill(svar) || svar.contains("$ Token") || (over != null && over.getApi() == forge.game.ability.ApiType.Token)) {
                    trigVal += 1.0f;
                }
                if (isBeginCombat || mode == forge.game.trigger.TriggerType.AttackersDeclared
                        || (mode == forge.game.trigger.TriggerType.Attacks && !String.valueOf(tr.getParam("ValidCard")).startsWith("Card.Self"))) {
                    final boolean reanimOrPump = (over != null && (over.getApi() == forge.game.ability.ApiType.ChangeZone
                            || over.getApi() == forge.game.ability.ApiType.Pump || over.getApi() == forge.game.ability.ApiType.PumpAll
                            || over.getApi() == forge.game.ability.ApiType.PutCounter || over.getApi() == forge.game.ability.ApiType.PutCounterAll))
                            || svar.contains("$ ChangeZone") || svar.contains("$ Pump") || svar.contains("$ PutCounter");
                    if (g.getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1)) {
                        trigVal += reanimOrPump ? 1.8f : 1.2f;
                    }
                }
            }
            if (hc.isPermanent() && (mode == forge.game.trigger.TriggerType.SpellCast || mode == forge.game.trigger.TriggerType.SpellAbilityCast)) {
                final String vap = tr.getParam("ValidActivatingPlayer");
                if (vap != null && vap.contains("Opponent")) { continue; }
                final String vc = tr.getParam("ValidCard");
                final String exec = over != null ? String.valueOf(over.getApi()) : svar;
                final boolean isCopy = exec.contains("CopySpellAbility");
                for (Card c2 : me.getCardsIn(ZoneType.Hand)) {
                    if (c2 == hc || c2.isLand()) { continue; }
                    if (vc != null && !c2.isValid(vc.split(","), me, hc, null)) { continue; }
                    final boolean sameTurn = hc.getCMC() + c2.getCMC() <= availMana;
                    if (isCopy) { trigCopy = Math.max(trigCopy, sameTurn ? 1.0f : 0.6f); }
                    trigVal += sameTurn ? 1.5f : 0.8f;
                    break;
                }
            }
        }
        // 2. Check active battlefield SpellCast triggers of mine that fire when hc is cast
        for (Card perm : me.getCardsIn(ZoneType.Battlefield)) {
            for (forge.game.trigger.Trigger tr : perm.getTriggers()) {
                final forge.game.trigger.TriggerType mode = tr.getMode();
                if (mode != forge.game.trigger.TriggerType.SpellCast && mode != forge.game.trigger.TriggerType.SpellAbilityCast) { continue; }
                final String vap = tr.getParam("ValidActivatingPlayer");
                if (vap != null && vap.contains("Opponent")) { continue; }
                final String vc = tr.getParam("ValidCard");
                if (vc != null && !hc.isValid(vc.split(","), me, perm, null)) { continue; }
                final SpellAbility over = tr.getOverridingAbility();
                final String svar = over == null && tr.hasParam("Execute") ? String.valueOf(perm.getSVar(tr.getParam("Execute"))) : "";
                final String exec = over != null
                        ? (over.getApi() + "|" + over.getParamOrDefault("ConditionPresent", "") + "|" + (over.getPayCosts() != null ? over.getPayCosts() : ""))
                        : svar;
                final boolean isCopy = exec.contains("CopySpellAbility");
                final boolean wantsTarget = isCopy && (exec.contains("IsTargeting") || exec.contains("Targeted"));
                final String attc = tr.getParam("ActivatorThisTurnCast");
                boolean firesNow = false;
                if ("EQ2".equals(attc)) {
                    if (myCasts == 1) {
                        firesNow = true;
                        if (isCopy && (!wantsTarget || hasTarget)) {
                            trigCopy = Math.max(trigCopy, 1.0f);
                            if (spellRm[0] > 0) { trigRm += spellRm[0]; }
                        }
                        trigVal += (!wantsTarget || hasTarget) ? 1.8f : 1.0f;
                    } else if (myCasts == 0) {
                        for (Card c2 : me.getCardsIn(ZoneType.Hand)) {
                            if (c2 == hc || c2.isLand() || hc.getCMC() + c2.getCMC() > availMana) { continue; }
                            final SpellAbility sa2 = c2.getFirstSpellAbility();
                            final boolean c2Target = sa2 != null && Tab.chainUsesTargeting(sa2);
                            if (wantsTarget && c2Target && !hasTarget) {
                                trigCopy = Math.max(trigCopy, 0.85f);
                                trigVal += 1.4f;
                                break;
                            } else if (wantsTarget && c2Target && hc.getCMC() <= c2.getCMC()) {
                                trigCopy = Math.max(trigCopy, 0.65f);
                                trigVal += 1.0f;
                                break;
                            } else {
                                trigCopy = Math.max(trigCopy, 0.5f);
                                trigVal += 0.8f;
                                break;
                            }
                        }
                    }
                } else if (attc == null || ("EQ1".equals(attc) && myCasts == 0) || ("GE2".equals(attc) && myCasts >= 1)) {
                    firesNow = true;
                    if (isCopy) {
                        final boolean canPayCopy = availMana >= hc.getCMC() + 2 || !exec.contains("C C");
                        trigCopy = Math.max(trigCopy, canPayCopy ? 1.0f : 0.4f);
                        if (canPayCopy && (spellRm[0] > 0 || trigRm > 0)) { trigRm += Math.max(1, spellRm[0]); }
                        trigVal += canPayCopy ? 1.8f : 0.7f;
                    } else {
                        trigVal += 1.0f;
                    }
                }
                if (firesNow) {
                    final int[] brm = countTriggerRemovalHits(me, g, perm, over, svar);
                    if (brm[0] > 0) {
                        trigRm += brm[0];
                        trigRmBest = Math.max(trigRmBest, brm[1]);
                    }
                }
            }
        }
        if (trigCopy > 0f) { c.cardTrigCopy.merge(cid, trigCopy, Math::max); }
        if (trigRm > 0f || spellRm[0] > 0) {
            c.cardTrigRm.merge(cid, Math.max(trigRm, (float) spellRm[0]), Math::max);
            c.cardTrigRmBest.merge(cid, (float) trigRmBest, Math::max);
        }
        if (trigVal > 0f) { c.cardTrigVal.merge(cid, trigVal, Math::max); }
    }

    static String stat() {
        return "ACT3STAT rows_ctx=" + CNT.get(0) + " rows_noctx=" + CNT.get(1) + " cmd_rows=" + CNT.get(2) + " cmd_added=" + CNT.get(3);
    }
}

/**
 * [ALLFMT 2026-11-14] The positions of a u2 model: Act2Live.pos with the M3 context (Act3.Ctx) captured first and kept with the
 * position (rows re-rolled later for the same position read the same context: Act3Live.rows), and MY COMMANDER as a CAST
 * candidate when it is castable from the command zone in my main phase (u1 never saw it: Act2Live reads the hand only).
 * For a model without the M3 block both methods are exactly Act2Live.pos / Act2.rows.
 *   -Dftab.act3.cmd=0   no commander candidate (the M3 columns stay)
 */
final class Act3Live {
    private Act3Live() { }

    static final boolean CMDCAND = !"0".equals(System.getProperty("ftab.act3.cmd"));
    private static final java.util.Map<Act2.Turn, Act3.Ctx> BYTU = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static Act2Live.Pos pos(Act2 m, Game g, Player me, int mulls, Act2Live.Mem mem, boolean phase0) {
        final Act3 a = Act3.of(m);
        if (a == null) { return Act2Live.pos(m, g, me, mulls, mem, phase0); }
        // [ALLFMT 11-14, CLEAN6's snapshot diff] the context (mana estimate) and the commander candidate (canPlay / canPayManaCost /
        // possible attackers / the order layer's legality) ASK the engine, which can draw from the game's random generator: as in
        // Act2Live.pos, a fixed generator meanwhile and the game's one put back (look-ahead restores never cover it)
        final java.util.Random keep = forge.util.MyRandom.getRandom();
        final Act3.Ctx c;
        forge.util.MyRandom.setRandom(new java.util.Random(0x5EEDL));
        try { c = Act3.ctx(m, g, me, phase0); } finally { forge.util.MyRandom.setRandom(keep); }
        Act3.CTX.set(c);
        final Act2Live.Pos q = Act2Live.pos(m, g, me, mulls, mem, phase0);
        BYTU.put(q.tu, c);
        return q;
    }

    /** the rows of a position again (after the caller changed q.st), under the position's own context, with mask and order layer */
    static Act2.Rows rows(Act2 m, Act2Live.Pos q) {
        final Act3.Ctx c = BYTU.get(q.tu);
        if (c != null) { Act3.CTX.set(c); }
        final boolean deferScore = q.now != null && m.mask && !Boolean.TRUE.equals(Act2.SKIP_SCORE.get());
        Act2.Rows r0;
        if (deferScore) {
            Act2.SKIP_SCORE.set(Boolean.TRUE);
            try { r0 = m.rows(q.tu, q.st); } finally { Act2.SKIP_SCORE.remove(); }
        } else {
            r0 = m.rows(q.tu, q.st);
        }
        if (q.now != null && !r0.landStep) {
            if (m.mask) {
                final int n = r0.n();
                final boolean[] ok = new boolean[n];
                int kept = 0;
                for (int i = 0; i < n; i++) {
                    ok[i] = i == n - 1 || q.now.ok(r0.kind[i], r0.card[i]);
                    if (ok[i]) { kept++; }
                }
                if (kept < n) {
                    final Act2.Rows r = new Act2.Rows();
                    r.kind = new int[kept]; r.card = new int[kept]; r.x = new float[kept][]; r.p = new double[kept]; r.landStep = r0.landStep;
                    for (int i = 0, k = 0; i < n; i++) {
                        if (ok[i]) { r.kind[k] = r0.kind[i]; r.card[k] = r0.card[i]; r.x[k] = r0.x[i]; r.p[k++] = r0.p[i]; }
                    }
                    r0 = r;
                }
            }
            if (deferScore) { m.trees.probBatch(r0.x, r0.p); }
            if (m.ord != null && q.st.phase != 1) {
                q.ord = Act2Ord.choose(m, q.tu, q.st, r0, q.now);
                Act2Ord.write(m, r0, q.ord);
            }
        } else if (deferScore) {
            m.trees.probBatch(r0.x, r0.p);
        }
        return r0;
    }

    /** the context of a position (null: not a u2 position) */
    static Act3.Ctx ctxOf(Act2Live.Pos q) { return q == null ? null : BYTU.get(q.tu); }

    private static void addCmd(Act2 m, Player me, Act2Live.Pos q, Act3.Ctx c) {
        final List<Integer> add = new ArrayList<>();
        for (int id : c.cmdIds) {
            boolean in = false;
            for (int h : q.tu.hand) { in |= h == id; }
            if (!in && !add.contains(id)) { add.add(id); }
        }
        if (add.isEmpty()) { return; }
        final int[] h = Arrays.copyOf(q.tu.hand, q.tu.hand.length + add.size());
        for (int i = 0; i < add.size(); i++) { h[q.tu.hand.length + i] = add.get(i); }
        q.tu.hand = h;
        q.rows = m.rows(q.tu, q.st);
        Act3.CNT.incrementAndGet(3);
        final List<Card> poss = new ArrayList<>();
        final boolean[] possDone = {false};
        final Act2Ord.Legal now = (kind, card) -> {
            if (kind == Act2.CAST && c.cmdIds.contains(card)) { return true; }
            if (kind == Act2.ATTACK) {
                if (!possDone[0]) { possDone[0] = true; poss.addAll(CombatUtil.getPossibleAttackers(me)); }
                for (Card x : poss) { if (q.attId(x) == card) { return true; } }
                return false;
            }
            for (Card x : me.getCardsIn(ZoneType.Hand)) {
                if (q.ids.of(Act2Live.name(x)) != card) { continue; }
                if (Act2Live.playableFromHand(me, x, kind)) { return true; }
            }
            return false;
        };
        if (m.mask) {
            final Act2.Rows r0 = q.rows;
            final int n = r0.n();
            final boolean[] ok = new boolean[n];
            int kept = 0;
            for (int i = 0; i < n; i++) { ok[i] = i == n - 1 || now.ok(r0.kind[i], r0.card[i]); if (ok[i]) { kept++; } }
            if (kept < n) {
                final Act2.Rows r = new Act2.Rows();
                r.kind = new int[kept]; r.card = new int[kept]; r.x = new float[kept][]; r.p = new double[kept]; r.landStep = r0.landStep;
                for (int i = 0, k = 0; i < n; i++) {
                    if (ok[i]) { r.kind[k] = r0.kind[i]; r.card[k] = r0.card[i]; r.x[k] = r0.x[i]; r.p[k++] = r0.p[i]; }
                }
                q.rows = r;
            }
        }
        if (m.ord != null && !q.landStep && q.st.phase != 1) {
            q.ord = Act2Ord.choose(m, q.tu, q.st, q.rows, now);
            Act2Ord.write(m, q.rows, q.ord);
        }
    }
}
