// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class HostPairingTest {
    private static final String ID = "0123456789abcdef0123456789abcdef", SECRET = "ab".repeat(32);

    /** A site that gives one request and then these answers in turn; "down" fails that one. */
    private static HostPairing.Outcome pair(String path, List<URI> opened, String... answers) throws Exception {
        var asked = new AtomicInteger();
        var site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/api/play/computer/pair", exchange -> {
            var question = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            String body; int status = 200;
            if (!question.has("id")) body = "{\"id\":\"" + ID + "\",\"secret\":\"" + SECRET + "\",\"code\":\"K7QM\",\"path\":\"" + path + "\"}";
            else {
                String answer = answers[asked.getAndIncrement()];
                if (!question.get("id").getAsString().equals(ID) || !question.get("secret").getAsString().equals(SECRET) || answer.equals("down")) status = 503;
                body = "{\"state\":\"" + answer + "\",\"token\":\"the-token\"}";
            }
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        site.start();
        try {
            return new HostPairing("http://127.0.0.1:" + site.getAddress().getPort() + "/", null, null).pair((code, page) -> { assertEquals("K7QM", code); opened.add(page); }, 5);
        } finally { site.stop(0); }
    }
    @Test void theTokenArrivesOnceTheBrowserConfirms() throws Exception {
        var opened = new ArrayList<URI>();
        var outcome = pair("/play/computer?pair=" + ID, opened, "waiting", "down", "waiting", "connected");
        assertEquals(new HostPairing.Outcome(HostPairing.Answer.CONNECTED, "the-token"), outcome, "A moment without the site does not end the request");
        assertEquals("/play/computer?pair=" + ID, opened.get(0).getPath() + "?" + opened.get(0).getQuery());
    }
    @Test void aRefusedOrExpiredRequestGivesNoToken() throws Exception {
        assertEquals(HostPairing.Answer.REFUSED, pair("/play/computer?pair=" + ID, new ArrayList<>(), "waiting", "refused").answer());
        assertEquals(HostPairing.Answer.EXPIRED, pair("/play/computer?pair=" + ID, new ArrayList<>(), "expired").answer());
    }
    @Test void onlyThisSitesPageIsOpened() {
        var opened = new ArrayList<URI>();
        assertThrows(IOException.class, () -> pair("@elsewhere.test/play", opened, "waiting"));
        assertTrue(opened.isEmpty());
    }
    @Test void theTokenIsKeptForTheNextStart(@TempDir Path folder) {
        var pairing = new HostPairing("http://127.0.0.1", folder.resolve("code.txt"), null);
        assertNull(pairing.saved());
        pairing.keep("the-token");
        assertEquals("the-token", pairing.saved());
        pairing.forget();
        assertNull(pairing.saved());
    }
}
