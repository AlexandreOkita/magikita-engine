// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A spell just cast waits on the stack for the other players to read it, and anyone can hold it up for the table. */
class ReadCastTest {
    private static final long READ_MS = 1500;
    private static boolean hasSpell(JsonObject view) {
        for (var item : view.getAsJsonArray("stack")) if (item.getAsJsonObject().get("kind").getAsString().equals("spell")) return true;
        return false;
    }

    @Test @Timeout(150) void theTableReadsACastAndAnyoneCanHoldIt() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Mountain", 60), new MatchSession.CardEntry("Raging Goblin", 39)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.setReadTime(READ_MS);
            match.start();
            int requests = 0;
            JsonObject reading = null;
            var landed = new HashSet<Integer>();
            long until = System.currentTimeMillis() + 120000;
            while (reading == null && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    for (int s = 0; s < 4; s++) match.seen(s);
                    var view = match.view(seat);
                    if (view.has("reading")) { reading = view.getAsJsonObject("reading"); break; }
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN") && view.has("activeSeat") && view.get("activeSeat").getAsInt() == seat;
                    if (decision.prompt().startsWith("Priority:") && main) {
                        int turn = view.get("turn").getAsInt();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var goblin = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && "Raging Goblin".equals(o.label()) && !Boolean.FALSE.equals(o.playable())).findFirst();
                        if (land.isPresent() && landed.add(turn)) choice = land.get().id();
                        else if (goblin.isPresent()) choice = goblin.get().id();
                    }
                    try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException moved) { /* The engine moved on; the next pass reads it again. */ }
                }
                Thread.sleep(5);
            }
            assertNotNull(reading, "A cast must open a read window");
            int item = reading.get("item").getAsInt(), caster = reading.get("seat").getAsInt();
            var waiting = new ArrayList<Integer>();
            reading.getAsJsonArray("waiting").forEach(seat -> waiting.add(seat.getAsInt()));
            assertFalse(waiting.contains(caster), "The caster is not waited on");
            assertEquals(3, waiting.size(), "Every other player at the table reads it: " + reading);
            assertEquals(READ_MS, reading.get("totalMs").getAsLong());
            assertTrue(hasSpell(match.view(caster)), "The spell waits on the stack");
            for (int seat = 0; seat < 4; seat++) assertNull(match.channel(seat).pending(), "Nobody gets priority while the table reads");

            // Two of three have read it; the third holds it for the table, well past the window.
            match.read(waiting.get(0), item, "ack");
            match.read(waiting.get(1), item, "ack");
            match.read(waiting.get(2), item, "hold");
            long held = System.currentTimeMillis() + READ_MS * 2;
            while (System.currentTimeMillis() < held) { for (int s = 0; s < 4; s++) match.seen(s); Thread.sleep(50); }
            var still = match.view(caster);
            assertTrue(still.has("reading"), "A hold keeps the spell up past the window");
            assertEquals(List.of(waiting.get(2)), List.of(still.getAsJsonObject("reading").getAsJsonArray("held").get(0).getAsInt()));
            assertThrows(IllegalStateException.class, () -> match.read(caster, item + 1, "ack"), "A stale spell is refused");

            match.read(waiting.get(2), item, "release");
            long released = System.currentTimeMillis() + 2000;
            while (match.view(caster).has("reading") && System.currentTimeMillis() < released) { for (int s = 0; s < 4; s++) match.seen(s); Thread.sleep(20); }
            assertFalse(match.view(caster).has("reading"), "Letting it go ends the window at once");
        }
    }
}
