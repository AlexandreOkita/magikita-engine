// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/** The deck plan's rules for a bot's small choices, on names and numbers (PlanChoices, docs/bot-deck-plan.md B, C and E). */
class PlanChoicesTest {
    private static DeckPlan.Card card(String name, int priority, String... roles) { return new DeckPlan.Card(name, List.of(roles), priority); }
    private static DeckPlan plan(String focus, List<DeckPlan.Avoid> avoid) {
        return new DeckPlan(1, "h", "test", "aggro", "Ghalta fast.", new DeckPlan.Focus(focus, ""),
            List.of(card("Ghalta, Primal Hunger", 5, "win_condition"), card("Goreclaw, Terror of Qal Sisma", 4, "engine"), card("Llanowar Elves", 4, "ramp"),
                card("Harmonize", 2, "engine"), card("Brazen Borrower // Petty Theft", 3, "removal"), card("Tegwyll's Scouring", 3, "board_wipe")),
            List.of(new DeckPlan.Combo(List.of("Ghalta, Primal Hunger", "Goreclaw, Terror of Qal Sisma"), "Cheap Ghalta.")),
            List.of(new DeckPlan.Step(1, 1, List.of("Llanowar Elves"), ""), new DeckPlan.Step(4, 4, List.of("Ghalta, Primal Hunger"), "")),
            new DeckPlan.OpeningHand(new DeckPlan.Range(2, 4), List.of(new DeckPlan.Need("ramp", 1)), List.of("Ghalta, Primal Hunger")), avoid);
    }
    private final DeckPlan plan = plan("weakest_board", List.of(
        new DeckPlan.Avoid("board_wipe", null, "ally_ahead", ""), new DeckPlan.Avoid(null, "Harmonize", "early", "")));

    @Test void aTutorFetchesTheMissingComboPieceThenTheHighestPriority() {
        var options = List.of("Forest", "Harmonize", "Ghalta, Primal Hunger", "Goreclaw, Terror of Qal Sisma");
        // Nothing held: Ghalta, the highest priority, over the agent's Forest.
        assertEquals(List.of(2), PlanChoices.fetchPicks(plan, options, List.of(0), Set.of()));
        // Ghalta in hand: Goreclaw completes the combo, so it beats Ghalta's own 5.
        assertEquals(List.of(3), PlanChoices.fetchPicks(plan, options, List.of(2), Set.of("Ghalta, Primal Hunger")));
        // The agent's pick stays when nothing in the plan is better.
        assertEquals(List.of(1), PlanChoices.fetchPicks(plan, List.of("Forest", "Harmonize"), List.of(1), Set.of()));
        // Lands only: the plan has nothing to say.
        assertEquals(List.of(0), PlanChoices.fetchPicks(plan, List.of("Forest", "Mountain"), List.of(0), Set.of()));
        // Two picks: the worst one is replaced first.
        assertEquals(List.of(2, 3), PlanChoices.fetchPicks(plan, options, List.of(0, 3), Set.of()));
    }

    @Test void aDiscardOrSacrificeKeepsWhatThePlanNeeds() {
        // Ghalta 5, a token 0, Harmonize 2, a land worth 3 while there are fewer than five lands.
        var worth = List.of(PlanChoices.keepWorth(plan, "Ghalta, Primal Hunger", false, 3), PlanChoices.keepWorth(plan, "Saproling", false, 3),
            PlanChoices.keepWorth(plan, "Harmonize", false, 3), PlanChoices.keepWorth(plan, "Forest", true, 3));
        assertEquals(List.of(5, 0, 2, 3), worth);
        assertEquals(List.of(1), PlanChoices.protect(worth, List.of(0)));
        assertEquals(List.of(2, 1), PlanChoices.protect(worth, List.of(2, 0)));
        // Nothing worth less to give: the agent's pick stays.
        assertEquals(List.of(0), PlanChoices.protect(List.of(5, 4, 5), List.of(0)));
        // Ghalta (5) against Loot and Hulking Raptor (3 each): one of the 3s goes.
        assertEquals(List.of(1), PlanChoices.protect(List.of(5, 3, 3), List.of(0)));
        assertEquals(1, PlanChoices.keepWorth(plan, "Forest", true, 6));
    }

    @Test void holdsRemovePlaysInTheirMoment() {
        var early = new PlanChoices.Board(2, 5, 3, 8, 6);
        var allyAhead = new PlanChoices.Board(6, 5, 9, 14, 20);
        var even = new PlanChoices.Board(6, 9, 5, 14, 20);
        assertNotNull(PlanChoices.hold(plan, "Harmonize", early));
        assertNull(PlanChoices.hold(plan, "Harmonize", even));
        assertNotNull(PlanChoices.hold(plan, "Tegwyll's Scouring", allyAhead));
        assertNull(PlanChoices.hold(plan, "Tegwyll's Scouring", even));
        assertNull(PlanChoices.hold(plan, "Ghalta, Primal Hunger", early));
        var team = plan("lowest_life", List.of(new DeckPlan.Avoid("board_wipe", null, "team_ahead", "")));
        assertNotNull(PlanChoices.hold(team, "Tegwyll's Scouring", new PlanChoices.Board(6, 9, 5, 14, 10)));
        assertNull(PlanChoices.hold(team, "Tegwyll's Scouring", even));
        // A hold by role spares what the plan wants played: Harmonize (engine, 2) is held early, Goreclaw (engine, 4, on no
        // curve step) too, but not Ghalta (priority 5) nor Llanowar Elves once it is an engine the curve names.
        var engines = new DeckPlan(1, "h", "test", "aggro", "", new DeckPlan.Focus("lowest_life", ""),
            List.of(card("Ghalta, Primal Hunger", 5, "engine"), card("Goreclaw, Terror of Qal Sisma", 4, "engine"), card("Harmonize", 2, "engine"),
                card("Llanowar Elves", 4, "engine")), List.of(), plan.curve(), plan.openingHand(), List.of(new DeckPlan.Avoid("engine", null, "early", "")));
        assertNotNull(PlanChoices.hold(engines, "Harmonize", early));
        assertNotNull(PlanChoices.hold(engines, "Goreclaw, Terror of Qal Sisma", early));
        assertNull(PlanChoices.hold(engines, "Ghalta, Primal Hunger", early));
        assertNull(PlanChoices.hold(engines, "Llanowar Elves", early));
    }

