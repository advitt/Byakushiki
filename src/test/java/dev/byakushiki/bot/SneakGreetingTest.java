package dev.byakushiki.bot;

import org.junit.Test;
import static org.junit.Assert.*;

public class SneakGreetingTest {
    private static int replies(String keys, int lookAway) {
        SneakGreeting sequence = null;
        int count = 0;
        keys += "........";
        for (int tick = 0; tick < keys.length(); tick++) {
            boolean down = keys.charAt(tick) == 'x';
            if (sequence == null && !down) continue;
            if (sequence == null) sequence = new SneakGreeting();
            if (sequence.update(tick, down, tick != lookAway)) count++;
            if (sequence.finished(tick)) sequence = null;
        }
        return count;
    }

    private static String answer(String keys) {
        var gesture = new SneakGreeting();
        keys += "........";
        for (int tick = 0; tick < keys.length(); tick++) {
            if (gesture.update(tick, keys.charAt(tick) == 'x', true)) {
                var reply = gesture.reply(tick);
                assertFalse(reply.crouching(tick - 1));
                var poses = new StringBuilder();
                for (int i = 0; i < 14; i++)
                    poses.append(reply.crouching(tick + i) ? 'x' : '.');
                return poses.toString();
            }
        }
        return "";
    }

    @Test public void replyAlwaysHasTwoDistinctQuickCrouches() {
        assertEquals("xx..xx........", answer("x.x"));
        assertEquals("xxx..xxx......", answer("xxx..xxx"));
        assertEquals("xx...xx.......", answer("xx...xx...xx"));
        assertEquals("xxx...xxx.....", answer("xxxx....xxxx....xxxx"));
        assertEquals("", answer("x.x.x.x"));
    }

    @Test public void onlyTwoOrThreeQuickTaps() {
        assertEquals(0, replies("xx", -1));
        assertEquals(1, replies("x.x", -1));
        assertEquals(1, replies("xx...xxx..xx", -1));
        assertEquals(0, replies("x.x.x.x", -1));
        assertEquals(0, replies("x.x.x.x.x.x", -1));
        assertEquals(0, replies("xx.........xx", -1));
        assertEquals(0, replies("xxxxxxxxxx.x.x", -1));
        assertEquals(1, replies("x.x.x.x...........xx.xx", -1));
    }

    @Test public void gazeRequiredFromFirstPressThroughReply() {
        for (int tick = 0; tick <= 14; tick++)
            assertEquals("tick " + tick, 0, replies("xx...xx", tick));
    }

    @Test public void noReplyBeforeLastReleaseAndPause() {
        SneakGreeting s = new SneakGreeting();
        for (int i = 0; i < 11; i++)
            assertFalse(s.update(i, i == 0 || i == 3, true));
        assertTrue(s.update(11, false, true));
    }
}
