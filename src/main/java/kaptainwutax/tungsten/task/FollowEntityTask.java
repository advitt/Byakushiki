package kaptainwutax.tungsten.task;

import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

public final class FollowEntityTask {
    private FollowEntityTask() {}

    public static boolean hasLineOfSight(PlayerEntity player, Vec3d targetPos) {
        if (player == null || player.getWorld() == null) return false;
        Vec3d eye = player.getEyePos();
        HitResult hit = player.getWorld().raycast(new RaycastContext(
                eye,
                targetPos,
                RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE,
                player
        ));
        return hit.getType() == HitResult.Type.MISS;
    }
}
