package adris.altoclef;

import adris.altoclef.chains.*;
import adris.altoclef.control.InputControls;
import adris.altoclef.control.PlayerExtraController;
import adris.altoclef.control.SlotHandler;
import adris.altoclef.eventbus.EventBus;
import adris.altoclef.eventbus.events.BlockBrokenEvent;
import adris.altoclef.multiversion.versionedfields.Blocks;
import adris.altoclef.settings.AltoClefSettings;
import adris.altoclef.tasksystem.Task;
import adris.altoclef.tasksystem.TaskMovementTrace;
import adris.altoclef.tasksystem.TaskRunner;
import adris.altoclef.trackers.*;
import adris.altoclef.trackers.storage.ContainerSubTracker;
import adris.altoclef.trackers.storage.ItemStorageTracker;
import adris.altoclef.util.helpers.StorageHelper;
import adris.altoclef.util.helpers.TungstenHelper;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.helpers.BlockPlaceHelper;
import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;

import java.util.*;

/**
 * Per-bot server-side AltoClef coordinator.
 * Each bot owns an independent AltoClef instance inside its {@link BotTungstenContext}.
 */
public class AltoClef {

    private static volatile AltoClef lastInstance;

    private final BotTungstenContext ctx;
    private final TaskRunner taskRunner;
    private final TrackerManager trackerManager;
    private final BotBehaviour botBehaviour;
    private final PlayerExtraController extraController;

    // Task chains
    private final UserTaskChain userTaskChain;
    private final FoodChain foodChain;
    private final MobDefenseChain mobDefenseChain;
    private final MLGBucketFallChain mlgBucketChain;
    private final WorldSurvivalChain worldSurvivalChain;

    // Trackers
    private final ItemStorageTracker storageTracker;
    private ContainerSubTracker containerSubTracker;
    private final EntityTracker entityTracker;
    private final BlockScanner blockScanner;
    private final SimpleChunkTracker chunkTracker;
    private final MiscBlockTracker miscBlockTracker;
    private final CraftingRecipeTracker craftingRecipeTracker;
    private final DamageTracker damageTracker;

    // Settings & input
    private Settings settings = new Settings();
    private final InputControls inputControls;
    private final SlotHandler slotHandler;

    // Pausing
    private boolean paused = false;
    private Task storedTask;

    // Task timeout
    private boolean _timeoutActive = false;
    private float _timeoutDuration = 60;
    private long _timeoutStartMs;

    private final List<Item> throwawayItems = new ArrayList<>();
    private final Set<Block> blocksToAvoidBreaking = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<Block> blocksToAvoidWalkingThrough = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean avoidUpdatingFallingBlocks = false;

    public AltoClef(BotTungstenContext ctx) {
        this.ctx = ctx;
        lastInstance = this;

        // Bind context during constructor so EventBus / AltoClefSettings register on THIS bot.
        TungstenRuntime.push(ctx);
        try {
            this.taskRunner = new TaskRunner(this);
            this.trackerManager = new TrackerManager(this);
            this.botBehaviour = new BotBehaviour(this);
            this.extraController = new PlayerExtraController(this);

            // Chains (order mirrors AltoClef's priority setup)
            this.userTaskChain = new UserTaskChain(taskRunner);
            this.mobDefenseChain = new MobDefenseChain(taskRunner);
            new PlayerInteractionFixChain(taskRunner);
            this.mlgBucketChain = new MLGBucketFallChain(taskRunner);
            new UnstuckChain(taskRunner);
            new PreEquipItemChain(taskRunner);
            this.worldSurvivalChain = new WorldSurvivalChain(taskRunner);
            this.foodChain = new FoodChain(taskRunner);

            // Trackers
            this.storageTracker = new ItemStorageTracker(this, trackerManager, container -> this.containerSubTracker = container);
            this.entityTracker = new EntityTracker(trackerManager);
            this.blockScanner = new BlockScanner(this);
            this.chunkTracker = new SimpleChunkTracker(this);
            this.miscBlockTracker = new MiscBlockTracker(this);
            this.craftingRecipeTracker = new CraftingRecipeTracker(trackerManager);
            this.damageTracker = new DamageTracker(trackerManager);

            // Controls
            this.inputControls = new InputControls();
            this.slotHandler = new SlotHandler(this);

            initializeProtectionDefaults();

            Settings.load(newSettings -> {
                this.settings = newSettings;
                applySettings();
            });
            // Ensure throwaways/protections exist even if Settings.load ran async/failed
            if (this.throwawayItems.isEmpty()) {
                applySettings();
            }

            EventBus.subscribe(BlockBrokenEvent.class, evt ->
                    this.worldSurvivalChain.onBlockBroken(this, evt.blockPos, evt.blockState, evt.player));
            EventBus.subscribe(adris.altoclef.eventbus.events.multiplayer.ProjectileEvent.class, evt ->
                    this.mobDefenseChain.onProjectileLaunched(this, evt.entity, evt.sticked));
            EventBus.subscribe(adris.altoclef.eventbus.events.multiplayer.ItemUseEvent.class, evt ->
                    this.mobDefenseChain.onPlayerItemUse(this, evt.entity, evt.released));

            TaskCatalogue.init();
            installPerBotHooks();
        } finally {
            TungstenRuntime.pop(ctx);
        }
    }

