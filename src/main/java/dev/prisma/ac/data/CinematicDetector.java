package dev.prisma.ac.data;

import dev.prisma.ac.util.Clock;

/**
 * Recognizes the cinematic camera ("smooth camera", F8) from the rotations.
 *
 * WHY IT IS NEEDED: the cinematic camera is a client-side smoothing filter. Its rotations are not integer
 * multiples of the mouse quantum and they are smooth, like those of an aimbot with smoothing: without this
 * guard the aim checks would accuse anyone playing (or filming) in cinematic.
 *
 * WHY IT MUST BE HARD TO FAKE: no packet says that the camera is cinematic. Whatever this class accepts is an
 * exemption from the aim checks, decided by what the client sends. Until 0.12.1 it accepted any smooth movement
 * (a change between ticks small compared to the movement itself), so an aimbot with exponential smoothing passed
 * for cinematic and switched the aim checks off by itself, while real cinematic players were missed during
 * fights (bench: sim.CinematicSim).
 *
 * WHAT IT LOOKS FOR (0.12.1): the filter itself. Per axis, every frame, the camera covers a share of the distance
 * still left toward the mouse input, proportional to the frame time and to the sensitivity factor
 * f = (0.6 s + 0.2)^3 x 8. When the hand rests, the rotation of each tick is the previous one times about
 * exp(-0.05 f): between 0.82 (sensitivity 200%) and 0.997 (0%), slower than any useful aimbot, and tied to the
 * sensitivity the resolver learned before F8 was pressed.
 * <ul>
 *   <li><b>Tail</b> (the only way to turn it on): TAIL_RATIOS tick-to-tick ratios in a row in which yaw and pitch
 *       keep their direction and change speed by the SAME ratio (they share the same frames, so even with
 *       jittery fps the two ratios differ only by float rounding and by a hand that barely moves: AGREE),
 *       decaying by at least DECAY_MIN overall with a mean ratio that matches the learned sensitivity (the fps
 *       jitter only moves the two ends of the run). A tail keeps it on for HOLD_MILLIS. An aimbot decays like
 *       this only on a straight line toward a still point, at the speed of the player's own camera.</li>
 *   <li><b>Staying on</b>: fights have no rests, so no tails. The filter inverted gives the hand input of every
 *       tick, (delta - decay x previous) / (1 - decay): while it stays calm (INPUT_CALM) the camera is still the
 *       filter, and each calm tick keeps it on EXTEND_MILLIS more.</li>
 *   <li><b>Contradictions</b>. A hand input above INPUT_MAX degrees in one tick (an aimbot that snaps) ends it at
 *       once. The filter never stops dead: after a real movement it keeps decaying for seconds, so a short stop
 *       (a tick without rotation, or an axis exactly still) leaves only GRACE_MILLIS and then only a new tail turns
 *       it back on. A stop of SCREEN_TICKS or more is a screen (chat, inventory: the mouse is released, the camera
 *       freezes and then goes on from where it was): the state goes on too.</li>
 * </ul>
 * What remains possible for a cheat that knows all this: imitate the tail of the player's own camera now and then
 * and aim smoothly in between, without any snap (bench FAKE_TAIL: the quantization check still catches most of
 * them, in the moments the imitation fails).
 */
public final class CinematicDetector {

    /** Tick-to-tick ratios in a row needed for a tail. */
    static final int TAIL_RATIOS = 4;
    /** The tail must lose at least this share of its speed (constant-speed turns are not tails). */
    static final double DECAY_MIN = 0.06;
    /** Mean per-tick ratio accepted when no sensitivity was ever learned. */
    static final double RATIO_LOW = 0.70;
    static final double RATIO_HIGH = 0.999;
    /** Tolerance on the log of the mean ratio against the learned sensitivity: base + fps jitter at the ends. */
    static final double LOG_BASE = 0.04;
    static final double LOG_ENDS = 0.5;
    /** Per-tick ratio limits inside a tail (fps jitter). */
    static final double STEP_RATIO_MIN = 0.45;
    static final double STEP_RATIO_MAX = 1.6;
    /** Yaw and pitch ratios must agree within this (plus the float rounding of the client's frames). */
    static final double AGREE = 0.03;
    /** Smallest delta (degrees) whose ratio means something. */
    static final double STEP_MIN = 0.02;
    /** A movement at least this large (degrees) cannot be followed by a dead stop under the filter. */
    static final double STOP_MIN = 0.05;
    /** Most mouse input (degrees per tick) the inverted filter may ask of a hand. */
    static final double INPUT_MAX = 60.0;
    /** While cinematic, a tick that needs at most this input (degrees) keeps it on for EXTEND_MILLIS more. */
    static final double INPUT_CALM = 25.0;
    static final long EXTEND_MILLIS = 2000L;
    static final long HOLD_MILLIS = 8000L;
    static final long GRACE_MILLIS = 1500L;
    /** A camera still for at least this long had a screen open (chat, inventory), not a dead stop. */
    static final int SCREEN_TICKS = 8;
    static final long SCREEN_MILLIS = 400L;

