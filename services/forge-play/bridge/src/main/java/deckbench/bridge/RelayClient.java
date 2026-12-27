// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Lets the site and the browsers reach this bridge on a player's own computer, behind a home router. It dials out to the
 * relay (services/play-relay) and hands each request that arrives there to this bridge's own HTTP server on the loopback,
 * with a token only this process knows. The relay has already checked who asks: a browser's request carries the seat its
 * ticket was for. The frames are described in services/play-relay/src/link.ts.
 */
final class RelayClient implements AutoCloseable {
    private static final long PING_MS = 20_000, SILENT_MS = 60_000, MAX_WAIT_MS = 30_000;
    private static final int MAX_FRAME = 4 << 20;
    private final URI relay;
    private final String hostToken, token, local;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ExecutorService work = Executors.newCachedThreadPool(task -> { var thread = new Thread(task, "relay-work"); thread.setDaemon(true); return thread; });
    private volatile boolean closing;
    private volatile Connection current;
    /** Why the relay will not have this computer any more, or null: trying again would not help. */
    volatile String refused;
    /** Refused because its code no longer counts, not because another copy took over: a new code would help. */
    volatile boolean revoked;

    private final HostPanel panel;

    /** panel: the app showing this program, or null. */
    RelayClient(String relayUrl, String hostToken, String token, int port, HostPanel panel) {
        this.panel = panel;
        this.relay = URI.create(relayUrl.replaceFirst("^http", "ws").replaceFirst("/+$", "") + "/connect");
        this.hostToken = hostToken; this.token = token; this.local = "http://127.0.0.1:" + port;
    }
    boolean connected() { var connection = current; return connection != null && !connection.gone.isDone(); }

