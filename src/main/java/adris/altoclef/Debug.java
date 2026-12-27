package adris.altoclef;

import dev.byakushiki.ByakushikiMod;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;

public class Debug {

    private static String botPrefix() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null && ctx.player() != null) {
            return "[" + ctx.player().getGameProfile().getName() + "] ";
        }
        return "";
    }

    public static void logInternal(String message) {
        ByakushikiMod.LOGGER.debug("[AltoClef] {}{}", botPrefix(), message);
    }

    public static void logInternal(String format, Object... args) {
        logInternal(String.format(format, args));
    }

    public static void logMessage(String message, boolean prefix) {
        ByakushikiMod.LOGGER.info("[AltoClef] {}{}", botPrefix(), message);
    }

    public static void logMessage(String message) {
        logMessage(message, true);
    }

    public static void logMessage(String format, Object... args) {
        logMessage(String.format(format, args));
    }

    public static void logWarning(String message) {
        ByakushikiMod.LOGGER.warn("[AltoClef] {}{}", botPrefix(), message);
    }

    public static void logWarning(String format, Object... args) {
        logWarning(String.format(format, args));
    }

    public static void logError(String message) {
        ByakushikiMod.LOGGER.error("[AltoClef] {}{}\n{}", botPrefix(), message, getStack(2));
    }

    public static void logError(String format, Object... args) {
        logError(String.format(format, args));
    }

    public static void logStack() {
        ByakushikiMod.LOGGER.error("[AltoClef] {}STACKTRACE:\n{}", botPrefix(), getStack(2));
    }

    private static String getStack(int toSkip) {
        StringBuilder stacktrace = new StringBuilder();
        for (StackTraceElement ste : Thread.currentThread().getStackTrace()) {
            if (toSkip-- <= 0) {
                stacktrace.append(ste.toString()).append("\n");
            }
        }
        return stacktrace.toString();
    }
}
