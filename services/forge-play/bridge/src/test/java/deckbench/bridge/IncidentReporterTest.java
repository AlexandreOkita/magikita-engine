// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** The match machine sends each incident to the site, which keeps it after the machine is gone; a failing site gets another try. */
class IncidentReporterTest {
    @Test void anIncidentReachesTheSiteWithTheMatchAndTheToken() throws Exception {
        var received = new LinkedBlockingQueue<String[]>();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/api/play/incidents", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // The first try fails as a busy site would; the reporter tries again.
            int status = calls.incrementAndGet() == 1 ? 503 : 201;
            if (status == 201) received.add(new String[] {exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("X-Match-Id"), body});
            exchange.sendResponseHeaders(status, -1); exchange.close();
        });
        site.start();
        try {
            String token = "incident-test-token-0123456789abcdef0123";
            var reporter = new IncidentReporter("http://127.0.0.1:" + site.getAddress().getPort() + "/api/play/incidents", token);
            String match = "30637e45-11d9-402d-9cb6-592a8ac03040";
            reporter.report(match, new Incident(1L, "stopped", 26, "END_OF_TURN", "Brazen Borrower", null, "java.lang.UnsupportedOperationException", "Hidden card selection", List.of("frame"), List.of("line")));
            var got = received.poll(20, TimeUnit.SECONDS);
            assertNotNull(got, "The site got the report");
            assertEquals("Bearer " + token, got[0]);
            assertEquals(match, got[1]);
            var body = JsonParser.parseString(got[2]).getAsJsonObject();
            assertEquals("stopped", body.get("kind").getAsString());
            assertEquals("Brazen Borrower", body.get("card").getAsString());
            assertEquals(26, body.get("turn").getAsInt());
            assertEquals("frame", body.getAsJsonArray("trace").get(0).getAsString());
            assertEquals(2, calls.get(), "Once refused by a failing site, then delivered");
            reporter.flush(1000);
        } finally { site.stop(0); }
    }
    @Test void aPlayersComputerSendsOnlyResultsAndOnlyWithItsOwnCode() throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.add(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization") + " " + exchange.getRequestHeaders().getFirst("X-Match-Id"));
            exchange.sendResponseHeaders(201, -1); exchange.close();
        });
        site.start();
        try {
            var reporter = IncidentReporter.forOwnComputer("http://127.0.0.1:" + site.getAddress().getPort() + "/");
            reporter.reportResult("before-its-code", "{}");
            // Whatever was queued before the code arrived has run by the time this returns.
            Thread.sleep(300);
            reporter.authorize("the-code");
            reporter.report("a-match", new Incident(1L, "stopped", 1, null, null, null, "Error", null, List.of(), List.of()));
            reporter.reportClosed("a-match", "inactive");
            reporter.reportResult("a-match", "{}");
            assertEquals("/api/play/results Bearer the-code a-match", received.poll(20, TimeUnit.SECONDS));
            reporter.flush(2000);
            assertTrue(received.isEmpty(), "Nothing else leaves the computer");
        } finally { site.stop(0); }
    }
    @Test void aTraceKeepsItsCausesAndStaysShort() {
        var error = new RuntimeException("outer", new IllegalStateException("inner"));
        var trace = Incident.trace(error);
        assertTrue(trace.stream().anyMatch(line -> line.startsWith("Caused by: java.lang.IllegalStateException: inner")));
        assertTrue(trace.size() <= Incident.TRACE_LINES);
    }
}
