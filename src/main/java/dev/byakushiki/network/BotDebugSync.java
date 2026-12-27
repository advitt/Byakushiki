package dev.byakushiki.network;

import adris.altoclef.AltoClef;
import adris.altoclef.tasksystem.Task;
import adris.altoclef.tasksystem.TaskChain;
import dev.byakushiki.bot.BotManager;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.path.PathExecutor;
import kaptainwutax.tungsten.path.movements.MovementQueue;
import kaptainwutax.tungsten.task.BlockPathWalker;
import kaptainwutax.tungsten.task.BridgeTask;
import kaptainwutax.tungsten.task.FastNavigator;
import kaptainwutax.tungsten.task.PillarTask;
import kaptainwutax.tungsten.task.SlimeBounceTask;
import kaptainwutax.tungsten.task.SwimOutTask;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Periodically broadcasts active bot debug telemetry & path visualization data to real players.
 */
public final class BotDebugSync {

    private static final int SYNC_INTERVAL_TICKS = 4;
    private static final int MAX_PATH_POINTS = 128;
    private static final int MAX_BLOCK_MARKERS = 32;

    private static volatile boolean hudEnabled = true;
    private static int tickCounter = 0;
    private static boolean sentClearedAfterEmpty = false;

    private BotDebugSync() {
    }

    public static boolean isHudEnabled() {
        return hudEnabled;
    }

    public static void setHudEnabled(boolean enabled) {
        hudEnabled = enabled;
        sentClearedAfterEmpty = false;
    }

    public static void onServerEndTick(MinecraftServer server) {
        tickCounter++;
        if (tickCounter % SYNC_INTERVAL_TICKS != 0) {
            return;
        }
        Collection<BotPlayerEntity> bots = BotManager.getBots();
        if (!hudEnabled || bots.isEmpty()) {
            if (sentClearedAfterEmpty) {
                return;
            }
            sentClearedAfterEmpty = true;
            BotDebugPayload clearPayload = new BotDebugPayload(hudEnabled, Collections.emptyList());
            sendToRealPlayers(server, clearPayload);
            return;
        }
        sentClearedAfterEmpty = false;

        List<BotDebugPayload.BotSnapshot> snapshots = new ArrayList<>(bots.size());
        for (BotPlayerEntity bot : bots) {
            snapshots.add(captureSnapshot(bot));
        }
        sendToRealPlayers(server, new BotDebugPayload(true, snapshots));
    }

