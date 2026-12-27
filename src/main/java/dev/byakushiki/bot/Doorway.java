package dev.byakushiki.bot;

import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import static dev.byakushiki.bot.CompanionSteps.*;

/** Short, level approach, alignment and exit. Kept per task so a turn of the leader
 * cannot drag the follower sideways into the jamb midway through the opening. */
public final class Doorway {
    private record Lane(BlockPos pos, BlockState block, Vec3d center, Vec3d axis, Vec3d near, Vec3d far) {}
    private Lane lane;
    private int searchAfter, deadline;
    private boolean crossing;

    public void reset() {
        lane = null;
        crossing = false;
    }

    public boolean tick(BotPlayerEntity bot, Vec3d goal, boolean following) {
        var ctx = bot.getTungstenContext();
        if (!grounded(bot) || bot.isSneaking() || bot.isUsingItem() || bot.getInputController().isMining()
                || ctx.altoClefSettings().isInteractionPaused() || Math.abs(goal.y - bot.getY()) > 1.25) {
            reset();
            return false;
        }
        if (lane == null) {
            if (bot.age < searchAfter || bot.squaredDistanceTo(goal) > 144) return false;
            searchAfter = bot.age + 6;
            if (clear(bot, goal)) return false;
            lane = find(bot, goal);
            if (lane == null) return false;
            deadline = bot.age + 85;
        }
        var state = bot.getWorld().getBlockState(lane.pos);
        var delta = bot.getPos().subtract(lane.center);
        double along = delta.dotProduct(lane.axis);
        if (bot.age >= deadline || state.getBlock() != lane.block.getBlock()
                || goal.subtract(lane.center).dotProduct(lane.axis) < 0.1 || along >= 1.19) {
            reset();
            return false;
        }

        // Wait short of the frame until lateral drift has settled. A door leaf
        // leaves just over 0.1 blocks on either side of a centered player.
        double lateral = flat(delta).subtract(lane.axis.multiply(along)).length();
        if (!crossing && (along > -0.78 || bot.squaredDistanceTo(lane.near) < 0.025 && lateral < 0.075)) {
            crossing = true;
        }
        if (!crossing) {
            if (!clear(bot, lane.near)) {
                reset();
                return false;
            }
            step(bot, lane.near);
            return true;
        }
        if (!BotPassage.isOpen(state)) {
            if (!BotPassage.openAt(bot, lane.pos, lane.axis)) {
                ctx.holdFollowPosition();
                return true;
            }
        }
        // Brake before a player waiting just outside the opening. Leave a small
        // gap even after the last few ticks of momentum on a normal floor.
        var exit = lane.far;
        if (following) {
            var leader = flat(goal.subtract(lane.center));
            double ahead = leader.dotProduct(lane.axis);
            double side = leader.subtract(lane.axis.multiply(ahead)).length();
            if (side < 0.74) {
                double limit = ahead - Math.sqrt(0.74 * 0.74 - side * side);
                if (along >= limit) {
                    ctx.holdFollowPosition();
                    return true;
                }
                if (limit < 1.32) exit = lane.center.add(lane.axis.multiply(limit));
            }
        }
        // Real collisions still apply, including changes made after choosing a lane.
        if (!path(bot, bot.getPos(), exit)) {
            if (along < -0.79) crossing = false;
            else reset();
            return false;
        }
        step(bot, exit);
        return true;
    }

    private static void step(BotPlayerEntity bot, Vec3d point) {
        float speed = (float) Math.clamp(bot.getPos().distanceTo(point) * 1.25, 0.18, 0.9);
        bot.getTungstenContext().stepTowards(point,speed,null);
    }

    private static Lane find(BotPlayerEntity bot, Vec3d goal) {
        var world = bot.getServerWorld();
        var origin = bot.getBlockPos();
        double best = bot.getPos().distanceTo(goal) + 5;
        Lane chosen = null;
        for (var pos : BlockPos.iterate(origin.add(-5,0,-5),origin.add(5,0,5))) {
            var state = world.getBlockState(pos);
            if (!(state.getBlock() instanceof DoorBlock || state.getBlock() instanceof FenceGateBlock)) continue;
            var center = Vec3d.ofBottomCenter(pos);
            var axis = Vec3d.of(state.get(Properties.HORIZONTAL_FACING).getVector());
            double ahead = goal.subtract(center).dotProduct(axis);
            if (Math.abs(ahead) < 0.8) continue;
            if (ahead < 0) axis = axis.negate();
            double along = bot.getPos().subtract(center).dotProduct(axis);
            if (along > 0.42) continue;
            if (!BotPassage.isOpen(state) && !BotPassage.canOpenThrough(world, pos, (int)axis.x, (int)axis.z)) continue;

            // Aim halfway between the open panel and the opposite jamb, for either hinge.
            if (state.getBlock() instanceof DoorBlock) {
                var panel = state.with(Properties.OPEN, true).getCollisionShape(world,pos);
                if (panel.isEmpty()) continue;
                Vec3d edge = panel.getBoundingBox().getCenter().subtract(0.5,0.5,0.5);
                center = center.subtract(flat(edge).normalize().multiply(3.0/32));
            }
            Vec3d near = center.subtract(axis.multiply(1.06));
            Vec3d far = center.add(axis.multiply(1.32));
            double cost = bot.getPos().distanceTo(near) + 2.38 + far.distanceTo(goal);
            if (cost >= best || !safeFloor(bot,pos) || !path(bot, center.add(axis),far)) continue;
            if (along <= -0.78 && !clear(bot, near)) continue;
            if (along > -0.78 && flat(bot.getPos().subtract(center)).subtract(axis.multiply(along)).length() > 0.14) continue;
            // Do not open a side room when the wall continues between its exit and the goal.
            if (far.squaredDistanceTo(goal) < 36 && !path(bot,far,new Vec3d(goal.x,far.y,goal.z))) continue;
            best = cost;
            chosen = new Lane(pos.toImmutable(),state,center,axis,near,far);
        }
        return chosen;
    }

    private static boolean safeFloor(BotPlayerEntity bot, BlockPos feet) {
        var world = bot.getWorld();
        var floor = feet.down();
        var support = world.getBlockState(floor);
        return support.isSideSolidFullSquare(world,floor,Direction.UP)
                && !support.isOf(net.minecraft.block.Blocks.MAGMA_BLOCK);
    }

    private static boolean path(BotPlayerEntity bot, Vec3d from, Vec3d to) {
        var world = bot.getWorld();
        int n = Math.max(1,(int)Math.ceil(from.distanceTo(to)*5));
        for (int i=0;i<=n;i++) {
            Vec3d point = from.lerp(to,i/(double)n);
            var box = bot.getBoundingBox().offset(point.subtract(bot.getPos()));
            if (!world.getWorldBorder().contains(box) || !world.isSpaceEmpty(bot,box)
                    || !safeFloor(bot,BlockPos.ofFloored(point))) return false;
        }
        return true;
    }
}
