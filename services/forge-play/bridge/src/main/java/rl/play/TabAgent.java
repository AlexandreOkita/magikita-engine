package rl.play;

import com.google.common.collect.Table;
import com.google.common.eventbus.Subscribe;
import deckbench.bridge.BotAgent;
import deckbench.bridge.DevReveal;
import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventGameOutcome;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventTurnPhase;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.DelayedReveal;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * [PLAY 2026-11-13] The lab's bot as a deckbench bot seat (deckbench.bridge.BotAgent).
 *   FORGE_BOT_AGENT=rl.play.TabAgent[:mode=step|full]
 *
 * mode=step           THE STEP-ACTION BOT (StepSeat), no look-ahead: the step model with its order layer
 *                      plays lands and casts in its own main phase and declares its attacks; the keep model keeps or
 *                      mulligans; PodTab.fix runs last on every answer. The lab's simple rules (OurAi): blocks,
 *                      targets, modes / X; it passes outside its main phase.
 * mode=full (default)  THE WHOLE PLAYER ([SIMPLIFY 11-13] default): every decision of the seat goes through Tab (FullSeat) with the
 *                      look-ahead ON. Each answer is computed inside deckbench's Table.unseen, so the lines the
 *                      look-ahead plays in the live game and takes back never reach the table. Who answers what is
 *                      Tab's own table (notes/rl/tabular.md 9.16); the lab's simple rules (OurAi) where it delegates.
 *                      [ENG2 11-14] no Forge's-AI commander fallback any more (it cast nothing in the count games).
 *                      TEAM: targets at the team mate are moved to an opponent (FullSeat.teamFix); attacks and targets
 *                      at the team mate are counted after the fact (must stay 0).
 * [ENG2 11-14] every bot seat is the lab's bot by default. [WINRATE 11-27] seats=0,2 (or -Dplay.seats=0,2) restores the
 *                      benchmark option: only those seats are the lab's bot, the other bot seats go to Forge's AI (rl/winrate).
 *
 * Keys (both modes): -Dplay.keys, else the first non-comment line of rl/ftab/standing.txt, plus -Dplay.extra
 * (default tgt=4: one-target plays by the lab's player too; keep / mulligan by keep=k2 from the standing keys - k1 / mmodel= removed 11-13).
 * Reasoning: one line per answer to the console and to -Dplay.log (default data/play/last_game.log, restarted per
 * game); a summary line per seat when the game ends (ms per decision, the unseen-search counters, team checks).
 * Advice for the human seats (the step model's ranked plays for THEIR hand): at their main phases and after their
 * lands / casts; off with -Dplay.advice=0 or while the file data/play/advice.off exists.
 */
public final class TabAgent implements BotAgent {
    static final Path LOG = BotConfig.CURRENT.logPath();
    static final boolean ADVICE = BotConfig.CURRENT.adviceEnabled();
    static final Path ADVICE_OFF = Paths.get("data/play/advice.off");

    static Path modelPath(String rel) {
        final Path p0 = Paths.get(rel);
        if (Files.exists(p0)) { return p0; }
        for (String pre : new String[]{"services/forge-play/bridge/", "bridge/", "../", "../../"}) {
            final Path p = Paths.get(pre + rel);
            if (Files.exists(p)) { return p; }
        }
        return p0;
    }
    private static final Object LOCK = new Object();
    private static PrintStream file;
    private static Game logGame;

    static void say(Game game, String line) {
        DevReveal.say(game, line);
        synchronized (LOCK) {
            try {
                if (file == null || game != logGame) {
                    if (file != null) { file.close(); }
                    if (LOG.getParent() != null) { Files.createDirectories(LOG.getParent()); }
                    file = new PrintStream(Files.newOutputStream(LOG), true, "UTF-8");
                    logGame = game;
                    file.println("# deckbench game with the lab's bot in bot seats");
                }
                final String s = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + " " + line;
                file.println(s);
                System.out.println(s);
            } catch (java.io.IOException e) {
                System.out.println(line);
            }
        }
    }

    /** [SIMPLIFY 11-13] the keys: -Dplay.keys, else the standing configuration (Tab.standing(): rl/ftab/standing.txt,
     *  the one place of the default), plus -Dplay.extra (default uncapped: var=1+propose=0+tgt=99+filt=d) */
    static String fullKeys() {
        final String k = BotConfig.CURRENT.playKeys(Tab.standing());
        final String extra = BotConfig.CURRENT.playExtra();
        return extra.isEmpty() ? k : k + "+" + extra;
    }

    /** the keys the bot build on the classpath accepts: a key it does not know (a newer standing.txt) is dropped, and said */
    static String usable(String keys) {
        String k = keys;
        for (int i = 0; i < 12; i++) {
            try {
                new Tab(k);
                return k;
            } catch (IllegalArgumentException e) {
                final java.util.regex.Matcher m = java.util.regex.Pattern.compile("unknown key ([A-Za-z0-9_]+)").matcher(String.valueOf(e.getMessage()));
                if (!m.find()) { throw e; }
                final String bad = m.group(1);
                final StringBuilder sb = new StringBuilder();
                for (String kv : k.split("[+]")) {
                    if (!kv.startsWith(bad + "=")) { sb.append(sb.length() == 0 ? "" : "+").append(kv); }
                }
                System.out.println("TabAgent: this bot build does not know the key '" + bad + "' - dropped");
                k = sb.toString();
            }
        }
        return k;
    }

    private Game advised;
    private final boolean full;
    private final String keys;
    /** the step model of the advice lines: the same act= model as the whole player when its keys name one */
    private final String stepKeys;

    /** [WINRATE 11-27] seats= / -Dplay.seats (e.g. "0,2"): only these bot seats are the lab's bot, the others Forge's AI
     *  (the bridge's own BotController); null = every bot seat (the default). For the win-rate benchmark (rl/winrate). */
    private final java.util.Set<Integer> ourSeats;

    static java.util.Set<Integer> parseSeats(String s) {
        if (s == null || s.trim().isEmpty() || "all".equals(s.trim())) { return null; }
        final java.util.Set<Integer> r = new java.util.TreeSet<>();
        for (String x : s.split("[,;+ ]")) { if (!x.trim().isEmpty()) { r.add(Integer.parseInt(x.trim())); } }
        return java.util.Collections.unmodifiableSet(r);
    }

    public TabAgent() { this(null); }

    /** arg: "mode=full|step" */
    public TabAgent(String arg) {
        boolean f = true;      // [SIMPLIFY 11-13] the full player is the default
        String seatList = BotConfig.CURRENT.playSeats();      // [WINRATE 11-27] benchmark: our bot in these seats only
        for (String kv : (arg == null ? "" : arg).split("/")) {
            if (kv.startsWith("seats=")) {
                seatList = kv.substring(6);
            } else if (kv.startsWith("mode=")) {
                f = "full".equals(kv.substring(5));
            }
        }
        full = f;
        ourSeats = parseSeats(seatList);
        keys = usable(fullKeys());
        stepKeys = keys;      // the step model (act= / ord= / live / mem / mask) comes from the same standing keys
        System.out.println("TabAgent: mode " + (full ? "full (the whole player, look-ahead on)" : "step (the step-action bot, no look-ahead)") + ", keys " + keys
                + (ourSeats == null ? "" : ", seats " + ourSeats + " (the other bot seats: Forge's AI)"));
        System.out.println(BotConfig.CURRENT.banner());
    }

    /** [PAR 11-27] -Dplay.ponder=true: the human at seat holds priority; search the next bot decision (Ponder) */
    @Override
    public void ponder(Game game, int seat, java.util.function.BooleanSupplier stop) { Ponder.run(game, seat, stop); }

    @Override
    public synchronized PlayerController controller(Game game, Player player, LobbyPlayerAi lobby, Table table) {
        if (ourSeats != null && !ourSeats.contains(table.seat())) {      // [WINRATE 11-27] this seat: the bridge's BotController (Forge's AI)
            System.out.println("TabAgent: seat " + table.seat() + " (" + player.getName() + ") left to Forge's AI (seats=" + ourSeats + ")");
            return null;
        }
        final StepSeat step;
        final FullSeat whole;
        try {
            step = new StepSeat(full ? stepKeys : keys, player.getName(), s -> say(game, s));
            whole = full ? new FullSeat(keys, player.getName(), s -> say(game, s), table::unseen) : null;
        } catch (RuntimeException | Error e) {
            e.printStackTrace(System.out);      // the bridge answers "Invalid request" without a trace
            throw e;
        }
        if (whole != null) { whole.fallback = step; }
        final Ctl ctl = new Ctl(game, player, lobby, step, whole, table);
        ctl.seat = table.seat();
        // [BENCH 11-26] -Dplay.seed=N: the bot's search seeds come from N instead of the identity hash of the game (the bridge
        // seeds Forge's shuffles with it); the decision budgets are wall-clock, so a seeded game is still not fully repeatable
        final Long seed = Long.getLong("play.seed.game");
        ctl.gameId = seed != null ? (int) (seed ^ (seed >>> 32)) : System.identityHashCode(game);
        if (advised != game) {
            advised = game;
            final Watch w = new Watch(game, step);
            game.subscribeToEvents(w);
        }
        return ctl;
    }

    // Saved-position tests drive one priority decision and collect the option scores.
    interface PosHook { List<SpellAbility> around(Ctl ctl, java.util.function.Supplier<List<SpellAbility>> decide); }
    interface ScoreHook { void scored(Decision d, List<Double> values, Double[] scores, String source); }
    static volatile PosHook POS_HOOK;
    static volatile ScoreHook SCORE_HOOK;

    /** RlController with the three things deckbench's table needs from a bot controller, and the hand-overs to Forge's AI */
    static final class Ctl extends RlController {
        final StepSeat step;
        final FullSeat whole;
        final Table table;
        boolean started;
        int teamTargets, cmdTab, cmdForge;
        int reserveTurn = -1; // Player turn number, expires on our next turn.

        Ctl(Game game, Player p, LobbyPlayerAi lobby, StepSeat step, FullSeat whole, Table table) {
            super(game, p, lobby, whole != null ? whole : step, new RlController.Stats());
            this.step = step;
            this.whole = whole;
            this.table = table;
            this.plan = new deckbench.bridge.PlanChoices(table.plan(), table.seat(), game);
            hold = sa -> plan.holds(getPlayer(), sa);   // a plan's holds, and for every seat a spell that waits for attackers
        }

        final deckbench.bridge.PlanChoices plan;
        /** The deck plan corrects the answers of the live game only, not those of the lines the look-ahead tries. */
        boolean planned() { return plan.on() && !FullSeat.searching && !getGame().isSimulationCopy(); }

        @Override public boolean chooseTargetsFor(SpellAbility ability) {
            final boolean chosen = super.chooseTargetsFor(ability);
            if (chosen && planned()) { plan.retarget(getPlayer(), ability); }
            return chosen;
        }
        @Override public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> options, DelayedReveal reveal, SpellAbility sa, String title,
                                                                             boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
            final T answer = super.chooseSingleEntityForEffect(options, reveal, sa, title, isOptional, targetedPlayer, params);
            return planned() ? plan.entity(getPlayer(), options, answer, sa) : answer;
        }
        @Override public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                                           DelayedReveal reveal, String prompt, boolean isOptional, Player decider) {
            final Card answer = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, reveal, prompt, isOptional, decider);
            return planned() ? plan.fetch(getPlayer(), fetchList, answer, destination, origin) : answer;
        }
        @Override public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max,
                                                            DelayedReveal reveal, String prompt, Player decider) {
            final List<Card> answer = super.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, reveal, prompt, decider);
            return planned() ? plan.fetchAll(getPlayer(), fetchList, answer, destination, origin) : answer;
        }
        @Override public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional,
                                                                 Map<String, Object> params) {
            final CardCollectionView answer = super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
            if (answer == null || sourceList == null || !planned()) { return answer; }
            return new CardCollection(plan.fetchAll(getPlayer(), new ArrayList<>(sourceList), new ArrayList<>(answer), deckbench.bridge.PlanChoices.destination(sa), null));
        }
        @Override public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
            final CardCollectionView answer = super.choosePermanentsToSacrifice(sa, min, max, valid, message);
            return answer == null || !planned() ? answer : new CardCollection(plan.giveUp(getPlayer(), valid, answer, "sacrifices"));
        }
        @Override public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection valid, int min, int max, CardCollectionView visible) {
            final CardCollection answer = super.chooseCardsToDiscardFrom(p, sa, valid, min, max, visible);
            return answer == null || p != getPlayer() || !planned() ? answer : new CardCollection(plan.giveUp(getPlayer(), valid, answer, "discards"));
        }
        @Override public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
            final CardCollectionView answer = super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
            return answer == null || !planned() ? answer : new CardCollection(plan.giveUp(getPlayer(), getPlayer().getCardsIn(ZoneType.Hand), answer, "discards"));
        }

        void ensure() {
            if (!started) {
                started = true;
                if (whole != null) { whole.start(getGame(), this); } else { step.start(getGame(), this); }
                say(getGame(), getPlayer().getName() + " | seat " + table.seat() + " is the lab's bot, " + (whole != null
                        ? "the whole player with the look-ahead on; the lab's simple rules answer " + new java.util.TreeSet<>(aiTypes)
                        : "the step-action bot: lands, casts and attacks by the step model, keep by the keep model; the lab's simple rules answer " + new java.util.TreeSet<>(aiTypes)));
            }
        }

        @Override public Player chooseStartingPlayer(boolean isFirstGame) {
            return table.startingPlayer();
        }

        @Override public void declareAttackers(Player attacker, forge.game.combat.Combat combat) {
            declareAttackersNow(attacker, combat);
            settle(combat == null || !combat.getAttackers().isEmpty());
        }

        // ==== [FEAT2 11-27] play.ponder.holds: after a real decision, the table sleeps what is left of its pacing hold ====
        private void settle() { settle(true); }
        /** [HOLD 11-27] acting = the decision plays something the table shows; under -Dplay.ponder.read a pass runs on during a reading hold. */
        private void settle(boolean acting) {
            if (!FullSeat.searching && !getGame().isSimulationCopy()) { try { table.settleHold(acting); } catch (RuntimeException e) { /* never stops the game */ } }
        }
        @Override public void declareBlockers(Player defender, forge.game.combat.Combat combat) {
            declareBlockersNow(defender, combat);
            settle(combat == null || !combat.getAllBlockers().isEmpty());      // [HOLD 11-27] acting = blocks
        }
        // ==== end play.ponder.holds ====
        void declareAttackersNow(Player attacker, forge.game.combat.Combat combat) {
            super.declareAttackers(attacker, combat);
            if (planned()) { plan.attack(getPlayer(), combat); }
        }
        void declareBlockersNow(Player defender, forge.game.combat.Combat combat) { super.declareBlockers(defender, combat); }

        @Override public boolean mulliganKeepHand(Player first, int cardsToReturn) {
            ensure();
            return table.keepHand(() -> {
                final boolean agent = super.mulliganKeepHand(first, cardsToReturn);
                return planned() ? plan.keep(getPlayer(), cardsToReturn, agent) : agent;
            });
        }

        @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect re, SpellAbility effectSA, GameEntity affected, String question) {
            if (!FullSeat.searching && !getGame().isSimulationCopy()) { table.replacing(effectSA); }
            return super.confirmReplacementEffect(re, effectSA, affected, question);
        }

        @Override public boolean playChosenSpellAbility(SpellAbility sa) {
            final boolean real = !FullSeat.searching && !getGame().isSimulationCopy();
            final boolean cmd = real && sa != null && sa.getHostCard() != null && sa.getHostCard().isInZone(ZoneType.Command);
            if (!real) { return super.playChosenSpellAbility(sa); }
            table.casting(sa);
            final boolean played;
            try { played = super.playChosenSpellAbility(sa); }
            finally { table.casting(null); }
            if (played) {
                if (cmd) { if (fromForge) { cmdForge++; } else { cmdTab++; } }
                check(sa);
            }
            return played;
        }

        /** after the fact: a play of mine that targets my team mate or a permanent of the team mate */
        void check(SpellAbility sa) {
            try {
                final Player me = getPlayer();
                for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                    if (s.getTargets() == null) { continue; }
                    for (GameEntity e : s.getTargets().getTargetEntities()) {
                        final Player p = e instanceof Player ? (Player) e : e instanceof Card ? ((Card) e).getController() : null;
                        if (p != null && p != me && p.sameTeam(me)) {
                            teamTargets++;
                            say(getGame(), me.getName() + " | TEAM CHECK: " + sa.getHostCard().getName() + " targets the team mate's " + e);
                        }
                    }
                }
            } catch (RuntimeException e) {
                say(getGame(), "ERROR team check: " + e);
            }
        }

        boolean fromForge;      // [ENG2 11-14] always false now: Forge's AI never answers priority (kept for the command-zone counters)

        @Override public List<SpellAbility> chooseSpellAbilityToPlay() {
            ensure();
            final Game g = getGame();
            final Player me = getPlayer();
            if (FullSeat.searching || g.isSimulationCopy() || g.isGameOver()) { return super.chooseSpellAbilityToPlay(); }
            final PosHook h = POS_HOOK;      // [POS 11-27] position bank (PosLab): null unless a harness sets it
            if (h != null && !inHook) {
                inHook = true;
                try { return h.around(this, this::decide); } finally { inHook = false; settle(); }
            }
            List<SpellAbility> chosen = null;      // [HOLD 11-27] a pass (null / empty) is not acting
            try { chosen = decide(); return chosen; } finally { settle(chosen != null && !chosen.isEmpty()); }
        }
        private boolean inHook;

        List<SpellAbility> decide() {
            final Game g = getGame();
            final Player me = getPlayer();
            fromForge = false;
            final boolean own = StepSeat.ownMain(g, me);
            // [ENG2 11-14] our player answers every priority: no Forge's-AI fallback (it cast nothing in the count games)
            if (whole != null) { return super.chooseSpellAbilityToPlay(); }        // the whole player
            if (own) { return super.chooseSpellAbilityToPlay(); }                 // the step model, through the policy seam
            return null;                                                          // the step model plays only in my main phase
        }

        String summary() {
            final StringBuilder sb = new StringBuilder(getPlayer().getName()).append(" | SUMMARY seat ").append(table.seat());
            if (whole != null) {
                sb.append(" | ").append(whole.timing()).append(" | errors ").append(whole.errors).append(" | searches over the limit ").append(whole.trips).append(", fallback answers ").append(whole.fallbacks).append(", stuck ").append(whole.stuck).append(whole.degraded ? " (seat degraded to the step model)" : "")
                    .append(" | pod check moved ").append(whole.podFixed).append(" | targets moved off the team mate ")
                    .append(whole.teamMoved).append(", kept ").append(whole.teamKept);
            } else {
                sb.append(" | ").append(step.timing()).append(" | step-model decisions ").append(step.decisions).append(" (attacking combats ").append(step.attacks).append(", keeps ").append(step.keeps).append("), errors ").append(step.errors);
            }
            return sb.append(" | plays that targeted the team mate ").append(teamTargets).append(" | commander cast by the player ").append(cmdTab)
                .append(", by Forge's AI ").append(cmdForge).toString();
        }
    }

    /** the lab's own listener on the game: advice for human seats, team checks on attacks, the summary at the end */
    public static final class Watch {
        final Game game;
        final StepSeat pol;
        final java.util.Map<Player, Object> mem = new java.util.HashMap<>();
        String last = "";
        int teamAttacks, attacks;
        boolean done;

        Watch(Game game, StepSeat pol) { this.game = game; this.pol = pol; }

        Player human(forge.game.player.PlayerView v) {
            if (v == null) { return null; }
            for (Player p : game.getRegisteredPlayers()) {
                if (p.getView() == v) { return p.getController() instanceof forge.ai.PlayerControllerAi ? null : p; }
            }
            return null;
        }

        void advise(Player p) {
            if (!ADVICE || p == null || game.isGameOver() || Files.exists(ADVICE_OFF) || game.getPhaseHandler().getPlayerTurn() != p) { return; }
            final PhaseType ph = game.getPhaseHandler().getPhase();
            if (ph != PhaseType.MAIN1 && ph != PhaseType.MAIN2) { return; }
            try {
                // Rating their plays prices the spells in hand, and Forge asks whoever controls the player how to pay for
                // convoke: with the human in control, each rating put that question to them, though they were casting nothing.
                final List<List<Next.Alt>> rated = new ArrayList<>();
                p.runWithController(() -> rated.add(pol.rank(game, p, 0, mem.computeIfAbsent(p, k -> StepSeat.newMem()))),
                        new forge.ai.PlayerControllerAi(game, p, p.getOriginalLobbyPlayer()));
                final String s = "ADVICE for " + StepSeat.nm(p) + " | " + pol.where(game, p) + " | step model:" + StepSeat.show(rated.get(0), 5);
                if (!s.equals(last)) { last = s; say(game, s); }
            } catch (RuntimeException e) {
                say(game, "ERROR advice: " + e);
            }
        }

        // events fired inside a look-ahead line are not real: every handler ignores them
        @Subscribe public void phase(GameEventTurnPhase e) {
            if (!FullSeat.searching) { advise(human(e.playerTurn())); }
        }
        @Subscribe public void land(GameEventLandPlayed e) { if (!FullSeat.searching) { advise(human(e.player())); } }
        @Subscribe public void cast(GameEventSpellAbilityCast e) {
            if (FullSeat.searching) { return; }
            final Player turn = game.getPhaseHandler().getPlayerTurn();
            advise(turn == null ? null : human(turn.getView()));
        }

        /** every engine event fired while a look-ahead search runs (the bridge must keep each of them from the table) */
        long lineEvents;
        /** events the bot marks as simulated (Tab.simulating) that were fired OUTSIDE an unseen search: these would reach the table */
        long leaked;
        @Subscribe public void any(forge.game.event.GameEvent e) {
            if (FullSeat.searching) { lineEvents++; Reuse.event(game); Lines.work(); } else if (Tab.simulating(game)) { leaked++; }
        }
        /** [WINRATE 11-27] seats= benchmark: at every real turn start each seat must hold its own controller (ours = Ctl, the
         *  others the bridge's BotController = Forge's AI); a look-ahead line controller left behind would show up here */
        int seatChecks, seatWrong;
        @Subscribe public void turn(forge.game.event.GameEventTurnBegan e) {
            if (FullSeat.searching || game.isSimulationCopy()) { return; }
            for (Player p : game.getRegisteredPlayers()) {
                final PlayerController c = p.getController();
                seatChecks++;
                if (!(c instanceof Ctl) && !"deckbench.bridge.BotController".equals(c.getClass().getName())) {
                    seatWrong++;
                    say(game, "SEATCHECK wrong controller at seat " + p.getName() + ": " + c.getClass().getName());
                }
            }
        }

        @Subscribe public void attack(GameEventAttackersDeclared e) {
            if (FullSeat.searching) { return; }
            try {
                final Combat c = game.getCombat();
                if (c == null) { return; }
                for (Card a : c.getAttackers()) {
                    final Player by = a.getController(), at = c.getDefenderPlayerByAttacker(a);
                    if (!(by.getController() instanceof Ctl)) { continue; }
                    attacks++;
                    if (at != null && at != by && at.sameTeam(by)) {
                        teamAttacks++;
                        say(game, by.getName() + " | TEAM CHECK: " + a.getName() + " attacks the team mate " + StepSeat.nm(at));
                    }
                }
            } catch (RuntimeException ex) {
                say(game, "ERROR attack check: " + ex);
            }
        }

        @Subscribe public void over(GameEventGameOutcome e) {
            if (FullSeat.searching || done) { return; }
            done = true;
            final List<String> lines = new ArrayList<>();
            for (Player p : game.getRegisteredPlayers()) {
                if (p.getController() instanceof Ctl) { lines.add(((Ctl) p.getController()).summary()); }
            }
            for (String l : lines) { say(game, l); }
            final java.util.Set<Integer> teams = new java.util.TreeSet<>();
            for (Player p : game.getRegisteredPlayers()) { teams.add(p.getTeam()); }
            say(game, "SUMMARY | " + (teams.size() == 2 ? "2 against 2" : teams.size() + " teams (free-for-all)") + " | attackers declared by the lab's bots " + attacks + ", at the team mate " + teamAttacks + " | engine events inside look-ahead searches " + lineEvents + ", simulated events outside a search (must be 0) " + leaked + " | seat checks " + seatChecks + ", wrong controllers (must be 0) " + seatWrong + " | winner: " + e.winningPlayerName()
                + " | speed: " + Speed.summary() + " | reuse: " + Reuse.summary());
        }
    }
}

