package dev.byakushiki.client;

import org.junit.Test;
import static org.junit.Assert.*;

public class LookAnimationTest {
    @Test public void walkingLooksForwardEvenAtTheLastStep() {
        assertEquals(4, kaptainwutax.tungsten.path.WalkingView.pitch(0, 0), 0);
        assertEquals(4, kaptainwutax.tungsten.path.WalkingView.pitch(0, 1), 0);
        assertEquals(-14, kaptainwutax.tungsten.path.WalkingView.pitch(5, 1), 0);
        assertEquals(18, kaptainwutax.tungsten.path.WalkingView.pitch(-5, 1), 0);
    }

    @Test public void idleGlancesPauseAndYieldToWork() {
        var pose = new LookAnimation(42);
        boolean turned = false;
        for (int tick = 0; tick < 140; tick++) {
            pose.updateIdle(tick);
            float yaw = pose.glanceYaw(tick);
            if (tick < 45) assertEquals(0, yaw, 0);
            assertTrue(Math.abs(yaw) <= 44);
            if (Math.abs(yaw) >= 20) {
                turned = true;
                assertTrue(Math.abs(pose.glancePitch(80, tick)) <= 10);
                break;
            }
        }
        assertTrue(turned);
        pose.updateIdle(0);
        assertEquals(0, pose.glanceYaw(0), 0);
        assertEquals(80, pose.glancePitch(80, 0), 0);
    }

    @Test public void turnsGraduallyAndSettles() {
        var angle = new LookAnimation.Angle();
        float last = angle.sample(0, 0, true);
        for (int i = 1; i <= 100; i++) {
            float next = angle.sample(150, i / 5.0, true);
            assertTrue(next >= last && next <= 150 && next - last < 5);
            last = next;
        }
        assertEquals(150, last, 0.05);
    }

    @Test public void wrapsAtNorthAndResetsAfterAbsence() {
        var angle = new LookAnimation.Angle();
        angle.sample(179, 0, true);
        float next = angle.sample(-179, 1, true);
        assertTrue(next > 179 && next < 181);
        assertEquals(next, angle.sample(90, 1, true), 0);
        assertEquals(90, angle.sample(90, 20, true), 0);
    }

    @Test public void pitchRemainsBoundedOnReversal() {
        var angle = new LookAnimation.Angle();
        angle.sample(80, 0, false);
        for (int i = 1; i <= 150; i++) {
            float pitch = angle.sample(i < 48 ? -90 : 90, i / 4.0, false);
            assertTrue(Math.abs(pitch) <= 90);
        }
    }
}
