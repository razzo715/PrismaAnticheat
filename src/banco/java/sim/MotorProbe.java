package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;

/**
 * Bench only: the measures of the aim generators' ideas 2-5, tick by tick, on what the server sees. Never
 * registered in production: {@link TurnShape} appends it to the checks of the bancoAura sessions and of the real
 * replays, next to {@link TurnShapeProbe} (idea 1, the speed shape of the turns). The target is TurnShapeProbe's
 * (the entity hit last, or without a hit in the last 3 s the player closest to the crosshair), and the ticks are the
 * ones it judges (a tick clock, 20 steady ticks, no vehicle, glide or view turned by the server).
 *
 * <ul>
 *   <li><b>idea 2, one-count steps</b>: ticks that start with the crosshair on the box and the target still (its
 *   centre moves less than {@link #STILL_TARGET} degrees in yaw and pitch); among those that turn, the share that
 *   turns by exactly one quantum of the locked sensitivity on one axis and nothing on the other, and how many such
 *   steps come 2-4 in a row, the same. Without a locked sensitivity the tick is not judged.</li>
 *   <li><b>idea 3, step over error</b>: ticks that start outside the box (error above half its width and above 1
 *   degree): r = the step projected on the error, over the error (1 = all of it, above 1 = past it). Per run of 3+
 *   such ticks in a row the spread of r (coefficient of variation).</li>
 *   <li><b>idea 4, dead zone</b>: with the crosshair near the target (within 1.5 widths in yaw, 1.5 heights in
 *   pitch), the share of ticks that do not turn at all while the target's centre moves 0.5-4 degrees/s (yaw) or
 *   0.5-6 (pitch), against the band just above (4-8 and 6-12). Pursuit gains: the turn regressed on the target's
 *   movement over the ticks where it moves 8 degrees/s or more, pitch against yaw; the yaw gain within the slow band and
 *   the band above (a tremor hides the still ticks, not a zero gain). Per session: the median r and CV of idea 3, the
 *   pitch gain and the slow yaw gain, to see whether a session's own value separates.</li>
 *   <li><b>idea 5, reaction</b>: the target's centre reverses its yaw direction (0.5 degrees per tick or more on
 *   both sides) with the crosshair within its width plus 5 degrees; the reaction is the number of ticks until the
 *   view turns the new way by 0.25 degrees or more (0 = the same tick), within 20. A view already turning the new
 *   way in the tick before is "anticipated" and not measured.</li>
 * </ul>
 */
final class MotorProbe extends Check {

    /** Degrees per tick: the target's centre counts as still under this (1 degree/s). */
    static final double STILL_TARGET = 0.05;
    /** A rotation component under this (degrees) is no turn. */
    static final double EPS = 1.0e-5;
    /** One quantum, within this share. */
    static final double ONE = 0.1;
    /** Idea 4's bands, degrees/s. */
    static final double SLOW_LO = 0.5;
    static final double DEAD_YAW = 4.0;
    static final double DEAD_PITCH = 6.0;
    static final double TRACK = 8.0;
    /** Idea 5: target speed on both sides of a reversal (degrees per tick), the view's answer, the window. */
    static final double REVERSAL = 0.5;
    static final double ANSWER = 0.25;
    static final int REACTION_MAX = 20;
    /** The least data for a session's own value: ratios (idea 3), runs (idea 3), ticks of a gain (idea 4). */
    static final int MIN_RATIOS = 50;
    static final int MIN_RUNS = 10;
    static final int MIN_GAIN = 20;

    static double median(List<Double> values) {
        double[] v = values.stream().mapToDouble(Double::doubleValue).filter(x -> !Double.isNaN(x)).sorted().toArray();
        return v.length == 0 ? Double.NaN : v[v.length / 2];
    }

