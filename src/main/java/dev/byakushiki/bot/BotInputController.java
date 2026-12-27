package dev.byakushiki.bot;

import adris.altoclef.eventbus.EventBus;
import adris.altoclef.eventbus.events.BlockBreakingCancelEvent;
import adris.altoclef.eventbus.events.BlockBreakingEvent;
import adris.altoclef.eventbus.events.BlockBrokenEvent;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;

/**
 * Holds virtual movement keys, look angles, block mining/placing, combat, and hotbar slot control.
 */
public class BotInputController {
    public enum TestMoveMode {
        NONE,
        WALK,
        SPRINT_JUMP,
        SNEAK,
        CIRCLE
    }

    public enum TestActionMode {
        NONE,
        MINE,
        PLACE,
        ATTACK
    }

    private final BotPlayerEntity bot;

    private boolean forward;
    private boolean back;
    private boolean left;
    private boolean right;
    private boolean jump;
    private boolean sneak;
    private boolean sprint;

    private float yaw;
    private float pitch;

    private TestMoveMode testMoveMode = TestMoveMode.NONE;
    private TestActionMode testActionMode = TestActionMode.NONE;

    @Nullable
    private BlockPos currentMiningPos;
    private float breakProgress;
    private int blockHitDelay;
    private int itemUseCooldown;

    public BotInputController(BotPlayerEntity bot) {
        this.bot = bot;
    }

    public void setMovement(
            boolean forward,
            boolean back,
            boolean left,
            boolean right,
            boolean jump,
            boolean sneak,
            boolean sprint
    ) {
        this.forward = forward;
        this.back = back;
        this.left = left;
        this.right = right;
        this.jump = jump;
        this.sneak = sneak;
        this.sprint = sprint;
    }

    public void setLook(float yaw, float pitch) {
        this.yaw = MathHelper.wrapDegrees(yaw);
        this.pitch = MathHelper.clamp(pitch, -90.0F, 90.0F);
    }

    public void lookAt(Vec3d target) {
        Vec3d eye = this.bot.getEyePos();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float targetYaw = (float) (MathHelper.atan2(dz, dx) * (180.0D / Math.PI)) - 90.0F;
        float targetPitch = (float) (-(MathHelper.atan2(dy, horiz) * (180.0D / Math.PI)));
        this.setLook(targetYaw, targetPitch);
    }

    public void setForward(boolean v) { this.forward = v; }
    public void setBack(boolean v) { this.back = v; }
    public void setLeft(boolean v) { this.left = v; }
    public void setRight(boolean v) { this.right = v; }
    public void setJump(boolean v) { this.jump = v; }
    public void setSneak(boolean v) { this.sneak = v; }
    public void setSprint(boolean v) { this.sprint = v; }

    public boolean isAnyMovementPressed() {
        return this.forward || this.back || this.left || this.right || this.jump;
    }

    public ActionResult tryInteractEntityRaw(net.minecraft.entity.Entity entity, Hand hand) {
        if (entity == null || !entity.isAlive()) {
            return ActionResult.PASS;
        }
        ActionResult res = this.bot.interact(entity, hand);
        if (res.isAccepted()) {
            this.bot.swingHand(hand);
        }
        return res;
    }

    public void stopUsingItemRaw() {
        this.bot.stopUsingItem();
    }

    public void clearMovement() {
        this.forward = false;
        this.back = false;
        this.left = false;
        this.right = false;
        this.jump = false;
        this.sneak = false;
        this.sprint = false;
    }

    public void setTestMode(TestMoveMode mode) {
        this.testMoveMode = mode;
        this.clearMovement();
        switch (mode) {
            case WALK -> this.forward = true;
            case SPRINT_JUMP -> {
                this.forward = true;
                this.sprint = true;
                this.jump = true;
            }
            case SNEAK -> {
                this.forward = true;
                this.sneak = true;
            }
            case CIRCLE -> {
                this.forward = true;
                this.sprint = true;
            }
            case NONE -> {}
        }
    }

    public void setTestActionMode(TestActionMode mode) {
        if (this.testActionMode == TestActionMode.MINE && mode != TestActionMode.MINE) {
            this.abortMining();
        }
        this.testActionMode = mode;
    }

    public TestMoveMode getTestMode() {
        return this.testMoveMode;
    }

    public TestActionMode getTestActionMode() {
        return this.testActionMode;
    }

    public void selectSlot(int slot) {
        this.bot.getInventory().selectedSlot = MathHelper.clamp(slot, 0, 8);
    }

