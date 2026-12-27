package kaptainwutax.tungsten.task;

import kaptainwutax.tungsten.path.WalkingView;
import java.util.List;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenMod;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.path.fast.FastPlanner;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/**
 * Pipelined navigation: walk the current leg while the NEXT leg is already being
 * planned from the point where this one ENDS.
 *
 * The point is that the computation overlaps with the movement. The old flow
 * computed a whole physics path first and only then moved, so the bot stood
 * still while the machine thought (measured: 3.6 s to first step, and the search
 * deliberately slept while the executor walked). Here the first cheap leg starts
 * the bot in ~0.2 s, and every following leg is planned from the FUTURE position
 * (the tail of the leg being walked), so by the time the walker gets there the
 * continuation is ready and the hand-off costs nothing.
 *
 * Parkour is preserved: a waypoint the planner flagged {@code needsPhysics} (a
 * real gap jump) ends the walked leg, and the physics engine is asked for that
 * piece — the walker never sprints into a jump it cannot do.
 *
 * Toggle: TungstenConfig.fastBlockFirst (default true).
 */
public final class FastNavigator {

    /** How far ahead one leg reaches before we re-plan (blocks, approx). */
    private static final int LEG_LENGTH = 32;
    /** Arrived-at-goal tolerance. Public: Py4jEntryPoint.pathStatus() reads this directly so its
     *  own "arrived" field can never drift from the engine's actual arrival threshold again (it
     *  used to hardcode a stricter 1.5, which left pathStatus reporting arrived=false forever on
     *  any goto FastNavigator had already completed and stopped between 1.5 and 2.0 blocks out —
     *  reproduced live 2026-09-01, see TODOS.md). */
    public static final double ARRIVE_DIST = 2.0;
    /** Bail if the bot stops making progress for this many ticks. */
    private static final int STALL_TICKS = 60;
    /**
     * How much closer to the goal an INCOMPLETE plan must get us before it is
     * worth walking. This is what separates "the budget ran out on a long route"
     * (the plan still marches tens of blocks toward the goal — walk it) from
     * "walking cannot solve this at all" (a slime drop-bounce, a parkour gap:
     * the plan dead-ends within a couple of blocks — stand down and let the
     * physics engine, already searching in parallel, own the route).
     * Both cases are stand-proven: judging by waypoint COUNT instead broke the
     * bench (19.2s vs 16.4s baritone) while judging by progress keeps both the
     * slime course and the speed win.
     */
    private static final double MIN_PARTIAL_PROGRESS = 4.0;

    public static final class State {
        public volatile boolean active = false;
        public final java.util.concurrent.atomic.AtomicLong planGeneration =
                new java.util.concurrent.atomic.AtomicLong();
        public Vec3d goal = null;
        public BlockPos exactCell = null;
        public boolean exactFromDrive = false;
        public volatile List<BlockPos> nextLeg = null;
        public volatile BlockPos nextPhysicsTarget = null;
        public volatile BlockPos pendingPhysicsTarget = null;
        public volatile boolean awaitingPhysics = false;
        public volatile boolean pendingGiveUp = false;
        public volatile BlockPos pendingCrossing = null;
        public volatile boolean planning = false;
        public BlockPos legTail = null;
        public int stallTicks = 0;
        public int tickLog = 0;
        public double lastDist = Double.MAX_VALUE;
        public volatile boolean budgetBoostNext = false;
        public volatile boolean budgetBoostedThisRoute = false;
        public Vec3d physicsHandoffFrom = null;
        public BlockPos physicsHandoffTarget = null;
        public int physicsFailStreak = 0;
        public BlockPos physicsRefusedTarget = null;
        public long physicsRefusedAtMs = 0;
        public BlockPos lastPhysicsFailCell = null;
        public int physicsToCellAttempts = 0;
        public String startedFor = "-";
        public volatile BlockPos reachBlock = null;
        public volatile List<BlockPos> nextBreakCells = null;
        public volatile List<BlockPos> pendingBreakCells = null;
        public volatile boolean awaitingBreak = false;
        public volatile BlockPos nextBreakStand = null;
        public volatile BlockPos pendingBreakStand = null;
        public int centerTicks = 0;
        public long digStartMs = 0, digDoneMs = 0;
        public int pillarSteerTicks = 0;
        public volatile BlockPos stallReplanCell = null;
        public int handoffSettleTicks = 0;
        public volatile java.util.function.Predicate<BlockPos> arrivalTest = null;
        public volatile FastPlanner.CellHeuristic nearestHeuristic = null;
        public Object nearestOwner = null;
        public volatile boolean searchForArrival = false;
        public volatile boolean nextLegBridge = false;
        public volatile boolean nextLegMovement = false;
        public double lastBodyX = Double.NaN, lastBodyZ = Double.NaN;
        public int stillTicks = 0;
        public final java.util.List<long[]> refusedJumpEdges = new java.util.ArrayList<>();
    }

    private static State st() {
        return TungstenRuntime.current().navigatorState();
    }

