package dev.prisma.ac.check.world;

import dev.prisma.ac.check.aim.IdleAim;

/**
 * The tick-by-tick logic of {@link AfkMacroCheck}, with no server types: the bench ({@code sim.AfkSim})
 * runs this same class.
 *
 * <h3>Actions</h3>
 * An action is a burst of input (keys, a change of the view, sneak, a hand action, movement that no push explains)
 * after at least {@link #MIN_GAP} idle ticks; it ends after {@link #MIN_GAP} idle ticks again. At its end it is
 * one of:
 * <ul>
 *   <li>trivial: it went nowhere (less than {@link #MIN_ROT} degrees and {@link #MIN_POS} blocks away from the
 *       start, at any point): a click, a key tap against a wall;</li>
 *   <li>unclean: a wall, sneak, a push or a hit got in the way, so where it ended says nothing;</li>
 *   <li>closed: it came back exactly where it started (view to {@link #CLOSE_ROT} degrees, position to
 *       {@link #CLOSE_POS} blocks);</li>
 *   <li>open: it went somewhere and stayed there.</li>
 * </ul>
 * An action longer than {@link #MAX_ACTION} ticks is someone playing: what came before is forgotten. An action
 * made only of hand actions (no key, no turn of the view, no sneak, no movement of its own) is not counted at all:
 * attack held by a weight on the mouse button in front of a block that grows back (a cobblestone generator, a
 * piston clock) digs it at the server's pace, to the tick, and that is legit AFK. An out-and-back of the view of
 * less than {@link #MIN_TURN} degrees that went nowhere counts as trivial: a mouse sensor trembling on the desk
 * does exactly that.
 *
 * <h3>Rules</h3>
 * <ul>
 *   <li>{@link #PERIOD}: {@link #periodN} intervals in a row between the starts of the actions identical to the
 *       tick. A hand on a keyboard is never that regular for long.</li>
 *   <li>{@link #CLOSED}: the actions that went somewhere all came back, scoring {@link #turnWeight} for each one
 *       that turned the view by at least one degree and brought it back to {@link #CLOSE_ROT} degrees, and 1 for
 *       each one that only used keys, up to {@link #closedScore}. Trivial and unclean actions are skipped, an open
 *       one ends the count.</li>
 *   <li>{@link #SHAPE}: {@link #shapeN} bursts of rotation in a row identical tick by tick ({@link #CLOSE_ROT}
 *       degrees), pauses inside the burst included. Only bursts that turned the view by at least
 *       {@link #MIN_TURN} degrees count; smaller ones are skipped.</li>
 *   <li>{@link #SPIN}: the same rotation step {@link #spinN} ticks in a row.</li>
 *   <li>{@link #RANDOM}: the view turned by a program, one random gesture after the other with no rest
 *       of half a second in between (so it is one endless action for the rules above). Out of combat the aim is
 *       split into turns by {@link IdleAim}; {@link #randomN} turns in a row that are a single tick from rest to
 *       rest (no ramp: smoothing), on one axis only with the other exactly still (determinism) and off the grid of
 *       the player's own mouse (quantization), with at most one on the grid for every four off it. Where the grid
 *       cannot say anything (nothing locked yet, or a yaw so large that the float slack covers the grid),
 *       {@link #pureN} such turns in a row with at most one in twenty on the grid. A turn of the hand (two or more
 *       moving ticks, at least a degree), a snap on both axes, a movement key, walking or a fight ends the count; a
 *       new grid (zoom, slider, controller) restarts the counts on it.</li>
 * </ul>
 * A hit is a test the player cannot prepare: an action that starts 1 to {@link #REACT} ticks after it and does
 * not come back (open, or unclean with the view moved by at least one degree) proves someone is at the keyboard
 * and clears the evidence. Knockback moves a macro too, so a push alone proves nothing. Random gestures always look
 * like a reaction, so a hit does not touch the count of {@link #RANDOM}.
 *
 * <p>Not thread-safe: one instance per player, fed from the thread that handles that player's packets.
 */
public final class AfkMacroDetector {

    public static final int NONE = 0;
    public static final int PERIOD = 1;
    public static final int CLOSED = 2;
    public static final int SHAPE = 3;
    public static final int SPIN = 4;
    public static final int RANDOM = 5;

