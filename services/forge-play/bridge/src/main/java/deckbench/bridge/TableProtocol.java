// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Set;

/**
 * What the site says to a match, in JSON, apart from how it arrives: over HTTP to the server ({@link BridgeServer}), or from
 * the page to an engine running in the same browser.
 */
final class TableProtocol {
    private TableProtocol() {}
    private static final Gson GSON = new Gson();

    /**
     * A new match, not started yet. The site sends { seats, clock, bots, mode }; a bare list of seats is a game with the table
     * clock, as before rooms chose one. bots is "forge" when the admin turned the lab bot off; anything else keeps the
     * bridge's own agent. mode is what the table plays (MatchSession.Mode); a site that sends none plays Commander.
     */
    static MatchSession open(String json) {
        var sent = JsonParser.parseString(json);
        var start = new JsonObject();
        if (sent.isJsonArray()) start.add("seats", sent); else start = sent.getAsJsonObject();
        var seats = GSON.fromJson(start.get("seats"), MatchSession.Seat[].class);
        var clock = start.has("clock") ? GSON.fromJson(start.get("clock"), MatchSession.Clock.class) : MatchSession.Clock.TABLE;
        boolean forgeAi = start.has("bots") && "forge".equals(start.get("bots").getAsString());
        var mode = start.get("mode");
        return new MatchSession(List.of(seats), clock, forgeAi, MatchSession.Mode.of(mode == null || mode.isJsonNull() ? null : mode.getAsString()));
    }

    /** What a player can ask of the table from their seat. */
    static final Set<String> ACTIONS = Set.of("decisions", "concede", "leave", "takeback", "pass", "autopass", "read", "rewind", "holds", "stops");
    /** Read only by the actions that need it. */
    interface Body { String read() throws Exception; }
    /** Does it, or throws: IllegalStateException when the table has moved on, IllegalArgumentException for a request that makes no sense. */
    static void act(MatchSession match, int seat, String action, Body body) throws Exception {
        switch (action) {
            case "decisions" -> match.channel(seat).submit(GSON.fromJson(body.read(), DecisionChannel.Reply.class));
            case "concede" -> match.concede(seat);
            case "leave" -> match.leave(seat);
            case "takeback" -> match.takeBack(seat);
            case "pass" -> match.setPassing(seat, on(body));
            case "autopass" -> match.setAutoPass(seat, on(body));
            case "read" -> { var read = object(body); match.read(seat, read.get("item").getAsInt(), read.get("action").getAsString()); }
            case "rewind" -> { var rewind = object(body); match.rewind(seat, rewind.get("action").getAsString(), rewind.has("point") ? rewind.get("point").getAsInt() : null); }
            case "holds" -> match.setHolds(seat, GSON.fromJson(body.read(), MatchSession.Holds.class));
            case "stops" -> match.setStops(seat, GSON.fromJson(body.read(), MatchSession.Stops.class));
            default -> throw new IllegalArgumentException("Unknown action " + action);
        }
        // Someone who leaves is not there to keep the table open.
        if (!action.equals("leave")) match.acted();
    }
    private static JsonObject object(Body body) throws Exception { return JsonParser.parseString(body.read()).getAsJsonObject(); }
    private static boolean on(Body body) throws Exception { return object(body).get("on").getAsBoolean(); }

    /** What counts as a change of a seat's view: everything but the clocks' running milliseconds, which the browser counts down itself. */
    static String changeKey(JsonObject view) {
        var copy = view.deepCopy();
        if (copy.has("clock")) copy.getAsJsonObject("clock").remove("remainingMs");
        if (copy.has("absent")) for (var entry : copy.getAsJsonArray("absent")) entry.getAsJsonObject().remove("remainingMs");
        if (copy.has("clocks")) for (var entry : copy.getAsJsonArray("clocks")) entry.getAsJsonObject().remove("remainingMs");
        if (copy.has("reading")) copy.getAsJsonObject("reading").remove("remainingMs");
        return copy.toString();
    }
}
