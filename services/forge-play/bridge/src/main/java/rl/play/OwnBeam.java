package rl.play;

import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilCost;
import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BiFunction;

/**
 * General, accuracy-first own-turn multi-step beam search (depth up to MAX_DEPTH)
 * for combo, storm, evasion-connect, and bounce/recast/untap sequences in MAIN1/MAIN2.
 * Zero hardcoded card names.
 *
 * Design (replay-from-m0, no nested GameMementos):
 * 1. Start from top WIDTH root plays a1 (including combo enablers even if depth-1 trailed PASS).
 * 2. Expand up to MAX_DEPTH plies (default 4), branching up to BRANCH=6 follow-ups per node
 *    (hand/command/exile spells + battlefield activated abilities + explicit 0-MV self-bounce
 *    candidates when we have SpellCast/Untap engines).
 * 3. Score intermediate states quickly (scoreCleanup + combo-retention bonus) to keep the top
 *    WIDTH partial sequences at each depth.
 * 4. Run full restOfTurn rollouts on the top EVAL_TOP (default 8) diversified multi-step leaves
 *    and upgrade each root a1's score r[j] whenever a multi-step continuation beats depth-1.
 * 5. Record the winning multi-step continuation [a2, a3, ...] so Tab executes the full sequence.
 */
final class OwnBeam {
    private OwnBeam() { }

    static final boolean ON = !"0".equals(System.getProperty("ftab.beam", "1"));
    static final int MAX_DEPTH = Math.max(2, Integer.getInteger("ftab.beam.d", 4));
    static final int WIDTH = Math.max(1, Integer.getInteger("ftab.beam.w", 4));
    static final int BRANCH = Math.max(1, Integer.getInteger("ftab.beam.k", 5));
    static final int EVAL_TOP = Math.max(1, Integer.getInteger("ftab.beam.eval", 4));
    static final long WALL_MS = Math.max(1000L, Long.getLong("ftab.beam.ms", 3000L));
    static final double MIN_GAIN = 0.005;

    /** 0=decisions expanded, 1=fast tree nodes, 2=full leaf rollouts, 3=root scores upgraded, 4=winner flipped, 5=planned steps executed */
    static final AtomicLongArray STATS = new AtomicLongArray(6);

