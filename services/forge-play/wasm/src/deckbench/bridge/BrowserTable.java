// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * One match for the player whose browser runs it, against bots: BridgeServer's part for a game without a server. The page
 * (Page) asks what the site asks the bridge, and hears of every change as it would from the bridge's stream.
 */
final class BrowserTable {
    /** Views are compared at most this often, as the server's stream paces itself. */
    private static final long LOOK_MS = 50;
    private static MatchSession match;
    private static int seat;
    private static long lookedAt;
    private static String shown = "";

    /**
     * Page.start() is { seat, match, botPaceMs, readMs, seed, work, save }: the player's seat, what the site would send POST
     * /session, and the server's FORGE_BOT_PACE_MS and FORGE_READ_MS. Only to repeat a game, the seed of its shuffles and the work
     * a bot's decision is given for every 6 seconds it would have, which also writes each decision to the console. Only to go on
     * with a game, the last text its engine gave Page.save(); one it cannot play on makes Page.failed() hear "save: " and why.
     */
    public static void main(String[] args) {
        try {
            System.setProperty("user.home", "/home");
            // Scripts load as cards are met: loading them all takes far longer here than on the server.
            System.setProperty("forge.lazy", "true");
            // It names its caller from the stack, which WebAssembly does not have.
            System.setProperty("tinylog.provider", "nop");
            unpack();
            var threads = new BrowserThreads(BrowserTable::listen);
            forge.util.ThreadUtil.host = threads;
            HeadlessPlatform.initialize("/forge/", threads);
            var start = JsonParser.parseString(Page.start()).getAsJsonObject();
            if (start.has("seed")) System.setProperty("play.seed", start.get("seed").getAsString());
            loadBot(start);
            seat = start.get("seat").getAsInt();
            match = TableProtocol.open(start.get("match").toString());
            match.setBotPace(start.get("botPaceMs").getAsLong());
            match.setReadTime(start.get("readMs").getAsLong());
            match.onResult(Page::result);
            match.onTurnSave(Page::save);
            if (start.has("save") && !start.get("save").isJsonNull()) match.resume(start.get("save").getAsString());
            threads.every(250, "clocks", () -> match.tickClocks(System.currentTimeMillis()));
            match.start();
            if (match.refused() != null) { Page.failed(match.refused()); return; }
            // The game is over; the table still asks about it until the page closes.
            for (;;) threads.sleep(60_000);
        } catch (Throwable error) {
            error.printStackTrace();
            Page.failed(String.valueOf(error.getMessage()));
        }
    }
    /** TableProtocol's rule: the bots are the project's unless the match asks for Forge's. Without its models there is no game: the page goes to the server. */
    private static void loadBot(JsonObject start) throws java.io.IOException {
        var bots = start.getAsJsonObject("match").get("bots");
        if (bots != null && bots.getAsString().equals("forge")) return;
        rl.play.BrowserBot.settings();
        if (start.has("work")) System.setProperty("play.budget.events", start.get("work").getAsString());
        MatchSession.setBotAgent(rl.play.BrowserBot.load());
        if (start.has("work")) rl.play.BrowserBot.trace(System.out::println);
    }
    private static void listen(long ms) {
        String request = match == null ? "" : Page.next();
        if (!request.isEmpty()) { answer(JsonParser.parseString(request).getAsJsonObject()); lookedAt = 0; return; }
        long now = System.currentTimeMillis();
        if (match != null && now - lookedAt >= LOOK_MS) { lookedAt = now; look(); }
        Page.pause(Math.min(ms, 100));
    }
    private static void look() {
        var view = match.view(seat);
        String key = TableProtocol.changeKey(view);
        if (key.equals(shown)) return;
        shown = key;
        Page.view(view.toString());
    }
    /** The statuses are BridgeServer's. */
    private static void answer(JsonObject request) {
        int n = request.get("n").getAsInt();
        String action = request.get("action").getAsString();
        try {
            if (action.equals("view")) { Page.reply(n, 200, match.view(seat).toString()); return; }
            TableProtocol.act(match, seat, action, () -> request.get("body").toString());
            Page.reply(n, 200, "{\"accepted\":true}");
        }
        catch (IllegalStateException moved) { Page.reply(n, 409, "{\"error\":\"Decision/session conflict\"}"); }
        catch (IllegalArgumentException | com.google.gson.JsonParseException wrong) { Page.reply(n, 400, "{\"error\":\"Invalid request\"}"); }
        catch (Exception error) { error.printStackTrace(); Page.reply(n, 500, "{\"error\":\"Service error\"}"); }
    }

    /** Writes pack.mjs's files to the engine's in-memory disk: path length, path, size and bytes, over and over. */
    private static void unpack() throws java.io.IOException {
        int length = Page.dataLength();
        var pack = new byte[length * 2];
        for (int from = 0, at = 0; from < length; ) {
            String part = Page.data(from, Math.min(from + 32768, length));
            for (int i = 0; i < part.length(); i++) { char c = part.charAt(i); pack[at++] = (byte) c; pack[at++] = (byte) (c >> 8); }
            from += part.length();
        }
        var numbers = java.nio.ByteBuffer.wrap(pack).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        // A last odd byte is padded, so fewer than four left is the end.
        while (numbers.remaining() >= 4) {
            var name = new byte[numbers.getInt()];
            numbers.get(name);
            var path = Path.of(new String(name, StandardCharsets.UTF_8));
            int size = numbers.getInt();
            Files.createDirectories(path.getParent());
            try (var out = Files.newOutputStream(path)) { out.write(pack, numbers.position(), size); }
            numbers.position(numbers.position() + size);
        }
    }
}