    /** The counts of one group (a profile, a recording), summed over its sessions. */
    static final class Tally {
        long sessions;
        // idea 2, summed, and per session {still on-target ticks, turning ones, one-count ones, quantum, runs 2-4}
        long stillOn;
        long stillMoved;
        long oneCount;
        long oneRuns;
        long noQuantum;
        final List<double[]> microSessions = new ArrayList<>();
        // idea 3
        long approach;
        long overshoot;
        final List<Double> ratios = new ArrayList<>();
        final List<Double> runCv = new ArrayList<>();
        // idea 4: {ticks, still ones} for yaw slow, yaw band above, pitch slow, pitch band above
        final long[] dead = new long[8];
        double gainYawXY;
        double gainYawXX;
        double gainPitchXY;
        double gainPitchXX;
        // idea 4: yaw gains in the slow band and the band above, {xy slow, xx slow, xy above, xx above}
        final double[] slowGain = new double[4];
        // idea 5
        final List<Integer> reactions = new ArrayList<>();
        long anticipated;
        long unanswered;
        /**
         * One entry per session: {median r, median CV, pitch gain, yaw gain in the slow band}, NaN with too little
         * data (fewer than {@link #MIN_RATIOS} ratios, {@link #MIN_RUNS} runs, {@link #MIN_GAIN} ticks).
         */
        final List<double[]> perSession = new ArrayList<>();

        synchronized void endSession(MotorProbe p) {
            sessions++;
            perSession.add(new double[]{p.ratios.size() >= MIN_RATIOS ? median(p.ratios) : Double.NaN,
                    p.runCv.size() >= MIN_RUNS ? median(p.runCv) : Double.NaN,
                    p.gpN >= MIN_GAIN && p.gpXX > 0 ? p.gpXY / p.gpXX : Double.NaN,
                    p.dead[0] >= MIN_GAIN && p.slowGain[1] > 0 ? p.slowGain[0] / p.slowGain[1] : Double.NaN});
            stillOn += p.stillOn;
            stillMoved += p.stillMoved;
            oneCount += p.oneCount;
            oneRuns += p.oneRuns;
            noQuantum += p.noQuantum;
            if (p.stillOn > 0) {
                microSessions.add(new double[]{p.stillOn, p.stillMoved, p.oneCount, p.quantum, p.oneRuns});
            }
            approach += p.approach;
            overshoot += p.overshoot;
            ratios.addAll(p.ratios);
            runCv.addAll(p.runCv);
            for (int i = 0; i < dead.length; i++) {
                dead[i] += p.dead[i];
            }
            gainYawXY += p.gyXY;
            gainYawXX += p.gyXX;
            gainPitchXY += p.gpXY;
            gainPitchXX += p.gpXX;
            for (int i = 0; i < slowGain.length; i++) {
                slowGain[i] += p.slowGain[i];
            }
            reactions.addAll(p.reactions);
            anticipated += p.anticipated;
            unanswered += p.unanswered;
        }

        synchronized void merge(Tally o) {
            sessions += o.sessions;
            stillOn += o.stillOn;
            stillMoved += o.stillMoved;
            oneCount += o.oneCount;
            oneRuns += o.oneRuns;
            noQuantum += o.noQuantum;
            microSessions.addAll(o.microSessions);
            approach += o.approach;
            overshoot += o.overshoot;
            ratios.addAll(o.ratios);
            runCv.addAll(o.runCv);
            for (int i = 0; i < dead.length; i++) {
                dead[i] += o.dead[i];
            }
            gainYawXY += o.gainYawXY;
            gainYawXX += o.gainYawXX;
            gainPitchXY += o.gainPitchXY;
            gainPitchXX += o.gainPitchXX;
            for (int i = 0; i < slowGain.length; i++) {
                slowGain[i] += o.slowGain[i];
            }
            perSession.addAll(o.perSession);
            reactions.addAll(o.reactions);
            anticipated += o.anticipated;
            unanswered += o.unanswered;
        }
    }

