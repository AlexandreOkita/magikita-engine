package forge.game.staticability;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.CombatUtil;

public class StaticAbilityCombatDamageToughness {

    public static boolean combatDamageToughness(final Card card)  {
        final Game game = card.getGame();
        for (final Card ca : CombatUtil.staticSources(game)) {
            if (ca.getCurrentState().firstApplicableStatic(StaticAbilityMode.CombatDamageToughness,
                    stAb -> applyCombatDamageToughnessAbility(stAb, card)) != null) {
                return true;
            }
        }
        return false;
    }

    public static boolean applyCombatDamageToughnessAbility(final StaticAbility stAb, final Card card) {
        if (!stAb.matchesValidParam("ValidCard", card)) {
            return false;
        }
        return true;
    }
}
