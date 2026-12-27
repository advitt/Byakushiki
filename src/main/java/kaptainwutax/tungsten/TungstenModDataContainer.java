package kaptainwutax.tungsten;

import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.path.PathExecutor;
import kaptainwutax.tungsten.path.PathFinder;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * Per-bot delegating container replacing Tungsten's global static singletons.
 */
public class TungstenModDataContainer {
    public static final boolean LOG_DEBUG_DATA = false;
    public static volatile boolean ignoreFallDamage = true;

    public static PlayerEntity getPlayer() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.player();
    }

    public static World getWorld() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.world();
    }

    public static PathExecutor getExecutor() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.executor();
    }

    public static PathFinder getPathFinder() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.pathFinder();
    }

    public static boolean isExecutorRunning() {
        PathExecutor exec = getExecutor();
        return exec != null && exec.isRunning();
    }

    public static boolean fallGuardAllowsHarmless() {
        return TungstenConfig.get().fallGuardAllowsHarmlessDrop;
    }

    public static boolean minerOwnsAim() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && System.currentTimeMillis() < ctx.minerAimUntilMs;
    }

    public static boolean minerOwnsMining() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && System.currentTimeMillis() < ctx.minerMineUntilMs;
    }

    public static boolean builderOwnsInputs() {
        PathExecutor exec = getExecutor();
        return (exec != null && exec.isPlacingNow())
                || kaptainwutax.tungsten.task.PillarTask.isActive()
                || kaptainwutax.tungsten.task.BridgeTask.isActive();
    }

    public static boolean searchIgnoresFallDamage() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        boolean relaxed = ctx != null && ctx.fallGuardRelaxed;
        boolean ignore = ctx != null ? ctx.ignoreFallDamage : ignoreFallDamage;
        return relaxed || (ignore && !TungstenConfig.get().pathAvoidsFallDamage);
    }

    public static boolean isFallGuardRelaxed() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.fallGuardRelaxed;
    }

    public static void setFallGuardRelaxed(boolean relaxed) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.fallGuardRelaxed = relaxed;
        }
    }

    public static BiConsumer<BlockPos, BlockState> getEquipToolHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.equipToolHook;
    }

    public static Runnable getEquipBlockHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.equipBlockHook;
    }

    public static Predicate<ItemStack> getCanUseScaffoldHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.canUseScaffoldHook;
    }

    public static Predicate<BlockPos> getCanBreakHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.canBreakHook;
    }

    public static Predicate<BlockPos> getCanPlaceHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.canPlaceHook;
    }

    public static ToDoubleFunction<BlockState> getBestToolSpeedHook() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.bestToolSpeedHook;
    }
}
