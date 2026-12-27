package kaptainwutax.tungsten.task;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.combat.AttackTiming;
import kaptainwutax.tungsten.combat.CombatPathfinder;
import kaptainwutax.tungsten.combat.SafetySystem;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.entity.player.PlayerEntity;
import kaptainwutax.tungsten.helpers.DirectionHelper;
import net.minecraft.block.LadderBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldView;

import java.util.List;

/**
 * Immediate movement while physics A* computes.
 *
 * Priority chain:
 *   1. DIRECT — LOS + distance shrinking + safe → sprint straight at target
 *   2. BFS    — no LOS or danger detected → follow BFS waypoints
 *   3. (stop) — executor ready or path exhausted → hand off to A*
 *
 * Auto-stops when PathExecutor takes over.
 */
public class BlockPathWalker {

    private enum Mode { DIRECT, BFS }

    public static final class State {
        public List<BlockPos> path = null;
        public int waypointIdx = 0;
        public final BlockPos.Mutable scratch2 = new BlockPos.Mutable();
        public boolean active = false;
        public Mode mode = Mode.DIRECT;
        public double lastDistToTarget = Double.MAX_VALUE;
        public int noProgressTicks = 0;
        public Vec3d directTarget = null;
        public boolean liveMode = false;
        public boolean owningMovement = false;
        public boolean navigatorLeg = false;
        public Vec3d liveStuckAnchor = null;
        public int liveStuckTicks = 0;
        public boolean stoppedByBail = false;
        public int dbgN = 0;
    }

    private static State st() {
        return TungstenRuntime.current().walkerState();
    }

    public static volatile int tickOff = 0, tickBfs = 0, tickDir = 0;
    private static final int NO_PROGRESS_LIMIT = 15;
    private static final double MIN_APPROACH_SPEED = 0.03;
    private static final int LIVE_STUCK_LIMIT = 20;
    private static final double LIVE_STUCK_MOVE = 0.5;
    private static final double LIVE_MOVE_GATE = 45.0;
    private static final double NEAR_ZERO_DIST = 0.3;
    public static volatile boolean DEBUG = false;
    public static volatile int walkerHoleHeld = 0;
    public static volatile int walkerHeldAboveWp = 0;
    public static volatile int walkerIntoHole = 0;
    public static volatile int walkerYieldedToExecutor = 0;
    public static volatile int walkerYieldedToMiner = 0;
    public static volatile int dirHazardAhead = 0;
    public static volatile int walkerLavaHeld = 0;
    public static volatile int bfsTicks = 0;
    public static volatile int slimeWpSeen = 0;

    public static void start(Vec3d target, List<BlockPos> blockPath) {
        stop();
        State s = st();
        s.directTarget = target;
        s.path = blockPath;
        s.waypointIdx = (blockPath != null && blockPath.size() > 1) ? 1 : 0;
        s.lastDistToTarget = Double.MAX_VALUE;
        s.noProgressTicks = 0;
        s.liveMode = false;
        s.owningMovement = false;
        s.liveStuckAnchor = null;
        s.liveStuckTicks = 0;
        s.mode = Mode.DIRECT;
        s.active = true;
        Debug.logMessage("Walker: direct->target" +
                (blockPath != null ? " (BFS fallback: " + blockPath.size() + " wp)" : ""));
    }

    public static void steerLive(Vec3d target) {
        if (target == null) return;
        State s = st();
        if (!s.active || s.mode != Mode.DIRECT) {
            start(target, null);
        } else {
            s.directTarget = target;
        }
        s.liveMode = true;
    }

    public static void startBFS(List<BlockPos> blockPath) {
        startBFS(blockPath, false);
    }

    public static void startNavigatorLeg(List<BlockPos> blockPath) {
        if (blockPath == null || blockPath.size() < 2) return;
        startBFS(blockPath);
        st().navigatorLeg = true;
    }

