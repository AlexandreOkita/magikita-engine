// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.gamemodes.match.input.InputSelectEntitiesFromList;
import forge.player.PlayerControllerHuman;
import forge.util.collect.FCollectionView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Forge's proliferate choice, opened with the permanents of the player's team already picked, so confirming at once does what
 * is nearly always wanted. The second button clears the picks and brings them back.
 */
final class ProliferateInput<T extends GameEntity> extends InputSelectEntitiesFromList<T> {
    private static final long serialVersionUID = 1L;
    /** The labels the table reads (components/play/TableView.tsx). */
    static final String CLEAR = "Clear", TEAM = "Pick my team";
    /** Counters that hurt their permanent; the same list as lib/play/counterLook.ts and counters.ts. */
    private static final Pattern HARMFUL = Pattern.compile("^(?:[-−].*|stun|finality|time|doom|bounty|depletion|ice|slime)$", Pattern.CASE_INSENSITIVE);
    private final List<T> usual = new ArrayList<>();

    ProliferateInput(PlayerControllerHuman controller, int min, int max, FCollectionView<T> options, SpellAbility sa) {
        super(controller, min, max, options, sa);
        for (T option : options) if (option instanceof Card card && helped(card, controller.getPlayer())) usual.add(option);
        selected.addAll(usual);
    }
    /** A permanent of the player's team with any counter that helps it. Players are never picked beforehand. */
    static boolean helped(Card card, Player chooser) {
        return !card.getController().isOpponentOf(chooser)
            && card.getCounters().elementSet().stream().anyMatch(type -> !HARMFUL.matcher(type.getName().trim()).matches());
    }
    private boolean usualPicked() { return new HashSet<>(selected).equals(new HashSet<>(usual)); }
    /** Forge confirms by itself once everything is picked; here only the button does. */
    @Override protected boolean hasAllTargets() { return false; }
    @Override public void showMessage() {
        super.showMessage();
        // With nothing usual to pick, or only that picked, the button clears; otherwise it goes back to the team.
        boolean clears = usual.isEmpty() || usualPicked();
        getController().getGui().updateButtons(getOwner(), "OK", clears ? CLEAR : TEAM, true, !clears || !selected.isEmpty(), true);
    }
    @Override protected void onCancel() {
        boolean clears = usual.isEmpty() || usualPicked();
        selected.clear();
        if (!clears) selected.addAll(usual);
        showSelection();
        refresh();
    }
}
