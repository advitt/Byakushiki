package adris.altoclef.util.time;

import adris.altoclef.AltoClef;
import adris.altoclef.Debug;
import kaptainwutax.tungsten.TungstenModDataContainer;
import net.minecraft.world.World;

// Simple timer using server world game ticks
public class TimerGame extends BaseTimer {

    private World lastWorld;

    public TimerGame(double intervalSeconds) {
        super(intervalSeconds);
    }

    private static double getTime(World world) {
        if (world == null) return 0;
        return (double) world.getTime() / 20.0;
    }

    @Override
    protected double currentTime() {
        if (!AltoClef.inGame()) {
            Debug.logError("Running game timer while not in game.");
            return 0;
        }
        World currentWorld = TungstenModDataContainer.getWorld();
        if (currentWorld != lastWorld) {
            if (lastWorld != null) {
                double prevTimeTotal = getTime(lastWorld);
                Debug.logInternal("(TimerGame: New world detected, offsetting by " + prevTimeTotal + " seconds)");
                setPrevTimeForce(getPrevTime() - prevTimeTotal);
            }
            lastWorld = currentWorld;
        }
        return getTime(currentWorld);
    }
}
