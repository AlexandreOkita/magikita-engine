// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.common.collect.Multimap;
import com.google.common.collect.Table;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import forge.ImageKeys;
import forge.StaticData;
import forge.card.CardStateName;
import forge.card.CardType;
import forge.card.ColorSet;
import forge.game.CardTraitBase;
import forge.game.Direction;
import forge.game.EvenOdd;
import forge.game.Game;
import forge.game.player.GameLossReason;
import forge.game.GameStage;
import forge.game.GameState;
import forge.game.ability.AbilityFactory;
import forge.game.ability.ApiType;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardFactory;
import forge.game.card.CardState;
import forge.game.card.CardZoneTable;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.card.GamePieceType;
import forge.game.keyword.KeywordInterface;
import forge.game.phase.ExtraTurn;
import forge.game.phase.PhaseHandler;
import forge.game.ability.effects.DetachedCardEffect;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerHandler;
import forge.game.zone.MagicStack;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;
import forge.item.PaperToken;
import forge.util.MyRandom;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A game as text at the start of a turn, to go on with it in a new match: a game in the player's browser is gone when the page
 * reloads. Forge's own dump (GameState) carries most cards; beside it are what the dump misses, and a list of what is lost.
 *
 * The moment is the first GameEventTurnPhase of a turn: the turn has its number and its player, the last one was cleaned up,
 * the stack is empty, and the untap step has done nothing yet. A resumed game starts by doing that step, so everything in a
 * turn happens exactly once.
 *
 * Cards are named by where they lie: "seat.zone.position". Forge's ids do not outlive a match.
 */
final class TurnSave {
    static final int VERSION = 1;
    /** This save cannot be played on. The page tells it from other failures by how the message starts. */
    static final class Refused extends IllegalArgumentException {
        Refused(String why) { super("save: " + why); }
    }
    private TurnSave() {}

    /** The save, or Refused when it is not one this engine reads. */
    static JsonObject read(String text) {
        JsonObject save;
        try { save = JsonParser.parseString(text).getAsJsonObject(); }
        catch (JsonParseException | IllegalStateException broken) { throw new Refused("not a save"); }
        var version = save.get("version");
        if (version == null || !version.isJsonPrimitive() || !version.getAsString().equals(String.valueOf(VERSION)))
            throw new Refused("version " + version + ", this engine reads " + VERSION);
        return save;
    }

    // ---------- The zones and their cards ----------

    private static final Map<String, ZoneType> ZONES = new LinkedHashMap<>();
    static { for (var zone : List.of(ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Library, ZoneType.Exile, ZoneType.Command, ZoneType.Sideboard)) ZONES.put(zone.name().toLowerCase(java.util.Locale.ROOT), zone); }
    /** A zone's line in Forge's dump. It numbers only the players still in the game. */
    private static final Pattern ZONE_LINE = Pattern.compile("p(\\d)(battlefield|hand|graveyard|library|exile|command|sideboard)=(.*)");

    private static List<Player> seats(Game game) { return new ArrayList<>(game.getRegisteredPlayers()); }
    /** The cards Forge's dump writes for a zone, in its order. The rest are effects without a card. */
    private static List<Card> dumped(Player player, ZoneType zone) {
        var out = new ArrayList<Card>();
        for (Card card : player.getZone(zone).getCards(false)) if (!(card instanceof DetachedCardEffect) && (card.isToken() || card.getPaperCard() != null)) out.add(card);
        return out;
    }
    /** A token off the battlefield is no card: it is the spell a prepared creature holds in exile, and comes back with it. */
    private static boolean kept(Card card, ZoneType zone) { return zone == ZoneType.Battlefield || !card.isToken() || card.getType().isDungeon(); }
    private static List<Card> cards(Player player, ZoneType zone) {
        var out = dumped(player, zone);
        out.removeIf(card -> !kept(card, zone));
        return out;
    }
    private static Map<String, Card> places(Game game) {
        var out = new LinkedHashMap<String, Card>();
        var seats = seats(game);
        for (Player player : game.getPlayers()) for (ZoneType zone : ZONES.values()) {
            int at = 0;
            for (Card card : cards(player, zone)) out.put(seats.indexOf(player) + "." + zone + "." + at++, card);
        }
        return out;
    }

    // ---------- Taking one ----------

    private static final class Writer {
        final Game game;
        final List<Player> seats;
        final Map<String, Card> places;
        final Map<Integer, String> placeOf = new HashMap<>();
        final JsonObject cards = new JsonObject();
        final JsonArray lost = new JsonArray();
        final Map<String, Card> printed = new HashMap<>();
        Writer(Game game) {
            this.game = game; seats = seats(game); places = places(game);
            places.forEach((place, card) -> placeOf.put(card.getId(), place));
        }
        void lost(String what, Card card) { lost(what, card == null ? "" : card.getName(), card == null ? null : card.getController()); }
        void lost(String what, String name, Player player) {
            var entry = new JsonObject();
            entry.addProperty("what", what); entry.addProperty("card", name); entry.addProperty("seat", seats.indexOf(player));
            if (!lost.contains(entry)) lost.add(entry);
        }
        JsonArray refs(Iterable<Card> list) {
            var out = new JsonArray();
            for (Card card : list) if (card != null && placeOf.containsKey(card.getId())) out.add(placeOf.get(card.getId()));
            return out;
        }
    }
    private static void put(JsonObject to, String key, JsonArray list) { if (!list.isEmpty()) to.add(key, list); }
    private static void put(JsonObject to, String key, boolean on) { if (on) to.addProperty(key, true); }
    private static void put(JsonObject to, String key, int number) { if (number != 0) to.addProperty(key, number); }
    private static void put(JsonObject to, String key, String text) { if (text != null && !text.isEmpty()) to.addProperty(key, text); }

