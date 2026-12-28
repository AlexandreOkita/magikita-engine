package rl.play;

import com.google.common.collect.Multimap;
import com.google.common.collect.Table;
import com.google.common.eventbus.Subscribe;
import forge.ai.ComputerUtil;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.GameRules;
import forge.game.Match;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.combat.AttackingBand;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.event.GameEventTurnEnded;
import forge.game.event.GameEventTurnPhase;
import forge.game.keyword.Keyword;
import forge.game.phase.Phase;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetChoices;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * [FTAB 2026-11-13] Combat lines on the live game (the vehicle FAI measured and FORGE's RlController.tryOptions uses
 * for plays: capture, play in place with fresh Forge AI controllers at every seat, score, restore).
 *
 * EVERY line ends at the end of the current turn, the one point the win estimate is trained on and asked about.
 * play:   at a priority decision the candidate (or "not now") is made, then the rest of the turn is played through
 *         the engine's own loop with a fresh Forge AI at my seat and opponents that only attack / block (PassCtl:
 *         they never play a card, so nothing of an opposing hand is used); scored at the engine's turn-ended event.
 * attack: at my declare-attackers decision one candidate declaration is made through the engine's own step
 *         (PhaseHandler.devDeclareAttackers: attackers tap, attack triggers fire), the defender's blocks are chosen
 *         by Forge's block logic, combat damage is dealt, and the turn is run to its cleanup step without priority.
 * block:  at my declare-blockers decision one candidate block is declared through the engine's own step (the private
 *         PhaseHandler.declareBlockersTurnBasedAction, by reflection), damage is dealt, the turn run to cleanup.
 */
final class Lines {
    private Lines() { }

    static final Method BLOCK_TBA;
    static {
        Method m = null;
        try {
            m = PhaseHandler.class.getDeclaredMethod("declareBlockersTurnBasedAction");
            m.setAccessible(true);
        } catch (Throwable e) {
            System.err.println("[ftab] no declareBlockersTurnBasedAction: block lines off (" + e + ")");
        }
        BLOCK_TBA = m;
    }

    /**
     * ACTING OPPONENTS (Tab key opp=1): when set for the game thread, an opponent inside a line is played by the action
     * model on the hand it holds in the line (with fair lines: a sampled hand) - land, casts, attacks; Forge's AI for
     * the rest - instead of the opponent that never plays a card.
     */
    static final ThreadLocal<Tab> ACT = new ThreadLocal<>();

    /**
     * [FTAB5] THE STORY OF A DECISION'S LINES (Shadow, -Dftab.shadow.dis=FILE): when a list is set for the game thread,
     * every line appends what the engine's log recorded inside it and the state at which it was scored. Off (null) in
     * every other run: it costs time, so no ms figure is taken from a run that has it on.
     */
    static final ThreadLocal<List<String>> STORY = new ThreadLocal<>();

    static void story(String s) {
        final List<String> l = STORY.get();
        if (l != null && l.size() < 300) { l.add(s); }
    }

    static void storyLog(Game game, int logN, String head) {
        if (STORY.get() == null) { return; }
        try { storyLog0(game, logN, head); } catch (Throwable e) { story(head + ": (log not readable: " + e + ")"); }
    }

    private static void storyLog0(Game game, int logN, String head) {
        final StringBuilder sb = new StringBuilder(head).append(':');
        final List<forge.game.GameLogEntry> all = game.getGameLog().getAllEntries();
        int n = 0;
        for (int i = Math.max(0, logN); i < all.size() && n < 40; i++) {
            final forge.game.GameLogEntry e = all.get(i);
            switch (e.type()) {
                case TURN: case LAND: case STACK_ADD: case COMBAT: case DAMAGE: case LIFE: case GAME_OUTCOME: case ZONE_CHANGE: break;
                default: continue;
            }
            final String m = String.valueOf(e.message()).replace((char) 10, (char) 32).replace((char) 13, (char) 32);
            sb.append(n++ == 0 ? " " : " / ").append(m.length() > 150 ? m.substring(0, 150) : m);
        }
        if (n == 0) { sb.append(" (nothing logged)"); }
        story(sb.toString());
    }

    static String endState(Game g) {
        final StringBuilder sb = new StringBuilder("T").append(g.getPhaseHandler().getTurn());
        for (Player p : g.getPlayers()) {
            sb.append(" | ").append(p.getName()).append(' ').append(p.getLife()).append(" life, hand ")
                .append(p.getCardsIn(forge.game.zone.ZoneType.Hand).size()).append(", creatures:");
            int n = 0;
            for (Card c : p.getCreaturesInPlay()) {
                sb.append(n++ == 0 ? " " : ", ").append(c.getName()).append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
            }
            if (n == 0) { sb.append(" -"); }
        }
        return sb.toString();
    }

    /** [INLINE 11-27] -Dftab.dbg.combat=1: one line per in-line attack / block declaration and the end state of each line */
    static final boolean DBG_CBT = "1".equals(System.getProperty("ftab.dbg.combat"));
    static String cbtCard(Card c) { return c.getName() + " " + c.getNetPower() + "/" + c.getNetToughness() + (c.hasKeyword(Keyword.DEATHTOUCH) ? " DT" : "") + (c.hasKeyword(Keyword.FLYING) ? " FL" : ""); }
    static void cbtAtk(Player attacker, Combat combat, String who) {
        if (!DBG_CBT || !active()) { return; }
        try {
            final StringBuilder sb = new StringBuilder("CBTATK T").append(attacker.getGame().getPhaseHandler().getTurn()).append(' ').append(attacker.getName()).append(" by=").append(who).append(" :");
            for (Card a : combat.getAttackers()) {
                final GameEntity d = combat.getDefenderByAttacker(a);
                sb.append(' ').append(cbtCard(a)).append("->").append(d instanceof Player ? ((Player) d).getName() : String.valueOf(d)).append(';');
            }
            if (combat.getAttackers().isEmpty()) { sb.append(" NO ATTACK"); }
            int home = 0; for (Card c : attacker.getCreaturesInPlay()) { if (!combat.isAttacking(c) && CombatUtil.canAttack(c)) { home++; } }
            sb.append(" | could-attack-but-home=").append(home);
            System.out.println(sb);
        } catch (RuntimeException e) { /* debug only */ }
    }
    static void cbtBlk(Player defender, Combat combat, String who) {
        if (!DBG_CBT || !active()) { return; }
        try {
            final StringBuilder sb = new StringBuilder("CBTBLK T").append(defender.getGame().getPhaseHandler().getTurn()).append(' ').append(defender.getName())
                .append(" life=").append(defender.getLife()).append(" by=").append(who).append(" atk:");
            boolean any = false;
            for (Card a : combat.getAttackers()) {
                if (combat.getDefenderPlayerByAttacker(a) != defender) { continue; }
                any = true;
                sb.append(' ').append(cbtCard(a)).append(" <=[");
                int n = 0;
                for (Card b : combat.getBlockers(a)) { sb.append(n++ == 0 ? "" : ", ").append(cbtCard(b)); }
                sb.append("];");
            }
            if (!any) { return; }
            sb.append(" idle:");
            for (Card b : defender.getCreaturesInPlay()) {
                if (!b.isTapped() && combat.getAttackersBlockedBy(b).isEmpty() && CombatUtil.canBlock(b)) { sb.append(' ').append(cbtCard(b)).append(';'); }
            }
            System.out.println(sb);
        } catch (RuntimeException e) { /* debug only */ }
    }

    static PlayerControllerAi oppCtl(Game game, Player p) {
        final Tab t = ACT.get();
        if (t == null) { return new PassCtl(game, p); }
        final FollowCtl f = new FollowCtl(game, p, t);
        f.isOpp = true;
        return f;
    }

    // ---- [FTAB6] THE OPPONENT INSIDE LINES: counts (always), sane attacks (Tab key oppc), common random numbers (Tab key crn) ----

    /** per game thread: what the acting opponent did in the lines of the decision at hand */
    static final class OppStat {
        RoundPlan forecast;
        boolean resampled;  // A plan from a different hand cannot be replayed here.
        Tab tab;
        long key = Long.MIN_VALUE, base, rKey = Long.MIN_VALUE;
        int nLines, rN;
        final Set<String> sigs = new HashSet<>(), castSigs = new HashSet<>();
        boolean reached;
        final StringBuilder casts = new StringBuilder();
        String atk = "";
        List<Card> pAtt, pDefCre;
        Player pDef;
        int pLife;
        // crn=2: the opponent's cast plan of this decision (card ids in order, per turn), made in the first line that reaches each turn
        List<Integer> plan, rec;
        final Map<Integer, List<Integer>> planByTurn = new java.util.HashMap<>(), recByTurn = new java.util.HashMap<>();
        int planTurn = -1, curTurn = -1, pos;
        boolean off;
        // [FTAB7] MY OWN seat inside the lines of this decision: the first attack of my continuation, my continuation's casts
        List<Card> mAtt, mDefCre;
        Player mDef;
        int mLife, mTurn, mLines;
        String mAtk = "";
        final StringBuilder mCasts = new StringBuilder();
        final Set<String> mSigs = new HashSet<>(), mAtkSigs = new HashSet<>();
        boolean preTurnCast;
    }

    /** [FTAB7] per configuration "ownc=. crn=. look=.": 0 attack questions of MY continuation inside lines, 1 attacks
     *  declared, 2 attacks in which an attacker died with no damage to the defender and no defender creature lost (state
     *  when my turn's combat is over), 3 the step model's set had an attacker with a free killing block, 4 of those:
     *  Forge's set attacked, 5 decisions with two or more lines, 6 of those: my continuation's casts differ between
     *  sibling lines, 7 my continuation's attack differs, 8 lines */
    static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLongArray> OWNSTAT = new java.util.concurrent.ConcurrentHashMap<>();

    static java.util.concurrent.atomic.AtomicLongArray mstat(Tab t) {
        return OWNSTAT.computeIfAbsent("ownc=" + t.ownC + " crn=" + t.crn + " look=" + t.hz, k -> new java.util.concurrent.atomic.AtomicLongArray(9));
    }

    /** my first in-line attack is judged once my combat is over (or at the end of the line) */
    static void ownAttackDone(OppStat o, Tab t) {
        if (o.mAtt == null) { return; }
        try {
            boolean died = false, lost = false;
            for (Card c : o.mAtt) { died |= !c.isInPlay(); }
            for (Card c : o.mDefCre) { lost |= !c.isInPlay(); }
            if (died && !lost && o.mDef.getLife() >= o.mLife) {
                mstat(t).incrementAndGet(2);
                if (STORY.get() != null) { story("MY IN-LINE ATTACK LOST A CREATURE FOR NOTHING: " + o.mAtk); }
            }
        } catch (Throwable e) { /* counts only */ }
        o.mAtt = null;
    }

    static final ThreadLocal<OppStat> OS = ThreadLocal.withInitial(OppStat::new);
    /** per configuration "oppc=. crn=. look=.": 0 opponent attack questions inside lines, 1 attacks declared, 2 attacks in
     *  which an attacker died with no damage to the defender and no defender creature lost (state at the end of the
     *  line), 3 the step model's set had an attacker with a free killing block (static check), 4 of those: Forge's set
     *  attacked, 5 decisions with two or more lines that reached the opponent's turn, 6 of those: the opponent's plays
     *  differ between sibling lines, 7 its casts differ, 8 lines that reached the opponent's turn */
    static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLongArray> OPPSTAT = new java.util.concurrent.ConcurrentHashMap<>();

    static java.util.concurrent.atomic.AtomicLongArray ostat(Tab t) {
        return OPPSTAT.computeIfAbsent("oppc=" + t.oppC + " crn=" + t.crn + " look=" + t.hz, k -> new java.util.concurrent.atomic.AtomicLongArray(9));
    }

    private static void flush(OppStat o) {
        if (o.tab != null && o.nLines >= 2) {
            final java.util.concurrent.atomic.AtomicLongArray a = ostat(o.tab);
            a.incrementAndGet(5);
            if (o.sigs.size() > 1) { a.incrementAndGet(6); }
            if (o.castSigs.size() > 1) { a.incrementAndGet(7); }
        }
        if (o.tab != null && o.mLines >= 2) {
            final java.util.concurrent.atomic.AtomicLongArray a = mstat(o.tab);
            a.incrementAndGet(5);
            if (o.mSigs.size() > 1) { a.incrementAndGet(6); }
            if (o.mAtkSigs.size() > 1) { a.incrementAndGet(7); }
        }
        o.mLines = 0; o.mSigs.clear(); o.mAtkSigs.clear();
        o.nLines = 0; o.sigs.clear(); o.castSigs.clear();
        o.plan = null; o.planTurn = -1;
        o.planByTurn.clear(); o.recByTurn.clear();
    }

    static void lineStart(RlController ctl) {
        final Tab t = ACT.get();
        if (t == null) { return; }
        final OppStat o = OS.get();
        final long key = ctl.gameId * 1000003L + ctl.st.asked;
        if (o.tab != t || o.key != key) { flush(o); o.tab = t; o.key = key; }
        o.reached = false; o.casts.setLength(0); o.atk = ""; o.pAtt = null;
        o.base = 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 7919L * ctl.st.asked + 0x2545F4914F6CDD1DL * Reuse.salt;
        o.rKey = Long.MIN_VALUE;
        o.rec = null; o.pos = 0; o.off = false;
        o.recByTurn.clear(); o.curTurn = -1;
        o.mAtt = null; o.mAtk = ""; o.mCasts.setLength(0);
        o.preTurnCast = false;
        o.resampled = false;
    }

    /** called at the end of a line, BEFORE the restore */
    static void lineEnd(Game game) {
        final Tab t = ACT.get();
        if (t == null) { return; }
        final OppStat o = OS.get();
        try {
            if (o.pAtt != null) {
                boolean died = false, lost = false;
                for (Card c : o.pAtt) { died |= !c.isInPlay(); }
                for (Card c : o.pDefCre) { lost |= !c.isInPlay(); }
                if (died && !lost && o.pDef.getLife() >= o.pLife) {
                    ostat(t).incrementAndGet(2);
                    if (STORY.get() != null) { story("OPPONENT ATTACK LOST A CREATURE FOR NOTHING: " + o.atk); }
                }
            }
            if (o.rec != null && o.plan == null) { o.plan = o.rec; }
            for (Map.Entry<Integer, List<Integer>> e : o.recByTurn.entrySet()) {
                o.planByTurn.putIfAbsent(e.getKey(), e.getValue());
            }
            ownAttackDone(o, t);
            mstat(t).incrementAndGet(8);
            o.mLines++;
            o.mSigs.add(o.mCasts.toString());
            o.mAtkSigs.add(o.mAtk);
            if (o.reached) {
                ostat(t).incrementAndGet(8);
                o.nLines++;
                o.castSigs.add(o.casts.toString());
                o.sigs.add(o.casts + " # " + o.atk);
            }
        } catch (Throwable e) { /* counts only */ }
        o.pAtt = null;
    }

    /** [crn=1] the generator restarts at every decision point of an opponent inside a line from (game, decision, turn,
     *  phase, seat, kind, how many such points in this phase) - never from the option: sibling lines differ by my action only */
    static void reseed(Game g, Player p, int kind) {
        final Tab t = ACT.get();
        if (t == null || t.crn == 0) { return; }
        final OppStat o = OS.get();
        final PhaseHandler ph = g.getPhaseHandler();
        final long k = (((ph.getTurn() + (HzDead.ON && HzDead.CRN ? HzDead.SHIFT.get()[0] : 0)) * 32L + (ph.getPhase() == null ? 31 : ph.getPhase().ordinal())) * 8 + g.getRegisteredPlayers().indexOf(p)) * 4 + kind;
        if (o.rKey != k) { o.rKey = k; o.rN = 0; }
        MyRandom.setRandom(new java.util.Random(o.base + 0xBF58476D1CE4E5B9L * (k * 64 + Math.min(63, o.rN++))));
    }

    /** the first seed of a line: with crn=1 the decision's, else the line's own (salted) */
    static long lineSeed(RlController ctl, long old) {
        final Tab t = ACT.get();
        return (t != null && t.crn > 0 ? 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 7919L * ctl.st.asked : old) + 0x2545F4914F6CDD1DL * Reuse.salt;
    }

    static boolean dealsFirst(Card c) { return c.hasKeyword(forge.game.keyword.Keyword.FIRST_STRIKE) || c.hasKeyword(forge.game.keyword.Keyword.DOUBLE_STRIKE); }

    /** b blocks a alone: a dies, b lives, nothing tramples over (board values only; anything unusual = false) */
    static boolean eats(Card b, Card a) {
        final forge.game.keyword.Keyword DT = forge.game.keyword.Keyword.DEATHTOUCH, IND = forge.game.keyword.Keyword.INDESTRUCTIBLE;
        if (a.hasKeyword(forge.game.keyword.Keyword.MENACE) || a.hasKeyword(IND) || b.getNetPower() <= 0) { return false; }
        final int aLeft = a.getNetToughness() - a.getDamage(), bLeft = b.getNetToughness() - b.getDamage();
        final boolean bKills = b.getNetPower() >= aLeft || b.hasKeyword(DT);
        if (!bKills) { return false; }
        final int soak = a.hasKeyword(DT) ? 1 : bLeft;
        if (a.hasKeyword(forge.game.keyword.Keyword.TRAMPLE) && a.getNetPower() > soak) { return false; }
        final boolean aKills = !b.hasKeyword(IND) && a.getNetPower() > 0 && (a.getNetPower() >= bLeft || a.hasKeyword(DT));
        if (!aKills) { return true; }
        return dealsFirst(b) && !dealsFirst(a);          // both would kill: only a first striker lives
    }

