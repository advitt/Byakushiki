package kaptainwutax.tungsten.path;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenMod;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.TungstenModRenderContainer;
import kaptainwutax.tungsten.agent.Agent;
import kaptainwutax.tungsten.helpers.render.RenderHelper;
import kaptainwutax.tungsten.path.blockSpaceSearchAssist.BlockNode;
import kaptainwutax.tungsten.agent.TungstenPlayerInput;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldView;

import java.util.ArrayList;
import java.util.List;

public class PathExecutor {

    // C4.2: path-mutating methods share the replay tick's monitor, so the worker
    // cannot replace/append a trajectory while its live feasibility is checked.
    // External reads of several fields and direct writes to public queues/stop
    // are still not a single atomic snapshot; this does not close all of C4.2.
    protected volatile List<Node> path;
    protected volatile int tick = 0;
    public volatile boolean stop = false;
    public Runnable cb = null;
    public long startTime;
    public List<BlockNode> blockPath = null;
    private boolean isClient;

    /** Passage cells to mine open once the replay reaches the end of the
     *  current path segment (set by PathFinder from the block path's break
     *  plan). The path is held "unfinished" while mining so the search
     *  thread's continuation machinery waits for the opened wall. */
    public volatile List<net.minecraft.util.math.BlockPos> breakQueue = null;
    private int breakingTicks = 0;
    private int settleTicks = 0;
    /** G13: the cell breakingTicks is currently counting against, and the budget sized for it.
     *  See tickBreaking's target-change check for why this exists. */
    private net.minecraft.util.math.BlockPos breakBudgetTarget = null;
    private int breakBudgetTicks = 300;
    /** The planner-side estimate the current budget was sized from, for the abort line. */
    private double breakBudgetEstimate = 0;
    public static volatile int breakBudgetSized = 0;
    /** Actual block jobs abandoned by an explicit owner handoff, not stop calls. */
    public static volatile int cancelledBlockWorkJobs = 0;

    /**
     * HAND THE EXECUTOR A NEW BREAK JOB. Use this instead of assigning {@link #breakQueue}.
     *
     * <p>{@code breakingTicks} is the mining watchdog: past 300 the current block is abandoned
     * with "Mining aborted (timeout or out of reach)". It is reset only when a job FINISHES or
     * aborts inside this class — so a caller that dropped a fresh list into the field inherited
     * whatever the previous job left behind, and if that was already over the limit the new job
     * was aborted on its very first tick.
     *
     * <p>Measured on //replace, which polls and re-issues: it refilled the queue, the executor
     * aborted it instantly, it refilled again — for as long as the caller was willing to wait.
     * Three cells, `remaining: 3` after seventy polls, nothing mined. It escaped the loop only
     * when the counter happened to be low at the start, which is why the test passed one run in
     * three rather than never.
     *
     * <p>Eight call sites assigned the field directly. They all come here now, which is the only
     * way this cannot happen again.
     */
    /** Everything about this executor that can survive a job and poison the next one, in one
     *  string. Added because //replace alternates pass/fail run after run, which is not noise —
     *  it is state carried across runs, and the only way to name it is to look at it. */
    public String debugState() {
        return String.format("stop=%b path=%d tick=%d breakQ=%s placeQ=%s breakTicks=%d cancelledBlockWork=%d liveLanding=%d/%d/%d liveLandingMaxNs=%d",
                stop, path == null ? -1 : path.size(), tick,
                breakQueue == null ? "null" : String.valueOf(breakQueue.size()),
                placeQueue == null ? "null" : String.valueOf(placeQueue.size()),
                breakingTicks, cancelledBlockWorkJobs, replayLiveChecks, replayLiveUnsafe, replayLiveRefused, replayLiveMaxNanos);
    }

    /** Queue mining after the current replay, preserving its index and armed state. */
    public synchronized void queueBreakingAfterPath(java.util.List<net.minecraft.util.math.BlockPos> blocks) {
        breakQueue = blocks == null ? null : new java.util.ArrayList<>(blocks);
        breakingTicks = 0;
        breakBudgetTarget = null;
        settleTicks = 0;
        stop = false;
    }

    /** Start a dig at the current position without an approach replay. */
    public synchronized void startBreaking(java.util.List<net.minecraft.util.math.BlockPos> blocks) {
        queueBreakingAfterPath(blocks);
        // AND PUT THE EXECUTOR WHERE IT WILL ACTUALLY RUN THE JOB. Mining only happens inside
        // the "segment finished" branch (tick == path.size()), and the caller only ticks this
        // class at all while it HAS a path. Finishing a segment nulls the path and leaves tick
        // at 1 — so a break queue handed over after that point was never looked at again.
        //
        // Measured, and it is what made //replace alternate pass and fail run after run: on a
        // failing run the executor read "stop=false path=-1 tick=1 breakQ=null" three seconds in
        // — the job had been accepted and silently dropped, and every later poll refilled a queue
        // nobody was reading. An empty path with tick 0 is exactly the state the mining shortcut
        // expects, and it is this method's job to establish it, not the caller's.
        if (blocks != null && !blocks.isEmpty()) {
            this.path = new java.util.ArrayList<>();
            this.tick = 0;
            this.armed = false;
        }
    }

    /**
     * Abandon queued block work when another controller takes the body. Call on the
     * client thread before the new owner writes inputs. Unlike the replay drift flag,
     * this also cancels empty-path mining/placing jobs and their completion callback.
     * Returns false without touching inputs when there is no block work to cancel.
     */
    public synchronized boolean cancelBlockWork() {
        if (!isBreakingNow() && !isPlacingNow()) return false;
        cancelledBlockWorkJobs++;
        breakQueue = null;
        placeQueue = null;
        breakingTicks = 0;
        breakBudgetTarget = null;
        settleTicks = 0;
        placingTicks = 0;
        placingNow = false;
        path = null;
        tick = 0;
        armed = false;
        stop = false;
        cb = null;
        BotTungstenContext bctx = TungstenRuntime.currentOrNull();
        if (bctx != null) {
            bctx.input().abortMining();
            bctx.input().clearMovement();
        }
        kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
        TungstenModRenderContainer.BREAK_PLAN.clear();
        TungstenModRenderContainer.PLACE_PLAN.clear();
        TungstenModRenderContainer.RUNNING_PATH_RENDERER.clear();
        return true;
    }

    /** Support cells to PLACE (bridge floor) once the replay reaches the segment end
     *  (set by PathFinder from the block path's place plan) — the mirror of breakQueue. */
    public volatile List<net.minecraft.util.math.BlockPos> placeQueue = null;
    /**
     * The placer is aiming RIGHT NOW and owns the camera. Baritone has exactly one thing
     * steering at a time — the movement sets a MovementTarget and LookBehavior applies it —
     * while tungsten had the walker re-aiming at its waypoint every tick underneath the
     * placer. That never mattered before because the placement was forged and ignored the
     * camera entirely; now that it goes through the real ray trace, the aim must converge.
     */
    public volatile boolean placingNow = false;
    public static volatile int placeCalled=0, placeDeferred=0, placeInRange=0, placeClicked=0;
    /** Ticks the place path found NO clickable neighbour, split by which check refused. */
    public static volatile int placeNoSupport=0, placeDeniedPolicy=0, placeDeniedShape=0;
    /** How a replayed path ended: within 1.5 blocks of its last cell, or simply out of ticks. */
    public static volatile int execArrived=0, execRanOut=0;
    /** Ticks the executor replayed, and how many of them requested SPRINT — see the tick loop. */
    public static volatile int execTicks=0, execSprintTicks=0;
    /** Observations run in both A/B arms; only refusing an unsafe replay is gated. */
    public static volatile int replayLiveChecks, replayLiveUnsafe, replayLiveRefused;
    public static volatile long replayLiveMaxNanos;
    /** Post-mining resumes driven by the search's own goal instead of the hand-driven global. */
    public static volatile int gotoResumedFromSearch = 0;

    /** Ticks the executor handed the camera to a block-breaking task. Proof this fired. */
    public static volatile int execYieldMiner=0;
    /** Dig ticks yielded to an altoclef miner that owns the aim (one aimer per tick, dig path). */
    public static volatile int execDigYieldMiner=0;
    private int placingTicks = 0;

    public PathExecutor(boolean isClient) {
        this.isClient = isClient;
        this.startTime = System.currentTimeMillis();
    }

	/**
	 * A path may be rooted AHEAD of the player (the search is seeded at a future
	 * waypoint so it can compute while the walker is still travelling). Replaying
	 * such a path immediately is nonsense: the very first comparison sees a
	 * 20-block gap and aborts on drift, forever. So an out-of-reach path is held
	 * ARMED — the walker keeps driving — and replay begins when the bot actually
	 * arrives at the root.
	 */
	/**
	 * How close to the path root the bot must be before replay may start.
	 *
	 * <p>This used to be a fixed 2.0 while the executor ABORTS on a simulation drift of
	 * {@code driftThreshold} (0.8). Anything rooted between those two numbers was therefore
	 * NOT armed, began replaying immediately, and was killed by the drift check on tick 1 —
	 * a guaranteed-failure band. Observed on the parkour courses:
	 * {@code Path stopped: drift 1.723 blocks (threshold 0.8) at tick 1}, every single time.
	 *
	 * <p>Tied to the drift threshold now, and deliberately STRICTER than it, so replay can
	 * never begin already in violation of the rule that ends it.
	 */
	private static double armTolerance() {
		return TungstenConfig.get().driftThreshold * 0.5;
	}
	private boolean armed = false;

	/** Body to the current node, then node to node, for the next ten ticks of the replay. */
	private boolean replayAheadLethal(PlayerEntity player) {
		List<Node> p = this.path;
		if (p == null) return false;
		var w = player.getWorld();
		net.minecraft.util.math.Vec3d prev = player.getPos();
		for (int i = this.tick; i < Math.min(p.size(), this.tick + 10); i++) {
			net.minecraft.util.math.Vec3d next = p.get(i).agent.getPos();
			if (kaptainwutax.tungsten.path.RouteHazards.segmentLethal(w, prev, next)) return true;
			prev = next;
		}
		return false;
	}

