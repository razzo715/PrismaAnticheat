package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Automatic god bridge with fixed rotation (0.12).
 *
 * The "GodBridge" and "Breezily" techniques of the LiquidBounce scaffold (0.40,
 * ScaffoldGodBridgeTechnique / ScaffoldBreezilyTechnique) do not aim at the
 * block: they send a COMPUTED rotation and keep it fixed while the
 * player walks, and the bot clicks as soon as the ray falls on the right
 * face:
 * <pre>
 *   yaw   = movement direction rounded to 45 degrees, +-45 (straight god
 *           bridge), the same (diagonal), or axis + 45 (no keys)
 *   pitch = 75.7 (straight), 75.6 (diagonal), 75.0 (no keys), 80.0 (breezily)
 * </pre>
 * then rounded to the mouse quantum from the previous rotation: the server
 * receives a yaw within half a quantum of a multiple of 45 and a pitch within
 * half a quantum of one of those constants, identical placement after
 * placement. The other scaffold signals do not see it: the
 * rotation really looks at the block, does not change between the click and the
 * movement, the clicked point lies on the ray.
 *
 * <h3>Why it is not a human</h3>
 * A human doing god bridge keeps the pitch between 75 and 82 and the yaw at about 45
 * degrees from the direction: "about". Landing within half a quantum (0.075 degrees at
 * 100%) of a multiple of 45 AND within half a quantum of one of the four
 * constants happens by chance in one placement out of ten thousand; for
 * {@code streak} placements in a row, never. The only honest way to be
 * EXACTLY on a multiple of 45 is the yaw set by the server (0, 90...
 * after a teleport or at spawn), kept or found again with one flick
 * forward and one back: it is judged only if the yaw has changed since the last
 * teleport AND differs from the server's.
 *
 * Only while walking (a placement while standing still is not a bridge). Bedrock excluded.
 *
 * <h3>B - the Telly "Reverse" reset (0.12, after a real session)</h3>
 * The "Normal" scaffold of LiquidBounce (0.37 and 0.40, the default technique)
 * really aims at the block, with the rotation of the SAME tick as the click: on
 * packets it is identical to a human with a steady hand, and no scaffold
 * signal tells it apart. With the Telly option in Reverse mode
 * (ScaffoldTellyFeature), however, the bot jumps at every block and, in the ticks on
 * the ground between one jump and the next, does NOT aim: it sends
 * {@code yaw = round(yaw / 45) * 45} and {@code pitch = max(45, pitch)}.
 * On the trace of a real session: yaw -1260, -1170, -1215 exact to a
 * thousandth, between one click and the next, dozens of times. A human doing telly
 * bridge flicks and comes back, but their yaw sits on a quantum grid
 * with an arbitrary offset: landing on an exact multiple of 45 three times in
 * a few seconds does not happen. Arrivals on a multiple of 45 are counted
 * (within {@code resetTolerance}), from at least {@code resetMinTurn} degrees
 * away, with pitch at least 45, while bridging (a click on
 * a block in the last {@code resetWindowMs}), always away from the yaw
 * set by the server.
 */
public final class GodBridgeCheck extends Check {

    /** The pitches of the techniques (LiquidBounce 0.40). */
    private static final double[] PITCHES = {75.0, 75.6, 75.7, 80.0};

    private boolean yawTurnedSinceTeleport;
    /** The yaw set by the server (the teleport echo): does not count as a "multiple of 45". */
    private float serverYaw = Float.NaN;
    private int streak;
    private long lastMoveAt;
    private float lastYaw = Float.NaN;

    // ---- B: the Telly reset ----
    /** Last click on a block (Netty thread): B is judged only while bridging. */
    private long lastClickAt = Long.MIN_VALUE / 4;
    /** Timestamps of the last resets seen (ring, 0 = empty). */
    private final long[] resets = new long[8];
    private int resetIndex;
    private double bufferB;
    /** 0.12.1: the last group of resets that filled B. */
    private long lastGroupB;

    public GodBridgeCheck(PlayerData data) {
        super(data, "Scaffold", "godbridge");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (Float.isNaN(serverYaw)) {
            // At login the server sets the rotation and the client sends it back:
            // that first packet does not reach the checks, but it is the "from" of this one.
            serverYaw = update.getFrom().getX();
        }
        if (data.recentlyTeleported()) {
            yawTurnedSinceTeleport = false;
            serverYaw = update.getTo().getX();
            return;
        }
        if (update.getDeltaYaw() != 0.0f) {
            yawTurnedSinceTeleport = true;
        }
        judgeReset(update);
    }

