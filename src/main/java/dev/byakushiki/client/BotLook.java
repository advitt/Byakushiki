package dev.byakushiki.client;

import dev.byakushiki.bot.BotManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.entity.EntityPose;
import net.minecraft.util.math.MathHelper;
import java.util.WeakHashMap;

/** One visual pose per client entity and render time, shared with custom renderers. */
public final class BotLook {
    private BotLook() {}
    private static final WeakHashMap<AbstractClientPlayerEntity,LookAnimation> poses=new WeakHashMap<>();

    public record Frame(float body,float head,float pitch,float gazeX,float gazeY,
                        boolean attentive,int focus,long speechEnd) {}

    public static Frame sample(AbstractClientPlayerEntity player,float delta) {
        if (MinecraftClient.getInstance().getServer()==null) return null;
        var bot=BotManager.getBot(player.getGameProfile().getName());
        if (bot==null || !bot.getUuid().equals(player.getUuid())) return null;
        var pose=poses.computeIfAbsent(player,p->new LookAnimation(p.getUuid().hashCode()));
        double now=player.age+(double)delta;
        if (pose.frame!=null && pose.time==now) return pose.frame;
        pose.time=now;
        pose.updateIdle(bot.getIdleTicks());
        var attention=bot.attention();
        boolean standing=player.getPose()==EntityPose.STANDING && !player.hasVehicle()
                && player.limbAnimator.getSpeed(delta)<.08f;
        float head=pose.head.sample(MathHelper.lerpAngleDegrees(delta,player.prevHeadYaw,player.headYaw)
                +pose.glanceYaw(pose.idleTime(delta)),now,true);
        float pitch=pose.pitch.sample(pose.glancePitch(player.getPitch(delta),pose.idleTime(delta)),now,false);
        float body=pose.body.sample(now/20,MathHelper.lerpAngleDegrees(delta,player.prevBodyYaw,player.bodyYaw),
                head,standing,attention.engaged());
        return pose.frame=new Frame(body,head,pitch,attention.gazeX(),attention.gazeY(),
                attention.engaged(),attention.focusSerial(),attention.speechEnd());
    }
}
