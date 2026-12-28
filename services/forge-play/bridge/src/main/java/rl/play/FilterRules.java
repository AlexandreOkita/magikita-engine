package rl.play;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Search policy. When enabled, MUST reserves a floor for high-priority options in the main phase.
 *   -Dftab.prior.w=0.03    the step prior's weight (today 0.03 x vScale x (p - pRef)); -Dftab.prior.sure=W adds
 *                          W x vScale x max(0, (p - p_PASS) - 0.5) for casts the step model is sure of against PASS itself.
 *                          The logged data (rl/feedback/prior_weight.py) found no weight that fixes reviewed misplays without
 *                          changing reviewed-OK decisions, so both stay at today's values.
 */
final class SearchFix {
    private SearchFix() { }
    // ==== [FEAT4 11-27] switches of the audit1 fixes (notes/audit1.md). Counters CNT2, printed on the FEAT4FIX shutdown line:
    // 0 cmdzone asked, 1 cmdzone changed vs the old rule, 2 card choices searched, 3 modes searched, 4 extra trigger targets searched,
    // 5 lethal plans added, 6 lethal tie-break changed the plan, 7 skip refused (filtered option), 8 skip logged,
    // 9 seed2 combat re-runs, 10 seed2 combat changed, 11 noop: hidden-zone change ignored, 12 lethal note corrected ====
    static final boolean CMDZONE = BotConfig.CURRENT.fixCmdzone();
    static final double CMDZONE_MARGIN = Double.parseDouble(System.getProperty("ftab.fix.cmdzone.margin", "0.05"));
    static final java.util.concurrent.atomic.AtomicLongArray CNT2 = new java.util.concurrent.atomic.AtomicLongArray(16);
    static {
        try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("FEAT4FIX cmdzone=" + CNT2.get(0) + " cmdzone_changed=" + CNT2.get(1)
            + " choice_searched=" + CNT2.get(2) + " mode_searched=" + CNT2.get(3) + " trig_extra=" + CNT2.get(4) + " lethal_added=" + CNT2.get(5)
            + " lethal_tiebreak=" + CNT2.get(6) + " skip_refused=" + CNT2.get(7) + " skip_logged=" + CNT2.get(8) + " seed2_combat=" + CNT2.get(9)
            + " seed2_combat_changed=" + CNT2.get(10) + " noop_hidden=" + CNT2.get(11) + " lethal_note_fixed=" + CNT2.get(12)))); }
        catch (RuntimeException e) { /* none */ }
    }
    // ==== end FEAT4 switches ====
    static final boolean MUST = BotConfig.CURRENT.fixMust();
    static final long FLOOR_MS = Long.getLong("ftab.fix.floor", 2000L);
    static final int MUST_MAX = Integer.getInteger("ftab.fix.mustmax", 3);
    static final double MUST_MARGIN = Double.parseDouble(System.getProperty("ftab.fix.mustmargin", "0.25"));
    static final double PRIOR_W = Double.parseDouble(System.getProperty("ftab.prior.w", "0.03"));
    static final double PRIOR_SURE = Double.parseDouble(System.getProperty("ftab.prior.sure", "0"));
    static final boolean GO_RERUN = BotConfig.CURRENT.fixGorerun();
    static final boolean FIRST = BotConfig.CURRENT.fixFirst();

    /** -Dftab.fix.xvar=1: X spells / abilities get at most 3 X variants (max, one middle value, the smallest X >= 1); X=0 only
     *  when no X >= 1 is affordable */
    static final boolean XVAR = BotConfig.CURRENT.fixXvar();

    static void xvals(List<Integer> vals) {
        if (!XVAR) { return; }
        final List<Integer> nz = new ArrayList<>();
        for (int x : vals) { if (x >= 1) { nz.add(x); } }   // order: max, lethal, toughest blocker, max/2, the smallest
        if (nz.isEmpty()) { return; }
        final List<Integer> keep = new ArrayList<>();
        keep.add(nz.get(0));
        if (nz.size() > 2) { keep.add(nz.get(1)); }
        if (nz.size() > 1) { keep.add(nz.get(nz.size() - 1)); }
        CNT.addAndGet(1, vals.size() - keep.size());   // [BATCH] X variants dropped
        vals.clear();
        vals.addAll(keep);
    }

    /** -Dftab.fix.noop=1 DO-NOTHING FILTER (safety rail): a spell cast from hand / command zone or a loyalty ability whose play,
     *  once resolved, changed nothing on the table except my own resources (the card left my hand, mana / life / loyalty spent)
     *  may not be chosen. Compared right after the play resolves, against the state before it: every player's life, poison,
     *  player counters, hand / library / graveyard / exile / command sizes and contents (library: size and the top 3), mana
     *  pool, every permanent's identity, controller, tapped, power / toughness, counters, attachment, keywords, creature-ness,
     *  and the stack. Mine excluded: my hand, mana pool, the tapped state of my permanents, my life going down, my planeswalker's
     *  loyalty going down, the played card itself moving to my graveyard / exile. */
    static final boolean NOOP = BotConfig.CURRENT.fixNoop();
    static final ThreadLocal<boolean[]> NOOP_HIT = ThreadLocal.withInitial(() -> new boolean[1]);

    static boolean noopCandidate(Player me, SpellAbility sa) {
        if (sa == null || sa.isLandAbility() || sa.getHostCard() == null) { return false; }
        if (sa.isPwAbility()) { return true; }
        if ((NOOP3 || rankerNoop()) && actCandidate(sa)) { return true; }   // [FEAT9] ftab.fix.noop3 (b)
        final Card h = sa.getHostCard();
        return sa.isSpell() && (h.isInZone(ZoneType.Hand) || h.isInZone(ZoneType.Command) || (rankerNoop() && h.isInZone(ZoneType.Graveyard)));   // (flashback)
    }
    /** with the ranker's opt_spent_no_effect weight, activated abilities with a non-mana cost and graveyard casts are judged for
     *  "did nothing" like casts from the hand (they were only judged under the old rule switch ftab.fix.noop3, which is off:
     *  Homeward Path tapped with nothing to return, a creature sacrificed for an unneeded effect) */
    static boolean rankerNoop() {
        return DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect");
    }

    static final class Sig {
        String other;          // everything that must not change
        int myLife;
        int myPool;            // [FEAT3 11-27] my mana pool: a pool that GREW (a ritual) is a real change
        int loyalty = Integer.MIN_VALUE;
        String hostSig;        // [FEAT9] ftab.fix.noop3: an activation's host on the battlefield (null = not there)
    }

    static Sig sig(Game g, Player me, SpellAbility sa) {
        final Sig sg = new Sig();
        final StringBuilder b = new StringBuilder(2048);
        final int host = sa.getHostCard().getId();
        try {
            for (Player p : g.getRegisteredPlayers()) {
                final boolean mine = p == me;
                b.append('P').append(g.getRegisteredPlayers().indexOf(p)).append(p.hasLost() ? "L" : "");
                if (mine) { sg.myLife = p.getLife(); sg.myPool = p.getManaPool().totalMana(); } else { b.append(" life").append(p.getLife()).append(" pool").append(p.getManaPool().totalMana()).append(" hand").append(p.getCardsIn(ZoneType.Hand).size()); }
                b.append(" poison").append(p.getPoisonCounters()).append(" ctr").append(p.getCounters());
                final List<Card> lib = new ArrayList<>(p.getCardsIn(ZoneType.Library));
                b.append(" lib").append(lib.size()).append(':');
                for (int i = 0; !NOOP_VISIBLE && i < Math.min(3, lib.size()); i++) { b.append(lib.get(i).getId()).append(','); }   // [FEAT4] visible: size only
                for (ZoneType z : new ZoneType[]{ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command}) {
                    b.append(' ').append(z.name().charAt(0)).append(':');
                    for (Card c : p.getCardsIn(z)) { if (!(mine && c.getId() == host) && !(z == ZoneType.Command && Noop2.spentCombatEffect(g, c))) { b.append(c.getId()).append(','); } }   // [FEAT6] noop2 (b)
                }
                b.append('|');
            }
            final List<Card> bf = new ArrayList<>(g.getCardsIn(ZoneType.Battlefield));
            bf.sort(java.util.Comparator.comparingInt(Card::getId));
            final boolean act3 = actCandidate(sa);   // [FEAT9] ftab.fix.noop3 (b): an activation's host (sacrificed / tapped as a cost) is my resource
            for (Card c : bf) {
                final boolean mine = c.getController() == me;
                final boolean hst = act3 && mine && c.getId() == host;
                final StringBuilder o = hst ? new StringBuilder() : b;   // compared only while it stays (nothingButMine)
                o.append(c.getId()).append(c.getName()).append('@').append(g.getRegisteredPlayers().indexOf(c.getController()));
                if (!mine) { o.append(c.isTapped() ? "T" : "U"); }
                if (c.isCreature()) { o.append(" c").append(c.getNetPower()).append('/').append(c.getNetToughness()); }
                if (c.getId() == host && c.isPlaneswalker()) { sg.loyalty = c.getCurrentLoyalty(); }
                else { o.append(" k").append(c.getCounters()); }
                final GameEntity at = c.getAttachedTo();
                if (at != null) { o.append(" a").append(at.getId()); }
                o.append(" kw").append(c.getKeywords().size()).append(';');
                if (hst) { sg.hostSig = o.toString(); }
            }
            b.append(" stack").append(g.getStack().size());
        } catch (RuntimeException e) {
            b.append("ERR").append(System.nanoTime());   // never equal: an error never filters
        }
        sg.other = b.toString();
        return sg;
    }

    static boolean nothingButMine(Sig a, Sig b) {
        if (a.hostSig != null && b.hostSig != null && !a.hostSig.equals(b.hostSig)) { return false; }   // [FEAT9] noop3: the host changed and stayed
        return a.other.equals(b.other) && b.myLife <= a.myLife && b.loyalty <= a.loyalty && b.myPool <= a.myPool;
    }
    // ==== [FEAT3 11-27] ftab.fix.noop false positives: a cast simulated WITHOUT the targets it asks for (a targeting part of its
    // chain left with no target while a legal one existed) proves nothing about the card - the filter does not fire (log NOOPSKIP) ====
    /** [FEAT3 11-27] -Dftab.fix.srchtgt=1 SEARCHED TARGETS: an option line records the targets (and divided amounts) its cast was
     *  made with; when the search chooses that option, the real cast uses them (per targeting slot of the chain, matched by id,
     *  each re-checked with canTarget; any mismatch -> the usual rule). Log tag SRCHTGT. */
    static final boolean SRCHTGT = BotConfig.CURRENT.fixSrchtgt();
    static final boolean SRCH_CMP = !"0".equals(System.getProperty("ftab.fix.srchtgt.cmp", "1"));   // [FEAT4] see applyPending
    record Slot(List<GameObject> targets, List<Integer> allocations) {}
    record TargetPlan(int hostId, List<Slot> slots) {
        Card singleCard() {
            if (slots.size() != 1 || slots.get(0).targets.size() != 1 || slots.get(0).allocations.get(0) != null) { return null; }
            return slots.get(0).targets.get(0) instanceof Card c ? c : null;
        }
    }
    static final ThreadLocal<TargetPlan> LINE_TGT = new ThreadLocal<>();
    static final Map<Integer, TargetPlan> PEND = new java.util.concurrent.ConcurrentHashMap<>();
    static TargetPlan recTargets(SpellAbility s) {
        try {
            final List<Slot> out = new ArrayList<>();
            final SpellAbility root = s.getRootAbility() == null ? s : s.getRootAbility();
            boolean any = false;
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (!x.usesTargeting()) { continue; }
                final List<GameObject> ts = new ArrayList<>();
                final List<Integer> al = new ArrayList<>();
                for (GameObject o : x.getTargets()) {
                    if (!(o instanceof Card) && !(o instanceof Player)) { return null; }
                    ts.add(o);
                    al.add(x.isDividedAsYouChoose() ? x.getDividedValue(o) : null);
                }
                any |= !ts.isEmpty();
                out.add(new Slot(ts, al));
            }
            if (any && Boolean.getBoolean("ftab.fix.srchtgt.log")) {   // the line's targets, one line per recorded option line
                final StringBuilder sb = new StringBuilder("LINETGT ").append(s.getHostCard()).append(" |");
                for (Slot slot : out) { sb.append(' ').append(slot.targets).append(slot.allocations); }
                System.out.println(sb);
            }
            return any ? new TargetPlan(s.getHostCard().getId(), out) : null;
        } catch (RuntimeException e) { return null; }
    }
    static String tname(GameObject o) { return o instanceof Card ? ((Card) o).getName() + "#" + ((Card) o).getId() : o instanceof Player ? ((Player) o).getName() : String.valueOf(o); }
    static boolean applyPending(Player me, SpellAbility cur) {
        final TargetPlan pe = PEND.get(me.getId());
        if (pe == null || cur.getHostCard() == null || cur.getHostCard().getId() != pe.hostId || cur.getTargetRestrictions() == null) { return false; }
        try {
            final SpellAbility root = cur.getRootAbility() == null ? cur : cur.getRootAbility();
            int slot = 0, n = 0;
            boolean found = false;
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (!x.usesTargeting()) { continue; }
                if (x == cur) { slot = n; found = true; }
                n++;
            }
            final List<Slot> rec = pe.slots;
            if (!found || n != rec.size()) { PEND.remove(me.getId()); return false; }
            if (slot == n - 1) { PEND.remove(me.getId()); }
            final List<GameObject> ts = rec.get(slot).targets;
            final List<Integer> al = rec.get(slot).allocations;
            if (ts.isEmpty()) { return false; }
            final List<GameEntity> cand = cur.getTargetRestrictions().getAllCandidates(cur, false);
            // [FEAT4 11-27] ftab.fix.srchtgt.cmp (default ON, only with ftab.fix.trigtgt): the option line was played with ONE target,
            // the one Forge's AI picked inside the line; nothing compared it with the other legal targets (audit1 #1: Collective
            // Resistance took Fellwar Stone over Sol Ring). A slot with other legal targets (2..8) goes to trigtgt's one-step comparison
            if (SRCH_CMP && TrigTgt.ON && !cur.isDividedAsYouChoose()) {
                int legal = 0;
                for (GameEntity e : cand) { if ((e instanceof Card || e instanceof Player) && cur.canTarget(e)) { legal++; } }
                if (legal > ts.size() && (TrigTgt.TGTALL || legal <= TrigTgt.MAX + 2)) {   // [FEAT6] ftab.fix.tgtall: any count (trigtgt caps it)
                    if (LookTie.ON && ts.size() == 1) { LookTie.LINE.set(new Object[]{cur.getHostCard().getId(), ts.get(0)}); }   // [FEAT8] ftab.fix.looktie
                    System.out.println("SRCHTGT compare seat=" + me.getGame().getRegisteredPlayers().indexOf(me) + " turn=" + me.getGame().getPhaseHandler().getTurn()
                        + " " + cur.getHostCard().getName() + " slot " + slot + ": " + legal + " legal targets, the line tried one -> trigtgt");
                    return false;
                }
            }
            cur.resetTargets();
            final StringBuilder sb = new StringBuilder();
            for (int k = 0; k < ts.size(); k++) {
                final GameObject want = ts.get(k);
                GameEntity hit = null;
                for (GameEntity e : cand) {
                    if (want instanceof Card && e instanceof Card && ((Card) e).getId() == ((Card) want).getId()) { hit = e; }
                    else if (want instanceof Player && e instanceof Player && ((Player) e).getId() == ((Player) want).getId()) { hit = e; }
                }
                if (hit == null || !cur.canTarget(hit)) { cur.resetTargets(); return false; }
                cur.getTargets().add(hit);
                if (cur.isDividedAsYouChoose() && al.get(k) != null) { cur.addDividedAllocation(hit, al.get(k)); }
                sb.append(k == 0 ? "" : ", ").append(tname(hit)).append(al.get(k) != null ? "=" + al.get(k) : "");
            }
            if (!cur.isTargetNumberValid()) { cur.resetTargets(); return false; }
            System.out.println("SRCHTGT seat=" + me.getGame().getRegisteredPlayers().indexOf(me) + " turn=" + me.getGame().getPhaseHandler().getTurn()
                + " " + cur.getHostCard().getName() + " slot " + slot + " -> " + sb);
            return true;
        } catch (RuntimeException e) {
            try { cur.resetTargets(); } catch (RuntimeException e2) { /* none */ }
            return false;
        }
    }
    /** [FEAT3 11-27] -Dftab.fix.blksym=1: block plans that differ only by interchangeable cards are searched once (BLKSYM, CNT[6]) */
    static final boolean BLKSYM = BotConfig.CURRENT.fixBlksym();
    /** [FEAT3 11-27] -Dftab.fix.defer=1 TIMING DOMINANCE (see nextPriority): a spell from my hand / command zone / graveyard or a
     *  battlefield ability is deferrable unless its restrictions allow only phases other than my main phase, or (in my upkeep,
     *  before my draw) its effect looks at / orders / searches my library, where acting before the draw is a real difference */
    static final boolean DEFER = BotConfig.CURRENT.fixDefer();
    static boolean deferrable(SpellAbility sa, boolean upkeep) {
        if (!DEFER2) { return deferrable0(sa, upkeep, false); }
        final boolean r = deferrable0(sa, upkeep, true);
        if (r && !deferrable0(sa, upkeep, false)) { DEFER2_N.incrementAndGet(); System.out.println("DEFER2 option=" + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName())); }   // [FEAT8]
        return r;
    }
    static boolean deferrable(SpellAbility sa, boolean upkeep, boolean full) {
        return deferrable0(sa, upkeep, full);
    }
    static boolean deferrable0(SpellAbility sa, boolean upkeep, boolean DEFER2) {
        try {
            final Card h = sa.getHostCard();
            if (h == null || sa.isLandAbility() || sa.isPwAbility() || sa.isManaAbility()) { return false; }
            if (sa.isSpell() ? !(h.isInZone(ZoneType.Hand) || h.isInZone(ZoneType.Command) || h.isInZone(ZoneType.Graveyard))
                             : !(h.isInZone(ZoneType.Battlefield) || h.isInZone(ZoneType.Command) || (DEFER2 && h.isInZone(ZoneType.Hand)))) { return false; }   // [FEAT8] defer2: abilities from my hand (cycling ...) / command zone (Derevi ...)
            final java.util.Set<PhaseType> ph = sa.getRestrictions() == null ? null : sa.getRestrictions().getPhases();
            if (ph != null && !ph.isEmpty() && !ph.contains(PhaseType.MAIN1)) { return false; }   // legal only in this kind of step
            if (upkeep) {
                for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                    final ApiType a = x.getApi();
                    if (a == ApiType.Scry || a == ApiType.Surveil || a == ApiType.RearrangeTopOfLibrary
                        || a == ApiType.Mill || a == ApiType.Explore
                        || a == ApiType.Venture || a == ApiType.TakeInitiative) { return false; }
                    if (a == ApiType.Dig || a == ApiType.DigMultiple || a == ApiType.DigUntil || a == ApiType.PeekAndReveal) {
                        final String def = String.valueOf(x.getParam("Defined"));
                        if (!(def.contains("Targeted") || def.contains("Opponent"))) { return false; }
                    }
                    if (a == ApiType.ChangeZone && ((!DEFER2 && String.valueOf(x.getParam("Origin")).contains("Library"))
                            || (String.valueOf(x.getParam("Destination")).contains("Library") && (x.hasParam("LibraryPosition") || "False".equalsIgnoreCase(x.getParam("Shuffle")))))) { return false; }
                    if (DEFER2 && a == ApiType.ChangeZone && String.valueOf(x.getParam("Origin")).contains("Library") && ("False".equalsIgnoreCase(x.getParam("Shuffle")) || x.hasParam("Defined"))) { return false; }   // [FEAT8] a library move that does not shuffle (looks at the top) stays exempt
                }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }
    // ==== [FEAT8 11-27] -Dftab.fix.defer2=1 (with ftab.fix.defer; off by default; same DEFER log line + DEFER2 counter): the timing
    // dominance filter also covers activated abilities of cards in my hand (cycling and the like), and in my upkeep a library
    // SEARCH that shuffles (land-sacrifice ramp, fetch abilities) is no longer exempt - the draw after a shuffle is the same
    // random card either way; effects that look at / order the top (scry, surveil, dig, put on top, non-shuffling moves) stay
    // exempt, as do a non-empty stack and abilities legal only in this step ====
    static final boolean DEFER2 = DEFER && BotConfig.CURRENT.fixDefer2();
    // ==== [FEAT10 11-27] -Dftab.fix.defer3 (with ftab.fix.defer; tag DEFER3, shutdown line DEFER3): audit5 class 5b (Key to the
    // City discarding in upkeep, Word of Seizing in upkeep): the timing filter only worked with an EMPTY stack, and an upkeep
    // trigger of my own (Key to the City's "pay {2}: draw", Ring of Thune's counter) left every upkeep option unfiltered. The
    // stack does not tie an option to this step when every item on it is a triggered ability of my side (me or a teammate)
    // without targets whose effects do not remove, damage, steal or counter anything (no sacrifice / destroy / exile / bounce
    // from the battlefield, damage, life loss, counter, control change, discard) - acting after it resolves is the same play -
    // and the option itself does not target a stack item nor uses the trigger's source as a cost ====
    static final boolean DEFER3 = DEFER && BotConfig.CURRENT.fixDefer3();
    static final java.util.concurrent.atomic.AtomicLong DEFER3_N = new java.util.concurrent.atomic.AtomicLong();
    static {
        if (DEFER3) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("DEFER3 deferred_with_stack=" + DEFER3_N.get()))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    /** a description of the stack when it holds only harmless untargeted triggers of my side, else null */
    static String stackInert(Game g, Player me) {
        try {
            final StringBuilder sb = new StringBuilder();
            for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
                final SpellAbility sa = si.getSpellAbility();
                final Player c = si.getActivatingPlayer();
                if (sa == null || sa.isSpell() || c == null || me.isOpponentOf(c)) { return null; }
                // my own activated ability on the stack (Yasmin Khan's upkeep activation) ties nothing to this step either: the bot
                // spent 5 of 8 lands on draw spells "in response" and left its creatures uncast in the main phase
                if (!sa.isTrigger()) {
                    if (c != me || !sa.isActivatedAbility() || sa.isManaAbility() || sa.getApi() == ApiType.Mana) { return null; }
                    sb.append(sb.length() == 0 ? "" : ", ").append(sa.getHostCard() == null ? "?" : sa.getHostCard().getName()).append(" ability");
                    continue;
                }
                for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                    if (x.usesTargeting() || x.hasParam("UnlessCost") || x.hasParam("AdditionalAbility") || x.hasParam("TrueSubAbility") || x.hasParam("FalseSubAbility")) { return null; }
                    final ApiType a = x.getApi();
                    if (a == null) { continue; }
                    switch (a) {
                        case Sacrifice: case SacrificeAll: case Destroy: case DestroyAll: case DealDamage: case DamageAll: case LoseLife: case Counter:
                        case GainControl: case ExchangeControl: case Discard: case Tap: case TapAll: case Fight: case Attach: case Charm: case GenericChoice:
                        case Draw: case Mill: case Mana:
                            return null;
                        case ChangeZone: case ChangeZoneAll:
                            if (String.valueOf(x.getParam("Origin")).contains("Battlefield") || String.valueOf(x.getParam("Origin")).contains("Hand")) { return null; }
                            break;
                        default: break;
                    }
                }
                sb.append(sb.length() == 0 ? "" : ", ").append(sa.getHostCard() == null ? "?" : sa.getHostCard().getName()).append(" trigger");
            }
            return sb.length() == 0 ? null : sb.toString();
        } catch (RuntimeException e) { return null; }
    }
    /** the option does not aim at the stack and does not pay with a stack item's source */
    static boolean untied(SpellAbility o, Game g) {
        try {
            for (SpellAbility x = o; x != null; x = x.getSubAbility()) {
                final TargetRestrictions tr = x.usesTargeting() ? x.getTargetRestrictions() : null;
                if (tr != null && tr.getZone() != null && tr.getZone().contains(ZoneType.Stack)) { return false; }
            }
            final forge.game.cost.Cost pc = o.getPayCosts();
            for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
                final Card src = si.getSourceCard();
                if (src == null || pc == null) { continue; }
                if (src == o.getHostCard() && (pc.hasSpecificCostType(forge.game.cost.CostSacrifice.class) || pc.hasSpecificCostType(forge.game.cost.CostExile.class)
                    || pc.hasSpecificCostType(forge.game.cost.CostReturn.class))) { return false; }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }
    // ==== end ftab.fix.defer3 ====
    static final java.util.concurrent.atomic.AtomicLong DEFER2_N = new java.util.concurrent.atomic.AtomicLong();
    static {
        if (DEFER2) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("DEFER2 deferred_extra=" + DEFER2_N.get()))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    // ==== end ftab.fix.defer2 ====
    /** [FEAT3 11-27] -Dftab.fix.xtgt=1: a "TargetMin$ X" spell's X is capped by its legal targets of every kind (was: players only) */
    static final boolean XTGT = BotConfig.CURRENT.fixXtgt();
    static final ThreadLocal<boolean[]> NOOP_NOTGT = ThreadLocal.withInitial(() -> new boolean[1]);
    // ==== [FEAT4 11-27] ftab.fix.noop false positives, round 2 (audit1 #48: Fell the Mighty dropped as do-nothing; its line had
    // aimed it at the biggest creature, other targets would have destroyed creatures). Both default ON (=0 off):
    //   ftab.fix.noop.pertgt  a verdict reached with one target choice while another legal target existed is no verdict
    //   ftab.fix.noop.visible the comparison uses only what the bot may see: libraries by size only (not the top cards'
    //                         identities), and a play whose chain looks at / moves library cards (dig, scry, surveil, mill,
    //                         search, reveal-until) gets no verdict, because whether it finds anything is hidden information ====
    static final boolean NOOP_PERTGT = !"0".equals(System.getProperty("ftab.fix.noop.pertgt", "1"));
    static final boolean NOOP_VISIBLE = !"0".equals(System.getProperty("ftab.fix.noop.visible", "1"));
    static final ThreadLocal<boolean[]> NOOP_ALT = ThreadLocal.withInitial(() -> new boolean[1]);
    static String noVerdict(SpellAbility sa) {
        if (NOOP_PERTGT && NOOP_ALT.get()[0]) { return "verdict from one target, other legal targets untried"; }
        if (NOOP_VISIBLE && touchesLibrary(sa)) { return "the result depends on hidden library cards"; }
        if (NOOP3 || (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect"))) {
            final String w = noVerdict3(sa);
            if (w != null) { NOOP3_CNT.incrementAndGet(0); return w; }
        }   // [FEAT9] ftab.fix.noop3 / DeltaRanker opt_spent_no_effect
        return null;
    }
    // ==== [FEAT9 11-27] -Dftab.fix.noop3=1 (with ftab.fix.noop; off by default; tag NOOPSKIP "(noop3: ...)" and DONOTHING ... (NOOP3);
    // shutdown line NOOP3). (a) FALSE POSITIVES: no verdict for an effect whose result is random (coin, die, clash, "at random"),
    // depends on other players' choices (votes, a choice made by an opponent / each player), or acts later (a delayed trigger,
    // an extra turn / phase, an effect card, the host leaving with a trigger that works from that zone, suspend) - the probe's
    // single resolution cannot show what it does (audit4: Stitch in Time 13, Plea for Power 4, All Hallow's Eve 5 drops).
    // (b) ACTIVATIONS: an activated ability of a permanent whose cost is more than mana (tap, sacrifice, discard, life ...) is
    // judged like a cast: a table unchanged after resolution except my resources (my tapped permanents, mana, life, the host
    // itself when it was sacrificed) is do-nothing. Effects that last until end of turn (pump, animate, protection, "can't be
    // blocked", any Duration$) get no verdict: they are not no-ops ====
    static final boolean NOOP3 = NOOP && BotConfig.CURRENT.fixNoop3();
    /** 0 no-verdict exemptions (random / choices / delayed / until end of turn), 1 activations judged, 2 activation do-nothing verdicts */
    static final java.util.concurrent.atomic.AtomicLongArray NOOP3_CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static {
        if (NOOP3) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("NOOP3 exempt=" + NOOP3_CNT.get(0) + " act_judged=" + NOOP3_CNT.get(1) + " act_donothing=" + NOOP3_CNT.get(2)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static boolean actCandidate(SpellAbility sa) {
        try {
            if (!(NOOP3 || rankerNoop()) || sa == null || !sa.isActivatedAbility() || sa.isManaAbility() || sa.isPwAbility() || sa.isSpell()) { return false; }
            final Card h = sa.getHostCard();
            if (h == null || !h.isInZone(ZoneType.Battlefield)) { return false; }
            return sa.getPayCosts() != null && (!sa.getPayCosts().isOnlyManaCost() || (rankerNoop() && sa.getApi() == ApiType.Attach));   // (equip onto the same creature)
        } catch (RuntimeException e) { return false; }
    }
    static String noVerdict3(SpellAbility sa) {
        try {
            final SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            final boolean act = sa.isActivatedAbility() && !sa.isSpell() && !sa.isPwAbility();   // (the host may have left as a cost)
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                final ApiType a = x.getApi();
                if (a == ApiType.FlipCoin || a == ApiType.RollDice || a == ApiType.Clash || a == ApiType.RollPlanarDice || x.hasParam("AtRandom") || x.hasParam("Random")) { return "noop3: random result"; }
                if (a == ApiType.Vote || a == ApiType.VillainousChoice || a == ApiType.TwoPiles || a == ApiType.MultiplePiles || a == ApiType.BidLife) { return "noop3: other players choose"; }
                if (x.hasParam("Chooser") && !"You".equals(x.getParam("Chooser"))) { return "noop3: other players choose"; }
                if ((a == ApiType.GenericChoice || a == ApiType.ChooseCard || a == ApiType.ChooseType || a == ApiType.ChooseColor || a == ApiType.ChooseNumber || a == ApiType.ChoosePlayer)
                    && x.hasParam("Defined") && !"You".equals(x.getParam("Defined"))) { return "noop3: other players choose"; }
                if ((a == ApiType.DelayedTrigger && NoopEot.isMultiTurnDelayed(x))
                    || (a == ApiType.Effect && NoopEot.isMultiTurnEffect(x))
                    || a == ApiType.AddTurn || a == ApiType.AddPhase || a == ApiType.ImmediateTrigger
                    || a == ApiType.Untap || a == ApiType.UntapAll || a == ApiType.BecomeMonarch || a == ApiType.TakeInitiative
                    || a == ApiType.Venture || a == ApiType.RingTemptsYou || a == ApiType.Goad || a == ApiType.MustBlock
                    || a == ApiType.ProtectionAll) { return "noop3: delayed/state effect"; }
                if (act && (a == ApiType.Pump || a == ApiType.PumpAll || a == ApiType.Animate || a == ApiType.AnimateAll || a == ApiType.Debuff || a == ApiType.Protection
                    || a == ApiType.ProtectionAll || a == ApiType.MustBlock || a == ApiType.Goad || x.hasParam("Duration"))) { return "noop3: lasts until end of turn"; }
            }
            final Card h = sa.getHostCard();
            if (h != null) {
                if (h.hasKeyword(Keyword.SUSPEND) || h.hasKeyword(Keyword.REBOUND) || h.hasKeyword(Keyword.FORETELL) || h.hasKeyword(Keyword.PLOT)) { return "noop3: delayed effect (keyword)"; }
                for (forge.game.trigger.Trigger t : h.getTriggers()) {
                    final String z = t.getParam("TriggerZones");
                    if (z != null && !z.contains("Battlefield")) { return "noop3: delayed effect (the host triggers from " + z + ")"; }
                }
            }
        } catch (RuntimeException e) { return "noop3: unreadable"; }
        return null;
    }
    // ==== end ftab.fix.noop3 (a) ====
    static boolean touchesLibrary(SpellAbility sa) {
        try {
            final SpellAbility root = sa == null ? null : (sa.getRootAbility() == null ? sa : sa.getRootAbility());
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                final ApiType a = x.getApi();
                if (a == ApiType.Scry || a == ApiType.Surveil || a == ApiType.RearrangeTopOfLibrary || a == ApiType.Dig || a == ApiType.DigMultiple
                    || a == ApiType.DigUntil || a == ApiType.PeekAndReveal || a == ApiType.Mill || a == ApiType.Explore) { return true; }
                if ((a == ApiType.ChangeZone || a == ApiType.ChangeZoneAll) && (String.valueOf(x.getParam("Origin")).contains("Library"))) { return true; }
            }
        } catch (RuntimeException e) { return true; }
        return false;
    }
    // ==== end FEAT4 noop round 2 ====
    static void noteTargets(SpellAbility s) {
        if (!NOOP) { return; }
        NOOP_ALT.get()[0] = false;
        try {   // [FEAT4] pertgt: a targeting slot with more legal candidates than it took
            for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                if (!x.usesTargeting() || x.getTargetRestrictions() == null || x.getTargets().isEmpty()) { continue; }
                int legal = 0;
                for (GameEntity e : x.getTargetRestrictions().getAllCandidates(x, false)) { if (x.canTarget(e)) { legal++; } }
                if (legal > x.getTargets().size()) { NOOP_ALT.get()[0] = true; }
            }
        } catch (RuntimeException e) { NOOP_ALT.get()[0] = true; }
        try {
            for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                if (!x.usesTargeting() || x.getTargetRestrictions() == null || !x.getTargets().isEmpty()) { continue; }
                for (GameEntity e : x.getTargetRestrictions().getAllCandidates(x, false)) {   // (the boolean is onlyNonCard)
                    if (x.canTarget(e)) { NOOP_NOTGT.get()[0] = true; return; }
                }
            }
        } catch (RuntimeException e) { NOOP_NOTGT.get()[0] = true; }
    }
    // ==== end ftab.fix.noop false positives ====
    static final int GO_SAMPLES = Integer.getInteger("ftab.fix.gosamples", 2);
    static final java.util.concurrent.atomic.AtomicLongArray GO_STAT = new java.util.concurrent.atomic.AtomicLongArray(5);
    /** [BATCH] 0 must-try lines kept past the budget, 1 X variants dropped by XVAR (printed on the SEARCHFIX line) */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(8);   // [FEAT2] 2 fix.first, 3 fix.trigtgt, 4 skip.safe, 5 blk4 searched
    static {
        if (GO_RERUN || MUST || NOOP || XVAR) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("SEARCHFIX gorerun_decisions=" + GO_STAT.get(0) + " gorerun_lines=" + GO_STAT.get(1) + " step_pick_no_values=" + GO_STAT.get(2) + " donothing=" + GO_STAT.get(4) + " must_lines=" + CNT.get(0) + " xvar_dropped=" + CNT.get(1)
                + " fix_first=" + CNT.get(2) + " fix_trigtgt=" + CNT.get(3) + " skip_safe=" + CNT.get(4) + " blk4_searched=" + CNT.get(5) + " blk_sym=" + CNT.get(6)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }

    static double ref(Decision.Opt o, double pPass, double pStop) { return "land".equals(o.k) ? pPass : pStop; }

    static double[] orderKeys(Decision d, double[] pa, double pPass, double pStop) {
        final double[] k = new double[d.opts.size()];
        System.arraycopy(pa, 0, k, 0, k.length);
        return k;
    }

    static java.util.Set<Integer> mustTry(List<Integer> order, Decision d, double[] pa, double pPass, double pStop, boolean ownMain) {
        final java.util.Set<Integer> out = new java.util.HashSet<>();
        if (!MUST || !ownMain) { return out; }
        for (int i : order) {
            if (out.size() >= MUST_MAX) { break; }
            final double r = ref(d.opts.get(i), pPass, pStop);
            if (pa[i] >= 0 && r > -0.5 && pa[i] - r >= MUST_MARGIN) { out.add(i); }
        }
        return out;
    }

    /** MUST (b): the option to play when fewer than two lines of an own-main decision got a value, or -1 (keep the search's) */
    static int noValuePick(Decision d, List<Double> s, String[] why, double[] pa, double pPass, double pStop, boolean ownMain, int legal) {
        if (!MUST || !ownMain || legal < 2) { return -1; }
        int valued = 0;
        for (int i = 0; i < d.opts.size() && i < s.size(); i++) { if (s.get(i) != null && why[i] == null) { valued++; } }
        if (valued >= 2) { return -1; }
        int bi = -1;
        double bq = MUST_MARGIN;
        for (int i = 1; i < d.opts.size(); i++) {
            if (why[i] != null || pa[i] < 0) { continue; }
            final double r = ref(d.opts.get(i), pPass, pStop);
            if (r <= -0.5) { continue; }
            if (pa[i] - r >= bq) { bq = pa[i] - r; bi = i; }
        }
        return bi;
    }

    static double prior(double vScale, double p, double pRef, double pPass, boolean land) {
        double v = PRIOR_W * vScale * (p - pRef);
        if (PRIOR_SURE > 0 && !land && pPass >= 0) { v += PRIOR_SURE * vScale * Math.max(0.0, (p - pPass) - 0.5); }
        return v;
    }
}

