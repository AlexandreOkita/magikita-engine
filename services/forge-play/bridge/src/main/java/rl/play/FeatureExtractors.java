package rl.play;

import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterEnumType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import java.io.BufferedReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class Feat {
    private Feat() { }

    public static final int VERSION = 9;    // [VALUE2 11-15] 9 = 8 + opp_seats, n_dead and the k_ view (lost opponents at life 0 / board 0)
    // was: VERSION = 8;   // [EST3 11-14] 7 = 6 + the team mate block (n_mates, mate_life, mate_pow, mate_cre)
    // [VALUE 11-15] 8 = 7 + the V8 block (library pressure, elimination proximity, table shares, commander cost); a model with
    // these names is refused by a v7 build (Trees.require: more names than the code has)
    /** version 6 = the 402 numbers of version 5 (BASE_N, unchanged, what other agents' rows carry) + PER-OPPONENT blocks */
    /** [FWIRE] MECH defect M7: the corrected board flags (see compute); off until the win estimate is refitted on them */
    // [FA] "1" / "true" / "on" (Boolean.getBoolean read only "true": -Dftab.feat.fix=1 was silently off). OFF by default.
    static volatile boolean FIX = on1(System.getProperty("ftab.feat.fix"));   // [CLEAN5] also set by Tab key ffix=1
    static boolean on1(String v) { return v != null && (v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on")); }
    static final String[] PO = {"exists", "life", "hand", "lands", "cre", "pow", "tou", "max_pow", "pow_evasive", "nonland", "cmc_sum",
        "q_sum", "cmd_dmg"};
    static final int[] POI = {0, 2, 6, 9, 10, 11, 20, 17, 35, 36};     // PB indices of life .. cmc_sum
    public static final int NOPP = 3;
    static final String[] PB = {"life", "poison", "hand", "lib", "gy", "exile", "lands", "lands_untap", "pool", "cre", "pow", "tou",
        "cre_untap", "pow_untap", "tou_untap", "pow_ready", "cre_ready", "pow_evasive", "fliers", "airblock_untap", "max_pow", "max_tou",
        "deathtouch", "lifelink_pow", "strike", "trample_pow", "vigilance", "defender", "protected", "artifacts", "enchantments",
        "walkers", "loyalty", "tokens", "p1p1", "nonland", "cmc_sum", "rate_sum", "rated", "dmg", "lands_played", "cmd_dmg", "cmd_zone",
        "cmd_casts", "pow2", "pow3", "tou2", "tou3"};
    static final String[] HB = {"h_lands", "h_nonlands", "h_creatures", "h_cmc", "h_castable", "h_castable_now", "h_rate", "h_rated",
        "h_min_cmc", "h_instant"};
    /** per-player numbers whose largest and smallest value over the opponents are features (indices into PB) */
    static final int[] XI = {0, 2, 6, 9, 10, 11, 35, 36};
    static final String[] GB = {"turn", "my_turn", "phase", "stack", "stack_top_mine", "on_play", "mulls", "n_players", "n_opps",
        "my_turn_no", "land_drop_left", "d_life", "d_pow", "d_cre", "d_hand", "d_lands", "d_nonland", "opp_min_life", "opp_max_pow",
        "opp_sum_pow", "race_me", "race_opp", "attacking_pow_me", "attacking_pow_opp", "deck_size", "start_life", "is_cmd", "me_life_frac",
        "op_life_frac", "clock_me", "clock_me_ev", "clock_opp", "clock_opp_ev", "me_survive_block", "op_survive_block", "me_lib_frac",
        "idle_castable"};
    static final String[] ZONES = {"h", "mb", "ob"};
    static final String[] ZHEAD = {"cv_n", "q_sum", "q1", "q2", "q3", "q_cre", "q_non"};

    // ---------------------------------------------------------------- the reduced card table
    /** all dimensions of the table (D) and how many of them, from the front, are summarised over a zone (ZD) */
    public static final String[] DIMS;
    public static final int D, ZD;
    private static final Map<String, float[]> VEC = new HashMap<>(60000);
    static {
        final String f = System.getProperty("ftab.cardvec", "data/models/card_embeddings.tsv");
        String[] dims = new String[0];
        int zd = 0;
        try (BufferedReader r = Files.newBufferedReader(Paths.get(f), StandardCharsets.UTF_8)) {
            final String[] h = r.readLine().split("\t");
            final String[] h0 = h[0].split(" ");
            if (!h0[0].equals("#ftab-cardvec")) { throw new IllegalStateException("not a card table: " + f); }
            final int d = Integer.parseInt(h0[2]);
            zd = Integer.parseInt(h0[3]);
            dims = new String[d];
            System.arraycopy(h, 1, dims, 0, d);
            String line;
            while ((line = r.readLine()) != null) {
                final String[] p = line.split("\t");
                if (p.length != d + 2) { continue; }
                final float[] v = new float[d];
                for (int i = 0; i < d; i++) { v[i] = Float.parseFloat(p[i + 2]); }
                VEC.put(p[0], v);
            }
        } catch (Exception e) {
            throw new IllegalStateException("[ftab] the card table is required (" + f + "): " + e, e);
        }
        DIMS = dims;
        D = dims.length;
        ZD = zd;
    }

    public static final String[] NAMES;
    public static final int NP = PB.length, NH = HB.length, NX = 2 * XI.length, NG = GB.length, ZS = ZHEAD.length + 2 * ZD;
    /** [EST3 11-14] the TEAM MATE block, after the per-opponent blocks: living mates (0 outside a team table; it tells a
     *  2-against-2 table from free-for-all, which n_players / n_opps cannot), their summed life, creature power, creatures */
    static final String[] MB = {"n_mates", "mate_life", "mate_pow", "mate_cre"};
    /** [VALUE 11-15] version 8 block, after the mate block. RAW (read from the game, engine-only: the stored views have no such
     *  field): me_draw_eng = my permanents' triggers that draw or mill ME (one per trigger: the engines that empty my library
     *  faster than one card a turn), cmd_cost = the cheapest commander of mine in the command zone, mana value + 2 per earlier
     *  cast (-1 = none there), fetch_ready = my untapped lands with a sacrifice ability that searches my library.
     *  DERIVED (v8(x): a pure function of the row, Python twin rl/value/v8.py derive): lib_turns = me_lib / (1 + me_draw_eng);
     *  reach_n / reach_ev_n = opponents (o1..o3) whose life my board power / evasive power reaches; threat_n = opponents whose
     *  board power reaches my life; life_share / pow_share / board_share = my part of the table's life / creature power /
     *  nonland permanents (a dead opponent leaves the sums: an elimination RAISES them); cmd_castable = cmd_cost <= my lands;
     *  cmd_idle = my turn and cmd_cost <= my untapped lands (the commander could have been cast with mana I left unspent). */
    static final String[] V8 = {"me_draw_eng", "cmd_cost", "fetch_ready", "lib_turns", "reach_n", "reach_ev_n", "threat_n", "life_share",
        "pow_share", "board_share", "cmd_castable", "cmd_idle"};
    /** [VALUE2 11-15] version 9 block, after the v8 block: AN ELIMINATED OPPONENT STAYS IN THE OPPONENT FEATURES at life 0 /
     *  board 0 (v8 drops him, so a kill moved opp_min_life from the victim's 4 to the next-weakest 34 and the estimate ranked
     *  killing below keeping him alive). RAW opp_seats = opponent seats, alive or lost; n_dead_root = opponents
     *  already lost when the line began (Tab: the real game at the decision; Eot rows: at the end of the previous turn; a kill
     *  inside the line leaves it unchanged, so a stage reads it freely to calibrate after earlier eliminations). DERIVED (v9(x), a pure function of the
     *  row; Python twin rl/value/v9.py derive, same float ops): n_dead = opp_seats - n_opps; k_NAME for every NAME in CH = NAME
     *  recomputed with each lost opponent as an all-zero opponent (op_ means over every seat, opmin_ / opp_min_life 0, d_*,
     *  race_me, clocks, o1..o3 with the lost ones in the next empty slots, reach / threat / shares); k_NAME == NAME exactly
     *  when nobody is dead (every two-player row). A v9 model (r7) reads the k_ columns; a v8 build refuses it. */
    static final String[] CH;
    static {
        List<String> l = new ArrayList<>();
        for (String s : PB) { l.add("op_" + s); }
        for (int i : XI) { l.add("opmin_" + PB[i]); }
        for (String s : new String[]{"n_opps", "d_life", "d_pow", "d_cre", "d_hand", "d_lands", "d_nonland", "opp_min_life", "race_me",
            "op_life_frac", "clock_me", "clock_me_ev"}) { l.add(s); }
        for (int k = 1; k <= NOPP; k++) { for (String s : PO) { l.add("o" + k + "_" + s); } }
        for (String s : new String[]{"reach_n", "reach_ev_n", "threat_n", "life_share", "board_share"}) { l.add(s); }
        CH = l.toArray(new String[0]);
    }
    /** the PB numbers whose op_ mean takes the lost opponents in as zeros: only those the estimate constrains "more of the
     *  opponents is never better"; the free ones (library, graveyard, exile, untapped / ready counts, keywords, commander
     *  counts) and op_poison keep the living opponents' mean, so a kill moves only columns of a fixed direction */
    static final boolean[] SCALED = new boolean[PB.length];
    static {
        for (int i : new int[]{0, 2, 6, 9, 10, 11, 17, 18, 20, 21, 29, 30, 31, 32, 33, 34, 35, 36, 37, 44, 45, 46, 47}) { SCALED[i] = true; }
    }
    /** the column of each CH name (filled with NAMES) */
    static final int[] CHI;
    static final String[] BACK = {"back_dmg", "back_margin"};
    static final String[] V10 = {"sweeper_need", "hand_over_max", "land_screw", "deck_short", "lethal_on_board"};
    static final String[] V11 = {"air_dom", "pw_advantage", "evasive_clock_margin", "untapped_def_ratio"};
    static final String[] V12 = {"mate_pow_untap", "mate_cre_untap"};
    public static final int OZ = 2 * NP + NH + NX + NG, BASE_N = OZ + ZONES.length * ZS, PO_N = BASE_N + NOPP * PO.length, V8_N = PO_N + MB.length,
        V9_N = V8_N + V8.length, BACK_N = V9_N + 3 + CH.length, V10_N = BACK_N + BACK.length, V11_N = V10_N + V10.length,
        V12_N = V11_N + V11.length, N = V12_N + V12.length;
    static final int P2 = 44, T2 = 46;
    static final int I_BURN = 45, I_SWEEPER = 47;

    static boolean isOpp(Player me, Player q) { return q != null && q != me && me.isOpponentOf(q); }
    static boolean isMate(Player me, Player q) { return q != null && q != me && !me.isOpponentOf(q); }
    static {
        List<String> l = new ArrayList<>();
        for (String s : PB) { l.add("me_" + s); }
        for (String s : PB) { l.add("op_" + s); }
        for (String s : HB) { l.add(s); }
        for (int i : XI) { l.add("opmax_" + PB[i]); }
        for (int i : XI) { l.add("opmin_" + PB[i]); }
        for (String s : GB) { l.add(s); }
        for (String z : ZONES) {
            for (String s : ZHEAD) { l.add(z + "_" + s); }
            for (int i = 0; i < ZD; i++) { l.add(z + "_m_" + DIMS[i]); }
            for (int i = 0; i < ZD; i++) { l.add(z + "_x_" + DIMS[i]); }
        }
        // the opponents one by one, the most threatening first (board power, then life, then seat order): at a table
        // of four the averaged block cannot say WHO the threat is. With one opponent o1 is that opponent, o2 / o3 empty.
        for (int k = 1; k <= NOPP; k++) {
            for (String s : PO) { l.add("o" + k + "_" + s); }
        }
        for (String s : MB) { l.add(s); }
        for (String s : V8) { l.add(s); }
        l.add("opp_seats");
        l.add("n_dead_root");
        l.add("n_dead");
        for (String s : CH) { l.add("k_" + s); }
        for (String s : BACK) { l.add(s); }
        for (String s : V10) { l.add(s); }
        for (String s : V11) { l.add(s); }
        for (String s : V12) { l.add(s); }
        NAMES = l.toArray(new String[0]);
        CHI = new int[CH.length];
        for (int j = 0; j < CH.length; j++) { CHI[j] = l.indexOf(CH[j]); }
    }

    private static volatile Map<String, Float> RATE;

    /** 17lands game-in-hand win rate minus the set mean (Limited sets only): optional features */
    public static Map<String, Float> ratings() {
        Map<String, Float> m = RATE;
        if (m == null) {
            synchronized (Feat.class) {
                m = RATE;
                if (m == null) {
                    m = new HashMap<>();
                    String f = System.getProperty("ftab.ratings", "data/models/card_ratings.tsv");
                    try (BufferedReader r = Files.newBufferedReader(Paths.get(f), StandardCharsets.UTF_8)) {
                        String line;
                        while ((line = r.readLine()) != null) {
                            int i = line.lastIndexOf('\t');
                            if (i > 0) { m.put(line.substring(0, i), Float.parseFloat(line.substring(i + 1))); }
                        }
                    } catch (Exception e) {
                        System.err.println("[ftab] no ratings (" + f + "): " + e);
                    }
                    RATE = m;
                }
            }
        }
        return m;
    }

    private static final float[] NO_VEC = new float[0];
    private static final ConcurrentHashMap<String, float[]> VEC_BY_NAME = new ConcurrentHashMap<>(4096);
    private static final ConcurrentHashMap<String, Float> RATE_BY_NAME = new ConcurrentHashMap<>(4096);

    static Float rate(Card c) {
        if (c.isToken()) { return null; }
        final String name = c.getName();
        Float cached = RATE_BY_NAME.get(name);
        if (cached != null) { return Float.isNaN(cached) ? null : cached; }
        final Float r = ratings().get(name.toLowerCase());
        RATE_BY_NAME.put(name, r != null ? r : Float.NaN);
        return r;
    }

    /** the card's row of the reduced table (D numbers), null for a token or a name the table does not have */
    public static float[] vec(Card c) {
        if (c.isToken()) { return null; }
        final String name = c.getName();
        float[] cached = VEC_BY_NAME.get(name);
        if (cached != null) { return cached == NO_VEC ? null : cached; }
        final String n = name.toLowerCase();
        float[] v = VEC.get(n);
        if (v == null) {
            final int i = n.indexOf(" // ");
            if (i > 0) { v = VEC.get(n.substring(0, i)); }
        }
        VEC_BY_NAME.put(name, v != null ? v : NO_VEC);
        return v;
    }

    /** running summary of one card zone */
    static final class Zone {
        int n;
        float qSum, q1 = Float.NEGATIVE_INFINITY, q2 = Float.NEGATIVE_INFINITY, q3 = Float.NEGATIVE_INFINITY, qCre, qNon;
        final float[] sum = new float[ZD], max = new float[ZD];

        void add(Card c) {
            add(c, 1.0f);
        }

        void add(Card c, float scale) {
            final float[] v = vec(c);
            if (v == null) { return; }
            final float q = v[0] * scale;
            qSum += q;
            if (c.isCreature()) { qCre += q; } else { qNon += q; }
            if (q > q1) { q3 = q2; q2 = q1; q1 = q; } else if (q > q2) { q3 = q2; q2 = q; } else if (q > q3) { q3 = q; }
            for (int i = 0; i < ZD; i++) {
                final float vi = v[i] * scale;
                sum[i] += vi;
                if (n == 0 || vi > max[i]) { max[i] = vi; }
            }
            n++;
        }

        private void mergeTop(float q) {
            if (q == Float.NEGATIVE_INFINITY) { return; }
            if (q > q1) { q3 = q2; q2 = q1; q1 = q; }
            else if (q > q2) { q3 = q2; q2 = q; }
            else if (q > q3) { q3 = q; }
        }

        /** adds another zone's cards to this one (the opponents' boards pooled) */
        void merge(Zone z) {
            if (z.n == 0) { return; }
            qSum += z.qSum;
            qCre += z.qCre;
            qNon += z.qNon;
            mergeTop(z.q1);
            mergeTop(z.q2);
            mergeTop(z.q3);
            for (int i = 0; i < ZD; i++) {
                sum[i] += z.sum[i];
                if (n == 0 || z.max[i] > max[i]) { max[i] = z.max[i]; }
            }
            n += z.n;
        }

        void write(float[] x, int o) {
            x[o] = n;
            x[o + 1] = qSum;
            x[o + 2] = n > 0 ? q1 : 0;
            x[o + 3] = n > 1 ? q2 : 0;
            x[o + 4] = n > 2 ? q3 : 0;
            x[o + 5] = qCre;
            x[o + 6] = qNon;
            for (int i = 0; i < ZD; i++) {
                x[o + 7 + i] = n > 0 ? sum[i] / n : 0;
                x[o + 7 + ZD + i] = n > 0 ? max[i] : 0;
            }
        }
    }

    static int phaseCode(PhaseType p) {
        if (p == null) { return -1; }
        switch (p) {
            case UNTAP: return 0;
            case UPKEEP: return 1;
            case DRAW: return 2;
            case MAIN1: return 3;
            case COMBAT_BEGIN: return 4;
            case COMBAT_DECLARE_ATTACKERS: return 5;
            case COMBAT_DECLARE_BLOCKERS: return 6;
            case COMBAT_FIRST_STRIKE_DAMAGE: return 7;
            case COMBAT_DAMAGE: return 8;
            case COMBAT_END: return 9;
            case MAIN2: return 10;
            case END_OF_TURN: return 11;
            case CLEANUP: return 12;
            default: return -1;
        }
    }

    /** turns to bring `life` to 0 with `power` per turn, 20 = never (or more than 20) */
    static float clock(float life, float power) {
        if (life <= 0) { return 0; }
        if (power <= 0) { return 20; }
        return (float) Math.min(20.0, Math.ceil(life / power));
    }

    /**
     * one player's public block into x[o ..]; returns {summed power of its attacking creatures, its nontoken
     * permanents}; the toughness of each of its creatures is appended to tou; its nonland permanents go into zone
     */
    static float[] block(Game g, Player p, float[] x, int o, List<Float> tou, Zone zone, java.util.Map<Player, List<Card>> eligBlk) {
        float attacking = 0, own = 0;
        float p2 = 0, p3 = 0, t2 = 0, t3 = 0;
        x[o] = p.getLife();
        x[o + 1] = p.getPoisonCounters();
        int playableExile = 0;
        final CardCollectionView exileCards = p.getCardsIn(ZoneType.Exile);
        for (Card ec : exileCards) {
            if (ec.isForetold() || ec.isPlotted() || (ec.hasSuspend() && ec.getCounters(CounterEnumType.TIME) > 0)) {
                playableExile++;
            }
        }
        x[o + 2] = p.getCardsIn(ZoneType.Hand).size() + playableExile;
        x[o + 3] = p.getCardsIn(ZoneType.Library).size();
        x[o + 4] = p.getCardsIn(ZoneType.Graveyard).size();
        x[o + 5] = exileCards.size();
        x[o + 8] = p.getManaPool().totalMana();
        float maxP = 0, maxT = 0;
        final forge.game.combat.Combat combat = g.getCombat();
        List<List<Card>> oppBlkLists = null;
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            final boolean tapped = c.isTapped();
            if (!c.isToken()) { own++; }
            if (c.isLand()) {
                x[o + 6]++;
                if (!tapped) { x[o + 7]++; }
                if (!c.isCreature()) { continue; }
            }
            if (!c.isLand()) {
                final float eqScale = (c.isEquipment() && !c.isCreature()) ? (c.isEquipping() ? 1.0f : 0.55f) : 1.0f;
                x[o + 35]++;
                x[o + 36] += c.getCMC() * eqScale;
                Float r = rate(c);
                if (r != null) { x[o + 37] += r * eqScale; x[o + 38]++; }
                zone.add(c, eqScale);
            }
            if (c.isCreature()) {
                final int pw = Math.max(0, c.getNetPower()), tg = Math.max(0, c.getNetToughness());
                x[o + 9]++;
                x[o + 10] += pw;
                x[o + 11] += tg;
                final boolean fly = c.hasKeyword(Keyword.FLYING);
                // [FWIRE, MECH defect M7] -Dftab.feat.fix=1: a blocker is an untapped creature that CAN block (cre_untap, pow_untap,
                // tou_untap, airblock_untap); OFF by default - the win estimate was fitted on the old definitions (refit first)
                final boolean blk = !tapped && (!FIX || forge.game.combat.CombatUtil.canBlock(c));
                if (blk) {
                    x[o + 12]++;
                    x[o + 13] += pw;
                    x[o + 14] += tg;
                    if (fly || c.hasKeyword(Keyword.REACH)) { x[o + 19]++; }
                }
                if (!tapped) {
                    if (!c.isSick() && !c.hasKeyword(Keyword.DEFENDER)) { x[o + 15] += pw; x[o + 16]++; }
                }
                // fix: pow_evasive also counts protection, landwalk, shadow, horsemanship, "can't be blocked", and live CombatUtil unblockability (double strike twice)
                final int cDmg = Math.max(0, c.getNetCombatDamage()) * (c.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
                boolean evasive = fly || c.hasKeyword(Keyword.MENACE) || c.hasKeyword(Keyword.INTIMIDATE) || c.hasKeyword(Keyword.FEAR)
                        || c.hasKeyword(Keyword.SKULK) || c.hasKeyword(Keyword.PROTECTION) || c.hasKeyword(Keyword.LANDWALK)
                        || c.hasKeyword(Keyword.SHADOW) || c.hasKeyword(Keyword.HORSEMANSHIP)
                        || forge.game.staticability.StaticAbilityCantAttackBlock.cantBlockBy(c, null);
                if (!evasive) {
                    try {
                        final int needBlk = (c.hasKeyword(Keyword.MENACE) || c.hasStartOfKeyword("CantBeBlockedByAmount LT2")) ? 2 : 1;
                        if (oppBlkLists == null) {
                            oppBlkLists = new ArrayList<>();
                            for (Player q : g.getPlayers()) {
                                if (!isOpp(p, q) || q.hasLost()) { continue; }
                                List<Card> ql = eligBlk != null ? eligBlk.get(q) : null;
                                if (ql == null) {
                                    ql = new ArrayList<>();
                                    for (Card b : q.getCreaturesInPlay()) {
                                        if (!b.isTapped() && forge.game.combat.CombatUtil.canBlock(b)) { ql.add(b); }
                                    }
                                    if (eligBlk != null) { eligBlk.put(q, ql); }
                                }
                                oppBlkLists.add(ql);
                            }
                        }
                        for (List<Card> ql : oppBlkLists) {
                            if (ql.size() < needBlk) { evasive = true; break; }
                            int canBlk = 0;
                            for (Card b : ql) {
                                if (forge.game.combat.CombatUtil.canBlock(c, b)) {
                                    if (++canBlk >= needBlk) { break; }
                                }
                            }
                            if (canBlk < needBlk) { evasive = true; break; }
                        }
                    } catch (RuntimeException ignored) { }
                }
                if (evasive) { x[o + 17] += Math.max(pw, cDmg); }
                if (fly) { x[o + 18]++; }
                tou.add((float) tg);
                if (pw > maxP) { p3 = p2; p2 = maxP; maxP = pw; } else if (pw > p2) { p3 = p2; p2 = pw; } else if (pw > p3) { p3 = pw; }
                if (tg > maxT) { t3 = t2; t2 = maxT; maxT = tg; } else if (tg > t2) { t3 = t2; t2 = tg; } else if (tg > t3) { t3 = tg; }
                if (c.hasKeyword(Keyword.DEATHTOUCH)) { x[o + 22]++; }
                if (c.hasKeyword(Keyword.LIFELINK)) { x[o + 23] += pw; }
                if (c.hasKeyword(Keyword.FIRST_STRIKE) || c.hasKeyword(Keyword.DOUBLE_STRIKE)) { x[o + 24]++; }
                if (c.hasKeyword(Keyword.TRAMPLE)) { x[o + 25] += pw; }
                if (c.hasKeyword(Keyword.VIGILANCE)) { x[o + 26]++; }
                if (c.hasKeyword(Keyword.DEFENDER)) { x[o + 27]++; }
                // fix: protected also counts shroud and protection
                if (c.hasKeyword(Keyword.HEXPROOF) || c.hasKeyword(Keyword.INDESTRUCTIBLE) || c.hasKeyword(Keyword.WARD)
                        || (FIX && (c.hasKeyword(Keyword.SHROUD) || c.hasKeyword(Keyword.PROTECTION)))) { x[o + 28]++; }
                if (c.isToken()) { x[o + 33]++; }
                x[o + 34] += c.getCounters(CounterEnumType.P1P1);
                x[o + 39] += c.getDamage();
                if (combat != null && combat.isAttacking(c)) { attacking += pw; }
            } else {
                if (c.isPlaneswalker()) {
                    x[o + 31]++;
                    x[o + 32] += c.getCurrentLoyalty();
                } else if (c.isArtifact()) {
                    x[o + 29]++;
                } else if (c.isEnchantment()) {
                    x[o + 30]++;
                }
            }
        }
        x[o + 20] = maxP;
        x[o + 21] = maxT;
        x[o + P2] = p2;
        x[o + P2 + 1] = p3;
        x[o + T2] = t2;
        x[o + T2 + 1] = t3;
        x[o + 40] = p.getLandsPlayedThisTurn();
        int cd = 0, cz = 0, cc = 0;
        for (Player q : g.getRegisteredPlayers()) {
            if (q == p) { continue; }
            for (Card c : q.getCommanders()) { cd = Math.max(cd, p.getCommanderDamage(c)); }
        }
        for (Card c0 : p.getCommanders()) {
            Card c = g.getCardState(c0);
            if (c != null && c.isInZone(ZoneType.Command)) { cz++; }
            cc += p.getCommanderCast(c0);
        }
        x[o + 41] = cd;
        x[o + 42] = cz;
        x[o + 43] = cc;
        return new float[]{attacking, own};
    }

    /** one hand card into the sums h (NH + 1 slots: [NH] = non-instant cards castable with the open mana) */
    static float handCard(Card c, float[] h, float lands, float open, float minCmc) {
        if (c.isLand()) {
            h[0]++;
            return minCmc;
        }
        final int mv = c.getCMC();
        h[1]++;
        if (c.isCreature()) { h[2]++; }
        h[3] += mv;
        if (mv <= lands) { h[4]++; }
        if (mv <= open) { h[5]++; }
        Float r = rate(c);
        if (r != null) { h[6] += r; h[7]++; }
        if (c.isInstant()) { h[9]++; } else if (mv <= open) { h[NH]++; }
        return minCmc < 0 ? mv : Math.min(minCmc, mv);
    }

    /** the features of `me` now. mulls = my mulligans so far. */
    public static float[] compute(Game g, Player me, int mulls) {
        return compute(g, me, mulls, null);
    }

    /**
     * known != null (afterstate of a tried play): a card in my hand whose id is not in `known` came out of my library
     * during the trial. Its identity is not mine to use: it enters the hand COUNTS as the average card of my library
     * (the library's content is my own deck list; its order is not read) and is left out of the hand's card-vector
     * summary.
     */
    public static float[] compute(Game g, Player me, int mulls, java.util.Set<Integer> known) {
        return compute0(g, me, mulls, known, true);
    }

    /** Compute end-of-turn feature vector directly, running derived v8/v9/back/v10 once instead of twice. */
    public static float[] computeEot(Game g, Player me, int mulls, java.util.Set<Integer> known, boolean myTurn, int turn, int np, int landsPlayed) {
        return canonEot(compute0(g, me, mulls, known, false), myTurn, turn, np, landsPlayed);
    }

    private static float[] compute0(Game g, Player me, int mulls, java.util.Set<Integer> known, boolean runDerived) {
        final float[] x = new float[N];
        final List<Float> myTou = new ArrayList<>(), opTou = new ArrayList<>();
        final Zone zh = new Zone(), zm = new Zone(), zo = new Zone();
        final java.util.Map<Player, List<Card>> eligBlk = new java.util.HashMap<>();
        final float[] mine = block(g, me, x, 0, myTou, zm, eligBlk);
        // opponents still in the game: mean of their blocks, largest and smallest of the key numbers
        final float[] t = new float[NP];
        final int ox = 2 * NP + NH;
        int n = 0;
        float minLife = 0, maxPow = 0, sumPow = 0, atkOp = 0, sumEv = 0;
        final List<float[]> opps = new ArrayList<>();
        final List<Player> reg = g.getRegisteredPlayers();
        for (Player q : g.getPlayers()) {
            if (!isOpp(me, q) || q.hasLost()) { continue; }   // [FA] FPOD hook (b): the team mate is no opponent
            java.util.Arrays.fill(t, 0f);
            final Zone zq = new Zone();
            atkOp += block(g, q, t, 0, opTou, zq, eligBlk)[0];
            zo.merge(zq);
            sumEv += t[17];
            final float[] po = new float[PO.length + 1];
            po[0] = 1;
            for (int j = 0; j < POI.length; j++) { po[1 + j] = t[POI[j]]; }
            po[11] = zq.qSum;
            int cdm = 0, cmdLethalPow = 0;
            for (Card c : q.getCommanders()) { cdm = Math.max(cdm, me.getCommanderDamage(c)); }
            for (Card c : q.getCreaturesInPlay()) {
                if (c.isCommander() && !c.hasKeyword(Keyword.DEFENDER)) {
                    final int hit = Math.max(0, c.getNetCombatDamage()) * (c.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
                    if (hit > 0 && me.getCommanderDamage(c) + hit >= 21) { cmdLethalPow = Math.max(cmdLethalPow, (int) Math.max(hit, me.getLife())); }
                }
            }
            if (cmdLethalPow > po[7]) { po[5] += cmdLethalPow - po[7]; po[7] = cmdLethalPow; }
            po[12] = cdm;
            po[PO.length] = ((reg.indexOf(q) - reg.indexOf(me)) % reg.size() + reg.size()) % reg.size();     // relative seat: last tie-break
            opps.add(po);
            for (int i = 0; i < NP; i++) { x[NP + i] += t[i]; }
            for (int j = 0; j < XI.length; j++) {
                final float v = t[XI[j]];
                x[ox + j] = n == 0 ? v : Math.max(x[ox + j], v);
                x[ox + XI.length + j] = n == 0 ? v : Math.min(x[ox + XI.length + j], v);
            }
            minLife = n == 0 ? t[0] : Math.min(minLife, t[0]);
            maxPow = Math.max(maxPow, t[10]);
            sumPow += t[10];
            n++;
        }
        if (n > 1) {
            for (int i = 0; i < NP; i++) { x[NP + i] /= n; }
        }
        // my hand
        int o = 2 * NP;
        final float lands = x[6], open = x[7] + x[8];
        float minCmc = -1;
        int unknown = 0;
        final float[] h = new float[NH + 1];
        for (Card c : me.getCardsIn(ZoneType.Hand)) {
            if (known != null && !known.contains(c.getId())) {
                unknown++;
                continue;
            }
            minCmc = handCard(c, h, lands, open, minCmc);
            if (!c.isLand()) { zh.add(c); }
        }
        for (Card c : me.getCardsIn(ZoneType.Exile)) {
            if (c.isLand()) { continue; }
            final int tc = c.getCounters(CounterEnumType.TIME);
            boolean def = tc > 0;
            if (!def) {
                try { def = c.isForetold() || c.isPlotted(); } catch (RuntimeException ignored) { }
            }
            if (def) { zh.add(c); }
        }
        for (Card c0 : me.getCommanders()) {
            final Card c = g.getCardState(c0);
            if (c != null && c.isInZone(ZoneType.Command) && !c.isLand()) {
                zh.add(c, 0.5f / (1f + 0.5f * me.getCommanderCast(c0)));
            }
        }
        if (unknown > 0) {
            // the average card of (my library + the unknown cards): the pool they were drawn from
            final float[] a = new float[NH + 1];
            int pool = 0;
            for (Card c : me.getCardsIn(ZoneType.Library)) { handCard(c, a, lands, open, -1); pool++; }
            for (Card c : me.getCardsIn(ZoneType.Hand)) {
                if (!known.contains(c.getId())) { handCard(c, a, lands, open, -1); pool++; }
            }
            for (int i = 0; i <= NH; i++) { h[i] += a[i] * unknown / pool; }
        }
        System.arraycopy(h, 0, x, o, NH);
        x[o + 8] = minCmc;
        // globals
        o = ox + NX;
        final PhaseHandler ph = g.getPhaseHandler();
        final int np = g.getRegisteredPlayers().size();
        final boolean myTurn = ph.getPlayerTurn() == me;
        x[o] = ph.getTurn();
        x[o + 1] = myTurn ? 1 : 0;
        x[o + 2] = phaseCode(ph.getPhase());
        x[o + 3] = g.getStack().size();
        float top = 0;
        for (SpellAbilityStackInstance si : g.getStack()) {
            top = si.getActivatingPlayer() == me ? 1 : -1;
            break;
        }
        x[o + 4] = top;
        x[o + 5] = g.getStartingPlayer() == me ? 1 : 0;
        x[o + 6] = mulls;
        x[o + 7] = np;
        x[o + 8] = n;
        x[o + 9] = (float) Math.ceil(ph.getTurn() / (double) Math.max(1, np));
        x[o + 10] = myTurn && x[40] == 0 && x[2 * NP] > 0 ? 1 : 0;
        x[o + 11] = x[0] - x[NP];
        x[o + 12] = x[10] - x[NP + 10];
        x[o + 13] = x[9] - x[NP + 9];
        x[o + 14] = x[2] - x[NP + 2];
        x[o + 15] = x[6] - x[NP + 6];
        x[o + 16] = x[35] - x[NP + 35];
        x[o + 17] = minLife;
        x[o + 18] = maxPow;
        x[o + 19] = sumPow;
        x[o + 20] = minLife - x[10];           // the weakest opponent's life after one unblocked swing of mine
        x[o + 21] = x[0] - sumPow;             // my life after one unblocked swing of every opponent
        x[o + 22] = mine[0];
        x[o + 23] = atkOp;
        // the format, as numbers: cards I brought (library + hand + graveyard + exile + my nontoken permanents +
        // commanders in the command zone), starting life, commander game
        final boolean cmd = !me.getCommanders().isEmpty();
        final float start = cmd ? 40 : 20;
        x[o + 24] = x[3] + x[2] + x[4] + x[5] + mine[1] + x[42];
        x[o + 25] = start;
        x[o + 26] = cmd ? 1 : 0;
        x[o + 27] = x[0] / start;
        x[o + 28] = x[NP] / start;
        // clocks (turns to kill each way, all power / evasive power only) and who survives a block
        x[o + 29] = clock(minLife, x[10]);
        x[o + 30] = clock(minLife, x[17]);
        x[o + 31] = clock(x[0], sumPow);
        x[o + 32] = clock(x[0], sumEv);
        float sv = 0;
        for (float v : myTou) { if (v > maxPow) { sv++; } }
        x[o + 33] = sv;
        sv = 0;
        for (float v : opTou) { if (v > x[20]) { sv++; } }
        x[o + 34] = sv;
        x[o + 35] = x[3] / Math.max(1f, x[o + 24]);
        x[o + 36] = h[NH];                     // non-instant cards in hand castable with the mana still open
        // the card zones through the reduced card table
        zh.write(x, OZ);
        zm.write(x, OZ + ZS);
        zo.write(x, OZ + 2 * ZS);
        // the opponents one by one: power, then life, then seat order
        opps.sort((u, w) -> u[5] != w[5] ? Float.compare(w[5], u[5]) : u[1] != w[1] ? Float.compare(w[1], u[1]) : Float.compare(u[PO.length], w[PO.length]));
        for (int k = 0; k < NOPP && k < opps.size(); k++) {
            System.arraycopy(opps.get(k), 0, x, BASE_N + k * PO.length, PO.length);
        }
        // the team mates still in the game (isMate: same team, not me)
        for (Player q : g.getPlayers()) {
            if (!isMate(me, q) || q.hasLost()) { continue; }
            x[PO_N]++;
            x[PO_N + 1] += q.getLife();
            for (Card c : q.getCreaturesInPlay()) {
                x[PO_N + 2] += Math.max(0, c.getNetPower());
                x[PO_N + 3]++;
                if (!c.isTapped()) {
                    x[V12_N] += Math.max(0, c.getNetPower());
                    x[V12_N + 1]++;
                }
            }
        }
        v8raw(g, me, x);
        int seats = 0;
        for (Player q : g.getRegisteredPlayers()) { if (isOpp(me, q)) { seats++; } }
        x[V9_N] = seats;
        x[V9_N + 1] = Math.max(0, seats - x[2 * NP + NH + NX + 8]);   // n_dead_root: unknown here = everybody lost before (Tab / Eot set it)
        if (runDerived) {
            v8(x);
            v9(x);
        }
        return x;
    }

    /** [VALUE2 11-15] the derived v9 numbers (see CH): a pure function of the row (Python twin rl/value/v9.py derive) */
    public static void v9(float[] x) {
        final int g0 = 2 * NP + NH + NX, k0 = V9_N + 3;
        final float seats = x[V9_N], na = x[g0 + 8];
        final float nd = Math.max(0f, seats - na);
        x[V9_N + 2] = nd;
        for (int j = 0; j < CH.length; j++) { x[k0 + j] = x[CHI[j]]; }
        if (!(nd > 0.5f)) { back(x); v10(x); return; }
        int j = 0;
        for (int i = 0; i < NP; i++, j++) { if (SCALED[i]) { x[k0 + j] = (x[NP + i] * na) / seats; } }
        for (int i = 0; i < XI.length; i++, j++) { x[k0 + j] = Math.min(x[CHI[j]], 0f); }
        final int kOp = k0;                                   // k_op_<PB[i]> = x[kOp + i]
        final float meLife = x[0], mePow = x[I_POW], meEv = x[I_EV];
        x[k0 + j++] = seats;                                  // n_opps
        x[k0 + j++] = x[0] - x[kOp];                          // d_life
        x[k0 + j++] = x[I_POW] - x[kOp + I_POW];              // d_pow
        x[k0 + j++] = x[9] - x[kOp + 9];                      // d_cre
        x[k0 + j++] = x[2] - x[kOp + 2];                      // d_hand
        x[k0 + j++] = x[I_LANDS] - x[kOp + I_LANDS];          // d_lands
        x[k0 + j++] = x[I_NONLAND] - x[kOp + I_NONLAND];      // d_nonland
        final float mn = Math.min(x[g0 + 17], 0f);
        x[k0 + j++] = mn;                                     // opp_min_life
        x[k0 + j++] = mn - mePow;                             // race_me
        x[k0 + j++] = x[kOp] / x[g0 + 25];                    // op_life_frac
        x[k0 + j++] = clock(mn, mePow);                       // clock_me
        x[k0 + j++] = clock(mn, meEv);                        // clock_me_ev
        final int ko = k0 + j;                                // k_o1_exists
        for (int s = 0; s < NOPP; s++) {
            if (na <= s && seats > s) {
                for (int p = 0; p < PO.length; p++) { x[ko + s * PO.length + p] = 0f; }
                x[ko + s * PO.length] = 1f;
            }
        }
        j += NOPP * PO.length;
        int reach = 0, reachEv = 0, threat = 0;
        for (int s = 0; s < NOPP; s++) {
            final int o = ko + s * PO.length;
            if (!(x[o] > 0.5f)) { continue; }
            if (mePow > 0 && x[o + 1] <= mePow) { reach++; }
            if (meEv > 0 && x[o + 1] <= meEv) { reachEv++; }
            if (x[o + 5] >= meLife) { threat++; }
        }
        x[k0 + j++] = reach;
        x[k0 + j++] = reachEv;
        x[k0 + j++] = threat;
        final float ml = Math.max(0f, meLife);
        x[k0 + j++] = ml / Math.max(1f, ml + seats * x[kOp]);
        x[k0 + j++] = x[I_NONLAND] / Math.max(1f, x[I_NONLAND] + seats * x[kOp + I_NONLAND]);
        back(x);
        v10(x);
    }

    /** [VALUE2] crack-back: what the LIVING opponents' creatures deal me next turn if all attack me and my untapped creatures block the biggest */
    static void back(float[] x) {
        if (x.length < BACK_N + 2) { return; }
        final List<float[]> items = new ArrayList<>();
        float total = 0f, totalEv = 0f, maxEv = 0f;
        for (int k = 0; k < NOPP; k++) {
            final int o = BASE_N + k * PO.length;
            if (!(x[o] > 0.5f)) { continue; }
            final float cre = x[o + 4], pw = x[o + 5], mx = x[o + 7], ev = x[o + 8];
            total += pw;
            totalEv += Math.max(0f, ev);
            maxEv = Math.max(maxEv, Math.max(0f, Math.min(mx, ev)));
            if (cre >= 1f) {
                items.add(new float[]{mx, 2 * k, 1});
                final int rest = (int) cre - 1;
                if (rest > 0) { items.add(new float[]{(pw - mx) / (float) rest, 2 * k + 1, rest}); }
            }
        }
        items.sort((a, b) -> a[0] != b[0] ? Float.compare(b[0], a[0]) : Float.compare(a[1], b[1]));
        int b = x[12] == x[12] ? (int) x[12] : 0;   // me_cre_untap
        float blocked = 0f;
        for (float[] it : items) {
            if (b <= 0) { break; }
            final int t = Math.min((int) it[2], b);
            blocked += it[0] * (float) t;
            b -= t;
        }
        final int airB = x[19] == x[19] ? Math.max(0, (int) x[19]) : 0;   // me_airblock_untap
        final float unblockedEv = airB == 0 ? totalEv : airB == 1 ? Math.max(0f, totalEv - maxEv) : 0f;
        final float dmg = Math.max(Math.max(0f, total - blocked), unblockedEv);
        x[BACK_N] = dmg;
        x[BACK_N + 1] = x[0] - dmg;
    }

    /** rule-derived value features (sweeper_need, hand_over_max, land_screw, deck_short, lethal_on_board) */
    public static void v10(float[] x) {
        if (x.length < N) { return; }
        final int g0 = 2 * NP + NH + NX;
        final float meLife = x[0], meHand = x[2], meLib = x[3], meLands = x[I_LANDS], mePow = x[I_POW], meNonl = x[I_NONLAND];
        final float hLands = x[2 * NP], hNonl = x[2 * NP + 1], hCmc = x[2 * NP + 3];
        final float myTurnNo = x[g0 + 9], oppSumPow = x[g0 + 19], oppMinLife = x[g0 + 17], nOpps = Math.max(1f, x[g0 + 8]), matePow = x[PO_N + 2];
        final float effOurPow = mePow + 0.35f * (matePow == matePow ? matePow : 0f);
        final float oppNonl = nOpps * x[NP + I_NONLAND];
        final float permDelta = Math.max(0f, oppNonl - meNonl - 2f);
        final float denomLife = Math.max(5f, meLife);
        final float libTurns = x[V8_N + 3] == x[V8_N + 3] ? x[V8_N + 3] : meLib;
        final float reachN = x[V8_N + 4] == x[V8_N + 4] ? x[V8_N + 4] : 0f;
        final float reachEvN = x[V8_N + 5] == x[V8_N + 5] ? x[V8_N + 5] : 0f;
        x[V10_N] = Math.max(0f, (oppSumPow - effOurPow + permDelta) / denomLife);
        x[V10_N + 1] = Math.max(0f, meHand - 7f);
        final float avgH = hNonl > 0f ? (hCmc / hNonl) : 3f;
        final float targetMana = Math.min(7f, Math.max(3f, Math.max(myTurnNo, avgH + 1f)));
        final float fetchR = x[V8_N + 2] == x[V8_N + 2] ? x[V8_N + 2] : 0f;
        final float effMana = meLands + Math.min(2f, hLands + 0.5f * fetchR);
        x[V10_N + 2] = Math.max(0f, (targetMana - effMana) / targetMana);
        x[V10_N + 3] = (libTurns < 3f || meLib < 15f) ? 1f : (libTurns < 6f || meLib < 25f) ? Math.max(0f, (6f - Math.min(6f, libTurns)) / 3f) : 0f;
        final float hBurn = (OZ + 7 + ZD + I_BURN < x.length) ? x[OZ + 7 + ZD + I_BURN] : 0f;
        final float mbBurn = (OZ + ZS + 7 + ZD + I_BURN < x.length) ? x[OZ + ZS + 7 + ZD + I_BURN] : 0f;
        final boolean burnLethal = oppMinLife > 0f && oppMinLife <= 3f && (hBurn > 0.45f || mbBurn > 0.45f) && (x[7] + x[8]) >= 1f;
        x[V10_N + 4] = (reachN > 0f || reachEvN > 0f || burnLethal) ? 1f : 0f;
        final float meEv = Float.isNaN(x[17]) ? 0f : x[17], opAir = Float.isNaN(x[NP + 19]) ? 0f : x[NP + 19];
        x[V11_N] = (meEv > 0f && opAir <= 0f) ? meEv : Math.max(0f, meEv - 2f * opAir);
        final float meLk = (Float.isNaN(x[32]) ? 0f : x[32]) + 2f * (Float.isNaN(x[31]) ? 0f : x[31]);
        final float opLk = (Float.isNaN(x[NP + 32]) ? 0f : x[NP + 32]) + 2f * (Float.isNaN(x[NP + 31]) ? 0f : x[NP + 31]);
        x[V11_N + 1] = meLk - opLk;
        final float clkOppEv = Float.isNaN(x[g0 + 32]) ? 0f : x[g0 + 32], clkMeEv = Float.isNaN(x[g0 + 30]) ? 0f : x[g0 + 30];
        x[V11_N + 2] = clkOppEv - clkMeEv;
        final float mePowU = Float.isNaN(x[13]) ? 0f : x[13], meTouU = Float.isNaN(x[14]) ? 0f : x[14];
        final float oppSumP = Float.isNaN(oppSumPow) ? 0f : oppSumPow;
        x[V11_N + 3] = (mePowU + 0.5f * meTouU) / Math.max(1f, oppSumP);
    }

    /** a trigger's ability (with its sub-abilities) that draws, mills, explores, ventures, reanimates to battlefield, or creates tokens for its controller */
    static boolean selfDrawMill(forge.game.spellability.SpellAbility sa) {
        for (int d = 0; sa != null && d < 6; d++, sa = sa.getSubAbility()) {
            final forge.game.ability.ApiType api = sa.getApi();
            if (api == forge.game.ability.ApiType.Draw || api == forge.game.ability.ApiType.Mill
                    || api == forge.game.ability.ApiType.Explore || api == forge.game.ability.ApiType.Venture) {
                final String def = sa.getParamOrDefault("Defined", "You");
                if (def.contains("You") || def.startsWith("Player") || def.contains("TriggeredCardController")) { return true; }
            } else if (api == forge.game.ability.ApiType.ChangeZone) {
                if ("Graveyard".equals(sa.getParam("Origin")) && "Battlefield".equals(sa.getParam("Destination"))) { return true; }
            }
        }
        return false;
    }

    /** the same read from the trigger's Execute SVar text (a trigger whose ability is not built yet: nothing is built here) */
    static boolean selfDrawMill(String svar) {
        if (svar == null) { return false; }
        if (svar.contains("$ ChangeZone") && svar.contains("Origin$ Graveyard") && svar.contains("Destination$ Battlefield")) { return true; }
        final boolean api = svar.contains("$ Draw") || svar.contains("$ Mill") || svar.contains("$ Explore") || svar.contains("$ Venture");
        return api && !svar.contains("Defined$ Opponent") && !svar.contains("Defined$ Player.Opponent") && !svar.contains("Defined$ Targeted");
    }

    /** [VALUE 11-15] the raw v8 numbers (see V8); reads only my battlefield, exile (suspended / foretold / plotted), and my commanders */
    static void v8raw(Game g, Player me, float[] x) {
        int eng = 0, fetch = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            for (forge.game.trigger.Trigger t : c.getTriggers()) {
                final forge.game.spellability.SpellAbility sa = t.getOverridingAbility();
                if (sa != null ? selfDrawMill(sa) : t.hasParam("Execute") && selfDrawMill(c.getSVar(t.getParam("Execute")))) { eng++; }
            }
            if (c.isLand() && !c.isTapped()) {
                for (forge.game.spellability.SpellAbility sa : c.getSpellAbilities()) {
                    if (sa.getApi() == forge.game.ability.ApiType.ChangeZone && sa.getPayCosts() != null
                            && sa.getPayCosts().hasSpecificCostType(forge.game.cost.CostSacrifice.class)
                            && sa.getParamOrDefault("Origin", "").contains("Library")) { fetch++; break; }
                }
            }
        }
        try {
            final int drawnNow = Math.max(0, me.getNumDrawnThisTurn() - 1), drawnLast = Math.max(0, me.getNumDrawnLastTurn() - 1);
            eng = Math.max(eng, Math.max(drawnNow, drawnLast));
        } catch (RuntimeException ignored) { }
        int cost = -1;
        for (Card c0 : me.getCommanders()) {
            final Card c = g.getCardState(c0);
            if (c == null || !c.isInZone(ZoneType.Command)) { continue; }
            final int v = c.getCMC() + 2 * me.getCommanderCast(c0);
            cost = cost < 0 ? v : Math.min(cost, v);
        }
        x[V8_N] = eng;
        x[V8_N + 1] = cost;
        x[V8_N + 2] = fetch;
    }

    static final int I_LIB = 3, I_LANDS = 6, I_UNTAP = 7, I_POW = 10, I_EV = 17, I_NONLAND = 35;

    /** [VALUE 11-15] the derived v8 numbers: a pure function of the row (Python twin rl/value/v8.py derive, same float ops) */
    public static void v8(float[] x) {
        final int g0 = 2 * NP + NH + NX;
        final float myTurn = x[g0 + 1], nOpps = x[g0 + 8], oppSumPow = x[g0 + 19];
        final float meLife = x[0], mePow = x[I_POW], meEv = x[I_EV];
        x[V8_N + 3] = x[I_LIB] / (1f + x[V8_N]);
        int reach = 0, reachEv = 0, threat = 0;
        for (int k = 0; k < NOPP; k++) {
            final int o = BASE_N + k * PO.length;     // o1..o3: exists, life, hand, lands, cre, pow, ...
            if (!(x[o] > 0.5f)) { continue; }
            if (mePow > 0 && x[o + 1] <= mePow) { reach++; }
            if (meEv > 0 && x[o + 1] <= meEv) { reachEv++; }
            if (x[o + 5] >= meLife) { threat++; }
        }
        x[V8_N + 4] = reach;
        x[V8_N + 5] = reachEv;
        x[V8_N + 6] = threat;
        final float ml = Math.max(0f, meLife);
        x[V8_N + 7] = ml / Math.max(1f, ml + nOpps * x[NP]);
        x[V8_N + 8] = mePow / Math.max(1f, mePow + oppSumPow);
        x[V8_N + 9] = x[I_NONLAND] / Math.max(1f, x[I_NONLAND] + nOpps * x[NP + I_NONLAND]);
        final float cost = x[V8_N + 1];
        x[V8_N + 10] = cost >= 0 && cost <= x[I_LANDS] ? 1 : 0;
        x[V8_N + 11] = myTurn > 0.5f && cost >= 0 && cost <= x[I_UNTAP] ? 1 : 0;
    }

    /**
     * END-OF-TURN FORM, the one evaluation point of the win estimate (notes/rl/tabular_modeling.md 1.1): the state
     * when a turn has ended, written the same way wherever it is taken (the engine's turn-ended event, the cleanup
     * step a combat line stops in, a 17lands end-of-turn summary). What has no meaning there is fixed: step =
     * cleanup, empty stack, nothing in a mana pool, no attackers. Two numbers get their end-of-turn meaning:
     * land_drop_left = 1 when the turn was mine, I played no land in it and still hold one (an unused land drop;
     * the position is then written with that land in play, see below);
     * idle_castable = non-instant cards in my hand I could have cast with the mana I left unspent (0 when the turn
     * was not mine). myTurn = the turn that ended was mine; turn = its number; landsPlayed = lands I played in it.
     */
    public static float[] canonEot(float[] x, boolean myTurn, int turn, int np, int landsPlayed) {
        final int o = 2 * NP + NH + NX;
        x[o] = turn;
        x[o + 1] = myTurn ? 1 : 0;
        x[o + 2] = 12;
        x[o + 3] = 0;
        x[o + 4] = 0;
        x[o + 9] = (float) Math.ceil(turn / (double) Math.max(1, np));
        x[o + 10] = myTurn && landsPlayed == 0 && x[2 * NP] > 0 ? 1 : 0;
        if (x[o + 10] == 1) {
            // AN UNUSED LAND DROP IS WRITTEN AS THE SAME POSITION WITH THE LAND PLAYED, plus the flag: the land counts
            // among my lands and not in my hand. A state that differs from another only by a skipped land drop then
            // differs from it only in land_drop_left (and in what the extra mana did), which carries a "never better"
            // constraint: the estimate cannot rank the skipped drop above the played one.
            x[6] += 1;
            x[2] -= 1;
            x[2 * NP] -= 1;
            x[o + 14] -= 1;
            x[o + 15] += 1;
        }
        x[o + 22] = 0;
        x[o + 23] = 0;
        if (!myTurn) { x[o + 36] = 0; }
        x[8] = 0;
        x[NP + 8] = 0;
        x[40] = 0;
        x[NP + 40] = 0;
        if (x.length >= N) { v8(x); v9(x); }
        return x;
    }

    public static void main(String[] a) {
        StringBuilder sb = new StringBuilder();
        for (String s : NAMES) { sb.append(s).append('\n'); }
        System.out.print(sb);
    }
}

/**
 * [FSL8 2026-11-13] The keep model k2 (agent ACTB, data/act_bk/models/k2.*): the 45 columns of rl/act_bk/raw.py keep_row
 * (notes/rl/act_blocks.md 5b), on the step model's card table (Act2.CardTab = rl/act2/cardtab, the rows cards_slim.npz reads:
 * land / creature / instant flags, mana value, predicted quality q, colour masks, enters tapped). Keep when score >= the
 * hand-over threshold (0.50); hand number 4 and later: always keep (the hand-over's rule).
 *   java K2 data/act_bk/models/k2.txt data/ftab/act2/k2.parity.txt   (rl/ftab/k2_parity.py writes the line file)
 */
final class K2 {
    private K2() { }

    static final String[] NAMES = {"k_cand", "k_size", "k_on_play", "k_lands", "k_nonl", "k_cre", "k_cmc_sum", "k_avg_cmc", "k_min_cmc", "k_cheap",
        "k_n_colors", "k_land_colors", "k_cov", "k_uncov", "k_cast2", "k_cast3", "k_cast4", "k_first_play", "k_q_mean", "k_q_max", "k_q_min",
        "k_q_cast4", "k_main1_src", "k_main2_src", "k_main_missing", "k_colorless_lands", "k_tapped_lands", "k_inst", "k_q_vs_deck", "d_size",
        "d_lands", "d_land_frac", "d_cre", "d_avg_mv", "d_ncolors", "d_main2_share", "d_third_share", "d_q_mean", "d_cheap", "d_src1", "d_src2",
        "f_sealed", "f_bo3", "f_cube", "k_ncards"};
    static final float NAN = Float.NaN;

    private static float z(float v) { return v != v ? 0f : v; }

    private static boolean land(Act2.CardTab t, int r) { return r > 0 && t.is(r, Act2.F_LAND); }
    private static boolean mdfcLand(Act2.CardTab t, int r) {
        return r > 0 && !t.is(r, Act2.F_LAND) && t.is(r, Act2.F_LANDFACE) && !t.is(r, Act2.F_PERM);
    }
    private static boolean fastManaRockOrDork(Act2.CardTab t, int r) {
        if (r <= 0 || land(t, r) || z(t.mv(r)) > 2f) { return false; }
        final Act2.KTab kt = Act2.ktab();
        return kt != null && kt.col.containsKey("k_mana_src") && kt.is(r, kt.j("k_mana_src"));
    }

    /** raw.Deck: rows / counts of the deck list (row 0 = a card without a row: counted in the size only) */
    static final class Deck {
        float n, lands, cre, avgMv, q, cheap, ncol, main2, third;
        final float[] src = new float[2];
        final int[] main = new int[2];
        final float[] share = new float[5];

        Deck(int[] rows, int[] counts) {
            final Act2.CardTab t = Act2.tab();
            float ns = 0, mvs = 0, qs = 0, qn = 0;
            final float[] w = new float[5];
            for (int i = 0; i < rows.length; i++) {
                final int r = rows[i], c = counts[i];
                n += c;
                if (land(t, r)) { lands += c; continue; }
                if (r <= 0) { continue; }
                ns += c;
                if (t.is(r, Act2.F_CRE)) { cre += c; }
                mvs += z(t.mv(r)) * c;
                final float qq = t.q(r);
                if (qq == qq) { qs += qq * c; qn += c; }
                if (z(t.mv(r)) <= 2) { cheap += c; }
                for (int b = 0; b < 5; b++) { if ((t.cmask(r) & (1 << b)) != 0) { w[b] += c; } }
            }
            avgMv = mvs / Math.max(1f, ns);
            q = qn > 0 ? qs / Math.max(1f, qn) : NAN;
            float tot = 0;
            for (float v : w) { tot += v; }
            tot = Math.max(1f, tot);
            final Integer[] o = {0, 1, 2, 3, 4};
            java.util.Arrays.sort(o, (a, b) -> Float.compare(w[b], w[a]));   // stable: ties keep W U B R G order (python sorted)
            main[0] = o[0]; main[1] = o[1];
            for (int b = 0; b < 5; b++) { share[b] = w[b] / tot; if (share[b] >= 0.10f) { ncol++; } }
            main2 = share[o[0]] + share[o[1]];
            third = share[o[2]];
            for (int k = 0; k < 2; k++) {
                for (int i = 0; i < rows.length; i++) {
                    if (land(t, rows[i]) && (t.lmask(rows[i]) & (1 << o[k])) != 0) { src[k] += counts[i]; }
                }
            }
        }
    }

    /** raw.keep_row: hand = the card rows shown (0 = no row), cand = hand number (1, 2, ...), fmt = {sealed, bo3, cube} */
    static float[] row(int[] hand, int cand, boolean onPlay, Deck d, float[] fmt) {
        return row(hand, cand, onPlay, d, fmt, false, 0, 0);
    }

    static float[] row(int[] hand, int cand, boolean onPlay, Deck d, float[] fmt, boolean commanderAware, int cmdMask, int cmdRow) {
        final Act2.CardTab t = Act2.tab();
        final List<Integer> lands = new ArrayList<>(), sp = new ArrayList<>(), cov = new ArrayList<>();
        int lm = 0, scol = 0;
        for (int r : hand) {
            if (r <= 0) { continue; }
            if (land(t, r)) {
                lands.add(r);
                final int l = commanderAware && cmdMask != 0 ? (t.lmask(r) & cmdMask) : t.lmask(r);
                lm |= l;
            } else {
                sp.add(r);
            }
        }
        if (commanderAware) {
            for (int i = 0; i < sp.size(); i++) {
                final int r = sp.get(i);
                if (mdfcLand(t, r) && (lands.size() < 3 || ((t.lmask(r) & (cmdMask != 0 ? cmdMask : 31)) & ~lm) != 0)) {
                    sp.remove(i--);
                    lands.add(r);
                    final int l = cmdMask != 0 ? (t.lmask(r) & cmdMask) : t.lmask(r);
                    lm |= l;
                }
            }
        }
        final int nl = lands.size();
        int effNl = nl;
        if (commanderAware) {
            for (int r : sp) {
                if (fastManaRockOrDork(t, r)) {
                    final float mv = z(t.mv(r));
                    if (nl >= Math.max(1, (int) mv) && (t.cmask(r) & ~lm) == 0) {
                        effNl++;
                        if (t.cmask(r) == 0 && cmdMask != 0 && mv == 2f) {
                            lm |= cmdMask;
                        }
                    }
                }
            }
        }
        float mvSum = 0, mvMin = Float.MAX_VALUE, cheap = 0, cre = 0, inst = 0, qSum = 0, qMax = -Float.MAX_VALUE, qMin = Float.MAX_VALUE;
        int qn = 0;
        final float deckQFloor = d.q == d.q ? Math.max(0f, d.q) : 0f;
        for (int r : sp) {
            if ((t.cmask(r) & ~lm) == 0) { cov.add(r); }
            final float mv = z(t.mv(r));
            mvSum += mv; mvMin = Math.min(mvMin, mv);
            if (mv <= 2) { cheap++; }
            if (t.is(r, Act2.F_CRE)) { cre++; }
            if (t.c(r, t.iInst) == 1f) { inst++; }
            scol |= t.cmask(r);
            float q = t.q(r);
            if (commanderAware && fastManaRockOrDork(t, r) && q == q && q < deckQFloor) {
                q = deckQFloor;
            }
            if (q == q) { qSum += q; qn++; qMax = Math.max(qMax, q); qMin = Math.min(qMin, q); }
        }
        final float[] cast = new float[5];
        float c4q = 0, fp = Float.MAX_VALUE;
        for (int r : cov) {
            final float mv = z(t.mv(r));
            for (int k = 2; k <= 4; k++) { if (mv <= Math.min(effNl, k)) { cast[k]++; } }
            float q = t.q(r);
            if (commanderAware && fastManaRockOrDork(t, r) && q == q && q < deckQFloor) {
                q = deckQFloor;
            }
            if (mv <= Math.min(effNl, 4) && q == q) { c4q += q; }
            if (mv <= effNl) { fp = Math.min(fp, mv); }
        }
        if (commanderAware && cmdRow > 0 && (t.cmask(cmdRow) & ~lm) == 0) {
            final float cmv = z(t.mv(cmdRow));
            if (cmv >= 1f && cmv <= 4f) {
                for (int k = 2; k <= 4; k++) { if (cmv <= Math.min(effNl, k)) { cast[k]++; } }
                if (cmv <= effNl) { fp = Math.min(fp, cmv); }
            }
        }
        float m1 = 0, m2 = 0, colorless = 0, tapped = 0, missing = 0;
        for (int r : lands) {
            final int l = commanderAware && cmdMask != 0 ? (t.lmask(r) & cmdMask) : t.lmask(r);
            if ((l & (1 << d.main[0])) != 0) { m1++; }
            if ((l & (1 << d.main[1])) != 0) { m2++; }
            if (l == 0) { colorless++; }
            if (t.is(r, Act2.F_TAPPED)) { tapped++; }
        }
        for (int b = 0; b < 5; b++) { if (d.share[b] >= 0.25f && (lm & (1 << b)) == 0) { missing++; } }
        final int ns = sp.size();
        final float qm = qn > 0 ? qSum / qn : NAN;
        return new float[]{cand, 8 - cand, onPlay ? 1 : 0, nl, ns, cre, mvSum, ns > 0 ? mvSum / ns : NAN, ns > 0 ? mvMin : NAN, cheap,
            Integer.bitCount(scol & 31), Integer.bitCount(lm & 31), cov.size(), ns - cov.size(), cast[2], cast[3], cast[4], fp != Float.MAX_VALUE ? fp : NAN,
            qm, qn > 0 ? qMax : NAN, qn > 0 ? qMin : NAN, c4q, m1, m2, missing, colorless, tapped, inst, (qm == qm && d.q == d.q) ? qm - d.q : NAN,
            d.n, d.lands, d.lands / Math.max(1f, d.n), d.cre, d.avgMv, d.ncol, d.main2, d.third, d.q, d.cheap, d.src[0], d.src[1],
            fmt[0], fmt[1], fmt[2], hand.length};
    }

    static int rowOf(String name) { final Act2.CardTab t = Act2.tab(); final int r = t.row(name); return r > 0 && r < t.n0 ? r : 0; }

    static int commanderColorMask(Player me) {
        int mask = 0;
        try {
            final Act2.CardTab t = Act2.tab();
            for (Card c : me.getCommanders()) {
                final int r = rowOf(Act2Live.name(c));
                if (r > 0) { mask |= t.cmask(r); }
                if (c.getRules() != null && c.getRules().getColorIdentity() != null) {
                    final byte ci = c.getRules().getColorIdentity().getColor();
                    if ((ci & forge.card.MagicColor.WHITE) != 0) { mask |= 1; }
                    if ((ci & forge.card.MagicColor.BLUE) != 0) { mask |= 2; }
                    if ((ci & forge.card.MagicColor.BLACK) != 0) { mask |= 4; }
                    if ((ci & forge.card.MagicColor.RED) != 0) { mask |= 8; }
                    if ((ci & forge.card.MagicColor.GREEN) != 0) { mask |= 16; }
                }
            }
        } catch (RuntimeException e) { /* ignore */ }
        return mask;
    }

    static int commanderRow(Player me) {
        try {
            for (Card c : me.getCommanders()) {
                final int r = rowOf(Act2Live.name(c));
                if (r > 0) { return r; }
            }
        } catch (RuntimeException e) { /* ignore */ }
        return 0;
    }

    /** the engine side: the hand in front of me, hand number mulls + 1, the deck = library + hand at the mulligan (the whole list) */
    static float[] features(Player me, int mulls, boolean sealed) {
        return features(me, mulls, sealed, me.getGame().getStartingPlayer() == me);
    }

    static float[] features(Player me, int mulls, boolean sealed, boolean onPlay) {
        final List<Card> hand = new ArrayList<>(me.getCardsIn(ZoneType.Hand));
        final int[] h = new int[hand.size()];
        for (int i = 0; i < h.length; i++) { h[i] = rowOf(Act2Live.name(hand.get(i))); }
        final Map<Integer, Integer> deck = new LinkedHashMap<>();
        for (Card c : me.getCardsIn(ZoneType.Library)) { deck.merge(rowOf(Act2Live.name(c)), 1, Integer::sum); }
        for (Card c : hand) { deck.merge(rowOf(Act2Live.name(c)), 1, Integer::sum); }
        final int[] dr = new int[deck.size()], dc = new int[deck.size()];
        int i = 0;
        for (Map.Entry<Integer, Integer> e : deck.entrySet()) { dr[i] = e.getKey(); dc[i++] = e.getValue(); }
        final int effMulls = Math.max(0, Math.min(mulls, 6));
        final boolean isCmd = !sealed && me.getGame().getPlayers().size() > 2;
        return row(h, effMulls + 1, onPlay, new Deck(dr, dc), new float[]{sealed ? 1 : 0, 0, 0}, isCmd, commanderColorMask(me), commanderRow(me));
    }

    /** London Mulligan subset-optimal bottoming via mmodel (evaluates all C(n, n - cardsToReturn) kept-hand subsets). */
    static CardCollectionView bestTuck(Trees mmodel, Player me, CardCollectionView handView, int cardsToReturn) {
        final List<Card> hand = new ArrayList<>();
        for (Card c : handView) { hand.add(c); }
        final int n = hand.size();
        if (mmodel == null || cardsToReturn <= 0 || cardsToReturn >= n) { return null; }
        final int keepN = n - cardsToReturn;
        final int[] allRows = new int[n];
        for (int i = 0; i < n; i++) { allRows[i] = rowOf(Act2Live.name(hand.get(i))); }
        final Map<Integer, Integer> deck = new LinkedHashMap<>();
        for (Card c : me.getCardsIn(ZoneType.Library)) { deck.merge(rowOf(Act2Live.name(c)), 1, Integer::sum); }
        for (int r : allRows) { deck.merge(r, 1, Integer::sum); }
        final int[] dr = new int[deck.size()], dc = new int[deck.size()];
        int idx = 0;
        for (Map.Entry<Integer, Integer> e : deck.entrySet()) { dr[idx] = e.getKey(); dc[idx++] = e.getValue(); }
        final Deck d = new Deck(dr, dc);
        final boolean sealed = me.getGame().getRules().getGameType() == forge.game.GameType.Sealed;
        final float[] fmt = new float[]{sealed ? 1 : 0, 0, 0};
        final boolean onPlay = me.getGame().getStartingPlayer() == me;
        final boolean isCmd = !sealed && me.getGame().getPlayers().size() > 2;
        final int cmdMask = commanderColorMask(me), cmdRow = commanderRow(me);
        final int cand = Math.min(7, cardsToReturn + 1);
        int bestMask = -1;
        double bestProb = Double.NEGATIVE_INFINITY;
        final int totalMasks = 1 << n;
        final int[] sub = new int[keepN];
        for (int mask = 0; mask < totalMasks; mask++) {
            if (Integer.bitCount(mask) != keepN) { continue; }
            int k = 0;
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) { sub[k++] = allRows[i]; }
            }
            final double p = mmodel.prob(row(sub, cand, onPlay, d, fmt, isCmd, cmdMask, cmdRow));
            if (p > bestProb) {
                bestProb = p;
                bestMask = mask;
            }
        }
        if (bestMask < 0) { return null; }
        final CardCollection tuck = new CardCollection();
        for (int i = 0; i < n; i++) {
            if ((bestMask & (1 << i)) == 0) { tuck.add(hand.get(i)); }
        }
        return tuck;
    }

    /** parity: lines "C name", "H card|card|...", "N hand_number on_play(0/1)", "D card=count|...", "F sealed bo3 cube", "X f1 f2 ... (45)", "S score" */
    public static void main(String[] a) throws Exception {
        if ("tab".equals(a[0])) {
            final Tab t = a.length > 1 ? new Tab(a[1]) : new Tab();
            System.out.println("TABCHECK act=" + (t.act2 == null ? "none" : t.act2.spec + " v6=" + t.act2.v6 + " v7=" + t.act2.v7 + " mAtt=" + t.act2.mAtt + " mCast=" + t.act2.mCast)
                + " amodel=none keep=" + (t.mmodel == null ? "Forge AI" : "k2") +" dms=" + t.decMs + " attM=" + t.attM);
            return;
        }
        final Trees m = Trees.get(a[0]).require(NAMES);
        int cases = 0, cells = 0, ok = 0, keepOk = 0;
        double worst = 0;
        String nm = null;
        int[] hand = null, dr = null, dc = null;
        int cand = 1;
        boolean onPlay = false;
        float[] fmt = null, want = null;
        for (String ln : Files.readAllLines(Paths.get(a[1]), StandardCharsets.UTF_8)) {
            if (ln.isEmpty()) { continue; }
            final String v = ln.substring(2);
            switch (ln.charAt(0)) {
                case 'C': nm = v; break;
                case 'H': { final String[] p = v.split("\\|"); hand = new int[p.length]; for (int i = 0; i < p.length; i++) { hand[i] = rowOf(p[i]); } break; }
                case 'N': { final String[] p = v.split(" "); cand = Integer.parseInt(p[0]); onPlay = "1".equals(p[1]); break; }
                case 'D': {
                    final String[] p = v.split("\\|");
                    dr = new int[p.length]; dc = new int[p.length];
                    for (int i = 0; i < p.length; i++) { final int e = p[i].lastIndexOf('='); dr[i] = rowOf(p[i].substring(0, e)); dc[i] = Integer.parseInt(p[i].substring(e + 1)); }
                    break;
                }
                case 'F': { final String[] p = v.split(" "); fmt = new float[]{Float.parseFloat(p[0]), Float.parseFloat(p[1]), Float.parseFloat(p[2])}; break; }
                case 'X': { final String[] p = v.split(" "); want = new float[p.length]; for (int i = 0; i < p.length; i++) { want[i] = Float.parseFloat(p[i]); } break; }
                case 'S': {
                    final double ws = Double.parseDouble(v);
                    final float[] x = row(hand, cand, onPlay, new Deck(dr, dc), fmt);
                    final StringBuilder bad = new StringBuilder();
                    for (int i = 0; i < x.length; i++) {
                        cells++;
                        final boolean same = (x[i] != x[i] && want[i] != want[i]) || Math.abs(x[i] - want[i]) <= 1e-4 * Math.max(1, Math.abs(want[i]));
                        if (same) { ok++; } else { bad.append(' ').append(NAMES[i]).append('=').append(x[i]).append("/").append(want[i]); }
                    }
                    final double p = m.prob(x);
                    worst = Math.max(worst, Math.abs(p - ws));
                    if ((p >= 0.5) == (ws >= 0.5)) { keepOk++; }
                    cases++;
                    System.out.println(String.format(java.util.Locale.ROOT, "K2CASE %s | score %.4f (want %.4f) %s%s", nm, p, ws, p >= 0.5 ? "KEEP" : "MULLIGAN",
                        bad.length() == 0 ? "" : " | DIFF" + bad));
                    break;
                }
                default: break;
            }
        }
        System.out.println("K2PARITY cases=" + cases + " cells=" + cells + " matching=" + ok + " keep_decision_same=" + keepOk + " max_abs_score_diff=" + worst);
    }
}

