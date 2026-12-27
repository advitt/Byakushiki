package kaptainwutax.tungsten.combat;

import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.helpers.PlayerFit;
import kaptainwutax.tungsten.path.RouteHazards;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CampfireBlock;
import net.minecraft.block.CobwebBlock;
import net.minecraft.block.FireBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.TripwireBlock;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldView;

import java.util.*;

public final class CombatPathfinder {
    private static final int MAX_RADIUS = 25;
    private static final int MAX_NODES = 800;
    private static final int MAX_PARKOUR = 4;
    private static final int LETHAL_DROP = 20;

    public static volatile int cpCalls, cpExhausted, cpStub, cpCells, cpDistinct;
    public static volatile int gridDiagonalDropped;
    public static volatile int gridDiagonalExpanded, gridDiagonalUnturnable;
    public static volatile int gridCornerLethal = 0;
    public static volatile int gridCornerRefused = 0;
    public static volatile int cpLavaMarginKept = 0, cpLavaMarginDropped = 0;
    public static volatile int cpCliffMargin = 0;

    private static final ThreadLocal<Boolean> LAVA_MARGIN = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final int[][] HORIZONTAL = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    private static final int[][] SWIM_DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    private CombatPathfinder() {}

    public static List<BlockPos> findPath(BlockPos start, BlockPos goal, WorldView world) {
        LAVA_MARGIN.set(Boolean.TRUE);
        List<BlockPos> route;
        try {
            route = bfsPath(start, goal, world, true, false);
        } finally {
            LAVA_MARGIN.set(Boolean.FALSE);
        }
        boolean reachedWithMargin = route != null && !route.isEmpty()
                && route.get(route.size() - 1).isWithinDistance(goal, 1.5);
        if (reachedWithMargin) {
            cpLavaMarginKept++;
        } else {
            List<BlockPos> bare = bfsPath(start, goal, world, true, false);
            boolean bareReached = bare != null && !bare.isEmpty()
                    && bare.get(bare.size() - 1).isWithinDistance(goal, 1.5);
            if (bareReached || route == null || route.size() < 2) {
                cpLavaMarginDropped++;
                route = bare;
            } else {
                cpLavaMarginKept++;
            }
        }
        return TungstenConfig.get().gridRouteMatchesQueueMoves
                ? expandDiagonals(route, world) : route;
    }

    private static List<BlockPos> bfsPath(BlockPos start, BlockPos goal, WorldView world,
                                          boolean allowParkour, boolean cardinalOnly) {
        cpCalls++;
        if (start.equals(goal)) return Collections.emptyList();

        Queue<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
        queue.add(start);
        cameFrom.put(start, null);
        int explored = 0;
        boolean swimming = isLiquid(start, world) || isLiquid(start.up(), world);

        while (!queue.isEmpty() && explored < MAX_NODES) {
            BlockPos current = queue.poll();
            explored++;

            if (current.equals(goal) || current.isWithinDistance(goal, 1.5)) {
                return note(reconstructPath(cameFrom, current), explored);
            }

            for (BlockPos neighbor : getWalkableNeighbors(current, world, allowParkour, swimming, cardinalOnly)) {
                if (cameFrom.containsKey(neighbor)) continue;
                if (!start.isWithinDistance(neighbor, MAX_RADIUS)) continue;
                if (LAVA_MARGIN.get() && !neighbor.isWithinDistance(goal, 1.5) && lavaAdjacent(neighbor, world)) continue;
                cameFrom.put(neighbor, current);
                queue.add(neighbor);
            }
        }

        BlockPos closest = null;
        double closestDist = Double.MAX_VALUE;
        for (BlockPos p : cameFrom.keySet()) {
            double d = p.getSquaredDistance(goal);
            if (d < closestDist) {
                closestDist = d;
                closest = p;
            }
        }
        return note(closest != null ? reconstructPath(cameFrom, closest) : Collections.emptyList(), explored);
    }

