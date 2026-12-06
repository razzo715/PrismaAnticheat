package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

import java.util.List;

/**
 * CHECK 20 - Reach.
 *
 * In Minecraft the attack reach is 3 blocks from the eye to the target's
 * hitbox. Reach extends it.
 *
 * <h3>A - the coarse distance (main thread)</h3>
 * The distance the server measures is not the one the client saw. Between the
 * moment the player clicked and the moment the packet
 * arrives, the target has moved. A takes the <b>minimum</b> distance among the
 * last known positions of the target and stays generous (3.5 blocks): it catches
 * blatant reach and touches no honest player.
 *
 * <h3>B - the hitbox the client was showing (v9.3)</h3>
 * With transactions (the same engine as triggerbot and backtrack, see
 * {@link ClientEntityView}) we know where the client was DRAWING the target in the
 * tick of the hit: 11 candidate positions, and the real one is always among them
 * (0 errors on the benches). The vanilla client hits only if the ray from the
 * view enters the hitbox within reach, so the distance from the eye
 * to the hitbox (the nearest point, whatever the direction) cannot
 * exceed it. B looks at the nearest candidate: if even that one is beyond
 * reach, the hit was not possible. Margin 0.03 (0.065 for 1.8).
 *
 * It works on 1.21.2+ clients (real tick end) and on 1.8 clients that
 * join through ViaVersion: 1.8 sends a movement on EVERY tick, which acts as the
 * tick end. For 1.8 the hitbox grows by 0.1 (collisionBorderSize,
 * as the 1.8 client does in the ray) and the reach is a fixed 3.0. On 1.9 - 1.21.1
 * clients the movement packet closes the tick (PACKET_TICK): B judges only the
 * windows that are surely one tick, with the replica back in step for 3 ticks.
 *
 * The "light" reach of ghost clients (3.1-3.3, for example Raven, always
 * on) is entirely below A's threshold: that is why B is needed.
 *
 * For 1.8 clients the enlarged hitbox is also judged here (the hitbox check
 * alone stays silent without the tick end): see {@link #judgeLegacyHitbox}.
 */
public final class ReachCheck extends Check {

    private static final int NONE = Integer.MIN_VALUE;

    // ---- B: tick in progress (Netty thread) ----
    private int attackedThisTick = NONE;
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private boolean sneaking;
    private long ticks;
    private long lastSneakChangeTick = -1000L;
    private double bufferB;

    // ---- statistics ----
    private volatile int judgedB;
    private volatile int failedB;
    private volatile double worstB = Double.NEGATIVE_INFINITY;

    public ReachCheck(PlayerData data) {
        super(data, "Combat", "reach");
    }

    @Override
    public void onAttackContext(AttackInfo info) {
        if (!isEnabled()) {
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle()) {
            return;
        }
        // Beyond this ping the coarse compensation no longer holds: better
        // to say nothing than to say something wrong.
        if (info.getPing() > setting("maxPing", 400.0)) {
            return;
        }

        // 0.12: maxDistance applies to the 3-block reach; with an item that
        // reaches further (spear: 4.5 and hitbox enlarged by 0.125) it
        // grows by that much. Before, the spear was not judged at all in B
        // and here an honest spear hit at 4 blocks triggered A.
        double[] reach = reachNow();
        double max = setting("maxDistance", 3.5) + Math.max(0.0, reach[0] - 3.0) + reach[1];
        if (info.getDistance() > max) {
            increaseBuffer(1.0, setting("maxBuffer", 4.0),
                    "A: dist=" + MathUtil.round(info.getDistance(), 3)
                            + " max=" + max + " ping=" + info.getPing());
        } else {
            decreaseBuffer(1.0);
        }
    }

