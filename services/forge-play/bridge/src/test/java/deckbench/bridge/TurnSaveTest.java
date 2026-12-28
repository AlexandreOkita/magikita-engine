// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.game.Game;
import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.card.CounterEnumType;
import forge.game.phase.PhaseType;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A game saved at the start of a turn and gone on with in a new match. */
class TurnSaveTest {
    private static final List<String> COMMANDERS = List.of("Isamaru, Hound of Konda", "Talrand, Sky Summoner", "Krenko, Mob Boss", "Ezuri, Renegade Leader");
    private static final MatchSession.Clock NONE = new MatchSession.Clock("none", 0, 0);
    private static void engine() {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to the pinned forge-gui directory for engine integration tests");
        HeadlessPlatform.initialize(assets);
    }
    /** Four seats whose decks do not matter: the tests lay out the table themselves. */
    private static MatchSession match() {
        engine();
        var seats = new ArrayList<MatchSession.Seat>();
        for (String commander : COMMANDERS)
            seats.add(new MatchSession.Seat("Seat" + seats.size(), true, List.of(new MatchSession.CardEntry("Wastes", 99)), List.of(commander)));
        return new MatchSession(seats, NONE, true, 7L);
    }
    private static Player seat(MatchSession match, int seat) { return new ArrayList<>(match.game().getRegisteredPlayers()).get(seat); }
    private static Card put(MatchSession match, int seat, ZoneType zone, String name) {
        Player player = seat(match, seat);
        Card card = CardFactory.getCard(MatchSession.resolveCard(name), player, match.game());
        player.getZone(zone).add(card);
        card.setSickness(false);
        return card;
    }
    private static Card token(MatchSession match, int seat, String script) {
        Card card = CardFactory.getCard(forge.StaticData.instance().getAllTokens().getToken(script), seat(match, seat), match.game());
        seat(match, seat).getZone(ZoneType.Battlefield).add(card);
        return card;
    }
    private static Card find(MatchSession match, int seat, ZoneType zone, String name) {
        return seat(match, seat).getZone(zone).getCards(false).stream().filter(card -> card.getName().equals(name)).findFirst().orElseThrow(() -> new AssertionError("No " + name + " in seat " + seat + "'s " + zone));
    }
    private static JsonObject save(MatchSession match, int active, int turn) {
        match.game().getPhaseHandler().devModeSet(PhaseType.UNTAP, seat(match, active), turn);
        match.game().getAction().checkStaticAbilities();
        var text = new String[1];
        match.onTurnSave(save -> text[0] = save);
        match.onIncident(incident -> fail(incident.toString()));
        match.saveTurn();
        return JsonParser.parseString(text[0]).getAsJsonObject();
    }
    private static MatchSession resumed(JsonObject save) {
        var match = match();
        match.resume(save.toString());
        match.resumeGame();
        return match;
    }
    private static List<String> lost(JsonObject save) {
        return save.getAsJsonArray("lost").asList().stream().map(entry -> entry.getAsJsonObject().get("what").getAsString() + " " + entry.getAsJsonObject().get("card").getAsString()).toList();
    }

    @Test @Timeout(120) void seatsStayRightWithTwoPlayersOut() {
        try (var match = match()) {
            for (int seat = 0; seat < 4; seat++) { seat(match, seat).setLife(10 + seat, null); put(match, seat, ZoneType.Battlefield, List.of("Plains", "Island", "Mountain", "Forest").get(seat)); }
            // The last seat lends the third a creature, by an Aura that names a seat past the ones out.
            var elves = put(match, 3, ZoneType.Battlefield, "Llanowar Elves");
            seat(match, 0).loseConditionMet(GameLossReason.Milled, null); match.game().onPlayerLost(seat(match, 0));
            var one = save(match, 2, 9);
            seat(match, 1).concede(); match.game().onPlayerLost(seat(match, 1));
            match.game().getAction().controllerChangeZoneCorrection(elves);
            for (var save : List.of(one, save(match, 3, 10))) try (var again = resumed(save)) {
                boolean two = save != one;
                assertTrue(seat(again, 0).hasLost());
                assertEquals(GameLossReason.Milled, seat(again, 0).getOutcome().lossState);
                assertEquals(two, seat(again, 1).hasLost());
                assertEquals(two ? 2 : 3, again.game().getPlayers().size());
                assertEquals(seat(again, two ? 3 : 2), again.game().getPhaseHandler().getPlayerTurn());
                for (int seat = 0; seat < 4; seat++) assertEquals(10 + seat, seat(again, seat).getLife());
                find(again, 2, ZoneType.Battlefield, "Mountain");
                find(again, 3, ZoneType.Battlefield, "Forest");
                find(again, 3, ZoneType.Battlefield, "Llanowar Elves");
            }
        }
    }

