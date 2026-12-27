package kaptainwutax.tungsten.combat;

import net.minecraft.entity.Entity;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * Arrow ballistics on vanilla physics: per tick pos += vel; vel *= 0.99; vel.y -= 0.05.
 */
public final class TrajectorySolver {

    public static final double FULL_CHARGE_SPEED = 3.0;
    private static final double GRAVITY = 0.05;
    private static final double DRAG = 0.99;
    private static final int MAX_FLIGHT_TICKS = 120;
    private static final double LATENCY_TICKS = 4.0;

    public static final class Solution {
        public final float yaw;
        public final float pitch;
        public final int flightTicks;
        public final Vec3d predictedTarget;
        public final Vec3d aimPoint;

        Solution(float yaw, float pitch, int flightTicks, Vec3d predictedTarget, Vec3d aimPoint) {
            this.yaw = yaw;
            this.pitch = pitch;
            this.flightTicks = flightTicks;
            this.predictedTarget = predictedTarget;
            this.aimPoint = aimPoint;
        }
    }

    public static Solution solve(Entity shooter, Entity target, double charge) {
        Vec3d aimPoint = target.getPos().add(0, target.getHeight() * 0.6, 0);
        Vec3d vel = target.getVelocity();
        if (target.isOnGround()) vel = new Vec3d(vel.x, 0, vel.z);
        return solve(shooter.getEyePos(), shooterVelocity(shooter), aimPoint, vel, charge);
    }

    public static Vec3d shooterVelocity(Entity shooter) {
        Vec3d mov = shooter.getVelocity();
        return shooter.isOnGround() ? new Vec3d(mov.x, 0, mov.z) : mov;
    }

    public static Solution solve(Vec3d shooterEye, Vec3d shooterVel,
                                 Vec3d targetPos, Vec3d targetVel, double charge) {
        double v0 = Math.max(0.1, charge) * FULL_CHARGE_SPEED;
        Vec3d predicted = targetPos;
        Vec3d aim = targetPos;
        double flight = 0;

        for (int round = 0; round < 3; round++) {
            predicted = targetPos.add(targetVel.multiply(flight + LATENCY_TICKS));
            aim = predicted.subtract(shooterVel.multiply(dragSum(flight)));
            double dx = Math.hypot(aim.x - shooterEye.x, aim.z - shooterEye.z);
            double dy = aim.y - shooterEye.y;
            double[] sol = solvePitch(v0, dx, dy);
            if (sol == null) return null;
            flight = sol[1];
            if (round == 2) {
                float yaw = (float) Math.toDegrees(-Math.atan2(
                        aim.x - shooterEye.x, aim.z - shooterEye.z));
                return new Solution(yaw, (float) sol[0], (int) Math.ceil(flight), predicted, aim);
            }
        }
        return null;
    }

    public static double predictedMiss(Vec3d shooterEye, Vec3d shooterVel,
                                       float yaw, float pitch, double charge, Vec3d targetPoint) {
        double v0 = Math.max(0.1, charge) * FULL_CHARGE_SPEED;
        double yawRad = Math.toRadians(yaw), pitchRad = Math.toRadians(pitch);
        double horiz = v0 * Math.cos(pitchRad);
        Vec3d vel = new Vec3d(-Math.sin(yawRad) * horiz,
                              -v0 * Math.sin(pitchRad),
                               Math.cos(yawRad) * horiz).add(shooterVel);
        Vec3d pos = shooterEye;
        double best = Double.MAX_VALUE;
        for (int t = 0; t < MAX_FLIGHT_TICKS; t++) {
            Vec3d next = pos.add(vel);
            best = Math.min(best, distanceToSegment(pos, next, targetPoint));
            pos = next;
            vel = new Vec3d(vel.x * DRAG, vel.y * DRAG - GRAVITY, vel.z * DRAG);
            if (pos.y < shooterEye.y - 40) break;
        }
        return best;
    }

    private static double distanceToSegment(Vec3d a, Vec3d b, Vec3d p) {
        Vec3d ab = b.subtract(a);
        double denom = ab.lengthSquared();
        if (denom < 1.0E-9) return p.distanceTo(a);
        double t = MathHelper.clamp(p.subtract(a).dotProduct(ab) / denom, 0.0, 1.0);
        return p.distanceTo(a.add(ab.multiply(t)));
    }

    private static double dragSum(double ticks) {
        if (ticks <= 0) return 0;
        return (1 - Math.pow(DRAG, ticks)) / (1 - DRAG);
    }

    private static double[] solvePitch(double v0, double dx, double dy) {
        if (dx < 0.5) {
            double pitch = Math.toDegrees(-Math.atan2(dy, dx));
            return new double[]{MathHelper.clamp(pitch, -89, 89), Math.abs(dy) / Math.max(0.5, v0)};
        }
        double lo = -89, hi = 89, bestPitch = Double.NaN, bestTicks = 0;
        for (int i = 0; i < 40; i++) {
            double mid = (lo + hi) / 2;
            double[] res = heightAt(v0, mid, dx);
            if (res == null) {
                hi = mid;
                continue;
            }
            double miss = res[0] - dy;
            if (Math.abs(miss) < 0.05) {
                bestPitch = mid;
                bestTicks = res[1];
                break;
            }
            if (miss > 0) lo = mid;
            else hi = mid;
            bestPitch = mid;
            bestTicks = res[1];
        }
        if (Double.isNaN(bestPitch)) return null;
        double[] check = heightAt(v0, bestPitch, dx);
        if (check == null || Math.abs(check[0] - dy) > 0.75) return null;
        return new double[]{bestPitch, bestTicks};
    }

    private static double[] heightAt(double v0, double pitchDeg, double dx) {
        double rad = Math.toRadians(pitchDeg);
        double vh = v0 * Math.cos(rad);
        double vy = -v0 * Math.sin(rad);
        double x = 0, y = 0;
        for (int t = 1; t <= MAX_FLIGHT_TICKS; t++) {
            double prevX = x, prevY = y;
            x += vh;
            y += vy;
            vh *= DRAG;
            vy = vy * DRAG - GRAVITY;
            if (x >= dx) {
                double f = (dx - prevX) / Math.max(1e-6, x - prevX);
                return new double[]{prevY + (y - prevY) * f, t};
            }
        }
        return null;
    }
}
