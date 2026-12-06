package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * CHECK - aim lure: the aim follows a decoy the player cannot see.
 *
 * <h3>The idea</h3>
 * During the lure test ({@code staff/test/LureTest}) a zombie that exists only in this player's client is put in
 * front of the crosshair, beyond the reach of a hit, invisible and silent, in segments: at the start of each one it
 * jumps to the crosshair line plus a sideways offset drawn at random, and stays there for {@code holdTicks} ticks.
 * The offsets are drawn by the server and cannot be seen, so a hand cannot follow them: the turns of an honest
 * player during a segment are independent of its offset. An aimbot or an aim assist that ranks the targets by the
 * angle from the crosshair to the center of their box (LiquidBounce Aimbot and KillAura, priority Direction, with
 * "Invisible" among the targets) takes the decoy, whose center is on the crosshair line, and turns toward it during
 * the segment, even a soft one: closing a share s of the gap every tick, after h ticks it has covered 1 - (1-s)^h.
 *
 * <h3>What is measured</h3>
 * The replica follows a phantom entity, never sent to the client, that receives the offset (x) and a segment counter
 * (z) in the same packets and transactions as the decoy: so it knows from which client tick the client draws each
 * segment, ping and interpolation included. For every segment: Y = the yaw turned in its first {@code earlyTicks}
 * ticks (an assist turns at once; a hand that saw the crosshair slide off its target corrects only after its reaction
 * time, so it cannot cancel the pull yet), X = its offset in degrees at the decoy's distance (an offset of +o along the
 * decoy's side turns the direction toward it by -o / distance), and two things a hand does follow: T = how much the
 * direction of the real target (the last entity hit) turned in those ticks, P = the yaw turned in the same number of
 * ticks just before the segment (the momentum of the hand).
 * <ul>
 *   <li>the hand's part is taken out first (least squares of Y on T, P and a constant: most of what a hand does in a
 *       fight); what is left, clamped to 2.5 robust standard deviations so that one flick cannot decide alone, is
 *       correlated with X. X is drawn at random and unseen, so for an honest player that score has mean 0 and a
 *       variance known exactly: z is a standard normal whatever the hand does. gain = the share of the decoy's jumps
 *       the view followed;</li>
 *   <li>the segments of the player's earlier tests count too, with weight {@code memory} per test.</li>
 * </ul>
 * <ul>
 *   <li><b>A</b>: gain >= {@code minGain} with z >= {@code minZ} after at least {@code minSegments} judged segments.</li>
 *   <li><b>B</b>: a hit on the decoy. It stands beyond the reach of any vanilla client and nothing honest aims at it.</li>
 * </ul>
 * Only while a lure test runs; not Bedrock, not 1.8 clients (1.9 - 1.21.1: over windows that are surely one tick).
 * Does not punish by default.
 */
public final class LureCheck extends Check {

    /** The decoy's box (a zombie). */
    public static final double WIDTH = 0.6;
    public static final double HEIGHT = 1.95;
    /** Offsets of the last segments sent, by segment number. */
    private static final int RING = 64;
    private static final int MAX_SEGMENTS = 600;

    private final ClientEntityView view;

    /** Entity id of the decoy in this player's client, MIN_VALUE when no test runs. */
    private volatile int lureId = Integer.MIN_VALUE;
    /** The replica's phantom: x = offset, z = segment counter (never sent to the client). */
    private volatile int phantomId = Integer.MIN_VALUE;
    private double phantomZ0;
    /** Offsets (blocks) of the segments sent, ring by segment number; NaN = not sent. */
    private final double[] sentOffset = new double[RING];

    private boolean moveSeen;
    private double eyeX;
    private double eyeZ;
    private boolean have;
    private float lastYaw;
    /** The segment the client draws now, and what it has turned since it appeared. */
    private int segment = -1;
    private double segmentTurn;
    private double segmentDistance;
    private int segmentTicks;
    private boolean segmentClean;
    private double targetYawStart = Double.NaN;
    private double targetYawEarly = Double.NaN;
    private int targetAtStart = Integer.MIN_VALUE;
    /** The yaw turned in the first earlyTicks of the segment (before a hand can react to anything it saw in it). */
    private double earlyTurn;
    /** The turns of the last ticks (index 0 = newest), for the momentum before each segment. */
    private final double[] recentTurns = new double[8];
    private int recentFill;
    /** Yaw turned in the earlyTicks before the segment started, NaN if not all known. */
    private double momentum = Double.NaN;

