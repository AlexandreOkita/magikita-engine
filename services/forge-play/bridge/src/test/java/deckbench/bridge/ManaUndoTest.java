// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Mana made at priority can be taken back with Undo: from a land, and just the same from a creature or an artifact that
 * makes mana. The source untaps and its mana leaves the pool. Before any mana is made, no Undo is offered. Arcane Signet names the color it made to the other players,
 * which Forge took for hidden information coming out, so its mana could not be undone.
 */
class ManaUndoTest {
    private static JsonObject card(JsonObject view, String name) {
        for (var c : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards")) {
            var o = c.getAsJsonObject();
            if (o.get("name").getAsString().equals(name) && !o.get("tapped").getAsBoolean() && !o.has("sick")) return o;
        }
        return null;
    }
    private static boolean onField(JsonObject view, String name) {
        for (var c : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
            if (c.getAsJsonObject().get("name").getAsString().equals(name)) return true;
        return false;
    }
    @Test @Timeout(230) void manaFromALandACreatureAndAnArtifactCanBeUndone() throws Exception {
        undoes("Forest", "Marwyn, the Nurturer", List.of("Llanowar Elves", "Sol Ring"));
    }
    @Test @Timeout(230) void manaFromARockThatNamesItsColorCanBeUndone() throws Exception {
        undoes("Plains", "Giada, Font of Hope", List.of("Arcane Signet", "Mind Stone", "Marble Diamond"));
    }
    @Test @Timeout(230) void manaCanBeUndoneInADuelAgainstABot() throws Exception {
        undoes("Forest", "Marwyn, the Nurturer", List.of("Llanowar Elves", "Sol Ring"), 2);
    }
    /** A spell started with the mana and then cancelled leaves that mana as it was: one Undo still untaps the land. */
    @Test @Timeout(230) void aCancelledCastKeepsTheManaUndoable() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Forest", 50), new MatchSession.CardEntry("Grizzly Bears", 49));
        var seats = List.of(new MatchSession.Seat("Seat0", false, deck, List.of("Marwyn, the Nurturer")), new MatchSession.Seat("Seat1", true, deck, List.of("Marwyn, the Nurturer")));
        int requests = 0, state = 0, forest = -1, lastLandTurn = -1;
        var seen = new ArrayList<String>();
        boolean untapped = false;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 220000;
            while (state < 5 && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                var decision = match.channel(0).pending();
                if (decision == null) { Thread.sleep(5); continue; }
                String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                var view = match.view(0);
                boolean priority = decision.prompt().startsWith("Priority:");
                var cancel = decision.options().stream().filter(o -> o.id().equals("cancel")).findFirst();
                var bears = decision.options().stream().filter(o -> o.label().equals("Grizzly Bears") && "cast spell".equals(o.hint())).findFirst();
                if (decision.prompt().contains("Pay Mana Cost") && state != 2) choice = "cancel";
                if (state == 0 && priority && view.get("activeSeat").getAsInt() == 0 && String.valueOf(view.get("phase")).contains("MAIN")) {
                    int turn = view.get("turn").getAsInt();
                    var play = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                    var land = card(view, "Forest");
                    boolean twoLands = view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards").size() >= 2;
                    if (play.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = play.get().id(); }
                    else if (twoLands && land != null && bears.isPresent()) { forest = land.get("id").getAsInt(); choice = "card:" + forest; state = 1; }
                } else if (state == 1 && priority) {
                    seen.add("after tap: " + cancel.map(DecisionChannel.Option::label).orElse("none"));
                    assertTrue(bears.isPresent(), "Grizzly Bears can be cast");
                    choice = bears.get().id(); state = 2;
                } else if (state == 2 && decision.prompt().contains("Pay Mana Cost")) {
                    seen.add("paying: " + decision.prompt().replace("\n", " "));
                    choice = "cancel"; state = 3;
                } else if (state == 3 && priority) {
                    seen.add("after cancel: " + cancel.map(DecisionChannel.Option::label).orElse("none"));
                    if (cancel.isEmpty() || !cancel.get().label().startsWith("Undo")) break;
                    choice = "cancel"; state = 4;
                } else if (state == 4 && priority) {
                    for (var c : view.getAsJsonArray("players").get(0).getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
                        if (c.getAsJsonObject().get("id").getAsInt() == forest) untapped = !c.getAsJsonObject().get("tapped").getAsBoolean();
                    seen.add("after undo: forest " + (untapped ? "untapped" : "tapped") + ", " + cancel.map(DecisionChannel.Option::label).orElse("none"));
                    state = 5; break;
                }
                try { match.channel(0).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertEquals(5, state, "Reached the undo after the cancelled cast: " + seen);
            assertTrue(untapped, "One Undo untaps the Forest: " + seen);
        }
    }
    private static void undoes(String land, String commander, List<String> sources) throws Exception { undoes(land, commander, sources, 4); }
    /** Plays the sources out, then taps the land and each source at priority in turn and takes the mana back with Undo. */
    private static void undoes(String land, String commander, List<String> sources, int players) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = new ArrayList<MatchSession.CardEntry>(List.of(new MatchSession.CardEntry(land, 39)));
        for (String source : sources) deck.add(new MatchSession.CardEntry(source, 60 / sources.size()));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < players; i++) seats.add(new MatchSession.Seat("Seat" + i, players == 2 && i == 1, deck, List.of(commander)));
        // For each source: the Undo label offered right after tapping it, and whether undoing untapped it.
        var offered = new LinkedHashMap<String, String>();
        var untapped = new LinkedHashMap<String, Boolean>();
        var order = new ArrayList<String>(List.of(land)); order.addAll(sources);
        int requests = 0, lastLandTurn = -1, step = 0;
        var asked = new ArrayList<String>();
        String tapping = null; boolean undoing = false;
        try (var match = new MatchSession(seats)) {
            match.start();
            OwnMains.only(match, seats.size());
            match.setAutoPass(0, true);
            long until = System.currentTimeMillis() + 220000;
            while (step < order.size() && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < players; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    if (index == 0 && decision.prompt().contains("Pay Mana Cost") && decision.options().stream().noneMatch(o -> o.id().equals("ok"))) choice = "cancel";
                    if (index == 0 && tapping != null && !decision.prompt().startsWith("Priority:")) asked.add(tapping + ": " + decision.prompt().replace("\n", " ") + " " + decision.options().stream().map(o -> o.id() + "=" + o.label()).toList());
                    if (index == 0 && decision.prompt().startsWith("Priority:")) {
                        var view = match.view(0);
                        var cancel = decision.options().stream().filter(o -> o.id().equals("cancel")).findFirst();
                        if (undoing) {
                            untapped.put(tapping, card(view, tapping) != null);
                            undoing = false; tapping = null; step++;
                        } else if (tapping != null) {
                            if (cancel.isPresent() && cancel.get().label().startsWith("Undo")) { offered.put(tapping, cancel.get().label()); undoing = true; choice = "cancel"; }
                            else { offered.put(tapping, cancel.map(DecisionChannel.Option::label).orElse("none") + " (" + match.game().getUndoManager().whyNot() + ")"); tapping = null; step++; }
                        } else if (String.valueOf(view.get("phase")).contains("MAIN")) {
                            int turn = view.get("turn").getAsInt();
                            var play = decision.options().stream().filter(o -> "play land".equals(o.hint())).findFirst();
                            boolean ready = order.stream().allMatch(name -> card(view, name) != null);
                            var sourceCard = card(view, order.get(step));
                            var tap = sourceCard == null ? Optional.<DecisionChannel.Option>empty() : decision.options().stream().filter(o -> o.id().equals("card:" + sourceCard.get("id").getAsInt())).findFirst();
                            if (ready && tap.isPresent()) {
                                // Forge's Undo would step back over anything; before any mana is made, there is none to offer.
                                assertFalse(cancel.isPresent() && cancel.get().label().startsWith("Undo"), "No Undo before mana is made, at " + order.get(step));
                                tapping = order.get(step); choice = tap.get().id();
                            }
                            else if (play.isPresent() && lastLandTurn != turn) { lastLandTurn = turn; choice = play.get().id(); }
                            else {
                                var spell = decision.options().stream().filter(o -> card(view, land) != null && "cast spell".equals(o.hint()) && !onField(view, o.label()) && sources.contains(o.label())).findFirst();
                                if (spell.isPresent()) choice = spell.get().id();
                            }
                        }
                    }
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertEquals(order.size(), step, "Every source was tapped: offered " + offered + ", untapped " + untapped);
            for (String source : order) {
                assertTrue(offered.get(source).startsWith("Undo"), source + " offers Undo: " + offered + " " + asked);
                assertEquals(Boolean.TRUE, untapped.get(source), source + " untaps on Undo: " + untapped + " " + asked);
            }
        }
    }
}