	/**
	 * Is the body, by its ACTUAL motion, about to step into a lethal column? replayAheadLethal checks
	 * the planned nodes; the replay drifts off them, and a drift over a lip is not in the plan.
	 * Measured: a nether death reproduced from rung-ender with the replay driving (exec=true,
	 * walker=false, wasOnGround=true) -- takeoff at (162.7,52.9,109.2), 23 blocks down into lava at
	 * y=30. Look ahead along the velocity, or the pressed heading when barely moving, by at least
	 * 1.4 blocks (sprint scales it), with the same column rule RouteHazards gives every executor.
	 */
	private boolean motionAheadLethal(PlayerEntity player) {
		var w = player.getWorld();
		net.minecraft.util.math.Vec3d pos = player.getPos();
		net.minecraft.util.math.Vec3d v = player.getVelocity();
		double hx = v.x, hz = v.z;
		double speed = Math.sqrt(hx * hx + hz * hz);
		if (speed < 0.03) {
			double yaw = Math.toRadians(player.getYaw());
			BotTungstenContext bctx = TungstenRuntime.currentOrNull();
			if (bctx == null || !bctx.input().isForward()) return false;
			hx = -Math.sin(yaw); hz = Math.cos(yaw); speed = 1;
		}
		double look = Math.max(1.4, Math.sqrt(v.x * v.x + v.z * v.z) * 8.0);
		net.minecraft.util.math.Vec3d ahead = pos.add(hx / speed * look, 0, hz / speed * look);
		return kaptainwutax.tungsten.path.RouteHazards.segmentLethal(w, pos, ahead);
	}

	/** Replay ticks stopped because the body's own motion headed into a lethal column. */
	public static volatile int execMotionLethal = 0;

	public synchronized void setPath(List<Node> path) {
		// NOTE: the completion callback is deliberately PRESERVED. This used to do
		// `this.cb = null`, which destroyed the ;goto retry callback the moment the very
		// first physics path was emitted — so MAX_RETRIES never ran, "Finished!" never
		// fired, and a goto that needed more than one physics leg simply stopped forever.
		// addPath() has always preserved cb; this was a one-line asymmetry between them.
		this.startTime = System.currentTimeMillis();
	    stop = false;
    	this.path = path;
    	this.tick = 0;
    	this.armed = false;
    	PlayerEntity currentPlayer = TungstenModDataContainer.getPlayer();
    	if (path != null && !path.isEmpty() && currentPlayer != null) {
    		double toRoot = currentPlayer.getPos()
    				.distanceTo(path.get(0).agent.getPos());
    		// Arming exists for ONE reason: the walker is still travelling toward the root,
    		// so replaying now would compare against a position the bot has not reached yet.
    		// If the walker is NOT running, nobody is going to bring the bot there — arming
    		// is then a deadlock, not a wait. That is exactly what stalled every ladder run:
    		// the hand-off stops the walker, the physics path armed 2.2 blocks ahead, and
    		// both sides waited for each other until the navigator gave up.
    		if (toRoot > armTolerance() && kaptainwutax.tungsten.task.BlockPathWalker.isRunning()) {
    			this.armed = true;   // wait for the bot to reach the root
    			kaptainwutax.tungsten.Debug.logMessage(String.format(
    					"Path armed %.1f blocks ahead — walker drives until we reach it", toRoot));
    		}
    	}
    	RenderHelper.renderPathCurrentlyExecuted();
	}

	/** True while a spliced path waits for the bot to reach its root. */
	public boolean isArmed() { return armed; }
	
	public synchronized void addToPath(Node n) {
		this.path.add(n);
    	RenderHelper.renderPathCurrentlyExecuted();
	}
	
	public synchronized void addPath(List<Node> path) {
		if (stop) {
			setPath(path);
			return;
		}
		if (this.path == null) {
			setPath(path);
			return;
		}
		this.path.addAll(path);
    	RenderHelper.renderPathCurrentlyExecuted();
	}
	
	public List<Node> getPath() {
		return this.path;
	}
	
	public Node getCurrentNode() {
		// EMPTY path (e.g. "mining without a physics leg" — a break with no movement
		// nodes) must not index get(size-1)==get(-1) -> IndexOutOfBounds crashes the
		// whole client tick. Return null; callers already null-check.
		if (this.path == null || this.path.isEmpty()) return null;
		if (this.tick >= this.path.size()) return this.path.get(this.path.size()-1);
		return this.path.get(this.tick);
	}
	

	public int getCurrentTick() {
		return this.tick;
	}


	/**
	 * Is there a route here AT ALL — armed or not. Distinct from {@link #isRunning()} on purpose.
	 *
	 * <p>{@code isRunning()} excludes an armed path so that callers who stand down for "the
	 * executor is busy" keep driving the walker instead. That is right for THEM and was fatal for
	 * the TICK: the mixin gated ticking on {@code isExecutorRunning()}, so an armed path was never
	 * ticked — and the only code that can ever disarm, expire or replay it lives inside that tick.
	 * The deadlock closed on itself: disarming required a tick, and the tick required not being
	 * armed.
	 *
	 * <p>Measured on chase_terrain: fourteen freeze windows, the identical position for
	 * eighty-four seconds, and the same line each time —
	 * {@code path=119 tick=0 ... nav=false}. A full route, a counter that never moves, and no
	 * walker to bring the bot to its root.
	 */
	public boolean hasPath() {
		return this.path != null;
	}

	/**
	 * The walker has stopped, so an ARMED path is waiting for a delivery that is not coming.
	 *
	 * <p>Arming means exactly one thing: "the walker is running and will bring us to this path's
	 * root" — {@code setPath} only arms while {@code BlockPathWalker.isRunning()}. When the walker
	 * stops, that premise is dead, and the path cannot rescue itself: an armed path is excluded
	 * from {@code isRunning()}, so the executor is never ticked, so the branch that would expire
	 * or disarm it never runs. Measured on chase_terrain as fourteen freeze windows at ONE
	 * position over eighty-four seconds — {@code path=119 tick=0 ... nav=false}.
	 *
	 * <p>It is DROPPED rather than replayed. Replaying it was tried by ticking any held route and
	 * measured worse (nav 12/12 -> 9/12): a path that was waiting starts taking the body from
	 * whatever is now driving. Dropping hands the problem back to the planner, which is what the
	 * file already wanted — "a stale splice cannot pin the executor forever".
	 */
	public synchronized void onWalkerStopped() {
		if (this.path != null && this.armed) {
			kaptainwutax.tungsten.Debug.logMessage(
					"Armed path dropped: the walker that was to reach its root has stopped");
			this.path = null;
			this.armed = false;
		}
	}

	/**
	 * What is this executor actually DOING? Read-only accessors for the stall instrument.
	 *
	 * <p>{@link #isRunning()} answers "does a path exist whose replay has not run off the end",
	 * which is a STATE, not activity -- an executor that holds a path and never advances its tick
	 * index reports running for ever. Measured at the wander's stall: the executor is running on
	 * 49-84% of locked ticks while MovementQueue.isRunning() and BlockPathWalker.isRunning() are
	 * ZERO across six runs of both arms, so something here holds the body without stepping it.
	 * These say which of the three shapes it is: mining a wall, placing a bridge, or replaying a
	 * path whose index does not move.
	 */
	public boolean isBreakingNow() { return breakQueue != null && !breakQueue.isEmpty(); }

	/** @see #isBreakingNow() */
	public boolean isPlacingNow() { return placeQueue != null && !placeQueue.isEmpty(); }

	/** Replay index; paired with {@link #pathSizeNow()} it says whether the replay is advancing. */
	public int tickIndexNow() { return tick; }

	/** Size of the path being replayed, or -1 when there is none. @see #tickIndexNow() */
	public int pathSizeNow() { return path == null ? -1 : path.size(); }

	/** True while a path is spliced-and-waiting rather than replaying. @see #isRunning() */
	public boolean isArmedNow() { return armed; }

	/**
	 * Has mining actually STARTED, as opposed to a plan merely being queued?
	 *
	 * <p>⛔ THE DISTINCTION THAT MAY INVALIDATE A MEASUREMENT I ALREADY PUBLISHED.
	 * {@code breakQueue != null && !isEmpty()} means a mining plan EXISTS. tickBreaking only runs
	 * once the replay has reached the end of its segment, so an executor still walking toward the
	 * wall holds a queue, presses nothing, and looks identical to one that is failing to mine.
	 * breakingTicks is incremented only inside tickBreaking, so a non-zero value is proof the
	 * miner is actually running.
	 */
	public boolean isMiningNow() { return breakingTicks > 0; }

	public boolean isRunning() {
        // An ARMED path is waiting, not running: while it waits the walker must
        // keep driving (and callers that stand down for "the executor is busy"
        // must not stand down), otherwise nothing moves the bot to the root and
        // the splice can never start.
        return this.path != null && !this.armed && this.tick <= this.path.size();
    }

	/** Read-only snapshot of remaining simulated trajectory points for debug visualization. */
	public synchronized List<Vec3d> getRemainingTrajectoryForOverlay() {
		if (this.path == null || this.path.isEmpty() || this.tick > this.path.size()) {
			return java.util.Collections.emptyList();
		}
		int start = Math.max(0, Math.min(this.tick, this.path.size() - 1));
		List<Vec3d> out = new ArrayList<>(this.path.size() - start);
		for (int i = start; i < this.path.size(); i++) {
			Node n = this.path.get(i);
			if (n != null && n.agent != null) {
				out.add(n.agent.getPos());
			}
		}
		return out;
	}

