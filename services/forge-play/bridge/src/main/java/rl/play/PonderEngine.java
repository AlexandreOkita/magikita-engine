package rl.play;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Idle-time search (disable with -Dplay.ponder=false). While a human holds priority
 * the bridge calls TabAgent.ponder inside the table's unseen section, on the thread that waits for the human (the engine
 * thread is parked in Forge's input latch). The ponder captures the live game, lets the human pass (a passing controller),
 * drives the engine to the next decision of a bot seat, runs that seat's normal search there and stores the answer under
 * the state-and-options signature, then restores the game. When the real decision arrives with the same signature,
 * FullSeat.choose answers from the store. The human's answer stops it: every line clock (Lines.tick, decOver, the line
 * loop) sees Ponder.stopped(), the line is dropped and the game restored.
 */
final class Ponder {
    private Ponder() { }
    static final boolean ON = BotConfig.CURRENT.ponderEnabled();
    static final int MAX = BotConfig.CURRENT.ponderMax();
    private static final ThreadLocal<java.util.function.BooleanSupplier> STOP = new ThreadLocal<>();
    private static final ThreadLocal<boolean[]> DONE = ThreadLocal.withInitial(() -> new boolean[1]);
    private static final Map<String, Integer> STORE = new LinkedHashMap<>();
    private static final java.util.Set<Game> BROKEN = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static volatile String lastState = "";
    static final java.util.concurrent.atomic.AtomicLongArray N = new java.util.concurrent.atomic.AtomicLongArray(5);  // runs, stored, hits, stopped, errors

    static final class Done extends Error {
        Done() { super("ponder done", null, false, false); }
    }

    static boolean active() { return STOP.get() != null; }

    static boolean stopped() {
        final java.util.function.BooleanSupplier s = STOP.get();
        return s != null && (DONE.get()[0] || s.getAsBoolean());
    }