    private float yawTick;
    private float pitchTick;
    private long lastTickMs = Long.MIN_VALUE / 2;
    private int steady;
    /** The tick before, when judged: {dy, dp, offYaw, offPitch, inBox, id, centreYaw, centrePitch, width, height}. */
    private double[] prev;
    /** The target centre's yaw two ticks back (idea 5 needs the speed of the tick before). */
    private double prev2Centre = Double.NaN;
    // idea 2
    long stillOn;
    long stillMoved;
    long oneCount;
    long oneRuns;
    long noQuantum;
    double quantum = Double.NaN;
    private int oneRun;
    private long lastOneY;
    private long lastOneP;
    // idea 3
    long approach;
    long overshoot;
    final List<Double> ratios = new ArrayList<>();
    final List<Double> runCv = new ArrayList<>();
    private final List<Double> run = new ArrayList<>();
    // idea 4
    final long[] dead = new long[8];
    double gyXY;
    double gyXX;
    double gpXY;
    double gpXX;
    long gpN;
    final double[] slowGain = new double[4];
    // idea 5
    final List<Integer> reactions = new ArrayList<>();
    long anticipated;
    long unanswered;
    private int pendingSign;
    private int pendingTicks;

    MotorProbe(PlayerData data) {
        super(data, "Bench", "motore");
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
                reset();
            }
        } finally {
            yawTick = 0f;
            pitchTick = 0f;
        }
    }

    /** End of a session: the last run of idea 3 and the open one-count run count too. */
    void finish() {
        closeRun();
        closeOneRun();
    }

    private void reset() {
        prev = null;
        prev2Centre = Double.NaN;
        closeRun();
        closeOneRun();
        pendingSign = 0;
    }

    private void endTick() {
        long now = Clock.millis();
        long gap = now - lastTickMs;
        lastTickMs = now;
        steady = gap >= 20L && gap <= 85L ? steady + 1 : 0;
        double[] aim = TurnShapeProbe.judgeable(data) && steady >= TurnShapeProbe.STEADY_TICKS
                ? TurnShapeProbe.aim(data) : null;
        if (aim == null) {
            reset();
            return;
        }
        double dy = yawTick;
        double dp = pitchTick;
        double[] tick = {dy, dp, aim[0], aim[1], aim[2], aim[3], aim[5], aim[6], aim[7], aim[8]};
        if (prev == null || prev[5] != tick[5]) {
            // the first tick, or another target: nothing before it to compare with
            reset();
            prev = tick;
            return;
        }
        double vy = wrap(tick[6] - prev[6]);
        double vp = tick[7] - prev[7];
        microSteps(dy, dp, vy, vp);
        stepOverError(tick);
        deadZone(dy, dp, vy, vp);
        reaction(dy, vy, wrap(prev[6] - prev2Centre), tick);
        prev2Centre = prev[6];
        prev = tick;
    }

    // ---- idea 2 ----

    private void microSteps(double dy, double dp, double vy, double vp) {
        boolean on = prev[4] > 0;
        if (!on || Math.abs(vy) >= STILL_TARGET || Math.abs(vp) >= STILL_TARGET) {
            closeOneRun();
            return;
        }
        if (!data.getSensitivity().isLocked()) {
            noQuantum++;
            closeOneRun();
            return;
        }
        double q = data.getSensitivity().getQuantum();
        quantum = q;
        stillOn++;
        boolean moved = Math.abs(dy) > EPS || Math.abs(dp) > EPS;
        if (!moved) {
            closeOneRun();
            return;
        }
        stillMoved++;
        boolean oneY = Math.abs(Math.abs(dy) / q - 1.0) < ONE && Math.abs(dp) <= EPS;
        boolean oneP = Math.abs(Math.abs(dp) / q - 1.0) < ONE && Math.abs(dy) <= EPS;
        if (!oneY && !oneP) {
            closeOneRun();
            return;
        }
        oneCount++;
        long sy = oneY ? (dy > 0 ? 1 : -1) : 0;
        long sp = oneP ? (dp > 0 ? 1 : -1) : 0;
        if (oneRun > 0 && sy == lastOneY && sp == lastOneP) {
            oneRun++;
        } else {
            closeOneRun();
            oneRun = 1;
        }
        lastOneY = sy;
        lastOneP = sp;
    }

    private void closeOneRun() {
        if (oneRun >= 2 && oneRun <= 4) {
            oneRuns++;
        }
        oneRun = 0;
    }

    // ---- idea 3 ----

    private void stepOverError(double[] tick) {
        // the error the step had to cover: what is left after it plus the step itself
        double ey = tick[2] + tick[0];
        double ep = tick[3] + tick[1];
        double e = Math.hypot(ey, ep);
        double s = Math.hypot(tick[0], tick[1]);
        if (e <= Math.max(1.0, tick[8] / 2.0) || s <= EPS) {
            closeRun();
            return;
        }
        double r = (tick[0] * ey + tick[1] * ep) / (e * e);
        approach++;
        overshoot += r > 1.0 ? 1 : 0;
        ratios.add(r);
        if (r > 0.05) {
            run.add(r);
        } else {
            closeRun();
        }
    }

    private void closeRun() {
        if (run.size() >= 3) {
            double sum = 0.0;
            double sq = 0.0;
            for (double r : run) {
                sum += r;
                sq += r * r;
            }
            double mean = sum / run.size();
            runCv.add(Math.sqrt(Math.max(0.0, sq / run.size() - mean * mean)) / mean);
        }
        run.clear();
    }

    // ---- idea 4 ----

    private void deadZone(double dy, double dp, double vy, double vp) {
        double sy = Math.abs(vy) * 20.0;
        double sp = Math.abs(vp) * 20.0;
        boolean nearYaw = Math.abs(prev[2]) < 1.5 * Math.max(0.5, prev[8]);
        boolean nearPitch = Math.abs(prev[3]) < 1.5 * Math.max(0.5, prev[9]);
        if (nearYaw && nearPitch) {
            band(sy, SLOW_LO, DEAD_YAW, 2 * DEAD_YAW, dy, 0);
            band(sp, SLOW_LO, DEAD_PITCH, 2 * DEAD_PITCH, dp, 4);
            // a tremor turns the view on every tick and hides the still ones: the gain in the band still shows a
            // pursuit that ignores the slow movement
            int at = sy >= SLOW_LO && sy < DEAD_YAW ? 0 : sy >= DEAD_YAW && sy < 2 * DEAD_YAW ? 2 : -1;
            if (at >= 0) {
                slowGain[at] += dy * vy;
                slowGain[at + 1] += vy * vy;
            }
            if (sy >= TRACK) {
                gyXY += dy * vy;
                gyXX += vy * vy;
            }
            if (sp >= TRACK) {
                gpXY += dp * vp;
                gpXX += vp * vp;
                gpN++;
            }
        }
    }

    private void band(double speed, double lo, double edge, double hi, double turn, int at) {
        int slot = speed >= lo && speed < edge ? at : speed >= edge && speed < hi ? at + 2 : -1;
        if (slot >= 0) {
            dead[slot]++;
            dead[slot + 1] += Math.abs(turn) <= EPS ? 1 : 0;
        }
    }

    // ---- idea 5 ----

    private void reaction(double dy, double vy, double vyBefore, double[] tick) {
        if (pendingSign != 0) {
            if (dy * pendingSign >= ANSWER) {
                reactions.add(pendingTicks);
                pendingSign = 0;
            } else if (++pendingTicks > REACTION_MAX) {
                unanswered++;
                pendingSign = 0;
            }
        }
        if (Double.isNaN(vyBefore) || Math.abs(vy) < REVERSAL || Math.abs(vyBefore) < REVERSAL || vy * vyBefore >= 0.0) {
            return;
        }
        if (Math.abs(tick[2]) > tick[8] + 5.0) {
            return;
        }
        int sign = vy > 0 ? 1 : -1;
        // the tick before already turned the new way: anticipated, not a reaction
        if (prev[0] * sign >= ANSWER) {
            anticipated++;
            pendingSign = 0;
            return;
        }
        if (dy * sign >= ANSWER) {
            reactions.add(0);
            pendingSign = 0;
            return;
        }
        pendingSign = sign;
        pendingTicks = 1;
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