    /** Movement keys held this tick (PLAYER_INPUT, 1.21.2+), sneak excluded. */
    public static final int KEY_FORWARD = 1;
    public static final int KEY_BACK = 2;
    public static final int KEY_LEFT = 4;
    public static final int KEY_RIGHT = 8;
    public static final int KEY_JUMP = 16;

    /** Idle ticks that separate two actions (and let the body settle). */
    public static final int MIN_GAP = 10;
    /** An action longer than this is someone playing, not a macro tapping a key. */
    public static final int MAX_ACTION = 100;
    /** Ticks after a hit in which an action that doesn't come back counts as a reaction. */
    public static final int REACT = 30;
    /** A closed action ends within this distance of where it started (blocks). */
    public static final double CLOSE_POS = 0.02;
    /** A closed action ends within this angle of where it started (degrees). */
    public static final double CLOSE_ROT = 1.0e-3;
    /** Below this the action didn't really go anywhere (degrees, blocks). */
    public static final double MIN_ROT = 0.1;
    public static final double MIN_POS = 0.1;
    /**
     * Below this (degrees) a turn of the view is a trembling sensor or a nudge: it scores nothing for the closed
     * rule and the shape rule, and is no reaction to a hit.
     */
    public static final double MIN_TURN = 1.0;
    /** Actions remembered for the closed rule. */
    public static final int RING = 128;

    private static final int A_TRIVIAL = 0;
    private static final int A_CLOSED = 1;
    private static final int A_OPEN = 2;
    private static final int A_UNCLEAN = 3;
    private static final long NO_TICK = Long.MIN_VALUE;
    private static final long NO_DELTA = Long.MIN_VALUE;

    /** Identical intervals in a row for {@link #PERIOD}. */
    public int periodN = 20;
    /** Score of closed actions in a row for {@link #CLOSED}. */
    public int closedScore = 60;
    /** What a closed action that turned the view scores (a key-only one scores 1). */
    public int turnWeight = 3;
    /** Identical rotation bursts in a row for {@link #SHAPE}. */
    public int shapeN = 8;
    /** Ticks with the same rotation step for {@link #SPIN}. */
    public int spinN = 600;
    /** One-axis snaps off the grid in a row for {@link #RANDOM}. */
    public int randomN = 40;
    /** One-axis snaps in a row, with the grid saying nothing, for {@link #RANDOM}. */
    public int pureN = 200;
    /** The last {@link #RANDOM} came from {@link #pureN} (no grid), not from {@link #randomN}. */
    public boolean randomPure;

    /** How many times a reaction to a hit cleared the evidence. */
    public int presenceResets;
    /** Longest streak each rule saw (how close the player came to a flag). */
    public int maxEqual;
    public int maxClosed;
    public int maxShape;
    public int maxSpin;
    /** {@link #RANDOM}, one signal each: one-axis snaps off the grid in a row (quantization). */
    public int maxRandomOff;
    /** One-axis snaps in a row, on the grid or not (determinism of the axis). */
    public int maxPureRun;
    /** Intervals in a row of 4 to 7 ticks between the starts of the gestures, hand ones too (determinism of time). */
    public int maxRhythm;
    /** Snaps in a row, any axis, with no turn of the hand in between (smoothing). */
    public int maxSnapRun;
    /**
     * What the last rule that fired saw: the interval in ticks ({@link #PERIOD}), the score ({@link #CLOSED}), the
     * ticks of the burst ({@link #SHAPE}), the yaw step in degrees ({@link #SPIN}), the snaps off the grid or, if
     * {@link #randomPure}, the one-axis snaps ({@link #RANDOM}).
     */
    public double detail;

    private boolean have;
    private long t;
    private float pYaw;
    private float pPitch;
    private double pX;
    private double pY;
    private double pZ;
    private boolean pSneak;

    // the current action
    private int idle = MIN_GAP;
    private boolean inAction;
    private long onset;
    private float aYaw;
    private float aPitch;
    private double aX;
    private double aY;
    private double aZ;
    private double rotExc;
    private double posExc;
    private boolean unclean;
    private boolean own;

    // the current rotation burst
    private int rotIdle = MIN_GAP;
    private boolean inRot;
    private boolean rotBusy;
    private long rotSig;
    private int rotTicks;
    private double rotBurstExc;
    private float rYaw;
    private float rPitch;
    private long spinDelta = NO_DELTA;
    private int spinRun;

