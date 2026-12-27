package adris.altoclef.multiversion.entity;

import adris.altoclef.Debug;
import adris.altoclef.multiversion.Pattern;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;

public class PlayerVer {

    public static void sendChatMessage(PlayerEntity player, String content) {
        Debug.logMessage("[chat] " + content);
    }

    public static void sendChatCommand(PlayerEntity player, String content) {
        if (player instanceof ServerPlayerEntity sp && sp.getServer() != null) {
            String cmd = content.startsWith("/") ? content.substring(1) : content;
            sp.getServer().getCommandManager().executeWithPrefix(sp.getCommandSource(), cmd);
        }
    }

    @Pattern
    private static ItemStack getCursorStack(PlayerEntity player) {
        return player.currentScreenHandler.getCursorStack();
    }

    @Pattern
    private static Inventory getInventory(PlayerEntity player) {
        return player.getInventory();
    }

    public static boolean inPowderedSnow(PlayerEntity player) {
        return player.inPowderSnow;
    }

    @Pattern
    public static int getSelectedSlot(net.minecraft.entity.player.PlayerInventory inv) {
        return inv.selectedSlot;
    }

    public static void setSelectedSlot(net.minecraft.entity.player.PlayerInventory inv, int slot) {
        if (slot >= 0 && slot < 9) {
            inv.selectedSlot = slot;
        }
    }
}
