// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.ai.ComputerUtilCard;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.util.*;

/**
 * The deck plan in a bot's small choices (docs/bot-deck-plan.md, layers B, C and E), for any bot agent: the agent answers
 * first and the plan corrects the answer where it has something to say. A seat without a plan gets every answer back unchanged.
 *
 * - Tutors fetch what the plan needs most: a combo's missing piece next to one already held, then the highest priority.
 * - A discard or sacrifice never gives up a card the plan needs (priority 4 or 5) while a card it does not need could go.
 * - The mulligan keeps a hand the plan's opening hand describes and sends back a first seven far outside its land range.
 * - The plan's holds remove plays before the agent chooses. A spell that only works against attackers waits for them, plan or not.
 * - The focus picks one opponent to take out first: attacks, damage to players and removal go to them.
 *
 * The rules themselves work on names and numbers (the static methods), so they are tested without a game.
 */
public final class PlanChoices {
    final DeckPlan plan;
    final int seat;
    private int mulligans;
    /** How many plays the holds took away, for the summary. */
    int held;

    /** The game its corrections are about, for the local table's bot-thinking panel (DevReveal); null in the bench and tests. */
    private final Game game;
    public PlanChoices(DeckPlan plan, int seat) { this(plan, seat, null); }
    public PlanChoices(DeckPlan plan, int seat, Game game) { this.plan = plan; this.seat = seat; this.game = game; }
    public boolean on() { return plan != null; }

    private void log(String what) {
        String line = "play_plan_choice seat " + seat + ": " + what;
        System.out.println(line);
        DevReveal.say(game, line);
    }

    // ------------------------------------------------------------------ the rules

    /** How much a tutor wants this card: its priority, and 10 more for a combo's missing piece when another piece is held. */
    static int fetchScore(DeckPlan plan, String name, Collection<String> held) {
        int score = plan.priority(name);
        if (plan.combos() == null || DeckPlan.named(name, new ArrayList<>(held))) return score;
        for (var combo : plan.combos()) {
            if (combo.cards() == null || !DeckPlan.named(name, combo.cards())) continue;
            for (var piece : combo.cards())
                if (!DeckPlan.front(piece).equals(DeckPlan.front(name)) && DeckPlan.named(piece, new ArrayList<>(held))) return score + 10;
        }
        return score;
    }

    /** The options a fetch of {@code count} cards takes: the agent's picks, each replaced by a better unpicked one while there is one. */
    static List<Integer> fetchPicks(DeckPlan plan, List<String> options, List<Integer> picked, Collection<String> held) {
        var score = new int[options.size()];
        for (int i = 0; i < score.length; i++) score[i] = fetchScore(plan, options.get(i), held);
        var out = new ArrayList<>(picked);
        while (true) {
            int worst = -1, best = -1;
            for (int k = 0; k < out.size(); k++) if (worst < 0 || score[out.get(k)] < score[out.get(worst)]) worst = k;
            for (int i = 0; i < score.length; i++) if (!out.contains(i) && score[i] > 0 && (best < 0 || score[i] > score[best])) best = i;
            if (worst < 0 || best < 0 || score[best] <= score[out.get(worst)]) return out;
            out.set(worst, best);
        }
    }

    /** What a card is worth keeping: its priority; a land not in the plan is worth 3 while the player has fewer than five lands. */
    static int keepWorth(DeckPlan plan, String name, boolean land, int landsInPlay) {
        int worth = plan.priority(name);
        return land && worth == 0 ? (landsInPlay < 5 ? 3 : 1) : worth;
    }

    /**
     * The options given up: the agent's picks, with each one the plan needs (4+) swapped for the least needed unpicked one, when
     * that one is worth at least 2 less. Rankle's "each player sacrifices a creature" had taken Ghalta (5) while Loot and Hulking
     * Raptor (3 each) stayed.
     */
    static List<Integer> protect(List<Integer> worth, List<Integer> picked) {
        var out = new ArrayList<>(picked);
        for (int k = 0; k < out.size(); k++) {
            int mine = worth.get(out.get(k));
            if (mine < 4) continue;
            int spare = -1;
            for (int i = 0; i < worth.size(); i++)
                if (!out.contains(i) && worth.get(i) <= mine - 2 && (spare < 0 || worth.get(i) < worth.get(spare))) spare = i;
            if (spare >= 0) out.set(k, spare);
        }
        return out;
    }