    @Test @Timeout(120) void commandersKeepTheirDamageAndTax() {
        try (var match = match()) {
            for (int seat = 0; seat < 4; seat++) seat(match, seat).addCommander(put(match, seat, seat == 1 ? ZoneType.Battlefield : ZoneType.Command, COMMANDERS.get(seat)));
            var krenko = seat(match, 2).getCommanders().get(0);
            seat(match, 2).incCommanderCast(krenko); seat(match, 2).incCommanderCast(krenko);
            seat(match, 0).addCommanderDamage(krenko, 13);
            seat(match, 3).addCommanderDamage(krenko, 4);
            seat(match, 0).addCommanderDamage(seat(match, 1).getCommanders().get(0), 7);
            try (var again = resumed(save(match, 0, 5))) {
                var back = seat(again, 2).getCommanders().get(0);
                assertTrue(back.isCommander());
                assertTrue(back.isInZone(ZoneType.Command));
                assertEquals(2, seat(again, 2).getCommanderCast(back));
                assertEquals(13, seat(again, 0).getCommanderDamage(back));
                assertEquals(4, seat(again, 3).getCommanderDamage(back));
                assertEquals(7, seat(again, 0).getCommanderDamage(find(again, 1, ZoneType.Battlefield, "Talrand, Sky Summoner")));
                // The 21st point still counts against the same commander.
                seat(again, 0).addCommanderDamage(back, 8);
                assertTrue(seat(again, 0).checkLoseCondition());
            }
        }
    }

    @Test @Timeout(120) void whatTheTableKeepsComesBack() {
        try (var match = match()) {
            Game game = match.game();
            game.reverseTurnOrder();
            seat(match, 1).createMonarchEffect(null); game.setMonarch(seat(match, 1));
            seat(match, 2).createInitiativeEffect(null); game.setHasInitiative(seat(match, 2));
            seat(match, 3).setBlessing(true, null);
            var token = forge.StaticData.instance().getAllTokens().getToken("undercity");
            for (boolean done : List.of(true, false)) {
                var dungeon = CardFactory.getCard(token, seat(match, 2), game);
                dungeon.setGamePieceType(forge.card.GamePieceType.DUNGEON);
                if (done) seat(match, 2).addCompletedDungeon(dungeon);
                else { seat(match, 2).getZone(ZoneType.Command).add(dungeon); dungeon.setCurrentRoom("Forge"); }
            }
            game.setDayTime(true);
            var spell = put(match, 0, ZoneType.Graveyard, "Opt");
            game.getStack().getSpellsCastLastTurn().add(spell);
            seat(match, 0).setCounters(CounterEnumType.RAD, 3, null, false); seat(match, 0).setCounters(CounterEnumType.POISON, 2, null, false);
            game.getPhaseHandler().devModeSet(PhaseType.UNTAP, seat(match, 1), 6);
            game.getPhaseHandler().addExtraTurn(seat(match, 1));
            var save = save(match, 1, 6);
            assertEquals(List.of(), lost(save));
            try (var again = resumed(save)) {
                assertEquals(seat(again, 1), again.game().getMonarch());
                assertEquals(seat(again, 2), again.game().getHasInitiative());
                assertTrue(seat(again, 3).hasBlessing());
                assertEquals("Forge", find(again, 2, ZoneType.Command, "Undercity").getCurrentRoom());
                assertEquals(1, seat(again, 2).getCompletedDungeons().size());
                assertTrue(again.game().isNight());
                assertEquals(1, again.game().getStack().getSpellsCastLastTurn().size());
                assertEquals(3, seat(again, 0).getCounters(CounterEnumType.RAD));
                assertNotNull(seat(again, 0).getRadiationEffect());
                assertEquals(2, seat(again, 0).getPoisonCounters());
                assertEquals(seat(again, 1), again.game().getPhaseHandler().getNextTurn(), "The extra turn is still to come");
            }
        }
    }

