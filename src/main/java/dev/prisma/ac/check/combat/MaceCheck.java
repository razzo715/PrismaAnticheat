package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * CHECK - Mace (v9.3): mace damage with a fake fall.
 *
 * <h3>How the mace deals damage (1.21.11, MaceItem)</h3>
 * The "smash" hit triggers if the attacker has {@code fallDistance > 1.5}
 * and is not gliding. The bonus grows with the fall: 4 per block up to 3,
 * 2 per block up to 8, then 1 per block (plus 0.5 per block per level of
 * Density), and it is multiplied by 1.5 if the hit is a critical. From 22
 * blocks it is 36 extra points: a single hit kills anyone without heavy
 * armor.
 *
 * <h3>How the server counts it</h3>
 * The server computes the fall from the movement packets
 * (ServerGamePacketListenerImpl.handleMovePlayer): every packet that GOES
 * DOWN adds the descent, every packet that GOES UP (1.21.11) or that claims
 * to be on the ground resets it. It looks neither at how much time has
 * passed nor at physics.
 *
 * <h3>The cheat</h3>
 * Before the hit the client sends fake positions: up N blocks and back
 * down (Wurst "MaceDMG": 4 stationary positions to raise the "moved too
 * quickly" limit, then +22.36 and back; Meteor "Criticals" with the mace:
 * +1.5 and back). The server sees a 22-block fall done in one tick and the
 * mace deals full damage. On the client nothing moved.
 *
 * <h3>The signal</h3>
 * Besides the mirror of the server's fall, a second, PHYSICAL one is kept
 * here: each descent counts at most as much as gravity allows starting from
 * the previous tick's velocity ({@code (v - 0.08) * 0.98}, plus the server's
 * pushes). The 22-block descent in one tick, right after a rise, counts as
 * 0.08. On the mace hit (main thread) the server's fall is compared with
 * the physical one: if the server counts more, the hit is cancelled and the
 * server's fall is brought back to the real one. Works with any client,
 * even old ones through ViaVersion.
 *
 * While gliding, with the trident, on vehicles, near pistons or right after
 * a teleport the descent counts in full (elytra in a dive fall faster than
 * gravity: mace + elytra is legitimate). A player who "walks in the air" on
 * a block (standing on a real support while claiming not to touch the
 * ground, to build up fall distance walking down stairs) is reset as if
 * they had declared the support.
 *
 * Signal C of the criticals check (positions before the hit in the same
 * tick) stops the same tricks even earlier, on 1.21.2+ clients.
 */
public final class MaceCheck extends Check {

    /** A hit that arrived (Netty), with the two falls at that moment. */
    public static final class Stamp {
        public final int targetId;
        public final long at;
        public final double legitFall;
        public final double packetFall;
        public final double worstDrop;

        Stamp(int targetId, long at, double legitFall, double packetFall, double worstDrop) {
            this.targetId = targetId;
            this.at = at;
            this.legitFall = legitFall;
            this.packetFall = packetFall;
            this.worstDrop = worstDrop;
        }
    }

    // ---- fall state (Netty thread) ----
    private double legitFall;
    private double packetFall;
    private double velY;
    /** The largest impossible descent since the last reset (blocks in one movement). */
    private double worstDrop;

    private final ConcurrentLinkedDeque<Stamp> stamps = new ConcurrentLinkedDeque<>();

    // ---- statistics ----
    private volatile int smashes;
    private volatile int fakeSmashes;
    private volatile double lastFakeServer;
    private volatile double lastFakeLegit;

    public MaceCheck(PlayerData data) {
        super(data, "Combat", "mace");
    }

    // =====================================================================
    //  Netty: the fall, movement by movement
    // =====================================================================

    @Override
    public void onMovement(MovementUpdate update) {
        MovementContext c = data.getContext();
        double dy = update.getDeltaY();
        int n = Math.max(1, Math.min(10, update.getTicks()));
        if (data.canFlyLegitimately() || c.creative || data.isSpectator()) {
            reset();
            velY = 0.0;
            return;
        }
        if (dy > 0.0) {
            // The server resets the fall on every packet that goes up.
            reset();
            velY = dy / n;
            return;
        }
        if (update.isOnGround()) {
            // ...and when the client declares the support (after counting
            // this packet's descent: the hit of the tick has already gone through).
            reset();
            velY = 0.0;
            return;
        }
        boolean exempt = exempt(c);
        if (!exempt && c.supportedByBlock && dy > -0.005
                && dev.prisma.ac.util.Clock.millis() - c.lastSupportedAt < 150L) {
            // Standing on a real block but "in the air": for the real fall it has
            // landed (the server mirror instead keeps counting).
            legitFall = 0.0;
            worstDrop = 0.0;
            velY = 0.0;
            return;
        }
        if (dy == 0.0) {
            velY = 0.0;
            return;
        }
        double drop = -dy;
        packetFall += drop;
        if (exempt) {
            legitFall += drop;
            velY = dy / n;
            return;
        }
        double g = Math.max(0.0, c.attributesKnown ? c.attrGravityMax : 0.08);
        double first = (Math.min(velY, 0.0) - g) * 0.98;
        for (PendingVelocity p : data.getPendingVelocities().recent()) {
            double candidate = p.kind == PendingVelocity.Kind.SET ? p.y : (Math.min(velY, 0.0) - g) * 0.98 + p.y;
            first = Math.min(first, candidate);
        }
        double minDy = first;
        double v = first;
        for (int i = 1; i < n; i++) {
            v = (v - g) * 0.98;
            minDy += v;
        }
        minDy -= 0.01 * n;
        double allowed = -minDy;
        double counted = Math.min(drop, allowed);
        legitFall += counted;
        if (drop > allowed + 0.05) {
            worstDrop = Math.max(worstDrop, drop);
        }
        // The velocity for the next tick cannot be faster than
        // physics: otherwise a fake jump would pave the way for the next one.
        velY = Math.max(dy, minDy) / n;
    }

