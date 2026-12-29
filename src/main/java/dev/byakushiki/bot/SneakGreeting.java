package dev.byakushiki.bot;

/** One player's Shift sequence, sampled each server tick while the bot is available. */
final class SneakGreeting {
    private static final int MAX_HOLD = 7;
    private static final int QUIET = 7;
    private int pressedAt, releasedAt, taps, heldTicks, gapTicks;
    private boolean down, rejected;

    boolean update(int tick, boolean sneaking, boolean aimed) {
        if (!aimed) rejected = true;
        if (sneaking) {
            if (!down) {
                if (taps > 0) gapTicks += tick - releasedAt;
                pressedAt = tick;
            }
            down = true;
            if (tick - pressedAt > MAX_HOLD) rejected = true;
        } else if (down) {
            down = false;
            releasedAt = tick;
            taps++;
            heldTicks += tick - pressedAt;
            if (tick - pressedAt > MAX_HOLD || taps > 3) rejected = true;
        }
        // Wait through the gap after the last release. A fourth press cancels the whole burst.
        return finished(tick) && !rejected && (taps == 2 || taps == 3);
    }

    // Mirror the player's cadence, keeping each change visible for at least two ticks.
    Reply reply(int tick) {
        int hold = Math.clamp(Math.round((float) heldTicks / taps), 2, 3);
        int gap = Math.clamp(Math.round((float) gapTicks / (taps - 1)), 2, 3);
        return new Reply(tick, hold, gap);
    }

    record Reply(int start, int hold, int gap) {
        boolean crouching(int tick) {
            int elapsed = tick - start;
            return elapsed >= 0 && elapsed < hold
                    || elapsed >= hold + gap && elapsed < 2 * hold + gap;
        }
    }

    boolean finished(int tick) {
        return !down && tick - releasedAt >= QUIET;
    }

    boolean rejected() { return rejected; }
}
