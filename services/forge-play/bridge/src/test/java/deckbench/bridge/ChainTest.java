// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.*;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A chain that resolves while everyone passes: each step is kept with what it did, and answers are asked from the start. */
class ChainTest {
    @Test void aRowOfTheSameTriggerSpeedsUp() {
        assertEquals(1000, Chain.paceOf(1000, 1));
        assertEquals(500, Chain.paceOf(1000, 2));
        assertEquals(125, Chain.paceOf(1000, 9));
    }
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    private static Card card(MatchSession match, int owner, String name) {
        return forge.game.card.CardFactory.getCard(forge.model.FModel.getMagicDb().getCommonCards().getCard(name), player(match, owner), match.game());
    }
    private static Player player(MatchSession match, int seat) { return match.game().getRegisteredPlayers().get(seat); }
    private static void play(MatchSession match, int owner, String name) { match.game().getAction().moveToPlay(card(match, owner, name), null, null); }
    private static void put(MatchSession match, int owner, String name, ZoneType zone) { player(match, owner).getZone(zone).add(card(match, owner, name)); }
    private static List<MatchSession.Seat> seats() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Wastes", 99)), List.of("Isamaru, Hound of Konda")));
        return seats;
    }
    private static int requests;
    private static void answer(MatchSession match, int seat, DecisionChannel.Decision decision, String choice) {
        try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "chain_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
        catch (IllegalStateException moved) { /* The engine moved on; the next pass reads it again. */ }
    }
    private static void present(MatchSession match) { for (int seat = 0; seat < 4; seat++) match.seen(seat); }
    /** Everyone answers by default until Seat0 has a main phase with an empty stack; the engine then waits on that question. */
    private static void untilMain(MatchSession match) throws Exception {
        long until = System.currentTimeMillis() + 120000;
        while (System.currentTimeMillis() < until) {
            assertNotEquals("failed", match.status(), match.failure());
            present(match);
            for (int seat = 0; seat < 4; seat++) {
                var decision = match.channel(seat).pending();
                if (decision == null) continue;
                var view = match.view(seat);
                if (seat == 0 && decision.prompt().startsWith("Priority:") && String.valueOf(view.get("phase")).contains("MAIN1")
                    && view.get("activeSeat").getAsInt() == 0 && view.getAsJsonArray("stack").isEmpty()) return;
                answer(match, seat, decision, fallback(decision));
            }
            Thread.sleep(5);
        }
        fail("Seat0 never had a main phase");
    }
    /** Seat0 takes back the question it has, so the engine asks again with the cards just arranged. */
    private static void cast(MatchSession match, String name) throws Exception {
        long until = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < until) {
            present(match);
            var decision = match.channel(0).pending();
            var view = match.view(0);
            if (decision != null) {
                var spell = decision.options().stream().filter(o -> name.equals(o.label()) && "cast spell".equals(o.hint())).findFirst();
                if (spell.isPresent() && decision.prompt().startsWith("Priority:")) { answer(match, 0, decision, spell.get().id()); return; }
                var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                if (land.isPresent()) answer(match, 0, decision, land.get().id());
            }
            Thread.sleep(5);
        }
        fail(name + " was never offered");
    }
    private static List<String> results(JsonObject step) {
        var out = new ArrayList<String>();
        for (var each : step.getAsJsonArray("results")) {
            var result = each.getAsJsonObject();
            out.add(result.get("effect").getAsString() + (result.has("amount") ? result.get("amount").getAsInt() : "") + " " + String.join("+", result.getAsJsonArray("names").asList().stream().map(JsonElement::getAsString).sorted().toList()));
        }
        return out;
    }

    @Test @Timeout(170) void kozileksReturnIsNamedWithWhatItDidAndTheDeathsItSetOff() throws Exception {
        var seats = seats();
        try (var match = new MatchSession(seats)) {
            match.setBotPace(800);
            match.start();
            untilMain(match);
            for (int i = 0; i < 8; i++) play(match, 0, "Wastes");
            put(match, 0, "Breaker of Armies", ZoneType.Hand);
            put(match, 0, "Kozilek's Return", ZoneType.Graveyard);
            play(match, 1, "Llanowar Elves");
            play(match, 1, "Zulaport Cutthroat");
            cast(match, "Breaker of Armies");
            boolean marked = false, buried = false;
            JsonArray steps = null;
            long until = System.currentTimeMillis() + 60000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                present(match);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision != null) answer(match, seat, decision, fallback(decision));
                }
                var view = match.view(2);
                steps = view.getAsJsonArray("steps");
                var field = view.getAsJsonArray("players").get(1).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards");
                for (var each : field) marked |= each.getAsJsonObject().has("damage") && each.getAsJsonObject().get("damage").getAsInt() == 5;
                buried |= marked && field.isEmpty();
                if (steps.size() >= 4 && steps.asList().stream().allMatch(s -> !s.getAsJsonObject().get("state").getAsString().equals("stack"))) break;
                Thread.sleep(20);
            }
            assertNotNull(steps);
            var byName = new LinkedHashMap<String, JsonObject>();
            for (var step : steps) byName.putIfAbsent(step.getAsJsonObject().get("name").getAsString(), step.getAsJsonObject());
            var burn = byName.get("Kozilek's Return");
            assertNotNull(burn, "The card that did it is named: " + steps);
            assertEquals("trigger", burn.get("kind").getAsString());
            assertEquals("Graveyard", burn.get("from").getAsString());
            assertEquals(0, burn.get("seat").getAsInt());
            assertEquals(List.of("exiled Kozilek's Return", "damage5 Llanowar Elves+Zulaport Cutthroat", "died Llanowar Elves+Zulaport Cutthroat"), results(burn), steps.toString());
            assertTrue(byName.containsKey("Zulaport Cutthroat"), "The death triggers are steps too: " + steps);
            assertTrue(results(byName.get("Zulaport Cutthroat")).stream().anyMatch(r -> r.startsWith("life")), steps.toString());
            assertEquals(1, steps.asList().stream().map(s -> s.getAsJsonObject().get("chain").getAsInt()).distinct().count(), "It is all one chain: " + steps);
            assertTrue(marked, "The table saw the damage on the creatures before they died");
            assertTrue(buried, "Then saw them gone");
            assertTrue(match.view(2).getAsJsonArray("log").toString().contains("Kozilek's Return acts from the graveyard"));
        }
    }

    @Test @Timeout(170) void whoCanRespondIsAskedFromTheStartAndLettingItResolvePassesOnce() throws Exception {
        var seats = seats();
        try (var match = new MatchSession(seats)) {
            match.setReadTime(4000);
            match.start();
            untilMain(match);
            for (int i = 0; i < 8; i++) play(match, 0, "Wastes");
            put(match, 0, "Breaker of Armies", ZoneType.Hand);
            play(match, 1, "Mountain");
            put(match, 1, "Shock", ZoneType.Hand);
            cast(match, "Breaker of Armies");
            JsonObject reading = null;
            long until = System.currentTimeMillis() + 30000;
            while (reading == null && System.currentTimeMillis() < until) {
                present(match);
                var decision = match.channel(0).pending();
                if (decision != null) answer(match, 0, decision, fallback(decision));
                if (match.view(1).has("reading")) reading = match.view(1).getAsJsonObject("reading");
                Thread.sleep(5);
            }
            assertNotNull(reading, "The cast is read");
            assertEquals("[\"Shock\"]", reading.getAsJsonArray("responses").toString(), "Seat1 can respond");
            assertEquals(0, match.view(2).getAsJsonObject("reading").getAsJsonArray("responses").size(), "Seat2 cannot, and is not told who can");
            int item = reading.get("item").getAsInt();
            assertThrows(IllegalStateException.class, () -> match.read(1, item + 1, "pass"), "A stale spell is refused");
            match.read(1, item, "pass"); match.read(2, item, "ack"); match.read(3, item, "ack");
            boolean resolved = false;
            until = System.currentTimeMillis() + 30000;
            while (!resolved && System.currentTimeMillis() < until) {
                present(match);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var stack = match.view(seat).getAsJsonArray("stack");
                    if (seat == 1 && decision.prompt().startsWith("Priority:")) assertTrue(stack.isEmpty(), "Seat1 let it resolve and must not be asked again");
                    if (seat == 0 && stack.isEmpty()) { resolved = true; break; }
                    answer(match, seat, decision, fallback(decision));
                }
                Thread.sleep(5);
            }
            assertTrue(resolved, "The spell resolved");
        }
    }
}
