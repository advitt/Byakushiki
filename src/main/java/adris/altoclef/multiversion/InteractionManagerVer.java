package adris.altoclef.multiversion;

import adris.altoclef.eventbus.EventBus;
import adris.altoclef.eventbus.events.BlockInteractEvent;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;

public class InteractionManagerVer {

    public ActionResult interactItem(Object unusedController, PlayerEntity player, Hand hand) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null && ctx.input().tryUseItemRaw(hand)) {
            return ActionResult.SUCCESS;
        }
        return ActionResult.PASS;
    }

    public ActionResult interactBlock(Object unusedController, PlayerEntity player, Hand hand, BlockHitResult hitResult) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null && ctx.input().tryInteractBlockRaw(hitResult)) {
            EventBus.publish(new BlockInteractEvent(hitResult));
            return ActionResult.SUCCESS;
        }
        return ActionResult.PASS;
    }

    public static ActionResult interactEntity(PlayerEntity player, Entity entity, Hand hand) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            return ctx.input().tryInteractEntityRaw(entity, hand);
        }
        return ActionResult.PASS;
    }

    public static void stopUsingItem(PlayerEntity player) {
        if (player != null) {
            player.stopUsingItem();
        }
    }
}