/**
 * [PLAY 2026-11-13] THE WHOLE LAB PLAYER AS A SEAT OF A WATCHED TABLE: every decision the adapter hands over goes to
 * {@link Tab#next} (keep / mulligan, land, casts, abilities, attacks, blocks, targets - who answers what is Tab's own
 * table, notes/rl/tabular.md 9.16), look-ahead included.
 *
 * The look-ahead plays lines in the live game and takes them back, so each answer is computed inside `unseen` (deckbench's
 * BotAgent.Table.unseen: no event, capture or GUI call leaves the engine while it runs). {@link #searching} is true for
 * that time: the lab's own listeners on the game (advice, checks) must ignore events then.
 *
 * TEAM MATE (deckbench is 2 against 2; the lab's player knows no teams and counts every other seat as an opponent):
 * a TARGET answer that points at the team mate or at a permanent the team mate controls is moved to the best-ranked
 * option that belongs to a real opponent, when there is one. Attacks cannot be declared at a team mate (the engine
 * offers opponents only); rl.play.TabAgent counts both after the fact.
 */
final class FullSeat implements Policy {
    public static volatile boolean searching;

    final Tab tab;
    final Consumer<String> out;
    final String name;
    final java.util.function.Function<Supplier<Next.Answer>, Next.Answer> unseen;
    int depth;
    public int errors, teamMoved, teamKept, podFixed;

