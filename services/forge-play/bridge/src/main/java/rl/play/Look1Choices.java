package rl.play;

import com.google.common.collect.Table;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.trigger.WrappedAbility;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Look ahead for choices normally answered by OurAi. Inside Table.unseen, resolve each candidate and check state-based
 * actions. For bounded battlefield decisions, play out combat before scoring. Each branch starts with the same sample of
 * hidden cards and restores the live game before the next candidate. Each choice kind has its own switch:
 *   -Dftab.fix.trigmore=1  TRIGGER TARGETS the trigtgt fix did not take or got wrong: a single-target slot of a chain with
 *                          several target slots (modal triggers: each mode's slot is scored by resolving only that slot's
 *                          effect), and TEAM CLASSES for every trigtgt choice: a harmful effect (OurAi.helpful false) prefers
 *                          an opponent's side, a helpful one my team's side; a candidate whose resolution changes nothing is
 *                          preferred last. The wrong side / no-effect candidate is taken only when its value is higher by more
 *                          than ftab.fix.team.margin (0.05). Tag TRIGMORE.
 *   -Dftab.fix.cardlook=1  CARDS FOR AN EFFECT: sacrifice, discard (own hand, by an effect), library / graveyard / hand zone
 *                          changes and "choose cards" of a Dig-like effect, with 2..8 candidates: each candidate's immediate
 *                          consequence is applied (sacrificed / discarded -> graveyard; moved to the effect's destination; a
 *                          card exiled from the library by an effect that lets me play it later counts as a card in hand)
 *                          and valued; an optional choice also values choosing nothing. The rule's answer is kept on a tie.
 *                          Tag CARDLOOK.
 *   -Dftab.fix.modelook=1  MODES of a modal spell / trigger not preset by a searched variant, when no mode targets: each mode
 *                          subset allowed (min..num, no repeats, at most 8 subsets) is resolved and valued. Tag MODELOOK.
 * Any failure (no value model, an error, a failed restore) leaves the rule's answer. General mechanics only, no card rules.
 */
final class Look1 {
    private Look1() { }

    // Scoped to one unseen choice. Each branch still restores its own combat,
    // phase, log and RNG state. A rollback alone does not prove the graph
    // matches, so ask patched Forge to compare before reusing the snapshot.
    static final class Siblings {
        private static final java.lang.reflect.Method MATCH = findMatch();
        private GameMemento previous;

        private static java.lang.reflect.Method findMatch() {
            try { return GameMemento.class.getMethod("matchesCurrent", Object.class); }
            catch (NoSuchMethodException | SecurityException e) { return null; }
        }

        GameMemento capture(Game game) {
            if (MATCH == null) return GameMemento.capture(game); // stock Forge
            if (previous != null) {
                try {
                    if (Boolean.TRUE.equals(MATCH.invoke(previous, game))) return previous;
                } catch (ReflectiveOperationException ignored) { }
            }
            return previous = GameMemento.capture(game);
        }
    }
    static final boolean TRIGMORE = BotConfig.CURRENT.fixTrigmore();
    static final boolean CARDS = BotConfig.CURRENT.fixCardlook();
    static final boolean MODES = BotConfig.CURRENT.fixModelook();
    static final double TEAM_M = Double.parseDouble(System.getProperty("ftab.fix.team.margin", "0.05"));
    static final int MAXC = 8;

    static final class Cx { Game game; TabAgent.Ctl ctl; Tab tab; SpellAbility pending; Sequence sequence; }

    static Cx cx(Player ai) {
        try {
            final Game game = ai.getGame();
            if (FullSeat.searching || Lines.active(game) || game.isSimulationCopy() || game.isGameOver() || Ponder.active()) { return null; }
            if (!(ai.getController() instanceof TabAgent.Ctl)) { return null; }
            final TabAgent.Ctl ctl = (TabAgent.Ctl) ai.getController();
            final Tab tab = ctl.whole != null ? ctl.whole.tab : null;
            if (tab == null || tab.model == null || tab.linesBroken[0] || ctl.trialBroken) { return null; }
            final Cx x = new Cx();
            x.game = game; x.ctl = ctl; x.tab = tab;
            return x;
        } catch (RuntimeException e) { return null; }
    }

    /** [LOOKTIME] the kind of the choice being looked at (log tag LOOKTIME) */
    static final ThreadLocal<String> KIND = ThreadLocal.withInitial(() -> "LOOK1");
    enum Horizon { RESOLUTION, COMBAT, FOLLOW_UP, EQUIP_ESTIMATE }

