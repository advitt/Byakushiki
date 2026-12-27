package dev.byakushiki.client;

/** Render-only torso heading. Keep the world-space gaze independent of shoulder movement. */
public final class BodyTurn {
    private double last=Double.NaN,heading,anchor;
    private boolean holding;

    private static double gap(double a,double b) {
        return Math.IEEEremainder(a-b,360);
    }

    public float sample(double seconds,float body,float head,boolean standing) {
        return sample(seconds,body,head,standing,false);
    }

    public float sample(double seconds,float body,float head,boolean standing,boolean attentive) {
        double dt=seconds-last;
        last=seconds;
        if (!(dt>=0 && dt<=.5)) {
            holding=false;
            heading=anchor=body;
            dt=0;
        } else if (dt==0) return (float)heading;

        // Different engage/release angles keep the shoulders stable around the turn threshold.
        double neck=gap(head,heading);
        if (standing && attentive && !holding) {
            // While tracking a subject the head leads. A small glance need not turn the feet.
            holding=true;
            anchor=heading;
        } else if (!standing || !attentive && (Math.abs(neck)<20 || Math.abs(gap(head,body))<12)) holding=false;
        else if (!holding && Math.abs(neck)>30) {
            holding=true;
            anchor=heading;
        }
        if (holding) {
            double offset=gap(head,anchor);
            anchor+=offset-Math.clamp(offset,-43,43);
        }
        double target=holding ? anchor : body;
        double step=gap(target,heading);
        double response=standing ? .13 : .045;
        heading+=step*(1-Math.exp(-dt/response));
        return (float)heading;
    }
}