    static String label(Decision d, int i) {
        if (i < 0 || i >= d.opts.size()) { return "?"; }
        final Decision.Opt o = d.opts.get(i);
        return o.k + (o.n == null ? "" : " " + o.n);
    }
    /** per decision type: count, total ns, max ns (top-level answers only) */
    public final Map<String, java.util.List<Long>> time = new TreeMap<>();

    /** unseen: runs the search it is given with the table blind and returns its answer */
    public FullSeat(String keys, String name, Consumer<String> out, java.util.function.Function<Supplier<Next.Answer>, Next.Answer> unseen) {
        final String k = (keys == null || keys.isEmpty() ? Tab.standing() : keys) + "+var=1+propose=0+tgt=99+filt=d";
        this.tab = new Tab(k);
        this.name = name;
        this.out = out;
        this.unseen = unseen;
    }

    public void start(Game game, RlController ctl) { tab.gameStart(game, ctl); }

    static Player owner(Object ref) {
        return ref instanceof Player ? (Player) ref : ref instanceof Card ? ((Card) ref).getController() : null;
    }

    /** the option belongs to my team mate (not to me) */
    static boolean mate(Player me, Decision.Opt o) {
        final Player p = owner(o.ref);
        return p != null && p != me && p.sameTeam(me);
    }

