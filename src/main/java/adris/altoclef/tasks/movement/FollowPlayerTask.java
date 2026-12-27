package adris.altoclef.tasks.movement;

import adris.altoclef.AltoClef;
import dev.byakushiki.bot.BotBehavior;
import dev.byakushiki.bot.CompanionMode;
import dev.byakushiki.bot.CompanionWalk;
import dev.byakushiki.bot.BotPassage;
import adris.altoclef.tasksystem.Task;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import kaptainwutax.tungsten.task.SwimOutTask;

import java.util.Optional;

/**
 * Follow a player by name using server-side AltoClef / Tungsten navigation.
 */
public class FollowPlayerTask extends Task {

    private final CompanionMode mode;
    private CompanionWalk walk;
    private final BotPassage.Opened opened = new BotPassage.Opened();
    private boolean holding;

    public CompanionMode mode() { return mode; }

    public boolean follows(PlayerEntity player) {
        return mode != null && !mode.local() && _playerName.equalsIgnoreCase(player.getGameProfile().getName());
    }

    public BotPassage.Opened opened() { return opened; }
    private boolean swimming;
    private boolean leavingWater;
    private int nextBankCheck;

    private void stopExit() {
        if (leavingWater) SwimOutTask.stop();
        leavingWater = false;
    }

    private void stopSwimming(AltoClef mod) {
        if (!swimming) return;
        swimming = false;
        mod.getContext().input().clearMovement();
        mod.getContext().rotation().clearTarget();
    }
    private final PassageWalk passage = new PassageWalk();

    private final String _playerName;
    private final double _radius;

    public FollowPlayerTask(String playerName) {
        this(playerName, BotBehavior.get().followRadius());
    }

    public FollowPlayerTask(String playerName, CompanionMode mode) {
        this.mode = mode;
        _playerName = playerName;
        _radius = BotBehavior.get().followRadius();
    }

    /** @param radius stop-distance in blocks (bot holds position within this). */
    public FollowPlayerTask(String playerName, double radius) {
        _playerName = playerName;
        _radius = radius;
        mode = null; // Delivery subtasks keep their own approach radius and aim.
    }

    @Override
    protected void onStart() {
        holding = false;
        if (mode != null) walk = new CompanionWalk(mode, _radius);
    }

