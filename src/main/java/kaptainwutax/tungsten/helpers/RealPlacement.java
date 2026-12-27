package kaptainwutax.tungsten.helpers;

import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.path.movements.MovementHelperB;
import kaptainwutax.tungsten.path.movements.RotationHelper;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

public final class RealPlacement {
    private RealPlacement() {}

    public static boolean obstructsPillarRay(WorldView world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || !state.getCollisionShape(world, pos).isEmpty()) return false;
        double min = 0.5 - PlayerFit.WIDTH / 2;
        double max = 0.5 + PlayerFit.WIDTH / 2;
        for (var box : state.getOutlineShape(world, pos).getBoundingBoxes()) {
            if (box.maxX > min && box.minX < max && box.maxZ > min && box.minZ < max) return true;
        }
        return false;
    }

    public static BlockHitResult readyToPlace(PlayerEntity player, World world, BlockPos target) {
        HitResult ct = player == null ? null : RotationHelper.liveHit(player);
        if (ct == null || ct.getType() != HitResult.Type.BLOCK || !(ct instanceof BlockHitResult hit)) {
            return null;
        }
        BlockPos hitPos = hit.getBlockPos();
        if (hitPos.offset(hit.getSide()).equals(target) && world != null && canPlaceAgainst(world, hitPos)) {
            return hit;
        }
        if (hitPos.equals(target) && world != null && world.getBlockState(hitPos).isReplaceable()) {
            return hit;
        }
        return null;
    }

    public static BlockHitResult readyToPlace(BlockPos target) {
        return readyToPlace(TungstenModDataContainer.getPlayer(), TungstenModDataContainer.getWorld(), target);
    }

    public static boolean canPlaceAgainst(WorldView world, BlockPos pos) {
        return MovementHelperB.canPlaceAgainst(world, pos.getX(), pos.getY(), pos.getZ(), world.getBlockState(pos));
    }
}