    /**
     * Everything about the game itself; the session adds what the table keeps. "lost" is for the player to read: { what, card,
     * seat }, where what is "emblem", "effect" (of a card, still going), "trigger" (waiting for a later moment), "turn" (what
     * comes with an extra turn), "change" (something done to that permanent), "copy" (abilities a copy or token was given),
     * "control" (when what it took goes back) or "exile" (when what it exiled comes back). card is empty when unknown.
     */
    static JsonObject write(Game game) {
        // Forge picks a token's picture at random, with the numbers the next shuffle would get.
        var random = MyRandom.getRandom();
        MyRandom.setRandom(new Random(0));
        try { return writeAll(game); } finally { MyRandom.setRandom(random); }
    }
    private static JsonObject writeAll(Game game) {
        var out = new Writer(game);
        var dump = new GameState();
        dump.initFromGame(game);
        var text = new StringBuilder();
        for (String line : dump.toString().split("\n")) {
            var zone = ZONE_LINE.matcher(line);
            // Forge cannot read rad counters back: seats() has them all.
            if (line.matches("p\\dcounters=.*")) continue;
            text.append(zone.matches() ? line.substring(0, zone.start(3)) + zone(out, game.getPlayers().get(Integer.parseInt(zone.group(1))), ZONES.get(zone.group(2)), zone.group(3)) : line).append('\n');
        }
        var save = new JsonObject();
        save.addProperty("version", VERSION);
        save.addProperty("active", out.seats.indexOf(game.getPhaseHandler().getPlayerTurn()));
        save.add("lost", out.lost);
        save.addProperty("forge", text.toString());
        save.add("cards", out.cards);
        save.add("game", game(out));
        save.add("seats", seatsJson(out));
        effects(out);
        return save;
    }

