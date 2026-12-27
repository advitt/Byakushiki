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
import kaptainwutax.tungsten.path.movements.RotationHelper;
import kaptainwutax.tungsten.render.Color;
import kaptainwutax.tungsten.render.Cuboid;
import kaptainwutax.tungsten.util.ScaffoldRegistry;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

/**
 * Pillar up: reach a raised goal by placing blocks under yourself while jumping.
 * Adapted per-bot for Fabric 1.21.1 server fake players.
 */
public final class PillarTask {

    private static final int RUNG_TIMEOUT_TICKS = 100;
    private static final double CENTER_TOL = 0.2;
    private static final int CENTER_TICKS_MAX = 60;
    private static final long REFUSAL_MS = 60_000L;
    private static final int REFUSALS_BEFORE_ROUTE_AROUND = 2;

    public static final class State {
        public boolean active = false;
        public int targetY;
        public int climbGoalY;
        public int placed;
        public int sinceRung;
        public double lastY;
        public int centerTicks;
        public int dAir, dPlaceAt, dReadyNull, dTryFalse, dPlaced, dInsideCell, dJumpStolen, dSneakWait;
        public boolean jumpAsked;
        public double dApex = -1e9;
        public BlockPos dLastPlaceAt;
        public BlockPos refusedColumn;
        public int refusedStreak;
        public long refusedAtMs;
        public String structureBlock;
        public int targetX = Integer.MIN_VALUE;
        public int targetZ = Integer.MIN_VALUE;
        public boolean climbingLastTick = false;
    }

    private static final State FALLBACK = new State();

    public static volatile int pillarNoRung, pillarThinFeet;
    public static volatile int pillarCenterTimeout;
    public static volatile int pillarNoHeadroom;
    public static volatile int pillarColumnRefused;
    public static volatile int pillarVineTicks, pillarVineMet;

    private PillarTask() {}

