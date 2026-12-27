package dev.byakushiki.bot;

import java.nio.file.Files;
import org.junit.Test;

public final class BotBehaviorTest {
    @Test
    public void nearbyDropsExcludeDeepPits() {
        var defaults = BotBehavior.DEFAULT;
        assert defaults.nearby(1, 0);
        assert defaults.nearby(16, 1);
        assert !defaults.nearby(16.1, 0);
        assert !defaults.nearby(9, -3);
        assert !defaults.nearby(4, 2);
    }

    @Test
    public void followResumesOnlyOutsideTheMargin() {
        var defaults = BotBehavior.DEFAULT;
        assert defaults.hold(4, 2, false);
        assert !defaults.hold(5, 2, false);
        assert defaults.hold(5, 2, true);
        assert !defaults.hold(9, 2, true);
    }

    @Test
    public void settingsAreValidatedBeforeApplying() throws Exception {
        var defaults = BotBehavior.DEFAULT;
        var file = Files.createTempFile("byakushiki-test", ".properties");
        try {
            Files.writeString(file, "pickupRadius=0\nfollowRadius=3\nlookAtPlayer=false\ndropPenalty=4\n");
            BotBehavior.load(file);
            var custom = BotBehavior.get();
            assert !custom.nearby(0, 0);
            assert custom.followRadius() == 3 && !custom.lookAtPlayer() && custom.dropPenalty() == 4;
            assert custom.resumeMargin() == defaults.resumeMargin();
            Files.writeString(file, "dropPenalty=NaN\n");
            try {
                BotBehavior.load(file);
                throw new AssertionError("Invalid weight accepted");
            } catch (IllegalArgumentException expected) {
                assert BotBehavior.get() == custom;
            }
        } finally {
            Files.writeString(file, "");
            BotBehavior.load(file);
            Files.deleteIfExists(file);
        }
    }
}
