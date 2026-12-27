package rl.play;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostPayment;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.spellability.TargetRestrictions;
import forge.game.trigger.WrappedAbility;
import forge.game.undo.GameMemento;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import forge.util.collect.FCollectionView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Policy adapter controller for a Forge seat: routes PRIORITY, TARGET, ATTACK, BLOCK, USE, MODE, CHOOSE, AMOUNT, and
 * MULLIGAN decisions to a {@link Policy} while preserving engine legality, mana payment planning (PayPlan), and trial
 * rollback (GameMemento + TrialGuard).
 */
class RlController extends OurAi {
    public java.util.function.Predicate<SpellAbility> hold;

    public static final class Stats {
        public int decisions, forced, asked, badIndex, failedPlays, payFailed, declinedPlays, invalidAttack, invalidBlock, enumErr, loopPass, trials, attackRepaired, blockRepaired;
        public long trialNanos;
        public String failedWhat = "";
        public boolean capped;
        public int maxAsked = 5000;
        public final Map<String, Integer> byType = new TreeMap<>(), defaulted = new TreeMap<>(), payFailedCards = new TreeMap<>();

        void def(String what) { defaulted.merge(what, 1, Integer::sum); }

        private static void appendMap(StringBuilder sb, Map<String, Integer> m, boolean clean) {
            boolean f = true;
            for (Map.Entry<String, Integer> e : m.entrySet()) {
                if (!f) { sb.append(','); } f = false;
                final String k = clean ? e.getKey().replace("\\", "").replace("\"", "'") : e.getKey();
                sb.append('"').append(k).append("\":").append(e.getValue());
            }
        }