    private void initializeProtectionDefaults() {
        getExtraBaritoneSettings().canWalkOnEndPortal(false);
        avoidBreaking(Blocks.NETHER_PORTAL);
        getExtraBaritoneSettings().configurePlaceBucketButDontFall(true);
    }

    private void applySettings() {
        List<Item> placeableThrowaways = Arrays.stream(settings.getThrowawayItems(true))
                .filter(item -> item != Items.SOUL_SAND && item != Items.MAGMA_BLOCK
                        && item != Items.SAND && item != Items.GRAVEL)
                .toList();
        throwawayItems.clear();
        throwawayItems.addAll(List.of(
                Blocks.DIRT.asItem(),
                Blocks.COBBLESTONE.asItem(),
                Blocks.NETHERRACK.asItem(),
                Blocks.STONE.asItem()));
        throwawayItems.addAll(placeableThrowaways);

        getBehaviour().avoidBlockBreaking(blockPos -> settings.isPositionExplicitlyProtected(blockPos));
        getBehaviour().avoidBlockPlacing(blockPos -> settings.isPositionExplicitlyProtected(blockPos));
        getExtraBaritoneSettings().getForceSaveToolPredicates().add(
                (state, item) -> StorageHelper.shouldSaveStack(this, state.getBlock(), item));
    }

    private void installPerBotHooks() {
        ctx.equipToolHook = (pos, state) -> {
            try {
                if (getFoodChain().isTryingToEat()) return;
                Optional<adris.altoclef.util.slots.Slot> best = StorageHelper.getBestToolSlot(this, state);
                if (best.isEmpty()) return;
                adris.altoclef.util.slots.Slot current = adris.altoclef.util.slots.PlayerSlot.getEquipSlot();
                Item bestItem = StorageHelper.getItemStackInSlot(best.get()).getItem();
                if (StorageHelper.getItemStackInSlot(current).getItem() == bestItem) return;
                getSlotHandler().forceEquipItem(bestItem);
            } catch (Throwable ignored) {
            }
        };

        ctx.canUseScaffoldHook = stack -> !getBehaviour().isProtected(stack.getItem());

        ctx.equipBlockHook = () -> {
            try {
                if (getPlayer() == null) return;
                if (BlockPlaceHelper.isScaffold(getPlayer().getMainHandStack())) return;
                Item best = null;
                int bestRank = Integer.MAX_VALUE;
                for (ItemStack st : getItemStorage().getItemStacksPlayerInventory(false)) {
                    if (!BlockPlaceHelper.isScaffold(st)) continue;
                    int r = BlockPlaceHelper.scaffoldRank(st);
                    if (r < bestRank) {
                        bestRank = r;
                        best = st.getItem();
                    }
                }
                if (best != null) getSlotHandler().forceEquipItem(best);
            } catch (Throwable ignored) {
            }
        };

        ctx.canBreakHook = pos -> {
            try {
                return !getExtraBaritoneSettings().shouldAvoidBreaking(pos);
            } catch (Throwable t) {
                return true;
            }
        };

        ctx.canPlaceHook = pos -> {
            try {
                return !getExtraBaritoneSettings().shouldAvoidPlacingAt(pos);
            } catch (Throwable t) {
                return true;
            }
        };

        ctx.bestToolSpeedHook = state -> {
            try {
                var bestSlot = StorageHelper.getBestToolSlot(this, state);
                if (bestSlot.isEmpty()) return -1;
                ItemStack stack = StorageHelper.getItemStackInSlot(bestSlot.get());
                return adris.altoclef.util.helpers.ItemHelper.miningSpeedVsBlock(stack, state);
            } catch (Throwable t) {
                return -1;
            }
        };
    }

    /**
     * Driven once per server tick from {@link BotTungstenContext} inside {@link TungstenRuntime}.
     */
    public void onTickPre() {
        inputControls.onTickPre();
    }

    public void onTickChains() {
        storageTracker.setDirty();
        containerSubTracker.onServerTick();
        miscBlockTracker.tick();
        trackerManager.tick();
        blockScanner.tick();
        damageTracker.tick();
        MobDefenseChain.tickDamageLedger(this);
        adris.altoclef.control.Nav.tickOreVisibility();
        TungstenHelper.tickLockAnatomy();
        taskRunner.tick();
        adris.altoclef.util.helpers.LookHelper.updateWindMouseRotation(this);
    }

    public void onTickPost() {
        inputControls.onTickPost();
        TaskMovementTrace.tick();
    }

