package sim;

import java.util.ArrayDeque;
import java.util.Random;

/**
 * Bench only: four aim generators of the kind a ghost client offers as the "aim model" of its rotation
 * block, written from public models and from descriptions of their behaviour in words. No code, class or constant
 * table of any client is in here.
 *
 * <ul>
 *   <li>{@link Mode#PROP}: a proportional controller. Each tick covers a share of the error (about 45%, drawn per tick
 *   and per axis) plus a small extra share; the error falls geometrically, never past the target, no curve.</li>
 *   <li>{@link Mode#MJ}: point-to-point minimum jerk (Flash and Hogan 1985). The duration comes from Fitts's law
 *   (1954); the path is the quintic with zero acceleration at both ends (a symmetric bell, the peak at half time). It
 *   replans from the current speed when the target moves, corrects a residual error, and on the target it makes
 *   micro steps of exactly one mouse count on one axis.</li>
 *   <li>{@link Mode#MJ_TRACK}: {@link Mode#MJ} for the large moves, plus a continuous pursuit of the target with a
 *   gain of about 0.85, a dead zone (4 degrees/s yaw, 6 pitch), the vertical gain times 0.3, and catch-up saccades
 *   with the quintic smoothstep 10t^3 - 15t^4 + 6t^5 followed by a pause of 2-5 ticks.</li>
 *   <li>{@link Mode#LOGN}: Fitts's law for the duration and the sigma-lognormal speed profile (Plamondon 1995):
 *   progress = Phi(ln(t / mu) / sigma), an asymmetric bell with its peak early; a curved path, an end point usually a
 *   bit short, corrective sub-movements after a pause, a slow pursuit with the same dead zone, speed-dependent noise
 *   and a tremor always on. Phi is the Abramowitz-Stegun approximation 7.1.26.</li>
 * </ul>
 *
 * <p>Common to all four: 20 Hz, one step per client tick; the step leaves as WHOLE mouse counts, so the turn is
 * counts times the sensitivity's quantum and every rotation sits on the sensitivity grid; delays are milliseconds
 * rounded to ticks, at least one; the target's size is the angle of its box seen from the eye, 2 atan2(w / 2, d).
 *
 * <p>The values marked CHOSEN are not in the models' descriptions ("chosen, not derived"): they are picked here to be
 * plausible, and the bench numbers say which of them change the outcome of an idea. Two of them can be swept from
 * the command line: {@code -Dmotor.share=45} (model 1's share, percent) and {@code -Dmotor.micro=0.25} (the share of
 * still ticks with a micro step, models 2 and 3).
 *
 * <p>{@link Mode#WIND} and {@link Mode#WIND_SLOW}: the WindMouse algorithm (Ben Land), rewritten from its public
 * description, no code copied; a common aim model for cheat aim assists. Described: a point pulled
 * toward the end by a gravity of 9 and pushed by a random wind of 3 that dies out near the end, the 1 / sqrt(3) and
 * sqrt(5) factors, max step = speed x 10 and end zone = speed x 8 in mouse counts, the speed setting 4 (WIND,
 * default) or 2 (WIND_SLOW), the path computed whole from the view to the aim point and played back one point per
 * tick. CHOSEN (the details are in {@link #planWind}): a new path only once the last one is played out, toward the aim
 * point of that tick rounded to whole counts; no tick without a change of the rounded position; no final jump.
 */
final class MotorAim {

    enum Mode {
        PROP, MJ, MJ_TRACK, LOGN, WIND, WIND_SLOW
    }

    /** One client tick, seconds. */
    static final double DT = 0.05;

    // ---- model 1, proportional ----
    /** Described: the share of the error covered per tick, percent (setting 5-100, default 45). Sweepable. */
    static volatile double propShare = Double.parseDouble(System.getProperty("motor.share", "45"));
    /** Described: the second setting (2-97, default 15). */
    static final double PROP_SMOOTH = 15.0;
    /** CHOSEN: how far the drawn share goes below and above the setting (percent points). */
    static final double PROP_LOW = 5.0;
    static final double PROP_HIGH = 5.0;
    /** CHOSEN: the extra term e / (P - U(l - Q, l)): P just above the setting's top 97, Q at most 2. */
    static final double PROP_P = 101.0;
    static final double PROP_Q = 2.0;

