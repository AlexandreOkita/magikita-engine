package forge.game.staticability;

import forge.game.card.Card;
import forge.game.combat.CombatUtil;
import forge.game.card.CardCollection;

public class StaticAbilityAssignNoCombatDamage {

    public static boolean assignNoCombatDamage(final Card card) {
        CardCollection list = new CardCollection(CombatUtil.staticSources(card.getGame()));
        list.add(card);
        for (final Card ca : list) {
            if (ca.getCurrentState().firstApplicableStatic(StaticAbilityMode.AssignNoCombatDamage,
                    stAb -> applyAssignNoCombatDamage(stAb, card)) != null) {
                return true;
            }
        }
        return false;
    }

    public static boolean applyAssignNoCombatDamage(final StaticAbility stAb, final Card card) {
        if (!stAb.matchesValidParam("ValidCard", card)) {
            return false;
        }
        return true;
    }

}
