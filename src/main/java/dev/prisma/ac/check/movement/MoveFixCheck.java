package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.ExactEngine;

/**
 * CHECK - MoveFix: silent rotations seen from the movement.
 *
 * <h3>What it catches</h3>
 * Modules that send the server a rotation different from the one the client moves with (silent killaura, scaffold,
 * autopot), and the movement corrections that hide them by changing the keys.
 *
 * <h3>Why a hand does not do it</h3>
 * In the vanilla client the movement of a tick uses the same yaw the packet of that tick carries ({@code moveRelative}
 * with the entity's yaw, then the position packet). The acceleration is the keys turned by that yaw. Freelook mods
 * only turn the camera: the packet's yaw and the movement's yaw stay the same.
 *
 * <h3>How</h3>
 * <ul>
 *   <li><b>A, the yaw of the movement.</b> The exact engine runs the winning candidate again without the keys (what the
 *       tick inherits) and reads the direction of the keys' acceleration: the yaw that explains it
 *       ({@link ExactEngine.YawSample}). Only clean ticks are read: one tick, keys pressed, no pushes, nothing special
 *       around, no wall. A tick is silent when that yaw is at least {@code minGap} degrees from the packet's and the
 *       error at least {@code minError} blocks. Out of the last {@code window} clean ticks, {@code minSilent} silent
 *       add 1 to the score.</li>
 *   <li><b>B, keys that follow the yaw.</b> A correction that declares the corrected keys moves like vanilla. Its key
 *       changes fall exactly in the tick in which the yaw crosses an edge between two key sectors, as seen from the
 *       direction it keeps in the world, one adjacent sector after another (W, W+A, A, S+A...). Where the edges lie
 *       depends on the correction: {@code edge} degrees from W, A, S and D (the nearest of the 8 key sets puts them at
 *       22.5) or {@code edge2} (rounding the turned keys one by one puts them at 30); each guess keeps its own chain.
 *       Each change pins the kept direction between the edge seen with the yaw before and after the tick ({@code slack}
 *       degrees of margin); the ticks between changes keep it inside the sector of the keys, plus {@code drift} per
 *       tick. A change that extends a chain in the same turning direction, with the yaw moving against the keys by at
 *       least {@code minTurn} and at most {@code maxTurn} degrees, adds 1 to the proof; a change further in the same
 *       turn that misses the kept direction, or keys that change only after it left their sector, take off
 *       {@code miss}; the yaw turning back starts a new chain without either. The proof fades by {@code fade} per
 *       tick with keys, and at {@code proof} B flags on its own. A hand changes keys with its own timing, and its
 *       direction in the world follows the keys (ADAD: 180 degrees) or the view. Fleeing with W then S skips the
 *       sectors in between.</li>
 * </ul>
 * For A, each point of score above {@code maxBuffer} flags; clean ticks take off {@code decay}.
 *
 * <h3>Limits</h3>
 * A "strict" correction moves with the sent yaw and the user's keys: it is vanilla physics and is not caught. The
 * same holds for a correction whose keys never change because its targets stay inside the sector of the user's keys.
 * A and B need the declared keys (1.21.2+): with the keys guessed by the engine (1.21.1, key search on) honest
 * movement reads as silent too, so those clients are not read. Bedrock, vehicles, gliding, spectators, riptide and
 * views turned by the server are not judged. Alerts and punishments are off by default.
 */
public final class MoveFixCheck extends Check implements ExactEngine.YawListener {

    // ---- A: ring of the last clean ticks (true = silent) ----
    private final boolean[] silent = new boolean[64];
    private int silentNext;
    private int silentCount;

    // ---- B: the key changes, one chain per guess on where the correction puts the edges ----
    private boolean havePrev;
    private float prevYaw;
    private double prevPhi;
    /** nearest of the 8 key sets (edges 22.5 degrees from W, A, S, D) and rounded components (30 degrees) */
    private final Track[] tracks = {new Track("edge", 22.5), new Track("edge2", 30.0)};

    /** One guess on the edges: the chain of changes that fit it and its proof. */
    private static final class Track {
        final String key;
        final double fallback;
        /** the edge's distance from W, A, S or D; the edge from a diagonal is 45 - e away from it */
        double e;
        /** the direction kept in the world, as an interval (degrees, unwrapped near its centre) */
        double lo;
        double hi;
        /** the changes in the chain and their turning direction */
        int chain;
        int sign;
        /** changes that fit a chain, less the changes that break one; it fades with the ticks */
        double proof;
        int hits;
        int misses;

