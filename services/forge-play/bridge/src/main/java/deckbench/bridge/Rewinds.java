package deckbench.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameLogVerbosity;
import forge.game.event.GameEventCardStatsChanged;
import forge.game.event.GameEventPlayerStatsChanged;
import forge.game.event.GameEventSnapshotRestored;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Going back to an earlier moment once the table agrees. The engine thread keeps a few moments players recognize from the
 * log (the start of a turn, the start of a combat, just before a spell is cast) as whole-game snapshots, with Forge's own
 * undo memento. A player asks for one; the game holds at its next priority while every other person still in the game
 * answers, and goes back there when all agree. One "no", the asker taking it back, or no answer in time ends the request.
 *
 * Moments are only taken and restored at a priority, where Forge's main loop reads everything again from the game: the
 * restored priority player is simply asked next, as Forge's own undo does.
 */
final class Rewinds {
    static final long VOTE_MS = 30_000;
    /** How long how a request ended stays on the table. */
    static final long ENDED_MS = 8_000;
    static final int MAX_POINTS = 6, MAX_LINES = 80;

    /** What going back needs from the session. */
    interface Table {
        /** A person (not a bot) still in the game. */
        boolean person(int seat);
        /** Whose browser is reading the table: an absent player is not waited for. */
        boolean present(int seat, long now);
        /** The session's own state that a snapshot of the game does not hold, such as the table's turn counter. */
        Object save();
        /** The table agreed: any priority prompt open now is released, so the engine reaches the moment to go back from. */
        void released();
        /** The game went back to `point`, asked for by `asker`: the session restores what it saved and tells everyone. */
        void rewound(Point point, int asker);
        /** Something every seat sees changed. */
        void changed();
    }

    /** A moment to go back to. `drawn` counts each seat's cards drawn so far, to tell what going back would draw again. */
    record Point(int id, String label, int turn, boolean combatMarked, GameMemento memento, int logSize, int[] drawn, Object saved) {}

    private static final class Request {
        final int seat; final Point point; final long until;
        final boolean[] waiting = new boolean[4], accepted = new boolean[4];
        Request(int seat, Point point, long until) { this.seat = seat; this.point = point; this.until = until; }
    }
    private record Ended(int seat, String outcome, Integer by, long at) {}

    private final Game game;
    private final Table table;
    /** Oldest first. Only the engine thread adds or drops points; views read them under the lock. */
    private final Deque<Point> points = new ArrayDeque<>();
    private final int[] drawn = new int[4];
    private int nextId = 1, lastTurn = -1;
    private boolean combatMarked;
    private Request request;
    private Ended ended;
    /** The point the table agreed on and the seat that asked, until the engine goes back there. */
    private Point approved;
    private int approvedBy = -1;
    private volatile boolean restoring;

    Rewinds(Game game, Table table) { this.game = game; this.table = table; }

    private List<Player> players() { return new ArrayList<>(game.getRegisteredPlayers()); }
    private int seatOf(Player player) { return players().indexOf(player); }

    // ---------- Engine thread ----------

    /** A card moved from a library to a hand: what going back past this moment would draw again. */
    void moved(forge.game.zone.ZoneView from, forge.game.zone.ZoneView to) {
        if (from == null || to == null || from.zoneType() != ZoneType.Library || to.zoneType() != ZoneType.Hand || to.player() == null) return;
        int seat = 0;
        for (Player player : game.getRegisteredPlayers()) { if (player.getView() == to.player()) { synchronized (this) { drawn[seat]++; } return; } seat++; }
    }

    /**
     * Every priority: marks the start of a turn and of its combat, then holds while the table answers a request and goes
     * back once it agreed. Called before the player with priority is asked anything.
     */
    void priority() {
        var ph = game.getPhaseHandler();
        Player owner = ph.getPlayerTurn();
        if (owner != null && ph.getTurn() != lastTurn) {
            lastTurn = ph.getTurn();
            combatMarked = false;
            mark("Start of " + whose(ph) + "'s turn");
        } else if (owner != null && ph.getPhase() == PhaseType.COMBAT_BEGIN && !combatMarked) {
            combatMarked = true;
            mark("Start of " + whose(ph) + "'s combat");
        }
        synchronized (this) {
            try {
                while (request != null && !game.isGameOver()) {
                    expire(System.currentTimeMillis());
                    if (request != null) wait(100);
                }
            } catch (InterruptedException closing) { Thread.currentThread().interrupt(); return; }
        }
        goBackIfAgreed();
    }

    /** The player whose turn it is, or both of the team that shares it in Two-Headed Giant. */
    private static String whose(forge.game.phase.PhaseHandler ph) {
        return ph.getActivePlayers().stream().map(Player::getName).collect(java.util.stream.Collectors.joining(" and "));
    }