    /** the static check of oppc=1: some attacker of the set has an untapped creature of the defender that eats it */
    static boolean eatenAttacker(java.util.Collection<Card> attackers, Player atk, Game game) {
        try {
            final Combat cb = game.getCombat();
            for (Card a : attackers) {
                final Player def = cb != null ? cb.getDefenderPlayerByAttacker(a) : null;
                for (Player q : game.getPlayers()) {
                    if (q == atk || (def != null && q != def) || !atk.isOpponentOf(q)) { continue; }
                    for (Card b : q.getCreaturesInPlay()) {
                        if (!b.isTapped() && forge.game.combat.CombatUtil.canBlock(a, b) && eats(b, a)) { return true; }
                    }
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /** an opponent inside a line: Forge's AI for its attacks, blocks and forced choices, but it never plays a card */
    static final class PassCtl extends AiCtl {
        PassCtl(Game game, Player p) { super(game, p); }
        @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() { tick(); return null; }
    }

    /**
     * OUR OWN CONTINUATION (MAIN 07:50 lever 1): my seat inside a line, played by the ACTION MODEL instead of Forge's
     * AI. At my own main phase on an empty stack it plays, in this order, the land (when the model wants it) and then
     * the best-ranked castable card above the threshold, one per priority; everything else passes. Only cards in hand
     * are considered and only their first spell ability, so no full legal-play analysis is done: that is where the
     * time goes. `skip` (the card of the candidate the line is testing) is never cast again inside the line.
     * Costs, targets and modes of the play it picks are still Forge's AI's business (super.playChosenSpellAbility).
     */
    static final class FollowCtl extends AiCtl {
        private final Tab tab;
        private final Player me;
        private final int startTurn;
        private int asks;
        int skipId = -1;
        // TARGET LINES (Tab.targetLines): the line's FIRST play is the candidate under test, cast with ONE target of
        // ours instead of Forge's AI's; ownCont = false: after it Forge's AI plays my seat (the player without own=1)
        forge.game.spellability.SpellAbility first;
        forge.game.GameObject firstTarget;
        int firstHost = -1;
        boolean ownCont = true, firstAsked, firstOk, forced;
        private SpellAbility failedWindow;
        private int passedStackId = -1;

        void passCurrentWindow() {
            var top = me.getGame().getStack().peek();
            passedStackId = top == null ? -1 : top.getId();
        }
        double firstDelta;
        // THE PASS LINE (Tab key pp): no play of mine in turn barTurn (barPhase given: only while the game is in that phase)
        int barTurn = -1;
        PhaseType barPhase;
        /** [FTAB6] this seat is an OPPONENT of the deciding player (made by oppCtl) */
        boolean isOpp;
        /** [SEQ] ftab.fix.seq: the card my continuation must play first on the decision's turn (-1 none); secondUsed = it was
         *  played; contFirst = host id of the continuation's first play on that turn (-2 not asked yet, -1 none) */
        int secondId = -1;
        boolean secondAsked, secondUsed;
        int contFirst = -2;

        FollowCtl(Game game, Player p, Tab tab) {
            super(game, p);
            this.tab = tab;
            this.me = p;
            this.startTurn = game.getPhaseHandler().getTurn();
        }

        @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
            tick();
            final List<forge.game.spellability.SpellAbility> r = choose0();
            // [FINT2] an ability that threw while being played in a line of this game is not played in lines again
            if (r != null && r.size() == 1 && r.get(0) != first && banned(me.getGame(), r.get(0))) { SKIP.incrementAndGet(1); return null; }
            return r;
        }

        private List<forge.game.spellability.SpellAbility> choose0() {
            if (!isOpp && ACT.get() != null) {
                final OppStat o = OS.get();
                final forge.game.phase.PhaseHandler p0 = me.getGame().getPhaseHandler();
                if (o.mAtt != null && (p0.getTurn() != o.mTurn || p0.is(PhaseType.MAIN2) || p0.is(PhaseType.END_OF_TURN) || p0.is(PhaseType.CLEANUP))) { ownAttackDone(o, tab); }
            }
            if (first != null && !firstAsked) {
                firstAsked = true;
                final List<forge.game.spellability.SpellAbility> r = new java.util.ArrayList<>();
                r.add(first);
                return r;
            }
            if (first != null && !firstOk) { return null; }          // the play could not be made: the line is void
            if (!ownCont) { return forgeChoose(); }
            // A PASS trial must spend this priority. A new response or a
            // resolution can give us another opportunity, even this phase.
            if (passedStackId >= 0) {
                int passed = passedStackId;
                passedStackId = -1;
                var top = me.getGame().getStack().peek();
                if (top != null && top.getId() == passed) { return null; }
            }
            RoundPlan forecast = OS.get().forecast;
            if (forecast != null && !me.getGame().getStack().isEmpty()) {
                SpellAbility window = RoundPlan.opponentStack(me);
                if (window == null || window == failedWindow) { return null; }
                return forecast.reply(me);
            }
            final forge.game.phase.PhaseHandler ph = me.getGame().getPhaseHandler();
            final boolean ownMain = ph.getPlayerTurn() == me && (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2));
            final int[] le = LINE_ENDS.get();
            if (forecast != null && !ownMain && ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS)
                    && ph.getPlayerTurn() != null && me.isOpponentOf(ph.getPlayerTurn())
                    && ph.getCombat() != null && !ph.getCombat().getAttackers().isEmpty()) {
                return forecast.reply(me);
            }
            final boolean lastSimOppEot = le[1] > 1 && le[0] == le[1] - 1 && me.getGame().getPlayers().size() > 2 && ph.getTurn() != startTurn;
            final boolean preTurnEot = !isOpp && ph.getPlayerTurn() != me && ph.is(PhaseType.END_OF_TURN)
                    && (me.getGame().getNextPlayerAfter(ph.getPlayerTurn()) == me || lastSimOppEot);
            if ((!ownMain && !preTurnEot) || !me.getGame().getStack().isEmpty()) {
                return null;
            }
            if (ph.getTurn() == barTurn && (barPhase == null || ph.getPhase() == barPhase)) { return null; }
            if (asks++ > 24) { return null; }
            tab.skipInLine = ph.getTurn() == startTurn ? skipId : -1;
            if (isOpp) { OS.get().reached = true; reseed(me.getGame(), me, 0); }
            else if (tab.ownC > 0) { reseed(me.getGame(), me, 0); }           // [FTAB7] my continuation: the same numbers in sibling lines
            final OppStat o = isOpp ? OS.get() : null;
            final int tNow = ph.getTurn();
            final List<Integer> tPlan = (isOpp && tab.crn == 2 && !o.resampled) ? o.planByTurn.get(tNow) : null;
            boolean skipPlanOne = false;
            if (tPlan != null) {
                if (o.curTurn != tNow) { o.curTurn = tNow; o.pos = 0; o.off = false; }
                if (!o.off) {
                    boolean hasPlayableLand = false;
                    if (ownMain && me.getLandsPlayedThisTurn() < me.getMaxLandPlays()) {
                        for (Card hc : me.getCardsIn(forge.game.zone.ZoneType.Hand)) {
                            if (hc.isLand() && me.canPlayLand(hc, false, null)) { hasPlayableLand = true; break; }
                        }
                    }
                    skipPlanOne = !hasPlayableLand;
                }
            }
            forge.game.spellability.SpellAbility sa0 = skipPlanOne ? null : tab.planOne(me);
            if (forecast != null && isOpp && ownMain && sa0 == null) { sa0 = forecast.challenge(me); }
            if (preTurnEot && sa0 != null) { OS.get().preTurnCast = true; }
            if (isOpp && tab.crn == 2 && !o.resampled && (sa0 == null || !sa0.isLandAbility())) {
                if (tPlan == null) {                                          // the first line reaching this turn: the plan is being made
                    final List<Integer> rec = o.recByTurn.computeIfAbsent(tNow, k -> new ArrayList<>());
                    if (o.rec == null) { o.rec = rec; o.planTurn = tNow; }
                    if (sa0 != null && sa0.getHostCard() != null) { rec.add(sa0.getHostCard().getId()); }
                } else {                                                      // a sibling line: the plan for this turn is replayed
                    if (o.curTurn != tNow) { o.curTurn = tNow; o.pos = 0; o.off = false; }
                    if (!o.off) {
                        sa0 = null;
                        while (sa0 == null && !o.off && o.pos < tPlan.size()) {
                            final int id = tPlan.get(o.pos++);
                            Card pc = null;
                            for (Card c : me.getCardsIn(forge.game.zone.ZoneType.Hand)) { if (c.getId() == id) { pc = c; } }
                            if (pc == null) {
                                try {
                                    for (Card c0 : me.getCommanders()) {
                                        final Card c = me.getGame().getCardState(c0);
                                        if (c != null && c.isInZone(forge.game.zone.ZoneType.Command) && c.getId() == id) { pc = c; break; }
                                    }
                                } catch (RuntimeException e) { /* hand only */ }
                            }
                            final forge.game.spellability.SpellAbility ps = pc == null ? null : Tab.playableSpellOrLand(me, pc);
                            if (ps != null) {
                                sa0 = ps;
                            } else {
                                o.off = true;                                     // the board differs: the step model decides the rest
                                sa0 = tab.planOne(me);
                                if (sa0 != null && sa0.isLandAbility()) { sa0 = null; }
                            }
                        }
                        if (sa0 == null && !o.off) { return null; }       // plan done: the opponent stops as it did in the first line
                    }
                }
            }
            final forge.game.spellability.SpellAbility sa = sa0;
            if (isOpp && sa != null && sa.getHostCard() != null && !sa.isLandAbility()) { OS.get().casts.append(sa.getHostCard().getName()).append(';'); }
            if (!isOpp && sa != null && sa.getHostCard() != null && !sa.isLandAbility() && ACT.get() != null) { OS.get().mCasts.append(sa.getHostCard().getName()).append(';'); }
            if (!isOpp && OS.get().forecast == null && Reuse.rec && ph.getTurn() == startTurn) { Reuse.planned(me, sa); }      // [CACHE 11-27] turn plan shadow
            if (sa == null) { return null; }
            final List<forge.game.spellability.SpellAbility> r = new java.util.ArrayList<>();
            r.add(sa);
            return r;
        }

        private int atkTurn = -1, atkCalls;
        /** [FINT 11-13] Forge's turn loop repeats declareAttackers until CombatUtil.validateAttackers accepts the set (must
         *  attack, goad, cannot attack alone ...): an invalid set of the step model was declared again and again, for ever
         *  (PLAY's hang, hand.bloodboil_sorcerer). Now: validate here; invalid -> Forge's own attack logic; still invalid ->
         *  no attackers; asked more than 6 times in one turn -> the line ends (LineTimeout: discarded, counted). */
        @Override public void declareAttackers(Player attacker, Combat combat) {
            tick();
            final int turn = attacker.getGame().getPhaseHandler().getTurn();
            if (turn != atkTurn) { atkTurn = turn; atkCalls = 0; }
            if (!ATKFIX) { declareAttackers0(attacker, combat); return; }      // test switch: the loop is left to the clock
            if (++atkCalls > 6) { ATK_INVALID.incrementAndGet(3); LINE_CAPS.incrementAndGet(); throw new LineTimeout("attack declared " + atkCalls + " times in one turn"); }
            declareAttackers0(attacker, combat);
            if (!CombatUtil.validateAttackers(combat)) {
                ATK_INVALID.incrementAndGet(0);
                combat.clearAttackers();
                forgeAttack(attacker, combat);
                if (!CombatUtil.validateAttackers(combat)) {
                    ATK_INVALID.incrementAndGet(1);
                    combat.clearAttackers();
                    if (!CombatUtil.validateAttackers(combat)) { ATK_INVALID.incrementAndGet(2); }
                }
            }
            cbtAtk(attacker, combat, isOpp ? "opp-follow" : "my-follow");
        }

        private void declareAttackers0(Player attacker, Combat combat) {
            // the action model's attack: each creature it would attack with, else Forge's AI's own declaration
            if (!ownCont || attacker != me) { forgeAttack(attacker, combat); return; }
            if (!isOpp) {
                // [FTAB7] MY later attack inside a line (the continuation): counted when opponents act in lines; with ownc=1
                // the step model's set must pass eatenAttacker, else Forge's own attack logic declares (as oppc=1 for the opponent)
                final boolean cnt = ACT.get() != null;
                final OppStat o = cnt ? OS.get() : null;
                final java.util.concurrent.atomic.AtomicLongArray st = cnt ? mstat(tab) : null;
                if (tab.ownC > 0) { reseed(me.getGame(), me, 1); }
                if (cnt) { st.incrementAndGet(0); }
                final boolean own = tab.planAttack(me, combat);
                if (!own) {
                    forgeAttack(attacker, combat);
                }
                if (cnt && !combat.getAttackers().isEmpty()) {
                    st.incrementAndGet(1);
                    if (o.mAtk.isEmpty()) {
                        final List<String> nm = new ArrayList<>();
                        for (Card c : combat.getAttackers()) { nm.add(c.getName()); }
                        java.util.Collections.sort(nm);
                        o.mAtk = nm.toString();
                        o.mAtt = new ArrayList<>(combat.getAttackers());
                        o.mTurn = me.getGame().getPhaseHandler().getTurn();
                        for (Player q : me.getGame().getPlayers()) {
                            if (q == podDef(me)) { o.mDef = q; o.mLife = q.getLife(); o.mDefCre = new ArrayList<>(q.getCreaturesInPlay()); }
                        }
                    }
                }
                return;
            }
            // [FTAB6] the opponent's attack inside a line
            final OppStat o = OS.get();
            final java.util.concurrent.atomic.AtomicLongArray st = ostat(tab);
            o.reached = true;
            reseed(me.getGame(), me, 1);
            st.incrementAndGet(0);
            boolean own = tab.oppC != 2 && tab.planAttack(me, combat);
            if (!own) {
                forgeAttack(attacker, combat);
            }
            if (!combat.getAttackers().isEmpty()) {
                st.incrementAndGet(1);
                final List<String> nm = new ArrayList<>();
                for (Card c : combat.getAttackers()) { nm.add(c.getName()); }
                java.util.Collections.sort(nm);
                o.atk = nm.toString();
                if (o.pAtt == null) {
                    o.pAtt = new ArrayList<>(combat.getAttackers());
                    for (Player q : me.getGame().getPlayers()) {
                        if (q == podDef(me)) { o.pDef = q; o.pLife = q.getLife(); o.pDefCre = new ArrayList<>(q.getCreaturesInPlay()); }
                    }
                }
            }
        }

        @Override public void declareBlockers(Player defender, Combat combat) {
            if (isOpp || tab.ownC > 0) { reseed(me.getGame(), me, 2); }
            super.declareBlockers(defender, combat);
        }

        @Override public boolean playChosenSpellAbility(forge.game.spellability.SpellAbility sa) {
            if (sa != first) {
                SpellAbility window = OS.get().forecast == null ? null : RoundPlan.opponentStack(me);
                RoundPlan forecast = OS.get().forecast;
                int before = forecast == null ? 0 : getGame().getStack().getSpellsCastThisTurn().size();
                boolean ok = super.playChosenSpellAbility(sa);
                if (forecast != null && (window != null || getGame().getPhaseHandler().is(PhaseType.COMBAT_DECLARE_ATTACKERS))) {
                    ok &= getGame().getStack().getSpellsCastThisTurn().size() > before;
                    if (ok) { forecast.responded(me); }
                }
                if (window != null && !ok) { failedWindow = window; }
                return ok;
            }
            tick();
            final Resources before = DeltaRanker.ACTIVE == null ? null : Resources.measure(me, sa.getHostCard().getId());
            final Map<Player, List<Card>> topBefore = snapOppTopLib(me);
            final Card host = sa.getHostCard();
            final boolean fromHand = sa.isSpell() && me.getCardsIn(ZoneType.Hand).contains(host);
            final long timestamp = host.getGameTimestamp();
            try {
                final int stack0 = me.getGame().getStack().size();
                // the cast procedure of the real seat (RlController.playChosenSpellAbility); its target question comes
                // back to chooseTargetsFor below
                firstOk = forge.ai.ComputerUtil.handlePlayingSpellAbility(me, sa, s -> { RlController.cmcXFix(me, s); s.setupTargets(); RlController.targetCostFix(me, s, false); RlController.pumpTapFix(me, s); if (s.isTargetNumberValid()) { PayPlan.prefloat(me, s); } RlController.payMemClear(me, s); }) && forced;   // [CLEAN10] PayPlan as the real seat
                if (firstOk) {
                    final Set<Card> affected = new HashSet<>();
                    me.getGame().getAction().checkStateEffects(false, affected);
                    me.getGame().getStack().addAllTriggeredAbilitiesToStack();
                    int guard = 0;
                    while (me.getGame().getStack().size() > stack0 && !me.getGame().isGameOver() && guard++ < 200) {
                        tick();
                        me.getGame().getStack().resolveStack();
                        me.getGame().getAction().checkStateEffects(false, affected);
                        me.getGame().getStack().addAllTriggeredAbilitiesToStack();
                    }
                    // A simulated cast cannot keep the same object in hand. A real
                    // return to hand has a new zone-change timestamp.
                    if (fromHand) {
                        for (Card c : me.getCardsIn(ZoneType.Hand)) {
                            if (c.getId() == host.getId() && c.getGameTimestamp() == timestamp) { firstOk = false; break; }
                        }
                    }
                    if (firstOk && before != null && !me.getGame().isGameOver()) { firstDelta = before.delta(me, sa); }
                }
            } catch (RuntimeException e) {
                firstOk = false;
                ban(me.getGame(), sa);
            } finally {
                restoreOppTopLib(topBefore);
            }
            return true;
        }

        @Override public boolean chooseTargetsFor(forge.game.spellability.SpellAbility cur) {
            if (first == null || forced || cur.getHostCard() == null || cur.getHostCard().getId() != firstHost) {
                return super.chooseTargetsFor(cur);
            }
            forced = true;
            if (!cur.canTarget(firstTarget)) { return super.chooseTargetsFor(cur); }
            cur.getTargets().add(firstTarget);
            if (cur.isTargetNumberValid()) { return true; }
            return super.chooseTargetsFor(cur);
        }
    }

    /** my seat in the line of "not acting now": passes once, then Forge's AI plays the rest of the turn */
    static final class PassOnceCtl extends AiCtl {
        boolean passed;
        int barTurn = -1;
        PhaseType barPhase;
        PassOnceCtl(Game game, Player p) { super(game, p); }
        @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
            tick();
            if (!passed) {
                passed = true;
                return null;
            }
            final PhaseHandler ph = getGame().getPhaseHandler();
            if (ph.getTurn() == barTurn && (barPhase == null || ph.getPhase() == barPhase)) { return null; }
            return super.chooseSpellAbilityToPlay();
        }
    }

    /** runs body with my seat on `mine` and every opponent on a PassCtl (inside FORGE's trial) */
    static void withMineAndPassingOpponents(Game game, List<Player> ps, int i, Player me, PlayerControllerAi mine, Runnable body) {
        if (i >= ps.size()) {
            body.run();
            return;
        }
        final Player p = ps.get(i);
        final PlayerControllerAi pc = p == me ? mine : oppCtl(game, p);
        p.runWithController(() -> withMineAndPassingOpponents(game, ps, i + 1, me, mine, body), pc);
    }

    /** runs body with every opponent of me on a PassCtl (inside FORGE's trial, whose opponents are full AIs) */
    static void passOpponents(Game game, List<Player> ps, int i, Player me, Runnable body) {
        if (i >= ps.size()) {
            body.run();
            return;
        }
        final Player p = ps.get(i);
        if (p == me) {
            passOpponents(game, ps, i + 1, me, body);
        } else {
            p.runWithController(() -> passOpponents(game, ps, i + 1, me, body), oppCtl(game, p));
        }
    }

    /**
     * Plays the live game on through the engine's own loop until the current turn has ended (eot.hook fires on the
     * engine's turn-ended event and takes the score there) or the game is over. The caller has put the controllers
     * in place and restores the game afterwards. null = the turn did not end within the step limit.
     */
    static Double toEndOfTurn(Game game, Eot eot, java.util.function.Supplier<Double> scoreAtEnd, java.util.function.Supplier<Double> scoreGameOver) {
        return toEndOfTurn(game, eot, scoreAtEnd, scoreGameOver, 1);
    }

    /**
     * [LINEW] -Dftab.line.w=W: weight of the line's FIRST turn-end score (default 0.30, legacy 0.15);
     * the end-of-line score gets (1 - W). Used by toEndOfTurn.
     */
    static final double LINE_W = BotConfig.CURRENT.lineWeight();
    static final double LINE_W_END = BotConfig.CURRENT.lineWeightEnd();
    static {
        if (LINE_W != BotConfig.LEGACY_LINE_W) { System.out.println("LINEW ftab.line.w=" + LINE_W + " (end part " + LINE_W_END + ")"); }
    }

    /** ends = how many turn ends to play through before the score is taken (2: the current turn and the next one) */
    /** Current toEndOfTurn progress [seen, ends] on this thread so FollowCtl can proxy preTurnEot on the last simulated opp turn in 4P. */
    static final ThreadLocal<int[]> LINE_ENDS = ThreadLocal.withInitial(() -> new int[2]);

