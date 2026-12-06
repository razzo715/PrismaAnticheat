package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;

/**
 * Bench only: the speed shape of the turns that take more than one tick in a fight. Never registered in
 * production: {@link TurnShape} appends it to the checks of the bancoAura sessions and of the real replays.
 *
 * <p>A turn is a run of ticks that move the view the same way (cosine above {@link #SAME_WAY} between two ticks),
 * from a still view (the tick before moves at most {@link #STILL} of the peak) toward the target (the entity hit
 * last, or without a hit in the last 3 s the player closest to the crosshair, as stillsnap with engageDistance), and ends
 * when the view stops (a tick at most {@link #STILL} of the peak), turns back, or after {@link #MAX_TICKS} ticks. It
 * counts when it covers at least {@link #MIN_TOTAL} degrees and ends closer to the target (in the box, or at most
 * half of the starting distance from its centre). Turns of one and two ticks are only counted: one tick is
 * stillsnap's, two ticks have no shape.
 *
 * <p>Unlike the plan in the issue the turn does not end when the crosshair enters the box: LiquidBounce's
 * Interpolation enters it in the second tick of a 20 degree turn and keeps slowing down inside it, so that end would
 * leave it two ticks and nothing to measure.
 *
 * <p>Per turn: where the peak is, the first tick's share of the turn, the first tick against the peak, the ratio of
 * each tick to the one before after the peak (mean and spread), the ticks at the same speed, the speed of the last
 * two ticks against the peak (braking) and how far the path strays from the straight line. Two candidate rules:
 * <ul>
 *   <li>{@code INTERP}: the peak on the first tick, then every tick between 0.3 and 0.85 of the one before with a
 *   spread (coefficient of variation) of at most 0.15: a constant share of the rest, LiquidBounce's Interpolation;</li>
 *   <li>{@code LINEAR}: the first tick at 0.6 of the peak or more, every tick before the last at 0.5 of the peak or
 *   more, then a stop: no acceleration and no braking, LiquidBounce's Linear.</li>
 * </ul>
 * The ticks the cinematic camera detector marks are counted apart, and their turns judge no rule (as the checks
 * that skip them).
 */
final class TurnShapeProbe extends Check {

    static final long COMBAT_MS = 3000L;
    /** Without a hit: blocks within which the player closest to the crosshair is the target (stillsnap's). */
    static final double ENGAGE = 6.0;
    /** After a hit: blocks beyond which the target is too far to be judged (stillsnap's). */
    static final double MAX_DISTANCE = 6.0;
    /** Degrees per tick that count as moving. */
    static final double MOVE = 0.05;
    /** Share of the peak: the tick before the turn is still, and a tick this slow ends it. */
    static final double STILL = 0.1;
    /** Cosine between the directions of two ticks of the same turn. */
    static final double SAME_WAY = 0.5;
    /** Degrees: the smallest turn measured. */
    static final double MIN_TOTAL = 10.0;
    static final int MAX_TICKS = 20;
    /** Share of the peak: two ticks at the same speed. */
    static final double EQUAL = 0.05;
    /** Ticks in a row 20-85 ms apart before one is judged (stillsnap's packet guard). */
    static final int STEADY_TICKS = 20;

    /** The shape of one turn of three ticks or more. */
    static final class Shape {
        int ticks;
        double total;
        /** 1-based tick of the peak. */
        int peakAt;
        /** The peak's place, 0 on the first tick and 1 on the last. */
        double peakPos;
        /** The speed's centre in time, sum(i x s_i) / sum(s_i) / (n - 1): 0.5 for a symmetric bell. */
        double centroid;
        double firstWeight;
        double startRatio;
        double ratioMean = Double.NaN;
        double ratioCv = Double.NaN;
        double ratioMin = Double.NaN;
        double ratioMax = Double.NaN;
        int equal;
        double tail;
        double last;
        /** Largest distance of the path from the straight line, over its length (NaN when one axis moves under 2 degrees). */
        double straight = Double.NaN;
        boolean stopped;
        boolean interp;
        boolean linear;
        boolean cine;
        boolean inBoxEnd;
        /** Some tick of the turn had no hit in the last 3 s: the target is the player closest to the crosshair. */
        boolean noHit;
        /** The turn itself, degrees per tick (for the dump). */
        double[] dy;
        double[] dp;
    }

