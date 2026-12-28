// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DevRevealTest {
    @Test void onlyTheLocalFlagTurnsTheRevealOn() {
        assertTrue(DevReveal.enabled(Map.of("FORGE_DEV_REVEAL", "1")));
        assertFalse(DevReveal.enabled(Map.of()), "A deployed bridge sets nothing and reveals nothing");
        assertFalse(DevReveal.enabled(Map.of("FORGE_DEV_REVEAL", "0")));
        assertFalse(DevReveal.enabled(Map.of("FORGE_DEV_REVEAL", "true")));
        assertFalse(DevReveal.enabled(Map.of("FORGE_DEV_REVEALED", "1")));
    }
    @Test void withTheRevealOffAMatchKeepsNoLog() {
        boolean was = DevReveal.on();
        try {
            DevReveal.setOn(false);
            assertNull(DevReveal.open(null, List.of("A", "B"), null), "No log, so no botThoughts and no face-up hands");
            DevReveal.say(null, "Bot A2 | anything");
        } finally { DevReveal.setOn(was); }
    }
    @Test void aLineGoesToTheSeatItNames() {
        var names = List.of("Alex", "Bot A", "Bot A2", "Bot B");
        assertEquals(2, DevReveal.seatOf("Bot A2 | T20 COMBAT_DECLARE_ATTACKERS | attack: 1. NO ATTACK 0.887 -> NO ATTACK (6028 ms)", names));
        assertEquals(1, DevReveal.seatOf("Bot A | T3 MAIN1 | play: Sol Ring", names));
        assertEquals(3, DevReveal.seatOf("ADVICE for Bot B | T4 | step model: pass", names));
        assertEquals(1, DevReveal.seatOf("play_plan_choice seat 1: keeps the ramp", names));
        assertEquals(-1, DevReveal.seatOf("SUMMARY | 2 against 2", names));
        assertEquals(-1, DevReveal.seatOf("Bot Axe | not a seat", names));
    }
    @Test void aLogKeepsTheLatestLinesAndTellsTheTable() {
        int[] told = {0};
        var log = new DevReveal.Log(List.of("Bot A"), () -> told[0]++);
        for (int i = 0; i < DevReveal.LINES + 5; i++) log.add("Bot A | line " + i);
        var all = log.all();
        assertEquals(DevReveal.LINES, all.size());
        assertEquals("Bot A | line 5", all.get(0).text());
        assertEquals(DevReveal.LINES + 5, all.get(all.size() - 1).n());
        assertEquals(DevReveal.LINES + 5, told[0]);
    }
}
