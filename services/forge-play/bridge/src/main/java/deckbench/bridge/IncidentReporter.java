// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Writes each incident to the service log as one JSON line, and sends it to the site when FORGE_REPORT_URL is set.
 * A match machine is destroyed when its game ends, so its own log does not last: the site keeps the record.
 */
final class IncidentReporter {
    private static final Gson GSON = new Gson();
    private static final long[] RETRY_MS = {1_000, 5_000, 15_000};
    private final String url, resultUrl, closedUrl;
    private volatile String authorization;
    /** HTTP/1.1, as in HostPairing: a local Next server takes the upgrade Java offers over plain http for a WebSocket. */
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(work -> { var thread = new Thread(work, "incident-reporter"); thread.setDaemon(true); return thread; });
    /** Test only: what was sent, instead of the network. */
    volatile Consumer<String> sent, sentResult;

    IncidentReporter(String url, String token) { this(url, null, token); }
    /** resultUrl defaults to the incident address's sibling, /api/play/results beside /api/play/incidents. */
    IncidentReporter(String url, String resultUrl, String token) {
        this.url = url == null || url.isBlank() ? null : url;
        this.resultUrl = resultUrl != null && !resultUrl.isBlank() ? resultUrl : this.url != null && this.url.endsWith("/incidents") ? this.url.substring(0, this.url.length() - "/incidents".length()) + "/results" : null;
        authorize(token);
        this.closedUrl = this.url != null && this.url.endsWith("/incidents") ? this.url.substring(0, this.url.length() - "/incidents".length()) + "/closed" : null;
    }
    static IncidentReporter fromEnvironment(String token) { return new IncidentReporter(System.getenv("FORGE_REPORT_URL"), System.getenv("FORGE_RESULT_URL"), token); }

    /** On a player's own computer: only finished games go to the site, with that computer's code once it has one. */
    static IncidentReporter forOwnComputer(String site) { return new IncidentReporter(null, site == null || site.isBlank() ? null : site.strip().replaceFirst("/+$", "") + "/api/play/results", null); }
    /** What the next reports are sent with; none is sent before there is one. */
    void authorize(String token) { authorization = token == null ? null : "Bearer " + token; }

    /** Test only: the closings that were sent. */
    volatile Consumer<String> sentClosed;
    /** The table is closing on its own (reason "inactive"): the site closes its room, so players learn why. */
    void reportClosed(String match, String reason) {
        JsonObject body = new JsonObject();
        body.addProperty("reason", reason);
        String json = GSON.toJson(body);
        System.err.println("play_closed " + match + " " + reason);
        if (sentClosed != null) { sentClosed.accept(json); return; }
        if (closedUrl == null) return;
        sender.execute(() -> send(closedUrl, match, json));
    }
    /** A finished game for the site's history: decks, score, turns and plays, without player names. */
    void reportResult(String match, String json) {
        System.err.println("play_result " + match + " " + json.length() + " bytes");
        if (sentResult != null) { sentResult.accept(json); return; }
        if (resultUrl == null) return;
        sender.execute(() -> send(resultUrl, match, json));
    }

    void report(String match, Incident incident) {
        JsonObject body = GSON.toJsonTree(incident).getAsJsonObject();
        body.addProperty("match", match);
        String json = GSON.toJson(body);
        System.err.println("play_incident " + json);
        if (sent != null) { sent.accept(json); return; }
        if (url == null) return;
        sender.execute(() -> send(url, match, json));
    }
    private void send(String target, String match, String json) {
        String authorization = this.authorization;
        if (authorization == null) return;
        for (int attempt = 0; ; attempt++) {
            try {
                var response = client.send(HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", authorization).header("X-Match-Id", match).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.discarding());
                // A refusal will not change on a retry; only an unreachable or failing site is worth another try.
                if (response.statusCode() < 500) {
                    if (response.statusCode() >= 300) System.err.println("The site refused a report to " + target + ": HTTP " + response.statusCode());
                    return;
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt(); return;
            } catch (Exception unreachable) {
                if (attempt >= RETRY_MS.length) { System.err.println("Could not send an incident report: " + unreachable); return; }
            }
            if (attempt >= RETRY_MS.length) { System.err.println("Could not send an incident report after retries"); return; }
            try { Thread.sleep(RETRY_MS[attempt]); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
        }
    }
    /** Gives reports already on their way a moment to leave before the service exits. */
    void flush(long ms) {
        sender.shutdown();
        try { sender.awaitTermination(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
    }
}
