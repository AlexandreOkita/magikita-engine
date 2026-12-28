// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** The site sends each seat's deck plan with the seat; the bridge reads it as it reads the rest of the seat. */
class DeckPlanTest {
    private final Gson gson = new Gson();

    @Test void readsTheSeatsPlan() {
        String json = """
            [{"name":"Bot","bot":true,"main":[{"name":"Forest","count":99}],"commanders":["Ghalta, Primal Hunger"],
              "plan":{"version":1,"listHash":"abc","source":"test","posture":"midrange","summary":"Ramp into Ghalta.","focus":{"opponent":"weakest_board","note":"Trample through."},
                "cards":[{"name":"Ghalta, Primal Hunger","roles":["win_condition"],"priority":5},{"name":"Sol Ring","roles":["ramp","future_role"],"priority":4}],
                "combos":[{"cards":["Sol Ring","Ghalta, Primal Hunger"],"result":"Fast Ghalta."}],
                "curve":[{"turn":2,"manaValue":2,"cards":[],"note":"Any two."}],
                "openingHand":{"lands":{"min":2,"max":5},"needs":[{"role":"ramp","atLeast":1}],"keepers":["Sol Ring"]},
                "avoid":[{"role":"board_wipe","when":"ally_ahead","note":"Spare the ally."}]}},
             {"name":"Ana","bot":false,"main":[{"name":"Forest","count":99}],"commanders":["Ghalta, Primal Hunger"],"plan":null},
             {"name":"Rui","bot":false,"main":[{"name":"Forest","count":99}],"commanders":["Ghalta, Primal Hunger"]}]""";
        var seats = gson.fromJson(json, MatchSession.Seat[].class);
        var plan = seats[0].plan();
        assertEquals("midrange", plan.posture());
        assertEquals("weakest_board", plan.focus().opponent());
        assertEquals(5, plan.priority("Ghalta, Primal Hunger"));
        assertEquals(0, plan.priority("Forest"));
        assertTrue(plan.hasRole("Sol Ring", "ramp"));
        assertFalse(plan.hasRole("Sol Ring", "removal"));
        assertEquals(2, plan.openingHand().lands().min());
        assertEquals(2, plan.curve().get(0).manaValue());
        assertTrue(plan.curve().get(0).cards().isEmpty());
        assertEquals("ally_ahead", plan.avoid().get(0).when());
        assertNull(plan.avoid().get(0).card());
        assertEquals("midrange, 2 cards, 1 combos, 1 holds", plan.describe());
        assertNull(seats[1].plan());
        assertNull(seats[2].plan());
    }
}