        Track(String key, double fallback) {
            this.key = key;
            this.fallback = fallback;
        }
    }

    /**
     * Bench only: {0 = A clean tick, gap in degrees (NaN: no turn explains it), error, acceleration},
     * {1 = B chain closed, its length, why: 1 no keys, 2 not adjacent or not against the yaw, 3 the keys left the
     * direction, 4 a change that does not fit, 5 not judged, 6 the yaw turned back, guess}, {2 = B link, chain length,
     * turn of the yaw, width of the chain's interval, proof, guess}, {3 = B change that breaks a chain, proof, guess}
     * and {4 = B flag, proof, guess}. The guess is 0 (edge) or 1 (edge2).
     */
    public static volatile java.util.function.Consumer<double[]> testEvents;

    public MoveFixCheck(PlayerData data) {
        super(data, "Aim", "movefix");
        data.getExactEngine().setYawListener(this);
    }

    @Override
    public void onMove(ExactEngine.YawSample s) {
        if (!isEnabled() || data.isBedrockClient() || data.viewTurnedByServer() || data.isInVehicle()
                || data.isGliding() || data.isSpectator() || data.getContext().riptiding
                || data.inRiptideWindow()) { // the whole Riptide window, as the other movement checks
            havePrev = false;
            closeAll(5);
            return;
        }
        if (!s.keysKnown) {
            havePrev = false;
            closeAll(5);
            return;
        }
        if (s.judged) {
            yawOfMovement(s);
        }
        keysFollowYaw(s);
    }

    // ---------------------------------------------------------------- A

