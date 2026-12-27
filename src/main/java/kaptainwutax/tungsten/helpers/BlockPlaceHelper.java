package kaptainwutax.tungsten.helpers;

import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.TungstenConfig;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.path.PlaceRules;
import kaptainwutax.tungsten.path.RouteHazards;
import kaptainwutax.tungsten.path.movements.Movement;
import kaptainwutax.tungsten.path.movements.MovementHelperB;
import kaptainwutax.tungsten.path.movements.Rotation;
import kaptainwutax.tungsten.path.movements.RotationHelper;
import kaptainwutax.tungsten.task.BlockPathWalker;
import kaptainwutax.tungsten.task.FastNavigator;
import kaptainwutax.tungsten.task.PillarTask;
import kaptainwutax.tungsten.util.WindMouseRotation;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CraftingTableBlock;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.TntBlock;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.BucketItem;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * Per-bot server placement rate gate & build queue.
 * Ported from unionclef BlockPlaceHelper for Fabric 1.21.1 server fake players.
 */
public final class BlockPlaceHelper {

    private BlockPlaceHelper() {}

    /** {@code rightClickSpeed}, Settings.java:375. */
    private static final int RIGHT_CLICK_SPEED = 4;
    /** {@code BASE_PLACE_DELAY}, BlockPlaceHelper.java:29 — the tick the place itself costs. */
    private static final int BASE_PLACE_DELAY = 1;

    private static final int AIM_TIMEOUT_TICKS = 60;
    private static final int IDLE_TIMEOUT_TICKS = 60;
    private static final int SCAN_LIMIT = 64;
    private static final int WALK_AFTER_TICKS = 10;
    private static final int MAX_WALK_ATTEMPTS = 4;
    private static final int WALK_TIMEOUT_TICKS = 600;

    private record Cell(BlockPos pos, String blockName) {}

    public static final class State {
        public int rightClickTimer;
        public final Deque<Cell> queue = new ArrayDeque<>();
        public final List<BlockPos> deferred = new ArrayList<>();
        public int placedFromQueue;
        public int alreadyFilled;
        public int idleTicks;
        public BlockPos walkingFor;
        public volatile boolean walkToBuild = true;
        public int walkTicks;
        public BlockPos lastWalkCell;
        public int walkAttempts;
        public String equipped;
        public BlockPos aimCell;
        public int aimTicks;
        public BlockPos scaffoldFor;
        public int scaffoldStandY;
        public volatile String walkDebug = "";
    }

    private static final State FALLBACK = new State();

    public static volatile int gatedByCooldown, gatedThrough;
    public static volatile int deferNoFace, deferTimeout, deferProtected;
    public static volatile int deferNoSupport;
    public static volatile int deferNoMaterial;
    public static volatile int walkStarted;
    public static volatile int buildWalkWalkerAtStop, buildWalkWalkerStopped;
    public static volatile String walkDebug = "";
    public static volatile int blockedByOwnBody;
    public static volatile int scaffoldsStarted;
    public static volatile int throwawayRestocked, throwawayRefused;

