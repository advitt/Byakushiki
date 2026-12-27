package adris.altoclef.multiversion;

import net.minecraft.text.MutableText;
import net.minecraft.text.Text;

public class TextVer {


    @Pattern
    public static MutableText empty() {
        return Text.empty();
    }

    @Pattern
    public static MutableText literal(String str) {
        return Text.literal(str);
    }

}