    private double lastYaw;
    private double lastPitch;
    /** The current run: ratios in a row with yaw and pitch decaying together, and the sum of their logs. */
    private int run;
    private double logSum;
    private boolean haveLast;
    private float lastPitchAbs;
    private long lastTick = -1L;
    private long lastRotationAt;
    private boolean onAtLastRotation;
    /** Sensitivity factor of the last learned quantum (it survives a relearn), 0 = never learned. */
    private double factor;
    /** Per-tick decay of the last tail, NaN before the first. */
    private double decay = Double.NaN;
    /** Written by the Netty thread, read by checks that run on the main thread too. */
    private volatile long cinematicUntil;
    private boolean stoppedDead;
    /** After a dead stop or a contradiction only a new tail turns it (back) on, calm ticks do not. */
    private boolean needTail = true;
    private String reason = "-";

    public void process(RotationUpdate update) {
        PlayerData data = update.getData();
        double quantum = data.getSensitivity().getQuantum();
        if (quantum > 0.0) {
            factor = quantum / 0.15;
        }
        if (data.viewTurnedByServer() || data.isInVehicle()) {
            // the server (or the vehicle) turned the view: these deltas are not the camera's
            resetRun();
            haveLast = false;
            return;
        }
        double dy = update.getDeltaYaw();
        double dp = update.getDeltaPitch();
        if (dy == 0.0 && dp == 0.0) {
            return; // a rotation sent again (teleport reply), not a tick of the camera
        }
        long now = Clock.millis();
        float absYaw = update.getTo().getX();
        float absPitch = update.getTo().getY();
        long tick = data.getClientTick();
        // ticks without any rotation in between (only clients that close their ticks say so; the others by time)
        long stillTicks = data.supportsTickEnd() && lastTick >= 0 ? tick - lastTick - 1 : -1L;
        boolean skipped = stillTicks >= 1;
        boolean screen = stillTicks >= SCREEN_TICKS
                || stillTicks < 0 && lastRotationAt > 0L && now - lastRotationAt >= SCREEN_MILLIS;
        lastTick = tick;
        lastRotationAt = now;

        if (haveLast && screen) {
            // a screen was open (chat, inventory): the mouse was released and the camera froze, and the filter
            // goes on from where it was: so does the state
            if (onAtLastRotation) {
                cinematicUntil = Math.max(cinematicUntil, now + EXTEND_MILLIS);
            }
            stoppedDead = false;
            resetRun();
        } else if (haveLast) {
            boolean clamp = Math.abs(absPitch) >= 89.5f || Math.abs(lastPitchAbs) >= 89.5f;
            double yawStop = Math.max(STOP_MIN, 64.0 * Math.ulp(Math.abs(absYaw)));
            boolean stop = Math.abs(lastYaw) >= yawStop && (skipped || dy == 0.0)
                    || !clamp && Math.abs(lastPitch) >= STOP_MIN && (skipped || dp == 0.0);
            if (stoppedDead) {
                // it moves again after a dead stop: a screen that was open, or not the filter at all. Only a
                // new tail (the frozen camera going on from where it was gives one at once) extends it again
                stoppedDead = false;
                needTail = true;
                cinematicUntil = Math.min(cinematicUntil, now + GRACE_MILLIS);
            }
            if (stop) {
                stoppedDead = true;
                if (isCinematic()) {
                    reason = "dead stop";
                }
            } else if (!skipped && isCinematic()) {
                double input = inputNeeded(dy, dp);
                if (input > INPUT_MAX) {
                    end();
                    reason = "input " + Math.round(input) + "°";
                } else if (input <= INPUT_CALM && !needTail) {
                    // a calm hand behind the filter: the cinematic camera goes on (fights have no rests)
                    cinematicUntil = Math.max(cinematicUntil, now + EXTEND_MILLIS);
                }
            }
            if (!skipped && decaysTogether(dy, dp, absYaw, absPitch)) {
                run++;
                logSum += Math.log(dy / lastYaw);
                if (run >= TAIL_RATIOS && isTail()) {
                    decay = Math.exp(logSum / run);
                    cinematicUntil = Math.max(cinematicUntil, now + HOLD_MILLIS);
                    needTail = false;
                    reason = "tail";
                }
            } else {
                resetRun();
            }
        }
        lastYaw = dy;
        lastPitch = dp;
        lastPitchAbs = absPitch;
        onAtLastRotation = isCinematic();
        haveLast = true;
    }