    // ---- models 2 and 3, minimum jerk ----
    /** Described: the speed multiplier (setting 0.5-2, default 1.0). */
    static final double SPEED = 1.0;
    /** Described: the reaction time, ms (setting 80-400, default 180), times exp(N(0, 0.25)). */
    static final double REACT_MS = 180.0;
    static final double REACT_SD = 0.25;
    /** Described: how far past the target (setting 0-2, default 1.0); model 3's cap is 1 + 0.08 x setting. */
    static final double OVERSHOOT = 1.0;
    static final double OVERSHOOT_K = 0.08;
    /** Described: Fitts's intercept, s. */
    static final double FITTS_A = 0.05;
    /** CHOSEN: Fitts's slope, s/bit (mouse pointing is about 0.1-0.2). */
    static final double FITTS_B = 0.10;
    /** CHOSEN: the lengthening of vertical moves, x (1 + k |dy| / D). */
    static final double VERTICAL_K = 0.3;
    /** CHOSEN: the duration's log-normal noise (sd of the log). */
    static final double DURATION_SD = 0.1;
    /** Described: the session's speed, exp(N(0, 0.15)), drifting back toward 1 (a "tiring" profile). */
    static final double SPEED_PROFILE_SD = 0.15;
    /** CHOSEN: the drift toward the mean per tick. */
    static final double PROFILE_DRIFT = 0.001;
    /** CHOSEN: the reaction factor for a target far out (the model's description gives 0.5 just outside, 1.0 first time). */
    static final double FAR_FACTOR = 1.0;
    /** Described: the end gain, 1.05 + noise far (> 3 W), 0.98 + N(0, 0.05) close; CHOSEN the far noise sd. */
    static final double GAIN_FAR = 1.05;
    static final double GAIN_FAR_SD = 0.03;
    static final double GAIN_NEAR = 0.98;
    static final double GAIN_NEAR_SD = 0.05;
    static final double GAIN_MIN = 0.75;
    /** CHOSEN: the end point's side offset, share of the distance (per session), and its noise. */
    static final double CURVE_MEAN = 0.03;
    static final double CURVE_SD = 0.01;
    static final double LATERAL_NOISE = 0.01;
    /** CHOSEN: the speed noise, AR(1) persistence and share of the tick's step. */
    static final double NOISE_AR = 0.7;
    static final double NOISE_SHARE = 0.04;
    /** Described: a still view moves when the point leaves 0.6 x the tolerance, which widens with the time still. */
    static final double LEAVE = 0.6;
    /** CHOSEN: the widening per still tick and its cap. */
    static final double WIDEN_PER_TICK = 0.01;
    static final double WIDEN_MAX = 0.5;
    /** Described: the tolerance is the target's angular width, at least 0.5 degrees. */
    static final double MIN_TOLERANCE = 0.5;
    /** Described: a residual error above 0.3 W at the end of a movement gets a corrective sub-movement. */
    static final double CORRECT = 0.3;
    /** CHOSEN: the pause after a movement, ticks (median; log-normal sd 0.3). */
    static final double PAUSE_TICKS = 2.0;
    /** CHOSEN: the share of still ticks with a micro step of one count. Sweepable. */
    static volatile double microShare = Double.parseDouble(System.getProperty("motor.micro", "0.25"));
    /** CHOSEN: the share of micro steps repeated, 2-4 ticks in a row in all (described). */
    static final double MICRO_HOLD = 0.3;
    /** CHOSEN: model 2's micro steps on the yaw (model 3's are 0.75, described). */
    static final double MICRO_YAW_MJ = 0.5;
    static final double MICRO_YAW_TRACK = 0.75;

    // ---- model 3, pursuit ----
    /** Described: the dead zone, degrees/s. */
    static final double DEAD_YAW = 4.0;
    static final double DEAD_PITCH = 6.0;
    /** Described: the vertical gain. */
    static final double PITCH_GAIN = 0.3;
    /** Described: the pursuit gain N(0.85, 0.05), at most 0.95, drifting (AR(1)); CHOSEN the drift. */
    static final double TRACK_GAIN = 0.85;
    static final double TRACK_GAIN_SD = 0.05;
    static final double TRACK_GAIN_MAX = 0.95;
    static final double TRACK_GAIN_AR = 0.95;
    static final double TRACK_GAIN_STEP = 0.01;
    /** Described: the speed cap, degrees/s x the speed multiplier; CHOSEN the pitch's share of it ("less"). */
    static final double MAX_SPEED = 900.0;
    static final double PITCH_SPEED_SHARE = 0.5;
    /** Described: a catch-up when the error passes 0.1 W in yaw, 0.15 H in pitch, 0.3 W with the target still. */
    static final double CATCH_YAW = 0.1;
    static final double CATCH_PITCH = 0.15;
    static final double CATCH_STILL = 0.3;
    /** CHOSEN: the catch-up's duration a + b x amplitude (s, s/degree) and its log-normal noise. */
    static final double CATCH_A = 0.05;
    static final double CATCH_B = 0.002;
    static final double CATCH_SD = 0.2;
    /** Described: the pause after a catch-up, N(3.0, 0.6) in [2, 4.5] ticks; CHOSEN its log-normal noise. */
    static final double CATCH_PAUSE = 3.0;
    static final double CATCH_PAUSE_SD = 0.6;
    static final double CATCH_PAUSE_NOISE = 0.15;
    /** CHOSEN: an error beyond this many tolerances goes to the large movement of model 2. */
    static final double BIG_MOVE = 2.0;
    /** CHOSEN: under this angular speed (degrees/s) the target counts as still. */
    static final double STILL_SPEED = 0.5;

