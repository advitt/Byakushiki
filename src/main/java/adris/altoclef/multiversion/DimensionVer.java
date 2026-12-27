package adris.altoclef.multiversion;

import kaptainwutax.tungsten.TungstenModDataContainer;
import net.minecraft.world.World;
import net.minecraft.world.dimension.DimensionType;

/**
 * Dimension classification backed by the active bot's ServerWorld via TungstenModDataContainer.
 */
public class DimensionVer {
    private static net.minecraft.registry.RegistryKey<World> currentDimensionKey() {
        World world = TungstenModDataContainer.getWorld();
        return world == null ? null : world.getRegistryKey();
    }

    /** ultrawarm == the Nether (used to gate fire/lava avoidance + "don't water-clutch in nether"). */
    public static boolean isUltrawarm(DimensionType dim) {
        return currentDimensionKey() == World.NETHER;
    }

    /** natural == the overworld (the only natural vanilla dimension; classifies OVERWORLD vs END). */
    public static boolean isNatural(DimensionType dim) {
        return currentDimensionKey() == World.OVERWORLD;
    }
}
