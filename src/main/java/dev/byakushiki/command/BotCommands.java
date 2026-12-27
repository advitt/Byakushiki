package dev.byakushiki.command;

import adris.altoclef.TaskCatalogue;
import adris.altoclef.tasks.movement.FollowPlayerTask;
import adris.altoclef.tasks.movement.GetToBlockTask;
import adris.altoclef.tasks.speedrun.beatgame.BeatMinecraftTask;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.bot.BotManager;
import dev.byakushiki.bot.CompanionMode;
import dev.byakushiki.bot.BotPlayerEntity;
import dev.byakushiki.bot.BotResourceTasks;
import dev.byakushiki.network.BotDebugSync;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.Vec3ArgumentType;
import net.minecraft.command.argument.IdentifierArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.entity.Entity;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec2f;
import net.minecraft.util.math.Vec3d;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Server commands for spawning, managing, and test-driving fake player bots.
 */
public final class BotCommands {
    private static final SuggestionProvider<ServerCommandSource> BOT_NAME_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    BotManager.getBots().stream().map(b -> b.getGameProfile().getName()),
                    builder
            );

    private static final SuggestionProvider<ServerCommandSource> TEST_MODE_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    List.of("walk", "sprintjump", "sneak", "circle", "stop"),
                    builder
            );

    private static final SuggestionProvider<ServerCommandSource> TEST_ACTION_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    List.of("mine", "place", "attack", "stop"),
                    builder
            );

    private static final SuggestionProvider<ServerCommandSource> ONLINE_PLAYER_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    context.getSource().getServer().getPlayerManager().getPlayerList().stream()
                            .filter(p -> !(p instanceof BotPlayerEntity))
                            .map(p -> p.getGameProfile().getName()),
                    builder
            );

    private static final SuggestionProvider<ServerCommandSource> BRIDGE_DIR_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    List.of("auto", "north", "south", "east", "west"),
                    builder
            );

    private static final SuggestionProvider<ServerCommandSource> CATALOGUE_ITEM_SUGGESTIONS = (context, builder) ->
            CommandSource.suggestMatching(
                    TaskCatalogue.resourceNames(),
                    builder
            );

    private BotCommands() {
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(
                CommandManager.literal("bot")
                        .requires(source -> source.hasPermissionLevel(2))
                        .then(CommandManager.literal("spawn")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .executes(ctx -> spawn(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "name")
                                        ))))
                        .then(CommandManager.literal("despawn")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .executes(ctx -> despawn(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "name")
                                        ))))
                        .then(CommandManager.literal("list")
                                .executes(ctx -> list(ctx.getSource())))
                        .then(CommandManager.literal("testmove")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("mode", StringArgumentType.word())
                                                .suggests(TEST_MODE_SUGGESTIONS)
                                                .executes(ctx -> testMove(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        StringArgumentType.getString(ctx, "mode")
                                                )))))
                        .then(CommandManager.literal("testaction")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("action", StringArgumentType.word())
                                                .suggests(TEST_ACTION_SUGGESTIONS)
                                                .executes(ctx -> testAction(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        StringArgumentType.getString(ctx, "action")
                                                )))))
                        .then(CommandManager.literal("drop")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("item", IdentifierArgumentType.identifier())
                                                .executes(ctx -> namedDrop(ctx, 1, false))
                                                .then(CommandManager.literal("q").executes(ctx -> namedDrop(ctx, 1, false)))
                                                .then(CommandManager.literal("ctrl+q").executes(ctx -> namedDrop(ctx, 1, true)))
                                                .then(CommandManager.literal("ctrlq").executes(ctx -> namedDrop(ctx, 1, true)))
                                                .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 64))
                                                        .executes(ctx -> namedDrop(ctx, IntegerArgumentType.getInteger(ctx, "count"), false))))))
                        .then(CommandManager.literal("bring")
                                .then(CommandManager.argument("name", StringArgumentType.word()).suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("item", IdentifierArgumentType.identifier())
                                                .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 64))
                                                        .executes(ctx -> bring(ctx, ctx.getSource().getPlayer()))
                                                        .then(CommandManager.argument("player", StringArgumentType.word())
                                                                .executes(ctx -> bring(ctx, ctx.getSource().getServer().getPlayerManager()
                                                                        .getPlayer(StringArgumentType.getString(ctx, "player")))))))))
                        .then(CommandManager.literal("slot")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("slot", IntegerArgumentType.integer(0, 8))
                                                .executes(ctx -> selectSlot(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        IntegerArgumentType.getInteger(ctx, "slot")
                                                )))))
                        .then(CommandManager.literal("lookhere")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .executes(ctx -> lookHere(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "name")
                                        ))))
                        .then(CommandManager.literal("goto")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("pos", Vec3ArgumentType.vec3())
                                                .executes(ctx -> gotoPos(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        Vec3ArgumentType.getVec3(ctx, "pos")
                                                )))))
                        .then(CommandManager.literal("bridge")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("direction", StringArgumentType.word())
                                                .suggests(BRIDGE_DIR_SUGGESTIONS)
                                                .then(CommandManager.argument("blocks", IntegerArgumentType.integer(1, 64))
                                                        .executes(ctx -> bridgeCmd(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "name"),
                                                                StringArgumentType.getString(ctx, "direction"),
                                                                IntegerArgumentType.getInteger(ctx, "blocks")
                                                        ))))))
                        .then(CommandManager.literal("pillar")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.argument("targetY", IntegerArgumentType.integer(-64, 320))
                                                .executes(ctx -> pillarCmd(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name"),
                                                        IntegerArgumentType.getInteger(ctx, "targetY")
                                                )))))
                        .then(CommandManager.literal("stop")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .executes(ctx -> stopBot(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "name")
                                        ))))
                        .then(CommandManager.literal("feed")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .executes(ctx -> feedBot(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "name")
                                        ))))
                        .then(CommandManager.literal("task")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .suggests(BOT_NAME_SUGGESTIONS)
                                        .then(CommandManager.literal("get")
                                                .then(CommandManager.argument("item", StringArgumentType.word())
                                                        .suggests(CATALOGUE_ITEM_SUGGESTIONS)
                                                        .executes(ctx -> taskGetCmd(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "name"),
                                                                StringArgumentType.getString(ctx, "item"),
                                                                1
                                                        ))
                                                        .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 10000))
                                                                .executes(ctx -> taskGetCmd(
                                                                        ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "name"),
                                                                        StringArgumentType.getString(ctx, "item"),
                                                                        IntegerArgumentType.getInteger(ctx, "count")
                                                                )))))
                                        .then(CommandManager.literal("goto")
                                                .then(CommandManager.argument("pos", Vec3ArgumentType.vec3())
                                                        .executes(ctx -> taskGotoCmd(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "name"),
                                                                Vec3ArgumentType.getVec3(ctx, "pos")
                                                        ))))
                                        .then(companionCommand(CompanionMode.FOLLOW))
                                        .then(companionCommand(CompanionMode.SIDE))
                                        .then(companionCommand(CompanionMode.COMPANION))
                                        .then(companionCommand(CompanionMode.WAIT))
                                        .then(companionCommand(CompanionMode.WANDER))
                                        .then(CommandManager.literal("gamer")
                                                .executes(ctx -> taskGamerCmd(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name")
                                                )))
                                        .then(CommandManager.literal("stop")
                                                .executes(ctx -> taskStopCmd(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name")
                                                )))
                                        .then(CommandManager.literal("status")
                                                .executes(ctx -> taskStatusCmd(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "name")
                                                )))))
                        .then(CommandManager.literal("hud")
                                .executes(ctx -> toggleHud(ctx.getSource(), !BotDebugSync.isHudEnabled()))
                                .then(CommandManager.literal("on")
                                        .executes(ctx -> toggleHud(ctx.getSource(), true)))
                                .then(CommandManager.literal("off")
                                        .executes(ctx -> toggleHud(ctx.getSource(), false))))
        );
    }

    private static int spawn(ServerCommandSource source, String name) {
        Vec3d pos = source.getPosition();
        Vec2f rot = source.getRotation();
        BotManager.SpawnResult result = BotManager.spawnBot(
                source.getServer(),
                source.getWorld(),
                pos,
                rot.y,
                rot.x,
                name
        );
        if (!result.success()) {
            source.sendError(Text.literal(result.error()));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Бот " + name + " заспавнен."), false);
        return 1;
    }

    private static int despawn(ServerCommandSource source, String name) {
        if (!BotManager.despawnBot(name)) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Бот " + name + " удалён."), false);
        return 1;
    }

    private static int testMove(ServerCommandSource source, String name, String rawMode) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        BotInputController.TestMoveMode mode = switch (rawMode.toLowerCase(Locale.ROOT)) {
            case "walk" -> BotInputController.TestMoveMode.WALK;
            case "sprintjump" -> BotInputController.TestMoveMode.SPRINT_JUMP;
            case "sneak" -> BotInputController.TestMoveMode.SNEAK;
            case "circle" -> BotInputController.TestMoveMode.CIRCLE;
            case "stop" -> BotInputController.TestMoveMode.NONE;
            default -> null;
        };
        if (mode == null) {
            source.sendError(Text.literal("Неизвестный режим: " + rawMode + " (доступны: walk, sprintjump, sneak, circle, stop)."));
            return 0;
        }
        bot.getInputController().setTestMode(mode);
        source.sendFeedback(() -> Text.literal("Бот " + name + ": движение " + rawMode), false);
        return 1;
    }

    private static int testAction(ServerCommandSource source, String name, String rawAction) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        BotInputController.TestActionMode mode = switch (rawAction.toLowerCase(Locale.ROOT)) {
            case "mine" -> BotInputController.TestActionMode.MINE;
            case "place" -> BotInputController.TestActionMode.PLACE;
            case "attack" -> BotInputController.TestActionMode.ATTACK;
            case "stop" -> BotInputController.TestActionMode.NONE;
            default -> null;
        };
        if (mode == null) {
            source.sendError(Text.literal("Неизвестное действие: " + rawAction + " (доступны: mine, place, attack, stop)."));
            return 0;
        }
        bot.getInputController().setTestActionMode(mode);
        source.sendFeedback(() -> Text.literal("Бот " + name + ": действие " + rawAction), false);
        return 1;
    }

    private static int bring(CommandContext<ServerCommandSource> ctx, net.minecraft.server.network.ServerPlayerEntity player) {
        var source = ctx.getSource();
        var bot = BotManager.getBot(StringArgumentType.getString(ctx, "name"));
        if (bot == null || player == null || player == bot || player.getWorld() != bot.getWorld()) {
            source.sendError(Text.literal("Нужны бот и игрок в одном мире."));
            return 0;
        }
        try {
            var item = BotResourceTasks.item(IdentifierArgumentType.getIdentifier(ctx, "item").toString());
            var job = dev.byakushiki.api.BotJob.bring(player, item, IntegerArgumentType.getInteger(ctx, "count"));
            if (job.start(bot, reason -> source.sendFeedback(() -> Text.literal(reason == null
                    ? "Выброшено игроку: " + job.dropped() : "Задача прервана: " + reason), false))) return 1;
        } catch (IllegalArgumentException ex) {
            source.sendError(Text.literal(ex.getMessage()));
        }
        return 0;
    }

    private static int namedDrop(CommandContext<ServerCommandSource> ctx, int count, boolean stack) {
        var source = ctx.getSource();
        String name = StringArgumentType.getString(ctx, "name");
        var bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот не найден."));
            return 0;
        }
        try {
            var item = BotResourceTasks.item(IdentifierArgumentType.getIdentifier(ctx, "item").toString());
            int amount = bot.getInputController().dropItem(item, count, stack);
            source.sendFeedback(() -> Text.literal(name + " выбросил предметов: " + amount), false);
            return amount;
        } catch (IllegalArgumentException e) {
            source.sendError(Text.literal(e.getMessage()));
            return 0;
        }
    }

    private static int selectSlot(ServerCommandSource source, String name, int slot) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.getInputController().selectSlot(slot);
        source.sendFeedback(() -> Text.literal("Бот " + name + ": выбран слот " + slot), false);
        return 1;
    }

    private static int lookHere(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        Entity caller = source.getEntity();
        Vec3d target = source.getPosition();
        if (caller != null) {
            HitResult hit = caller.raycast(24.0D, 0.0F, false);
            if (hit.getType() != HitResult.Type.MISS) {
                target = hit.getPos();
            }
        }
        bot.attention().pause();
        bot.getInputController().lookAt(target);
        Vec3d finalTarget = target;
        source.sendFeedback(() -> Text.literal(String.format(
                "Бот %s смотрит на (%.1f, %.1f, %.1f)",
                name, finalTarget.x, finalTarget.y, finalTarget.z
        )), false);
        return 1;
    }

    private static int gotoPos(ServerCommandSource source, String name, Vec3d pos) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.getTungstenContext().gotoTarget(pos);
        source.sendFeedback(() -> Text.literal(String.format(
                Locale.ROOT,
                "Бот %s: Tungsten navigation -> (%.1f, %.1f, %.1f)",
                name, pos.x, pos.y, pos.z
        )), false);
        return 1;
    }

    private static int bridgeCmd(ServerCommandSource source, String name, String direction, int blocks) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        String dirArg = "auto".equalsIgnoreCase(direction) ? "" : direction;
        boolean started = bot.getTungstenContext().startBridge(dirArg, blocks);
        if (!started) {
            source.sendError(Text.literal("Не удалось запустить BridgeTask для '" + name + "'."));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Бот " + name + ": BridgeTask (" + direction + ", " + blocks + " бл.)"), false);
        return 1;
    }

    private static int pillarCmd(ServerCommandSource source, String name, int targetY) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        boolean started = bot.getTungstenContext().startPillar(targetY);
        if (!started) {
            source.sendError(Text.literal("Не удалось запустить PillarTask для '" + name + "'."));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Бот " + name + ": PillarTask -> y=" + targetY), false);
        return 1;
    }

    private static int stopBot(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.getTungstenContext().stopAllTasks();
        bot.getInputController().setTestMode(BotInputController.TestMoveMode.NONE);
        bot.getInputController().setTestActionMode(BotInputController.TestActionMode.NONE);
        source.sendFeedback(() -> Text.literal("Бот " + name + ": задачи, навигация и действия остановлены."), false);
        return 1;
    }

    private static int taskGetCmd(ServerCommandSource source, String name, String itemName, int count) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        boolean started = bot.getTungstenContext().runAltoClefTask(() -> BotResourceTasks.create(itemName, count));
        if (!started) {
            source.sendError(Text.literal("Неизвестный ресурс для задачи get: '" + itemName + "'."));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Бот " + name + ": AltoClef get " + itemName + " x" + count), false);
        return 1;
    }

    private static int taskGotoCmd(ServerCommandSource source, String name, Vec3d pos) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        BlockPos blockPos = BlockPos.ofFloored(pos);
        bot.getTungstenContext().runAltoClefTask(() -> new GetToBlockTask(blockPos));
        source.sendFeedback(() -> Text.literal(String.format(
                "Бот %s: AltoClef goto (%d, %d, %d)", name, blockPos.getX(), blockPos.getY(), blockPos.getZ()
        )), false);
        return 1;
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<ServerCommandSource> companionCommand(CompanionMode mode) {
        var cmd = CommandManager.literal(mode.id());
        if (mode.local()) return cmd.executes(ctx -> taskFollowCmd(ctx, mode, ""));
        return cmd.then(CommandManager.argument("target", StringArgumentType.word())
                .suggests(ONLINE_PLAYER_SUGGESTIONS)
                .executes(ctx -> taskFollowCmd(ctx, mode, StringArgumentType.getString(ctx, "target"))));
    }

    private static int taskFollowCmd(CommandContext<ServerCommandSource> context, CompanionMode mode, String target) {
        var source = context.getSource();
        String name = StringArgumentType.getString(context, "name");
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        if (name.equalsIgnoreCase(target)) {
            source.sendError(Text.literal("Укажи другого игрока."));
            return 0;
        }
        bot.getTungstenContext().runAltoClefTask(() -> new FollowPlayerTask(target, mode));
        source.sendFeedback(() -> Text.literal("Бот " + name + " — " + mode.id() + " " + target), false);
        return 1;
    }

    private static int taskGamerCmd(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.getTungstenContext().runAltoClefTask(() -> new BeatMinecraftTask(bot.getTungstenContext().ensureAltoClef()));
        source.sendFeedback(() -> Text.literal("Бот " + name + ": AltoClef gamer (BeatMinecraftTask) запущен"), false);
        return 1;
    }

    private static int taskStopCmd(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.getTungstenContext().stopAllTasks();
        source.sendFeedback(() -> Text.literal("Бот " + name + ": AltoClef задача остановлена."), false);
        return 1;
    }

    private static int taskStatusCmd(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        String status = bot.getTungstenContext().getAltoClefStatus();
        source.sendFeedback(() -> Text.literal("Бот " + name + ": " + status), false);
        return 1;
    }

    private static int toggleHud(ServerCommandSource source, boolean enabled) {
        BotDebugSync.setHudEnabled(enabled);
        source.sendFeedback(() -> Text.literal("HUD и 3D-визуализация путей ботов: " + (enabled ? "ВКЛ" : "ВЫКЛ")), false);
        return 1;
    }

    private static int feedBot(ServerCommandSource source, String name) {
        BotPlayerEntity bot = BotManager.getBot(name);
        if (bot == null) {
            source.sendError(Text.literal("Бот '" + name + "' не найден."));
            return 0;
        }
        bot.setHealth(bot.getMaxHealth());
        bot.getHungerManager().setFoodLevel(20);
        bot.getHungerManager().setSaturationLevel(5.0F);
        source.sendFeedback(() -> Text.literal("Бот " + name + ": здоровье и голод восстановлены (20/20)."), false);
        return 1;
    }

    private static int list(ServerCommandSource source) {
        Collection<BotPlayerEntity> bots = BotManager.getBots();
        if (bots.isEmpty()) {
            source.sendFeedback(() -> Text.literal("Активных ботов нет (лимит: " + BotManager.MAX_BOTS + ")."), false);
            return 1;
        }
        for (BotPlayerEntity bot : bots) {
            Vec3d p = bot.getPos();
            String line = String.format(
                    "%s @ (%.1f, %.1f, %.1f) hp=%.1f food=%d nav=%b move=%s act=%s",
                    bot.getGameProfile().getName(),
                    p.x, p.y, p.z,
                    bot.getHealth(),
                    bot.getHungerManager().getFoodLevel(),
                    bot.getTungstenContext().isNavigating(),
                    bot.getInputController().getTestMode().name().toLowerCase(Locale.ROOT),
                    bot.getInputController().getTestActionMode().name().toLowerCase(Locale.ROOT)
            );
            source.sendFeedback(() -> Text.literal(line), false);
        }
        return bots.size();
    }
}
