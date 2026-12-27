package rl.play;

import forge.ai.AiCostDecision;
import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilMana;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayment;
import forge.game.cost.CostTap;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [CLEAN10 11-15] FLAGAUDIT priority 1: a spell judged castable (ComputerUtilMana.canPayManaCost, the payer's TEST mode) whose
 * real payment then failed - "Didn't find what to pay for {W}" (c0197 g1973 Morska with Simic Growth Chamber + Sungrass Prairie,
 * c0146 g1463 Terra with Graven Cairns / Sunscorched Divide, c0145 g1457 Trostani with Sungrass Prairie). The test mode adds a
 * filter land's activation cost to the rest of the cost and pays it from any later source; the real mode must float that
 * activation first and picks the feeding source by a per-colour count that ignores a karoo's second mana and counts other
 * filters as sources - so it gives up although a payment exists.
 *
 * Here, right before the payment of a cast (targets chosen, the card on the stack), when the cost can NOT be covered by
 * plain one-mana sources alone but CAN be covered once multi-mana sources (karoos) and filters ({1},{T}: two mana) are used,
 * the plan is executed: the chosen plain sources and karoos make their mana, then each filter is activated with its own cost
 * paid from that floating mana (the colours the plan reserved for it: OurAi.chooseManaFromPool), and Forge's payer then pays
 * the spell from the pool. Any doubt (X, Phyrexian, snow, restricted mana, special producers, mana triggers, convoke /
 * improvise / delve ...) = no plan, Forge's own payment as before. -Dpayplan=off disables it.
 */
final class PayPlan {
    private PayPlan() { }

    static final boolean ON = !"off".equals(System.getProperty("payplan", "on"));
    static final boolean DEBUG = "1".equals(System.getProperty("paydbg", "0"));
    static final boolean FLOAT_ALL = "all".equals(System.getProperty("payfloat"));
    /** plans executed / plans that left the spell unpaid (counted where the cast fails) / casts examined */
    public static final AtomicLong PLANNED = new AtomicLong(), EXAMINED = new AtomicLong();
    /** colours OurAi.chooseManaFromPool takes first while a filter's own cost is paid from the pool */
    static final ThreadLocal<Deque<Byte>> PREF = new ThreadLocal<>();

    static final byte[] WUBRG = {ManaAtom.WHITE, ManaAtom.BLUE, ManaAtom.BLACK, ManaAtom.RED, ManaAtom.GREEN};

    /** one way to use one mana ability */
    static final class Opt {
        SpellAbility ma;
        byte[] out;            // the mana it makes (one byte per mana)
        String express;        // express choice for combo / any (null: fixed)
        List<ManaCostShard> cost = new ArrayList<>();   // its own mana cost (filters)
        boolean restricted;    // its mana may pay the spell only (a restriction it meets), never a filter's cost
        boolean filter() { return !cost.isEmpty(); }
    }

    /** a host card: its simple one-mana options (any one of them) and its complex options (karoo / filter) */
    static final class Host {
        Card c;
        List<Opt> simple = new ArrayList<>();
        List<Opt> complex = new ArrayList<>();
        byte simpleMask() { byte m = 0; for (Opt o : simple) { m |= o.out[0]; } return m; }
        boolean simpleRestricted() { for (Opt o : simple) { if (o.restricted) { return true; } } return false; }
    }

    /** a mana unit of the matching: a fixed colour (pool / complex output) or a simple host (any colour of its mask) */
    static final class Unit {
        byte mask;
        boolean fromFilter;
        boolean restricted;
        Host host;             // simple host (null: fixed)
        Opt from;              // complex option that made it (null: pool / simple)
        Unit(byte m, boolean f, Host h, Opt o) { mask = m; fromFilter = f; host = h; from = o; }
    }

    static final class Demand {
        ManaCostShard shard;
        Opt forFilter;         // null: the spell
        Demand(ManaCostShard s, Opt f) { shard = s; forFilter = f; }
    }

    static boolean canPay(ManaCostShard s, byte mask) {
        for (int b = 0; b < 8; b++) {
            final byte c = (byte) (1 << b);
            if ((mask & c) != 0 && s.canBePaidWithManaOfColor(c)) { return true; }
        }
        return false;
    }

    static List<ManaCostShard> shards(ManaCostBeingPaid m) {
        final List<ManaCostShard> l = new ArrayList<>();
        for (ManaCostShard s : m.getDistinctShards()) {
            final int n = m.getUnpaidShards(s);
            for (int i = 0; i < n; i++) { l.add(s); }
        }
        return l;
    }

    static boolean plainShard(ManaCostShard s) {
        return !s.isPhyrexian() && !s.isSnow() && !s.isOr2Generic() && s != ManaCostShard.X && s != ManaCostShard.COLORED_X;
    }

    /** the options of one mana ability, or null when it is not plannable */
    static List<Opt> options(SpellAbility ma, Player ai, SpellAbility forSa) {
        try {
            if (ma.getSubAbility() != null) { return null; }
            final AbilityManaPart mp = ma.getManaPart();
            if (mp == null || mp.isSpecialMana()) { return null; }
            final String restr = mp.getManaRestrictions();
            final boolean restricted = restr != null && !restr.isEmpty();
            // [CLEAN10] restricted mana (Commodore Guff's Wizards: 'only to cast a planeswalker spell'): a unit for this spell when it
            // meets the restriction, never for a filter's cost; no mana for this spell otherwise
            if (restricted && (forSa == null || !mp.meetsManaRestrictions(forSa))) { return new ArrayList<>(); }
            if (ma.getRestrictions() != null && ma.getRestrictions().getActivator() != null && !"You".equals(ma.getRestrictions().getActivator())) { return null; }
            final Cost cost = ma.getPayCosts();
            if (cost == null || !cost.hasTapCost()) { return null; }
            final List<ManaCostShard> own = new ArrayList<>();
            for (CostPart p : cost.getCostParts()) {
                if (p instanceof CostTap) { continue; }
                if (p instanceof CostPartMana) {
                    final ManaCostBeingPaid m = new ManaCostBeingPaid(((CostPartMana) p).getMana());
                    for (ManaCostShard s : shards(m)) { if (!plainShard(s)) { return null; } own.add(s); }
                    continue;
                }
                return null;
            }
            final String a = ma.getParamOrDefault("Amount", "1");
            if (a.isEmpty() || !a.chars().allMatch(Character::isDigit)) { return null; }
            final int amount = Integer.parseInt(a);
            if (amount < 1 || amount > 3) { return null; }
            final String prod = mp.getOrigProduced().trim();
            final List<Opt> r = new ArrayList<>();
            if (prod.startsWith("Combo ")) {
                if (prod.contains("Chosen") || prod.contains("ColorID") || prod.contains("Different") || prod.contains("ColorIdentity") || prod.contains("Spire")) { return null; }
                final String[] cs = mp.getComboColors(ma).trim().split("\\s+");
                final byte[] colors = new byte[cs.length];
                for (int i = 0; i < cs.length; i++) { colors[i] = ManaAtom.fromName(cs[i]); if (colors[i] == 0) { return null; } }
                // every multiset of 'amount' colours
                final List<byte[]> sets = new ArrayList<>();
                multisets(colors, amount, 0, new byte[amount], 0, sets);
                for (byte[] s : sets) {
                    final Opt o = new Opt();
                    o.ma = ma; o.out = s; o.cost = own; o.restricted = restricted;
                    final StringBuilder e = new StringBuilder();
                    for (byte b : s) { e.append(e.length() == 0 ? "" : " ").append(forge.card.MagicColor.toShortString(b)); }
                    o.express = e.toString();
                    r.add(o);
                }
                return r;
            }
            if (prod.equals("Any")) {
                if (amount != 1) { return null; }
                for (byte b : WUBRG) {
                    final Opt o = new Opt();
                    o.restricted = restricted; o.ma = ma; o.out = new byte[]{b}; o.cost = own; o.express = forge.card.MagicColor.toShortString(b);
                    r.add(o);
                }
                return r;
            }
            final String[] toks = prod.split("\\s+");
            final byte[] out = new byte[toks.length * amount];
            int k = 0;
            for (int i = 0; i < amount; i++) {
                for (String t : toks) {
                    if (t.length() != 1) { return null; }
                    final byte b = ManaAtom.fromName(t.charAt(0));
                    if (b == 0) { return null; }
                    out[k++] = b;
                }
            }
            final Opt o = new Opt();
            o.ma = ma; o.out = out; o.cost = own; o.restricted = restricted;
            r.add(o);
            return r;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void multisets(byte[] colors, int n, int from, byte[] cur, int k, List<byte[]> out) {
        if (k == n) { out.add(cur.clone()); return; }
        for (int i = from; i < colors.length; i++) { cur[k] = colors[i]; multisets(colors, n, i, cur, k + 1, out); }
    }

    /** max matching demands -> units; match[d] = unit index or -1. Returns the matched count. */
    static int match(List<Demand> ds, List<Unit> us, int[] match) {
        final int[] owner = new int[us.size()];
        Arrays.fill(owner, -1);
        Arrays.fill(match, -1);
        int n = 0;
        for (int d = 0; d < ds.size(); d++) {
            if (augment(d, ds, us, owner, match, new boolean[us.size()])) { n++; }
        }
        return n;
    }

    static boolean augment(int d, List<Demand> ds, List<Unit> us, int[] owner, int[] match, boolean[] seen) {
        final Demand dm = ds.get(d);
        for (int u = 0; u < us.size(); u++) {
            if (seen[u]) { continue; }
            final Unit un = us.get(u);
            if (dm.forFilter != null && (un.fromFilter || un.restricted || un.from == dm.forFilter)) { continue; }
            if (!canPay(dm.shard, un.mask)) { continue; }
            seen[u] = true;
            if (owner[u] < 0 || augment(owner[u], ds, us, owner, match, seen)) {
                owner[u] = d;
                match[d] = u;
                return true;
            }
        }
        return false;
    }

    /** the spell's mana cost now (cost adjustments, commander tax ...), null when it is not plannable */
    static List<ManaCostShard> spellCost(Player ai, SpellAbility sa) {
        final Cost cost = sa.getPayCosts();
        if (cost == null || !cost.hasManaCost()) { return null; }
        if (sa.getMayPlay() != null && sa.getMayPlay().hasParam("MayPlayIgnoreColor")) { return null; }
        final Card h = sa.getHostCard();
        if (h == null) { return null; }
        if (h.hasKeyword(Keyword.CONVOKE) || h.hasKeyword(Keyword.ASSIST)
                || h.hasKeyword(Keyword.EMERGE) || h.hasKeyword(Keyword.OFFERING) || h.hasConverge()
                || sa.hasParam("TapCreaturesForMana") || (sa.getMaxWaterbend() != null && sa.getMaxWaterbend() > 0)) { return null; }
        final ManaCostBeingPaid adj = ComputerUtilMana.calculateManaCost(cost, sa, ai, true, 0, false);
        final List<ManaCostShard> l = shards(adj);
        for (ManaCostShard s : l) { if (!plainShard(s)) { return null; } }
        // improvise / delve pay generic mana only (c0197 g1973: Inspiring Statuary gave Morska {G}{W}{U} improvise)
        if ((h.hasKeyword(Keyword.IMPROVISE) || h.hasKeyword(Keyword.DELVE)) && adj.getGenericManaAmount() > 0) { return null; }
        return l.isEmpty() ? null : l;
    }

    /** a "taps for mana" trigger or a mana replacement anywhere: the plan's arithmetic would be wrong */
    static boolean manaEffects(Game game) {
        final List<Card> scan = new ArrayList<>();
        for (Card c : game.getCardsIn(ZoneType.Battlefield)) { scan.add(c); }
        for (Card c : game.getCardsIn(ZoneType.Command)) { scan.add(c); }
        for (Card c : scan) {
            for (forge.game.trigger.Trigger t : c.getTriggers()) {
                if (t.getMode() == forge.game.trigger.TriggerType.TapsForMana) { return true; }
            }
            for (forge.game.replacement.ReplacementEffect r : c.getReplacementEffects()) {
                if (r.getMode() == forge.game.replacement.ReplacementType.ProduceMana) { return true; }
            }
        }
        return false;
    }

    /**
     * Called inside the cast (ComputerUtil.handlePlayingSpellAbility's target step), before Forge pays. Returns true when a
     * plan was executed (the needed mana now floats).
     */
    public static final AtomicLong VETOED = new AtomicLong();

    /**
     * [CLEAN10 11-15] replay c10_rp2187 (fint_37c) HARD pay_failed_repeat: Jace, Architect of Thought ({2}{U}{U}) listed with Island,
     * Island, Skycloud Expanse ({1},{T}: {W}{U}) untapped = 3 mana at most; Forge's test-mode payer called it payable, the real payer
     * failed 24 times. True only when every untapped mana source of mine is plannable here (no unknown producer, nothing in hand
     * that makes mana, no restricted pool mana, no mana triggers) and no plan covers the cost: then the play is surely unpayable.
     */
    static final ThreadLocal<Boolean> FOUND = ThreadLocal.withInitial(() -> Boolean.FALSE), UNPRICED = ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** [CLEAN14] LEAD review 20 (review43z_t0 g2 s0: Shabraz {3}{W}{U} never offered with Skycloud Expanse + Island + Sol Ring + Azorius
     *  Signet - Forge's test payer does not chain Sol Ring into two filters): this model FINDS a payment (the plan prefloat executes) */
    public static boolean plannable(Player ai, SpellAbility sa) {
        // the model's filters may feed each other in a circle: a plan needs real mana first (the pool, or a source whose ability costs no
        // mana - c12.pay.filters_without_source: Cascade Bluffs + Darkwater Catacombs + Arcane Signet alone pay nothing)
        boolean seed = ai.getManaPool().totalMana() > 0;
        for (Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            if (seed) { break; }
            for (SpellAbility ma : c.getManaAbilities()) {
                final forge.game.cost.Cost mc = ma.getPayCosts();
                if (mc == null || mc.hasManaCost()) { continue; }
                ma.setActivatingPlayer(ai);
                if (ma.canPlay()) { seed = true; break; }
            }
        }
        if (!seed) { return false; }
        FOUND.set(Boolean.FALSE); UNPRICED.set(Boolean.FALSE);
        try { provablyUnpayable(ai, sa); } catch (RuntimeException e) { return false; }
        return FOUND.get() && !UNPRICED.get();   // a source priced as 'any mana' (Arcane Signet without a commander) is no proof
    }
    public static boolean provablyUnpayable(Player ai, SpellAbility sa) {
        if (!ON || ai == null || sa == null) { return false; }
        try {
            final List<ManaCostShard> need = spellCost(ai, sa);
            if (need == null) { if (DEBUG) { System.out.println("PAYVETO no-verdict r2 " + sa.getHostCard()); } return false; }
            // mana abilities usable FROM the hand (Simian Spirit Guide): no verdict (a land in hand is no source now - c10_sd0236l g2368)
            for (Card c : ai.getCardsIn(ZoneType.Hand)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    if (ma.getRestrictions() != null && ma.getRestrictions().getZone() == ZoneType.Hand) { if (DEBUG) { System.out.println("PAYVETO no-verdict r3 " + sa.getHostCard()); } return false; }
                }
            }
            final List<Host> hosts = new ArrayList<>();
            boolean anyComplex = false;
            for (Card c : ai.getCardsIn(ZoneType.Battlefield)) {
                if (c.getManaAbilities().isEmpty()) { continue; }
                final Host h = new Host();
                h.c = c;
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(ai);
                    if (!ma.canPlay()) { continue; }
                    if (c == sa.getHostCard()) { if (DEBUG) { System.out.println("PAYVETO no-verdict r4 " + sa.getHostCard()); } return false; }
                    List<Opt> os = options(ma, ai, sa);
                    if (os == null) {
                        UNPRICED.set(Boolean.TRUE);
                        // a source this model cannot price: counted as its amount of mana of ANY type, able to pay anything (an upper bound)
                        final String am = ma.getParamOrDefault("Amount", "1");
                        if (am.isEmpty() || !am.chars().allMatch(Character::isDigit) || Integer.parseInt(am) > 3) { if (DEBUG) { System.out.println("PAYVETO no-verdict r5 " + sa.getHostCard()); } return false; }
                        os = new ArrayList<>();
                        final Opt o = new Opt();
                        o.ma = ma;
                        o.out = new byte[Integer.parseInt(am)];
                        for (int k = 0; k < o.out.length; k++) { o.out[k] = (byte) (ManaAtom.WHITE | ManaAtom.BLUE | ManaAtom.BLACK | ManaAtom.RED | ManaAtom.GREEN | ManaAtom.COLORLESS); }
                        os.add(o);
                    }
                    for (Opt o : os) {
                        if (o.out.length == 1 && !o.filter()) { h.simple.add(o); } else { h.complex.add(o); anyComplex = true; }
                    }
                }
                if (!h.simple.isEmpty() || !h.complex.isEmpty()) { hosts.add(h); }
            }
            if (!anyComplex) { if (DEBUG) { System.out.println("PAYVETO no-verdict r6 " + sa.getHostCard()); } return false; }           // plain sources only: Forge's payer and its test agree
            final List<Unit> pool = new ArrayList<>();
            for (Mana m : ai.getManaPool()) {
                if (m.isRestricted()) { if (DEBUG) { System.out.println("PAYVETO no-verdict r7 " + sa.getHostCard()); } return false; }
                pool.add(new Unit(m.getColor() == 0 ? (byte) ManaAtom.COLORLESS : m.getColor(), false, null, null));
            }
            if (manaEffects(ai.getGame())) { if (DEBUG) { System.out.println("PAYVETO no-verdict r8 " + sa.getHostCard()); } return false; }
            final List<Demand> spell = new ArrayList<>();
            for (ManaCostShard s : need) { spell.add(new Demand(s, null)); }
            {
                final List<Unit> us = new ArrayList<>(pool);
                for (Host h : hosts) { if (!h.simple.isEmpty()) { { final Unit su = new Unit(h.simpleMask(), false, h, null); su.restricted = h.simpleRestricted(); us.add(su); } } }
                if (match(spell, us, new int[spell.size()]) == spell.size()) { FOUND.set(Boolean.TRUE); if (DEBUG) { System.out.println("PAYVETO no-verdict r9 " + sa.getHostCard() + " need " + need + " hosts " + dump(hosts)); } return false; }
            }
            final List<Host> cx = new ArrayList<>();
            for (Host h : hosts) { if (!h.complex.isEmpty()) { cx.add(h); } }
            if (cx.size() > 8) { if (DEBUG) { System.out.println("PAYVETO no-verdict r10 " + sa.getHostCard()); } return false; }
            final long[] nodes = {0};
            for (int k = 1; k <= cx.size(); k++) {
                if (search(cx, 0, k, new Opt[cx.size()], hosts, pool, spell, nodes)) { FOUND.set(Boolean.TRUE); if (DEBUG) { System.out.println("PAYVETO no-verdict r11 " + sa.getHostCard() + " need " + need + " hosts " + dump(hosts)); } return false; }
                if (nodes[0] > 20000) { if (DEBUG) { System.out.println("PAYVETO no-verdict r12 " + sa.getHostCard()); } return false; }   // search cut: no verdict
            }
            VETOED.incrementAndGet();
            if (DEBUG) { System.out.println("PAYPLAN unpayable " + sa.getHostCard() + " need " + need); }
            return true;
        } catch (RuntimeException e) { if (DEBUG) { System.out.println("PAYVETO no-verdict r13 " + sa.getHostCard()); } return false; }
    }

    static String dump(List<Host> hosts) {
        final StringBuilder b = new StringBuilder();
        for (Host h : hosts) {
            b.append(h.c.getName()).append("[s");
            for (Opt o : h.simple) { b.append(Arrays.toString(o.out)).append(o.restricted ? "R" : ""); }
            b.append(" c");
            for (Opt o : h.complex) { b.append(Arrays.toString(o.out)).append(o.filter() ? "f" + o.cost : "").append(o.restricted ? "R" : ""); }
            b.append("] ");
        }
        return b.toString();
    }

    // On an uncomplicated main-phase cast, match the hand's remaining colored
    // pips together with the current cost. Pay only the current spell. If the
    // assignment isn't exact, leave the normal Forge payer in charge.
    static boolean reserveColors(Player ai, SpellAbility sa, List<Host> hosts, List<ManaCostShard> need) {
        if (!sa.isSpell() || !need.contains(ManaCostShard.GENERIC) || hosts.size() <= need.size()
                || ai.getManaPool().totalMana() != 0 || !ai.getGame().getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1)
                || ai.getGame().getPhaseHandler().getPlayerTurn() != ai || !ai.getGame().getStack().isEmpty()) { return false; }
        final List<Unit> sources = new ArrayList<>();
        for (Host h : hosts) {
            if (!h.c.isBasicLand() || h.simple.size() != 1 || h.simpleRestricted()) { return false; }
            sources.add(new Unit(h.simpleMask(), false, h, null));
        }
        final List<Demand> costs = new ArrayList<>();
        for (ManaCostShard shard : need) { costs.add(new Demand(shard, null)); }
        for (Card card : ai.getCardsIn(ZoneType.Hand)) {
            if (card == sa.getHostCard() || card.isLand()) { continue; }
            for (ManaCostShard shard : card.getManaCost()) {
                if (plainShard(shard) && shard != ManaCostShard.GENERIC) { costs.add(new Demand(shard, null)); }
            }
        }
        if (costs.size() <= need.size() || costs.size() > sources.size()) { return false; }
        final int[] plan = new int[costs.size()];
        if (match(costs, sources, plan) != costs.size() || manaEffects(ai.getGame())) { return false; }
        for (int i = 0; i < need.size(); i++) {
            if (!activate(ai, sources.get(plan[i]).host.simple.get(0).ma, null)) { return false; }
        }
        PLANNED.incrementAndGet();
        return true;
    }

    public static boolean prefloat(Player ai, SpellAbility sa) {
        if (!ON || ai == null || sa == null) { return false; }
        try {
            final List<ManaCostShard> need = spellCost(ai, sa);
            if (need == null) { return false; }
            final Game game = ai.getGame();
            // hosts with plannable mana abilities
            final List<Host> hosts = new ArrayList<>();
            boolean anyComplex = false;
            for (Card c : ai.getCardsIn(ZoneType.Battlefield)) {
                if (c.isTapped() || c == sa.getHostCard() || c.getManaAbilities().isEmpty()) { continue; }
                if (sa.isTargeting(c)) { continue; }
                final Host h = new Host();
                h.c = c;
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(ai);
                    if (!ma.canPlay()) { continue; }
                    final List<Opt> os = options(ma, ai, sa);
                    if (os == null) { continue; }
                    for (Opt o : os) {
                        if (o.out.length == 1 && !o.filter()) { h.simple.add(o); } else { h.complex.add(o); anyComplex = true; }
                    }
                }
                if (!h.simple.isEmpty() || !h.complex.isEmpty()) { hosts.add(h); }
            }
            if (!anyComplex) { return reserveColors(ai, sa, hosts, need); }
            EXAMINED.incrementAndGet();
            // the pool
            final List<Unit> pool = new ArrayList<>();
            for (Mana m : ai.getManaPool()) {
                if (m.isRestricted()) { return false; }
                pool.add(new Unit(m.getColor() == 0 ? (byte) ManaAtom.COLORLESS : m.getColor(), false, null, null));
            }
            final List<Demand> spell = new ArrayList<>();
            for (ManaCostShard s : need) { spell.add(new Demand(s, null)); }
            // 1. plain sources (+ pool) alone: Forge's payer manages that - no plan
            {
                final List<Unit> us = new ArrayList<>(pool);
                for (Host h : hosts) { if (!h.simple.isEmpty()) { { final Unit su = new Unit(h.simpleMask(), false, h, null); su.restricted = h.simpleRestricted(); us.add(su); } } }
                final int[] m = new int[spell.size()];
                if (match(spell, us, m) == spell.size()) { return false; }
            }
            if (manaEffects(game)) { return false; }
            // 2. the fewest complex options (one per host) that make it payable
            final List<Host> cx = new ArrayList<>();
            for (Host h : hosts) { if (!h.complex.isEmpty()) { cx.add(h); } }
            if (cx.size() > 8) { return false; }
            final long[] nodes = {0};
            for (int k = 1; k <= cx.size(); k++) {
                final Opt[] pick = new Opt[cx.size()];
                if (search(cx, 0, k, pick, hosts, pool, spell, nodes)) {
                    return execute(ai, sa, pick, cx, hosts, pool, spell);
                }
                if (nodes[0] > 20000) { break; }
            }
            if (DEBUG) { System.out.println("PAYPLAN none for " + sa.getHostCard() + " need " + need); }
            return false;
        } catch (RuntimeException e) {
            if (DEBUG) { System.out.println("PAYPLAN error " + e); e.printStackTrace(System.out); }
            return false;
        }
    }

    static List<Unit> units(Opt[] pick, List<Host> cx, List<Host> hosts, List<Unit> pool, List<Demand> ds, List<Demand> spell) {
        final List<Unit> us = new ArrayList<>(pool);
        ds.addAll(spell);
        for (int i = 0; i < pick.length; i++) {
            if (pick[i] == null) { continue; }
            for (byte b : pick[i].out) { final Unit cu = new Unit(b, pick[i].filter(), null, pick[i]); cu.restricted = pick[i].restricted; us.add(cu); }
            for (ManaCostShard s : pick[i].cost) { ds.add(new Demand(s, pick[i])); }
        }
        for (Host h : hosts) {
            if (h.simple.isEmpty()) { continue; }
            boolean used = false;
            for (int i = 0; i < pick.length; i++) { if (pick[i] != null && cx.get(i) == h) { used = true; } }
            if (!used) { { final Unit su = new Unit(h.simpleMask(), false, h, null); su.restricted = h.simpleRestricted(); us.add(su); } }
        }
        return us;
    }

    static boolean search(List<Host> cx, int i, int left, Opt[] pick, List<Host> hosts, List<Unit> pool, List<Demand> spell, long[] nodes) {
        if (++nodes[0] > 20000) { return false; }
        if (left == 0) {
            final List<Demand> ds = new ArrayList<>();
            final List<Unit> us = units(pick, cx, hosts, pool, ds, spell);
            final int[] m = new int[ds.size()];
            return match(ds, us, m) == ds.size();
        }
        if (cx.size() - i < left) { return false; }
        for (Opt o : cx.get(i).complex) {
            pick[i] = o;
            if (search(cx, i + 1, left - 1, pick, hosts, pool, spell, nodes)) { return true; }
        }
        pick[i] = null;
        return search(cx, i + 1, left, pick, hosts, pool, spell, nodes);
    }

    static boolean activate(Player ai, SpellAbility ma, String express) {
        ma.setActivatingPlayer(ai);
        if (express != null) { ma.getManaPart().setExpressChoice(express); }
        final CostPayment pay = new CostPayment(ma.getPayCosts(), ma);
        if (!pay.payComputerCosts(new AiCostDecision(ai, ma, false, true))) {
            if (express != null) { ma.getManaPart().clearExpressChoice(); }
            return false;
        }
        ai.getGame().getStack().addAndUnfreeze(ma);
        return true;
    }

    static boolean execute(Player ai, SpellAbility sa, Opt[] pick, List<Host> cx, List<Host> hosts, List<Unit> pool, List<Demand> spell) {
        final List<Demand> ds = new ArrayList<>();
        final List<Unit> us = units(pick, cx, hosts, pool, ds, spell);
        final int[] m = new int[ds.size()];
        if (match(ds, us, m) != ds.size()) { return false; }
        PLANNED.incrementAndGet();
        if (DEBUG) {
            final StringBuilder sb = new StringBuilder("PAYPLAN " + sa.getHostCard() + " need " + spellCost(ai, sa) + " :");
            for (Opt o : pick) { if (o != null) { sb.append(' ').append(o.ma.getHostCard().getName()).append('=').append(Arrays.toString(o.out)).append(o.filter() ? " (filter " + o.cost + ")" : ""); } }
            for (int d = 0; d < ds.size(); d++) { final Unit u = us.get(m[d]); sb.append(" | ").append(ds.get(d).shard).append(ds.get(d).forFilter != null ? "(f)" : "").append("<-").append(u.host != null ? u.host.c.getName() : u.from != null ? "opt" : "pool").append(":").append(u.mask); }
            System.out.println(sb);
        }
        // a. matched plain hosts, each for the colour of the demand it pays
        for (int d = 0; d < ds.size(); d++) {
            final Unit u = us.get(m[d]);
            if (u.host == null) { continue; }
            // [CLEAN12 11-15] c0338 g3381 (Spellpyre Phoenix {3}{R}{R}: Izzet + Azorius Signets, Bonder's Ornament, Hostile Desert, Prairie
            // Stream - plan right, but Bonder's Ornament floated W for its {R} demand and the payment failed 'for null'): a plain host
            // matched to a demand of the SPELL is not floated (Forge's payer uses it for the rest, after the pool); only the sources the
            // filters' own costs need are (-Dpayfloat=all: the old way)
            if (ds.get(d).forFilter == null && !FLOAT_ALL) { continue; }
            Opt chosen = null;
            for (Opt o : u.host.simple) { if (canPay(ds.get(d).shard, o.out[0])) { chosen = o; break; } }
            if (chosen == null || !activate(ai, chosen.ma, chosen.express)) { if (DEBUG) { System.out.println("PAYPLAN a-fail " + u.host.c + " " + chosen); } return false; }
        }
        // b. karoos (complex, no cost of their own)
        for (Opt o : pick) {
            if (o != null && !o.filter() && !activate(ai, o.ma, o.express)) { return false; }
        }
        // c. filters: their own cost from the floating mana the plan reserved
        for (Opt o : pick) {
            if (o == null || !o.filter()) { continue; }
            final Deque<Byte> pref = new ArrayDeque<>();
            for (int d = 0; d < ds.size(); d++) {
                if (ds.get(d).forFilter != o) { continue; }
                final Unit u = us.get(m[d]);
                byte c = u.mask;
                if (u.host != null) { for (Opt so : u.host.simple) { if (canPay(ds.get(d).shard, so.out[0])) { c = so.out[0]; break; } } }
                pref.add(c);
            }
            PREF.set(pref);
            try {
                if (!activate(ai, o.ma, o.express)) { if (DEBUG) { System.out.println("PAYPLAN c-fail " + o.ma.getHostCard() + " pool " + ai.getManaPool()); } return false; }
            } finally {
                PREF.remove();
            }
        }
        if (DEBUG) { { final StringBuilder pb = new StringBuilder(); for (Mana mm : ai.getManaPool()) { pb.append(mm).append(" "); } System.out.println("PAYPLAN pool after " + pb + "| untapped " + forge.game.card.CardLists.filter(ai.getCardsIn(ZoneType.Battlefield), c -> !c.isTapped())); } }
        return true;
    }

    /** OurAi.chooseManaFromPool: the reserved colour first while a plan pays a filter's cost */
    static Mana prefer(List<Mana> choices) {
        final Deque<Byte> pref = PREF.get();
        if (pref == null || choices == null) { return null; }
        for (Byte b : new ArrayList<>(pref)) {
            for (Mana m : choices) {
                final byte c = m.getColor() == 0 ? (byte) ManaAtom.COLORLESS : m.getColor();
                if (c == b) { pref.remove(b); return m; }
            }
        }
        return null;
    }
}
