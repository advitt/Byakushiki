package dev.byakushiki.api;

import dev.byakushiki.bot.CompanionMode;
import dev.byakushiki.tungsten.BotTungstenContext;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.Vec3d;

import static dev.byakushiki.bot.CompanionSteps.*;

/** Short-range formation steering. One instance per server-side hand contact. */
final class HandWalk {
    private final BotCompanion.Grip grip;
    private int side;
    private Vec3d previous,heading,lastStep=Vec3d.ZERO;
    private boolean approaching=true;
    private int tick,alignTicks=14,airUntil;
    private boolean settled;

    HandWalk(BotCompanion.Grip grip, int side) {
        this.grip=grip;
        this.side=side;
    }

    private static Vec3d right(float yaw) {
        double a=Math.toRadians(yaw);
        return new Vec3d(-Math.cos(a),0,-Math.sin(a));
    }

    boolean follow(BotTungstenContext ctx,PlayerEntity player) {
        var bot=ctx.player();
        var pos=player.getPos();
        var offset=flat(bot.getPos().subtract(pos));
        double gap=offset.length();
        if (!bot.canSee(player) || ctx.altoClefSettings().isInteractionPaused()
                || player.hasVehicle() || player.isTouchingWater() || player.isFallFlying()) return false;
        int ticks=bot.age-tick;
        var step=previous==null || ticks<1 || ticks>3 ? Vec3d.ZERO:flat(pos.subtract(previous)).multiply(1.0/ticks);
        previous=pos; tick=bot.age;
        boolean ground=grounded(bot);
        if (Math.abs(bot.getY()-pos.y)>1.65 || !ground && (bot.age>airUntil || bot.isTouchingWater()
                || bot.hasVehicle() || bot.isClimbing() || bot.isFallFlying() || !bot.isAlive())) return false;
        var sample=step.length()>.65?Vec3d.ZERO:step;
        step=pace(ticks==1?lastStep:Vec3d.ZERO,sample);
        lastStep=sample;
        boolean moving=step.length()>.025;
        var radial=gap>.01?offset.normalize():right(player.getYaw()).multiply(side);
        var direction=radial;
        if (moving) {
            approaching=false;
            alignTicks=0;
            var travel=step.normalize();
            heading=heading==null || heading.dotProduct(travel)<0?travel:heading.lerp(travel,.55).normalize();
            var normal=new Vec3d(-heading.z,0,heading.x);
            // Backpedalling reverses the travel frame. Stay on the same physical side.
            if (normal.dotProduct(radial)*side<-.42) side=-side;
            direction=arc(radial,normal.multiply(side));
        } else if (approaching) {
            // Leave room for the first step even when starting face to face.
            var lateral=right(player.getYaw()).multiply(side);
            var beside=lateral.subtract(Vec3d.fromPolar(0,player.getYaw()).multiply(.30)).normalize();
            if (radial.dotProduct(beside)<.995) direction=arc(radial,beside);
            else approaching=false;
        }
        double height=Math.abs(pos.y-bot.getY());
        var target=direction.multiply(moving?.86-.10*Math.min(1,height):Math.clamp(gap,.82,.95));
        // Remote entities interpolate several ticks behind the local camera.
        var error=target.add(step.multiply(2.2)).subtract(offset);
        var motion=drive(error,step,flat(bot.getVelocity()));
        // Keep steering through takeoff and landing. Ground friction does not apply in air.
        if (!ground) {
            var flight=step.add(error.multiply(.26)).subtract(flat(bot.getVelocity()));
            if (flight.lengthSquared()<.0004) ctx.rest(CompanionMode.WAIT,player);
            else ctx.stepTowards(bot.getPos().add(flight),.85f,moving?heading:radial.negate());
            return true;
        }
        settled=!moving && error.length()<(settled?.08:.035);
        if (!settled && motion.length()>.012) {
            var look=moving?heading:alignTicks>0?Vec3d.fromPolar(0,player.getYaw()):radial.negate();
            // Try a short step along the leader's path when the outer lane is blocked.
            for (var candidate:new Vec3d[]{motion,step,radial.multiply(.88-gap)}) {
                if (candidate.length()<.012) continue;
                // A normal jump needs three ticks to clear the front face of a block.
                double ahead=moving?Math.clamp(step.length()*4,.4,.92):.35;
                var goal=bot.getPos().add(candidate.normalize().multiply(ahead));
                var route=terrain(bot,goal);
                if (route==Route.BLOCKED) continue;
                if (route==Route.JUMP) {
                    // Vanilla sprint jump adds a kick in the gaze direction, not the walking direction.
                    bot.setSprinting(false);
                    bot.jump();
                    grip.jumped();
                }
                airUntil=bot.age+14;
                ctx.stepTowards(goal,(float)Math.clamp(candidate.length()/.216,.14,1.28),look);
                return true;
            }
            if (gap>1.55) return false;
        }
        // Finish turning into the walking direction before looking back at the leader.
        if (settled && alignTicks>0) {
            alignTicks--;
            ctx.holdFollowPosition();
            var input=ctx.input();
            input.setLook(net.minecraft.util.math.MathHelper.stepUnwrappedAngleTowards(input.getYaw(),player.getYaw(),13f),4f);
            return true;
        }
        // SIDE allows the base attention controller to yield a full block at close range.
        ctx.rest(CompanionMode.WAIT,player);
        return true;
    }