    public static AltoClef getInstance() {
        BotTungstenContext current = TungstenRuntime.currentOrNull();
        return current != null ? current.altoClef() : lastInstance;
    }

    public static boolean inGame() {
        BotTungstenContext current = TungstenRuntime.currentOrNull();
        return current != null && current.player() != null && current.world() != null;
    }

    public BotTungstenContext getContext() {
        return ctx;
    }

    public BotPlayerEntity getPlayer() {
        return ctx.player();
    }

    public ServerWorld getWorld() {
        return ctx.world();
    }

    public TaskRunner getTaskRunner() {
        return taskRunner;
    }

    public UserTaskChain getUserTaskChain() {
        return userTaskChain;
    }

    public BotBehaviour getBehaviour() {
        return botBehaviour;
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPaused(boolean pausing) {
        this.paused = pausing;
    }

    public void setStoredTask(Task currentTask) {
        this.storedTask = currentTask;
    }

    public Task getStoredTask() {
        return storedTask;
    }

    public void setTimeoutTaskFlag(boolean active) {
        _timeoutActive = active;
        _timeoutDuration = 60;
        _timeoutStartMs = System.currentTimeMillis();
    }

    public void setTimeoutTask(float seconds) {
        _timeoutActive = true;
        _timeoutDuration = seconds;
        _timeoutStartMs = System.currentTimeMillis();
    }

    public boolean checkAndClearTimeout() {
        if (!_timeoutActive) return false;
        float elapsed = (System.currentTimeMillis() - _timeoutStartMs) / 1000f;
        if (elapsed >= _timeoutDuration) {
            _timeoutActive = false;
            return true;
        }
        return false;
    }

    public ItemStorageTracker getItemStorage() {
        return storageTracker;
    }

    public EntityTracker getEntityTracker() {
        return entityTracker;
    }

    public CraftingRecipeTracker getCraftingRecipeTracker() {
        return craftingRecipeTracker;
    }

    public BlockScanner getBlockScanner() {
        return blockScanner;
    }

    public SimpleChunkTracker getChunkTracker() {
        return chunkTracker;
    }

    public MiscBlockTracker getMiscBlockTracker() {
        return miscBlockTracker;
    }

    public DamageTracker getDamageTracker() {
        return damageTracker;
    }

    public AltoClefSettings getExtraBaritoneSettings() {
        return ctx.altoClefSettings();
    }

    public Settings getModSettings() {
        return settings;
    }

    public SlotHandler getSlotHandler() {
        return slotHandler;
    }

    public PlayerExtraController getControllerExtras() {
        return extraController;
    }

    public InputControls getInputControls() {
        return inputControls;
    }

    public FoodChain getFoodChain() {
        return foodChain;
    }

    public MobDefenseChain getMobDefenseChain() {
        return mobDefenseChain;
    }

    public MLGBucketFallChain getMLGBucketChain() {
        return mlgBucketChain;
    }

    public void runUserTask(Task task) {
        runUserTask(task, () -> {});
    }

    public void runUserTask(Task task, Runnable onFinish) {
        userTaskChain.runTask(this, task, onFinish);
    }

    public void cancelUserTask() {
        userTaskChain.cancel(this);
    }

    public void stopTasks() {
        if (userTaskChain != null) {
            userTaskChain.cancel(this);
        }
        if (taskRunner.getCurrentTaskChain() != null) {
            taskRunner.getCurrentTaskChain().stop();
        }
        taskRunner.disable();
        inputControls.releaseAll();
        adris.altoclef.control.Nav.cancelAll();
    }

    public Task getCurrentTask() {
        if (userTaskChain != null) {
            return userTaskChain.getCurrentTask();
        }
        return null;
    }

    public boolean shouldAvoidBreaking(Block b) {
        return blocksToAvoidBreaking.contains(b);
    }

    public boolean shouldAvoidWalkingThrough(Block b) {
        return blocksToAvoidWalkingThrough.contains(b);
    }

    public boolean shouldAvoidUpdatingFallingBlocks() {
        return avoidUpdatingFallingBlocks;
    }

    public void avoidBreaking(Block... blocks) {
        blocksToAvoidBreaking.addAll(Arrays.asList(blocks));
    }

    public void allowBreaking(Block... blocks) {
        blocksToAvoidBreaking.removeAll(Arrays.asList(blocks));
    }

    public void avoidWalkingThrough(Block... blocks) {
        blocksToAvoidWalkingThrough.addAll(Arrays.asList(blocks));
    }

    public void allowWalkingThrough(Block... blocks) {
        blocksToAvoidWalkingThrough.removeAll(Arrays.asList(blocks));
    }

    public void setAvoidUpdatingFallingBlocks(boolean avoid) {
        avoidUpdatingFallingBlocks = avoid;
    }

    public List<Item> getThrowawayItems() {
        return throwawayItems;
    }

    public void log(String message) {
        Debug.logMessage(message);
    }

    public void logWarning(String message) {
        Debug.logWarning(message);
    }
}
