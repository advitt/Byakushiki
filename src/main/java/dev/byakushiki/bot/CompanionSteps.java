package dev.byakushiki.bot;

import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Short, level walks only. Never break, place or jump for a social movement. */
public final class CompanionSteps {
    private CompanionSteps() {}

    public static boolean grounded(PlayerEntity bot) {
        return bot.isOnGround() && !bot.isTouchingWater() && !bot.isClimbing()
                && !bot.hasVehicle() && !bot.isSleeping() && !bot.isFallFlying() && bot.isAlive();
    }

    public static Vec3d flat(Vec3d v) {
        return new Vec3d(v.x, 0, v.z);
    }

    public static float yaw(Vec3d delta) {
        return (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
    }

    public static boolean clear(PlayerEntity bot, Vec3d destination) {
        var world = bot.getWorld();
        Vec3d delta = destination.subtract(bot.getPos());
        double length = delta.horizontalLength();
        if (length > 8 || Math.abs(delta.y) > 0.05 || !grounded(bot)) return false;
        int n = Math.max(1, (int) Math.ceil(length * 4));
        for (int i = 1; i <= n; i++) {
            Vec3d offset = delta.multiply(i / (double)n);
            var box = bot.getBoundingBox().offset(offset);
            if (!world.getWorldBorder().contains(box) || !world.isSpaceEmpty(bot, box)) return false;
            var feet = BlockPos.ofFloored(bot.getPos().add(offset));
            var floor = feet.down();
            var support = world.getBlockState(floor);
            if (!support.isSideSolidFullSquare(world, floor, Direction.UP)
                    || support.isOf(Blocks.MAGMA_BLOCK) || support.isOf(Blocks.CAMPFIRE)
                    || support.isOf(Blocks.SOUL_CAMPFIRE) || support.isOf(Blocks.CACTUS)
                    || !world.isAir(feet) || !world.isAir(feet.up())) return false;
        }
        return true;
    }

    /** Prefer a sideways step out of a player's path, then back up along a corridor. */
    public static Vec3d yieldPoint(PlayerEntity bot, PlayerEntity player) {
        Vec3d away = flat(bot.getPos().subtract(player.getPos()));
        Vec3d ahead = flat(player.getRotationVec(1)).normalize();
        if (ahead.lengthSquared() < 0.01) ahead = new Vec3d(0,0,1);
        Vec3d side = new Vec3d(ahead.z,0,-ahead.x);
        if (side.dotProduct(away) < 0) side = side.negate();
        for (var dir : new Vec3d[]{side, side.negate(), away.normalize(), ahead}) {
            if (dir.dotProduct(away) < -0.05 || dir.lengthSquared() < 0.5) continue;
            var goal = bot.getPos().add(dir.multiply(1.12));
            if (clear(bot, goal)) return goal;
        }
        return null;
    }
}