    /** What the bridge writes itself, by place instead of by id, or puts back in its own way. */
    private static final Pattern OWN = Pattern.compile("\\|(?:(?:Id|AttachedTo|RememberedCards|Imprinting|ChosenCards|ExiledWith):[^|]*|IsCommander|OnAdventure)(?=\\||$)");
    private static String zone(Writer out, Player player, ZoneType zone, String line) {
        var cards = dumped(player, zone);
        var parts = line.isEmpty() ? new String[0] : line.split(";");
        // Forge does not escape a ";" in a name or keyword, and a card would be read as two. Better no save than that one.
        if (parts.length != cards.size()) throw new IllegalStateException(zone + " has " + cards.size() + " cards and Forge wrote " + parts.length);
        var text = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            Card card = cards.get(i);
            if (!kept(card, zone)) continue;
            var more = new JsonObject();
            int bar = parts[i].indexOf('|');
            String name = bar < 0 ? parts[i] : parts[i].substring(0, bar), rest = bar < 0 ? "" : OWN.matcher(parts[i].substring(bar)).replaceAll("");
            if (card.isToken() || card.getType().isDungeon()) {
                // Forge writes a token as a name, a size and keywords: a Treasure would come back without its ability.
                String source = card.isCloned() ? print(card.getPaperCard()) : look(card);
                if (source == null) out.lost("copy", card);
                else { name = source; if (!card.isCloned()) differences(out, more, card, source); }
                more.addProperty("token", true);
            }
            if (card.isCloned()) {
                String source = look(card);
                if (source == null) out.lost("copy", card);
                else { more.addProperty("copy", source); differences(out, more, card, source); }
            }
            // Forge forgets the state a manifested card was turned down from, and stops at it when loading.
            if (card.isManifested()) more.addProperty("down", "Manifest"); else if (card.isCloaked()) more.addProperty("down", "Cloak");
            rest = rest.replace("|FaceDown:Manifested", "|FaceDown").replace("|FaceDown:Cloaked", "|FaceDown");
            // Forge puts a token on the table as it is, and plays anything else again, with the questions and costs of entering.
            if (zone == ZoneType.Battlefield) { rest += "|IsToken"; onTable(out, more, card); }
            anywhere(out, more, card, zone);
            text.add(name + rest);
            if (!more.isEmpty()) out.cards.add(out.placeOf.get(card.getId()), more);
        }
        return String.join(";", text);
    }

    /** How Forge's dump names what a card was printed as; tokens are named by their script. Null without one. */
    private static String print(IPaperCard paper) {
        if (paper == null) return null;
        if (paper instanceof PaperToken) {
            String script = ImageKeys.getTokenImageName(paper.getImageKey(false)).split("\\|")[0];
            return StaticData.instance().getAllTokens().getToken(script, paper.getEdition()) == null ? null : "T:" + script + "|Set:" + paper.getEdition();
        }
        return paper.getName() + "|Set:" + paper.getEdition() + "|Art:" + paper.getArtIndex();
    }
    /** The print with the abilities this card has now: its own, or that of what it copies. */
    private static String look(Card card) {
        String name = card.getState(CardStateName.Original).getName();
        var own = card.getPaperCard();
        if (!card.isCloned() && own != null && (own instanceof PaperToken || own.getRules().getMainPart().getName().equals(name))) return print(own);
        var other = StaticData.instance().getCommonCards().getCard(name);
        if (other != null) return print(other);
        String image = card.getState(CardStateName.Original).getImageKey();
        if (image == null || !image.startsWith(ImageKeys.TOKEN_PREFIX)) return null;
        var token = StaticData.instance().getAllTokens().getToken(ImageKeys.getTokenImageName(image).split("\\|")[0]);
        return token == null ? null : print(token);
    }
    private static Card printed(String source, Player owner) { return printed(source, owner, owner.getGame().nextCardId()); }
    private static Card printed(String source, Player owner, int id) {
        var parts = source.split("\\|Set:|\\|Art:");
        IPaperCard paper = parts[0].startsWith("T:") ? StaticData.instance().getAllTokens().getToken(parts[0].substring(2), parts[1])
            : StaticData.instance().getCommonCards().getCard(parts[0], parts[1], Integer.parseInt(parts[2]));
        if (paper == null) throw new Refused("no card " + parts[0]);
        return CardFactory.getCard(paper, owner, id, owner.getGame());
    }
    /**
     * What an effect changed while making a token or a copy: "except it's a 1/1", "with haste", an X/X. The card it is compared with
     * is number 0, which no card of the game has: taking a save must not change how the game goes on.
     */
    private static void differences(Writer out, JsonObject more, Card card, String source) {
        CardState now = card.getState(CardStateName.Original), print = out.printed.computeIfAbsent(source, s -> printed(s, card.getOwner(), 0)).getState(CardStateName.Original);
        if (!now.getName().equals(print.getName())) more.addProperty("name", now.getName());
        if (!now.getType().toString().equals(print.getType().toString())) more.addProperty("types", now.getType().toString());
        if (now.getColor().getColor() != print.getColor().getColor()) more.addProperty("color", now.getColor().getColor());
        if (now.getBasePower() != print.getBasePower() || now.getBaseToughness() != print.getBaseToughness()) {
            var size = new JsonArray(); size.add(now.getBasePower()); size.add(now.getBaseToughness());
            more.add("size", size);
        }
        List<String> has = keywords(now), had = keywords(print);
        var gained = new JsonArray(); for (String keyword : has) if (!had.contains(keyword)) gained.add(keyword);
        var gone = new JsonArray(); for (String keyword : had) if (!has.contains(keyword)) gone.add(keyword);
        put(more, "gained", gained); put(more, "gone", gone);
        // One script has many pictures, and a print is any of them.
        if (now.getImageKey() != null && (source.startsWith("T:") || !now.getImageKey().equals(print.getImageKey()))) more.addProperty("image", now.getImageKey());
        // Keywords bring abilities of their own.
        if (gained.isEmpty() && gone.isEmpty() && !counts(now).equals(counts(print))) out.lost("copy", card);
    }
    /** How many abilities of each kind are its own, and not lent by another card. */
    private static List<Long> counts(CardState state) {
        return Stream.of(state.getTriggers(), state.getSpellAbilities(), state.getStaticAbilities(), state.getReplacementEffects()).map(kind -> kind.stream().filter(CardTraitBase::isIntrinsic).count()).toList();
    }
    private static List<String> keywords(CardState state) { return state.getIntrinsicKeywords().stream().map(KeywordInterface::getOriginal).toList(); }

    private static final String STAYS_TAPPED = "This card doesn't untap during your next untap step.";
    private static final List<Field> CHANGES = List.of(field(Card.class, "changedCardTypes"), field(Card.class, "changedCardColors"), field(Card.class, "changedCardNames"), field(Card.class, "changedCardKeywords"),
        field(Card.class, "changedCardTraits"), field(Card.class, "newPT"), field(Card.class, "boostPT"), field(Card.class, "hiddenExtrinsicKeywords"));
    private static final Field CONTROLLERS = field(Card.class, "tempControllers");

    /** Whether what began at that moment is the work of a permanent's static ability, which will do it again. */
    private static boolean standing(Writer out, long since, String what) {
        return out.game.getCardsIn(ZoneType.Battlefield).anyMatch(by -> by.getLayerTimestamp() == since && by.getStaticAbilities().stream().anyMatch(ability -> ability.hasParam(what)));
    }
    private static void onTable(Writer out, JsonObject more, Card card) {
        if (card.getEntityAttachedTo() instanceof Card to && out.placeOf.containsKey(to.getId())) more.addProperty("on", out.placeOf.get(to.getId()));
        put(more, "bestowed", card.isBestowed());
        // Echo is asked for once.
        put(more, "arrived", card.cameUnderControlSinceLastUpkeep());
        put(more, "phasedWith", card.isPhasedOut() && !card.isDirectlyPhasedOut());
        put(more, "prepared", card.isPrepared()); put(more, "harnessed", card.isHarnessed()); put(more, "unearthed", card.isUnearthed()); put(more, "tributed", card.isTributed());
        if (card.isPaired()) put(more, "paired", out.refs(List.of(card.getPairedWith())));
        put(more, "devoured", out.refs(card.getDevouredCards()));
        if (card.getChosenPlayer() != null) more.addProperty("player", out.seats.indexOf(card.getChosenPlayer()));
        if (card.getProtectingPlayer() != null) more.addProperty("protector", out.seats.indexOf(card.getProtectingPlayer()));
        if (card.hasChosenNumber()) more.addProperty("number", card.getChosenNumber());
        if (card.getChosenDirection() != null) more.addProperty("direction", card.getChosenDirection().name());
        if (card.hasChosenEvenOdd()) more.addProperty("evenOdd", card.getChosenEvenOdd().name());
        put(more, "mode", card.getChosenMode()); put(more, "sector", card.getSector());
        var noted = new JsonArray(); card.getNotedTypes().forEach(noted::add); put(more, "noted", noted);
        var goaded = new JsonArray(); for (var by : card.getGoadMap().entrySet()) if (!standing(out, by.getKey(), "Goad")) goaded.add(out.seats.indexOf(by.getValue())); put(more, "goaded", goaded);
        var exerted = new JsonArray(); for (Player by : out.game.getPlayers()) if (card.isExertedBy(by)) exerted.add(out.seats.indexOf(by)); put(more, "exerted", exerted);
        // "Activate only once": how often, by the ability's position on the card.
        var used = new JsonObject();
        for (int i = 0; i < card.getSpellAbilities().size(); i++) {
            var ability = card.getSpellAbilities().get(i);
            if (ability.isExhaust() || ability.isPowerUp() || ability.hasParam("GameActivationLimit")) put(used, String.valueOf(i), card.getAbilityActivatedThisGame().get(ability));
        }
        if (!used.isEmpty()) more.add("used", used);
        // Cards it holds in exile until it leaves.
        var held = new CardCollection();
        for (Card away : card.getUntilLeavesBattlefield()) if (away.isInZone(ZoneType.Exile)) held.add(away);
        if (!held.isEmpty()) { if (holding(card) == null) out.lost("exile", card); else put(more, "holds", out.refs(held)); }
        // Whose it is comes back from the Aura that says so, and ends with it.
        var lent = ((Map<Long, Player>) get(CONTROLLERS, card));
        if (!lent.isEmpty()) {
            for (Card by : out.game.getCardsIn(ZoneType.Battlefield)) {
                if (by.hasGainControlTarget(card) && abilities(by).stream().anyMatch(ability -> ability.hasParam("LoseControl") && !ability.getParam("LoseControl").equals("EOT"))) out.lost("control", by);
            }
            put(more, "lent", lent.keySet().stream().anyMatch(since -> standing(out, since, "GainControl")));
        }
        // What an effect did to it for longer than a turn; what static abilities do is worked out again.
        boolean changed = card.hasMergedCard() || card.isDetained() || card.hasPerpetual() || card.hasEncodedCard() || card.isHaunted() || !card.getChosenMap().isEmpty() || card.getStoredRolls() != null && !card.getStoredRolls().isEmpty();
        for (Field field : CHANGES) for (var change : ((Table<Long, Long, ?>) get(field, card)).column(0L).entrySet()) {
            if (card.isBestowed() && change.getKey() == card.getBestowTimestamp()) continue;
            if (change.getValue() instanceof List<?> hidden && hidden.stream().allMatch(STAYS_TAPPED::equals)) { put(more, "staysTapped", !hidden.isEmpty()); continue; }
            changed = true;
        }
        if (changed) out.lost("change", card);
    }

    private static void anywhere(Writer out, JsonObject more, Card card, ZoneType zone) {
        var remembered = new JsonArray();
        for (Object thing : card.getRemembered()) {
            if (thing instanceof Card other) { if (out.placeOf.containsKey(other.getId())) remembered.add(out.placeOf.get(other.getId())); }
            else if (thing instanceof Player player) remembered.add("seat " + out.seats.indexOf(player));
            else if (thing instanceof Integer number) remembered.add(number);
            else if (thing instanceof String text) remembered.add("text " + text);
        }
        put(more, "remembers", remembered);
        put(more, "imprinted", out.refs(card.getImprintedCards()));
        put(more, "chose", out.refs(card.getChosenCards()));
        if (card.hasMarkedColor()) more.addProperty("marked", card.getMarkedColors().getColor());
        if (card.getExiledWith() != null) put(more, "exiledWith", out.refs(List.of(card.getExiledWith())));
        if (zone == ZoneType.Exile) {
            put(more, "plotted", card.isPlotted()); put(more, "foretoldByEffect", card.isForetoldCostByEffect());
            if (card.isFaceDown()) { var may = new JsonArray(); for (Player player : out.game.getPlayers()) if (card.mayPlayerLook(player)) may.add(out.seats.indexOf(player)); put(more, "seenBy", may); }
        } else if (zone == ZoneType.Command) put(more, "room", card.getCurrentRoom());
        // Forge writes counters for the battlefield and exile only. The player may not know what lies in a hand.
        else if (zone != ZoneType.Battlefield && !card.getCounters().isEmpty()) out.lost("change", zone.isHidden() ? "" : card.getName(), card.getController());
    }

    /** Every ability a card can bring about, with the ones that follow from it. */
    private static List<SpellAbility> abilities(Card card) {
        var out = new ArrayList<SpellAbility>(card.getSpellAbilities());
        for (Trigger trigger : card.getTriggers()) out.add(trigger.ensureAbility());
        for (var replacement : card.getReplacementEffects()) out.add(replacement.ensureAbility());
        for (int i = 0; i < out.size(); i++) { if (out.get(i) == null) out.remove(i--); else if (out.get(i).getSubAbility() != null) out.add(out.get(i).getSubAbility()); }
        return out;
    }
    /** The ability that exiles cards until this one leaves, which also knows how they come back. */
    private static SpellAbility holding(Card card) {
        return abilities(card).stream().filter(ability -> (ability.getApi() == ApiType.ChangeZone || ability.getApi() == ApiType.ChangeZoneAll) && ability.hasParam("Duration")).findFirst().orElse(null);
    }
    /** Only to reach what Forge keeps for its own effects. */
    private static final class Holding extends SpellAbilityEffect {
        @Override public void resolve(SpellAbility ability) {}
        static void again(Card host, List<Card> held) {
            var ability = holding(host);
            if (ability == null) return;
            var origins = ZoneType.listValueOf(ability.getParamOrDefault("Origin", "Battlefield"));
            var moved = new CardZoneTable();
            for (Card card : held) moved.put(origins.contains(ZoneType.Battlefield) || origins.isEmpty() ? ZoneType.Battlefield : origins.get(0), ZoneType.Exile, card);
            changeZoneUntilCommand(moved, ability.copy(host, host.getController(), false));
        }
    }

    private static final Field EXTRA_TURNS = field(PhaseHandler.class, "extraTurns"), PREVIOUS_TURN = field(PhaseHandler.class, "playerPreviousTurn");
    private static JsonObject game(Writer out) {
        var game = out.game; var ph = game.getPhaseHandler();
        var json = new JsonObject();
        json.addProperty("first", out.seats.indexOf(game.getStartingPlayer()));
        json.addProperty("previous", out.seats.indexOf(ph.getPreviousPlayerTurn()));
        json.addProperty("monarch", out.seats.indexOf(game.getMonarch()));
        json.addProperty("initiative", out.seats.indexOf(game.getHasInitiative()));
        if (game.getDayTime() != null) json.addProperty("night", game.isNight());
        // Day and night follow from how many spells the last player cast; Forge keeps the cards.
        var cast = new JsonArray();
        for (Card card : game.getStack().getSpellsCastLastTurn()) { var spell = new JsonArray(); spell.add(out.seats.indexOf(card.getController())); spell.add(card.getPaperCard() == null ? card.getName() : card.getPaperCard().getName()); cast.add(spell); }
        put(json, "cast", cast);
        // The turns to come once someone has an extra one: the last is next, and the first goes back to the usual order.
        var turns = new JsonArray();
        for (ExtraTurn turn : (Collection<ExtraTurn>) get(EXTRA_TURNS, ph)) {
            turns.add(out.seats.indexOf(turn.getPlayer()));
            if (turn.isSkipUntap()) out.lost("turn", turn.getSkipUntapSA().getHostCard());
            if (turn.isCantSetSchemesInMotion()) out.lost("turn", turn.getCantSetSchemesInMotionSA().getHostCard());
            for (Trigger trigger : turn.getDelayedTriggers()) out.lost("turn", source(trigger.getHostCard()));
        }
        put(json, "turns", turns);
        // Which of the permanents came first, across the table.
        var table = new ArrayList<Card>(out.places.values());
        table.removeIf(card -> !card.isInPlay());
        var inOrder = new ArrayList<>(table);
        inOrder.sort(Comparator.comparingLong(Card::getLayerTimestamp));
        var rank = new IdentityHashMap<Card, Integer>();
        for (Card card : inOrder) rank.put(card, rank.size());
        var order = new JsonArray(); for (Card card : table) order.add(rank.get(card));
        json.add("order", order);
        return json;
    }

    private static JsonArray seatsJson(Writer out) {
        var list = new JsonArray();
        for (Player player : out.seats) {
            var json = new JsonObject();
            if (player.hasLost()) {
                json.addProperty("out", player.getOutcome().lossState == null ? GameLossReason.OpponentWon.name() : player.getOutcome().lossState.name());
                put(json, "outBy", player.getOutcome().loseConditionSpell);
                json.addProperty("life", player.getLife());
            } else {
                var commanders = new JsonArray();
                for (Card commander : player.getCommanders()) {
                    var entry = new JsonObject();
                    // One held by an effect that ends the game's own way has no place; it is found by name.
                    entry.addProperty("name", commander.getPaperCard().getName());
                    put(entry, "at", out.placeOf.get(commander.getId()));
                    put(entry, "casts", player.getCommanderCast(commander));
                    commanders.add(entry);
                }
                put(json, "commanders", commanders);
                if (player.isExtraTurn()) json.addProperty("extraTurn", true);
                put(json, "blessing", player.hasBlessing()); put(json, "story", player.hasEnduringStory());
                put(json, "castLastTurn", player.getSpellsCastLastTurn()); put(json, "drawnLastTurn", player.getNumDrawnLastTurn());
                put(json, "lifeLostLastTurn", player.getLifeLostLastTurn()); put(json, "landsLastTurn", player.getLandsPlayedMyLastTurn());
                put(json, "lastTurn", player.getLastTurnNr()); put(json, "hit", player.hasBeenDealtCombatDamageSinceLastTurn());
                var attacked = new JsonArray(); for (Player other : player.getAttackedPlayersMyLastTurn()) attacked.add(out.seats.indexOf(other)); put(json, "attacked", attacked);
            }
            var counters = new JsonObject();
            for (var counter : player.getCounters().entrySet()) counters.addProperty(counter.getElement().toString(), counter.getCount());
            if (!counters.isEmpty()) json.add("counters", counters);
            put(json, "turns", player.getTurn()); put(json, "extraTurns", player.getExtraTurnsPlayed());
            var hits = new ArrayList<JsonArray>();
            for (var entry : player.getCommanderDamage()) {
                var hit = new JsonArray(); hit.add(out.seats.indexOf(entry.getKey().getOwner())); hit.add(entry.getKey().getPaperCard().getName()); hit.add(entry.getValue());
                hits.add(hit);
            }
            hits.sort(Comparator.comparing(JsonArray::toString));
            var damage = new JsonArray(); hits.forEach(damage::add);
            put(json, "damage", damage);
            var dungeons = new JsonArray();
            for (Card dungeon : player.getCompletedDungeons()) { String print = print(dungeon.getPaperCard()); if (print != null) dungeons.add(print); }
            put(json, "dungeons", dungeons);
            list.add(json);
        }
        return list;
    }

    private static final Field LATER = field(TriggerHandler.class, "delayedTriggers"), LATER_OF = field(TriggerHandler.class, "playerDefinedDelayedTriggers"),
        WAITING = field(MagicStack.class, "simultaneousStackEntryList"), KEYWORDS = field(Player.class, "changedKeywords");
    /** The card an effect came from, whose name says something to a player. */
    private static Card source(Card card) { return card != null && card.getEffectSource() != null ? card.getEffectSource() : card; }
    /** What lies in the command zone or waits for a later moment without being a card. */
    private static void effects(Writer out) {
        var game = out.game;
        for (Player player : game.getPlayers()) {
            for (Card effect : player.getCardsIn(ZoneType.Command)) {
                Card from = effect.getEffectSource();
                // The game's own (monarch, blessing, the ring) come from no card, and are put back with what they stand for.
                if (from == null || from.getPrepared() == effect || effect.getName().equals("Reconfigure Effect")) continue;
                // Regulation 1g: the session skips the first draw again.
                if (game.getPhaseHandler().getTurn() == 1 && effect.getReplacementEffects().stream().anyMatch(skip -> skip.hasParam("Phase") && skip.getParam("Phase").equals("Draw"))) continue;
                Card card = game.getCardState(from, null);
                if (card != null && card.isAdventureCard() && card.isInZone(ZoneType.Exile) && effect.isRemembered(card)) {
                    String place = out.placeOf.get(card.getId());
                    if (!out.cards.has(place)) out.cards.add(place, new JsonObject());
                    out.cards.getAsJsonObject(place).addProperty("adventure", true);
                    continue;
                }
                out.lost(effect.isEmblem() ? "emblem" : "effect", from.getName(), player);
            }
            if (!((Table<Long, Long, ?>) get(KEYWORDS, player)).column(0L).isEmpty()) out.lost("effect", "", player);
        }
        for (Trigger trigger : (List<Trigger>) get(LATER, game.getTriggerHandler())) out.lost("trigger", source(trigger.getHostCard()));
        for (Trigger trigger : ((Multimap<Player, Trigger>) get(LATER_OF, game.getTriggerHandler())).values()) out.lost("trigger", source(trigger.getHostCard()));
        for (SpellAbility waiting : (List<SpellAbility>) get(WAITING, game.getStack())) out.lost("trigger", source(waiting.getHostCard()));
    }

    // ---------- Going on from one ----------

    /** Forge would hand the loading to a thread of its own. */
    private static final class Dump extends GameState { void apply(Game game) { applyGameOnThread(game); } }

    /** Puts the saved game into a match nobody has played yet. Refused when a card is not in this engine. */
    static void load(Game game, JsonObject save) {
        var seats = seats(game);
        var saved = save.getAsJsonArray("seats");
        if (saved.size() != seats.size()) throw new Refused("it has " + saved.size() + " seats");
        // Forge counts only the players still in the game, so whoever is out leaves first.
        for (int seat = 0; seat < seats.size(); seat++) {
            var json = saved.get(seat).getAsJsonObject();
            if (!json.has("out")) continue;
            Player player = seats.get(seat);
            player.setLife(json.get("life").getAsInt(), null);
            var reason = GameLossReason.valueOf(json.get("out").getAsString());
            if (reason == GameLossReason.Conceded) player.concede(); else player.loseConditionMet(reason, json.has("outBy") ? json.get("outBy").getAsString() : null);
            game.onPlayerLost(player);
        }
        String text = save.get("forge").getAsString();
        var dump = new Dump();
        dump.parse(text.lines().toList());
        // Forge ends its loading with a check of the whole table, too early for what is added below. A game that is over has none.
        game.setAge(GameStage.GameOver);
        game.getTriggerHandler().setSuppressAllTriggers(true);
        try {
            dump.apply(game);
            game.getTriggerHandler().setSuppressAllTriggers(true);
            for (String line : text.split("\n")) {
                var zone = ZONE_LINE.matcher(line);
                if (!zone.matches()) continue;
                int count = zone.group(3).isEmpty() ? 0 : zone.group(3).split(";").length;
                if (cards(game.getPlayers().get(Integer.parseInt(zone.group(1))), ZONES.get(zone.group(2))).size() != count) throw new Refused("a card is missing in p" + zone.group(1) + zone.group(2));
            }
            finish(game, save, seats);
            game.setAge(GameStage.Play);
            game.getAction().checkStaticAbilities();
            // Nothing lends it again when the reason lies in something lost: it stays with who had it.
            for (Card card : places(game).values()) if (card.isInPlay() && card.getController() != card.getZone().getPlayer()) card.setController(card.getZone().getPlayer(), game.getNextTimestamp());
        } finally { game.getTriggerHandler().setSuppressAllTriggers(false); }
        game.copyLastState();
        for (Player player : game.getPlayers()) player.updateAllZonesForView();
    }

    private static List<Card> find(Map<String, Card> places, JsonObject json, String key) {
        var out = new ArrayList<Card>();
        if (json.has(key)) for (JsonElement place : json.getAsJsonArray(key)) out.add(Objects.requireNonNull(places.get(place.getAsString())));
        return out;
    }
    private static List<Player> players(List<Player> seats, JsonObject json, String key) {
        var out = new ArrayList<Player>();
        if (json.has(key)) for (JsonElement seat : json.getAsJsonArray(key)) out.add(seats.get(seat.getAsInt()));
        return out;
    }
    private static Player player(List<Player> seats, JsonObject json, String key) { int seat = number(json, key, -1); return seat < 0 ? null : seats.get(seat); }
    private static int number(JsonObject json, String key, int none) { return json.has(key) ? json.get(key).getAsInt() : none; }

    private static void finish(Game game, JsonObject save, List<Player> seats) {
        var places = places(game);
        var more = save.getAsJsonObject("cards");
        var json = save.getAsJsonObject("game");
        var table = new ArrayList<Card>();
        places.forEach((place, card) -> {
            var own = more.has(place) ? more.getAsJsonObject(place) : new JsonObject();
            if (card.isInPlay()) {
                table.add(card);
                if (!own.has("token")) card.setGamePieceType(GamePieceType.CARD);
                card.setCameUnderControlSinceLastUpkeep(own.has("arrived"));
                card.setStartedTheTurnUntapped(card.isUntapped());
            }
            // Forge takes a card named Meldweb Strider for a melded one.
            if (card.isBackSide() && card.getCurrentStateName() == CardStateName.Original) card.setBackSide(false);
            if (card.getType().isDungeon()) card.setGamePieceType(GamePieceType.DUNGEON);
            shape(card, own);
        });
        // Each permanent gets its age back before anything below asks for a later moment.
        var order = json.getAsJsonArray("order");
        var inOrder = new Card[table.size()];
        for (int i = 0; i < inOrder.length; i++) inOrder[order.get(i).getAsInt()] = table.get(i);
        for (String place : more.keySet()) if (places.get(place) != null) relations(game, seats, places, places.get(place), more.getAsJsonObject(place));
        for (Card card : inOrder) { long now = game.getNextTimestamp(); card.setGameTimestamp(now); card.setLayerTimestamp(now); }

        var ph = game.getPhaseHandler();
        var saved = save.getAsJsonArray("seats");
        for (int seat = 0; seat < seats.size(); seat++) seat(game, seats.get(seat), places, saved.get(seat).getAsJsonObject(), seats);
        for (int seat = 0; seat < seats.size(); seat++) damage(seats.get(seat), saved.get(seat).getAsJsonObject(), seats);
        game.setStartingPlayer(player(seats, json, "first"));
        set(PREVIOUS_TURN, ph, player(seats, json, "previous"));
        Player monarch = player(seats, json, "monarch"), initiative = player(seats, json, "initiative");
        if (monarch != null) { monarch.createMonarchEffect(null); game.setMonarch(monarch); game.setMonarchBeginTurn(monarch); }
        if (initiative != null) { initiative.createInitiativeEffect(null); game.setHasInitiative(initiative); }
        if (json.has("night")) game.setDayTime(json.get("night").getAsBoolean());
        if (json.has("cast")) for (JsonElement entry : json.getAsJsonArray("cast")) {
            Player by = seats.get(entry.getAsJsonArray().get(0).getAsInt());
            var paper = StaticData.instance().getCommonCards().getCard(entry.getAsJsonArray().get(1).getAsString());
            Card spell = paper == null ? new Card(game.nextCardId(), game) : Card.fromPaperCard(paper, by);
            spell.setOwner(by);
            if (paper == null) spell.setName(entry.getAsJsonArray().get(1).getAsString());
            game.getStack().getSpellsCastLastTurn().add(spell);
        }
        for (Player next : players(seats, json, "turns")) ((Collection<ExtraTurn>) get(EXTRA_TURNS, ph)).add(new ExtraTurn(next));
        for (Player player : game.getPlayers()) player.setExtraTurnCount(ph.getExtraTurnForPlayer(player));
    }

    /** What the card is: what it copies, and how it differs from its print. */
    private static void shape(Card card, JsonObject own) {
        if (own.has("copy")) {
            var cause = new SpellAbility.EmptySa(ApiType.Clone, card);
            long now = card.getGame().getNextTimestamp();
            card.addCloneState(CardFactory.getCloneStates(printed(own.get("copy").getAsString(), card.getOwner()), card, cause), now);
        }
        var state = card.getState(CardStateName.Original);
        if (own.has("name")) state.setName(own.get("name").getAsString());
        if (own.has("types")) state.setType(CardType.parse(own.get("types").getAsString(), false));
        if (own.has("color")) state.setColor(ColorSet.fromMask(own.get("color").getAsInt()));
        if (own.has("size")) { state.setBasePower(own.getAsJsonArray("size").get(0).getAsInt()); state.setBaseToughness(own.getAsJsonArray("size").get(1).getAsInt()); }
        if (own.has("gone")) for (JsonElement keyword : own.getAsJsonArray("gone")) state.removeIntrinsicKeyword(keyword.getAsString());
        if (own.has("gained")) for (JsonElement keyword : own.getAsJsonArray("gained")) state.addIntrinsicKeyword(keyword.getAsString(), true);
        if (own.has("image")) state.setImageKey(own.get("image").getAsString());
        if (own.has("marked")) card.setMarkedColors(ColorSet.fromMask(own.get("marked").getAsInt()));
        if (own.has("down")) {
            var by = new SpellAbility.EmptySa(own.get("down").getAsString().equals("Cloak") ? ApiType.Cloak : ApiType.Manifest, card);
            by.setCardState(card.getState(CardStateName.Original));
            if (by.getApi() == ApiType.Cloak) card.setCloaked(by); else card.setManifested(by);
        }
        if (own.has("bestowed")) card.animateBestow();
        card.updateStateForView();
    }

    /** What the card has to do with other cards and with the players. */
    private static void relations(Game game, List<Player> seats, Map<String, Card> places, Card card, JsonObject own) {
        if (own.has("on")) card.attachToEntity(Objects.requireNonNull(places.get(own.get("on").getAsString())), new SpellAbility.EmptySa(ApiType.Attach, card), true);
        if (own.has("phasedWith")) card.setDirectlyPhasedOut(false);
        if (own.has("harnessed")) card.setHarnessed(true);
        if (own.has("unearthed")) card.setUnearthed(true);
        if (own.has("tributed")) card.setTributed(true);
        for (Card other : find(places, own, "paired")) card.setPairedWith(other);
        for (Card other : find(places, own, "devoured")) card.addDevoured(other);
        if (own.has("player")) card.setChosenPlayer(player(seats, own, "player"));
        if (own.has("protector")) card.setProtectingPlayer(player(seats, own, "protector"));
        if (own.has("number")) card.setChosenNumber(own.get("number").getAsInt());
        if (own.has("direction")) card.setChosenDirection(Direction.valueOf(own.get("direction").getAsString()));
        if (own.has("evenOdd")) card.setChosenEvenOdd(EvenOdd.valueOf(own.get("evenOdd").getAsString()));
        if (own.has("mode")) card.setChosenMode(own.get("mode").getAsString());
        if (own.has("sector")) card.assignSector(own.get("sector").getAsString());
        if (own.has("noted")) for (JsonElement type : own.getAsJsonArray("noted")) card.addNotedType(type.getAsString());
        for (Player by : players(seats, own, "goaded")) {
            long now = game.getNextTimestamp();
            card.addGoad(now, by);
            game.getCleanup().addUntil(by, () -> card.removeGoad(now));
        }
        for (Player by : players(seats, own, "exerted")) ((PlayerCollection) get(EXERTED, card)).add(by);
        if (own.has("staysTapped")) card.addHiddenExtrinsicKeywords(game.getNextTimestamp(), 0, List.of(STAYS_TAPPED));
        if (own.has("used")) for (var entry : own.getAsJsonObject("used").entrySet()) {
            var ability = card.getSpellAbilities().get(Integer.parseInt(entry.getKey())).copy(card, card.getController(), false);
            ability.setOriginalAbility(card.getSpellAbilities().get(Integer.parseInt(entry.getKey())));
            for (int times = entry.getValue().getAsInt(); times > 0; times--) card.getAbilityActivatedThisGame().add(ability);
        }
        if (own.has("lent")) card.clearControllers();
        if (own.has("remembers")) for (JsonElement thing : own.getAsJsonArray("remembers")) {
            if (thing.getAsJsonPrimitive().isNumber()) { card.addRemembered(thing.getAsInt()); continue; }
            String text = thing.getAsString();
            if (text.startsWith("seat ")) card.addRemembered(seats.get(Integer.parseInt(text.substring(5))));
            else if (text.startsWith("text ")) card.addRemembered(text.substring(5));
            else card.addRemembered(Objects.requireNonNull(places.get(text)));
        }
        card.addImprintedCards(find(places, own, "imprinted"));
        if (own.has("chose")) card.setChosenCards(find(places, own, "chose"));
        for (Card with : find(places, own, "exiledWith")) { with.addExiledCard(card); card.setExiledWith(with); card.setExiledBy(with.getController()); }
        if (own.has("holds")) Holding.again(card, find(places, own, "holds"));
        if (own.has("plotted")) card.setPlotted(true);
        if (own.has("foretoldByEffect")) card.setForetoldCostByEffect(true);
        for (Player by : players(seats, own, "seenBy")) card.addMayLookFaceDownExile(by);
        if (own.has("room")) card.setCurrentRoom(own.get("room").getAsString());
        // As GameState does, which then empties the zone it has put this in.
        if (own.has("adventure")) again(card, "DB$ Effect | RememberObjects$ Self | StaticAbilities$ Play | ForgetOnMoved$ Exile | Duration$ Permanent");
        if (own.has("prepared")) again(card, "DB$ AlterAttribute | Defined$ Self | Attributes$ Prepared");
    }
    private static final Field EXERTED = field(Card.class, "exertedByPlayer");
    private static void again(Card card, String text) {
        var ability = AbilityFactory.getAbility(text, card);
        ability.setSVar("Play", "Mode$ Continuous | MayPlay$ True | EffectZone$ Command | Affected$ Card.IsRemembered+nonAdventure | AffectedZone$ Exile | Description$ You may cast the card.");
        ability.setActivatingPlayer(card.getController());
        ability.resolve();
    }

    private static void seat(Game game, Player player, Map<String, Card> places, JsonObject json, List<Player> seats) {
        for (int i = number(json, "turns", 0); i > 0; i--) player.incrementTurn();
        for (int i = number(json, "extraTurns", 0); i > 0; i--) player.incrementExtraTurnsPlayed();
        if (json.has("dungeons")) for (JsonElement dungeon : json.getAsJsonArray("dungeons")) {
            Card done = printed(dungeon.getAsString(), player);
            done.setGamePieceType(GamePieceType.DUNGEON);
            player.addCompletedDungeon(done);
        }
        if (json.has("counters")) for (var counter : json.getAsJsonObject("counters").entrySet()) player.setCounters(CounterType.getType(counter.getKey()), counter.getValue().getAsInt(), null, false);
        if (json.has("out")) return;
        if (player.getCounters(CounterEnumType.RAD) > 0) player.createRadiationEffect(null);
        if (json.has("commanders")) for (JsonElement entry : json.getAsJsonArray("commanders")) {
            var commander = entry.getAsJsonObject();
            Card card = commander.has("at") ? places.get(commander.get("at").getAsString()) : named(player, commander.get("name").getAsString());
            player.addCommander(card);
            for (int i = number(commander, "casts", 0); i > 0; i--) player.incCommanderCast(card);
        }
        player.setExtraTurn(json.has("extraTurn"));
        if (json.has("blessing")) player.setBlessing(true, null);
        if (json.has("story")) player.setEnduringStory(true, null);
        player.setSpellsCastLastTurn(number(json, "castLastTurn", 0)); player.setNumDrawnLastTurn(number(json, "drawnLastTurn", 0));
        player.setLifeLostLastTurn(number(json, "lifeLostLastTurn", 0)); player.setLandsPlayedMyLastTurn(number(json, "landsLastTurn", 0));
        set(LAST_TURN, player, number(json, "lastTurn", 0)); player.setBeenDealtCombatDamageSinceLastTurn(json.has("hit"));
        player.setAttackedPlayersMyLastTurn(players(seats, json, "attacked"));
        player.setLifeStartedThisTurnWith(player.getLife()); player.setLifeLostThisTurn(0); player.setLifeGainedThisTurn(0);
        player.setNumCardsInHandStartedThisTurnWith(player.getCardsIn(ZoneType.Hand).size());
    }
    private static final Field LAST_TURN = field(Player.class, "lastTurnNr");
    private static Card named(Player owner, String name) { return Card.fromPaperCard(Objects.requireNonNull(MatchSession.resolveCard(name)), owner); }
    /** After every seat has its commanders. One whose owner is out only counts for what the table shows. */
    private static void damage(Player player, JsonObject json, List<Player> seats) {
        if (!json.has("damage")) return;
        for (JsonElement entry : json.getAsJsonArray("damage")) {
            var hit = entry.getAsJsonArray();
            Player owner = seats.get(hit.get(0).getAsInt());
            String name = hit.get(1).getAsString();
            Card commander = owner.getCommanders().stream().filter(card -> card.getPaperCard().getName().equals(name)).findFirst().orElseGet(() -> named(owner, name));
            player.addCommanderDamage(commander, hit.get(2).getAsInt());
        }
    }

    // ---------- Forge's turn loop ----------

    private static final Method BEGIN_PHASE;
    static {
        try { BEGIN_PHASE = PhaseHandler.class.getDeclaredMethod("onPhaseBegin"); BEGIN_PHASE.setAccessible(true); }
        catch (NoSuchMethodException renamed) { throw new ExceptionInInitializerError(renamed); }
    }
    /** Plays a loaded game to its end: begins the step the save was taken before, as Forge's loop does between two steps. */
    static void play(Game game) {
        var ph = game.getPhaseHandler();
        ph.setPriority(ph.getPlayerTurn());
        ph.onStackResolved();
        try { BEGIN_PHASE.invoke(ph); }
        catch (java.lang.reflect.InvocationTargetException failed) {
            if (failed.getCause() instanceof RuntimeException broken) throw broken;
            throw new IllegalStateException(failed.getCause());
        } catch (IllegalAccessException closed) { throw new IllegalStateException(closed); }
        ph.mainGameLoop();
        if (game.getAge() == GameStage.RestartedByKarn) game.getAction().startGame(null);
    }

    private static Field field(Class<?> type, String name) {
        try { Field field = type.getDeclaredField(name); field.setAccessible(true); return field; }
        catch (NoSuchFieldException renamed) { throw new ExceptionInInitializerError(renamed); }
    }
    private static Object get(Field field, Object from) { try { return field.get(from); } catch (IllegalAccessException closed) { throw new IllegalStateException(closed); } }
    private static void set(Field field, Object on, Object value) { try { field.set(on, value); } catch (IllegalAccessException closed) { throw new IllegalStateException(closed); } }
}
