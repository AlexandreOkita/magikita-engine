// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.*;
import forge.game.phase.PhaseType;
import org.junit.jupiter.api.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The two prerelease modes: Sealed one against one, and Two-Headed Giant with its shared turn, life and hands. */
class LimitedModesTest {
    private static final MatchSession.Clock NONE = new MatchSession.Clock("none", 0, 0);
    @BeforeAll static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }
    private static MatchSession.CardEntry card(String name, int count) { return new MatchSession.CardEntry(name, count); }
    private static List<MatchSession.Seat> seats(int count, boolean bots, MatchSession.CardEntry... main) {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < count; i++) seats.add(new MatchSession.Seat("Seat" + i, bots, List.of(main), List.of()));
        return seats;
    }
    /** Unblockable creatures, so no board stall keeps the bots from finishing. */
    private static final MatchSession.CardEntry[] BLADES = {card("Island", 17), card("Slither Blade", 23)};
    private static MatchSession table(List<MatchSession.Seat> seats, MatchSession.Mode mode) { return new MatchSession(seats, NONE, true, 7L, mode); }
    private static JsonObject player(JsonObject view, int seat) { return view.getAsJsonArray("players").get(seat).getAsJsonObject(); }
    private static JsonArray hand(JsonObject view, int seat) { return player(view, seat).getAsJsonObject("Hand").getAsJsonArray("cards"); }
    private static int count(JsonObject view, int seat, String zone) { return player(view, seat).getAsJsonObject(zone).get("count").getAsInt(); }
    private static List<Integer> active(JsonObject view) { return view.getAsJsonArray("activeSeats").asList().stream().map(JsonElement::getAsInt).toList(); }

    /** Answers every open question with "ok", else the fewest options it takes. */
    private int requests;
    private void answer(MatchSession match, int seats) {
        for (int seat = 0; seat < seats; seat++) {
            var decision = match.channel(seat).pending();
            if (decision == null) continue;
            var ids = decision.options().stream().map(DecisionChannel.Option::id).toList();
            var choice = ids.contains("ok") ? List.of("ok") : ids.subList(0, decision.min());
            try { match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), choice)); }
            catch (IllegalStateException stale) { /* Answered meanwhile. */ }
        }
    }
    private interface Look { boolean done(JsonObject view); }
    /** Plays on with plain answers, showing each new view of seat 0 to `look` until it is done. */
    private void play(MatchSession match, int seats, Look look) throws Exception {
        long until = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < until) {
            assertNotEquals("failed", match.status(), match.failure());
            if (!match.status().equals("created") && look.done(match.view(0))) return;
            answer(match, seats);
            Thread.sleep(3);
        }
        fail("The game did not get there");
    }
    private static JsonObject finish(MatchSession match, AtomicReference<String> report) throws Exception {
        long until = System.currentTimeMillis() + 150_000;
        while (report.get() == null && System.currentTimeMillis() < until) {
            assertNotEquals("failed", match.status(), match.failure());
            Thread.sleep(20);
        }
        assertNotNull(report.get(), "The bots never finished: " + match.view(0).get("tableTurn"));
        return JsonParser.parseString(report.get()).getAsJsonObject();
    }

    @Test @Timeout(200) void twoBotsPlaySealedToAResult() throws Exception {
        var report = new AtomicReference<String>();
        try (var match = table(seats(2, true, BLADES), MatchSession.Mode.SEALED)) {
            assertEquals(20, match.game().getRegisteredPlayers().get(0).getLife());
            assertEquals(10, match.game().getRules().getPoisonCountersToLose());
            match.onResult(report::set);
            match.start();
            var result = finish(match, report);
            assertEquals(1, result.get("A").getAsInt() + result.get("B").getAsInt());
            assertTrue(result.getAsJsonArray("seats").get(0).getAsJsonObject().getAsJsonArray("commanders").isEmpty());
            var view = match.view(0);
            assertEquals("sealed", view.get("mode").getAsString());
            assertEquals(1, active(view).size());
        }
    }
    @Test @Timeout(200) void fourBotsPlayTwoHeadedGiantToAResultOnSharedLife() throws Exception {
        var report = new AtomicReference<String>();
        try (var match = table(seats(4, true, BLADES), MatchSession.Mode.GIANT)) {
            match.onResult(report::set);
            match.start();
            var result = finish(match, report);
            assertEquals(1, result.get("A").getAsInt() + result.get("B").getAsInt(), "A team falls as one");
            boolean hurt = false;
            for (var entry : result.getAsJsonArray("lives")) {
                var life = entry.getAsJsonObject().getAsJsonArray("life");
                assertEquals(life.get(0).getAsInt(), life.get(2).getAsInt());
                assertEquals(life.get(1).getAsInt(), life.get(3).getAsInt());
                hurt |= life.get(0).getAsInt() < 30 || life.get(1).getAsInt() < 30;
            }
            assertTrue(hurt);
            var seats = result.getAsJsonArray("seats");
            for (int seat = 0; seat < 2; seat++)
                assertEquals(seats.get(seat).getAsJsonObject().get("lost").getAsBoolean(), seats.get(seat + 2).getAsJsonObject().get("lost").getAsBoolean());
        }
    }
    @Test @Timeout(120) void aTeamSharesItsTurnItsStopsAndItsHands() throws Exception {
        try (var match = table(seats(4, false, card("Plains", 40)), MatchSession.Mode.GIANT)) {
            assertEquals(15, match.game().getRules().getPoisonCountersToLose());
            for (int seat = 0; seat < 4; seat++) match.setStops(seat, new MatchSession.Stops(Set.of(PhaseType.UPKEEP, PhaseType.MAIN1), Set.of()));
            match.start();
            var asked = new HashMap<Integer, Set<Integer>>();
            var turns = new TreeMap<Integer, List<Integer>>();
            var tableTurns = new TreeMap<Integer, Integer>();
            var main = new TreeMap<Integer, List<Integer>>();
            play(match, 4, view -> {
                if (!view.has("turn") || view.get("turn").getAsInt() == 0) return false;
                int turn = view.get("turn").getAsInt();
                turns.putIfAbsent(turn, active(view)); tableTurns.put(turn, view.get("tableTurn").getAsInt());
                for (int seat = 0; seat < 4; seat++) {
                    var pending = match.channel(seat).pending();
                    if (pending != null && pending.options().stream().anyMatch(o -> o.id().equals("ok"))) asked.computeIfAbsent(turn, k -> new HashSet<>()).add(seat);
                }
                if ("MAIN1".equals(view.get("phase").getAsString())) main.putIfAbsent(turn, java.util.stream.IntStream.range(0, 4).map(seat -> count(view, seat, "Library")).boxed().toList());
                if (turn == 1) for (int seat = 0; seat < 4; seat++) assertEquals(30, player(view, seat).get("life").getAsInt());
                return turn >= 5;
            });
            var first = turns.get(1);
            assertEquals(2, first.size());
            assertEquals(first.get(0) + 2, first.get(1), "Both players of one team are active");
            assertEquals(first, turns.get(3)); assertEquals(first, turns.get(5));
            assertEquals(turns.get(2), turns.get(4)); assertNotEquals(first, turns.get(2));
            assertEquals(List.of(1, 1, 2, 2, 3), List.copyOf(tableTurns.values()), "Each team's turn counts once");
            // The starting team skips its first draw, once; everyone draws on their team's turns after that.
            for (int seat : first) { assertEquals(33, main.get(1).get(seat)); assertEquals(32, main.get(3).get(seat)); }
            for (int seat : turns.get(2)) { assertEquals(33, main.get(1).get(seat)); assertEquals(32, main.get(2).get(seat)); }
            // A stop on "own turn" holds both teammates and no opponent.
            for (int turn = 1; turn <= 4; turn++) assertEquals(Set.copyOf(turns.get(turn)), asked.get(turn), "Turn " + turn);

            var own = match.view(0);
            assertEquals("giant", own.get("mode").getAsString());
            assertEquals(count(own, 2, "Hand"), hand(own, 2).size(), "A teammate's hand is open");
            assertEquals("Plains", hand(own, 2).get(0).getAsJsonObject().get("name").getAsString());
            for (int foe : List.of(1, 3)) assertTrue(hand(own, foe).isEmpty(), "An opponent's hand is not");
            var watching = match.view(MatchSession.SPECTATOR);
            for (int seat = 0; seat < 4; seat++) assertTrue(hand(watching, seat).isEmpty(), "Nobody watching sees a hand");

            match.concede(2);
            var over = match.view(0);
            assertTrue(player(over, 0).get("lost").getAsBoolean(), "A concession takes the team out");
            assertTrue(player(over, 2).get("lost").getAsBoolean());
            assertEquals(0, over.getAsJsonObject("result").get("A").getAsInt());
            assertEquals(1, over.getAsJsonObject("result").get("B").getAsInt());
        }
    }
    @Test void passingUntilMyTurnEndsOnTheTeammatesTurn() throws Exception {
        try (var match = table(seats(4, false, card("Plains", 40)), MatchSession.Mode.GIANT)) {
            match.start();
            play(match, 4, view -> view.has("turn") && view.get("turn").getAsInt() == 1);
            int mate = active(match.view(0)).get(0), other = mate + 2;
            play(match, 4, view -> view.get("turn").getAsInt() == 2);
            match.setPassing(mate, true); match.setPassing(other, true);
            play(match, 4, view -> view.get("turn").getAsInt() == 3);
            for (int seat : List.of(mate, other)) assertFalse(match.view(seat).has("passing"), "The team's turn began");
        }
    }
    @Test void eachModeRefusesTheWrongTable() {
        assertThrows(IllegalArgumentException.class, () -> table(seats(4, true, BLADES), MatchSession.Mode.SEALED));
        assertThrows(IllegalArgumentException.class, () -> table(seats(2, true, BLADES), MatchSession.Mode.GIANT));
        assertThrows(IllegalArgumentException.class, () -> table(seats(2, true, card("Forest", 39)), MatchSession.Mode.SEALED));
        assertThrows(IllegalArgumentException.class, () -> table(seats(2, true, card("Forest", 99), card("Plains", 99), card("Island", 53)), MatchSession.Mode.SEALED));
        assertThrows(IllegalArgumentException.class, () -> table(seats(2, true, BLADES), MatchSession.Mode.COMMANDER));
        var led = List.of(new MatchSession.Seat("A", true, List.of(BLADES), List.of("Isamaru, Hound of Konda")), new MatchSession.Seat("B", true, List.of(BLADES), List.of()));
        assertThrows(IllegalArgumentException.class, () -> table(led, MatchSession.Mode.SEALED));
        assertThrows(IllegalArgumentException.class, () -> MatchSession.Mode.of("draft"));
        assertEquals(MatchSession.Mode.COMMANDER, MatchSession.Mode.of(null));
    }
    /** Every card a Reality Fracture booster can hold, under its own name, "Front // Back" and the front face alone. */
    @Test void everyRealityFractureCardPlays() throws Exception {
        var line = Pattern.compile("^\\S+ [A-Z] (.+?)(?: @.*)?(?: \\$\\{.*)?$");
        var names = new LinkedHashSet<String>();
        boolean cards = false;
        for (String text : Files.readAllLines(Path.of(System.getProperty("forge.assets"), "res", "editions", "Reality Fracture.txt"))) {
            if (text.startsWith("[")) { cards = text.equals("[cards]"); continue; }
            if (!cards || text.isBlank() || text.startsWith("#")) continue;
            var found = line.matcher(text);
            assertTrue(found.matches(), "Unread line: " + text);
            names.add(found.group(1).trim());
        }
        assertTrue(names.size() > 250, "Only " + names.size() + " cards read");
        var failed = new TreeSet<String>();
        int faces = 0;
        for (String name : names) {
            var spellings = new LinkedHashSet<>(List.of(name));
            var paper = MatchSession.resolveCard(name);
            if (paper == null) { failed.add(name); continue; }
            var other = paper.getRules().getOtherPart();
            if (other != null) {
                faces++;
                String front = paper.getRules().getMainPart().getName();
                spellings.add(front); spellings.add(front + " // " + other.getName());
            }
            for (String spelling : spellings) {
                var resolved = MatchSession.resolveCard(spelling);
                if (resolved == null || !resolved.getName().equals(paper.getName())) failed.add(spelling);
            }
            var deck = new forge.deck.Deck("one");
            deck.getMain().add(paper, 1);
            if (!deck.getValid().getRight().isEmpty()) failed.add(name + " (unsupported)");
        }
        System.out.println("FRA: " + names.size() + " names, " + faces + " with a second face, failed " + failed);
        assertEquals(Set.of(), failed);
    }
}