    @Test @Timeout(60) void takingOneDoesNotChangeTheGame() {
        try (var match = match()) {
            token(match, 0, "c_a_treasure_sac");
            forge.util.MyRandom.setRandom(new java.util.Random(5));
            int cards = match.game().nextCardId();
            save(match, 0, 5);
            assertEquals(cards + 1, match.game().nextCardId());
            assertEquals(new java.util.Random(5).nextInt(), forge.util.MyRandom.getRandom().nextInt());
        }
    }
    @Test @Timeout(120) void tokensCopiesAndHeldCardsAreWhatTheyWere() {
        try (var match = match()) {
            token(match, 0, "c_a_treasure_sac");
            var big = token(match, 0, "g_1_1_saproling"); big.setBasePower(5); big.setBaseToughness(6);
            var angel = put(match, 1, ZoneType.Battlefield, "Serra Angel");
            var clone = put(match, 0, ZoneType.Battlefield, "Clone");
            clone.addCloneState(CardFactory.getCloneStates(angel, clone, clone.getReplacementEffects().get(0)), match.game().getNextTimestamp());
            var light = put(match, 0, ZoneType.Battlefield, "Banishing Light");
            var held = put(match, 1, ZoneType.Exile, "Grizzly Bears");
            light.addUntilLeavesBattlefield(held); light.addExiledCard(held); held.setExiledWith(light);
            var magic = put(match, 1, ZoneType.Battlefield, "Control Magic");
            var stolen = put(match, 0, ZoneType.Battlefield, "Craw Wurm");
            magic.attachToEntity(stolen, new SpellAbility.EmptySa(magic), true);
            var save = save(match, 0, 5);
            assertEquals(List.of(), lost(save));
            try (var again = resumed(save)) {
                assertTrue(find(again, 0, ZoneType.Battlefield, "Treasure Token").getManaAbilities().size() > 0);
                assertEquals(5, find(again, 0, ZoneType.Battlefield, "Saproling Token").getNetPower());
                var copy = find(again, 0, ZoneType.Battlefield, "Serra Angel");
                assertEquals("Clone", MatchSession.realName(copy));
                assertEquals(4, copy.getNetToughness());
                assertFalse(copy.isToken());
                // The Aura still decides whose the Wurm is, and the exiled card comes back when Banishing Light leaves.
                var wurm = find(again, 1, ZoneType.Battlefield, "Craw Wurm");
                assertEquals(seat(again, 1), wurm.getController());
                again.game().getAction().destroy(find(again, 1, ZoneType.Battlefield, "Control Magic"), null, false, null);
                again.game().getAction().checkStaticAbilities();
                assertEquals(seat(again, 0), wurm.getController());
                again.game().getAction().destroy(find(again, 0, ZoneType.Battlefield, "Banishing Light"), null, false, null);
                find(again, 1, ZoneType.Battlefield, "Grizzly Bears");
            }
        }
    }