        public String json() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"decisions\":").append(decisions).append(",\"forced\":").append(forced).append(",\"asked\":").append(asked)
              .append(",\"bad_index\":").append(badIndex).append(",\"failed_plays\":").append(failedPlays).append(",\"pay_failed\":").append(payFailed)
              .append(",\"declined_plays\":").append(declinedPlays).append(",\"invalid_attack\":").append(invalidAttack)
              .append(",\"attack_repaired\":").append(attackRepaired).append(",\"block_repaired\":").append(blockRepaired)
              .append(",\"invalid_block\":").append(invalidBlock).append(",\"enum_err\":").append(enumErr).append(",\"loop_pass\":").append(loopPass)
              .append(",\"trials\":").append(trials).append(",\"trial_ms\":").append(trialNanos / 1000000L)
              .append(",\"capped\":").append(capped).append(",\"by_type\":{");
            appendMap(sb, byType, false);
            sb.append("},\"defaulted\":{");
            appendMap(sb, defaulted, false);
            sb.append("},\"pay_failed_cards\":{");
            appendMap(sb, payFailedCards, true);
            return sb.append("}}").toString();
        }
    }

    public final Policy policy;
    public final Stats st;
    public boolean teach;
    public int seat, slot;
    public long gameId;
    public int mulls;
    public volatile boolean aborted;
    public boolean withDeck;
    public final Set<String> aiTypes = new HashSet<>();

    private final Set<String> excluded = new HashSet<>(), payFailedKeys = new HashSet<>();
    private String windowKey = "", why = "effect", lastDef;
    private int windowAsks;
    private boolean declinedNow, trialDirty, inTrial;
    public boolean trialBroken;

    public RlController(Game game, Player p, LobbyPlayer lp, Policy policy, Stats st) {
        super(game, p, lp);
        this.policy = policy;
        this.st = st;
    }

    private String payFailKey(SpellAbility sa) {
        int lands = 0;
        try { lands = player.getLandsInPlay().size(); } catch (RuntimeException e) { lands = -1; }
        return key(sa) + "#" + (sa.getHostCard() == null ? -1 : sa.getHostCard().getId()) + "#L" + lands;
    }

    private boolean live() { return !aborted && policy != null && !getGame().isSimulationCopy() && !getGame().isGameOver(); }
    private boolean real() { return !teach && live(); }
    private boolean teaching() { return teach && live(); }
    private boolean mine(String type) { return live() && (teach || !aiTypes.contains(type)); }
    private String ref(GameObject o) { return ObsEncoder.ref(getGame(), player, o); }

    private void byRelativeSeat(List<GameObject> l) {
        final Game g = getGame();
        l.sort(Comparator.comparingInt(a -> a instanceof Player ? ObsEncoder.rel(g, player, (Player) a) : 99));
    }

    private static String nm(GameObject o) {
        if (o instanceof Card) { return ObsEncoder.name((Card) o); }
        if (o instanceof Player) { return ((Player) o).getName(); }
        if (o instanceof SpellAbility && ((SpellAbility) o).getHostCard() != null) { return ((SpellAbility) o).getHostCard().getName(); }
        return String.valueOf(o);
    }

    private int ask(Decision d) {
        st.decisions++;
        if (d.opts.size() == 1) { st.forced++; return 0; }
        if (st.asked >= st.maxAsked) { st.capped = true; aborted = true; return 0; }
        st.asked++;
        st.byType.merge(d.type, 1, Integer::sum);
        int i = policy.choose(player, getGame(), d, this);
        withDeck = false;
        if (i < 0 || i >= d.opts.size()) { st.badIndex++; i = 0; }
        return i;
    }

    private void tell(Decision d, int chosen) {
        st.decisions++;
        if (d.opts.size() < 2) { st.forced++; withDeck = false; return; }
        st.asked++;
        st.byType.merge(d.type, 1, Integer::sum);
        if (chosen < 0 || chosen >= d.opts.size()) { st.def("TEACH_UNMAPPED_" + d.type); chosen = -1; }
        try { policy.observe(player, getGame(), d, this, chosen); } catch (RuntimeException e) { st.def("OBSERVE_EXCEPTION"); }
        withDeck = false;
    }

    private void bind(Decision d, SpellAbility sa) {
        if (sa == null) { return; }
        try {
            SpellAbility root = sa.getRootAbility() == null ? sa : sa.getRootAbility();
            d.sa = sa; d.root = root;
            for (SpellAbilityStackInstance si : getGame().getStack()) {
                SpellAbility s = si.getSpellAbility();
                if (s == root || s == sa) { d.abid = ObsEncoder.STACK_ID0 + si.getId(); break; }
            }
            String t = sa.getDescription();
            d.abl = (t == null || t.isEmpty()) ? root.getDescription() : t;
            d.ak = ObsEncoder.abilityKey(root);
        } catch (RuntimeException e) { st.def("BIND_EXCEPTION"); }
    }

    private void picks(Decision d, int min, int max, Iterable<?> picked) {
        d.pmin = min; d.pmax = max;
        for (Object o : picked) {
            d.picked.add(o);
            d.pk.add(o instanceof GameObject ? ref((GameObject) o) : null);
        }
    }

    private static int indexOfRef(Decision d, Object ref) {
        for (int i = 0; i < d.opts.size(); i++) { if (d.opts.get(i).ref == ref) { return i; } }
        return -1;
    }

    public Player mullFirst;
    public int mullReturn;

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        mullFirst = firstPlayer;
        mullReturn = cardsToReturn;
        if (!mine("MULLIGAN") || player.getCardsIn(ZoneType.Hand).isEmpty()) { return super.mulliganKeepHand(firstPlayer, cardsToReturn); }
        Decision d = new Decision("MULLIGAN").add("keep").add("mulligan");
        withDeck = true;
        boolean keep = teach ? super.mulliganKeepHand(firstPlayer, cardsToReturn) : ask(d) == 0;
        if (teach) { tell(d, keep ? 0 : 1); }
        if (!keep) { mulls++; }
        return keep;
    }

    // ------------------------------------------------------------------ priority & variants
    static String key(SpellAbility sa) {
        return (sa.getHostCard() == null ? -1 : sa.getHostCard().getId()) + "|" + sa.getDescription() + "|" + sa.getPayCosts();
    }

    public static final boolean VARIANTS = Variants.ON;
    public boolean variants = VARIANTS;
    private Variants vars;

    public static String variantOf(SpellAbility sa) { return Variants.variantOf(sa); }
    public static String groupOf(SpellAbility sa) { return Variants.groupOf(sa); }
    public static PlayerControllerAi lineAi(Game game, Player p) { return Variants.lineAi(game, p, VARIANTS); }

    public static void markVariants(Decision d) {
        final Map<String, Integer> head = new HashMap<>();
        for (int i = 0; i < d.opts.size(); i++) {
            final Decision.Opt o = d.opts.get(i);
            o.grp = i;
            if (!(o.ref instanceof SpellAbility) || "land".equals(o.k)) { continue; }
            final SpellAbility sa = (SpellAbility) o.ref;
            o.var = variantOf(sa);
            final Integer h = head.putIfAbsent(groupOf(sa), i);
            if (h != null) { o.grp = h; }
        }
    }

    public static Map<Card, ManaCostShard> improvise(Map<Card, ManaCostShard> chosen, SpellAbility sa, ManaCost manaCost, CardCollectionView untapped, Player ai) {
        return Variants.improvise(chosen, sa, manaCost, untapped, ai);
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts,
                                                                     boolean creatures, Integer maxReduction) {
        final Map<Card, ManaCostShard> r = super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction);
        return variants && artifacts && !creatures && maxReduction == null ? Variants.improvise(r, sa, manaCost, untappedCards, player) : r;
    }

    private String playSig() {
        final Game g = getGame();
        return g.getStack().size() + "/" + player.getCardsIn(ZoneType.Hand).size() + "/" + player.getCardsIn(ZoneType.Battlefield).size() + "/"
                + player.getCardsIn(ZoneType.Graveyard).size() + "/" + player.getCardsIn(ZoneType.Exile).size() + "/" + player.getManaPool().totalMana() + "/" + player.getLife();
    }

    private List<SpellAbility> candidates(Card c) {
        if (variants) {
            if (vars == null) { vars = new Variants(this, player); }
            return vars.candidates(c);
        }
        return c.getAllPossibleAbilities(player, true);
    }

    private void rehost(Card c) {
        for (SpellAbility sa : c.getAllSpellAbilities()) {
            final Card h = sa.getHostCard();
            if (h != c && h != null && h.getId() == c.getId()) { sa.setHostCard(c); }
        }
    }

    private static List<String> keys(List<SpellAbility> l) {
        List<String> k = new ArrayList<>();
        for (SpellAbility sa : l) { k.add(key(sa)); }
        return k;
    }

    // Forge checks static casting restrictions separately from canPlay(). The AI
    // needs the origin zone too, but probing a play must not leave cast state behind.
    private boolean passesCastRestrictions(SpellAbility sa) {
        if (!sa.isSpell()) { return true; }
        final Card host = sa.getHostCard();
        final forge.game.zone.Zone from = host.getCastFrom();
        final SpellAbility cast = host.getCastSA();
        try {
            if (from == null) { host.setCastFrom(host.getZone()); }
            return sa.checkRestrictions(player);
        } finally {
            host.setCastSA(cast);
            host.setCastFrom(from);
        }
    }

    public List<SpellAbility> legalPlays() {
        final Game game = getGame();
        final List<SpellAbility> out = new ArrayList<>();
        final List<Card> cards = new ArrayList<>();
        for (Card c : ComputerUtilAbility.getAvailableCards(game, player)) { cards.add(c); }
        cards.sort(Comparator.comparingInt(Card::getId));
        if (vars != null) { vars.probe.clear(); }
        int bound = -1;
        for (Card c : cards) {
            try {
                if (!mayHavePlay(c)) { continue; }
                rehost(c);
                for (SpellAbility sa0 : candidates(c)) {
                    if (!sa0.isManaAbility() && !payFailedKeys.isEmpty() && payFailedKeys.contains(payFailKey(sa0))) { continue; }
                    if (sa0.isManaAbility() || excluded.contains(key(sa0)) || getAi().hasFailedToCast(sa0)) { continue; }
                    final SpellAbility sa = vars == null ? sa0 : vars.probe.getOrDefault(sa0, sa0);
                    if (!sa.isLandAbility()) {
                        try {
                            if (sa.getConditions() != null && !sa.getConditions().areMet(sa)) { continue; }
                            if (emptyDestruction(sa)) { continue; }
                            if (sa.hasParam("Monstrosity") && c.isMonstrous()) { continue; }
                            if (sa.hasParam("Adapt") && c.getCounters(forge.game.card.CounterEnumType.P1P1) > 0) { continue; }
                            if (sa.getApi() == ApiType.Play && "ExiledWith".equals(sa.getParam("Defined"))) {
                                if (c.getExiledCards().isEmpty()) { continue; }
                                boolean anyPlayable = false;
                                for (Card ex : c.getExiledCards()) {
                                    if (ex.isLand()) {
                                        if (game.getPhaseHandler().getPlayerTurn() == player
                                                && (game.getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1) || game.getPhaseHandler().is(forge.game.phase.PhaseType.MAIN2))
                                                && game.getStack().isEmpty() && player.canPlayLand(ex, false, ex.getFirstSpellAbility())) {
                                            anyPlayable = true;
                                        }
                                    } else {
                                        anyPlayable = true;
                                    }
                                }
                                if (!anyPlayable) { continue; }
                            }
                            if (sa.isSpell() && c.hasKeyword(Keyword.MULTIKICKER)
                                    && (sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost() || sa.getPayCosts().getTotalMana().getCMC() == 0)
                                    && ComputerUtilMana.determineLeftoverMana(sa, player, false) < 2) {
                                continue;
                            }
                            if (sa.getApi() == ApiType.Attach && c.getAttachedTo() != null && sa.getTargetRestrictions() != null) {
                                boolean otherTgt = false;
                                for (GameEntity ge : sa.getTargetRestrictions().getAllCandidates(sa)) {
                                    if (ge != c.getAttachedTo() && sa.canTarget(ge)) { otherTgt = true; break; }
                                }
                                if (!otherTgt) { continue; }
                            }
                        } catch (RuntimeException e) { /* check normal legality */ }
                        if (!ComputerUtilAbility.isFullyTargetable(sa)) { continue; }
                        final Cost cost = sa.getPayCosts();
                        if (cost != null) {
                            if (!CostPayment.canPayAdditionalCosts(cost, sa, false, player)) { continue; }
                            if (cost.hasManaCost()) {
                                if (bound < 0) { bound = manaUpperBound(); }
                                final Card ch = sa.isSpell() ? sa.getHostCard() : null;
                                final boolean asCast = ch != null && ch.getCastFrom() == null && ch.getZone() != null && ch.getZone().getZoneType() != ZoneType.Stack;
                                final SpellAbility oldCastSa = asCast ? ch.getCastSA() : null;
                                if (asCast) { ch.setCastFrom(ch.getZone()); ch.setCastSA(sa); }
                                boolean payable, veto;
                                try {
                                    payable = canPayMana(sa, cost, bound);
                                    if (!payable && sa.isSpell() && PayPlan.plannable(player, sa)) { payable = true; }
                                    veto = payable && PayPlan.provablyUnpayable(player, sa);
                                } finally {
                                    if (asCast) { ch.setCastFrom(null); ch.setCastSA(oldCastSa); }
                                }
                                if (!payable || veto) { continue; }
                            }
                        }
                        if (sa.isSpell() && spreeUnpayable(sa)) { continue; }
                        if (charmNoMode(sa) || !passesCastRestrictions(sa)) { continue; }
                    }
                    if (hold == null || !hold.test(sa0)) { out.add(sa0); }
                }
            } catch (RuntimeException e) { st.enumErr++; }
        }
        return out;
    }

    public static boolean boardCapped(Player me) { return false; }
    public static boolean swarmCapped(Player me) { return false; }
    static boolean makesTokens(SpellAbility sa) { return false; }

    static boolean payWithoutTapTargets(Player player, SpellAbility s) {
        final List<Card> marked = new ArrayList<>();
        try {
            for (Card t : s.getTargets().getTargetCards()) {
                if (t.isCreature() && t.getController() == player && t.isUntapped()) { t.setTapped(true); marked.add(t); }
            }
            return ComputerUtilMana.canPayManaCost(s, player, 0, false);
        } finally {
            for (Card t : marked) { t.setTapped(false); }
        }
    }

    public static int pumpTapFix(Player player, SpellAbility s) {
        if (s == null || s.getApi() != ApiType.Pump || !s.usesTargeting() || !s.isTargetNumberValid()) { return 0; }
        final Card h = s.getHostCard();
        if (h == null || !(h.isInstant() || h.isSorcery())) { return 0; }
        try {
            boolean tapTarget = false;
            for (Card t : s.getTargets().getTargetCards()) {
                if (t.isCreature() && t.getController() == player && t.isUntapped() && !t.getManaAbilities().isEmpty()) { tapTarget = true; }
            }
            if (!tapTarget || payWithoutTapTargets(player, s)) { return 0; }
            final TargetRestrictions tr = s.getTargetRestrictions();
            if (tr != null && tr.getMaxTargets(h, s) == 1) {
                final List<GameEntity> old = new ArrayList<>();
                for (GameObject o : s.getTargets()) { if (o instanceof GameEntity) { old.add((GameEntity) o); } }
                for (GameEntity e : tr.getAllCandidates(s, false)) {
                    if (old.contains(e) || !(e instanceof Card) || ((Card) e).getController() != player) { continue; }
                    final Card c = (Card) e;
                    if (c.isCreature() && c.isUntapped() && !c.getManaAbilities().isEmpty()) { continue; }
                    s.resetTargets(); s.getTargets().add(c);
                    if (s.canTarget(c) && payWithoutTapTargets(player, s)) { return 1; }
                }
                s.resetTargets();
                for (GameEntity e : old) { s.getTargets().add(e); }
            }
            s.resetTargets();
            return 2;
        } catch (RuntimeException e) { return 0; }
    }

    // Some additional costs are amounts derived from the targets themselves.
    // Forge checks availability before they are chosen. Recheck the actual
    // cost after selection, keeping the highest-ranked affordable prefix.
    static boolean trimVariableCosts(Player player, SpellAbility sa) {
        if (sa.isCopied() || sa.isDividedAsYouChoose() || sa.getTargets().isEmpty()
                || sa.getPayCosts() == null || sa.getPayCosts().isOnlyManaCost()) { return false; }
        final var targets = sa.getTargets();
        final int initial = targets.size();
        for (var part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostPartMana || part.getAmount() == null
                    || !sa.getSVar(part.getAmount()).startsWith("TargetedObjects")) { continue; }
            while (!targets.isEmpty() && !part.canPay(sa, player, false)) {
                targets.remove(targets.get(targets.size() - 1));
            }
        }
        return targets.size() != initial;
    }

    public static int targetCostFix(Player player, SpellAbility s) { return targetCostFix(player, s, true); }
    public static int targetCostFix(Player player, SpellAbility s, boolean retarget) {
        if (s == null || !s.usesTargeting() || !s.isTargetNumberValid() || s.getPayCosts() == null) { return 0; }
        final int trimmed = trimVariableCosts(player, s) ? 1 : 0;
        if (trimmed != 0 && !s.isTargetNumberValid()) { return 2; }
        if (!s.getPayCosts().hasManaCost()) { return trimmed; }
        try {
            if (ComputerUtilMana.canPayManaCost(s, player, 0, false)) { return trimmed; }
            final List<GameEntity> old = new ArrayList<>();
            for (GameObject o : s.getTargets()) { if (o instanceof GameEntity) { old.add((GameEntity) o); } }
            s.resetTargets();
            final boolean bare = ComputerUtilMana.canPayManaCost(s, player, 0, false);
            final TargetRestrictions tr = s.getTargetRestrictions();
            if (retarget && bare && tr != null && tr.getMaxTargets(s.getHostCard(), s) == 1) {
                for (GameEntity e : new ArrayList<>(tr.getAllCandidates(s, false))) {
                    if (old.contains(e) || !s.canTarget(e)) { continue; }
                    if (!old.isEmpty() && old.get(0) instanceof Card && e instanceof Card && ((Card) old.get(0)).getController() != ((Card) e).getController()) { continue; }
                    if (!old.isEmpty() && (old.get(0) instanceof Player) != (e instanceof Player)) { continue; }
                    s.getTargets().add(e);
                    if (ComputerUtilMana.canPayManaCost(s, player, 0, false)) { return 1; }
                    s.resetTargets();
                }
            }
            if (!bare) { for (GameEntity e : old) { s.getTargets().add(e); } return 0; }
            return 2;
        } catch (RuntimeException e) { return 0; }
    }

    private void pumpTapRetarget(SpellAbility s) {
        if (targetCostFix(player, s) == 2 || pumpTapFix(player, s) == 2) { declinedNow = true; }
    }

    // Mirror DestroyAllEffect's candidate selection for the proposed X. Costs with their own
    // effects and abilities with further instructions can still be useful with an empty set.
    static boolean emptyDestruction(SpellAbility sa) {
        if (sa.getApi() != ApiType.DestroyAll || !sa.isActivatedAbility() || sa.getSubAbility() != null
                || sa.usesTargeting() || sa.getPayCosts() == null || !sa.getPayCosts().isOnlyManaCost()
                || !sa.hasParam("ValidCards") || sa.getActivatingPlayer() == null) { return false; }
        String valid = sa.getParam("ValidCards");
        if (valid.contains("X")) {
            if (sa.getXManaCostPaid() == null) { return false; }
            valid = valid.replace("X", Integer.toString(AbilityUtils.calculateAmount(sa.getHostCard(), "X", sa)));
        }
        final CardCollectionView board = sa.getActivatingPlayer().getGame().getCardsIn(ZoneType.Battlefield);
        for (Card c : AbilityUtils.filterListByType(board, valid, sa)) {
            if (c.canBeDestroyed()) { return false; }
        }
        return true;
    }

    private boolean mayHavePlay(Card c) {
        final ZoneType z = c.getZone() == null ? null : c.getZone().getZoneType();
        if (z == ZoneType.Battlefield && c.getController() != player) {
            for (SpellAbility sa : c.getSpellAbilities()) {
                if (sa.getRestrictions() != null && !"You".equals(sa.getRestrictions().getActivator())) { return true; }
            }
            return false;
        }
        return z != ZoneType.Exile || c.getOwner() == player || !c.mayPlay(player).isEmpty();
    }

    private int manaUpperBound() {
        try {
            final Game game = getGame();
            long u = player.getManaPool().totalMana(), filt = 0;
            final List<Card> scan = new ArrayList<>();
            for (Card c : game.getCardsIn(ZoneType.Battlefield)) { scan.add(c); }
            for (Card c : game.getCardsIn(ZoneType.Command)) { scan.add(c); }
            for (Card c : scan) {
                for (forge.game.trigger.Trigger t : c.getTriggers()) {
                    if (t.getMode() == forge.game.trigger.TriggerType.TapsForMana) { return Integer.MAX_VALUE; }
                }
                for (forge.game.replacement.ReplacementEffect r : c.getReplacementEffects()) {
                    if (r.getMode() == forge.game.replacement.ReplacementType.ProduceMana) { return Integer.MAX_VALUE; }
                }
            }
            for (Card c : player.getCardsIn(ZoneType.Hand)) { scan.add(c); }
            for (Card c : scan) {
                final boolean mine = c.getController() == player;
                for (SpellAbility m : c.getManaAbilities()) {
                    if (!mine) {
                        if (m.getRestrictions() != null && !"You".equals(m.getRestrictions().getActivator())) { return Integer.MAX_VALUE; }
                        continue;
                    }
                    final Cost mc = m.getPayCosts();
                    final boolean tap = mc != null && mc.hasTapCost();
                    final boolean sac = mc != null && mc.hasSpecificCostType(forge.game.cost.CostSacrifice.class);
                    final boolean exileOrDiscard = mc != null && (mc.hasSpecificCostType(forge.game.cost.CostExile.class)
                            || mc.hasSpecificCostType(forge.game.cost.CostDiscard.class));
                    if (!tap && !sac && !exileOrDiscard) { return Integer.MAX_VALUE; }
                    if (tap && c.isTapped() && !sac) { continue; }
                    int amount = 0;
                    for (SpellAbility part = m; part != null; part = part.getSubAbility()) {
                        if (part.getApi() != ApiType.Mana && part.getApi() != ApiType.ManaReflected) { continue; }
                        final String a = part.getParamOrDefault("Amount", "1");
                        if (!a.chars().allMatch(Character::isDigit) || a.isEmpty() || part.getApi() == ApiType.ManaReflected && !"1".equals(a)) { return Integer.MAX_VALUE; }
                        final String prod = part.getParamOrDefault("Produced", "").trim();
                        final int toks = part.getApi() == ApiType.Mana && !prod.startsWith("Combo") && !prod.startsWith("Special") && prod.contains(" ")
                                ? prod.split(" +").length : 1;
                        amount += Integer.parseInt(a) * toks;
                    }
                    if (amount == 0) { return Integer.MAX_VALUE; }
                    int own = 0;
                    try { if (mc.hasManaCost()) { own = mc.getTotalMana().getCMC(); } } catch (RuntimeException e) { own = 0; }
                    if (own > 0) { filt += Math.max(0, amount - own); continue; }
                    u += amount;
                }
            }
            if (u > 0) { u += filt; }
            return (int) Math.min(u, Integer.MAX_VALUE - 1);
        } catch (RuntimeException e) { return Integer.MAX_VALUE; }
    }

    private boolean canPayMana(SpellAbility sa, Cost cost, int bound) {
        if (bound == Integer.MAX_VALUE) { return ComputerUtilMana.canPayManaCost(sa, player, 0, false); }
        final Card h = sa.getHostCard();
        if (h.hasKeyword(Keyword.CONVOKE) || h.hasKeyword(Keyword.IMPROVISE) || h.hasKeyword(Keyword.DELVE) || h.hasKeyword(Keyword.ASSIST)
                || h.hasKeyword(Keyword.EMERGE) || h.hasKeyword(Keyword.OFFERING)) {
            return ComputerUtilMana.canPayManaCost(sa, player, 0, false);
        }
        final ManaCostBeingPaid adj = ComputerUtilMana.calculateManaCost(cost, sa, player, true, 0, false);
        boolean plain = true;
        for (ManaCostShard s : adj.getUnpaidShards()) { if (s.isPhyrexian() || s.isOr2Generic()) { plain = false; } }
        return (!plain || adj.getConvertedManaCost() <= bound) && ComputerUtilMana.canPayManaCost(adj, sa, player, false);
    }

    private Decision priorityDecision(List<SpellAbility> legal) {
        Decision d = new Decision("PRIORITY").add("pass");
        Map<Integer, Integer> casts = new HashMap<>();
        for (SpellAbility sa : legal) { if (sa.isSpell()) { casts.merge(sa.getHostCard().getId(), 1, Integer::sum); } }
        for (SpellAbility sa : legal) {
            Card h = sa.getHostCard();
            boolean text = !sa.isLandAbility() && (!sa.isSpell() || casts.get(h.getId()) > 1);
            d.add(sa.isLandAbility() ? "land" : sa.isSpell() ? "cast" : "act", String.valueOf(h.getId()), ObsEncoder.name(h),
                    text ? String.valueOf(sa.getDescription()) : null, null, sa);
            if (!sa.isLandAbility()) { d.opts.get(d.opts.size() - 1).ak = ObsEncoder.abilityKey(sa); }
        }
        if (variants) { markVariants(d); }
        return d;
    }

    static void divide(SpellAbility sa) {
        Integer tot = sa.getDividedValue();
        if (tot == null) {
            try { tot = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("DividedAsYouChoose"), sa); } catch (RuntimeException e) { tot = 0; }
        }
        final List<GameObject> ts = new ArrayList<>(sa.getTargets());
        while (ts.size() > Math.max(1, tot)) { sa.getTargets().remove(ts.remove(ts.size() - 1)); }
        int left = tot;
        for (int i = 0; i < ts.size(); i++) {
            final GameObject t = ts.get(i);
            final int rest = ts.size() - 1 - i;
            int give = i == ts.size() - 1 ? left : t instanceof Card && ((Card) t).isCreature() ? Math.max(1, ((Card) t).getLethalDamage()) : 1;
            give = Math.max(1, Math.min(give, left - rest));
            sa.addDividedAllocation(t, give);
            left -= give;
        }
    }

    private static void addPlayers(SpellAbility sa, List<Player> ps) {
        for (Player p : ps) {
            if (!sa.canAddMoreTarget()) { break; }
            if (sa.canTarget(p)) { sa.getTargets().add(p); }
            if (sa.isMinTargetChosen()) { break; }
        }
    }

    static boolean harmfulToTarget(SpellAbility sa) {
        if (sa == null || OurAi.helpful(sa) || cardSidesTargets(sa)) { return false; }
        final ApiType a = sa.getApi();
        return a == ApiType.Destroy || a == ApiType.DealDamage || a == ApiType.Counter || a == ApiType.Sacrifice || removalZone(sa) || a == ApiType.Pump;
    }

    static boolean removalZone(SpellAbility sa) {
        if (sa == null || sa.getApi() != ApiType.ChangeZone) { return false; }
        final String o = String.valueOf(sa.getParam("Origin")), d = String.valueOf(sa.getParam("Destination"));
        return o.contains("Battlefield") && (d.contains("Exile") || d.contains("Graveyard") || d.contains("Library") || d.contains("Hand"));
    }

    static boolean hitsOwnSide(Player ai, SpellAbility sa) {
        for (GameObject o : sa.getTargets()) {
            final Player p = o instanceof Card ? ((Card) o).getController() : o instanceof Player ? (Player) o : o instanceof SpellAbility ? ((SpellAbility) o).getActivatingPlayer() : null;
            if (p != null && !ai.isOpponentOf(p)) { return true; }
        }
        return false;
    }

    static boolean hitsOppSide(Player ai, SpellAbility sa) {
        for (GameObject o : sa.getTargets()) {
            final Player p = o instanceof Card ? ((Card) o).getController() : o instanceof Player ? (Player) o : o instanceof SpellAbility ? ((SpellAbility) o).getActivatingPlayer() : null;
            if (p != null && ai.isOpponentOf(p)) { return true; }
        }
        return false;
    }

    static boolean hasOppCandidate(Player ai, SpellAbility sa) {
        try {
            for (GameEntity e : sa.getTargetRestrictions().getAllCandidates(sa)) {
                final Player p = e instanceof Card ? ((Card) e).getController() : e instanceof Player ? (Player) e : null;
                if (p != null && ai.isOpponentOf(p) && sa.canTarget(e)) { return true; }
            }
        } catch (RuntimeException ex) { /* none */ }
        return false;
    }

    public static boolean onlyOwnSide(Player ai, SpellAbility sa) { return !sa.isMandatory() && ownSideOnly(ai, sa); }
    static boolean cardSidesTargets(SpellAbility sa) { return sa.hasParam("TargetsForEachPlayer") || sa.hasParam("TargetingPlayer"); }

    public static boolean ownSideOnly(Player ai, SpellAbility sa) {
        if (OurAi.helpful(sa) || cardSidesTargets(sa)) { return false; }
        final ApiType api = sa.getApi();
        if (api != ApiType.Destroy && api != ApiType.DealDamage && api != ApiType.Counter && !removalZone(sa)) { return false; }
        final TargetRestrictions tr = sa.getTargetRestrictions();
        if (tr == null) { return false; }
        boolean any = false;
        int theirs = 0;
        for (GameEntity e : tr.getAllCandidates(sa)) {
            any = true;
            final Player p = e instanceof Card ? ((Card) e).getController() : e instanceof Player ? (Player) e : null;
            if (p == null || ai.isOpponentOf(p)) { theirs++; }
        }
        if (theirs > 0) {
            int min = 0;
            try { min = sa.getMinTargets(); } catch (RuntimeException e) { min = 0; }
            return min > theirs && (api == ApiType.Destroy || removalZone(sa));
        }
        for (SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (s != sa && s != sa.getRootAbility() && tgtStack(sa) && sa.canTarget(s)) {
                any = true;
                if (s.getActivatingPlayer() == null || ai.isOpponentOf(s.getActivatingPlayer())) { return false; }
            }
        }
        return any;
    }

    static final ThreadLocal<Boolean> OWN_FILL_DECLINED = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static void xFit(Player player, SpellAbility s) {
        if (s == null || !s.costHasManaX() || s.getPayCosts() == null) { return; }
        final Integer cur = s.getXManaCostPaid();
        try {
            if (cur != null && (cur == 0 || ComputerUtilMana.canPayManaCost(s, player, 0, false))) { return; }
            final int hi = cur == null ? Math.min(30, ComputerUtilMana.getAvailableManaEstimate(player, false)) : cur;
            for (int x = hi; x >= 0; x--) {
                s.setXManaCostPaid(x);
                if (x == 0 || ComputerUtilMana.canPayManaCost(s, player, 0, false)) {
                    if (cur != null && x > cur) { s.setXManaCostPaid(cur); }
                    return;
                }
            }
            s.setXManaCostPaid(cur);
        } catch (RuntimeException e) {
            try { s.setXManaCostPaid(cur); } catch (RuntimeException ignored) { }
        }
    }

    public static void cmcXFix(Player player, SpellAbility s) {
        if (s == null) { return; }
        xFit(player, s);
        if (s.costHasManaX() && s.usesTargeting() && s.getSubAbility() != null
                && "ParentTarget".equals(s.getSubAbility().getParam("TargetsWithDefinedController"))
                && "X".equals(s.getSubAbility().getParam("TargetMin"))) {
            try {
                int bestCand = 0;
                final AbilitySub sub = s.getSubAbility();
                sub.setParent(s);
                for (Player op : player.getOpponents()) {
                    if (!s.canTarget(op)) { continue; }
                    s.resetTargets();
                    s.getTargets().add(op);
                    final int cands = sub.getTargetRestrictions() != null ? sub.getTargetRestrictions().getNumCandidates(sub) : 0;
                    if (cands > bestCand) { bestCand = cands; }
                }
                s.resetTargets();
                final Integer cur = s.getXManaCostPaid();
                if (cur == null || cur > bestCand) { s.setXManaCostPaid(Math.max(0, bestCand)); }
            } catch (RuntimeException e) { /* keep X */ }
        } else if (s.usesTargeting() && s.costHasManaX() && "X".equals(s.getParam("TargetMin"))) {
            try {
                // [FEAT3 11-27] -Dftab.fix.xtgt=1: Forge's second argument is onlyNonCard, so (s, true) counted PLAYERS only and every
                // "X target creatures" variant was cast with X=0 and no target (log XTGT once per X lowered)
                final int cand = s.getTargetRestrictions().getAllCandidates(s, !SearchFix.XTGT).size();
                if (SearchFix.XTGT && s.getXManaCostPaid() != null && s.getXManaCostPaid() > cand) { System.out.println("XTGT " + s.getHostCard() + " X " + s.getXManaCostPaid() + " -> " + cand + " (legal targets)"); }
                final Integer cur = s.getXManaCostPaid();
                if (cur == null || cur > cand) { s.setXManaCostPaid(Math.max(0, cand)); }
            } catch (RuntimeException e) { /* keep X */ }
        } else if (s.usesTargeting() && (String.valueOf(s.getParam("ValidTgts")).contains("cmcEQX") || String.valueOf(s.getParam("ValidTgts")).contains("cmcLEX"))
                && s.getXManaCostPaid() == null) {
            try {
                final String valid = s.getParam("ValidTgts").replace("+cmcEQX", "").replace("cmcEQX+", "").replace("+cmcLEX", "").replace("cmcLEX+", "");
                int avail = ComputerUtilMana.getAvailableManaEstimate(player, false);
                final Card h = s.getHostCard();
                if (h != null && !h.getManaAbilities().isEmpty() && !h.isTapped()) { avail -= 1; }
                int best = -1;
                for (Card c : CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), valid.split(","), player, h, s)) {
                    if (c != h && c.getCMC() <= avail && c.getCMC() > best) { best = c.getCMC(); }
                }
                if (best >= 0) { s.setXManaCostPaid(best); }
            } catch (RuntimeException e) { /* keep X */ }
        }
        if (s.costHasManaX() && s.getXManaCostPaid() != null) {
            final Integer xp = s.getXManaCostPaid();
            for (SpellAbility sub = s.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
                sub.setXManaCostPaid(xp);
            }
        }
    }

    public static Set<Card> alreadyTargeted(Player ai, SpellAbility sa) {
        final Set<Card> out = new HashSet<>();
        try {
            for (SpellAbilityStackInstance si : ai.getGame().getStack()) {
                final SpellAbility s = si.getSpellAbility();
                if (s == null || s == sa || s == sa.getRootAbility() || s.getActivatingPlayer() == null || ai.isOpponentOf(s.getActivatingPlayer())) { continue; }
                for (SpellAbility x = s; x != null; x = x.getSubAbility()) {
                    if (!x.usesTargeting() || OurAi.helpful(x)) { continue; }
                    for (GameObject t : x.getTargets()) { if (t instanceof Card) { out.add((Card) t); } }
                }
            }
        } catch (RuntimeException e) { out.clear(); }
        return out;
    }

    public static boolean helpDeclines(Player ai, SpellAbility sa) {
        try {
            if (sa == null) { return false; }
            final TargetRestrictions tr = sa.getTargetRestrictions();
            if (tr == null || !sa.usesTargeting() || sa.isMandatory() || (sa.isTrigger() && !sa.isOptionalTrigger())) { return false; }
            if (!OurAi.helpful(sa) || sa.getApi() == ApiType.CopyPermanent) { return false; }
            final String vt = String.valueOf(sa.getParam("ValidTgts"));
            if (vt.contains("OppCtrl") || vt.contains("YouDontCtrl") || vt.contains("OpponentCtrl")) { return false; }
            if (tr.getZone() != null && !tr.getZone().contains(ZoneType.Battlefield)) { return false; }
            for (SpellAbility x = sa.getRootAbility(); x != null; x = x.getSubAbility()) {
                final ApiType a = x.getApi();
                if (a == ApiType.GainControl || a == ApiType.ExchangeControl || a == ApiType.ChangeZone || x.hasParam("GainControl")) { return false; }
            }
            boolean mine = false, theirs = false;
            for (GameEntity e : tr.getAllCandidates(sa, false)) {
                if (!(e instanceof Card) || !sa.canTarget(e)) { continue; }
                if (ai.isOpponentOf(((Card) e).getController())) { theirs = true; } else { mine = true; }
            }
            return theirs && !mine;
        } catch (RuntimeException e) { return false; }
    }

    public static int targetLifeLoss(SpellAbility sa, Card c) {
        try {
            for (SpellAbility x = sa.getRootAbility(); x != null; x = x.getSubAbility()) {
                if (x.getApi() != ApiType.LoseLife || !"You".equals(x.getParamOrDefault("Defined", "You"))) { continue; }
                final String am = x.getParamOrDefault("LifeAmount", "");
                final Card h = x.getHostCard();
                final String sv = h != null && h.hasSVar(am) ? String.valueOf(h.getSVar(am)) : am;
                if (!sv.startsWith("Targeted$")) { continue; }
                if (sv.contains("ManaCost") || sv.contains("CMC")) { return c.getCMC(); }
                if (sv.contains("Power")) { return Math.max(0, c.getNetPower()); }
                if (sv.contains("Toughness")) { return Math.max(0, c.getNetToughness()); }
            }
        } catch (RuntimeException e) { /* unknown */ }
        return -1;
    }

    public static boolean lifeSafeTarget(Player ai, SpellAbility sa, Card c) {
        final int l = targetLifeLoss(sa, c);
        if (l < 0 || !ai.canLoseLife()) { return true; }
        final int life = ai.getLife();
        return life > 5 ? life - l >= 5 : l < life && l <= 1;
    }

    /** True when sa exiles/recurs an instant or sorcery from graveyard to imprint, copy, or replay it (e.g. spell-carrier triggers). */
    static boolean isSpellImprintOrCopy(SpellAbility sa) {
        if (sa == null) { return false; }
        final String vt = String.valueOf(sa.getParam("ValidTgts"));
        if (!vt.contains("Instant") && !vt.contains("Sorcery")) { return false; }
        if (!"Graveyard".equals(sa.getParam("Origin")) && (sa.getTargetRestrictions() == null
                || sa.getTargetRestrictions().getZone() == null
                || !sa.getTargetRestrictions().getZone().contains(ZoneType.Graveyard))) {
            return false;
        }
        if ("Exile".equals(sa.getParam("Destination")) && (sa.hasParam("RememberChanged") || sa.hasParam("Imprint"))) {
            return true;
        }
        for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
            final ApiType a = s.getApi();
            if (a == ApiType.Animate || a == ApiType.Play || a == ApiType.CopySpellAbility || s.hasParam("ImprintCards")) {
                return true;
            }
        }
        return "Hand".equals(sa.getParam("Destination"));
    }

    /** General MTG spell value heuristic for repeatable free-cast / imprint / graveyard-recursion targets (zero card names). */
    static int proactiveSpellScore(Card c) {
        if (c == null) { return 0; }
        return proactiveSpellScore(c.getFirstSpellAbility());
    }

    static int proactiveSpellScore(SpellAbility sp) {
        if (sp == null) { return 10; }
        int best = 20;
        boolean hasDraw = false, hasDigOrScry = false;
        for (SpellAbility s = sp; s != null; s = s.getSubAbility()) {
            final ApiType a = s.getApi();
            if (a == null) { continue; }
            int sc = 20;
            if (a == ApiType.Counter) {
                sc = 5; // dead on an empty stack (e.g. combat-damage trigger)
            } else if (a == ApiType.Destroy || a == ApiType.DestroyAll) {
                sc = 100;
            } else if (a == ApiType.ChangeZone || a == ApiType.ChangeZoneAll) {
                final String orig = s.getParam("Origin");
                final String dest = s.getParam("Destination");
                if ("Battlefield".equals(orig) && !"Battlefield".equals(dest)) {
                    sc = "Exile".equals(dest) ? 100 : 94; // exile/bounce removal
                } else if ("Library".equals(orig) && ("Hand".equals(dest) || "Battlefield".equals(dest) || "Library".equals(dest))) {
                    sc = 80; // tutor
                } else if ("Graveyard".equals(orig) && ("Hand".equals(dest) || "Battlefield".equals(dest))) {
                    sc = 76; // recursion
                }
            } else if (a == ApiType.DealDamage || a == ApiType.DamageAll) {
                sc = 92;
            } else if (a == ApiType.Sacrifice || a == ApiType.LoseLife) {
                sc = 88;
            } else if (a == ApiType.Draw) {
                hasDraw = true;
                sc = 82;
            } else if (a == ApiType.Dig || a == ApiType.Surveil || a == ApiType.Scry) {
                hasDigOrScry = true;
                sc = a == ApiType.Dig ? 80 : 45;
            } else if (a == ApiType.Token || a == ApiType.CopyPermanent || a == ApiType.PutCounter || a == ApiType.Proliferate) {
                sc = 75;
            } else if (a == ApiType.Pump || a == ApiType.PumpAll) {
                final String nd = s.getParam("NumDef");
                if (nd != null && nd.startsWith("-")) { sc = 92; } // -X/-X removal
                else if (Tab.indestructibleOrRegenOnly(s) || Tab.shroudOrHexproofOnly(s)) { sc = 12; }
                else { sc = 62; }
            } else if (a == ApiType.Tap || a == ApiType.TapAll || a == ApiType.Untap) {
                sc = 55;
            } else if (a == ApiType.Mana) {
                sc = 35;
            } else if (a == ApiType.GainLife || a == ApiType.PeekAndReveal) {
                sc = 30;
            } else if (a == ApiType.PreventDamage || a == ApiType.Protection || a == ApiType.Regenerate || a == ApiType.Fog) {
                sc = 12;
            }
            if (sc > best || (a == ApiType.Counter && best == 20)) { best = sc; }
        }
        if (hasDraw && hasDigOrScry) { best = Math.max(best, 86); }
        if (sp.costHasManaX()) { best -= 40; } // free cast forces X = 0
        return best;
    }

    static boolean grantsTapAbility(SpellAbility sa) {
        if (sa.getApi() != ApiType.Animate || !sa.hasParam("Abilities") || sa.hasParam("Duration")
                || sa.hasParam("Keywords") || Pod.api(sa) != Pod.HELP || sa.getHostCard() == null) { return false; }
        final String key = sa.getParam("Abilities");
        if (key.contains(",")) { return false; }
        final String script = sa.getHostCard().getSVar(key);
        if (script == null || script.isBlank()) { return false; }
        final var params = AbilityFactory.getMapParams(script);
        return params.containsKey("AB") && params.containsKey("Cost") && new Cost(params.get("Cost"), true).hasTapCost();
    }

    // The granted action is usable only until end of turn. One-step resolution cannot see its activation.
    static Card readyTapRecipient(Player ai, SpellAbility sa) {
        Card best = null;
        for (GameEntity e : sa.getTargetRestrictions().getAllCandidates(sa)) {
            if (!(e instanceof Card c) || c.getController() == null || ai.isOpponentOf(c.getController())
                    || c.isSick() || !c.canTap()) { continue; }
            if (c.getController() == ai) { return c; }
            if (best == null) { best = c; }
        }
        return best;
    }

    public static boolean safeTargets(Player ai, SpellAbility sa) {
        sa.resetTargets();
        final TargetRestrictions tr = sa.getTargetRestrictions();
        if (tr == null) { return true; }
        final String vt0 = String.valueOf(sa.getParam("ValidTgts"));
        final boolean ownByDesign = (vt0.contains("YouCtrl") || vt0.contains("YouOwn")) && !vt0.contains("Opp") && !vt0.contains("YouDontCtrl");
        if (onlyOwnSide(ai, sa) && !ownByDesign) { return false; }
        if (grantsTapAbility(sa) && sa.getMaxTargets() == 1 && !tr.isRandomTarget()) {
            final Card ready = readyTapRecipient(ai, sa);
            if (ready != null) {
                sa.getTargets().add(ready);
                return sa.isTargetNumberValid();
            }
        }
        // The one-step picker enumerates cards and players. A spell's source
        // card is not a spell target. Use the stack-instance path below.
        if (TrigTgt.ON && !tgtStack(sa)) {
            final Boolean r = TrigTgt.choose(ai, sa, tr);
            if (r != null) { return r; }
            sa.resetTargets();
        }
        final List<Card> opp = new ArrayList<>(), own = new ArrayList<>();
        final List<Player> oppP = new ArrayList<>();
        final List<GameObject> rest = new ArrayList<>();
        final GameEntity curAttached = sa.getApi() == ApiType.Attach && sa.getHostCard() != null ? sa.getHostCard().getAttachedTo() : null;
        for (GameEntity e : tr.getAllCandidates(sa)) {
            if (curAttached != null && e == curAttached) { continue; }
            if (e instanceof Card c && c.isInZone(ZoneType.Stack)) { continue; }
            if (e instanceof Card) {
                final Card c = (Card) e;
                final Player cp = c.getController() != null ? c.getController() : c.getOwner();
                if (cp != null && ai.isOpponentOf(cp)) { opp.add(c); }
                else if (cp == ai) { own.add(c); }
            } else if (e instanceof Player && ai.isOpponentOf((Player) e)) {
                oppP.add((Player) e);
            } else if (e == ai || !(e instanceof Player)) {
                rest.add(e);
            }
        }
        opp.removeIf(c -> !lifeSafeTarget(ai, sa, c));
        own.removeIf(c -> !lifeSafeTarget(ai, sa, c));
        if (TgtInert.ON) {   // [FEAT10] ftab.fix.tgtinert: do-nothing targets only when nothing else is left
            final boolean a1 = TgtInert.setAside(ai, sa, opp), a2 = TgtInert.setAside(ai, sa, own);
            if (a1 || a2) { TgtInert.CNT.incrementAndGet(0); }
        }
        if (sa.getApi() == ApiType.TapOrUntap && !opp.isEmpty() && opp.stream().allMatch(Card::isTapped)
                && own.stream().anyMatch(Card::isTapped)) {
            opp.clear();
        }
        final boolean harmful = !ownByDesign && (!OurAi.helpful(sa) || sa.getApi() == ApiType.CopyPermanent && !vt0.contains("YouCtrl"));
        if (harmful && opp.size() > 1 && tr.getZone() != null && tr.getZone().contains(ZoneType.Battlefield) && tr.getZone().contains(ZoneType.Graveyard)) {
            final List<Card> bf = new ArrayList<>();
            for (Card c : opp) { if (c.isInZone(ZoneType.Battlefield)) { bf.add(c); } }
            if (!bf.isEmpty()) { opp.retainAll(bf); }
        }
        if (!harmful) {
            final List<Card> t = new ArrayList<>(opp); opp.clear(); opp.addAll(own); own.clear(); own.addAll(t);
            final List<Card> mineOnly = new ArrayList<>();
            for (Card c : opp) { if (c.getController() == ai) { mineOnly.add(c); } }
            if (!mineOnly.isEmpty()) { opp.retainAll(mineOnly); }
            for (Player p : oppP) { rest.add(p); }
            oppP.clear();
            rest.add(0, ai);
        }
        if (sa.getSubAbility() != null && "ParentTarget".equals(sa.getSubAbility().getParam("TargetsWithDefinedController"))
                && "Graveyard".equals(sa.getSubAbility().getParam("Origin"))) {
            final int need = sa.getXManaCostPaid() != null ? sa.getXManaCostPaid() : 1;
            oppP.removeIf(p -> p.getCardsIn(ZoneType.Graveyard).size() < need);
            oppP.sort(Comparator.comparingInt((Player p) -> -p.getCardsIn(ZoneType.Graveyard).size()).thenComparingInt(Player::getLife));
        } else {
            oppP.sort(Comparator.comparingInt(Player::getLife));
        }
        if (harmful && opp.size() > 1) {
            final Set<Card> already = alreadyTargeted(ai, sa);
            if (!already.isEmpty() && opp.stream().anyMatch(c -> !already.contains(c))) { opp.removeIf(already::contains); }
        }
        if (harmful) {
            final List<SpellAbility> oppS = new ArrayList<>();
            for (SpellAbilityStackInstance si : ai.getGame().getStack()) {
                final SpellAbility s = si.getSpellAbility();
                if (s != sa && s != sa.getRootAbility() && s.getActivatingPlayer() != null && ai.isOpponentOf(s.getActivatingPlayer()) && tgtStack(sa) && sa.canTarget(s)) { oppS.add(s); }
            }
            oppS.sort(Comparator.comparingInt((SpellAbility s) -> s.getHostCard() == null ? 0 : -s.getHostCard().getCMC()));
            for (SpellAbility s : oppS) {
                if (!sa.canAddMoreTarget()) { break; }
                sa.getTargets().add(s);
                if (sa.isMinTargetChosen()) { break; }
            }
        }
        boolean cardsFirst = harmful && !opp.isEmpty();
        final List<Card> oppRest = new ArrayList<>();
        if (cardsFirst && sa.getApi() == ApiType.DealDamage) {
            int dmg = 0;
            try { dmg = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("NumDmg", "0"), sa); } catch (RuntimeException e) { dmg = 0; }
            final List<Card> kill = new ArrayList<>();
            for (Card c : opp) { if (c.isCreature() && c.getLethalDamage() <= dmg || c.isPlaneswalker() && c.getCurrentLoyalty() <= dmg) { kill.add(c); } }
            if (kill.isEmpty()) { cardsFirst = false; } else { oppRest.addAll(opp); oppRest.removeAll(kill); opp.retainAll(kill); }
            for (Player p : oppP) {
                if (dmg > 0 && p.canLoseLife() && p.getLife() <= dmg && sa.canTarget(p)) { cardsFirst = false; break; }
            }
        }
        if (!cardsFirst) { addPlayers(sa, oppP); }
        final boolean spellCarrierPick = !harmful && isSpellImprintOrCopy(sa);
        for (int guard = 0; guard < 64 && sa.canAddMoreTarget() && !opp.isEmpty(); guard++) {
            final Card c;
            if (spellCarrierPick) {
                Card bestC = opp.get(0);
                int bestS = proactiveSpellScore(bestC);
                for (int oi = 1; oi < opp.size(); oi++) {
                    final Card oc = opp.get(oi);
                    final int os = proactiveSpellScore(oc);
                    if (os > bestS) { bestS = os; bestC = oc; }
                }
                c = bestC;
            } else {
                c = forge.ai.ComputerUtilCard.getBestAI(opp);
            }
            if (c == null) { break; }
            opp.remove(c);
            if (sa.canTarget(c)) { sa.getTargets().add(c); }
        }
        if (cardsFirst && !sa.isMinTargetChosen()) { addPlayers(sa, oppP); }
        if (!sa.isMinTargetChosen()) {
            for (Card c : oppRest) {
                if (sa.isMinTargetChosen() || !sa.canAddMoreTarget()) { break; }
                if (sa.canTarget(c) && !sa.getTargets().contains(c)) { sa.getTargets().add(c); }
            }
        }
        if (!sa.isMinTargetChosen() && harmfulToTarget(sa) && !sa.isMandatory() && !sa.isTrigger() && !own.isEmpty()) {
            sa.resetTargets();
            OWN_FILL_DECLINED.set(Boolean.TRUE);
            return false;
        }
        if (!harmful && !sa.isMinTargetChosen() && !own.isEmpty() && helpDeclines(ai, sa)) {
            sa.resetTargets();
            return false;
        }
        for (int guard = 0; guard < 64 && !sa.isMinTargetChosen() && !own.isEmpty(); guard++) {
            final Card c = forge.ai.ComputerUtilCard.getWorstAI(own);
            if (c == null) { break; }
            own.remove(c);
            if (sa.canTarget(c)) { sa.getTargets().add(c); }
        }
        for (GameObject o : rest) {
            if (sa.isMinTargetChosen() || !sa.canAddMoreTarget()) { break; }
            if (sa.canTarget(o)) { sa.getTargets().add(o); }
        }
        costTrim(ai, sa);
        if (sa.isDividedAsYouChoose() && sa.isTargetNumberValid()) { divide(sa); }
        if (sa.isTargetNumberValid()) { return true; }
        sa.resetTargets();
        return false;
    }

    static boolean charmNoMode(SpellAbility sa) {
        try {
            if (sa.getApi() != ApiType.Charm) { return false; }
            final List<AbilitySub> ch = sa.getAdditionalAbilityList("Choices");
            if (ch == null || ch.isEmpty()) { return false; }
            for (AbilitySub m : ch) {
                m.setActivatingPlayer(sa.getActivatingPlayer());
                if (!m.usesTargeting() || m.getTargetRestrictions() == null) { return false; }
                if (m.getTargetRestrictions().getMinTargets(m.getHostCard(), m) == 0) { return false; }
                if (!m.getTargetRestrictions().getAllCandidates(m, false).isEmpty() && !ownSideOnly(sa.getActivatingPlayer(), m)) { return false; }
            }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    boolean spreeUnpayable(SpellAbility sa) {
        try {
            if (sa.getApi() != ApiType.Charm) { return false; }
            final List<AbilitySub> ch = sa.getAdditionalAbilityList("Choices");
            if (ch == null || ch.isEmpty()) { return false; }
            for (AbilitySub m : ch) { if (!m.hasParam("ModeCost")) { return false; } }
            for (AbilitySub m : ch) { if (modeAffordable(sa, new ArrayList<>(), m)) { return false; } }
            return true;
        } catch (RuntimeException e) { return false; }
    }

    static void costTrim(Player ai, SpellAbility cur) {
        try {
            if (cur == null || cur.getTargets() == null) { return; }
            trimVariableCosts(ai, cur);
            if (cur.getTargets().size() < 2) { return; }
            final SpellAbility root = cur.getRootAbility();
            if (root == null || !root.isSpell() || root.getHostCard() == null || !root.getHostCard().isInZone(ZoneType.Stack)) { return; }
            if (root.getPayCosts() == null || !root.getPayCosts().hasManaCost()) { return; }
            for (int guard = 0; guard < 20 && cur.getTargets().size() > 1; guard++) {
                if (ComputerUtilMana.canPayManaCost(root, ai, 0, false)) { return; }
                final List<GameObject> l = new ArrayList<>(cur.getTargets());
                final GameObject last = l.get(l.size() - 1);
                cur.getTargets().remove(last);
                if (!cur.isMinTargetChosen()) { cur.getTargets().add(last); return; }
            }
        } catch (RuntimeException e) { /* keep targets */ }
    }

    private boolean aiTargets(SpellAbility cur) {
        OWN_FILL_DECLINED.set(Boolean.FALSE);
        final boolean ok = safeTargets(getPlayer(), cur);
        if (!ok && OWN_FILL_DECLINED.get()) { st.def("TARGET_OWN_SIDE_DECLINED"); declinedNow = true; }
        return ok;
    }

    public void markTrialDirty() { trialDirty = true; }

    public <T> T tryOption(Decision d, int i, java.util.function.BiFunction<Game, Player, T> eval) {
        if (!"PRIORITY".equals(d.type) || i < 0 || i >= d.opts.size() || inTrial || trialBroken) { return null; }
        if ("pass".equals(d.opts.get(i).k)) { return eval.apply(getGame(), player); }
        if (!combatGuarded()) { return null; }
        final GameMemento m = capture();
        return m == null ? null : trial((SpellAbility) d.opts.get(i).ref, i, m, TrialGuard.combat(getGame()), eval);
    }

    public <T> List<T> tryOptions(Decision d, java.util.function.BiFunction<Game, Player, T> eval) {
        final List<T> out = new ArrayList<>();
        GameMemento m = null;
        TrialGuard cg = null;
        for (int i = 0; i < d.opts.size(); i++) {
            if (!"PRIORITY".equals(d.type) || inTrial || trialBroken) {
                out.add(null);
            } else if ("pass".equals(d.opts.get(i).k)) {
                out.add(eval.apply(getGame(), player));
            } else if (!combatGuarded()) {
                out.add(null);
            } else {
                if (m == null) { m = capture(); cg = TrialGuard.combat(getGame()); }
                out.add(m == null ? null : trial((SpellAbility) d.opts.get(i).ref, i, m, cg, eval));
            }
        }
        return out;
    }

    private boolean combatGuarded() {
        if (getGame().getCombat() == null || !TrialGuard.ON || TrialGuard.OK) { return true; }
        st.def("TRIAL_COMBAT_UNGUARDED");
        return false;
    }

    private GameMemento capture() {
        try { return GameMemento.capture(getGame()); }
        catch (Throwable e) { st.def("TRIAL_CAPTURE_FAILED"); trialBroken = true; return null; }
    }

    private void withAiControllers(List<Player> ps, int i, Runnable body) {
        if (i >= ps.size()) { body.run(); return; }
        final Player p = ps.get(i);
        p.runWithController(() -> withAiControllers(ps, i + 1, body), Variants.lineAi(getGame(), p, variants));
    }

    private <T> T trial(SpellAbility sa, int i, GameMemento m, TrialGuard cg, java.util.function.BiFunction<Game, Player, T> eval) {
        return trialRun(() -> {
            if (sa.isLandAbility()) {
                if (!sa.canPlay()) { return false; }
                sa.resolve();
                return true;
            }
            return ComputerUtil.handlePlayingSpellAbility(player, sa, s -> {
                cmcXFix(player, s);
                s.setupTargets();
                targetCostFix(player, s);
                pumpTapFix(player, s);
                if (s.isTargetNumberValid()) { PayPlan.prefloat(player, s); }
            });
        }, sa, i, m, cg, eval);
    }

    @SuppressWarnings("unchecked")
    private <T> T trialRun(java.util.function.BooleanSupplier play, SpellAbility sa, int i, GameMemento m, TrialGuard cg,
                           java.util.function.BiFunction<Game, Player, T> eval) {
        final TrialGuard ag = TrialGuard.ability(sa);
        final Card th = sa == null ? null : sa.getHostCard();
        final forge.game.zone.Zone thFrom = th == null ? null : th.getCastFrom();
        final SpellAbility thSa = th == null ? null : th.getCastSA();
        final Game game = getGame();
        final int logN = game.getGameLog().size();
        final java.util.Random rnd = MyRandom.getRandom();
        final forge.game.Match match = game.getMatch();
        final long t0 = System.nanoTime();
        final Object[] res = new Object[1];
        inTrial = true;
        trialDirty = true;
        st.trials++;
        if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = true; }
        try {
            MyRandom.setRandom(new java.util.Random(0x9E3779B97F4A7C15L * (gameId + 1) + 1000003L * st.asked + i));
            final int stack0 = game.getStack().size();
            withAiControllers(new ArrayList<>(game.getPlayers()), 0, () -> {
                if (!play.getAsBoolean()) { return; }
                final Set<Card> affected = new HashSet<>();
                game.getAction().checkStateEffects(false, affected);
                game.getStack().addAllTriggeredAbilitiesToStack();
                int guard = 0;
                while (game.getStack().size() > stack0 && !game.isGameOver() && guard++ < 200) {
                    game.getStack().resolveStack();
                    game.getAction().checkStateEffects(false, affected);
                    game.getStack().addAllTriggeredAbilitiesToStack();
                }
                res[0] = eval.apply(game, player);
            });
            if (res[0] == null) { st.def("TRIAL_NOT_PLAYABLE"); }
        } catch (Throwable e) {
            st.def("TRIAL_EXCEPTION");
            res[0] = null;
        } finally {
            boolean ok;
            try { ok = m.restore(); } catch (Throwable e) { ok = false; }
            if (cg != null && !cg.restore()) { ok = false; }
            if (ag != null) { ag.restore(); }
            if (th != null && sa.getHostCard() != th) { sa.setHostCard(th); }
            if (th != null && (th.getCastFrom() != thFrom || th.getCastSA() != thSa)) {
                th.setCastFrom(thFrom);
                th.setCastSA(thSa);
            }
            game.getGameLog().truncateTo(logN);
            MyRandom.setRandom(rnd);
            if (match instanceof TrialMatch) { ((TrialMatch) match).quiet = false; }
            inTrial = false;
            if (!ok || !m.problems.isEmpty()) {
                st.def("TRIAL_RESTORE_PROBLEM");
                trialBroken = true;
            }
            st.trialNanos += System.nanoTime() - t0;
        }
        return (T) res[0];
    }

    private SpellAbility chosenByPolicy;

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        if (!teach && aiTypes.contains("PRIORITY")) { return super.chooseSpellAbilityToPlay(); }
        if (teaching()) {
            List<SpellAbility> legal = legalPlays();
            Decision d = priorityDecision(legal);
            List<SpellAbility> r = super.chooseSpellAbilityToPlay();
            int idx = 0;
            if (r != null && !r.isEmpty()) {
                SpellAbility c = r.get(0);
                idx = indexOfRef(d, c);
                if (idx < 0) {
                    String k = key(c);
                    for (int i = 0; i < legal.size() && idx < 0; i++) {
                        if (key(legal.get(i)).equals(k)) { idx = i + 1; }
                    }
                }
            }
            tell(d, idx);
            if (r != null && !r.isEmpty()) { tellTargets(r.get(0)); }
            return r;
        }
        if (!real()) { return super.chooseSpellAbilityToPlay(); }
        final Game game = getGame();
        String wk = game.getPhaseHandler().getTurn() + "/" + game.getPhaseHandler().getPhase() + "/" + game.getStack().size();
        if (!wk.equals(windowKey)) {
            windowKey = wk;
            windowAsks = 0;
            excluded.clear();
        }
        if (++windowAsks > 30) { st.loopPass++; return null; }
        List<SpellAbility> legal = legalPlays();
        final List<String> ks = keys(legal);
        trialDirty = false;
        int i = ask(priorityDecision(legal));
        if (i == 0) { return null; }
        chosenByPolicy = legal.get(i - 1);
        if (trialDirty) {
            trialDirty = false;
            chosenByPolicy = null;
            final String k = ks.get(i - 1);
            for (SpellAbility sa : legalPlays()) {
                if (key(sa).equals(k)) { chosenByPolicy = sa; break; }
            }
            if (chosenByPolicy == null) { st.def("TRIAL_REMAP_MISS"); return null; }
        }
        List<SpellAbility> r = new ArrayList<>();
        r.add(chosenByPolicy);
        return r;
    }

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        if (!passesCastRestrictions(sa)) { return false; }
        if (!real() || sa != chosenByPolicy) { return super.playChosenSpellAbility(sa); }
        chosenByPolicy = null;
        if (sa.isLandAbility()) {
            if (sa.canPlay()) { sa.resolve(); return true; }
            excluded.add(key(sa));
            return false;
        }
        boolean ok;
        declinedNow = false;
        lastDef = null;
        try {
            payMemClear(player, sa);
            final String var = variantOf(sa);
            final Integer x = var != null ? sa.getXManaCostPaid() : null;
            final String sig = var != null ? playSig() : null;
            ok = ComputerUtil.handlePlayingSpellAbility(player, sa, s -> {
                if (x != null) { s.setXManaCostPaid(x); }
                cmcXFix(player, s);
                s.setupTargets();
                pumpTapRetarget(s);
                if (s.isTargetNumberValid() && PayPlan.prefloat(player, s)) { st.def("PAYPLAN"); }
                payMemClear(player, s);
            });
            if (var != null) {
                if (ok && !sa.isSpell() && !sa.isPwAbility() && sa.getHostCard() != null) {
                    final SpellAbility base = Variants.baseOf(sa);
                    if (base != null && base != sa) { sa.getHostCard().addAbilityActivated(base); }
                }
                if (ok && sig.equals(playSig())) { excluded.add(key(sa)); }
            }
        } catch (RuntimeException e) {
            st.def("PLAY_EXCEPTION");
            lastDef = "PLAY_EXCEPTION";
            ok = false;
        }
        if (!ok) {
            final boolean tgtBad = chainTargets(sa) && !sa.isTargetNumberValid();
            if (declinedNow) { st.declinedPlays++; st.def("PLAY_DECLINED_OWN_SIDE"); }
            else if (!tgtBad && !"PLAY_EXCEPTION".equals(lastDef)) {
                st.payFailed++;
                st.def("FAILED_PLAY_PAYMENT");
                st.payFailedCards.merge(sa.getHostCard() == null ? "?" : sa.getHostCard().getName(), 1, Integer::sum);
                payFailedKeys.add(payFailKey(sa));
            } else {
                st.failedPlays++;
                st.def(tgtBad ? "FAILED_PLAY_TARGETS" : "FAILED_PLAY_COST_OR_OTHER");
                st.failedWhat = sa.getHostCard() + (tgtBad ? " (targets)" : " (exception)");
            }
            excluded.add(key(sa));
        }
        return ok;
    }

    public static boolean payMemClear(Player player, SpellAbility sa) {
        if (player == null || sa == null || sa.isManaAbility()) { return false; }
        try {
            final Set<Card> t = forge.ai.AiCardMemory.getMemorySet(player, forge.ai.AiCardMemory.MemorySet.PAYS_TAP_COST);
            final Set<Card> s = forge.ai.AiCardMemory.getMemorySet(player, forge.ai.AiCardMemory.MemorySet.PAYS_SAC_COST);
            if ((t == null || t.isEmpty()) && (s == null || s.isEmpty())) { return false; }
            forge.ai.AiCardMemory.clearMemorySet(player, forge.ai.AiCardMemory.MemorySet.PAYS_TAP_COST);
            forge.ai.AiCardMemory.clearMemorySet(player, forge.ai.AiCardMemory.MemorySet.PAYS_SAC_COST);
            return true;
        } catch (RuntimeException e) { return false; }
    }

    static boolean tgtStack(SpellAbility sa) {
        try {
            final TargetRestrictions tr = sa.getTargetRestrictions();
            return tr != null && tr.getZone() != null && tr.getZone().contains(ZoneType.Stack);
        } catch (RuntimeException e) { return true; }
    }

    static boolean reqHome(Combat combat, List<Card> poss) {
        try {
            final Map<Card, forge.game.combat.AttackRequirement> req = combat.getAttackConstraints().getRequirements();
            for (Card c : poss) {
                final forge.game.combat.AttackRequirement r = req.get(c);
                if (r == null || combat.isAttacking(c)) { continue; }
                for (org.apache.commons.lang3.tuple.Pair<GameEntity, Integer> pr : r.getSortedRequirements()) { if (pr.getValue() > 0) { return true; } }
            }
        } catch (RuntimeException e) { return false; }
        return false;
    }

    static boolean atLeast(forge.game.combat.AttackRequirement r, GameEntity q, int top) {
        for (org.apache.commons.lang3.tuple.Pair<GameEntity, Integer> pr : r.getSortedRequirements()) {
            if ((pr.getKey() == q || pr.getKey().equals(q)) && pr.getValue() >= top) { return true; }
        }
        return false;
    }

    // ------------------------------------------------------------------ targets
    Decision targetDecision(SpellAbility cur) {
        final TargetRestrictions tr = cur.getTargetRestrictions();
        List<GameObject> cand = new ArrayList<>();
        for (GameEntity e : tr.getAllCandidates(cur)) {
            // Stack entries are added as SpellAbility objects below. Their
            // source cards can otherwise win the same target search twice.
            if (e instanceof Card c && c.isInZone(ZoneType.Stack)) { continue; }
            if (!cur.getTargets().contains(e)) { cand.add(e); }
        }
        byRelativeSeat(cand);
        for (SpellAbilityStackInstance si : getGame().getStack()) {
            SpellAbility s = si.getSpellAbility();
            if (s != cur && s != cur.getRootAbility() && tgtStack(cur) && cur.canTarget(s) && !cur.getTargets().contains(s)) { cand.add(s); }
        }
        if (cand.isEmpty()) { return null; }
        Decision d = new Decision("TARGET");
        if (cur.getHostCard() != null) { d.subj = String.valueOf(cur.getHostCard().getId()); }
        d.prompt = String.valueOf(cur.getDescription());
        bind(d, cur);
        picks(d, cur.getMinTargets(), cur.getMaxTargets(), cur.getTargets());
        int slots = 0;
        for (SpellAbility a = cur.getRootAbility() == null ? cur : cur.getRootAbility(); a != null && slots < 32; a = a.getSubAbility()) {
            if (a == cur) { d.slot = slots; }
            if (a.usesTargeting()) { slots++; }
        }
        d.slots = slots;
        if (cur.getTargets().size() >= cur.getMinTargets()) { d.add("done"); }
        for (GameObject o : cand) { d.add(o instanceof Player ? "player" : "obj", ref(o), nm(o), null, null, o); }
        return d;
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility cur) {
        if (!real()) { return super.chooseTargetsFor(cur); }
        final boolean pending = SearchFix.SRCHTGT && SearchFix.applyPending(getPlayer(), cur);
        if (grantsTapAbility(cur)) { return aiTargets(cur); }
        if (pending) { return true; }
        if (aiTypes.contains("TARGET")) { return aiTargets(cur); }
        final TargetRestrictions tr = cur.getTargetRestrictions();
        if (tr != null && onlyOwnSide(getPlayer(), cur)) {
            st.def("TARGET_OWN_SIDE_DECLINED");
            declinedNow = true;
            return false;
        }
        if (tr == null || tr.isRandomTarget()) { return aiTargets(cur); }
        final int max = cur.getMaxTargets();
        int guard = 0;
        while (cur.getTargets().size() < max && guard++ < 40) {
            Decision d = targetDecision(cur);
            if (d == null) { break; }
            Decision.Opt o = d.opts.get(ask(d));
            if ("done".equals(o.k)) { break; }
            cur.getTargets().add((GameObject) o.ref);
        }
        if (harmfulToTarget(cur) && hitsOwnSide(getPlayer(), cur) && hasOppCandidate(getPlayer(), cur)) {
            st.def("TARGET_OWN_SIDE_RETARGETED");
            return safeTargets(getPlayer(), cur);
        }
        costTrim(getPlayer(), cur);
        if (cur.isDividedAsYouChoose() && cur.getTargets().size() > 0) {
            int total = cur.getStillToDivide(), n = cur.getTargets().size(), k = 0;
            for (GameObject t : cur.getTargets()) { cur.addDividedAllocation(t, total / n + (k++ == 0 ? total % n : 0)); }
        }
        return cur.isTargetNumberValid();
    }

    private void tellTargets(SpellAbility root) {
        for (SpellAbility cur = root; cur != null; cur = cur.getSubAbility()) {
            if (!cur.usesTargeting() || cur.getTargetRestrictions() == null || cur.getTargetRestrictions().isRandomTarget()
                    || cur.getTargets() == null || cur.getTargets().size() == 0) { continue; }
            final TargetChoices tc = cur.getTargets();
            final List<GameObject> chosen = new ArrayList<>();
            for (GameObject o : tc) { chosen.add(o); }
            try {
                cur.resetTargets();
                for (GameObject o : chosen) {
                    Decision d = targetDecision(cur);
                    if (d != null) { tell(d, indexOfRef(d, o)); }
                    cur.getTargets().add(o);
                }
                if (cur.getTargets().size() < cur.getMaxTargets()) {
                    Decision d = targetDecision(cur);
                    if (d != null && "done".equals(d.opts.get(0).k)) { tell(d, 0); }
                }
            } catch (RuntimeException e) { st.def("TEACH_TARGET_EXCEPTION"); }
            finally { cur.resetTargets(); cur.setTargets(tc); }
        }
    }

    private static boolean chainTargets(SpellAbility sa) {
        for (SpellAbility a = sa; a != null; a = a.getSubAbility()) { if (a.usesTargeting()) { return true; } }
        return false;
    }

    @Override
    public boolean playTrigger(Card host, WrappedAbility w, boolean isMandatory) {
        if (w.getApi() == ApiType.Charm || w.hasParam("TargetingPlayer") || !chainTargets(w) || !live()) {
            return super.playTrigger(host, w, isMandatory);
        }
        if (!isMandatory && trigLoopStop(host, w)) { return false; }
        if (!prepareTargets(w, isMandatory)) { return false; }
        if (!mine("TARGET")) { return ComputerUtil.playNoStack(w.getActivatingPlayer(), w, getGame(), true); }
        if (teach) { tellTargets(w); return ComputerUtil.playNoStack(w.getActivatingPlayer(), w, getGame(), true); }
        List<SpellAbility> chain = new ArrayList<>();
        List<TargetChoices> old = new ArrayList<>();
        for (SpellAbility a = w; a != null; a = a.getSubAbility()) {
            if (a.usesTargeting() && !a.isDividedAsYouChoose()) { chain.add(a); old.add(a.getTargets()); }
        }
        boolean ok = true;
        for (SpellAbility a : chain) {
            a.resetTargets();
            if (!chooseTargetsFor(a)) { ok = false; break; }
        }
        if (!ok) {
            for (int i = 0; i < chain.size(); i++) { chain.get(i).resetTargets(); chain.get(i).setTargets(old.get(i)); }
        }
        return ComputerUtil.playNoStack(w.getActivatingPlayer(), w, getGame(), true);
    }

    // ------------------------------------------------------------------ combat
    private Decision attackDecision(Card c, Combat combat) {
        Decision d = new Decision("ATTACK").add("noattack");
        d.subj = String.valueOf(c.getId());
        List<GameObject> defs = new ArrayList<>();
        for (GameEntity def : combat.getDefenders()) { if (CombatUtil.canAttack(c, def)) { defs.add(def); } }
        byRelativeSeat(defs);
        for (GameObject def : defs) { d.add("attack", ref(def), nm(def), null, null, def); }
        return d;
    }

    private int atkAskTurn = -1, atkAsks;
    private static boolean taxed(Card c, Combat combat) {
        try {
            for (GameEntity d : combat.getDefenders()) {
                if (CombatUtil.canAttack(c, d) && CombatUtil.getAttackCost(c.getGame(), c, d) != null) { return true; }
            }
        } catch (RuntimeException e) { return false; }
        return false;
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        if (!mine("ATTACK")) { super.declareAttackers(attacker, combat); return; }
        final int turnNow = attacker.getGame().getPhaseHandler().getTurn();
        if (turnNow != atkAskTurn) { atkAskTurn = turnNow; atkAsks = 0; }
        if (++atkAsks >= 5) { engineAttack(combat); return; }
        List<Card> poss = new ArrayList<>();
        for (Card c : CombatUtil.getPossibleAttackers(attacker)) {
            if (atkAsks < 3 || !taxed(c, combat)) { poss.add(c); }
        }
        poss.sort(Comparator.comparingInt(Card::getId));
        if (teach) {
            super.declareAttackers(attacker, combat);
            Map<Card, GameEntity> chosen = new LinkedHashMap<>();
            boolean bands = false;
            for (Card c : combat.getAttackers()) {
                chosen.put(c, combat.getDefenderByAttacker(c));
                bands |= combat.getBandOfAttacker(c) != null && combat.getBandOfAttacker(c).getAttackers().size() > 1;
            }
            if (bands) { return; }
            combat.clearAttackers();
            for (Card c : poss) {
                Decision d = attackDecision(c, combat);
                GameEntity def = chosen.remove(c);
                tell(d, def == null ? 0 : indexOfRef(d, def));
                if (def != null) { combat.addAttacker(c, def); }
            }
            for (Map.Entry<Card, GameEntity> e : chosen.entrySet()) { combat.addAttacker(e.getKey(), e.getValue()); }
            return;
        }
        for (Card c : poss) {
            Decision d = attackDecision(c, combat);
            if (d.opts.size() > 1) {
                int i = ask(d);
                if (i > 0) { combat.addAttacker(c, (GameEntity) d.opts.get(i).ref); }
            }
        }
        boolean valid0 = CombatUtil.validateAttackers(combat);
        if (!valid0 && !combat.getAttackers().isEmpty() && reqHome(combat, poss)) {
            final List<Card> added = new ArrayList<>();
            try {
                final Map<Card, forge.game.combat.AttackRequirement> req = combat.getAttackConstraints().getRequirements();
                final Map<GameEntity, Integer> cnt = new HashMap<>();
                for (Card a0 : combat.getAttackers()) { cnt.merge(combat.getDefenderByAttacker(a0), 1, Integer::sum); }
                GameEntity main = null;
                for (Map.Entry<GameEntity, Integer> e : cnt.entrySet()) { if (main == null || e.getValue() > cnt.get(main)) { main = e.getKey(); } }
                for (Card c : poss) {
                    final forge.game.combat.AttackRequirement r = req.get(c);
                    if (r == null || combat.isAttacking(c)) { continue; }
                    GameEntity best = null; int top = 0;
                    for (org.apache.commons.lang3.tuple.Pair<GameEntity, Integer> pr : r.getSortedRequirements()) {
                        if (pr.getValue() > top && combat.getDefenders().contains(pr.getKey()) && CombatUtil.canAttack(c, pr.getKey())) { top = pr.getValue(); best = pr.getKey(); }
                    }
                    if (top <= 0) { continue; }
                    final GameEntity at = main != null && CombatUtil.canAttack(c, main) && atLeast(r, main, top) ? main : best;
                    combat.addAttacker(c, at);
                    added.add(c);
                }
            } catch (RuntimeException ex) { /* fallback below */ }
            if (!added.isEmpty() && CombatUtil.validateAttackers(combat)) { valid0 = true; }
            else { for (Card c : added) { if (combat.isAttacking(c)) { combat.removeFromCombat(c); } } }
        }
        if (!valid0) {
            st.attackRepaired++;
            combat.clearAttackers();
            super.declareAttackers(attacker, combat);
            if (atkAsks >= 3) { for (Card c : new ArrayList<>(combat.getAttackers())) { if (taxed(c, combat)) { combat.removeFromCombat(c); } } }
            if (!CombatUtil.validateAttackers(combat)) {
                engineAttack(combat);
                if (!CombatUtil.validateAttackers(combat)) { st.invalidAttack++; }
            }
        }
        boolean removed = false;
        for (Card c : new ArrayList<>(combat.getAttackers())) {
            final GameEntity df = combat.getDefenderByAttacker(c);
            if (df != null && !combat.getDefenders().contains(df)) { combat.removeFromCombat(c); removed = true; }
        }
        if (removed && atkAsks >= 2 && !CombatUtil.validateAttackers(combat)) { engineAttack(combat); }
    }

    private void engineAttack(Combat combat) {
        combat.clearAttackers();
        try {
            for (Map.Entry<Card, GameEntity> e : combat.getAttackConstraints().getLegalAttackers().getLeft().entrySet()) { combat.addAttacker(e.getKey(), e.getValue()); }
        } catch (RuntimeException ex) { combat.clearAttackers(); }
    }

    private Decision blockDecision(Card b, List<Card> attackers, Combat combat) {
        Decision d = new Decision("BLOCK").add("noblock");
        d.subj = String.valueOf(b.getId());
        for (Card a : attackers) {
            if (CombatUtil.canBlock(a, b, combat)) { d.add("block", String.valueOf(a.getId()), ObsEncoder.name(a), null, null, a); }
        }
        return d;
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        if (!mine("BLOCK")) { super.declareBlockers(defender, combat); return; }
        List<Card> attackers = new ArrayList<>();
        for (Card a : combat.getAttackers()) {
            if (combat.getDefenderPlayerByAttacker(a) == defender) { attackers.add(a); }
        }
        List<Card> mine = new ArrayList<>();
        for (Card b : defender.getCreaturesInPlay()) { mine.add(b); }
        mine.sort(Comparator.comparingInt(Card::getId));
        if (teach) {
            super.declareBlockers(defender, combat);
            Map<Card, List<Card>> chosen = new LinkedHashMap<>();
            for (Card b : CardLists.filterControlledBy(combat.getAllBlockers(), defender)) {
                chosen.put(b, new ArrayList<>(combat.getAttackersBlockedBy(b)));
            }
            for (Card b : chosen.keySet()) { combat.undoBlockingAssignment(b); }
            for (Card b : mine) {
                List<Card> as = chosen.remove(b);
                if (CombatUtil.canBlock(b, combat)) {
                    Decision d = blockDecision(b, attackers, combat);
                    tell(d, as == null || as.isEmpty() ? 0 : indexOfRef(d, as.get(0)));
                }
                if (as != null) { for (Card a : as) { combat.addBlocker(a, b); } }
            }
            for (Map.Entry<Card, List<Card>> e : chosen.entrySet()) {
                for (Card a : e.getValue()) { combat.addBlocker(a, e.getKey()); }
            }
            return;
        }
        for (Card b : mine) {
            if (!CombatUtil.canBlock(b, combat)) { continue; }
            Decision d = blockDecision(b, attackers, combat);
            if (d.opts.size() > 1) {
                int i = ask(d);
                if (i > 0) { combat.addBlocker((Card) d.opts.get(i).ref, b); }
            }
        }
        if (CombatUtil.validateBlocks(combat, defender) != null) {
            for (Card b : new ArrayList<>(CardLists.filterControlledBy(combat.getAllBlockers(), defender))) {
                if (CombatUtil.validateBlocks(combat, defender) == null) { break; }
                combat.undoBlockingAssignment(b);
            }
            if (CombatUtil.validateBlocks(combat, defender) == null) { st.blockRepaired++; return; }
        }
        if (CombatUtil.validateBlocks(combat, defender) != null) {
            for (Card b : CardLists.filterControlledBy(combat.getAllBlockers(), defender)) { combat.undoBlockingAssignment(b); }
            super.declareBlockers(defender, combat);
            if (CombatUtil.validateBlocks(combat, defender) != null) {
                try {
                    for (Card b : new ArrayList<>(defender.getCreaturesInPlay())) {
                        if (combat.isBlocking(b) || !CombatUtil.mustBlockAnAttacker(b, combat, null)) { continue; }
                        for (Card a : combat.getAttackers()) { if (CombatUtil.canBlock(a, b, combat)) { combat.addBlocker(a, b); break; } }
                    }
                    for (Card b : new ArrayList<>(defender.getCreaturesInPlay())) {
                        if (combat.isBlocking(b) || !forge.game.staticability.StaticAbilityMustBlock.blocksEachCombatIfAble(b)) { continue; }
                        for (Card a : attackers) {
                            if (CombatUtil.canBlock(a, b, combat) && CombatUtil.getBlockCost(defender.getGame(), b, a) == null) { combat.addBlocker(a, b); break; }
                        }
                    }
                } catch (RuntimeException ex) { /* keep */ }
            }
            if (CombatUtil.validateBlocks(combat, defender) == null) { st.blockRepaired++; } else { st.invalidBlock++; }
        }
    }

    // ------------------------------------------------------------------ yes / no
    private Decision useDecision(String prompt, Card subj, SpellAbility sa) {
        Decision d = new Decision("USE").add("no").add("yes");
        bind(d, sa);
        d.prompt = prompt == null ? "" : prompt;
        if (subj != null) { d.subj = String.valueOf(subj.getId()); }
        return d;
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
        if (!mine("USE")) { return super.confirmAction(sa, mode, message, options, cardToShow, params); }
        if (!teach && libLoopStop(sa)) { return false; }
        Decision d = useDecision(message, sa == null ? null : sa.getHostCard(), sa);
        if (teach) { boolean r = super.confirmAction(sa, mode, message, options, cardToShow, params); tell(d, r ? 1 : 0); return r; }
        return ask(d) == 1;
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (!mine("USE") || wrapper.isMandatory()) { return super.confirmTrigger(wrapper); }
        Decision d = useDecision(String.valueOf(wrapper.getDescription()), wrapper.getHostCard(), wrapper);
        if (teach) { boolean r = super.confirmTrigger(wrapper); tell(d, r ? 1 : 0); return r; }
        return ask(d) == 1;
    }

    // ------------------------------------------------------------------ modes
    private Decision modeDecision(SpellAbility sa, List<AbilitySub> left, List<AbilitySub> got, int min, int num) {
        Decision d = new Decision("MODE");
        if (sa.getHostCard() != null) { d.subj = String.valueOf(sa.getHostCard().getId()); }
        bind(d, sa);
        picks(d, min, num, got);
        if (got.size() >= min) { d.add("done"); }
        for (AbilitySub m : left) {
            d.add("mode", null, null, String.valueOf(m.getDescription()), null, m);
            d.opts.get(d.opts.size() - 1).ak = ObsEncoder.abilityKey(m);
        }
        return d;
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        if (!mine("MODE") || possible == null || possible.isEmpty()) { return super.chooseModeForAbility(sa, possible, min, num, allowRepeat); }
        List<AbilitySub> left = new ArrayList<>(possible);
        if (teach) {
            List<AbilitySub> r = super.chooseModeForAbility(sa, possible, min, num, allowRepeat), got = new ArrayList<>();
            if (r != null) {
                for (AbilitySub m : r) {
                    Decision d = modeDecision(sa, left, got, min, num);
                    tell(d, indexOfRef(d, m));
                    got.add(m);
                    if (!allowRepeat) { left.remove(m); }
                }
            }
            if (got.size() < num && got.size() >= min && !left.isEmpty()) { tell(modeDecision(sa, left, got, min, num), 0); }
            return r;
        }
        List<AbilitySub> picked = new ArrayList<>();
        while (picked.size() < num && !left.isEmpty()) {
            final List<AbilitySub> cur = new ArrayList<>(picked);
            final boolean pastMin = picked.size() >= Math.max(1, min);
            left.removeIf(m -> (pastMin || m.hasParam("ModeCost")) && !modeAffordable(sa, cur, m));
            if (left.isEmpty()) { break; }
            Decision d = modeDecision(sa, left, picked, min, num);
            Decision.Opt o = d.opts.get(ask(d));
            if ("done".equals(o.k)) { break; }
            picked.add((AbilitySub) o.ref);
            if (!allowRepeat) { left.remove(o.ref); }
        }
        return picked;
    }

    // ------------------------------------------------------------------ choose cards / entities
    private <T extends GameObject> Decision pickDecision(String type, List<T> left, List<?> got, int min, int max, String prompt, SpellAbility sa) {
        Decision d = new Decision(type);
        d.prompt = prompt == null ? "" : prompt;
        if (sa != null && sa.getHostCard() != null) { d.subj = String.valueOf(sa.getHostCard().getId()); }
        bind(d, sa);
        picks(d, min, max, got);
        d.why = why;
        if (got.size() >= min) { d.add("done"); }
        for (T o : left) { d.add(o instanceof Player ? "player" : "obj", ref(o), nm(o), null, null, o); }
        return d;
    }

    private <T extends GameObject> List<T> pick(String type, Iterable<T> options, int min, int max, String prompt, SpellAbility sa) {
        List<T> left = new ArrayList<>(), picked = new ArrayList<>();
        for (T o : options) { left.add(o); }
        while (picked.size() < max && !left.isEmpty()) {
            Decision d = pickDecision(type, left, picked, min, max, prompt, sa);
            Decision.Opt o = d.opts.get(ask(d));
            if ("done".equals(o.k)) { break; }
            @SuppressWarnings("unchecked") T t = (T) o.ref;
            picked.add(t);
            left.remove(t);
        }
        return picked;
    }

    private <T extends GameObject> void tellPicks(String type, Iterable<T> options, Iterable<? extends GameObject> chosen, int min, int max, String prompt, SpellAbility sa) {
        List<T> left = new ArrayList<>();
        for (T o : options) { left.add(o); }
        List<GameObject> got = new ArrayList<>();
        if (chosen != null) {
            for (GameObject c : chosen) {
                if (c == null) { continue; }
                Decision d = pickDecision(type, left, got, min, max, prompt, sa);
                tell(d, indexOfRef(d, c));
                left.remove(c);
                got.add(c);
            }
        }
        if (got.size() < max && got.size() >= min && !left.isEmpty()) {
            tell(pickDecision(type, left, got, min, max, prompt, sa), 0);
        }
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal, SpellAbility sa, String title,
                                                                boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        final FCollectionView<T> nc = OurAi.noCloneChain(optionList, sa);
        if (nc != null && nc.isEmpty() && isOptional) { return null; }
        if (nc != null && !nc.isEmpty()) { optionList = nc; }
        if (!mine("CHOOSE") || optionList == null || optionList.isEmpty() || optionList.size() > 60) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        why = "effect";
        if (teach) {
            T r = super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
            List<GameObject> c = new ArrayList<>();
            if (r != null) { c.add(r); }
            tellPicks("CHOOSE", optionList, c, isOptional ? 0 : 1, 1, title, sa);
            return r;
        }
        if (delayedReveal != null) { reveal(delayedReveal); }
        List<T> r = pick("CHOOSE", optionList, isOptional ? 0 : 1, 1, title, sa);
        return r.isEmpty() ? null : r.get(0);
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional,
                                                   Map<String, Object> params) {
        if (!mine("CHOOSE") || sourceList == null || sourceList.isEmpty() || sourceList.size() > 60) {
            if (sourceList != null && min == 1 && max == 1 && !isOptional && sourceList.size() >= 2 && sourceList.size() <= 12
                    && ChooseLook.isSacrificePrompt(title, sa)) {
                final Card picked = ChooseLook.pickLeastCostlyLoss(player, sourceList, true);
                if (picked != null) { return new CardCollection(picked); }
            }
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        int lo = isOptional ? 0 : Math.min(min, sourceList.size());
        why = "effect";
        if (teach) {
            CardCollectionView r = super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
            tellPicks("CHOOSE", sourceList, r, lo, max, title, sa);
            return r;
        }
        return new CardCollection(pick("CHOOSE", sourceList, lo, max, title, sa));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        if (!mine("CHOOSE")) {
            if (numDiscard == 1) {
                final Card picked = ChooseLook.pickLeastCostlyLoss(player, player.getCardsIn(ZoneType.Hand), false);
                if (picked != null) { return new CardCollection(picked); }
            }
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        CardCollectionView hand = player.getCardsIn(ZoneType.Hand);
        int n = Math.min(numDiscard, hand.size());
        why = "handsize";
        if (teach) {
            CardCollectionView r = super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
            tellPicks("CHOOSE", hand, r, n, n, "Discard to hand size", null);
            return r;
        }
        return new CardCollection(pick("CHOOSE", hand, n, n, "Discard to hand size", null));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        if (!mine("CHOOSE") || hand == null || cardsToReturn <= 0 || cardsToReturn >= hand.size()) {
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        why = "bottom";
        if (teach) {
            CardCollectionView r = super.tuckCardsViaMulligan(hand, cardsToReturn);
            tellPicks("CHOOSE", hand, r, cardsToReturn, cardsToReturn, "Put on the bottom of your library", null);
            return r;
        }
        return new CardCollection(pick("CHOOSE", hand, cardsToReturn, cardsToReturn, "Put on the bottom of your library", null));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                              DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        if (!mine("CHOOSE") || fetchList == null || fetchList.isEmpty() || fetchList.size() > 120) {
            return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
        }
        why = "zone";
        if (teach) {
            Card r = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
            List<GameObject> c = new ArrayList<>();
            if (r != null) { c.add(r); }
            tellPicks("CHOOSE", fetchList, c, isOptional ? 0 : 1, 1, selectPrompt, sa);
            return r;
        }
        if (delayedReveal != null) { reveal(delayedReveal); }
        List<Card> r = pick("CHOOSE", fetchList, isOptional ? 0 : 1, 1, selectPrompt, sa);
        return r.isEmpty() ? null : r.get(0);
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        if (!mine("CHOOSE") || validTargets == null || validTargets.isEmpty() || validTargets.size() > 60) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        int lo = Math.min(min, validTargets.size());
        why = "sacrifice";
        if (teach) {
            CardCollectionView r = super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
            tellPicks("CHOOSE", validTargets, r, lo, max, message, sa);
            return r;
        }
        return new CardCollection(pick("CHOOSE", validTargets, lo, max, message, sa));
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max, CardCollectionView visibleToChooser) {
        if (!mine("CHOOSE") || validCards == null || validCards.isEmpty() || validCards.size() > 60) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, visibleToChooser);
        }
        int lo = Math.min(min, validCards.size());
        why = "discard";
        if (teach) {
            CardCollection r = super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, visibleToChooser);
            tellPicks("CHOOSE", validCards, r, lo, max, "Discard", sa);
            return r;
        }
        return new CardCollection(pick("CHOOSE", validCards, lo, max, "Discard", sa));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (!mine("AMOUNT") || max - min > 20 || max <= min) { return super.chooseNumber(sa, title, min, max); }
        Decision d = new Decision("AMOUNT");
        bind(d, sa);
        d.prompt = title == null ? "" : title;
        if (sa != null && sa.getHostCard() != null) { d.subj = String.valueOf(sa.getHostCard().getId()); }
        for (int v = min; v <= max; v++) { d.add("int", null, null, null, v, null); }
        if (teach) {
            int r = super.chooseNumber(sa, title, min, max);
            tell(d, r - min);
            return r;
        }
        return min + ask(d);
    }
}
