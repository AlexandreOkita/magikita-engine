// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import forge.deck.*;
import forge.game.*;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.*;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.*;
import forge.ai.LobbyPlayerAi;
import java.util.*;

/** One match at a time. Applies the Team-Up procedures the engine can enforce: start order, first draw, clock, concession and score. */
public final class MatchSession implements AutoCloseable {
    public record CardEntry(String name, int count) {}
    /** art: the picture of each card in this seat's deck, by Forge name, sent by the site so the table needs no lookup per view. */
    /** plan: the deck's plan for the bots (DeckPlan), or null when the deck has none for its current list. */
    public record Seat(String name, boolean bot, List<CardEntry> main, List<String> commanders, Map<String, TableArt.Art> art, DeckPlan plan) {
        public Seat(String name, boolean bot, List<CardEntry> main, List<String> commanders) { this(name, bot, main, commanders, null, null); }
        public Seat(String name, boolean bot, List<CardEntry> main, List<String> commanders, Map<String, TableArt.Art> art) { this(name, bot, main, commanders, art, null); }
    }
    /** Steps where a seat wants priority with an empty stack, on its own turn and on other seats' turns. */
    public record Stops(Set<PhaseType> own, Set<PhaseType> others) {}
    private static final Stops DEFAULT_STOPS = new Stops(
        EnumSet.of(PhaseType.MAIN1, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.MAIN2),
        EnumSet.of(PhaseType.MAIN1, PhaseType.COMBAT_BEGIN, PhaseType.COMBAT_DECLARE_ATTACKERS, PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.END_OF_TURN));
    private static final int LOG_LINES = 120;
    private final HumanGui[] guis = new HumanGui[4];
    private final DecisionChannel[] channels = {new DecisionChannel(), new DecisionChannel(), new DecisionChannel(), new DecisionChannel()};
    /** The view of someone watching without a seat: only what all four players can see. Snapshots[SPECTATOR] holds it. */
    public static final int SPECTATOR = 4;
    private final String[] snapshots = {"{}", "{}", "{}", "{}", "{}"};
    private final Stops[] stops = {DEFAULT_STOPS, DEFAULT_STOPS, DEFAULT_STOPS, DEFAULT_STOPS};
    private final boolean[] passing = new boolean[4];
    /**
     * Pass until a moment, set from the keyboard: while one is set, every plain priority of the player's is passed, even when
     * they could play something, until the end step of the turn being played, the end step right before their own turn, or
     * the next spell or ability another player puts on the stack. The game stops there and the hold is used up. Their own
     * turn beginning ends the last two, so a hold never passes their own turn by. Other choices still ask.
     */
    public record Holds(boolean endOfTurn, boolean beforeTurn, boolean react) {
        static final Holds NONE = new Holds(false, false, false);
        boolean any() { return endOfTurn || beforeTurn || react; }
    }
    private final Holds[] holds = {Holds.NONE, Holds.NONE, Holds.NONE, Holds.NONE};
    /** The hold that kept the priority now in front of each seat, for the table to say so. */
    private final String[] heldFor = new String[4];
    private final Object holdLock = new Object();
    /** Like MTG Arena: priority passes by itself while this seat has nothing it can play. On unless the player turns it off. */
    private final boolean[] autoPass = new boolean[4];
    /** Per seat, the steps Forge's Undo may take back: only mana just made (ManaSteps). */
    private final ManaSteps[] manaSteps = { new ManaSteps(), new ManaSteps(), new ManaSteps(), new ManaSteps() };
    { Arrays.fill(autoPass, Boolean.parseBoolean(System.getProperty("deckbench.autoPass", "true"))); }
    private final PlayerControllerHuman[] humans = new PlayerControllerHuman[4];
    private final long[] lastSeen = new long[4];
    private volatile long absentMs;
    private volatile long botPaceMs;
    /**
     * The last thing a person did at the table: an answer, a pass, a read, a setting. Bots and a browser that only watches
     * do not count. With nobody acting for inactiveMs the table closes; the last INACTIVE_WARNING_MS of that are announced.
     */
    private volatile long lastAction = System.currentTimeMillis();
    private volatile long inactiveMs;
    static final long INACTIVE_WARNING_MS = 2 * 60_000;
    private static final long ABSENT_WARNING_MS = 30_000;
    /**
     * Reading a cast: the engine holds a new spell on the stack before anyone gets priority, so every other player can read
     * it. It goes on once each of them has acknowledged it or the time is up, and never while someone holds it for the table.
     * Zero turns it off, as on a developer's machine and in tests.
     */
    private volatile long readMs;
    /** A player whose browser has not read the table for this long no longer holds anyone up. */
    private static final long READ_AWAY_MS = 10_000;
    private final Object readLock = new Object();
    private Reading reading;
    private static final class Reading {
        final int item, seat;
        final long until, span;
        final boolean[] waiting = new boolean[4], acked = new boolean[4], held = new boolean[4];
        /** What each seat could respond with, by name. Private to that seat. */
        @SuppressWarnings("unchecked") final List<String>[] responses = new List[]{List.of(), List.of(), List.of(), List.of()};
        Reading(int item, int seat, long now, long span) { this.item = item; this.seat = seat; this.until = now + span; this.span = span; }
    }
    private final Game game;
    /** Development only: the bots' thinking for this match, or null when the reveal is off (always, outside the local bridge). */
    private final DevReveal.Log thoughts;
    Game game() { return game; }
    /** Going back to an earlier moment once the table agrees; see Rewinds. */
    private Rewinds rewinds;
    /** What going back restores besides the game: the table's turn counter, which the engine does not keep, and the save of that turn. */
    private record Saved(int tableTurn, int[] regularTurns, int lastTurnOwner, String turnSave) {}
    private volatile String status = "created";
    private volatile String failure;
    private volatile long lastLive;
    /** Something that happened at the table and may make a sound, for whoever is in `seat` (-1: the table). */
    public record Sound(int id, String kind, int seat) {}
    private final java.util.Deque<Sound> sounds = new java.util.ArrayDeque<>();
    /** The opening hands: who is deciding, who kept, and how many mulligans each took. Shown until the first turn. */
    public record Mulligan(int seat, String state, int mulligans) {}
    private final String[] mulliganState = new String[4];
    private final int[] mulliganCount = new int[4];
    private volatile boolean firstTurnBegan;
    /** The spell or ability a player is casting or activating right now, so a failure while casting knows its card. */
    private volatile forge.game.spellability.SpellAbility casting;
    private static final int MAX_SKIPPED = 30;
    /** Where incidents go: the server reports them to the site. */
    private volatile java.util.function.Consumer<Incident> incidents = incident -> {};
    public void onIncident(java.util.function.Consumer<Incident> sink) { incidents = sink; }
    private int skipped, sameSpot;
    private String lastSpot;
    private int soundIds;
    /** Spells and abilities that resolved; one leaving the stack without resolving was countered. */
    private final Set<Integer> resolvedSpells = new HashSet<>();
    /** The game's timestamp as each spell or ability finished resolving, with its card's name. A pump's boost keeps the
     *  timestamp it got while resolving, so the first entry at or after it names where the boost came from. */
    private final java.util.concurrent.ConcurrentSkipListMap<Long, String> resolvedAt = new java.util.concurrent.ConcurrentSkipListMap<>();
    /** Other players' spells and abilities striking a player's permanents; set once the game exists. */
    private Hits hits;
    private Explores explores;
    private Chain chain;
    /** The spell each seat let resolve, by its stack id: its priority passes while that spell is on top. -1 for none. */
    private final int[] letGo = {-1, -1, -1, -1};
    private final java.util.concurrent.atomic.AtomicBoolean trailingLive = new java.util.concurrent.atomic.AtomicBoolean();
    /**
     * How the room times the game. "none": no clock. "table": one clock for the table, minutes for the round, then overtime
     * (regulation 1l). "player": each human player's own clock of minutes, running only while that player has a question
     * open; at zero that player loses and their ally plays on. Bots have no clock.
     */
    public record Clock(String mode, int minutes, int overtime) {
        public static final Clock TABLE = new Clock("table", 60, 10);
        Clock checked() {
            if (mode == null || !Set.of("none", "table", "player").contains(mode)) throw new IllegalArgumentException("Invalid clock");
            if (!mode.equals("none") && (minutes < 1 || minutes > 600)) throw new IllegalArgumentException("Invalid clock minutes");
            if (mode.equals("table") && (overtime < 0 || overtime > 120)) throw new IllegalArgumentException("Invalid overtime");
            return this;
        }
    }
    /**
     * What the table plays. COMMANDER: 100-card decks, 2v2 with individual turns or one against one. SEALED: one against one
     * with Limited decks. GIANT: Two-Headed Giant with Limited decks, where Forge itself keeps the shared turn, life and combat.
     */
    public enum Mode {
        COMMANDER, SEALED, GIANT;
        static Mode of(String name) {
            if (name == null) return COMMANDER;
            for (Mode mode : values()) if (mode.key().equals(name)) return mode;
            throw new IllegalArgumentException("Invalid mode");
        }
        String key() { return name().toLowerCase(Locale.ROOT); }
        boolean limited() { return this != COMMANDER; }
    }
    private static final int LIMITED_MIN = 40, LIMITED_MAX = 250;
    private final Mode mode;
    private final List<Seat> seats;
    /** Each seat's card pictures, ready to look up by name. */
    private final List<TableArt.Deck> art;
    private final String clockMode;
    private final long roundMs, overtimeMs;
    /** Each seat's own clock in "player" mode: what is left, and whether it ran out. Changed only by tickClocks. */
    private final long[] clockLeft = new long[4];
    private final boolean[] timedOut = new boolean[4];
    /** Seats whose player left: Forge's AI plays them until the player takes the seat back. */
    private final boolean[] standIn = new boolean[4];
    private long clocksAt;
    // Start procedure (regulation 1e). -1 means not decided yet.
    private volatile String stage;
    private volatile int drawWinner = -1, startTeam = -1, startSeat = -1;
    private volatile boolean counterClockwise, directionChosen;
    // Clock and result (regulation 1l, 3). Times come from the first turn.
    private volatile long startedAt, overtimeAt;
    private volatile int firstTurnOwner = -1, lastTurnOwner = -1;
    private final Set<Integer> overtimeTurns = new HashSet<>();
    // The table's turn counter: how many regular turns the most advanced seat has begun. Extra turns do not count.
    private final int[] regularTurns = new int[4];
    private volatile int tableTurn;
    private volatile String endReason;
    private Thread engine;
    private boolean onEngine() { return Threads.current().onEngine(engine); }
    /**
     * What the history keeps of this game: every spell cast and land played by turn and seat, each seat's life at the start of
     * every turn, and the turn each seat was eliminated. Card names only, never player names. Sent once, when the game ends.
     */
    private final JsonArray plays = new JsonArray(), lives = new JsonArray();
    private final int[] lostOnTurn = new int[4];
    private static final int MAX_PLAYS = 3000, MAX_LIVES = 600;
    private volatile java.util.function.Consumer<String> results = json -> {};
    private final java.util.concurrent.atomic.AtomicBoolean reported = new java.util.concurrent.atomic.AtomicBoolean();
    public void onResult(java.util.function.Consumer<String> sink) { results = sink; }
    int players() { return seats.size(); }
    /** The turn being played, 0 before the first. */
    int turn() { return Math.max(0, game.getPhaseHandler().getTurn()); }
    public MatchSession(List<Seat> seats) { this(seats, Clock.TABLE); }
    public MatchSession(List<Seat> seats, Clock clock) { this(seats, clock, false); }
    /** forgeAi: this match's bot seats, and the bots standing in for players, are Forge's AI (the admin turned the lab bot off). */
    public MatchSession(List<Seat> seats, Clock clock, boolean forgeAi) {
        this(seats, clock, forgeAi, Mode.COMMANDER);
    }
    public MatchSession(List<Seat> seats, Clock clock, boolean forgeAi, Mode mode) {
        this(seats, clock == null ? Clock.TABLE : clock, forgeAi, seedForNextGame(), mode);
    }
    /** Tests can pin one shuffle without changing the benchmark seed sequence. */
    MatchSession(List<Seat> seats, Clock clock, boolean forgeAi, Long seed) { this(seats, clock, forgeAi, seed, Mode.COMMANDER); }
    MatchSession(List<Seat> seats, Clock clock, boolean forgeAi, Long seed, Mode mode) {
        this(seats, clock.checked().mode(), clock.minutes() * 60_000L, clock.overtime() * 60_000L, forgeAi, seed, mode);
    }
    /** For tests: times in milliseconds. In "player" mode roundMs is each player's clock. */
    MatchSession(List<Seat> seats, String clockMode, long roundMs, long overtimeMs) { this(seats, clockMode, roundMs, overtimeMs, false, seedForNextGame(), Mode.COMMANDER); }
    private MatchSession(List<Seat> seats, String clockMode, long roundMs, long overtimeMs, boolean forgeAi, Long gameSeed, Mode mode) {
        this.gameSeed = gameSeed; this.mode = mode;
        // Two-Headed Giant is two teams by definition.
        freeForAll = freeForAllDefault && !giant();
        // Before the game is created below: creating it seats the bots, each with this match's agent. The lab's agent knows
        // only Commander, so Limited bots are always Forge's own.
        if (forgeAi || mode.limited()) agent = null;
        this.seats = seats; art = seats == null ? List.of() : seats.stream().map(seat -> TableArt.index(seat.art())).toList(); this.clockMode = clockMode; this.roundMs = roundMs; this.overtimeMs = overtimeMs;
        Arrays.fill(clockLeft, roundMs);
        if (seats == null || (seats.size() != 4 && seats.size() != 2)) throw new IllegalArgumentException("Four seats, or two for one against one, required");
        if (mode == Mode.SEALED && seats.size() != 2) throw new IllegalArgumentException("Sealed requires two seats");
        if (giant() && seats.size() != 4) throw new IllegalArgumentException("Two-Headed Giant requires four seats");
        seatCount = seats.size();
        Arrays.fill(lastSeen, System.currentTimeMillis());
        // A Commander game's variant gives 40 life and the command zone, Two-Headed Giant's 30 shared life and 15 poison.
        Set<GameType> variants = switch (mode) {
            case COMMANDER -> EnumSet.of(GameType.Commander);
            case SEALED -> EnumSet.noneOf(GameType.class);
            case GIANT -> EnumSet.of(GameType.TwoHeadedGiant);
        };
        List<RegisteredPlayer> registered = new ArrayList<>();
        for (int i = 0; i < seats.size(); i++) {
            Seat seat = seats.get(i);
            if (seat.name() == null || seat.name().isBlank() || seat.name().length() > 32 || seat.main() == null || seat.commanders() == null
                || (mode.limited() ? !seat.commanders().isEmpty() : seat.commanders().isEmpty() || seat.commanders().size() > 2))
                throw new IllegalArgumentException("Invalid seat");
            Deck deck = new Deck("Seat " + i);
            int total = seat.commanders().size();
            // Every missing card is named at once, so one start attempt tells the players all they need to replace.
            var missing = new ArrayList<String>();
            for (CardEntry entry : seat.main()) {
                if (entry.count() < 1 || entry.count() > 100) throw new IllegalArgumentException("Invalid quantity");
                var card = resolveCard(entry.name());
                if (card == null) { missing.add(entry.name()); total += entry.count(); continue; }
                deck.getMain().add(card, entry.count()); total += entry.count();
            }
            for (String name : seat.commanders()) {
                var card = resolveCard(name);
                if (card == null) { missing.add(name); continue; }
                deck.getOrCreate(DeckSection.Commander).add(card);
            }
            if (!missing.isEmpty()) throw new DeckRefused(i, missing);
            if (mode.limited() && (total < LIMITED_MIN || total > LIMITED_MAX)) throw new IllegalArgumentException("Limited requires " + LIMITED_MIN + " to " + LIMITED_MAX + " cards");
            if (!mode.limited() && total != 100) throw new IllegalArgumentException("Commander requires 100 cards");
            // Forge's own partner rules have the last word, whatever the site's catalog says.
            if (seat.commanders().size() == 2 && !resolveCard(seat.commanders().get(0)).getRules().canBePartnerCommanders(resolveCard(seat.commanders().get(1)).getRules()))
                throw new IllegalArgumentException("These commanders cannot partner");
            var unsupported = deck.getValid().getRight();
            if (!unsupported.isEmpty()) throw new DeckRefused(i, unsupported.stream().map(card -> card.getName()).distinct().toList());
            var rp = mode.limited() ? RegisteredPlayer.forVariants(seats.size(), variants, deck, null, false, null, null) : RegisteredPlayer.forCommander(deck);
            rp.setTeamNumber(freeForAll ? i : i % 2);
            rp.setPlayer(seat.bot() ? botPlayer(seat.name(), i) : humanPlayer(seat.name(), i));
            registered.add(rp);
        }
        GameRules rules = new GameRules(mode.limited() ? GameType.Sealed : GameType.Commander);
        rules.setAppliedVariants(variants);
        // Forge's warning would show every human part of each bot's decklist before the game.
        rules.setWarnAboutAICards(false);
        // Team-Up keeps Forge's multiplayer free first mulligan, then London (regulation 1f).
        Match match = new Match(rules, registered, "DeckBench development");
        game = match.createGame();
        // Forge's own table tells each player's view its opponents and team here; a teammate's open hand depends on it (CR 810.5).
        if (mode.limited()) for (Player player : game.getPlayers()) player.updateOpponentsForView();
        explores = new Explores(game, this::seatOf, () -> unseen);
        int i = 0;
        for (Player player : game.getRegisteredPlayers()) {
            if (player.getController() instanceof PlayerControllerHuman human) {
                int seat = i;
                guis[i] = new HumanGui(human, channels[i], this::capture, this::captureLive, this::guiFailed, phase -> stopped(seat, phase), () -> passing[seat]);
                guis[i].cancelled = error -> incident("cancelled", error, casting == null ? null : casting.getHostCard().getName(), seat);
                human.setGui(guis[i].proxy());
                humans[i] = human;
                // Forge's own scan of what this player can use. The table lights only those cards and, while auto-pass is on, passes
                // when there are none. The pass is the bridge's, not Forge's: Forge's scan ignores mana sources that cost mana.
                human.getYieldController().setPref(FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, "true");
                guis[i].autoPassing = () -> autoPass[seat];
                guis[i].manaUndo = manaSteps[seat]::undoable;
                guis[i].holding = () -> holdsPriority(seat);
                guis[i].passingUntil = () -> passingUntil(seat) || lettingGo(seat);
                guis[i].unseen = () -> unseen;
                guis[i].shownOnTable = explores::showing;
                // [PAR 11-27] -Dplay.ponder=true: while this human holds priority, the bots may search their next decisions
                if (PONDER) channels[i].idle = done -> ponder(seat, human, done);
                if (PONDER_READ) { channels[i].gate = this::awaitRead; guis[i].gate = this::awaitRead; }      // [HOLD 11-27]
            }
            i++;
        }
        // Development only (FORGE_DEV_REVEAL=1): each bot's thinking and the bots' hands reach the table. Null when off.
        thoughts = DevReveal.open(game, game.getRegisteredPlayers().stream().map(Player::getName).toList(), this::captureLive);
        rewinds = new Rewinds(game, rewindTable());
        chain = new Chain(game);
        hits = new Hits(game, (seat, text, cards) -> { if (guis[seat] != null) guis[seat].announce(text, cards); }, seat -> game.getRegisteredPlayers().stream().skip(seat).findFirst().map(Player::getName).orElse("A player"));
        game.subscribeToEvents(new Object() {
            // Nothing a bot tries during an unseen search happened: no turn count, clock, sound, pacing, reading time or history.
            @com.google.common.eventbus.Subscribe public void turn(forge.game.event.GameEventTurnBegan event) { if (!unseen) turnBegan(seatOf(event.turnOwner())); }
            @com.google.common.eventbus.Subscribe public void phase(forge.game.event.GameEventTurnPhase event) { if (!unseen) { clockTick(); if (turnBeginning) saveTurn(); } }
            @com.google.common.eventbus.Subscribe public void any(forge.game.event.GameEvent event) {
                // "You win the game" wins it for the team: see TeamWins.
                if (event instanceof forge.game.event.GameEventGameOutcome) TeamWins.restore(game);
                if (unseen) unseenEvents.incrementAndGet(); else observed(event);
            }
            @com.google.common.eventbus.Subscribe public void resolved(forge.game.event.GameEventSpellResolved event) { if (!unseen) TeamWins.settle(game); }
            @com.google.common.eventbus.Subscribe public void priority(forge.game.event.GameEventPlayerPriority event) { if (!unseen) atPriority(); }
            @com.google.common.eventbus.Subscribe public void zone(forge.game.event.GameEventCardChangeZone event) { if (!unseen) rewinds.moved(event.from(), event.to()); }
        });
        engine = new Thread(() -> {
            try {
                status = "running";
                boolean goesOn = resumed != null;
                if (goesOn) resumeGame(); else runStartProcedure();
                if (gameSeed != null) forge.util.MyRandom.setRandom(new java.util.Random(gameSeed));      // shuffles and coin flips repeat
                try { if (goesOn) TurnSave.play(game); else match.startGame(game); }
                catch (RuntimeException broken) { keepPlaying(broken); }
                if (unseenSearches.get() > 0) System.out.println("play_unseen searches, events kept from the table, GUI calls kept from humans, views changed: " + Arrays.toString(unseenCounts()));
                // view() reads the status and snapshot under this lock. Publish them together so a
                // polling client cannot close a finished match before it sees the result.
                synchronized (this) {
                    if (!status.equals("running")) { return; }
                    status = "finished";
                    if (endReason == null) { endReason = "elimination"; }
                    capture();
                }
                reportResult();
            }
            catch (Throwable error) { fail(error); }
            finally { for (var channel : channels) channel.close(); }
        }, "forge-match");
        engine.setDaemon(true);
    }
    public void start() {
        for (int i = 0; i < seats.size(); i++) if (seats.get(i).bot()) {
            var plan = seats.get(i).plan();
            System.out.println("play_plan seat " + i + ": " + (plan == null ? "none" : plan.describe()));
        }
        Threads.current().start(engine);
    }
    /** The plan of the deck at this seat, or null. */
    public DeckPlan plan(int seat) { return seat >= 0 && seat < seats.size() ? seats.get(seat).plan() : null; }
    /**
     * Free-for-all for the matches created from now on: every seat is its own team, so the seat across the table is an opponent
     * and a concession takes out one seat. The start procedure, the clock and the table are unchanged, and the site still names
     * two teams. The default is the 2v2 Team-Up table.
     */
    public static void setFreeForAll(boolean on) { freeForAllDefault = on; }
    /** Benchmark runs (-Dplay.seed=N): the k-th game of this bridge (k from 0) draws the starting seat and shuffles from N + k,
     *  and publishes it as the property play.seed.game for the bot. Unset: SecureRandom, as in production. */
    private static final java.util.concurrent.atomic.AtomicLong seededGames = new java.util.concurrent.atomic.AtomicLong();
    private final Long gameSeed;
    private static Long seedForNextGame() {
        Long base = Long.getLong("play.seed");
        if (base == null) return null;
        long seed = base + seededGames.getAndIncrement();
        System.setProperty("play.seed.game", Long.toString(seed));
        return seed;
    }
    private static volatile boolean freeForAllDefault;
    private final boolean freeForAll;
    /** 4 for the 2v2 Team-Up table; 2 for one against one, where seat 0 is team A and seat 1 team B. */
    private final int seatCount;
    private boolean duel() { return seatCount == 2; }
    private boolean giant() { return mode == Mode.GIANT; }
    /** What takes turns: a seat, or in Two-Headed Giant a team, whose turns Forge gives to its two players in alternation. */
    private int side(int seat) { return giant() ? seat % 2 : seat; }
    /** The seats that leave together: a seat alone, or its whole team. */
    private List<Integer> teamSeats(int seat) { return freeForAll || duel() ? List.of(seat) : List.of(seat % 2, seat % 2 + 2); }
    /** What a team scored: the opponents it eliminated, or in Two-Headed Giant, where a team falls as one, that single win. */
    private int score(List<Player> players, int team) {
        int out = (lost(players, 1 - team) ? 1 : 0) + (lost(players, 3 - team) ? 1 : 0);
        return giant() ? Math.min(1, out) : out;
    }
    /** Whether the seat is in this game and has lost; a 1v1 game has no seats 2 and 3. */
    private static boolean lost(List<Player> players, int seat) { return seat < players.size() && players.get(seat).hasLost(); }
    /** Who plays the bot seats of the matches created from now on; null is Forge's AI. See {@link BotAgent}. */
    public static void setBotAgent(BotAgent agent) { botAgent = agent; }
    private static volatile BotAgent botAgent;
    /** Who plays this match's bot seats: the bridge's agent, or null (Forge's AI) when the site asked for it at the start. */
    private volatile BotAgent agent = botAgent;
    private forge.ai.LobbyPlayerAi botPlayer(String name, int seat) {
        return new LobbyPlayerAi(name, Set.of()) {
            private boolean seated;
            @Override public Player createIngamePlayer(Game created, int id) {
                Player player = super.createIngamePlayer(created, id);
                var table = botTable(player, seat);
                // Forge's AI copies the game to look ahead and builds the copy's players here too. Only the real game's seat goes to the agent.
                BotAgent agent = MatchSession.this.agent;
                PlayerController controller = agent == null || seated ? null : agent.controller(created, player, this, table);
                seated = true;
                player.dangerouslySetController(controller != null ? controller : new BotController(created, player, this, table));
                return player;
            }
        };
    }
    /** What a bot playing this seat may ask of the table. */
    private BotAgent.Table botTable(Player player, int seat) {
        return new BotAgent.Table() {
            private int castPoint = -1;
            @Override public int seat() { return seat; }
            @Override public Player startingPlayer() { return chosenStarter(); }
            @Override public boolean keepHand(java.util.function.BooleanSupplier ask) { return MatchSession.this.keepHand(player, ask); }
            @Override public void casting(forge.game.spellability.SpellAbility ability) {
                if (ability != null && !unseen) {
                    if (ability.getActivatingPlayer() == null) ability.setActivatingPlayer(player);
                    castPoint = rewinds.beforeCast(ability);
                } else if (ability == null && castPoint > 0) {
                    if (game.getStack().isEmpty()) rewinds.forget(castPoint);
                    castPoint = -1;
                }
                casting = ability;
            }
            @Override public void replacing(forge.game.spellability.SpellAbility effect) { commanderReplaced(effect); }
            @Override public <T> T unseen(java.util.function.Supplier<T> search) { return MatchSession.this.unseen(search); }
            @Override public DeckPlan plan() { return MatchSession.this.plan(seat); }
            @Override public void settleHold() { MatchSession.this.settleHold(); }
            @Override public void settleHold(boolean acting) { MatchSession.this.settleHold(acting); }
        };
    }
    /** A commander bound for its owner's hand or library, who is asked to put it in the command zone instead: it is shown struck before the answer. */
    private void commanderReplaced(forge.game.spellability.SpellAbility effect) {
        try {
            if (unseen || effect == null || effect.getReplacementEffect() == null || !effect.getReplacementEffect().hasParam("CommanderMoveReplacement")) return;
            if (effect.getReplacingObject(forge.game.ability.AbilityKey.OriginalParams) instanceof Map<?, ?> move
                && move.get(forge.game.ability.AbilityKey.Affected) instanceof Card card && move.get(forge.game.ability.AbilityKey.Destination) instanceof ZoneType to
                && move.get(forge.game.ability.AbilityKey.Origin) == ZoneType.Battlefield) hits.asking(card.getId(), to);
        } catch (RuntimeException ignored) { /* Pointing at a struck permanent is never worth stopping the game. */ }
    }
    private LobbyPlayerHuman humanPlayer(String name, int seat) {
        return new LobbyPlayerHuman(name, 0, 0) {
            @Override public Player createIngamePlayer(Game created, int id) {
                Player player = super.createIngamePlayer(created, id);
                LobbyPlayerHuman lobby = this;
                player.dangerouslySetController(new PlayerControllerHuman(created, player, lobby) {
                    // Forge's own draw only picks who is asked here; the Team-Up procedure already decided the answer.
                    @Override public Player chooseStartingPlayer(boolean isFirstGame) { return chosenStarter(); }
                    // Choosing between piles, Forge shows the chooser every card in both, and a look at a card exiled face
                    // down never ends. A face-down pile (Abstract Performance) stays secret: only its size is known.
                    private boolean choosingPile;
                    @Override public boolean chooseCardsPile(forge.game.spellability.SpellAbility sa, forge.game.card.CardCollectionView pile1, forge.game.card.CardCollectionView pile2, String faceUp) {
                        choosingPile = true;
                        try { return super.chooseCardsPile(sa, pile1, pile2, faceUp); } finally { choosingPile = false; }
                    }
                    @Override public void tempShowCards(Iterable<Card> cards) {
                        if (!choosingPile) { super.tempShowCards(cards); return; }
                        var faceUpCards = new ArrayList<Card>();
                        for (Card card : cards) if (!card.isFaceDown()) faceUpCards.add(card);
                        super.tempShowCards(faceUpCards);
                    }
                    // Looking at an opponent's hand to choose a card from it (Zara, Renegade Recruiter), Forge hands the whole hand
                    // over beside the cards that may be chosen, and the question lists only those. The hand is announced first,
                    // as any revealed hand is. With no choice to make Forge reveals it by itself; a searched library stays out.
                    private void showHand(DelayedReveal reveal, Collection<?> options, boolean asked) {
                        if (reveal == null || options.isEmpty() || !asked || !reveal.getZone().contains(ZoneType.Hand)) return;
                        var hand = new ArrayList<forge.game.card.CardView>();
                        for (var card : reveal.getCards()) if (card.getZone() == ZoneType.Hand) hand.add(card);
                        if (!hand.isEmpty()) reveal(hand, ZoneType.Hand, reveal.getOwner(), reveal.getMessagePrefix(), true);
                    }
                    @Override public <T extends forge.game.GameEntity> T chooseSingleEntityForEffect(forge.util.collect.FCollectionView<T> options, DelayedReveal reveal,
                            forge.game.spellability.SpellAbility sa, String title, boolean isOptional, Player targeted, Map<String, Object> params) {
                        showHand(reveal, options, isOptional || options.size() > 1);
                        return super.chooseSingleEntityForEffect(options, reveal, sa, title, isOptional, targeted, params);
                    }
                    @Override public <T extends forge.game.GameEntity> List<T> chooseEntitiesForEffect(forge.util.collect.FCollectionView<T> options, int min, int max, DelayedReveal reveal,
                            forge.game.spellability.SpellAbility sa, String title, Player targeted, Map<String, Object> params) {
                        showHand(reveal, options, true);
                        return super.chooseEntitiesForEffect(options, min, max, reveal, sa, title, targeted, params);
                    }
                    // Forge's London mulligan asks for the bottom cards as soon as the new seven are drawn, before the
                    // keep question. The player decides keep or mulligan on the full seven first; only a kept hand then
                    // chooses its bottom cards. A hand that can no longer be mulliganed is never asked, so it tucks at once.
                    @Override public forge.game.card.CardCollectionView tuckCardsViaMulligan(forge.game.card.CardCollectionView hand, int cardsToReturn) {
                        return cardsToReturn > hand.size() ? super.tuckCardsViaMulligan(hand, cardsToReturn) : new forge.game.card.CardCollection();
                    }
                    @Override public boolean mulliganKeepHand(Player first, int cardsToReturn) {
                        return keepHand(getPlayer(), () -> {
                            boolean keep = super.mulliganKeepHand(first, cardsToReturn);
                            if (keep && cardsToReturn > 0) {
                                var hand = new forge.game.card.CardCollection(getPlayer().getCardsIn(ZoneType.Hand));
                                for (Card card : super.tuckCardsViaMulligan(hand, cardsToReturn)) getGame().getAction().moveToLibrary(card, -1, null);
                            }
                            return keep;
                        });
                    }
                    // Forge tells every other player the color a mana ability made (Arcane Signet, Commander's Sphere) and
                    // treats that as hidden information coming out, which ends the activator's undo history: their mana
                    // could no longer be undone as a land's can. The color is public, so it goes to the log only.
                    @Override public void notifyOfValue(forge.game.spellability.SpellAbility sa, forge.game.GameObject target, String value) {
                        String pick = PlayerPick.told(sa, getPlayer());
                        if (sa == null || !sa.isManaAbility()) { super.notifyOfValue(sa, target, pick == null ? value : pick); return; }
                        getGame().fireEvent(new forge.game.event.GameEventAddLog(GameLogEntryType.LAND, forge.util.MessageUtil.formatNotificationMessage(sa, getPlayer(), target, value)));
                    }
                    @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect replacement, forge.game.spellability.SpellAbility effect, forge.game.GameEntity affected, String question) {
                        commanderReplaced(effect);
                        return super.confirmReplacementEffect(replacement, effect, affected, question);
                    }
                    // A commander already in a graveyard or exile: while its owner is asked, the table shows it nowhere.
                    @Override public boolean confirmAction(forge.game.spellability.SpellAbility sa, forge.game.player.PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
                        boolean placing = mode == forge.game.player.PlayerActionConfirmMode.ChangeZoneToAltDestination && sa != null && sa.getHostCard() != null;
                        if (placing) hits.asking(sa.getHostCard().getId(), sa.getHostCard().getZone().getZoneType());
                        boolean agreed = super.confirmAction(sa, mode, message, options, cardToShow, params);
                        if (placing && !agreed) hits.settled(sa.getHostCard().getId());
                        return agreed;
                    }
                    @Override public boolean playChosenSpellAbility(forge.game.spellability.SpellAbility sa) {
                        int point = rewinds.beforeCast(sa); casting = sa; boolean played = super.playChosenSpellAbility(sa); casting = null;
                        if (!played) { rewinds.forget(point); if (!sa.isManaAbility()) manaSteps[seat].cancelled(); }
                        return played;
                    }
                    // A rewind the table agreed on while this player was being asked: the prompt was released for it, and once
                    // the game is back, nothing is chosen and Forge asks whoever has priority at that moment.
                    @Override public List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay() {
                        if (rewinds.goBackIfAgreed()) { manaSteps[seat].reset(); return List.of(); }
                        var chosen = super.chooseSpellAbilityToPlay();
                        if (rewinds.goBackIfAgreed()) { manaSteps[seat].reset(); return List.of(); }
                        // Forge answers null for a pass and an empty list once it has undone the last step.
                        if (chosen == null) manaSteps[seat].reset();
                        else if (chosen.isEmpty()) { for (int more = manaSteps[seat].undone(); more > 0; more--) getGame().getUndoManager().undo(getGame()); }
                        else manaSteps[seat].chose(chosen.stream().allMatch(forge.game.spellability.SpellAbility::isManaAbility));
                        return chosen;
                    }
                });
                return player;
            }
        };
    }
    /**
     * True while a bot's agent tries plays in the live game and takes them back (BotAgent.Table.unseen). The table stays as it
     * was published before the search: events are not forwarded, nothing is captured and the human GUIs hear nothing.
     */
    private volatile boolean unseen;
    private int unseenDepth;
    private final java.util.concurrent.atomic.AtomicLong unseenSearches = new java.util.concurrent.atomic.AtomicLong(), unseenEvents = new java.util.concurrent.atomic.AtomicLong(), unseenChanged = new java.util.concurrent.atomic.AtomicLong();
    private static final boolean CHECK_UNSEEN = Boolean.getBoolean("deckbench.checkUnseen");
    static final boolean PONDER = rl.play.BotConfig.CURRENT.ponderEnabled();
    // ==== [FEAT2 11-27] -Dplay.ponder.holds=true: the pacing hold overlaps the next bot decision's search ====
    static final boolean PONDER_HOLDS = rl.play.BotConfig.CURRENT.on("play.ponder.holds");
    private volatile long holdUntil;
    static final java.util.concurrent.atomic.AtomicLongArray HOLD_N = new java.util.concurrent.atomic.AtomicLongArray(3);   // settled, fully covered by the search, ms slept
    /** On the engine thread, after a bot decision: sleep what is left of a pending hold. */
    private void settleHold() { settleHold(true); }
    private void settleHold(boolean acting) {
        if (unseen) return;
        // [HOLD 11-27] play.ponder.read: a pass, an empty attack or block shows nothing, so it runs on under a reading hold that
        // is not over yet; a play waits for the hold to end (the table shows the spell for its reading time), then its pacing.
        Reading w = deferred;
        if (w != null) {
            if (acting) awaitRead();
            else if (readDone(w, System.currentTimeMillis())) finishRead(w);
            else return;
        }
        long until = holdUntil;
        if (!(PONDER_HOLDS || PONDER_READ) || until <= 0) return;
        holdUntil = 0;
        long left = until - System.currentTimeMillis();
        HOLD_N.incrementAndGet(0);
        if (left <= 0) HOLD_N.incrementAndGet(1);
        if (left > 0) {
            HOLD_N.addAndGet(2, left);
            try { Threads.current().sleep(left); } catch (InterruptedException closing) { Thread.currentThread().interrupt(); }
        }
        System.out.println("HOLDPONDER left_ms=" + Math.max(0, left) + " settled/covered/slept_ms " + HOLD_N);
    }
    // ==== end play.ponder.holds ====
    // ==== [HOLD 11-27] -Dplay.ponder.read=true: the reading hold after a bot's spell is a deadline, not a sleep in the cast event ====
    // The cast publishes the table (the spell on the stack, the reading window) and the engine thread moves on: the next bot
    // decisions search during the hold. Until the hold is over the table's picture is frozen: no capture, no new sound, no
    // human prompt, notice or reveal, and pacing holds of events in between start only when it ends. A bot's play (settleHold
    // acting), a human's prompt (DecisionChannel.gate), a notice (HumanGui.gate) or a new spell to read wait for the hold.
    static final boolean PONDER_READ = rl.play.BotConfig.CURRENT.on("play.ponder.read");
    private volatile Reading deferred;
    private volatile int soundFence;
    private long pauseAfterRead;
    static final java.util.concurrent.atomic.AtomicLongArray READ_N = new java.util.concurrent.atomic.AtomicLongArray(3);   // deferred windows, ends that had to wait, ms waited
    private boolean frozen() { return deferred != null && status.equals("running"); }
    /** Blocks until the deferred reading window is over (humans acked, held released or time up), then ends it. Any thread but an unseen search. */
    void awaitRead() {
        Reading w = deferred;
        if (w == null || unseen) return;
        long t0 = System.currentTimeMillis();
        try {
            synchronized (readLock) {
                while (deferred == w && status.equals("running") && !readDone(w, System.currentTimeMillis())) Threads.current().waitOn(readLock, 50);
            }
        } catch (InterruptedException closing) { Thread.currentThread().interrupt(); }
        long waited = System.currentTimeMillis() - t0;
        if (waited > 0) { READ_N.incrementAndGet(1); READ_N.addAndGet(2, waited); }
        finishRead(w);
    }
    private void finishRead(Reading w) {
        long now = System.currentTimeMillis(), pause;
        synchronized (readLock) {
            if (deferred != w) return;
            deferred = null;
            if (reading == w) reading = null;
            readLock.notifyAll();
            pause = pauseAfterRead; pauseAfterRead = 0;
        }
        if (pause > 0) {
            // the pacing of what happened under the hold starts when the table shows it, now
            holdUntil = Math.max(holdUntil, now + pause);
        }
        try { capture(); } catch (RuntimeException raced) { /* the next event or decision captures again */ }
    }
    // ==== end play.ponder.read ====
    /** [PAR 11-27] The human at seat waits at a plain priority stop: let the bot agent use the time, unseen, until done. */
    private void ponder(int seat, PlayerControllerHuman human, java.util.function.BooleanSupplier done) {
        BotAgent a = agent;
        if (a == null || !status.equals("running") || !firstTurnBegan || unseen || game.isGameOver()) return;
        if (!(human.getInputQueue().getInput() instanceof forge.gamemodes.match.input.InputPassPriority)) return;
        if (game.getPhaseHandler().getPriorityPlayer() != human.getPlayer()) return;
        // The search looks for a bot's next decision: with nobody but people left to play, it only holds up the engine.
        if (!botPlaying()) return;
        unseen(() -> { a.ponder(game, seat, done); return null; });
    }
    private boolean botPlaying() {
        var players = new ArrayList<>(game.getRegisteredPlayers());
        for (int seat = 0; seat < seatCount; seat++) if (playedByBot(seat) && !players.get(seat).hasLost()) return true;
        return false;
    }
    private <T> T unseen(java.util.function.Supplier<T> search) {
        String[] before = null;
        // Taking the lock lets a capture or a concession that is under way finish before the first trial play.
        synchronized (this) {
            if (unseenDepth == 0 && CHECK_UNSEEN) { capture(); before = snapshots.clone(); }
            unseenDepth++; unseen = true;
        }
        try { return search.get(); }
        finally {
            synchronized (this) {
                if (--unseenDepth == 0) {
                    unseen = false; unseenSearches.incrementAndGet();
                    // Development check: a search that took everything back leaves every seat's view as it was.
                    if (before != null) { capture(); if (!Arrays.equals(before, snapshots)) { unseenChanged.incrementAndGet(); System.out.println("play_unseen_changed " + firstDifference(before, snapshots)); } }
                    notifyAll();
                }
            }
        }
    }
    private static String firstDifference(String[] before, String[] after) {
        for (int seat = 0; seat < before.length; seat++) {
            String a = before[seat], b = after[seat];
            if (a.equals(b)) continue;
            int at = 0;
            while (at < a.length() && at < b.length() && a.charAt(at) == b.charAt(at)) at++;
            return "seat " + seat + " at " + at + ": " + a.substring(Math.max(0, at - 80), Math.min(a.length(), at + 60)) + " => " + b.substring(Math.max(0, at - 80), Math.min(b.length(), at + 60));
        }
        return "";
    }
    /** Unseen searches so far, the engine events they kept from the table, the GUI calls they kept from the humans, and the searches that left a view changed (counted only with -Ddeckbench.checkUnseen=true). */
    public long[] unseenCounts() {
        long calls = 0;
        for (var gui : guis) if (gui != null) calls += gui.unseenCalls.get();
        return new long[]{unseenSearches.get(), unseenEvents.get(), calls, unseenChanged.get()};
    }
    public void setBotPace(long ms) { botPaceMs = ms; }
    public void setReadTime(long ms) { readMs = ms; }
    /** Each priority, on the engine thread: Rewinds marks moments, and holds the game while the table answers a request. */
    private void atPriority() {
        if (!firstTurnBegan || !status.equals("running")) return;
        returnSeats();
        try { rewinds.priority(); }
        catch (RuntimeException failed) { incident("rewind", failed, null, null); }
        // Going back puts back the controllers of that moment too.
        returnSeats();
    }
    /**
     * Forge lends a seat to its AI for a moment to work out what the player can pay for. At a priority no loan is open, so one
     * still there was left behind and would play the seat for good: the seat goes back to whoever plays it.
     */
    private void returnSeats() {
        int seat = 0;
        for (Player player : game.getRegisteredPlayers()) {
            try {
                var loans = (Map<Long, org.apache.commons.lang3.tuple.Pair<Player, PlayerController>>) CONTROLLED_BY.get(player);
                for (var loan : new ArrayList<>(loans.entrySet())) {
                    if (loan.getValue().getKey() != player || !(loan.getValue().getValue() instanceof forge.ai.PlayerControllerAi)) continue;
                    player.removeController(loan.getKey(), false);
                    incident("seat", new IllegalStateException("An AI was left on this seat: " + loan.getValue().getValue().getClass().getName()), null, seat);
                }
            } catch (IllegalAccessException unreadable) { throw new IllegalStateException(unreadable); }
            seat++;
        }
    }
    private static final java.lang.reflect.Field CONTROLLED_BY;
    static {
        try { CONTROLLED_BY = Player.class.getDeclaredField("controlledBy"); CONTROLLED_BY.setAccessible(true); }
        catch (NoSuchFieldException renamed) { throw new ExceptionInInitializerError(renamed); }
    }
    private Rewinds.Table rewindTable() {
        return new Rewinds.Table() {
            @Override public boolean person(int seat) {
                return seat >= 0 && seat < seatCount && !playedByBot(seat) && !new ArrayList<>(game.getRegisteredPlayers()).get(seat).hasLost();
            }
            @Override public boolean present(int seat, long now) { return !absent(seat, now, READ_AWAY_MS); }
            @Override public Object save() { return new Saved(tableTurn, regularTurns.clone(), lastTurnOwner, turnSave); }
            @Override public void released() { for (var gui : guis) if (gui != null) gui.passNow(); }
            @Override public void rewound(Rewinds.Point point, int asker) {
                if (point.saved() instanceof Saved saved) {
                    System.arraycopy(saved.regularTurns(), 0, regularTurns, 0, 4);
                    tableTurn = saved.tableTurn(); lastTurnOwner = saved.lastTurnOwner();
                    // The last save may be of a turn that never came.
                    if (turnSaves != null && saved.turnSave() != null) turnSaves.accept(turnSave = saved.turnSave());
                }
                // Passing until a moment was set for a game that no longer happened.
                Arrays.fill(passing, false);
                Arrays.fill(letGo, -1);
                chain.clear();
                String who = asker >= 0 && asker < seatCount ? seats.get(asker).name() : "A player";
                String label = point.label().isEmpty() ? point.label() : Character.toLowerCase(point.label().charAt(0)) + point.label().substring(1);
                for (int seat = 0; seat < seatCount; seat++) if (guis[seat] != null)
                    guis[seat].announce("Back to " + label + ": " + (seat == asker ? "you" : who) + " asked and the table agreed.", List.of());
                capture();
            }
            @Override public void changed() { captureLive(); }
        };
    }
    /** A seat asks to go back to a point ("ask"), answers the open request ("accept", "decline"), or takes its own back ("withdraw"). */
    public void rewind(int seat, String action, Integer point) {
        channel(seat);
        if (!status.equals("running") || !firstTurnBegan) throw new IllegalStateException("The game is not running");
        long now = System.currentTimeMillis();
        if (action.equals("ask")) {
            if (point == null) throw new IllegalArgumentException("Which moment?");
            rewinds.ask(seat, point, now);
        } else rewinds.answer(seat, action, now);
    }
    private boolean copied(int item) {
        for (SpellAbilityStackInstance entry : game.getStack()) if (entry.getId() == item) return entry.getSpellAbility().isCopied();
        return false;
    }
    /**
     * Holds the engine on a spell that was just cast until the other players have read it. Only players at the table count:
     * the caster, bots, seats already out of the game and browsers that went quiet are not waited for. True when it held.
     */
    private boolean readCast(int item, int caster) {
        long ms = readMs, now = System.currentTimeMillis();
        if (ms <= 0 || !status.equals("running") || caster < 0) return false;
        var players = new ArrayList<>(game.getRegisteredPlayers());
        var window = new Reading(item, caster, now, ms);
        boolean anyone = false;
        for (int seat = 0; seat < seatCount; seat++) {
            window.waiting[seat] = seat != caster && !playedByBot(seat) && !players.get(seat).hasLost() && !absent(seat, now, READ_AWAY_MS);
            anyone |= window.waiting[seat];
        }
        if (!anyone) return false;
        // Whoever could respond is asked that from the first moment, not after the reading: the question never changes on them.
        for (int seat = 0; seat < seatCount; seat++) if (window.waiting[seat] && guis[seat] != null && !passing[seat] && !passingUntil(seat)) {
            try { window.responses[seat] = guis[seat].responses(); }
            catch (RuntimeException failed) { System.err.println("Responses unknown: " + failed); }
        }
        // [HOLD 11-27] play.ponder.read: publish the spell and its window, then let the engine move on (see awaitRead)
        if (PONDER_READ && agent != null) {
            awaitRead();      // a spell cast while an earlier one is still being read (cast during a resolution): read in turn
            synchronized (readLock) { reading = window; }
            try { capture(); } catch (RuntimeException raced) { /* the next capture shows it */ }
            synchronized (sounds) { soundFence = soundIds; }
            deferred = window;
            READ_N.incrementAndGet(0);
            return true;
        }
        synchronized (readLock) { reading = window; }
        try {
            capture();
            synchronized (readLock) {
                while (status.equals("running") && !readDone(window, System.currentTimeMillis())) Threads.current().waitOn(readLock, 100);
            }
        } catch (InterruptedException closing) { Thread.currentThread().interrupt(); }
        finally {
            synchronized (readLock) { if (reading == window) reading = null; readLock.notifyAll(); }
            captureLive();
        }
        return true;
    }
    private boolean readDone(Reading window, long now) {
        boolean held = false, read = true;
        for (int seat = 0; seat < seatCount; seat++) {
            boolean here = !playedByBot(seat) && !absent(seat, now, READ_AWAY_MS);
            if (window.held[seat] && here) held = true;
            if (window.waiting[seat] && here && !window.acked[seat]) read = false;
        }
        return !held && (read || now >= window.until);
    }
    /**
     * A player's answer to the spell being read: "ack" has read it, "hold" keeps it up for the whole table with no time limit,
     * "release" lets it go, "pass" has read it and lets it resolve: that seat's next priority passes while the spell is on top
     * of the stack. A pass also counts once the window is over. Anyone at the table may hold, the caster too. A stale item (the window already moved on) is refused.
     */
    public void read(int seat, int item, String action) {
        channel(seat);
        if (action.equals("pass")) { letGo(seat, item); return; }
        synchronized (readLock) {
            if (reading == null || reading.item != item) throw new IllegalStateException("Nothing to read");
            switch (action) {
                case "ack" -> reading.acked[seat] = true;
                case "hold" -> reading.held[seat] = true;
                case "release" -> { reading.held[seat] = false; reading.acked[seat] = true; }
                default -> throw new IllegalArgumentException("Unknown read action");
            }
            readLock.notifyAll();
        }
        captureLive();
    }
    private void letGo(int seat, int item) {
        if (topOfStack() != item) throw new IllegalStateException("Nothing to read");
        letGo[seat] = item;
        synchronized (readLock) {
            if (reading != null && reading.item == item) { reading.held[seat] = false; reading.acked[seat] = true; readLock.notifyAll(); }
        }
        if (guis[seat] != null) guis[seat].passNow();
        captureLive();
    }
    private int topOfStack() { for (var entry : game.getStack()) return entry.getId(); return -1; }
    /** Whether this seat let the spell now on top of the stack resolve. Anything put on top of it ends that: the player is asked again. */
    private boolean lettingGo(int seat) {
        if (letGo[seat] < 0) return false;
        if (letGo[seat] == topOfStack()) return true;
        letGo[seat] = -1;
        return false;
    }
    private JsonObject readingJson(long now, int viewer) {
        synchronized (readLock) {
            if (reading == null) return null;
            if (reading == deferred && readDone(reading, now)) return null;      // [HOLD] over for the players, the engine has not come back to it yet
            JsonObject out = new JsonObject();
            out.addProperty("item", reading.item);
            out.addProperty("seat", reading.seat);
            out.addProperty("remainingMs", Math.max(0, reading.until - now));
            out.addProperty("totalMs", reading.span);
            JsonArray waiting = new JsonArray(), acked = new JsonArray(), held = new JsonArray();
            for (int seat = 0; seat < seatCount; seat++) {
                if (reading.waiting[seat]) waiting.add(seat);
                if (reading.acked[seat]) acked.add(seat);
                if (reading.held[seat] && !absent(seat, now, READ_AWAY_MS)) held.add(seat);
            }
            out.add("waiting", waiting); out.add("acked", acked); out.add("held", held);
            if (viewer != SPECTATOR) { JsonArray responses = new JsonArray(); reading.responses[viewer].forEach(responses::add); out.add("responses", responses); }
            return out;
        }
    }
    /** Every engine event refreshes what players see, so the table moves while nobody is being asked anything. */
    private void observed(forge.game.event.GameEvent event) {
        try { listen(event); } catch (RuntimeException ignored) { /* A sound is never worth stopping the game. */ }
        try { eliminations(); } catch (RuntimeException ignored) { /* The history is never worth stopping the game. */ }
        try { explores.observe(event); } catch (RuntimeException ignored) { /* Showing an explore is never worth stopping the game. */ }
        if (status.equals("running")) try { hits.observe(event); } catch (RuntimeException ignored) { /* Pointing at a struck permanent is never worth stopping the game. */ }
        long step = 0;
        if (status.equals("running")) try { step = chain.observe(event); } catch (RuntimeException ignored) { /* Looking back is never worth stopping the game. */ }
        // Copies (storm, a copied instant) are read with the spell that made them, not one window each.
        if (event instanceof forge.game.event.GameEventSpellAbilityCast cast && cast.sa().isSpell() && cast.si() != null && !copied(cast.si().getId())) {
            try { if (readCast(cast.si().getId(), seatOf(cast.si().getActivatingPlayer()))) return; }
            catch (RuntimeException ignored) { /* Reading time is never worth stopping the game. */ }
        }
        long pause = Math.max(botPause(event), chainPause(step));
        if (pause <= 0) { captureLive(); return; }
        // A bot acts in milliseconds, and so does a chain everyone passes on. Holding the engine here is what lets the table see it.
        // [HOLD 11-27] play.ponder.read: under a reading hold, this pacing starts when the hold ends (finishRead)
        if (frozen()) {
            synchronized (readLock) { pauseAfterRead = Math.max(pauseAfterRead, pause); }
            captureLive(); return;
        }
        // [FEAT2 11-27] play.ponder.holds: keep the hold as a deadline; the bot's next decision searches during it (settleHold)
        if (PONDER_HOLDS && agent != null) {
            try { capture(); } catch (RuntimeException raced) { /* the next event or decision captures again */ }
            holdUntil = Math.max(holdUntil, System.currentTimeMillis() + pause);
            return;
        }
        // A bot acts in milliseconds. Holding the engine here is what lets a polling browser see the spell on the stack.
        try { capture(); Threads.current().sleep(pause); }
        catch (RuntimeException raced) { /* The next event or decision captures again. */ }
        catch (InterruptedException closing) { Thread.currentThread().interrupt(); }
    }
    /** Wraps one seat's keep-or-mulligan question so every player sees who is still deciding. */
    private boolean keepHand(Player player, java.util.function.BooleanSupplier ask) {
        int seat = seatOf(player.getView());
        if (seat >= 0) mulliganState[seat] = "deciding";
        captureLive();
        boolean keep = ask.getAsBoolean();
        if (seat >= 0) mulliganState[seat] = keep ? "kept" : "waiting";
        captureLive();
        return keep;
    }
    private JsonArray mulliganJson() {
        if (firstTurnBegan) return null;
        boolean started = false;
        for (String state : mulliganState) started |= state != null;
        if (!started) return null;
        JsonArray list = new JsonArray();
        for (int seat = 0; seat < seatCount; seat++) {
            JsonObject entry = new JsonObject();
            entry.addProperty("seat", seat);
            entry.addProperty("state", mulliganState[seat] == null ? "waiting" : mulliganState[seat]);
            entry.addProperty("mulligans", mulliganCount[seat]);
            list.add(entry);
        }
        return list;
    }
    /** [HOLD 11-27] play.ponder.read: sounds of what happened under a reading hold are heard when it ends. Holds the sounds lock. */
    private List<Sound> audible() {
        if (deferred == null) return new ArrayList<>(sounds);
        int fence = soundFence;
        return sounds.stream().filter(s -> s.id() <= fence).toList();
    }
    private void sound(String kind, forge.game.player.PlayerView who) {
        synchronized (sounds) {
            sounds.addLast(new Sound(++soundIds, kind, who == null ? -1 : seatOf(who)));
            while (sounds.size() > 40) sounds.removeFirst();
        }
    }
    private final Integer[] lifeHeard = new Integer[2];
    /** In Two-Headed Giant Forge announces one change of the shared life once per teammate; the table hears it once. */
    private boolean sharedLifeHeard(forge.game.event.GameEventPlayerLivesChanged lives) {
        int seat = seatOf(lives.player());
        if (!giant() || seat < 0) return false;
        Integer before = lifeHeard[side(seat)];
        lifeHeard[side(seat)] = lives.newLives();
        return before != null && before == lives.newLives();
    }
    /** Turns engine events into the table's sound events. The table decides who hears what and how loud. */
    private void listen(forge.game.event.GameEvent event) {
        if (!status.equals("running")) return;
        if (event instanceof forge.game.event.GameEventMulligan mulligan) { int seat = seatOf(mulligan.player()); if (seat >= 0) mulliganCount[seat]++; }
        if (event instanceof forge.game.event.GameEventTurnBegan turn) { firstTurnBegan = true; sound("turn", turn.turnOwner()); }
        else if (event instanceof forge.game.event.GameEventSpellAbilityCast cast && cast.sa().isSpell()) {
            var card = cast.sa().getHostCard();
            if (card != null && cast.si() != null) played("cast", seatOf(cast.si().getActivatingPlayer()), card.getName(), card.isCommander());
            sound(card != null && card.isCommander() ? "commander" : "cast", cast.si() == null ? null : cast.si().getActivatingPlayer());
        }
        else if (event instanceof forge.game.event.GameEventSpellResolved resolved && resolved.spell() != null) {
            synchronized (resolvedSpells) { resolvedSpells.add(resolved.spell().getId()); }
            var card = resolved.spell().getHostCard();
            if (card != null && !resolved.hasFizzled()) {
                resolvedAt.put(game.getTimestamp(), card.getName());
                while (resolvedAt.size() > 500) resolvedAt.pollFirstEntry();
            }
            if (resolved.hasFizzled()) sound("counter", card == null ? null : card.getController());
            else if (resolved.spell().isSpell()) sound("resolve", card == null ? null : card.getController());
        }
        else if (event instanceof forge.game.event.GameEventSpellRemovedFromStack removed && removed.sa() != null) {
            boolean resolved;
            synchronized (resolvedSpells) { resolved = resolvedSpells.remove(removed.sa().getId()); }
            var card = removed.sa().getHostCard();
            if (!resolved) sound("counter", card == null ? null : card.getController());
        }
        else if (event instanceof forge.game.event.GameEventLandPlayed land) {
            sound("land", land.player());
            if (land.land() != null) played("land", seatOf(land.player()), land.land().getName(), false);
        }
        else if (event instanceof forge.game.event.GameEventCardChangeZone move && move.card() != null && move.from() != null && move.to() != null) {
            var card = move.card();
            var state = card.getCurrentState();
            var from = move.from().zoneType(); var to = move.to().zoneType();
            // An explored land is shown on its way to the hand; it was not drawn.
            if (from == ZoneType.Library && to == ZoneType.Hand) { if (!explores.turnedUp(card.getId())) sound("draw", card.getOwner()); }
            else if (to == ZoneType.Battlefield && from != ZoneType.Battlefield && !card.isToken() && state != null && !state.isLand()) sound("enter", card.getController());
            else if (from == ZoneType.Battlefield && to == ZoneType.Graveyard && state != null && state.isCreature()) sound("dies", card.getOwner());
        }
        else if (event instanceof forge.game.event.GameEventTokenCreated) sound("token", null);
        // Counters going on or off a permanent; the table shows which and how many.
        else if (event instanceof forge.game.event.GameEventCardCounters counters && counters.card() != null && counters.newValue() != counters.oldValue()) sound("counters", counters.card().getController());
        else if (event instanceof forge.game.event.GameEventShuffle shuffle) sound("shuffle", shuffle.player());
        else if (event instanceof forge.game.event.GameEventAttackersDeclared attack && !attack.attackersMap().isEmpty()) sound("attack", attack.player());
        else if (event instanceof forge.game.event.GameEventBlockersDeclared block && block.blockers().values().stream().anyMatch(m -> !m.isEmpty())) sound("block", block.defendingPlayer());
        else if (event instanceof forge.game.event.GameEventPlayerDamaged damage && damage.combat() && damage.amount() > 0) sound("damage", damage.target());
        else if (event instanceof forge.game.event.GameEventPlayerLivesChanged lives && lives.newLives() != lives.oldLives() && !sharedLifeHeard(lives)) sound(lives.newLives() > lives.oldLives() ? "gain" : "lose", lives.player());
        else if (event instanceof forge.game.event.GameEventCardTapped tapped && tapped.tapped() && tapped.card() != null && tapped.card().getCurrentState() != null && tapped.card().getCurrentState().isLand()) sound("tap", tapped.card().getController());
    }
    /** A chain's step stays up only while a person is at the table to see it, at the pace the bots are given. */
    private long chainPause(long ms) {
        if (ms <= 0 || botPaceMs <= 0 || !status.equals("running")) return 0;
        long now = System.currentTimeMillis();
        for (int seat = 0; seat < seatCount; seat++) if (!playedByBot(seat) && !absent(seat, now, READ_AWAY_MS)) return ms * botPaceMs / 800;
        return 0;
    }
    private long botPause(forge.game.event.GameEvent event) {
        long pace = botPaceMs;
        if (pace <= 0 || !status.equals("running")) return 0;
        if (event instanceof forge.game.event.GameEventSpellAbilityCast cast) return controlledByBot(cast.sa().getHostCard()) ? pace : 0;
        if (event instanceof forge.game.event.GameEventSpellResolved resolved) return controlledByBot(resolved.spell().getHostCard()) ? pace / 2 : 0;
        if (event instanceof forge.game.event.GameEventAttackersDeclared attack) return isBot(attack.player()) ? pace : 0;
        if (event instanceof forge.game.event.GameEventBlockersDeclared block) return isBot(block.defendingPlayer()) ? pace : 0;
        if (event instanceof forge.game.event.GameEventLandPlayed land) return isBot(land.player()) ? pace / 2 : 0;
        return 0;
    }
    private boolean controlledByBot(forge.game.card.CardView card) { return card != null && isBot(card.getController()); }
    private boolean isBot(forge.game.player.PlayerView view) {
        int seat = view == null ? -1 : seatOf(view);
        return seat >= 0 && playedByBot(seat);
    }
    private Player chosenStarter() { return new ArrayList<>(game.getRegisteredPlayers()).get(startSeat); }
    private int seatOf(forge.game.player.PlayerView view) {
        int index = 0;
        for (Player player : game.getRegisteredPlayers()) { if (player.getView() == view) return index; index++; }
        return -1;
    }
    private static String teamName(int team) { return team == 0 ? "Team A" : "Team B"; }
    private static String seatCode(int seat) { return List.of("A1", "B1", "A2", "B2").get(seat); }
    /** A team decides through its first human seat; the regulation leaves the discussion to the players. */
    private int spokesperson(int team) {
        for (int seat = team; seat < seatCount; seat += 2) if (!seats.get(seat).bot()) return seat;
        return -1;
    }
    private String ask(int team, String prompt, List<DecisionChannel.Option> options, String botAnswer) {
        int seat = spokesperson(team);
        capture();
        return seat < 0 ? botAnswer : channels[seat].ask(prompt, options, 1, 1).get(0);
    }
    /** Regulation 1e: a team wins the draw, chooses the starting team, that team chooses its player, the other team chooses the direction. */
    private void runStartProcedure() {
        java.util.Random random = gameSeed != null ? new java.util.Random(gameSeed) : new java.security.SecureRandom();
        drawWinner = random.nextInt(2);
        stage = "choose-team";
        String team = duel()
            ? ask(drawWinner, seats.get(drawWinner).name() + " won the draw. Who starts?", List.of(
                new DecisionChannel.Option("team:" + drawWinner, seats.get(drawWinner).name() + " starts"),
                new DecisionChannel.Option("team:" + (1 - drawWinner), seats.get(1 - drawWinner).name() + " starts")), "team:" + drawWinner)
            : ask(drawWinner, teamName(drawWinner) + " won the draw. Which team starts?", List.of(
                new DecisionChannel.Option("team:" + drawWinner, teamName(drawWinner) + " starts"),
                new DecisionChannel.Option("team:" + (1 - drawWinner), teamName(1 - drawWinner) + " starts")), "team:" + drawWinner);
        startTeam = Integer.parseInt(team.substring(5));
        if (duel() || giant()) {
            // One against one each team is one seat, and two players have no direction to choose. In Two-Headed Giant the
            // team starts, not a player, and two teams have no direction either.
            startSeat = startTeam;
            directionChosen = true;
            stage = "done";
            capture();
            return;
        }
        stage = "choose-player";
        var players = new ArrayList<DecisionChannel.Option>();
        for (int seat = startTeam; seat < 4; seat += 2) players.add(new DecisionChannel.Option("seat:" + seat, seats.get(seat).name() + " (" + seatCode(seat) + ") starts"));
        String botSeat = "seat:" + (startTeam + 2 * random.nextInt(2));
        startSeat = Integer.parseInt(ask(startTeam, "Which player of " + teamName(startTeam) + " starts?", players, botSeat).substring(5));
        stage = "choose-direction";
        String direction = ask(1 - startTeam, "Choose the turn direction.", List.of(
            new DecisionChannel.Option("direction:clockwise", "Clockwise"),
            new DecisionChannel.Option("direction:counterclockwise", "Counterclockwise")), "direction:clockwise");
        counterClockwise = direction.endsWith(":counterclockwise");
        if (counterClockwise) game.reverseTurnOrder();
        directionChosen = true;
        stage = "done";
        capture();
    }
    /** Regulation 1g: only the starting player skips the first draw. Forge skips it only in two-player games. */
    private void turnBegan(int seat) {
        turnBeginning = turnSaves != null;
        if (seat >= 0) {
            // A player's own turn ends passing until before it, or until someone else's spell: their turn is never passed by.
            for (int own : giant() ? teamSeats(seat) : List.of(seat)) {
                passing[own] = false;
                synchronized (holdLock) { if (holds[own].beforeTurn() || holds[own].react()) holds[own] = new Holds(holds[own].endOfTurn(), false, false); }
            }
            if (!new ArrayList<>(game.getRegisteredPlayers()).get(seat).isExtraTurn()) tableTurn = Math.max(tableTurn, ++regularTurns[side(seat)]);
        }
        if (firstTurnOwner < 0) {
            firstTurnOwner = seat;
            startedAt = System.currentTimeMillis();
            skipFirstDraw(new ArrayList<>(game.getRegisteredPlayers()).get(seat));
        }
        try { lifeAtTurn(seat); } catch (RuntimeException ignored) { /* The history is never worth stopping the game. */ }
        clockTick();
        if (overtimeAt > 0) {
            // An extra turn for the player already active is allowed; a second turn for anyone else ends the round.
            if (seat < 0 || lastTurnOwner < 0 || side(seat) != side(lastTurnOwner)) { if (!overtimeTurns.add(side(seat))) finishByTime(); }
        }
        lastTurnOwner = seat;
    }
    private void skipFirstDraw(Player first) {
        var host = first.getCardsIn(ZoneType.Library).getFirst();
        // Forge already skips it at a table of two, and for the whole starting team in Two-Headed Giant.
        if (!duel() && !giant()) forge.game.ability.effects.SkipPhaseEffect.createSkipPhaseEffect(new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.SkipPhase, host, first), first, null, null, "Draw");
    }

    // ---------- Saves, for a game in the player's own browser ----------

    /** Where the save of each turn goes; null, and nothing is saved, unless a table asked for them before the start. */
    private java.util.function.Consumer<String> turnSaves;
    /** A turn began and its first step has not. */
    private boolean turnBeginning;
    private String turnSave;
    private JsonObject resumed;
    private volatile String refused;
    /** Why the save given to resume could not be played on, once the match has failed for it. */
    String refused() { return refused; }
    void onTurnSave(java.util.function.Consumer<String> sink) { turnSaves = sink; }
    /** What the table keeps of a game in a save. Times are how long ago. */
    private record Kept(int tableTurn, int[] regularTurns, int firstTurnOwner, int lastTurnOwner, int[] lostOnTurn, int[] mulligans, long played, long overtime, int[] overtimeTurns, long[] clockLeft,
        int drawWinner, int startTeam, int startSeat, boolean counterClockwise, JsonArray plays, JsonArray lives) {}
    private List<List<String>> commanders() { return seats.stream().map(Seat::commanders).toList(); }
    void saveTurn() {
        turnBeginning = false;
        try {
            var save = TurnSave.write(game);
            long now = System.currentTimeMillis();
            eliminations();
            save.addProperty("turn", tableTurn);
            save.addProperty("mode", mode.key());
            save.add("commanders", new Gson().toJsonTree(commanders()));
            save.add("table", new Gson().toJsonTree(new Kept(tableTurn, regularTurns, firstTurnOwner, lastTurnOwner, lostOnTurn, mulliganCount, now - startedAt, overtimeAt == 0 ? 0 : now - overtimeAt,
                overtimeTurns.stream().mapToInt(seat -> seat).toArray(), clockLeft, drawWinner, startTeam, startSeat, counterClockwise, plays, lives)));
            turnSave = save.toString();
            turnSaves.accept(turnSave);
        } catch (RuntimeException failed) { incident("save", failed, null, null); }
    }
    /** Before the start: the match goes on from this save instead of beginning. TurnSave.Refused when it is not a save of this match. */
    void resume(String text) {
        var save = TurnSave.read(text);
        if (!save.has("mode") || !save.get("mode").getAsString().equals(mode.key()) || !new Gson().toJsonTree(commanders()).equals(save.get("commanders"))) throw new TurnSave.Refused("it is of another match");
        resumed = save;
    }
    void resumeGame() {
        try {
            var kept = new Gson().fromJson(resumed.get("table"), Kept.class);
            counterClockwise = kept.counterClockwise();
            if (counterClockwise) game.reverseTurnOrder();
            TurnSave.load(game, resumed);
            long now = System.currentTimeMillis();
            tableTurn = kept.tableTurn(); firstTurnOwner = kept.firstTurnOwner(); lastTurnOwner = kept.lastTurnOwner();
            System.arraycopy(kept.regularTurns(), 0, regularTurns, 0, 4);
            System.arraycopy(kept.lostOnTurn(), 0, lostOnTurn, 0, 4);
            System.arraycopy(kept.mulligans(), 0, mulliganCount, 0, 4);
            System.arraycopy(kept.clockLeft(), 0, clockLeft, 0, 4);
            startedAt = now - kept.played(); overtimeAt = kept.overtime() == 0 ? 0 : now - kept.overtime();
            for (int seat : kept.overtimeTurns()) overtimeTurns.add(seat);
            drawWinner = kept.drawWinner(); startTeam = kept.startTeam(); startSeat = kept.startSeat();
            directionChosen = true; stage = "done"; firstTurnBegan = true;
            plays.addAll(kept.plays()); lives.addAll(kept.lives());
            if (game.getPhaseHandler().getTurn() == 1) skipFirstDraw(game.getPhaseHandler().getPlayerTurn());
            turnSave = resumed.toString();
        } catch (RuntimeException unreadable) {
            refused = unreadable instanceof TurnSave.Refused ? unreadable.getMessage() : new TurnSave.Refused("it could not be loaded (" + unreadable + ")").getMessage();
            throw unreadable;
        } finally { resumed = null; }
        // Loading is heard as life lost, cards moving and players leaving.
        game.getGameLog().truncateTo(0);
        synchronized (sounds) { sounds.clear(); }
        game.getGameLog().add(GameLogEntryType.INFORMATION, "The game goes on from the start of " + game.getPhaseHandler().getPlayerTurn().getName() + "'s turn.");
        capture();
    }

    /** Regulation 1l. The clock only advances at engine events: a player thinking keeps the current step open. */
    private void clockTick() {
        if (!clockMode.equals("table") || startedAt == 0 || !status.equals("running")) return;
        long now = System.currentTimeMillis();
        if (overtimeAt == 0 && now - startedAt >= roundMs) {
            overtimeAt = now;
            if (lastTurnOwner >= 0) overtimeTurns.add(side(lastTurnOwner));
        }
        // The active player finishes the phase in progress; this event is the next one starting.
        if (overtimeAt > 0 && now - overtimeAt >= overtimeMs) finishByTime();
    }
    /**
     * Each player's own clock, called a few times a second: a human seat with a question open spends the time since the last
     * call. At zero the player concedes alone (their ally plays on), as while the engine waits on their answer; the questions
     * the engine still asks them are answered with the plainest choice until it stops asking.
     */
    public synchronized void tickClocks(long now) {
        rewinds.expire(now);
        // A question the player's own controller was already asking when the bot took over gets the plainest answer.
        for (int seat = 0; seat < seatCount; seat++) if (standIn[seat]) answerPlainly(seat);
        if (!clockMode.equals("player")) return;
        long since = clocksAt == 0 ? now : clocksAt;
        clocksAt = now;
        if (!status.equals("running")) return;
        var players = new ArrayList<>(game.getRegisteredPlayers());
        for (int seat = 0; seat < seatCount; seat++) {
            if (playedByBot(seat)) continue;
            if (timedOut[seat]) { answerPlainly(seat); continue; }
            if (players.get(seat).hasLost() || channels[seat].pending() == null) continue;
            clockLeft[seat] = Math.max(0, clockLeft[seat] - (now - since));
            if (clockLeft[seat] > 0) continue;
            timedOut[seat] = true;
            players.get(seat).concede();
            game.getAction().checkGameOverCondition();
            answerPlainly(seat);
            capture();
        }
    }
    /** Passes, keeps or declines when the question allows it, else takes the fewest options it requires. */
    private void answerPlainly(int seat) {
        var decision = channels[seat].pending();
        if (decision == null) return;
        var ids = decision.options().stream().map(DecisionChannel.Option::id).toList();
        List<String> plain = decision.min() == 0 ? List.of()
            : ids.contains("ok") ? List.of("ok") : ids.contains("cancel") ? List.of("cancel") : ids.subList(0, decision.min());
        try { channels[seat].submit(new DecisionChannel.Reply(decision.id(), decision.version(), "clock-" + UUID.randomUUID(), plain)); }
        catch (RuntimeException ignored) { /* Answered or withdrawn meanwhile: the next tick looks again. */ }
    }
    private void finishByTime() {
        if (endReason != null || game.isGameOver()) return;
        endReason = "time";
        game.setGameOver(GameEndReason.Draw);
    }
    /** Regulation 1m: one player's concession concedes the round for the team. */
    public synchronized void concede(int seat) {
        // A concession during an unseen search would be taken back with it.
        try { while (unseen) wait(50); } catch (InterruptedException closing) { Thread.currentThread().interrupt(); return; }
        endRound(seat, "concession");
    }
    /** Keeps this seat's presence fresh. Called when a player's browser reads the table. */
    public void seen(int seat) { channel(seat); lastSeen[seat] = System.currentTimeMillis(); }
    public void setAbsentLimit(long ms) { absentMs = ms; }
    public void setInactiveLimit(long ms) { inactiveMs = ms; }
    /** A person at the table did something: the inactivity count starts again. */
    public void acted() { lastAction = System.currentTimeMillis(); }
    /** True once nobody has acted for the inactivity limit while the game is still on. */
    public boolean inactive(long now) {
        return inactiveMs > 0 && (status.equals("running") || status.equals("created")) && now - lastAction >= inactiveMs;
    }
    private boolean absent(int seat, long now, long ms) { return !playedByBot(seat) && now - lastSeen[seat] >= ms; }
    /**
     * A player gone past the limit leaves the game: a bot plays their seat until they take it back, and their team plays on.
     * Before the first turn there is no game to hand over, so the match fails as before.
     * Nothing happens while no human is watching: the service closes itself instead of scoring an empty table.
     * Acts only while the engine is waiting on a decision, never while it is changing the game.
     */
    public synchronized boolean dropAbsent(long now) {
        long limit = absentMs;
        if (limit <= 0 || !status.equals("running")) return false;
        boolean waiting = false, watched = false;
        int gone = -1;
        for (int seat = 0; seat < seatCount; seat++) {
            waiting |= channels[seat].pending() != null;
            if (playedByBot(seat)) continue;
            if (absent(seat, now, limit)) { if (gone < 0) gone = seat; }
            else watched = true;
        }
        if (gone < 0 || !watched || !waiting) return false;
        if (startedAt == 0) fail(new UnsupportedOperationException(seats.get(gone).name() + " left before the first turn."));
        else standIn(gone, " was offline too long. A bot plays their seat until they come back.");
        return true;
    }
    /** True while Forge's AI plays this seat: a bot seat, or a player's seat a bot stands in for. */
    private boolean playedByBot(int seat) { return seats.get(seat).bot() || standIn[seat]; }
    /** The player leaves the game: a bot plays their seat until they take it back, and their team plays on. */
    public synchronized void leave(int seat) { standIn(seat, " left the game. A bot plays their seat until they come back."); }
    private void standIn(int seat, String line) {
        channel(seat);
        if (!status.equals("running") || startedAt == 0) throw new IllegalStateException("The game has not started yet");
        if (playedByBot(seat)) throw new IllegalStateException("A bot already plays this seat");
        Player player = new ArrayList<>(game.getRegisteredPlayers()).get(seat);
        if (player.hasLost()) throw new IllegalStateException("This player is out of the game");
        var lobby = new LobbyPlayerAi(player.getName(), Set.of());
        var table = botTable(player, seat);
        BotAgent agent = this.agent;
        PlayerController controller = agent == null ? null : agent.controller(game, player, lobby, table);
        player.dangerouslySetController(controller != null ? controller : new BotController(game, player, lobby, table));
        standIn[seat] = true;
        passing[seat] = false;
        game.getGameLog().add(GameLogEntryType.INFORMATION, player.getName() + line);
        // The engine may be waiting on this player's own prompt: it gets the plainest answer, and the bot is asked from then on.
        answerPlainly(seat);
        capture();
    }
    /** The player who left takes their seat back from the bot; the engine asks them from its next question on. */
    public synchronized void takeBack(int seat) {
        channel(seat);
        if (!standIn[seat]) throw new IllegalStateException("No bot plays this seat for its player");
        if (!status.equals("running")) throw new IllegalStateException("The game is over");
        Player player = new ArrayList<>(game.getRegisteredPlayers()).get(seat);
        player.dangerouslySetController(humans[seat]);
        standIn[seat] = false;
        lastSeen[seat] = System.currentTimeMillis();
        game.getGameLog().add(GameLogEntryType.INFORMATION, player.getName() + " took their seat back from the bot.");
        capture();
    }
    private void endRound(int seat, String reason) {
        channel(seat);
        if (!status.equals("running") || stage == null || !stage.equals("done") || startedAt == 0) throw new IllegalStateException("Nothing to concede yet");
        endReason = reason;
        var players = new ArrayList<>(game.getRegisteredPlayers());
        for (int ally : teamSeats(seat)) players.get(ally).concede();
        game.getAction().checkGameOverCondition();
        capture();
        status = "finished";
        reportResult();
        for (var channel : channels) channel.close();
        for (Player p : game.getRegisteredPlayers()) if (p.getController() instanceof PlayerControllerHuman h) h.getInputQueue().onGameOver(true);
    }
    private void played(String kind, int seat, String card, boolean commander) {
        if (seat < 0 || card == null || card.isBlank()) return;
        synchronized (plays) {
            if (plays.size() >= MAX_PLAYS) return;
            JsonObject play = new JsonObject();
            play.addProperty("turn", tableTurn); play.addProperty("seat", seat); play.addProperty("kind", kind); play.addProperty("card", card);
            if (commander) play.addProperty("commander", true);
            plays.add(play);
        }
    }
    private void lifeAtTurn(int seat) {
        if (seat < 0) return;
        JsonObject entry = new JsonObject();
        entry.addProperty("turn", tableTurn); entry.addProperty("active", seat);
        JsonArray life = new JsonArray();
        for (Player player : game.getRegisteredPlayers()) life.add(player.getLife());
        entry.add("life", life);
        synchronized (lives) { if (lives.size() < MAX_LIVES) lives.add(entry); }
    }
    private void eliminations() {
        int seat = 0;
        for (Player player : game.getRegisteredPlayers()) {
            if (lostOnTurn[seat] == 0 && player.hasLost()) lostOnTurn[seat] = Math.max(1, tableTurn);
            seat++;
        }
    }
    /**
     * The record of a finished game, for the site's history. A stopped or closed game has no result and sends nothing.
     * Seats are in the order the site sent them, so the site matches each one to the deck it seated there.
     */
    private void reportResult() {
        if (!reported.compareAndSet(false, true)) return;
        try {
            eliminations();
            var players = new ArrayList<>(game.getRegisteredPlayers());
            JsonObject record = new JsonObject();
            record.addProperty("startedAt", startedAt);
            record.addProperty("endedAt", System.currentTimeMillis());
            record.addProperty("reason", endReason == null ? "elimination" : endReason);
            record.addProperty("turns", tableTurn);
            record.addProperty("A", score(players, 0));
            record.addProperty("B", score(players, 1));
            if (firstTurnOwner >= 0) record.addProperty("startSeat", firstTurnOwner);
            if (directionChosen) record.addProperty("direction", counterClockwise ? "counterclockwise" : "clockwise");
            JsonArray list = new JsonArray();
            for (int seat = 0; seat < seatCount; seat++) {
                JsonObject entry = new JsonObject();
                entry.addProperty("seat", seat);
                entry.addProperty("bot", seats.get(seat).bot());
                entry.add("commanders", new Gson().toJsonTree(seats.get(seat).commanders()));
                entry.addProperty("life", players.get(seat).getLife());
                entry.addProperty("lost", players.get(seat).hasLost());
                if (lostOnTurn[seat] > 0) entry.addProperty("lostOnTurn", lostOnTurn[seat]);
                entry.addProperty("mulligans", mulliganCount[seat]);
                list.add(entry);
            }
            record.add("seats", list);
            synchronized (plays) { record.add("plays", plays.deepCopy()); }
            synchronized (lives) { record.add("lives", lives.deepCopy()); }
            results.accept(record.toString());
        } catch (RuntimeException broken) {
            System.err.println("Could not build the game record: " + broken);
        }
    }
    static forge.item.PaperCard resolveCard(String name) {
        var card = FModel.getMagicDb().getCommonCards().getCard(name);
        // Scryfall serializes double-faced names as "Front // Back"; Forge indexes the front.
        return card == null && name.contains(" // ") ? FModel.getMagicDb().getCommonCards().getCard(name.split(" // ", 2)[0]) : card;
    }
    HumanGui gui(int seat) { return guis[seat]; }
    public DecisionChannel channel(int seat) { if (seat < 0 || seat >= seatCount) throw new IllegalArgumentException("Invalid seat"); return channels[seat]; }
    public String status() { return status; }
    public String failure() { return failure; }
    /** True when this seat keeps priority at the step; the engine auto-passes it otherwise, and only with an empty stack. */
    private boolean stopped(int seat, PhaseType phase) {
        var seats = game.getRegisteredPlayers();
        // In Two-Headed Giant the teammate's turn is this player's too.
        boolean own = game.getPhaseHandler().isPlayerTurn(new ArrayList<>(seats).get(seat));
        Stops current = stops[seat];
        Holds hold = holds[seat];
        return phase == null || (own ? current.own() : current.others()).contains(phase) || hold.endOfTurn() && phase == PhaseType.END_OF_TURN || hold.beforeTurn() && beforeTurnOf(seat, phase);
    }
    /** The end step of the turn right before this seat's own. */
    private boolean beforeTurnOf(int seat, PhaseType phase) {
        if (phase != PhaseType.END_OF_TURN) return false;
        var seats = new ArrayList<>(game.getRegisteredPlayers());
        if (giant()) return game.getPhaseHandler().isPlayerNextTurn(seats.get(seat));
        return game.getNextPlayerAfter(game.getPhaseHandler().getPlayerTurn()) == seats.get(seat);
    }
    /** Another player's spell or ability, a trigger too, is on top of the stack. */
    private boolean fromOther(int seat) {
        if (game.getStack().isEmpty()) return false;
        var top = game.getStack().peekAbility();
        return top != null && top.getActivatingPlayer() != new ArrayList<>(game.getRegisteredPlayers()).get(seat);
    }
    /**
     * Whether a priority now in front of this seat is one it asked to stop at. A hold that matches is used up, so the player
     * is stopped there once and auto-pass goes on afterwards.
     */
    boolean holdsPriority(int seat) {
        synchronized (holdLock) {
            heldFor[seat] = null;
            Holds hold = holds[seat];
            if (!hold.any()) return false;
            var phase = game.getPhaseHandler().getPhase();
            boolean emptyStack = game.getStack().isEmpty();
            boolean react = hold.react() && fromOther(seat);
            boolean before = !react && hold.beforeTurn() && emptyStack && beforeTurnOf(seat, phase);
            boolean end = !react && !before && hold.endOfTurn() && emptyStack && phase == PhaseType.END_OF_TURN;
            if (!react && !before && !end) return false;
            // The end step before this seat's turn is also the end of that turn: one stop there uses both.
            boolean endStep = (before || end) && phase == PhaseType.END_OF_TURN;
            holds[seat] = new Holds(hold.endOfTurn() && !endStep, hold.beforeTurn() && !before, hold.react() && !react);
            heldFor[seat] = react ? "react" : before ? "beforeTurn" : "endOfTurn";
        }
        captureLive();
        return true;
    }
    /** True while this seat is passing until a moment it set. */
    boolean passingUntil(int seat) { return holds[seat].any(); }
    /** Holds from the keyboard. Setting one passes a priority already in front of the player, and replaces Pass until my turn. */
    public void setHolds(int seat, Holds next) {
        channel(seat);
        if (next == null) throw new IllegalArgumentException("Invalid holds");
        synchronized (holdLock) { holds[seat] = next; heldFor[seat] = null; }
        if (next.any()) {
            passing[seat] = false;
            if (guis[seat] != null) guis[seat].passNow();
        }
        captureLive();
    }
    /** Stops answering plain priority for this seat until its own next turn begins. */
    public void setPassing(int seat, boolean on) { channel(seat); passing[seat] = on; }
    /** Passing by itself when nothing can be played; attacks, blocks, targets and other choices still ask. */
    public void setAutoPass(int seat, boolean on) {
        channel(seat);
        autoPass[seat] = on;
        // A priority already in front of the player passes at once when there is nothing to do.
        if (on && guis[seat] != null) guis[seat].autoPassNow();
    }
    public void setStops(int seat, Stops next) {
        channel(seat);
        if (next == null || next.own() == null || next.others() == null) throw new IllegalArgumentException("Invalid stops");
        stops[seat] = new Stops(Set.copyOf(next.own()), Set.copyOf(next.others()));
    }
    /**
     * Refreshes between decisions so bot plays appear. A read racing the engine thread keeps the previous snapshot.
     * Updates closer together than 200 ms share one capture, and the last of them is always captured once the window ends,
     * so a burst such as several lands tapping for one cost never leaves the table showing its first step.
     */
    void captureLive() {
        // A closed table needs no picture. Closing ends the game while holding Forge's game lock, and its events land here;
        // waiting for this session's lock then would deadlock with the engine thread, which holds that lock while capturing
        // and waits for the game's.
        if (unseen || status.equals("closed")) return;
        // [HOLD 11-27] play.ponder.read: the picture stays frozen under the reading hold; once it is over, the engine thread ends it
        Reading w = deferred;
        if (w != null && status.equals("running")) {
            if (onEngine() && readDone(w, System.currentTimeMillis())) finishRead(w);
            return;
        }
        long now = System.currentTimeMillis(), wait = 200 - (now - lastLive);
        if (wait > 0) {
            if (trailingLive.compareAndSet(false, true))
                Threads.current().later(wait, () -> { trailingLive.set(false); captureLive(); });
            return;
        }
        lastLive = now;
        try { capture(); } catch (RuntimeException raced) { /* The next event or decision captures again. */ }
    }
    /**
     * The card a permanent really is while it is a copy of another (Clone, Phyrexian Metamorph), which everyone saw it become.
     * Null for a token, for one face down, and for a card that is itself. Mutate and prototype are not copies.
     */
    static String realName(Card card) {
        if (!card.isInZone(ZoneType.Battlefield) || card.isToken() || card.isFaceDown() || !card.isCloned() || card.getPaperCard() == null) return null;
        String real = card.getPaperCard().getName();
        return real.equals(card.getName()) ? null : real;
    }
    /**
     * Which picture a token is, as the site looks it up: "token:<printing>|<name>|<colors>|<power>|<toughness>". The printing
     * is the token's exact card on Scryfall ("tdsc/5", Rendmaw's black 2/2 Bird) when Forge knows the edition and number
     * that made it, and empty otherwise; the rest lets the site search by name, colors and size when there is no printing
     * or Scryfall lacks it, so two different Birds never share a picture. A token copy of a real card keeps its name and art.
     */
    static String tokenArt(Card card) {
        if (!(card.getPaperCard() instanceof forge.item.PaperToken paper)) return null;
        var edition = forge.StaticData.instance().getEditions().get(paper.getEdition());
        String number = paper.getCollectorNumber();
        boolean printed = edition != null && number != null && !number.equals(forge.item.IPaperCard.NO_COLLECTOR_NUMBER) && !number.isBlank();
        var colors = new StringBuilder();
        for (byte color : forge.card.MagicColor.WUBRG) if (card.getColor().hasAnyColor(color)) colors.append(forge.card.MagicColor.toShortString(color));
        String size = card.isCreature() ? card.getBasePower() + "|" + card.getBaseToughness() : "|";
        return "token:" + (printed ? edition.getTokensCode() + "/" + number.toLowerCase() : "") + "|" + card.getName() + "|" + colors + "|" + size;
    }
    /** One seat sees with its own player's eyes; a spectator sees a card only when every player can. */
    private static boolean shown(Card card, List<PlayerView> sight) {
        var view = card.getView();
        return sight.stream().allMatch(view::canBeShownTo);
    }
    private static boolean faceKnown(Card card, List<PlayerView> sight) {
        var view = card.getView();
        return sight.stream().allMatch(view::canFaceDownBeShownTo);
    }
    private static boolean visible(Card card, List<PlayerView> sight) { return shown(card, sight) && faceKnown(card, sight); }
    /**
     * What else a permanent chose as it entered: a mode (Sieges), creature or land types (Cavern of Souls, Illusionary Terrain),
     * named cards (Pithing Needle), a player (Stuffy Doll), a number. Read from Forge's card view, which a secret choice
     * reaches only once it is revealed, so nothing hidden is published.
     */
    static JsonObject choices(Card card) {
        var view = card.getView();
        JsonObject chose = new JsonObject();
        String mode = view.getChosenMode();
        if (mode != null && !mode.isEmpty()) chose.addProperty("mode", mode);
        JsonArray types = new JsonArray();
        for (String type : new String[] { view.getChosenType(), view.getChosenType2() }) if (type != null && !type.isEmpty()) types.add(type);
        if (types.size() > 0) chose.add("types", types);
        JsonArray named = new JsonArray();
        if (view.getNamedCard() != null) for (String name : view.getNamedCard()) if (name != null && !name.isEmpty()) named.add(name);
        if (named.size() > 0) chose.add("named", named);
        var player = view.getChosenPlayer();
        if (player != null) {
            var players = new ArrayList<>(card.getGame().getRegisteredPlayers());
            for (int i = 0; i < players.size(); i++) if (players.get(i).getView() == player || players.get(i).getId() == player.getId()) { chose.addProperty("seat", i); break; }
        }
        String number = view.getChosenNumber();
        if (number != null && !number.isEmpty()) {
            try { chose.addProperty("number", Integer.parseInt(number.trim())); } catch (NumberFormatException ignored) { }
        }
        return chose;
    }
    static final String MANIFEST_ART = "token:tfrf/4|Manifest||2|2";
    static final String MORPH_ART = "token:tktk/11|Morph||2|2";
    /** Murders at Karlov Manor's cover for a card that was cloaked or cast with disguise. */
    static final String MYSTERY_ART = "token:tmkm/21|A Mysterious Creature||2|2";
    /** The reminder card that covers a face-down permanent, by how it came to lie face down (which every player may know); null when nothing says. */
    static String coverArt(Card card) {
        if (card.isManifested()) return MANIFEST_ART;
        if (card.isCloaked()) return MYSTERY_ART;
        var cast = card.getCastSA();
        if (cast == null || !cast.isCastFaceDown()) return null;
        if (cast.isKeyword(forge.game.keyword.Keyword.DISGUISE)) return MYSTERY_ART;
        return cast.isKeyword(forge.game.keyword.Keyword.MORPH) || cast.isKeyword(forge.game.keyword.Keyword.MEGAMORPH) ? MORPH_ART : null;
    }
    private static JsonObject cardJson(Card card, List<PlayerView> sight, Player owner, NavigableMap<Long, String> resolvedAt) {
        JsonObject c = new JsonObject();
        c.addProperty("id", card.getId());
        // Do not publish name, type, oracle text or printed stats of hidden faces.
        boolean known = faceKnown(card, sight);
        // Off the battlefield a face-down card (Hideaway's, Mosswort Bridge's) is no 2/2: whoever may look sees the card itself.
        boolean asleep = card.isFaceDown() && !card.isInZone(ZoneType.Battlefield);
        var face = asleep ? card.getState(forge.card.CardStateName.Original) : card.getCurrentState();
        // On the battlefield a face-down permanent is a nameless 2/2 to everyone; whoever may look at it (a manifest's
        // controller) is also told the card it hides, which only it sees.
        boolean lying = card.isFaceDown() && !asleep;
        c.addProperty("name", known && !lying ? face.getName() : "Face-down card");
        if (lying && known) {
            String hidden = card.getState(forge.card.CardStateName.Original).getName();
            if (hidden != null && !hidden.isBlank()) c.addProperty("hiddenName", hidden);
        }
        // It is drawn as the reminder card for its kind (manifest, morph, disguise or cloak), which every player may see.
        String cover = lying ? coverArt(card) : null;
        if (cover != null) c.addProperty("art", cover);
        if (known && !asleep && backFace(card)) c.addProperty("back", true);
        c.addProperty("tapped", card.isTapped());
        if (card.isFaceDown()) c.addProperty("faceDown", true);
        if (known) {
            c.addProperty("type", face.getType().toString());
            if (face.getType().isLand()) c.addProperty("land", true);
            // Mana open to an opponent counts its untapped lands and the other permanents that make mana (Sol Ring, Llanowar Elves).
            else if (card.isInZone(ZoneType.Battlefield) && !card.getManaAbilities().isEmpty()) c.addProperty("manaSource", true);
            if (card.isCommander()) { c.addProperty("commander", true); c.addProperty("casts", owner.getCommanderCast(card)); }
            // The color a permanent named as it entered (Big Apple, 3 A.M., Thriving lands, Painter's Servant) is public.
            JsonArray chosen = new JsonArray();
            for (String color : card.getChosenColors()) chosen.add(color);
            if (chosen.size() > 0) c.add("chosenColors", chosen);
            // Its colors right now, in WUBRG order ("WU"), so the table can light it in its color; absent when colorless.
            var colors = new StringBuilder();
            var color = card.getColor();
            for (byte each : forge.card.MagicColor.WUBRG) if (color.hasAnyColor(each)) colors.append(forge.card.MagicColor.toShortString(each));
            if (colors.length() > 0) c.addProperty("colors", colors.toString());
            JsonObject chose = choices(card);
            if (chose.size() > 0) c.add("chose", chose);
        }
        if (asleep) {
            // Its printed stats belong to whoever may see it; the others see a hidden card, not a 2/2.
            if (known && face.getType().isCreature()) {
                c.addProperty("creature", true);
                c.addProperty("power", face.getBasePower());
                c.addProperty("toughness", face.getBaseToughness());
            }
        } else if (card.isCreature()) {
            c.addProperty("creature", true);
            c.addProperty("power", card.getNetPower());
            c.addProperty("toughness", card.getNetToughness());
            if (card.getDamage() > 0) c.addProperty("damage", card.getDamage());
            if (card.isSick()) c.addProperty("sick", true);
        }
        // What the inspector explains beside a permanent: the keywords it has now and what pumps or shrinks it, by source.
        if (card.isInZone(ZoneType.Battlefield) && !card.isFaceDown()) {
            JsonArray keywords = keywordsJson(card);
            if (keywords.size() > 0) c.add("keywords", keywords);
            JsonArray granted = grantedJson(card, resolvedAt);
            if (granted.size() > 0) c.add("granted", granted);
            JsonArray gained = gainedTypesJson(card);
            if (gained.size() > 0) c.add("gainedTypes", gained);
            if (card.isCreature()) {
                JsonArray boosts = boostsJson(card, resolvedAt);
                if (boosts.size() > 0) c.add("boosts", boosts);
            }
        }
        String real = realName(card);
        if (real != null) c.addProperty("realName", real);
        if (card.isToken()) {
            c.addProperty("token", true);
            String art = tokenArt(card);
            if (art != null) c.addProperty("art", art);
        }
        if (card.getAttachedTo() != null) c.addProperty("attachedTo", card.getAttachedTo().getId());
        // A Curse is attached to a player, named by seat.
        if (card.getPlayerAttachedTo() != null) c.addProperty("attachedToSeat", new ArrayList<>(card.getGame().getRegisteredPlayers()).indexOf(card.getPlayerAttachedTo()));
        // A card in exile that a permanent still tracks (Currency Converter, Oblivion Ring) names that permanent; one exiled for good (Amphin Mutineer) does not.
        Card host = exiledWithHost(card);
        if (host != null) c.addProperty("exiledWith", host.getId());
        // A prepared creature (Prudent Fateseer) names the copy of its spell that waits in its owner's exile, which anyone can see.
        Card spell = preparedSpell(card);
        if (spell != null) c.addProperty("prepared", spell.getId());
        if (card.hasCounters()) {
            JsonObject counters = new JsonObject();
            for (var entry : card.getCounters().entrySet()) counters.addProperty(entry.getElement().getName(), entry.getCount());
            c.add("counters", counters);
        }
        return c;
    }
    /** The keyword abilities the inspector explains, by Forge's display name; the rest (Equip, Cycling, Kicker) say nothing on the battlefield. */
    static final Set<String> SHOWN_KEYWORDS = Set.of("Flying", "Reach", "Vigilance", "Lifelink", "Deathtouch", "Trample", "Haste",
        "First Strike", "Double Strike", "Menace", "Hexproof", "Indestructible", "Defender", "Shroud", "Infect", "Wither", "Fear",
        "Intimidate", "Prowess", "Skulk", "Shadow", "Ward", "Protection", "Toxic");
    /** Its keywords as a player reads them ("First strike", "Ward {2}", "Protection from red"), printed or granted, each once. */
    static JsonArray keywordsJson(Card card) {
        Set<String> seen = new LinkedHashSet<>();
        if (dives(card)) seen.add("Dive");
        for (var kw : card.getKeywords()) {
            if (kw == null || kw.getKeyword() == null) continue;
            String name = kw.getKeyword().toString();
            if (!SHOWN_KEYWORDS.contains(name)) continue;
            String title = switch (name) {
                case "Ward", "Protection", "Toxic", "Trample" -> kw.getTitle();
                default -> name.charAt(0) + name.substring(1).toLowerCase(Locale.ROOT);
            };
            if (title != null && !title.isBlank()) seen.add(title.trim());
        }
        JsonArray out = new JsonArray();
        for (String title : seen) out.add(title);
        return out;
    }
    /** It dives: an effect in a command zone that remembers it keeps it from being blocked until it deals combat damage
     *  (custom/README.md). Forge has no keyword for it, so the effect is known by its rules text. */
    static boolean dives(Card card) {
        if (!card.isCreature()) return false;
        for (Card effect : card.getGame().getCardsIn(ZoneType.Command)) {
            if (!effect.isRemembered(card)) continue;
            for (var st : effect.getStaticAbilities()) if (st.getParamOrDefault("Description", "").startsWith("This creature dives")) return true;
        }
        return false;
    }
    /** What changes its power and toughness from outside (layer 7c), summed by source: a static ability names its permanent,
     *  a pump the spell or ability it resolved from. */
    static JsonArray boostsJson(Card card, NavigableMap<Long, String> resolvedAt) {
        Map<Long, String> statics = null;
        Map<String, int[]> bySource = new LinkedHashMap<>();
        for (var cell : card.getPTBoostTable().cellSet()) {
            var pt = cell.getValue();
            if (pt == null || (pt.getLeft() == 0 && pt.getRight() == 0)) continue;
            String source;
            if (cell.getColumnKey() != null && cell.getColumnKey() != 0) {
                if (statics == null) statics = staticHosts(card.getGame());
                source = statics.get(cell.getColumnKey());
            } else {
                var resolved = cell.getRowKey() == null ? null : resolvedAt.ceilingEntry(cell.getRowKey());
                source = resolved == null ? null : resolved.getValue();
            }
            int[] sum = bySource.computeIfAbsent(source == null ? "an effect" : source, k -> new int[2]);
            sum[0] += pt.getLeft(); sum[1] += pt.getRight();
        }
        JsonArray out = new JsonArray();
        for (var entry : bySource.entrySet()) {
            if (entry.getValue()[0] == 0 && entry.getValue()[1] == 0) continue;
            JsonObject b = new JsonObject();
            b.addProperty("source", entry.getKey());
            b.addProperty("power", entry.getValue()[0]);
            b.addProperty("toughness", entry.getValue()[1]);
            out.add(b);
        }
        return out;
    }
    /** The abilities other cards gave it (Clavileño's "When this creature dies…"), as their rules text, each with the card it came from. */
    static JsonArray grantedJson(Card card, NavigableMap<Long, String> resolvedAt) {
        JsonArray out = new JsonArray();
        Map<Long, String> statics = null;
        for (var cell : card.getChangedCardTraits().cellSet()) {
            if (!(cell.getValue() instanceof forge.game.card.CardTraitChanges changes)) continue;
            Map<String, forge.game.CardTraitBase> texts = new LinkedHashMap<>();
            for (var t : changes.getTriggers()) if (!t.isSecondary()) texts.putIfAbsent(t.replaceAbilityText(t.toString(), card.getCurrentState()), t);
            for (var sa : changes.getAbilities()) if (!sa.isSecondary()) texts.putIfAbsent(sa.toUnsuppressedString(), sa);
            for (var st : changes.getStaticAbilities()) if (!st.isSecondary()) texts.putIfAbsent(st.toString(), st);
            for (var re : changes.getReplacements()) if (!re.isSecondary()) texts.putIfAbsent(re.getDescription(), re);
            for (var entry : texts.entrySet()) {
                String text = entry.getKey() == null ? "" : entry.getKey().trim();
                if (text.isEmpty()) continue;
                String source = null;
                if (cell.getColumnKey() != 0) {
                    if (statics == null) statics = staticHosts(card.getGame());
                    source = statics.get(cell.getColumnKey());
                } else {
                    Card from = entry.getValue().getOriginalHost();
                    if (from != null && !from.equals(card)) source = from.getName();
                    else {
                        var resolved = resolvedAt.ceilingEntry(cell.getRowKey());
                        if (resolved != null) source = resolved.getValue();
                    }
                }
                JsonObject g = new JsonObject();
                g.addProperty("source", source == null || source.isBlank() ? "an effect" : source);
                g.addProperty("text", text);
                out.add(g);
            }
        }
        return out;
    }
    /** The subtypes it has now and its face does not print (a Vampire that became a Demon); "every creature type" in one word. */
    static JsonArray gainedTypesJson(Card card) {
        JsonArray out = new JsonArray();
        var now = card.getType();
        var printed = card.getCurrentState().getType();
        boolean every = now.hasAllCreatureTypes();
        if (every && !printed.hasAllCreatureTypes()) out.add("every creature type");
        for (String type : now.getSubtypes()) {
            if (printed.hasSubtype(type) || (every && forge.card.CardType.isACreatureType(type))) continue;
            out.add(type);
        }
        return out;
    }
    /** Every static ability in the game by id, with the name of the permanent or emblem that holds it. */
    static Map<Long, String> staticHosts(Game game) {
        Map<Long, String> hosts = new HashMap<>();
        for (Card holder : game.getCardsInGame()) for (var st : holder.getStaticAbilities()) hosts.putIfAbsent((long) st.getId(), holder.getName());
        return hosts;
    }
    /** A double-faced card showing its back, which has a picture of its own; an adventure or a split half shares the card's. */
    static boolean backFace(Card card) {
        String state = card.getCurrentStateName().name();
        return state.equals("Transformed") || state.equals("Modal");
    }
    /** The spell a prepared creature on the battlefield holds ready, while its copy is still in exile; null otherwise. */
    static Card preparedSpell(Card card) {
        if (!card.isInZone(ZoneType.Battlefield) || !card.isPrepared()) return null;
        Card spell = card.getPreparedSpell();
        return spell != null && spell.isInZone(ZoneType.Exile) ? spell : null;
    }
    /** The battlefield permanent that exiled this card and still tracks it, if any: the same object, not a later copy of it. */
    static Card exiledWithHost(Card card) {
        Card with = card.getExiledWith();
        if (with == null || !card.isInZone(ZoneType.Exile)) return null;
        Card current = card.getGame().getCardState(with);
        if (current == null || !current.isInZone(ZoneType.Battlefield) || !with.equalsWithGameTimestamp(current)) return null;
        return tracksExiled(current, card) ? current : null;
    }
    /**
     * Whether a permanent's own text keeps track of a card it exiled: it returns or counts it (Oblivion Ring, Currency Converter),
     * holds it only until it leaves (Banishing Light, Hostage Taker), or remembers it (Fiend Hunter). Forge records the exiling
     * permanent for every exile, so one that merely exiled a card for good (Amphin Mutineer) does not count.
     */
    static boolean tracksExiled(Card host, Card exiled) {
        if (host.isRemembered(exiled)) return true;
        var texts = new ArrayList<String>(host.getSVars().values());
        for (var t : host.getTriggers()) texts.addAll(t.getMapParams().values());
        for (var sa : host.getSpellAbilities()) texts.addAll(sa.getMapParams().values());
        for (var st : host.getStaticAbilities()) texts.addAll(st.getMapParams().values());
        for (var re : host.getReplacementEffects()) texts.addAll(re.getMapParams().values());
        return texts.stream().anyMatch(t -> t.contains("ExiledWith") || t.contains("UntilHostLeavesPlay") || t.contains("UntilLoseControlOfHost"));
    }
    /** Whether this seat's hand is shown face up: only a bot's, and only with the development reveal on. */
    boolean revealsHand(int seat) { return thoughts != null && seats.get(seat).bot(); }
    /** Development only: a person flags a bot's mistake; see BotFlag. Refused when the reveal is off, as on any deployed bridge. */
    JsonObject flag(int seat, String comment) {
        if (seat != SPECTATOR) channel(seat);
        if (thoughts == null) throw new IllegalStateException("Flags are a development tool");
        return BotFlag.build(game, seats, thoughts.all(), seat, comment, System.currentTimeMillis());
    }
    static JsonArray thoughtsJson(List<DevReveal.Thought> all) {
        JsonArray out = new JsonArray();
        for (var t : all) {
            JsonObject o = new JsonObject();
            o.addProperty("n", t.n()); o.addProperty("at", t.at()); o.addProperty("seat", t.seat()); o.addProperty("text", t.text());
            out.add(o);
        }
        return out;
    }
    synchronized void capture() {
        if (unseen || status.equals("closed")) return;
        // Going back to an earlier moment is under way on the engine thread: a picture taken from another thread now would
        // show the turn of that moment with cards of the later one. The engine thread captures once the game is back.
        if (rewinds != null && rewinds.restoring() && !onEngine()) return;
        if (frozen()) return;      // [HOLD 11-27] play.ponder.read
        List<Player> players = new ArrayList<>(game.getRegisteredPlayers());
        var ph = game.getPhaseHandler();
        var combat = game.getCombat();
        JsonArray log = new JsonArray();
        var entries = new ArrayList<>(game.getGameLog().getLogEntriesForVerbosity(GameLogVerbosity.MEDIUM));
        // Forge stores newest first. MEDIUM is the shared table log, without per-seat hidden information.
        Collections.reverse(entries);
        for (var entry : entries.subList(Math.max(0, entries.size() - LOG_LINES), entries.size())) log.add(entry.message());
        var everyone = players.stream().map(Player::getView).toList();
        for (int viewer = 0; viewer <= SPECTATOR; viewer++) {
            // One against one has no seats 2 and 3 to see from.
            if (viewer >= seatCount && viewer != SPECTATOR) continue;
            List<PlayerView> pv = viewer == SPECTATOR ? everyone : List.of(players.get(viewer).getView());
            JsonObject state = new JsonObject();
            state.addProperty("turn", ph.getTurn());
            state.addProperty("tableTurn", tableTurn);
            state.addProperty("mode", mode.key());
            state.addProperty("activeSeat", players.indexOf(ph.getPlayerTurn()));
            // Everyone whose turn it is: one seat, or both of a team in Two-Headed Giant.
            JsonArray active = new JsonArray();
            for (int seat = 0; seat < seatCount; seat++) if (ph.isPlayerTurn(players.get(seat))) active.add(seat);
            state.add("activeSeats", active);
            state.addProperty("prioritySeat", players.indexOf(ph.getPriorityPlayer()));
            state.addProperty("phase", ph.getPhase() == null ? null : ph.getPhase().name());
            // Who holds the crown and who has the initiative are public: every seat and a spectator see them.
            var monarch = game.getMonarch();
            state.addProperty("monarchSeat", monarch == null ? null : players.indexOf(monarch));
            var initiative = game.getHasInitiative();
            state.addProperty("initiativeSeat", initiative == null ? null : players.indexOf(initiative));
            JsonArray ps = new JsonArray();
            for (int seat = 0; seat < seatCount; seat++) {
                Player p = players.get(seat); JsonObject out = new JsonObject();
                out.addProperty("seat", seat); out.addProperty("life", p.getLife()); out.addProperty("name", p.getName());
                out.addProperty("playerId", p.getId()); out.addProperty("poison", p.getPoisonCounters()); out.addProperty("lost", p.hasLost());
                out.addProperty("energy", p.getCounters(forge.game.card.CounterEnumType.ENERGY));
                out.addProperty("rad", p.getCounters(forge.game.card.CounterEnumType.RAD));
                // Ascend's city's blessing is public and, once a player has it, permanent.
                out.addProperty("blessing", p.hasBlessing());
                JsonObject mana = new JsonObject();
                // The pool keys colorless mana by its mana type, not by color 0.
                for (byte type : forge.card.mana.ManaAtom.MANATYPES) {
                    int amount = p.getManaPool().getAmountOfColor(type);
                    if (amount > 0) mana.addProperty(HumanGui.manaSymbol(type), amount);
                }
                out.add("mana", mana);
                JsonArray damage = new JsonArray();
                for (var entry : p.getCommanderDamage()) {
                    JsonObject d = new JsonObject();
                    d.addProperty("seat", players.indexOf(entry.getKey().getOwner()));
                    d.addProperty("commander", entry.getKey().getName());
                    d.addProperty("amount", entry.getValue());
                    damage.add(d);
                }
                out.add("commanderDamage", damage);
                for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command)) {
                    JsonObject z = new JsonObject(); JsonArray shown = new JsonArray();
                    Set<Integer> seen = new HashSet<>();
                    int count = 0;
                    // Development only: a bot's hand is read as the bot itself sees it, each card marked devRevealed.
                    boolean reveal = zone == ZoneType.Hand && revealsHand(seat);
                    for (var card : p.getCardsIn(zone)) {
                        // Forge keeps rule-holder effects in the command zone; they are not cards anyone can see at a table.
                        if (card.isImmutable()) continue;
                        if (!seen.add(card.getId())) continue;
                        count++;
                        if (shown(card, pv)) shown.add(cardJson(card, pv, p, resolvedAt));
                        else if (reveal) { JsonObject c = cardJson(card, List.of(p.getView()), p, resolvedAt); c.addProperty("devRevealed", true); shown.add(c); }
                    }
                    z.addProperty("count", count);
                    z.add("cards", shown); out.add(zone.name(), z);
                }
                ps.add(out);
            }
            state.add("players", ps);
            if (thoughts != null) state.add("botThoughts", thoughtsJson(thoughts.all()));
            JsonArray stack = new JsonArray();
            for (SpellAbilityStackInstance item : game.getStack()) {
                JsonObject s = new JsonObject();
                Card source = item.getSourceCard();
                boolean known = source == null || visible(source, pv);
                s.addProperty("id", item.getId());
                s.addProperty("name", source == null ? "" : known ? source.getName() : "Face-down spell");
                if (source != null && known && backFace(source)) s.addProperty("back", true);
                s.addProperty("description", known ? item.getStackDescription() : "A face-down spell");
                if (item.getActivatingPlayer() != null) s.addProperty("seat", players.indexOf(item.getActivatingPlayer()));
                s.addProperty("kind", item.isSpell() ? "spell" : item.isTrigger() ? "trigger" : "ability");
                // Its colors in WUBRG order, so a board wipe still resolving is drawn in its color before it reaches a graveyard.
                if (source != null && known) {
                    var stackColors = new StringBuilder();
                    for (byte each : forge.card.MagicColor.WUBRG) if (source.getColor().hasAnyColor(each)) stackColors.append(forge.card.MagicColor.toShortString(each));
                    if (stackColors.length() > 0) s.addProperty("colors", stackColors.toString());
                }
                // What it aims at, across its sub-abilities, so the table can point at it before it resolves.
                JsonArray targets = new JsonArray();
                for (var part = item; known && part != null; part = part.getSubInstance()) {
                    var choices = part.getTargetChoices();
                    if (choices == null) continue;
                    for (Card card : choices.getTargetCards()) {
                        JsonObject t = new JsonObject();
                        t.addProperty("card", card.getId());
                        t.addProperty("name", visible(card, pv) ? card.getName() : "Face-down card");
                        targets.add(t);
                    }
                    for (Player player : choices.getTargetPlayers()) {
                        JsonObject t = new JsonObject();
                        t.addProperty("seat", players.indexOf(player));
                        targets.add(t);
                    }
                    for (var spell : choices.getTargetSpells()) {
                        var host = spell.getHostCard();
                        if (host == null) continue;
                        JsonObject t = new JsonObject();
                        t.addProperty("name", visible(host, pv) ? host.getName() : "Face-down spell");
                        t.addProperty("onStack", true);
                        targets.add(t);
                    }
                }
                if (!targets.isEmpty()) s.add("targets", targets);
                stack.add(s);
            }
            state.add("stack", stack);
            state.add("combat", attacks(combat, players));
            state.add("log", log);
            // Public, as the battlefield is: every seat and a spectator see which permanent was struck and by what.
            state.add("hits", new Gson().toJsonTree(hits.list()));
            state.add("explores", new Gson().toJsonTree(explores.list()));
            var exploring = explores.now();
            if (exploring != null) state.add("exploring", new Gson().toJsonTree(exploring));
            state.add("steps", chain.json());
            if (stage != null) {
                JsonObject procedure = new JsonObject();
                procedure.addProperty("stage", stage);
                procedure.addProperty("drawWinner", drawWinner);
                if (startTeam >= 0) procedure.addProperty("startTeam", startTeam);
                if (startSeat >= 0) procedure.addProperty("startSeat", startSeat);
                if (directionChosen) procedure.addProperty("direction", counterClockwise ? "counterclockwise" : "clockwise");
                state.add("procedure", procedure);
            }
            // Forge posts the final event while holding the game lock. A scheduled capture already
            // holds the session lock, so use the result published by the session when play ends.
            if (endReason != null) {
                // Regulation 3: each team scores the opponents it eliminated. Effects stopping a loss do not count as eliminated here.
                JsonObject result = new JsonObject();
                result.addProperty("reason", endReason);
                result.addProperty("A", score(players, 0));
                result.addProperty("B", score(players, 1));
                if (freeForAll) {
                    // No teams: the team scores above mean nothing, the last seat standing won.
                    result.addProperty("freeForAll", true);
                    int standing = -1, left = 0;
                    for (int seat = 0; seat < seatCount; seat++) if (!players.get(seat).hasLost()) { standing = seat; left++; }
                    if (left == 1) result.addProperty("winnerSeat", standing);
                }
                state.add("result", result);
            }
            snapshots[viewer] = state.toString();
        }
    }
    /** Every attack: what it goes for, who blocks it now, and whether it is blocked, which outlasts its blockers (CR 509.1h). */
    static JsonArray attacks(forge.game.combat.Combat combat, List<Player> players) {
        JsonArray attacks = new JsonArray();
        if (combat != null) for (Card attacker : combat.getAttackers()) {
            JsonObject a = new JsonObject();
            a.addProperty("attacker", attacker.getId());
            GameEntity defender = combat.getDefenderByAttacker(attacker);
            if (defender instanceof Player player) a.addProperty("defenderSeat", players.indexOf(player));
            else if (defender instanceof Card card) {
                a.addProperty("defenderCard", card.getId()); a.addProperty("defenderSeat", players.indexOf(card.getController()));
            }
            JsonArray blockers = new JsonArray();
            for (Card blocker : combat.getBlockers(attacker)) blockers.add(blocker.getId());
            a.add("blockers", blockers);
            if (combat.isBlocked(attacker)) a.addProperty("blocked", true);
            attacks.add(a);
        }
        return attacks;
    }
    public synchronized JsonObject view(int seat) {
        if (seat == SPECTATOR) return spectatorView();
        var channel = channel(seat);
        JsonObject result = JsonParser.parseString(snapshots[seat]).getAsJsonObject();
        result.addProperty("status", status); result.addProperty("playableTeamUp", false);
        if (failure != null) result.addProperty("error", failure);
        result.add("decision", new Gson().toJsonTree(channel.pending()));
        result.add("stops", new Gson().toJsonTree(stops[seat]));
        if (guis[seat] != null) result.add("notices", new Gson().toJsonTree(guis[seat].notices()));
        if (guis[seat] != null) result.add("reveals", new Gson().toJsonTree(guis[seat].reveals()));
        synchronized (sounds) { result.add("sounds", new Gson().toJsonTree(audible())); }
        var mulligan = mulliganJson();
        if (mulligan != null) result.add("mulligan", mulligan);
        if (passing[seat]) result.addProperty("passing", true);
        result.addProperty("autoPass", autoPass[seat]);
        result.add("holds", new Gson().toJsonTree(holds[seat]));
        if (heldFor[seat] != null) result.addProperty("held", heldFor[seat]);
        long now = System.currentTimeMillis();
        if (absentMs > 0 && status.equals("running")) {
            JsonArray away = new JsonArray();
            for (int other = 0; other < seatCount; other++) if (absent(other, now, ABSENT_WARNING_MS)) {
                JsonObject entry = new JsonObject();
                entry.addProperty("seat", other);
                entry.addProperty("remainingMs", Math.max(0, lastSeen[other] + absentMs - now));
                away.add(entry);
            }
            if (!away.isEmpty()) result.add("absent", away);
        }
        addTableState(result, now, seat);
        TableArt.decorate(result, seat, art);
        return result;
    }
    /**
     * Someone watching without a seat: the public table, its clocks and sounds, and nothing anyone holds privately, no
     * decision, no seat's settings, notices or reveals. Watching never counts as a player being present.
     */
    private JsonObject spectatorView() {
        JsonObject result = JsonParser.parseString(snapshots[SPECTATOR]).getAsJsonObject();
        result.addProperty("status", status); result.addProperty("playableTeamUp", false);
        if (failure != null) result.addProperty("error", failure);
        result.add("decision", com.google.gson.JsonNull.INSTANCE);
        synchronized (sounds) { result.add("sounds", new Gson().toJsonTree(audible())); }
        var mulligan = mulliganJson();
        if (mulligan != null) result.add("mulligan", mulligan);
        long now = System.currentTimeMillis();
        if (absentMs > 0 && status.equals("running")) {
            JsonArray away = new JsonArray();
            for (int other = 0; other < seatCount; other++) if (absent(other, now, ABSENT_WARNING_MS)) {
                JsonObject entry = new JsonObject();
                entry.addProperty("seat", other);
                entry.addProperty("remainingMs", Math.max(0, lastSeen[other] + absentMs - now));
                away.add(entry);
            }
            if (!away.isEmpty()) result.add("absent", away);
        }
        addTableState(result, now, SPECTATOR);
        TableArt.decorate(result, SPECTATOR, art);
        return result;
    }
    /** What every view shares: the inactivity warning, the round clock and the cast being read. */
    private void addTableState(JsonObject result, long now, int viewer) {
        // Who the table waits on: every seat with a question open, read live, since a question is captured just before it
        // is asked. Usually the player with priority, but an opponent answers for a card during its resolution, and the
        // opening asks several seats at once.
        JsonArray deciding = new JsonArray();
        for (int seat = 0; seat < seatCount; seat++) if (channels[seat].pending() != null) deciding.add(seat);
        result.add("deciding", deciding);
        JsonArray standIns = new JsonArray();
        for (int seat = 0; seat < seatCount; seat++) if (standIn[seat]) standIns.add(seat);
        if (!standIns.isEmpty()) result.add("standIns", standIns);
        if (inactiveMs > 0 && (status.equals("running") || status.equals("created")) && now - lastAction >= inactiveMs - INACTIVE_WARNING_MS) {
            JsonObject idle = new JsonObject();
            idle.addProperty("remainingMs", Math.max(0, lastAction + inactiveMs - now));
            result.add("inactive", idle);
        }
        if (clockMode.equals("player")) {
            // Each human seat's own clock; the browser counts down the ones running between views.
            JsonArray clocks = new JsonArray();
            var players = new ArrayList<>(game.getRegisteredPlayers());
            boolean live = status.equals("running");
            for (int seat = 0; seat < seatCount; seat++) {
                if (seats.get(seat).bot()) continue;
                JsonObject clock = new JsonObject();
                clock.addProperty("seat", seat);
                clock.addProperty("remainingMs", clockLeft[seat]);
                clock.addProperty("running", live && !timedOut[seat] && !players.get(seat).hasLost() && channels[seat].pending() != null);
                clocks.add(clock);
            }
            result.add("clocks", clocks);
        }
        if (clockMode.equals("table") && startedAt > 0) {
            JsonObject clock = new JsonObject();
            clock.addProperty("stage", overtimeAt > 0 ? "overtime" : "round");
            clock.addProperty("remainingMs", Math.max(0, overtimeAt > 0 ? overtimeAt + overtimeMs - now : startedAt + roundMs - now));
            if (overtimeAt > 0) {
                var players = new ArrayList<>(game.getRegisteredPlayers());
                long alive = java.util.stream.IntStream.range(0, seatCount).filter(seat -> !players.get(seat).hasLost()).map(this::side).distinct().count();
                clock.addProperty("turnsLeft", Math.max(0, alive - overtimeTurns.size()));
            }
            result.add("clock", clock);
        }
        var read = readingJson(now, viewer);
        if (read != null) result.add("reading", read);
        if (firstTurnBegan && status.equals("running")) result.add("rewind", rewinds.json(now));
    }
    /**
     * A card Forge cannot finish (an unimplemented effect, or a question this table cannot ask) no longer ends the game.
     * Its spell or ability does nothing, the card goes to exile, its owner draws a replacement, and every player is told.
     * The engine's loop then carries on from the same priority. The same failure over and over still stops the game.
     */
    private void keepPlaying(RuntimeException error) {
        while (true) {
            if (!skipBroken(error)) throw error;
            try { game.getPhaseHandler().mainGameLoop(); return; }
            catch (RuntimeException again) { error = again; }
        }
    }
    /** A question the table cannot ask fails on the engine thread, which skips the card; anywhere else it stops the game. */
    private void guiFailed(Throwable error) {
        if (onEngine() && error instanceof RuntimeException && canSkip()) return;
        fail(error);
    }
    private boolean canSkip() {
        return firstTurnBegan && status.equals("running") && endReason == null && !game.isGameOver() && skipped < MAX_SKIPPED;
    }
    private boolean skipBroken(RuntimeException error) {
        if (!canSkip()) return false;
        var stack = game.getStack();
        var broken = stack.isResolving() && !stack.isEmpty() ? stack.peekAbility() : casting;
        casting = null;
        String name = broken == null ? null : broken.getHostCard().getName();
        String spot = game.getPhaseHandler().getTurn() + "/" + game.getPhaseHandler().getPhase() + "/" + name;
        sameSpot = spot.equals(lastSpot) ? sameSpot + 1 : 1;
        lastSpot = spot;
        if (sameSpot > 3) return false;
        skipped++;
        System.err.println("Skipping a card Forge could not finish: " + name);
        error.printStackTrace();
        incident("skipped", error, name, null);
        try {
            if (broken != null) endBroken(broken);
            else if (stack.isFrozen()) stack.unfreezeStack();
            String text = broken == null ? "Forge hit an internal error. It was skipped and the game goes on." : replace(broken);
            game.getGameLog().add(GameLogEntryType.STACK_RESOLVE, text);
            for (var gui : guis) if (gui != null) gui.announce(text, name == null ? List.of() : List.of(name));
            sound("error", null);
            capture();
            return true;
        } catch (RuntimeException cleanup) {
            cleanup.printStackTrace();
            return false;
        }
    }
    /** Records what went wrong, where in the game, and the last lines of the shared log, which is what a reproduction needs. */
    private void incident(String kind, Throwable error, String card, Integer seat) {
        try {
            Integer turn = null; String phase = null;
            var log = new ArrayList<String>();
            try {
                var ph = game.getPhaseHandler();
                turn = ph.getTurn(); phase = ph.getPhase() == null ? null : ph.getPhase().name();
                var entries = new ArrayList<>(game.getGameLog().getLogEntriesForVerbosity(GameLogVerbosity.MEDIUM));
                Collections.reverse(entries);
                for (var entry : entries.subList(Math.max(0, entries.size() - 15), entries.size())) log.add(entry.message());
            } catch (RuntimeException unreadable) { /* The incident is worth more than its context. */ }
            incidents.accept(new Incident(System.currentTimeMillis(), kind, turn, phase, card, seat, error.getClass().getName(),
                Incident.clip(error.getMessage(), 2000), Incident.trace(error), log));
        } catch (RuntimeException reporting) { reporting.printStackTrace(); }
    }
    /** Ends the broken spell or ability as if it had been countered: it leaves the stack, and the table moves on. */
    private void endBroken(forge.game.spellability.SpellAbility sa) {
        var stack = game.getStack();
        if (sa.getControlledByPlayer() != null) {
            sa.getActivatingPlayer().removeController(sa.getControlledByPlayer().getLeft());
            sa.setControlledByPlayer(-1, null);
        }
        if (stack.isResolving()) {
            try {
                var finish = forge.game.zone.MagicStack.class.getDeclaredMethod("finishResolving", forge.game.spellability.SpellAbility.class, boolean.class);
                finish.setAccessible(true);
                finish.invoke(stack, sa, true);
                return;
            } catch (ReflectiveOperationException unreachable) {
                var si = stack.getInstanceMatchingSpellAbilityID(sa);
                if (si != null) stack.remove(si);
                // Forge after 2.0.16 has no such setter: the stack tracks the ability it is resolving instead.
                try { forge.game.zone.MagicStack.class.getMethod("setResolving", boolean.class).invoke(stack, false); } catch (ReflectiveOperationException gone) { /* nothing to clear */ }
                game.getPhaseHandler().onStackResolved();
            }
        } else {
            var si = stack.getInstanceMatchingSpellAbilityID(sa);
            if (si != null) stack.remove(si);
        }
        if (stack.isFrozen()) stack.unfreezeStack();
    }
    /** The broken card goes to exile and its owner draws one in its place; tokens, copies and commanders are not replaced. */
    private String replace(forge.game.spellability.SpellAbility sa) {
        Card card = game.getCardState(sa.getHostCard());
        String name = card.getName();
        String what = sa.isSpell() ? name : "An ability of " + name;
        boolean real = !card.isToken() && !card.isCopiedSpell() && !card.isImmutable() && card.getZone() != null
            && card.getZone().getZoneType() != ZoneType.Exile && card.getZone().getZoneType() != ZoneType.Command;
        if (!real) return what + " is not fully supported by Forge, so it did nothing.";
        Player owner = card.getOwner();
        Card moved = game.getAction().exile(card, null, null);
        if (moved == null || !moved.isInZone(ZoneType.Exile))
            return what + " is not fully supported by Forge, so it did nothing. " + name + " left the game's play.";
        owner.drawCard();
        return what + " is not fully supported by Forge, so it did nothing. " + name + " was exiled and " + owner.getName() + " drew a card to replace it.";
    }
    void fail(Throwable error) {
        // A finished game releases blocked questions, which surface here as cancellations.
        if (status.equals("closed") || status.equals("finished") || endReason != null) return;
        status = "failed"; failure = error instanceof UnsupportedOperationException ? error.getMessage() : "Engine stopped; inspect private service logs";
        error.printStackTrace();
        var on = casting;
        incident("stopped", error, on == null ? null : on.getHostCard().getName(), null);
        for (var channel : channels) channel.close();
        // Release engine latches too; failure is never reported as a tournament result.
        game.setGameOver(GameEndReason.Draw);
        for (Player p : game.getRegisteredPlayers()) if (p.getController() instanceof PlayerControllerHuman h) h.getInputQueue().onGameOver(true);
    }
    @Override public void close() {
        // Drain any capture already inside a Forge event callback. setGameOver takes the game lock
        // and posts events to that same subscriber, so it must run after we release the session lock.
        synchronized (this) { status = "closed"; }
        DevReveal.close(game);
        // Shutdown only, not a tournament draw or concession. No result is published from this path.
        // Ending the game here races the engine's own game-over check: it can see the winners setGameOver is marking and
        // record the others as losing to a spell with no name, which Forge's outcome text cannot print. The game is over
        // either way; closing must still finish.
        try { game.setGameOver(GameEndReason.Draw); }
        catch (RuntimeException raced) { System.err.println("Game over while closing raced the engine: " + raced); }
        for (var channel : channels) channel.close();
        for (Player p : game.getRegisteredPlayers()) if (p.getController() instanceof PlayerControllerHuman h) h.getInputQueue().onGameOver(true);
        try { engine.join(2000); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        if (engine.isAlive()) engine.interrupt();
    }
}