    private static List<BlockPos> getWalkableNeighbors(BlockPos pos, WorldView world,
                                                       boolean allowParkour, boolean allowSwim,
                                                       boolean cardinalOnly) {
        List<BlockPos> result = new ArrayList<>();

        if (allowSwim) {
            for (int[] off : SWIM_DIRS) {
                BlockPos c = pos.add(off[0], off[1], off[2]);
                boolean swim = isLiquid(c, world)
                        && PlayerFit.bodyFits(world, c.getX() + 0.5, c.getY(), c.getZ() + 0.5);
                if (swim || (isWalkable(c, world) && !isHazard(c.down(), world))) {
                    result.add(c);
                }
            }
            return result;
        }

        for (int[] off : HORIZONTAL) {
            if (cardinalOnly && off[0] != 0 && off[1] != 0) continue;
            if (TungstenConfig.get().gridBfsRefusesCornerCut && off[0] != 0 && off[1] != 0) {
                BlockPos sideA = pos.add(off[0], 0, 0);
                BlockPos sideB = pos.add(0, 0, off[1]);
                if (!canPassThrough(sideA, world) || !canPassThrough(sideB, world)) {
                    gridCornerRefused++;
                    continue;
                }
                BlockPos.Mutable sc = new BlockPos.Mutable();
                if (RouteHazards.lethalColumn(world, sideA.getX(), pos.getY(), sideA.getZ(), sc)
                        || RouteHazards.lethalColumn(world, sideB.getX(), pos.getY(), sideB.getZ(), sc)) {
                    gridCornerLethal++;
                    continue;
                }
            }
            BlockPos candidate = pos.add(off[0], 0, off[1]);
            boolean flatWalk = isWalkable(candidate, world);
            if (flatWalk) {
                result.add(candidate);
            } else {
                BlockPos up = candidate.up();
                if (isWalkable(up, world) && canPassThrough(pos.up().up(), world)) result.add(up);
                BlockPos down = candidate.down();
                if (isWalkable(down, world) && canPassThrough(candidate, world)) result.add(down);
            }
            if (allowParkour && !flatWalk && off[0] * off[1] == 0) {
                addParkourNeighbors(result, pos, off, world);
            }
        }
        return result;
    }

    private static void addParkourNeighbors(List<BlockPos> result, BlockPos pos, int[] dir, WorldView world) {
        if (!canPassThrough(pos.up().up(), world)) return;
        for (int dist = 2; dist <= MAX_PARKOUR; dist++) {
            boolean flightClear = true;
            for (int s = 1; s < dist; s++) {
                BlockPos mid = pos.add(dir[0] * s, 0, dir[1] * s);
                if (!canPassThrough(mid, world) || !canPassThrough(mid.up(), world)) {
                    flightClear = false;
                    break;
                }
                if (RouteHazards.lethalColumn(world, mid.getX(), mid.getY(), mid.getZ(), new BlockPos.Mutable())) {
                    flightClear = false;
                    break;
                }
            }
            if (!flightClear) break;
            BlockPos flat = pos.add(dir[0] * dist, 0, dir[1] * dist);
            if (isWalkable(flat, world) && !result.contains(flat)) result.add(flat);
            if (dist <= 3) {
                BlockPos upLand = flat.up();
                if (isWalkable(upLand, world) && !result.contains(upLand)) result.add(upLand);
            }
        }
    }