    public int dropItem(net.minecraft.item.Item item, int count, boolean wholeStack) {
        var inventory = bot.getInventory();
        int available = 0;
        int first = -1;
        for (int i = 0; i < inventory.main.size(); i++) {
            int slot = (inventory.selectedSlot + i) % inventory.main.size();
            var stack = inventory.getStack(slot);
            if (!stack.isOf(item)) continue;
            if (first < 0) first = slot;
            available += stack.getCount();
        }
        if (first < 0 || count < 1 || count > available) throw new IllegalArgumentException("not-enough-items");
        if (wholeStack) return drop(first, true);
        int dropped = 0;
        for (int i = 0; i < inventory.main.size() && dropped < count; i++) {
            int slot = (first + i) % inventory.main.size();
            while (inventory.getStack(slot).isOf(item) && dropped < count) {
                int moved = drop(slot, inventory.getStack(slot).getCount() <= count - dropped);
                if (moved <= 0) return dropped;
                dropped += moved;
            }
        }
        return dropped;
    }

    /** Vanilla Q / Ctrl+Q. Inventory indices 0..8 are hotbar, 9..35 are storage. */
    public int drop(int slot, boolean wholeStack) {
        var inventory = bot.getInventory();
        if (slot == -1) slot = inventory.selectedSlot;
        if (slot < 0 || slot >= inventory.main.size()) throw new IllegalArgumentException("invalid-slot");
        var screen = bot.playerScreenHandler;
        if (bot.currentScreenHandler != screen || !screen.getCursorStack().isEmpty()
                || !bot.isAlive() || bot.isSpectator()) throw new IllegalArgumentException("inventory-busy");
        int before = inventory.getStack(slot).getCount();
        if (before == 0) throw new IllegalArgumentException("empty-slot");
        int windowSlot = slot < 9 ? slot + 36 : slot;
        screen.onSlotClick(windowSlot, wholeStack ? 1 : 0, net.minecraft.screen.slot.SlotActionType.THROW, bot);
        screen.sendContentUpdates();
        return before - inventory.getStack(slot).getCount();
    }

    /**
     * Called once per server tick before entity movement so look and test inputs apply on time.
     */
    public void preTick() {
        if (this.testMoveMode == TestMoveMode.CIRCLE) {
            this.yaw = MathHelper.wrapDegrees(this.yaw + 6.0F);
        }
        this.bot.setYaw(this.yaw);
        this.bot.setPitch(this.pitch);
        this.bot.setHeadYaw(this.yaw);
    }

    /**
     * Called once per server tick after movement/playerTick to run action cooldowns and test actions.
     */
    public void postTick() {
        if (this.itemUseCooldown > 0) {
            this.itemUseCooldown--;
        }
        switch (this.testActionMode) {
            case MINE -> this.tickTestMine();
            case PLACE -> this.tickTestPlace();
            case ATTACK -> this.tickTestAttack();
            case NONE -> {}
        }
    }

    public HitResult raycastBlock(double maxDistance) {
        Vec3d eye = this.bot.getEyePos();
        Vec3d dir = Vec3d.fromPolar(this.pitch, this.yaw);
        Vec3d end = eye.add(dir.multiply(maxDistance));
        return this.bot.getWorld().raycast(new RaycastContext(
                eye,
                end,
                RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE,
                this.bot
        ));
    }

    @Nullable
    public EntityHitResult raycastEntity(double maxDistance) {
        Vec3d eye = this.bot.getEyePos();
        Vec3d dir = Vec3d.fromPolar(this.pitch, this.yaw);
        Vec3d end = eye.add(dir.multiply(maxDistance));
        Box searchBox = this.bot.getBoundingBox().stretch(dir.multiply(maxDistance)).expand(1.0D);
        return ProjectileUtil.raycast(
                this.bot,
                eye,
                end,
                searchBox,
                entity -> !entity.isSpectator() && entity.canHit() && entity.isAttackable(),
                maxDistance * maxDistance
        );
    }