    int teamFix(Player me, Decision d, Next.Answer a) {
        final int idx = a.index;
        if (idx < 0 || idx >= d.opts.size() || !mate(me, d.opts.get(idx))) { return idx; }
        if (d.sa != null && (Pod.cls(d.sa) == Pod.HELP || OurAi.helpfulPublic(d.sa))) { return idx; }
        int to = -1;
        for (Next.Alt alt : a.ranked()) {                  // the player's own next-best target that is a real opponent's
            for (int i = 0; i < d.opts.size() && to < 0; i++) {
                final Decision.Opt o = d.opts.get(i);
                final Player p = owner(o.ref);
                if (p != null && p.isOpponentOf(me) && o.n != null && alt.what.contains(o.n)) { to = i; }
            }
            if (to >= 0) { break; }
        }
        for (int i = 0; i < d.opts.size() && to < 0; i++) {
            final Player p = owner(d.opts.get(i).ref);
            if (p != null && p.isOpponentOf(me)) { to = i; }
        }
        final String was = String.valueOf(d.opts.get(idx).n);
        if (to < 0) {
            teamKept++;
            out.accept(name + " | TEAM: the target " + was + " is the team mate's and no opponent's target is legal - kept");
            return idx;
        }
        teamMoved++;
        out.accept(name + " | TEAM: target moved from the team mate's " + was + " to the opponent's " + d.opts.get(to).n);
        return to;
    }

