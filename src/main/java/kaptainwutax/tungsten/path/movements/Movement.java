package kaptainwutax.tungsten.path.movements;

import kaptainwutax.tungsten.path.WalkingView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.util.WindMouseRotation;
import kaptainwutax.tungsten.world.BetterBlockPos;
import net.minecraft.block.BlockState;
import net.minecraft.block.SlabBlock;
import net.minecraft.entity.FallingBlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

/**
 * Port of {@code baritone/src/main/java/baritone/pathing/movement/Movement.java} (1-296), the
 * abstract base of one one-block step: it prices itself once, breaks what is in the way before it
 * runs ({@link #prepared}), and is the SINGLE per-tick writer of keys and of the camera target
 * ({@link #update}). Verified line-by-line against {@code shredder/.../pathing/movement/Movement.java},
 * which is the same file already compiling on this MC version — that is where {@code getPos()}
 * (vs upstream's {@code getPos()}) comes from.
 *
 * <p>Why the "release everything, then press exactly what this tick declared, then clear the map"
 * order is load-bearing (Movement.java:139-143): a key not set this tick is released this tick, so
 * nothing latches. That is what makes "one owner of the inputs" true rather than aspirational, and
 * it is the fix for measured pitfall P1 (BARITONE-PORT-SPEC.md: {@code called=11041 inRange=11040
 * clicked=0} — a second per-tick writer racing this one). Whatever ticks a Movement MUST therefore
 * suppress every other input/aim writer for that tick (BlockPathWalker, PathExecutor, combat).
 *
 * <h2>Adapters written here because tungsten has no baritone service</h2>
 * <ul>
 *   <li>{@code IPlayerContext} -&gt; {@link PlayerCtx}, a nested adapter with only the members the
 *       movements use. {@code playerFeet}/{@code playerHead} are ported verbatim
 *       (IPlayerContext.java:62-95) including the {@code +0.1251} and the slab correction;
 *       {@code objectMouseOver} is a LIVE raytrace, per BaritonePlayerContext.java:84-86 — never
 *       {@code mc.crosshairTarget}, which at the stand's measured 10 fps is one to two ticks stale,
 *       exactly the width of the sneak-pose and jump-apex windows.</li>
 *   <li>{@code LookBehavior.updateTarget(rot, force)} -&gt; {@link WindMouseRotation}: forced
 *       targets go to {@code setTarget}, unforced ({@code moveTowards}) to {@code setTargetFast}
 *       with a relaxed walking pitch. The camera is NEVER moved with {@code setYaw}/{@code setPitch} —
 *       rotation has to go through the vanilla mouse pipeline or it is trivially detectable.</li>
 *   <li>{@code InputOverrideHandler} -&gt; {@link #clearAllKeys()} / {@link #applyInputs} over
 *       {@code MinecraftClient.getInstance().options}, including the
 *       CLICK_LEFT-cancels-CLICK_RIGHT interlock (InputOverrideHandler.java:94-96) and the
 *       {@code BlockPlaceHelper} 4-tick right-click gate (BlockPlaceHelper.java:29-57).</li>
 *   <li>{@code MovementHelper.switchToBestToolFor} -&gt; {@code TungstenModDataContainer.getEquipToolHook()}
 *       (TungstenModDataContainer.java:30). Tungsten never touches the inventory itself; altoclef
 *       owns the hotbar, so baritone's {@code ToolSet} is not ported.</li>
 *   <li>{@code CalculationContext} -&gt; {@code (WorldView, ClientPlayerEntity)} per the spec's
 *       substitution table. {@code Baritone.settings()} -&gt; hardcoded upstream defaults, each
 *       named at its use site.</li>
 *   <li>{@code PathingBehavior.pathStart()} — no equivalent; see {@link #playerInValidPosition()}.</li>
 * </ul>
 *
 * <h2>What this file expects from the rest of the package (unit 1 contract)</h2>
 * {@code MovementState} ({@code setStatus}/{@code getStatus}/{@code setInput}/{@code getTarget}/
 * {@code getInputStates}, nested {@code MovementTarget(Rotation, boolean)} with {@code getRotation()}
 * and {@code hasToForceRotations()}), the {@code MovementStatus} enum (with {@code isComplete()}),
 * the {@code Input} enum, {@code Rotation} (with {@code getYaw}/{@code getPitch}/
 * {@code isReallyCloseTo}), {@code RotationHelper.reachable/calcRotationFromVec3d/getBlockPosCenter},
 * and {@code MovementHelperB.isLiquid/canWalkThrough/canWalkOn}.
 */