    /**
     * Advances survival/creative block breaking for one tick on the given block & face.
     *
     * @return true if the block was broken this tick
     */
    public boolean mineBlockTick(BlockPos pos, Direction side) {
        if (this.blockHitDelay > 0) {
            this.blockHitDelay--;
            return false;
        }
        ServerWorld world = this.bot.getServerWorld();
        if (this.bot.isBlockBreakingRestricted(world, pos, this.bot.interactionManager.getGameMode())) {
            return false;
        }
        if (!this.bot.canInteractWithBlockAt(pos, 1.0D)) {
            this.abortMining();
            return false;
        }

        BlockState state = world.getBlockState(pos);
        if (state.isAir()) {
            this.abortMining();
            return false;
        }

        if (this.bot.interactionManager.isCreative()) {
            this.bot.interactionManager.processBlockBreakingAction(
                    pos,
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK,
                    side,
                    world.getTopY(),
                    -1
            );
            this.blockHitDelay = 5;
            this.bot.updateLastActionTime();
            this.bot.swingHand(Hand.MAIN_HAND, true);
            return true;
        }

        if (this.currentMiningPos == null || !this.currentMiningPos.equals(pos)) {
            if (this.currentMiningPos != null) {
                world.setBlockBreakingInfo(this.bot.getId(), this.currentMiningPos, -1);
                this.bot.interactionManager.processBlockBreakingAction(
                        this.currentMiningPos,
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK,
                        side,
                        world.getTopY(),
                        -1
                );
            }
            this.currentMiningPos = pos.toImmutable();
            this.breakProgress = 0.0F;
            this.bot.interactionManager.processBlockBreakingAction(
                    pos,
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK,
                    side,
                    world.getTopY(),
                    -1
            );
            this.bot.updateLastActionTime();
            this.bot.swingHand(Hand.MAIN_HAND, true);

            if (world.getBlockState(pos).isAir()) {
                this.currentMiningPos = null;
                this.breakProgress = 0.0F;
                BlockBrokenEvent brokenEvt = new BlockBrokenEvent();
                brokenEvt.blockPos = pos;
                brokenEvt.blockState = state;
                brokenEvt.player = this.bot;
                EventBus.publish(brokenEvt);
                return true;
            }
            EventBus.publish(new BlockBreakingEvent(pos, this.breakProgress));
            return false;
        }

        this.breakProgress += state.calcBlockBreakingDelta(this.bot, world, pos);
        this.bot.updateLastActionTime();
        this.bot.swingHand(Hand.MAIN_HAND, true);

        if (this.breakProgress >= 1.0F) {
            world.setBlockBreakingInfo(this.bot.getId(), pos, -1);
            this.bot.interactionManager.processBlockBreakingAction(
                    pos,
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK,
                    side,
                    world.getTopY(),
                    -1
            );
            this.currentMiningPos = null;
            this.breakProgress = 0.0F;
            this.blockHitDelay = 5;
            boolean broken = world.getBlockState(pos).isAir();
            if (broken) {
                BlockBrokenEvent brokenEvt = new BlockBrokenEvent();
                brokenEvt.blockPos = pos;
                brokenEvt.blockState = state;
                brokenEvt.player = this.bot;
                EventBus.publish(brokenEvt);
            } else {
                EventBus.publish(new BlockBreakingCancelEvent());
            }
            return broken;
        }

        world.setBlockBreakingInfo(this.bot.getId(), pos, (int) (this.breakProgress * 10.0F));
        EventBus.publish(new BlockBreakingEvent(pos, this.breakProgress));
        return false;
    }

    public void abortMining() {
        if (this.currentMiningPos == null) {
            return;
        }
        ServerWorld world = this.bot.getServerWorld();
        world.setBlockBreakingInfo(this.bot.getId(), this.currentMiningPos, -1);
        this.bot.interactionManager.processBlockBreakingAction(
                this.currentMiningPos,
                PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK,
                Direction.DOWN,
                world.getTopY(),
                -1
        );
        this.currentMiningPos = null;
        this.breakProgress = 0.0F;
        EventBus.publish(new BlockBreakingCancelEvent());
    }

    public boolean tryInteractBlock(BlockHitResult hit) {
        if (this.itemUseCooldown > 0) {
            return false;
        }
        if (this.tryInteractBlockRaw(hit)) {
            this.itemUseCooldown = 4;
            return true;
        }
        return false;
    }

