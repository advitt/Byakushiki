package kaptainwutax.tungsten.task;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.helpers.DirectionHelper;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.block.SlimeBlock;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldView;

/**
 * Crossing a slime pad, driven tick by tick per-bot for Fabric 1.21.1 server fake players.
 */
public final class SlimeBounceTask {

    private static final int TICK_BUDGET = 200;

    public static final class State {
        public boolean active = false;
        public BlockPos target;
        public int ticks;
        public int bounces;
        public double lastY;
        public boolean launched;
        public volatile boolean probing = false;
        public volatile double probeMin, probeMax;
    }

    private static final State FALLBACK = new State();

    public static volatile int starts = 0;

    private SlimeBounceTask() {}

    private static State st() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.slimeState() : FALLBACK;
    }

    public static void probeStart() {
        State s = st();
        PlayerEntity p = TungstenModDataContainer.getPlayer();
        s.probeMin = s.probeMax = (p == null ? 0 : p.getY());
        s.probing = true;
    }

    public static void probeStop() {
        st().probing = false;
    }

    public static double probeMin() {
        return st().probeMin;
    }

    public static double probeMax() {
        return st().probeMax;
    }

    private static void probeTick(State s, PlayerEntity player) {
        if (!s.probing) return;
        double y = player.getY();
        if (y < s.probeMin) s.probeMin = y;
        if (y > s.probeMax) s.probeMax = y;
    }

    public static boolean startTo(BlockPos landing) {
        PlayerEntity p = TungstenModDataContainer.getPlayer();
        if (p == null || landing == null) return false;
        State s = st();
        synchronized (s) {
            s.target = landing;
            s.ticks = 0;
            s.bounces = 0;
            s.lastY = p.getY();
            s.launched = false;
            s.active = true;
        }
        starts++;
        Debug.logMessage("Slime crossing to " + landing.toShortString());
        return true;
    }

    public static boolean isActive() {
        return st().active;
    }

    public static int getBounces() {
        return st().bounces;
    }

    public static void stop() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.slimeState() : FALLBACK;
        boolean wasActive = s.active;
        s.active = false;
        if (ctx != null && wasActive) {
            BotInputController ic = ctx.input();
            ic.setForward(false);
            ic.setSprint(false);
            ic.setJump(false);
        }
        WindMouseRotation.get().clearTarget();
    }

    public static void tick(PlayerEntity player) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.slimeState() : FALLBACK;
        if (player == null || ctx == null) return;
        probeTick(s, player);
        if (!s.active) return;

        WorldView world = player.getWorld();
        Vec3d pos = player.getPos();
        Vec3d tgt = Vec3d.ofBottomCenter(s.target);
        BotInputController ic = ctx.input();

        double horiz = Math.hypot(tgt.x - pos.x, tgt.z - pos.z);
        boolean onSlime = player.isOnGround()
                && world.getBlockState(player.getBlockPos().down()).getBlock() instanceof SlimeBlock;

        if (!player.isOnGround() || onSlime) s.launched = true;

        if (s.launched && player.isOnGround() && !onSlime && horiz < 1.6) {
            Debug.logMessage("Slime crossing done (" + s.bounces + " bounce(s))");
            stop();
            return;
        }
        if (s.launched && player.isOnGround() && !onSlime && horiz >= 1.6) {
            Debug.logMessage("Slime crossing ended off-target at "
                    + player.getBlockPos().toShortString());
            stop();
            return;
        }
        if (++s.ticks > TICK_BUDGET) {
            Debug.logMessage("Slime crossing gave up after " + s.ticks + " ticks");
            stop();
            return;
        }

        if (player.getY() > s.lastY + 0.3) s.bounces++;
        s.lastY = player.getY();

        WindMouseRotation.get().setTargetFast(
                (float) DirectionHelper.calcYawFromVec3d(pos, tgt), 0);
        boolean overTarget = horiz < 1.5 && pos.y > tgt.y + 0.5;
        ic.setForward(!overTarget);
        ic.setSprint(!overTarget);
        ic.setBack(false);
        ic.setLeft(false);
        ic.setRight(false);
        ic.setSneak(false);

        boolean lastPadCell = onSlime && !(world.getBlockState(
                player.getBlockPos().down().offset(
                        Direction.getFacing(tgt.x - pos.x, 0, tgt.z - pos.z)))
                .getBlock() instanceof SlimeBlock);
        ic.setJump(lastPadCell);

        if (TungstenConfig.get().verboseDebugLogging && (s.ticks % 8 == 0)) {
            Vec3d v = player.getVelocity();
            Debug.logMessage(String.format(
                    "BOUNCE t=%d pos=(%.1f,%.1f,%.1f) vel=(%.2f,%.2f) horiz=%.1f slime=%b",
                    s.ticks, pos.x, pos.y, pos.z, v.x, v.y, horiz, onSlime));
        }
    }
}
