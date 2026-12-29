package dev.byakushiki.bot;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.util.hit.HitResult;
import net.minecraft.world.RaycastContext;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.event.GameEvent;

/** One short-lived focus per bot. Only idle and explicitly resting tasks yield control. */
public final class BotAttention {
    private final BotPlayerEntity bot;
    private LivingEntity subject;
    private Vec3d point, aside, idleGoal;
    private int idleUntil;
    private int priority, until, start, pauseUntil, nextStep, nextScan, nextYield, yieldUntil;
    private final Map<Integer, SneakGreeting> greetings = new HashMap<>();
    private SneakGreeting.Reply greetingReply;
    private int greetAgain;
    private boolean crouching, resting;
    private volatile boolean engaged;
    private volatile float gazeX, gazeY;
    private volatile int focusSerial;
    private volatile long speechEnd;

    public int focusSerial() { return focusSerial; }
    public long speechEnd() { return speechEnd; }

    /** Server thread. Keep timing only, never the text of the reply. */
    public void speakingTo(PlayerEntity listener,int characters) {
        int duration=speechTicks(characters);
        speechEnd=bot.getWorld().getTime()+duration;
        if (listener!=bot && listener.getWorld()==bot.getWorld() && !listener.isSpectator()
                && BotBehavior.get().lookAtPlayer() && bot.squaredDistanceTo(listener)<=16*16 && bot.canSee(listener)) {
            if (subject==listener && priority==90 && bot.age<until) until=Math.max(until,bot.age+duration);
            else notice(listener,null,90,duration);
        }
    }

    public static int speechTicks(int characters) { return 24+Math.clamp(characters,0,96); }

    public float gazeX() { return gazeX; }
    public float gazeY() { return gazeY; }

    BotAttention(BotPlayerEntity bot) { this.bot = bot; }
    public boolean resting() { return resting; }
    public boolean crouching() { return crouching; }
    public boolean engaged() { return engaged; }

    public void pause() {
        pauseUntil = bot.age + 80;
        reset();
    }

    private void reset() {
        subject = null;
        point = aside = idleGoal = null;
        until = 0;
        greetingReply = null;
        greetings.clear();
        engaged = crouching = resting = false;
        gazeX = gazeY = 0;
    }

    public void addressed(PlayerEntity speaker) {
        if (speaker != bot && speaker.getWorld() == bot.getWorld() && bot.squaredDistanceTo(speaker) <= 16*16
                && BotBehavior.get().lookAtPlayer() && !speaker.isSpectator())
            notice(speaker, null, 90, 65);
    }

    /** Brief look for a companion add-on. Explicit input and navigation keep priority. */
    public void glanceAt(Vec3d location, int ticks) {
        if (location != null && bot.squaredDistanceTo(location) < 256)
            notice(null, location, 65, Math.clamp(ticks, 6, 60));
    }

    /** Voluntary, short level movement only while the bot has no task. */
    public boolean idleStep(Vec3d destination) {
        var ctx = bot.getTungstenContext();
        if (bot.age < pauseUntil || ctx.getAltoClefTask() != null || ctx.isNavigating()
                || ctx.altoClefSettings().isInteractionPaused() || bot.squaredDistanceTo(destination) > 10
                || !CompanionSteps.clear(bot,destination)) return false;
        idleGoal = destination;
        idleUntil = bot.age + 48;
        return true;
    }

    public void stopIdleStep() { idleGoal = null; }

    private void notice(LivingEntity who, Vec3d where, int importance, int duration) {
        if (bot.age < pauseUntil || bot.age < until && priority >= importance) return;
        priority = importance;
        start = bot.age + 2 + bot.getRandom().nextInt(4);
        until = start + duration;
        subject = who;
        point = where;
        focusSerial++;
    }