/**
 * Commander-native value-based mulligan model (KeepCmd):
 *  - Computes 32 Commander-specific opening-hand features (exact hypergeometric land probabilities,
 *    full 1-5 color commander identity coverage, MDFC vs pure lands, 0-1 MV fast mana, 2-MV ramp,
 *    1-MV cantrips, color-accurate T1..T4 curve, and deck context).
 *  - Evaluates a GBDT regressor V(H, deck) predicting expected Turn-4 development + win value.
 *  - Makes exact London Mulligan DP decisions: keeps H iff V(H) >= E_{H' ~ deck}[max_{|S|=next_k} V(S)],
 *    naturally handling Commander's free 7-card first mulligan (next_k = 7) and London bottoming.
 *  - CLI `main` generates Turn-4 Monte Carlo Commander goldfish training data from `.dck` files.
 */
final class KeepCmd {
    private KeepCmd() { }

    static final String[] NAMES = {
        "hand_size", "on_play", "hand_lands", "hand_pure_lands", "hand_mdfc_lands",
        "hand_untapped_lands", "hand_tapped_lands", "hand_colorless_lands",
        "hand_fast_mana_0_1", "hand_ramp_2mv", "hand_cantrips_1mv",
        "p_land2_t2", "p_land3_t3", "p_land4_t4",
        "cmd_colors_total", "cmd_colors_covered", "cmd_colors_missing", "cmd_cmc", "cmd_castable_by_t4",
        "playable_t1", "playable_t2", "playable_t3", "playable_t4",
        "spells_total", "creatures_in_hand", "avg_spell_mv", "min_spell_mv", "avg_spell_q", "spells_missing_color",
        "deck_lands", "deck_land_frac", "deck_avg_mv"
    };
    static final int NF = NAMES.length;
    private static final float NAN = Float.NaN;
    private static int kDraw = -2, kDig = -2, kManaSrc = -2;

