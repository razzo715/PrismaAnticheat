package dev.prisma.ac.data;

import dev.prisma.ac.math.MathUtil;

/**
 * Determines the player's mouse "quantum": how many degrees the view
 * turns for each mouse step.
 *
 * The client turns the steps (integers) into degrees by multiplying them by
 * a factor that depends only on the sensitivity, so every rotation of a
 * real mouse is an integer multiple of that factor (up to the float
 * error). Knowing it is useful to the other checks, and if a rotation is NOT a
 * multiple, it did not come from a mouse.
 *
 * <h3>v10: any sensitivity, not just 201 values</h3>
 * Up to v9 the candidates were the 201 integer values of the slider (0-200%).
 * But the client's slider is continuous: dragged with the mouse it moves in
 * steps of 1/142 (width 150 pixels minus the borders), with the GUI at scale 2
 * or 3 in halves or thirds of a pixel, with the arrow keys in float steps, and
 * options.txt can be edited by hand. Of those values only 0%, 100% and 200%
 * fall on the old grid: for all the other players the quantum never locked.
 * Effects, measured on the bench with the simulated human at a shifted
 * sensitivity:
 * <ul>
 *   <li>quantization check off for them, and now and then a false lock
 *       (a candidate that by coincidence explains 12 rotations) followed by a
 *       "break": flag and hits cancelled;</li>
 *   <li>pattern check without the small-movement filter and with the
 *       tight threshold for non-quantized players: it flagged up to 100% of them.</li>
 * </ul>
 * MX uses a table of 1/142 steps; here we go further and the quantum is
 * derived directly from the data, whatever it is:
 * <ol>
 *   <li>at least 12 pitch rotations are collected;</li>
 *   <li>the smallest one is k steps for some k: for k = 1, 2, ... 64 we
 *       try quantum = minimum / k, estimate the number of steps of each
 *       rotation, refine the quantum with least squares and check
 *       that ALL rotations are multiples of it within the float error;</li>
 *   <li>the LARGEST quantum that explains them all wins (if q explains them,
 *       so does q/2: the true one is the larger);</li>
 *   <li>once locked, the quantum keeps refining with every confirmed
 *       rotation;</li>
 *   <li>the window of the last 60 samples SLIDES: a zoom or a few
 *       seconds of controller leave the window and it locks with the
 *       new samples (previously a single odd sample ruined the attempt);</li>
 *   <li>the spyglass divides the quantum by 8: those samples are ignored;</li>
 *   <li>when the lock breaks, if all the recent history is explained by
 *       a smaller quantum, the lock was on one of its multiples: it is corrected
 *       without flagging.</li>
 * </ol>
 * A truly continuous input (trackpad, controller) has no quantum that
 * explains 12 rotations: the probability that one manages it by chance is below
 * 1 in 10^13 even in the worst case (high pitch, minimum sensitivity).
 *
 * <h3>The three situations to tell apart</h3>
 * <ul>
 *   <li><b>Sensitivity change</b>: the quantum breaks and a new one locks
 *       right away. No repeated flag.</li>
 *   <li><b>Non-quantized input</b>: NOTHING ever locks, right
 *       from the start. Not a cheater; the quantization checks are
 *       turned off for them.</li>
 *   <li><b>Cheat</b>: it had a stable quantum, it breaks, and the attempts to
 *       relearn fail one after another. Every failed attempt is a
 *       signal, as long as the rotations stay off the quantum.</li>
 * </ul>
 *
 * <h3>0.11: the cheat keeps being flagged</h3>
 * In 0.10.0, at the third failed attempt the player became "not
 * quantized" and the check went silent: an aimbot gave a single flag and then
 * nothing. Since 0.11 it no longer gives up on its own: after the first failed
 * attempt the following ones last {@link #SUSPECT_BUDGET} samples instead of 60,
 * and each one is a signal, for as long as the aimbot stays on (as in
 * 0.8, but without the grid of 201 values). The honest case that resembles
 * this (switching to a controller, a zoom mod always active) is
 * recognized by the check: if the attempts also fail OUTSIDE
 * combat it calls {@link #giveUp()}. A killaura only rotates while
 * fighting; outside of combat the mouse is the real one again and the quantum
 * locks again.
 */
public final class SensitivityResolver {

