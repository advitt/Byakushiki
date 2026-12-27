package kaptainwutax.tungsten;

import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-safe Tungsten facade delegating per-bot state to TungstenRuntime.
 */
public class TungstenMod {
    public static final String MOD_ID = "tungsten";
    public static final String NAME = "Tungsten";
    public static final Logger LOG = LoggerFactory.getLogger(NAME);

    public static Vec3d getTarget() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? new Vec3d(0.5D, 10.0D, 0.5D) : ctx.target;
    }

    public static void setTarget(Vec3d target) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.target = target;
        }
    }

    public static void markGotoTarget() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.targetIsReal = true;
        }
    }

    public static void clearGotoTarget() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.targetIsReal = false;
        }
    }

    public static boolean hasRealGotoTarget() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.targetIsReal;
    }

    public static void stopNavigation() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.stopNavigation();
        }
    }

    public static void resetAllState() {
        stopNavigation();
    }
}
