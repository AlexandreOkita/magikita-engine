// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

/**
 * Ends a hosted service that can no longer end itself. The watchdog's own pass waits for the match's locks, and a normal exit
 * waits for the match to close, so a match stuck on a lock used to leave its machine running for days, swallowing a share of
 * every other table's requests. This runs on its own thread, takes no lock, and halts the process.
 */
final class DeadMan {
    /** A watchdog pass takes milliseconds; a minute and a half without one means it is stuck. */
    static final long STUCK_MS = 90_000;
    /** A normal exit sends the last reports for at most 10 s. */
    static final long EXIT_MS = 30_000;
    /** The watchdog ends the service at its lifetime; this only acts when it did not. */
    static final long LIFETIME_GRACE_MS = 60_000;
    private final long maxLifetimeMs, bootedAt;
    private volatile long tickedAt, exitingAt;

    DeadMan(long maxLifetimeMs, long now) { this.maxLifetimeMs = maxLifetimeMs; bootedAt = tickedAt = now; }
    void ticked(long now) { tickedAt = now; }
    void exiting(long now) { if (exitingAt == 0) exitingAt = now; }
    /** Why the process must be halted, or null. */
    String verdict(long now) {
        if (exitingAt != 0) return now - exitingAt >= EXIT_MS ? "its exit never finished" : null;
        if (now - tickedAt >= STUCK_MS) return "its watchdog is stuck";
        if (maxLifetimeMs > 0 && now - bootedAt >= maxLifetimeMs + LIFETIME_GRACE_MS) return "it outlived its limit";
        return null;
    }
    /** Where the threads that wait on a lock stand, and who holds it: the evidence goes away with the machine. */
    static List<String> blockedThreads() {
        var lines = new ArrayList<String>();
        for (var thread : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            if (thread == null || thread.getLockOwnerName() == null) continue;
            lines.add(thread.getThreadName() + " " + thread.getThreadState() + " on " + thread.getLockName() + " held by " + thread.getLockOwnerName());
            addFrames(lines, thread);
            var owner = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getLockOwnerId(), 12);
            if (owner != null) { lines.add("holder: " + owner.getThreadName() + " " + owner.getThreadState()); addFrames(lines, owner); }
            if (lines.size() >= Incident.TRACE_LINES) break;
        }
        return lines.size() > Incident.TRACE_LINES ? new ArrayList<>(lines.subList(0, Incident.TRACE_LINES)) : lines;
    }
    private static void addFrames(List<String> lines, java.lang.management.ThreadInfo thread) {
        var frames = thread.getStackTrace();
        for (int i = 0; i < Math.min(12, frames.length); i++) lines.add("  " + frames[i]);
    }
    /** Watches until it has to act; halt skips the shutdown hooks, which may be what is stuck. */
    void start(java.util.function.Consumer<String> last, Runnable halt) {
        var thread = new Thread(() -> {
            while (true) {
                try { Thread.sleep(5_000); } catch (InterruptedException stop) { return; }
                String why = verdict(System.currentTimeMillis());
                if (why == null) continue;
                // Telling the site must not be able to keep the process alive.
                var tell = new Thread(() -> last.accept(why), "bridge-last-words");
                tell.setDaemon(true); tell.start();
                try { tell.join(15_000); } catch (InterruptedException stop) { /* Halting anyway. */ }
                halt.run(); return;
            }
        }, "bridge-dead-man");
        thread.setDaemon(true); thread.start();
    }
}
