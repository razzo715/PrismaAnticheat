package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Kill Aura: reaction time (0.11).
 *
 * <h3>The one thing a killaura cannot fake</h3>
 * A killaura computes the rotation every tick from the target's position
 * <i>of that tick</i>: if the opponent changes direction (strafe), the aim
 * changes direction in the same tick. A hand does not: between the image on the
 * screen and the mouse at least 100-150 ms pass (2-3 ticks), usually 150-250.
 * It does not depend on HOW it rotates (constant, interpolated, random, rounded to the
 * mouse quantum): only WHEN the rotation responds to the target matters.
 *
 * <h3>What is measured</h3>
 * At every client tick (1.21.2+, or the movement packet of a 1.9 - 1.21.1 client) the target's position is taken
 * <b>as the client was drawing it</b> in that tick (the same entity replica
 * used by triggerbot and backtrack: sent positions + transactions +
 * 3-step interpolation, so ping does not matter) and we compute how much
 * its direction, as seen from the player's eyes, has shifted due to the
 * target's movement ONLY (the player's own movement is known to their hand,
 * and is removed by using the same eye position before and after).
 *
 * Then we look at how the ACCELERATIONS respond: the change in the player's rotation
 * speed against the change in the target's speed,
 * at delays from -1 to 8 ticks, on yaw and pitch. Accelerations, not
 * speeds: a target that strafes straight can be followed even by eye
 * (constant, predictable speed); the moment it turns cannot, and that is where you see
 * who reacts immediately. The response is estimated with a regression on all the
 * delays together (see {@link #evaluate()}):
 * <ul>
 *   <li>killaura: almost all of the response is within one tick (delays -1, 0,
 *       1: -1 if it uses the position after the interpolation step, 1 if the
 *       client processed the position one tick later);</li>
 *   <li>human: at delay 2-6, nothing within one tick.</li>
 * </ul>
 * Every 100 combat ticks (with memory of the previous blocks, ~25 s) the
 * block is marked if the response within 50 ms is statistically certain
 * (z >= 5) and is most of the response (>= 55%). Three suspicious blocks
 * close together make the flag.
 *
 * <h3>Bench (./gradlew bancoAura)</h3>
 * Simulated humans (delay 100-250 ms, who anticipate, with a trembling
 * hand, slow, who strafe and compensate for their own movement, an opponent
 * that follows them): 0 flags in 133 hours, network from 15 to 300 ms. Aura at constant
 * speed or lock-on: 100% in 2 minutes, even with the GCD fix; interpolated
 * 70-95%; with a random factor 75-100%.
 *
 * <h3>Honest limits</h3>
 * An aura that deliberately delays its aim by 3 or more ticks passes (it is also a
 * much worse aura). On 1.9 - 1.21.1 clients only windows that are surely one tick, with the replica back in step:
 * a window merging ticks standing still would shorten the measured delay, so it breaks the history.
 * Bedrock players (Floodgate) are excluded: consoles have aim assist.
 */
public final class KillAuraReactionCheck extends Check {

    /**
     * Measured delays: from -LEAD to MAX_LAG. Negative delays longer than
     * -1 do not count for the verdict: they serve to absorb the correlation of
     * those who "anticipate" for an honest reason. Example: in circle duels
     * the opponent follows the player's strafe with a 150-300 ms delay,
     * and the player's hand IMMEDIATELY compensates for their own movement: their
     * rotation ends up correlated with target changes 3-6 ticks LATER.
     * Without these coefficients that correlation partly ended up in
     * delays -1/0 (target changes are correlated between nearby ticks).
     */
    private static final int LEAD = 6;
    private static final int MAX_LAG = 8;
    private static final int LAGS = LEAD + MAX_LAG + 1;
    /** Index of the delay-0 coefficient. */
    private static final int ZERO = LEAD;
    /** History needed: a(m) with m = k-LEAD, alpha from m+LEAD to m-MAX_LAG-2. */
    private static final int HIST = LEAD + MAX_LAG + 3;

    /**
     * Only for the bench: receives every evaluated block
     * {instant gain, z, instant share, b(-LEAD) ... b(8)}. In production null.
     */
    public static volatile java.util.function.Consumer<double[]> testBlocks;

    private final ClientEntityView view;

    // tick history: omega = player rotation, tau = shift
    // of the target's direction due to the target alone, for yaw and
    // pitch. Index 0 = now.
    private final double[] omega = new double[HIST];
    private final double[] tau = new double[HIST];
    private final double[] omegaPitch = new double[HIST];
    private final double[] tauPitch = new double[HIST];
    private int filled;

    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private float lastYaw;
    private float lastPitch;
    private boolean haveYaw;
    private int lastTargetId = Integer.MIN_VALUE;
    private double lastTargetX;
    private double lastTargetY;
    private double lastTargetZ;

    // accumulators of the current block: normal equations of the regression
    // a(m) = sum_L b(L) * alpha(m - L), L from -LEAD to MAX_LAG
    private final double[][] xtx = new double[LAGS][LAGS];
    private final double[] xta = new double[LAGS];
    private final double[] x = new double[LAGS];
    private double sumA;
    private double sumT;
    /** ticks in the current block */
    private int samples;
    /** observations in the regression (two per tick, with the memory of the previous blocks) */
    private double observations;

    // 0.12.1: the same normal equations with the assist check's longer memory (only when assist is set)
    private final double[][] slowXtx = new double[LAGS][LAGS];
    private final double[] slowXta = new double[LAGS];
    private double slowSumA;
    private double slowObservations;

    /** 0.12.1: receives the delay-0 coefficient of every block (aim assist); null = none. */
    private final AimAssistCheck assist;

    public KillAuraReactionCheck(PlayerData data, ClientEntityView view) {
        this(data, view, null);
    }

    public KillAuraReactionCheck(PlayerData data, ClientEntityView view, AimAssistCheck assist) {
        super(data, "Combat", "reaction");
        this.view = view;
        this.assist = assist;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case MOVE:
                // This tick's rotation starts from the position BEFORE the
                // movement: snapshot it now.
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                } finally {
                    moveSeen = false;
                }
                break;
            default:
                break;
        }
    }

    private void endTick() {
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        if (!judgeable()) {
            breakHistory();
            if (!data.isInCombat((long) setting("resetMs", 30000.0))) {
                // no hit for 30 s: the next fight does not
                // mix with this one (the short pauses of a fight do)
                resetBlock();
                resetSlow();
            }
            return;
        }
        int id = data.getLastAttackedEntityId();
        double[] shown = view.displayCenter(id);
        // large offset between the candidates: we don't know in which tick the client
        // saw the last position, the delay cannot be measured
        if (shown == null || shown[3] > setting("maxSpread", 1.0)) {
            breakHistory();
            return;
        }
        double dx = shown[0] - eyeX;
        double dz = shown[2] - eyeZ;
        double distance = Math.sqrt(dx * dx + dz * dz);
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        if (distance < setting("minDistance", 1.2) || distance > setting("maxDistance", 6.0)
                || Math.abs(pitch) > 80.0f) {
            breakHistory();
            return;
        }
        // eyes: 1.62 standing (crouching 1.27: for the DIFFERENCES in
        // direction the exact height matters very little); the target's
        // point at half height
        double eye = eyeY + 1.62;
        double aimY = shown[1] + 0.9;
        if (id != lastTargetId || !haveYaw) {
            lastTargetId = id;
            lastTargetX = shown[0];
            lastTargetY = shown[1];
            lastTargetZ = shown[2];
            lastYaw = yaw;
            lastPitch = pitch;
            haveYaw = true;
            filled = 0;
            return;
        }
        // target direction now and at the previous tick, from the SAME eyes:
        // only the shift due to the target remains
        double now = bearing(dx, dz);
        double before = bearing(lastTargetX - eyeX, lastTargetZ - eyeZ);
        double t = MathUtil.wrapDegrees((float) (now - before));
        // the sent yaw has no bounds (360 more is the same direction)
        double w = MathUtil.wrapDegrees(yaw - lastYaw);
        double beforeDistance = Math.hypot(lastTargetX - eyeX, lastTargetZ - eyeZ);
        double tp = elevation(aimY - eye, distance) - elevation(lastTargetY + 0.9 - eye, beforeDistance);
        double wp = pitch - lastPitch;
        lastTargetX = shown[0];
        lastTargetY = shown[1];
        lastTargetZ = shown[2];
        lastYaw = yaw;
        lastPitch = pitch;
        if (Math.abs(t) > 25.0 || Math.abs(w) > 90.0 || Math.abs(tp) > 25.0) {
            // jump (teleport, target that disappears and reappears, spinning
            // around): the previous history is not comparable
            filled = 0;
            return;
        }
        System.arraycopy(omega, 0, omega, 1, HIST - 1);
        System.arraycopy(tau, 0, tau, 1, HIST - 1);
        System.arraycopy(omegaPitch, 0, omegaPitch, 1, HIST - 1);
        System.arraycopy(tauPitch, 0, tauPitch, 1, HIST - 1);
        omega[0] = w;
        tau[0] = t;
        omegaPitch[0] = wp;
        tauPitch[0] = tp;
        if (filled < HIST) {
            filled++;
        }
        if (filled < HIST) {
            return;
        }
        accumulate();
        if (samples >= (int) setting("blockTicks", 100.0) && sumT >= setting("minEnergy", 12.0)) {
            evaluate();
        } else if (samples >= (int) setting("blockTicks", 100.0) * 4) {
            // four blocks without enough target movement: we
            // start over (fights far apart in time are not mixed)
            resetBlock();
            resetSlow();
        }
    }

    /**
     * m = k-LEAD (the target changes up to LEAD ticks after m are needed).
     *
     * The accelerations are over TWO ticks (current speed minus that of
     * two ticks ago): the server sends a player's position every 2 ticks
     * and with little jitter the drawn speed alternates full ticks and empty
     * ticks. That alternation makes delays L and L+2 indistinguishable (the
     * regression gave meaningless coefficients +1 -1 +1 ...); the difference
     * over two ticks cancels it exactly, and a hand does not follow it anyway.
     */
    private void accumulate() {
        // yaw and pitch are two observations of the same model: the aim
        // responds to the target with the same delay on both axes
        accumulate(omega, tau);
        accumulate(omegaPitch, tauPitch);
        samples++;
    }

    private void accumulate(double[] om, double[] ta) {
        double a = om[LEAD] - om[LEAD + 2];
        // alpha(m - L) = tau(m-L) - tau(m-L-2); with m = index LEAD, L from -LEAD to MAX_LAG
        for (int lag = -LEAD; lag <= MAX_LAG; lag++) {
            int i = LEAD + lag;
            x[lag + LEAD] = ta[i] - ta[i + 2];
        }
        for (int i = 0; i < LAGS; i++) {
            xta[i] += x[i] * a;
            for (int j = 0; j <= i; j++) {
                xtx[i][j] += x[i] * x[j];
            }
        }
        sumA += a * a;
        if (assist != null) {
            for (int i = 0; i < LAGS; i++) {
                slowXta[i] += x[i] * a;
                for (int j = 0; j <= i; j++) {
                    slowXtx[i][j] += x[i] * x[j];
                }
            }
            slowSumA += a * a;
            slowObservations++;
        }
        sumT += x[ZERO] * x[ZERO];
        observations++;
    }

    /**
     * Regression (least squares) of the player's acceleration on the
     * target's accelerations at all delays together: the coefficients
     * b(L) are the player's response to a target change L ticks
     * earlier. All together and not one at a time because the target changes
     * are correlated with each other (interpolation spreads a turn over 3 ticks,
     * updates every 2 ticks give an alternation): with simple
     * correlations a human responding at 3 ticks also "polluted" delays 0-1.
     * <ul>
     *   <li>instant gain = b(-1) + b(0): 1 for a lock-on, s for
     *       an interpolation with factor s, ~0 for a hand;</li>
     *   <li>z = instant gain / its standard error: how
     *       certain it is that it is not zero.</li>
     * </ul>
     */
    private void evaluate() {
        double[][] m = new double[LAGS][LAGS];
        double ridge = 0.0;
        for (int i = 0; i < LAGS; i++) {
            ridge += xtx[i][i];
        }
        ridge = ridge / LAGS * 1e-6 + 1e-12;
        for (int i = 0; i < LAGS; i++) {
            for (int j = 0; j <= i; j++) {
                m[i][j] = xtx[i][j];
                m[j][i] = xtx[i][j];
            }
            m[i][i] += ridge;
        }
        double[][] inv = invert(m);
        if (inv == null) {
            resetBlock();
            return;
        }
        double[] b = new double[LAGS];
        for (int i = 0; i < LAGS; i++) {
            for (int j = 0; j < LAGS; j++) {
                b[i] += inv[i][j] * xta[j];
            }
        }
        double explained = 0.0;
        for (int i = 0; i < LAGS; i++) {
            explained += b[i] * xta[i];
        }
        double residual = Math.max(sumA - explained, 1e-9) / Math.max(1.0, observations - LAGS);
        // "instant" response: within one tick (delays -1, 0, 1). A hand does not
        // respond to what it sees in less than 100 ms; delay 1 covers the
        // killaura when the client saw the position one tick later.
        double instant = 0.0;
        double variance = 0.0;
        for (int i = ZERO - 1; i <= ZERO + 1; i++) {
            instant += b[i];
            for (int j = ZERO - 1; j <= ZERO + 1; j++) {
                variance += inv[i][j];
            }
        }
        variance *= residual;
        double z = variance > 0.0 ? instant / Math.sqrt(variance) : 0.0;
        // "human" response (2-6 ticks later): for a hand it is almost all of the
        // gain, for a lock-on it is zero, for an interpolation the tail
        double delayed = 0.0;
        for (int lag = 2; lag <= 6; lag++) {
            delayed += Math.max(0.0, b[ZERO + lag]);
        }
        double share = instant / (Math.abs(instant) + delayed + 1e-9);

        if (assist != null) {
            // the same-tick coefficient over the long memory, and its standard error
            double[] slow = sameTick(slowXtx, slowXta, slowSumA, slowObservations);
            if (slow != null) {
                assist.onBlock(b[ZERO], slow[0], slow[1]);
            }
            double keep = assist.memory();
            for (double[] row : slowXtx) {
                for (int j = 0; j < row.length; j++) {
                    row[j] *= keep;
                }
            }
            for (int i = 0; i < slowXta.length; i++) {
                slowXta[i] *= keep;
            }
            slowSumA *= keep;
            slowObservations *= keep;
        }
        java.util.function.Consumer<double[]> sink = testBlocks;
        if (sink != null) {
            double[] out = new double[3 + LAGS];
            out[0] = instant;
            out[1] = z;
            out[2] = share;
            System.arraycopy(b, 0, out, 3, LAGS);
            sink.accept(out);
        }

        if (z >= setting("minZ", 5.0) && share >= setting("minShare", 0.55)
                && instant >= setting("minGain", 0.2)) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0),
                    dev.prisma.ac.gui.Lang.t("risposta al bersaglio entro 50 ms: ", "response to target within 50 ms: ") + Math.round(share * 100.0) + dev.prisma.ac.gui.Lang.t("% (guadagno ", "% (gain ")
                            + MathUtil.round(instant, 2) + ", z=" + MathUtil.round(z, 1) + ")");
        } else {
            decreaseBuffer(setting("decay", 0.5));
        }
        // Memory: the next block keeps 80% of this one's data (effective
        // window ~5 blocks, 25 s of combat). The killaura accumulates
        // evidence and its z grows; for a hand it stays close to zero.
        fade(setting("memory", 0.8));
    }

    private void fade(double keep) {
        for (double[] row : xtx) {
            for (int j = 0; j < row.length; j++) {
                row[j] *= keep;
            }
        }
        for (int i = 0; i < xta.length; i++) {
            xta[i] *= keep;
        }
        sumA *= keep;
        sumT *= keep;
        observations *= keep;
        samples = 0;
    }

    /** The same inverse for the lure check's regression. */
    static double[][] invertMatrix(double[][] a) {
        return invert(a);
    }

    /** Gauss-Jordan inverse with partial pivoting; null if singular. */
    private static double[][] invert(double[][] a) {
        int n = a.length;
        double[][] w = new double[n][2 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, w[i], 0, n);
            w[i][n + i] = 1.0;
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) {
                if (Math.abs(w[r][col]) > Math.abs(w[pivot][col])) {
                    pivot = r;
                }
            }
            if (Math.abs(w[pivot][col]) < 1e-15) {
                return null;
            }
            double[] tmp = w[col];
            w[col] = w[pivot];
            w[pivot] = tmp;
            double div = w[col][col];
            for (int j = 0; j < 2 * n; j++) {
                w[col][j] /= div;
            }
            for (int r = 0; r < n; r++) {
                if (r != col && w[r][col] != 0.0) {
                    double f = w[r][col];
                    for (int j = 0; j < 2 * n; j++) {
                        w[r][j] -= f * w[col][j];
                    }
                }
            }
        }
        double[][] out = new double[n][n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(w[i], n, out[i], 0, n);
        }
        return out;
    }

    /** The long-memory equations and the assist check start a new fight from scratch. */
    private void resetSlow() {
        if (assist == null) {
            return;
        }
        for (double[] row : slowXtx) {
            java.util.Arrays.fill(row, 0.0);
        }
        java.util.Arrays.fill(slowXta, 0.0);
        slowSumA = 0.0;
        slowObservations = 0.0;
        assist.reset();
    }

    /**
     * The delay-0 coefficient of the regression on the given normal equations and its standard error,
     * or null if the system is singular. Same ridge and residual as {@link #evaluate()}.
     */
    private static double[] sameTick(double[][] lower, double[] vec, double sumSq, double obs) {
        double[][] m = new double[LAGS][LAGS];
        double ridge = 0.0;
        for (int i = 0; i < LAGS; i++) {
            ridge += lower[i][i];
        }
        ridge = ridge / LAGS * 1e-6 + 1e-12;
        for (int i = 0; i < LAGS; i++) {
            for (int j = 0; j <= i; j++) {
                m[i][j] = lower[i][j];
                m[j][i] = lower[i][j];
            }
            m[i][i] += ridge;
        }
        double[][] inv = invert(m);
        if (inv == null) {
            return null;
        }
        double[] b = new double[LAGS];
        for (int i = 0; i < LAGS; i++) {
            for (int j = 0; j < LAGS; j++) {
                b[i] += inv[i][j] * vec[j];
            }
        }
        double explained = 0.0;
        for (int i = 0; i < LAGS; i++) {
            explained += b[i] * vec[i];
        }
        double residual = Math.max(sumSq - explained, 1e-9) / Math.max(1.0, obs - LAGS);
        return new double[]{b[ZERO], Math.sqrt(Math.max(0.0, inv[ZERO][ZERO] * residual))};
    }

    private void resetBlock() {
        for (double[] row : xtx) {
            java.util.Arrays.fill(row, 0.0);
        }
        java.util.Arrays.fill(xta, 0.0);
        sumA = 0.0;
        sumT = 0.0;
        samples = 0;
        observations = 0.0;
    }

    private void breakHistory() {
        filled = 0;
        haveYaw = false;
        lastTargetId = Integer.MIN_VALUE;
    }

    private boolean judgeable() {
        // 1.9 - 1.21.1: their movement packet closes the tick; a window that may hold ticks standing still would
        // shorten the measured lag, so only certain windows with the replica back in step (the others break the history)
        if (!isEnabled() || !data.hasTickClock() || !data.isTickViewSettled() || !view.isAcking()) {
            return false;
        }
        if (data.getUuid().getMostSignificantBits() == 0L) {
            // Bedrock via Floodgate: consoles have aim assist
            return false;
        }
        if (data.viewTurnedByServer() || data.isInVehicle() || data.isGliding()
                || data.isSpectator() || data.getCinematic().isCinematic()) {
            return false;
        }
        MovementContext c = data.getContext();
        if (c.riptiding) {
            return false;
        }
        return data.isInCombat((long) setting("combatWindow", 3000.0));
    }

    /** Minecraft pitch (positive downward) toward a point dy higher at distance d. */
    private static double elevation(double dy, double d) {
        return -Math.toDegrees(Math.atan2(dy, d));
    }

    /** Minecraft yaw toward (dx, dz). */
    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }
}
