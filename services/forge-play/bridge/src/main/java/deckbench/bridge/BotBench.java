// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

/**
 * Bot-only games on fixed decks, timing every decision of the bot agent (FORGE_BOT_AGENT, the lab's bot by default). Writes
 * report.md, decisions.csv and games.csv to the output directory: the benchmark the bot speed and deck plan items are judged on.
 *
 * <pre>java -cp "target/classes:target/dependency/*" deckbench.bridge.BotBench --decks data/bench/decks.json --games 12 --out bench</pre>
 *
 * Options: --games N (default 12), --turns N (a game still going after this turn ends as unfinished; default 40),
 * --ffa (free-for-all instead of 2v2), --out DIR (default bench). Decks: {"decks":[{"name","commanders":[..],"main":[{"name","count"}]}]},
 * four of them. In 2v2 the games cycle through the three ways to pair four decks, each team taking the first seat in turn.
 */
public final class BotBench {
    /** Permanents on the whole battlefield: below QUIET a quiet board, from CROWDED up a crowded one. */
    static final int QUIET = 30, CROWDED = 60;

    record Deck(String name, List<MatchSession.CardEntry> main, List<String> commanders, DeckPlan plan) {}
    record Game(int index, int[] decks, int turns, long wallMs, String result, Set<Integer> winners) {}
    record Row(int game, rl.play.Timings.Entry e) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = options(args);
        List<Deck> decks = readDecks(Path.of(opt.getOrDefault("decks", "data/bench/decks.json")));
        if (decks.size() != 4) throw new IllegalArgumentException("The benchmark seats four decks, found " + decks.size());
        int games = Integer.parseInt(opt.getOrDefault("games", "12")), maxTurns = Integer.parseInt(opt.getOrDefault("turns", "40"));
        boolean ffa = opt.containsKey("ffa"), plans = !opt.containsKey("no-plans");
        Path out = Path.of(opt.getOrDefault("out", "bench"));
        Files.createDirectories(out);

        HeadlessPlatform.initialize(System.getenv().getOrDefault("FORGE_ASSETS", "/opt/forge-source/forge/forge-gui/"));
        String agent = Optional.ofNullable(System.getenv("FORGE_BOT_AGENT")).filter(s -> !s.isBlank()).orElse(BotAgent.DEFAULT_AGENT);
        MatchSession.setBotAgent(BotAgent.fromEnvironment());
        MatchSession.setFreeForAll(ffa);