    public static void hear(ServerWorld world, RegistryEntry<GameEvent> event, Vec3d location, GameEvent.Emitter emitter) {
        boolean step = event == GameEvent.STEP;
        boolean explosion = event == GameEvent.EXPLODE;
        boolean build = event == GameEvent.BLOCK_PLACE || event == GameEvent.BLOCK_DESTROY;
        if (!step && !explosion && !build && event != GameEvent.BLOCK_OPEN) return;
        var source = emitter.sourceEntity();
        if (source instanceof BotPlayerEntity || step && !(source instanceof PlayerEntity)) return;
        if (source != null && source.isSpectator()) return;
        for (var bot : BotManager.getBots()) {
            if (bot.getWorld() != world) continue;
            var attention = bot.attention();
            double d = location.squaredDistanceTo(bot.getPos());
            if (d > (explosion ? 400 : step ? 25 : 64)) continue;
            if (step) {
                if (bot.age < attention.nextStep || !BotBehavior.get().lookAtPlayer()
                        || CompanionSteps.flat(bot.getRotationVec(1)).dotProduct(location.subtract(bot.getPos())) >= 0) continue;
                attention.nextStep = bot.age + 95;
                attention.notice((PlayerEntity)source, null, 45, 28);
            } else {
                attention.notice(null, location, explosion ? 80 : build ? 55 : 60, explosion ? 48 : 32);
            }
        }
    }

    private boolean aimedAtBot(PlayerEntity player) {
        if (bot.isInvisibleTo(player)) return false;
        Vec3d eye = player.getEyePos();
        Vec3d ray = player.getRotationVec(1).multiply(6.5);
        Vec3d end = eye.add(ray);
        var target = bot.getBoundingBox().raycast(eye, end);
        if (target.isEmpty()) return false;
        var world = bot.getServerWorld();
        var hit = ProjectileUtil.getEntityCollision(world, player, eye, end,
                player.getBoundingBox().stretch(ray).expand(1),
                e -> !e.isSpectator() && e.canHit() && !e.isInvisibleTo(player), 0f);
        return hit != null && hit.getEntity() == bot
                && world.raycast(new RaycastContext(eye, target.get(), RaycastContext.ShapeType.OUTLINE,
                        RaycastContext.FluidHandling.NONE, player)).getType() == HitResult.Type.MISS;
    }

    private void tickGreetings() {
        if (!BotBehavior.get().lookAtPlayer() || bot.age < greetAgain) {
            greetings.clear();
            return;
        }
        var world = bot.getServerWorld();
        for (var player : world.getPlayers()) {
            if (player instanceof BotPlayerEntity) continue;
            int id = player.getId();
            boolean down = player.isSneaking();
            if (!down && !greetings.containsKey(id)) continue;
            if (!player.isAlive() || player.isSpectator() || player.isInvisibleTo(bot)
                    || bot.squaredDistanceTo(player) >= 36) {
                greetings.remove(id);
                continue;
            }
            var sequence = greetings.computeIfAbsent(id, key -> new SneakGreeting());
            boolean aimed = !sequence.rejected() && aimedAtBot(player);
            if (sequence.update(bot.age, down, aimed)) {
                greetingReply = sequence.reply(bot.age);
                greetAgain = bot.age + 90;
                notice(player, null, 70, 32);
                greetings.clear();
                return;
            }
            if (sequence.finished(bot.age)) greetings.remove(id);
        }
        if (!greetings.isEmpty()) greetings.keySet().removeIf(id -> world.getEntityById(id) == null);
    }

