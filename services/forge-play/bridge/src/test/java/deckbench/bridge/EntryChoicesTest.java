// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Cards whose choices stopped the engine: each must reach the player and resolve. */
class EntryChoicesTest {
    private interface Player { String choose(DecisionChannel.Decision decision, JsonObject view, boolean main); }
    private boolean done;
    private MatchSession current;
    private static Optional<DecisionChannel.Option> hinted(DecisionChannel.Decision decision, String hint) { return decision.options().stream().filter(o -> hint.equals(o.hint())).findFirst(); }
    private static boolean priority(DecisionChannel.Decision decision) { return decision.prompt().startsWith("Priority:"); }
    private static JsonObject seat(JsonObject view, int index) { return view.getAsJsonArray("players").get(index).getAsJsonObject(); }
    private static JsonObject onBattlefield(JsonObject view, String name) {
        for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().get("name").getAsString().equals(name)) return card.getAsJsonObject();
        return null;
    }
    private static String payWithFirstCard(DecisionChannel.Decision decision) { return decision.options().stream().filter(o -> o.id().startsWith("card:")).map(DecisionChannel.Option::id).findFirst().orElse(null); }
    /** Seat 0 follows the test; everyone else passes or takes the first option. */
    private void play(List<MatchSession.CardEntry> deck, Player player) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) seats.add(new MatchSession.Seat("Seat" + i, false, deck, List.of("Isamaru, Hound of Konda")));
        try (var match = new MatchSession(seats)) {
            current = match;
            match.start();
            OwnMains.only(match, seats.size());
            int requests = 0;
            long until = System.currentTimeMillis() + 110000;
            while (!done && System.currentTimeMillis() < until) {
                assertNotEquals("failed", match.status(), match.failure());
                for (int index = 0; index < 4 && !done; index++) {
                    var decision = match.channel(index).pending();
                    if (decision == null) continue;
                    String choice = decision.options().stream().anyMatch(o -> o.id().equals("ok")) ? "ok" : decision.options().get(0).id();
                    // An order is answered whole: every item as offered, then the marker.
                    if (decision.options().stream().anyMatch(o -> o.id().equals("order"))) choice = String.join(",", decision.options().stream().map(DecisionChannel.Option::id).toList());
                    if (index == 0) {
                        var view = match.view(0);
                        String chosen = player.choose(decision, view, view.has("phase") && String.valueOf(view.get("phase")).contains("MAIN"));
                        if (done) break;
                        if (chosen != null) choice = chosen;
                    }
                    // Several choices, in order, arrive comma-separated.
                    match.channel(index).submit(new DecisionChannel.Reply(decision.id(), decision.version(), "test_request_" + String.format("%08d", requests++), List.of(choice.split(","))));
                }
                Thread.sleep(5);
            }
            assertNotEquals("failed", match.status(), match.failure());
            assertTrue(done, "The scenario did not finish in time");
        }
    }
    /** Two replacement effects apply as it enters, so its controller orders them; then it asks for the color. */
    @Test @Timeout(150) void bigAppleOrdersItsEntryAndAsksForAColor() throws Exception {
        var seen = new ArrayList<String>();
        boolean[] played = {false};
        play(List.of(new MatchSession.CardEntry("Big Apple, 3 a.m.", 99)), (decision, view, main) -> {
            if (!played[0]) {
                var land = hinted(decision, "play land");
                if (priority(decision) && main && land.isPresent()) { played[0] = true; return land.get().id(); }
                return null;
            }
            seen.add(decision.prompt() + " " + decision.options().stream().map(DecisionChannel.Option::label).toList());
            if (priority(decision)) {
                var land = onBattlefield(view, "Big Apple, 3 a.m.");
                assertNotNull(land, "It must reach the battlefield: " + seen);
                assertTrue(land.get("tapped").getAsBoolean(), "It enters tapped");
                assertTrue(land.has("chosenColors") && land.getAsJsonArray("chosenColors").size() == 1, "The table must see the color it chose: " + land);
                done = true;
            }
            return null;
        });
        assertTrue(seen.stream().anyMatch(s -> s.contains("replacement effects") && s.contains("Apply first") && s.contains("tapped") && s.contains("choose a color")), "Ordering must be asked: " + seen);
        assertTrue(seen.stream().anyMatch(s -> s.toLowerCase().contains("white") && s.toLowerCase().contains("green")), "The color must be asked: " + seen);
    }
    /** The creature type it chose as it entered is public, so the table must see it. */
    @Test @Timeout(150) void cavernOfSoulsShowsTheTypeItChose() throws Exception {
        boolean[] played = {false};
        play(List.of(new MatchSession.CardEntry("Cavern of Souls", 99)), (decision, view, main) -> {
            if (!played[0]) {
                var land = hinted(decision, "play land");
                if (priority(decision) && main && land.isPresent()) { played[0] = true; return land.get().id(); }
                return null;
            }
            if (priority(decision)) {
                var land = onBattlefield(view, "Cavern of Souls");
                assertNotNull(land, "It must reach the battlefield");
                assertTrue(land.has("chose") && land.getAsJsonObject("chose").getAsJsonArray("types").size() == 1, "The table must see the type it chose: " + land);
                done = true;
            }
            return null;
        });
    }
    /** Its trigger can only target a player, so the prompt has no card to offer. */
    @Test @Timeout(150) void bojukaBogTargetsAPlayer() throws Exception {
        boolean[] played = {false}, targeted = {false};
        play(List.of(new MatchSession.CardEntry("Bojuka Bog", 99)), (decision, view, main) -> {
            if (!played[0]) {
                var land = hinted(decision, "play land");
                if (priority(decision) && main && land.isPresent()) { played[0] = true; return land.get().id(); }
                return null;
            }
            var target = hinted(decision, "Target this player");
            if (target.isPresent()) {
                assertEquals(4, decision.options().stream().filter(o -> o.id().startsWith("player:")).count(), "Any player can be targeted");
                targeted[0] = true;
                return target.get().id();
            }
            if (targeted[0] && priority(decision)) done = true;
            return null;
        });
        assertTrue(targeted[0]);
    }
    /** A spell that can hit cards or players must be able to hit a player. */
    /** Kicker is an optional cost Forge asks for as the spell is cast; Rite of Replication was skipped for want of it (incident #3). */
    @Test @Timeout(150) void kickerIsOfferedAndPaid() throws Exception {
        boolean[] cast = {false}, offered = {false}, aimed = {false};
        int[] life = {0}, lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Mountain", 60), new MatchSession.CardEntry("Burst Lightning", 39)), (decision, view, main) -> {
            if (decision.prompt().contains("optional costs")) {
                var kicker = decision.options().stream().filter(o -> o.label().startsWith("Kicker")).findFirst();
                assertTrue(kicker.isPresent(), "The kicker is offered: " + decision.options());
                assertTrue(decision.prompt().contains("Burst Lightning"), decision.prompt());
                assertEquals(0, decision.min(), "Paying none is an answer");
                offered[0] = true;
                return kicker.get().id();
            }
            if (hinted(decision, "Target this player").isPresent() && !aimed[0]) {
                aimed[0] = true;
                life[0] = seat(view, 1).get("life").getAsInt();
                return decision.options().stream().filter(o -> o.label().equals("Seat1")).findFirst().orElseThrow().id();
            }
            if (aimed[0] && seat(view, 1).get("life").getAsInt() == life[0] - 4) { done = true; return null; }
            if (decision.prompt().contains("Pay Mana")) return "ok";
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), lands = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land")) lands++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals("Burst Lightning"));
            // Kicked, Burst Lightning costs {4}{R}: wait for five lands.
            if (lands >= 5 && spell.isPresent() && !cast[0]) { cast[0] = true; return spell.get().id(); }
            return null;
        });
        assertTrue(offered[0], "The optional cost was asked");
    }
    /** Gift is an optional cost too: Scrapshooter offers it, and the game goes on once it is promised. */
    @Test @Timeout(150) void scrapshooterOffersItsGift() throws Exception {
        boolean[] cast = {false}, offered = {false};
        int[] lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Forest", 60), new MatchSession.CardEntry("Scrapshooter", 39)), (decision, view, main) -> {
            if (decision.prompt().contains("optional costs")) {
                var gift = decision.options().stream().filter(o -> o.label().contains("Gift")).findFirst();
                assertTrue(gift.isPresent(), "The gift is offered: " + decision.options());
                offered[0] = true;
                return gift.get().id();
            }
            if (offered[0] && priority(decision) && onBattlefield(view, "Scrapshooter") != null) { done = true; return null; }
            if (decision.prompt().contains("Pay Mana")) return "ok";
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), lands = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land")) lands++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals("Scrapshooter"));
            if (lands >= 3 && spell.isPresent() && !cast[0]) { cast[0] = true; return spell.get().id(); }
            return null;
        });
        assertTrue(offered[0], "The gift was asked");
    }
    @Test @Timeout(150) void anyTargetReachesAPlayersFace() throws Exception {
        boolean[] cast = {false}, aimed = {false}, landed = {false};
        int[] life = {0};
        play(List.of(new MatchSession.CardEntry("Mountain", 60), new MatchSession.CardEntry("Lightning Bolt", 39)), (decision, view, main) -> {
            if (hinted(decision, "Target this player").isPresent() && !aimed[0]) {
                aimed[0] = true;
                life[0] = seat(view, 1).get("life").getAsInt();
                return decision.options().stream().filter(o -> o.label().equals("Seat1")).findFirst().orElseThrow().id();
            }
            if (aimed[0] && seat(view, 1).get("life").getAsInt() == life[0] - 3) { done = true; return null; }
            if (decision.prompt().contains("Pay Mana")) return payWithFirstCard(decision);
            if (!priority(decision) || !main) return null;
            var land = hinted(decision, "play land");
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals("Lightning Bolt"));
            if (landed[0] && spell.isPresent() && !cast[0]) { cast[0] = true; return spell.get().id(); }
            if (land.isPresent() && !landed[0]) { landed[0] = true; return land.get().id(); }
            return null;
        });
    }
    /** Simultaneous triggers: two Provisioners see the same land enter. Oran-Rief is the land a player reported. */
    @Test @Timeout(150) void oranRiefWithTwoLandfallTriggersAsksForTheirOrder() throws Exception {
        boolean[] asked = {false};
        int[] lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Oran-Rief, the Vastwood", 66), new MatchSession.CardEntry("Tireless Provisioner", 33)), (decision, view, main) -> {
            if (decision.prompt().contains("simultaneous abilities")) {
                // One answer with both triggers, like scry: every item in its new order, then the "order" marker.
                var items = decision.options().stream().filter(o -> !o.id().equals("order")).map(DecisionChannel.Option::id).toList();
                // Treasure from earlier triggers can put a third Provisioner out first: every one on the battlefield triggers.
                int provisioners = 0;
                for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().get("name").getAsString().equals("Tireless Provisioner")) provisioners++;
                assertTrue(items.size() >= 2, "Both triggers in one question: " + decision.options());
                assertEquals(provisioners, items.size(), "Every Provisioner's trigger in one question: " + decision.options());
                assertEquals("Resolve first", decision.options().stream().filter(o -> o.id().equals("order")).findFirst().orElseThrow().label());
                assertEquals(items.size() + 1, decision.min()); assertEquals(items.size() + 1, decision.max());
                assertTrue(decision.options().stream().filter(o -> !o.id().equals("order")).allMatch(o -> "Tireless Provisioner".equals(o.card())), "Each shows its card");
                asked[0] = true;
                var reordered = new ArrayList<>(items);
                Collections.reverse(reordered);
                return String.join(",", reordered) + ",order";
            }
            if (asked[0] && priority(decision)) { for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().get("name").getAsString().matches(".*(Food|Treasure).*")) done = true; if (done) return null; }
            if (decision.prompt().contains("Pay Mana")) return payWithFirstCard(decision);
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            return untapped < 3 ? null : hinted(decision, "cast spell").filter(o -> o.label().equals("Tireless Provisioner")).map(DecisionChannel.Option::id).orElse(null);
        });
        assertTrue(asked[0]);
    }
    /** A counterspell targets a spell on the stack, which Forge offers as a stack item, not a card. */
    @Test @Timeout(150) void counterspellTargetsASpellOnTheStack() throws Exception {
        boolean[] divination = {false}, offer = {false}, targeted = {false}, pointed = {false};
        int[] lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Divination", 20), new MatchSession.CardEntry("An Offer You Can't Refuse", 19)), (decision, view, main) -> {
            if (decision.prompt().contains("Pay Mana")) return "ok";
            if (offer[0] && !targeted[0]) {
                var spell = decision.options().stream().filter(o -> o.label().contains("Divination")).findFirst();
                if (spell.isPresent()) { targeted[0] = true; return spell.get().id(); }
            }
            if (targeted[0] && priority(decision)) {
                for (var item : view.getAsJsonArray("stack")) if (item.getAsJsonObject().has("targets") && item.getAsJsonObject().get("targets").toString().contains("Divination")) pointed[0] = true;
                long treasures = 0;
                for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().get("name").getAsString().contains("Treasure")) treasures++;
                if (treasures == 2) done = true;
                return null;
            }
            if (!priority(decision) || !main) return null;
            var cast = hinted(decision, "cast spell");
            if (divination[0] && !offer[0] && !decision.prompt().contains("Stack: Empty")) {
                var counter = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("An Offer You Can't Refuse")).findFirst();
                if (counter.isPresent()) { offer[0] = true; return counter.get().id(); }
            }
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            boolean holdsOffer = decision.options().stream().anyMatch(o -> o.label().equals("An Offer You Can't Refuse"));
            var div = decision.options().stream().filter(o -> "cast spell".equals(o.hint()) && o.label().equals("Divination")).findFirst();
            if (!divination[0] && untapped >= 4 && holdsOffer && div.isPresent() && cast.isPresent()) { divination[0] = true; return div.get().id(); }
            return null;
        });
        assertTrue(targeted[0]);
        assertTrue(pointed[0], "The counterspell on the stack names the spell it targets");
    }
    /** Mana tapped ahead of time floats in the pool; paying offers each color in it, and choosing one spends it. */
    @Test @Timeout(150) void floatingManaPaysFromThePool() throws Exception { payFromPool("Mountain", "Gray Ogre", "R", 3); }
    /** Colorless mana floats under its own mana type, which the pool must still report and spend. */
    @Test @Timeout(150) void floatingColorlessManaPaysFromThePool() throws Exception { payFromPool("Wastes", "Bronze Sable", "C", 2); }
    private void payFromPool(String landName, String creature, String symbol, int cost) throws Exception {
        boolean[] cast = {false};
        int[] lastLandTurn = {-1}, spent = {0};
        play(List.of(new MatchSession.CardEntry(landName, 60), new MatchSession.CardEntry(creature, 39)), (decision, view, main) -> {
            if (decision.prompt().contains("Pay Mana")) {
                var pool = decision.options().stream().filter(o -> o.id().equals("mana:" + symbol)).findFirst();
                assertTrue(pool.isPresent(), "The pool must be offered: " + decision.options());
                spent[0]++;
                return pool.get().id();
            }
            if (cast[0]) {
                if (priority(decision) && onBattlefield(view, creature) != null) done = true;
                return null;
            }
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            var mana = seat(view, 0).getAsJsonObject("mana");
            int floating = mana.has(symbol) ? mana.get(symbol).getAsInt() : 0;
            if (floating + untapped < cost) return null;
            if (untapped > 0 && floating < cost) {
                for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) {
                    var c = card.getAsJsonObject();
                    if (c.has("land") && !c.get("tapped").getAsBoolean()) {
                        String id = "card:" + c.get("id").getAsInt();
                        if (decision.options().stream().anyMatch(o -> o.id().equals(id))) return id;
                    }
                }
            }
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals(creature));
            if (floating >= cost && spell.isPresent()) { cast[0] = true; return spell.get().id(); }
            return null;
        });
        assertTrue(spent[0] >= 1 && spent[0] <= cost, "Each pool answer pays one mana: " + spent[0]);
    }
    /** Graft: the land enters tapped with a counter (two replacements), then offers to move it when a creature enters. */
    @Test @Timeout(150) void llanowarRebornGraftsOntoAnEnteringCreature() throws Exception {
        var seen = new ArrayList<String>();
        boolean[] reborn = {false}, cast = {false};
        int[] lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Llanowar Reborn", 30), new MatchSession.CardEntry("Forest", 30), new MatchSession.CardEntry("Grizzly Bears", 39)), (decision, view, main) -> {
            if (reborn[0]) seen.add(decision.prompt());
            if (decision.prompt().contains("Pay Mana")) return "ok";
            // Done once a creature has entered under the graft trigger and the game came back to priority.
            if (cast[0] && priority(decision) && onBattlefield(view, "Grizzly Bears") != null && decision.prompt().contains("Stack: Empty")) { done = true; return null; }
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            if (lastLandTurn[0] != turn) {
                var land = decision.options().stream().filter(o -> "play land".equals(o.hint()) && (reborn[0] || o.label().equals("Llanowar Reborn"))).findFirst()
                    .or(() -> hinted(decision, "play land"));
                if (land.isPresent()) { lastLandTurn[0] = turn; if (land.get().label().equals("Llanowar Reborn")) reborn[0] = true; return land.get().id(); }
            }
            var bears = hinted(decision, "cast spell").filter(o -> o.label().equals("Grizzly Bears"));
            if (reborn[0] && !cast[0] && untapped >= 2 && bears.isPresent()) { cast[0] = true; return bears.get().id(); }
            return null;
        });
        assertTrue(seen.stream().anyMatch(s -> s.contains("replacement effects")), "Its two entry replacements must be ordered: " + seen);
    }
    /** Another player's choice reaches the other seats as a notice naming its card, never as a decision they must acknowledge. */
    @Test @Timeout(150) void othersChoicesArriveAsNotices() throws Exception {
        boolean[] played = {false};
        var asked = new ArrayList<String>();
        play(List.of(new MatchSession.CardEntry("Big Apple, 3 a.m.", 99)), (decision, view, main) -> {
            for (int other = 1; other < 4; other++) {
                var pending = current.channel(other).pending();
                if (pending != null && pending.options().stream().anyMatch(o -> o.id().equals("acknowledge"))) asked.add(pending.prompt());
                var notices = current.view(other).getAsJsonArray("notices");
                if (played[0] && notices != null) for (var notice : notices) if (notice.getAsJsonObject().getAsJsonArray("cards").toString().contains("Big Apple")) done = true;
            }
            if (done || played[0]) return null;
            var land = hinted(decision, "play land");
            if (priority(decision) && main && land.isPresent()) { played[0] = true; return land.get().id(); }
            return null;
        });
        assertTrue(asked.isEmpty(), "Nobody acknowledges another player's choice: " + asked);
    }
    /** Dark Confidant reveals its controller's top card each upkeep: the others keep it in their list of revealed cards. */
    @Test @Timeout(150) void revealsAreRememberedWithWhereTheyCameFrom() throws Exception {
        int[] lastLandTurn = {-1};
        String[] found = {null};
        play(List.of(new MatchSession.CardEntry("Swamp", 50), new MatchSession.CardEntry("Dark Confidant", 49)), (decision, view, main) -> {
            for (int other = 1; other < 4; other++) {
                var reveals = current.view(other).getAsJsonArray("reveals");
                if (reveals != null) for (var reveal : reveals) for (var card : reveal.getAsJsonObject().getAsJsonArray("cards")) {
                    var shown = card.getAsJsonObject();
                    if (shown.has("from") && shown.get("from").getAsString().equals("Top of library") && shown.has("ownerId")) { found[0] = shown.toString(); done = true; }
                }
            }
            if (done) return null;
            if (decision.prompt().contains("Pay Mana") && decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            if (untapped < 2) return null;
            return hinted(decision, "cast spell").filter(o -> o.label().equals("Dark Confidant")).map(DecisionChannel.Option::id).orElse(null);
        });
        assertNotNull(found[0], "Another seat remembers the revealed top card");
    }
    /** Surveil 2 is one arrangement; keeping both cards on top answers Forge's later order question with the same order. */
    @Test @Timeout(150) void surveilIsOneArrangement() throws Exception {
        int[] lastLandTurn = {-1};
        boolean[] cast = {false}, arranged = {false};
        var asked = new ArrayList<String>();
        play(List.of(new MatchSession.CardEntry("Island", 60), new MatchSession.CardEntry("Dimir Informant", 39)), (decision, view, main) -> {
            if (decision.options().stream().anyMatch(o -> o.id().equals("split"))) {
                var cards = decision.options().stream().filter(o -> !o.id().equals("split")).map(DecisionChannel.Option::id).toList();
                assertEquals(2, cards.size());
                arranged[0] = true;
                return String.join(",", List.of(cards.get(1), cards.get(0), "split"));
            }
            if (decision.prompt().contains("(1 of")) asked.add(decision.prompt());
            if (arranged[0] && priority(decision)) { done = true; return null; }
            if (decision.prompt().contains("Pay Mana") && decision.options().stream().anyMatch(o -> o.id().equals("ok"))) return "ok";
            if (cast[0] || !priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals("Dimir Informant"));
            if (untapped >= 3 && spell.isPresent()) { cast[0] = true; return spell.get().id(); }
            return null;
        });
        assertTrue(asked.isEmpty(), "The top order is not asked again: " + asked);
    }
    /** Auto pays the whole cost from the game thread; its prompt must not come back while it works. */
    @Test @Timeout(150) void autoPaysInOneAnswer() throws Exception {
        var payments = castGrayOgre(decision -> "ok");
        assertEquals(1, payments.size(), "One answer pays it all: " + payments);
    }
    /** Each land pays one mana and the next question shows what is left, never the same question again. */
    @Test @Timeout(150) void eachLandPaysOneManaAndAsksForTheRest() throws Exception {
        var payments = castGrayOgre(EntryChoicesTest::payWithFirstCard);
        assertEquals(3, payments.size(), "Three lands, three questions: " + payments);
        assertEquals(3, new HashSet<>(payments).size(), "No question repeats: " + payments);
    }
    /** On a busy server the prompt thread falls behind the game, and Forge shows a new payment twice: it is still asked once. */
    @Test @Timeout(150) void aSlowPromptThreadDoesNotRepeatTheCost() throws Exception {
        var slow = new javax.swing.Timer(1, event -> { try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        slow.start();
        try { eachLandPaysOneManaAndAsksForTheRest(); } finally { slow.stop(); }
    }
    private List<String> castGrayOgre(java.util.function.Function<DecisionChannel.Decision, String> pay) throws Exception {
        var payments = new ArrayList<String>();
        boolean[] cast = {false};
        int[] lastLandTurn = {-1};
        play(List.of(new MatchSession.CardEntry("Mountain", 60), new MatchSession.CardEntry("Gray Ogre", 39)), (decision, view, main) -> {
            if (decision.prompt().contains("Pay Mana")) {
                payments.add(decision.prompt().replaceAll("\\s+", " ") + " " + decision.options().stream().map(DecisionChannel.Option::id).toList());
                return pay.apply(decision);
            }
            if (cast[0]) {
                if (priority(decision) && onBattlefield(view, "Gray Ogre") != null) done = true;
                return null;
            }
            if (!priority(decision) || !main) return null;
            int turn = view.get("turn").getAsInt(), untapped = 0;
            for (var card : seat(view, 0).getAsJsonObject("Battlefield").getAsJsonArray("cards")) if (card.getAsJsonObject().has("land") && !card.getAsJsonObject().get("tapped").getAsBoolean()) untapped++;
            var land = hinted(decision, "play land");
            if (land.isPresent() && lastLandTurn[0] != turn) { lastLandTurn[0] = turn; return land.get().id(); }
            var spell = hinted(decision, "cast spell").filter(o -> o.label().equals("Gray Ogre"));
            if (untapped >= 3 && spell.isPresent()) { cast[0] = true; return spell.get().id(); }
            return null;
        });
        return payments;
    }
}