    public String where(Game game, Player me) {
        final StringBuilder sb = new StringBuilder("T").append(game.getPhaseHandler().getTurn()).append(' ').append(game.getPhaseHandler().getPhase()).append(" | ");
        for (Player p : game.getRegisteredPlayers()) {
            sb.append(p == me ? "[" + StepSeat.nm(p) + "]" : StepSeat.nm(p)).append(' ').append(p.hasLost() ? "out" : String.valueOf(p.getLife())).append("  ");
        }
        return sb.toString().trim();
    }

    // WATCHDOG (PLAY2 11-13): one answer may search for WATCH_MS (default 2500 ms). Over that, the search is made to end at
    // once: the game thread's line clock (Lines, the per-line limit of -Dftab.line.ms) is set to "expired", so the
    // line that runs and every later line of this search end at their next clock tick (a line ended by the clock is
    // discarded and its state put back by Lines itself). The search's answer is then not played for PRIORITY and ATTACK:
    // the step model's answer (StepSeat, the act= / ord= keys) is played instead. BLOCK / TARGET keep the search's answer.
    // Nothing switches to the older action model (Tab.acont is not touched). The clock is cleared when the answer is out.
    /** [CACHE 11-27] with the work budget (-Dplay.budget.events) the wall-clock watchdog is a safety net only: 8x longer, so a
     *  loaded PC does not change the bot's answers (it is the one wall clock left in self-play) */
    static final long WATCH_MS = BotConfig.CURRENT.watchMs();
    static java.lang.reflect.Field clockField;
    /** the line clock of the game thread searching now ([0] deadline, [1] expired flag; Lines.DL) */
    volatile long[] clock;
    static volatile FullSeat current;
    static volatile long startedAt;
    static Thread dog;
    volatile boolean tripped;
    public int trips, fallbacks, stuck;
    /** the answer played instead when a search ran over the limit (rl.play.TabAgent sets the step-model seat) */
    public Policy fallback;
    volatile boolean saidStuck;
    static final int DEGRADE = BotConfig.CURRENT.degradeLimit();
    public boolean degraded;

    static synchronized void watch() {
        if (dog != null || WATCH_MS <= 0) { return; }
        dog = new Thread(() -> {
            for (;;) {
                try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                final FullSeat f = current;
                final long t = startedAt;
                if (f != null && t != 0 && !f.tripped && System.nanoTime() - t > WATCH_MS * 1_000_000L) { f.trip(false); }
                if (f != null && t != 0 && f.tripped && !f.saidStuck && System.nanoTime() - t > 4 * WATCH_MS * 1_000_000L) {
                    f.saidStuck = true;
                    f.stuck++;
                    f.out.accept("STUCK " + f.name + ": the search did not end " + (3 * WATCH_MS / 1000.0) + " s after the limit. If the table stays frozen: close this window and start again with 'play_bot.bat' (the step bot).");
                }
            }
        }, "play-watchdog");
        dog.setDaemon(true);
        dog.start();
    }

    /** the game thread's line clock (call on the searching thread) */
    static long[] threadClock() {
        try {
            if (clockField == null) {
                final java.lang.reflect.Field f = Lines.class.getDeclaredField("DL");
                f.setAccessible(true);
                clockField = f;
            }
            return (long[]) ((ThreadLocal<?>) clockField.get(null)).get();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** over the limit: expire the line clock of the search (trip), or clear it when the answer is out (back) */
    void trip(boolean back) {
        final long[] c = clock;
        if (back) {
            if (c != null) { c[0] = 0; c[1] = 0; }
            tripped = false;
        } else if (!tripped) {
            tripped = true;
            trips++;
            if (c != null) { c[0] = System.nanoTime() - 1; }
            out.accept("WATCHDOG " + name + ": one answer has been searching for over " + WATCH_MS + " ms - its lines are ended now" + (c == null ? " (no line clock: the search runs on)" : ""));
        }
    }

    @Override
    public int choose(Player me, Game game, Decision d, RlController ctl) {
        if (depth > 0) { return tab.choose(me, game, d, ctl); }      // a question of my own seat inside a line
        if (Ponder.ON) {
            if (Ponder.active()) { return Ponder.at(this, me, game, d, ctl); }   // the decision a ponder was looking for
            final Integer hit = Ponder.take(game, me, d);
            if (hit != null) {
                out.accept(name + " | " + d.type + " answered from the ponder store: " + label(d, hit));
                return hit;
            }
        }
        if (fallbacks >= DEGRADE && "PRIORITY".equals(d.type) && fallback != null) {
            // this seat ran over the limit DEGRADE times in this game: its priority decisions go to the step model from here on
            if (!degraded) {
                degraded = true;
                out.accept("DEGRADED " + name + ": " + fallbacks + " searches over the limit in this game - the step model answers this seat's priority decisions from now on");
            }
            final long td = System.nanoTime();
            final int r = fallback.choose(me, game, d, ctl);
            if (DECLOG) { declog(me, game, d, null, System.nanoTime() - td, "degraded", 0, 0); }
            return r;
        }
        depth++;
        final boolean was = searching;
        searching = true;
        final long t0 = System.nanoTime();
        final long cutDecisions = Lines.DEC_CUT.get(1);
        final long cut0 = Lines.DEC_CUT.get(0), lto0 = Lines.LINE_TIMEOUTS.get();
        clock = threadClock();
        watch();
        current = this;
        startedAt = t0;
        Next.Answer a;
        boolean over = false;
        try {
            a = unseen.apply(() -> tab.next(me, game, d, ctl));
        } catch (RuntimeException | Error e) {
            errors++;
            final java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));
            out.accept("ERROR " + name + " " + d.type + ": " + sw.toString().replace("\r", "").replace("\n", " / "));
            return 0;
        } finally {
            startedAt = 0;
            current = null;
            over = tripped;
            trip(true);
            saidStuck = false;
            searching = was;
            depth--;
            OurAi.clearAiCache();     // [LEAK 11-27] drop Forge AiCache entries (they hold this Game) at the end of every search
        }
        final long ns = System.nanoTime() - t0;
        int idx = a.index;
        if (over) {
            // the search ran over the limit: its answer is not played. PRIORITY / ATTACK: the step model answers;
            // BLOCK / TARGET keep the answer of the cut search
            fallbacks++;
            final String what = d.type + " with " + (d.opts.size() - 1) + " options, " + a.alts.size() + " alternatives scored (" + a.kind + " " + a.what + ")";
            if (("PRIORITY".equals(d.type) || "ATTACK".equals(d.type)) && fallback != null) {
                idx = fallback.choose(me, game, d, ctl);
                time.computeIfAbsent(d.type, k -> new java.util.ArrayList<>()).add(System.nanoTime() - t0);
                Timings.record(me, game, d, System.nanoTime() - t0, cutDecisions, true, a.by);
                if (DECLOG) { declog(me, game, d, a, System.nanoTime() - t0, "fallback", Lines.DEC_CUT.get(0) - cut0, Lines.LINE_TIMEOUTS.get() - lto0); }
                out.accept("FALLBACK " + name + " | " + where(game, me) + " | " + what + ": the search took " + ns / 1_000_000 + " ms (limit " + WATCH_MS
                        + "): the step model's answer is played instead: " + label(d, idx));
                return idx;
            }
            out.accept("FALLBACK " + name + " | " + where(game, me) + " | " + what + ": the search took " + ns / 1_000_000 + " ms (limit " + WATCH_MS
                    + "): the answer of the cut search is kept");
        }
        time.computeIfAbsent(d.type, k -> new java.util.ArrayList<>()).add(ns);
        Timings.record(me, game, d, ns, cutDecisions, false, a.by);
        if (DECLOG) { declog(me, game, d, a, ns, over ? "cutkept" : a.by != null && a.by.startsWith("turn plan") ? "plan" : "search", Lines.DEC_CUT.get(0) - cut0, Lines.LINE_TIMEOUTS.get() - lto0); }
        if ("TARGET".equals(d.type)) { idx = teamFix(me, d, a); }
        final boolean trivial = "PRIORITY".equals(d.type) && "PASS".equals(a.kind) && a.alts.size() <= 1;
        if (a.first && !trivial) {
            String line = a.line(5);
            if (line.startsWith(" |")) { line = line.substring(2); }
            final boolean named = "ATTACK".equals(d.type) || "BLOCK".equals(d.type) || "TARGET".equals(d.type);      // line() names these itself
            out.accept(name + " | " + where(game, me) + " |" + (named ? "" : " " + d.type.toLowerCase(Locale.ROOT) + ":") + line
                    + String.format(Locale.ROOT, "  (%d ms)", ns / 1_000_000));
        }
        return idx;
    }