    // evidence
    private final long[] ringOnset = new long[RING];
    private final byte[] ringKind = new byte[RING];
    private final byte[] ringWeight = new byte[RING];
    private int ringHead;
    private int ringSize;
    private int eqRun;
    private long lastInterval = -1L;
    private long lastShape;
    private int shapeRun;
    private long stimulusAt = NO_TICK;

    // random gestures
    private final IdleAim aim = new IdleAim();
    private int rOn;
    private int rOff;
    private int pureRun;
    private int snapRun;
    private int rhythmRun;
    private long lastGesture = NO_TICK;

    /**
     * Forget everything (the player is somewhere the rules don't hold: a vehicle, water, a teleport...). The next
     * tick only sets the starting point.
     */
    public void reset() {
        have = false;
    }

    /**
     * One client tick, at its end.
     *
     * @param collision the client declared a horizontal collision in this tick
     * @param keys      the movement keys held ({@code KEY_*}), 0 if unknown
     * @param sneak     sneak held
     * @param hand      a swing, attack, use, dig or drop in this tick
     * @param pushed    something other than the player moved the body (knockback, an entity, a piston)
     * @param hit       the player has just been hit
     * @param quantum   the quantum the sensitivity resolver has locked now, -1 if none ({@link #RANDOM})
     * @param uncertainty its error per step, -1 if none
     * @param aimJudged the aim can be judged for {@link #RANDOM}: false in combat
     * @return the rule that fired on this tick, or {@link #NONE}
     */
    public int tick(float yaw, float pitch, double x, double y, double z, boolean collision, int keys,
            boolean sneak, boolean hand, boolean pushed, boolean hit, double quantum, double uncertainty,
            boolean aimJudged) {
        t++;
        if (!have) {
            have = true;
            resetAll();
            aim.tick(yaw, pitch, quantum, uncertainty, aimJudged);
            remember(yaw, pitch, x, y, z, sneak);
            return NONE;
        }
        int fired = NONE;
        if (hit) {
            stimulusAt = t;
            if (inAction) {
                unclean = true;
            }
        }
        boolean rot = yaw != pYaw || pitch != pPitch;
        double dx = x - pX;
        double dy = y - pY;
        double dz = z - pZ;
        boolean moved = !pushed && (dx * dx + dz * dz > 1.0e-12 || Math.abs(dy) > 1.0e-6);
        boolean ownInput = rot || keys != 0 || sneak != pSneak || moved;
        boolean active = ownInput || hand;

        // ---- rotation bursts (also for players who never stop walking)
        if (rot) {
            long d = quantDelta(yaw - pYaw, pitch - pPitch);
            if (d == spinDelta) {
                spinRun++;
            } else {
                spinDelta = d;
                spinRun = 1;
            }
            maxSpin = Math.max(maxSpin, spinRun);
            if (spinRun >= spinN) {
                fired = SPIN;
                detail = wrap(yaw - pYaw);
                spinRun = 0;
            }
            if (!rotBusy) {
                if (!inRot) {
                    inRot = true;
                    rotSig = 1469598103934665603L;
                    rotTicks = 0;
                    rotBurstExc = 0.0;
                    rYaw = pYaw;
                    rPitch = pPitch;
                } else {
                    rotSig = mix(rotSig, rotIdle); // a short pause inside the burst is part of its shape
                }
                rotSig = mix(rotSig, d);
                rotTicks++;
                rotBurstExc = Math.max(rotBurstExc, Math.abs(yaw - rYaw) + Math.abs(pitch - rPitch));
                if (rotTicks > MAX_ACTION) {
                    inRot = false; // turning for seconds: someone looking around, not a burst
                    rotBusy = true;
                    shapeRun = 0;
                }
            }
            rotIdle = 0;
        } else {
            spinRun = 0;
            spinDelta = NO_DELTA;
            rotIdle++;
            if (rotBusy && rotIdle >= MIN_GAP) {
                rotBusy = false;
            }
            if (inRot && rotIdle >= MIN_GAP) {
                inRot = false;
                if (rotBurstExc >= MIN_TURN) {
                    shapeRun = shapeRun > 0 && rotSig == lastShape ? shapeRun + 1 : 1;
                    lastShape = rotSig;
                    maxShape = Math.max(maxShape, shapeRun);
                    if (shapeRun >= shapeN) {
                        if (fired == NONE) {
                            fired = SHAPE;
                            detail = rotTicks;
                        }
                        shapeRun = 0;
                    }
                }
            }
        }

        // ---- actions
        if (active) {
            if (!inAction && idle >= MIN_GAP) {
                inAction = true;
                onset = t;
                aYaw = pYaw;
                aPitch = pPitch;
                aX = pX;
                aY = pY;
                aZ = pZ;
                rotExc = 0.0;
                posExc = 0.0;
                unclean = false;
                own = false;
            }
            idle = 0;
            if (inAction) {
                own |= ownInput;
                rotExc = Math.max(rotExc, Math.abs(yaw - aYaw) + Math.abs(pitch - aPitch));
                posExc = Math.max(posExc, Math.hypot(x - aX, z - aZ));
                if (collision || sneak || pushed) {
                    unclean = true;
                }
                if (t - onset > MAX_ACTION) {
                    inAction = false; // someone playing: what came before is not a macro rhythm
                    clearActions();
                }
            }
        } else {
            idle++;
            if (pushed && inAction) {
                unclean = true;
            }
            if (inAction && idle == MIN_GAP) {
                inAction = false;
                int r = finish(yaw, pitch, x, y, z);
                if (fired == NONE) {
                    fired = r;
                }
            }
        }
        if (stimulusAt != NO_TICK && t - stimulusAt > REACT + MIN_GAP + MAX_ACTION) {
            stimulusAt = NO_TICK;
        }

        // ---- random gestures
        boolean walking = !pushed && dx * dx + dz * dz > 1.0e-12;
        boolean ended = aim.tick(yaw, pitch, quantum, uncertainty, aimJudged);
        if (aim.gridChanged) {
            rOn = 0; // what was counted on the old grid says nothing on the new one
            rOff = 0;
        }
        if (!aimJudged || (keys & ~KEY_JUMP) != 0 || walking || aim.handTurnRunning()) {
            clearRandom(); // a fight, someone walking, a hand at the mouse
        } else {
            if (ended) {
                gesture(aim.startTick);
                int r = randomTurn();
                if (fired == NONE) {
                    fired = r;
                }
            }
            if (hand && !rot) {
                gesture(aim.now());
            }
        }
        remember(yaw, pitch, x, y, z, sneak);
        return fired;
    }

