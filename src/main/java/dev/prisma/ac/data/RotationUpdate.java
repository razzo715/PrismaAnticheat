package dev.prisma.ac.data;

import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.math.Vec2f;

/**
 * A single rotation transition: from where it was looking to where it looks now.
 * It is created once per packet and passed to all the checks.
 */
public final class RotationUpdate {

    private final PlayerData data;
    private final Vec2f from;
    private final Vec2f to;
    private final Vec2f delta;
    private final Vec2f absDelta;

    public RotationUpdate(PlayerData data, Vec2f from, Vec2f to) {
        this.data = data;
        this.from = from;
        this.to = to;
        // Yaw can jump from 179 to -179: without wrapping we would get a delta of 358 degrees.
        this.delta = new Vec2f(
                MathUtil.wrapDegrees(to.getX() - from.getX()),
                to.getY() - from.getY()
        );
        this.absDelta = to.absDelta(from);
    }

    public PlayerData getData() {
        return data;
    }

    public Vec2f getFrom() {
        return from;
    }

    public Vec2f getTo() {
        return to;
    }

    /** Signed delta (yaw already "wrapped"). */
    public Vec2f getDelta() {
        return delta;
    }

    /** Absolute delta, the one we use for the GCD. */
    public Vec2f getAbsDelta() {
        return absDelta;
    }

    public float getDeltaYaw() {
        return delta.getX();
    }

    public float getDeltaPitch() {
        return delta.getY();
    }

    public float getAbsDeltaYaw() {
        return absDelta.getX();
    }

    public float getAbsDeltaPitch() {
        return absDelta.getY();
    }

    /** true if the player did not move the mouse in this tick. */
    public boolean isStationary() {
        return delta.getX() == 0.0f && delta.getY() == 0.0f;
    }
}
