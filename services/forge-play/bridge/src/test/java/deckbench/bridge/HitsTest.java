// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Another player's spell striking your permanent: Seat0 Shocks Seat1's Llanowar Elves. The Elves die to state-based actions
 * after Shock resolves, and the table still knows it was Shock, whose it was, and tells Seat1.
 */
class HitsTest {
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        if (decision.options().stream().anyMatch(o -> o.id().equals("split")))
            return String.join(",", java.util.stream.Stream.concat(decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")), java.util.stream.Stream.of("split")).toList());
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    @Test void sentencesNameWhatHappenedAndHowMuch() {
        var elves = new Hits.Hit(1, 10, "Llanowar Elves", 1, "destroyed", "Grist, the Hunger Tide", 20, 0);
        assertEquals("destroyed your Llanowar Elves", Hits.sentence(List.of(elves), "your"));
        var wipe = new ArrayList<Hits.Hit>();
        for (String name : List.of("Llanowar Elves", "Sol Ring", "Soldier", "Soldier", "Elvish Mystic", "Forest"))
            wipe.add(new Hits.Hit(wipe.size(), wipe.size(), name, 1, "destroyed", "Austere Command", null, 0));
        wipe.add(new Hits.Hit(9, 9, "Arcane Signet", 1, "bounced", "Austere Command", null, 0));
        assertEquals("destroyed your Llanowar Elves, Sol Ring, 2 Soldier and 2 more, and returned your Arcane Signet to your hand", Hits.sentence(wipe, "your"));
        assertEquals("made Ana sacrifice Llanowar Elves", Hits.sentence(List.of(new Hits.Hit(1, 10, "Llanowar Elves", 1, "sacrificed", "Fleshbag Marauder", 3, 0)), "Ana's"));
    }
    @Test @Timeout(170) void shockKillingAnOpponentsElvesIsPointedAtAndTold() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var islands = List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Opt", 39));
        var mountains = List.of(new MatchSession.CardEntry("Mountain", 60), new MatchSession.CardEntry("Shock", 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, i == 0 ? mountains : islands, List.of("Isamaru, Hound of Konda")));
        var asked = new ArrayList<String>();
        int requests = 0, lastLandTurn = -1;
        boolean cast = false, done = false;
        Card elves = null;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + asked);
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = fallback(decision);
                    if (index == 0) {
                        var view = match.view(0);
                        boolean priority = decision.prompt().startsWith("Priority:");
                        if (cast) {
                            asked.add(decision.prompt().replace('\n', ' ') + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList());
                            var target = decision.options().stream().filter(o -> "Llanowar Elves".equals(o.label()) || "Llanowar Elves".equals(o.card())).findFirst();
                            if (target.isPresent()) choice = target.get().id();
                            if (priority && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        }
                        if (!cast && priority && String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Shock")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent()) {
                                // The engine waits on this question, so the table can be arranged: Seat1 gets the Elves.
                                var game = match.game();
                                var other = game.getRegisteredPlayers().get(1);
                                elves = forge.game.card.CardFactory.getCard(forge.model.FModel.getMagicDb().getCommonCards().getCard("Llanowar Elves"), other, game);
                                game.getAction().moveToPlay(elves, null, null);
                                cast = true; choice = spell.get().id();
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                    catch (IllegalArgumentException refused) { fail("Seat" + index + " could not answer " + decision.prompt() + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList() + " with " + choice + "; asked " + asked); }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "Shock resolved: " + asked);
            assertTrue(match.game().getRegisteredPlayers().get(1).getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Llanowar Elves")), "The Elves died: " + asked);
            match.capture();
            for (int seat : List.of(1, 2, MatchSession.SPECTATOR)) {
                var hits = match.view(seat).getAsJsonArray("hits");
                assertNotNull(hits, "Seat " + seat + " sees hits");
                assertEquals(1, hits.size(), "One hit: " + hits);
                var hit = hits.get(0).getAsJsonObject();
                assertEquals(elves.getId(), hit.get("card").getAsInt());
                assertEquals("Llanowar Elves", hit.get("name").getAsString());
                assertEquals(1, hit.get("seat").getAsInt());
                assertEquals("destroyed", hit.get("effect").getAsString());
                assertEquals("Shock", hit.get("source").getAsString());
                assertEquals(0, hit.get("sourceSeat").getAsInt());
            }
            var told = new ArrayList<String>();
            for (var notice : match.view(1).getAsJsonArray("notices")) told.add(notice.getAsJsonObject().get("text").getAsString());
            assertTrue(told.contains("Seat0's Shock destroyed your Llanowar Elves."), "Seat1 was told: " + told);
            for (int seat : List.of(0, 2, 3)) for (var notice : match.view(seat).getAsJsonArray("notices"))
                assertFalse(notice.getAsJsonObject().get("text").getAsString().contains("Llanowar"), "Only the Elves' controller is told");
            var log = new ArrayList<String>();
            for (var line : match.view(2).getAsJsonArray("log")) log.add(line.getAsString());
            assertTrue(log.contains("Seat0's Shock destroyed Seat1's Llanowar Elves."), "The log keeps it: " + log);
        }
    }
    @Test @Timeout(170) void aBouncedCommanderIsStruckBeforeItsOwnerSaysWhereItGoes() throws Exception { commander("Unsummon", "Island", "bounced", true, false); }
    @Test @Timeout(170) void aBotsBouncedCommanderIsStruckAsAnyOther() throws Exception { commander("Unsummon", "Island", "bounced", true, true); }
    @Test @Timeout(170) void anExiledCommanderIsNowhereUntilItsOwnerSaysWhereItGoes() throws Exception { commander("Swords to Plowshares", "Plains", "exiled", false, false); }

    /** Seat0's spell strikes Seat1's commander: while Seat1 is asked about the command zone every seat sees the hit marked as being decided. */
    private static void commander(String spellName, String landName, String effect, boolean toCommand, boolean bot) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var other = List.of(new MatchSession.CardEntry("Mountain", 99));
        var own = List.of(new MatchSession.CardEntry(landName, 60), new MatchSession.CardEntry(spellName, 39));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, bot && i == 1, i == 0 ? own : other, List.of("Isamaru, Hound of Konda")));
        int requests = 0, lastLandTurn = -1;
        boolean cast = false, asked = false, done = false;
        Card leader = null;
        var prompts = new ArrayList<String>();
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure() + " " + prompts);
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = fallback(decision), prompt = decision.prompt();
                    boolean priority = prompt.startsWith("Priority:");
                    if (cast) prompts.add(index + ": " + prompt.replace('\n', ' '));
                    if (index == 1 && cast && prompt.contains("command zone")) {
                        asked = true;
                        match.capture();
                        for (int seat : List.of(0, 1, 2, MatchSession.SPECTATOR)) {
                            var hits = match.view(seat).getAsJsonArray("hits");
                            assertEquals(1, hits.size(), "One hit for seat " + seat + ": " + hits);
                            var hit = hits.get(0).getAsJsonObject();
                            assertEquals(leader.getId(), hit.get("card").getAsInt());
                            assertEquals(effect, hit.get("effect").getAsString());
                            assertTrue(hit.has("asking") && hit.get("asking").getAsBoolean(), "Being decided: " + hit);
                        }
                        choice = toCommand ? "ok" : "cancel";
                    }
                    if (index == 0) {
                        var view = match.view(0);
                        if (cast && (asked || bot) && priority && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        if (cast && !priority) {
                            int id = leader.getId();
                            var target = decision.options().stream().filter(o -> o.id().equals("card:" + id)).findFirst();
                            if (target.isPresent()) choice = target.get().id();
                        }
                        if (!cast && priority && String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals(spellName)).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (spell.isPresent()) {
                                var game = match.game();
                                leader = game.getAction().moveToPlay(game.getRegisteredPlayers().get(1).getCardsIn(ZoneType.Command).stream().filter(Card::isCommander).findFirst().orElseThrow(), null, null);
                                cast = true; choice = spell.get().id();
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(",")))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertTrue(done, spellName + " resolved: " + prompts);
            int id = leader.getId();
            if (!bot) assertTrue(match.game().getRegisteredPlayers().get(1).getCardsIn(toCommand ? ZoneType.Command : ZoneType.Exile).stream().anyMatch(c -> c.getId() == id), "It went where Seat1 said: " + prompts);
            match.capture();
            var hits = match.view(2).getAsJsonArray("hits");
            assertEquals(1, hits.size(), "Still one hit: " + hits);
            assertEquals(effect, hits.get(0).getAsJsonObject().get("effect").getAsString());
            assertFalse(hits.get(0).getAsJsonObject().has("asking"), "Decided: " + hits);
            if (bot) return;
            var told = new ArrayList<String>();
            for (var notice : match.view(1).getAsJsonArray("notices")) told.add(notice.getAsJsonObject().get("text").getAsString());
            String line = toCommand ? "sent your Isamaru, Hound of Konda to your command zone." : "exiled your Isamaru, Hound of Konda.";
            assertTrue(told.contains("Seat0's " + spellName + " " + line), "Seat1 was told: " + told);
        }
    }
}