    // Use one horizon for the whole comparison. Never replay a spell already on
    // the stack or start a second combat when damage has already been dealt.
    static boolean combatWindow(Game game, int branches) {
        final PhaseHandler ph = game.getPhaseHandler();
        if (branches > MAXC || game.isGameOver() || !game.getStack().isEmpty()
                || ph.getPlayerTurn() == null || ph.getPlayerTurn().isPhasesReversed()) { return false; }
        return (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.COMBAT_BEGIN)
                || ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS) || ph.is(PhaseType.COMBAT_DECLARE_BLOCKERS)
                || ph.is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE))
                && game.getCardsIn(ZoneType.Battlefield).size() < 30;
    }

    static boolean affectsBoard(List<GameObject> targets) {
        return targets.stream().anyMatch(t -> t instanceof Player || t instanceof Card c && c.isInZone(ZoneType.Battlefield));
    }

    // A target or mode can be chosen before the announcing player pays.
    // Only reserve mana costs we can reproduce. Otherwise that seat passes.
    static boolean reserveCost(SpellAbility pending) {
        if (pending == null || pending.isTrigger()) { return true; }
        if (pending.isSpell() && pending.getHostCard().isInZone(ZoneType.Hand)) { return false; }
        var cost = pending.getPayCosts();
        if (cost == null || !cost.hasManaCost()) { return true; }
        if (!cost.isOnlyManaCost() || cost.getTotalMana().countX() > 0) { return false; }
        var copy = pending.copy(pending.getHostCard(), false);
        return new forge.game.cost.CostPayment(copy.getPayCosts(), copy)
                .payComputerCosts(new forge.ai.AiCostDecision(copy.getActivatingPlayer(), copy, false));
    }

    // Replay two legal casts under Forge priority, varying one target at a
    // time. The live player commits only to the first action and re-plans
    // after any responses. A combat win must actually end the simulated game.
    static final class Sequence {
        private final SpellAbility first, second;
        private final List<GameObject> targets;
        private final List<List<GameObject>> variants;
        private final List<GameObject> chosen = new ArrayList<>();
        private int started, cast;
        private boolean won;
        private GameObject firstTarget;

        Sequence(SpellAbility first, SpellAbility second, List<GameObject> targets, List<List<GameObject>> variants) {
            this.first = first;
            this.second = second;
            this.targets = targets;
            this.variants = variants;
        }

        List<SpellAbility> next(Player me) {
            if (started != cast || started >= 2) { return null; }
            SpellAbility original = started == 0 ? first : second;
            Card host = original.getHostCard();
            if (!me.getCardsIn(ZoneType.Hand).contains(host) || me.getGame().getCardState(host) != host) { return null; }
            SpellAbility sa = original.copy(host, false);
            sa.setActivatingPlayer(me);
            if (!sa.canPlay() || !Tab.canPayWithCastFrom(me, host, sa)) { return null; }
            started++;
            return List.of(sa);
        }

        // Record the normal target first. A later replay can choose an
        // alternative here, including for a trigger produced by the cast.
        void target(SpellAbility sa) {
            if (started == 0 || sa.getHostCard() == null
                    || sa.getHostCard().getId() != (started == 1 ? first : second).getHostCard().getId()
                    || !sa.usesTargeting() || sa.getTargets().size() != 1 || sa.getMinTargets() != 1
                    || sa.getMaxTargets() != 1 || sa.isDividedAsYouChoose() || sa.hasParam("TargetingPlayer")
                    || sa.getTargetRestrictions().isRandomTarget()) { return; }
            GameObject normal = sa.getTargets().get(0);
            if (!(normal instanceof Player) && !(normal instanceof Card c && c.isInZone(ZoneType.Battlefield))) { return; }
            GameObject pick = normal;
            sa.resetTargets();
            if (chosen.size() < targets.size()) {
                GameObject wanted = targets.get(chosen.size());
                pick = sa.getTargetRestrictions().getAllCandidates(sa, false).stream()
                        .filter(t -> wanted.equals(t) && sa.canTarget(t)).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Stale sequence target"));
            } else if (variants.size() < MAXC) {
                for (GameEntity other : sa.getTargetRestrictions().getAllCandidates(sa, false)) {
                    if (normal.equals(other) || !sa.canTarget(other) || !Pod.targetOk(sa.getActivatingPlayer(), sa, other)) { continue; }
                    List<GameObject> path = new ArrayList<>(chosen);
                    path.add(other);
                    variants.add(path);
                    if (variants.size() == MAXC) { break; }
                }
            }
            sa.getTargets().add(pick);
            chosen.add(pick);
            if (started == 1 && cast == 0 && sa.isSpell()) { firstTarget = pick; }
        }

        static void refine(Tab tab, Player me, TabAgent.Ctl ctl, Decision d, String[] why, List<Double> scores,
                           GameObject[] forced) {
            Game game = me.getGame();
            if (tab.linesBroken[0] || ctl.trialBroken || Lines.decOver() || !game.getPhaseHandler().is(PhaseType.MAIN1, me)
                    || scores.size() != d.opts.size() || !combatWindow(game, 2)
                    || scores.stream().anyMatch(v -> v != null && v >= 100.0)) { return; }
            List<Integer> roots = new ArrayList<>();
            for (int i = 1; i < d.opts.size(); i++) {
                if (why[i] == null && scores.get(i) != null && d.opts.get(i).ref instanceof SpellAbility sa
                        && sa.isSpell() && sa.getHostCard().isInZone(ZoneType.Hand) && !Lines.banned(game, sa)) { roots.add(i); }
            }
            if (roots.size() < 2 || me.getCreaturesInPlay().stream().noneMatch(forge.game.combat.CombatUtil::canAttack)) { return; }
            roots.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
            Card lead = ((SpellAbility) d.opts.get(roots.get(0)).ref).getHostCard();
            roots.subList(1, roots.size()).removeIf(i -> lead.equals(((SpellAbility) d.opts.get(i).ref).getHostCard()));
            if (roots.size() < 2) { return; }
            Cx x = new Cx();
            x.game = game; x.ctl = ctl; x.tab = tab;
            Siblings siblings = new Siblings();
            for (int i = 0; i < 2; i++) {
                int index = roots.get(i);
                SpellAbility first = (SpellAbility) d.opts.get(index).ref;
                SpellAbility second = (SpellAbility) d.opts.get(roots.get(1 - i)).ref;
                List<List<GameObject>> paths = new ArrayList<>();
                paths.add(List.of());
                for (int k = 0; k < paths.size(); k++) {
                    if (Lines.decOver() || tab.linesBroken[0]) { return; }
                    x.sequence = new Sequence(first, second, paths.get(k), paths);
                    Double value = one(x, me, () -> { }, 0, siblings, tab.linesBroken, null, Horizon.COMBAT);
                    if (value == null || tab.linesBroken[0] || !x.sequence.won || x.sequence.cast != 2) { continue; }
                    // Use the same terminal scale as Lines.toEndOfTurn. A nonterminal
                    // preview is shorter than the normal search, so retain its score.
                    scores.set(index, DeltaRanker.ACTIVE == null ? value : 100.0 + value);
                    forced[index] = x.sequence.firstTarget;
                    if (forced[index] != null) { tab.tgtAlts.put(index, List.of()); }
                    if (Boolean.getBoolean("ftab.strategy.trace")) {
                        System.out.println("JOINT win first=" + first.getHostCard() + " second=" + second.getHostCard()
                                + " targets=" + x.sequence.chosen);
                    }
                    break;
                }
            }
        }
    }

    // Let Forge own the priority order, passes, damage and stack. Each seat
    // considers a small number of casts against passing, with no recursive
    // search inside those probes. The next seat then sees the actual spell.
    static final class CombatPriority extends Lines.AiCtl {
        private final Cx x;
        private int probes = MAXC;

        CombatPriority(Cx x, Player player) {
            super(x.game, player);
            this.x = x;
        }

        private Sequence sequence() {
            return x.sequence != null && getPlayer() == x.ctl.getPlayer() && getGame().getPhaseHandler().is(PhaseType.MAIN1)
                    ? x.sequence : null;
        }

        @Override public boolean chooseTargetsFor(SpellAbility sa) {
            boolean ok = super.chooseTargetsFor(sa);
            if (ok && sequence() != null) { x.sequence.target(sa); }
            return ok;
        }

        @Override protected boolean prepareTargets(SpellAbility sa, boolean mandatory) {
            boolean ok = super.prepareTargets(sa, mandatory);
            if (ok && sequence() != null) { x.sequence.target(sa); }
            return ok;
        }

        @Override public boolean playChosenSpellAbility(SpellAbility sa) {
            Sequence plan = sequence();
            if (plan == null || plan.started == plan.cast) { return super.playChosenSpellAbility(sa); }
            int n = getGame().getStack().getSpellsCastThisTurn().size();
            boolean ok = super.playChosenSpellAbility(sa);
            if (ok && getGame().getStack().getSpellsCastThisTurn().size() > n) {
                plan.cast++;
            }
            return ok;
        }

        @Override public List<SpellAbility> chooseSpellAbilityToPlay() {
            Lines.tick();
            final Game game = x.game;
            final Player me = getPlayer();
            if (probes <= 0) { return null; }
            if (game.getStack().isEmpty()) {
                final PhaseType phase = game.getPhaseHandler().getPhase();
                if (phase == PhaseType.MAIN1 && x.sequence != null) {
                    return sequence() == null ? null : x.sequence.next(me);
                }
                if (phase == PhaseType.COMBAT_END || phase == PhaseType.COMBAT_DAMAGE) { return null; }
            } else if (RoundPlan.opponentStack(me) == null) { return null; }
            final List<SpellAbility> spells = RoundPlan.replies(me);
            if (spells.isEmpty()) { return null; }
            final Siblings siblings = new Siblings();
            final boolean[] broken = new boolean[1];
            Double best = probe(null, siblings, broken);
            if (best == null) { return null; }
            SpellAbility chosen = null;
            for (SpellAbility spell : spells) {
                if (probes == 0 || best == 1.0) { break; }
                probes--;
                Double value = probe(spell, siblings, broken);
                if (value != null && value > best) {
                    best = value;
                    chosen = spell;
                }
            }
            return chosen == null ? null : List.of(chosen);
        }

        private Double probe(SpellAbility spell, Siblings siblings, boolean[] broken) {
            Double value = one(x, getPlayer(), () -> {
                if (spell == null) { return; }
                int count = x.game.getStack().getSpellsCastThisTurn().size();
                getPlayer().getController().playChosenSpellAbility(spell.copy(spell.getHostCard(), false));
                if (x.game.getStack().getSpellsCastThisTurn().size() == count) {
                    throw new IllegalStateException("Combat spell did not cast");
                }
            }, 0, siblings, broken, null, Horizon.FOLLOW_UP);
            if (broken[0]) {
                x.tab.linesBroken[0] = true;
                throw new IllegalStateException("Failed to restore combat probe");
            }
            return value;
        }

        static void play(Cx x, Player passing) {
            final Game game = x.game;
            final PhaseHandler ph = game.getPhaseHandler();
            if (game.isGameOver()) { return; }
            if (ph.is(PhaseType.MAIN1) && x.sequence == null) {
                advanceTo(game, PhaseType.COMBAT_BEGIN);
            }
            if (game.isGameOver()) { return; }
            if (!ph.getPhase().isBefore(PhaseType.MAIN2)) { return; }
            ph.resetPriority();
            final int turn = ph.getTurn();
            withSeats(x, passing, new ArrayList<>(game.getPlayers()), 0, () -> {
                for (int i = 0; !game.isGameOver() && ph.getPhase().isBefore(PhaseType.MAIN2); i++) {
                    if (i >= 128 || ph.getTurn() != turn) { throw new IllegalStateException("Incomplete combat"); }
                    Lines.tick();
                    ph.mainLoopStep();
                }
            });
        }

        private static void withSeats(Cx x, Player passing, List<Player> seats, int i, Runnable run) {
            if (i == seats.size()) { run.run(); return; }
            Player p = seats.get(i);
            if (p == passing) { withSeats(x, passing, seats, i + 1, run); return; }
            p.runWithController(() -> withSeats(x, passing, seats, i + 1, run), new CombatPriority(x, p));
        }
    }

    private static void advanceTo(Game game, PhaseType phase) {
        if (game.isGameOver()) { return; }
        boolean reached = game.getPhaseHandler().devAdvanceToPhase(phase, () -> {
            Lines.resolve(game);
            if (!game.isGameOver() && !game.getStack().isEmpty()) {
                throw new IllegalStateException("Unfinished combat trigger chain");
            }
        });
        if (!reached && !game.isGameOver()) { throw new IllegalStateException("Incomplete combat preview"); }
    }

    static double[] eval(Cx x, Player me, List<Runnable> steps, boolean[] inert, String kind, boolean board) {
        if (LookCap.ON && !LookCap.take(x.game, me, steps.size())) { return null; }
        final long lt0 = System.nanoTime();
        KIND.set(kind);
        try {
            Horizon horizon = board && combatWindow(x.game, steps.size()) ? Horizon.COMBAT : Horizon.RESOLUTION;
            return eval0(x, me, steps, inert, horizon);
        } finally {
            KIND.remove();
            if (LookCap.ON) { LookCap.ms(System.nanoTime() - lt0); }
        }
    }
    /** Return null on failure. The optional inert array records immediate changes before any combat actions. */
    static double[] eval0(Cx x, Player me, List<Runnable> steps, boolean[] inert, Horizon horizon) {
        final double[] v = new double[steps.size()];
        final boolean[] broke = new boolean[1];
        final Boolean done = x.ctl.table.unseen(() -> {
            final Look1.Siblings siblings = new Look1.Siblings();
            for (int i = 0; i < steps.size(); i++) {
                final Double d = one(x, me, steps.get(i), i, siblings, broke, inert, horizon);
                if (broke[0] || d == null) { return Boolean.FALSE; }
                v[i] = d;
            }
            return Boolean.TRUE;
        });
        if (broke[0]) { x.tab.linesBroken[0] = true; }
        return done == null || !done ? null : v;
    }

    static Double one(Cx x, Player me, Runnable step, int i, Look1.Siblings siblings, boolean[] broke, boolean[] inert, Horizon horizon) {
        final Game game = x.game;
        final GameMemento m;
        try { m = siblings.capture(game); } catch (Throwable e) { return null; }
        final PhaseSnap psn = PhaseSnap.capture(game);
        final CombatSnap cs = CombatSnap.capture(game);
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final boolean clock = Lines.clockStart();
        final boolean was = FullSeat.searching;
        final Double[] res = new Double[1];
        FullSeat.searching = true;
        Lines.sim(game, 1);
        try {
            final boolean combat = horizon == Horizon.COMBAT;
            final long seed = previewSeed(x);
            MyRandom.setRandom(new java.util.Random(combat ? seed : seed + i));
            if (combat && x.sequence == null) { Lines.hide(game, me, new java.util.Random(seed)); }
            Lines.withAi(game, new ArrayList<>(game.getPlayers()), 0, () -> {
                final boolean estimate = horizon == Horizon.EQUIP_ESTIMATE;
                final int draws = estimate ? Lines.Resources.attackDraws(me) : 0;
                final boolean canFollow = !combat || reserveCost(x.pending);
                final String before = inert != null ? Ponder.state(game) : null;
                step.run();
                game.getAction().checkStateEffects(true);
                // A later attack must not make an ineffective target look useful.
                if (inert != null) { inert[i] = before.equals(Ponder.state(game)); }
                if (combat) { CombatPriority.play(x, canFollow ? null : me); }
                if (combat && x.sequence != null) { x.sequence.won = game.isGameOver() && Tab.over(game, me) == 1.0; }
                if (horizon == Horizon.FOLLOW_UP) { advanceTo(game, PhaseType.MAIN2); }
                res[0] = x.tab.scoreCleanup(game, me, x.ctl.mulls, Tab.visible(game, me));
                if (estimate && res[0] != null) {
                    final int change = Lines.Resources.attackDraws(me) - draws;
                    res[0] += DeltaRanker.ACTIVE.optDelta("opt_activation_card_gain", Integer.signum(change));
                }
            });
        } catch (Throwable e) {
            res[0] = null;
        } finally {
            final long held = Lines.clockPause();
            boolean ok;
            try { ok = m.restore() && m.problems.isEmpty(); } catch (Throwable e) { ok = false; }
            if (cs != null) { cs.restore(); }
            if (psn != null) { psn.restore(); }
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            Lines.sim(game, -1);
            FullSeat.searching = was;
            Lines.clockResume(held, clock);
            if (!ok) { broke[0] = true; }
        }
        return res[0];
    }

    static long previewSeed(Cx x) {
        return 0x5DEECE66DL * (x.ctl.gameId + 1) + 7919L * x.ctl.st.asked;
    }

    static String name(GameObject o) { return TrigTgt.name(o); }

    // The one-step evaluator only sees a card leave the graveyard. A later
    // trigger may put the same card to use during the upcoming combat.
    static void imprintBeforeCombat(Player me, SpellAbility sa) {
        if (sa.getApi() != ApiType.ChangeZone || sa.getMinTargets() != 0 || sa.getMaxTargets() != 1
                || !"Exile".equals(sa.getParam("Destination")) || sa.getTargetRestrictions().isRandomTarget()
                || sa.hasParam("TargetingPlayer")) { return; }
        final Cx x = cx(me);
        if (x == null || !x.game.getStack().isEmpty()) { return; }
        final PhaseHandler ph = x.game.getPhaseHandler();
        if (ph.getPlayerTurn() != me || !ph.is(PhaseType.MAIN1) || me.isPhasesReversed()) { return; }
        boolean imprint = false;
        for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            if (sub.usesTargeting()) { return; }
            if (sub.hasParam("ImprintCards")) { imprint = true; }
        }
        if (!imprint) { return; }
        final Card chosen = sa.getTargetCard();
        final List<Card> options = new ArrayList<>();
        options.add(chosen);
        for (GameEntity e : sa.getTargetRestrictions().getAllCandidates(sa)) {
            if (e instanceof Card c && !options.contains(c) && sa.canTarget(c)) { options.add(c); }
        }
        if (options.size() >= MAXC) { return; }
        options.add(null);
        final List<Runnable> steps = new ArrayList<>();
        final boolean[] exiled = new boolean[options.size()];
        final long seed = previewSeed(x);
        for (int i = 0; i < options.size(); i++) {
            final int slot = i;
            steps.add(() -> {
                // Pair the branches on the same hidden cards and random choices.
                Lines.hide(x.game, me, new java.util.Random(seed));
                MyRandom.setRandom(new java.util.Random(seed));
                resolveImprint(sa, options.get(slot));
                CombatPriority.play(x, null);
                exiled[slot] = me.getCardsIn(ZoneType.Exile).contains(chosen);
            });
        }
        final double[] v = eval(x, me, steps, null, "IMPRINT", false);
        if (v == null) { return; }
        int best = imprintChoice(v, exiled);
        if (best == 0) { return; }
        sa.resetTargets();
        if (options.get(best) != null) { sa.getTargets().add(options.get(best)); }
    }

    static void resolveImprint(SpellAbility sa, Card target) {
        SpellAbility original = sa instanceof WrappedAbility w ? w.getWrappedAbility() : sa;
        SpellAbility copy = original.copy(sa.getHostCard(), false);
        copy.setTriggeringObjects(original.getTriggeringObjects());
        copy.resetTargets();
        if (target != null) { copy.getTargets().add(target); }
        AbilityUtils.resolve(copy);
    }

    // Keep the original assignment on ties or if the projected later
    // opportunity never actually took the reserved card.
    static int imprintChoice(double[] v, boolean[] exiled) {
        int best = 0;
        for (int i = 1; i < v.length; i++) {
            if (exiled[i] && v[i] > v[best]) { best = i; }
        }
        return best;
    }

    // ------------------------------------------------------------------ (a) trigger targets: team classes, multi-slot chains
    static Player sideOf(GameObject o) {
        return o instanceof Player ? (Player) o
                : o instanceof Card ? ((Card) o).getController()
                : o instanceof SpellAbility ? ((SpellAbility) o).getActivatingPlayer()
                : null;
    }

    /** the candidate to take: the best value, unless a candidate of the right side (harm -> opponents, help -> my team) that
     *  does something is within TEAM_M of it; then a right-side one; inert[] may be null */
    static int teamPick(Player ai, SpellAbility sa, List<GameObject> cand, double[] v, boolean[] inert) {
        return teamPick(ai, sa, cand, v, inert, TEAM_M);
    }
    /** margin = how far below the best value a right-side candidate may be and still win (TIE_M: exact ties only) */
    static final double TIE_M = 0.002;
    static int teamPick(Player ai, SpellAbility sa, List<GameObject> cand, double[] v, boolean[] inert, double margin) {
        return teamPick(ai, sa, cand, v, inert, margin, null);
    }
    /** harm0: the effect's side when the caller knows it (null = OurAi.helpful decides, which calls every unknown effect harmful) */
    static int teamPick(Player ai, SpellAbility sa, List<GameObject> cand, double[] v, boolean[] inert, double margin, Boolean harm0) {
        int b = 0;
        for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
        boolean harm;
        try { harm = harm0 != null ? harm0 : !OurAi.helpful(sa); } catch (RuntimeException e) { return b; }
        // Optional counterspells: never counter own/ally spell when any opponent stack target exists
        if (sa != null && sa.getApi() == ApiType.Counter && !sa.isMandatory()) {
            int oppBest = -1;
            for (int i = 0; i < v.length; i++) {
                final Player p = sideOf(cand.get(i));
                if (p != null && ai.isOpponentOf(p) && (oppBest < 0 || v[i] > v[oppBest])) { oppBest = i; }
            }
            if (oppBest >= 0) { return oppBest; }
        }
        for (int tier = 0; tier < 2; tier++) {
            int g = -1;
            for (int i = 0; i < v.length; i++) {
                final Player p = sideOf(cand.get(i));
                if (p == null) { continue; }
                final boolean right = harm ? ai.isOpponentOf(p) : !ai.isOpponentOf(p);
                if (!right || (tier == 0 && inert != null && inert[i])) { continue; }
                if (g < 0 || v[i] > v[g]) { g = i; }
            }
            if (g >= 0 && v[b] - v[g] <= margin) { return g; }
        }
        return b;
    }

    /** a single-target slot of a chain with several target slots (modal triggers): score each candidate by resolving only this
     *  slot's own effect; null = the rule answers */
    static Boolean multiSlot(Player ai, SpellAbility sa, TargetRestrictions tr) {
        final Cx x = cx(ai);
        if (x == null || sa.getMinTargets() != 1 || sa.getMaxTargets() != 1 || sa.getApi() == null || sa.getApi().getSpellEffect() == null) { return null; }
        final List<GameObject> cand = new ArrayList<>();
        for (GameEntity e : tr.getAllCandidates(sa, false)) {
            if (!(e instanceof Card) && !(e instanceof Player)) { return null; }
            if (sa.canTarget(e)) { cand.add(e); }
        }
        x.pending = sa.getRootAbility();
        if (TrigTgt.TGTALL) { if (cand.size() > TrigTgt.TGTALL_MAX) { TrigTgt.shortList2(ai, sa, cand); } }   // [FEAT6] ftab.fix.tgtall
        else if (cand.size() > TrigTgt.MAX) { TrigTgt.shortList(ai, cand); }
        if (cand.size() < 2 || cand.size() > TrigTgt.cap() + 2) { return null; }
        final List<Runnable> steps = new ArrayList<>();
        for (GameObject c : cand) {
            steps.add(() -> { sa.resetTargets(); sa.getTargets().add(c); sa.getApi().getSpellEffect().resolve(sa); });
        }
        final boolean[] inert = new boolean[cand.size()];
        final double[] v = eval(x, ai, steps, inert, "TRIGMORE", affectsBoard(cand));
        sa.resetTargets();
        if (v == null) { return null; }
        int b = teamPick(ai, sa, cand, v, inert);
        if (LookTie.ON) { b = LookTie.pick(ai, sa, cand, v, b, "TRIGMORE"); if (b < 0) { return null; } }   // [FEAT8] ftab.fix.looktie
        sa.getTargets().add(cand.get(b));
        if (!sa.isTargetNumberValid()) { sa.resetTargets(); return null; }
        SearchFix.CNT2.incrementAndGet(4);
        System.out.println("TRIGMORE multi seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
            + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + name(cand.get(b)) + " | " + list(cand, v, inert));
        return Boolean.TRUE;
    }

    static String list(List<?> cand, double[] v, boolean[] inert) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            final Object o = cand.get(i);
            sb.append(i == 0 ? "" : ", ").append(o instanceof GameObject ? name((GameObject) o) : String.valueOf(o))
              .append(String.format(Locale.ROOT, "=%.3f", v[i])).append(inert != null && inert[i] ? "(no effect)" : "");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ (b) cards for an effect
    /** a card exiled from the library by this effect may be played later (hideaway, "you may cast it", a Play sub-ability) */
    static boolean playLater(SpellAbility sa, Card c) {
        try {
            final Card h = sa.getHostCard();
            if (h != null && h.hasKeyword(Keyword.HIDEAWAY)) { return true; }
            if (sa.isKeyword(Keyword.HIDEAWAY)) { return true; }
            final SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            for (SpellAbility s = root; s != null; s = s.getSubAbility()) {
                if (s.getApi() == ApiType.Play) { return true; }
                if (s.getApi() == ApiType.Effect && s.hasParam("StaticAbilities") && h != null) {
                    for (String st : s.getParam("StaticAbilities").split(",")) {
                        final String t = h.getSVar(st.trim());
                        if (t == null || !t.contains("MayPlay")) { continue; }
                        // which exiled cards the permission covers (Affected$ without the "remembered" part), e.g. creatures only
                        final java.util.regex.Matcher am = java.util.regex.Pattern.compile("Affected\\$\\s*([^|]+)").matcher(t);
                        if (!am.find()) { return true; }
                        final String aff = am.group(1).trim().replace(".IsRemembered+", ".").replace("+IsRemembered", "").replace(".IsRemembered", "").replace("IsRemembered", "Card");
                        return c == null || c.isValid(aff.split(","), sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : c.getOwner(), h, sa);
                    }
                }
            }
        } catch (RuntimeException e) { /* no */ }
        return false;
    }

    /** where the chosen cards go, from the effect's parameters (null = unknown: the rule answers) */
    static ZoneType destOf(SpellAbility sa) {
        if (sa == null) { return null; }
        String d = sa.hasParam("DestinationZone") ? sa.getParam("DestinationZone") : sa.hasParam("Destination") ? sa.getParam("Destination") : null;
        if (d == null && sa.getApi() == ApiType.Dig) { d = "Hand"; }
        if (d == null) { return null; }
        try { return ZoneType.smartValueOf(d.split(",")[0].trim()); } catch (RuntimeException e) { return null; }
    }

    /** the immediate consequence of choosing c */
    static void apply(Game g, String kind, ZoneType dest, boolean fromLib, boolean later, Card c) {   // later: playLater(sa, c)
        switch (kind) {
            case "SACRIFICE", "DISCARD" -> g.getAction().moveToGraveyard(c, null);
            default -> {
                if (dest == ZoneType.Exile && fromLib && later) { g.getAction().moveToHand(c, null); }
                else if (dest == ZoneType.Hand) { g.getAction().moveToHand(c, null); }
                else if (dest == ZoneType.Graveyard) { g.getAction().moveToGraveyard(c, null); }
                else if (dest == ZoneType.Library) { g.getAction().moveToLibrary(c, -1, null); }
                else { g.getAction().moveTo(dest, c, null, null); }
            }
        }
    }

    /** the cards to choose, or null (the rule's answer stands). rule = the rule's answer (kept on a tie). */
    static List<Card> cards(Player ai, SpellAbility sa, String kind, Iterable<Card> options, int min, int max, ZoneType dest, boolean fromLib, List<Card> rule) {
        if (!CARDS || options == null) { return null; }
        try {
            final List<Card> cand = new ArrayList<>();
            for (Card c : options) { if (c != null && !cand.contains(c)) { cand.add(c); } }
            // ==== [FEAT8] ftab.fix.lookcap: a sacrifice asked for a spell still in my hand is a cost probe (emerge-style cost
            // reduction while the options are listed), not a decision - the rule answers; the same question in the same window
            // gets the same answer (memo) ====
            if (LookCap.ON && "SACRIFICE".equals(kind) && sa != null && sa.getHostCard() != null && sa.getHostCard().isInZone(ZoneType.Hand)) { LookCap.CNT.incrementAndGet(3); return null; }
            // When digging/tutoring from library into hand while already at >= 5 lands and low on open mana (e.g. Dig Through
            // Time in upkeep), 1-ply lookahead overvalues lands (free to play this turn) over spells that will be cast next turn.
            if (fromLib && dest == ZoneType.Hand && ai != null && ai.getLandsInPlay().size() >= 5
                    && forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai) <= 2) {
                boolean hasLand = false, hasNonLand = false;
                for (Card c : cand) { if (c.isLand()) { hasLand = true; } else { hasNonLand = true; } }
                if (hasLand && hasNonLand) { return null; }
            }
            final String lkKey = LookCap.ON && cx(ai) != null ? LookCap.key(ai, sa, kind, cand, min, max) : null;   // live game only (never inside a line)
            if (lkKey != null) { final List<Card> hit = LookCap.memo(lkKey, cand); if (hit != null) { return hit == LookCap.RULE ? null : hit; } }
            final List<Card> res = cards0(ai, sa, kind, cand, min, max, dest, fromLib, rule);
            if (lkKey != null) { LookCap.put(lkKey, res); }
            return res;
        } catch (RuntimeException e) { return null; }
    }
    static List<Card> cards0(Player ai, SpellAbility sa, String kind, List<Card> cand, int min, int max, ZoneType dest, boolean fromLib, List<Card> rule) {
        try {
            if (cand.size() < (min == 0 ? 1 : 2) || cand.size() > MAXC || max < 1) { return null; }
            final boolean chosen = dest == null && OptFree.chosenCard(sa, kind, min);   // [FEAT10] ftab.fix.optfree (b)
            if (!"SACRIFICE".equals(kind) && !"DISCARD".equals(kind) && dest == null && !chosen) { return null; }
            final Cx x = cx(ai);
            if (x == null) { return null; }
            final int ruleN = rule == null ? 0 : rule.size();
            int k = Math.max(ruleN, min);
            if (k == 0 && min == 0) { k = 1; }
            k = Math.min(k, Math.min(max, cand.size()));
            if (k < 1 || k >= cand.size() && min >= cand.size()) { return null; }   // every card is taken anyway
            boolean later = false;
            final List<Runnable> steps = new ArrayList<>();
            final boolean c2 = CL2;   // [FEAT6] ftab.fix.cardlook2
            final int[] cmdLeft = new int[cand.size() + 1];
            for (Card c : cand) {
                final boolean lc = sa != null && dest == ZoneType.Exile && fromLib && playLater(sa, c);
                later |= lc;
                final int ix = steps.size();
                if (chosen) { steps.add(() -> { OptFree.setChosen(sa, c); rest(x.game, sa); }); continue; }   // [FEAT10] optfree (b)
                steps.add(!c2 ? () -> apply(x.game, kind, dest, fromLib, lc, c)
                    : () -> { final int b0 = cmdOnBf(ai); apply(x.game, kind, dest, fromLib, lc, c); remember(sa, c); rest(x.game, sa); cmdLeft[ix] = Math.max(0, b0 - cmdOnBf(ai)); });
            }
            final boolean none = min == 0;
            // ==== [FEAT9 11-27] ftab.fix.opttake: a FREE optional choice (cards from library / graveyard / exile / command zone
            // to my hand / battlefield, or exiled to play later) keeps the rule's take / decline answer; the look-ahead only picks
            // WHICH card. Tag OPTTAKE ====
            final boolean optFree = OPTTAKE && none && rule != null && free(kind, cand, dest, later || (sa != null && dest == ZoneType.Exile && fromLib && playLater(sa, null)));
            if (optFree && ruleN == 0) { OPT_CNT.incrementAndGet(1); return null; }   // the rule declines: no look-ahead
            // ==== end ftab.fix.opttake (a) ====
            if (none && chosen) { steps.add(() -> { OptFree.setChosen(sa, null); rest(x.game, sa); }); }   // [FEAT10] optfree (b)
            else if (none) { steps.add(!c2 ? () -> { } : () -> { final int b0 = cmdOnBf(ai); rest(x.game, sa); cmdLeft[cand.size()] = Math.max(0, b0 - cmdOnBf(ai)); }); }
            final CardCollection chosen0 = chosen ? new CardCollection(sa.getHostCard().getChosenCards()) : null;
            final double[] v0;
            final boolean board = !fromLib && k == 1 && ("SACRIFICE".equals(kind) || dest == ZoneType.Battlefield);
            try { v0 = eval(x, ai, steps, null, "CARDLOOK " + kind, board); } finally { if (chosen) { sa.getHostCard().setChosenCards(chosen0); } }
            if (v0 == null) { return null; }
            // ==== [FEAT6 11-27] ftab.fix.cardlook2 (b): my commander leaving the battlefield costs CL2_CMD of value (tax / tempo) ====
            final double[] v = v0.clone();
            if (c2) { for (int i = 0; i < v.length; i++) { v[i] -= CL2_CMD * cmdLeft[i]; } }
            final List<Integer> ord = new ArrayList<>();
            for (int i = 0; i < cand.size(); i++) { ord.add(i); }
            ord.sort((a, b) -> Double.compare(v[b], v[a]));
            final List<Card> out = new ArrayList<>();
            for (int i = 0; i < k; i++) { out.add(cand.get(ord.get(i))); }
            if (none && v[cand.size()] > v[ord.get(0)]) {
                if (optFree) {   // [FEAT9] ftab.fix.opttake: "(none)" may not beat taking a free card
                    OPT_CNT.incrementAndGet(0);
                    System.out.println("OPTTAKE " + kind + " seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
                        + (sa == null || sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " dest=" + dest + " -> " + out + " (none was " + String.format(Locale.ROOT, "%.3f", v[cand.size()]) + ")");
                } else { out.clear(); }
            }
            // a tie with the rule's answer keeps the rule's answer
            if (rule != null && ruleN == out.size()) {
                double rv = 0, ov = 0;
                for (Card c : rule) { final int i = cand.indexOf(c); if (i < 0) { rv = Double.NaN; break; } rv += v[i]; }
                for (Card c : out) { ov += v[cand.indexOf(c)]; }
                if (ruleN == 0) { rv = v[cand.size() < v.length ? cand.size() : 0]; ov = rv; }
                if (!Double.isNaN(rv) && ov - rv <= (c2 ? CL2_TIE * Math.max(1, ruleN) : 1e-9)) { out.clear(); out.addAll(rule); }   // [FEAT6] (c) ties within ftab.fix.cardlook2.tie -> rule
            }
            final boolean same = rule != null && out.size() == ruleN && rule.containsAll(out);
            if (chosen) {   // [FEAT10] optfree (b)
                OptFree.CNT.incrementAndGet(1);
                if (!out.isEmpty()) { OptFree.CNT.incrementAndGet(2); }
                System.out.println("OPTFREE choose seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
                    + sa.getHostCard().getName() + " -> " + (out.isEmpty() ? "(none)" : out.toString()) + " | " + list(withNone(cand), v, null));
            }
            if (c2) {
                int nCmd = 0;
                for (int c : cmdLeft) { nCmd += c; }
                if (nCmd > 0) { CL2_CNT.incrementAndGet(0); }
                if (!same) { CL2_CNT.incrementAndGet(1); }
                System.out.println("CARDLOOK2 " + kind + " " + (sa == null || sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + out + (same ? " (= rule)" : "")
                    + " | raw " + list(none ? withNone(cand) : cand, v0, null) + (nCmd > 0 ? " | commander leaves: " + java.util.Arrays.toString(cmdLeft) : ""));
            }
            SearchFix.CNT2.incrementAndGet(2);
            final List<Object> labels = new ArrayList<>(cand);
            if (none) { labels.add("(none)"); }
            System.out.println("CARDLOOK " + kind + " seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
                + (sa == null || sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + out + (same ? " (= rule)" : " (rule " + rule + ")")
                + (later ? " [exiled cards I may play later counted as in hand]" : "") + " | " + list(labels, v, null));
            return same ? null : out;
        } catch (RuntimeException e) { return null; }
    }

    // ==== [FEAT6 11-27] -Dftab.fix.cardlook2=1 (with ftab.fix.cardlook): (a) each candidate is valued after the WHOLE effect resolved
    // (the chosen card is remembered when the effect remembers what it moved, then the rest of the effect's chain resolves:
    // payoffs that follow the choice are seen); (b) a candidate that takes one of my commanders off the battlefield loses
    // ftab.fix.cardlook2.cmd (0.10) of value per commander (tax and tempo; the value model counts the command zone as nearly free);
    // (c) the rule's answer is kept when the chosen cards are better by at most ftab.fix.cardlook2.tie (0.01) per card. Tag CARDLOOK2.
    static final boolean CL2 = BotConfig.CURRENT.fixCardlook2();
    static final double CL2_CMD = Double.parseDouble(System.getProperty("ftab.fix.cardlook2.cmd", "0.10"));
    static final double CL2_TIE = Double.parseDouble(System.getProperty("ftab.fix.cardlook2.tie", "0.01"));
    /** 0 choices where a candidate takes my commander off the battlefield, 1 choices that differ from the rule */
    static final java.util.concurrent.atomic.AtomicLongArray CL2_CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (CL2) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("CARDLOOK2 commander_choices=" + CL2_CNT.get(0) + " changed_vs_rule=" + CL2_CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    // [FEAT8 11-27] -Dftab.fix.cardlook2.scan=1 (with ftab.fix.cardlook2): Player.getCommanders() is empty in these games (the
    // commanders are flagged per card), so cmdOnBf was always 0 and the commander penalty never applied (CARDLOOK2
    // commander_choices=0 over 20 audit3 games; Kaalia sacrificed to an edict); the scan counts my battlefield cards with the
    // commander flag that I own
    static final boolean CL2_SCAN = BotConfig.CURRENT.fixCardlook2Scan();
    static int cmdOnBf(Player p) {
        int n = 0;
        if (CL2_SCAN) {
            try { for (Card c : p.getCardsIn(ZoneType.Battlefield)) { if (c.isCommander() && c.getOwner() == p) { n++; } } } catch (RuntimeException e) { /* 0 */ }
            return n;
        }
        try { for (Card c : p.getCommanders()) { if (c.isInZone(ZoneType.Battlefield) && c.getController() == p) { n++; } } } catch (RuntimeException e) { /* 0 */ }
        return n;
    }
    static void remember(SpellAbility sa, Card c) {
        if (sa == null || sa.getHostCard() == null) { return; }
        for (String k : new String[]{"RememberChanged", "RememberChosen", "RememberSacrificed", "RememberDiscarded", "RememberMoved", "RememberLKI"}) {
            if (sa.hasParam(k)) { sa.getHostCard().addRemembered(c); return; }
        }
    }
    /** the rest of the effect's chain after the choice */
    static void rest(Game g, SpellAbility sa) {
        if (sa == null || sa.getSubAbility() == null) { return; }
        AbilityUtils.resolve(sa.getSubAbility());
        g.getAction().checkStateEffects(true);
    }
    static List<Object> withNone(List<Card> cand) { final List<Object> l = new ArrayList<>(cand); l.add("(none)"); return l; }
    // ==== end ftab.fix.cardlook2 ====

    // ==== [FEAT9 11-27] -Dftab.fix.opttake=1 (with ftab.fix.cardlook): FREE OPTIONAL CHOICES. audit4 class 2c: 12 "you may put X into
    // your hand / onto the battlefield" declined because "(none)" out-valued the free card by 0.001-0.07 in the one-step value; the
    // rule (take it) was right every time. For an optional choice that costs nothing (not a sacrifice / discard; every candidate
    // in a library / graveyard / exile / command zone; destination my hand or the battlefield, or exile with a play permission)
    // the rule decides take / decline and the look-ahead only picks which card. Tag OPTTAKE; shutdown line OPTTAKE.
    static final boolean OPTTAKE = BotConfig.CURRENT.fixOpttake();
    /** 0 "(none)" overruled (the card is taken), 1 rule declined (look-ahead skipped) */
    static final java.util.concurrent.atomic.AtomicLongArray OPT_CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (OPTTAKE) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("OPTTAKE none_overruled=" + OPT_CNT.get(0) + " rule_declined=" + OPT_CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static boolean free(String kind, List<Card> cand, ZoneType dest, boolean later) {
        if ("SACRIFICE".equals(kind) || "DISCARD".equals(kind) || dest == null) { return false; }
        if (!(dest == ZoneType.Hand || dest == ZoneType.Battlefield || (dest == ZoneType.Exile && later))) { return false; }
        for (Card c : cand) {
            final ZoneType z = c.getZone() == null ? null : c.getZone().getZoneType();
            if (z != ZoneType.Library && z != ZoneType.Graveyard && z != ZoneType.Exile && z != ZoneType.Command) { return false; }
        }
        return true;
    }
    // ==== end ftab.fix.opttake ====

    // ------------------------------------------------------------------ (c) modes
    static List<AbilitySub> modes(Player ai, SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat, List<AbilitySub> rule) {
        if (!MODES || sa == null || possible == null || possible.size() < 2 || possible.size() > 5) { return null; }
        try {
            for (AbilitySub m : possible) { if ((m.usesTargeting() && !(MODES2 && tgtMode(m))) || m.getApi() == null) { return null; } }   // [FEAT6] modelook2
            final Cx x = cx(ai);
            if (x == null) { return null; }
            x.pending = sa.getRootAbility();
            if (MODES2) { for (AbilitySub m : possible) { if (m.usesTargeting()) { return modes2(x, ai, sa, possible, min, num, rule); } } }
            final List<List<AbilitySub>> subs = new ArrayList<>();
            final int n = possible.size();
            for (int mask = 1; mask < (1 << n); mask++) {
                final int bc = Integer.bitCount(mask);
                if (bc < Math.max(1, min) || bc > num) { continue; }
                final List<AbilitySub> s = new ArrayList<>();
                for (int i = 0; i < n; i++) { if ((mask & (1 << i)) != 0) { s.add(possible.get(i)); } }
                subs.add(s);
            }
            if (subs.size() < 2 || subs.size() > MAXC) { return null; }
            final List<Runnable> steps = new ArrayList<>();
            for (List<AbilitySub> s : subs) {
                steps.add(() -> {
                    for (AbilitySub m : s) {
                        if (m.getActivatingPlayer() == null) { m.setActivatingPlayer(ai); }
                        AbilityUtils.resolve(m);
                        x.game.getAction().checkStateEffects(true);
                    }
                });
            }
            final double[] v = eval(x, ai, steps, null, "MODELOOK", true);
            if (v == null) { return null; }
            int b = 0;
            for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
            final int ri = rule == null ? -1 : indexOfSet(subs, rule);
            if (ri >= 0 && v[b] - v[ri] <= 1e-9) { b = ri; }
            SearchFix.CNT2.incrementAndGet(3);
            final List<Object> labels = new ArrayList<>();
            for (List<AbilitySub> s : subs) { labels.add(modeTxt(s)); }
            System.out.println("MODELOOK seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
                + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + modeTxt(subs.get(b)) + " (rule " + (rule == null ? "-" : modeTxt(rule)) + ") | " + list(labels, v, null));
            return new ArrayList<>(subs.get(b));
        } catch (RuntimeException e) { return null; }
    }

    // ==== [FEAT6 11-27] -Dftab.fix.modelook2=1 (with ftab.fix.modelook): MODES WITH A TARGET (modal triggers / spells such as
    // "put a +1/+1 counter on target creature, or gain 2 life" went to the rule, audit2 #40). A mode whose chain has one
    // single-target slot is valued at its best legal target (every candidate up to ftab.fix.tgtall.max, harmful effects aimed at
    // opponents first, TrigTgt.shortList2); subsets with at most one such mode, at most 40 one-step evaluations. The target itself
    // is then chosen as usual (trigtgt). Ties keep the rule's modes. Tag MODELOOK2. ====
    static final boolean MODES2 = BotConfig.CURRENT.fixModelook2();
    static boolean tgtMode(AbilitySub m) {
        int slots = 0;
        for (SpellAbility a = m; a != null; a = a.getSubAbility()) { if (a.usesTargeting()) { slots++; } }
        return slots == 1 && m.usesTargeting() && m.getMinTargets() <= 1 && m.getMaxTargets() == 1 && m.getTargetRestrictions() != null;
    }
    static List<AbilitySub> modes2(Cx x, Player ai, SpellAbility sa, List<AbilitySub> possible, int min, int num, List<AbilitySub> rule) {
        final List<List<AbilitySub>> subs = new ArrayList<>();
        final int n = possible.size();
        for (int mask = 1; mask < (1 << n); mask++) {
            final int bc = Integer.bitCount(mask);
            if (bc < Math.max(1, min) || bc > num) { continue; }
            final List<AbilitySub> s = new ArrayList<>();
            int tg = 0;
            for (int i = 0; i < n; i++) { if ((mask & (1 << i)) != 0) { s.add(possible.get(i)); if (possible.get(i).usesTargeting()) { tg++; } } }
            if (tg <= 1) { subs.add(s); }
        }
        if (subs.size() < 2 || subs.size() > MAXC) { return null; }
        final List<Runnable> steps = new ArrayList<>();
        final List<Integer> owner = new ArrayList<>();
        for (int k = 0; k < subs.size(); k++) {
            final List<AbilitySub> s = subs.get(k);
            AbilitySub tm = null;
            for (AbilitySub m : s) { if (m.usesTargeting()) { tm = m; } }
            final List<GameObject> cand = new ArrayList<>();
            if (tm != null) {
                if (tm.getActivatingPlayer() == null) { tm.setActivatingPlayer(ai); }
                for (GameEntity e : tm.getTargetRestrictions().getAllCandidates(tm, false)) {
                    if ((e instanceof Card || e instanceof Player) && tm.canTarget(e)) { cand.add(e); }
                }
                if (cand.isEmpty()) { continue; }   // no legal target: this subset cannot be chosen
                if (cand.size() > TrigTgt.TGTALL_MAX) { TrigTgt.shortList2(ai, tm, cand); }
            } else {
                cand.add(null);
            }
            final AbilitySub tmf = tm;
            for (GameObject t : cand) {
                owner.add(k);
                steps.add(() -> {
                    for (AbilitySub m : s) {
                        if (m.getActivatingPlayer() == null) { m.setActivatingPlayer(ai); }
                        if (m == tmf) { m.resetTargets(); m.getTargets().add(t); }
                        AbilityUtils.resolve(m);
                        x.game.getAction().checkStateEffects(true);
                    }
                });
            }
        }
        if (steps.size() < 2 || steps.size() > 40) { return null; }
        final double[] sv = eval(x, ai, steps, null, "MODELOOK2", true);
        for (AbilitySub m : possible) { if (m.usesTargeting()) { try { m.resetTargets(); } catch (RuntimeException e) { /* none */ } } }
        if (sv == null) { return null; }
        final double[] v = new double[subs.size()];
        java.util.Arrays.fill(v, Double.NEGATIVE_INFINITY);
        for (int i = 0; i < sv.length; i++) { v[owner.get(i)] = Math.max(v[owner.get(i)], sv[i]); }
        int b = 0;
        for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
        if (v[b] == Double.NEGATIVE_INFINITY) { return null; }
        final int ri = rule == null ? -1 : indexOfSet(subs, rule);
        if (ri >= 0 && v[b] - v[ri] <= 1e-9) { b = ri; }
        SearchFix.CNT2.incrementAndGet(3);
        final List<Object> labels = new ArrayList<>();
        for (List<AbilitySub> s : subs) { labels.add(modeTxt(s)); }
        System.out.println("MODELOOK2 seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " "
            + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + modeTxt(subs.get(b)) + " (rule " + (rule == null ? "-" : modeTxt(rule)) + ") | " + list(labels, v, null));
        return new ArrayList<>(subs.get(b));
    }
    // ==== end ftab.fix.modelook2 ====

    static int indexOfSet(List<List<AbilitySub>> subs, List<AbilitySub> r) {
        for (int i = 0; i < subs.size(); i++) {
            if (subs.get(i).size() == r.size() && subs.get(i).containsAll(r)) { return i; }
        }
        return -1;
    }

    static String modeTxt(List<AbilitySub> s) {
        final StringBuilder sb = new StringBuilder("[");
        for (AbilitySub m : s) {
            String d = m.getDescription() == null ? String.valueOf(m.getApi()) : m.getDescription();
            if (d.length() > 40) { d = d.substring(0, 40); }
            sb.append(sb.length() == 1 ? "" : " + ").append(d.replace('\n', ' ').replace('\r', ' '));
        }
        return sb.append(']').toString();
    }
}

/**
 * [FEAT2 11-27] -Dftab.fix.trigtgt=1 TARGETS OF TRIGGERS AND NON-SEARCHED CASTS (off by default). Where the simple rules
 * (RlController.safeTargets) would pick the target of a real (not searched) bot play with exactly one target slot in its chain
 * and multiple legal candidates, Look1 scores each target through resolution or combat. The best candidate is taken.
 * On any failure (no value model, an error, a failed restore) the rule answers. General
 * mechanics only, no card rules. Log tag TRIGTGT, SEARCHFIX fix_trigtgt.
 */
final class TrigTgt {
    private TrigTgt() { }
    static final boolean ON = BotConfig.CURRENT.fixTrigtgt();
    static final int MAX = 6;

    /** the targets set on sa (true / false = valid) or null: the rule answers */
    static Boolean choose(Player ai, SpellAbility sa, TargetRestrictions tr) {
        try {
            final Look1.Cx x = Look1.cx(ai);
            if (x == null) { return null; }
            final Game game = x.game;
            if (tr == null || tr.isRandomTarget()) { return null; }
            SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            x.pending = root;
            if (sa.isDividedAsYouChoose()) { return divided(ai, sa, tr, root, x); }   // [FEAT3]
            final int minT = sa.getMinTargets(), maxT = sa.getMaxTargets();
            if ((minT != 1 && minT != 0) || maxT != 1) { return null; }
            int slots = 0;
            for (SpellAbility a = root; a != null; a = a.getSubAbility()) { if (a.usesTargeting()) { slots++; } }
            if (slots > 1 && Look1.TRIGMORE) { return Look1.multiSlot(ai, sa, tr); }   // [FEAT4] ftab.fix.trigmore
            if (slots != 1) { return null; }
            final SpellAbility toResolve = root instanceof WrappedAbility ? ((WrappedAbility) root).getWrappedAbility() : root;
            final List<GameObject> cand = new ArrayList<>();
            for (GameEntity e : tr.getAllCandidates(sa, false)) {   // [FEAT3] (the boolean is onlyNonCard: true listed players only)
                if (!(e instanceof Card) && !(e instanceof Player)) { return null; }
                if (sa.canTarget(e)) { cand.add(e); }
            }
            final int lim = game.getCardsIn(ZoneType.Battlefield).size() >= 30 ? Math.min(TGTALL_MAX, 6) : TGTALL_MAX;
            if (TGTALL) { if (cand.size() > lim) { shortList2(ai, sa, cand, lim); } }   // [FEAT6] ftab.fix.tgtall
            else if (cand.size() > MAX) { shortList(ai, cand); }   // [FEAT3] both sides kept: the best cards of mine and of the opponents
            if (cand.size() < 2 || cand.size() > cap() + 2) { return null; }
            final boolean[] inert = Look1.TRIGMORE || TgtInert.ON ? new boolean[cand.size()] : null;
            Look1.Horizon horizon = Look1.Horizon.RESOLUTION;
            if (Look1.affectsBoard(cand) && Look1.combatWindow(game, cand.size())) {
                horizon = Look1.Horizon.COMBAT;
            } else if (sa.isEquip() && DeltaRanker.ACTIVE != null && game.getPhaseHandler().getPlayerTurn() == ai
                    && game.getPhaseHandler().is(PhaseType.MAIN1)) {
                horizon = Look1.Horizon.EQUIP_ESTIMATE;
            }
            final List<Runnable> steps = new ArrayList<>();
            for (GameObject c : cand) {
                steps.add(() -> {
                    sa.resetTargets();
                    sa.getTargets().add(c);
                    AbilityUtils.resolve(toResolve);
                });
            }
            final double[] v = Look1.eval0(x, ai, steps, inert, horizon);
            sa.resetTargets();
            if (v == null) { return null; }
            int b = 0;
            for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
            if (Look1.TRIGMORE) {   // [FEAT4] team classes: harm -> opponents, help -> my team, no-effect last (margin ftab.fix.team.margin)
                final int t = Look1.teamPick(ai, sa, cand, v, inert);
                if (t != b) {
                    SearchFix.CNT2.incrementAndGet(4);
                    System.out.println("TRIGMORE team seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn() + " "
                        + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " " + name(cand.get(b)) + " -> " + name(cand.get(t)) + " | " + Look1.list(cand, v, inert));
                    b = t;
                }
            } else {   // values that cannot tell the candidates apart: never the first listed (often me / my team mate) - the side the effect is meant for
                // the team margin only for an effect whose side is known (harm: damage, destroy, a Curse ...; help: pump with numbers,
                // protection, regenerate ...); an unknown effect (Access Tunnel's "can't be blocked" is an Effect) only on exact ties
                int side3 = Pod.UNKNOWN;
                try {
                    side3 = sa.getApi() == ApiType.Attach && sa.getHostCard() != null && sa.getHostCard().getType().hasSubtype("Curse") ? Pod.HARM : Pod.cls(sa);
                    if (side3 == Pod.UNKNOWN && sa.getHostCard() != null && sa.getHostCard().isAura()) {
                        side3 = OurAi.helpful(sa) ? Pod.HELP : Pod.HARM;
                    }
                } catch (RuntimeException e) { /* unknown */ }
                final int t = Look1.teamPick(ai, sa, cand, v, null, side3 == Pod.UNKNOWN || (Tab.isLibraryRevealTargetSpell(sa) && !RlController.removalZone(sa)) ? Look1.TIE_M : Look1.TEAM_M,
                    side3 == Pod.HARM ? Boolean.TRUE : side3 == Pod.HELP ? Boolean.FALSE : null);
                if (t != b) {
                    System.out.println("TEAMTIE seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn() + " "
                        + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " " + name(cand.get(b)) + " -> " + name(cand.get(t)));
                    b = t;
                }
                // For helpful Auras (e.g. Fertile Ground, Dawn's Reflection, Unflinching Courage), prefer my OWN permanent
                // over my teammate's permanent within TEAM_M so I get my own color fixing / untap synergy / triggers.
                if (side3 == Pod.HELP && sa.getHostCard() != null && sa.getHostCard().isAura() && cand.get(b) instanceof Card) {
                    final Card cur = (Card) cand.get(b);
                    if (cur.getController() != ai && !ai.isOpponentOf(cur.getController())) {
                        int ownBest = -1;
                        for (int i = 0; i < cand.size(); i++) {
                            if (cand.get(i) instanceof Card && ((Card) cand.get(i)).getController() == ai
                                    && v[i] >= v[b] - Look1.TEAM_M && (ownBest < 0 || v[i] > v[ownBest])) {
                                ownBest = i;
                            }
                        }
                        if (ownBest >= 0) {
                            System.out.println("OWN_AURA seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn() + " "
                                + sa.getHostCard().getName() + " " + name(cand.get(b)) + " -> " + name(cand.get(ownBest)));
                            b = ownBest;
                        }
                    }
                }
            }
            if (TgtInert.ON) {
                b = TgtInert.preferObservedEffect(ai, cand, v, inert, b);
            }
            if (TgtInert.ON && TgtInert.why(ai, sa, cand.get(b)) != null) {   // [FEAT10] ftab.fix.tgtinert: the best target that does something
                final int g = TgtInert.alternative(ai, sa, cand, v, b);
                if (g >= 0) {
                    TgtInert.CNT.incrementAndGet(1);
                    System.out.println("TGTINERT seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn() + " "
                        + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " " + name(cand.get(b)) + " (" + TgtInert.why(ai, sa, cand.get(b)) + ") -> " + name(cand.get(g)));
                    b = g;
                }
            }
            if (RlController.isSpellImprintOrCopy(sa)) {
                // One-step resolution only exiles/imprints the spell without casting it, so scores tie:
                // rank candidates by general proactive repeatable spell value (removal > draw/tutor > reactive).
                int bestS = Integer.MIN_VALUE, bestIdx = b;
                for (int i = 0; i < cand.size(); i++) {
                    if (v[i] >= v[b] - 0.02 && cand.get(i) instanceof Card) {
                        final int ps = RlController.proactiveSpellScore((Card) cand.get(i));
                        if (ps > bestS) { bestS = ps; bestIdx = i; }
                    }
                }
                b = bestIdx;
            } else if (LookTie.ON) {   // [FEAT8] ftab.fix.looktie: tied candidates - the searched line's own target if tied, else the rule
                final int t = LookTie.pick(ai, sa, cand, v, b, "TRIGTGT");
                if (t < 0) { return null; }
                b = t;
            }
            sa.getTargets().add(cand.get(b));
            if (!sa.isTargetNumberValid()) { sa.resetTargets(); return null; }
            SearchFix.CNT.incrementAndGet(3);
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < v.length; i++) { sb.append(i == 0 ? "" : ", ").append(name(cand.get(i))).append(String.format(Locale.ROOT, "=%.3f", v[i])); }
            System.out.println("TRIGTGT seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn()
                + " " + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + name(cand.get(b)) + " | " + sb);
            return Boolean.TRUE;
        } catch (RuntimeException e) {
            try { sa.resetTargets(); } catch (RuntimeException e2) { /* none */ }
            return null;
        }
    }

    static String name(GameObject o) { return o instanceof Card ? ((Card) o).getName() + "#" + ((Card) o).getId() : o instanceof Player ? ((Player) o).getName() : String.valueOf(o); }

    // ==== [FEAT6 11-27] -Dftab.fix.tgtall=1 EVERY LEGAL TARGET: the one-step target comparison lists every legal candidate up to
    // ftab.fix.tgtall.max (12, was 6 + players); above it the list keeps the side the effect is aimed at first (harmful,
    // OurAi.helpful false: every opposing player / creature / planeswalker, then other opposing cards; helpful: my team's) and
    // at least 2 of the other side. Teammates count as my side (the old short list put them with the opponents). Tag TGTALL.
    static final boolean TGTALL = BotConfig.CURRENT.fixTgtall();
    static final int TGTALL_MAX = Integer.getInteger("ftab.fix.tgtall.max", 12);
    static int cap() { return TGTALL ? TGTALL_MAX : MAX; }
    static void shortList2(Player ai, SpellAbility sa, List<GameObject> cand) {
        shortList2(ai, sa, cand, TGTALL_MAX);
    }
    static void shortList2(Player ai, SpellAbility sa, List<GameObject> cand, int maxLim) {
        boolean harm = true;
        try { harm = !OurAi.helpful(sa); } catch (RuntimeException e) { /* harmful */ }
        final List<GameObject> opp = new ArrayList<>(), mine = new ArrayList<>();
        for (GameObject o : cand) {
            final Player p = o instanceof Player ? (Player) o : o instanceof Card ? ((Card) o).getController() : null;
            (p != null && ai.isOpponentOf(p) ? opp : mine).add(o);
        }
        final List<GameObject> first = rank(harm ? opp : mine), second = rank(harm ? mine : opp);
        final int n0 = cand.size();
        final int reserve = Math.min(2, second.size());
        cand.clear();
        for (GameObject o : first) { if (cand.size() < maxLim - reserve) { cand.add(o); } }
        for (GameObject o : second) { if (cand.size() < maxLim) { cand.add(o); } }
        for (GameObject o : first) { if (cand.size() < maxLim && !cand.contains(o)) { cand.add(o); } }
        System.out.println("TGTALL " + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " " + (harm ? "harmful" : "helpful") + ": " + cand.size() + " of " + n0 + " listed");
    }
    /** players, then creatures / planeswalkers best first, then the other cards best first */
    static List<GameObject> rank(List<GameObject> side) {
        final List<GameObject> out = new ArrayList<>();
        final List<Card> cr = new ArrayList<>(), rest = new ArrayList<>();
        for (GameObject o : side) {
            if (o instanceof Player) { out.add(o); }
            else if (((Card) o).isCreature() || ((Card) o).isPlaneswalker()) { cr.add((Card) o); }
            else { rest.add((Card) o); }
        }
        for (List<Card> l : java.util.Arrays.asList(cr, rest)) {
            while (!l.isEmpty()) {
                Card b = null;
                try { b = forge.ai.ComputerUtilCard.getBestAI(l); } catch (RuntimeException e) { /* first */ }
                if (b == null) { b = l.get(0); }
                l.remove(b);
                out.add(b);
            }
        }
        return out;
    }
    // ==== end ftab.fix.tgtall ====
    // ==== [FEAT3 11-27] ftab.fix.trigtgt extensions: many candidates, divided damage ====
    /** more than MAX candidates: the players, plus the 3 best cards I control and the 3 best cards of others (both directions
     *  of a pump / damage stay in the choice) */
    static void shortList(Player ai, List<GameObject> cand) {
        final List<Card> mine = new ArrayList<>(), other = new ArrayList<>();
        final List<GameObject> keep = new ArrayList<>();
        for (GameObject o : cand) {
            if (o instanceof Player) { keep.add(o); }
            else if (((Card) o).getController() == ai) { mine.add((Card) o); }
            else { other.add((Card) o); }
        }
        for (List<Card> side : java.util.Arrays.asList(mine, other)) {
            for (int k = 0; k < 3 && !side.isEmpty(); k++) {
                final Card b = forge.ai.ComputerUtilCard.getBestAI(side);
                if (b == null) { break; }
                side.remove(b);
                keep.add(b);
            }
        }
        cand.clear();
        cand.addAll(keep);
    }

    static int need(Card c) {
        if (c.isCreature()) { return c.hasKeyword(forge.game.keyword.Keyword.INDESTRUCTIBLE) ? Integer.MAX_VALUE : Math.max(1, c.getLethalDamage()); }
        if (c.isPlaneswalker()) { return Math.max(1, c.getCurrentLoyalty()); }
        return Integer.MAX_VALUE;
    }

    static int total(SpellAbility sa) {
        Integer tot = sa.getDividedValue();
        if (tot == null) {
            try { tot = AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("DividedAsYouChoose"), sa); } catch (RuntimeException e) { tot = 0; }
        }
        return tot == null ? 0 : tot;
    }

    /** KILL THE MOST: opponents' creatures / planeswalkers that can die, the cheapest to kill first (ties: the better card), each
     *  given exactly what kills it while the amount lasts; the rest goes onto the best of them. null when nothing can be killed */
    static Map<GameObject, Integer> killMost(Player ai, SpellAbility sa, List<GameEntity> legal, int tot) {
        final List<Card> k = new ArrayList<>();
        for (GameEntity e : legal) {
            if (e instanceof Card && ai.isOpponentOf(((Card) e).getController()) && need((Card) e) <= tot) { k.add((Card) e); }
        }
        k.sort((a, b) -> need(a) != need(b) ? Integer.compare(need(a), need(b))
            : Integer.compare(forge.ai.ComputerUtilCard.evaluateCreature(b), forge.ai.ComputerUtilCard.evaluateCreature(a)));
        final Map<GameObject, Integer> out = new LinkedHashMap<>();
        int left = tot, maxT = Math.max(1, sa.getMaxTargets());
        Card best = null;
        for (Card c : k) {
            if (out.size() >= maxT || need(c) > left) { continue; }
            out.put(c, need(c));
            left -= need(c);
            if (best == null || forge.ai.ComputerUtilCard.evaluateCreature(c) > forge.ai.ComputerUtilCard.evaluateCreature(best)) { best = c; }
        }
        if (out.isEmpty()) { return null; }
        if (left > 0) { out.put(best, out.get(best) + left); }
        return out;
    }

    static int kills(Map<GameObject, Integer> a) {
        int n = 0;
        for (Map.Entry<GameObject, Integer> e : a.entrySet()) { if (e.getKey() instanceof Card && e.getValue() >= need((Card) e.getKey())) { n++; } }
        return n;
    }

    static boolean apply(SpellAbility sa, Map<GameObject, Integer> a) {
        sa.resetTargets();
        for (Map.Entry<GameObject, Integer> e : a.entrySet()) {
            if (!sa.canTarget(e.getKey())) { sa.resetTargets(); return false; }
            sa.getTargets().add(e.getKey());
            sa.addDividedAllocation(e.getKey(), e.getValue());
        }
        if (!sa.isTargetNumberValid()) { sa.resetTargets(); return false; }
        return true;
    }

    /** inside a search line, after Forge's AI chose the targets of a cast: a divided-damage slot that kills fewer opposing
     *  creatures / planeswalkers than KILL THE MOST is re-assigned (log DIVIDE). General mechanics only. */
    static void lineDivide(Player me, SpellAbility s) {
        try {
            final SpellAbility root = s.getRootAbility() == null ? s : s.getRootAbility();
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (!x.usesTargeting() || !x.isDividedAsYouChoose() || x.getApi() != ApiType.DealDamage || x.getTargetRestrictions() == null) { continue; }
                final int tot = total(x);
                if (tot <= 0) { continue; }
                final Map<GameObject, Integer> cur = new LinkedHashMap<>();
                for (GameObject o : x.getTargets()) { final Integer v = x.getDividedValue(o); cur.put(o, v == null ? 0 : v); }
                final Map<GameObject, Integer> km = killMost(me, x, x.getTargetRestrictions().getAllCandidates(x, false), tot);
                if (km == null || kills(km) <= kills(cur)) { continue; }
                final List<GameObject> old = new ArrayList<>(x.getTargets());
                if (!apply(x, km)) {
                    for (GameObject o : old) { x.getTargets().add(o); if (cur.get(o) != null) { x.addDividedAllocation(o, cur.get(o)); } }
                    continue;
                }
                CNT_DIV.incrementAndGet();
                if (LOG_DIV) { System.out.println("DIVIDE line " + x.getHostCard() + " kills " + kills(cur) + " -> " + kills(km) + " " + km); }
            }
        } catch (RuntimeException e) { /* keep Forge's */ }
    }
    static final java.util.concurrent.atomic.AtomicLong CNT_DIV = new java.util.concurrent.atomic.AtomicLong();
    static final boolean LOG_DIV = Boolean.getBoolean("ftab.fix.trigtgt.divlog");

    /** a real (not searched) divided choice: KILL THE MOST and "all on one" for up to 4 candidates (the best opposing cards, the
     *  opponents), each scored by the one-step evaluation; the best is set */
    static Boolean divided(Player ai, SpellAbility sa, TargetRestrictions tr, SpellAbility root, Look1.Cx x) {
        final Game game = x.game;
        if (sa.getApi() != ApiType.DealDamage) { return null; }
        final int tot = total(sa);
        if (tot <= 0) { return null; }
        final List<GameEntity> legal = new ArrayList<>();
        for (GameEntity e : tr.getAllCandidates(sa, false)) { if ((e instanceof Card || e instanceof Player) && sa.canTarget(e)) { legal.add(e); } }
        if (legal.isEmpty()) { return null; }
        final List<Map<GameObject, Integer>> as = new ArrayList<>();
        final Map<GameObject, Integer> km = killMost(ai, sa, legal, tot);
        if (km != null) { as.add(km); }
        final List<Card> oc = new ArrayList<>();
        for (GameEntity e : legal) { if (e instanceof Card && ai.isOpponentOf(((Card) e).getController())) { oc.add((Card) e); } }
        int singles = 0;
        while (!oc.isEmpty() && singles < 3) {
            final Card b = forge.ai.ComputerUtilCard.getBestAI(oc);
            if (b == null) { break; }
            oc.remove(b);
            final Map<GameObject, Integer> one = new LinkedHashMap<>(); one.put(b, tot); as.add(one); singles++;
        }
        for (GameEntity e : legal) {
            if (e instanceof Player && ai.isOpponentOf((Player) e) && as.size() < MAX) { final Map<GameObject, Integer> one = new LinkedHashMap<>(); one.put(e, tot); as.add(one); }
        }
        if (as.size() < 2) { return null; }
        final SpellAbility toResolve = root instanceof WrappedAbility ? ((WrappedAbility) root).getWrappedAbility() : root;
        final List<Runnable> steps = new ArrayList<>();
        for (Map<GameObject, Integer> a : as) {
            steps.add(() -> {
                if (!apply(sa, a)) { throw new IllegalArgumentException("Invalid damage assignment"); }
                AbilityUtils.resolve(toResolve);
            });
        }
        final double[] v = Look1.eval0(x, ai, steps, null,
                Look1.combatWindow(game, steps.size()) ? Look1.Horizon.COMBAT : Look1.Horizon.RESOLUTION);
        sa.resetTargets();
        if (v == null) { return null; }
        int b = 0;
        for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
        if (!apply(sa, as.get(b))) { return null; }
        SearchFix.CNT.incrementAndGet(3);
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) { sb.append(i == 0 ? "" : ", ").append(as.get(i)).append(String.format(Locale.ROOT, "=%.3f", v[i])); }
        System.out.println("TRIGTGT divided seat=" + game.getRegisteredPlayers().indexOf(ai) + " turn=" + game.getPhaseHandler().getTurn()
            + " " + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " -> " + as.get(b) + " | " + sb);
        return Boolean.TRUE;
    }

}

