package dev.byakushiki.api;

import net.minecraft.util.math.Vec3d;
import org.junit.Test;
import static org.junit.Assert.*;

public class HandWalkTest {
    @Test public void classifyStepsJumpsAndUnsafeDrops() {
        for (double rise:new double[]{-1,-.5,0,.0625,.5,.6})
            assertEquals(HandWalk.Route.WALK,HandWalk.transition(rise,.6));
        assertEquals(HandWalk.Route.JUMP,HandWalk.transition(1,.6));
        for (double rise:new double[]{Double.NEGATIVE_INFINITY,-1.5,1.5})
            assertEquals(HandWalk.Route.BLOCKED,HandWalk.transition(rise,.6));
    }

    @Test public void delayedMovementPacketDoesNotCauseSuddenStop() {
        var step=new Vec3d(.02,0,.21);
        assertEquals(step,HandWalk.pace(step,Vec3d.ZERO));
        assertEquals(step,HandWalk.pace(Vec3d.ZERO,step.multiply(2)));
        assertEquals(step,HandWalk.pace(step.multiply(2),Vec3d.ZERO));
        assertEquals(Vec3d.ZERO,HandWalk.pace(Vec3d.ZERO,Vec3d.ZERO));
    }

    @Test public void walkMatchesPaceAndBrakesAtStop() {
        var step=new Vec3d(0,0,.216);
        var velocity=step.multiply(.546);
        assertEquals(step,HandWalk.drive(Vec3d.ZERO,step,velocity));
        assertTrue(HandWalk.drive(Vec3d.ZERO,Vec3d.ZERO,velocity).dotProduct(step)<0);
        var behind=new Vec3d(0,0,.45);
        assertTrue(HandWalk.drive(behind,step,velocity).length()>step.length());
    }

    @Test public void turnKeepsClearOfPlayer() {
        var radial=new Vec3d(0,0,1);
        for (int sign:new int[]{-1,1}) {
            var next=HandWalk.arc(radial,new Vec3d(sign,0,0));
            assertEquals(1,next.length(),.001);
            assertTrue(next.x*sign>.5 && next.z>.7);
        }
    }
}
