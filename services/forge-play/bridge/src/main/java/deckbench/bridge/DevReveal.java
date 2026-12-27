package deckbench.bridge;

import forge.game.Game;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Development only: what each bot is thinking and the bots' hands, shown at the local table. On only when the bridge runs with
 * {@code FORGE_DEV_REVEAL=1}, which only the local compose file sets; a deployed bridge never publishes either.
 */
public final class DevReveal {
    private DevReveal() {}
    /** The bot thoughts one match keeps, newest last. */
    static final int LINES = 300;
    private static volatile boolean on = enabled(System.getenv());
    /** Whether the environment asks for the reveal: exactly {@code FORGE_DEV_REVEAL=1}. */
    static boolean enabled(Map<String, String> env) { return "1".equals(env.get("FORGE_DEV_REVEAL")); }
    public static boolean on() { return on; }
    /** For tests. */
    static void setOn(boolean value) { on = value; }

    public record Thought(int n, long at, int seat, String text) {}
    /** One match's thoughts, attributed to a seat by the bot's name at the start of the line. */
    static final class Log {
        private final List<String> names;
        private final ArrayDeque<Thought> lines = new ArrayDeque<>();
        private final Runnable changed;
        private int n;
        Log(List<String> names, Runnable changed) { this.names = List.copyOf(names); this.changed = changed; }
        void add(String line) {
            synchronized (this) {
                lines.addLast(new Thought(++n, System.currentTimeMillis(), seatOf(line, names), line.length() > 2000 ? line.substring(0, 2000) : line));
                while (lines.size() > LINES) lines.removeFirst();
            }
            if (changed != null) changed.run();
        }
        synchronized List<Thought> all() { return new ArrayList<>(lines); }
    }

    private static final Map<Game, Log> logs = new WeakHashMap<>();
    /** The match's log, or null when the reveal is off. */
    static Log open(Game game, List<String> names, Runnable changed) {
        if (!on) return null;
        var log = new Log(names, changed);
        synchronized (logs) { logs.put(game, log); }
        return log;
    }
    /** The match is over: its log goes (the log's listener holds the match, so a weak key alone would never let go). */
    static void close(Game game) { synchronized (logs) { logs.remove(game); } }
    /** A bot's line about this game: kept for the table when the reveal is on, dropped otherwise. */
    public static void say(Game game, String line) {
        if (!on || game == null || line == null) return;
        Log log;
        synchronized (logs) { log = logs.get(game); }
        if (log != null) log.add(line);
    }

    /**
     * The seat a line is about: "Bot A2 | ...", "ADVICE for Bot A2 | ...", "Bot A2: ...", or "seat 2: ..." (the deck plan's
     * corrections); -1 when it names none. The longest matching name wins, so "Bot A" never takes "Bot A2"'s lines.
     */
    static int seatOf(String line, List<String> names) {
        String body = line.startsWith("ADVICE for ") ? line.substring("ADVICE for ".length()) : line;
        var plan = java.util.regex.Pattern.compile("\\bseat (\\d)\\b").matcher(line);
        int best = -1, length = 0;
        for (int seat = 0; seat < names.size(); seat++) {
            String name = names.get(seat);
            if (name == null || name.isEmpty() || name.length() <= length || !body.startsWith(name)) continue;
            if (body.length() == name.length() || " |:".indexOf(body.charAt(name.length())) >= 0) { best = seat; length = name.length(); }
        }
        if (best < 0 && plan.find()) { int seat = Integer.parseInt(plan.group(1)); if (seat < names.size()) best = seat; }
        return best;
    }
}
