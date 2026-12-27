package dev.byakushiki.bot;

import dev.byakushiki.mixin.ClientConnectionAccessor;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.NetworkState;
import net.minecraft.network.PacketCallbacks;
import net.minecraft.network.listener.PacketListener;
import net.minecraft.network.packet.Packet;
import org.jetbrains.annotations.Nullable;

/**
 * In-memory ClientConnection stub so vanilla player management and teleports
 * see an open channel without opening a real socket or running Netty codecs.
 */
public class FakeClientConnection extends ClientConnection {
    private boolean handlingDisconnect = false;

    public FakeClientConnection(NetworkSide side) {
        super(side);
        ((ClientConnectionAccessor) this).setChannel(new EmbeddedChannel());
    }

    @Override
    public void tryDisableAutoRead() {
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketCallbacks callbacks, boolean flush) {
        if (callbacks != null) {
            callbacks.onSuccess();
        }
    }

    @Override
    public void handleDisconnection() {
        if (this.handlingDisconnect) {
            return;
        }
        this.handlingDisconnect = true;
        try {
            PacketListener listener = this.getPacketListener();
            if (listener != null && !this.isOpen()) {
                listener.onDisconnected(new net.minecraft.network.DisconnectionInfo(
                        net.minecraft.text.Text.literal("Disconnected")));
            }
        } finally {
            this.handlingDisconnect = false;
        }
    }

    @Override
    public void setInitialPacketListener(PacketListener packetListener) {
    }

    @Override
    public <T extends PacketListener> void transitionInbound(NetworkState<T> state, T packetListener) {
    }

    @Override
    public void transitionOutbound(NetworkState<?> newState) {
    }
}
