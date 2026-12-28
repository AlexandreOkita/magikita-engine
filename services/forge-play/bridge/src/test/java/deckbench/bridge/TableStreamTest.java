// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The browser's direct way to the table: a signed ticket opens the seat's live stream and answers its decisions. */
class TableStreamTest {
    private static final String TOKEN = "stream-test-token-0123456789abcdef0123456789";
    private static final byte[] KEY = TOKEN.getBytes(StandardCharsets.UTF_8);

    @Test void ticketsAreBoundToTheirMatchSeatAndExpiry() {
        String match = UUID.randomUUID().toString();
        long later = System.currentTimeMillis() + 60_000;
        String ticket = Tickets.sign(KEY, match, 2, later);
        var read = Tickets.verify(KEY, ticket, System.currentTimeMillis());
        assertEquals(new Tickets.Ticket(match, 2, later), read);
        assertNull(Tickets.verify(KEY, ticket, later + 1), "Expired");
        assertNull(Tickets.verify("another-key-0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8), ticket, 0), "Another key");
        assertNull(Tickets.verify(KEY, ticket.replace("." + 2 + ".", ".3."), 0), "Another seat");
        assertNull(Tickets.verify(KEY, "nonsense", 0));
        // Seat 4 is someone watching; there is no seat 5.
        assertEquals(MatchSession.SPECTATOR, Tickets.verify(KEY, Tickets.sign(KEY, match, MatchSession.SPECTATOR, later), 0).seat());
        assertNull(Tickets.verify(KEY, Tickets.sign(KEY, match, 5, later), 0));
        assertNull(Tickets.verify(KEY, null, 0));
        // The site signs the same way (lib/play/tickets.ts); this fixed vector pins the format on both sides.
        assertEquals("00000000-0000-0000-0000-000000000000.1.1700000000000.ykLCk72yTzkSt1PlXQYLmjo2OJ0AlG55sxPRP7ZwS8I",
            Tickets.sign(KEY, "00000000-0000-0000-0000-000000000000", 1, 1700000000000L));
    }

    @Test void theViewCarriesOnlyTheArtOfNamesTheSeatCanRead() {
        var art = List.<Map<String, TableArt.Art>>of(
            Map.of("Island", new TableArt.Art("s0", "n0")),
            Map.of("Island", new TableArt.Art("s1", "n1"), "Secret Card", new TableArt.Art("x", "x")),
            Map.of(), Map.of());
        var view = JsonParser.parseString("""
            {"players":[{"seat":0,"name":"A","Hand":{"count":1,"cards":[{"id":1,"name":"Island"}]}},
                        {"seat":1,"name":"B","Hand":{"count":2,"cards":[]},"Battlefield":{"count":1,"cards":[{"id":2,"name":"Island"}]}}],
             "stack":[],"log":["Secret Card was cast"]}""").getAsJsonObject();
        TableArt.decorate(view, 0, art.stream().map(TableArt::index).toList());
        var images = view.getAsJsonObject("images");
        assertEquals("n0", images.getAsJsonObject("Island").get("normal").getAsString(), "A name alone shows the viewer's own printing");
        assertFalse(images.has("Secret Card"), "A card in another deck that this seat cannot see has no picture here, even if a log line names it");
        var theirs = view.getAsJsonArray("players").get(1).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards").get(0).getAsJsonObject();
        assertEquals("1|Island", theirs.get("art").getAsString(), "Another seat's printing gets its own key");
        assertEquals("n1", images.getAsJsonObject("1|Island").get("normal").getAsString());
    }

    @Test void aCardHalfShowsTheCardItBelongsTo() {
        var art = List.<Map<String, TableArt.Art>>of(Map.of(
            "Brazen Borrower // Petty Theft", new TableArt.Art("https://c.test/small/front/b.jpg", "https://c.test/normal/front/b.jpg"),
            "Brazen Borrower", new TableArt.Art("https://c.test/small/front/b.jpg", "https://c.test/normal/front/b.jpg"),
            "Delver of Secrets // Insectile Aberration", new TableArt.Art("https://c.test/small/front/d.jpg", "https://c.test/normal/front/d.jpg")));
        var view = JsonParser.parseString("""
            {"players":[{"seat":0,"name":"A","Battlefield":{"count":1,"cards":[{"id":1,"name":"Insectile Aberration","back":true}]}}],
             "stack":[{"id":2,"seat":0,"name":"Petty Theft"}]}""").getAsJsonObject();
        TableArt.decorate(view, 0, art.stream().map(TableArt::index).toList());
        var images = view.getAsJsonObject("images");
        assertEquals("https://c.test/normal/front/b.jpg", images.getAsJsonObject("Petty Theft").get("normal").getAsString(), "An adventure shows its card");
        assertEquals("https://c.test/normal/back/d.jpg", images.getAsJsonObject("Insectile Aberration").get("normal").getAsString(), "A turned card shows its back");
        assertNull(TableArt.half(TableArt.index(art.get(0)), "Delver of Secrets", false), "A front face is no half");
    }

    @Test @Timeout(120) void aTicketOpensTheSeatStreamAndAnswersItsDecisions() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 99));
        var art = Map.of("Island", new TableArt.Art("https://example.test/s.jpg", "https://example.test/n.jpg"));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, i != 0, deck, List.of("Isamaru, Hound of Konda"), i == 0 ? art : null));
        String match = UUID.randomUUID().toString();
        try (var server = new BridgeServer("127.0.0.1", 0, TOKEN)) {
            server.start();
            var client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();
            var started = client.send(HttpRequest.newBuilder(URI.create(base + "/session")).header("Authorization", "Bearer " + TOKEN)
                .header("X-Match-Id", match).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(seats))).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(201, started.statusCode(), started.body());
            String ticket = Tickets.sign(KEY, match, 0, System.currentTimeMillis() + 60_000);

            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/stream?ticket=" + ticket.substring(0, ticket.length() - 2) + "xx")).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            String otherMatch = Tickets.sign(KEY, UUID.randomUUID().toString(), 0, System.currentTimeMillis() + 60_000);
            assertEquals(410, client.send(HttpRequest.newBuilder(URI.create(base + "/stream?ticket=" + otherMatch)).build(), HttpResponse.BodyHandlers.discarding()).statusCode());

            var stream = client.send(HttpRequest.newBuilder(URI.create(base + "/stream?ticket=" + ticket)).header("Origin", "https://deckbench.test").build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            assertEquals("*", stream.headers().firstValue("Access-Control-Allow-Origin").orElse(null), "A browser page may read it");
            assertTrue(stream.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
            try (var lines = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                JsonObject decided = null;
                boolean pictured = false;
                String answered = null;
                int views = 0;
                for (String line; (line = lines.readLine()) != null && views < 400; ) {
                    if (!line.startsWith("data: ")) continue;
                    views++;
                    var view = JsonParser.parseString(line.substring(6)).getAsJsonObject();
                    assertNotEquals("failed", view.get("status").getAsString(), String.valueOf(view.get("error")));
                    if (view.has("images") && view.getAsJsonObject("images").has("Island")) pictured = true;
                    var decision = view.get("decision");
                    if (decision == null || decision.isJsonNull()) continue;
                    var pending = decision.getAsJsonObject();
                    String id = pending.get("id").getAsString();
                    if (id.equals(answered)) continue;
                    // Each new question arrives without being asked; keep answering until the hand (and its art) is on the table.
                    if (answered != null) decided = pending;
                    if (decided != null && pictured) break;
                    // Answer the first question straight from the browser, as text so no preflight is needed.
                    var first = pending.getAsJsonArray("options").get(0).getAsJsonObject().get("id").getAsString();
                    var reply = new DecisionChannel.Reply(id, pending.get("version").getAsLong(), "stream_test_" + UUID.randomUUID().toString().replace("-", ""), List.of(first));
                    var sent = client.send(HttpRequest.newBuilder(URI.create(base + "/decide?ticket=" + ticket)).header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(reply))).build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, sent.statusCode(), sent.body());
                    assertEquals("*", sent.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
                    answered = id;
                    // The same answer again is a stale decision, not a second move.
                    var again = client.send(HttpRequest.newBuilder(URI.create(base + "/decide?ticket=" + ticket)).header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(new DecisionChannel.Reply(id, reply.version(), "stream_test_" + UUID.randomUUID().toString().replace("-", ""), List.of(first))))).build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(409, again.statusCode());
                }
                assertTrue(pictured, "The seat's view carries its deck's art");
                assertNotNull(decided, "After the answer, the stream brought the next question without being asked");
            }
            // A spectator's ticket opens the public stream and nothing else.
            String watching = Tickets.sign(KEY, match, MatchSession.SPECTATOR, System.currentTimeMillis() + 60_000);
            var refused = client.send(HttpRequest.newBuilder(URI.create(base + "/decide?ticket=" + watching)).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode());
            var watched = client.send(HttpRequest.newBuilder(URI.create(base + "/stream?ticket=" + watching)).build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, watched.statusCode());
            try (var lines = new BufferedReader(new InputStreamReader(watched.body(), StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    if (!line.startsWith("data: ")) continue;
                    var view = JsonParser.parseString(line.substring(6)).getAsJsonObject();
                    assertTrue(view.get("decision").isJsonNull(), "Nothing to answer");
                    for (var player : view.getAsJsonArray("players")) assertEquals(0, player.getAsJsonObject().getAsJsonObject("Hand").getAsJsonArray("cards").size());
                    break;
                }
            }
            var polled = client.send(HttpRequest.newBuilder(URI.create(base + "/watch")).header("Authorization", "Bearer " + TOKEN).header("X-Match-Id", match).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, polled.statusCode(), polled.body());
            assertTrue(JsonParser.parseString(polled.body()).getAsJsonObject().get("decision").isJsonNull());
        }
    }

    @Test void onlyTheRunningClockIsNotAChange() {
        var a = JsonParser.parseString("{\"clock\":{\"stage\":\"round\",\"remainingMs\":1000},\"absent\":[{\"seat\":1,\"remainingMs\":5}],\"turn\":2}").getAsJsonObject();
        var b = JsonParser.parseString("{\"clock\":{\"stage\":\"round\",\"remainingMs\":900},\"absent\":[{\"seat\":1,\"remainingMs\":4}],\"turn\":2}").getAsJsonObject();
        var c = JsonParser.parseString("{\"clock\":{\"stage\":\"overtime\",\"remainingMs\":900},\"absent\":[{\"seat\":1,\"remainingMs\":4}],\"turn\":2}").getAsJsonObject();
        assertEquals(TableProtocol.changeKey(a), TableProtocol.changeKey(b));
        assertNotEquals(TableProtocol.changeKey(a), TableProtocol.changeKey(c));
        assertTrue(a.getAsJsonObject("clock").has("remainingMs"), "The view itself keeps its clock");
    }
}