    /** Minimum samples before we trust the lock. */
    private static final int SAMPLES_TO_LOCK = 12;
    /** Beyond this many samples without a lock, the attempt has failed. */
    private static final int LEARNING_BUDGET = 60;
    /** 0.11: samples per attempt after the first failed one (more frequent signal). */
    private static final int SUSPECT_BUDGET = 30;
    /** The maximum number of steps the smallest rotation seen can be worth. */
    private static final int MAX_COUNTS = 64;
    /** Minimum and maximum quantum of the client (slider at 0% and at 200%). */
    private static final double MIN_QUANTUM = MathUtil.quantum(0) * 0.999;
    private static final double MAX_QUANTUM = MathUtil.quantum(MathUtil.SENSITIVITY_STEPS - 1) * 1.001;
    /** Relative error of the client's two float products, with margin. */
    private static final double PRODUCT_ERROR = 2.5e-7;
    /**
     * Allowed roundings on the rotation, in ulps of the angle.
     *
     * The client adds the steps to the float rotation on EVERY FRAME, and each
     * addition rounds by half an ulp. They do not cancel out: adding the same
     * small increment many times (1 step per frame, high fps) always errs on
     * the same side. At 1000 fps that is 50 additions per tick, up to 25 ulps;
     * 64 covers up to 2500 fps with an 8 kHz mouse. A cheat that writes
     * computed rotations falls inside by chance less than once in 20
     * even at 60 degrees of pitch and minimum sensitivity: it breaks anyway
     * within a few samples. The tolerance does NOT depend on the number of steps:
     * if it grew with the steps, the quantum q/2 (double the steps) would have a
     * wider tolerance than q and would win exactly when a rotation
     * grazes q's limit. This way, rotations explained by q/2 are always
     * explained by q too, and the larger one is always chosen.
     */
    private static final double FRAME_ULPS = 64.0;

    /** Maximum error allowed for a rotation (angle -> ulp). */
    static double tolerance(double delta, double ulp) {
        return FRAME_ULPS * ulp + delta * PRODUCT_ERROR;
    }

    /**
     * 0.12 (rounding): is the movement {@code delta} an integer number of
     * steps of the quantum {@code q}, with the float roundings the client
     * does frame by frame? Same tolerance as the lock, plus the error of the
     * quantum estimate (one millionth per step). Zero counts as a multiple.
     */
    public static boolean fitsQuantum(double delta, double angleMagnitude, double q) {
        double abs = Math.abs(delta);
        double ulp = Math.ulp((float) Math.max(Math.abs(angleMagnitude), 1.0));
        long k = Math.round(abs / q);
        return Math.abs(abs - k * q) <= tolerance(abs, ulp) + k * q * 1.0e-6;
    }

    /**
     * the slack around the nearest multiple of {@code q} that the float roundings of the client allow
     * for the movement {@code delta}, the same as the lock: {@link #tolerance} plus {@code perStep} for every step
     * (the error of the quantum estimate, see {@link #getUncertainty()}). A movement fits q when it is within this
     * of a multiple; the verdict says something only when q is many times this slack, otherwise any number fits by
     * chance.
     */
    public static double fitSlack(double delta, double angleMagnitude, double q, double perStep) {
        double abs = Math.abs(delta);
        double ulp = Math.ulp((float) Math.max(Math.abs(angleMagnitude), 1.0));
        long k = Math.round(abs / q);
        return tolerance(abs, ulp) + k * perStep;
    }

    // SLIDING window of the last samples (v10): a zoom, a
    // spyglass or a controller for a few seconds do not ruin the attempt,
    // they leave the window and it locks with the new ones.
    private final double[] learnDelta = new double[LEARNING_BUDGET];
    private final double[] learnUlp = new double[LEARNING_BUDGET];
    private int stored;
    private int head;
    /** samples since the last lost lock (or since the start) */
    private int samples;
    // sorted copies for tryLock (avoids allocations)
    private final double[] workDelta = new double[LEARNING_BUDGET];
    private final double[] workUlp = new double[LEARNING_BUDGET];

    private double quantum = -1.0;
    private double sumKD;
    private double sumKK;
    /** The most precise sample bounds the true quantum within +- this, per step. */
    private double perCount;

    private boolean everLocked;
    private boolean unquantized;
    private int relearnFailures;

    public SensitivityResolver() {
        reset();
    }

    private void reset() {
        this.samples = 0;
        this.stored = 0;
        this.head = 0;
        this.quantum = -1.0;
        this.sumKD = 0.0;
        this.sumKK = 0.0;
        this.perCount = 0.0;
    }

