package dev.byakushiki.bot;

import com.mojang.authlib.GameProfile;
import dev.byakushiki.ByakushikiMod;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.api.BotCompanion;
import kaptainwutax.tungsten.path.movements.Movement;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.network.DisconnectionInfo;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTask;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.text.TranslatableTextContent;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.GameMode;

/**
 * Server-side fake player entity whose movement tick mirrors ClientPlayerEntity
 * so Tungsten physics simulation matches live server motion.
 */
public class BotPlayerEntity extends ServerPlayerEntity {
    private final BotInputController inputController = new BotInputController(this);
    private final BotTungstenContext tungstenContext = new BotTungstenContext(this);
    private Runnable startingPositionApplier = () -> {};
    private boolean despawning = false;

    private boolean botInSneakingPose;
    private float botMovementForward;
    private float botMovementSideways;

    public BotPlayerEntity(
            MinecraftServer server,
            ServerWorld world,
            GameProfile profile,
            SyncedClientOptions clientOptions
    ) {
        super(server, world, profile, clientOptions);
    }

    private final BotCompanion companion = new BotCompanion(this);
    public BotCompanion companion() { return companion; }

    private final BotAttention attention = new BotAttention(this);
    public BotAttention attention() { return attention; }

    private volatile int idleTicks;

    public int getIdleTicks() {
        return idleTicks;
    }

    public BotInputController getInputController() {
        return this.inputController;
    }

    public BotTungstenContext getTungstenContext() {
        return this.tungstenContext;
    }

    public void setStartingPosition(double x, double y, double z, float yaw, float pitch, GameMode gameMode) {
        this.startingPositionApplier = () -> {
            this.refreshPositionAndAngles(x, y, z, yaw, pitch);
            this.setHeadYaw(yaw);
            this.setBodyYaw(yaw);
            this.inputController.setLook(yaw, pitch);
            this.changeGameMode(gameMode);
        };
    }

    public void applyStartingPosition() {
        this.startingPositionApplier.run();
    }

    @Override
    public void tick() {
        if (this.despawning) {
            return;
        }
        if (this.getServer().getTicks() % 10 == 0) {
            this.networkHandler.syncWithPlayerPosition();
            this.getServerWorld().getChunkManager().updatePosition(this);
        }
        try {
            companion.tick();
            this.tungstenContext.tick(() -> {
                this.inputController.preTick();
                super.tick();
                this.playerTick();
                this.inputController.postTick();
                boolean resting = isOnGround() && !isTouchingWater() && !isClimbing() && !isUsingItem()
                        && !handSwinging && !isSneaking() && !hasVehicle() && !isSleeping() && isAlive()
                        && getVelocity().horizontalLengthSquared() < 0.0001 && !inputController.isMining()
                        && !tungstenContext.rotation().hasTarget() && !tungstenContext.isNavigating()
                        && attention.resting();
                idleTicks = resting ? idleTicks + 1 : 0;
            });
        } catch (Exception e) {
            ByakushikiMod.LOGGER.error("Error ticking bot {}", this.getName().getString(), e);
        }
    }

    @Override
    public void updateVelocity(float speed, Vec3d movementInput) {
        Float motionYaw = Movement.getMotionYaw();
        if (motionYaw == null) {
            super.updateVelocity(speed, movementInput);
            return;
        }
        float savedYaw = this.getYaw();
        float savedPitch = this.getPitch();
        Float motionPitch = Movement.getMotionPitch();
        this.setYaw(motionYaw);
        if (motionPitch != null) {
            this.setPitch(motionPitch);
        }
        try {
            super.updateVelocity(speed, movementInput);
        } finally {
            this.setYaw(savedYaw);
            this.setPitch(savedPitch);
        }
    }

    @Override
    public boolean isInSneakingPose() {
        return this.botInSneakingPose || super.isInSneakingPose();
    }