    /**
     * B: the rotation lands on a yaw that is an exact multiple of 45 with pitch
     * at least 45, from far away, while bridging (see the class
     * Javadoc). {@code resetCount} arrivals within {@code resetSpanMs}
     * fill buffer B; two groups = flag.
     */
    private void judgeReset(RotationUpdate update) {
        long now = Clock.millis();
        if (!isEnabled() || data.isBedrockClient() || data.isInVehicle() || data.getContext().creative
                || now - lastClickAt > (long) setting("resetWindowMs", 1500.0)) {
            return;
        }
        float to = update.getTo().getX();
        double turn = Math.abs(MathUtil.wrapDegrees(to - update.getFrom().getX()));
        boolean awayFromServer = Float.isNaN(serverYaw) || Math.abs(MathUtil.wrapDegrees(to - serverYaw)) > 1.0;
        // Rotation.normalize brings the multiple of 45 onto the quantum grid
        // of the previous rotation: at most half a quantum away (and
        // always the SAME grid point, reset after reset).
        double quantum = data.getSensitivity().getQuantum();
        double tolerance = quantum > 0.0 ? quantum * 0.5 + setting("slack", 0.02) : setting("unknownTolerance", 0.1);
        if (turn < setting("resetMinTurn", 3.0) || update.getTo().getY() < setting("resetMinPitch", 44.0)
                || !yawTurnedSinceTeleport || !awayFromServer || !onMultipleOf45(to, tolerance)) {
            return;
        }
        resets[resetIndex] = now;
        resetIndex = (resetIndex + 1) % resets.length;
        long span = (long) setting("resetSpanMs", 15000.0);
        int within = 0;
        for (long at : resets) {
            if (at != 0L && now - at <= span) {
                within++;
            }
        }
        data.debug(dev.prisma.ac.gui.Lang.t("&7godbridge B reset su yaw ", "&7godbridge B reset on yaw ") + MathUtil.round(to, 3) + dev.prisma.ac.gui.Lang.t(" (multiplo di 45) x", " (multiple of 45) x") + within);
        // the ring holds 8 resets: beyond that, B could never trigger
        if (within < Math.min(resets.length, (int) setting("resetCount", 3.0))) {
            return;
        }
        java.util.Arrays.fill(resets, 0L);
        // 0.12.1: B never decreased: two groups of resets hours apart made a flag
        if (now - lastGroupB > (long) setting("bufferBMemoryMs", 600000.0)) {
            bufferB = 0.0;
        }
        lastGroupB = now;
        bufferB += 1.0;
        if (bufferB > setting("maxBufferB", 1.0)) {
            bufferB = 0.0;
            fail(dev.prisma.ac.gui.Lang.t("B: rotazione azzerata su yaw ", "B: rotation reset to yaw ") + MathUtil.round(to, 2) + dev.prisma.ac.gui.Lang.t(" (multiplo di 45) ", " (multiple of 45) ") + within
                    + dev.prisma.ac.gui.Lang.t(" volte in ", " times in ") + (span / 1000L) + dev.prisma.ac.gui.Lang.t(" s mentre fa un ponte (telly reset di LiquidBounce)", " s while bridging (LiquidBounce telly reset)"));
        }
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (update.getDeltaXZ() > 0.05) {
            lastMoveAt = Clock.millis();
        }
    }

    /** Netty: right click on a block (PLAYER_BLOCK_PLACEMENT). */
    public void onBlockClick(int x, int y, int z, int face) {
        lastClickAt = Clock.millis();
        if (!isEnabled() || data.isBedrockClient() || data.recentlyTeleported() || data.isInVehicle()
                || data.getContext().creative) {
            streak = 0;
            return;
        }
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        boolean walking = Clock.millis() - lastMoveAt < 400L;
        // Half a quantum (the error of LiquidBounce's rounding) plus a
        // margin. Sensitivity not yet known: 0.1 (enough up to 100%; beyond that,
        // until the resolver locks, we prefer not to accuse).
        double quantum = data.getSensitivity().getQuantum();
        double tolerance = quantum > 0.0 ? quantum * 0.5 + setting("slack", 0.02) : setting("unknownTolerance", 0.1);
        // The spawn yaw (0, 90...) is a multiple of 45 even for someone who
        // has never turned, or turned with one flick and came back: we need a
        // yaw different from the one set by the server.
        boolean awayFromServer = Float.isNaN(serverYaw) || Math.abs(MathUtil.wrapDegrees(yaw - serverYaw)) > 1.0;
        boolean fixed = walking && yawTurnedSinceTeleport && awayFromServer && onMultipleOf45(yaw, tolerance)
                && nearPitch(pitch, tolerance);
        // FIXED rotation: the same yaw and pitch as the previous click (up to the quantum).
        boolean same = !Float.isNaN(lastYaw) && Math.abs(MathUtil.wrapDegrees(yaw - lastYaw)) <= tolerance;
        lastYaw = yaw;
        if (!fixed) {
            streak = 0;
            decreaseBuffer(setting("reward", 0.5));
            return;
        }
        streak = same ? streak + 1 : 1;
        data.debug("&7godbridge yaw " + MathUtil.round(yaw, 3) + " pitch " + MathUtil.round(pitch, 3) + dev.prisma.ac.gui.Lang.t(" fisso x", " fixed x")
                + streak);
        if (streak >= (int) setting("streak", 3.0)) {
            streak = 0;
            increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("rotazione fissa da god bridge: yaw ", "fixed god bridge rotation: yaw ")
                    + MathUtil.round(yaw, 2) + dev.prisma.ac.gui.Lang.t(" (multiplo di 45), pitch ", " (multiple of 45), pitch ") + MathUtil.round(pitch, 2));
        }
    }

    static boolean onMultipleOf45(float yaw, double tolerance) {
        double m = Math.abs(yaw) % 45.0;
        return Math.min(m, 45.0 - m) <= tolerance;
    }

    static boolean nearPitch(float pitch, double tolerance) {
        for (double p : PITCHES) {
            if (Math.abs(pitch - p) <= tolerance) {
                return true;
            }
        }
        return false;
    }
}