    // ---- model 4, Fitts and sigma-lognormal ----
    /** Described: the speed setting 4.0 x 10 = 40, factor (speed / 40)^0.6. */
    static final double LOGN_SPEED = 40.0;
    /** Described: the reaction's sd, ms; CHOSEN its mean's per-session draw (about 210 ms) and the truncation. */
    static final double LOGN_REACT_SD = 25.0;
    static final double LOGN_REACT_MEAN = 210.0;
    static final double LOGN_REACT_MEAN_SD = 15.0;
    static final double LOGN_REACT_CUT = 2.0;
    /** Described: x0.6 when it re-acquires within 20 ticks of the end of the last movement. */
    static final double REACQUIRE = 0.6;
    static final int REACQUIRE_TICKS = 20;
    /** CHOSEN: Fitts's intercept and slope per session (s, s/bit). */
    static final double LOGN_FITTS_A = 0.08;
    static final double LOGN_FITTS_B = 0.11;
    /** Described: sigma N(0.5, 0.05), lower on a new target; CHOSEN how much lower. */
    static final double LOGN_SIGMA = 0.5;
    static final double LOGN_SIGMA_SD = 0.05;
    static final double LOGN_SIGMA_NEW = 0.85;
    /** CHOSEN: the movement ends where the log-normal has covered 99% (z = 2.326). */
    static final double LOGN_Z = 2.326;
    /** CHOSEN: the end gain per session N(0.93, 0.03) in [0.85, 0.99] (described: usually under 1). */
    static final double LOGN_GAIN = 0.93;
    static final double LOGN_GAIN_SD = 0.03;
    /** CHOSEN: the curve's amplitude per session (share of the distance) and the wobble's. */
    static final double LOGN_CURVE = 0.05;
    static final double LOGN_CURVE_SD = 0.02;
    static final double LOGN_WOBBLE = 0.02;
    /** CHOSEN: the side noise of the end point, share of the distance. */
    static final double LOGN_END_SIDE = 0.02;
    /** CHOSEN: the pause before a correction, ms (per session N(120, 20)), times exp(N(0, 0.3)) (described). */
    static final double LOGN_PAUSE_MS = 120.0;
    /** CHOSEN: the corrections stop within max(0.5, min(3, c x W)) (described), c = 0.25. */
    static final double LOGN_CORRECT_C = 0.25;
    /** CHOSEN: a still view starts a new movement beyond twice that. */
    static final double LOGN_LEAVE = 2.0;
    /** CHOSEN: the slow pursuit's gain per session and the filter of the target's speed. */
    static final double LOGN_PURSUIT = 0.5;
    static final double LOGN_PURSUIT_SD = 0.1;
    static final double LOGN_FILTER = 0.3;
    /** Described: the speed noise AR(1) persistence 0.75; CHOSEN its share of the step (per session). */
    static final double LOGN_NOISE_AR = 0.75;
    static final double LOGN_NOISE = 0.06;
    /** Described: a tremor always on, AR(1) per axis; CHOSEN persistence and size (degrees, per session). */
    static final double TREMOR_AR = 0.8;
    static final double TREMOR_SD = 0.03;

    // ---- WindMouse (Ben Land), rewritten from its public description, no code copied ----
    /** Described: the pull toward the end (gravity) and the wind's strength, counts per step. */
    static final double WIND_GRAVITY = 9.0;
    static final double WIND_FORCE = 3.0;
    /** Described: the wind keeps 1 / sqrt(3) of itself each step; sqrt(5) scales the fresh gust and the cap. */
    static final double WIND_KEEP = 1.0 / Math.sqrt(3.0);
    static final double WIND_ROOT5 = Math.sqrt(5.0);
    /** Described: the speed setting (1-8, factory 4); max step = speed x 10, end zone = speed x 8, in counts. */
    static final double WIND_SPEED = 4.0;
    /** The slow variant the reviewer asked for. */
    static final double WIND_SPEED_SLOW = 2.0;
    /** CHOSEN: inside the end zone a cap fallen under this is drawn again between it and twice it. */
    static final double WIND_CAP_FLOOR = 3.0;
    /** A bound on the steps of one path (never reached in practice). */
    static final int WIND_MAX_STEPS = 10_000;

    private static final long[] STILL = {0L, 0L};

    private enum State {
        IDLE, REACT, MOVE, PAUSE
    }

    private final Mode mode;
    private final Random rnd;

    // the session's profile
    private double speedProfile;
    private final int side;
    private final double curve;
    private final double trackGainMean;
    private double trackGain;
    private final double reactMean;
    private final double fittsA;
    private final double fittsB;
    private final double gainMean;
    private final double sigma;
    private final double pauseMs;
    private final double pursuit;
    private final double noiseShare;
    private final double tremorSd;

    // state
    private State state = State.IDLE;
    private int timer;
    private boolean first = true;
    private int idleTicks;
    private long tick;
    private long lastMoveEnd = -1000L;
    // the target's centre, unwrapped (degrees), the last three ticks
    private final double[] histY = new double[3];
    private final double[] histP = new double[3];
    private int hist;
    private double lastCentreRaw;
    private double centreY;
    private double filtY;
    private double filtP;
    // the aim point, unwrapped, and where it was when the movement was planned
    private double aimY;
    private double lastAimRaw;
    private boolean haveAim;
    private double planAimY;
    private double planAimP;
    // a movement: duration and time into it (s); a quintic per axis, or a log-normal path
    private double moveT;
    private double moveTime;
    private final double[] qy = new double[6];
    private final double[] qp = new double[6];
    private double lnMu;
    private double lnSigma;
    private double lnNorm;
    private double endY;
    private double endP;
    private double perpY;
    private double perpP;
    private double lnDist;
    private double lnBend;
    private double lnWobble;
    private double pathY;
    private double pathP;
    // model 3's catch-up
    private int catchTicks;
    private int catchDone;
    private int catchPause;
    private double catchY;
    private double catchP;
    private double catchPrev;
    // micro steps
    private int microLeft;
    private int microAxis;
    private int microSign;
    // noise, tremor, the fraction of a count carried to the next tick
    private double noiseY;
    private double noiseP;
    private double tremY;
    private double tremP;
    private double carryY;
    private double carryP;
    // the WindMouse path still to play, one step of whole counts {yaw, pitch} per tick
    private final ArrayDeque<long[]> windPath = new ArrayDeque<>();

