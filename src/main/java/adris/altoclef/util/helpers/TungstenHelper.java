package adris.altoclef.util.helpers;

import adris.altoclef.AltoClef;
import adris.altoclef.Debug;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.path.PathExecutor;
import kaptainwutax.tungsten.path.PathFinder;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-bot Tungsten pathfinder integration.
 *
 * When activated, Tungsten locks control for LOCK_DURATION_MS so progress checkers
 * don't immediately interrupt it. All mutable tracking fields live in {@link State}
 * on {@link BotTungstenContext} so multiple bots operate independently.
 */
public class TungstenHelper {

    public static final class State {
        public boolean active = false;
        public int failCount = 0;
        public long lastStartTime = 0;
        public volatile boolean primary = true;
        public int barrenStreak = 0;
        public long lockUntil = 0;
        public long lastRetargetTime = 0;
        public Entity lockedEntity = null;
        public Vec3d lockStartTargetPos;
        public final Map<Integer, Integer> barrenByEntity =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<Integer, Integer> eldest) {
                        return size() > 8;
                    }
                };
        public volatile int tpNotLoaded, tpFailCount, tpBarren, tpCooldown, tpAccepted, tpBarrenBypassed;
        public double lockStartDist = -1;
        public Vec3d lockStartPlayerPos = null;
        public final Deque<String> barrenGeom = new ArrayDeque<>();
        public volatile int lockBarren, lockProductive, findRefused;
        public volatile int lockRetargetDone, lockRetargetSkipped;
        public Vec3d lastRetargetTarget;
        public volatile int lockTicks, lockSearching, lockExecuting, lockWalking, lockQueue, lockIdle, lockMoved;
        public volatile int lockDroppedIdle;
        public int idleStreak;
        public Vec3d lockLastPos;
    }

    private static final State FALLBACK_STATE = new State();

    private static State s() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.tungstenHelperState() : FALLBACK_STATE;
    }

    public static void setPrimary(boolean p) { s().primary = p; }
    public static boolean isPrimary() { return s().primary; }

    private static final int MAX_FAIL_COUNT = 5;
    private static final int MAX_BARREN_LOCKS = 2;
    private static final long COOLDOWN_MS = 1000;
    private static final long LOCK_DURATION_MS = 30_000;
    private static final long RETARGET_INTERVAL_MS = 3000;
    private static final long FALLBACK_SEARCH_TIMEOUT_MS = 2000L;
    private static final double FALLBACK_MIN_DIST_PATH = 0.3;
    private static final double LOCK_PROGRESS_BLOCKS = 0.5;

    public static boolean isTungstenLoaded() {
        return TungstenModDataContainer.getPathFinder() != null
                && TungstenModDataContainer.getExecutor() != null;
    }

    private static void applyFallbackTuning(PathFinder pf) {
        TungstenConfig.get().searchTimeoutMs = FALLBACK_SEARCH_TIMEOUT_MS;
        pf.minDistPath = FALLBACK_MIN_DIST_PATH;
    }

    public static boolean tryPathTo(Vec3d target) {
        return tryPathTo(target, false);
    }

    private static boolean tryPathTo(Vec3d target, boolean isEntityLock) {
        State st = s();
        if (!isTungstenLoaded()) { st.tpNotLoaded++; return false; }
        if (st.failCount >= MAX_FAIL_COUNT) { st.tpFailCount++; return false; }

        boolean barrenApplies = !TungstenConfig.get().barrenGateIsForEntityLocksOnly || isEntityLock;
        if (TungstenConfig.get().barrenGateIsForEntityLocksOnly
                && !isEntityLock && st.barrenStreak >= MAX_BARREN_LOCKS) {
            st.tpBarrenBypassed++;
        }
        if (barrenApplies
                && TungstenConfig.get().barrenLockCountsAsFailure
                && st.barrenStreak >= MAX_BARREN_LOCKS && !isLocked()) {
            st.tpBarren++;
            return false;
        }

        long now = System.currentTimeMillis();
        if (now - st.lastStartTime < COOLDOWN_MS && !isLocked()) { st.tpCooldown++; return false; }

        try {
            var player = AltoClef.getInstance().getPlayer();
            var world = AltoClef.getInstance().getWorld();
            if (player == null || world == null) return false;

            PathFinder pf = TungstenModDataContainer.getPathFinder();
            boolean tungstenBusy = pf.active.get() || TungstenModDataContainer.isExecutorRunning();

            if (isLocked() && tungstenBusy) {
                if (now - st.lastRetargetTime > RETARGET_INTERVAL_MS) {
                    st.lockRetargetDone++;
                    boolean targetStands = st.lastRetargetTarget != null
                            && st.lastRetargetTarget.squaredDistanceTo(target)
                               < TungstenConfig.get().lockRetargetMoveBlocks
                                 * TungstenConfig.get().lockRetargetMoveBlocks;
                    boolean settledDrop = st.lockedEntity instanceof net.minecraft.entity.ItemEntity
                            && st.lockedEntity.isOnGround()
                            && st.lockedEntity.getVelocity().horizontalLengthSquared() < 0.0025;
                    boolean skipReplan =
                            (TungstenConfig.get().lockSkipsReplanForSettledDrops && settledDrop)
                            || (targetStands
                                && (TungstenConfig.get().lockSkipsReplanWhileTargetStands
                                    || (TungstenConfig.get().lockKeepsRouteWhileTargetStands
                                        && adris.altoclef.control.Nav.isExecutingRoute())));
                    if (skipReplan) {
                        st.lockRetargetSkipped++;
                        st.lockRetargetDone--;
                    } else {
                        applyFallbackTuning(pf);
                        pf.find(world, target, player);
                        st.lastRetargetTarget = target;
                        Debug.logInternal("[TungstenHelper] Retargeted to " + formatVec(target));
                    }
                    st.lastRetargetTime = now;
                }
                return true;
            }

            if (isLocked()) {
                applyFallbackTuning(pf);
                boolean restarted = pf.find(world, target, player);
                if (!restarted) {
                    st.findRefused++;
                    if (TungstenConfig.get().pathStartMustSucceed) {
                        return false;
                    }
                }
                st.lastStartTime = now;
                st.lastRetargetTime = now;
                Debug.logInternal("[TungstenHelper] Lock active, restarting path to " + formatVec(target));
                return true;
            }

            applyFallbackTuning(pf);
            boolean started = pf.find(world, target, player);
            if (!started) {
                st.findRefused++;
                if (TungstenConfig.get().pathStartMustSucceed) {
                    return false;
                }
            }
            st.lastStartTime = now;
            st.lastRetargetTime = now;
            st.lockUntil = now + LOCK_DURATION_MS;
            try {
                st.lockStartDist = st.lockedEntity != null && !st.lockedEntity.isRemoved()
                        ? player.getPos().distanceTo(st.lockedEntity.getPos()) : -1;
                st.lockStartPlayerPos = player.getPos();
                st.lockStartTargetPos = st.lockedEntity != null && !st.lockedEntity.isRemoved()
                        ? st.lockedEntity.getPos() : null;
            } catch (Exception ignored) {
                st.lockStartDist = -1;
                st.lockStartPlayerPos = null;
                st.lockStartTargetPos = null;
            }
            st.active = true;

            Debug.logInternal("[TungstenHelper] LOCKED for 30s, pathfinding to " + formatVec(target));
            return true;
        } catch (Exception e) {
            Debug.logWarning("[TungstenHelper] Failed to start: " + e.getMessage());
            st.failCount++;
            return false;
        }
    }

    public static boolean tryPathToEntity(Entity entity) {
        if (entity == null || entity.isRemoved()) return false;
        State st = s();
        if (TungstenConfig.get().barrenStreakPerEntity) {
            st.barrenStreak = st.barrenByEntity.getOrDefault(entity.getId(), 0);
        } else if (!entity.equals(st.lockedEntity)) {
            st.barrenStreak = 0;
        }
        st.lockedEntity = entity;
        return tryPathTo(entity.getPos(), true);
    }

    public static boolean tickLock() {
        if (!isLocked()) return false;
        State st = s();
        if (st.lockedEntity != null && !st.lockedEntity.isRemoved()) {
            tryPathTo(st.lockedEntity.getPos());
        }
        return true;
    }

    public static long lockUntilMs() {
        return s().lockUntil;
    }

    public static void tickLockAnatomy() {
        State st = s();
        try {
            if (!isLocked()) { st.lockLastPos = null; st.idleStreak = 0; return; }
            st.lockTicks++;
            PathFinder pf = TungstenModDataContainer.getPathFinder();
            boolean searching = pf != null && pf.active.get();
            boolean exec = TungstenModDataContainer.isExecutorRunning();
            boolean walk = kaptainwutax.tungsten.task.BlockPathWalker.isRunning();
            boolean queue = kaptainwutax.tungsten.path.movements.MovementQueue.isRunning();
            if (searching) st.lockSearching++;
            if (exec) st.lockExecuting++;
            if (walk) st.lockWalking++;
            if (queue) st.lockQueue++;
            boolean idle = !searching && !exec && !walk && !queue;
            if (idle) st.lockIdle++;

            if (idle) st.idleStreak++; else st.idleStreak = 0;
            if (st.idleStreak >= TungstenConfig.get().idleLockGraceTicks
                    && TungstenConfig.get().idleLockIsNotALock) {
                st.lockDroppedIdle++;
                st.idleStreak = 0;
                scoreExpiredLock();
                st.lockUntil = 0;
                st.lockedEntity = null;
                st.lockLastPos = null;
                return;
            }
            var self = AltoClef.getInstance().getPlayer();
            if (self != null) {
                if (st.lockLastPos != null && self.getPos().squaredDistanceTo(st.lockLastPos) > 0.0004) {
                    st.lockMoved++;
                }
                st.lockLastPos = self.getPos();
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isLocked() {
        State st = s();
        if (st.lockUntil == 0) return false;
        if (System.currentTimeMillis() > st.lockUntil) {
            st.lockUntil = 0;
            scoreExpiredLock();
            return false;
        }
        return true;
    }

    private static void scoreExpiredLock() {
        State st = s();
        try {
            if (st.lockStartDist < 0 || st.lockedEntity == null || st.lockedEntity.isRemoved()) {
                return;
            }
            var player = AltoClef.getInstance().getPlayer();
            if (player == null) return;
            double now = player.getPos().distanceTo(st.lockedEntity.getPos());
            if (st.lockStartDist - now < LOCK_PROGRESS_BLOCKS) {
                st.lockBarren++;
                recordBarrenGeometry(player, now);
                st.barrenStreak++;
                if (TungstenConfig.get().barrenStreakPerEntity) {
                    st.barrenByEntity.put(st.lockedEntity.getId(), st.barrenStreak);
                }
            } else {
                st.lockProductive++;
                st.barrenStreak = 0;
                if (TungstenConfig.get().barrenStreakPerEntity) {
                    st.barrenByEntity.remove(st.lockedEntity.getId());
                }
            }
        } catch (Exception ignored) {
        } finally {
            st.lockStartDist = -1;
        }
    }

    private static void recordBarrenGeometry(net.minecraft.entity.player.PlayerEntity player, double endDist) {
        State st = s();
        try {
            double moved = st.lockStartPlayerPos == null ? -1 : player.getPos().distanceTo(st.lockStartPlayerPos);
            double tMoved = (st.lockStartTargetPos == null || st.lockedEntity == null
                    || st.lockedEntity.isRemoved())
                    ? -1 : st.lockedEntity.getPos().distanceTo(st.lockStartTargetPos);
            String what = st.lockedEntity instanceof net.minecraft.entity.ItemEntity item
                    ? item.getStack().getItem().toString() : st.lockedEntity.getType().toString();
            int dot = what.lastIndexOf('.');
            if (dot >= 0) what = what.substring(dot + 1);
            var lp = st.lockedEntity.getPos();
            double dy = lp.y - player.getPos().y;
            double horiz = Math.hypot(lp.x - player.getPos().x, lp.z - player.getPos().z);
            String owner = "?";
            try {
                var chain = AltoClef.getInstance().getTaskRunner().getCurrentTaskChain();
                if (chain != null && !chain.getTasks().isEmpty()) {
                    owner = chain.getTasks().get(chain.getTasks().size() - 1).toString();
                    if (owner.length() > 44) owner = owner.substring(0, 44);
                    owner = owner.replace(' ', '_');
                }
            } catch (Exception ignored) {
            }
            String where = "";
            try {
                var self = AltoClef.getInstance().getPlayer();
                if (self != null) {
                    where = String.format(java.util.Locale.ROOT, "@bot[%.2f,%.2f,%.2f]",
                            self.getX(), self.getY(), self.getZ());
                }
            } catch (Throwable ignored) {
            }
            st.barrenGeom.addLast(String.format(java.util.Locale.ROOT,
                    "%s:%.1f>%.1f,m%.1f,t%.1f,h%.1f,dy%+.1f%s|%s",
                    what, st.lockStartDist, endDist, moved, tMoved, horiz, dy, where, owner));
            while (st.barrenGeom.size() > 3) st.barrenGeom.removeFirst();
        } catch (Exception ignored) {
        }
    }

    public static void clearBarrenGeometry() {
        s().barrenGeom.clear();
    }

    public static String barrenGeometry() {
        State st = s();
        return st.barrenGeom.isEmpty() ? "-" : String.join(";", st.barrenGeom);
    }

    public static void releaseIdleLock() {
        State st = s();
        scoreExpiredLock();
        int keepStreak = st.barrenStreak;
        stop();
        st.barrenStreak = keepStreak;
    }

    public static void holdStill() {
        try {
            BotTungstenContext ctx = TungstenRuntime.currentOrNull();
            if (ctx != null) {
                ctx.input().clearMovement();
            }
        } catch (Exception ignored) {
        }
    }

    public static void stop() {
        if (!isTungstenLoaded()) return;
        State st = s();
        try {
            PathFinder.noteStop("TungstenHelper@stop");
            PathFinder pf = TungstenModDataContainer.getPathFinder();
            if (pf != null) {
                pf.stop.set(true);
            }
            PathExecutor exec = TungstenModDataContainer.getExecutor();
            if (exec != null) {
                exec.cancelBlockWork();
                exec.stop = true;
            }
            st.active = false;
            st.lockUntil = 0;
            st.lockedEntity = null;
            st.lockStartDist = -1;
            st.barrenStreak = 0;
            Debug.logInternal("[TungstenHelper] Stopped (lock cleared)");
        } catch (Exception e) {
            Debug.logWarning("[TungstenHelper] Failed to stop: " + e.getMessage());
        }
    }

    public static boolean isCombatActive() {
        try {
            return kaptainwutax.tungsten.task.BowShooter.isActive()
                    || kaptainwutax.tungsten.task.BridgeTask.isActive()
                    || kaptainwutax.tungsten.task.PillarTask.isActive()
                    || kaptainwutax.tungsten.task.BlockPathWalker.isRunning();
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isActive() {
        if (!isTungstenLoaded()) return false;
        if (isLocked()) return true;
        State st = s();
        if (!st.active) return false;
        PathFinder pf = TungstenModDataContainer.getPathFinder();
        boolean busy = (pf != null && pf.active.get()) || TungstenModDataContainer.isExecutorRunning();
        if (!busy) st.active = false;
        return busy;
    }

    public static void reset() {
        State st = s();
        st.failCount = 0;
        st.active = false;
        st.lastStartTime = 0;
        st.lockUntil = 0;
        st.lockedEntity = null;
        st.lastRetargetTime = 0;
        st.barrenStreak = 0;
    }

    private static String formatVec(Vec3d v) {
        return String.format("(%.0f, %.0f, %.0f)", v.x, v.y, v.z);
    }
}
