// SPDX-License-Identifier: GPL-3.0-or-later
package rl.play;

import forge.game.Game;
import forge.game.player.Player;
import java.util.function.Consumer;

/**
 * Every top-level decision of the lab's bot with its time, for the bot benchmark ({@code deckbench.bridge.BotBench}). Nothing
 * listens during a normal match: the bridge never sets a sink.
 */
public final class Timings {
    /**
     * One decision. seat: 0 to 3. type: PRIORITY, ATTACK, BLOCK, TARGET... options: how many answers it had. permanents: on the
     * whole battlefield when it was asked. cut: the search budget (dms) stopped work before every candidate had a line.
     * fallback: the search ran over the watchdog limit and the step model answered instead. game: the game it was asked in.
     */
    public record Entry(Game game, int seat, int turn, String type, int options, int permanents, long ns, boolean cut, boolean fallback, String by) {}

    private static volatile Consumer<Entry> sink;
    public static void listen(Consumer<Entry> to) { sink = to; }

    static void record(Player me, Game game, Decision d, long ns, long cutDecisionsBefore, boolean fallback, String by) {
        final Consumer<Entry> to = sink;
        if (to == null) { return; }
        try {
            to.accept(new Entry(game, game.getRegisteredPlayers().indexOf(me), game.getPhaseHandler().getTurn(), d.type, d.opts.size(),
                game.getCardsIn(forge.game.zone.ZoneType.Battlefield).size(), ns, Lines.DEC_CUT.get(1) > cutDecisionsBefore, fallback, by));
        } catch (RuntimeException e) { /* a benchmark must never break a decision */ }
    }

    private Timings() {}
}