    /**
     * A spell about to be cast: the moment before it, while nothing has moved yet. Copies are not cast by anyone. Returns the
     * point's id, or 0 when none was taken.
     */
    int beforeCast(SpellAbility sa) {
        if (sa == null || !sa.isSpell() || sa.isCopied() || sa.getActivatingPlayer() == null || lastTurn < 0) return 0;
        var host = sa.getHostCard();
        String what = host == null || host.isFaceDown() ? "a face-down spell" : host.getName();
        return mark("Before " + sa.getActivatingPlayer().getName() + " cast " + what);
    }

    /** A cast that did not happen (the player cancelled it): its moment names something nobody did. */
    synchronized void forget(int id) {
        if (id > 0 && !points.isEmpty() && points.peekLast().id() == id) points.removeLast();
    }

    private int mark(String label) {
        boolean anyHuman = false;
        for (int i = 0; i < 4; i++) { if (table.person(i)) { anyHuman = true; break; } }
        if (!anyHuman) return 0;
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        long used = rt.totalMemory() - rt.freeMemory();
        if (used > max * 60L / 100L) {
            synchronized (this) { while (points.size() > 2) points.removeFirst(); }
        }
        if (used > max * 88L / 100L || (used > max * 78L / 100L && !label.startsWith("Start of "))) return 0;
        GameMemento memento;
        try { memento = GameMemento.capture(game); }
        catch (RuntimeException | OutOfMemoryError failed) { System.err.println("Rewind point skipped: " + failed); return 0; }
        Object saved = table.save();
        int turn = game.getPhaseHandler().getTurn();
        synchronized (this) {
            int id = nextId++;
            points.addLast(new Point(id, label, turn, combatMarked, memento, game.getGameLog().size(), drawn.clone(), saved));
            // This turn and the one before; never more than MAX_POINTS.
            while (!points.isEmpty() && (points.peekFirst().turn() < turn - 1 || points.size() > MAX_POINTS)) points.removeFirst();
            return id;
        }
    }

    /**
     * Goes back to the moment the table agreed on, if any. From a priority prompt that was released for it, the caller then
     * answers nothing, and Forge's loop asks whoever has priority at that moment. True when the game went back.
     */
    boolean goBackIfAgreed() {
        Point point; int asker;
        synchronized (this) {
            point = approved; asker = approvedBy;
            approved = null; approvedBy = -1;
        }
        if (point == null || game.isGameOver()) return false;
        restoring = true;
        try { return goBack(point, asker); }
        finally { restoring = false; }
    }

    /** True while the engine thread is putting an earlier moment back: the game is then half one moment, half the other. */
    boolean restoring() { return restoring; }

    private boolean goBack(Point point, int asker) {
        game.fireEvent(new GameEventSnapshotRestored(true));
        boolean restored = point.memento().restore();
        if (!restored) {
            game.fireEvent(new GameEventSnapshotRestored(false));
            System.err.println("Rewind refused: " + point.memento().problems);
            return false;
        }
        if (!point.memento().problems.isEmpty()) System.err.println("Rewind problems: " + point.memento().problems);
        game.getGameLog().truncateTo(point.logSize());
        refreshViews();
        game.fireEvent(new GameEventSnapshotRestored(false));
        // Forge's own undo history describes a game that no longer happened.
        game.getUndoManager().barrier("Rewound");
        synchronized (this) {
            System.arraycopy(point.drawn(), 0, drawn, 0, 4);
            lastTurn = point.turn();
            combatMarked = point.combatMarked();
            // Moments after this one never happened now; this one stays, to go back to again.
            while (!points.isEmpty() && points.peekLast().id() > point.id()) points.removeLast();
        }
        String who = asker >= 0 && asker < 4 ? players().get(asker).getName() : "a player";
        game.getGameLog().add(GameLogEntryType.STACK_RESOLVE, "Rewound to " + lower(point.label()) + ", asked by " + who + ".");
        table.rewound(point, asker);
        return true;
    }

    private void refreshViews() {
        game.getTriggerHandler().resetActiveTriggers();
        for (Player p : game.getPlayers()) { p.updateAllZonesForView(); p.updateManaForView(); }
        game.updateStackForView(); game.updatePhaseForView(); game.updatePlayerTurnForView();
        game.updateTurnForView(); game.updateCombatForView();
        game.fireEvent(new GameEventCardStatsChanged(game.getCardsInGame()));
        game.fireEvent(new GameEventPlayerStatsChanged(game.getPlayers()));
    }

    // ---------- Players ----------

    /**
     * A seat asks to go back to a point. Only one request is open at a time. The game holds at its next priority until every
     * other person still in the game and at the table has answered; bots agree. With nobody to ask, it is agreed at once.
     */
    void ask(int seat, int pointId, long now) {
        boolean agreed;
        synchronized (this) {
            if (!table.person(seat)) throw new IllegalStateException("Only a player in the game can ask to go back");
            if (request != null || approved != null) throw new IllegalStateException("The table is already answering a request");
            Point point = points.stream().filter(p -> p.id() == pointId).findFirst().orElseThrow(() -> new IllegalStateException("That moment is no longer available"));
            var next = new Request(seat, point, now + VOTE_MS);
            for (int other = 0; other < 4; other++) next.waiting[other] = other != seat && table.person(other) && table.present(other, now);
            request = next;
            ended = null;
            agreed = settle();
        }
        if (agreed) table.released();
        table.changed();
    }

