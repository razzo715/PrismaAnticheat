package dev.prisma.ac.math;

/**
 * Immutable 2D vector. We use it for yaw (x) and pitch (y).
 */
public final class Vec2f {

    public static final Vec2f ZERO = new Vec2f(0.0f, 0.0f);

    private final float x;
    private final float y;

    public Vec2f(float x, float y) {
        this.x = x;
        this.y = y;
    }

    public float getX() {
        return x;
    }

    public float getY() {
        return y;
    }

    /** Signed delta: to - from. */
    public Vec2f subtract(Vec2f other) {
        return new Vec2f(this.x - other.x, this.y - other.y);
    }

    /**
     * "Absolute" delta: |abs(a) - abs(b)|.
     * Used for the GCD: it removes the sign without breaking the quantization,
     * because the client accumulates mouse movement as an absolute value.
     */
    public Vec2f absDelta(Vec2f other) {
        return new Vec2f(
                Math.abs(Math.abs(this.x) - Math.abs(other.x)),
                Math.abs(Math.abs(this.y) - Math.abs(other.y))
        );
    }

    @Override
    public String toString() {
        return "(" + x + ", " + y + ")";
    }
}