    /** A turn of the view just ended (out of combat, nobody walking): the count of {@link #RANDOM}. */
    private int randomTurn() {
        if (aim.kind == IdleAim.HAND) {
            clearRandom();
            return NONE;
        }
        if (aim.kind != IdleAim.SNAP) {
            return NONE; // a sensor trembling: says nothing
        }
        snapRun++;
        maxSnapRun = Math.max(maxSnapRun, snapRun);
        if (aim.axis == IdleAim.AXIS_BOTH) {
            pureRun = 0; // a flick of the hand that moved both axes
            rOn = 0;
            rOff = 0;
            return NONE;
        }
        pureRun++;
        maxPureRun = Math.max(maxPureRun, pureRun);
        if (aim.grid == IdleAim.GRID_ON) {
            rOn++;
        } else if (aim.grid == IdleAim.GRID_OFF) {
            rOff++;
        }
        maxRandomOff = Math.max(maxRandomOff, rOff);
        if (rOff >= randomN && rOn * 4 <= rOff) {
            detail = rOff;
            randomPure = false;
            clearRandom();
            return RANDOM;
        }
        if (pureRun >= pureN && rOn * 20 <= pureRun) {
            // no grid to judge (just joined, nothing locked yet; a large yaw, where the float slack hides it): the
            // axis and the single tick alone, for far longer
            detail = pureRun;
            randomPure = true;
            clearRandom();
            return RANDOM;
        }
        return NONE;
    }

    /** The start of a gesture (a turn or a hand action alone), for the rhythm statistic. */
    private void gesture(long at) {
        if (lastGesture != NO_TICK) {
            long iv = at - lastGesture;
            rhythmRun = iv >= 4 && iv <= 7 ? rhythmRun + 1 : 0;
            maxRhythm = Math.max(maxRhythm, rhythmRun);
        }
        lastGesture = at;
    }

    private void clearRandom() {
        rOn = 0;
        rOff = 0;
        pureRun = 0;
        snapRun = 0;
        rhythmRun = 0;
        lastGesture = NO_TICK;
    }

