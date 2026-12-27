package adris.altoclef.multiversion;

import net.minecraft.item.ItemStack;
import net.minecraft.recipe.CraftingRecipe;

public class CraftingRecipeVer {


    public static ItemStack getOutput(CraftingRecipe craftingRecipe) {
        return craftingRecipe.getResult(null);
    }

}
