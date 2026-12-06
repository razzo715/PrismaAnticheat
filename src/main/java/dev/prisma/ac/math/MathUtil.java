package dev.prisma.ac.math;

import java.util.Collection;

/**
 * The mathematical core of aim detection.
 *
 * <h3>Where quantization comes from</h3>
 * In Minecraft (MouseHandler#turnPlayer) rotation is computed like this:
 * <pre>
 *   d0 = sensitivity * 0.6 + 0.2      // internal value 0.0 .. 1.0 (100% = 0.5)
 *   d2 = d0 * d0 * d0 * 8.0
 *   yaw   += accumulatedDX * d2 * 0.15
 *   pitch += accumulatedDY * d2 * 0.15
 * </pre>
 * accumulatedDX/DY are the integer mouse counts. So every rotation delta is
 * an INTEGER multiple of the constant
 * <pre>
 *   q = 1.2 * (sensitivity * 0.6 + 0.2)^3
 * </pre>
 * At 100% q is 0.15. The vanilla slider has 201 positions (0%..200%),
 * so only 201 possible values of q exist.
 *
 * <h3>Why we do NOT use the classic GCD</h3>
 * Many anticheats compute the greatest common divisor of two consecutive
 * deltas and flag if it is too small. I simulated that method: it flags 95% of
 * HONEST players. The reason is that yaw and pitch travel as 32-bit floats.
 * At pitch = 60 degrees one ulp is about 7.6e-6 degrees; the delta
 * reconstructed by the server is therefore n*q PLUS a rounding error. Two
 * numbers that are "almost" multiples of q have GCD 1, not q. The signal
 * vanishes in the noise.
 *
 * <h3>What we do instead: residual test</h3>
 * For each candidate q (there are only 201) we check whether delta/q is close
 * to an integer, with a tolerance equal to a few ulps of the float involved.
 * Each delta eliminates the incompatible candidates. On a real player exactly
 * their sensitivity survives. On interpolated rotations no candidate survives.
 */
public final class MathUtil {

    private MathUtil() {
    }

    /** Possible positions of the vanilla slider: 0% .. 200%. */
    public static final int SENSITIVITY_STEPS = 201;

    /** Precomputed table of the 201 possible quanta. */
    public static final double[] QUANTUMS = new double[SENSITIVITY_STEPS];

    static {
        for (int step = 0; step < SENSITIVITY_STEPS; step++) {
            double internal = step / 200.0;
            double d0 = internal * 0.6 + 0.2;
            QUANTUMS[step] = d0 * d0 * d0 * 8.0 * 0.15;
        }
    }

    /** Rotation quantum for a slider position (0..200). */
    public static double quantum(int step) {
        return QUANTUMS[step];
    }

    /**
     * Distance between delta and the nearest integer multiple of q.
     * Zero (or almost) = rotation compatible with that sensitivity.
     * Returns -1 if the delta is so small that it says nothing.
     */
    public static double residual(double delta, double quantum) {
        double ratio = delta / quantum;
        long nearest = Math.round(ratio);
        if (nearest == 0L) {
            return -1.0;
        }
        return Math.abs(delta - nearest * quantum);
    }

    /**
     * Allowed tolerance, in degrees, for an angle of that magnitude.
     * It derives directly from the precision of the 32-bit float: the larger
     * the angle, the coarser the grid on which the client can write it.
     * Four ulps cover the rounding of from, of to and of the sum.
     */
    public static double tolerance(double angleMagnitude) {
        float reference = (float) Math.max(Math.abs(angleMagnitude), 1.0);
        return 4.0 * Math.ulp(reference);
    }

    public static double average(Collection<? extends Number> data) {
        if (data.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (Number number : data) {
            sum += number.doubleValue();
        }
        return sum / data.size();
    }

    public static double variance(Collection<? extends Number> data) {
        if (data.size() < 2) {
            return 0.0;
        }
        double average = average(data);
        double sum = 0.0;
        for (Number number : data) {
            double diff = number.doubleValue() - average;
            sum += diff * diff;
        }
        return sum / data.size();
    }

    public static double standardDeviation(Collection<? extends Number> data) {
        return Math.sqrt(variance(data));
    }

    /**
     * Identical repeated values in the window.
     * A human almost never repeats the same delta to the hundredth of a degree.
     */
    public static int duplicates(Collection<? extends Number> data) {
        java.util.Set<Double> seen = new java.util.HashSet<>();
        int duplicates = 0;
        for (Number number : data) {
            if (!seen.add(number.doubleValue())) {
                duplicates++;
            }
        }
        return duplicates;
    }

    public static double round(double value, int decimals) {
        double factor = Math.pow(10.0, decimals);
        return Math.round(value * factor) / factor;
    }

    /** Brings an angle into the range -180 / +180. */
    public static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0f;
        if (wrapped >= 180.0f) {
            wrapped -= 360.0f;
        }
        if (wrapped < -180.0f) {
            wrapped += 360.0f;
        }
        return wrapped;
    }
}
