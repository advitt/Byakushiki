package dev.byakushiki.mixin;

import dev.byakushiki.bot.BotAttention;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.event.GameEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerWorld.class)
abstract class WorldAttentionMixin {
    @Inject(method = "emitGameEvent", at = @At("HEAD"))
    private void byakushiki$hear(RegistryEntry<GameEvent> event, Vec3d pos, GameEvent.Emitter emitter, CallbackInfo ci) {
        BotAttention.hear((ServerWorld)(Object)this, event, pos, emitter);
    }
}