    static Double toEndOfTurn(Game game, Eot eot, java.util.function.Supplier<Double> scoreAtEnd, java.util.function.Supplier<Double> scoreGameOver,
                              int ends) {
        final Double[] val = new Double[1];
        final Double[] val1 = new Double[1];
        final float[][] vec1 = DeltaRanker.ACTIVE != null ? new float[1][] : null;
        final boolean[] fired = new boolean[1], shared = new boolean[1];
        final int[] seen = new int[1];
        final int[] leCur = LINE_ENDS.get();
        final int prevSeen = leCur[0], prevEnds = leCur[1];
        final int startTurn0 = game.getPhaseHandler().getTurn();
        leCur[0] = 0; leCur[1] = ends;
        final List<Player> alive0 = HzDead.ON ? (HzDead.ROOT.get() != null ? HzDead.ROOT.get() : HzDead.alive(game)) : null;   // [FEAT9] ftab.fix.hzdead
        eot.hook = () -> {
            final int s = ++seen[0];
            leCur[0] = s;
            if (s == 1 && (NoopEot.ON || (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect")))) { NoopEot.capture(game); }   // [FEAT10] ftab.fix.noopeot / DeltaRanker opt_spent_no_effect
            if (s == 1 && ends > 1) {
                if (vec1 != null) { DeltaRanker.LAST_ME_VEC.remove(); }
                val1[0] = scoreAtEnd.get();
                if (vec1 != null) { vec1[0] = DeltaRanker.LAST_ME_VEC.get(); }
                if (OS.get().forecast == null && Reuse.rec) { Reuse.end1(game, val1[0], ends); }
                if (OS.get().forecast == null && Reuse.shareStop()) { fired[0] = true; shared[0] = true; val[0] = val1[0]; }   // [CACHE 11-27] play.reuse.share
            } else if (ends > 2 && s == ends - 1 && OS.get().preTurnCast) {
                val1[0] = scoreAtEnd.get();
            }
            if (!fired[0] && s >= ends) {
                fired[0] = true;
                if (s == 1 && vec1 != null) { DeltaRanker.LAST_ME_VEC.remove(); }
                final boolean refreshPreTurn = s > 1 && OS.get().preTurnCast && game.getPhaseHandler().getTurn() != startTurn0;
                if (refreshPreTurn && vec1 != null) { DeltaRanker.LAST_ME_VEC.remove(); }
                val[0] = scoreAtEnd.get();
                if (refreshPreTurn) {
                    val1[0] = val[0];
                    if (vec1 != null) { vec1[0] = DeltaRanker.LAST_ME_VEC.get(); }
                } else if (s == 1 && vec1 != null && vec1[0] == null) {
                    vec1[0] = DeltaRanker.LAST_ME_VEC.get();
                }
                if (STORY.get() != null) { try { story("scored " + val[0] + " at the end of " + endState(game)); } catch (Throwable e) { story("scored " + val[0]); } }
            }
            // ==== [FEAT9 11-27] ftab.fix.hzdead: the turns of seats that were alive at the line's start and have lost since are
            // skipped by the engine; they still count as turn ends, so a line that eliminates a player stops at the same point
            // of the turn order as one that does not (before: the next opponent's turn slid inside the horizon) ====
            if (alive0 != null && !fired[0]) {
                final int skip = HzDead.skipped(game, alive0);
                if (skip > 0) {
                    HzDead.SHIFT.get()[0] += skip;   // common random numbers: later turns keep the seeds they have in lines without the elimination
                    final int s2 = seen[0];
                    if (s == 1 && ends > 1 && val1[0] == null) { val1[0] = scoreAtEnd.get(); }
                    if (s2 >= ends) { fired[0] = true; val[0] = scoreAtEnd.get(); }
                    HzDead.CNT.incrementAndGet(0); HzDead.CNT.addAndGet(1, skip); if (fired[0]) { HzDead.CNT.incrementAndGet(2); }
                }
            }
            // ==== end ftab.fix.hzdead ====
        };
        try (DependencyBudget budget = DependencyBudget.begin()) {
            final PhaseHandler ph = game.getPhaseHandler();
            if (ph.getPlayerTurn() != null) { reseed(game, ph.getPlayerTurn(), 3); }
            int n = 0;
            while (!fired[0] && !game.isGameOver() && n++ < 400 * ends) {
                if (Ponder.stopped()) { throw new LineTimeout(); }   // [PAR 11-27]
                ph.mainLoopStep();
            }
        } finally {
            eot.hook = null;
            leCur[0] = prevSeen;
            leCur[1] = prevEnds;
        }
        final Double endScore = fired[0] ? val[0] : (game.isGameOver() ? scoreGameOver.get() : null);
        // A forecast needs the actual end of the round. A partial turn cannot stand in for it.
        if (OS.get().forecast != null) { return endScore; }
        final Double rawRes = shared[0] ? Reuse.shareValue(val1[0]) : endScore != null && val1[0] != null ? (Double) (LINE_W_END * endScore + LINE_W * val1[0]) : endScore != null ? endScore : val1[0];
        Reuse.LAST_RAW_V.set(rawRes);
        Double res = rawRes;
        if (DeltaRanker.ACTIVE != null && res != null) {
            final Double pFirst = val1[0] != null ? val1[0] : endScore;
            if (pFirst != null && vec1 != null && vec1[0] != null) {
                res = DeltaRanker.ACTIVE.score(res, pFirst, vec1[0]);
            } else if (game.isGameOver() && endScore != null) {
                // Immediate turn-1 game over (before first turn end): must strictly dominate non-terminal DeltaRanker scores
                res = endScore >= 0.5 ? 100.0 + endScore : -100.0 + endScore;
            } else if (pFirst != null) {
                // Self eliminated in multiplayer/2v2 (me.hasLost() -> scoreCleanup returned without feature vector):
                // must strictly lose to any surviving non-terminal DeltaRanker score
                res = pFirst >= 0.5 ? 50.0 + res : -50.0 + res;
            }
        }
        GO.get()[0] = !fired[0] && endScore != null && val1[0] != null;   // [VALUE] a game over after the first turn end
        if (DBG_CBT) { System.out.println("CBTEND res=" + res + " " + endState(game)); }   // [INLINE] debug
        if (Pod.DBG_OVER) { System.out.println("DBGEND ends=" + ends + " seen=" + seen[0] + " fired=" + fired[0] + " over=" + game.isGameOver() + " turn=" + game.getPhaseHandler().getTurn() + " res=" + res); }   // [FEAT9] debug
        return res;
    }

    /**
     * FAIR LINES (Tab key fair=1): hides what `me` cannot know before any line of a decision is played. Every opponent's
     * hand is swapped for random cards of that opponent's own unknown pool (its hand + its library, the same number of
     * cards), every library is put in a random order (mine too), with a generator of our own. Raw zone contents only:
     * no card "moves", so nothing triggers. The caller holds a snapshot of the real state and restores it afterwards.
     */
    static void hide(Game game, Player me, java.util.Random rnd) {
        hide(game, me, rnd, 0);
    }

    private static void hide(Game game, Player me, java.util.Random rnd, int offset) {
        for (Player p : game.getPlayers()) {
            final forge.game.zone.PlayerZone lib = p.getZone(forge.game.zone.ZoneType.Library);
            final forge.game.zone.PlayerZone hand = p.getZone(forge.game.zone.ZoneType.Hand);
            final List<Card> pool = new ArrayList<>();
            int k = 0;
            if (p != me) {
                for (Card c : hand.getCards()) { pool.add(c); }
                k = pool.size();
            }
            for (Card c : lib.getCards()) { pool.add(c); }
            if (offset > 0) {
                // Start with the same multiset regardless of which hidden cards
                // happened to be in hand. Deal disjoint hands plus the next draw.
                pool.sort(java.util.Comparator.comparing(Card::getName));
            }
            java.util.Collections.shuffle(pool, rnd);
            if (offset > 0) { java.util.Collections.rotate(pool, -(offset - 1) * (k + 1)); }
            if (p != me) { hand.setCards(new ArrayList<>(pool.subList(0, k))); }
            lib.setCards(new ArrayList<>(pool.subList(k, pool.size())));
        }
    }

    /** Preserves each player's CRN draw sequence across effects that shuffle a library (e.g. Chaos Warp, Myriad Landscape). */
    static Map<Player, List<Card>> snapOppTopLib(Player me) {
        final Map<Player, List<Card>> m = new LinkedHashMap<>();
        if (me == null || me.getGame() == null) { return m; }
        for (Player p : me.getGame().getPlayers()) {
            if (p.hasLost()) { continue; }
            final List<Card> top = new ArrayList<>();
            for (Card c : p.getCardsIn(forge.game.zone.ZoneType.Library)) {
                top.add(c);
                if (top.size() >= 8) { break; }
            }
            m.put(p, top);
        }
        return m;
    }

    static void restoreOppTopLib(Map<Player, List<Card>> topBefore) {
        if (topBefore == null || topBefore.isEmpty()) { return; }
        for (Map.Entry<Player, List<Card>> e : topBefore.entrySet()) {
            final Player p = e.getKey();
            final List<Card> want = e.getValue();
            if (p == null || want == null || want.isEmpty()) { continue; }
            final forge.game.zone.PlayerZone lib = p.getZone(forge.game.zone.ZoneType.Library);
            final CardCollectionView view = lib.getCards();
            final int vSize = view.size();
            if (vSize <= 1) { continue; }
            boolean sameTop = true;
            final int checkN = Math.min(want.size(), vSize);
            for (int i = 0; i < checkN; i++) {
                if (view.get(i) != want.get(i)) { sameTop = false; break; }
            }
            if (sameTop) { continue; }
            final List<Card> cur = new ArrayList<>(view);
            // If only the top 1-2 cards changed (e.g., Scry / Surveil), deep cards (want[3..6]) remain near the top;
            // only restore when a shuffle scattered the deep cards away from the top of the library.
            if (want.size() >= 6 && cur.size() >= 12) {
                boolean deepIntact = true;
                for (int i = 3; i < 6; i++) {
                    final int idx = cur.indexOf(want.get(i));
                    if (idx > 8) { deepIntact = false; break; }
                }
                if (deepIntact) { continue; }
            }
            final List<Card> keptTop = new ArrayList<>();
            for (Card c : want) {
                if (cur.remove(c)) { keptTop.add(c); }
            }
            if (!keptTop.isEmpty()) {
                keptTop.addAll(cur);
                lib.setCards(keptTop);
            }
        }
    }

    /** hand and library of every player, card by card and in order: equal before and after = the real state is back */
    static int[] signature(Game game) {
        final List<Integer> l = new ArrayList<>();
        for (Player p : game.getRegisteredPlayers()) {
            l.add(-1);
            for (Card c : p.getCardsIn(forge.game.zone.ZoneType.Hand)) { l.add(c.getId()); }
            l.add(-2);
            for (Card c : p.getCardsIn(forge.game.zone.ZoneType.Library)) { l.add(c.getId()); }
        }
        final int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) { a[i] = l.get(i); }
        return a;
    }

    static void resolve(Game game) {
        final Set<Card> affected = new HashSet<>();
        game.getAction().checkStateEffects(false, affected);
        game.getStack().addAllTriggeredAbilitiesToStack();
        int guard = 0;
        while (!game.getStack().isEmpty() && !game.isGameOver() && guard++ < 200) {
            tick();   // [CLEAN13] a long mandatory trigger chain (Storm Herd + life-gain triggers, no draw at 50 since overlay trigrep) obeys the line's clock
            game.getStack().resolveStack();
            game.getAction().checkStateEffects(false, affected);
            game.getStack().addAllTriggeredAbilitiesToStack();
        }
    }

    private static void withControllers(Game game, List<Player> ps, int i, Player me, PlayerControllerAi mine, Runnable body) {
        if (i >= ps.size()) {
            body.run();
            return;
        }
        final Player p = ps.get(i);
        final PlayerControllerAi pc = p == me ? mine : oppCtl(game, p);
        p.runWithController(() -> withControllers(game, ps, i + 1, me, mine, body), pc);
    }

    // [FINT 11-13] SIMULATION MARK for observers of the game's events (the playable build's bridge): while a look-ahead
    // section is open - the hidden cards replaced by a sample, a line being played, a line being undone - every event
    // the engine fires belongs to a simulated line, not to the game. Depth counter per thread and per game.
    private static final ThreadLocal<int[]> SIM = ThreadLocal.withInitial(() -> new int[1]);
    // [CLEAN14] OOM c2133: a section left open (game over inside a decision / line) kept the whole finished Game here for the JVM's life
    // (13 Game objects live after 15 games of 3 threads, 6 after 5). Weak keys (Game has identity equals): a finished game can go
    private static final java.util.Map<Game, int[]> SIMG = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** counts opened sections since JVM start (a test hook: active() was true that many times) */
    public static final java.util.concurrent.atomic.AtomicLong SIM_OPENED = new java.util.concurrent.atomic.AtomicLong();
    /** [CLEAN2 11-14] the engine's copy of the depth (overlay simview: forge.util.SimMark.depth; the engine then skips GUI view
     *  refreshes inside sections); null when the overlay is not on the classpath */
    private static final java.lang.invoke.MethodHandle SIMMARK;
    static {
        java.lang.invoke.MethodHandle h = null;
        try {
            final Class<?> marker = Class.forName("forge.util.SimMark");
            final var lookup = java.lang.invoke.MethodHandles.publicLookup();
            try {
                h = lookup.findStatic(marker, "depth", java.lang.invoke.MethodType.methodType(
                        void.class, int.class, java.util.function.LongConsumer.class));
                h = java.lang.invoke.MethodHandles.insertArguments(h, 1, (java.util.function.LongConsumer) Lines::checkManaExpansion);
            } catch (NoSuchMethodException olderEngine) {
                h = lookup.findStatic(marker, "depth", java.lang.invoke.MethodType.methodType(void.class, int.class));
            }
        } catch (ReflectiveOperationException | RuntimeException e) { h = null; }
        SIMMARK = h;
    }
    // Every simulated mana symbol also becomes a pool entry. Discard the
    // entire branch before Forge allocates an exponential replacement string.
    // Do not truncate mana or score the partially resolved position.
    static final long MANA_CHARS = Long.getLong("ftab.line.mana.chars", 131072L);
    // Dependency analysis can perform quadratic work without ever returning
    // priority to a controller. Give each reversible rollout its own allowance.
    static final class DependencyBudget implements java.util.function.IntConsumer, AutoCloseable {
        static final int LIMIT = Integer.getInteger("ftab.line.dependencies", 262144);
        static final java.util.concurrent.atomic.AtomicLong CUTS = new java.util.concurrent.atomic.AtomicLong();
        static final java.lang.invoke.MethodHandle LISTENER;
        static {
            java.lang.invoke.MethodHandle handle = null;
            try {
                final Class<?> callback = java.util.function.IntConsumer.class;
                handle = java.lang.invoke.MethodHandles.publicLookup().findStatic(Class.forName("forge.util.SimMark"),
                        "dependencyListener", java.lang.invoke.MethodType.methodType(callback, callback));
            } catch (ReflectiveOperationException | RuntimeException stockOrOlderForge) {
                // Stock Forge and earlier patch sets have no listener.
            }
            LISTENER = handle;
        }
        private int remaining = LIMIT;
        private final java.util.function.IntConsumer previous;

        private DependencyBudget() { previous = swap(this); }

        @Override public void accept(int checks) {
            if (checks > remaining) {
                CUTS.incrementAndGet();
                LINE_CAPS.incrementAndGet();
                throw new LineTimeout("static ability dependency budget exhausted");
            }
            remaining -= checks;
        }

        private static java.util.function.IntConsumer swap(java.util.function.IntConsumer next) {
            try {
                return (java.util.function.IntConsumer) LISTENER.invokeExact(next);
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        static DependencyBudget begin() {
            return LISTENER != null && active() && LIMIT > 0 ? new DependencyBudget() : null;
        }

        @Override public void close() { swap(previous); }
    }
    static final java.util.concurrent.atomic.AtomicLong MANA_CAPS = new java.util.concurrent.atomic.AtomicLong();
    static void checkManaExpansion(long size) {
        if (size > MANA_CHARS) {
            MANA_CAPS.incrementAndGet();
            LINE_CAPS.incrementAndGet();
            throw new LineTimeout("mana expansion of " + size + " characters");
        }
    }

    static void sim(Game game, int d) {
        final int[] t = SIM.get();
        t[0] = Math.max(0, t[0] + d);
        if (SIMMARK != null) { try { SIMMARK.invokeExact(t[0]); } catch (Throwable e) { throw new IllegalStateException(e); } }
        if (d > 0) { SIM_OPENED.incrementAndGet(); }
        if (game == null) { return; }
        synchronized (SIMG) {
            final int[] g = SIMG.computeIfAbsent(game, k -> new int[1]);
            g[0] += d;
            if (g[0] <= 0) { SIMG.remove(game); }
        }
    }
    // [FINT 11-13] PER-LINE TIME LIMIT (-Dftab.line.ms, default 4000; 0 = none): the clock starts with the outermost line of
    // the thread; every controller of a line asks it when the engine gives it priority; over the limit the line ends with
    // LineTimeout = an error inside a line (discarded, counted in G_LINE_ERR and LINE_TIMEOUTS, listed in Tab.ERRORS).
    static final long LINE_MS = Long.getLong("ftab.line.ms", 10000L);
    /** lines ended by the clock (one per expiry) */
    public static final java.util.concurrent.atomic.AtomicLong LINE_TIMEOUTS = new java.util.concurrent.atomic.AtomicLong();
    /** lines ended by a count (attack / block declared more than 6 times in one turn) */
    public static final java.util.concurrent.atomic.AtomicLong LINE_CAPS = new java.util.concurrent.atomic.AtomicLong();
    /** [FINT2] an Error, not a RuntimeException: Forge's and our own catch (Exception) blocks inside a line let it through; the
     *  only catchers are Lines.trial / Lines.option (catch Throwable), which restore the snapshot and count the line. */
    static final class LineTimeout extends Error {
        LineTimeout() { super("line over " + LINE_MS + " ms"); }
        LineTimeout(String why) { super("line ended: " + why); }
    }
    // [0] the deadline (0 = no clock), [1] 1 = expired and counted: once over, EVERY tick throws until the outermost line stops the clock
    private static final ThreadLocal<long[]> DL = ThreadLocal.withInitial(() -> new long[2]);
    /** true = this call started the clock (the caller stops it in its finally) */
    // [CACHE 11-27] WORK BUDGET (-Dplay.budget.events=N, self-play / benchmarks only; 0 = the wall clock, production): every
    // clock of the search (dms, the line floor, ftab.line.ms, ftab.dec.ceil) runs on a virtual clock that advances with the
    // work done (simulated engine events + controller ticks inside lines), N units = 6000 ms. Same seed = same decisions,
    // whatever the load of the PC.
    static final long EV_BUDGET = BotConfig.CURRENT.budgetEvents();
    static final double NS_PER_UNIT = EV_BUDGET > 0 ? 6000e6 / EV_BUDGET : 0;
    static final java.util.concurrent.atomic.AtomicLong WORK = new java.util.concurrent.atomic.AtomicLong();
    static long now() { return EV_BUDGET > 0 ? (long) (WORK.get() * NS_PER_UNIT) : System.nanoTime(); }
    static void work() { WORK.incrementAndGet(); }
    static boolean clockStart() {
        final long[] d = DL.get();
        if ((LINE_MS <= 0 && DEC.get()[0] == 0) || d[0] != 0) { return false; }
        d[0] = now() + (LINE_MS > 0 ? LINE_MS : 3_600_000L) * 1_000_000L;
        final long dd = DEC.get()[0];
        if (dd != 0) { d[0] = Math.min(d[0], Math.max(dd, now() + DEC.get()[1] * 1_000_000L)); }
        d[1] = 0;
        return true;
    }
    /** a line's finally: no tick fires while the state is put back (an inner line of a line whose clock is still on) */
    static long clockPause() { final long[] d = DL.get(); final long v = d[0]; d[0] = 0; return v; }
    /** [LOOKTIME] this thread's line clock array ([0] deadline in now() time, [1] expired flag), for a one-step look-ahead candidate */
    static long[] lineClock() { return DL.get(); }
    static void clockResume(long v, boolean mine) { final long[] d = DL.get(); if (mine) { d[0] = 0; d[1] = 0; } else { d[0] = v; } }
    // [FSL8 11-13] PER-DECISION BUDGET (Tab key dms=N ms; the user's rule: choose as fast as possible): DEC[0] = the decision's
    // deadline (0 = none). No new line / sample / candidate starts after it (the decision keeps what it has scored: Tab's loops ask
    // decOver()), and a line's own clock ends at the deadline, but never sooner than DEC_FLOOR ms after the line began.
    private static final ThreadLocal<long[]> DEC = ThreadLocal.withInitial(() -> new long[]{0, Lines.DEC_FLOOR});   // [WIRE3] [1] = the floor (Tab key dfl)
    static final long DEC_FLOOR = Long.getLong("ftab.dec.floor", 250L);
    /** decisions where the budget stopped work: 0 options / candidates / samples left without a line, 1 decisions cut */
    public static final java.util.concurrent.atomic.AtomicLongArray DEC_CUT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static boolean decBegin(long ms) { return decBegin(ms, -1); }
    static boolean decBegin(long ms, long floor) {
        final long[] d = DEC.get();
        if (ms <= 0 || d[0] != 0) { return false; }
        d[1] = floor >= 0 ? floor : DEC_FLOOR;
        d[0] = now() + ms * 1_000_000L;
        return true;
    }
    static void decEnd(boolean mine) { if (mine) { DEC.get()[0] = 0; } }
    /** [SPEED 11-26] the running decision's deadline moved to t0 + ms when that is sooner (no decision running: nothing) */
    static void decShift(long ns) { final long[] d = DEC.get(); if (d[0] != 0) { d[0] += ns; } }
    static void decCap(long t0, long ms) { final long[] d = DEC.get(); if (d[0] != 0 && ms > 0) { d[0] = Math.min(d[0], t0 + ms * 1_000_000L); } }
    /** [VALUE] true = the last toEndOfTurn ended in a game over after its first scored turn end (a sampled future, not a
     *  model estimate); SearchFix.GO_RERUN */
    static final ThreadLocal<boolean[]> GO = ThreadLocal.withInitial(() -> new boolean[1]);
    static void clearGo() { GO.get()[0] = false; }
    static boolean lastGo() { return GO.get()[0]; }
    /** [VALUE] set the per-line clock floor of this decision (ms); returns the previous one */
    static long floor(long ms) { final long[] d = DEC.get(); final long o = d[1]; d[1] = ms; return o; }
    /** true = the decision's budget is spent (counted once per call site use by the caller) */
    static boolean decOver() { if (Ponder.stopped()) { return true; } final long v = DEC.get()[0]; return v != 0 && now() > v; }
    /** [PAR 11-27] the decision budget of this thread ([0] = deadline), for a probe that stops it while it runs */
    static long[] decState() { return DEC.get(); }
    /** [CLEAN3 11-14] the budget is spent by more than ms (the hard ceiling of the forced option lines: dms + DEC_CEIL_MS) */
    static boolean decOverBy(long ms) { final long v = DEC.get()[0]; return v != 0 && now() > v + ms * 1_000_000L; }
    static final long DEC_CEIL_MS = Long.getLong("ftab.dec.ceil", 2500L);
    static void decCut() { DEC_CUT.incrementAndGet(0); }
    static void tick() {
        if (Ponder.stopped()) { throw new LineTimeout(); }       // [PAR 11-27] the human answered: drop the ponder's line now
        WORK.incrementAndGet();
        final long[] d = DL.get();
        if (d[0] != 0 && now() > d[0]) {
            if (d[1] == 0) { d[1] = 1; LINE_TIMEOUTS.incrementAndGet(); }
            throw new LineTimeout();
        }
    }
    /** in-line attack declarations: 0 the set was invalid, 1 Forge's own set was invalid too, 2 no attackers is invalid too, 3 lines ended after 6 declarations in one turn */
    public static final java.util.concurrent.atomic.AtomicLongArray ATK_INVALID = new java.util.concurrent.atomic.AtomicLongArray(4);
    /** [FINT2] in-line block declarations: 0 the set was invalid (it is taken back: no block), 1 no block is invalid too (Forge's
     *  set stands), 2 a declared set already found invalid this turn refused without a line, 3 lines ended after 6 declarations
     *  in one turn, 4 a set under test (Lines.block) was invalid */
    public static final java.util.concurrent.atomic.AtomicLongArray BLK_INVALID = new java.util.concurrent.atomic.AtomicLongArray(5);
    /** [FINT2] abilities that threw while being played in a line: 0 abilities put aside (per game), 1 plays skipped inside lines, 2 candidate lines not run */
    public static final java.util.concurrent.atomic.AtomicLongArray SKIP = new java.util.concurrent.atomic.AtomicLongArray(3);
    static final boolean ATKFIX = BotConfig.CURRENT.lineAtkFix();
    static final boolean INBLK2 = BotConfig.CURRENT.inBlk2();
    public static final java.util.concurrent.atomic.AtomicLongArray INBLK2_CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static final boolean BLKFIX = BotConfig.CURRENT.lineBlkFix();
    static final boolean SKIPFIX = BotConfig.CURRENT.lineSkip();
    private static final Map<Game, Set<String>> BAN = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static String banKey(forge.game.spellability.SpellAbility sa) {
        final Card h = sa.getHostCard();
        return (h == null ? "?" : h.getName()) + "|" + (sa.isSpell() ? "S" : sa.isLandAbility() ? "L" : "A") + "|" + sa.getApi();
    }
    static boolean banned(Game game, forge.game.spellability.SpellAbility sa) {
        if (!SKIPFIX || sa == null || BAN.isEmpty()) { return false; }
        final Set<String> b = BAN.get(game);
        return b != null && b.contains(banKey(sa));
    }
    static void ban(Game game, forge.game.spellability.SpellAbility sa) {
        if (!SKIPFIX || sa == null || game == null) { return; }
        Set<String> b = BAN.get(game);
        if (b == null) { b = java.util.Collections.synchronizedSet(new HashSet<>()); BAN.put(game, b); }
        if (b.add(banKey(sa))) { SKIP.incrementAndGet(0); }
    }
    /** one line of counters (the end of a run; ACT2STAT can append it) */
    public static String stat() {
        return "line_clock=" + LINE_TIMEOUTS.get() + " dec_cut=" + DEC_CUT.get(0) + " dec_cut_decisions=" + DEC_CUT.get(1) + " line_caps=" + LINE_CAPS.get() + " mana_caps=" + MANA_CAPS.get() + " dependency_caps=" + DependencyBudget.CUTS.get() + " inline_attack_invalid=" + ATK_INVALID
            + " inline_block_invalid=" + BLK_INVALID + " ability_skips=" + SKIP + " line_ms=" + LINE_MS + (INBLK2 ? " INBLK2=" + INBLK2_CNT : "");
    }
    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { System.out.println("LINESTAT " + stat()); System.out.flush(); }));
        } catch (RuntimeException e) { /* no hook: the counters stay readable through stat() */ }
    }
    static void undoBlocks(Combat combat, Player defender) {
        for (final Card b : new ArrayList<>(combat.getAllBlockers())) {
            if (b.getController() == defender) { combat.undoBlockingAssignment(b); }
        }
    }

