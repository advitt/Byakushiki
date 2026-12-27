package dev.byakushiki.bot;

import net.minecraft.network.ClientConnection;
import net.minecraft.network.DisconnectionInfo;
import net.minecraft.network.packet.s2c.play.PositionFlag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.text.Text;

import java.util.Set;

/**
 * ServerPlayNetworkHandler for fake players: intercepts disconnects/teleports
 * without waiting for client acknowledgement packets.
 */
public class FakePlayNetworkHandler extends ServerPlayNetworkHandler {
    private final BotPlayerEntity bot;

    public FakePlayNetworkHandler(
            MinecraftServer server,
            ClientConnection connection,
            BotPlayerEntity player,
            ConnectedClientData clientData
    ) {
        super(server, connection, player, clientData);
        this.bot = player;
    }

    @Override
    public void disconnect(DisconnectionInfo disconnectionInfo) {
        this.bot.despawn(disconnectionInfo.reason());
    }

    @Override
    public void disconnect(Text reason) {
        this.bot.despawn(reason);
    }

    @Override
    public void requestTeleport(double x, double y, double z, float yaw, float pitch, Set<PositionFlag> flags) {
        super.requestTeleport(x, y, z, yaw, pitch, flags);
        if (this.bot.getServerWorld().getPlayerByUuid(this.bot.getUuid()) != null) {
            this.syncWithPlayerPosition();
            this.bot.getServerWorld().getChunkManager().updatePosition(this.bot);
        }
    }
}
