// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import forge.ai.AiCostDecision;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardUtil;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostPayment;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPayMana;
import java.util.*;

/**
 * What the Auto button taps for a player. Forge's own payer keeps sources that cost mana (Signets, filter lands) for last,
 * so a Signet stayed untapped with nothing left to pay for it, and it hardly looks at the player's hand.
 *
 * This one goes over the ways to pay and keeps the one that leaves the best sources untapped: those that still cast the most
 * from the player's hand, then the most mana, then the colors the hand asks for, with a Signet spent before a plain land.
 * Costs and sources it cannot count exactly (Phyrexian or snow mana, converge, "whenever you tap a land for mana") have no
 * plan here and stay with Forge.
 */
final class AutoPay {
    private AutoPay() { }

    /** One way to use a mana ability: what each mana it makes can be, as a mask of colors, and the mana it costs. */
    record Use(SpellAbility ability, byte[] makes, List<ManaCostShard> cost, boolean restricted, int price) {
        int net() { return makes.length - cost.size(); }
    }
    record Source(Card card, List<Use> uses, int price, String kind) {
        /** Every way to use it costs mana first. */
        boolean needsMana() { return uses.stream().noneMatch(use -> use.cost.isEmpty()); }
    }
    /** A mana to spend: from the pool (use -1) or made by one of the uses, once step `ready` of the filters has passed. */
    private record Unit(byte mask, int use, int index, int ready, boolean restricted) { }
    /** A mana to pay: for the spell (filter -1) or for the filter at that step. */
    private record Demand(ManaCostShard shard, int filter) { }
    /** Uses with a filter's always after what pays for it, and which unit pays each demand. */
    private record Payment(List<Use> uses, List<Integer> filters, List<Unit> units, List<Demand> demands, int[] paidBy) { }
    record Plan(Payment payment, Set<Source> used, int score) {
        Set<Card> cards() { var out = new LinkedHashSet<Card>(); for (Source source : used) out.add(source.card); return out; }
    }
    private interface Payable { boolean by(ManaCostShard shard, byte color); }

    private static final byte[] COLORS = { ManaAtom.WHITE, ManaAtom.BLUE, ManaAtom.BLACK, ManaAtom.RED, ManaAtom.GREEN, ManaAtom.COLORLESS };
    private static final int LIFE = 40, SACRIFICE = 300, CREATURE = 15, OTHER_ABILITY = 8;
    private static final long SEARCH_NANOS = 400_000_000L, RANK_NANOS = 300_000_000L;