    // =====================================================================
    //  B (Netty thread)
    // =====================================================================

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                if (attackedThisTick == NONE) {
                    attackedThisTick = signal.getValue();
                }
                break;
            case SNEAK_STATE: {
                boolean now = signal.getValue() == 1;
                if (now != sneaking) {
                    sneaking = now;
                    lastSneakChangeTick = ticks;
                }
                break;
            }
            case MOVE:
                // The hit starts from the position at the START of the tick.
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
            case LEGACY_TICK:
            case PACKET_TICK:
                try {
                    if (signal.getType() != PacketSignal.Type.PACKET_TICK || data.isTickViewSettled()) {
                        endTick(signal.getType() == PacketSignal.Type.LEGACY_TICK);
                    }
                } finally {
                    attackedThisTick = NONE;
                    moveSeen = false;
                    ticks++;
                }
                break;
            default:
                break;
        }
    }

    private void endTick(boolean legacy) {
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        boolean packetSneak = data.getContext().packetSneaking;
        if (packetSneak != sneaking) {
            sneaking = packetSneak;
            lastSneakChangeTick = ticks;
        }
        int target = attackedThisTick;
        if (target == NONE || !isEnabled()) {
            return;
        }
        ClientEntityView view = data.getEntityView();
        if (!view.isAcking() || !judgeable()) {
            return;
        }
        List<double[]> boxes = view.candidates().get(target);
        if (boxes == null || boxes.isEmpty()) {
            return;
        }
        MovementContext c = data.getContext();
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        double range;
        double grow;
        double margin = setting("marginB", 0.03);
        double[] eyes;
        boolean sneakDoubt = ticks - lastSneakChangeTick <= 3;
        if (legacy) {
            // 1.8 client: reach 3.0, hitbox enlarged by 0.1, eyes at 1.62
            // (1.54 crouching), positions in 1/32 of a block.
            range = 3.0;
            grow = 0.1;
            // 1.8 positions are in 1/32 of a block: if ViaRewind
            // keeps the remainder of the relative movements, up to 1/32 on one axis.
            margin += 0.035;
            // No SCALE attribute on 1.8: the client always sees 0.6 x 1.8.
            List<double[]> atLeast = new java.util.ArrayList<>(boxes.size());
            for (double[] b : boxes) {
                atLeast.add(legacyBox(b));
            }
            boxes = atLeast;
            // no crawling on 1.8 (the pose came with 1.14): its eyes stay at 1.62 / 1.54 whatever
            // pose the server gives it
            eyes = sneakDoubt ? new double[]{1.62, 1.54} : new double[]{sneaking ? 1.54 : 1.62};
        } else {
            // 0.12: the reach the server accepts with the item in hand
            // (spear 4.5, hitbox enlarged by 0.125), no longer "do not judge"
            double[] reach = reachNow();
            range = reach[0];
            grow = reach[1];
            // crawling the eyes are at 0.4, near a pose change both poses (CrawlPose)
            eyes = CrawlPose.eyes(data, sneakDoubt ? new double[]{1.62 * scale, 1.27 * scale}
                    : new double[]{(sneaking ? 1.27 : 1.62) * scale}, scale);
        }
        double best = Double.MAX_VALUE;
        for (double eye : eyes) {
            double oy = eyeY + eye;
            for (double[] b : boxes) {
                best = Math.min(best, distanceToBox(eyeX, oy, eyeZ, b, grow));
            }
        }
        if (legacy) {
            judgeLegacyHitbox(boxes, eyes, range);
        }
        double excess = best - (range + margin);
        judgedB++;
        worstB = Math.max(worstB, excess);
        if (excess > 0.0) {
            failedB++;
            bufferB += 1.0 + Math.min(1.0, excess * 5.0);
            String info = dev.prisma.ac.gui.Lang.t("B: colpo a ", "B: hit at ") + MathUtil.round(best, 3)
                    + dev.prisma.ac.gui.Lang.t(" blocchi dalla hitbox mostrata dal client (portata ", " blocks from the hitbox shown by the client (reach ") + MathUtil.round(range, 2)
                    + (legacy ? ", client 1.8" : grow > 0.0 ? dev.prisma.ac.gui.Lang.t(", portata dell'oggetto in mano", ", reach of the held item") : "") + ")";
            data.debug("&7reach buffer B: " + MathUtil.round(bufferB, 2) + " " + info);
            if (bufferB > setting("maxBufferB", 3.0)) {
                bufferB = 0.0;
                fail(info);
            }
        } else {
            bufferB = Math.max(0.0, bufferB - setting("rewardB", 0.1));
        }
    }

    /**
     * v9.3: enlarged hitbox on 1.8 clients (for 1.21.2+ clients there is already
     * the hitbox check). The 1.8 client's ray enters the hitbox enlarged
     * by 0.1 (collisionBorderSize): how much THIS tick's view misses it,
     * over all the positions the client could show. The verdict belongs to the
     * hitbox check (A: beyond maxMiss; B: too many hits "just outside").
     */
    private void judgeLegacyHitbox(List<double[]> boxes, double[] eyes, double range) {
        dev.prisma.ac.math.Vec2f rotation = data.getRotation();
        double[] look = HitboxMath.look(rotation.getX(), rotation.getY());
        double miss = Double.MAX_VALUE;
        double exact = Double.MAX_VALUE;
        for (double eye : eyes) {
            double oy = eyeY + eye;
            for (double[] b : boxes) {
                // 0.1 of the 1.8 border, plus 0.03 for the positions in 1/32
                miss = Math.min(miss, HitboxMath.miss(eyeX, oy, eyeZ, look[0], look[1], look[2], b,
                        0.13, range + 0.13));
                exact = Math.min(exact, HitboxMath.miss(eyeX, oy, eyeZ, look[0], look[1], look[2], b,
                        0.1, range + 0.1));
            }
        }
        if (miss == Double.MAX_VALUE) {
            return;
        }
        data.getHitboxCheck().judge(miss, exact);
    }

    private boolean judgeable() {
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.isGliding() || data.isSpectator()) {
            return false;
        }
        MovementContext c = data.getContext();
        long now = dev.prisma.ac.util.Clock.millis();
        // crawling is not a low pose: judged, with the eyes at 0.4 (CrawlPose)
        return !(c.creative || c.riptiding || c.lowPose || now - c.lastVehicleAt < 1500L);
    }

    /**
     * 0.12: {reach, hitbox margin} that the server accepts now:
     * the attribute (3 blocks) or the item in hand if it has its own (spear:
     * 4.5 and 0.125), the maximum over the last ping + 300 ms.
     */
    private double[] reachNow() {
        MovementContext c = data.getContext();
        double base = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        if (c.itemReach <= 0.0) {
            return new double[]{base, 0.0};
        }
        return new double[]{Math.max(base, c.itemReach), c.itemReachMargin};
    }

    /** Hitbox at least 0.6 x 1.8 (the one 1.8 draws), with the same base and the same center. */
    private static double[] legacyBox(double[] b) {
        double cx = (b[0] + b[3]) / 2.0;
        double cz = (b[2] + b[5]) / 2.0;
        double half = Math.max(0.3, (b[3] - b[0]) / 2.0);
        double height = Math.max(1.8, b[4] - b[1]);
        return new double[]{cx - half, b[1], cz - half, cx + half, b[1] + height, cz + half};
    }

    /** Distance from the point to the box (enlarged by {@code grow}); 0 if inside. */
    static double distanceToBox(double x, double y, double z, double[] b, double grow) {
        double dx = Math.max(Math.max(b[0] - grow - x, 0.0), x - (b[3] + grow));
        double dy = Math.max(Math.max(b[1] - grow - y, 0.0), y - (b[4] + grow));
        double dz = Math.max(Math.max(b[2] - grow - z, 0.0), z - (b[5] + grow));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** {hits judged by B, beyond reach}. */
    public int[] getStatsB() {
        return new int[]{judgedB, failedB};
    }

    /** For the bench: the worst excess seen by B. */
    public double getWorstB() {
        return worstB;
    }
}
