package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - HitFlick (0.12.1): the view turned off the target before a hit and back onto it in ONE tick, the tick of
 * the hit, to change the direction of the knockback.
 *
 * <h3>Why it works</h3>
 * The base knockback of a hit (0.4, {@code LivingEntity.hurtServer}) follows the positions, from the attacker to the
 * target. The EXTRA knockback ({@code Player.causeExtraKnockback}: a sprint hit, the Knockback enchantment, the
 * attack_knockback attribute) pushes the target along the attacker's server-side yaw. The server processes the attack
 * packet BEFORE the movement packet of the same tick (vanilla sends the clicks first, then the movement), so the yaw
 * it uses is the one of the PREVIOUS tick. The vanilla crosshair, instead, uses the rotation of the hit tick. A client
 * that turns D degrees away and comes back in the tick of the hit gets a hit that is valid for the raycast (the hit
 * tick's rotation is on the target: {@code hitbox} accepts it) and an extra knockback rotated by D. Without a sprint
 * hit or Knockback there is no extra push and the flick changes nothing, but the shape is the same: it is judged anyway.
 *
 * <h3>What is flagged</h3>
 * Yaw only (the knockback follows the yaw: a client is free to move the pitch to look less exact). The yaw turns are
 * summed per client tick (tick end, 1.21.2+; on 1.9 - 1.21.1 clients their movement packet, and a window that may
 * merge ticks standing still counts like a forced turn). With {@code v} the turn of the tick before the turn away (the movement
 * the player already had), the turn away lasting {@code j} ticks (1 = a single flick, 2..{@code maxFlickTicks} = a
 * "smoothed" turn that accelerates and brakes) and {@code b} the turn of the hit tick:
 * <ul>
 *   <li>the turn away, measured against {@code v}, is at least {@code minFlick} degrees, and every tick of it goes
 *       the same way;</li>
 *   <li>the way back is ONE tick, the hit tick, and lands where the view was going: what is left,
 *       {@code |turn away + (b - v)|}, is below {@code maxRest} degrees and below 20% of the turn;</li>
 *   <li>{@code |v|} below 30% of the turn (a shaking mouse alternates big turns every tick);</li>
 *   <li>no hit during the turn away.</li>
 * </ul>
 * A slow way back is useless to the cheat (the hit would leave with the view almost back, the knockback turned only by
 * the last step), so it is not looked for. {@code silentaura} is the opposite shape (snap ONTO the target with the hit)
 * and, on purpose, does not judge a hit in the return tick: that is exactly this case.
 *
 * <h3>Turn away of any shape (AI aim)</h3>
 * A client can turn away with a human-looking aim (LiquidBounce's AI AngleSmooth: accelerates, brakes, arrives over
 * 4-12 ticks while the view keeps tracking), which the shape above cannot follow. The second rule looks at the target
 * instead of the turns: with {@code o} = yaw minus the direction of the target the client was showing (its interpolated
 * position, from the player's position of that tick), judged one tick after the hit:
 * <ul>
 *   <li>in the tick before the hit {@code |o|} is at least {@code minFlick} and 10 degrees beyond the half width of the
 *       box (there the smaller of {@code o} from the player's position before that tick's step, the eye the hand
 *       aimed from, and after it), and within the {@code offsetTicks} ticks before it the view was on the target
 *       ({@code |o|} within {@code onTarget} or the half width), with no hit in between;</li>
 *   <li>the way back is all in the hit tick: in the tick before, {@code o} moved towards the target by at most
 *       {@code maxSpread} of {@code |o|}, and in the tick after it moves by at most {@code maxSpread} of {@code |o|}.</li>
 * </ul>
 * A hand cannot do the second point: the fastest flick of 20+ degrees lasts about 100 ms, so it spreads over two or
 * three ticks and at least 10-15% of it falls in the tick before or after the hit. A cheat restores the rotation in one
 * go, so its way back has nothing before and nothing after. Measuring {@code o} instead of the turns removes the
 * target's own motion. Only hits on the target of the previous hits (the history of its positions is needed); a hit
 * counted by the first rule is not counted again.
 *
 * The same flick done inside ONE tick (fake rotation, hit, real rotation) is {@code multirotation}'s.
 * Each case raises the score by 1, each clean hit lowers it by {@code reward}; it flags above {@code maxBuffer}.
 * Not judged: teleports and rotations imposed by the server, vehicles, cinematic camera, Bedrock, 1.8 clients,
 * hits on crystals (crystal PvP looks down and back up) and on vehicles.
 */
public final class HitFlickCheck extends Check {

    /** Longest turn away that can be judged, in ticks. */
    private static final int MAX_TICKS = 5;
    /** Ticks kept: 0 = the tick just closed (hit), 1..j = the turn away, j+1 = the tick before it. */
    private static final int HISTORY = MAX_TICKS + 2;
    /** Second rule: longest wait between being on the target and the hit, in ticks. */
    private static final int MAX_OFFSET_TICKS = 16;
    /** Second rule, ticks kept: 0 = the tick after the hit, 1 = the hit, 2 = the tick before, then the wait. */
    private static final int OFFSET_HISTORY = MAX_OFFSET_TICKS + 3;

    private final float[] tickYaw = new float[HISTORY];
    private final boolean[] tickAttack = new boolean[HISTORY];
    private final boolean[] tickExcused = new boolean[HISTORY];
    private int ticks;
    private float yawThisTick;
    private boolean attackedThisTick;
    private boolean excusedThisTick;
    private double score;

    /** Second rule: yaw minus the direction of the tracked target per tick (NaN = unknown), its half width, the hits. */
    private final double[] offset = new double[OFFSET_HISTORY];
    private final double[] halfWidth = new double[OFFSET_HISTORY];
    private final boolean[] offsetAttack = new boolean[OFFSET_HISTORY];
    private final boolean[] offsetExcused = new boolean[OFFSET_HISTORY];
    /** True when the hit of that tick is already counted (by the first rule). */
    private final boolean[] offsetCounted = new boolean[OFFSET_HISTORY];
    private int trackedId = Integer.MIN_VALUE;
    private int attackedIdThisTick = Integer.MIN_VALUE;
    /** Second rule: the same offset and half width from where the player stood when the tick began (NaN = unknown). */
    private final double[] startOffset = new double[OFFSET_HISTORY];
    private final double[] startHalfWidth = new double[OFFSET_HISTORY];
    /** The player's position at the end of the last tick, where the next one begins (NaN = unknown). */
    private double startX = Double.NaN;
    private double startZ = Double.NaN;

    public HitFlickCheck(PlayerData data) {
        super(data, "Combat", "hitflick");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        yawThisTick += update.getDeltaYaw();
        if (data.viewTurnedByServer() || data.recentlyTeleported()) {
            excusedThisTick = true;
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.ATTACK) {
            int target = signal.getValue();
            if (!data.getAutoCrystalCheck().isCrystal(target) && !data.getVehicleOneHitCheck().isVehicle(target)) {
                attackedThisTick = true;
                attackedIdThisTick = target;
            }
        } else if (signal.getType() == PacketSignal.Type.TICK_END) {
            endTick();
        } else if (signal.getType() == PacketSignal.Type.PACKET_TICK) {
            // 1.9 - 1.21.1: a window that may hold ticks standing still loses the shape in time, like a forced turn
            if (signal.getValue() == 0) {
                excusedThisTick = true;
            }
            endTick();
        }
    }

    private void endTick() {
        System.arraycopy(tickYaw, 0, tickYaw, 1, HISTORY - 1);
        System.arraycopy(tickAttack, 0, tickAttack, 1, HISTORY - 1);
        System.arraycopy(tickExcused, 0, tickExcused, 1, HISTORY - 1);
        tickYaw[0] = yawThisTick;
        tickAttack[0] = attackedThisTick;
        tickExcused[0] = excusedThisTick || data.isInVehicle() || data.getCinematic().isCinematic();
        recordOffset();
        yawThisTick = 0.0f;
        attackedThisTick = false;
        attackedIdThisTick = Integer.MIN_VALUE;
        excusedThisTick = false;
        if (ticks < HISTORY) {
            ticks++;
        }
        if (judgeable()) {
            judgeOffset();
        }
        if (!tickAttack[0] || tickExcused[0] || !judgeable()) {
            return;
        }
        int maxTicks = (int) Math.max(1, Math.min(MAX_TICKS, setting("maxFlickTicks", 3.0)));
        double minFlick = setting("minFlick", 20.0);
        double maxRest = setting("maxRest", 3.0);
        // a smoothed turn must come back more exactly: a hand flicking back onto the target misses by 2-4 degrees
        double smoothRest = setting("smoothRest", 1.5);
        double[] flick = null;
        for (int j = 1; j <= maxTicks && j + 1 < ticks; j++) {
            if (tickAttack[j] || tickExcused[j] || tickExcused[j + 1]) {
                break; // a hit or a forced rotation inside the turn away: nothing longer can be judged
            }
            flick = flick(tickYaw, j, minFlick, j == 1 ? maxRest : smoothRest);
            if (flick != null) {
                break;
            }
        }
        if (flick == null) {
            score = Math.max(0.0, score - setting("reward", 0.01));
            return;
        }
        offsetCounted[0] = true;
        // a turn away over several ticks is what a human glancing aside and flicking back looks like: it weighs less
        score += flick[2] > 1 ? setting("smoothWeight", 0.5) : 1.0;
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept("case " + Math.round(flick[0]) + " in " + (int) flick[2] + " rest " + MathUtil.round(flick[1], 2));
        }
        data.debug(dev.prisma.ac.gui.Lang.t("&7hitflick yaw girato di ", "&7hitflick yaw turned ") + Math.round(flick[0])
                + dev.prisma.ac.gui.Lang.t(" gradi in ", " degrees in ") + (int) flick[2]
                + dev.prisma.ac.gui.Lang.t(" tick e tornato sul colpo, punteggio ", " ticks and back on the hit, score ")
                + MathUtil.round(score, 2));
        if (score > setting("maxBuffer", 2.0)) {
            score = 0.0;
            fail(dev.prisma.ac.gui.Lang.t("yaw girato di ", "yaw turned ") + Math.round(flick[0])
                    + dev.prisma.ac.gui.Lang.t(" gradi in ", " degrees in ") + (int) flick[2]
                    + dev.prisma.ac.gui.Lang.t(" tick prima del colpo e tornato in un tick sul colpo (resto ",
                    " ticks before the hit and back in one tick on the hit (remainder ")
                    + MathUtil.round(flick[1], 2) + dev.prisma.ac.gui.Lang.t(" gradi): knockback deviato",
                    " degrees): knockback turned"));
        }
    }

    /**
     * The flick shape on the yaw turns of consecutive ticks, or null.
     *
     * @param yaw      yaw turn per tick: [0] = the hit tick, [1..j] = the turn away ([1] = the tick right before the
     *                 hit), [j+1] = the tick before the turn away
     * @param j        ticks of the turn away
     * @return {turn away in degrees, remainder after the way back, j}
     */
    public static double[] flick(float[] yaw, int j, double minFlick, double maxRest) {
        if (j < 1 || j + 1 >= yaw.length) {
            return null;
        }
        double v = yaw[j + 1];
        double away = 0.0;
        for (int i = 1; i <= j; i++) {
            away += yaw[i] - v;
        }
        double size = Math.abs(away);
        if (size < minFlick) {
            return null;
        }
        double slack = Math.max(1.0, size * 0.1);
        for (int i = 1; i <= j; i++) {
            if ((yaw[i] - v) * Math.signum(away) < -slack) {
                return null; // the turn away goes back and forth: not one movement
            }
        }
        double back = yaw[0] - v;
        double rest = Math.abs(away + back);
        if (back * away >= 0.0 || Math.abs(back) < size * 0.6 || rest > Math.min(maxRest, size * 0.2)
                || Math.abs(v) > size * 0.3) {
            return null;
        }
        return new double[]{size, rest, j};
    }

    /**
     * Second rule, per tick: the yaw sent minus the direction of the tracked target as the client was showing it
     * (the interpolated position of the start of the tick, before this tick's step), from the player's position after
     * the step and from the one before it.
     * The tracked target is the one of the last hit: a hit on another entity starts a new history.
     */
    private void recordOffset() {
        double fromX = startX;
        double fromZ = startZ;
        startX = data.getLastX();
        startZ = data.getLastZ();
        System.arraycopy(offset, 0, offset, 1, OFFSET_HISTORY - 1);
        System.arraycopy(startOffset, 0, startOffset, 1, OFFSET_HISTORY - 1);
        System.arraycopy(halfWidth, 0, halfWidth, 1, OFFSET_HISTORY - 1);
        System.arraycopy(startHalfWidth, 0, startHalfWidth, 1, OFFSET_HISTORY - 1);
        System.arraycopy(offsetAttack, 0, offsetAttack, 1, OFFSET_HISTORY - 1);
        System.arraycopy(offsetExcused, 0, offsetExcused, 1, OFFSET_HISTORY - 1);
        System.arraycopy(offsetCounted, 0, offsetCounted, 1, OFFSET_HISTORY - 1);
        if (attackedIdThisTick != Integer.MIN_VALUE && attackedIdThisTick != trackedId) {
            trackedId = attackedIdThisTick;
            java.util.Arrays.fill(offset, Double.NaN); // the ticks before were about another entity
            java.util.Arrays.fill(startOffset, Double.NaN);
        }
        offsetAttack[0] = attackedThisTick;
        offsetExcused[0] = tickExcused[0];
        offsetCounted[0] = false;
        offset[0] = Double.NaN;
        startOffset[0] = Double.NaN;
        ClientEntityView view = data.getEntityView();
        double[] shown = trackedId == Integer.MIN_VALUE || !view.isAcking() || !data.isTickViewSettled() ? null
                : view.displayCenter(trackedId);
        double[] dims = shown == null ? null : view.boxDims(trackedId);
        if (dims == null) {
            return;
        }
        putOffset(offset, halfWidth, shown, dims[0], data.getLastX(), data.getLastZ());
        if (!Double.isNaN(fromX)) {
            putOffset(startOffset, startHalfWidth, shown, dims[0], fromX, fromZ);
        }
    }

    /** The yaw minus the direction of {@code shown} seen from (x, z), and the half width of the box, into slot 0. */
    private void putOffset(double[] off, double[] half, double[] shown, double width, double x, double z) {
        double dx = shown[0] - x;
        double dz = shown[2] - z;
        double distance = Math.sqrt(dx * dx + dz * dz);
        if (distance < 0.5) {
            return; // inside or against the box: the direction means nothing
        }
        double bearing = Math.toDegrees(Math.atan2(-dx, dz));
        off[0] = MathUtil.wrapDegrees((float) (data.getRotation().getX() - bearing));
        half[0] = Math.toDegrees(Math.atan2(width / 2.0, distance));
    }

    /** Second rule, one tick after the hit: [0] = the tick after, [1] = the hit, [2] = the tick before, [3] = before it. */
    private void judgeOffset() {
        if (!offsetAttack[1] || offsetCounted[1] || Double.isNaN(offset[0]) || Double.isNaN(offset[1])
                || Double.isNaN(offset[2]) || Double.isNaN(offset[3])
                || offsetExcused[0] || offsetExcused[1] || offsetExcused[2]) {
            return;
        }
        // The tick before the hit: the smaller of the offsets from the eye before that tick's step (where the hand
        // aimed from) and after it. At close range a sideways step turns the direction of the target with no turn of
        // the hand: 0.28 blocks at 1 block is about 15 degrees.
        double before = offset[2];
        double beforeHalf = halfWidth[2];
        if (!Double.isNaN(startOffset[2]) && Math.abs(startOffset[2]) < Math.abs(before)) {
            before = startOffset[2];
            beforeHalf = startHalfWidth[2];
        }
        double off = Math.abs(before);
        if (off < setting("minFlick", 20.0) || off < beforeHalf + 10.0) {
            return;
        }
        int maxTicks = (int) Math.max(2, Math.min(MAX_OFFSET_TICKS, setting("offsetTicks", 12.0)));
        double onTarget = setting("onTarget", 10.0);
        int on = -1;
        for (int t = 3; t < 3 + maxTicks && t < OFFSET_HISTORY; t++) {
            if (offsetAttack[t] || offsetExcused[t] || Double.isNaN(offset[t])) {
                break; // a hit, a forced rotation or an unknown tick: nothing older can be judged
            }
            if (Math.abs(offset[t]) <= Math.max(onTarget, halfWidth[t])) {
                on = t;
                break;
            }
        }
        if (on < 0) {
            return; // not on the target before the turn away: a snap onto it, not a flick away and back
        }
        double spread = setting("maxSpread", 0.1);
        double toward = Math.signum(before) * MathUtil.wrapDegrees((float) (offset[3] - before)) / off;
        double tail = Math.abs(MathUtil.wrapDegrees((float) (offset[0] - offset[1]))) / off;
        if (toward > spread || tail > spread) {
            return; // part of the way back before or after the hit: a hand's flick
        }
        offsetCounted[1] = true;
        score += 1.0;
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept("offset " + Math.round(off) + " in " + (on - 2) + " toward " + MathUtil.round(toward, 2)
                    + " tail " + MathUtil.round(tail, 2));
        }
        data.debug(dev.prisma.ac.gui.Lang.t("&7hitflick yaw fuori dal bersaglio di ", "&7hitflick yaw off the target by ")
                + Math.round(off) + dev.prisma.ac.gui.Lang.t(" gradi prima del colpo, ritorno in un tick, punteggio ",
                " degrees before the hit, back in one tick, score ") + MathUtil.round(score, 2));
        if (score > setting("maxBuffer", 2.0)) {
            score = 0.0;
            fail(dev.prisma.ac.gui.Lang.t("yaw fuori dal bersaglio di ", "yaw off the target by ") + Math.round(off)
                    + dev.prisma.ac.gui.Lang.t(" gradi nel tick prima del colpo, girato via in ",
                    " degrees in the tick before the hit, turned away over ") + (on - 2)
                    + dev.prisma.ac.gui.Lang.t(" tick e tornato tutto nel tick del colpo: knockback deviato",
                    " ticks and back entirely in the hit tick: knockback turned"));
        }
    }

    /** Bench only: receives every case (also those below the alert). In production it stays null. */
    public static volatile java.util.function.Consumer<String> testTrace;

    private boolean judgeable() {
        return isEnabled() && data.hasTickClock() && !data.isBedrockClient() && !data.isLegacyCombatClient();
    }
}