/**
 * [FEAT6 11-27] -Dftab.fix.noop2=1 (with ftab.fix.noop) DO-NOTHING, PER TARGET AND SPENT COMBAT EFFECTS (audit2 class 7):
 *  (a) a play whose line changed nothing but my own resources got no verdict when other legal targets existed (Dark Salvation
 *      X=0 on turn 1: "target player" had 4 choices). Now every other legal target of each targeting slot (up to
 *      ftab.fix.tgtall.max per slot, 24 casts in all; the other slots as the AI set them) is tried - cast and resolution only,
 *      no rest of the line - and when none of them changes anything either, the play is filtered as do-nothing. Any failure:
 *      no verdict.
 *  (b) the comparison ignores an effect created by the play whose only content is combat-damage replacement / prevention
 *      ("prevent all combat damage this turn") when the combat damage of this turn is already over (any step after combat
 *      damage): it can never apply.
 *  (c) a cast moves the option's host card, and the option's own SpellAbility (a variant made by Choice) is outside the memento:
 *      every later line of that option (the re-tries above, gorerun / seed2 re-runs) started with a host in the graveyard and
 *      no do-nothing check. Lines.option now puts the host back after each line. Tag DONOTHING ... (NOOP2 ...), NOOP2 counters.
 */
final class Noop2 {
    private Noop2() { }
    static final boolean ON = BotConfig.CURRENT.fixNoop2();
    static final ThreadLocal<boolean[]> RAW = ThreadLocal.withInitial(() -> new boolean[1]);
    static final ThreadLocal<boolean[]> PT = ThreadLocal.withInitial(() -> new boolean[1]);
    /** {slot index, target} forced on the next simulated cast (Lines.option) */
    static final ThreadLocal<Object[]> FORCE = new ThreadLocal<>();
    /** 0 per-target checks, 1 filtered by (a), 2 casts tried, 3 option hosts put back after a line */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(4);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("NOOP2 pertgt_checks=" + CNT.get(0) + " pertgt_filtered=" + CNT.get(1)
                + " casts_tried=" + CNT.get(2) + " hosts_put_back=" + CNT.get(3)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static void force(SpellAbility s) {
        final Object[] f = FORCE.get();
        int k = 0;
        for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
            if (!x.usesTargeting()) { continue; }
            if (k++ == (Integer) f[0]) {
                x.resetTargets();
                final GameEntity t = (GameEntity) f[1];
                if (x.canTarget(t)) { x.getTargets().add(t); }
                return;
            }
        }
    }
    /** null = some target changes something (or unknown); else the reason for the do-nothing verdict */
    static String allInert(Game game, Player me, RlController ctl, GameMemento mo, int j, SpellAbility sa, boolean[] broken) {
        CNT.incrementAndGet(0);
        try {
            final List<SpellAbility> slots = new ArrayList<>();
            final SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) { if (x.usesTargeting() && x.getTargetRestrictions() != null) { slots.add(x); } }
            if (slots.isEmpty() || slots.size() > 3) { return null; }
            int tried = 0;
            for (int k = 0; k < slots.size(); k++) {
                final SpellAbility x = slots.get(k);
                final List<GameObject> cand = new ArrayList<>();
                for (GameEntity e : x.getTargetRestrictions().getAllCandidates(x, false)) { if ((e instanceof Card || e instanceof Player) && x.canTarget(e)) { cand.add(e); } }
                if (cand.size() > TrigTgt.TGTALL_MAX) { TrigTgt.shortList2(me, x, cand); }
                for (GameObject t : cand) {
                    if (tried >= 24 || broken[0] || ctl.trialBroken) { return null; }
                    tried++;
                    CNT.incrementAndGet(2);
                    RAW.get()[0] = false;
                    FORCE.set(new Object[]{k, t});
                    Double v;
                    try { v = Lines.option(game, me, ctl, mo, j, sa, () -> 0.0, broken); }
                    finally { FORCE.remove(); }
                    if (v == null || !RAW.get()[0]) { return null; }
                }
            }
            CNT.incrementAndGet(1);
            return "none of " + tried + " legal target choices changes anything but my own resources";
        } catch (RuntimeException e) { return null; }
    }
    /** (b) an effect card whose only content is combat-damage replacement, while the combat damage of this turn is over */
    static boolean spentCombatEffect(Game g, Card c) {
        if (!ON) { return false; }
        try {
            if (!c.isImmutable() || c.getReplacementEffects().isEmpty() || !c.getStaticAbilities().isEmpty() || !c.getTriggers().isEmpty()) { return false; }
            for (forge.game.replacement.ReplacementEffect re : c.getReplacementEffects()) {
                if (!"True".equalsIgnoreCase(re.getParam("IsCombat"))) { return false; }
            }
            final PhaseHandler ph = g.getPhaseHandler();
            final boolean over = ph.getPhase() != null && ph.getPhase().isAfter(PhaseType.COMBAT_DAMAGE);
            return over;
        } catch (RuntimeException e) { return false; }
    }
}