    /** "TYPE n mean ms max ms; ..." of this seat */
    public String timing() { return StepSeat.timing(time); }

    // [BENCH 11-26] -Dplay.declog=true: one machine-readable "DECLOG {json}" line per decision this seat answers (off by default);
    // cut = budget cuts (Lines.DEC_CUT[0]) inside the decision, lto = line clocks
    static final boolean DECLOG = Boolean.getBoolean("play.declog");
    void declog(Player me, Game game, Decision d, Next.Answer a, long ns, String how, long cut, long lto) {
        try {
            final PhaseHandler ph = game.getPhaseHandler();
            int mine = 0;
            final forge.game.card.CardCollectionView bf = game.getCardsIn(ZoneType.Battlefield);
            for (Card c : bf) { if (c.getController() == me) { mine++; } }
            // Report cumulative JVM counters here too. The benchmark may stop the bridge before shutdown statistics run.
            out.accept(String.format(Locale.ROOT, "DECLOG {\"seat\":\"%s\",\"kind\":\"%s\",\"ms\":%.1f,\"turn\":%d,\"phase\":\"%s\",\"perms\":%d,\"mine\":%d,\"hand\":%d,\"opts\":%d,\"alts\":%d,\"answer\":\"%s\",\"how\":\"%s\",\"cut\":%d,\"lto\":%d,\"manaCapsTotal\":%d,\"dependencyCapsTotal\":%d}",
                    name.replace("\"", "'"), d.type, ns / 1e6, ph.getTurn(), ph.getPhase(), bf.size(), mine, me.getCardsIn(ZoneType.Hand).size(),
                    d.opts == null ? 0 : d.opts.size(), a == null ? 0 : a.alts.size(), a == null ? "" : String.valueOf(a.kind).replace("\"", "'"), how, cut, lto,
                    Lines.MANA_CAPS.get(), Lines.DependencyBudget.CUTS.get()));
        } catch (RuntimeException e) {
            out.accept("DECLOG {\"error\":\"" + String.valueOf(e).replace("\"", "'") + "\"}");
        }
    }
}

/**
 * [PLAY 2026-11-13] THE STEP MODEL ALONE AS A SEAT (no look-ahead: nothing is tried in the live game, so nothing can leak
 * to a screen that watches the game). Lives in package rl.ftab (source under rl/play) only to reach Tab's package-level
 * step-model members (act2, mem2, planOne); nothing in rl/ftab is changed.
 *
 * Decides (no look-ahead, nothing is tried in the live game):
 *  - my own main phase with an empty stack: the land drop and the casts from my hand (Tab.planOne = the step model's
 *    next play with its order layer, land first);
 *  - my attacks: the step model's attack rows, one creature at a time until PASS scores best (the same rule as
 *    Tab.planAttack2, with the hand-over attack margin), each attacker's defender by the pod rules (Pod.defender);
 *    a declaration the engine refuses (must-attack etc.) goes to the lab's attack rule (OurAi);
 *  - keep / mulligan: the keep model k2 when the keys name one (keep=k2).
 * Every answer passes PodTab.fix last. Left to the lab's simple rules (OurAi): blocks, targets, activated abilities, instant-speed plays
 * outside my main phase, the commander when the step model passes, modes / costs / X / forced choices.
 * rank(): the scored candidates of the step for any seat, from that seat's own hand and the public zones - used for the
 * bot's reasoning line and for the advice to the human seat.
 */
final class StepSeat implements Policy {
    final Tab tab;
    final Consumer<String> out;
    final String name;
    public int errors, decisions;
    int turnSeen = -1, asks;
    public int attacks, keeps;
    Object atkCombat;
    java.util.Map<Integer, forge.game.GameEntity> atkPlan;

    public StepSeat(String keys, String name, Consumer<String> out) {
        final String k = (keys == null || keys.isEmpty() ? Tab.standing() : keys) + "+var=1+propose=0+tgt=99+filt=d";
        this.tab = new Tab(k);
        if (tab.act2 == null) { throw new IllegalStateException("the step model is not loaded: the keys need act=NAME"); }
        this.name = name;
        this.out = out;
    }

    /** call once the game exists with all its seats (before the seat's first decision) */
    public void start(Game game, RlController ctl) {
        tab.gameStart(game, ctl);
        ctl.aiTypes.addAll(java.util.Arrays.asList("MULLIGAN", "TARGET", "ATTACK", "BLOCK", "USE", "MODE", "CHOOSE", "AMOUNT", "X"));
        ctl.aiTypes.remove("PRIORITY");
        ctl.aiTypes.remove("ATTACK");
        if (tab.mmodel != null) { ctl.aiTypes.remove("MULLIGAN"); }
    }

    /** the step model's memory sees every real decision point of the seat (mem=1) */
    public void see(Game game, Player me) { tab.seeOnly(game, me); }

    /** the step model's attack declaration on the combat as it stands, without touching it: card id -> defender */
    java.util.Map<Integer, forge.game.GameEntity> planAttack(Player me, Game game, forge.game.combat.Combat combat) {
        final java.util.Map<Integer, forge.game.GameEntity> plan = new java.util.LinkedHashMap<>();
        final Act2Live.Pos q = Act3Live.pos(tab.act2, game, me, 0, tab.mem2, true);
        final List<Card> poss = new ArrayList<>(forge.game.combat.CombatUtil.getPossibleAttackers(me));
        for (int it = 0; it < 40; it++) {
            Card bc = null;
            forge.game.GameEntity bd = null;
            double bp = q.rows.pass();
            for (Card c : poss) {
                if (plan.containsKey(c.getId())) { continue; }
                final double p = q.p(Act2.ATTACK, c) - tab.attM;
                if (!(p > bp)) { continue; }
                forge.game.GameEntity def = null;
                if (tab.podOn(game)) {
                    def = Pod.defender(me, combat, c, poss);
                } else {
                    for (forge.game.GameEntity ge : combat.getDefenders()) {
                        if (ge instanceof Player && forge.game.combat.CombatUtil.canAttack(c, ge)
                                && (def == null || ((Player) ge).getLife() < ((Player) def).getLife())) { def = ge; }
                    }
                }
                if (def == null) { continue; }
                bp = p; bc = c; bd = def;
            }
            if (bc == null) { break; }
            plan.put(bc.getId(), bd);
            q.st.atts.add(q.attId(bc));
            q.st.phase = 1;
            q.rows = Act3Live.rows(tab.act2, q);
        }
        return plan;
    }

