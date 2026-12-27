package adris.altoclef.multiversion;

import net.minecraft.util.math.ColorHelper;

public class ColorHelperVer {
    public static int getAlpha(int color) {
        return ColorHelper.Argb.getAlpha(color);
    }
    public static int getRed(int color) {
        return ColorHelper.Argb.getRed(color);
    }
    public static int getGreen(int color) {
        return ColorHelper.Argb.getGreen(color);
    }
    public static int getBlue(int color) {
        return ColorHelper.Argb.getBlue(color);
    }
    public static int getArgb(int a, int r, int g, int b) {
        return ColorHelper.Argb.getArgb(a, r, g, b);
    }
}
