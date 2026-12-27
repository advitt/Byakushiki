package adris.altoclef.control;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import kaptainwutax.tungsten.TungstenModDataContainer;
import kaptainwutax.tungsten.path.movements.Input;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Server-side input adapter mapping AltoClef's key actions onto the active bot's BotInputController.
 */
@SuppressWarnings("UnnecessaryDefault")
public class InputControls {

    private final Queue<Input> toUnpress = new ArrayDeque<>();
    private final Set<Input> _waitForRelease = new HashSet<>();
    private boolean leftHeld = false;
    private boolean rightHeld = false;
    private boolean leftPulse = false;
    private boolean rightPulse = false;

    public static final Map<String, Integer> waterKeyHolders =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public static String waterKeyHolders() {
        synchronized (waterKeyHolders) {
            return waterKeyHolders.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .limit(6)
                    .map(e -> e.getKey() + "x" + e.getValue())
                    .reduce((a, b) -> a + " " + b).orElse("(none)");
        }
    }

    public static final Map<String, Integer> forwardStealers =
            Collections.synchronizedMap(new LinkedHashMap<>());
    public static final Map<String, Integer> attackStealers =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public static void clearForwardStealers() {
        synchronized (forwardStealers) {
            forwardStealers.clear();
        }
    }

    public static void clearAttackStealers() {
        synchronized (attackStealers) {
            attackStealers.clear();
        }
    }

    public static String attackStealers() {
        synchronized (attackStealers) {
            return attackStealers.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .limit(5)
                    .map(e -> e.getKey() + "x" + e.getValue())
                    .reduce((a, b) -> a + " " + b).orElse("(none)");
        }
    }

    public static String forwardStealers() {
        synchronized (forwardStealers) {
            return forwardStealers.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .limit(5)
                    .map(e -> e.getKey() + "x" + e.getValue())
                    .reduce((a, b) -> a + " " + b).orElse("(none)");
        }
    }

    private static BotInputController ic() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        return ctx == null ? null : ctx.input();
    }

    private void setKey(Input input, boolean pressed) {
        BotInputController controller = ic();
        if (controller == null) return;
        switch (input) {
            case MOVE_FORWARD -> controller.setForward(pressed);
            case MOVE_BACK -> controller.setBack(pressed);
            case MOVE_LEFT -> controller.setLeft(pressed);
            case MOVE_RIGHT -> controller.setRight(pressed);
            case JUMP -> controller.setJump(pressed);
            case SNEAK -> controller.setSneak(pressed);
            case SPRINT -> controller.setSprint(pressed);
            case CLICK_LEFT -> {
                if (!pressed && leftHeld) {
                    var exec = TungstenModDataContainer.getExecutor();
                    if (exec == null || !exec.isMiningNow()) {
                        controller.abortMining();
                    }
                }
                leftHeld = pressed;
            }
            case CLICK_RIGHT -> {
                if (!pressed && rightHeld) {
                    BotTungstenContext ctx = TungstenRuntime.currentOrNull();
                    if (ctx != null && ctx.player().isUsingItem()) {
                        ctx.player().stopUsingItem();
                    }
                }
                rightHeld = pressed;
            }
            default -> throw new IllegalArgumentException("Invalid key input/not accounted for: " + input);
        }
    }

    public void tryPress(Input input) {
        if (_waitForRelease.contains(input)) {
            return;
        }
        setKey(input, true);
        if (input == Input.CLICK_LEFT) {
            leftPulse = true;
        } else if (input == Input.CLICK_RIGHT) {
            rightPulse = true;
        }
        toUnpress.add(input);
        _waitForRelease.add(input);
    }

    public void hold(Input input) {
        setKey(input, true);
    }

    public void release(Input input) {
        setKey(input, false);
    }

    public void releaseAll() {
        for (Input input : Input.values()) {
            release(input);
        }
        toUnpress.clear();
        leftPulse = false;
        rightPulse = false;
    }

    public boolean isHeldDown(Input input) {
        BotInputController controller = ic();
        if (controller == null) return false;
        return switch (input) {
            case MOVE_FORWARD -> controller.isForward();
            case MOVE_BACK -> controller.isBack();
            case MOVE_LEFT -> controller.isLeft();
            case MOVE_RIGHT -> controller.isRight();
            case JUMP -> controller.isJump();
            case SNEAK -> controller.isSneak();
            case SPRINT -> controller.isSprint();
            case CLICK_LEFT -> leftHeld || controller.isMining();
            case CLICK_RIGHT -> rightHeld;
            default -> false;
        };
    }

    public void forceLook(float yaw, float pitch) {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            ctx.rotation().clearTarget();
            ctx.input().setLook(yaw, pitch);
            ctx.player().setYaw(yaw);
            ctx.player().setPitch(pitch);
            ctx.player().setHeadYaw(yaw);
        }
    }

    public void onTickPre() {
        while (!toUnpress.isEmpty()) {
            release(toUnpress.remove());
        }
        leftPulse = false;
        rightPulse = false;
    }

    /**
     * Executes active virtual left/right mouse button holds or pulses on the server bot.
     * Called each tick after AltoClef chains run so DestroyBlockTask, FoodChain, InteractWithBlockTask,
     * and combat clicks take effect through BotPlayerEntity / BotInputController.
     */
    public void onTickPost() {
        _waitForRelease.clear();
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx == null) return;
        BotPlayerEntity player = ctx.player();
        BotInputController controller = ctx.input();

        var exec = TungstenModDataContainer.getExecutor();
        boolean tungstenMining = exec != null && exec.isMiningNow();
        boolean tungstenPlacing = TungstenModDataContainer.builderOwnsInputs();

        if ((leftHeld || leftPulse) && !tungstenMining) {
            double entityReach = player.getAttributeValue(EntityAttributes.PLAYER_ENTITY_INTERACTION_RANGE);
            double blockReach = player.getAttributeValue(EntityAttributes.PLAYER_BLOCK_INTERACTION_RANGE);
            EntityHitResult ehr = leftPulse ? controller.raycastEntity(entityReach) : null;
            if (ehr != null && ehr.getEntity().isAttackable()) {
                controller.tryAttack(ehr.getEntity(), false);
            } else {
                HitResult hit = controller.raycastBlock(blockReach);
                if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
                    controller.mineBlockTick(bhr.getBlockPos(), bhr.getSide());
                } else {
                    controller.abortMining();
                }
            }
        } else if (!tungstenMining && controller.isMining()) {
            controller.abortMining();
        }
        leftPulse = false;

        if ((rightHeld || rightPulse) && !tungstenPlacing) {
            double blockReach = player.getAttributeValue(EntityAttributes.PLAYER_BLOCK_INTERACTION_RANGE);
            if (!player.isUsingItem()) {
                boolean interacted = false;
                if (rightPulse || !player.getMainHandStack().getItem().getComponents().contains(net.minecraft.component.DataComponentTypes.FOOD)) {
                    HitResult hit = controller.raycastBlock(blockReach);
                    if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
                        interacted = controller.tryInteractBlockRaw(bhr);
                        if (interacted) {
                            adris.altoclef.eventbus.EventBus.publish(
                                    new adris.altoclef.eventbus.events.BlockInteractEvent(bhr));
                        }
                    }
                }
                if (!interacted) {
                    boolean used = controller.tryUseItemRaw(Hand.MAIN_HAND);
                    if (!used && !player.getOffHandStack().isEmpty()) {
                        controller.tryUseItemRaw(Hand.OFF_HAND);
                    }
                }
            }
        }
        rightPulse = false;
    }
}