    int attack(Player me, Game game, Decision d) {
        final forge.game.combat.Combat combat = game.getCombat();
        if (combat == null || d.subj == null) { return 0; }
        if (combat != atkCombat) {
            atkCombat = combat;
            see(game, me);
            atkPlan = planAttack(me, game, combat);
            if (!atkPlan.isEmpty()) { attacks++; }
            final StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<Integer, forge.game.GameEntity> e : atkPlan.entrySet()) {
                final Card c = game.findById(e.getKey());
                sb.append(sb.length() == 0 ? "" : ", ").append(c == null ? "?" : c.getName()).append(" -> ")
                  .append(e.getValue() instanceof Player ? nm((Player) e.getValue()) : String.valueOf(e.getValue()));
            }
            out.accept(name + " | " + where(game, me) + " | attack (step model): " + (sb.length() == 0 ? "no attack" : sb));
        }
        final forge.game.GameEntity def = atkPlan.get(Integer.parseInt(d.subj));
        if (def == null) { return 0; }
        for (int i = 1; i < d.opts.size(); i++) {
            if (d.opts.get(i).ref == def) { return i; }
        }
        return 0;
    }

    public static boolean ownMain(Game game, Player me) {
        final PhaseHandler ph = game.getPhaseHandler();
        return ph.getPlayerTurn() == me && (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2)) && game.getStack().isEmpty();
    }

    /** the step model's scores for the seat's hand and command zone NOW: lands (while the land drop is free), casts, PASS; best first */
    public List<Next.Alt> rank(Game game, Player me, int mulls, Object mem) {
        final Act2Live.Pos q = Act3Live.pos(tab.act2, game, me, mulls, mem == null ? tab.mem2 : (Act2Live.Mem) mem, ownMain(game, me) && game.getPhaseHandler().is(PhaseType.MAIN1));
        final List<Next.Alt> r = new ArrayList<>();
        r.add(new Next.Alt("PASS", "", q.landStep ? q.rows.pass() : q.rows.stopCast(), null, null));
        final java.util.Set<String> seen = new java.util.HashSet<>();
        final List<Card> cards = new ArrayList<>(me.getCardsIn(ZoneType.Hand));
        try {
            for (Card c0 : me.getCommanders()) {
                final Card c = game.getCardState(c0);
                if (c != null && c.isInZone(ZoneType.Command) && !cards.contains(c)) { cards.add(c); }
            }
        } catch (RuntimeException e) { /* hand only */ }
        for (Card c : cards) {
            final boolean land = c.isLand();
            if (!seen.add(c.getName())) { continue; }
            if (land && !q.canLand) { continue; }
            final double p = q.p(land ? Act2.LAND : Act2.CAST, c);
            if (p < 0) { continue; }
            String note = null;
            if (c.isInZone(ZoneType.Command)) {
                boolean ok = false;
                for (SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
                    sa.setActivatingPlayer(me);
                    if (sa.isSpell() && sa.canPlay() && payable(sa, me)) { ok = true; break; }
                }
                if (!ok) { note = "cannot be cast now"; }
            } else {
                final SpellAbility sa = c.getFirstSpellAbility();
                if (!land && (sa == null || !sa.canPlay() || !payable(sa, me))) { note = "cannot be cast now"; }
            }
            r.add(new Next.Alt(land ? "PLAY LAND" : "CAST", c.getName(), p, null, note));
        }
        r.sort((u, w) -> Double.compare(w.score, u.score));
        return r;
    }

    /**
     * Forge's test payment still asks the payer's controller for convoke, improvise, waterbend, delve and assist. For a
     * human seat that controller is the table: advising would put "choose creature to tap for Convoke" in front of the
     * player at every advice. There the spell is taken as payable.
     */
    static boolean payable(SpellAbility sa, Player me) {
        if (!(me.getController() instanceof forge.ai.PlayerControllerAi)) {
            final Card h = sa.getHostCard();
            if (h.hasKeyword(Keyword.CONVOKE) || h.hasKeyword(Keyword.IMPROVISE) || h.hasKeyword(Keyword.DELVE) || h.hasKeyword(Keyword.ASSIST)
                    || sa.hasParam("TapCreaturesForMana") || (sa.getMaxWaterbend() != null && sa.getMaxWaterbend() > 0)) { return true; }
        }
        return forge.ai.ComputerUtilMana.canPayManaCost(sa, me, 0, false);
    }

    public static Object newMem() { return new Act2Live.Mem(); }

    public static String show(List<Next.Alt> alts, int n) {
        final StringBuilder sb = new StringBuilder();
        int k = 0;
        for (Next.Alt a : alts) {
            if (k == n) { sb.append(" (+").append(alts.size() - n).append(" more)"); break; }
            sb.append(' ').append(++k).append(". ").append(a.label()).append(String.format(Locale.ROOT, " %.2f", a.score));
            if (a.note != null) { sb.append(" (").append(a.note).append(')'); }
        }
        return sb.toString();
    }

    /** the seat's name (a human seat of deckbench has an empty player name: the lobby name then) */
    public static String nm(Player p) {
        String n = p.getName();
        if (n == null || n.isEmpty()) { n = p.getLobbyPlayer() == null ? null : p.getLobbyPlayer().getName(); }
        return n == null || n.isEmpty() ? "seat" + p.getGame().getRegisteredPlayers().indexOf(p) : n;
    }

    public String where(Game game, Player me) {
        final PhaseHandler ph = game.getPhaseHandler();
        final StringBuilder sb = new StringBuilder("T").append(ph.getTurn()).append(' ').append(ph.getPhase()).append(" | ");
        for (Player p : game.getRegisteredPlayers()) {
            sb.append(p == me ? "[" + nm(p) + "]" : nm(p)).append(' ').append(p.hasLost() ? "out" : String.valueOf(p.getLife())).append("  ");
        }
        return sb.toString().trim();
    }

    public final java.util.Map<String, List<Long>> times = new java.util.TreeMap<>();

    /** "PRIORITY n=.. mean=.. p95=.. max=.. ms; ..." over the decisions the step model answered */
    public String timing() { return timing(times); }

    /** decision times (ns) per kind -> "KIND n=.. mean=.. p95=.. max=.. ms; ..." */
    public static String timing(java.util.Map<String, List<Long>> times) {
        final StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, List<Long>> e : times.entrySet()) {
            final List<Long> v = new ArrayList<>(e.getValue());
            if (v.isEmpty()) { continue; }
            java.util.Collections.sort(v);
            long sum = 0;
            for (long x : v) { sum += x; }
            final long p95 = v.get(Math.min(v.size() - 1, (int) Math.ceil(0.95 * v.size()) - 1));
            sb.append(String.format(Locale.ROOT, "%s n=%d mean=%.1f p95=%.1f max=%.1f ms; ", e.getKey(), v.size(), sum / 1e6 / v.size(), p95 / 1e6, v.get(v.size() - 1) / 1e6));
        }
        return sb.toString().trim();
    }

    @Override
    public int choose(Player me, Game game, Decision d, RlController ctl) {
        final int n0 = decisions;
        final long t0 = System.nanoTime();
        try {
            return choose0(me, game, d, ctl);
        } finally {
            if (decisions > n0) {
                times.computeIfAbsent(d.type, k -> new ArrayList<>()).add(System.nanoTime() - t0);
            }
        }
    }

    int choose0(Player me, Game game, Decision d, RlController ctl) {
        if ("ATTACK".equals(d.type) || "MULLIGAN".equals(d.type)) {
            try {
                decisions++;
                if ("MULLIGAN".equals(d.type)) {
                    final Next.Answer a = tab.nextMulligan(me, d, ctl);
                    if (a.index == 0) { keeps++; }
                    out.accept(name + " | " + a.position + " | keep model: " + (a.index == 0 ? "KEEP" : "MULLIGAN"));
                    return a.index;
                }
                return attack(me, game, d);
            } catch (RuntimeException e) {
                errors++;
                out.accept("ERROR " + name + " step model (" + d.type + "): " + e);
                return 0;
            }
        }
        if (!"PRIORITY".equals(d.type) || !ownMain(game, me)) { return 0; }
        see(game, me);
        try {
            final int t = game.getPhaseHandler().getTurn();
            if (t != turnSeen) { turnSeen = t; asks = 0; }
            if (++asks > 40) { return 0; }
            decisions++;
            final List<Next.Alt> alts = rank(game, me, ctl.mulls, null);
            final SpellAbility sa = tab.planOne(me);
            int idx = 0;
            if (sa != null) {
                for (int i = 1; i < d.opts.size() && idx == 0; i++) {
                    if (d.opts.get(i).ref == sa) { idx = i; }
                }
                final Card h = sa.getHostCard();
                for (int i = 1; i < d.opts.size() && idx == 0 && h != null; i++) {
                    final Decision.Opt o = d.opts.get(i);
                    if (o.ref instanceof SpellAbility && ((SpellAbility) o.ref).getHostCard() == h
                            && (sa.isLandAbility() ? "land".equals(o.k) : "cast".equals(o.k))) { idx = i; }
                }
            }
            final boolean waits = sa == null && game.getPhaseHandler().is(PhaseType.MAIN1) && !alts.isEmpty()
                    && !"PASS".equals(alts.get(0).kind) && alts.get(0).note == null;
            final String act = idx == 0 ? "PASS" + (sa != null ? " (" + sa.getHostCard().getName() + " is not among the legal plays)"
                            : waits ? " (before combat an attack scores higher than this play: it waits for the second main phase)" : "")
                    : (sa.isLandAbility() ? "PLAY LAND " : "CAST ") + sa.getHostCard().getName();
            out.accept(name + " | " + where(game, me) + " | step model:" + show(alts, 5) + " -> " + act);
            return idx;
        } catch (RuntimeException e) {
            errors++;
            final java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));
            out.accept("ERROR " + name + " step model: " + sw.toString().replace("\r", "").replace("\n", " / "));
            return 0;
        }
    }
}