    private static void initKTab() {
        if (kDraw != -2) { return; }
        try {
            final Act2.KTab kt = Act2.ktab();
            kDraw = kt.col.getOrDefault("k_draw", -1);
            kDig = kt.col.getOrDefault("k_scry", -1);
            kManaSrc = kt.col.getOrDefault("k_mana_source", -1);
        } catch (RuntimeException e) {
            kDraw = -1; kDig = -1; kManaSrc = -1;
        }
    }

    private static float z(float v) { return v == v ? v : 0f; }

    static boolean isFastMana01(Act2.CardTab t, int r) {
        if (r <= 0 || t.is(r, Act2.F_LAND) || t.is(r, Act2.F_LANDFACE)) { return false; }
        final float mv = z(t.mv(r));
        if (mv > 1f) { return false; }
        initKTab();
        if (kManaSrc >= 0 && Act2.ktab().is(r, kManaSrc)) { return true; }
        return !t.inso(r) && t.lmask(r) != 0;
    }

    static boolean isRamp2Mv(Act2.CardTab t, int r) {
        if (r <= 0 || t.is(r, Act2.F_LAND) || t.is(r, Act2.F_LANDFACE)) { return false; }
        final float mv = z(t.mv(r));
        if (mv != 2f) { return false; }
        initKTab();
        if (kManaSrc >= 0 && Act2.ktab().is(r, kManaSrc)) { return true; }
        return !t.inso(r) && t.lmask(r) != 0;
    }

