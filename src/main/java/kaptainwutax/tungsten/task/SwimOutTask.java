package kaptainwutax.tungsten.task;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.Debug;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Direction;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.block.Blocks;
import kaptainwutax.tungsten.path.movements.Movement;

/**
 * Climb OUT of water onto a raised bank (per-bot state via BotTungstenContext).
 */
public class SwimOutTask {
    public static final class State {
        public boolean active = false;
        public BlockPos ledge = null;
        public BlockPos approach;
        public boolean highBank;
        public boolean pushedOff;
        public int stuckTicks = 0;
        public double bestDistSq = Double.MAX_VALUE;
    }

    /** Find a dry landing next to a reachable surface cell, including lateral exits. */
    public static boolean tryBank(PlayerEntity player, Vec3d goal) {
        var world = player.getWorld();
        var surface = player.getBlockPos();
        if (!world.getFluidState(surface).isIn(FluidTags.WATER)) surface = surface.down();
        if (!world.getFluidState(surface).isIn(FluidTags.WATER)) return false;
        for (int i = 0; i < 5 && world.getFluidState(surface.up()).isIn(FluidTags.WATER); i++)
            surface = surface.up();
        if (!world.isAir(surface.up())) return false;
        var origin = Vec3d.ofCenter(surface);
        double remaining = goal.subtract(origin).horizontalLength();
        BlockPos best = null, approach = null;
        double score = Double.MAX_VALUE;
        for (var cell : BlockPos.iterate(surface.add(-4, 0, -4), surface.add(4, 0, 4))) {
            if (!world.getFluidState(cell).isIn(FluidTags.WATER) || !world.isAir(cell.up())
                    || !world.isAir(cell.up(2))) continue;
            for (var dir : Direction.Type.HORIZONTAL) {
                var edge = cell.offset(dir);
                if (!world.getFluidState(edge).isEmpty()) continue;
                var feet = world.isAir(edge.up()) ? edge.up() : edge.up(2);
                var floor = feet.down();
                var block = world.getBlockState(floor);
                if (!block.isSideSolidFullSquare(world, floor, Direction.UP) || block.isOf(Blocks.MAGMA_BLOCK)
                        || !world.isAir(feet) || !world.isAir(feet.up())) continue;
                double left = goal.subtract(Vec3d.ofBottomCenter(feet)).horizontalLength();
                if (left > remaining + 0.5) continue;
                var line = Vec3d.ofCenter(cell).subtract(origin);
                double cost = line.horizontalLength() + left + Math.abs(goal.y - feet.getY())
                        + (feet.getY() == surface.getY() + 2 ? 1.5 : 0);
                if (cost >= score) continue;
                boolean clear = true;
                int steps = (int) Math.ceil(line.horizontalLength() * 3);
                for (int i = 1; i < steps; i++) {
                    var sample = BlockPos.ofFloored(origin.add(line.multiply((double) i / steps)));
                    if (!world.getFluidState(sample).isIn(FluidTags.WATER) || !world.isAir(sample.up())) {
                        clear = false;
                        break;
                    }
                }
                if (clear) {
                    best = feet;
                    approach = cell.toImmutable();
                    score = cost;
                }
            }
        }
        if (best == null) return false;
        var ctx = TungstenRuntime.current();
        ctx.stopNavigation();
        if (!startTo(best)) return false;
        ctx.swimOutState().approach = approach;
        ctx.swimOutState().highBank = best.getY() == surface.getY() + 2;
        return true;
    }

    public static boolean startTo(BlockPos target) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null || ctx.player() == null || target == null) return false;
        State st = ctx.swimOutState();
        st.ledge = target;
        st.approach = null;
        st.highBank = false;
        st.pushedOff = false;
        st.stuckTicks = 0;
        st.bestDistSq = Double.MAX_VALUE;
        st.active = true;
        Debug.logMessage("Swimming out onto a bank at y=" + target.getY());
        return true;
    }

    public static boolean isActive() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null && ctx.swimOutState().active;
    }

    public static void stop() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return;
        State st = ctx.swimOutState();
        st.active = false;
        ctx.input().setForward(false);
        ctx.input().setJump(false);
        ctx.input().setSprint(false);
        ctx.input().setSneak(false);
        WindMouseRotation.get().clearTarget();
    }

    public static void tick(PlayerEntity player) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return;
        State st = ctx.swimOutState();
        if (!st.active) return;
        if (st.ledge == null) {
            stop();
            return;
        }
        BotInputController input = ctx.input();

        double toEdge = Vec3d.ofCenter(st.ledge).subtract(player.getPos()).horizontalLength();
        if (player.isOnGround() && player.getY() >= st.ledge.getY() - 0.05 && !player.isTouchingWater()
                && toEdge <= 0.35) {
            Debug.logMessage("Swam out onto the bank at y=" + String.format("%.1f", player.getY()));
            stop();
            return;
        }
        if (!player.isTouchingWater() && player.isOnGround() && (toEdge > 1 || player.getY() < st.ledge.getY() - 0.05)) {
            stop();
            return;
        }

        if (st.approach != null && Vec3d.ofCenter(st.approach).subtract(player.getPos()).horizontalLength() < 0.55) {
            st.approach = null;
            st.bestDistSq = Double.MAX_VALUE;
        }
        Vec3d c = Vec3d.ofCenter(st.approach == null ? st.ledge : st.approach);
        Vec3d dv = c.subtract(player.getEyePos());
        float wantYaw = (float) Math.toDegrees(-Math.atan2(dv.x, dv.z));
        float wantPitch = player.isSubmergedInWater() ? -30 : 0;
        WindMouseRotation.get().setTargetFast(wantYaw, wantPitch);
        Movement.setMotionFrame(wantYaw, wantPitch);
        input.clearMovement();
        player.setSprinting(false);
        input.setForward(true);
        input.setJump(player.isTouchingWater());

        // One normal jump impulse at the lip of a one-block bank. Only from
        // the adjacent water cell, with headroom on both sides of the edge.
        if (st.highBank && !st.pushedOff && st.approach == null && toEdge < 1.0
                && player.horizontalCollision && player.getVelocity().y > 0
                && player.getY() >= st.ledge.getY() - 1.15 && player.getY() < st.ledge.getY()
                && player instanceof dev.byakushiki.bot.BotPlayerEntity bot) {
            var world = player.getWorld();
            var water = player.getBlockPos().withY(st.ledge.getY() - 2);
            if (world.getFluidState(water).isIn(FluidTags.WATER)
                    && world.isAir(water.up()) && world.isAir(water.up(2)) && world.isAir(water.up(3))
                    && world.isAir(st.ledge) && world.isAir(st.ledge.up()) && world.isAir(st.ledge.up(2))
                    && world.getBlockState(st.ledge.down()).isSideSolidFullSquare(world, st.ledge.down(), Direction.UP)) {
                bot.jump();
                st.pushedOff = true;
            }
        }

        double d = player.getPos().squaredDistanceTo(c);
        if (d < st.bestDistSq - 0.04) {
            st.bestDistSq = d;
            st.stuckTicks = 0;
        } else {
            st.stuckTicks++;
            if (st.stuckTicks > 60) {
                Debug.logWarning("SwimOutTask: no progress for 60 ticks — aborting swim-out");
                stop();
            }
        }
    }
}