/**
 * [FEAT8 11-27] -Dftab.fix.lookcap=N ONE-STEP LOOK-AHEAD CAP (0 = off, default; tag LOOKCAP; shutdown line LOOKCAP). The one-step
 * look-aheads (CARDLOOK, MODELOOK, TRIGMORE multi-slot via Look1.eval) never run inside a simulated line (Look1.cx returns null
 * there), but they run outside the work budget: each candidate is a full GameMemento capture + restore of the live game plus a
 * value-model read. audit3 game 1004: 179 CARDLOOK lines, 175 of them the same emerge sacrifice question (Elder Deep-Fiend,
 * still in hand, asked while the seat's options were listed: a cost probe, not a decision), 9-21 per turn on a 37-51 permanent
 * board. Now: (1) a sacrifice asked for a spell still in my hand gets the rule; (2) the same card question in the same priority
 * window (seat, turn, phase, stack size) reuses the first answer; (3) at most N look-aheads per window, then the rule.
 */
final class LookCap {
    private LookCap() { }
    static final int N = BotConfig.CURRENT.fixLookcap();
    static final boolean ON = N > 0;
    static final List<Card> RULE = new ArrayList<>();
    /** 0 look-aheads run, 1 capped (rule), 2 memo hits, 3 cost probes (rule), 4 ms in look-aheads */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(5);
    private static final java.util.Map<String, int[]> WIN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, List<Integer>> MEMO = new java.util.concurrent.ConcurrentHashMap<>();
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("LOOKCAP cap=" + N + " run=" + CNT.get(0) + " capped=" + CNT.get(1) + " memo_hits=" + CNT.get(2)
                + " cost_probes=" + CNT.get(3) + " ms=" + CNT.get(4)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static String window(Game g, Player me) {
        final PhaseHandler ph = g.getPhaseHandler();
        return g.getId() + ":" + me.getId() + ":" + ph.getTurn() + ":" + ph.getPhase() + ":" + g.getStack().size();
    }
    static boolean take(Game g, Player me, int steps) {
        final String w = window(g, me);
        if (WIN.size() > 512) { WIN.clear(); }
        final int[] c = WIN.computeIfAbsent(w, k -> new int[1]);
        if (c[0] >= N) {
            CNT.incrementAndGet(1);
            System.out.println("LOOKCAP capped seat=" + g.getRegisteredPlayers().indexOf(me) + " turn=" + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase() + " (" + steps + " candidates; the rule answers)");
            return false;
        }
        c[0]++;
        CNT.incrementAndGet(0);
        return true;
    }
    static void ms(long ns) { CNT.addAndGet(4, ns / 1_000_000L); }
    static String key(Player ai, SpellAbility sa, String kind, List<Card> cand, int min, int max) {
        final List<Integer> ids = new ArrayList<>();
        for (Card c : cand) { ids.add(c.getId()); }
        java.util.Collections.sort(ids);
        return window(ai.getGame(), ai) + "|" + kind + "|" + (sa == null || sa.getHostCard() == null ? -1 : sa.getHostCard().getId()) + "|" + ids + "|" + min + "|" + max;
    }
    /** the remembered answer (RULE = the rule answered), or null */
    static List<Card> memo(String k, List<Card> cand) {
        final List<Integer> ids = MEMO.get(k);
        if (ids == null) { return null; }
        CNT.incrementAndGet(2);
        if (ids.size() == 1 && ids.get(0) == Integer.MIN_VALUE) { return RULE; }
        final List<Card> out = new ArrayList<>();
        for (int id : ids) { for (Card c : cand) { if (c.getId() == id) { out.add(c); } } }
        return out.size() == ids.size() ? out : null;
    }
    static void put(String k, List<Card> res) {
        if (MEMO.size() > 256) { MEMO.clear(); }
        final List<Integer> ids = new ArrayList<>();
        if (res == null) { ids.add(Integer.MIN_VALUE); }
        else { for (Card c : res) { ids.add(c.getId()); } }
        MEMO.put(k, ids);
    }
}

/**
 * [FEAT8 11-27] -Dftab.fix.looktie=1 TIED ONE-STEP TARGETS (off by default; tag LOOKTIE; shutdown line LOOKTIE). When the
 * one-step target comparison (TRIGTGT, TRIGMORE multi-slot) finds two or more candidates within ftab.fix.looktie.eps (0.002) of
 * the best, the values cannot tell them apart (an effect that only matters in combat - double strike, unblockable - gives every
 * candidate the same value) and the first listed used to win (an opponent's / team mate's creature, 4 audit3 misplays). Now the
 * searched line's own target is taken when it is among the tied ones (the SRCHTGT compare hand-off), otherwise the simple rule
 * answers (as ftab.fix.cardlook2 keeps the rule on ties).
 */
final class LookTie {
    private LookTie() { }
    static final boolean ON = BotConfig.CURRENT.fixLooktie();
    static final double EPS = Double.parseDouble(System.getProperty("ftab.fix.looktie.eps", "0.002"));
    static final boolean RULE_ONLY = BotConfig.CURRENT.fixLooktieRule();   // [FEAT9] ties -> the rule only
    /** {host id, target} the searched line used (SearchFix.applyPending's compare hand-off), consumed by the next pick */
    static final ThreadLocal<Object[]> LINE = new ThreadLocal<>();
    /** 0 tied lists, 1 line target taken, 2 rule answered */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("LOOKTIE tied=" + CNT.get(0) + " line_target=" + CNT.get(1) + " rule=" + CNT.get(2)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    /** the candidate to take (b if no tie), or -1: the rule answers */
    static int pick(Player ai, SpellAbility sa, List<GameObject> cand, double[] v, int b, String tag) {
        final Object[] line = LINE.get();
        LINE.remove();
        double top = Double.NEGATIVE_INFINITY;
        for (double x : v) { top = Math.max(top, x); }
        final List<Integer> tied = new ArrayList<>();
        for (int i = 0; i < v.length; i++) { if (top - v[i] <= EPS) { tied.add(i); } }
        if (tied.size() < 2 || !tied.contains(b)) { return b; }
        CNT.incrementAndGet(0);
        int lt = -1;
        // [FEAT9 11-27] ftab.fix.looktie.rule=1: no "line's target" branch (wrong 3 of 3 times in audit4): every tie goes to the rule
        if (!RULE_ONLY && line != null && sa.getHostCard() != null && line[0] instanceof Integer && (Integer) line[0] == sa.getHostCard().getId()) {
            for (int i : tied) {
                final GameObject o = cand.get(i), w = (GameObject) line[1];
                if ((o instanceof Card && w instanceof Card && ((Card) o).getId() == ((Card) w).getId())
                    || (o instanceof Player && w instanceof Player && ((Player) o).getId() == ((Player) w).getId())) { lt = i; }
            }
        }
        CNT.incrementAndGet(lt >= 0 ? 1 : 2);
        System.out.println("LOOKTIE " + tag + " seat=" + ai.getGame().getRegisteredPlayers().indexOf(ai) + " turn=" + ai.getGame().getPhaseHandler().getTurn() + " "
            + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + ": " + tied.size() + " of " + v.length + " tied at " + String.format(Locale.ROOT, "%.3f", top)
            + " -> " + (lt >= 0 ? "the line's target " + TrigTgt.name(cand.get(lt)) : RULE_ONLY && line != null ? "the rule (looktie.rule)" : "the rule"));
        return lt;
    }
}

// ==== [FEAT10 11-27] ftab.fix.optfree: FREE OPTIONAL CHOICES (audit5 class 2d, 18 misplays). The simple rule answered "you may"
// card choices with "no" whenever OurAi.helpful() did not know the effect (Dig, ChooseCard): Satyr Wayfinder / Grisly Salvage
// (a land / creature to hand), Durnan (a creature exiled to cast later), and Orzhov Advokist's counters; ftab.fix.opttake then
// kept that decline. (a) A choice that is obviously free and a gain - optional, every candidate leaves a library / graveyard /
// exile / command zone for my hand (a card I own) / the battlefield / exile with a play permission, and nothing in the effect's
// chain costs me (no unless-cost, life loss, sacrifice, discard, damage, destruction) - is taken by the rule (best card), so
// OPTTAKE keeps "take" and the one-step look-ahead only picks which card. (b) An optional "choose a card" (ChooseCard) whose
// result is decided by the rest of the effect (counters on it, a restriction on its controller ...) is not obviously free: the
// one-step look-ahead values BOTH answers (each card chosen + the rest of the chain; nothing chosen + the rest) instead of the
// rule's blanket "no". Tag OPTFREE; shutdown line OPTFREE.
final class OptFree {
    private OptFree() { }
    static final boolean ON = BotConfig.CURRENT.fixOptfree();
    /** 0 rule declines turned into a take (a), 1 ChooseCard choices valued both ways (b), 2 of those: a card taken */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("OPTFREE rule_take=" + CNT.get(0) + " choose_looked=" + CNT.get(1) + " choose_taken=" + CNT.get(2)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }

