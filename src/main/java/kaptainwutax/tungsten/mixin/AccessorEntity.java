package kaptainwutax.tungsten.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.fluid.Fluid;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Set;

@Mixin(Entity.class)
public interface AccessorEntity {
    @Invoker("getVelocityAffectingPos")
    BlockPos tungsten$getVelocityAffectingPos();

    @Accessor
    Vec3d getMovementMultiplier();

    @Accessor
    boolean getFirstUpdate();

    @Accessor
    Set<TagKey<Fluid>> getSubmergedFluidTag();
}
