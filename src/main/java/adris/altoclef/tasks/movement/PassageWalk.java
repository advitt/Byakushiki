package adris.altoclef.tasks.movement;

import adris.altoclef.AltoClef;
import dev.byakushiki.bot.BotPassage;
import kaptainwutax.tungsten.path.movements.Input;
import kaptainwutax.tungsten.path.movements.Movement;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Walk through a clear doorway even when the grid planner rejects its thin side panel. */
final class PassageWalk {
    private final dev.byakushiki.bot.Doorway doorway = new dev.byakushiki.bot.Doorway();

    boolean doorway(AltoClef mod, Vec3d goal, boolean following) {
        if (!(mod.getPlayer() instanceof dev.byakushiki.bot.BotPlayerEntity bot)) return false;
        if (!doorway.tick(bot,goal,following)) return false;
        stopWalking(mod);
        return true;
    }

    private boolean walking;
    private int ticks;

    boolean tick(AltoClef mod, Vec3d goal) {
        var player = mod.getPlayer();
        var delta = goal.subtract(player.getPos());
        double distance = delta.horizontalLength();
        if (mod.getExtraBaritoneSettings().isInteractionPaused()) return stop(mod);
        if (delta.y < -1 && BotPassage.descend(player, BlockPos.ofFloored(goal))) {
            stop(mod);
            mod.getContext().stopNavigation();
            return true;
        }
        if (ticks >= 60 || distance < 0.3 || Math.abs(delta.y) > 0.1 || !player.isOnGround()) return stop(mod);
        boolean opened = BotPassage.openAhead(player, goal);
        var world = mod.getWorld();
        var step = delta.multiply(1 / distance);
        boolean passage = false;
        // Check the entire swept body and the floor along the next stretch.
        // A second gate may still be closed during the four-tick use cooldown.
        // Check a few steps at a time instead of rejecting the whole corridor.
        double length = Math.min(1.25, distance);
        if (!world.isSpaceEmpty(player, player.getBoundingBox().stretch(step.multiply(length)))) return stop(mod);
        for (int i = 0; i <= Math.ceil(length * 4); i++) {
            var feet = BlockPos.ofFloored(player.getPos().add(step.multiply(Math.min(length, i * 0.25))));
            var floor = feet.down();
            var support = world.getBlockState(floor);
            if (!support.isSolidBlock(world, floor) || support.isOf(Blocks.MAGMA_BLOCK)) return stop(mod);
            for (var pos : new BlockPos[]{feet, feet.up()}) {
                var state = world.getBlockState(pos);
                if (state.isAir()) continue;
                if (!BotPassage.isOpen(state)) return stop(mod);
                passage = true;
            }
        }
        if (!opened && !passage && (!walking || distance > 6)) return stop(mod);
        var ctx = mod.getContext();
        if (ctx.isNavigating()) ctx.stopNavigation();
        float yaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        ctx.rotation().setTarget(yaw, 0);
        Movement.setMotionFrame(yaw, 0);
        mod.getInputControls().hold(Input.MOVE_FORWARD);
        walking = true;
        ticks++;
        return true;
    }

    boolean stop(AltoClef mod) {
        doorway.reset();
        return stopWalking(mod);
    }

    private boolean stopWalking(AltoClef mod) {
        ticks = 0;
        if (walking) {
            mod.getInputControls().release(Input.MOVE_FORWARD);
            mod.getContext().rotation().clearTarget();
            walking = false;
        }
        return false;
    }
}
