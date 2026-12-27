package dev.byakushiki.api;

import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.bot.BotResourceTasks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** Server-thread inventory access. Dropping respects the selected slot and vanilla controls. */
public final class BotInventory {
    private BotInventory() {}

    public static Item item(String name) { return BotResourceTasks.item(name); }

    public static int count(BotPlayerEntity bot, Item item) { return bot.getInventory().count(item); }

    public static int drop(BotPlayerEntity bot, Item item, int count) {
        return bot.getInputController().dropItem(item, count, false);
    }

    public static int dropStack(BotPlayerEntity bot, Item item) {
        return bot.getInputController().dropItem(item, 1, true);
    }

    public enum Slots { MAIN, ALL }

    public static Map<String, Integer> totals(BotPlayerEntity bot, Slots slots, Function<ItemStack, String> key) {
        var inventory = bot.getInventory();
        int size = slots == Slots.MAIN ? inventory.main.size() : inventory.size();
        var result = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < size; i++) {
            var stack = inventory.getStack(i);
            if (!stack.isEmpty()) result.merge(key.apply(stack.copy()), stack.getCount(), Integer::sum);
        }
        return result;
    }
}
