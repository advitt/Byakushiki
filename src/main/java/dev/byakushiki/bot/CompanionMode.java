package dev.byakushiki.bot;

public enum CompanionMode {
    FOLLOW, SIDE, COMPANION, WAIT, WANDER;

    public boolean local() {
        return this == WAIT || this == WANDER;
    }

    public String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