    private static State stOrNull() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.navigatorState();
    }

    /** Completed calculations applied to the live route, or discarded after cancellation. */
    public static volatile int navPlansApplied, navPlansDiscarded;
    /** G49: partials walked because they were long enough, and routes given up because a goal
     *  below had no partial at all. Read navPartial=walked/noneBelow. */
    public static volatile int navPartialWalked, navNoPartialBelow;

    /** Height a plain jump clears; above this only pillaring gets the bot up. */
    private static double PlayerFitJumpHeight() {
        return kaptainwutax.tungsten.helpers.PlayerFit.JUMP_HEIGHT;
    }

    private FastNavigator() {}

    /** Water in the feet cell AND the one above: a column there is something to swim up in.
     *  baritone's MovementPillar condition for "ascend by swimming" (MovementPillar.java:86-90). */
    private static boolean inWaterColumn(net.minecraft.world.WorldView world, PlayerEntity player) {
        BlockPos feet = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
        return world.getFluidState(feet).isIn(net.minecraft.registry.tag.FluidTags.WATER)
                && world.getFluidState(feet.up()).isIn(net.minecraft.registry.tag.FluidTags.WATER);
    }

    /** Releasing input does not remove momentum. Do not finish an exact goal if
     * vanilla ground drag will carry the body into the next cell after release.
     * Summing v + v*drag + ... also covers slippery supporting blocks.
     */
    private static boolean coastStaysInCell(PlayerEntity player, BlockPos cell) {
        if (!player.isOnGround()) return true;
        BlockPos support = ((kaptainwutax.tungsten.mixin.AccessorEntity) player).tungsten$getVelocityAffectingPos();
        double drag = player.getWorld().getBlockState(support).getBlock().getSlipperiness() * 0.91F;
        if (drag >= 1.0) return player.getVelocity().horizontalLengthSquared() == 0.0;
        double x = player.getX() + player.getVelocity().x / (1.0 - drag);
        double z = player.getZ() + player.getVelocity().z / (1.0 - drag);
        return Math.floor(x) == cell.getX() && Math.floor(z) == cell.getZ();
    }

    public static boolean isActive() {
        State s = stOrNull();
        return s != null && s.active;
    }

    /** Walk until standing IN {@code cell} — baritone's GoalBlock. For callers that need a
     *  position rather than a neighbourhood, such as the builder standing where it will pillar. */
    public static void startExact(BlockPos cell) {
        startWithGoal(new Vec3d(cell.getX() + 0.5, cell.getY(), cell.getZ() + 0.5),
                null, cell, null, false);
    }

    /** G55: the drive's version of {@link #startExact} -- a block goal whose cell is solid is
     *  DUG INTO (baritone's GoalBlock), so the planner completes only on the exact cell and the
     *  arrival test is the exact cell too. */
    public static void startExactForDrive(BlockPos cell) {
        startWithGoal(new Vec3d(cell.getX() + 0.5, cell.getY(), cell.getZ() + 0.5),
                null, cell, null, true);
    }

    /** The exact cell the DRIVE armed this run for, or null (builder cells are not reported). */
    public static BlockPos driveExactCell() {
        State s = stOrNull();
        return s != null && s.active && s.exactFromDrive ? s.exactCell : null;
    }

    public static volatile int navStartFromSupport;
    public static volatile int navCeilingMined, navCeilingRefused;
    public static volatile int navFeetCleared, navFeetRefused;
    public static volatile int navBudgetBoosted;

    private static final long PHYSICS_PRIMARY_MS = 500L;
    private static final long PHYSICS_FAILURE_MS = 2000L;
    private static final long PHYSICS_REFUSAL_MS = 60_000L;
    private static final int MAX_REFUSED_PHYSICS_RETRIES = 6;
    public static volatile int navPhysicsFailed, navPhysicsGaveUp;

    private static boolean physicsRefusedRecently(State s, BlockPos cell) {
        return cell != null && s.physicsRefusedTarget != null && s.physicsRefusedTarget.equals(cell)
                && System.currentTimeMillis() - s.physicsRefusedAtMs < PHYSICS_REFUSAL_MS;
    }

    public static BlockPos supportedFeet(PlayerEntity player) {
        BlockPos centre = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
        if (!TungstenConfig.get().planFromSupportedCell || !player.isOnGround()) return centre;
        var world = player.getWorld();
        BlockPos under = centre.down();
        if (!world.getBlockState(under).getCollisionShape(world, under).isEmpty()) return centre;
        net.minecraft.util.math.Box box = player.getBoundingBox();
        double[][] corners = {
            {box.minX + 0.01, box.minZ + 0.01}, {box.minX + 0.01, box.maxZ - 0.01},
            {box.maxX - 0.01, box.minZ + 0.01}, {box.maxX - 0.01, box.maxZ - 0.01},
        };
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (double[] c : corners) {
            BlockPos cell = new BlockPos(net.minecraft.util.math.MathHelper.floor(c[0]), centre.getY(),
                    net.minecraft.util.math.MathHelper.floor(c[1]));
            if (cell.equals(centre)) continue;
            BlockPos b = cell.down();
            if (world.getBlockState(b).getCollisionShape(world, b).isEmpty()) continue;
            double dx = cell.getX() + 0.5 - player.getX(), dz = cell.getZ() + 0.5 - player.getZ();
            double d = dx * dx + dz * dz;
            if (d < bestD) { bestD = d; best = cell; }
        }
        if (best == null) return centre;
        navStartFromSupport++;
        return best;
    }

    /** The goal description captured when {@link #start} was last called. */
    public static String startedFor() {
        State s = stOrNull();
        return s == null ? "-" : s.startedFor;
    }

    private static final int CENTER_TICKS_MAX = 80;
    public static volatile int navBreakCentered, navBreakCenterTimeout;
    public static volatile int navBreakStarted, navBreakTooFar, navBreakResumed;
    public static volatile long navDigMsSum, navDigResumeMsSum;
    public static volatile int navDigN;
    public static volatile int navPillarRuns;
    public static volatile int navPillarSteered;
    public static volatile int navTowerRefusedBelow;
    public static volatile int navWetLegQueued, navWetLegRefused;
    public static volatile int navStallReplans, navStallGaveUp;
    public static volatile int navHandoffSettled, navHandoffSettleTimeout;
    public static volatile int navTowerAllowedFarGoal;
    public static volatile int navPartialBuildWalked;
    private static final double HANDOFF_REST_SPEED = 0.02;
    private static final int HANDOFF_SETTLE_MAX_TICKS = 20;

    /** Every movement key up, so the body coasts to rest on friction alone (G91). */
    private static void releaseMovementKeys() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.input().clearMovement();
        }
    }

    public static boolean ownsBreakRun() {
        State s = stOrNull();
        return s != null && s.active && s.awaitingBreak;
    }

    /** Feet in the cell and within 0.3 of its centre horizontally. */
    private static boolean centeredOn(PlayerEntity player, BlockPos cell) {
        BlockPos feet = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
        if (!feet.equals(cell)) return false;
        double dx = cell.getX() + 0.5 - player.getX(), dz = cell.getZ() + 0.5 - player.getZ();
        return dx * dx + dz * dz < 0.3 * 0.3;
    }

    /** Face the cell's centre (mouse pipeline, no gaze teleport) and walk to it, sneaking for
     *  the last block so the body cannot overshoot an edge. */
    private static void steerTo(PlayerEntity player, BlockPos cell) {
        double dx = cell.getX() + 0.5 - player.getX(), dz = cell.getZ() + 0.5 - player.getZ();
        float yaw = (float) Math.toDegrees(-Math.atan2(dx, dz));
        kaptainwutax.tungsten.util.WindMouseRotation.get().setTarget(yaw,
                WalkingView.level(player));
        BotInputController ic = TungstenRuntime.current().input();
        float err = Math.abs(net.minecraft.util.math.MathHelper.wrapDegrees(yaw - player.getYaw()));
        ic.setForward(err < 25f);
        ic.setSneak(dx * dx + dz * dz < 1.0);
        ic.setSprint(false);
    }

    private static void releaseSteer() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return;
        ctx.input().setForward(false);
        ctx.input().setSneak(false);
    }

    public static BlockPos reachBlock() {
        State s = stOrNull();
        return s == null ? null : s.reachBlock;
    }

    private static boolean reachArrived(PlayerEntity player, BlockPos block) {
        BlockPos feet = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
        return FastPlanner.reachGoalSatisfied(player.getWorld(), feet.getX(), feet.getY(),
                feet.getZ(), block);
    }

    public static void start(Vec3d target, BlockPos block) {
        startWithGoal(target, block, null, null, false);
    }

    public static void start(Vec3d target, java.util.function.Predicate<BlockPos> reached) {
        startWithGoal(target, null, null, reached, false);
    }

    public static volatile int navArrivalRefusedByGoal;

    public static void start(Vec3d target) {
        startWithGoal(target, null, null, null, false);
    }

    public static void startNearest(java.util.function.Predicate<BlockPos> reached) {
        startNearest(reached, null);
    }

    public static void startNearest(java.util.function.Predicate<BlockPos> reached,
                                    FastPlanner.CellHeuristic heuristic) {
        startNearest(reached, heuristic, reached);
    }

    public static void startNearest(java.util.function.Predicate<BlockPos> reached,
                                    FastPlanner.CellHeuristic heuristic, Object owner) {
        PlayerEntity player = TungstenModDataContainer.getPlayer();
        if (player == null) return;
        java.util.Objects.requireNonNull(reached, "reached");
        java.util.Objects.requireNonNull(owner, "owner");
        State s = st();
        s.nearestHeuristic = heuristic;
        startWithGoal(player.getPos(), null, null, reached, false, true);
        s.nearestOwner = owner;
    }

    public static boolean isNearestSearch() {
        State s = stOrNull();
        return s != null && s.active && s.searchForArrival;
    }

    public static boolean isNearestSearch(Object owner) {
        State s = stOrNull();
        return s != null && s.active && s.searchForArrival && s.nearestOwner == owner;
    }
    public static volatile int nearestPartialWalked, nearestPartialNoProgress;

    private static void startWithGoal(Vec3d target, BlockPos reach, BlockPos exactGoal,
                                      java.util.function.Predicate<BlockPos> reached,
                                      boolean fromDrive) {
        startWithGoal(target, reach, exactGoal, reached, fromDrive, false);
    }

    private static void startWithGoal(Vec3d target, BlockPos reach, BlockPos exactGoal,
                                      java.util.function.Predicate<BlockPos> reached,
                                      boolean fromDrive, boolean nearest) {
        State s = st();
        stop();
        s.searchForArrival = nearest;
        if (!nearest) s.nearestHeuristic = null;
        s.reachBlock = reach;
        s.exactCell = exactGoal;
        s.arrivalTest = reached;
        s.exactFromDrive = fromDrive;
        s.startedFor = kaptainwutax.tungsten.combat.CombatTrace.hostGoal;
        s.goal = target;
        s.active = true;
        s.stallTicks = 0;
        s.lastDist = Double.MAX_VALUE;
        PlayerEntity player = TungstenModDataContainer.getPlayer();
        planAhead(player != null
                ? player.getBlockPos() : BlockPos.ofFloored(target));
    }

    public static String goalDescription() {
        State s = stOrNull();
        Vec3d g = s == null ? null : s.goal;
        return g == null ? "-" : String.format("(%.1f,%.1f,%.1f)", g.x, g.y, g.z);
    }

    public static Vec3d currentGoal() {
        State s = stOrNull();
        return s != null && s.active ? s.goal : null;
    }

    public static BlockPos currentReachBlock() {
        State s = stOrNull();
        return s != null && s.active ? s.reachBlock : null;
    }

    public static boolean isPlanningNow() {
        State s = stOrNull();
        return s != null && s.active && s.planning;
    }

    public static List<BlockPos> currentBreakCellsForOverlay() {
        State s = stOrNull();
        if (s == null || !s.active) return java.util.Collections.emptyList();
        List<BlockPos> out = new java.util.ArrayList<>();
        if (s.pendingBreakCells != null) out.addAll(s.pendingBreakCells);
        if (s.nextBreakCells != null) out.addAll(s.nextBreakCells);
        return out;
    }

    public static List<BlockPos> currentNextLegForOverlay() {
        State s = stOrNull();
        if (s == null || !s.active || s.nextLeg == null) return java.util.Collections.emptyList();
        return new java.util.ArrayList<>(s.nextLeg);
    }

    public static boolean hasExactCell() {
        State s = stOrNull();
        return s != null && s.active && s.exactCell != null && !s.exactFromDrive;
    }

    public static void stop() {
        State s = stOrNull();
        if (s == null) return;
        s.planGeneration.incrementAndGet();
        s.planning = false;
        s.active = false;
        s.goal = null;
        s.exactCell = null;
        s.exactFromDrive = false;
        s.arrivalTest = null;
        s.searchForArrival = false;
        s.nearestOwner = null;
        s.pendingGiveUp = false;
        s.budgetBoostNext = false;
        s.budgetBoostedThisRoute = false;
        if (s.pillarSteerTicks > 0) releaseSteer();
        s.pillarSteerTicks = 0;
        s.handoffSettleTicks = 0;
        s.reachBlock = null;
        s.nextBreakCells = null;
        s.pendingBreakCells = null;
        s.awaitingBreak = false;
        s.nextBreakStand = null;
        s.pendingBreakStand = null;
        if (s.centerTicks > 0) releaseSteer();
        s.centerTicks = 0;
        s.stallReplanCell = null;
        s.nextLeg = null;
        s.legTail = null;
        s.nextPhysicsTarget = null;
        s.pendingPhysicsTarget = null;
        s.pendingCrossing = null;
        s.awaitingPhysics = false;
        s.physicsHandoffFrom = null;
        s.physicsHandoffTarget = null;
        s.physicsFailStreak = 0;
        s.physicsRefusedTarget = null;
        s.physicsRefusedAtMs = 0L;
        s.lastPhysicsFailCell = null;
        s.physicsToCellAttempts = 0;
        s.refusedJumpEdges.clear();
        s.nextLegMovement = false;
        kaptainwutax.tungsten.path.movements.MovementQueue.stop();
        var ex = TungstenModDataContainer.getExecutor();
        if (ex != null && (ex.isBreakingNow() || ex.isPlacingNow() || ex.isRunning())) {
            ex.cancelBlockWork();
            ex.stop = true;
        }
        kaptainwutax.tungsten.TungstenModRenderContainer.PLACE_PLAN.clear();
        kaptainwutax.tungsten.TungstenModRenderContainer.BREAK_PLAN.clear();
    }

    /** Ticked from the client mixin alongside the other tungsten tasks. */
    public static void tick(PlayerEntity player) {
        State s = stOrNull();
        if (s == null || !s.active || player == null || s.goal == null) return;
        if (s.pendingGiveUp) {
            s.pendingGiveUp = false;
            navStallGaveUp++;
            BlockPathWalker.stop();
            stop();
            return;
        }

        double dist = player.getPos().distanceTo(s.goal);
        double goalRise = s.goal.y - player.getY();
        BlockPos reach = s.reachBlock;
        var worldA = TungstenModDataContainer.getWorld();
        boolean goalWet = worldA != null
                && !worldA.getFluidState(BlockPos.ofFloored(s.goal)).isEmpty();
        boolean settledBody = !TungstenConfig.get().arrivalNeedsSettledBody
                || ((player.isOnGround() || (player.isTouchingWater() && goalWet) || player.isClimbing())
                    && player.getVelocity().horizontalLengthSquared() < 0.05
                    && kaptainwutax.tungsten.path.movements.MovementQueue.safeToCancel());
        boolean sphereArrived = dist <= ARRIVE_DIST && goalRise < 1.0 && settledBody;
        java.util.function.Predicate<BlockPos> goalTest = s.arrivalTest;
        boolean arrived = s.exactCell != null
                ? (settledBody && kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player).equals(s.exactCell)
                    && (!TungstenConfig.get().arrivalNeedsSettledBody || coastStaysInCell(player, s.exactCell)))
                : reach != null
                    ? (settledBody && reachArrived(player, reach))
                    : goalTest != null
                        ? (settledBody && goalTest.test(
                                kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player)))
                        : sphereArrived;
        if (!arrived && goalTest != null && sphereArrived) navArrivalRefusedByGoal++;
        if (arrived) {
            Debug.logMessage("FastNavigator: arrived (" + String.format("%.1f", dist) + ")");
            BlockPathWalker.stop();
            if (TungstenConfig.get().arrivalNeedsSettledBody) {
                var exA = TungstenModDataContainer.getExecutor();
                if (exA != null && exA.isRunning() && exA.breakQueue == null && exA.placeQueue == null) {
                    exA.stop = true;
                }
            }
            TungstenMod.clearGotoTarget();
            stop();
            return;
        }

        var exec = TungstenModDataContainer.getExecutor();
        boolean building = (exec != null && (exec.placeQueue != null || exec.breakQueue != null))
                || kaptainwutax.tungsten.path.movements.MovementQueue.isRunning()
                || kaptainwutax.tungsten.task.PillarTask.isActive()
                || kaptainwutax.tungsten.task.SwimOutTask.isActive()
                || (s.awaitingPhysics
                        && (TungstenModDataContainer.getPathFinder().active.get()
                            || TungstenModDataContainer.isExecutorRunning()));
        boolean bodyMoved = true;
        if (TungstenConfig.get().stallWatchdogNeedsMotion) {
            double px = player.getPos().x;
            double pz = player.getPos().z;
            if (Math.abs(px - s.lastBodyX) < 0.05 && Math.abs(pz - s.lastBodyZ) < 0.05) {
                bodyMoved = ++s.stillTicks <= STILL_LIMIT;
            } else {
                s.stillTicks = 0;
                s.lastBodyX = px;
                s.lastBodyZ = pz;
            }
            if (building && !bodyMoved) {
                navWatchdogUngagged++;
                building = false;
            }
        }
        if (building) {
            s.stallTicks = 0;
        } else if (dist < s.lastDist - 0.25) {
            s.lastDist = dist;
            s.stallTicks = 0;
        } else if (++s.stallTicks > STALL_TICKS) {
            BlockPos here = player.getBlockPos();
            if (s.stallReplanCell == null || !s.stallReplanCell.equals(here)) {
                s.stallReplanCell = here;
                s.stallTicks = 0;
                navStallReplans++;
                Debug.logMessage(String.format(
                        java.util.Locale.ROOT,
                        "FastNavigator: no progress at %s (pos=(%.2f,%.2f,%.2f) goal=(%.2f,%.2f,%.2f) dist=%.2f rise=%.2f ground=%b velH2=%.4f walker=%b) — re-planning from here",
                        here.toShortString(), player.getX(), player.getY(), player.getZ(),
                        s.goal.x, s.goal.y, s.goal.z, dist, goalRise,
                        player.isOnGround(), player.getVelocity().horizontalLengthSquared(),
                        BlockPathWalker.isRunning()));
                BlockPathWalker.stop();
                kaptainwutax.tungsten.path.movements.MovementQueue.stop();
                s.nextLeg = null; s.legTail = null;
                s.nextPhysicsTarget = null; s.pendingPhysicsTarget = null;
                s.nextBreakCells = null; s.pendingBreakCells = null;
                s.nextBreakStand = null; s.pendingBreakStand = null;
                if (s.centerTicks > 0) releaseSteer();
                s.centerTicks = 0;
                s.awaitingPhysics = false; s.awaitingBreak = false;
                planAhead(here);
                return;
            }
            navStallGaveUp++;
            Debug.logWarning("FastNavigator: no progress at " + here.toShortString()
                    + " after a re-plan — goal unreachable from here, giving the route up");
            BlockPathWalker.stop();
            stop();
            return;
        }

        if (TungstenConfig.get().verboseDebugLogging && (s.tickLog++ % 20) == 0) {
            Debug.logMessage(String.format(
                    "NAVSTATE walker=%b awaiting=%b pending=%s next=%s planning=%b pfActive=%b exec=%b",
                    BlockPathWalker.isRunning(), s.awaitingPhysics,
                    s.pendingPhysicsTarget == null ? "-" : "set",
                    s.nextPhysicsTarget == null ? "-" : "set", s.planning,
                    TungstenModDataContainer.getPathFinder().active.get(),
                    TungstenModDataContainer.isExecutorRunning()));
        }

        if (kaptainwutax.tungsten.path.movements.MovementQueue.isRunning()) return;

        if (BlockPathWalker.isRunning()) {
            if (s.nextLeg == null && s.pendingPhysicsTarget == null
                    && !s.planning && s.legTail != null) {
                planAhead(s.legTail);
            }
            return;
        }

        if (kaptainwutax.tungsten.task.BridgeTask.isActive()) return;
        if (kaptainwutax.tungsten.task.PillarTask.isActive()
                || kaptainwutax.tungsten.task.SwimOutTask.isActive()) return;

        var exB = TungstenModDataContainer.getExecutor();
        if (s.awaitingBreak) {
            if (exB != null && exB.breakQueue != null) return;
            s.awaitingBreak = false;
            s.legTail = null;
            navBreakResumed++;
            s.digDoneMs = System.currentTimeMillis();
            planAhead(player.getBlockPos());
            return;
        }
        if (s.pendingBreakCells != null && !BlockPathWalker.isRunning()
                && !kaptainwutax.tungsten.path.movements.MovementQueue.isRunning()) {
            BlockPos stand = s.pendingBreakStand;
            if (stand != null && !centeredOn(player, stand)) {
                if (++s.centerTicks <= CENTER_TICKS_MAX) {
                    steerTo(player, stand);
                    return;
                }
                navBreakCenterTimeout++;
            } else if (stand != null) {
                navBreakCentered++;
            }
            releaseSteer();
            s.centerTicks = 0;
            s.pendingBreakStand = null;
            List<BlockPos> cells = s.pendingBreakCells;
            s.pendingBreakCells = null;
            double dig = player.getEyePos().distanceTo(Vec3d.ofCenter(cells.get(0)));
            if (exB != null && dig < 4.5) {
                navBreakStarted++;
                Debug.logMessage("FastNavigator: at the dig — mining " + cells.size()
                        + " block(s) at " + cells.get(0).toShortString());
                BlockPathWalker.stop();
                s.nextLeg = null;
                exB.stop = false;
                exB.startBreaking(cells);
                s.awaitingBreak = true;
                s.digStartMs = System.currentTimeMillis();
                return;
            }
            navBreakTooFar++;
            s.pendingPhysicsTarget = BlockPos.ofFloored(s.goal);
        }

        if (s.awaitingPhysics) {
            if (TungstenModDataContainer.getPathFinder().active.get()
                    || TungstenModDataContainer.isExecutorRunning()) {
                return;
            }
            s.awaitingPhysics = false;
            s.legTail = null;
            if (s.physicsHandoffTarget != null && s.physicsHandoffFrom != null) {
                Vec3d now = player.getPos();
                Vec3d tc = Vec3d.ofBottomCenter(s.physicsHandoffTarget);
                boolean progressed = now.distanceTo(s.physicsHandoffFrom) >= 1.0
                        || now.distanceTo(tc) < s.physicsHandoffFrom.distanceTo(tc) - 0.5;
                if (progressed) {
                    s.physicsFailStreak = 0;
                } else {
                    navPhysicsFailed++;
                    s.physicsFailStreak++;
                    if (s.physicsFailStreak >= 2) {
                        BlockPos fromCell = BlockPos.ofFloored(s.physicsHandoffFrom);
                        BlockPos actualCell = supportedFeet(player);
                        BlockPos toCell = s.physicsHandoffTarget;
                        if (toCell.equals(s.lastPhysicsFailCell)) {
                            s.physicsToCellAttempts++;
                        } else {
                            s.lastPhysicsFailCell = toCell;
                            s.physicsToCellAttempts = 1;
                        }
                        if (s.physicsToCellAttempts < 2 && s.refusedJumpEdges.size() < MAX_REFUSED_PHYSICS_RETRIES) {
                            s.refusedJumpEdges.add(new long[]{fromCell.asLong(), toCell.asLong()});
                            if (actualCell != null && !actualCell.equals(fromCell)) {
                                s.refusedJumpEdges.add(new long[]{actualCell.asLong(), toCell.asLong()});
                            }
                            Debug.logWarning(String.format(
                                    "FastNavigator: physics found no way to %s from (%.1f,%.1f,%.1f) in %d ms and again in %d ms — blacklisting edge and replanning",
                                    toCell.toShortString(), s.physicsHandoffFrom.x, s.physicsHandoffFrom.y,
                                    s.physicsHandoffFrom.z, PHYSICS_PRIMARY_MS, PHYSICS_FAILURE_MS));
                            s.physicsFailStreak = 0;
                            s.physicsHandoffTarget = null;
                            s.pendingPhysicsTarget = null;
                            s.nextLeg = null;
                            s.legTail = null;
                            s.nextPhysicsTarget = null;
                            planAhead(player.getBlockPos());
                            return;
                        }
                        navPhysicsGaveUp++;
                        s.physicsRefusedTarget = toCell;
                        s.physicsRefusedAtMs = System.currentTimeMillis();
                        Debug.logWarning(String.format(
                                "FastNavigator: physics found no way to %s from (%.1f,%.1f,%.1f) in %d ms and again in %d ms — giving the route up",
                                toCell.toShortString(), s.physicsHandoffFrom.x, s.physicsHandoffFrom.y,
                                s.physicsHandoffFrom.z, PHYSICS_PRIMARY_MS, PHYSICS_FAILURE_MS));
                        s.physicsFailStreak = 0;
                        s.physicsHandoffTarget = null;
                        s.pendingGiveUp = true;
                        return;
                    }
                    Debug.logMessage(String.format(
                            "FastNavigator: physics found no way to %s in %d ms — once more with %d ms",
                            s.physicsHandoffTarget.toShortString(), PHYSICS_PRIMARY_MS, PHYSICS_FAILURE_MS));
                }
            }
            planAhead(player.getBlockPos());
            return;
        }

        BlockPos jump = s.pendingPhysicsTarget;
        if (jump != null) {
            Vec3d here = player.getPos();
            double horiz = Math.hypot((jump.getX() + 0.5) - here.x, (jump.getZ() + 0.5) - here.z);
            double rise = (jump.getY() + 0.5) - here.y;
            if (horiz < 1.5 && Math.abs(rise) < 1.0) {
                s.pendingPhysicsTarget = null;
                jump = null;
            }
        }
        if (jump != null) {
            if (TungstenModDataContainer.getPathFinder().active.get()
                    || TungstenModDataContainer.isExecutorRunning()) {
                return;
            }
            {
                Vec3d hereP = player.getPos();
                double riseP = (jump.getY() + 0.5) - hereP.y;
                double horizP = Math.hypot(jump.getX() + 0.5 - hereP.x, jump.getZ() + 0.5 - hereP.z);
                if (riseP > PlayerFitJumpHeight() && horizP < 2.5 && TungstenConfig.get().planPlaceMoves
                        && TungstenConfig.get().pillarInPlannedColumn
                        && !kaptainwutax.tungsten.task.PillarTask.isActive()
                        && !player.isTouchingWater()
                        && FastPlanner.countPlaceable(player) > 0) {
                    BlockPos column = new BlockPos(jump.getX(), player.getBlockPos().getY(), jump.getZ());
                    if (!centeredOn(player, column)) {
                        if (++s.pillarSteerTicks <= 80) {
                            steerTo(player, column);
                            return;
                        }
                    } else if (s.pillarSteerTicks > 0) {
                        navPillarSteered++;
                    }
                    releaseSteer();
                    s.pillarSteerTicks = 0;
                }
            }
            s.pendingPhysicsTarget = null;
            var world = TungstenModDataContainer.getWorld();
            if (world != null) {
                if (TungstenConfig.get().verboseDebugLogging) {
                    double dRise = (jump.getY() + 0.5) - player.getPos().y;
                    double dHoriz = Math.hypot(jump.getX() + 0.5 - player.getPos().x,
                                               jump.getZ() + 0.5 - player.getPos().z);
                    Debug.logMessage(String.format(
                            "HANDOFF target=(%d,%d,%d) rise=%.2f horiz=%.2f planPlace=%b",
                            jump.getX(), jump.getY(), jump.getZ(), dRise, dHoriz,
                            TungstenConfig.get().planPlaceMoves));
                }
                double rise = (jump.getY() + 0.5) - player.getPos().y;
                double horiz = Math.hypot(jump.getX() + 0.5 - player.getPos().x,
                                          jump.getZ() + 0.5 - player.getPos().z);
                boolean canPillar = player.isTouchingWater()
                        || FastPlanner.countPlaceable(player) > 0;
                double goalHoriz = s.goal == null ? 0.0
                        : Math.hypot(s.goal.x - player.getX(), s.goal.z - player.getZ());
                if (TungstenConfig.get().noTowerWhenGoalIsBelow && s.goal != null
                        && s.goal.y < player.getY() - 2.0
                        && jump.getY() > player.getBlockPos().getY() + 2
                        && goalHoriz > TungstenConfig.get().noTowerWhenGoalIsBelowRadius) {
                    navTowerAllowedFarGoal++;
                }
                if (TungstenConfig.get().noTowerWhenGoalIsBelow && s.goal != null
                        && s.goal.y < player.getY() - 2.0
                        && jump.getY() > player.getBlockPos().getY() + 2
                        && goalHoriz <= TungstenConfig.get().noTowerWhenGoalIsBelowRadius) {
                    Debug.logWarning(String.format(
                            "Wall too high to jump, but the goal is %.0f below — not towering up",
                            player.getY() - s.goal.y));
                    navTowerRefusedBelow++;
                    s.pendingGiveUp = true;
                    return;
                }
                if (canPillar && !player.isTouchingWater()
                        && kaptainwutax.tungsten.task.PillarTask.refusedRecently(
                                kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player))) {
                    Debug.logWarning("Wall too high to jump and this column has already refused a tower"
                            + " — giving the route up");
                    kaptainwutax.tungsten.task.PillarTask.pillarColumnRefused++;
                    s.pendingGiveUp = true;
                    return;
                }
                if (rise > PlayerFitJumpHeight() && horiz < 2.5 && TungstenConfig.get().planPlaceMoves
                        && canPillar && !player.isTouchingWater()
                        && !kaptainwutax.tungsten.task.PillarTask.isActive()) {
                    BlockPos feetC = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
                    var fst = world.getBlockState(feetC);
                    if (!fst.isAir() && !fst.isReplaceable()
                            && !fst.getCollisionShape(world, feetC).isEmpty() && !player.isClimbing()) {
                        if (!kaptainwutax.tungsten.path.BreakRules.canBreak(world, feetC, fst)) {
                            Debug.logWarning("Wall too high to jump and the " + fst.getBlock()
                                    + " the feet stand in cannot be broken — giving the route up");
                            navFeetRefused++;
                            s.pendingGiveUp = true;
                            return;
                        }
                        Debug.logMessage("Wall too high to jump — clearing the " + fst.getBlock()
                                + " the feet stand in at " + feetC.toShortString() + " before the tower");
                        navFeetCleared++;
                        java.util.List<BlockPos> one = new java.util.ArrayList<>();
                        one.add(feetC);
                        s.pendingBreakCells = one;
                        s.pendingBreakStand = feetC;
                        s.awaitingPhysics = false;
                        return;
                    }
                }
                if (rise > PlayerFitJumpHeight() && horiz < 2.5 && TungstenConfig.get().planPlaceMoves
                        && canPillar && !player.isTouchingWater()
                        && TungstenConfig.get().towerMinesItsCeiling
                        && !kaptainwutax.tungsten.task.PillarTask.isActive()) {
                    BlockPos feetC = kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player);
                    java.util.List<BlockPos> ceiling = new java.util.ArrayList<>();
                    boolean unbreakable = false;
                    for (int y = feetC.getY() + 1; y <= jump.getY() + 1; y++) {
                        BlockPos c = new BlockPos(feetC.getX(), y, feetC.getZ());
                        var st = world.getBlockState(c);
                        boolean rayObstacle = kaptainwutax.tungsten.helpers.RealPlacement
                                .obstructsPillarRay(world, c);
                        boolean bodyObstacle = y >= feetC.getY() + 2
                                && !st.getCollisionShape(world, c).isEmpty();
                        if (!bodyObstacle && !rayObstacle) continue;
                        if (!kaptainwutax.tungsten.path.BreakRules.canBreak(world, c, st)) { unbreakable = true; break; }
                        ceiling.add(c);
                    }
                    if (unbreakable) {
                        Debug.logWarning("Wall too high to jump and the ceiling above cannot be mined — giving the route up");
                        navCeilingRefused++;
                        s.pendingGiveUp = true;
                        return;
                    }
                    if (!ceiling.isEmpty()) {
                        Debug.logMessage("Wall too high to jump — mining the ceiling first (" + ceiling.size()
                                + " block(s) from " + ceiling.get(0).toShortString() + ")");
                        navCeilingMined++;
                        s.pendingBreakCells = ceiling;
                        s.pendingBreakStand = feetC;
                        s.awaitingPhysics = false;
                        return;
                    }
                }
                if (rise > PlayerFitJumpHeight() && horiz < 2.5
                        && TungstenConfig.get().planPlaceMoves && canPillar
                        && !kaptainwutax.tungsten.task.PillarTask.isActive()
                        && !kaptainwutax.tungsten.task.SwimOutTask.isActive()) {
                    if (TungstenConfig.get().swimOutOfWaterNotPillar && inWaterColumn(world, player)) {
                        Debug.logMessage("At a bank in water — swimming out to y=" + jump.getY());
                        kaptainwutax.tungsten.task.SwimOutTask.startTo(jump);
                    } else {
                        Debug.logMessage("Wall too high to jump — pillaring to y=" + jump.getY());
                        kaptainwutax.tungsten.task.PillarTask.startTo(jump.getY());
                        if (s.goal != null) kaptainwutax.tungsten.task.PillarTask.setClimbGoal(
                                (int) Math.ceil(s.goal.y));
                    }
                    s.awaitingPhysics = false;
                    s.legTail = null;
                    return;
                }

                if (physicsRefusedRecently(s, jump)) {
                    Debug.logWarning("FastNavigator: physics already found no way to " + jump.toShortString()
                            + " twice — giving the route up");
                    navPhysicsGaveUp++;
                    s.pendingGiveUp = true;
                    return;
                }
                if (TungstenConfig.get().physicsHandoffFromRest
                        && !player.isTouchingWater() && !player.isClimbing()) {
                    double vh = Math.hypot(player.getVelocity().x, player.getVelocity().z);
                    boolean atRest = vh < HANDOFF_REST_SPEED && player.isOnGround();
                    if (!atRest && s.handoffSettleTicks < HANDOFF_SETTLE_MAX_TICKS) {
                        s.handoffSettleTicks++;
                        BlockPathWalker.stop();
                        releaseMovementKeys();
                        s.pendingPhysicsTarget = jump;
                        return;
                    }
                    if (s.handoffSettleTicks >= HANDOFF_SETTLE_MAX_TICKS) navHandoffSettleTimeout++;
                    else if (s.handoffSettleTicks > 0) navHandoffSettled++;
                    s.handoffSettleTicks = 0;
                }
                long budget = (s.physicsFailStreak > 0 && jump.equals(s.physicsHandoffTarget))
                        ? PHYSICS_FAILURE_MS : PHYSICS_PRIMARY_MS;
                Debug.logMessage("FastNavigator: physics owns the jump -> "
                        + jump.getX() + "," + jump.getY() + "," + jump.getZ() + " (" + budget + " ms)");
                BlockPathWalker.stop();
                s.nextLeg = null;
                boolean accepted = TungstenModDataContainer.getPathFinder().find(
                        world, Vec3d.ofBottomCenter(jump), player, budget);
                if (accepted) {
                    s.awaitingPhysics = true;
                    s.physicsHandoffFrom = player.getPos();
                    if (!jump.equals(s.physicsHandoffTarget)) s.physicsFailStreak = 0;
                    s.physicsHandoffTarget = jump;
                } else {
                    s.pendingPhysicsTarget = jump;
                }
                return;
            }
        }

        if (s.pendingCrossing != null && !BlockPathWalker.isRunning()
                && !kaptainwutax.tungsten.task.SlimeBounceTask.isActive()) {
            BlockPos exit = s.pendingCrossing;
            s.pendingCrossing = null;
            s.legTail = null;
            kaptainwutax.tungsten.task.SlimeBounceTask.startTo(exit);
            return;
        }

        List<BlockPos> leg = s.nextLeg;
        if (leg != null && leg.size() >= 2) {
            s.nextLeg = null;
            s.legTail = leg.get(leg.size() - 1);
            s.pendingPhysicsTarget = s.nextPhysicsTarget;
            s.nextPhysicsTarget = null;
            s.pendingBreakCells = s.nextBreakCells;
            s.pendingBreakStand = s.nextBreakStand;
            s.nextBreakCells = null;
            s.nextBreakStand = null;
            if (s.digDoneMs > 0) {
                long now = System.currentTimeMillis();
                navDigN++;
                navDigMsSum += s.digDoneMs - s.digStartMs;
                navDigResumeMsSum += now - s.digDoneMs;
                Debug.logMessage("FastNavigator: dig took " + (s.digDoneMs - s.digStartMs)
                        + " ms, next leg " + (now - s.digDoneMs) + " ms after it");
                s.digDoneMs = 0;
            }
            boolean queued = false;
            if (s.nextLegMovement) {
                s.nextLegMovement = false;
                boolean tookIt =
                        kaptainwutax.tungsten.path.movements.MovementQueue.start(leg) > 0;
                queued = tookIt;
                if (tookIt || !TungstenConfig.get().navBridgeSurvivesQueueRefusal) {
                    s.nextLegBridge = false;
                } else if (s.nextLegBridge) {
                    navBridgeRescued++;
                }
                if (!queued) {
                    Debug.logWarning("FastNavigator: MovementQueue refused the leg, walking it");
                }
            }
            if (!queued && TungstenConfig.get().wetLegGoesToTheQueue && player.isTouchingWater()
                    && !s.nextLegBridge) {
                boolean tookIt = kaptainwutax.tungsten.path.movements.MovementQueue.start(leg) > 0;
                if (tookIt) {
                    queued = true;
                    navWetLegQueued++;
                } else {
                    navWetLegRefused++;
                    Debug.logWarning("FastNavigator: afloat and the queue refused the leg — re-planning, not walking");
                    s.legTail = null;
                    replanFromHere();
                    return;
                }
            }
            if (!queued) {
                if (s.nextLegBridge) {
                    s.nextLegBridge = false;
                    kaptainwutax.tungsten.task.BridgeTask.startTo(
                            s.legTail.getX(), s.legTail.getY(), s.legTail.getZ());
                } else {
                    BlockPathWalker.startNavigatorLeg(leg);
                }
                if (s.pendingPhysicsTarget == null) planAhead(s.legTail);
            } else {
                s.legTail = null;
            }
            return;
        }
        if (!s.planning) {
            planAhead(player.getBlockPos());
        }
    }

    /**
     * Plan the next leg starting FROM {@code from} — which is normally a cell the
     * bot has not reached yet. This is the overlap that makes the whole thing
     * fast: the search for the next piece runs while the current piece is walked.
     */
    public static void replanFromHere() {
        State s = stOrNull();
        if (s == null || !s.active) return;
        s.nextLeg = null;
        s.legTail = null;
        s.nextPhysicsTarget = null;
        s.pendingPhysicsTarget = null;
        s.awaitingPhysics = false;
        var p = TungstenModDataContainer.getPlayer();
        if (p != null && !s.planning) planAhead(p.getBlockPos());
    }

    /**
     * Bridge legs that reached BridgeTask because the flag was no longer being thrown away when
     * the queue refused them. Zero means the fix never fired and any comparison using it is empty.
     */
    /**
     * WHAT THE ROUTE SEARCH ACTUALLY RETURNS. The size<2 branch below returned silently with
     * no counter -- the same shape that has cost this project several passes. Measured on a
     * zero-rung run: every BFS tick produced a route that collapsed and was refused as short
     * (tickBfs=1229, qNullEdge=1229, mqRefused(short=1229)) while the goal sat fourteen
     * blocks away and the bot never closed inside 12.8. A healthy run hits that on 70% of
     * ticks and still travels, so the ratio is the discriminator, not the event.
     * Read as navRes=short/empty/incomplete/ok.
     */
    public static volatile int navShortRes, navEmptyRes, navIncomplete, navOkRes, navDeadEnd;

    public static volatile int navBridgeRescued = 0;

    /**
     * Legs re-planned from the bot's real cell because the remembered tail disagreed with it.
     * Zero means the tail was always right and this changed nothing.
     */
    public static volatile int navPlannedFromStaleTail = 0;

    /** Sixty ticks is three seconds -- far past a block placement, far short of a run. */
    private static final int STILL_LIMIT = 60;
    /** Ticks the stall watchdog was allowed to run despite a queue claiming to be busy. */
    public static volatile int navWatchdogUngagged = 0;

    /**
     * A caught planning exception, WITH the frame that threw it. The two catches used to log only
     * {@code e.getMessage()}, which for the off-thread null-BlockState NPE read "Cannot invoke
     * BlockState.isIn(...) $$1 null" and named no class or line -- a whole diagnosis session was
     * spent finding the site by hand because the trace was thrown away here. Log the top frames so
     * the next null-read (a getBlock/isAir variant the isIn guards do not cover) is pinpointed at
     * once. Kept short so a rare failure does not flood the chat/log.
     */
    private static void logPlanFailure(Throwable e) {
        StringBuilder sb = new StringBuilder("FastNavigator plan failed: ").append(e);
        StackTraceElement[] frames = e.getStackTrace();
        for (int i = 0; i < frames.length && i < 6; i++) sb.append("\n    at ").append(frames[i]);
        Debug.logWarning(sb.toString());
    }

    private static void planAhead(BlockPos from) {
        State s = st();
        if (s.planning || s.goal == null) return;
        // ⛔ PLAN FROM WHERE THE BOT IS, NOT FROM WHERE THE LAST LEG SAID IT WOULD END.
        //
        // Callers pass legTail -- the tail the PREVIOUS leg claimed -- and when the body ends up
        // one cell off, every following leg is built from a place the bot is not. Traced to a
        // block, on a stall this repro reproduces every time:
        //
        //     src      (85,124,-54)  AIR      <- the leg started here
        //     srcAbove (85,125,-54)  air      <- the bot's feet are actually here
        //     cornerA  (85,125,-55)  grass_block   SOLID, at the body's real level
        //     cornerB  (84,125,-54)  dirt          SOLID, at the body's real level
        //     cornerAlow (85,124,-55) air     <- and THIS is the corner that was vetted
        //
        // MovementDiagonal checks its two corner columns at the START cell's height, so with the
        // start one block low it cleared a corner that is air one level down while the body sat
        // boxed in between two solid ones. The bot pressed forward at v=0.00 for a whole run:
        // mqStarted=64 against mqSteps=9, dbTargets=12/0, no rungs. Making the movement give up
        // does not help -- measured, diagonalWalled=22 per run with the bot still pinned -- because
        // the planner simply re-emits the same edge from the same wrong cell.
        //
        // A tail is a PREDICTION. The bot's block position is a fact. When they disagree, the fact
        // wins; when they agree this changes nothing at all.
        // G53: "actual" is the cell that supports the body, not the one under its centre.
        PlayerEntity playerNow = TungstenModDataContainer.getPlayer();
        BlockPos actual = playerNow != null ? supportedFeet(playerNow) : null;
        if (TungstenConfig.get().planFromActualPosition
                && actual != null && from != null && !actual.equals(from)) {
            navPlannedFromStaleTail++;
            from = actual;
        }
        s.planning = true;
        // Read the pocket HERE, on the client thread — the search runs on its own thread and
        // must not touch the inventory, but it does need to know how long a bridge it may
        // promise (see FastPlanner.placeBudget).
        final long[] refusedFlat = new long[s.refusedJumpEdges.size() * 2];
        for (int i = 0; i < s.refusedJumpEdges.size(); i++) {
            long[] pair = s.refusedJumpEdges.get(i);
            refusedFlat[i * 2] = pair[0];
            refusedFlat[i * 2 + 1] = pair[1];
        }
        final FastPlanner.StartState rawStartState = FastPlanner.captureStartState();
        final FastPlanner.StartState startState = refusedFlat.length == 0
                ? rawStartState
                : new FastPlanner.StartState(rawStartState.onGround(), rawStartState.touchingWater(),
                        rawStartState.climbing(), rawStartState.position(), rawStartState.boundingBox(),
                        rawStartState.placeable(), refusedFlat);
        final BlockPos start = from;
        final Vec3d target = s.goal;
        final BlockPos reach = s.reachBlock;
        // G55: an exact-cell route completes IN the cell, never one above it (the planner's
        // one-block height tolerance is for "go over there" goals only).
        final boolean exact = s.exactCell != null;
        final var condition = s.searchForArrival ? s.arrivalTest : null;
        final var heuristic = s.searchForArrival ? s.nearestHeuristic : null;
        // G58: one search per route may run with four times the budget (see the dead-end branch).
        final boolean boost = s.budgetBoostNext;
        if (boost) { s.budgetBoostNext = false; s.budgetBoostedThisRoute = true; }
        final long budgetMs = TungstenConfig.get().fastPlanBudgetMs * (boost ? 4 : 1);
        final var world = TungstenModDataContainer.getWorld();
        if (world == null) { s.planning = false; return; }
        final var server = world.getServer();
        if (server == null || !server.isRunning()) { s.planning = false; return; }
        final long generation = s.planGeneration.incrementAndGet();
        final BlockPos goalCell = BlockPos.ofFloored(target);
        final net.minecraft.world.WorldView planWorld = (world instanceof net.minecraft.server.world.ServerWorld sw)
                ? dev.byakushiki.tungsten.SnapshotWorldView.capture(
                        sw,
                        new net.minecraft.util.math.ChunkPos(start),
                        new net.minecraft.util.math.ChunkPos(goalCell),
                        7)
                : world;
        Thread t = new Thread(TungstenRuntime.wrap(() -> {
            try {
                if (!server.isRunning()) return;
                FastPlanner.Result result = condition != null
                        ? FastPlanner.planToCondition(planWorld, start, condition, heuristic, budgetMs, startState)
                        : FastPlanner.plan(planWorld, start, goalCell, budgetMs, reach, exact, startState);
                if (!server.isRunning()) return;
                server.execute(TungstenRuntime.wrap(() -> {
                    State cb = stOrNull();
                    if (cb == null || generation != cb.planGeneration.get() || !cb.active
                            || TungstenModDataContainer.getWorld() != world) {
                        navPlansDiscarded++;
                        if (cb != null && generation == cb.planGeneration.get()) cb.planning = false;
                        return;
                    }
                    try {
                        navPlansApplied++;
                        BlockPos resolvedGoal = goalCell;
                        if (condition != null) {
                            // A partial path has not found a satisfying destination. Do not
                            // hand it to physics as if the placeholder start were the goal.
                            if (result.isEmpty()) {
                                stop();
                                return;
                            }
                            if (!result.complete) {
                                // baritone walks its bestSoFar partial. Do the same when a heuristic
                                // says the partial's end is closer to the region than the start;
                                // otherwise nothing established that walking it helps.
                                BlockPos endCell = result.path.get(result.path.size() - 1).pos;
                                boolean progress = heuristic != null && result.path.size() > 1
                                        && heuristic.h(endCell.getX(), endCell.getY(), endCell.getZ())
                                           < heuristic.h(start.getX(), start.getY(), start.getZ()) - 0.5;
                                if (!progress) {
                                    if (heuristic != null) nearestPartialNoProgress++;
                                    stop();
                                    return;
                                }
                                nearestPartialWalked++;
                            }
                            resolvedGoal = result.path.get(result.path.size() - 1).pos;
                            cb.goal = new Vec3d(resolvedGoal.getX() + 0.5,
                                    resolvedGoal.getY(), resolvedGoal.getZ() + 0.5);
                        }
                        applyPlan(cb, world, start, resolvedGoal, budgetMs, result);
                    } catch (Exception e) {
                        logPlanFailure(e);
                    } finally {
                        if (generation == cb.planGeneration.get()) cb.planning = false;
                    }
                }));
            } catch (Exception e) {
                server.execute(TungstenRuntime.wrap(() -> {
                    State cb = stOrNull();
                    if (cb == null || generation != cb.planGeneration.get()) {
                        navPlansDiscarded++;
                        return;
                    }
                    cb.planning = false;
                    logPlanFailure(e);
                }));
            }
        }));
        t.setName("FastNavigator-plan");
        t.setDaemon(true);
        t.start();
    }

    /** Publish one current calculation on the server tick thread, including any walker handoff. */
    private static void applyPlan(State s, net.minecraft.world.World world, BlockPos start,
                                  BlockPos goalCell, long budgetMs, FastPlanner.Result res) {
        if (res.isEmpty()) { navEmptyRes++; return; }
        if (res.path.size() == 1) {
            navShortRes++;
            if (res.complete) {
                if (s.legTail != null && s.legTail.equals(start)) s.legTail = null;
                return;
            }
        }

        if (TungstenConfig.get().renderPlacePlan
                || TungstenConfig.get().renderBreakPlan) {
            kaptainwutax.tungsten.TungstenModRenderContainer.PLACE_PLAN.clear();
            kaptainwutax.tungsten.TungstenModRenderContainer.BREAK_PLAN.clear();
            for (FastPlanner.Waypoint w : res.path) {
                if (w.toPlace != null) for (BlockPos p : w.toPlace)
                    kaptainwutax.tungsten.TungstenModRenderContainer.PLACE_PLAN.add(
                            new kaptainwutax.tungsten.render.Cuboid(
                                    new Vec3d(p.getX() + 0.1, p.getY() + 0.1, p.getZ() + 0.1),
                                    new Vec3d(0.8, 0.8, 0.8),
                                    new kaptainwutax.tungsten.render.Color(60, 220, 120)));
                if (w.toBreak != null) for (BlockPos p : w.toBreak)
                    kaptainwutax.tungsten.TungstenModRenderContainer.BREAK_PLAN.add(
                            new kaptainwutax.tungsten.render.Cuboid(
                                    new Vec3d(p.getX() + 0.05, p.getY() + 0.05, p.getZ() + 0.05),
                                    new Vec3d(0.9, 0.9, 0.9),
                                    new kaptainwutax.tungsten.render.Color(255, 170, 40)));
            }
        }

        if (!res.complete) {
            navIncomplete++;
            BlockPos tail = res.path.get(res.path.size() - 1).pos;
            double before = Math.sqrt(start.getSquaredDistance(goalCell));
            double after = Math.sqrt(tail.getSquaredDistance(goalCell));
            double partialLen = Math.sqrt(tail.getSquaredDistance(start));
            int firstFlag = res.firstPhysicsIndex();
            boolean flaggedBuildInPlan = firstFlag > 0 && firstFlag < res.path.size()
                    && ((res.path.get(firstFlag).toPlace != null
                            && !res.path.get(firstFlag).toPlace.isEmpty())
                        || res.path.get(firstFlag).toBreak != null);
            if (flaggedBuildInPlan && partialLen < 5.0) navPartialBuildWalked++;
            boolean shortReachProgress = s.reachBlock != null
                    && res.path.size() >= 2
                    && after < before - 0.5
                    && (before < 8.0 || after <= 4.5);
            boolean shortFlatProgress = s.reachBlock == null
                    && !s.searchForArrival
                    && res.path.size() >= 2
                    && before <= 5.5
                    && after < before - 0.5
                    && Math.abs(tail.getY() - goalCell.getY()) <= 1;
            boolean walkThePartial = TungstenConfig.get().planPartialLikeBaritone
                    && res.path.size() >= 2 && (partialLen >= 5.0 || flaggedBuildInPlan || shortReachProgress || shortFlatProgress);
            if (walkThePartial) {
                navPartialWalked++;
            } else if (before - after < MIN_PARTIAL_PROGRESS
                    && TungstenConfig.get().planPartialLikeBaritone
                    && goalCell.getY() < start.getY() - 2) {
                if (TungstenConfig.get().planBudgetBoostBeforeGiveUp && !s.budgetBoostedThisRoute
                        && res.millis >= budgetMs - 10) {
                    navBudgetBoosted++;
                    s.budgetBoostNext = true;
                    Debug.logMessage(String.format(
                            "FastNavigator: the search toward a goal %d below spent its budget (%d nodes, %d ms) — one more try with 4x",
                            start.getY() - goalCell.getY(), res.expanded, res.millis));
                    return;
                }
                navDeadEnd++;
                navNoPartialBelow++;
                Debug.logWarning(String.format(
                        "FastNavigator: no leg from here toward a goal %d below (%.1f -> %.1f) — giving the route up",
                        start.getY() - goalCell.getY(), before, after));
                s.pendingGiveUp = true;
                return;
            }
            if (!walkThePartial && before - after < MIN_PARTIAL_PROGRESS) {
                navDeadEnd++;
                if (s.reachBlock != null && goalCell.equals(s.reachBlock)) {
                    Debug.logWarning(String.format(
                            "FastNavigator: reach dead-end (%.1f -> %.1f) for %s — giving the route up",
                            before, after, s.reachBlock.toShortString()));
                    s.pendingGiveUp = true;
                    return;
                }
                Debug.logMessage(String.format(
                        "FastNavigator: walking dead-ends (%.1f -> %.1f) -> physics owns the rest",
                        before, after));
                BlockPathWalker.stop();
                s.nextLeg = null;
                s.nextPhysicsTarget = null;
                s.pendingPhysicsTarget = goalCell;
                return;
            }
        }
        navOkRes++;

        if (TungstenConfig.get().verboseDebugLogging) {
            int flagged = 0;
            for (var w : res.path) if (w.needsPhysics) flagged++;
            Debug.logMessage(String.format(
                    "PLAN n=%d complete=%b firstPhysics=%d flagged=%d",
                    res.path.size(), res.complete, res.firstPhysicsIndex(), flagged));
        }
        List<BlockPos> cells = res.positions();
        boolean movementLeg = false;
        int physics = res.firstPhysicsIndex();
        if (physics > 0 && physics < cells.size()) {
            boolean breakCell = res.path.get(physics).toBreak != null;
            var flaggedWp = res.path.get(physics);
            int runEnd = res.physicsRunEnd(physics);
            boolean placeRun = flaggedWp.toPlace != null && !flaggedWp.toPlace.isEmpty();
            int pillarTop = -1;
            if (placeRun && TungstenConfig.get().pillarRunsGoToPillarTask) {
                BlockPos foot = cells.get(physics - 1);
                BlockPos first = flaggedWp.pos;
                if (first.getX() == foot.getX() && first.getZ() == foot.getZ()
                        && first.getY() == foot.getY() + 1) {
                    int i = physics;
                    while (i + 1 < cells.size()
                            && cells.get(i + 1).getX() == first.getX()
                            && cells.get(i + 1).getZ() == first.getZ()
                            && cells.get(i + 1).getY() == cells.get(i).getY() + 1) i++;
                    pillarTop = i;
                    navPillarRuns++;
                }
            }
            int covered = placeRun && pillarTop < 0
                    ? kaptainwutax.tungsten.path.movements.MovementQueue.traversePrefix(
                            cells.subList(0, Math.min(cells.size(), runEnd + 1)))
                    : 0;
            if (pillarTop >= 0) {
                s.nextPhysicsTarget = cells.get(pillarTop);
                cells = cells.subList(0, physics);
            } else if (covered >= physics + 1) {
                s.nextPhysicsTarget = null;
                movementLeg = true;
                cells = cells.subList(0, covered);
            } else if (breakCell && TungstenConfig.get().navOwnsBreakRuns) {
                s.nextPhysicsTarget = null;
                s.nextBreakCells = new java.util.ArrayList<>(flaggedWp.toBreak);
                s.nextBreakStand = cells.get(physics - 1);
                cells = cells.subList(0, physics);
            } else {
                BlockPos jumpTarget = breakCell ? goalCell : cells.get(runEnd);
                int handoffEnd = physics;
                if (!breakCell && !placeRun) {
                    BlockPos takeoff = cells.get(physics - 1);
                    int jdx = jumpTarget.getX() - takeoff.getX();
                    int jdz = jumpTarget.getZ() - takeoff.getZ();
                    int span = Math.max(Math.abs(jdx), Math.abs(jdz));
                    if (span >= 4 && (jdx == 0 || jdz == 0)) {
                        int sx = Integer.signum(jdx), sz = Integer.signum(jdz);
                        int runway = 0;
                        for (int k = 1; k <= 2 && physics - 1 - k >= 0; k++) {
                            var wp = res.path.get(physics - 1 - k);
                            BlockPos prev = cells.get(physics - 1 - k);
                            if (wp.needsPhysics || wp.toBreak != null
                                    || (wp.toPlace != null && !wp.toPlace.isEmpty())) break;
                            if (prev.getX() != takeoff.getX() - sx * k
                                    || prev.getY() != takeoff.getY()
                                    || prev.getZ() != takeoff.getZ() - sz * k) break;
                            runway = k;
                        }
                        if (runway > 0) handoffEnd = physics - runway;
                    }
                }
                s.nextPhysicsTarget = jumpTarget;
                cells = cells.subList(0, handoffEnd);
            }
        } else {
            s.nextPhysicsTarget = null;
            int padStart = -1, padExit = -1;
            for (int i = 0; i < cells.size(); i++) {
                BlockPos below = cells.get(i).down();
                var st = world.getBlockState(below);
                boolean slime = st.getBlock() instanceof net.minecraft.block.SlimeBlock;
                if (slime && padStart < 0) padStart = i;
                boolean standable = !st.getCollisionShape(world, below).isEmpty();
                if (padStart >= 0 && !slime && standable) { padExit = i; break; }
            }
            if (TungstenConfig.get().slimeCrossing && padStart > 0 && padExit > padStart) {
                s.pendingCrossing = cells.get(padExit);
                cells = cells.subList(0, padStart);
            } else if (cells.size() > LEG_LENGTH) {
                cells = cells.subList(0, LEG_LENGTH);
            }
        }
        if (cells.size() >= 2) {
            boolean builds = false;
            for (int i = 1; i < Math.min(res.path.size(), cells.size()); i++) {
                var w = res.path.get(i);
                if (w.toPlace != null && !w.toPlace.isEmpty()) { builds = true; break; }
            }
            s.nextLegMovement = movementLeg;
            s.nextLegBridge = builds && !movementLeg;
            s.nextLeg = cells;
        } else if (s.nextPhysicsTarget != null) {
            s.pendingPhysicsTarget = s.nextPhysicsTarget;
            s.nextPhysicsTarget = null;
        } else if (s.nextBreakCells != null) {
            s.pendingBreakCells = s.nextBreakCells;
            s.pendingBreakStand = s.nextBreakStand;
            s.nextBreakCells = null;
            s.nextBreakStand = null;
        }
    }

}

