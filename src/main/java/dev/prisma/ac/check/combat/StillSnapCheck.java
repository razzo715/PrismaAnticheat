package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - snap from a still view into the hitbox (0.12.1).
 *
 * LiquidBounce's Aimbot module (not the killaura) turns the REAL view: with "Requires: Click" it does nothing until
 * the player clicks, then it turns the view onto the point of the hitbox closest to the eyes, and with a Linear
 * turn speed above the offset the whole turn fits in one client tick. The player leaves the mouse alone and lets
 * the click aim. None of the other checks looks for this shape: {@code snap} wants the view frozen after the jump
 * (here it keeps following), {@code hitflick}, {@code silentaura} and {@code lockpoint} look for a silent aura
 * (a jump and its return, a lock held tick after tick), {@code reaction} and {@code assist} need a pull that is
 * always on.
 *
 * <h3>The event</h3>
 * One client tick in which all of these hold, against the box of the target as the client drew it (the "early"
 * and "late" candidates of {@link ClientEntityView#displayCenter} taken together, so the doubt about the
 * interpolation only widens the box):
 * <ul>
 *   <li>at the tick start the yaw is at least {@code minAngle} degrees outside the yaw span of the box;</li>
 *   <li>at the tick end it is inside the span;</li>
 *   <li>the turn of the tick covers at least {@code closeRatio} of the offset to the closest point of the box;</li>
 *   <li>the tick before, the view turned at most {@code stillRatio} of this turn (it was still).</li>
 * </ul>
 * A hand cannot do it at will: the fastest flick lasts about 100 ms, so it spreads over two or three ticks and
 * part of it falls in the tick before. It can still happen by chance (a short flick that starts exactly at a tick
 * boundary), so one event means nothing: each one raises a score by 1, the score goes down by 1 every
 * {@code decayTicks} judged ticks, and only a score above {@code buffer} flags. On the recordings the Aimbot makes
 * 6-7 events every 1000 judged ticks, the hand none.
 *
 * <h3>The target</h3>
 * In combat (a hit in the last {@code combatWindow} ms) it is the last entity hit, up to {@code maxDistance}
 * blocks. Without a hit the Aimbot already turns the view, so the check starts earlier: the target is then the
 * player closest to the crosshair at the tick end, among those within {@code engageDistance} blocks
 * ({@link ClientEntityView#nearestToCrosshair}; 0 = only in combat, as before). Next to other players a hand makes
 * the same shape more often (a look that jumps from one friend to the next, a builder who turns to the next
 * block), so without a hit a tick counts only with a click in it or in the one before and with the crosshair on
 * the box at the tick end, pitch included. Bench {@code bancoAura vicino}: 120 sessions of 5 minutes per scene,
 * the hand 0 flags at 6 and at 8 blocks (0.2 events every 1000 ticks while building, next to none elsewhere),
 * the Aimbot that never lands a hit 22 events every 1000 ticks and flagged in every session; without the two
 * conditions the hand was flagged in 5 sessions of 280 at 8 blocks.
 *
 * <h3>Guards</h3>
 * A client that renders fewer than 20 frames per second, or that stalls for a frame, runs several ticks back to
 * back and reads the mouse only between one group and the next: a normal flick then looks like still ticks and one
 * large turn. Those ticks reach the server in a burst, so the check judges only while the last {@code steadyTicks}
 * ticks arrived one by one ({@code minGapMs} to {@code maxGapMs} apart). The price: on a connection with heavy
 * jitter almost nothing is judged. Like {@code lockpoint}: only clients with a tick clock, with transactions
 * active, in combat or near a player, no vehicle, glide, riptide, cinematic camera or view turned by the server;
 * Bedrock excluded.
 *
 * <h3>Limits</h3>
 * Only turns of at least {@code minAngle} degrees that fit in ONE tick: a Linear speed below the offset, or the
 * Interpolation and AI smoothings, spread the turn over more ticks and are not seen here. A cheater who keeps
 * moving the mouse before each click breaks the "still" condition. Alerts on since the live test of 17/11,
 * {@code punishable: 0}: a staff member decides.
 */
public final class StillSnapCheck extends Check {

    private final ClientEntityView view;

    // ---- eyes at tick start ----
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;

    // ---- this tick and the one before ----
    private float yawThisTick;
    private boolean clickThisTick;
    private float yawBefore;
    private boolean clickBefore;
    private boolean beforeJudgeable;

    // ---- arrival of the ticks ----
    private long lastTickMs;
    private int steady;

    // ---- score ----
    private double score;
    private int runEvents;
    private int runClicks;
    private int runTicks;

    /** Without a hit: largest angle between the crosshair and the box at the tick end, in degrees. */
    private static final double NO_HIT_ANGLE = 1.0;

    /** Bench only: debug lines. Stays null in production. */
    public static volatile java.util.function.Consumer<String> testTrace;
    /** Bench only: called once per judged tick. Stays null in production. */
    public static volatile Runnable testJudged;

    public StillSnapCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "stillsnap");
        this.view = view;
    }

    @Override
    public void onRotation(RotationUpdate update) {
        yawThisTick += update.getDeltaYaw();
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
            case ATTACK:
            case SWING:
                clickThisTick = true;
                break;
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                    if (signal.getValue() == 0 && signal.getType() == PacketSignal.Type.PACKET_TICK) {
                        // 1.9 - 1.21.1: a window that may hold ticks standing still: the history starts again
                        beforeJudgeable = false;
                        steady = 0;
                    }
                } finally {
                    moveSeen = false;
                    yawThisTick = 0f;
                    clickThisTick = false;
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

        float turn = yawThisTick;
        float before = yawBefore;
        boolean clicked = clickThisTick || clickBefore;
        boolean hadBefore = beforeJudgeable;
        yawBefore = turn;
        clickBefore = clickThisTick;
        beforeJudgeable = judgeable();
        if (!beforeJudgeable || !hadBefore || steady < (int) setting("steadyTicks", 20.0)) {
            return;
        }
        judge(turn, before, clicked);
    }

    private void judge(float turn, float before, boolean clicked) {
        if (!view.isAcking()) {
            return;
        }
        // after a hit the target is the entity hit, as before; without one it is the player closest to
        // the crosshair at the tick end, among those within engageDistance blocks
        boolean combat = data.isInCombat((long) setting("combatWindow", 3000.0));
        boolean counts = true;
        int id;
        if (combat) {
            id = data.getLastAttackedEntityId();
        } else {
            double engage = setting("engageDistance", 6.0);
            if (engage <= 0.0) {
                return;
            }
            double[] near = view.nearestToCrosshair(eyeX, eyeY, eyeZ, data.getRotation().getX(),
                    data.getRotation().getY(), engage);
            if (near == null) {
                return;
            }
            id = (int) near[0];
            // without a hit a look that jumps from one player to the next has the same shape by chance: the tick
            // counts only with a click in it or in the one before (the Aimbot turns on the click) and with the
            // crosshair on the box at the tick end, pitch included
            counts = clicked && near[1] <= NO_HIT_ANGLE;
        }
        double[] shown = view.displayCenter(id);
        if (shown == null || shown[3] > setting("maxSpread", 1.0)) {
            return;
        }
        // a mob without a known size is not judged (an invented box moves the span)
        double[] dims = view.boxDims(id);
        if (dims == null) {
            return;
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
        double reach = Math.sqrt(flat * flat + (ny - eyeY) * (ny - eyeY));
        // eyes above or inside the box: it has no yaw span
        // (without a hit the search above already stopped at engageDistance)
        if (flat < setting("minDistance", 0.5) || combat && reach > setting("maxDistance", 6.0)) {
            return;
        }
        runTicks++;
        Runnable judged = testJudged;
        if (judged != null) {
            judged.run();
        }
        score = Math.max(0.0, score - 1.0 / Math.max(1.0, setting("decayTicks", 300.0)));
        if (score == 0.0) {
            runEvents = 0;
            runClicks = 0;
            runTicks = 0;
        }

        // the yaw span of the box around the bearing of its centre: the eyes are outside the box, so the four
        // corners stay within half a turn of it
        double centre = bearing((minX + maxX) / 2.0 - eyeX, (minZ + maxZ) / 2.0 - eyeZ);
        double low = Double.MAX_VALUE;
        double high = -Double.MAX_VALUE;
        for (int c = 0; c < 4; c++) {
            double off = MathUtil.wrapDegrees((float) (bearing(((c & 1) == 0 ? minX : maxX) - eyeX,
                    ((c & 2) == 0 ? minZ : maxZ) - eyeZ) - centre));
            low = Math.min(low, off);
            high = Math.max(high, off);
        }
        float yawEnd = data.getRotation().getX();
        float yawStart = yawEnd - turn;
        double startOff = outside(MathUtil.wrapDegrees((float) (centre - yawStart)), low, high);
        double endOff = outside(MathUtil.wrapDegrees((float) (centre - yawEnd)), low, high);
        double toPoint = MathUtil.wrapDegrees((float) (bearing(nx - eyeX, nz - eyeZ) - yawStart));
        if (!counts || !snap(startOff, endOff, turn, before, toPoint, setting("minAngle", 4.0),
                setting("stillRatio", 0.1), setting("closeRatio", 0.7))) {
            return;
        }
        score += 1.0;
        runEvents++;
        if (clicked) {
            runClicks++;
        }
        trace(dev.prisma.ac.gui.Lang.t("&7stillsnap scatto ", "&7stillsnap snap ") + MathUtil.round(turn, 1)
                + dev.prisma.ac.gui.Lang.t(" da fuori ", " from outside ") + MathUtil.round(startOff, 1)
                + dev.prisma.ac.gui.Lang.t(" tick prima ", " tick before ") + MathUtil.round(before, 2)
                + dev.prisma.ac.gui.Lang.t(" punteggio ", " score ") + MathUtil.round(score, 2));
        if (score > setting("buffer", 4.0)) {
            String info = dev.prisma.ac.gui.Lang.t("vista ferma, poi un solo tick fin dentro la hitbox: ",
                    "still view, then one tick all the way into the hitbox: ") + runEvents
                    + dev.prisma.ac.gui.Lang.t(" volte in ", " times in ") + runTicks
                    + dev.prisma.ac.gui.Lang.t(" tick (ultimo ", " ticks (last ") + Math.round(Math.abs(turn))
                    + dev.prisma.ac.gui.Lang.t(" gradi, ", " degrees, ") + runClicks
                    + dev.prisma.ac.gui.Lang.t(" con un clic nel tick o in quello prima)", " with a click in the tick or the one before)");
            score = 0.0;
            runEvents = 0;
            runClicks = 0;
            runTicks = 0;
            fail(info);
        }
    }

    /**
     * The shape of one tick: from a still view, outside the box, all the way into it.
     *
     * @param startOff   how far the yaw at the tick start is outside the span of the box (signed turn to its nearer
     *                   edge, 0 inside)
     * @param endOff     the same at the tick end
     * @param turn       yaw turn of the tick
     * @param before     yaw turn of the tick before
     * @param toPoint    signed turn from the yaw at the tick start to the point of the box closest to the eyes
     * @param minAngle   smallest distance from the box that counts
     * @param stillRatio largest turn of the tick before, as a share of this tick's
     * @param closeRatio smallest share of the way to the closest point covered by the tick
     * @return true when the tick counts
     */
    public static boolean snap(double startOff, double endOff, double turn, double before, double toPoint,
                               double minAngle, double stillRatio, double closeRatio) {
        if (Math.abs(startOff) < minAngle || turn * startOff <= 0.0 || endOff != 0.0) {
            return false;
        }
        return Math.abs(before) <= stillRatio * Math.abs(turn) && Math.abs(turn) >= closeRatio * Math.abs(toPoint);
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
        return data.isInCombat((long) setting("combatWindow", 3000.0)) || setting("engageDistance", 6.0) > 0.0;
    }

    private void trace(String message) {
        data.debug(message);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept(message);
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }
}