    static boolean isCantrip1Mv(Act2.CardTab t, int r) {
        if (r <= 0 || t.is(r, Act2.F_LAND) || t.is(r, Act2.F_LANDFACE)) { return false; }
        if (!t.inso(r) || z(t.mv(r)) > 1f) { return false; }
        initKTab();
        if (kDraw >= 0 && Act2.ktab().is(r, kDraw)) { return true; }
        if (kDig >= 0 && Act2.ktab().is(r, kDig)) { return true; }
        return false;
    }

    /** Exact hypergeometric P(X >= need) when drawing `draws` cards without replacement from population `pop` with `succ` successes. */
    static float hypergeoAtLeast(int pop, int succ, int draws, int need) {
        if (need <= 0) { return 1f; }
        if (draws < need || succ < need || pop <= 0) { return 0f; }
        if (draws >= pop) { return succ >= need ? 1f : 0f; }
        double pLess = 0.0;
        final int maxK = Math.min(need - 1, Math.min(draws, succ));
        for (int k = 0; k <= maxK; k++) {
            if (draws - k > pop - succ) { continue; }
            pLess += Math.exp(logComb(succ, k) + logComb(pop - succ, draws - k) - logComb(pop, draws));
        }
        return (float) Math.max(0.0, Math.min(1.0, 1.0 - pLess));
    }

