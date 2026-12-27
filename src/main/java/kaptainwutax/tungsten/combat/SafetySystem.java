package kaptainwutax.tungsten.combat;

import kaptainwutax.tungsten.path.RouteHazards;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldView;

public final class SafetySystem {
    private SafetySystem() {}

    public static boolean isJumpLandingSafe(Vec3d pos, Vec3d vel, WorldView world) {
        double horizSpeed = Math.sqrt(vel.x * vel.x + vel.z * vel.z);
        if (horizSpeed < 0.01) return true;

        double nx = vel.x / horizSpeed;
        double nz = vel.z / horizSpeed;
        int y = MathHelper.floor(pos.y);
        BlockPos.Mutable scratch = new BlockPos.Mutable();

        for (int dist = 1; dist <= 4; dist++) {
            int x = MathHelper.floor(pos.x + nx * dist);
            int z = MathHelper.floor(pos.z + nz * dist);
            int fall = VoidDetector.fallHeight(new Vec3d(x + 0.5, y, z + 0.5), world);
            if (fall >= 4) return false;
            if (RouteHazards.lethalColumn(world, x, y, z, scratch)) return false;
        }
        return true;
    }

    public static boolean hasHolesOnPath(Vec3d from, BlockPos to, WorldView world) {
        double dx = to.getX() + 0.5 - from.x;
        double dz = to.getZ() + 0.5 - from.z;
        double dist = Math.sqrt(dx * dx + dz * dz);
        int steps = (int) Math.ceil(dist * 2);
        if (steps <= 0) return false;

        int fromY = MathHelper.floor(from.y);
        for (int s = 1; s < steps; s++) {
            double t = (double) s / steps;
            int x = MathHelper.floor(from.x + dx * t);
            int z = MathHelper.floor(from.z + dz * t);
            BlockPos at = new BlockPos(x, fromY, z);
            BlockPos below = new BlockPos(x, fromY - 1, z);
            if (world.getBlockState(at).isIn(BlockTags.CLIMBABLE)
                    || world.getBlockState(below).isIn(BlockTags.CLIMBABLE)) {
                continue;
            }
            if (world.getBlockState(below).getCollisionShape(world, below).isEmpty()) {
                int fall = VoidDetector.fallHeight(new Vec3d(x + 0.5, fromY, z + 0.5), world);
                if (fall >= 3) return true;
            }
        }
        return false;
    }
}