    /** The counts of one group (a profile, a recording), summed over its sessions. */
    static final class Tally {
        long sessions;
        long judgedTicks;
        long cineTicks;
        long oneTick;
        long twoTick;
        long turns;
        long cineTurns;
        /** Turns (cinematic ones left out) with a tick without a hit in the last 3 s. */
        long noHitTurns;
        long interp;
        long linear;
        long sessionsInterp;
        long sessionsLinear;
        final List<Shape> shapes = new ArrayList<>();

        synchronized void tick(boolean cine) {
            judgedTicks++;
            cineTicks += cine ? 1 : 0;
        }

        synchronized void add(Shape s) {
            turns++;
            if (s.cine) {
                cineTurns++;
                return;
            }
            shapes.add(s);
            noHitTurns += s.noHit ? 1 : 0;
            interp += s.interp ? 1 : 0;
            linear += s.linear ? 1 : 0;
        }

        synchronized void endSession(TurnShapeProbe probe) {
            sessions++;
            sessionsInterp += probe.interpHits > 0 ? 1 : 0;
            sessionsLinear += probe.linearHits > 0 ? 1 : 0;
        }

        synchronized void merge(Tally o) {
            sessions += o.sessions;
            judgedTicks += o.judgedTicks;
            cineTicks += o.cineTicks;
            oneTick += o.oneTick;
            twoTick += o.twoTick;
            turns += o.turns;
            cineTurns += o.cineTurns;
            noHitTurns += o.noHitTurns;
            interp += o.interp;
            linear += o.linear;
            sessionsInterp += o.sessionsInterp;
            sessionsLinear += o.sessionsLinear;
            shapes.addAll(o.shapes);
        }

        /** Judged ticks the cinematic detector left alone: the ticks a check would judge. */
        long plainTicks() {
            return judgedTicks - cineTicks;
        }
    }

    private final Tally tally;
    private float yawTick;
    private float pitchTick;
    private long lastTickMs = Long.MIN_VALUE / 2;
    private int steady;
    /** The tick before, when judged: {dy, dp, speed, offYaw, offPitch, inBox, cine}. */
    private double[] prev;
    private double[] before;
    private final List<double[]> run = new ArrayList<>();
    int interpHits;
    int linearHits;

    TurnShapeProbe(PlayerData data, Tally tally) {
        super(data, "Bench", "forma");
        this.tally = tally;
    }

