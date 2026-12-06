package dev.prisma.ac.check.aim;

import dev.prisma.ac.data.SensitivityResolver;

/**
 * The aim of a player out of combat, split into turns, with the three aim signals of the combat checks measured on
 * each turn. No server types: the bench ({@code sim.AfkSim}) runs this same class.
 *
 * <p>Written for the RANDOM rule of {@code afkmacro} and kept apart so that the {@code baritone} check can call it
 * too: the aim checks run only in combat, and a program that turns the view while nobody fights is seen
 * only here. The caller passes {@code judged = false} wherever the rules do not hold: combat, vehicles, teleports and
 * views turned by the server, cinematic camera, spectators ({@link IdleAimGate} on the server). Zoom, sensitivity
 * changes, the spyglass and controllers are handled here, through the trusted grid.
 *
 * <h3>Turns</h3>
 * A turn is a run of ticks where the view moved, ended by {@link #GAP} still ticks. When it ends it is one of:
 * <ul>
 *   <li>{@link #SMALL}: less than {@link #MIN_PATH} degrees in all (a mouse sensor trembling on the desk);</li>
 *   <li>{@link #SNAP}: a single moving tick, at least {@link #MIN_PATH} degrees;</li>
 *   <li>{@link #HAND}: two or more moving ticks, at least {@link #MIN_PATH} degrees.</li>
 * </ul>
 *
 * <h3>The three signals, per turn</h3>
 * <ul>
 *   <li>quantization ({@link #grid}): every step against the trusted grid, the quantum of the mouse (see
 *       {@link SensitivityResolver}). A mouse moves by whole counts, so a step of the hand fits the grid on both
 *       axes; a rotation written by a program (a random number of degrees) fits it only by chance;</li>
 *   <li>determinism ({@link #axis}): one axis exactly still on every step. A hand moving the mouse sideways moves it
 *       a count up or down now and then; a program that only adds yaw never does. On its own this says little: a
 *       short flick of the hand is often pure too;</li>
 *   <li>smoothing ({@link #kind}): a {@link #SNAP} goes from rest to rest in one tick, with no ramp up or down.</li>
 * </ul>
 *
 * <h3>The trusted grid</h3>
 * The last quantum the resolver locked, kept when the resolver loses it: a program that writes random rotations
 * breaks the lock, and the grid has to outlive that. Random rotations can also make the resolver lock again on a
 * wrong, smaller quantum, so while the grid holds a lock on another quantum is only a candidate, taken when a turn of
 * the hand fits it on every judged step (at least two). The grid is dropped when a turn of two or more moving ticks
 * steps off it at least twice and more often than it steps on it: the hand itself left the grid (a zoom mod, the
 * slider, a controller). After a drop, a new lock of the resolver, or a turn of the hand that fits the resolver's
 * quantum on every judged step, brings a grid back. {@link #gridChanged} tells the caller to forget what it counted
 * on the old grid. Through the spyglass the client uses an eighth of the quantum, so a step that fits q/8 says
 * nothing.
 *
 * <p>Not thread-safe: one instance per player, fed from the thread that handles that player's packets.
 */
public final class IdleAim {

    /** Still ticks that end a turn. */
    public static final int GAP = 3;
    /** Below this, in degrees summed over the turn (yaw and pitch), the turn is {@link #SMALL}. */
    public static final double MIN_PATH = 1.0;

    public static final int SMALL = 0;
    public static final int SNAP = 1;
    public static final int HAND = 2;

    public static final int GRID_UNKNOWN = 0;
    public static final int GRID_ON = 1;
    public static final int GRID_OFF = 2;

    /** Both axes moved in the turn. */
    public static final int AXIS_BOTH = 0;
    /** Only the yaw moved: the pitch was exactly still on every step. */
    public static final int AXIS_YAW = 1;
    /** Only the pitch moved: the yaw was exactly still on every step. */
    public static final int AXIS_PITCH = 2;

    /** Pitch at the top or the bottom: the client cuts the step, which then fits no grid. */
    public static final double PITCH_CLAMP = 89.99;
    /** Smaller steps of an axis are not judged. */
    public static final double MIN_DELTA = 0.02;
    /** Larger yaw steps are not judged (more than a full circle in one tick). */
    public static final double MAX_YAW = 360.0;
    /**
     * A step is judged (on or off the grid) only if q/8 (the spyglass) is this many times its own slack. The same
     * bar for both answers: a step that could fit by chance but could never be off would only push the count
     * towards "on" (a random yaw at a large angle, where the float slack is large).
     */
    public static final double SPY_RESOLUTION = 8.0;
    /** Two quanta closer than this (relative) are the same grid. */
    public static final double SAME_QUANTUM = 1.0e-3;
    /** The least error per step allowed for a quantum (relative), as {@link SensitivityResolver#fitsQuantum}. */
    private static final double MIN_UNCERTAINTY = 1.0e-6;