    @Override
    protected Task onTick() {
        AltoClef mod = AltoClef.getInstance();
        var ctx = dev.byakushiki.tungsten.TungstenRuntime.currentOrNull();
        if (mode != null && ctx != null) {
            if (mode.local()) {
                walk.local(ctx);
                setDebugState(mode.id());
                return null;
            }
            if (!mod.getExtraBaritoneSettings().isInteractionPaused()) opened.tick(ctx.player());
        }
        Optional<PlayerEntity> player = mod.getEntityTracker().getPlayerEntity(_playerName);
        if (player.isEmpty() && mod.getWorld() != null) {
            for (PlayerEntity p : mod.getWorld().getPlayers()) {
                if (!p.equals(mod.getPlayer()) && p.getName().getString().equalsIgnoreCase(_playerName)) {
                    player = Optional.of(p);
                    break;
                }
            }
        }
        if (player.isPresent()) {
            PlayerEntity target = player.get();
            Vec3d offset = target.getPos().subtract(mod.getPlayer().getPos());
            // Brake a little early on approach. One block of elevation should not make
            // the bot keep walking into the player on stairs.
            double approach = Math.max(0, mod.getPlayer().getVelocity().dotProduct(offset.normalize()));
            var bot = mod.getPlayer();
            boolean inWater = bot.isTouchingWater() && !bot.hasVehicle();
            double brake = inWater ? Math.min(0.75, approach * 4) : Math.min(0.55, approach * 1.5);
            double radius = holding ? _radius : _radius + brake;
            // A player bobbing at the surface may leave the fluid for a tick.
            // Brake horizontally and surface beside them instead of crossing underneath.
            boolean waterLevel = inWater && (target.isTouchingWater()
                    || mod.getWorld().getFluidState(target.getBlockPos().down()).isIn(net.minecraft.registry.tag.FluidTags.WATER));
            boolean shore = !target.isTouchingWater() && !waterLevel
                    && (target.isOnGround() || mod.getWorld().getBlockState(target.getBlockPos().down()).isSolidBlock(
                            mod.getWorld(), target.getBlockPos().down()));
            if (leavingWater && (!shore || !SwimOutTask.isActive())) stopExit();
            if (leavingWater) return null;
            if (ctx != null && inWater && shore && bot.age >= nextBankCheck && !mod.getExtraBaritoneSettings().isInteractionPaused()) {
                nextBankCheck = bot.age + 6;
                if (SwimOutTask.tryBank(bot, target.getPos())) {
                    stopSwimming(mod);
                    passage.stop(mod);
                    releaseHold();
                    holding = false;
                    leavingWater = true;
                    setDebugState("Climbing onto shore");
                    return null;
                }
            }
            // Resolve the opening before formation steering or proximity can stop us on the wrong side.
            if (!inWater && passage.doorway(mod, target.getPos(), true)) {
                stopSwimming(mod);
                holding = false;
                setDebugState("Crossing doorway");
                return null;
            }
            if (walk != null && ctx != null && !inWater && walk.follow(ctx, target)) {
                stopSwimming(mod);
                passage.stop(mod);
                holding = ctx.stepSpeed() == 0;
                setDebugState(mode.id() + " " + _playerName);
                return null;
            }
            holding = (Math.abs(offset.y) <= 1.25 || waterLevel && offset.y >= -2.0)
                    && BotBehavior.get().hold(offset.horizontalLengthSquared(), radius, holding);
            if (holding) {
                stopSwimming(mod);
                passage.stop(mod);
                if (mode != null && ctx != null && !inWater) {
                    ctx.rest(mode, target);
                    setDebugState("Near " + _playerName);
                    return null;
                }
                if (ctx != null) ctx.holdFollowPosition();
                if (ctx != null && BotBehavior.get().lookAtPlayer() && mod.getPlayer().canSee(target)) {
                    Vec3d delta = target.getEyePos().subtract(mod.getPlayer().getEyePos());
                    double horizontal = delta.horizontalLength();
                    if (horizontal > 0.05) {
                        ctx.rotation().setTarget((float) Math.toDegrees(Math.atan2(-delta.x, delta.z)),
                                (float) -Math.toDegrees(Math.atan2(delta.y, horizontal)));
                    }
                }
                setDebugState("Near " + _playerName);
                return null;
            }
            releaseHold();
            if (ctx != null && inWater && !bot.horizontalCollision && offset.horizontalLength() > 0.3
                    && bot.canSee(target) && !mod.getExtraBaritoneSettings().isInteractionPaused()
                    && mod.getWorld().getFluidState(bot.getBlockPos().down()).isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                passage.stop(mod);
                swimming = true;
                ctx.swimTowards(target.getPos());
                setDebugState("Swimming to " + _playerName);
                return null;
            }
            stopSwimming(mod);
            if (passage.tick(mod, target.getPos())) return null;
            setDebugState("Following " + _playerName);
            return new GetToEntityTask(target, _radius);
        }
        holding = false;
        stopExit();
        stopSwimming(mod);
        releaseHold();
        passage.stop(mod);
        if (mode != null && ctx != null) {
            ctx.rest(CompanionMode.WAIT, null);
            setDebugState("Waiting for " + _playerName);
            return null;
        }
        Optional<Vec3d> lastPos = mod.getEntityTracker().getPlayerMostRecentPosition(_playerName);
        if (lastPos.isPresent()) {
            setDebugState("Moving to last known position of " + _playerName);
            return new GetToBlockTask(BlockPos.ofFloored(lastPos.get()), false);
        }
        setDebugState("Searching for " + _playerName);
        return new TimeoutWanderTask();
    }

    @Override
    protected void onStop(Task interruptTask) {
        stopExit();
        opened.clear();
        stopSwimming(AltoClef.getInstance());
        passage.stop(AltoClef.getInstance());
        holding = false;
        releaseHold();
    }

    private void releaseHold() {
        var ctx = dev.byakushiki.tungsten.TungstenRuntime.currentOrNull();
        if (ctx != null && ctx.followHoldUntilMs != 0L) {
            ctx.releaseFollowPosition();
            if (BotBehavior.get().lookAtPlayer()) ctx.rotation().clearTarget();
        }
    }

    @Override
    protected boolean isEqual(Task other) {
        if (other instanceof FollowPlayerTask task) {
            return task._playerName.equals(_playerName) && task._radius == _radius && task.mode == mode;
        }
        return false;
    }

    @Override
    protected String toDebugString() {
        // The Rintawa dev policy recognizes this prefix to release a managed follow before delivery.
        if (_playerName.isEmpty() && mode != null) return mode.id();
        return "Following player " + _playerName + (mode == null || mode == CompanionMode.FOLLOW ? "" : " (" + mode.id() + ")");
    }
}