// ==== end ftab.fix.optfree ====

// ==== [FEAT10 11-27] ftab.fix.noopeot: DO-NOTHING AT THE TURN END (audit5 classes 6 / 7: Prossh / Sylvan Safekeeper / Herald of
// Anguish sacrifices for a this-turn pump / shroud / -2/-2 that changed nothing, Arcane Lighthouse with no hexproof creature, Word
// of Seizing on an own untapped creature, Deflecting Palm with nothing to prevent). The do-nothing filter compares the table right
// after the play resolved, so an effect that lasts until end of turn always looks like a change (or gets no verdict). Here a
// play's line is compared with the PASS line at the first turn end (after the cleanup step, until-end-of-turn effects gone; both
// lines run on the same common random numbers): when the table is identical - every other player's life, poison, counters, hand,
// library size, graveyard, exile, command zone, every permanent they control (tapped state, power / toughness, counters,
// attachment, keywords), the stack - and on my side only my own resources differ (life lower, counters spent, cards gone from my
// hand / battlefield into my graveyard / exile or out of the game, my tapped permanents), the play did nothing this turn that
// lasted or changed a combat: it is dropped like any do-nothing play. Candidates: the do-nothing filter's (spells from hand /
// command zone, loyalty abilities, activations with a non-mana cost) plus every other non-mana activated ability of a
// permanent. No verdict when the line's single target choice proves nothing (another legal target exists), or the result is
// hidden or acts later (library looked at / moved, delayed triggers, extra turns / phases, random results, other players'
// choices, suspend, a host that triggers from another zone). Tag NOOPEOT (DONOTHING
// ... (NOOPEOT)); shutdown line NOOPEOT.
final class NoopEot {
    private NoopEot() { }
    static final boolean ON = SearchFix.NOOP && BotConfig.CURRENT.fixNoopEot();
    /** 0 lines compared, 1 do-nothing verdicts, 2 no verdict (exempt), 3 no table (line cut / game over / no PASS table) */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(4);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("NOOPEOT compared=" + CNT.get(0) + " donothing=" + CNT.get(1) + " exempt=" + CNT.get(2) + " no_table=" + CNT.get(3)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static final ThreadLocal<boolean[]> ARM = ThreadLocal.withInitial(() -> new boolean[1]);
    static final ThreadLocal<T> CUR = new ThreadLocal<>();

    static final class T {
        final List<int[]> life = new ArrayList<>();             // per player: life, poison, library size
        final List<Map<String, Integer>> ctr = new ArrayList<>();
        final List<java.util.Set<Integer>> hand = new ArrayList<>(), gy = new ArrayList<>(), ex = new ArrayList<>(), cmd = new ArrayList<>();
        final Map<Integer, String> bf = new HashMap<>();        // card id -> controller index | state (tapped separately)
        final Map<Integer, Boolean> tapped = new HashMap<>();
        int stack;
    }

    /** a play worth judging at the turn end */
    static boolean candidate(Player me, SpellAbility sa) {
        final boolean active = ON || (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect"));
        if (!active || sa == null || sa.getHostCard() == null || sa.isLandAbility() || sa.isManaAbility()) { return false; }
        if (SearchFix.noopCandidate(me, sa)) { return true; }
        return sa.isActivatedAbility() && !sa.isSpell() && sa.getHostCard().isInZone(ZoneType.Battlefield);
    }
    static void arm() { ARM.get()[0] = true; CUR.remove(); }
    static T take() { ARM.get()[0] = false; final T t = CUR.get(); CUR.remove(); return t; }
    /** called at a line's first turn end (Lines.toEndOfTurn) */
    static void capture(Game g) {
        if (!ARM.get()[0] || CUR.get() != null) { return; }
        try { CUR.set(snap(g)); } catch (RuntimeException e) { /* no table: no verdict */ }
    }
    static java.util.Set<Integer> ids(Player p, ZoneType z) {
        final java.util.Set<Integer> s = new java.util.HashSet<>();
        for (Card c : p.getCardsIn(z)) { s.add(c.getId()); }
        return s;
    }
    static T snap(Game g) {
        final T t = new T();
        final List<Player> ps = g.getRegisteredPlayers();
        for (Player p : ps) {
            t.life.add(new int[]{p.getLife(), p.getPoisonCounters(), p.getCardsIn(ZoneType.Library).size(), p.hasLost() ? 1 : 0});
            final Map<String, Integer> m = new java.util.TreeMap<>();
            try { for (CounterType ct : p.getCounters().elementSet()) { m.put(String.valueOf(ct), p.getCounters().count(ct)); } } catch (RuntimeException e) { m.put("?", 1); }
            t.ctr.add(m);
            t.hand.add(ids(p, ZoneType.Hand)); t.gy.add(ids(p, ZoneType.Graveyard)); t.ex.add(ids(p, ZoneType.Exile)); t.cmd.add(ids(p, ZoneType.Command));
        }
        for (Card c : g.getCardsIn(ZoneType.Battlefield)) {
            final StringBuilder o = new StringBuilder();
            o.append(ps.indexOf(c.getController())).append('|').append(c.getName());
            if (c.isCreature()) { o.append(" c").append(c.getNetPower()).append('/').append(c.getNetToughness()); }
            o.append(" k").append(c.getCounters());
            if (c.isPlaneswalker()) { o.append(" w").append(c.getCurrentLoyalty()); }
            if (c.getClassLevel() > 0) { o.append(" cl").append(c.getClassLevel()); }
            final GameEntity at = c.getAttachedTo();
            if (at != null) { o.append(" a").append(at.getId()); }
            o.append(" kw").append(c.getKeywords().size()).append(c.isFaceDown() ? " fd" : "").append(c.isPhasedOut() ? " ph" : "").append(c.isGoaded() ? " gd" : "");
            t.bf.put(c.getId(), o.toString());
            t.tapped.put(c.getId(), c.isTapped());
        }
        t.stack = g.getStack().size();
        return t;
    }

    /** null = the line's table differs from the PASS line's in something other than my own resources; else the do-nothing reason */
    static String same(T pass, T line, int me) {
        if (pass == null || line == null || pass.life.size() != line.life.size() || pass.stack != line.stack) { return null; }
        final java.util.Set<Integer> myGone = new java.util.HashSet<>();   // my cards the line no longer has in hand / on the battlefield
        for (int i = 0; i < pass.life.size(); i++) {
            final int[] a = pass.life.get(i), b = line.life.get(i);
            if (a[1] != b[1] || a[2] != b[2] || a[3] != b[3]) { return null; }
            if (i != me) {
                if (a[0] != b[0] || !pass.ctr.get(i).equals(line.ctr.get(i)) || !pass.hand.get(i).equals(line.hand.get(i)) || !pass.gy.get(i).equals(line.gy.get(i))
                    || !pass.ex.get(i).equals(line.ex.get(i)) || !pass.cmd.get(i).equals(line.cmd.get(i))) { return null; }
                continue;
            }
            if (b[0] > a[0]) { return null; }
            for (Map.Entry<String, Integer> e : line.ctr.get(i).entrySet()) { if (e.getValue() > pass.ctr.get(i).getOrDefault(e.getKey(), 0)) { return null; } }
            if (!pass.hand.get(i).containsAll(line.hand.get(i)) || !line.cmd.get(i).equals(pass.cmd.get(i))) { return null; }
            for (Integer id : pass.hand.get(i)) { if (!line.hand.get(i).contains(id)) { myGone.add(id); } }
        }
        final String meTag = me + "|";
        for (Map.Entry<Integer, String> e : pass.bf.entrySet()) {
            final String lv = line.bf.get(e.getKey());
            final boolean mine = e.getValue().startsWith(meTag);
            if (lv == null) { if (mine) { myGone.add(e.getKey()); continue; } return null; }
            if (!lv.equals(e.getValue())) { return null; }
            if (!mine && !line.tapped.get(e.getKey()).equals(pass.tapped.get(e.getKey()))) { return null; }
        }
        for (Integer id : line.bf.keySet()) { if (!pass.bf.containsKey(id)) { return null; } }
        // my graveyard / exile: the line may hold more, only cards that left my hand / battlefield
        for (java.util.Set<Integer>[] z : new java.util.Set[][]{{pass.gy.get(me), line.gy.get(me)}, {pass.ex.get(me), line.ex.get(me)}}) {
            if (!z[1].containsAll(z[0])) { return null; }
            for (Integer id : z[1]) { if (!z[0].contains(id) && !myGone.contains(id)) { return null; } }
        }
        return myGone.isEmpty() ? "the table at the turn end equals the PASS line's" : "the table at the turn end equals the PASS line's, minus " + myGone.size() + " of my cards";
    }

    /** True when the PASS line itself already played/activated/changed the option's host card compared to root (so PASS == option at EOT is deferral, not a do-nothing play). */
    static boolean passUsedHost(T root, T pass, int hostId, int me) {
        if (root == null || pass == null || hostId < 0) { return false; }
        if (root.bf.containsKey(hostId)) {
            return !java.util.Objects.equals(root.bf.get(hostId), pass.bf.get(hostId))
                || !java.util.Objects.equals(root.tapped.get(hostId), pass.tapped.get(hostId));
        }
        if (me >= 0 && me < root.hand.size() && me < pass.hand.size() && root.hand.get(me).contains(hostId)) {
            return !pass.hand.get(me).contains(hostId);
        }
        return false;
    }

    /** no verdict: the result is hidden, random, chosen by others, or acts after this turn */
    static String exempt(SpellAbility sa) { return exempt(sa, false); }

    static String exempt(SpellAbility sa, boolean oppNonCombatEmptyStack) {
        try {
            if (SearchFix.touchesLibrary(sa)) { return "library"; }
            final SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                final ApiType a = x.getApi();
                final boolean sameTurnTrick = oppNonCombatEmptyStack
                        && (a == ApiType.Pump || a == ApiType.PumpAll || a == ApiType.Protection || a == ApiType.ProtectionAll)
                        && !isMultiTurnEffect(x);
                // the line tried ONE target; another legal target may do something (audit1's Fell the Mighty false positive)
                if (!sameTurnTrick && x.usesTargeting() && x.getTargetRestrictions() != null) {
                    int legal = 0;
                    for (GameEntity e : x.getTargetRestrictions().getAllCandidates(x, false)) { if (x.canTarget(e) && ++legal > 1) { return "other legal targets untried"; } }
                }
                if (a == ApiType.FlipCoin || a == ApiType.RollDice || a == ApiType.Clash || a == ApiType.RollPlanarDice || x.hasParam("AtRandom") || x.hasParam("Random")) { return "random"; }
                if (a == ApiType.Vote || a == ApiType.VillainousChoice || a == ApiType.TwoPiles || a == ApiType.MultiplePiles || a == ApiType.BidLife) { return "others choose"; }
                if (x.hasParam("Chooser") && !"You".equals(x.getParam("Chooser"))) { return "others choose"; }
                if (a == ApiType.DelayedTrigger && isMultiTurnDelayed(x)) { return "delayed"; }
                if (a == ApiType.AddTurn || a == ApiType.AddPhase
                    || a == ApiType.BecomeMonarch || a == ApiType.TakeInitiative || a == ApiType.Venture || a == ApiType.RingTemptsYou
                    || a == ApiType.Goad || a == ApiType.MustBlock || a == ApiType.ProtectionAll) { return "delayed"; }
                if (a == ApiType.Effect && isMultiTurnEffect(x)) { return "delayed"; }
            }
            final Card h = sa.getHostCard();
            if (h != null) {
                if (h.hasKeyword(Keyword.SUSPEND) || h.hasKeyword(Keyword.REBOUND) || h.hasKeyword(Keyword.FORETELL) || h.hasKeyword(Keyword.PLOT)) { return "delayed keyword"; }
                for (forge.game.trigger.Trigger t : h.getTriggers()) {
                    final String z = t.getParam("TriggerZones");
                    if (z != null && !z.contains("Battlefield")) { return "host triggers from " + z; }
                }
            }
        } catch (RuntimeException e) { return "unreadable"; }
        return null;
    }

    static boolean isMultiTurnEffect(SpellAbility x) {
        if (x == null) { return false; }
        final String dur = x.getParam("Duration");
        return dur != null && (dur.contains("Next") || "Permanent".equalsIgnoreCase(dur));
    }

    static boolean isMultiTurnDelayed(SpellAbility x) {
        if (x == null) { return false; }
        if ("True".equalsIgnoreCase(x.getParam("ThisTurn"))) { return false; }
        final String dur = x.getParam("Duration");
        if (dur != null) {
            if ("UntilEndOfTurn".equalsIgnoreCase(dur) || "EndOfTurn".equalsIgnoreCase(dur) || "EndOfCombat".equalsIgnoreCase(dur)) { return false; }
            if (dur.contains("Next") || "Permanent".equalsIgnoreCase(dur)) { return true; }
        }
        return !"Cleanup".equalsIgnoreCase(x.getParam("Phase"));
    }
}

/**
 * [FEAT6 11-27] -Dftab.fix.dblblk=1 DOUBLE BLOCKS: block plans offered only single blockers per attacker (no answer to a menace
 * attacker, no gang block of a big creature). For every attacker that no single one of my untapped blockers can block alone
 * (menace and the like) or kill alone (its damage < the attacker's lethal damage, or the attacker has first strike / is
 * indestructible-free check left to the line), pairs of my creatures that can each block it are added as plans (the Forge
 * AI's other blocks kept), pairs whose damage together kills it first, then the cheapest pair (sum of Forge's creature
 * evaluation); at most ftab.fix.dblblk.max (6) pairs per attacker and 12 in all. The line values them like any plan. Tag DBLBLK.
 */
/**
 * [FEAT8 11-27] -Dftab.fix.cache=1 CACHED ANSWERS (tag CACHEFIX; shutdown line CACHEFIX). Three spells that did
 * nothing in audit3 were answered from the per-window memo, which never runs the do-nothing filter; one memo entry was stale
 * because its signature (priorityStateSig) carried only "has a creature" per player, so a creature entering next to another
 * one (Seedborn Muse beside Kadena) left it unchanged. (1) The memo and turnpass signatures include every player's creatures
 * and planeswalkers (id, tapped, power / toughness or loyalty). (2) A memo entry is stored only after a search that said PASS:
 * a memo hit now answers PASS (before, the cached values were re-scored with fresh step priors and could pick a play the
 * filter never saw). (3) The turn plan does not play non-permanent spells (instants / sorceries): they get a fresh search, so
 * the do-nothing filter sees them. The turnpass reuse answers PASS only, which can do nothing by definition.
 */
final class CacheFix {
    private CacheFix() { }
    static final boolean ON = BotConfig.CURRENT.fixCache();
    /** 0 memo answers turned to PASS, 1 plan casts refused (non-permanent) */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("CACHEFIX memo_to_pass=" + CNT.get(0) + " plan_refused_nonpermanent=" + CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static String board(Game g) {
        final StringBuilder sb = new StringBuilder("|B");
        for (Player p : g.getPlayers()) {
            final java.util.TreeMap<Integer, String> m = new java.util.TreeMap<>();
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (c.isLand()) { continue; }
                m.put(c.getId(), (c.isTapped() ? "T" : "U") + (c.isCreature() ? c.getNetPower() + "/" + c.getNetToughness() : "") + (c.isPlaneswalker() ? "pw" + c.getCurrentLoyalty() : ""));
            }
            sb.append(p.getId()).append(m);
        }
        return sb.toString();
    }
    static boolean nonPermanent(SpellAbility sa) {
        try { return sa.isSpell() && sa.getHostCard() != null && !sa.getHostCard().isPermanent(); } catch (RuntimeException e) { return true; }
    }
    static int memoPass(Game game, Player me, Decision d, int best) {
        CNT.incrementAndGet(0);
        System.out.println("CACHEFIX memo seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " " + game.getPhaseHandler().getPhase()
            + " " + d.opts.get(best).n + " -> PASS (the search that stored this entry said PASS)");
        return 0;
    }
}

/**
 * [FEAT4 11-27] ELIMINATION ARITHMETIC for attack plans (general, no card knowledge). afterBlocks: the damage a group of
 * attackers still deals to defender q after q's untapped creatures that can block each stop one attacker, the biggest attacker
 * that blocker can block first (a blocked trampler still deals its power minus the blocker's toughness; double strike counts
 * twice; menace and tricks are ignored). Used by the decision log's lethal_on note and by -Dftab.fix.lethal=1 (the
 * elimination tie-break in Tab.planAttack0, margin ftab.fix.lethal.margin, default 0.05; tag LETHAL).
 */
final class Lethal {
    private Lethal() { }
    static final boolean ON = BotConfig.CURRENT.fixLethal();
    static final double MARGIN = BotConfig.CURRENT.fixLethalMargin();

