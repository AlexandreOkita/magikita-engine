// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Plays one game the way the server does, with a scripted player against three bots, and writes down what the player was asked
 * and answered, and how the game went. replay.mjs then gives the browser's engine the same answers. The bots are Forge's, or the
 * project's with a fixed amount of work per decision: then every decision is written down too, with the search it took.
 */
final class RecordGame {
    private static final int SETTLE_MS = 100, STALLED_MS = 30_000;
    /** decks.json, the seed, how many answers before the player concedes, the file to write and, for the project's bot, its work (BrowserTable). */
    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[1]);
        int limit = Integer.parseInt(args[2]);
        System.setProperty("play.seed", args[1]);
        boolean own = args.length > 4;
        if (own) { rl.play.BrowserBot.settings(); System.setProperty("play.budget.events", args[4]); }
        HeadlessPlatform.initialize(System.getenv("FORGE_ASSETS"));
        var decisions = new ArrayList<String>();
        if (own) {
            MatchSession.setBotAgent(BotAgent.load(BotAgent.DEFAULT_AGENT));
            rl.play.BrowserBot.trace(line -> { synchronized (decisions) { decisions.add(line); } });
        }
        var out = new JsonObject();
        var start = new JsonObject();
        start.add("seats", seats(Path.of(args[0]), (int) seed));
        start.add("clock", JsonParser.parseString("{\"mode\":\"none\",\"minutes\":0,\"overtime\":0}"));
        start.addProperty("bots", own ? "lab" : "forge");
        out.addProperty("seed", seed);
        if (own) out.addProperty("work", args[4]);
        out.add("match", start);
        var answers = new JsonArray();
        var random = new Random(seed);
        var result = new String[1];
        try (var match = TableProtocol.open(start.toString())) {
            match.onResult(json -> result[0] = json);
            match.start();
            int turn = -1, thisTurn = 0;
            long askedAt = System.currentTimeMillis();
            while (match.status().equals("running") || match.status().equals("created")) {
                var asked = match.channel(0).pending();
                // While another thread still pays for the last answer, the server can ask the old question again for a moment.
                Thread.sleep(SETTLE_MS);
                if (asked != null) askedAt = System.currentTimeMillis();
                else if (System.currentTimeMillis() - askedAt > STALLED_MS) throw new IllegalStateException("The table stopped asking after answer " + answers.size());
                if (asked == null || asked != match.channel(0).pending()) continue;
                if (answers.size() >= limit && match.game().getPhaseHandler().getTurn() > 0) { match.concede(0); continue; }
                int now = match.game().getPhaseHandler().getTurn();
                if (now != turn) { turn = now; thisTurn = 0; }
                // After many answers in a turn it only moves on: a script can take an ability back forever.
                var choices = choose(asked, random, thisTurn++ < 60);
                try { match.channel(0).submit(new DecisionChannel.Reply(asked.id(), asked.version(), "recorded-answer-" + answers.size(), choices)); }
                catch (IllegalStateException withdrawn) { continue; }
                var answer = new JsonObject();
                answer.addProperty("prompt", asked.prompt());
                answer.add("choices", new Gson().toJsonTree(choices));
                answers.add(answer);
            }
            if (match.failure() != null) throw new IllegalStateException("The recorded game failed: " + match.failure());
        }
        out.add("answers", answers);
        synchronized (decisions) { out.add("decisions", new Gson().toJsonTree(decisions)); }
        out.add("result", JsonParser.parseString(result[0]));
        Files.writeString(Path.of(args[3]), out.toString());
        System.exit(0);
    }
    private static JsonArray seats(Path file, int first) throws Exception {
        var decks = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonArray("decks");
        var seats = new JsonArray();
        for (int i = 0; i < 4; i++) {
            var deck = decks.get((first + i) % decks.size()).getAsJsonObject();
            var seat = new JsonObject();
            seat.addProperty("name", i == 0 ? "Player" : "Bot " + i);
            seat.addProperty("bot", i > 0);
            seat.add("main", deck.get("main"));
            seat.add("commanders", deck.get("commanders"));
            seats.add(seat);
        }
        return seats;
    }
    private static List<String> choose(DecisionChannel.Decision asked, Random random, boolean play) {
        var ids = asked.options().stream().map(DecisionChannel.Option::id).toList();
        if (asked.min() != 1 || asked.max() != 1) return ids.subList(0, Math.max(asked.min(), Math.min(1, asked.max())));
        var playable = asked.options().stream().filter(option -> Boolean.TRUE.equals(option.playable())).map(DecisionChannel.Option::id).toList();
        if (play && !playable.isEmpty() && random.nextInt(10) < 8) return List.of(playable.get(random.nextInt(playable.size())));
        if (ids.contains("ok")) return List.of("ok");
        if (!play && ids.contains("cancel")) return List.of("cancel");
        // What the player cannot afford is offered too: leave it.
        var others = new ArrayList<>(asked.options().stream().filter(option -> option.playable() == null && !option.id().equals("cancel")).map(DecisionChannel.Option::id).toList());
        return List.of(!others.isEmpty() ? others.get(random.nextInt(others.size())) : ids.contains("cancel") ? "cancel" : ids.get(0));
    }
}