    private static double logComb(int n, int k) {
        if (k < 0 || k > n) { return Double.NEGATIVE_INFINITY; }
        if (k == 0 || k == n) { return 0.0; }
        return logFact(n) - logFact(k) - logFact(n - k);
    }

    private static final double[] LOG_FACT = new double[128];
    static {
        LOG_FACT[0] = 0.0;
        for (int i = 1; i < LOG_FACT.length; i++) { LOG_FACT[i] = LOG_FACT[i - 1] + Math.log(i); }
    }
    private static double logFact(int n) {
        if (n < LOG_FACT.length) { return LOG_FACT[n]; }
        double s = LOG_FACT[LOG_FACT.length - 1];
        for (int i = LOG_FACT.length; i <= n; i++) { s += Math.log(i); }
        return s;
    }

    static final class DeckCtx {
        final int[] allCards; // library + hand card rows (excluding commanders)
        final int deckSize;
        final int deckLands;
        final float deckLandFrac;
        final float deckAvgMv;
        final int cmdMask;
        final int cmdRow;
        final float cmdCmc;
        final Map<Integer, Integer> manaColors = new HashMap<>();
        final Set<Integer> lateLands = new HashSet<>();
        int lateLandCount;

        DeckCtx(int[] allCards, int cmdMask, int cmdRow) {
            final Act2.CardTab t = Act2.tab();
            this.allCards = allCards;
            this.deckSize = Math.max(1, allCards.length);
            int dl = 0, spN = 0;
            float mvS = 0f;
            for (int r : allCards) {
                if (t.is(r, Act2.F_LAND) || t.is(r, Act2.F_LANDFACE)) { dl++; }
                else { mvS += z(t.mv(r)); spN++; }
            }
            this.deckLands = dl;
            this.deckLandFrac = (float) dl / (float) deckSize;
            this.deckAvgMv = spN > 0 ? mvS / spN : 3.0f;
            this.cmdMask = cmdMask & 31;
            this.cmdRow = cmdRow;
            this.cmdCmc = cmdRow > 0 ? z(t.mv(cmdRow)) : NAN;
        }
    }

    private record Opening(float[] features, double unsupported) { }

    static float[] row(int[] hand, boolean onPlay, DeckCtx d) {
        return opening(hand, onPlay, d).features;
    }

    private static Opening opening(int[] hand, boolean onPlay, DeckCtx d) {
        final Act2.CardTab t = Act2.tab();
        int nPureLands = 0, nMdfcLands = 0, nUntapped = 0, nTapped = 0, nColorless = 0;
        int nFast01 = 0, nRamp2 = 0, nCantrip1 = 0, nSpells = 0, nCre = 0;
        int landColorMask = 0;
        final int[] spells = new int[hand.length];
        int spIdx = 0;
        for (int r : hand) {
            final boolean pure = t.is(r, Act2.F_LAND);
            final boolean mdfc = !pure && t.is(r, Act2.F_LANDFACE);
            if (pure || mdfc) {
                if (d.lateLands.contains(r)) { continue; }
                if (pure) { nPureLands++; } else { nMdfcLands++; }
                final int lm = d.cmdMask != 0 ? (t.lmask(r) & d.cmdMask) : (t.lmask(r) & 31);
                landColorMask |= lm;
                if (lm == 0) { nColorless++; }
                if (t.is(r, Act2.F_TAPPED)) { nTapped++; } else { nUntapped++; }
            } else {
                spells[spIdx++] = r;
                nSpells++;
                if (t.is(r, Act2.F_CRE)) { nCre++; }
                if (isCantrip1Mv(t, r)) { nCantrip1++; }
            }
        }
        final int nLands = nPureLands + nMdfcLands;
        int effMana = nLands;
        int effColorMask = landColorMask;
        // A ramp spell needs its own colors first. Only add colors the source can make.
        for (int mv = 1; mv <= 2; mv++) {
            if (effMana < mv) { break; }
            for (int i = 0; i < spIdx; i++) {
                final int r = spells[i];
                if ((t.cmask(r) & ~effColorMask) != 0) { continue; }
                if (mv == 1 ? !isFastMana01(t, r) : !isRamp2Mv(t, r)) { continue; }
                if (mv == 1) { nFast01++; } else { nRamp2++; }
                effMana++;
                effColorMask |= d.manaColors.getOrDefault(r, 0);
            }
        }
        final int remDeck = Math.max(1, d.deckSize - hand.length);
        final int remLands = Math.max(0, d.deckLands - d.lateLandCount - nLands);
        final int extraDraw = onPlay ? 0 : 1; // in 4p Commander everyone draws T1, so +1 on draw / 4p
        final float pL2 = hypergeoAtLeast(remDeck, remLands, 2 + extraDraw, 2 - nLands);
        final float pL3 = hypergeoAtLeast(remDeck, remLands, 3 + extraDraw, 3 - nLands);
        final float pL4 = hypergeoAtLeast(remDeck, remLands, 4 + extraDraw, 4 - nLands);

        final int cmdTotal = Integer.bitCount(d.cmdMask);
        final int cmdCov = Integer.bitCount(d.cmdMask & effColorMask);
        final int cmdMiss = Math.max(0, cmdTotal - cmdCov);
        final float cmdByT4 = (d.cmdRow > 0 && cmdMiss == 0 && (effMana + (pL4 >= 0.65f ? 1 : 0)) >= d.cmdCmc) ? 1f : 0f;

        int p1 = 0, p2 = 0, p3 = 0, p4 = 0, missCol = 0, qN = 0;
        float mvSum = 0f, mvMin = Float.MAX_VALUE, qSum = 0f;
        for (int i = 0; i < spIdx; i++) {
            final int r = spells[i];
            final float mv = z(t.mv(r));
            mvSum += mv;
            if (mv < mvMin) { mvMin = mv; }
            final float q = t.q(r);
            if (q == q) { qSum += q; qN++; }
            final boolean colOk = (t.cmask(r) & ~effColorMask) == 0;
            if (!colOk) { missCol++; }
            else {
                if (mv <= 1f && nUntapped >= 1) { p1++; }
                if (mv <= Math.min(2, effMana)) { p2++; }
                if (mv <= Math.min(3, effMana + (pL3 >= 0.60f ? 1 : 0))) { p3++; }
                if (mv <= Math.min(4, effMana + (pL4 >= 0.60f ? 1 : 0))) { p4++; }
            }
        }
        final float[] features = {
            hand.length, onPlay ? 1f : 0f, nLands, nPureLands, nMdfcLands,
            nUntapped, nTapped, nColorless,
            nFast01, nRamp2, nCantrip1,
            pL2, pL3, pL4,
            cmdTotal, cmdCov, cmdMiss, d.cmdCmc, cmdByT4,
            p1, p2, p3, p4,
            nSpells, nCre, nSpells > 0 ? mvSum / nSpells : NAN, nSpells > 0 ? mvMin : NAN, qN > 0 ? qSum / qN : NAN, missCol,
            d.deckLands, d.deckLandFrac, d.deckAvgMv
        };
        final double missing = missCol + (cmdTotal > 0 ? (double) cmdMiss / cmdTotal : 0);
        return new Opening(features, missing / (nSpells + 1));
    }

    static DeckCtx deckCtx(Player me, List<Card> hand) {
        final List<Card> lib = new ArrayList<>(me.getCardsIn(ZoneType.Library));
        final int[] all = new int[lib.size() + hand.size()];
        int idx = 0;
        for (Card c : lib) { all[idx++] = K2.rowOf(Act2Live.name(c)); }
        for (Card c : hand) { all[idx++] = K2.rowOf(Act2Live.name(c)); }
        final DeckCtx d = new DeckCtx(all, K2.commanderColorMask(me), K2.commanderRow(me));
        final Act2.CardTab t = Act2.tab();
        for (int i = 0; i < all.length; i++) {
            final int r = all[i];
            final Card c = i < lib.size() ? lib.get(i) : hand.get(i - lib.size());
            if (r == 0) { continue; }
            if (c.isLand()) {
                final var abilities = c.getManaAbilities();
                if (!abilities.isEmpty() && abilities.stream().allMatch(KeepCmd::needsMoreLands)) {
                    d.lateLands.add(r);
                    d.lateLandCount++;
                }
            } else if (isFastMana01(t, r) || isRamp2Mv(t, r)) {
                int colors = 0;
                for (var mana : c.getManaAbilities()) {
                    if (mana.getManaPart() == null) { continue; }
                    for (byte color : MagicColor.WUBRG) {
                        if (mana.getManaPart().canProduce(MagicColor.toShortString(color), mana)) { colors |= color; }
                    }
                }
                d.manaColors.put(r, colors);
            }
        }
        return d;
    }

    private static boolean needsMoreLands(SpellAbility mana) {
        if (!"Land.YouCtrl".equals(mana.getParam("IsPresent"))) { return false; }
        final String cmp = mana.getParamOrDefault("PresentCompare", "");
        return cmp.matches("GE[0-9]+") && Integer.parseInt(cmp.substring(2)) > 4;
    }

    // Scale the opening value by the share of spells with their colors available.
    // Include the commander as a potential play, with partial credit for its colors.
    static double openingValue(Trees model, int[] hand, boolean onPlay, DeckCtx d) {
        final Opening handValue = opening(hand, onPlay, d);
        final double raw = model.raw(handValue.features);
        return raw - Math.abs(raw) * handValue.unsupported;
    }

    /** Exact best subset value max_{|S|=keepK} V(S, deck) for London Mulligan. */
    static double bestSubsetVal(Trees model, int[] hand, int keepK, boolean onPlay, DeckCtx d) {
        final int n = hand.length;
        if (keepK >= n) { return openingValue(model, hand, onPlay, d); }
        if (keepK <= 0) { return -10.0; }
        double best = Double.NEGATIVE_INFINITY;
        final int[] sub = new int[keepK];
        final int total = 1 << n;
        for (int mask = 0; mask < total; mask++) {
            if (Integer.bitCount(mask) != keepK) { continue; }
            int k = 0;
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) { sub[k++] = hand[i]; }
            }
            final double v = openingValue(model, sub, onPlay, d);
            if (v > best) { best = v; }
        }
        return best;
    }

    /** Risk-aversion multiplier (EV_adj = mean - 0.35 * std) for London Mulligan DP; avoids shipping sound 3-4 land hands chasing nut draws. */
    static final double RISK_K = 0.35;

    /**
     * Exact London Mulligan DP decision for Commander:
     * returns {vKeep, evMull} where KEEP iff vKeep >= evMull.
     */
    static double[] decide(Trees model, Player me, int mulls, boolean onPlay, long seed) {
        final List<Card> hand = new ArrayList<>(me.getCardsIn(ZoneType.Hand));
        final int n = hand.size();
        final int[] h = new int[n];
        for (int i = 0; i < n; i++) { h[i] = K2.rowOf(Act2Live.name(hand.get(i))); }
        final DeckCtx d = deckCtx(me, hand);
        final int curKeepK = Math.max(4, n - Math.max(0, mulls - 1));
        final int nextKeepK = Math.max(4, n - mulls); // mulls=0 (free mull): 7; mulls=1: 6; mulls=2: 5
        final double vKeep = bestSubsetVal(model, h, curKeepK, onPlay, d);
        final int samples = 96;
        final java.util.Random rng = new java.util.Random(seed ^ (mulls * 0x9E3779B97F4A7C15L));
        final int[] pool = d.allCards.clone();
        final int[] draw = new int[Math.min(7, pool.length)];
        double sum = 0.0, sumSq = 0.0;
        for (int s = 0; s < samples; s++) {
            for (int i = 0; i < draw.length; i++) {
                final int j = i + rng.nextInt(pool.length - i);
                final int tmp = pool[i]; pool[i] = pool[j]; pool[j] = tmp;
                draw[i] = pool[i];
            }
            final double sv = bestSubsetVal(model, draw, Math.min(nextKeepK, draw.length), onPlay, d);
            sum += sv;
            sumSq += sv * sv;
        }
        final double mean = sum / samples;
        final double var = Math.max(0.0, (sumSq / samples) - mean * mean);
        final double evAdj = mean - RISK_K * Math.sqrt(var);
        return new double[]{vKeep, evAdj};
    }

    /** London Mulligan subset-optimal bottoming via Commander value model. */
    static CardCollectionView bestTuck(Trees model, Player me, CardCollectionView handView, int cardsToReturn) {
        final List<Card> hand = new ArrayList<>();
        for (Card c : handView) { hand.add(c); }
        final int n = hand.size();
        if (model == null || cardsToReturn <= 0 || cardsToReturn >= n) { return null; }
        final int keepN = n - cardsToReturn;
        final int[] allRows = new int[n];
        for (int i = 0; i < n; i++) { allRows[i] = K2.rowOf(Act2Live.name(hand.get(i))); }
        final DeckCtx d = deckCtx(me, hand);
        final boolean onPlay = me.getGame().getStartingPlayer() == me;
        int bestMask = -1;
        double bestVal = Double.NEGATIVE_INFINITY;
        final int totalMasks = 1 << n;
        final int[] sub = new int[keepN];
        for (int mask = 0; mask < totalMasks; mask++) {
            if (Integer.bitCount(mask) != keepN) { continue; }
            int k = 0;
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) { sub[k++] = allRows[i]; }
            }
            final double v = openingValue(model, sub, onPlay, d);
            if (v > bestVal) { bestVal = v; bestMask = mask; }
        }
        if (bestMask < 0) { return null; }
        final CardCollection tuck = new CardCollection();
        for (int i = 0; i < n; i++) {
            if ((bestMask & (1 << i)) == 0) { tuck.add(hand.get(i)); }
        }
        return tuck;
    }

    /** Fast 4-turn Commander goldfish evaluator for Stage-A training data generation (averaged over nSim shuffles). */
    private static double simulateT4Value(int[] keepHand, DeckCtx d, boolean onPlay, java.util.Random rng, int nSim) {
        final Act2.CardTab t = Act2.tab();
        // Build remaining library (deck minus kept hand occurrences)
        final Map<Integer, Integer> remCounts = new HashMap<>();
        for (int r : d.allCards) { remCounts.merge(r, 1, Integer::sum); }
        for (int r : keepHand) {
            final Integer c = remCounts.get(r);
            if (c != null && c > 1) { remCounts.put(r, c - 1); } else { remCounts.remove(r); }
        }
        final List<Integer> remList = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : remCounts.entrySet()) {
            for (int i = 0; i < e.getValue(); i++) { remList.add(e.getKey()); }
        }
        final int[] remLib = new int[remList.size()];
        for (int i = 0; i < remLib.length; i++) { remLib[i] = remList.get(i); }

        double totalScore = 0.0;
        for (int sim = 0; sim < nSim; sim++) {
            // Partial Fisher-Yates for top 10 draws
            final int drawCap = Math.min(10, remLib.length);
            for (int i = 0; i < drawCap; i++) {
                final int j = i + rng.nextInt(remLib.length - i);
                final int tmp = remLib[i]; remLib[i] = remLib[j]; remLib[j] = tmp;
            }
            int libPos = 0;
            final List<Integer> curHand = new ArrayList<>(12);
            for (int r : keepHand) { curHand.add(r); }
            int landsInPlay = 0, extraMana = 0, colorMask = 0, missedDrops = 0;
            int spellsCast = 0;
            double manaSpent = 0.0, qCast = 0.0;
            boolean cmdCast = false;

            for (int turn = 1; turn <= 4; turn++) {
                // Draw for turn (in 4p Commander everyone draws on T1)
                if (libPos < drawCap) { curHand.add(remLib[libPos++]); }
                // Pick best land to play: prefer untapped fixing land if we have a play, else tapped fixing land
                int bestLandIdx = -1;
                double bestLandScore = -1e9;
                for (int i = 0; i < curHand.size(); i++) {
                    final int r = curHand.get(i);
                    final boolean pure = t.is(r, Act2.F_LAND);
                    final boolean mdfc = !pure && t.is(r, Act2.F_LANDFACE);
                    if (!pure && !mdfc) { continue; }
                    final int lm = d.cmdMask != 0 ? (t.lmask(r) & d.cmdMask) : (t.lmask(r) & 31);
                    final int newCols = Integer.bitCount(lm & ~colorMask);
                    final boolean tapped = t.is(r, Act2.F_TAPPED);
                    final double sc = (pure ? 2.0 : 0.5) + newCols * 3.0 + (tapped ? -1.2 : 0.8) + Integer.bitCount(lm) * 0.4;
                    if (sc > bestLandScore) { bestLandScore = sc; bestLandIdx = i; }
                }
                int tappedThisTurn = 0;
                if (bestLandIdx >= 0) {
                    final int lr = curHand.remove(bestLandIdx);
                    landsInPlay++;
                    final int lm = d.cmdMask != 0 ? (t.lmask(lr) & d.cmdMask) : (t.lmask(lr) & 31);
                    colorMask |= lm;
                    if (t.is(lr, Act2.F_TAPPED)) { tappedThisTurn = 1; }
                } else {
                    missedDrops++;
                }
                int avail = Math.max(0, landsInPlay - tappedThisTurn + extraMana);
                // Cast spells greedily: fast mana / ramp first, then commander if castable, then highest MV/quality spells
                boolean progress = true;
                while (progress && avail > 0) {
                    progress = false;
                    // 1. Check commander cast
                    if (!cmdCast && d.cmdRow > 0 && d.cmdCmc == d.cmdCmc && d.cmdCmc <= avail
                            && (d.cmdMask & ~colorMask) == 0) {
                        cmdCast = true;
                        avail -= (int) Math.max(1, d.cmdCmc);
                        manaSpent += d.cmdCmc;
                        spellsCast++;
                        qCast += Math.max(0.5, z(t.q(d.cmdRow)));
                        progress = true;
                        continue;
                    }
                    // 2. Pick best castable hand spell
                    int bestSp = -1;
                    double bestSpScore = -1e9;
                    for (int i = 0; i < curHand.size(); i++) {
                        final int r = curHand.get(i);
                        if (t.is(r, Act2.F_LAND)) { continue; }
                        final int mv = (int) Math.ceil(z(t.mv(r)));
                        if (mv > avail || (t.cmask(r) & ~colorMask) != 0) { continue; }
                        double sc = mv * 1.2 + z(t.q(r));
                        if (isFastMana01(t, r)) { sc += 5.0; }
                        else if (isRamp2Mv(t, r)) { sc += 3.5; }
                        else if (isCantrip1Mv(t, r)) { sc += 2.2; }
                        if (sc > bestSpScore) { bestSpScore = sc; bestSp = i; }
                    }
                    if (bestSp >= 0) {
                        final int sr = curHand.remove(bestSp);
                        final int mv = (int) Math.ceil(z(t.mv(sr)));
                        avail -= mv;
                        manaSpent += mv;
                        spellsCast++;
                        qCast += Math.max(0.2, z(t.q(sr)));
                        if (isFastMana01(t, sr)) { extraMana++; avail += (mv == 0 ? 1 : 0); }
                        else if (isRamp2Mv(t, sr)) { extraMana++; if (d.cmdMask != 0) { colorMask |= d.cmdMask; } }
                        else if (isCantrip1Mv(t, sr) && libPos < drawCap) { curHand.add(remLib[libPos++]); }
                        progress = true;
                    }
                }
            }
            final int cmdCov = Integer.bitCount(d.cmdMask & colorMask);
            final int cmdMiss = Math.max(0, Integer.bitCount(d.cmdMask) - cmdCov);
            final double s = manaSpent * 0.28 + landsInPlay * 0.65 + extraMana * 0.75
                    + (cmdCast ? 1.6 : 0.0) + spellsCast * 0.40 + qCast * 0.60
                    - missedDrops * 0.85 - cmdMiss * 0.65 + Math.min(7, curHand.size()) * 0.12;
            totalScore += s;
        }
        return totalScore / nSim;
    }

    /** CLI data generator: java ... rl.play.KeepCmd <out.tsv> <handsPerDeck> <deckDir1> [deckFileOrDir...] */
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: KeepCmd <out.tsv> <handsPerDeck> <deckDirOrFile>...");
            return;
        }
        final Path outPath = Paths.get(args[0]);
        final int handsPerDeck = Integer.parseInt(args[1]);
        final List<Path> deckFiles = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            final Path p = Paths.get(args[i]);
            if (Files.isDirectory(p)) {
                try (java.util.stream.Stream<Path> st = Files.list(p)) {
                    st.filter(f -> f.toString().endsWith(".dck")).sorted().forEach(deckFiles::add);
                }
            } else if (Files.exists(p)) {
                deckFiles.add(p);
            }
        }
        final Act2.CardTab t = Act2.tab();
        final java.util.Random rng = new java.util.Random(42L);
        int rowsWritten = 0;
        try (java.io.BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
            w.write(String.join("\t", NAMES) + "\ty\n");
            for (Path df : deckFiles) {
                final List<Integer> mainRows = new ArrayList<>();
                final List<Integer> cmdRows = new ArrayList<>();
                String sec = "";
                for (String raw : Files.readAllLines(df, StandardCharsets.UTF_8)) {
                    final String line = raw.trim();
                    if (line.startsWith("[")) { sec = line.toLowerCase(Locale.ROOT); continue; }
                    final int sp = line.indexOf(' ');
                    if (sp <= 0) { continue; }
                    int cnt;
                    try { cnt = Integer.parseInt(line.substring(0, sp)); } catch (NumberFormatException e) { continue; }
                    String nm = line.substring(sp + 1).trim();
                    final int bar = nm.indexOf('|');
                    if (bar > 0) { nm = nm.substring(0, bar).trim(); }
                    final int row = K2.rowOf(nm);
                    if ("[commander]".equals(sec)) {
                        if (row > 0) { cmdRows.add(row); }
                    } else if ("[main]".equals(sec)) {
                        for (int c = 0; c < cnt; c++) { mainRows.add(row); }
                    }
                }
                if (mainRows.size() < 60) { continue; }
                int cmdMask = 0, cmdRow = cmdRows.isEmpty() ? 0 : cmdRows.get(0);
                for (int cr : cmdRows) { cmdMask |= t.cmask(cr); }
                if (cmdMask == 0) {
                    for (int r : mainRows) { cmdMask |= t.cmask(r); }
                }
                final int[] all = new int[mainRows.size()];
                for (int i = 0; i < all.length; i++) { all[i] = mainRows.get(i); }
                final DeckCtx d = new DeckCtx(all, cmdMask, cmdRow);
                final int[] ks = {7, 7, 7, 6, 6, 5, 4};
                for (int hi = 0; hi < handsPerDeck; hi++) {
                    final int k = ks[hi % ks.length];
                    final boolean onPlay = (hi & 1) == 0;
                    for (int i = 0; i < k; i++) {
                        final int j = i + rng.nextInt(all.length - i);
                        final int tmp = all[i]; all[i] = all[j]; all[j] = tmp;
                    }
                    final int[] hand = Arrays.copyOf(all, k);
                    final float[] x = row(hand, onPlay, d);
                    final double y = simulateT4Value(hand, d, onPlay, rng, 16);
                    final StringBuilder sb = new StringBuilder(256);
                    for (int f = 0; f < x.length; f++) {
                        if (f > 0) { sb.append('\t'); }
                        sb.append(x[f] == x[f] ? String.format(Locale.ROOT, "%.5f", x[f]) : "NaN");
                    }
                    sb.append('\t').append(String.format(Locale.ROOT, "%.5f", y)).append('\n');
                    w.write(sb.toString());
                    rowsWritten++;
                }
            }
        }
        System.out.println("KEEPCMD_DATA decks=" + deckFiles.size() + " rows=" + rowsWritten + " out=" + outPath);
    }
}

