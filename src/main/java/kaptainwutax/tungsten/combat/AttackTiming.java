package kaptainwutax.tungsten.combat;

import net.minecraft.util.math.Vec3d;

public final class AttackTiming {
    private AttackTiming() {}

    public static float yawTo(Vec3d from, Vec3d to) {
        double dx = to.x - from.x;
        double dz = to.z - from.z;
        return (float) (Math.toDegrees(-Math.atan2(dx, dz)));
    }

    public static float pitchTo(Vec3d eyePos, Vec3d targetCenter) {
        double dx = targetCenter.x - eyePos.x;
        double dy = targetCenter.y - eyePos.y;
        double dz = targetCenter.z - eyePos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        return (float) (Math.toDegrees(-Math.atan2(dy, horizDist)));
    }
}