    /** The table as the holds see it: the game round, and the strength of my board, my best ally's, my team's and the opponents'. */
    record Board(int round, int mine, int ally, int team, int opponents) {}

    /**
     * A hold by name holds that card. A hold by role never holds a card the plan itself wants played: a priority-5 card, a
     * win condition or a card the curve names (Fae Dominion's "engine, early" had held back its commander Tegwyll, an engine too).
     */
    static boolean names(DeckPlan plan, DeckPlan.Avoid avoid, String name) {
        if (avoid.card() != null) return DeckPlan.named(name, List.of(avoid.card()));
        if (avoid.role() == null || !plan.hasRole(name, avoid.role())) return false;
        if (plan.priority(name) >= 5 || plan.hasRole(name, "win_condition")) return false;
        if (plan.curve() != null) for (var step : plan.curve()) if (DeckPlan.named(name, step.cards())) return false;
        return true;
    }

    /** The hold that removes this card's plays now, or null. */
    static DeckPlan.Avoid hold(DeckPlan plan, String name, Board board) {
        if (plan.avoid() == null) return null;
        for (var avoid : plan.avoid()) {
            if (!names(plan, avoid, name) || avoid.when() == null) continue;
            boolean now = switch (avoid.when()) {
                case "early" -> board.round() <= 3;
                case "ally_ahead" -> board.ally() > board.mine();
                case "team_ahead" -> board.team() > board.opponents();
                default -> false;
            };
            if (now) return avoid;
        }
        return null;
    }

    record Opponent(int life, int board) {}

    /** Which opponent the plan takes out first: an index into the opponents, or -1 when there is none. */
    static int focus(DeckPlan plan, List<Opponent> opponents) {
        String by = plan.focus() == null || plan.focus().opponent() == null ? "lowest_life" : plan.focus().opponent();
        Comparator<Opponent> order = switch (by) {
            case "weakest_board" -> Comparator.comparingInt(Opponent::board).thenComparingInt(Opponent::life);
            case "biggest_threat" -> Comparator.comparingInt((Opponent o) -> -o.board()).thenComparingInt(Opponent::life);
            default -> Comparator.comparingInt(Opponent::life).thenComparingInt(Opponent::board);
        };
        int best = -1;
        for (int i = 0; i < opponents.size(); i++) if (best < 0 || order.compare(opponents.get(i), opponents.get(best)) < 0) best = i;
        return best;
    }

    record HandCard(String name, int manaValue, boolean land) {}

    /** What the plan says of an opening hand: true keep, false mulligan, null nothing. firstSeven: no mulligan taken yet. */
    static Boolean keepVerdict(DeckPlan plan, List<HandCard> hand, boolean firstSeven) {
        var opening = plan.openingHand();
        if (opening == null || hand.isEmpty()) return null;
        int lands = 0;
        for (var c : hand) if (c.land()) lands++;
        if (lands == 0 || lands == hand.size()) return hand.size() >= 6 ? false : null;
        int min = opening.lands() == null ? 0 : opening.lands().min(), max = opening.lands() == null ? 99 : opening.lands().max();
        boolean keeper = false;
        for (var c : hand) keeper |= DeckPlan.named(c.name(), opening.keepers());
        boolean needs = true;
        if (opening.needs() != null) for (var need : opening.needs()) {
            int have = 0;
            for (var c : hand) if (plan.hasRole(c.name(), need.role())) have++;
            needs &= have >= need.atLeast();
        }
        if (lands >= min && lands <= max && needs && (keeper || makesCurve(plan, hand, lands))) return true;
        if (firstSeven && !keeper && (lands < min - 1 || lands > max + 1)) return false;
        return null;
    }

