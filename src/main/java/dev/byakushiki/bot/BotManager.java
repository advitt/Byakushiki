package dev.byakushiki.bot;

import com.mojang.authlib.GameProfile;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Uuids;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Tracks active server-side bots (capped at MAX_BOTS).
 */
public final class BotManager {
    public static final int MAX_BOTS = 2;

    private static final Map<String, BotPlayerEntity> BOTS = new LinkedHashMap<>();

    private BotManager() {
    }

    public static synchronized SpawnResult spawnBot(
            MinecraftServer server,
            ServerWorld world,
            Vec3d pos,
            float yaw,
            float pitch,
            String rawName
    ) {
        String name = rawName.trim();
        if (name.isEmpty() || name.length() > 16 || !name.matches("[a-zA-Z0-9_]+")) {
            return SpawnResult.error("Имя бота должно быть 1-16 символов [a-zA-Z0-9_].");
        }
        String key = name.toLowerCase(Locale.ROOT);
        if (BOTS.size() >= MAX_BOTS) {
            return SpawnResult.error("Достигнут лимит ботов: максимум " + MAX_BOTS + ".");
        }
        if (BOTS.containsKey(key) || server.getPlayerManager().getPlayer(name) != null) {
            return SpawnResult.error("Игрок или бот с именем '" + name + "' уже в мире.");
        }

        GameProfile profile = Uuids.getOfflinePlayerProfile(name);
        BotPlayerEntity bot = new BotPlayerEntity(server, world, profile, SyncedClientOptions.createDefault());
        bot.setStartingPosition(pos.x, pos.y, pos.z, yaw, pitch, GameMode.SURVIVAL);

        BOTS.put(key, bot);
        try {
            server.getPlayerManager().onPlayerConnect(
                    new FakeClientConnection(NetworkSide.SERVERBOUND),
                    bot,
                    ConnectedClientData.createDefault(profile, false)
            );
        } catch (RuntimeException e) {
            BOTS.remove(key);
            throw e;
        }
        return SpawnResult.ok(bot);
    }

    /** Restore a saved identity without taking over a connected player's profile. */
    public static SpawnResult restoreBot(ServerWorld world, Vec3d pos, float yaw, float pitch,
                                         String name, java.util.UUID expectedId) {
        var server = world.getServer();
        if (name == null || !name.matches("[a-zA-Z0-9_]{1,16}") || !Float.isFinite(yaw) || !Float.isFinite(pitch)
                || !Uuids.getOfflinePlayerProfile(name).getId().equals(expectedId)
                || server.getPlayerManager().getPlayer(expectedId) != null
                || !Double.isFinite(pos.x) || !Double.isFinite(pos.y) || !Double.isFinite(pos.z)
                || world.isOutOfHeightLimit((int) Math.floor(pos.y))
                || !world.getWorldBorder().contains(net.minecraft.util.math.BlockPos.ofFloored(pos)))
            return SpawnResult.error("Companion position or profile unavailable");
        var result = spawnBot(server, world, pos, yaw, pitch, name);
        if (result.success() && result.bot().getWorld() != world)
            result.bot().teleport(world, pos.x, pos.y, pos.z, yaw, pitch);
        return result;
    }

    public static synchronized boolean despawnBot(String name) {
        BotPlayerEntity bot = BOTS.get(name.toLowerCase(Locale.ROOT));
        if (bot == null) {
            return false;
        }
        bot.despawn(Text.literal("Despawned by command"));
        return true;
    }

    public static synchronized void unregister(BotPlayerEntity bot) {
        BOTS.remove(bot.getGameProfile().getName().toLowerCase(Locale.ROOT));
    }

    public static synchronized void clearAll() {
        java.util.List<BotPlayerEntity> copy = new java.util.ArrayList<>(BOTS.values());
        BOTS.clear();
        for (BotPlayerEntity bot : copy) {
            try {
                bot.despawnImmediate(Text.literal("Server stopping"));
            } catch (Throwable ignored) {
            }
        }
    }

    public static synchronized BotPlayerEntity getBot(String name) {
        return BOTS.get(name.toLowerCase(Locale.ROOT));
    }

    public static synchronized Collection<BotPlayerEntity> getBots() {
        return Collections.unmodifiableCollection(new java.util.ArrayList<>(BOTS.values()));
    }

    public record SpawnResult(boolean success, BotPlayerEntity bot, String error) {
        public static SpawnResult ok(BotPlayerEntity bot) {
            return new SpawnResult(true, bot, null);
        }

        public static SpawnResult error(String error) {
            return new SpawnResult(false, null, error);
        }
    }
}
