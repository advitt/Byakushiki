package dev.byakushiki.api;

import dev.byakushiki.bot.BotPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.registry.Registries;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import java.util.Comparator;
import java.util.List;

/** Server-side observations, independent of dialogue or memory policy. */
public final class BotPerception {
    private BotPerception() {}

    public static boolean visible(BotPlayerEntity bot, LivingEntity entity, double range) {
        return entity != bot && entity.isAlive() && bot.getWorld() == entity.getWorld()
                && bot.squaredDistanceTo(entity) < range * range && !entity.isInvisibleTo(bot) && bot.canSee(entity);
    }

    public record Surroundings(long timeOfDay, String weather, boolean skyVisible, String biome,
                               String standingOn, String lookingAt, List<String> nearbyVisible) {}

    public static Surroundings observe(BotPlayerEntity bot) {
        var world = bot.getServerWorld();
        var here = bot.getBlockPos();
        var hit = bot.raycast(8, 1, false);
        String lookingAt = hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK
                ? Registries.BLOCK.getId(world.getBlockState(block.getBlockPos()).getBlock()).toString() : null;
        var facing = bot.getRotationVec(1);
        var eye = bot.getEyePos();
        var nearby = world.getEntitiesByClass(LivingEntity.class, bot.getBoundingBox().expand(12),
                e -> e != bot && e.isAlive() && !e.isInvisibleTo(bot) && bot.squaredDistanceTo(e) <= 144
                        && facing.dotProduct(e.getEyePos().subtract(eye).normalize()) > .3 && bot.canSee(e))
                .stream().sorted(Comparator.comparingDouble(e -> bot.squaredDistanceTo(e)))
                .limit(6).map(e -> Registries.ENTITY_TYPE.getId(e.getType()).toString()).toList();
        return new Surroundings(world.getTimeOfDay() % 24000,
                world.isThundering() ? "thunder" : world.isRaining() ? "rain" : "clear",
                world.isSkyVisible(here.up()), world.getBiome(here).getKey().map(k -> k.getValue().toString()).orElse("unknown"),
                Registries.BLOCK.getId(world.getBlockState(bot.getSteppingPos()).getBlock()).toString(), lookingAt, nearby);
    }
}
