package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - LiquidBounce aim lock (0.12).
 *
 * From the LiquidBounce 0.40 sources (RotationManager, PointTracker,
 * AngleSmooth). The killaura does not move the view: it sends the server a
 * rotation computed every tick, rounded to the mouse quantum from the
 * previous rotation (which is why the quantization checks do not see it),
 * while the real view stays the mouse's. The aimed point is the point of
 * the hitbox CLOSEST to the eyes (among 128 points projected onto the box),
 * recomputed every tick from the target's position as the client draws it
 * in that tick. Two signals:
 * <ul>
 *   <li><b>A - lock</b> (Linear, Acceleration, Snap while aiming):
 *       on every client tick the rotation sent points at the closest
 *       point of the drawn hitbox (replica of the triggerbot and
 *       backtrack entities: ping and interpolation already removed) within
 *       the quantum and the grid, EVEN while the target is moving. A hand
 *       chases with 100-250 ms of delay: when the target moves 1.5 degrees
 *       per tick its error is several degrees. Only the ticks with the
 *       target moving are counted; windows of {@code lockWindow} ticks,
 *       suspicious above {@code lockRatio} of "locked" ticks. Bench: humans
 *       (even those who aim at the head and anticipate) never above 0.2,
 *       LiquidBounce 0.6-1.0.</li>
 *   <li><b>B - snap, hold, return</b> (RotationTiming Snap): the
 *       rotation jumps onto the target by at least {@code snapAngle} degrees
 *       in the tick before the hit, stays MOTIONLESS for the 5 ticks of
 *       {@code TicksUntilReset} and comes back with an opposite jump. A
 *       human doing a flick corrects, does not freeze.</li>
 * </ul>
 * Each signal has its own score; a suspicious window raises it by 1, a
 * clean one lowers it. Only clients with tick end (1.21.2+) or 1.9 - 1.21.1 clients over windows that are surely
 * one tick (B's history starts again after the others), with transactions active, in
 * combat, against players and mobs (0.12.1: all living mobs, with the real
 * size of the box; a mob of unknown size is not judged). Bedrock excluded.
 * Statistical: does not punish by default.
 *
 * <h3>Limit: Interpolation</h3>
 * With "Interpolation" smoothing (yaw 80-85%, pitch 20-25%: it closes only
 * part of the offset every tick) the aim lags behind the point and A does
 * not trigger; {@code reaction} catches it in long fights (response
 * without delay). A signal on the pitch decreasing by a fixed factor was
 * tried and removed: a hand approaching the target decreases in the same
 * geometric progression.
 *
 * <h3>Limit: "AI" aim (0.12.1)</h3>
 * With the AI AngleSmooth (network + Interpolation correction at 2-5%) the
 * aim oscillates around the target's direction and is never on the point:
 * neither A nor {@code reaction} sees it (0 sessions out of 96 with the
 * declared config, models 21KC11KP and 19KC8KP, pings from 15 to 300 ms;
 * loosening the thresholds leaves no margin over super-fast humans).
 * The distance limit is 8.5 (was 6.0): with RangeIncrease the killaura
 * hits up to 8 blocks, and Linear/Acceleration at 6.2-7.8 blocks were not
 * judged before.
 */
public final class LockPointCheck extends Check {

    private static final int HISTORY = 12;

    private final ClientEntityView view;

    // ---- eyes at tick start ----
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;

    // ---- A ----
    private int lastTargetId = Integer.MIN_VALUE;
    private double lastShownX;
    private double lastShownZ;
    private boolean haveShown;
    private int lockTicks;
    private int lockNear;

    // ---- B: per tick, index 0 = the tick just closed ----
    private final float[] tickYaw = new float[HISTORY];
    private final float[] tickPitch = new float[HISTORY];
    private final boolean[] tickAttack = new boolean[HISTORY];
    private int ticks;
    private float yawThisTick;
    private float pitchThisTick;
    private boolean attackedThisTick;

    private final double[] score = new double[2];

    /** Bench only: debug lines. Stays null in production. */
    public static volatile java.util.function.Consumer<String> testTrace;

    public LockPointCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "lockpoint");
        this.view = view;
    }

    @Override
    public void onRotation(RotationUpdate update) {
        yawThisTick += update.getDeltaYaw();
        pitchThisTick += update.getDeltaPitch();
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
                attackedThisTick = true;
                break;
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                    if (signal.getValue() == 0 && signal.getType() == PacketSignal.Type.PACKET_TICK) {
                        // 1.9 - 1.21.1: a window that may hold ticks standing still: B's history starts again
                        ticks = 0;
                    }
                } finally {
                    moveSeen = false;
                    attackedThisTick = false;
                    yawThisTick = 0f;
                    pitchThisTick = 0f;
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
        shiftTick();
        if (!judgeable()) {
            haveShown = false;
            return;
        }
        judgeSnap();
        judgeLock();
    }

    // =====================================================================
    //  A - lock onto the closest point
    // =====================================================================

    private void judgeLock() {
        if (!view.isAcking()) {
            haveShown = false;
            return;
        }
        int id = data.getLastAttackedEntityId();
        double[] shown = view.displayCenter(id);
        if (shown == null || shown[3] > setting("maxSpread", 1.0)) {
            haveShown = false;
            return;
        }
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        // 0.12.1: a mob without a known size is not judged (an invented box moves the closest point)
        double[] dims = view.boxDims(id);
        if (dims == null) {
            haveShown = false;
            return;
        }
        double width = dims[0];
        double height = dims[1];
        double distance = Math.hypot(shown[0] - eyeX, shown[2] - eyeZ);
        if (id != lastTargetId || !haveShown) {
            lastTargetId = id;
            lastShownX = shown[0];
            lastShownZ = shown[2];
            haveShown = true;
            return;
        }
        // the target must be moving: when it stands still even a hand stays on the point
        double motion = Math.abs(MathUtil.wrapDegrees((float) (bearing(shown[0] - eyeX, shown[2] - eyeZ)
                - bearing(lastShownX - eyeX, lastShownZ - eyeZ))));
        lastShownX = shown[0];
        lastShownZ = shown[2];
        if (distance < setting("minDistance", 1.2) || distance > setting("maxDistance", 8.5)
                || motion < setting("minMotion", 1.5) || motion > 25.0 || Math.abs(pitch) > 80f) {
            return;
        }
        // the smallest error among the "early" and "late" candidates
        double best = Double.MAX_VALUE;
        for (int c = 0; c < 2; c++) {
            double cx = shown[c == 0 ? 0 : 4];
            double cy = shown[c == 0 ? 1 : 5];
            double cz = shown[c == 0 ? 2 : 6];
            double nx = clamp(eyeX, cx - width / 2.0, cx + width / 2.0);
            double ny = clamp(eyeY, cy, cy + height);
            double nz = clamp(eyeZ, cz - width / 2.0, cz + width / 2.0);
            double dx = nx - eyeX;
            double dy = ny - eyeY;
            double dz = nz - eyeZ;
            double h = Math.sqrt(dx * dx + dz * dz);
            if (h < 0.3) {
                continue;
            }
            double wantYaw = Math.toDegrees(Math.atan2(-dx, dz));
            double wantPitch = -Math.toDegrees(Math.atan2(dy, h));
            double ey = MathUtil.wrapDegrees((float) (yaw - wantYaw));
            double ep = pitch - wantPitch;
            best = Math.min(best, Math.hypot(ey, ep));
        }
        if (best == Double.MAX_VALUE) {
            return;
        }
        // half a quantum + the grid of the 128 points (~0.06 blocks) + margin
        double quantum = data.getSensitivity().getQuantum();
        double tolerance = Math.toDegrees(Math.atan2(setting("gridSlack", 0.06), distance))
                + (quantum > 0.0 ? quantum * 0.5 : 0.3) + setting("angleSlack", 0.1);
        lockTicks++;
        if (best <= tolerance) {
            lockNear++;
        }
        int window = Math.max(10, (int) setting("lockWindow", 40.0));
        if (lockTicks < window) {
            return;
        }
        double ratio = lockNear / (double) lockTicks;
        trace(dev.prisma.ac.gui.Lang.t("&7lockpoint A agganciato ", "&7lockpoint A locked ") + lockNear + "/" + lockTicks + dev.prisma.ac.gui.Lang.t(" (tolleranza ", " (tolerance ")
                + MathUtil.round(tolerance, 2) + ")");
        if (ratio >= setting("lockRatio", 0.65)) {
            suspicious(0, setting("lockBuffer", 2.0), dev.prisma.ac.gui.Lang.t("A: mira sul punto piu' vicino della hitbox in ", "A: aim on the nearest point of the hitbox in ") + lockNear
                    + "/" + lockTicks + dev.prisma.ac.gui.Lang.t(" tick con il bersaglio in movimento", " ticks with the target moving"));
        } else {
            clean(0, setting("lockDecay", 0.5));
        }
        lockTicks = 0;
        lockNear = 0;
    }

    // =====================================================================
    //  B - snap, hold, return
    // =====================================================================

    private void shiftTick() {
        System.arraycopy(tickYaw, 0, tickYaw, 1, HISTORY - 1);
        System.arraycopy(tickPitch, 0, tickPitch, 1, HISTORY - 1);
        System.arraycopy(tickAttack, 0, tickAttack, 1, HISTORY - 1);
        tickYaw[0] = yawThisTick;
        tickPitch[0] = pitchThisTick;
        tickAttack[0] = attackedThisTick;
        if (ticks < HISTORY) {
            ticks++;
        }
    }

    private void judgeSnap() {
        if (ticks < HISTORY) {
            return;
        }
        // a hit 11 ticks ago without snap-hold-return: clean hit
        if (tickAttack[HISTORY - 1]) {
            clean(1, setting("snapDecay", 0.05));
        }
        // the return is the tick just closed (0): it must be a jump
        double back = Math.hypot(tickYaw[0], tickPitch[0]);
        double minSnap = setting("snapAngle", 5.0);
        double freeze = setting("freezeAngle", 0.35);
        if (back < minSnap * 0.5) {
            return;
        }
        // before: at least holdTicks motionless ticks, then the outgoing jump
        int hold = 0;
        int j = 1;
        while (j < HISTORY - 1 && Math.hypot(tickYaw[j], tickPitch[j]) <= freeze) {
            hold++;
            j++;
        }
        if (hold < (int) setting("holdTicks", 3.0) || j >= HISTORY - 1) {
            return;
        }
        double jumpYaw = tickYaw[j];
        double jumpPitch = tickPitch[j];
        double jump = Math.hypot(jumpYaw, jumpPitch);
        if (jump < minSnap || back < jump * 0.5) {
            return;
        }
        // hit on the jump tick or on the one after
        boolean attack = tickAttack[j] || tickAttack[j - 1];
        if (!attack) {
            return;
        }
        // the return is opposite to the jump (angle between the two vectors above 135 degrees)
        double cos = (jumpYaw * tickYaw[0] + jumpPitch * tickPitch[0]) / (jump * back);
        if (cos > -0.7) {
            return;
        }
        trace(dev.prisma.ac.gui.Lang.t("&7lockpoint B scatto ", "&7lockpoint B snap ") + MathUtil.round(jump, 1) + dev.prisma.ac.gui.Lang.t(" attesa ", " hold ") + hold + dev.prisma.ac.gui.Lang.t(" ritorno ", " return ")
                + MathUtil.round(back, 1));
        suspicious(1, setting("snapBuffer", 2.0), dev.prisma.ac.gui.Lang.t("B: scatto di ", "B: snap of ") + Math.round(jump) + dev.prisma.ac.gui.Lang.t(" gradi sul colpo, ", " degrees on the hit, ")
                + hold + dev.prisma.ac.gui.Lang.t(" tick immobile, ritorno di ", " ticks still, return of ") + Math.round(back));
        java.util.Arrays.fill(tickAttack, false);
    }

    // =====================================================================
    //  scores and guards
    // =====================================================================

    private void suspicious(int signal, double limit, String info) {
        score[signal] += 1.0;
        if (score[signal] > limit) {
            score[signal] = 0.0;
            fail(info);
        }
    }

    private void clean(int signal, double decay) {
        score[signal] = Math.max(0.0, score[signal] - decay);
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

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double bearing(double dx, double dz) {
        return Math.toDegrees(Math.atan2(-dx, dz));
    }
}
