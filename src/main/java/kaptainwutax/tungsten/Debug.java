package kaptainwutax.tungsten;

import dev.byakushiki.ByakushikiMod;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Debug {
    private static final Map<String, Long> LAST_SHOWN = new ConcurrentHashMap<>();
    private static final long REPEAT_MUTE_MS = 5000L;

    public static void logInternal(String message) {
        ByakushikiMod.LOGGER.debug("[Tungsten] {}", message);
    }

    public static void logInternal(String format, Object... args) {
        logInternal(String.format(format, args));
    }

    private static boolean isRepeat(String message) {
        long now = System.currentTimeMillis();
        Long prev = LAST_SHOWN.put(message, now);
        if (LAST_SHOWN.size() > 256) {
            LAST_SHOWN.entrySet().removeIf(e -> now - e.getValue() > REPEAT_MUTE_MS);
        }
        return prev != null && now - prev < REPEAT_MUTE_MS;
    }

    private static String botPrefix() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null && ctx.player() != null) {
            return "[" + ctx.player().getGameProfile().getName() + "] ";
        }
        return "";
    }

    public static void logMessage(String message, boolean prefix) {
        if (isRepeat(message)) {
            logInternal("(repeat muted) {}", message);
            return;
        }
        ByakushikiMod.LOGGER.info("[Tungsten] {}{}", botPrefix(), message);
    }

    public static void logMessage(String message) {
        logMessage(message, true);
    }

    public static void logMessage(String format, Object... args) {
        logMessage(String.format(format, args));
    }

    public static void logWarning(String message) {
        if (isRepeat("WARN:" + message)) {
            return;
        }
        ByakushikiMod.LOGGER.warn("[Tungsten] {}{}", botPrefix(), message);
    }

    public static void logWarning(String format, Object... args) {
        logWarning(String.format(format, args));
    }

    public static void logError(String message) {
        ByakushikiMod.LOGGER.error("[Tungsten] {}{}", botPrefix(), message);
    }

    public static void logError(String format, Object... args) {
        logError(String.format(format, args));
    }

    public static void logStack() {
        ByakushikiMod.LOGGER.error("[Tungsten] Stacktrace", new Exception("Tungsten logStack"));
    }
}
