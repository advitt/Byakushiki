package dev.byakushiki.client;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.byakushiki.network.BotDebugPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.BuiltBuffer;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/**
 * Client-side 3D route renderer and AltoClef/Tungsten task HUD for bots.
 */
public class ByakushikiClientMod implements ClientModInitializer {

    private static volatile BotDebugPayload latestPayload = null;

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(BotDebugPayload.ID, (payload, context) ->
                context.client().execute(() -> latestPayload = payload));

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> latestPayload = null);

        WorldRenderEvents.AFTER_TRANSLUCENT.register(ByakushikiClientMod::renderWorldPaths);
        HudRenderCallback.EVENT.register(ByakushikiClientMod::renderHud);
    }

    private static void renderWorldPaths(WorldRenderContext context) {
        BotDebugPayload payload = latestPayload;
        if (payload == null || !payload.enabled() || payload.bots().isEmpty()) {
            return;
        }
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null) {
            return;
        }
        MatrixStack matrices = context.matrixStack();
        if (matrices == null) {
            return;
        }
        String currentDim = mc.world.getRegistryKey().getValue().toString();
        Vec3d cam = context.camera().getPos();

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorProgram);
        RenderSystem.lineWidth(2.5F);

        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.begin(VertexFormat.DrawMode.DEBUG_LINES, VertexFormats.POSITION_COLOR);
        Matrix4f mat = matrices.peek().getPositionMatrix();
        boolean[] hasLines = new boolean[]{false};

        for (int idx = 0; idx < payload.bots().size(); idx++) {
            BotDebugPayload.BotSnapshot bot = payload.bots().get(idx);
            if (!currentDim.equals(bot.dimension())) {
                continue;
            }
            boolean altBot = (idx % 2) == 1;
            int walkerColor = altBot ? 0xFFE86BFF : 0xFF33E6FF;
            int physicsColor = altBot ? 0xFFFFD84D : 0xFF4DFF88;
            int wpColor = 0xFFFFFFFF;
            int goalColor = 0xFFFFCC00;
            int breakColor = 0xFFFF4D4D;
            int placeColor = 0xFF3CE87A;

            // Walker / MovementQueue block path
            List<BlockPos> wpPath = bot.walkerPath();
            if (!wpPath.isEmpty()) {
                Vec3d prev = new Vec3d(bot.x(), bot.y() + 0.15, bot.z());
                for (BlockPos p : wpPath) {
                    Vec3d cur = new Vec3d(p.getX() + 0.5, p.getY() + 0.15, p.getZ() + 0.5);
                    addLine(buffer, mat, cam, prev, cur, walkerColor, hasLines);
                    addBox(buffer, mat, cam, p.getX() + 0.35, p.getY() + 0.05, p.getZ() + 0.35,
                            p.getX() + 0.65, p.getY() + 0.25, p.getZ() + 0.65, walkerColor, hasLines);
                    prev = cur;
                }
            }

            // Current active waypoint
            if (bot.hasWaypoint()) {
                BlockPos wp = bot.currentWaypoint();
                addBox(buffer, mat, cam, wp.getX() + 0.12, wp.getY() + 0.02, wp.getZ() + 0.12,
                        wp.getX() + 0.88, wp.getY() + 0.45, wp.getZ() + 0.88, wpColor, hasLines);
            }

            // Physics PathExecutor trajectory
            List<Vec3d> phys = bot.physicsTrail();
            if (phys.size() >= 2) {
                Vec3d prev = phys.get(0).add(0.0, 0.08, 0.0);
                for (int i = 1; i < phys.size(); i++) {
                    Vec3d cur = phys.get(i).add(0.0, 0.08, 0.0);
                    addLine(buffer, mat, cam, prev, cur, physicsColor, hasLines);
                    prev = cur;
                }
            }

            // Planned break blocks
            for (BlockPos b : bot.breakTargets()) {
                addBox(buffer, mat, cam, b.getX() + 0.03, b.getY() + 0.03, b.getZ() + 0.03,
                        b.getX() + 0.97, b.getY() + 0.97, b.getZ() + 0.97, breakColor, hasLines);
            }

            // Planned place blocks
            for (BlockPos p : bot.placeTargets()) {
                addBox(buffer, mat, cam, p.getX() + 0.08, p.getY() + 0.08, p.getZ() + 0.08,
                        p.getX() + 0.92, p.getY() + 0.92, p.getZ() + 0.92, placeColor, hasLines);
            }

            // Active navigator / target goal
            if (bot.hasGoal()) {
                double gx = Math.floor(bot.goalX());
                double gy = Math.floor(bot.goalY());
                double gz = Math.floor(bot.goalZ());
                addBox(buffer, mat, cam, gx, gy, gz, gx + 1.0, gy + 2.0, gz + 1.0, goalColor, hasLines);
                addLine(buffer, mat, cam,
                        new Vec3d(bot.x(), bot.y() + 1.0, bot.z()),
                        new Vec3d(bot.goalX(), bot.goalY() + 0.5, bot.goalZ()),
                        0x55FFCC00, hasLines);
            }
        }

        BuiltBuffer built = buffer.endNullable();
        if (built != null) {
            if (hasLines[0]) {
                BufferRenderer.drawWithGlobalProgram(built);
            } else {
                built.close();
            }
        }

        RenderSystem.lineWidth(1.0F);
        RenderSystem.enableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
    }

    private static void addLine(BufferBuilder buf, Matrix4f mat, Vec3d cam,
                                Vec3d a, Vec3d b, int argb, boolean[] hasLines) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int bl = argb & 0xFF;
        int al = (argb >> 24) & 0xFF;
        buf.vertex(mat, (float) (a.x - cam.x), (float) (a.y - cam.y), (float) (a.z - cam.z)).color(r, g, bl, al);
        buf.vertex(mat, (float) (b.x - cam.x), (float) (b.y - cam.y), (float) (b.z - cam.z)).color(r, g, bl, al);
        hasLines[0] = true;
    }

    private static void addBox(BufferBuilder buf, Matrix4f mat, Vec3d cam,
                               double x1, double y1, double z1,
                               double x2, double y2, double z2,
                               int argb, boolean[] hasLines) {
        Vec3d p000 = new Vec3d(x1, y1, z1);
        Vec3d p100 = new Vec3d(x2, y1, z1);
        Vec3d p010 = new Vec3d(x1, y2, z1);
        Vec3d p110 = new Vec3d(x2, y2, z1);
        Vec3d p001 = new Vec3d(x1, y1, z2);
        Vec3d p101 = new Vec3d(x2, y1, z2);
        Vec3d p011 = new Vec3d(x1, y2, z2);
        Vec3d p111 = new Vec3d(x2, y2, z2);

        addLine(buf, mat, cam, p000, p100, argb, hasLines);
        addLine(buf, mat, cam, p100, p101, argb, hasLines);
        addLine(buf, mat, cam, p101, p001, argb, hasLines);
        addLine(buf, mat, cam, p001, p000, argb, hasLines);

        addLine(buf, mat, cam, p010, p110, argb, hasLines);
        addLine(buf, mat, cam, p110, p111, argb, hasLines);
        addLine(buf, mat, cam, p111, p011, argb, hasLines);
        addLine(buf, mat, cam, p011, p010, argb, hasLines);

        addLine(buf, mat, cam, p000, p010, argb, hasLines);
        addLine(buf, mat, cam, p100, p110, argb, hasLines);
        addLine(buf, mat, cam, p101, p111, argb, hasLines);
        addLine(buf, mat, cam, p001, p011, argb, hasLines);
    }

    private static void renderHud(DrawContext drawContext, RenderTickCounter tickCounter) {
        BotDebugPayload payload = latestPayload;
        if (payload == null || !payload.enabled() || payload.bots().isEmpty()) {
            return;
        }
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.options.hudHidden) {
            return;
        }
        TextRenderer font = mc.textRenderer;
        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();

        for (int i = 0; i < payload.bots().size(); i++) {
            BotDebugPayload.BotSnapshot bot = payload.bots().get(i);
            boolean altBot = (i % 2) == 1;
            int headerColor = altBot ? 0xFFE86BFF : 0xFF55FFFF;

            lines.add(String.format("[%s] HP %.0f/%.0f Food %d  @ (%d, %d, %d)",
                    bot.name(), bot.health(), bot.maxHealth(), bot.foodLevel(),
                    (int) Math.floor(bot.x()), (int) Math.floor(bot.y()), (int) Math.floor(bot.z())));
            colors.add(headerColor);

            lines.add("  Nav: " + bot.driver() + String.format(" [wp=%d phys=%d brk=%d plc=%d]",
                    bot.walkerPath().size(), bot.physicsTrail().size(),
                    bot.breakTargets().size(), bot.placeTargets().size()));
            colors.add(0xFFE0E0E0);

            if (!bot.taskChain().isEmpty() && !"-".equals(bot.taskChain())) {
                lines.add("  Task: " + bot.taskChain());
                colors.add(0xFFA8FF9E);
            }
            if (!bot.debugState().isEmpty()) {
                lines.add("  State: " + bot.debugState());
                colors.add(0xFFFFE58F);
            }
            if (bot.hasGoal()) {
                lines.add(String.format("  Goal: (%.1f, %.1f, %.1f)",
                        bot.goalX(), bot.goalY(), bot.goalZ()));
                colors.add(0xFFFFB84D);
            }
        }
        lines.add("3D: [Cyan/Mag] Walker  [Green/Yel] Physics  [Gold] Goal  [Red] Break  [Lime] Place");
        colors.add(0xFF9AA0A6);

        int maxWidth = 0;
        for (String line : lines) {
            maxWidth = Math.max(maxWidth, font.getWidth(line));
        }
        int x = 6;
        int y = 6;
        int lineHeight = 10;
        int pad = 4;
        drawContext.fill(x - pad, y - pad, x + maxWidth + pad, y + lines.size() * lineHeight + pad - 1, 0x90101418);

        for (int i = 0; i < lines.size(); i++) {
            drawContext.drawTextWithShadow(font, lines.get(i), x, y + i * lineHeight, colors.get(i));
        }
    }
}