    /**
     * Forge's AI as a line's controller - THE BASE OF EVERY CONTROLLER OF A LINE (PassCtl, PassOnceCtl, FollowCtl).
     * [FINT2] The clock is asked wherever Forge's turn code can go round without reaching a priority: the attack and block
     * declarations (do / while until valid), combat damage assignment, optional triggers and costs, targets, a play.
     * Attack: more than 6 declarations in one turn end the line. Block: the set Forge's logic declares is validated
     * (CombatUtil.validateBlocks); invalid -> taken back (no block); no block invalid too -> Forge's set stands.
     * A play that throws puts the ability aside for the rest of the game's lines (ban); a choice of it is a pass.
     */
    /** [ENG2 11-14] the controllers inside lines extend OurAi: every decision Forge's AI made here is now one of our rules */
    static class AiCtl extends OurAi {
        private int aAtkTurn = -1, aAtkCalls, blkTurn = -1, blkCalls;
        AiCtl(Game game, Player p) { super(game, p, p.getLobbyPlayer()); }
        // [ENG 11-13] improvise inside lines as in the real game (RlController / Variants): Forge's AI never taps an artifact
        // creature for improvise, so the line of an improvise spell failed to pay and the spell was never played out
        @Override public java.util.Map<Card, forge.card.mana.ManaCostShard> chooseCardsForConvokeOrImprovise(forge.game.spellability.SpellAbility sa,
                forge.card.mana.ManaCost manaCost, forge.game.card.CardCollectionView untappedCards, boolean artifacts, boolean creatures, Integer maxReduction) {
            final java.util.Map<Card, forge.card.mana.ManaCostShard> r = super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction);
            return RlController.VARIANTS && artifacts && !creatures && maxReduction == null ? RlController.improvise(r, sa, manaCost, untappedCards, getPlayer()) : r;
        }
        final List<forge.game.spellability.SpellAbility> forgeChoose() {
            final List<forge.game.spellability.SpellAbility> r = super.chooseSpellAbilityToPlay();
            if (r != null && !r.isEmpty() && banned(getGame(), r.get(0))) { SKIP.incrementAndGet(1); return null; }
            return r;
        }
        final void forgeAttack(Player attacker, Combat combat) { super.declareAttackers(attacker, combat); }
        final void forgeBlock(Player defender, Combat combat) { super.declareBlockers(defender, combat); }
        /** counts the block declarations of one turn; over 6 the line ends */
        final int blockAsked(Player defender) {
            tick();
            final int turn = defender.getGame().getPhaseHandler().getTurn();
            if (turn != blkTurn) { blkTurn = turn; blkCalls = 0; }
            if (++blkCalls > 6) { BLK_INVALID.incrementAndGet(3); LINE_CAPS.incrementAndGet(); throw new LineTimeout("block declared " + blkCalls + " times in one turn"); }
            return blkCalls;
        }
        @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() { tick(); return forgeChoose(); }
        @Override public void declareAttackers(Player attacker, Combat combat) {
            tick();
            final int turn = attacker.getGame().getPhaseHandler().getTurn();
            if (turn != aAtkTurn) { aAtkTurn = turn; aAtkCalls = 0; }
            if (ATKFIX && ++aAtkCalls > 6) { ATK_INVALID.incrementAndGet(3); LINE_CAPS.incrementAndGet(); throw new LineTimeout("attack declared " + aAtkCalls + " times in one turn"); }
            // [CLEAN3 11-14] THE ATTACK SET UNDER TEST (Lines.attack): since OurAi replaced Forge's AI (ENG2) the set was handed to
            // Forge's attackOverride, which OurAi.declareAttackers never reads - every candidate line declared our rule's set, so
            // out != the set and only one declaration was ever scored (JUDGE: "every ATTACK decision offers one declaration")
            if (atkSet != null && attacker == getPlayer()) {
                final Map<Card, GameEntity> set = atkSet;
                atkSet = null;
                for (Map.Entry<Card, GameEntity> e : set.entrySet()) {
                    if (CombatUtil.canAttack(e.getKey(), e.getValue())) { combat.addAttacker(e.getKey(), e.getValue()); }
                }
                if (CombatUtil.validateAttackers(combat)) { cbtAtk(attacker, combat, "set-under-test"); return; }
                ATK_INVALID.incrementAndGet(0);
                combat.clearAttackers();
            }
            super.declareAttackers(attacker, combat);
            cbtAtk(attacker, combat, "ourai");
        }
        /** the attack set a line tests (once, at my first declaration of the line); null = our attack rule */
        Map<Card, GameEntity> atkSet;
        final void inBlock(Player defender, Combat combat) {
            if (INBLK2) { INBLK2_CNT.incrementAndGet(0); OurAi.block2(defender, combat); return; }
            super.declareBlockers(defender, combat);
        }
        @Override public void declareBlockers(Player defender, Combat combat) {
            blockAsked(defender);
            inBlock(defender, combat);
            if (BLKFIX && CombatUtil.validateBlocks(combat, defender) != null) {
                BLK_INVALID.incrementAndGet(0);
                undoBlocks(combat, defender);
                if (CombatUtil.validateBlocks(combat, defender) != null) {
                    BLK_INVALID.incrementAndGet(1);
                    inBlock(defender, combat);
                }
            }
            cbtBlk(defender, combat, getClass().getSimpleName());
        }
        @Override public boolean playChosenSpellAbility(forge.game.spellability.SpellAbility sa) {
            tick();
            try {
                return super.playChosenSpellAbility(sa);
            } catch (RuntimeException e) {
                ban(getGame(), sa);
                throw e;
            }
        }
        @Override public void notifyOfValue(forge.game.spellability.SpellAbility saSource, forge.game.GameObject realtedTarget, String value) {
            tick();
            super.notifyOfValue(saSource, realtedTarget, value);
        }
        @Override public Map<Card, Integer> assignCombatDamage(Card attacker, forge.game.card.CardCollectionView blockers, forge.game.card.CardCollectionView remaining,
                                                               int damageDealt, GameEntity defender, boolean overrideOrder) {
            tick();
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        @Override public boolean confirmAction(forge.game.spellability.SpellAbility sa, forge.game.player.PlayerActionConfirmMode mode, String message, List<String> options,
                                               Card cardToShow, Map<String, Object> params) {
            tick();
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        @Override public boolean confirmTrigger(forge.game.trigger.WrappedAbility wrapper) { tick(); return super.confirmTrigger(wrapper); }
        @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect replacementEffect, forge.game.spellability.SpellAbility effectSA,
                                                          GameEntity affected, String question) {
            tick();
            return super.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
        }
        @Override public boolean playTrigger(Card host, forge.game.trigger.WrappedAbility wrapperAbility, boolean isMandatory) {
            tick();
            return super.playTrigger(host, wrapperAbility, isMandatory);
        }
        @Override public boolean chooseTargetsFor(forge.game.spellability.SpellAbility currentAbility) { tick(); return super.chooseTargetsFor(currentAbility); }
    }

    /** true while the CURRENT THREAD is inside a look-ahead section (sample in, a line played or undone): drop the event */
    public static boolean active() { return SIM.get()[0] > 0; }
    /** the same for a game, from any thread (an observer that is called on another thread than the bot's) */
    public static boolean active(Game game) { return game != null && SIMG.containsKey(game); }

    /** broken[0] is set when a restore reported a problem: the caller stops using lines in this game */
    static Double trial(Game game, Player me, RlController ctl, GameMemento m, long salt, PlayerControllerAi mine, Supplier<Double> body,
                        boolean[] broken) {
        return trial(game, me, ctl, m, salt, mine, body, broken, 0);
    }

