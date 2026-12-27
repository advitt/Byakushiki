package dev.byakushiki.tungsten;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import kaptainwutax.tungsten.helpers.ChunkBlockSnapshot;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.fluid.FluidState;
import net.minecraft.fluid.Fluids;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.resource.featuretoggle.FeatureSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.Heightmap;
import net.minecraft.world.WorldView;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeKeys;
import net.minecraft.world.biome.ColorResolver;
import net.minecraft.world.biome.source.BiomeAccess;
import net.minecraft.world.border.WorldBorder;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.chunk.light.LightingProvider;
import net.minecraft.world.dimension.DimensionType;

import java.util.Collections;
import java.util.List;

/**
 * Thread-safe, lock-free snapshot of loaded chunks for off-thread Tungsten pathfinding.
 * Prevents background search threads from calling ServerWorld.getBlockState() / ServerChunkManager.getChunk()
 * and blocking on mainThreadExecutor (which causes tick spikes and hangs world saving on quit).
 */
public final class SnapshotWorldView implements WorldView {

    private final ServerWorld world;
    private final Long2ObjectOpenHashMap<ChunkBlockSnapshot> chunks;
    private final int bottomY;
    private final int height;
    private final int seaLevel;
    private final int ambientDarkness;
    private final DimensionType dimensionType;
    private final WorldBorder worldBorder;
    private final DynamicRegistryManager registryManager;
    private final FeatureSet enabledFeatures;
    private final RegistryEntry<Biome> fallbackBiome;
    private final BiomeAccess biomeAccess;

    private SnapshotWorldView(ServerWorld world, Long2ObjectOpenHashMap<ChunkBlockSnapshot> chunks) {
        this.world = world;
        this.chunks = chunks;
        this.bottomY = world.getBottomY();
        this.height = world.getHeight();
        this.seaLevel = world.getSeaLevel();
        this.ambientDarkness = world.getAmbientDarkness();
        this.dimensionType = world.getDimension();
        this.worldBorder = world.getWorldBorder();
        this.registryManager = world.getRegistryManager();
        this.enabledFeatures = world.getEnabledFeatures();
        this.fallbackBiome = this.registryManager.get(RegistryKeys.BIOME).entryOf(BiomeKeys.PLAINS);
        this.biomeAccess = new BiomeAccess(this, 0L);
    }

    /**
     * Captures loaded chunks in a radius around center (plus optional extra goal chunk).
     * Safe to call on or off the server thread; returns an empty air snapshot if the server is stopping.
     */
    public static SnapshotWorldView capture(ServerWorld world, ChunkPos center, ChunkPos extra, int radius) {
        MinecraftServer server = world.getServer();
        if (server != null && !server.isOnThread()) {
            if (!server.isRunning()) {
                return new SnapshotWorldView(world, new Long2ObjectOpenHashMap<>());
            }
            try {
                return server.submit(() -> captureOnServerThread(world, center, extra, radius)).get();
            } catch (Throwable ignored) {
                return new SnapshotWorldView(world, new Long2ObjectOpenHashMap<>());
            }
        }
        return captureOnServerThread(world, center, extra, radius);
    }

    private static SnapshotWorldView captureOnServerThread(ServerWorld world, ChunkPos center, ChunkPos extra, int radius) {
        MinecraftServer server = world.getServer();
        Long2ObjectOpenHashMap<ChunkBlockSnapshot> map = new Long2ObjectOpenHashMap<>();
        if (server != null && !server.isRunning()) {
            return new SnapshotWorldView(world, map);
        }
        int r = Math.max(2, Math.min(8, radius));
        captureAround(world, center, r, map);
        if (extra != null && !extra.equals(center)) {
            captureAround(world, extra, Math.min(4, r), map);
        }
        return new SnapshotWorldView(world, map);
    }

