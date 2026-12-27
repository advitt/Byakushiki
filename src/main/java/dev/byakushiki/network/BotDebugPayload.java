package dev.byakushiki.network;

import dev.byakushiki.ByakushikiMod;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;

/**
 * S2C snapshot carrying active bot task status, Tungsten driver state, and 3D path/target geometry.
 */
public record BotDebugPayload(boolean enabled, List<BotSnapshot> bots) implements CustomPayload {

    public static final Id<BotDebugPayload> ID = new Id<>(Identifier.of(ByakushikiMod.MOD_ID, "bot_debug"));
    public static final PacketCodec<RegistryByteBuf, BotDebugPayload> CODEC =
            PacketCodec.of(BotDebugPayload::write, BotDebugPayload::read);

    public record BotSnapshot(
            String name,
            String dimension,
            double x,
            double y,
            double z,
            float health,
            float maxHealth,
            int foodLevel,
            String driver,
            String taskChain,
            String debugState,
            boolean hasGoal,
            double goalX,
            double goalY,
            double goalZ,
            boolean hasWaypoint,
            BlockPos currentWaypoint,
            List<BlockPos> walkerPath,
            List<Vec3d> physicsTrail,
            List<BlockPos> breakTargets,
            List<BlockPos> placeTargets
    ) {
    }

    private void write(RegistryByteBuf buf) {
        buf.writeBoolean(this.enabled);
        buf.writeVarInt(this.bots.size());
        for (BotSnapshot bot : this.bots) {
            buf.writeString(bot.name(), 64);
            buf.writeString(bot.dimension(), 128);
            buf.writeDouble(bot.x());
            buf.writeDouble(bot.y());
            buf.writeDouble(bot.z());
            buf.writeFloat(bot.health());
            buf.writeFloat(bot.maxHealth());
            buf.writeVarInt(bot.foodLevel());
            buf.writeString(bot.driver(), 128);
            buf.writeString(bot.taskChain(), 256);
            buf.writeString(bot.debugState(), 256);
            buf.writeBoolean(bot.hasGoal());
            if (bot.hasGoal()) {
                buf.writeDouble(bot.goalX());
                buf.writeDouble(bot.goalY());
                buf.writeDouble(bot.goalZ());
            }
            buf.writeBoolean(bot.hasWaypoint());
            if (bot.hasWaypoint()) {
                buf.writeBlockPos(bot.currentWaypoint());
            }
            writeBlockPosList(buf, bot.walkerPath());
            writeVec3dList(buf, bot.physicsTrail());
            writeBlockPosList(buf, bot.breakTargets());
            writeBlockPosList(buf, bot.placeTargets());
        }
    }

    private static BotDebugPayload read(RegistryByteBuf buf) {
        boolean enabled = buf.readBoolean();
        int count = Math.min(buf.readVarInt(), 16);
        List<BotSnapshot> bots = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String name = buf.readString(64);
            String dimension = buf.readString(128);
            double x = buf.readDouble();
            double y = buf.readDouble();
            double z = buf.readDouble();
            float health = buf.readFloat();
            float maxHealth = buf.readFloat();
            int foodLevel = buf.readVarInt();
            String driver = buf.readString(128);
            String taskChain = buf.readString(256);
            String debugState = buf.readString(256);
            boolean hasGoal = buf.readBoolean();
            double gx = 0, gy = 0, gz = 0;
            if (hasGoal) {
                gx = buf.readDouble();
                gy = buf.readDouble();
                gz = buf.readDouble();
            }
            boolean hasWp = buf.readBoolean();
            BlockPos wp = hasWp ? buf.readBlockPos() : BlockPos.ORIGIN;
            List<BlockPos> walkerPath = readBlockPosList(buf, 256);
            List<Vec3d> physicsTrail = readVec3dList(buf, 256);
            List<BlockPos> breakTargets = readBlockPosList(buf, 64);
            List<BlockPos> placeTargets = readBlockPosList(buf, 64);
            bots.add(new BotSnapshot(
                    name, dimension, x, y, z, health, maxHealth, foodLevel,
                    driver, taskChain, debugState,
                    hasGoal, gx, gy, gz,
                    hasWp, wp,
                    walkerPath, physicsTrail, breakTargets, placeTargets
            ));
        }
        return new BotDebugPayload(enabled, bots);
    }

    private static void writeBlockPosList(RegistryByteBuf buf, List<BlockPos> list) {
        buf.writeVarInt(list.size());
        for (BlockPos pos : list) {
            buf.writeBlockPos(pos);
        }
    }

    private static List<BlockPos> readBlockPosList(RegistryByteBuf buf, int max) {
        int n = Math.min(buf.readVarInt(), max);
        List<BlockPos> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(buf.readBlockPos());
        }
        return out;
    }

    private static void writeVec3dList(RegistryByteBuf buf, List<Vec3d> list) {
        buf.writeVarInt(list.size());
        for (Vec3d vec : list) {
            buf.writeDouble(vec.x);
            buf.writeDouble(vec.y);
            buf.writeDouble(vec.z);
        }
    }

    private static List<Vec3d> readVec3dList(RegistryByteBuf buf, int max) {
        int n = Math.min(buf.readVarInt(), max);
        List<Vec3d> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new Vec3d(buf.readDouble(), buf.readDouble(), buf.readDouble()));
        }
        return out;
    }

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}
