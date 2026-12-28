// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import forge.gui.interfaces.IGuiGame;
import forge.player.PlayerControllerHuman;
import forge.util.FSerializableFunction;
import java.lang.reflect.*;
import java.util.*;

/** Experimental, fail-closed GUI adapter. Unsupported interactive methods abort, never use AI/defaults. */
public final class HumanGui implements InvocationHandler {
    private final PlayerControllerHuman controller;
    private final DecisionChannel decisions;
    private final Runnable capture;
    private final Runnable captureLive;
    private final java.util.function.Consumer<Throwable> fail;
    private final java.util.function.Predicate<PhaseType> stopped;
    private final java.util.function.BooleanSupplier passing;
    /** A question this table cannot show yet, cancelled instead of stopping the game: the session records it. */
    volatile java.util.function.Consumer<Throwable> cancelled = error -> {};
    /** Auto-pass, as in MTG Arena: plain priority is passed while this player has nothing it can use. */
    volatile java.util.function.BooleanSupplier autoPassing = () -> false;
    /** True while the player's last priority steps only made mana, which Forge's Undo would take back. */
    volatile java.util.function.BooleanSupplier manaUndo = () -> true;
    /** True while a bot searches unseen (MatchSession.unseen): nothing Forge tells or asks this GUI then is real. */
    volatile java.util.function.BooleanSupplier unseen = () -> false;
    final java.util.concurrent.atomic.AtomicLong unseenCalls = new java.util.concurrent.atomic.AtomicLong();
    /** True when the priority now in front of this player is one they asked to stop at; asking uses a one-time stop up. */
    volatile java.util.function.BooleanSupplier holding = () -> false;
    /** True while the player is passing until a moment they set: their plain priority passes even with something to play. */
    volatile java.util.function.BooleanSupplier passingUntil = () -> false;
    /** The priority a stop of the player's kept, so redrawing it never passes it by. */
    private volatile Object heldInput;
    /** The priority the player chose to pass from the keyboard (a pass-until key) while it was in front of them. */
    private volatile Object passAt;
    private String ok = "OK", cancel = "Cancel";
    private boolean okEnabled, cancelEnabled;
    private volatile int prompts;
    private int raceRetries;
    // Forge replaces these with each selection it sends; a prompt reads them on the EDT.
    private volatile Set<CardView> selectables = Set.of();
    private volatile Set<Object> highlighted = Set.of();
    /**
     * The cards Forge found this player can really use at the current prompt: affordable spells, playable lands and usable
     * abilities while holding priority, mana sources while paying. Null until Forge has sent a selection.
     */
    private volatile Set<Integer> actionable;
    /** Of those, the spells only tapping creatures or artifacts would pay for: see onlyByTapping. */
    private volatile Set<Integer> byTapping = Set.of();
    public HumanGui(PlayerControllerHuman controller, DecisionChannel decisions, Runnable capture, Runnable captureLive, java.util.function.Consumer<Throwable> fail, java.util.function.Predicate<PhaseType> stopped, java.util.function.BooleanSupplier passing) {
        this.controller = controller; this.decisions = decisions; this.capture = capture; this.captureLive = captureLive; this.fail = fail; this.stopped = stopped; this.passing = passing;
    }
    /** Something shown to this player that needs no answer: a reveal, or another player's choice. The table shows it for a while. */
    public record Notice(int id, String text, List<String> cards) {}
    private final java.util.Deque<Notice> notices = new java.util.ArrayDeque<>();
    private int noticeIds;
    /** The site reads at most this many cards in one notice (lib/play/matches.ts) and refuses the whole view beyond it. */
    private static final int NOTICE_CARDS = 30;
    /** [HOLD 11-27] -Dplay.ponder.read: run before a notice or reveal is shown (waits for a reading hold the engine ran past). */
    volatile Runnable gate;
    private void gate() { Runnable g = gate; if (g != null && !unseen.getAsBoolean()) try { g.run(); } catch (RuntimeException ignored) { /* never stops a notice */ } }
    /** Whether the table itself shows this player the cards being revealed now, so they need no notice (see Explores). */
    volatile java.util.function.BooleanSupplier shownOnTable = () -> false;
    private void notice(String text, List<String> cards) {
        gate();
        if (cards.size() > NOTICE_CARDS) {
            text = text + " (the first " + NOTICE_CARDS + " of " + cards.size() + " cards)";
            cards = List.copyOf(cards.subList(0, NOTICE_CARDS));
        }
        synchronized (notices) {
            notices.addLast(new Notice(++noticeIds, text, cards));
            while (notices.size() > 8) notices.removeFirst();
        }
    }
    public List<Notice> notices() { synchronized (notices) { return new ArrayList<>(notices); } }
    /** News for every seat, such as a card the game had to skip. */
    public void announce(String text, List<String> cards) { notice(text, cards); }
    /** Test only: GUI calls that fail as if this table could not ask them. */
    volatile java.util.function.Predicate<String> failing = method -> false;
    /** Every card this player has been shown by a reveal, and where it was then, for the table's list of revealed cards. */
    public record Shown(String name, Integer ownerId, String from) {}
    public record Reveal(int id, int turn, String text, List<Shown> cards) {}
    private final java.util.Deque<Reveal> reveals = new java.util.ArrayDeque<>();
    private int revealIds;
    private void remember(String text, List<Shown> cards) {
        if (cards.isEmpty()) return;
        gate();      // [HOLD 11-27]
        int turn = controller.getGame().getPhaseHandler().getTurn();
        synchronized (reveals) {
            reveals.addLast(new Reveal(++revealIds, turn, text, cards));
            while (reveals.size() > 60) reveals.removeFirst();
        }
    }
    public List<Reveal> reveals() { synchronized (reveals) { return new ArrayList<>(reveals); } }
    /**
     * Forge shows another player's revealed hand with an OK or End Turn question. Here the hand reveal is news like any
     * other: the question is answered OK at once and the cards are announced. These are the cards Forge is revealing now.
     */
    private volatile List<CardView> revealing;
    /** Where a revealed card sits: its zone, and for a library whether it is the top card. */
    private String revealedFrom(CardView view) {
        ZoneType zone = view.getZone();
        if (zone == null) return null;
        if (zone == ZoneType.Library) {
            var card = controller.getGame().findById(view.getId());
            if (card != null && card.getOwner().getCardsIn(ZoneType.Library).indexOf(card) == 0) return "Top of library";
        }
        return zone.name();
    }
    public IGuiGame proxy() {
        return (IGuiGame) Proxy.newProxyInstance(IGuiGame.class.getClassLoader(), new Class<?>[]{IGuiGame.class}, this);
    }
    private List<String> ask(String prompt, List<DecisionChannel.Option> options, int min, int max) {
        capture.run();
        return decisions.ask(prompt, options, min, max);
    }
    /** A choice the viewer may see, drawn as a card when it has one. Anything else stays fail-closed. */
    private DecisionChannel.Option choice(int index, Object value, FSerializableFunction<Object, String> display) {
        var viewer = controller.getPlayer().getView();
        String id = String.valueOf(index), label, card = null;
        // Never serialize arbitrary Forge objects or their toString() into a prompt.
        if (value instanceof String || value instanceof Number || value instanceof Enum<?>) label = value.toString();
        else if (value instanceof forge.game.player.PlayerView p) label = p.getName();
        else if (value instanceof forge.game.card.CounterType counter) label = counter.getName();
        else if (value instanceof forge.game.card.CardView.CardStateView state) { label = state.getName(); card = label; }
        else if (value instanceof forge.item.PaperCard paper) { label = paper.getName(); card = label; }
        else if (value instanceof CardView view) {
            // A card this player may not read is offered without its name or picture.
            String name = hidden(view, viewer) ? null : readableName(view);
            if (name == null) label = hiddenLabel(view);
            else { label = name; card = label; }
        }
        else if (value instanceof forge.game.replacement.ReplacementEffectView effect) {
            label = effect.getDescription();
            var host = effect.getHostCard();
            if (host != null && host.canBeShownTo(viewer) && host.canFaceDownBeShownTo(viewer)) card = host.getName();
        }
        else if (value instanceof forge.game.cost.CostPart cost) label = cost.toString();
        // Kicker, buyback, entwine and other optional costs: Forge names the kind and the cost, such as "Kicker – {5}".
        else if (value instanceof forge.game.spellability.OptionalCostValue optional) label = optional.toString();
        else if (value instanceof forge.game.spellability.SpellAbilityView ability) {
            label = ability.toString();
            var host = ability.getHostCard();
            if (host != null && host.canBeShownTo(viewer) && host.canFaceDownBeShownTo(viewer)) card = host.getName();
        }
        // A spell or ability on the stack, as counterspells and redirects target it. A face-down spell keeps its name hidden.
        else if (value instanceof forge.game.spellability.StackItemView item) {
            var source = item.getSourceCard();
            boolean seen = source != null && source.canBeShownTo(viewer) && source.canFaceDownBeShownTo(viewer);
            String kind = item.isAbility() || item.isTrigger() ? "ability" : "spell";
            label = (seen ? source.getName() : "a face-down " + kind) + " (" + kind + " of " + item.getActivatingPlayer().getName() + ")";
            if (seen) card = source.getName();
            return new DecisionChannel.Option(id, display == null ? label : display.apply(value), card, seen ? item.getText() : null);
        }
        else throw new UnsupportedOperationException("Choice presentation: " + value.getClass().getSimpleName());
        return new DecisionChannel.Option(id, display == null ? label : display.apply(value), card, null);
    }
    private <T> List<T> pick(String prompt, int min, int max, List<T> choices, FSerializableFunction<Object, String> display) {
        List<DecisionChannel.Option> options = new ArrayList<>();
        for (int i = 0; i < choices.size(); i++) options.add(choice(i, choices.get(i), display));
        return ask(prompt, options, min, Math.min(max, choices.size())).stream().map(s -> choices.get(Integer.parseInt(s))).toList();
    }
    /**
     * Scry and surveil in one answer: every card in its new order, with "split" before the ones that leave the top.
     * Returns the top in order (first on top) and the rest in order.
     */
    private <T> List<List<T>> split(String prompt, List<T> cards, String away) {
        var options = new ArrayList<DecisionChannel.Option>();
        for (int i = 0; i < cards.size(); i++) options.add(choice(i, cards.get(i), null));
        options.add(new DecisionChannel.Option("split", away));
        var answer = ask(prompt, options, cards.size() + 1, cards.size() + 1);
        int at = answer.indexOf("split");
        var top = new ArrayList<T>(); var rest = new ArrayList<T>();
        for (int i = 0; i < answer.size(); i++) if (i != at) (i < at ? top : rest).add(cards.get(Integer.parseInt(answer.get(i))));
        return List.of(top, rest);
    }
    /** The top order already chosen with a surveil or scry, which Forge asks for again as a separate question. */
    private List<Object> arrangedTop;
    /** Scry and similar effects. Forge expects top cards first, the rest of the list untouched, bottom cards last. */
    private List<CardView> arrange(String title, Iterable<CardView> cards, Iterable<CardView> manipulable, boolean toTop, boolean toBottom) {
        var movable = new ArrayList<CardView>();
        manipulable.forEach(movable::add);
        List<CardView> top, bottom;
        if (toTop && toBottom) {
            var sides = split(title + ". Drag the cards into order; cards moved to the bottom go under your library.", movable, "Bottom of library");
            top = sides.get(0); bottom = sides.get(1);
        } else {
            bottom = toBottom ? movable : List.of();
            top = toBottom ? List.of() : movable;
            top = inOrder(top, "Order the top of your library, first choice on top");
            bottom = inOrder(bottom, "Order the bottom of your library, first choice highest");
        }
        var result = new ArrayList<>(top);
        for (CardView card : cards) if (!movable.contains(card)) result.add(card);
        result.addAll(bottom);
        return result;
    }
    /**
     * Every item in one answer, in its new order, followed by the "order" marker, whose label names the first place
     * (Forge's "Resolve first" for simultaneous abilities: the first one resolves first).
     */
    private <T> List<T> inOneAnswer(String title, String first, List<T> items) {
        var options = new ArrayList<DecisionChannel.Option>();
        for (int i = 0; i < items.size(); i++) options.add(choice(i, items.get(i), null));
        options.add(new DecisionChannel.Option("order", first == null || first.isBlank() ? "First" : first));
        var answer = ask(title + ". Drag them into order.", options, items.size() + 1, items.size() + 1);
        var result = new ArrayList<T>();
        for (String id : answer) if (!id.equals("order")) result.add(items.get(Integer.parseInt(id)));
        return result;
    }
    private List<CardView> inOrder(List<CardView> cards, String title) {
        var remaining = new ArrayList<>(cards);
        var ordered = new ArrayList<CardView>();
        while (remaining.size() > 1) {
            var picked = pick(title + " (" + (ordered.size() + 1) + " of " + cards.size() + ")", 1, 1, remaining, null).get(0);
            remaining.remove(picked); ordered.add(picked);
        }
        ordered.addAll(remaining);
        return ordered;
    }
    /** Forge's target input keeps its rules private and only refuses a bad player after the click, so it would offer every player for a creature-only spell. */
    private static boolean canTarget(forge.gamemodes.match.input.InputSelectTargets input, SpellAbility sa, forge.game.player.Player player) throws ReflectiveOperationException {
        if (sa.getTargets().contains(player)) return true;
        if (targetField("mustTargetFiltered").getBoolean(input) || !sa.canTarget(player)) return false;
        @SuppressWarnings("unchecked") var filter = (java.util.function.Predicate<forge.game.GameObject>) targetField("filter").get(input);
        return filter == null || filter.test(player);
    }
    private DecisionChannel.EntryTargets entryTargets(forge.gamemodes.match.input.InputSelectTargets input, SpellAbility ability) throws ReflectiveOperationException {
        var trigger = ability.getTrigger();
        if (trigger == null || (trigger.getMode() != TriggerType.ChangesZone && trigger.getMode() != TriggerType.ChangesZoneAll)
                || !"Battlefield".equals(trigger.getParam("Destination"))) return null;
        var host = trigger.getHostCard().getView();
        if (hidden(host, controller.getPlayer().getView())) return null;
        return new DecisionChannel.EntryTargets(host.getName(), trigger.toString(), "Card.Self".equals(trigger.getParam("ValidCard")),
                targetField("initialMin").getInt(input), targetField("initialMax").getInt(input), ability.getTargets().size());
    }
    /** The trigger behind a target question, so the table can show which ability asks: Forge puts it on the stack only once it is aimed. */
    private DecisionChannel.AskingTrigger askingTrigger(SpellAbility ability) {
        var root = ability.getRootAbility();
        var trigger = root.getTrigger();
        if (trigger == null) return null;
        var viewer = controller.getPlayer().getView();
        var host = trigger.getHostCard();
        // An emblem or a delayed trigger sits on an effect; the card that made it is the one the player knows.
        if (host.isImmutable() && host.getEffectSource() != null) host = host.getEffectSource();
        if (hidden(host.getView(), viewer)) return null;
        String text = trigger.replaceAbilityText(trigger.toString(true), root);
        if (text.isBlank()) text = ability.toString();
        String by = null;
        for (var key : List.of(forge.game.ability.AbilityKey.Card, forge.game.ability.AbilityKey.Attacker, forge.game.ability.AbilityKey.Source))
            if (by == null && root.getTriggeringObject(key) instanceof forge.game.card.Card card && card.getId() != host.getId() && !hidden(card.getView(), viewer)) by = card.getName();
        return new DecisionChannel.AskingTrigger(host.getId(), host.getName(), text, by);
    }
    private static Field targetField(String name) throws NoSuchFieldException {
        var field = forge.gamemodes.match.input.InputSelectTargets.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    private String seenName(CardView card) {
        var viewer = controller.getPlayer().getView();
        return card.canBeShownTo(viewer) && card.canFaceDownBeShownTo(viewer) ? card.getName() : "a face-down card";
    }
    private int amount(String prompt, List<Integer> legal, int lethal) {
        if (legal.isEmpty()) throw new UnsupportedOperationException("No legal amount: " + prompt);
        if (legal.size() == 1) return legal.get(0);
        var options = new ArrayList<DecisionChannel.Option>();
        for (int value : legal) options.add(new DecisionChannel.Option(String.valueOf(value), value == lethal ? value + " (lethal)" : String.valueOf(value)));
        return Integer.parseInt(ask(prompt, options, 1, 1).get(0));
    }
    /**
     * The whole split in one question: an option "split:<target>:<amount>" for every amount each target may take, the
     * blockers in order and the defender behind a trampler last. The answer names one amount per target; a split the rules
     * refuse is asked again. A blocker's lethal amount is hinted "lethal", and the defender "defender" while it gets damage
     * only once every blocker has lethal.
     */
    private Map<CardView, Integer> assignCombatDamage(CardView attacker, List<CardView> blockers, int damage, forge.game.GameEntityView defender, boolean overrideOrder) {
        var state = attacker.getCurrentState();
        boolean divide = state.hasDivideDamage(), toDefender = defender != null && (state.hasTrample() || (divide && overrideOrder));
        var targets = new ArrayList<CardView>(blockers);
        if (toDefender) targets.add(null);
        var result = new HashMap<CardView, Integer>();
        if (targets.size() <= 1 || damage <= 0) {
            if (targets.isEmpty()) result.put(null, damage);
            else for (int i = 0; i < targets.size(); i++) result.put(targets.get(i), i == targets.size() - 1 ? Math.max(0, damage) : 0);
            return result;
        }
        int[] lethal = new int[targets.size()];
        for (int i = 0; i < lethal.length; i++) {
            var target = targets.get(i);
            if (target == null) continue; // The defender is last and needs no lethal amount.
            int toKill = Math.max(0, target.getLethalDamage());
            lethal[i] = target.getCurrentState().isPlaneswalker() ? Integer.parseInt(target.getCurrentState().getLoyalty()) : state.hasDeathtouch() ? Math.min(toKill, 1) : toKill;
        }
        var options = new ArrayList<DecisionChannel.Option>();
        for (int i = 0; i < targets.size(); i++) {
            var target = targets.get(i);
            String name = target == null ? defenderName(defender) : seenName(target);
            String card = target == null ? (defender instanceof CardView walker ? seenName(walker) : null) : name.equals("a face-down card") ? null : name;
            for (int n = 0; n <= damage; n++) {
                String hint = target == null ? (divide && overrideOrder ? null : "defender") : n == lethal[i] ? "lethal" : null;
                options.add(new DecisionChannel.Option("split:" + i + ":" + n, name, card, hint, null, null));
            }
        }
        String source = seenName(attacker);
        String prompt = source + " assigns " + damage + " combat damage. Split it among " + (toDefender ? "its blockers; what is left after lethal damage goes to " + defenderName(defender) + "." : "its blockers.");
        while (true) {
            int[] amounts = new int[targets.size()];
            Arrays.fill(amounts, -1);
            for (String id : ask(prompt, options, targets.size(), targets.size())) {
                var parts = id.split(":");
                int index = Integer.parseInt(parts[1]);
                if (amounts[index] < 0) amounts[index] = Integer.parseInt(parts[2]);
                else amounts[index] = Integer.MIN_VALUE; // Two amounts for one target.
            }
            if (Arrays.stream(amounts).allMatch(n -> n >= 0) && AmountSplit.combatValid(lethal, amounts, damage, toDefender, overrideOrder, divide)) {
                for (int i = 0; i < targets.size(); i++) result.put(targets.get(i), amounts[i]);
                return result;
            }
            prompt = "That split isn't allowed. " + source + " assigns " + damage + " combat damage; a blocker needs lethal damage before " + (toDefender ? "the next one or " + defenderName(defender) : "the next one") + " gets any.";
        }
    }
    private String defenderName(forge.game.GameEntityView defender) {
        if (defender instanceof forge.game.player.PlayerView player) return player.getName();
        if (defender instanceof CardView card) return seenName(card);
        return "the defender";
    }
    private String targetName(Object target) {
        if (target instanceof forge.game.player.PlayerView player) return player.getName();
        if (target instanceof CardView card) return seenName(card);
        if (target instanceof forge.card.MagicColor.Color color) return color.toString();
        if (target instanceof Byte color) return forge.card.MagicColor.toLongString(color);
        throw new UnsupportedOperationException("Amount target: " + target.getClass().getSimpleName());
    }
    private Map<Object, Integer> assignGenericAmount(CardView source, Map<Object, Integer> targets, int total, boolean atLeastOne, String label) {
        var keys = new ArrayList<>(targets.keySet());
        int[] maximum = new int[keys.size()];
        for (int i = 0; i < maximum.length; i++) { Integer limit = targets.get(keys.get(i)); maximum[i] = limit == null ? total : limit; }
        var result = new HashMap<Object, Integer>();
        int remaining = total;
        for (int i = 0; i < maximum.length; i++) {
            int value = amount(seenName(source) + " has " + remaining + " " + label + " left to assign. How much goes to " + targetName(keys.get(i)) + "?", AmountSplit.generic(maximum, i, remaining, atLeastOne), -1);
            remaining -= value;
            result.put(keys.get(i), value);
        }
        return result;
    }
    /** Forge lists two piles as a header card for each, followed by that pile's cards; only a header answers. */
    private static boolean pileHeader(Object item) {
        return item instanceof CardView card && (card.getId() == Integer.MIN_VALUE || card.getId() == Integer.MIN_VALUE + 1);
    }
    /**
     * One question with one answer per pile, naming the cards this player may see and counting the face-down ones,
     * instead of a list where every card looks choosable and hidden cards show up blank.
     */
    private Object choosePile(String prompt, List<?> list) {
        var viewer = controller.getPlayer().getView();
        var headers = new ArrayList<Object>();
        var names = new ArrayList<List<String>>();
        var hidden = new ArrayList<Integer>();
        for (Object item : list) {
            if (pileHeader(item)) { headers.add(item); names.add(new ArrayList<>()); hidden.add(0); continue; }
            if (headers.isEmpty() || !(item instanceof CardView card)) continue;
            int last = headers.size() - 1;
            // A face-down card shown for the choice still has no name: it counts as face down.
            String name = card.getName();
            if (card.canBeShownTo(viewer) && card.canFaceDownBeShownTo(viewer) && name != null && !name.isBlank()) names.get(last).add(name);
            else hidden.set(last, hidden.get(last) + 1);
        }
        var options = new ArrayList<DecisionChannel.Option>();
        for (int i = 0; i < headers.size(); i++) {
            var parts = new ArrayList<String>(names.get(i));
            int faceDown = hidden.get(i);
            if (faceDown > 0) parts.add(faceDown + " face-down " + (faceDown == 1 ? "card" : "cards"));
            options.add(new DecisionChannel.Option(String.valueOf(i), "Pile " + (i + 1) + ": " + (parts.isEmpty() ? "no cards" : String.join(", ", parts))));
        }
        return headers.get(Integer.parseInt(ask(prompt, options, 1, 1).get(0)));
    }
    @Override public Object invoke(Object proxy, Method method, Object[] a) throws Throwable {
        if (unseen.getAsBoolean() && method.getDeclaringClass() != Object.class) {
            unseenCalls.incrementAndGet();
            Class<?> type = method.getReturnType();
            return !type.isPrimitive() || type == void.class ? null : type == boolean.class ? (Object) false : type == char.class ? (Object) '\0' : type == long.class ? (Object) 0L : type == float.class ? (Object) 0f : type == double.class ? (Object) 0d : type == byte.class ? (Object) (byte) 0 : type == short.class ? (Object) (short) 0 : (Object) 0;
        }
        try {
            if (failing.test(method.getName())) throw new UnsupportedOperationException("Human GUI: " + method.getName());
            return dispatch(proxy, method, a);
        }
        catch (Throwable error) { fail.accept(error); throw error; }
    }
    private void prompt(forge.gamemodes.match.input.Input input, String message) {
                int latest = prompts;
                // Forge may update buttons AFTER showPromptMessage; publish only after that EDT task finishes.
                Threads.current().ui(() -> {
                try {
                if (controller.getInputQueue().getInput() != input) return;
                // When this thread lags, Forge shows a new input twice: the older prompt would come up after the first tap, with the full cost.
                if (prompts != latest) return;
                List<CardView> revealed = revealing;
                if (input instanceof forge.gamemodes.match.input.InputConfirm && revealed != null && okEnabled) {
                    revealing = null;
                    announceRevealed(message, revealed);
                    controller.selectButtonOk(); return;
                }
                // Forge keeps a spell's targets marked while its cost is paid; there they are not choices.
                Set<Object> highlighted = input instanceof forge.gamemodes.match.input.InputPayMana ? Set.of() : this.highlighted;
                Set<CardView> selectables = this.selectables;
                // A free mulligan asks to return zero cards: nothing to decide, so nothing to ask.
                if (input instanceof forge.gamemodes.match.input.InputLondonMulligan london && okEnabled && london.getSelectedCards().isEmpty()) { controller.selectButtonOk(); return; }
                // A stop the player asked for keeps this priority even with auto-pass on.
                boolean priority = input instanceof forge.gamemodes.match.input.InputPassPriority;
                if (priority && input != heldInput && holding.getAsBoolean()) heldInput = input;
                boolean held = priority && input == heldInput;
                // Pass until my turn, or until the moment the player set: only plain priority is answered. Attacks, blocks,
                // targets and discards still ask.
                if (priority && !held && okEnabled && (passing.getAsBoolean() || passingUntil.getAsBoolean())) { autoPass(input); return; }
                // Forge offers every card in hand while holding priority; only the ones the player can really use are lit.
                Set<Integer> usable = priority || input instanceof forge.gamemodes.match.input.InputPayMana ? usable(input) : null;
                // Forge's Undo at priority steps back over anything; it is offered only to take back mana just made, and while
                // it is, auto-pass waits instead of passing that mana away.
                boolean undo = priority && cancelEnabled && cancel != null && cancel.startsWith("Undo");
                boolean manaToUndo = undo && manaUndo.getAsBoolean();
                if (priority && !held && okEnabled && usable != null && !manaToUndo && nothingToDo(usable) && autoPassing.getAsBoolean()) { autoPass(input); return; }
                var options = new ArrayList<DecisionChannel.Option>();
                var paying = input instanceof forge.gamemodes.match.input.InputPayMana mana ? mana : null;
                List<Integer> planned = paying == null ? null : AutoPay.taps(paying);
                // Forge turns Auto off for some costs that only a chain of Signets and filter lands pays.
                if (okEnabled || planned != null && "Auto".equals(ok)) options.add(new DecisionChannel.Option("ok", ok, null, null, null, null, planned != null || paying == null ? planned : autoTaps(paying)));
                if (cancelEnabled && (!undo || manaToUndo)) options.add(new DecisionChannel.Option("cancel", cancel));
                var players = new LinkedHashMap<String, forge.game.player.Player>();
                if (input instanceof forge.gamemodes.match.input.InputSelectEntitiesFromList<?> selection) {
                    for (var entity : selection.getValidChoices()) if (entity instanceof forge.game.player.Player player) {
                        String id = "player:" + player.getId(); players.put(id, player);
                        options.add(new DecisionChannel.Option(id, player.getName()));
                    }
                }
                // Attacks are aimed by selecting a defending player, then the attackers.
                if (input instanceof forge.gamemodes.match.input.InputAttack && controller.getGame().getCombat() != null) {
                    for (var defender : controller.getGame().getCombat().getDefenders()) if (defender instanceof forge.game.player.Player player) {
                        String id = "player:" + player.getId(); players.put(id, player);
                        options.add(new DecisionChannel.Option(id, player.getName(), null, "Attack this player"));
                    }
                }
                // Spells and abilities aimed at a player, alone or among cards.
                DecisionChannel.EntryTargets entryTargets = null;
                DecisionChannel.AskingTrigger trigger = null;
                if (input instanceof forge.gamemodes.match.input.InputSelectTargets targeting) {
                    var ability = (SpellAbility) targetField("sa").get(targeting);
                    entryTargets = entryTargets(targeting, ability);
                    trigger = askingTrigger(ability);
                    for (var player : controller.getGame().getPlayers()) if (canTarget(targeting, ability, player)) {
                        String id = "player:" + player.getId(); players.put(id, player);
                        options.add(new DecisionChannel.Option(id, player.getName(), null, "Target this player", highlighted.contains(player.getView()) ? Boolean.TRUE : null));
                    }
                }
                var cards = new LinkedHashMap<String, CardView>();
                var viewer = controller.getPlayer().getView();
                // Targets, blocks and attacked planeswalkers can belong to any seat.
                for (var owner : controller.getGame().getRegisteredPlayers()) {
                    for (var zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Library)) {
                        // Of a library only the top card can be played, when a card allows it (Augur of Autumn, Future Sight,
                        // Bolas's Citadel); Forge gives it no action otherwise, so nothing hidden is ever offered.
                        var inZone = zone == ZoneType.Library ? owner.getCardsIn(zone).stream().limit(1).toList() : owner.getCardsIn(zone);
                        for (var card : inZone) {
                            CardView cv = card.getView();
                            String action = input.getActivateAction(card);
                            // Forge's London input reads clicks on the hand directly and never lists them as selectable.
                            // OK turns on once enough cards are chosen; from then on only a chosen card can change.
                            if (input instanceof forge.gamemodes.match.input.InputLondonMulligan && zone == ZoneType.Hand && owner == controller.getPlayer() && (highlighted.contains(cv) || !okEnabled))
                                action = highlighted.contains(cv) ? "Keep in hand" : "Put on the bottom of your library";
                            // A land that can also be cycled or channeled (Ash Barrens, Otawara) asks which use is meant next, so the
                            // site must not show it played already (lib/play/optimistic.ts).
                            if (zone == ZoneType.Hand && "play land".equalsIgnoreCase(action) && card.getAllPossibleAbilities(controller.getPlayer(), true).stream().filter(a -> !a.isManaAbility()).count() > 1)
                                action = "Play land or use an ability";
                            // Thundermane Dragon casts only a creature with power 4 or more from the top. Forge offers any
                            // creature there and takes the spell back once it is on the stack, so a smaller one is not offered.
                            if (zone == ZoneType.Library && action != null && !castableFromTop(card, controller.getPlayer())) action = null;
                            boolean selectable = selectables.contains(cv);
                            if (!selectable && action == null) continue;
                            String id = "card:" + cv.getId();
                            if (hidden(cv, viewer)) {
                                // A face-down permanent can be a target, or an attacker to block (Forge's block question
                                // gives attackers an action, not a place among the selectables); it is offered without its
                                // name or picture.
                                if (selectable || action != null && zone == ZoneType.Battlefield) { cards.put(id, cv); options.add(new DecisionChannel.Option(id, hiddenLabel(cv), null, action, highlighted.contains(cv) ? Boolean.TRUE : null)); }
                                continue;
                            }
                            cards.put(id, cv);
                            String name = readableName(cv);
                            options.add(new DecisionChannel.Option(id, name == null ? hiddenLabel(cv) : name, name, action, highlighted.contains(cv) ? Boolean.TRUE : null, usable == null || selectable ? null : usable.contains(cv.getId())));
                        }
                    }
                }
                // Searches select from the library, which only Forge's selectable list reaches.
                for (CardView cv : selectables) {
                    String id = "card:" + cv.getId();
                    if (cards.containsKey(id)) continue;
                    cards.put(id, cv);
                    String name = hidden(cv, viewer) ? null : readableName(cv);
                    if (name == null) { options.add(new DecisionChannel.Option(id, hiddenLabel(cv), null, "Choose this card", highlighted.contains(cv) ? Boolean.TRUE : null)); continue; }
                    options.add(new DecisionChannel.Option(id, name, name, "Choose this card", highlighted.contains(cv) ? Boolean.TRUE : null));
                }
                // Mana already floating pays a cost one color at a time, as clicking the pool does in Forge.
                if (input instanceof forge.gamemodes.match.input.InputPayMana) {
                    var pool = controller.getPlayer().getManaPool();
                    for (byte type : forge.card.mana.ManaAtom.MANATYPES) if (pool.getAmountOfColor(type) > 0) {
                        String symbol = manaSymbol(type);
                        options.add(new DecisionChannel.Option("mana:" + symbol, "{" + symbol + "}", null, "Pay with mana from your pool"));
                    }
                }
                if (options.isEmpty()) throw new UnsupportedOperationException("Input has no supported actions: " + input.getClass().getSimpleName());
                raceRetries = 0;
                String action;
                capture.run();
                // The question belongs to this input: once Forge moves past it, it leaves the screen instead of catching the next click.
                try { action = decisions.ask(message, options, 1, 1, () -> controller.getInputQueue().getInput() == input && passAt != input, entryTargets, trigger).get(0); }
                catch (DecisionChannel.Withdrawn gone) { passFrom(input); captureLive.run(); return; }
                int before = prompts;
                if (action.equals("ok")) { if (paying == null || !AutoPay.pay(paying)) controller.selectButtonOk(); }
                else if (action.equals("cancel")) controller.selectButtonCancel();
                else if (action.startsWith("mana:") && input instanceof forge.gamemodes.match.input.InputPayMana) paying.useManaFromPool(forge.card.mana.ManaAtom.fromName(action.charAt(5)));
                else if (players.containsKey(action)) controller.selectPlayer(players.get(action).getView(), null);
                else controller.selectCard(cards.get(action), null, null);
                askAgainIfIgnored(input, message, before, 0);
                } catch (ConcurrentModificationException raced) {
                    // Reading what a card can do races the engine thread while a mana ability resolves: look again shortly.
                    if (raceRetries++ < 40) Threads.current().later(25, () -> prompt(input, message));
                    else fail.accept(raced);
                } catch (Throwable error) {
                    // A question the table cannot show yet is cancelled, as the player could have done, when Forge allows it;
                    // the game goes on and the session records why. Anything else still stops the game.
                    if (error instanceof UnsupportedOperationException && cancelEnabled && controller.getInputQueue().getInput() == input) {
                        cancelled.accept(error);
                        notice("The table cannot show this choice yet, so it was cancelled. The game goes on.", List.of());
                        controller.selectButtonCancel();
                        captureLive.run();
                    } else fail.accept(error);
                }
                });
    }
    /**
     * Whether some way to use the top card of the library passes the check Forge makes once it is on the stack (ValidAfterStack).
     * A land never goes there, so a limit on spells (Glarb's mana value 4 or more) does not stop it.
     */
    static boolean castableFromTop(forge.game.card.Card card, forge.game.player.Player player) {
        for (var ability : card.getAllPossibleAbilities(player, true)) if (!ability.isManaAbility() && (ability.isLandAbility() || ability.isLegalAfterStack())) return true;
        return false;
    }
    /**
     * What the player can use at this prompt, from Forge's scan. That scan pays costs the way Forge's AI does, which ignores
     * mana abilities that cost mana (Viridescent Bog's {1},{T}) or that are not plain mana abilities. When the player has
     * one of those untapped, a card also counts as usable if its mana value fits the mana the player could make, colors
     * aside (nor does the scan spend mana as though it were another color, see ConvertedMana): lighting a card too many beats passing a priority the player could have used. Each source counts what its
     * best ability makes less what that ability costs: Sol Ring 2, Skycloud Expanse ({1},{T}: {W}{U}) 1.
     */
    private Set<Integer> usable(forge.gamemodes.match.input.Input input) {
        Set<Integer> scanned = actionable;
        if (scanned == null || !(input instanceof forge.gamemodes.match.input.InputPassPriority)) return scanned;
        return withOverlooked(scanned);
    }
    /**
     * What this player could respond with to the spell just cast, by name, before anyone has priority. Called on the engine's
     * thread, where Forge runs the same scan at each priority. Cards only castable by tapping creatures do not count, as in auto-pass.
     */
    List<String> responses() {
        var ids = new HashSet<Integer>();
        for (var card : forge.ai.AvailableActions.collectActionable(controller.getPlayer(), RESPONSE_SCAN_MS)) ids.add(card.getId());
        var tapping = onlyByTapping(controller.getPlayer(), ids);
        ids.addAll(cheaperByTarget(controller.getPlayer(), ids));
        var usable = withOverlooked(ids);
        if (tapping.containsAll(usable)) return List.of();
        var names = new LinkedHashSet<String>();
        for (var zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Flashback, ZoneType.Command, ZoneType.Library))
            for (var card : controller.getPlayer().getCardsIn(zone)) if (usable.contains(card.getId()) && names.size() < 12) names.add(card.getName());
        return List.copyOf(names);
    }
    private static final long RESPONSE_SCAN_MS = 400;
    private Set<Integer> withOverlooked(Set<Integer> scanned) {
        var player = controller.getPlayer();
        var result = new HashSet<>(scanned);
        var cards = new ArrayList<forge.game.card.Card>();
        for (var zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Flashback)) for (var card : player.getCardsIn(zone)) cards.add(card);
        // The top of the library, which some cards let its owner play.
        player.getCardsIn(ZoneType.Library).stream().limit(1).forEach(cards::add);
        cards.removeIf(card -> result.contains(card.getId()));
        result.addAll(ConvertedMana.usable(player, cards));
        if (!overlookedMana(player)) return result;
        int mana = manaOf(player);
        for (var card : cards) {
            if (result.contains(card.getId())) continue;
            for (var ability : card.getAllPossibleAbilities(player, true)) {
                if (ability.isManaAbility()) continue;
                var cost = ability.getPayCosts();
                int needed = cost == null || !cost.hasManaCost() ? 0 : cost.getTotalMana().getCMC();
                if (needed <= mana) { result.add(card.getId()); break; }
            }
        }
        return result;
    }
    /**
     * The cards Forge's scan missed because their cost drops only for some targets: it prices everything before a target is
     * chosen, so with Strong Back on a creature Pip-Boy 3000 still looked like it cost {2} to equip there. Only targets that
     * such a reduction names are tried, each on a copy of the ability.
     */
    static Set<Integer> cheaperByTarget(forge.game.player.Player player, Set<Integer> scanned) {
        var shared = new ArrayList<forge.game.staticability.StaticAbility>();
        for (var zone : List.of(ZoneType.Battlefield, ZoneType.Command))
            for (var card : player.getGame().getCardsIn(zone)) shared.addAll(targetReductions(card));
        var result = new HashSet<Integer>();
        player.runWithController(() -> {
            for (var zone : List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Flashback))
                for (var card : player.getCardsIn(zone)) {
                    if (scanned.contains(card.getId())) continue;
                    var reductions = new LinkedHashSet<>(shared);
                    reductions.addAll(targetReductions(card));
                    if (!reductions.isEmpty() && payableForSomeTarget(card, player, reductions)) result.add(card.getId());
                }
        }, new forge.ai.PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
        return result;
    }
    private static List<forge.game.staticability.StaticAbility> targetReductions(forge.game.card.Card card) {
        var found = new ArrayList<forge.game.staticability.StaticAbility>();
        for (var ability : card.getStaticAbilities())
            if (ability.checkMode(forge.game.staticability.StaticAbilityMode.ReduceCost) && ability.hasParam("ValidTarget") && !ability.hasParam("UnlessValidTarget")) found.add(ability);
        return found;
    }
    private static boolean payableForSomeTarget(forge.game.card.Card card, forge.game.player.Player player, Set<forge.game.staticability.StaticAbility> reductions) {
        for (var ability : card.getAllPossibleAbilities(player, true)) {
            if (ability.isManaAbility() || !forge.ai.ComputerUtilAbility.isFullyTargetable(ability)) continue;
            var aimed = ability.copy(player);
            for (SpellAbility part = aimed; part != null; part = part.getSubAbility()) {
                if (!part.usesTargeting()) continue;
                part.resetTargets();
                for (var target : part.getTargetRestrictions().getAllCandidates(part)) {
                    var aim = part;
                    if (reductions.stream().noneMatch(r -> target.isValid(r.getParam("ValidTarget").split(","), r.getHostCard().getController(), r.getHostCard(), aim))) continue;
                    part.resetTargets();
                    part.getTargets().add(target);
                    if (forge.ai.ComputerUtilMana.canPayManaCost(aimed, player, 0, false)) return true;
                }
                part.resetTargets();
            }
        }
        return false;
    }
    /** An untapped source Forge's scan does not count: its mana ability costs mana, or is not a plain one. */
    private static boolean overlookedMana(forge.game.player.Player player) {
        for (var card : player.getCardsIn(ZoneType.Battlefield))
            for (var ability : card.getManaAbilities()) {
                if (!ability.canPlay()) continue;
                var api = ability.getApi();
                if (ability.getPayCosts().hasManaCost() || api != forge.game.ability.ApiType.Mana && api != forge.game.ability.ApiType.ManaReflected) return true;
            }
        return false;
    }
    /** The mana this player could make now, colors aside: the pool, and what each untapped source's best ability nets. */
    private static int manaOf(forge.game.player.Player player) {
        int mana = player.getManaPool().totalMana();
        for (var card : player.getCardsIn(ZoneType.Battlefield)) {
            int best = -1;
            for (var ability : card.getManaAbilities()) {
                if (!ability.canPlay()) continue;
                var cost = ability.getPayCosts();
                int made = ability.amountOfManaGenerated(true);
                // An ability whose output Forge cannot count up front, such as one reflecting another land's colors, counts as one.
                int net = made > 0 ? made - (cost.hasManaCost() ? cost.getTotalMana().getCMC() : 0) : 1;
                best = Math.max(best, Math.max(net, 0));
            }
            if (best > 0) mana += best;
        }
        return mana;
    }
    /**
     * Auto-pass passes when nothing usable is left, not counting a convoke or improvise spell the player's mana alone cannot
     * cast. Tapping creatures keeps Lethal Scheme castable after every land is tapped, so the table stopped at each priority
     * to offer it. It stays lit, and a stop the player set still offers it.
     */
    private boolean nothingToDo(Set<Integer> usable) { return byTapping.containsAll(usable); }
    /**
     * The spells among these that need creatures or artifacts tapped. Forge itself tells, paying with mana alone: a count of
     * the sources would take an Island short, or mana only Merfolk spells may use, for enough to cast Meeting of Minds.
     */
    static Set<Integer> onlyByTapping(forge.game.player.Player player, Set<Integer> usable) {
        var found = new ArrayList<forge.game.card.Card>();
        for (var zone : List.of(ZoneType.Hand, ZoneType.Flashback))
            for (var card : player.getCardsIn(zone))
                if (!card.isInPlay() && usable.contains(card.getId()) && (card.hasKeyword(forge.game.keyword.Keyword.CONVOKE) || card.hasKeyword(forge.game.keyword.Keyword.IMPROVISE))) found.add(card);
        if (found.isEmpty()) return Set.of();
        int more = overlookedMana(player) ? manaOf(player) : -1;
        var converting = ConvertedMana.statics(player);
        var result = new HashSet<Integer>();
        player.runWithController(() -> {
            for (var card : found) if (card.getCMC() > more && !payableByMana(card, player, converting)) result.add(card.getId());
        }, new forge.ai.PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()) {
            @Override public Map<forge.game.card.Card, forge.card.mana.ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, forge.card.mana.ManaCost cost,
                    forge.game.card.CardCollectionView untapped, boolean artifacts, boolean creatures, Integer most) { return Map.of(); }
        });
        return result;
    }
    private static boolean payableByMana(forge.game.card.Card card, forge.game.player.Player player, List<forge.game.staticability.StaticAbility> converting) {
        for (var ability : card.getAllPossibleAbilities(player, true)) {
            if (ability.isManaAbility()) continue;
            var cost = ability.getPayCosts();
            if (cost == null || !cost.hasManaCost() || forge.ai.ComputerUtilMana.canPayManaCost(ability, player, 0, false) || ConvertedMana.pays(ability, player, converting)) return true;
        }
        return false;
    }
    /** The player just set a moment to pass until: the plain priority already in front of them passes, held there or not. */
    void passNow() {
        var input = controller.getInputQueue().getInput();
        if (!(input instanceof forge.gamemodes.match.input.InputPassPriority)) return;
        // A priority the player is being asked about holds Forge's UI thread until answered: marking it withdraws that
        // question, which then passes; a priority nobody asks about yet passes from the task below.
        passAt = input;
        Threads.current().ui(() -> {
            try { passFrom(input); }
            catch (RuntimeException raced) { System.err.println("Pass now skipped: " + raced); }
        });
    }
    /** Passes this priority once, if the player asked to pass it and it is still in front of them. */
    private void passFrom(Object input) {
        if (passAt != input) return;
        passAt = null;
        if (controller.getInputQueue().getInput() == input && okEnabled) controller.selectButtonOk();
    }
    /** How long the table is shown a stack it has not seen before an automatic pass lets it resolve. */
    private static final int STACK_SHOW_MS = 900;
    /** The stack (its items' ids, top first) last shown before an automatic pass. */
    private volatile String stackShown = "";
    /** The priority waiting out that moment: drawn again meanwhile, it is not passed early. */
    private volatile Object showing;
    /**
     * Passes a priority for the player automatically. Something new on the stack, such as a trigger, is captured and shown
     * for a moment first: live captures are at most one per 200 ms, so an item that goes on and resolves between two of
     * them would otherwise never reach the table, which would only see what it did.
     */
    private void autoPass(Object input) {
        if (showing == input) return;
        var stack = new StringBuilder();
        for (var item : controller.getGame().getStack()) stack.append(item.getId()).append(',');
        String now = stack.toString();
        if (now.isEmpty() || now.equals(stackShown)) { controller.selectButtonOk(); return; }
        stackShown = now;
        showing = input;
        capture.run();
        Threads.current().later(STACK_SHOW_MS, () -> Threads.current().ui(() -> {
            showing = null;
            try { if (controller.getInputQueue().getInput() == input && okEnabled) controller.selectButtonOk(); }
            catch (RuntimeException raced) { System.err.println("Auto-pass after showing the stack skipped: " + raced); }
        }));
    }
    /** Auto-pass just turned on: a priority already in front of the player passes if there is nothing to do. */
    void autoPassNow() {
        Threads.current().ui(() -> {
            try {
                var input = controller.getInputQueue().getInput();
                if (!(input instanceof forge.gamemodes.match.input.InputPassPriority) || input == heldInput || !okEnabled || !autoPassing.getAsBoolean()) return;
                var usable = usable(input);
                if (usable != null && nothingToDo(usable) && controller.getInputQueue().getInput() == input) controller.selectButtonOk();
            } catch (RuntimeException raced) { System.err.println("Auto-pass check skipped: " + raced); }
        });
    }
    /** A card this player may not read: the face of a face-down permanent, or a card in a hidden zone. */
    private static boolean hidden(CardView cv, forge.game.player.PlayerView viewer) { return !cv.canBeShownTo(viewer) || !cv.canFaceDownBeShownTo(viewer); }
    /**
     * The name of a card the player may look at, or null when it has none to give. A face-down card's own name is
     * empty, so off the battlefield (Abstract Performance's pile in exile) it is read from the card's real face.
     * A face-down permanent stays unnamed: Forge lets a player look at anything it offers, an opponent's included.
     */
    private String readableName(CardView cv) {
        String name = cv.getName();
        if (cv.isFaceDown() && !cv.isInZone(EnumSet.of(ZoneType.Battlefield, ZoneType.Stack))) {
            var card = controller.getCard(cv);
            if (card != null) name = card.getState(forge.card.CardStateName.Original).getName();
        }
        return name == null || name.isBlank() ? null : name;
    }
    private static String hiddenLabel(CardView cv) { return cv.isFaceDown() ? "Face-down card" : "Hidden card"; }
    /**
     * A declined ability or a refused selection leaves Forge waiting silently on the same input: ask again.
     * Paying mana answers later, from the game thread, so the same question must not be asked while it works.
     * The look happens on the Swing thread: Forge unlocks a payment and shows its next prompt in one task there, and a
     * look from another thread between the two asked the old question again (two "Pay Mana {2}{R}" for one land).
     */
    private void askAgainIfIgnored(forge.gamemodes.match.input.Input input, String message, int before, int checks) {
        Threads.current().later(50, () -> Threads.current().ui(() -> {
            if (prompts != before || controller.getInputQueue().getInput() != input) return;
            if (checks < 2 || checks < 200 && paying(input)) askAgainIfIgnored(input, message, before, checks + 1);
            else prompt(input, message);
        }));
    }
    /** W, U, B, R, G or C for a pool mana type; colorless is its own type there, not color 0. */
    static String manaSymbol(byte type) {
        return type == forge.card.mana.ManaAtom.COLORLESS ? "C" : forge.card.MagicColor.toShortString(type);
    }
    private static boolean paying(forge.gamemodes.match.input.Input input) {
        if (!(input instanceof forge.gamemodes.match.input.InputPayMana)) return false;
        try {
            var locked = forge.gamemodes.match.input.InputPayMana.class.getDeclaredField("locked");
            locked.setAccessible(true);
            return locked.getBoolean(input);
        } catch (ReflectiveOperationException unreadable) { return false; }
    }
    /**
     * The cards Auto would use where AutoPay has no plan and Forge pays, from the planner Forge pays with; null when unknown.
     * Forge keeps a plan of its own from the start of the payment, which goes stale once the player taps a source by hand.
     * Called on the event thread, where Forge makes that plan too.
     */
    private List<Integer> autoTaps(forge.gamemodes.match.input.InputPayMana input) {
        try {
            var cost = new forge.game.mana.ManaCostBeingPaid((forge.game.mana.ManaCostBeingPaid)payField(input, "manaCost"));
            var ability = (forge.game.spellability.SpellAbility)payField(input, "saPaidFor");
            boolean effect = (boolean)payField(input, "effect");
            var player = controller.getPlayer();
            var taps = new LinkedHashSet<Integer>();
            player.runWithController(() -> {
                var sources = forge.ai.ComputerUtilMana.getManaSourcesToPayCost(cost, ability, player, effect);
                if (sources != null) for (var card : sources) taps.add(card.getId());
            }, new forge.ai.PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
            return taps.isEmpty() ? null : List.copyOf(taps);
        } catch (ReflectiveOperationException unreadable) { return null; }
    }
    private static Object payField(forge.gamemodes.match.input.InputPayMana input, String name) throws ReflectiveOperationException {
        var field = forge.gamemodes.match.input.InputPayMana.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(input);
    }
    private static final Set<String> LISTENED = Set.of("updateCards", "updateZones", "updateManaPool", "updateLives",
        "updatePhase", "updateTurn", "updateStack", "showRevealedCards", "hideRevealedCards", "awaitInput");
    private void announceRevealed(String message, List<CardView> revealed) {
        var viewer = controller.getPlayer().getView();
        var shown = new ArrayList<String>();
        var seen = new ArrayList<Shown>();
        for (CardView card : revealed) if (card.canBeShownTo(viewer) && card.canFaceDownBeShownTo(viewer)) {
            shown.add(card.getName());
            seen.add(new Shown(card.getName(), card.getOwner() == null ? null : card.getOwner().getId(), revealedFrom(card)));
        }
        notice(message, shown);
        remember(message, seen);
    }
    @SuppressWarnings("unchecked")
    private Object dispatch(Object proxy, Method m, Object[] a) throws Throwable {
        // Forge gives most notifications an empty default; the ones this table listens to are handled below.
        if (m.isDefault() && !LISTENED.contains(m.getName())) return InvocationHandler.invokeDefault(proxy, m, a);
        switch (m.getName()) {
            case "getGameView": return controller.getGame().getView();
            case "isUiSetToSkipPhase": return !stopped.test((PhaseType)a[1]);
            case "isNetGame": case "isGamePaused": return false;
            // The engine waits here for the prompts its player is answering.
            case "awaitInput": Threads.current().await((java.util.concurrent.CountDownLatch)a[0]); return null;
            case "isSelecting": return !selectables.isEmpty();
            case "updateButtons":
                ok = (String)a[1]; cancel = (String)a[2]; okEnabled = (boolean)a[3]; cancelEnabled = (boolean)a[4]; return null;
            case "setSelection": {
                var selection = (forge.gamemodes.match.Selection)a[0];
                selectables = Collections.unmodifiableSet(new LinkedHashSet<>(selection.cards()));
                highlighted = Set.copyOf(selection.chosen());
                var ids = new HashSet<Integer>();
                for (CardView card : selection.actionable()) ids.add(card.getId());
                // Asked here, where Forge just ran its own scan under an AI controller, and never in the middle of a payment.
                byTapping = controller.getInputQueue().getInput() instanceof forge.gamemodes.match.input.InputPayMana ? Set.of() : onlyByTapping(controller.getPlayer(), ids);
                if (controller.getInputQueue().getInput() instanceof forge.gamemodes.match.input.InputPassPriority) ids.addAll(cheaperByTarget(controller.getPlayer(), ids));
                actionable = ids;
                return null;
            }
            case "showPromptMessage": {
                // Lock/wait prompts have no active input and must not request a decision.
                var input = controller.getInputQueue().getInput();
                if (input == null) return null;
                prompts++;
                prompt(input, (String)a[1]);
                return null;
            }
            case "getChoices": {
                int min = Math.max(0, (int)a[1]), max = (int)a[2];
                var choices = (List<Object>)a[3];
                return pick((String)a[0], min, max < 0 ? choices.size() : max, choices, (FSerializableFunction<Object, String>)a[5]);
            }
            case "many": {
                var choices = (List<Object>)a[4];
                int min = Math.max(0, (int)a[2]), max = (int)a[3];
                // Surveil, or scry without the card display: one arrangement, and the top order is reused when Forge asks for it next.
                String prompt = (String)a[0];
                // Optional costs as the spell is cast: say which spell, and that paying none is an answer.
                if (!choices.isEmpty() && choices.stream().allMatch(c -> c instanceof forge.game.spellability.OptionalCostValue)) {
                    // Forge's two many() forms carry the spell's card in different places.
                    String spell = "this spell";
                    for (int i = 5; i < a.length; i++) if (a[i] instanceof CardView host) { spell = seenName(host); break; }
                    prompt = "Casting " + spell + ": choose the optional costs to pay, or decline to pay none.";
                }
                boolean graveyard =prompt.equals("Select cards to be put into the graveyard"), bottom = prompt.equals("Select cards to be put on the bottom of your library");
                if ((graveyard || bottom) && choices.size() > 1 && min == 0) {
                    var sides = split(graveyard ? "Surveil. Drag the cards into order; cards moved to the graveyard leave your library." : "Scry. Drag the cards into order; cards moved to the bottom go under your library.",
                        choices, graveyard ? "Graveyard" : "Bottom of library");
                    arrangedTop = sides.get(0);
                    return sides.get(1);
                }
                return pick(prompt, min, max < 0 ? choices.size() : max, choices, null);
            }
            case "order": {
                // Sequential picks keep ordering expressible through the same one-question decision protocol.
                // Arguments: title, top label, least and most objects left out, source, preset destination.
                var remaining = new ArrayList<>((List<Object>)a[4]);
                var chosen = arrangedTop; arrangedTop = null;
                if (chosen != null && a[5] == null && remaining.size() == chosen.size() && new HashSet<>(remaining).equals(new HashSet<>(chosen)))
                    return new forge.gui.interfaces.IGuiGame.OrderResult<>(new ArrayList<>(chosen), false);
                var ordered = a[5] == null ? new ArrayList<Object>() : new ArrayList<>((List<Object>)a[5]);
                int leftOut = (int)a[2], total = ordered.size() + remaining.size();
                // Everything ordered, nothing left out: one answer with every item in its new order, as the table drags them.
                if (leftOut == 0 && (int)a[3] == 0 && ordered.isEmpty() && remaining.size() > 1)
                    return new forge.gui.interfaces.IGuiGame.OrderResult<>(inOneAnswer((String)a[0], (String)a[1], remaining), false);
                while (remaining.size() > Math.max(1, leftOut)) {
                    var picked = pick(a[0] + ". " + a[1] + " (" + (ordered.size() + 1) + " of " + total + ")", 1, 1, remaining, null).get(0);
                    remaining.remove(picked); ordered.add(picked);
                }
                if (leftOut == 0) ordered.addAll(remaining);
                return new forge.gui.interfaces.IGuiGame.OrderResult<>(ordered, false);
            }
            case "reveal": {
                // Revealed cards are news, not a question: the table shows them with a timer instead of waiting for Continue.
                StringBuilder message = new StringBuilder((String)a[0]);
                var shown = new ArrayList<String>();
                var seen = new ArrayList<Shown>();
                for (Object item : (List<?>)a[1]) {
                    if (item instanceof String text) message.append("\n").append(text);
                    else if (item instanceof forge.item.PaperCard card) shown.add(card.getName());
                    else if (item instanceof CardView card && card.canBeShownTo(controller.getPlayer().getView()) && card.canFaceDownBeShownTo(controller.getPlayer().getView())) {
                        shown.add(card.getName());
                        seen.add(new Shown(card.getName(), card.getOwner() == null ? null : card.getOwner().getId(), revealedFrom(card)));
                    }
                    else throw new UnsupportedOperationException("Private reveal requires additional visibility support");
                }
                if (!shownOnTable.getAsBoolean()) notice(message.toString(), shown);
                remember((String)a[0], seen);
                return null;
            }
            case "one": {
                var list = (List<?>)a[1];
                if (list.isEmpty()) return null;
                if (list.stream().anyMatch(HumanGui::pileHeader)) return choosePile((String)a[0], list);
                var selected = ((IGuiGame)proxy).getChoices((String)a[0], 1, 1, (List<Object>)list, null, (FSerializableFunction<Object,String>)a[2]);
                return selected.get(0);
            }
            case "confirm": {
                var options = (List<String>)a[3];
                return ask((String)a[1], List.of(new DecisionChannel.Option("yes", options.get(0)), new DecisionChannel.Option("no", options.get(1))), 1, 1).get(0).equals("yes");
            }
            case "getAbilityToPlay": {
                var abilities = (List<forge.game.spellability.SpellAbilityView>)a[1];
                // Selecting the card already said which; a one-item list would only ask the player twice.
                if (abilities.size() == 1) return abilities.get(0);
                // A land that cannot pay this cost offers nothing; the input then asks again.
                if (abilities.isEmpty()) return null;
                var options = new ArrayList<DecisionChannel.Option>();
                for (int i = 0; i < abilities.size(); i++) options.add(new DecisionChannel.Option(String.valueOf(i), abilities.get(i).toString()));
                var selected = ask("Choose ability", options, 0, 1);
                return selected.isEmpty() ? null : abilities.get(Integer.parseInt(selected.get(0)));
            }
            case "getInteger": {
                int min = (int)a[1], max = (int)a[2];
                // X can be unbounded in the rules, but a choice list has to end; mana available is far below this.
                int top = Math.min(max, min + 99);
                var options = new ArrayList<DecisionChannel.Option>();
                for (int value = min; value <= top; value++) options.add(new DecisionChannel.Option(String.valueOf(value), String.valueOf(value)));
                var selected = ask((String)a[0], options, 0, 1);
                return selected.isEmpty() ? null : Integer.valueOf(selected.get(0));
            }
            case "chooseSingleEntityForEffect": {
                var selected = pick((String)a[0], (boolean)a[3] ? 0 : 1, 1, new ArrayList<Object>((List<?>)a[1]), null);
                return selected.isEmpty() ? null : selected.get(0);
            }
            case "chooseEntitiesForEffect": {
                var choices = new ArrayList<Object>((List<?>)a[1]);
                int max = (int)a[3];
                return pick((String)a[0], Math.max(0, (int)a[2]), max < 0 ? choices.size() : max, choices, null);
            }
            case "showConfirmDialog":
                return ask((String)a[0], List.of(new DecisionChannel.Option("yes", (String)a[2]), new DecisionChannel.Option("no", (String)a[3])), 1, 1).get(0).equals("yes");
            case "showOptionDialog": {
                var labels = (List<String>)a[3];
                var options = new ArrayList<DecisionChannel.Option>();
                for (int i = 0; i < labels.size(); i++) options.add(new DecisionChannel.Option(String.valueOf(i), labels.get(i)));
                return Integer.parseInt(ask((String)a[0], options, 1, 1).get(0));
            }
            case "message": {
                // Forge tells other players what someone chose this way; the title names the source card with its id.
                String source = a.length > 1 && a[1] instanceof String title ? title.replaceAll(" \\(\\d+\\)$", "").trim() : "";
                notice((String)a[0], source.isEmpty() ? List.of() : List.of(source));
                return null;
            }
            case "showErrorDialog":
                ask((String)a[0], List.of(new DecisionChannel.Option("acknowledge", "Continue")), 1, 1);
                return null;
            case "oneOrNone": {
                var selected = pick((String)a[0], 0, 1, (List<Object>)a[1], null);
                return selected.isEmpty() ? null : selected.get(0);
            }
            case "insertInList": {
                var existing = (List<Object>)a[2];
                var options = new ArrayList<DecisionChannel.Option>();
                for (int i = 0; i <= existing.size(); i++) options.add(new DecisionChannel.Option(String.valueOf(i), i == 0 ? "On top" : i == existing.size() ? "On the bottom" : "Position " + (i + 1)));
                var result = new ArrayList<Object>(existing);
                result.add(Integer.parseInt(ask((String)a[0], options, 1, 1).get(0)), a[1]);
                return result;
            }
            case "showInputDialog": {
                // Free text has no safe equivalent in a list of options, so it stays fail-closed.
                var offered = (List<String>)a[4];
                if (offered == null || offered.isEmpty()) throw new UnsupportedOperationException("Free text input: " + a[0]);
                var options = new ArrayList<DecisionChannel.Option>();
                for (int i = 0; i < offered.size(); i++) options.add(new DecisionChannel.Option(String.valueOf(i), offered.get(i)));
                var selected = ask((String)a[0], options, 0, 1);
                return selected.isEmpty() ? null : offered.get(Integer.parseInt(selected.get(0)));
            }
            // Target selection asks the desktop client to show a zone; here the options already carry their cards.
            case "getGameSpeed": case "getDayTime": return null;
            case "manipulateCardList": return arrange((String)a[0], (Iterable<CardView>)a[1], (Iterable<CardView>)a[2], (boolean)a[3], (boolean)a[4]);
            case "showRevealedCards": {
                var cards = new ArrayList<CardView>();
                for (Object item : (Iterable<?>)a[0]) if (item instanceof CardView card) cards.add(card);
                revealing = cards; return null;
            }
            case "hideRevealedCards": revealing = null; return null;
            case "updateCards": case "updateZones": case "updateManaPool":
            case "updateLives": case "updatePhase": case "updateTurn": case "updateStack": case "showCombat":
                captureLive.run(); return null;
            case "setGameView": case "setOriginalGameController": case "setGameController":
            case "setCurrentPlayer": case "awaitNextInput": case "cancelAwaitNextInput":
            case "updateAutoPassPrompt": case "flashIncorrectAction": case "alertUser":
            case "setSpectator": case "openView": case "afterGameEnd":
            case "finishGame": case "handleGameEvent": case "setPlayerAvatar": case "setGamePause": case "setNetGame":
            case "updateDayTime": case "setGameSpeed": case "applyYieldUpdate": case "applyMacroState":
            case "setPanelSelection": case "setCard": return null;
            case "assignCombatDamage": return assignCombatDamage((CardView)a[0], (List<CardView>)a[1], (int)a[2], (forge.game.GameEntityView)a[3], (boolean)a[4]);
            case "assignGenericAmount": return assignGenericAmount((CardView)a[0], (Map<Object, Integer>)a[1], (int)a[2], (boolean)a[3], (String)a[4]);
            case "toString": return "DeckBench human GUI";
            default: throw new UnsupportedOperationException("Human GUI: " + m.getName());
        }
    }
}
