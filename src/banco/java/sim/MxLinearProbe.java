package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;

/**
 * Bench only: the "linear" rule of MX 5.4's AimAnalysisCheck ("[Analysis] Invalid outliers"),
 * replayed on the rotations of a simulated session to measure how often it marks the humans and the cheats
 * before porting anything. Never registered in production: AuraSim adds it to the checks of its own sessions
 * ({@code ./gradlew bancoAura --args="mxlinear 20 120"}).
 *
 * <p>MX: within 3.5 s of the last attack, the yaw delta of every rotation goes into a window of 100. The
 * window is cut into 10 groups of 10; for each group, the population standard deviation of the fifth "jiff"
 * ({@code |abs(n) - abs(prev)|} five times over, 5 values left). The outliers are the 10 deviations with
 * |z| above 0.5. Suspicious when there is none, or exactly one between 10 and 100; MX flags from the second
 * suspicious window in a row.
 *
 * <p>The arithmetic is MX's, step by step (float jiff, double mean and variance in the same order), because
 * the "none" case hangs on it: with a population SD the squares of the z sum to 10, so whenever the 10
 * deviations are not all equal there is at least one outlier. "None" means ten equal deviations whose mean
 * comes back exactly (0/0, NaN); when the mean is off by one ulp every z is +-1 and all ten are outliers.
 */
final class MxLinearProbe extends Check {

    /** No outlier rule hit. */
    static final int CLEAN = 0;
    /** No outliers because the 10 deviations are equal (the standard deviation is 0): MX's NaN case. */
    static final int ZERO_VARIANCE = 1;
    /** No outliers with a deviation above 0: impossible on paper, counted to prove it. */
    static final int EMPTY = 2;
    /** Exactly one outlier, between 10 and 100. */
    static final int ONE_OUTLIER = 3;

    static final int WINDOW = 100;
    static final long COMBAT_MS = 3500L;

    /** The counts of one profile on one network, summed over its sessions. */
    static final class Tally {
        long windows;
        long zeroVariance;
        long empty;
        long oneOutlier;
        /** zero-variance windows with every yaw delta 0 (only the pitch moves) */
        long zvNoYaw;
        /** zero-variance windows with every |yaw delta| equal and above 0 (constant speed) */
        long zvConstant;
        /** zero-variance windows turning at least 2.5 degrees per rotation on average (noise B's minTurn) */
        long zvTurning;
        long sessions;
        long sessionsFlagged;
        long sessionsFlaggedGuarded;

        synchronized void add(int verdict, float[] yaws) {
            windows++;
            if (verdict == EMPTY) {
                empty++;
            } else if (verdict == ONE_OUTLIER) {
                oneOutlier++;
            } else if (verdict == ZERO_VARIANCE) {
                zeroVariance++;
                boolean noYaw = true;
                boolean constant = true;
                double turn = 0.0;
                for (float y : yaws) {
                    noYaw &= y == 0.0F;
                    constant &= Math.abs(y) == Math.abs(yaws[0]);
                    turn += Math.abs(y);
                }
                zvNoYaw += noYaw ? 1 : 0;
                zvConstant += constant && !noYaw ? 1 : 0;
                zvTurning += turn / yaws.length >= 2.5 ? 1 : 0;
            }
        }

        synchronized void endSession(MxLinearProbe probe) {
            sessions++;
            sessionsFlagged += probe.flags > 0 ? 1 : 0;
            sessionsFlaggedGuarded += probe.guardedFlags > 0 ? 1 : 0;
        }

        long suspicious() {
            return zeroVariance + empty + oneOutlier;
        }
    }

    private final Tally tally;
    private final float[] yaws = new float[WINDOW];
    private int count;
    private boolean query;
    private boolean guardedQuery;
    /** MX flags in this session. */
    int flags;
    /** Flags in this session if the zero-variance windows counted as clean (the guard of the issue). */
    int guardedFlags;

    MxLinearProbe(PlayerData data, Tally tally) {
        super(data, "Bench", "mxlinear");
        this.tally = tally;
    }

    @Override
    public void onRotation(RotationUpdate update) {
        // MX: return when now > lastAttack + 3500; the window is kept (not cleared) out of combat
        if (!data.isInCombat(COMBAT_MS)) {
            return;
        }
        yaws[count++] = update.getDeltaYaw();
        if (count < WINDOW) {
            return;
        }
        count = 0;
        int verdict = judge(yaws);
        tally.add(verdict, yaws);
        boolean suspicious = verdict != CLEAN;
        if (suspicious) {
            if (query) {
                flags++;
            }
            query = true;
        } else {
            query = false;
        }
        boolean guarded = suspicious && verdict != ZERO_VARIANCE;
        if (guarded) {
            if (guardedQuery) {
                guardedFlags++;
            }
            guardedQuery = true;
        } else {
            guardedQuery = false;
        }
    }

    /** MX's verdict on one window of 100 yaw deltas (any length that is a multiple of 10 works the same). */
    static int judge(float[] window) {
        int groups = window.length / 10;
        double[] deviations = new double[groups];
        for (int g = 0; g < groups; g++) {
            float[] r = new float[10];
            System.arraycopy(window, g * 10, r, 0, 10);
            for (int depth = 0; depth < 5; depth++) {
                r = jiff(r);
            }
            deviations[g] = Math.sqrt(variance(r));
        }
        // Statistics.getZScoreOutliers(resultDeviation, 0.5f)
        double mean = average(deviations);
        double sd = Math.sqrt(variance(deviations));
        int outliers = 0;
        double outlier = 0.0;
        for (double d : deviations) {
            double z = (d - mean) / sd;
            if (Math.abs(z) > 0.5) {
                outliers++;
                outlier = d;
            }
        }
        if (outliers == 0) {
            return sd == 0.0 || Double.isNaN(sd) ? ZERO_VARIANCE : EMPTY;
        }
        if (outliers == 1 && Math.abs(outlier) > 10 && Math.abs(outlier) < 100) {
            return ONE_OUTLIER;
        }
        return CLEAN;
    }

    /** One pass of Statistics.getJiffDelta: |abs(n) - abs(prev)| in float, one value shorter. */
    private static float[] jiff(float[] r) {
        float[] out = new float[r.length - 1];
        for (int i = 1; i < r.length; i++) {
            out[i - 1] = Math.abs(Math.abs(r[i]) - Math.abs(r[i - 1]));
        }
        return out;
    }

    /** Statistics.getVariance: population, sum of the doubles over the count, Math.pow of the gaps. */
    private static double variance(float[] x) {
        double sum = 0.0;
        for (float v : x) {
            sum += v;
        }
        double average = sum / x.length;
        double variance = 0.0;
        for (float v : x) {
            variance += Math.pow(v - average, 2.0);
        }
        return variance / x.length;
    }

    private static double variance(double[] x) {
        double sum = 0.0;
        for (double v : x) {
            sum += v;
        }
        double average = sum / x.length;
        double variance = 0.0;
        for (double v : x) {
            variance += Math.pow(v - average, 2.0);
        }
        return variance / x.length;
    }

    /** Statistics.getAverage (NaN becomes 0). */
    private static double average(double[] x) {
        double sum = 0.0;
        for (double v : x) {
            sum += v;
        }
        double result = sum / x.length;
        return Double.isNaN(result) ? 0 : result;
    }
}