    static Double trial(Game game, Player me, RlController ctl, GameMemento m, long salt, PlayerControllerAi mine,
                        Supplier<Double> body, boolean[] broken, int world) {
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final forge.game.Match match = game.getMatch();
        final Double[] res = new Double[1];
        sim(game, 1);
        final boolean clock = clockStart();
        final PhaseSnap psn = PhaseSnap.capture(game);
        final CombatSnap cs = CombatSnap.capture(game);     // the memento does not see inside a Combat
        if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = true; }
        try {
            lineStart(ctl);
            if (HzDead.ON) { HzDead.ROOT.set(HzDead.alive(game)); HzDead.SHIFT.get()[0] = 0; }   // [FEAT9] ftab.fix.hzdead: the seats alive at the line's start
            MyRandom.setRandom(new java.util.Random(lineSeed(ctl, 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 7919L * ctl.st.asked + salt)));
            if (world > 0) { resample(game, me, ctl, world); }
            withControllers(game, new ArrayList<>(game.getPlayers()), 0, me, mine, () -> res[0] = body.get());
        } catch (Throwable e) {
            res[0] = null;
            if (!(e instanceof LineTimeout)) {       // [ENG 11-13] a line cut by the clock while a play is made is no error (LINE_TIMEOUTS counts it)
                Tab.G_LINE_ERR.incrementAndGet();
                Tab.noteError(e);
            }
        } finally {
            final long held = clockPause();
            if (HzDead.ON) { HzDead.ROOT.remove(); }   // [FEAT9]
            lineEnd(game);
            boolean ok;
            try {
                ok = m.restore();
            } catch (Throwable e) {
                ok = false;
            }
            if (cs != null) { cs.restore(); }
            if (psn != null) { psn.restore(); }
            storyLog(game, logN, "line");
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = false; }
            if (!ok || !m.problems.isEmpty()) { broken[0] = true; }
            sim(game, -1);
            clockResume(held, clock);
        }
        return res[0];
    }

    /** [FTAB4] option lines in which the cast-this-turn list grew / of those, the list was NOT back after the restore */
    static final java.util.concurrent.atomic.AtomicLongArray CASTLIST = new java.util.concurrent.atomic.AtomicLongArray(2);

    static void withAi(Game game, List<Player> ps, int i, Runnable body) {   // [FEAT2] package access (TrigTgt)
        if (i >= ps.size()) {
            body.run();
            return;
        }
        final Player p = ps.get(i);
        p.runWithController(() -> withAi(game, ps, i + 1, body), new AiCtl(game, p));
    }

    // Evaluate the result of the actual resolution, before continuation policy can
    // spend the cards drawn or obscure a forced elimination with a later combat.
    record Resources(int cards, int hand, int rivals, double goaded, int friendly, int enemy, int enemyHand, int committed, boolean response, int mana, int discarded, int pendingTokenHits, int projectedPower, int attackDraws, List<Card> unavailable) {
        // A creature removed from combat can no longer make its scheduled trade.
        // Project only isolated pairs. Multiple assignments need a damage order.
        static Set<Card> combatLosses(Combat combat) {
            if (combat == null) { return Set.of(); }
            final var blockers = combat.getAllBlockers();
            if (blockers.isEmpty()) { return Set.of(); }
            final Set<Card> losses = new HashSet<>();
            OurAi.clearAiCache();
            try {
                for (Card blocker : blockers) {
                    final var attackers = combat.getAttackersBlockedBy(blocker);
                    if (attackers.size() != 1) { continue; }
                    final Card attacker = attackers.get(0);
                    if (combat.getBlockers(attacker).size() != 1) { continue; }
                    final Player defender = blocker.getController();
                    if (OurAi.eKills(defender, attacker, blocker, combat)) { losses.add(attacker); }
                    if (!OurAi.eLives(defender, attacker, blocker, combat)) { losses.add(blocker); }
                }
                return losses;
            } finally { OurAi.clearAiCache(); }
        }

        // Applying the land-unlock prior to a mana permanent requires an actual
        // follow-up after paying for the source, including its colored costs.
        static List<Card> unavailableBeforeSource(Player me, int hostId) {
            final var hand = me.getCardsIn(ZoneType.Hand);
            for (Card source : hand) {
                if (source.getId() != hostId) { continue; }
                if (source.isLand() || source.getManaAbilities().isEmpty()) { break; }
                final List<Card> waiting = new ArrayList<>();
                for (Card c : hand) {
                    if (c != source && !c.isLand() && Tab.playableSpellOrLand(me, c) == null) { waiting.add(c); }
                }
                return waiting;
            }
            return List.of();
        }

        boolean unlockedSpell(Player me) {
            for (Card c : unavailable) {
                if (c.isInZone(ZoneType.Hand) && Tab.playableSpellOrLand(me, c) != null) { return true; }
            }
            return false;
        }

        // Unlike a permanent card, a token isn't included in cards. Trading away an
        // attack for a draw gives up a potential hit until blocked or damage is dealt.
        int cardGain(Resources after) {
            final int hitsLost = Math.max(0, pendingTokenHits - after.pendingTokenHits);
            return Math.max(0, Math.min(after.hand - hand, after.cards - cards - hitsLost));
        }

        // A paid discard that was replaced during resolution did not shrink the hand.
        static int lostDiscards(Player me, int startingHand, int startingDiscards) {
            final int paid = me.getDiscardedThisTurn().size() - startingDiscards;
            return paid <= 0 ? 0 : Math.max(0, Math.min(paid, startingHand - me.getCardsIn(ZoneType.Hand).size()));
        }

        // First strike can be gained or lost between damage steps. Use Forge's
        // recorded participants when available. Use the keywords only if this Forge build lacks the field.
        static boolean combatDamageRemaining(Combat combat, Card card) {
            if (card.hasDoubleStrike()) { return true; }
            final var dealt = CombatSnap.firstStrikers(combat);
            return dealt == null ? !card.hasFirstStrike() : !dealt.contains(card);
        }

        // Moving equipment can change the draw triggers of several attackers.
        // Ask Forge for their amounts on each side of the simulated move.
        static int attackDraws(Player me) {
            if (!me.canDraw()) { return 0; }
            int total = 0;
            for (Card c : me.getCreaturesInPlay()) {
                for (var trigger : c.getTriggers()) {
                    if (trigger.getMode() != forge.game.trigger.TriggerType.Attacks
                            || !trigger.getParamOrDefault("ValidCard", "").contains("Self")) { continue; }
                    final SpellAbility effect = trigger.getOverridingAbility();
                    if (effect == null || effect.getApi() != ApiType.Draw || !"You".equals(effect.getParam("Defined"))
                            || !CombatUtil.canAttack(c)) { continue; }
                    total += forge.game.ability.AbilityUtils.calculateAmount(c, effect.getParamOrDefault("NumCards", "1"), effect.copy(me));
                }
            }
            return total;
        }

        static Resources measure(Player me, int hostId) {
            final int hand = me.getCardsIn(ZoneType.Hand).size();
            int cards = hand, rivals = 0, friendly = 0, enemy = 0, enemyHand = 0;
            int mana = me.getManaPool().totalMana();
            double goaded = 0;
            final var phase = me.getGame().getPhaseHandler();
            final boolean beforeBlocks = phase.is(PhaseType.COMBAT_DECLARE_ATTACKERS);
            final boolean betweenDamageSteps = phase.is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE);
            final Combat combat = beforeBlocks || phase.is(PhaseType.COMBAT_DECLARE_BLOCKERS) || betweenDamageSteps
                    ? me.getGame().getCombat() : null;
            final Set<Card> losses = combatLosses(phase.is(PhaseType.COMBAT_DECLARE_BLOCKERS) ? combat : null);
            int pendingTokenHits = 0, projectedPower = 0;
            boolean equipment = false;
            for (Player q : me.getGame().getPlayers()) {
                if (q.hasLost()) { continue; }
                final boolean opponent = me.isOpponentOf(q);
                if (opponent) { rivals++; enemyHand += q.getCardsIn(ZoneType.Hand).size(); }
                for (Card c : q.getCardsIn(ZoneType.Battlefield)) {
                    if (q == me) {
                        if (c.getId() == hostId && c.isEquipment()) { equipment = true; }
                        if (!c.isToken()) { cards++; }
                        else if (combat != null && (beforeBlocks ? combat.isAttacking(c) && !combat.isBlocked(c) : combat.isUnblocked(c))
                                && c.getNetCombatDamage() > 0
                                && (!betweenDamageSteps || combatDamageRemaining(combat, c))) { pendingTokenHits++; }
                        // Estimate available sources in the existing board scan. Count floating
                        // mana too, so tapping a source to float mana is not itself a cost.
                        if (!c.isTapped() && !c.getManaAbilities().isEmpty()) { mana++; }
                    }
                    if (!c.isCreature()) { continue; }
                    // Cleanup scoring runs before temporary pumps expire. Estimate the
                    // lasting swing for the rest of the board, excluding the new body.
                    int power = c.getNetPower();
                    if (!c.getPTBoostTable().isEmpty()) {
                        for (var boost : c.getPTBoostTable().column(0L).values()) { power -= boost.getLeft(); }
                    }
                    power = Math.max(0, power);
                    if (opponent) {
                        enemy += power;
                        if (c.isGoadedBy(me)) { goaded += power / (double) Math.max(1, me.getLife()); }
                    } else if (c.getId() != hostId) { friendly += power; }
                    // Keep actual losses separate for the exchange-cost feature.
                    if (!losses.contains(c)) {
                        projectedPower += opponent ? -power : c.getId() != hostId ? power : 0;
                    }
                }
            }
            // Preserve the option to respond when a crack-back is already lethal.
            boolean response = false;
            if (enemy >= me.getLife() && phase.getPlayerTurn() == me && phase.is(PhaseType.MAIN1)
                    && DeltaRanker.ACTIVE.hasOptionWeight("opt_lost_response")
                    && Tab.exposure(me, Set.of(), false) >= 1) {
                for (Card c : me.getCardsIn(ZoneType.Hand)) {
                    if ((c.isInstant() || c.hasKeyword(forge.game.keyword.Keyword.FLASH))
                            && Tab.playableSpellOrLand(me, c) != null) { response = true; break; }
                }
            }
            return new Resources(cards, hand, rivals, goaded, friendly, enemy, enemyHand, committed(me), response, mana, me.getDiscardedThisTurn().size(), pendingTokenHits, projectedPower,
                    equipment && phase.getPlayerTurn() == me && phase.is(PhaseType.MAIN1) ? attackDraws(me) : 0,
                    phase.getPlayerTurn() == me && (phase.is(PhaseType.MAIN1) || phase.is(PhaseType.MAIN2))
                    && me.getGame().getStack().isEmpty() ? unavailableBeforeSource(me, hostId) : List.of());
        }

        // Removing the last legal permanent target can also spend an opposing
        // spell. Count only actual cards on the stack, never triggers or copies.
        static int committed(Player me) {
            final Game game = me.getGame();
            if (game.getStack().isEmpty()) { return 0; }
            int count = 0;
            spells: for (var item : game.getStack()) {
                final SpellAbility spell = item.getSpellAbility();
                if (!spell.isSpell() || spell.isCopied() || !me.isOpponentOf(item.getActivatingPlayer())) { continue; }
                boolean live = false;
                for (SpellAbility part = spell; part != null; part = part.getSubAbility()) {
                    for (var target : part.getTargets()) {
                        if (!(target instanceof Card card)) { continue spells; }
                        final Card now = game.getCardState(card);
                        if (now != null && now.equalsWithGameTimestamp(card) && now.isInZone(ZoneType.Battlefield)
                                && part.canTarget(card, true)) { live = true; }
                    }
                }
                if (live) { count++; }
            }
            return count;
        }

        double delta(Player me, SpellAbility sa) {
            return delta(me, sa.getHostCard().getId(), sa.isActivatedAbility(), sa);
        }

        double delta(Player me, int hostId, boolean activation) {
            return delta(me, hostId, activation, null);
        }

        int exchangeCost(Resources after, int lost, SpellAbility sa) {
            final int given = Math.max(0, after.enemyHand - enemyHand);
            // An extra draw mode can replace the spell even when neither side loses
            // a creature. Count the actual cards spent, not the text of the chosen modes.
            final boolean drawChoice = sa != null && sa.isSpell() && sa.getApi() == ApiType.Charm
                    && sa.hasParam("MinCharmNum") && sa.hasParam("CharmNum")
                    && sa.getAdditionalAbilityList("Choices").stream()
                            .anyMatch(mode -> mode.getApi() == ApiType.Draw && !mode.hasParam("ModeCost"));
            if (!drawChoice && after.enemy >= enemy && after.friendly >= friendly && given == 0) { return lost; }
            return Math.max(lost, cards - after.cards + given - Math.max(0, committed - after.committed));
        }

        private double delta(Player me, int hostId, boolean activation, SpellAbility sa) {
            final Resources after = measure(me, hostId);
            final DeltaRanker ranker = DeltaRanker.ACTIVE;
            final int gain = cardGain(after) + Integer.signum(after.attackDraws - attackDraws);
            final int swing = after.projectedPower - projectedPower;
            final int spent = exchangeCost(after, activation ? lostDiscards(me, hand, discarded) : 0, sa);
            // A second paid equip can undo the first for a tiny search-score gain.
            // Keep credit for extra draws or power, and leave free moves alone.
            final boolean redundantEquip = sa != null && sa.isEquip() && sa.getResolvedThisTurn() > 1
                    && mana > after.mana && attackDraws > 0 && gain == 0 && swing == 0;
            final double material = ranker.optDelta("opt_activation_card_gain", activation ? Math.min(1, gain) : 0)
                    + (redundantEquip ? ranker.optDelta("opt_spent_no_effect", 1) : 0)
                    + ranker.optDelta("opt_activation_mana_spent", activation ? Math.max(0, mana - after.mana) : 0)
                    + ranker.optDelta("opt_goader", Math.min(1, after.goaded - goaded))
                    + ranker.optDelta("opt_opponent_out", rivals - after.rivals)
                    + ranker.optDelta("opt_team_power", swing)
                    + ranker.optDelta("opt_lost_response", response && !after.response && swing <= 0 ? 1 : 0)
                    + ranker.optDelta("opt_exchange_cost", spent)
                    + (!activation && unlockedSpell(me) ? ranker.optDelta("opt_land_unlocks_cast", 1) : 0);
            // Keep very large token boards out of the terminal score range.
            return Math.max(-1.0, Math.min(1.0, material));
        }
    }

    /**
     * [FTAB4, Tab key fopt=1] ONE OPTION LINE WITHOUT A CAPTURE OF ITS OWN: what RlController.tryOptions does for
     * option idx (the same random stream, fresh Forge AI controllers while the play is made and resolved back to the
     * stack size it had, land = resolved, spell / ability = ComputerUtil.handlePlayingSpellAbility), but restored
     * from the decision's memento m (the state every line of the decision starts from) instead of a third snapshot.
     */
    static Double option(Game game, Player me, RlController ctl, GameMemento m, int idx, forge.game.spellability.SpellAbility sa,
                         Supplier<Double> eval, boolean[] broken) {
        return option(game, me, ctl, m, idx, sa, eval, broken, 0);
    }

    static Double option(Game game, Player me, RlController ctl, GameMemento m, int idx, SpellAbility sa,
                         Supplier<Double> eval, boolean[] broken, int sample) {
        return option(game, me, ctl, m, idx, sa, eval, broken, sample, 0);
    }

    // Both sides of a contest start from the same masked memento. Use a
    // separate RNG for hidden cards so action-specific randomness cannot
    // change the opponent's hand. Each trial restores m in its finally block.
    private static void resample(Game game, Player me, RlController ctl, int world) {
        OS.get().resampled = true;
        boolean forecast = OS.get().forecast != null;
        // Use the same deals at successive priority windows this turn. Waiting
        // until the second main phase alone should not erase a sampled threat.
        long decision = forecast ? game.getPhaseHandler().getTurn() : ctl.st.asked;
        hide(game, me, new java.util.Random(0x9E3779B97F4A7C15L * (ctl.gameId + 1)
                + 104729L * decision + 7919L * (forecast ? 1 : world)), forecast ? world : 0);
    }

    // The normal fast path resolves the initial cast before the continuation
    // controllers take over. Give Forge priority on the sampled stack first.
    private static void responseWindow(Game game, Player me, Tab tab) {
        game.getPhaseHandler().setPriority(me);
        withMineAndPassingOpponents(game, new ArrayList<>(game.getPlayers()), 0, me,
                new FollowCtl(game, me, tab), () -> {
                    while (!game.getStack().isEmpty() && !game.isGameOver()) {
                        tick();
                        game.getPhaseHandler().mainLoopStep();
                    }
                });
    }

    static Double option(Game game, Player me, RlController ctl, GameMemento m, int idx, SpellAbility sa,
                         Supplier<Double> eval, boolean[] broken, int sample, int world) {
        if (banned(game, sa)) { SKIP.incrementAndGet(2); return null; }     // [FINT2] it threw while being played in a line of this game
        if (DBG_CBT) { System.out.println("CBTLINE OPTION " + idx + " " + sa); }   // [INLINE] debug
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final forge.game.Match match = game.getMatch();
        final Double[] res = new Double[1];
        sim(game, 1);
        final boolean clock = clockStart();
        final PhaseSnap psn = PhaseSnap.capture(game);
        final CombatSnap cs = CombatSnap.capture(game);
        final TrialGuard ag = TrialGuard.ability(sa);
        ctl.markTrialDirty();
        final int cast0 = game.getStack().getSpellsCastThisTurn().size();   // check: a restore puts Forge's cast-this-turn list back
        final boolean[] grew = new boolean[1];
        SearchFix.NOOP_HIT.get()[0] = false;
        DeltaRanker.LAST_OPT_NO_EFFECT.get()[0] = false;
        Noop2.RAW.get()[0] = false; Noop2.PT.get()[0] = false;   // [FEAT6] ftab.fix.noop2
        SearchFix.NOOP_NOTGT.get()[0] = false;   // [FEAT3]
        SearchFix.NOOP_ALT.get()[0] = false;     // [FEAT4]
        SearchFix.LINE_TGT.remove();             // [FEAT3] ftab.fix.srchtgt
        final boolean trackNoop = SearchFix.NOOP || (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect"));
        final SearchFix.Sig sig0 = trackNoop && SearchFix.noopCandidate(me, sa) ? SearchFix.sig(game, me, sa) : null;   // [VALUE]
        final boolean act3 = sig0 != null && SearchFix.actCandidate(sa);   // [FEAT9] ftab.fix.noop3
        final Card host0 = sa.getHostCard();   // [FEAT6] ftab.fix.noop2: a cast moves the host; the option's own SpellAbility is not in the memento
        if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = true; }
        try {
            lineStart(ctl);
            if (HzDead.ON) { HzDead.ROOT.set(HzDead.alive(game)); HzDead.SHIFT.get()[0] = 0; }   // [FEAT9] ftab.fix.hzdead: the seats alive at the line's start
            MyRandom.setRandom(new java.util.Random(lineSeed(ctl, 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 1000003L * ctl.st.asked + idx)));
            if (world > 0) { resample(game, me, ctl, world); }
            // Only shuffle the masked library inside a trial. The memento restores
            // the common starting order for the other options.
            if (sample > 0) {
                final var library = me.getZone(ZoneType.Library);
                final List<Card> cards = new ArrayList<>(library.getCards());
                java.util.Collections.shuffle(cards, new java.util.Random(lineSeed(ctl, ctl.gameId) + 7919L * sample));
                library.setCards(cards);
            }
            final int stack0 = game.getStack().size();
            final Resources before = DeltaRanker.ACTIVE == null ? null : Resources.measure(me, sa.getHostCard().getId());
            final Map<Player, List<Card>> topBefore = snapOppTopLib(me);
            withAi(game, new ArrayList<>(game.getPlayers()), 0, () -> {
                final boolean played;
                if (sa.isLandAbility()) {
                    played = sa.canPlay();
                    if (played) { sa.resolve(); }
                } else {
                    boolean pl;
                    try {
                        pl = forge.ai.ComputerUtil.handlePlayingSpellAbility(me, sa, s -> { RlController.cmcXFix(me, s); s.setupTargets(); if (Noop2.FORCE.get() != null) { Noop2.force(s); } if (sig0 != null) { SearchFix.noteTargets(s); } RlController.targetCostFix(me, s); RlController.pumpTapFix(me, s); if (TrigTgt.ON) { TrigTgt.lineDivide(me, s); } if (s.isTargetNumberValid()) { PayPlan.prefloat(me, s); } if (SearchFix.SRCHTGT) { SearchFix.LINE_TGT.set(SearchFix.recTargets(s)); } });
                    } catch (RuntimeException e) {
                        ban(game, sa);
                        throw e;
                    }
                    played = pl;
                }
                if (!played) { return; }
                grew[0] = game.getStack().getSpellsCastThisTurn().size() > cast0;
                final Set<Card> affected = new HashSet<>();
                game.getAction().checkStateEffects(false, affected);
                game.getStack().addAllTriggeredAbilitiesToStack();
                Tab active = ACT.get();
                if (stack0 == 0 && !game.getStack().isEmpty() && active != null && OS.get().forecast != null
                        && !game.isGameOver() && RoundPlan.hasResponder(me)) {
                    responseWindow(game, me, active);
                }
                int guard = 0;
                while (game.getStack().size() > stack0 && !game.isGameOver() && guard++ < 200) {
                    tick();
                    game.getStack().resolveStack();
                    game.getAction().checkStateEffects(false, affected);
                    game.getStack().addAllTriggeredAbilitiesToStack();
                }
                restoreOppTopLib(topBefore);
                if (sig0 != null && game.getStack().size() <= stack0 && !game.isGameOver()) {   // [VALUE] do-nothing filter
                    SearchFix.NOOP_HIT.get()[0] = SearchFix.nothingButMine(sig0, SearchFix.sig(game, me, sa));
                    Noop2.RAW.get()[0] = SearchFix.NOOP_HIT.get()[0];   // [FEAT6] ftab.fix.noop2: the verdict before the exemptions
                    if (SearchFix.NOOP_HIT.get()[0] && SearchFix.NOOP_NOTGT.get()[0]) {   // [FEAT3] a targetless simulated cast: no verdict
                        SearchFix.NOOP_HIT.get()[0] = false;
                        System.out.println("NOOPSKIP option=" + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " (simulated without the targets it asks for)");
                    }
                    // [FEAT4 11-27] ftab.fix.noop.pertgt / ftab.fix.noop.visible (default ON): no verdict from one target choice when
                    // other legal targets exist, nor for a play whose result depends on hidden library cards
                    final String why4 = SearchFix.NOOP_HIT.get()[0] ? SearchFix.noVerdict(sa) : null;
                    if (why4 != null && SearchFix.NOOP_PERTGT && SearchFix.NOOP_ALT.get()[0]) { Noop2.PT.get()[0] = true; }   // [FEAT6] per-target exemption
                    if (why4 != null) {
                        SearchFix.NOOP_HIT.get()[0] = false;
                        SearchFix.CNT2.incrementAndGet(11);
                        System.out.println("NOOPSKIP option=" + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " (" + why4 + ")");
                    }
                    if (act3) {   // [FEAT9] ftab.fix.noop3 (b): an activation judged
                        SearchFix.NOOP3_CNT.incrementAndGet(1);
                        if (SearchFix.NOOP_HIT.get()[0]) { SearchFix.NOOP3_CNT.incrementAndGet(2); System.out.println("NOOP3 act do-nothing option=" + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " | " + sa); }
                    }
                    DeltaRanker.LAST_OPT_NO_EFFECT.get()[0] = SearchFix.NOOP_HIT.get()[0];
                }
                final double bonus = before == null || game.isGameOver() ? 0 : before.delta(me, sa);
                final boolean winsNow = game.isGameOver() && Tab.over(game, me) == 1.0;
                res[0] = eval.get();
                if (res[0] != null && Math.abs(res[0]) < 40) { res[0] += bonus; }
                // Break ties among winning rollouts in favor of a win on resolution.
                if (winsNow && res[0] != null && res[0] >= 100.0) { res[0] += 1.0; }
                if (!SearchFix.NOOP && res[0] != null && DeltaRanker.ACTIVE != null && DeltaRanker.LAST_OPT_NO_EFFECT.get()[0]
                        && DeltaRanker.ACTIVE.hasOptionWeight("opt_spent_no_effect")) {
                    res[0] = res[0] + DeltaRanker.ACTIVE.optDelta("opt_spent_no_effect", 1.0);
                }
            });
        } catch (Throwable e) {
            res[0] = null;
            if (!(e instanceof LineTimeout)) {       // [ENG 11-13] a line cut by the clock while a play is made is no error (LINE_TIMEOUTS counts it)
                Tab.G_LINE_ERR.incrementAndGet();
                Tab.noteError(e);
            }
        } finally {
            final long held = clockPause();
            if (HzDead.ON) { HzDead.ROOT.remove(); }   // [FEAT9]
            lineEnd(game);
            boolean ok;
            try {
                ok = m.restore();
            } catch (Throwable e) {
                ok = false;
            }
            if (cs != null) { cs.restore(); }
            if (psn != null) { psn.restore(); }
            if (ag != null) { ag.restore(); }
            storyLog(game, logN, "option " + idx + " " + sa.getHostCard());
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = false; }
            if (!ok || !m.problems.isEmpty()) { broken[0] = true; }
            if (Noop2.ON && host0 != null && sa.getHostCard() != host0) { Noop2.CNT.incrementAndGet(3); sa.setHostCard(host0); }   // [FEAT6] noop2: the option's host put back
            sim(game, -1);
            if (grew[0]) {
                CASTLIST.incrementAndGet(0);
                if (game.getStack().getSpellsCastThisTurn().size() != cast0) { CASTLIST.incrementAndGet(1); }
            }
            clockResume(held, clock);
        }
        return res[0];
    }

    // A rollout tries one defense. Also account for a legal counterplay it may miss.
    // Score the worst exposed attacker once, so one blocker cannot eat an entire army.
    static double tradeRisk(Combat combat) {
        if (DeltaRanker.ACTIVE == null || !DeltaRanker.ACTIVE.hasOptionWeight("opt_attack_trade_risk")) { return 0; }
        double risk = 0;
        final var attackers = combat.getAttackers();
        if (attackers.isEmpty()) { return 0; }
        final boolean exposed = Tab.exposure(combat.getAttackingPlayer(), attackers, false) >= 1;
        final Map<Player, Integer> damage = new HashMap<>();
        for (Card a : attackers) {
            final Player def = combat.getDefenderPlayerByAttacker(a);
            if (def == null) { continue; }
            final int through = damage.computeIfAbsent(def, q -> Lethal.afterBlocks(q, new ArrayList<>(combat.getAttackersOf(q))));
            if (through >= def.getLife()) { continue; }
            // An unfavorable block costs less when the rest of the attack gets
            // through. Discount by damage that can still reach this defender.
            final double cost = exposed ? 1.0 : 1.0 / (1.0 + through / (double) Math.max(1, a.getNetCombatDamage()));
            if (cost <= risk) { continue; }
            final boolean solo = CombatUtil.canAttackerBeBlockedWithAmount(a, 1, def);
            final List<Card> blockers = new ArrayList<>();
            for (Card b : def.getCreaturesInPlay()) {
                if (!CombatUtil.canBlock(a, b)) { continue; }
                // Even a surviving attacker may tap for no damage into a free block.
                if (solo && !a.canBeDestroyed() && !a.hasKeyword(Keyword.VIGILANCE)
                        && !a.hasKeyword(Keyword.TRAMPLE) && OurAi.eLives(def, a, b, combat)) { risk = cost; }
                if (solo && OurAi.eKills(def, a, b, combat)
                        && (OurAi.eLives(def, a, b, combat) || a.isCommander() || OurAi.val(a) >= OurAi.val(b))) { risk = cost; }
                if (risk >= cost) { break; }
                if (!solo) { blockers.add(b); }
            }
            if (!solo && CombatUtil.canAttackerBeBlockedWithAmount(a, 2, def)) {
                for (int i = 0; risk < cost && i < blockers.size(); i++) {
                    for (int j = 0; risk < cost && j < i; j++) {
                        final Card x = blockers.get(i), y = blockers.get(j);
                        if (OurAi.gangKills(def, a, x, y, combat)
                                && OurAi.gangLoss(def, a, List.of(x, y), combat) <= OurAi.val(a)) { risk = cost; }
                    }
                }
            }
        }
        return risk;
    }

    /**
     * One attack declaration tried: decl == null = Forge's AI declares; else exactly decl (attacker -> defender).
     * out receives what was really declared (attacker id -> defender). eval is called at the second main phase.
     */
    static Double attack(Game game, Player me, RlController ctl, GameMemento m, long salt, Map<Card, GameEntity> decl,
                         Map<Integer, GameEntity> out, Supplier<Double> eval, boolean[] broken) {
        final AiCtl mine = new AiCtl(game, me);
        if (DBG_CBT) { System.out.println("CBTLINE ATTACK salt=" + salt + " " + decl); }   // [INLINE] debug
        if (decl != null) { mine.atkSet = new LinkedHashMap<>(decl); }   // [CLEAN3 11-14] was Forge AI's setAttackOverride, which OurAi never reads
        return trial(game, me, ctl, m, salt, mine, () -> {
            final PhaseHandler ph = game.getPhaseHandler();
            final Combat combat = game.getCombat();
            if (combat == null) { return null; }
            combat.clearAttackers();
            ph.devDeclareAttackers();
            final Combat c2 = game.getCombat();
            if (c2 != null) {
                for (Card a : c2.getAttackers()) {
                    if (a.getController() == me) { out.put(a.getId(), c2.getDefenderByAttacker(a)); }
                }
            }
            final double risk = c2 == null ? 0 : tradeRisk(c2);
            if (!game.isGameOver()) {
                ph.devAdvanceToPhase(PhaseType.CLEANUP, () -> resolve(game));
            }
            final Double value = eval.get();
            if (value == null || risk == 0 || Math.abs(value) >= 40) { return value; }
            return value + DeltaRanker.ACTIVE.optDelta("opt_attack_trade_risk", risk);
        }, broken);
    }

    /**
     * One block tried: decl == null = Forge's AI blocks; else exactly decl (blocker -> attacker). out receives what
     * was really declared (blocker id -> first attacker it blocks). Two-player games only (the step asks every
     * defender again). eval is called at the second main phase.
     */
    static Double block(Game game, Player me, RlController ctl, GameMemento m, long salt, Map<Card, Card> decl, Map<Integer, Card> out,
                        Supplier<Double> eval, boolean[] broken) {
        if (BLOCK_TBA == null) { return null; }
        // [FINT2] a set already found invalid at this decision point is not declared again
        final String sig = decl == null ? null : blockSig(game, me, decl);
        if (sig != null && BLKFIX && BADBLK.get().contains(sig)) { BLK_INVALID.incrementAndGet(2); return null; }
        if (DBG_CBT) { System.out.println("CBTLINE BLOCK salt=" + salt + " " + decl); }   // [INLINE] debug
        final boolean[] invalid = new boolean[1];
        final PlayerControllerAi mine = decl == null ? new AiCtl(game, me)
                : new AiCtl(game, me) {
                    @Override public void declareBlockers(Player defender, Combat combat) {
                        if (defender != me) {
                            super.declareBlockers(defender, combat);
                            return;
                        }
                        // a team's block is asked again until it is legal as a whole: the set is declared once, then none
                        if (blockAsked(defender) > 1) { undoBlocks(combat, defender); invalid[0] = true; return; }
                        for (Map.Entry<Card, Card> e : decl.entrySet()) {
                            if (CombatUtil.canBlock(e.getValue(), e.getKey(), combat)) {
                                combat.addBlocker(e.getValue(), e.getKey());
                            } else {
                                invalid[0] = true;
                            }
                        }
                        if (CombatUtil.validateBlocks(combat, defender) != null) { invalid[0] = true; }
                    }
                };
        return trial(game, me, ctl, m, salt, mine, () -> {
            final PhaseHandler ph = game.getPhaseHandler();
            try {
                BLOCK_TBA.invoke(ph);
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof Error) { throw (Error) e.getCause(); }       // the line's clock / count
                throw new IllegalStateException(e.getCause() == null ? e : e.getCause());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            if (invalid[0]) {
                BLK_INVALID.incrementAndGet(4);
                if (sig != null && BLKFIX) { final Set<String> bad = BADBLK.get(); if (bad.size() > 256) { bad.clear(); } bad.add(sig); }
                return null;
            }
            final Combat c2 = game.getCombat();
            if (c2 != null) {
                for (Card b : c2.getAllBlockers()) {
                    if (b.getController() != me) { continue; }
                    for (Card a : c2.getAttackersBlockedBy(b)) {
                        out.put(b.getId(), a);
                        break;
                    }
                }
            }
            if (!game.isGameOver()) {
                ph.devAdvanceToPhase(PhaseType.CLEANUP, () -> resolve(game));
            }
            return eval.get();
        }, broken);
    }

    private static final ThreadLocal<Set<String>> BADBLK = ThreadLocal.withInitial(HashSet::new);
    /** the declared set with its decision point: game, turn, the attackers, blocker -> attacker pairs (card ids, sorted) */
    private static String blockSig(Game game, Player me, Map<Card, Card> decl) {
        final List<String> pr = new ArrayList<>();
        for (Map.Entry<Card, Card> e : decl.entrySet()) { pr.add(e.getKey().getId() + ">" + e.getValue().getId()); }
        java.util.Collections.sort(pr);
        final List<Integer> at = new ArrayList<>();
        final Combat c = game.getCombat();
        if (c != null) { for (Card a : c.getAttackers()) { at.add(a.getId()); } }
        java.util.Collections.sort(at);
        return System.identityHashCode(game) + ":" + game.getPhaseHandler().getTurn() + ":" + me.getId() + ":" + at + ":" + pr;
    }

    /** [FINT2, FPOD's hook g] the defender a line's attack record is about: Pod.modelOpp (two players: the opponent); any
     *  failure or no answer -> the last other player, as before the hook */
    static Player podDef(Player me) {
        Player d = null;
        try {
            d = Pod.modelOpp(me.getGame(), me, false);
        } catch (RuntimeException e) {
            d = null;
        }
        if (d == null) { for (Player q : me.getGame().getPlayers()) { if (q != me) { d = q; } } }
        return d;
    }
}

/**
 * End-of-turn listener for lookahead rollouts (Lines.toEndOfTurn) and per-turn land-drop tracking.
 */
final class Eot {
    final Game game;
    public final int[] landsPlayed;
    public boolean muted;
    public Runnable hook;

    public Eot(Game game, long gameId, ToIntFunction<Player> mulls, int[] src) {
        this.game = game;
        this.landsPlayed = new int[game.getRegisteredPlayers().size()];
    }

    @Subscribe
    public void on(GameEventTurnPhase e) {
        if (e.phase() == PhaseType.CLEANUP) {
            final List<Player> all = game.getRegisteredPlayers();
            for (int i = 0; i < all.size() && i < landsPlayed.length; i++) {
                landsPlayed[i] = all.get(i).getPlayedLandsThisTurn().size();
            }
        }
    }

    public int landsPlayed(Player p) {
        final int i = game.getRegisteredPlayers().indexOf(p);
        return i >= 0 && i < landsPlayed.length ? landsPlayed[i] : 0;
    }

    @Subscribe
    public void on(GameEventTurnEnded e) {
        if (muted && hook != null) {
            hook.run();
        }
    }
}

/**
 * [CACHE 11-27] measurement for sharing the opponents' turn passes between my option lines. While a PRIORITY search runs,
 * every engine event is put in one segment: 0 the rest of the deciding seat's current turn, 1 an opponent's turn, 2 my
 * next turn, 3 the team mate's turn. OPPSTAT (Lines) says how often the opponents' plays differ between sibling lines.
 */
final class Reuse {
    private Reuse() {}
    static final boolean LOG = BotConfig.CURRENT.reuseLog();
    static volatile Player decP;
    static volatile int decTurn = -1;
    static final java.util.concurrent.atomic.AtomicLongArray SEG = new java.util.concurrent.atomic.AtomicLongArray(5);
    /** 0 searched priority decisions, 1 lines in them */
    static final java.util.concurrent.atomic.AtomicLongArray DEC = new java.util.concurrent.atomic.AtomicLongArray(2);
    static void event(Game g) {
        final Player me = decP;
        if (me == null) { SEG.incrementAndGet(4); return; }
        try {
            final PhaseHandler ph = g.getPhaseHandler();
            final Player t = ph.getPlayerTurn();
            final int seg = ph.getTurn() == decTurn ? 0 : t == null ? 4 : Pod.isOpp(me, t) ? 1 : t == me || t.getId() == me.getId() ? 2 : 3;
            SEG.incrementAndGet(seg);
        } catch (RuntimeException e) { SEG.incrementAndGet(4); }
    }
    // Record the chosen actions and first turn end for reuse during this decision.
    static volatile boolean rec;
    static volatile double curV1 = Double.NaN;
    static volatile String curSig;
    static long[] evAt() { return new long[]{SEG.get(0), SEG.get(1) + SEG.get(2) + SEG.get(3)}; }
    static List<Object[]> curPlan = new ArrayList<>();
    static void begin() { rec = true; curV1 = Double.NaN; curSig = null; curPlan = new ArrayList<>(); }
    /** -Dplay.reuse.plan.exec=true: follow-up decisions of my turn answered by the earlier chosen line's plan (see execIdx) */
    static final boolean EXEC = BotConfig.CURRENT.reusePlanExec();
    static final boolean PLAN = EXEC || Boolean.getBoolean("play.reuse.plan"), NOISE = Boolean.getBoolean("play.reuse.noise");
    /** the chosen option's lead over the runner-up (line scores) the plan's search must have had */
    static final double LEAD = BotConfig.CURRENT.reusePlanLead();
    /** [FEAT3 11-27] the planned play's step score must lead every other offered play of its kind by this much: the plan after
     *  the searched first play is the line's continuation, i.e. the step model's greedy pick (Tab.planOne), never compared by the
     *  search, so it is trusted only where the step model is clear */
    static final double PGAP = BotConfig.CURRENT.reusePlanGap();
    static void strict(Player me, String why) {
        System.out.println("PLANSTRICT seat=" + me.getGame().getRegisteredPlayers().indexOf(me) + " turn=" + me.getGame().getPhaseHandler().getTurn() + " " + why);
    }
    /** 0 plays answered by the plan, 1 passes answered by the plan, 2 follow-ups refused for a small lead, 3 refused PASS (alternatives not valued) */
    static final java.util.concurrent.atomic.AtomicLongArray EXE = new java.util.concurrent.atomic.AtomicLongArray(4);
    // Casting a permanent does not evaluate its newly available activated abilities.
    static String planOption(Decision.Opt o) {
        return o.ref instanceof SpellAbility sa && sa.getHostCard() != null
                ? o.k + "|" + RlController.key(sa) : null;
    }

