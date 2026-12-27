// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogVerbosity;
import forge.game.GameState;
import forge.game.player.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Development only: a bot played badly, and the person at the table flags it. The flag keeps what is needed to read and replay
 * the case later: Forge's own dump of the game (the text GameState can apply to a new game), the bots' recent thinking, the
 * game log, each seat's deck and the comment. Only a bridge with the reveal on (FORGE_DEV_REVEAL=1) answers a flag.
 */
final class BotFlag {
    private BotFlag() {}
    static final int COMMENT_CHARS = 4000, LOG_LINES = 400;

    static JsonObject build(Game game, List<MatchSession.Seat> seats, List<DevReveal.Thought> thoughts, int by, String comment, long at) {
        JsonObject flag = new JsonObject();
        flag.addProperty("version", 1);
        flag.addProperty("at", at);
        flag.addProperty("by", by);
        flag.addProperty("comment", comment == null ? "" : Incident.clip(comment.strip(), COMMENT_CHARS));
        var phase = game.getPhaseHandler();
        flag.addProperty("turn", phase.getTurn());
        if (phase.getPhase() != null) flag.addProperty("phase", phase.getPhase().name());
        List<Player> players = game.getRegisteredPlayers();
        flag.addProperty("active", players.indexOf(phase.getPlayerTurn()));
        flag.addProperty("priority", players.indexOf(phase.getPriorityPlayer()));
        JsonArray seatsJson = new JsonArray();
        for (int i = 0; i < seats.size(); i++) {
            var seat = seats.get(i);
            JsonObject s = new JsonObject();
            s.addProperty("seat", i);
            s.addProperty("name", seat.name());
            s.addProperty("bot", seat.bot());
            JsonArray commanders = new JsonArray();
            seat.commanders().forEach(commanders::add);
            s.add("commanders", commanders);
            JsonArray main = new JsonArray();
            for (var card : seat.main()) main.add(card.count() + " " + card.name());
            s.add("main", main);
            if (i < players.size()) {
                s.addProperty("life", players.get(i).getLife());
                s.addProperty("lost", players.get(i).hasLost());
            }
            seatsJson.add(s);
        }
        flag.add("seats", seatsJson);
        flag.addProperty("state", state(game));
        flag.add("thoughts", MatchSession.thoughtsJson(thoughts));
        JsonArray log = new JsonArray();
        for (String line : log(game)) log.add(line);
        flag.add("log", log);
        return flag;
    }

    /** Forge's text dump of the whole game, which GameState.applyToGame sets up again; the error when the dump fails. */
    static String state(Game game) {
        try {
            var state = new GameState();
            state.initFromGame(game);
            return state.toString();
        } catch (RuntimeException failed) {
            return "# The game state could not be dumped: " + failed;
        }
    }

    /** The shared table log, oldest first, the last LOG_LINES lines. */
    static List<String> log(Game game) {
        var entries = new ArrayList<GameLogEntry>(game.getGameLog().getLogEntriesForVerbosity(GameLogVerbosity.MEDIUM));
        Collections.reverse(entries);
        var lines = new ArrayList<String>();
        for (var entry : entries.subList(Math.max(0, entries.size() - LOG_LINES), entries.size())) lines.add(entry.message());
        return lines;
    }
}