    /** Stays connected until it is closed or refused. */
    void run() {
        long wait = 1000;
        while (!closing && refused == null) {
            try {
                var connection = new Connection();
                connection.socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + hostToken).buildAsync(relay, connection).get(20, TimeUnit.SECONDS);
                current = connection;
                System.out.println("Connected to the relay: rooms can now run on this computer");
                wait = 1000;
                if (panel != null) panel.state("ready");
                connection.hold();
            } catch (InterruptedException stopping) { return; }
            catch (ExecutionException failed) {
                if (failed.getCause() instanceof WebSocketHandshakeException shake && shake.getResponse().statusCode() == 401) { revoked = true; refused = "This computer's code was refused or revoked. Get a new one."; }
            } catch (Exception failed) { /* Tried again below. */ }
            if (closing) return;
            if (refused != null) return;
            System.err.println("Not connected to the relay; trying again in " + wait / 1000 + " s");
            if (panel != null) panel.state("reconnecting");
            try { if (panel != null) panel.rest(wait); else Thread.sleep(wait); } catch (InterruptedException stopping) { return; }
            wait = Math.min(MAX_WAIT_MS, wait * 2);
        }
    }
    @Override public void close() {
        closing = true;
        var connection = current;
        if (connection != null) connection.end();
        work.shutdownNow();
    }

    private final class Connection implements WebSocket.Listener {
        volatile WebSocket socket;
        final CompletableFuture<Void> gone = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();
        private final Map<Long, Closeable> streams = new ConcurrentHashMap<>();
        private volatile long heard = System.currentTimeMillis();

        /** Pings until the connection ends. A relay that stops answering is as good as closed. */
        void hold() throws InterruptedException {
            while (!closing) {
                try { gone.get(PING_MS, TimeUnit.MILLISECONDS); break; }
                catch (ExecutionException ended) { break; }
                catch (TimeoutException quiet) {
                    if (System.currentTimeMillis() - heard > SILENT_MS) break;
                    send("ping");
                }
            }
            end();
        }
        void end() {
            gone.complete(null);
            var open = socket;
            if (open != null) open.abort();
            streams.values().forEach(RelayClient::quietly);
            streams.clear();
        }
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            heard = System.currentTimeMillis();
            if (partial.length() + data.length() > MAX_FRAME) { gone.complete(null); return null; }
            partial.append(data);
            if (last) {
                String text = partial.toString(); partial.setLength(0);
                if (!text.equals("pong")) receive(text);
            }
            socket.request(1);
            return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            if (code == 4001) refused = "Another copy of this program connected with the same code, so this one stopped.";
            if (code == 4003) { revoked = true; refused = "This computer's code was revoked. Get a new one."; }
            gone.complete(null);
            return null;
        }
        @Override public void onError(WebSocket socket, Throwable error) { gone.complete(null); }

        private void receive(String text) {
            try {
                var frame = JsonParser.parseString(text).getAsJsonObject();
                long id = frame.get("id").getAsLong();
                if (frame.has("cancel")) { var stream = streams.remove(id); if (stream != null) quietly(stream); return; }
                work.execute(() -> answer(id, frame));
            } catch (JsonParseException | IllegalStateException | NullPointerException | RejectedExecutionException ignored) { /* Not a request. */ }
        }
        private void answer(long id, JsonObject frame) {
            try {
                String path = frame.get("path").getAsString(), method = frame.get("method").getAsString();
                if (!path.matches("/[a-z0-9/]+")) throw new IllegalArgumentException("Invalid path");
                String match = frame.has("match") ? frame.get("match").getAsString() : null, body = frame.has("body") ? frame.get("body").getAsString() : "";
                boolean browser = frame.has("seat"), stream = path.equals("/stream");
                if (browser) path += "?ticket=" + Tickets.sign(token.getBytes(StandardCharsets.UTF_8), match, frame.get("seat").getAsInt(), System.currentTimeMillis() + 60_000);
                var request = HttpRequest.newBuilder(URI.create(local + path)).header("Content-Type", "application/json");
                if (!browser) { request.header("Authorization", "Bearer " + token); if (match != null) request.header("X-Match-Id", match); }
                if (!stream) request.timeout(Duration.ofSeconds(20));
                request.method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
                var response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (var in = response.body()) {
                    if (stream && response.statusCode() == 200) forward(id, in);
                    else reply(id, response.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            } catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
            catch (Exception error) { reply(id, 502, "{\"error\":\"Service error\"}"); }
        }
        /** One frame per server-sent event, which ends at its blank line. */
        private void forward(long id, InputStream in) {
            streams.put(id, in);
            if (gone.isDone()) { quietly(in); return; }
            var frame = new JsonObject();
            frame.addProperty("id", id); frame.addProperty("open", true);
            send(frame.toString());
            var event = new StringBuilder();
            try (var lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null && !gone.isDone(); ) {
                    event.append(line).append('\n');
                    if (!line.isEmpty()) continue;
                    var part = new JsonObject();
                    part.addProperty("id", id); part.addProperty("data", event.toString());
                    event.setLength(0);
                    send(part.toString());
                }
            } catch (IOException left) { /* The browser left, or the bridge is closing. */ }
            if (streams.remove(id) == null) return;
            var end = new JsonObject();
            end.addProperty("id", id); end.addProperty("end", true);
            send(end.toString());
        }
        private void reply(long id, int status, String body) {
            var frame = new JsonObject();
            frame.addProperty("id", id); frame.addProperty("status", status); frame.addProperty("body", body);
            send(frame.toString());
        }
        /** One message at a time, as the WebSocket requires. One that cannot leave ends the connection. */
        private synchronized void send(String text) {
            if (gone.isDone()) return;
            try { socket.sendText(text, true).get(20, TimeUnit.SECONDS); }
            catch (InterruptedException stopping) { Thread.currentThread().interrupt(); gone.complete(null); }
            catch (Exception failed) { gone.complete(null); }
        }
    }
    private static void quietly(Closeable open) { try { open.close(); } catch (IOException ignored) { } }
}
