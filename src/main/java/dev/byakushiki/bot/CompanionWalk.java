package dev.byakushiki.bot;

import dev.byakushiki.tungsten.BotTungstenContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.Vec3d;

import static dev.byakushiki.bot.CompanionSteps.*;

/** Nearby formation steering. The ordinary route planner owns longer trips and obstacles. */
public final class CompanionWalk {
    private final CompanionMode mode;
    private final double radius;
    private Vec3d anchor, destination, lastPlayer, heading;
    private int side, nextWalk, deadline, lastTick;
    private double pace;
    private boolean settled;

    public CompanionWalk(CompanionMode mode, double radius) {
        this.mode = mode;
        this.radius = radius;
    }

    public void local(BotTungstenContext ctx) {
        var bot = ctx.player();
        if (anchor == null) {
            anchor = bot.getPos();
            nextWalk = bot.age + 36;
        }
        if (mode == CompanionMode.WANDER && grounded(bot) && !ctx.altoClefSettings().isInteractionPaused()) {
            if (destination == null && bot.age >= nextWalk) {
                nextWalk = bot.age + 45;
                for (int i = 0; i < 10; i++) {
                    double angle = bot.getRandom().nextDouble() * Math.PI * 2;
                    double range = 1.4 + bot.getRandom().nextDouble() * 2.3;
                    var goal = anchor.add(Math.cos(angle)*range, 0, Math.sin(angle)*range);
                    if (bot.squaredDistanceTo(goal) < 1.5 || !clear(bot, goal)) continue;
                    destination = goal;
                    deadline = bot.age + 80;
                    break;
                }
            }
            if (destination != null) {
                if (bot.age < deadline && bot.squaredDistanceTo(destination) > 0.18 && clear(bot, destination)) {
                    ctx.stepTowards(destination, 0.68f, null);
                    return;
                }
                destination = null;
                nextWalk = bot.age + 55 + bot.getRandom().nextInt(95);
            }
        }
        ctx.rest(mode, null);
    }

    // Only update the direction from actual travel. Looking over a shoulder should not
    // send a standing companion around to the other side of the player.
    private void updateHeading(PlayerEntity player, int tick) {
        if (lastPlayer == null || tick - lastTick > 5) {
            heading = Vec3d.fromPolar(0, player.getYaw());
            pace = 0;
        } else {
            var change = flat(player.getPos().subtract(lastPlayer));
            double speed = change.length() / Math.max(1, tick - lastTick);
            pace = pace * 0.65 + Math.min(0.35, speed) * 0.35;
            if (speed > 0.045) {
                var wanted = change.normalize();
                heading = heading.dotProduct(wanted) < -0.75 ? wanted
                        : heading.multiply(0.65).add(wanted.multiply(0.35)).normalize();
            }
        }
        lastPlayer = player.getPos();
        lastTick = tick;
    }

    private boolean reachable(PlayerEntity bot, Vec3d goal, Vec3d toPlayer) {
        Vec3d path = flat(goal.subtract(bot.getPos()));
        double fraction = Math.clamp(path.dotProduct(toPlayer) / Math.max(0.01,path.lengthSquared()), 0, 1);
        // Keep the entire path clear of the leader, not just its end.
        return path.multiply(fraction).squaredDistanceTo(toPlayer) > 0.91 && clear(bot, goal);
    }

    public boolean follow(BotTungstenContext ctx, PlayerEntity player) {
        var bot = ctx.player();
        if (ctx.player().companion().steer(player)) return true;
        updateHeading(player, bot.age);
        var delta = player.getPos().subtract(bot.getPos());
        double gap = delta.horizontalLength();
        if (Math.abs(delta.y) > 0.05 || gap > 7 || !grounded(bot) || player.isTouchingWater()
                || ctx.altoClefSettings().isInteractionPaused()) return false;
        if (gap < 1.08) {
            ctx.rest(mode, player);
            return true;
        }

        Vec3d lateral = new Vec3d(heading.z, 0, -heading.x);
        if (side == 0) side = delta.dotProduct(lateral) > 0 ? -1 : 1;
        double spacing = Math.clamp(radius, 1.4, 2.4);
        Vec3d goal = null;
        if (mode != CompanionMode.FOLLOW) {
            double behind = mode == CompanionMode.COMPANION ? 1.05 : 0.15;
            for (int sign : new int[]{side, -side}) {
                var candidate = player.getPos().add(lateral.multiply(sign * spacing * 0.86))
                        .subtract(heading.multiply(behind));
                if (reachable(bot, candidate, flat(delta))) {
                    goal = candidate;
                    side = sign;
                    break;
                }
            }
        }
        if (goal == null) {
            var trailing = player.getPos().subtract(heading.multiply(radius));
            if (delta.dotProduct(heading) > 0 && reachable(bot, trailing, flat(delta))) goal = trailing;
            else if (gap > radius + 0.15) {
                var approach = player.getPos().subtract(flat(delta).normalize().multiply(radius));
                if (reachable(bot, approach, flat(delta))) goal = approach;
            }
        }
        if (goal == null) return false;
        double error = goal.distanceTo(bot.getPos());
        double threshold = settled ? Math.min(1.0, 0.30 + BotBehavior.get().resumeMargin() * 0.55) : 0.30;
        settled = error < (pace < 0.035 ? threshold : 0.10);
        if (settled) {
            ctx.rest(mode, player);
        } else {
            float speed = (float) Math.clamp(0.27 + error * 0.43 + pace * 2.2, 0.35, 1);
            if (error > 2.6 || pace > 0.24 && error > 0.7) speed = 1.3f;
            Vec3d facing = null;
            if (pace > 0.04 && error < 1.8) facing = heading;
            else if (pace <= 0.04 && error < 1.5 && BotBehavior.get().lookAtPlayer()) facing = flat(delta);
            ctx.stepTowards(goal, speed, facing);
        }
        return true;
    }
}
