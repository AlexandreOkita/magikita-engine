package rl.play;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilCard;
import forge.ai.ComputerUtilCost;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.spellability.TargetChoices;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.CharmEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.Spell;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollection;
import forge.util.collect.FCollectionView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.tuple.ImmutablePair;

/**
 * Base controller for policy seats (RlController) and rollout seats (Lines): deterministic fallback implementations for
 * Forge engine callbacks and pure numerical evaluators (massNet, extraDrawRate, sweepN) exposed as model features.
 */
class OurAi extends PlayerControllerAi {
    public OurAi(Game game, Player p, LobbyPlayer lp) { super(game, p, lp); }

    static int val(Card c) {
        if (c == null) { return 0; }
        if (c.isCreature()) { return ComputerUtilCard.evaluateCreature(c); }
        if (c.isToken()) { return 20; }
        if (c.isPlaneswalker()) { return 160 + 40 * c.getCMC() + 25 * c.getCurrentLoyalty(); }
        return 100 + 40 * c.getCMC() + (c.isLand() ? 0 : 50);
    }
    static Card best(Iterable<Card> cs) { Card b = null; for (Card c : cs) { if (b == null || val(c) > val(b)) { b = c; } } return b; }
    static Card worst(Iterable<Card> cs) { Card b = null; for (Card c : cs) { if (b == null || val(c) < val(b)) { b = c; } } return b; }

    static boolean isHelpfulAuraCard(Card h) {
        if (h == null) { return true; }
        if (h.getType().hasSubtype("Curse")) { return false; }
        for (forge.game.keyword.KeywordInterface ki : h.getKeywords()) {
            final String ko = String.valueOf(ki.getOriginal());
            if (ko.startsWith("Enchant") && (ko.contains("OppCtrl") || ko.contains("YouDontCtrl"))) { return false; }
        }
        final String logic = String.valueOf(h.getSVar("AttachAILogic"));
        if (logic.contains("Curse") || logic.contains("GainControl")) { return false; }
        for (StaticAbility st : h.getStaticAbilities()) {
            if (("You".equals(st.getParam("GainControl")) || "True".equals(st.getParam("Goad")))
                    && String.valueOf(st.getParam("AffectedDefined")).contains("Enchanted")) { return false; }
        }
        return true;
    }

    public static boolean helpfulPublic(SpellAbility sa) { return helpful(sa); }

    public static boolean helpful(SpellAbility sa) {
        if (sa == null) { return false; }
        if (sa.getApi() == null) {
            final Card h = sa.getHostCard();
            if (h != null && h.isAura() && sa.isSpell()) {
                return isHelpfulAuraCard(h);
            }
            return false;
        }
        for (SpellAbility x = sa.getSubAbility(); x != null; x = x.getSubAbility()) {
            if (x.getApi() == ApiType.GainControl && String.valueOf(x.getParam("Defined")).contains("Targeted")) { return false; }
            if (x.getApi() == ApiType.Goad && (String.valueOf(x.getParam("Defined")).contains("Targeted") || String.valueOf(x.getParam("Defined")).contains("Remembered"))) { return false; }
        }
        switch (sa.getApi()) {
            case Pump: case PumpAll:
                if ("True".equalsIgnoreCase(sa.getParam("IsCurse"))) { return false; }
                if (!sa.hasParam("NumAtt") && !sa.hasParam("NumDef") && !sa.hasParam("KW") && sa.getSubAbility() != null) {
                    for (SpellAbility x = sa.getSubAbility(); x != null; x = x.getSubAbility()) {
                        if (x.getApi() == null || x.getApi() == ApiType.Cleanup || "ParentTarget".equals(x.getParam("DamageSource"))) { continue; }
                        switch (x.getApi()) {
                            case Destroy: case DestroyAll: case Sacrifice: case SacrificeAll: case DealDamage: case DamageAll:
                            case LoseLife: case Discard: case Mill: case Tap: case TapAll: case GainControl: return false;
                            case ChangeZone: case ChangeZoneAll: if (String.valueOf(x.getParam("Origin")).contains("Battlefield")) { return false; } break;
                            default: break;
                        }
                    }
                }
                final String kw = String.valueOf(sa.getParam("KW"));
                if (kw.contains("Defender") || kw.contains("CantAttack") || kw.contains("CantBlock") || kw.contains("can't")) { return false; }
                return !String.valueOf(sa.getParam("NumAtt")).startsWith("-") && !String.valueOf(sa.getParam("NumDef")).startsWith("-");
            case PutCounter: case PutCounterAll: case MultiplyCounter:
                if ("True".equalsIgnoreCase(sa.getParam("IsCurse")) || String.valueOf(sa.getParam("ValidTgts")).contains("OppCtrl")) { return false; }
                return !String.valueOf(sa.getParam("CounterType")).matches("(?i).*(M1M1|STUN|POISON|DOOM|TIME|BLIGHT|CORRUPTION|INCARNATION|FATE|ICE|SHIELD_NEG|BOUNTY|FINALITY|SLIME|SUSPECT|BRIBERY|RAD).*");
            case Protection: case ProtectionAll: case GainLife: case Regenerate: case Untap:
            case Draw: case Animate: case CopyPermanent: case Token: case Mana:
            case AddTurn: case AddPhase: case Proliferate: case Clone:
            case Investigate: case Incubate: case Amass: case Explore: case Venture:
            case TakeInitiative: case BecomeMonarch: case RingTemptsYou: case Connive:
            case Scry: case Surveil: case CopySpellAbility:
                return true;
            case Dig: case DigMultiple: case DigUntil: {
                final String dz = sa.getParam("DestinationZone");
                if (dz == null || dz.isEmpty() || dz.contains("Hand") || dz.contains("Battlefield")) { return true; }
                if (dz.contains("Exile")) {
                    if (sa.hasParam("MayPlay") || sa.hasParam("RememberChanged")) { return true; }
                    for (SpellAbility x = sa.getSubAbility(); x != null; x = x.getSubAbility()) {
                        if (x.getApi() == ApiType.Play || x.getApi() == ApiType.Effect) { return true; }
                    }
                }
                return false;
            }
            case Play:
                return !String.valueOf(sa.getParam("ValidZone")).contains("Opponent");
            case Attach: {
                final Card h = sa.getHostCard();
                if (h != null && !isHelpfulAuraCard(h)) { return false; }
                return !String.valueOf(sa.getParam("AILogic")).contains("Curse");
            }
            case ChangeZone: case ChangeZoneAll: {
                final String d = String.valueOf(sa.getParam("Destination")), o = String.valueOf(sa.getParam("Origin"));
                final String vt = String.valueOf(sa.getParam("ValidTgts"));
                if (o.contains("Stack")) { return false; }
                if (o.contains("Battlefield") && vt.contains("YouCtrl")) { return true; }
                if (d.contains("Exile") && !vt.contains("OppCtrl") && !vt.contains("OppOwn")) {
                    if (sa.hasParam("RememberChanged") || sa.hasParam("Imprint")) {
                        for (SpellAbility x = sa.getSubAbility(); x != null; x = x.getSubAbility()) {
                            final ApiType xa = x.getApi();
                            if (x.hasParam("ImprintCards") || xa == ApiType.Animate || xa == ApiType.Play
                                    || xa == ApiType.CopyPermanent || xa == ApiType.CopySpellAbility
                                    || xa == ApiType.Token || xa == ApiType.Draw || xa == ApiType.Pump
                                    || xa == ApiType.PutCounter || xa == ApiType.Mana || xa == ApiType.GainLife
                                    || xa == ApiType.Effect || xa == ApiType.DelayedTrigger) {
                                return true;
                            }
                        }
                    }
                    if (!o.contains("Battlefield") && (vt.contains("YouOwn") || vt.contains("YouCtrl")) && !vt.contains("Opp") && !vt.contains("YouDontCtrl")) {
                        return true;
                    }
                }
                if (o.contains("Battlefield") && d.contains("Exile") && !vt.contains("OppCtrl")) {
                    for (SpellAbility x = sa.getSubAbility(); x != null; x = x.getSubAbility()) {
                        if (Pod.mayReturnPermanent(x)) {
                            return true;
                        }
                    }
                }
                if (o.contains("Battlefield") || "null".equals(o) && sa.usesTargeting()) { return false; }
                return d.contains("Hand") || d.contains("Battlefield") || o.contains("Library") && !d.contains("Exile");
            }
            default: return false;
        }
    }

    <T extends GameEntity> T pickEntity(Iterable<T> options, SpellAbility sa, boolean helpfulHint) {
        final Player me = getPlayer();
        final boolean help = helpfulHint || helpful(sa);
        final List<Card> mine = new ArrayList<>(), ally = new ArrayList<>(), theirs = new ArrayList<>();
        final List<Player> opps = new ArrayList<>(), friends = new ArrayList<>();
        final Map<Object, T> back = new HashMap<>();
        T any = null;
        for (T e : options) {
            if (any == null) { any = e; }
            back.put(e, e);
            if (e instanceof Card) {
                final Card c = (Card) e;
                if (me.isOpponentOf(c.getController())) { theirs.add(c); }
                else if (c.getController() == me) { mine.add(c); }
                else if (c.getController() != null) { ally.add(c); }
            } else if (e instanceof Player) {
                final Player p = (Player) e;
                if (me.isOpponentOf(p)) { opps.add(p); }
                else { friends.add(p); }
            }
        }
        if (any == null) { return null; }
        opps.sort(Comparator.comparingInt(Player::getLife));
        friends.sort(Comparator.comparing((Player p) -> p != me));
        final Object r = help
                ? (!mine.isEmpty() ? best(mine) : !ally.isEmpty() ? best(ally) : !friends.isEmpty() ? friends.get(0) : !theirs.isEmpty() ? worst(theirs) : !opps.isEmpty() ? opps.get(opps.size() - 1) : any)
                : (!theirs.isEmpty() ? best(theirs) : !opps.isEmpty() ? opps.get(0) : !mine.isEmpty() ? worst(mine) : !ally.isEmpty() ? worst(ally) : !friends.isEmpty() ? friends.get(friends.size() - 1) : any);
        return back.getOrDefault(r, any);
    }

    <T extends GameEntity> List<T> pickEntities(Iterable<T> options, int min, int max, SpellAbility sa, boolean helpfulHint) {
        final List<T> left = new ArrayList<>(), r = new ArrayList<>();
        for (T e : options) { left.add(e); }
        final boolean help = helpfulHint || helpful(sa);
        final Player me = getPlayer();
        while (r.size() < max && !left.isEmpty()) {
            final T e = pickEntity(left, sa, help);
            if (e == null) { break; }
            if (r.size() >= min) {
                final Player owner = e instanceof Card ? ((Card) e).getController() : e instanceof Player ? (Player) e : null;
                if (owner != null && help == me.isOpponentOf(owner)) { break; }
            }
            r.add(e);
            left.remove(e);
        }
        return r;
    }

    @Override public List<SpellAbility> chooseSpellAbilityToPlay() { return null; }
    @Override public boolean playChosenSpellAbility(SpellAbility sa) {
        if (sa.isLandAbility()) { if (sa.canPlay()) { sa.resolve(); } return true; }
        ComputerUtil.handlePlayingSpellAbility(getPlayer(), sa, s -> {
            RlController.cmcXFix(getPlayer(), s); s.setupTargets();
            RlController.targetCostFix(getPlayer(), s); RlController.pumpTapFix(getPlayer(), s);
            if (s.isTargetNumberValid()) { PayPlan.prefloat(getPlayer(), s); }
            RlController.payMemClear(getPlayer(), s);
        });
        return true;
    }
    @Override public forge.game.mana.Mana chooseManaFromPool(List<forge.game.mana.Mana> manaChoices) {
        final forge.game.mana.Mana m = PayPlan.prefer(manaChoices);
        return m != null ? m : super.chooseManaFromPool(manaChoices);
    }
    @Override public boolean chooseTargetsFor(SpellAbility cur) { return RlController.safeTargets(getPlayer(), cur); }
    @Override public TargetChoices chooseNewTargetsFor(SpellAbility sa, java.util.function.Predicate<GameObject> filter, boolean optional) {
        if (!sa.usesTargeting() || sa.getTargets().size() != 1 || sa.getMaxTargets() != 1
                || sa.isDividedAsYouChoose() || sa.getTargetRestrictions().isRandomTarget()) { return null; }
        final int side = Pod.api(sa);
        final Player me = getPlayer();
        final TargetChoices old = sa.getTargets();
        if (side == Pod.UNKNOWN || Pod.targetOk(me, side, old.get(0))) { return null; }

        // ChangeTargetsEffect observes the mutated ability and compares it to the original TargetChoices.
        // Keep the original caster for legality (including hexproof), but rank from the redirector's seat.
        sa.resetTargets();
        boolean changed = false;
        try {
            final List<GameEntity> options = sa.getTargetRestrictions().getAllCandidates(sa);
            options.removeIf(e -> !Pod.targetOk(me, side, e) || (filter != null && !filter.test(e)));
            final GameEntity target = pickEntity(options, sa, side == Pod.HELP);
            if (target == null || !sa.getTargets().add(target) || !sa.isTargetNumberValid()) { return null; }
            changed = true;
            return sa.getTargets();
        } finally {
            if (!changed) { sa.setTargets(old); }
        }
    }

    protected boolean prepareTargets(SpellAbility sa, boolean mandatory) {
        boolean ok = true;
        final Player act = sa != null && sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : getPlayer();
        for (SpellAbility a = sa; a != null; a = a.getSubAbility()) {
            if (a.hasParam("TargetingPlayer") && a.getHostCard() != null) {
                try {
                    final List<Player> tps = AbilityUtils.getDefinedPlayers(a.getHostCard(), a.getParam("TargetingPlayer"), a);
                    if (!tps.isEmpty()) {
                        final Player tp = tps.get(0);
                        a.setTargetingPlayer(tp);
                        if (!tp.getController().chooseTargetsFor(a)) { ok = false; }
                        continue;
                    }
                } catch (RuntimeException e) { /* fall through */ }
            }
            if (a.usesTargeting() && !RlController.safeTargets(act, a)) { ok = false; }
        }
        return ok;
    }

    protected boolean prepare(Card host, SpellAbility sa, boolean mandatory) {
        if (sa.getApi() == ApiType.Charm) {
            if (!CharmEffect.makeChoices(sa)) { return false; }
            sa = sa.getSubAbility();
            if (sa == null) { return true; }
        }
        return prepareTargets(sa, mandatory);
    }

