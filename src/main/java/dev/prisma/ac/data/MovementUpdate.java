package dev.prisma.ac.data;

/**
 * A position transition. Used by movement checks such as fly.
 *
 * v4: also carries the absolute position (high jump and long jump need it to
 * measure height from take-off), the horizontal collision flag that the
 * 1.21.2+ client sends in the packet, and how many client ticks the
 * packet covers.
 */
public final class MovementUpdate {

    private final double deltaX;
    private final double deltaY;
    private final double deltaZ;
    private final double deltaXZ;
    private final boolean onGround;

    private final double x;
    private final double y;
    private final double z;
    private final boolean horizontalCollision;
    private final int ticks;
    private final boolean ticksExact;

    /** Compatibility (tests and old code): one tick, unknown position. */
    public MovementUpdate(double deltaX, double deltaY, double deltaZ,
                          double deltaXZ, boolean onGround) {
        this(deltaX, deltaY, deltaZ, deltaXZ, onGround, 0.0, 0.0, 0.0, false, 1, false);
    }

    public MovementUpdate(double deltaX, double deltaY, double deltaZ,
                          double deltaXZ, boolean onGround,
                          double x, double y, double z,
                          boolean horizontalCollision, int ticks, boolean ticksExact) {
        this.deltaX = deltaX;
        this.deltaY = deltaY;
        this.deltaZ = deltaZ;
        this.deltaXZ = deltaXZ;
        this.onGround = onGround;
        this.x = x;
        this.y = y;
        this.z = z;
        this.horizontalCollision = horizontalCollision;
        this.ticks = Math.max(1, ticks);
        this.ticksExact = ticksExact;
    }

    public double getDeltaX() {
        return deltaX;
    }

    public double getDeltaZ() {
        return deltaZ;
    }

    public double getDeltaY() {
        return deltaY;
    }

    public double getDeltaXZ() {
        return deltaXZ;
    }

    public boolean isOnGround() {
        return onGround;
    }

    public double getX() {
        return x;
    }

    public double getY() {
        return y;
    }

    public double getZ() {
        return z;
    }

    /** The client declares it hit a wall in this tick (1.21.2+). */
    public boolean isHorizontalCollision() {
        return horizontalCollision;
    }

    /**
     * How many client ticks this packet covers. Normally 1: the client
     * sends a position on every tick in which it moves.
     */
    public int getTicks() {
        return ticks;
    }

    /**
     * true if {@link #getTicks()} comes from the client's tick end packets
     * (1.21.2+) and is therefore exact; false if it is an estimate from the clock.
     */
    public boolean isTicksExact() {
        return ticksExact;
    }
}