    public static boolean isNavigatorLeg() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.walkerState().active && ctx.walkerState().navigatorLeg;
    }

    public static void startBFS(List<BlockPos> blockPath, boolean ownsMovement) {
        if (blockPath == null || blockPath.size() < 2) return;
        stop();
        State s = st();
        s.path = blockPath;
        s.waypointIdx = 1;
        s.mode = Mode.BFS;
        s.active = true;
        s.owningMovement = ownsMovement;
        Debug.logMessage("Walker: BFS " + blockPath.size() + " wp"
                + (ownsMovement ? " (owns movement)" : ""));
    }

    public static void stop() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return;
        State s = ctx.walkerState();
        if (s.active) {
            releaseKeys();
            var ex = TungstenModDataContainer.getExecutor();
            if (ex != null) ex.onWalkerStopped();
        }
        s.active = false;
        s.navigatorLeg = false;
        s.path = null;
        s.directTarget = null;
        s.waypointIdx = 0;
        s.noProgressTicks = 0;
        s.lastDistToTarget = Double.MAX_VALUE;
        s.liveMode = false;
        s.owningMovement = false;
        s.liveStuckAnchor = null;
        s.liveStuckTicks = 0;
    }

    public static String describeAgainstRoute(BlockPos cell) {
        State s = st();
        List<BlockPos> p = s.path;
        if (!s.active) return "idle";
        if (p == null || p.isEmpty()) return s.mode + " noRoute";
        double best = Double.MAX_VALUE; int bestI = -1;
        for (int i = 0; i < p.size(); i++) {
            BlockPos w = p.get(i);
            double dx = w.getX() - cell.getX(), dz = w.getZ() - cell.getZ(), dy = w.getY() - cell.getY();
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d < best) { best = d; bestI = i; }
        }
        int maxHop = 0;
        for (int i = 1; i < p.size(); i++) {
            BlockPos a = p.get(i - 1), b = p.get(i);
            maxHop = Math.max(maxHop, Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ())));
        }
        int cur = Math.max(0, Math.min(s.waypointIdx, p.size() - 1));
        StringBuilder g = new StringBuilder();
        for (int k = Math.max(0, cur - 1); k <= Math.min(p.size() - 1, cur + 1); k++) {
            BlockPos w = p.get(k);
            g.append(k == cur ? " >" : " ").append(w.getX()).append(',').append(w.getY()).append(',').append(w.getZ());
        }
        return String.format("%s wp%d/%d nearest#%d d%.1f maxHop%d cell=%d,%d,%d route[%s ]", s.mode, s.waypointIdx, p.size(),
                bestI, best, maxHop, cell.getX(), cell.getY(), cell.getZ(), g);
    }

    public static boolean isFollowingRoute() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return false;
        State s = ctx.walkerState();
        return s.active && s.mode == Mode.BFS && s.path != null && !s.path.isEmpty();
    }

    public static List<BlockPos> routeForOverlay() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return null;
        State s = ctx.walkerState();
        return s.active ? s.path : null;
    }

    public static int waypointForOverlay() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? 0 : ctx.walkerState().waypointIdx;
    }

    public static volatile int guardYieldedToRoute = 0;

    public static boolean isRunning() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.walkerState().active;
    }

    public static boolean isLive() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.walkerState().active && ctx.walkerState().liveMode;
    }

    public static boolean wasStoppedByBail() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.walkerState().stoppedByBail;
    }

    public static BlockPos getCurrentWaypoint() {
        State s = st();
        if (s.path == null || s.path.isEmpty()) return null;
        int i = Math.min(s.waypointIdx, s.path.size() - 1);
        return s.path.get(i);
    }

    public static Vec3d getEndpoint() {
        State s = st();
        if (s.path == null || s.path.isEmpty()) return null;
        return Vec3d.ofBottomCenter(s.path.get(s.path.size() - 1));
    }

    /** Ticks sprint was withheld because the cell one past the waypoint is dangerous. */
    public static volatile int walkerNoSprintOvershoot = 0;

    /**
     * Is the cell one past {@code wp}, continuing the direction from the body to it, safe to be
     * carried into? Not a hazard/lava column (RouteHazards) and not the lip of a drop deeper than 3.
     */
    private static boolean overshootSafe(WorldView world, Vec3d body, BlockPos wp) {
        double dx = wp.getX() + 0.5 - body.x, dz = wp.getZ() + 0.5 - body.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        if (h < 0.3) return true;
        int ix = wp.getX() + (int) Math.signum(Math.round(dx / h));
        int iz = wp.getZ() + (int) Math.signum(Math.round(dz / h));
        if (ix == wp.getX() && iz == wp.getZ()) return true;
        BlockPos.Mutable s = new BlockPos.Mutable();
        if (kaptainwutax.tungsten.path.RouteHazards.lethalColumn(world, ix, wp.getY(), iz, s)) return false;
        int fall = kaptainwutax.tungsten.combat.VoidDetector.fallHeight(
                new Vec3d(ix + 0.5, wp.getY(), iz + 0.5), world);
        return fall <= 3;
    }

    // ── tick ─────────────────────────────────────────────────────────────────

    public static void tick(PlayerEntity player) {
        State s = st();
        // WHERE DOES THE CHASE ACTUALLY SPEND ITS TICKS? Three passes aimed a fix at tickBFS
        // before noticing that BOTH of its diagnostics report zero on a failing chase — so the
        // bot is not in that method. Count the modes instead of guessing which one it is in.
        // Per game tick, printed once every 10 s: not the search's inner loop.
        if (!s.active) tickOff++;
        else if (s.mode == Mode.BFS) tickBfs++;
        else tickDir++;
        if (TungstenConfig.get().verboseDebugLogging && ((tickOff + tickBfs + tickDir) % 200 == 0)) {
            Debug.logMessage(String.format("WALKMODE off=%d bfs=%d direct=%d",
                    tickOff, tickBfs, tickDir));
        }
        if (!s.active) return;

        // auto-stop when executor takes over (NON-live only). In live-steer the walker
        // OWNS movement — FollowEntityTask has explicitly stopped the executor — so a
        // 1-tick transient "executor still running" must not yank the walker off.
        if (!s.liveMode && !s.owningMovement && TungstenModDataContainer.isExecutorRunning()) {
            // COUNT THE YIELD. When the MovementQueue refuses a leg the navigator hands it here,
            // so this is the component that is supposed to move the bot -- and on the repro it
            // never does: pdEnter=861 with pdWalking=0, meaning isRunning() was false on every
            // one of 861 driver ticks. If the walker is being started and then yanked off on its
            // very next tick by a physics executor that is itself getting nowhere, that is the
            // whole stall, and it is invisible without a number here.
            walkerYieldedToExecutor++;
            stop();
            return;
        }

        // (Making the walker yield while a place/break queue exists was tried here and
        // measured WORSE — clicks fell from 2 in 28 in-range ticks to 1 in 35. The camera
        // contention is real but this is not the cure.)

        if (s.mode == Mode.DIRECT) {
            tickDirect(player);
        } else {
            tickBFS(player);
        }
    }

    // ── DIRECT: sprint straight at target ────────────────────────────────────

    private static void tickDirect(PlayerEntity player) {
        State s = st();
        if (s.directTarget == null) { switchToBFS(); return; }

        Vec3d playerPos = player.getPos();
        WorldView world = player.getWorld();
        double dist = horizontalDist(playerPos, s.directTarget);
        dev.byakushiki.bot.BotPassage.openAhead(player, s.directTarget);

        // check LOS to the target's BODY CENTRE, not its ground-snapped feet: a
        // ray to the feet clips terrain lips/steps in front and false-negatives on
        // any non-flat ground, so the live chase drops to BFS on rough terrain
        // (RW-9). +1.0 lifts the feet point to roughly mid-body.
        boolean hasLOS = FollowEntityTask.hasLineOfSight(player, s.directTarget.add(0, 1.0, 0));

        // check progress. STATIC target: distance to it should shrink. LIVE (moving)
        // target: distance-shrink is the wrong signal — the target moves — so detect a
        // stall by the BOT's own displacement (pressed against a wall, not advancing).
        double progress = s.lastDistToTarget - dist;
        s.lastDistToTarget = dist;
        boolean stalled;
        if (s.liveMode) {
            // Count a "stuck" tick ONLY when the bot is actually TRYING to move (facing
            // the target / airborne) yet isn't displacing — i.e. pressed against a wall.
            // While it merely PIVOTS to face a target that jumped (face-before-move gates
            // forward), it is NOT stuck; counting that as stuck bails the chase to the 2s
            // physics cooldown and halves the effective speed (bot fell behind a runner).
            float yawNow = AttackTiming.yawTo(playerPos, s.directTarget);
            boolean facingNow = Math.abs(WindMouseRotation.wrapDelta(yawNow - player.getYaw())) < LIVE_MOVE_GATE;
            boolean tryingToMove = facingNow || !player.isOnGround();
            if (!tryingToMove || s.liveStuckAnchor == null
                    || playerPos.distanceTo(s.liveStuckAnchor) > LIVE_STUCK_MOVE) {
                s.liveStuckAnchor = playerPos;
                s.liveStuckTicks = 0;
            } else {
                s.liveStuckTicks++;
            }
            stalled = s.liveStuckTicks >= LIVE_STUCK_LIMIT;
        } else {
            if (progress < MIN_APPROACH_SPEED) s.noProgressTicks++; else s.noProgressTicks = 0;
            stalled = s.noProgressTicks >= NO_PROGRESS_LIMIT;
        }

        // check safety. For a LIVE chase we only guard the IMMEDIATE ground ahead (a few
        // blocks) — far hole/void avoidance is the BFS/physics job. Scanning the WHOLE line
        // to a 20-block-away target made DIRECT bail "danger" on nearly every tick, so the
        // drift-prone physics executor did all the moving (slow, never closed on a runner).
        double toX = s.directTarget.x - playerPos.x, toZ = s.directTarget.z - playerPos.z;
        double horiz = Math.sqrt(toX * toX + toZ * toZ);
        double aheadDist = Math.min(horiz, 4.0);
        BlockPos aheadCheck = (horiz < 0.5)
                ? BlockPos.ofFloored(s.directTarget)
                : BlockPos.ofFloored(new Vec3d(
                        playerPos.x + toX / horiz * aheadDist,
                        s.directTarget.y,
                        playerPos.z + toZ / horiz * aheadDist));
        boolean landingSafe = SafetySystem.isJumpLandingSafe(playerPos, player.getVelocity(), world);
        boolean pathSafe = !SafetySystem.hasHolesOnPath(playerPos, aheadCheck, world);
        // isWalkable needs a SOLID block under the feet — always false mid-air. Evaluating
        // it while airborne false-bailed the live chase at every bunny-hop apex ("danger ->
        // BFS") and armed the 2s steer cooldown, so the drift-prone physics executor did the
        // moving and never closed on a runner (RW-9). Only a danger when actually grounded.
        boolean groundSafe = !player.isOnGround()
                || CombatPathfinder.isWalkable(player.getBlockPos(), world);

        // ⛔ A HOLE IS NOT THE ONLY THING ON A STRAIGHT LINE THAT KILLS (G108 nether, 2026-09-21).
        // DIRECT is the mode this walker STARTS in -- "direct-sprint toward target, BFS path is
        // fallback" -- so on most legs the body is steered at a point with the route's cells never
        // consulted. Its safety gate asked two questions: are there HOLES ahead (hasHolesOnPath),
        // and is the cell I am STANDING IN walkable. Neither sees lava ahead: lava is not a hole,
        // and the standing test only fires once the feet are already in it.
        //
        // Measured with the second-pass lava instrument on the nether stage, two entries, both
        // unambiguous: onGround=1, constant y=52, the body walking 131.7,52.0,153.5 -> 131.5,52.0,
        // 151.3 over ten ticks and into lava at (131,52,151), driver `walker1`, task "Going to
        // biome", and fallHeight at the cell it came from reading 1 -- i.e. flat ground, no drop,
        // nothing in the terrain model objecting. It simply walked in. (This also corrects the
        // earlier attribution of these deaths to Enderman knockback: knockback imparts horizontal
        // velocity and the instrument measured zero, while vgCalls=0 / reposition=0 show the combat
        // pipeline was not driving at all.)
        //
        // CombatPathfinder already owns the hazard predicate and its BFS refuses lava by
        // construction, which is why the FALLBACK route is safe and the direct line is not. So ask
        // the same predicate along the line before sprinting down it, and bail to that safe route.
        // Lethal ahead? The shared baritone-shaped check (RouteHazards), over the next two blocks
        // toward the target -- the stretch the body will cover before it could stop.
        double hazardScan = Math.min(horiz, 2.0);
        boolean hazardAhead = horiz > 0.01 && kaptainwutax.tungsten.path.RouteHazards.segmentLethal(
                world, playerPos, new Vec3d(playerPos.x + toX / horiz * hazardScan, playerPos.y,
                        playerPos.z + toZ / horiz * hazardScan));
        if (hazardAhead) dirHazardAhead++;

        // bail to BFS if: no LOS, stalled, or IMMEDIATE danger
        if (!hasLOS || stalled || !pathSafe || !groundSafe || hazardAhead) {
            if (DEBUG) Debug.logMessage(String.format(
                    "dirBAIL los%d stall%d path%d grnd%d hzd%d d%.1f", hasLOS ? 1 : 0,
                    stalled ? 1 : 0, pathSafe ? 1 : 0, groundSafe ? 1 : 0, hazardAhead ? 1 : 0, dist));
            if (!hasLOS) Debug.logMessage("Walker: no LOS → BFS");
            else if (stalled) Debug.logMessage("Walker: stalled → BFS");
            else if (hazardAhead) Debug.logMessage("Walker: hazard ahead → BFS");
            else Debug.logMessage("Walker: danger → BFS");
            s.stoppedByBail = true;
            switchToBFS();
            return;
        }

        // close enough — done (success, not a bail)
        if (dist < 1.5) {
            s.stoppedByBail = false;
            stop();
            return;
        }

        // movement
        float yaw = AttackTiming.yawTo(playerPos, s.directTarget);
        // FAST nav turn: the 45deg face-before-move gate below only stays open if the
        // camera swings to the new bearing quickly. The slow humanized turn stalled sprint
        // on every bearing change of a moving target, halving chase speed (RW-9, dead
        // setTargetFast). Fast mode still goes through the mouse pipeline (anti-cheat safe).
        WindMouseRotation.get().setTargetFast(yaw, 0);

        // FACE-BEFORE-MOVE (same fix as tickBFS): the humanized WindMouse yaw takes a few
        // frames to converge; pressing forward while it's still off makes the bot chase a
        // moving aim target and SPIN in a circle instead of approaching (the v0.44.0 walker
        // spin, in DIRECT mode). Gate movement on facing while onGround; keep momentum in
        // the air (a jump/leap sets its direction at take-off). Without this, enabling the
        // follow walker would make the combat approach circle the target.
        double yawErr = Math.abs(WindMouseRotation.wrapDelta(yaw - player.getYaw()));
        boolean onGround = player.isOnGround();
        // Keep the strict 45deg gate: a wider gate let the bot sprint while badly mis-aimed
        // and it wandered off-course (even off a ledge). Aligned-only sprint; the turn speed
        // (WindMouse) is what must be fast enough to keep the gate open — see setTargetFast.
        boolean move = (yawErr < 45.0) || !onGround;

        BotInputController ic = TungstenRuntime.current().input();
        ic.setForward(move);
        ic.setSprint(move);
        ic.setBack(false);
        ic.setLeft(false);
        ic.setRight(false);
        ic.setSneak(false);

        boolean canJump = (yawErr < 45.0) && TungstenConfig.get().followJumpingEnabled
                && onGround && landingSafe;
        ic.setJump(canJump);

        if (DEBUG && (s.dbgN++ % 2 == 0)) {
            Vec3d v = player.getVelocity();
            double spd = Math.sqrt(v.x * v.x + v.z * v.z);
            Debug.logMessage(String.format(
                "dir live%d d%.1f yawErr%.0f move%d grnd%d stuck%d spd%.2f los%d",
                s.liveMode ? 1 : 0, dist, yawErr, move ? 1 : 0, onGround ? 1 : 0,
                s.liveStuckTicks, spd, hasLOS ? 1 : 0));
        }
    }

    private static void switchToBFS() {
        State s = st();
        if (s.path != null && s.path.size() >= 2) {
            s.mode = Mode.BFS;
            s.noProgressTicks = 0;
        } else {
            stop();
        }
    }

    // ── BFS: follow waypoints ────────────────────────────────────────────────

    private static void tickBFS(PlayerEntity player) {
        State s = st();
        if (s.path == null || s.waypointIdx >= s.path.size()) {
            stop();
            return;
        }

        // A SLIME PAD IS ONE MANOEUVRE, NOT A RUN OF WAYPOINTS. Hand the whole crossing to
        // the task that keeps heading and throttle across every bounce; the walker cannot,
        // because it re-decides each waypoint independently and bleeds the speed the last
        // bounce needs. Hand over the moment we are standing on the pad, aimed at the first
        // waypoint beyond it whose floor is NOT slime.
        bfsTicks++;
        if (kaptainwutax.tungsten.task.SlimeBounceTask.isActive()) return;
        // TRIGGER ON THE PLAN, NOT ON THE INSTANT. The first version of this asked whether we
        // were STANDING on slime, and it never once fired: on a bouncing pad the bot is
        // airborne almost every tick, so that window barely exists (measured — zero crossings
        // started across three runs). The route itself is the reliable signal: if the waypoint
        // we are heading for stands on slime, this is a crossing.
        if (TungstenConfig.get().slimeCrossing
                && s.path.get(s.waypointIdx) != null
                && player.getWorld().getBlockState(s.path.get(s.waypointIdx).down())
                        .getBlock() instanceof net.minecraft.block.SlimeBlock) {
            slimeWpSeen++;
            BlockPos exit = null;
            for (int i = s.waypointIdx; i < s.path.size(); i++) {
                BlockPos c = s.path.get(i);
                if (!(player.getWorld().getBlockState(c.down()).getBlock()
                        instanceof net.minecraft.block.SlimeBlock)) {
                    exit = c;
                    s.waypointIdx = i;
                    break;
                }
            }
            // THE LEG MAY END ON THE PAD. The walker is given a LEG, not the whole route, and
            // on this course the leg stops on the slime while the ledge belongs to the next
            // one — so "first waypoint past the pad" simply does not exist yet. Measured with
            // counters rather than logs, because the chat drops messages here: the trigger
            // condition was true 59 times in one run and a crossing still never started.
            // Aim at the far end of what we DO know; the navigator re-plans on arrival.
            if (exit == null && !s.path.isEmpty()) exit = s.path.get(s.path.size() - 1);
            if (exit != null) {
                kaptainwutax.tungsten.task.SlimeBounceTask.startTo(exit);
                return;
            }
        }

        BlockPos wp = s.path.get(s.waypointIdx);
        Vec3d wpPos = Vec3d.ofBottomCenter(wp);
        Vec3d playerPos = player.getPos();
        double dist = horizontalDist(playerPos, wpPos);

        // advance waypoint. WHILE ON A LADDER, HORIZONTAL DISTANCE MEANS NOTHING: every cell
        // of the column shares one x/z, so this test is true from the first tick and would
        // consume the whole climb before a single rung is gained. On a ladder, arrival is a
        // VERTICAL question. (Only ladders are affected — off a ladder this is unchanged.)
        boolean onLadderNow = player.isClimbing();
        // FALLING PAST A LANDING IS NOT ARRIVING AT IT. Waypoints advance on horizontal
        // distance, so while airborne above a landing the walker ticked straight through it
        // and steered at the waypoints BEYOND. Arrival, while we are in the air and the
        // target is genuinely below us, is a vertical question — as on a ladder.
        //
        // This was briefly reverted on a FALSE regression signal: nav_gaps had gone flaky and
        // these walker changes looked responsible. An A/B on the same session settled it —
        // the last known-good build flakes on nav_gaps IDENTICALLY (1 pass in 3) on this
        // stand, which has drifted from ~15 fps to ~9 over a long session. The code was not
        // the cause. Measured effect of keeping this: nav_slime goes from 20.7 blocks short
        // with a void fall on every run, to 8.0-8.4 short with no falls at all, 3 runs of 3.
        // (Releasing the hold once we had flown PAST the waypoint was tried — the trace shows
        // the bot crossing its held waypoint five blocks up, steering back and walking off the
        // pad. Releasing measured WORSE, 3 failures in 3 against 1 landing in 3, so it is not
        // kept. Both behaviours are the same missing thing: the walker has no model of a
        // BOUNCING surface, and no rule bolted onto generic walking will give it one.)
        boolean fallingToward = !player.isOnGround() && (playerPos.y - wpPos.y) > 1.0;
        // ADVANCE ON OCCUPANCY — CORRECT, BUT IT CANNOT LAND ALONE. Ported from baritone's
        // PathExecutor.onTick (:102, plus the skip-forward scan at :115-123). It fixes a real
        // defect: a 1.5-block radius consumes a TWO-CELL leg without a step, which is why the bot
        // parked 0.56 blocks short of every bridge lip ("PLACEWAIT against=12,-61 feet=11,-60").
        // With it the bot does reach the lip — and then walks straight through it into the void,
        // because nothing reliably sneaks there (see the note below on two writers of sneakKey):
        // 22.5 against 11.6 standing. Both halves have to land together, inside one movement,
        // which is unit 2 of docs/BARITONE-PORT-SPEC.md. Kept out until then; falling is worse
        // than standing.
        // ⛔ A WAYPOINT BELOW THE FEET IS REACHED BY GOING DOWN, NOT BY STANDING OVER IT (G53,
        // 2026-09-11). Arrival here is horizontal, so a body hanging on a lip -- its centre
        // already over the column it must drop into, its hitbox still resting on the block
        // behind -- "reached" a waypoint three blocks below it without moving, the leg ended,
        // and the navigator read "no progress", re-planned to the same leg, and gave the route
        // up. tree_drop: the stick five blocks below on the skirt, the bot at (803.1,-54) on
        // the edge of the body layer, "Failed! No block path" fifty times, the drop
        // blacklisted; the same shape as the 14:23 recording on a felled spruce. While the body
        // is ON THE GROUND and the waypoint is clearly lower, keep walking to the waypoint's
        // centre: the hitbox leaves the lip, the body falls, and the airborne rule below takes
        // over until it lands. A ladder keeps its own vertical rule.
        boolean standingAbove = TungstenConfig.get().walkerDescentNeedsDescent
                && player.isOnGround() && !onLadderNow && (playerPos.y - wpPos.y) > 0.6;
        if (standingAbove) walkerHeldAboveWp++;
        // An ascent must enter its destination cell before handing off the next action.
        // A two-cell walk before a dig was consumed at horizontal distance 0.8 while
        // still one block below the stand. The centering phase cannot perform that jump.
        // Keep the ascent identity after take-off, when comparing only live Y would
        // again accept the waypoint before the body has crossed onto the step.
        boolean ascentNotReached = TungstenConfig.get().walkerAscentNeedsAscent
                && s.waypointIdx > 0 && wp.getY() > s.path.get(s.waypointIdx - 1).getY()
                && !kaptainwutax.tungsten.path.movements.RotationHelper.playerFeet(player).equals(wp);
        // The last walkable stand is an arrival, not an intermediate steering hint.
        // After digging a low tunnel, the 1.5-block radius consumed the remaining
        // two-cell walk 1.2 blocks short; the navigator then reported no progress.
        // Centre on a real stand. Floorless endpoints retain their separate build handoff.
        boolean finalStandNotReached = TungstenConfig.get().walkerFinalStandArrival
                && s.waypointIdx == s.path.size() - 1 && dist > 0.35
                && kaptainwutax.tungsten.helpers.PlayerFit.standable(player.getWorld(), wp);
        boolean wpIsLadder = player.getWorld().getBlockState(wp).getBlock() instanceof LadderBlock;
        boolean nextWpIsLadder = s.waypointIdx + 1 < s.path.size()
                && player.getWorld().getBlockState(s.path.get(s.waypointIdx + 1)).getBlock() instanceof LadderBlock;
        double advanceRadius = wpIsLadder ? 0.55 : (nextWpIsLadder ? 0.55 : 1.5);
        boolean ladderReached = !wpIsLadder
                || (onLadderNow ? Math.abs(playerPos.y - wpPos.y) < 0.4
                        : (player.getBlockPos().getX() == wp.getX()
                           && player.getBlockPos().getZ() == wp.getZ()
                           && Math.abs(playerPos.y - wpPos.y) < 0.6));
        if (dist < advanceRadius && ladderReached
                && (!onLadderNow || Math.abs(playerPos.y - wpPos.y) < 0.4)
                && !fallingToward && !standingAbove && !ascentNotReached && !finalStandNotReached) {
            s.waypointIdx++;
            if (s.waypointIdx >= s.path.size()) {
                stop();
                return;
            }
            wp = s.path.get(s.waypointIdx);
            wpPos = Vec3d.ofBottomCenter(wp);
            // RECOMPUTE, or every test below this line judges the waypoint we just left: the
            // diagnostic caught "dist=0.8" while the new waypoint was 3.8 blocks away, and
            // that stale value also feeds the ladder threshold.
            dist = horizontalDist(playerPos, wpPos);
        }

        // ── LADDER: A COLUMN OF WAYPOINTS HAS NO HORIZONTAL EXTENT ──────────────────
        // Waypoints advance on HORIZONTAL distance (see `dist` above), so a ladder column —
        // every cell sharing one x/z — is swallowed whole in a single tick without the bot
        // gaining a millimetre of height, and the walker then reports "arrived". The bearing
        // is no help either: a waypoint straight overhead has no meaningful yaw.
        // Vanilla climbs by holding forward INTO the ladder — that contact is what grants
        // climbing speed — so aim at the block the ladder hangs on, and advance on VERTICAL
        // arrival instead of horizontal.
        if (player.isClimbing()) {
            BlockPos cell = player.getBlockPos();
            var state = player.getWorld().getBlockState(cell);
            if (!(state.getBlock() instanceof LadderBlock)) {
                BlockPos sameY = new BlockPos(wp.getX(), cell.getY(), wp.getZ());
                var wpSt = player.getWorld().getBlockState(sameY);
                if (wpSt.getBlock() instanceof LadderBlock) {
                    cell = sameY;
                    state = wpSt;
                }
            }
            if (state.getBlock() instanceof LadderBlock) {
                BotInputController lic = TungstenRuntime.current().input();
                boolean wpInColumn = wp.getX() == cell.getX() && wp.getZ() == cell.getZ();
                if (!wpInColumn) {
                    // Reached the target rung height — steer off the ladder toward the exit waypoint.
                    float exitYaw = AttackTiming.yawTo(playerPos, wpPos);
                    WindMouseRotation.get().setTargetFast(exitYaw, 0);
                    lic.setForward(true);
                    lic.setSprint(false);
                    lic.setBack(false);
                    lic.setLeft(false);
                    lic.setRight(false);
                    lic.setSneak(false);
                    lic.setJump(wp.getY() >= cell.getY());
                    return;
                }
                // FACING points AWAY from the block the ladder is fixed to, so push the
                // opposite way to press into it.
                Direction into = state.get(LadderBlock.FACING).getOpposite();
                Vec3d support = Vec3d.ofCenter(cell.offset(into));
                WindMouseRotation.get().setTargetFast(
                        (float) DirectionHelper.calcYawFromVec3d(playerPos, support), 0);

                lic.setForward(true);
                lic.setSprint(false);
                lic.setBack(false);
                lic.setLeft(false);
                lic.setRight(false);
                lic.setSneak(false);
                boolean climbingUp = wp.getY() > cell.getY()
                        || (wp.getY() == cell.getY() && s.waypointIdx + 1 < s.path.size()
                            && s.path.get(s.waypointIdx + 1).getY() >= wp.getY()
                            && playerPos.y < wpPos.y + 0.15);
                // Going up: jump as well as press in. Going down: contact alone is a slow,
                // controlled slide, which is what we want — never jump to descend.
                lic.setJump(climbingUp);

                return;   // the advance above is already vertical-aware on a ladder
            }
        }

        // ONE OWNER OF THE CAMERA AT A TIME. While the executor is in range and aiming at the
        // face it is about to click, the walker must not re-aim at its waypoint — baritone has
        // exactly one thing steering (the movement sets a MovementTarget, LookBehavior applies
        // it) and never two.
        //
        // This was tried before and recorded as a dead end because it measured NEUTRAL. That
        // measurement was worthless: placement at the time FORGED its BlockHitResult and did
        // not care where the camera pointed, so of course nothing changed. With placement going
        // through the game's real ray trace the aim has to converge, and nav_bridge fails
        // outright (11.6 blocks short, twice) while both owners fight for it. Keep WALKING —
        // only the steering is yielded; an earlier attempt returned outright here and was worse.
        var execAim = TungstenModDataContainer.getExecutor();
        // THE MINER GETS THE SAME COURTESY THE PLACER ALREADY HAS.
        // The placer's claim is honoured below and the miner's never was, which is what a viewer
        // sees as the camera looking one way while a block breaks in another, and as the bot
        // shuffling on the spot: DestroyBlockTask holds MOVE_BACK and SNEAK within two blocks of
        // its target while this method holds MOVE_FORWARD toward a waypoint in the same tick.
        // Two writers, last one wins, every tick. Reported from a recording rather than a counter,
        // which is why it survived a whole session of reading numbers.
        boolean placerOwnsAim = (execAim != null && execAim.placingNow)
                || (TungstenConfig.get().walkerYieldsToMiner
                    && TungstenModDataContainer.minerOwnsAim());
        if (TungstenConfig.get().walkerYieldsToMiner && TungstenModDataContainer.minerOwnsAim()) {
            walkerYieldedToMiner++;
        }
        // ONE OWNER OF THE BODY, NOT JUST THE CAMERA. The backplace manoeuvre has to creep the
        // body ~0.3 past the lip — sneaking allows exactly that much, since the box's rear
        // stays supported — and it is the only position from which the block's SIDE face is
        // visible at all. The walker was still pressing towards its waypoint underneath it, and
        // with the placer facing BACK up the bridge those two pushes cancel: measured
        // "called=11041 inRange=11040 clicked=0", eleven thousand ticks in range and the
        // crosshair never once on the right face, because the body never got past the lip.
        //
        // Yielding here was previously recorded as MEASURED WORSE. That measurement was taken
        // while placement forged its hit result and therefore did not care where the body or
        // the camera were; it says nothing about this code.
        if (placerOwnsAim) {
            // Do NOT releaseKeys() here: the placer has already set sneak and MOVE_BACK for
            // this tick, and depending on tick order releasing would wipe the very inputs the
            // manoeuvre needs. Yielding means keeping hands off, not undoing the other owner.
            return;
        }
        dev.byakushiki.bot.BotPassage.openAhead(player, wpPos);
        float yaw = AttackTiming.yawTo(playerPos, wpPos);
        if (!placerOwnsAim) {
            WindMouseRotation.get().setTargetFast(yaw, 0);  // fast nav turn — keep the 45deg gate open
        }

        // FACE-BEFORE-MOVE (on the ground only). The camera turns via WindMouse (humanized,
        // several frames to converge). Pressing forward while the yaw is still off makes the
        // bot walk in the WRONG direction, which shifts the waypoint bearing, which moves the
        // aim target — a feedback SPIN: the bot circles and never converges (white-box trace:
        // yaw swept ~680 deg, position spiralled, climb failed ~40%). So while ON THE GROUND,
        // gate movement on being roughly pointed at the waypoint: pivot in place first, then
        // walk straight. But NEVER cut movement while AIRBORNE — a gap jump / slime bounce
        // sets its direction at take-off, and releasing forward mid-arc kills the momentum
        // and drops the bot short (that killed parkour: course B, slime drop-bounce).
        double yawErr = Math.abs(WindMouseRotation.wrapDelta(yaw - player.getYaw()));
        boolean onGround = player.isOnGround();
        boolean facing = placerOwnsAim || yawErr < 45.0;
        // ⛔ A CELL BELOW IS ENTERED BY A PRECISE WALK, NOT A SPRINT (G65, 2026-09-12). A one-wide
        // hole takes a body only when its whole hitbox is over the air: 0.6 wide in a 1.0 cell is a
        // window of 0.4 in BOTH axes. At sprint speed (0.28 a tick) with a 45-degree facing
        // tolerance the body crosses that window in a tick and lands on the far rim -- buried_goal
        // phase two: the sand over the chest dug open, the body shuffling 859 <-> 861 on either
        // rim for forty seconds, "no progress" every three; and on the 19:00 recording a bot
        // standing over a one-wide shaft with a cobblestone at its bottom, "arrived (1.3)",
        // six and a half minutes. Baritone's MovementDescend walks to the destination's CENTRE
        // at walking pace with its full aim on it, and falls in because it arrives there. Same
        // here: while the waypoint is below the feet and close, no sprint, a tight bearing, no
        // hop, and the waypoint is held (standingAbove, G53) until the body drops.
        boolean intoHole = standingAbove && dist < 1.6;
        if (intoHole) {
            facing = placerOwnsAim || yawErr < 8.0;
            walkerIntoHole++;
        }
        // CLIMBING A STEP. A vanilla step-up is jump + FORWARD PRESSURE: jumping
        // without it just bounces on the spot. Right at the step the horizontal
        // distance is ~0, so the bearing is numerically unstable, `facing` flickers
        // and the forward key was released exactly when it was needed — the bot
        // hammered the jump key with X/Z frozen and Y oscillating for the rest of
        // the run (stand-measured at a 1-block ledge). When the waypoint is higher
        // and we are already on top of it horizontally, push forward regardless.
        boolean climbing = wp.getY() > player.getBlockPos().getY() && dist < 1.6;
        // TODOS.md C5.18, TungstenConfig.walkerFacingBypassNearZeroDist: the SAME numerical-
        // instability class the climbing case above already documents, generalised. A bearing
        // computed from a near-zero horizontal vector carries no usable direction, so gating
        // movement on it can only be wrong -- yet that is exactly the state a live stall was
        // caught in (WALKSTOP dist=0.1 yawErr=180 facing=false). Default false: unmeasured,
        // and this file's own history has more than one "obviously right" fix here that wasn't.
        boolean nearZeroDist = TungstenConfig.get().walkerFacingBypassNearZeroDist
                && dist < NEAR_ZERO_DIST;
        boolean move = facing || !onGround || climbing || nearZeroDist;
        // Do not keep adding speed once we are directly over the landing, or the arc carries
        // us past it. Known limit: on a bounce CHAIN this also throttles above every
        // intermediate hop and the bot bleeds speed, which is why the far ledge is still out
        // of reach. It is nonetheless the better of the two measured states — without it the
        // bot flies past the hop, turns back toward a waypoint now behind it and drops off
        // the pad. The real answer is a bounce chain the executor understands.
        // ...UNLESS that landing is a bouncy one. Cutting the throttle above every hop of a
        // bounce chain bled the bot from 0.25 to 0.00 blocks/tick (airborne trace), so it
        // could never carry speed to the far ledge; letting it run free instead made it fly
        // past the hop and drop off the pad. The world tells the two apart: land on SLIME and
        // you are going straight back up and still need the speed; land on solid ground and
        // you are stopping there.
        if (!onGround && (playerPos.y - wpPos.y) > 1.0 && dist < 1.0
                && !(player.getWorld().getBlockState(wp.down()).getBlock()
                        instanceof net.minecraft.block.SlimeBlock)) {
            move = false;
        }

        // DIRECT LOOKS BEFORE IT SPRINTS; BFS NEVER DID. tickDirect asks SafetySystem for
        // isJumpLandingSafe and hasHolesOnPath before it commits, and this half of the same class
        // asks nothing at all -- it steers at the waypoint it was handed and presses forward.
        // That is fine while the cells it is handed have floors. They do not: a build leg refused
        // by the MovementQueue arrives here, and by construction a bridge's cells are the ones
        // with nothing underneath -- four fifths of them measured floorless on the expansion
        // probe. The bot sprints along them and falls, which on the navigation repro reads as
        // y=127 down to y=118 with health 20 to 5.5, while the target stayed at y=127 throughout.
        //
        // NARROW, BECAUSE A DROP IS SOMETIMES THE ROUTE. hasHolesOnPath trips on a fall of three
        // or more, and nav_descend descends exactly three on purpose -- gating on the predicate
        // alone would break a passing course. What separates them is the WAYPOINT: a planned
        // descent aims at a cell BELOW us, a bridge aims at one level with us and hides the gap
        // in between. Only the second is refused.
        //
        // Refusing means STANDING, which is this file's own measured preference rather than a
        // guess -- the note on sneaking at a lip, below, measures 11.0 standing against 22.5 and
        // 22.5 for the falls. The navigator's watchdog can replan from a bot still on the ground;
        // it can do nothing with one at the bottom of a hole.
        if (kaptainwutax.tungsten.TungstenConfig.get().walkerRefusesHoleOnLevelRun
                && move && onGround
                && wp.getY() >= player.getBlockPos().getY()
                && !wpIsLadder && !nextWpIsLadder && !player.isClimbing()
                && !kaptainwutax.tungsten.task.SlimeBounceTask.isActive()
                && SafetySystem.hasHolesOnPath(playerPos, wp, player.getWorld())) {
            move = false;
            walkerHoleHeld++;
        }
        // ⛔ BARITONE'S PER-TICK CHECK, NOT A GATE OF OUR OWN (G108 nether, 2026-09-23). Both nether
        // lava deaths this method caused -- walking into lava on level ground, and jumping off a
        // ledge over a lake -- were routes nothing re-checked once they were being walked. Baritone
        // re-costs the movement it is on and the next few every tick and cancels the moment one is
        // impossible (PathExecutor.java:196-210). Here: the stretch from the body to this waypoint
        // and on to the next one, against the same predicate the planner uses. Lethal means stand,
        // do not jump, and hand the route back (stop) so the caller plans a new one from the
        // ground -- standing is this file's measured preference over falling.
        Vec3d nextWpPos = s.waypointIdx + 1 < s.path.size()
                ? Vec3d.ofBottomCenter(s.path.get(s.waypointIdx + 1)) : null;
        boolean lavaAhead = onGround && (
                kaptainwutax.tungsten.path.RouteHazards.segmentLethal(player.getWorld(), playerPos, wpPos)
                || (nextWpPos != null && dist < 1.5 && kaptainwutax.tungsten.path.RouteHazards
                        .segmentLethal(player.getWorld(), wpPos, nextWpPos)));
        BotInputController ic = TungstenRuntime.current().input();
        if (lavaAhead) {
            kaptainwutax.tungsten.path.RouteHazards.refusedWalker++;
            walkerLavaHeld++;
            ic.setForward(false);
            ic.setSprint(false);
            ic.setJump(false);
            Debug.logMessage("Walker: route ahead is lethal (hazard) -> stop, replan");
            stop();
            return;
        }
        ic.setForward(move);
        // WHY IS THE BOT STANDING? Measured: on three runs of four it never leaves the pad's
        // lip (minY stays at -53, maxX at 6.7-6.9) even though the drop onto the slime is
        // planned 553 times a run. Standing on the ground with movement NOT pressed is the
        // exact state to explain, so print what the gate saw.
        if (!move && player.isOnGround() && TungstenConfig.get().verboseDebugLogging
                && (s.dbgN++ % 20 == 0)) {
            Debug.logMessage(String.format(
                    "WALKSTOP pos=(%.1f,%.1f) wp=(%d,%d,%d) dist=%.1f yawErr=%.0f facing=%b",
                    playerPos.x, playerPos.z, wp.getX(), wp.getY(), wp.getZ(), dist, yawErr, facing));
        }
        // SNEAKING AT A LIP FROM HERE — MEASURED, PARTIAL, NOT KEPT. The rule itself is right
        // (walking into a floorless cell is a fall, and sneaking cannot leave a ledge) and it did
        // save one run in three: 11.0 standing against 22.5 / 22.5 falls. It cannot be made
        // reliable from this side, because the walker and the placer BOTH write sneakKey in the
        // same tick and the last writer wins — the placer clears it on its exit paths. That is
        // the "exactly one per-tick writer of keys" point from docs/BARITONE-PORT-SPEC.md,
        // measured rather than argued: the fix is unit 2, one movement owning the manoeuvre.
        // ⛔ NO SPRINT WHEN AN OVERSHOOT WOULD LAND IN DANGER -- baritone MovementTraverse :274-277
        // (G108 nether, 2026-09-24). Baritone sprints a traverse only if the cell ONE PAST the
        // destination, in the direction of travel (`into = dest + (dest - src)`), is not something to
        // avoid walking into: a sprinting body carries past its target, and if that carry ends in
        // lava it is not worth the speed. This walker sprinted unconditionally. The nether measured
        // what that costs: a sprint jump by the walker (takeoff vel 0.037,+0.165,-0.171, walker=true)
        // off the top of a step and 20 blocks down into lava. Tungsten's executor also drifts where
        // baritone's does not, so the overshoot cell must be neither lethal (RouteHazards) nor the lip
        // of a drop deeper than 3.
        boolean overshootSafe = overshootSafe(player.getWorld(), playerPos, wp);
        if (!overshootSafe && move) walkerNoSprintOvershoot++;
        boolean finalWp = s.waypointIdx == s.path.size() - 1;
        boolean needJumpUp = wp.getY() > player.getBlockPos().getY();
        // Slow to a walk when approaching the final 0.35-radius stand of a leg so we don't sprint past it and spin 180°.
        boolean nearFinalWp = finalWp && !needJumpUp && dist < 1.8;
        ic.setSprint(move && !climbing && !intoHole && overshootSafe && !nearFinalWp
                && !wpIsLadder && !nextWpIsLadder);   // sprint-jump overshoots a ledge, and a hole
        ic.setBack(false);
        ic.setLeft(false);
        ic.setRight(false);
        ic.setSneak(false);

        // DIAGNOSTIC: the harness samples roughly every 3 s because each sample is a py4j
        // round trip, which is far too coarse to see a fall — two samples showed the bot on
        // the lip and then 16 blocks away and 57 down, with no way to tell whether it ever
        // touched the pad in between. Print the actual flight, tick by tick.
        if (!onGround && TungstenConfig.get().verboseDebugLogging && (s.dbgN++ % 4 == 0)) {
            Vec3d vv = player.getVelocity();
            Debug.logMessage(String.format(
                    "AIR pos=(%.1f,%.1f,%.1f) vel=(%.2f,%.2f,%.2f) wp=(%d,%d,%d) idx=%d/%d",
                    playerPos.x, playerPos.y, playerPos.z, vv.x, vv.y, vv.z,
                    wp.getX(), wp.getY(), wp.getZ(), s.waypointIdx, s.path.size()));
        }

        boolean sharpTurnAhead = false;
        if (nextWpPos != null && !needJumpUp && dist < 2.6) {
            float yawNext = AttackTiming.yawTo(wpPos, nextWpPos);
            sharpTurnAhead = Math.abs(WindMouseRotation.wrapDelta(yawNext - yaw)) > 35.0;
        }
        // Avoid starting a flat bunny-hop right into the final stand of a leg or a sharp corner.
        boolean finalFlatApproach = finalWp && !needJumpUp && dist < 2.6;
        // YOU STEP OFF A HIGH LEDGE, YOU DO NOT LEAP OFF IT. A sprint-jump at a lip adds
        // height and forward momentum and stretches the arc far past the target — measured
        // on the bounce course at ~0.4 blocks/tick where a walk carries 0.28. Only a REAL
        // drop is meant here: a gap whose far side sits a block lower still has to be
        // jumped, so the line is drawn at two blocks, not at any descent at all.
        boolean droppingTo = wp.getY() < player.getBlockPos().getY() - 2;
        boolean canJump = (facing || climbing) && TungstenConfig.get().followJumpingEnabled
                && onGround && !droppingTo && !intoHole && !finalFlatApproach && !sharpTurnAhead
                && !wpIsLadder && !nextWpIsLadder
                && (needJumpUp || SafetySystem.isJumpLandingSafe(
                        playerPos, player.getVelocity(), player.getWorld()));
        // ⛔ IN A LIQUID THERE IS NO GROUND TO JUMP FROM (2026-10-27). canJump needs onGround, which
        // is false while floating, so a waypoint one block up from a lava pool was walked into face
        // first with no jump: measured on 0.95.65 from repro-lava-stuck-cell, "wlk i1/2 d0.9
        // wp(-250,26,1105) g0 j0 v(0.00,-0.04,0.00)" tick after tick until the bot burned to death
        // 0.9 blocks from the shore. Ported from baritone Movement.java:125-127: feet in liquid and
        // below the destination + 0.6 -> hold jump (swim up), whatever the ground says.
        if (!canJump && TungstenConfig.get().walkerJumpsInLiquid
                && !player.getWorld().getFluidState(player.getBlockPos()).isEmpty()
                && playerPos.y < wp.getY() + 0.6) {
            canJump = true;
        }
        ic.setJump(canJump);

        if (DEBUG && (s.dbgN++ % 3 == 0)) {
            Vec3d v = player.getVelocity();
            Debug.logMessage(String.format(
                "wlk i%d/%d d%.1f wp(%d,%d,%d) g%d j%d yaw%.0f>%.0f v(%.2f,%.2f,%.2f) p(%.1f,%.1f,%.1f)",
                s.waypointIdx, s.path.size(), dist, wp.getX(), wp.getY(), wp.getZ(),
                player.isOnGround() ? 1 : 0, canJump ? 1 : 0,
                player.getYaw(), yaw, v.x, v.y, v.z,
                playerPos.x, playerPos.y, playerPos.z));
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static double horizontalDist(Vec3d a, Vec3d b) {
        double dx = a.x - b.x;
        double dz = a.z - b.z;
        return Math.sqrt(dx * dx + dz * dz);
    }

    private static void releaseKeys() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.input().clearMovement();
        }
        WindMouseRotation.get().clearTarget();
    }
}

