// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import java.util.LinkedHashSet;
import java.util.regex.Pattern;

/**
 * What a seat reads when a card has someone choose a player. Forge says only who was picked, which tells nothing apart on
 * a card that picks several (Gluntch, the Bestower), and picks the last one standing without asking or saying so.
 */
final class PlayerPick {
    private PlayerPick() {}
    /** "Choose a second player to draw two cards (...)": the purpose is in the question the card asks. */
    private static final Pattern PURPOSE = Pattern.compile("^Choose an? (?:\\w+ )?(?:player|opponent) to (.+?)\\.?(?: \\(.*\\))?$");

    /** Null when the card's question does not say what the choice is for, and Forge's own words have to do. */
    static String told(SpellAbility sa, Player viewer) {
        if (sa == null || sa.getApi() != ApiType.ChoosePlayer || sa.hasParam("Secretly") || sa.hasParam("Protect") || sa.hasParam("Random")) return null;
        Player chooser = sa.getActivatingPlayer(), chosen = sa.getHostCard().getChosenPlayer();
        var purpose = PURPOSE.matcher(sa.getParamOrDefault("ChoiceTitle", "").trim());
        if (chooser == null || chosen == null || !purpose.matches()) return null;
        // The chosen player may have left the candidates by now, being remembered as taken.
        var candidates = new LinkedHashSet<Player>(sa.hasParam("Choices") ? AbilityUtils.getDefinedPlayers(sa.getHostCard(), sa.getParam("Choices"), sa) : chooser.getGame().getPlayers());
        candidates.add(chosen);
        if (candidates.size() == 1) return (chosen == viewer ? "You were" : chosen.getName() + " was") + " the only player left to " + purpose.group(1);
        String whom = chosen == chooser ? (chooser == viewer ? "yourself" : "themselves") : chosen == viewer ? "you" : chosen.getName();
        return (chooser == viewer ? "You" : chooser.getName()) + " chose " + whom + " to " + purpose.group(1);
    }
}