    MotorAim(Mode mode, Random rnd) {
        this.mode = mode;
        this.rnd = rnd;
        speedProfile = Math.exp(rnd.nextGaussian() * SPEED_PROFILE_SD);
        side = rnd.nextBoolean() ? 1 : -1;
        curve = Math.max(0.0, CURVE_MEAN + rnd.nextGaussian() * CURVE_SD);
        trackGainMean = gauss(rnd, TRACK_GAIN, TRACK_GAIN_SD, 0.6, TRACK_GAIN_MAX);
        trackGain = trackGainMean;
        reactMean = gauss(rnd, LOGN_REACT_MEAN, LOGN_REACT_MEAN_SD, 180.0, 240.0);
        fittsA = gauss(rnd, LOGN_FITTS_A, 0.01, 0.05, 0.11);
        fittsB = gauss(rnd, LOGN_FITTS_B, 0.015, 0.07, 0.15);
        gainMean = gauss(rnd, LOGN_GAIN, LOGN_GAIN_SD, 0.85, 0.99);
        sigma = gauss(rnd, LOGN_SIGMA, LOGN_SIGMA_SD, 0.35, 0.65);
        pauseMs = gauss(rnd, LOGN_PAUSE_MS, 20.0, 80.0, 160.0);
        pursuit = gauss(rnd, LOGN_PURSUIT, LOGN_PURSUIT_SD, 0.3, 0.7);
        noiseShare = gauss(rnd, LOGN_NOISE, 0.02, 0.02, 0.1);
        tremorSd = gauss(rnd, TREMOR_SD, 0.01, 0.01, 0.05);
    }

    Mode mode() {
        return mode;
    }

    /**
     * One client tick. Degrees: the view, the aim point, the target's centre (its speed is read from there, not from
     * the noisy aim point), the target's angular width and height; {@code quantum} = degrees per mouse count.
     * Returns the mouse counts of this tick, {yaw, pitch}.
     */
    long[] step(double viewYaw, double viewPitch, double aimYaw, double aimPitch, double centreYaw,
                double centrePitch, double width, double height, double quantum) {
        tick++;
        if (!haveAim) {
            aimY = aimYaw;
            centreY = centreYaw;
            haveAim = true;
        } else {
            aimY += wrap(aimYaw - lastAimRaw);
            centreY += wrap(centreYaw - lastCentreRaw);
        }
        lastAimRaw = aimYaw;
        lastCentreRaw = centreYaw;
        histY[(int) (tick % 3)] = centreY;
        histP[(int) (tick % 3)] = centrePitch;
        hist++;
        speedProfile += (1.0 - speedProfile) * PROFILE_DRIFT;
        double eY = wrap(aimYaw - viewYaw);
        double eP = aimPitch - viewPitch;
        switch (mode) {
            case PROP:
                return proportional(eY / quantum, eP / quantum);
            case LOGN:
                return lognormal(eY, eP, aimPitch, width, quantum);
            case WIND:
                return wind(eY, eP, quantum, WIND_SPEED);
            case WIND_SLOW:
                return wind(eY, eP, quantum, WIND_SPEED_SLOW);
            default:
                return minimumJerk(eY, eP, aimPitch, width, height, quantum, mode == Mode.MJ_TRACK);
        }
    }

    // =====================================================================
    //  model 1
    // =====================================================================

    private long[] proportional(double eY, double eP) {
        if (Math.abs(eY) < 1.0 && Math.abs(eP) < 1.0) {
            return STILL;
        }
        return new long[]{proportionalAxis(eY), proportionalAxis(eP)};
    }

    /** The step of one axis, counts: e x U(s - low, s + high) / 100 + e / (P - U(l - Q, l)), never past the target. */
    private long proportionalAxis(double e) {
        double share = (propShare - PROP_LOW + rnd.nextDouble() * (PROP_LOW + PROP_HIGH)) / 100.0;
        double extra = 1.0 / (PROP_P - (PROP_SMOOTH - PROP_Q + rnd.nextDouble() * PROP_Q));
        long step = Math.round(e * (share + extra));
        long cap = (long) Math.floor(Math.abs(e));
        return Math.max(-cap, Math.min(cap, step));
    }

    // =====================================================================
    //  models 2 and 3
    // =====================================================================

