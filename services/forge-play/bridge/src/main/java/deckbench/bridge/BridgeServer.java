// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;

/** Private development transport. Next must authenticate membership and derive the seat before forwarding. */
public final class BridgeServer implements AutoCloseable {
    private final HttpServer server;
    private final byte[] authorization;
    // Each open table stream holds a thread, so the pool has room for every seat's streams plus ordinary requests.
    private static final int MAX_STREAMS = 16;
    private final java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(MAX_STREAMS + 8);
    /** A stream ends after this long and the browser opens another with a fresh ticket. */
    private static final long STREAM_MS = 20 * 60_000;
    private final java.util.concurrent.atomic.AtomicInteger streams = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean closing;
    private final byte[] ticketKey;
    /** Sends what went wrong at the table to the site, which outlives this machine. */
    volatile IncidentReporter reporter;
    /** Fly sets this on every machine; a browser request that reached another table's machine is replayed to this one. */
    private final String machineId = System.getenv("FLY_MACHINE_ID");
    private MatchSession session;
    private final String bootId = UUID.randomUUID().toString();
    private volatile String matchId;
    private final Gson gson = new Gson();
    /** Limits for a service that hosts one match and then ends. Zero turns a limit off, as on a developer's machine. */
    /** inactiveMs: the table closes once no person has acted at it for this long, even with every browser still open. */
    public record Limits(long idleExitMs, long maxLifetimeMs, long absentMs, long finishedExitMs, long botPaceMs, long readMs, long inactiveMs) {
        static final Limits NONE = new Limits(0, 0, 0, 0, 0, 0, 0);
        /** A player's own computer: a hosted table's rules, but it waits for games and leaves the end screen up for longer. */
        static final Limits OWN_COMPUTER = new Limits(0, 0, 5 * 60_000, 10 * 60_000, 800, 6000, 20 * 60_000);
        public Limits(long idleExitMs, long maxLifetimeMs, long absentMs, long finishedExitMs, long botPaceMs) { this(idleExitMs, maxLifetimeMs, absentMs, finishedExitMs, botPaceMs, 0, 0); }
        static Limits fromEnvironment() {
            return new Limits(ms("FORGE_IDLE_EXIT_MS"), ms("FORGE_MAX_LIFETIME_MS"), ms("FORGE_ABSENT_MS"), ms("FORGE_FINISHED_EXIT_MS"), ms("FORGE_BOT_PACE_MS"), ms("FORGE_READ_MS"), ms("FORGE_INACTIVE_MS"));
        }
        private static long ms(String name) { String value = System.getenv(name); return value == null || value.isBlank() ? 0 : Long.parseLong(value); }
    }
    private final Limits limits;
    /** Ends a hosted service whose watchdog or exit is stuck; armed only by the real service, which has limits. */
    final DeadMan deadMan;
    private final long bootedAt = System.currentTimeMillis();
    private volatile long lastRequest = bootedAt;
    private long endedAt;
    private boolean hadSession;
    private boolean inactiveReported;
    private final java.util.concurrent.ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(work -> { var thread = new Thread(work, "bridge-watchdog"); thread.setDaemon(true); return thread; });
    public BridgeServer(String bind, int port, String token) throws Exception { this(bind, port, token, Limits.NONE, () -> {}); }
    public BridgeServer(String bind, int port, String token, Limits limits, Runnable exit) throws Exception {
        this.limits = limits;
        deadMan = new DeadMan(limits.maxLifetimeMs(), bootedAt);
        watchdog.scheduleWithFixedDelay(() -> {
            try { if (tick(System.currentTimeMillis()) != null) { deadMan.exiting(System.currentTimeMillis()); exit.run(); } }
            catch (RuntimeException error) { error.printStackTrace(); }
            deadMan.ticked(System.currentTimeMillis());
        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS);
        // Players' own clocks need a finer step than the watchdog's.
        watchdog.scheduleWithFixedDelay(() -> {
            try { MatchSession current; synchronized (this) { current = session; } if (current != null) current.tickClocks(System.currentTimeMillis()); }
            catch (RuntimeException error) { error.printStackTrace(); }
        }, 250, 250, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (token == null || token.length() < 32) throw new IllegalArgumentException("FORGE_BRIDGE_TOKEN requires at least 32 characters");
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        ticketKey = token.getBytes(StandardCharsets.UTF_8);
        reporter = IncidentReporter.fromEnvironment(token);
        server = HttpServer.create(new InetSocketAddress(bind, port), 16);
        server.setExecutor(executor); server.createContext("/", this::handle);
    }
    /**
     * One watchdog pass. Returns why the service should exit, or null. A machine that exits is destroyed, so a table nobody
     * uses stops costing money. Keeping a browser open does not hold a finished game open forever, nor the service past its lifetime.
     */
    synchronized String tick(long now) {
        if (session != null) session.dropAbsent(now);
        boolean ended = hadSession && (session == null || !session.status().equals("running") && !session.status().equals("created"));
        if (ended && endedAt == 0) endedAt = now;
        if (limits.maxLifetimeMs() > 0 && now - bootedAt >= limits.maxLifetimeMs()) return "lifetime";
        if (session != null && session.inactive(now)) {
            // The site closes the room for good; the machine then exits and is destroyed with the game.
            if (!inactiveReported) { inactiveReported = true; reporter.reportClosed(matchId, "inactive"); }
            return "inactive";
        }
        if (limits.idleExitMs() > 0 && now - lastRequest >= limits.idleExitMs()) return "idle";
        if (limits.finishedExitMs() > 0 && ended && now - endedAt >= limits.finishedExitMs()) return "finished";
        return null;
    }
    public void start() { server.start(); }
    /** On a player's own computer a table that reached a limit is closed, and the service stays for the next one. */
    synchronized void release() {
        if (session != null) session.close();
        session = null; matchId = null; hadSession = false; endedAt = 0; inactiveReported = false;
    }
    /** Tells the app on this computer about the game being played here. */
    private void show(HostPanel panel) {
        MatchSession playing;
        synchronized (this) { playing = session; }
        boolean running = playing != null && playing.status().equals("running");
        panel.game(running ? playing.players() : 0, running ? playing.turn() : 0);
    }
    public int port() { return server.getAddress().getPort(); }
    private void handle(HttpExchange exchange) {
        try {
            String route = exchange.getRequestURI().getPath();
            if (route.equals("/stream") || route.equals("/decide") || route.equals("/read")) { browser(exchange, route); return; }
            String supplied = exchange.getRequestHeaders().getFirst("Authorization");
            if (supplied == null || !MessageDigest.isEqual(authorization, supplied.getBytes(StandardCharsets.UTF_8))) {
                send(exchange, 401, "{\"error\":\"Unauthorized\"}"); return;
            }
            // This is server-to-server only. Refuse browser-originated requests, even with credentials.
            if (exchange.getRequestHeaders().containsKey("Origin")) { send(exchange, 403, "{\"error\":\"Private service\"}"); return; }
            lastRequest = System.currentTimeMillis();
            String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
            if (path.equals("/health") && method.equals("GET")) {
                send(exchange, 200, "{\"service\":\"forge-development-bridge\",\"playableTeamUp\":false,\"bootId\":\"" + bootId + "\",\"match\":" + (matchId == null ? "null" : "\"" + matchId + "\"") + "}"); return;
            }
            String requestedMatch = exchange.getRequestHeaders().getFirst("X-Match-Id");
            if (requestedMatch == null || !requestedMatch.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("Match binding required");
            if (path.equals("/session") && method.equals("POST")) {
                // The site sends { seats, clock, bots }; a bare list of seats is a game with the table clock, as before rooms chose one.
                // bots is "forge" when the admin turned the lab bot off; anything else keeps the bridge's own agent.
                var start = JsonParser.parseString(body(exchange, 1 << 20));
                var seats = gson.fromJson(start.isJsonArray() ? start : start.getAsJsonObject().get("seats"), MatchSession.Seat[].class);
                var clock = start.isJsonObject() && start.getAsJsonObject().has("clock") ? gson.fromJson(start.getAsJsonObject().get("clock"), MatchSession.Clock.class) : MatchSession.Clock.TABLE;
                boolean forgeAi = start.isJsonObject() && start.getAsJsonObject().has("bots") && "forge".equals(start.getAsJsonObject().get("bots").getAsString());
                // mode is what the table plays (MatchSession.Mode); a site that sends none plays Commander.
                var kind = start.isJsonObject() ? start.getAsJsonObject().get("mode") : null;
                var mode = MatchSession.Mode.of(kind == null || kind.isJsonNull() ? null : kind.getAsString());
                synchronized (this) {
                    if (session != null) {
                        if (!requestedMatch.equals(matchId)) throw new IllegalStateException("One match at a time; close it before another");
                    } else {
                        session = new MatchSession(Arrays.asList(seats), clock, forgeAi, mode); matchId = requestedMatch; hadSession = true; endedAt = 0;
                        session.onIncident(incident -> reporter.report(requestedMatch, incident));
                        session.onResult(json -> reporter.reportResult(requestedMatch, json));
                        session.setAbsentLimit(limits.absentMs()); session.setInactiveLimit(limits.inactiveMs()); session.setBotPace(limits.botPaceMs()); session.setReadTime(limits.readMs()); session.start();
                    }
                }
                send(exchange, 201, "{\"started\":true,\"playableTeamUp\":false}"); return;
            }
            MatchSession current;
            synchronized (this) {
                if (!requestedMatch.equals(matchId)) throw new IllegalStateException("Match binding mismatch");
                current = session;
            }
            if (path.equals("/session/close") && method.equals("POST")) {
                synchronized (this) {
                    if (session != null) session.close();
                    session = null; matchId = null;
                }
                send(exchange, 200, "{\"closed\":true}"); return;
            }
            if (path.matches("/seats/[0-3]") && method.equals("GET")) {
                if (current == null) throw new IllegalStateException("No session");
                current.seen(Integer.parseInt(path.substring(7)));
                send(exchange, 200, current.view(Integer.parseInt(path.substring(7))).toString()); return;
            }
            if (path.equals("/watch") && method.equals("GET")) {
                if (current == null) throw new IllegalStateException("No session");
                send(exchange, 200, current.view(MatchSession.SPECTATOR).toString()); return;
            }
            if (path.matches("/decisions/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.channel(Integer.parseInt(path.substring(11))).submit(gson.fromJson(body(exchange), DecisionChannel.Reply.class));
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/concede/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.concede(Integer.parseInt(path.substring(9)));
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/leave/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.leave(Integer.parseInt(path.substring(7)));
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/takeback/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.takeBack(Integer.parseInt(path.substring(10)));
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/pass/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.setPassing(Integer.parseInt(path.substring(6)), JsonParser.parseString(body(exchange)).getAsJsonObject().get("on").getAsBoolean());
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/autopass/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.setAutoPass(Integer.parseInt(path.substring(10)), JsonParser.parseString(body(exchange)).getAsJsonObject().get("on").getAsBoolean());
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/read/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                var read = JsonParser.parseString(body(exchange)).getAsJsonObject();
                current.read(Integer.parseInt(path.substring(6)), read.get("item").getAsInt(), read.get("action").getAsString());
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/rewind/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                var rewind = JsonParser.parseString(body(exchange)).getAsJsonObject();
                current.rewind(Integer.parseInt(path.substring(8)), rewind.get("action").getAsString(), rewind.has("point") ? rewind.get("point").getAsInt() : null);
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/holds/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.setHolds(Integer.parseInt(path.substring(7)), gson.fromJson(body(exchange), MatchSession.Holds.class));
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            if (path.matches("/stops/[0-3]") && method.equals("POST")) {
                if (current == null) throw new IllegalStateException("No session");
                current.setStops(Integer.parseInt(path.substring(7)), gson.fromJson(body(exchange), MatchSession.Stops.class));
                current.acted();
                send(exchange, 200, "{\"accepted\":true}"); return;
            }
            // Development only: a deployed bridge has no reveal and answers as if the route did not exist.
            if (path.matches("/flag/[0-4]") && method.equals("POST") && DevReveal.on()) {
                if (current == null) throw new IllegalStateException("No session");
                var flag = JsonParser.parseString(body(exchange)).getAsJsonObject();
                String comment = flag.has("comment") && !flag.get("comment").isJsonNull() ? flag.get("comment").getAsString() : "";
                send(exchange, 200, current.flag(Integer.parseInt(path.substring(6)), comment).toString()); return;
            }
            send(exchange, 404, "{\"error\":\"Not found\"}");
        } catch (IllegalStateException error) { safeError(exchange, 409, "Decision/session conflict"); }
        catch (DeckRefused refused) {
            System.err.println("Refused deck: " + refused.getMessage());
            var body = new com.google.gson.JsonObject();
            body.addProperty("error", "deck_refused");
            body.addProperty("seat", refused.seat);
            body.add("cards", gson.toJsonTree(refused.cards));
            try { send(exchange, 400, body.toString()); } catch (Exception ignored) { }
        }
        catch (IllegalArgumentException | JsonParseException error) {
            System.err.println("Invalid bridge request: " + error.getMessage());
            safeError(exchange, 400, "Invalid request");
        }
        catch (Exception error) { error.printStackTrace(); safeError(exchange, 500, "Service error"); }
        finally { exchange.close(); }
    }
    private String body(HttpExchange exchange) throws Exception { return body(exchange, 65536); }
    /** The deck lists with their art are the only large body. */
    private String body(HttpExchange exchange, int limit) throws Exception {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";")[0].trim().equalsIgnoreCase("application/json")) throw new IllegalArgumentException("JSON required");
        return read(exchange, limit);
    }
    private static String read(HttpExchange exchange, int limit) throws Exception {
        byte[] bytes = exchange.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new IllegalArgumentException("Request too large");
        return new String(bytes, StandardCharsets.UTF_8);
    }
    /**
     * The browser's own way in: the live table stream and answers to decisions, authorized by a ticket the site signed after
     * checking the player's seat. No cookie or bearer token is involved, so any page origin may call it with a valid ticket.
     */
    private void browser(HttpExchange exchange, String route) throws Exception {
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", "*");
        String method = exchange.getRequestMethod();
        if (method.equals("OPTIONS")) {
            headers.set("Access-Control-Allow-Methods", "GET, POST");
            headers.set("Access-Control-Allow-Headers", "Content-Type");
            headers.set("Access-Control-Max-Age", "600");
            exchange.sendResponseHeaders(204, -1); return;
        }
        var query = query(exchange.getRequestURI().getRawQuery());
        String machine = query.get("machine");
        if (machineId != null && machine != null && !machine.equals(machineId)) {
            if (!machine.matches("[a-z0-9]{6,40}")) throw new IllegalArgumentException("Invalid machine");
            // Fly's proxy picked another table's machine; it sends the same request on to this table's.
            headers.set("fly-replay", "instance=" + machine);
            exchange.sendResponseHeaders(307, -1); return;
        }
        long now = System.currentTimeMillis();
        var ticket = Tickets.verify(ticketKey, query.get("ticket"), now);
        if (ticket == null) { send(exchange, 401, "{\"error\":\"Unauthorized\"}"); return; }
        MatchSession current;
        synchronized (this) { current = ticket.match().equals(matchId) ? session : null; }
        if (current == null) { send(exchange, 410, "{\"error\":\"This table has closed\"}"); return; }
        lastRequest = now;
        if (route.equals("/stream") && method.equals("GET")) { stream(exchange, ticket); return; }
        boolean watching = ticket.seat() == MatchSession.SPECTATOR;
        if (watching && !route.equals("/stream")) { send(exchange, 403, "{\"error\":\"Spectators only watch\"}"); return; }
        if (route.equals("/decide") && method.equals("POST")) {
            // Sent as text so the browser needs no preflight; the body is still the JSON reply.
            current.seen(ticket.seat());
            current.channel(ticket.seat()).submit(gson.fromJson(read(exchange, 65536), DecisionChannel.Reply.class));
            current.acted();
            send(exchange, 200, "{\"accepted\":true}"); return;
        }
        if (route.equals("/read") && method.equals("POST")) {
            current.seen(ticket.seat());
            var read = JsonParser.parseString(read(exchange, 4096)).getAsJsonObject();
            current.read(ticket.seat(), read.get("item").getAsInt(), read.get("action").getAsString());
            current.acted();
            send(exchange, 200, "{\"accepted\":true}"); return;
        }
        send(exchange, 404, "{\"error\":\"Not found\"}");
    }
    private static Map<String, String> query(String raw) {
        var out = new HashMap<String, String>();
        if (raw == null) return out;
        for (String pair : raw.split("&")) {
            int at = pair.indexOf('=');
            if (at > 0) out.put(java.net.URLDecoder.decode(pair.substring(0, at), StandardCharsets.UTF_8), java.net.URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8));
        }
        return out;
    }
    /**
     * Server-sent events: the seat's view whenever it changes, checked every 100 ms, and at least every 5 s so clocks stay
     * true. An open stream keeps the seat present and the service awake, as polling did.
     */
    private void stream(HttpExchange exchange, Tickets.Ticket ticket) throws Exception {
        if (streams.incrementAndGet() > MAX_STREAMS) { streams.decrementAndGet(); send(exchange, 503, "{\"error\":\"Too many streams\"}"); return; }
        try {
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream; charset=utf-8");
            headers.set("Cache-Control", "no-store");
            headers.set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            long until = System.currentTimeMillis() + STREAM_MS, sent = 0, beat = 0;
            String last = null;
            while (!closing) {
                long now = System.currentTimeMillis();
                if (now >= until) { event(out, "event: renew\ndata: {}\n\n"); break; }
                MatchSession current;
                synchronized (this) { current = ticket.match().equals(matchId) ? session : null; }
                if (current == null) { event(out, "event: closed\ndata: {}\n\n"); break; }
                lastRequest = now;
                // Watching keeps the service awake but never makes a seat present.
                if (ticket.seat() != MatchSession.SPECTATOR) current.seen(ticket.seat());
                var view = current.view(ticket.seat());
                String key = changeKey(view);
                if (!key.equals(last) || now - sent >= 5000) { event(out, "data: " + view + "\n\n"); last = key; sent = beat = now; }
                else if (now - beat >= 15000) { event(out, ": beat\n\n"); beat = now; }
                Thread.sleep(100);
            }
        } catch (java.io.IOException gone) { /* The browser left. */ }
        catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
        finally { streams.decrementAndGet(); }
    }
    private static void event(java.io.OutputStream out, String text) throws java.io.IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8)); out.flush();
    }
    /** What counts as a change: everything but the clocks' running milliseconds, which the browser counts down itself. */
    static String changeKey(JsonObject view) {
        var copy = view.deepCopy();
        if (copy.has("clock")) copy.getAsJsonObject("clock").remove("remainingMs");
        if (copy.has("absent")) for (var entry : copy.getAsJsonArray("absent")) entry.getAsJsonObject().remove("remainingMs");
        if (copy.has("clocks")) for (var entry : copy.getAsJsonArray("clocks")) entry.getAsJsonObject().remove("remainingMs");
        if (copy.has("reading")) copy.getAsJsonObject("reading").remove("remainingMs");
        return copy.toString();
    }
    private void safeError(HttpExchange exchange, int status, String message) {
        try { send(exchange, status, "{\"error\":\"" + message + "\"}"); } catch (Exception ignored) { }
    }
    private void send(HttpExchange exchange, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes);
    }
    @Override public void close() {
        closing = true;
        watchdog.shutdownNow(); server.stop(0); executor.shutdownNow();
        if (session != null) session.close();
        reporter.flush(10_000);
    }
    /** The service is stuck and about to be halted: its threads go to the log and, when it can still be reached, to the site. */
    private void lastWords(String why) {
        System.err.println("Halting the bridge: " + why);
        var threads = DeadMan.blockedThreads();
        threads.forEach(System.err::println);
        String match = matchId;
        if (match == null) return;
        try {
            reporter.report(match, new Incident(System.currentTimeMillis(), "stopped", null, null, null, null, "BridgeStuck", "The bridge was halted: " + why, threads, java.util.List.of()));
            reporter.flush(10_000);
        } catch (java.util.concurrent.RejectedExecutionException closing) { /* The exit already closed the reporter. */ }
    }
    public static void main(String[] args) throws Exception {
        // On a player's own computer (PLAY_RELAY_URL) everything arrives through the relay, so this token never leaves the process.
        String relay = System.getenv("PLAY_RELAY_URL"), site = System.getenv("PLAY_SITE_URL"), file = System.getenv("PLAY_HOST_TOKEN_FILE");
        String hostToken = System.getenv("PLAY_HOST_TOKEN") == null || System.getenv("PLAY_HOST_TOKEN").isBlank() ? null : System.getenv("PLAY_HOST_TOKEN").strip();
        boolean own = relay != null && !relay.isBlank();
        var panel = own && "1".equals(System.getenv("PLAY_HOST_PANEL")) ? new HostPanel(System.out) : null;
        if (panel != null) { panel.listen(System.in, () -> System.exit(0)); panel.state("starting"); }
        var pairing = site == null || site.isBlank() ? null : new HostPairing(site, file == null || file.isBlank() ? null : Path.of(file), panel);
        if (own && hostToken == null && pairing == null) throw new IllegalArgumentException("Set PLAY_SITE_URL, or PLAY_HOST_TOKEN to this computer's code");
        String token = own ? UUID.randomUUID().toString() + UUID.randomUUID() : System.getenv("FORGE_BRIDGE_TOKEN");
        if (token == null || token.length() < 32) throw new IllegalArgumentException("Set FORGE_BRIDGE_TOKEN before starting");
        HeadlessPlatform.initialize(System.getenv().getOrDefault("FORGE_ASSETS", "/opt/forge-source/forge/forge-gui/"));
        MatchSession.setBotAgent(BotAgent.fromEnvironment());
        MatchSession.setFreeForAll("1".equals(System.getenv("FORGE_FREE_FOR_ALL")));
        int port = Integer.parseInt(System.getenv().getOrDefault("FORGE_PORT", "8080"));
        var limits = own ? Limits.OWN_COMPUTER : Limits.fromEnvironment();
        var service = new BridgeServer[1];
        var bridge = new BridgeServer(own ? "127.0.0.1" : System.getenv().getOrDefault("FORGE_BIND", "127.0.0.1"), own ? 0 : port, token, limits, () -> {
            if (own) { service[0].release(); return; }
            System.out.println("Bridge exiting after its limits were reached");
            System.exit(0);
        });
        service[0] = bridge;
        if (own) bridge.reporter = IncidentReporter.forOwnComputer(site);
        Runtime.getRuntime().addShutdownHook(new Thread(bridge::close));
        bridge.start();
        if (own) { var connecting = new Thread(() -> HostPairing.run(relay, hostToken, pairing, token, bridge.port(), panel, bridge.reporter::authorize), "relay-client"); connecting.setDaemon(true); connecting.start(); }
        if (panel != null) {
            var showing = new Thread(() -> {
                try { for (;; Thread.sleep(1000)) try { bridge.show(panel); } catch (RuntimeException between) { /* The game is starting or ending. */ } }
                catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
            }, "host-panel-game");
            showing.setDaemon(true); showing.start();
        }
        // A developer's service has no lifetime, and may sit at a breakpoint.
        if (limits.maxLifetimeMs() > 0) bridge.deadMan.start(bridge::lastWords, () -> Runtime.getRuntime().halt(1));
        System.out.println("Forge development bridge listening on port " + bridge.port() + "; Team-Up readiness=false");
    }
}
