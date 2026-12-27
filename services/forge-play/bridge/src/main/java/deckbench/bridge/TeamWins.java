// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.player.PlayerOutcome;
import java.util.ArrayList;

/**
 * "You win the game" wins it for the whole team (Approach of the Second Sun, Thassa's Oracle, Felidar Sovereign). Forge keeps
 * a team together in a win only in Two-Headed Giant: at a Team-Up table its state-based check makes everyone but the winner
 * lose, the teammate included, and the teammate's cards leave the game. So as soon as a spell or ability resolves with a
 * winner, the game ends here with only the opposing team out, before Forge's check runs.
 */
final class TeamWins {
    private TeamWins() {}

    /** Ends the game for the winner's team when a player has won by an effect. True when it did. */
    static boolean settle(Game game) {
        if (game.isGameOver()) return false;
        Player winner = null;
        for (Player p : game.getPlayers()) if (p.hasWon()) { winner = p; break; }
        if (winner == null) return false;
        String source = winner.getOutcome().altWinSourceName;
        var losers = new ArrayList<Player>();
        for (Player p : game.getPlayers()) {
            if (p.sameTeam(winner)) continue;
            // An opponent's win is not replaceable (CR 104.3e): the loss always applies.
            if (p.loseConditionMet(GameLossReason.OpponentWon, source)) losers.add(p);
        }
        for (Player p : losers) game.onPlayerLost(p);
        game.setGameOver(GameEndReason.WinsGameSpellEffect);
        game.getStack().clearSimultaneousStack();
        return true;
    }

    /**
     * A win Forge settled itself (one not ending a spell or ability, such as Laboratory Maniac's draw) leaves the winner's
     * teammates marked lost to their own teammate: they won.
     */
    static void restore(Game game) {
        for (Player winner : game.getRegisteredPlayers()) {
            var outcome = winner.getOutcome();
            if (outcome == null || outcome.lossState != null || outcome.altWinSourceName == null) continue;
            for (Player mate : game.getRegisteredPlayers()) {
                var lost = mate.getOutcome();
                if (mate == winner || !mate.sameTeam(winner) || lost == null || lost.lossState != GameLossReason.OpponentWon) continue;
                mate.getStats().setOutcome(PlayerOutcome.altWin(outcome.altWinSourceName));
                mate.setHasLost(false);
            }
        }
    }
}
