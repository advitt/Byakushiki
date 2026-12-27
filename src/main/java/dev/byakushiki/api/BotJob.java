package dev.byakushiki.api;

import adris.altoclef.tasks.movement.FollowPlayerTask;
import adris.altoclef.tasks.movement.GetToBlockTask;
import adris.altoclef.tasksystem.Task;
import dev.byakushiki.bot.BotManager;
import dev.byakushiki.bot.CompanionMode;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.bot.BotResourceTasks;
import dev.byakushiki.bot.DeliverItemTask;
import net.minecraft.item.Item;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;

import java.util.function.Consumer;
import java.util.function.Function;

/** Single-use server-thread job. An add-on may only stop the task it started. */
public final class BotJob {
    private final Function<BotPlayerEntity, Task> factory;
    private BotPlayerEntity owner;
    private Task task;

    private BotJob(Function<BotPlayerEntity, Task> factory) {
        this.factory = factory;
    }

    public static BotJob move(BlockPos target) {
        return new BotJob(bot -> new GetToBlockTask(target));
    }

    public static BotJob follow(String player) {
        return accompany(player, CompanionMode.FOLLOW);
    }

    public static BotJob accompany(String player, CompanionMode mode) {
        if (mode == null || !mode.local() && (player == null || player.isBlank()))
            throw new IllegalArgumentException("invalid-mode");
        return new BotJob(bot -> new FollowPlayerTask(player == null ? "" : player, mode));
    }

    public static BotJob collect(String item, int count) {
        return new BotJob(bot -> BotResourceTasks.create(item, count));
    }

    public static BotJob deliver(ServerPlayerEntity player, Item item, int count) {
        return new BotJob(bot -> new DeliverItemTask(bot, player, item, count));
    }

    public static BotJob bring(ServerPlayerEntity player, Item item, int count) {
        if (count < 1 || count > 64) throw new IllegalArgumentException("invalid-count");
        return new BotJob(bot -> new DeliverItemTask(bot, player, item, count, true));
    }

    public Integer dropped() {
        return task instanceof DeliverItemTask delivery ? delivery.dropped() : null;
    }

    public static boolean busy(BotPlayerEntity bot) {
        var context = bot.getTungstenContext();
        return context.getAltoClefTask() != null || context.isNavigating();
    }

    public static boolean canIdle(BotPlayerEntity bot) {
        return !busy(bot) && dev.byakushiki.bot.CompanionSteps.grounded(bot)
                && !bot.isUsingItem() && !bot.getInputController().isMining();
    }

    public static String status(BotPlayerEntity bot) {
        return bot.getTungstenContext().getAltoClefStatus();
    }

    /** A null completion reason means success. */
    public boolean start(BotPlayerEntity bot, Consumer<String> onFinish) {
        if (owner != null) throw new IllegalStateException("job-already-started");
        if (busy(bot)) throw new IllegalArgumentException("bot-busy");
        owner = bot;
        return bot.getTungstenContext().runAltoClefTask(() -> task = factory.apply(bot), finished -> {
            String reason = finished instanceof DeliverItemTask delivery ? delivery.failure() : null;
            onFinish.accept(reason != null ? reason : finished.isFinished() ? null : "interrupted");
        });
    }

    public boolean active() {
        return task != null && BotManager.getBot(owner.getGameProfile().getName()) == owner
                && owner.getTungstenContext().getAltoClefTask() == task;
    }

    public void cancel() {
        if (active()) owner.getTungstenContext().stopAllTasks();
    }

    public Integer transferred() {
        return task instanceof DeliverItemTask delivery ? delivery.transferred() : null;
    }
}