    private void nearby(CompanionMode mode, PlayerEntity leader) {
        var world = bot.getServerWorld();
        PlayerEntity player = null;
        double best = 36;
        for (var p : world.getPlayers()) {
            if (p == bot || p instanceof BotPlayerEntity || !p.isAlive() || p.isSpectator() || p.isInvisibleTo(bot)) continue;
            double distance = bot.squaredDistanceTo(p);
            if (distance < best && bot.canSee(p)) {
                player = p;
                best = distance;
            }
        }
        if (player != null) {
            Vec3d approach = new Vec3d(player.getX() - player.prevX, 0, player.getZ() - player.prevZ);
            boolean inPath = best < 2.8 && approach.lengthSquared() > 0.003
                    && approach.normalize().dotProduct(bot.getPos().subtract(player.getPos()).normalize()) > 0.88;
            if (mode != CompanionMode.WAIT && mode != CompanionMode.WANDER && (best < 1.05 || inPath)
                    && Math.abs(player.getY() - bot.getY()) < 0.5 && bot.age >= nextYield) {
                aside = CompanionSteps.yieldPoint(bot, player);
                nextYield = bot.age + 24;
                yieldUntil = bot.age + 10;
            }
        }
        if (leader != null || bot.age < nextScan || bot.age < until) return;
        nextScan = bot.age + 90 + bot.getRandom().nextInt(55);
        if (player != null && BotBehavior.get().lookAtPlayer()) {
            notice(player, null, 35, 38);
            return;
        }
        for (var animal : world.getEntitiesByClass(AnimalEntity.class, bot.getBoundingBox().expand(5),
                e -> e.isAlive() && !e.isInvisibleTo(bot) && bot.canSee(e))) {
            notice(animal, null, 25, 30);
            break;
        }
    }

    public void tick(CompanionMode mode, PlayerEntity leader, boolean travelling) {
        var ctx = bot.getTungstenContext();
        var input = bot.getInputController();
        if (travelling || bot.age < pauseUntil || !CompanionSteps.grounded(bot) || bot.isUsingItem()
                || bot.handSwinging || input.isMining() || input.isSneak() || input.isJump()
                || input.isForward() || input.isBack() || input.isLeft() || input.isRight()
                || input.getTestMode() != BotInputController.TestMoveMode.NONE
                || input.getTestActionMode() != BotInputController.TestActionMode.NONE
                || ctx.rotation().hasTarget() || ctx.isNavigating() || ctx.altoClefSettings().isInteractionPaused()
                || mode == null && ctx.getAltoClefTask() != null) {
            reset();
            return;
        }
        if (bot.age % 3 == 0) nearby(mode, leader);
        tickGreetings();
        crouching = greetingReply != null && greetingReply.crouching(bot.age);
        if (aside != null) {
            if (mode == CompanionMode.WAIT || mode == CompanionMode.WANDER || bot.age >= yieldUntil
                    || bot.squaredDistanceTo(aside) < 0.12 || !CompanionSteps.clear(bot, aside)) aside = null;
            else ctx.stepAside(aside);
        }
        if (idleGoal != null) {
            if (mode != null || aside != null || bot.age >= idleUntil || bot.squaredDistanceTo(idleGoal) < 0.09
                    || !CompanionSteps.clear(bot,idleGoal)) idleGoal = null;
            else ctx.stepAside(idleGoal);
        }
        Vec3d aim = null;
        if (bot.age >= until) {
            point = null;
            subject = null;
        } else {
            if (subject != null && subject.isAlive() && subject.getWorld() == bot.getWorld()
                    && bot.squaredDistanceTo(subject) < 289 && !subject.isInvisibleTo(bot)) aim = subject.getEyePos();
            else aim = point;
        }
        if (aim == null && leader != null && BotBehavior.get().lookAtPlayer() && bot.canSee(leader)) aim = leader.getEyePos();
        engaged = aim != null;
        resting = !engaged && aside == null && idleGoal == null;
        if (aim == null) {
            gazeX = gazeY = 0;
            return;
        }
        var delta = aim.subtract(bot.getEyePos());
        if (delta.horizontalLength() < 0.05) {
            gazeX=gazeY=0;
            return;
        }
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y,delta.horizontalLength()));
        float yaw = CompanionSteps.yaw(delta);
        // Give models with movable irises a brief lead before the physical head turn.
        gazeX = Math.clamp(MathHelper.wrapDegrees(yaw - input.getYaw()) / 32f, -1f, 1f);
        gazeY = Math.clamp((input.getPitch() - pitch) / 22f, -1f, 1f);
        if (bot.age < start) return;
        input.setLook(MathHelper.stepUnwrappedAngleTowards(input.getYaw(), yaw, 12f),
                MathHelper.stepTowards(input.getPitch(), Math.clamp(pitch, -45f, 50f), 6f));
    }
}
