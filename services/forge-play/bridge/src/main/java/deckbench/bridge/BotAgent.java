// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import java.util.function.BooleanSupplier;

/**
 * Plays the bot seats of a match in place of Forge's own AI. Name an implementation in {@code FORGE_BOT_AGENT}
 * ({@code package.Class} or {@code package.Class:argument}) and put its classes on the bridge's classpath; without it,
 * bots are Forge's AI as before. The class needs a public constructor taking one String (the argument, or null) or none.
 *
 * The agent is asked once for each bot seat, on the real game only: the copies Forge's AI makes to look ahead keep Forge's
 * AI. A controller that plays lines in the live game and undoes them must do so inside {@link Table#unseen}: the table
 * publishes every engine event as it happens.
 */
public interface BotAgent {
    /** The controller for one bot seat, or null to leave that seat to Forge's AI. Extending {@link BotController} covers what the table needs. */
    PlayerController controller(Game game, Player player, LobbyPlayerAi lobby, Table table);

    /**
     * [PAR 11-27] Idle time: the human at {@code seat} holds priority and the engine waits for them. An agent may search the
     * bots' next decisions in the live game now, taking everything back, and must return promptly once {@code stop} is true.
     * Called inside the table's unseen section, on the thread that waits for the human, while the engine thread is parked.
     */
    default void ponder(Game game, int seat, java.util.function.BooleanSupplier stop) { }

    /** What the table needs from every bot controller, whatever decides for it. */
    interface Table {
        /** The seat this controller plays, 0 to 3. Seats 0 and 2 are one team. */
        int seat();
        /** The answer {@code chooseStartingPlayer} must give: the Team-Up start procedure already decided it. */
        Player startingPlayer();
        /** Wraps {@code mulliganKeepHand}, so every player sees who is still deciding. */
        boolean keepHand(BooleanSupplier ask);
        /** The spell or ability being played: set it before {@code playChosenSpellAbility} and back to null after, so a failing card is named. */
        void casting(SpellAbility ability);
        /** A replacement this seat is asked about, from {@code confirmReplacementEffect}: a commander about to go to the command zone instead is shown struck. */
        default void replacing(SpellAbility effect) {}
        /**
         * Runs a search that tries plays in the live game and takes every one of them back before it returns. Meanwhile the
         * table shows what it showed before: no event, sound, pacing or reading time, and no call to a human's GUI. Call it on
         * the engine thread, from a decision of this seat. A search that leaves the game changed has corrupted the match.
         */
        <T> T unseen(java.util.function.Supplier<T> search);
        /** The plan of this seat's deck, or null: {@link PlanChoices} reads it. */
        default DeckPlan plan() { return null; }
        /**
         * [FEAT2 11-27] -Dplay.ponder.holds=true: the table's pacing hold after a bot's cast / attack / block / land / resolution is
         * not slept inside the engine event; it is kept as a deadline. The bot's next decision searches during it and calls this
         * when done: it sleeps only what is left of the hold. Default: nothing.
         */
        default void settleHold() { }
        /** [HOLD 11-27] -Dplay.ponder.read=true: acting = the decision plays something the table will show (not a pass, an empty attack or block). */
        default void settleHold(boolean acting) { settleHold(); }
    }

    /** The agent {@code FORGE_BOT_AGENT} names, defaulting to {@code rl.play.TabAgent:mode=full} unless set to {@code none}/{@code forge}. */
    static final String DEFAULT_AGENT = "rl.play.TabAgent:mode=full";
    static BotAgent fromEnvironment() {
        String spec = System.getenv("FORGE_BOT_AGENT");
        if (spec == null || spec.isBlank()) spec = DEFAULT_AGENT;
        else spec = spec.trim();
        return spec.equalsIgnoreCase("none") || spec.equalsIgnoreCase("forge") ? null : load(spec);
    }

    static BotAgent load(String spec) {
        int split = spec.indexOf(':');
        String name = split < 0 ? spec : spec.substring(0, split), argument = split < 0 ? null : spec.substring(split + 1);
        try {
            Class<?> type = Class.forName(name);
            try { return (BotAgent) type.getConstructor(String.class).newInstance(argument); }
            catch (NoSuchMethodException plain) { return (BotAgent) type.getConstructor().newInstance(); }
        } catch (ReflectiveOperationException | ClassCastException error) {
            throw new IllegalArgumentException("FORGE_BOT_AGENT does not name a usable BotAgent: " + spec, error);
        }
    }
}