    private static void captureAround(ServerWorld world, ChunkPos center, int r, Long2ObjectOpenHashMap<ChunkBlockSnapshot> map) {
        var cm = world.getChunkManager();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int cx = center.x + dx;
                int cz = center.z + dz;
                long key = ChunkPos.toLong(cx, cz);
                if (map.containsKey(key) || !cm.isChunkLoaded(cx, cz)) {
                    continue;
                }
                Chunk chunk = cm.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk instanceof WorldChunk wc) {
                    map.put(key, ChunkBlockSnapshot.capture(wc));
                }
            }
        }
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        if (y < this.bottomY || y >= this.bottomY + this.height) {
            return Blocks.VOID_AIR.getDefaultState();
        }
        ChunkBlockSnapshot snap = this.chunks.get(ChunkPos.toLong(x >> 4, z >> 4));
        return snap == null ? Blocks.AIR.getDefaultState() : snap.getBlockState(x, y, z);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        BlockState state = this.getBlockState(pos);
        return state.isAir() ? Fluids.EMPTY.getDefaultState() : state.getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public Chunk getChunk(int chunkX, int chunkZ, ChunkStatus leastStatus, boolean create) {
        return null;
    }

    @Override
    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        return this.chunks.containsKey(ChunkPos.toLong(chunkX, chunkZ));
    }

    @Override
    public BlockView getChunkAsView(int chunkX, int chunkZ) {
        ChunkBlockSnapshot snap = this.chunks.get(ChunkPos.toLong(chunkX, chunkZ));
        return new ChunkSnapshotView(snap, this.bottomY, this.height);
    }

    @Override
    public int getTopY(Heightmap.Type heightmap, int x, int z) {
        int top = this.bottomY + this.height - 1;
        BlockPos.Mutable m = new BlockPos.Mutable(x, top, z);
        for (int y = top; y >= this.bottomY; y--) {
            m.setY(y);
            BlockState st = this.getBlockState(m);
            if (!st.isAir() && !st.getCollisionShape(this, m).isEmpty()) {
                return y + 1;
            }
        }
        return this.bottomY;
    }

    @Override
    public int getAmbientDarkness() {
        return this.ambientDarkness;
    }

    @Override
    public BiomeAccess getBiomeAccess() {
        return this.biomeAccess;
    }

    @Override
    public int getColor(BlockPos pos, ColorResolver colorResolver) {
        return -1;
    }

    @Override
    public LightingProvider getLightingProvider() {
        return this.world.getLightingProvider();
    }

    @Override
    public float getBrightness(Direction direction, boolean shaded) {
        return 1.0F;
    }

    @Override
    public RegistryEntry<Biome> getGeneratorStoredBiome(int biomeX, int biomeY, int biomeZ) {
        return this.fallbackBiome;
    }

    @Override
    public boolean isClient() {
        return false;
    }

    @Override
    public int getSeaLevel() {
        return this.seaLevel;
    }

    @Override
    public DimensionType getDimension() {
        return this.dimensionType;
    }

    @Override
    public int getBottomY() {
        return this.bottomY;
    }

    @Override
    public int getHeight() {
        return this.height;
    }

    @Override
    public WorldBorder getWorldBorder() {
        return this.worldBorder;
    }

    @Override
    public List<VoxelShape> getEntityCollisions(Entity entity, Box box) {
        return Collections.emptyList();
    }

    @Override
    public DynamicRegistryManager getRegistryManager() {
        return this.registryManager;
    }

    @Override
    public FeatureSet getEnabledFeatures() {
        return this.enabledFeatures;
    }

    private record ChunkSnapshotView(ChunkBlockSnapshot snap, int bottomY, int height) implements BlockView {
        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (this.snap == null || pos.getY() < this.bottomY || pos.getY() >= this.bottomY + this.height) {
                return Blocks.AIR.getDefaultState();
            }
            return this.snap.getBlockState(pos.getX(), pos.getY(), pos.getZ());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            BlockState st = this.getBlockState(pos);
            return st.isAir() ? Fluids.EMPTY.getDefaultState() : st.getFluidState();
        }

        @Override
        public int getHeight() {
            return this.height;
        }

        @Override
        public int getBottomY() {
            return this.bottomY;
        }
    }
}
