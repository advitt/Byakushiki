package kaptainwutax.tungsten.path.movements;

import java.util.ArrayList;
import java.util.List;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.util.WindMouseRotation;
import kaptainwutax.tungsten.world.BetterBlockPos;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.WorldView;

/**
 * What the planner hands over: an ORDERED chain of {@link Movement}s, of which exactly one is
 * ticked per client tick. Port of the node-advance half of
 * {@code baritone/src/main/java/baritone/behavior/PathingBehavior.java} +
 * {@code baritone/src/main/java/baritone/pathing/path/PathExecutor.java} (onTick at :106-232),
 * reduced to what a chain of {@link MovementTraverse} needs — BARITONE-PORT-SPEC.md unit 2,
 * {@code movements/MovementQueue.java}.
 *
 * <p><b>Why this class is the point of the whole port.</b> Tungsten's bridge used to be two
 * components: {@code BlockPathWalker} moved the body, {@code PathExecutor.tickPlacing} owned the aim
 * and the click, and they negotiated through a shared flag. The seam measured
 * {@code called=11041 inRange=11040 clicked=0} (spec pitfall P1) — eleven thousand ticks in range,
 * zero clicks, because the tick in which the aim was right was never the tick in which the body was.
 * Here ONE object owns the whole step: {@link Movement#update()} is the only thing that writes keys
 * or the camera target, and it decides walk-vs-break-vs-side-place-vs-sneak-backplace itself, every
 * tick, from world state. Whatever ticks this queue MUST therefore suppress every other per-tick
 * input writer for that tick — that is the caller's half of the contract (MixinClientPlayerEntity
 * skips {@code BlockPathWalker.tick} and {@code EXECUTOR.tick} while {@link #isRunning()}).
 *
 * <h2>Ported behaviours, and why each one is load-bearing</h2>
 * <ul>
 *   <li><b>SUCCESS advances and re-enters in the SAME tick</b> (PathExecutor.java:214-219, which
 *       recurses into {@code onTick()}). Without it every step boundary costs a tick in which no key
 *       is pressed — at the stand's measured 10 fps that is a visible stutter per block, and on a
 *       sneak-bridge a released SNEAK for one tick is a fall.</li>
 *   <li><b>The snap loops</b> (PathExecutor.java:126-146): if the feet are not in the current
 *       movement's valid positions, look for a LATER movement that contains them (overshoot: the bot
 *       was carried two cells) and then for an EARLIER one (knockback, lag teleport). Upstream scans
 *       backwards first; both directions are copied because either one alone deadlocks the chain.</li>
 *   <li><b>The timeout is upstream's, not a watchdog</b> (PathExecutor.java:159-166): a movement is
 *       cancelled once it has run longer than its own cost estimate plus
 *       {@code movementTimeoutTicks = 100} (Settings.java:340). It is a per-movement budget derived
 *       from the price the planner paid, which is why it is not a reactive hack.</li>
 * </ul>
 *
 * <h2>Divergences, recorded not faked</h2>
 * <ul>
 *   <li>Upstream re-uses the path's own cost estimate. Here the estimate comes from
 *       {@link Movement#getCost(net.minecraft.world.WorldView, ClientPlayerEntity)} at start time,
 *       and it is CLAMPED to {@link #MAX_COST_ESTIMATE}: tungsten's planner, not
 *       {@code MovementTraverse.cost}, decided this edge was possible, so the movement's own price
 *       may be {@code COST_INF} for a cell whose floor the route is about to lay. An unclamped
 *       {@code COST_INF + 100} is a movement that never times out.</li>
 *   <li>No {@code PathingBehavior} means no recalculation from inside the queue. On
 *       {@code UNREACHABLE}/{@code FAILED}/timeout the queue simply stops; {@code FastNavigator}
 *       sees it go idle and replans from the bot's real position, which is the same closed loop one
 *       level up.</li>
 *   <li>Only {@link MovementTraverse} edges are accepted ({@link #traversePrefix}). Every other edge
 *       kind — parkour, ladder, slime, diagonal, pillar — keeps its current path, which is what
 *       makes this port incapable of regressing those courses by construction (spec unit 2).</li>
 * </ul>
 */
public final class MovementQueue {

    /**
     * {@code Baritone.settings().movementTimeoutTicks} (Settings.java:340) — default 100.
     */
    private static final int MOVEMENT_TIMEOUT_TICKS = 100;

    /**
     * Ceiling on the cost estimate the timeout is built from. See the divergence note above: a
     * bridge step is priced against a floor that does not exist yet, so its own
     * {@code MovementTraverse.cost} can be {@code COST_INF}. 60 ticks is three seconds at 20 tps,
     * comfortably above the ~35-tick price of a real backplace.
     */
    private static final double MAX_COST_ESTIMATE = 60.0;

    /**
     * How many times {@link #tick} may advance within one client tick. Upstream recurses into
     * {@code onTick()} and is bounded by the path length; this is the same bound made explicit so a
     * movement that reports SUCCESS without the feet ever moving cannot spin.
     */
    private static final int MAX_ADVANCES_PER_TICK = 8;

    // ---------------------------------------------------------------------------------------
    // Telemetry. Read over py4j as `placeStats` — the counters that told us the split path was
    // broken (clicked=0) have to keep telling us the truth about the replacement.
    // ---------------------------------------------------------------------------------------
    public static volatile int qStarted, qSteps, qSuccess, qUnreachable, qTimeout, qTicks;
    /** Steps completed while the body has not left the cell it started the chain in. A route that
     *  is being consumed rather than walked shows up here and nowhere else. */
    public static volatile int qBurnedInPlace;
    /**
     * WHY the queue handed the body back, split three ways. {@code qUnreachable} lumped them
     * together and the lump was unreadable: a chase measured 481 starts for 53 steps, and "454
     * hand-backs" cannot tell you whether the chain was aimed at the wrong cell to begin with,
     * whether a movement declared itself impossible, or whether the body drifted off the route.
     * Those have three different fixes, so they get three counters.
     */
    public static volatile int qLost, qStatusFail, qRefused;
    /** Edges dropped because no movement class matches their shape (a running jump, today). */
    public static volatile int qNoClass;

    /** Zero-length route edges stepped over; reads 0 with queueSkipsNullEdges off. */
    public static volatile int qNullEdge;

    /**
     * Straight runs put back into a compressed route: cells added, runs expanded, and runs left
     * alone because the ground under them was not there. The third number is the guard doing its
     * job, and a high one means the planner really is asking for leaps rather than corridors.
     */
    public static volatile int qExpandedCells, qExpandedRuns, qExpandRefused;

    /** Expanded cells that had no floor under them -- each one is a bridge the executor must build. */
    public static volatile int qExpandNoFloor;

    /** Legs whose leading cells were stale and got dropped so the route starts at the body. */
    public static volatile int qRebased;
    /** Legs refused because the body was nowhere on the route at all. */
    public static volatile int qOffRoute;

    /** Chains that asked the navigator to replan from the body after reporting UNREACHABLE. */
    public static volatile int qUnreachReplan;

    /** One worked example of a floorless expansion: the edge, and the cell whose floor is missing. */
    public static volatile String qExpandSample = "-";

