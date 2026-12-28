// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import java.util.List;

/**
 * The smallest agent, and the example to copy: a bot that never plays a card and never attacks. Forge's AI still answers
 * everything else, such as blocks and discards. Useful for goldfishing a list: {@code FORGE_BOT_AGENT=deckbench.bridge.GoldfishBot}.
 */
public final class GoldfishBot implements BotAgent {
    @Override public PlayerController controller(Game game, Player player, LobbyPlayerAi lobby, Table table) {
        return new BotController(game, player, lobby, table) {
            @Override public List<SpellAbility> chooseSpellAbilityToPlay() { return null; }
            @Override public void declareAttackers(Player attacker, forge.game.combat.Combat combat) { }
        };
    }
}
