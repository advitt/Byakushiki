package kaptainwutax.tungsten.task;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.TungstenModRenderContainer;
import kaptainwutax.tungsten.helpers.BlockPlaceHelper;
import kaptainwutax.tungsten.helpers.RealPlacement;
import kaptainwutax.tungsten.path.PlaceRules;
import kaptainwutax.tungsten.path.movements.Movement;
import kaptainwutax.tungsten.path.movements.RotationHelper;
import kaptainwutax.tungsten.render.Color;
import kaptainwutax.tungsten.render.Cuboid;
import kaptainwutax.tungsten.util.ScaffoldRegistry;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

/**
 * Sneak-bridge across a gap, adapted per-bot for Fabric 1.21.1 server fake players.
 */
public final class BridgeTask {

    private static final int AIM_PATIENCE = 100;

    public static final class State {
        public boolean active = false;
        public Direction dir;
        public int blocksRequested;
        public int placed;
        public int stuckTicks;
        public double lastProgress;
        public int placedAtLastCheck;
        public boolean aimingToPlace;
        public int aimTicks;
        public double startAlong = Double.NaN;
    }

    private static final State FALLBACK = new State();

    private BridgeTask() {}

    private static State st() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.bridgeState() : FALLBACK;
    }

    public static boolean start(String direction, int blocks) {
        Direction d = switch (direction == null ? "" : direction.toLowerCase()) {
            case "north", "-z" -> Direction.NORTH;
            case "south", "+z" -> Direction.SOUTH;
            case "west", "-x" -> Direction.WEST;
            case "east", "+x" -> Direction.EAST;
            default -> null;
        };
        if (d == null) {
            PlayerEntity p = TungstenModDataContainer.getPlayer();
            if (p == null) return false;
            float yaw = MathHelper.wrapDegrees(p.getYaw());
            if (yaw >= -45 && yaw < 45) d = Direction.SOUTH;
            else if (yaw >= 45 && yaw < 135) d = Direction.WEST;
            else if (yaw >= -135 && yaw < -45) d = Direction.EAST;
            else d = Direction.NORTH;
        }
        State s = st();
        synchronized (s) {
            s.dir = d;
            s.blocksRequested = Math.max(1, blocks);
            s.placed = 0;
            s.stuckTicks = 0;
            s.placedAtLastCheck = 0;
            s.aimingToPlace = false;
            s.aimTicks = 0;
            s.lastProgress = 0;
            s.startAlong = Double.NaN;
            s.active = true;
        }
        WindMouseRotation.get().setParams(4.5, 0.8, 9.0, 20.0, 0.5, 3.0);
        Debug.logMessage("Bridging " + d + " x" + s.blocksRequested);
        return true;
    }

    public static boolean startTo(int tx, int ty, int tz) {
        PlayerEntity p = TungstenModDataContainer.getPlayer();
        if (p == null) return false;
        double dx = tx + 0.5 - p.getX(), dz = tz + 0.5 - p.getZ();
        if (Math.abs(dx) >= Math.abs(dz)) {
            return start(dx >= 0 ? "east" : "west", (int) Math.ceil(Math.abs(dx)));
        }
        return start(dz >= 0 ? "south" : "north", (int) Math.ceil(Math.abs(dz)));
    }

    public static boolean isActive() {
        return st().active;
    }

    public static int getPlaced() {
        return st().placed;
    }

    public static void stop() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.bridgeState() : FALLBACK;
        boolean wasActive = s.active;
        s.active = false;
        if (ctx != null && wasActive) {
            BotInputController ic = ctx.input();
            ic.setSneak(false);
            ic.setBack(false);
            ic.setForward(false);
            ic.setSprint(false);
        }
        WindMouseRotation rot = WindMouseRotation.get();
        rot.setParams(6.5, 0.30, 9.0, 20.0, 0.5, 4.0);
        rot.clearTarget();
        TungstenModRenderContainer.TEST.clear();
    }

    public static void tick(PlayerEntity player) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.bridgeState() : FALLBACK;
        if (!s.active || player == null || ctx == null) return;
        World world = player.getWorld();
        BotInputController ic = ctx.input();

        if (TungstenConfig.get().verboseDebugLogging) {
            Debug.logMessage(String.format(
                    "BRIDGETRACE pos=(%.2f,%.2f,%.2f) vel=%.3f ground=%b sneakPose=%b placed=%d",
                    player.getX(), player.getY(), player.getZ(),
                    player.getVelocity().y, player.isOnGround(), player.isInSneakingPose(), s.placed));
        }
        if (player.getVelocity().y < -0.5) {
            Debug.logMessage("Bridge aborted (falling) after " + s.placed
                    + String.format(" at (%.2f,%.2f,%.2f) vel=%.3f ground=%b sneak=%b",
                    player.getX(), player.getY(), player.getZ(),
                    player.getVelocity().y, player.isOnGround(), player.isInSneakingPose()));
            stop();
            return;
        }

        double along = s.dir.getAxis() == Direction.Axis.X ? player.getX() : player.getZ();
        if (Double.isNaN(s.startAlong)) s.startAlong = along;
        double advanced = s.dir.getDirection() == Direction.AxisDirection.POSITIVE
                ? along - s.startAlong : s.startAlong - along;
        if (advanced >= s.blocksRequested) {
            Debug.logMessage("Bridge done: " + (int) advanced + " blocks");
            stop();
            return;
        }
        s.placed = (int) Math.max(0, advanced);

        if (!BlockPlaceHelper.equipThrowaway(player)) {
            Debug.logMessage("Bridge: out of blocks — nothing placeable in the hotbar");
            stop();
            return;
        }

        BlockPos support = BlockPos.ofFloored(player.getX(), player.getY() - 0.1, player.getZ());
        for (int back = 0; back < 2 && isAir(world, support); back++) {
            support = support.offset(s.dir.getOpposite());
        }
        BlockPos targetCell = support.offset(s.dir);
        Vec3d eye = player.getEyePos();

        boolean floorAhead = !isAir(world, targetCell);
        boolean floorTwoAhead = !isAir(world, targetCell.offset(s.dir));
        boolean lipNear = !floorAhead || !floorTwoAhead;

        float frameYaw = s.dir.getAxis() == Direction.Axis.X
                ? (s.dir.getOffsetX() > 0 ? -90.0f : 90.0f)
                : (s.dir.getOffsetZ() > 0 ? 0.0f : 180.0f);
        Movement.setMotionFrame(frameYaw, player.getPitch());

        ic.setSneak(lipNear);
        ic.setForward(!lipNear);
        ic.setBack(lipNear);
        ic.setLeft(false);
        ic.setRight(false);
        ic.setJump(false);
        ic.setSprint(!lipNear);
        player.setSprinting(!lipNear);

        BlockPos toPlace = null;
        BlockPos against = null;
        if (isAir(world, targetCell)) {
            toPlace = targetCell;
            against = support;
        } else if (isAir(world, targetCell.offset(s.dir))) {
            toPlace = targetCell.offset(s.dir);
            against = targetCell;
        }

        if (TungstenConfig.get().renderPlacePlan) {
            TungstenModRenderContainer.PLACE_PLAN.clear();
            int remaining = Math.max(1, Math.min(48, s.blocksRequested - s.placed));
            BlockPos cell = targetCell;
            for (int i = 0; i < remaining; i++) {
                boolean current = i == 0;
                TungstenModRenderContainer.PLACE_PLAN.add(new Cuboid(
                        new Vec3d(cell.getX() + 0.1, cell.getY() + (current ? 0.1 : 0.4), cell.getZ() + 0.1),
                        new Vec3d(0.8, current ? 0.3 : 0.2, 0.8),
                        current ? new Color(60, 255, 120) : new Color(60, 200, 110)));
                cell = cell.offset(s.dir);
            }
        }

        s.aimingToPlace = false;
        if (toPlace != null && !PlaceRules.canPlace(world, toPlace)) {
            Debug.logMessage("Bridge stopped: protected area at " + toPlace.toShortString());
            stop();
            return;
        }

        if (toPlace != null) {
            Vec3d faceCenter = Vec3d.ofCenter(against).add(Vec3d.of(s.dir.getVector()).multiply(0.5));
            Vec3d dv = faceCenter.subtract(eye);
            float wantYaw = (float) Math.toDegrees(-Math.atan2(dv.x, dv.z));
            float wantPitch = (float) Math.toDegrees(-Math.atan2(dv.y, Math.sqrt(dv.x * dv.x + dv.z * dv.z)));
            if (lipNear) {
                Vec3d back = eye.subtract(Vec3d.ofCenter(toPlace));
                wantYaw = (float) Math.toDegrees(-Math.atan2(back.x, back.z));
            }
            WindMouseRotation.get().setTarget(wantYaw, wantPitch);
            if (lipNear) {
                Movement.setMotionFrame(wantYaw, player.getPitch());
            }
            s.aimingToPlace = true;
            BlockHitResult hit = RealPlacement.readyToPlace(player, world, toPlace);
            if (hit == null && TungstenConfig.get().verboseDebugLogging) {
                var live = RotationHelper.liveHit(player);
                String what = "null";
                if (live instanceof BlockHitResult lb && live.getType() == HitResult.Type.BLOCK) {
                    what = lb.getBlockPos().toShortString() + " side=" + lb.getSide()
                            + " -> fills " + lb.getBlockPos().offset(lb.getSide()).toShortString();
                } else if (live != null) {
                    what = String.valueOf(live.getType());
                }
                Debug.logMessage(String.format(
                        "BRIDGEAIM want=%s against=%s wantYaw=%.1f/%.1f wantPitch=%.1f/%.1f hit=%s",
                        toPlace.toShortString(), against.toShortString(),
                        wantYaw, player.getYaw(), wantPitch, player.getPitch(), what));
            }
            if (hit != null && BlockPlaceHelper.tryPlace(hit)) {
                ScaffoldRegistry.record(toPlace);
            }
        }

        double progress = s.dir.getAxis() == Direction.Axis.X ? player.getX() : player.getZ();
        if (s.placed != s.placedAtLastCheck) {
            s.aimTicks = 0;
        } else if (s.aimingToPlace && ++s.aimTicks > AIM_PATIENCE) {
            Debug.logMessage("Bridge gave up aiming after " + s.placed
                    + String.format(" — %d ticks at (%.2f,%.2f,%.2f), the face never came into view",
                    s.aimTicks, player.getX(), player.getY(), player.getZ()));
            stop();
            return;
        }
        boolean working = s.placed != s.placedAtLastCheck || s.aimingToPlace;
        s.placedAtLastCheck = s.placed;
        if (working) {
            s.stuckTicks = 0;
            s.lastProgress = progress;
        } else if (Math.abs(progress - s.lastProgress) < 0.02) {
            if (++s.stuckTicks > 60) {
                Debug.logMessage("Bridge stuck at " + s.placed);
                stop();
            }
        } else {
            s.stuckTicks = 0;
            s.lastProgress = progress;
        }
    }

    private static boolean isAir(WorldView w, BlockPos p) {
        return w.getBlockState(p).getCollisionShape(w, p).isEmpty();
    }
}
