// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.util.ArrayList;
import java.util.List;

/**
 * Something that went wrong at a table, for the site's incident log. Players see only the notice; the trace stays private.
 * kind: "skipped" (a card Forge could not finish was skipped), "cancelled" (a question the table cannot show was cancelled),
 * "stopped" (the game could not go on), "rewind" (going back to an earlier moment failed),
 * "seat" (an AI left on a seat was taken off it).
 */
public record Incident(long at, String kind, Integer turn, String phase, String card, Integer seat, String error, String message, List<String> trace, List<String> log) {
    /** The site accepts up to 80 lines; each exception keeps its top frames, so a deep stack never pushes out the cause. */
    static final int TRACE_LINES = 80, FRAMES_EACH = 25;

    /** The exception and its causes, frame by frame, short enough to store. */
    static List<String> trace(Throwable error) {
        var lines = new ArrayList<String>();
        int depth = 0;
        for (Throwable at = error; at != null && lines.size() < TRACE_LINES && depth < 4; at = at.getCause(), depth++) {
            if (at != error) lines.add(clip("Caused by: " + at, 2000));
            var frames = at.getStackTrace();
            for (int i = 0; i < frames.length && i < FRAMES_EACH && lines.size() < TRACE_LINES; i++) lines.add(frames[i].toString());
            if (frames.length > FRAMES_EACH && lines.size() < TRACE_LINES) lines.add("... " + (frames.length - FRAMES_EACH) + " more");
            if (at.getCause() == at) break;
        }
        return lines;
    }
    static String clip(String text, int max) { return text == null || text.length() <= max ? text : text.substring(0, max); }
}