    /** Pays what the input asks, or answers false, with nothing done, when there is no plan for it. */
    static boolean pay(InputPayMana input) {
        try {
            var locked = field("locked");
            if (locked.getBoolean(input)) return true;
            SpellAbility paidFor = (SpellAbility) field("saPaidFor").get(input);
            Player player = (Player) field("player").get(input);
            var cost = (ManaCostBeingPaid) field("manaCost").get(input);
            boolean effect = field("effect").getBoolean(input);
            Plan plan = plan(player, paidFor, cost);
            if (plan == null) return false;
            // As Forge's own Auto: the input takes no more clicks until the game thread has paid.
            locked.setBoolean(input, true);
            player.getGame().getAction().invoke(() -> {
                try {
                    player.runWithController(() -> {
                        run(plan.payment, player, paidFor, cost);
                        if (!cost.isPaid()) ComputerUtilMana.payManaCost(cost, paidFor, player, effect);
                    }, new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
                } finally { input.showMessage(); }
            });
            return true;
        } catch (ReflectiveOperationException changed) { return false; }
    }
    /** The cards Auto would use for what the input still asks, by id; null when there is no plan and Forge pays. */
    static List<Integer> taps(InputPayMana input) {
        try {
            Plan plan = plan((Player) field("player").get(input), (SpellAbility) field("saPaidFor").get(input), (ManaCostBeingPaid) field("manaCost").get(input));
            return plan == null ? null : plan.cards().stream().map(Card::getId).toList();
        } catch (ReflectiveOperationException changed) { return null; }
    }
    private static java.lang.reflect.Field field(String name) throws ReflectiveOperationException {
        var field = InputPayMana.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    // ---- Paying ----

    private static void run(Payment payment, Player player, SpellAbility paidFor, ManaCostBeingPaid cost) {
        var made = new HashSet<Integer>();
        settle(payment, -1, player, paidFor, cost);
        for (int step = 0; step < payment.filters.size(); step++) {
            for (int d = 0; d < payment.demands.size(); d++) {
                int feeder = payment.units.get(payment.paidBy[d]).use;
                if (payment.demands.get(d).filter == step && feeder >= 0 && made.add(feeder) && !make(payment, feeder, player, paidFor, cost)) return;
            }
            int filter = payment.filters.get(step);
            if (made.add(filter) && !make(payment, filter, player, paidFor, cost)) return;
        }
        for (int use = 0; use < payment.uses.size(); use++) if (made.add(use) && !make(payment, use, player, paidFor, cost)) return;
    }
    /** Uses the ability for the colors the plan gives it; what it makes for the spell is spent at once, so only a filter's own cost floats. */
    private static boolean make(Payment payment, int index, Player player, SpellAbility paidFor, ManaCostBeingPaid cost) {
        Use use = payment.uses.get(index);
        var express = new StringJoiner(" ");
        for (int d = 0; d < use.makes.length; d++) express.add(MagicColor.toShortString(color(payment, index, d, player)));
        var part = use.ability.getManaPart();
        use.ability.setActivatingPlayer(player);
        if (part.isAnyMana()) part.setExpressChoice(express.toString().substring(0, 1));
        else if (part.isComboMana() || use.ability.getApi() == ApiType.ManaReflected) part.setExpressChoice(express.toString());
        if (!new CostPayment(use.ability.getPayCosts(), use.ability).payComputerCosts(new AiCostDecision(player, use.ability, false, true))) {
            part.clearExpressChoice();
            return false;
        }
        player.getGame().getStack().addAndUnfreeze(use.ability);
        if (settle(payment, index, player, paidFor, cost)) paidFor.getPayingManaAbilities().add(use.ability);
        return true;
    }
    private static boolean settle(Payment payment, int use, Player player, SpellAbility paidFor, ManaCostBeingPaid cost) {
        boolean any = false;
        for (int d = 0; d < payment.demands.size(); d++) {
            Unit unit = payment.units.get(payment.paidBy[d]);
            if (payment.demands.get(d).filter < 0 && unit.use == use)
                any |= player.getManaPool().tryPayCostWithColor(color(payment, d, player), paidFor, cost, paidFor.getPayingMana());
        }
        return any;
    }
    private static byte color(Payment payment, int use, int index, Player player) {
        for (int d = 0; d < payment.demands.size(); d++) {
            Unit unit = payment.units.get(payment.paidBy[d]);
            if (unit.use == use && unit.index == index) return color(payment, d, player);
        }
        return first(payment.uses.get(use).makes[index]);
    }
    private static byte color(Payment payment, int demand, Player player) {
        Demand paid = payment.demands.get(demand);
        byte mask = payment.units.get(payment.paidBy[demand]).mask;
        for (byte color : COLORS) if ((mask & color) != 0 && (paid.filter < 0 ? player.getManaPool().canPayForShardWithColor(paid.shard, color) : paid.shard.canBePaidWithManaOfColor(color))) return color;
        return first(mask);
    }
    private static byte first(byte mask) {
        for (byte color : COLORS) if ((mask & color) != 0) return color;
        return ManaAtom.COLORLESS;
    }

    // ---- Choosing ----

    static Plan plan(Player player, SpellAbility paidFor, ManaCostBeingPaid cost) {
        Card host = paidFor.getHostCard();
        if (cost == null || cost.isPaid() || host == null || host.hasConverge() || paidFor.tracksManaSpent() || paidFor.hasParam("AIManaPref")
            || host.hasSVar("AIManaPref") || host.hasSVar("ManaNeededToAvoidNegativeEffect")) return null;
        var need = shards(cost);
        if (need == null || manaChanges(player)) return null;
        var pool = new ArrayList<Unit>();
        for (Mana mana : player.getManaPool()) if (mana.meetsManaRestrictions(paidFor))
            pool.add(new Unit(mana.getColor() == 0 ? (byte) ManaAtom.COLORLESS : mana.getColor(), -1, pool.size(), -1, mana.isRestricted()));
        var sources = sources(player, paidFor);
        return new Search(player, need, pool, sources, wanted(player, host)).best();
    }

    /** The mana still to pay, one entry each; null when some of it is not plain mana. */
    private static List<ManaCostShard> shards(ManaCostBeingPaid cost) {
        var out = new ArrayList<ManaCostShard>();
        for (ManaCostShard shard : cost.getDistinctShards()) {
            if (!plain(shard)) return null;
            for (int i = cost.getUnpaidShards(shard); i > 0; i--) out.add(shard);
        }
        // The narrowest first, so matching settles quickly; generic takes what is left.
        out.sort(Comparator.comparing(shard -> shard == ManaCostShard.GENERIC));
        return out;
    }
    private static boolean plain(ManaCostShard shard) {
        return !shard.isPhyrexian() && !shard.isSnow() && !shard.isOr2Generic() && shard != ManaCostShard.X && shard != ManaCostShard.COLORED_X;
    }
    /** A permanent that adds to, or replaces, what this player's sources make: counting their mana would be wrong. */
    private static boolean manaChanges(Player player) {
        for (ZoneType zone : List.of(ZoneType.Battlefield, ZoneType.Command)) for (Card card : player.getGame().getCardsIn(zone)) {
            boolean mine = card.getController() == player;
            for (var trigger : card.getTriggers()) if (trigger.getMode() == TriggerType.TapsForMana) {
                if (!mine && "You".equals(trigger.getParam("Activator"))) continue;
                if (trigger.getParamOrDefault("ValidCard", "").contains("AttachedBy") && (card.getAttachedTo() == null || card.getAttachedTo().getController() != player)) continue;
                return true;
            }
            for (var replacement : card.getReplacementEffects()) if (replacement.getMode() == ReplacementType.ProduceMana
                && (mine || !"You".equals(replacement.getParam("ValidActivator")))) return true;
        }
        return false;
    }

    private static List<Source> sources(Player player, SpellAbility paidFor) {
        var out = new ArrayList<Source>();
        boolean tapsItself = paidFor.getPayCosts() != null && paidFor.getPayCosts().hasTapCost();
        for (Card card : player.getCardsIn(ZoneType.Battlefield)) {
            if (card.isTapped() || tapsItself && card == paidFor.getHostCard()) continue;
            var uses = new ArrayList<Use>();
            for (SpellAbility ability : card.getManaAbilities()) {
                ability.setActivatingPlayer(player);
                if (!ability.canPlay()) continue;
                for (Use use : uses(ability, player, paidFor)) if (use.price < SACRIFICE || !paidFor.isTargeting(card)) uses.add(use);
            }
            if (uses.isEmpty()) continue;
            int price = card.isCreature() ? CREATURE : 0;
            for (SpellAbility ability : card.getSpellAbilities()) if (!ability.isManaAbility() && ability.isActivatedAbility()) { price += OTHER_ABILITY; break; }
            var kind = new StringBuilder(card.getName()).append(price);
            for (Use use : uses) kind.append('|').append(Arrays.toString(use.makes)).append(use.cost).append(use.restricted).append(use.price);
            out.add(new Source(card, uses, price, kind.toString()));
        }
        return out;
    }

    /** The ways to use one mana ability; none when what it makes or costs cannot be counted exactly. */
    private static List<Use> uses(SpellAbility ability, Player player, SpellAbility paidFor) {
        var part = ability.getManaPart();
        var cost = ability.getPayCosts();
        if (part == null || part.isSpecialMana() || cost == null || !cost.hasTapCost() || ability.hasParam("Each") || ability.hasParam("Optional") || ability.usesTargeting()) return List.of();
        if (!part.meetsManaRestrictions(paidFor)) return List.of();
        int price = 0;
        var own = new ArrayList<ManaCostShard>();
        for (var paid : cost.getCostParts()) {
            if (paid instanceof CostTap) continue;
            if (paid instanceof CostPartMana mana) {
                var shards = shards(new ManaCostBeingPaid(mana.getMana()));
                if (shards == null) return List.of();
                own.addAll(shards);
            } else if (paid instanceof CostPayLife life) {
                Integer amount = life.convertAmount();
                if (amount == null || player.getLife() <= amount) return List.of();
                price += LIFE * amount;
            } else if (paid instanceof CostSacrifice sacrifice && sacrifice.payCostFromSource()) price += SACRIFICE;
            else return List.of();
        }
        var then = ability.getSubAbility();
        if (then != null) {
            if (then.getSubAbility() != null || then.getApi() != ApiType.DealDamage && then.getApi() != ApiType.LoseLife) return List.of();
            price += LIFE;
        }
        for (var trigger : ability.getHostCard().getTriggers()) if (trigger.getMode() == TriggerType.Taps) { price += LIFE; break; }
        int amount = ability.amountOfManaGenerated(false);
        if (amount < 1 || amount > 20) return List.of();
        boolean restricted = !part.getManaRestrictions().isEmpty();
        Card card = ability.getHostCard();
        if (ability.getApi() == ApiType.ManaReflected) {
            byte mask = 0;
            for (String color : CardUtil.getReflectableManaColors(ability)) mask |= ManaAtom.fromName(color);
            // Its choice of color cannot name colorless next to colors.
            if ((mask & ~ManaAtom.COLORLESS) != 0) mask &= ~ManaAtom.COLORLESS;
            return amount == 1 ? use(ability, new byte[] { mask }, own, restricted, price, paidFor, card) : List.of();
        }
        if (part.isAnyMana() || part.isComboMana()) {
            if (part.isComboMana() && amount > 1 && part.getOrigProduced().contains("Different")) return List.of();
            byte mask = 0;
            if (part.isAnyMana()) mask = (byte) (ManaAtom.WHITE | ManaAtom.BLUE | ManaAtom.BLACK | ManaAtom.RED | ManaAtom.GREEN);
            else for (String color : part.getComboColors(ability).trim().split("\\s+")) {
                byte one = color.isEmpty() ? 0 : ManaAtom.fromName(color);
                if (one == ManaAtom.COLORLESS && mask != 0) continue;
                mask |= one;
            }
            if (part.isComboMana() || amount == 1) {
                var makes = new byte[amount];
                Arrays.fill(makes, mask);
                return use(ability, makes, own, restricted, price, paidFor, card);
            }
            // "Three mana of any one color": one way for each color.
            var out = new ArrayList<Use>();
            for (byte color : COLORS) if ((mask & color) != 0) {
                var makes = new byte[amount];
                Arrays.fill(makes, color);
                out.addAll(use(ability, makes, own, restricted, price, paidFor, card));
            }
            return out;
        }
        var each = part.mana(ability).trim().split("\\s+");
        var makes = new byte[each.length * amount];
        for (int i = 0; i < makes.length; i++) {
            String color = each[i % each.length];
            if (color.length() != 1 || "WUBRGC".indexOf(color.charAt(0)) < 0) return List.of();
            makes[i] = ManaAtom.fromName(color);
        }
        return use(ability, makes, own, restricted, price, paidFor, card);
    }
    private static List<Use> use(SpellAbility ability, byte[] makes, List<ManaCostShard> cost, boolean restricted, int price, SpellAbility paidFor, Card card) {
        for (int i = 0; i < makes.length; i++) {
            for (byte color : COLORS) if ((makes[i] & color) != 0 && !paidFor.allowsPayingWithShard(card, color)) makes[i] &= ~color;
            if (makes[i] == 0) return List.of();
        }
        return List.of(new Use(ability, makes, cost, restricted, price));
    }

    /** What the player could still cast this turn: costs of the cards in hand and of their commander, the dearest first. */
    private static List<List<ManaCostShard>> wanted(Player player, Card casting) {
        var phases = player.getGame().getPhaseHandler();
        boolean main = phases.getPlayerTurn() == player && (phases.is(PhaseType.MAIN1) || phases.is(PhaseType.MAIN2));
        var out = new ArrayList<List<ManaCostShard>>();
        for (ZoneType zone : List.of(ZoneType.Hand, ZoneType.Command)) for (Card card : player.getCardsIn(zone)) {
            if (card == casting || card.isLand() || zone == ZoneType.Command && !card.isCommander()) continue;
            if (!main && !card.isInstant() && !card.hasKeyword(Keyword.FLASH)) continue;
            ManaCost printed = card.getManaCost();
            if (printed == null || printed.isNoCost()) continue;
            var cost = new ManaCostBeingPaid(printed);
            if (zone == ZoneType.Command) cost.increaseGenericMana(2 * player.getCommanderCast(card));
            var need = new ArrayList<ManaCostShard>();
            for (ManaCostShard shard : cost.getDistinctShards()) if (plain(shard)) for (int i = cost.getUnpaidShards(shard); i > 0; i--) need.add(shard);
            need.sort(Comparator.comparing(shard -> shard == ManaCostShard.GENERIC));
            if (!need.isEmpty()) out.add(need);
        }
        out.sort(Comparator.comparingInt((List<ManaCostShard> need) -> need.size()).reversed());
        return out;
    }

    private static final class Search {
        private final Player player;
        private final List<ManaCostShard> need;
        private final List<Unit> pool;
        private final List<Source> sources;
        private final List<List<ManaCostShard>> wanted;
        private final int[] pips = new int[COLORS.length];
        private final int[] reach;
        private final List<Plan> found = new ArrayList<>();
        private final Map<String, Boolean> castable = new HashMap<>();
        private long deadline;

        Search(Player player, List<ManaCostShard> need, List<Unit> pool, List<Source> sources, List<List<ManaCostShard>> wanted) {
            this.player = player; this.need = need; this.pool = pool; this.wanted = wanted;
            for (var cost : wanted) for (ManaCostShard shard : cost) if (shard != ManaCostShard.GENERIC)
                for (int c = 0; c < COLORS.length; c++) if (shard.canBePaidWithManaOfColor(COLORS[c])) pips[c]++;
            // Sources to spend first come first, so a search cut short has already seen the good payments. Equal ones stay together.
            this.sources = new ArrayList<>(sources);
            this.sources.sort(Comparator.comparingInt((Source source) -> source.price + source.uses.stream().mapToInt(Use::price).min().orElse(0) + (source.needsMana() ? 0 : 5) + colors(source))
                .thenComparing(Source::kind));
            reach = new int[this.sources.size() + 1];
            for (int i = this.sources.size() - 1; i >= 0; i--) reach[i] = reach[i + 1] + Math.max(0, this.sources.get(i).uses.stream().mapToInt(Use::net).max().orElse(0));
        }
        private int colors(Source source) {
            int mask = 0, out = 0;
            for (Use use : source.uses) for (byte makes : use.makes) mask |= makes;
            for (int c = 0; c < COLORS.length; c++) if ((mask & COLORS[c]) != 0) out += 1 + Math.min(3, pips[c]);
            return out;
        }

        Plan best() {
            deadline = System.nanoTime() + SEARCH_NANOS;
            walk(0, pool.size() - need.size(), new int[sources.size()]);
            // The hand is the slow part to weigh: the plans that look best without it are weighed first, within a time limit.
            found.sort(Comparator.comparingInt(Plan::score).reversed());
            deadline = System.nanoTime() + RANK_NANOS;
            Plan best = null;
            for (Plan plan : found) {
                if (best != null && System.nanoTime() > deadline) break;
                int score = plan.score + hand(left(plan.used));
                if (best == null || score > best.score) best = new Plan(plan.payment, plan.used, score);
            }
            return best;
        }

        /** `choice` holds, for each source, 0 for untapped or the number of the use picked; `spare` the mana made beyond the cost. */
        private void walk(int at, int spare, int[] choice) {
            if (spare >= 0) {
                var used = new LinkedHashSet<Source>();
                var uses = new ArrayList<Use>();
                for (int i = 0; i < at; i++) if (choice[i] > 0) { used.add(sources.get(i)); uses.add(sources.get(i).uses.get(choice[i] - 1)); }
                Payment payment = match(uses, pool, need, player.getManaPool()::canPayForShardWithColor);
                // More sources than a payment needs only make it worse.
                if (payment != null) { found.add(new Plan(payment, used, score(used, uses, spare))); return; }
            }
            if (at == sources.size() || spare + reach[at] < 0 || found.size() > 20000 || System.nanoTime() > deadline) return;
            Source source = sources.get(at);
            // Of several equal sources the first ones are used, each combination once.
            boolean same = at > 0 && sources.get(at - 1).kind.equals(source.kind);
            for (int use = same ? choice[at - 1] : source.uses.size(); use >= 1; use--) {
                choice[at] = use;
                walk(at + 1, spare + source.uses.get(use - 1).net(), choice);
            }
            choice[at] = 0;
            walk(at + 1, spare, choice);
        }

        private List<Source> left(Set<Source> used) {
            var out = new ArrayList<Source>();
            for (Source source : sources) if (!used.contains(source)) out.add(source);
            return out;
        }
        private int score(Set<Source> used, List<Use> uses, int spare) {
            var left = left(used);
            int score = 60 * mana(left) - 3 * spare;
            for (Source source : used) score -= source.price;
            for (Use use : uses) score -= use.price;
            for (Source source : left) if (source.needsMana()) score -= 30;
            int asked = 0;
            for (int c = 0; c < COLORS.length; c++) {
                int makers = 0;
                for (Source source : left) for (Use use : source.uses) if (makes(use, COLORS[c])) { makers++; break; }
                asked += 3 * Math.min(makers, pips[c]) + (makers > 0 ? 1 : 0);
            }
            return score + Math.min(asked, 29);
        }
        private static boolean makes(Use use, byte color) {
            for (byte makes : use.makes) if ((makes & color) != 0) return true;
            return false;
        }
        /** How much mana the sources make together. One that costs mana makes nothing with no other to start from. */
        private static int mana(List<Source> left) {
            int free = 0, filters = 0;
            for (Source source : left) {
                int best = 0;
                for (Use use : source.uses) if (use.price < SACRIFICE) best = Math.max(best, use.net());
                if (source.needsMana()) filters += best; else free += best;
            }
            return free == 0 ? 0 : free + filters;
        }

        /** What the untapped sources still cast: the most mana value in one card or two, then how many cards could be the next. */
        private int hand(List<Source> left) {
            int mana = mana(left), singles = 0, best = 0;
            var able = new ArrayList<List<ManaCostShard>>();
            for (var cost : wanted) if (cost.size() <= mana && casts(left, cost)) { able.add(cost); singles++; best = Math.max(best, cost.size()); }
            for (int i = 0; i < able.size(); i++) for (int j = i + 1; j < able.size(); j++) {
                int total = able.get(i).size() + able.get(j).size();
                if (total <= best || total > mana) continue;
                var both = new ArrayList<>(able.get(i));
                both.addAll(able.get(j));
                both.sort(Comparator.comparing(shard -> shard == ManaCostShard.GENERIC));
                if (casts(left, both)) best = total;
            }
            return 100 * best + 20 * singles;
        }
        private boolean casts(List<Source> left, List<ManaCostShard> cost) {
            var key = new StringBuilder(cost.toString());
            for (Source source : left) key.append('/').append(source.kind);
            return castable.computeIfAbsent(key.toString(), unused -> casts(left, 0, new ArrayList<>(), cost, new int[] { 400 }));
        }
        private boolean casts(List<Source> left, int at, List<Use> uses, List<ManaCostShard> cost, int[] tries) {
            if (at == left.size()) return tries[0]-- > 0 && match(uses, List.of(), cost, ManaCostShard::canBePaidWithManaOfColor) != null;
            Source source = left.get(at);
            for (Use use : source.uses) {
                if (tries[0] <= 0) return false;
                if (use.restricted || use.price >= SACRIFICE) continue;
                uses.add(use);
                if (casts(left, at + 1, uses, cost, tries)) return true;
                uses.remove(uses.size() - 1);
            }
            // Left out only where using it can hurt: a filter takes mana, and a source that makes some for free never does.
            return (source.needsMana() || source.uses.stream().allMatch(use -> use.restricted || use.price >= SACRIFICE)) && casts(left, at + 1, uses, cost, tries);
        }
    }

    // ---- Matching mana to costs ----

    /** Pays `need` and the cost of every filter among the uses, or null. A filter is paid by the pool, plain sources and filters before it. */
    private static Payment match(List<Use> uses, List<Unit> pool, List<ManaCostShard> need, Payable payable) {
        var filters = new ArrayList<Integer>();
        int made = pool.size(), asked = need.size();
        for (int i = 0; i < uses.size(); i++) {
            made += uses.get(i).makes.length; asked += uses.get(i).cost.size();
            if (!uses.get(i).cost.isEmpty()) filters.add(i);
        }
        if (made < asked) return null;
        // Signets, which any mana pays, may start a filter land or be started by one; past three filters only those two orders are tried.
        filters.sort(Comparator.comparing(i -> uses.get(i).cost.stream().anyMatch(shard -> shard != ManaCostShard.GENERIC)));
        if (filters.size() <= 3) return ordered(uses, pool, need, payable, filters, 0);
        Payment first = matched(uses, pool, need, payable, filters);
        if (first != null) return first;
        Collections.reverse(filters);
        return matched(uses, pool, need, payable, filters);
    }
    private static Payment ordered(List<Use> uses, List<Unit> pool, List<ManaCostShard> need, Payable payable, List<Integer> filters, int from) {
        if (from >= filters.size() - 1) return matched(uses, pool, need, payable, filters);
        for (int i = from; i < filters.size(); i++) {
            Collections.swap(filters, from, i);
            Payment payment = ordered(uses, pool, need, payable, filters, from + 1);
            if (payment != null) return payment;
            Collections.swap(filters, from, i);
        }
        return null;
    }
    private static Payment matched(List<Use> uses, List<Unit> pool, List<ManaCostShard> need, Payable payable, List<Integer> filters) {
        var units = new ArrayList<>(pool);
        var demands = new ArrayList<Demand>();
        for (int step = 0; step < filters.size(); step++) for (ManaCostShard shard : uses.get(filters.get(step)).cost) demands.add(new Demand(shard, step));
        for (ManaCostShard shard : need) demands.add(new Demand(shard, -1));
        for (int i = 0; i < uses.size(); i++) for (int k = 0; k < uses.get(i).makes.length; k++)
            units.add(new Unit(uses.get(i).makes[k], i, k, filters.indexOf(i), uses.get(i).restricted));
        var paidBy = new int[demands.size()];
        var pays = new int[units.size()];
        Arrays.fill(paidBy, -1);
        Arrays.fill(pays, -1);
        for (int d = 0; d < demands.size(); d++) if (!assign(d, demands, units, payable, paidBy, pays, new boolean[units.size()])) return null;
        return new Payment(List.copyOf(uses), List.copyOf(filters), units, demands, paidBy);
    }
    private static boolean assign(int d, List<Demand> demands, List<Unit> units, Payable payable, int[] paidBy, int[] pays, boolean[] seen) {
        Demand demand = demands.get(d);
        for (int u = 0; u < units.size(); u++) {
            Unit unit = units.get(u);
            if (seen[u] || demand.filter >= 0 && (unit.restricted || unit.ready >= demand.filter)) continue;
            boolean fits = false;
            for (byte color : COLORS) if ((unit.mask & color) != 0 && (demand.filter < 0 ? payable.by(demand.shard, color) : demand.shard.canBePaidWithManaOfColor(color))) { fits = true; break; }
            if (!fits) continue;
            seen[u] = true;
            if (pays[u] < 0 || assign(pays[u], demands, units, payable, paidBy, pays, seen)) { pays[u] = d; paidBy[d] = u; return true; }
        }
        return false;
    }
}