    /**
     * Feeds a rotation to the resolver.
     *
     * @param delta          pitch movement, in degrees, already in absolute value
     * @param angleMagnitude magnitude of the angle involved, used for the float tolerance
     * @return true if this sample is a cheat signal
     */
    public boolean feed(double delta, double angleMagnitude) {
        double ulp = Math.ulp((float) Math.max(Math.abs(angleMagnitude), 1.0));
        if (quantum > 0.0) {
            return feedLocked(delta, ulp);
        }
        push(delta, ulp);
        samples++;
        if ((!unquantized || samples % 5 == 0) && relock()) {
            return false;
        }
        int budget = relearnFailures > 0 ? SUSPECT_BUDGET : LEARNING_BUDGET;
        if (samples >= budget) {
            samples = 0;
            return attemptFailed();
        }
        return false;
    }

    /** Adds to the sliding window (always, even when locked). */
    private void push(double delta, double ulp) {
        learnDelta[head] = delta;
        learnUlp[head] = ulp;
        head = (head + 1) % LEARNING_BUDGET;
        stored = Math.min(stored + 1, LEARNING_BUDGET);
    }

    /**
     * Tries to lock: first on the whole window, then only on the most
     * recent samples (the old ones may be from before a change: zoom, slider,
     * controller).
     */
    private boolean relock() {
        if (stored < SAMPLES_TO_LOCK) {
            return false;
        }
        int[] tries = {stored, Math.min(stored, 24), SAMPLES_TO_LOCK};
        int last = -1;
        for (int n : tries) {
            if (n == last) {
                continue;
            }
            last = n;
            if (tryLock(n)) {
                this.everLocked = true;
                this.unquantized = false;
                this.relearnFailures = 0;
                this.samples = 0;
                return true;
            }
        }
        return false;
    }

    private boolean feedLocked(double delta, double ulp) {
        long k = Math.round(delta / quantum);
        double tolerance = tolerance(delta, ulp);
        if (k >= 1L && Math.abs(delta - k * quantum) <= tolerance + k * uncertainty()) {
            accept(delta, k, tolerance);
            push(delta, ulp);
            return false;
        }
        // Spyglass: while looking through the spyglass the client uses the factor
        // without x8, i.e. q/8. The sample is ignored (does not confirm, does not break,
        // does not enter the window). Only if q/8 is sufficiently larger
        // than the tolerance not to let an arbitrary number pass by chance.
        double scoped = quantum / 8.0;
        if (scoped > 20.0 * tolerance) {
            long ks = Math.round(delta / scoped);
            if (ks >= 1L && Math.abs(delta - ks * scoped) <= tolerance + ks * (uncertainty() / 8.0)) {
                return false;
            }
        }
        push(delta, ulp);
        this.quantum = -1.0;
        this.sumKD = 0.0;
        this.sumKK = 0.0;
        this.perCount = 0.0;
        this.samples = 0;
        // Is all the recent history, this sample included, explained by
        // a smaller quantum? Then the lock was on one of its multiples (by
        // chance the first rotations all had an even number of steps): it is corrected
        // without flagging. A number written by a cheat does not agree with
        // dozens of real rotations.
        if (tryLock(stored)) {
            return false;
        }
        // Really broken: a slider change (it locks again within a dozen
        // samples) or a cheat just turned on. The window stays and cleans itself up
        // as it slides.
        return true;
    }

    /**
     * WEIGHTED least squares: a rotation near the horizon (pitch ~0,
     * very precise float) counts much more than one at 40 degrees, where the
     * float is off by a few millionths. Without weights the quantum was pulled
     * by the imprecise rotations and then rejected the precise ones.
     */
    private void accept(double delta, long k, double tolerance) {
        double w = 1.0 / (tolerance * tolerance);
        this.sumKD += w * k * delta;
        this.sumKK += w * k * k;
        this.quantum = sumKD / sumKK;
        this.perCount = Math.min(perCount, tolerance / k);
    }

    /**
     * Uncertainty of the estimated quantum, per step.
     *
     * Float errors are not random (see FRAME_ULPS), so they do not
     * average out: the mean of 12 samples is not 3.5 times more precise than one.
     * The honest bound is the most constraining sample: the true quantum lies
     * within its tolerance divided by its steps. Doubled for margin.
     */
    private double uncertainty() {
        return 2.0 * perCount;
    }

