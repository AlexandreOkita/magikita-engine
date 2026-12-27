// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import static org.junit.jupiter.api.Assertions.*;
class DeadManTest {
    @Test void aWorkingServiceIsLeftAlone() {
        var man = new DeadMan(600_000, 0);
        for (long now = 0; now <= 600_000; now += 5_000) { man.ticked(now); assertNull(man.verdict(now + 1_000)); }
    }
    @Test void aStuckWatchdogIsNoticed() {
        var man = new DeadMan(0, 0);
        man.ticked(10_000);
        assertNull(man.verdict(10_000 + DeadMan.STUCK_MS - 1));
        assertNotNull(man.verdict(10_000 + DeadMan.STUCK_MS));
    }
    @Test void anExitHasTimeToFinishButNotForever() {
        var man = new DeadMan(0, 0);
        man.exiting(1_000); man.exiting(20_000);
        assertNull(man.verdict(1_000 + DeadMan.EXIT_MS - 1));
        assertNotNull(man.verdict(1_000 + DeadMan.EXIT_MS));
    }
    @Test void aServicePastItsLifetimeIsEndedEvenWhileItTicks() {
        var man = new DeadMan(600_000, 0);
        long now = 600_000 + DeadMan.LIFETIME_GRACE_MS;
        man.ticked(now);
        assertNotNull(man.verdict(now));
    }
    @Test void aThreadWaitingOnALockIsNamedWithItsHolder() throws Exception {
        var lock = new Object(); var held = new CountDownLatch(1); var done = new CountDownLatch(1);
        var holder = new Thread(() -> { synchronized (lock) { held.countDown(); try { done.await(); } catch (InterruptedException stop) { } } }, "test-holder");
        var waiter = new Thread(() -> { synchronized (lock) { } }, "test-waiter");
        holder.start(); held.await(); waiter.start();
        try {
            for (int i = 0; i < 200 && waiter.getState() != Thread.State.BLOCKED; i++) Thread.sleep(10);
            var lines = DeadMan.blockedThreads();
            assertTrue(lines.stream().anyMatch(l -> l.startsWith("test-waiter BLOCKED") && l.endsWith("held by test-holder")), lines.toString());
        } finally { done.countDown(); holder.join(); waiter.join(); }
    }
}