    @Test void theFocusPicksOneOpponent() {
        var opponents = List.of(new PlanChoices.Opponent(30, 4), new PlanChoices.Opponent(12, 20), new PlanChoices.Opponent(25, 2));
        assertEquals(2, PlanChoices.focus(plan("weakest_board", List.of()), opponents));
        assertEquals(1, PlanChoices.focus(plan("lowest_life", List.of()), opponents));
        assertEquals(1, PlanChoices.focus(plan("biggest_threat", List.of()), opponents));
        assertEquals(1, PlanChoices.focus(plan("a_focus_not_known_yet", List.of()), opponents));
        assertEquals(-1, PlanChoices.focus(plan, List.of()));
    }

    @Test void aFreeAttackAtTheFocusIsTaken() {
        // Michelangelo 4/3 and Leonardo 5/5 into Birds of Paradise 0/1 and Whisperer of the Wilds 0/2, at 35 life against 8 power.
        assertTrue(PlanChoices.safeAttack(3, List.of(0, 0), false));
        assertTrue(PlanChoices.noDefenseNeeded(35, 8));
        // Two 2/2s together kill a 4/3; a deathtouch blocker kills anything; low life keeps the creatures home.
        assertFalse(PlanChoices.safeAttack(3, List.of(2, 2), false));
        assertFalse(PlanChoices.safeAttack(5, List.of(1), true));
        assertFalse(PlanChoices.noDefenseNeeded(15, 8));
    }

    @Test void manaForTheMainPhaseIsNotSpentInTheUpkeep() {
        // Loot's 6-mana ability with 7 sources and Garruk's Packleader (5) in hand: wait for the main phase.
        assertTrue(PlanChoices.spendsMainMana(6, 7, List.of(5)));
        // Enough for both, nothing the plan wants, or nothing castable anyway: the ability is fine.
        assertFalse(PlanChoices.spendsMainMana(2, 7, List.of(5)));
        assertFalse(PlanChoices.spendsMainMana(6, 7, List.of()));
        assertFalse(PlanChoices.spendsMainMana(6, 7, List.of(9)));
        assertFalse(PlanChoices.spendsMainMana(0, 7, List.of(5)));
    }

    private static PlanChoices.HandCard land() { return new PlanChoices.HandCard("Forest", 0, true); }
    private static PlanChoices.HandCard spell(String name, int mv) { return new PlanChoices.HandCard(name, mv, false); }

    @Test void theMulliganReadsTheOpeningHand() {
        var curve = List.of(land(), land(), land(), spell("Llanowar Elves", 1), spell("Gigantosaurus", 5), spell("Harmonize", 4), spell("Grizzly Bears", 2));
        assertEquals(Boolean.TRUE, PlanChoices.keepVerdict(plan, curve, true));
        // No ramp: the plan's need is missing, so it says nothing and the agent decides.
        var noRamp = List.of(land(), land(), land(), spell("Gigantosaurus", 5), spell("Harmonize", 4), spell("Grizzly Bears", 2), spell("Ghalta, Primal Hunger", 6));
        assertNull(PlanChoices.keepVerdict(plan, noRamp, true));
        // Six lands, far over the range of 2 to 4: back, but only the first seven.
        var flood = List.of(land(), land(), land(), land(), land(), land(), spell("Harmonize", 4));
        assertEquals(Boolean.FALSE, PlanChoices.keepVerdict(plan, flood, true));
        assertNull(PlanChoices.keepVerdict(plan, flood.subList(1, 7), false));
        // No land at all.
        assertEquals(Boolean.FALSE, PlanChoices.keepVerdict(plan, List.of(spell("Harmonize", 4), spell("Grizzly Bears", 2), spell("Llanowar Elves", 1),
            spell("Gigantosaurus", 5), spell("Ghalta, Primal Hunger", 6), spell("Harmonize", 4), spell("Grizzly Bears", 2)), false));
        assertTrue(PlanChoices.makesCurve(plan, curve, 3));
        assertFalse(PlanChoices.makesCurve(plan, noRamp, 3));
    }

    @Test void aCardOfTwoFacesMatchesByItsFrontFace() {
        assertEquals(3, plan.priority("Brazen Borrower"));
        assertTrue(DeckPlan.named("Brazen Borrower", List.of("Brazen Borrower // Petty Theft")));
        assertFalse(DeckPlan.named("Brazen", List.of("Brazen Borrower // Petty Theft")));
    }

    @Test void aSpellAgainstAttackersWaitsForThem() {
        // Arachnogenesis counts the creatures attacking you; Fog's effect prevents combat damage.
        assertTrue(PlanChoices.combatOnly(List.of("Count$Valid Creature.attackingYou")));
        assertTrue(PlanChoices.combatOnly(List.of("Event$ DamageDone | Prevent$ True | IsCombat$ True | ActiveZones$ Command")));
        // Removal and a non-combat prevention are cast whenever the agent likes.
        assertFalse(PlanChoices.combatOnly(List.of("DB$ Connive | Defined$ Convoked", "Event$ DamageDone | Prevent$ True")));
    }
}