    private int finish(float yaw, float pitch, double x, double y, double z) {
        if (!own) {
            return NONE; // only the hand: a weight on the mouse button digs at the server's pace, not a macro's
        }
        double rotNet = Math.max(Math.abs(yaw - aYaw), Math.abs(pitch - aPitch));
        double posNet = Math.hypot(x - aX, z - aZ);
        double vNet = Math.abs(y - aY);
        int kind;
        if (rotExc < MIN_ROT && posExc < MIN_POS) {
            kind = A_TRIVIAL;
        } else if (unclean) {
            kind = A_UNCLEAN;
        } else {
            boolean closed = rotNet < CLOSE_ROT && vNet < 1.0e-3
                    && posNet < (posExc >= MIN_POS ? CLOSE_POS : 1.0e-3);
            kind = closed ? A_CLOSED : A_OPEN;
            if (closed && rotExc < MIN_TURN && posExc < MIN_POS) {
                kind = A_TRIVIAL; // a sensor trembling on the desk: one count out and back
            }
        }
        // reaction: right after a hit, an action that doesn't come back (the knockback moves a macro too, so an
        // action the push made unclean counts only if the view didn't come back either)
        if (stimulusAt != NO_TICK && onset - stimulusAt >= 1 && onset - stimulusAt <= REACT) {
            stimulusAt = NO_TICK;
            if (kind == A_OPEN || (kind == A_UNCLEAN && rotNet >= MIN_TURN)) {
                presenceResets++;
                clearEvidence();
                return NONE;
            }
        }
        if (ringSize > 0) {
            long iv = onset - ringOnset[(ringHead + RING - 1) % RING];
            eqRun = iv == lastInterval ? eqRun + 1 : 1;
            lastInterval = iv;
            maxEqual = Math.max(maxEqual, eqRun);
        }
        ringOnset[ringHead] = onset;
        ringKind[ringHead] = (byte) kind;
        ringWeight[ringHead] = (byte) (rotExc >= MIN_TURN ? Math.max(1, Math.min(100, turnWeight)) : 1);
        ringHead = (ringHead + 1) % RING;
        ringSize = Math.min(RING, ringSize + 1);
        // period: the starts, to the tick
        if (eqRun >= periodN) {
            detail = lastInterval;
            clearActions();
            return PERIOD;
        }
        // closed cycles: the actions that went somewhere all came back, for long enough
        int seen = 0;
        for (int i = 1; i <= ringSize && seen < closedScore; i++) {
            int idx = (ringHead + RING - i) % RING;
            int k = ringKind[idx];
            if (k == A_CLOSED) {
                seen += ringWeight[idx];
            } else if (k == A_OPEN) {
                break;
            }
        }
        maxClosed = Math.max(maxClosed, seen);
        if (seen >= closedScore) {
            detail = seen;
            clearActions();
            return CLOSED;
        }
        return NONE;
    }

    private void clearActions() {
        ringSize = 0;
        eqRun = 0;
        lastInterval = -1L;
    }

    private void clearEvidence() {
        clearActions();
        shapeRun = 0;
    }

    private void resetAll() {
        clearEvidence();
        inAction = false;
        idle = MIN_GAP;
        inRot = false;
        rotBusy = false;
        rotIdle = MIN_GAP;
        spinRun = 0;
        spinDelta = NO_DELTA;
        stimulusAt = NO_TICK;
        aim.reset();
        clearRandom();
    }

    private void remember(float yaw, float pitch, double x, double y, double z, boolean sneak) {
        pYaw = yaw;
        pPitch = pitch;
        pX = x;
        pY = y;
        pZ = z;
        pSneak = sneak;
    }

    private static double wrap(double d) {
        double y = d % 360.0;
        if (y > 180.0) {
            y -= 360.0;
        } else if (y < -180.0) {
            y += 360.0;
        }
        return y;
    }

    private static long quantDelta(float dYaw, float dPitch) {
        long qy = Math.round(wrap(dYaw) * 1000.0);
        long qp = Math.round(dPitch * 1000.0);
        return (qy << 24) ^ (qp & 0xFFFFFFL);
    }

    private static long mix(long h, long v) {
        h ^= v;
        h *= 1099511628211L;
        return h;
    }
}
