// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.JsonObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/**
 * How an app with a window of its own follows this program on a player's computer (services/play-relay/mac). With
 * PLAY_HOST_PANEL=1 each change is one line on the output, "@host " and a JSON object, among whatever else is printed there;
 * the app writes "again" (ask for another code) or "retry" (connect now) as lines on the input. When the input closes, the
 * app is gone and this program ends with it. Without the variable nothing here does anything.
 */
final class HostPanel {
    static final String MARK = "@host ";
    private final PrintStream out;
    private final BlockingQueue<String> commands = new LinkedBlockingQueue<>();
    private String lastGame;

    HostPanel(PrintStream out) { this.out = out; }

    /** Reads the app's commands until the input closes. */
    void listen(InputStream in, Runnable appGone) {
        var reading = new Thread(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null; ) if (line.equals("again") || line.equals("retry")) commands.add(line);
            } catch (IOException closed) { /* As below. */ }
            appGone.run();
        }, "host-panel");
        reading.setDaemon(true); reading.start();
    }
    /** starting, confirm, ready, reconnecting, refused, expired, disconnected, unreachable or replaced. */
    void state(String state) { var line = new JsonObject(); line.addProperty("state", state); tell(line); }
    void confirm(String code, String page) {
        var line = new JsonObject();
        line.addProperty("state", "confirm"); line.addProperty("code", code); line.addProperty("page", page);
        tell(line);
    }
    /** The game being played here, or none (players 0). Only a change is told. */
    void game(int players, int turn) {
        var game = new JsonObject();
        game.addProperty("players", players); game.addProperty("turn", turn);
        if (game.toString().equals(lastGame)) return;
        lastGame = game.toString();
        var line = new JsonObject(); line.add("game", game); tell(line);
    }
    void awaitAgain() throws InterruptedException { commands.clear(); while (!commands.take().equals("again")) { /* Not an answer to this. */ } }
    /** Waits this long, or until the app asks to retry. */
    void rest(long ms) throws InterruptedException { commands.clear(); commands.poll(ms, TimeUnit.MILLISECONDS); }

    private synchronized void tell(JsonObject line) { out.println(MARK + line); out.flush(); }
}
