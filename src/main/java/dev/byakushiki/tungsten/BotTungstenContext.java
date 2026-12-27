package dev.byakushiki.tungsten;

import adris.altoclef.eventbus.EventBus;
import adris.altoclef.settings.AltoClefSettings;
import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.bot.CompanionMode;
import dev.byakushiki.bot.CompanionSteps;
import net.minecraft.entity.player.PlayerEntity;
import dev.byakushiki.bot.BotPlayerEntity;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.helpers.BlockPlaceHelper;
import kaptainwutax.tungsten.path.PathExecutor;
import kaptainwutax.tungsten.path.PathFinder;
import kaptainwutax.tungsten.path.movements.Movement;
import kaptainwutax.tungsten.path.movements.MovementQueue;
import kaptainwutax.tungsten.task.BlockPathWalker;
import kaptainwutax.tungsten.task.BridgeTask;
import kaptainwutax.tungsten.task.FastNavigator;
import kaptainwutax.tungsten.task.PillarTask;
import kaptainwutax.tungsten.task.SlimeBounceTask;
import kaptainwutax.tungsten.task.SwimOutTask;
import kaptainwutax.tungsten.util.ScaffoldRegistry;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.block.BlockState;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * Isolated per-bot Tungsten runtime owning pathfinding, execution, rotation, and navigation state.
 */
public class BotTungstenContext {
    private final BotPlayerEntity bot;
    private final PathFinder pathFinder = new PathFinder();
    private final PathExecutor executor = new PathExecutor(true);
    private final WindMouseRotation rotation = new WindMouseRotation();
    private final SwimOutTask.State swimOutState = new SwimOutTask.State();
    private final BlockPathWalker.State walkerState = new BlockPathWalker.State();
    private final MovementQueue.State queueState = new MovementQueue.State();
    private final FastNavigator.State navigatorState = new FastNavigator.State();
    private final BlockPlaceHelper.State placeState = new BlockPlaceHelper.State();
    private final ScaffoldRegistry.State scaffoldState = new ScaffoldRegistry.State();
    private final BridgeTask.State bridgeState = new BridgeTask.State();
    private final PillarTask.State pillarState = new PillarTask.State();
    private final SlimeBounceTask.State slimeState = new SlimeBounceTask.State();
    private final EventBus eventBus = new EventBus();
    private final AltoClefSettings altoClefSettings = new AltoClefSettings();
    private final adris.altoclef.util.helpers.TungstenHelper.State tungstenHelperState = new adris.altoclef.util.helpers.TungstenHelper.State();
    public final adris.altoclef.util.helpers.LookHelper.WindMouseState windMouseState = new adris.altoclef.util.helpers.LookHelper.WindMouseState();
    private adris.altoclef.AltoClef altoClef;

    public Vec3d target = new Vec3d(0.5D, 10.0D, 0.5D);
    public boolean targetIsReal = false;
    public long minerAimUntilMs = 0L;
    public long minerMineUntilMs = 0L;
    public boolean ignoreFallDamage = true;
    public boolean fallGuardRelaxed = false;

    public volatile long lastDriveTickMs = 0L;
    public volatile Vec3d lastGoalVec = null;
    public volatile long lastGoalAtMs = 0L;
    public volatile BlockPos lastGoalReachBlock = null;
    public BlockPos routeGiveUpBlock = null;
    public int routeGiveUps = 0;
    public long routeGiveUpMs = 0L;
    public long escapeLastArmMs = 0L;
    public Vec3d escapeArmedFrom = null;
    public boolean escapeLastPickWasLiveGoal = false;
    public volatile long lastBreakProgressMs = 0L;
    public boolean gettingPickaxeFirst = false;
    public net.minecraft.entity.ItemEntity dropPursuitTarget = null;
    public long dropPursuitStartMs = 0L;
    public double dropPursuitBestDistSq = Double.MAX_VALUE;
    public long dropPursuitBestMs = 0L;
    public long followHoldUntilMs = 0L;
    private boolean holdThisTick;
    private Vec3d swimTarget;
    private boolean swimmingDirectly;

    public void swimTowards(Vec3d goal) {
        if (!swimmingDirectly || isNavigating()) stopNavigationInternal();
        swimTarget = goal;
    }

    private void steerInWater() {
        var delta = swimTarget.subtract(bot.getPos());
        float yaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        // Aim just below the surface. The leader's standing and swimming eye
        // heights alternate, so aiming at their eyes produces repeated dives.
        var world = bot.getServerWorld();
        var pos = bot.getBlockPos();
        for (int i = 0; i < 5 && world.getFluidState(pos.up()).isIn(net.minecraft.registry.tag.FluidTags.WATER); i++)
            pos = pos.up();
        double surface = pos.getY() + world.getFluidState(pos).getHeight(world, pos);
        double desired = Math.min(surface - 0.85, swimTarget.y + 0.65);
        double correction = desired - bot.getY() - bot.getVelocity().y * 4;
        float pitch = (float) Math.clamp(-correction * 22, -30, 25);
        input().clearMovement();
        input().setForward(true);
        rotation.setTargetFast(yaw, pitch);
        Movement.setMotionFrame(yaw, pitch);
    }