    private boolean exempt(MovementContext c) {
        long now = dev.prisma.ac.util.Clock.millis();
        return data.recentlyTeleported() || data.isInVehicle() || now - c.lastVehicleAt < 1500L
                || c.riptiding || data.isGliding() || now - c.lastGlideAt < 1000L
                || now - c.lastPistonAt < 1000L || now - c.lastEntitySupportAt < 500L
                || c.fireworkUntil > now;
    }

    private void reset() {
        legitFall = 0.0;
        packetFall = 0.0;
        worstDrop = 0.0;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() != PacketSignal.Type.ATTACK) {
            return;
        }
        stamps.addLast(new Stamp(signal.getValue(), dev.prisma.ac.util.Clock.millis(),
                legitFall, packetFall, worstDrop));
        while (stamps.size() > 16) {
            stamps.pollFirst();
        }
    }

    /** Netty: after a respawn or a world change we start again from zero. */
    public void resetFall() {
        reset();
        velY = 0.0;
    }

    // =====================================================================
    //  main thread: the mace hit
    // =====================================================================

    /**
     * The hit against {@code targetId}, with the fall the server uses for
     * the mace. Consumes the stamp of the hit and the older ones.
     *
     * @return the physically possible fall if the server's one is fake
     *         (the hit must be cancelled), otherwise NaN
     */
    public double judgeSmash(int targetId, double serverFall) {
        if (serverFall <= 1.5) {
            return Double.NaN;
        }
        // Which hit is this? Not every hit that arrives produces
        // damage (target just hit, protected...), so "the oldest"
        // is not enough: we look for the one whose mirror fall equals
        // the server's, which is the same quantity counted from the
        // same packets. No match: not judged.
        Stamp stamp = null;
        long now = dev.prisma.ac.util.Clock.millis();
        double match = 0.1 + 0.03 * serverFall;
        double bestGap = Double.MAX_VALUE;
        for (Stamp s : stamps) {
            double gap = Math.abs(s.packetFall - serverFall);
            if (now - s.at <= 3000L && s.targetId == targetId && gap <= match && gap < bestGap) {
                stamp = s;
                bestGap = gap;
            }
        }
        if (stamp == null) {
            return Double.NaN;
        }
        while (!stamps.isEmpty()) {
            if (stamps.pollFirst() == stamp) {
                break;
            }
        }
        if (!isEnabled()) {
            return Double.NaN;
        }
        smashes++;
        // The stamp itself is judged: its mirror fall (equal to the
        // server's) against its physical fall, counted over the same
        // packets up to that hit.
        double tolerance = setting("tolerance", 0.25) + 0.02 * stamp.legitFall;
        if (stamp.packetFall <= stamp.legitFall + tolerance) {
            decreaseBuffer(setting("reward", 0.25));
            return Double.NaN;
        }
        fakeSmashes++;
        lastFakeServer = serverFall;
        lastFakeLegit = stamp.legitFall;
        String how = stamp.worstDrop > 0.0
                ? dev.prisma.ac.gui.Lang.t("discesa di ", "drop of ") + MathUtil.round(stamp.worstDrop, 2) + dev.prisma.ac.gui.Lang.t(" blocchi in un movimento", " blocks in one movement")
                : dev.prisma.ac.gui.Lang.t("caduta dichiarata stando su un blocco", "fall declared while standing on a block");
        increaseBuffer(1.0, setting("maxBuffer", 0.5),
                dev.prisma.ac.gui.Lang.t("colpo di mazza con una caduta di ", "mace hit with a fall of ") + MathUtil.round(serverFall, 2)
                        + dev.prisma.ac.gui.Lang.t(" blocchi, vera ", " blocks, real ") + MathUtil.round(stamp.legitFall, 2) + " (" + how + ")");
        return setting("cancel", 1.0) >= 0.5 ? stamp.legitFall : Double.NaN;
    }

    /** {smash hits judged, with the fake fall}. */
    public int[] getStats() {
        return new int[]{smashes, fakeSmashes};
    }

    public double[] getLastFake() {
        return new double[]{lastFakeServer, lastFakeLegit};
    }

    /** For the bench: the two falls at this moment. */
    public double[] currentFalls() {
        return new double[]{legitFall, packetFall};
    }

    /** For the bench: the pending stamps. */
    public List<Stamp> pendingStamps() {
        return new java.util.ArrayList<>(stamps);
    }
}