    private static State st() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.placeState() : FALLBACK;
    }

    /** Ticked once per bot tick: enforces the 4-tick place cadence and drains build queue work. */
    public static void tickCooldown() {
        State s = st();
        if (s.rightClickTimer > 0) {
            s.rightClickTimer--;
            return;
        }
        drainQueue(s);
    }

    /** True while the rate gate is closed — nothing may place this tick. */
    public static boolean onCooldown() {
        return st().rightClickTimer > 0;
    }

    /**
     * Place using the caller's REAL hit result, if the rate allows it.
     * Charges the cooldown even if the interaction fails, then delegates to server interaction.
     */
    public static boolean tryPlace(BlockHitResult hit) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null || hit == null) return false;
        State s = ctx.placeState();
        if (s.rightClickTimer > 0) {
            gatedByCooldown++;
            return false;
        }
        s.rightClickTimer = RIGHT_CLICK_SPEED - BASE_PLACE_DELAY;
        if (ctx.input().tryInteractBlockRaw(hit)) {
            gatedThrough++;
            return true;
        }
        for (Hand hand : Hand.values()) {
            if (ctx.player().getStackInHand(hand).getItem() instanceof BucketItem
                    && ctx.input().tryUseItemRaw(hand)) {
                return true;
            }
        }
        return false;
    }

    public static void enqueue(List<BlockPos> cells, String blockName) {
        State s = st();
        synchronized (s) {
            for (BlockPos p : cells) {
                s.queue.add(new Cell(p.toImmutable(), blockName));
            }
        }
    }

    public static void beginBatch(List<BlockPos> cells, String blockName) {
        clearQueue();
        resetCounters();
        enqueue(cells, blockName);
    }

    public static int queued() {
        State s = st();
        synchronized (s) {
            return s.queue.size();
        }
    }

    public static int placedFromQueue() {
        State s = st();
        synchronized (s) {
            return s.placedFromQueue;
        }
    }

    public static int alreadyFilled() {
        State s = st();
        synchronized (s) {
            return s.alreadyFilled;
        }
    }

    public static List<BlockPos> deferred() {
        State s = st();
        synchronized (s) {
            return new ArrayList<>(s.deferred);
        }
    }

    public static List<BlockPos> getDeferred() {
        return deferred();
    }

    public static boolean isBuildingFromQueue() {
        return queued() > 0;
    }

    public static boolean hasQueuedCell(BlockPos pos) {
        if (pos == null) return false;
        State s = st();
        synchronized (s) {
            for (Cell c : s.queue) {
                if (c.pos().equals(pos)) return true;
            }
            return false;
        }
    }

    public static void resetCounters() {
        State s = st();
        synchronized (s) {
            s.placedFromQueue = 0;
            s.alreadyFilled = 0;
            s.walkDebug = "";
            s.deferred.clear();
        }
        deferNoFace = 0;
        deferTimeout = 0;
        deferProtected = 0;
        deferNoSupport = 0;
        deferNoMaterial = 0;
        walkStarted = 0;
        blockedByOwnBody = 0;
        walkDebug = "";
    }

    public static void clearQueue() {
        State s = st();
        synchronized (s) {
            stopWalking(s, false);
            s.queue.clear();
            s.scaffoldFor = null;
            s.idleTicks = 0;
            s.walkingFor = null;
            s.walkTicks = 0;
            s.equipped = null;
            s.aimCell = null;
            s.aimTicks = 0;
        }
    }

    public static void clearBuildQueue() {
        clearQueue();
    }

    public static void setWalkToBuild(boolean on) {
        st().walkToBuild = on;
    }

    public static void setBuildWalking(boolean v) {
        setWalkToBuild(v);
    }

    public static boolean walkToBuild() {
        return st().walkToBuild;
    }

    private static void drainQueue(State s) {
        synchronized (s) {
            if (s.queue.isEmpty()) return;
            PlayerEntity player = TungstenModDataContainer.getPlayer();
            World world = TungstenModDataContainer.getWorld();
            if (player == null || world == null) return;

            if (PillarTask.isActive()) return;

            Vec3d eye = RotationHelper.playerHead(player);
            double reach = RotationHelper.blockReachDistance(player);
            Rotation current = RotationHelper.playerRotations(player);

            int scanned = 0;
            for (Iterator<Cell> it = s.queue.iterator(); it.hasNext() && scanned < SCAN_LIMIT; scanned++) {
                Cell cell = it.next();
                BlockPos target = cell.pos();

                if (!world.getBlockState(target).isReplaceable()) {
                    it.remove();
                    s.alreadyFilled++;
                    s.idleTicks = 0;
                    return;
                }
                if (!PlaceRules.canPlace(world, target)) {
                    it.remove();
                    deferProtected++;
                    s.deferred.add(target);
                    s.idleTicks = 0;
                    return;
                }
                BlockState wanted = wantedState(player, cell.blockName());
                if (!wanted.canPlaceAt(world, target)) {
                    it.remove();
                    s.deferred.add(target);
                    deferNoSupport++;
                    s.idleTicks = 0;
                    return;
                }
                if (!placementPlausible(world, target, wanted)) {
                    blockedByOwnBody++;
                    continue;
                }

                for (Direction dir : Direction.values()) {
                    BlockPos against = target.offset(dir);
                    if (!RealPlacement.canPlaceAgainst(world, against)) continue;
                    double faceX = (target.getX() + against.getX() + 1.0D) * 0.5D;
                    double faceY = (target.getY() + against.getY() + 0.5D) * 0.5D;
                    double faceZ = (target.getZ() + against.getZ() + 1.0D) * 0.5D;
                    Rotation place = RotationHelper.calcRotationFromVec3d(
                            eye, new Vec3d(faceX, faceY, faceZ), current);
                    HitResult res = RotationHelper.rayTraceTowards(player, place, reach);
                    if (!(res instanceof BlockHitResult bhr) || res.getType() != HitResult.Type.BLOCK) continue;
                    if (!bhr.getBlockPos().equals(against)
                            || !bhr.getBlockPos().offset(bhr.getSide()).equals(target)) {
                        continue;
                    }
                    if (!equipBlock(s, player, cell.blockName())) {
                        it.remove();
                        s.deferred.add(target);
                        deferNoMaterial++;
                        s.idleTicks = 0;
                        return;
                    }
                    stopWalking(s, true);
                    WindMouseRotation.get().setTarget(place.getYaw(), place.getPitch());
                    BlockHitResult hit = RealPlacement.readyToPlace(player, world, target);
                    if (hit == null) {
                        if (!target.equals(s.aimCell)) {
                            s.aimCell = target;
                            s.aimTicks = 0;
                        }
                        if (++s.aimTicks > AIM_TIMEOUT_TICKS) {
                            appendWalkDebug(s, "AIMTIMEOUT(" + target.toShortString() + ")@"
                                    + player.getBlockPos().toShortString() + " ");
                            it.remove();
                            s.deferred.add(target);
                            deferTimeout++;
                            s.aimCell = null;
                            s.idleTicks = 0;
                        }
                        return;
                    }
                    s.aimCell = null;
                    s.idleTicks = 0;
                    if (!tryPlace(hit)) return;
                    s.placedFromQueue++;
                    walkDone(s);
                    return;
                }
            }

            s.idleTicks++;
            if (!s.walkToBuild) {
                if (s.idleTicks > IDLE_TIMEOUT_TICKS) deferRest(s);
                return;
            }
            Cell headCell = s.queue.peek();
            if (headCell == null) return;
            BlockPos head = headCell.pos();

            BlockPos sideStand = placementStand(world, head, wantedState(player, headCell.blockName()));
            if (sideStand == null && standable(world, head)) {
                if (player.getBlockPos().equals(head)) {
                    if (!equipBlock(s, player, headCell.blockName())) {
                        s.queue.poll();
                        s.deferred.add(head);
                        deferNoMaterial++;
                        s.idleTicks = 0;
                        return;
                    }
                    stopWalking(s, true);
                    appendWalkDebug(s, "PILLAR(" + head.toShortString() + ") ");
                    PillarTask.startTo(head.getY() + 1, headCell.blockName(), head.getX(), head.getZ());
                    s.idleTicks = 0;
                    return;
                }
                if (s.walkingFor == null || !s.walkingFor.equals(head)) {
                    if (s.lastWalkCell != null && s.lastWalkCell.equals(head)) {
                        if (s.walkAttempts >= MAX_WALK_ATTEMPTS) {
                            appendWalkDebug(s, "PILLARUNREACHED(" + head.toShortString() + ")@"
                                    + player.getBlockPos().toShortString() + " ");
                            stopWalking(s, true);
                            s.queue.poll();
                            s.deferred.add(head);
                            deferNoFace++;
                            s.walkAttempts = 0;
                            s.lastWalkCell = null;
                            s.idleTicks = 0;
                            return;
                        }
                    } else {
                        s.walkAttempts = 0;
                    }
                    s.walkingFor = head;
                    s.walkTicks = 0;
                    walkStarted++;
                    s.lastWalkCell = head;
                    s.walkAttempts++;
                    appendWalkDebug(s, "[" + walkStarted + " pillarbase=" + head.toShortString()
                            + " from=" + player.getBlockPos().toShortString() + "] ");
                    FastNavigator.startExact(head);
                    return;
                }
            }

            if (s.walkingFor != null && s.walkingFor.equals(head)) {
                s.walkTicks++;
                if (!FastNavigator.isActive()) {
                    stopWalking(s, true);
                    return;
                }
                if (s.walkTicks > WALK_TIMEOUT_TICKS) {
                    appendWalkDebug(s, "TIMEOUT(" + head.toShortString() + ")@"
                            + player.getBlockPos().toShortString() + " ");
                    stopWalking(s, true);
                    s.queue.poll();
                    s.deferred.add(head);
                    deferNoFace++;
                }
                return;
            }

            boolean sameCellAsLastAttempt = s.lastWalkCell != null && s.lastWalkCell.equals(head);
            if (!sameCellAsLastAttempt) s.walkAttempts = 0;
            if (sameCellAsLastAttempt && s.walkAttempts >= MAX_WALK_ATTEMPTS) {
                appendWalkDebug(s, "EXHAUSTED(" + head.toShortString() + ")@"
                        + player.getBlockPos().toShortString() + " ");
                s.queue.poll();
                s.deferred.add(head);
                deferNoFace++;
                s.walkAttempts = 0;
                s.lastWalkCell = null;
                s.idleTicks = 0;
                return;
            }
            if (s.idleTicks <= WALK_AFTER_TICKS) return;
            BlockPos stand = placementStand(world, head, wantedState(player, headCell.blockName()));
            boolean walkedInVain = sameCellAsLastAttempt && s.walkAttempts >= 1;
            boolean preferScaffold = stand != null
                    && (stand.getY() > head.getY() || walkedInVain || head.equals(s.scaffoldFor))
                    && scaffoldBase(s, world, head) != null;
            if (preferScaffold) s.scaffoldFor = head;
            if (stand == null || preferScaffold) {
                BlockPos base = scaffoldBase(s, world, head);
                if (base != null) {
                    if (player.getBlockPos().equals(base)) {
                        stopWalking(s, true);
                        appendWalkDebug(s, "SCAFFOLD(" + base.toShortString() + ") ");
                        scaffoldsStarted++;
                        PillarTask.startTo(s.scaffoldStandY, null, base.getX(), base.getZ());
                        s.idleTicks = 0;
                        return;
                    }
                    if (s.walkingFor == null || !s.walkingFor.equals(base)) {
                        if (s.lastWalkCell != null && s.lastWalkCell.equals(base)
                                && s.walkAttempts >= MAX_WALK_ATTEMPTS) {
                            base = null;
                        } else {
                            if (s.lastWalkCell == null || !s.lastWalkCell.equals(base)) s.walkAttempts = 0;
                            s.walkingFor = base;
                            s.walkTicks = 0;
                            walkStarted++;
                            s.lastWalkCell = base;
                            s.walkAttempts++;
                            FastNavigator.startExact(base);
                            return;
                        }
                    }
                    if (base != null) {
                        s.walkTicks++;
                        if (!FastNavigator.isActive() || s.walkTicks > WALK_TIMEOUT_TICKS) {
                            stopWalking(s, true);
                        }
                        return;
                    }
                }
                appendWalkDebug(s, "NOSTAND(" + head.toShortString() + ") ");
                s.queue.poll();
                s.deferred.add(head);
                deferNoFace++;
                s.idleTicks = 0;
                return;
            }
            s.walkingFor = head;
            s.walkTicks = 0;
            walkStarted++;
            s.lastWalkCell = head;
            s.walkAttempts++;
            appendWalkDebug(s, "[" + walkStarted + " for=" + head.toShortString()
                    + " stand=" + stand.toShortString()
                    + " from=" + player.getBlockPos().toShortString() + "] ");
            FastNavigator.startExact(stand);
        }
    }

    private static void appendWalkDebug(State s, String msg) {
        if (s.walkDebug.length() < 700) {
            s.walkDebug += msg;
        }
        walkDebug = s.walkDebug;
    }

    private static void stopWalking(State s, boolean cancelNavigation) {
        if (s.walkingFor == null) return;
        boolean walkerRunning = BlockPathWalker.isNavigatorLeg();
        if (walkerRunning) buildWalkWalkerAtStop++;
        boolean stopWalker = TungstenConfig.get().buildWalkStopsWalker;
        if (cancelNavigation || stopWalker) FastNavigator.stop();
        if (stopWalker && walkerRunning) {
            BlockPathWalker.stop();
            buildWalkWalkerStopped++;
        }
        s.walkingFor = null;
        s.walkTicks = 0;
    }

    private static void walkDone(State s) {
        stopWalking(s, true);
        s.lastWalkCell = null;
        s.walkAttempts = 0;
    }

    private static void deferRest(State s) {
        stopWalking(s, false);
        for (Cell c : s.queue) {
            s.deferred.add(c.pos());
            deferNoFace++;
        }
        s.queue.clear();
        s.idleTicks = 0;
        s.walkingFor = null;
        s.walkTicks = 0;
    }

    private static boolean placementPlausible(World world, BlockPos pos, BlockState state) {
        if (state == null) return false;
        VoxelShape shape = state.getCollisionShape(world, pos);
        return shape.isEmpty()
                || world.doesNotIntersectEntities(null, shape.offset(pos.getX(), pos.getY(), pos.getZ()));
    }

    private static BlockState wantedState(PlayerEntity player, String blockName) {
        if (blockName != null && !blockName.isEmpty()) {
            String want = blockName.contains(":") ? blockName : "minecraft:" + blockName;
            Identifier id = Identifier.tryParse(want);
            if (id != null && Registries.BLOCK.containsId(id)) {
                return Registries.BLOCK.get(id).getDefaultState();
            }
        }
        if (player.getMainHandStack().getItem() instanceof BlockItem bi) {
            return bi.getBlock().getDefaultState();
        }
        return Blocks.STONE.getDefaultState();
    }

    private static BlockPos placementStand(WorldView world, BlockPos target, BlockState state) {
        boolean allowSameLevel = !world.getBlockState(target.up()).isAir();
        for (Direction facing : Movement.HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP) {
            BlockPos against = target.offset(facing);
            if (!RealPlacement.canPlaceAgainst(world, against)) continue;
            BlockPos stand = adjacentStand(world, target, against, allowSameLevel || facing == Direction.DOWN);
            if (stand != null) return stand;
        }
        BlockPos above = target.up();
        return standable(world, above) ? above : null;
    }

    private static BlockPos scaffoldBase(State s, WorldView world, BlockPos target) {
        boolean topFace = RealPlacement.canPlaceAgainst(world, target.down());
        boolean sideFace = false;
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (RealPlacement.canPlaceAgainst(world, target.offset(d))) sideFace = true;
        }
        List<BlockPos> stands = new ArrayList<>();
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (topFace) stands.add(target.offset(d).down());
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (sideFace) stands.add(target.offset(d));
        }
        for (BlockPos stand : stands) {
            if (!world.getBlockState(stand).isReplaceable() || !world.getBlockState(stand.up()).isReplaceable()) continue;
            if (!world.getBlockState(stand.up(2)).getCollisionShape(world, stand.up(2)).isEmpty()) continue;
            if (RouteHazards.hazard(world, stand)) continue;
            for (int depth = 1; depth <= 6; depth++) {
                BlockPos cell = stand.down(depth);
                if (!world.getBlockState(cell).isReplaceable()) {
                    BlockPos base = cell.up();
                    if (base.equals(stand)) break;
                    if (standable(world, base)) {
                        s.scaffoldStandY = stand.getY();
                        return base;
                    }
                    break;
                }
                if (!world.getFluidState(cell).isEmpty() && world.getFluidState(cell).isStill()) break;
            }
        }
        return null;
    }

    private static BlockPos adjacentStand(WorldView world, BlockPos target, BlockPos against, boolean allowSameLevel) {
        int[] levels = allowSameLevel ? new int[]{-1, 0, 1} : new int[]{0, 1};
        for (int dy : levels) {
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos stand = target.offset(d).up(dy);
                if (stand.equals(target) || stand.equals(against)) continue;
                if (stand.getY() < target.getY() - 1) continue;
                if (stand.up().equals(target)) continue;
                if (!standable(world, stand)) continue;
                return stand;
            }
        }
        return null;
    }

    public static BlockPos workStand(WorldView world, BlockPos target) {
        boolean allowSameLevel = !world.getBlockState(target.up()).isAir();
        BlockPos adj = adjacentStand(world, target, target, allowSameLevel);
        if (adj != null) return adj;
        return standable(world, target) ? target : null;
    }

    private static boolean standable(WorldView world, BlockPos feet) {
        return MovementHelperB.canWalkThrough(world, feet)
                && MovementHelperB.canWalkThrough(world, feet.up())
                && MovementHelperB.canWalkOn(world, feet.down());
    }

    public static boolean equipThrowaway(PlayerEntity player) {
        if (player == null) return false;
        State s = st();
        int best = -1, bestRank = Integer.MAX_VALUE;
        for (int i = 0; i < 9; i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (!isScaffold(st)) continue;
            int r = scaffoldRank(st);
            if (r < bestRank) { bestRank = r; best = i; }
        }
        ItemStack held = player.getMainHandStack();
        if (isScaffold(held) && scaffoldRank(held) <= bestRank) return true;
        if (best >= 0) {
            player.getInventory().selectedSlot = best;
            s.equipped = null;
            return true;
        }
        Runnable hook = TungstenModDataContainer.getEquipBlockHook();
        if (hook != null) {
            try {
                hook.run();
            } catch (Throwable ignored) {
            }
            if (isScaffold(player.getMainHandStack())) {
                throwawayRestocked++;
                s.equipped = null;
                return true;
            }
        }
        throwawayRefused++;
        return false;
    }

    public static boolean isScaffold(ItemStack st) {
        if (st == null || st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) return false;
        var policy = TungstenModDataContainer.getCanUseScaffoldHook();
        if (policy != null && !policy.test(st)) return false;
        Block b = bi.getBlock();
        if (b instanceof BlockEntityProvider
                || b instanceof FallingBlock
                || b instanceof CraftingTableBlock
                || b instanceof TntBlock
                || b instanceof LeavesBlock) {
            return false;
        }
        try {
            return Block.isShapeFullCube(b.getDefaultState().getCollisionShape(null, null));
        } catch (Exception e) {
            return false;
        }
    }

    public static int scaffoldRank(ItemStack st) {
        String id = Registries.ITEM.getId(st.getItem()).getPath();
        switch (id) {
            case "cobblestone", "cobbled_deepslate", "netherrack", "dirt", "coarse_dirt", "rooted_dirt",
                 "stone", "andesite", "diorite", "granite", "tuff", "deepslate", "end_stone",
                 "blackstone", "basalt", "mossy_cobblestone", "calcite", "dripstone_block", "mud",
                 "packed_mud", "moss_block", "podzol", "grass_block", "mycelium" -> { return 0; }
            default -> {}
        }
        if (id.endsWith("_planks")) return 1;
        if (id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem") || id.endsWith("_hyphae")) return 2;
        if (id.contains("ore") || id.endsWith("_block") || id.equals("obsidian") || id.equals("crying_obsidian")) return 5;
        return 3;
    }

    public static boolean equipNamedBlock(PlayerEntity player, String blockName) {
        return equipBlock(st(), player, blockName);
    }

    private static boolean equipBlock(State s, PlayerEntity player, String blockName) {
        if (player == null) return false;
        if (blockName != null && blockName.equals(s.equipped)
                && player.getMainHandStack().getItem() instanceof BlockItem) {
            return true;
        }
        if (blockName != null && !blockName.isEmpty()) {
            String want = blockName.contains(":") ? blockName : "minecraft:" + blockName;
            for (int i = 0; i < 9; i++) {
                ItemStack st = player.getInventory().getStack(i);
                if (st.isEmpty()) continue;
                if (Registries.ITEM.getId(st.getItem()).toString().equals(want)) {
                    player.getInventory().selectedSlot = i;
                    s.equipped = blockName;
                    return true;
                }
            }
        }
        if (player.getMainHandStack().getItem() instanceof BlockItem) return true;
        return false;
    }
}