    static int dmg(Card c) { return Math.max(0, c.getNetCombatDamage()) * (c.hasKeyword(Keyword.DOUBLE_STRIKE) ? 2 : 1); }

    static int afterBlocks(Player q, List<Card> attackers) {
        if (q == null || !q.canLoseLife() || q.cantLose()) { return 0; }
        try {
            final List<Card> atk = new ArrayList<>(attackers);
            atk.sort((a, b) -> Integer.compare(dmg(b), dmg(a)));
            final boolean[] blocked = new boolean[atk.size()];
            final int[] through = new int[atk.size()];
            for (int i = 0; i < atk.size(); i++) { through[i] = dmg(atk.get(i)); }
            final List<Card> blockers = new ArrayList<>();
            for (Card b : q.getCreaturesInPlay()) { if (!b.isTapped() && CombatUtil.canBlock(b, true)) { blockers.add(b); } }
            blockers.sort((a, b) -> Integer.compare(b.getNetToughness(), a.getNetToughness()));
            final int ex = EXACT && blockers.size() <= 8 && !atk.isEmpty() ? exact(atk, blockers, through.clone()) : -1;   // [FEAT6] ftab.fix.lethal2
            for (Card b : blockers) {
                for (int i = 0; i < atk.size(); i++) {
                    if (blocked[i]) { continue; }
                    boolean can;
                    try { can = CombatUtil.canBlock(atk.get(i), b, true); } catch (RuntimeException e) { can = true; }
                    if (!can) { continue; }
                    blocked[i] = true;
                    final int soak = atk.get(i).hasKeyword(Keyword.DEATHTOUCH) ? 1 : Math.max(0, b.getNetToughness());
                    through[i] = atk.get(i).hasKeyword(Keyword.TRAMPLE) ? Math.max(0, dmg(atk.get(i)) - soak) : 0;
                    break;
                }
            }
            int t = 0;
            for (int x : through) { t += x; }
            final int gain = L3 ? lifelinkGain(atk, blockers) : 0;   // [FEAT8] ftab.fix.lethal3: lifelink blockers gain the defender life
            if (ex >= 0) { EX_CNT.incrementAndGet(0); if (ex != t) { EX_CNT.incrementAndGet(1); } return Math.max(0, ex - gain); }   // [FEAT6] ftab.fix.lethal2
            return Math.max(0, t - gain);
        } catch (RuntimeException e) { return 0; }
    }