    /** "accept" or "decline" from a seat being asked, "withdraw" from the one who asked. */
    void answer(int seat, String action, long now) {
        boolean agreed;
        synchronized (this) {
            expire(now);
            if (request == null) throw new IllegalStateException("Nothing to answer");
            switch (action) {
                case "accept" -> { if (!request.waiting[seat]) throw new IllegalStateException("Not asked"); request.accepted[seat] = true; }
                case "decline" -> { if (!request.waiting[seat]) throw new IllegalStateException("Not asked"); end("declined", seat, now); }
                case "withdraw" -> { if (request.seat != seat) throw new IllegalStateException("Not yours"); end("withdrawn", null, now); }
                default -> throw new IllegalArgumentException("Unknown rewind action");
            }
            agreed = settle();
        }
        if (agreed) table.released();
        table.changed();
    }

    /** Closes the request once everyone asked agreed. True when it did. Holds the lock. */
    private boolean settle() {
        if (request == null) return false;
        for (int seat = 0; seat < 4; seat++) if (request.waiting[seat] && !request.accepted[seat]) return false;
        approved = request.point; approvedBy = request.seat;
        request = null;
        notifyAll();
        return true;
    }

    private void end(String outcome, Integer by, long now) {
        ended = new Ended(request.seat, outcome, by, now);
        request = null;
        notifyAll();
    }

    /** Ends a request nobody finished answering in time. */
    synchronized void expire(long now) {
        // Never calls back into the session here: views read this under the session's own lock.
        if (request != null && now >= request.until) end("expired", null, now);
    }

    // ---------- View ----------

    /** The points (newest first, with what each would undo), the open request, and how the last one ended. */
    synchronized JsonObject json(long now) {
        expire(now);
        List<GameLogEntry> log = game.getGameLog().getAllEntries();
        var shared = GameLogVerbosity.MEDIUM.getIncludedTypes();
        JsonObject out = new JsonObject();
        JsonArray list = new JsonArray();
        var newestFirst = new ArrayList<>(points);
        java.util.Collections.reverse(newestFirst);
        for (Point point : newestFirst) list.add(pointJson(point, log, shared));
        out.add("points", list);
        if (request != null) {
            JsonObject r = new JsonObject();
            r.addProperty("seat", request.seat);
            r.add("point", pointJson(request.point, log, shared));
            r.addProperty("remainingMs", Math.max(0, request.until - now));
            r.addProperty("totalMs", VOTE_MS);
            JsonArray waiting = new JsonArray(), accepted = new JsonArray();
            for (int seat = 0; seat < 4; seat++) {
                if (request.waiting[seat]) waiting.add(seat);
                if (request.accepted[seat]) accepted.add(seat);
            }
            r.add("waiting", waiting); r.add("accepted", accepted);
            out.add("request", r);
        }
        if (ended != null && now - ended.at() < ENDED_MS) {
            JsonObject e = new JsonObject();
            e.addProperty("seat", ended.seat()); e.addProperty("outcome", ended.outcome());
            if (ended.by() != null) e.addProperty("by", ended.by());
            out.add("ended", e);
        }
        return out;
    }

    private JsonObject pointJson(Point point, List<GameLogEntry> log, java.util.Set<GameLogEntryType> shared) {
        JsonObject p = new JsonObject();
        p.addProperty("id", point.id());
        p.addProperty("label", point.label());
        var lines = new ArrayList<String>();
        // Forge keeps the log oldest first internally; the shared table log leaves out per-seat information.
        for (int i = Math.min(point.logSize(), log.size()); i < log.size(); i++) if (shared.contains(log.get(i).type())) lines.add(log.get(i).message());
        int more = Math.max(0, lines.size() - MAX_LINES);
        JsonArray undoes = new JsonArray();
        for (String line : lines.subList(more, lines.size())) undoes.add(line);
        p.add("undoes", undoes);
        if (more > 0) p.addProperty("more", more);
        JsonArray draws = new JsonArray();
        for (int seat = 0; seat < 4; seat++) if (drawn[seat] > point.drawn()[seat]) {
            JsonObject d = new JsonObject(); d.addProperty("seat", seat); d.addProperty("count", drawn[seat] - point.drawn()[seat]); draws.add(d);
        }
        if (!draws.isEmpty()) p.add("draws", draws);
        return p;
    }

    private static String lower(String label) { return label.isEmpty() ? label : Character.toLowerCase(label.charAt(0)) + label.substring(1); }
}
