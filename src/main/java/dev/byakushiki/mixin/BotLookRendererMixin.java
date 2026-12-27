package dev.byakushiki.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.byakushiki.client.BotLook;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.entity.LivingEntityRenderer;
import net.minecraft.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Only alters interpolated model angles for bots owned by this integrated server. */
@Mixin(LivingEntityRenderer.class)
public abstract class BotLookRendererMixin {
    @Unique
    private BotLook.Frame byakushiki$pose(LivingEntity entity,float delta) {
        return entity instanceof AbstractClientPlayerEntity player ? BotLook.sample(player,delta) : null;
    }

    @ModifyExpressionValue(method = "render(Lnet/minecraft/entity/LivingEntity;FFLnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumerProvider;I)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/math/MathHelper;lerpAngleDegrees(FFF)F", ordinal = 0))
    private float byakushiki$body(float angle, LivingEntity entity, float yaw, float delta) {
        var pose = byakushiki$pose(entity,delta);
        return pose==null ? angle : pose.body();
    }

    @ModifyExpressionValue(method = "render(Lnet/minecraft/entity/LivingEntity;FFLnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumerProvider;I)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/math/MathHelper;lerpAngleDegrees(FFF)F", ordinal = 1))
    private float byakushiki$head(float angle, LivingEntity entity, float yaw, float delta) {
        var pose = byakushiki$pose(entity,delta);
        return pose==null ? angle : pose.head();
    }

    @ModifyExpressionValue(method = "render(Lnet/minecraft/entity/LivingEntity;FFLnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumerProvider;I)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/math/MathHelper;lerp(FFF)F", ordinal = 0))
    private float byakushiki$pitch(float angle, LivingEntity entity, float yaw, float delta) {
        var pose = byakushiki$pose(entity,delta);
        return pose==null ? angle : pose.pitch();
    }
}
