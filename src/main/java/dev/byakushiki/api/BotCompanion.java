package dev.byakushiki.api;

import adris.altoclef.tasks.movement.FollowPlayerTask;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.bot.CompanionMode;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Arm;

/** Server-thread companion state. Only the Grip handle may cross to the integrated client. */
public final class BotCompanion {
    private final BotPlayerEntity bot;
    private FollowPlayerTask task;
    private ServerPlayerEntity leader;
    private Grip grip;
    private HandWalk walk;

    public BotCompanion(BotPlayerEntity bot) { this.bot = bot; }

    private FollowPlayerTask current() {
        return bot.getTungstenContext().getAltoClefTask() instanceof FollowPlayerTask follow ? follow : null;
    }

    /** Null for non-companion tasks. */
    public CompanionMode mode() {
        var follow = current();
        return follow == null ? null : follow.mode();
    }

    public boolean isFollowing(PlayerEntity player) {
        var follow = current();
        return follow != null && follow.follows(player);
    }

    /** Returns null if the current task or player cannot participate. Never replaces a job. */
    public Grip startHoldingHands(ServerPlayerEntity player, Arm arm) {
        var follow = current();
        if (follow == null || !follow.follows(player) || !BotInteractions.canInteract(player, bot)) return null;
        releaseHands();
        task = follow;
        leader = player;
        grip = new Grip();
        walk = new HandWalk(grip, arm == Arm.RIGHT ? 1 : -1);
        return grip;
    }

    public boolean isHoldingHands(PlayerEntity player) {
        return grip != null && grip.active() && leader == player && current() == task;
    }

    public void releaseHands() {
        if (grip != null) grip.close();
        grip = null;
        leader = null;
        task = null;
        walk = null;
    }

    /** Also runs when swimming, opening a door or otherwise bypassing local steering. */
    public void tick() {
        if (grip != null && (!isHoldingHands(leader) || leader.isDisconnected()
                || !BotInteractions.inReach(leader, bot))) releaseHands();
    }

    public boolean steer(PlayerEntity player) {
        return isHoldingHands(player) && walk.follow(bot.getTungstenContext(), player);
    }

    /** Closing an old handle cannot release a newer contact. Times use System.nanoTime(). */
    public static final class Grip implements AutoCloseable {
        private volatile boolean active = true;
        private volatile long lastJump;
        private Grip() {}
        public boolean active() { return active; }
        public long lastJumpNanos() { return lastJump; }
        void jumped() { lastJump = System.nanoTime(); }
        @Override public void close() { active = false; }
    }
}