    /** True when the hand holds one of the curve's plays of the first three turns, with the lands to make it on time. */
    static boolean makesCurve(DeckPlan plan, List<HandCard> hand, int lands) {
        if (plan.curve() == null) return false;
        for (var step : plan.curve()) {
            if (step.turn() > 3 || lands < Math.min(step.manaValue(), step.turn())) continue;
            for (var c : hand) {
                if (c.land()) continue;
                boolean fits = step.cards() == null || step.cards().isEmpty() ? c.manaValue() == step.manaValue() : DeckPlan.named(c.name(), step.cards());
                if (fits) return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ the game

    private static List<String> names(Collection<Card> cards) {
        var out = new ArrayList<String>();
        for (var c : cards) out.add(c.getName());
        return out;
    }

    private static Collection<String> held(Player me) {
        var out = new HashSet<String>();
        for (var zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command))
            for (var c : me.getCardsIn(zone)) out.add(c.getName());
        return out;
    }

    /** The mulligan: the agent's answer, unless the plan says otherwise. */
    public boolean keep(Player me, int cardsToReturn, boolean agentKeeps) {
        if (plan == null) return agentKeeps;
        var hand = new ArrayList<HandCard>();
        for (var c : me.getCardsIn(ZoneType.Hand)) hand.add(new HandCard(c.getName(), c.getCMC(), c.isLand()));
        Boolean verdict = keepVerdict(plan, hand, cardsToReturn == 0 && mulligans == 0);
        boolean keep = verdict == null ? agentKeeps : verdict;
        if (keep != agentKeeps) log((keep ? "keeps" : "mulligans") + " the hand the agent would " + (agentKeeps ? "keep" : "send back") + ": " + names(me.getCardsIn(ZoneType.Hand)));
        if (!keep) mulligans++;
        return keep;
    }

    /** True when the options are the player's own cards and the effect brings the picked ones to the hand or battlefield. */
    static boolean fetching(Player me, Collection<Card> options, ZoneType destination, List<ZoneType> origin) {
        if (destination != ZoneType.Hand && destination != ZoneType.Battlefield
                && !(destination == ZoneType.Library && origin != null && origin.contains(ZoneType.Library))) return false;
        for (var c : options) if (c.getOwner() != me) return false;
        return true;
    }

    /** The destination an effect's chosen cards go to, read from its parameters, or null. */
    public static ZoneType destination(SpellAbility sa) {
        for (var s = sa; s != null; s = s.getSubAbility()) {
            if (s.getApi() != ApiType.ChangeZone && s.getApi() != ApiType.Dig && s.getApi() != ApiType.DigUntil) continue;
            String zone = s.hasParam("DestinationZone") ? s.getParam("DestinationZone") : s.getParam("Destination");
            if (zone == null) return s.getApi() == ApiType.Dig ? ZoneType.Hand : null;
            try { return ZoneType.smartValueOf(zone.split(",")[0].trim()); } catch (RuntimeException unknown) { return null; }
        }
        return null;
    }

    /** A tutor's pick: the agent's, or the card the plan needs more. */
    public Card fetch(Player me, List<Card> options, Card answer, ZoneType destination, List<ZoneType> origin) {
        if (plan == null || answer == null || options == null || options.size() < 2 || !fetching(me, options, destination, origin)) return answer;
        int at = options.indexOf(answer);
        if (at < 0) return answer;
        var picks = fetchPicks(plan, names(options), List.of(at), held(me));
        var pick = options.get(picks.get(0));
        if (pick != answer) log("fetches " + pick.getName() + " instead of " + answer.getName());
        return pick;
    }

    /** A tutor's picks of several cards: the agent's, each replaced by a card the plan needs more. */
    public List<Card> fetchAll(Player me, List<Card> options, List<Card> answer, ZoneType destination, List<ZoneType> origin) {
        if (plan == null || answer == null || answer.isEmpty() || options == null || options.size() <= answer.size() || !fetching(me, options, destination, origin)) return answer;
        var at = new ArrayList<Integer>();
        for (var c : answer) { int i = options.indexOf(c); if (i < 0) return answer; at.add(i); }
        var picks = fetchPicks(plan, names(options), at, held(me));
        if (picks.equals(at)) return answer;
        var out = new ArrayList<Card>();
        for (int i : picks) out.add(options.get(i));
        log("fetches " + names(out) + " instead of " + names(answer));
        return out;
    }

    /** What the player gives up (discard, sacrifice): the agent's picks, keeping the cards the plan needs. */
    public List<Card> giveUp(Player me, Collection<Card> options, Collection<Card> answer, String what) {
        if (plan == null || answer == null || answer.isEmpty() || options == null || options.size() <= answer.size()) return answer == null ? null : new ArrayList<>(answer);
        var all = new ArrayList<Card>();
        for (var c : options) if (c.getController() == me || c.getOwner() == me) all.add(c);
        var at = new ArrayList<Integer>();
        for (var c : answer) { int i = all.indexOf(c); if (i < 0) return new ArrayList<>(answer); at.add(i); }
        int lands = me.getLandsInPlay().size();
        var worth = new ArrayList<Integer>();
        for (var c : all) worth.add(keepWorth(plan, c.getName(), c.isLand(), lands));
        var picks = protect(worth, at);
        if (picks.equals(at)) return new ArrayList<>(answer);
        var out = new ArrayList<Card>();
        for (int i : picks) out.add(all.get(i));
        log(what + " " + names(out) + " instead of " + names(answer));
        return out;
    }

    /** Board strength: power and toughness of the creatures, 2 for every other nonland permanent. */
    static int strength(Player p) {
        int s = 0;
        for (var c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.isLand()) continue;
            s += c.isCreature() ? Math.max(0, c.getNetPower()) + Math.max(0, c.getNetToughness()) : 2;
        }
        return s;
    }

    Board board(Player me) {
        Game game = me.getGame();
        int players = Math.max(1, game.getRegisteredPlayers().size());
        int round = (game.getPhaseHandler().getTurn() - 1) / players + 1;
        int mine = strength(me), ally = 0, team = mine, opponents = 0;
        for (var p : game.getPlayers()) {
            if (p == me) continue;
            int s = strength(p);
            if (p.sameTeam(me)) { ally = Math.max(ally, s); team += s; }
            else if (me.isOpponentOf(p)) opponents += s;
        }
        return new Board(round, mine, ally, team, opponents);
    }

    /** True when a hold of the plan takes this play away now. A land is never held. */
    public boolean holds(Player me, SpellAbility sa) {
        if (sa == null || sa.isLandAbility() || sa.getHostCard() == null) return false;
        if (sa.isSpell() && combatOnly(sa.getHostCard().getSVars().values()) && !attacked(me)) return true;
        if (plan == null) return false;
        if (beforeMain(me, sa)) return true;
        if (plan.avoid() == null || plan.avoid().isEmpty()) return false;
        String name = sa.getHostCard().getName();
        // Most cards match no hold: read the board only for those that do.
        boolean named = false;
        for (var avoid : plan.avoid()) named |= names(plan, avoid, name);
        return named && hold(plan, name, board(me)) != null;
    }

    /**
     * A spell that only does something while creatures attack its caster: one that counts the creatures attacking you
     * (Arachnogenesis) or prevents combat damage (Fog). Every bot, with a plan or not, holds it until creatures attack it:
     * A bot had cast Arachnogenesis before attackers were declared, for no spiders and no prevention that mattered.
     */
    static boolean combatOnly(Collection<String> svars) {
        for (String v : svars) {
            if (v == null) continue;
            if (v.contains("attackingYou") || v.contains("IsCombat$ True") && v.contains("Prevent$ True")) return true;
        }
        return false;
    }

    private static boolean attacked(Player me) {
        Combat combat = me.getGame().getCombat();
        return combat != null && !combat.getAttackersOf(me).isEmpty();
    }

    /**
     * An activated ability paid on my own turn before the first main phase, that leaves too little mana for a plan card
     * (priority 3 or more) the hand could cast in that main phase. Tramplesaurus Rex had tapped six of seven lands for Loot's
     * ability in its upkeep and had nothing left for Garruk's Packleader or Overwhelming Stampede.
     */
    static boolean spendsMainMana(int activation, int sources, List<Integer> planCosts) {
        if (activation <= 0) return false;
        for (int cost : planCosts) if (cost <= sources && activation + cost > sources) return true;
        return false;
    }

    private boolean beforeMain(Player me, SpellAbility sa) {
        var game = me.getGame();
        var ph = game.getPhaseHandler();
        if (ph.getPlayerTurn() != me || ph.getPhase() == null || !ph.getPhase().isBefore(forge.game.phase.PhaseType.MAIN1)) return false;
        if (sa.isSpell() || sa.isManaAbility() || sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost()) return false;
        int activation = sa.getPayCosts().getTotalMana().getCMC();
        int sources = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield))
            if (!c.isTapped() && !c.getManaAbilities().isEmpty()) sources++;
        var costs = new ArrayList<Integer>();
        for (Card c : me.getCardsIn(ZoneType.Hand))
            if (!c.isLand() && !c.isInstant() && !c.hasKeyword(forge.game.keyword.Keyword.FLASH) && plan.priority(c.getName()) >= 3) costs.add(c.getCMC());
        if (!spendsMainMana(activation, sources, costs)) return false;
        // Silent like the other holds: the legal plays are listed many times a priority.
        return true;
    }

    /** The opponent the plan takes out first, or null. */
    public Player focus(Player me) {
        if (plan == null) return null;
        var opponents = new ArrayList<Player>();
        var facts = new ArrayList<Opponent>();
        for (var p : me.getGame().getPlayers())
            if (me.isOpponentOf(p) && !p.hasLost()) { opponents.add(p); facts.add(new Opponent(p.getLife(), strength(p))); }
        int i = focus(plan, facts);
        return i < 0 ? null : opponents.get(i);
    }

    private static final Set<ApiType> HARM = EnumSet.of(ApiType.Destroy, ApiType.ChangeZone, ApiType.GainControl, ApiType.Tap,
        ApiType.Fight, ApiType.DealDamage, ApiType.Sacrifice, ApiType.LoseLife, ApiType.Discard, ApiType.Mill, ApiType.Poison);
    private static boolean harmful(SpellAbility sa) {
        for (var s = sa; s != null; s = s.getSubAbility()) if (s.getApi() != null && HARM.contains(s.getApi())) return true;
        return false;
    }

    private static int value(Card c) { return c.isCreature() ? ComputerUtilCard.evaluateCreature(c) : 80 + 30 * c.getCMC(); }

    /**
     * A choice among entities: among the opponents only, the focus; among the opponents' cards for a harmful effect, the focus's
     * best card when it is worth at least three quarters of the agent's pick, so removal clears the way to that opponent.
     */
    public <T extends GameEntity> T entity(Player me, Collection<T> options, T answer, SpellAbility sa) {
        if (plan == null || answer == null || options == null || options.size() < 2) return answer;
        Player focus = focus(me);
        if (focus == null) return answer;
        boolean players = true, theirs = true;
        for (var o : options) {
            players &= o instanceof Player p && me.isOpponentOf(p);
            theirs &= o instanceof Card c && me.isOpponentOf(c.getController());
        }
        T pick = answer;
        if (players && options.contains(focus)) {
            @SuppressWarnings("unchecked") T f = (T) focus;
            pick = f;
        } else if (theirs && sa != null && harmful(sa) && ((Card) answer).getController() != focus) {
            int floor = value((Card) answer) * 3 / 4, best = -1;
            for (var o : options) {
                var c = (Card) o;
                if (c.getController() == focus && value(c) >= floor && value(c) > best) { best = value(c); pick = o; }
            }
        }
        if (pick != answer) log("chooses " + pick + " instead of " + answer + " (focus " + focus.getName() + ")");
        return pick;
    }

    /** Damage and other harm aimed at an opponent goes to the focus instead, when it can and the focus has no more life. */
    public void retarget(Player me, SpellAbility sa) {
        if (plan == null || sa == null) return;
        Player focus = null;
        for (var s = sa; s != null; s = s.getSubAbility()) {
            if (s.getTargets() == null || s.getApi() == null || !HARM.contains(s.getApi()) || s.isDividedAsYouChoose()) continue;
            var aimed = new ArrayList<Player>();
            for (var p : s.getTargets().getTargetPlayers()) aimed.add(p);
            for (var p : aimed) {
                if (!me.isOpponentOf(p)) continue;
                if (focus == null) focus = focus(me);
                if (focus == null || p == focus || aimed.contains(focus) || focus.getLife() > p.getLife() || !s.canTarget(focus)) continue;
                s.getTargets().remove(p);
                s.getTargets().add(focus);
                log(s.getHostCard().getName() + " targets " + focus.getName() + " instead of " + p.getName());
                break;
            }
        }
    }

    /**
     * Attacks: an attacker sent at another opponent goes to the focus instead when the focus has no more untapped creatures
     * than that opponent, unless the attack on that opponent is already lethal. Nothing moves if the result would be illegal.
     */
    public void attack(Player me, Combat combat) {
        if (plan == null || combat == null) return;
        Player focus = focus(me);
        if (focus == null || !combat.getDefenders().contains(focus)) return;
        safeAttacks(me, focus, combat);
        if (combat.getAttackers().isEmpty()) return;
        int focusGuards = untappedCreatures(focus);
        var moved = new LinkedHashMap<Card, GameEntity>();
        for (var def : new ArrayList<>(combat.getDefenders())) {
            if (!(def instanceof Player p) || p == focus || !me.isOpponentOf(p)) continue;
            var attackers = new ArrayList<>(combat.getAttackersOf(p));
            int power = 0;
            for (var a : attackers) power += Math.max(0, a.getNetCombatDamage());
            if (attackers.isEmpty() || power >= p.getLife() || focusGuards > untappedCreatures(p)) continue;
            for (var a : attackers) {
                var band = combat.getBandOfAttacker(a);
                if (band != null && band.getAttackers().size() > 1) continue;
                if (!CombatUtil.canAttack(a, focus)) continue;
                combat.removeFromCombat(a);
                combat.addAttacker(a, focus);
                moved.put(a, p);
            }
        }
        if (moved.isEmpty()) return;
        if (!CombatUtil.validateAttackers(combat)) {
            for (var e : moved.entrySet()) { combat.removeFromCombat(e.getKey()); combat.addAttacker(e.getKey(), e.getValue()); }
            return;
        }
        log("attacks " + focus.getName() + " with " + names(moved.keySet()) + " instead of " + new LinkedHashSet<>(moved.values()));
    }

    /** True when no block the focus can make kills the attacker: its untapped creatures together deal less than its toughness. */
    static boolean safeAttack(int toughness, List<Integer> blockerPower, boolean deadlyBlocker) {
        int sum = 0;
        for (int p : blockerPower) sum += Math.max(0, p);
        return !deadlyBlocker && sum < toughness;
    }

    /** True when the player can leave no creature home: more than twice the power the opponents could swing back with. */
    static boolean noDefenseNeeded(int life, int opponentsPower) { return life > 2 * opponentsPower; }

    /**
     * The attacks the plan adds: a creature that stays home goes at the focus when no block can kill it, it is not a mana
     * creature, and the player needs no defense. Taking one opponent out first means hitting them whenever it costs nothing.
     */
    void safeAttacks(Player me, Player focus, Combat combat) {
        int opponentsPower = 0;
        for (var p : me.getGame().getPlayers())
            if (me.isOpponentOf(p)) for (var c : p.getCreaturesInPlay()) opponentsPower += Math.max(0, c.getNetCombatDamage());
        if (!noDefenseNeeded(me.getLife(), opponentsPower)) return;
        var guards = new ArrayList<Card>();
        for (var c : focus.getCreaturesInPlay()) if (c.isUntapped()) guards.add(c);
        var added = new ArrayList<Card>();
        for (var a : me.getCreaturesInPlay()) {
            if (combat.isAttacking(a) || a.getNetCombatDamage() <= 0 || !a.getManaAbilities().isEmpty() || !CombatUtil.canAttack(a, focus)) continue;
            var power = new ArrayList<Integer>();
            boolean deadly = false;
            for (var g : guards) {
                if (!CombatUtil.canBlock(a, g)) continue;
                power.add(g.getNetCombatDamage());
                deadly |= g.getNetCombatDamage() > 0 && g.hasKeyword(forge.game.keyword.Keyword.DEATHTOUCH);
            }
            if (!safeAttack(a.getNetToughness(), power, deadly)) continue;
            combat.addAttacker(a, focus);
            added.add(a);
        }
        if (added.isEmpty()) return;
        if (!CombatUtil.validateAttackers(combat)) { for (var a : added) combat.removeFromCombat(a); return; }
        log("adds safe attacks at " + focus.getName() + ": " + names(added));
    }

    private static int untappedCreatures(Player p) {
        int n = 0;
        for (var c : p.getCreaturesInPlay()) if (c.isUntapped()) n++;
        return n;
    }
}