    private static boolean lavaAdjacent(BlockPos feet, WorldView world) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos n = feet.add(dx, 0, dz), nd = n.down();
                var sn = world.getBlockState(n);
                var sd = world.getBlockState(nd);
                if (sn.getFluidState().isIn(FluidTags.LAVA) || sd.getFluidState().isIn(FluidTags.LAVA)) {
                    return true;
                }
                if (sn.getCollisionShape(world, n).isEmpty() && sd.getCollisionShape(world, nd).isEmpty()
                        && VoidDetector.fallHeight(Vec3d.ofBottomCenter(n), world) >= LETHAL_DROP) {
                    cpCliffMargin++;
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isLiquid(BlockPos pos, WorldView world) {
        return world.getBlockState(pos).getBlock() == Blocks.WATER
                || RouteHazards.swimmableLava(world, pos.getX(), pos.getY(), pos.getZ(), new BlockPos.Mutable());
    }

    private static List<BlockPos> reconstructPath(Map<BlockPos, BlockPos> cameFrom, BlockPos end) {
        List<BlockPos> path = new ArrayList<>();
        BlockPos current = end;
        while (current != null) {
            path.add(current);
            current = cameFrom.get(current);
        }
        Collections.reverse(path);
        return path;
    }

    private static List<BlockPos> note(List<BlockPos> path, int explored) {
        if (explored >= MAX_NODES) cpExhausted++;
        if (path.size() < 2) cpStub++;
        cpCells += path.size();
        cpDistinct += (int) path.stream().distinct().count();
        return path;
    }

    private static List<BlockPos> expandDiagonals(List<BlockPos> path, WorldView world) {
        if (path == null || path.size() < 2) return path;
        List<BlockPos> out = new ArrayList<>(path.size() * 2);
        out.add(path.get(0));
        for (int i = 1; i < path.size(); i++) {
            BlockPos a = path.get(i - 1), b = path.get(i);
            int dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
            if (a.getY() == b.getY() && dx != 0 && dz != 0) {
                BlockPos viaX = a.add(dx, 0, 0);
                BlockPos viaZ = a.add(0, 0, dz);
                BlockPos via = isWalkable(viaX, world) ? viaX
                        : (isWalkable(viaZ, world) ? viaZ : null);
                if (via == null) {
                    gridDiagonalUnturnable++;
                    out.add(b);
                    continue;
                }
                gridDiagonalExpanded++;
                out.add(via);
            }
            out.add(b);
        }
        return out;
    }

    public static boolean isWalkable(BlockPos feetPos, WorldView world) {
        BlockPos below = feetPos.down();
        if (!isSolid(below, world)) return false;
        if (isHazard(below, world)) return false;
        if (!canPassThrough(feetPos, world)) return false;
        if (isHazardOrSlow(feetPos, world)) return false;
        if (!canPassThrough(feetPos.up(), world)) return false;
        if (isHazardOrSlow(feetPos.up(), world)) return false;
        return true;
    }

    public static boolean isSolid(BlockPos pos, WorldView world) {
        return !world.getBlockState(pos).getCollisionShape(world, pos).isEmpty();
    }

    public static boolean canPassThrough(BlockPos pos, WorldView world) {
        return !RouteHazards.blocksBody(world.getBlockState(pos), world, pos);
    }

    public static boolean isHazard(BlockPos pos, WorldView world) {
        BlockState state = world.getBlockState(pos);
        Block block = state.getBlock();
        if (block == Blocks.LAVA && RouteHazards.swimmableLava(
                world, pos.getX(), pos.getY(), pos.getZ(), new BlockPos.Mutable())) return false;
        return block == Blocks.LAVA
                || block instanceof FireBlock
                || block == Blocks.MAGMA_BLOCK
                || block instanceof CampfireBlock
                || block == Blocks.CACTUS
                || block == Blocks.WITHER_ROSE
                || block instanceof SweetBerryBushBlock;
    }

    public static boolean isHazardOrSlow(BlockPos pos, WorldView world) {
        if (isHazard(pos, world)) return true;
        Block block = world.getBlockState(pos).getBlock();
        return block == Blocks.WATER
                || block instanceof CobwebBlock
                || block instanceof TripwireBlock
                || block == Blocks.SOUL_SAND
                || block == Blocks.HONEY_BLOCK
                || block == Blocks.POWDER_SNOW;
    }
}
