package rl.play;

import forge.game.Game;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Recheck the opportunity cost of spending mana before the last opponent gets a turn. */
final class RoundPlan {
    private final Look1.Cx context = new Look1.Cx();
    private final Player me;
    private final Set<Integer> known;
    private final int turns;
    private final boolean responding;
    private final Result[] holds = new Result[Look1.MAXC]; // paired deals, reused across competing casts
    private int probes;
    private boolean answered;
    private final Set<Player> checked = new java.util.HashSet<>();
    private Result outcome;

    static SpellAbility opponentStack(Player me) {
        var stack = me.getGame().getStack();
        if (stack.isEmpty()) { return null; }
        var top = stack.peek();
        return top != null && top.getActivatingPlayer() != null && me.isOpponentOf(top.getActivatingPlayer())
                ? top.getSpellAbility() : null;
    }

    static boolean hasResponder(Player me) {
        for (Player opponent : me.getOpponents()) {
            for (Card c : opponent.getCardsIn(ZoneType.Hand)) {
                if (c.isInstant() || c.hasKeyword(Keyword.FLASH)) { return true; }
            }
        }
        return false;
    }

    static List<SpellAbility> replies(Player me) {
        List<SpellAbility> spells = new ArrayList<>();
        for (Card c : me.getCardsIn(ZoneType.Hand)) {
            if (c.isLand() || (!c.isInstant() && !c.hasKeyword(Keyword.FLASH))) { continue; }
            SpellAbility sa = Tab.playableSpellOrLand(me, c);
            if (sa != null && !Lines.banned(me.getGame(), sa)) { spells.add(sa); }
        }
        return spells;
    }

    private RoundPlan(Tab tab, Player me, TabAgent.Ctl ctl, Set<Integer> known) {
        context.game = me.getGame();
        context.ctl = ctl;
        context.tab = tab;
        this.me = me;
        this.known = known;
        responding = !context.game.getStack().isEmpty();
        int seats = context.game.getPlayers().size();
        int remaining = seats;
        if (responding) {
            // Only the part of the round before we untap can cost us this reply.
            Player active = context.game.getPhaseHandler().getPlayerTurn();
            remaining = 0;
            while (active != null && remaining < seats) {
                remaining++;
                active = context.game.getNextPlayerAfter(active);
                if (active == me) { break; }
            }
        }
        turns = remaining;
    }

    record Result(double value, boolean terminal, boolean answered) {}

    // A terminal win or loss is a different outcome even when the value model is saturated.
    static double advantage(Result hold, Result play) {
        if (hold == null || play == null || !Double.isFinite(hold.value) || !Double.isFinite(play.value)) { return 0; }
        if (hold.terminal != play.terminal) {
            // Rank confirmed wins above estimates and confirmed losses below them.
            if (hold.terminal && hold.value == 1 || play.terminal && play.value == 0) { return 1; }
            if (hold.terminal && hold.value == 0 || play.terminal && play.value == 1) { return -1; }
        }
        if (!hold.terminal && !play.terminal && !hold.answered && !play.answered) { return 0; }
        return hold.value - play.value;
    }

    private static boolean overturns(double lead, double gain) {
        return Double.isFinite(gain) && lead * gain >= 0 && Math.abs(gain) > Math.abs(lead);
    }

    // A strong reversal in both initial deals can finish the comparison early.
    static double correction(double lead, double first, double second) {
        if (first * second <= 0 || !overturns(lead, first) || !overturns(lead, second)) { return 0; }
        return Math.copySign(Math.min(Math.abs(first), Math.abs(second)), first);
    }