    @Override
    public void onRotation(RotationUpdate update) {
        yawTick += update.getDeltaYaw();
        pitchTick += update.getDeltaPitch();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() != PacketSignal.Type.TICK_END && signal.getType() != PacketSignal.Type.PACKET_TICK) {
            return;
        }
        try {
            endTick();
            if (signal.getValue() == 0 && signal.getType() == PacketSignal.Type.PACKET_TICK) {
                // a window that may hold ticks standing still: start again
                steady = 0;
                prev = null;
                run.clear();
            }
        } finally {
            yawTick = 0f;
            pitchTick = 0f;
        }
    }

    private void endTick() {
        long now = Clock.millis();
        long gap = now - lastTickMs;
        lastTickMs = now;
        steady = gap >= 20L && gap <= 85L ? steady + 1 : 0;
        double[] aim = judgeable(data) && steady >= STEADY_TICKS ? aim(data) : null;
        if (aim == null) {
            run.clear();
            prev = null;
            return;
        }
        boolean cine = data.getCinematic().isCinematic();
        tally.tick(cine);
        double dy = yawTick;
        double dp = pitchTick;
        double s = Math.hypot(dy, dp);
        double[] tick = {dy, dp, s, aim[0], aim[1], aim[2], cine ? 1 : 0, aim[3], aim[4]};
        if (prev != null && prev[7] != tick[7]) {
            // another target: the offsets of the ticks before mean nothing for this one
            run.clear();
            prev = tick;
            return;
        }
        if (!run.isEmpty()) {
            double[] last = run.get(run.size() - 1);
            double cos = (dy * last[0] + dp * last[1]) / Math.max(1.0e-9, s * last[2]);
            if (s < MOVE || s <= STILL * peak()) {
                close(true);
            } else if (cos < SAME_WAY || run.size() >= MAX_TICKS) {
                close(false);
            } else {
                run.add(tick);
            }
        } else if (s >= MOVE && prev != null) {
            before = prev;
            run.add(tick);
        }
        prev = tick;
    }

    private double peak() {
        double peak = 0.0;
        for (double[] t : run) {
            peak = Math.max(peak, t[2]);
        }
        return peak;
    }

    private void close(boolean stopped) {
        int n = run.size();
        double[] dy = new double[n];
        double[] dp = new double[n];
        double total = 0.0;
        double ty = 0.0;
        double tp = 0.0;
        boolean cine = before[6] > 0;
        boolean noHit = false;
        for (int i = 0; i < n; i++) {
            double[] t = run.get(i);
            dy[i] = t[0];
            dp[i] = t[1];
            total += t[2];
            ty += t[0];
            tp += t[1];
            cine |= t[6] > 0;
            noHit |= t[8] > 0;
        }
        double peak = peak();
        double[] end = run.get(n - 1);
        run.clear();
        double offStart = Math.hypot(before[3], before[4]);
        double offEnd = Math.hypot(end[3], end[4]);
        boolean inBox = end[5] > 0;
        boolean still = before[2] <= STILL * peak;
        boolean toward = ty * before[3] + tp * before[4] > 0.0 && (inBox || offEnd <= 0.5 * offStart);
        if (total < MIN_TOTAL || !still || !toward) {
            return;
        }
        if (n == 1) {
            synchronized (tally) {
                tally.oneTick++;
            }
            return;
        }
        if (n == 2) {
            synchronized (tally) {
                tally.twoTick++;
            }
            return;
        }
        Shape shape = shape(dy, dp, stopped);
        shape.cine = cine;
        shape.inBoxEnd = inBox;
        shape.noHit = noHit;
        tally.add(shape);
        if (!cine) {
            interpHits += shape.interp ? 1 : 0;
            linearHits += shape.linear ? 1 : 0;
        }
    }

    /** The metrics and the two candidate rules of one turn (yaw and pitch per tick, degrees). */
    static Shape shape(double[] dy, double[] dp, boolean stopped) {
        int n = dy.length;
        double[] s = new double[n];
        double total = 0.0;
        double peak = 0.0;
        int p = 0;
        for (int i = 0; i < n; i++) {
            s[i] = Math.hypot(dy[i], dp[i]);
            total += s[i];
            if (s[i] > peak) {
                peak = s[i];
                p = i;
            }
        }
        Shape sh = new Shape();
        sh.dy = dy.clone();
        sh.dp = dp.clone();
        sh.ticks = n;
        sh.total = total;
        sh.peakAt = p + 1;
        double moment = 0.0;
        for (int i = 0; i < n; i++) {
            moment += i * s[i];
        }
        sh.peakPos = n > 1 ? (double) p / (n - 1) : 0.0;
        sh.centroid = n > 1 && total > 0.0 ? moment / total / (n - 1) : 0.0;
        sh.firstWeight = s[0] / total;
        sh.startRatio = s[0] / peak;
        sh.stopped = stopped;
        int m = n - 1 - p;
        if (m > 0) {
            double sum = 0.0;
            double sq = 0.0;
            double lo = Double.MAX_VALUE;
            double hi = 0.0;
            for (int i = p; i < n - 1; i++) {
                double r = s[i + 1] / s[i];
                sum += r;
                sq += r * r;
                lo = Math.min(lo, r);
                hi = Math.max(hi, r);
            }
            sh.ratioMean = sum / m;
            sh.ratioMin = lo;
            sh.ratioMax = hi;
            if (m > 1) {
                sh.ratioCv = Math.sqrt(Math.max(0.0, sq / m - sh.ratioMean * sh.ratioMean)) / sh.ratioMean;
            }
        }
        // ticks at the same speed as the one before, the last tick left out (Linear's last one covers the rest)
        for (int i = 1; i < n - 1; i++) {
            sh.equal += Math.abs(s[i] - s[i - 1]) <= EQUAL * peak ? 1 : 0;
        }
        sh.tail = s[n - 2] / peak;
        sh.last = s[n - 1] / peak;
        double cy = 0.0;
        double cp = 0.0;
        for (int i = 0; i < n; i++) {
            cy += dy[i];
            cp += dp[i];
        }
        if (Math.abs(cy) >= 2.0 && Math.abs(cp) >= 2.0) {
            double chord = Math.hypot(cy, cp);
            double px = 0.0;
            double py = 0.0;
            double dev = 0.0;
            for (int i = 0; i < n - 1; i++) {
                px += dy[i];
                py += dp[i];
                dev = Math.max(dev, Math.abs(px * cp - py * cy) / chord);
            }
            sh.straight = dev / chord;
        }
        double body = Double.MAX_VALUE;
        for (int i = 0; i < n - 1; i++) {
            body = Math.min(body, s[i]);
        }
        sh.interp = p == 0 && m >= 2 && sh.ratioMin >= 0.3 && sh.ratioMax <= 0.85 && sh.ratioCv <= 0.15;
        sh.linear = stopped && sh.startRatio >= 0.6 && body >= 0.5 * peak;
        return sh;
    }

    static boolean judgeable(PlayerData data) {
        boolean clock = data.supportsTickEnd() && data.isModernClient()
                || data.isPacketTickClient() && data.hasTickClock() && data.isTickViewSettled();
        return clock && !data.isBedrockClient() && !data.viewTurnedByServer() && !data.isInVehicle()
                && !data.isGliding() && !data.isSpectator() && !data.getContext().riptiding;
    }

    /**
     * Where the target is from the view at the tick end: {yaw offset to its centre, pitch offset, 1 when the
     * crosshair is on the box, target id, 1 without a hit, and the centre's yaw and pitch, the box's
     * angular width and height}; null when it is not known. As in stillsnap: after a hit the target is the
     * entity hit, without one the player closest to the crosshair within {@link #ENGAGE} blocks.
     */
    static double[] aim(PlayerData data) {
        ClientEntityView view = data.getEntityView();
        if (!view.isAcking()) {
            return null;
        }
        boolean combat = data.isInCombat(COMBAT_MS);
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        double ex = data.getLastX();
        double ey = data.getLastY() + (data.getContext().packetSneaking ? 1.27 : 1.62) * scale;
        double ez = data.getLastZ();
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        int id;
        if (combat) {
            id = data.getLastAttackedEntityId();
        } else {
            double[] near = view.nearestToCrosshair(ex, ey, ez, yaw, pitch, ENGAGE);
            if (near == null) {
                return null;
            }
            id = (int) near[0];
        }
        double[] shown = view.displayCenter(id);
        if (shown == null || shown[3] > 1.0) {
            return null;
        }
        double[] dims = view.boxDims(id);
        if (dims == null) {
            return null;
        }
        double half = dims[0] / 2.0;
        double minX = Math.min(shown[0], shown[4]) - half;
        double maxX = Math.max(shown[0], shown[4]) + half;
        double minY = Math.min(shown[1], shown[5]);
        double maxY = Math.max(shown[1], shown[5]) + dims[1];
        double minZ = Math.min(shown[2], shown[6]) - half;
        double maxZ = Math.max(shown[2], shown[6]) + half;
        double nearFlat = Math.hypot(clamp(ex, minX, maxX) - ex, clamp(ez, minZ, maxZ) - ez);
        double nearUp = clamp(ey, minY, maxY) - ey;
        if (nearFlat < 0.5 || combat && Math.hypot(nearFlat, nearUp) > MAX_DISTANCE) {
            return null;
        }
        double cx = (minX + maxX) / 2.0;
        double cz = (minZ + maxZ) / 2.0;
        double centre = bearing(cx - ex, cz - ez);
        double offYaw = wrap(centre - yaw);
        double offPitch = Math.toDegrees(Math.atan2(-((minY + maxY) / 2.0 - ey), Math.hypot(cx - ex, cz - ez))) - pitch;
        double low = Double.MAX_VALUE;
        double high = -Double.MAX_VALUE;
        for (int c = 0; c < 4; c++) {
            double off = wrap(bearing(((c & 1) == 0 ? minX : maxX) - ex, ((c & 2) == 0 ? minZ : maxZ) - ez) - centre);
            low = Math.min(low, off);
            high = Math.max(high, off);
        }
        double top = Math.toDegrees(Math.atan2(-(maxY - ey), nearFlat));
        double bottom = Math.toDegrees(Math.atan2(-(minY - ey), nearFlat));
        boolean inBox = offYaw + low <= 0.0 && offYaw + high >= 0.0 && pitch >= top && pitch <= bottom;
        return new double[]{offYaw, offPitch, inBox ? 1 : 0, id, combat ? 0 : 1, centre, pitch + offPitch,
                high - low, bottom - top};
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }

    private static double wrap(double a) {
        double r = a % 360.0;
        if (r >= 180.0) {
            r -= 360.0;
        } else if (r < -180.0) {
            r += 360.0;
        }
        return r;
    }
}