    // ==== [FEAT6 11-27] -Dftab.fix.lethal2=1: the blockers are assigned to stop the MOST damage (exact for up to 8 blockers,
    // one attacker each), not greedily by toughness (a reach blocker spent on the biggest ground attacker let a flyer through:
    // audit2 1017 #844 noted 5 after blocks where 3 was right) ====
    static final boolean EXACT = BotConfig.CURRENT.fixLethal2();
    /** 0 exact assignments, 1 that differ from the greedy one (shutdown line LETHAL2) */
    static final java.util.concurrent.atomic.AtomicLongArray EX_CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (EXACT) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("LETHAL2 exact=" + EX_CNT.get(0) + " differs_from_greedy=" + EX_CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static int exact(List<Card> atk, List<Card> blockers, int[] full) {
        final int n = atk.size(), m = blockers.size();
        // menace: one blocker does not stop the attacker. With a menace attacker on a small board every assignment is tried with
        // the number of blockers each attacker needs (Merchant of Venom 10/10 menace + a 5/5 into two blockers at 5 life read
        // "after blocks 0" and the 10/10 was sent alone)
        boolean menace = false;
        for (Card c : atk) { menace |= c.hasKeyword(Keyword.MENACE); }
        if (menace && n <= 6 && m <= 6) {
            final int[][] soak = new int[m][n];
            for (int j = 0; j < m; j++) {
                for (int i = 0; i < n; i++) {
                    boolean can;
                    try { can = CombatUtil.canBlock(atk.get(i), blockers.get(j), true); } catch (RuntimeException e) { can = true; }
                    soak[j][i] = !can ? -1 : atk.get(i).hasKeyword(Keyword.DEATHTOUCH) ? 1 : Math.max(0, blockers.get(j).getNetToughness());
                }
            }
            int tot0 = 0;
            for (int x : full) { tot0 += x; }
            return tot0 - bestMenace(atk, soak, full, 0, new int[n], new int[n]);
        }

        final int[][] stop = new int[m][n];   // damage stopped when blocker j blocks attacker i (-1 = cannot block it)
        for (int j = 0; j < m; j++) {
            for (int i = 0; i < n; i++) {
                boolean can;
                try { can = CombatUtil.canBlock(atk.get(i), blockers.get(j), true); } catch (RuntimeException e) { can = true; }
                final int soak = atk.get(i).hasKeyword(Keyword.DEATHTOUCH) ? 1 : Math.max(0, blockers.get(j).getNetToughness());
                stop[j][i] = !can ? -1 : atk.get(i).hasKeyword(Keyword.TRAMPLE) ? Math.min(full[i], soak) : full[i];
            }
        }
        int tot = 0;
        for (int x : full) { tot += x; }
        return tot - best(stop);
    }
    /** the most damage the blockers can stop: blocker j joins any attacker it can block (several per attacker allowed); an
     *  attacker is stopped only with enough blockers (2 with menace), trample damage beyond the blockers' toughness goes through */
    private static int bestMenace(List<Card> atk, int[][] soak, int[] full, int j, int[] cnt, int[] sum) {
        if (j >= soak.length) {
            int stopped = 0;
            for (int i = 0; i < cnt.length; i++) {
                if (cnt[i] < (atk.get(i).hasKeyword(Keyword.MENACE) ? 2 : 1)) { continue; }
                stopped += atk.get(i).hasKeyword(Keyword.TRAMPLE) ? Math.min(full[i], sum[i]) : full[i];
            }
            return stopped;
        }
        int b = bestMenace(atk, soak, full, j + 1, cnt, sum);
        for (int i = 0; i < cnt.length; i++) {
            if (soak[j][i] < 0) { continue; }
            cnt[i]++; sum[i] += soak[j][i];
            b = Math.max(b, bestMenace(atk, soak, full, j + 1, cnt, sum));
            cnt[i]--; sum[i] -= soak[j][i];
        }
        return b;
    }
    // Each blocker can stop one attacker. The caller limits the exact search to
    // eight blockers, so the table has at most 256 entries even on a wide attack.
    static int best(int[][] stop) {
        if (stop.length == 0) { return 0; }
        final int[] saved = new int[1 << stop.length];
        for (int i = 0; i < stop[0].length; i++) {
            // saved[mask] is the most damage preventable with these blockers.
            // Descending order keeps smaller masks on the previous attacker.
            for (int mask = saved.length - 1; mask > 0; mask--) {
                int best = saved[mask]; // leave this attacker unblocked
                for (int bits = mask; bits != 0; bits &= bits - 1) {
                    final int j = Integer.numberOfTrailingZeros(bits);
                    final int damage = stop[j][i];
                    if (damage > 0) { best = Math.max(best, damage + saved[mask ^ (1 << j)]); }
                }
                saved[mask] = best;
            }
        }
        return saved[saved.length - 1];
    }
    // ==== end ftab.fix.lethal2 ====

    // ==== [FEAT8 11-27] -Dftab.fix.lethal3=1 (off by default; tag LETHAL3; shutdown line LETHAL3): (a) attack plans: the all-in plan
    // at a killable opponent is no longer dropped when another plan used the same attackers at another defender (audit3 1015
    // #468: the note named S0, no plan attacked S0); (b) the SMALLEST lethal plan per killable opponent - attackers added
    // biggest first until the damage after that opponent's blocks reaches its life, the rest stay home as blockers; (c) the
    // lethal estimate (afterBlocks: notes, LETHAL tie-break, kills) subtracts the life the defender's lifelink blockers would gain
    // (the m biggest untapped lifelink blockers that can block one of the m attackers) ====
    static final boolean L3 = BotConfig.CURRENT.fixLethal3();
    /** 0 smallest-lethal plans added, 1 lifelink corrections */
    static final java.util.concurrent.atomic.AtomicLongArray L3_CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (L3) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("LETHAL3 smallest_plans=" + Lethal.L3_CNT.get(0) + " lifelink_corrections=" + Lethal.L3_CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static int lifelinkGain(List<Card> atk, List<Card> blockers) {
        final List<Integer> g = new ArrayList<>();
        for (Card b : blockers) {
            if (!b.hasKeyword(Keyword.LIFELINK) || b.getNetCombatDamage() <= 0) { continue; }
            boolean any = false;
            for (Card a : atk) { try { any |= CombatUtil.canBlock(a, b, true); } catch (RuntimeException e) { any = true; } }
            if (any) { g.add(b.getNetCombatDamage()); }
        }
        if (g.isEmpty()) { return 0; }
        g.sort(java.util.Collections.reverseOrder());
        int s = 0;
        for (int i = 0; i < g.size() && i < atk.size(); i++) { s += g.get(i); }
        L3_CNT.incrementAndGet(1);
        return s;
    }
    /** the smallest lethal subset of an all-in plan at q (biggest attackers first), or null when it is the whole plan / none */
    static Map<Card, GameEntity> smallest(Player q, Map<Card, GameEntity> all) {
        try {
            final List<Card> cs = new ArrayList<>(all.keySet());
            cs.sort((a, b) -> Integer.compare(dmg(b), dmg(a)));
            final List<Card> sub = new ArrayList<>();
            for (Card c : cs) {
                sub.add(c);
                if (afterBlocks(q, sub) >= q.getLife()) {
                    if (sub.size() >= cs.size()) { return null; }
                    final Map<Card, GameEntity> m = new LinkedHashMap<>();
                    for (Card x : sub) { m.put(x, q); }
                    return m;
                }
            }
        } catch (RuntimeException e) { /* none */ }
        return null;
    }
    // ==== end ftab.fix.lethal3 ====
    /** the opponents a plan (attacker id -> defender) eliminates after their possible blocks */
    static List<String> kills(Player me, Combat combat, List<Card> poss, Map<Integer, GameEntity> plan) {
        final List<String> out = new ArrayList<>();
        if (plan == null || plan.isEmpty()) { return out; }
        for (GameEntity ge : combat.getDefenders()) {
            if (!(ge instanceof Player) || !Pod.isOpp(me, (Player) ge) || ((Player) ge).hasLost()) { continue; }
            final Player q = (Player) ge;
            final List<Card> at = new ArrayList<>();
            for (Card c : poss) { if (plan.get(c.getId()) == ge) { at.add(c); } }
            if (!at.isEmpty() && q.getLife() > 0 && afterBlocks(q, at) >= q.getLife()) { out.add(q.getName()); }
        }
        return out;
    }
}

/**
 * [FEAT9 11-27] -Dftab.fix.split=1 SPLIT ATTACKS (tag SPLIT; shutdown line SPLIT). Attack plans used to send the
 * whole army at one defender (all-in, smallest lethal, open defender), never part at each opponent (audit4 1003 #645: Okaun alone
 * at S1 while S3 at 2 life with three blockers died to the rest). New candidates, for each ordered pair of living opponents
 * (q1, q2): the attackers able to hit q1 are added SMALLEST first until the damage after q1's possible blocks
 * (Lethal.afterBlocks) reaches q1's life - just enough to eliminate q1 - and the rest attack q2; and, per unordered pair, the
 * even split (biggest first, each attacker to the side with less damage so far). At most ftab.fix.split.max (4) candidates.
 * The look-ahead values them like every other plan.
 */
final class Split {
    private Split() { }
    static final boolean ON = BotConfig.CURRENT.fixSplit();
    static final int MAX = Integer.parseInt(System.getProperty("ftab.fix.split.max", "4"));
    static final boolean EVEN = "1".equals(System.getProperty("ftab.fix.split.even", "0"));
    /** 0 candidates added, 1 attack decisions with a split candidate, 2 split plans chosen, 3 [FEAT10] split2: attackers kept home */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(4);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("SPLIT candidates=" + CNT.get(0) + " decisions=" + CNT.get(1) + " chosen=" + CNT.get(2) + (Split.SAFE ? " split2_kept_home=" + CNT.get(3) : "")))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static boolean can(Card c, Player q) {
        // Forge evaluates goad against this defender, including legal alternatives.
        // Removing the attacker entirely can invalidate an otherwise legal split.
        try { return CombatUtil.canAttack(c, q); } catch (RuntimeException e) { return false; }
    }
    static List<Map<Card, GameEntity>> plans(Player me, Combat combat, List<Card> poss) {
        final List<Map<Card, GameEntity>> out = new ArrayList<>();
        try {
            final List<Player> opp = new ArrayList<>();
            for (GameEntity ge : combat.getDefenders()) {
                if (ge instanceof Player && Pod.isOpp(me, (Player) ge) && !((Player) ge).hasLost() && ((Player) ge).getLife() > 0) { opp.add((Player) ge); }
            }
            if (opp.size() < 2 || poss.size() < 2) { return out; }
            final Set<String> seen = new HashSet<>();
            // (a) just enough to eliminate q1, the rest at q2
            for (Player q1 : opp) {
                for (Player q2 : opp) {
                    if (q1 == q2 || out.size() >= MAX) { continue; }
                    final List<Card> c1 = new ArrayList<>();
                    for (Card c : poss) { if (can(c, q1) && Lethal.dmg(c) > 0) { c1.add(c); } }
                    c1.sort((a, b) -> Integer.compare(Lethal.dmg(a), Lethal.dmg(b)));
                    final List<Card> sub = new ArrayList<>();
                    boolean lethal = false;
                    for (Card c : c1) { sub.add(c); if (Lethal.afterBlocks(q1, sub) >= q1.getLife()) { lethal = true; break; } }
                    if (!lethal) { continue; }
                    final Map<Card, GameEntity> v = new LinkedHashMap<>();
                    int rest = 0;
                    for (Card c : poss) {
                        if (sub.contains(c)) { v.put(c, q1); }
                        else if (can(c, q2) && !(SAFE && eaten(c, q2))) { v.put(c, q2); rest++; }   // [FEAT10] ftab.fix.split2: no free kill at q2
                    }
                    if (rest == 0) { continue; }
                    if (seen.add(key(v))) { out.add(v); }
                }
            }
            // (b) the even split, per unordered pair (ftab.fix.split.even=1; default off: it sent pos_1004_a4s143's Drowner into
            // the known T'Challa blocker, pass -> fail)
            for (int i = 0; EVEN && i < opp.size(); i++) {
                for (int j = i + 1; j < opp.size(); j++) {
                    if (out.size() >= MAX) { break; }
                    final Player q1 = opp.get(i), q2 = opp.get(j);
                    final List<Card> cs = new ArrayList<>(poss);
                    cs.sort((a, b) -> Integer.compare(Lethal.dmg(b), Lethal.dmg(a)));
                    final Map<Card, GameEntity> v = new LinkedHashMap<>();
                    int d1 = 0, d2 = 0, n1 = 0, n2 = 0;
                    for (Card c : cs) {
                        if (Lethal.dmg(c) <= 0) { continue; }
                        final boolean a1 = can(c, q1), a2 = can(c, q2);
                        if (a1 && (!a2 || d1 <= d2)) { v.put(c, q1); d1 += Lethal.dmg(c); n1++; }
                        else if (a2) { v.put(c, q2); d2 += Lethal.dmg(c); n2++; }
                    }
                    if (n1 == 0 || n2 == 0) { continue; }
                    if (seen.add(key(v))) { out.add(v); }
                }
            }
        } catch (RuntimeException e) { /* none */ }
        if (!out.isEmpty()) { CNT.addAndGet(0, out.size()); CNT.incrementAndGet(1); }
        return out;
    }
    // ==== [FEAT10 11-27] -Dftab.fix.split2 (with ftab.fix.split; tag SPLIT2 in the shutdown line SPLIT): audit5 1003 #339 - the
    // "rest" of a split attack sent the commander and two creatures into q2's untapped 8/8 and 11/11. The split candidate now sends
    // at the second opponent only attackers that none of its untapped creatures would kill for free in a single block (the
    // look-ahead's own block test Lines.eats: the attacker dies, the blocker lives); the others stay home. The search still
    // chooses between the candidates ====
    static final boolean SAFE = ON && BotConfig.CURRENT.fixSplit2();
    static boolean eaten(Card a, Player q) {
        try {
            for (Card bl : q.getCreaturesInPlay()) {
                if (!bl.isTapped() && CombatUtil.canBlock(a, bl) && Lines.eats(bl, a)) { CNT.incrementAndGet(3); return true; }
            }
        } catch (RuntimeException e) { return false; }
        return false;
    }
    // ==== end ftab.fix.split2 ====
    static String key(Map<Card, GameEntity> v) {
        final List<String> k = new ArrayList<>();
        for (Map.Entry<Card, GameEntity> e : v.entrySet()) { k.add(e.getKey().getId() + ">" + (e.getValue() instanceof Player ? ((Player) e.getValue()).getId() : -1)); }
        java.util.Collections.sort(k);
        return k.toString();
    }
    static void chosen(Player me, Game game, Map<Integer, GameEntity> best, String label) {
        final Set<Player> at = new HashSet<>();
        for (GameEntity g : best.values()) { if (g instanceof Player && Pod.isOpp(me, (Player) g)) { at.add((Player) g); } }
        if (at.size() < 2) { return; }
        CNT.incrementAndGet(2);
        System.out.println("SPLIT chosen seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " " + label);
    }
}

final class DblBlk {
    private DblBlk() { }
    static final boolean ON = BotConfig.CURRENT.fixDblblk();
    static final int MAXA = Integer.getInteger("ftab.fix.dblblk.max", 6);
    static final java.util.concurrent.atomic.AtomicLong N = new java.util.concurrent.atomic.AtomicLong();
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("DBLBLK pair_plans=" + N.get()))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static boolean menaceLike(Card a) {
        return a.hasKeyword(Keyword.MENACE) || a.hasStartOfKeyword("CantBeBlockedByAmount LT2") || a.hasStartOfKeyword("CantBeBlockedByAmount LT3");
    }
    static void add(List<Map<Card, Card>> cands, Map<Card, Card> aiCards, List<Card> attackers, List<Card> mine, Combat combat) {
        try {
            int total = 0;
            for (Card a : attackers) {
                final List<Card> can = new ArrayList<>();
                for (Card b : mine) { if (CombatUtil.canBlock(a, b, combat)) { can.add(b); } }
                if (can.size() < 2) { continue; }
                final int need = Math.max(1, a.getLethalDamage());
                boolean single = false;
                for (Card b : can) { if (Math.max(0, b.getNetCombatDamage()) >= need) { single = true; break; } }
                final boolean menace = menaceLike(a);
                if (single && !menace) { continue; }
                final List<Card[]> pairs = new ArrayList<>();
                for (int i = 0; i < can.size(); i++) { for (int j = i + 1; j < can.size(); j++) { pairs.add(new Card[]{can.get(i), can.get(j)}); } }
                pairs.sort((p, q) -> {
                    final boolean kp = Math.max(0, p[0].getNetCombatDamage()) + Math.max(0, p[1].getNetCombatDamage()) >= need;
                    final boolean kq = Math.max(0, q[0].getNetCombatDamage()) + Math.max(0, q[1].getNetCombatDamage()) >= need;
                    if (kp != kq) { return kp ? -1 : 1; }
                    return Integer.compare(ev(p[0]) + ev(p[1]), ev(q[0]) + ev(q[1]));
                });
                int k = 0;
                for (Card[] pr : pairs) {
                    if (k >= MAXA || total >= 12) { break; }
                    final Map<Card, Card> v = new LinkedHashMap<>(aiCards);
                    v.put(pr[0], a);
                    v.put(pr[1], a);
                    cands.add(v);
                    k++; total++;
                }
                if (k > 0) {
                    N.addAndGet(k);
                    System.out.println("DBLBLK " + a.getName() + (menace ? " (menace)" : " (no single blocker kills it)") + ": " + k + " pair plans");
                }
            }
        } catch (RuntimeException e) { System.out.println("DBLBLK error " + e); }
    }
    static int ev(Card c) { try { return forge.ai.ComputerUtilCard.evaluateCreature(c); } catch (RuntimeException e) { return 0; } }
}