    // ---- the turn that just ended (valid after tick() returned true)
    /** {@link #SMALL}, {@link #SNAP} or {@link #HAND}. */
    public int kind;
    /** {@link #AXIS_BOTH}, {@link #AXIS_YAW} or {@link #AXIS_PITCH}. */
    public int axis;
    /** {@link #GRID_OFF} if any step was off the trusted grid, else {@link #GRID_ON} if any was on it. */
    public int grid;
    /** Moving ticks. */
    public int moves;
    /** Degrees, yaw and pitch summed step by step. */
    public double path;
    /** Where the view ended, from where it started (degrees, the yaw not wrapped). */
    public double netYaw;
    public double netPitch;
    /** Steps on and off the trusted grid. */
    public int stepsOn;
    public int stepsOff;
    /** The tick (see {@link #now()}) of the first moving step. */
    public long startTick;
    /** The trusted grid was adopted, changed or dropped on this tick. */
    public boolean gridChanged;

    private long t;
    private boolean have;
    private float pYaw;
    private float pPitch;

    // the turn in progress
    private boolean inTurn;
    private int still;
    private int curMoves;
    private double curPath;
    private double curYaw;
    private double curPitch;
    private boolean onlyYaw;
    private boolean onlyPitch;
    private int curOn;
    private int curOff;
    private int candOn;
    private int candOff;
    private long curStart;

    // the trusted grid
    private double tq = Double.NaN;
    private double tUnc;
    private boolean dropped;
    private double droppedQ;
    private boolean sawUnlock;
    private double candQ = -1.0;
    private double candUnc;

    /**
     * One client tick.
     *
     * @param quantum     the quantum the resolver has locked now ({@link SensitivityResolver#getQuantum()}), -1 if
     *                    none
     * @param uncertainty its error per step ({@link SensitivityResolver#getUncertainty()}), -1 if none
     * @param judged      false where the rules do not hold (combat, vehicles, teleports...): the turn in progress
     *                    is forgotten, the grid is kept
     * @return true if a turn ended on this tick: its numbers are in the public fields
     */
    public boolean tick(float yaw, float pitch, double quantum, double uncertainty, boolean judged) {
        t++;
        gridChanged = false;
        adopt(quantum, uncertainty);
        if (!judged) {
            have = false;
            inTurn = false;
            return false;
        }
        if (!have) {
            have = true;
            pYaw = yaw;
            pPitch = pitch;
            return false;
        }
        boolean ended = false;
        double dy = (double) yaw - (double) pYaw;
        double dp = (double) pitch - (double) pPitch;
        if (dy != 0.0 || dp != 0.0) {
            if (!inTurn) {
                begin();
            }
            still = 0;
            curMoves++;
            curPath += Math.abs(dy) + Math.abs(dp);
            curYaw += dy;
            curPitch += dp;
            onlyYaw &= dp == 0.0;
            onlyPitch &= dy == 0.0;
            int v = verdict(dy, dp, pYaw, yaw, pPitch, pitch, tq, tUnc);
            if (v == GRID_ON) {
                curOn++;
            } else if (v == GRID_OFF) {
                curOff++;
            }
            if (candQ > 0.0) {
                int c = verdict(dy, dp, pYaw, yaw, pPitch, pitch, candQ, candUnc);
                if (c == GRID_ON) {
                    candOn++;
                } else if (c == GRID_OFF) {
                    candOff++;
                }
            }
            if (!Double.isNaN(tq) && curMoves >= 2 && curOff >= 2 && curOff > curOn) {
                drop(); // the hand itself left the grid
            }
        } else if (inTurn && ++still >= GAP) {
            finish();
            ended = true;
        }
        pYaw = yaw;
        pPitch = pitch;
        return ended;
    }

    /** A turn of two or more moving ticks, at least {@link #MIN_PATH} degrees, is going on: a hand at the mouse. */
    public boolean handTurnRunning() {
        return inTurn && curMoves >= 2 && curPath >= MIN_PATH;
    }

    /** Forget the turn in progress (the next tick only sets the starting point). The trusted grid is kept. */
    public void reset() {
        have = false;
        inTurn = false;
    }

    /** This instance's tick count. */
    public long now() {
        return t;
    }

    /** The trusted quantum, or NaN if there is none. */
    public double trustedQuantum() {
        return tq;
    }