/**
 * Multi-player / team table state queries, target-side legality, and numerical feature queries for Feat, Act2Live, Act3, and Tab.
 */
final class Pod {
    private Pod() { }
    public enum Mode { DUEL, FFA, TEAMS }
    public static Mode mode(Game g) {
        final List<Player> reg = g.getRegisteredPlayers();
        if (reg.size() <= 2) { return Mode.DUEL; }
        for (Player a : reg) {
            for (Player b : reg) {
                if (a != b && !a.isOpponentOf(b)) { return Mode.TEAMS; }
            }
        }
        return Mode.FFA;
    }
    public static boolean isMate(Player me, Player q) { return q != null && q != me && !me.isOpponentOf(q); }
    public static boolean isOpp(Player me, Player q) { return q != null && q != me && me.isOpponentOf(q); }
    public static List<Player> mates(Player me) { return others(me, false); }
    public static List<Player> opps(Player me) { return others(me, true); }
    private static List<Player> others(Player me, boolean opp) {
        final List<Player> r = new ArrayList<>();
        final List<Player> all = new ArrayList<>(me.getGame().getPlayers());
        final int at = all.indexOf(me);
        for (int k = 1; k <= all.size(); k++) {
            final Player q = all.get(((at < 0 ? 0 : at) + k) % all.size());
            if (q == me || q.hasLost() || r.contains(q)) { continue; }
            if (opp == me.isOpponentOf(q)) { r.add(q); }
        }
        return r;
    }
    static final boolean DBG_OVER = "1".equals(System.getProperty("ftab.dbg.over"));
    public static double won(Game g, Player me) {
        if (!g.isGameOver() || g.getOutcome() == null || g.getOutcome().isDraw()) { return 0.5; }
        if (DBG_OVER) {   // [FEAT9] -Dftab.dbg.over=1: who won / lost when a line ends the game
            final StringBuilder sb = new StringBuilder("DBGOVER me=" + g.getRegisteredPlayers().indexOf(me) + " team=" + me.getTeam() + " wt=" + g.getOutcome().getWinningTeam() + " reason=" + g.getOutcome().getWinCondition() + " turn=" + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase() + " active=S" + g.getRegisteredPlayers().indexOf(g.getPhaseHandler().getPlayerTurn()));
            for (Player q : g.getRegisteredPlayers()) { sb.append(" | S").append(g.getRegisteredPlayers().indexOf(q)).append(" t").append(q.getTeam()).append(" life ").append(q.getLife()).append(q.hasLost() ? " lost " + (q.getOutcome() == null ? "" : q.getOutcome().lossState) : "").append(g.getOutcome().isWinner(q.getLobbyPlayer()) ? " WIN" : ""); }
            System.out.println(sb);
            try { final List<forge.game.GameLogEntry> le = g.getGameLog().getAllEntries(); for (int i = Math.max(0, le.size() - 45); i < le.size(); i++) { System.out.println("DBGOVER log " + le.get(i).message()); } } catch (RuntimeException e) { /* none */ }
        }
        if (mode(g) == Mode.TEAMS) {
            final int wt = g.getOutcome().getWinningTeam();
            if (wt >= 0) { return wt == me.getTeam() ? 1.0 : 0.0; }
            for (Player q : g.getRegisteredPlayers()) {
                if (g.getOutcome().isWinner(q.getLobbyPlayer())) { return q == me || isMate(me, q) ? 1.0 : 0.0; }
            }
            return 0.0;
        }
        return g.getOutcome().isWinner(me.getLobbyPlayer()) ? 1.0 : 0.0;
    }
    public static Player sideOf(Object t) {
        if (t instanceof Player) { return (Player) t; }
        if (t instanceof Card) {
            final Card c = (Card) t;
            return c.isInZone(ZoneType.Battlefield) || c.isInZone(ZoneType.Stack) ? c.getController() : c.getOwner();
        }
        if (t instanceof SpellAbility) { return ((SpellAbility) t).getActivatingPlayer(); }
        return null;
    }
    public static int power(Player q) {
        int pw = 0;
        for (Card c : q.getCreaturesInPlay()) { pw += Math.max(0, c.getNetPower()); }
        return pw;
    }
    static boolean moreThreat(Player a, Player b) {
        final int pa = power(a), pb = power(b);
        return pa != pb ? pa > pb : a.getLife() > b.getLife();
    }
    public static Player threat(Player me) {
        Player best = null;
        for (Player q : opps(me)) {
            if (best == null || moreThreat(q, best)) { best = q; }
        }
        return best;
    }
    public static Player modelOpp(Game g, Player me, boolean phase0) {
        final PhaseHandler ph = g.getPhaseHandler();
        final Combat combat = g.getCombat();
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
            final PhaseType p = ph.getPhase();
            if (phase0 || p == PhaseType.COMBAT_BEGIN || p == PhaseType.COMBAT_DECLARE_ATTACKERS) {
                final Player d = defender(me, CombatUtil.getPossibleAttackers(me));
                if (d != null) { return d; }
            }
        } else if (combat != null && turn != null && isOpp(me, turn) && !turn.hasLost()) {
            for (Card a : combat.getAttackers()) {
                if (combat.getDefenderPlayerByAttacker(a) == me) { return turn; }
            }
        }
        return threat(me);
    }
    public static float lifeK(Player p) {
        final int s = p.getStartingLife();
        return s <= 20 ? 1f : s / 20f;
    }
    public static float life20(Player q) { return q.getLife() / lifeK(q); }
    private static int pw(Card c) { return Math.max(0, c.getNetPower()); }
    private static List<Card> blockersOf(Player q) {
        final List<Card> r = new ArrayList<>();
        for (Card b : q.getCreaturesInPlay()) {
            if (!b.isTapped() && CombatUtil.canBlock(b)) { r.add(b); }
        }
        return r;
    }
    static int reach(Player me, Player q, Collection<Card> atts, boolean[] dead) {
        final List<Card> as = new ArrayList<>();
        for (Card a : atts) {
            if (CombatUtil.canAttack(a, q)) { as.add(a); }
        }
        as.sort((x, y) -> pw(y) != pw(x) ? pw(y) - pw(x) : x.getId() - y.getId());
        final List<Card> bs = blockersOf(q);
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
            int hit = a.hasKeyword(Keyword.INFECT) ? 0 : pw(a) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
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
    static int loss(Player me, Player q, Collection<Card> atts) {
        final List<Card> bs = blockersOf(q);
        bs.sort((x, y) -> pw(y) != pw(x) ? pw(y) - pw(x) : x.getId() - y.getId());
        final List<Card> left = new ArrayList<>();
        for (Card a : atts) {
            if (CombatUtil.canAttack(a, q)) { left.add(a); }
        }
        int lost = 0;
        for (Card b : bs) {
            Card take = null;
            int tv = -1;
            for (Card a : left) {
                if (a.hasKeyword(Keyword.INDESTRUCTIBLE) || !CombatUtil.canBlock(a, b)) { continue; }
                // First Strike / Double Strike kills non-FS/DS, non-Indestructible blocker before it deals damage
                final boolean aFirst = a.hasKeyword(Keyword.FIRST_STRIKE) || a.hasKeyword(Keyword.DOUBLE_STRIKE);
                final boolean bFirst = b.hasKeyword(Keyword.FIRST_STRIKE) || b.hasKeyword(Keyword.DOUBLE_STRIKE);
                if (aFirst && !bFirst && !b.hasKeyword(Keyword.INDESTRUCTIBLE)
                        && pw(a) > 0 && (a.hasKeyword(Keyword.DEATHTOUCH) || pw(a) >= b.getNetToughness() - b.getDamage())) {
                    continue;
                }
                // Persist (0 -1/-1 counters) / Undying (0 +1/+1 counters) return immediately on death
                if ((a.hasKeyword(Keyword.PERSIST) && a.getCounters(forge.game.card.CounterEnumType.M1M1) == 0)
                        || (a.hasKeyword(Keyword.UNDYING) && a.getCounters(forge.game.card.CounterEnumType.P1P1) == 0)) {
                    continue;
                }
                final boolean kills = pw(b) > 0 && (b.hasKeyword(Keyword.DEATHTOUCH) || pw(b) >= a.getNetToughness() - a.getDamage());
                final int v = pw(a) + Math.max(0, a.getNetToughness());
                if (kills && v > tv) { tv = v; take = a; }
            }
            if (take != null) { left.remove(take); lost += tv; }
        }
        return lost;
    }
    public static Player kill(Player me, Collection<Card> atts) {
        Player kill = null;
        final boolean[] dead = new boolean[1];
        for (Player q : opps(me)) {
            reach(me, q, atts, dead);
            if (dead[0] && !crackBack(me, q, atts) && (kill == null || q.getLife() < kill.getLife() || (q.getLife() == kill.getLife() && moreThreat(q, kill)))) { kill = q; }
        }
        return kill;
    }
    static boolean crackBack(Player me, Player dead, Collection<Card> atts) {
        int home = 0;
        for (Card c : me.getCreaturesInPlay()) {
            final boolean goes = atts.contains(c) && CombatUtil.canAttack(c, dead);
            if (goes ? c.hasKeyword(Keyword.VIGILANCE) : !c.isTapped()) { home++; }
        }
        final List<Integer> pows = new ArrayList<>();
        for (Player q : opps(me)) {
            if (q == dead) { continue; }
            for (Card c : q.getCreaturesInPlay()) {
                if (pw(c) > 0 && !c.hasKeyword(Keyword.DEFENDER)) { pows.add(pw(c)); }
            }
        }
        pows.sort(java.util.Collections.reverseOrder());
        int dmg = 0;
        for (int i = home; i < pows.size(); i++) { dmg += pows.get(i); }
        return dmg >= me.getLife();
    }
    public static Player defender(Player me, Collection<Card> atts) {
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
    public static GameEntity defender(Player me, Combat combat, Card c, Collection<Card> atts) {
        final Player d = defender(me, atts);
        if (d != null && ok(combat, c, d)) { return d; }
        Player best = null;
        for (Player q : opps(me)) {
            if (ok(combat, c, q) && (best == null || moreThreat(q, best))) { best = q; }
        }
        return best;
    }
    private static boolean ok(Combat combat, Card c, Player q) {
        return (combat == null || combat.getDefenders().contains(q)) && CombatUtil.canAttack(c, q);
    }
    public static List<Card> attackersAtMe(Combat combat, Player me) {
        final List<Card> r = new ArrayList<>();
        if (combat == null) { return r; }
        for (Card a : combat.getAttackers()) {
            if (combat.getDefenderPlayerByAttacker(a) == me) { r.add(a); }
        }
        return r;
    }
    // ---- Numerical feature queries used by Act3 ----
    public static List<SpellAbility> modes(SpellAbility sa) {
        if (sa != null && sa.getApi() == forge.game.ability.ApiType.Charm) {
            try {
                final List<forge.game.spellability.AbilitySub> ms = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
                if (!ms.isEmpty()) { return new ArrayList<>(ms); }
            } catch (RuntimeException e) { /* the play */ }
        }
        final List<SpellAbility> one = new ArrayList<>();
        one.add(sa);
        return one;
    }
    public static int ownDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            int mx = 0;
            for (SpellAbility m : modes(sa)) { int k = 0; for (SpellAbility s = m; s != null; s = s.getSubAbility()) { k += drawN(s, true); } mx = Math.max(mx, k); }
            n += mx;
            final Card h = sa.getHostCard();
            if (h != null && sa.isSpell()) {
                int copies = 1;
                for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                    for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                        if (t.getMode() != forge.game.trigger.TriggerType.SpellCast) { continue; }
                        final SpellAbility ex = t.ensureAbility();
                        if (ex == null || ex.getApi() != forge.game.ability.ApiType.CopySpellAbility) { continue; }
                        final String vc = t.getParam("ValidCard");
                        if (vc == null || h.isValid(vc.split(","), me, pc, null)) { copies++; }
                    }
                }
                for (forge.game.trigger.Trigger t : h.getTriggers()) {
                    final forge.game.trigger.TriggerType m = t.getMode();
                    final boolean self = String.valueOf(t.getParam("ValidCard")).contains("Card.Self");
                    if (!self || (m != forge.game.trigger.TriggerType.ChangesZone && m != forge.game.trigger.TriggerType.SpellCast)) { continue; }
                    if (m == forge.game.trigger.TriggerType.ChangesZone && !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { n += drawN(s, true); }
                }
                n = n * copies;
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int engineDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            final Card h = sa.getHostCard();
            if (h == null || !sa.isSpell()) { return 0; }
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.SpellCast && t.getMode() != forge.game.trigger.TriggerType.SpellCastOrCopy) { continue; }
                    final String va = t.getParam("ValidActivatingPlayer");
                    if (va != null && !(va.contains("You") || va.equals("Player"))) { continue; }
                    final String vc = t.getParam("ValidCard");
                    if (vc != null && !h.isValid(vc.split(","), me, pc, null)) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { n += drawN(s, true); }
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int deathDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            final List<Card> all = new ArrayList<>(me.getGame().getCardsIn(ZoneType.Battlefield));
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone) { continue; }
                    if (!"Battlefield".equals(t.getParam("Origin")) || !"Graveyard".equals(t.getParam("Destination"))) { continue; }
                    int per = 0;
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { per += drawN(s, true); }
                    if (per <= 0) { continue; }
                    final String vc = String.valueOf(t.getParam("ValidCard"));
                    if (!vc.contains("Creature")) { continue; }
                    final boolean mineOnlyT = vc.contains("YouCtrl");
                    int dying = 0;
                    for (Card c : all) { if (c.isCreature() && c != pc && (!mineOnlyT || c.getController() == me)) { dying++; } }
                    n += per * dying;
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int attackDraw(Player me, Card a) {
        int n = 0;
        try {
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    final forge.game.trigger.TriggerType m = t.getMode();
                    final String v;
                    if (m == forge.game.trigger.TriggerType.Attacks) { v = t.getParam("ValidCard"); }
                    else if (m == forge.game.trigger.TriggerType.AttackersDeclared && t.hasParam("ValidAttackers")) {
                        if (t.hasParam("OptionalDecider") || !a.isValid(t.getParam("ValidAttackers").split(","), me, pc, null)) { continue; }
                        for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) {
                            if (s.getApi() == forge.game.ability.ApiType.Draw && !s.hasParam("OptionalDecider")) { n += 1; }
                        }
                        continue;
                    } else if (m == forge.game.trigger.TriggerType.DamageDone && "True".equals(t.getParam("CombatDamage")) && String.valueOf(t.getParam("ValidTarget")).contains("Player")) { v = t.getParam("ValidSource"); }
                    else { continue; }
                    if (v == null || t.hasParam("OptionalDecider") || !a.isValid(v.split(","), me, pc, null)) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) {
                        if (s.hasParam("OptionalDecider")) { continue; }
                        if (s.getApi() == forge.game.ability.ApiType.Draw && String.valueOf(s.getParam("NumCards")).contains("Damage")) { n += Math.max(1, a.getNetCombatDamage()); }
                        else { n += drawN(s, true); }
                    }
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    private static int drawN(SpellAbility s, boolean mineOnly) {
        final forge.game.ability.ApiType api = s.getApi();
        if ((api == forge.game.ability.ApiType.Mill || api == forge.game.ability.ApiType.Dig) && !s.usesTargeting()) {
            final int lm = libMove(s);
            return lm >= 2 ? lm : 0;
        }
        if (api == forge.game.ability.ApiType.Venture || api == forge.game.ability.ApiType.Explore) { return 1; }
        if (api != forge.game.ability.ApiType.Draw) { return 0; }
        final String def = s.getParam("Defined");
        if (mineOnly && def != null && !def.contains("You")) { return 0; }
        try {
            final int n0 = Math.max(1, s.hasParam("NumCards") ? forge.game.ability.AbilityUtils.calculateAmount(s.getHostCard(), s.getParam("NumCards"), s) : 1);
            final String nc = String.valueOf(s.getParam("NumCards"));
            final Card h = s.getHostCard();
            if (h != null && !nc.chars().allMatch(Character::isDigit)) {
                final String sv = h.hasSVar(nc) ? String.valueOf(h.getSVar(nc)) : nc;
                if (sv.contains("Power") || sv.contains("power")) {
                    int gp = 0;
                    for (Card c : h.getController().getCreaturesInPlay()) { gp = Math.max(gp, c.getNetPower()); }
                    return Math.max(n0, Math.max(gp, Math.max(0, h.getNetPower())));
                }
            }
            return n0;
        } catch (RuntimeException e) { return 1; }
    }
    private static int libMove(SpellAbility s) {
        final forge.game.ability.ApiType api = s.getApi();
        final String d0 = s.getParam("Defined");
        if (d0 != null && !d0.equals("You")) { return 0; }
        try {
            final Card h = s.getHostCard();
            if (api == forge.game.ability.ApiType.Mill) { return Math.max(1, s.hasParam("NumCards") ? forge.game.ability.AbilityUtils.calculateAmount(h, s.getParam("NumCards"), s) : 1); }
            final int dig = Math.max(1, s.hasParam("DigNum") ? forge.game.ability.AbilityUtils.calculateAmount(h, s.getParam("DigNum"), s) : 1);
            if ("Library".equals(s.getParam("DestinationZone2"))) {
                final String cn = s.getParamOrDefault("ChangeNum", "1");
                return "All".equals(cn) ? dig : Math.min(dig, Math.max(1, forge.game.ability.AbilityUtils.calculateAmount(h, cn, s)));
            }
            return dig;
        } catch (RuntimeException e) { return 1; }
    }
    public static int landDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            final Card h = sa.getHostCard();
            if (h == null || !h.isLand()) { return 0; }
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                    final String vc = t.getParam("ValidCard");
                    if (vc == null || vc.contains("Card.Self") || !h.isValid(noCounters(vc).split(","), me, pc, null)) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { n += drawN(s, true); }
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int killDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            boolean kills = false, each = false;
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                final forge.game.ability.ApiType a = s.getApi();
                if (a == forge.game.ability.ApiType.Sacrifice || a == forge.game.ability.ApiType.SacrificeAll || a == forge.game.ability.ApiType.Destroy
                        || a == forge.game.ability.ApiType.DestroyAll || a == forge.game.ability.ApiType.DamageAll || a == forge.game.ability.ApiType.Fight) {
                    kills = true;
                    each |= String.valueOf(s.getParam("Defined")).startsWith("Player") || a == forge.game.ability.ApiType.SacrificeAll || a == forge.game.ability.ApiType.DestroyAll || a == forge.game.ability.ApiType.DamageAll;
                }
            }
            final Card h = sa.getHostCard();
            if (!kills && h != null && sa.isSpell() && h.isPermanent()) {
                for (forge.game.trigger.Trigger t : h.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) {
                        final forge.game.ability.ApiType a = s.getApi();
                        if (a == forge.game.ability.ApiType.Sacrifice || a == forge.game.ability.ApiType.SacrificeAll || a == forge.game.ability.ApiType.DestroyAll || a == forge.game.ability.ApiType.Destroy) {
                            kills = true; each |= String.valueOf(s.getParam("Defined")).startsWith("Player") || a != forge.game.ability.ApiType.Destroy;
                        }
                    }
                }
            }
            if (!kills) { return 0; }
            int per = 0;
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    final forge.game.trigger.TriggerType m = t.getMode();
                    final boolean dies = m == forge.game.trigger.TriggerType.ChangesZone && String.valueOf(t.getParam("Destination")).contains("Graveyard");
                    if (!dies && m != forge.game.trigger.TriggerType.Sacrificed && m != forge.game.trigger.TriggerType.Destroyed) { continue; }
                    if (String.valueOf(t.getParam("ValidCard")).contains("Card.Self")) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { per += drawN(s, true); }
                }
            }
            int players = 0;
            for (Player q : me.getGame().getPlayers()) { if (!q.hasLost()) { players++; } }
            n = per * (each ? Math.max(1, players) : 1);
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int etbEngineDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            final Card h = sa.getHostCard();
            if (h == null || !sa.isSpell() || !h.isPermanent()) { return 0; }
            for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                    final String vc = t.getParam("ValidCard");
                    if (vc == null || vc.contains("Card.Self") || !h.isValid(noCounters(vc).split(","), me, pc, null)) { continue; }
                    for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) { n += drawN(s, true); }
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    public static int putDraw(Player me, SpellAbility sa) {
        int n = 0;
        try {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                final forge.game.ability.ApiType api = s.getApi();
                if (api != forge.game.ability.ApiType.ChangeZone && api != forge.game.ability.ApiType.ChangeZoneAll) { continue; }
                if (!String.valueOf(s.getParam("Destination")).contains("Battlefield") || s.usesTargeting()) { continue; }
                final Card h = s.getHostCard();
                final List<Card> in = new ArrayList<>();
                final String def = s.getParam("Defined");
                if (def != null && def.startsWith("ValidGraveyard ")) {
                    in.addAll(forge.game.card.CardLists.getValidCards(me.getCardsIn(ZoneType.Graveyard), def.substring(15).split(","), me, h, s));
                } else if (api == forge.game.ability.ApiType.ChangeZoneAll && s.hasParam("ChangeType") && s.hasParam("Origin")) {
                    for (String z : s.getParam("Origin").split(",")) {
                        final ZoneType zt = ZoneType.smartValueOf(z.trim());
                        if (zt == null || zt == ZoneType.Library) { continue; }
                        in.addAll(forge.game.card.CardLists.getValidCards(me.getCardsIn(zt), s.getParam("ChangeType").split(","), me, h, s));
                    }
                }
                for (Card c : in) {
                    for (Card pc : me.getCardsIn(ZoneType.Battlefield)) {
                        for (forge.game.trigger.Trigger t : pc.getTriggers()) {
                            if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                            final String vc = t.getParam("ValidCard");
                            if (vc == null || vc.contains("Card.Self") || !c.isValid(vc.split(","), me, pc, null)) { continue; }
                            for (SpellAbility d = t.ensureAbility(); d != null; d = d.getSubAbility()) { n += drawN(d, true); }
                        }
                    }
                    for (forge.game.trigger.Trigger t : c.getTriggers()) {
                        if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !String.valueOf(t.getParam("ValidCard")).contains("Card.Self")
                                || !String.valueOf(t.getParam("Destination")).contains("Battlefield")) { continue; }
                        for (SpellAbility d = t.ensureAbility(); d != null; d = d.getSubAbility()) { n += Math.max(drawN(d, true), d.getApi() == forge.game.ability.ApiType.Draw ? 1 : 0); }
                    }
                    if (n > 200) { return n; }
                }
            }
        } catch (RuntimeException e) { return n; }
        return n;
    }
    static String noCounters(String vc) {
        if (!vc.contains("counters_")) { return vc; }
        final StringBuilder out = new StringBuilder();
        for (String alt : vc.split(",")) {
            final StringBuilder a = new StringBuilder();
            for (String part : alt.split("[+]")) { if (!part.startsWith("counters_")) { if (a.length() > 0) { a.append('+'); } a.append(part); } }
            if (out.length() > 0) { out.append(','); }
            out.append(a);
        }
        return out.toString();
    }
    static int worthOf(Card c) { return c.isCreature() ? 1 + pw(c) + Math.max(0, c.getNetToughness()) : 1 + c.getCMC(); }
    public static int[] wipe(Player me, SpellAbility sa) {
        final int[] r = new int[4];
        boolean any = false;
        try {
            final Game g = me.getGame();
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() == null) { continue; }
                if (s.getApi() == forge.game.ability.ApiType.GenericChoice) {
                    int[] best = null;
                    for (SpellAbility ch : s.getAdditionalAbilityList("Choices")) {
                        final int[] w = wipe(me, ch);
                        if (w != null && (best == null || w[1] - w[0] > best[1] - best[0])) { best = w; }
                    }
                    if (best != null) { any = true; for (int k = 0; k < 4; k++) { r[k] += best[k]; } }
                    continue;
                }
                final String api = s.getApi().name();
                final Card host = s.getHostCard();
                final List<Card> hit = new ArrayList<>();
                if (api.equals("Sacrifice") && s.hasParam("Defined") && s.getParam("Defined").startsWith("Player") && !s.usesTargeting()) {
                    for (Player q : g.getPlayers()) {
                        Card low = null;
                        for (Card c : q.getCreaturesInPlay()) { if (low == null || worthOf(c) < worthOf(low)) { low = c; } }
                        if (low != null) { hit.add(low); }
                    }
                } else if (api.equals("DestroyAll") || api.equals("SacrificeAll") || api.equals("DamageAll") || api.equals("PumpAll") || api.equals("ChangeZoneAll")) {
                    if (api.equals("ChangeZoneAll") && !(s.hasParam("Origin") && s.getParam("Origin").contains("Battlefield")
                            && !"Battlefield".equals(s.getParam("Destination")))) { continue; }
                    if (api.equals("PumpAll") && !neg(s, "NumDef")) { continue; }
                    final String valid = api.equals("ChangeZoneAll") ? s.getParamOrDefault("ChangeType", "Card") : s.getParamOrDefault("ValidCards", "");
                    if (valid.isEmpty()) { continue; }
                    final int amt = api.equals("DamageAll") ? forge.game.ability.AbilityUtils.calculateAmount(host, s.getParam("NumDmg"), s)
                        : api.equals("PumpAll") ? -forge.game.ability.AbilityUtils.calculateAmount(host, s.getParam("NumDef"), s) : 0;
                    for (Card c : forge.game.card.CardLists.getValidCards(g.getCardsIn(ZoneType.Battlefield), valid.split(","),
                            s.getActivatingPlayer() == null ? me : s.getActivatingPlayer(), host, s)) {
                        if (c == host) { continue; }
                        if (api.equals("DamageAll") || api.equals("PumpAll")) {
                            if (!c.isCreature() || amt <= 0 || c.getNetToughness() - c.getDamage() > amt) { continue; }
                        }
                        if ((api.equals("DestroyAll") || api.equals("DamageAll")) && c.hasKeyword(Keyword.INDESTRUCTIBLE)) { continue; }
                        hit.add(c);
                    }
                } else {
                    continue;
                }
                any = true;
                for (Card c : hit) {
                    final boolean ours = !isOpp(me, c.getController());
                    r[ours ? 0 : 1] += worthOf(c);
                    r[ours ? 2 : 3]++;
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return any ? r : null;
    }
    // ---- Target side classification ----
    public static final int HARM = -1, HELP = 1, UNKNOWN = 0;
    private static volatile Map<String, Integer> classTab;
    static Map<String, Integer> classTab() {
        Map<String, Integer> t = classTab;
        if (t == null) {
            synchronized (Pod.class) {
                t = classTab;
                if (t == null) {
                    t = new HashMap<>();
                    final String f = System.getProperty("ftab.pod.class", "data/models/target_classes.tsv");
                    try (BufferedReader r = Files.newBufferedReader(TabAgent.modelPath(f), StandardCharsets.UTF_8)) {
                        for (String l = r.readLine(); l != null; l = r.readLine()) {
                            final String[] p = l.split("\t", -1);
                            if (p.length < 3) { continue; }
                            final boolean h = !p[1].isEmpty(), g = !p[2].isEmpty();
                            if (h != g) { t.put(p[0], h ? HARM : HELP); }
                        }
                    } catch (java.io.IOException | RuntimeException e) {
                        System.err.println("Pod: no class table " + f + " (" + e + "): the abilities' own types decide alone");
                    }
                    classTab = t;
                }
            }
        }
        return t;
    }
    public static int tab(Card host) {
        if (host == null) { return UNKNOWN; }
        final String n = host.getName().toLowerCase();
        Integer v = classTab().get(n);
        if (v == null && n.contains(" // ")) { v = classTab.get(n.substring(0, n.indexOf(" // "))); }
        return v == null ? UNKNOWN : v;
    }
    private static boolean neg(SpellAbility sa, String p) {
        return sa.hasParam(p) && sa.getParam(p).trim().startsWith("-");
    }
    // A compensating library search (Path to Exile) does not return the removed permanent.
    static boolean mayReturnPermanent(SpellAbility s) {
        return s.getApi() == forge.game.ability.ApiType.DelayedTrigger
                || ((s.getApi() == forge.game.ability.ApiType.ChangeZone || s.getApi() == forge.game.ability.ApiType.ChangeZoneAll)
                    && "Battlefield".equals(s.getParam("Destination")) && !"Library".equals(s.getParam("Origin")));
    }

    public static int api(SpellAbility sa) {
        if (sa == null || sa.getApi() == null) { return UNKNOWN; }
        if (sa.isCurse()) { return HARM; }
        final String kw = sa.hasParam("KW") ? sa.getParam("KW") : "";
        switch (sa.getApi().name()) {
            case "DealDamage": case "Destroy": case "Sacrifice": case "Discard": case "Mill": case "LoseLife": case "Tap":
            case "Counter": case "GainControl": case "Goad": case "Poison": case "Debuff":
                return HARM;
            case "Untap": case "Protection": case "Regenerate":
                return HELP;
            case "GainLife": case "Draw":
                for (SpellAbility r = sa.getSubAbility(); r != null; r = r.getSubAbility()) {
                    final String d = r.hasParam("Defined") ? r.getParam("Defined") : "";
                    if (r.getApi() != null && d.contains("Targeted") && ("LoseLife".equals(r.getApi().name()) || "DealDamage".equals(r.getApi().name())
                            || "Discard".equals(r.getApi().name()) || "Mill".equals(r.getApi().name()) || "Sacrifice".equals(r.getApi().name()))) { return UNKNOWN; }
                }
                return HELP;
            case "Pump":
                if (neg(sa, "NumAtt") || neg(sa, "NumDef") || kw.contains("can't") || kw.contains("Defender")) { return HARM; }
                return sa.hasParam("NumAtt") || sa.hasParam("NumDef") || !kw.isEmpty() ? HELP : UNKNOWN;
            case "Animate": {
                final String akw = sa.hasParam("Keywords") ? sa.getParam("Keywords") : "";
                if (akw.contains("can't") || akw.contains("Defender")) { return HARM; }
                if (!sa.hasParam("RemoveAllAbilities") && !sa.hasParam("RemoveKeywords") && !sa.hasParam("OverwriteTypes")
                        && !sa.hasParam("Power") && !sa.hasParam("Toughness")
                        && (sa.hasParam("Abilities") || sa.hasParam("Triggers") || !akw.isEmpty())) { return HELP; }
                return UNKNOWN;
            }
            case "PutCounter": case "PutCounterAll": {
                final String ct = sa.hasParam("CounterType") ? sa.getParam("CounterType") : "";
                return ct.equals("M1M1") || ct.equals("STUN") ? HARM : ct.equals("P1P1") || ct.equals("SHIELD") ? HELP : UNKNOWN;
            }
            case "ChangeZone": {
                final String from = sa.hasParam("Origin") ? sa.getParam("Origin") : "", to = sa.hasParam("Destination") ? sa.getParam("Destination") : "";
                if (from.equals("Stack") || (from.contains("Stack") && !to.contains("Battlefield"))) { return HARM; }
                if (!from.contains("Battlefield") || to.equals("Battlefield")) { return UNKNOWN; }
                for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
                    if (mayReturnPermanent(s)) { return UNKNOWN; }
                }
                return HARM;
            }
            case "Attach": {
                final String l = sa.hasParam("AILogic") ? sa.getParam("AILogic") : "";
                return l.contains("Curse") || l.equals("KeepTapped") ? HARM : l.equals("Pump") ? HELP : UNKNOWN;
            }
            default:
                return UNKNOWN;
        }
    }
    public static int cls(SpellAbility sa) {
        if (sa != null && sa.getApi() == forge.game.ability.ApiType.Charm && sa.getSubAbility() != null) {
            for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
                final int a = api(s);
                if (a != UNKNOWN) { return a; }
            }
        }
        final int a = api(sa);
        return a != UNKNOWN || sa == null ? a : tab(sa.getHostCard());
    }
    public static boolean targetOk(Player me, SpellAbility sa, Object t) { return targetOk(me, cls(sa), t); }
    public static boolean targetOk(Player me, int cls, Object t) {
        final Player side = sideOf(t);
        if (cls == UNKNOWN || side == null) { return true; }
        return cls == HARM ? isOpp(me, side) : !isOpp(me, side);
    }
    public static boolean playOk(Player me, SpellAbility sa) {
        try {
            final List<SpellAbility> roots = sa != null && sa.getApi() == forge.game.ability.ApiType.Charm && sa.getChosenList() != null && !sa.getChosenList().isEmpty()
                    ? new ArrayList<>(sa.getChosenList()) : java.util.Collections.singletonList(sa);
            for (SpellAbility r0 : roots) {
                for (SpellAbility s = r0; s != null; s = s.getSubAbility()) {
                    final forge.game.ability.ApiType api = s.getApi();
                    if (api == forge.game.ability.ApiType.DestroyAll || api == forge.game.ability.ApiType.DamageAll
                            || api == forge.game.ability.ApiType.SacrificeAll || api == forge.game.ability.ApiType.ChangeZoneAll) {
                        return true;
                    }
                }
            }
            int harmSlots = 0, harmOk = 0;
            for (SpellAbility r0 : roots) {
                for (SpellAbility s = r0; s != null; s = s.getSubAbility()) {
                    if (!s.usesTargeting() || s.getTargetRestrictions() == null || s.getMinTargets() <= 0) { continue; }
                    final int c = cls(s);
                    if (c == UNKNOWN || sideBound(s, c)) { continue; }
                    final List<Object> cand = new ArrayList<>(s.getTargetRestrictions().getAllCandidates(s, false));
                    for (forge.game.spellability.SpellAbilityStackInstance si : me.getGame().getStack()) {
                        final SpellAbility on = si.getSpellAbility();
                        if (on != null && on != sa && s.canTarget(on)) { cand.add(on); }
                    }
                    if (cand.isEmpty()) { continue; }
                    boolean any = false;
                    for (Object t : cand) { any |= targetOk(me, c, t); }
                    if (c == HARM) {
                        harmSlots++;
                        if (any) { harmOk++; }
                    } else if (!any) {
                        return false;
                    }
                }
            }
            // For multi-target harmful spells (e.g. Decimate, Casualties of War), allow if a majority of harmful slots hit opponents
            if (harmSlots > 0 && harmOk * 2 <= harmSlots) { return false; }
        } catch (RuntimeException e) {
            return true;
        }
        return true;
    }
    static boolean sideBound(SpellAbility s, int c) {
        try {
            final Card h = s.getHostCard();
            if (h != null && h.isAura() && s.getApi() != null && "Attach".equals(s.getApi().name())) {
                for (forge.game.keyword.KeywordInterface k : h.getKeywords()) {
                    final String o = String.valueOf(k.getOriginal());
                    if (!o.startsWith("Enchant:")) { continue; }
                    final boolean opp = o.contains("OppCtrl") || o.contains("YouDontCtrl"), own = o.contains("YouCtrl") && !o.contains("YouDontCtrl");
                    if (c == HELP ? opp : own) { return true; }
                }
            }
        } catch (RuntimeException e) { /* fall through */ }
        final String[] v = s.getTargetRestrictions().getValidTgts();
        if (v == null || v.length == 0) { return false; }
        for (String t : v) {
            final boolean opp = t.contains("Opp") || t.contains("YouDontCtrl"), own = t.contains("YouCtrl") || t.equals("You") || t.contains("YouOwn");
            if (c == HELP ? !opp : !own) { return false; }
        }
        return true;
    }
    public static <T> List<T> filter(Player me, SpellAbility sa, List<T> cand) {
        final int c = cls(sa);
        if (c == UNKNOWN) { return cand; }
        final List<T> r = new ArrayList<>();
        for (T t : cand) {
            if (targetOk(me, c, t)) { r.add(t); }
        }
        return r.isEmpty() ? cand : r;
    }
    public static double teamScore(Game g, Player me, java.util.function.ToDoubleFunction<Player> seatScore) {
        if (mode(g) != Mode.TEAMS) { return seatScore.applyAsDouble(me); }
        double sum = 0;
        int n = 0;
        for (Player q : g.getRegisteredPlayers()) {
            if (q != me && me.isOpponentOf(q)) { continue; }
            n++;
            if (!q.hasLost() && g.getPlayers().contains(q)) { sum += seatScore.applyAsDouble(q); }
        }
        return n == 0 ? seatScore.applyAsDouble(me) : sum / n;
    }
    public static int commanderTax(Player me, Card commander) { return 2 * me.getCommanderCast(commander); }
}