    private static void sendToRealPlayers(MinecraftServer server, BotDebugPayload payload) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (player instanceof BotPlayerEntity) {
                continue;
            }
            if (ServerPlayNetworking.canSend(player, BotDebugPayload.ID)) {
                ServerPlayNetworking.send(player, payload);
            }
        }
    }

    private static BotDebugPayload.BotSnapshot captureSnapshot(BotPlayerEntity bot) {
        BotTungstenContext ctx = bot.getTungstenContext();
        BotTungstenContext prev = TungstenRuntime.push(ctx);
        try {
            String driver = buildDriverSummary(ctx);
            String taskChain = "-";
            String debugState = "";

            AltoClef ac = ctx.altoClef();
            if (ac != null && ac.getTaskRunner() != null) {
                TaskChain activeChain = ac.getTaskRunner().getCurrentTaskChain();
                if (activeChain != null && !activeChain.getTasks().isEmpty()) {
                    List<Task> tasks = activeChain.getTasks();
                    StringBuilder chainSb = new StringBuilder("[").append(activeChain.getName()).append("] ");
                    int shown = 0;
                    for (int i = Math.max(0, tasks.size() - 3); i < tasks.size(); i++) {
                        if (shown++ > 0) chainSb.append(" -> ");
                        chainSb.append(compactTaskName(tasks.get(i)));
                    }
                    taskChain = truncate(chainSb.toString(), 240);
                    Task leaf = tasks.get(tasks.size() - 1);
                    String leafSummary = leaf.getDebugSummary();
                    String leafState = leaf.getDebugState();
                    if (leafState != null && !leafState.isEmpty()) {
                        debugState = leafState;
                    } else if (leafSummary != null && !leafSummary.isEmpty()) {
                        debugState = leafSummary;
                    }
                } else {
                    debugState = ac.getTaskRunner().isActive() ? "Waiting for chain" : "Idle";
                }
            } else {
                debugState = ctx.isNavigating() ? "Direct navigation" : "Idle";
            }

            Vec3d goal = FastNavigator.currentGoal();
            if (goal == null && ctx.targetIsReal) {
                goal = ctx.target;
            }
            boolean hasGoal = goal != null;

            BlockPos wp = BlockPathWalker.getCurrentWaypoint();
            boolean hasWp = BlockPathWalker.isRunning() && wp != null;

            List<BlockPos> walkerPath = captureWalkerPath();
            List<Vec3d> physicsTrail = capVecs(ctx.executor().getRemainingTrajectoryForOverlay(), MAX_PATH_POINTS);
            List<BlockPos> breakTargets = captureBreakTargets(ctx);
            List<BlockPos> placeTargets = capBlocks(ctx.executor().getPlaceQueueForOverlay(), MAX_BLOCK_MARKERS);

            return new BotDebugPayload.BotSnapshot(
                    bot.getGameProfile().getName(),
                    bot.getServerWorld().getRegistryKey().getValue().toString(),
                    bot.getX(),
                    bot.getY(),
                    bot.getZ(),
                    bot.getHealth(),
                    bot.getMaxHealth(),
                    bot.getHungerManager().getFoodLevel(),
                    truncate(driver, 120),
                    truncate(taskChain, 240),
                    truncate(debugState, 240),
                    hasGoal,
                    hasGoal ? goal.x : 0.0,
                    hasGoal ? goal.y : 0.0,
                    hasGoal ? goal.z : 0.0,
                    hasWp,
                    hasWp ? wp : BlockPos.ORIGIN,
                    walkerPath,
                    physicsTrail,
                    breakTargets,
                    placeTargets
            );
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    private static String buildDriverSummary(BotTungstenContext ctx) {
        List<String> parts = new ArrayList<>();
        PathExecutor exec = ctx.executor();
        if (exec.isMiningNow() || exec.isBreakingNow()) {
            parts.add("Break(" + exec.getBreakQueueForOverlay().size() + ")");
        }
        if (exec.isPlacingNow()) {
            parts.add("Place(" + exec.getPlaceQueueForOverlay().size() + ")");
        }
        if (exec.isRunning() && exec.pathSizeNow() > 0) {
            parts.add("Physics(" + exec.tickIndexNow() + "/" + exec.pathSizeNow() + ")");
        }
        String mq = MovementQueue.summaryForOverlay();
        if (mq != null) {
            parts.add(mq);
        }
        if (BlockPathWalker.isRunning()) {
            List<BlockPos> route = BlockPathWalker.routeForOverlay();
            if (route != null && !route.isEmpty()) {
                parts.add("Walker(" + (BlockPathWalker.waypointForOverlay() + 1) + "/" + route.size() + ")");
            } else {
                parts.add("Walker(Direct)");
            }
        }
        if (BridgeTask.isActive()) parts.add("Bridge");
        if (PillarTask.isActive()) parts.add("Pillar");
        if (SwimOutTask.isActive()) parts.add("SwimOut");
        if (SlimeBounceTask.isActive()) parts.add("Slime");
        if (ctx.pathFinder().active.get()) parts.add("A*");
        if (FastNavigator.isPlanningNow()) parts.add("FastPlan");
        if (FastNavigator.isActive() && parts.isEmpty()) parts.add("FastNav");
        return parts.isEmpty() ? "Idle" : String.join(" + ", parts);
    }

    private static List<BlockPos> captureWalkerPath() {
        List<BlockPos> mq = MovementQueue.remainingWaypointsForOverlay();
        if (mq != null && !mq.isEmpty()) {
            return capBlocks(mq, MAX_PATH_POINTS);
        }
        List<BlockPos> route = BlockPathWalker.routeForOverlay();
        if (route != null && !route.isEmpty()) {
            int idx = Math.max(0, Math.min(BlockPathWalker.waypointForOverlay(), route.size() - 1));
            return capBlocks(route.subList(idx, route.size()), MAX_PATH_POINTS);
        }
        List<BlockPos> nextLeg = FastNavigator.currentNextLegForOverlay();
        if (!nextLeg.isEmpty()) {
            return capBlocks(nextLeg, MAX_PATH_POINTS);
        }
        return Collections.emptyList();
    }

    private static List<BlockPos> captureBreakTargets(BotTungstenContext ctx) {
        Set<BlockPos> unique = new LinkedHashSet<>();
        unique.addAll(ctx.executor().getBreakQueueForOverlay());
        unique.addAll(FastNavigator.currentBreakCellsForOverlay());
        return capBlocks(new ArrayList<>(unique), MAX_BLOCK_MARKERS);
    }

    private static List<BlockPos> capBlocks(List<BlockPos> src, int max) {
        if (src == null || src.isEmpty()) return Collections.emptyList();
        if (src.size() <= max) return new ArrayList<>(src);
        return new ArrayList<>(src.subList(0, max));
    }

    private static List<Vec3d> capVecs(List<Vec3d> src, int max) {
        if (src == null || src.isEmpty()) return Collections.emptyList();
        if (src.size() <= max) return new ArrayList<>(src);
        return new ArrayList<>(src.subList(0, max));
    }

    private static String compactTaskName(Task task) {
        String name = task.getClass().getSimpleName();
        if (name.endsWith("Task") && name.length() > 4) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }
}