    enum Route { WALK, JUMP, BLOCKED }

    static Route transition(double rise,double stepHeight) {
        if (rise < -1.001 || rise > 1.001) return Route.BLOCKED;
        return rise>stepHeight+.001?Route.JUMP:Route.WALK;
    }

    // Sample collision boxes under the whole footprint, including individual stair treads.
    // A plant's outline is irrelevant. Empty collision shapes never become a step.
    private static Route terrain(PlayerEntity bot,Vec3d goal) {
        var world=bot.getWorld();
        var body=bot.getBoundingBox();
        var delta=goal.subtract(bot.getPos());
        double y=body.minY;
        boolean jump=false;
        for (int i=1;i<=4;i++) {
            var box=body.offset(delta.multiply(i/4.0));
            if (!world.getWorldBorder().contains(box)) return Route.BLOCKED;
            var probe=new Box(box.minX,body.minY-1.001,box.minZ,box.maxX,body.minY+1.001,box.maxZ);
            double top=Double.NEGATIVE_INFINITY;
            for (var shape:world.getBlockCollisions(bot,probe)) {
                for (var part:shape.getBoundingBoxes())
                    if (part.intersects(probe)) top=Math.max(top,part.maxY);
            }
            var action=transition(top-y,bot.getStepHeight());
            if (action==Route.BLOCKED || top>body.minY+1.001) return Route.BLOCKED;
            jump|=action==Route.JUMP;
            var landing=box.offset(0,top-body.minY,0);
            if (!world.isSpaceEmpty(bot,landing)) return Route.BLOCKED;
            // Non-solid hazards still matter, including the supporting surface.
            for (var cell:BlockPos.iterate(BlockPos.ofFloored(landing.minX,top-.001,landing.minZ),
                    BlockPos.ofFloored(landing.maxX,landing.maxY,landing.maxZ))) {
                var state=world.getBlockState(cell);
                if (!state.getFluidState().isEmpty() || state.isIn(BlockTags.FIRE)
                        || state.isOf(Blocks.MAGMA_BLOCK) || state.isOf(Blocks.CAMPFIRE)
                        || state.isOf(Blocks.SOUL_CAMPFIRE) || state.isOf(Blocks.CACTUS)
                        || state.isOf(Blocks.WITHER_ROSE) || state.isOf(Blocks.SWEET_BERRY_BUSH)
                        || state.isOf(Blocks.POWDER_SNOW) || state.isOf(Blocks.COBWEB)) return Route.BLOCKED;
            }
            y=top;
        }
        if (!jump) return Route.WALK;
        var peak=body.offset(0,1.26,0).stretch(delta);
        return world.isSpaceEmpty(bot,body.stretch(0,1.26,0)) && world.isSpaceEmpty(bot,peak)
                ?Route.JUMP:Route.BLOCKED;
    }

    static Vec3d pace(Vec3d previous,Vec3d sample) {
        // Movement packets can arrive in pairs. Coast for one missing tick only.
        if (sample.length()<.01) return previous.length()>.33?previous.multiply(.5):previous;
        if (sample.length()>.33) return sample.multiply(.5);
        return sample;
    }

    static Vec3d arc(Vec3d radial,Vec3d desired) {
        double angle=Math.atan2(radial.crossProduct(desired).y,radial.dotProduct(desired));
        return radial.rotateY((float)Math.clamp(angle,-.68,.68));
    }

    static Vec3d drive(Vec3d error,Vec3d step,Vec3d velocity) {
        // Match the leader's speed, damping the residual ground velocity after friction.
        return step.add(error.multiply(.39)).subtract(velocity.subtract(step.multiply(.546)).multiply(.68));
    }
}
