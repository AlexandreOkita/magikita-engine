// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import com.google.gson.JsonParser;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ForgeSessionTest {
    private static List<MatchSession.Seat> plains(boolean bots) {
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, bots, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        return seats;
    }
    /** Regulation 1e and 1g, with the direction the regulation's own example does not use: A2 starts counterclockwise. */
    @Test @Timeout(120) void teamUpStartOrderDirectionAndFirstDraw() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            var order = new ArrayList<Integer>();
            var libraries = new HashMap<Integer, Integer>();
            boolean sawDrawWinnerAsk = false;
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (order.size() < 5 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (decision.options().get(0).id().startsWith("team:")) {
                        int winner = view.getAsJsonObject("procedure").get("drawWinner").getAsInt();
                        assertEquals(winner, seat, "The first human of the winning team decides");
                        sawDrawWinnerAsk = true;
                        choice = "team:0";
                    }
                    if (decision.options().get(0).id().startsWith("seat:")) { assertEquals(0, seat); choice = "seat:2"; }
                    if (decision.options().get(0).id().startsWith("direction:")) { assertEquals(1, seat, "The other team chooses the direction"); choice = "direction:counterclockwise"; }
                    int active = view.has("activeSeat") ? view.get("activeSeat").getAsInt() : -1;
                    if (view.has("turn") && view.get("turn").getAsInt() > 0 && active >= 0 && (order.isEmpty() || order.get(order.size() - 1) != active)) {
                        order.add(active);
                        libraries.putIfAbsent(active, view.getAsJsonArray("players").get(active).getAsJsonObject().getAsJsonObject("Library").get("count").getAsInt());
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(sawDrawWinnerAsk);
            assertEquals(List.of(2, 1, 0, 3, 2), order, "A2 starts, counterclockwise: A2, B1, A1, B2");
            assertEquals(92, libraries.get(2), "The starting player skips the first draw: " + libraries);
            assertEquals(91, libraries.get(1), "Later players draw on their first turn: " + libraries);
        }
    }
    /** Library searches select from a zone the table never draws: Sakura-Tribe Elder is the card that failed in play. */
    @Test @Timeout(120) void librarySearchIsAnswerable() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Forest", 60), new MatchSession.CardEntry("Sakura-Tribe Elder", 39)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            boolean searched = false, resolved = false;
            var seen = new LinkedHashSet<String>();
            long until = System.currentTimeMillis() + 100000;
            while (!resolved && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (seat == 0) {
                        seen.add(decision.prompt().substring(0, Math.min(50, decision.prompt().length())) + " " + decision.options().stream().map(o -> o.label() + "/" + o.hint()).limit(4).toList());
                        var view = match.view(0);
                        var battlefield = view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards");
                        int lands = 0;
                        for (var card : battlefield) if (card.getAsJsonObject().has("land")) lands++;
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint())).findFirst();
                        var ability = decision.options().stream().filter(o -> "activate ability".equals(o.hint()) && "Sakura-Tribe Elder".equals(o.label())).findFirst();
                        var found = decision.options().stream().filter(o -> "Choose this card".equals(o.hint())).findFirst();
                        boolean mainPhase = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN");
                        if (found.isPresent()) {
                            assertEquals("Forest", found.get().label(), "Only basic lands qualify");
                            assertEquals("Forest", found.get().card(), "The searched card is shown to its owner");
                            choice = found.get().id();
                            searched = true;
                        }
                        else if (searched && decision.prompt().startsWith("Priority:")) { resolved = true; break; }
                        else if (decision.prompt().startsWith("Priority:")) {
                            if (ability.isPresent()) choice = ability.get().id();
                            else if (land.isPresent() && mainPhase) choice = land.get().id();
                            else if (spell.isPresent() && lands >= 2 && mainPhase) choice = spell.get().id();
                        }
                        else if (decision.options().stream().anyMatch(o -> o.id().equals("yes"))) choice = "yes";
                        else if (decision.prompt().contains("Pay Mana")) choice = decision.options().stream().filter(o -> o.id().startsWith("card:")).map(o -> o.id()).findFirst().orElse(choice);
                        else if (decision.prompt().equals("Choose ability")) choice = decision.options().get(0).id();
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(searched, "Sakura-Tribe Elder must reach the library search: " + seen);
            assertTrue(resolved, "The search must finish: " + seen);
        }
    }
    /** The card that stopped a real game: targets open a zone, then Forge may ask which counter to move. */
    @Test @Timeout(150) void tidusMovesACounterBetweenTwoTargets() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Command Tower", 70), new MatchSession.CardEntry("Walking Ballista", 29)), List.of("Tidus, Yuna's Guardian")));
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0;
            boolean targeted = false, moved = false;
            var seen = new LinkedHashSet<String>();
            long until = System.currentTimeMillis() + 135000;
            // Only seat 0's turns matter here: the others pass, and seat 0 stops in its main phase.
            match.setStops(0, new MatchSession.Stops(Set.of(forge.game.phase.PhaseType.MAIN1), Set.of()));
            while (!moved && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int other = 1; other < 4; other++) match.setPassing(other, true);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (seat == 0) {
                        var view = match.view(0);
                        var battlefield = view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards");
                        int untapped = 0, serpents = 0;
                        boolean tidus = false;
                        for (var item : battlefield) {
                            var card = item.getAsJsonObject();
                            if (card.has("land") && !card.get("tapped").getAsBoolean()) untapped++;
                            String name = card.get("name").getAsString();
                            if (name.equals("Walking Ballista")) { serpents++; if (card.has("counters") && card.getAsJsonObject("counters").entrySet().stream().anyMatch(e -> e.getValue().getAsInt() >= 2)) moved = true; }
                            if (name.startsWith("Tidus")) { tidus = true; if (card.has("counters")) moved = true; }
                        }
                        String prompt = decision.prompt();
                        if (!prompt.startsWith("Priority:") && !prompt.contains("Pay Mana") && !prompt.startsWith("Choose X")) seen.add(prompt.substring(0, Math.min(90, prompt.length())) + " " + decision.options().stream().map(o -> o.label() + "/" + o.hint()).limit(5).toList());
                        for (var item : view.getAsJsonArray("stack")) { var d = item.getAsJsonObject(); if (!d.get("kind").getAsString().equals("spell")) seen.add("STACK " + d.get("description").getAsString()); }
                        seen.add("serpents=" + serpents + " tidus=" + tidus);
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        var commander = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().startsWith("Tidus")).findFirst();
                        var serpent = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Walking Ballista")).findFirst();
                        boolean main = String.valueOf(view.get("phase")).contains("MAIN");
                        boolean stackEmpty = view.getAsJsonArray("stack").isEmpty();
                        if (prompt.startsWith("Priority:")) {
                            if (land.isPresent() && main) choice = land.get().id();
                            else if (commander.isPresent() && main && stackEmpty && untapped >= 3) choice = commander.get().id();
                            else if (serpent.isPresent() && main && stackEmpty && tidus && untapped >= 2 && serpents < 2) choice = serpent.get().id();
                        }
                        else if (prompt.toLowerCase().contains("target") && decision.options().stream().anyMatch(o -> o.label().equals("Walking Ballista"))) {
                            targeted = true;
                            var free = decision.options().stream().filter(o -> o.label().equals("Walking Ballista") && !Boolean.TRUE.equals(o.selected())).findFirst();
                            if (free.isPresent() && decision.options().stream().filter(o -> Boolean.TRUE.equals(o.selected())).count() < 2) choice = free.get().id();
                        }
                        else if (decision.options().stream().anyMatch(o -> o.id().equals("yes"))) choice = "yes";
                        else if (decision.options().stream().anyMatch(o -> o.label().equals("1")) && decision.options().stream().allMatch(o -> o.label().matches("\\d+"))) choice = decision.options().stream().filter(o -> o.label().equals("1")).findFirst().get().id();
                        
                    }
                    if (!moved) match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(targeted, "The trigger must reach its targets: " + seen);
            assertTrue(moved, "The counter must move: " + match.failure() + " " + seen);
        }
    }
    /** The new button: no plain priority question until the seat's own next turn, and then it switches itself off. */
    @Test @Timeout(120) void passUntilMyTurnSkipsPriorityAndEndsOnMyTurn() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            int requests = 0, turnsPassed = 0, lastActive = -1;
            boolean armed = false, back = false;
            long until = System.currentTimeMillis() + 100000;
            while (!back && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4 && !back; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    int active = view.has("activeSeat") ? view.get("activeSeat").getAsInt() : -1;
                    int turn = view.has("turn") ? view.get("turn").getAsInt() : 0;
                    if (active != lastActive) { if (armed && active != 0) turnsPassed++; lastActive = active; }
                    if (seat == 0 && turn >= 1) {
                        if (!armed && decision.prompt().startsWith("Priority:")) { match.setPassing(0, true); armed = true; }
                        else if (armed && decision.prompt().startsWith("Priority:")) {
                            assertEquals(0, active, "Passing must not ask for priority on another seat's turn");
                            if (turnsPassed >= 2) {
                                assertFalse(view.has("passing"), "It switches itself off on the seat's own turn");
                                back = true;
                                break;
                            }
                        }
                    }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(back, "Seat 0 must get priority again on its own turn");
        }
    }
    /** The table's counter advances once all four seats have played, and an extra turn does not move it. */
    @Test @Timeout(120) void tableTurnCountsFullCyclesAndIgnoresExtraTurns() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            int requests = 0;
            boolean extraAdded = false;
            var tableTurns = new java.util.TreeMap<Integer, Integer>();
            var owners = new java.util.TreeMap<Integer, Integer>();
            long until = System.currentTimeMillis() + 100000;
            while (!tableTurns.containsKey(7) && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    int turn = view.has("turn") ? view.get("turn").getAsInt() : 0;
                    if (turn >= 1) {
                        int active = view.get("activeSeat").getAsInt();
                        tableTurns.put(turn, view.get("tableTurn").getAsInt());
                        owners.put(turn, active);
                        // The engine is waiting for this decision, so the extra turn is queued as a resolving spell would.
                        if (!extraAdded) {
                            match.game().getPhaseHandler().addExtraTurn(new ArrayList<>(match.game().getRegisteredPlayers()).get(active));
                            extraAdded = true;
                        }
                    }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertEquals(owners.get(1), owners.get(2), "Turn 2 is the first seat's extra turn: " + owners);
            assertEquals(List.of(1, 1, 1, 1, 1, 2, 2), List.copyOf(tableTurns.values()).subList(0, 7), "Five turns in the first cycle, then the next: " + tableTurns);
        }
    }
    /** Regulation 1l: every seat gets one overtime turn, counting the current one, then the round ends and is scored. */
    @Test @Timeout(120) void overtimeEndsAfterOneTurnPerPlayerAndScores() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(true), "table", 0, 600000)) {
            match.start();
            long until = System.currentTimeMillis() + 100000;
            while (!match.status().equals("finished") && !match.status().equals("failed") && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals("finished", match.status(), match.failure());
            var view = match.view(0);
            assertEquals("time", view.getAsJsonObject("result").get("reason").getAsString());
            assertEquals(5, view.get("turn").getAsInt(), "Four overtime turns; the fifth starts and ends the round unplayed");
            assertEquals(0, view.getAsJsonObject("result").get("A").getAsInt());
            assertEquals(0, view.getAsJsonObject("result").get("B").getAsInt());
        }
    }
    /** A real double block of a real trampler, played through the same decisions the table answers. */
    @Test @Timeout(120) void tramplerSplitsDamageAmongTwoBlockersAndThePlayer() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            OwnMains.only(match, 4);
            int requests = 0;
            boolean placed = false, attacked = false, targetChosen = false, attackerChosen = false, split = false, refused = false;
            var blockers = new HashSet<String>();
            var seen = new ArrayList<String>();
            long until = System.currentTimeMillis() + 100000;
            int life = 40;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt();
                    if (seen.size() < 80) seen.add(seat + ": " + prompt.substring(0, Math.min(70, prompt.length())));
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = "team:0";
                    if (first.startsWith("seat:")) choice = "seat:0";
                    if (first.startsWith("direction:")) choice = "direction:clockwise";
                    boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN1");
                    // The engine is parked on this decision, so the board can be set up without racing it.
                    if (!placed && seat == 0 && main && prompt.startsWith("Priority:")) {
                        var players = new ArrayList<>(match.game().getRegisteredPlayers());
                        var cards = forge.model.FModel.getMagicDb().getCommonCards();
                        var trampler = forge.game.card.Card.fromPaperCard(cards.getCard("Colossal Dreadmaw"), players.get(0));
                        trampler.setSickness(false);
                        players.get(0).getZone(forge.game.zone.ZoneType.Battlefield).add(trampler);
                        for (int i = 0; i < 2; i++) players.get(1).getZone(forge.game.zone.ZoneType.Battlefield).add(forge.game.card.Card.fromPaperCard(cards.getCard("Grizzly Bears"), players.get(1)));
                        placed = true;
                    }
                    if (seat == 0 && prompt.toLowerCase().contains("attack")) {
                        var target = decision.options().stream().filter(o -> o.id().startsWith("player:") && o.label().equals("Seat1")).findFirst();
                        var dreadmaw = decision.options().stream().filter(o -> "Colossal Dreadmaw".equals(o.label())).findFirst();
                        if (target.isPresent() && !targetChosen) { choice = target.get().id(); targetChosen = true; }
                        else if (dreadmaw.isPresent() && !attackerChosen) { choice = dreadmaw.get().id(); attackerChosen = true; }
                        else if (attackerChosen) attacked = true;
                    }
                    if (seat == 1 && attacked) {
                        var bear = decision.options().stream().filter(o -> "Grizzly Bears".equals(o.label()) && !blockers.contains(o.id()) && !Boolean.TRUE.equals(o.selected())).findFirst();
                        if (bear.isPresent() && blockers.size() < 2 && prompt.toLowerCase().contains("block")) { choice = bear.get().id(); blockers.add(bear.get().id()); }
                    }
                    List<String> answer = null;
                    if (seat == 0 && prompt.contains("assigns 6 combat damage")) {
                        // One question for the whole split: two bears, then the player, each with every amount from 0 to 6.
                        assertEquals(3, decision.min(), prompt);
                        assertEquals(21, decision.options().size(), "Seven amounts for each of three targets: " + decision.options());
                        assertEquals("lethal", decision.options().stream().filter(o -> o.id().equals("split:0:2")).findFirst().orElseThrow().hint(), "Lethal is marked");
                        assertEquals("defender", decision.options().stream().filter(o -> o.id().equals("split:2:0")).findFirst().orElseThrow().hint(), "The player comes last");
                        assertEquals("Grizzly Bears", decision.options().get(0).card());
                        // Current rules: trample needs lethal on every blocker to reach the player, so this split is asked again.
                        if (!refused) { answer = List.of("split:0:1", "split:1:2", "split:2:3"); refused = true; }
                        else { assertTrue(prompt.startsWith("That split isn't allowed"), prompt); answer = List.of("split:0:2", "split:1:2", "split:2:2"); split = true; }
                    }
                    if (view.has("players")) life = view.getAsJsonArray("players").get(1).getAsJsonObject().get("life").getAsInt();
                    if (split && life == 38) {
                        var board = view.getAsJsonArray("players").get(1).getAsJsonObject().getAsJsonObject("Battlefield");
                        assertEquals(0, board.get("count").getAsInt(), "Both blockers took lethal damage");
                        return;
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), answer != null ? answer : List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("The trampler must split 2, 2 and 2 onto the player. split=" + split + " life=" + life + " " + seen);
        }
    }
    /** Collective Resistance: every mode shows its own text, and "one or more" can stop after the first. */
    @Test @Timeout(120) void modesShowTheirTextAndOneOrMoreCanStopEarly() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            OwnMains.only(match, 4);
            int requests = 0;
            boolean placed = false, cast = false, sawModes = false, stopped = false;
            var seen = new ArrayList<String>();
            long until = System.currentTimeMillis() + 100000;
            while (!stopped && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + seen);
                for (int seat = 0; seat < 4 && !stopped; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    String prompt = decision.prompt();
                    if (seen.size() < 60) seen.add(seat + ": " + prompt.substring(0, Math.min(70, prompt.length())));
                    List<String> choice = List.of(decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id());
                    var first = decision.options().get(0).id();
                    if (first.startsWith("team:")) choice = List.of("team:0");
                    if (first.startsWith("seat:")) choice = List.of("seat:0");
                    boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN1");
                    if (!placed && seat == 0 && main && prompt.startsWith("Priority:")) {
                        var players = new ArrayList<>(match.game().getRegisteredPlayers());
                        var cards = forge.model.FModel.getMagicDb().getCommonCards();
                        var battlefield = players.get(0).getZone(forge.game.zone.ZoneType.Battlefield);
                        for (int i = 0; i < 3; i++) battlefield.add(forge.game.card.Card.fromPaperCard(cards.getCard("Forest"), players.get(0)));
                        players.get(0).getZone(forge.game.zone.ZoneType.Hand).add(forge.game.card.Card.fromPaperCard(cards.getCard("Collective Resistance"), players.get(0)));
                        var theirs = players.get(1).getZone(forge.game.zone.ZoneType.Battlefield);
                        for (String name : List.of("Sol Ring", "Glorious Anthem", "Grizzly Bears")) theirs.add(forge.game.card.Card.fromPaperCard(cards.getCard(name), players.get(1)));
                        placed = true;
                        decision = null;
                        break; // Look at the same priority again, now that the hand changed.
                    }
                    if (seat == 0 && placed && !cast && prompt.startsWith("Priority:")) {
                        var spell = decision.options().stream().filter(o -> "Collective Resistance".equals(o.label())).findFirst();
                        if (spell.isPresent()) { choice = List.of(spell.get().id()); cast = true; }
                    }
                    boolean modes = seat == 0 && cast && decision.options().stream().anyMatch(o -> o.label().contains("Destroy target"));
                    if (modes && !sawModes) {
                        var labels = decision.options().stream().map(DecisionChannel.Option::label).toList();
                        assertTrue(labels.stream().anyMatch(l -> l.contains("Destroy target artifact")), labels.toString());
                        assertTrue(labels.stream().anyMatch(l -> l.contains("Destroy target enchantment")), labels.toString());
                        assertEquals(1, decision.min());
                        choice = List.of(decision.options().stream().filter(o -> o.label().contains("artifact")).findFirst().get().id());
                        sawModes = true;
                    }
                    else if (modes) {
                        assertEquals(0, decision.min(), "After the first mode, choosing more is optional");
                        choice = List.of();
                    }
                    else if (seat == 0 && sawModes) {
                        assertTrue(decision.options().stream().anyMatch(o -> "Sol Ring".equals(o.label())), "Stopping at one mode goes on to its target: " + decision.prompt());
                        stopped = true;
                        break;
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), choice));
                }
                Thread.sleep(5);
            }
            assertTrue(stopped, "Must reach the target after one mode. cast=" + cast + " modes=" + sawModes + " " + seen);
        }
    }
    /** Turtle Power!: two commanders that share Partner—Character select reach the command zone; Forge refuses a pair that cannot partner. */
    @Test @Timeout(120) void partnersStartInTheCommandZoneAndIllegalPairsAreRefused() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<>(plains(false));
        seats.set(0, new MatchSession.Seat("Seat0", false, List.of(new MatchSession.CardEntry("Plains", 98)), List.of("Leonardo, the Balance", "Donatello, the Brains")));
        var illegal = new ArrayList<>(plains(false));
        illegal.set(0, new MatchSession.Seat("Seat0", false, List.of(new MatchSession.CardEntry("Plains", 98)), List.of("Isamaru, Hound of Konda", "Grizzly Bears")));
        assertThrows(IllegalArgumentException.class, () -> new MatchSession(illegal));
        try (var match = new MatchSession(seats)) {
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            while (System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    if (view.has("turn") && view.get("turn").getAsInt() >= 1) {
                        var command = view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Command");
                        var names = new ArrayList<String>();
                        command.getAsJsonArray("cards").forEach(c -> names.add(c.getAsJsonObject().get("name").getAsString()));
                        assertEquals(List.of("Donatello, the Brains", "Leonardo, the Balance"), names.stream().sorted().toList());
                        return;
                    }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            fail("The game must reach its first turn");
        }
    }
    /** The disconnect policy: a seat gone past the limit concedes for its team, but an empty table is never scored. */
    @Test @Timeout(120) void aBotTakesTheSeatOfAnAbsentPlayerOnlyWhileSomeoneWatches() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.setAbsentLimit(60_000);
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            boolean started = false;
            while (!started && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4 && !started; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    if (view.has("turn") && view.get("turn").getAsInt() >= 1) { started = true; break; }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(started);
            long now = System.currentTimeMillis();
            assertFalse(match.dropAbsent(now), "Everyone is inside the limit");
            assertFalse(match.dropAbsent(now + 120_000), "Nobody is watching: no result for an empty table");
            for (int seat = 0; seat < 4; seat++) match.seen(seat);
            // Seats 0, 2 and 3 keep reading the table; seat 1 stopped a while ago.
            long later = System.currentTimeMillis() + 120_000;
            var lastSeen = MatchSession.class.getDeclaredField("lastSeen");
            lastSeen.setAccessible(true);
            long[] seen = (long[])lastSeen.get(match);
            for (int seat : List.of(0, 2, 3)) seen[seat] = later;
            long deadline = System.currentTimeMillis() + 20000;
            while (!match.dropAbsent(later) && System.currentTimeMillis() < deadline) {
                // The engine may be between decisions; answer so it parks on the next one.
                Thread.sleep(20);
            }
            Thread.sleep(300);
            assertEquals("running", match.status(), "Seat 1's team plays on");
            var table = match.view(0);
            assertEquals(1, table.getAsJsonArray("standIns").get(0).getAsInt(), "A bot plays seat 1");
            assertFalse(table.getAsJsonArray("players").get(1).getAsJsonObject().get("lost").getAsBoolean());
            assertFalse(match.dropAbsent(later), "A seat a bot plays is never absent");
        }
    }
    @Test @Timeout(120) void concedingEndsTheRoundForTheWholeTeam() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            var records = new java.util.concurrent.CopyOnWriteArrayList<String>();
            match.onResult(records::add);
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            boolean started = false;
            while (!started && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4 && !started; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    if (view.has("turn") && view.get("turn").getAsInt() >= 1) { started = true; break; }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(started);
            match.concede(1);
            Thread.sleep(300);
            assertEquals("finished", match.status(), match.failure());
            var result = match.view(0).getAsJsonObject("result");
            assertEquals("concession", result.get("reason").getAsString());
            assertEquals(2, result.get("A").getAsInt(), "Both players of team B are out");
            assertEquals(0, result.get("B").getAsInt());
            // The history gets one record: score, seats with their commanders and no player names, plays and lives by turn.
            assertEquals(1, records.size(), "Reported once");
            var record = JsonParser.parseString(records.get(0)).getAsJsonObject();
            assertEquals("concession", record.get("reason").getAsString());
            assertEquals(2, record.get("A").getAsInt());
            assertTrue(record.get("turns").getAsInt() >= 1);
            assertTrue(record.has("startSeat"));
            var seatList = record.getAsJsonArray("seats");
            assertEquals(4, seatList.size());
            assertTrue(seatList.get(1).getAsJsonObject().get("lost").getAsBoolean());
            assertFalse(seatList.get(0).getAsJsonObject().get("lost").getAsBoolean());
            assertFalse(records.get(0).matches("(?s).*Seat[0-3].*"), "No player names: " + records.get(0));
            assertTrue(record.getAsJsonArray("lives").size() >= 1, "Life at the start of the first turn");
        }
    }

    /** Real London mulligan and real scry through the same protocol the table uses. */
    @Test @Timeout(120) void londonBottomAndScryAreAnswerableByAHuman() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Preordain", 39)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            int mulligans = 0, requests = 0;
            boolean bottomed = false, confirmed = false, scried = false, kept = false;
            var seen = new LinkedHashSet<String>();
            long until = System.currentTimeMillis() + 100000;
            while (!scried && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    var hand = decision.options().stream().filter(o -> o.id().startsWith("card:")).toList();
                    if (decision.options().stream().anyMatch(o -> o.label().equalsIgnoreCase("Mulligan")))
                        assertEquals("done", match.view(seat).getAsJsonObject("procedure").get("stage").getAsString(), "The order is settled before opening hands");
                    if (seat == 0) {
                        seen.add(decision.prompt().substring(0, Math.min(70, decision.prompt().length())) + " " + decision.options().stream().map(o -> o.id().split(":")[0] + "=" + o.label() + "/" + o.hint()).limit(6).toList());
                        if (decision.options().stream().anyMatch(o -> o.label().equalsIgnoreCase("Mulligan")) && mulligans < 2) { choice = "cancel"; mulligans++; }
                        else if (decision.options().stream().anyMatch(o -> o.label().equalsIgnoreCase("Mulligan"))) { assertFalse(bottomed, "The keep question comes before the bottom cards"); assertEquals(7, match.view(0).getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Hand").getAsJsonArray("cards").size(), "Keep is decided on the full seven"); kept = true; }
                        else if (hand.stream().anyMatch(o -> "Keep in hand".equals(o.hint()))) {
                            assertTrue(hand.stream().allMatch(o -> Boolean.TRUE.equals(o.selected())), "Once enough cards are chosen only those stay selectable");
                            choice = "ok";
                            confirmed = true;
                        }
                        else if (hand.stream().anyMatch(o -> o.hint() != null && o.hint().startsWith("Put on the bottom"))) {
                            // London: the hand must be selectable, or the human can only take Auto.
                            assertFalse(hand.isEmpty(), "London mulligan must offer the hand");
                            assertTrue(kept, "The bottom cards are chosen only after keeping");
                            var pickedBefore = hand.stream().filter(o -> Boolean.TRUE.equals(o.selected())).count();
                            assertEquals(0, pickedBefore);
                            choice = hand.get(0).id();
                            bottomed = true;
                        }
                        else if (decision.options().stream().anyMatch(o -> o.id().equals("split"))) {
                            // Scry 2 is one arrangement: the second card on top, the first to the bottom.
                            var cards = decision.options().stream().filter(o -> !o.id().equals("split")).toList();
                            assertTrue(cards.stream().allMatch(o -> o.card() != null), "Scried cards must be visible to their owner");
                            assertEquals(2, cards.size());
                            assertEquals(3, decision.min());
                            match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(cards.get(1).id(), "split", cards.get(0).id())));
                            scried = true;
                            continue;
                        }
                        else if (decision.prompt().startsWith("Priority:")) {
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            // Only Preordain: Isamaru in the command zone also offers "cast spell", and these Islands cannot pay its {W}.
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && "Preordain".equals(o.label())).findFirst();
                            boolean hasMana = false;
                            for (var card : match.view(0).getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
                                if (!card.getAsJsonObject().get("tapped").getAsBoolean()) hasMana = true;
                            if (land.isPresent()) choice = land.get().id();
                            else if (spell.isPresent() && hasMana) choice = spell.get().id();
                        }
                        else if (!hand.isEmpty() && decision.options().stream().noneMatch(o -> o.id().equals("ok"))) choice = hand.get(0).id();
                    }
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(10);
            }
            assertTrue(bottomed && confirmed, "Second mulligan must ask for a card to bottom and confirm it");
            assertTrue(scried, "Preordain must reach the scry question: " + match.failure() + " " + seen);
            Thread.sleep(300);
            assertNotEquals("failed", match.status(), match.failure());
        }
    }

    @Test @Timeout(120) void realFourPlayerMulligansKeepHandsPrivate() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        // Synthetic test decks deliberately exercise the engine, not precon certification.
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, List.of(new MatchSession.CardEntry("Plains", 99)), List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            match.start();
            Set<Integer> kept = new HashSet<>();
            long until = System.currentTimeMillis() + 60000;
            int requests = 0;
            while (kept.size() < 4 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    boolean mulligan = decision.options().stream().anyMatch(o -> o.label().equalsIgnoreCase("Mulligan"));
                    if (mulligan) {
                        var view = match.view(seat);
                        var players = view.getAsJsonArray("players");
                        assertEquals(0, view.getAsJsonArray("stack").size());
                        assertEquals(0, view.getAsJsonArray("combat").size());
                        assertTrue(view.has("log"));
                        assertTrue(view.getAsJsonObject("stops").getAsJsonArray("own").contains(new com.google.gson.JsonPrimitive("MAIN1")));
                        assertTrue(view.getAsJsonObject("stops").getAsJsonArray("others").contains(new com.google.gson.JsonPrimitive("COMBAT_BEGIN")));
                        assertTrue(view.getAsJsonObject("stops").getAsJsonArray("others").contains(new com.google.gson.JsonPrimitive("MAIN1")));
                        for (int owner = 0; owner < 4; owner++) {
                            assertEquals(0, players.get(owner).getAsJsonObject().get("poison").getAsInt());
                            assertEquals(1, players.get(owner).getAsJsonObject().getAsJsonObject("Command").getAsJsonArray("cards").size(), "The command zone is public");
                            var hand = players.get(owner).getAsJsonObject().getAsJsonObject("Hand");
                            assertEquals(7, hand.get("count").getAsInt());
                            assertEquals(owner == seat ? 7 : 0, hand.getAsJsonArray("cards").size(), "No allied or opposing hand leakage");
                            assertEquals(40, players.get(owner).getAsJsonObject().get("life").getAsInt());
                        }
                        kept.add(seat);
                    }
                    String option = mulligan ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(option)));
                }
                Thread.sleep(10);
            }
            assertEquals(4, kept.size(), match.failure());
            boolean landPlayed = false;
            until = System.currentTimeMillis() + 15000;
            while (!landPlayed && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var players = match.view(seat).getAsJsonArray("players");
                    for (var player : players) if (player.getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards").size() > 0) landPlayed = true;
                    if (landPlayed) break;
                    String option = decision.options().stream().filter(o -> o.label().equals("Plains")).map(DecisionChannel.Option::id).findFirst()
                        .orElseGet(() -> decision.options().get(0).id());
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(option)));
                }
                Thread.sleep(10);
            }
            assertTrue(landPlayed, "A human decision must actually play a land in Forge: " + match.failure());
            boolean creatureResolved = false;
            until = System.currentTimeMillis() + 15000;
            while (!creatureResolved && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var players = match.view(seat).getAsJsonArray("players");
                    for (var player : players) for (var card : player.getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards")) {
                        if (card.getAsJsonObject().get("name").getAsString().equals("Isamaru, Hound of Konda")) creatureResolved = true;
                    }
                    if (creatureResolved) break;
                    String option = decision.options().stream().filter(o -> o.label().equals("Isamaru, Hound of Konda")).map(DecisionChannel.Option::id).findFirst()
                        .orElseGet(() -> decision.options().get(0).id());
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(option)));
                }
                Thread.sleep(10);
            }
            assertTrue(creatureResolved, "A human spell must pay costs and resolve in Forge: " + match.failure());
        }
    }
    /**
     * Auto-pass, as in MTG Arena: a seat with nothing it can play is not asked for priority. With Plains only and Isamaru
     * at sorcery speed, nobody can do anything on another seat's turn, so only the seat that turned auto-pass off is asked.
     * The hand stays offered whole, but Isamaru is marked unaffordable until a Plains is out.
     */
    @Test @Timeout(150) void autoPassSkipsPriorityWithNothingToPlay() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            for (int seat = 0; seat < 3; seat++) match.setAutoPass(seat, true);
            match.setAutoPass(3, false);
            match.start();
            int requests = 0;
            int[] offTurn = new int[4];
            boolean sawUnaffordable = false, sawAffordable = false;
            var turns = new LinkedHashSet<Integer>();
            long until = System.currentTimeMillis() + 135000;
            while (turns.size() < 6 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    var view = match.view(seat);
                    assertEquals(seat != 3, view.get("autoPass").getAsBoolean());
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    int active = view.has("activeSeat") ? view.get("activeSeat").getAsInt() : -1;
                    if (view.has("turn") && view.get("turn").getAsInt() > 0) turns.add(view.get("turn").getAsInt());
                    if (decision.prompt().startsWith("Priority:")) {
                        if (active != seat) offTurn[seat]++;
                        var battlefield = view.getAsJsonArray("players").get(seat).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards");
                        var isamaru = decision.options().stream().filter(o -> "Isamaru, Hound of Konda".equals(o.label())).findFirst();
                        var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                        if (active == seat && isamaru.isPresent()) {
                            if (battlefield.isEmpty()) { assertEquals(Boolean.FALSE, isamaru.get().playable(), "No Plains out: Isamaru cannot be paid"); sawUnaffordable = true; }
                            else if (Boolean.TRUE.equals(isamaru.get().playable())) { sawAffordable = true; choice = isamaru.get().id(); }
                        }
                        if (land.isPresent() && active == seat && String.valueOf(view.get("phase")).contains("MAIN")) {
                            assertEquals(Boolean.TRUE, land.get().playable(), "A land drop is always something to do");
                            choice = land.get().id();
                        }
                    }
                    else if (decision.prompt().contains("Pay Mana")) choice = decision.options().stream().filter(o -> o.id().startsWith("card:")).map(o -> o.id()).findFirst().orElse(choice);
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(turns.size() >= 6, "The game must reach a sixth turn: " + turns);
            assertTrue(sawUnaffordable, "Isamaru must be offered as unaffordable before the first Plains");
            assertTrue(sawAffordable, "Isamaru must be offered as affordable once a Plains is out");
            assertEquals(0, offTurn[0] + offTurn[1] + offTurn[2], "Auto-pass seats are never asked off turn: " + Arrays.toString(offTurn));
            assertTrue(offTurn[3] > 0, "The seat without auto-pass still stops on other turns: " + Arrays.toString(offTurn));
        }
    }
    @Test @Timeout(120) void aTableNobodyActsAtWarnsThenCloses() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        long limit = 20 * 60_000;
        try (var match = new MatchSession(plains(false))) {
            match.setInactiveLimit(limit);
            match.start();
            long now = System.currentTimeMillis();
            assertFalse(match.inactive(now), "Nobody has had time to act yet");
            assertFalse(match.view(0).has("inactive"), "No warning before the last two minutes");
            assertTrue(match.inactive(now + limit + 1000), "Twenty minutes without a person acting closes the table");
            // Watching does not count as acting; answering does.
            for (int seat = 0; seat < 4; seat++) match.seen(seat);
            assertTrue(match.inactive(now + limit + 1000));
            var lastAction = MatchSession.class.getDeclaredField("lastAction");
            lastAction.setAccessible(true);
            lastAction.setLong(match, System.currentTimeMillis() - limit + 90_000);
            var warning = match.view(0).getAsJsonObject("inactive");
            assertNotNull(warning, "The last two minutes are announced");
            long remaining = warning.get("remainingMs").getAsLong();
            assertTrue(remaining > 80_000 && remaining <= 90_000, "remainingMs " + remaining);
            match.acted();
            assertFalse(match.view(0).has("inactive"), "Any action starts the count again");
            assertFalse(match.inactive(System.currentTimeMillis() + limit - 1000));
        }
    }
    @Test @Timeout(120) void aSpectatorSeesOnlyWhatEveryPlayerCanSee() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        try (var match = new MatchSession(plains(false))) {
            match.start();
            int requests = 0;
            long until = System.currentTimeMillis() + 100000;
            boolean started = false;
            while (!started && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int seat = 0; seat < 4 && !started; seat++) {
                    var decision = match.channel(seat).pending();
                    if (decision == null) continue;
                    if (match.view(seat).has("turn") && match.view(seat).get("turn").getAsInt() >= 1) { started = true; break; }
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    match.channel(seat).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice)));
                }
                Thread.sleep(5);
            }
            assertTrue(started);
            var watched = match.view(MatchSession.SPECTATOR);
            var own = match.view(0);
            assertTrue(watched.get("decision").isJsonNull(), "A spectator has nothing to answer");
            for (String privateField : List.of("stops", "holds", "autoPass", "notices", "reveals", "passing", "held"))
                assertFalse(watched.has(privateField), "No seat's own " + privateField);
            var players = watched.getAsJsonArray("players");
            for (var element : players) {
                var player = element.getAsJsonObject();
                assertTrue(player.getAsJsonObject("Hand").get("count").getAsInt() > 0, "Hand sizes are public");
                assertEquals(0, player.getAsJsonObject("Hand").getAsJsonArray("cards").size(), "No hand is shown");
                assertEquals(0, player.getAsJsonObject("Library").getAsJsonArray("cards").size(), "No library card is shown");
            }
            assertTrue(own.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Hand").getAsJsonArray("cards").size() > 0, "The seat still sees its own hand");
            assertEquals(own.getAsJsonArray("players").get(1).getAsJsonObject().get("Battlefield").toString(),
                players.get(1).getAsJsonObject().get("Battlefield").toString(), "The battlefield is the same for everyone");
            assertThrows(IllegalArgumentException.class, () -> match.channel(MatchSession.SPECTATOR), "A spectator has no channel to answer on");
        }
    }
}
