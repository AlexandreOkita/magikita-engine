// SPDX-License-Identifier: GPL-3.0-or-later
package rl.play;

import deckbench.bridge.BotAgent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/** The project's bot on the engine's one thread. In rl.play for what the bot keeps to its package. */
public final class BrowserBot {
    private BrowserBot() {}
    /** The bot's settings for a game here; call it before anything else of the bot loads, because it reads them once. */
    public static void settings() {
        // The search runs slower here than on the server: a big decision gets half its 6 seconds, so that no turn drags.
        System.setProperty("play.extra", BotConfig.CURRENT.playExtra() + "+dms=3000");
        // Both need a second thread: the one that ends a search from outside, and the search while the player thinks.
        System.setProperty("play.watch.ms", "0");
        System.setProperty("play.ponder", "0");
    }

    /** The bot with its models read, or an error: with a file missing, most of it would play on, only worse. */
    public static BotAgent load() throws IOException {
        var agent = new TabAgent("mode=full");
        // The rest is otherwise read when it is first needed.
        Act2.tab(); Act2.ktab(); Act2.ptab();
        if (new Tab(TabAgent.usable(TabAgent.fullKeys())).cmdMullModel == null || DeltaRanker.ACTIVE == null || Feat.ratings().isEmpty() || Pod.classTab().isEmpty())
            throw new IOException("The bot's models are incomplete.");
        // The big files are in memory twice now, and are not read again. The small ones are, at every game.
        var models = Path.of("data/models");
        for (String read : new String[] {"card_embeddings.tsv", "step_action_model.txt", "card_tables/card_table.bin", "card_tables/keyword_table.bin"})
            Files.deleteIfExists(models.resolve(read));
        return agent;
    }

    private static long work;
    /**
     * Every decision with the search it took, to hold one engine to another. It repeats exactly only with play.budget.events,
     * which counts a decision's time in work.
     */
    public static void trace(Consumer<String> to) {
        Timings.listen(e -> {
            long now = Lines.WORK.get();
            to.accept("DECISION seat " + e.seat() + ", turn " + e.turn() + ", " + e.type() + ", " + e.options() + " options, " + e.permanents() + " permanents, work " + (now - work));
            work = now;
        });
    }
}