    /** the option the plan answers at this decision, or -1 (fresh search): same turn, phase and state as the line saw, the
     *  planned play offered and not filtered, the plan's search had a clear lead, a PASS only when alternatives were valued */
    @SuppressWarnings("unchecked")
    static int execIdx(Game g, Player me, Decision d, String[] why, boolean cut, double[] pa) {
        try {
            final PhaseHandler ph = g.getPhaseHandler();
            if (ph.getPlayerTurn() != me || !g.getStack().isEmpty()) { return -1; }
            if (PLANS.size() > 64) { PLANS.clear(); }
            if (TP.size() > 64) { TP.clear(); }
            final Object[] st = PLANS.get(me.getId());
            if (st == null || (Integer) st[2] != ph.getTurn()) { return -1; }
            final List<Object[]> pl = (List<Object[]>) st[0];
            final int pos = (Integer) st[1];
            if (pos >= pl.size()) { return -1; }
            final Object[] e = pl.get(pos);
            if (!String.valueOf(ph.getPhase()).equals(e[0]) || !stateSig(me).equals(e[3])) { return -1; }
            if (st.length < 5 || (Double) st[3] < LEAD) { EXE.incrementAndGet(2); return -1; }
            final int host = (Integer) e[1];
            if (host == -1) {
                // Safe subset-guarded PASS reuse: accept planned PASS only when stateSig matched, lead >= LEAD, and
                // every currently legal non-PASS option was already valued at the earlier search (no new card became castable).
                if (st.length >= 6 && st[5] instanceof Set<?>) {
                    final Set<?> prevValued = (Set<?>) st[5];
                    boolean allPrevValued = true;
                    for (int i = 1; i < d.opts.size(); i++) {
                        if (cut && why[i] != null) { continue; }
                        final String key = planOption(d.opts.get(i));
                        if (key == null || !prevValued.contains(key)) { allPrevValued = false; break; }
                    }
                    if (allPrevValued) {
                        EXE.incrementAndGet(1);
                        return 0;
                    }
                }
                EXE.incrementAndGet(3); strict(me, "refused PASS");
                return -1;
            }
            final boolean land = (Boolean) e[2];
            for (int i = 1; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                if (cut && why[i] != null) { continue; }
                if (!(o.ref instanceof SpellAbility) || ((SpellAbility) o.ref).getHostCard() == null || ((SpellAbility) o.ref).getHostCard().getId() != host) { continue; }
                if (land ? !"land".equals(o.k) : !"cast".equals(o.k)) { continue; }
                if (CacheFix.ON && !land && CacheFix.nonPermanent((SpellAbility) o.ref)) { EXE.incrementAndGet(2); CacheFix.CNT.incrementAndGet(1); strict(me, "refused " + o.n + " (non-permanent spell: needs the do-nothing check of a search)"); return -1; }   // [FEAT8]
                // [FEAT3 11-27] still the step model's clear top play of its kind among the options offered now (pos_303_132:
                // Silhana 0.169 over Cazur 0.125 was the continuation's greedy pick, never searched)
                if (pa == null || i >= pa.length || pa[i] < 0) { EXE.incrementAndGet(2); strict(me, "refused " + o.n + " (no step score)"); return -1; }
                final double reqGap = land ? Math.min(PGAP, 0.03) : PGAP;
                for (int j = 1; j < d.opts.size(); j++) {
                    if (j == i || (cut && why[j] != null) || j >= pa.length || pa[j] < 0 || !o.k.equals(d.opts.get(j).k)) { continue; }
                    if (pa[i] - pa[j] < reqGap) {
                        // If rival j is also scheduled later in the same phase's plan, i and j are commuting plays in the same main phase
                        final Decision.Opt oj = d.opts.get(j);
                        final int jHost = (oj.ref instanceof SpellAbility && ((SpellAbility) oj.ref).getHostCard() != null)
                                ? ((SpellAbility) oj.ref).getHostCard().getId() : -1;
                        boolean rivalInSamePhasePlan = false;
                        if (jHost >= 0) {
                            for (int k = pos + 1; k < pl.size(); k++) {
                                final Object[] ek = pl.get(k);
                                if (!e[0].equals(ek[0])) { break; }
                                if ((Integer) ek[1] == jHost) { rivalInSamePhasePlan = true; break; }
                            }
                        }
                        if (rivalInSamePhasePlan) { continue; }
                        EXE.incrementAndGet(2);
                        strict(me, String.format(Locale.ROOT, "refused %s %.3f vs %s %.3f (gap < %.2f)", o.n, pa[i], oj.n, pa[j], reqGap));
                        return -1;
                    }
                }
                EXE.incrementAndGet(0);
                return i;
            }
            return -1;
        } catch (RuntimeException ex) { return -1; }
    }
    /** a search seed offset: 0 normally, 1 inside the noise-floor rerun */
    static volatile int salt;
    /** my play (or pass, sa null) made by my continuation inside a line, in the decision's turn: phase, host id, land, state, name */
    static void planned(Player me, SpellAbility sa) {
        if (curPlan.size() > 30) { return; }
        curPlan.add(new Object[]{String.valueOf(me.getGame().getPhaseHandler().getPhase()), sa == null || sa.getHostCard() == null ? -1 : sa.getHostCard().getId(),
            sa != null && sa.isLandAbility(), stateSig(me), sa == null || sa.getHostCard() == null ? "PASS" : sa.getHostCard().getName()});
    }
    /** what my next play depends on: my hand, every permanent (name, tapped), life totals, the stack */
    static String stateSig(Player me) {
        try {
            final Game g = me.getGame();
            final CardCollectionView hand = me.getCardsIn(ZoneType.Hand);
            final int hn = hand.size();
            final int[] h = new int[hn];
            for (int i = 0; i < hn; i++) { h[i] = hand.get(i).getId(); }
            if (hn > 1) { java.util.Arrays.sort(h); }
            final StringBuilder sb = new StringBuilder(256).append('[');
            for (int i = 0; i < hn; i++) { if (i > 0) { sb.append(", "); } sb.append(h[i]); }
            sb.append("]|").append(g.getStack().size());
            if (EXEC) { sb.append("|lands").append(me.getLandsPlayedThisTurn()); }   // [FEAT3] land drop used
            for (Player p : g.getPlayers()) {
                if (EXEC) { sb.append("|pool").append(p.getManaPool().totalMana()); }   // [FEAT3] floating mana (a ritual) changes what I can cast
                final CardCollectionView bf = p.getCardsIn(ZoneType.Battlefield);
                final int bn = bf.size();
                final String[] b = new String[bn];
                final boolean isMe = p == me;
                for (int i = 0; i < bn; i++) {
                    final Card c = bf.get(i);
                    b[i] = (isMe || !c.isLand()) ? (c.isTapped() ? c.getName() + "T" : c.getName()) : c.getName();
                }
                if (bn > 1) { java.util.Arrays.sort(b); }
                sb.append('|').append(p.getLife()).append('[');
                for (int i = 0; i < bn; i++) { if (i > 0) { sb.append(", "); } sb.append(b[i]); }
                sb.append(']');
            }
            return sb.toString();
        } catch (RuntimeException e) { return "?"; }
    }
    // turn plan state per seat id: plan entries, position, turn (bounded to avoid cross-game growth)
    static final Map<Integer, Object[]> PLANS = new ConcurrentHashMap<>();
    /** 0 own-turn priority searches, 1 of those follow-ups (a plan of an earlier search of this turn exists), 2 follow-ups whose
     *  fresh choice = the planned play, 3 follow-ups whose state matches the line's, 4 of those agreeing, 5 events of follow-up
     *  searches, 6 events of all own-turn searches, 7 ms of follow-up searches, 8 ms of own-turn searches, 9 events of
     *  follow-ups with a matching state, 10 ms of those, 11 follow-ups planned as PASS, 12 of those agreeing */
    static final java.util.concurrent.atomic.AtomicLongArray PL = new java.util.concurrent.atomic.AtomicLongArray(13);
    @SuppressWarnings("unchecked")
    static void plan(LinePlans lines, Game g, Player me, Decision d, int best, String src, double ms, long ev, List<Double> s, Double[] sc) {
        try {
            final PhaseHandler ph = g.getPhaseHandler();
            if (ph.getPlayerTurn() != me) { return; }
            final int turn = ph.getTurn();
            final String phase = String.valueOf(ph.getPhase());
            if (PLANS.size() > 64) { PLANS.clear(); }
            if (TP.size() > 64) { TP.clear(); }
            final Object[] st = PLANS.get(me.getId());
            final int freshHost = best > 0 && d.opts.get(best).ref instanceof SpellAbility && ((SpellAbility) d.opts.get(best).ref).getHostCard() != null
                ? ((SpellAbility) d.opts.get(best).ref).getHostCard().getId() : -1;
            final boolean search = "search".equals(src);
            final boolean follow = st != null && (Integer) st[2] == turn;
            if (search) { PL.incrementAndGet(0); PL.addAndGet(6, ev); PL.addAndGet(8, (long) ms); }
            if (follow) {
                final List<Object[]> pl = (List<Object[]>) st[0];
                final int pos = (Integer) st[1];
                final Object[] e = pos < pl.size() ? pl.get(pos) : null;
                final boolean here = e != null && phase.equals(e[0]);
                final int plannedHost = here ? (Integer) e[1] : -1;
                final boolean agree = plannedHost == freshHost;
                final boolean match = here && stateSig(me).equals(e[3]);
                if (search) {
                    PL.incrementAndGet(1); PL.addAndGet(5, ev); PL.addAndGet(7, (long) ms);
                    if (agree) { PL.incrementAndGet(2); }
                    if (plannedHost == -1) { PL.incrementAndGet(11); if (agree) { PL.incrementAndGet(12); } }
                    if (match) { PL.incrementAndGet(3); PL.addAndGet(9, ev); PL.addAndGet(10, (long) ms); if (agree) { PL.incrementAndGet(4); } }
                    if (!agree) {
                        final StringBuilder sb = new StringBuilder("PLANDEV | ").append(me.getName()).append(" | T").append(turn).append(' ').append(phase)
                            .append(" | planned=").append(here ? e[4] : "PASS (no play planned in this phase)").append(" fresh=").append(best == 0 ? "PASS" : d.opts.get(best).n)
                            .append(" match=").append(match ? 1 : 0).append(" ms=").append((long) ms).append(" |");
                        for (int i = 0; i < d.opts.size() && i < s.size(); i++) {
                            sb.append(' ').append(i == 0 ? "PASS" : d.opts.get(i).n).append('=').append(s.get(i) == null ? "-" : String.format(Locale.ROOT, "%.3f", s.get(i)));
                        }
                        sb.append(" | plan:");
                        for (Object[] x : pl) { sb.append(' ').append(x[0]).append(':').append(x[4]); }
                        System.out.println(sb);
                    }
                } else if (agree && here) {
                    st[1] = pos + 1;
                }
            }
            if (search && lines != null && lines.plans[best] != null) {
                double lead = Double.POSITIVE_INFINITY;
                int valued = 0;
                for (int i = 0; i < sc.length; i++) {
                    if (sc[i] == null) { continue; }
                    valued++;
                    if (i != best && sc[best] != null) { lead = Math.min(lead, sc[best] - sc[i]); }
                }
                final Set<String> valuedOptions = new HashSet<>();
                for (int i = 1; i < sc.length && i < d.opts.size(); i++) {
                    if (sc[i] == null) { continue; }
                    final String key = planOption(d.opts.get(i));
                    if (key != null) { valuedOptions.add(key); }
                }
                if (sc[best] == null || valued < 2) { lead = 0; }
                PLANS.put(me.getId(), new Object[]{new ArrayList<>(lines.plans[best]), 0, turn, lead, valued, valuedOptions});     // the continuation after the chosen option
            } else if (search) {
                PLANS.remove(me.getId());
            }
        } catch (RuntimeException e) { /* measurement only */ }
    }
    static final class Noise {
        final int best; final List<Double> s; final String src;
        Noise(int b, List<Double> s, String src) { best = b; this.s = s == null ? null : new ArrayList<>(s); this.src = src; }
    }
    /** 0 decisions searched twice, 1 same choice, 2 option values compared */
    static final java.util.concurrent.atomic.AtomicLongArray NZ = new java.util.concurrent.atomic.AtomicLongArray(3);
    static final List<Double> RSPREAD = java.util.Collections.synchronizedList(new ArrayList<>());
    static final List<Double> SPREAD = java.util.Collections.synchronizedList(new ArrayList<>()), GAP = java.util.Collections.synchronizedList(new ArrayList<>());
    static void noise(Noise nz, Game g, Player me, Decision d, int best, List<Double> s, String src, String[] why, boolean cut) {
        try {
            if (!"search".equals(src) || !"search".equals(nz.src) || nz.s == null) { return; }
            NZ.incrementAndGet(0);
            if (nz.best == best) { NZ.incrementAndGet(1); }
            double t1 = Double.NEGATIVE_INFINITY, t2 = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < s.size() && i < nz.s.size(); i++) {
                if (cut && why[i] != null) { continue; }
                final Double a = s.get(i), b = nz.s.get(i);
                if (a != null && b != null && SPREAD.size() < 100000) { SPREAD.add(Math.abs(a - b)); NZ.incrementAndGet(2); }
                if (i > 0 && a != null && b != null && s.get(0) != null && nz.s.get(0) != null && RSPREAD.size() < 100000) { RSPREAD.add(Math.abs((a - s.get(0)) - (b - nz.s.get(0)))); }
                if (a != null) { if (a > t1) { t2 = t1; t1 = a; } else if (a > t2) { t2 = a; } }
            }
            if (t2 > Double.NEGATIVE_INFINITY && GAP.size() < 100000) { GAP.add(t1 - t2); }
            if (nz.best != best) {
                final StringBuilder sb = new StringBuilder("NOISE | ").append(me.getName()).append(" | T").append(g.getPhaseHandler().getTurn()).append(' ')
                    .append(g.getPhaseHandler().getPhase()).append(g.getPhaseHandler().getPlayerTurn() == me ? " own" : " other").append(" | seed0=").append(best == 0 ? "PASS" : d.opts.get(best).n)
                    .append(" seed1=").append(nz.best == 0 ? "PASS" : d.opts.get(nz.best).n).append(" |");
                for (int i = 0; i < d.opts.size() && i < s.size(); i++) {
                    sb.append(' ').append(i == 0 ? "PASS" : d.opts.get(i).n).append('=').append(s.get(i) == null ? "-" : String.format(Locale.ROOT, "%.3f", s.get(i)))
                      .append('/').append(i >= nz.s.size() || nz.s.get(i) == null ? "-" : String.format(Locale.ROOT, "%.3f", nz.s.get(i)));
                }
                System.out.println(sb);
            }
        } catch (RuntimeException e) { /* measurement only */ }
    }
    private static double q(List<Double> xs, double p) {
        final List<Double> c;
        synchronized (xs) { c = new ArrayList<>(xs); }
        if (c.isEmpty()) { return Double.NaN; }
        java.util.Collections.sort(c);
        return c.get(Math.min(c.size() - 1, (int) (p * c.size())));
    }
    private static double below(List<Double> xs, double v) {
        final List<Double> c;
        synchronized (xs) { c = new ArrayList<>(xs); }
        int n = 0;
        for (double x : c) { if (x < v) { n++; } }
        return c.isEmpty() ? Double.NaN : (double) n / c.size();
    }
    /** the first turn end of a line: the value there and what the opponents' combat can interact with */
    static void end1(Game g, Double v1) { end1(g, v1, 3); }
    static void end1(Game g, Double v1, int ends) {
        if (!rec || curSig != null) { return; }
        curV1 = v1 == null ? Double.NaN : v1;
        try {
            final StringBuilder sb = new StringBuilder(256);
            final boolean needNextTurn = SHARE && ends > 2;
            for (Player p : g.getPlayers()) {
                sb.append('P').append(p.getId()).append(':').append(p.getLife()).append(p.hasLost() ? "x" : "").append(';');
                final List<String> cs = new ArrayList<>();
                int mana = 0;
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    if (c.isCreature() || c.isPlaneswalker()) {
                        final String tag = (c.isToken() && c.getAttachedCards().isEmpty()) ? ("T:" + c.getName()) : String.valueOf(c.getId());
                        cs.add(tag + "=" + (c.isTapped() ? "T" : "U") + c.getNetPower() + "/" + c.getNetToughness() + (c.isPlaneswalker() ? "w" + c.getCurrentLoyalty() : ""));
                    }
                    if (needNextTurn && !c.isLand() && !c.getManaAbilities().isEmpty()) { mana++; }
                }
                java.util.Collections.sort(cs);
                sb.append(cs).append(';');
                if (needNextTurn) {     // play.reuse.share: only needed when my next turn is inside the horizon (ends > 2)
                    sb.append('l').append(p.getCardsIn(ZoneType.Library).size()).append('m').append(mana).append(';');
                }
            }
            curSig = sb.toString();
        } catch (RuntimeException e) { curSig = "?"; }
    }
    /** Only PASS supplies the initial anchor. Each option can supply a continuation plan. */
    static final class LinePlans {
        private double passValue = Double.NaN;
        private String passSignature;
        final List<Object[]>[] plans;

        @SuppressWarnings("unchecked")
        LinePlans(int size) { plans = new List[size]; }

        void record(int option) {
            plans[option] = curPlan;
            if (option == 0) {
                passValue = curV1;
                passSignature = curSig;
            }
            rec = false;
        }
    }

    // The PASS line of a priority search is played at full length (the anchor). An option line whose state at the end of the
    // current turn has the same guard signature as the anchor's (life totals, every creature / planeswalker with tapped state,
    // power, toughness, loyalty; each player's library size and non-land mana-source count) stops there, and its value is the anchor's
    // plus the difference of the two values at that turn end: the opponents' turns and my next turn are shared.
    static final boolean SHARE = BotConfig.CURRENT.reuseShare();
    static volatile boolean shareArm;
    static final ThreadLocal<Double> LAST_RAW_V = new ThreadLocal<>();
    static final Map<String, double[]> ANCHORS = new HashMap<>();
    static double[] lastHit;
    /** 0 option lines armed that reached a turn end, 1 stopped there (shared) */
    static final java.util.concurrent.atomic.AtomicLongArray SHARE_N = new java.util.concurrent.atomic.AtomicLongArray(2);
    static void shareReset() { ANCHORS.clear(); lastHit = null; }
    static void shareAnchor(LinePlans lines, Double v) {
        ANCHORS.clear(); lastHit = null;
        final Double raw = DeltaRanker.ACTIVE != null && LAST_RAW_V.get() != null ? LAST_RAW_V.get() : v;
        if (!SHARE || lines == null || raw == null || lines.passSignature == null || Double.isNaN(lines.passValue)) { return; }
        ANCHORS.put(lines.passSignature, new double[]{raw, lines.passValue});
    }
    /** Record any completed full-horizon line's turn-1 end state as an additional share anchor. */
    static void shareRecord(Double v) {
        if (!SHARE || curSig == null || Double.isNaN(curV1)) { return; }
        final Double raw = DeltaRanker.ACTIVE != null && LAST_RAW_V.get() != null ? LAST_RAW_V.get() : v;
        if (raw == null || raw >= 99.0 || raw <= -49.0) { return; }
        ANCHORS.putIfAbsent(curSig, new double[]{raw, curV1});
    }
    /** called at an option line's first turn end, after end1: true = stop the line here */
    static boolean shareStop() {
        if (!shareArm || ANCHORS.isEmpty() || curSig == null || Double.isNaN(curV1)) { return false; }
        SHARE_N.incrementAndGet(0);
        final double[] hit = ANCHORS.get(curSig);
        if (hit == null) { return false; }
        lastHit = hit;
        SHARE_N.incrementAndGet(1);
        return true;
    }
    static Double shareValue(Double v1) { return v1 == null || lastHit == null ? null : lastHit[0] + v1 - lastHit[1]; }
    // [FEAT8] ftab.fix.anchor (see Tab.nextPriority's passLine)
    static final boolean ANCHORFIX = BotConfig.CURRENT.fixAnchor();
    static final java.util.concurrent.atomic.AtomicLong ANCHOR_N = new java.util.concurrent.atomic.AtomicLong();
    static {
        if (ANCHORFIX) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("ANCHORFIX pass_lines_rerecorded=" + Reuse.ANCHOR_N.get()))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    // ==== end play.reuse.share ====

    // ==== [CACHE 11-27] play.reuse.turnpass: a searched PASS reused at later steps and turns ====
    static final boolean TURNPASS = BotConfig.CURRENT.reuseTurnPass();
    static final Map<Integer, String> TP = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.concurrent.atomic.AtomicLong TP_N = new java.util.concurrent.atomic.AtomicLong();
    // [FEAT2 11-27] the old signature (whose turn, combat, every player's hand size and whole battlefield incl. lands) changed at
    // every step / turn, so it never hit. Now (components separated by US): the option list, my hand, my available mana, my
    // untapped permanents, every player's life, the opponents' creatures / planeswalkers (tapped, power / toughness), the stack.
    // -Dplay.reuse.turnpass.debug=true logs "TURNPASS_MISS <component>" once per miss (the first component that differs).
    static final boolean TP_DEBUG = Boolean.getBoolean("play.reuse.turnpass.debug");
    static final boolean TP_OLD = Boolean.getBoolean("play.reuse.turnpass.old");
    static final String[] TP_PART = {"options", "hand", "mana", "untapped", "life", "threats", "stack"};
    static void tpMiss(Game g, Player me, String sig) {
        final String old = TP.get(me.getId());
        if (old == null) { return; }
        final String[] a = old.split("\u001F", -1), b = sig.split("\u001F", -1);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            if (i >= a.length || i >= b.length || !a[i].equals(b[i])) {
                System.out.println("TURNPASS_MISS seat=" + g.getRegisteredPlayers().indexOf(me) + " turn=" + g.getPhaseHandler().getTurn() + " "
                    + g.getPhaseHandler().getPhase() + " part=" + (i < TP_PART.length ? TP_PART[i] : "?"));
                return;
            }
        }
    }
    /** the part of a turn a searched PASS stays valid for (with an unchanged signature): every exact step made the reuse never hit;
     *  when zero attackers are declared, idle combat/post/end steps share one stage (while active combat, MAIN1/MAIN2, and the
     *  preceding opponent's END_OF_TURN stay distinct). */
    static String tpStage(forge.game.phase.PhaseType p, boolean myTurn, boolean hasAttackers, boolean isOppEndStep) {
        if (p == null) { return "?"; }
        if (!hasAttackers) {
            if (!myTurn) { return isOppEndStep ? "eot_next" : "other_idle"; }
            if (p == forge.game.phase.PhaseType.MAIN1) { return "main1"; }
            if (p == forge.game.phase.PhaseType.MAIN2) { return "main2"; }
            if (p == forge.game.phase.PhaseType.UPKEEP || p == forge.game.phase.PhaseType.DRAW) { return "pre"; }
            return "own_idle";
        }
        switch (p) {
            case UNTAP: case UPKEEP: case DRAW: case MAIN1: case COMBAT_BEGIN: return "pre";
            case COMBAT_DECLARE_ATTACKERS: case COMBAT_DECLARE_BLOCKERS: case COMBAT_FIRST_STRIKE_DAMAGE: case COMBAT_DAMAGE:
                return "cmb";   // (the signature carries who attacks / blocks whom, and deaths change the board parts)
            case COMBAT_END: case MAIN2: return "post";
            default: return p.name();
        }
    }
    static String tpSig(Game g, Player me, Decision d, String[] why, boolean cut) {
        if (!TP_OLD) {   // [FEAT2] the narrow signature (-Dplay.reuse.turnpass.old=true: the old one)
            try {
                final StringBuilder sb = new StringBuilder(256);
                final char US = '\u001F';
                final PhaseHandler ph = g.getPhaseHandler();
                final Combat cbt0 = g.getCombat();
                final boolean hasAtk = cbt0 != null && !cbt0.getAttackers().isEmpty();
                final boolean myTurn = ph.getPlayerTurn() == me;
                final boolean isOppEot = !myTurn && ph.is(forge.game.phase.PhaseType.END_OF_TURN)
                        && g.getNextPlayerAfter(ph.getPlayerTurn()) == me;
                sb.append(ph.getTurn()).append(':').append(ph.getPlayerTurn() == null ? -1 : ph.getPlayerTurn().getId())
                  .append(':').append(tpStage(ph.getPhase(), myTurn, hasAtk, isOppEot)).append(US);
                for (int i = 0; i < d.opts.size(); i++) {
                    if (cut && why[i] != null) { continue; }
                    final Decision.Opt o = d.opts.get(i);
                    sb.append(o.k).append(':').append(o.n).append(':').append(o.txt).append(';');
                }
                final List<Integer> h = new ArrayList<>();
                for (Card c : me.getCardsIn(ZoneType.Hand)) { h.add(c.getId()); }
                java.util.Collections.sort(h);
                sb.append(US).append(h).append(US).append(forge.ai.ComputerUtilMana.getAvailableManaEstimate(me)).append(US);
                final java.util.TreeSet<Integer> un = new java.util.TreeSet<>();
                for (Card c : me.getCardsIn(ZoneType.Battlefield)) { if (!c.isTapped()) { un.add(c.getId()); } }
                sb.append(un).append(US);
                for (Player p : g.getRegisteredPlayers()) { sb.append(p.getId()).append(':').append(p.hasLost() ? "L" : String.valueOf(p.getLife())).append(','); }
                sb.append(US);
                final java.util.TreeMap<Integer, String> th = new java.util.TreeMap<>();
                for (Player p : g.getPlayers()) {
                    if (p == me || !p.isOpponentOf(me)) { continue; }
                    for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                        if (!c.isCreature() && !c.isPlaneswalker()) { continue; }
                        th.put(c.getId(), (c.isTapped() ? "T" : "U") + (c.isCreature() ? c.getNetPower() + "/" + c.getNetToughness() : "pw" + c.getCurrentLoyalty()));
                    }
                }
                sb.append(th).append(US);
                if (CacheFix.ON) { sb.append(CacheFix.board(g)).append(US); }   // [FEAT8] ftab.fix.cache: team mates' creatures too
                final Combat cbt = g.getCombat();
                if (cbt != null && !cbt.getAttackers().isEmpty()) {
                    for (Card a : cbt.getAttackers()) {
                        final GameEntity def = cbt.getDefenderByAttacker(a);
                        sb.append(a.getId()).append('>').append(def == null ? -1 : def.getId()).append(':');
                        for (Card b : cbt.getBlockers(a)) { sb.append(b.getId()).append('.'); }
                        sb.append(',');
                    }
                }
                sb.append(US);
                for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
                    final SpellAbility sa = si.getSpellAbility();
                    sb.append(sa.getId()).append(':').append(sa.getHostCard() == null ? -1 : sa.getHostCard().getId()).append(',');
                }
                return sb.toString();
            } catch (RuntimeException e) { return null; }
        }
        try {
            final StringBuilder sb = new StringBuilder(256);
            final PhaseHandler ph = g.getPhaseHandler();
            sb.append(ph.getPlayerTurn() == me ? 'M' : 'O').append(g.getCombat() == null ? 0 : g.getCombat().getAttackers().size())
              .append('|').append(forge.ai.ComputerUtilMana.getAvailableManaEstimate(me)).append('|');
            for (int i = 0; i < d.opts.size(); i++) {
                if (cut && why[i] != null) { continue; }
                final Decision.Opt o = d.opts.get(i);
                sb.append(o.k).append(':').append(o.n).append(':').append(o.txt).append(';');
            }
            final List<Integer> h = new ArrayList<>();
            for (Card c : me.getCardsIn(ZoneType.Hand)) { h.add(c.getId()); }
            java.util.Collections.sort(h);
            sb.append(h);
            for (Player p : g.getPlayers()) {
                sb.append("|P").append(p.getId()).append(':').append(p.getLife()).append(':').append(p.getCardsIn(ZoneType.Hand).size());
                final java.util.TreeMap<Integer, String> b = new java.util.TreeMap<>();
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {     // tapped state: my permanents and every creature (not opponents' lands)
                    final boolean tapMatters = p == me || c.isCreature();
                    b.put(c.getId(), (tapMatters ? (c.isTapped() ? "T" : "U") : "") + (c.isCreature() ? c.getNetPower() + "/" + c.getNetToughness() : "") + (c.getCounters().isEmpty() ? "" : c.getCounters().toString()));
                }
                sb.append(b);
            }
            return sb.toString();
        } catch (RuntimeException e) { return null; }
    }
    // ==== end play.reuse.turnpass ====

    static String summary() {
        final StringBuilder sb = new StringBuilder();
        if (SHARE) { sb.append("share (armed, shared) ").append(SHARE_N).append(" | "); }
        if (TURNPASS) { sb.append("turnpass reused ").append(TP_N.get()).append(" | "); }
        sb.append("targets cut as flat ").append(Tab.TGTFLAT_N.get()).append(" | ");
        if (PLAN) { sb.append("turn plan ").append(PL).append(" | "); }
        if (EXEC) { sb.append("plan answers (plays, passes, refused small lead, refused unvalued pass) ").append(EXE).append(" | "); }
        if (NOISE) {
            final double m = q(SPREAD, 0.5), p9 = q(SPREAD, 0.9);
            sb.append(String.format(Locale.ROOT, "noise searched twice %d same %d | value spread median %.4f p90 %.4f values %d | top-2 gap below median spread %.3f below p90 %.3f | ",
                NZ.get(0), NZ.get(1), m, p9, NZ.get(2), below(GAP, m), below(GAP, p9)));
            final double rm = q(RSPREAD, 0.5), r9 = q(RSPREAD, 0.9);
            sb.append(String.format(Locale.ROOT, "spread of (option - PASS) median %.4f p90 %.4f n %d | top-2 gap below it %.3f / %.3f | ", rm, r9, RSPREAD.size(), below(GAP, rm), below(GAP, r9)));
        }
        sb.append("priority searches ").append(DEC.get(0)).append(" lines ").append(DEC.get(1))
          .append(" | work units ").append(Lines.WORK.get()).append(" | events by segment: my turn ").append(SEG.get(0)).append(", opponents' turns ").append(SEG.get(1))
          .append(", my next turn ").append(SEG.get(2)).append(", team mate ").append(SEG.get(3)).append(", other ").append(SEG.get(4));
        for (Map.Entry<String, java.util.concurrent.atomic.AtomicLongArray> e : Lines.OPPSTAT.entrySet()) { sb.append(" | OPPSTAT ").append(e.getKey()).append(' ').append(e.getValue()); }
        for (Map.Entry<String, java.util.concurrent.atomic.AtomicLongArray> e : Lines.OWNSTAT.entrySet()) { sb.append(" | OWNSTAT ").append(e.getKey()).append(' ').append(e.getValue()); }
        return sb.toString();
    }
}

