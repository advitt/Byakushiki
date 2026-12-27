package dev.byakushiki.mixin;

import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.bot.FakePlayNetworkHandler;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerManager.class)
public abstract class PlayerManagerMixin {
    @Shadow
    @Final
    private MinecraftServer server;

    @Inject(
        method = "onPlayerConnect",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerPlayerEntity;setServerWorld(Lnet/minecraft/server/world/ServerWorld;)V",
            shift = At.Shift.AFTER
        )
    )
    private void byakushiki$applyStartingPosition(
            ClientConnection connection,
            ServerPlayerEntity player,
            ConnectedClientData clientData,
            CallbackInfo ci
    ) {
        if (player instanceof BotPlayerEntity bot) {
            bot.applyStartingPosition();
        }
    }

    @Redirect(
        method = "onPlayerConnect",
        at = @At(
            value = "NEW",
            target = "(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/network/ClientConnection;Lnet/minecraft/server/network/ServerPlayerEntity;Lnet/minecraft/server/network/ConnectedClientData;)Lnet/minecraft/server/network/ServerPlayNetworkHandler;"
        )
    )
    private ServerPlayNetworkHandler byakushiki$createNetworkHandler(
            MinecraftServer server,
            ClientConnection connection,
            ServerPlayerEntity player,
            ConnectedClientData clientData
    ) {
        if (player instanceof BotPlayerEntity bot) {
            return new FakePlayNetworkHandler(this.server, connection, bot, clientData);
        }
        return new ServerPlayNetworkHandler(server, connection, player, clientData);
    }
}