    static void refine(Tab tab, Player me, TabAgent.Ctl ctl, GameMemento root, Decision d, String[] why,
                       List<Double> scores, GameObject[] forced, Set<Integer> known, long trialNs) {
        if (!tab.oppAct || tab.fAudit || tab.curEnds > me.getGame().getPlayers().size()
                || tab.linesBroken[0] || ctl.trialBroken || Lines.decOver() || scores.get(0) == null) { return; }
        if (Math.abs(scores.get(0)) >= 40) { return; }
        boolean reserve = false;
        for (Card card : me.getCardsIn(ZoneType.Hand)) {
            if (card.isInstant() || card.hasKeyword(Keyword.FLASH)) { reserve = true; break; }
        }
        if (!reserve) { return; }
        List<Integer> order = new ArrayList<>();
        for (int i = 1; i < scores.size(); i++) {
            if (why[i] == null && scores.get(i) != null) { order.add(i); }
        }
        order.sort((i, j) -> Double.compare(scores.get(j), scores.get(i)));
        RoundPlan plan = new RoundPlan(tab, me, ctl, known);
        // The first pass ran for fewer turns. Scale its observed cost before
        // admitting a full pair, then use the measured cost of the longer trial.
        long floorNs = Lines.decState()[1] * 1_000_000L;
        trialNs = Math.max(trialNs, floorNs) * plan.turns / Math.max(1, tab.curEnds);
        for (int slot : order) {
            if (forced[slot] != null || Math.abs(scores.get(slot)) >= 40
                    || !(d.opts.get(slot).ref instanceof SpellAbility sa) || !sa.isSpell()
                    || !sa.getHostCard().isInZone(ZoneType.Hand)) { break; }
            double lead = scores.get(slot) - scores.get(0);
            if (Math.abs(lead) >= 1 || !room(2 * trialNs)) { break; }
            double gain = plan.estimate(root, sa, lead, trialNs);
            if (gain == 0) { break; }
            // Charge only the line that lost the opportunity. Raising PASS as well
            // would crowd out cheaper plays that still leave the response available.
            int loser = gain > 0 ? slot : 0;
            scores.set(loser, scores.get(loser) - Math.abs(gain));
            // Recheck the opportunity cost at the next opposing spell. A
            // reservation never commits the controller to passing on the stack.
            if (gain > 0 && !plan.responding) { ctl.reserveTurn = me.getTurn(); }
            if (Boolean.getBoolean("ftab.strategy.trace")) {
                System.out.println("ROUND gain=" + gain + " lead=" + lead + " play=" + d.opts.get(slot).n);
            }
            if (loser == 0) { break; }
        }
    }

    private static boolean room(long requiredNs) {
        long deadline = Lines.decState()[0];
        return deadline == 0 || deadline - Lines.now() > requiredNs;
    }

    // A complete reply to a losing line can be rare. Compare its survival
    // benefit with the cost of waiting in the other deals, including quiet ones.
    private double estimate(GameMemento root, SpellAbility sa, double lead, long trialNs) {
        double first = 0, total = 0;
        boolean saved = false;
        int samples = 0;
        long cost = trialNs * 2;
        for (int i = 0; i < holds.length && room(cost); i++) {
            long start = Lines.now();
            if (holds[i] == null) {
                holds[i] = run(root, null, i + 1);
                if (!room(Lines.now() - start)) { break; }
            }
            Result hold = holds[i];
            if (hold == null) { return 0; }
            Result play = run(root, sa, i + 1);
            if (play == null) { return 0; }
            cost = Math.max(cost, Lines.now() - start);
            double gain = advantage(hold, play);
            if (Boolean.getBoolean("ftab.strategy.trace")) {
                System.out.println("ROUND world=" + i + " hold=" + hold + " cast=" + play);
            }
            if (i == 0) { first = gain; }
            if (i == 1) {
                double agreed = correction(lead, first, gain);
                if (agreed != 0) { return agreed; }
            }
            if (!responding && lead < 0 && i >= 1) { return 0; }
            boolean prevented = play.terminal && play.value == 0 && !hold.terminal && hold.answered;
            saved |= prevented;
            // A different opposing play alone cannot count as an averted loss.
            total += prevented || gain == -1 ? gain : hold.value - play.value;
            samples++;
        }
        return survivalCorrection(lead, saved, total, samples);
    }

    static double survivalCorrection(double lead, boolean saved, double total, int samples) {
        if (samples < 2 || !saved || !Double.isFinite(total) || total <= 0) { return 0; }
        // Replace a positive lead with the measured advantage of waiting.
        // A reply can still win on option bonuses if it started behind.
        return Math.max(lead, 0) + total / samples;
    }

