package rl.play;

import deckbench.bridge.HeadlessPlatform;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;

import java.util.List;

/** Run with the rebuilt bridge. Pass --stock after the asset path for older engines. */
public final class ChoiceRollbackTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        HeadlessPlatform.initialize(args[0]);
        boolean reuse = args.length == 1;
        var game = new Match(new GameRules(GameType.Commander), List.of(), "siblings").createGame();
        var player = new Player("first", game, 1);
        game.getPlayers().add(player);
        int life = player.getLife();
        var group = new Look1.Siblings();
        var first = group.capture(game);
        check(first.problems.isEmpty(), "capture");
        player.setLife(life + 1, null);
        check(first.restore() && player.getLife() == life, "first rollback");
        var second = group.capture(game);
        check((first == second) == reuse, "unchanged sibling");
        player.setLife(life + 2, null);
        var updated = group.capture(game);
        check(updated != second, "changed sibling reused an old root");
        player.setLife(life + 3, null);
        check(updated.restore() && player.getLife() == life + 2, "updated rollback");
        check(group.capture(game) != new Look1.Siblings().capture(game), "snapshot escaped its group");
        System.out.println("Choice rollback checks passed");
    }
}