    /**
     * Interacts with a block face without touching BotInputController's standalone cooldown,
     * used when BlockPlaceHelper owns the per-bot right-click rate gate.
     */
    public boolean tryInteractBlockRaw(BlockHitResult hit) {
        ServerWorld world = this.bot.getServerWorld();
        BlockPos pos = hit.getBlockPos();
        if (!this.bot.canInteractWithBlockAt(pos, 1.0D) || !world.canPlayerModifyAt(this.bot, pos)) {
            return false;
        }
        for (Hand hand : Hand.values()) {
            ItemStack stack = this.bot.getStackInHand(hand);
            ActionResult result = this.bot.interactionManager.interactBlock(this.bot, world, stack, hand, hit);
            if (result.isAccepted()) {
                this.bot.updateLastActionTime();
                // On the server, ActionResult.success(world.isClient) returns CONSUME whose shouldSwingHand() is false.
                this.bot.swingHand(hand, true);
                return true;
            }
        }
        return false;
    }

    public boolean tryUseItem(Hand hand) {
        if (this.itemUseCooldown > 0) {
            return false;
        }
        if (this.tryUseItemRaw(hand)) {
            this.itemUseCooldown = 4;
            return true;
        }
        return false;
    }

    public boolean tryUseItemRaw(Hand hand) {
        ServerWorld world = this.bot.getServerWorld();
        ItemStack stack = this.bot.getStackInHand(hand);
        ActionResult result = this.bot.interactionManager.interactItem(this.bot, world, stack, hand);
        if (result.isAccepted()) {
            this.bot.updateLastActionTime();
            this.bot.swingHand(hand, true);
            return true;
        }
        return false;
    }

    public boolean hasLineOfSight(Entity target) {
        Vec3d eye = this.bot.getEyePos();
        Box box = target.getBoundingBox();
        Vec3d[] samplePoints = new Vec3d[]{
                target.getEyePos(),
                box.getCenter(),
                new Vec3d(target.getX(), box.minY + 0.2D, target.getZ())
        };
        for (Vec3d point : samplePoints) {
            HitResult hit = this.bot.getWorld().raycast(new RaycastContext(
                    eye,
                    point,
                    RaycastContext.ShapeType.COLLIDER,
                    RaycastContext.FluidHandling.NONE,
                    this.bot
            ));
            if (hit.getType() == HitResult.Type.MISS) {
                return true;
            }
        }
        return false;
    }

    public boolean tryAttack(Entity target, boolean requireFullCooldown) {
        if (target == null || target == this.bot || !target.isAlive() || target.isSpectator() || !target.isAttackable()) {
            return false;
        }
        if (!this.bot.canInteractWithEntity(target, 0.0D) || !this.hasLineOfSight(target)) {
            return false;
        }
        if (requireFullCooldown && this.bot.getAttackCooldownProgress(0.5F) < 1.0F) {
            return false;
        }
        this.bot.attack(target);
        this.bot.swingHand(Hand.MAIN_HAND, true);
        this.bot.resetLastAttackedTicks();
        this.bot.updateLastActionTime();
        return true;
    }

    private void tickTestMine() {
        HitResult hit = this.raycastBlock(this.bot.getBlockInteractionRange());
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            this.mineBlockTick(blockHit.getBlockPos(), blockHit.getSide());
        } else {
            this.abortMining();
        }
    }

    private void tickTestPlace() {
        HitResult hit = this.raycastBlock(this.bot.getBlockInteractionRange());
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            this.tryInteractBlock(blockHit);
        }
    }

    private void tickTestAttack() {
        double reach = this.bot.getEntityInteractionRange();
        Box searchBox = this.bot.getBoundingBox().expand(reach);
        List<MobEntity> mobs = this.bot.getWorld().getEntitiesByClass(
                MobEntity.class,
                searchBox,
                mob -> mob.isAlive()
                        && mob.isAttackable()
                        && this.bot.canInteractWithEntity(mob, 0.0D)
                        && this.hasLineOfSight(mob)
        );
        LivingEntity nearest = mobs.stream()
                .min(Comparator.comparingDouble(m -> m.squaredDistanceTo(this.bot)))
                .orElse(null);
        if (nearest != null) {
            this.lookAt(nearest.getEyePos());
            this.tryAttack(nearest, true);
        }
    }

    public boolean isForward() {
        return this.forward;
    }

    public boolean isBack() {
        return this.back;
    }

    public boolean isLeft() {
        return this.left;
    }

    public boolean isRight() {
        return this.right;
    }

    public boolean isJump() {
        return this.jump;
    }

    public boolean isSneak() {
        return this.sneak;
    }

    public boolean isSprint() {
        return this.sprint;
    }

    public boolean isMining() {
        return this.currentMiningPos != null;
    }

    public float getYaw() {
        return this.yaw;
    }

    public float getPitch() {
        return this.pitch;
    }
}