    /**
     * Both axes keep their direction and change speed by the same ratio: the frames are the same for both, so
     * under the filter (hand at rest) the ratios differ only by the float rounding of the client's frames.
     */
    private boolean decaysTogether(double dy, double dp, float absYaw, float absPitch) {
        if (Math.abs(dy) < STEP_MIN || Math.abs(dp) < STEP_MIN || Math.abs(lastYaw) < STEP_MIN
                || Math.abs(lastPitch) < STEP_MIN || Math.signum(dy) != Math.signum(lastYaw)
                || Math.signum(dp) != Math.signum(lastPitch)) {
            return false;
        }
        double rounding = 16.0 * Math.ulp(Math.abs(absYaw)) / Math.min(Math.abs(dy), Math.abs(lastYaw))
                + 16.0 * Math.ulp(Math.abs(absPitch)) / Math.min(Math.abs(dp), Math.abs(lastPitch));
        if (rounding > 0.02) {
            return false;
        }
        double ry = dy / lastYaw;
        double rp = dp / lastPitch;
        return ry >= STEP_RATIO_MIN && ry <= STEP_RATIO_MAX && Math.abs(ry - rp) <= AGREE + rounding;
    }

    /** The run decays overall, as fast as this player's camera would. */
    private boolean isTail() {
        if (Math.exp(logSum) > 1.0 - DECAY_MIN) {
            return false;
        }
        double logMean = logSum / run;
        if (factor > 0.0) {
            return Math.abs(logMean + 0.05 * factor) <= LOG_BASE + LOG_ENDS / run;
        }
        double mean = Math.exp(logMean);
        return mean >= RATIO_LOW && mean <= RATIO_HIGH;
    }

    /**
     * The hand input (degrees, the larger axis) the filter would need for this tick:
     * (delta - decay x previous) / (1 - decay), with the fastest decay still plausible for this player (the
     * smallest input).
     */
    private double inputNeeded(double dy, double dp) {
        double p = !Double.isNaN(decay) ? decay - 0.08
                : factor > 0.0 ? Math.exp(-0.05 * factor) - 0.08 : RATIO_LOW;
        p = Math.max(0.5, Math.min(0.99, p));
        double inYaw = (dy - p * lastYaw) / (1.0 - p);
        double inPitch = (dp - p * lastPitch) / (1.0 - p);
        return Math.max(Math.abs(inYaw), Math.abs(inPitch));
    }

    private void resetRun() {
        run = 0;
        logSum = 0.0;
    }

    private void end() {
        cinematicUntil = 0L;
        needTail = true;
        resetRun();
    }

    public boolean isCinematic() {
        return Clock.millis() < cinematicUntil;
    }

    /** For /prisma info: the state and the last thing that changed it (tail, dead stop, input N degrees). */
    public String describe() {
        String why;
        switch (reason) {
            case "tail":
                why = dev.prisma.ac.gui.Lang.t("coda del filtro", "filter tail");
                break;
            case "dead stop":
                why = dev.prisma.ac.gui.Lang.t("fermata secca", "dead stop");
                break;
            case "-":
                why = dev.prisma.ac.gui.Lang.t("mai vista", "never seen");
                break;
            default:
                why = reason; // "input N°"
        }
        String decayText = Double.isNaN(decay) ? "" : String.format(java.util.Locale.ROOT, ", %.3f/tick", decay);
        return (isCinematic() ? dev.prisma.ac.gui.Lang.t("si'", "on") : dev.prisma.ac.gui.Lang.t("no", "off"))
                + " (" + why + decayText + ")";
    }

    /** The last thing that changed the state: "tail", "dead stop", "input N°" or "-". */
    public String getReason() {
        return reason;
    }
}
