package dev.byakushiki.bot;

import adris.altoclef.TaskCatalogue;
import adris.altoclef.tasksystem.Task;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;

import java.util.Locale;

public final class BotResourceTasks {
    private BotResourceTasks() {
    }

    public static net.minecraft.item.Item item(String name) {
        var id = Identifier.tryParse(name.toLowerCase(Locale.ROOT));
        if (id == null || !Registries.ITEM.containsId(id) || Registries.ITEM.get(id) == Items.AIR)
            throw new IllegalArgumentException("unknown-item");
        return Registries.ITEM.get(id);
    }

    public static Task create(String resource, int count) {
        String key = resource.toLowerCase(Locale.ROOT);
        if (TaskCatalogue.taskExists(key)) {
            return TaskCatalogue.getItemTask(key, count);
        }
        Identifier id = key.contains(":") ? Identifier.tryParse(key) : Identifier.tryParse("minecraft:" + key);
        if (id == null || !Registries.ITEM.containsId(id)) {
            return null;
        }
        var item = Registries.ITEM.get(id);
        return item != Items.AIR && TaskCatalogue.taskExists(item) ? TaskCatalogue.getItemTask(item, count) : null;
    }
}
