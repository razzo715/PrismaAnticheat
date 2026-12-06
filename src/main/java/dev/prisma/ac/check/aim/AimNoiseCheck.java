package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;

import java.util.Arrays;

/**
 * CHECK - The shape of the aim's noise, and how many different steps it uses (ideas from MX, rewritten).
 *
 * <h3>A - shape of the noise (Kolmogorov-Smirnov)</h3>
 * How the step changes from one rotation to the next (the "jerk"). A hand changes its step mostly a little and now
 * and then a lot: corrections, flicks, a grip that shifts; the distribution has long tails, close to an
 * exponential. An aim that adds random noise to a computed step draws it from a uniform or gaussian generator:
 * bounded, without tails. Over {@code noiseSamples} moving rotations in combat the jerks are scaled by their median
 * and compared, with the Kolmogorov-Smirnov distance, to an exponential and to a half-normal with the same median:
 * suspicious when the half-normal fits clearly better ({@code gaussRatio}). MX computed a "KS test" against the
 * identity function, which only measured how big the jumps were; this is the comparison of two shapes.
 *
 * <h3>B - poverty of values (Shannon entropy)</h3>
 * Over {@code distinctSamples} rotations turning fast (above {@code minTurn} degrees per rotation on average), how
 * many different yaw steps there are, in mouse counts when the sensitivity is locked: a hand turning fast almost
 * never repeats the exact same step; an aim with a fixed speed, or few speeds, does. Suspicious below
 * {@code maxEntropy} of the entropy a window of all different steps would have.
 *
 * Alerts off by default: the flags only go to the flag log, so the thresholds are chosen on real players first.
 */
public final class AimNoiseCheck extends Check {

    /** Bench only: {D to the half-normal, D to the exponential} of every evaluated window. In production null. */
    public static volatile java.util.function.Consumer<double[]> testShapes;
    /** Bench only: the normalized entropy of every evaluated window. In production null. */
    public static volatile java.util.function.DoubleConsumer testEntropy;

    private static final double LN2 = Math.log(2.0);
    /** Half-normal with median 1: sigma = 1 / 0.6744898 (the median of |N(0,1)|). */
    private static final double SIGMA = 1.0 / 0.6744897501960817;

    private final double[] jerks = new double[512];
    private int jerkCount;
    private double lastStep = Double.NaN;

    private final double[] steps = new double[256];
    private int stepCount;
    private double turnSum;

    public AimNoiseCheck(PlayerData data) {
        super(data, "Aim", "noise");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (!data.isInCombat((long) setting("combatWindow", 3000.0)) || data.getUuid().getMostSignificantBits() == 0L) {
            reset();
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            lastStep = Double.NaN;
            return;
        }
        double yaw = update.getDeltaYaw();
        double absYaw = Math.abs(yaw);
        if (absYaw < 0.01 || absYaw > 30.0) {
            lastStep = Double.NaN; // standing still or a flick: neither is the aim's running noise
            return;
        }
        SensitivityResolver resolver = data.getSensitivity();
        boolean counts = resolver.isLocked() && !resolver.isUnquantized() && resolver.getQuantum() > 0.0;
        double step = counts ? Math.round(yaw / resolver.getQuantum()) : Math.round(yaw * 100.0) / 100.0;

        if (!Double.isNaN(lastStep)) {
            jerks[jerkCount++] = Math.abs(step - lastStep);
            int need = (int) Math.max(40, Math.min(jerks.length, setting("noiseSamples", 160.0)));
            if (jerkCount >= need) {
                judgeShape(jerkCount);
                jerkCount = 0;
            }
        }
        lastStep = step;

        steps[stepCount++] = step;
        turnSum += absYaw;
        int window = (int) Math.max(10, Math.min(steps.length, setting("distinctSamples", 20.0)));
        if (stepCount >= window) {
            judgeEntropy(stepCount, turnSum / stepCount);
            stepCount = 0;
            turnSum = 0.0;
        }
    }

    private void reset() {
        jerkCount = 0;
        stepCount = 0;
        turnSum = 0.0;
        lastStep = Double.NaN;
    }

    // ------------------------------------------------------------------
    // A - shape of the noise
    // ------------------------------------------------------------------

    private void judgeShape(int n) {
        double[] x = Arrays.copyOf(jerks, n);
        Arrays.sort(x);
        double median = n % 2 == 1 ? x[n / 2] : (x[n / 2 - 1] + x[n / 2]) / 2.0;
        if (median <= 0.0) {
            return; // more than half the steps repeat the previous one: no running noise to judge
        }
        double gauss = 0.0;
        double expo = 0.0;
        for (int i = 0; i < n; i++) {
            double v = x[i] / median;
            // ties (whole mouse counts): the empirical CDF jumps from i/n to (i+1)/n at the same value
            double low = (double) i / n;
            double high = (double) (i + 1) / n;
            double g = erf(v / (SIGMA * Math.sqrt(2.0)));
            double e = 1.0 - Math.exp(-v * LN2);
            gauss = Math.max(gauss, Math.max(Math.abs(high - g), Math.abs(g - low)));
            expo = Math.max(expo, Math.max(Math.abs(high - e), Math.abs(e - low)));
        }
        java.util.function.Consumer<double[]> sink = testShapes;
        if (sink != null) {
            sink.accept(new double[]{gauss, expo});
        }
        double ratio = setting("gaussRatio", 0.5);
        data.debug("&7noise A: KS half-normal " + MathUtil.round(gauss, 3) + ", exponential " + MathUtil.round(expo, 3));
        if (gauss < expo * ratio && expo >= setting("minExpoDistance", 0.15)) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t(
                    "A: rumore senza code (KS gauss ", "A: noise without tails (KS gauss ") + MathUtil.round(gauss, 3)
                    + dev.prisma.ac.gui.Lang.t(", esponenziale ", ", exponential ") + MathUtil.round(expo, 3) + ")");
        } else {
            decreaseBuffer(setting("decay", 0.5));
        }
    }

    /** Abramowitz-Stegun 7.1.26 (error below 1.5e-7, plenty for a distance between CDFs). */
    private static double erf(double z) {
        double t = 1.0 / (1.0 + 0.3275911 * Math.abs(z));
        double y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t
                + 0.254829592) * t * Math.exp(-z * z);
        return z >= 0 ? y : -y;
    }

    // ------------------------------------------------------------------
    // B - poverty of values
    // ------------------------------------------------------------------

    private void judgeEntropy(int n, double meanTurn) {
        if (meanTurn < setting("minTurn", 2.5)) {
            return; // slow aim: a mouse repeats small steps by itself
        }
        double[] x = Arrays.copyOf(steps, n);
        Arrays.sort(x);
        double entropy = 0.0;
        int run = 1;
        for (int i = 1; i <= n; i++) {
            if (i < n && x[i] == x[i - 1]) {
                run++;
                continue;
            }
            double p = (double) run / n;
            entropy -= p * Math.log(p) / LN2;
            run = 1;
        }
        double normalized = entropy / (Math.log(n) / LN2);
        java.util.function.DoubleConsumer sink = testEntropy;
        if (sink != null) {
            sink.accept(normalized);
        }
        data.debug("&7noise B: entropy " + MathUtil.round(normalized, 3) + " turning " + MathUtil.round(meanTurn, 1));
        if (normalized < setting("maxEntropy", 0.0)) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t(
                    "B: pochi passi diversi girando veloce (entropia ", "B: few different steps while turning fast (entropy ")
                    + Math.round(normalized * 100.0) + "%)");
        } else {
            decreaseBuffer(setting("decay", 0.5));
        }
    }
}
