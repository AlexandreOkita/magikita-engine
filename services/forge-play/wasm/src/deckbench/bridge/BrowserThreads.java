// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;

/**
 * A whole match on the caller's thread. Work the server gives another thread is queued here, and runs wherever the engine
 * would have waited for that thread: at a player's question, at a pause, or until Forge has the input it asked for. With
 * nothing queued, the wait goes to the page.
 */
final class BrowserThreads extends Threads implements forge.util.ThreadUtil.Host {
    /** Handles a request from the page, or waits for one no longer than this. */
    interface Requests { void listen(long ms); }
    private enum Kind { UI, GAME, OTHER }
    private record Task(long at, long order, Kind kind, Runnable work) {}

    private final Requests page;
    private final List<Task> tasks = new ArrayList<>();
    private long orders;
    /** What the task running now is, or null while the engine itself runs. */
    private Kind running;
    BrowserThreads(Requests page) { this.page = page; }

    private void add(long ms, Kind kind, Runnable work) { tasks.add(new Task(System.currentTimeMillis() + ms, orders++, kind, work)); }
    private void run(Kind kind, Runnable work) {
        Kind before = running;
        running = kind;
        // On a thread of its own this would not have reached whoever waits here either.
        try { work.run(); }
        catch (RuntimeException | Error error) { System.err.println("A " + kind + " task failed"); error.printStackTrace(); }
        finally { running = before; }
    }
    /** Runs the task that has been due the longest or, with none due, waits for the page until one is. */
    private void turn(long atMost) {
        // A prompt that waits for its answer keeps the UI busy, as it does Swing's thread.
        boolean uiBusy = running == Kind.UI;
        Task next = null;
        for (Task task : tasks) {
            if (uiBusy && task.kind() == Kind.UI) continue;
            if (next == null || task.at() < next.at() || task.at() == next.at() && task.order() < next.order()) next = task;
        }
        long wait = next == null ? atMost : next.at() - System.currentTimeMillis();
        if (wait > 0) { page.listen(Math.min(wait, atMost)); return; }
        if (next == null) return;
        tasks.remove(next);
        run(next.kind(), next.work());
    }

    @Override void start(Thread engine) { engine.run(); }
    @Override boolean onEngine(Thread engine) { return running == null; }
    @Override boolean onUi() { return running == Kind.UI; }
    @Override void ui(Runnable task) { add(0, Kind.UI, task); }
    @Override void uiAndWait(Runnable task) { run(Kind.UI, task); }
    @Override public void later(long ms, Runnable task) { add(ms, Kind.OTHER, task); }
    @Override Repeating every(long ms, String name, Runnable task) {
        var open = new boolean[] {true};
        var again = new Runnable() {
            @Override public void run() { try { task.run(); } finally { if (open[0]) add(ms, Kind.OTHER, this); } }
        };
        add(ms, Kind.OTHER, again);
        return () -> { open[0] = false; tasks.removeIf(queued -> queued.work() == again); };
    }
    @Override void sleep(long ms) {
        long until = System.currentTimeMillis() + ms, left;
        while ((left = until - System.currentTimeMillis()) > 0) turn(left);
    }
    @Override void waitOn(Object lock, long ms) { turn(ms); }
    @Override void await(CountDownLatch done) { while (done.getCount() > 0) turn(LONG_MS); }
    @Override <T> T result(CompletableFuture<T> future) throws InterruptedException, ExecutionException {
        while (!future.isDone()) turn(LONG_MS);
        return future.get();
    }
    /** For a wait without a limit; the page ends it early with a request. */
    private static final long LONG_MS = 1000;

    @Override public boolean onGameThread() { return running == Kind.GAME; }
    @Override public void game(Runnable task) { add(0, Kind.GAME, task); }
}
