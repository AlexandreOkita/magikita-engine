// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Gets this computer its code for the relay without anyone copying it: the site hands out a request, the browser opens on it,
 * and once its player confirms the short code both show, the site gives the token to this program (lib/play/computers.ts).
 * The token is kept in a file, so the next start connects by itself.
 */
final class HostPairing {
    private static final long ASK_MS = 2000, GIVE_UP_MS = 11 * 60_000;
    private static final boolean PT = Locale.getDefault().getLanguage().equals("pt");
    enum Answer { CONNECTED, REFUSED, EXPIRED }
    record Outcome(Answer answer, String token) { }
    /** Shows the code and opens the page; a test answers for the browser here. */
    interface Asking { void show(String code, URI page); }

    private final URI site;
    private final Path file;
    /** The app showing this program, or null on a terminal. */
    private final HostPanel panel;
    /** HTTP/1.1: over plain http Java would offer an upgrade to HTTP/2, which a local Next server takes for a WebSocket. */
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(15)).build();

    HostPairing(String site, Path file, HostPanel panel) { this.site = URI.create(site.replaceFirst("/+$", "")); this.file = file; this.panel = panel; }

    /** Connects now and stays connected, asking again whenever this computer's code stops being accepted. coded: told each code it connects with. */
    static void run(String relay, String given, HostPairing pairing, String token, int port, HostPanel panel, Consumer<String> coded) {
        try {
            for (String saved = given != null ? given : pairing.saved(); ; saved = null) {
                String code = saved != null ? saved : pairing.untilPaired();
                if (code == null) return;
                coded.accept(code);
                var client = new RelayClient(relay, code, token, port, panel);
                client.run();
                if (!client.revoked || pairing == null || given != null) {
                    if (client.refused != null) System.err.println(client.refused);
                    if (panel != null) panel.state(client.revoked ? "disconnected" : "replaced");
                    return;
                }
                pairing.forget();
                say("Este computador foi desconectado pelo navegador.", "This computer was disconnected in the browser.");
                if (!pairing.again("disconnected")) return;
            }
        } catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
    }
    private String untilPaired() throws InterruptedException {
        for (;;) {
            String ended = "expired";
            try {
                var outcome = pair(this::announce, ASK_MS);
                if (outcome.answer() == Answer.CONNECTED) { keep(outcome.token()); return outcome.token(); }
                if (outcome.answer() == Answer.REFUSED) { ended = "refused"; say("O pedido foi recusado no navegador.", "The request was refused in the browser."); }
                else say("O pedido expirou.", "The request expired.");
            } catch (IOException | JsonParseException | IllegalStateException failed) {
                ended = "unreachable";
                say("Não foi possível falar com o site. Confira a internet.", "Could not reach the site. Check the internet connection.");
            }
            if (!again(ended)) return null;
        }
    }
    /** One request, from its code to the browser's answer. A site that cannot be reached for a moment is asked again. */
    Outcome pair(Asking asking, long askEvery) throws IOException, InterruptedException {
        var asked = post(new JsonObject());
        String id = asked.get("id").getAsString(), secret = asked.get("secret").getAsString(), code = asked.get("code").getAsString(), path = asked.get("path").getAsString();
        // Only a page of the site itself is ever opened.
        if (!code.matches("[A-Z0-9]{4}") || !path.matches("/play/computer\\?pair=[a-f0-9]{32}")) throw new IOException("Unexpected answer");
        asking.show(code, URI.create(site + path));
        var question = new JsonObject();
        question.addProperty("id", id); question.addProperty("secret", secret);
        for (long end = System.currentTimeMillis() + GIVE_UP_MS; System.currentTimeMillis() < end; ) {
            Thread.sleep(askEvery);
            JsonObject answer;
            try { answer = post(question); } catch (IOException lost) { continue; }
            switch (answer.get("state").getAsString()) {
                case "connected": return new Outcome(Answer.CONNECTED, answer.get("token").getAsString());
                case "refused": return new Outcome(Answer.REFUSED, null);
                case "expired": return new Outcome(Answer.EXPIRED, null);
                default: // Still waiting.
            }
        }
        return new Outcome(Answer.EXPIRED, null);
    }
    private JsonObject post(JsonObject value) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(site + "/api/play/computer/pair")).header("Content-Type", "application/json").timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(value.toString())).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("The site answered " + response.statusCode());
        try { return JsonParser.parseString(response.body()).getAsJsonObject(); }
        catch (JsonParseException | IllegalStateException bad) { throw new IOException("Unexpected answer", bad); }
    }

    String saved() {
        try { String token = file == null ? "" : Files.readString(file).strip(); return token.isEmpty() ? null : token; }
        catch (IOException none) { return null; }
    }
    void keep(String token) {
        if (file == null) return;
        try { Files.writeString(file, token); }
        catch (IOException failed) { say("Não foi possível guardar a conexão: será preciso confirmar de novo na próxima vez.", "Could not keep the connection: you will have to confirm it again next time."); }
    }
    void forget() { try { if (file != null) Files.deleteIfExists(file); } catch (IOException ignored) { /* Refused again next time, and asked again. */ } }

    private void announce(String code, URI page) {
        // From inside a container the site is at another name than for the browser outside it.
        String address = page.toString().replace("//host.docker.internal", "//localhost");
        say("\nConfirme no navegador para conectar este computador.\n\n    Código: " + code + "\n\nSe a página não abrir, use este endereço:\n" + address + "\n",
            "\nConfirm in your browser to connect this computer.\n\n    Code: " + code + "\n\nIf the page does not open, use this address:\n" + address + "\n");
        // The app opens the page itself.
        if (panel != null) { panel.confirm(code, address); return; }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        var open = os.contains("win") ? new String[]{"rundll32", "url.dll,FileProtocolHandler", address} : new String[]{os.contains("mac") ? "open" : "xdg-open", address};
        try {
            var browser = new ProcessBuilder(open).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            browser.start();
        }
        catch (IOException none) { /* The address is on screen. */ }
    }
    /** Waits for Enter; false when nobody can press it, as in a container. */
    private boolean again(String ended) throws InterruptedException {
        if (panel != null) { panel.state(ended); panel.awaitAgain(); panel.state("starting"); return true; }
        say("Aperte Enter para pedir outro código.", "Press Enter to ask for another code.");
        try {
            for (int key; (key = System.in.read()) >= 0; ) if (key == '\n') return true;
        } catch (IOException closed) { /* As below. */ }
        return false;
    }
    private static void say(String pt, String en) { System.out.println(PT ? pt : en); }
}
