package dev.byakushiki.bot;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.hit.HitResult;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.WorldView;
import net.minecraft.server.world.ServerWorld;

/** Plan a hand-openable passage without changing the world. Interact only on the server tick. */
public final class BotPassage {
    private BotPassage() {}

    public static boolean isOpen(BlockState state) {
        return (state.getBlock() instanceof DoorBlock || state.getBlock() instanceof FenceGateBlock
                || state.getBlock() instanceof TrapdoorBlock) && state.get(Properties.OPEN);
    }

    private static boolean closed(BlockState state) {
        return (state.getBlock() instanceof DoorBlock && DoorBlock.canOpenByHand(state)
                || state.getBlock() instanceof FenceGateBlock
                || state.getBlock() instanceof TrapdoorBlock && !state.isOf(Blocks.IRON_TRAPDOOR))
                && !state.get(Properties.OPEN);
    }

    public static boolean canOpenThrough(WorldView world, BlockPos feet, int dx, int dz) {
        if (Math.abs(dx) + Math.abs(dz) != 1) return false;
        var lower = world.getBlockState(feet);
        var upper = world.getBlockState(feet.up());
        if (!closed(lower) && !closed(upper)) return false;
        var floor = feet.down();
        if (!world.getBlockState(floor).isSolidBlock(world, floor)
                || world.getBlockState(floor).isOf(Blocks.MAGMA_BLOCK)) return false;
        var axis = dx != 0 ? Direction.Axis.X : Direction.Axis.Z;
        return clear(lower, axis) && clear(upper, axis);
    }

    private static boolean clear(BlockState state, Direction.Axis axis) {
        if (!closed(state)) return state.isAir();
        boolean across = state.get(Properties.HORIZONTAL_FACING).getAxis() == axis;
        // A raised trapdoor occupies the edge on its facing axis. Doors rotate 90 degrees.
        return state.getBlock() instanceof TrapdoorBlock ? !across : across;
    }

    public static boolean openAhead(PlayerEntity player, Vec3d destination) {
        if (!(player instanceof BotPlayerEntity bot) || bot.isSneaking() || bot.isUsingItem()) return false;
        var delta = destination.subtract(bot.getPos());
        double distance = delta.horizontalLength();
        if (distance < 0.1) return false;
        var world = bot.getServerWorld();
        var origin = bot.getBlockPos();
        var step = new Vec3d(delta.x / distance, 0, delta.z / distance);
        BlockPos last = origin;
        for (double d = 0.25; d <= Math.min(distance + 0.24, 3.25); d += 0.25) {
            var feet = BlockPos.ofFloored(bot.getPos().add(step.multiply(Math.min(distance, d))));
            if (feet.equals(last)) continue;
            int dx = feet.getX() - last.getX(), dz = feet.getZ() - last.getZ();
            last = feet;
            if (!canOpenThrough(world, feet, dx, dz)) {
                var center = Vec3d.ofBottomCenter(feet);
                if (!world.isSpaceEmpty(bot, bot.getBoundingBox().offset(center.subtract(bot.getPos())))) break;
                continue;
            }
            return openAt(bot, feet, step);
        }
        return false;
    }

    static boolean openAt(BotPlayerEntity bot, BlockPos feet, Vec3d step) {
        var world = bot.getServerWorld();
        var pos = closed(world.getBlockState(feet.up())) ? feet.up() : feet;
        if (!closed(world.getBlockState(pos)) || !interact(bot, pos) || !isOpen(world.getBlockState(pos))) return false;
        if (bot.getTungstenContext().getAltoClefTask() instanceof adris.altoclef.tasks.movement.FollowPlayerTask follow)
            follow.opened().remember(bot, pos, step);
        return true;
    }

    /** Owned by one follow task. Never close an already open or powered door. */
    public static final class Opened {
        private record Entry(ServerWorld world, BlockPos pos, BlockState state, Vec3d direction, int expiry) {}
        private final java.util.List<Entry> pending = new java.util.ArrayList<>();

        public void clear() { pending.clear(); }

        private void remember(BotPlayerEntity bot, BlockPos pos, Vec3d step) {
            var world = bot.getServerWorld();
            var state = world.getBlockState(pos);
            if (!isOpen(state) || state.getBlock() instanceof TrapdoorBlock) return;
            if (state.getBlock() instanceof DoorBlock
                    && state.get(Properties.DOUBLE_BLOCK_HALF) == net.minecraft.block.enums.DoubleBlockHalf.UPPER)
                pos = pos.down();
            pending.add(new Entry(world, pos, world.getBlockState(pos), step, bot.age + 100));
        }

        public void tick(BotPlayerEntity bot) {
            if (pending.isEmpty() || bot.isUsingItem() || bot.isSneaking() || bot.getInputController().isMining()) return;
            var world = bot.getServerWorld();
            for (var it = pending.iterator(); it.hasNext();) {
                var e = it.next();
                var pos = e.pos;
                if (e.world != world || bot.age > e.expiry || !bot.canInteractWithBlockAt(pos, 0)
                        || world.getBlockState(pos) != e.state || e.state.get(Properties.POWERED)) {
                    it.remove();
                    continue;
                }
                if (bot.getPos().subtract(Vec3d.ofCenter(pos)).dotProduct(e.direction) < 1.05) continue;
                var opening = new net.minecraft.util.math.Box(pos).stretch(0, 1, 0).expand(0.35, 0, 0.35);
                if (!world.getOtherEntities(null, opening, entity ->
                        entity instanceof net.minecraft.entity.LivingEntity && !entity.isSpectator()).isEmpty()) continue;
                var aim = e.state.getBlock() instanceof DoorBlock ? pos.up() : pos;
                if (interact(bot, aim)) it.remove();
                return;
            }
        }
    }

    /** Only open a floor hatch directly over the requested landing, with a short clear drop. */
    public static boolean descend(PlayerEntity player, BlockPos landing) {
        if (!(player instanceof BotPlayerEntity bot) || !bot.isOnGround() || bot.isSneaking()
                || bot.isUsingItem() || !bot.getBlockPos().down(2).equals(landing)) return false;
        var world = bot.getServerWorld();
        var hatch = landing.up();
        var state = world.getBlockState(hatch);
        if (!(state.getBlock() instanceof TrapdoorBlock) || !closed(state)
                || !world.isAir(landing) || !state.getFluidState().isEmpty()) return false;
        var floor = landing.down();
        var support = world.getBlockState(floor);
        if (!support.isSideSolidFullSquare(world, floor, Direction.UP) || support.isOf(Blocks.MAGMA_BLOCK)) return false;
        var body = bot.getBoundingBox().offset(0, landing.getY() - bot.getY(), 0);
        var open = state.with(Properties.OPEN, true).getCollisionShape(world, hatch);
        if (open.getBoundingBoxes().stream().anyMatch(box -> box.offset(hatch).intersects(body))) return false;
        return interact(bot, hatch);
    }

    private static boolean interact(BotPlayerEntity bot, BlockPos pos) {
        var world = bot.getServerWorld();
        if (!bot.canInteractWithBlockAt(pos, 0) || !world.canPlayerModifyAt(bot, pos)) return false;
        var shape = world.getBlockState(pos).getOutlineShape(world, pos);
        if (shape.isEmpty()) return false;
        var aim = shape.getBoundingBox().offset(pos).getCenter();
        var hit = world.raycast(new RaycastContext(bot.getEyePos(), aim,
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, bot));
        if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(pos)) return false;
        return bot.getInputController().tryInteractBlock(hit);
    }
}