    private void yawOfMovement(ExactEngine.YawSample s) {
        if (!s.clean) {
            return;
        }
        java.util.function.Consumer<double[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new double[]{0, s.gap, s.error, s.accel});
        }
        if (Double.isNaN(s.gap)) {
            // an error no turn of the keys explains: the physics checks judge it
            return;
        }
        boolean off = Math.abs(s.gap) >= setting("minGap", 2.0) && s.error >= setting("minError", 3.0e-4);
        int n = Math.max(2, Math.min(silent.length, (int) setting("window", 10.0)));
        silent[silentNext % n] = off;
        silentNext = (silentNext + 1) % n;
        silentCount = Math.min(n, silentCount + 1);
        if (!off) {
            decreaseBuffer(setting("decay", 0.02));
            return;
        }
        int count = 0;
        for (int i = 0; i < silentCount; i++) {
            count += silent[i] ? 1 : 0;
        }
        if (count >= (int) setting("minSilent", 3.0)) {
            java.util.Arrays.fill(silent, false);
            silentCount = 0;
            silentNext = 0;
            increaseBuffer(1.0, setting("maxBuffer", 1.0), Lang.t("si muove con uno yaw diverso da quello inviato: ",
                    "moves with a yaw different from the one sent: ") + round(s.gap) + Lang.t(" gradi (", " degrees (")
                    + count + "/" + n + ")");
        }
    }

    // ---------------------------------------------------------------- B

    private void keysFollowYaw(ExactEngine.YawSample s) {
        boolean keys = s.forward != 0.0F || s.strafe != 0.0F;
        if (!keys) {
            havePrev = false;
            closeAll(1);
            return;
        }
        // the direction of the keys from the yaw: W 0, W+A -45, A -90, S 180, D 90 (moveRelative, yaw clockwise)
        double phi = Math.toDegrees(Math.atan2(-Math.signum(s.strafe), Math.signum(s.forward)));
        float yaw = s.yaw;
        if (!havePrev) {
            havePrev = true;
            prevYaw = yaw;
            prevPhi = phi;
            closeAll(5);
            return;
        }
        double turnKeys = wrap(phi - prevPhi);
        double turnYaw = wrap(yaw - prevYaw);
        float lastYaw = prevYaw;
        double lastPhi = prevPhi;
        prevYaw = yaw;
        prevPhi = phi;
        double fade = setting("fade", 0.002);
        for (int i = 0; i < tracks.length; i++) {
            Track t = tracks[i];
            t.e = setting(t.key, t.fallback);
            if (t.e <= 0.0 || t.e >= 45.0) {
                close(t, i, 5);
                continue;
            }
            t.proof = Math.max(0.0, t.proof - fade);
            step(t, i, phi, yaw, turnKeys, turnYaw, lastYaw, lastPhi);
        }
    }

    private void step(Track t, int index, double phi, float yaw, double turnKeys, double turnYaw, float lastYaw,
                      double lastPhi) {
        double slack = setting("slack", 0.25);
        java.util.function.Consumer<double[]> sink = testEvents;
        if (Math.abs(turnKeys) < 1.0e-6) {
            // no change: the kept direction stays in the sector of these keys (plus the drift of the view)
            if (t.chain > 0) {
                double drift = setting("drift", 0.1);
                t.lo -= drift;
                t.hi += drift;
                double half = cardinal(phi) ? t.e : 45.0 - t.e;
                if (!narrow(t, yaw + phi - half - slack, yaw + phi + half + slack)) {
                    // the kept direction left the sector before the keys changed: keys late, a hand
                    miss(t, index);
                    close(t, index, 3);
                }
            }
            return;
        }
        int sign = turnKeys > 0 ? 1 : -1;
        boolean adjacent = Math.abs(Math.abs(turnKeys) - 45.0) < 1.0e-3;
        // the yaw must move against the keys: a larger yaw needs keys further to the left to keep the direction
        boolean against = Math.abs(turnYaw) >= setting("minTurn", 0.5) && (turnYaw > 0) == (sign < 0);
        if (!adjacent || !against) {
            close(t, index, 2);
            return;
        }
        // the edge between the two sectors, seen with the yaw before and after the tick
        double edge = lastPhi + sign * (cardinal(lastPhi) ? t.e : 45.0 - t.e);
        double a = lastYaw + edge;
        double b = lastYaw + turnYaw + edge;
        double lo = Math.min(a, b) - slack;
        double hi = Math.max(a, b) + slack;
        if (t.chain > 0 && sign == t.sign && narrow(t, lo, hi)) {
            t.chain++;
            // a wide turn pins little: the change could fall in it by chance
            if (Math.abs(turnYaw) <= setting("maxTurn", 15.0)) {
                t.proof += 1.0;
                t.hits++;
            }
        } else {
            if (t.chain > 0 && sign != t.sign) {
                // the yaw turns back (the target went the other way): a new chain, nothing learnt
                close(t, index, 6);
            } else {
                if (t.chain > 0) {
                    // a change further in the same turn that misses the direction the chain kept: a hand
                    miss(t, index);
                }
                close(t, index, 4);
            }
            t.chain = 1;
            t.sign = sign;
            t.lo = lo;
            t.hi = hi;
        }
        if (sink != null) {
            sink.accept(new double[]{2, t.chain, turnYaw, t.hi - t.lo, t.proof, index});
        }
        if (t.proof >= setting("proof", 5.0)) {
            if (sink != null) {
                sink.accept(new double[]{4, t.proof, index});
            }
            String info = Lang.t("i tasti seguono lo yaw: ", "the keys follow the yaw: ") + t.hits
                    + Lang.t(" cambi di settore nel tick del confine, ", " sector changes in the tick of the edge, ")
                    + t.misses + Lang.t(" fuori (confini a ", " off (edges at ") + round(t.e)
                    + Lang.t(" gradi)", " degrees)");
            t.proof = 0.0;
            t.hits = 0;
            t.misses = 0;
            fail(info);
        }
    }

    /** A change that misses the direction a chain kept, or keys that changed late: takes off {@code miss}. */
    private void miss(Track t, int index) {
        t.proof = Math.max(0.0, t.proof - setting("miss", 1.0));
        t.misses++;
        java.util.function.Consumer<double[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new double[]{3, t.proof, index});
        }
    }

    private static boolean cardinal(double phi) {
        return Math.abs(Math.IEEEremainder(phi, 90.0)) < 1.0e-3;
    }

    /** Intersects the chain's interval with [lo, hi] (moved by whole turns next to it); false when empty. */
    private static boolean narrow(Track t, double lo, double hi) {
        double centre = (t.lo + t.hi) / 2.0;
        double shift = Math.rint((centre - (lo + hi) / 2.0) / 360.0) * 360.0;
        double l = Math.max(t.lo, lo + shift);
        double h = Math.min(t.hi, hi + shift);
        if (l > h) {
            return false;
        }
        t.lo = l;
        t.hi = h;
        return true;
    }

    private void closeAll(int why) {
        for (int i = 0; i < tracks.length; i++) {
            close(tracks[i], i, why);
        }
    }

    private static void close(Track t, int index, int why) {
        if (t.chain > 0) {
            java.util.function.Consumer<double[]> sink = testEvents;
            if (sink != null) {
                sink.accept(new double[]{1, t.chain, why, index});
            }
        }
        t.chain = 0;
    }

    private static double wrap(double degrees) {
        double d = degrees % 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        } else if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