    private void begin() {
        inTurn = true;
        still = 0;
        curMoves = 0;
        curPath = 0.0;
        curYaw = 0.0;
        curPitch = 0.0;
        onlyYaw = true;
        onlyPitch = true;
        curOn = 0;
        curOff = 0;
        candOn = 0;
        candOff = 0;
        curStart = t;
    }

    private void finish() {
        inTurn = false;
        moves = curMoves;
        path = curPath;
        netYaw = curYaw;
        netPitch = curPitch;
        stepsOn = curOn;
        stepsOff = curOff;
        startTick = curStart;
        kind = curPath < MIN_PATH ? SMALL : curMoves == 1 ? SNAP : HAND;
        axis = onlyYaw ? AXIS_YAW : onlyPitch ? AXIS_PITCH : AXIS_BOTH;
        grid = curOff > 0 ? GRID_OFF : curOn > 0 ? GRID_ON : GRID_UNKNOWN;
        if (candQ > 0.0 && kind == HAND && candOn >= 2 && candOff == 0) {
            trust(candQ, candUnc); // the hand is on the resolver's grid
        }
    }

    private void adopt(double q, double uncertainty) {
        boolean locked = q > 0.0;
        double perStep = locked ? Math.max(uncertainty, q * MIN_UNCERTAINTY) : 0.0;
        if (dropped) {
            if (!locked) {
                sawUnlock = true;
                candQ = -1.0;
            } else if (sawUnlock || Math.abs(q - droppedQ) > SAME_QUANTUM * droppedQ) {
                trust(q, perStep); // the resolver locked again, or on another quantum
            } else {
                candQ = q; // the old lock, still held: only a turn of the hand that fits it brings it back
                candUnc = perStep;
            }
            return;
        }
        if (!locked) {
            candQ = -1.0;
            return; // the grid outlives a lost lock
        }
        if (Double.isNaN(tq)) {
            trust(q, perStep);
        } else if (Math.abs(q - tq) > SAME_QUANTUM * tq) {
            // another quantum while the grid holds: random rotations can make the resolver lock a wrong one, so
            // only a turn of the hand that fits it, or one that leaves the old grid, decides
            candQ = q;
            candUnc = perStep;
        } else {
            tq = q; // the same grid, refined
            tUnc = perStep;
            candQ = -1.0;
        }
    }

    private void trust(double q, double perStep) {
        tq = q;
        tUnc = perStep;
        dropped = false;
        sawUnlock = false;
        candQ = -1.0;
        gridChanged = true;
    }

    private void drop() {
        droppedQ = tq;
        tq = Double.NaN;
        dropped = true;
        sawUnlock = false;
        candQ = -1.0;
        gridChanged = true;
    }

    /**
     * One step against the grid {@code q}: off if any judged axis is off, on if any is on, unknown otherwise (no
     * grid, axes too small or at the pitch clamp, too little resolution, the spyglass).
     */
    static int verdict(double dy, double dp, float fromYaw, float toYaw, float fromPitch, float toPitch, double q,
            double perStep) {
        if (!(q > 0.0)) {
            return GRID_UNKNOWN;
        }
        int p = GRID_UNKNOWN;
        double ap = Math.abs(dp);
        if (ap >= MIN_DELTA && Math.abs(fromPitch) < PITCH_CLAMP && Math.abs(toPitch) < PITCH_CLAMP) {
            p = axisVerdict(ap, Math.max(Math.abs(fromPitch), Math.abs(toPitch)), q, perStep);
        }
        int y = GRID_UNKNOWN;
        double ay = Math.abs(dy);
        if (ay >= MIN_DELTA && ay <= MAX_YAW) {
            y = axisVerdict(ay, Math.max(Math.abs(fromYaw), Math.abs(toYaw)), q, perStep);
        }
        if (p == GRID_OFF || y == GRID_OFF) {
            return GRID_OFF;
        }
        if (p == GRID_ON || y == GRID_ON) {
            return GRID_ON;
        }
        return GRID_UNKNOWN;
    }

    static int axisVerdict(double delta, double magnitude, double q, double perStep) {
        double scoped = q / 8.0;
        double scopedSlack = SensitivityResolver.fitSlack(delta, magnitude, scoped, perStep / 8.0);
        if (scoped < SPY_RESOLUTION * scopedSlack) {
            return GRID_UNKNOWN; // too little resolution for either answer
        }
        if (fits(delta, q, SensitivityResolver.fitSlack(delta, magnitude, q, perStep))) {
            return GRID_ON;
        }
        return fits(delta, scoped, scopedSlack) ? GRID_UNKNOWN : GRID_OFF;
    }

    private static boolean fits(double delta, double q, double slack) {
        double abs = Math.abs(delta);
        long k = Math.round(abs / q);
        return Math.abs(abs - k * q) <= slack;
    }
}