    static String state(Game game) {
        final StringBuilder sb = new StringBuilder();
        final PhaseHandler ph = game.getPhaseHandler();
        sb.append(System.identityHashCode(game)).append('|').append(ph.getTurn()).append(ph.getPhase())
          .append('|').append(ph.getPriorityPlayer() == null ? -1 : ph.getPriorityPlayer().getId()).append("|s");
        for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
            final SpellAbility sa = si.getSpellAbility();
            sb.append(sa.getId()).append(':').append(sa.getHostCard() == null ? -1 : sa.getHostCard().getId());
            if (sa.usesTargeting()) {
                sb.append('[');
                for (GameObject t : sa.getTargets()) { sb.append(t instanceof Card ? ((Card) t).getId() : t instanceof Player ? ((Player) t).getId() : t.hashCode()).append('.'); }
                sb.append(']');
            }
            sb.append(',');
        }
        final Combat cbt = game.getCombat();
        if (cbt != null) {
            sb.append("|c");
            for (Card a : cbt.getAttackers()) {
                final GameEntity def = cbt.getDefenderByAttacker(a);
                sb.append(a.getId()).append('>').append(def == null ? -1 : def.getId()).append(':');
                for (Card b : cbt.getBlockers(a)) { sb.append(b.getId()).append('.'); }
                sb.append(',');
            }
        }
        for (Player p : game.getRegisteredPlayers()) {
            sb.append("|p").append(p.getId()).append(p.hasLost() ? "L" : "").append(' ').append(p.getLife()).append(' ')
              .append(p.getPoisonCounters()).append('/').append(p.getCounters().hashCode()).append(' ').append(p.getManaPool().totalMana()).append(" h");
            for (Card c : p.getCardsIn(ZoneType.Hand)) { sb.append(c.getId()).append(','); }
            sb.append(" b");
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                sb.append(c.getId()).append(c.isTapped() ? "t" : "").append(c.isSick() ? "s" : "").append(c.getDamage()).append('/')
                  .append(c.getNetPower()).append('/').append(c.getNetToughness()).append('/').append(c.getCounters().hashCode()).append(',');
            }
            sb.append(" g");
            for (Card c : p.getCardsIn(ZoneType.Graveyard)) { sb.append(c.getId()).append(','); }
            sb.append(" x");
            for (Card c : p.getCardsIn(ZoneType.Exile)) { sb.append(c.getId()).append(','); }
            sb.append(" l").append(p.getCardsIn(ZoneType.Library).size());
        }
        return sb.toString();
    }

    static String sig(Game game, Player me, Decision d) {
        final StringBuilder sb = new StringBuilder(state(game)).append("|me").append(me.getId()).append('|').append(d.type).append("|o");
        for (Decision.Opt o : d.opts) { sb.append(o.k).append(':').append(o.id).append(':').append(o.txt).append(';'); }
        return sb.toString();
    }

    /** the real decision: the stored answer for exactly this state and these options (removed), or null */
    static Integer take(Game game, Player me, Decision d) {
        if (!"PRIORITY".equals(d.type)) { return null; }
        final String k;
        try { k = sig(game, me, d); } catch (RuntimeException e) { return null; }
        final Integer i;
        synchronized (STORE) { i = STORE.remove(k); }
        if (i == null || i < 0 || i >= d.opts.size()) { return null; }
        N.incrementAndGet(2);
        return i;
    }

    /** inside a ponder: the first bot question. PRIORITY: search it as the seat would and store the answer; then stop. */
    static int at(FullSeat fs, Player me, Game game, Decision d, RlController ctl) {
        if ("PRIORITY".equals(d.type) && !stopped()) {
            final String k = sig(game, me, d);
            fs.depth++;
            Next.Answer a = null;
            try { a = fs.tab.next(me, game, d, ctl); }
            finally { fs.depth--; }
            if (a != null && !stopped() && a.index >= 0 && a.index < d.opts.size()) {
                synchronized (STORE) {
                    STORE.put(k, a.index);
                    while (STORE.size() > MAX) { STORE.remove(STORE.keySet().iterator().next()); }
                }
                N.incrementAndGet(1);
                TabAgent.say(game, "PONDER " + me.getName() + " stored " + FullSeat.label(d, a.index) + " for T" + game.getPhaseHandler().getTurn()
                    + " " + game.getPhaseHandler().getPhase());
            }
        }
        DONE.get()[0] = true;
        throw new Done();
    }

    /**
     * Runs body with every person at the table passing, not only the one being waited for. Another person's real controller
     * would open a question in their own queue from this thread; it outlived the search and was then worked on while the
     * engine played, which broke the game's state and could leave Forge's AI in that person's seat.
     */
    private static void withPassing(Game game, java.util.List<Player> people, int i, Runnable body) {
        if (i >= people.size()) { body.run(); return; }
        final Player p = people.get(i);
        p.runWithController(() -> withPassing(game, people, i + 1, body), new Lines.PassCtl(game, p));
    }

    static void run(Game game, int seat, java.util.function.BooleanSupplier stop) {
        if (!ON || active() || stop.getAsBoolean()) { return; }
        synchronized (BROKEN) { if (BROKEN.contains(game)) { return; } }
        final String st;
        try { st = state(game); } catch (RuntimeException e) { return; }
        if (st.equals(lastState)) { return; }          // the same human prompt asked again: pondered already
        lastState = st;
        final Player human = game.getRegisteredPlayers().get(seat);
        final GameMemento m;
        try { m = GameMemento.capture(game); } catch (Throwable e) { N.incrementAndGet(4); return; }
        final PhaseSnap psn = PhaseSnap.capture(game);
        final CombatSnap cs = CombatSnap.capture(game);
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final boolean wasSearching = FullSeat.searching;
        final long t0 = System.nanoTime();
        String how = "no bot decision";
        N.incrementAndGet(0);
        FullSeat.searching = true;
        STOP.set(stop);
        DONE.get()[0] = false;
        Lines.sim(game, 1);
        try {
            MyRandom.setRandom(new java.util.Random(st.hashCode()));
            final java.util.List<Player> people = new java.util.ArrayList<>();
            people.add(human);
            for (Player p : game.getRegisteredPlayers()) {
                if (p != human && !(p.getController() instanceof forge.ai.PlayerControllerAi)) { people.add(p); }
            }
            withPassing(game, people, 0, () -> {
                final PhaseHandler ph = game.getPhaseHandler();
                int n = 0;
                while (!stopped() && !game.isGameOver() && n++ < 2000) { ph.mainLoopStep(); }
            });
        } catch (Done e) {
            how = "searched";
        } catch (Lines.LineTimeout e) {
            how = "stopped";
        } catch (Throwable e) {
            how = "error " + e;
            N.incrementAndGet(4);
        } finally {
            final boolean stoppedByHuman = stop.getAsBoolean();
            STOP.remove();
            DONE.get()[0] = false;
            boolean ok;
            try { ok = m.restore() && m.problems.isEmpty(); } catch (Throwable e) { ok = false; }
            if (cs != null) { cs.restore(); }
            if (psn != null) { psn.restore(); }
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            Lines.sim(game, -1);
            FullSeat.searching = wasSearching;
            if (stoppedByHuman) { N.incrementAndGet(3); }
            if (!ok) { synchronized (BROKEN) { BROKEN.add(game); } }
            TabAgent.say(game, "PONDER " + how + (stoppedByHuman ? " (the human answered)" : "") + (ok ? "" : " RESTORE FAILED: pondering off for this game")
                + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms; runs/stored/hits/stopped/errors " + N);
        }
    }
}