    @Test @Timeout(120) void namesWhatItCannotKeep() {
        try (var match = match()) {
            var elspeth = put(match, 0, ZoneType.Battlefield, "Elspeth, Knight-Errant");
            var emblem = AbilityFactory.getAbility("DB$ Effect | Name$ Emblem — Elspeth, Knight-Errant | Duration$ Permanent", elspeth);
            emblem.setActivatingPlayer(seat(match, 0)); emblem.resolve();
            var bears = put(match, 0, ZoneType.Battlefield, "Grizzly Bears");
            // A goad is kept, and ends as it would have.
            put(match, 1, ZoneType.Battlefield, "Craw Wurm").addGoad(match.game().getNextTimestamp(), seat(match, 0));
            bears.addPTBoost(2, 2, match.game().getNextTimestamp(), 0);
            var save = save(match, 0, 5);
            assertEquals(List.of("change Grizzly Bears", "emblem Elspeth, Knight-Errant"), lost(save));
            try (var again = resumed(save)) {
                var wurm = find(again, 1, ZoneType.Battlefield, "Craw Wurm");
                assertTrue(wurm.isGoadedBy(seat(again, 0)));
                again.game().getCleanup().executeUntil(seat(again, 0));
                assertFalse(wurm.isGoaded());
            }
        }
    }

    @Test @Timeout(60) void refusesWhatItCannotPlayOn() {
        try (var match = match(); var other = match()) {
            var save = save(match, 0, 5);
            save.addProperty("version", TurnSave.VERSION + 1);
            assertTrue(assertThrows(TurnSave.Refused.class, () -> other.resume(save.toString())).getMessage().startsWith("save: "));
            save.addProperty("version", TurnSave.VERSION);
            save.addProperty("mode", "sealed");
            assertThrows(TurnSave.Refused.class, () -> other.resume(save.toString()));
            for (String text : List.of("", "[]", "{}", "{\"version\"")) assertThrows(TurnSave.Refused.class, () -> other.resume(text));
        }
    }

    /** The heart of it: every turn of a bot game saved, loaded and saved again is the same text, and a game gone on with ends. */
    @Test @Timeout(170) void everyTurnOfAGameComesBackTheSame() throws Exception {
        engine();
        var decks = JsonParser.parseString(Files.readString(Path.of("data/bench/decks.json"))).getAsJsonObject().getAsJsonArray("decks");
        var seats = new ArrayList<MatchSession.Seat>();
        for (int i = 0; i < 4; i++) {
            var deck = decks.get(i % decks.size()).getAsJsonObject();
            seats.add(new MatchSession.Seat("Bot " + i, true, List.of(new Gson().fromJson(deck.get("main"), MatchSession.CardEntry[].class)), List.of(new Gson().fromJson(deck.get("commanders"), String[].class))));
        }
        var saves = Collections.synchronizedList(new ArrayList<String>());
        play(seats, null, saves);
        assertTrue(saves.size() > 8, "One save a turn, but there were " + saves.size());
        for (String save : saves) try (var match = new MatchSession(seats, NONE, true, 2L)) {
            var again = new String[1];
            match.onTurnSave(text -> again[0] = text);
            match.resume(save); match.resumeGame(); match.saveTurn();
            assertEquals(timeless(save), timeless(again[0]));
        }
        play(seats, saves.get(saves.size() / 2), new ArrayList<>());
    }
    private static JsonObject timeless(String save) {
        var json = JsonParser.parseString(save).getAsJsonObject();
        json.remove("lost");
        json.getAsJsonObject("table").remove("played");
        return json;
    }
    private static void play(List<MatchSession.Seat> seats, String from, List<String> saves) throws Exception {
        try (var match = new MatchSession(seats, NONE, true, 2L)) {
            var result = new java.util.concurrent.CompletableFuture<String>();
            match.onResult(result::complete);
            match.onTurnSave(saves::add);
            if (from != null) match.resume(from);
            match.start();
            var record = JsonParser.parseString(result.get(60, java.util.concurrent.TimeUnit.SECONDS)).getAsJsonObject();
            assertEquals("finished", match.status(), match.failure());
            assertEquals("elimination", record.get("reason").getAsString());
            if (from != null) assertTrue(record.get("turns").getAsInt() >= JsonParser.parseString(from).getAsJsonObject().get("turn").getAsInt());
        }
    }
}