    @Override
    public void tickMovement() {
        boolean prevSneak = this.inputController.isSneak() || attention.crouching();
        this.setSneaking(prevSneak);

        this.botInSneakingPose = !this.getAbilities().flying
                && !this.isSwimming()
                && !this.hasVehicle()
                && this.canChangeIntoPose(EntityPose.CROUCHING)
                && (this.isSneaking() || (!this.isSleeping() && !this.canChangeIntoPose(EntityPose.STANDING)));

        float forward = getMovementMultiplier(this.inputController.isForward(), this.inputController.isBack());
        float sideways = getMovementMultiplier(this.inputController.isLeft(), this.inputController.isRight());

        float step = tungstenContext.stepSpeed();
        if (step > 0) {
            forward = Math.min(1, step);
            sideways = 0;
            if (step <= 1) setSprinting(false);
        }

        if (this.isInSneakingPose() || this.isCrawling()) {
            float sneakFactor = (float) this.getAttributeValue(EntityAttributes.PLAYER_SNEAKING_SPEED);
            forward *= sneakFactor;
            sideways *= sneakFactor;
        }
        if (this.isUsingItem() && !this.hasVehicle()) {
            forward *= 0.2F;
            sideways *= 0.2F;
        }

        this.botMovementForward = forward;
        this.botMovementSideways = sideways;

        if (!this.noClip) {
            double halfWidth = this.getWidth() * 0.35D;
            this.pushOutOfBlocksHorizontal(this.getX() - halfWidth, this.getZ() + halfWidth);
            this.pushOutOfBlocksHorizontal(this.getX() - halfWidth, this.getZ() - halfWidth);
            this.pushOutOfBlocksHorizontal(this.getX() + halfWidth, this.getZ() - halfWidth);
            this.pushOutOfBlocksHorizontal(this.getX() + halfWidth, this.getZ() + halfWidth);
        }

        boolean walking = this.isBotWalking(forward);
        boolean canStartSprint = this.canBotStartSprinting(walking);
        boolean grounded = this.hasVehicle() ? this.getVehicle().isOnGround() : this.isOnGround();
        boolean swimForward = this.isSubmergedInWater() && forward > 0 && !this.inputController.isSneak()
                && this.getAir() > 60 && !gettingAir && !this.tungstenContext.swimOutState().active;
        boolean wantSprint = this.inputController.isSprint() || swimForward || step > 1;

        if ((grounded || this.isSubmergedInWater()) && !prevSneak && canStartSprint && wantSprint) {
            this.setSprinting(true);
        }
        if ((!this.isTouchingWater() || this.isSubmergedInWater()) && canStartSprint && wantSprint) {
            this.setSprinting(true);
        }

        if (this.isSprinting()) {
            boolean stopReason = !this.hasBotForwardMovement(forward) || !this.canBotSprint();
            boolean collisionOrSurface = stopReason
                    || (this.horizontalCollision && !this.collidedSoftly)
                    || (this.isTouchingWater() && !this.isSubmergedInWater());
            if (this.isSwimming()) {
                if (stopReason || !this.isTouchingWater() || this.inputController.isSneak() || gettingAir) {
                    this.setSprinting(false);
                }
            } else if (collisionOrSurface) {
                this.setSprinting(false);
            }
        }

        super.tickMovement();
    }

    private boolean gettingAir;

    @Override
    protected void tickNewAi() {
        super.tickNewAi();
        this.sidewaysSpeed = this.botMovementSideways;
        this.forwardSpeed = this.botMovementForward;
        this.jumping = this.inputController.isJump();
        // The route walker holds jump for surface nodes. Let the eyes enter the
        // water to start vanilla sprint swimming, retaining jump at a bank.
        if (!this.isTouchingWater() || this.getAir() >= this.getMaxAir()) gettingAir = false;
        if (this.isTouchingWater() && !this.hasVehicle() && !this.inputController.isSneak()) {
            if (this.getAir() <= 60) gettingAir = true;
            if (gettingAir) this.jumping = this.isSubmergedInWater() || this.horizontalCollision;
            else if (this.botMovementForward > 0 && !this.horizontalCollision && !this.isOnGround()
                    && !this.tungstenContext.swimOutState().active
                    && this.getWorld().getFluidState(this.getBlockPos().down()).isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                this.jumping = false;
                // Dive from the surface using the same impulse as sneaking in water.
                if (!this.isSubmergedInWater() && !this.isSwimming() && this.getVelocity().y > -0.07)
                    this.knockDownwards();
            }
        }
    }

    private static float getMovementMultiplier(boolean positive, boolean negative) {
        if (positive == negative) {
            return 0.0F;
        }
        return positive ? 1.0F : -1.0F;
    }

    private boolean isBotWalking(float forward) {
        return this.isSubmergedInWater() ? this.hasBotForwardMovement(forward) : (double) forward >= 0.8D;
    }

    private boolean hasBotForwardMovement(float forward) {
        return forward > 1.0E-5F;
    }

    private boolean canBotSprint() {
        return this.hasVehicle()
                || (float) this.getHungerManager().getFoodLevel() > 6.0F
                || this.getAbilities().allowFlying;
    }

