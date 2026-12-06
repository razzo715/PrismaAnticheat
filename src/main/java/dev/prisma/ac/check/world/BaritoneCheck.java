package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * CHECK - Baritone (0.12): the bot that walks, digs and builds by itself
 * (#goto, #mine, #build, #farm; also inside Meteor, Impact, Future).
 *
 * Baritone is not recognized by an impossible move: it walks like a
 * player and breaks blocks at the right speed. It is recognized by HOW it
 * looks: its view does not come from a mouse but from a calculation
 * (RotationUtils, LookBehavior, MovementHelper).
 * <ul>
 *   <li>To dig or place it aims at a geometric point of the block: the
 *       center, the center of a face or, when placing, the point at 1/4
 *       of the height of the supporting face. The pitch lands on that point
 *       with only the error of rounding to the mouse quantum (less than
 *       half a quantum); the yaw additionally has a random offset of at most
 *       one degree (randomLooking113).</li>
 *   <li>While walking, the sent yaw points at the center of the next block of
 *       the path, from the tick-start position, plus the same random
 *       offset, redrawn EVERY tick and independent of the previous one. The
 *       pitch stays as it is (the rotation is server side only).</li>
 *   <li> While it mines, between two blocks the view turns toward the
 *       next one with the pitch moving at a constant speed (about one degree
 *       per tick, rounded to the mouse quantum, so the same number of
 *       quanta every tick) while the yaw jumps to the new block and then
 *       keeps its random jitter.</li>
 * </ul>
 * The four signals, each with its own score:
 * <ul>
 *   <li><b>A - exact aim on blocks</b>: at every digging start and at every
 *       right click on a block the view is rebuilt (rotation of the tick,
 *       position, eyes) and it is checked whether it points at one of those
 *       points with the pitch within half a quantum. A human lands on one by
 *       chance in a few blocks out of a hundred, Baritone in almost all of
 *       them. In windows of {@code aimWindow} blocks: the window is suspicious
 *       if at least {@code aimRatio} are exact.</li>
 *   <li><b>B - jitter around the path</b>: while walking, the offset between
 *       the yaw and the direction of the nearest block center. For Baritone
 *       it is white noise of one degree: always small, with no memory from one
 *       tick to the next (autocorrelation around 0, changes sign half
 *       the time), with the pitch still to the thousandth. A human who walks
 *       looks wherever they want: the offset is large, or smooth (the mouse is
 *       continuous), and if the yaw moves the pitch moves too. In windows
 *       of {@code jitterWindow} rotations while walking.</li>
 *   <li><b>C - exact walk towards the centers</b>: the same offset within
 *       half a quantum for two ticks in a row on the same center, with the yaw
 *       moving: the view chases the direction of the center while the
 *       player aligns to the path. It catches Baritone with
 *       randomLooking113 at 0, which B does not see. In windows of
 *       {@code pathWindow} rotations while walking, suspicious above
 *       {@code pathRatio}.</li>
 *   <li><b>D - pitch at constant speed</b>: at least {@code rateRun}
 *       ticks in a row with exactly the same pitch step, on the mouse grid
 *       and of at least {@code rateQuanta} quanta, while in one of the same
 *       ticks the yaw snaps by {@code rateJump} degrees or more: the pitch
 *       is turned at a fixed speed and the yaw is set to the next block in
 *       one go. A hand that flicks the yaw that far moves the pitch unevenly
 *       too; a controller stick held still repeats the step, but its yaw is
 *       still or smooth. The yaw reversals of the run are only traced: a
 *       hand shaking the mouse reverses as often as the random look of
 *       Baritone, so they do not separate. It does not need walking, so it
 *       sees #mine, which B and C do not. Each such run is suspicious; the
 *       score goes down by {@code rateDecay} per second. Blind above about
 *       165% sensitivity (the one-degree step is then less than three
 *       quanta) and to the runs where Baritone turns the yaw smoothly or
 *       only moves the pitch.</li>
 * </ul>
 * A suspicious window raises the score of its signal by 1, a clean one
 * lowers it; the violation fires above {@code aimBuffer}, {@code jitterBuffer},
 * {@code pathBuffer}, {@code rateBuffer}. No signal is deterministic: by default the check
 * does not punish.
 *
 * Bench: ./gradlew bancoBaritone (new Baritone, old Baritone, without jitter,
 * with the player turning the view, against explorers, miners,
 * builders, shaky hands, horizontal-only mouse).
 *
 * Everything runs on the player's Netty thread.
 */
public final class BaritoneCheck extends Check {

    /** Below this horizontal distance the yaw towards the point is meaningless. */
    private static final double MIN_HORIZONTAL = 0.3;
    /** Points almost above or below the eyes: excluded (the pitch clamps at 90). */
    private static final double MAX_IDEAL_PITCH = 80.0;
    /** Tolerance added to half a quantum: float, client rounding. */
    private static final double SLACK = 0.02;
    /** Block centers that are candidates for the next step of the path (blocks). */
    private static final double PATH_MIN = 0.3;
    private static final double PATH_MAX = 2.5;

    // ---- foot positions from the latest packets ----
    private boolean havePosition;
    private double curX;
    private double curY;
    private double curZ;
    private double prevX;
    private double prevY;
    private double prevZ;
    /** flyingSeq of the packet that brought the current position. */
    private int positionSeq = Integer.MIN_VALUE;
    private long sneakAt = Long.MIN_VALUE;

    // ---- rotation continuity (consecutive ticks) ----
    private long lastRotationTick = Long.MIN_VALUE;
    private int lastRotationSeq = Integer.MIN_VALUE;
    private long lastRotationAt;

    // ---- A: block actions waiting for the rotation of their tick ----
    private final ArrayDeque<Action> pending = new ArrayDeque<>();
    private int aimJudged;
    private int aimExact;

    // ---- B: offsets from the nearest center, while walking ----
    private final float[] residual = new float[256];
    private final boolean[] frozen = new boolean[256];
    private final boolean[] pair = new boolean[256];
    private int jitterCount;
    private boolean sampleBroken = true;
    private long lastCenter;

    // ---- C ----
    private int pathJudged;
    private int pathExact;
    private boolean lastPathExact;
    private float lastPathYaw;

    // ---- D: the current run of equal pitch steps ----
    private float rateStep;
    private int rateLength;
    private int rateYawMoves;
    private int rateYawFlips;
    private float rateYawLast;
    private double rateYawMax;
    private long rateScoreAt = Long.MIN_VALUE;

    /** Scores of A, B, C, D. */
    private final double[] score = new double[4];

    /** A digging start or a right click on a block, captured on arrival. */
    private static final class Action {
        final boolean place;
        final int x;
        final int y;
        final int z;
        final int face;
        final int rotationSeq;
        final long tick;
        final int flyingSeq;
        final long at;
        /** candidate foot positions: {x, y, z}. */
        final List<double[]> feet;

        Action(boolean place, int x, int y, int z, int face, int rotationSeq, long tick, int flyingSeq,
               long at, List<double[]> feet) {
            this.place = place;
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.rotationSeq = rotationSeq;
            this.tick = tick;
            this.flyingSeq = flyingSeq;
            this.at = at;
            this.feet = feet;
        }
    }

    public BaritoneCheck(PlayerData data) {
        super(data, "World", "baritone");
    }

    // =====================================================================
    //  Netty: packets
    // =====================================================================

    /** Netty: START_DIGGING on the block (x, y, z), face 0..5. */
    public void onDigStart(int x, int y, int z, int face) {
        queue(false, x, y, z, face);
    }

    /** Netty: right click (PLAYER_BLOCK_PLACEMENT) on the block (x, y, z), face 0..5. */
    public void onBlockClick(int x, int y, int z, int face) {
        queue(true, x, y, z, face);
    }

    private void queue(boolean place, int x, int y, int z, int face) {
        if (!isEnabled() || !havePosition) {
            return;
        }
        // The tick-start position (that of the last packet) and, if the
        // player was moving, also the one before it: Baritone computes
        // the view of a tick from the start position of the previous tick.
        List<double[]> feet = new ArrayList<>(2);
        feet.add(new double[]{curX, curY, curZ});
        if (positionSeq == data.getFlyingSeq()) {
            feet.add(new double[]{prevX, prevY, prevZ});
        }
        pending.addLast(new Action(place, x, y, z, face, data.getRotationSeq(), data.getClientTick(),
                data.getFlyingSeq(), Clock.millis(), feet));
        while (pending.size() > 8) {
            pending.pollFirst();
        }
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (havePosition) {
            prevX = curX;
            prevY = curY;
            prevZ = curZ;
        } else {
            prevX = update.getX();
            prevY = update.getY();
            prevZ = update.getZ();
        }
        curX = update.getX();
        curY = update.getY();
        curZ = update.getZ();
        havePosition = true;
        positionSeq = data.getFlyingSeq();
        if (data.getContext().packetSneaking || data.getContext().sneaking) {
            sneakAt = Clock.millis();
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.TICK_END
                || (signal.getType() == PacketSignal.Type.MOVE && !data.supportsTickEnd())) {
            resolvePending();
        }
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        long now = Clock.millis();
        boolean consecutive;
        if (data.supportsTickEnd()) {
            consecutive = data.getClientTick() == lastRotationTick + 1;
        } else {
            consecutive = data.getFlyingSeq() == lastRotationSeq + 1 && now - lastRotationAt < 150L;
        }
        lastRotationTick = data.getClientTick();
        lastRotationSeq = data.getFlyingSeq();
        lastRotationAt = now;

        if (!commonJudgeable() || data.getCinematic().isCinematic()) {
            jitterCount = 0;
            sampleBroken = true;
            rateLength = 0;
            return;
        }
        collectRate(update, consecutive);
        // Only the packets that also brought a new position: the
        // player is walking, and the view was computed from the tick-start
        // position (that of the previous packet).
        double moved = Math.hypot(curX - prevX, curZ - prevZ);
        if (!havePosition || positionSeq != data.getFlyingSeq() || moved < 0.1 || moved > 1.0) {
            sampleBroken = true;
            return;
        }
        double[] nearest = nearestCenter(prevX, prevZ, update.getTo().getX(), PATH_MIN, PATH_MAX);
        if (nearest == null) {
            sampleBroken = true;
            return;
        }
        long center = ((long) nearest[1] << 32) ^ ((long) nearest[2] & 0xFFFFFFFFL);
        boolean paired = consecutive && !sampleBroken && center == lastCenter;
        lastCenter = center;
        sampleBroken = false;
        // "Still" pitch: at most one quantum. With low sensitivity, the
        // Baritone offset on the pitch (0.005 degrees) and the one-degree
        // smoothing make the rounding flip one quantum back and forth.
        double quantum = data.getSensitivity().getQuantum();
        boolean pitchFrozen = Math.abs(update.getDeltaPitch()) <= (quantum > 0.0 ? quantum * 1.01 : 0.02);
        collectJitter((float) nearest[0], pitchFrozen, paired);
        collectPath(nearest[0], update.getTo().getX(), paired);
    }

    // =====================================================================
    //  A - exact aim on blocks
    // =====================================================================

    /** Judges the actions whose tick is closed (the rotation of that tick has arrived). */
    private void resolvePending() {
        long now = Clock.millis();
        while (!pending.isEmpty()) {
            Action action = pending.peekFirst();
            boolean closed = data.supportsTickEnd()
                    ? data.getClientTick() > action.tick
                    : data.getFlyingSeq() - action.flyingSeq >= 2;
            if (!closed && now - action.at < 500L) {
                return;
            }
            pending.pollFirst();
            judgeAim(action);
        }
    }

    private void judgeAim(Action action) {
        if (!isEnabled() || !commonJudgeable()) {
            return;
        }
        // Candidate rotations: the one in effect at the click (the client chose
        // the block with this one at tick start) and the one sent in the same tick.
        List<float[]> rotations = new ArrayList<>(2);
        for (PlayerData.Rot r : data.getRecentRotations()) {
            if (r.seq == action.rotationSeq) {
                rotations.add(new float[]{r.yaw, r.pitch});
            } else if (r.seq == action.rotationSeq + 1 && (!data.supportsTickEnd() || r.tick == action.tick)) {
                rotations.add(new float[]{r.yaw, r.pitch});
            }
        }
        if (rotations.isEmpty()) {
            return;
        }
        double quantum = data.getSensitivity().getQuantum();
        double pitchTolerance = exactTolerance(quantum);
        double yawTolerance = looseTolerance(quantum);
        double scale = data.getContext().attrScale > 0.0 ? data.getContext().attrScale : 1.0;
        double[] eyes = Clock.millis() - sneakAt < 1000L
                ? new double[]{1.62 * scale, 1.27 * scale}
                : new double[]{1.62 * scale};
        List<double[]> points = aimPoints(action.place, action.x, action.y, action.z, action.face);

        boolean judged = false;
        boolean exact = false;
        double bestPitch = Double.MAX_VALUE;
        for (float[] rotation : rotations) {
            if (Math.abs(rotation[1]) >= 89.5f) {
                continue;
            }
            for (double[] feet : action.feet) {
                for (double eye : eyes) {
                    for (double[] point : points) {
                        double[] error = aimError(feet[0], feet[1] + eye, feet[2], rotation[0], rotation[1],
                                point[0], point[1], point[2]);
                        if (error == null) {
                            continue;
                        }
                        judged = true;
                        if (error[1] <= yawTolerance) {
                            bestPitch = Math.min(bestPitch, error[0]);
                            if (error[0] <= pitchTolerance) {
                                exact = true;
                            }
                        }
                    }
                }
            }
        }
        if (!judged) {
            return;
        }
        aimJudged++;
        if (exact) {
            aimExact++;
        }
        // 0.12.1: one line per block only for the bench (BaritoneSim counts the exact blocks from it); in game
        // /prisma debug got a line for every placement, break and right click. The player sees one per window, below.
        java.util.function.Consumer<String> bench = testTrace;
        if (bench != null) {
            bench.accept("&7baritone A " + (action.place ? "click" : dev.prisma.ac.gui.Lang.t("scavo", "dig")) + " (" + action.x + "," + action.y + ","
                    + action.z + ") pitch " + (bestPitch == Double.MAX_VALUE ? "-" : MathUtil.round(bestPitch, 3))
                    + "/" + MathUtil.round(pitchTolerance, 3) + (exact ? dev.prisma.ac.gui.Lang.t(" &cesatto", " &cexact") : "") + " &7" + aimExact + "/"
                    + aimJudged);
        }
        if (aimJudged < Math.max(4, (int) setting("aimWindow", 12.0))) {
            return;
        }
        if (data.isDebug()) {
            data.debug(dev.prisma.ac.gui.Lang.t("&7baritone A: mira esatta in ", "&7baritone A: exact aim in ") + aimExact + "/" + aimJudged
                    + dev.prisma.ac.gui.Lang.t(" blocchi (sospetto da ", " blocks (suspicious from ")
                    + Math.round(setting("aimRatio", 0.65) * 100) + "%)");
        }
        if (aimExact >= aimJudged * setting("aimRatio", 0.65)) {
            suspicious(0, setting("aimBuffer", 1.0), dev.prisma.ac.gui.Lang.t("A: mira esatta sul centro del blocco in ", "A: exact aim at the block center in ")
                    + aimExact + "/" + aimJudged + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        } else {
            clean(0, setting("reward", 0.5));
        }
        aimJudged = 0;
        aimExact = 0;
    }

    /**
     * The points Baritone aims at for an action: block center and face
     * centers (RotationUtils.reachable); for placements also the
     * center of the new block's spot and the point at 1/4 of the height of the
     * supporting face (MovementHelper.attemptToPlaceABlock).
     */
    static List<double[]> aimPoints(boolean place, int x, int y, int z, int face) {
        List<double[]> out = new ArrayList<>(9);
        out.add(new double[]{x + 0.5, y + 0.5, z + 0.5});
        out.add(new double[]{x + 0.5, y, z + 0.5});
        out.add(new double[]{x + 0.5, y + 1.0, z + 0.5});
        out.add(new double[]{x + 0.5, y + 0.5, z});
        out.add(new double[]{x + 0.5, y + 0.5, z + 1.0});
        out.add(new double[]{x, y + 0.5, z + 0.5});
        out.add(new double[]{x + 1.0, y + 0.5, z + 0.5});
        if (place && face >= 0 && face <= 5) {
            int[] n = FACE_NORMALS[face];
            int qx = x + n[0];
            int qy = y + n[1];
            int qz = z + n[2];
            out.add(new double[]{qx + 0.5, qy + 0.5, qz + 0.5});
            out.add(new double[]{(qx + x + 1.0) * 0.5, (qy + y + 0.5) * 0.5, (qz + z + 1.0) * 0.5});
        }
        return out;
    }

    /** Face normals 0 down, 1 up, 2 north, 3 south, 4 west, 5 east. */
    private static final int[][] FACE_NORMALS = {
            {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}
    };

    /**
     * Error {pitch, yaw} in degrees between the view (yaw, pitch) and the direction
     * from the eye to the point, or null if the point is almost above or below
     * the eye (the yaw says nothing there).
     */
    static double[] aimError(double ex, double ey, double ez, float yaw, float pitch,
                             double px, double py, double pz) {
        double dx = px - ex;
        double dy = py - ey;
        double dz = pz - ez;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < MIN_HORIZONTAL) {
            return null;
        }
        double idealPitch = -Math.toDegrees(Math.atan2(dy, horizontal));
        if (Math.abs(idealPitch) > MAX_IDEAL_PITCH) {
            return null;
        }
        double idealYaw = Math.toDegrees(Math.atan2(-dx, dz));
        return new double[]{Math.abs(pitch - idealPitch), Math.abs(wrap(yaw - idealYaw))};
    }

    // =====================================================================
    //  B - jitter around the path
    // =====================================================================

    private void collectJitter(float offset, boolean pitchFrozen, boolean paired) {
        int window = Math.max(16, Math.min(residual.length, (int) setting("jitterWindow", 40.0)));
        residual[jitterCount] = offset;
        frozen[jitterCount] = pitchFrozen;
        pair[jitterCount] = paired && jitterCount > 0;
        jitterCount++;
        if (jitterCount >= window) {
            judgeJitter();
            jitterCount = 0;
        }
    }

    private void judgeJitter() {
        int n = jitterCount;
        double quantum = data.getSensitivity().getQuantum();
        double loose = looseTolerance(quantum);
        int still = 0;
        int near = 0;
        double mean = 0.0;
        for (int i = 0; i < n; i++) {
            if (frozen[i]) {
                still++;
            }
            if (Math.abs(residual[i]) <= loose) {
                near++;
            }
            mean += residual[i];
        }
        mean /= n;
        double variance = 0.0;
        int pairs = 0;
        int signedPairs = 0;
        int flips = 0;
        double cross = 0.0;
        double squareNow = 0.0;
        double squareBefore = 0.0;
        for (int i = 0; i < n; i++) {
            double now = residual[i] - mean;
            variance += now * now;
            if (!pair[i]) {
                continue;
            }
            double before = residual[i - 1] - mean;
            pairs++;
            cross += now * before;
            squareNow += now * now;
            squareBefore += before * before;
            if (now != 0.0 && before != 0.0) {
                signedPairs++;
                if ((now > 0.0) != (before > 0.0)) {
                    flips++;
                }
            }
        }
        double spread = Math.sqrt(variance / n);
        double autocorrelation = squareNow > 0.0 && squareBefore > 0.0
                ? cross / Math.sqrt(squareNow * squareBefore) : 1.0;
        double flipRatio = signedPairs == 0 ? 0.0 : flips / (double) signedPairs;
        double stillRatio = still / (double) n;
        double nearRatio = near / (double) n;

        boolean enough = pairs >= n * 0.4;
        boolean jitter = enough
                && stillRatio >= setting("jitterFrozen", 0.9)
                && nearRatio >= setting("jitterNear", 0.9)
                && spread >= Math.max(0.12, quantum > 0.0 ? quantum * 0.35 : 0.0)
                && autocorrelation <= setting("jitterAutocorrelation", 0.45)
                && flipRatio >= setting("jitterFlips", 0.3);
        if (tracing()) {
            trace(dev.prisma.ac.gui.Lang.t("&7baritone B pitch fermo ", "&7baritone B pitch still ") + Math.round(stillRatio * 100) + dev.prisma.ac.gui.Lang.t("% vicino al centro ", "% near the center ")
                    + Math.round(nearRatio * 100) + dev.prisma.ac.gui.Lang.t("% coppie ", "% consecutive pairs ") + pairs + "/" + n + dev.prisma.ac.gui.Lang.t(" scarto ", " offset ")
                    + MathUtil.round(spread, 2) + " autocorr " + MathUtil.round(autocorrelation, 2)
                    + dev.prisma.ac.gui.Lang.t(" inversioni ", " reversals ") + Math.round(flipRatio * 100) + "%" + (jitter ? dev.prisma.ac.gui.Lang.t(" &ctremolio", " &cjitter") : ""));
        }
        if (jitter) {
            suspicious(1, setting("jitterBuffer", 2.0), dev.prisma.ac.gui.Lang.t("B: yaw sul percorso con tremolio casuale a ogni tick", "B: yaw along the path with random jitter every tick")
                    + " (autocorr " + MathUtil.round(autocorrelation, 2) + dev.prisma.ac.gui.Lang.t(", inversioni ", ", reversals ")
                    + Math.round(flipRatio * 100) + dev.prisma.ac.gui.Lang.t("%, pitch fermo ", "%, pitch still ") + Math.round(stillRatio * 100) + "%)");
        } else if (enough) {
            clean(1, setting("jitterDecay", 0.25));
        }
    }

    // =====================================================================
    //  C - exact walk towards the block centers
    // =====================================================================

    /**
     * Only a rotation that CHASES the center counts as exact: exact,
     * in the tick right after another exact one on the same center, with the yaw
     * having moved. That is Baritone aligning to the path (the direction
     * of the center changes at every step and the yaw follows it to the quantum).
     * A human teleported to the center of a block with the exact yaw of a
     * teleport, who walks straight and every so often returns exactly where they were,
     * lands on the center once in a while, never two ticks in a row while moving.
     */
    private void collectPath(double offset, float yaw, boolean paired) {
        double quantum = data.getSensitivity().getQuantum();
        boolean exact = Math.abs(offset) <= exactTolerance(quantum);
        pathJudged++;
        if (exact && paired && lastPathExact && yaw != lastPathYaw) {
            pathExact++;
        }
        lastPathExact = exact;
        lastPathYaw = yaw;
        if (pathJudged < Math.max(8, (int) setting("pathWindow", 24.0))) {
            return;
        }
        if (tracing()) {
            trace(dev.prisma.ac.gui.Lang.t("&7baritone C yaw che insegue il centro di un blocco ", "&7baritone C yaw chasing the center of a block ") + pathExact + "/" + pathJudged);
        }
        if (pathExact >= pathJudged * setting("pathRatio", 0.6)) {
            suspicious(2, setting("pathBuffer", 1.0), dev.prisma.ac.gui.Lang.t("C: cammina puntando esatto il centro dei blocchi in ", "C: walks aiming exactly at block centers in ")
                    + pathExact + "/" + pathJudged + dev.prisma.ac.gui.Lang.t(" rotazioni", " rotations"));
        } else {
            clean(2, setting("reward", 0.5));
        }
        pathJudged = 0;
        pathExact = 0;
    }

    // =====================================================================
    //  D - pitch at constant speed
    // =====================================================================

    /**
     * Extends the run of equal pitch steps or closes it. A step counts when
     * the sensitivity is locked, it is on the mouse grid, it is at least
     * {@code rateQuanta} quanta and the pitch is away from the clamp at 90.
     * The run goes on only on consecutive ticks and with the same step.
     */
    private void collectRate(RotationUpdate update, boolean consecutive) {
        double quantum = data.getSensitivity().getQuantum();
        float step = update.getDeltaPitch();
        float fromPitch = update.getFrom().getY();
        float toPitch = update.getTo().getY();
        boolean usable = quantum > 0.0
                && Math.abs(step) >= quantum * setting("rateQuanta", 3.0) - 1.0e-6
                && Math.abs(fromPitch) < 89.9f && Math.abs(toPitch) < 89.9f
                && SensitivityResolver.fitsQuantum(step, toPitch, quantum);
        if (usable && consecutive && rateLength > 0 && Math.abs(step - rateStep) <= 1.0e-4) {
            rateLength++;
            rateYaw(update.getDeltaYaw());
            return;
        }
        judgeRate(quantum);
        if (usable) {
            rateStep = step;
            rateLength = 1;
            rateYawMoves = 0;
            rateYawFlips = 0;
            rateYawMax = 0.0;
            rateYaw(update.getDeltaYaw());
        }
    }

    private void rateYaw(float deltaYaw) {
        if (deltaYaw != 0.0f) {
            if (rateYawMoves > 0 && (deltaYaw > 0.0f) != (rateYawLast > 0.0f)) {
                rateYawFlips++;
            }
            rateYawLast = deltaYaw;
            rateYawMoves++;
        }
        rateYawMax = Math.max(rateYawMax, Math.abs(deltaYaw));
    }

    /** The run is over: long enough and with a yaw that snaps, it is suspicious. */
    private void judgeRate(double quantum) {
        int length = rateLength;
        rateLength = 0;
        if (length < Math.max(3, (int) setting("rateRun", 6.0))) {
            return;
        }
        double flips = rateYawMoves > 1 ? rateYawFlips / (double) (rateYawMoves - 1) : 0.0;
        boolean computed = rateYawMax >= setting("rateJump", 30.0);
        double quanta = quantum > 0.0 ? Math.abs(rateStep) / quantum : 0.0;
        if (tracing()) {
            trace(dev.prisma.ac.gui.Lang.t("&7baritone D pitch a passo costante ", "&7baritone D pitch at constant step ") + length
                    + " tick " + MathUtil.round(quanta, 1) + dev.prisma.ac.gui.Lang.t(" quanti, inversioni yaw ", " quanta, yaw reversals ")
                    + Math.round(flips * 100) + "% max " + MathUtil.round(rateYawMax, 1)
                    + (computed ? dev.prisma.ac.gui.Lang.t(" &ccalcolato", " &ccomputed") : ""));
        }
        if (!computed) {
            return;
        }
        long now = Clock.millis();
        if (rateScoreAt != Long.MIN_VALUE) {
            clean(3, (now - rateScoreAt) / 1000.0 * setting("rateDecay", 0.02));
        }
        rateScoreAt = now;
        suspicious(3, setting("rateBuffer", 2.0), dev.prisma.ac.gui.Lang.t("D: pitch a velocit\u00e0 costante (", "D: pitch at constant speed (")
                + length + dev.prisma.ac.gui.Lang.t(" tick a ", " ticks at ") + MathUtil.round(Math.abs(rateStep), 3)
                + dev.prisma.ac.gui.Lang.t("\u00b0/tick) con uno scatto dello yaw di ", "\u00b0/tick) with a yaw snap of ")
                + MathUtil.round(rateYawMax, 1) + "\u00b0");
    }

    /**
     * The (horizontal) block center at a distance between minDist and maxDist
     * from the origin whose direction is closest to the yaw:
     * {signed offset in degrees, bx, bz}, or null if there is none.
     */
    static double[] nearestCenter(double ox, double oz, float yaw, double minDist, double maxDist) {
        double best = Double.MAX_VALUE;
        double[] out = null;
        int baseX = (int) Math.floor(ox);
        int baseZ = (int) Math.floor(oz);
        int reach = (int) Math.ceil(maxDist) + 1;
        for (int bx = baseX - reach; bx <= baseX + reach; bx++) {
            for (int bz = baseZ - reach; bz <= baseZ + reach; bz++) {
                double dx = bx + 0.5 - ox;
                double dz = bz + 0.5 - oz;
                double distance = Math.sqrt(dx * dx + dz * dz);
                if (distance < minDist || distance > maxDist) {
                    continue;
                }
                double offset = wrap(yaw - Math.toDegrees(Math.atan2(-dx, dz)));
                if (Math.abs(offset) < best) {
                    best = Math.abs(offset);
                    out = new double[]{offset, bx, bz};
                }
            }
        }
        return out;
    }

    // =====================================================================
    //  scores, tolerances, guards
    // =====================================================================

    private void suspicious(int signal, double limit, String info) {
        score[signal] += 1.0;
        if (tracing()) {
            trace("&7baritone " + (char) ('A' + signal) + dev.prisma.ac.gui.Lang.t(" punteggio ", " score ") + MathUtil.round(score[signal], 2) + "/"
                    + limit);
        }
        if (score[signal] > limit) {
            score[signal] = 0.0;
            fail(info);
        }
    }

    private void clean(int signal, double decay) {
        score[signal] = Math.max(0.0, score[signal] - decay);
    }

    /** Half a quantum (plus the margin), or the maximum possible if the sensitivity is unknown. */
    private double exactTolerance(double quantum) {
        return quantum > 0.0 ? quantum * 0.5 + SLACK : setting("pitchTolerance", 0.32);
    }

    /** Baritone's random offset (randomLooking113) plus half a quantum. */
    private double looseTolerance(double quantum) {
        return setting("yawTolerance", 1.2) + (quantum > 0.0 ? quantum * 0.5 : 0.3);
    }

    /**
     * For the bench only: receives the debug lines when the plugin
     * is not there. In production it stays null.
     */
    public static volatile java.util.function.Consumer<String> testTrace;

    private boolean tracing() {
        return data.isDebug() || testTrace != null;
    }

    private void trace(String message) {
        data.debug(message);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept(message);
        }
    }

    private boolean commonJudgeable() {
        // Bedrock via Floodgate: touch and aim assist, view not from a mouse.
        return data.getUuid().getMostSignificantBits() != 0L
                && !data.recentlyTeleported() && !data.isInVehicle()
                && !data.isGliding() && !data.isGlidingPacket() && !data.isInLiquid()
                && !data.isSpectator() && !data.getContext().creative;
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
}
