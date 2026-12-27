// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;
import java.util.*;

/**
 * What a player can pay for because mana may be spent as though it were another color: a card stolen with Gonti or Siphon
 * Insight, any spell with Chromatic Orrery out. Forge's scan of what a player can use misses these. It lends the player an
 * AI controller while it looks, and Forge's payment check takes any lent controller to mean the conversion is already in
 * place, so it asks for the printed colors (or answers with whatever conversion the last payment left behind).
 */
final class ConvertedMana {
    private ConvertedMana() {}

    /** The ids of these cards that have something to use, paid with converted mana. Leaves the player's mana pool unconverted. */
    static Set<Integer> usable(Player player, Collection<Card> cards) {
        var statics = statics(player);
        var result = new HashSet<Integer>();
        // The AI controller answers what a cost asks along the way, which would otherwise be put to the player.
        player.runWithController(() -> {
            for (var card : cards)
                for (var ability : card.getAllPossibleAbilities(player, true))
                    if (!ability.isManaAbility() && pays(ability, player, statics) && ComputerUtilAbility.isFullyTargetable(ability)) { result.add(card.getId()); break; }
        }, new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
        return result;
    }
    /** Whether mana pays for this once converted; false when nothing converts it. Call with an AI controller lent to the player. */
    static boolean pays(SpellAbility ability, Player player, List<StaticAbility> statics) {
        var cost = ability.getPayCosts();
        if (cost == null || !cost.hasManaCost()) return false;
        var pool = player.getManaPool();
        pool.restoreColorReplacements();
        try { return convert(ability, player, statics) && ComputerUtilMana.canPayManaCost(ability, player, 0, false); }
        finally { pool.restoreColorReplacements(); }
    }
    /** The abilities in play that convert mana, such as Mycosynth Lattice's. */
    static List<StaticAbility> statics(Player player) {
        var result = new ArrayList<StaticAbility>();
        for (var card : player.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES))
            for (var ability : card.getStaticAbilities()) if (ability.checkConditions(StaticAbilityMode.ManaConvert)) result.add(ability);
        return result;
    }
    /** The same conversions as ComputerUtilMana.payManaCost. An optional one (North Star) counts, without asking or using it. */
    private static boolean convert(SpellAbility ability, Player player, List<StaticAbility> statics) {
        var pool = player.getManaPool();
        var option = ability.getMayPlayOption();
        boolean changed = ability.isSpell() && option != null && option.applyManaConvert(pool);
        var grantor = ability.getGrantorStatic();
        if (ability.isActivatedAbility() && grantor != null && grantor.hasParam("ManaConversion")) {
            AbilityUtils.applyManaColorConversion(pool, grantor.getParam("ManaConversion"));
            changed = true;
        }
        if (ability.hasParam("ManaConversion")) {
            AbilityUtils.applyManaColorConversion(pool, ability.getParam("ManaConversion"));
            changed = true;
        }
        if (statics.isEmpty()) return changed;
        var host = asCast(ability, player);
        for (var each : statics)
            if (each.matchesValidParam("ValidPlayer", player) && each.matchesValidParam("ValidCard", host) && each.matchesValidParam("ValidSA", ability)) {
                AbilityUtils.applyManaColorConversion(pool, each.getParam("ManaConversion"));
                changed = true;
            }
        return changed;
    }
    /**
     * The card as it will be while its spell is paid for: face up, and controlled by who casts it. Nathan Drake converts mana
     * for cards you control but don't own, and a stolen card in exile is still its owner's until it is cast.
     */
    private static Card asCast(SpellAbility ability, Player player) {
        var host = ability.getHostCard();
        if (!ability.isSpell()) return host;
        var other = ability.getAlternateHost(host);
        var cast = other == null ? host : other;
        if (cast.getController() == player) return cast;
        if (!cast.isLKI()) cast = CardCopyService.getLKICopy(cast);
        cast.setController(player, 0);
        return cast;
    }
}