    private boolean canBotStartSprinting(boolean walking) {
        return !this.isSprinting()
                && walking
                && this.canBotSprint()
                && !this.isUsingItem()
                && !this.hasStatusEffect(StatusEffects.BLINDNESS)
                && (!this.hasVehicle() || (this.getVehicle().canSprintAsVehicle() && this.getVehicle().isLogicalSideForUpdatingMovement()))
                && !this.isFallFlying();
    }

    private void pushOutOfBlocksHorizontal(double x, double z) {
        BlockPos pos = BlockPos.ofFloored(x, this.getY(), z);
        if (!this.wouldCollideAtBlock(pos)) {
            return;
        }
        double localX = x - (double) pos.getX();
        double localZ = z - (double) pos.getZ();
        Direction bestDir = null;
        double minDist = Double.MAX_VALUE;
        Direction[] directions = new Direction[]{Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH};

        for (Direction dir : directions) {
            double coord = dir.getAxis().choose(localX, 0.0D, localZ);
            double dist = dir.getDirection() == Direction.AxisDirection.POSITIVE ? 1.0D - coord : coord;
            if (dist < minDist && !this.wouldCollideAtBlock(pos.offset(dir))) {
                minDist = dist;
                bestDir = dir;
            }
        }
        if (bestDir != null) {
            var vel = this.getVelocity();
            if (bestDir.getAxis() == Direction.Axis.X) {
                this.setVelocity(0.1D * (double) bestDir.getOffsetX(), vel.y, vel.z);
            } else {
                this.setVelocity(vel.x, vel.y, 0.1D * (double) bestDir.getOffsetZ());
            }
        }
    }

    private boolean wouldCollideAtBlock(BlockPos pos) {
        Box box = this.getBoundingBox();
        Box checkBox = new Box(
                pos.getX(), box.minY, pos.getZ(),
                pos.getX() + 1.0D, box.maxY, pos.getZ() + 1.0D
        ).contract(1.0E-7D);
        BlockState state = this.getWorld().getBlockState(pos);
        // Only escape suffocating blocks. A thin open door touches the cell,
        // but the player can stand beside its panel without being pushed back.
        if (!state.shouldSuffocate(this.getWorld(), pos)) {
            return false;
        }
        VoxelShape shape = state.getCollisionShape(this.getWorld(), pos);
        if (shape.isEmpty()) {
            return false;
        }
        return shape.offset(pos.getX(), pos.getY(), pos.getZ()).getBoundingBox().intersects(checkBox);
    }

    @Override
    public void onDeath(DamageSource damageSource) {
        this.tungstenContext.stopNavigation();
        this.inputController.abortMining();
        this.inputController.clearMovement();
        this.inputController.setTestMode(BotInputController.TestMoveMode.NONE);
        this.inputController.setTestActionMode(BotInputController.TestActionMode.NONE);
        this.dismountPassengersAndSelf();
        super.onDeath(damageSource);
        this.setHealth(20.0F);
        this.despawn(this.getDamageTracker().getDeathMessage());
    }

    public void despawn(Text reason) {
        if (this.despawning) {
            return;
        }
        this.despawning = true;
        this.tungstenContext.stopAllTasks();
        this.tungstenContext.shutdown();
        this.inputController.abortMining();
        this.inputController.clearMovement();
        this.dismountPassengersAndSelf();
        BotManager.unregister(this);

        if (reason.getContent() instanceof TranslatableTextContent text
                && "multiplayer.disconnect.duplicate_login".equals(text.getKey())) {
            this.networkHandler.onDisconnected(new DisconnectionInfo(reason));
            return;
        }

        MinecraftServer server = this.getServer();
        server.send(new ServerTask(server.getTicks(), () ->
                this.networkHandler.onDisconnected(new DisconnectionInfo(reason))));
    }

    /** Synchronous shutdown-safe despawn used during server stop / world save. */
    public void despawnImmediate(Text reason) {
        if (this.despawning) {
            return;
        }
        this.despawning = true;
        this.tungstenContext.stopAllTasks();
        this.tungstenContext.shutdown();
        this.inputController.abortMining();
        this.inputController.clearMovement();
        this.dismountPassengersAndSelf();
        BotManager.unregister(this);
        if (this.networkHandler != null) {
            this.networkHandler.onDisconnected(new DisconnectionInfo(reason));
        }
    }

    private void dismountPassengersAndSelf() {
        if (this.getVehicle() instanceof PlayerEntity) {
            this.stopRiding();
        }
        for (Entity passenger : this.getPassengerList()) {
            if (passenger instanceof PlayerEntity) {
                passenger.stopRiding();
            }
        }
    }

    @Override
    public String getIp() {
        return "127.0.0.1";
    }

    @Override
    public boolean allowsServerListing() {
        return true;
    }
}
