package dev.byakushiki;

import dev.byakushiki.bot.BotManager;
import dev.byakushiki.bot.BotBehavior;
import net.fabricmc.loader.api.FabricLoader;
import dev.byakushiki.command.BotCommands;
import dev.byakushiki.network.BotDebugPayload;
import dev.byakushiki.network.BotDebugSync;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ByakushikiMod implements ModInitializer {
    public static final String MOD_ID = "byakushiki";
    public static final Logger LOGGER = LoggerFactory.getLogger("Byakushiki");

    @Override
    public void onInitialize() {
        try {
            BotBehavior.load(FabricLoader.getInstance().getConfigDir().resolve("byakushiki.properties"));
        } catch (java.io.IOException | IllegalArgumentException e) {
            LOGGER.warn("Invalid byakushiki.properties, using defaults", e);
        }
        PayloadTypeRegistry.playS2C().register(BotDebugPayload.ID, BotDebugPayload.CODEC);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                BotCommands.register(dispatcher));

        net.fabricmc.fabric.api.message.v1.ServerMessageEvents.CHAT_MESSAGE.register((message, player, params) -> {
            String text = message.getContent().getString();
            for (var bot : BotManager.getBots()) {
                String name = bot.getGameProfile().getName();
                if (java.util.regex.Pattern.compile("(?i)(?<![a-z0-9_])" + java.util.regex.Pattern.quote(name)
                        + "(?![a-z0-9_])").matcher(text).find()) bot.attention().addressed(player);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(BotDebugSync::onServerEndTick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> BotManager.clearAll());
        LOGGER.info("Byakushiki (1.21.1) initialized.");
    }
}
