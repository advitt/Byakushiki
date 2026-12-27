package dev.byakushiki.tungsten;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Callable;

/**
 * Binds the active BotTungstenContext to the current thread (server tick or pathfinder worker)
 * so ported Tungsten classes remain isolated per bot without passing context into every helper.
 */
public final class TungstenRuntime {
    private static final ThreadLocal<BotTungstenContext> CURRENT = new ThreadLocal<>();

    private TungstenRuntime() {
    }

    @Nullable
    public static BotTungstenContext currentOrNull() {
        return CURRENT.get();
    }

    public static BotTungstenContext current() {
        BotTungstenContext ctx = CURRENT.get();
        if (ctx == null) {
            throw new IllegalStateException("No BotTungstenContext bound to current thread: " + Thread.currentThread().getName());
        }
        return ctx;
    }

    @Nullable
    public static BotTungstenContext push(@Nullable BotTungstenContext ctx) {
        BotTungstenContext prev = CURRENT.get();
        if (ctx == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(ctx);
        }
        return prev;
    }

    public static void pop(@Nullable BotTungstenContext prev) {
        if (prev == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(prev);
        }
    }

    public static Runnable wrap(Runnable task) {
        BotTungstenContext captured = CURRENT.get();
        if (captured == null) {
            return task;
        }
        return () -> {
            BotTungstenContext prev = push(captured);
            try {
                task.run();
            } finally {
                pop(prev);
            }
        };
    }

    public static <T> Callable<T> wrap(Callable<T> task) {
        BotTungstenContext captured = CURRENT.get();
        if (captured == null) {
            return task;
        }
        return () -> {
            BotTungstenContext prev = push(captured);
            try {
                return task.call();
            } finally {
                pop(prev);
            }
        };
    }
}
