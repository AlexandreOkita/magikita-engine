package rl.play;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.trigger.WrappedAbility;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

final class Tab implements Policy {
    final Trees model;
    final double eps, epsl;
    static final double epsa = 0.01;
    final boolean atk, blk;
    final int propose;
    final boolean own;
    static final double epsk = 0.01;
    static final boolean EPS_DEAD = !"0".equals(System.getProperty("ftab.epsdead"));
    static double epsOf(Double v) { return v == null ? epsk : EPS_DEAD ? Math.min(epsk, Math.max(0.0, v)) : epsk; }
    final int tgt;
    static final double epst = 0.01;
    /** Soft wall-clock ceiling (ms) per decision after PASS + top 3 options (or 3 attack plans) have been scored; 0 = off. */
    static final long DEC_WALL_MAX_MS = Long.getLong("ftab.dec.wall.max", 0L);
    final int hz;
    int curEnds = 1;
    final boolean oneSnap;
    final boolean fair;
    final boolean oppAct;
    final int oppC, crn, ownC;
    boolean variantsOn = Choice.DEFAULT;
    final int pp;
    final double attM;
    final Act2 act2;
    final boolean fast, fastC, fopt;
    static final int pod = 1;
    static final boolean teamRule = true;
    boolean podOn(Game g) { return pod >= 2 || (pod == 1 && g.getRegisteredPlayers().size() > 2); }
    List<Object[]> fairZones;
    final Act2Live.Mem mem2 = new Act2Live.Mem();
    final boolean fD, fL, fAudit;
    static final double fmarg = 0.15;
    static final AtomicLong G_REEQUIP = new AtomicLong();
    static final AtomicLong G_LINE_ERR = new AtomicLong();
    static final List<String> ERRORS = java.util.Collections.synchronizedList(new ArrayList<>());
    static SpellAbility oneTarget(SpellAbility sa) {
        if (sa == null || sa.getHostCard() == null || (sa.getApi() == ApiType.Charm && sa.getSubAbility() == null)) { return null; }
        SpellAbility ta = null;
        int n = 0;
        for (SpellAbility a = sa; a != null; a = a.getSubAbility()) {
            if (a.usesTargeting()) {
                n++;
                if (ta == null) { ta = a; }
            }
        }
        if (n != 1) { return null; }
        final TargetRestrictions tr = ta.getTargetRestrictions();
        if (tr == null || tr.isRandomTarget() || ta.hasParam("TargetingPlayer") || ta.isDividedAsYouChoose() || ta.getMaxTargets() != 1
                || ta.getMinTargets() > 1) {
            return null;
        }
        return ta;
    }
    static int side(GameObject e, Player me) {
        if (e instanceof Player) { return e == me ? 1 : Pod.isOpp(me, (Player) e) ? -1 : 0; }
        if (e instanceof Card) { final Player c = ((Card) e).getController(); return c == me ? 1 : Pod.isOpp(me, c) ? -1 : 0; }
        return 0;
    }
    static int lifeMargin(Player me) {
        int m = 5;
        try {
            final Combat cb = me.getGame().getCombat();
            for (Player q : me.getGame().getPlayers()) {
                if (me.isOpponentOf(q) && !q.hasLost()) {
                    for (Card c : q.getCreaturesInPlay()) {
                        if (cb == null || !cb.isAttacking(c)) { m = Math.max(m, c.getNetPower()); }
                    }
                }
            }
        } catch (RuntimeException e) { /* 5 */ }
        return m;
    }
    static boolean cmdLethal(Player me, Card a) {
        try { return a.isCommander() && me.getCommanderDamage(a) + dmgOf(a) >= 21; } catch (RuntimeException e) { return false; }
    }
    static int dmgOf(Card a) { return Math.max(0, a.getNetCombatDamage()) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1); }
    static int blockedOff(Card a, List<Card> picks) {
        final int d = dmgOf(a);
        if (!a.hasKeyword(Keyword.TRAMPLE)) { return d; }
        final boolean dt = a.hasKeyword(Keyword.DEATHTOUCH);
        int t = 0;
        for (Card p : picks) { t += dt ? 1 : Math.max(0, p.getNetToughness() - p.getDamage()); }
        return Math.min(d, t);
    }
    static List<Card> blockersFor(Card a, List<Card> free, Combat combat) {
        final int need = (a.hasKeyword(Keyword.MENACE) || a.hasStartOfKeyword("CantBeBlockedByAmount LT2")) ? 2 : 1;
        final List<Card> picks = new ArrayList<>();
        for (Card b : free) { if (CombatUtil.canBlock(a, b, combat)) { picks.add(b); if (picks.size() == need) { return picks; } } }
        return null;
    }
    /** Candidate block generator for planBlock0 (evaluated by lookahead). */
    static Map<Card, Card> surviveBlock(Player me, Combat combat, List<Card> attackers, List<Card> mine) {
        try {
            int total = 0;
            boolean cmdKill = false;
            for (Card a : attackers) { total += dmgOf(a); cmdKill |= cmdLethal(me, a); }
            final int keep = me.getLife() - lifeMargin(me);
            if (total < keep && !cmdKill) { return null; }
            final Map<Card, Card> out = new LinkedHashMap<>();
            final List<Card> free = new ArrayList<>(mine);
            free.sort(java.util.Comparator.comparingInt(c -> forge.ai.ComputerUtilCard.evaluateCreature(c)));
            for (Card a : attackers) {
                if (!cmdLethal(me, a)) { continue; }
                final List<Card> picks = blockersFor(a, free, combat);
                if (picks == null) { continue; }
                for (Card pick : picks) { free.remove(pick); out.put(pick, a); }
                total -= blockedOff(a, picks);
            }
            for (Card a : attackers) {
                if (total < keep) { break; }
                if (out.containsValue(a)) { continue; }
                final List<Card> picks = blockersFor(a, free, combat);
                if (picks == null) { continue; }
                for (Card pk : picks) { free.remove(pk); out.put(pk, a); }
                total -= blockedOff(a, picks);
                if (a.hasKeyword(Keyword.TRAMPLE)) {
                    for (Card b : new ArrayList<>(free)) {
                        if (total < keep || blockedOff(a, picks) >= dmgOf(a)) { break; }
                        if (!CombatUtil.canBlock(a, b, combat)) { continue; }
                        final int before = blockedOff(a, picks);
                        picks.add(b); free.remove(b); out.put(b, a);
                        total -= blockedOff(a, picks) - before;
                    }
                }
            }
            return out;
        } catch (RuntimeException e) { return null; }
    }
    // ---- Pure feature queries used by Act3.ctx ----
    static int atkPast(java.util.Collection<Card> attackers, Player q) {
        final List<Card> left = new ArrayList<>(attackers);
        left.sort((x, y) -> Integer.compare(Math.max(0, y.getNetCombatDamage()), Math.max(0, x.getNetCombatDamage())));
        for (Card b : q.getCreaturesInPlay()) {
            if (b.isTapped() || !CombatUtil.canBlock(b)) { continue; }
            for (int k = 0; k < left.size(); k++) { try { if (CombatUtil.canBlock(left.get(k), b)) { left.remove(k); break; } } catch (RuntimeException e) { /* next */ } }
        }
        int n = 0;
        for (Card a : left) { n += Math.max(0, a.getNetCombatDamage()) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1); }
        return n;
    }
    static int lifelinkBlock(java.util.Collection<Card> attackers, Player q) {
        int n = 0;
        for (Card b : q.getCreaturesInPlay()) {
            if (b.isTapped() || !CombatUtil.canBlock(b) || !b.hasKeyword(Keyword.LIFELINK)) { continue; }
            n += Math.max(0, b.getNetCombatDamage()) * (b.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
        }
        return n;
    }
    static boolean crackBack(java.util.Collection<Card> attackers, Player me, Game game) {
        try {
            if (attackers.isEmpty() || game.isGameOver()) { return false; }
            int home = 0, stay = 0;
            for (Card c : me.getCreaturesInPlay()) {
                if (c.isTapped()) { continue; }
                stay++;
                if (!attackers.contains(c) || c.hasKeyword(Keyword.VIGILANCE)) { home++; }
            }
            if (home == stay) { return false; }
            int mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me);
            final List<Integer> mv = new ArrayList<>();
            for (Card h : me.getCardsIn(ZoneType.Hand)) {
                if (h.isCreature()) { mv.add(h.getCMC()); }
            }
            java.util.Collections.sort(mv);
            int extra = 0;
            for (int c : mv) {
                if (c > mana) { break; }
                mana -= c;
                extra++;
            }
            for (Player q : game.getPlayers()) {
                if (!Pod.isOpp(me, q) || q.hasLost()) { continue; }
                final List<Integer> pw = new ArrayList<>();
                for (Card c : q.getCreaturesInPlay()) {
                    if (!c.hasKeyword(Keyword.DEFENDER) && c.getNetPower() > 0) { pw.add(c.getNetPower() + (cmdLethal(me, c) ? 1000 : 0)); }
                }
                pw.sort(java.util.Collections.reverseOrder());
                int dAtk = 0, dStay = 0;
                boolean cAtk = false, cStay = false;
                for (int i = home + extra; i < pw.size(); i++) { dAtk += pw.get(i) % 1000; cAtk |= pw.get(i) >= 1000; }
                for (int i = stay + extra; i < pw.size(); i++) { dStay += pw.get(i) % 1000; cStay |= pw.get(i) >= 1000; }
                final boolean lAtk = dAtk >= me.getLife() || cAtk, lStay = dStay >= me.getLife() || cStay;
                if (lAtk && !lStay && atkPast(attackers, q) < q.getLife() + lifelinkBlock(attackers, q)) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }
    // Retain a damage mode through the search cap if it can finish a player, alone
    // or together with the current attack. This only admits a candidate to simulation.
    static boolean hasReach(Player me, SpellAbility sa, NoopEot.T pass) {
        if (sa == null) { return false; }
        if (sa.getApi() == ApiType.Charm && sa.getChosenList() != null) {
            for (SpellAbility mode : sa.getChosenList()) {
                if (hasReach(me, mode, pass)) { return true; }
            }
        }
        if (sa.getApi() != ApiType.DealDamage || !sa.usesTargeting() || !sa.hasParam("NumDmg")) { return false; }
        try {
            final int damage = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("NumDmg"), sa);
            if (damage <= 0) { return false; }
            for (Player q : me.getOpponents()) {
                if (!q.canLoseLife() || !sa.canTarget(q)) { continue; }
                if (damage >= q.getLife()) { return true; }
                // Include combat triggers and pumps observed on the pass line.
                if (pass != null) {
                    final int life = pass.life.get(me.getGame().getRegisteredPlayers().indexOf(q))[0];
                    if (damage >= life) { return true; }
                }
                final List<Card> attackers = new ArrayList<>();
                for (Card c : me.getCreaturesInPlay()) {
                    if (c.getNetCombatDamage() > 0 && CombatUtil.canAttack(c, q)) { attackers.add(c); }
                }
                if (damage + Lethal.afterBlocks(q, attackers) >= q.getLife()) { return true; }
            }
        } catch (RuntimeException ignored) { /* unresolved amount or target */ }
        return false;
    }

    public static boolean lethalAttackOn(Player me, Game game) {
        try {
            final PhaseHandler ph = game.getPhaseHandler();
            if (ph.getPlayerTurn() != me || !ph.is(PhaseType.MAIN1)) { return false; }
            for (Player q : game.getPlayers()) {
                if (q == me || q.hasLost() || !me.isOpponentOf(q) || !q.canLoseLife()) { continue; }
                boolean blocker = false;
                for (Card b : q.getCreaturesInPlay()) { blocker |= !b.isTapped() && CombatUtil.canBlock(b); }
                if (blocker) { continue; }
                int dmg = 0, mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me, false);
                final List<Card> taxedC = new ArrayList<>();
                for (Card c : me.getCreaturesInPlay()) {
                    if (!CombatUtil.canAttack(c) || !CombatUtil.canAttack(c, q) || c.getNetCombatDamage() <= 0 || c.isGoadedBy(q)) { continue; }
                    final forge.game.cost.Cost ac = CombatUtil.getAttackCost(game, c, q);
                    if (ac == null) { dmg += c.getNetCombatDamage(); } else if (ac.isOnlyManaCost()) { taxedC.add(c); }
                }
                taxedC.sort((x, y) -> Integer.compare(y.getNetCombatDamage(), x.getNetCombatDamage()));
                for (Card c : taxedC) {
                    int cm;
                    try { cm = CombatUtil.getAttackCost(game, c, q).getTotalMana().getCMC(); } catch (RuntimeException e) { cm = 99; }
                    if (cm <= mana) { mana -= cm; dmg += c.getNetCombatDamage(); }
                }
                if (dmg >= q.getLife() && dmg > 0) { return true; }
            }
        } catch (RuntimeException e) { /* no verdict */ }
        return false;
    }
    static int fetchKind(Object ref, Player me) {
        if (!(ref instanceof SpellAbility)) { return 0; }
        final SpellAbility sa = (SpellAbility) ref;
        final Card h = sa.getHostCard();
        if (h == null || !h.isLand() || h.getController() != me || !h.isInZone(ZoneType.Battlefield) || sa.isManaAbility() || sa.getApi() != ApiType.ChangeZone) { return 0; }
        if (!String.valueOf(sa.getParam("Origin")).contains("Library") || !String.valueOf(sa.getParam("Destination")).contains("Battlefield")) { return 0; }
        final forge.game.cost.Cost c = sa.getPayCosts();
        if (c == null || !c.hasSpecificCostType(forge.game.cost.CostSacrifice.class)) { return 0; }
        return c.hasManaCost() ? 2 : 1;
    }
    static boolean entersTapped(Card c) {
        if (c == null || !c.isLand()) { return false; }
        final String t = String.valueOf(c.getOracleText()).toLowerCase(Locale.ROOT);
        for (String sen : t.split("[\n.]")) {
            if ((sen.contains("enters tapped") || sen.contains("enters the battlefield tapped")) && !sen.contains("unless") && !sen.contains(" if ")) { return true; }
        }
        return false;
    }
    static boolean isKarooText(Card c) {
        return c != null && String.valueOf(c.getOracleText()).toLowerCase(Locale.ROOT).contains("return a land you control to its owner's hand");
    }
    static boolean karooNoGain(Object ref, Player me) {
        final Card c = ref instanceof SpellAbility ? ((SpellAbility) ref).getHostCard() : ref instanceof Card ? (Card) ref : null;
        if (!isKarooText(c)) { return false; }
        boolean other = false;
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) {
            if (!l.isLand() || l == c) { continue; }
            if (!isKarooText(l)) { return false; }
            other = true;
        }
        return other;
    }
    static boolean bounceLandAlone(Object ref, Player me) {
        final Card c = ref instanceof SpellAbility ? ((SpellAbility) ref).getHostCard() : ref instanceof Card ? (Card) ref : null;
        if (!isKarooText(c)) { return false; }
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) { if (l.isLand() && l != c) { return false; } }
        return true;
    }
    static boolean noManaNow(Object ref, Player me) {
        final Card c = ref instanceof SpellAbility ? ((SpellAbility) ref).getHostCard() : null;
        if (c == null || !c.isLand() || c.getManaAbilities().isEmpty()) { return false; }
        final int lands = me.getLandsInPlay().size() + 1;
        for (SpellAbility m : c.getManaAbilities()) {
            final String ip = m.getParam("IsPresent"), pc = m.getParam("PresentCompare");
            if (ip == null || pc == null || !ip.startsWith("Land") || !pc.startsWith("GE")) { return false; }
            try { if (lands >= Integer.parseInt(pc.substring(2).trim())) { return false; } } catch (NumberFormatException e) { return false; }
        }
        return true;
    }
    static boolean choiceAffordable(SpellAbility sa, forge.game.spellability.AbilitySub ch) {
        try {
            if (!ch.hasParam("ModeCost")) { return true; }
            final Player p = sa.getActivatingPlayer();
            if (p == null) { return true; }
            final forge.game.cost.Cost mc = new forge.game.cost.Cost(ch.getParam("ModeCost"), false);
            int need = mc.hasManaCost() ? mc.getTotalMana().getCMC() : 0;
            if (sa.getPayCosts() != null && sa.getPayCosts().hasManaCost()) { need += sa.getPayCosts().getTotalMana().getCMC(); }
            int have = p.getManaPool().totalMana();
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (c.isTapped()) { continue; }
                int best = 0;
                for (SpellAbility m : c.getManaAbilities()) {
                    final String am = m.getParamOrDefault("Amount", "1");
                    final String pr = m.getParamOrDefault("Produced", "").trim();
                    int n = am.chars().allMatch(Character::isDigit) && !am.isEmpty() ? Integer.parseInt(am) : 3;
                    if (!pr.startsWith("Combo") && pr.contains(" ")) { n *= pr.split(" +").length; }
                    best = Math.max(best, n);
                }
                have += best;
            }
            return have >= need;
        } catch (RuntimeException e) { return true; }
    }
    /** the search budget of this decision: dms for a big one, dlo (when set and lower) for the others */
    long budget(Player me, Game game, Decision d) {
        if (decMs <= 0 || decLo <= 0 || decLo >= decMs) { return decMs; }
        return bigDecision(me, game, d) ? decMs : decLo;
    }
    static final int BIG_OPTS = 5, BIG_COMBAT = 10;
    /**
     * A decision that deserves the full search budget: a priority with 5 or more answers (pass and 4 plays), a combat with
     * 10 or more creatures on the battlefield, a board wipe among the plays, or a turn where my attack can be lethal.
     */
    static boolean bigDecision(Player me, Game game, Decision d) {
        try {
            if ("PRIORITY".equals(d.type) && d.opts.size() >= BIG_OPTS) { return true; }
            if ("ATTACK".equals(d.type) || "BLOCK".equals(d.type)) {
                int n = 0;
                for (Card c : game.getCardsIn(ZoneType.Battlefield)) { if (c.isCreature()) { n++; } }
                if (n >= BIG_COMBAT) { return true; }
            }
            for (Decision.Opt o : d.opts) {
                if (o.ref instanceof SpellAbility && isSweeper((SpellAbility) o.ref)) { return true; }
            }
            return lethalAttackOn(me, game);
        } catch (RuntimeException e) { return true; }
    }
    /**
     * The step model's clear choice, or -1 to search: every legal play is a land or a cast from the hand or the command zone
     * that the step model scored (not both kinds, since lands and casts are scored against different passes), none is a board
     * wipe, my attack cannot be lethal, and the best answer (passing included) beats the next one by clearGap or more.
     */
    int clearChoice(Player me, Game game, Decision d, String[] why, boolean cut, double[] pa, double pPassLand, double pPassCast) {
        if (clearGap <= 0) { return -1; }
        boolean lands = false, casts = false;
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why[i] != null) { continue; }
            final Decision.Opt o = d.opts.get(i);
            if (pa[i] < 0) { return -1; }
            if ("land".equals(o.k)) { lands = true; } else if ("cast".equals(o.k)) { casts = true; } else { return -1; }
            // The step score alone cannot tell whether the spell changes the outcome, even when PASS leads.
            if (o.ref instanceof SpellAbility sa && (isSweeper(sa) || Speed.needsEffectCheck(me, sa))) { return -1; }
        }
        if (lands == casts) { return -1; }
        final double pPass = lands ? pPassLand : pPassCast;
        if (pPass < 0 || lethalAttackOn(me, game)) { return -1; }
        return clearPick(pPass, pa, why, cut, clearGap);
    }
    /** the index (0 = pass) of the best of pass and the legal plays when it beats the second best by gap or more, else -1 */
    static int clearPick(double pPass, double[] pa, String[] why, boolean cut, double gap) {
        int top = 0;
        double first = pPass, second = Double.NEGATIVE_INFINITY;
        for (int i = 1; i < pa.length; i++) {
            if (cut && why[i] != null) { continue; }
            if (pa[i] > first) { second = first; first = pa[i]; top = i; } else if (pa[i] > second) { second = pa[i]; }
        }
        return first - second >= gap ? top : -1;
    }

    static boolean isSweeper(SpellAbility sa) {
        if (sa != null && sa.getApi() == ApiType.Charm) {
            try {
                for (forge.game.spellability.AbilitySub ch : sa.getAdditionalAbilityList("Choices")) { if (isSweeper(ch) && choiceAffordable(sa, ch)) { return true; } }
            } catch (RuntimeException e) { /* no choices */ }
        }
        for (SpellAbility a = sa; a != null; a = a.getSubAbility()) {
            final ApiType api = a.getApi();
            final String vc = String.valueOf(a.getParam("ValidCards"));
            if ((api == ApiType.DestroyAll || api == ApiType.DamageAll || api == ApiType.SacrificeAll) && (vc.contains("Creature") || vc.contains("Permanent"))) { return true; }
            if (api == ApiType.PumpAll && String.valueOf(a.getParam("NumDef")).trim().startsWith("-") && (vc.contains("Creature") || vc.contains("Permanent"))) { return true; }
            final String ct = String.valueOf(a.getParam("ChangeType"));
            if (api == ApiType.ChangeZoneAll && String.valueOf(a.getParam("Origin")).contains("Battlefield") && (ct.contains("Creature") || ct.contains("Permanent"))) { return true; }
        }
        return false;
    }
    static boolean massCondFails(SpellAbility sa) {
        try {
            final Integer x = sa.getXManaCostPaid();
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() != ApiType.DestroyAll && s.getApi() != ApiType.DamageAll && s.getApi() != ApiType.ChangeZoneAll && s.getApi() != ApiType.SacrificeAll) { continue; }
                if (!"X".equals(s.getParam("ConditionCheckSVar"))) { continue; }
                final String cmp = String.valueOf(s.getParam("ConditionSVarCompare"));
                if (cmp.length() < 3) { continue; }
                final int n = Integer.parseInt(cmp.substring(2));
                final int xv = x == null ? 0 : x;
                if (cmp.startsWith("GE") && xv < n || cmp.startsWith("GT") && xv <= n || cmp.startsWith("EQ") && xv != n) { return true; }
            }
        } catch (RuntimeException e) { return false; }
        return false;
    }
    static boolean lifeCostOk(SpellAbility sa, Player me) {
        int lifeCost = 0;
        if (sa.getPayCosts() != null) {
            for (forge.game.cost.CostPart p : sa.getPayCosts().getCostParts()) {
                if (p instanceof forge.game.cost.CostPayLife) { final Integer a = p.getAbilityAmount(sa); lifeCost += a == null ? 9999 : a; }
            }
        }
        return lifeCost < me.getLife();
    }
    static int bigDraw(Player me, SpellAbility sa) {
        int best = -1;
        for (SpellAbility m : Pod.modes(sa)) { if (m != sa) { best = Math.max(best, bigDraw0(me, m, sa)); } }
        return best >= 0 ? Math.max(best, Pod.engineDraw(me, sa)) : bigDraw0(me, sa, sa);
    }
    static int bigDraw0(Player me, SpellAbility sa, SpellAbility root) {
        int n = 0;
        try {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() != ApiType.Draw) { continue; }
                final String def = String.valueOf(s.getParam("Defined"));
                if (!(s.getParam("Defined") == null || def.contains("You") || def.startsWith("Player"))) { continue; }
                final String nc = s.getParamOrDefault("NumCards", "1");
                if (nc.chars().allMatch(Character::isDigit)) { n += Integer.parseInt(nc); continue; }
                final Card h = s.getHostCard();
                final String sv = h != null && h.hasSVar(nc) ? String.valueOf(h.getSVar(nc)) : nc;
                if (sv.contains("Remembered") || sv.contains("Discard") || sv.contains("Hand")) {
                    int mh = 0;
                    for (Player q : me.getGame().getPlayers()) { if (!q.hasLost()) { mh = Math.max(mh, q.getCardsIn(ZoneType.Hand).size() - (q == me ? 1 : 0)); } }
                    n += mh;
                } else if (sv.contains("xPaid")) {
                    final Integer xp = root.getXManaCostPaid();
                    int m = xp != null && xp > 0 ? xp : forge.ai.ComputerUtilMana.getAvailableManaEstimate(me)
                        - (root.getPayCosts() != null && root.getPayCosts().getTotalMana() != null ? root.getPayCosts().getTotalMana().getCMC() : 0);
                    n += Math.max(1, m);
                } else if (nc.contains("JoinForces") || sv.startsWith("Number$")) {
                    int m = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me);
                    for (Player q : me.getGame().getPlayers()) { if (q != me && !q.hasLost()) { m += q.getLandsInPlay().size(); } }
                    n += Math.max(1, m - (sa.getPayCosts() != null && sa.getPayCosts().getTotalMana() != null ? sa.getPayCosts().getTotalMana().getCMC() : 0));
                } else {
                    try { n += Math.max(1, forge.game.ability.AbilityUtils.calculateAmount(h, nc, s)); } catch (RuntimeException e) { n += 1; }
                }
            }
            n = Math.max(n, Pod.ownDraw(me, sa)) + Pod.engineDraw(me, sa);
        } catch (RuntimeException e) { /* what was counted */ }
        return n;
    }
    static boolean manaTapOnly(SpellAbility sa) {
        if (sa.isManaAbility() || sa.getPayCosts() == null) { return false; }
        for (forge.game.cost.CostPart c : sa.getPayCosts().getCostParts()) {
            if (!(c instanceof forge.game.cost.CostPartMana || c instanceof forge.game.cost.CostTap || c instanceof forge.game.cost.CostUntap)) { return false; }
        }
        return true;
    }
    Decision pending;
    public Next.Answer last;
    static String kindName(String k) {
        switch (k) {
            case "pass": return "PASS";
            case "land": return "PLAY LAND";
            case "cast": return "CAST";
            case "act": return "ACTIVATE";
            default: return k.toUpperCase(Locale.ROOT);
        }
    }
    int fairSalt;
    GameMemento fairReal;
    int[] fairSig;
    CombatSnap fairCs;
    PhaseSnap fairPs;
    private boolean fairOpen;
    GameMemento fairBegin(Game game, Player me, RlController ctl, GameMemento real) {
        if (!fair || real == null) { return real; }
        if (!fairOpen) { fairOpen = true; Lines.sim(game, 1); }
        fairReal = real;
        fairSig = Lines.signature(game);
        fairCs = CombatSnap.capture(game);
        fairPs = PhaseSnap.capture(game);
        try {
            Lines.hide(game, me, new java.util.Random(0x5DEECE66DL * (ctl.gameId + 1) + 104729L * ctl.st.asked + 17 + 7919L * fairSalt + 0x2545F4914F6CDD1DL * Reuse.salt));
            return GameMemento.capture(game);
        } catch (Throwable e) {
            noteError(e);
            linesBroken[0] = true;
            return null;
        }
    }
    GameMemento fairFast(Game game, Player me, RlController ctl) {
        if (!fairOpen) { fairOpen = true; Lines.sim(game, 1); }
        fairSig = Lines.signature(game);
        fairCs = CombatSnap.capture(game);
        fairPs = PhaseSnap.capture(game);
        final List<Object[]> zs = new ArrayList<>();
        for (Player p : game.getPlayers()) {
            for (ZoneType z : new ZoneType[]{ZoneType.Hand, ZoneType.Library}) {
                final forge.game.zone.PlayerZone pz = p.getZone(z);
                final List<Card> cards = new ArrayList<>();
                for (Card c : pz.getCards()) { cards.add(c); }
                zs.add(new Object[]{pz, cards});
            }
        }
        fairZones = zs;
        try {
            Lines.hide(game, me, new java.util.Random(0x5DEECE66DL * (ctl.gameId + 1) + 104729L * ctl.st.asked + 17 + 7919L * fairSalt + 0x2545F4914F6CDD1DL * Reuse.salt));
            return GameMemento.capture(game);
        } catch (Throwable e) {
            noteError(e);
            linesBroken[0] = true;
            return null;
        }
    }
    Map<Integer, GameEntity> ruleAttack(Player me, Combat combat) {
        final Map<Integer, GameEntity> r = new LinkedHashMap<>();
        try {
            if (act2 != null && planAttack2(me, combat)) {
                for (Card a : combat.getAttackers()) { if (a.getController() == me) { r.put(a.getId(), combat.getDefenderByAttacker(a)); } }
            } else {
                OurAi.attack(me, combat);
                for (Card a : combat.getAttackers()) { if (a.getController() == me) { r.put(a.getId(), combat.getDefenderByAttacker(a)); } }
            }
        } catch (RuntimeException e) { /* no attack */ }
        for (Card a : new ArrayList<>(combat.getAttackers())) { if (a.getController() == me) { combat.removeFromCombat(a); } }
        return r;
    }
    boolean blkRuleFb;
    static Map<Integer, Card> ruleBlock(Player me, Combat combat) {
        final Map<Integer, Card> r = new LinkedHashMap<>();
        try {
            OurAi.block(me, combat);
            for (Card b : combat.getAllBlockers()) {
                if (b.getController() != me) { continue; }
                for (Card a : combat.getAttackersBlockedBy(b)) { r.put(b.getId(), a); break; }
            }
        } catch (RuntimeException e) { /* no block */ }
        for (Card b : new ArrayList<>(combat.getAllBlockers())) { if (b.getController() == me) { combat.undoBlockingAssignment(b); } }
        return r;
    }
    void fairEnd(Game game) {
        try {
            fairEnd0(game);
        } finally {
            if (fairOpen) { fairOpen = false; Lines.sim(game, -1); }
        }
    }
    @SuppressWarnings("unchecked")
    private void fairEnd0(Game game) {
        if (fairZones != null) {
            boolean ok = true;
            try {
                for (Object[] z : fairZones) { ((forge.game.zone.PlayerZone) z[0]).setCards((List<Card>) z[1]); }
            } catch (Throwable e) {
                ok = false;
            }
            fairZones = null;
            if (fairCs != null) { fairCs.restore(); }
            if (fairPs != null) { fairPs.restore(); }
            if (!ok || !java.util.Arrays.equals(fairSig, Lines.signature(game))) {
                linesBroken[0] = true;
            }
            return;
        }
        if (fairReal == null) { return; }
        boolean ok;
        try {
            ok = fairReal.restore() && fairReal.problems.isEmpty();
        } catch (Throwable e) {
            ok = false;
        }
        if (fairCs != null) { fairCs.restore(); }
        if (fairPs != null) { fairPs.restore(); }
        if (!ok || !java.util.Arrays.equals(fairSig, Lines.signature(game))) {
            linesBroken[0] = true;
        }
        fairReal = null;
    }
    final Trees mmodel;
    final Trees cmdMullModel;
    final boolean blk4;
    static final boolean pwAtk = true, pwLoy = true;
    final long decFloor;
    final long decMs;
    final long decLo;
    final double clearGap;
    Object pendingTarget;
    int pendingHost = -1;
    final boolean[] linesBroken = new boolean[1];
    Combat atkCombat, blkCombat;
    Map<Integer, GameEntity> atkPlan;
    Map<Integer, Card> blkPlan;
    public Tab() { this(""); }
    public static boolean simulating() { return Lines.active(); }
    public static boolean simulating(Game game) { return Lines.active(game); }
    public static final String STANDING0 = "atk=1+blk=1+own=1+propose=0+tgt=99+epsl=0.10+eps=0.03+fair=1+model=data/models/value_model.txt"
        + "+pp=2+filt=d+snap=1+fast=2+fopt=1+act=step_action_model@life1+ord=action_order_model+live=1+mem=1+mask=1+look=players+var=1+keep=mulligan_keep_model+dms=6000+dfl=350+blk4=1"
        // Event-budget runs compare searched choices at fixed work. Both options remain configurable.
        + (Long.getLong("play.budget.events", 0L) > 0 ? "" : "+dlo=2000+clr=0.3");
    private static volatile String standingKeys;
    public static String standing() {
        String s = standingKeys;
        if (s == null) {
            s = STANDING0;
            try {
                final java.nio.file.Path f = java.nio.file.Paths.get(System.getProperty("ftab.standing", "rl/ftab/standing.txt"));
                if (java.nio.file.Files.isRegularFile(f)) {
                    for (String l : java.nio.file.Files.readAllLines(f, StandardCharsets.UTF_8)) {
                        l = l.trim();
                        if (!l.isEmpty() && !l.startsWith("#")) { s = l; break; }
                    }
                }
            } catch (java.io.IOException | RuntimeException e) { System.err.println("[ftab] standing keys: built-in line (" + e + ")"); }
            standingKeys = s;
        }
        return s;
    }
    static String expand(String arg) {
        if (arg == null || arg.trim().isEmpty()) { return standing(); }
        if (!arg.contains("std")) { return arg; }
        final StringBuilder b = new StringBuilder();
        for (String kv : arg.split("\\+")) {
            if (b.length() > 0) { b.append('+'); }
            b.append(kv.equals("std") || kv.equals("std=1") ? standing() : kv);
        }
        return b.toString();
    }
    static String actSpec(String act, String ord, String lv, String me, String mk) {
        if (act == null) { return null; }
        final boolean txt = act.endsWith(".txt");
        final String s = txt ? act.substring(0, act.length() - 4) : act;
        final int sl = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        final String[] part = s.substring(sl + 1).split("@");
        String on = null;
        boolean l = false, m = false, k = false, l20 = false;
        for (int i = 1; i < part.length; i++) {
            if (part[i].equals("life1")) { l20 = true; continue; }
            if (part[i].startsWith("live")) { l = part[i].equals("live1") || part[i].equals("live"); }
            else if (part[i].equals("mem1") || part[i].equals("mem0")) { m = part[i].equals("mem1"); }
            else if (part[i].equals("mask1") || part[i].equals("mask0")) { k = part[i].equals("mask1"); }
            else if (!part[i].isEmpty() && !part[i].equals("0")) { on = part[i]; }
        }
        if (ord != null) { on = ord.isEmpty() || ord.equals("0") ? null : ord; }
        if (lv != null) { l = lv.equals("1"); }
        if (me != null) { m = me.equals("1"); }
        if (mk != null) { k = mk.equals("1"); }
        return s.substring(0, sl + 1) + part[0] + (on == null ? "" : "@" + on) + (l ? "@live1" : "") + (m ? "@mem1" : "") + (k ? "@mask1" : "") + (l20 ? "@life1" : "") + (txt ? ".txt" : "");
    }
    static final Set<String> RETIRED = new HashSet<>(java.util.Arrays.asList(
        "epsa", "veto", "epsk", "hz", "widle", "wleth", "ns", "landfirst", "isx", "isxc", "fmarg", "fthr", "fthra", "epst", "aland", "acont", "tm", "amarg", "burn", "crack", "team", "pod", "otthr", "pwa", "pwl", "mrec", "bp", "l4", "oppc", "ownc", "crn", "aprop", "lord", "lcap", "ot", "trace", "log", "step", "sure", "surek", "trim", "tma"));
    static final int MIN_OPT_LINES = BotConfig.CURRENT.minOptLines();
    public Tab(String arg0) {
        final String arg = expand(arg0);
        String m = System.getProperty("ftab.model", "data/models/value_model.txt");
        double e = 0.01, el = 0.03;
        boolean at = false, bl = false;
        int pr = 0;
        boolean ow = false;
        String ac = null, aord = null, alv = null, ame = null, amk = null;
        int fst = 0; boolean fop = false;
        int tg = Integer.MAX_VALUE, hzz = 1;
        boolean blk4v = false;
        long dflv = -1;
        boolean oa = false;
        long dlov = 0;
        double clrv = 0;
        long dmsv = Long.getLong("ftab.dec.ms", 0L);
        int ppp = 0;
        boolean fau = false;
        String fl = "d";
        boolean os = false, fa = true;
        String mm = null;
        variantsOn = Choice.DEFAULT;
        if (arg != null) {
            for (String kv : arg.split("\\+")) {
                int i = kv.indexOf('=');
                if (i <= 0) { continue; }
                String k = kv.substring(0, i), val = kv.substring(i + 1);
                switch (k) {
                    case "model": m = val; break;
                    case "eps": e = Double.parseDouble(val); break;
                    case "epsl": el = Double.parseDouble(val); break;
                    case "atk": at = "1".equals(val); break;
                    case "blk": bl = "1".equals(val); break;
                    case "propose": pr = Integer.parseInt(val); break;
                    case "own": ow = "1".equals(val); break;
                    case "tgt": tg = Integer.parseInt(val); break;
                    case "snap": os = "1".equals(val); break;
                    case "fair": fa = "1".equals(val); break;
                    case "opp": oa = "1".equals(val); break;
                    case "pp": ppp = Integer.parseInt(val); break;
                    case "filt": fl = val; break;
                    case "faudit": fau = "1".equals(val); break;
                    case "keep": mm = "0".equals(val) ? null : val.endsWith(".txt") ? val : "data/models/" + val + ".txt"; break;
                    case "act": ac = val; break;
                    case "ord": aord = val; break;
                    case "live": alv = val; break;
                    case "mem": ame = val; break;
                    case "mask": amk = val; break;
                    case "fast": fst = Integer.parseInt(val); break;
                    case "look": hzz = "players".equalsIgnoreCase(val) || "auto".equalsIgnoreCase(val) || "0".equals(val) ? 0 : Math.max(1, Integer.parseInt(val)); oa = hzz != 1; break;
                    case "fopt": fop = "1".equals(val); break;
                    case "blk4": blk4v = "1".equals(val); break;
                    case "var": variantsOn = "1".equals(val); break;
                    case "dfl": dflv = Long.parseLong(val); break;
                    case "dlo": dlov = Long.parseLong(val); break;
                    case "clr": clrv = Double.parseDouble(val); break;
                    case "dms": dmsv = Long.parseLong(val); break;
                    case "ffix": if ("1".equals(val)) { Feat.FIX = true; } break;
                    default:
                        if (RETIRED.contains(k)) { break; }
                        throw new IllegalArgumentException("Tab: unknown key " + k);
                }
            }
        }
        pr = 0;
        if (tg <= 0 || tg == 4) { tg = Integer.MAX_VALUE; }
        variantsOn = true;
        decLo = dlov;
        clearGap = clrv;
        decMs = dmsv;
        if (m != null && new java.io.File(m + ".fix").isFile()) { Feat.FIX = true; }
        decFloor = dflv;
        propose = pr;
        own = ow;
        fD = fl.contains("d");
        fL = fl.contains("l");
        fAudit = fau;
        if ((fD || fL) && ppp == 0) { ppp = 2; }
        oppC = oa ? 1 : 0; crn = oa ? 2 : 0;
        oppAct = oa; pp = ppp;
        model = Trees.get(m).require(Feat.NAMES);
        eps = e; epsl = el; atk = at; blk = bl;
        tgt = tg;
        hz = hzz;
        ownC = oa ? 1 : 0;
        oneSnap = os;
        fair = fa;
        mmodel = mm == null ? null : Trees.get(mm).require(K2.NAMES);
        Trees cm = null;
        try {
            final String cmPath = System.getProperty("ftab.keep.cmd", "data/models/mulligan_cmd_value.txt");
            if (cmPath != null && !cmPath.isEmpty() && !"none".equals(cmPath)) {
                final Path p = TabAgent.modelPath(cmPath);
                if (Files.exists(p)) { cm = Trees.get(p.toString()).require(KeepCmd.NAMES); }
            }
        } catch (RuntimeException ignored) { cm = null; }
        cmdMullModel = cm;
        blk4 = blk4v;
        ac = actSpec(ac, aord, alv, ame, amk);
        final String actDir = "data/models/";
        act2 = ac == null ? null : Act2.get(ac.endsWith(".txt") ? ac : actDir + ac + ".txt");
        fast = fst >= 1; fastC = fst >= 2; fopt = fop;
        if (act2 != null) {
            try {
                final String js = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(act2.trees.path.replace(".txt", ".handover.json"))),
                    StandardCharsets.UTF_8);
                final java.util.regex.Matcher ma = java.util.regex.Pattern.compile("\"att\":\\s*([0-9.eE+-]+)").matcher(js);
                if (ma.find()) { act2.mAtt = Double.parseDouble(ma.group(1)); }
            } catch (java.io.IOException | RuntimeException ex2) {
                // default mAtt
            }
        }
        attM = act2 == null ? 0.3 : act2.mAtt;
        OurAi.REPL_SCORER = this::chooseReplacement;
        OurAi.MULL_TUCKER = (me, hand, cardsToReturn) ->
                (cmdMullModel != null && me.getGame().getPlayers().size() > 2)
                        ? KeepCmd.bestTuck(cmdMullModel, me, hand, cardsToReturn)
                        : K2.bestTuck(mmodel, me, hand, cardsToReturn);
    }
    Boolean chooseReplacement(Game game, Player me, forge.game.replacement.ReplacementEffect re, SpellAbility effectSA, GameEntity affected) {
        if (game == null || me == null) { return null; }
        if (re == null && effectSA != null && effectSA.getApi() == ApiType.Tap && effectSA.hasParam("ETB") && affected instanceof Card) {
            final Card c = (Card) affected;
            if (me.getLife() <= 4) { return false; }
            final boolean wasTapped = c.isTapped();
            try {
                c.setTapped(true);
                final SpellAbility playTapped = act2 != null ? planOne2(me) : null;
                c.setTapped(false);
                final SpellAbility playUntapped = act2 != null ? planOne2(me) : null;
                if (playUntapped != null && (playTapped == null || playTapped.getHostCard() != playUntapped.getHostCard())) {
                    return true;
                }
                return false;
            } catch (RuntimeException e) {
                return false;
            } finally {
                c.setTapped(wasTapped);
            }
        }
        if (affected instanceof Card && (re == null || re.getMode() == forge.game.replacement.ReplacementType.Moved
                || (effectSA != null && effectSA.getApi() == ApiType.ChangeZone))) {
            final Card c = (Card) affected;
            final Map<?, ?> origParams = effectSA != null ? (Map<?, ?>) effectSA.getReplacingObject(forge.game.ability.AbilityKey.OriginalParams) : null;
            final Object od = origParams != null ? origParams.get(forge.game.ability.AbilityKey.Destination) : null;
            ZoneType origDest = od instanceof ZoneType ? (ZoneType) od : od != null ? ZoneType.smartValueOf(String.valueOf(od)) : null;
            final String rdStr = effectSA != null && effectSA.hasParam("Destination") ? effectSA.getParam("Destination") : null;
            ZoneType replDest = rdStr != null ? ZoneType.smartValueOf(rdStr) : null;
            if (re == null && effectSA != null && effectSA.hasParam("DestinationAlternative") && replDest != null) {
                origDest = ZoneType.smartValueOf(effectSA.getParam("DestinationAlternative"));
            } else if (re == null && origDest == null && c.isCommander() && game.getZoneOf(c) != null) {
                origDest = game.getZoneOf(c).getZoneType();
                replDest = ZoneType.Command;
            }
            if (origDest != null && replDest != null && origDest != replDest) {
                final Player owner = c.getOwner() != null ? c.getOwner() : me;
                final forge.game.zone.Zone zCur = game.getZoneOf(c);
                final forge.game.zone.PlayerZone zOrig = owner.getZone(origDest), zRepl = owner.getZone(replDest);
                if (zOrig != null && zRepl != null) {
                    final List<Card> cur0 = zCur != null ? new ArrayList<>(zCur.getCards()) : null;
                    final List<Card> orig0 = new ArrayList<>(zOrig.getCards());
                    final List<Card> repl0 = new ArrayList<>(zRepl.getCards());
                    try {
                        if (zCur != null && zCur != zOrig) {
                            final List<Card> tmpCur = new ArrayList<>(cur0);
                            tmpCur.remove(c);
                            zCur.setCards(tmpCur);
                        }
                        final List<Card> listOrig = new ArrayList<>(orig0);
                        if (!listOrig.contains(c)) { listOrig.add(c); }
                        zOrig.setCards(listOrig);
                        c.setZone(zOrig);
                        if (DeltaRanker.ACTIVE != null) { DeltaRanker.LAST_ME_VEC.remove(); }
                        final double vFalse = scoreCleanup(game, me, 0, null);
                        final float[] fFalse = DeltaRanker.ACTIVE != null ? DeltaRanker.LAST_ME_VEC.get() : null;

                        zOrig.setCards(orig0);
                        final List<Card> listRepl = new ArrayList<>(repl0);
                        if (!listRepl.contains(c)) { listRepl.add(c); }
                        zRepl.setCards(listRepl);
                        c.setZone(zRepl);
                        if (DeltaRanker.ACTIVE != null) { DeltaRanker.LAST_ME_VEC.remove(); }
                        final double vTrue = scoreCleanup(game, me, 0, null);
                        final float[] fTrue = DeltaRanker.ACTIVE != null ? DeltaRanker.LAST_ME_VEC.get() : null;
                        // ==== [FEAT4 11-27] -Dftab.fix.cmdzone (default ON; =0 off) COMMANDER TO THE COMMAND ZONE: the command zone is
                        // the default; the other zone only when its value is clearly higher (margin ftab.fix.cmdzone.margin, 0.05). Tag CMDZONE ====
                        if (SearchFix.CMDZONE && replDest == ZoneType.Command && c.isCommander()) {
                            final boolean yes = !(vFalse > vTrue + SearchFix.CMDZONE_MARGIN);
                            if (FullSeat.searching || game.isSimulationCopy()) { return yes; }
                            SearchFix.CNT2.incrementAndGet(0);
                            if (yes != (vTrue > vFalse)) { SearchFix.CNT2.incrementAndGet(1); }
                            System.out.println("CMDZONE seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " " + c.getName()
                                + " " + origDest + "->Command " + String.format(Locale.ROOT, "vCmd=%.4f vOther=%.4f", vTrue, vFalse) + " -> " + (yes ? "yes" : "no")
                                + (yes != (vTrue > vFalse) ? " (changed)" : ""));
                            return yes;
                        }
                        // ==== end cmdzone ====
                        if (DeltaRanker.ACTIVE != null && replDest == ZoneType.Command && c.isCommander()
                                && DeltaRanker.ACTIVE.hasOptionWeight("is_cmd_to_command_zone")) {
                            final double sFalse = DeltaRanker.ACTIVE.score(vFalse, vFalse, fFalse);
                            final double sTrue = DeltaRanker.ACTIVE.score(vTrue, vTrue, fTrue)
                                + DeltaRanker.ACTIVE.optDelta("is_cmd_to_command_zone", 1.0);
                            return sTrue >= sFalse;
                        }
                        return vTrue > vFalse;
                    } finally {
                        zOrig.setCards(orig0);
                        zRepl.setCards(repl0);
                        if (zCur != null && cur0 != null) {
                            zCur.setCards(cur0);
                            if (zCur instanceof forge.game.zone.PlayerZone) { c.setZone((forge.game.zone.PlayerZone) zCur); }
                        }
                    }
                }
            }
        }
        return null;
    }
    @Override
    public void gameStart(Game game, RlController ctl) {
        if (eot == null) {
            final Player me0 = ctl.getPlayer();
            final int[] src = new int[game.getRegisteredPlayers().size()];
            src[game.getRegisteredPlayers().indexOf(me0)] = 1;
            eot = new Eot(game, ctl.gameId, p -> p == me0 ? ctl.mulls : 0, src);
            ownEot = true;
            game.subscribeToEvents(eot);
        }
        ctl.aiTypes.addAll(java.util.Arrays.asList("MULLIGAN", "TARGET", "ATTACK", "BLOCK", "USE", "MODE", "CHOOSE", "AMOUNT", "X"));
        if (atk && CombatSnap.OK) { ctl.aiTypes.remove("ATTACK"); }
        if (blk && CombatSnap.OK && Lines.BLOCK_TBA != null && (game.getRegisteredPlayers().size() == 2 || blk4)) { ctl.aiTypes.remove("BLOCK"); }
        if (mmodel != null) { ctl.aiTypes.remove("MULLIGAN"); }
    }
    Next.Answer nextMulligan(Player me, Decision d, RlController ctl) {
        final Next.Answer a = new Next.Answer();
        final StringBuilder hb = new StringBuilder();
        for (Card c : me.getCardsIn(ZoneType.Hand)) { hb.append(hb.length() == 0 ? "" : ", ").append(c.getName()); }
        a.position = "G" + ctl.gameId + " opening hand " + (ctl.mulls + 1) + " | " + hb;
        a.kind = "KEEP";
        if (mmodel == null || me.getCardsIn(ZoneType.Hand).size() <= 1 || ctl.mullReturn >= 3) {
            a.by = "rule (hand size floor / 4-card handover rule: keep)";
            a.alts.add(new Next.Alt("KEEP", "", null, null, "no model asked"));
            return a;
        }
        final boolean freeMull = me.getGame().getPlayers().size() > 2;
        final int em = freeMull ? Math.max(0, ctl.mulls - 1) : ctl.mulls;
        final boolean onPlay = me.getGame().getStartingPlayer() != null ? me.getGame().getStartingPlayer() == me : ctl.mullFirst == me;
        if (freeMull && cmdMullModel != null) {
            final long seed = ctl.gameId * 1000003L + me.getId() * 31L;
            final double[] res = KeepCmd.decide(cmdMullModel, me, ctl.mulls, onPlay, seed);
            final double vKeep = res[0], evMull = res[1];
            return commanderMulligan(a, vKeep, evMull);
        }
        final double pk = mmodel.prob(K2.features(me, em, me.getGame().getRules().getGameType() == forge.game.GameType.Sealed, onPlay));
        a.by = "k2";
        a.alts.add(new Next.Alt("KEEP", "", pk, null, "P(a human keeps)"));
        a.alts.add(new Next.Alt("MULLIGAN", "", 1 - pk, null, null));
        a.score = Math.max(pk, 1 - pk);
        if (pk >= 0.5) { return a; }
        a.kind = "MULLIGAN";
        a.index = 1;
        return a;
    }
    static Next.Answer commanderMulligan(Next.Answer a, double vKeep, double evMull) {
        final boolean keep = vKeep >= evMull;
        a.kind = keep ? "KEEP" : "MULLIGAN";
        a.index = keep ? 0 : 1;
        a.by = String.format(Locale.ROOT, "kcmd (v=%.3f %s ev=%.3f)", vKeep, keep ? ">=" : "<", evMull);
        a.alts.add(new Next.Alt("KEEP", "", vKeep, null, "KeepCmd E[T4 value]"));
        a.alts.add(new Next.Alt("MULLIGAN", "", evMull, null, "KeepCmd E[next mull]"));
        a.score = Math.max(vKeep, evMull);
        return a;
    }

    Next.Answer nextTarget(Player me, Game game, Decision d, RlController ctl) {
        final Object t = pendingTarget;
        final int host = pendingHost;
        final List<Next.Alt> alts = pendingTargetAlts;
        pendingTarget = null;
        pendingHost = -1;
        pendingTargetAlts = null;
        ctl.aiTypes.add("TARGET");
        final Next.Answer a = new Next.Answer();
        a.kind = "TARGET";
        int idx = -1;
        if (t != null && d.sa != null && d.sa.getHostCard() != null && d.sa.getHostCard().getId() == host) {
            for (int i = 0; i < d.opts.size() && idx < 0; i++) {
                if (d.opts.get(i).ref == t) { idx = i; }
            }
            if (idx < 0 && t instanceof Card) {
                for (int i = 0; i < d.opts.size() && idx < 0; i++) {
                    if (d.opts.get(i).ref instanceof Card && ((Card) d.opts.get(i).ref).getId() == ((Card) t).getId()) { idx = i; }
                }
            }
        }
        if (idx >= 0) {
            if (alts != null) { a.alts.addAll(alts); }
            a.what = nameOf(t) + (d.sa.getHostCard() == null ? "" : " (for " + d.sa.getHostCard().getName() + ")");
            for (Next.Alt x : a.alts) {
                if (x.what.equals(nameOf(t))) { a.score = x.score; }
            }
            a.index = idx;
            return a;
        }
        if (d.sa != null && d.opts.size() >= 2 && !linesBroken[0] && !ctl.trialBroken && (game.getCombat() == null || CombatSnap.OK)) {
            final int mulls = ctl.mulls;
            final Set<Integer> known = visible(game, me);
            final SpellAbility root = d.sa.getRootAbility() != null ? d.sa.getRootAbility() : d.sa;
            final forge.game.spellability.TargetChoices savedTgt = d.sa.getTargets();
            curEnds = ends(game, me);
            Lines.ACT.set(oppAct ? this : null);
            fairSalt = 0;
            eot.muted = true;
            try {
                GameMemento m0 = null;
                try {
                    if (!(fast && fair)) { m0 = GameMemento.capture(game); }
                } catch (Throwable e) {
                    noteError(e);
                    linesBroken[0] = true;
                }
                m0 = fast && fair ? fairFast(game, me, ctl) : fairBegin(game, me, ctl, m0);
                if (m0 != null && !linesBroken[0]) {
                    int bestIdx = -1;
                    double bestVal = Double.NEGATIVE_INFINITY;
                    final int tCls = Pod.cls(d.sa);
                    final boolean libReveal = isLibraryRevealTargetSpell(d.sa);
                    final List<Integer> order = new ArrayList<>(d.opts.size());
                    for (int i = 0; i < d.opts.size(); i++) { order.add(i); }
                    if (tCls == Pod.HARM || tCls == Pod.HELP) {
                        order.sort(java.util.Comparator.comparingInt((Integer oi) -> {
                            final Decision.Opt opt = d.opts.get(oi);
                            if ("done".equals(opt.k)) { return 1; }
                            if (!(opt.ref instanceof GameObject)) { return 3; }
                            final int sd = side((GameObject) opt.ref, me);
                            if (tCls == Pod.HARM) { return sd < 0 ? 0 : sd == 0 ? 1 : 2; }
                            return sd > 0 ? 0 : sd == 0 ? 1 : 2;
                        }));
                    }
                    final int limit = Math.min(order.size(), 12);
                    final int samples = libReveal ? 3 : 1;
                    if (Reuse.SHARE) { Reuse.shareReset(); }
                    for (int k = 0; k < limit && !linesBroken[0]; k++) {
                        if (k > 0 && Lines.decOver()) { Lines.decCut(); break; }
                        final int i = order.get(k);
                        final Decision.Opt o = d.opts.get(i);
                        final boolean isDone = "done".equals(o.k);
                        if (!isDone && !(o.ref instanceof GameObject)) { continue; }
                        d.sa.resetTargets();
                        if (!isDone) { d.sa.getTargets().add((GameObject) o.ref); }
                        double vSum = 0.0;
                        int vCnt = 0;
                        for (int sm = 0; sm < samples && !linesBroken[0]; sm++) {
                            if (sm > 0 && Lines.decOver()) { Lines.decCut(); break; }
                            final Lines.FollowCtl fc = new Lines.FollowCtl(game, me, this);
                            fc.ownCont = own;
                            if (Reuse.SHARE && sm == 0) { Reuse.begin(); Reuse.shareArm = k > 0; }
                            final Double vs;
                            try {
                                vs = Lines.trial(game, me, ctl, m0, 700L + 31L * i + 9973L * sm, fc, () -> {
                                    forge.ai.ComputerUtil.playNoStack(me, root, game, true);
                                    return restOfTurn(game, me, mulls, known);
                                }, linesBroken);
                            } finally {
                                Reuse.shareArm = false;
                            }
                            if (Reuse.SHARE && sm == 0 && vs != null) { Reuse.shareRecord(vs); }
                            if (vs != null) { vSum += vs; vCnt++; }
                        }
                        if (vCnt == 0) { continue; }
                        final double v = vSum / vCnt;
                        final double targetPrior = (!isDone && o.ref instanceof Card && ((tCls == Pod.HARM && side((Card) o.ref, me) < 0) || (tCls == Pod.HELP && side((Card) o.ref, me) >= 0)))
                                ? 1e-4 * Math.min(25.0, cardFeatureValue((Card) o.ref)) : 0.0;
                        final double score = v + (isDone ? 1e-5 : targetPrior);
                        a.alts.add(new Next.Alt("TARGET", isDone ? "done (0 targets)" : nameOf(o.ref), score, v, null));
                        if (score > bestVal) {
                            bestVal = score;
                            bestIdx = i;
                        }
                    }
                    if (bestIdx >= 0) {
                        final Decision.Opt bestOpt = d.opts.get(bestIdx);
                        a.index = bestIdx;
                        a.score = bestVal;
                        a.what = "done".equals(bestOpt.k) ? "done (0 targets)" : nameOf(bestOpt.ref);
                        a.by = "lookahead trigger/target evaluation";
                        return a;
                    }
                }
            } finally {
                d.sa.resetTargets();
                if (savedTgt != null) { d.sa.setTargets(savedTgt); }
                fairEnd(game);
                eot.muted = false;
                eot.hook = null;
                Lines.ACT.remove();
                fairSalt = 0;
            }
        }
        a.by = "first legal (our target was not offered)";
        for (int i = 0; i < d.opts.size(); i++) {
            if (!"done".equals(d.opts.get(i).k)) {
                a.index = i;
                a.what = String.valueOf(d.opts.get(i).n);
                break;
            }
        }
        return a;
    }
    List<Next.Alt> pendingTargetAlts;
    static String nameOf(Object o) {
        if (o instanceof Card) {
            final Card c = (Card) o;
            return c.getName().isEmpty() ? "(face-down)" : c.getName() + (c.isCreature() ? " " + c.getNetPower() + "/" + c.getNetToughness() : "");
        }
        if (o instanceof Player) { return "player " + ((Player) o).getName(); }
        return String.valueOf(o);
    }
    static boolean revealsPermanent(SpellAbility sa) {
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            if (part.getApi() == ApiType.DigUntil && "Battlefield".equals(part.getParam("FoundDestination"))
                    && "Library".equals(part.getParamOrDefault("DigZone", "Library"))) { return true; }
        }
        return false;
    }

    // A near-tie exception for a previous option must not lower the bar
    // for subsequent activations. They still have to improve on passing.
    static boolean activationImproves(double score, double incumbent, double pass) {
        return score > Math.max(incumbent, pass) + 1e-6;
    }

    static double passBaseline(List<Double> s, boolean deltaRankerActive) {
        final Double p = s != null && !s.isEmpty() ? s.get(0) : null;
        if (p != null) { return p; }
        if (deltaRankerActive && s != null) {
            for (int i = 1; i < s.size(); i++) {
                if (s.get(i) != null) { return Double.NEGATIVE_INFINITY; }
            }
        }
        return 0.5;
    }

    /** playing this land now (untapped) raises my mana to the cost of a nonland card in hand / commander, OR supplies a
     *  color pip that a card in hand / commander needs and my battlefield currently lacks (e.g. 2nd Red for Comet Storm). */
    static boolean landUnlocksCast(Player me, Card land) {
        try {
            if (land == null || Speed.mayEnterTapped(land)) { return false; }
            final int avail = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me);
            for (Card c : me.getCardsIn(ZoneType.Hand)) {
                if (c.isLand()) { continue; }
                if (c.getCMC() == avail + 1) { return true; }
                if (c.getManaCost() != null && c.getManaCost().countX() > 0 && avail + 1 >= c.getCMC() + c.getManaCost().countX()) { return true; }
            }
            for (Card c : me.getCommanders()) {
                if (c.isInZone(ZoneType.Command) && c.getCMC() + 2 * me.getCommanderCast(c) == avail + 1) { return true; }
            }
            // Color-pip unlock: check if land provides a color where battlefield supply < max pip count of a hand/commander card
            final int lmask = OurAi.landColorMask(land);
            if (lmask != 0) {
                final int[] supply = new int[5];
                for (Card bf : me.getCardsIn(ZoneType.Battlefield)) {
                    if (!bf.isLand() && bf.getManaAbilities().isEmpty()) { continue; }
                    final int m = OurAi.landColorMask(bf);
                    for (int i = 0; i < 5; i++) { if ((m & (1 << i)) != 0) { supply[i]++; } }
                }
                final List<Card> check = new ArrayList<>();
                for (Card c : me.getCardsIn(ZoneType.Hand)) { if (!c.isLand()) { check.add(c); } }
                for (Card c : me.getCommanders()) { if (c.isInZone(ZoneType.Command)) { check.add(c); } }
                for (Card c : check) {
                    if (c.getManaCost() == null) { continue; }
                    final int[] pips = new int[5];
                    for (forge.card.mana.ManaCostShard sh : c.getManaCost()) {
                        final byte cm = sh.getColorMask();
                        if ((cm & forge.card.MagicColor.WHITE) != 0) { pips[0]++; }
                        if ((cm & forge.card.MagicColor.BLUE) != 0) { pips[1]++; }
                        if ((cm & forge.card.MagicColor.BLACK) != 0) { pips[2]++; }
                        if ((cm & forge.card.MagicColor.RED) != 0) { pips[3]++; }
                        if ((cm & forge.card.MagicColor.GREEN) != 0) { pips[4]++; }
                    }
                    for (int i = 0; i < 5; i++) {
                        if ((lmask & (1 << i)) != 0 && pips[i] > supply[i]) { return true; }
                    }
                }
            }
        } catch (RuntimeException e) { /* no bonus */ }
        return false;
    }

    /** this land enters tapped, I hold an untapped-entering land too, and nothing in my hand / command zone is castable this turn even
     *  with one more mana - so the tapped one is free now */
    static boolean tappedLandIsFree(Player me, Card land) {
        try {
            if (land == null || !Speed.mayEnterTapped(land)) { return false; }
            // Never a bounce/karoo land (which returns a land to hand on ETB and loops if played early)
            if (isKarooText(land)) { return false; }
            for (forge.game.trigger.Trigger t : land.getTriggers()) {
                final String td = String.valueOf(t.getParam("TriggerDescription")).toLowerCase(Locale.ROOT);
                if (td.contains("return a land") || td.contains("sacrifice")) { return false; }
            }
            boolean otherUntapped = false;
            final int avail = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me);
            for (Card c : me.getCardsIn(ZoneType.Hand)) {
                if (c.isLand()) { if (c != land && !Speed.mayEnterTapped(c)) { otherUntapped = true; } continue; }
                if (c.getCMC() <= avail + 1) { return false; }
            }
            if (!otherUntapped) { return false; }
            for (Card c : me.getCommanders()) {
                if (c.isInZone(ZoneType.Command) && c.getCMC() + 2 * me.getCommanderCast(c) <= avail + 1) { return false; }
            }
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {   // mana sinks: an untapped land could still pay for an ability
                for (SpellAbility x : c.getSpellAbilities()) { if (x.isActivatedAbility() && !x.isManaAbility() && x.getPayCosts() != null && x.getPayCosts().hasManaCost()) { return false; } }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    /** crewing a Vehicle that is already tapped: it can neither attack nor block, the crew is tapped for nothing */
    static boolean crewOfTapped(SpellAbility sa) {
        try { return sa.isCrew() && sa.getHostCard() != null && sa.getHostCard().isTapped(); } catch (RuntimeException e) { return false; }
    }

    /**
     * True when nothing currently on the stack poses a threat or timing window that would make
     * deferring an untargeted ability or pure P/T pump unsafe (no sweepers, no opponent instants,
     * no removal/attach/protection/combat-relevant effects, and nothing targeting our team or host).
     */
    static boolean stackSafeForDefer(Game game, Player me, SpellAbility opt) {
        if (game == null || me == null) { return false; }
        if (game.getStack().isEmpty()) { return true; }
        try {
            final Card host = opt == null ? null : opt.getHostCard();
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility sa = si.getSpellAbility();
                if (sa == null) { return false; }
                final Player act = si.getActivatingPlayer();
                if (sa.isSpell() && sa.getHostCard() != null && sa.getHostCard().isInstant() && act != null && me.isOpponentOf(act)) {
                    return false;
                }
                for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                    if (x.usesTargeting() && x.getTargets() != null) {
                        for (forge.game.GameObject t : x.getTargets()) {
                            if (t == me || (host != null && t == host)) { return false; }
                            if (t instanceof Card) {
                                final Player c = ((Card) t).getController();
                                if (c != null && !me.isOpponentOf(c)) { return false; }
                            }
                            if (t instanceof Player && !me.isOpponentOf((Player) t)) { return false; }
                        }
                    }
                    final ApiType a = x.getApi();
                    if (a == null) { continue; }
                    switch (a) {
                        case DestroyAll: case SacrificeAll: case DamageAll: case ChangeZoneAll: case TapAll:
                        case Destroy: case Sacrifice: case DealDamage: case LoseLife: case Fight:
                        case Counter: case GainControl: case ExchangeControl: case Discard: case Mill:
                        case Attach: case Phases: case Protection: case Charm: case GenericChoice:
                        case EndTurn: case SkipTurn: case Fog:
                            return false;
                        case ChangeZone:
                            if (String.valueOf(x.getParam("Origin")).contains("Battlefield")
                                    || String.valueOf(x.getParam("Origin")).contains("Hand")) {
                                return false;
                            }
                            break;
                        default:
                            break;
                    }
                }
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // The usual defer filter excludes every phase-restricted action. A window
    // that extends into combat still leaves a choice after the active player
    // commits their main-phase plays. Score that flexibility without pruning.
    static boolean canWaitForCombat(SpellAbility sa, PhaseType phase, boolean reversed) {
        if (reversed || phase == null || !phase.isBefore(PhaseType.COMBAT_DECLARE_ATTACKERS)
                || sa.getRestrictions() == null || sa.getRestrictions().isSorcerySpeed()) { return false; }
        final var phases = sa.getRestrictions().getPhases();
        return phases != null && phases.contains(phase) && phases.contains(PhaseType.COMBAT_BEGIN)
                && phases.contains(PhaseType.COMBAT_DECLARE_ATTACKERS)
                && SearchFix.deferrable(sa, phase == PhaseType.UPKEEP, true);
    }

    /** an instant-speed spell or ability that only raises power / toughness until end of turn (no keyword, no other effect) */
    static boolean ptBoostOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getApi() != ApiType.Pump && root.getApi() != ApiType.PumpAll) { return false; }
            if (root.isSpell() && root.getHostCard() != null && !root.getHostCard().isInstant() && !root.getHostCard().hasKeyword(Keyword.FLASH)) { return false; }
            if (root.getRestrictions() != null && root.getRestrictions().isSorcerySpeed()) { return false; }
            if (root.hasParam("KW") || root.hasParam("Duration") || root.getSubAbility() != null) { return false; }
            if (!root.hasParam("NumAtt") && !root.hasParam("NumDef")) { return false; }
            for (String k : new String[]{"NumAtt", "NumDef"}) {
                if (root.hasParam(k) && root.getParam(k).trim().startsWith("-")) { return false; }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    /**
     * Checks a single-target harmful removal spell/ability for two clear misplays:
     * (1) Zero legal opponent targets (only our own or our teammate's permanents â€” e.g. Exile targeting ally's attacker).
     * (2) Every legal opponent target is already targeted by our own team's unopposed removal/pacify spell on the stack
     *     (e.g. casting Swords to Plowshares in response to our own Imprisoned in the Moon on the same creature).
     * Returns a short reason string if the option should be deferred/vetoed, else null.
     */
    static String redundantOrTeamOnlyHarm(Game game, Player me, SpellAbility sa) {
        if (game == null || me == null || sa == null) { return null; }
        try {
            if (Pod.cls(sa) != Pod.HARM || OurAi.helpful(sa) || isLibraryRevealTargetSpell(sa)) { return null; }
            // Never veto sweepers or spells that explicitly target only our own permanents (e.g. Showstopping Surprise)
            for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                final ApiType a = x.getApi();
                if (a == ApiType.DestroyAll || a == ApiType.DamageAll || a == ApiType.SacrificeAll || a == ApiType.ChangeZoneAll) {
                    return null;
                }
            }
            final SpellAbility ta = oneTarget(sa);
            if (ta == null || ta.getTargetRestrictions() == null) { return null; }
            final String vt = String.valueOf(ta.getParam("ValidTgts"));
            if (vt.contains("YouCtrl") || vt.contains("YouOwn")) { return null; }
            final TargetRestrictions tr = ta.getTargetRestrictions();
            final java.util.List<GameEntity> oppTgts = new ArrayList<>();
            boolean hasAny = false;
            for (GameEntity e : tr.getAllCandidates(ta)) {
                if (!ta.canTarget(e)) { continue; }
                hasAny = true;
                if (side(e, me) < 0) { oppTgts.add(e); }
            }
            if (!hasAny) { return null; }
            if (oppTgts.isEmpty()) {
                // Allow emergency self-removal for life gain (e.g. Swords on own creature at <= 5 life)
                if (me.getLife() <= 5) {
                    for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                        if (x.getApi() == ApiType.GainLife) { return null; }
                    }
                }
                return "harmful targeted effect has no opponent targets (would only hit my own team)";
            }
            if (!game.getStack().isEmpty()) {
                // Collect opponent permanents already being removed/pacified by an unopposed friendly spell at the top of the stack
                final java.util.Set<GameObject> alreadyRemoved = new HashSet<>();
                for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                    final SpellAbility s = si.getSpellAbility();
                    final Player act = si.getActivatingPlayer();
                    if (s == null || act == null) { break; }
                    if (me.isOpponentOf(act)) { break; } // an opponent responded above our spell: allow follow-up!
                    final boolean removes = Pod.cls(s) == Pod.HARM
                            || (s.getApi() == ApiType.Attach && s.getHostCard() != null && s.getHostCard().isAura() && !OurAi.helpful(s));
                    if (removes) {
                        for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                            if (x.usesTargeting() && x.getTargets() != null) {
                                for (GameObject t : x.getTargets()) { alreadyRemoved.add(t); }
                            }
                        }
                    }
                }
                if (!alreadyRemoved.isEmpty()) {
                    boolean allCovered = true;
                    for (GameEntity e : oppTgts) {
                        if (!alreadyRemoved.contains(e)) { allCovered = false; break; }
                    }
                    if (allCovered) {
                        return "defer: every opponent target is already targeted by my team's unopposed removal on the stack";
                    }
                }
            }
            return null;
        } catch (RuntimeException e) { return null; }
    }

    /** true when sa is a pure "grant flash to next spell this turn" effect (e.g. Progenitor's Icon, Quicken-style) */
    static boolean isCastWithFlashOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getApi() != ApiType.Effect || root.getSubAbility() != null || !root.hasParam("StaticAbilities")) { return false; }
            final Card h = root.getHostCard();
            if (h == null) { return false; }
            for (String sv : root.getParam("StaticAbilities").split(",")) {
                final String def = h.getSVar(sv.trim());
                if (def == null || !def.contains("Mode$ CastWithFlash")) { return false; }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    // An attack on a teammate need not threaten anything this spell can save.
    // Check both the legal targets and what actually changed compared to passing.
    static boolean protectionCanWait(Game game, Player me, SpellAbility sa, NoopEot.T pass, NoopEot.T play) {
        if (!sa.isSpell() || !sa.usesTargeting() || sa.getSubAbility() != null || sa.hasParam("Duration")
                || !sa.getHostCard().isInZone(ZoneType.Hand) || !game.getStack().isEmpty()
                || !game.getPhaseHandler().getPlayerTurn().isOpponentOf(me)) { return false; }
        if (sa.getApi() == ApiType.Phases) {
            if (sa.hasParam("PhaseInOrOut") || sa.hasParam("WontPhaseInNormal") || sa.hasParam("AllValid")) { return false; }
        } else if (sa.getApi() != ApiType.Protection && !indestructibleOrRegenOnly(sa)) {
            return false;
        }
        final Combat combat = game.getCombat();
        if (combat == null || !SearchFix.deferrable(sa, false, true)) { return false; }
        for (GameEntity target : sa.getTargetRestrictions().getAllCandidates(sa)) {
            if (!(target instanceof Card c) || me.isOpponentOf(c.getController()) || c.getAttachedTo() != null
                    || combat.isAttacking(c) || combat.isBlocking(c) || !combat.getAttackersOf(c).isEmpty()) { return false; }
        }
        // A cast trigger can still change damage, remove a combatant or win.
        if (pass == null || play == null || pass.life.size() != play.life.size()) { return false; }
        for (int i = 0; i < pass.life.size(); i++) {
            if (!java.util.Arrays.equals(pass.life.get(i), play.life.get(i))) { return false; }
        }
        for (Card c : combat.getAttackers()) {
            if (!java.util.Objects.equals(pass.bf.get(c.getId()), play.bf.get(c.getId()))) { return false; }
        }
        for (Card c : combat.getAllBlockers()) {
            if (!java.util.Objects.equals(pass.bf.get(c.getId()), play.bf.get(c.getId()))) { return false; }
        }
        return true;
    }

    /** only grants indestructible or regenerates (or purely defensive prevent-damage / cant-change-life subabilities) until EOT */
    static boolean indestructibleOrRegenOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.hasParam("Duration")) { return false; }
            boolean hasDef = false;
            for (SpellAbility cur = root; cur != null; cur = cur.getSubAbility()) {
                if (cur.hasParam("Duration")) { return false; }
                final ApiType a = cur.getApi();
                if (a == ApiType.Regenerate || a == ApiType.PreventDamage) {
                    hasDef = true;
                } else if (a == ApiType.Pump || a == ApiType.PumpAll) {
                    if (cur.hasParam("NumAtt") || cur.hasParam("NumDef") || !cur.hasParam("KW")) { return false; }
                    boolean anyKw = false;
                    for (String kw : cur.getParam("KW").split(" & ")) {
                        final String k = kw.trim().toLowerCase(Locale.ROOT);
                        if (k.isEmpty()) { continue; }
                        if (!k.equals("indestructible") && !k.equals("hexproof") && !k.equals("shroud")) { return false; }
                        anyKw = true;
                    }
                    if (!anyKw) { return false; }
                    hasDef = true;
                } else if (a == ApiType.Effect) {
                    final String st = String.valueOf(cur.getParam("StaticAbilities"));
                    if (!st.contains("CantChangeLife") && !st.contains("PreventDamage")) { return false; }
                    hasDef = true;
                } else {
                    return false;
                }
            }
            return hasDef;
        } catch (RuntimeException e) { return false; }
    }

    /** only grants shroud or hexproof until end of turn (no P/T boost, no subability, no permanent duration) */
    static boolean shroudOrHexproofOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getSubAbility() != null || root.hasParam("Duration")) { return false; }
            if ((root.getApi() != ApiType.Pump && root.getApi() != ApiType.PumpAll) || root.hasParam("NumAtt") || root.hasParam("NumDef") || !root.hasParam("KW")) { return false; }
            boolean any = false;
            for (String kw : root.getParam("KW").split(" & ")) {
                final String k = kw.trim().toLowerCase(Locale.ROOT);
                if (k.isEmpty()) { continue; }
                if (!(k.equals("shroud") || k.equals("hexproof"))) { return false; }
                any = true;
            }
            return any;
        } catch (RuntimeException e) { return false; }
    }

    /** true when an opponent currently has a spell or ability on the stack targeting our team or one of our team's permanents */
    static boolean stackHasOppTargetingTeam(Game game, Player me) {
        if (game == null || me == null || game.getStack().isEmpty()) { return false; }
        try {
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility sa = si.getSpellAbility();
                final Player act = si.getActivatingPlayer();
                if (sa == null || act == null || !me.isOpponentOf(act)) { continue; }
                for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                    if (x.usesTargeting() && x.getTargets() != null) {
                        for (forge.game.GameObject t : x.getTargets()) {
                            if (t == me) { return true; }
                            if (t instanceof Card) {
                                final Player c = ((Card) t).getController();
                                if (c != null && !me.isOpponentOf(c)) { return true; }
                            }
                            if (t instanceof Player && !me.isOpponentOf((Player) t)) { return true; }
                        }
                    }
                }
            }
            return false;
        } catch (RuntimeException e) { return true; }
    }

    /** only grants flying until end of turn (useful for attacking or blocking while untapped, useless when tapped or post-blockers) */
    static boolean flyingOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getSubAbility() != null || root.hasParam("Duration")) { return false; }
            if ((root.getApi() != ApiType.Pump && root.getApi() != ApiType.PumpAll) || root.hasParam("NumAtt") || root.hasParam("NumDef") || !root.hasParam("KW")) { return false; }
            return "flying".equals(root.getParam("KW").trim().toLowerCase(Locale.ROOT));
        } catch (RuntimeException e) { return false; }
    }

    /** only grants attack evasion until end of turn: "can't be blocked" effects and pumps whose keywords are all evasion ones */
    static boolean evasionOnly(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getSubAbility() != null || root.hasParam("Duration")) { return false; }
            if (root.getApi() == ApiType.Effect) {
                if (root.hasParam("Abilities") || root.hasParam("Triggers") || root.hasParam("ReplacementEffects")) { return false; }
                if (!root.hasParam("StaticAbilities")) { return "MakeUnblockable".equals(root.getParam("AILogic")); }
                // The AI hint may just say Pump. Check every granted static ability for attack evasion.
                for (String sv : root.getParam("StaticAbilities").split(",")) {
                    if (!root.getSVar(sv.trim()).startsWith("Mode$ CantBlockBy |")) { return false; }
                }
                return true;
            }
            if ((root.getApi() != ApiType.Pump && root.getApi() != ApiType.PumpAll) || root.hasParam("NumAtt") || root.hasParam("NumDef") || !root.hasParam("KW")) { return false; }
            for (String kw : root.getParam("KW").split(" & ")) {
                final String k = kw.trim().toLowerCase(Locale.ROOT);
                if (!(k.equals("trample") || k.equals("menace") || k.equals("haste") || k.equals("fear") || k.equals("intimidate") || k.equals("shadow")
                        || k.equals("horsemanship") || k.equals("skulk") || k.contains("can't be blocked"))) { return false; }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    /** the share (0..1) of my life the opponents' creatures could deal on their next attack if these creatures of mine attack now:
     *  every creature of mine that stays untapped stops one attacker, the biggest first */
    static double exposure(Player me, java.util.Collection<Card> attackers) {
        return exposure(me, attackers, true);
    }
    static double exposure(Player me, java.util.Collection<Card> attackers, boolean includeCoverage) {
        try {
            int home = 0;
            for (Card c : me.getCreaturesInPlay()) {
                final boolean goes = attackers.contains(c);
                if ((goes ? c.hasKeyword(Keyword.VIGILANCE) : !c.isTapped()) && !c.hasKeyword("CARDNAME can't block.")) { home++; }
            }
            final List<Integer> pows = new ArrayList<>();
            double uncovered = 0;
            for (Player q : me.getGame().getPlayers()) {
                if (q == me || !q.isOpponentOf(me) || q.hasLost()) { continue; }
                final int start = pows.size();
                for (Card c : q.getCreaturesInPlay()) {
                    final int pw = Math.max(0, c.getNetCombatDamage()) * (c.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
                    if (pw > 0 && !c.hasKeyword(Keyword.DEFENDER)) { pows.add(pw); }
                }
                // Damage relative to life already prices a single attacker. For a
                // wider board, also price the extra bodies that can get past a
                // single block. Opponents attack on separate turns.
                final int threats = pows.size() - start;
                final int extra = threats - Math.max(1, home);
                if (includeCoverage && extra > 0) { uncovered = Math.max(uncovered, extra / (double) threats); }
            }
            pows.sort(java.util.Collections.reverseOrder());
            int dmg = 0;
            for (int i = home; i < pows.size(); i++) { dmg += pows.get(i); }
            return Math.max(uncovered, dmg / (double) Math.max(1, me.getLife()));
        } catch (RuntimeException e) { return 0.0; }
    }
    static double exposeDelta(Player me, java.util.Collection<Card> attackers, double expose0) {
        if (attackers == null || attackers.isEmpty()) { return 0.0; }
        final double ex = exposure(me, attackers);
        // Clipping both endpoints at lethal hid the cost of sending away
        // the final blocker. Saturate the difference instead.
        return ex >= 0.5 && ex > expose0 ? DeltaRanker.ACTIVE.optDelta("opt_attack_exposes_me", Math.min(1, ex - expose0)) : 0.0;
    }

    static final int LOOP_MAX = Integer.getInteger("ftab.loop.max", 0);   // optional hard cap on uses per turn; 0 = none
    int loopTurn = -1;
    final Map<String, Integer> loopCnt = new HashMap<>();
    final Map<String, java.util.Set<String>> loopSeen = new HashMap<>();   // ability -> boards on which it was chosen this turn
    final Map<String, Integer> loopStack = new HashMap<>();                // ability -> stack size when last chosen
    final java.util.Set<String> loopDead = new java.util.HashSet<>();      // abilities whose use led back to a board already seen
    // FAST REPEAT: an ability without targets that the search chose REPEAT_AFTER times in a row this turn, each time changing
    // the board, is repeated without a new search while the same options are offered at the same stack depth and it costs me no life, cards in hand,
    // library cards, permanents or floating mana - up to REPEAT_MAX uses in the turn, then it is not offered again this turn. (A token maker
    // with an energy engine was searched 62 times in one turn, about 14 s each, and the game never left that turn.)
    static final int REPEAT_AFTER = Integer.getInteger("ftab.loop.repeat.after", 2);
    static final int REPEAT_MAX = Integer.getInteger("ftab.loop.repeat.max", 100);
    String loopLastKey; String loopLastOpts; LoopResources loopLastRes; int loopRun;
    record LoopResources(int life, int hand, int library, int permanents, int tokens, int floatingMana) {
        boolean preserves(LoopResources previous) {
            return life >= previous.life && hand >= previous.hand && library >= previous.library
                    && permanents >= previous.permanents && tokens >= previous.tokens
                    && floatingMana >= previous.floatingMana;
        }
    }
    static LoopResources loopRes(Player me) {
        // A sacrificed token may have been a blocker. Count it separately so making
        // a token also cannot hide the cost of sacrificing a nontoken permanent.
        int permanents = 0, tokens = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isToken()) { tokens++; } else { permanents++; }
        }
        return new LoopResources(me.getLife(), me.getCardsIn(ZoneType.Hand).size(),
                me.getCardsIn(ZoneType.Library).size(), permanents, tokens, me.getManaPool().totalMana());
    }
    static String loopOpts(Player me, Decision d, String[] why) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 1; i < d.opts.size(); i++) { if (why[i] == null) { sb.append(d.opts.get(i).k).append(':').append(loopKey(me, d.opts.get(i))).append(';'); } }
        return sb.toString();
    }
    /** What a player would call "the board": every permanent (controller, tapped unless it is a mana source, counters, size,
     *  damage, regeneration shields, attachment, keywords), life, player counters, effect cards in the command zone, my hand, other hands' sizes, library tops, graveyard / exile sizes
     *  and floating mana. Tapped mana sources are left out so that paying a cost alone does not count as a change. */
    static String loopBoard(Game game, Player me) {
        return loopBoard(game, me, null);
    }
    private static String loopBoard(Game game, Player me, Card added) {
        final StringBuilder sb = new StringBuilder(512);
        try {
            for (Player p : game.getPlayers()) {
                sb.append('P').append(p.getId()).append(':').append(p.getLife()).append(':').append(p.getCounters().hashCode())
                  .append(':').append(p.getCardsIn(ZoneType.Hand).size()).append(':').append(p.getCardsIn(ZoneType.Graveyard).size())
                  .append(':').append(p.getCardsIn(ZoneType.Exile).size()).append(':').append(p.getCardsIn(ZoneType.Library).size())
                  .append(':').append(p.getCardsIn(ZoneType.Command).size());   // effect cards: shields, "until end of turn" effects
                final forge.game.card.CardCollectionView lib = p.getCardsIn(ZoneType.Library);
                if (!lib.isEmpty()) { sb.append(':').append(lib.getFirst().getId()); }
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    if (c == added) { continue; }
                    final boolean manaSrc = c.isLand() || !c.getManaAbilities().isEmpty();
                    sb.append('|').append(c.getId()).append(manaSrc ? '-' : c.isTapped() ? 'T' : 'U').append(c.isPhasedOut() ? 'o' : 'i')
                      .append(c.getCounters().hashCode()).append(',').append(c.getDamage()).append(',').append(c.getShieldCount());
                    if (c.isCreature()) { sb.append(',').append(c.getNetPower()).append('/').append(c.getNetToughness()); }
                    final forge.game.GameEntity at = c.getEntityAttachedTo();
                    if (at != null) { sb.append('@').append(at.getId()); }
                    sb.append(',').append(c.getKeywords().size()).append(',').append(c.getType().toString().hashCode());
                }
            }
            for (Card c : me.getCardsIn(ZoneType.Hand)) { sb.append('h').append(c.getId()); }
            sb.append('m').append(me.getManaPool().totalMana());
        } catch (RuntimeException e) {
            return "?" + System.nanoTime();   // unknown board: never equal to another
        }
        return sb.toString();
    }
    // Avoid replaying the same batch of allied token triggers at every
    // priority after a winning pass or an exhausted search with no comparison.
    // Never skip a resolution. Check the next stack object, new token, board
    // and legal options each time, and search again before the last trigger.
    private final Map<Integer, TriggerPass> triggerPasses = new HashMap<>();

    record TriggerPass(SpellAbilityStackInstance next, int depth, Player owner,
                       Set<Card> permanents, String board, String options) {
        static boolean unopposedPass(List<Double> scores, boolean timedOut) {
            if (scores.isEmpty()) { return false; }
            for (int i = 1; i < scores.size(); i++) {
                if (scores.get(i) != null) { return false; }
            }
            return timedOut || scores.get(0) != null && scores.get(0) >= 100.0;
        }

        private static boolean producesToken(SpellAbility effect) {
            if (effect == null || effect.usesTargeting() || effect.getSubAbility() != null
                    || effect.hasParam("UnlessCost") || effect.hasParam("OptionalDecider")) { return false; }
            if (effect.getApi() == ApiType.Branch) {
                return producesToken(effect.getAdditionalAbility("TrueSubAbility"))
                        && producesToken(effect.getAdditionalAbility("FalseSubAbility"));
            }
            return effect.getApi() == ApiType.Token || effect.getApi() == ApiType.CopyPermanent
                    && "Self".equals(effect.getParam("Defined"));
        }

        static TriggerPass capture(Game game, Player me, Decision d, String[] why) {
            final var it = game.getStack().iterator();
            if (!it.hasNext()) { return null; }
            final SpellAbilityStackInstance top = it.next();
            if (!it.hasNext()) { return null; }
            final SpellAbilityStackInstance next = it.next();
            final Player owner = top.getActivatingPlayer();
            if (owner == null || me.isOpponentOf(owner) || next.getActivatingPlayer() != owner
                    || !(top.getSpellAbility() instanceof WrappedAbility a)
                    || !(next.getSpellAbility() instanceof WrappedAbility b)
                    || !producesToken(a.getWrappedAbility()) || !producesToken(b.getWrappedAbility())
                    || !a.getHostCard().getName().equals(b.getHostCard().getName())
                    || !a.getWrappedAbility().getMapParams().equals(b.getWrappedAbility().getMapParams())) { return null; }
            for (int i = 1; i < d.opts.size(); i++) {
                if (!(d.opts.get(i).ref instanceof SpellAbility sa) || !SearchFix.untied(sa, game)) { return null; }
            }
            return new TriggerPass(next, game.getStack().size(), owner, Set.copyOf(owner.getCardsIn(ZoneType.Battlefield)),
                    loopBoard(game, me), loopOpts(me, d, why));
        }

        boolean continues(Game game, Player me, TriggerPass current) {
            if (current == null || game.getStack().peek() != next || current.depth != depth - 1
                    || !options.equals(current.options) || current.permanents.size() != permanents.size() + 1
                    || !current.permanents.containsAll(permanents)) { return false; }
            for (Card c : current.permanents) {
                if (!permanents.contains(c)) {
                    return c.isToken() && (game.getCombat() == null || !game.getCombat().isAttacking(c) && !game.getCombat().isBlocking(c))
                            && board.equals(loopBoard(game, me, c));
                }
            }
            return false;
        }
    }

    static String loopKey(Player me, Decision.Opt o) {
        final Card h = o.ref instanceof SpellAbility ? ((SpellAbility) o.ref).getHostCard() : null;
        return me.getId() + "|" + (h == null ? o.n : h.getName()) + "|" + o.txt;
    }

    static boolean fogWithoutCombat(Game game, Player me, SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
            if (root.getApi() != ApiType.Fog) { return false; }
            final PhaseHandler ph = game.getPhaseHandler();
            final Player active = ph.getPlayerTurn();
            if (active == null || !active.isOpponentOf(me)) { return true; }
            return ph.getPhase() != null && ph.getPhase().isAfter(PhaseType.COMBAT_DAMAGE);
        } catch (RuntimeException e) { return false; }
    }

    static boolean isLibraryRevealTargetSpell(SpellAbility sa) {
        if (sa == null) { return false; }
        final SpellAbility root = sa.getRootAbility() != null ? sa.getRootAbility() : sa;
        if (SearchFix.touchesLibrary(root)) { return true; }
        for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
            final ApiType a = x.getApi();
            if (a == ApiType.Shuffle || a == ApiType.Dig || a == ApiType.DigUntil || a == ApiType.Reveal) { return true; }
        }
        return false;
    }

    static boolean includeTargetCandidate(int side, boolean isPlayer, boolean allowAlly) {
        return side != 0 || allowAlly;
    }

    private List<GameObject> targetCandidates(SpellAbility sa, Player me) {
        final SpellAbility ta = oneTarget(sa);
        if (ta == null) { return null; }
        final TargetRestrictions tr = ta.getTargetRestrictions();
        final List<Card> theirs = new ArrayList<>(), mine = new ArrayList<>(), ally = new ArrayList<>();
        final List<Player> pls = new ArrayList<>();
        final GameEntity curAttached = sa.getApi() == ApiType.Attach && sa.getHostCard() != null ? sa.getHostCard().getAttachedTo() : null;
        final boolean libReveal = isLibraryRevealTargetSpell(sa);
        final boolean curseAttach = sa.getApi() == ApiType.Attach && sa.getHostCard() != null && sa.getHostCard().getType().hasSubtype("Curse");
        final boolean allowAlly = libReveal || curseAttach || OurAi.helpful(sa) || Pod.cls(sa) != Pod.HARM;
        for (GameEntity e : tr.getAllCandidates(ta)) {
            if (curAttached != null && e == curAttached) { continue; }
            if (!ta.canTarget(e)) { continue; }
            final int s = side(e, me);
            if (e instanceof Player) {
                if (includeTargetCandidate(s, true, allowAlly)) { pls.add((Player) e); }
            } else if (e instanceof Card) {
                if (s > 0) { mine.add((Card) e); }
                else if (s < 0) { theirs.add((Card) e); }
                else if (includeTargetCandidate(s, false, allowAlly)) { ally.add((Card) e); }
            }
        }
        if (theirs.size() + mine.size() + ally.size() + pls.size() < 2) { return null; }
        final java.util.Comparator<Card> big = (u, w) -> Double.compare(cardFeatureValue(w), cardFeatureValue(u)) != 0 ? Double.compare(cardFeatureValue(w), cardFeatureValue(u)) : Integer.compare(u.getId(), w.getId());
        theirs.sort(big);
        mine.sort(libReveal ? big.reversed() : big);
        ally.sort(libReveal ? big.reversed() : big);
        final List<double[]> order = new ArrayList<>();
        final List<GameObject> all = new ArrayList<>();
        for (int r = 0; r < theirs.size(); r++) { order.add(new double[]{all.size(), r < 2 ? r : 2 * r}); all.add(theirs.get(r)); }
        for (int r = 0; r < mine.size(); r++) { order.add(new double[]{all.size(), r == 0 ? 2 : 2 * r + 3}); all.add(mine.get(r)); }
        for (int r = 0; r < ally.size(); r++) { order.add(new double[]{all.size(), r == 0 ? 2.5 : 2 * r + 3.5}); all.add(ally.get(r)); }
        int k = 0;
        for (Player p : pls) { order.add(new double[]{all.size(), p == me ? 50 : side(p, me) == 0 ? 3.5 + 0.1 * (k++) : 3 + 0.1 * (k++)}); all.add(p); }
        order.sort((u, w) -> Double.compare(u[1], w[1]));
        final List<GameObject> out = new ArrayList<>();
        for (int r = 0; r < order.size() && r < tgt; r++) { out.add(all.get((int) order.get(r)[0])); }
        return out;
    }
    private static double cardFeatureValue(Card c) {
        if (c == null) { return 0.0; }
        if (c.isLand() && !c.isCreature()) { return 0.2; }
        final float[] v = Feat.vec(c);
        final double q = v != null && v.length > 0 ? Math.max(0.0, v[0]) * 10.0 : 0.0;
        final Float rt = Feat.rate(c);
        final double r = rt != null ? Math.max(0.0, rt) * 5.0 : 0.0;
        final double cmd = c.isCommander() ? 6.0 : 0.0;
        final double pt = c.isCreature() ? Math.max(0, c.getNetPower()) + Math.max(0, c.getNetToughness()) : 3.0;
        final double eq = (c.hasCardAttachments() ? 2.5 : 0.0) + c.getCounters(forge.game.card.CounterEnumType.P1P1);
        final double faceDown = c.getName().isEmpty() ? -3.0 : 0.0;
        return c.getCMC() * 1.5 + q + r + cmd + pt + eq + faceDown;
    }
    static boolean confirmedTarget(double original, double replay, double alternative) {
        return Double.isFinite(alternative) && Math.min(original, replay) > alternative + epst;
    }

    /** PASS value for stopping a series of consistently inferior target trials. */
    double tlPassRef = Double.NaN;
    static final java.util.concurrent.atomic.AtomicLong TGTFLAT_N = new java.util.concurrent.atomic.AtomicLong();
    private Double targetLines(Game game, Player me, RlController ctl, GameMemento m0, Decision d, int i, Set<Integer> known, int mulls, double vAi,
                               GameObject[] out, List<Next.Alt> alts, long decStartNs, Card searched, double bestSoFar) {
        final Decision.Opt o = d.opts.get(i);
        if (!(o.ref instanceof SpellAbility) || "land".equals(o.k)) { return null; }
        final SpellAbility sa = (SpellAbility) o.ref;
        List<GameObject> cand;
        try {
            cand = targetCandidates(sa, me);
        } catch (RuntimeException e) {
            return null;
        }
        if (cand == null || cand.size() < 2) { return null; }
        if (podOn(game)) {
            try { cand = Pod.filter(me, sa, cand); } catch (RuntimeException e) { /* keep */ }
        }
        final int tCls = Pod.cls(sa);
        final int maxTl = sa.getApi() == ApiType.Attach ? 2 : 3;
        if (cand.size() > maxTl) {
            cand = new ArrayList<>(cand);
            cand.sort((a, b) -> {
                final double va = a instanceof Card ? cardFeatureValue((Card) a) : 15.0;
                final double vb = b instanceof Card ? cardFeatureValue((Card) b) : 15.0;
                return Double.compare(vb, va);
            });
        }
        double bv = vAi + epst;
        GameObject best = null;
        int j = 0;
        int tlN = 0; double tlLo = Double.POSITIVE_INFINITY, tlHi = Double.NEGATIVE_INFINITY;
        double replay = Double.NEGATIVE_INFINITY, alternative = Double.NEGATIVE_INFINITY;
        final double refBar = Double.isNaN(tlPassRef) ? bestSoFar : Math.max(tlPassRef, bestSoFar);
        final Set<String> seenTok = new HashSet<>();
        for (GameObject t : cand) {
            if (linesBroken[0] || j >= maxTl) { break; }
            if (DEC_WALL_MAX_MS > 0 && (System.nanoTime() - decStartNs) > DEC_WALL_MAX_MS * 1_000_000L) { break; }
            if (j > 0 && Lines.decOver()) { Lines.decCut(); break; }
            if (t instanceof Card) {
                final Card tc = (Card) t;
                if (tc.isToken() && tc.getAttachedCards().isEmpty() && tc.getController() != null) {
                    final String tk = tc.getController().getId() + "|" + tc.getName() + "|" + tc.getNetPower() + "/" + tc.getNetToughness()
                            + "|" + tc.isTapped() + "|" + tc.getCounters() + "|" + tc.getKeywords().size();
                    if (!seenTok.add(tk)) { continue; }
                }
            }
            final Lines.FollowCtl fc = new Lines.FollowCtl(game, me, this);
            fc.first = sa;
            fc.firstTarget = t;
            fc.firstHost = sa.getHostCard().getId();
            fc.skipId = fc.firstHost;
            fc.ownCont = own;
            if (Reuse.SHARE && linePlans != null) { Reuse.begin(); Reuse.shareArm = true; }
            final Double v;
            try {
                v = Lines.trial(game, me, ctl, m0, 1000L * i + 31L * (++j), fc, () -> restOfTurn(game, me, mulls, known), linesBroken);
            } finally {
                Reuse.shareArm = false;
            }
            if (v != null && fc.firstOk) { Reuse.shareRecord(v); }
            if (v == null || !fc.firstOk) { continue; }
            final double targetPrior = (t instanceof Card && ((tCls == Pod.HARM && side(t, me) < 0) || (tCls == Pod.HELP && side(t, me) > 0)))
                    ? 1e-4 * Math.min(25.0, cardFeatureValue((Card) t)) : 0.0;
            final double vt = v + targetPrior + (Math.abs(v) < 40 ? fc.firstDelta : 0);
            // Keep the trial order and its random samples stable. The original option
            // may include a whole planned sequence, so compare forced trials like for like.
            if (searched != null && t instanceof Card card && card.equalsWithGameTimestamp(searched)) {
                replay = vt;
            } else {
                alternative = Math.max(alternative, vt);
            }
            alts.add(new Next.Alt("TARGET", nameOf(t), vt, v, null));
            if (vt > bv) {
                bv = vt;
                best = t;
            }
            tlN++; tlLo = Math.min(tlLo, vt); tlHi = Math.max(tlHi, vt);
            if (tlN >= 2 && !Double.isNaN(refBar) && tlHi - tlLo < 0.025 && Math.max(tlHi, vAi) < refBar - 0.08) { TGTFLAT_N.incrementAndGet(); break; }
            if (tlN >= 3 && !Double.isNaN(tlPassRef) && tlHi - tlLo < 0.02 && Math.max(tlHi, vAi) < tlPassRef - 0.05) { TGTFLAT_N.incrementAndGet(); break; }
        }
        if (best == null) {
            // Keep a confirmed winner when immediate resolution alone would lose
            // the difference. A tie, an untested target or a lone trial proves nothing.
            if (searched == null || !confirmedTarget(vAi, replay, alternative)
                    || !Pod.targetOk(me, tCls, searched) || TgtInert.why(me, sa, searched) != null) { return null; }
            out[0] = searched;
            return vAi;
        }
        alts.add(new Next.Alt("TARGET", "Forge AI's own target", vAi + epst, vAi, null));
        out[0] = best;
        return bv;
    }
    public Eot eot;
    boolean ownEot;
    static double over(Game g, Player me) {
        if (g.getOutcome() == null || g.getOutcome().isDraw()) { return 0.5; }
        if (g.getRegisteredPlayers().size() > 2) { return Pod.won(g, me); }
        return g.getOutcome().isWinner(me.getLobbyPlayer()) ? 1.0 : 0.0;
    }
    double scoreEot(Game g, Player me, int mulls, Set<Integer> known, boolean myTurn, int turn, int landsPlayed) {
        if (g.isGameOver()) { return over(g, me); }
        if (teamRule && pod > 0 && g.getRegisteredPlayers().size() > 2 && Pod.mode(g) == Pod.Mode.TEAMS) {
            final Player ended = (g.getPhaseHandler().getPhase() == PhaseType.CLEANUP || g.getPhaseHandler().getPhase() == PhaseType.END_OF_TURN)
                ? g.getPhaseHandler().getPlayerTurn() : g.getPhaseHandler().getPreviousPlayerTurn();
            return Pod.teamScore(g, me, q -> q == me ? seatEot(g, me, mulls, known, myTurn, turn, landsPlayed, true)
                : seatEot(g, q, 0, known, ended == q, turn, q.getPlayedLandsThisTurn().size(), false));
        }
        return seatEot(g, me, mulls, known, myTurn, turn, landsPlayed, true);
    }
    volatile int rootDead = -1;
    double seatEot(Game g, Player me, int mulls, Set<Integer> known, boolean myTurn, int turn, int landsPlayed, boolean mine) {
        if (me.hasLost()) { return 0.0; }
        final float[] x = Feat.computeEot(g, me, mulls, known, myTurn, turn, g.getRegisteredPlayers().size(), landsPlayed);
        final int rd = rootDead;
        if (rd >= 0) { x[Feat.V9_N + 1] = rd; }
        final double raw = model.raw(x);
        final double p = 1.0 / (1.0 + Math.exp(-raw));
        if (mine && DeltaRanker.ACTIVE != null) { DeltaRanker.LAST_ME_VEC.set(x); }
        return p + 1e-6 * Math.tanh(raw / 12.0);
    }
    double scoreCleanup(Game g, Player me, int mulls, Set<Integer> known) {
        return scoreEot(g, me, mulls, known, g.getPhaseHandler().getPlayerTurn() == me, g.getPhaseHandler().getTurn(), me.getPlayedLandsThisTurn().size());
    }
    Double restOfTurn(Game g, Player me, int mulls, Set<Integer> known) {
        return Lines.toEndOfTurn(g, eot,
            () -> scoreEot(g, me, mulls, known, g.getPhaseHandler().getPreviousPlayerTurn() == me, g.getPhaseHandler().getTurn(), eot.landsPlayed(me)),
            () -> over(g, me), curEnds);
    }
    int ends(Game g, Player me) {
        final int n = Math.max(2, g.getPlayers().size());
        final int bf = g.getCardsIn(ZoneType.Battlefield).size();
        final PhaseHandler ph = g.getPhaseHandler();
        final boolean mine = ph.getPlayerTurn() == me;
        final boolean pod4 = g.getRegisteredPlayers().size() >= 4;
        final int defHz = pod4 ? (bf >= 16 ? 2 : 3) : n + 1;
        final int effHz = hz <= 0 ? defHz : hz;
        if (effHz < 2) { return 1; }
        int r = mine ? effHz : Math.max(1, effHz - 1);
        if (ph.is(PhaseType.END_OF_TURN) && pod4) { r = Math.min(r, 2); }
        return r;
    }

    static Set<Integer> visible(Game g, Player me) {
        final Set<Integer> s = new HashSet<>();
        for (Card c : me.getCardsIn(ZoneType.Hand)) { s.add(c.getId()); }
        for (ZoneType z : new ZoneType[]{ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Stack, ZoneType.Command}) {
            for (Card c : g.getCardsIn(z)) { s.add(c.getId()); }
        }
        return s;
    }
    @Override
    public int choose(Player me, Game game, Decision d, RlController ctl) {
        return next(me, game, d, ctl).index;
    }
    public Next.Answer next(Game game, int seat) {
        final Player me = game.getRegisteredPlayers().get(seat);
        if (!(me.getController() instanceof RlController)) { throw new IllegalStateException("seat " + seat + " is not a policy seat"); }
        final RlController ctl = (RlController) me.getController();
        Decision d = pending;
        if (d == null) {
            d = new Decision("PRIORITY");
            d.add("pass");
            for (SpellAbility sa : ctl.legalPlays()) {
                final Card h = sa.getHostCard();
                d.add(sa.isLandAbility() ? "land" : sa.isSpell() ? "cast" : "act", String.valueOf(h.getId()), h.getName(),
                        sa.isLandAbility() || sa.isSpell() ? null : String.valueOf(sa.getDescription()), null, sa);
            }
        }
        return next(me, game, d, ctl);
    }
    public Next.Answer next(Player me, Game game, Decision d, RlController ctl) {
        try {
            int rd = 0;
            for (Player q : game.getRegisteredPlayers()) { if (Pod.isOpp(me, q) && q.hasLost()) { rd++; } }
            rootDead = rd;
        } catch (RuntimeException e) { rootDead = -1; }
        final Choice.View cv = Choice.view(d, variantsOn);
        return cv == null ? next0(me, game, d, ctl) : cv.back(next0(me, game, cv.d, ctl));
    }
    void seeOnly(Game game, Player me) {
        if (act2 != null) {
            try { mem2.see(act2, game, me); } catch (RuntimeException e) { /* no history */ }
        }
    }
    Next.Answer next0(Player me, Game game, Decision d, RlController ctl) {
        final long t0 = System.nanoTime();
        long effDecMs = budget(me, game, d);
        long effFloor = decFloor;
        if (Lines.EV_BUDGET > 0 && decMs > 0) {
            final int bf = game.getCardsIn(ZoneType.Battlefield).size();
            if (bf > 16) {
                effDecMs = Math.max(effDecMs / 4, (long) (effDecMs * 16.0 / bf));
                effFloor = Math.max(150L, Math.min(decFloor, effDecMs / 6));
            }
        }
        final boolean decMine = Lines.decBegin(effDecMs, effFloor);
        final long cut0 = Lines.DEC_CUT.get(0);
        try {
            return next0b(me, game, d, ctl);
        } finally {
            if (decMine) {
                if (Lines.DEC_CUT.get(0) > cut0) { Lines.DEC_CUT.incrementAndGet(1); }
                Lines.decEnd(true);
            }
        }
    }
    Next.Answer next0b(Player me, Game game, Decision d, RlController ctl) {
        pending = d;
        seeOnly(game, me);
        final Next.Answer a;
        if ("ATTACK".equals(d.type)) {
            a = nextAttack(me, game, d, ctl);
        } else if ("BLOCK".equals(d.type)) {
            a = nextBlock(me, game, d, ctl);
        } else if ("MULLIGAN".equals(d.type)) {
            a = nextMulligan(me, d, ctl);
        } else if ("TARGET".equals(d.type)) {
            a = nextTarget(me, game, d, ctl);
        } else if ("PRIORITY".equals(d.type)) {
            a = nextPriority(me, game, d, ctl);
        } else {
            a = new Next.Answer();
            a.first = false;
            a.by = "first option";
        }
        a.type = d.type;
        a.game = ctl.gameId;
        a.turn = game.getPhaseHandler().getTurn();
        a.phase = String.valueOf(game.getPhaseHandler().getPhase());
        last = a;
        pending = null;
        return a;
    }
    final Map<Integer, List<Next.Alt>> tgtAlts = new java.util.HashMap<>();
    Next.Answer nextPriority(Player me, Game game, Decision d, RlController ctl) {
        final Next.Answer ans = new Next.Answer();
        boolean memoHit = false;
        Reuse.Noise nz = null;
        if (Reuse.NOISE && Reuse.salt == 0) {
            // [CACHE 11-27] noise floor: the same decision searched first with another search seed (answer only logged)
            final Map<String, List<Double>> memo0 = new LinkedHashMap<>(passMemo);
            final long n0 = System.nanoTime();
            Reuse.salt = 1;
            try { nextPriority(me, game, d, ctl); nz = new Reuse.Noise(lastBest, lastS, lastSrc); }
            catch (RuntimeException e) { nz = null; }
            finally { Reuse.salt = 0; passMemo.clear(); passMemo.putAll(memo0); }
            Lines.decShift(System.nanoTime() - n0);
            tgtAlts.clear();
            pendingTarget = null;
            pendingTargetAlts = null;
            ctl.aiTypes.add("TARGET");
        }
        final long spT1 = System.nanoTime();
        tgtAlts.clear();
        pendingTarget = null;
        pendingTargetAlts = null;
        ctl.aiTypes.add("TARGET");
        curEnds = ends(game, me);
        final GameObject[] forcedT = new GameObject[d.opts.size()];
        final SearchFix.TargetPlan[] lineTgt = new SearchFix.TargetPlan[d.opts.size()];   // [FEAT3] ftab.fix.srchtgt: the targets each option's line was cast with
        final PhaseHandler ph = game.getPhaseHandler();
        final boolean myTurn = ph.getPlayerTurn() == me;
        final boolean ownMain = myTurn && (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2)) && game.getStack().isEmpty();
        final Set<Integer> known = visible(game, me);
        final int mulls = ctl.mulls;
        if (linesBroken[0] || ctl.trialBroken || (game.getCombat() != null && !CombatSnap.OK)) {
            if (act2 != null) {
                final SpellAbility sa = planOne2(me);
                if (sa != null) {
                    for (int i = 1; i < d.opts.size(); i++) {
                        if (d.opts.get(i).ref == sa || (sa.getHostCard() != null && d.opts.get(i).ref instanceof SpellAbility
                                && ((SpellAbility) d.opts.get(i).ref).getHostCard() != null
                                && ((SpellAbility) d.opts.get(i).ref).getHostCard().getId() == sa.getHostCard().getId()
                                && ((SpellAbility) d.opts.get(i).ref).isLandAbility() == sa.isLandAbility())) {
                            ans.index = i;
                            ans.kind = "land".equals(d.opts.get(i).k) ? "LAND" : "cast".equals(d.opts.get(i).k) ? "CAST" : "ACT";
                            ans.what = String.valueOf(d.opts.get(i).n);
                            ans.by = "step_action_model (fallback when lookahead snapshot is unavailable)";
                            return ans;
                        }
                    }
                }
            }
            ans.by = "step_action_model PASS (no lookahead line available)";
            ans.alts.add(new Next.Alt("PASS", "", null, null, "no line"));
            return ans;
        }
        final List<Double> s = new ArrayList<>();
        final List<Player> seats = new ArrayList<>(game.getPlayers());
        final String[] why = new String[d.opts.size()];
        final double[] pa = new double[d.opts.size()];
        java.util.Arrays.fill(pa, -1);

        final Set<Integer> czQ2 = new HashSet<>();
        if (podOn(game)) {
            try {
                for (Card c : me.getCardsIn(ZoneType.Command)) { if (c.isCommander()) { czQ2.add(c.getId()); } }
                for (Card c : me.getCommanders()) { if (c.getZone() != null && c.getZone().is(ZoneType.Command)) { czQ2.add(c.getId()); } }
            } catch (RuntimeException e) { czQ2.clear(); }
        }
        final double[] pPassRef = {-1, -1};
        final boolean[] act2Ran = {false};
        String srcLog = "search"; final long t0Log = System.nanoTime();
        final Runnable ensureAct2 = () -> {
            if (act2Ran[0] || act2 == null) { return; }
            act2Ran[0] = true;
            final int udIdx = !ownMain ? act2.ix("u_dk") : -1;
            final Act2Live.Pos q2;
            if (udIdx >= 0) {
                Act2.SKIP_SCORE.set(Boolean.TRUE);
                try { q2 = Act3Live.pos(act2, game, me, mulls, mem2, false); } finally { Act2.SKIP_SCORE.remove(); }
                if (q2 != null && q2.rows != null) {
                    for (int r = 0; r < q2.rows.n(); r++) { q2.rows.x[r][udIdx] = 2f; }
                    act2.trees.probBatch(q2.rows.x, q2.rows.p);
                }
            } else {
                q2 = Act3Live.pos(act2, game, me, mulls, mem2, ownMain && ph.is(PhaseType.MAIN1));
            }
            if (q2 != null && q2.rows != null) {
                pPassRef[0] = q2.rows.pass();
                pPassRef[1] = q2.rows.stopCast(act2);
            }
            Act2.Rows castRows = q2 != null ? q2.rows : null;
            if (q2 != null && q2.landStep) {
                q2.st.ldone = true;
                castRows = Act3Live.rows(act2, q2);
                if (castRows != null) {
                    pPassRef[1] = castRows.stopCast(act2);
                }
            }
            for (int i = 1; q2 != null && i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (!(o.ref instanceof SpellAbility) || ((SpellAbility) o.ref).getHostCard() == null) { continue; }
                final Card host = ((SpellAbility) o.ref).getHostCard();
                final boolean isCmd = (host.isInZone(ZoneType.Command) && host.isCommander()) || czQ2.contains(host.getId());
                if (!host.isInZone(ZoneType.Hand) && !isCmd) { continue; }
                if ("land".equals(o.k)) {
                    pa[i] = q2.p(Act2.LAND, host) + landFixBonus(me, host);
                } else if ("cast".equals(o.k) && castRows != null) {
                    final int idx = castRows.find(Act2.CAST, q2.ids.of(Act2Live.name(host)));
                    pa[i] = idx < 0 ? -1 : castRows.p[idx];
                }
            }
        };
        // Only exact duplicate option deduplication (filt=d), plus functionally identical non-ETB lands
        final Set<String> seenOpt = new HashSet<>();
        final Map<String, Integer> seenLandClass = new HashMap<>();
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (fD && ("land".equals(o.k) || "cast".equals(o.k)) && !seenOpt.add(o.k + "|" + o.n + "|" + o.txt)) {
                why[i] = "the same card as another option";
            }
            else if (fD && "land".equals(o.k) && o.ref instanceof SpellAbility && ((SpellAbility) o.ref).getHostCard() != null) {
                final Card lc = ((SpellAbility) o.ref).getHostCard();
                boolean cleanLand = !Speed.hasLandEtbTrigger(lc) && !isKarooText(lc);
                if (cleanLand) {
                    for (SpellAbility lsa : lc.getSpellAbilities()) {
                        if (lsa.isActivatedAbility() && !lsa.isManaAbility() && !lsa.isLandAbility()) { cleanLand = false; break; }
                    }
                }
                if (cleanLand) {
                    final String lk = (Speed.mayEnterTapped(lc) ? "T" : "U") + "|" + OurAi.landColorMask(lc);
                    final Integer prev = seenLandClass.get(lk);
                    if (prev != null) {
                        ensureAct2.run();
                        if (pa[i] > pa[prev]) {
                            why[prev] = "functionally equivalent land to another option";
                            seenLandClass.put(lk, i);
                        } else {
                            why[i] = "functionally equivalent land to another option";
                        }
                    } else {
                        seenLandClass.put(lk, i);
                    }
                }
            }
            // the same ability granted to one permanent several times (six Crypt Slivers -> six identical "{T}: Regenerate target
            // Sliver" on every Sliver), or identical unadorned tokens (multiple Food / Clue / Blood / Scion tokens): one line is enough
            else if (fD && "act".equals(o.k) && o.ref instanceof SpellAbility && ((SpellAbility) o.ref).getHostCard() != null && o.txt != null) {
                final Card ah = ((SpellAbility) o.ref).getHostCard();
                final boolean plainTok = ah.isToken() && !ah.isTapped() && ah.getCounters().isEmpty() && ah.getAttachedCards().isEmpty();
                final String actKey = plainTok ? ("act|tok|" + ah.getName() + "|" + o.txt) : ("act|" + ah.getId() + "|" + o.txt);
                if (!seenOpt.add(actKey)) {
                    why[i] = plainTok ? "the same ability of an identical token as another option"
                                      : "the same ability of the same permanent as another option";
                }
            }
        }
        // A land that returns a land to my hand when it enters, played with no other land on the battlefield, returns itself: with
        // another land to play it is not an option (Boros Garrison as the only land, six turns in a row)
        if (me.getLandsInPlay().isEmpty()) {
            int otherLand = 0;
            final boolean[] selfBounce = new boolean[d.opts.size()];
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !"land".equals(o.k)) { continue; }
                final Card lc = o.ref instanceof SpellAbility ? ((SpellAbility) o.ref).getHostCard() : o.ref instanceof Card ? (Card) o.ref : null;
                boolean sb = false;
                if (lc != null) {
                    for (forge.game.trigger.Trigger t : lc.getTriggers()) {
                        final String td = String.valueOf(t.getParam("TriggerDescription")).toLowerCase(Locale.ROOT);
                        if (td.contains("return a land you control to its owner's hand")) { sb = true; }
                    }
                }
                selfBounce[i] = sb;
                if (!sb) { otherLand++; }
            }
            if (otherLand > 0) {
                for (int i = 1; i < d.opts.size(); i++) { if (selfBounce[i]) { why[i] = "would return itself: no other land on the battlefield"; } }
            }
        }
        // LOOP GUARD: an activated ability is not offered again this turn once using it has led back to a board it was already
        // used on this turn - it did not change the board (a free Equip moved back and forth 119 times in one turn; an ability
        // paid for with no effect). An ability that changes the board each time (a token per activation) stays available.
        if (loopTurn != ph.getTurn()) { loopTurn = ph.getTurn(); loopCnt.clear(); loopSeen.clear(); loopStack.clear(); loopDead.clear(); loopLastKey = null; loopRun = 0; }
        String loopNow = null;
        final int loopSt = game.getStack().size();
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !"act".equals(o.k)) { continue; }
            final String lk = loopKey(me, o);
            final Integer st0 = loopStack.get(lk);
            if (!loopDead.contains(lk) && st0 != null && loopSt <= st0) {   // its last use has left the stack
                if (loopNow == null) { loopNow = loopBoard(game, me); }
                if (loopSeen.get(lk).contains(loopNow)) {
                    loopDead.add(lk);
                    System.out.println("LOOPGUARD seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + o.n
                        + " used " + loopCnt.get(lk) + "x and the board is one it was already used on: not offered again this turn");
                }
            }
            final Integer lc = loopCnt.get(lk);
            if (loopDead.contains(lk)) { why[i] = "loop guard: using it did not change the board"; }
            else if (LOOP_MAX > 0 && lc != null && lc >= LOOP_MAX) { why[i] = "loop guard: the same ability " + lc + " times this turn"; }
            else if (lc != null && lc >= REPEAT_MAX) { why[i] = "repeated " + lc + " times this turn"; }
        }
        // Prevent casting targeted spells whose only legal targets are teammates/self (!Pod.playOk)
        final boolean rankerAllyHarm = BotConfig.CURRENT.isRulesOff() && DeltaRanker.ACTIVE != null
            && DeltaRanker.ACTIVE.optDelta("opt_ally_harm_only", 1.0) <= -0.50;
        if (podOn(game) && (!BotConfig.CURRENT.isRulesOff() || rankerAllyHarm)) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                try {
                    if (!Pod.playOk(me, (SpellAbility) o.ref)) {
                        why[i] = "table rule: every target is on the wrong side";
                    }
                } catch (RuntimeException e) { /* keep */ }
            }
        }
        // ==== [FEAT3 11-27] ftab.fix.defer TIMING DOMINANCE: in my own turn before my first main phase, with an empty stack, an
        // option that is still available in my main phase is not taken now (log DEFER). Also pre-skips searching deferrable
        // UPKEEP/DRAW options when the learned DeltaRanker already strongly penalizes opt_pre_main_deferrable (<= -0.35),
        // saving 50-80s/game on busy boards without changing the learned preference. ====
        final boolean rankerDefer = !SearchFix.DEFER && DeltaRanker.ACTIVE != null
            && DeltaRanker.ACTIVE.optDelta("opt_pre_main_deferrable", 1.0) <= -0.35;
        final String stk3 = (SearchFix.DEFER3 || rankerDefer) && myTurn && !game.getStack().isEmpty() && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW)) ? SearchFix.stackInert(game, me) : null;   // [FEAT10] ftab.fix.defer3
        if ((SearchFix.DEFER || rankerDefer) && myTurn && (game.getStack().isEmpty() || stk3 != null) && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW))) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                if (SearchFix.deferrable((SpellAbility) o.ref, ph.is(PhaseType.UPKEEP), rankerDefer || SearchFix.DEFER2) && (stk3 == null || SearchFix.untied((SpellAbility) o.ref, game))) {
                    why[i] = stk3 != null ? "defer: still available in my main phase (on the stack only " + stk3 + ", nothing ties it to this step)"
                        : "defer: still available in my main phase (nothing on the stack, nothing ties it to this step)";
                    if (stk3 != null) { SearchFix.DEFER3_N.incrementAndGet(); System.out.println("DEFER3 seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " | stack: " + stk3); }
                    System.out.println("DEFER seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
                }
            }
        }
        // ==== end ftab.fix.defer ====
        // A pure power / toughness boost until end of turn (firebreathing, a free sacrifice outlet's +1/+0, Giant Growth) changes
        // nothing before blockers are declared and is still available then: with an empty or unrelated stack it waits for the
        // blockers / damage steps. Prossh's "sacrifice another creature: +1/+0" was searched 84 times for 393 s of one game;
        // tricks were cast in upkeeps, main phases, and in response to unrelated triggers in earlier audits.
        final boolean stkEmpty = game.getStack().isEmpty();
        if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.optDelta("opt_pump_before_blocks", 1.0) <= -0.35
                && !ph.is(PhaseType.COMBAT_DECLARE_BLOCKERS) && !ph.is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE) && !ph.is(PhaseType.COMBAT_DAMAGE)) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                final SpellAbility root = so.getRootAbility() != null ? so.getRootAbility() : so;
                final boolean powerOnlySelf = !so.usesTargeting() && !root.hasParam("NumDef")
                        && (root.getParam("Defined") == null || root.getParam("Defined").isEmpty() || "Self".equals(root.getParam("Defined")));
                if (ptBoostOnly(so) && (stkEmpty || powerOnlySelf || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                    why[i] = "defer: a power / toughness boost until end of turn does nothing before blockers are declared";
                    System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
                }
            }
        }
        // Filter out unexpanded or X=0 spells/abilities where X=0 is guaranteed useless or self-wiping (e.g. Astral Cornucopia
        // via turn plan, Mirror Entity {X=0} wiping own board).
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility so = (SpellAbility) o.ref;
            if (so.costHasManaX() && (so.getXManaCostPaid() == null || so.getXManaCostPaid() <= 0) && Variants.uselessZeroX(so)) {
                why[i] = "using this X spell or ability for X=0 has no useful effect";
            }
        }

        // Vehicle Crew pre-filter: crewing a Vehicle that is already a creature, already tapped, summoning-sick on my own turn,
        // or after combat blockers (COMBAT_DAMAGE / COMBAT_END / MAIN2 / EOT) cannot attack or block and does nothing (saved
        // 243s in L3006 A and prevented the 5-creature redundant re-crew loop + 237s in L3006 B).
        final boolean afterBlockers = ph.getPhase() != null && ph.getPhase().isAfter(PhaseType.COMBAT_DECLARE_BLOCKERS);
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility so = (SpellAbility) o.ref;
            if (!so.isCrew()) { continue; }
            final Card vh = so.getHostCard();
            if (vh == null) { continue; }
            if (vh.isCreature()) {
                why[i] = "defer: vehicle is already crewed";
            } else if (vh.isTapped()) {
                why[i] = "defer: crewing a tapped vehicle cannot attack or block";
            } else if (myTurn && vh.hasSickness() && !vh.hasKeyword(Keyword.HASTE)) {
                why[i] = "defer: crewing a summoning-sick vehicle on my turn cannot attack";
            } else if (afterBlockers) {
                why[i] = "defer: crewing a vehicle after blockers does nothing";
            }
        }

        // Pure "grant flash to next spell this turn" effects (e.g. Progenitor's Icon): completely redundant in my own main phase
        // with an empty stack (sorcery speed already legal) or when I have no non-instant, non-land spell in hand/command zone.
        boolean hasSorcerySpell = false;
        for (Card hc : me.getCardsIn(ZoneType.Hand)) {
            if (!hc.isLand() && !hc.isInstant() && !hc.hasKeyword(Keyword.FLASH)) { hasSorcerySpell = true; break; }
        }
        if (!hasSorcerySpell) {
            for (Card cc : me.getCardsIn(ZoneType.Command)) {
                if (cc.isCommander() && !cc.isInstant() && !cc.hasKeyword(Keyword.FLASH)) { hasSorcerySpell = true; break; }
            }
        }
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
            if (isCastWithFlashOnly((SpellAbility) o.ref) && (ownMain || !hasSorcerySpell)) {
                why[i] = ownMain ? "defer: granting flash does nothing in my own main phase with an empty stack"
                                 : "defer: granting flash does nothing with no sorcery-speed spell in hand";
                System.out.println("DEFERFLASH seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
            }
        }

        // Untargeted temporary permanent animation (manlands): useless if already a creature without upgrade,
        // already tapped, after blockers, or in my own UPKEEP/DRAW before combat/MAIN1 (saved 144s in L4008 A).
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility so = (SpellAbility) o.ref;
            if (so.getApi() != ApiType.Animate || so.usesTargeting() || so.getSubAbility() != null
                    || so.hasParam("Permanent") || so.isPwAbility()) { continue; }
            final Card ah = so.getHostCard();
            if (ah == null) { continue; }
            if (ah.isCreature()) {
                if (!ah.isLand()) { continue; }
                boolean upgrades = false;
                if (so.hasParam("Keywords")) {
                    for (String kw : so.getParam("Keywords").split(" & ")) {
                        if (!ah.hasKeyword(kw.trim())) { upgrades = true; break; }
                    }
                }
                if (!upgrades && so.hasParam("Power")) {
                    try { if (Integer.parseInt(so.getParam("Power").trim()) > ah.getNetPower()) { upgrades = true; } } catch (NumberFormatException ignored) { }
                }
                if (!upgrades && so.hasParam("Toughness")) {
                    try { if (Integer.parseInt(so.getParam("Toughness").trim()) > ah.getNetToughness()) { upgrades = true; } } catch (NumberFormatException ignored) { }
                }
                if (!upgrades) { why[i] = "defer: permanent is already animated as a creature"; }
            } else if (ah.isTapped()) {
                why[i] = "defer: animating a tapped permanent cannot attack or block";
            } else if (afterBlockers || (myTurn && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW)))) {
                why[i] = "defer: animating a permanent outside attack/block windows does nothing";
            }
        }

        // Never double-activate the exact same untargeted ChangeZone or idempotent keyword-grant ability of the same card
        // while it is already unopposed on top of the stack (e.g. Derevi from command zone, Daring Saboteur evasion).
        if (!game.getStack().isEmpty()) {
            final forge.game.spellability.SpellAbilityStackInstance topSi = game.getStack().peek();
            final SpellAbility topSa = topSi != null ? topSi.getSpellAbility() : null;
            if (topSi != null && topSa != null && topSa.getHostCard() != null && topSi.getActivatingPlayer() == me) {
                final int topHid = topSa.getHostCard().getId();
                for (int i = 1; i < d.opts.size(); i++) {
                    final Decision.Opt o = d.opts.get(i);
                    if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                    final SpellAbility so = (SpellAbility) o.ref;
                    if (so.usesTargeting()) { continue; }
                    final boolean dupKind = so.getApi() == ApiType.ChangeZone || evasionOnly(so) || flyingOnly(so)
                            || shroudOrHexproofOnly(so) || indestructibleOrRegenOnly(so);
                    if (!dupKind || so.getHostCard() == null) { continue; }
                    if (topSa.getApi() == so.getApi() && topHid == so.getHostCard().getId()) {
                        why[i] = "defer: this ability of the same card is already on top of the stack";
                        System.out.println("DEFEROWNSTK seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (dup stack act)");
                    }
                }
            }
        }

        // On my own turn (UPKEEP/DRAW/MAIN1/MAIN2), when my own safe spell is unopposed on top of the stack, the stack holds only
        // our own inert triggers/abilities, or every item on the stack is my own and safe to defer, let it resolve before
        // casting/activating unrelated options (exempting top-of-library manipulators in UPKEEP).
        if (myTurn && !game.getStack().isEmpty() && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW) || ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2))) {
            final boolean isUpkOrDraw = ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW);
            final forge.game.spellability.SpellAbilityStackInstance top = game.getStack().peek();
            final boolean ownTopSpell = top != null && top.getSpellAbility() != null && top.getSpellAbility().isSpell()
                    && top.getActivatingPlayer() == me;
            final boolean ownInert = !ownTopSpell && SearchFix.stackInert(game, me) != null;
            boolean allOwnStack = !ownTopSpell && !ownInert;
            if (allOwnStack) {
                for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                    if (si.getActivatingPlayer() != me) { allOwnStack = false; break; }
                }
            }
            if (ownTopSpell || ownInert || allOwnStack) {
                for (int i = 1; i < d.opts.size(); i++) {
                    final Decision.Opt o = d.opts.get(i);
                    if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                    final SpellAbility so = (SpellAbility) o.ref;
                    if (isUpkOrDraw && !SearchFix.deferrable0(so, ph.is(PhaseType.UPKEEP), true)) { continue; }
                    if (SearchFix.untied(so, game) && so.getApi() != ApiType.CopySpellAbility
                            && (ownInert || stackSafeForDefer(game, me, so))) {
                        why[i] = ownTopSpell ? "defer: let my own spell on top of the stack resolve first"
                                             : "defer: let my own trigger/ability on the stack resolve first";
                        System.out.println("DEFEROWNSTK seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
                    }
                }
            }
        }

        // On my own turn before combat (UPKEEP/DRAW/MAIN1) with no floating mana, an empty or benign stack, and at least one
        // untapped creature able to attack, defer instant-speed mass-exile/destroy spells that wipe my own creatures.
        if (myTurn && me.getManaPool().isEmpty() && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW) || ph.is(PhaseType.MAIN1))) {
            boolean hasAbleAttacker = false, hasDestructibleAttacker = false;
            for (Card mc : me.getCreaturesInPlay()) {
                if (mc.isUntapped() && mc.getNetPower() > 0 && (!mc.hasSickness() || mc.hasKeyword(Keyword.HASTE))
                        && !mc.hasKeyword(Keyword.DEFENDER)) {
                    hasAbleAttacker = true;
                    if (!mc.hasKeyword(Keyword.INDESTRUCTIBLE)) { hasDestructibleAttacker = true; break; }
                }
            }
            if (hasAbleAttacker) {
                for (int i = 1; i < d.opts.size(); i++) {
                    final Decision.Opt o = d.opts.get(i);
                    if (why[i] != null || !"cast".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                    final SpellAbility so = (SpellAbility) o.ref;
                    final Card hc = so.getHostCard();
                    if (hc == null || (!hc.isInstant() && !hc.hasKeyword(Keyword.FLASH))) { continue; }
                    if (!(stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) { continue; }
                    final ApiType a = so.getApi();
                    if (a == ApiType.DestroyAll && !hasDestructibleAttacker) { continue; }
                    if (a == ApiType.DestroyAll || (a == ApiType.ChangeZoneAll && "Battlefield".equals(so.getParam("Origin")) && !"Battlefield".equals(so.getParam("Destination")))) {
                        final String vc = String.valueOf(a == ApiType.DestroyAll ? so.getParam("ValidCards") : so.getParam("ChangeType"));
                        if (vc.contains("Creature") && !vc.contains("!YouCtrl") && !vc.contains("OppCtrl") && !vc.contains("YouDontCtrl")) {
                            why[i] = "defer: instant-speed mass removal affecting my creatures can wait until after attackers";
                            System.out.println("DEFERM1WIPE seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
                        }
                    }
                }
            }
        }

        // Harmful single-target removal with zero opponent targets (would only hit my own team) or whose only opponent targets are
        // already targeted by my team's unopposed removal/pacify spell on the stack (double-removal self-fizzle).
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
            final String r = redundantOrTeamOnlyHarm(game, me, (SpellAbility) o.ref);
            if (r != null) {
                why[i] = r;
                System.out.println("TEAMHARM seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " | " + r);
            }
        }

        // Shroud / hexproof until end of turn only prevents opponent targeting on the stack: with no opponent spell or ability
        // targeting our team on the stack, granting shroud/hexproof does nothing (or fizzles our own Equip/Aura, e.g. Sylvan
        // Safekeeper sacrificing a land in response to its own Skullclamp Equip).
        if (!stackHasOppTargetingTeam(game, me)) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                if (shroudOrHexproofOnly((SpellAbility) o.ref)) {
                    why[i] = "defer: shroud / hexproof until end of turn does nothing without an opponent spell or ability targeting my team";
                    System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (shroud/hexproof)");
                }
            }
        }

        // Indestructible / regenerate until end of turn does nothing outside pre-damage combat (COMBAT_DAMAGE priority is
        // AFTER combat damage has already been dealt) when nothing on the stack threatens destroy, damage, fight, or a sweeper.
        final Combat cbNow = game.getCombat();
        final boolean hasAttackers = cbNow != null && !cbNow.getAttackers().isEmpty();
        final boolean inDamageCombat = hasAttackers && (ph.is(PhaseType.COMBAT_DECLARE_BLOCKERS)
                || ph.is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE));
        if (!inDamageCombat) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                if (indestructibleOrRegenOnly(so) && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                    why[i] = "defer: indestructible / regenerate until end of turn does nothing outside combat with no threat on the stack";
                    System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (indestructible)");
                }
            }
        }
        // Pure until-EOT Protection (e.g. Giver of Runes / Mother of Runes) does nothing outside own pre-combat/attack
        // declaration (making another attacker unblockable past an opponent's blocker) or pre-damage combat when no
        // opponent spell or ability targets our team on the stack.
        boolean oppHasBlockerForProt = false;
        int ableAttackersForProt = 0;
        final Set<Integer> ableAttackerIdsForProt = new HashSet<>();
        if (myTurn && (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.COMBAT_BEGIN))) {
            for (Player op : game.getPlayers()) {
                if (!me.isOpponentOf(op)) { continue; }
                for (Card oc : op.getCreaturesInPlay()) {
                    if (oc.isUntapped()) { oppHasBlockerForProt = true; break; }
                }
                if (oppHasBlockerForProt) { break; }
            }
            if (oppHasBlockerForProt) {
                for (Card mc : me.getCreaturesInPlay()) {
                    if (mc.isUntapped() && mc.getNetPower() > 0 && (!mc.hasSickness() || mc.hasKeyword(Keyword.HASTE))
                            && !mc.hasKeyword(Keyword.DEFENDER)) {
                        ableAttackersForProt++;
                        ableAttackerIdsForProt.add(mc.getId());
                    }
                }
            }
        }
        final boolean inProtCombat = (myTurn && hasAttackers && ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS)) || inDamageCombat;
        if (!inProtCombat && !stackHasOppTargetingTeam(game, me)) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                final SpellAbility root = so.getRootAbility() != null ? so.getRootAbility() : so;
                if (root.getApi() == ApiType.Protection && root.getSubAbility() == null && !root.hasParam("Duration")
                        && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                    if (oppHasBlockerForProt && ableAttackersForProt > 0) {
                        final boolean tapsHost = so.getPayCosts() != null && so.getPayCosts().hasTapCost()
                                && so.getHostCard() != null && ableAttackerIdsForProt.contains(so.getHostCard().getId());
                        if (ableAttackersForProt - (tapsHost ? 1 : 0) >= 1) { continue; }
                    }
                    why[i] = "defer: protection until end of turn does nothing outside combat with no opponent target on stack";
                    System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (protection)");
                }
            }
        }
        // Fetchlands (land tutoring a land from Library -> Battlefield) do not need to be cracked mid-combat when we have
        // no instant/flash spell in hand needing extra mana, no land-ETB/Landfall trigger in play, and no opponent targeting our team.
        if (ph.inCombat() && !stackHasOppTargetingTeam(game, me)) {
            boolean hasInstantOrFlash = false;
            for (Card hc : me.getCardsIn(ZoneType.Hand)) {
                if (hc.isInstant() || hc.hasKeyword(Keyword.FLASH)) { hasInstantOrFlash = true; break; }
            }
            if (!hasInstantOrFlash) {
                boolean hasLandEtb = false;
                for (Card bc : me.getCardsIn(ZoneType.Battlefield)) {
                    for (forge.game.trigger.Trigger tr : bc.getTriggers()) {
                        if (tr.getMode() == forge.game.trigger.TriggerType.ChangesZone
                                && "Battlefield".equals(tr.getParam("Destination"))) {
                            final String vc = tr.getParam("ValidCard");
                            if (vc == null || vc.contains("Land") || vc.contains("Permanent")) { hasLandEtb = true; break; }
                        }
                    }
                    if (hasLandEtb) { break; }
                }
                if (!hasLandEtb) {
                    for (int i = 1; i < d.opts.size(); i++) {
                        final Decision.Opt o = d.opts.get(i);
                        if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                        final SpellAbility so = (SpellAbility) o.ref;
                        final Card hc = so.getHostCard();
                        if (hc != null && hc.isLand() && so.getApi() == ApiType.ChangeZone && so.getSubAbility() == null
                                && "Library".equals(so.getParam("Origin")) && "Battlefield".equals(so.getParam("Destination"))
                                && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                            why[i] = "defer: fetchland in combat can wait for main2 / end of turn";
                            System.out.println("DEFEROT seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (fetch in combat)");
                        }
                    }
                }
            }
        }
        // During combat blockers/damage, a pure self-pump ability (Defined$ Self / untargeted) on a creature that is neither
        // attacking nor blocking does nothing (e.g. Fallen Angel / Bladewing searched 19x while not in combat).
        if (inDamageCombat && DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.optDelta("opt_pump_before_blocks", 1.0) <= -0.35) {
            final Combat cb = game.getCombat();
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                final Card host = so.getHostCard();
                if (host != null && !so.usesTargeting() && ptBoostOnly(so)) {
                    final String def = so.getParam("Defined");
                    if ((def == null || def.isEmpty() || "Self".equals(def))
                            && (cb == null || (!cb.isAttacking(host) && !cb.isBlocking(host)))
                            && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                        why[i] = "defer: self-pump on a creature not in combat does nothing";
                        System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (non-combat self-pump)");
                    }
                }
            }
        }

        // Flying until end of turn (e.g. Putrid Imp): useless after blockers on any turn, useless on another player's turn
        // outside COMBAT_DECLARE_ATTACKERS with an opponent flier attacking us, and useless when host already has flying or is tapped.
        boolean oppFlyingAtMe = false;
        if (!myTurn && ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS) && game.getCombat() != null) {
            for (Card atk : game.getCombat().getAttackers()) {
                if (atk.hasKeyword(Keyword.FLYING)) {
                    final GameEntity def = game.getCombat().getDefenderByAttacker(atk);
                    if (def == me || (def instanceof Card && ((Card) def).getController() == me)) {
                        oppFlyingAtMe = true;
                        break;
                    }
                }
            }
        }
        boolean hasDiscardPayoff = false;
        for (Card hc : me.getCardsIn(ZoneType.Hand)) {
            if (hc.hasKeyword(Keyword.MADNESS)) { hasDiscardPayoff = true; break; }
        }
        if (!hasDiscardPayoff) {
            for (Card bf : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger tr : bf.getTriggers()) {
                    if (tr.getMode() == forge.game.trigger.TriggerType.Discarded) { hasDiscardPayoff = true; break; }
                }
                if (hasDiscardPayoff) { break; }
            }
        }
        for (int i = 1; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility so = (SpellAbility) o.ref;
            if (!flyingOnly(so)) { continue; }
            if (hasDiscardPayoff && so.getPayCosts() != null && so.getPayCosts().hasSpecificCostType(forge.game.cost.CostDiscard.class)) { continue; }
            final Card fh = !so.usesTargeting() ? so.getHostCard() : null;
            final boolean useless = afterBlockers
                    || (!myTurn && !oppFlyingAtMe)
                    || (fh != null && (fh.hasKeyword(Keyword.FLYING) || (!myTurn && fh.isTapped())));
            if (useless && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                why[i] = "defer: flying until end of turn does nothing now";
                System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (flying)");
            }
        }

        // Evasion until end of turn ("can't be blocked", menace, trample ...) only does something for my own attackers: on another
        // player's turn, with an empty or unrelated stack, it is not offered (Daring Saboteur made unblockable, tapped, on the opponent's turn)
        if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.optDelta("opt_pump_before_blocks", 1.0) <= -0.35 && (!myTurn || afterBlockers)) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                if (evasionOnly(so) && (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so)))) {
                    why[i] = "defer: evasion until end of turn does nothing outside my own attack";
                    System.out.println("DEFERPUMP seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (evasion)");
                }
            }
        }

        // The same timing dominance on another player's turn: with nothing on the stack in their upkeep / draw / main phases an
        // instant or ability is never better now than in the combat steps or the end step of this turn (it stays available, and
        // more is known then). Holding one used to be re-searched at every such step (Purify the Grave: 105 searches, 463 s of a
        // 600 s game) and sometimes fired there (fog on the team mate's turn, protection in an opponent's draw step).
        // With a non-empty stack, also defer untargeted activated abilities (e.g., mana sinks like Helix Pinnacle: 245 searches /
        // 428 s) or when the stack only holds our own inert triggers/abilities, provided nothing on the stack threatens us/host.
        if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.optDelta("opt_other_turn_deferrable", 1.0) <= -0.35 && !myTurn
                && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW) || ph.is(PhaseType.MAIN1) || ph.is(PhaseType.COMBAT_END) || ph.is(PhaseType.MAIN2))) {
            final String otInert = stkEmpty ? null : SearchFix.stackInert(game, me);
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                final java.util.Set<PhaseType> rp = so.getRestrictions() == null ? null : so.getRestrictions().getPhases();
                if (!((rp == null || rp.isEmpty()) && SearchFix.deferrable(so, ph.is(PhaseType.UPKEEP), true))) { continue; }
                final boolean stackOk = stkEmpty
                        || (SearchFix.untied(so, game) && (otInert != null
                            || (!so.usesTargeting() && so.isActivatedAbility() && stackSafeForDefer(game, me, so))));
                if (stackOk) {
                    why[i] = stkEmpty
                        ? "defer: still available in the combat / end steps of this turn (nothing on the stack, not my turn)"
                        : "defer: still available in the combat / end steps of this turn (benign stack, untargeted/untied, not my turn)";
                    System.out.println("DEFEROT seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n);
                }
            }
        }

        // Untargeted activated Draw/Scry/Surveil/Dig abilities (e.g. Commander's Sphere, Staff of the Storyteller, Keskit, Clues)
        // in COMBAT_BEGIN, COMBAT_DAMAGE, or COMBAT_END can wait for declare-attackers/blockers, MAIN2, or END_OF_TURN.
        if (me.getManaPool().isEmpty() && (ph.is(PhaseType.COMBAT_BEGIN) || ph.is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE) || ph.is(PhaseType.COMBAT_DAMAGE) || ph.is(PhaseType.COMBAT_END))) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !"act".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                if (so.usesTargeting() || so.getSubAbility() != null) { continue; }
                final ApiType a = so.getApi();
                if (a != ApiType.Draw && a != ApiType.Scry && a != ApiType.Surveil && a != ApiType.Dig && a != ApiType.DigMultiple) { continue; }
                final java.util.Set<PhaseType> rp = so.getRestrictions() == null ? null : so.getRestrictions().getPhases();
                if (rp != null && !rp.isEmpty()) { continue; }
                if (stkEmpty || (SearchFix.untied(so, game) && stackSafeForDefer(game, me, so))) {
                    why[i] = "defer: untargeted card-draw/filter ability can wait until after this combat step";
                    System.out.println("DEFEROT seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (combat draw)");
                }
            }
        }

        final boolean cut = !fAudit;
        final boolean isOppEndStep = !myTurn && ph.is(PhaseType.END_OF_TURN) && game.getStack().isEmpty()
                && game.getNextPlayerAfter(ph.getPlayerTurn()) == me;

        // In 4-player Commander, on an earlier opponent's END_OF_TURN (not the opponent right before our turn),
        // defer pure untargeted draw/dig/scry/token/flash-permanent plays when we have no opponent-turn cast trigger
        // or untap-each-turn engine so we hold up mana and act on isOppEndStep right before our turn.
        final boolean earlyEndStep = !myTurn && ph.is(PhaseType.END_OF_TURN) && !isOppEndStep
                && stkEmpty && game.getPlayers().size() > 2 && !hasOppTurnPayoff(me);
        if (earlyEndStep) {
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (why[i] != null || !("cast".equals(o.k) || "act".equals(o.k)) || !(o.ref instanceof SpellAbility)) { continue; }
                final SpellAbility so = (SpellAbility) o.ref;
                if (so.usesTargeting()) { continue; }
                final java.util.Set<PhaseType> rp = so.getRestrictions() == null ? null : so.getRestrictions().getPhases();
                if (rp != null && !rp.isEmpty()) { continue; }
                if (isPreTurnEotDeferrable(so) && SearchFix.deferrable(so, false, true)) {
                    why[i] = "defer: wait for the end step right before my turn (not last opponent's EOT)";
                    System.out.println("DEFEROT seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase() + " option=" + o.n + " (wait pre-turn EOT)");
                }
            }
        }
        final boolean hasStackOpt = !stkEmpty && hasStackTargetingOption(d, why, cut);
        final boolean canMemo = !ownMain && !isOppEndStep && (game.getStack().isEmpty() || !hasStackOpt);
        String stateOptsSig = null;
        int legalCount = 0, onlyIdx = 0;
        for (int i = 0; i < d.opts.size(); i++) {
            if (!(cut && why[i] != null)) {
                legalCount++;
                onlyIdx = i;
            }
        }
        final int domLand = legalCount > 1 && ownMain && game.getStack().isEmpty() ? Speed.dominatingUntappedLand(d, why, cut, me) : -1;
        if (domLand > 0) {
            final Speed.Step dlStep = new Speed.Step();
            dlStep.j = domLand; dlStep.top = 1.0; dlStep.second = 0.0; dlStep.scored = 1; dlStep.legal = legalCount;
            return Speed.answerSafe(this, ans, d, dlStep, why, cut, game, me);
        }
        if (legalCount > 1 && ownMain && game.getStack().isEmpty()) { ensureAct2.run(); }
        final Speed.Step sp = legalCount > 1 && act2 != null && act2Ran[0] ? Speed.step(d, why, cut, pa, pPassRef[0], pPassRef[1]) : null;
        if (sp != null && game.getStack().isEmpty() && ownMain && Speed.skipSafe(sp, d, why, cut) && !Speed.skipFiltered(sp, d, why, game, me)) {   // [FEAT2] play.skip.safe; [FEAT4] filters; [WAVE4] ownMain + empty stack only
            final Next.Answer sa0 = Speed.answerSafe(this, ans, d, sp, why, cut, game, me);
            final TabAgent.ScoreHook hook = TabAgent.SCORE_HOOK;
            if (hook != null) { hook.scored(d, null, null, "skip"); }
            return sa0;
        }
        final String tpSig = Reuse.TURNPASS && legalCount > 1 && game.getStack().isEmpty() && !ownMain && !isOppEndStep ? Reuse.tpSig(game, me, d, why, cut) : null;
        final TriggerPass previous = Reuse.salt == 0 ? triggerPasses.remove(me.getId()) : null;
        final TriggerPass batch = Reuse.salt == 0 && legalCount > 1 && !hasStackOpt && game.getStack().size() > 1
                ? TriggerPass.capture(game, me, d, why) : null;
        final long timeouts = Lines.LINE_TIMEOUTS.get();
        final boolean repeated = previous != null && previous.continues(game, me, batch);
        final boolean tpHit = repeated || tpSig != null && tpSig.equals(Reuse.TP.get(me.getId()));
        if (tpHit && !repeated) { Reuse.TP_N.incrementAndGet(); System.out.println("TURNPASS seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " " + ph.getPhase()); }
        else if (tpSig != null && Reuse.TP_DEBUG) { Reuse.tpMiss(game, me, tpSig); }   // [FEAT2] which component changed
        final int planIdx = legalCount > 1 && Reuse.EXEC && Reuse.salt == 0 ? Reuse.execIdx(game, me, d, why, cut, pa) : -1;
        int repIdx = -1;
        if (legalCount > 1 && planIdx < 0 && loopLastKey != null && loopRun >= REPEAT_AFTER && !loopDead.contains(loopLastKey)
                && Integer.valueOf(game.getStack().size()).equals(loopStack.get(loopLastKey))   // same stack depth as at the last use (triggers it answers to)
                && loopLastKey.startsWith(me.getId() + "|") && loopLastOpts.equals(loopOpts(me, d, why))) {
            if (loopRes(me).preserves(loopLastRes)) {
                for (int i = 1; i < d.opts.size() && repIdx < 0; i++) {
                    final Decision.Opt o = d.opts.get(i);
                    if (why[i] == null && "act".equals(o.k) && loopLastKey.equals(loopKey(me, o)) && o.ref instanceof SpellAbility && !chainUsesTargeting((SpellAbility) o.ref)) { repIdx = i; }
                }
            }
        }
        @SuppressWarnings("unchecked")
        final Map<Integer, OwnBeam.Seq>[] beamHints = new Map[1];
        final int beamPlanIdx = OwnBeam.ON && ownMain && legalCount > 1 && planIdx < 0 && repIdx < 0 && !tpHit
                ? OwnBeam.nextPlannedIdx(game, me, d, why, cut) : -1;
        final int clearIdx = clearGap <= 0 || legalCount <= 1 || repIdx >= 0 || tpHit || planIdx >= 0 || beamPlanIdx >= 0
                || !act2Ran[0] || (hasStackOpt && !game.getStack().isEmpty()) ? -1
                : clearChoice(me, game, d, why, cut, pa, pPassRef[0], pPassRef[1]);
        if (legalCount <= 1) {
            for (int i = 0; i < d.opts.size(); i++) { s.add(null); }
            ans.by = "1 legal action";
            srcLog = "1legal";
        } else if (clearIdx >= 0) {
            for (int i = 0; i < d.opts.size(); i++) { s.add(null); }
            ans.by = "step model alone (clear choice)";
            srcLog = "clear";
        } else if (repIdx >= 0) {
            for (int i = 0; i < d.opts.size(); i++) { s.add(null); }
            ans.by = "repeat (the search chose this ability " + loopRun + " times in a row this turn and nothing else changed)";
            srcLog = "repeat";
        } else if (tpHit) {
            // [CACHE 11-27] play.reuse.turnpass: nothing my options depend on changed since a search said PASS
            for (int i = 0; i < d.opts.size(); i++) { s.add(null); }
            ans.by = repeated ? "PASS reused (same token triggers, no scored alternative)"
                    : "PASS reused (nothing my options depend on changed since the search that said PASS)";
            srcLog = "turnpass";
        } else if (planIdx >= 0 || beamPlanIdx >= 0) {
            // [CACHE 11-27] -Dplay.reuse.plan.exec or OwnBeam multi-step plan
            for (int i = 0; i < d.opts.size(); i++) { s.add(null); }
            ans.by = planIdx >= 0
                    ? "turn plan (the chosen line of an earlier search of this turn)"
                    : "beam plan (next step of a multi-step own-turn sequence)";
            srcLog = "plan";
        } else if (canMemo && (stateOptsSig = priorityStateSig(game, me, d, why, cut, ownMain, isOppEndStep, hasStackOpt)) != null && (memoHit = passMemo.containsKey(stateOptsSig))) {
            final List<Double> cached = passMemo.get(stateOptsSig);
            srcLog = "memo";
            for (int i = 0; i < d.opts.size(); i++) { s.add(i < cached.size() ? cached.get(i) : null); }
        } else {
            ensureAct2.run();
            if (variantsOn) { Choice.spread(d, pa); }
            Reuse.decP = me; Reuse.decTurn = ph.getTurn(); Reuse.DEC.incrementAndGet(0);   // [CACHE 11-27] event segments
            final long[] evS0 = Reuse.evAt();
            Lines.ACT.set(oppAct ? this : null);
            s.clear();
            fairSalt = 0;
            eot.muted = true;
            try {
                GameMemento m0 = null;
                try {
                    if (!(fast && fair)) { m0 = GameMemento.capture(game); }
                } catch (Throwable e) {
                    noteError(e);
                    linesBroken[0] = true;
                }
                m0 = fast && fair ? fairFast(game, me, ctl) : fairBegin(game, me, ctl, m0);
                final java.util.function.Supplier<forge.ai.PlayerControllerAi> mkPass = () -> {
                    if (own) {
                        final Lines.FollowCtl fc = new Lines.FollowCtl(game, me, this);
                        if (pp > 0 && (ownMain || isOppEndStep)) { fc.barTurn = ph.getTurn(); fc.barPhase = (pp == 1 || isOppEndStep) ? ph.getPhase() : null; }
                        return fc;
                    }
                    final Lines.PassOnceCtl pc = new Lines.PassOnceCtl(game, me);
                    if (pp > 0 && (ownMain || isOppEndStep)) { pc.barTurn = ph.getTurn(); pc.barPhase = (pp == 1 || isOppEndStep) ? ph.getPhase() : null; }
                    return pc;
                };
                final forge.ai.PlayerControllerAi passCtl = mkPass.get();
                Lines.clearGo();
                final Reuse.LinePlans sh = (Reuse.SHARE || (Reuse.PLAN && Reuse.salt == 0)) && fopt ? new Reuse.LinePlans(d.opts.size()) : null;
                if (sh != null) { Reuse.begin(); }
                // ==== [FEAT2 11-27] ftab.fix.first: in my main phase the step model's top-scored option line is played BEFORE the
                // PASS line (the PASS line runs right after it, then the rest by score); the choice rule is unchanged ====
                final GameMemento m0f = m0;
                final boolean firstOpt = SearchFix.FIRST && ownMain && oneSnap && fopt && m0 != null;
                final boolean[] passDone = new boolean[1];
                final boolean[] go0 = new boolean[1];   // [VALUE] the PASS line ended in a game over in a later turn
                final boolean drNoopEot = !NoopEot.ON && !SearchFix.NOOP && DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect");
                final NoopEot.T[] eotT = (NoopEot.ON || drNoopEot) && fopt ? new NoopEot.T[d.opts.size()] : null;   // [FEAT10] ftab.fix.noopeot / DeltaRanker opt_spent_no_effect
                final NoopEot.T rootT = eotT != null ? NoopEot.snap(game) : null;
                final boolean[] drNoEffPen = drNoopEot ? new boolean[d.opts.size()] : null;
                final Runnable passLine = () -> {
                    passDone[0] = true;
                    // ==== [FEAT8 11-27] -Dftab.fix.anchor=1 (off by default; shutdown line ANCHORFIX): with ftab.fix.first the PASS line
                    // runs after the first option line, whose took() had switched the plan recorder off, so the PASS slot (the
                    // play.reuse.share anchor) kept the FIRST OPTION's turn-end signature and value: lines that reached the first
                    // option's state were valued as PASS's value + 0 (audit3 g1020 seq 12: Forest / Sulfur Falls 0.2216 = PASS,
                    // their real continuation 0.2457 = Rootbound Crag's). The recorder is restarted for the PASS line ====
                    if (sh != null && Reuse.ANCHORFIX) { if (!Reuse.rec) { Reuse.ANCHOR_N.incrementAndGet(); } Reuse.begin(); }
                    if (eotT != null) { NoopEot.arm(); }   // [FEAT10] ftab.fix.noopeot
                    try { s.set(0, m0f == null ? null : Lines.trial(game, me, ctl, m0f, 0, passCtl, () -> restOfTurn(game, me, mulls, known), linesBroken)); }
                    finally { if (eotT != null) { eotT[0] = NoopEot.take(); } }
                if (sh != null) { sh.record(0); }
                Reuse.shareAnchor(sh, s.get(0));   // [CACHE 11-27] play.reuse.share: the PASS line is the anchor
                go0[0] = Lines.lastGo();
                };
                final boolean[] off = new boolean[d.opts.size()];
                boolean any = false, allLegalAreLands = ownMain;
                for (int i = 1; i < d.opts.size(); i++) {
                    if (cut && why[i] != null) {
                        off[i] = true;
                    } else {
                        any = true;
                        if (!"land".equals(d.opts.get(i).k)) { allLegalAreLands = false; }
                    }
                }
                if (allLegalAreLands && any) { curEnds = 1; }
                linePlans = sh;
                s.add(null);
                long passStart = Lines.now();
                passLine.run();
                long passNs = Lines.now() - passStart;
                // ==== end ftab.fix.first (PASS always evaluated first so an unscored PASS placeholder never beats a scored play) ====
                for (int i = 1; i < d.opts.size(); i++) { s.add(null); }
                final boolean passAlreadyWins = s.get(0) != null && s.get(0) >= 100.5 && (!ownMain || !game.getStack().isEmpty());
                if (any && !passAlreadyWins) {
                    if (oneSnap) {
                        final Decision d2 = new Decision("PRIORITY");
                        final List<Integer> map = new ArrayList<>();
                        final List<Integer> order = new ArrayList<>();
                        for (int i = 1; i < d.opts.size(); i++) { order.add(i); }
                        // [VALUE] SearchFix.ACT_ORDER: an option without a step score (ability, card outside the hand) is ordered as
                        // "as good as stopping" (the step model's PASS / stop-cast reference) instead of always last
                        final double[] okey = SearchFix.orderKeys(d, pa, pPassRef[0], pPassRef[1]);
                        order.sort((u, w) -> Double.compare(okey[w], okey[u]));
                        final java.util.Set<Integer> must = SearchFix.mustTry(order, d, pa, pPassRef[0], pPassRef[1], ownMain);
                        if (firstOpt) {   // [FEAT2] ftab.fix.first: the top-scored playable option goes first; none -> PASS line now
                            int top = -1;
                            for (int i : order) {
                                final Decision.Opt o = d.opts.get(i);
                                if (off[i] || "pass".equals(o.k) || !(o.ref instanceof SpellAbility) || pa[i] < 0) { continue; }
                                if (top < 0 || pa[i] > pa[top]) { top = i; }
                            }
                            if (top < 0) { if (!passDone[0]) { passLine.run(); } }
                            else {
                                order.remove(Integer.valueOf(top));
                                order.add(0, top);
                                SearchFix.CNT.incrementAndGet(2);
                                System.out.println("FIXFIRST seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " first=" + d.opts.get(top).n);
                            }
                        }
                        final int bfSize = game.getCardsIn(ZoneType.Battlefield).size();
                        final int maxMainOpts = bfSize >= 32 ? 5 : (bfSize >= 20 ? 6 : 7);
                        int keptLands = 0;
                        for (int i : order) {
                            final Decision.Opt o = d.opts.get(i);
                            if (off[i] || "pass".equals(o.k) || !(o.ref instanceof SpellAbility)) { continue; }
                            final boolean isLandOpt = "land".equals(o.k);
                            if (!fAudit && ownMain && !allLegalAreLands && isLandOpt && keptLands >= 2 && !must.contains(i)) { continue; }
                            if (!fAudit && ownMain && d2.opts.size() >= maxMainOpts && !must.contains(i) && !(isLandOpt && keptLands == 0)
                                    && !(ph.is(PhaseType.MAIN1) && hasReach(me, (SpellAbility) o.ref, eotT == null ? null : eotT[0]))) { continue; }
                            if (isLandOpt) { keptLands++; }
                            d2.add(o.k, o.id, o.n, o.txt, o.v, o.ref);
                            map.add(i);
                        }
                        final Set<Integer> hand0 = new HashSet<>();
                        for (Card c : me.getCardsIn(ZoneType.Hand)) { hand0.add(c.getId()); }
                        final PhaseSnap psn = PhaseSnap.capture(game);
                        final CombatSnap cs = CombatSnap.capture(game);
                        final int[] curHostId = new int[]{-1};
                        final java.util.function.BiFunction<Game, Player, Double> body = (g, p) -> {
                            final Double[] v = new Double[1];
                            if (own) {
                                final Set<Integer> now = new HashSet<>();
                                for (Card c : p.getCardsIn(ZoneType.Hand)) { now.add(c.getId()); }
                                int gone = -1, n = 0;
                                for (Integer id : hand0) {
                                    if (!now.contains(id)) { gone = id; n++; }
                                }
                                final Lines.FollowCtl fc = new Lines.FollowCtl(g, p, this);
                                fc.skipId = n == 1 ? gone : curHostId[0];
                                Lines.withMineAndPassingOpponents(g, seats, 0, p, fc, () -> v[0] = restOfTurn(g, p, mulls, known));
                            } else {
                                Lines.passOpponents(g, seats, 0, p, () -> v[0] = restOfTurn(g, p, mulls, known));
                            }
                            return v[0];
                        };
                        final List<Double> r;
                        final boolean[] goJ = new boolean[d2.opts.size()];   // [VALUE] SearchFix.GO_RERUN
                        if (fopt && m0 != null && !d2.opts.isEmpty()) {
                            r = new ArrayList<>();
                            final GameMemento mo = m0;
                            for (int j = 0; j < d2.opts.size(); j++) {
                                if (j == 1 && !passDone[0]) { passLine.run(); }   // [FEAT2] ftab.fix.first: PASS right after the top option
                                // [VALUE] SearchFix.MUST: an option the step model clearly prefers to stopping is never cut by the
                                // budget and its line gets a real clock (not the 350 ms floor), up to the hard ceiling dms + dec.ceil
                                final boolean mt = must.contains(map.get(j)) && !Lines.decOverBy(Lines.DEC_CEIL_MS);
                                final boolean wallOver = DEC_WALL_MAX_MS > 0 && passDone[0] && j >= 3
                                        && (System.nanoTime() - t0Log) > DEC_WALL_MAX_MS * 1_000_000L;
                                final boolean over = wallOver || (!mt && j >= (ownMain ? MIN_OPT_LINES : 0) && Lines.decOver());
                                if (over) { Lines.decCut(); }
                                final SpellAbility optSa = (SpellAbility) d2.opts.get(j).ref;
                                curHostId[0] = optSa != null && optSa.getHostCard() != null ? optSa.getHostCard().getId() : -1;
                                if (linePlans != null) { Reuse.begin(); }
                                Reuse.shareArm = Reuse.SHARE && linePlans != null && passDone[0];   // [CACHE 11-27] play.reuse.share ([FEAT2] no anchor before the PASS line)
                                final long fl0 = mt && Lines.decOver() ? Lines.floor(SearchFix.FLOOR_MS) : -1;
                                if (fl0 >= 0) { SearchFix.CNT.incrementAndGet(0); }   // [BATCH] must-try line kept past the budget
                                Lines.clearGo();
                                SearchFix.NOOP_HIT.get()[0] = false;   // [VALUE] (Lines.option can return before it clears the flag)
                                final boolean eotC = eotT != null && !over && NoopEot.candidate(me, optSa);   // [FEAT10] ftab.fix.noopeot
                                if (eotC) { NoopEot.arm(); }
                                try {
                                    r.add(linesBroken[0] || ctl.trialBroken || over ? null
                                        : Lines.option(game, me, ctl, mo, j, optSa, () -> body.apply(game, me), linesBroken));
                                } finally {
                                    if (eotC) { eotT[map.get(j)] = NoopEot.take(); }
                                    if (fl0 >= 0) { Lines.floor(fl0); }
                                    Reuse.shareArm = false;
                                }
                                if (linePlans != null) { linePlans.record(map.get(j)); }
                                if (r.get(j) != null && !over) { Reuse.shareRecord(r.get(j)); }
                                if (SearchFix.SRCHTGT) { lineTgt[map.get(j)] = SearchFix.LINE_TGT.get(); }   // [FEAT3]
                                goJ[j] = r.get(j) != null && Lines.lastGo();
                                if (drNoEffPen != null && DeltaRanker.LAST_OPT_NO_EFFECT.get()[0]) { drNoEffPen[map.get(j)] = true; }
                                if (SearchFix.NOOP && SearchFix.NOOP_HIT.get()[0] && why[map.get(j)] == null) {   // [VALUE] do-nothing filter
                                    why[map.get(j)] = "do-nothing: the play changed nothing but spent my own resources";
                                    SearchFix.GO_STAT.incrementAndGet(4);
                                    System.out.println("DONOTHING game=" + ctl.gameId + " turn=" + ph.getTurn() + " seat=" + game.getRegisteredPlayers().indexOf(me)
                                        + " option=" + d.opts.get(map.get(j)).n + (Choice.label(d.opts.get(map.get(j))) != null ? " [" + Choice.label(d.opts.get(map.get(j))) + "]" : ""));
                                }
                                // ==== [FEAT6 11-27] ftab.fix.noop2: a do-nothing verdict held back only because other targets were untried -
                                // every other legal target is tried (cast + resolution only); none changes anything -> do-nothing ====
                                if (Noop2.ON && SearchFix.NOOP && why[map.get(j)] == null && Noop2.PT.get()[0] && r.get(j) != null && !linesBroken[0] && !ctl.trialBroken) {
                                    Noop2.PT.get()[0] = false;
                                    final String nv = Noop2.allInert(game, me, ctl, mo, j, optSa, linesBroken);
                                    if (nv != null) {
                                        why[map.get(j)] = "do-nothing: " + nv;
                                        SearchFix.GO_STAT.incrementAndGet(4);
                                        System.out.println("DONOTHING game=" + ctl.gameId + " turn=" + ph.getTurn() + " seat=" + game.getRegisteredPlayers().indexOf(me)
                                            + " option=" + d.opts.get(map.get(j)).n + (Choice.label(d.opts.get(map.get(j))) != null ? " [" + Choice.label(d.opts.get(map.get(j))) + "]" : "") + " (NOOP2 " + nv + ")");
                                    }
                                }
                                // ==== end ftab.fix.noop2 ====
                            }
                            if (!passDone[0]) { passLine.run(); }   // [FEAT2] ftab.fix.first: one option only
                            // ==== [FEAT10] ftab.fix.noopeot: an option whose turn-end table equals the PASS line's (but my spent resources) is do-nothing ====
                            if (eotT != null && !linesBroken[0]) {
                                for (int i = 1; i < eotT.length; i++) {
                                    final SpellAbility oSa = (SpellAbility) d.opts.get(i).ref;
                                    if (why[i] != null || oSa == null || !NoopEot.candidate(me, oSa)) { continue; }
                                    if (eotT[i] == null || eotT[0] == null) { NoopEot.CNT.incrementAndGet(3); continue; }
                                    NoopEot.CNT.incrementAndGet(0);
                                    final int meIdx = game.getRegisteredPlayers().indexOf(me);
                                    final String nr = NoopEot.same(eotT[0], eotT[i], meIdx);
                                    if (nr == null) { continue; }
                                    if (oSa.getHostCard() != null && NoopEot.passUsedHost(rootT, eotT[0], oSa.getHostCard().getId(), meIdx)) { continue; }
                                    final boolean oppNonCombatEmpty = !myTurn && !ph.inCombat() && game.getStack().isEmpty();
                                    final String ex = NoopEot.exempt(oSa, oppNonCombatEmpty);
                                    if (ex != null) { NoopEot.CNT.incrementAndGet(2); System.out.println("NOOPSKIP option=" + d.opts.get(i).n + " (noopeot: " + ex + ")"); continue; }
                                    NoopEot.CNT.incrementAndGet(1);
                                    if (NoopEot.ON) {
                                        why[i] = "do-nothing: " + nr;
                                        SearchFix.GO_STAT.incrementAndGet(4);
                                        System.out.println("DONOTHING game=" + ctl.gameId + " turn=" + ph.getTurn() + " seat=" + game.getRegisteredPlayers().indexOf(me)
                                            + " option=" + d.opts.get(i).n + (Choice.label(d.opts.get(i)) != null ? " [" + Choice.label(d.opts.get(i)) + "]" : "") + " (NOOPEOT " + nr + ")");
                                    } else if (drNoopEot && (drNoEffPen == null || !drNoEffPen[i])) {
                                        final int mj = map.indexOf(i);
                                        if (mj >= 0 && mj < r.size() && r.get(mj) != null) {
                                            r.set(mj, r.get(mj) + DeltaRanker.ACTIVE.optDelta("opt_spent_no_effect", 1.0));
                                        }
                                    }
                                }
                            }
                            // ==== end ftab.fix.noopeot ====
                            // A single hidden reveal can dominate a line. Sample additional
                            // orders only after every candidate has had its first trial.
                            for (int j = 0; fair && j < r.size() && !Lines.decOver(); j++) {
                                if (r.get(j) == null || !(d2.opts.get(j).ref instanceof SpellAbility sa) || !revealsPermanent(sa)) { continue; }
                                curHostId[0] = sa.getHostCard().getId();
                                double sum = r.get(j);
                                int count = 1;
                                for (int k = 1; k <= SearchFix.GO_SAMPLES && !linesBroken[0] && !ctl.trialBroken && !Lines.decOver(); k++) {
                                    final Double score = Lines.option(game, me, ctl, mo, j, sa, () -> body.apply(game, me), linesBroken, k);
                                    if (score != null) { sum += score; count++; }
                                }
                                r.set(j, sum / count);
                            }
                            if (OwnBeam.ON && ownMain && !linesBroken[0] && !ctl.trialBroken) {
                                beamHints[0] = OwnBeam.refine(this, game, me, ctl, mo, d, d2, map, why, r, body, mulls, known, linePlans, t0Log, linesBroken);
                            }
                            // [VALUE] SearchFix.GO_RERUN: when some lines end in a game over in a later turn (one random playout's
                            // outcome) and others end in a model estimate, each game-over line is played again with
                            // GO_SAMPLES more seeds and its value is the mean of its samples
                            if (SearchFix.GO_RERUN) {
                                boolean anyGo = go0[0] && s.get(0) != null, anyEst = s.get(0) != null && !go0[0];
                                for (int j = 0; j < r.size(); j++) {
                                    if (r.get(j) == null) { continue; }
                                    if (goJ[j]) { anyGo = true; } else { anyEst = true; }
                                }
                                if (anyGo && anyEst) {
                                    SearchFix.GO_STAT.incrementAndGet(0);
                                    final long fl1 = Lines.floor(SearchFix.FLOOR_MS);
                                    try {
                                        if (go0[0] && s.get(0) != null) {
                                            double sum = s.get(0); int n = 1;
                                            for (int k = 1; k <= SearchFix.GO_SAMPLES && !linesBroken[0] && !ctl.trialBroken && !Lines.decOverBy(Lines.DEC_CEIL_MS)
                                                    && (DEC_WALL_MAX_MS <= 0 || (System.nanoTime() - t0Log) < DEC_WALL_MAX_MS * 1_000_000L); k++) {
                                                final Double v2 = Lines.trial(game, me, ctl, mo, 7777L * k, mkPass.get(), () -> restOfTurn(game, me, mulls, known), linesBroken);
                                                SearchFix.GO_STAT.incrementAndGet(1);
                                                if (v2 != null) { sum += v2; n++; }
                                            }
                                            s.set(0, sum / n);
                                        }
                                        for (int j = 0; j < r.size(); j++) {
                                            if (!goJ[j]) { continue; }
                                            double sum = r.get(j); int n = 1;
                                            final SpellAbility optSa = (SpellAbility) d2.opts.get(j).ref;
                                            curHostId[0] = optSa != null && optSa.getHostCard() != null ? optSa.getHostCard().getId() : -1;
                                            for (int k = 1; k <= SearchFix.GO_SAMPLES && !linesBroken[0] && !ctl.trialBroken && !Lines.decOverBy(Lines.DEC_CEIL_MS)
                                                    && (DEC_WALL_MAX_MS <= 0 || (System.nanoTime() - t0Log) < DEC_WALL_MAX_MS * 1_000_000L); k++) {
                                                final Double v2 = Lines.option(game, me, ctl, mo, j + 1000 * k, optSa, () -> body.apply(game, me), linesBroken);
                                                SearchFix.GO_STAT.incrementAndGet(1);
                                                if (v2 != null) { sum += v2; n++; }
                                            }
                                            r.set(j, sum / n);
                                        }
                                    } finally {
                                        Lines.floor(fl1);
                                    }
                                }
                            }
                        } else {
                            r = d2.opts.isEmpty() ? new ArrayList<>() : ctl.tryOptions(d2, body);
                        }
                        if (cs != null) { cs.restore(); }
                        if (psn != null) { psn.restore(); }
                        double bestSoFar = (s.size() > 0 && s.get(0) != null) ? s.get(0) : Double.NEGATIVE_INFINITY;
                        for (int j = 0; j < map.size() && j < r.size(); j++) {
                            if (r.get(j) != null && r.get(j) > bestSoFar) { bestSoFar = r.get(j); }
                        }
                        for (int j = 0; j < map.size() && j < r.size(); j++) {
                            final int i = map.get(j);
                            if (inDamageCombat && eotT != null && r.get(j) != null
                                    && d.opts.get(i).ref instanceof SpellAbility sa
                                    && protectionCanWait(game, me, sa, eotT[0], eotT[i])) {
                                why[i] = "defer: no legal protection target is involved in combat";
                                if (cut) { continue; }
                            }
                            s.set(i, r.get(j));
                            if (tgt > 0 && r.get(j) != null && m0 != null && !linesBroken[0] && !ctl.trialBroken
                                    && !(bestSoFar > -90.0 && r.get(j) < bestSoFar - 0.55)) {
                                final GameObject[] bt = new GameObject[1];
                                final List<Next.Alt> ta = new ArrayList<>();
                                tlPassRef = i > 0 && s.size() > 0 && s.get(0) != null ? s.get(0) : Double.NaN;
                                final Card searched = lineTgt[i] == null ? null : lineTgt[i].singleCard();
                                final Double tv = targetLines(game, me, ctl, m0, d, i, known, mulls, r.get(j), bt, ta, t0Log, searched, bestSoFar);
                                if (tv != null) {
                                    tgtAlts.put(i, ta);
                                    s.set(i, tv);
                                    forcedT[i] = bt[0];
                                    if (tv > bestSoFar) { bestSoFar = tv; }
                                }
                            }
                        }
                    } else {
                        for (int i0 = 1; i0 < d.opts.size(); i0++) {
                            final int i = i0;
                            if (off[i]) { continue; }
                            final PhaseSnap psn = PhaseSnap.capture(game);
                            final CombatSnap cs = CombatSnap.capture(game);
                            final Double[] v = new Double[1];
                            ctl.tryOption(d, i, (g, p) -> {
                                if (own) {
                                    final Lines.FollowCtl fc = new Lines.FollowCtl(g, p, this);
                                    fc.skipId = d.opts.get(i).ref instanceof SpellAbility && ((SpellAbility) d.opts.get(i).ref).getHostCard() != null
                                            ? ((SpellAbility) d.opts.get(i).ref).getHostCard().getId() : -1;
                                    Lines.withMineAndPassingOpponents(g, seats, 0, p, fc, () -> v[0] = restOfTurn(g, p, mulls, known));
                                } else {
                                    Lines.passOpponents(g, seats, 0, p, () -> v[0] = restOfTurn(g, p, mulls, known));
                                }
                                return v[0];
                            });
                            s.set(i, v[0]);
                            if (cs != null) { cs.restore(); }
                            if (psn != null) { psn.restore(); }
                            if (tgt > 0 && v[0] != null && m0 != null && !linesBroken[0] && !ctl.trialBroken) {
                                final GameObject[] bt = new GameObject[1];
                                final List<Next.Alt> ta = new ArrayList<>();
                                tlPassRef = i > 0 && s.size() > 0 && s.get(0) != null ? s.get(0) : Double.NaN;
                                final Double tv = targetLines(game, me, ctl, m0, d, i, known, mulls, v[0], bt, ta, t0Log, null, Double.NEGATIVE_INFINITY);
                                if (tv != null) {
                                    tgtAlts.put(i, ta);
                                    s.set(i, tv);
                                    forcedT[i] = bt[0];
                                }
                            }
                        }
                    }
                }
                if (!passDone[0]) { passLine.run(); }   // [FEAT2] ftab.fix.first: never leave the PASS line out
                if (OwnBeam.ON && ownMain && fair && m0 != null && ctl instanceof TabAgent.Ctl seat) {
                    Look1.Sequence.refine(this, me, seat, d, why, s, forcedT);
                }
                if (fair && m0 != null && ctl instanceof TabAgent.Ctl seat
                        && (ownMain || (seat.reserveTurn == me.getTurn() && RoundPlan.opponentStack(me) != null))
                        && (beamHints[0] == null || beamHints[0].isEmpty())) {
                    RoundPlan.refine(this, me, seat, m0, d, why, s, forcedT, known, passNs);
                }
            } finally {
                fairEnd(game);
                eot.muted = false;
                eot.hook = null;
            }
            Lines.ACT.remove();
            fairSalt = 0;
            Reuse.decP = null; Reuse.decTurn = -1;
            { final long[] e1 = Reuse.evAt(); searchEv = e1[0] + e1[1] - evS0[0] - evS0[1]; }
            if (Reuse.LOG) { System.out.println("REUSE | " + Reuse.summary()); }
        }
        final double v0 = passBaseline(s, DeltaRanker.ACTIVE != null);
        int best = legalCount == 1 ? onlyIdx : clearIdx >= 0 ? clearIdx : 0;
        final Double[] sc = new Double[d.opts.size()];
        final String[] note = new String[d.opts.size()];
        sc[0] = Double.isFinite(v0) ? v0 : null;
        if (fL) {
            double bl = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < d.opts.size() && i < s.size(); i++) {
                if (s.get(i) != null && why[i] == null) { bl = Math.max(bl, s.get(i)); }
            }
            for (int i = 1; i < d.opts.size() && i < s.size(); i++) {
                if (s.get(i) != null && why[i] == null && s.get(i) < bl - fmarg) {
                    why[i] = String.format(Locale.ROOT, "the look-ahead says it loses a lot (%.3f under the best line)", bl - s.get(i));
                }
            }
        }
        if (pp > 0) {
            final double v0Clamped = Double.isFinite(v0) ? Math.max(0.0, Math.min(1.0, v0)) : 0.5;
            final double vScale = Math.max(0.15, Math.min(1.0, 4.0 * v0Clamped * (1.0 - v0Clamped)));
            double bs = v0;
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                final Double v = i < s.size() ? s.get(i) : null;
                if (v == null) { continue; }
                final Card host = o.ref instanceof SpellAbility ? ((SpellAbility) o.ref).getHostCard() : null;
                final boolean isLand = "land".equals(o.k);
                final boolean sorcerySpeed = "cast".equals(o.k) && o.ref instanceof SpellAbility && slow((SpellAbility) o.ref);
                final boolean loyalty = pwLoy && o.ref instanceof SpellAbility && ((SpellAbility) o.ref).isPwAbility();
                final boolean theirEndNow = isOppEndStep && o.ref instanceof SpellAbility
                        && (("cast".equals(o.k) && host != null && host.isInZone(ZoneType.Hand))
                            || ("act".equals(o.k) && (manaTapOnly((SpellAbility) o.ref) || (((SpellAbility) o.ref).getPayCosts() != null && ((SpellAbility) o.ref).getPayCosts().hasTapCost()))));
                final double pRef = isLand ? pPassRef[0] : pPassRef[1];
                final double stepPrior = (pa[i] >= 0 && pRef >= 0) ? SearchFix.prior(vScale, pa[i], pRef, pPassRef[0], isLand) : 0.0;   // [VALUE] = 0.03 x vScale x (pa - pRef) by default
                final double bias;
                if (BotConfig.CURRENT.isRulesOff()) {
                    bias = 0.0;
                } else if (ownMain && (sorcerySpeed || loyalty || isLand)) {
                    bias = eps * vScale;
                } else if (theirEndNow) {
                    bias = -1e-4;
                } else {
                    bias = -epsa * vScale;
                }
                double optBonus = 0.0;
                if (!SearchFix.DEFER && DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_pre_main_deferrable")
                        && myTurn && (game.getStack().isEmpty() || stk3 != null) && (ph.is(PhaseType.UPKEEP) || ph.is(PhaseType.DRAW))
                        && ("cast".equals(o.k) || "act".equals(o.k)) && o.ref instanceof SpellAbility
                        && SearchFix.deferrable((SpellAbility) o.ref, ph.is(PhaseType.UPKEEP), true)
                        && (stk3 == null || SearchFix.untied((SpellAbility) o.ref, game))) {
                    optBonus += DeltaRanker.ACTIVE.optDelta("opt_pre_main_deferrable", 1.0);
                }
                final boolean mainSpecial = "act".equals(o.k) && host != null && host.isInZone(ZoneType.Hand)
                        && (host.hasKeyword(Keyword.FORETELL) || host.hasKeyword(Keyword.SUSPEND) || host.hasKeyword(Keyword.PLOT));
                if (BotConfig.CURRENT.isRulesOff() && DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_is_own_main_play")
                        && ownMain && (isLand || sorcerySpeed || loyalty || mainSpecial)) {
                    optBonus += DeltaRanker.ACTIVE.optDelta("opt_is_own_main_play", 1.0);
                }
                // the land drop first when it is what makes a card in hand / my commander castable this turn (cost = my mana + 1): the
                // land line's play-out rarely finds that follow-up, so spells were cast first and the big card stayed in hand.
                // Skip this blind bonus when a castable Landfall permanent is in d.opts so the rollout decides Landfall-before-land on merits.
                if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_land_unlocks_cast") && ownMain && isLand
                        && game.getStack().isEmpty() && !hasCastableLandfall(d, why, cut)
                        && landUnlocksCast(me, host != null ? host : o.ref instanceof Card ? (Card) o.ref : null)) {
                    optBonus += DeltaRanker.ACTIVE.optDelta("opt_land_unlocks_cast", 1.0);
                }
                // a land that enters tapped costs nothing on a turn where one more mana would cast nothing anyway: it goes first, the
                // untapped land is kept for a turn that needs the mana (Island before Swiftwater Cliffs with nothing castable)
                if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_tapped_land_free") && ownMain && isLand
                        && game.getStack().isEmpty() && tappedLandIsFree(me, host != null ? host : o.ref instanceof Card ? (Card) o.ref : null)) {
                    optBonus += DeltaRanker.ACTIVE.optDelta("opt_tapped_land_free", 1.0);
                }
                if (DeltaRanker.ACTIVE != null && ("cast".equals(o.k) || "act".equals(o.k)) && o.ref instanceof SpellAbility) {
                    final SpellAbility saOpt = (SpellAbility) o.ref;
                    if (!myTurn && ph.getPlayerTurn() != null
                            && canWaitForCombat(saOpt, ph.getPhase(), ph.getPlayerTurn().isPhasesReversed())
                            && (stkEmpty || (saOpt.getApi() == ApiType.Pump && !saOpt.hasParam("NumDef")
                                && SearchFix.untied(saOpt, game) && !stackHasOppTargetingTeam(game, me)))) {
                        optBonus += DeltaRanker.ACTIVE.optDelta("opt_other_turn_deferrable", 1.0);
                    }
                    // Waiting can still buy a target until the last end step before we untap.
                    if (stkEmpty && !isOppEndStep && !hasAttackers && me.getManaPool().isEmpty()
                            && DeltaRanker.ACTIVE.hasOptionWeight("opt_lost_response")) {
                        final int responses = reservedCounters(me, saOpt);
                        optBonus += DeltaRanker.ACTIVE.optDelta("opt_lost_response", responses);
                        // Unlike untargeted development above, a targeted play can be urgent.
                        // Let the rollout compete with the value of waiting another turn.
                        if (responses > 0 && earlyEndStep && SearchFix.deferrable(saOpt, false, true)) {
                            optBonus += DeltaRanker.ACTIVE.optDelta("opt_other_turn_deferrable", 1.0);
                        }
                    }
                    if (!game.getStack().isEmpty()) {
                        if (DeltaRanker.ACTIVE.hasOptionWeight("opt_counters_opp_cmc")) {
                            final double oppCmc = maxCounterableOppStackCmc(game, me, saOpt);
                            if (oppCmc > 0.0) {
                                optBonus += DeltaRanker.ACTIVE.optDelta("opt_counters_opp_cmc", oppCmc / 4.0);
                            }
                        }
                        if (DeltaRanker.ACTIVE.hasOptionWeight("opt_counters_ally_spell") && countersOnlyAllyOnStack(game, me, saOpt)) {
                            optBonus += DeltaRanker.ACTIVE.optDelta("opt_counters_ally_spell", 1.0);
                        }
                    }
                    // a fog (prevent all combat damage this turn) with no opposing attack left this turn - my own or my team mate's turn,
                    // or after combat damage - spends the card for nothing: the same penalty as any play without an effect
                    if (DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect") && (fogWithoutCombat(game, me, saOpt) || crewOfTapped(saOpt)
                            || TgtInert.unusedCharge(me, saOpt))) {
                        optBonus += DeltaRanker.ACTIVE.optDelta("opt_spent_no_effect", 1.0);
                    }
                    if (podOn(game) && DeltaRanker.ACTIVE.hasOptionWeight("opt_ally_harm_only") && !Pod.playOk(me, saOpt)) {
                        optBonus += DeltaRanker.ACTIVE.optDelta("opt_ally_harm_only", 1.0);
                    }
                }
                sc[i] = v + stepPrior + bias + optBonus;
                if (cut && why[i] != null) {
                    sc[i] = null;
                    continue;
                }
                final boolean isAct = "act".equals(o.k);
                boolean freeOppEndTap = false;
                boolean freeLandFetch = false;
                if (isAct && o.ref instanceof SpellAbility) {
                    final SpellAbility actSa = (SpellAbility) o.ref;
                    if (isOppEndStep) {
                        final forge.game.cost.Cost pc = actSa.getPayCosts();
                        freeOppEndTap = pc != null && pc.hasTapCost() && !pc.hasManaCost()
                                && !pc.hasSpecificCostType(forge.game.cost.CostSacrifice.class)
                                && !pc.hasSpecificCostType(forge.game.cost.CostDiscard.class)
                                && !pc.hasSpecificCostType(forge.game.cost.CostPayLife.class);
                    }
                    if ((ownMain || isOppEndStep) && isSelfSacLandFetch(actSa, me)) {
                        freeLandFetch = true;
                    }
                }
                final boolean allowTieOverPass = best == 0 && (!isAct || freeOppEndTap || freeLandFetch) && v0 < 99.0;
                final double tieTol = freeLandFetch ? 0.05 : 1e-6;
                final boolean beats = (isAct && !freeOppEndTap && !freeLandFetch)
                        ? activationImproves(sc[i], bs, v0)
                        : (sc[i] > bs || (allowTieOverPass && sc[i] >= bs - tieTol));
                if (beats) {
                    bs = sc[i];
                    best = i;
                }
            }
        } else {
            double bv = Double.NEGATIVE_INFINITY;
            int land = -1;
            double lv = Double.NEGATIVE_INFINITY;
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                final Double v = s.get(i);
                if (v == null) { continue; }
                final boolean isLand = "land".equals(o.k);
                final boolean sorcerySpeed = "cast".equals(o.k) && o.ref instanceof SpellAbility && slow((SpellAbility) o.ref);
                if (isLand) {
                    if (v > lv) { lv = v; land = i; }
                    continue;
                }
                final double need = ownMain && sorcerySpeed ? v0 - eps : v0 + epsa;
                if (v >= need && v > bv) {
                    bv = v;
                    best = i;
                }
            }
            if (land >= 0 && ownMain) {
                if (lv >= v0 - epsl) { best = land; }
            } else if (land >= 0 && lv >= v0 + epsa && lv > bv) {
                best = land;
            }
            for (int i = 1; i < d.opts.size() && i < s.size(); i++) { sc[i] = s.get(i); }
        }
        // [VALUE] SearchFix.MUST (b): PASS never wins by default - in my main phase, when fewer than two lines got a value, the
        // step model's clear favourite (pa - stop reference >= MUST_MARGIN) is played instead of a PASS nobody compared
        final int stepPick = SearchFix.noValuePick(d, s, why, pa, pPassRef[0], pPassRef[1], ownMain, legalCount);
        if (clearIdx < 0 && stepPick > 0) { best = stepPick; SearchFix.GO_STAT.incrementAndGet(2); }
        for (int i = 0; i < d.opts.size(); i++) {
            if (why[i] != null) { note[i] = (cut ? "FILTERED: " : "would be filtered: ") + why[i]; }
        }
        if (planIdx >= 0) { best = planIdx; }
        else if (beamPlanIdx >= 0) {
            best = beamPlanIdx;
            final Card ft = OwnBeam.takeForcedTarget(game, me);
            if (ft != null && best > 0 && best < forcedT.length) { forcedT[best] = ft; }
        }
        if (repIdx >= 0) { best = repIdx; }
        // a won game needs no more risky plays: when stopping here already wins in the look-ahead (PASS -> my lethal attack),
        // veto a sweeper/harmful play (Earthquake for 1 into my own team) or near-tie (<= 0.01), while still allowing strictly
        // better creatures/auras/lands (e.g. Kamiz 101.031, Vow of Flight 101.030) that guarantee lethal even vs optimal blocks.
        if (best > 0 && planIdx < 0 && ownMain && game.getStack().isEmpty() && s.size() > best && s.get(0) != null && s.get(0) >= 100.0
                && s.get(best) != null && s.get(best) >= 100.0) {
            boolean riskyPlay = s.get(best) <= s.get(0) + 0.01;
            if (!riskyPlay && d.opts.get(best).ref instanceof SpellAbility) {
                for (SpellAbility x = (SpellAbility) d.opts.get(best).ref; x != null; x = x.getSubAbility()) {
                    final ApiType a = x.getApi();
                    if (a == ApiType.DamageAll || a == ApiType.DestroyAll || a == ApiType.SacrificeAll || a == ApiType.ChangeZoneAll) {
                        riskyPlay = true;
                        break;
                    }
                }
            }
            if (riskyPlay) {
                System.out.println("WINNOW seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + ph.getTurn() + " PASS " + s.get(0) + " kept over " + d.opts.get(best).n + " " + s.get(best));
                best = 0;
            }
        }
        if (CacheFix.ON && memoHit && best != 0) { best = CacheFix.memoPass(game, me, d, best); }   // [FEAT8] ftab.fix.cache: a memo entry is a searched PASS
        if (OwnBeam.ON && ownMain && beamPlanIdx < 0) {
            final int rootForcedId = OwnBeam.recordChosen(game, me, ph.getTurn(), ph.getPhase(), best, beamHints[0]);
            if (rootForcedId >= 0 && best > 0 && best < forcedT.length && forcedT[best] == null) {
                forcedT[best] = OwnBeam.findCardById(game, rootForcedId);
            }
        }
        final String passWhat = !(pp > 0 && ownMain) ? "" : !ph.is(PhaseType.MAIN1) ? "(end the turn)"
                : pp == 1 ? "(to combat)" : "(to combat, no more plays this turn)";
        for (int i = 0; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            String what = i == 0 ? passWhat : o.n == null ? "" : o.n;
            if (i > 0 && "act".equals(o.k) && o.txt != null) { what += " [" + (o.txt.length() > 60 ? o.txt.substring(0, 60) + "..." : o.txt) + "]"; }
            else if (i > 0 && "cast".equals(o.k) && Choice.label(o) != null) { what += " [" + Choice.label(o) + "]"; }
            if (i > 0 && forcedT[i] != null) { what += " -> " + nameOf(forcedT[i]); }
            final Double est = i < s.size() ? s.get(i) : null;
            ans.alts.add(new Next.Alt(kindName(o.k), what, sc[i], i == 0 && s.get(0) == null ? null : est,
                    note[i] != null ? note[i] : est != null ? null : "not played out"));
            if (i == best) {
                ans.kind = kindName(o.k);
                ans.what = what;
                ans.score = sc[i];
            }
        }
        ans.index = best;
        if (best > 0 && best < d.opts.size() && "act".equals(d.opts.get(best).k)) {
            final String lk = loopKey(me, d.opts.get(best));
            loopCnt.merge(lk, 1, Integer::sum);
            loopSeen.computeIfAbsent(lk, k -> new java.util.HashSet<>()).add(loopBoard(game, me));
            loopStack.put(lk, game.getStack().size());
            if (repIdx < 0) { loopRun = lk.equals(loopLastKey) && "search".equals(srcLog) ? loopRun + 1 : 1; }
            loopLastKey = lk; loopLastOpts = loopOpts(me, d, why); loopLastRes = loopRes(me);
        } else if (loopLastKey != null && loopLastKey.startsWith(me.getId() + "|") && (best != 0 || game.getStack().isEmpty())) {
            loopLastKey = null; loopRun = 0;   // another play, or a pass on an empty stack: the run is over
        }
        if (best == 0 && batch != null && (repeated || "search".equals(srcLog)
                && TriggerPass.unopposedPass(s, Lines.LINE_TIMEOUTS.get() > timeouts))) {
            triggerPasses.put(me.getId(), batch);
        }
        if (Reuse.TURNPASS && !tpHit) {   // [CACHE 11-27] play.reuse.turnpass: remember a searched PASS
            if (tpSig != null && best == 0 && "search".equals(srcLog)) { if (Reuse.TP.size() > 16) { Reuse.TP.clear(); } Reuse.TP.put(me.getId(), tpSig); }
            else if (best != 0) { Reuse.TP.remove(me.getId()); }
        }
        if (planIdx >= 0 || beamPlanIdx >= 0 || tpHit) {
            // no memo entry: the plan's / reused answer carries no line values
        } else if (clearIdx >= 0) {
            if (best != 0) { passMemo.clear(); }
        } else if (best == 0 && legalCount > 1 && (canMemo || (myTurn && ph.is(PhaseType.MAIN2) && game.getStack().isEmpty())) && (!ownMain || ph.is(PhaseType.MAIN2) || !game.getStack().isEmpty())) {
            if (stateOptsSig == null) { stateOptsSig = priorityStateSig(game, me, d, why, cut, ownMain, isOppEndStep, hasStackOpt); }
            if (passMemo.size() > 64) { passMemo.clear(); }
            passMemo.put(stateOptsSig, new ArrayList<>(s));
        } else if (best != 0) {
            passMemo.clear();
        }
        // ==== [FEAT3 11-27] ftab.fix.srchtgt: a searched cast / ability is made with the targets its line was valued with ====
        if (SearchFix.SRCHTGT) {
            if (best > 0 && forcedT[best] == null && lineTgt[best] != null && "search".equals(srcLog) && d.opts.get(best).ref instanceof SpellAbility
                    && ((SpellAbility) d.opts.get(best).ref).getHostCard() != null) {
                SearchFix.PEND.put(me.getId(), lineTgt[best]);
            } else {
                SearchFix.PEND.remove(me.getId());
            }
        }
        // ==== end ftab.fix.srchtgt ====
        if (best > 0 && forcedT[best] != null) {
            pendingTarget = forcedT[best];
            pendingHost = ((SpellAbility) d.opts.get(best).ref).getHostCard().getId();
            pendingTargetAlts = tgtAlts.get(best);
            ctl.aiTypes.remove("TARGET");
        }
        if (Reuse.PLAN && Reuse.salt == 0) { Reuse.plan(linePlans, game, me, d, best, srcLog, (System.nanoTime() - spT1) / 1e6, searchEv, s, sc); }
        if (Reuse.NOISE && Reuse.salt == 0 && nz != null) { Reuse.noise(nz, game, me, d, best, s, srcLog, why, cut); }
        linePlans = null;
        lastBest = best; lastS = new ArrayList<>(s); lastSrc = srcLog; searchEv = 0;
        final TabAgent.ScoreHook hook = TabAgent.SCORE_HOOK;
        if (hook != null) { hook.scored(d, s, sc, srcLog); }
        return ans;
    }
    final Map<String, List<Double>> passMemo = new LinkedHashMap<>();
    /** [CACHE 11-27] continuations recorded by the running priority search (null when disabled) */
    Reuse.LinePlans linePlans;
    int lastBest; List<Double> lastS; String lastSrc; long searchEv;
    private static boolean hasStackTargetingOption(Decision d, String[] why, boolean cut) {
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why[i] != null) { continue; }
            final Decision.Opt o = d.opts.get(i);
            if (!(o.ref instanceof SpellAbility sa)) { continue; }
            if (entryCounter(sa) != null) { return true; }
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                final forge.game.ability.ApiType api = s.getApi();
                if (api == forge.game.ability.ApiType.Counter || api == forge.game.ability.ApiType.CopySpellAbility || api == forge.game.ability.ApiType.ChangeTargets) {
                    return true;
                }
                final TargetRestrictions tr = s.getTargetRestrictions();
                if (tr != null && tr.getZone() != null && tr.getZone().contains(ZoneType.Stack)) {
                    return true;
                }
            }
        }
        return false;
    }
    // The counter on a permanent spell can be a separate trigger, outside the spell's effect chain.
    private static SpellAbility entryCounter(SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (!sa.isSpell() || host == null || !host.isPermanent()) { return null; }
        for (var tr : host.getTriggers()) {
            if (tr.getMode() != forge.game.trigger.TriggerType.ChangesZone
                    || !"Battlefield".equals(tr.getParam("Destination"))
                    || !tr.getParamOrDefault("ValidCard", "").contains("Self")) { continue; }
            final SpellAbility effect = tr.getOverridingAbility();
            if (effect != null && effect.getApi() == ApiType.Counter) { return effect; }
        }
        return null;
    }

    // The rollout cannot see future opposing casts. Price the responses we give up
    // by spending the card now, including modes currently lacking a target.
    static int reservedCounters(Player me, SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (!sa.isSpell() || host == null) { return 0; }
        int count = entryCounter(sa) == null ? 0 : 1;
        if (sa.getApi() == ApiType.Charm) {
            for (var mode : sa.getAdditionalAbilityList("Choices")) {
                if (mode.getApi() == ApiType.Counter && choiceAffordable(sa, mode)) { count++; }
            }
        }
        // After a rollout a variant's host may still refer to its simulated zone.
        return count > 0 && me.getCardsIn(ZoneType.Hand).contains(host) && sa.withFlash(host, me) ? count : 0;
    }

    private static SpellAbility findStackCounterPart(SpellAbility sa) {
        if (sa == null) { return null; }
        final List<SpellAbility> roots = sa.getApi() == forge.game.ability.ApiType.Charm && sa.getChosenList() != null && !sa.getChosenList().isEmpty()
                ? new ArrayList<>(sa.getChosenList()) : java.util.Collections.singletonList(sa);
        for (SpellAbility r : roots) {
            for (SpellAbility s = r; s != null; s = s.getSubAbility()) {
                if (s.getApi() == forge.game.ability.ApiType.Counter) { return s; }
                if (s.getApi() == forge.game.ability.ApiType.ChangeZone && String.valueOf(s.getParam("Origin")).contains("Stack")) { return s; }
            }
        }
        final SpellAbility entry = entryCounter(sa);
        // Never bind an activating player on the card's shared trigger template.
        return entry == null ? null : entry.copy(sa.getActivatingPlayer());
    }
    /** Max CMC (capped at 8.0) of any opponent's spell on the stack legally targetable by a counterspell option, else 0.0. */
    static double maxCounterableOppStackCmc(Game game, Player me, SpellAbility sa) {
        if (game == null || me == null || sa == null || game.getStack().isEmpty()) { return 0.0; }
        final SpellAbility counterPart = findStackCounterPart(sa);
        if (counterPart == null) { return 0.0; }
        double best = 0.0;
        try {
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility on = si.getSpellAbility();
                if (on == null || on == sa) { continue; }
                final Player ctrl = si.getActivatingPlayer();
                if (ctrl == null || !me.isOpponentOf(ctrl)) { continue; }
                if (counterPart.usesTargeting() && !counterPart.canTarget(on)) { continue; }
                if (counterPart.getApi() == ApiType.Counter && !on.isCounterableBy(counterPart)) { continue; }
                final Card h = on.getHostCard();
                final double cmc = h != null ? Math.min(8.0, Math.max(1.0, h.getCMC())) : 2.0;
                if (cmc > best) { best = cmc; }
            }
        } catch (RuntimeException e) { return best; }
        return best;
    }
    /** True when a counterspell option can legally target at least one own/teammate spell on the stack and NO opponent spell. */
    static boolean countersOnlyAllyOnStack(Game game, Player me, SpellAbility sa) {
        if (game == null || me == null || sa == null || game.getStack().isEmpty()) { return false; }
        final SpellAbility counterPart = findStackCounterPart(sa);
        if (counterPart == null) { return false; }
        boolean ally = false, opp = false;
        try {
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility on = si.getSpellAbility();
                if (on == null || on == sa) { continue; }
                if (counterPart.usesTargeting() && !counterPart.canTarget(on)) { continue; }
                if (counterPart.getApi() == ApiType.Counter && !on.isCounterableBy(counterPart)) { continue; }
                final Player ctrl = si.getActivatingPlayer();
                if (ctrl == null) { continue; }
                if (me.isOpponentOf(ctrl)) { opp = true; } else { ally = true; }
            }
        } catch (RuntimeException e) { return false; }
        return ally && !opp;
    }
    private static String priorityStateSig(Game game, Player me, Decision d, String[] why, boolean cut, boolean ownMain, boolean isOppEndStep, boolean hasStackOpt) {
        try {
            final PhaseHandler ph = game.getPhaseHandler();
            final Combat cbt = game.getCombat();
            final int nAtk = cbt == null ? 0 : cbt.getAttackers().size();
            final int nBlk = cbt == null ? 0 : cbt.getAllBlockers().size();
            final boolean isMyTurn = ph.getPlayerTurn() == me;
            final String stage = (isMyTurn && game.getStack().isEmpty() && (ph.is(PhaseType.MAIN2) || ph.is(PhaseType.END_OF_TURN)))
                    ? "own_post"
                    : Reuse.tpStage(ph.getPhase(), isMyTurn, nAtk > 0, isOppEndStep);
            final StringBuilder sb = new StringBuilder(128);
            sb.append(ph.getTurn()).append('|').append(ph.getPlayerTurn() == null ? -1 : ph.getPlayerTurn().getId())
              .append('|').append(stage)
              .append('|').append(isOppEndStep ? 1 : 0)
              .append('|').append(game.getStack().size()).append('|').append(nAtk).append(':').append(nBlk)
              .append('|').append(forge.ai.ComputerUtilMana.getAvailableManaEstimate(me));
            for (Player p : game.getPlayers()) {
                boolean hasCre = false;
                int untapLands = 0;
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    if (c.isCreature()) { hasCre = true; }
                    if (c.isLand() && !c.isTapped()) { untapLands++; }
                }
                sb.append('|').append(p.getId()).append(':').append(p.getLife()).append(':').append(hasCre ? 1 : 0).append(':').append(untapLands);
            }
            if (CacheFix.ON) { sb.append(CacheFix.board(game)); }   // [FEAT8] ftab.fix.cache: every player's creatures and planeswalkers
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (c.isLand() || !c.getManaAbilities().isEmpty()) {
                    sb.append('|').append(c.getId()).append(c.isTapped() ? 'T' : 'U');
                }
            }
            for (int i = 0; i < d.opts.size(); i++) {
                if (cut && why[i] != null) { continue; }
                final Decision.Opt o = d.opts.get(i);
                sb.append('|').append(o.k).append(':').append(o.n).append(':').append(o.txt);
            }
            return sb.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }
    static boolean chainUsesTargeting(SpellAbility sa) {
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting()) { return true; }
        }
        return false;
    }
    static boolean canPayWithCastFrom(Player me, Card c, SpellAbility sa) {
        final boolean asCast = c != null && c.getCastFrom() == null && c.getZone() != null && c.getZone().getZoneType() != ZoneType.Stack;
        final SpellAbility oldCastSa = asCast ? c.getCastSA() : null;
        if (asCast) { c.setCastFrom(c.getZone()); c.setCastSA(sa); }
        try {
            if (c != null && c.hasKeyword(Keyword.MULTIKICKER)
                    && (sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost() || sa.getPayCosts().getTotalMana().getCMC() == 0)
                    && forge.ai.ComputerUtilMana.determineLeftoverMana(sa, me, false) < 2) {
                return false;
            }
            return forge.ai.ComputerUtilMana.canPayManaCost(sa, me, 0, false);
        } finally {
            if (asCast) { c.setCastFrom(null); c.setCastSA(oldCastSa); }
        }
    }
    static SpellAbility playableSpellOrLand(Player me, Card c) {
        if (c == null) { return null; }
        if (c.isLand()) {
            final SpellAbility sa = c.getFirstSpellAbility();
            return sa != null && me.canPlayLand(c, false, sa) && sa.canPlay() ? sa : null;
        }
        if (c.isInZone(ZoneType.Command)) {
            for (SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
                sa.setActivatingPlayer(me);
                if (sa.isSpell() && sa.canPlay() && forge.ai.ComputerUtilAbility.isFullyTargetable(sa)
                        && !RlController.ownSideOnly(me, sa) && !RlController.helpDeclines(me, sa)
                        && canPayWithCastFrom(me, c, sa)) {
                    return sa;
                }
            }
            return null;
        }
        final SpellAbility first = c.getFirstSpellAbility();
        if (first != null && first.isSpell() && first.getActivatingPlayer() == null) { first.setActivatingPlayer(me); }
        if (first != null && first.isSpell() && first.canPlay() && forge.ai.ComputerUtilAbility.isFullyTargetable(first)
                && !RlController.ownSideOnly(me, first) && !RlController.helpDeclines(me, first)
                && canPayWithCastFrom(me, c, first)) {
            return first;
        }
        for (SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
            if (sa == first || !sa.isSpell()) { continue; }
            sa.setActivatingPlayer(me);
            if (sa.canPlay() && forge.ai.ComputerUtilAbility.isFullyTargetable(sa)
                    && !RlController.ownSideOnly(me, sa) && !RlController.helpDeclines(me, sa)
                    && canPayWithCastFrom(me, c, sa)) {
                return sa;
            }
        }
        return null;
    }
    private static final ConcurrentHashMap<String, String[]> VC_SPLIT_CACHE = new ConcurrentHashMap<>(256);
    private static String[] splitComma(String s) {
        String[] r = VC_SPLIT_CACHE.get(s);
        if (r == null) { r = s.split(","); VC_SPLIT_CACHE.put(s, r); }
        return r;
    }
    static double triggerSynergy(Game g, Player me, Card c, SpellAbility sa) {
        if (g == null || me == null || c == null || c.isLand()) { return 0.0; }
        try {
            int myCasts = 0;
            for (SpellAbility s0 : g.getStack().getSpellsCastThisTurn()) {
                if (s0.getActivatingPlayer() == me) { myCasts++; }
            }
            int availMana = -1;
            double bonus = 0.0;
            final boolean hasTarget = sa != null && chainUsesTargeting(sa);
            for (Card perm : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger tr : perm.getTriggers()) {
                    final forge.game.trigger.TriggerType mode = tr.getMode();
                    if (mode != forge.game.trigger.TriggerType.SpellCast && mode != forge.game.trigger.TriggerType.SpellAbilityCast && mode != forge.game.trigger.TriggerType.SpellCastOrCopy && mode != forge.game.trigger.TriggerType.ManaExpend) { continue; }
                    final String vap = tr.getParam("ValidActivatingPlayer");
                    if (vap != null && vap.contains("Opponent")) { continue; }
                    final String vc = tr.getParam("ValidCard");
                    if (vc != null && !c.isValid(splitComma(vc), me, perm, null)) { continue; }
                    final SpellAbility over = tr.getOverridingAbility();
                    final String exec = over != null
                            ? (over.getApi() + "|" + over.getParamOrDefault("ConditionPresent", "") + "|" + (over.getPayCosts() != null ? over.getPayCosts() : ""))
                            : (tr.hasParam("Execute") ? String.valueOf(perm.getSVar(tr.getParam("Execute"))) : "");
                    final boolean isCopy = exec.contains("CopySpellAbility");
                    final boolean wantsTarget = isCopy && (exec.contains("IsTargeting") || exec.contains("Targeted"));
                    final String attc = tr.getParam("ActivatorThisTurnCast");
                    if ("EQ2".equals(attc)) {
                        if (myCasts == 1) {
                            bonus += wantsTarget ? (hasTarget ? 0.45 : 0.22) : 0.30;
                        } else if (myCasts == 0) {
                            if (availMana < 0) { availMana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); }
                            for (Card c2 : me.getCardsIn(ZoneType.Hand)) {
                                if (c2 == c || c2.isLand() || c.getCMC() + c2.getCMC() > availMana) { continue; }
                                final SpellAbility sa2 = c2.getFirstSpellAbility();
                                if (sa2 == null) { continue; }
                                final boolean c2Target = chainUsesTargeting(sa2);
                                if (wantsTarget && c2Target && !hasTarget) { bonus += 0.25; break; }
                                if (wantsTarget && c2Target && c.getCMC() <= c2.getCMC()) { bonus += 0.15; break; }
                                bonus += 0.10; break;
                            }
                        }
                    } else if (attc == null || ("EQ1".equals(attc) && myCasts == 0) || ("GE2".equals(attc) && myCasts >= 1)) {
                        if (isCopy) {
                            if (availMana < 0) { availMana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); }
                            bonus += availMana >= c.getCMC() + 2 ? 0.40 : 0.18;
                        } else {
                            bonus += 0.18;
                        }
                    }
                }
            }
            if (c.isPermanent()) {
                for (forge.game.trigger.Trigger tr : c.getTriggers()) {
                    final forge.game.trigger.TriggerType mode = tr.getMode();
                    if (mode != forge.game.trigger.TriggerType.SpellCast && mode != forge.game.trigger.TriggerType.SpellAbilityCast && mode != forge.game.trigger.TriggerType.SpellCastOrCopy && mode != forge.game.trigger.TriggerType.ManaExpend) { continue; }
                    final String vap = tr.getParam("ValidActivatingPlayer");
                    if (vap != null && vap.contains("Opponent")) { continue; }
                    final String vc = tr.getParam("ValidCard");
                    if (availMana < 0) { availMana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); }
                    for (Card c2 : me.getCardsIn(ZoneType.Hand)) {
                        if (c2 == c || c2.isLand()) { continue; }
                        if (vc != null && !c2.isValid(splitComma(vc), me, c, null)) { continue; }
                        bonus += (c.getCMC() + c2.getCMC() <= availMana) ? 0.35 : 0.18;
                        break;
                    }
                }
            }
            return Math.min(0.60, bonus);
        } catch (RuntimeException e) {
            return 0.0;
        }
    }
    static boolean hasLandfallTrigger(Card c) {
        if (c == null || c.isLand()) { return false; }
        try {
            final int id = Act2.tab().row(Act2Live.name(c));
            if (id > 0 && Act2.tab().is(id, Act2.F_LFALL)) { return true; }
            for (forge.game.trigger.Trigger tr : c.getTriggers()) {
                if (tr.getMode() != forge.game.trigger.TriggerType.ChangesZone) { continue; }
                if (!"Battlefield".equals(tr.getParam("Destination"))) { continue; }
                final String vc = String.valueOf(tr.getParam("ValidCard"));
                if (vc.contains("Land") && !vc.contains("Opponent")) { return true; }
            }
        } catch (RuntimeException e) { /* ignore */ }
        return false;
    }
    static boolean hasCastableLandfall(Decision d, String[] why, boolean cut) {
        if (d == null) { return false; }
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why != null && why[i] != null) { continue; }
            final Decision.Opt o = d.opts.get(i);
            if ("cast".equals(o.k) && o.ref instanceof SpellAbility) {
                final Card h = ((SpellAbility) o.ref).getHostCard();
                if (h != null && h.isPermanent() && hasLandfallTrigger(h)) { return true; }
            }
        }
        return false;
    }
    /** True when me controls a permanent that rewards acting on each opponent's turn (opp-turn SpellCast trigger or untap-each-turn engine). */
    static boolean hasOppTurnPayoff(Player me) {
        if (me == null) { return false; }
        try {
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                for (forge.game.trigger.Trigger tr : c.getTriggers()) {
                    if (tr.getMode() == forge.game.trigger.TriggerType.SpellCast) { return true; }
                    if (tr.getMode() == forge.game.trigger.TriggerType.Phase) {
                        final String ph = tr.getParam("Phase");
                        if (ph != null && (ph.contains("Untap") || ph.contains("End of Turn"))) {
                            final SpellAbility exec = tr.getOverridingAbility();
                            if (exec != null && (exec.getApi() == ApiType.Untap || exec.getApi() == ApiType.UntapAll)) { return true; }
                        }
                    }
                }
                for (forge.game.staticability.StaticAbility st : c.getStaticAbilities()) {
                    final String mode = String.valueOf(st.getParam("Mode"));
                    if ("UntapOtherPlayer".equals(mode)) { return true; }
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }
    /** Counts combat-damage-to-player triggers (plus imprinted spell-carrier loads like Massimo) on an attacker. */
    static int countCombatDamageTriggers(Card a) {
        if (a == null) { return 0; }
        int cnt = 0;
        try {
            for (forge.game.trigger.Trigger t : a.getTriggers()) {
                if (t.getMode() != forge.game.trigger.TriggerType.DamageDone) { continue; }
                final String vs = String.valueOf(t.getParam("ValidSource"));
                final String vt = String.valueOf(t.getParam("ValidTarget"));
                if (vs.contains("Card.Self") || vs.contains("Creature")) {
                    if (vt.equals("null") || vt.contains("Player") || vt.contains("Opponent")) {
                        cnt++;
                    }
                }
            }
            if (!a.getImprintedCards().isEmpty()) { cnt++; }
        } catch (RuntimeException ignored) { }
        return Math.min(3, cnt);
    }

    /**
     * Nonlinear danger-zone damage + unblocked combat-damage-trigger penalty for a block plan.
     * General (zero hardcoded card names): values preventing big hits at mid/low life and stopping
     * combat-damage triggers (spell carriers, draw/treasure engines) without forcing chumps at high life.
     */
    static double blockThreatDelta(Player me, List<Card> attackers, Map<Integer, Card> decl, Map<Integer, Card> byId) {
        if (me == null || attackers == null || attackers.isEmpty()) { return 0.0; }
        final int life0 = me.getLife();
        if (life0 <= 0) { return 0.0; }
        int totalDmg = 0;
        double trigPen = 0.0;
        int incoming = 0, chumps = 0;
        final boolean costBlocks = DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_chump_block");
        for (Card a : attackers) {
            final int rawPow = Math.max(0, a.getNetCombatDamage());
            if (rawPow <= 0) { continue; }
            final int mult = a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1;
            incoming += rawPow * mult;
            final List<Card> assigned = costBlocks ? new ArrayList<>() : null;
            int blkCnt = 0, blkTou = 0;
            if (decl != null && !decl.isEmpty()) {
                for (Map.Entry<Integer, Card> e : decl.entrySet()) {
                    if (e.getValue() == a) {
                        blkCnt++;
                        final Card b = byId != null ? byId.get(e.getKey()) : null;
                        if (b != null) {
                            if (costBlocks) { assigned.add(b); }
                            blkTou += Math.max(0, b.getNetToughness());
                        }
                    }
                }
            }
            if (costBlocks && !assigned.isEmpty()) {
                final Combat combat = me.getGame().getCombat();
                // Never add hypothetical blockers to the live combat. Larger groups
                // are left to the actual rollout.
                if (assigned.size() == 1) {
                    final Card b = assigned.get(0);
                    if (!OurAi.eKills(me, a, b, combat) && !OurAi.eLives(me, a, b, combat)) { chumps++; }
                } else if (assigned.size() == 2) {
                    final Combat probe = new Combat(combat.getAttackingPlayer());
                    probe.addAttacker(a, combat.getDefenderByAttacker(a));
                    if (!OurAi.gangKills(me, a, assigned.get(0), assigned.get(1), probe)
                            && OurAi.gangLoss(me, a, assigned, probe) > 0) { chumps++; }
                }
            }
            final int dmgThrough;
            if (blkCnt == 0) {
                dmgThrough = rawPow * mult;
            } else if (a.hasKeyword(Keyword.TRAMPLE)) {
                dmgThrough = Math.max(0, rawPow * mult - blkTou);
            } else {
                dmgThrough = 0;
            }
            if (dmgThrough > 0) {
                totalDmg += dmgThrough;
                final int trigs = countCombatDamageTriggers(a);
                if (trigs > 0) {
                    trigPen -= 0.22 * trigs;
                }
            }
        }
        double lifePen = 0.0;
        final int lifeAfter = Math.max(0, life0 - totalDmg);
        if (totalDmg >= 4 && lifeAfter < 20) {
            lifePen = -0.45 * Math.log((life0 + 2.0) / (Math.max(1, lifeAfter) + 2.0));
        }
        // Price an unreciprocated loss in proportion to the life cushion without blocking.
        // Leave lethal damage and trades to the simulated line.
        final double loss = chumps * Math.max(0, life0 - incoming) / (double) Math.max(1, life0 - totalDmg);
        return trigPen + lifePen + (loss > 0 ? DeltaRanker.ACTIVE.optDelta("opt_chump_block", loss) : 0.0);
    }

    static boolean selfSacLandCost(SpellAbility sa, int availableLife) {
        if (sa == null || !sa.isActivatedAbility() || sa.getHostCard() == null || !sa.getHostCard().isLand()) { return false; }
        final forge.game.cost.Cost pc = sa.getPayCosts();
        if (pc == null || pc.hasManaCost()) { return false; }
        boolean selfSac = false;
        int life = 0;
        for (forge.game.cost.CostPart part : pc.getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice && part.payCostFromSource()) { selfSac = true; }
            else if (part instanceof forge.game.cost.CostPayLife) { life += part.getAbilityAmount(sa); }
            else if (!(part instanceof forge.game.cost.CostTap)) { return false; }
        }
        return selfSac && life < availableLife;
    }

    static boolean isSelfSacLandFetch(SpellAbility sa, Player me) {
        try {
            if (!selfSacLandCost(sa, me.getLife())) { return false; }
            final Card h = sa.getHostCard();
            for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                if (x.getApi() == ApiType.ChangeZone && "Library".equals(x.getParam("Origin"))
                        && "Battlefield".equals(x.getParam("Destination"))) {
                    // Forge uses "Forest,Island" for Misty Rainforest. Check membership only, never library order.
                    final String[] selectors = x.getParamOrDefault("ChangeType", "").split(",", -1);
                    for (String type : selectors) {
                        if (!type.equals("Land") && !type.startsWith("Land.") && !forge.card.CardType.isABasicLandType(type)) {
                            return false;
                        }
                    }
                    for (Card c : me.getCardsIn(ZoneType.Library)) {
                        if (c.isValid(selectors, me, h, x)) { return true; }
                    }
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Highest-threat living opponent in 4P FFA (by board power + nonland permanents + life) so attack lists always include the leader. */
    static Player ffaThreatLeader(Player me, Combat combat) {
        if (me == null || combat == null) { return null; }
        Player leader = null;
        double bestThreat = Double.NEGATIVE_INFINITY;
        for (GameEntity ge : combat.getDefenders()) {
            if (!(ge instanceof Player)) { continue; }
            final Player q = (Player) ge;
            if (q == me || q.hasLost() || q.getLife() <= 0) { continue; }
            int pow = 0, nonlands = 0;
            for (Card c : q.getCardsIn(ZoneType.Battlefield)) {
                if (c.isLand()) { continue; }
                nonlands++;
                if (c.isCreature()) { pow += Math.max(0, c.getNetPower()); }
            }
            final double score = pow + 2.0 * nonlands + 0.25 * q.getLife();
            if (leader == null || score > bestThreat) {
                bestThreat = score;
                leader = q;
            }
        }
        return leader;
    }

    /** True for untargeted pure value/development plays (flash permanents, draw/scry/dig/token/fetch) that are strictly better on isOppEndStep. */
    static boolean isPreTurnEotDeferrable(SpellAbility so) {
        if (so == null || so.usesTargeting()) { return false; }
        if (so.isActivatedAbility() && (so.getPayCosts() == null || !so.getPayCosts().hasManaCost())) { return false; }
        try {
            final Card h = so.getHostCard();
            if (h != null && so.isSpell() && h.isPermanent()) { return true; }
            boolean sawAny = false;
            for (SpellAbility x = so; x != null; x = x.getSubAbility()) {
                sawAny = true;
                final ApiType a = x.getApi();
                if (a == ApiType.Draw || a == ApiType.Scry || a == ApiType.Surveil
                        || a == ApiType.Dig || a == ApiType.DigMultiple || a == ApiType.DigUntil
                        || a == ApiType.Token || a == ApiType.GainLife || a == ApiType.PutCounter
                        || (a == ApiType.ChangeZone && "Library".equals(x.getParam("Origin")))) {
                    continue;
                }
                return false;
            }
            return sawAny;
        } catch (RuntimeException ignored) {
            return false;
        }
    }
    SpellAbility planOne(Player me) {
        if (act2 != null) { return planOne2(me); }
        return null;
    }
    static double landFixBonus(Player me, Card land) {
        if (me == null || land == null || !land.isLand()) { return 0.0; }
        final int[] supply = new int[5], need = new int[5];
        OurAi.colorSupplyAndNeed(me, supply, need);
        final int mask = OurAi.landColorMask(land);
        double b = 0.0;
        for (int i = 0; i < 5; i++) {
            if ((mask & (1 << i)) == 0 || need[i] <= 0) { continue; }
            if (supply[i] == 0) { b += 0.08; }
            else if (supply[i] == 1 && need[i] > 2) { b += 0.03; }
        }
        return Math.min(0.12, b);
    }

    /** [SPEED 11-26] -Dplay.fastplan=false: planOne2 always scores the position, even when no card of the hand can be played */
    static final boolean FAST_PLAN = BotConfig.CURRENT.fastPlan();
    static final java.util.concurrent.atomic.AtomicLongArray PLAN_CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    SpellAbility planOne2(Player me) {
        final Game g = me.getGame();
        final List<Card> hand = new ArrayList<>(me.getCardsIn(ZoneType.Hand));
        try {
            for (Card c0 : me.getCommanders()) {
                final Card c = g.getCardState(c0);
                if (c != null && c.isInZone(ZoneType.Command) && !hand.contains(c)) { hand.add(c); }
            }
        } catch (RuntimeException e) { /* hand only */ }
        hand.sort(java.util.Comparator.comparingInt(Card::getId));
        // [SPEED 11-26] the step model only ranks cards of the hand that can be played now: when none can (every land and
        // spell is unplayable), its answer is the permanents' fallback below whatever the scores, so the position (features
        // + about 2000 trees per row) is not scored at all. Same answer: the playability asked here is reused below.
        final Map<Card, SpellAbility> playable = FAST_PLAN ? new IdentityHashMap<>() : null;
        if (FAST_PLAN) {
            boolean any = false;
            for (Card c : hand) {
                final SpellAbility sa = playableSpellOrLand(me, c);
                playable.put(c, sa);
                any |= sa != null;
            }
            PLAN_CNT.incrementAndGet(any ? 0 : 1);
            if (!any) { return planOne2Perms(me, g); }
        }
        final boolean myMain1 = g.getPhaseHandler().getPlayerTurn() == me && g.getPhaseHandler().is(PhaseType.MAIN1);
        final int udIdx = g.getPhaseHandler().getPlayerTurn() != me ? act2.ix("u_dk") : -1;
        final Act2Live.Pos q;
        if (udIdx >= 0) {
            Act2.SKIP_SCORE.set(Boolean.TRUE);
            try { q = Act3Live.pos(act2, g, me, 0, mem2, false); } finally { Act2.SKIP_SCORE.remove(); }
            if (q != null && q.rows != null) {
                for (int r = 0; r < q.rows.n(); r++) { q.rows.x[r][udIdx] = 2f; }
                act2.trees.probBatch(q.rows.x, q.rows.p);
            }
        } else {
            q = Act3Live.pos(act2, g, me, 0, mem2, myMain1);
        }
        if (q.landStep) {
            Card bl = null;
            double bp = -1;
            for (Card c : hand) {
                if (!c.isLand() || c.getFirstSpellAbility() == null || !me.canPlayLand(c, false, c.getFirstSpellAbility())) { continue; }
                final double p = q.p(Act2.LAND, c) + landFixBonus(me, c);
                if (p > bp) { bp = p; bl = c; }
            }
            if (bl != null && (q.rows.pass() < 0.5 || !isKarooText(bl))) {
                final SpellAbility sa = bl.getFirstSpellAbility();
                if (sa.canPlay()) { return sa; }
            }
            q.st.ldone = true;
            q.rows = Act3Live.rows(act2, q);
        } else if (g.getPhaseHandler().getPlayerTurn() == me
                && (g.getPhaseHandler().is(PhaseType.MAIN1) || g.getPhaseHandler().is(PhaseType.MAIN2))
                && me.getLandsPlayedThisTurn() < me.getMaxLandPlays()) {
            // Even after casting a spell before playing a land (e.g. Landfall permanent or cantrip),
            // never forfeit the free land drop in the rollout.
            Card bl = null;
            double bp = -1e9;
            for (Card c : hand) {
                if (!c.isLand() || c.getFirstSpellAbility() == null || !me.canPlayLand(c, false, c.getFirstSpellAbility())) { continue; }
                double sc = landFixBonus(me, c) + (isKarooText(c) ? -0.5 : 0.0) + (Speed.mayEnterTapped(c) ? -0.05 : 0.05);
                if (sc > bp) { bp = sc; bl = c; }
            }
            if (bl != null) {
                final SpellAbility sa = bl.getFirstSpellAbility();
                if (sa.canPlay()) { return sa; }
            }
        }
        final double stop = q.rows.stopCast(act2);
        final double stopLand = q.rows.pass();
        final boolean oppEot = g.getPhaseHandler().getPlayerTurn() != me && g.getPhaseHandler().is(PhaseType.END_OF_TURN);
        final List<Object[]> cs = new ArrayList<>();
        final List<Object[]> eotFallback = oppEot ? new ArrayList<>() : null;
        for (Card c : hand) {
            if (c.getId() == skipInLine) { continue; }
            final boolean land = c.isLand();
            final SpellAbility sa = playable != null ? playable.get(c) : playableSpellOrLand(me, c);
            if (sa == null) { continue; }
            final double p = land ? (q.canLand && !q.st.ldone ? q.p(Act2.LAND, c) + landFixBonus(me, c) : -1) : q.p(Act2.CAST, c);
            if (p > (land ? stopLand : stop)) {
                cs.add(new Object[]{p, sa});
            } else if (oppEot && !land && isPreTurnEotDeferrable(sa)) {
                // On preTurnEot, don't leave pure proactive flash/draw spells uncast right before untapping.
                eotFallback.add(new Object[]{p + 0.01 * c.getCMC(), sa});
            }
        }
        cs.sort((u, w) -> Double.compare((Double) w[0], (Double) u[0]));
        if (!cs.isEmpty()) {
            return (SpellAbility) cs.get(0)[1];
        }
        if (eotFallback != null && !eotFallback.isEmpty()) {
            eotFallback.sort((u, w) -> Double.compare((Double) w[0], (Double) u[0]));
            return (SpellAbility) eotFallback.get(0)[1];
        }
        return planOne2Perms(me, g);
    }
    /** planOne2's last resort: a tap ability of a permanent of mine (no step-model score involved) */
    SpellAbility planOne2Perms(Player me, Game g) {
        final boolean isMain2 = g.getPhaseHandler().is(PhaseType.MAIN2)
                || (g.getPhaseHandler().getPlayerTurn() != me && g.getPhaseHandler().is(PhaseType.END_OF_TURN));
        for (Card perm : me.getCardsIn(ZoneType.Battlefield)) {
            if (perm.getId() == skipInLine) { continue; }
            for (SpellAbility sa : perm.getSpellAbilities()) {
                final boolean pw = sa.isPwAbility();
                if (!pw) {
                    if (!isMain2 && perm.isCreature()) { continue; }
                    if (!sa.isActivatedAbility() || sa.isManaAbility() || sa.getPayCosts() == null || !sa.getPayCosts().hasTapCost()
                            || sa.getPayCosts().hasSpecificCostType(forge.game.cost.CostSacrifice.class)
                            || sa.getPayCosts().hasSpecificCostType(forge.game.cost.CostPayLife.class)
                            || sa.getPayCosts().hasSpecificCostType(forge.game.cost.CostDiscard.class)) { continue; }
                    final ApiType api = sa.getApi();
                    if (api != ApiType.Draw && api != ApiType.Token && api != ApiType.PutCounter && api != ApiType.PutCounterAll
                            && api != ApiType.CopySpellAbility && api != ApiType.DelayedTrigger && api != ApiType.DealDamage
                            && api != ApiType.Destroy && api != ApiType.GainLife && api != ApiType.Effect
                            && api != ApiType.Pump && api != ApiType.PumpAll && api != ApiType.CopyPermanent) { continue; }
                }
                sa.setActivatingPlayer(me);
                if (sa.canPlay() && forge.ai.ComputerUtilAbility.isFullyTargetable(sa)
                        && !RlController.ownSideOnly(me, sa) && !RlController.helpDeclines(me, sa)
                        && forge.ai.ComputerUtilCost.canPayCost(sa, me, false)) {
                    return sa;
                }
            }
        }
        return null;
    }
    boolean planAttack2(Player me, Combat combat) {
        final Act2Live.Pos q = Act3Live.pos(act2, me.getGame(), me, 0, mem2, true);
        final List<Card> poss = new ArrayList<>(CombatUtil.getPossibleAttackers(me));
        final Set<Card> used = new HashSet<>();
        int n = 0;
        for (int it = 0; it < 40; it++) {
            Card bc = null;
            GameEntity bd = null;
            double bp = q.rows.pass();
            for (Card c : poss) {
                if (used.contains(c)) { continue; }
                final double p = q.p(Act2.ATTACK, c) - attM;
                if (!(p > bp)) { continue; }
                GameEntity def = null;
                if (podOn(me.getGame())) {
                    def = Pod.defender(me, combat, c, poss);
                } else {
                    for (GameEntity ge : combat.getDefenders()) {
                        if (ge instanceof Player && CombatUtil.canAttack(c, ge) && (def == null || ((Player) ge).getLife() < ((Player) def).getLife())) { def = ge; }
                    }
                }
                if (def == null) { continue; }
                bp = p; bc = c; bd = def;
            }
            if (bc == null) { break; }
            combat.addAttacker(bc, bd);
            used.add(bc);
            n++;
            q.st.atts.add(q.attId(bc));
            q.st.phase = 1;
            q.rows = Act3Live.rows(act2, q);
        }
        if (n > 0 && !CombatUtil.validateAttackers(combat)) {
            combat.clearAttackers();
            return false;
        }
        return true;
    }
    volatile int skipInLine = -1;
    boolean planAttack(Player me, Combat combat) {
        if (act2 != null) { return planAttack2(me, combat); }
        return false;
    }
    private static int indexOfRef(Decision d, Object ref) {
        for (int i = 1; i < d.opts.size(); i++) {
            if (d.opts.get(i).ref == ref) { return i; }
        }
        return -1;
    }
    private GameMemento capture(Game game, RlController ctl, String type) {
        if (!linesBroken[0]) {
            try {
                return GameMemento.capture(game);
            } catch (Throwable e) {
                noteError(e);
                linesBroken[0] = true;
            }
        }
        return null;
    }
    private static Next.Answer per(Next.Answer plan, int index, boolean made, String none) {
        final Next.Answer a = new Next.Answer();
        if (plan != null) {
            a.kind = plan.kind; a.what = plan.what; a.score = plan.score; a.by = plan.by; a.position = plan.position;
            a.alts.addAll(plan.alts);
        } else {
            a.kind = none;
            a.by = "none (no safe line left in this game)";
        }
        a.index = index;
        a.first = made;
        return a;
    }
    Next.Answer atkAns, blkAns;
    List<Next.Alt> planAlts = new ArrayList<>();
    Next.Answer nextAttack(Player me, Game game, Decision d, RlController ctl) {
        final Combat combat = game.getCombat();
        boolean made = false;
        if (combat != atkCombat) {
            atkCombat = combat;
            made = true;
            planAlts = new ArrayList<>();
            eot.muted = true;
            try {
                atkPlan = (linesBroken[0] || ctl.trialBroken) ? null : planAttack(me, game, ctl, combat);
                if (atkPlan == null) { atkPlan = ruleAttack(me, combat); }
            } finally {
                eot.muted = false;
            }
            atkAns = null;
            if (atkPlan != null) {
                atkAns = new Next.Answer();
                atkAns.what = atkLabel(atkPlan, me, game);
                atkAns.kind = atkPlan.isEmpty() ? "NO ATTACK" : "ATTACK";
                atkAns.alts.addAll(planAlts);
                for (Next.Alt x : planAlts) {
                    if (x.what.equals(atkAns.what) && x.kind.equals(atkAns.kind)) { atkAns.score = x.score; }
                }
            }
        }
        int idx = 0;
        if (atkPlan != null && d.subj != null) {
            final GameEntity def = atkPlan.get(Integer.parseInt(d.subj));
            if (def != null) {
                final int i = indexOfRef(d, def);
                idx = i > 0 ? i : d.opts.size() > 1 ? 1 : 0;
            }
        }
        return per(atkAns, idx, made, "NO ATTACK");
    }
    static String atkLabel(Map<Integer, GameEntity> decl, Player me, Game game) {
        final List<Card> cs = new ArrayList<>();
        for (Card c : me.getCreaturesInPlay()) {
            if (decl.containsKey(c.getId())) { cs.add(c); }
        }
        cs.sort(java.util.Comparator.comparingInt(Card::getId));
        final boolean pod = game.getRegisteredPlayers().size() > 2;
        final StringBuilder sb = new StringBuilder();
        for (Card c : cs) {
            sb.append(sb.length() == 0 ? "" : ", ").append(nameOf(c));
            final GameEntity dg = decl.get(c.getId());
            if (pod || dg instanceof Card) { sb.append(" -> ").append(dg instanceof Player ? ((Player) dg).getName() : dg instanceof Card ? nameOf((Card) dg) : String.valueOf(dg)); }
        }
        return sb.toString();
    }
    static String blkLabel(Map<Integer, Card> decl, Player me) {
        final List<Card> cs = new ArrayList<>();
        for (Card c : me.getCreaturesInPlay()) {
            if (decl.containsKey(c.getId())) { cs.add(c); }
        }
        cs.sort(java.util.Comparator.comparingInt(Card::getId));
        final StringBuilder sb = new StringBuilder();
        for (Card c : cs) { sb.append(sb.length() == 0 ? "" : "; ").append(nameOf(c)).append(" blocks ").append(nameOf(decl.get(c.getId()))); }
        return sb.toString();
    }
    Map<Integer, GameEntity> planAttack(Player me, Game game, RlController ctl, Combat combat) {
        if (CombatUtil.getPossibleAttackers(me).isEmpty()) { return new LinkedHashMap<>(); }
        final boolean ff = fastC && fair && !linesBroken[0];
        final GameMemento real = ff ? null : capture(game, ctl, "ATTACK");
        if (real == null && !ff) { return null; }
        Lines.ACT.set(oppAct ? this : null);
        final GameMemento m = ff ? fairFast(game, me, ctl) : fairBegin(game, me, ctl, real);
        try {
            return m == null ? null : planAttack0(me, game, ctl, combat, m);
        } finally {
            fairEnd(game);
            Lines.ACT.remove();
        }
    }
    Map<Integer, GameEntity> planAttack0(Player me, Game game, RlController ctl, Combat combat, GameMemento m) {
        final Set<Integer> known = visible(game, me);
        final int mulls = ctl.mulls;
        curEnds = Math.min(ends(game, me), Math.max(2, game.getPlayers().size()));
        final java.util.function.Supplier<Double> eval = () -> {
            if (curEnds >= 2 && !game.isGameOver()) { return restOfTurn(game, me, mulls, known); }
            if (DeltaRanker.ACTIVE == null) { return scoreCleanup(game, me, mulls, known); }
            DeltaRanker.LAST_ME_VEC.remove();
            final double v = scoreCleanup(game, me, mulls, known);
            if (game.isGameOver()) { return v >= 0.5 ? 100.0 + v : -100.0 + v; }
            if (me.hasLost()) { return -50.0 + v; }
            final float[] fMe = DeltaRanker.LAST_ME_VEC.get();
            return fMe != null ? DeltaRanker.ACTIVE.score(v, v, fMe) : v;
        };
        final List<Card> poss = new ArrayList<>(CombatUtil.getPossibleAttackers(me));
        poss.sort(java.util.Comparator.comparingInt(Card::getId));
        final Map<Integer, Card> byId = new java.util.HashMap<>();
        final Map<Card, GameEntity> defOf = new LinkedHashMap<>();
        for (Card c : poss) {
            byId.put(c.getId(), c);
            GameEntity best = null;
            if (podOn(game)) {
                best = Pod.defender(me, combat, c, poss);
            } else {
                for (GameEntity ge : combat.getDefenders()) {
                    if (!(ge instanceof Player) || !CombatUtil.canAttack(c, ge) || ((Player) ge).getLife() <= 0) { continue; }
                    if (best == null || ((Player) ge).getLife() < ((Player) best).getLife()) { best = ge; }
                }
            }
            if (best != null) { defOf.put(c, best); }
        }
        final Map<Integer, GameEntity> ai = new LinkedHashMap<>();
        // [VALUE] decision log: every candidate line of this plan (labels, values, value side)
        Lines.clearGo();
        if (Reuse.SHARE) { Reuse.shareReset(); Reuse.begin(); }
        final Double vAi = Lines.attack(game, me, ctl, m, 0, null, ai, eval, linesBroken);
        if (Reuse.SHARE && vAi != null) { Reuse.shareRecord(vAi); }
        final Map<Card, GameEntity> aiCards = new LinkedHashMap<>();
        for (Map.Entry<Integer, GameEntity> e : ai.entrySet()) {
            if (byId.containsKey(e.getKey())) { aiCards.put(byId.get(e.getKey()), e.getValue()); }
        }
        final List<Map<Card, GameEntity>> cands = new ArrayList<>();
        cands.add(new LinkedHashMap<>());
        cands.add(new LinkedHashMap<>(defOf));
        // Positive-power all-in: excludes 0-power creatures without attack triggers (e.g. Verduran Enchantress 0/2)
        final Map<Card, GameEntity> posDef = new LinkedHashMap<>();
        final Map<Card, GameEntity> mustOnly = new LinkedHashMap<>();
        for (Map.Entry<Card, GameEntity> e : defOf.entrySet()) {
            final Card c = e.getKey();
            boolean hasAtkTrig = false;
            try {
                for (forge.game.trigger.Trigger t : c.getTriggers()) {
                    if (t.getMode() == forge.game.trigger.TriggerType.Attacks) { hasAtkTrig = true; break; }
                }
            } catch (RuntimeException ignored) { }
            if (c.getNetCombatDamage() > 0 || hasAtkTrig) { posDef.put(c, e.getValue()); }
            try {
                boolean must = c.isGoaded();
                if (!must) {
                    for (forge.game.keyword.KeywordInterface ki : c.getKeywords()) {
                        if (String.valueOf(ki.getOriginal()).contains("attacks each")) { must = true; break; }
                    }
                }
                if (must) { mustOnly.put(c, e.getValue()); }
            } catch (RuntimeException ignored) { }
        }
        if (!posDef.isEmpty() && posDef.size() < defOf.size()) { cands.add(posDef); }
        if (!mustOnly.isEmpty() && mustOnly.size() < defOf.size()) { cands.add(mustOnly); }
        final Set<String> seenAtkTok = new HashSet<>();
        for (Card c : poss) {
            if (c.isToken() && c.getAttachedCards().isEmpty() && c.getCounters().isEmpty()) {
                final String tk = c.getName() + "|" + c.getNetPower() + "/" + c.getNetToughness() + "|" + aiCards.containsKey(c) + "|" + defOf.get(c);
                if (!seenAtkTok.add(tk)) { continue; }
            }
            final Map<Card, GameEntity> v = new LinkedHashMap<>(aiCards);
            if (v.remove(c) == null) {
                if (!defOf.containsKey(c) || !posDef.containsKey(c)) { continue; }
                v.put(c, defOf.get(c));
            } else if (c.hasKeyword(Keyword.VIGILANCE) && c.getNetCombatDamage() > 0 && aiCards.get(c) instanceof Player) {
                final Player defP = (Player) aiCards.get(c);
                boolean anyBlk = false;
                for (Card b : defP.getCreaturesInPlay()) {
                    if (!b.isTapped() && CombatUtil.canBlock(b) && CombatUtil.canBlock(c, b)) { anyBlk = true; break; }
                }
                if (!anyBlk) { continue; }
            }
            cands.add(v);
        }
        final Set<Map<Card, GameEntity>> lethalCands = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());   // [FEAT8] ftab.fix.lethal3
        final List<GameEntity> lethalDefs = new ArrayList<>(combat.getDefenders());
        lethalDefs.sort(java.util.Comparator.comparingInt((GameEntity g0) -> g0 instanceof Player ? ((Player) g0).getLife() : Integer.MAX_VALUE));
        for (GameEntity ge : lethalDefs) {
            if (!(ge instanceof Player) || !Pod.isOpp(me, (Player) ge) || ((Player) ge).hasLost() || ((Player) ge).getLife() <= 0
                    || !((Player) ge).canLoseLife() || ((Player) ge).cantLose()) { continue; }
            final Player q = (Player) ge;
            final Map<Card, GameEntity> v = new LinkedHashMap<>();
            int pow = 0;
            for (Card c : poss) {
                if (!CombatUtil.canAttack(c, q) || c.isGoadedBy(q)) { continue; }
                v.put(c, q);
                pow += Math.max(0, c.getNetCombatDamage()) * (c.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
            }
            if (!v.isEmpty() && pow >= q.getLife()) {
                cands.add(0, v);
                if (Lethal.L3) {   // [FEAT8] ftab.fix.lethal3: the all-in plan is never dropped as a same-attackers duplicate; the smallest lethal plan too
                    lethalCands.add(v);
                    final Map<Card, GameEntity> sm = Lethal.smallest(q, v);
                    if (sm != null) { cands.add(1, sm); lethalCands.add(sm); Lethal.L3_CNT.incrementAndGet(0); }
                }
            }
        }
        final Set<Map<Card, GameEntity>> openCands = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (GameEntity ge : combat.getDefenders()) {
            if (!(ge instanceof Player) || !Pod.isOpp(me, (Player) ge) || ((Player) ge).hasLost()) { continue; }
            final Player q = (Player) ge;
            if (q.getLife() <= 0) { continue; }
            boolean blk0 = false;
            for (Card b : q.getCreaturesInPlay()) { blk0 |= !b.isTapped() && CombatUtil.canBlock(b); }
            if (blk0) { continue; }
            final Map<Card, GameEntity> v = new LinkedHashMap<>();
            int mana = -1;
            for (Card c : poss) {
                if (!CombatUtil.canAttack(c, q) || c.isGoadedBy(q)) { continue; }
                final forge.game.cost.Cost ac = CombatUtil.getAttackCost(game, c, q);
                if (ac == null) { v.put(c, q); continue; }
                if (!ac.isOnlyManaCost()) { continue; }
                if (mana < 0) { try { mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(me); } catch (RuntimeException e) { mana = 0; } }
                final int cm = ac.getTotalMana().getCMC();
                if (cm <= mana) { mana -= cm; v.put(c, q); }
            }
            if (!v.isEmpty()) { cands.add(Math.min(1, cands.size()), v); openCands.add(v); }
        }
        // In 4P FFA, always offer attacking the board-threat leader (not just the lowest-life bystander) and exempt it from same-attackers dedup.
        if (!podOn(game) && game.getPlayers().size() > 2) {
            final Player leader = ffaThreatLeader(me, combat);
            if (leader != null) {
                final Map<Card, GameEntity> allLeader = new LinkedHashMap<>();
                final Map<Card, GameEntity> posLeader = new LinkedHashMap<>();
                for (Card c : poss) {
                    if (!CombatUtil.canAttack(c, leader) || c.isGoadedBy(leader)) { continue; }
                    allLeader.put(c, leader);
                    if (c.getNetCombatDamage() > 0) { posLeader.put(c, leader); }
                }
                if (!allLeader.isEmpty()) { cands.add(Math.min(2, cands.size()), allLeader); openCands.add(allLeader); }
                if (!posLeader.isEmpty() && posLeader.size() < allLeader.size()) {
                    cands.add(Math.min(2, cands.size()), posLeader); openCands.add(posLeader);
                }
            }
        }
        // ==== [FEAT9 11-27] ftab.fix.split: split attacks (part of the army at each of two opponents) - see Split ====
        if (Split.ON) {
            for (Map<Card, GameEntity> v : Split.plans(me, combat, poss)) { cands.add(Math.min(2, cands.size()), v); openCands.add(v); }
        }
        // ==== end ftab.fix.split ====
        if (pwAtk) {
            int pws = 0;
            for (GameEntity ge : combat.getDefenders()) {
                if (!(ge instanceof Card) || !((Card) ge).isPlaneswalker() || !me.isOpponentOf(((Card) ge).getController()) || pws >= 2) { continue; }
                final Card pw = (Card) ge;
                final List<Card> can = new ArrayList<>();
                for (Card c : poss) { if (CombatUtil.canAttack(c, pw)) { can.add(c); } }
                if (can.isEmpty()) { continue; }
                can.sort((a, b) -> Integer.compare(b.getNetCombatDamage(), a.getNetCombatDamage()));
                final Map<Card, GameEntity> v = new LinkedHashMap<>(defOf);
                int dmg = 0;
                for (Card c : can) {
                    if (dmg >= pw.getCurrentLoyalty()) { break; }
                    v.put(c, pw);
                    dmg += Math.max(0, c.getNetCombatDamage());
                }
                cands.add(2, v);
                pws++;
            }
        }
        final Set<Set<Integer>> seen = new HashSet<>();
        seen.add(new HashSet<>(ai.keySet()));
        final Set<String> seenK = new HashSet<>();
        seenK.add(atkKey(aiCards));
        final boolean aiPw = pwAtk && pwAt(aiCards);
        final boolean drLethal = !Lethal.ON && DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_is_lethal_attack");
        // an attack that leaves me open: the share of my life the opponents' creatures could deal next turn past the blockers that
        // stay home, compared with not attacking (only when it is at least half my life, and not for an attack that kills)
        final boolean drExpose = DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_attack_exposes_me");
        final double expose0 = drExpose ? exposure(me, java.util.Collections.<Card>emptySet()) : 0.0;
        final boolean aiKills = vAi != null && !Lethal.kills(me, combat, poss, ai).isEmpty();
        // A power estimate cannot disprove an observed combat win (triggers, poison, commander damage).
        final double vAiBase = vAi == null ? 0.0 : vAi;
        final Double vAiEff = vAi == null ? null : Double.valueOf(vAiBase + (drLethal && aiKills ? DeltaRanker.ACTIVE.optDelta("opt_is_lethal_attack", 1.0) : 0.0)
            + (drExpose && !aiKills ? exposeDelta(me, aiCards.keySet(), expose0) : 0.0));
        if (vAiEff != null) {
            planAlts.add(new Next.Alt(ai.isEmpty() ? "NO ATTACK" : "ATTACK", atkLabel(ai, me, game), vAiEff, vAiEff, null));
        }
        Map<Integer, GameEntity> best = vAiEff == null ? null : ai;
        double bv = vAiEff == null ? Double.NEGATIVE_INFINITY : vAiEff;
        boolean bestProvenLethal = aiKills;
        Map<Integer, GameEntity> kBest = null;   // [FEAT4] ftab.fix.lethal: the best-valued plan that eliminates an opponent
        double kv = Double.NEGATIVE_INFINITY;
        int n = 0;
        final long atkT0 = System.nanoTime();
        for (Map<Card, GameEntity> c : cands) {
            if (bv >= 100.5 && bestProvenLethal) { break; }
            final Set<Integer> sig = new HashSet<>();
            for (Card x : c.keySet()) { sig.add(x.getId()); }
            final boolean newSig = seen.add(sig);
            if (!seenK.add(atkKey(c)) || (!newSig && !pwAt(c) && !aiPw && !openCands.contains(c) && !lethalCands.contains(c)) || linesBroken[0]) { continue; }
            final boolean wallOver = DEC_WALL_MAX_MS > 0 && n >= 3
                    && (System.nanoTime() - atkT0) > Math.min(DEC_WALL_MAX_MS, 3000L) * 1_000_000L;
            if ((n > 0 && Lines.decOver()) || wallOver) { Lines.decCut(); continue; }
            n++;
            final Map<Integer, GameEntity> out = new LinkedHashMap<>();
            Lines.clearGo();
            if (Reuse.SHARE) { Reuse.begin(); Reuse.shareArm = true; }
            final Double vRaw;
            try {
                vRaw = Lines.attack(game, me, ctl, m, n, c, out, eval, linesBroken);
            } finally {
                Reuse.shareArm = false;
            }
            if (Reuse.SHARE && vRaw != null) { Reuse.shareRecord(vRaw); }
            final boolean elig = vRaw != null && out.keySet().equals(sig);
            final boolean kills = elig && !Lethal.kills(me, combat, poss, out).isEmpty();
            final double vBase = vRaw == null ? 0.0 : vRaw;
            final Double v = !elig ? vRaw : Double.valueOf(vBase + (drLethal && kills ? DeltaRanker.ACTIVE.optDelta("opt_is_lethal_attack", 1.0) : 0.0)
                + (drExpose && !kills ? exposeDelta(me, c.keySet(), expose0) : 0.0));
            if (v != null && out.keySet().equals(sig)) {
                planAlts.add(new Next.Alt(out.isEmpty() ? "NO ATTACK" : "ATTACK", atkLabel(out, me, game), v, v, null));
            }
            if (v != null && v > bv && out.keySet().equals(sig)) {
                bv = v;
                best = out;
                bestProvenLethal = kills;
            }
            if (Lethal.ON && v != null && out.keySet().equals(sig) && (kBest == null || v > kv) && !Lethal.kills(me, combat, poss, out).isEmpty()) { kBest = out; kv = v; }
        }
        // [FEAT4 11-27] -Dftab.fix.lethal=1 ELIMINATION TIE-BREAK: a plan that eliminates an opponent (after that opponent's possible
        // blocks, Lethal.afterBlocks) is not lost to a plan that eliminates nobody by less than ftab.fix.lethal.margin. Tag LETHAL
        if (Lethal.ON && vAi != null && (kBest == null || vAi > kv) && !Lethal.kills(me, combat, poss, ai).isEmpty()) { kBest = ai; kv = vAi; }
        if (Lethal.ON && kBest != null && best != null && best != kBest && Lethal.kills(me, combat, poss, best).isEmpty() && bv - kv <= Lethal.MARGIN) {
            SearchFix.CNT2.incrementAndGet(6);
            System.out.println("LETHAL seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " " + atkLabel(best, me, game)
                + String.format(Locale.ROOT, " (%.4f) -> %s (%.4f) kills %s", bv, atkLabel(kBest, me, game), kv, Lethal.kills(me, combat, poss, kBest)));
            best = kBest;
            bv = kv;
        }
        if (Split.ON && best != null) { Split.chosen(me, game, best, atkLabel(best, me, game)); }   // [FEAT9] ftab.fix.split
        return best;
    }
    static final boolean TOK_GROUP = BotConfig.CURRENT.tokGroup();
    private static String atkKey(Map<Card, GameEntity> c) {
        final List<String> k = new ArrayList<>();
        for (Map.Entry<Card, GameEntity> e : c.entrySet()) {
            final Card a = e.getKey();
            final String who = TOK_GROUP && a.isToken() ? "t:" + a.getName() + "/" + a.getNetPower() + "/" + a.getNetToughness() + "/" + a.isTapped() + "/" + a.getCounters() + "/" + a.getKeywords().size() : String.valueOf(a.getId());
            k.add(who + ">" + (e.getValue() instanceof Card ? "c" + ((Card) e.getValue()).getId() : String.valueOf(e.getValue())));
        }
        java.util.Collections.sort(k);
        return k.toString();
    }
    private static boolean pwAt(Map<Card, GameEntity> c) {
        for (GameEntity g : c.values()) { if (g instanceof Card) { return true; } }
        return false;
    }
    Next.Answer nextBlock(Player me, Game game, Decision d, RlController ctl) {
        final Combat combat = game.getCombat();
        boolean made = false;
        if (combat != blkCombat) {
            blkCombat = combat;
            made = true;
            planAlts = new ArrayList<>();
            eot.muted = true;
            try {
                blkPlan = (linesBroken[0] || ctl.trialBroken) ? null : planBlock(me, game, ctl, combat);
                if (blkPlan == null) { blkPlan = ruleBlock(me, combat); blkRuleFb = true; } else { blkRuleFb = false; }
            } finally {
                eot.muted = false;
            }
            blkAns = null;
            if (blkPlan != null) {
                blkAns = new Next.Answer();
                blkAns.what = blkLabel(blkPlan, me);
                blkAns.kind = blkPlan.isEmpty() ? "NO BLOCK" : "BLOCK";
                if (blkRuleFb) { blkAns.by = "rule: our block rule (no line for this combat)"; }
                blkAns.alts.addAll(planAlts);
                for (Next.Alt x : planAlts) {
                    if (x.what.equals(blkAns.what) && x.kind.equals(blkAns.kind)) { blkAns.score = x.score; }
                }
            }
        }
        int idx = 0;
        if (blkPlan != null && d.subj != null) {
            final Card a = blkPlan.get(Integer.parseInt(d.subj));
            if (a != null) {
                final int i = indexOfRef(d, a);
                idx = i > 0 ? i : 0;
            }
        }
        return per(blkAns, idx, made, "NO BLOCK");
    }
    Map<Integer, Card> planBlock(Player me, Game game, RlController ctl, Combat combat) {
        boolean anyBlk = false, anyAtk = false;
        for (Card a : combat.getAttackers()) { if (combat.getDefenderPlayerByAttacker(a) == me) { anyAtk = true; break; } }
        for (Card b : me.getCreaturesInPlay()) { if (CombatUtil.canBlock(b, combat)) { anyBlk = true; break; } }
        if (!anyAtk || !anyBlk) { return new LinkedHashMap<>(); }
        final boolean ff = fastC && fair && !linesBroken[0];
        final GameMemento real = ff ? null : capture(game, ctl, "BLOCK");
        if (real == null && !ff) { return null; }
        Lines.ACT.set(oppAct ? this : null);
        final GameMemento m = ff ? fairFast(game, me, ctl) : fairBegin(game, me, ctl, real);
        try {
            return m == null ? null : planBlock0(me, game, ctl, combat, m);
        } finally {
            fairEnd(game);
            Lines.ACT.remove();
        }
    }
    Map<Integer, Card> planBlock0(Player me, Game game, RlController ctl, Combat combat, GameMemento m) {
        final Set<Integer> known = visible(game, me);
        final int mulls = ctl.mulls;
        final java.util.function.Supplier<Double> eval = () -> {
            if (DeltaRanker.ACTIVE == null) { return scoreCleanup(game, me, mulls, known); }
            DeltaRanker.LAST_ME_VEC.remove();
            final double v = scoreCleanup(game, me, mulls, known);
            if (game.isGameOver()) { return v >= 0.5 ? 100.0 + v : -100.0 + v; }
            if (me.hasLost()) { return -50.0 + v; }
            final float[] fMe = DeltaRanker.LAST_ME_VEC.get();
            return fMe != null ? DeltaRanker.ACTIVE.score(v, v, fMe) : v;
        };
        final List<Card> attackers = new ArrayList<>();
        for (Card a : combat.getAttackers()) {
            if (combat.getDefenderPlayerByAttacker(a) == me) { attackers.add(a); }
        }
        attackers.sort((x, y) -> Integer.compare(y.getNetPower(), x.getNetPower()));
        final List<Card> mine = new ArrayList<>();
        final Map<Integer, Card> byId = new java.util.HashMap<>();
        for (Card b : me.getCreaturesInPlay()) {
            if (CombatUtil.canBlock(b, combat)) { mine.add(b); byId.put(b.getId(), b); }
        }
        mine.sort(java.util.Comparator.comparingInt(Card::getId));
        final Map<Integer, Card> ai = new LinkedHashMap<>();
        final Double vAi = Lines.block(game, me, ctl, m, 0, null, ai, eval, linesBroken);
        final Map<Card, Card> aiCards = new LinkedHashMap<>();
        for (Map.Entry<Integer, Card> e : ai.entrySet()) {
            if (byId.containsKey(e.getKey())) { aiCards.put(byId.get(e.getKey()), e.getValue()); }
        }
        final List<Map<Card, Card>> cands = new ArrayList<>();
        cands.add(new LinkedHashMap<>());
        Map<Card, Card> sv0 = null;
        final Map<Card, Card> sv = surviveBlock(me, combat, attackers, mine);
        if (sv != null && !sv.isEmpty()) { sv0 = sv; cands.add(0, sv); }
        for (Card b : aiCards.keySet()) {
            final Map<Card, Card> v = new LinkedHashMap<>(aiCards);
            v.remove(b);
            cands.add(v);
        }
        if (DblBlk.ON) { DblBlk.add(cands, aiCards, attackers, mine, combat); }   // [FEAT6] ftab.fix.dblblk: double blocks
        for (Card a : attackers) {
            final boolean menace = a.hasKeyword(Keyword.MENACE);
            for (Card b : mine) {
                if (aiCards.get(b) == a || !CombatUtil.canBlock(a, b, combat)) { continue; }
                if (menace) {
                    int cntA = 1;
                    for (Map.Entry<Card, Card> e : aiCards.entrySet()) {
                        if (e.getKey() != b && e.getValue() == a) { cntA++; }
                    }
                    if (cntA < 2) { continue; }
                }
                final Map<Card, Card> v = new LinkedHashMap<>(aiCards);
                v.put(b, a);
                cands.add(v);
            }
        }
        final Set<String> seen = new HashSet<>();
        seen.add(sig(aiCards));
        final Set<String> seenSym = new HashSet<>();   // [FEAT3] ftab.fix.blksym
        if (SearchFix.BLKSYM) { seenSym.add(symSig(aiCards)); }
        final Double vAiEff = vAi == null ? null : (vAi > -40.0 ? Double.valueOf(vAi + blockThreatDelta(me, attackers, ai, byId)) : vAi);
        if (vAiEff != null) {
            planAlts.add(new Next.Alt(ai.isEmpty() ? "NO BLOCK" : "BLOCK", blkLabel(ai, me), vAiEff, vAiEff, null));
        }
        Map<Integer, Card> best = vAiEff == null ? null : ai;
        double bv = vAiEff == null ? Double.NEGATIVE_INFINITY : vAiEff;
        final List<Map<Integer, Card>> lostOuts = new ArrayList<>();
        int n = 0;
        for (Map<Card, Card> c : cands) {
            if (!seen.add(sig(c)) || linesBroken[0]) { continue; }
            final boolean svc = c == sv0;
            if (SearchFix.BLKSYM && !svc && !seenSym.add(symSig(c))) {   // [FEAT3] the same plan with interchangeable cards: not played twice
                SearchFix.CNT.incrementAndGet(6);
                System.out.println("BLKSYM skipped " + blkLabelC(c));
                continue;
            }
            if (!svc && Lines.decOver()) { Lines.decCut(); continue; }
            n++;
            final Map<Integer, Card> out = new LinkedHashMap<>();
            final Double vRaw = Lines.block(game, me, ctl, m, n, c, out, eval, linesBroken);
            final Double v = vRaw == null ? null : (vRaw > -40.0 ? Double.valueOf(vRaw + blockThreatDelta(me, attackers, out, byId)) : vRaw);
            if (v != null) { planAlts.add(new Next.Alt(out.isEmpty() ? "NO BLOCK" : "BLOCK", blkLabel(out, me), v, v, null)); }
            if (v != null && v > bv) {
                bv = v;
                best = out;
            }
            if (v != null) { lostOuts.add(out); }
        }
        // every plan loses in the look-ahead (all around -50 / -100): the values no longer tell the plans apart, and the look-ahead
        // may be wrong about the loss - take the plan that stops the most damage instead of whichever came first (S0 died to 16
        // damage at 14 life with NO BLOCK chosen at -49.88 while a block left it at 2)
        if (best != null && bv < -40.0) {
            Map<Integer, Card> most = best;
            int mostStop = stopped(best);
            for (Map<Integer, Card> o : lostOuts) { final int st = stopped(o); if (st > mostStop) { mostStop = st; most = o; } }
            // If even the maximum damage-stopping block still leaves me dead on board in a team game with a living ally,
            // switch to spite-blocking: maximize the value of attacking creatures we kill for our teammate.
            int totalInc = 0;
            try {
                for (Card a : combat.getAttackersOf(me)) {
                    totalInc += Math.max(0, a.getNetCombatDamage()) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
                }
            } catch (RuntimeException ignored) { }
            boolean livingAlly = false;
            for (Player p : game.getPlayers()) {
                if (p != me && !p.hasLost() && !me.isOpponentOf(p)) { livingAlly = true; break; }
            }
            if (livingAlly && totalInc - mostStop >= me.getLife()) {
                Map<Integer, Card> spite = most;
                int bestKill = spiteKillVal(most, me);
                for (Map<Integer, Card> o : lostOuts) {
                    final int kv = spiteKillVal(o, me);
                    if (kv > bestKill || (kv == bestKill && stopped(o) > stopped(spite))) { bestKill = kv; spite = o; }
                }
                if (bestKill > 0) { most = spite; }
            }
            if (most != best) { System.out.println("LASTSTAND seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " " + blkLabel(best, me) + " -> " + blkLabel(most, me)); best = most; }
        }
        return best;
    }
    /** sum of OurAi.val(attacker) for attackers killed by blockers assigned in plan (for 2v2 spite-blocking when doomed) */
    private static int spiteKillVal(Map<Integer, Card> plan, Player me) {
        if (plan == null || plan.isEmpty() || me == null) { return 0; }
        final Map<Integer, Card> blkById = new HashMap<>();
        for (Card c : me.getCreaturesInPlay()) { blkById.put(c.getId(), c); }
        final Map<Card, Integer> dmgByAtk = new HashMap<>();
        final Set<Card> dtAtk = new HashSet<>();
        for (Map.Entry<Integer, Card> e : plan.entrySet()) {
            final Card blk = blkById.get(e.getKey()), atk = e.getValue();
            if (blk == null || atk == null || atk.hasKeyword(Keyword.INDESTRUCTIBLE)) { continue; }
            final int p = Math.max(0, blk.getNetCombatDamage()) * (blk.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
            dmgByAtk.merge(atk, p, Integer::sum);
            if (p > 0 && blk.hasKeyword(Keyword.DEATHTOUCH)) { dtAtk.add(atk); }
        }
        int kv = 0;
        for (Map.Entry<Card, Integer> e : dmgByAtk.entrySet()) {
            final Card atk = e.getKey();
            if (dtAtk.contains(atk) || e.getValue() >= Math.max(1, atk.getLethalDamage())) {
                kv += Math.max(1, OurAi.val(atk));
            }
        }
        return kv;
    }

    /** combat damage of the attackers a block plan (blocker id -> attacker) blocks, tramplers not counted */
    private static int stopped(Map<Integer, Card> plan) {
        int st = 0;
        final Set<Integer> seenAtk = new HashSet<>();
        for (Card a : plan.values()) {
            if (a == null || !seenAtk.add(a.getId()) || a.hasKeyword(Keyword.TRAMPLE)) { continue; }
            st += Math.max(0, a.getNetCombatDamage()) * (a.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1);
        }
        return st;
    }
    // ==== [FEAT3 11-27] ftab.fix.blksym: block plans equal up to interchangeable cards (same name, power, toughness, damage, counters,
    // keywords, tapped) are one plan ====
    private static String symKey(Card c) {
        return c.getName() + "/" + c.getNetPower() + "/" + c.getNetToughness() + "/" + c.getDamage() + "/" + c.getCounters() + "/" + c.getKeywords().size() + (c.isTapped() ? "T" : "");
    }
    private static String symSig(Map<Card, Card> m) {
        final List<String> l = new ArrayList<>();
        for (Map.Entry<Card, Card> e : m.entrySet()) { l.add(symKey(e.getKey()) + ">" + symKey(e.getValue())); }
        java.util.Collections.sort(l);
        return l.toString();
    }
    private static String blkLabelC(Map<Card, Card> m) {
        final StringBuilder sb = new StringBuilder();
        for (Map.Entry<Card, Card> e : m.entrySet()) { sb.append(sb.length() == 0 ? "" : "; ").append(e.getKey().getName()).append(" blocks ").append(e.getValue().getName()); }
        return sb.length() == 0 ? "NO BLOCK" : sb.toString();
    }
    // ==== end ftab.fix.blksym ====
    private static String sig(Map<Card, Card> m) {
        final List<String> l = new ArrayList<>();
        for (Map.Entry<Card, Card> e : m.entrySet()) { l.add(e.getKey().getId() + ">" + e.getValue().getId()); }
        java.util.Collections.sort(l);
        return l.toString();
    }
    static void noteError(Throwable e) {
        if (ERRORS.size() < 12) {
            StringBuilder sb = new StringBuilder(String.valueOf(e));
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(5, st.length); i++) {
                String cn = st[i].getClassName();
                sb.append(" @").append(cn.substring(cn.lastIndexOf('.') + 1)).append('.').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
            }
            ERRORS.add(sb.toString().replace((char) 34, (char) 39).replace((char) 92, '/').replace((char) 10, ' '));
        }
    }
    static boolean slow(SpellAbility sa) {
        final Card h = sa.getHostCard();
        if (h == null || !sa.isSpell()) { return false; }
        if (h.isInstant() || h.hasKeyword(Keyword.FLASH)) { return false; }
        return true;
    }
    @Override
    public void gameEnd(Game game, RlController ctl, int winnerSeat, boolean draw) {
    }
}