    @Override public boolean playTrigger(Card host, WrappedAbility w, boolean isMandatory) {
        return (isMandatory || !trigLoopStop(host, w)) && prepare(host, w, isMandatory) && ComputerUtil.playNoStack(w.getActivatingPlayer(), w, getGame(), true);
    }
    @Override public void playSpellAbilityNoStack(SpellAbility sa, boolean canSetupTargets) {
        if (sa != null && sa.isTrigger() && paidTrigger(sa) && trigLoopStop(sa.getHostCard(), sa)) { return; }
        if (canSetupTargets) { prepareTargets(sa, true); }
        ComputerUtil.playNoStack(getPlayer(), sa, getGame(), true);
    }
    @Override public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> sas) { return new ArrayList<>(sas); }
    @Override public void orderAndPlaySimultaneousSa(List<SpellAbility> sas) {
        Map<Card, Set<Card>> reserved = null;
        for (final SpellAbility sa : orderSimultaneousSa(sas)) {
            if (playedByTeammate(sa)) { continue; }
            final Player act = sa.getActivatingPlayer() != null ? sa.getActivatingPlayer() : getPlayer();
            if (sa.isTrigger() && !sa.isCopied()) {
                if (!prepare(sa.getHostCard(), sa, true)) { continue; }
                if (sas.size() == 1 && sa.getTargetCard() != null && RlController.isSpellImprintOrCopy(sa)) {
                    Look1.imprintBeforeCombat(act, sa);
                }
                // A doubled imprint trigger cannot exile a card its sibling already took.
                Set<Card> taken = null;
                if (sas.size() > 1 && sa.getTargetCard() != null && RlController.isSpellImprintOrCopy(sa)
                        && "Exile".equals(sa.getParam("Destination")) && sa.getMaxTargets() == 1) {
                    if (reserved == null) { reserved = new IdentityHashMap<>(); }
                    taken = reserved.computeIfAbsent(sa.getHostCard(), k -> new HashSet<>());
                    avoidDuplicateImprint(sa, taken);
                }
                final Card chosen = taken == null ? null : sa.getTargetCard();
                if (ComputerUtil.playStack(sa, act, getGame()) && chosen != null) { taken.add(chosen); }
            } else {
                if (sa.isCopied() && sa.isSpell()) {
                    if (!sa.getHostCard().isInZone(ZoneType.Stack)) { sa.setHostCard(getGame().getAction().moveToStack(sa.getHostCard(), sa)); }
                    else { getGame().getStackZone().add(sa.getHostCard()); }
                }
                if (sa.isCopied() && sa.isMayChooseNewTargets()) { copyTargets(sa); }
                getGame().getStack().add(sa);
            }
        }
    }

    static void avoidDuplicateImprint(SpellAbility sa, Set<Card> taken) {
        if (!taken.contains(sa.getTargetCard())) { return; }
        final TargetChoices old = sa.getTargets();
        sa.resetTargets();
        Card best = null;
        for (GameEntity e : sa.getTargetRestrictions().getAllCandidates(sa)) {
            if (e instanceof Card c && !taken.contains(c)
                    && (best == null || RlController.proactiveSpellScore(c) > RlController.proactiveSpellScore(best))) { best = c; }
        }
        if (best != null) { sa.getTargets().add(best); }
        // "Up to one" can take zero. A mandatory trigger still needs its original legal target.
        if (!sa.isTargetNumberValid()) { sa.setTargets(old); }
    }

    void copyTargets(SpellAbility copy) {
        final Player me = copy != null && copy.getActivatingPlayer() != null ? copy.getActivatingPlayer() : getPlayer();
        for (SpellAbility s = copy; s != null; s = s.getSubAbility()) {
            if (!s.usesTargeting() || s.getTargetRestrictions() == null || s.hasParam("TargetingPlayer") || s.hasParam("TargetsForEachPlayer")) { continue; }
            final forge.game.spellability.TargetChoices old = s.getTargets();
            if (old == null || old.isEmpty()) { continue; }
            final boolean harm = !helpful(s);
            boolean redo = false;
            for (forge.game.GameObject o : old) {
                final Player p = o instanceof Card ? ((Card) o).getController() : o instanceof Player ? (Player) o
                        : o instanceof SpellAbility ? ((SpellAbility) o).getActivatingPlayer() : null;
                boolean legal;
                try { legal = s.canTarget(o); } catch (RuntimeException e) { legal = true; }
                if (!legal || p != null && (harm ? !me.isOpponentOf(p) : me.isOpponentOf(p))) { redo = true; break; }
                if (harm && (o instanceof Card || o instanceof SpellAbility)) {
                    if (s.getApi() != ApiType.DealDamage) { redo = true; break; }
                    if (o instanceof Card && ((Card) o).isCreature()) {
                        try {
                            final int dmg = AbilityUtils.calculateAmount(s.getHostCard(), s.getParamOrDefault("NumDmg", "0"), s);
                            if (dmg >= ((Card) o).getLethalDamage()) { redo = true; break; }
                        } catch (RuntimeException e) { /* keep */ }
                    }
                }
                if (!harm && o instanceof Card && (s.getApi() == ApiType.Untap || s.getApi() == ApiType.Protection || s.getApi() == ApiType.Regenerate
                        || (s.getApi() == ApiType.Pump && !s.hasParam("NumAtt") && !s.hasParam("NumDef") && s.hasParam("KW")))) {
                    redo = true; break;
                }
            }
            if (!redo) { continue; }
            final forge.game.spellability.TargetChoices keep = old.clone();
            boolean ok;
            try { ok = RlController.safeTargets(me, s); } catch (RuntimeException e) { ok = false; }
            if (!ok || harm && RlController.hitsOwnSide(me, s)) { s.setTargets(keep); }
        }
    }

    @Override public boolean playSaFromPlayEffect(SpellAbility sa) {
        if (!(sa instanceof Spell)) { return true; }
        final boolean optional = !sa.getPayCosts().isMandatory(), tg = prepare(sa.getHostCard(), sa, false);
        if (optional) {
            if (!tg || (!sa.hasParam("WithoutManaCost") && !ComputerUtilCost.canPayCost(sa, getPlayer(), false))) { return false; }
            if (RlController.ownSideOnly(getPlayer(), sa)) { return false; }
            final Integer mn = massNet(getPlayer(), sa);
            if (mn != null && mn < 0) { return false; }
            if (sa.getApi() == ApiType.Counter && counterHasNoOppTarget(getPlayer(), getGame(), sa)) { return false; }
            if (sa.hasParam("WithoutManaCost") && sa.costHasManaX()) {
                final Card h = sa.getHostCard();
                if (h != null && (h.isCreature() || sa.getApi() == ApiType.DealDamage || sa.getApi() == ApiType.Draw || sa.getApi() == ApiType.LoseLife)) { return false; }
            }
        }
        // a spell cast from an effect that still pays its mana cost (miracle): X is the most I can pay, not the engine's default 0
        // (Entreat the Angels was cast for X = 0 with four lands open)
        if (sa.costHasManaX() && !sa.hasParam("WithoutManaCost")) {
            try {
                final Integer x0 = sa.getXManaCostPaid();
                if (x0 == null || x0 == 0) {
                    sa.setXManaCostPaid(null);
                    RlController.cmcXFix(getPlayer(), sa);
                    if (sa.getXManaCostPaid() == null) { sa.setXManaCostPaid(x0); }
                    else { System.out.println("XFREE " + sa.getHostCard() + " X " + x0 + " -> " + sa.getXManaCostPaid()); }
                }
            } catch (RuntimeException ignored) { }
        }
        return ComputerUtil.playStack(sa, getPlayer(), getGame());
    }

    static boolean counterHasNoOppTarget(Player me, Game game, SpellAbility sa) {
        if (sa == null || sa.getApi() != ApiType.Counter) { return false; }
        if (game == null || game.getStack().isEmpty()) { return true; }
        for (SpellAbilityStackInstance si : game.getStack()) {
            final SpellAbility target = si.getSpellAbility();
            if (target != null && target != sa && target.getActivatingPlayer() != null
                    && me != null && me.isOpponentOf(target.getActivatingPlayer())) {
                return false;
            }
        }
        return true;
    }

    static final boolean FAST_TRIG = !"0".equals(System.getProperty("ftab.fast.trig", "1"));

    /**
     * Fast, general optional-trigger confirmation that avoids Forge AI's expensive combat-prediction
     * loops (e.g., TapAiBase.chkDrawback -> predictNextCombat, ~30% CPU on token/trigger boards).
     * Returns Boolean.TRUE/FALSE when every link in the costless trigger chain is unambiguously
     * handled, or null to fall back to super.confirmTrigger(w).
     */
    static Boolean fastConfirmTrigger(Player me, Game game, WrappedAbility w) {
        if (!FAST_TRIG || me == null || game == null || w == null) { return null; }
        final SpellAbility root = w.getWrappedAbility();
        if (root == null) { return null; }
        try {
            final Cost pc = root.getPayCosts();
            if (pc != null && !pc.getCostParts().isEmpty()) { return null; }
            boolean sawHandled = false;
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (x.hasParam("UnlessCost") || x.hasParam("AdditionalAbility")
                        || x.hasParam("TrueSubAbility") || x.hasParam("FalseSubAbility")) {
                    return null;
                }
                final ApiType a = x.getApi();
                if (a == null) { return null; }
                final String def = x.getParam("Defined");
                final boolean selfDef = def == null || def.isEmpty() || "You".equals(def) || "Self".equals(def)
                        || "TriggeredCard".equals(def) || "TriggeredCardLKICopy".equals(def);
                switch (a) {
                    case Tap:
                        if (!x.usesTargeting()) { return null; }
                        boolean foundTap = false;
                        for (Player opp : me.getOpponents()) {
                            for (Card c : opp.getCardsIn(ZoneType.Battlefield)) {
                                if (c.isUntapped() && !c.isPhasedOut() && x.canTarget(c)) {
                                    foundTap = true;
                                    break;
                                }
                            }
                            if (foundTap) { break; }
                        }
                        if (!foundTap) { return Boolean.FALSE; }
                        sawHandled = true;
                        break;
                    case GainLife:
                    case Token:
                    case Scry:
                    case Explore:
                    case Discover:
                    case Proliferate:
                    case Mana:
                        if (x.usesTargeting() || !selfDef) { return null; }
                        sawHandled = true;
                        break;
                    case Play:
                        if (!"True".equalsIgnoreCase(x.getParam("WithoutManaCost"))) { return null; }
                        sawHandled = true;
                        break;
                    case Draw:
                        if (x.usesTargeting() || !selfDef) { return null; }
                        if (me.getCardsIn(ZoneType.Library).size() <= 5) { return null; }
                        sawHandled = true;
                        break;
                    case PutCounter: {
                        if (x.usesTargeting() || !selfDef) { return null; }
                        final String ct = String.valueOf(x.getParam("CounterType"));
                        if (!("P1P1".equals(ct) || "E".equals(ct) || "CHARGE".equals(ct) || "LOYALTY".equals(ct)
                                || "EXPERIENCE".equals(ct) || "SHIELD".equals(ct))) {
                            return null;
                        }
                        sawHandled = true;
                        break;
                    }
                    case Pump:
                    case PumpAll: {
                        if (x.usesTargeting() || !selfDef) { return null; }
                        if (x.hasParam("NumAtt") && x.getParam("NumAtt").trim().startsWith("-")) { return null; }
                        if (x.hasParam("NumDef") && x.getParam("NumDef").trim().startsWith("-")) { return null; }
                        sawHandled = true;
                        break;
                    }
                    default:
                        return null;
                }
            }
            return sawHandled ? Boolean.TRUE : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean hasRealCost(Cost pc) {
        if (pc == null || pc.getCostParts().isEmpty()) { return false; }
        return !pc.isOnlyManaCost() || (pc.getCostMana() != null && !pc.getTotalMana().isZero());
    }

    /** True when a paid optional trigger's entire effect chain calculates to <= 0 (e.g. Pay 4 life to create X=0 tokens). */
    static boolean zeroAmountPaidTrigger(WrappedAbility w) {
        if (w == null || w.costHasManaX()) { return false; }
        final SpellAbility root = w.getWrappedAbility();
        if (root == null || root.costHasManaX()) { return false; }
        try {
            boolean hasCost = hasRealCost(w.getPayCosts());
            boolean sawZero = false;
            for (SpellAbility x = root; x != null; x = x.getSubAbility()) {
                if (x.costHasManaX()) { return false; }
                final Cost pc = x.getPayCosts();
                final boolean ownUnless = x.hasParam("UnlessCost")
                        && (!x.hasParam("UnlessPayer") || "You".equals(x.getParam("UnlessPayer")));
                if (hasRealCost(pc) || ownUnless || x.hasParam("Cost")) { hasCost = true; }
                final ApiType a = x.getApi();
                if (a == null) { return false; }
                if (a == ApiType.LoseLife && x.getSubAbility() != null && (!x.hasParam("Defined") || "You".equals(x.getParam("Defined")))) {
                    hasCost = true;
                    continue;
                }
                final String pKey;
                switch (a) {
                    case Token: pKey = "TokenAmount"; break;
                    case Draw: pKey = "NumCards"; break;
                    case DealDamage:
                    case DamageAll: pKey = "NumDmg"; break;
                    case GainLife:
                    case LoseLife: pKey = "LifeAmount"; break;
                    case PutCounter:
                    case PutCounterAll: pKey = "CounterNum"; break;
                    default: return false;
                }
                if (!x.hasParam(pKey)) { return false; }
                final String pv = x.getParam(pKey);
                final String sv = x.getHostCard() != null && pv != null ? x.getHostCard().getSVar(pv) : "";
                if ((pv != null && (pv.contains("xPaid") || pv.contains("TimesPaid")))
                        || (sv != null && (sv.contains("xPaid") || sv.contains("TimesPaid")))) { return false; }
                final int amt = AbilityUtils.calculateAmount(x.getHostCard(), pv, x);
                if (amt > 0) { return false; }
                sawZero = true;
            }
            return hasCost && sawZero;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override public boolean confirmTrigger(WrappedAbility w) {
        if (w == null || w.isMandatory()) { return true; }
        if (libLoopStop(w)) { return false; }
        if (zeroAmountPaidTrigger(w)) { return false; }
        final SpellAbility wa = w.getWrappedAbility();
        if (wa != null && !helpful(wa) && wa.getApi() != ApiType.Fight && wa.getApi() != ApiType.ExchangeControl
                && RlController.hitsOwnSide(getPlayer(), wa) && !RlController.hitsOppSide(getPlayer(), wa)) { return false; }
        final Boolean fast = fastConfirmTrigger(getPlayer(), getGame(), w);
        if (fast != null) { return fast; }
        return super.confirmTrigger(w);
    }
    @Override public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
        if (mode == PlayerActionConfirmMode.ChangeZoneToAltDestination) {
            final Card c = cardToShow != null ? cardToShow : (sa != null ? sa.getHostCard() : null);
            final ReplacementScorer sc = REPL_SCORER;
            if (sc != null && c != null) {
                try {
                    final Boolean ans = sc.choose(getGame(), getPlayer(), null, sa, c);
                    if (ans != null) { return ans; }
                } catch (RuntimeException ignored) { }
            }
        }
        if (cardToShow != null && message != null && message.toLowerCase(java.util.Locale.ROOT).contains("play")) {
            final SpellAbility first = cardToShow.getFirstSpellAbility();
            if (first != null && first.getApi() == ApiType.Counter && counterHasNoOppTarget(getPlayer(), getGame(), first)) {
                return false;
            }
        }
        if (sa != null && sa.getApi() == ApiType.Explore && cardToShow != null) {
            return shouldBinExploredCard(getPlayer(), cardToShow);
        }
        if (sa == null || sa.getApi() == null) { return false; }
        // Discover's "cast it free or put it into your hand": a permanent without targets or X is cast (free now beats paying later;
        // Forge's own AI answered "hand" for Dinosaur Egg, Descendants' Path, Lifecrafter's Bestiary - two of them never got cast)
        if (sa.getApi() == ApiType.Discover && cardToShow != null && cardToShow.isPermanent() && !cardToShow.isLand() && !cardToShow.isAura()) {
            try {
                final SpellAbility first = cardToShow.getFirstSpellAbility();
                if (first != null && !first.usesTargeting() && !first.costHasManaX()) { return true; }
            } catch (RuntimeException ignored) { }
        }
        return !libLoopStop(sa) && super.confirmAction(sa, mode, message, options, cardToShow, params);
    }

    /** True = put explored nonland into graveyard; false = keep on top of library. */
    static boolean shouldBinExploredCard(int lands, int cmc, int cardVal, boolean hasGyValue) {
        if (lands < 3 && cmc >= 5) { return true; }
        if (cmc > lands + 3 && cardVal < 160) { return true; }
        if (hasGyValue && cardVal < 130) { return true; }
        if (lands >= 4 && cardVal < 90) { return true; }
        return false;
    }

    private static boolean shouldBinExploredCard(Player me, Card c) {
        if (me == null || c == null) { return false; }
        final int lands = me.getLandsInPlay().size();
        final int cmc = Math.max(0, c.getCMC());
        final int v = val(c);
        final boolean gyVal = c.hasKeyword(Keyword.FLASHBACK) || c.hasKeyword(Keyword.ESCAPE)
                || c.hasKeyword(Keyword.UNEARTH) || c.hasKeyword(Keyword.DREDGE)
                || c.hasKeyword(Keyword.DISTURB) || c.hasKeyword(Keyword.JUMP_START)
                || c.hasKeyword(Keyword.EMBALM) || c.hasKeyword(Keyword.ETERNALIZE);
        return shouldBinExploredCard(lands, cmc, v, gyVal);
    }

    private String llKey, tlKey, repKey, lastRepl;
    private int llN, tlN, repN, lastReplN;

    protected boolean libLoopStop(SpellAbility sa) {
        try {
            if (sa == null || sa.getApi() != ApiType.ChangeZone || !String.valueOf(sa.getParam("Origin")).contains("Library")
                    || !String.valueOf(sa.getParam("Destination")).contains("Battlefield")) { return false; }
            final String k = (sa.getHostCard() == null ? -1 : sa.getHostCard().getId()) + "|" + getGame().getPhaseHandler().getTurn();
            if (!k.equals(llKey)) { llKey = k; llN = 0; }
            return ++llN > 20;
        } catch (RuntimeException e) { return false; }
    }
    static boolean paidTrigger(SpellAbility sa) {
        try { final Cost pc = sa.getPayCosts(); return pc != null && pc.getTotalMana() != null && pc.getTotalMana().getCMC() > 0; } catch (RuntimeException e) { return false; }
    }
    protected boolean trigLoopStop(Card host, SpellAbility w) {
        try {
            if (getGame().getStack().size() >= 40) { return true; }
            final String k = (host == null ? -1 : host.getId()) + "|" + getGame().getPhaseHandler().getTurn();
            if (!k.equals(tlKey)) { tlKey = k; tlN = 0; }
            return ++tlN > 20;
        } catch (RuntimeException e) { return false; }
    }

    public static boolean millStop(SpellAbility sa, Player me) { return false; }
    public static boolean drawStop(SpellAbility sa, Player me) { return false; }
    public static boolean preserveMode(Player me) { return false; }

    static final class DrawTrack {
        int first = -1, last = -1, base;
        final java.util.TreeMap<Integer, Integer> byTurn = new java.util.TreeMap<>();
        java.lang.ref.WeakReference<Object> game;
    }
    private static final Map<Player, DrawTrack> DTRACK = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static DrawTrack track(Player me, boolean create) {
        DrawTrack d = DTRACK.get(me);
        final Object g = me.getGame();
        if (d != null && (d.game == null || d.game.get() != g)) { DTRACK.remove(me); d = null; }
        if (d == null && create) { d = new DrawTrack(); d.game = new java.lang.ref.WeakReference<>(g); DTRACK.put(me, d); }
        return d;
    }
    public static void noteDraws(Player me) {
        try {
            if (me == null) { return; }
            final int t = me.getGame().getPhaseHandler().getTurn();
            synchronized (DTRACK) {
                final DrawTrack d = track(me, true);
                if (d.first < 0) { d.first = t; d.base = me.getNumDrawnThisTurn(); }
                if (d.last >= 0 && d.last == t - 1) {
                    d.byTurn.merge(d.last, Math.max(0, me.getNumDrawnLastTurn() - (d.last == d.first ? d.base : 0)), Math::max);
                }
                d.last = t;
                d.byTurn.merge(t, Math.max(0, me.getNumDrawnThisTurn() - (t == d.first ? d.base : 0)), Math::max);
                while (d.byTurn.size() > 24) { d.byTurn.pollFirstEntry(); }
            }
        } catch (RuntimeException e) { /* no record */ }
    }
    public static int extraDrawRate(Player me) {
        noteDraws(me);
        synchronized (DTRACK) {
            final DrawTrack d = track(me, false);
            if (d == null) { return 0; }
            int p = 0;
            for (Player q : me.getGame().getPlayers()) { if (!q.hasLost()) { p++; } }
            p = Math.max(1, p);
            final int t = me.getGame().getPhaseHandler().getTurn();
            int sum2 = 0, sum1 = 0;
            for (Map.Entry<Integer, Integer> e : d.byTurn.entrySet()) {
                if (e.getKey() > t - 2 * p) { sum2 += e.getValue(); }
                if (e.getKey() > t - p) { sum1 += e.getValue(); }
            }
            final int rounds = (t - d.first + 1) >= 2 * p ? 2 : 1;
            return Math.max(0, Math.max(sum1, (sum2 + rounds - 1) / rounds) - 1);
        }
    }

    public interface ReplacementScorer {
        Boolean choose(Game game, Player me, ReplacementEffect re, SpellAbility effectSA, GameEntity affected);
    }
    public static volatile ReplacementScorer REPL_SCORER;

    @Override public boolean confirmReplacementEffect(ReplacementEffect re, SpellAbility effectSA, GameEntity affected, String question) {
        final String k = (re == null || re.getHostCard() == null ? -1 : re.getHostCard().getId()) + "|" + (affected == null ? -1 : affected.getId()) + "|"
                + (re == null ? "" : re.getMode() + "|" + re.getDescription()) + "|" + getGame().getPhaseHandler().getTurn();
        if (k.equals(lastRepl)) {
            if (++lastReplN > 2) { return false; }
        } else {
            lastRepl = k;
            lastReplN = 1;
        }
        // A 0-toughness creature's own ETB copy/counter replacement (e.g. The Mimeoplasm, Clone, Phyrexian Metamorph):
        // declining it sends the creature straight to the graveyard as a 0/0 to state-based actions.
        if (affected instanceof Card && re != null && re.getHostCard() == affected) {
            final Card ac = (Card) affected;
            if (ac.isCreature() && ac.getBaseToughness() <= 0 && ac.getController() == getPlayer()) {
                return true;
            }
        }
        final ReplacementScorer sc = REPL_SCORER;
        if (sc != null) {
            try {
                final Boolean ans = sc.choose(getGame(), getPlayer(), re, effectSA, affected);
                if (ans != null) { return ans; }
            } catch (RuntimeException ignored) { }
        }
        return super.confirmReplacementEffect(re, effectSA, affected, question);
    }
    @Override public boolean confirmStaticApplication(Card hostCard, PlayerActionConfirmMode mode, String message, String logic) { return true; }
    @Override public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kind, Boolean defaultVal) { return super.chooseBinary(sa, question, kind, defaultVal); }
    @Override public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kind, Map<String, Object> params) { return super.chooseBinary(sa, question, kind, params); }
    public interface MulliganTucker {
        CardCollectionView tuck(Player me, CardCollectionView hand, int cardsToReturn);
    }
    public static volatile MulliganTucker MULL_TUCKER;

    @Override public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        if (sa != null && sa.getApi() == ApiType.Tap && sa.hasParam("ETB") && sa.getHostCard() != null
                && ComputerUtilCost.canPayCost(cost, sa, getPlayer(), true)) {
            // a land that enters untapped for showing a card: revealing costs nothing, untapped is never worse (the value comparison
            // of the two outcomes is within its noise and answered "no" with the card in hand)
            boolean revealOnly = cost != null && !cost.getCostParts().isEmpty();
            if (revealOnly) { for (forge.game.cost.CostPart cp : cost.getCostParts()) { if (!(cp instanceof forge.game.cost.CostReveal)) { revealOnly = false; break; } } }
            if (revealOnly) {
                try { return new forge.game.cost.CostPayment(cost, sa).payComputerCosts(new forge.ai.AiCostDecision(getPlayer(), sa, true)); }
                catch (RuntimeException ignored) { }
            }
            final ReplacementScorer sc = REPL_SCORER;
            if (sc != null) {
                try {
                    final Boolean ans = sc.choose(getGame(), getPlayer(), null, sa, sa.getHostCard());
                    if (ans != null) {
                        if (!ans) { return false; }
                        return new forge.game.cost.CostPayment(cost, sa).payComputerCosts(new forge.ai.AiCostDecision(getPlayer(), sa, true));
                    }
                } catch (RuntimeException ignored) { }
            }
        }
        return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
    }

    @Override public StaticAbility chooseSingleStaticAbility(List<StaticAbility> l) { return l.isEmpty() ? null : l.get(0); }
    @Override public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> l) { return super.chooseSingleReplacementEffect(l); }
    @Override public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title, Map<String, Object> params) {
        if (spells.isEmpty()) { return null; }
        SpellAbility best = null; int bv = Integer.MIN_VALUE; boolean anyMass = false;
        for (SpellAbility s : spells) {
            final Integer v = massNet(getPlayer(), s);
            if (v != null) { anyMass = true; if (v > bv) { bv = v; best = s; } }
        }
        if (anyMass && best != null && bv > 0) { return best; }
        return super.chooseSingleSpellForEffect(spells, sa, title, params);
    }

    public static Integer massNet(Player me, SpellAbility sa) {
        if (me == null || sa == null) { return null; }
        try {
            final int[] acc = {0, 0};
            massNetChain(me, sa, sa.getXManaCostPaid(), acc, 0);
            return acc[0] != 0 ? acc[1] : null;
        } catch (RuntimeException e) { return null; }
    }

    private static void massNetChain(Player me, SpellAbility sa, Integer xPaid, int[] acc, int depth) {
        if (sa == null || depth > 8) { return; }
        for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
            if (xPaid != null && x.getXManaCostPaid() == null) { x.setXManaCostPaid(xPaid); }
            try { if (x.getConditions() != null && !x.getConditions().areMet(x)) { continue; } } catch (RuntimeException e) { /* evaluate */ }
            final ApiType a = x.getApi();
            if (a == null) { continue; }
            if (a == ApiType.Branch) {
                boolean cond = false;
                try {
                    final String sv = x.getParamOrDefault("BranchConditionSVar", "X"), op = x.getParamOrDefault("BranchConditionSVarCompare", "GE1");
                    final int lhs = AbilityUtils.calculateAmount(x.getHostCard(), sv, x);
                    final int rhs = AbilityUtils.calculateAmount(x.getHostCard(), op.length() > 2 ? op.substring(2) : "1", x);
                    cond = op.startsWith("GE") ? lhs >= rhs : op.startsWith("GT") ? lhs > rhs : op.startsWith("LE") ? lhs <= rhs
                            : op.startsWith("LT") ? lhs < rhs : op.startsWith("EQ") ? lhs == rhs : lhs != rhs;
                } catch (RuntimeException e) { cond = false; }
                massNetChain(me, x.getAdditionalAbility(cond ? "TrueSubAbility" : "FalseSubAbility"), xPaid, acc, depth + 1);
                continue;
            }
            if (a == ApiType.RepeatEach && x.getAdditionalAbility("RepeatSubAbility") != null) {
                massNetChain(me, x.getAdditionalAbility("RepeatSubAbility"), xPaid, acc, depth + 1);
                continue;
            }
            if (a == ApiType.Sacrifice && !x.usesTargeting() && String.valueOf(x.getParam("Defined")).matches("Player|Opponent|Player\\.Opponent")) {
                acc[0] = 1;
                final boolean oppOnly = String.valueOf(x.getParam("Defined")).contains("Opponent");
                for (Player q : me.getGame().getPlayers()) {
                    if (q.hasLost()) { continue; }
                    final boolean opp = me.isOpponentOf(q);
                    if (oppOnly && !opp) { continue; }
                    int low = -1;
                    for (Card c : q.getCreaturesInPlay()) { final int pw = Math.max(1, c.getNetPower()); if (low < 0 || pw < low) { low = pw; } }
                    if (low > 0) { acc[1] += opp ? low : -low; }
                }
                continue;
            }
            if (a == ApiType.PutCounterAll) {
                final String valid = x.getParamOrDefault("ValidCards", "");
                if (valid.isEmpty()) { continue; }
                final int delta = (helpful(x) ? 2 : -2) * Math.max(1, AbilityUtils.calculateAmount(x.getHostCard(), x.getParamOrDefault("CounterNum", "1"), x));
                acc[0] = 1;
                for (Card c : forge.game.card.CardLists.getValidCards(me.getGame().getCardsIn(ZoneType.Battlefield), valid.split(","), me, x.getHostCard(), x)) {
                    acc[1] += me.isOpponentOf(c.getController()) ? -delta : delta;
                }
                continue;
            }
            if (a != ApiType.DestroyAll && a != ApiType.SacrificeAll && a != ApiType.ChangeZoneAll && a != ApiType.DamageAll && a != ApiType.PumpAll) { continue; }
            if (a == ApiType.ChangeZoneAll && !String.valueOf(x.getParam("Origin")).contains("Battlefield")) { continue; }
            final int att = a == ApiType.PumpAll && x.hasParam("NumAtt") ? AbilityUtils.calculateAmount(x.getHostCard(), x.getParam("NumAtt"), x) : 0;
            final int def = a == ApiType.PumpAll && x.hasParam("NumDef") ? AbilityUtils.calculateAmount(x.getHostCard(), x.getParam("NumDef"), x) : 0;
            final String valid = a == ApiType.ChangeZoneAll ? x.getParamOrDefault("ChangeType", "") : x.getParamOrDefault("ValidCards", "");
            if (valid.isEmpty()) { continue; }
            final int dmg = a == ApiType.DamageAll ? AbilityUtils.calculateAmount(x.getHostCard(), x.getParam("NumDmg"), x) : 0;
            acc[0] = 1;
            for (Card c : forge.game.card.CardLists.getValidCards(me.getGame().getCardsIn(ZoneType.Battlefield), valid.split(","), me, x.getHostCard(), x)) {
                final boolean opp = me.isOpponentOf(c.getController());
                if (a == ApiType.PumpAll && def >= 0) {
                    final int buff = att + def + (x.hasParam("KW") ? 2 : 0);
                    acc[1] += opp ? -buff : buff;
                    continue;
                }
                if ((a == ApiType.DestroyAll || a == ApiType.DamageAll) && c.hasKeyword(Keyword.INDESTRUCTIBLE)) { continue; }
                if (a == ApiType.DamageAll && (!c.isCreature() || c.getNetToughness() - c.getDamage() > dmg)) { continue; }
                if (a == ApiType.PumpAll && (!c.isCreature() || c.getNetToughness() + def > c.getDamage())) { continue; }
                final int w = c.isCreature() ? 1 + Math.max(0, c.getNetPower()) + Math.max(0, c.getNetToughness()) : 1 + c.getCMC();
                acc[1] += opp ? w : -w;
            }
        }
    }

    static int sacVal(Card c, Player me) {
        if (c == null) { return 0; }
        // Always prefer sacrificing a permanent already doomed by an opponent's removal/sweeper on the stack!
        if (me != null && me.getGame() != null && stackThreatensCard(me.getGame(), me, c)) {
            return -1000;
        }
        if (c.isLand()) {
            final int lands = me == null ? 5 : me.getLandsInPlay().size();
            int v = lands <= 4 ? 350 : lands == 5 ? 220 : 90;
            if (me != null) {
                final int[] supply = new int[5], need = new int[5];
                colorSupplyAndNeed(me, supply, need);
                final int m = landColorMask(c);
                for (int i = 0; i < 5; i++) {
                    if ((m & (1 << i)) != 0 && supply[i] <= 1 && need[i] > 0) { v += 80; break; }
                }
            }
            return v;
        }
        if (c.isToken() && c.isCreature()) {
            final int sz = c.getNetPower() + c.getNetToughness();
            if (sz <= 4 && !c.isEquipped() && !c.isEnchanted()) { return Math.min(val(c), 80); }
            return Math.max(val(c), sz * 20);
        }
        return val(c);
    }

    private int scoreChoiceForMe(SpellAbility choice) {
        if (choice == null) { return 0; }
        final Player me = getPlayer();
        final int handSz = me.getCardsIn(ZoneType.Hand).size();
        final String desc = String.valueOf(choice.getDescription()).toLowerCase(java.util.Locale.ROOT);
        if (choice.hasParam("UnlessCost")) {
            try {
                final Cost uc = new Cost(choice.getParam("UnlessCost"), false);
                int total = 0;
                for (forge.game.cost.CostPart part : uc.getCostParts()) {
                    if (part instanceof forge.game.cost.CostDiscard) {
                        total += handSz >= 6 ? -25 : handSz >= 4 ? -45 : handSz >= 2 ? -85 : -180;
                    } else if (part instanceof forge.game.cost.CostSacrifice) {
                        int minV = Integer.MAX_VALUE;
                        for (Card bf : me.getCardsIn(ZoneType.Battlefield)) {
                            if (part.canPay(choice, me, true) && !bf.isCommander()) { minV = Math.min(minV, sacVal(bf, me)); }
                        }
                        total -= (minV == Integer.MAX_VALUE ? 150 : Math.min(400, minV));
                    } else if (part instanceof forge.game.cost.CostPayLife) {
                        final Integer amt = part.getAbilityAmount(choice);
                        final int a = amt == null ? 3 : amt;
                        total -= (a >= me.getLife() ? 10000 : a * (me.getLife() <= 10 ? 40 : 12));
                    } else {
                        total -= 40;
                    }
                }
                return total;
            } catch (RuntimeException e) { /* fall through */ }
        }
        final ApiType api = choice.getApi();
        if (api == ApiType.Discard || desc.contains("discard")) {
            return handSz == 0 ? 0 : handSz >= 6 ? -25 : handSz >= 4 ? -45 : handSz >= 2 ? -85 : -180;
        }
        if (api == ApiType.Sacrifice || desc.contains("sacrifice")) {
            final String valid = choice.getParamOrDefault("SacValid", "Permanent");
            int minV = Integer.MAX_VALUE;
            for (Card bf : me.getCardsIn(ZoneType.Battlefield)) {
                if (bf.isValid(valid.split(","), me, choice.getHostCard(), choice)) {
                    minV = Math.min(minV, sacVal(bf, me));
                }
            }
            return minV == Integer.MAX_VALUE ? 0 : -Math.min(400, minV);
        }
        if (api == ApiType.LoseLife || api == ApiType.DealDamage || desc.contains("lose") && desc.contains("life")) {
            int a = 3;
            try {
                if (choice.hasParam("LifeAmount")) { a = AbilityUtils.calculateAmount(choice.getHostCard(), choice.getParam("LifeAmount"), choice); }
                else if (choice.hasParam("NumDmg")) { a = AbilityUtils.calculateAmount(choice.getHostCard(), choice.getParam("NumDmg"), choice); }
            } catch (RuntimeException e) { a = 3; }
            return a >= me.getLife() ? -10000 : -(a * (me.getLife() <= 10 ? 40 : 12));
        }
        final boolean oppOwned = choice.getActivatingPlayer() != null && me != null && me.isOpponentOf(choice.getActivatingPlayer());
        if (helpful(choice)) {
            if (oppOwned) {
                final String def = String.valueOf(choice.getParam("Defined"));
                if (!def.contains("Targeted") && !def.contains("Chosen")) {
                    if (api == ApiType.Draw) {
                        int n = 1;
                        try { n = Math.max(1, AbilityUtils.calculateAmount(choice.getHostCard(), choice.getParamOrDefault("NumCards", "1"), choice)); }
                        catch (RuntimeException ignored) { }
                        return -200 * n;
                    }
                    return -100;
                }
            }
            return 100;
        }
        return -120;
    }

    @Override public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num, Map<String, Object> params) {
        if (spells == null || spells.isEmpty()) { return new ArrayList<>(); }
        final List<SpellAbility> sorted = new ArrayList<>(spells);
        if (sorted.size() > 1) {
            sorted.sort(Comparator.comparingInt((SpellAbility s) -> -scoreChoiceForMe(s)));
        }
        return new ArrayList<>(sorted.subList(0, Math.min(num, sorted.size())));
    }
    @Override public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        final CounterType ct = super.chooseCounterType(options, sa, prompt, params);
        if (ct != null) { return ct; }
        for (CounterType c : options) { if (String.valueOf(c).contains("+1/+1") || String.valueOf(c).contains("P1P1")) { return c; } }
        return options.isEmpty() ? null : options.get(0);
    }
    @Override public String chooseSomeType(String kind, SpellAbility sa, Collection<String> valid, boolean isOptional) {
        if (valid.isEmpty()) { return null; }
        final String res = super.chooseSomeType(kind, sa, valid, isOptional);
        if (res != null) { return res; }
        return valid.iterator().next();
    }
    @Override public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        final int r = number(sa, title, min, max);
        final Integer l = NumLook.choose(getPlayer(), sa, min, max, r);   // [FEAT10] ftab.fix.numlook
        return l == null ? r : l;
    }

    private SpellAbility kwSa;
    private long kwTs = Long.MIN_VALUE;
    private Cost kwSoFar;
    @Override public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, forge.game.keyword.KeywordInterface keyword, String prompt, int max) {
        try {
            if (sa != null && sa.hasOptionalKeywordAmount(keyword)) { return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max); }
            if (cost != null) {
                for (forge.game.cost.CostPart p : cost.getCostParts()) { if (!(p instanceof forge.game.cost.CostPartMana)) { return 0; } }
            }
            if (sa != null && cost != null && sa.getHostCard() != null) {
                final long ts = sa.getHostCard().getGameTimestamp();
                if (kwSa != sa || kwTs != ts) {
                    kwSa = sa; kwTs = ts; kwSoFar = sa.getPayCosts() == null ? null : sa.getPayCosts().copy();
                    final Integer xv = sa.getXManaCostPaid();
                    if (kwSoFar != null && xv != null && xv > 0 && sa.costHasManaX()) {
                        kwSoFar.add(new Cost(String.valueOf(xv * Math.max(1, sa.getPayCosts().getTotalMana().countX())), false));
                    }
                }
                if (sa.costHasManaX() && sa.getXManaCostPaid() == null) { return 0; }
                if (kwSoFar != null) {
                    int n = 0, lim = Math.min(max, 30);
                    if (keyword != null) { lim = Math.min(lim, super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max)); }
                    for (int i = 0; i < lim; i++) {
                        final Cost next = kwSoFar.copy();
                        next.add(cost);
                        if (!ComputerUtilCost.canPayCost(sa.copyWithDefinedCost(next), getPlayer(), sa.isTrigger())) { break; }
                        kwSoFar = next; n++;
                    }
                    return n;
                }
            }
        } catch (RuntimeException e) { return 0; }
        return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
    }

    int number(SpellAbility sa, String title, int min, int max) {
        try { final int[] sw = sweepN(getPlayer(), sa, min, max); if (sw != null) { return sw[0]; } } catch (RuntimeException e) { /* fallback */ }
        final String t = (String.valueOf(title) + " " + (sa == null ? "" : String.valueOf(sa.getDescription()) + " " + sa.getApi())).toLowerCase(java.util.Locale.ROOT);
        if (t.contains("repeat") || (t.contains("life") && (t.contains("pay") || t.contains("lose")))) { return min; }
        if (t.contains("draw")) { return Math.max(min, Math.min(max, getPlayer().getCardsIn(ZoneType.Library).size() - 3)); }
        return max;
    }

    public static int[] sweepN(Player me, SpellAbility sa, int min, int max) {
        if (sa == null || me == null) { return null; }
        final SpellAbility root = sa.getRootAbility();
        boolean choose = false, sweep = false, isDestroy = false;
        for (SpellAbility a = root; a != null; a = a.getSubAbility()) {
            if (a.getApi() == ApiType.ChooseNumber) { choose = true; }
            final String vc = String.valueOf(a.getParam("ValidCards")) + " " + String.valueOf(a.getParam("ChangeType"));
            if ((a.getApi() == ApiType.DestroyAll || a.getApi() == ApiType.ChangeZoneAll) && vc.contains("Creature") && vc.contains("powerGEX")) {
                sweep = true;
                if (a.getApi() == ApiType.DestroyAll) { isDestroy = true; }
            }
        }
        if (!choose || !sweep) { return null; }
        if (root.hasParam("Min")) { try { min = Math.max(min, Integer.parseInt(root.getParam("Min"))); } catch (NumberFormatException ignored) { } }
        if (root.hasParam("Max")) { try { max = Math.min(max, Integer.parseInt(root.getParam("Max"))); } catch (NumberFormatException ignored) { } }
        int bestN = max, bestV = Integer.MIN_VALUE, bo = 0, bm = 0;
        for (int n = max; n >= min; n--) {
            int v = 0, o = 0, m = 0;
            for (Card c : me.getGame().getCardsIn(ZoneType.Battlefield)) {
                if (!c.isCreature() || c.getNetPower() < n || (isDestroy && c.hasKeyword(Keyword.INDESTRUCTIBLE))) { continue; }
                final int pw = Math.max(1, c.getNetPower());
                if (me.isOpponentOf(c.getController())) { o += pw; v += pw; } else { m += pw; v -= pw; }
            }
            if (v > bestV) { bestV = v; bestN = n; bo = o; bm = m; }
        }
        return new int[]{bestN, bo, bm};
    }

    boolean wantAction(SpellAbility sa, String message) {
        final String t = (String.valueOf(message) + " " + (sa == null ? "" : String.valueOf(sa.getDescription()))).toLowerCase(java.util.Locale.ROOT);
        if (t.contains("repeat") && (sa == null || sa.getActivatingPlayer() != getPlayer())) { return false; }
        if (t.contains("repeat") && sa != null && sa.hasParam("RepeatOptional")) {
            final String rk = System.identityHashCode(sa) + "|" + getGame().getPhaseHandler().getTurn();
            if (!rk.equals(repKey)) { repKey = rk; repN = 0; }
            int mv = 0;
            try { if (sa.getHostCard() != null) { for (Object o : sa.getHostCard().getRemembered()) { if (o instanceof Card) { mv += ((Card) o).getCMC(); } } } } catch (RuntimeException e) { mv = 0; }
            return ++repN <= 6 && mv < 9;
        }
        return true;
    }

    @Override public int chooseNumber(SpellAbility sa, String title, List<Integer> values, Player relatedPlayer) {
        if (values.isEmpty()) { return 0; }
        int lo = values.get(0), hi = values.get(0);
        for (int v : values) { lo = Math.min(lo, v); hi = Math.max(hi, v); }
        final int want = number(sa, title, lo, hi);
        int best = values.get(0);
        for (int v : values) { if (Math.abs(v - want) < Math.abs(best - want)) { best = v; } }
        return best;
    }
    @Override public int chooseNumber(SpellAbility sa, String string, int min, int max, Map<String, Object> params) {
        try { final int[] sw = sweepN(getPlayer(), sa, min, max); if (sw != null) { return sw[0]; } } catch (RuntimeException e) { /* fallback */ }
        if (params != null && !params.isEmpty()) { return super.chooseNumber(sa, string, min, max, params); }
        return number(sa, string, min, max);
    }
    @Override public Object vote(SpellAbility sa, String prompt, List<Object> options, com.google.common.collect.ListMultimap<Object, Player> votes, Player forPlayer, boolean optional) {
        if (options == null || options.isEmpty()) { return null; }
        final List<GameEntity> ents = new ArrayList<>();
        for (Object o : options) { if (o instanceof GameEntity) { ents.add((GameEntity) o); } }
        if (ents.size() == options.size()) {
            final boolean helpVote = sa != null && sa.getActivatingPlayer() == getPlayer() && helpful(sa.getSubAbility());
            return pickEntity(ents, sa, helpVote);
        }
        final Object res = super.vote(sa, prompt, options, votes, forPlayer, optional);
        return res != null ? res : options.get(0);
    }
    static boolean pickPile1(int v1, int v2, String aiLogic, String desc, boolean oppCasts) {
        final String al = aiLogic == null ? "" : aiLogic.toLowerCase(Locale.ROOT);
        final String ds = desc == null ? "" : desc.toLowerCase(Locale.ROOT);
        boolean wantWorst = al.contains("worst") || al.contains("sacrifice") || al.contains("destroy")
                || ds.contains("sacrifice") || ds.contains("destroy");
        if (oppCasts) { wantWorst = !wantWorst; }
        return wantWorst ? v1 <= v2 : v1 >= v2;
    }
    @Override public boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceUp) {
        int v1 = 0, v2 = 0;
        for (Card c : pile1) { v1 += val(c); }
        for (Card c : pile2) { v2 += val(c); }
        final boolean oppCasts = sa != null && sa.getActivatingPlayer() != null && getPlayer().isOpponentOf(sa.getActivatingPlayer());
        return pickPile1(v1, v2, sa == null ? null : sa.getParam("AILogic"), sa == null ? null : sa.getDescription(), oppCasts);
    }
    @Override public boolean chooseFlipResult(SpellAbility sa, Player flipper, boolean call) { return true; }
    @Override public String chooseSector(Card assignee, String ai, List<String> sectors) { return sectors == null || sectors.isEmpty() ? null : sectors.get(0); }
    @Override public Player chooseStartingPlayer(boolean isFirstGame) { return getPlayer(); }
    @Override public List<Card> exertAttackers(List<Card> attackers) { return super.exertAttackers(attackers); }
    @Override public List<Card> enlistAttackers(List<Card> attackers) { return super.enlistAttackers(attackers); }
    @Override public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> l) { return new ArrayList<>(l); }
    @Override public String chooseProtectionType(SpellAbility sa, List<String> choices) {
        if (choices == null || choices.isEmpty()) { return null; }
        final String preferred = super.chooseProtectionType(sa, choices);
        final String fallback = preferred != null && choices.contains(preferred) ? preferred : choices.get(0);
        // The default ranking can keep selecting the same color after an untap.
        // Only reconsider redundant temporary protection on one friendly target.
        if (choices.size() < 2 || sa.getApi() != ApiType.Protection || sa.hasParam("Duration")
                || sa.hasParam("Radiance") || sa.getTargets().size() != 1) { return fallback; }
        final Card target = sa.getTargetCard();
        if (target == null || target.getController().isOpponentOf(getPlayer())
                || !target.hasKeyword("Protection from " + fallback)) { return fallback; }
        final var threats = getPlayer().getOpponents().getCreaturesInPlay();
        final List<String> available = new ArrayList<>();
        for (String color : choices) {
            if (!MagicColor.Constant.ONLY_COLORS.contains(color) || target.hasKeyword("Protection from " + color)) { continue; }
            // Adding a color can detach an Aura or Equipment.
            if (target.getAttachedCards().anyMatch(c -> c.isOfColor(color))) { continue; }
            if (threats.anyMatch(c -> c.isOfColor(color))) { available.add(color); }
        }
        return available.isEmpty() ? fallback : ComputerUtilCard.getMostProminentColor(threats, available);
    }
    @Override public forge.card.ICardFace chooseSingleCardFace(SpellAbility sa, List<forge.card.ICardFace> faces, String message) { return faces.isEmpty() ? null : faces.get(0); }
    @Override public forge.game.card.CardState chooseSingleCardState(SpellAbility sa, List<forge.game.card.CardState> states, String message, Map<String, Object> params) { return states.isEmpty() ? null : states.get(0); }
    @Override public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
        if (options == null || options.isEmpty()) { return null; }
        final String res = super.chooseKeywordForPump(options, sa, prompt, tgtCard);
        return res != null ? res : options.get(0);
    }

    Integer massValue(AbilitySub m) { return massNet(getPlayer(), m); }

    public List<AbilitySub> chooseModeForAbilityRule(SpellAbility sa, List<AbilitySub> possible0, int min, int num, boolean allowRepeat) {
        if (possible0 == null || possible0.isEmpty()) { return new ArrayList<>(); }
        if (sa != null && sa.getChosenList() != null && !sa.getChosenList().isEmpty()) {
            final List<AbilitySub> preset = new ArrayList<>();
            for (AbilitySub c : sa.getChosenList()) {
                if (c == null) { continue; }
                final String co = c.getSVar("CharmOrder");
                final String desc = c.getDescription();
                AbilitySub match = null;
                for (AbilitySub p : possible0) {
                    if (p == c || (co != null && !co.isEmpty() && co.equals(p.getSVar("CharmOrder")))
                            || (desc != null && desc.equals(p.getDescription()))) {
                        match = p;
                        break;
                    }
                }
                if (match != null) { preset.add(match); }
            }
            if (!preset.isEmpty()) { return preset; }
        }
        final int pawLimit = sa != null && sa.hasParam("Pawprint")
                ? AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("Pawprint"), sa) : Integer.MAX_VALUE;
        int pawSpent = 0;
        List<AbilitySub> possible = possible0;
        final Map<AbilitySub, Integer> mv = new HashMap<>();
        if (possible0.size() > 1) {
            boolean any = false;
            for (AbilitySub m : possible0) { final Integer v = massValue(m); if (v != null) { any = true; } mv.put(m, v == null ? 0 : v); }
            if (!any) {
                final Player me = getPlayer();
                final PhaseHandler ph = getGame() == null ? null : getGame().getPhaseHandler();
                boolean canAttackNow = false;
                if (me != null && ph != null && ph.getPlayerTurn() == me
                        && (ph.getPhase() == null || ph.getPhase().isBefore(PhaseType.COMBAT_DAMAGE))) {
                    for (Card c : me.getCreaturesInPlay()) {
                        if (c.isUntapped() && (!c.hasSickness() || c.hasKeyword(Keyword.HASTE))) { canAttackNow = true; break; }
                    }
                }
                if (!canAttackNow) {
                    for (AbilitySub m : possible0) {
                        if (m.getApi() == ApiType.Pump && !m.hasParam("Duration") && !m.isCurse() && m.getSubAbility() == null) {
                            mv.put(m, -1);
                            any = true;
                        }
                    }
                }
            }
            if (any) {
                possible = new ArrayList<>(possible0);
                possible.sort(Comparator.comparingInt((AbilitySub m) -> -mv.get(m)));
            }
        }
        final List<AbilitySub> r = new ArrayList<>();
        for (AbilitySub m : possible) {
            if (r.size() >= num) { break; }
            if (r.size() >= min && mv.getOrDefault(m, 0) < 0) { continue; }
            final int paw = m.hasParam("Pawprint") ? Integer.parseInt(m.getParam("Pawprint")) : 0;
            if (paw > 0 && pawSpent + paw > pawLimit) { continue; }
            boolean ok = true;
            if (m.usesTargeting()) {
                try {
                    if (m.getActivatingPlayer() == null) { m.setActivatingPlayer(getPlayer()); }
                    ok = !m.getTargetRestrictions().getAllCandidates(m).isEmpty() && !RlController.ownSideOnly(getPlayer(), m);
                } catch (RuntimeException e) { ok = false; }
            }
            if (ok && (r.size() >= Math.max(1, min) || m.hasParam("ModeCost")) && !modeAffordable(sa, r, m)) { ok = false; }
            if (ok) { r.add(m); pawSpent += paw; }
        }
        if (allowRepeat && !r.isEmpty()) {
            final AbilitySub best = r.get(0);
            while (r.size() < num) {
                final int paw = best.hasParam("Pawprint") ? Integer.parseInt(best.getParam("Pawprint")) : 0;
                if (paw > 0 && pawSpent + paw > pawLimit) { break; }
                if (r.size() >= Math.max(1, min) && !modeAffordable(sa, r, best)) { break; }
                r.add(best);
                pawSpent += paw;
            }
        }
        for (AbilitySub m : possible) {
            if (r.size() >= min || (!allowRepeat && r.contains(m))) { continue; }
            final int paw = m.hasParam("Pawprint") ? Integer.parseInt(m.getParam("Pawprint")) : 0;
            if (paw > 0 && pawSpent + paw > pawLimit) { continue; }
            r.add(m);
            pawSpent += paw;
        }
        return r;
    }

    boolean modeAffordable(SpellAbility sa, List<AbilitySub> chosen, AbilitySub m) {
        try {
            String esc = null;
            if (sa.getHostCard() != null) {
                for (forge.game.keyword.KeywordInterface ki : sa.getHostCard().getKeywords()) {
                    final String o = ki.getOriginal();
                    if (o != null && o.startsWith("Escalate:")) { esc = o.substring(9).split(":")[0]; }
                }
            }
            if (!m.hasParam("ModeCost") && esc == null) { return true; }
            final forge.game.mana.ManaCostBeingPaid c = ComputerUtilMana.calculateManaCost(sa.getPayCosts(), sa, getPlayer(), true, 0, false);
            final List<AbilitySub> all = new ArrayList<>(chosen);
            all.add(m);
            for (AbilitySub a : all) {
                if (a.hasParam("ModeCost")) {
                    final Cost mc = new Cost(a.getParam("ModeCost"), false);
                    if (mc.hasManaCost()) { c.addManaCost(mc.getTotalMana()); }
                }
            }
            if (esc != null) {
                final Cost ec = new Cost(esc, false);
                final int extra = all.size() - 1;
                if (extra > 0) {
                    for (forge.game.cost.CostPart part : ec.getCostParts()) {
                        if (part instanceof forge.game.cost.CostTapType) {
                            final forge.game.cost.CostTapType tt = (forge.game.cost.CostTapType) part;
                            final Integer per = tt.getAbilityAmount(sa);
                            final int have = forge.game.card.CardLists.filter(forge.game.card.CardLists.getValidCards(getPlayer().getCardsIn(ZoneType.Battlefield), tt.getType().split(";"), getPlayer(), sa.getHostCard(), sa), forge.game.card.CardPredicates.CAN_TAP).size();
                            if (per != null && per * extra > have) { return false; }
                        } else if (part instanceof forge.game.cost.CostDiscard) {
                            final Integer per = part.getAbilityAmount(sa);
                            if (per != null && per * extra > getPlayer().getCardsIn(ZoneType.Hand).size() - 1) { return false; }
                        } else if (part instanceof forge.game.cost.CostPayLife) {
                            final Integer per = part.getAbilityAmount(sa);
                            if (per != null && per * extra >= getPlayer().getLife()) { return false; }
                        }
                    }
                }
                if (!ec.hasManaCost()) { return true; }
                for (int i = 1; i < all.size(); i++) { c.addManaCost(ec.getTotalMana()); }
            }
            return ComputerUtilMana.canPayManaCost(c, sa, getPlayer(), false);
        } catch (RuntimeException e) { return true; }
    }

    int colorCount(byte mask) {
        int n = 0;
        for (Card c : getPlayer().getCardsIn(ZoneType.Hand)) { if ((c.getColor().getColor() & mask) != 0) { n += 2; } }
        for (Card c : getPlayer().getCardsIn(ZoneType.Battlefield)) { if ((c.getColor().getColor() & mask) != 0) { n++; } }
        return n;
    }

    byte bestColor(ColorSet colors) {
        final int[] supply = new int[5], need = new int[5];
        colorSupplyAndNeed(getPlayer(), supply, need);
        byte b = 0; int bn = Integer.MIN_VALUE;
        for (MagicColor.Color c : colors) {
            final byte m = c.getColorMask();
            final int idx = c == MagicColor.Color.WHITE ? 0 : c == MagicColor.Color.BLUE ? 1 : c == MagicColor.Color.BLACK ? 2 : c == MagicColor.Color.RED ? 3 : c == MagicColor.Color.GREEN ? 4 : -1;
            int sc = colorCount(m);
            if (idx >= 0 && need[idx] > 0) {
                sc += (supply[idx] == 0 ? 10000 : supply[idx] == 1 ? 500 : 50) + need[idx] * 10;
            }
            if (sc > bn) { bn = sc; b = m; }
        }
        return b == 0 ? MagicColor.WHITE : b;
    }

    @Override public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (sa != null && !sa.isManaAbility() && sa.hasParam("AILogic")) {
            final byte res = super.chooseColor(message, sa, colors);
            if (res != 0) { return res; }
        }
        return bestColor(colors);
    }
    @Override public byte chooseColorAllowColorless(String message, Card card, ColorSet colors) { return colors.countColors() == 0 ? 0 : bestColor(colors); }
    @Override public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        final List<MagicColor.Color> l = new ArrayList<>();
        for (MagicColor.Color c : options) { l.add(c); }
        final int[] supply = new int[5], need = new int[5];
        colorSupplyAndNeed(getPlayer(), supply, need);
        l.sort(Comparator.comparingInt((MagicColor.Color c) -> {
            final int idx = c == MagicColor.Color.WHITE ? 0 : c == MagicColor.Color.BLUE ? 1 : c == MagicColor.Color.BLACK ? 2 : c == MagicColor.Color.RED ? 3 : c == MagicColor.Color.GREEN ? 4 : -1;
            int sc = colorCount(c.getColorMask());
            if (idx >= 0 && need[idx] > 0) { sc += (supply[idx] == 0 ? 10000 : supply[idx] == 1 ? 500 : 50) + need[idx] * 10; }
            return -sc;
        }));
        final List<String> names = new ArrayList<>();
        final int take = Math.min(max, l.size());
        for (int i = 0; i < take; i++) { names.add(l.get(i).getName()); }
        return ColorSet.fromNames(names);
    }

    /** Keep spells with at least one way to use the offer. Forge checks stack targets
     * in getNumCandidates, whereas hasCandidates defers that check. */
    private <T extends GameEntity> FCollectionView<T> freeSpellOptions(FCollectionView<T> options, SpellAbility effect) {
        if (effect == null || effect.getApi() != ApiType.Play || !effect.hasParam("WithoutManaCost")
                || options.size() < 2) { return options; }
        final FCollection<T> available = new FCollection<>();
        for (T option : options) {
            if (!(option instanceof Card card) || card.isFaceDown() || card.hasPlayableLandFace()) { return options; }
            final List<SpellAbility> spells = AbilityUtils.getBasicSpellsFromPlayEffect(card, getPlayer());
            if (spells.isEmpty()) { return options; }
            for (SpellAbility spell : spells) {
                final var targets = spell.getTargetRestrictions();
                if (targets == null || targets.getMinTargets(card, spell) == 0 || targets.getNumCandidates(spell) > 0) {
                    available.add(option);
                    break;
                }
            }
        }
        return available.isEmpty() || available.size() == options.size() ? options : available;
    }

    @Override public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal, SpellAbility sa, String title,
                                                                         boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        final FCollectionView<T> l = freeSpellOptions(noCloneChain(optionList, sa), sa);
        final FCollectionView<T> use = l.isEmpty() ? optionList : l;
        final boolean isKeepChoice = sa != null
                && ((title != null && title.toLowerCase(java.util.Locale.ROOT).contains("keep"))
                    || (sa.getApi() == ApiType.ChooseCard && sa.getSubAbility() != null
                        && (sa.getSubAbility().getApi() == ApiType.SacrificeAll || sa.getSubAbility().getApi() == ApiType.DestroyAll)));
        final boolean pickMaxValCard = isKeepChoice || (sa != null && (sa.getApi() == ApiType.Clone
                || (sa.getApi() == ApiType.CopyPermanent && !String.valueOf(sa.getParam("ValidCards")).contains("YouCtrl"))
                || (sa.getApi() == ApiType.ChangeZone && "Battlefield".equals(sa.getParam("Destination"))
                    && (String.valueOf(sa.getParam("Origin")).contains("Graveyard") || String.valueOf(sa.getParam("Origin")).contains("Exile")))));
        if (pickMaxValCard && use != null && !use.isEmpty()) {
            T best = null; int bv = Integer.MIN_VALUE;
            for (T e : use) {
                if (!(e instanceof Card)) { best = null; break; }
                final Card c = (Card) e;
                final int raw = val(c);
                final int v = (isKeepChoice && c.getController() != null && getPlayer().isOpponentOf(c.getController())) ? -raw : raw;
                if (v > bv) { bv = v; best = e; }
            }
            if (best != null) { return best; }
        }
        if (use != null && !use.isEmpty() && isAttackDefenderChoice(getPlayer(), getGame(), use, sa, title)) {
            final T def = pickAttackDefender(getPlayer(), getGame().getCombat(), use, sa);
            if (def != null) { return def; }
        }
        return l.isEmpty() ? (isOptional ? null : pickEntity(optionList, sa, false)) : pickEntity(l, sa, false);
    }

    /** True when Forge is asking the attacking player to pick a defender for a creature/token entering tapped and attacking. */
    static <T extends GameEntity> boolean isAttackDefenderChoice(Player me, Game game, Iterable<T> options, SpellAbility sa, String title) {
        if (me == null || game == null) { return false; }
        final Combat combat = game.getCombat();
        if (combat == null || combat.getAttackingPlayer() != me) { return false; }
        final String tl = title == null ? "" : title.toLowerCase(Locale.ROOT);
        final boolean titleSays = tl.contains("attack") || tl.contains("defender");
        final boolean paramSays = sa != null && (sa.hasParam("Attacking") || sa.hasParam("TokenAttacking")
                || "True".equalsIgnoreCase(sa.getParam("TappedAndAttacking")) || "True".equalsIgnoreCase(sa.getParam("Attacking")));
        if (!titleSays && !paramSays) { return false; }
        boolean anyOpp = false;
        for (T e : options) {
            if (e instanceof Player) {
                if (!me.isOpponentOf((Player) e)) { return false; }
                anyOpp = true;
            } else if (e instanceof Card) {
                final Card c = (Card) e;
                final Player defPlayer = c.isBattle() ? c.getProtectingPlayer() : c.getController();
                if ((!c.isPlaneswalker() && !c.isBattle()) || defPlayer == null || !me.isOpponentOf(defPlayer)) { return false; }
                anyOpp = true;
            } else {
                return false;
            }
        }
        return anyOpp;
    }

    /** Pure combat-safety + life-pressure score for choosing a defender for a tapped-and-attacking creature/token. */
    static int scoreAttackDefender(int atkPow, int atkTou, boolean atkDeathtouch, int oppLife,
                                   int blockerCount, boolean hasLethalBlocker, boolean hasFreeEatBlocker, int maxBlockerPow) {
        return scoreAttackDefender(atkPow, atkTou, atkDeathtouch, oppLife, true, blockerCount, hasLethalBlocker, hasFreeEatBlocker, maxBlockerPow);
    }

    static int scoreAttackDefender(int atkPow, int atkTou, boolean atkDeathtouch, int oppLife, boolean isPlayerDefender,
                                   int blockerCount, boolean hasLethalBlocker, boolean hasFreeEatBlocker, int maxBlockerPow) {
        int sc = (100 - Math.min(100, Math.max(0, oppLife))) * 10 - blockerCount * 20 - maxBlockerPow * 5;
        if (blockerCount == 0) {
            sc += 10_000;
            if (isPlayerDefender && atkPow >= oppLife && oppLife > 0) { sc += 100_000; }
        } else if (!hasFreeEatBlocker) {
            sc += hasLethalBlocker ? 2_000 : 3_000;
        } else {
            sc -= 5_000;
        }
        return sc;
    }

    private static <T extends GameEntity> T pickAttackDefender(Player me, Combat combat, Iterable<T> options, SpellAbility sa) {
        Card atkCard = null;
        if (sa != null) {
            if (sa.getTargetCard() != null && sa.getTargetCard().isCreature()) { atkCard = sa.getTargetCard(); }
            else if (sa.getHostCard() != null && sa.getHostCard().isCreature()) { atkCard = sa.getHostCard(); }
        }
        final int basePow = atkCard != null ? Math.max(0, atkCard.getNetPower()) : 2;
        final boolean atkDS = atkCard != null && atkCard.hasKeyword(Keyword.DOUBLE_STRIKE);
        final boolean atkFS = atkDS || (atkCard != null && atkCard.hasKeyword(Keyword.FIRST_STRIKE));
        final boolean atkIndestr = atkCard != null && atkCard.hasKeyword(Keyword.INDESTRUCTIBLE);
        final boolean atkMenace = atkCard != null && (atkCard.hasKeyword(Keyword.MENACE) || atkCard.hasStartOfKeyword("CantBeBlockedByAmount LT2"));
        final int atkPow = basePow * (atkDS ? 2 : 1);
        final int atkTou = atkCard != null ? Math.max(1, atkCard.getNetToughness()) : 2;
        final boolean atkDeathtouch = atkCard != null && atkCard.hasKeyword(Keyword.DEATHTOUCH);
        T best = null;
        int bestScore = Integer.MIN_VALUE;
        for (T def : options) {
            final boolean isPlayer = def instanceof Player;
            final Player q = isPlayer ? (Player) def : (((Card) def).isBattle() ? ((Card) def).getProtectingPlayer() : ((Card) def).getController());
            if (q == null || q.hasLost()) { continue; }
            int blockers = 0, maxPow = 0;
            boolean lethalBlk = false, freeEat = false;
            for (Card b : q.getCreaturesInPlay()) {
                if (b.isTapped() || !CombatUtil.canBlock(b)) { continue; }
                if (atkCard != null) {
                    try { if (!CombatUtil.canBlock(atkCard, b)) { continue; } }
                    catch (RuntimeException ignored) { }
                }
                blockers++;
                final int bp = Math.max(0, b.getNetPower());
                final int bt = Math.max(0, b.getNetToughness());
                final boolean blkDS = b.hasKeyword(Keyword.DOUBLE_STRIKE);
                final boolean blkFS = blkDS || b.hasKeyword(Keyword.FIRST_STRIKE);
                final boolean blkIndestr = b.hasKeyword(Keyword.INDESTRUCTIBLE);
                final int blkDmg = bp * (blkDS ? 2 : 1);
                if (blkDmg > maxPow) { maxPow = blkDmg; }
                final boolean atkKillsInFS = atkFS && !blkFS && !blkIndestr && basePow > 0 && (atkDeathtouch || basePow >= bt);
                final boolean blkKillsInFS = blkFS && !atkFS && !atkIndestr && bp > 0 && (b.hasKeyword(Keyword.DEATHTOUCH) || bp >= atkTou);
                final boolean killsAtk = !atkIndestr && !atkKillsInFS && blkDmg > 0 && (b.hasKeyword(Keyword.DEATHTOUCH) || blkDmg >= atkTou);
                final boolean blkSurvives = blkIndestr || blkKillsInFS || (bt > atkPow && !atkDeathtouch);
                if (killsAtk) { lethalBlk = true; }
                if (killsAtk && blkSurvives) { freeEat = true; }
            }
            if (atkMenace && blockers < 2) { blockers = 0; lethalBlk = false; freeEat = false; maxPow = 0; }
            int sc = scoreAttackDefender(atkPow, atkTou, atkDeathtouch, q.getLife(), isPlayer, blockers, lethalBlk, freeEat, maxPow);
            if (!isPlayer && blockers == 0 && ((Card) def).isPlaneswalker() && atkPow >= ((Card) def).getCurrentLoyalty()) {
                sc += 500; // open kill on enemy planeswalker
            }
            if (sc > bestScore) { bestScore = sc; best = def; }
        }
        return best;
    }

    public static <T extends GameEntity> FCollectionView<T> noCloneChain(FCollectionView<T> l, SpellAbility sa) {
        if (sa == null || sa.getApi() != ApiType.Clone || l == null) { return l; }
        final forge.util.collect.FCollection<T> r = new forge.util.collect.FCollection<>();
        for (T e : l) { if (!(e instanceof Card) || !entersAsCopy((Card) e)) { r.add(e); } }
        return r;
    }
    static boolean entersAsCopy(Card c) {
        for (ReplacementEffect re : c.getReplacementEffects()) {
            final SpellAbility o = re.getOverridingAbility();
            if (re.getMode() == forge.game.replacement.ReplacementType.Moved && o != null && o.getApi() == ApiType.Clone) { return true; }
        }
        return false;
    }
    static boolean isNegativeCounterName(String counterName) {
        return counterName != null && counterName.matches("(?i).*(M1M1|STUN|POISON|DOOM|TIME|BLIGHT|CORRUPTION|INCARNATION|FATE|ICE|SHIELD_NEG|BOUNTY|FINALITY|SLIME|SUSPECT|BRIBERY|RAD|AGE|FADING).*");
    }

    /** Proliferate scoring: positive score = good to proliferate (own/ally positive counters or opp negative/poison counters). */
    static int proliferateScore(boolean isOpp, int posCounters, int negCounters) {
        return isOpp ? (negCounters - posCounters) : (posCounters - negCounters);
    }

    private static <T extends GameEntity> List<T> proliferateEntities(Player me, Iterable<T> options, int min, int max) {
        final List<T> all = new ArrayList<>();
        final Map<T, Integer> scores = new IdentityHashMap<>();
        for (T e : options) {
            all.add(e);
            final Player owner = e instanceof Player ? (Player) e : (e instanceof Card ? ((Card) e).getController() : null);
            final boolean opp = owner != null && me.isOpponentOf(owner);
            int pos = 0, neg = 0;
            for (CounterType ct : e.getCounters().elementSet()) {
                final int cnt = e.getCounters(ct);
                if (cnt <= 0) { continue; }
                if (isNegativeCounterName(String.valueOf(ct))) { neg += cnt; } else { pos += cnt; }
            }
            scores.put(e, proliferateScore(opp, pos, neg));
        }
        all.sort((a, b) -> Integer.compare(scores.getOrDefault(b, 0), scores.getOrDefault(a, 0)));
        final List<T> out = new ArrayList<>();
        for (T e : all) {
            if (out.size() >= max) { break; }
            if (out.size() >= min && scores.getOrDefault(e, 0) <= 0) { break; }
            out.add(e);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    @Override public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max, DelayedReveal delayedReveal, SpellAbility sa,
                                                                           String title, Player targetedPlayer, Map<String, Object> params) {
        if (sa != null && sa.getApi() == ApiType.Proliferate && optionList != null) {
            return proliferateEntities(getPlayer(), optionList, min, max);
        }
        List<T> r = pickEntities(optionList, min, max, sa, false);
        { final List<T> of = OptFree.take(this, sa, optionList, min, max, Look1.destOf(sa), r); if (of != null) { r = of; } }   // [FEAT10] ftab.fix.optfree (a)
        // [FEAT4 11-27] ftab.fix.cardlook: card-only entity choices of an effect with a known destination (Dig-like: "choose card(s) to exile")
        if (!Look1.CARDS || optionList == null || optionList.isEmpty() || sa == null) { return r; }
        final List<Card> cs = new ArrayList<>();
        for (T e : optionList) { if (!(e instanceof Card)) { return r; } cs.add((Card) e); }
        final List<Card> rl = new ArrayList<>();
        if (r != null) { for (T e : r) { rl.add((Card) e); } }
        final List<Card> l = Look1.cards(getPlayer(), sa, "CHOOSE_ENTITY", cs, min, max, Look1.destOf(sa), cs.get(0).isInZone(ZoneType.Library), rl);
        return l == null ? r : (List<T>) new ArrayList<GameEntity>(l);
    }
    // ==== [FEAT4 11-27] ftab.fix.cardlook / ftab.fix.modelook: the rule's answer, then the one-step look-ahead (Look1) may change it ====
    @Override public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional, Map<String, Object> params) {
        // "separate these cards into two piles" (another player then picks one): piles of equal worth, so whichever pile is taken
        // the chooser gets the least possible (the rule used to hand over every card in one pile)
        if (sa != null && sa.getApi() == ApiType.TwoPiles && sourceList != null && sourceList.size() >= 2 && min == 0) {
            try {
                final List<Card> byVal = new ArrayList<>();
                for (Card c : sourceList) { byVal.add(c); }
                byVal.sort((x, y) -> Integer.compare(val(y), val(x)));
                final CardCollection p1 = new CardCollection();
                int v1 = 0, v2 = 0;
                for (Card c : byVal) {
                    if (v1 <= v2 && p1.size() < max) { p1.add(c); v1 += Math.max(1, val(c)); } else { v2 += Math.max(1, val(c)); }
                }
                if (!p1.isEmpty() && p1.size() < sourceList.size()) { return p1; }
            } catch (RuntimeException ignored) { }
        }
        final CardCollectionView r = chooseCardsForEffectRule(sourceList, sa, title, min, max, isOptional, params);
        if (!Look1.CARDS || keepChoice(getPlayer(), sourceList, sa, max) != null) { return r; }
        final boolean fromLib = sourceList != null && !sourceList.isEmpty() && sourceList.get(0).isInZone(ZoneType.Library);
        final List<Card> l = Look1.cards(getPlayer(), sa, "CHOOSE_CARDS", sourceList, isOptional ? 0 : min, max, Look1.destOf(sa), fromLib, r == null ? null : new ArrayList<>(r));
        return l == null ? r : new CardCollection(l);
    }
    @Override public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, DelayedReveal delayedReveal,
                                                       String selectPrompt, boolean isOptional, Player decider) {
        final Card r = chooseSingleCardForZoneChangeRule(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
        if (!Look1.CARDS || (decider != null && decider != getPlayer())
                || karooReturn(destination, origin, sa, fetchList, getPlayer()) != null) { return r; }
        final List<Card> rl = new ArrayList<>(); if (r != null) { rl.add(r); }
        boolean safeFreeDrop = destination == ZoneType.Battlefield && origin != null && origin.contains(ZoneType.Hand)
                && r != null && !r.isAura() && (!r.isCreature() || r.getNetToughness() > 0);
        if (safeFreeDrop && r.getType().isLegendary()) {
            for (Card bf : getPlayer().getCardsIn(ZoneType.Battlefield)) {
                if (bf.getName().equals(r.getName())) { safeFreeDrop = false; break; }
            }
        }
        if (safeFreeDrop) {
            for (forge.game.trigger.Trigger t : r.getTriggers()) {
                final SpellAbility ex = t.getOverridingAbility();
                if (ex != null && ex.getApi() == ApiType.LosesGame) { safeFreeDrop = false; break; }
            }
        }
        final boolean freeHandToBf = safeFreeDrop;
        final List<Card> l = Look1.cards(getPlayer(), sa, "ZONE_CHANGE", fetchList, (isOptional && !freeHandToBf) ? 0 : 1, 1, destination, origin != null && origin.contains(ZoneType.Library), rl);
        return l == null ? r : l.isEmpty() ? (freeHandToBf ? r : null) : l.get(0);
    }
    @Override public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max,
                                                         DelayedReveal delayedReveal, String selectPrompt, Player decider) {
        final List<Card> r = chooseCardsForZoneChangeRule(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider);
        if (!Look1.CARDS || (decider != null && decider != getPlayer())) { return r; }
        final List<Card> l = Look1.cards(getPlayer(), sa, "ZONE_CHANGE", fetchList, min, max, destination, origin != null && origin.contains(ZoneType.Library), r);
        return l == null ? r : l;
    }
    @Override public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
        final CardCollectionView r = choosePermanentsToSacrificeRule(sa, min, max, valid, message);
        if (!Look1.CARDS || r == null || r.isEmpty()) { return r; }
        final List<Card> l = Look1.cards(getPlayer(), sa, "SACRIFICE", valid, r.size(), r.size(), null, false, new ArrayList<>(r));
        return l == null ? r : new CardCollection(l);
    }
    @Override public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection valid, int min, int max, CardCollectionView visibleToChooser) {
        final CardCollection r = chooseCardsToDiscardFromRule(p, sa, valid, min, max, visibleToChooser);
        if (!Look1.CARDS || p != getPlayer() || r == null || r.isEmpty()) { return r; }
        final List<Card> l = Look1.cards(getPlayer(), sa, "DISCARD", valid, r.size(), r.size(), null, false, new ArrayList<>(r));
        return l == null ? r : new CardCollection(l);
    }
    @Override public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible0, int min, int num, boolean allowRepeat) {
        final List<AbilitySub> r = chooseModeForAbilityRule(sa, possible0, min, num, allowRepeat);
        if (!Look1.MODES || sa == null || (sa.getChosenList() != null && !sa.getChosenList().isEmpty()) || allowRepeat) { return r; }
        final List<AbilitySub> l = Look1.modes(getPlayer(), sa, possible0, min, num, allowRepeat, r);
        return l == null ? r : l;
    }
    // ==== end FEAT4 cardlook / modelook ====
    public CardCollectionView chooseCardsForEffectRule(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional, Map<String, Object> params) {
        final CardCollection keep = keepChoice(getPlayer(), sourceList, sa, max);
        if (keep != null && (keep.size() >= Math.min(min, sourceList.size()) || isOptional)) { return keep; }
        if (isOptional && sa != null) {   // [FEAT10] ftab.fix.optfree (a): an obviously free gain is taken
            final List<Card> of = OptFree.take(this, sa, sourceList, 0, max, Look1.destOf(sa), null);
            if (of != null) { return new CardCollection(of); }
        }
        if (isOptional && min == 0 && sa != null && !helpful(sa)) {
            if (sa.getApi() == ApiType.Phases && sourceList != null && !sourceList.isEmpty()) {
                final CardCollection save = new CardCollection();
                final Player me = getPlayer();
                for (Card c : sourceList) {
                    if (save.size() >= max) { break; }
                    if (c.getController() != null && !me.isOpponentOf(c.getController()) && stackThreatensCard(getGame(), me, c)) {
                        save.add(c);
                    }
                }
                if (!save.isEmpty()) { return save; }
            }
            boolean hasOpp = false;
            if (sourceList != null) {
                for (Card c : sourceList) {
                    final Player owner = c.getController() != null ? c.getController() : c.getOwner();
                    if (owner != null && getPlayer().isOpponentOf(owner)) { hasOpp = true; break; }
                }
            }
            if (!hasOpp) { return new CardCollection(); }
        }
        boolean help = helpful(sa);
        // When choosing cards from an opponent's graveyard/zone for a helpful effect (e.g. Dawnbreak Reclaimer returning a
        // creature to an opponent's battlefield), pick their WEAKEST card rather than their strongest!
        if (help && sourceList != null && !sourceList.isEmpty()) {
            boolean allOpp = true;
            final Player me = getPlayer();
            for (Card c : sourceList) {
                final Player owner = c.getOwner() != null ? c.getOwner() : c.getController();
                if (owner == null || !me.isOpponentOf(owner)) { allOpp = false; break; }
            }
            if (allOpp) { help = false; }
        }
        return new CardCollection(pickEntities(sourceList, min, max, sa, help));
    }

    /** True when a spell or ability on the stack threatens to destroy, exile, bounce, steal, damage, or sacrifice card c. */
    static boolean stackThreatensCard(Game game, Player me, Card c) {
        if (game == null || me == null || c == null || game.getStack().isEmpty()) { return false; }
        try {
            for (SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility s = si.getSpellAbility();
                if (s == null) { continue; }
                for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                    final ApiType a = x.getApi();
                    if (a == null) { continue; }
                    if (a == ApiType.DestroyAll || a == ApiType.SacrificeAll || a == ApiType.DamageAll) {
                        return true;
                    }
                    if (a == ApiType.ChangeZoneAll && String.valueOf(x.getParam("Origin")).contains("Battlefield")) {
                        return true;
                    }
                    if (x.usesTargeting() && x.getTargets() != null && x.getTargets().contains(c)) {
                        if (a == ApiType.Destroy || a == ApiType.Sacrifice || a == ApiType.DealDamage
                                || a == ApiType.GainControl || a == ApiType.ExchangeControl || a == ApiType.Fight
                                || (a == ApiType.ChangeZone && !String.valueOf(x.getParam("Destination")).contains("Battlefield"))) {
                            return true;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    public static CardCollection keepChoice(Player me, CardCollectionView src, SpellAbility sa, int max) {
        if (sa == null || src == null) { return null; }
        boolean keepOf = false;
        for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
            if ((x.getApi() == ApiType.DestroyAll || x.getApi() == ApiType.SacrificeAll || x.getApi() == ApiType.ChangeZoneAll)
                    && String.valueOf(x.getParam("ValidCards") + x.getParam("ChangeType")).contains("nonChosenCard")) { keepOf = true; }
        }
        if (!keepOf) { return null; }
        final List<Card> mine = new ArrayList<>(), mate = new ArrayList<>();
        for (Card c : src) { if (c.getController() == me) { mine.add(c); } else if (!me.isOpponentOf(c.getController())) { mate.add(c); } }
        final Comparator<Card> best = (a, b) -> Integer.compare(val(b), val(a));
        mine.sort(best); mate.sort(best);
        final CardCollection out = new CardCollection();
        for (Card c : mine) { if (out.size() < max) { out.add(c); } }
        for (Card c : mate) { if (out.size() < max) { out.add(c); } }
        return out;
    }

    @Override public CardCollection chooseCardsForEffectMultiple(Map<String, CardCollection> validMap, SpellAbility sa, String title, boolean isOptional) {
        final CardCollection r = new CardCollection();
        if (validMap == null) { return r; }
        final boolean help = helpful(sa);
        if (isOptional && sa != null && !help) { return r; }
        for (Map.Entry<String, CardCollection> e : validMap.entrySet()) {
            final List<Card> left = new ArrayList<>();
            for (Card c : e.getValue()) { if (!r.contains(c)) { left.add(c); } }
            if (!left.isEmpty()) { final Card c = pickEntity(left, sa, help); if (c != null) { r.add(c); } }
        }
        return r;
    }

    static boolean toMySide(ZoneType destination) { return destination == ZoneType.Hand || destination == ZoneType.Battlefield; }

    public static int landColorMask(Card c) {
        if (c == null) { return 0; }
        int m = 0;
        if (c.getType().hasSubtype("Plains")) { m |= 1; }
        if (c.getType().hasSubtype("Island")) { m |= 2; }
        if (c.getType().hasSubtype("Swamp")) { m |= 4; }
        if (c.getType().hasSubtype("Mountain")) { m |= 8; }
        if (c.getType().hasSubtype("Forest")) { m |= 16; }
        if (c.isBasicLand() && m != 0) { return m; }
        boolean needFallback = false;
        try {
            for (forge.game.spellability.SpellAbility ab : c.getManaAbilities()) {
                if (ab.getApi() == forge.game.ability.ApiType.ManaReflected || ab.getManaPart() == null) {
                    needFallback = true;
                    continue;
                }
                String orig = ab.getManaPart().getOrigProduced();
                if (orig == null || orig.isEmpty() || orig.contains("Special") || orig.contains("Chosen") || orig.contains("ColorID") || orig.contains("NotedColors")) {
                    needFallback = true;
                    continue;
                }
                if (orig.contains("Any")) { m |= 31; continue; }
                for (String tok : orig.split("\\s+")) {
                    if ("W".equals(tok) || "White".equals(tok)) { m |= 1; }
                    else if ("U".equals(tok) || "Blue".equals(tok)) { m |= 2; }
                    else if ("B".equals(tok) || "Black".equals(tok)) { m |= 4; }
                    else if ("R".equals(tok) || "Red".equals(tok)) { m |= 8; }
                    else if ("G".equals(tok) || "Green".equals(tok)) { m |= 16; }
                }
            }
            if (needFallback) {
                // Conditional mana (e.g. Nykthos) evaluates the controller's board. Don't leave
                // a hypothetical activator attached to abilities on a land in hand.
                final List<SpellAbility> unset = new ArrayList<>();
                final Set<String> colors;
                try {
                    for (SpellAbility ab : c.getManaAbilities()) {
                        if (ab.getActivatingPlayer() == null) {
                            unset.add(ab);
                            ab.setActivatingPlayer(c.getController());
                        }
                    }
                    colors = c.getProducibleColors();
                } finally {
                    for (SpellAbility ab : unset) { ab.setActivatingPlayer(null); }
                }
                for (String s : colors) {
                    if ("W".equals(s) || "White".equals(s)) { m |= 1; }
                    else if ("U".equals(s) || "Blue".equals(s)) { m |= 2; }
                    else if ("B".equals(s) || "Black".equals(s)) { m |= 4; }
                    else if ("R".equals(s) || "Red".equals(s)) { m |= 8; }
                    else if ("G".equals(s) || "Green".equals(s)) { m |= 16; }
                }
            }
        } catch (RuntimeException e) { /* ignore */ }
        return m;
    }

    private static void addCostNeed(Card c, int weight, int[] need) {
        if (c == null || c.getManaCost() == null) { return; }
        int seen = 0;
        for (forge.card.mana.ManaCostShard sh : c.getManaCost()) {
            final byte cm = sh.getColorMask();
            if ((cm & MagicColor.WHITE) != 0) { need[0] += weight; seen |= 1; }
            if ((cm & MagicColor.BLUE) != 0) { need[1] += weight; seen |= 2; }
            if ((cm & MagicColor.BLACK) != 0) { need[2] += weight; seen |= 4; }
            if ((cm & MagicColor.RED) != 0) { need[3] += weight; seen |= 8; }
            if ((cm & MagicColor.GREEN) != 0) { need[4] += weight; seen |= 16; }
        }
        final byte col = c.getColor().getColor();
        for (int i = 0; i < 5; i++) {
            final byte b = i == 0 ? MagicColor.WHITE : i == 1 ? MagicColor.BLUE : i == 2 ? MagicColor.BLACK : i == 3 ? MagicColor.RED : MagicColor.GREEN;
            if ((col & b) != 0 && (seen & (1 << i)) == 0) { need[i] += weight; }
        }
    }

    public static void colorSupplyAndNeed(Player me, int[] supply, int[] need) {
        if (me == null) { return; }
        for (Card bf : me.getCardsIn(ZoneType.Battlefield)) {
            if (!bf.isLand() && bf.getManaAbilities().isEmpty()) { continue; }
            final int m = landColorMask(bf);
            for (int i = 0; i < 5; i++) { if ((m & (1 << i)) != 0) { supply[i]++; } }
        }
        for (Card h : me.getCardsIn(ZoneType.Hand)) { addCostNeed(h, 4, need); }
        try {
            for (Card cmd : me.getCommanders()) {
                addCostNeed(cmd, 4, need);
                if (cmd.getRules() != null && cmd.getRules().getColorIdentity() != null) {
                    final byte ci = cmd.getRules().getColorIdentity().getColor();
                    for (int i = 0; i < 5; i++) {
                        final byte b = i == 0 ? MagicColor.WHITE : i == 1 ? MagicColor.BLUE : i == 2 ? MagicColor.BLACK : i == 3 ? MagicColor.RED : MagicColor.GREEN;
                        if ((ci & b) != 0) { need[i] += 2; }
                    }
                }
            }
        } catch (RuntimeException e) { /* ignore */ }
        for (Card lib : me.getCardsIn(ZoneType.Library)) { addCostNeed(lib, 1, need); }
    }

    public static int scoreLandForFix(Card c, int[] supply, int[] need, boolean toBattlefield) {
        final int mask = landColorMask(c);
        int score = 0;
        for (int i = 0; i < 5; i++) {
            if ((mask & (1 << i)) == 0 || need[i] <= 0) { continue; }
            if (supply[i] == 0) { score += 10000 + 50 * need[i]; }
            else if (supply[i] == 1) { score += 500 + 15 * need[i]; }
            else { score += 40 + Math.min(20, need[i]); }
        }
        score += 80 * Integer.bitCount(mask);
        if (toBattlefield && c.getRules() != null) {
            final String txt = c.getRules().getOracleText();
            if (txt != null && (txt.contains("enters tapped") || txt.contains("enters the battlefield tapped"))) { score -= 25; }
            else { score += 25; }
        }
        return score;
    }

    private static boolean allLands(CardCollection fetchList) {
        if (fetchList == null || fetchList.isEmpty()) { return false; }
        for (Card c : fetchList) { if (!c.isLand()) { return false; } }
        return true;
    }

    public static Card bestLandToFetch(Player me, CardCollection fetchList, ZoneType destination) {
        if (!toMySide(destination) || !allLands(fetchList)) { return null; }
        final int[] supply = new int[5], need = new int[5];
        colorSupplyAndNeed(me, supply, need);
        // Count lands already in hand as available color supply so early fetchlands (e.g. T1-T3 Evolving Wilds)
        // prioritize genuinely missing colors (e.g. Plains) over duplicating a Forest/Island already sitting in hand.
        if (me != null) {
            for (Card h : me.getCardsIn(ZoneType.Hand)) {
                if (!h.isLand()) { continue; }
                final int m = landColorMask(h);
                for (int i = 0; i < 5; i++) { if ((m & (1 << i)) != 0) { supply[i]++; } }
            }
        }
        final boolean toBf = destination == ZoneType.Battlefield;
        Card best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Card c : fetchList) {
            final int s = scoreLandForFix(c, supply, need, toBf);
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return best;
    }

    public Card chooseSingleCardForZoneChangeRule(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, DelayedReveal delayedReveal,
                                                       String selectPrompt, boolean isOptional, Player decider) {
        final Card k = karooReturn(destination, origin, sa, fetchList, getPlayer());
        if (k != null) { return k; }
        if (origin != null && origin.contains(ZoneType.Library)) {
            final Card lf = bestLandToFetch(getPlayer(), fetchList, destination);
            if (lf != null) { return lf; }
            if (toMySide(destination) && getPlayer().getLandsInPlay().size() < 3) {
                boolean hasLandInHand = false;
                for (Card h : getPlayer().getCardsIn(ZoneType.Hand)) { if (h.isLand()) { hasLandInHand = true; break; } }
                if (!hasLandInHand && fetchList != null) {
                    final CardCollection lands = new CardCollection();
                    for (Card c : fetchList) { if (c.isLand()) { lands.add(c); } }
                    final Card l = bestLandToFetch(getPlayer(), lands, destination);
                    if (l != null) { return l; }
                }
            }
        }
        final boolean fromBfToHand = destination == ZoneType.Hand && origin != null && origin.contains(ZoneType.Battlefield);
        if (toMySide(destination) && !fromBfToHand && fetchList != null && !fetchList.isEmpty()) { return best(fetchList); }
        return pickEntity(fetchList, sa, toMySide(destination) && !fromBfToHand);
    }

    public static Card karooReturn(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, Player me) {
        if (destination != ZoneType.Hand || origin == null || !origin.contains(ZoneType.Battlefield) || sa == null || fetchList == null || fetchList.isEmpty()) { return null; }
        final Card host = sa.getHostCard();
        for (Card c : fetchList) { if (!c.isLand() || c.getController() != me) { return null; } }
        Card best = null; int bv = Integer.MIN_VALUE;
        for (Card c : fetchList) {
            if (c == host || (host != null && c.getId() == host.getId())) { continue; }
            final int v = (c.isTapped() ? 2 : 0) + (c.isBasicLand() ? 1 : 0);
            if (v > bv) { bv = v; best = c; }
        }
        return best != null ? best : fetchList.get(0);
    }

    public List<Card> chooseCardsForZoneChangeRule(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max,
                                                         DelayedReveal delayedReveal, String selectPrompt, Player decider) {
        if (origin != null && origin.contains(ZoneType.Library) && toMySide(destination) && allLands(fetchList) && max > 0) {
            final int[] supply = new int[5], need = new int[5];
            colorSupplyAndNeed(getPlayer(), supply, need);
            final boolean toBf = destination == ZoneType.Battlefield;
            final List<Card> left = new ArrayList<>(fetchList), out = new ArrayList<>();
            final int want = Math.min(max, left.size());
            for (int k = 0; k < want; k++) {
                Card best = null; int bestScore = Integer.MIN_VALUE;
                for (Card c : left) {
                    final int s = scoreLandForFix(c, supply, need, toBf);
                    if (s > bestScore) { bestScore = s; best = c; }
                }
                if (best == null) { break; }
                out.add(best);
                left.remove(best);
                final int m = landColorMask(best);
                for (int i = 0; i < 5; i++) { if ((m & (1 << i)) != 0) { supply[i]++; } }
            }
            if (out.size() >= Math.min(min, fetchList.size())) { return out; }
        }
        final boolean fromBfToHand = destination == ZoneType.Hand && origin != null && origin.contains(ZoneType.Battlefield);
        if (toMySide(destination) && !fromBfToHand && fetchList != null && !fetchList.isEmpty()) {
            final List<Card> sorted = new ArrayList<>(fetchList);
            sorted.sort(Comparator.comparingInt((Card c) -> -val(c)));
            return new ArrayList<>(sorted.subList(0, Math.min(max, sorted.size())));
        }
        return pickEntities(fetchList, min, max, sa, toMySide(destination) && !fromBfToHand);
    }
    public CardCollectionView choosePermanentsToSacrificeRule(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
        final Player me = getPlayer();
        final List<Card> l = new ArrayList<>();
        for (Card c : valid) { l.add(c); }
        l.sort(Comparator.comparingInt(c -> sacVal(c, me)));
        final int take = (min == 0 && max > 0 && sa != null && (sa.isEmerge() || sa.isOffering())) ? 1 : min;
        return new CardCollection(l.subList(0, Math.min(take, l.size())));
    }
    @Override public CardCollectionView choosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
        return new CardCollection(pickEntities(valid, min, max, sa, false));
    }
    @Override public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid) {
        final List<Card> l = new ArrayList<>();
        for (Card c : valid) { if (l.size() < Math.min(max, valid.size())) { l.add(c); } }
        return new CardCollection(l);
    }

    List<Card> leastNeeded(Iterable<Card> from, int n) {
        final Player me = getPlayer();
        final int landsInPlay = me.getLandsInPlay().size();
        int landsInHand = 0;
        for (Card c : me.getCardsIn(ZoneType.Hand)) { if (c.isLand()) { landsInHand++; } }
        final boolean flooded = landsInPlay >= 6 || (landsInPlay >= 4 && landsInHand >= 3);
        final int[] supply = new int[5], need = new int[5];
        colorSupplyAndNeed(me, supply, need);
        final List<Card> l = new ArrayList<>();
        for (Card c : from) { l.add(c); }
        l.sort(Comparator.comparingInt((Card c) -> {
            if (c.isLand()) {
                if (flooded) { return 10; }
                final int m = landColorMask(c);
                for (int i = 0; i < 5; i++) {
                    if ((m & (1 << i)) != 0 && supply[i] == 0 && need[i] > 0) { return 2000; }
                }
                return 1000;
            }
            int v = val(c);
            try {
                if (c.hasKeyword(Keyword.FLASHBACK) || c.hasKeyword(Keyword.DISTURB) || c.hasKeyword(Keyword.JUMP_START)
                        || c.hasKeyword(Keyword.UNEARTH) || c.hasKeyword(Keyword.ESCAPE)) { v -= 80; }
            } catch (RuntimeException ignored) { }
            return v;
        }));
        return l.subList(0, Math.max(0, Math.min(n, l.size())));
    }

    @Override public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int n) { return new CardCollection(leastNeeded(getPlayer().getCardsIn(ZoneType.Hand), n)); }
    @Override public CardCollectionView chooseCardsToDiscardUnlessType(int num, CardCollectionView hand, String[] uTypes, SpellAbility sa) {
        if (uTypes != null && uTypes.length > 0 && hand != null) {
            final List<Card> matching = new ArrayList<>();
            for (Card c : hand) { if (c.isValid(uTypes, getPlayer(), sa == null ? null : sa.getHostCard(), sa)) { matching.add(c); } }
            // "discard two cards unless you discard a land": one land is the cheap answer only when I can spare it. Short of lands
            // (fewer than five counting the battlefield and the rest of my hand) two spells go instead (S0 threw Reliquary Tower
            // away on two lands with a ten-card hand and then sat on four lands for the game)
            if (!matching.isEmpty() && matching.get(0).isLand()) {
                int handLands = 0, others = 0;
                for (Card c : hand) { if (c.isLand()) { handLands++; } else { others++; } }
                if (getPlayer().getLandsInPlay().size() + handLands - 1 < 5 && others >= num) {
                    final List<Card> spells = new ArrayList<>();
                    for (Card c : hand) { if (!c.isLand()) { spells.add(c); } }
                    return new CardCollection(leastNeeded(spells, num));
                }
            }
            if (!matching.isEmpty()) { return new CardCollection(leastNeeded(matching, 1)); }
        }
        return new CardCollection(leastNeeded(hand, num));
    }
    public CardCollection chooseCardsToDiscardFromRule(Player p, SpellAbility sa, CardCollection valid, int min, int max, CardCollectionView visibleToChooser) {
        if (!getPlayer().isOpponentOf(p)) { return new CardCollection(leastNeeded(valid, min)); }
        final List<Card> l = new ArrayList<>();
        for (Card c : valid) { l.add(c); }
        l.sort(Comparator.comparingInt((Card c) -> c.isLand() ? 1000 : -c.getCMC()));
        return new CardCollection(l.subList(0, Math.min(max, l.size())));
    }

    boolean wantOnTop(Card c) {
        final int landsBf = getPlayer().getLandsInPlay().size();
        int landsHand = 0;
        for (Card h : getPlayer().getCardsIn(ZoneType.Hand)) { if (h.isLand()) { landsHand++; } }
        return c.isLand() ? (landsBf + landsHand < 5) : c.getCMC() <= landsBf + 2;
    }
    @Override public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        final CardCollection a = new CardCollection(), b = new CardCollection();
        for (Card c : topN) { (wantOnTop(c) ? a : b).add(c); }
        return ImmutablePair.of(a, b);
    }
    @Override public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        final CardCollection a = new CardCollection(), b = new CardCollection();
        for (Card c : topN) {
            boolean gy = false;
            try {
                gy = c.hasKeyword(Keyword.FLASHBACK) || c.hasKeyword(Keyword.DISTURB) || c.hasKeyword(Keyword.JUMP_START)
                        || c.hasKeyword(Keyword.UNEARTH) || c.hasKeyword(Keyword.ESCAPE);
            } catch (RuntimeException ignored) { }
            (!gy && wantOnTop(c) ? a : b).add(c);
        }
        return ImmutablePair.of(a, b);
    }
    @Override public boolean willPutCardOnTop(Card c) { return wantOnTop(c); }

    @Override public boolean mulliganKeepHand(Player first, int cardsToReturn) {
        int lands = 0;
        final CardCollectionView hand = getPlayer().getCardsIn(ZoneType.Hand);
        for (Card c : hand) { if (c.isLand()) { lands++; } }
        return cardsToReturn >= 2 || lands >= 2 && lands <= hand.size() - 2;
    }
    @Override public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        final MulliganTucker mt = MULL_TUCKER;
        if (mt != null && hand != null && cardsToReturn > 0 && cardsToReturn < hand.size()) {
            try {
                final CardCollectionView r = mt.tuck(getPlayer(), hand, cardsToReturn);
                if (r != null && r.size() == cardsToReturn) { return r; }
            } catch (RuntimeException ignored) { }
        }
        return new CardCollection(leastNeeded(hand, cardsToReturn));
    }

    static boolean has(Card c, Keyword k) { return c.hasKeyword(k); }
    static boolean firstStrike(Card c) { return has(c, Keyword.FIRST_STRIKE) || has(c, Keyword.DOUBLE_STRIKE); }
    static boolean kills(Card x, Card y) {
        final int p = Math.max(0, x.getNetPower()) * (has(x, Keyword.DOUBLE_STRIKE) ? 2 : 1);
        return p > 0 && !has(y, Keyword.INDESTRUCTIBLE) && (has(x, Keyword.DEATHTOUCH) || p >= y.getLethalDamage());
    }
    static boolean killsInFirstStrike(Card x, Card y) {
        final int p = Math.max(0, x.getNetPower());
        return p > 0 && !has(y, Keyword.INDESTRUCTIBLE) && (has(x, Keyword.DEATHTOUCH) || p >= y.getLethalDamage());
    }
    static boolean survives(Card a, Card b) { return !kills(b, a) || firstStrike(a) && !firstStrike(b) && killsInFirstStrike(a, b); }

    public static void attack(Player me, Combat combat) {
        final List<GameEntity> defs = new ArrayList<>();
        for (GameEntity d : combat.getDefenders()) { if (d instanceof Player && me.isOpponentOf((Player) d)) { defs.add(d); } }
        defs.sort(Comparator.comparingInt((GameEntity d) -> ((Player) d).getLife()).thenComparingInt(d -> -boardVal((Player) d)));
        for (GameEntity d : combat.getDefenders()) { if (!defs.contains(d)) { defs.add(d); } }
        for (GameEntity target : defs) {
            final List<Card> cands = attackAt(me, combat, target);
            if (CombatUtil.validateAttackers(combat)) { return; }
            for (Card c : cands) { if (!combat.isAttacking(c)) { combat.addAttacker(c, target); } }
            if (CombatUtil.validateAttackers(combat)) { return; }
            combat.clearAttackers();
        }
        for (Map.Entry<Card, GameEntity> e : combat.getAttackConstraints().getLegalAttackers().getLeft().entrySet()) {
            combat.addAttacker(e.getKey(), e.getValue());
        }
    }

    static int boardVal(Player p) { int v = 0; for (Card c : p.getCreaturesInPlay()) { v += val(c); } return v; }

    static List<Card> attackAt(Player me, Combat combat, GameEntity target) {
        final Player def = target instanceof Player ? (Player) target : null;
        final List<Card> cands = new ArrayList<>();
        final List<Integer> pows = new ArrayList<>();
        int pow = 0;
        for (Card c : me.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c, target)) {
                cands.add(c);
                final int p = Math.max(0, c.getNetPower()) * (has(c, Keyword.DOUBLE_STRIKE) ? 2 : 1);
                pows.add(p); pow += p;
            }
        }
        if (cands.isEmpty()) { return cands; }
        final List<Card> blockers = new ArrayList<>();
        if (def != null) { for (Card b : def.getCreaturesInPlay()) { if (CombatUtil.canBlock(b)) { blockers.add(b); } } }
        pows.sort(Comparator.reverseOrder());
        int through = pow;
        for (int k = 0; k < blockers.size() && k < pows.size(); k++) { through -= pows.get(k); }
        final boolean lethal = def != null && through >= def.getLife();
        for (Card c : cands) {
            boolean go = c.getNetPower() > 0;
            if (go && !lethal) {
                for (Card b : blockers) {
                    if (!CombatUtil.canBlock(c, b) || survives(c, b)) { continue; }
                    if (survives(b, c) || val(b) < val(c)) { go = false; break; }
                }
            }
            if (go) { combat.addAttacker(c, target); }
        }
        return cands;
    }

    @Override public void declareAttackers(Player attacker, Combat combat) { attack(attacker, combat); }

    static double blockVal(Card a, Card b, boolean lethalLeft) {
        final boolean kill = kills(b, a) && (!firstStrike(a) || firstStrike(b) || !kills(a, b));
        final boolean live = survives(b, a);
        final int va = val(a), vb = val(b);
        double v = kill && live ? 3 + va / 1000.0 : live ? 2 + a.getNetPower() / 10.0
                : kill && va >= vb ? 1 + (va - vb) / 1000.0 : 0;
        if (lethalLeft && a.getNetPower() > 0) { v = Math.max(v, 0.1 + a.getNetPower() / 10.0) + 4; }
        return v;
    }

    public static void block(Player me, Combat combat) {
        final List<Card> atk = new ArrayList<>();
        int inc = 0;
        for (Card a : combat.getAttackers()) {
            final GameEntity d = combat.getDefenderByAttacker(a);
            if (d == me || d instanceof Card && (((Card) d).isBattle() ? ((Card) d).getProtectingPlayer() == me : ((Card) d).getController() == me)) {
                atk.add(a);
                if (d == me) { inc += Math.max(0, a.getNetPower()) * (has(a, Keyword.DOUBLE_STRIKE) ? 2 : 1); }
            }
        }
        if (atk.isEmpty()) { return; }
        atk.sort(Comparator.comparingInt((Card a) -> -a.getNetPower()));
        final List<Card> bl = new ArrayList<>();
        for (Card b : me.getCreaturesInPlay()) { if (CombatUtil.canBlock(b, combat)) { bl.add(b); } }
        final java.util.Set<Card> taken = new java.util.HashSet<>();
        int left = inc;
        final Map<Card, Double> bestV = new HashMap<>();
        for (Card b : bl) {
            double m = 0;
            for (Card a : atk) { if (CombatUtil.canBlock(a, b)) { m = Math.max(m, blockVal(a, b, false)); } }
            bestV.put(b, m);
        }
        bl.sort(Comparator.comparingDouble((Card b) -> -bestV.get(b)));
        for (Card b : bl) {
            Card pick = null; double pv = 0.5;
            for (Card a : atk) {
                if (taken.contains(a) || !CombatUtil.canBlock(a, b, combat) || !CombatUtil.canAttackerBeBlockedWithAmount(a, 1, combat)) { continue; }
                final double v = blockVal(a, b, left >= me.getLife() && combat.getDefenderByAttacker(a) == me);
                if (v > pv) { pv = v; pick = a; }
            }
            if (pick == null) { continue; }
            combat.addBlocker(pick, b); taken.add(pick);
            if (combat.getDefenderByAttacker(pick) == me && !has(pick, Keyword.TRAMPLE)) { left -= Math.max(0, pick.getNetPower()) * (has(pick, Keyword.DOUBLE_STRIKE) ? 2 : 1); }
        }
        for (Card a : atk) {
            if (taken.contains(a) || !CombatUtil.canAttackerBeBlockedWithAmount(a, 2, combat)) { continue; }
            final List<Card> free = new ArrayList<>();
            for (Card b : bl) { if (combat.getAttackersBlockedBy(b).isEmpty() && CombatUtil.canBlock(a, b)) { free.add(b); } }
            Card x = null, y = null; double bestCost = Double.MAX_VALUE;
            for (int u = 0; u < free.size(); u++) {
                for (int w = u + 1; w < free.size(); w++) {
                    final Card b1 = free.get(u), b2 = free.get(w);
                    final int dmg = (has(b1, Keyword.DEATHTOUCH) || has(b2, Keyword.DEATHTOUCH)) ? 999 : Math.max(0, b1.getNetPower()) + Math.max(0, b2.getNetPower());
                    if (has(a, Keyword.INDESTRUCTIBLE) || dmg < a.getLethalDamage()) { continue; }
                    final double cost = (kills(a, b1) ? val(b1) : 0) + (kills(a, b2) ? val(b2) : 0);
                    if (cost < val(a) && cost < bestCost) { bestCost = cost; x = b1; y = b2; }
                }
            }
            if (x != null) { combat.addBlocker(a, x); combat.addBlocker(a, y); taken.add(a); }
        }
        if (CombatUtil.validateBlocks(combat, me) != null) {
            for (Card a : atk) {
                final CardCollection bs = combat.getBlockers(a);
                if (bs.size() == 1 && !CombatUtil.canAttackerBeBlockedWithAmount(a, 1, combat)) { combat.undoBlockingAssignment(bs.get(0)); }
            }
        }
        if (CombatUtil.validateBlocks(combat, me) != null || me.getSharedTeam().size() > 1 && CombatUtil.validateTeamBlock(combat, me) != null) {
            for (Card b : new ArrayList<>(combat.getAllBlockers())) { if (b.getController() == me) { combat.undoBlockingAssignment(b); } }
        }
    }

    @Override public void declareBlockers(Player defender, Combat combat) { block(defender, combat); }

    // ==== [INLINE2 11-27] ftab.fix.inblk2: OurAi.block with the engine's combat prediction ====
    /** b blocking a destroys a: stock Forge's ComputerUtilCombat.canDestroyAttacker (protection, prevention, first / double
     *  strike, deathtouch, indestructible / shields, "destroy what it damages" triggers, static P/T bonuses); keyword test on a throw */
    static boolean eKills(Player me, Card a, Card b, Combat combat) {
        return eKills(me, a, b, combat, false);
    }
    private static boolean eKills(Player me, Card a, Card b, Combat combat, boolean checked) {
        try {
            if (!checked && forge.ai.ComputerUtilCombat.canDestroyAttacker(me, a, b, combat, true)) { return true; }
            final int how = destroysDamaged(b);      // the helper misses "destroy / exile the creature it deals combat damage to"
            return how > 0 && (how == 2 || a.canBeDestroyed()) && b.getNetCombatDamage() > 0
                    && forge.ai.ComputerUtilCombat.predictDamageTo(a, b.getNetCombatDamage(), b, true) > 0
                    && !forge.ai.ComputerUtilCombat.canDestroyBlockerBeforeFirstStrike(b, a, true);
        }
        catch (RuntimeException e) { Lines.INBLK2_CNT.incrementAndGet(2); return kills(b, a) && (!firstStrike(a) || firstStrike(b) || !kills(a, b)); }
    }
    /** b survives blocking a: !ComputerUtilCombat.canDestroyBlocker (+ the attacker's destroy-what-it-damages trigger) */
    static boolean eLives(Player me, Card a, Card b, Combat combat) {
        try {
            if (forge.ai.ComputerUtilCombat.canDestroyBlocker(me, b, a, combat, true)) { return false; }
            final int how = destroysDamaged(a);
            return !(how > 0 && (how == 2 || b.canBeDestroyed()) && a.getNetCombatDamage() > 0
                    && forge.ai.ComputerUtilCombat.predictDamageTo(b, a.getNetCombatDamage(), a, true) > 0
                    && !forge.ai.ComputerUtilCombat.canDestroyAttackerBeforeFirstStrike(a, b, combat, true));
        }
        catch (RuntimeException e) { Lines.INBLK2_CNT.incrementAndGet(2); return survives(b, a); }
    }
    /** 1 = c has "whenever this deals (combat) damage to a creature, destroy that creature", 2 = "... exile that creature",
     *  0 = neither (a DamageDone trigger with ValidSource Self / ValidTarget Creature executing Destroy / ChangeZone to Exile on
     *  the damaged card); a general combat mechanic read from the card's trigger, no names */
    static int destroysDamaged(Card c) {
        for (forge.game.trigger.Trigger t : c.getTriggers()) {
            if (t.getMode() != forge.game.trigger.TriggerType.DamageDone) { continue; }
            final String src = t.getParam("ValidSource"), tgt = t.getParam("ValidTarget"), ex = t.getParam("Execute");
            if (src == null || !src.contains("Self") || tgt == null || !tgt.startsWith("Creature") || ex == null) { continue; }
            final String sv = c.getSVar(ex);
            if (sv == null || !sv.contains("Defined$ TriggeredTarget")) { continue; }
            if (sv.contains("DB$ Destroy")) { return 1; }
            if (sv.contains("DB$ ChangeZone") && sv.contains("Destination$ Exile")) { return 2; }
        }
        return 0;
    }
    /** blockVal's classes with the engine test: kill-and-survive 3 > safe 2 > even-or-better trade 1 > nothing 0; +4 chump when lethal */
    static double blockVal2(Player me, Card a, Card b, Combat combat, boolean lethalLeft, Map<Long, boolean[]> memo) {
        final long k = (long) a.getId() << 32 | (b.getId() & 0xffffffffL);
        boolean[] kl = memo.get(k);
        if (kl == null) { kl = new boolean[] { eKills(me, a, b, combat), eLives(me, a, b, combat) }; memo.put(k, kl); }
        final boolean kill = kl[0], live = kl[1];
        final int va = val(a), vb = val(b);
        double v = kill && live ? 3 + va / 1000.0 : live ? 2 + a.getNetPower() / 10.0
                : kill && va >= vb ? 1 + (va - vb) / 1000.0 : 0;
        if (lethalLeft && a.getNetPower() > 0) { v = Math.max(v, 0.1 + a.getNetPower() / 10.0) + 4; }
        return v;
    }
    /** what a gang block loses: the attacker assigns its damage most valuable blocker first (as OurAi.orderBlockers /
     *  assignCombatDamage), lethal damage to each blocker it can destroy (engine test) while damage is left */
    static int gangLoss(Player me, Card a, List<Card> bs, Combat combat) {
        return gangLoss(me, a, bs, combat, null, OurAi::val);
    }

    private record DamageQuery(Card blocker, int available) {}

    private static long lethalCost(Player me, Card a, Card b, Combat combat, int dmg) {
        if (eLives(me, a, b, combat)) { return Long.MAX_VALUE; }
        try { return has(a, Keyword.DEATHTOUCH) ? 1 : forge.ai.ComputerUtilCombat.getEnoughDamageToKill(b, dmg, a, true); }
        catch (RuntimeException e) { return Math.max(1, b.getLethalDamage()); }
    }

    private static int gangLoss(Player me, Card a, List<Card> bs, Combat combat, Map<DamageQuery, Long> costs,
                                java.util.function.ToIntFunction<Card> value) {
        int dmg = Math.max(0, a.getNetPower()) * (has(a, Keyword.DOUBLE_STRIKE) ? 2 : 1);
        final List<Card> o = new ArrayList<>(bs);
        o.sort(Comparator.comparingInt((Card b) -> -value.applyAsInt(b)));
        int loss = 0;
        for (Card b : o) {
            if (dmg <= 0) { break; }
            final long need = costs == null ? lethalCost(me, a, b, combat, dmg)
                    : costs.computeIfAbsent(new DamageQuery(b, dmg), q -> lethalCost(me, a, b, combat, q.available()));
            if (need <= dmg) { loss += value.applyAsInt(b); dmg -= need; }
        }
        return loss;
    }
    /** the pair (b1, b2) destroys a together: both added to the combat, ComputerUtilCombat.attackerWouldBeDestroyed, taken back */
    static boolean gangKills(Player me, Card a, Card b1, Card b2, Combat combat) {
        final boolean add1 = !combat.getBlockers(a).contains(b1), add2 = !combat.getBlockers(a).contains(b2);
        try {
            if (add1) { combat.addBlocker(a, b1); }
            if (add2) { combat.addBlocker(a, b2); }
            // Forge has already called canDestroyAttacker for every non-wither
            // blocker. Still check damage triggers and any skipped blockers.
            return forge.ai.ComputerUtilCombat.attackerWouldBeDestroyed(me, a, combat)
                    || eKills(me, a, b1, combat, !b1.isWitherDamage())
                    || eKills(me, a, b2, combat, !b2.isWitherDamage());
        } catch (RuntimeException e) {
            Lines.INBLK2_CNT.incrementAndGet(2);
            final int dmg = (has(b1, Keyword.DEATHTOUCH) || has(b2, Keyword.DEATHTOUCH)) ? 999 : Math.max(0, b1.getNetPower()) + Math.max(0, b2.getNetPower());
            return !has(a, Keyword.INDESTRUCTIBLE) && dmg >= a.getLethalDamage();
        } finally {
            if (add2) { combat.undoBlockingAssignment(b2); }
            if (add1) { combat.undoBlockingAssignment(b1); }
        }
    }
    /** OurAi.block, same order and priorities, with (1) the engine's kill / survive test instead of keywords and (2) gang blocks
     *  costed by what the attacker can actually kill: for an attacker that no single block destroys (unblocked, or blocked
     *  safely / as a chump), a pair that destroys it is taken when it loses nothing (kill-and-survive beats a safe block), or,
     *  for an unblocked attacker, when the loss is at most the attacker's value (even-or-better trade). A pair for an attacker
     *  that already has a blocker keeps that blocker (a chump-when-lethal block stays a block). Only in-line blocks use it. */
    public static void block2(Player me, Combat combat) {
        clearAiCache();
        try { block2x(me, combat); } finally { clearAiCache(); }
    }
    /** [LEAK 11-27] stock Forge's forge.ai.AiCache is a static, never-bounded multimap; ComputerUtilCombat.predictDamageTo(...,
     *  isCombat=true) (called by canDestroyAttacker / canDestroyBlocker / attackerWouldBeDestroyed / getEnoughDamageToKill)
     *  stores "isPreventCombatDamageThisTurn" with the Game as its key, and evaluateBoardPosition / aiLifeInDanger store Players.
     *  Forge clears it only in AiController.chooseSpellAbilityToPlayImpl, which never runs for our seats, so each finished game
     *  stayed reachable (~17 MB per replayed position) and a cached answer went stale inside a game (a fog cast in a line).
     *  Cleared through its public API around every use of the Forge combat helpers and at the end of every search. */
    static void clearAiCache() {
        try { forge.ai.AiCache.clear(); } catch (LinkageError | RuntimeException e) {
            if (!AICACHE_WARNED) { AICACHE_WARNED = true; System.out.println("WARNING forge.ai.AiCache.clear unavailable (" + e + "): Forge AI cache not cleared"); }
        }
    }
    static volatile boolean AICACHE_WARNED;
    static void block2x(Player me, Combat combat) {
        final List<Card> atk = new ArrayList<>();
        int inc = 0;
        for (Card a : combat.getAttackers()) {
            final GameEntity d = combat.getDefenderByAttacker(a);
            if (d == me || d instanceof Card && (((Card) d).isBattle() ? ((Card) d).getProtectingPlayer() == me : ((Card) d).getController() == me)) {
                atk.add(a);
                if (d == me) { inc += Math.max(0, a.getNetPower()) * (has(a, Keyword.DOUBLE_STRIKE) ? 2 : 1); }
            }
        }
        if (atk.isEmpty()) { return; }
        atk.sort(Comparator.comparingInt((Card a) -> -a.getNetPower()));
        final Map<Long, boolean[]> memo = new HashMap<>();
        final List<Card> bl = new ArrayList<>();
        for (Card b : me.getCreaturesInPlay()) { if (CombatUtil.canBlock(b, combat)) { bl.add(b); } }
        final java.util.Set<Card> taken = new java.util.HashSet<>();
        final Map<Card, Double> takenV = new HashMap<>();
        int left = inc;
        final Map<Card, Double> bestV = new HashMap<>();
        for (Card b : bl) {
            double m = 0;
            for (Card a : atk) { if (CombatUtil.canBlock(a, b)) { m = Math.max(m, blockVal2(me, a, b, combat, false, memo)); } }
            bestV.put(b, m);
        }
        bl.sort(Comparator.comparingDouble((Card b) -> -bestV.get(b)));
        for (Card b : bl) {
            Card pick = null; double pv = 0.5;
            for (Card a : atk) {
                if (taken.contains(a) || !CombatUtil.canBlock(a, b, combat) || !CombatUtil.canAttackerBeBlockedWithAmount(a, 1, combat)) { continue; }
                final double v = blockVal2(me, a, b, combat, left >= me.getLife() && combat.getDefenderByAttacker(a) == me, memo);
                if (v > pv) { pv = v; pick = a; }
            }
            if (pick == null) { continue; }
            combat.addBlocker(pick, b); taken.add(pick); takenV.put(pick, pv >= 4 ? pv - 4 : pv);
            if (combat.getDefenderByAttacker(pick) == me && !has(pick, Keyword.TRAMPLE)) { left -= Math.max(0, pick.getNetPower()) * (has(pick, Keyword.DOUBLE_STRIKE) ? 2 : 1); }
        }
        for (Card a : atk) {
            final CardCollection cur = combat.getBlockers(a);
            final boolean blocked = taken.contains(a);
            if (blocked && (cur.size() != 1 || takenV.getOrDefault(a, 0.0) >= 3 || takenV.getOrDefault(a, 0.0) >= 1 && takenV.getOrDefault(a, 0.0) < 2)) { continue; }     // a single block already destroys it
            if (!CombatUtil.canAttackerBeBlockedWithAmount(a, 2, combat)) { continue; }
            final List<Card> free = new ArrayList<>();
            for (Card b : bl) { if (combat.getAttackersBlockedBy(b).isEmpty() && CombatUtil.canBlock(a, b, combat)) { free.add(b); } }
            final Card b0 = blocked ? cur.get(0) : null;
            Card x = null, y = null; int bestCost = Integer.MAX_VALUE;
            // A fixed attacker and combat until a winning pair is committed. The
            // damage left for the second blocker depends on its partner.
            final Map<DamageQuery, Long> costs = new HashMap<>();
            final Map<Card, Integer> values = new HashMap<>();
            final java.util.function.ToIntFunction<Card> value = c -> values.computeIfAbsent(c, OurAi::val);
            for (int u = 0; u < free.size(); u++) {
                for (int w = b0 != null ? free.size() : u + 1; w <= free.size(); w++) {
                    final Card b1 = free.get(u), b2 = w == free.size() ? b0 : free.get(w);
                    if (b2 == null) { continue; }
                    final int cost = gangLoss(me, a, List.of(b1, b2), combat, costs, value);
                    final boolean ok = cost == 0 || b0 == null && cost <= value.applyAsInt(a);
                    if (ok && cost < bestCost && gangKills(me, a, b1, b2, combat)) {
                        bestCost = cost; x = b1; y = b2;
                    }
                }
            }
            if (x != null) {
                if (!combat.getBlockers(a).contains(x)) { combat.addBlocker(a, x); }
                if (!combat.getBlockers(a).contains(y)) { combat.addBlocker(a, y); }
                taken.add(a); Lines.INBLK2_CNT.incrementAndGet(1);
            }
        }
        if (CombatUtil.validateBlocks(combat, me) != null) {
            for (Card a : atk) {
                final CardCollection bs = combat.getBlockers(a);
                if (bs.size() == 1 && !CombatUtil.canAttackerBeBlockedWithAmount(a, 1, combat)) { combat.undoBlockingAssignment(bs.get(0)); }
            }
        }
        if (CombatUtil.validateBlocks(combat, me) != null || me.getSharedTeam().size() > 1 && CombatUtil.validateTeamBlock(combat, me) != null) {
            for (Card b : new ArrayList<>(combat.getAllBlockers())) { if (b.getController() == me) { combat.undoBlockingAssignment(b); } }
        }
        if (inc >= me.getLife() && !bl.isEmpty()) {
            trySurvivalBlocks(me, combat, atk, bl);
        }
    }

    // The trade search above stops adding blockers once an attacker dies.
    // Trample can still be lethal. Try the same defensive plan as the full
    // block search before a rollout writes off the defender.
    static void trySurvivalBlocks(Player me, Combat combat, List<Card> attackers, List<Card> blockers) {
        final List<Card> incoming = new ArrayList<>();
        boolean excess = false;
        for (Card a : attackers) {
            if (combat.getDefenderByAttacker(a) != me) { continue; }
            incoming.add(a);
            if (!excess && a.hasKeyword(Keyword.TRAMPLE)) {
                final var blocks = combat.getBlockers(a);
                excess = !blocks.isEmpty() && Tab.blockedOff(a, blocks) < Tab.dmgOf(a);
            }
        }
        // Only repair damage leaking through a block. Replacing unrelated
        // trades here gives the rollout a different policy than the real seat.
        if (!excess || !lethalAfterBlocks(me, combat, incoming)) { return; }
        final Map<Card, Card> original = new LinkedHashMap<>();
        for (Card b : blockers) {
            final var assigned = combat.getAttackersBlockedBy(b);
            if (assigned.size() > 1) { return; }
            if (!assigned.isEmpty()) { original.put(b, assigned.get(0)); }
        }
        for (Card b : original.keySet()) { combat.undoBlockingAssignment(b); }
        boolean saved = false;
        try {
            final Map<Card, Card> plan = Tab.surviveBlock(me, combat, incoming, blockers);
            if (plan == null || plan.isEmpty()) { return; }
            plan.forEach((b, a) -> combat.addBlocker(a, b));
            saved = !lethalAfterBlocks(me, combat, incoming)
                    && CombatUtil.validateBlocks(combat, me) == null
                    && (me.getSharedTeam().size() <= 1 || CombatUtil.validateTeamBlock(combat, me) == null);
        } finally {
            if (!saved) {
                for (Card b : blockers) { combat.undoBlockingAssignment(b); }
                original.forEach((b, a) -> combat.addBlocker(a, b));
            }
        }
    }

    static boolean lethalAfterBlocks(Player me, Combat combat, List<Card> incoming) {
        int damage = 0;
        for (Card a : incoming) {
            final var blocks = combat.getBlockers(a);
            final int hit = Tab.dmgOf(a) - (blocks.isEmpty() ? 0 : Tab.blockedOff(a, blocks));
            if (a.isCommander() && me.getCommanderDamage(a) + hit >= 21) { return true; }
            damage += hit;
        }
        return damage >= me.getLife();
    }
    // ==== end ftab.fix.inblk2 ====

    @Override public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining, int damage, GameEntity defender, boolean overrideOrder) {
        final Map<Card, Integer> m = new LinkedHashMap<>();
        int left = damage;
        final boolean dt = has(attacker, Keyword.DEATHTOUCH);
        // Pass 1: kill the highest-value killable blockers first (e.g. Tahngarth 4/4 kills 1/3 instead of dumping 4 into 3/5)
        final List<Card> ordered = new ArrayList<>();
        for (Card b : blockers) { ordered.add(b); }
        ordered.sort((x, y) -> Integer.compare(val(y), val(x)));
        final Set<Card> lethalAssigned = new HashSet<>();
        for (Card b : ordered) {
            if (left <= 0) { break; }
            if (b.hasKeyword(Keyword.INDESTRUCTIBLE)) { continue; }
            final int need = dt ? 1 : Math.max(0, b.getLethalDamage());
            if (need <= left) {
                m.put(b, need);
                left -= need;
                lethalAssigned.add(b);
            }
        }
        // Pass 2: if Trample and every blocker already has lethal (or indestructible blockers can be given lethal), trample excess to defender
        if (left > 0) {
            boolean allCovered = true;
            for (Card b : ordered) {
                if (lethalAssigned.contains(b)) { continue; }
                final int need = dt ? 1 : Math.max(0, b.getLethalDamage());
                if (need <= left) {
                    m.put(b, need);
                    left -= need;
                    lethalAssigned.add(b);
                } else {
                    allCovered = false;
                }
            }
            if (left > 0) {
                if (defender != null && (ordered.isEmpty() || (allCovered && has(attacker, Keyword.TRAMPLE)))) {
                    m.put(null, left);
                } else if (!ordered.isEmpty()) {
                    m.merge(ordered.get(0), left, Integer::sum);
                }
            }
        }
        return m;
    }

    @Override public CardCollection orderBlockers(Card attacker, CardCollection blockers) {
        final CardCollection r = new CardCollection(blockers);
        r.sort(Comparator.comparingInt((Card b) -> (has(b, Keyword.INDESTRUCTIBLE) ? 1 : 0))
                .thenComparingInt(b -> -val(b)));
        return r;
    }
    @Override public CardCollection orderBlocker(Card attacker, Card blocker, CardCollection oldBlockers) {
        final CardCollection r = new CardCollection(oldBlockers);
        r.add(blocker);
        return r;
    }
    @Override public CardCollection orderAttackers(Card blocker, CardCollection attackers) {
        final CardCollection res = super.orderAttackers(blocker, attackers);
        return res != null ? res : new CardCollection(attackers);
    }
}
