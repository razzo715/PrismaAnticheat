package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - huge turns in one tick, in combat (0.12.1).
 *
 * LiquidBounce's Aimbot module turns the REAL view onto the target. When the target runs past the player, jumps
 * over the head or the module picks another point, the whole turn fits in one client tick: 100-150 degrees, and
 * the crosshair is back in the hitbox. A hand turns that far too, but as a sweep: it speeds up and slows down over
 * several ticks, and when it crosses the target it does not stop on it.
 *
 * <h3>The two events</h3>
 * A "big" turn is the yaw turn of one client tick of at least {@code bigYaw} degrees (see the sensitivity below).
 * <ul>
 *   <li><b>A - there and back:</b> two ticks in a row, both big, in opposite directions. The module does it when
 *       the target is right above or below the eyes (its bearing flips from one tick to the next). It needs no
 *       hitbox.</li>
 *   <li><b>B - onto the target:</b> a big turn that starts at least {@code offMin} degrees outside the yaw span of
 *       the target's box (the "early" and "late" candidates of {@link ClientEntityView#displayCenter} taken
 *       together, as in {@code stillsnap}), ends inside it, and the yaw is still inside at the end of the tick
 *       after. The last condition is what a hand does not do: a spin that crosses the target is inside for one
 *       tick and then goes on.</li>
 * </ul>
 * A return that ends on the target counts once, as A.
 * Each tick with an event raises a score by 1, the score goes down by 1 every {@code decayTicks} judged ticks
 * (1200 = one minute of combat), and only a score above {@code buffer} flags: two events in about a minute.
 * On the recordings (bancoTraccia, 18/11): the Aimbot makes 11 A and 2 B in six minutes, 15 legit recordings
 * (34 minutes of combat) make none. Without "still inside the tick after" one legit spin counted as B; at 60
 * degrees instead of 90 the hand already has one A.
 *
 * <h3>The sensitivity</h3>
 * The same hand movement turns the view four times as far at 200% as at 100%, so a fixed number of degrees means
 * nothing alone. With the sensitivity locked ({@link SensitivityResolver}) a turn is big only if it is also at
 * least {@code bigCounts} mouse steps (600 steps are 90 degrees at 100%, 180 at about 143%). The yaw of a tick is
 * the sum of its packets, not wrapped: a turn above 180 degrees has no short way and is never big, so above about
 * 143% the check sees nothing.
 *
 * <h3>Guards</h3>
 * As {@code stillsnap}: a client that stalls for a frame runs several ticks back to back and reads the mouse only
 * between one group and the next, so a sweep looks like one large turn. The check judges only while the last
 * {@code steadyTicks} ticks arrived one by one ({@code minGapMs} to {@code maxGapMs} apart). Only clients with a
 * tick clock, within {@code combatWindow} ms of a hit, no vehicle, glide, riptide, cinematic camera or view turned
 * by the server (teleport, respawn); Bedrock excluded.
 *
 * <h3>Limits</h3>
 * Only turns that fit in ONE tick: a slower Linear speed or another smoothing spreads them out (this check does not
 * see those). High sensitivity (above), a mouse with a very high DPI (the steps are not known, only the degrees), a
 * connection with heavy jitter (almost nothing is judged). A wants the module to flip: with a target that stays
 * level only B is left. Alerts on, {@code punishable: 0} and {@code mitigate: 0} until the live test.
 */
public final class HugeTurnCheck extends Check {

    /** A turn above half a circle has no short way: its direction says nothing. */
    private static final double HALF_TURN = 180.0;

    private final ClientEntityView view;

    // ---- eyes at tick start ----
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;

    // ---- this tick and the one before ----
    private double yawThisTick;
    private double yawBefore;
    private boolean beforeJudged;

    // ---- B waiting for the tick after ----
    private boolean landed;
    private double landedTurn;
    private double landedOff;

    // ---- arrival of the ticks ----
    private long lastTickMs;
    private int steady;

    // ---- score ----
    private double score;
    private int runBack;
    private int runOnto;
    private int runTicks;

    /** Bench only: debug lines. Stays null in production. */
    public static volatile java.util.function.Consumer<String> testTrace;
    /** Bench only: called once per judged tick. Stays null in production. */
    public static volatile Runnable testJudged;

    public HugeTurnCheck(PlayerData data, ClientEntityView view) {
        super(data, "Aim", "hugeturn");
        this.view = view;
    }

