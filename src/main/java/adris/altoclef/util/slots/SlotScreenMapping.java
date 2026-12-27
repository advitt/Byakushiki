package adris.altoclef.util.slots;

import kaptainwutax.tungsten.TungstenModDataContainer;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.screen.*;
import org.apache.commons.lang3.NotImplementedException;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Predicate;

@SuppressWarnings("rawtypes")
public class SlotScreenMapping {

    // Order here matters as whoever returns "true" in the predicate first is picked.
    private static final List<SlotScreenMappingEntry> _classList = List.of(
            e(CraftingTableSlot.class, h -> h instanceof CraftingScreenHandler, CraftingTableSlot::new),
            e(FurnaceSlot.class, h -> h instanceof AbstractFurnaceScreenHandler, FurnaceSlot::new),
            e(SmokerSlot.class, h -> h instanceof AbstractFurnaceScreenHandler, SmokerSlot::new),
            e(BlastFurnaceSlot.class, h -> h instanceof AbstractFurnaceScreenHandler, BlastFurnaceSlot::new),
            e(SmithingTableSlot.class, h -> h instanceof SmithingScreenHandler, SmithingTableSlot::new),
            e(BrewingStandSlot.class, h -> h instanceof BrewingStandScreenHandler, BrewingStandSlot::new),
            e(ChestSlot.class, h -> h instanceof GenericContainerScreenHandler, ChestSlot::new),
            e(PlayerSlot.class, h -> true, PlayerSlot::new), // Order matters, leave this BEFORE the BACK!
            e(CursorSlot.class, h -> true, (slot, inv) -> CursorSlot.SLOT) // Order matters, leave this in the BACK!
    );

    private static ScreenHandler getCurrentHandler() {
        PlayerEntity player = TungstenModDataContainer.getPlayer();
        return player != null ? player.currentScreenHandler : null;
    }

    @SuppressWarnings("unchecked")
    public static boolean isScreenOpen(Class slotType) {
        ScreenHandler handler = getCurrentHandler();
        if (!_classList.isEmpty()) {
            for (SlotScreenMappingEntry entry : _classList) {
                if (slotType == entry.type || slotType.isAssignableFrom(entry.type)) {
                    return entry.inScreen.test(handler);
                }
            }
        }
        throw new NotImplementedException("Slot type class not registered in SlotScreenMapping: " + slotType + ". Please register! (current handler = " + handler + ")");
    }

    public static Slot getFromScreen(int slot, boolean inventory) {
        ScreenHandler handler = getCurrentHandler();
        if (!_classList.isEmpty()) {
            for (SlotScreenMappingEntry entry : _classList) {
                if (entry.inScreen.test(handler)) {
                    return entry.getSlot.apply(slot, inventory);
                }
            }
        }
        throw new NotImplementedException("We should never get here, _classList should be filled with a predicate that always returns true at the bottom (for PlayerSlot & CursorSlot)");
    }


    private static SlotScreenMappingEntry e(Class type, Predicate<ScreenHandler> inScreen, BiFunction<Integer, Boolean, Slot> getSlot) {
        return new SlotScreenMappingEntry(type, inScreen, getSlot);
    }

    static class SlotScreenMappingEntry {
        public Class type;
        public Predicate<ScreenHandler> inScreen;
        public BiFunction<Integer, Boolean, Slot> getSlot;

        public SlotScreenMappingEntry(Class type, Predicate<ScreenHandler> inScreen, BiFunction<Integer, Boolean, Slot> getSlot) {
            this.type = type;
            this.inScreen = inScreen;
            this.getSlot = getSlot;
        }
    }
}
