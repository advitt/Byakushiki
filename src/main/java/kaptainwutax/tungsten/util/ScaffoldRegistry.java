package kaptainwutax.tungsten.util;

import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Records the blocks tungsten NAVIGATION places as scaffolding — pillar-up blocks (to reach
 * a high goal) and bridge floor (to cross a gap). Per-bot via TungstenRuntime.
 */
public final class ScaffoldRegistry {

    public static final class State {
        private final Set<BlockPos> placed = new LinkedHashSet<>();

        public synchronized void record(BlockPos p) {
            if (p != null) placed.add(p.toImmutable());
        }

        public synchronized List<BlockPos> snapshotTopDown() {
            List<BlockPos> out = new ArrayList<>(placed);
            out.sort((a, b) -> Integer.compare(b.getY(), a.getY()));
            return out;
        }

        public synchronized int size() {
            return placed.size();
        }

        public synchronized void clear() {
            placed.clear();
        }

        public synchronized void remove(BlockPos p) {
            if (p != null) placed.remove(p.toImmutable());
        }
    }

    private static final State FALLBACK = new State();

    private ScaffoldRegistry() {}

    private static State st() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.scaffoldState() : FALLBACK;
    }

    public static void record(BlockPos p) {
        st().record(p);
    }

    /** Snapshot of scaffold blocks, HIGHEST Y first (mine top-down so removing a support
     *  doesn't strand the bot above the rest). */
    public static List<BlockPos> snapshotTopDown() {
        return st().snapshotTopDown();
    }

    public static int size() {
        return st().size();
    }

    public static void clear() {
        st().clear();
    }

    public static void remove(BlockPos p) {
        st().remove(p);
    }
}