    /** Finds the largest quantum that explains the last n samples. */
    private boolean tryLock(int n) {
        for (int i = 0; i < n; i++) {
            int idx = ((head - 1 - i) % LEARNING_BUDGET + LEARNING_BUDGET) % LEARNING_BUDGET;
            workDelta[i] = learnDelta[idx];
            workUlp[i] = learnUlp[idx];
        }
        double[] learnDelta = this.workDelta;
        double[] learnUlp = this.workUlp;
        int samples = n;
        double smallest = Double.MAX_VALUE;
        for (int i = 0; i < samples; i++) {
            smallest = Math.min(smallest, learnDelta[i]);
        }
        for (int counts = 1; counts <= MAX_COUNTS; counts++) {
            double candidate = smallest / counts;
            if (candidate > MAX_QUANTUM) {
                continue;
            }
            if (candidate < MIN_QUANTUM) {
                break;
            }
            // three passes of weighted least squares: estimated steps -> refined quantum
            double q = candidate;
            double kd = 0.0;
            double kk = 0.0;
            boolean fits = true;
            for (int pass = 0; pass < 3 && fits; pass++) {
                kd = 0.0;
                kk = 0.0;
                for (int i = 0; i < samples && fits; i++) {
                    long k = Math.round(learnDelta[i] / q);
                    double tol = tolerance(learnDelta[i], learnUlp[i]);
                    double w = 1.0 / (tol * tol);
                    kd += w * k * learnDelta[i];
                    kk += w * k * k;
                    fits = k >= 1L;
                }
                if (fits) {
                    q = kd / kk;
                    fits = q >= MIN_QUANTUM && q <= MAX_QUANTUM;
                }
            }
            if (!fits) {
                continue;
            }
            double best = Double.MAX_VALUE;
            for (int i = 0; i < samples; i++) {
                long k = Math.round(learnDelta[i] / q);
                best = Math.min(best, tolerance(learnDelta[i], learnUlp[i]) / Math.max(1L, k));
            }
            double slack = 2.0 * best;
            for (int i = 0; i < samples && fits; i++) {
                long k = Math.round(learnDelta[i] / q);
                fits = k >= 1L && Math.abs(learnDelta[i] - k * q) <= tolerance(learnDelta[i], learnUlp[i]) + k * slack;
            }
            if (fits) {
                this.quantum = q;
                this.sumKD = kd;
                this.sumKK = kk;
                this.perCount = best;
                return true;
            }
        }
        return false;
    }

    /** 60 samples without managing to lock. We decide what it means. */
    private boolean attemptFailed() {
        if (!everLocked) {
            // Nothing has ever locked since the start of the session: non-quantized input.
            this.unquantized = true;
            return false;
        }
        // It had a quantum, it broke, and it cannot relearn one: the
        // signal of the cheat being turned on. 0.11: keep flagging at every
        // failed attempt (the check decides with giveUp() whether it is an input
        // that really changed, by looking at whether it also happens outside combat).
        this.relearnFailures++;
        return true;
    }

    /**
     * 0.11: the check saw the attempts fail outside combat too:
     * it is an input that really changed (controller, zoom mod
     * always active), not a killaura. From here on "not quantized" and no more
     * signals, until the mouse locks a quantum again.
     */
    public void giveUp() {
        this.everLocked = false;
        this.unquantized = true;
        this.relearnFailures = 0;
        this.samples = 0;
    }

    /** Neither locked nor declared non-quantized: it is still learning. */
    public boolean isLearning() {
        return quantum <= 0.0 && !unquantized;
    }

    public boolean isLocked() {
        return quantum > 0.0;
    }

    /** The locked rotation quantum, or -1. */
    public double getQuantum() {
        return quantum > 0.0 ? quantum : -1.0;
    }

    /** how far the locked quantum can be from the true one, per step (degrees), or -1. */
    public double getUncertainty() {
        return quantum > 0.0 ? uncertainty() : -1.0;
    }

    /** Sensitivity as a percentage as in the menu (0-200), or -1. */
    public double getPercent() {
        if (quantum <= 0.0) {
            return -1.0;
        }
        double slider = (Math.cbrt(quantum / 1.2) - 0.2) / 0.6;
        return Math.max(0.0, Math.min(200.0, slider * 200.0));
    }

    /** This player's input is not quantized: quantization checks off. */
    public boolean isUnquantized() {
        return unquantized;
    }

    public boolean hasEverLocked() {
        return everLocked;
    }

    public int getRelearnFailures() {
        return relearnFailures;
    }

    /** Compatibility with the old messages: 1 if locked, 0 if not. */
    public int getAliveCount() {
        return quantum > 0.0 ? 1 : 0;
    }

    public int getSamples() {
        return samples;
    }
}
