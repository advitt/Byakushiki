package kaptainwutax.tungsten.path;

/** Compare equal-height points and damp short steps near the end of a path. */
public final class WalkingView {
    private WalkingView() {}

    public static float level(net.minecraft.entity.player.PlayerEntity player) {
        return player.isOnGround() && !player.isTouchingWater() && !player.isClimbing()
                ? pitch(0, 0) : player.getPitch();
    }

    public static float pitch(double rise, double distance) {
        double slope = Math.toDegrees(Math.atan2(rise, Math.max(4, distance)));
        return (float) Math.clamp(4 - slope, -14, 18);
    }
}