/**
 * [FTAB 2026-11-13] A gradient-boosted tree ensemble in plain Java (no native library): reads the text dump written
 * by rl/ftab/train.py export (from LightGBM) and evaluates it. Immutable after load; shared by every game thread.
 *
 * File: line 1 "ftab-trees 2 <features> <trees> <nodes>", line 2 the feature names (tab separated; the caller checks
 * them against its own list with require()), then one line per node "feature threshold left right value missing"
 * (feature -1 = leaf with that value; left / right = node indices; a row goes left when x[feature] <= threshold;
 * missing = where a NaN goes: 0 = it is read as 0.0, 1 = left, 2 = right, as LightGBM does), then "roots" + the root
 * index of every tree. Output = sigmoid(sum of leaf values).
 *   java Trees MODEL TESTFILE   self-test: TESTFILE = float32 rows of features + the expected probability
 */
final class Trees {
    final int[] roots;
    final double[] val;
    /** DFS pre-order flat walk arrays: left child of n is always n + 1; right[n] is right child;
     *  feat[n] = -1 for leaf else feature index with bit 31 set when NaN goes left. */
    private final int[] feat;
    private final int[] right;
    private final float[] fthr;
    public final String[] names;
    public final int nFeatures;
    public final String path;

    private static final Map<String, Trees> CACHE = new ConcurrentHashMap<>();

