package rl.play;

import com.google.gson.JsonParser;
import deckbench.bridge.HeadlessPlatform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RoundPlanTest {
    @Test void retainShortSearchWhenDealsDisagreeOrOneDidNotFinish() {
        assertEquals(0, RoundPlan.correction(0.1, 0.5, -0.6));
        assertEquals(0, RoundPlan.correction(0.1, 0.5, 0));
        assertEquals(0, RoundPlan.correction(0.1, 0.5, Double.NaN));
        assertEquals(0, RoundPlan.correction(0.1, 0.5, 0.08));
        assertEquals(0, RoundPlan.correction(-0.1, 0.5, 0.4));
        assertEquals(0.4, RoundPlan.correction(0.1, 0.5, 0.4));
        assertEquals(-0.4, RoundPlan.correction(-0.1, -0.5, -0.4));
    }

    @Test void weighTheCostOfWaitingAndRequireAnAnswerThatPreventedALoss() {
        assertEquals(0, RoundPlan.survivalCorrection(0.2, true, 1, 1));
        assertEquals(0, RoundPlan.survivalCorrection(0.2, false, 1, 4));
        assertEquals(0, RoundPlan.survivalCorrection(0.2, true, -0.1, 4));
        assertEquals(0, RoundPlan.survivalCorrection(0.2, true, Double.NaN, 4));
        assertEquals(0.35, RoundPlan.survivalCorrection(0.2, true, 0.6, 4), 1e-9);
        assertEquals(0.15, RoundPlan.survivalCorrection(-0.1, true, 0.6, 4), 1e-9);
    }

    @Test void requireARealOutcomeOrAResponseBeforeRescoring() {
        var hold = new RoundPlan.Result(0.8, false, false);
        var spend = new RoundPlan.Result(0.3, false, false);
        var lost = new RoundPlan.Result(0, true, false);
        assertEquals(0, RoundPlan.advantage(hold, spend));
        assertEquals(0, RoundPlan.advantage(null, spend));
        assertEquals(0, RoundPlan.advantage(lost, lost));
        assertEquals(1, RoundPlan.advantage(hold, lost));
        assertEquals(-1, RoundPlan.advantage(lost, spend));
        assertEquals(0.5, RoundPlan.advantage(new RoundPlan.Result(0.8, false, true), spend), 1e-9);
    }

    @Test void lastOpponentCanChangeWhetherToTapOut(@TempDir Path dir) throws Exception {
        String assets = System.getProperty("forge.assets");
        assumeTrue(assets != null, "Set -Dforge.assets to run Forge integration tests");
        HeadlessPlatform.initialize(assets);
        Path deck = dir.resolve("blue.dck");
        Files.writeString(deck, "[metadata]\nName=Blue\n[Commander]\n1 Talrand, Sky Summoner\n[Main]\n99 Island\n");
        var files = new ArrayList<Path>();
        record Scenario(String hand, String lands, String threat, String opposingLands, boolean ally) {}
        String blue = "Island;Island;Island;Island";
        String reserve = "Talrand, Sky Summoner;Counterspell";
        for (Scenario s : List.of(
                new Scenario(reserve, blue, "Mountain", "Mountain;Mountain", true),
                new Scenario(reserve, blue, "Flame Rift", "Mountain;Mountain", true),
                new Scenario("Merfolk Looter;" + reserve, blue, "Flame Rift", "Mountain;Mountain", true),
                new Scenario("Talrand, Sky Summoner;Swords to Plowshares", "Plains;Island;Island;Island",
                        "Ball Lightning", "Mountain;Mountain;Mountain", false))) {
            Path file = dir.resolve("pos_" + files.size() + ".txt");
            List<String> state = new ArrayList<>(List.of("# kind=PRIORITY", "# seat=0", "# gameId=818182",
                    "# asked=1", "# phase=MAIN1", s.ally ? "# alive=0,1,2,3" : "# alive=0,1,3",
                    "#STATE", "turn=15", "activeplayer=p0", "activephase=MAIN1"));
            int last = s.ally ? 3 : 2;
            for (int i = 0; i <= last; i++) {
                String p = "p" + i;
                state.add(p + "life=" + (i == 0 || s.ally && i == 2 ? 4 : 28));
                state.add(p + "landsplayed=1");
                state.add(p + "hand=" + (i == 0 ? s.hand : i == last ? s.threat : ""));
                state.add(p + "battlefield=" + (i == 0 ? s.lands : i == last ? s.opposingLands : "Plains;Plains;Plains;Plains"));
                // Each pool presents the same threat regardless of the hidden deal.
                state.add(p + "library=" + String.join(";", Collections.nCopies(12, i == last ? s.threat : "Plains")));
                for (String zone : List.of("command", "exile", "graveyard", "sideboard")) { state.add(p + zone + "="); }
            }
            Files.write(file, state);
            files.add(file);
        }
        // Same unseen pool, with the only lethal spell exchanged for a land.
        // Even though the card is rare, a complete round can expose the loss.
        String quiet = Files.readString(files.get(0));
        for (boolean inHand : List.of(true, false)) {
            Path file = dir.resolve("pos_" + files.size() + ".txt");
            String zone = inHand ? "p3hand=" : "p3library=";
            Files.writeString(file, quiet.replace(zone + "Mountain", zone + "Flame Rift"));
            files.add(file);
        }
        var pos = TabAgent.POS_HOOK;
        var score = TabAgent.SCORE_HOOK;
        Path out = dir.resolve("decisions.jsonl");
        try {
            PosLab.replay(new TabAgent("mode=full"), files, out, null, Collections.nCopies(4, deck.toString()), false);
        } finally {
            TabAgent.POS_HOOK = pos;
            TabAgent.SCORE_HOOK = score;
        }
        var choices = Files.readAllLines(out).stream()
                .map(line -> JsonParser.parseString(line).getAsJsonObject().get("choice").getAsString()).toList();
        assertTrue(choices.get(0).startsWith("Talrand, Sky Summoner"), choices.toString());
        assertEquals("PASS", choices.get(1));
        assertTrue(choices.get(2).startsWith("Merfolk Looter"), choices.toString());
        assertEquals("PASS", choices.get(3));
        assertEquals("PASS", choices.get(4));
        assertEquals(choices.get(4), choices.get(5));
    }
}