public abstract class Movement {

    /**
     * Movement.java:36. The order is load-bearing and is not to be sorted: DOWN last is what makes
     * {@code preferDown} work, and NORTH-first is what makes a side place deterministic.
     */
    public static final Direction[] HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN};

    /** Baritone {@code blockReachDistance}, Settings.java:385, and the creative 5.0 branch from
     *  IPlayerController.java:58-60. Hardcoded default, not a tungsten setting. */
    private static final double BLOCK_REACH_DISTANCE = 4.5;

    /** Baritone {@code pauseMiningForFallingBlocks}, Settings.java:370 = true. */
    private static final boolean PAUSE_MINING_FOR_FALLING_BLOCKS = true;

    /** Purely a telemetry threshold: how far the camera has to be from the requested facing before
     *  a tick counts as "steered" in {@link #motionSteered}. Nothing branches on it. */
    private static final float STEER_REPORT_DEG = 15.0f;

    // The 4-tick place cooldown moved to helpers/BlockPlaceHelper — see its header. It was
    // private to this class, so it governed the ported movements and nothing else; four other
    // placement sites (executor, bridge, pillar, the py4j build surface) had no rate at all.

    /**
     * TELEMETRY ONLY — no branch reads these. They exist because the split place engine's counters
     * ({@code PathExecutor.placeCalled/placeInRange/placeClicked}) are what proved it broken —
     * {@code called=11041 inRange=11040 clicked=0} — and the replacement has to be measurable at the
     * same granularity or "it works now" is a claim rather than a number. Exposed over py4j as
     * {@code placeStats}.
     *
     * <p>{@code placeRequested} = ticks a movement asked for CLICK_RIGHT (i.e. its own crosshair gate
     * had already passed); {@code placeOnCooldown} = of those, the ones the 4-tick BlockPlaceHelper
     * gate swallowed; {@code placeNoHit} = the raytrace was not on a block after all;
     * {@code placeClicked} = {@code interactBlock} returned SUCCESS.
     */
    public static volatile int placeRequested, placeOnCooldown, placeNoHit, placeClicked;

    /**
     * Ticks on which the motion frame ({@link #motionYaw}) differed from the camera by more than
     * {@link #STEER_REPORT_DEG} — i.e. ticks where the bot walked in the direction this movement
     * ASKED for while the camera was still on its way there. Telemetry only, read as
     * {@code placeStats}: "the mechanism fired N times" is the difference between a fix that is
     * doing something and one that merely compiles.
     */
    public static volatile int motionSteered;

    /**
     * The facing in which THIS TICK's inputs are to be resolved, or {@code null} when no ported
     * movement owns the tick. Read by {@code MixinEntityMotionYaw} around
     * {@code Entity.updateVelocity}; cleared at the RETURN of {@code ClientPlayerEntity.tick}, which
     * is upstream's "the target is done being used for this game tick" (LookBehavior.java:126).
     *
     * <p>WHY THIS EXISTS — the mechanism, measured. Baritone's movements press a direction key in the
     * same breath as they ask for a rotation, and that is sound upstream because
     * {@code LookBehavior.onPlayerUpdate} PRE snaps {@code player.setYaw(...)} on that very tick, and
     * {@code MixinEntity} (baritone/src/main/java/baritone/launch/mixins/MixinEntity.java:43-66, and
     * the identical file in shredder/) swaps the yaw around {@code updateVelocity} so the input
     * vector is resolved in the requested facing whatever the camera is doing. Our aim goes through
     * {@link WindMouseRotation}, stepped once per RENDER FRAME, so the direction keys were being
     * resolved in LAST tick's facing. Traced on nav_bridge at the seam where the sneak-backplace
     * (which deliberately faces BACKWARDS down the bridge) hands over to the next step:
     * <pre>
     *   MV 12,-60,0-&gt;13,-60,0 pos=13.30 yaw=90/90   err=0    keys=Su  &lt;- plank placed, facing back
     *   MV 13,-60,0-&gt;14,-60,0 pos=13.30 yaw=90/-90  err=-180 keys=F   &lt;- "forward" pressed...
     *   MV 13,-60,0-&gt;14,-60,0 pos=13.20 yaw=81/-91  err=-171 keys=F   &lt;- ...runs the bot BACKWARDS
     *   MV 13,-60,0-&gt;14,-60,0 pos=12.87 ...
     *   MovementQueue: off path (3.1) at 10.96,-60.00,2.13 ground=true
     * </pre>
     * At 25 fps the turn costs half a block and the course still passes; at the ~9 fps of a full
     * sweep it costs three, the queue gives up, and the bot ends in the void — final_dist 22.5,
     * self_falls=1.
     *
     * <p>MEASURED AND REVERTED, so it is not tried again: holding the direction keys back until the
     * CAMERA reached a forced target changed nothing (22.5 before, 22.5 after, avg_fps 8.8 both).
     * The branch that walks the bot backwards is the {@code MovementHelper.moveTowards} fall-through,
     * whose target is UNFORCED, so the gate never saw it — and widening the gate to every target
     * would make the bot stand still through every heading change, which is not what upstream does.
     * Upstream STEERS. So does this.
     */
    public static void setMotionFrame(float yaw, float pitch) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.motionYaw = yaw;
            ctx.motionPitch = pitch;
        }
    }

    public static Float getMotionYaw() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.motionYaw;
    }

    public static Float getMotionPitch() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.motionPitch;
    }

    public static void clearMotionFrame() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.motionYaw = null;
            ctx.motionPitch = null;
        }
    }

    /** The {@code IPlayerContext} stand-in. See {@link PlayerCtx}. */
    protected final PlayerCtx ctx = new PlayerCtx();

    private MovementState currentState = new MovementState().setStatus(MovementStatus.PREPPING);

    /** Read-only view of the status, for the queue's stuck-scene recorder. Same package only. */
    MovementStatus statusForDiagnostics() {
        return currentState.getStatus();
    }

    protected final BetterBlockPos src;

    protected final BetterBlockPos dest;

    /**
     * The positions that need to be broken before this movement can ensue
     */
    protected final BetterBlockPos[] positionsToBreak;

    /**
     * The position where we need to place a block before this movement can ensue
     */
    protected final BetterBlockPos positionToPlace;

    private Double cost;

    public List<BlockPos> toBreakCached = null;
    public List<BlockPos> toPlaceCached = null;
    public List<BlockPos> toWalkIntoCached = null;

    private Set<BetterBlockPos> validPositionsCached = null;

    private Boolean calculatedWhileLoaded;

    protected Movement(BetterBlockPos src, BetterBlockPos dest, BetterBlockPos[] toBreak, BetterBlockPos toPlace) {
        this.src = src;
        this.dest = dest;
        this.positionsToBreak = toBreak;
        this.positionToPlace = toPlace;
    }

    protected Movement(BetterBlockPos src, BetterBlockPos dest, BetterBlockPos[] toBreak) {
        this(src, dest, toBreak, null);
    }

    public double getCost() throws NullPointerException {
        return cost;
    }

    public double getCost(WorldView world, PlayerEntity player) {
        if (cost == null) {
            cost = calculateCost(world, player);
        }
        return cost;
    }

    public double calculateCost(WorldView world, PlayerEntity player) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no instance cost — call its static cost(...) and override(double) the result");
    }

    public double recalculateCost(WorldView world, PlayerEntity player) {
        cost = null;
        return getCost(world, player);
    }

    public void override(double cost) {
        this.cost = cost;
    }

    protected abstract Set<BetterBlockPos> calculateValidPositions();

    public Set<BetterBlockPos> getValidPositions() {
        if (validPositionsCached == null) {
            validPositionsCached = calculateValidPositions();
            Objects.requireNonNull(validPositionsCached);
        }
        return validPositionsCached;
    }

    /**
     * Port of {@code PathingBehavior.pathStart()} (baritone/.../behavior/PathingBehavior.java:423-461)
     * — the cell a path is anchored at. It differs from the feet cell only when the feet cell has
     * no floor: standing off the edge of a block, or mid-jump/mid-fall.
     *
     * <p>An earlier comment here claimed tungsten could not have this because "inventing an anchor
     * would be inventing behaviour". That was wrong — the anchor is fully specified upstream and
     * every helper it needs already exists in {@link MovementHelperB}. Note this must NOT be
     * {@code FollowEntityTask.planStart}, which is a structurally similar routine built on
     * {@code PlayerFit} geometry and returning a plain {@code BlockPos}: valid positions are a
     * hash set of {@link BetterBlockPos} with a custom hash, so a plain BlockPos never matches,
     * and the anchor has to be tested with the same block-space predicates the set was built from.
     */
    protected BetterBlockPos pathStart() {
        BetterBlockPos feet = ctx.playerFeet();
        PlayerEntity player = ctx.player();
        if (player == null) {
            return feet;
        }
        net.minecraft.world.WorldView world = player.getWorld();
        if (world == null || MovementHelperB.canWalkOn(world, feet.below())) {
            return feet;
        }
        if (!player.isOnGround()) {
            // mid-jump
            return MovementHelperB.canWalkOn(world, feet.below().below()) ? feet.below() : feet;
        }
        final double playerX = player.getPos().x;
        final double playerZ = player.getPos().z;
        ArrayList<BetterBlockPos> closest = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                closest.add(new BetterBlockPos(feet.x + dx, feet.y, feet.z + dz));
            }
        }
        closest.sort(java.util.Comparator.comparingDouble(pos ->
                ((pos.x + 0.5D) - playerX) * ((pos.x + 0.5D) - playerX)
                        + ((pos.z + 0.5D) - playerZ) * ((pos.z + 0.5D) - playerZ)));
        for (int i = 0; i < 4; i++) {
            BetterBlockPos possibleSupport = closest.get(i);
            double xDist = Math.abs((possibleSupport.x + 0.5D) - playerX);
            double zDist = Math.abs((possibleSupport.z + 0.5D) - playerZ);
            if (xDist > 0.8 && zDist > 0.8) {
                // can't possibly be sneaking off of this one, we're too far away
                continue;
            }
            if (MovementHelperB.canWalkOn(world, possibleSupport.below())
                    && MovementHelperB.canWalkThrough(world, possibleSupport)
                    && MovementHelperB.canWalkThrough(world, possibleSupport.above())) {
                return possibleSupport;   // standing off the edge of a block
            }
        }
        return feet;
    }

    /**
     * Movement.java:112-114. EITHER cell counts — and the second half is what stops a movement
     * declaring UNREACHABLE for the one or two airborne ticks in the middle of its own step.
     * MovementDiagonal is the only live caller and turns a false into an immediate UNREACHABLE
     * that kills the whole chain, which is what the recorded diagonal variance (11 / 19 / 23) was.
     */
    protected boolean playerInValidPosition() {
        return getValidPositions().contains(ctx.playerFeet())
                || getValidPositions().contains(pathStart());
    }

    /** Land movements float toward their destination; a swim controls its own depth. */
    protected void updateWaterInputs(MovementState state) {
        if (MovementHelperB.isLiquid(ctx.world(), ctx.playerFeet())
                && ctx.player().getPos().y < dest.y + 0.6) {
            state.setInput(Input.JUMP, true);
        }
    }

    /**
     * Handles the execution of the latest Movement
     * State, and offers a Status to the calling class.
     *
     * @return Status
     */
    public MovementStatus update() {
        PlayerEntity player = ctx.player();
        if (player == null) {
            // Not upstream: IPlayerContext.player() is never null while pathing, but
            // MinecraftClient.player is (disconnect, world unload). Returning the unchanged status
            // is the no-op; nothing else in this method is safe without a player.
            return currentState.getStatus();
        }
        player.getAbilities().flying = false;
        currentState = updateState(currentState);
        updateWaterInputs(currentState);
        if (player.isInsideWall()) {
            ctx.getSelectedBlock().ifPresent(pos -> switchToBestToolFor(pos, ctx.world().getBlockState(pos)));
            currentState.setInput(Input.CLICK_LEFT, true);
        }

        // If the movement target has to force the new rotations, or we aren't using silent move, then force the rotations
        currentState.getTarget().getRotation().ifPresent(rotation ->
                updateAimTarget(
                        player,
                        rotation,
                        currentState.getTarget().hasToForceRotations()));
        if (kaptainwutax.tungsten.TungstenConfig.get().verboseDebugLogging) {
            logTick(player);
        }
        clearAllKeys();
        // Movement.java:139-148 is `clearAllKeys(); apply; clear; if (complete) clearAllKeys();` —
        // upstream can force the inputs and then take them back, because the force map is consumed
        // a tick later by InputOverrideHandler.onTick. Here the apply IS the tick, and a place click
        // cannot be un-clicked, so the trailing cancellation has to be the guard in front instead.
        // Net behaviour is identical: a completed movement forces no inputs.
        sprintRequested = false;
        if (!currentState.getStatus().isComplete()) {
            armMotionFrame(player);
            sprintRequested = Boolean.TRUE.equals(
                    currentState.getInputStates().get(Input.SPRINT));
            moveTicks++;
            if (sprintRequested) sprintTicks++;
            applyInputs(player, currentState.getInputStates());
        }
        currentState.getInputStates().clear();

        return currentState.getStatus();
    }

    /**
     * Declare the facing this tick's inputs are to be resolved in — the port of
     * {@code LookBehavior.onPlayerRotationMove} (LookBehavior.java:167-173) plus the mixin that
     * consumes it. See {@link #motionYaw} for the trace this was built from.
     *
     * <p>EVERY target counts, forced or not: upstream's hook does not look at the mode either, and
     * the branch that broke nav_bridge is the unforced {@code moveTowards} fall-through. A movement
     * that declares no rotation at all leaves the frame unset and the body walks by the camera, as
     * before.
     */
    private void armMotionFrame(PlayerEntity player) {
        Rotation rotation = currentState.getTarget().getRotation().orElse(null);
        if (rotation == null) {
            return;
        }
        setMotionFrame(rotation.getYaw(), rotation.getPitch());
        if (Math.abs(MathHelper.wrapDegrees(rotation.getYaw() - player.getYaw())) > STEER_REPORT_DEG) {
            motionSteered++;
        }
    }

    private void logTick(PlayerEntity player) {
        Rotation want = currentState.getTarget().getRotation().orElse(null);
        float yawNow = player.getYaw();
        String yaw = want == null
                ? String.format("yaw=%.0f/- err=-", yawNow)
                : String.format("yaw=%.0f/%.0f err=%.0f", yawNow, want.getYaw(),
                        MathHelper.wrapDegrees(want.getYaw() - yawNow));
        StringBuilder keys = new StringBuilder();
        for (Map.Entry<Input, Boolean> e : currentState.getInputStates().entrySet()) {
            if (!Boolean.TRUE.equals(e.getValue())) {
                continue;
            }
            switch (e.getKey()) {
                case MOVE_FORWARD: keys.append('F'); break;
                case MOVE_BACK:    keys.append('B'); break;
                case MOVE_LEFT:    keys.append('L'); break;
                case MOVE_RIGHT:   keys.append('R'); break;
                case JUMP:         keys.append('J'); break;
                case SNEAK:        keys.append('S'); break;
                case SPRINT:       keys.append('P'); break;
                case CLICK_LEFT:   keys.append('a'); break;
                case CLICK_RIGHT:  keys.append('u'); break;
                default: break;
            }
        }
        Vec3d p = player.getPos();
        kaptainwutax.tungsten.Debug.logMessage(String.format(
                "MV %s->%s st=%s feet=%s pos=%.2f,%.2f,%.2f %s keys=%s ground=%b pose=%b",
                src.toString(), dest.toString(), currentState.getStatus(),
                ctx.playerFeet().toString(), p.x, p.y, p.z, yaw,
                keys.length() == 0 ? "-" : keys.toString(),
                player.isOnGround(), player.isInSneakingPose()));
    }

    /** Consecutive prepping ticks spent clicking at a block we cannot aim at. */
    private int blindPrepTicks = 0;

    /**
     * Three seconds -- past any honest aim-and-swing, and under the six after which MovementQueue
     * abandons the whole chain, so this speaks first and the planner gets to route around instead
     * of returning the identical route.
     */
    private static final int BLIND_PREP_LIMIT = 60;

    /** Movements that gave up because the thing in the way could never be aimed at. */
    public static volatile int blindPrepGaveUp;

    protected boolean prepared(MovementState state) {
        if (state.getStatus() == MovementStatus.WAITING) {
            return true;
        }
        boolean somethingInTheWay = false;
        for (BetterBlockPos blockPos : positionsToBreak) {
            if (!ctx.world().getNonSpectatingEntities(FallingBlockEntity.class, new Box(0, 0, 0, 1, 1.1, 1).offset(blockPos)).isEmpty() && PAUSE_MINING_FOR_FALLING_BLOCKS) {
                return false;
            }
            // ...AND YOU CANNOT BREAK A FLUID EITHER. Flowing water fails canWalkThrough, so it
            // lands here and this loop aims at it and holds CLICK_LEFT forever: the block never
            // goes away, prepared() never returns true, and because Movement.updateState returns
            // PREPPING before every subclass's own logic the step also never arrives and never
            // fails. It just sits until the queue's cost+100 timeout. Measured on chase_terrain:
            // the same flat step (-157,60,288)->(-156,60,288) timing out every eight seconds, and
            // rcon says the bot's feet, its head AND the destination are all minecraft:water.
            //
            // Whether a route should go through water is the PLANNER's business. What the
            // executor must not do is spend eight seconds mining something that cannot be mined.
            if (!ctx.world().getFluidState(blockPos).isEmpty()) {
                continue;
            }
            if (!MovementHelperB.canWalkThrough(ctx.world(), blockPos)) { // can't break air, so don't try
                somethingInTheWay = true;
                switchToBestToolFor(blockPos, ctx.world().getBlockState(blockPos));
                Optional<Rotation> reachable = RotationHelper.reachable(ctx.player(), blockPos, ctx.blockReachDistance());
                if (reachable.isPresent()) {
                    Rotation rotTowardsBlock = reachable.get();
                    state.setTarget(new MovementState.MovementTarget(rotTowardsBlock, true));
                    if (ctx.isLookingAt(blockPos) || ctx.playerRotations().isReallyCloseTo(rotTowardsBlock)) {
                        state.setInput(Input.CLICK_LEFT, true);
                    }
                    return false;
                }
                // ⛔⛔ CLICKING AT A BLOCK WE CANNOT EVEN AIM AT IS THE LIVELOCK, AND THE BRANCH
                // MEANT TO CATCH IT IS DEAD CODE. `somethingInTheWay` is set above and BOTH paths
                // return false, so the `if (somethingInTheWay) -> UNREACHABLE` after the loop can
                // only be reached with the flag still false -- checked against all three
                // occurrences in this file. A movement can never report UNREACHABLE for an
                // obstruction it cannot clear.
                //
                // Measured cost: reachable is EMPTY here, so we aim at the block centre and hold
                // CLICK_LEFT at something the crosshair does not land on -- the same blocked ray
                // the captures show as rayOther=3091, blockedBy=minecraft:grass_block. The block
                // never breaks, prepared() never returns true, and since updateState returns
                // before every subclass's logic the step neither arrives nor fails. Six seconds
                // later qNoMove drops the chain, the planner returns the identical route, and the
                // run is spent on that loop: 44 qNoMove per zero-rung run against 0 per scoring
                // one, the body never leaving a seven-block patch at one altitude.
                //
                // Mining a block we CAN see is untouched. Only the blind case changes, and it
                // changes to what the dead branch intended.
                blindPrepTicks++;
                if (kaptainwutax.tungsten.TungstenConfig.get().prepFailsWhenBlind
                        && blindPrepTicks > BLIND_PREP_LIMIT) {
                    blindPrepGaveUp++;
                    state.setStatus(MovementStatus.UNREACHABLE);
                    return true;
                }
                //get rekt minecraft
                //i'm doing it anyway
                //i dont care if theres snow in the way!!!!!!!
                //you dont own me!!!!
                state.setTarget(new MovementState.MovementTarget(RotationHelper.calcRotationFromVec3d(ctx.playerHead(),
                        RotationHelper.getBlockPosCenter(blockPos), ctx.playerRotations()), true)
                );
                // don't check selectedblock on this one, this is a fallback when we can't see any face directly, it's intended to be breaking the "incorrect" block
                state.setInput(Input.CLICK_LEFT, true);
                return false;
            }
        }
        if (somethingInTheWay) {
            // There's a block or blocks that we can't walk through, but we have no target rotation to reach any
            // So don't return true, actually set state to unreachable
            state.setStatus(MovementStatus.UNREACHABLE);
            return true;
        }
        return true;
    }

    public boolean safeToCancel() {
        return safeToCancel(currentState);
    }

    protected boolean safeToCancel(MovementState currentState) {
        return true;
    }

    public BetterBlockPos getSrc() {
        return src;
    }

    public BetterBlockPos getDest() {
        return dest;
    }

    public void reset() {
        currentState = new MovementState().setStatus(MovementStatus.PREPPING);
    }

    /**
     * Calculate latest movement state. Gets called once a tick.
     *
     * @param state The current state
     * @return The new state
     */
    public MovementState updateState(MovementState state) {
        if (!prepared(state)) {
            return state.setStatus(MovementStatus.PREPPING);
        } else if (state.getStatus() == MovementStatus.PREPPING) {
            state.setStatus(MovementStatus.WAITING);
        }

        if (state.getStatus() == MovementStatus.WAITING) {
            state.setStatus(MovementStatus.RUNNING);
        }

        return state;
    }

    public BlockPos getDirection() {
        return getDest().subtract(getSrc());
    }

    /** Movement.java:244-246. {@code bsi.worldContainsLoadedChunk(x, z)} is
     *  {@code provider.isChunkLoaded(x >> 4, z >> 4)} (BlockStateInterface.java:79-81). */
    public void checkLoadedChunk(WorldView world) {
        calculatedWhileLoaded = world.isChunkLoaded(dest.x >> 4, dest.z >> 4);
    }

    public boolean calculatedWhileLoaded() {
        return calculatedWhileLoaded;
    }

    /**
     * Does this movement REQUIRE its {@code positionsToBreak} to be clear before it can run?
     *
     * <p>True for everything that gates on {@code prepared()}, which is the default. False for the
     * movements whose {@code prepared()} is unconditionally true — a diagonal never breaks its
     * corners (upstream prices a diagonal with ONE solid corner as walkable and edges around it),
     * and a fallback steer breaks nothing at all. Both nevertheless DECLARE cells in
     * {@code positionsToBreak}, so a chain vetted on {@code toBreak} alone was being cut at every
     * diagonal that hugs a wall — the common case on terrain, and precisely where the diagonals
     * were meant to add coverage.
     */
    public boolean needsClearBreaks() {
        return true;
    }

    /**
     * Did the movement just executed ask for SPRINT? Read by {@link MovementQueue} straight after
     * {@code update()}, because the input map is CLEARED at the end of it — the queue cannot ask
     * the state afterwards, and asking before would race the movement's own decision.
     */
    public boolean sprintRequested() {
        return sprintRequested;
    }

    /** Ticks a queued movement asked for SPRINT, and ticks one ran at all. A chase that keeps
     *  station 25 blocks behind a sprinting target is a SPEED question, and speed is not
     *  something to A/B on a bimodal metric — it is something to count. */
    public static volatile int sprintTicks, moveTicks;

    private boolean sprintRequested = false;

    public void resetBlockCache() {
        toBreakCached = null;
        toPlaceCached = null;
        toWalkIntoCached = null;
    }

    public List<BlockPos> toBreak(WorldView bsi) {
        if (toBreakCached != null) {
            return toBreakCached;
        }
        List<BlockPos> result = new ArrayList<>();
        for (BetterBlockPos positionToBreak : positionsToBreak) {
            if (!MovementHelperB.canWalkThrough(bsi, positionToBreak.x, positionToBreak.y, positionToBreak.z)) {
                result.add(positionToBreak);
            }
        }
        toBreakCached = result;
        return result;
    }

    public List<BlockPos> toPlace(WorldView bsi) {
        if (toPlaceCached != null) {
            return toPlaceCached;
        }
        List<BlockPos> result = new ArrayList<>();
        if (positionToPlace != null && !MovementHelperB.canWalkOn(bsi, positionToPlace.x, positionToPlace.y, positionToPlace.z)) {
            result.add(positionToPlace);
        }
        toPlaceCached = result;
        return result;
    }

    public List<BlockPos> toWalkInto(WorldView bsi) { // overridden by movementdiagonal
        if (toWalkIntoCached == null) {
            toWalkIntoCached = new ArrayList<>();
        }
        return toWalkIntoCached;
    }

    public BlockPos[] toBreakAll() {
        return positionsToBreak;
    }

    // ------------------------------------------------------------------------------------------
    // Adapters. Everything below stands in for a baritone service tungsten does not have; none of
    // it adds a decision the movement did not make.
    // ------------------------------------------------------------------------------------------

    /**
     * {@code MovementHelper.switchToBestToolFor(ctx, state)} (MovementHelper.java:698-713), which
     * ends in {@code player.getInventory().selectedSlot = ts.getBestSlot(...)}. Tungsten never
     * touches the inventory — altoclef owns the hotbar and registers
     * {@code equipToolHook} for exactly this (TungstenModDataContainer.java:22-30) — so the hook is
     * the port and baritone's {@code ToolSet} is not carried over. The hook must never be able to
     * break mining, hence the swallow (same convention as PathExecutor.java:398-403).
     */
    private static void switchToBestToolFor(BlockPos pos, BlockState state) {
        var hook = TungstenModDataContainer.getEquipToolHook();
        if (hook != null) {
            try {
                hook.accept(pos, state);
            } catch (Throwable ignored) {}
        }
    }

    private static void updateAimTarget(PlayerEntity player, Rotation rotation, boolean force) {
        if (force) {
            WindMouseRotation.get().setTarget(rotation.getYaw(), rotation.getPitch());
        } else {
            float pitch = WalkingView.level(player);
            WindMouseRotation.get().setTargetFast(rotation.getYaw(), pitch);
        }
    }

    static void clearAllKeys() {
        BotTungstenContext bctx = TungstenRuntime.currentOrNull();
        if (bctx == null) {
            return;
        }
        bctx.input().clearMovement();
        bctx.input().abortMining();
    }

    private void applyInputs(PlayerEntity player, Map<Input, Boolean> inputStates) {
        BotTungstenContext bctx = TungstenRuntime.currentOrNull();
        if (bctx == null) {
            return;
        }
        BotInputController ic = bctx.input();
        boolean clickLeft = Boolean.TRUE.equals(inputStates.get(Input.CLICK_LEFT));
        boolean clickRight = Boolean.TRUE.equals(inputStates.get(Input.CLICK_RIGHT));
        if (clickLeft) {
            clickRight = false;
        }
        inputStates.forEach((input, forced) -> {
            switch (input) {
                case MOVE_FORWARD -> ic.setForward(forced);
                case MOVE_BACK -> ic.setBack(forced);
                case MOVE_LEFT -> ic.setLeft(forced);
                case MOVE_RIGHT -> ic.setRight(forced);
                case JUMP -> ic.setJump(forced);
                case SNEAK -> ic.setSneak(forced);
                case SPRINT -> ic.setSprint(forced);
                case CLICK_LEFT, CLICK_RIGHT -> {}
                default -> {}
            }
        });
        if (clickLeft) {
            HitResult over = ctx.objectMouseOver();
            if (over instanceof BlockHitResult bhr && over.getType() == HitResult.Type.BLOCK) {
                ic.mineBlockTick(bhr.getBlockPos(), bhr.getSide());
            } else {
                ic.abortMining();
            }
        } else {
            ic.abortMining();
        }
        blockPlaceHelperTick(player, clickRight);
    }

    private void blockPlaceHelperTick(PlayerEntity player, boolean rightClickRequested) {
        if (rightClickRequested) {
            placeRequested++;
        }
        if (kaptainwutax.tungsten.helpers.BlockPlaceHelper.onCooldown()) {
            if (rightClickRequested) {
                placeOnCooldown++;
            }
            return;
        }
        HitResult mouseOver = ctx.objectMouseOver();
        if (!rightClickRequested || player.hasVehicle() || mouseOver == null || mouseOver.getType() != HitResult.Type.BLOCK) {
            if (rightClickRequested) {
                placeNoHit++;
            }
            return;
        }
        if (kaptainwutax.tungsten.helpers.BlockPlaceHelper.tryPlace((BlockHitResult) mouseOver)) {
            placeClicked++;
        }
    }

    protected static final class PlayerCtx {

        public PlayerEntity player() {
            return TungstenModDataContainer.getPlayer();
        }

        public World world() {
            return TungstenModDataContainer.getWorld();
        }

        public BetterBlockPos playerFeet() {
            PlayerEntity player = player();
            BetterBlockPos feet = new BetterBlockPos(player.getPos().x, player.getPos().y + 0.1251, player.getPos().z);
            try {
                if (world().getBlockState(feet).getBlock() instanceof SlabBlock) {
                    return feet.above();
                }
            } catch (NullPointerException ignored) {}
            return feet;
        }

        public Vec3d playerHead() {
            PlayerEntity player = player();
            return new Vec3d(player.getPos().x, player.getPos().y + player.getStandingEyeHeight(), player.getPos().z);
        }

        public Rotation playerRotations() {
            PlayerEntity player = player();
            return new Rotation(player.getYaw(), player.getPitch());
        }

        public HitResult objectMouseOver() {
            return player().raycast(blockReachDistance(), 1.0F, false);
        }

        public Optional<BlockPos> getSelectedBlock() {
            HitResult result = objectMouseOver();
            if (result != null && result.getType() == HitResult.Type.BLOCK) {
                return Optional.of(((BlockHitResult) result).getBlockPos());
            }
            return Optional.empty();
        }

        public boolean isLookingAt(BlockPos pos) {
            return getSelectedBlock().equals(Optional.of(pos));
        }

        public double blockReachDistance() {
            return player().isCreative() ? 5.0 : BLOCK_REACH_DISTANCE;
        }
    }
}