	/** Read-only copy of queued break targets for debug visualization. */
	public List<net.minecraft.util.math.BlockPos> getBreakQueueForOverlay() {
		var bq = this.breakQueue;
		return bq == null ? java.util.Collections.emptyList() : new ArrayList<>(bq);
	}

	/** Read-only copy of queued place targets for debug visualization. */
	public List<net.minecraft.util.math.BlockPos> getPlaceQueueForOverlay() {
		var pq = this.placeQueue;
		return pq == null ? java.util.Collections.emptyList() : new ArrayList<>(pq);
	}


    // Server-side tick disabled: requires ServerPlayerEntity.setPlayerInput() (MC 1.21.4+ only)
    // public void tick(ServerPlayerEntity player) { ... }
    
    public synchronized void tick(PlayerEntity player) {
        if (this.path == null) return;
        BotInputController input = TungstenRuntime.current().input();
    	if(stop) {
    		boolean replayInProgress = this.path != null && !this.path.isEmpty();
    		if (!replayInProgress && (breakQueue != null || placeQueue != null)) {
    			stop = false;
    		} else {
    		if (breakQueue != null) {
    			Debug.logMessage("Mining cancelled by stop flag (" + breakQueue.size() + " block(s) left)");
    			input.abortMining();
    			TungstenModRenderContainer.BREAK_PLAN.clear();
    			breakQueue = null; breakingTicks = 0; breakBudgetTarget = null; settleTicks = 0;
    		}
    		if (placeQueue != null) { placeQueue = null; placingTicks = 0; }
    		input.abortMining();
    		kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
    		this.tick = this.path.size();
		    input.clearMovement();
		    this.path = null;
		    stop = false;
		    TungstenModRenderContainer.RUNNING_PATH_RENDERER.clear();
		    TungstenModRenderContainer.BLOCK_PATH_RENDERER.clear();
    		return;
    		}
    	}
    	// ARMED: this path starts ahead of us. Do not replay it (and do not touch
    	// the movement keys — the walker owns them until we get there). Start the
    	// moment the bot is at the root; give up if it never arrives, so a stale
    	// splice cannot pin the executor forever.
    	if (this.armed) {
    		double toRoot = player.getPos().distanceTo(this.path.get(0).agent.getPos());
    		if (toRoot <= armTolerance()) {
    			this.armed = false;
    			this.startTime = System.currentTimeMillis();
    			kaptainwutax.tungsten.Debug.logMessage("Path armed -> replaying (reached root)");
    		} else if (!kaptainwutax.tungsten.task.BlockPathWalker.isRunning()) {
    			if (toRoot > 1.5) {
    				kaptainwutax.tungsten.Debug.logMessage(String.format(
    						"Armed path: walker gone %.1fm from root — dropping stale route", toRoot));
    				this.path = null;
    				this.armed = false;
    				Runnable completion = this.cb;
    				this.cb = null;
    				if (completion != null) completion.run();
    				return;
    			}
    			// NOBODY IS BRINGING US THERE. setPath only arms while the walker is running,
    			// for exactly this reason — its own comment says "if the walker is NOT running,
    			// nobody is going to bring the bot there; arming is then a deadlock, not a wait".
    			// But the walker can STOP after the arming, and then the deadlock happens anyway:
    			// the executor sits on a full route it refuses to replay until the 15-second
    			// expiry, fifteen times over.
    			//
    			// Measured on chase_terrain, at a freeze window:
    			//   path=117 tick=0 ... nav=false
    			// a 117-node route, tick zero, navigator not running. The bench counted FIFTEEN
    			// six-second freezes in one chase and the gap grew to 130 blocks.
    			//
    			// The wait is over the moment its premise is: disarm and replay from here.
    			kaptainwutax.tungsten.Debug.logMessage(
    					"Armed path: walker gone — replaying from here instead of waiting");
    			this.armed = false;
    			this.startTime = System.currentTimeMillis();
    		} else {
    			if (System.currentTimeMillis() - this.startTime > 15000) {
    				kaptainwutax.tungsten.Debug.logMessage(
    						"Armed path expired (never reached its root) — dropping it");
    				this.path = null;
    				this.armed = false;
    			}
    			return;
    		}
    	}

        if (this.tick == 0 && !this.path.isEmpty() && player.isOnGround()
                && !player.isTouchingWater() && !player.isClimbing()
                // Vanilla can keep onGround for one tick after moving beyond a
                // lip. That flag alone is not permission to cancel a jump:
                // Baritone MovementParkour.java:244-248 cancels only before it runs.
                && !player.getWorld().isSpaceEmpty(player,
                        player.getBoundingBox().offset(0.0, -1.0E-5, 0.0))
                && !kaptainwutax.tungsten.task.BowShooter.isActive()
                && !TungstenModDataContainer.minerOwnsAim()) {
            // Read all player fields on the client thread, before any replay input.
            // Do not merely tighten G91's rest-speed threshold: the body can move
            // while a search runs, and a worker can sample different tick phases.
            PathInput currentKeys = new PathInput(input.isForward(),
                    input.isBack(), input.isRight(),
                    input.isLeft(), input.isJump(),
                    input.isSneak(), input.isSprint(),
                    player.getPitch(), player.getYaw());
            long started = System.nanoTime();
            int missed = ReplayFeasibility.firstMissedLanding(player.getWorld(),
                    player instanceof dev.byakushiki.bot.BotPlayerEntity bot
                            ? Agent.of(bot, input)
                            : Agent.of(player),
                    this.path, currentKeys,
                    TungstenConfig.get().enableNativeRotation,
                    0.5);
            replayLiveChecks++;
            replayLiveMaxNanos = Math.max(replayLiveMaxNanos, System.nanoTime() - started);
            if (missed >= 0) {
                replayLiveUnsafe++;
                if (TungstenConfig.get().replayChecksLiveLandings) {
                    replayLiveRefused++;
                    Debug.logMessage("Replay refused before takeoff: live state misses landing at tick " + missed);
                    releaseMovementKeys(input);
                    // No block work has started: preserve the queues, but abandon
                    // this approach so its owner can replan from the actual body.
                    this.path = null;
                    this.armed = false;
                    // Goto's callback checks actual arrival and retries an
                    // unfinished goto. Notify it on rejection too; otherwise
                    // a direct physics caller has no navigator to request a retry.
                    Runnable completion = this.cb;
                    this.cb = null;
                    if (completion != null) completion.run();
                    return;
                }
            }
        }

    	if(this.tick == this.path.size()) {
    		if (tickBreaking(player, input)) {
    			return;
    		}
    		if (tickPlacing(player, input)) {
    			return;
    		}
    		// DID WE ACTUALLY GET THERE? Nothing ever asked.
    		// A path replayed to its end frees the executor (isRunning() is false once
    		// tick > path.size()), the near-goal branch sees "not busy" and orders another
    		// search, and the loop closes. Measured across a five-run sweep, the failing run
    		// had pdNearBusy=1455 / pdNearFind=385 against 304 / 62 in the best one -- five
    		// times as many paths run out. Count arrival against the path's own last cell
    		// before declaring the segment finished, so the two outcomes stop looking alike.
    		try {
    			net.minecraft.util.math.Vec3d last = this.path.get(this.path.size() - 1)
    					.agent.getPos();
    			double dx = player.getX() - last.x, dy = player.getY() - last.y,
    					dz = player.getZ() - last.z;
    			if (dx * dx + dy * dy + dz * dz <= 2.25) execArrived++; else execRanOut++;
    		} catch (Throwable ignored) { execRanOut++; }
    		long endTime = System.currentTimeMillis();
    		long elapsedTime = endTime - startTime;
    		long minutes = (elapsedTime / 1000) / 60;
            long seconds = (elapsedTime / 1000) % 60;
            long milliseconds = elapsedTime % 1000;

            // NOT FOR A ONE-CELL PATH. This line printed on every completion, and a goal that
            // snaps onto the bot's own cell completes a one-cell path every 0.6 s -- 110 of these
            // in two minutes on the 2026-09-11 recording (docs/BARITONE-GAPS.md G30). A route worth
            // reporting has more than one node or took a real amount of time; verbose still sees all.
            if (kaptainwutax.tungsten.TungstenConfig.get().verboseDebugLogging
                    || this.path.size() > 1 || elapsedTime >= 1000) {
                Debug.logMessage("Time taken to execute: " + minutes + " minutes, " + seconds + " seconds, " + milliseconds + " milliseconds");
            }
    		
		    releaseMovementKeys(input);
		    this.path = null;
		    stop = false;
		    TungstenModRenderContainer.RUNNING_PATH_RENDERER.clear();
		    TungstenModRenderContainer.BLOCK_PATH_RENDERER.clear();
		    if (cb != null) {
		    	cb.run();
		    	cb = null;
		    }
	    } else {
		    if (player.isOnGround() && motionAheadLethal(player)) {
		        execMotionLethal++;
		        kaptainwutax.tungsten.path.RouteHazards.refusedExecutor++;
		        Debug.logMessage("Path stopped: the body is heading into a lethal column (off the plan) -- replanning");
		        stop = true;
		        input.setForward(false);
		        input.setSprint(false);
		        input.setJump(false);
		        return;
		    }
		    if (player.isOnGround() && replayAheadLethal(player)) {
		        kaptainwutax.tungsten.path.RouteHazards.refusedExecutor++;
		        Debug.logMessage("Path stopped: the next steps of the replay are lethal (hazard) -- replanning");
		        stop = true;
		        input.setForward(false);
		        input.setSprint(false);
		        input.setJump(false);
		        return;
		    }
		    Node node = this.path.get(this.tick);

		    // Drift detection is handled post-tick in MixinClientPlayerEntity.end()
		    // via Agent.compare() — it correctly compares AFTER vanilla processes
		    // the inputs, so the positions are comparable.

		    if(node.input != null) {
			    float targetYaw = node.input.yaw;
			    float targetPitch = TungstenConfig.get().enablePitchChange
			            ? calculateLookAheadPitch(node, player)
			            : node.input.pitch;

			    // WHO OWNS THE CAMERA WHILE AN ARROW IS ON THE STRING.
			    //
			    // This block drives the yaw to the MOVEMENT direction on every replayed tick, and
			    // BowShooter releases only when |sol.yaw - player.getYaw()| < 3.5 degrees. So while
			    // a path is replaying, movement overwrites the aim every tick and the draw can
			    // never converge: measured on bow_flee with the shot counter, ONE arrow loosed out
			    // of ~20 requested, the other nineteen timing out at 100 ticks as "Bow shot
			    // aborted". The single success came in a hold-position window, which is exactly
			    // when RunAwayTask stops pathing (dist >= keepDistance + 1.5).
			    //
			    // It is also why ranged_moving is GREEN and bow_flee is not: there the BOT stands
			    // still and only the target moves, so no path replay is fighting the aim.
			    //
			    // A player solves this by facing the target and travelling on the strafe keys. So
			    // does this: while a draw is live the aim keeps the camera, and the movement keys
			    // are re-expressed from the planner's yaw frame into the one the bot is actually
			    // facing, which preserves the WORLD-SPACE direction of travel. Gated on
			    // BowShooter.isActive(), so ordinary navigation is byte-for-byte unchanged.
			    // FOR THE WHOLE DRAW, NOT JUST THE END OF IT — TRIED THE NARROW VERSION AND IT
			    // MEASURED WORSE. Reasoning that facing the target costs the sprint (vanilla only
			    // sprints while moving FORWARD), I gated this on BowShooter.isAimCritical(), the
			    // last few ticks before release, expecting the distance back. It halved the shots
			    // and returned nothing:
			    //     whole draw   bowShots 5 / 5 / 3    avg_dist 4.95 / 6.51 / 6.02
			    //     last ticks   bowShots 2            avg_dist 5.98
			    // So the sprint story does not explain the distance, and isAimCritical stays in
			    // BowShooter unused-by-this-path rather than being wired on a hunch.
			    // AND THE SAME ARGUMENT APPLIES TO A PICKAXE. The miner stamps minerAimUntilMs while it
			    // aims at a block; until now nothing on this path read it, so the line below re-pointed the
			    // camera at the next waypoint in the very tick the miner had aimed at the block. Yield the
			    // camera and reframe the keys -- travel direction is preserved in world space.
			    boolean minerAim = TungstenConfig.get().executorYieldsAimToMiner
			            && kaptainwutax.tungsten.TungstenModDataContainer.minerOwnsAim();
			    if (minerAim) execYieldMiner++;
			    boolean aiming = kaptainwutax.tungsten.task.BowShooter.isActive() || minerAim;
			    boolean fwd = node.input.forward, back = node.input.back;
			    boolean left = node.input.left, right = node.input.right;

			    if (aiming) {
			        float[] keys = reframeMovement(node.input, player.getYaw());
			        fwd = keys[0] > 0.35f;
			        back = keys[0] < -0.35f;
			        right = keys[1] > 0.35f;
			        left = keys[1] < -0.35f;
			    } else if (TungstenConfig.get().enableNativeRotation) {
			        applyNativeRotation(input, player, targetYaw, targetPitch);
			    } else {
			        input.setLook(targetYaw, targetPitch);
			        player.setYaw(targetYaw);
			        player.setPitch(targetPitch);
			        player.setHeadYaw(targetYaw);
			    }
			    input.setForward(fwd);
			    input.setBack(back);
			    input.setLeft(left);
			    input.setRight(right);
			    input.setJump(node.input.jump);
			    input.setSneak(node.input.sneak);
			    input.setSprint(node.input.sprint);
			    execTicks++;
			    if (node.input.sprint) execSprintTicks++;
		    }
		    int idx = TungstenModRenderContainer.RUNNING_PATH_RENDERER.size()-1;
		    if (!TungstenModRenderContainer.RUNNING_PATH_RENDERER.isEmpty() && this.tick != 0) {
		    	try {
			    	TungstenModRenderContainer.RUNNING_PATH_RENDERER.remove(TungstenModRenderContainer.RUNNING_PATH_RENDERER.toArray()[idx]);
				} catch (Exception e) {
				}
		    }
	    }
	    this.tick++;
    }


