package kaptainwutax.tungsten.util;

import dev.byakushiki.bot.BotInputController;
import dev.byakushiki.tungsten.BotTungstenContext;
import dev.byakushiki.tungsten.TungstenRuntime;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.MathHelper;

import java.util.Random;

/**
 * WindMouse-based rotation smoother adapted for server ticks (20 Hz).
 * Instead of writing client mouse deltas, it advances yaw/pitch cleanly on BotInputController.
 */
public class WindMouseRotation {
    private static final double REF_FRAME_MS = 50.0;
    private static final double MAX_CATCHUP = 4.0;
    private static final double CLOSE_DEG = 7.0;
    private static final double VELO_DAMP = 0.72;
    private static final double SQRT3 = Math.sqrt(3.0);
    private static final double SQRT5 = Math.sqrt(5.0);
    private static final long STALE_MS = 600L;

    private long lastStepMs = 0L;
    private double gravity = 6.5;
    private double wind = 0.30;
    private double maxStep = 9.0;
    private double windDist = 20.0;
    private double doneThreshold = 0.5;
    private double flickScale = 4.0;
    private double closeFrac = 0.55;

    private final Random random = new Random();
    private double veloYaw = 0;
    private double veloPitch = 0;
    private double windYaw = 0;
    private double windPitch = 0;

    private float targetYaw = 0;
    private float targetPitch = 0;
    private boolean hasTarget = false;
    private boolean fastMode = false;
    private long lastRefreshMs = 0L;

    public static WindMouseRotation get() {
        BotTungstenContext ctx = TungstenRuntime.currentOrNull();
        if (ctx != null) {
            return ctx.rotation();
        }
        return FallbackHolder.FALLBACK;
    }

    private static final class FallbackHolder {
        private static final WindMouseRotation FALLBACK = new WindMouseRotation();
    }

    public void setParams(
            double gravity,
            double wind,
            double maxStep,
            double windDist,
            double doneThreshold,
            double flickScale
    ) {
        this.gravity = gravity;
        this.wind = wind;
        this.maxStep = maxStep;
        this.windDist = windDist;
        this.doneThreshold = doneThreshold;
        this.flickScale = flickScale;
    }

    public void setTarget(float yaw, float pitch) {
        setTarget(yaw, pitch, false);
    }

    public void setTargetFast(float yaw, float pitch) {
        setTarget(yaw, pitch, true);
    }

    public void setTarget(float yaw, float pitch, boolean fast) {
        this.targetYaw = yaw;
        this.targetPitch = MathHelper.clamp(pitch, -90.0F, 90.0F);
        this.hasTarget = true;
        this.fastMode = fast;
        this.lastRefreshMs = System.currentTimeMillis();
    }

    public void applyServerTick(PlayerEntity player, BotInputController input) {
        if (!hasTarget || player == null || input == null) {
            return;
        }
        if (System.currentTimeMillis() - lastRefreshMs > STALE_MS) {
            clearTarget();
            return;
        }

        long nowMs = System.currentTimeMillis();
        double frameMs = lastStepMs == 0L ? REF_FRAME_MS : (nowMs - lastStepMs);
        lastStepMs = nowMs;
        double rate = Math.max(1.0, Math.min(MAX_CATCHUP, frameMs / REF_FRAME_MS));

        float currentYaw = input.getYaw();
        float currentPitch = input.getPitch();

        double dYaw = wrapDelta(targetYaw - currentYaw);
        double dPitch = targetPitch - currentPitch;
        double dist = Math.sqrt(dYaw * dYaw + dPitch * dPitch);

        if (dist < doneThreshold) {
            input.setLook((float) (currentYaw + dYaw), (float) (currentPitch + dPitch));
            resetVelocity();
            return;
        }

        if (dist < CLOSE_DEG) {
            double frac = Math.min(0.98, (fastMode ? 0.9 : closeFrac) * rate);
            double stepYaw = dYaw * frac;
            double stepPitch = dPitch * frac;
            double stepMag = Math.sqrt(stepYaw * stepYaw + stepPitch * stepPitch);
            double capClose = (fastMode ? maxStep * 2.6 : maxStep) * rate;
            if (stepMag > capClose) {
                double s = capClose / stepMag;
                stepYaw *= s;
                stepPitch *= s;
            }
            resetVelocity();
            input.setLook((float) (currentYaw + stepYaw), (float) (currentPitch + stepPitch));
            return;
        }

        double g = (fastMode ? gravity * 2.2 : gravity) * rate;
        double ms = (fastMode ? maxStep * 2.6 : maxStep) * rate;
        double stepLo = fastMode ? 0.85 : 0.6;

        double w = Math.min(wind, dist);
        if (dist >= windDist) {
            windYaw = windYaw / SQRT3 + (random.nextDouble() * 2.0 - 1.0) * w / SQRT5;
            windPitch = windPitch / SQRT3 + (random.nextDouble() * 2.0 - 1.0) * w / SQRT5;
        } else {
            windYaw /= SQRT3;
            windPitch /= SQRT3;
        }

        veloYaw = veloYaw * VELO_DAMP + windYaw + g * dYaw / dist;
        veloPitch = veloPitch * VELO_DAMP + windPitch + g * dPitch / dist;

        double veloMag = Math.sqrt(veloYaw * veloYaw + veloPitch * veloPitch);
        double effectiveMaxStep = ms * Math.max(1.0, Math.min(flickScale, dist / 15.0));
        if (veloMag > effectiveMaxStep) {
            double scale = effectiveMaxStep * (stepLo + random.nextDouble() * (1.0 - stepLo)) / veloMag;
            veloYaw *= scale;
            veloPitch *= scale;
        }

        double stepMag = Math.sqrt(veloYaw * veloYaw + veloPitch * veloPitch);
        if (stepMag > dist && stepMag > 1.0E-6) {
            double s = dist / stepMag;
            veloYaw *= s;
            veloPitch *= s;
        }

        input.setLook((float) (currentYaw + veloYaw), (float) (currentPitch + veloPitch));
    }

    public void clearTarget() {
        hasTarget = false;
        resetVelocity();
    }

    public boolean hasTarget() {
        return hasTarget;
    }

    public double distanceToTarget(PlayerEntity player) {
        if (!hasTarget || player == null) {
            return 999;
        }
        double dYaw = wrapDelta(targetYaw - player.getYaw());
        double dPitch = targetPitch - player.getPitch();
        return Math.sqrt(dYaw * dYaw + dPitch * dPitch);
    }

    private void resetVelocity() {
        veloYaw = 0;
        veloPitch = 0;
        windYaw = 0;
        windPitch = 0;
    }

    public static double wrapDelta(double delta) {
        delta = delta % 360.0;
        if (delta > 180.0) delta -= 360.0;
        if (delta <= -180.0) delta += 360.0;
        return delta;
    }
}
