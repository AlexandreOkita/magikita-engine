// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Forge's AI wired to the table. The bridge's own bots are exactly this; an agent extends it and overrides the decisions it
 * wants to take, and every other one stays with Forge's AI. The deck's plan corrects the small choices ({@link PlanChoices});
 * an agent that does not extend this class calls the same {@link PlanChoices} from its own controller.
 */
public class BotController extends PlayerControllerAi {
    protected final BotAgent.Table table;
    protected final PlanChoices plan;
    public BotController(Game game, Player player, LobbyPlayerAi lobby, BotAgent.Table table) {
        super(game, player, lobby);
        this.table = table;
        this.plan = new PlanChoices(table.plan(), table.seat(), game);
    }
    // Forge's own draw only picks who is asked here; the Team-Up procedure already decided the answer.
    @Override public Player chooseStartingPlayer(boolean isFirstGame) { return table.startingPlayer(); }
    @Override public boolean mulliganKeepHand(Player first, int cardsToReturn) {
        return table.keepHand(() -> plan.keep(getPlayer(), cardsToReturn, super.mulliganKeepHand(first, cardsToReturn)));
    }
    @Override public boolean playChosenSpellAbility(SpellAbility sa) {
        table.casting(sa);
        try { return super.playChosenSpellAbility(sa); }
        finally { table.casting(null); }
    }
    @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect replacement, SpellAbility effect, GameEntity affected, String question) {
        table.replacing(effect);
        return super.confirmReplacementEffect(replacement, effect, affected, question);
    }
    // A play the plan holds back is passed instead: Forge's AI is asked again at its next priority.
    @Override public List<SpellAbility> chooseSpellAbilityToPlay() {
        var chosen = super.chooseSpellAbilityToPlay();
        if (chosen != null && !chosen.isEmpty() && plan.holds(getPlayer(), chosen.get(0))) { plan.held++; return null; }
        return chosen;
    }
    @Override public void declareAttackers(Player attacker, Combat combat) {
        super.declareAttackers(attacker, combat);
        plan.attack(getPlayer(), combat);
    }
    @Override public boolean chooseTargetsFor(SpellAbility ability) {
        boolean chosen = super.chooseTargetsFor(ability);
        if (chosen) plan.retarget(getPlayer(), ability);
        return chosen;
    }
    @Override public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> options, DelayedReveal reveal, SpellAbility sa, String title,
                                                                         boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        return plan.entity(getPlayer(), options, super.chooseSingleEntityForEffect(options, reveal, sa, title, isOptional, targetedPlayer, params), sa);
    }
    @Override public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                                       DelayedReveal reveal, String prompt, boolean isOptional, Player decider) {
        var answer = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, reveal, prompt, isOptional, decider);
        return plan.fetch(getPlayer(), fetchList, answer, destination, origin);
    }
    @Override public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max,
                                                        DelayedReveal reveal, String prompt, Player decider) {
        var answer = super.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, reveal, prompt, decider);
        return plan.fetchAll(getPlayer(), fetchList, answer, destination, origin);
    }
    @Override public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional,
                                                             Map<String, Object> params) {
        var answer = super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        if (answer == null || sourceList == null) return answer;
        return new CardCollection(plan.fetchAll(getPlayer(), new ArrayList<>(sourceList), new ArrayList<>(answer), PlanChoices.destination(sa), null));
    }
    @Override public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
        var answer = super.choosePermanentsToSacrifice(sa, min, max, valid, message);
        return answer == null ? null : new CardCollection(plan.giveUp(getPlayer(), valid, answer, "sacrifices"));
    }
    @Override public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection valid, int min, int max, CardCollectionView visible) {
        var answer = super.chooseCardsToDiscardFrom(p, sa, valid, min, max, visible);
        return answer == null || p != getPlayer() ? answer : new CardCollection(plan.giveUp(getPlayer(), valid, answer, "discards"));
    }
    @Override public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        var answer = super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        return answer == null ? null : new CardCollection(plan.giveUp(getPlayer(), getPlayer().getCardsIn(ZoneType.Hand), answer, "discards"));
    }
}