        var rows = Collections.synchronizedList(new ArrayList<Row>());
        var results = new ArrayList<Game>();
        int[] current = {0};
        // Each engine game is the match being played when its first decision arrives. A game cut at the turn limit can play on
        // after its match is closed (a search taken back can undo the end): its decisions are not counted, and the game is ended
        // again from here, on its engine thread, between two decisions.
        var games0 = new IdentityHashMap<forge.game.Game, Integer>();
        var ended = Collections.newSetFromMap(new IdentityHashMap<forge.game.Game, Boolean>());
        rl.play.Timings.listen(e -> {
            int index;
            synchronized (games0) {
                if (ended.contains(e.game())) {
                    try { e.game().setGameOver(forge.game.GameEndReason.Draw); } catch (RuntimeException raced) { /* ending anyway */ }
                    return;
                }
                index = games0.computeIfAbsent(e.game(), k -> current[0]);
            }
            rows.add(new Row(index, e));
        });
        for (int g = 0; g < games; g++) {
            current[0] = g;
            int[] seatDecks = arrangement(g, ffa);
            var seats = new ArrayList<MatchSession.Seat>();
            for (int s = 0; s < 4; s++) {
                Deck d = decks.get(seatDecks[s]);
                seats.add(new MatchSession.Seat("Bot " + (s + 1), true, d.main(), d.commanders(), null, plans ? d.plan() : null));
            }
            long t0 = System.nanoTime();
            String result;
            int turn = 0;
            Set<Integer> winners = new TreeSet<>();
            try (var match = new MatchSession(seats, new MatchSession.Clock("none", 0, 0))) {
                match.start();
                while (true) {
                    Thread.sleep(500);
                    String status = match.status();
                    JsonObject view = match.view(0);
                    if (view.has("turn")) turn = view.get("turn").getAsInt();
                    if (status.equals("finished")) { result = outcome(view, seatDecks, ffa, winners); break; }
                    if (status.equals("failed")) { result = "failed: " + match.failure(); break; }
                    if (turn > maxTurns) { result = "unfinished"; break; }
                }
            } catch (RuntimeException error) {
                result = "failed: " + error;
            }
            synchronized (games0) { games0.forEach((engineGame, index) -> { if (index <= current[0]) ended.add(engineGame); }); }
            var game = new Game(g, seatDecks, turn, (System.nanoTime() - t0) / 1_000_000, result, winners);
            results.add(game);
            System.out.printf(Locale.ROOT, "BENCH game %d/%d: %s | turn %d | %.0f s%n", g + 1, games, result, turn, game.wallMs() / 1000.0);
        }
        rl.play.Timings.listen(null);
        List<Row> all;
        synchronized (rows) { all = new ArrayList<>(rows); }
        Files.writeString(out.resolve("decisions.csv"), decisionsCsv(all), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("games.csv"), gamesCsv(results, decks), StandardCharsets.UTF_8);
        String report = report(all, results, decks, agent, ffa, maxTurns);
        Files.writeString(out.resolve("report.md"), report, StandardCharsets.UTF_8);
        System.out.println(report);
        System.exit(0);
    }

    /** Which deck sits in each seat. 2v2: seats 0 and 2 are one team; six arrangements cover every pairing with each team first. */
    static int[] arrangement(int game, boolean ffa) {
        if (ffa) { int r = game % 4; return new int[]{r, (r + 1) % 4, (r + 2) % 4, (r + 3) % 4}; }
        int[][] teams = {{0, 1, 2, 3}, {0, 2, 1, 3}, {0, 3, 1, 2}};
        int[] t = teams[(game / 2) % 3];
        int[] a = game % 2 == 0 ? new int[]{t[0], t[1]} : new int[]{t[2], t[3]}, b = game % 2 == 0 ? new int[]{t[2], t[3]} : new int[]{t[0], t[1]};
        return new int[]{a[0], b[0], a[1], b[1]};
    }

    /** "team A" / "team B" / "seat N" / "draw", filling winners with the winning decks. */
    static String outcome(JsonObject view, int[] seatDecks, boolean ffa, Set<Integer> winners) {
        if (!view.has("result")) return "finished without a result";
        JsonObject r = view.getAsJsonObject("result");
        if (ffa || r.has("winnerSeat")) {
            if (!r.has("winnerSeat")) return "draw";
            int seat = r.get("winnerSeat").getAsInt();
            winners.add(seatDecks[seat]);
            return "seat " + (seat + 1);
        }
        int a = r.get("A").getAsInt(), b = r.get("B").getAsInt();
        if (a == 2 && b < 2) { winners.add(seatDecks[0]); winners.add(seatDecks[2]); return "team A"; }
        if (b == 2 && a < 2) { winners.add(seatDecks[1]); winners.add(seatDecks[3]); return "team B"; }
        return "draw " + a + "-" + b;
    }

    static String answers(int options) { return options <= 2 ? options + " answers" : options <= 4 ? "3-4 answers" : options <= 8 ? "5-8 answers" : "9+ answers"; }

    static String source(rl.play.Timings.Entry e) {
        if (e.fallback()) return "watchdog fallback";
        if (e.by() != null && e.by().contains("clear choice")) return "step model alone";
        if ("1 legal action".equals(e.by())) return "one legal answer";
        return "search";
    }

    static String board(int permanents) { return permanents < QUIET ? "quiet" : permanents < CROWDED ? "busy" : "crowded"; }

    static String report(List<Row> rows, List<Game> games, List<Deck> decks, String agent, boolean ffa, int maxTurns) {
        var sb = new StringBuilder("# Bot benchmark\n\n");
        long decisionNs = rows.stream().mapToLong(r -> r.e().ns()).sum(), wallMs = games.stream().mapToLong(Game::wallMs).sum();
        sb.append(String.format(Locale.ROOT, "Agent `%s`, %s, %d games (a game still going after turn %d is unfinished). Boards: quiet under %d permanents on the battlefield, crowded from %d.%n%n",
            agent, ffa ? "free-for-all" : "2v2", games.size(), maxTurns, QUIET, CROWDED));
        sb.append(String.format(Locale.ROOT, "%d decisions took %.0f s of %.0f s of play (%.0f%%). Cut by the budget: %d decisions (%.1f%%). Over the watchdog limit: %d.%n%n",
            rows.size(), decisionNs / 1e9, wallMs / 1000.0, wallMs == 0 ? 0 : 100.0 * decisionNs / 1e6 / wallMs,
            rows.stream().filter(r -> r.e().cut()).count(), pct(rows.stream().filter(r -> r.e().cut()).count(), rows.size()), rows.stream().filter(r -> r.e().fallback()).count()));

        sb.append("## Time per kind of decision\n\n");
        table(sb, rows, r -> r.e().type(), decisionNs);
        sb.append("\n## Time per board\n\n");
        table(sb, rows, r -> board(r.e().permanents()), decisionNs);
        sb.append("\n## Kind of decision on each board\n\n");
        table(sb, rows, r -> r.e().type() + " · " + board(r.e().permanents()), decisionNs);
        sb.append("\n## Priority by number of answers\n\nA priority decision always offers passing; 2 answers is passing or one play.\n\n");
        table(sb, rows.stream().filter(r -> r.e().type().equals("PRIORITY")).toList(), r -> answers(r.e().options()), decisionNs);
        sb.append("\n## Priority by how it was answered\n\nThe step model answers alone when its choice is clear; one legal answer needs no search.\n\n");
        table(sb, rows.stream().filter(r -> r.e().type().equals("PRIORITY")).toList(), r -> source(r.e()), decisionNs);

        sb.append("\n## Decks\n\n| Deck | Games | Wins | Win rate | Bot time per game |\n|---|---|---|---|---|\n");
        for (int d = 0; d < decks.size(); d++) {
            int deck = d;
            var played = games.stream().filter(g -> Arrays.stream(g.decks()).anyMatch(x -> x == deck)).toList();
            long wins = played.stream().filter(g -> g.winners().contains(deck)).count();
            double secs = 0;
            for (var g : played) for (int s = 0; s < 4; s++) if (g.decks()[s] == deck) {
                int seat = s;
                secs += rows.stream().filter(r -> r.game() == g.index() && r.e().seat() == seat).mapToLong(r -> r.e().ns()).sum() / 1e9;
            }
            sb.append(String.format(Locale.ROOT, "| %s | %d | %d | %.0f%% | %.0f s |%n", decks.get(d).name(), played.size(), wins, pct(wins, played.size()), played.isEmpty() ? 0 : secs / played.size()));
        }
        sb.append("\n## Games\n\n| # | Seats 1-4 | Result | Turns | Time |\n|---|---|---|---|---|\n");
        for (var g : games) {
            var names = Arrays.stream(g.decks()).mapToObj(d -> decks.get(d).name()).toList();
            sb.append(String.format(Locale.ROOT, "| %d | %s | %s | %d | %.0f s |%n", g.index() + 1, String.join(" · ", names), g.result().replace("|", "/"), g.turns(), g.wallMs() / 1000.0));
        }
        return sb.toString();
    }

    static void table(StringBuilder sb, List<Row> rows, Function<Row, String> key, long totalNs) {
        var groups = new TreeMap<String, List<Row>>();
        for (var r : rows) groups.computeIfAbsent(key.apply(r), k -> new ArrayList<>()).add(r);
        sb.append("| | Decisions | Mean | Median | p95 | Max | Total | Share | Cut |\n|---|---|---|---|---|---|---|---|---|\n");
        for (var e : groups.entrySet()) {
            long[] ns = e.getValue().stream().mapToLong(r -> r.e().ns()).sorted().toArray();
            long sum = Arrays.stream(ns).sum(), cut = e.getValue().stream().filter(r -> r.e().cut()).count();
            sb.append(String.format(Locale.ROOT, "| %s | %d | %.0f ms | %.0f ms | %.0f ms | %.0f ms | %.1f s | %.0f%% | %.0f%% |%n", e.getKey(), ns.length,
                sum / 1e6 / ns.length, quantile(ns, 0.5) / 1e6, quantile(ns, 0.95) / 1e6, ns[ns.length - 1] / 1e6, sum / 1e9, pct(sum, totalNs), pct(cut, ns.length)));
        }
    }

    /** The nearest-rank quantile of sorted values. */
    static long quantile(long[] sorted, double q) {
        if (sorted.length == 0) return 0;
        return sorted[Math.max(0, Math.min(sorted.length - 1, (int) Math.ceil(q * sorted.length) - 1))];
    }
    static double pct(double part, double whole) { return whole == 0 ? 0 : 100.0 * part / whole; }

    static String decisionsCsv(List<Row> rows) {
        var sb = new StringBuilder("game,seat,turn,type,options,permanents,ms,cut,fallback,by\n");
        for (var r : rows) {
            var e = r.e();
            sb.append(String.format(Locale.ROOT, "%d,%d,%d,%s,%d,%d,%.1f,%b,%b,%s%n", r.game() + 1, e.seat() + 1, e.turn(), e.type(), e.options(), e.permanents(), e.ns() / 1e6, e.cut(), e.fallback(), source(e)));
        }
        return sb.toString();
    }
    static String gamesCsv(List<Game> games, List<Deck> decks) {
        var sb = new StringBuilder("game,seat1,seat2,seat3,seat4,result,turns,seconds\n");
        for (var g : games) {
            sb.append(g.index() + 1);
            for (int d : g.decks()) sb.append(',').append('"').append(decks.get(d).name().replace("\"", "'")).append('"');
            sb.append(',').append('"').append(g.result().replace("\"", "'")).append('"').append(',').append(g.turns()).append(',').append(g.wallMs() / 1000).append('\n');
        }
        return sb.toString();
    }

    static List<Deck> readDecks(Path file) throws java.io.IOException {
        var list = new ArrayList<Deck>();
        for (var element : JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonArray("decks")) {
            var o = element.getAsJsonObject();
            var main = new ArrayList<MatchSession.CardEntry>();
            for (var c : o.getAsJsonArray("main")) main.add(new MatchSession.CardEntry(c.getAsJsonObject().get("name").getAsString(), c.getAsJsonObject().get("count").getAsInt()));
            var commanders = new ArrayList<String>();
            for (var c : o.getAsJsonArray("commanders")) commanders.add(c.getAsString());
            var plan = o.has("plan") && !o.get("plan").isJsonNull() ? new com.google.gson.Gson().fromJson(o.get("plan"), DeckPlan.class) : null;
            list.add(new Deck(o.get("name").getAsString(), main, commanders, plan));
        }
        return list;
    }

    static Map<String, String> options(String[] args) {
        var map = new HashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("Unexpected argument " + args[i]);
            String key = args[i].substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) map.put(key, args[++i]); else map.put(key, "");
        }
        return map;
    }

    private BotBench() {}
}