    /**
     * Mine the queued passage cells open. Returns true while mining is in
     * progress (the caller must not finish the path). Targets the first
     * still-solid cell, so gravity blocks that fall into the passage get
     * re-mined; after everything is passable it lingers a few ticks to let
     * falling blocks settle before declaring done.
     */
    private boolean tickBreaking(PlayerEntity player, BotInputController input) {
        if (breakQueue == null || breakQueue.isEmpty()) return false;
        var world = player.getWorld();

        // "STILL THERE?" IS NOT A COLLISION-VOLUME QUESTION. This asked getShapeVolume > 0, so
        // every block with an empty collision shape — grass, torches, flowers, snow layers,
        // cobwebs — was skipped as if already gone, and the queue then reported "Mining done"
        // having mined nothing: register entry C5.4. Baritone asks whether the cell can be
        // WALKED THROUGH, which is the question that actually decides whether a dig is needed,
        // and that predicate came over with the port (MovementHelperB.canWalkThrough, from
        // MovementHelper.java:187-195 with its NO-list of exactly these blocks).
        // ⛔ AND A CARPET IS STILL THERE (G82, round 44). canWalkThrough answers YES for a carpet
        // and for snow layers -- you can walk over them, which is baritone's question -- so a dig
        // queued to REMOVE one (the navigator clearing the feet cell before a tower) reported
        // "Mining done — passage open" twelve ticks later with the carpet untouched, the re-plan
        // asked for the same dig, and the bench stood on its carpet for ninety seconds, "at the
        // dig" a hundred and twenty times. A cell that still has a collision box has not been
        // dug, whatever can be walked through it.
        net.minecraft.util.math.BlockPos target = null;
        for (net.minecraft.util.math.BlockPos pos : breakQueue) {
            if (!kaptainwutax.tungsten.path.movements.MovementHelperB.canWalkThrough(
                    world, pos.getX(), pos.getY(), pos.getZ())
                    || !world.getBlockState(pos).getCollisionShape(world, pos).isEmpty()
                    || kaptainwutax.tungsten.helpers.RealPlacement.obstructsPillarRay(world, pos)) {
                target = pos;
                break;
            }
        }
        if (target == null) {
            // Wait for sand/gravel to land -- when there is any. This waited 12 ticks after EVERY
            // dig run, stone included: 0.6 s a run, which on a tunnel is a pause per block pair
            // (TODOS "stands after a planned dig"; nav_tunnel). baritone waits only where a
            // falling block is involved (MovementHelper.getMiningDurationTicks' includeFalling,
            // MovementPillar / MovementTraverse checking FallingBlock above).
            if ((!TungstenConfig.get().settleOnlyNearFalling || fallingNear(world, breakQueue)) && settleTicks++ < 12) {
                releaseMovementKeys(input);
                input.abortMining();
                return true;
            }
            Debug.logMessage("Mining done — passage open");
            input.abortMining();
            TungstenModRenderContainer.BREAK_PLAN.clear();
            breakQueue = null; breakingTicks = 0; breakBudgetTarget = null; settleTicks = 0; kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            resumeGotoAfterMining(player);
            return false;
        }
        settleTicks = 0;

        if (!BreakRules.canBreak(player.getWorld(), target,
                player.getWorld().getBlockState(target))) {
            Debug.logMessage("Mining aborted (denied by break rules)");
            input.abortMining();
            TungstenModRenderContainer.BREAK_PLAN.clear();
            breakQueue = null; breakingTicks = 0; breakBudgetTarget = null; settleTicks = 0; kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            return false;
        }

        // ⛔ G13, 2026-09-15: `breakingTicks` used to count against the whole `breakQueue`'s
        // lifetime, not the CURRENT cell -- `target` silently advances to the next cell in the
        // queue the moment the previous one breaks (the scan above just finds the first
        // non-passable cell every tick), but the counter never reset between them. A two-block
        // break queue therefore split one 300-tick budget between both blocks instead of getting
        // 300 each, and a single genuinely slow block (obsidian with a stone pick: real, finite,
        // priced by the planner as breakable at ~5000 ticks, not COST_INF) never had a chance
        // against a flat 15-second cap sized for an easy block. `getMiningDurationTicks` is the
        // exact function the planner already used to decide this cell is breakable at all -- if
        // it says a cell needs 5000 ticks, the executor should not give up at 300. Recomputed
        // fresh here rather than threaded through the plan, since it is a pure function of the
        // live block state and whatever tool is actually equipped right now, which can differ
        // from what the planner assumed.
        if (!target.equals(breakBudgetTarget)) {
            breakBudgetTarget = target;
            breakingTicks = 0;
            net.minecraft.block.BlockState targetState = world.getBlockState(target);
            double estimate = kaptainwutax.tungsten.path.movements.MovementHelperB
                    .getMiningDurationTicks(world, player, target.getX(), target.getY(),
                                            target.getZ(), targetState, false);
            // COST_INF (or anything absurd) never reaches this cell in a real plan -- BreakRules
            // already refused it above -- but floor and cap it anyway so a bad estimate can only
            // ever make the watchdog MORE patient within a bound, never unbounded.
            //
            // ⛔ SELF-CAUGHT 2026-09-15: the cap was first written as 6000, which is BELOW what
            // this fix's own flagship example needs. Real vanilla obsidian with a tool that
            // cannot harvest it (stone, iron -- only diamond/netherite qualify) takes 250 s =
            // 5000 ticks by the documented formula, the exact number this fix's own commit
            // message cites. 5000*2+100 = 10100 wants roughly double; a 6000 cap would have
            // clipped that down to barely 1.2x the raw estimate, undermining the margin the
            // formula was written to give. Raised to 12000 (10 minutes) so the case this fix
            // exists for actually gets the intended margin, not just barely enough to scrape by.
            breakBudgetTicks = (int) Math.max(300, Math.min(12000, estimate * 2 + 100));
            breakBudgetEstimate = estimate;
            breakBudgetSized++;
        }
        Vec3d eye = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(target);
        // DECIDE WHICH HALF BEFORE THE INCREMENT, NOT AFTER. The guard used to read
        // `breakingTicks++ > 300 || out of reach`, and re-testing breakingTicks inside the block
        // is off by one: at exactly 300 the guard falls through to the reach test, the
        // post-increment leaves 301 behind, and an out-of-reach abort would be filed as a
        // timeout. Naming both halves up front costs one pure distance call and cannot drift.
        // ONE AIMER PER TICK -- FOR THE DIG TOO (2026-09-16). The walk path already yields the
        // camera to an altoclef miner that stamped minerAimUntilMs (execYieldMiner); this dig path
        // never did. So when DestroyBlockTask went "Block in range, mining" on one block while the
        // navigator's dig held another, the two aimed at different blocks on alternate ticks,
        // vanilla reset the break progress on every crosshair switch, and NEITHER block broke:
        // 8+ s of a bot staring at a stone with its crafting table a block away (2026-09-16
        // recording, 00:12 at 12x), breakMissWhy transit=1035 for that run. Reproduced on the
        // flat stand with the executor's queue and the miner on adjacent blocks: 77 transit
        // misses in 4 s. While the miner owns the aim this dig stands down for the tick -- attack
        // released, camera and watchdog untouched, the queue kept -- and resumes when the claim
        // lapses (300 ms after the miner stops stamping it).
        // ⛔ TO A MINER THAT IS MINING, not to one that merely holds the keys. minerOwnsAim() is
        // also stamped by DestroyBlockTask's back-off branch (a target below the feet, the own
        // floor in the way, sneak held, no swing); yielding to that stood the bot 110 s over
        // three cobblestone on the 2026-09-16 25-minute run (execDigYieldMiner=1392,
        // dbBlocked=1430/0/0). minerOwnsMining() is refreshed by the "Block in range" branch
        // alone.
        if (TungstenConfig.get().executorYieldsAimToMiner
                && kaptainwutax.tungsten.TungstenModDataContainer.minerOwnsMining()) {
            execDigYieldMiner++;
            input.abortMining();
            return true;
        }
        boolean timedOut = breakingTicks++ > breakBudgetTicks;
        boolean outOfReach = eye.squaredDistanceTo(center) > 4.5 * 4.5;
        if (timedOut || outOfReach) {
            if (timedOut) breakAbortTimeout++;
            else {
                breakAbortReach++;
                double d = Math.sqrt(eye.squaredDistanceTo(center));
                if (d < 6.0) breakReachNear++;
                else if (d < 12.0) breakReachMid++;
                else breakReachFar++;
                lastReachAbort = String.format("%.1f@%s", d,
                        target.toShortString().replace(", ", ","));
            }
            Debug.logMessage(String.format(
                    "Mining aborted: ticks=%d dist=%.2f target=%s eye=(%.2f,%.2f,%.2f) est=%.0f budget=%d"
                            + " ground=%b held=%s",
                    breakingTicks, Math.sqrt(eye.squaredDistanceTo(center)),
                    target.toShortString(), eye.x, eye.y, eye.z, breakBudgetEstimate, breakBudgetTicks,
                    player.isOnGround(), player.getMainHandStack().getItem().toString()));
            input.abortMining();
            TungstenModRenderContainer.BREAK_PLAN.clear();
            breakQueue = null; breakingTicks = 0; breakBudgetTarget = null; settleTicks = 0; kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            return false;
        }

        releaseMovementKeys(input);
        // Inventory side (altoclef) equips the best tool for this block; the
        // hook must never be able to break mining.
        if (kaptainwutax.tungsten.TungstenModDataContainer.getEquipToolHook() != null) {
            try {
                kaptainwutax.tungsten.TungstenModDataContainer.getEquipToolHook()
                        .accept(target, player.getWorld().getBlockState(target));
            } catch (Throwable ignored) {}
        }
        // AIM AT A FACE YOU CAN SEE, NOT AT THE CENTRE (G31, 2026-09-11). The centre of a block
        // beside, below or behind another block is routinely hidden -- the crosshair lands on the
        // neighbour, onTarget never becomes true, and the bot stands looking at the wrong block
        // until the 300-tick watchdog gives up: breakAim=365/989/981 (on/off/elsewhere) and 141
        // reach aborts on one recorded run, and the operator's screenshot of a red-boxed block the
        // bot "looks at and does nothing". A player looks at the part of the block they can see.
        // Try the centre, then the six face centres, then the corners; the first point whose ray
        // reaches the target is the aim. With none visible the block is genuinely occluded: mine
        // the occluder first when policy allows (it becomes the head of the queue), else give this
        // cell up NOW rather than in fifteen seconds -- the navigator re-plans from a better cell.
        Vec3d aim = visibleAimPoint(player, world, target, eye, center);
        if (aim == null) {
            net.minecraft.util.hit.BlockHitResult blk = world.raycast(new net.minecraft.world.RaycastContext(
                    eye, center, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                    net.minecraft.world.RaycastContext.FluidHandling.NONE, player));
            net.minecraft.util.math.BlockPos occ = blk != null
                    && blk.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                    ? blk.getBlockPos() : null;
            net.minecraft.util.math.BlockPos floor = player.getBlockPos().down();
            if (occ != null && !occ.equals(target) && !occ.equals(floor)
                    && BreakRules.canBreak(world, occ, world.getBlockState(occ))) {
                if (!occ.equals(breakQueue.get(0))) {
                    breakQueue.remove(occ);
                    breakQueue.add(0, occ);
                    breakOccluderQueued++;
                    Debug.logMessage("Mining: " + target.toShortString() + " is hidden behind "
                            + occ.toShortString() + " — clearing that first");
                }
                target = occ;
                center = Vec3d.ofCenter(target);
                aim = visibleAimPoint(player, world, target, eye, center);
            }
            if (aim == null) {
                breakOccludedUnclearable++;
                Debug.logMessage("Mining aborted: no visible face of " + target.toShortString()
                        + (occ != null ? " (behind " + occ.toShortString() + ")" : "")
                        + " — re-planning from a better cell");
                input.abortMining();
                TungstenModRenderContainer.BREAK_PLAN.clear();
                breakQueue = null; breakingTicks = 0; breakBudgetTarget = null; settleTicks = 0;
                kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
                return false;
            }
        }
        Vec3d d = aim.subtract(eye);
        float wantYaw = (float) Math.toDegrees(-Math.atan2(d.x, d.z));
        float wantPitch = (float) Math.toDegrees(-Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
        kaptainwutax.tungsten.util.WindMouseRotation.get().setTarget(wantYaw, wantPitch);
        float dYaw = net.minecraft.util.math.MathHelper.wrapDegrees(wantYaw - player.getYaw());
        float dPitch = net.minecraft.util.math.MathHelper.wrapDegrees(wantPitch - player.getPitch());
        var look = input.raycastBlock(4.5D);
        boolean onTarget = look instanceof net.minecraft.util.hit.BlockHitResult bhr
                && look.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                && bhr.getBlockPos().equals(target);
        // ⛔ DOES THE AIM EVER ARRIVE? The attack key is pressed ONLY on identity with the planned
        // cell, so a crosshair that never lands there mines nothing while breakQueue stays
        // non-empty and breakingTicks climbs to its 300-tick abort. Measured from the other side
        // first: on stalled wander ticks where this queue was non-empty, altoclef's
        // isBreakingBlock() read FALSE 884 times out of 884 -- vanilla was not breaking at all.
        //
        // These two say which half that is: never on target, or on target and not progressing.
        // Counted here rather than sampled from Nav because onTarget and target already exist at
        // this line, and a counter belongs where its subject is computed.
        if (onTarget) breakOnTarget++; else {
            breakOffTarget++;
            if (look instanceof net.minecraft.util.hit.BlockHitResult miss
                    && look.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
                breakAimedElsewhere++;
                // ⛔ SPLIT "AIM STILL TRAVELLING" FROM "AIM ARRIVED AT A WALL". Both look like a
                // miss and they need opposite fixes. With the residual near zero the crosshair has
                // CONVERGED and still reports a different cell, which can only mean a nearer block
                // is on the ray -- the plan is asking to mine something occluded by something else
                // it has not cleared yet. With a large residual the aim is merely in transit and
                // the next few ticks will fix it by themselves.
                //
                // Named by a sample before it was counted: breakMiss read
                // -3,79,-827 != -1,79,-827 @dy0/dp0 -- same row, two cells apart, zero aim error.
                if (Math.abs(dYaw) < 2.0f && Math.abs(dPitch) < 2.0f) {
                    breakOccluded++;
                    // ⛔ AND IS THE THING IN THE WAY PART OF THE PLAN? This decides WHICH fix.
                    // In the plan, the queue is simply being drained in the wrong ORDER -- the
                    // cell nearer along the ray has to fall first, and mining it is already
                    // sanctioned work. Not in the plan, the PLANNER handed the executor a cell it
                    // cannot see, which is a different bug in a different file.
                    if (breakQueue != null && breakQueue.contains(miss.getBlockPos())) {
                        breakOccluderInPlan++;
                    } else {
                        breakOccluderForeign++;
                    }
                } else breakAimInTransit++;
                // NO SPACES: the verdict line is space-delimited and BlockPos.toShortString()
                // returns "x, y, z", which truncated this field to "259," on its first run.
                lastBreakMiss = miss.getBlockPos().toShortString().replace(", ", ",")
                        + "!=" + target.toShortString().replace(", ", ",")
                        + "@dy" + String.format("%.0f", Math.abs(dYaw))
                        + "/dp" + String.format("%.0f", Math.abs(dPitch));
            } else {
                breakAimedAtNothing++;
            }
        }
        // ⛔ AND IF SOMETHING SOLID IS IN THE WAY, DIG IT -- see TungstenConfig.mineTheBlockInTheWay.
        // 3548 occluded misses across four runs and not one blocker was in the plan. The aim has
        // ARRIVED (that is what the residual test above establishes), so the blocker sits between
        // the eye and the target and the planned cell cannot be reached until it falls.
        //
        // C5.3 is respected, not reopened: that entry is about digging a block whose POLICY was
        // never checked -- the old angle gate tested BreakRules against the planned cell while
        // vanilla destroyed a different one. canBreak is asked about the OCCLUDER here, so a
        // protected block in the way still refuses and the miner still waits.
        boolean clearTheWay = false;
        if (!onTarget && TungstenConfig.get().mineTheBlockInTheWay
                && Math.abs(dYaw) < 2.0f && Math.abs(dPitch) < 2.0f
                && look instanceof net.minecraft.util.hit.BlockHitResult blocker
                && look.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
            net.minecraft.util.math.BlockPos in = blocker.getBlockPos();
            if (BreakRules.canBreak(player.getWorld(), in,
                    player.getWorld().getBlockState(in))) {
                clearTheWay = true;
                breakClearedOccluder++;
            } else {
                breakOccluderProtected++;
            }
        }
        // ⛔ THE DECISIVE QUESTION, ASKED WHERE IT HAS A DENOMINATOR THAT ALWAYS OCCURS.
        //
        // Every "stalled mining" counter so far hangs off the WANDER's denial branch, so it only
        // reads when a playthrough happens to stall while mining -- a lottery that produced 534
        // BRIDGING ticks and no mining at all in one four-run sweep. This asks vanilla directly,
        // inside the miner: with the key pressed and the aim on the planned cell, IS the game
        // actually breaking something?
        //
        // Sampled only when the key was pressed on the PREVIOUS tick as well, because vanilla
        // starts breaking in response to the press and a one-tick lag would otherwise read as a
        // failure. Two consecutive pressed ticks and still nothing breaking is not lag.
        boolean pressed = onTarget || clearTheWay;
        if (pressed && look instanceof net.minecraft.util.hit.BlockHitResult bhr
                && look.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
            mineHits++;
            input.mineBlockTick(bhr.getBlockPos(), bhr.getSide());
        } else {
            if (pressed) mineNoProgress++;
            input.abortMining();
        }
        prevPressed = pressed;
        return true;
    }

    /** Was the attack key pressed for mining on the previous tick? @see #mineHits */
    private boolean prevPressed = false;

    /** Occluders pulled to the head of the break queue, and cells given up because no face of
     *  them was visible and the blocker could not be cleared. Read as breakOcc=queued/unclearable. */
    public static volatile int breakOccluderQueued = 0, breakOccludedUnclearable = 0;

    /** Face-centre and corner offsets tried after the centre, in order. */
    private static final double[][] AIM_OFFSETS = {
            {0, 0.45, 0}, {0, -0.45, 0}, {0.45, 0, 0}, {-0.45, 0, 0}, {0, 0, 0.45}, {0, 0, -0.45},
            {0.4, 0.4, 0.4}, {-0.4, 0.4, 0.4}, {0.4, 0.4, -0.4}, {-0.4, 0.4, -0.4},
            {0.4, -0.4, 0.4}, {-0.4, -0.4, 0.4}, {0.4, -0.4, -0.4}, {-0.4, -0.4, -0.4}};

    /**
     * A point on {@code target} the eye can actually see, or null when every candidate ray is
     * stopped by another block. The centre first (the common case), then the six faces, then the
     * corners -- a sliver of a block seen past an edge is still a valid thing to hit.
     */
    private static Vec3d visibleAimPoint(PlayerEntity player, net.minecraft.world.World world,
                                         net.minecraft.util.math.BlockPos target, Vec3d eye, Vec3d center) {
        if (rayReaches(player, world, target, eye, center)) return center;
        for (double[] o : AIM_OFFSETS) {
            Vec3d p = center.add(o[0], o[1], o[2]);
            if (rayReaches(player, world, target, eye, p)) return p;
        }
        return null;
    }

    private static boolean rayReaches(PlayerEntity player, net.minecraft.world.World world,
                                      net.minecraft.util.math.BlockPos target, Vec3d from, Vec3d to) {
        try {
            net.minecraft.util.hit.BlockHitResult hit = world.raycast(new net.minecraft.world.RaycastContext(
                    from, to, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                    net.minecraft.world.RaycastContext.FluidHandling.NONE, player));
            return hit != null && hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                    && hit.getBlockPos().equals(target);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * With the key held and the aim on the plan, is vanilla ACTUALLY breaking?
     * Read as {@code mine=hits/noProgress}.
     *
     * <p>The denominator is two consecutive ticks of a pressed attack key inside tickBreaking, so
     * it occurs in every run that mines and needs no stall, no wander and no playthrough luck --
     * unlike stallExecWork, whose 0 of 11418 turned out to mix a breaking subset with a bridging
     * subset that could never have read anything else.
     *
     * <p>{@code noProgress} dominating is the defect the earlier figure was read as: the miner is
     * running, aimed and pressing, and the game breaks nothing. {@code hits} dominating means
     * mining works whenever it actually runs, and the stall lives somewhere else entirely.
     */
    public static volatile int mineHits = 0, mineNoProgress = 0;

    /**
     * Ticks where the key was pressed for a BLOCKER rather than the planned cell, and ticks where
     * the blocker was refused by policy. Read as {@code breakClearWay=cleared/protected}.
     *
     * <p>Mechanism counter for {@link kaptainwutax.tungsten.TungstenConfig#mineTheBlockInTheWay};
     * {@code cleared} is 0 in a control arm because the press is what the flag gates, while
     * {@code protected} is 0 there for the same reason and says how often the policy saved a block
     * the geometry wanted gone.
     */
    public static volatile int breakClearedOccluder = 0, breakOccluderProtected = 0;

    /**
     * Did the mining aim arrive? Read as {@code breakAim=onTarget/offTarget/elsewhere/nothing}
     * with {@code breakMiss} naming the last disagreement.
     *
     * <p>{@code elsewhere} means the crosshair found a DIFFERENT block than the plan -- the ray
     * hits something nearer -- and {@code nothing} means it found no block at all. The first is a
     * planning or reach problem, the second an aim that has not converged; they need different
     * fixes, and the attack key is withheld either way.
     */
    public static volatile int breakOnTarget = 0, breakOffTarget = 0,
            breakAimedElsewhere = 0, breakAimedAtNothing = 0;

    /** Last crosshair-vs-plan disagreement, with the residual aim error. @see #breakOnTarget */
    public static volatile String lastBreakMiss = "-";

    /**
     * How a mining attempt ended when it ended badly. Read as {@code breakAbort=timeout/reach}.
     *
     * <p>{@code timeout} is the 300-tick watchdog: fifteen seconds spent on one cell with nothing
     * to show, after which the whole break queue is discarded. {@code reach} is the bot standing
     * further than 4.5 blocks from the cell it planned to mine. The site already logged which half
     * it was; nothing counted it, so the RATE was invisible in every verdict line this project has
     * collected.
     */
    public static volatile int breakAbortTimeout = 0, breakAbortReach = 0;

    /**
     * How far out of reach a mining plan was when it was abandoned.
     * Read as {@code breakReach=near/mid/far} with {@code reachAt} naming the last one.
     *
     * <p>{@code near} (under 6 blocks) is a bot that walked and stopped a little short -- the
     * guard is 4.5, so this is a marginal miss. {@code far} (12 or more) is a plan handed over for
     * a cell the bot never approached, which is a different fault entirely: the physics leg did
     * not deliver it, or the plan was emitted from where it was computed rather than from where
     * the bot would stand.
     */
    public static volatile int breakReachNear = 0, breakReachMid = 0, breakReachFar = 0;

    /** Distance and target of the last reach abort. @see #breakReachNear */
    public static volatile String lastReachAbort = "-";

    /**
     * Of the misses that landed on ANOTHER block, which were aim-in-flight and which were a wall.
     * Read as {@code breakMissWhy=occluded/transit}.
     *
     * <p>{@code occluded} is the crosshair converged (residual under 2 degrees in both axes) and
     * still resolving to a different cell: something nearer is on the ray. Because the attack key
     * is gated on identity with the planned cell, neither block is mined and the queue cannot
     * drain. {@code transit} is the ordinary case of an aim still travelling toward its target,
     * which resolves itself within a few ticks and costs nothing.
     */
    public static volatile int breakOccluded = 0, breakAimInTransit = 0;

    /**
     * When a converged aim was blocked, was the blocker one of our own queued cells?
     * Read as {@code breakOccluder=inPlan/foreign}.
     *
     * <p>{@code inPlan} means the break queue holds both cells and is draining them in an order
     * the geometry forbids: the nearer one shields the further one, and mining it first is work
     * the plan already authorises. {@code foreign} means the blocker was never planned, so the
     * planner produced a target the executor cannot reach along its own sight line -- a fault one
     * layer up, not an ordering problem here.
     */
    public static volatile int breakOccluderInPlan = 0, breakOccluderForeign = 0;

    /**
     * Times a queued PLACE turned out to be the cell the body occupies and was handed to
     * PillarTask instead of being click-placed (docs/BARITONE-GAPS.md G28). Zero means every
     * bridge target really was a neighbouring hole.
     */
    public static volatile int ownCellPlaceAsPillar = 0;
    /** Post-mining resumes left to FastNavigator because the break run was its own. */
    public static volatile int navResumeSkipped = 0;

    /**
     * Does the player's bounding box overlap this cell? A block placed here would be placed INTO
     * the body, which vanilla refuses -- so a plan that asks for it is asking for a PILLAR (jump,
     * then place under yourself), never for a bridge click. Measured on the 2026-09-11 pit stall:
     * "Bridge place aborted (TIMEOUT) dist=1.16 ticks=202 target=1217, 59, 368" every 30 s with the
     * bot standing at 1217.7,59.0,368.7 (G28).
     */
    public static boolean cellHoldsTheBody(net.minecraft.entity.player.PlayerEntity player,
                                           net.minecraft.util.math.BlockPos cell) {
        return player.getBoundingBox().intersects(new net.minecraft.util.math.Box(cell));
    }

    /**
     * Pave the queued bridge-floor supports — the mirror of tickBreaking. Returns true
     * while placing is in progress (segment must not finish). Places the first still-air
     * support against an adjacent solid face; once all are solid it resumes the goto so
     * the continuation search sees the bridged world. The caller (altoclef) equips a
     * block; tungsten does not depend on the inventory layer.
     */
    private boolean tickPlacing(PlayerEntity player, BotInputController input) {
        if (placeQueue == null || placeQueue.isEmpty()) return false;
        placeCalled++;
        var world = player.getWorld();

        net.minecraft.util.math.BlockPos target = null;
        for (net.minecraft.util.math.BlockPos pos : placeQueue) {
            if (kaptainwutax.tungsten.helpers.BlockShapeChecker.getShapeVolume(pos, world) == 0) { target = pos; break; }
        }
        if (target == null) {
            input.setSneak(false);
            placingNow = false;
            TungstenModRenderContainer.PLACE_PLAN.clear();
            placeQueue = null; placingTicks = 0;
            kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            resumeGotoAfterMining(player);
            return false;
        }
        if (kaptainwutax.tungsten.TungstenModDataContainer.getEquipBlockHook() != null) {
            try { kaptainwutax.tungsten.TungstenModDataContainer.getEquipBlockHook().run(); } catch (Throwable ignored) {}
        }
        if (!kaptainwutax.tungsten.helpers.BlockPlaceHelper.isScaffold(player.getMainHandStack())) {
            Debug.logMessage("Bridge place aborted (no block in hand)");
            input.setSneak(false);
            placingNow = false;
            placeQueue = null; placingTicks = 0;
            kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            return false;
        }
        if (kaptainwutax.tungsten.TungstenConfig.get().ownCellPlaceIsPillar
                && cellHoldsTheBody(player, target)) {
            ownCellPlaceAsPillar++;
            Debug.logMessage("Bridge place target is my own cell " + target.toShortString()
                    + " — pillaring instead");
            input.setSneak(false);
            placingNow = false;
            TungstenModRenderContainer.PLACE_PLAN.clear();
            placeQueue = null; placingTicks = 0;
            kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            if (!kaptainwutax.tungsten.task.PillarTask.isActive()) {
                kaptainwutax.tungsten.task.PillarTask.startTo(target.getY() + 1);
            }
            return false;
        }
        Vec3d eye = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(target);
        double placeDist = Math.sqrt(eye.squaredDistanceTo(center));
        if (placeDist > 5.5) {
            placeDeferred++;
            placingNow = false;
            return false;
        }
        placeInRange++;
        if (placingTicks++ > 200) {
            Debug.logMessage(String.format(
                    "Bridge place aborted (TIMEOUT) dist=%.2f ticks=%d target=%s — that cell is off the table for a minute",
                    placeDist, placingTicks, target.toShortString()));
            kaptainwutax.tungsten.path.PlaceRules.refuseForAWhile(target);
            input.setSneak(false);
            placingNow = false;
            TungstenModRenderContainer.PLACE_PLAN.clear();
            placeQueue = null; placingTicks = 0;
            kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            return false;
        }
        if (!kaptainwutax.tungsten.path.PlaceRules.canPlace(world, target)) {
            Debug.logMessage("Bridge place aborted (denied by place rules)");
            input.setSneak(false);
            placingNow = false;
            placeQueue = null; placingTicks = 0;
            kaptainwutax.tungsten.util.WindMouseRotation.get().clearTarget();
            return false;
        }
        net.minecraft.util.math.BlockPos against = null;
        net.minecraft.util.math.Direction side = null;
        for (net.minecraft.util.math.Direction dir : net.minecraft.util.math.Direction.values()) {
            net.minecraft.util.math.BlockPos n = target.offset(dir);
            if (kaptainwutax.tungsten.helpers.RealPlacement.canPlaceAgainst(world, n)) {
                against = n; side = dir.getOpposite(); break;
            }
            if (!kaptainwutax.tungsten.path.PlaceRules.allowedByPolicy(n)) {
                placeDeniedPolicy++;
            } else {
                placeDeniedShape++;
            }
        }
        if (against == null) {
            placeNoSupport++;
            return true;
        }

        input.abortMining();
        boolean bridging = target.getY() < net.minecraft.util.math.MathHelper.floor(player.getY());
        double edgeDist = Math.max(Math.abs(player.getX() - (target.getX() + 0.5)),
                                   Math.abs(player.getZ() - (target.getZ() + 0.5)));
        boolean sneakToPlace = bridging && edgeDist < 1.6;
        input.setSneak(sneakToPlace);
        Vec3d faceCenter = Vec3d.ofCenter(against).add(Vec3d.of(side.getVector()).multiply(0.5));
        Vec3d d = faceCenter.subtract(eye);
        float wantYaw = (float) Math.toDegrees(-Math.atan2(d.x, d.z));
        float wantPitch = (float) Math.toDegrees(-Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));

        net.minecraft.util.math.BlockPos feetCell = player.getBlockPos();
        boolean onAgainst = feetCell.getX() == against.getX() && feetCell.getZ() == against.getZ()
                && feetCell.getY() == against.getY() + 1;
        placingNow = onAgainst;
        if (!onAgainst) {
            return true;
        }

        if (sneakToPlace) {
            Vec3d destCentre = Vec3d.ofCenter(target);
            Vec3d back = eye.subtract(destCentre);
            wantYaw = (float) Math.toDegrees(-Math.atan2(back.x, back.z));
            releaseMovementKeys(input);
            input.setBack(true);
            input.setSneak(true);
        } else {
            releaseMovementKeys(input);
        }
        kaptainwutax.tungsten.util.WindMouseRotation.get().setTarget(wantYaw, wantPitch);
        var realHit = kaptainwutax.tungsten.helpers.RealPlacement.readyToPlace(player, world, target);
        if (realHit != null && (!sneakToPlace || player.isInSneakingPose())
                && kaptainwutax.tungsten.helpers.BlockPlaceHelper.tryPlace(realHit)) {
            placeClicked++;
        }
        return true;
    }

    private void resumeGotoAfterMining(PlayerEntity player) {
        // A break run FastNavigator owns is resumed by FastNavigator (it re-plans from the cell
        // the dig left the body in). Starting a physics search here would put a second driver
        // under its walker -- the two-owners seam this file has paid for before.
        if (kaptainwutax.tungsten.task.FastNavigator.ownsBreakRun()) {
            navResumeSkipped++;
            return;
        }
        Vec3d goal = TungstenMod.getTarget();
        // ⛔ RESUME WHAT THE SEARCH WAS ACTUALLY GIVEN. TungstenMod.getTarget() is written only by
        // hand-driven entries (;goto, the keybinding, follow-entity, py4j), so every altoclef-driven
        // path leaves it stale and the gate below returns on its first line -- which is why 135
        // completed breaks produced zero steps at 1219.5,104.1,-843.5. A goal the pathfinder is
        // actively working is real by definition, whoever supplied it.
        var activePf = TungstenModDataContainer.getPathFinder();
        if (kaptainwutax.tungsten.TungstenConfig.get().resumeUsesSearchTarget
                && activePf != null && activePf.lastSearchTarget != null
                && !TungstenMod.hasRealGotoTarget()) {
            final Vec3d searchGoal = activePf.lastSearchTarget;
            gotoResumedFromSearch++;
            if (searchGoal != null && player.getPos().distanceTo(searchGoal) >= 2.0) {
                // A RESUME MUST NOT KILL A SEARCH THAT IS ALREADY SOLVING THIS GOAL.
                // The dance below is stop -> wait up to five seconds for the thread to die -> search
                // again from scratch, so every resume discards all progress. When resumes arrive faster
                // than a search completes, the search NEVER completes. Measured on the 1219 course:
                // searchAborted=38 with tryEmit=0 -- the physics leg was killed 38 times before it
                // reached its FIRST attempt to hand back a route. The bot cannot move, the stall
                // detector fires precisely because it is not moving, and the abort is what keeps it
                // still. Same defect rerootMustExtendTheGuide fixed on the block-space side.
                if (kaptainwutax.tungsten.TungstenConfig.get().resumeLetsTheSameSearchFinish
                        && activePf.active.get()
                        && activePf.lastSearchTarget != null
                        && activePf.lastSearchTarget.squaredDistanceTo(searchGoal) < 4.0) {
                    kaptainwutax.tungsten.path.PathFinder.resumeLetItFinish++;
                    return;
                }
                Thread mineResumeThread = new Thread(TungstenRuntime.wrap(() -> {
                    try {
                        kaptainwutax.tungsten.path.PathFinder.noteStop("PathExecutor@909");
                        TungstenModDataContainer.getPathFinder().stop.set(true);
                        for (int i = 0; i < 20 && TungstenModDataContainer.getPathFinder().thread != null; i++) {
                            Thread.sleep(250);
                        }
                        TungstenModDataContainer.getPathFinder().stop.set(false);
                        TungstenModDataContainer.getPathFinder().find(
                                player.getWorld(),
                                searchGoal, player);
                    } catch (Throwable ignored) {}
                }), "tungsten-mine-resume");
                mineResumeThread.setDaemon(true);
                mineResumeThread.start();
            }
            return;
        }
        // ⛔ THERE MAY BE NO GOTO TO RESUME, AND THEN THIS AIMS AT A DEBUG CONSTANT.
        //
        // TungstenMod.getTarget() is the module-global goto destination, and it is INITIALISED to
        // (0.5, 10.0, 0.5) -- a leftover default from when the mod was driven by hand. It is only
        // ever written by ;goto, the create-goal keybinding, follow-entity and a few py4j
        // primitives. The altoclef task drive never writes it: it calls FastNavigator.start(gp)
        // directly. So on a bench, and during any altoclef-driven playthrough, TARGET holds y=10
        // for the whole session -- seventy-one blocks above the arena floor.
        //
        // This method fires whenever a mining segment completes ("Mining done - passage open"), so
        // every task that breaks a block hands the navigator that constant. Traced on mine_stone,
        // three runs, identical every time:
        //   MovementQueue: 9 movement(s) 0,-63,0 -> 0,-54,0 CLIMB+9 for goal=(0.5,10.0,0.5)
        // From the bottom of its own pit the only way toward y=10 is up, so the bot spends the
        // cobblestone it just mined building a tower and stands on top of it for the rest of the
        // run. Classified over 35 runs: 13 of the 19 failures end exactly like that, scoring zero.
        //
        // Six mechanisms were proposed for that tower and five were refuted. None of them was this,
        // because the goal was never printed next to the route -- the flee goal being served at the
        // same moment reads away=0.5,-60.0,-4.5, which is perfectly sensible, and was blamed twice.
        if (kaptainwutax.tungsten.TungstenConfig.get().gotoResumeNeedsRealTarget
                && !TungstenMod.hasRealGotoTarget()) {
            return;
        }
        if (goal == null || player.getPos().distanceTo(goal) < 2.0) return;
        // THE NAVIGATOR DOES NOT NEED THE PHYSICS THREAD DEAD. Waiting for it costs up to
        // FIVE SECONDS per resume, and a bridge is a loop: place, resume, walk, place. That
        // wait is why a sixty-second run managed one or two blocks — most of it was spent
        // watching a search thread it was not going to use. Wait only when physics is the one
        // that will drive.
        if (kaptainwutax.tungsten.TungstenConfig.get().fastBlockFirst) {
            kaptainwutax.tungsten.task.FastNavigator.start(goal);
            return;
        }
        // A RESUME MUST NOT KILL A SEARCH THAT IS ALREADY SOLVING THIS GOAL.
        // The dance below is stop -> wait up to five seconds for the thread to die -> search
        // again from scratch, so every resume discards all progress. When resumes arrive faster
        // than a search completes, the search NEVER completes. Measured on the 1219 course:
        // searchAborted=38 with tryEmit=0 -- the physics leg was killed 38 times before it
        // reached its FIRST attempt to hand back a route. The bot cannot move, the stall
        // detector fires precisely because it is not moving, and the abort is what keeps it
        // still. Same defect rerootMustExtendTheGuide fixed on the block-space side.
        // Placed AFTER the navigator branch on purpose: FastNavigator is a DIFFERENT driver that
        // does not need the physics thread dead, so guarding before it would withhold a
        // legitimate start instead of preventing a needless kill.
        var pfSame = TungstenModDataContainer.getPathFinder();
        if (kaptainwutax.tungsten.TungstenConfig.get().resumeLetsTheSameSearchFinish
                && pfSame != null && pfSame.active.get()
                && pfSame.lastSearchTarget != null
                && pfSame.lastSearchTarget.squaredDistanceTo(goal) < 4.0) {
            kaptainwutax.tungsten.path.PathFinder.resumeLetItFinish++;
            return;
        }
        Thread buildResumeThread = new Thread(TungstenRuntime.wrap(() -> {
            try {
                kaptainwutax.tungsten.path.PathFinder.noteStop("PathExecutor@976");
                TungstenModDataContainer.getPathFinder().stop.set(true);
                for (int i = 0; i < 20 && TungstenModDataContainer.getPathFinder().thread != null; i++) {
                    Thread.sleep(250);
                }
                TungstenModDataContainer.getPathFinder().stop.set(false);
                // RESUME THROUGH THE ROUTE'S OWNER. This restarted the PHYSICS search on the
                // final goal, bypassing the navigator — the same mistake ;goto used to make.
                // On any route physics cannot solve it burns its full budget before giving up,
                // so a bridge that needs many blocks got one or two placements in a whole run:
                // place, hand the whole route to physics, wait 20 s, repeat. When the
                // navigator is driving, hand it back to the navigator instead.
                TungstenModDataContainer.getPathFinder().find(player.getWorld(), goal, player);
            } catch (Throwable ignored) {}
        }), "tungsten-build-resume");
        buildResumeThread.setDaemon(true);
        buildResumeThread.start();
    }

    private static void releaseMovementKeys(BotInputController input) {
        input.clearMovement();
    }

    /**
     * Apply rotation via pixel-quantized changeLookDirection.
     * Converts degree deltas to integer mouse pixels and back,
     * making the rotation indistinguishable from a physical mouse.
     */
    /**
     * The planned movement, expressed in the yaw the bot is ACTUALLY facing.
     *
     * <p>The planner emits its keys relative to {@code input.yaw}. If something else owns the
     * camera — an aim, for instance — pressing those same keys walks a different way in the world,
     * because forward means "where I am looking". This converts the plan to a world-space heading
     * and reads it back out in the current frame, so the bot travels where it was told to while
     * facing wherever it is aiming.
     *
     * @return {@code {forwardAmount, strafeAmount}}, each in [-1, 1]; positive strafe is RIGHT.
     */
    private static float[] reframeMovement(PathInput in, float currentYaw) {
        float f = (in.forward ? 1f : 0f) - (in.back ? 1f : 0f);
        float s = (in.right ? 1f : 0f) - (in.left ? 1f : 0f);
        if (f == 0f && s == 0f) {
            return new float[]{0f, 0f};
        }
        // Minecraft yaw: 0 faces +Z, and increasing yaw turns clockwise seen from above.
        double planned = Math.toRadians(in.yaw);
        double sinP = Math.sin(planned), cosP = Math.cos(planned);
        // World heading of the planned keys.
        double wx = -f * sinP + s * cosP;
        double wz = f * cosP + s * sinP;

        double cur = Math.toRadians(currentYaw);
        double sinC = Math.sin(cur), cosC = Math.cos(cur);
        // Project the world heading back onto the CURRENT facing's axes.
        double fwd = -wx * sinC + wz * cosC;
        double str = wx * cosC + wz * sinC;

        double len = Math.sqrt(fwd * fwd + str * str);
        if (len > 1.0E-6) {
            fwd /= len;
            str /= len;
        }
        return new float[]{(float) fwd, (float) str};
    }

    private static void applyNativeRotation(BotInputController input, PlayerEntity player, float targetYaw, float targetPitch) {
        double deltaYaw = targetYaw - player.getYaw();
        double deltaPitch = targetPitch - player.getPitch();

        double sensScale = ReplayFeasibility.nativeScale(0.5);
        double degreesPerPixel = sensScale * 0.15;

        long pixelsX = Math.round(deltaYaw / degreesPerPixel);
        long pixelsY = Math.round(deltaPitch / degreesPerPixel);

        float newYaw = (float) (player.getYaw() + pixelsX * degreesPerPixel);
        float newPitch = (float) (player.getPitch() + pixelsY * degreesPerPixel);
        input.setLook(newYaw, newPitch);
        player.setYaw(newYaw);
        player.setPitch(net.minecraft.util.math.MathHelper.clamp(newPitch, -90.0F, 90.0F));
        player.setHeadYaw(newYaw);
    }

    /**
     * Look a few nodes ahead in the path and compute the pitch angle
     * from the slope of the route, limiting the change per tick.
     *
     * Returns the node's original pitch when the move intentionally set it
     * (swimming, climbing) — detected by checking whether the node's pitch
     * differs from its parent's. In those cases overriding pitch would
     * break the physics that depend on it.
     */
    private float calculateLookAheadPitch(Node currentNode, PlayerEntity player) {
        if (this.path == null || player.isTouchingWater() || player.isClimbing() || player.isFallFlying())
            return currentNode.input.pitch;

        // If the move explicitly changed pitch (swimming, climbing),
        // respect the pathfinder's value — it affects physics.
        if (currentNode.parent != null
                && Math.abs(currentNode.input.pitch - currentNode.parent.agent.pitch) > 0.01F) {
            return currentNode.input.pitch;
        }

        int ahead = TungstenConfig.get().pitchLookAheadNodes;
        int targetIdx = Math.min(this.tick + ahead, this.path.size() - 1);

        Vec3d from = currentNode.agent.getPos();
        Vec3d to = this.path.get(Math.max(0, targetIdx)).agent.getPos();
        Vec3d delta = to.subtract(from);
        float target = WalkingView.pitch(delta.y, delta.horizontalLength());
        return player.getPitch() + Math.clamp(target - player.getPitch(), -4f, 4f);
    }

    public static TungstenPlayerInput optionsToPlayerInput(BotInputController input) {
    	return new TungstenPlayerInput(input.isForward(), input.isBack(), input.isLeft(), input.isRight(), input.isJump(), input.isSneak(), input.isSprint());
    }


    /** A falling block above any dug cell, or a falling-block entity near one: worth a settle. */
    private static boolean fallingNear(net.minecraft.world.World world,
                                       java.util.List<net.minecraft.util.math.BlockPos> cells) {
        if (cells == null) return false;
        for (net.minecraft.util.math.BlockPos c : cells) {
            if (world.getBlockState(c.up()).getBlock() instanceof net.minecraft.block.FallingBlock) return true;
            if (!world.getEntitiesByClass(net.minecraft.entity.FallingBlockEntity.class,
                    new net.minecraft.util.math.Box(c).expand(1.5), e -> true).isEmpty()) return true;
        }
        return false;
    }
}

