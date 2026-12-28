// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import com.google.gson.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Card pictures for one seat's view. The site hands each seat's art over when the match starts; a view only carries the
 * pictures of names that seat can already read, so the art never tells anyone what is in another deck.
 */
final class TableArt {
    record Art(String small, String normal) {}
    /**
     * One seat's art, with the parts Forge names on their own (see half) looked up ahead: every open stream builds its view ten
     * times a second, and splitting each card's name for each string of it kept a one-CPU machine half busy (2026-12-25).
     */
    record Deck(Map<String, Art> art, Map<String, Art> halves) {}
    static Deck index(Map<String, Art> art) {
        if (art == null) return new Deck(Map.of(), Map.of());
        var halves = new HashMap<String, Art>();
        for (var entry : art.entrySet()) {
            if (usable(entry.getValue()) == null) continue;
            String[] parts = entry.getKey().split(" // ");
            for (int i = 1; i < parts.length; i++) halves.putIfAbsent(parts[i], entry.getValue());
        }
        return new Deck(art, halves);
    }
    private TableArt() {}
    private static final List<String> ZONES = List.of("Hand", "Library", "Battlefield", "Graveyard", "Exile", "Command");
    /** Forge's one-card scry and surveil questions name their card only inside the prompt. */
    private static final Pattern PEEK = Pattern.compile("^Put (.+?) on the top (or bottom of your library|of library or graveyard)\\?");

    /**
     * Adds `images` and per-card `art` keys, in the shape the table already draws: a name alone resolves to the viewer's own
     * art (choices only carry a name), and a card on another seat whose deck shows another printing gets a key of its own.
     */
    static void decorate(JsonObject view, int viewer, List<Deck> art) {
        if (art.stream().allMatch(deck -> deck.art().isEmpty())) return;
        var visible = new HashSet<String>();
        strings(view, visible);
        if (view.has("decision") && view.get("decision").isJsonObject()) {
            var prompt = view.getAsJsonObject("decision").get("prompt");
            if (prompt != null && prompt.isJsonPrimitive()) {
                var peek = PEEK.matcher(prompt.getAsString());
                if (peek.find()) visible.add(peek.group(1));
            }
        }
        // A double-faced card turned over names its back face; only the card itself says so, a choice carries the name alone.
        var backs = new HashSet<String>();
        if (view.has("players")) for (var entry : view.getAsJsonArray("players")) {
            var player = entry.getAsJsonObject();
            for (String zone : ZONES) if (player.has(zone)) for (var card : player.getAsJsonObject(zone).getAsJsonArray("cards")) backs(card.getAsJsonObject(), backs);
        }
        if (view.has("stack")) for (var entry : view.getAsJsonArray("stack")) backs(entry.getAsJsonObject(), backs);
        var images = new JsonObject();
        for (String name : visible) {
            Art picture = pick(art, viewer, name, backs.contains(name));
            if (picture != null) images.add(name, json(picture));
        }
        if (view.has("players")) for (var entry : view.getAsJsonArray("players")) {
            var player = entry.getAsJsonObject();
            int seat = player.get("seat").getAsInt();
            for (String zone : ZONES) {
                if (!player.has(zone)) continue;
                for (var card : player.getAsJsonObject(zone).getAsJsonArray("cards")) keyed(card.getAsJsonObject(), seat, art, images);
            }
        }
        if (view.has("stack")) for (var entry : view.getAsJsonArray("stack")) {
            var item = entry.getAsJsonObject();
            if (item.has("seat")) keyed(item, item.get("seat").getAsInt(), art, images);
        }
        view.add("images", images);
    }
    private static void backs(JsonObject item, Set<String> out) {
        if (back(item) && item.has("name")) out.add(item.get("name").getAsString());
    }
    private static boolean back(JsonObject item) {
        return item.has("back") && item.get("back").getAsBoolean();
    }
    private static Art pick(List<Deck> art, int viewer, String name, boolean back) {
        Art own = at(art, viewer, name, back);
        if (own != null) return own;
        for (int seat = 0; seat < art.size(); seat++) { Art other = at(art, seat, name, back); if (other != null) return other; }
        return null;
    }
    private static Art at(List<Deck> art, int seat, String name, boolean back) {
        if (seat < 0 || seat >= art.size()) return null;
        Art picture = usable(art.get(seat).art().get(name));
        return picture != null ? picture : half(art.get(seat), name, back);
    }
    private static Art usable(Art picture) {
        return picture == null || picture.normal() == null && picture.small() == null ? null : picture;
    }
    /**
     * A part Forge names on its own (an adventure, a prepared spell, a split half, a double-faced card's back) shows the
     * card it belongs to, found by its full "Front // Back" name. One picture holds every part but a double-faced card's
     * back, which Scryfall keeps beside the front under /back/.
     */
    static Art half(Deck deck, String name, boolean back) {
        Art whole = deck.halves().get(name);
        return whole == null || !back ? whole : new Art(turned(whole.small()), turned(whole.normal()));
    }
    private static String turned(String url) {
        return url == null ? null : url.replace("/front/", "/back/");
    }
    private static void keyed(JsonObject item, int seat, List<Deck> art, JsonObject images) {
        if (!item.has("name")) return;
        String name = item.get("name").getAsString();
        Art own = at(art, seat, name, back(item));
        if (own == null) return;
        var shared = images.has(name) ? images.getAsJsonObject(name) : null;
        if (shared != null && Objects.equals(own.normal(), shared.has("normal") ? shared.get("normal").getAsString() : null)) return;
        String key = seat + "|" + name;
        images.add(key, json(own));
        item.addProperty("art", key);
    }
    private static JsonObject json(Art art) {
        var out = new JsonObject();
        if (art.small() != null) out.addProperty("small", art.small());
        if (art.normal() != null) out.addProperty("normal", art.normal());
        return out;
    }
    /** Every string this seat's view holds: names in zones, on the stack, in choices, notices and reveals. */
    private static void strings(JsonElement element, Set<String> out) {
        if (element == null || element.isJsonNull()) return;
        if (element.isJsonPrimitive()) { if (element.getAsJsonPrimitive().isString()) out.add(element.getAsString()); return; }
        if (element.isJsonArray()) { for (var item : element.getAsJsonArray()) strings(item, out); return; }
        for (var entry : element.getAsJsonObject().entrySet()) if (!entry.getKey().equals("log")) strings(entry.getValue(), out);
    }
}