    private long[] minimumJerk(double eY, double eP, double aimPitch, double width, double height, double quantum,
                               boolean track) {
        double tol = Math.max(MIN_TOLERANCE, width);
        double dist = Math.hypot(eY, eP);
        double vY = targetSpeed(histY);
        double vP = targetSpeed(histP);
        boolean still = Math.hypot(vY, vP) < STILL_SPEED;
        double dy = 0.0;
        double dp = 0.0;
        boolean idle = false;
        switch (state) {
            case IDLE: {
                idleTicks++;
                double widen = 1.0 + Math.min(WIDEN_MAX, idleTicks * WIDEN_PER_TICK);
                boolean leave = track ? dist > BIG_MOVE * tol : dist > LEAVE * tol * widen;
                if (leave) {
                    catchTicks = 0;
                    startReaction(dist, tol);
                    if (track) {
                        double[] p = pursue(vY, vP);
                        dy += p[0];
                        dp += p[1];
                    }
                    break;
                }
                idle = true;
                if (track) {
                    double[] p = pursue(vY, vP);
                    dy += p[0];
                    dp += p[1];
                    double[] c = catchUp(eY, eP, width, height, still);
                    dy += c[0];
                    dp += c[1];
                }
                break;
            }
            case REACT:
                if (track) {
                    double[] p = pursue(vY, vP);
                    dy += p[0];
                    dp += p[1];
                }
                if (--timer <= 0) {
                    planQuintic(eY, eP, aimPitch, width, 0.0, 0.0);
                    state = State.MOVE;
                    double[] m = advanceQuintic();
                    dy += m[0];
                    dp += m[1];
                    endOfMove();
                }
                break;
            case MOVE: {
                if (Math.hypot(wrap(aimY - planAimY), aimPitch - planAimP) > 0.5 * Math.max(MIN_TOLERANCE, width)
                        && moveTime < moveT) {
                    // the target moved on: a new quintic from here, starting at the current speed
                    double vy = velocity(qy, moveTime);
                    double vp = velocity(qp, moveTime);
                    planQuintic(eY, eP, aimPitch, width, vy, vp);
                }
                double[] m = advanceQuintic();
                dy += m[0];
                dp += m[1];
                endOfMove();
                break;
            }
            case PAUSE:
                if (track) {
                    double[] p = pursue(vY, vP);
                    dy += p[0];
                    dp += p[1];
                }
                if (--timer <= 0) {
                    if (!track && dist > CORRECT * Math.max(MIN_TOLERANCE, width)) {
                        // a corrective sub-movement
                        planQuintic(eY, eP, aimPitch, width, 0.0, 0.0);
                        state = State.MOVE;
                        double[] m = advanceQuintic();
                        dy += m[0];
                        dp += m[1];
                        endOfMove();
                    } else {
                        // model 3 hands the residual to its catch-ups
                        state = State.IDLE;
                        idleTicks = 0;
                    }
                }
                break;
            default:
                break;
        }
        long[] counts = counts(dy, dp, quantum);
        if (idle && counts[0] == 0 && counts[1] == 0 && dist < LEAVE * tol) {
            return micro(track ? MICRO_YAW_TRACK : MICRO_YAW_MJ);
        }
        microLeft = 0;
        return counts;
    }

    private void startReaction(double dist, double tol) {
        double factor = first ? 1.0 : dist <= 2.0 * tol ? 0.5 : FAR_FACTOR;
        first = false;
        double ms = REACT_MS * factor * Math.exp(rnd.nextGaussian() * REACT_SD);
        timer = Math.max(1, (int) Math.round(ms / 50.0));
        state = State.REACT;
    }

    /** A movement to the aim point, from the view now, starting at the given speed (degrees/s). */
    private void planQuintic(double eY, double eP, double aimPitch, double width, double v0y, double v0p) {
        double d = Math.max(1.0e-6, Math.hypot(eY, eP));
        double w = Math.max(MIN_TOLERANCE, width);
        double t = (FITTS_A + FITTS_B * log2(d / w + 1.0)) / Math.max(0.1, SPEED * speedProfile)
                * (1.0 + VERTICAL_K * Math.abs(eP) / d) * Math.exp(rnd.nextGaussian() * DURATION_SD);
        t = Math.max(DT, t);
        double gain = d > 3.0 * w ? GAIN_FAR + rnd.nextGaussian() * GAIN_FAR_SD
                : GAIN_NEAR + rnd.nextGaussian() * GAIN_NEAR_SD;
        gain = Math.max(GAIN_MIN, Math.min(1.0 + OVERSHOOT_K * OVERSHOOT, gain));
        double side = this.side * curve * d + rnd.nextGaussian() * LATERAL_NOISE * d;
        double hy = gain * eY - eP / d * side;
        double hp = gain * eP + eY / d * side;
        quintic(qy, hy, v0y, t);
        quintic(qp, hp, v0p, t);
        moveT = t;
        moveTime = 0.0;
        planAimY = aimY;
        planAimP = aimPitch;
    }

    /** This tick's piece of the quintic, with the speed-dependent noise. */
    private double[] advanceQuintic() {
        double t0 = moveTime;
        moveTime = Math.min(moveT, moveTime + DT);
        double dy = position(qy, moveTime) - position(qy, t0);
        double dp = position(qp, moveTime) - position(qp, t0);
        double m = Math.hypot(dy, dp);
        double k = Math.sqrt(1.0 - NOISE_AR * NOISE_AR);
        noiseY = NOISE_AR * noiseY + rnd.nextGaussian() * k;
        noiseP = NOISE_AR * noiseP + rnd.nextGaussian() * k;
        return new double[]{dy + noiseY * NOISE_SHARE * m, dp + noiseP * NOISE_SHARE * m};
    }

