package dev.byakushiki.client;

/** Render-only angle filter. Time is measured in fractional game ticks. */
public final class LookAnimation {
    final BodyTurn body = new BodyTurn();
    BotLook.Frame frame;
    double time;
    public final Angle head = new Angle();
    public final Angle pitch = new Angle();

    private final java.util.Random random;
    private double next, start = -100, hold;
    private float turn, tilt;

    public LookAnimation(int seed) {
        random = new java.util.Random(seed);
        next = 45 + random.nextInt(45);
    }

    private int idleTicks;

    public double idleTime(float delta) { return idleTicks + (double) delta; }

    public void updateIdle(int ticks) {
        idleTicks = ticks;
        if (ticks == 0) {
            if (start > -100) {
                start = -100;
                next = 45 + random.nextInt(45);
            }
            turn = tilt = 0;
        } else if (ticks >= next) {
            start = ticks;
            hold = 14 + random.nextInt(24);
            next = start + hold + 70 + random.nextInt(100);
            turn = (random.nextBoolean() ? 1 : -1) * (22 + random.nextFloat() * 22);
            tilt = random.nextFloat() * 14 - 8;
        }
    }

    private float weight(double ticks) {
        double t = ticks - start;
        double x = Math.clamp(Math.min(t / 10, (24 + hold - t) / 14), 0, 1);
        return (float) (x * x * (3 - 2 * x));
    }

    public float glanceYaw(double ticks) { return turn * weight(ticks); }

    public float glancePitch(float angle, double ticks) {
        double relax = Math.clamp((ticks - 20) / 24, 0, 1);
        return (float) (angle + (3 - angle) * relax + tilt * weight(ticks));
    }

    public static final class Angle {
        private double time = Double.NaN;
        private double value;
        private double velocity;

        public float sample(float target, double now, boolean horizontal) {
            double dt = now - time;
            time = now;
            if (!Double.isFinite(dt) || dt < 0 || dt > 5) {
                value = target;
                velocity = 0;
            } else if (dt > 0) {
                double gap = target - value;
                if (horizontal) {
                    gap %= 360;
                    if (gap > 180) gap -= 360;
                    if (gap <= -180) gap += 360;
                }
                // Exact critically damped step with a bounded target distance for large turns.
                double step = Math.clamp(gap, -45.0, 45.0);
                double frequency = 0.95;
                double decay = Math.exp(-frequency * dt);
                double tangent = (velocity - frequency * step) * dt;
                double movement = step + (tangent - step) * decay;
                velocity = (velocity - frequency * tangent) * decay;
                if (Math.abs(gap) < 0.03 || (gap > 0 ? movement >= gap : movement <= gap)) {
                    movement = gap;
                    velocity = 0;
                }
                value += movement;
                if (!horizontal) value = Math.clamp(value, -90.0, 90.0);
            }
            return (float) value;
        }
    }
}