    /** Judged segments {weight, X, Y, T, P}, the oldest first. */
    private final List<double[]> segments = new ArrayList<>();

    /** Segments of the running test (the report). */
    private int testSegments;
    private int lureHits;
    /** Alerts A of the running test, and the gain and z that made the last one. */
    private int flaggedThisTest;
    private double flagGain = Double.NaN;
    private double flagZ = Double.NaN;
    private double lastGain = Double.NaN;
    private double lastZ = Double.NaN;

    /** Bench only: every evaluation {gain, z, segments}. */
    public static volatile java.util.function.Consumer<double[]> testSink;
    /** Bench only: every judged segment {X, Y, T, P}. */
    public static volatile java.util.function.Consumer<double[]> testRowSink;

    public LureCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "lure");
        this.view = view;
    }

    // ------------------------------------------------------------------ the test

    /** The decoy is in the client with id {@code entityId}; the replica's {@code phantom} starts at z = {@code z0}. */
    public synchronized void beginTest(int entityId, int phantom, double z0) {
        fade(setting("memory", 0.9));
        flaggedThisTest = 0;
        lureId = entityId;
        phantomId = phantom;
        phantomZ0 = z0;
        java.util.Arrays.fill(sentOffset, Double.NaN);
        testSegments = 0;
        lureHits = 0;
        segment = -1;
        recentFill = 0;
        breakHistory();
    }

    /** Main thread: segment {@code index} was sent with this sideways offset (blocks). */
    public synchronized void onSegment(int index, double offset) {
        sentOffset[Math.floorMod(index, RING)] = offset;
    }

    /**
     * End of the test: last evaluation. @return {gain, z, segments of this test, segments in memory, hits on the decoy,
     * alerts A in this test}; when an alert came, gain and z are those that made it
     */
    public synchronized double[] endTest() {
        lureId = Integer.MIN_VALUE;
        phantomId = Integer.MIN_VALUE;
        breakHistory();
        evaluate(true);
        double total = 0.0;
        for (double[] s : segments) {
            total += s[0];
        }
        if (flaggedThisTest > 0) {
            return new double[]{flagGain, flagZ, testSegments, total, lureHits, flaggedThisTest};
        }
        return new double[]{lastGain, lastZ, testSegments, total, lureHits, 0};
    }

    public int getLureId() {
        return lureId;
    }

    /** Netty thread: a hit on the decoy (already cancelled by the listener). B. */
    public synchronized void onLureHit() {
        // only a hit beyond any vanilla reach counts: the eyes against the box the client draws, with half a block
        // for the step the server has not seen yet (the hit comes before the tick's movement)
        double[] drawn = view.displayCenter(lureId);
        if (drawn != null) {
            double eyeY = data.getLastY() + (data.getContext().packetSneaking ? 1.27 : 1.62);
            double near = Math.min(boxDistance(drawn[0], drawn[1], drawn[2], eyeY),
                    boxDistance(drawn[4], drawn[5], drawn[6], eyeY));
            if (near <= 3.5) {
                return;
            }
        }
        lureHits++;
        fail(dev.prisma.ac.gui.Lang.t("B: ha colpito l'esca invisibile oltre la portata", "B: hit the invisible decoy beyond reach"));
    }

    /** Distance from the eyes to the nearest point of the decoy's box with its feet at (x, feet, z). */
    private double boxDistance(double x, double feet, double z, double eyeY) {
        double ex = data.getLastX();
        double ez = data.getLastZ();
        double half = WIDTH / 2.0;
        double dx = Math.max(0.0, Math.abs(ex - x) - half);
        double dz = Math.max(0.0, Math.abs(ez - z) - half);
        double dy = eyeY < feet ? feet - eyeY : Math.max(0.0, eyeY - (feet + HEIGHT));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // ------------------------------------------------------------------ per tick

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (lureId == Integer.MIN_VALUE) {
            return;
        }
        switch (signal.getType()) {
            case MOVE:
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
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

    private synchronized void endTick() {
        int id = lureId;
        int phantom = phantomId;
        if (id == Integer.MIN_VALUE) {
            return;
        }
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeZ = data.getLastZ();
        }
        // 1.9 - 1.21.1: a window that may hold ticks standing still breaks the measure (whether it does depends on
        // the player's steps and beat, never on the offsets drawn: the test stays exact)
        if (!isEnabled() || !data.hasTickClock() || !data.isTickCertain() || !view.isAcking() || data.isBedrockClient()
                || data.viewTurnedByServer() || data.isInVehicle() || data.isGliding() || data.isSpectator()) {
            breakHistory();
            return;
        }
        // the decoy's position gives only the distance: judging or dropping a tick on how far the decoy jumped would
        // tie the choice to the player's own turns (the decoy follows the crosshair), so only the phantom decides
        double[] shown = view.displayCenter(id);
        double[] marker = view.displayCenter(phantom);
        if (shown == null || marker == null) {
            breakHistory();
            return;
        }
        float yaw = data.getRotation().getX();
        double w = have ? MathUtil.wrapDegrees(yaw - lastYaw) : 0.0;
        boolean turnKnown = have && Math.abs(w) <= 120.0;
        lastYaw = yaw;
        have = true;
        // the segment the client draws: the counter in the phantom's z, from the first interpolation step (1/3)
        int drawn = (int) Math.floor(marker[2] - phantomZ0 + 0.7);
        if (drawn != segment) {
            close();
            segment = drawn;
            segmentTurn = 0.0;
            earlyTurn = 0.0;
            segmentTicks = 0;
            segmentClean = true;
            segmentDistance = Math.max(1.0, Math.hypot(shown[0] - eyeX, shown[2] - eyeZ));
            targetAtStart = data.getLastAttackedEntityId();
            targetYawStart = targetYaw(targetAtStart);
            targetYawEarly = Double.NaN;
            int early = early();
            if (recentFill >= early) {
                double m = 0.0;
                for (int i = 0; i < early; i++) {
                    m += recentTurns[i];
                }
                momentum = m;
            } else {
                momentum = Double.NaN;
            }
            // the turn of this tick already responds to the new spot
        }
        if (!turnKnown) {
            segmentClean = false;
            recentFill = 0;
            return;
        }
        System.arraycopy(recentTurns, 0, recentTurns, 1, recentTurns.length - 1);
        recentTurns[0] = w;
        recentFill = Math.min(recentTurns.length, recentFill + 1);
        segmentTurn += w;
        segmentTicks++;
        if (segmentTicks <= early()) {
            earlyTurn += w;
            if (segmentTicks == early()) {
                targetYawEarly = data.getLastAttackedEntityId() == targetAtStart ? targetYaw(targetAtStart) : Double.NaN;
            }
        }
    }

    /** Ticks at the start of a segment that are measured: before a hand can react to the pull it caused. */
    private int early() {
        return (int) Math.max(1.0, Math.min(8.0, setting("earlyTicks", 3.0)));
    }

    /** Yaw from the eyes toward where the client draws entity {@code id}, NaN if not drawn. */
    private double targetYaw(int id) {
        if (id == Integer.MIN_VALUE || id == lureId) {
            return Double.NaN;
        }
        double[] t = view.displayCenter(id);
        if (t == null) {
            return Double.NaN;
        }
        return Math.toDegrees(Math.atan2(-(t[0] - eyeX), t[2] - eyeZ));
    }

    /** The client stopped drawing the current segment: it counts if it was judged from start to end. */
    private void close() {
        boolean judged = segment >= 0 && segmentClean && segmentTicks >= early() && !Double.isNaN(momentum);
        double offset = segment >= 0 ? sentOffset[Math.floorMod(segment, RING)] : Double.NaN;
        if (!judged || Double.isNaN(offset) || Math.abs(earlyTurn) > 180.0) {
            return;
        }
        double x = -Math.toDegrees(offset / segmentDistance);
        double y = earlyTurn;
        double t = Double.isNaN(targetYawStart) || Double.isNaN(targetYawEarly) ? 0.0
                : MathUtil.wrapDegrees((float) (targetYawEarly - targetYawStart));
        double p = momentum;
        segments.add(new double[]{1.0, x, y, t, p});
        while (segments.size() > MAX_SEGMENTS) {
            segments.remove(0);
        }
        testSegments++;
        java.util.function.Consumer<double[]> rowSink = testRowSink;
        if (rowSink != null) {
            rowSink.accept(new double[]{x, y, t, p});
        }
        if (testSegments % 4 == 0) {
            evaluate(false);
        }
    }

    /**
     * The hand's part first: weighted least squares of Y on (1, T, P), WITHOUT the offset. The residuals e are what the
     * hand did not explain; for an honest player they are independent of the offsets X, which are drawn at random.
     * Then a score test with bounded influence: psi = e clamped to 2.5 robust standard deviations (one huge flick
     * cannot decide alone), S = sum w psi X; given the residuals, S has mean 0 and variance mean(X^2) sum(w^2 psi^2)
     * exactly, whatever the hand does. gain = sum w e X / sum w X^2: the share of the offsets the view followed.
     */
    private void evaluate(boolean last) {
        int k = 3;
        double count = 0.0;
        double[][] a = new double[k][k];
        double[] xy = new double[k];
        double[] row = new double[k];
        for (double[] seg : segments) {
            hand(row, seg);
            count += seg[0];
            for (int i = 0; i < k; i++) {
                xy[i] += seg[0] * row[i] * seg[2];
                for (int j = 0; j < k; j++) {
                    a[i][j] += seg[0] * row[i] * row[j];
                }
            }
        }
        if (count < 8.0) {
            return;
        }
        // a small ridge: without a target (T always 0) the system would be singular
        double trace = 0.0;
        for (int i = 0; i < k; i++) {
            trace += a[i][i];
        }
        for (int i = 0; i < k; i++) {
            a[i][i] += trace / k * 1e-6 + 1e-9;
        }
        double[][] inv = invert(a);
        if (inv == null) {
            return;
        }
        double[] b = new double[k];
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < k; j++) {
                b[i] += inv[i][j] * xy[j];
            }
        }
        double[] residuals = new double[segments.size()];
        double[] sorted = new double[segments.size()];
        for (int n = 0; n < segments.size(); n++) {
            double[] seg = segments.get(n);
            hand(row, seg);
            double fit = 0.0;
            for (int i = 0; i < k; i++) {
                fit += b[i] * row[i];
            }
            residuals[n] = seg[2] - fit;
            sorted[n] = Math.abs(residuals[n]);
        }
        java.util.Arrays.sort(sorted);
        double scale = 1.4826 * sorted[sorted.length / 2];
        if (scale <= 1e-9) {
            return;
        }
        double clamp = 2.5 * scale;
        double score = 0.0;
        double psi2 = 0.0;
        double ex = 0.0;
        double xx = 0.0;
        for (int n = 0; n < segments.size(); n++) {
            double[] seg = segments.get(n);
            double weight = seg[0];
            double psi = Math.max(-clamp, Math.min(clamp, residuals[n]));
            score += weight * psi * seg[1];
            psi2 += weight * weight * psi * psi;
            ex += weight * residuals[n] * seg[1];
            xx += weight * seg[1] * seg[1];
        }
        double meanXX = xx / count;
        if (meanXX <= 0.0 || psi2 <= 0.0) {
            return;
        }
        double z = score / Math.sqrt(meanXX * psi2);
        double gain = ex / xx;
        lastGain = gain;
        lastZ = z;
        java.util.function.Consumer<double[]> sink = testSink;
        if (sink != null) {
            sink.accept(new double[]{gain, z, count});
        }
        if (count >= setting("minSegments", 16.0) && z >= setting("minZ", 4.5) && gain >= setting("minGain", 0.15)) {
            increaseBuffer(1.0, setting("maxBuffer", 0.5),
                    dev.prisma.ac.gui.Lang.t("A: la mira segue l'esca invisibile: ", "A: the aim follows the invisible decoy: ")
                            + Math.round(gain * 100.0) + dev.prisma.ac.gui.Lang.t("% dei suoi salti, z=", "% of its jumps, z=")
                            + MathUtil.round(z, 1) + " (" + (int) Math.round(count) + dev.prisma.ac.gui.Lang.t(" segmenti)", " segments)"));
            flaggedThisTest++;
            flagGain = gain;
            flagZ = z;
            // what made this flag does not make the next one: the evidence starts again
            segments.clear();
        } else if (last) {
            decreaseBuffer(setting("decay", 0.25));
        }
    }

    /** The regressors of the hand's part: constant, T, P. */
    private static void hand(double[] row, double[] seg) {
        row[0] = 1.0;
        row[1] = seg[3];
        row[2] = seg[4];
    }

    private void fade(double keep) {
        for (double[] s : segments) {
            s[0] *= keep;
        }
        segments.removeIf(s -> s[0] < 0.05);
    }

    /** A tick that cannot be judged: the segment in progress does not count. */
    private void breakHistory() {
        have = false;
        segmentClean = false;
    }

    /** Gauss-Jordan inverse with partial pivoting; null if singular. */
    private static double[][] invert(double[][] m) {
        int n = m.length;
        double[][] w = new double[n][2 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(m[i], 0, w[i], 0, n);
            w[i][n + i] = 1.0;
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) {
                if (Math.abs(w[r][col]) > Math.abs(w[pivot][col])) {
                    pivot = r;
                }
            }
            if (Math.abs(w[pivot][col]) < 1e-12) {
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
}
