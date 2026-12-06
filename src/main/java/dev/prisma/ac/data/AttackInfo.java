package dev.prisma.ac.data;

/**
 * Snapshot of a hit that landed, taken on the MAIN THREAD.
 *
 * The distance isn't the one at the instant of the hit, but the <b>minimum</b> among
 * the latest known positions of the target. It's lag compensation done
 * with minimal effort: the client hits where it saw the target a few
 * tens of milliseconds ago, and without accounting for that every high-ping player
 * would seem to have reach.
 */
public final class AttackInfo {

    private final double distance;
    private final double rawDistance;
    private final boolean lineOfSight;
    private final int ping;

    /** Outcome of the hit raycast: VISIBLE, BLOCKED or UNKNOWN (cannot be judged). */
    private final String visibility;
    /** The block that was in the way, if blocked. */
    private final String blocker;

    public AttackInfo(double distance, double rawDistance, boolean lineOfSight, int ping) {
        this(distance, rawDistance, lineOfSight, ping, lineOfSight ? "VISIBLE" : "BLOCKED", "");
    }

    public AttackInfo(double distance, double rawDistance, boolean lineOfSight, int ping,
                      String visibility, String blocker) {
        this.distance = distance;
        this.rawDistance = rawDistance;
        this.lineOfSight = lineOfSight;
        this.ping = ping;
        this.visibility = visibility;
        this.blocker = blocker == null ? "" : blocker;
    }

    /** false if the raycast could not be judged (eyes inside a block...). */
    public boolean isVisibilityKnown() {
        return !"UNKNOWN".equals(visibility);
    }

    public String getBlocker() {
        return blocker;
    }

    /**
     * True distance at the moment of the hit, without compensation.
     * Ghost hands uses this one: the lenient version is for reach, where what
     * matters is not accusing anyone unfairly, while here it only serves to tell
     * whether the hit was far enough away to make the raycast meaningful.
     */
    public double getRawDistance() {
        return rawDistance;
    }

    /** Minimum eye-to-target distance among the recent samples, in blocks. */
    public double getDistance() {
        return distance;
    }

    public boolean hasLineOfSight() {
        return lineOfSight;
    }

    public int getPing() {
        return ping;
    }

    // ---------- additional data, filled in by the main thread before the checks ----------

    private double hitboxMiss = -1.0;
    private double hitboxMissVanilla = -1.0;
    private Boolean critical;

    /**
     * By how much the view misses the target's hitbox (vanilla margin
     * included), in the most favorable case. 0 = it hits; -1 = cannot be judged.
     */
    public double getHitboxMiss() {
        return hitboxMiss;
    }

    /** Same as above, but against the exact hitbox without margin. */
    public double getHitboxMissVanilla() {
        return hitboxMissVanilla;
    }

    public void setHitboxMiss(double miss, double missVanilla) {
        this.hitboxMiss = miss;
        this.hitboxMissVanilla = missVanilla;
    }

    /** true/false if the server declared the hit critical; null if the API is missing. */
    public Boolean getCritical() {
        return critical;
    }

    public void setCritical(Boolean critical) {
        this.critical = critical;
    }
}
