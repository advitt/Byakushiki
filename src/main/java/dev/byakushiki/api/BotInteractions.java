package dev.byakushiki.api;

import dev.byakushiki.bot.BotManager;
import dev.byakushiki.bot.BotPlayerEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;

/** Common physical checks. The caller still owns permissions and conversation binding. */
public final class BotInteractions {
    private BotInteractions() {}
    public static final double REACH = 4;

    public static boolean inReach(PlayerEntity player, PlayerEntity target) {
        return player != target && !player.isRemoved() && player.isAlive() && !player.isSpectator()
                && !target.isRemoved() && target.isAlive() && target.getWorld() == player.getWorld()
                && player.squaredDistanceTo(target) <= REACH * REACH;
    }

    /** Works with a client mirror in an integrated world as well as a server bot. */
    public static boolean canInteract(PlayerEntity player, PlayerEntity target) {
        if (!inReach(player, target) || target.isInvisibleTo(player) || !player.canSee(target)) return false;
        var bot = BotManager.getBot(target.getGameProfile().getName());
        return bot != null && bot.getUuid().equals(target.getUuid())
                && (target.getWorld().isClient || bot == target);
    }

    public enum GiftResult { ACCEPTED, UNAVAILABLE, ITEM_CHANGED, FULL }
    public enum GiftCost { ALWAYS, EXCEPT_CREATIVE }

    /** Server thread. Recheck the actual stack before transferring exactly one item. */
    public static GiftResult receiveGift(BotPlayerEntity bot, ServerPlayerEntity player,
                                         ItemStack expected, GiftCost cost) {
        if (!canInteract(player, bot)) return GiftResult.UNAVAILABLE;
        var held = player.getMainHandStack();
        if (held.isEmpty() || !ItemStack.areItemsAndComponentsEqual(held, expected)) return GiftResult.ITEM_CHANGED;
        var gift = held.copyWithCount(1);
        var inventory = bot.getInventory();
        // Vanilla can silently discard overflow for a creative recipient.
        if (inventory.getEmptySlot() < 0 && inventory.getOccupiedSlotWithRoomForStack(gift) < 0)
            return GiftResult.FULL;
        if (!inventory.insertStack(gift) || !gift.isEmpty()) return GiftResult.FULL;
        if (cost == GiftCost.ALWAYS || !player.getAbilities().creativeMode) {
            held.decrement(1);
            player.getInventory().markDirty();
        }
        bot.attention().addressed(player);
        return GiftResult.ACCEPTED;
    }
}
