package forge.game.staticability;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.CombatUtil;

public class StaticAbilityCombatDamageNegatePower {
    public static boolean combatDamageNegatePower(final Card card)  {
        final Game game = card.getGame();
        for (final Card ca : CombatUtil.staticSources(game)) {
            if (ca.getCurrentState().firstApplicableStatic(StaticAbilityMode.CombatDamageNegatePower,
                    stAb -> applyCombatDamageNegatePowerAbility(stAb, card)) != null) {
                return true;
            }
        }
        return false;
    }

    public static boolean applyCombatDamageNegatePowerAbility(final StaticAbility stAb, final Card card) {
        if (!stAb.matchesValidParam("ValidCard", card)) {
            return false;
        }
        return true;
    }

}