    @Override
    public void onRotation(RotationUpdate update) {
        // not wrapped: 170 and then 190 degrees the same way must not look like a reversal
        yawThisTick += (double) update.getTo().getX() - (double) update.getFrom().getX();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case MOVE:
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY() + eyeHeight();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                    if (signal.getValue() == 0 && signal.getType() == PacketSignal.Type.PACKET_TICK) {
                        // 1.9 - 1.21.1: a window that may hold ticks standing still: the history starts again
                        forget();
                        steady = 0;
                    }
                } finally {
                    moveSeen = false;
                    yawThisTick = 0.0;
                }
                break;
            default:
                break;
        }
    }

    private double eyeHeight() {
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        return (data.getContext().packetSneaking ? 1.27 : 1.62) * scale;
    }

    private void forget() {
        beforeJudged = false;
        landed = false;
    }

    private void endTick() {
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY() + eyeHeight();
            eyeZ = data.getLastZ();
        }
        long now = Clock.millis();
        long gap = now - lastTickMs;
        lastTickMs = now;
        steady = gap >= (long) setting("minGapMs", 20.0) && gap <= (long) setting("maxGapMs", 85.0) ? steady + 1 : 0;
        if (!judgeable() || steady < (int) setting("steadyTicks", 20.0)) {
            forget();
            return;
        }
        judge(yawThisTick);
    }

    private void judge(double turn) {
        runTicks++;
        Runnable judged = testJudged;
        if (judged != null) {
            judged.run();
        }
        score = Math.max(0.0, score - 1.0 / Math.max(1.0, setting("decayTicks", 1200.0)));
        if (score == 0.0) {
            runBack = 0;
            runOnto = 0;
            runTicks = 0;
        }
        SensitivityResolver sens = data.getSensitivity();
        double big = threshold(setting("bigYaw", 90.0), setting("bigCounts", 600.0),
                sens.isLocked() ? sens.getQuantum() : -1.0);
        double before = yawBefore;
        boolean hadBefore = beforeJudged;
        boolean wasLanded = landed;
        yawBefore = turn;
        beforeJudged = true;
        landed = false;

        // {how far outside the span at the tick start, the same at the tick end, reach}; null: no box to judge
        double[] span = span(turn);
        String last = null;
        // B: the turn of the tick before ended in the box, and the view is still there
        if (wasLanded && span != null && span[1] == 0.0) {
            runOnto++;
            last = Math.round(Math.abs(landedTurn)) + dev.prisma.ac.gui.Lang.t(" gradi in un tick da ", " degrees in one tick from ")
                    + Math.round(Math.abs(landedOff)) + dev.prisma.ac.gui.Lang.t(" gradi fuori fin dentro la hitbox, e ci resta",
                    " degrees outside into the hitbox, and it stays there");
        }
        // A: there and back
        boolean back = hadBefore && thereAndBack(before, turn, big);
        if (back) {
            runBack++;
            last = dev.prisma.ac.gui.Lang.t("girata e ritorno, ", "there and back, ") + Math.round(before)
                    + dev.prisma.ac.gui.Lang.t(" e poi ", " and then ") + Math.round(turn)
                    + dev.prisma.ac.gui.Lang.t(" gradi in due tick di fila", " degrees in two ticks in a row");
        }
        // a return that ends on the target is already counted as A: one gesture, one event
        if (!back && span != null && span[2] <= setting("maxDistance", 6.0)
                && ontoTarget(span[0], span[1], turn, big, setting("offMin", 45.0))) {
            landed = true;
            landedTurn = turn;
            landedOff = span[0];
        }
        if (last == null) {
            return;
        }
        score += 1.0;
        trace("&7hugeturn " + last + dev.prisma.ac.gui.Lang.t(" punteggio ", " score ") + MathUtil.round(score, 2));
        if (score > setting("buffer", 1.0)) {
            String info = dev.prisma.ac.gui.Lang.t("giri enormi in un tick in combattimento: ",
                    "huge one-tick turns in combat: ") + runBack
                    + dev.prisma.ac.gui.Lang.t(" girate e ritorno, ", " there and back, ") + runOnto
                    + dev.prisma.ac.gui.Lang.t(" scatti sul bersaglio in ", " snaps onto the target in ") + runTicks
                    + dev.prisma.ac.gui.Lang.t(" tick (ultimo: ", " ticks (last: ") + last + ")";
            score = 0.0;
            runBack = 0;
            runOnto = 0;
            runTicks = 0;
            fail(info);
        }
    }

    /**
     * The yaw of this tick against the box of the last entity hit.
     *
     * @return how far the yaw is outside the span of the box at the tick start and at the tick end (signed turn to
     *         its nearer edge, 0 inside) and the distance from the eyes to the box; null when there is nothing to
     *         judge
     */
    private double[] span(double turn) {
        if (!view.isAcking()) {
            return null;
        }
        int id = data.getLastAttackedEntityId();
        double[] shown = view.displayCenter(id);
        if (shown == null || shown[3] > setting("maxSpread", 1.0)) {
            return null;
        }
        // a mob without a known size is not judged (an invented box moves the span)
        double[] dims = view.boxDims(id);
        if (dims == null) {
            return null;
        }
        // the box that holds both candidates
        double half = dims[0] / 2.0;
        double minX = Math.min(shown[0], shown[4]) - half;
        double maxX = Math.max(shown[0], shown[4]) + half;
        double minY = Math.min(shown[1], shown[5]);
        double maxY = Math.max(shown[1], shown[5]) + dims[1];
        double minZ = Math.min(shown[2], shown[6]) - half;
        double maxZ = Math.max(shown[2], shown[6]) + half;
        double nx = clamp(eyeX, minX, maxX);
        double ny = clamp(eyeY, minY, maxY);
        double nz = clamp(eyeZ, minZ, maxZ);
        double flat = Math.hypot(nx - eyeX, nz - eyeZ);
        // eyes above or inside the box: it has no yaw span
        if (flat < setting("minDistance", 0.5)) {
            return null;
        }
        // the yaw span of the box around the bearing of its centre: the eyes are outside the box, so the four
        // corners stay within half a turn of it
        double centre = bearing((minX + maxX) / 2.0 - eyeX, (minZ + maxZ) / 2.0 - eyeZ);
        double low = Double.MAX_VALUE;
        double high = -Double.MAX_VALUE;
        for (int c = 0; c < 4; c++) {
            double off = wrap(bearing(((c & 1) == 0 ? minX : maxX) - eyeX, ((c & 2) == 0 ? minZ : maxZ) - eyeZ)
                    - centre);
            low = Math.min(low, off);
            high = Math.max(high, off);
        }
        double yawEnd = data.getRotation().getX();
        double yawStart = yawEnd - turn;
        return new double[]{outside(wrap(centre - yawStart), low, high), outside(wrap(centre - yawEnd), low, high),
                Math.sqrt(flat * flat + (ny - eyeY) * (ny - eyeY))};
    }

    /**
     * The smallest yaw turn of one tick that counts as big.
     *
     * @param bigYaw    degrees
     * @param bigCounts mouse steps (0 = degrees only)
     * @param quantum   degrees per mouse step of the locked sensitivity, or a value not above 0 when it is not known
     */
    public static double threshold(double bigYaw, double bigCounts, double quantum) {
        return quantum > 0.0 && bigCounts > 0.0 ? Math.max(bigYaw, bigCounts * quantum) : bigYaw;
    }

    /**
     * Event A: two ticks in a row, both big, in opposite directions.
     *
     * @param before yaw turn of the tick before (not wrapped)
     * @param turn   yaw turn of this tick (not wrapped)
     * @param big    {@link #threshold}
     */
    public static boolean thereAndBack(double before, double turn, double big) {
        return isBig(before, big) && isBig(turn, big) && before * turn < 0.0;
    }

    /**
     * Event B, first half: a big turn from outside the box into it. It counts only if the yaw is still inside at
     * the end of the tick after.
     *
     * @param startOff how far the yaw at the tick start is outside the span of the box (0 inside)
     * @param endOff   the same at the tick end
     * @param turn     yaw turn of the tick (not wrapped)
     * @param big      {@link #threshold}
     * @param offMin   smallest distance from the box at the tick start
     */
    public static boolean ontoTarget(double startOff, double endOff, double turn, double big, double offMin) {
        return isBig(turn, big) && Math.abs(startOff) >= offMin && endOff == 0.0;
    }

    private static boolean isBig(double turn, double big) {
        double size = Math.abs(turn);
        return size >= big && size <= HALF_TURN;
    }

    /**
     * How far the yaw is outside the span: 0 inside, otherwise the signed turn to its nearer edge.
     *
     * @param toCentre signed turn from the yaw to the bearing of the centre
     * @param low      lowest corner bearing, relative to the centre
     * @param high     highest corner bearing, relative to the centre
     */
    private static double outside(double toCentre, double low, double high) {
        if (toCentre + low > 0.0) {
            return toCentre + low;
        }
        if (toCentre + high < 0.0) {
            return toCentre + high;
        }
        return 0.0;
    }

    private boolean judgeable() {
        // 1.9 - 1.21.1: their movement packet closes the tick; only windows that are surely one tick, with the
        // replica back in step
        boolean clock = data.supportsTickEnd() && data.isModernClient()
                || data.isPacketTickClient() && data.hasTickClock() && data.isTickViewSettled();
        if (!isEnabled() || !clock || data.isBedrockClient()) {
            return false;
        }
        if (data.viewTurnedByServer() || data.isInVehicle() || data.isGliding() || data.isSpectator()
                || data.getCinematic().isCinematic() || data.getContext().riptiding) {
            return false;
        }
        return data.isInCombat((long) setting("combatWindow", 3000.0));
    }

    private void trace(String message) {
        data.debug(message);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept(message);
        }
    }

    private static double wrap(double degrees) {
        double w = degrees % 360.0;
        if (w >= 180.0) {
            w -= 360.0;
        } else if (w < -180.0) {
            w += 360.0;
        }
        return w;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }
}
