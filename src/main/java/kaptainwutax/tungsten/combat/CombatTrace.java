package kaptainwutax.tungsten.combat;

/**
 * Minimal diagnostic trace stub for ported Tungsten pathing logs.
 */
public final class CombatTrace {
    public static volatile String hostGoal = "-";
    public static volatile String hostOwner = "-";
    public static volatile boolean hostPathing = false;
    public static volatile float hostPrio = 0f;
    public static volatile String hostTask = "-";

    private CombatTrace() {
    }
}
