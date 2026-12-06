package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Aim determinism: the aim is a function of the situation.
 *
 * <h3>The idea</h3>
 * Any aim computed by a program, a hand-written formula or a trained model, known or not, gives the same step in
 * the same situation: same error toward the target, same speed it was already turning at, same distance. A hand
 * does not: with the same picture on the screen two steps of a hand differ by a good part of their size (motor
 * noise, attention, the grip of the moment). The test does not need to know the formula: it only measures how
 * much the step varies among situations that are alike.
 *
 * <h3>What is measured</h3>
 * Every client tick in combat, as for the reaction check: the target as the client was drawing it, the error of
 * the view toward it (yaw and pitch, before the step), the step of the previous tick, the distance, how fast the
 * two players move (the sum of both horizontal speeds, an input of the trained aim models), and the step of this
 * tick. Over the last {@code samples} moving ticks, for each step the {@code neighbors} ticks most alike in those
 * six numbers predict it with a local linear fit (the step of a smooth function changes linearly between close
 * situations); the residual is how far the step is from that prediction. The score of a block is the median
 * residual divided by the median step: near 0 for a function (only its added noise remains), large for a hand.
 *
 * <h3>Any fight, and the pitch on its own</h3>
 * Until config 42 only ticks of the same fight were compared, within {@code maxNeighborDistance}: on the real
 * recordings (LiquidBounce AI aim, and the legit players) too few neighbours were left and the check never gave a
 * score. Now the neighbours come from every fight of the block, with no distance limit by default
 * ({@code maxNeighborDistance} 0): a function stays the same function from one fight to the next.
 * <p>
 * The AI aim with weights the server does not know (retrained by the player) adds
 * the Interpolation correction, whose random speed on yaw hides the function there; the pitch keeps it. So the
 * pitch is also scored on its own: median pitch residual divided by the median pitch step, the step floored at one
 * mouse quantum (the client rounds the step to it). It is only computed with a median pitch step of at least
 * {@code minPitchQuanta} quanta: a hand that keeps the pitch almost still moves it by one or two quanta, and there
 * the residual is all rounding.
 * <p>
 * The pitch rule is OFF by default ({@code maxPitchScore} 0). On the real recordings (bench Traccia) it separates:
 * retrained AI 0.28 at the lowest, legit players never below 0.62; tested value 0.40. But on the AuraSim bench it
 * flags simulated humans whose pitch is very smooth (an exact controller), so it waits for more legit recordings.
 * With the factory settings the retrained AI aim is not caught.
 * <p>
 * Without a locked mouse quantum (controller, gamepad mod, touch screen: the view turns by a stick value times the
 * sensitivity, a smooth function with no rounding) the check gives no verdict.
 *
 * <h3>First phase</h3>
 * Alerts off by default: the flags only go to the flag log, so the thresholds are chosen on real players before
 * anyone is warned.
 */
public final class AimDeterminismCheck extends Check {

    /** Features per sample: yaw error, pitch error, previous yaw step, previous pitch step, distance, speeds. */
    private static final int F = 6;
    private static final int CAP = 400;

    /** Bench only: receives the score of every evaluated block. In production null. */
    public static volatile java.util.function.DoubleConsumer testScores;
    /** Bench only: receives the pitch score of every evaluated block that has one. In production null. */
    public static volatile java.util.function.DoubleConsumer testPitchScores;

    private final ClientEntityView view;

    private final double[][] feat = new double[CAP][F];
    private final double[][] step = new double[CAP][2];
    private double lastEyeX;
    private double lastEyeZ;
    private double lastTargetX;
    private double lastTargetZ;
    private int count;
    private int next;
    private int fresh;

    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private boolean haveLast;
    private int lastTargetId = Integer.MIN_VALUE;
    private float lastYaw;
    private float lastPitch;
    private double lastStepYaw;
    private double lastStepPitch;

