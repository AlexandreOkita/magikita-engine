// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A face-down permanent is covered by the reminder card for its kind, for every player: Morph, A Mysterious Creature
 * (disguise and cloak) or Manifest. Morph and disguise are really cast, since the kind is read from the spell that was cast.
 */
class FaceDownCoverTest {
    @Test @Timeout(170) void eachKindOfFaceDownCardHasItsOwnCover() throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var deck = List.of(new MatchSession.CardEntry("Island", 59), new MatchSession.CardEntry("Fathom Seer", 20), new MatchSession.CardEntry("Bubble Smuggler", 20));
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        var incidents = new ArrayList<Incident>();
        var seen = new LinkedHashSet<String>();
        int requests = 0;
        Card morph = null, disguise = null, manifest = null, cloak = null, plain = null;
        boolean done = false;
        try (var match = new MatchSession(seats)) {
            match.onIncident(incidents::add);
            match.start();
            OwnMains.only(match, seats.size());
            long until = System.currentTimeMillis() + 150000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    var options = decision.options();
                    String choice = options.stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : options.get(0).id();
                    var view = match.view(0);
                    boolean priority = decision.prompt().startsWith("Priority:");
                    if (index == 0 && priority && String.valueOf(view.get("phase")).contains("MAIN") && match.game().getStack().isEmpty()) {
                        var game = match.game();
                        var me = game.getRegisteredPlayers().get(0);
                        if (morph == null) {
                            // The engine waits on this question, so the table can be arranged: six lands, a morph and a disguise card in hand.
                            for (int i = 0; i < 6; i++) game.getAction().moveToPlay(find(me, "Island"), null, null);
                            morph = game.getAction().moveToHand(find(me, "Fathom Seer"), null);
                            disguise = game.getAction().moveToHand(find(me, "Bubble Smuggler"), null);
                            manifest = down(match, me); manifest.setManifested(find(me, "Fathom Seer").getFirstSpellAbility());
                            cloak = down(match, me); cloak.setCloaked(find(me, "Fathom Seer").getFirstSpellAbility());
                            plain = down(match, me);
                        } else if (onTable(me, morph) && onTable(me, disguise)) { done = true; break; }
                        Card next = onTable(me, morph) ? disguise : morph;
                        String id = "card:" + next.getId();
                        choice = options.stream().map(DecisionChannel.Option::id).filter(id::equals).findFirst().orElse(choice);
                    } else if (index == 0 && !priority) {
                        // Which way to cast it: face down.
                        choice = options.stream().filter(o -> o.label().toLowerCase().contains("face down") || o.label().toLowerCase().contains("face-down")
                                || o.label().contains("Morph") || o.label().contains("Disguise")).map(DecisionChannel.Option::id).findFirst().orElse(choice);
                    }
                    if (index == 0) seen.add(decision.prompt() + " " + options.stream().limit(12).map(o -> o.id() + "=" + o.label()).toList() + " -> " + choice);
                    try { match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice))); }
                    catch (IllegalStateException withdrawn) { /* The question left while this test answered it: look again. */ }
                }
                Thread.sleep(5);
            }
            assertTrue(done, "Both cards were cast face down: " + seen);
            for (int viewer = 0; viewer < 2; viewer++) {
                assertEquals(MatchSession.MORPH_ART, art(match, viewer, morph));
                assertEquals(MatchSession.MYSTERY_ART, art(match, viewer, disguise));
                assertEquals(MatchSession.MANIFEST_ART, art(match, viewer, manifest));
                assertEquals(MatchSession.MYSTERY_ART, art(match, viewer, cloak));
                assertNull(art(match, viewer, plain), "Nothing says how it came to lie face down");
            }
            assertEquals("Fathom Seer", published(match, 0, morph).get("hiddenName").getAsString());
            assertFalse(published(match, 1, morph).has("hiddenName"), "An opponent is not told the card");
            assertTrue(incidents.isEmpty(), "Nothing went wrong: " + incidents);
        }
    }
    private static Card find(forge.game.player.Player player, String name) {
        return player.getCardsIn(ZoneType.Library).stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
    }
    private static Card down(MatchSession match, forge.game.player.Player player) {
        Card card = find(player, "Fathom Seer");
        card.turnFaceDown(true);
        return match.game().getAction().moveToPlay(card, null, null);
    }
    private static boolean onTable(forge.game.player.Player player, Card card) {
        return player.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getId() == card.getId());
    }
    private static JsonObject published(MatchSession match, int viewer, Card card) {
        for (var player : match.view(viewer).getAsJsonArray("players"))
            for (var c : player.getAsJsonObject().getAsJsonObject("Battlefield").getAsJsonArray("cards"))
                if (c.getAsJsonObject().get("id").getAsInt() == card.getId()) return c.getAsJsonObject();
        throw new AssertionError("Not on the table: " + card.getId());
    }
    private static String art(MatchSession match, int viewer, Card card) {
        JsonObject c = published(match, viewer, card);
        assertTrue(c.get("faceDown").getAsBoolean());
        assertEquals("Face-down card", c.get("name").getAsString());
        return c.has("art") ? c.get("art").getAsString() : null;
    }
}