    private void endOfMove() {
        if (moveTime >= moveT - 1.0e-9) {
            state = State.PAUSE;
            timer = Math.max(1, (int) Math.round(PAUSE_TICKS * Math.exp(rnd.nextGaussian() * 0.3)));
            lastMoveEnd = tick;
        }
    }

    /** Model 3: follows the target's angular speed past the dead zone, the pitch damped. Degrees this tick. */
    private double[] pursue(double vY, double vP) {
        trackGain = trackGainMean + (trackGain - trackGainMean) * TRACK_GAIN_AR + rnd.nextGaussian() * TRACK_GAIN_STEP;
        trackGain = Math.max(0.5, Math.min(TRACK_GAIN_MAX, trackGain));
        double py = Math.abs(vY) < DEAD_YAW ? 0.0 : vY;
        double pp = Math.abs(vP) < DEAD_PITCH ? 0.0 : vP * PITCH_GAIN;
        double cap = MAX_SPEED * SPEED * DT;
        return new double[]{clamp(trackGain * py * DT, cap), clamp(trackGain * pp * DT, cap * PITCH_SPEED_SHARE)};
    }

    /** Model 3: a catch-up saccade when the error passes its threshold, then a pause. Degrees this tick. */
    private double[] catchUp(double eY, double eP, double width, double height, boolean still) {
        if (catchTicks == 0) {
            if (catchPause > 0) {
                catchPause--;
                return new double[2];
            }
            double w = Math.max(MIN_TOLERANCE, width);
            double thY = (still ? CATCH_STILL : CATCH_YAW) * w;
            double thP = still ? CATCH_STILL * w : CATCH_PITCH * Math.max(MIN_TOLERANCE, height);
            if (Math.abs(eY) <= thY && Math.abs(eP) <= thP) {
                return new double[2];
            }
            double amp = Math.hypot(eY, eP);
            double dur = (CATCH_A + CATCH_B * amp) * Math.exp(rnd.nextGaussian() * CATCH_SD);
            catchTicks = Math.max(1, (int) Math.round(dur / DT));
            catchDone = 0;
            catchPrev = 0.0;
            catchY = eY;
            catchP = eP;
        }
        catchDone++;
        double s = smoothstep((double) catchDone / catchTicks);
        double[] out = {(s - catchPrev) * catchY, (s - catchPrev) * catchP};
        catchPrev = s;
        if (catchDone >= catchTicks) {
            catchTicks = 0;
            double pause = gauss(rnd, CATCH_PAUSE, CATCH_PAUSE_SD, 2.0, 4.5)
                    * Math.exp(rnd.nextGaussian() * CATCH_PAUSE_NOISE);
            catchPause = Math.max(2, (int) Math.round(pause));
        }
        return out;
    }

    /** Exactly one count on one axis, sometimes repeated for 2-4 ticks in all. */
    private long[] micro(double yawShare) {
        if (microLeft > 0) {
            microLeft--;
        } else if (rnd.nextDouble() < microShare) {
            microAxis = rnd.nextDouble() < yawShare ? 0 : 1;
            microSign = rnd.nextBoolean() ? 1 : -1;
            microLeft = rnd.nextDouble() < MICRO_HOLD ? 1 + rnd.nextInt(3) : 0;
        } else {
            return STILL;
        }
        return microAxis == 0 ? new long[]{microSign, 0L} : new long[]{0L, microSign};
    }

    // =====================================================================
    //  model 4
    // =====================================================================

    private long[] lognormal(double eY, double eP, double aimPitch, double width, double quantum) {
        double w = Math.max(MIN_TOLERANCE, width);
        double done = Math.max(0.5, Math.min(3.0, LOGN_CORRECT_C * w));
        double dist = Math.hypot(eY, eP);
        double dy = 0.0;
        double dp = 0.0;
        // the slow pursuit, added to everything
        filtY += LOGN_FILTER * (targetSpeed(histY) - filtY);
        filtP += LOGN_FILTER * (targetSpeed(histP) - filtP);
        dy += pursuit * (Math.abs(filtY) < DEAD_YAW ? 0.0 : filtY) * DT;
        dp += pursuit * (Math.abs(filtP) < DEAD_PITCH ? 0.0 : filtP * PITCH_GAIN) * DT;
        switch (state) {
            case IDLE:
                if (dist > LOGN_LEAVE * done) {
                    double ms = gauss(rnd, reactMean, LOGN_REACT_SD, reactMean - LOGN_REACT_CUT * LOGN_REACT_SD,
                            reactMean + LOGN_REACT_CUT * LOGN_REACT_SD);
                    if (tick - lastMoveEnd <= REACQUIRE_TICKS) {
                        ms *= REACQUIRE;
                    }
                    timer = Math.max(1, (int) Math.round(ms / 50.0));
                    state = State.REACT;
                }
                break;
            case REACT:
                if (--timer <= 0) {
                    planLognormal(eY, eP, w);
                    state = State.MOVE;
                    double[] m = advanceLognormal();
                    dy += m[0];
                    dp += m[1];
                    endOfLognormal();
                }
                break;
            case MOVE: {
                double[] m = advanceLognormal();
                dy += m[0];
                dp += m[1];
                endOfLognormal();
                break;
            }
            case PAUSE:
                if (--timer <= 0) {
                    if (dist > done) {
                        planLognormal(eY, eP, w);
                        state = State.MOVE;
                        double[] m = advanceLognormal();
                        dy += m[0];
                        dp += m[1];
                        endOfLognormal();
                    } else {
                        state = State.IDLE;
                    }
                }
                break;
            default:
                break;
        }
        // the tremor, always on: an AR(1) offset per axis, its change goes out this tick
        double k = Math.sqrt(1.0 - TREMOR_AR * TREMOR_AR);
        double ty = TREMOR_AR * tremY + rnd.nextGaussian() * tremorSd * k;
        double tp = TREMOR_AR * tremP + rnd.nextGaussian() * tremorSd * k;
        dy += ty - tremY;
        dp += tp - tremP;
        tremY = ty;
        tremP = tp;
        return counts(dy, dp, quantum);
    }

