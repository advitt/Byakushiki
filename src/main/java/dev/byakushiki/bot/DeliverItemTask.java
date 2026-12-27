package dev.byakushiki.bot;

import adris.altoclef.tasks.movement.FollowPlayerTask;
import adris.altoclef.tasksystem.Task;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.server.network.ServerPlayerEntity;

/** Delivers an exact number of items to a nearby connected player. */
public final class DeliverItemTask extends Task {
    private final BotPlayerEntity bot;
    private final ServerPlayerEntity recipient;
    private final Item item;
    private final int count;
    private int transferred;
    private final boolean toss;
    private int dropped;
    private Task collect;
    private int aiming;
    private String failure;

    public DeliverItemTask(BotPlayerEntity bot, ServerPlayerEntity recipient, Item item, int count) {
        this(bot, recipient, item, count, false);
    }

    public DeliverItemTask(BotPlayerEntity bot, ServerPlayerEntity recipient, Item item, int count, boolean toss) {
        this.toss = toss;
        this.bot = bot;
        this.recipient = recipient;
        this.item = item;
        this.count = count;
    }

    @Override
    protected void onStart() {
    }

    @Override
    protected Task onTick() {
        if (recipient.isRemoved() || recipient.isDisconnected() || !recipient.isAlive()
                || recipient.getWorld() != bot.getWorld()) {
            failure = "recipient-unavailable";
            return null;
        }
        var source = bot.getInventory();
        int available = 0;
        for (int slot = 0; slot < source.main.size(); slot++) {
            var stack = source.main.get(slot);
            if (stack.isOf(item)) {
                available += stack.getCount();
            }
        }
        if (available < count - transferred) {
            if (toss) {
                if (collect == null) collect = BotResourceTasks.create(net.minecraft.registry.Registries.ITEM.getId(item).toString(), count);
                if (collect != null && !collect.isFinished()) return collect;
            }
            failure = "not-enough-items";
            return null;
        }
        if (bot.squaredDistanceTo(recipient) > 9 || (toss && !bot.canSee(recipient))) {
            aiming = 0;
            // Delivery must get within three blocks regardless of the idle follow radius.
            return new FollowPlayerTask(recipient.getGameProfile().getName(), toss ? 1.5 : 2.0);
        }
        if (toss) {
            var ctx = bot.getTungstenContext();
            ctx.holdFollowPosition();
            var delta = recipient.getPos().add(0, 0.6, 0).subtract(bot.getEyePos());
            ctx.rotation().setTarget((float) Math.toDegrees(Math.atan2(-delta.x, delta.z)),
                    (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalLength())));
            if (++aiming > 80) failure = "cannot-aim";
            else if (aiming > 2 && bot.getRotationVec(1).dotProduct(delta.normalize()) > 0.985) {
                try {
                    dropped = bot.getInputController().dropItem(item, count, false);
                    if (dropped != count) failure = "drop-refused";
                } catch (IllegalArgumentException ex) {
                    failure = ex.getMessage();
                }
            }
            return null;
        }
        var destination = recipient.getInventory();
        for (int slot = 0; slot < source.main.size() && transferred < count; slot++) {
            var stack = source.main.get(slot);
            if (!stack.isOf(item)) {
                continue;
            }
            int toGive = Math.min(count - transferred, stack.getCount());
            int inserted = insert(destination, stack, toGive);
            if (inserted > 0) {
                stack.decrement(inserted);
                transferred += inserted;
            }
        }
        source.markDirty();
        destination.markDirty();
        if (transferred < count) {
            failure = "recipient-inventory-full";
        }
        return null;
    }

    private static int insert(PlayerInventory inventory, ItemStack item, int count) {
        int remaining = count;
        for (int slot = 0; slot < inventory.main.size() && remaining > 0; slot++) {
            var stack = inventory.main.get(slot);
            if (!stack.isEmpty() && ItemStack.areItemsAndComponentsEqual(stack, item)) {
                int amount = Math.min(remaining, Math.max(0, stack.getMaxCount() - stack.getCount()));
                stack.increment(amount);
                remaining -= amount;
            }
        }
        for (int slot = 0; slot < inventory.main.size() && remaining > 0; slot++) {
            if (inventory.main.get(slot).isEmpty()) {
                int amount = Math.min(remaining, item.getMaxCount());
                inventory.setStack(slot, item.copyWithCount(amount));
                remaining -= amount;
            }
        }
        return count - remaining;
    }

    public Integer dropped() {
        return toss ? dropped : null;
    }

    public Integer transferred() {
        if (toss) return null;
        return transferred;
    }

    public String failure() {
        return failure;
    }

    @Override
    public boolean isFinished() {
        return failure != null || (toss ? dropped : transferred) == count;
    }

    @Override
    protected void onStop(Task interruptTask) {
        if (toss && aiming > 0) {
            bot.getTungstenContext().releaseFollowPosition();
            bot.getTungstenContext().rotation().clearTarget();
        }
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof DeliverItemTask task && bot == task.bot
                && recipient == task.recipient && item == task.item && count == task.count && toss == task.toss;
    }

    @Override
    protected String toDebugString() {
        return "Delivering items to " + recipient.getGameProfile().getName();
    }
}