    public static Trees get(String path) {
        return CACHE.computeIfAbsent(path, Trees::new);
    }

    private Trees(String path) {
        this.path = path;
        try (BufferedReader r = Files.newBufferedReader(TabAgent.modelPath(path), StandardCharsets.UTF_8)) {
            String[] h = r.readLine().trim().split(" ");
            if (!h[0].equals("ftab-trees")) { throw new IllegalArgumentException("not a tree file"); }
            nFeatures = Integer.parseInt(h[2]);
            final int nt = Integer.parseInt(h[3]), nn = Integer.parseInt(h[4]);
            names = r.readLine().split("\t");
            if (names.length != nFeatures) { throw new IllegalArgumentException(path + ": " + names.length + " names for " + nFeatures + " features"); }
            final double[] rawVal = new double[nn];
            final int[] rawFeat = new int[nn], rawLf = new int[nn], rawRg = new int[nn];
            final float[] rawThr = new float[nn];
            for (int i = 0; i < nn; i++) {
                String[] p = r.readLine().split(" ");
                final int ft = Integer.parseInt(p[0]);
                final double th = Double.parseDouble(p[1]);
                rawLf[i] = Integer.parseInt(p[2]);
                rawRg[i] = Integer.parseInt(p[3]);
                rawVal[i] = Double.parseDouble(p[4]);
                final byte ms = p.length > 5 ? Byte.parseByte(p[5]) : 0;
                final boolean missLeft = ms == 1 || (ms != 2 && 0.0 <= th);
                rawFeat[i] = ft < 0 ? -1 : (ft | (missLeft ? 0x80000000 : 0));
                float f = (float) th;
                if (f > th) { f = Math.nextDown(f); }
                rawThr[i] = f;
            }
            String[] rt = r.readLine().trim().split(" ");
            final int[] rawRoots = new int[nt];
            for (int i = 0; i < nt; i++) { rawRoots[i] = Integer.parseInt(rt[i + 1]); }
            // Reorder each tree into DFS pre-order so leftChild(n) == n + 1 and tree nodes are L1-contiguous
            val = new double[nn];
            feat = new int[nn];
            right = new int[nn];
            fthr = new float[nn];
            roots = new int[nt];
            final int[] cur = {0};
            for (int t = 0; t < nt; t++) {
                roots[t] = packDfs(rawRoots[t], rawFeat, rawLf, rawRg, rawVal, rawThr, cur);
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("cannot read " + path + ": " + e, e);
        }
        // Pack only large ensembles whose two missing-value columns fit in ten bits.
        Ranked plan = nFeatures <= 512 && roots.length >= 512 ? new Ranked() : null;
        ranked = plan != null && plan.compile() ? plan : null;
    }

    private int packDfs(int oldIdx, int[] rawFeat, int[] rawLf, int[] rawRg, double[] rawVal, float[] rawThr, int[] cur) {
        final int idx = cur[0]++;
        feat[idx] = rawFeat[oldIdx];
        val[idx] = rawVal[oldIdx];
        fthr[idx] = rawThr[oldIdx];
        if (rawFeat[oldIdx] != -1) {
            packDfs(rawLf[oldIdx], rawFeat, rawLf, rawRg, rawVal, rawThr, cur);
            right[idx] = packDfs(rawRg[oldIdx], rawFeat, rawLf, rawRg, rawVal, rawThr, cur);
        }
        return idx;
    }

    /** the model must have been trained on exactly this feature list, in this order */
    public Trees require(String[] expected) {
        if (names.length > expected.length) {
            throw new IllegalArgumentException(path + " has " + names.length + " features, the code has " + expected.length);
        }
        // a model trained on an earlier, shorter list is fine when its names are the FIRST names of the code's list
        for (int i = 0; i < names.length; i++) {
            if (!names[i].equals(expected[i])) {
                throw new IllegalArgumentException(path + " feature " + i + ": model " + names[i] + ", code " + expected[i]);
            }
        }
        return this;
    }

    public double raw(float[] x) {
        final int[] ft = feat, rg = right;
        final float[] th = fthr;
        final double[] vl = val;
        double s = 0;
        for (int root : roots) {
            int n = root, f;
            while ((f = ft[n]) != -1) {
                n = (f >= 0 ? (x[f] <= th[n]) : !(x[f & 0x7fffffff] > th[n])) ? (n + 1) : rg[n];
            }
            s += vl[n];
        }
        return s;
    }

    /** [ALLFMT 11-14] null for every model except a u2 step model: Act3 fills its appended M3 columns of the row in place
     *  before the walk (Act3.of installs it once per model; models without the column m3_fmt never get one) */
    public volatile java.util.function.Consumer<float[]> pre;

    public double prob(float[] x) {
        final java.util.function.Consumer<float[]> p = pre;
        if (p != null) { p.accept(x); }
        return 1.0 / (1.0 + Math.exp(-raw(x)));
    }

    // Reuse the result of every split on a feature while its value is unchanged.
    // The rank counts model thresholds strictly below x. Thus x <= threshold[j]
    // iff rank <= j, with separate NaN ranks for the two missing directions.
    private final class Ranked {
        final float[][] cuts = new float[nFeatures][];
        final int[] nodes = new int[feat.length];

        boolean compile() {
            int[] counts = new int[nFeatures];
            for (int f : feat) {
                if (f != -1) { counts[f & Integer.MAX_VALUE]++; }
            }
            for (int i = 0; i < nFeatures; i++) { cuts[i] = new float[counts[i]]; }
            for (int i = 0; i < feat.length; i++) {
                if (feat[i] == -1) { continue; }
                int f = feat[i] & Integer.MAX_VALUE;
                if (Float.isNaN(fthr[i])) { return false; }
                cuts[f][--counts[f]] = fthr[i] == 0 ? 0 : fthr[i];
            }
            for (int f = 0; f < cuts.length; f++) {
                float[] a = cuts[f];
                Arrays.sort(a);
                int size = 0;
                for (float t : a) {
                    if (size == 0 || a[size - 1] != t) { a[size++] = t; }
                }
                if (size > 2048) { return false; }
                cuts[f] = Arrays.copyOf(a, size);
            }
            for (int i = 0; i < feat.length; i++) {
                if (feat[i] == -1) { continue; }
                int jump = right[i] - i;
                if (jump < 1 || jump >= 2048) { return false; }
                int f = feat[i] & Integer.MAX_VALUE;
                int cut = Arrays.binarySearch(cuts[f], fthr[i] == 0 ? 0 : fthr[i]);
                // High 11 bits hold the right offset (zero marks a leaf), then
                // 11 threshold bits and 10 feature bits. Left is always n + 1.
                nodes[i] = (jump << 21) | (cut << 10) | (feat[i] < 0 ? f + nFeatures : f);
            }
            return true;
        }

        final ThreadLocal<Ranks> worker = ThreadLocal.withInitial(Ranks::new);

        final class Ranks {
            final float[] previous = new float[nFeatures];
            final int[] codes = new int[nFeatures * 2];
            boolean initialized;
            final int[][] saved = new int[64][];
            final double[] values = new double[saved.length];

            double score(float[] x) {
                for (int f = 0; f < nFeatures; f++) {
                    float v = x[f];
                    if (initialized && previous[f] == v) { continue; }
                    previous[f] = v;
                    if (Float.isNaN(v)) {
                        codes[f] = 2048;
                        codes[f + nFeatures] = 0;
                    } else {
                        float[] a = cuts[f];
                        int lo = 0, hi = a.length;
                        while (lo < hi) {
                            int mid = (lo + hi) >>> 1;
                            if (v > a[mid]) { lo = mid + 1; } else { hi = mid; }
                        }
                        codes[f] = codes[f + nFeatures] = lo;
                    }
                }
                initialized = true;
                // A sibling may have different floats in exactly the same split
                // intervals. Compare every rank before reusing its ordered sum.
                int h = Arrays.hashCode(codes);
                int slot = (h ^ (h >>> 16)) & (saved.length - 1);
                if (Arrays.equals(saved[slot], codes)) { return values[slot]; }
                double sum = 0;
                for (int root : roots) {
                    int n = root, node;
                    while ((node = nodes[n]) != 0) {
                        n += codes[node & 1023] <= ((node >>> 10) & 2047) ? 1 : node >>> 21;
                    }
                    sum += val[n];
                }
                if (saved[slot] == null) { saved[slot] = new int[codes.length]; }
                System.arraycopy(codes, 0, saved[slot], 0, codes.length);
                values[slot] = sum;
                return sum;
            }
        }
    }

    private final Ranked ranked;

    /** Batched L2-cache-friendly evaluation across multiple candidate rows (bit-for-bit identical to calling prob(x) per row). */
    public void probBatch(float[][] xs, double[] out) {
        final int m = xs.length;
        if (m == 0) { return; }
        final java.util.function.Consumer<float[]> p = pre;
        if (p != null) {
            for (int r = 0; r < m; r++) { p.accept(xs[r]); }
        }
        if (ranked != null) {
            Ranked.Ranks scores = ranked.worker.get();
            for (int r = 0; r < m; r++) {
                double sum = xs[r].length < nFeatures ? raw(xs[r]) : scores.score(xs[r]);
                out[r] = 1.0 / (1.0 + Math.exp(-sum));
            }
            return;
        }
        if (m == 1) {
            out[0] = 1.0 / (1.0 + Math.exp(-raw(xs[0])));
            return;
        }
        final int[] ft = feat, rg = right, rt = roots;
        final float[] th = fthr;
        final double[] vl = val;
        java.util.Arrays.fill(out, 0.0);
        final int nt = rt.length;
        for (int b = 0; b < nt; b += 64) {
            final int end = Math.min(nt, b + 64);
            for (int r = 0; r < m; r++) {
                final float[] x = xs[r];
                double s = out[r];
                for (int t = b; t < end; t++) {
                    int n = rt[t], f;
                    while ((f = ft[n]) != -1) {
                        n = (f >= 0 ? (x[f] <= th[n]) : !(x[f & 0x7fffffff] > th[n])) ? (n + 1) : rg[n];
                    }
                    s += vl[n];
                }
                out[r] = s;
            }
        }
        for (int r = 0; r < m; r++) {
            out[r] = 1.0 / (1.0 + Math.exp(-out[r]));
        }
    }

    public static void main(String[] a) throws Exception {
        Trees t = get(a[0]);
        final int nf = t.nFeatures;
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(Paths.get(a[1]))).order(ByteOrder.LITTLE_ENDIAN);
        int n = b.remaining() / (4 * (nf + 1));
        double worst = 0;
        float[] x = new float[nf];
        int nan = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < nf; j++) {
                x[j] = b.getFloat();
                if (x[j] != x[j]) { nan++; }
            }
            double want = b.getFloat();
            worst = Math.max(worst, Math.abs(want - t.prob(x)));
        }
        double s = 0;
        for (int i = 0; i < 100000; i++) { s += t.prob(x); }
        long t1 = System.nanoTime();
        for (int i = 0; i < 100000; i++) { s += t.prob(x); }
        long per = (System.nanoTime() - t1) / 100000;
        System.out.println("TREES rows=" + n + " features=" + nf + " trees=" + t.roots.length + " nodes=" + t.val.length + " missing_values=" + nan
                + " max_abs_diff=" + worst + " ns_per_eval=" + per + " " + (worst < 1e-5 ? "OK" : "MISMATCH") + (s < 0 ? "" : ""));
    }
}

final class ObsEncoder {
    private ObsEncoder() { }

    public static final int STACK_ID0 = 1_000_000;

    public static int rel(Game g, Player me, Player other) {
        List<Player> all = g.getRegisteredPlayers();
        int n = all.size();
        return ((all.indexOf(other) - all.indexOf(me)) % n + n) % n;
    }

    public static String ref(Game g, Player me, GameObject o) {
        if (o instanceof Player) { return "p" + rel(g, me, (Player) o); }
        if (o instanceof Card) { return String.valueOf(((Card) o).getId()); }
        if (o instanceof SpellAbility) {
            SpellAbility sa = (SpellAbility) o;
            for (SpellAbilityStackInstance si : g.getStack()) {
                if (si.getSpellAbility() == sa) { return String.valueOf(STACK_ID0 + si.getId()); }
            }
            if (sa.getHostCard() != null) { return String.valueOf(sa.getHostCard().getId()); }
        }
        return null;
    }

    public static long abilityKey(SpellAbility sa) {
        try {
            forge.game.CardTraitBase t = sa;
            String prefix = "A:";
            if (sa.isTrigger() && sa.getTrigger() != null) {
                t = sa.getTrigger();
                prefix = "T:";
            }
            String s;
            if (t.getKeyword() != null) {
                s = "K:" + t.getKeyword().getOriginal();
            } else {
                java.util.Map<String, String> m = t.getOriginalMapParams();
                if (m == null || m.isEmpty()) { return 0L; }
                StringBuilder b = new StringBuilder(prefix);
                boolean f = true;
                for (String k : new java.util.TreeSet<>(m.keySet())) {
                    if (!f) { b.append('|'); }
                    f = false;
                    b.append(k).append('=').append(m.get(k));
                }
                s = b.toString();
            }
            return crc32(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** java.util.zip.CRC32's value: that class is native code, which the WebAssembly engine does not have. */
    static long crc32(byte[] bytes) {
        int c = -1;
        for (byte b : bytes) {
            c ^= b & 0xff;
            for (int i = 0; i < 8; i++) { c = (c >>> 1) ^ (0xEDB88320 & -(c & 1)); }
        }
        return ~c & 0xffffffffL;
    }

    public static String name(Card c) {
        return c.isToken() ? "token:" + c.getName() : c.getName();
    }
}
