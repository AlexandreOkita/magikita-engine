package forge.util;

import java.util.function.IntConsumer;
import java.util.function.LongConsumer;

/** Optional bridge hook. Positive depth means the current thread is evaluating
 * a line whose game and view are restored on exit. Never infer this from the
 * absence of a GUI: an ordinary headless bridge still publishes card views. */
public final class SimMark {
    private SimMark() {}

    private static final LongConsumer UNLIMITED = size -> {};
    private static final ThreadLocal<LongConsumer> CHECK = new ThreadLocal<>();

    public static void depth(int depth) {
        depth(depth, UNLIMITED);
    }

    public static void depth(int depth, LongConsumer check) {
        if (depth > 0) CHECK.set(check);
        else CHECK.remove();
    }

    public static void checkManaExpansion(long characters) {
        LongConsumer check = CHECK.get();
        if (check != null) check.accept(characters);
    }

    private static final ThreadLocal<IntConsumer> DEPENDENCIES = new ThreadLocal<>();

    /** A rollout can nest inside another. Return the enclosing listener for its finally block. */
    public static IntConsumer dependencyListener(IntConsumer listener) {
        IntConsumer previous = DEPENDENCIES.get();
        if (listener == null) DEPENDENCIES.remove();
        else DEPENDENCIES.set(listener);
        return previous;
    }

    public static void dependencyChecks(int count) {
        IntConsumer listener = DEPENDENCIES.get();
        if (listener != null) listener.accept(count);
    }

    public static boolean active() {
        return CHECK.get() != null;
    }
}