    /** Signed dx,dy,dz of every edge truncated for want of a movement class, tallied by shape. */
    private static final java.util.Map<String, Integer> noClassShapes =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());

    /** The truncating shapes this run, commonest first -- the queue's own to-do list. */
    public static String noClassShapes() {
        synchronized (noClassShapes) {
            return noClassShapes.entrySet().stream()
                    .sorted((x, y) -> y.getValue() - x.getValue())
                    .limit(8)
                    .map(e -> e.getKey() + "x" + e.getValue())
                    .reduce((x, y) -> x + " " + y).orElse("(none)");
        }
    }

    public static void clearNoClassShapes() {
        synchronized (noClassShapes) {
            noClassShapes.clear();
        }
    }

    /** Parkour edges DISPATCHED as a running jump. Read as the 4th of mq's parkour triple. */
    public static volatile int qParkour;

    /** Edges DISPATCHED that admission would have refused. Any non-zero value is a contradiction. */
    public static volatile int qAdmitMismatch;

    /** Ticks the head movement spent PREPPING (pressing nothing) against RUNNING. Read as qPrep. */
    public static volatile int qPrepTicks, qRunTicks;
    /** {@link #qRefused} split by cause: the route was shorter than two cells, or the vetting
     *  left nothing executable. Same reasoning as the split above — one number, two fixes. */
    public static volatile int qShort, qVetoed;

    /** {@code MAX_DIST_FROM_PATH} / {@code MAX_MAX_DIST_FROM_PATH} / {@code MAX_TICKS_AWAY}
     *  (PathExecutor.java:51-61). 200 ticks is upstream's ten seconds. */
    private static final double MAX_DIST_FROM_PATH = 2;
    private static final double MAX_MAX_DIST_FROM_PATH = 3;
    private static final int MAX_TICKS_AWAY = 200;

    public static final class State {
        public final List<Movement> movements = new ArrayList<>();
        public volatile boolean running = false;
        public int index = 0;
        public BetterBlockPos chainStartFeet = null;
        public BetterBlockPos lastTickFeet = null;
        public int ticksNotMoving = 0;
        public final java.util.Deque<String> stuckScenes = new java.util.ArrayDeque<>();
        public volatile String lastTickKeys = "?";
        public int ticksOnCurrent = 0;
        public double lastTickX = Double.NaN, lastTickZ = Double.NaN;
        public int ticksAway = 0;
        public int costEstimateIndex = -1;
        public double currentCostEstimate = MAX_COST_ESTIMATE;
    }

    private static State st() {
        return TungstenRuntime.current().queueState();
    }

    private static State stOrNull() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.queueState();
    }

    /** Remaining movement destinations for debug path rendering. */
    public static List<BlockPos> remainingWaypointsForOverlay() {
        State s = stOrNull();
        if (s == null || !s.running || s.movements.isEmpty()) return null;
        List<BlockPos> out = new ArrayList<>();
        for (int i = Math.max(0, s.index); i < s.movements.size(); i++) {
            out.add(s.movements.get(i).getDest().toImmutable());
        }
        return out;
    }

    /** Human-readable active queue progress for the debug HUD. */
    public static String summaryForOverlay() {
        State s = stOrNull();
        if (s == null || !s.running) return null;
        return String.format("Queue(%d/%d)", Math.min(s.index + 1, s.movements.size()), s.movements.size());
    }

    /** Body to the current movement's destination, then on through the next three (baritone lookahead). */
    private static boolean queueAheadLethal(State s, PlayerEntity player, int index) {
        var w = player.getWorld();
        net.minecraft.util.math.Vec3d prev = player.getPos();
        for (int i = index; i < Math.min(s.movements.size(), index + 4); i++) {
            var d = s.movements.get(i).getDest();
            net.minecraft.util.math.Vec3d next = new net.minecraft.util.math.Vec3d(d.getX() + 0.5, d.getY(), d.getZ() + 0.5);
            if (kaptainwutax.tungsten.path.RouteHazards.segmentLethal(w, prev, next)) return true;
            prev = next;
        }
        return false;
    }
    /** Chains abandoned because the body would not leave its cell. Read as qNoMove. */
    public static volatile int qStuckNoMove;
    /**
     * How long the body may fail to change cell while the queue is actively steering.
     *
     * <p>Six seconds. A legitimate step is about ten ticks; a break-and-step or a place can take a
     * few seconds; ninety seconds is what the bench calls a stall. This sits well above the
     * slowest honest movement and far below the point where a run is lost.
     */
    private static final int MAX_TICKS_NOT_MOVING = 120;

    /** Drop the recorded scenes; called by the per-run counter reset so they cannot outlive a run. */
    public static void clearStuckScenes() {
        State s = stOrNull();
        if (s == null) return;
        s.stuckScenes.clear();
        s.lastTickKeys = "?";
    }

    private static void recordStuckScene(State s, BetterBlockPos feet) {
        try {
            var world = TungstenModDataContainer.getWorld();
            if (world == null || feet == null) return;
            java.util.function.Function<BlockPos, String> name = bp -> {
                String id = net.minecraft.registry.Registries.BLOCK
                        .getId(world.getBlockState(bp).getBlock()).getPath();
                return id.length() > 14 ? id.substring(0, 14) : id;
            };
            Movement cur = s.index < s.movements.size() ? s.movements.get(s.index) : null;
            BlockPos want = cur != null ? cur.dest : null;
            BlockPos from = cur != null ? cur.src : null;
            String dir = "-";
            if (want != null && from != null) {
                int dx = want.getX() - from.getX(), dz = want.getZ() - from.getZ();
                int dy = want.getY() - from.getY();
                dir = (dx != 0 ? (dx > 0 ? "E" : "W") : "") + (dz != 0 ? (dz > 0 ? "S" : "N") : "")
                        + (dy != 0 ? (dy > 0 ? "+" : "-") : "=");
                if (dir.isEmpty()) dir = "same";
            }
            String keys = s.lastTickKeys;
            String who = "-";
            try {
                Movement m = cur;
                if (m != null) {
                    String cn = m.getClass().getSimpleName();
                    who = cn.replace("Movement", "") + "/" + m.statusForDiagnostics()
                            + "/idx" + s.index + "of" + s.movements.size();
                }
            } catch (Exception ignored) {
                // an instrument never breaks the tick it rides on
            }
            String look = "?";
            try {
                var pl = TungstenModDataContainer.getPlayer();
                if (pl != null && cur != null) {
                    double ddx = (cur.dest.x + 0.5) - pl.getX();
                    double ddz = (cur.dest.z + 0.5) - pl.getZ();
                    float wantYawDeg = (float) Math.toDegrees(-Math.atan2(ddx, ddz));
                    look = String.format(java.util.Locale.ROOT, "%+.0f coll:%s v:%.2f",
                            net.minecraft.util.math.MathHelper.wrapDegrees(
                                    wantYawDeg - pl.getYaw()),
                            pl.horizontalCollision ? "Y" : "n",
                            Math.hypot(pl.getVelocity().x, pl.getVelocity().z));
                }
            } catch (Exception ignored) {
                // an instrument never breaks the tick it rides on
            }
            s.stuckScenes.addLast("on:" + name.apply(feet.down()) + " in:" + name.apply(feet)
                    + " head:" + name.apply(feet.above()) + " go:" + dir + " off:" + look
                    + " " + keys + " " + who);
            while (s.stuckScenes.size() > 4) s.stuckScenes.removeFirst();
        } catch (Exception ignored) {
            // an instrument never breaks the tick it rides on
        }
    }

    /** The last four stuck scenes, or "-" if the body has never refused to move. */
    public static String stuckScenes() {
        State s = stOrNull();
        if (s == null || s.stuckScenes.isEmpty()) return "-";
        return String.join(";", s.stuckScenes);
    }

    /** Chains abandoned because the body was MOVED rather than walked. Read as qTeleport. */
    public static volatile int qTeleported;
    private static final double TELEPORT_JUMP = 8.0;

    private MovementQueue() {}

    public static volatile int qNullRoute;

    public static boolean isRunning() {
        State s = stOrNull();
        return s != null && s.running;
    }

    /** A copy of the queued movements from the current one on, for the overlay; empty when idle. */
    public static List<Movement> remainingForOverlay() {
        State s = stOrNull();
        if (s == null || !s.running) return java.util.Collections.emptyList();
        synchronized (s.movements) {
            int from = Math.max(0, Math.min(s.index, s.movements.size()));
            return new ArrayList<>(s.movements.subList(from, s.movements.size()));
        }
    }

    public static boolean safeToCancel() {
        State s = stOrNull();
        if (s == null) return true;
        synchronized (s.movements) {
            return !s.running || s.index >= s.movements.size() || s.movements.get(s.index).safeToCancel();
        }
    }

    /** Which step of the chain is being executed, and how long it is. Diagnostics only. */
    public static int getIndex() {
        State s = stOrNull();
        return s == null ? 0 : s.index;
    }

    public static int size() {
        State s = stOrNull();
        return s == null ? 0 : s.movements.size();
    }

    /**
     * How many of {@code cells} a chain of {@link MovementTraverse} can cover, counting from the
     * front: 0 if the list is too short, otherwise 1 + the number of leading edges that are a
     * same-Y cardinal step. The planner calls this BEFORE committing a leg to the queue, because a
     * chain that stops short of the cell that needs a block placed would hand the bridge back to
     * the split path anyway — and a chain of length 1 would replan the same dead end forever.
     */
    /** Edge-shape histogram over every route offered to the queue. Which class buys the most is a
     *  question with an answer, and 4% coverage said the prefix RULE was the ceiling — this says
     *  which shapes the routes are actually made of, so the next class is chosen by count and not
     *  by guess. Telemetry only. */
    public static volatile int edgeTraverse, edgeAscend, edgeDescend, edgeDiagonal, edgeOther;

    /** Count the shapes of every edge in a route. Called from the planners' telemetry, not here. */
    public static void histogram(List<BlockPos> cells) {
        if (cells == null || cells.size() < 2) return;
        for (int i = 1; i < cells.size(); i++) {
            BlockPos a = cells.get(i - 1), b = cells.get(i);
            if (isTraverseEdge(a, b)) edgeTraverse++;
            else if (isAscendEdge(a, b)) edgeAscend++;
            else if (isDescendEdge(a, b)) edgeDescend++;
            else if (isDiagonalEdge(a, b)) edgeDiagonal++;
            else edgeOther++;
        }
    }

    public static int traversePrefix(List<BlockPos> cells) {
        if (cells == null || cells.size() < 2) {
            return 0;
        }
        int covered = 1;
        for (int i = 1; i < cells.size(); i++) {
            if (!isSupportedEdge(cells.get(i - 1), cells.get(i))) {
                break;
            }
            covered++;
        }
        return covered;
    }

    /**
     * A {@link MovementTraverse} is exactly one one-block CARDINAL step at the SAME Y (upstream
     * geometry: {@code positionsToBreak = {dest.above(), dest}}, {@code positionToPlace =
     * dest.below()}). Anything else — a climb, a drop, a diagonal, a parkour gap — is a different
     * movement class that this port does not include yet, and feeding one to a traverse would make
     * it aim at a cell it was never designed for.
     */
    private static boolean isTraverseEdge(BlockPos a, BlockPos b) {
        if (a.getY() != b.getY()) {
            return false;
        }
        return Math.abs(b.getX() - a.getX()) + Math.abs(b.getZ() - a.getZ()) == 1;
    }

    /**
     * One cardinal step UP — {@link MovementAscend}. The queue used to take traverses only, and
     * that was not a small gap: measured on chase_terrain, of 193 route cells across four chase
     * routes it could take TEN. A route over terrain is climbs and drops, so every one of them fell
     * back to the hand-rolled walker.
     */
    /**
     * A PILLAR is straight up in place: same column, one Y higher. Measured on chase_terrain this
     * is what the chase route opens with and it was the single biggest source of hand-backs — 52
     * of them in one run, all {@code MovementFallback (0,88,-283)->(0,89,-283)}, a steer being
     * asked to climb a block it has to BUILD. {@link MovementPillar} was ported long ago; nothing
     * ever dispatched to it, so the step fell through to the fallback and failed every time.
     */
    /**
     * A FALL is a cardinal step down by TWO or THREE. Deliberately disjoint from
     * {@link #isDescendEdge} (exactly -1) so the first-match dispatch chain cannot shadow either,
     * and cardinal only, as upstream — {@code MovementFall} is only ever constructed off
     * {@code MovementDescend.cost}. FastPlanner plans drops to MAX_FALL=3 and until now the
     * executor's deepest drop was one block, so everything deeper met a dumb steer with no fall
     * model at all.
     */
    private static final int MAX_FALL = 3;

    private static boolean isFallEdge(BlockPos a, BlockPos b) {
        int dy = b.getY() - a.getY();
        if (dy > -2 || dy < -MAX_FALL) {
            return false;
        }
        return Math.abs(b.getX() - a.getX()) + Math.abs(b.getZ() - a.getZ()) == 1;
    }

    private static boolean isPillarEdge(BlockPos a, BlockPos b) {
        return b.getY() - a.getY() == 1 && a.getX() == b.getX() && a.getZ() == b.getZ();
    }

    private static boolean isAscendEdge(BlockPos a, BlockPos b) {
        if (b.getY() - a.getY() != 1) {
            return false;
        }
        return Math.abs(b.getX() - a.getX()) + Math.abs(b.getZ() - a.getZ()) == 1;
    }

    /**
     * Any edge this queue has a ported movement class for.
     *
     * ⛔ ASCEND IS PORTED BUT NOT ACCEPTED HERE — MEASURED WORSE, REVERTED. Adding it looked
     * obviously right and the numbers said no, twice over:
     *   * the traversable prefix did NOT grow (64 route cells, 4 taken — the same ~6%), because
     *     traversePrefix counts a CONTIGUOUS run from the start and a terrain route hits its first
     *     DESCEND almost immediately. Ascend alone cannot lengthen that prefix.
     *   * chase_terrain went from 12 freezes to 22.
     * So MovementAscend stays a completed, compiling port unit and is wired in only when
     * MovementDescend and MovementDiagonal join it and a prefix can actually form. Wiring one
     * class of four buys nothing and cost twice the stalls.
     */
    /**
     * One cardinal step DOWN — {@link MovementDescend}. Ascend alone could not lengthen the
     * contiguous prefix at all (64 route cells, 4 taken), because a terrain route meets its first
     * drop almost immediately and the count stops there; climbs and drops only pay off together.
     */
    private static boolean isDescendEdge(BlockPos a, BlockPos b) {
        if (b.getY() - a.getY() != -1) {
            return false;
        }
        return Math.abs(b.getX() - a.getX()) + Math.abs(b.getZ() - a.getZ()) == 1;
    }

    /**
     * One corner step — {@link MovementDiagonal}. Same Y or one up or down, one cell in each of two
     * axes. With traverse, ascend and descend wired the contiguous prefix now breaks here, and open
     * ground is mostly diagonals.
     */
    /**
     * A RUNNING JUMP — {@link MovementParkour}. Straight along one cardinal, two to four cells,
     * level or one up, with the cells in between not walkable.
     *
     * <p>This is the shape {@code mqNoClass} was counting. Measured on a stalled playthrough run:
     * 27 of 28 chains truncated, 25 steps advanced in 160 seconds, the route replanned identically
     * each time. The queue's own comment already named the case from a live run --
     * {@code {90,134,-36} -> {86,135,-34}}, four across and one up -- and there was no class for it.
     *
     * <p>THE GAP IS CHECKED, not assumed. A straight two-to-four cell edge over SOLID ground is not
     * a jump, it is a route the planner shortened, and handing that to a jump would launch the bot
     * over ground it could have walked. So every intermediate cell must be non-walkable for this to
     * claim the edge.
     */
    private static boolean isParkourShape(BlockPos a, BlockPos b) {
        int dy = b.getY() - a.getY();
        if (dy != 0 && dy != 1) {
            return false;
        }
        int dx = b.getX() - a.getX();
        int dz = b.getZ() - a.getZ();
        if (dx != 0 && dz != 0) {
            return false;                       // straight cardinals only
        }
        int d = Math.abs(dx) + Math.abs(dz);
        return d >= 2 && d <= MovementParkour.MAX_DIST;
    }

    /**
     * The shape AND the gap. Admission ({@link #isSupportedEdge}) has no world and asks only the
     * shape; dispatch asks this, because a straight two-to-four cell edge over SOLID ground is not
     * a jump -- it is a route the planner shortened, and launching the bot over ground it could
     * have walked is how a fix becomes a regression.
     */
    private static boolean isParkourEdge(WorldView world, BlockPos a, BlockPos b) {
        if (!isParkourShape(a, b)) {
            return false;
        }
        int dx = b.getX() - a.getX();
        int dz = b.getZ() - a.getZ();
        int d = Math.abs(dx) + Math.abs(dz);
        Direction dir = dx != 0
                ? (dx > 0 ? Direction.EAST : Direction.WEST)
                : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
        for (int i = 1; i < d; i++) {
            BlockPos mid = a.offset(dir, i);
            if (MovementHelperB.canWalkOn(world, mid.down(), world.getBlockState(mid.down()))) {
                return false;                   // walkable ground in between: not a gap
            }
        }
        return true;
    }

    private static boolean isDiagonalEdge(BlockPos a, BlockPos b) {
        int dy = b.getY() - a.getY();
        if (dy < -1 || dy > 1) {
            return false;
        }
        return Math.abs(b.getX() - a.getX()) == 1 && Math.abs(b.getZ() - a.getZ()) == 1;
    }

    private static boolean isSupportedEdge(BlockPos a, BlockPos b) {
        // ⛔ THE NUMBERS THAT USED TO BE QUOTED HERE ARE RETRACTED (register C5.19): every A/B of
        // that session ran against a lever that was never wired, so they compared the build with
        // itself. What was a hypothesis in them has since been CONFIRMED by reading the source:
        // playerInValidPosition() had dropped upstream's `|| contains(pathStart())`, and
        // MovementDiagonal is its only live caller and turns a false into an immediate
        // UNREACHABLE that kills the whole chain. That half is restored; diagonals stay behind
        // the flag only until a genuinely-armed A/B says where they belong.
        var cfg = kaptainwutax.tungsten.TungstenConfig.get();
        // WHOLE-ROUTE MODE: every edge is ours, untyped ones walked by MovementFallback. The
        // contiguous-prefix rule is what capped coverage at 4%, and the tail it gave back went to
        // a walker that measurably cannot cross terrain. See C5.18.
        if (cfg.queueWholeRoute) return true;
        // The planner offers all six cardinal strokes in water. In particular a
        // dive has no land movement class, but MovementSwim already executes it.
        // Admission must agree with dispatch or a roof escape replans forever.
        var world = TungstenModDataContainer.getWorld();
        int strokeLength = Math.abs(b.getX() - a.getX())
                + Math.abs(b.getY() - a.getY()) + Math.abs(b.getZ() - a.getZ());
        if (world != null && strokeLength == 1
                && (MovementHelperB.isLiquid(world, a) || MovementHelperB.isLiquid(world, b))) {
            return true;
        }
        if (isTraverseEdge(a, b)) return true;
        // A PILLAR IS AN ACCEPTED EDGE, NOT JUST A DISPATCHABLE ONE. The dispatch switch below
        // has known isPillarEdge since the pillar fix, but admission is what decides how much of
        // a route becomes a chain at all — so a straight-up edge still ENDED the prefix, and if
        // it came first the chain was refused outright. MovementPillar was reachable only with
        // queueWholeRoute on. That is also why ladders were unclimbable through the queue:
        // MovementPillar owns ladders and vines too.
        if (isPillarEdge(a, b)) return true;
        // A PARKOUR EDGE MUST BE ADMITTED, NOT ONLY DISPATCHABLE -- the same lesson as the pillar
        // note directly above. mqNoClass=27 of 28 chains truncated at this shape; wiring only the
        // dispatch would leave the prefix ending in exactly the same place.
        if (kaptainwutax.tungsten.TungstenConfig.get().queueParkour && isParkourShape(a, b)) return true;
        if (cfg.queueClimbs && (isAscendEdge(a, b) || isDescendEdge(a, b))) return true;
        // FALLS ARE ADMITTED AGAIN. They were pulled for one build after 25 of 26 chains died on
        // the timeout with the feet never leaving the lip — but MovementFall was not the culprit:
        // VoidGuard ran after the queue on every punk tick, un-pressed the MOVE_FORWARD the
        // movement had just declared and forced SNEAK, because a planned 3-block drop reads as
        // fallHeight 4 against its hardcoded limit of 3. Fixed at that call site
        // (MixinClientPlayerEntity), where the same exemption already covered every other driver.
        if (cfg.queueClimbs && isFallEdge(a, b)) return true;
        // ⛔ (previous retraction, kept for the record)
        // MEASURED 2026-08-02, MovementFall DOES NOT MOVE.
        // Armed for one chase: 25 of 26 chains died on the queue's timeout and EVERY ONE was a
        // MovementFall that never left the lip — "step 0 has taken too long (161 ticks) ...
        // (-248,105,285)->(-247,102,285), feet (-248,105,285)". freezes 20 with falls admitted
        // against 3 for the plain walker in the same batch. The class stays in the tree, the
        // dispatch below stays wired, but nothing routes to it until the reason it never starts
        // is found — a class that stands still for eight seconds is worse than no class.
        // if (cfg.queueClimbs && isFallEdge(a, b)) return true;
        return cfg.queueDiagonals && isDiagonalEdge(a, b);
    }

    /**
     * Take over the given cell chain. Returns the number of movements actually queued (0 = refused,
     * and the caller must keep its existing route). The chain is truncated at the first non-traverse
     * edge rather than skipped over: the queue owns a contiguous run or nothing.
     */
    public static int start(List<BlockPos> cells) {
        return start(cells, kaptainwutax.tungsten.TungstenConfig.get().queueWholeRoute);
    }

    public static int start(List<BlockPos> cells, boolean wholeRoute) {
        final State s = st();
        synchronized (s.movements) {
            return startLocked(s, cells, wholeRoute);
        }
    }

    private static int startLocked(State s, List<BlockPos> cells, boolean wholeRoute) {
        // ⛔ A ROUTE THAT REPEATS A CELL IS MALFORMED, WHOEVER BUILT IT. Every edge here gets a
        // movement class and an edge from a cell to itself has none, so the chain was truncated
        // on it and every step after it handed back. Measured on a reproduction of the navigation
        // stall: 601 truncations of shape 0,0,0, ALL at index 1 -- the first edge.
        //
        // Deduping one producer (the block-space wps list) removed them from some runs and not
        // others, because more than one caller does it. This is the single point they all pass
        // through, so it belongs here and it is unconditional: there is no reading of "walk from
        // a block to itself" worth preserving.
        if (cells != null && cells.size() > 1
                && kaptainwutax.tungsten.TungstenConfig.get().queueDedupesRoute) {
            List<BlockPos> tidy = new java.util.ArrayList<>(cells.size());
            for (BlockPos c : cells) {
                if (tidy.isEmpty() || !tidy.get(tidy.size() - 1).equals(c)) tidy.add(c);
                else qNullEdge++;
            }
            cells = tidy;
        }
        // A STRAIGHT RUN IS NOT A LEAP, AND THE QUEUE WAS READING IT AS ONE.
        //
        // The shapes that truncate a chain were finally counted instead of guessed, on the
        // navigation repro, and they are not what three earlier notes assumed:
        //
        //     0,0,-6 x208   0,0,-4 x13   0,0,4 x8   -4,0,0 x8
        //     -2,0,0 x5     -3,1,0 x5    4,0,0 x5   2,0,0 x3
        //
        // Every one of them is a straight line along a single axis, and all but one is flat.
        // The dominant shape is SIX BLOCKS in one hop -- and there is no six-block jump in this
        // game, so that edge is not a movement at all. It is a compressed route: the planner
        // handed over waypoints with the cells between them left out, and the queue, which
        // classifies one edge at a time and only knows unit steps, had no class for any of them.
        // That is why queueParkour moved mqNoClass by nothing (477 against 479): the missing
        // capability was never parkour, it was the cells themselves.
        //
        // So put them back. Each intermediate cell lies on the straight line between two cells
        // the planner already accepted, and a run of MovementTraverse is exactly what walking
        // down a corridor is.
        //
        // ⛔ ONLY WHERE THE GROUND IS ACTUALLY THERE. A flat multi-block edge is USUALLY a
        // compressed run, but it can honestly be a leap across a gap, and inventing floor under
        // one would walk the bot into the hole. Every intermediate cell is checked for footing
        // and headroom; if any of them fails, the edge is left exactly as it was and still counts
        // as unclassified. This adds cells where the walk is real and changes nothing elsewhere.
        if (cells != null && cells.size() > 1
                && kaptainwutax.tungsten.TungstenConfig.get().queueExpandsStraightRuns) {
            net.minecraft.world.WorldView w = TungstenModDataContainer.getWorld();
            if (w != null) {
                List<BlockPos> run = new java.util.ArrayList<>(cells.size());
                run.add(cells.get(0));
                for (int i = 1; i < cells.size(); i++) {
                    BlockPos a = run.get(run.size() - 1);
                    BlockPos b = cells.get(i);
                    int dx = b.getX() - a.getX();
                    int dy = b.getY() - a.getY();
                    int dz = b.getZ() - a.getZ();
                    int adx = Math.abs(dx), adz = Math.abs(dz);
                    boolean straight = dy == 0
                            && ((adx > 1 && dz == 0) || (adz > 1 && dx == 0));
                    if (straight) {
                        int n = Math.max(adx, adz);
                        int sx = Integer.signum(dx), sz = Integer.signum(dz);
                        List<BlockPos> mid = new java.util.ArrayList<>(n);
                        boolean walkable = true;
                        for (int k = 1; k <= n; k++) {
                            BlockPos m = a.add(sx * k, 0, sz * k);
                            // MATCH THE STANDARD THE QUEUE ITSELF ADMITS BY, NOT A STRICTER ONE.
                            // The first guard here also demanded a floor under every intermediate
                            // cell, and it refused ONE HUNDRED PERCENT of the straight runs it saw
                            // across three repro runs (mqExpand=0/0/6, 0/0/6, 0/0/11) -- an
                            // expansion that never expands measures nothing. isTraverseEdge, which
                            // is how a unit step gets admitted three hundred lines below, tests
                            // geometry and nothing else, because MovementTraverse handles its own
                            // ground: it BRIDGES a missing floor and BREAKS what is in the way.
                            // Demanding intact floor was inventing a requirement the executor does
                            // not have. What it genuinely cannot do is walk through solid rock, so
                            // that -- headroom for body and head -- is what stays.
                            if (!MovementHelperB.canWalkThrough(w, m)
                                    || !MovementHelperB.canWalkThrough(w, m.up())) {
                                walkable = false;
                                break;
                            }
                            // Counted, not assumed: a cell with no floor is a bridge the executor
                            // must build, and early game it may have nothing to build with. If
                            // this number is large the expansion is buying stalls, not steps.
                            if (!MovementHelperB.canWalkOn(w, m.down())) {
                                qExpandNoFloor++;
                                // A COUNTER SAYS HOW MANY, NEVER WHERE, and "every cell is
                                // floorless" is exactly the shape a misread world produces as
                                // well as a real cliff. Keep one example with its coordinates so
                                // the claim can be checked against the actual block.
                                qExpandSample = a.getX() + "," + a.getY() + "," + a.getZ()
                                        + " -> " + b.getX() + "," + b.getY() + "," + b.getZ()
                                        + " nofloor@" + m.getX() + "," + (m.getY() - 1)
                                        + "," + m.getZ();
                            }
                            mid.add(m);
                        }
                        if (walkable) {
                            run.addAll(mid);
                            qExpandedCells += n - 1;
                            qExpandedRuns++;
                            continue;
                        }
                        qExpandRefused++;
                    }
                    run.add(b);
                }
                cells = run;
            }
        }
        // ⛔ A ROUTE DESCRIBES A WALK FROM WHERE THE BODY IS. CHECK THAT, AT THE DOOR.
        //
        // The playthrough's worst stall is built here and it is an off-by-one. A leg is planned
        // from legTail -- the tail the PREVIOUS leg predicted -- and when the body ends up one
        // block above it, the chain's first movement starts from a cell the bot is not in:
        //
        //     cells.get(0) (85,124,-54)  AIR      the movement's start
        //     feet         (85,125,-54)  air      where the body actually is
        //     cornerA      (85,125,-55)  grass_block  SOLID at the body's level
        //     cornerB      (84,125,-54)  dirt         SOLID at the body's level
        //     cornerAlow   (85,124,-55)  air      the corner that got vetted, a level down
        //
        // MovementDiagonal vets its corner columns at its START cell's height, so one block low it
        // clears a corner that is open below while the body sits boxed between two solid ones. It
        // then holds forward at v=0.00 for the rest of the run, and because a RUNNING chain makes
        // the mixin return early, NOTHING else ticks either -- walker, build primitives and
        // physics executor all idle, walkMode=36/0/0, pdWalking=0 against pdEnter=733 -- while
        // FastNavigator counts isRunning() as "building" and never replans.
        //
        // Fixing it at the planner was tried and cannot work from there: during the stall
        // planAhead is not called at all, so a "plan from the body" rule never runs (staleTail=0
        // on every arm). The door is the place -- the same single choke point the route dedupe
        // above lives at, and for the same reason.
        //
        // Rebase rather than refuse where possible: if the body's cell appears further along the
        // route, the leading cells are simply stale and dropping them keeps a good leg. Only when
        // the body is nowhere on the route is the leg refused, which sends it to the walker.
        if (cells != null && cells.size() > 1
                && kaptainwutax.tungsten.TungstenConfig.get().queueRebasesToFeet) {
            PlayerEntity me = TungstenModDataContainer.getPlayer();
            if (me != null) {
                BlockPos feet = me.getBlockPos();
                if (!cells.get(0).equals(feet)) {
                    int at = -1;
                    for (int i = 1; i < Math.min(cells.size(), 4); i++) {
                        if (cells.get(i).equals(feet)) {
                            at = i;
                            break;
                        }
                    }
                    if (at > 0) {
                        cells = cells.subList(at, cells.size());
                        qRebased++;
                    } else {
                        qOffRoute++;
                        qRefused++;
                        return 0;
                    }
                }
            }
        }
        int covered = wholeRoute ? (cells == null ? 0 : cells.size()) : traversePrefix(cells);
        if (covered < 2) {
            qRefused++;
            qShort++;
            return 0;
        }
        stop();
        net.minecraft.world.WorldView world = TungstenModDataContainer.getWorld();
        if (world == null) {
            qRefused++;
            return 0;
        }
        for (int i = 1; i < covered; i++) {
            BetterBlockPos from = new BetterBlockPos(cells.get(i - 1));
            BetterBlockPos to = new BetterBlockPos(cells.get(i));
            if (!wholeRoute && !isSupportedEdge(from, to)) {
                qAdmitMismatch++;
            }
            if (MovementHelperB.isLiquid(world, from) || MovementHelperB.isLiquid(world, to)) {
                s.movements.add(new MovementSwim(from, to));
            } else if (isPillarEdge(from, to)) {
                s.movements.add(new MovementPillar(from, to));
            } else if (isDiagonalEdge(from, to)) {
                s.movements.add(new MovementDiagonal(from, to));
            } else if (isAscendEdge(from, to)) {
                s.movements.add(new MovementAscend(from, to));
            } else if (isDescendEdge(from, to)) {
                s.movements.add(new MovementDescend(from, to));
            } else if (isFallEdge(from, to)) {
                s.movements.add(new MovementFall(from, to));
            } else if (isTraverseEdge(from, to)) {
                s.movements.add(new MovementTraverse(from, to));
            } else if (kaptainwutax.tungsten.TungstenConfig.get().queueParkour
                    && isParkourEdge(world, from, to)) {
                qParkour++;
                s.movements.add(new MovementParkour(from, to));
            } else {
                // AN EDGE WITH NO CLASS IS NOT THIS QUEUE'S WORK -- KEEP THE HEAD, HAND BACK THE REST.
                // The route comes from CombatPathfinder with parkour enabled, so it contains running
                // jumps: measured on @gamer, {90,134,-36}->{86,135,-34}, four blocks across and one
                // up. There is no MovementParkour here, so the shape fell through to a dumb steer
                // that walks at the gap, fails its own no-progress check a second and a half later,
                // and gets planned again identically -- the bot oscillates on the lip and the drive
                // eventually reports "goal unreachable - no progress in 14s".
                // Truncating instead is honest about capability: the queue runs the part it has
                // movements for, and a route whose FIRST edge is a jump is refused outright, which
                // sends it to the walker -- the thing that sprint-jumps toward a waypoint and can
                // actually clear the gap.
                // A ROUTE EDGE THAT GOES NOWHERE IS NOT A MISSING MOVEMENT CLASS.
                // See TungstenConfig.queueSkipsNullEdges: 601 of the truncating shapes on the
                // reproduced stall were 0,0,0. Truncating on one throws away every step after it.
                if (from.equals(to)) {
                    // ⛔ WHERE IN THE ROUTE DOES IT SIT? Skipping the edge is a fix at the
                    // CONSUMER; the planner should not emit it at all. If the index is always 1
                    // the culprit is the route including the cell the bot already stands on --
                    // and that is a one-line fix at the producer instead of a guard here.
                    synchronized (noClassShapes) {
                        if (noClassShapes.size() < 64) {
                            noClassShapes.merge("null@i" + i, 1, Integer::sum);
                        }
                    }
                    if (kaptainwutax.tungsten.TungstenConfig.get().queueSkipsNullEdges) {
                        qNullEdge++;
                        continue;
                    }
                }
                qNoClass++;
                // ⛔ COUNT IS NOT A CORPUS. qNoClass says 27 of 28 chains were truncated; it does
                // NOT say what shape did it, so "the missing class is parkour" rests on one edge
                // read by hand out of one stalled run ({90,134,-36}->{86,135,-34}). If a second
                // shape is also falling through, that single sample cannot show it, and a whole
                // pass could be spent implementing the wrong movement.
                //
                // So tally the SHAPES, by their signed offsets. Whatever tops this table is the
                // movement worth writing next, and the table costs nothing to keep.
                synchronized (noClassShapes) {
                    if (noClassShapes.size() < 64) {
                        String key = (to.getX() - from.getX()) + "," + (to.getY() - from.getY())
                                + "," + (to.getZ() - from.getZ());
                        noClassShapes.merge(key, 1, Integer::sum);
                    }
                }
                break;
            }
        }
        // A STEP WE CANNOT PREPARE IS NOT A STEP WE CAN TAKE.
        // Movement.updateState returns PREPPING while prepared() is false, and every ported
        // subclass returns immediately on a non-RUNNING status — BEFORE its own arrival check.
        // So a movement that can never be prepared does not fail: it sits there pressing nothing
        // until the queue's cost+100 timeout, and measured on chase_terrain that is where the
        // freezes come from. Five of six timeouts in one run were MovementAscend, one of them
        // with the feet ALREADY STANDING ON THE DESTINATION (src 228,50,177 -> dest 229,51,177,
        // feet 229,51,177) burning 161 ticks, because an ascend also wants src.above().above()
        // and dest.above() clear and nothing in a chase breaks them.
        //
        // Upstream does not need this check: its cost model prices the breaking, so a step that
        // would have to break something either carries that price or is never planned. FastPlanner
        // does not model it, so the chain gets vetted here instead — truncate at the first step
        // whose preparation is impossible right now, and keep the executable head.
        // "NEEDS A BLOCK BROKEN" IS NOT THE SAME AS "CANNOT BE DONE". Breaking is what
        // prepared() is FOR — it aims, swaps tool and holds attack (Movement.java:378-418), and
        // upstream simply prices the mining in cost(). Cutting on any non-empty toBreak refused
        // 25 route hand-offs for every 2 it accepted, because a terrain route meets a breakable
        // cell almost immediately. Cut only where the break is genuinely impossible: a block we
        // are forbidden to break, or one with no finite mining time.
        if (s.movements.isEmpty()) {
            qRefused++;
            return 0;
        }
        PlayerEntity self = TungstenModDataContainer.getPlayer();
        int executable = s.movements.size();
        outer:
        for (int i = 0; i < s.movements.size(); i++) {
            Movement m = s.movements.get(i);
            if (!m.needsClearBreaks()) {
                continue;
            }
            for (BlockPos cell : m.toBreak(world)) {
                BlockState st = world.getBlockState(cell);
                if (!world.getFluidState(cell).isEmpty()) {
                    continue;
                }
                double ticksToMine = self == null ? Double.POSITIVE_INFINITY
                        : MovementHelperB.getMiningDurationTicks(world, self, cell.getX(),
                                cell.getY(), cell.getZ(), st, true);
                boolean forbidden = MovementHelperB.avoidBreaking(
                        world, cell.getX(), cell.getY(), cell.getZ(), st);
                if (forbidden || !Double.isFinite(ticksToMine)
                        || ticksToMine >= kaptainwutax.tungsten.path.calculators.ActionCosts.COST_INF) {
                    Debug.logMessage("MovementQueue: cut at " + i + " — "
                            + m.getClass().getSimpleName() + " needs " + cell + " ("
                            + net.minecraft.registry.Registries.BLOCK.getId(st.getBlock())
                            + ") " + (forbidden ? "FORBIDDEN" : "mine=" + ticksToMine));
                    executable = i;
                    break outer;
                }
            }
        }
        if (executable < s.movements.size()) {
            Debug.logMessage("MovementQueue: chain cut to " + executable + "/" + s.movements.size()
                    + " — step " + executable + " needs blocks broken first");
            while (s.movements.size() > executable) {
                s.movements.remove(s.movements.size() - 1);
            }
        }
        if (s.movements.isEmpty()) {
            qRefused++;
            qVetoed++;
            return 0;
        }
        if (cells.get(0).equals(cells.get(s.movements.size()))) {
            qRefused++;
            qNullRoute++;
            s.movements.clear();
            return 0;
        }
        s.index = 0;
        s.ticksOnCurrent = 0;
        s.ticksAway = 0;
        s.costEstimateIndex = -1;
        s.currentCostEstimate = MAX_COST_ESTIMATE;
        s.running = true;
        qStarted++;
        try {
            s.chainStartFeet = s.movements.get(0).ctx.playerFeet();
        } catch (Throwable t) {
            s.chainStartFeet = null;
        }
        int rise = cells.get(s.movements.size()).getY() - cells.get(0).getY();
        Debug.logMessage("MovementQueue: " + s.movements.size() + " movement(s) "
                + cells.get(0).getX() + "," + cells.get(0).getY() + "," + cells.get(0).getZ()
                + " -> " + cells.get(s.movements.size()).getX() + ","
                + cells.get(s.movements.size()).getY() + ","
                + cells.get(s.movements.size()).getZ()
                + (rise >= 3 ? " CLIMB+" + rise + " for goal=" + kaptainwutax.tungsten.task.FastNavigator.goalDescription()
                        + " nowServing=" + kaptainwutax.tungsten.combat.CombatTrace.hostGoal
                        + " routeArmedFor=" + kaptainwutax.tungsten.task.FastNavigator.startedFor() : ""));
        return s.movements.size();
    }

    public static void stop() {
        State s = stOrNull();
        if (s == null) return;
        synchronized (s.movements) {
            s.movements.clear();
            s.index = 0;
            s.ticksOnCurrent = 0;
            s.ticksAway = 0;
            s.costEstimateIndex = -1;
            s.lastTickFeet = null;
            s.ticksNotMoving = 0;
            s.chainStartFeet = null;
            if (s.running) {
                s.running = false;
                Movement.clearAllKeys();
                Movement.clearMotionFrame();
                WindMouseRotation.get().clearTarget();
            }
        }
    }

    public static void tick(PlayerEntity player) {
        State s = stOrNull();
        if (s == null || !s.running) {
            return;
        }
        if (player == null) {
            stop();
            return;
        }
        qTicks++;

        for (Movement m : s.movements) {
            m.resetBlockCache();
        }
        try {
            BetterBlockPos feet = s.movements.isEmpty() ? null : s.movements.get(0).ctx.playerFeet();
            if (feet != null && s.lastTickFeet != null
                    && Math.sqrt(feet.distanceSq(s.lastTickFeet)) > TELEPORT_JUMP) {
                Debug.logMessage("MovementQueue: body MOVED " + s.lastTickFeet + " -> " + feet
                        + " (not walked) — dropping the chain and replanning");
                qTeleported++;
                s.lastTickFeet = feet;
                stop();
                kaptainwutax.tungsten.task.FastNavigator.replanFromHere();
                return;
            }
            boolean tungstenStill;
            if (kaptainwutax.tungsten.TungstenConfig.get().queueStallIsHorizontal) {
                double px = player.getPos().x;
                double pz = player.getPos().z;
                tungstenStill = Math.abs(px - s.lastTickX) < 0.05 && Math.abs(pz - s.lastTickZ) < 0.05;
                if (!tungstenStill) {
                    s.lastTickX = px;
                    s.lastTickZ = pz;
                }
            } else {
                tungstenStill = feet != null && feet.equals(s.lastTickFeet);
            }
            if (tungstenStill) {
                if (++s.ticksNotMoving > MAX_TICKS_NOT_MOVING) {
                    Debug.logMessage("MovementQueue: body has not left " + feet + " for "
                            + s.ticksNotMoving + " ticks while steering — dropping the chain"
                            + " (step " + s.index + "/" + s.movements.size() + ")");
                    qStuckNoMove++;
                    recordStuckScene(s, feet);
                    s.ticksNotMoving = 0;
                    s.lastTickFeet = feet;
                    stop();
                    kaptainwutax.tungsten.task.FastNavigator.replanFromHere();
                    return;
                }
            } else {
                s.ticksNotMoving = 0;
            }
            s.lastTickFeet = feet;
        } catch (Throwable t) {
            s.lastTickFeet = null;
            s.ticksNotMoving = 0;
        }

        for (int advances = 0; advances < MAX_ADVANCES_PER_TICK; advances++) {
            if (s.index >= s.movements.size()) {
                Debug.logMessage("MovementQueue: chain complete");
                stop();
                return;
            }
            Movement movement = s.movements.get(s.index);

            if (!movement.getValidPositions().contains(movement.ctx.playerFeet())) {
                if (snap(s, movement.ctx.playerFeet())) {
                    continue;
                }
            }

            double closest = closestPathPos(s, player);
            boolean far = possiblyOffPath(player, movement, closest, MAX_DIST_FROM_PATH);
            boolean lost = possiblyOffPath(player, movement, closest, MAX_MAX_DIST_FROM_PATH)
                    || (far && ++s.ticksAway > MAX_TICKS_AWAY);
            if (!far) s.ticksAway = 0;
            if (lost) {
                Movement head = s.movements.isEmpty() ? null : s.movements.get(0);
                Debug.logMessage(String.format("MovementQueue: lost route head %s->%s (%s), feet %s",
                        head == null ? "-" : head.getSrc(), head == null ? "-" : head.getDest(),
                        head == null ? "-" : head.getClass().getSimpleName(),
                        head == null ? "-" : head.ctx.playerFeet()));
                Debug.logMessage(String.format(
                        "MovementQueue: off path (%.1f) at %.2f,%.2f,%.2f ground=%b fall=%.1f"
                                + " step=%d/%d — replanning from here",
                        closest, player.getPos().x, player.getPos().y,
                        player.getPos().z, player.isOnGround(), player.fallDistance,
                        s.index, s.movements.size()));
                qUnreachable++;
                qLost++;
                stop();
                kaptainwutax.tungsten.task.FastNavigator.replanFromHere();
                return;
            }

            if (s.costEstimateIndex != s.index) {
                s.costEstimateIndex = s.index;
                double cost;
                try {
                    cost = movement.getCost(player.getWorld(), player);
                } catch (RuntimeException e) {
                    cost = MAX_COST_ESTIMATE;
                }
                s.currentCostEstimate = Math.min(Math.max(cost, 0.0), MAX_COST_ESTIMATE);
            }

            if (player.isOnGround() && queueAheadLethal(s, player, s.index)) {
                kaptainwutax.tungsten.path.RouteHazards.refusedQueue++;
                kaptainwutax.tungsten.Debug.logMessage("MovementQueue: next movements are lethal (hazard) -- replanning");
                stop();
                kaptainwutax.tungsten.task.FastNavigator.replanFromHere();
                return;
            }

            MovementStatus status;
            try {
                status = movement.update();
                if (status == MovementStatus.PREPPING) qPrepTicks++;
                else if (status == MovementStatus.RUNNING) qRunTicks++;
                try {
                    BotInputController ic = TungstenRuntime.current().input();
                    s.lastTickKeys = "sneak:" + (ic.isSneak() ? "Y" : "n")
                            + " fwd:" + (ic.isForward() ? "Y" : "n")
                            + " spr:" + (ic.isSprint() ? "Y" : "n")
                            + " mine:" + (ic.isMining() ? "Y" : "n")
                            + " jump:" + (ic.isJump() ? "Y" : "n");
                } catch (Exception ignored) {
                    // an instrument never breaks the tick it rides on
                }
            } catch (RuntimeException e) {
                Debug.logWarning("MovementQueue: " + movement.getClass().getSimpleName() + " threw: " + e);
                qUnreachable++;
                stop();
                return;
            }

            if (status == MovementStatus.UNREACHABLE || status == MovementStatus.FAILED) {
                Debug.logMessage("MovementQueue: movement returns status " + status
                        + " at step " + s.index + "/" + s.movements.size()
                        + " (" + movement.getClass().getSimpleName() + " " + movement.src
                        + "->" + movement.dest + ", feet " + movement.ctx.playerFeet() + ")");
                qUnreachable++;
                qStatusFail++;
                stop();
                if (kaptainwutax.tungsten.TungstenConfig.get().unreachableReplansFromBody) {
                    qUnreachReplan++;
                    kaptainwutax.tungsten.task.FastNavigator.replanFromHere();
                }
                return;
            }
            if (status == MovementStatus.SUCCESS) {
                qSuccess++;
                qSteps++;
                BetterBlockPos feetNow = movement.ctx.playerFeet();
                if (s.chainStartFeet != null && feetNow != null
                        && feetNow.equals(s.chainStartFeet)) {
                    qBurnedInPlace++;
                }
                s.index++;
                onChangeInPathPosition(s);
                continue;
            }

            s.ticksOnCurrent++;
            if (s.ticksOnCurrent > s.currentCostEstimate + MOVEMENT_TIMEOUT_TICKS) {
                Debug.logMessage("MovementQueue: step " + s.index + " has taken too long ("
                        + s.ticksOnCurrent + " ticks, expected " + (int) s.currentCostEstimate + ") "
                        + movement.getClass().getSimpleName() + " " + movement.src + "->"
                        + movement.dest + ", feet " + movement.ctx.playerFeet());
                qTimeout++;
                stop();
                return;
            }
            return;   // the movement is still running; it owns this tick
        }
    }

    private static boolean snap(State s, BetterBlockPos whereAmI) {
        for (int i = 0; i < s.index && i < s.movements.size(); i++) {
            if (s.movements.get(i).getValidPositions().contains(whereAmI)) {
                int previousPos = s.index;
                s.index = i;
                for (int j = s.index; j <= previousPos && j < s.movements.size(); j++) {
                    s.movements.get(j).reset();
                }
                if (TungstenConfig.get().verboseDebugLogging) {
                    Debug.logMessage("MovementQueue: rewound " + previousPos + " -> " + s.index);
                }
                onChangeInPathPosition(s);
                return true;
            }
        }
        for (int i = s.index + 3; i < s.movements.size(); i++) {
            if (s.movements.get(i).getValidPositions().contains(whereAmI)) {
                if (i - s.index > 2) {
                    Debug.logMessage("MovementQueue: skipping forward " + (i - s.index) + " steps, to " + i);
                }
                s.index = i - 1;
                for (int j = s.index; j <= i && j < s.movements.size(); j++) {
                    s.movements.get(j).reset();
                }
                onChangeInPathPosition(s);
                return true;
            }
        }
        return false;
    }

    private static boolean possiblyOffPath(PlayerEntity player, Movement current,
                                           double closest, double leniency) {
        if (closest <= leniency) {
            return false;
        }
        if (current instanceof MovementFall) {
            BetterBlockPos fallDest = current.getDest();
            double dx = player.getPos().x - (fallDest.getX() + 0.5);
            double dz = player.getPos().z - (fallDest.getZ() + 0.5);
            return Math.sqrt(dx * dx + dz * dz) >= leniency;   // >=, as upstream
        }
        return true;
    }

    private static double closestPathPos(State s, PlayerEntity player) {
        double best = -1;
        for (Movement movement : s.movements) {
            for (BetterBlockPos pos : movement.getValidPositions()) {
                double xdiff = pos.getX() + 0.5 - player.getPos().x;
                double ydiff = pos.getY() + 0.5 - player.getPos().y;
                double zdiff = pos.getZ() + 0.5 - player.getPos().z;
                double dist = Math.sqrt(xdiff * xdiff + ydiff * ydiff + zdiff * zdiff);
                if (dist < best || best == -1) {
                    best = dist;
                }
            }
        }
        return best == -1 ? 0 : best;
    }

    public static boolean remainingNeedsBlockWork(net.minecraft.world.WorldView world) {
        State s = stOrNull();
        if (s == null || world == null) {
            return false;
        }
        synchronized (s.movements) {
            if (s.movements.isEmpty()) {
                return false;
            }
            for (int i = Math.max(0, s.index); i < s.movements.size(); i++) {
                Movement m = s.movements.get(i);
                try {
                    if (!m.toBreak(world).isEmpty() || !m.toPlace(world).isEmpty()) {
                        return true;
                    }
                } catch (RuntimeException e) {
                    return true;   // cannot tell: assume it does, which is the cautious answer
                }
            }
            return false;
        }
    }

    /** {@code onChangeInPathPosition} (PathExecutor.java:583-586): release the keys, reset the clock. */
    private static void onChangeInPathPosition(State s) {
        Movement.clearAllKeys();
        s.ticksOnCurrent = 0;
    }
}