    static {
        if (ON) {
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() ->
                    System.out.println("OWNBEAM decisions=" + STATS.get(0)
                        + " nodes=" + STATS.get(1)
                        + " rollouts=" + STATS.get(2)
                        + " upgraded=" + STATS.get(3)
                        + " flipped=" + STATS.get(4)
                        + " exec=" + STATS.get(5))));
            } catch (RuntimeException ignored) { }
        }
    }

    /** Serializable action step (survives GameMemento.restore() because it resolves by card ID + API + desc + optional forced target ID). */
    static final class Step {
        final int hostId;
        final boolean isSpell;
        final ApiType api;
        final String desc;
        final int forcedTargetId; // -1 = normal targeting; >= 0 = force target Card ID (e.g. own 0-MV rock for bounce loop)
        final String label;

        Step(int hostId, boolean isSpell, ApiType api, String desc, int forcedTargetId, String label) {
            this.hostId = hostId;
            this.isSpell = isSpell;
            this.api = api;
            this.desc = desc == null ? "" : desc;
            this.forcedTargetId = forcedTargetId;
            this.label = label;
        }

        String key() {
            return hostId + ":" + (isSpell ? "S" : "A") + ":" + api + ":" + desc.hashCode() + ":" + forcedTargetId;
        }
    }

    static final class Seq {
        final int rootJ;      // index in d2.opts
        final int rootOptIdx; // index in d.opts (map.get(rootJ))
        final List<Step> steps;
        double quickScore;
        Double fullScore;
        int payoffs;
        double sequenceDelta;
        String postSig;

        Seq(int rootJ, int rootOptIdx, List<Step> steps, double quickScore) {
            this.rootJ = rootJ;
            this.rootOptIdx = rootOptIdx;
            this.steps = steps;
            this.quickScore = quickScore;
        }

        String describe() {
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < steps.size(); i++) {
                if (i > 0) { sb.append(" -> "); }
                sb.append(steps.get(i).label);
            }
            return sb.toString();
        }
    }

    static final class ActivePlan {
        final WeakReference<Game> gameRef;
        final int turn;
        final PhaseType phase;
        final List<Step> remaining;
        int cursor;

        ActivePlan(Game game, int turn, PhaseType phase, List<Step> remaining) {
            this.gameRef = new WeakReference<>(game);
            this.turn = turn;
            this.phase = phase;
            this.remaining = remaining;
            this.cursor = 0;
        }
    }

    /** Per-player active multi-step plan chosen by OwnBeam (WeakReference<Game> prevents pinning finished games in RAM). */
    private static final Map<Integer, ActivePlan> PLANS = new ConcurrentHashMap<>();
    /** Optional forced target card ID for the just-dispatched OwnBeam step (e.g. own 0-MV rock for bounce loop). */
    private static final Map<Integer, Integer> LAST_FORCED_TGT = new ConcurrentHashMap<>();

    static Card takeForcedTarget(Game game, Player me) {
        if (game == null || me == null) { return null; }
        final Integer id = LAST_FORCED_TGT.remove(me.getId());
        return id == null || id < 0 ? null : findCardById(game, id);
    }

    /** If a multi-step OwnBeam plan is active for this player/turn/phase and its next step is legal, return its d.opts index. */
    static int nextPlannedIdx(Game game, Player me, Decision d, String[] why, boolean cut) {
        if (!ON || me == null || !game.getStack().isEmpty()) { return -1; }
        LAST_FORCED_TGT.remove(me.getId());
        final ActivePlan ap = PLANS.get(me.getId());
        if (ap == null) { return -1; }
        final PhaseHandler ph = game.getPhaseHandler();
        final Game apGame = ap.gameRef.get();
        if (apGame != game || ph.getPlayerTurn() != me || ph.getTurn() != ap.turn || ph.getPhase() != ap.phase || ap.cursor >= ap.remaining.size()) {
            PLANS.remove(me.getId());
            return -1;
        }
        final Step want = ap.remaining.get(ap.cursor);
        for (int i = 1; i < d.opts.size(); i++) {
            if (cut && why[i] != null) { continue; }
            final Decision.Opt o = d.opts.get(i);
            if (!(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility sa = (SpellAbility) o.ref;
            if (sa.getHostCard() == null || sa.getHostCard().getId() != want.hostId) { continue; }
            if (want.isSpell != sa.isSpell()) { continue; }
            if (want.api != null && sa.getApi() != want.api) { continue; }
            if (!want.desc.isEmpty() && !want.desc.equals(sa.getDescription())) { continue; }
            ap.cursor++;
            if (ap.cursor >= ap.remaining.size()) { PLANS.remove(me.getId()); }
            if (want.forcedTargetId >= 0) { LAST_FORCED_TGT.put(me.getId(), want.forcedTargetId); }
            STATS.incrementAndGet(5);
            System.out.println("OWNBEAM_EXEC seat=" + game.getRegisteredPlayers().indexOf(me)
                + " turn=" + ap.turn + " " + ap.phase + " step=" + want.label);
            return i;
        }
        // Planned step no longer legal: clear plan and let normal search run
        PLANS.remove(me.getId());
        return -1;
    }

    /** Records remaining steps of the chosen multi-step plan and returns step 0's forcedTargetId (-1 if none). */
    static int recordChosen(Game game, Player me, int turn, PhaseType phase, int chosenOptIdx, Map<Integer, Seq> bestSeqByOpt) {
        if (me == null) { return -1; }
        final Seq chosen = bestSeqByOpt != null ? bestSeqByOpt.get(chosenOptIdx) : null;
        if (chosen != null && chosen.steps.size() >= 2) {
            if (PLANS.size() > 32) {
                PLANS.entrySet().removeIf(e -> e.getValue().gameRef.get() == null);
                if (PLANS.size() > 64) { PLANS.clear(); }
            }
            if (LAST_FORCED_TGT.size() > 64) { LAST_FORCED_TGT.clear(); }
            final List<Step> tail = new ArrayList<>(chosen.steps.subList(1, chosen.steps.size()));
            PLANS.put(me.getId(), new ActivePlan(game, turn, phase, tail));
            return chosen.steps.get(0).forcedTargetId;
        } else {
            PLANS.remove(me.getId());
            return chosen != null && !chosen.steps.isEmpty() ? chosen.steps.get(0).forcedTargetId : -1;
        }
    }

    /**
     * Broad depth-4 beam search refining depth-1 scores r[0..d2.opts.size()-1] in place.
     * Returns map from d.opts index -> winning multi-step Seq (for plan execution).
     */
    static Map<Integer, Seq> refine(
            Tab tab, Game game, Player me, RlController ctl, GameMemento mo,
            Decision d, Decision d2, List<Integer> map, String[] why,
            List<Double> r, BiFunction<Game, Player, Double> body,
            int mulls, Set<Integer> known, Reuse.LinePlans linePlans, long decStartNs, boolean[] linesBroken) {
        if (!ON || mo == null || linesBroken[0] || ctl.trialBroken || d2.opts.size() < 2 || Lines.decOver()) { return null; }
        if (Tab.DEC_WALL_MAX_MS > 0 && decStartNs > 0
                && (System.nanoTime() - decStartNs) > (Tab.DEC_WALL_MAX_MS - 800L) * 1_000_000L) {
            return null;
        }
        final PhaseHandler ph = game.getPhaseHandler();
        if (ph.getPlayerTurn() != me || !(ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2)) || !game.getStack().isEmpty()) {
            return null;
        }
        final int bestBefore = bestIdx(r, map, why);
        // Skip pre-land OwnBeam when a land drop already leads the best non-land play clearly (unless a Landfall permanent is castable)
        if (bestBefore >= 0 && "land".equals(d2.opts.get(bestBefore).k) && r.get(bestBefore) != null) {
            double bestNonLand = Double.NEGATIVE_INFINITY;
            boolean hasLandfallOpt = false;
            for (int j = 0; j < r.size() && j < d2.opts.size(); j++) {
                if (why[map.get(j)] != null || "land".equals(d2.opts.get(j).k)) { continue; }
                final Decision.Opt o = d2.opts.get(j);
                if ("cast".equals(o.k) && o.ref instanceof SpellAbility && Speed.isDrawDigOrLandfall((SpellAbility) o.ref)) {
                    hasLandfallOpt = true;
                }
                if (r.get(j) != null && r.get(j) > bestNonLand) { bestNonLand = r.get(j); }
            }
            if (!hasLandfallOpt && r.get(bestBefore) > bestNonLand + 0.12) { return null; }
        }
        final boolean hasCastTrig = hasTriggerMode(me, TriggerType.SpellCast);
        final boolean hasDmgTrig = hasTriggerMode(me, TriggerType.DamageDone);
        final boolean hasEtbTrig = hasTriggerMode(me, TriggerType.ChangesZone);
        if (!hasComboPotential(game, me, d2, map, why, hasCastTrig, hasDmgTrig, hasEtbTrig)) {
            return null;
        }

        final List<Integer> roots = pickRoots(game, me, d2, map, why, r, hasCastTrig, hasDmgTrig, hasEtbTrig);
        if (roots.isEmpty()) { return null; }

        STATS.incrementAndGet(0);
        final long beamT0 = System.nanoTime();
        long deadlineNs = beamT0 + WALL_MS * 1_000_000L;
        if (Tab.DEC_WALL_MAX_MS > 0 && decStartNs > 0) {
            deadlineNs = Math.min(deadlineNs, decStartNs + Tab.DEC_WALL_MAX_MS * 1_000_000L);
        }
        final int seat = game.getRegisteredPlayers().indexOf(me);
        final int turn = ph.getTurn();
        final PhaseType phase = ph.getPhase();
        final boolean inMain1 = ph.is(PhaseType.MAIN1);

        // Step 1: Seed depth-1 beam nodes (also allow explicit 0-MV self-bounce root variant if a root is a bounce!)
        List<Seq> beam = new ArrayList<>();
        final List<Seq> allMultiStep = new ArrayList<>();
        final Set<String> visitedSeqs = new HashSet<>();

        for (int j : roots) {
            final SpellAbility sa1 = (SpellAbility) d2.opts.get(j).ref;
            if (sa1 == null || sa1.getHostCard() == null || Lines.banned(game, sa1)) { continue; }
            final int optIdx = map.get(j);
            final double v1 = (j < r.size() && r.get(j) != null) ? r.get(j) : -10.0;
            final Step s1 = new Step(sa1.getHostCard().getId(), sa1.isSpell(), sa1.getApi(), sa1.getDescription(), -1, d.opts.get(optIdx).n);
            final List<Step> l1 = new ArrayList<>();
            l1.add(s1);
            beam.add(new Seq(j, optIdx, l1, v1));

            // If sa1 is a bounce ability and we control a 0-MV nonland permanent + cast/untap engine,
            // also seed a self-bounce root variant targeting our 0-MV permanent (e.g. Mox Amber loop!).
            if (isBounceToHand(sa1) && (hasCastTrig || hasEtbTrig || hasUntapAbility(me))) {
                for (Card zc : zeroMvTargets(me, sa1)) {
                    final Step sb = new Step(sa1.getHostCard().getId(), sa1.isSpell(), sa1.getApi(), sa1.getDescription(), zc.getId(),
                        d.opts.get(optIdx).n + "->" + zc.getName());
                    final List<Step> lb = new ArrayList<>();
                    lb.add(sb);
                    beam.add(new Seq(j, optIdx, lb, v1 + 0.05));
                    break;
                }
            }
        }

        // Each parent starts at the same restored root. Only IDs from the
        // original hand are needed to identify new cards during the rollout.
        final Set<Integer> handBefore = new HashSet<>();
        for (Card hc : me.getCardsIn(ZoneType.Hand)) { handBefore.add(hc.getId()); }

        // Step 2: Broad multi-ply beam expansion (depths 2 .. MAX_DEPTH) using fast replay + scoreCleanup
        for (int depth = 2; depth <= MAX_DEPTH && !beam.isEmpty(); depth++) {
            if (linesBroken[0] || ctl.trialBroken || System.nanoTime() > deadlineNs) { break; }
            final List<Seq> nextLayer = new ArrayList<>();
            for (Seq parent : beam) {
                if (linesBroken[0] || ctl.trialBroken || System.nanoTime() > deadlineNs) { break; }
                final List<Seq> children = expandNodeFast(
                    tab, game, me, ctl, mo, parent, mulls, known, handBefore,
                    inMain1, hasCastTrig, hasDmgTrig, hasEtbTrig, deadlineNs, visitedSeqs, linesBroken);
                nextLayer.addAll(children);
                allMultiStep.addAll(children);
            }
            nextLayer.sort(Comparator.comparingDouble((Seq s) -> -s.quickScore));
            // Deduplicate commuting post-states before expanding the next depth
            final List<Seq> dedupLayer = new ArrayList<>();
            final Set<String> seenPost = new HashSet<>();
            for (Seq ns : nextLayer) {
                if (ns.postSig == null || seenPost.add(ns.postSig)) {
                    dedupLayer.add(ns);
                    if (dedupLayer.size() >= WIDTH) { break; }
                }
            }
            beam = dedupLayer;
        }

        if (allMultiStep.isEmpty() || linesBroken[0] || ctl.trialBroken) { return null; }

        // Step 3: Select top EVAL_TOP diversified multi-step sequences (preferring distinct roots & deeper chains)
        allMultiStep.sort(Comparator.comparingDouble((Seq s) -> -s.quickScore));
        final List<Seq> toEval = new ArrayList<>();
        final Map<Integer, Integer> perRoot = new HashMap<>();
        // Pass A: best 1 sequence per distinct rootJ first (ensures every combo root gets evaluated!)
        for (Seq cand : allMultiStep) {
            if (toEval.size() >= EVAL_TOP) { break; }
            if (perRoot.getOrDefault(cand.rootJ, 0) == 0) {
                toEval.add(cand);
                perRoot.put(cand.rootJ, 1);
            }
        }
        // Pass A2: ensure the highest-scoring deepest chain (depth >= 3, e.g. Storm/ETB finishers) is always evaluated
        Seq bestDeep = null;
        for (Seq cand : allMultiStep) {
            if (cand.steps.size() >= 3 && !toEval.contains(cand)) {
                if (bestDeep == null || cand.steps.size() > bestDeep.steps.size()
                        || (cand.steps.size() == bestDeep.steps.size() && cand.quickScore > bestDeep.quickScore)) {
                    bestDeep = cand;
                }
            }
        }
        if (bestDeep != null) {
            if (toEval.size() < EVAL_TOP) {
                toEval.add(bestDeep);
                perRoot.put(bestDeep.rootJ, perRoot.getOrDefault(bestDeep.rootJ, 0) + 1);
            } else if (toEval.size() >= 2 && toEval.get(toEval.size() - 1).steps.size() < bestDeep.steps.size()) {
                toEval.set(toEval.size() - 1, bestDeep);
            }
        }
        // Pass B: fill remaining slots with highest quickScore overall (up to 3 per root)
        for (Seq cand : allMultiStep) {
            if (toEval.size() >= EVAL_TOP) { break; }
            if (toEval.contains(cand)) { continue; }
            final int cnt = perRoot.getOrDefault(cand.rootJ, 0);
            if (cnt < 3) {
                toEval.add(cand);
                perRoot.put(cand.rootJ, cnt + 1);
            }
        }

        // Step 4: Accurate full restOfTurn rollout on each selected multi-step sequence (caching commuting post-states)
        final Map<Integer, Seq> bestSeqByOpt = new HashMap<>();
        final Map<String, Double> fullByState = new HashMap<>();
        final double bestD1 = (bestBefore >= 0 && bestBefore < r.size() && r.get(bestBefore) != null) ? r.get(bestBefore) : Double.NEGATIVE_INFINITY;
        int evalIdx = 0;
        for (Seq cand : toEval) {
            if (linesBroken[0] || ctl.trialBroken || System.nanoTime() > deadlineNs) { break; }
            if (matchesDepth1Plan(cand, linePlans, phase)) { continue; }
            if (DeltaRanker.ACTIVE == null && cand.steps.get(0).forcedTargetId < 0 && bestD1 > -90.0 && cand.quickScore < bestD1 - 0.35) { continue; }
            final Double raw;
            if (cand.postSig != null && fullByState.containsKey(cand.postSig)) {
                raw = fullByState.get(cand.postSig);
            } else {
                evalIdx++;
                raw = evaluateSeqFull(game, me, ctl, mo, cand, evalIdx, body, linesBroken);
                if (cand.postSig != null && raw != null) { fullByState.put(cand.postSig, raw); }
            }
            if (raw == null) { continue; }
            // Commuting states can come from different sequences. Keep order-dependent
            // features out of the state cache and never override a terminal outcome.
            final double vFull = DeltaRanker.ACTIVE == null || Math.abs(raw) >= 40 ? raw
                    : raw + cand.sequenceDelta + DeltaRanker.ACTIVE.optDelta("opt_sequence_triggers", cand.payoffs);
            cand.fullScore = vFull;
            final int j = cand.rootJ;
            final Double vPrev = j < r.size() ? r.get(j) : null;
            if (vPrev == null || vFull > vPrev + MIN_GAIN) {
                while (r.size() <= j) { r.add(null); }
                r.set(j, vFull);
                bestSeqByOpt.put(cand.rootOptIdx, cand);
                STATS.incrementAndGet(3);
                System.out.println("OWNBEAM seat=" + seat + " turn=" + turn + " " + phase
                    + " depth=" + cand.steps.size()
                    + " seq=[" + cand.describe() + "]"
                    + " v1=" + (vPrev == null ? "null" : String.format(Locale.ROOT, "%.3f", vPrev))
                    + " -> vFull=" + String.format(Locale.ROOT, "%.3f", vFull));
            }
        }

        final int bestAfter = bestIdx(r, map, why);
        if (bestAfter >= 0 && bestAfter != bestBefore) {
            STATS.incrementAndGet(4);
        }
        return bestSeqByOpt;
    }

    /** Replay parent.steps from m0, enumerate up to BRANCH next actions, play each, and score quickly. */
    private static List<Seq> expandNodeFast(
            Tab tab, Game game, Player me, RlController ctl, GameMemento m0, Seq parent,
            int mulls, Set<Integer> known, Set<Integer> handBefore, boolean inMain1,
            boolean hasCastTrig, boolean hasDmgTrig, boolean hasEtbTrig,
            long deadlineNs, Set<String> visitedSeqs, boolean[] broken) {
        final List<Seq> children = new ArrayList<>();
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final forge.game.Match match = game.getMatch();
        Lines.sim(game, 1);
        final PhaseSnap psn0 = PhaseSnap.capture(game);
        final CombatSnap cs0 = CombatSnap.capture(game);
        ctl.markTrialDirty();
        if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = true; }
        try {
            Lines.lineStart(ctl);
            MyRandom.setRandom(new java.util.Random(Lines.lineSeed(ctl, 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 1000003L * ctl.st.asked + parent.rootJ)));

            Lines.withAi(game, new ArrayList<>(game.getPlayers()), 0, () -> {
                final Lines.Resources before = parent.steps.size() == 1 && DeltaRanker.ACTIVE != null
                        ? Lines.Resources.measure(me, parent.steps.get(0).hostId) : null;
                if (!replaySteps(game, me, parent.steps)) { return; }
                if (before != null && !game.isGameOver()) {
                    final Step root = parent.steps.get(0);
                    parent.sequenceDelta = before.delta(me, root.hostId, !root.isSpell);
                }
                final PhaseHandler ph = game.getPhaseHandler();
                if (game.isGameOver() || ph.getPlayerTurn() != me
                        || !(ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2))
                        || !game.getStack().isEmpty()) {
                    return;
                }
                final List<Step> nexts = collectFollowUpSteps(game, me, parent.steps, handBefore, inMain1, hasCastTrig, hasDmgTrig, hasEtbTrig);
                if (nexts.isEmpty()) { return; }

                // Filter against visitedSeqs BEFORE capturing mParent so we never capture unnecessarily
                final List<Step> fresh = new ArrayList<>();
                final List<List<Step>> freshSteps = new ArrayList<>();
                for (Step nxt : nexts) {
                    final List<Step> childSteps = new ArrayList<>(parent.steps);
                    childSteps.add(nxt);
                    if (visitedSeqs.add(seqKey(childSteps))) {
                        fresh.add(nxt);
                        freshSteps.add(childSteps);
                    }
                }
                if (fresh.isEmpty()) { return; }

                // Only capture mParent when > 1 fresh child needs restoring between siblings (outer finally restores m0)
                GameMemento mParent = null;
                PhaseSnap psnP = null;
                CombatSnap csP = null;
                int logP = game.getGameLog().size();
                if (fresh.size() > 1) {
                    try { mParent = GameMemento.capture(game); } catch (Throwable e) { return; }
                    psnP = PhaseSnap.capture(game);
                    csP = CombatSnap.capture(game);
                }

                for (int idx = 0; idx < fresh.size(); idx++) {
                    if (broken[0] || System.nanoTime() > deadlineNs) { break; }
                    final Step nxt = fresh.get(idx);
                    final List<Step> childSteps = freshSteps.get(idx);

                    STATS.incrementAndGet(1);
                    try {
                        final SpellAbility sa = resolveStep(game, me, nxt);
                        final boolean activation = !nxt.isSpell && DeltaRanker.ACTIVE != null;
                        final int hand = activation ? me.getCardsIn(ZoneType.Hand).size() : 0;
                        final int discarded = activation ? me.getDiscardedThisTurn().size() : 0;
                        if (sa != null && playAndResolve(game, me, sa, nxt.forcedTargetId, game.getStack().size())) {
                            final double q = quickScore(tab, game, me, mulls, known, handBefore, inMain1, hasCastTrig, hasDmgTrig);
                            final Seq childSeq = new Seq(parent.rootJ, parent.rootOptIdx, childSteps, q);
                            childSeq.sequenceDelta = parent.sequenceDelta;
                            if (activation) {
                                childSeq.sequenceDelta += DeltaRanker.ACTIVE.optDelta("opt_exchange_cost",
                                        Lines.Resources.lostDiscards(me, hand, discarded));
                            }
                            childSeq.postSig = beamStateSig(game, me);
                            if (DeltaRanker.ACTIVE != null && DeltaRanker.ACTIVE.hasOptionWeight("opt_sequence_triggers")) {
                                childSeq.payoffs = payoffs(game, me, childSteps.get(0));
                            }
                            children.add(childSeq);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (mParent != null && idx + 1 < fresh.size()) {
                            boolean okP;
                            try { okP = mParent.restore(); } catch (Throwable e) { okP = false; }
                            if (csP != null) { csP.restore(); }
                            if (psnP != null) { psnP.restore(); }
                            game.getGameLog().truncateTo(logP);
                            if (!okP || !mParent.problems.isEmpty()) { break; }
                        }
                    }
                }
            });
        } catch (Throwable e) {
            if (!(e instanceof Lines.LineTimeout)) {
                Tab.G_LINE_ERR.incrementAndGet();
            }
        } finally {
            Lines.lineEnd(game);
            boolean ok;
            try { ok = m0.restore(); } catch (Throwable e) { ok = false; }
            if (cs0 != null) { cs0.restore(); }
            if (psn0 != null) { psn0.restore(); }
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = false; }
            if (!ok || !m0.problems.isEmpty()) { broken[0] = true; }
            Lines.sim(game, -1);
        }
        return children;
    }

    /** Replay cand.steps from m0, then run the full accurate restOfTurn rollout (body.apply). */
    private static Double evaluateSeqFull(
            Game game, Player me, RlController ctl, GameMemento m0, Seq cand, int evalIdx,
            BiFunction<Game, Player, Double> body, boolean[] broken) {
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final forge.game.Match match = game.getMatch();
        final Double[] res = new Double[1];
        Lines.sim(game, 1);
        final boolean clock = Lines.clockStart();
        final PhaseSnap psn0 = PhaseSnap.capture(game);
        final CombatSnap cs0 = CombatSnap.capture(game);
        ctl.markTrialDirty();
        if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = true; }
        STATS.incrementAndGet(2);
        try {
            Lines.lineStart(ctl);
            if (HzDead.ON) { HzDead.ROOT.set(HzDead.alive(game)); HzDead.SHIFT.get()[0] = 0; }
            if (Reuse.SHARE) { Reuse.begin(); Reuse.shareArm = true; }
            MyRandom.setRandom(new java.util.Random(Lines.lineSeed(ctl, 0x9E3779B97F4A7C15L * (ctl.gameId + 1) + 1000003L * ctl.st.asked + cand.rootJ * 31L + evalIdx)));
            Lines.withAi(game, new ArrayList<>(game.getPlayers()), 0, () -> {
                if (!replaySteps(game, me, cand.steps)) { return; }
                res[0] = body.apply(game, me);
            });
            if (Reuse.SHARE && res[0] != null) { Reuse.shareRecord(res[0]); }
        } catch (Throwable e) {
            res[0] = null;
            if (!(e instanceof Lines.LineTimeout)) {
                Tab.G_LINE_ERR.incrementAndGet();
            }
        } finally {
            Reuse.shareArm = false;
            final long held = Lines.clockPause();
            if (HzDead.ON) { HzDead.ROOT.remove(); }
            Lines.lineEnd(game);
            boolean ok;
            try { ok = m0.restore(); } catch (Throwable e) { ok = false; }
            if (cs0 != null) { cs0.restore(); }
            if (psn0 != null) { psn0.restore(); }
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = false; }
            if (!ok || !m0.problems.isEmpty()) { broken[0] = true; }
            Lines.clockResume(held, clock);
            Lines.sim(game, -1);
        }
        return res[0];
    }

    private static double quickScore(
            Tab tab, Game game, Player me, int mulls, Set<Integer> known,
            Set<Integer> handBefore, boolean inMain1, boolean hasCastTrig, boolean hasDmgTrig) {
        if (game.isGameOver()) {
            try { return tab != null && tab.over(game, me) >= 0.5 ? 100.0 : -100.0; } catch (RuntimeException ignored) { }
        }
        double v = 0.0;
        try {
            if (tab != null && tab.model != null) {
                v = tab.scoreCleanup(game, me, mulls, known);
            }
        } catch (RuntimeException ignored) { }
        // Combo-retention shaping for intermediate beam pruning ONLY (final leaf decision uses exact restOfTurn!)
        try {
            final int spellsCast = game.getStack().getSpellsCastThisTurn().size();
            boolean hasStormInHand = false;
            int newlyInHand = 0;
            for (Card hc : me.getCardsIn(ZoneType.Hand)) {
                if (!handBefore.contains(hc.getId())) { newlyInHand++; }
                if (hc.hasKeyword(Keyword.STORM)) { hasStormInHand = true; }
            }
            if (hasCastTrig || hasStormInHand) { v += (hasStormInHand ? 0.08 : 0.06) * Math.min(spellsCast, 8); }
            final int poolMana = me.getManaPool().totalMana();
            if (poolMana > 0 && !me.getCardsIn(ZoneType.Hand).isEmpty()) {
                v += 0.05 * Math.min(poolMana, 6);
            }
            v += 0.04 * Math.min(newlyInHand, 4);
            if (inMain1 && hasDmgTrig) {
                for (Card c : me.getCreaturesInPlay()) {
                    if (c.isUntapped() && (!c.hasSickness() || c.hasKeyword(Keyword.HASTE))
                            && (c.hasKeyword(Keyword.FLYING) || c.hasKeyword(Keyword.FIRST_STRIKE)
                                || c.hasKeyword(Keyword.DOUBLE_STRIKE) || c.hasKeyword(Keyword.MENACE)
                                || c.hasKeyword(Keyword.PROTECTION))) {
                        v += 0.08;
                        break;
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return v;
    }

    private static boolean replaySteps(Game game, Player me, List<Step> steps) {
        for (Step st : steps) {
            final SpellAbility sa = resolveStep(game, me, st);
            if (sa == null || !playAndResolve(game, me, sa, st.forcedTargetId, game.getStack().size())) {
                return false;
            }
            if (game.isGameOver()) { return true; }
        }
        return true;
    }

    static Card findCardById(Game game, int id) {
        if (id < 0 || game == null) { return null; }
        // A replay can move or replace the host. Visit live zones in the same
        // order, stopping at the first match without flattening every library.
        return game.findById(id);
    }

    private static SpellAbility resolveStep(Game game, Player me, Step st) {
        final Card c = findCardById(game, st.hostId);
        if (c == null) { return null; }
        if (st.isSpell) {
            if (c.isInZone(ZoneType.Exile)) { return firstPlayableExile(me, c, st.api); }
            final SpellAbility sa = Tab.playableSpellOrLand(me, c);
            if (sa != null && !sa.isLandAbility() && (st.api == null || sa.getApi() == st.api)
                    && (st.desc.isEmpty() || st.desc.equals(sa.getDescription()))) { return sa; }
            for (SpellAbility x : c.getAllPossibleAbilities(me, true)) {
                if (!x.isSpell() || x.isLandAbility() || x.isManaAbility()) { continue; }
                if (st.api != null && x.getApi() != st.api) { continue; }
                if (!st.desc.isEmpty() && !st.desc.equals(x.getDescription())) { continue; }
                x.setActivatingPlayer(me);
                if (x.canPlay() && ComputerUtilCost.canPayCost(x, me, false)) { return x; }
            }
            return null;
        }
        if (!c.isInZone(ZoneType.Battlefield) && !c.isInZone(ZoneType.Command)
                && !c.isInZone(ZoneType.Hand) && !c.isInZone(ZoneType.Graveyard)) { return null; }
        for (SpellAbility x : c.getSpellAbilities()) {
            if (!x.isActivatedAbility() || x.isManaAbility() || x.isLandAbility()) { continue; }
            if (st.api != null && x.getApi() != st.api) { continue; }
            if (!st.desc.isEmpty() && !st.desc.equals(x.getDescription())) { continue; }
            x.setActivatingPlayer(me);
            if (x.canPlay() && ComputerUtilCost.canPayCost(x, me, false)) { return x; }
        }
        return null;
    }

    private static boolean playAndResolve(Game game, Player me, SpellAbility sa, int forcedTargetId, int stack0) {
        final boolean played;
        if (sa.isLandAbility()) {
            played = sa.canPlay();
            if (played) { sa.resolve(); }
        } else {
            try {
                played = ComputerUtil.handlePlayingSpellAbility(me, sa, s -> {
                    RlController.cmcXFix(me, s);
                    if (forcedTargetId >= 0) {
                        final Card tc = findCardById(game, forcedTargetId);
                        if (tc != null && s.usesTargeting() && s.canTarget(tc)) {
                            s.resetTargets();
                            s.getTargets().add(tc);
                        } else {
                            s.setupTargets();
                        }
                    } else {
                        s.setupTargets();
                    }
                    RlController.targetCostFix(me, s);
                    RlController.pumpTapFix(me, s);
                    if (TrigTgt.ON && forcedTargetId < 0) { TrigTgt.lineDivide(me, s); }
                    if (s.isTargetNumberValid()) { PayPlan.prefloat(me, s); }
                });
            } catch (RuntimeException e) {
                Lines.ban(game, sa);
                return false;
            }
        }
        if (!played) { return false; }
        final Set<Card> affected = new HashSet<>();
        game.getAction().checkStateEffects(false, affected);
        game.getStack().addAllTriggeredAbilitiesToStack();
        int guard = 0;
        while (game.getStack().size() > stack0 && !game.isGameOver() && guard++ < 200) {
            Lines.tick();
            game.getStack().resolveStack();
            game.getAction().checkStateEffects(false, affected);
            game.getStack().addAllTriggeredAbilitiesToStack();
        }
        return true;
    }

    private static List<Step> collectFollowUpSteps(
            Game game, Player me, List<Step> priorSteps, Set<Integer> handBefore,
            boolean inMain1, boolean hasCastTrig, boolean hasDmgTrig, boolean hasEtbTrig) {
        final Step prev = priorSteps.get(priorSteps.size() - 1);
        final Set<Integer> equippedHosts = new HashSet<>();
        for (Step ps : priorSteps) {
            if (!ps.isSpell && ps.api == ApiType.Attach) { equippedHosts.add(ps.hostId); }
        }
        final List<Object[]> scored = new ArrayList<>();
        final Set<String> seen = new HashSet<>();

        // 1. Castable spells from Hand, Command, Exile
        final List<Card> castZones = new ArrayList<>();
        castZones.addAll(me.getCardsIn(ZoneType.Hand));
        castZones.addAll(me.getCardsIn(ZoneType.Command));
        castZones.addAll(me.getCardsIn(ZoneType.Exile));
        for (Card c : castZones) {
            if (c.isLand()) { continue; }
            if (prev.isSpell && c.getId() == prev.hostId && !c.isInZone(ZoneType.Hand)) { continue; }
            try {
                final SpellAbility sa = c.isInZone(ZoneType.Exile) ? firstPlayableExile(me, c, null) : Tab.playableSpellOrLand(me, c);
                if (sa == null || sa.isLandAbility() || sa.isManaAbility()) { continue; }
                if (!followUpAllowed(game, me, sa, inMain1)) { continue; }
                final boolean newlyInHand = c.isInZone(ZoneType.Hand) && !handBefore.contains(c.getId());
                final int prio = followUpPriority(sa, newlyInHand, inMain1, hasCastTrig, hasDmgTrig);
                final Step st = new Step(c.getId(), true, sa.getApi(), sa.getDescription(), -1, c.getName());
                if (seen.add(st.key())) { scored.add(new Object[]{prio, st}); }
                // Also add self-bounce variant for 0-MV nonland permanents if this spell bounces to hand!
                if (isBounceToHand(sa) && (hasCastTrig || hasEtbTrig || hasUntapAbility(me))) {
                    for (Card zc : zeroMvTargets(me, sa)) {
                        final Step sb = new Step(c.getId(), true, sa.getApi(), sa.getDescription(), zc.getId(), c.getName() + "->" + zc.getName());
                        if (seen.add(sb.key())) { scored.add(new Object[]{prio + 4, sb}); }
                        break;
                    }
                }
            } catch (RuntimeException ignored) { }
        }

        // 2. Legal non-mana activated abilities on Battlefield (including granted bounce, protection, untap, equip)
        for (Card perm : me.getCardsIn(ZoneType.Battlefield)) {
            try {
                for (SpellAbility sa : perm.getSpellAbilities()) {
                    if (!sa.isActivatedAbility() || sa.isManaAbility() || sa.isLandAbility()) { continue; }
                    // A plan can start after a live equip. Treat it like an earlier step of the
                    // same plan. A fresh priority search can still choose a useful move.
                    if (sa.getApi() == ApiType.Attach && (equippedHosts.contains(perm.getId())
                            || (inMain1 && sa.isEquip() && perm.isEquipping() && sa.getResolvedThisTurn() > 0))) { continue; }
                    sa.setActivatingPlayer(me);
                    if (!sa.canPlay() || !ComputerUtilCost.canPayCost(sa, me, false)) { continue; }
                    if (!followUpAllowed(game, me, sa, inMain1)) { continue; }
                    final int prio = followUpPriority(sa, false, inMain1, hasCastTrig, hasDmgTrig);
                    final Step st = new Step(perm.getId(), false, sa.getApi(), sa.getDescription(), -1, perm.getName() + "[act]");
                    if (seen.add(st.key())) { scored.add(new Object[]{prio, st}); }
                    // Explicit 0-MV self-bounce candidate (e.g. Banishing Knack / Retraction Helix -> Mox Amber!)
                    if (isBounceToHand(sa) && (hasCastTrig || hasEtbTrig || hasUntapAbility(me))) {
                        for (Card zc : zeroMvTargets(me, sa)) {
                            final Step sb = new Step(perm.getId(), false, sa.getApi(), sa.getDescription(), zc.getId(), perm.getName() + "->" + zc.getName());
                            if (seen.add(sb.key())) { scored.add(new Object[]{prio + 6, sb}); }
                            break;
                        }
                    }
                }
            } catch (RuntimeException ignored) { }
        }

        scored.sort(Comparator.comparingInt((Object[] x) -> -(Integer) x[0]));
        final List<Step> out = new ArrayList<>();
        for (int i = 0; i < scored.size() && out.size() < BRANCH; i++) {
            out.add((Step) scored.get(i)[1]);
        }
        return out;
    }

    private static boolean isBounceToHand(SpellAbility sa) {
        return sa != null && sa.getApi() == ApiType.ChangeZone
            && "Battlefield".equals(sa.getParam("Origin"))
            && "Hand".equals(sa.getParam("Destination"))
            && sa.usesTargeting();
    }

    private static List<Card> zeroMvTargets(Player me, SpellAbility sa) {
        final List<Card> out = new ArrayList<>();
        try {
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (!c.isLand() && !c.isToken() && c.getCMC() == 0 && sa.canTarget(c)) {
                    out.add(c);
                }
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    private static boolean hasUntapAbility(Player me) {
        try {
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                for (Trigger t : c.getTriggers()) {
                    final SpellAbility ex = t.getOverridingAbility();
                    if (ex != null && (ex.getApi() == ApiType.Untap || ex.getApi() == ApiType.UntapAll)) { return true; }
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    private static String seqKey(List<Step> steps) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) { sb.append('|'); }
            sb.append(steps.get(i).key());
        }
        return sb.toString();
    }

    private static int bestIdx(List<Double> r, List<Integer> map, String[] why) {
        int b = -1;
        double bv = Double.NEGATIVE_INFINITY;
        for (int j = 0; j < r.size(); j++) {
            if (why[map.get(j)] != null || r.get(j) == null) { continue; }
            if (r.get(j) > bv) { bv = r.get(j); b = j; }
        }
        return b;
    }

    // Count resource-producing cast triggers Forge actually fired on the newly
    // cast permanent. A trigger printed on the card alone contributes nothing.
    private static int payoffs(Game game, Player me, Step first) {
        if (!first.isSpell) { return 0; }
        final Card host = findCardById(game, first.hostId);
        if (host == null || host.getController() != me || !host.isInZone(ZoneType.Battlefield)) { return 0; }
        int count = 0;
        for (Trigger t : host.getTriggers()) {
            if (t.getMode() != TriggerType.SpellCast || t.getOverridingAbility() == null) { continue; }
            final ApiType api = t.getOverridingAbility().getApi();
            if (api == ApiType.Mana || api == ApiType.Token || api == ApiType.Draw) {
                count += t.getActivationsThisTurn();
            }
        }
        return count;
    }

    private static boolean hasTriggerMode(Player me, TriggerType mode) {
        try {
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (mode == TriggerType.SpellCast && c.hasKeyword(Keyword.PROWESS)) { return true; }
                for (Trigger t : c.getTriggers()) {
                    if (t.getMode() == mode) { return true; }
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    /** True when cand's follow-up steps (1..n-1) already match the exact prefix FollowCtl executed in depth-1 for rootOptIdx. */
    @SuppressWarnings("unchecked")
    private static boolean matchesDepth1Plan(Seq cand, Reuse.LinePlans linePlans, PhaseType phase) {
        if (linePlans == null || cand == null || cand.steps.size() < 2 || cand.steps.get(0).forcedTargetId >= 0) { return false; }
        if (cand.rootOptIdx < 0 || cand.rootOptIdx >= linePlans.plans.length) { return false; }
        final List<Object[]> pl = linePlans.plans[cand.rootOptIdx];
        if (pl == null || pl.size() < cand.steps.size() - 1) { return false; }
        final String phName = String.valueOf(phase);
        for (int k = 1; k < cand.steps.size(); k++) {
            final Step st = cand.steps.get(k);
            if (!st.isSpell || st.forcedTargetId >= 0) { return false; }
            final Object[] pe = pl.get(k - 1);
            if (!phName.equals(pe[0]) || !(pe[1] instanceof Integer) || ((Integer) pe[1]) != st.hostId) { return false; }
        }
        return true;
    }

    private static String beamStateSig(Game game, Player me) {
        try {
            final StringBuilder sb = new StringBuilder(256);
            sb.append(game.getStack().getSpellsCastThisTurn().size()).append('|');
            for (Player p : game.getRegisteredPlayers()) {
                sb.append(p.getLife()).append(',');
            }
            final List<Integer> hand = new ArrayList<>();
            for (Card c : me.getCardsIn(ZoneType.Hand)) { hand.add(c.getId()); }
            java.util.Collections.sort(hand);
            sb.append('|').append(hand).append('|').append(me.getManaPool().totalMana()).append('|');
            final List<String> bf = new ArrayList<>();
            for (Card c : game.getCardsIn(ZoneType.Battlefield)) {
                bf.add(c.getId() + (c.isTapped() ? "T" : "U") + c.getCounters().size() + (c.getAttachedTo() != null ? "@" + c.getAttachedTo().getId() : ""));
            }
            java.util.Collections.sort(bf);
            sb.append(bf);
            return sb.toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean hasComboPotential(
            Game game, Player me, Decision d2, List<Integer> map, String[] why,
            boolean hasCastTrig, boolean hasDmgTrig, boolean hasEtbTrig) {
        final Set<Integer> nonLandHosts = new HashSet<>();
        boolean hasEnabler = false;
        boolean singleCanFollowUp = false;
        for (int j = 0; j < d2.opts.size(); j++) {
            if (why[map.get(j)] != null) { continue; }
            final Decision.Opt o = d2.opts.get(j);
            if (!(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility sa = (SpellAbility) o.ref;
            if (sa.isLandAbility()) { continue; }
            final Card h = sa.getHostCard();
            if (h != null) { nonLandHosts.add(h.getId()); }
            if (h != null && h.hasKeyword(Keyword.STORM)) { hasEnabler = true; }
            if (enablerScore(game, me, sa, hasCastTrig, hasDmgTrig, hasEtbTrig) > 0) {
                hasEnabler = true;
            }
            final ApiType a = sa.getApi();
            if ((h != null && h.getCMC() == 0) || a == ApiType.Draw || a == ApiType.Dig || a == ApiType.DigMultiple
                    || a == ApiType.Mana || a == ApiType.Untap || a == ApiType.UntapAll || a == ApiType.ChangeZone
                    || a == ApiType.CopySpellAbility) {
                singleCanFollowUp = true;
            }
        }
        if (nonLandHosts.isEmpty()) { return false; }
        if (nonLandHosts.size() == 1 && !singleCanFollowUp) { return false; }
        return hasEnabler && (nonLandHosts.size() >= 2 || hasCastTrig || hasDmgTrig || hasEtbTrig);
    }

    private static int enablerScore(
            Game game, Player me, SpellAbility sa,
            boolean hasCastTrig, boolean hasDmgTrig, boolean hasEtbTrig) {
        if (sa == null || sa.isLandAbility() || sa.isManaAbility()) { return 0; }
        int sc = 0;
        final Card h = sa.getHostCard();
        final ApiType a = sa.getApi();
        final int cmc = h != null ? h.getCMC() : 9;
        if (sa.isSpell() && cmc == 0) { sc += 5; }
        else if (sa.isSpell() && cmc == 1) { sc += 3; }
        else if (sa.isSpell() && cmc == 2) { sc += 1; }
        if (sa.isActivatedAbility()) { sc += 3; }
        if (isBounceToHand(sa)) { sc += 5; }
        if (a == ApiType.Untap || a == ApiType.UntapAll || a == ApiType.Mana || a == ApiType.CopySpellAbility) { sc += 4; }
        if ((a == ApiType.Protection || a == ApiType.Pump || a == ApiType.Effect || a == ApiType.Attach)
                && game.getPhaseHandler().is(PhaseType.MAIN1)) {
            if (hasDmgTrig || !me.getCreaturesInPlay().isEmpty()) { sc += 4; }
        }
        if (a == ApiType.Draw || a == ApiType.Dig || a == ApiType.DigMultiple || a == ApiType.Scry || a == ApiType.Surveil) {
            sc += hasCastTrig ? 4 : 2;
        }
        if (a == ApiType.Token || a == ApiType.Animate) {
            sc += (hasCastTrig || hasEtbTrig) ? 3 : 1;
        }
        if (sa.isSpell() && h != null && h.isPermanent()) {
            try {
                for (Trigger t : h.getTriggers()) {
                    if (t.getMode() == TriggerType.DamageDone || t.getMode() == TriggerType.SpellCast || t.getMode() == TriggerType.ChangesZone) {
                        sc += 3;
                        break;
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        return sc;
    }

    private static List<Integer> pickRoots(
            Game game, Player me, Decision d2, List<Integer> map, String[] why, List<Double> r,
            boolean hasCastTrig, boolean hasDmgTrig, boolean hasEtbTrig) {
        final List<Integer> picked = new ArrayList<>();
        // 1. Top 2 highest-scored non-land options from depth-1
        final List<Integer> byVal = new ArrayList<>();
        for (int j = 0; j < d2.opts.size() && j < r.size(); j++) {
            if (why[map.get(j)] != null || r.get(j) == null) { continue; }
            final Decision.Opt o = d2.opts.get(j);
            if (!(o.ref instanceof SpellAbility) || ((SpellAbility) o.ref).isLandAbility()) { continue; }
            byVal.add(j);
        }
        byVal.sort((a, b) -> Double.compare(r.get(b), r.get(a)));
        for (int j : byVal) {
            if (picked.size() >= Math.min(2, WIDTH)) { break; }
            picked.add(j);
        }
        // 2. Fill remaining WIDTH slots with highest enabler-score options (even if depth-1 trailed PASS)
        final List<int[]> en = new ArrayList<>();
        for (int j = 0; j < d2.opts.size(); j++) {
            if (why[map.get(j)] != null || picked.contains(j)) { continue; }
            final Decision.Opt o = d2.opts.get(j);
            if (!(o.ref instanceof SpellAbility)) { continue; }
            final SpellAbility sa = (SpellAbility) o.ref;
            if (sa.isLandAbility()) { continue; }
            final int es = enablerScore(game, me, sa, hasCastTrig, hasDmgTrig, hasEtbTrig);
            if (es > 0) { en.add(new int[]{j, es}); }
        }
        en.sort((a, b) -> {
            final int c = Integer.compare(b[1], a[1]);
            if (c != 0) { return c; }
            final double va = a[0] < r.size() && r.get(a[0]) != null ? r.get(a[0]) : -1e9;
            final double vb = b[0] < r.size() && r.get(b[0]) != null ? r.get(b[0]) : -1e9;
            return Double.compare(vb, va);
        });
        for (int[] e : en) {
            if (picked.size() >= WIDTH) { break; }
            picked.add(e[0]);
        }
        return picked;
    }

    private static SpellAbility firstPlayableExile(Player me, Card c, ApiType wantApi) {
        for (SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
            if (sa.isLandAbility() || sa.isManaAbility()) { continue; }
            if (wantApi != null && sa.getApi() != wantApi) { continue; }
            sa.setActivatingPlayer(me);
            if (sa.canPlay() && ComputerUtilCost.canPayCost(sa, me, false)) { return sa; }
        }
        return null;
    }

    private static boolean followUpAllowed(Game game, Player me, SpellAbility sa, boolean inMain1) {
        if (sa == null || Lines.banned(game, sa)) { return false; }
        if (sa.costHasManaX() && (sa.getXManaCostPaid() == null || sa.getXManaCostPaid() <= 0) && Variants.uselessZeroX(sa)) {
            return false;
        }
        if (sa.isCrew()) {
            final Card vh = sa.getHostCard();
            if (vh == null || vh.isCreature() || vh.isTapped() || !inMain1 || (vh.hasSickness() && !vh.hasKeyword(Keyword.HASTE))) {
                return false;
            }
        }
        if (Tab.shroudOrHexproofOnly(sa) || Tab.indestructibleOrRegenOnly(sa)) { return false; }
        if (!inMain1 && (Tab.evasionOnly(sa) || Tab.ptBoostOnly(sa))) { return false; }
        if (Tab.flyingOnly(sa)) {
            final Card fh = !sa.usesTargeting() ? sa.getHostCard() : null;
            if (!inMain1 || (fh != null && fh.hasKeyword(Keyword.FLYING))) { return false; }
        }
        if (Tab.redundantOrTeamOnlyHarm(game, me, sa) != null) { return false; }
        return true;
    }

    private static int followUpPriority(
            SpellAbility sa, boolean newlyInHand, boolean inMain1, boolean hasCastTrig, boolean hasDmgTrig) {
        int p = 2;
        final Card h = sa.getHostCard();
        final ApiType a = sa.getApi();
        final int cmc = h != null ? h.getCMC() : 9;
        if (newlyInHand) { p += 10; }
        if (sa.isSpell() && cmc == 0) { p += 8; }
        else if (sa.isSpell() && cmc == 1) { p += 5; }
        else if (sa.isSpell() && cmc == 2) { p += 3; }
        if (sa.isActivatedAbility() && (sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost())) { p += 7; }
        else if (sa.isActivatedAbility()) { p += 4; }
        if (inMain1 && (a == ApiType.Protection || a == ApiType.Pump || a == ApiType.Attach || a == ApiType.Effect)) {
            p += hasDmgTrig ? 7 : 3;
        }
        if (isBounceToHand(sa)) { p += 6; }
        if (a == ApiType.Untap || a == ApiType.UntapAll || a == ApiType.Mana || a == ApiType.CopySpellAbility) { p += 6; }
        if (a == ApiType.Draw || a == ApiType.Dig || a == ApiType.DigMultiple || a == ApiType.Scry || a == ApiType.Surveil) {
            p += hasCastTrig ? 5 : 3;
        }
        return p;
    }
}