/**
 * [FEAT9 11-27] -Dftab.fix.hzdead=1 HORIZON AFTER AN ELIMINATION (off by default; tag HZDEAD on the shutdown line). A line's
 * horizon is a number of turn ends (Tab.ends). When a line eliminates a player, the engine skips that player's turns, so the
 * same number of turn ends reaches one more turn of the next living seat: the kill line saw an opponent's extra turn that the
 * other lines never reached (audit4 1003 #330: every kill line went on into the eliminated player's mate's turn, where a
 * random coin-flip blow-out ended the game). Track skipped seats to realign the random streams
 * for later turns across lines. Set ftab.fix.hzdead.crn=0 to disable seed realignment.
 */
final class HzDead {
    private HzDead() { }
    static final boolean ON = BotConfig.CURRENT.fixHzdead();
    static final boolean CRN = !"0".equals(System.getProperty("ftab.fix.hzdead.crn", "1"));   // the seed realignment part (=0 off)
    /** 0 turn ends followed by skipped seats, 1 skipped turns counted, 2 lines stopped early by them */
    /** the seats alive when the running line started (Lines.trial / Lines.option) */
    static final ThreadLocal<List<Player>> ROOT = new ThreadLocal<>();
    /** seat turns skipped so far in the running line: Lines.reseed keys its streams by turn + SHIFT */
    static final ThreadLocal<int[]> SHIFT = ThreadLocal.withInitial(() -> new int[1]);
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("HZDEAD events=" + CNT.get(0) + " skipped_turns=" + CNT.get(1) + " stopped=" + CNT.get(2)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static List<Player> alive(Game g) {
        final List<Player> l = new ArrayList<>();
        for (Player p : g.getRegisteredPlayers()) { if (!p.hasLost()) { l.add(p); } }
        return l;
    }
    /** seats right after the player whose turn just ended (turn order) that were alive at the start and have lost since */
    static int skipped(Game g, List<Player> alive0) {
        try {
            final List<Player> reg = g.getRegisteredPlayers();
            // GameEventTurnEnded fires after the engine moved the turn on: previous = the seat whose turn ended, turn = the next one
            final Player cur = g.getPhaseHandler().getPreviousPlayerTurn(), nxt = g.getPhaseHandler().getPlayerTurn();
            final int at = reg.indexOf(cur);
            if (at < 0 || nxt == null) { return 0; }
            int n = 0;
            for (int k = 1; k < reg.size(); k++) {
                final Player q = reg.get((at + k) % reg.size());
                if (q == nxt || !q.hasLost()) { break; }
                if (alive0.contains(q)) { n++; }
            }
            return n;
        } catch (RuntimeException e) { return 0; }
    }
}

/** Score legal step choices against PASS and apply the safe-skip checks before line search. */
final class Speed {
    private Speed() { }
    static final java.util.concurrent.atomic.AtomicLong SKIPPED = new java.util.concurrent.atomic.AtomicLong();

    static final class Step {
        int j, legal, scored, unscored;
        double top = 0, second = Double.NEGATIVE_INFINITY, secondNonLand = 0;
        double gap() { return top - second; }
    }

    static Step step(Decision d, String[] why, boolean cut, double[] pa, double pPass, double pPassCast) {
        final Step s = new Step();
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why[i] != null) { continue; }
            s.legal++;
            final boolean isLand = "land".equals(d.opts.get(i).k);
            final double ref = isLand ? pPass : pPassCast;
            if (pa[i] < 0 || ref < 0) { s.unscored++; continue; }
            s.scored++;
            final double u = pa[i] - ref;
            if (!isLand && u > s.secondNonLand) { s.secondNonLand = u; }
            if (u > s.top) { s.second = s.top; s.top = u; s.j = i; }
            else if (u > s.second) { s.second = u; }
        }
        if (s.j == 0 && s.second == Double.NEGATIVE_INFINITY) { s.second = s.top; }      // nothing scored: no gap
        return s;
    }

    // ==== [FEAT2 11-27] play.skip.safe: the step model's clear PLAY answered without a search, only when ALL hold: the best is a
    // play (never PASS), it leads the second-best (PASS included) by SAFE_GAP, no legal option is unscored
    // (abilities), and a land is chosen only when it is the only land option or every land option enters untapped (no
    // "enters ... tapped" sentence at all, conditional ones included; no bounce lands). Log tag SKIPSAFE, SEARCHFIX skip_safe. ====
    static final boolean SAFE = BotConfig.CURRENT.skipSafe();
    static final double SAFE_GAP = 0.3;

    private static final ConcurrentHashMap<String, Boolean> TAPPED_LAND_CACHE = new ConcurrentHashMap<>(512);

    static boolean mayEnterTapped(Card c) {
        if (c == null) { return true; }
        final String name = c.getName();
        final Boolean cached = TAPPED_LAND_CACHE.get(name);
        if (cached != null) { return cached; }
        boolean res = Tab.isKarooText(c);
        if (!res) {
            final String t = String.valueOf(c.getOracleText()).toLowerCase(Locale.ROOT);
            for (String sen : t.split("[\n.]")) {
                if (sen.contains("enters") && sen.contains("tapped")) { res = true; break; }
            }
        }
        TAPPED_LAND_CACHE.put(name, res);
        return res;
    }

    static boolean hasLandEtbTrigger(Card c) {
        if (c == null) { return true; }
        try {
            for (forge.game.trigger.Trigger t : c.getTriggers()) {
                if (t.getMode() == forge.game.trigger.TriggerType.ChangesZone) { return true; }
            }
        } catch (RuntimeException e) { return true; }
        return false;
    }

    static boolean skipSafe(Step s, Decision d, String[] why, boolean cut) {
        if (!SAFE || s.j == 0 || s.unscored != 0 || s.scored == 0) { return false; }
        if ("land".equals(d.opts.get(s.j).k)) {
            int lands = 0;
            boolean allUntappedClean = true;
            for (int i = 1; i < d.opts.size(); i++) {
                if ((cut && why[i] != null) || !"land".equals(d.opts.get(i).k)) { continue; }
                lands++;
                final Object r = d.opts.get(i).ref;
                final Card h = r instanceof SpellAbility ? ((SpellAbility) r).getHostCard() : null;
                if (mayEnterTapped(h) || hasLandEtbTrigger(h)) { allUntappedClean = false; }
            }
            if (lands > 1) {
                if (!allUntappedClean) { return false; }
                return (s.top - s.secondNonLand) >= SAFE_GAP;
            }
        }
        return s.gap() >= SAFE_GAP;
    }

    // ==== [FEAT4 11-27] play.skip.safe.filter (default ON; =false off): the skip never answers with an option a filter excludes or
    // could exclude: an option a pre-search filter marked (duplicate, team veto, defer: why != null, also when the audit keeps it
    // listed), or a play the DO-NOTHING filter (ftab.fix.noop) judges inside a line (a spell from hand / command zone, a loyalty
    // ability): those go to the search, which runs the filter. Log SKIPSAFE refused, FEAT4FIX skip_refused ====
    static final boolean SKIP_FILTER = BotConfig.CURRENT.skipSafeFilter();
    static boolean needsEffectCheck(Player me, SpellAbility sa) {
        return SKIP_FILTER && (SearchFix.NOOP || SearchFix.rankerNoop()) && SearchFix.noopCandidate(me, sa);
    }

    static boolean skipFiltered(Step s, Decision d, String[] why, Game game, Player me) {
        if (!SKIP_FILTER) { return false; }
        final Object r = d.opts.get(s.j).ref;
        final boolean pre = why[s.j] != null;
        final boolean noop = r instanceof SpellAbility sa && needsEffectCheck(me, sa);
        boolean karooBeforeSpell = false;
        boolean landfallOrDigBeforeLand = false;
        if ("land".equals(d.opts.get(s.j).k)) {
            final Card lc = r instanceof SpellAbility ? ((SpellAbility) r).getHostCard() : r instanceof Card ? (Card) r : null;
            if (Tab.isKarooText(lc)) {
                for (int i = 1; i < d.opts.size(); i++) {
                    if (why[i] == null && ("cast".equals(d.opts.get(i).k) || "act".equals(d.opts.get(i).k))) {
                        karooBeforeSpell = true;
                        break;
                    }
                }
            }
            if (!karooBeforeSpell) {
                for (int i = 1; i < d.opts.size(); i++) {
                    if (why[i] != null || !"cast".equals(d.opts.get(i).k) || !(d.opts.get(i).ref instanceof SpellAbility)) { continue; }
                    final SpellAbility csa = (SpellAbility) d.opts.get(i).ref;
                    if (isDrawDigOrLandfall(csa)) {
                        landfallOrDigBeforeLand = true;
                        break;
                    }
                }
            }
        }
        if (!pre && !noop && !karooBeforeSpell && !landfallOrDigBeforeLand) { return false; }
        SearchFix.CNT2.incrementAndGet(7);
        System.out.println("SKIPSAFE refused seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " "
            + game.getPhaseHandler().getPhase() + " play=" + d.opts.get(s.j).n
            + (pre ? " (filtered: " + why[s.j] + ")"
                : karooBeforeSpell ? " (bounce land with castable spell: searched)"
                : landfallOrDigBeforeLand ? " (landfall/draw spell before land drop: searched)"
                : " (do-nothing filter applies: searched)"));
        return true;
    }
    /** True when casting sa before playing a land may matter (draw/dig/scry/search or permanent with a Landfall trigger). */
    static boolean isDrawDigOrLandfall(SpellAbility sa) {
        if (sa == null) { return false; }
        for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
            final forge.game.ability.ApiType a = x.getApi();
            if (a == forge.game.ability.ApiType.Draw || a == forge.game.ability.ApiType.Dig
                    || a == forge.game.ability.ApiType.DigMultiple || a == forge.game.ability.ApiType.Scry
                    || a == forge.game.ability.ApiType.Surveil || a == forge.game.ability.ApiType.Explore
                    || (a == forge.game.ability.ApiType.ChangeZone && "Library".equals(x.getParam("Origin")))) {
                return true;
            }
        }
        final Card h = sa.getHostCard();
        if (h != null && h.isPermanent()) {
            try {
                for (forge.game.trigger.Trigger t : h.getTriggers()) {
                    if (t.getMode() == forge.game.trigger.TriggerType.ChangesZone) {
                        final String vc = t.getParam("ValidCard");
                        if (vc != null && (vc.contains("Land") || vc.contains("Permanent"))) { return true; }
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        return false;
    }
    // ==== end play.skip.safe.filter ====
    /** Returns the index of a single clean untapped land in ownMain when playing it first strictly dominates (no draw/search/scry/landfall spell in hand). */
    static int dominatingUntappedLand(Decision d, String[] why, boolean cut, Player me) {
        if (!SAFE || me == null || !me.getManaPool().isEmpty()) { return -1; }
        int landIdx = -1;
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why[i] != null) { continue; }
            final Decision.Opt o = d.opts.get(i);
            if ("land".equals(o.k)) {
                if (landIdx >= 0) { return -1; }
                final Card lc = o.ref instanceof SpellAbility ? ((SpellAbility) o.ref).getHostCard() : o.ref instanceof Card ? (Card) o.ref : null;
                if (lc == null || mayEnterTapped(lc) || hasLandEtbTrigger(lc) || Tab.isKarooText(lc)) { return -1; }
                landIdx = i;
            } else if ("cast".equals(o.k) && o.ref instanceof SpellAbility) {
                final SpellAbility sa = (SpellAbility) o.ref;
                final Card h = sa.getHostCard();
                for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                    final forge.game.ability.ApiType a = x.getApi();
                    if (a == forge.game.ability.ApiType.Draw || a == forge.game.ability.ApiType.Dig
                            || a == forge.game.ability.ApiType.DigMultiple || a == forge.game.ability.ApiType.Scry
                            || a == forge.game.ability.ApiType.Surveil || a == forge.game.ability.ApiType.Explore
                            || (a == forge.game.ability.ApiType.ChangeZone && "Library".equals(x.getParam("Origin")))) {
                        return -1;
                    }
                }
                if (h != null && h.isPermanent()) {
                    try {
                        for (forge.game.trigger.Trigger t : h.getTriggers()) {
                            if (t.getMode() == forge.game.trigger.TriggerType.ChangesZone
                                    && String.valueOf(t.getParam("ValidCard")).contains("Land")) {
                                return -1;
                            }
                        }
                    } catch (RuntimeException e) { return -1; }
                }
            }
        }
        return landIdx;
    }

    static Next.Answer answerSafe(Tab t, Next.Answer ans, Decision d, Step s, String[] why, boolean cut, Game game, Player me) {
        final Next.Answer a = answer(t, ans, d, s, why, cut);
        a.by = String.format(Locale.ROOT, "step model alone (safe skip: gap %.3f >= %.3f, every option scored, no look-ahead)", s.gap(), SAFE_GAP);
        SearchFix.CNT.incrementAndGet(4);
        System.out.println("SKIPSAFE seat=" + game.getRegisteredPlayers().indexOf(me) + " turn=" + game.getPhaseHandler().getTurn() + " "
            + game.getPhaseHandler().getPhase() + " play=" + a.what + String.format(Locale.ROOT, " gap=%.3f", s.gap()));
        return a;
    }
    // ==== end play.skip.safe ====

    static Next.Answer answer(Tab t, Next.Answer ans, Decision d, Step s, String[] why, boolean cut) {
        SKIPPED.incrementAndGet();
        final Decision.Opt o = d.opts.get(s.j);
        ans.index = s.j;
        ans.kind = Tab.kindName(o.k);
        ans.what = s.j == 0 ? "" : o.n == null ? "" : o.n;
        ans.by = String.format(Locale.ROOT, "step model alone (clear choice: gap %.3f >= %.3f, no look-ahead)", s.gap(), SAFE_GAP);
        ans.alts.add(new Next.Alt(ans.kind, ans.what, null, null, "clear step choice"));
        return ans;
    }

    static String summary() {
        return "step-only priority answers " + SKIPPED.get() + ", step positions not scored (nothing playable) " + Tab.PLAN_CNT.get(1) + " of " + (Tab.PLAN_CNT.get(0) + Tab.PLAN_CNT.get(1))
            + ", decisions cut by the budget " + Lines.DEC_CUT.get(1);
    }

}

