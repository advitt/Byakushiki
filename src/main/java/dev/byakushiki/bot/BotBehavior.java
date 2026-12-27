package dev.byakushiki.bot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Distances are in blocks. The mining penalty is added to squared distance. */
public record BotBehavior(double pickupRadius, double dropPenalty, double followRadius,
                          double resumeMargin, boolean lookAtPlayer) {
    public static final BotBehavior DEFAULT = new BotBehavior(4, 10, 2, 0.75, true);
    private static BotBehavior current = DEFAULT;

    public static BotBehavior get() { return current; }

    public static void load(Path path) throws IOException {
        if (!Files.exists(path)) return;
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            props.load(reader);
        }
        String look = props.getProperty("lookAtPlayer", "true").trim();
        if (!look.equalsIgnoreCase("true") && !look.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException("Invalid lookAtPlayer");
        }
        current = new BotBehavior(
                number(props, "pickupRadius", DEFAULT.pickupRadius, 0, 12),
                number(props, "dropPenalty", DEFAULT.dropPenalty, 0, 100),
                number(props, "followRadius", DEFAULT.followRadius, 1, 8),
                number(props, "resumeMargin", DEFAULT.resumeMargin, 0, 4),
                Boolean.parseBoolean(look));
    }

    private static double number(Properties props, String key, double fallback, double min, double max) {
        double value = Double.parseDouble(props.getProperty(key, Double.toString(fallback)));
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException("Invalid " + key + ", expected " + min + ".." + max);
        }
        return value;
    }

    public boolean nearby(double distanceSquared, double dy) {
        return pickupRadius > 0 && distanceSquared <= pickupRadius * pickupRadius && Math.abs(dy) <= 1.25;
    }

    public boolean hold(double distanceSquared, double radius, boolean holding) {
        double limit = holding ? radius + resumeMargin : radius;
        return distanceSquared <= limit * limit;
    }
}
