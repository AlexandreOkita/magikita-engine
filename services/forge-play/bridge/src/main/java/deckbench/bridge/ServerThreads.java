// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;

/** Real threads: one per match for its engine, and Swing's event thread, without windows, for Forge's prompts. */
final class ServerThreads extends Threads {
    @Override void start(Thread engine) { engine.start(); }
    @Override boolean onEngine(Thread engine) { return Thread.currentThread() == engine; }
    @Override boolean onUi() { return SwingUtilities.isEventDispatchThread(); }
    @Override void ui(Runnable task) { SwingUtilities.invokeLater(task); }
    @Override void uiAndWait(Runnable task) throws Exception { if (onUi()) task.run(); else SwingUtilities.invokeAndWait(task); }
    @Override void later(long ms, Runnable task) { CompletableFuture.delayedExecutor(ms, TimeUnit.MILLISECONDS).execute(task); }
    @Override Repeating every(long ms, String name, Runnable task) {
        var executor = Executors.newSingleThreadScheduledExecutor(work -> { var thread = new Thread(work, name); thread.setDaemon(true); return thread; });
        executor.scheduleWithFixedDelay(task, ms, ms, TimeUnit.MILLISECONDS);
        return executor::shutdownNow;
    }
    @Override void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
    @Override void waitOn(Object lock, long ms) throws InterruptedException { lock.wait(ms); }
    @Override void await(CountDownLatch done) throws InterruptedException { done.await(); }
    @Override <T> T result(CompletableFuture<T> future) throws InterruptedException, ExecutionException { return future.get(); }
}