/**
 * [FORGE 2026-11-13] The state forge.game.undo.GameMemento does NOT capture, saved and written back around a trial
 * (RlController.tryOption / tryOptions). Found by FTAB (board 11-13 03:20; its own fix: rl/ftab CombatSnap):
 *
 * Combat keeps all its state behind eight Guava memoizing suppliers (defenders, attacking bands per defender,
 * blockers per band, both damage orders, last-known-information list, damage table, first strikers), and
 * SpellAbility three (pips to reduce, cards tapped for convoke, rollback effects). A Guava supplier is outside the
 * packages the memento walks, so it is a leaf: nothing behind it is captured or restored, the AttackingBand objects
 * are reachable only through it, and GameMemento.diff walks the same way and cannot see the difference. A trial made
 * while a combat exists (an instant that removes an attacker or a blocker, a flash creature) therefore left the REAL
 * combat as the trial left it.
 *
 * This class copies the content of those containers (and every band's attackers / blocked flag) before a trial and
 * writes it back after the memento's restore; the copies are not touched by a restore, so one guard serves several
 * trials. Guava here is the -android build: com.google.common.base.Supplier does NOT extend
 * java.util.function.Supplier, the fields are tested against Guava's interface.
 * -Dtrialguard=false switches it off (to show the self-test catches the difference).
 */
final class TrialGuard {
    static final boolean ON = !"false".equals(System.getProperty("trialguard"));
    private static final List<Field> COMBAT = new ArrayList<>();
    private static final List<Field> ABILITY = new ArrayList<>();
    private static Field BAND_ATTACKERS;
    private static Field BAND_BLOCKED;
    /** reflection worked: without it a trial during a combat is refused */
    static final boolean OK;

    static {
        boolean ok = true;
        try {
            for (Field f : Combat.class.getDeclaredFields()) {
                if (com.google.common.base.Supplier.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    COMBAT.add(f);
                }
            }
            for (Field f : SpellAbility.class.getDeclaredFields()) {
                if (com.google.common.base.Supplier.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    ABILITY.add(f);
                }
            }
            BAND_ATTACKERS = AttackingBand.class.getDeclaredField("attackers");
            BAND_ATTACKERS.setAccessible(true);
            BAND_BLOCKED = AttackingBand.class.getDeclaredField("blocked");
            BAND_BLOCKED.setAccessible(true);
        } catch (Throwable e) {
            ok = false;
            System.err.println("[rl.forge] TrialGuard unavailable: " + e);
        }
        OK = ok && !COMBAT.isEmpty();
        if (!OK) {
            System.err.println("[rl.forge] TrialGuard found no supplier fields in Combat: trials during a combat are refused");
        }
    }

    private final List<Object> containers = new ArrayList<>();
    private final List<Object> saved = new ArrayList<>();
    private final List<Object[]> bands = new ArrayList<>();       // band, its attackers collection, their content, blocked

    private TrialGuard() { }

    /** the live combat's hidden state; null when there is no combat or the guard is off / unavailable */
    static TrialGuard combat(Game game) {
        final Combat c = game.getCombat();
        if (c == null || !OK || !ON) {
            return null;
        }
        final TrialGuard g = new TrialGuard();
        try {
            for (Field f : COMBAT) {
                g.save(((com.google.common.base.Supplier<?>) f.get(c)).get());
            }
        } catch (Throwable e) {
            return null;
        }
        return g;
    }

    /** the supplier-held collections of an ability and its sub-abilities (the ability a trial plays) */
    static TrialGuard ability(SpellAbility sa) {
        if (sa == null || !ON) {
            return null;
        }
        final TrialGuard g = new TrialGuard();
        try {
            int n = 0;
            for (SpellAbility a = sa; a != null && n++ < 32; a = a.getSubAbility()) {
                for (Field f : ABILITY) {
                    g.save(((com.google.common.base.Supplier<?>) f.get(a)).get());
                }
            }
        } catch (Throwable e) {
            return null;
        }
        return g;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void save(Object o) throws IllegalAccessException {
        containers.add(o);
        if (o instanceof Multimap) {
            final List<Object[]> l = new ArrayList<>();
            for (Map.Entry e : ((Multimap<?, ?>) o).entries()) {
                l.add(new Object[]{e.getKey(), e.getValue()});
                if (e.getValue() instanceof AttackingBand) { band((AttackingBand) e.getValue()); }
                if (e.getKey() instanceof AttackingBand) { band((AttackingBand) e.getKey()); }
            }
            saved.add(l);
        } else if (o instanceof Table) {
            final List<Object[]> l = new ArrayList<>();
            for (Table.Cell cell : ((Table<?, ?, ?>) o).cellSet()) {
                l.add(new Object[]{cell.getRowKey(), cell.getColumnKey(), cell.getValue()});
            }
            saved.add(l);
        } else if (o instanceof Map) {
            final List<Object[]> l = new ArrayList<>();
            for (Map.Entry e : ((Map<?, ?>) o).entrySet()) {
                final Object v = e.getValue();
                l.add(new Object[]{e.getKey(), v, v instanceof Collection ? new ArrayList<>((Collection) v) : null});
            }
            saved.add(l);
        } else if (o instanceof Collection) {
            saved.add(new ArrayList<>((Collection) o));
        } else {
            saved.add(null);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void band(AttackingBand b) throws IllegalAccessException {
        for (Object[] x : bands) {
            if (x[0] == b) { return; }
        }
        final Object col = BAND_ATTACKERS.get(b);
        bands.add(new Object[]{b, col, new ArrayList<>((Collection) col), BAND_BLOCKED.get(b)});
    }

    /** after the memento's restore: the hidden containers as they were at capture; false when writing back failed */
    @SuppressWarnings({"unchecked", "rawtypes"})
    boolean restore() {
        try {
            for (Object[] x : bands) {
                final Collection col = (Collection) x[1];
                col.clear();
                col.addAll((Collection) x[2]);
                BAND_ATTACKERS.set(x[0], col);
                BAND_BLOCKED.set(x[0], x[3]);
            }
            for (int i = 0; i < containers.size(); i++) {
                final Object o = containers.get(i);
                final Object sv = saved.get(i);
                if (sv == null) { continue; }
                if (o instanceof Multimap) {
                    final Multimap mm = (Multimap) o;
                    mm.clear();
                    for (Object[] e : (List<Object[]>) sv) { mm.put(e[0], e[1]); }
                } else if (o instanceof Table) {
                    final Table t = (Table) o;
                    t.clear();
                    for (Object[] e : (List<Object[]>) sv) { t.put(e[0], e[1], e[2]); }
                } else if (o instanceof Map) {
                    final Map mp = (Map) o;
                    mp.clear();
                    for (Object[] e : (List<Object[]>) sv) {
                        if (e[2] != null) {
                            ((Collection) e[1]).clear();
                            ((Collection) e[1]).addAll((Collection) e[2]);
                        }
                        mp.put(e[0], e[1]);
                    }
                } else if (o instanceof Collection) {
                    final Collection col = (Collection) o;
                    col.clear();
                    col.addAll((Collection) sv);
                }
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ fingerprint (self-test, independent of the copies)
    private static String id(Object o) {
        if (o instanceof Card) { return "c" + ((Card) o).getId(); }
        if (o instanceof Player) { return "P" + ((Player) o).getId(); }
        if (o instanceof AttackingBand) {
            try {
                final StringBuilder b = new StringBuilder("band[");
                for (Object c : (Collection<?>) BAND_ATTACKERS.get(o)) { b.append(id(c)).append(' '); }
                return b.append("blocked=").append(BAND_BLOCKED.get(o)).append(']').toString();
            } catch (IllegalAccessException e) {
                return "band?";
            }
        }
        if (o instanceof Collection) {
            final StringBuilder b = new StringBuilder("(");
            for (Object x : (Collection<?>) o) { b.append(id(x)).append(' '); }
            return b.append(')').toString();
        }
        if (o instanceof GameObject) { return o.getClass().getSimpleName() + "@" + System.identityHashCode(o); }
        return String.valueOf(o);
    }

    /**
     * Everything a combat holds behind its suppliers, as text (card and player ids; lists in order, maps sorted):
     * equal text before a trial and after its restore = the combat came back. "" when there is no combat.
     */
    static String fingerprint(Game game) {
        final Combat c = game.getCombat();
        if (c == null || !OK) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        try {
            for (Field f : COMBAT) {
                final Object o = ((com.google.common.base.Supplier<?>) f.get(c)).get();
                sb.append(f.getName()).append('=');
                if (o instanceof Multimap) {
                    final TreeSet<String> t = new TreeSet<>();
                    for (Map.Entry<?, ?> e : ((Multimap<?, ?>) o).entries()) { t.add(id(e.getKey()) + "->" + id(e.getValue())); }
                    sb.append(t);
                } else if (o instanceof Table) {
                    final TreeSet<String> t = new TreeSet<>();
                    for (Table.Cell<?, ?, ?> cell : ((Table<?, ?, ?>) o).cellSet()) {
                        t.add(id(cell.getRowKey()) + "," + id(cell.getColumnKey()) + "=" + cell.getValue());
                    }
                    sb.append(t);
                } else if (o instanceof Map) {
                    final TreeSet<String> t = new TreeSet<>();
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) { t.add(id(e.getKey()) + "->" + id(e.getValue())); }
                    sb.append(t);
                } else {
                    sb.append(id(o));
                }
                sb.append(';');
            }
        } catch (Throwable e) {
            sb.append("ERR:").append(e);
        }
        return sb.toString();
    }
}

/**
 * [FORGE 2026-11-13] A Match that can be told to ignore a game end: while a policy tries a play on the live game
 * (RlController.tryOption) the play may win or lose the game, and that end must not be booked as a played game
 * (FAI's ForkBench.QuietMatch, same reason). The memento restore then takes the game itself back.
 */
class TrialMatch extends Match {
    public volatile boolean quiet;

    public TrialMatch(GameRules rules, List<RegisteredPlayer> players, String title) {
        super(rules, players, title);
    }

    @Override
    public void addGamePlayed(Game finished) {
        if (!quiet) {
            super.addGamePlayed(finished);
        }
    }
}

/**
 * [FTAB7 2026-11-13] THE DURATION MAPS OF FORGE'S PHASE OBJECTS, next to {@link CombatSnap} (MECH's defect 1,
 * notes/rl/mechanics_tests.md section 2): Forge's GameMemento does not bring back Phase.untilMap / untilEndMap /
 * registerMap of the five phase objects (untap, upkeep, end of combat, end of turn, cleanup), so an "until (the end
 * of) your next turn" command registered inside a line stayed in the real game, and a real one was consumed by a line
 * that ran through cleanup (impulse draws, detain, goad, Teferi's Protection). capture() copies the three maps of each
 * phase object (the maps and their lists, not references; the commands themselves are the live objects), restore()
 * puts exactly those entries back. Taken and restored wherever a CombatSnap is.
 * [CLEAN9 11-15] + THE MAPS INSIDE THE TARGET CHOICES OF THE STACK: TargetChoices is a List to the memento (Kind.COLLECTION:
 * only its elements are saved and put back), so its private dividedMap (divided damage / counters) and cardControllers
 * were never restored. A line that resolved a divided spell past a target that had become illegal (MagicStack.hasFizzled
 * -> removeAll drops the target's share) left the real spell with the target back in the list and no share: Forge's
 * DamageDealEffect unboxed null (cov_c0138 g1385 NullPointerException, Fiery Justice; reproduced by replay c9_rp1385).
 */
final class PhaseSnap {
    private static final Field[] F = new Field[3];
    static final boolean OK;
    static {
        boolean ok = true;
        try {
            final String[] n = {"untilMap", "untilEndMap", "registerMap"};
            for (int i = 0; i < n.length; i++) {
                F[i] = Phase.class.getDeclaredField(n[i]);
                F[i].setAccessible(true);
            }
        } catch (Throwable e) {
            ok = false;
            System.err.println("[ftab] PhaseSnap off: " + e);
        }
        OK = ok;
    }

    private static final Field TC_DIV, TC_CTL;
    static {
        Field a = null, b = null;
        try {
            a = forge.game.spellability.TargetChoices.class.getDeclaredField("dividedMap");
            b = forge.game.spellability.TargetChoices.class.getDeclaredField("cardControllers");
            a.setAccessible(true);
            b.setAccessible(true);
        } catch (Throwable e) {
            a = null;
            b = null;
            System.err.println("[ftab] PhaseSnap target maps off: " + e);
        }
        TC_DIV = a;
        TC_CTL = b;
    }
    private final List<Map<Object, Object>> tcLive = new ArrayList<>();
    private final List<Map<Object, Object>> tcCopy = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private void captureTargets(Game game) {
        if (TC_DIV == null || TC_CTL == null) { return; }
        try {
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                int guard = 0;
                for (forge.game.spellability.SpellAbility a = si.getSpellAbility(); a != null && guard++ < 32; a = a.getSubAbility()) {
                    if (!a.usesTargeting()) { continue; }
                    final forge.game.spellability.TargetChoices tc = a.getTargets();
                    if (tc == null) { continue; }
                    for (Field f : new Field[] {TC_DIV, TC_CTL}) {
                        final Map<Object, Object> m = (Map<Object, Object>) f.get(tc);
                        if (m == null) { continue; }
                        tcLive.add(m);
                        tcCopy.add(new LinkedHashMap<>(m));
                    }
                }
            }
        } catch (Throwable e) {
            tcLive.clear();
            tcCopy.clear();
        }
    }

    private final List<Multimap<Object, Object>> live = new ArrayList<>();
    private final List<Map<Object, List<Object>>> copy = new ArrayList<>();

    private PhaseSnap() { }

    @SuppressWarnings("unchecked")
    static PhaseSnap capture(Game game) {
        if (!OK || game == null) { return null; }
        try {
            final PhaseSnap s = new PhaseSnap();
            final Phase[] ps = {game.getUntap(), game.getUpkeep(), game.getEndOfCombat(), game.getEndOfTurn(), game.getCleanup()};
            for (Phase p : ps) {
                if (p == null) { continue; }
                for (Field f : F) {
                    final Multimap<Object, Object> m = (Multimap<Object, Object>) f.get(p);
                    final Map<Object, List<Object>> c = new LinkedHashMap<>();
                    for (Object k : m.keySet()) { c.put(k, new ArrayList<>(m.get(k))); }
                    s.live.add(m);
                    s.copy.add(c);
                }
            }
            s.captureTargets(game);
            return s;
        } catch (Throwable e) {
            return null;
        }
    }

    void restore() {
        for (int i = 0; i < live.size(); i++) {
            final Multimap<Object, Object> m = live.get(i);
            final Map<Object, List<Object>> cp = copy.get(i);
            if (m.isEmpty() && cp.isEmpty()) { continue; }
            m.clear();
            for (Map.Entry<Object, List<Object>> e : cp.entrySet()) { m.putAll(e.getKey(), e.getValue()); }
        }
        for (int i = 0; i < tcLive.size(); i++) {
            final Map<Object, Object> m = tcLive.get(i);
            if (m.equals(tcCopy.get(i))) { continue; }
            m.clear();
            m.putAll(tcCopy.get(i));
            TC_FIXED.incrementAndGet();
            if (TC_DBG) { System.out.println("C9TC restored target map " + tcCopy.get(i)); }
        }
    }
    /** [CLEAN9] restores that had to put a target-choice map back (a line changed it) */
    static final boolean TC_DBG = "1".equals(System.getProperty("vardebug"));
    static final java.util.concurrent.atomic.AtomicLong TC_FIXED = new java.util.concurrent.atomic.AtomicLong();
}

/**
 * [FTAB 2026-11-13] The part of a live combat that forge.game.undo.GameMemento does NOT capture.
 *
 * Found on the first block lines (4 of 40 games died with "No band for attacker ..."): forge.game.combat.Combat keeps
 * all its state behind Guava memoizing suppliers (`private final Supplier<...> attackedByBands = Suppliers.memoize(..)`,
 * eight of them: defenders, attacking bands, blockers, damage orders, last-known information, damage table, first
 * strikers). A supplier is not in the packages the memento walks, so it is a leaf: nothing behind it is captured or
 * restored, and the AttackingBand objects are reachable only through it. Any play tried on the live game while a
 * combat exists (a removal spell on an attacker, a tried attack or block) therefore leaves the REAL combat changed
 * after the restore. This class copies those containers before a trial and writes them back after the memento's
 * restore. Use around every trial when game.getCombat() != null.
 */
final class CombatSnap {
    private static final List<Field> SUPPLIERS = new ArrayList<>();
    private static Field BAND_ATTACKERS, BAND_BLOCKED, FIRST_STRIKERS;
    static forge.game.card.CardCollection firstStrikers(Combat combat) {
        if (FIRST_STRIKERS != null) {
            try {
                final Object obj = ((com.google.common.base.Supplier<?>) FIRST_STRIKERS.get(combat)).get();
                if (obj instanceof forge.game.card.CardCollection dealt) { return dealt; }
            } catch (IllegalAccessException ignored) { }
        }
        return null;
    }
    static final boolean OK;
    static {
        boolean ok = true;
        try {
            for (Field f : Combat.class.getDeclaredFields()) {
                if (com.google.common.base.Supplier.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    SUPPLIERS.add(f);
                    if (f.getName().equals("combatantsThatDealtFirstStrikeDamage")) { FIRST_STRIKERS = f; }
                }
            }
            BAND_ATTACKERS = AttackingBand.class.getDeclaredField("attackers");
            BAND_ATTACKERS.setAccessible(true);
            BAND_BLOCKED = AttackingBand.class.getDeclaredField("blocked");
            BAND_BLOCKED.setAccessible(true);
        } catch (Throwable e) {
            ok = false;
            System.err.println("[ftab] CombatSnap unavailable: " + e);
        }
        OK = ok && !SUPPLIERS.isEmpty();
        if (!OK) { System.err.println("[ftab] CombatSnap found no supplier fields in Combat: combat lines are NOT safe"); }
    }

    private final Combat combat;
    private final List<Object> containers = new ArrayList<>();
    private final List<Object> saved = new ArrayList<>();
    private final List<Object[]> bands = new ArrayList<>();        // band, its attackers collection, their content, blocked

    private CombatSnap(Combat c) { combat = c; }

    /** null when there is no combat (nothing to protect) */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static CombatSnap capture(Game game) {
        final Combat c = game.getCombat();
        if (c == null || !OK) { return null; }
        final CombatSnap s = new CombatSnap(c);
        try {
            for (Field f : SUPPLIERS) {
                final Object o = ((com.google.common.base.Supplier<?>) f.get(c)).get();
                s.containers.add(o);
                if (o instanceof Multimap) {
                    final List<Object[]> l = new ArrayList<>();
                    for (Map.Entry e : ((Multimap<?, ?>) o).entries()) {
                        l.add(new Object[]{e.getKey(), e.getValue()});
                        if (e.getValue() instanceof AttackingBand) { s.band((AttackingBand) e.getValue()); }
                        if (e.getKey() instanceof AttackingBand) { s.band((AttackingBand) e.getKey()); }
                    }
                    s.saved.add(l);
                } else if (o instanceof Table) {
                    final List<Object[]> l = new ArrayList<>();
                    for (Table.Cell cell : ((Table<?, ?, ?>) o).cellSet()) {
                        l.add(new Object[]{cell.getRowKey(), cell.getColumnKey(), cell.getValue()});
                    }
                    s.saved.add(l);
                } else if (o instanceof Map) {
                    final List<Object[]> l = new ArrayList<>();
                    for (Map.Entry e : ((Map<?, ?>) o).entrySet()) {
                        final Object v = e.getValue();
                        l.add(new Object[]{e.getKey(), v, v instanceof Collection ? new ArrayList<>((Collection) v) : null});
                    }
                    s.saved.add(l);
                } else if (o instanceof Collection) {
                    s.saved.add(new ArrayList<>((Collection) o));
                } else {
                    s.saved.add(null);
                }
            }
        } catch (Throwable e) {
            Tab.noteError(e);
            return null;
        }
        return s;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void band(AttackingBand b) throws IllegalAccessException {
        for (Object[] x : bands) {
            if (x[0] == b) { return; }
        }
        final Object col = BAND_ATTACKERS.get(b);
        bands.add(new Object[]{b, col, new ArrayList<>((Collection) col), BAND_BLOCKED.get(b)});
    }

    /** after the memento's restore: the combat's hidden containers as they were at capture */
    @SuppressWarnings({"unchecked", "rawtypes"})
    void restore() {
        try {
            for (Object[] x : bands) {
                final Collection col = (Collection) x[1];
                col.clear();
                col.addAll((Collection) x[2]);
                BAND_ATTACKERS.set(x[0], col);
                BAND_BLOCKED.set(x[0], x[3]);
            }
            for (int i = 0; i < containers.size(); i++) {
                final Object o = containers.get(i);
                final Object sv = saved.get(i);
                if (sv == null) { continue; }
                if (o instanceof Multimap) {
                    final Multimap mm = (Multimap) o;
                    mm.clear();
                    for (Object[] e : (List<Object[]>) sv) { mm.put(e[0], e[1]); }
                } else if (o instanceof Table) {
                    final Table t = (Table) o;
                    t.clear();
                    for (Object[] e : (List<Object[]>) sv) { t.put(e[0], e[1], e[2]); }
                } else if (o instanceof Map) {
                    final Map mp = (Map) o;
                    mp.clear();
                    for (Object[] e : (List<Object[]>) sv) {
                        if (e[2] != null) {
                            ((Collection) e[1]).clear();
                            ((Collection) e[1]).addAll((Collection) e[2]);
                        }
                        mp.put(e[0], e[1]);
                    }
                } else if (o instanceof Collection) {
                    final Collection col = (Collection) o;
                    col.clear();
                    col.addAll((Collection) sv);
                }
            }
        } catch (Throwable e) {
            Tab.noteError(e);
            Tab.G_LINE_ERR.incrementAndGet();
        }
    }
}