    public AimDeterminismCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "determinism");
        this.view = view;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case MOVE:
                // this tick's step starts from the position before the movement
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
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        if (!judgeable()) {
            haveLast = false;
            if (!data.isInCombat((long) setting("resetMs", 30000.0))) {
                count = 0;
                next = 0;
                fresh = 0;
            }
            return;
        }
        int id = data.getLastAttackedEntityId();
        double[] shown = view.displayCenter(id);
        if (shown == null || shown[3] > setting("maxSpread", 1.0)) {
            haveLast = false;
            return;
        }
        double dx = shown[0] - eyeX;
        double dz = shown[2] - eyeZ;
        double distance = Math.sqrt(dx * dx + dz * dz);
        if (distance < setting("minDistance", 1.2) || distance > setting("maxDistance", 6.0)
                || Math.abs(pitch) > 80.0f) {
            haveLast = false;
            return;
        }
        if (!haveLast || id != lastTargetId) {
            lastTargetId = id;
            lastYaw = yaw;
            lastPitch = pitch;
            lastStepYaw = 0.0;
            lastStepPitch = 0.0;
            lastEyeX = eyeX;
            lastEyeZ = eyeZ;
            lastTargetX = shown[0];
            lastTargetZ = shown[2];
            haveLast = true;
            return;
        }
        // how fast both move (horizontal, blocks per tick): an input of the trained aim models
        double speeds = Math.hypot(eyeX - lastEyeX, eyeZ - lastEyeZ)
                + Math.hypot(shown[0] - lastTargetX, shown[2] - lastTargetZ);
        lastEyeX = eyeX;
        lastEyeZ = eyeZ;
        lastTargetX = shown[0];
        lastTargetZ = shown[2];
        // the error toward the target's body as the client draws it, before this tick's step
        double bearing = Math.toDegrees(Math.atan2(-dx, dz));
        double elevation = -Math.toDegrees(Math.atan2(shown[1] + 0.9 - (eyeY + 1.62), distance));
        double errYaw = MathUtil.wrapDegrees((float) (bearing - lastYaw));
        double errPitch = elevation - lastPitch;
        double stepYaw = MathUtil.wrapDegrees(yaw - lastYaw);
        double stepPitch = pitch - lastPitch;
        double prevYaw = lastStepYaw;
        double prevPitch = lastStepPitch;
        lastYaw = yaw;
        lastPitch = pitch;
        lastStepYaw = stepYaw;
        lastStepPitch = stepPitch;
        double move = Math.abs(stepYaw) + Math.abs(stepPitch);
        if (Math.abs(errYaw) > setting("maxError", 30.0) || Math.abs(stepYaw) > 60.0
                || move < setting("minStep", 0.05)) {
            return; // looking elsewhere, a flick, or standing still: not aiming
        }
        double[] f = feat[next];
        f[0] = errYaw;
        f[1] = errPitch;
        f[2] = prevYaw;
        f[3] = prevPitch;
        f[4] = distance;
        f[5] = speeds;
        step[next][0] = stepYaw;
        step[next][1] = stepPitch;
        next = (next + 1) % CAP;
        count = Math.min(count + 1, CAP);
        fresh++;
        int window = (int) Math.max(60, Math.min(CAP, setting("samples", 240.0)));
        if (count >= window && fresh >= (int) setting("every", 80.0)) {
            fresh = 0;
            evaluate(window);
        }
    }

    private boolean judgeable() {
        if (!isEnabled() || !data.hasTickClock() || !data.isTickViewSettled() || !view.isAcking()) {
            return false;
        }
        if (data.getUuid().getMostSignificantBits() == 0L) {
            return false; // Bedrock via Floodgate: consoles have aim assist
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

    /** The score of the last {@code window} samples, and the verdict. */
    private void evaluate(int window) {
        dev.prisma.ac.data.SensitivityResolver resolver = data.getSensitivity();
        if (!resolver.isLocked() || resolver.isUnquantized() || resolver.getQuantum() <= 0.0) {
            // no mouse quantum: a controller, a gamepad mod or a touch screen turns the view by a stick value
            // times the sensitivity, a smooth function of the input with no rounding; it is not judged
            return;
        }
        double[] scores = score(window, (int) Math.max(8, setting("neighbors", 32.0)));
        if (scores == null) {
            return;
        }
        double score = scores[0];
        double pitchScore = scores[1];
        java.util.function.DoubleConsumer sink = testScores;
        if (sink != null) {
            sink.accept(score);
        }
        java.util.function.DoubleConsumer pitchSink = testPitchScores;
        if (pitchSink != null && !Double.isNaN(pitchScore)) {
            pitchSink.accept(pitchScore);
        }
        double limit = setting("maxScore", 0.15);
        double pitchLimit = setting("maxPitchScore", 0.0); // 0 = pitch rule off (factory)
        data.debug("&7determinism " + MathUtil.round(score, 3) + " pitch "
                + (Double.isNaN(pitchScore) ? "-" : String.valueOf(MathUtil.round(pitchScore, 3))) + " ("
                + window + " steps, limits " + MathUtil.round(limit, 3) + " / " + MathUtil.round(pitchLimit, 3) + ")");
        if (score < limit) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t(
                    "stesso passo nelle stesse situazioni: scarto ", "same step in the same situations: residual ")
                    + Math.round(score * 100.0) + dev.prisma.ac.gui.Lang.t("% del passo (", "% of the step (")
                    + window + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
        } else if (pitchLimit > 0.0 && !Double.isNaN(pitchScore) && pitchScore < pitchLimit) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t(
                    "stesso passo verticale nelle stesse situazioni: scarto ",
                    "same vertical step in the same situations: residual ")
                    + Math.round(pitchScore * 100.0)
                    + dev.prisma.ac.gui.Lang.t("% del passo di pitch (", "% of the pitch step (")
                    + window + dev.prisma.ac.gui.Lang.t(" tick)", " ticks)"));
        } else {
            decreaseBuffer(setting("decay", 0.5));
        }
    }

    /**
     * Median leave-one-out residual of a local linear fit over the {@code k} nearest samples, divided by the median
     * step; and the same on the pitch alone (NaN when it cannot be judged, see the class comment). Null when too few
     * samples have enough close neighbours.
     */
    private double[] score(int window, int k) {
        int n = Math.min(window, count);
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) {
            idx[i] = (next - 1 - i + CAP * 2) % CAP;
        }
        // scales: what "alike" means for each feature (degrees, degrees per tick, blocks)
        double[] scale = {setting("errorScale", 2.0), setting("errorScale", 2.0), setting("speedScale", 1.5),
                setting("speedScale", 1.5), setting("distanceScale", 0.6), setting("moveScale", 0.1)};
        double maxDistance = setting("maxNeighborDistance", 0.0);
        double[] residuals = new double[n];
        double[] sizes = new double[n];
        double[] pitchResiduals = new double[n];
        double[] pitchSizes = new double[n];
        int used = 0;
        double[] d2 = new double[n];
        int[] order = new int[n];
        for (int a = 0; a < n; a++) {
            double[] fa = feat[idx[a]];
            for (int b = 0; b < n; b++) {
                if (a == b) {
                    d2[b] = Double.POSITIVE_INFINITY;
                    continue;
                }
                double[] fb = feat[idx[b]];
                double s = 0.0;
                for (int j = 0; j < F; j++) {
                    double v = (fa[j] - fb[j]) / scale[j];
                    s += v * v;
                }
                d2[b] = s;
            }
            int found = nearest(d2, order, k, maxDistance);
            if (found < k) {
                continue;
            }
            double r = 0.0;
            for (int axis = 0; axis < 2; axis++) {
                double predicted = localFit(fa, order, found, idx, axis);
                double res = Math.abs(step[idx[a]][axis] - predicted);
                r += res;
                if (axis == 1) {
                    pitchResiduals[used] = res;
                }
            }
            residuals[used] = r;
            sizes[used] = Math.abs(step[idx[a]][0]) + Math.abs(step[idx[a]][1]);
            pitchSizes[used] = Math.abs(step[idx[a]][1]);
            used++;
        }
        if (used < Math.max(30, n / 3)) {
            return null;
        }
        double size = median(sizes, used);
        if (size <= 1e-6) {
            return null;
        }
        double pitchScore = Double.NaN;
        double quantum = data.getSensitivity().getQuantum();
        double pitchSize = median(pitchSizes, used);
        if (quantum > 0.0 && pitchSize >= setting("minPitchQuanta", 3.0) * quantum) {
            pitchScore = median(pitchResiduals, used) / Math.max(pitchSize, quantum);
        }
        return new double[]{median(residuals, used) / size, pitchScore};
    }

    /**
     * The k nearest (by d2), within the distance limit ({@code maxDistance <= 0}: no limit), into order[0..];
     * returns how many.
     */
    private static int nearest(double[] d2, int[] order, int k, double maxDistance) {
        double limit = maxDistance > 0.0 ? maxDistance * maxDistance : Double.MAX_VALUE;
        int found = 0;
        int worst = -1;
        for (int b = 0; b < d2.length; b++) {
            double v = d2[b];
            if (v > limit) {
                continue;
            }
            if (found < k) {
                order[found++] = b;
                if (found == k) {
                    worst = worstOf(d2, order, k);
                }
            } else if (v < d2[order[worst]]) {
                order[worst] = b;
                worst = worstOf(d2, order, k);
            }
        }
        return found;
    }

    private static int worstOf(double[] d2, int[] order, int k) {
        int worst = 0;
        for (int i = 1; i < k; i++) {
            if (d2[order[i]] > d2[order[worst]]) {
                worst = i;
            }
        }
        return worst;
    }

    /**
     * Least squares over the neighbours: step = c0 + c . (features - target features), ridge-stabilized; the
     * prediction at the sample is c0.
     */
    private double localFit(double[] target, int[] order, int found, int[] idx, int axis) {
        int p = F + 1;
        double[][] xtx = new double[p][p];
        double[] xty = new double[p];
        double[] x = new double[p];
        for (int i = 0; i < found; i++) {
            double[] f = feat[idx[order[i]]];
            x[0] = 1.0;
            for (int j = 0; j < F; j++) {
                x[j + 1] = f[j] - target[j];
            }
            double y = step[idx[order[i]]][axis];
            for (int r = 0; r < p; r++) {
                xty[r] += x[r] * y;
                for (int c = 0; c < p; c++) {
                    xtx[r][c] += x[r] * x[c];
                }
            }
        }
        for (int r = 1; r < p; r++) {
            xtx[r][r] += 1e-3 * found; // ridge: a neighbourhood that is flat on one feature stays solvable
        }
        double[] coef = solve(xtx, xty);
        if (coef == null) {
            double mean = 0.0;
            for (int i = 0; i < found; i++) {
                mean += step[idx[order[i]]][axis];
            }
            return mean / found;
        }
        return coef[0];
    }

    /** Gaussian elimination with partial pivoting; null if singular. */
    private static double[] solve(double[][] a, double[] b) {
        int n = b.length;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) {
                if (Math.abs(m[r][col]) > Math.abs(m[pivot][col])) {
                    pivot = r;
                }
            }
            if (Math.abs(m[pivot][col]) < 1e-12) {
                return null;
            }
            double[] tmp = m[col];
            m[col] = m[pivot];
            m[pivot] = tmp;
            for (int r = 0; r < n; r++) {
                if (r == col) {
                    continue;
                }
                double factor = m[r][col] / m[col][col];
                for (int c = col; c <= n; c++) {
                    m[r][c] -= factor * m[col][c];
                }
            }
        }
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = m[i][n] / m[i][i];
        }
        return out;
    }

    private static double median(double[] values, int n) {
        double[] copy = java.util.Arrays.copyOf(values, n);
        java.util.Arrays.sort(copy);
        return n % 2 == 1 ? copy[n / 2] : (copy[n / 2 - 1] + copy[n / 2]) / 2.0;
    }
}