    /** (a) the choice is optional, free and a gain for me (see above) */
    static boolean obvious(Player me, SpellAbility sa, Iterable<? extends GameEntity> options, ZoneType dest) {
        if (!ON || sa == null || dest == null || options == null) { return false; }
        try {
            final List<Card> l = new ArrayList<>();
            for (GameEntity e : options) { if (!(e instanceof Card)) { return false; } l.add((Card) e); }
            if (l.isEmpty()) { return false; }
            final boolean fromLib = l.get(0).isInZone(ZoneType.Library);
            final boolean later = dest == ZoneType.Exile && fromLib && Look1.playLater(sa, null);
            if (!Look1.free("CHOOSE", l, dest, later)) { return false; }
            for (Card c : l) { if (dest == ZoneType.Hand && c.getOwner() != me) { return false; } }
            final SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (x.hasParam("UnlessCost")) { return false; }
                if (x.getApi() == null) { continue; }
                switch (x.getApi()) {
                    case LoseLife: case Sacrifice: case SacrificeAll: case Discard: case DealDamage: case DamageAll:
                    case Destroy: case DestroyAll: case Poison:
                        return false;
                    default: break;
                }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    /** (a) the rule's answer for an obviously free choice: the best card(s), or null (the rule's own answer stands) */
    static <T extends GameEntity> List<T> take(OurAi ctl, SpellAbility sa, Iterable<T> options, int min, int max, ZoneType dest, List<T> rule) {
        if (!ON || max < 1 || min > 0 || (rule != null && !rule.isEmpty()) || !obvious(ctl.getPlayer(), sa, options, dest)) { return null; }
        final List<T> r = ctl.pickEntities(options, 1, max, sa, true);
        if (r == null || r.isEmpty()) { return null; }
        CNT.incrementAndGet(0);
        try {
            final Game g = ctl.getPlayer().getGame();
            if (!Lines.active(g) && !g.isSimulationCopy() && !FullSeat.searching) {
                System.out.println("OPTFREE take seat=" + g.getRegisteredPlayers().indexOf(ctl.getPlayer()) + " turn=" + g.getPhaseHandler().getTurn() + " "
                    + (sa.getHostCard() == null ? "?" : sa.getHostCard().getName()) + " dest=" + dest + " -> " + r);
            }
        } catch (RuntimeException e) { /* log only */ }
        return r;
    }

    /** (b) an optional ChooseCard choice without a destination: the look-ahead values each card and "nothing" with the rest of the chain */
    static boolean chosenCard(SpellAbility sa, String kind, int min) {
        return ON && sa != null && min == 0 && "CHOOSE_CARDS".equals(kind) && sa.getApi() == ApiType.ChooseCard && sa.getHostCard() != null;
    }
    static void setChosen(SpellAbility sa, Card c) {
        final CardCollection cc = new CardCollection();
        if (c != null) { cc.add(c); }
        sa.getHostCard().setChosenCards(cc);
    }
}

// ==== end ftab.fix.noopeot ====

// ==== [FEAT10 11-27] ftab.fix.tgtinert: DO-NOTHING TARGETS RANKED LAST (audit5 #20 Drowner of Hope's "tap target creature"
// aimed by the rule at an already tapped creature; #53 a second Phyrexian Reclamation aimed by the one-step look-ahead at the
// card the first one, still on the stack, already returns - it fizzled). A target on which the effect provably does nothing is
// used only when no other legal target is left: "tap" on a tapped permanent, "untap" on an untapped one, a keyword-only pump /
// grant on a creature that already has every one of those keywords, and a card that a pending stack item of my side already
// targets with the same kind of effect (same ability type and destination). Used by the simple rule's target pick and by the
// one-step target comparison (TRIGTGT). Tag TGTINERT; shutdown line TGTINERT.
final class TgtInert {
    private TgtInert() { }
    static final boolean ON = BotConfig.CURRENT.fixTgtinert();
    /** 0 rule picks with do-nothing targets set aside, 1 one-step picks moved off a do-nothing target */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("TGTINERT rule=" + CNT.get(0) + " lookahead=" + CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    // A legal target can still fail a condition at resolution. When scores
    // are close, prefer a visible result on the same team. An unchanged
    // fingerprint alone cannot rule out a delayed or hidden benefit.
    static int preferObservedEffect(Player ai, List<GameObject> candidates, double[] scores, boolean[] unchanged, int chosen) {
        if (!unchanged[chosen]) { return chosen; }
        final Player initial = Pod.sideOf(candidates.get(chosen));
        if (initial == null) { return chosen; }
        int best = -1;
        for (int i = 0; i < candidates.size(); i++) {
            if (unchanged[i] || scores[chosen] - scores[i] > Look1.TEAM_M) { continue; }
            final Player side = Pod.sideOf(candidates.get(i));
            if (side == null || ai.isOpponentOf(side) != ai.isOpponentOf(initial)) { continue; }
            if (best < 0 || scores[i] > scores[best]) { best = i; }
        }
        return best < 0 ? chosen : best;
    }

    /** A no-op on the intended side is preferable to helping the opponent or hurting a teammate. */
    static int alternative(Player ai, SpellAbility sa, List<GameObject> candidates, double[] scores, int chosen) {
        final int side = Pod.api(sa);
        final boolean preserveSide = side != Pod.UNKNOWN && Pod.targetOk(ai, side, candidates.get(chosen));
        int best = -1;
        for (int i = 0; i < candidates.size(); i++) {
            final GameObject target = candidates.get(i);
            if (preserveSide && !Pod.targetOk(ai, side, target)) { continue; }
            if (why(ai, sa, target) == null && (best < 0 || scores[i] > scores[best])) { best = i; }
        }
        return best;
    }

    // Charge counters have no intrinsic effect. Look for a cost, count or threshold
    // that reads them, ignoring the placement instruction itself.
    static boolean usesCharge(Card card) {
        for (String value : card.getSVars().values()) {
            if (value.contains("CHARGE")) { return true; }
        }
        for (var trait : card.getCurrentState().getTraits()) {
            for (var param : trait.getMapParams().entrySet()) {
                if ("CounterType".equals(param.getKey()) && trait instanceof SpellAbility ability
                        && ability.getApi() == ApiType.PutCounter) { continue; }
                if (param.getValue().contains("CHARGE")) { return true; }
            }
        }
        return false;
    }

    static boolean placesCharge(SpellAbility sa) {
        return sa.getApi() == ApiType.PutCounter && sa.usesTargeting() && sa.getSubAbility() == null
                && "CHARGE".equals(sa.getParam("CounterType"));
    }

    static boolean unusedCharge(Player ai, SpellAbility sa) {
        if (!placesCharge(sa) || !sa.isActivatedAbility() || !Tab.stackSafeForDefer(ai.getGame(), ai, sa)) { return false; }
        for (Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (ai.isOpponentOf(c.getController())) { continue; }
            if (sa.canTarget(c) && usesCharge(c)) { return false; }
            // Other permanents may spend arbitrary counters or reward placing them.
            for (SpellAbility ability : c.getSpellAbilities()) {
                if (ability.getParamOrDefault("Cost", "").contains("RemoveAnyCounter")) { return false; }
            }
            for (var trigger : c.getTriggers()) {
                if (trigger.getParamOrDefault("Mode", "").startsWith("CounterAdded")) { return false; }
            }
        }
        return true;
    }

    static String why(Player ai, SpellAbility sa, GameObject t) {
        if (!ON || sa == null || !(t instanceof Card)) { return null; }
        try {
            final Card c = (Card) t;
            final ApiType a = sa.getApi();
            if (placesCharge(sa) && !usesCharge(c)) { return "no use for charge counters"; }
            // A redundant tap/untap can still deliver another effect to the same target.
            if (a == ApiType.Tap || a == ApiType.Untap || a == ApiType.TapOrUntap) {
                for (SpellAbility next = sa.getSubAbility(); next != null; next = next.getSubAbility()) {
                    if (next.usesTargeting()) { break; }
                    if ("Targeted".equals(next.getParam("Defined")) && next.metConditions()) { return null; }
                }
            }
            if (a == ApiType.Tap && c.isTapped()) { return "already tapped"; }
            if (a == ApiType.Attach && sa.getHostCard() != null && sa.getHostCard().getAttachedTo() == c) { return "already attached to it"; }   // (equip paid again for the same creature)
            if (a == ApiType.Untap && !c.isTapped()) { return "already untapped"; }
            if (a == ApiType.TapOrUntap) {
                final boolean opp = c.getController() != null && ai.isOpponentOf(c.getController());
                if (opp && c.isTapped()) { return "opponent permanent is already tapped"; }
                if (!opp && !c.isTapped()) { return "own permanent is already untapped"; }
            }
            if (a == ApiType.Pump && sa.hasParam("KW") && !sa.hasParam("NumAtt") && !sa.hasParam("NumDef") && sa.getSubAbility() == null) {
                final String kwRaw = sa.getParam("KW").trim();
                boolean all = true;
                for (String kw : kwRaw.split(" & ")) { if (!c.hasKeyword(kw.trim())) { all = false; break; } }
                if (all) { return "already has " + kwRaw; }
                if ("Haste".equalsIgnoreCase(kwRaw) && (c.isTapped() || !c.hasSickness())) {
                    return "already able to attack or tapped";
                }
                final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
                final forge.game.combat.Combat cb = ai.getGame().getCombat();
                final String kwLow = kwRaw.toLowerCase(java.util.Locale.ROOT);
                final boolean defensiveKw = kwLow.contains("hexproof") || kwLow.contains("shroud")
                        || kwLow.contains("indestructible") || kwLow.contains("protection") || kwLow.contains("ward");
                final boolean potentialBlocker = ph != null && ph.is(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)
                        && c.getController() != ph.getPlayerTurn() && c.isUntapped();
                if (cb != null && ph != null && ai.getGame().getStack().isEmpty()
                        && (ph.is(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)
                            || ph.is(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS))
                        && !kwLow.contains("haste") && !defensiveKw && !potentialBlocker
                        && !cb.isAttacking(c) && !cb.isBlocking(c)) {
                    return "creature is not in combat";
                }
            }
            for (SpellAbilityStackInstance si : ai.getGame().getStack()) {
                final SpellAbility s = si.getSpellAbility();
                if (s == null || s == sa || s == sa.getRootAbility() || si.getActivatingPlayer() == null || ai.isOpponentOf(si.getActivatingPlayer())) { continue; }
                for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                    if (x.getApi() != a || !java.util.Objects.equals(x.getParam("Destination"), sa.getParam("Destination"))) { continue; }
                    if (x.getTargets() != null && x.getTargets().contains(c)) { return "a pending " + (s.getHostCard() == null ? "ability" : s.getHostCard().getName()) + " already does it"; }
                }
            }
        } catch (RuntimeException e) { return null; }
        return null;
    }
    /** removes the do-nothing targets from l when another one remains; true when something was removed */
    static boolean setAside(Player ai, SpellAbility sa, List<Card> l) {
        if (!ON || l.size() < 2) { return false; }
        final List<Card> keep = new ArrayList<>();
        for (Card c : l) { if (why(ai, sa, c) == null) { keep.add(c); } }
        if (keep.isEmpty() || keep.size() == l.size()) { return false; }
        l.retainAll(keep);
        return true;
    }
}

// ==== end ftab.fix.tgtinert ====

// ==== [FEAT10 11-27] ftab.fix.numlook: "CHOOSE A NUMBER" BY THE ONE-STEP LOOK-AHEAD (audit5 #28, round 4 #21 again: Localized
// Destruction's "pay any amount of energy" - the rule paid all 5, so only power-5 creatures got indestructible and Satya, power
// 3, died). A number chosen for a ChooseNumber effect (the chooser = me, at most 11 values, no secret / lowest / highest / guess
// variant) is valued like the card choices: each number is set as the effect's chosen number, the rest of the effect's chain
// resolves (payments, conditions, what the number does), the value model scores the result; the rule's number is kept unless
// another one is better by more than ftab.fix.cardlook2.tie. Tag NUMLOOK; shutdown line NUMLOOK.
final class NumLook {
    private NumLook() { }
    static final boolean ON = BotConfig.CURRENT.fixNumlook();
    /** 0 numbers valued, 1 changed vs the rule */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(2);
    static {
        if (ON) {
            try { Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("NUMLOOK looked=" + CNT.get(0) + " changed=" + CNT.get(1)))); }
            catch (RuntimeException e) { /* none */ }
        }
    }
    static Integer choose(Player ai, SpellAbility sa, int min, int max, int rule) {
        if (!ON || sa == null || sa.getApi() != ApiType.ChooseNumber || sa.getHostCard() == null || max <= min || max - min > 10) { return null; }
        if (sa.hasParam("SecretlyChoose") || sa.hasParam("Lowest") || sa.hasParam("Highest") || sa.hasParam("Guess") || sa.hasParam("ChooseMap")) { return null; }
        if (sa.hasParam("Defined") && !"You".equals(sa.getParam("Defined"))) { return null; }
        try {
            final Look1.Cx x = Look1.cx(ai);
            if (x == null) { return null; }
            final Card h = sa.getHostCard();
            final Integer n0 = h.hasChosenNumber() ? h.getChosenNumber() : null;
            final List<Runnable> steps = new ArrayList<>();
            for (int n = min; n <= max; n++) { final int nn = n; steps.add(() -> { h.setChosenNumber(nn, true); Look1.rest(x.game, sa); }); }
            final double[] v;
            try { v = Look1.eval(x, ai, steps, null, "NUMLOOK", false); } finally { if (n0 != null) { h.setChosenNumber(n0, true); } }
            if (v == null) { return null; }
            CNT.incrementAndGet(0);
            int b = 0;
            for (int i = 1; i < v.length; i++) { if (v[i] > v[b]) { b = i; } }
            final int ri = rule - min;
            final int pick = ri >= 0 && ri < v.length && v[b] - v[ri] <= Look1.CL2_TIE ? rule : min + b;
            if (pick != rule) { CNT.incrementAndGet(1); }
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < v.length; i++) { sb.append(i == 0 ? "" : ", ").append(min + i).append(String.format(Locale.ROOT, "=%.3f", v[i])); }
            System.out.println("NUMLOOK seat=" + x.game.getRegisteredPlayers().indexOf(ai) + " turn=" + x.game.getPhaseHandler().getTurn() + " " + h.getName()
                + " -> " + pick + (pick == rule ? " (= rule)" : " (rule " + rule + ")") + " | " + sb);
            return pick;
        } catch (RuntimeException e) { return null; }
    }
}
// ==== end ftab.fix.numlook ====

/**
 * 1-step value-model lookahead for high-impact CHOOSE decisions (discard to hand size,
 * forced single-permanent sacrifice). Uses Look1.cx + Look1.eval with zero hardcoded card names.
 */
final class ChooseLook {
    private ChooseLook() { }
    static final boolean ON = !"0".equals(System.getProperty("ftab.fix.chooselook", "1"));
    /** 0 choices evaluated, 1 sacrifice, 2 discard */
    static final java.util.concurrent.atomic.AtomicLongArray CNT = new java.util.concurrent.atomic.AtomicLongArray(3);
    static {
        if (ON) {
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() ->
                    System.out.println("CHOOSELOOK total=" + CNT.get(0) + " sac=" + CNT.get(1) + " discard=" + CNT.get(2))));
            } catch (RuntimeException ignored) { }
        }
    }

    static boolean isSacrificePrompt(String title, SpellAbility sa) {
        if (title != null && title.toLowerCase(Locale.ROOT).contains("sacrifice")) { return true; }
        return sa != null && sa.getApi() == ApiType.Sacrifice;
    }

    /** Pick the single card whose removal (zone -> Graveyard) leaves the highest value-model score. */
    static Card pickLeastCostlyLoss(Player ai, Iterable<Card> candidates, boolean isSacrifice) {
        if (!ON || ai == null || candidates == null) { return null; }
        try {
            final Look1.Cx x = Look1.cx(ai);
            if (x == null) { return null; }
            final List<Card> uniq = new ArrayList<>();
            final java.util.Set<String> seen = new java.util.HashSet<>();
            for (Card c : candidates) {
                if (c == null) { continue; }
                final String k = c.getName() + ":" + (c.isCreature() ? c.getNetPower() + "/" + c.getNetToughness() : "") + ":" + c.getCounters().size();
                if (seen.add(k)) {
                    uniq.add(c);
                    if (uniq.size() >= 8) { break; }
                }
            }
            if (uniq.size() < 2) { return null; }
            final List<Runnable> steps = new ArrayList<>(uniq.size());
            for (Card c : uniq) {
                final Card cc = c;
                steps.add(() -> x.game.getAction().moveToGraveyard(cc, null));
            }
            final double[] v = Look1.eval(x, ai, steps, null, isSacrifice ? "CHOOSELOOK_SAC" : "CHOOSELOOK_DISC", isSacrifice);
            if (v == null) { return null; }
            int best = 0;
            for (int i = 1; i < v.length; i++) {
                if (v[i] > v[best]) { best = i; }
            }
            CNT.incrementAndGet(0);
            CNT.incrementAndGet(isSacrifice ? 1 : 2);
            return uniq.get(best);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