    private void planLognormal(double eY, double eP, double w) {
        double d = Math.max(1.0e-6, Math.hypot(eY, eP));
        double t = (fittsA + fittsB * log2(d / w + 1.0)) / Math.pow(LOGN_SPEED / 40.0, 0.6)
                * Math.exp(rnd.nextGaussian() * DURATION_SD);
        t = Math.max(DT, t);
        lnSigma = sigma * (first ? LOGN_SIGMA_NEW : 1.0) * Math.exp(rnd.nextGaussian() * 0.05);
        first = false;
        lnMu = t * Math.exp(-LOGN_Z * lnSigma);
        lnNorm = phi(LOGN_Z);
        double gain = gainMean + rnd.nextGaussian() * 0.02;
        double endSide = rnd.nextGaussian() * LOGN_END_SIDE * d;
        perpY = -eP / d;
        perpP = eY / d;
        endY = gain * eY + perpY * endSide;
        endP = gain * eP + perpP * endSide;
        lnDist = d;
        lnBend = side * gauss(rnd, LOGN_CURVE, LOGN_CURVE_SD, 0.0, 0.12);
        lnWobble = rnd.nextGaussian() * LOGN_WOBBLE;
        pathY = 0.0;
        pathP = 0.0;
        moveT = t;
        moveTime = 0.0;
    }

    private double[] advanceLognormal() {
        moveTime = Math.min(moveT, moveTime + DT);
        double p = moveTime >= moveT ? 1.0 : Math.min(1.0, phi(Math.log(moveTime / lnMu) / lnSigma) / lnNorm);
        double off = (lnBend * 4.0 * p * (1.0 - p) + lnWobble * Math.sin(Math.PI * p)) * lnDist;
        double y = p * endY + perpY * off;
        double q = p * endP + perpP * off;
        double dy = y - pathY;
        double dp = q - pathP;
        pathY = y;
        pathP = q;
        double m = Math.hypot(dy, dp);
        double k = Math.sqrt(1.0 - LOGN_NOISE_AR * LOGN_NOISE_AR);
        noiseY = LOGN_NOISE_AR * noiseY + rnd.nextGaussian() * k;
        noiseP = LOGN_NOISE_AR * noiseP + rnd.nextGaussian() * k;
        return new double[]{dy + noiseY * noiseShare * m, dp + noiseP * noiseShare * m};
    }

    private void endOfLognormal() {
        if (moveTime >= moveT - 1.0e-9) {
            state = State.PAUSE;
            double ms = pauseMs * Math.exp(rnd.nextGaussian() * 0.3);
            timer = Math.max(1, (int) Math.round(ms / 50.0));
            lastMoveEnd = tick;
        }
    }

    // =====================================================================
    //  WindMouse
    // =====================================================================

    /** The next point of the path; a new path toward the aim point (whole counts) once the last one is played. */
    private long[] wind(double eY, double eP, double quantum, double speed) {
        if (windPath.isEmpty()) {
            long dy = Math.round(eY / quantum);
            long dp = Math.round(eP / quantum);
            if (dy == 0L && dp == 0L) {
                return STILL;
            }
            planWind(dy, dp, speed * 10.0, speed * 8.0);
            if (windPath.isEmpty()) {
                return STILL;
            }
        }
        return windPath.poll();
    }