/**
 * [FORGE 2026-11-13] THE SEAM between the Forge game loop and whatever decides for a seat.
 *
 * A seat's decision reaches a Policy as (live game, deciding player, {@link Decision} = type + flat list of legal
 * options, the seat's {@link RlController}); the answer is an option index. It is called ON THE GAME THREAD of that
 * game and may block: an implementation is free to park the thread and batch requests of many game threads into one
 * model call. The game does not move while a seat waits, so the implementation may read anything from the game
 * (FOBS's tensor encoder reads `game` directly; `ObsEncoder.encode(game, me, d, ctl.mulls, ctl.withDeck)` gives JSON).
 * Read only what `me` may see.
 *
 * Implementations:
 *   Server.SlotPolicy  remote client over JSON lines (rl/forge/forge_env.py): the debug / reference path
 *   in-process         any class with a public constructor (String arg) or () that implements this interface, named in
 *                      a seat spec "java:pkg.Class[:arg]" (one instance per seat per game; share state through statics).
 *                      This is where a tensor-filling, model-calling policy lives (no Python in the loop).
 *   teacher            seat spec "teach[:Profile][:pkg.Class[:arg]]": Forge's AI plays the seat and every decision it
 *                      takes that the adapter can express is reported through {@link #observe} with the index the AI
 *                      chose, in the same enumeration a policy seat would be asked: rows for imitation.
 *   Policy.Rand / Policy.First   test policies
 *
 * Useful fields of the controller: ctl.seat (index in the game's seat list), ctl.slot, ctl.gameId, ctl.mulls,
 * ctl.withDeck (this decision's observation should carry the deck list: MULLIGAN), ctl.st (counters).
 * Lifecycle calls run on the game thread too.
 */
interface Policy {
    /** @return option index 0 .. d.opts.size()-1 (anything else is counted as bad_index and treated as 0) */
    int choose(Player me, Game game, Decision d, RlController ctl);

    /**
     * Teacher seats only: a decision Forge's AI just took, presented BEFORE its effect on the game, with the index of
     * the AI's answer among d.opts (-1 when the AI's answer is not one of the enumerated options: skip the row).
     */
    default void observe(Player me, Game game, Decision d, RlController ctl, int chosen) { }

    /** the seat's game begins (the controller exists, the game has not started) */
    default void gameStart(Game game, RlController ctl) { }

    /** the seat's game is over; winnerSeat = seat index of the winner or -1 (draw / aborted) */
    default void gameEnd(Game game, RlController ctl, int winnerSeat, boolean draw) { }

    /** always the first option that is not "pass" / "done" / "no attack" / "no block" when there is one */
    final class First implements Policy {
        @Override public int choose(Player me, Game game, Decision d, RlController ctl) {
            String k = d.opts.get(0).k;
            return d.opts.size() > 1 && ("pass".equals(k) || "done".equals(k) || "noattack".equals(k) || "noblock".equals(k)) ? 1 : 0;
        }
    }

    /** uniform over the options, from its own seeded stream (never the game's) */
    final class Rand implements Policy {
        private final java.util.Random r;
        public Rand(long seed) { r = new java.util.Random(seed); }
        public Rand(String seed) { this(seed == null || seed.isEmpty() ? 1L : Long.parseLong(seed)); }
        @Override public int choose(Player me, Game game, Decision d, RlController ctl) {
            return r.nextInt(d.opts.size());
        }
    }

    /** a policy from a seat spec tail "pkg.Class[:arg]" */
    static Policy load(String spec) {
        String cls = spec;
        String arg = null;
        int i = spec.indexOf(':');
        if (i >= 0) {
            cls = spec.substring(0, i);
            arg = spec.substring(i + 1);
        }
        try {
            Class<?> c = Class.forName(cls.contains(".") || cls.contains("$") ? cls : "Policy$" + cls);
            try {
                return (Policy) c.getConstructor(String.class).newInstance(arg);
            } catch (NoSuchMethodException e) {
                return (Policy) c.getConstructor().newInstance();
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("cannot build policy " + spec + ": " + e, e);
        }
    }
}
