// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;

/**
 * Where a match waits, or hands work to another thread. The server runs each match's engine on a thread of its own and
 * Forge's prompts on Swing's event thread ({@link ServerThreads}). A browser runs the whole match on one thread, so a wait
 * there has to do the work it is waiting for. Waits that only happen with several people at the table, or while a bot
 * searches on another thread, never happen in a browser and stay as they are.
 */
abstract class Threads {
    private static volatile Threads current;
    static Threads current() {
        Threads threads = current;
        if (threads == null) throw new IllegalStateException("HeadlessPlatform.initialize comes first");
        return threads;
    }
    /** Once, before the first match. */
    static void use(Threads threads) { current = threads; }

    /** Work repeated until closed. */
    interface Repeating extends AutoCloseable { @Override void close(); }

    /** Runs a match's engine to the end of its game; returns at once where threads exist. */
    abstract void start(Thread engine);
    /** Whether the caller is the engine itself, and not work it handed over. */
    abstract boolean onEngine(Thread engine);
    /** Whether the caller is on the thread Forge shows its prompts from. */
    abstract boolean onUi();
    abstract void ui(Runnable task);
    /** Runs in place when the caller is already on that thread. */
    abstract void uiAndWait(Runnable task) throws Exception;
    /** Once, after a while, on no thread in particular. */
    abstract void later(long ms, Runnable task);
    abstract Repeating every(long ms, String name, Runnable task);
    abstract void sleep(long ms) throws InterruptedException;
    /** Object.wait: the caller holds the lock and checks its condition again. */
    abstract void waitOn(Object lock, long ms) throws InterruptedException;
    abstract void await(CountDownLatch done) throws InterruptedException;
    /** CompletableFuture.get. */
    abstract <T> T result(CompletableFuture<T> future) throws InterruptedException, ExecutionException;
}
