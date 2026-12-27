package adris.altoclef.control;

import adris.altoclef.AltoClef;
import adris.altoclef.eventbus.EventBus;
import adris.altoclef.eventbus.events.BlockBreakingCancelEvent;
import adris.altoclef.eventbus.events.BlockBreakingEvent;
import adris.altoclef.eventbus.events.BlockBrokenEvent;
import adris.altoclef.util.helpers.LookHelper;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.path.movements.Input;
import net.minecraft.entity.Entity;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;

public class PlayerExtraController {

    private final AltoClef mod;
    /** Wall-clock of the last block-breaking progress event; 0 until one arrives. */
    public static volatile long lastBreakProgressMs = 0L;

    private BlockPos blockBreakPos;
    private double blockBreakProgress;
    public static boolean IsPvpRotating;

    public PlayerExtraController(AltoClef mod) {
        this.mod = mod;

        EventBus.subscribe(BlockBreakingEvent.class, evt -> onBlockBreak(evt.blockPos, evt.progress));
        EventBus.subscribe(BlockBreakingCancelEvent.class, evt -> onBlockStopBreaking());
        EventBus.subscribe(BlockBrokenEvent.class, evt -> onBlockStopBreaking());
    }

    public long getLastBreakProgressMs() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx != null ? ctx.lastBreakProgressMs : lastBreakProgressMs;
    }

    private void onBlockBreak(BlockPos pos, double progress) {
        long now = System.currentTimeMillis();
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.lastBreakProgressMs = now;
        }
        lastBreakProgressMs = now;
        blockBreakPos = pos;
        blockBreakProgress = progress;
    }

    private void onBlockStopBreaking() {
        blockBreakPos = null;
        blockBreakProgress = 0;
    }

    public BlockPos getBreakingBlockPos() {
        return blockBreakPos;
    }

    public boolean isBreakingBlock() {
        return blockBreakPos != null;
    }

    public double getBreakingBlockProgress() {
        return blockBreakProgress;
    }

    public boolean inRange(Entity entity) {
        return LookHelper.canHitEntity(mod, entity);
    }

    public boolean attack(Entity entity, boolean doRotates) {
        LookHelper.smoothLook(mod, entity);
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        EntityHitResult ray = LookHelper.raycast(mod.getPlayer(), entity,
                mod.getPlayer().getAttributeValue(net.minecraft.entity.attribute.EntityAttributes.PLAYER_ENTITY_INTERACTION_RANGE));
        boolean attackable = (ray != null && ray.getEntity() != null && ray.getEntity().isAttackable())
                || (ctx != null && ctx.input().hasLineOfSight(entity) && mod.getPlayer().distanceTo(entity) <= 3.5);
        if (attackable) {
            if (!mod.getFoodChain().isTryingToEat()) {
                mod.getInputControls().release(Input.CLICK_RIGHT);
            }
            if (ctx != null) {
                boolean hit = ctx.input().tryAttack(entity, false);
                if (hit) {
                    mod.getDamageTracker().onClientMeleeAttack(entity);
                }
                return hit;
            }
            mod.getInputControls().tryPress(Input.CLICK_LEFT);
            mod.getDamageTracker().onClientMeleeAttack(entity);
            return true;
        }
        return false;
    }

    public boolean attack(Entity entity) {
        return this.attack(entity, false);
    }
}
