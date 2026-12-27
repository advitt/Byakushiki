package adris.altoclef.multiversion.recipemanager;

import net.minecraft.recipe.Recipe;
import net.minecraft.recipe.RecipeEntry;
import net.minecraft.util.Identifier;

public record WrappedRecipeEntry(Identifier id, Recipe<?> value) {

    public RecipeEntry<?> asRecipe() {
        return new RecipeEntry<Recipe<?>>(id, value);
    }

}
