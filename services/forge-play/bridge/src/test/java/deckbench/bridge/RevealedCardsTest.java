// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Cards shown to some seats and not others: piles, revealed hands, and spells cast from exile. */
class RevealedCardsTest {
    /** What a seat the test does not steer answers: OK when offered, otherwise as many of the first options as the question needs. */
    private static String fallback(DecisionChannel.Decision decision) {
        if (decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
        // An arrangement (scry, surveil) answers every card, then the split marker: everything stays on top.
        if (decision.options().stream().anyMatch(o -> o.id().equals("split")))
            return String.join(",", java.util.stream.Stream.concat(decision.options().stream().map(DecisionChannel.Option::id).filter(id -> !id.equals("split")), java.util.stream.Stream.of("split")).toList());
        return String.join(",", decision.options().stream().limit(Math.max(1, decision.min())).map(DecisionChannel.Option::id).toList());
    }
    @Test @Timeout(170) void eachSeatSeesWhatItMayAndTheCasterCanCastFromThePile() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 50), new MatchSession.CardEntry("Abstract Performance", 25), new MatchSession.CardEntry("Opt", 24));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var log = new ArrayList<String>();
        List<DecisionChannel.Option> piles = null, playable = null;
        boolean cast = false, done = false;
        int lastLandTurn = -1, requests = 0;
        // The unchosen pile must contain a spell. Four Islands would skip the casting prompt.
        var random = forge.util.MyRandom.getRandom();
        try (var match = new MatchSession(seats, MatchSession.Clock.TABLE, false, 1L)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    boolean priority = decision.prompt().startsWith("Priority:");
                    String choice = fallback(decision);
                    if (cast && !priority && !decision.prompt().contains("Pay Mana"))
                        log.add("seat " + index + ": " + decision.prompt().replace('\n', ' ') + " " + decision.min() + "-" + decision.max() + " " + decision.options().stream().map(o -> o.id() + "=" + o.label() + (o.card() == null ? "" : "[" + o.card() + "]")).toList());
                    if (cast && decision.prompt().equals("Choose a pile")) { assertNotEquals(0, index, "An opponent chooses"); piles = decision.options(); }
                    if (cast && index == 0 && decision.prompt().contains("Select a card to play")) playable = decision.options();
                    // With a single spell in the other pile, Forge asks yes or no for it by name instead of listing it.
                    if (cast && index == 0 && playable == null && decision.prompt().matches("(?s).*Do you want to play [^?]+\\?.*")) playable = decision.options();
                    if (index == 0) {
                        var view = match.view(0);
                        boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN");
                        if (cast && priority && view.getAsJsonArray("stack").isEmpty()) { done = true; break; }
                        if (!cast && priority && main) {
                            int turn = view.get("turn").getAsInt(), untapped = 0;
                            for (var card : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
                                if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
                            var land = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            var spell = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Abstract Performance")).findFirst();
                            if (land.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = land.get().id(); }
                            else if (untapped >= 6 && spell.isPresent()) { cast = true; choice = spell.get().id(); }
                        }
                    }
                    match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(","))));
                }
                Thread.sleep(5);
            }
            log.forEach(System.out::println);
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The scenario did not finish in time: " + log);
            assertNotNull(piles, "The opponent was asked to choose a pile: " + log);
            assertEquals(2, piles.size(), "One answer per pile: " + piles);
            assertEquals("Pile 1: 4 face-down cards", piles.get(0).label(), "The face-down pile stays hidden from the opponent");
            assertTrue(piles.get(1).label().startsWith("Pile 2: ") && !piles.get(1).label().contains("face-down"), "The face-up pile names its cards: " + piles);
            assertNotNull(playable, "The caster chooses a spell to cast: " + log);
            assertTrue(playable.stream().filter(o -> o.id().startsWith("card:")).allMatch(o -> o.card() != null && !o.card().equals("Face-down card")), "The caster sees the cards they may cast: " + playable);
        } finally {
            forge.util.MyRandom.setRandom(random);
        }
    }
    /** Port Town reveals an Island from its controller's hand: the other seats are told, never asked to confirm. */
    @Test @Timeout(170) void aRevealedHandCardIsNewsForTheOthers() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Port Town", 40), new MatchSession.CardEntry("Island", 59));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var asked = new ArrayList<String>();
        var opening = new HashSet<String>();
        var kinds = new HashSet<String>();
        boolean played = false, done = false;
        int requests = 0;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 160000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    boolean priority = decision.prompt().startsWith("Priority:");
                    String choice = fallback(decision);
                    if (index != 0 && !priority && decision.options().stream().anyMatch(o -> o.label().equals("End Turn"))) asked.add(index + ": " + decision.prompt());
                    if (index == 0) {
                        var view = match.view(0);
                        boolean main = view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN");
                        if (!played && priority && main) {
                            var town = decision.options().stream().filter(o -> "play land".equals(o.hint()) && o.label().equals("Port Town")).findFirst();
                            if (town.isPresent()) { played = true; choice = town.get().id(); }
                        } else if (played && !priority) {
                            // Reveal an Island rather than letting it enter tapped.
                            var island = decision.options().stream().filter(o -> o.id().startsWith("card:")).findFirst();
                            if (decision.options().stream().anyMatch(o -> o.id().equals("yes"))) choice = "yes";
                            else if (island.isPresent()) choice = island.get().id();
                        }
                    }
                    match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(","))));
                }
                // Before the first turn the table shows who is deciding and who kept.
                // The view retains only the latest 40 sounds. An opening shuffle
                // can expire before the first land reveal. Check IDs within each
                // snapshot, since successive snapshots intentionally overlap.
                var observer = match.view(1);
                var sounds = observer.getAsJsonArray("sounds");
                if (sounds != null) {
                    var ids = new HashSet<Integer>();
                    for (var sound : sounds) {
                        kinds.add(sound.getAsJsonObject().get("kind").getAsString());
                        assertTrue(ids.add(sound.getAsJsonObject().get("id").getAsInt()));
                    }
                }
                var hands = observer.getAsJsonArray("mulligan");
                if (hands != null) for (var hand : hands) opening.add(hand.getAsJsonObject().get("state").getAsString());
                if (played) for (int other = 1; other < 4 && !done; other++) {
                    var reveals = match.view(other).getAsJsonArray("reveals");
                    if (reveals != null) for (var reveal : reveals) for (var card : reveal.getAsJsonObject().getAsJsonArray("cards"))
                        if (card.getAsJsonObject().get("name").getAsString().equals("Island")) done = true;
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The other seats did not hear about the revealed Island; asked: " + asked);
            assertEquals(List.of(), asked, "Nobody is asked to confirm a revealed hand");
            assertTrue(kinds.containsAll(List.of("shuffle", "draw", "turn")), "Sounds: " + kinds);
            assertTrue(opening.contains("kept"), "Opening hands were shown: " + opening);
            assertNull(match.view(1).get("mulligan"), "The opening hands leave once the first turn begins");
        }
    }
}