    private Result run(GameMemento root, SpellAbility sa, int world) {
        Tab tab = context.tab;
        TabAgent.Ctl ctl = context.ctl;
        Game game = context.game;
        if (tab.linesBroken[0] || ctl.trialBroken || Lines.decOver()) { return null; }
        // Replaying an opponent's turn plan from a different hidden hand biases both lines.
        int skip = tab.skipInLine;
        Lines.OppStat previous = Lines.OS.get();
        Lines.OppStat local = new Lines.OppStat();
        local.forecast = this;
        Lines.OS.set(local);
        probes = Look1.MAXC;
        answered = false;
        checked.clear();
        outcome = null;
        try {
            Lines.FollowCtl mine = new Lines.FollowCtl(game, me, tab);
            Double result;
            if (sa == null) {
                if (responding) { mine.passCurrentWindow(); }
                else { mine.barTurn = game.getPhaseHandler().getTurn(); }
                result = Lines.trial(game, me, ctl, root, world, mine, this::finish, tab.linesBroken, world);
            } else {
                mine.skipId = sa.getHostCard().getId();
                result = Lines.option(game, me, ctl, root, 0, sa, () -> {
                    Double[] value = new Double[1];
                    Lines.withMineAndPassingOpponents(game, new ArrayList<>(game.getPlayers()), 0,
                            me, mine, () -> value[0] = finish());
                    return value[0];
                }, tab.linesBroken, 0, world);
            }
            return result == null || tab.linesBroken[0] || ctl.trialBroken || Lines.decOver() ? null : outcome;
        } finally {
            tab.skipInLine = skip;
            Lines.OS.set(previous);
        }
    }

    private Double finish() {
        Game game = context.game;
        Double value = Lines.toEndOfTurn(game, context.tab.eot,
                () -> context.tab.scoreCleanup(game, me, context.ctl.mulls, known), () -> Tab.over(game, me), turns);
        if (value != null) {
            outcome = new Result(me.hasLost() ? 0 : value, game.isGameOver() || me.hasLost(), answered);
        }
        return value;
    }

    void responded(Player seat) {
        if (seat == me) { answered = true; }
    }

    // The step policy may pass with a winning spell in hand. Check the
    // opponent's legal alternatives once, without assuming we will answer.
    SpellAbility challenge(Player seat) {
        if (probes <= 0 || Lines.decOver() || !me.isOpponentOf(seat) || !checked.add(seat)) { return null; }
        List<SpellAbility> spells = new ArrayList<>();
        for (Card c : seat.getCardsIn(ZoneType.Hand)) {
            if (c.isLand()) { continue; }
            SpellAbility sa = Tab.playableSpellOrLand(seat, c);
            if (sa != null && !Lines.banned(context.game, sa)) { spells.add(sa); }
        }
        return bestReply(seat, spells, Look1.Horizon.RESOLUTION);
    }

    // Resolve a reply and the spell it answers under passing controllers. Only the
    // outer simulation gets another priority window, so this cannot recurse.
    List<SpellAbility> reply(Player seat) {
        if (probes <= 0 || Lines.decOver()) { return null; }
        SpellAbility choice = bestReply(seat, RoundPlan.replies(seat),
                context.game.getStack().isEmpty() ? Look1.Horizon.FOLLOW_UP : Look1.Horizon.RESOLUTION);
        return choice == null ? null : List.of(choice);
    }

    private SpellAbility bestReply(Player seat, List<SpellAbility> spells, Look1.Horizon horizon) {
        if (spells.isEmpty()) { return null; }
        Look1.Siblings siblings = new Look1.Siblings();
        Double best = resolve(seat, null, siblings, horizon);
        SpellAbility choice = null;
        for (SpellAbility spell : spells) {
            if (best == null || best == 1 || probes <= 0 || Lines.decOver()) { break; }
            probes--;
            Double score = resolve(seat, spell, siblings, horizon);
            if (score != null && score > best) { best = score; choice = spell; }
        }
        return choice;
    }

    private Double resolve(Player seat, SpellAbility reply, Look1.Siblings siblings, Look1.Horizon horizon) {
        Game game = context.game;
        Double value = Look1.one(context, seat, () -> {
            if (reply != null) {
                int n = game.getStack().getSpellsCastThisTurn().size();
                seat.getController().playChosenSpellAbility(reply.copy(reply.getHostCard(), false));
                if (game.getStack().getSpellsCastThisTurn().size() == n) { throw new IllegalStateException("Reply failed"); }
            }
            Lines.resolve(game);
            if (!game.isGameOver() && !game.getStack().isEmpty()) { throw new Lines.LineTimeout(); }
        }, 0, siblings, context.tab.linesBroken, null, horizon);
        if (context.tab.linesBroken[0]) { throw new IllegalStateException("Unable to restore reply"); }
        return value;
    }
}