    private static State st() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.pillarState() : FALLBACK;
    }

    private static void noteRefusal(State s, BlockPos column) {
        long now = System.currentTimeMillis();
        if (column == null) return;
        if (s.refusedColumn != null && s.refusedColumn.getX() == column.getX()
                && s.refusedColumn.getZ() == column.getZ() && now - s.refusedAtMs < REFUSAL_MS) {
            s.refusedStreak++;
        } else {
            s.refusedColumn = column;
            s.refusedStreak = 1;
        }
        s.refusedAtMs = now;
    }

    private static void clearRefusal(State s) {
        s.refusedColumn = null;
        s.refusedStreak = 0;
    }

    public static boolean refusedRecently(BlockPos column) {
        State s = st();
        if (column == null || s.refusedColumn == null) return false;
        if (s.refusedStreak < REFUSALS_BEFORE_ROUTE_AROUND) return false;
        if (System.currentTimeMillis() - s.refusedAtMs > REFUSAL_MS) return false;
        return s.refusedColumn.getX() == column.getX() && s.refusedColumn.getZ() == column.getZ();
    }

    public static boolean startTo(int ty) {
        return startTo(ty, null);
    }

    public static boolean startTo(int ty, String structureBlockName) {
        return startTo(ty, structureBlockName, Integer.MIN_VALUE, Integer.MIN_VALUE);
    }

    public static boolean startTo(int ty, String structureBlockName, int tx, int tz) {
        PlayerEntity p = TungstenModDataContainer.getPlayer();
        if (p == null) return false;
        State s = st();
        synchronized (s) {
            s.structureBlock = structureBlockName;
            s.targetX = tx;
            s.targetZ = tz;
            s.targetY = ty;
            s.climbGoalY = ty;
            s.placed = 0;
            s.sinceRung = 0;
            s.centerTicks = 0;
            s.dAir = s.dPlaceAt = s.dReadyNull = s.dTryFalse = s.dPlaced = s.dInsideCell = s.dJumpStolen = s.dSneakWait = 0;
            s.jumpAsked = false;
            s.dApex = -1e9;
            s.dLastPlaceAt = null;
            s.climbingLastTick = false;
            s.lastY = p.isOnGround() ? p.getY() : Double.NaN;
            s.active = true;
        }
        Debug.logMessage("Pillaring up to y=" + ty);
        return true;
    }

    public static void setClimbGoal(int y) {
        State s = st();
        if (y > s.climbGoalY) s.climbGoalY = y;
    }

    public static boolean isActive() {
        return st().active;
    }

    public static int getPlaced() {
        return st().placed;
    }

    public static void stop() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.pillarState() : FALLBACK;
        boolean wasActive = s.active;
        s.active = false;
        s.structureBlock = null;
        s.targetX = s.targetZ = Integer.MIN_VALUE;
        if (ctx != null && wasActive) {
            BotInputController ic = ctx.input();
            ic.setJump(false);
            ic.setForward(false);
            ic.setBack(false);
            ic.setLeft(false);
            ic.setRight(false);
            ic.setSprint(false);
            ic.setSneak(false);
        }
        WindMouseRotation.get().clearTarget();
        TungstenModRenderContainer.PLACE_PLAN.clear();
    }

    public static void tick(PlayerEntity player) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        State s = ctx != null ? ctx.pillarState() : FALLBACK;
        if (!s.active || player == null || ctx == null) return;
        World world = player.getWorld();
        BotInputController ic = ctx.input();

        if (s.jumpAsked && !ic.isJump()) s.dJumpStolen++;
        s.jumpAsked = false;

        {
            int fy = MathHelper.floor(player.getY());
            BlockPos col = supportedColumnUnder(player, world);
            if (col == null) col = BlockPos.ofFloored(player.getX(), fy, player.getZ());
            BlockPos over = new BlockPos(col.getX(), fy + 2, col.getZ());
            if (!isAir(world, over) && fy + 1 < s.targetY) {
                Debug.logMessage("Pillar stopped: no headroom, " + world.getBlockState(over).getBlock()
                        + " at " + over.toShortString());
                pillarNoHeadroom++;
                noteRefusal(s, col);
                stop();
                return;
            }
        }

        if (player.getY() >= s.targetY - 0.05 && player.isOnGround()) {
            Debug.logMessage("Pillar done at y=" + String.format("%.1f", player.getY()) + " (placed " + s.placed + ")");
            clearRefusal(s);
            stop();
            return;
        }

        if (player.isOnGround() && !player.isClimbing()) {
            int fy = MathHelper.floor(player.getY());
            BlockPos col = supportedColumnUnder(player, world);
            if (col == null) col = BlockPos.ofFloored(player.getX(), fy, player.getZ());
            var fst = world.getBlockState(col);
            if (!fst.isAir() && !fst.isReplaceable() && !isAir(world, col)) {
                Debug.logMessage("Pillar refused: the feet stand in " + fst.getBlock() + " at "
                        + col.toShortString() + " — a tower cannot start from inside it (clear it first)");
                pillarThinFeet++;
                noteRefusal(s, col);
                stop();
                return;
            }
        }

        boolean equipped = s.structureBlock != null
                ? BlockPlaceHelper.equipNamedBlock(player, s.structureBlock)
                : BlockPlaceHelper.equipThrowaway(player);
        if (!equipped) {
            Debug.logMessage("Pillar: out of blocks — nothing placeable in the hotbar (want "
                    + (s.structureBlock == null ? "scaffold" : s.structureBlock) + ")");
            stop();
            return;
        }

        if (TungstenConfig.get().renderPlacePlan && !FastNavigator.isActive()) {
            int cx = MathHelper.floor(player.getX());
            int cz = MathHelper.floor(player.getZ());
            int fy = MathHelper.floor(player.getY());
            int top = Math.min(Math.max(s.targetY, s.climbGoalY), fy + 30);
            TungstenModRenderContainer.PLACE_PLAN.clear();
            for (int y = fy - 1; y < top; y++) {
                TungstenModRenderContainer.PLACE_PLAN.add(
                        new Cuboid(
                                new Vec3d(cx + 0.1, y + 0.1, cz + 0.1),
                                new Vec3d(0.8, 0.8, 0.8),
                                new Color(60, 220, 120)));
            }
        }

        {
            BlockPos column = supportedColumnUnder(player, world);
            double ccx = column == null ? player.getX() : column.getX() + 0.5;
            double ccz = column == null ? player.getZ() : column.getZ() + 0.5;
            double ox = ccx - player.getX(), oz = ccz - player.getZ();
            if (column != null && player.isOnGround() && ox * ox + oz * oz > CENTER_TOL * CENTER_TOL
                    && s.centerTicks < CENTER_TICKS_MAX) {
                s.centerTicks++;
                float yaw = (float) Math.toDegrees(-Math.atan2(ox, oz));
                WindMouseRotation.get().setTarget(yaw, 15f);
                float err = Math.abs(MathHelper.wrapDegrees(yaw - player.getYaw()));
                ic.setForward(err < 25f);
                ic.setBack(false);
                ic.setLeft(false);
                ic.setRight(false);
                ic.setSneak(true);
                ic.setSprint(false);
                ic.setJump(false);
                s.lastY = player.getY();
                s.sinceRung = 0;
                return;
            }
            if (s.centerTicks >= CENTER_TICKS_MAX && s.centerTicks < CENTER_TICKS_MAX + 1) {
                s.centerTicks++;
                pillarCenterTimeout++;
            }
        }

        boolean climbing = player.isClimbing();
        if (climbing && !s.climbingLastTick) pillarVineMet++;
        if (climbing) pillarVineTicks++;
        s.climbingLastTick = climbing;

        boolean swimmingPillar = TungstenConfig.get().pillarUsesSwimInputInWater && player.isTouchingWater();
        ic.setForward(false);
        ic.setBack(false);
        ic.setLeft(false);
        ic.setRight(false);
        ic.setSprint(false);
        ic.setSneak(!swimmingPillar);
        WindMouseRotation.get().setTarget(player.getYaw(), 89f);

        boolean jump = player.isOnGround() || climbing || swimmingPillar;
        ic.setJump(jump);
        s.jumpAsked = jump;

        if (!player.isOnGround() && player.getVelocity().y > -0.15) {
            double px = player.getX(), pz = player.getZ();
            BlockPos placeAt = null, against = null;
            for (int dy = 0; dy <= 2; dy++) {
                BlockPos c = BlockPos.ofFloored(px, player.getY() - dy, pz);
                BlockPos b = c.down();
                if (isAir(world, c) && !isAir(world, b)) {
                    placeAt = c;
                    against = b;
                    break;
                }
            }
            if (placeAt != null && s.structureBlock != null && s.targetX != Integer.MIN_VALUE
                    && (placeAt.getX() != s.targetX || placeAt.getZ() != s.targetZ)) {
                placeAt = null;
                against = null;
            }
            s.dAir++;
            if (player.getY() > s.dApex) s.dApex = player.getY();
            if (placeAt != null && player.getY() < placeAt.getY() + 1.0
                    + TungstenConfig.get().placeClearance) {
                s.dInsideCell++;
                placeAt = null;
            }
            if (placeAt != null) {
                s.dPlaceAt++;
                if (!PlaceRules.canPlace(world, placeAt)) {
                    Debug.logMessage("Pillar stopped: protected/denied at " + placeAt.toShortString());
                    stop();
                    return;
                }
                Vec3d faceCenter = Vec3d.ofCenter(against).add(0, 0.5, 0);
                Vec3d dv = faceCenter.subtract(player.getEyePos());
                float wantYaw = (float) Math.toDegrees(-Math.atan2(dv.x, dv.z));
                float wantPitch = (float) Math.toDegrees(
                        -Math.atan2(dv.y, Math.sqrt(dv.x * dv.x + dv.z * dv.z)));
                WindMouseRotation.get().setTarget(wantYaw, wantPitch);
                BlockHitResult hit = RealPlacement.readyToPlace(player, world, placeAt);
                if (!player.isInSneakingPose()) {
                    s.dSneakWait++;
                } else if (hit == null) {
                    s.dReadyNull++;
                } else if (BlockPlaceHelper.tryPlace(hit)) {
                    ScaffoldRegistry.record(placeAt);
                    s.dPlaced++;
                } else {
                    s.dTryFalse++;
                }
                s.dLastPlaceAt = placeAt;
            }
        }

        boolean resting = player.isOnGround() || climbing;
        if (resting && Double.isNaN(s.lastY)) s.lastY = player.getY();
        if (resting && player.getY() - s.lastY > 0.5) {
            s.placed++;
            s.lastY = player.getY();
            s.sinceRung = 0;
        } else if (++s.sinceRung > RUNG_TIMEOUT_TICKS) {
            String hitS = "-";
            try {
                var lh = RotationHelper.liveHit(player);
                if (lh instanceof BlockHitResult bh) {
                    hitS = bh.getBlockPos().toShortString() + "/" + bh.getSide();
                } else if (lh != null) {
                    hitS = lh.getType().name();
                }
            } catch (Throwable ignored) {
            }
            Debug.logMessage(String.format(
                    "Pillar stuck at y=%.1f (no rung in %d ticks) air=%d insideCell=%d placeAt=%d readyNull=%d tryFalse=%d placed=%d"
                            + " pitch=%.0f onGround=%b hit=%s lastPlaceAt=%s hand=%s center=%d/%d at=(%.2f,%.2f)"
                            + " apex=%.2f jumpStolen=%d sneakWait=%d",
                    player.getY(), s.sinceRung, s.dAir, s.dInsideCell, s.dPlaceAt, s.dReadyNull, s.dTryFalse, s.dPlaced,
                    player.getPitch(), player.isOnGround(), hitS,
                    s.dLastPlaceAt == null ? "-" : s.dLastPlaceAt.toShortString(),
                    player.getMainHandStack().getItem().toString(),
                    s.centerTicks, CENTER_TICKS_MAX, player.getX(), player.getZ(), s.dApex,
                    s.dJumpStolen, s.dSneakWait));
            pillarNoRung++;
            if (s.dPlaced == 0) {
                noteRefusal(s, supportedColumnUnder(player, world));
            }
            stop();
        }
    }

    private static boolean isAir(WorldView w, BlockPos p) {
        return w.getBlockState(p).getCollisionShape(w, p).isEmpty();
    }

    private static BlockPos supportedColumnUnder(PlayerEntity player, WorldView world) {
        Box box = player.getBoundingBox();
        int fy = MathHelper.floor(player.getY());
        double[][] corners = {
                {player.getX(), player.getZ()},
                {box.minX + 0.01, box.minZ + 0.01}, {box.minX + 0.01, box.maxZ - 0.01},
                {box.maxX - 0.01, box.minZ + 0.01}, {box.maxX - 0.01, box.maxZ - 0.01},
        };
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (double[] c : corners) {
            BlockPos cell = BlockPos.ofFloored(c[0], fy, c[1]);
            if (isAir(world, cell.down())) continue;
            double dx = cell.getX() + 0.5 - player.getX(), dz = cell.getZ() + 0.5 - player.getZ();
            double d = dx * dx + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = cell;
            }
        }
        return best;
    }
}