    /**
     * One WindMouse path from (0, 0) to the end, in counts, as a moving point. Each step its velocity gets the wind and
     * a pull of {@link #WIND_GRAVITY} toward the end, is held under a cap, and moves the point; a tick's step is kept
     * each time the point's rounded position changes. Away from the end zone the wind is a damped random walk: it keeps
     * {@link #WIND_KEEP} of itself and gets a fresh gust; inside the zone it only dies out and the cap (first the max
     * step) shrinks by sqrt(5) a step. CHOSEN where the description is silent: the gust is uniform on each axis, up to
     * min(wind, distance left) / sqrt(5); over the cap the speed drops to a random share of it between 1/2 and 1; a cap
     * under {@link #WIND_CAP_FLOOR} is drawn again in [3, 6); the path stops within one count of the end.
     */
    private void planWind(double endYaw, double endPitch, double maxStep, double endZone) {
        double[] end = {endYaw, endPitch};
        double[] point = new double[2];
        double[] velocity = new double[2];
        double[] gust = new double[2];
        long[] kept = new long[2];
        double cap = maxStep;
        for (int n = 0; n < WIND_MAX_STEPS; n++) {
            double left = Math.hypot(end[0] - point[0], end[1] - point[1]);
            if (left < 1.0) {
                return;
            }
            boolean away = left >= endZone;
            double strength = Math.min(WIND_FORCE, left) / WIND_ROOT5;
            for (int axis = 0; axis < 2; axis++) {
                gust[axis] *= WIND_KEEP;
                if (away) {
                    gust[axis] += strength * (2.0 * rnd.nextDouble() - 1.0);
                }
            }
            if (!away) {
                cap = cap < WIND_CAP_FLOOR ? WIND_CAP_FLOOR * (1.0 + rnd.nextDouble()) : cap / WIND_ROOT5;
            }
            for (int axis = 0; axis < 2; axis++) {
                velocity[axis] += gust[axis] + WIND_GRAVITY * (end[axis] - point[axis]) / left;
            }
            holdUnder(velocity, cap);
            long[] step = new long[2];
            for (int axis = 0; axis < 2; axis++) {
                point[axis] += velocity[axis];
                long now = Math.round(point[axis]);
                step[axis] = now - kept[axis];
                kept[axis] = now;
            }
            if (step[0] != 0L || step[1] != 0L) {
                windPath.add(step);
            }
        }
    }

    /** A velocity over the cap drops to a random share of the cap, between half and all of it, same direction. */
    private void holdUnder(double[] velocity, double cap) {
        double size = Math.hypot(velocity[0], velocity[1]);
        if (size > cap) {
            double scale = cap * (0.5 + 0.5 * rnd.nextDouble()) / size;
            velocity[0] *= scale;
            velocity[1] *= scale;
        }
    }

    // =====================================================================
    //  helpers
    // =====================================================================

    /** Degrees to whole counts; the fraction left over goes to the next tick. */
    private long[] counts(double dy, double dp, double quantum) {
        double y = dy / quantum + carryY;
        double p = dp / quantum + carryP;
        long ny = Math.round(y);
        long np = Math.round(p);
        carryY = y - ny;
        carryP = p - np;
        return new long[]{ny, np};
    }

    /** The target's angular speed over the last three ticks, degrees/s (0 before three ticks). */
    private double targetSpeed(double[] h) {
        if (hist < 3) {
            return 0.0;
        }
        return (h[(int) (tick % 3)] - h[(int) ((tick + 1) % 3)]) / (2.0 * DT);
    }

    /**
     * The quintic from 0 at speed v0 (acceleration 0) to h at speed 0 (acceleration 0) in t seconds: the minimum
     * jerk path of Flash and Hogan with the general boundary conditions.
     */
    static void quintic(double[] c, double h, double v0, double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        c[0] = 0.0;
        c[1] = v0;
        c[2] = 0.0;
        c[3] = (20.0 * h - 12.0 * v0 * t) / (2.0 * t3);
        c[4] = (-30.0 * h + 16.0 * v0 * t) / (2.0 * t3 * t);
        c[5] = (12.0 * h - 6.0 * v0 * t) / (2.0 * t3 * t2);
    }

    static double position(double[] c, double t) {
        return c[0] + t * (c[1] + t * (c[2] + t * (c[3] + t * (c[4] + t * c[5]))));
    }

    static double velocity(double[] c, double t) {
        return c[1] + t * (2.0 * c[2] + t * (3.0 * c[3] + t * (4.0 * c[4] + t * 5.0 * c[5])));
    }

    /** The quintic smoothstep 10t^3 - 15t^4 + 6t^5. */
    static double smoothstep(double t) {
        double x = Math.max(0.0, Math.min(1.0, t));
        return x * x * x * (10.0 + x * (-15.0 + 6.0 * x));
    }

    /** The standard normal CDF, Abramowitz and Stegun 7.1.26 for erf (error under 1.5e-7). */
    static double phi(double z) {
        double x = Math.abs(z) / Math.sqrt(2.0);
        double t = 1.0 / (1.0 + 0.3275911 * x);
        double poly = ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t;
        double erf = 1.0 - poly * Math.exp(-x * x);
        return z >= 0.0 ? 0.5 * (1.0 + erf) : 0.5 * (1.0 - erf);
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2.0);
    }

    private static double clamp(double v, double cap) {
        return Math.max(-cap, Math.min(cap, v));
    }

    /** A Gaussian draw kept inside [lo, hi] (drawn again, the mean after 16 misses). */
    static double gauss(Random r, double mean, double sd, double lo, double hi) {
        for (int i = 0; i < 16; i++) {
            double v = mean + sd * r.nextGaussian();
            if (v >= lo && v <= hi) {
                return v;
            }
        }
        return Math.max(lo, Math.min(hi, mean));
    }

    static double wrap(double deg) {
        double r = deg % 360.0;
        if (r >= 180.0) {
            r -= 360.0;
        } else if (r < -180.0) {
            r += 360.0;
        }
        return r;
    }
}