    public void holdFollowPosition() {
        if (followHoldUntilMs == 0 || isNavigating()) stopNavigationInternal();
        followHoldUntilMs = System.currentTimeMillis() + 500;
        holdThisTick = true;
    }

    // These requests live for one server tick. A cancelled task cannot leave a key held.
    private CompanionMode restMode;
    private PlayerEntity leader;
    private Vec3d step, facing;
    private float pace;

    public void rest(CompanionMode mode, PlayerEntity player) {
        holdFollowPosition();
        restMode = mode;
        leader = player;
    }

    public void stepTowards(Vec3d goal, float speed, Vec3d lookDirection) {
        holdFollowPosition();
        step = goal;
        pace = speed;
        facing = lookDirection;
    }

    public void stepAside(Vec3d goal) {
        restMode = CompanionMode.COMPANION;
        step = goal;
        pace = 0.65f;
    }

    public float stepSpeed() { return step == null ? 0 : pace; }

    public void releaseFollowPosition() {
        holdThisTick = false;
        followHoldUntilMs = 0;
    }

    public Float motionYaw = null;
    public Float motionPitch = null;

    public BiConsumer<BlockPos, BlockState> equipToolHook = null;
    public Runnable equipBlockHook = null;
    public Predicate<ItemStack> canUseScaffoldHook = null;
    public Predicate<BlockPos> canBreakHook = null;
    public Predicate<BlockPos> canPlaceHook = null;
    public ToDoubleFunction<BlockState> bestToolSpeedHook = null;

    public BotTungstenContext(BotPlayerEntity bot) {
        this.bot = bot;
    }

    public BotPlayerEntity player() {
        return this.bot;
    }

    public ServerWorld world() {
        return this.bot.getServerWorld();
    }

    public BotInputController input() {
        return this.bot.getInputController();
    }

    public PathFinder pathFinder() {
        return this.pathFinder;
    }

    public PathExecutor executor() {
        return this.executor;
    }

    public WindMouseRotation rotation() {
        return this.rotation;
    }

    public SwimOutTask.State swimOutState() {
        return this.swimOutState;
    }

    public BlockPathWalker.State walkerState() {
        return this.walkerState;
    }

    public MovementQueue.State queueState() {
        return this.queueState;
    }

    public FastNavigator.State navigatorState() {
        return this.navigatorState;
    }

    public BlockPlaceHelper.State placeState() {
        return this.placeState;
    }

    public ScaffoldRegistry.State scaffoldState() {
        return this.scaffoldState;
    }

    public BridgeTask.State bridgeState() {
        return this.bridgeState;
    }

    public PillarTask.State pillarState() {
        return this.pillarState;
    }

    public SlimeBounceTask.State slimeState() {
        return this.slimeState;
    }

    public EventBus eventBus() {
        return this.eventBus;
    }

    public AltoClefSettings altoClefSettings() {
        return this.altoClefSettings;
    }

    public adris.altoclef.util.helpers.TungstenHelper.State tungstenHelperState() {
        return this.tungstenHelperState;
    }

    public adris.altoclef.AltoClef altoClef() {
        return this.altoClef;
    }

    public adris.altoclef.AltoClef ensureAltoClef() {
        if (this.altoClef == null) {
            this.altoClef = new adris.altoclef.AltoClef(this);
        }
        return this.altoClef;
    }

    public void runAltoClefTask(adris.altoclef.tasksystem.Task task) {
        runAltoClefTask(() -> task);
    }

    public boolean runAltoClefTask(java.util.function.Supplier<adris.altoclef.tasksystem.Task> taskFactory) {
        return runAltoClefTask(taskFactory, task -> {});
    }

    public boolean runAltoClefTask(
            java.util.function.Supplier<adris.altoclef.tasksystem.Task> taskFactory,
            java.util.function.Consumer<adris.altoclef.tasksystem.Task> onFinish
    ) {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            this.input().setTestMode(BotInputController.TestMoveMode.NONE);
            this.input().setTestActionMode(BotInputController.TestActionMode.NONE);
            adris.altoclef.AltoClef ac = this.ensureAltoClef();
            adris.altoclef.tasksystem.Task task = taskFactory.get();
            if (task == null) {
                return false;
            }
            bot.companion().releaseHands();
            ac.stopTasks();
            this.stopNavigationInternal();
            ac.runUserTask(task, () -> onFinish.accept(task));
            return true;
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    public adris.altoclef.tasksystem.Task getAltoClefTask() {
        return altoClef == null ? null : altoClef.getCurrentTask();
    }

    public void stopAllTasks() {
        bot.companion().releaseHands();
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            if (this.altoClef != null) {
                this.altoClef.stopTasks();
            }
            this.stopNavigationInternal();
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    public String getAltoClefStatus() {
        if (this.altoClef == null) {
            return "AltoClef: not initialized";
        }
        adris.altoclef.tasksystem.Task cur = this.altoClef.getCurrentTask();
        String taskDesc = cur == null ? "none" : cur.toString();
        return this.altoClef.getTaskRunner().describeChains() + " | task=" + taskDesc;
    }

    public boolean isNavigating() {
        return this.navigatorState.active
                || this.walkerState.active
                || this.queueState.running
                || this.bridgeState.active
                || this.pillarState.active
                || this.swimOutState.active
                || this.slimeState.active
                || !this.placeState.queue.isEmpty()
                || this.pathFinder.active.get()
                || this.executor.isRunning();
    }

    public void gotoTarget(Vec3d dest) {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            this.input().setTestMode(BotInputController.TestMoveMode.NONE);
            this.input().setTestActionMode(BotInputController.TestActionMode.NONE);
            this.stopNavigationInternal();
            this.target = dest;
            this.targetIsReal = true;
            FastNavigator.start(dest);
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    public boolean startBridge(String direction, int blocks) {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            this.input().setTestMode(BotInputController.TestMoveMode.NONE);
            this.input().setTestActionMode(BotInputController.TestActionMode.NONE);
            this.stopNavigationInternal();
            return BridgeTask.start(direction, blocks);
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    public boolean startPillar(int targetY) {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            this.input().setTestMode(BotInputController.TestMoveMode.NONE);
            this.input().setTestActionMode(BotInputController.TestActionMode.NONE);
            this.stopNavigationInternal();
            return PillarTask.startTo(targetY);
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    public void stopNavigation() {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            this.stopNavigationInternal();
        } finally {
            TungstenRuntime.pop(prev);
        }
    }

    private void stopNavigationInternal() {
        FastNavigator.stop();
        BlockPathWalker.stop();
        MovementQueue.stop();
        BridgeTask.stop();
        PillarTask.stop();
        SwimOutTask.stop();
        SlimeBounceTask.stop();
        BlockPlaceHelper.clearQueue();
        this.pathFinder.stop.set(true);
        this.executor.stop = true;
        this.executor.cb = null;
        this.targetIsReal = false;
        this.motionYaw = null;
        this.motionPitch = null;
        this.rotation.clearTarget();
        this.input().clearMovement();
        this.input().abortMining();
    }

    public void tick(Runnable entityTickBody) {
        BotTungstenContext prev = TungstenRuntime.push(this);
        try {
            adris.altoclef.AltoClef ac = this.ensureAltoClef();
            holdThisTick = false;
            restMode = null;
            leader = null;
            step = facing = null;
            swimTarget = null;
            ac.onTickPre();
            ac.onTickChains();
            BlockPlaceHelper.tickCooldown();
            if (swimTarget == null) tickNavigation();
            // A child route may have queued input after the follow task decided to wait.
            if (holdThisTick) {
                input().clearMovement();
                if (stepSpeed() <= 1) bot.setSprinting(false);
                if (bot.isSubmergedInWater()) input().setJump(true);
            } else if (swimTarget != null) {
                steerInWater();
            }
            swimmingDirectly = swimTarget != null && !holdThisTick;
            this.rotation.applyServerTick(this.bot, this.bot.getInputController());
            bot.attention().tick(restMode, leader, step != null || swimmingDirectly);
            if (step != null) {
                Vec3d delta = step.subtract(bot.getPos());
                float yaw = CompanionSteps.yaw(delta);
                Movement.setMotionFrame(yaw, 0);
                if (restMode == null && !rotation.hasTarget()) {
                    float look = facing == null ? yaw : CompanionSteps.yaw(facing);
                    input().setLook(net.minecraft.util.math.MathHelper.stepUnwrappedAngleTowards(input().getYaw(), look, 13f),
                            net.minecraft.util.math.MathHelper.stepTowards(input().getPitch(), 4f, 5f));
                }
            }
            entityTickBody.run();
            ac.onTickPost();
        } finally {
            Movement.clearMotionFrame();
            TungstenRuntime.pop(prev);
        }
    }

    public void shutdown() {
        this.stopNavigation();
        this.pathFinder.shutdown();
    }

    private void tickNavigation() {
        if (TungstenConfig.get().fastBlockFirst) FastNavigator.tick(bot);
        MovementQueue.tick(bot);
        if (MovementQueue.isRunning()) return;
        BlockPathWalker.tick(bot);
        BridgeTask.tick(bot);
        PillarTask.tick(bot);
        SwimOutTask.tick(bot);
        SlimeBounceTask.tick(bot);
        if (executor.isRunning()) executor.tick(bot);
    }
}
