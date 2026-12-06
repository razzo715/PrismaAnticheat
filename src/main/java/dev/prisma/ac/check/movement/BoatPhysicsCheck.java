package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.BoatPhysics;
import dev.prisma.ac.physics.CollisionSnapshot;

/**
 * the exact engine for a boat steered by its rider ({@link BoatPhysics}), as a check.
 *
 * <p>The boat is moved by the client driving it. {@code boatfly} looks at it in the air only, {@code mountspeed}
 * at horses and camels: on the ground, on ice and on still water nobody looked at how fast a boat goes. Here
 * every VEHICLE_MOVE is one boat tick, redone by the engine from the previous position: the boat has to be
 * where its own physics takes it, with any of the five thrusts the keys can give.
 *
 * <h3>Who knows what</h3>
 * The engine knows the blocks and nothing else. This class tells it when not to judge:
 * <ul>
 * <li>the rider is not the one steering, plays on Bedrock, or with a client that is not 1.21.11 (the only boat
 * that has been read);</li>
 * <li>the first second after mounting, a teleport, a correction of the boat from the server;</li>
 * <li>a velocity sent for the boat (bubble columns, explosions, fishing rods, plugins);</li>
 * <li>a mob, another boat or a minecart close to the boat, or a leash on it (the main thread says so);</li>
 * </ul>
 * and keeps the reason for one more tick after it ends. The blocks come from a snapshot of the boat's own
 * ({@link BoatPhysics#snapshot}), compared with its own previous one: it is never the rider's snapshot, which
 * sits somewhere else and would mix up the "changed a moment ago" marks.
 *
 * <h3>When it flags</h3>
 * A tick the engine cannot explain adds how far it landed beyond the tolerance to a sum; a tick it explains
 * takes a little off. The sum over {@code maxAdvantage} is one step of the buffer, and it takes more than
 * {@code maxBuffer} steps to flag: one strange tick, however large, never flags by itself.
 *
 * <p>New, with no recording of a real boat behind it yet: {@code alerts: 0} and {@code punishable: 0} by
 * default, and no correction.
 */
public final class BoatPhysicsCheck extends Check {

    /** 1.21.11: the only client whose boat has been read. */
    private static final int BOAT_PROTOCOL = 774;
    /** How close a mob or another boat counts (blocks, to the side and above or below). */
    private static final double ENTITY_SIDE = 2.0;
    private static final double ENTITY_UP = 1.0;
    /** How far ahead of the boat the entities are looked for at most. */
    private static final double ENTITY_AHEAD = 16.0;
    /**
     * How long after the last time something was close: the client shows the others' boats late (it slides them
     * to where the server says, over several ticks), so it can still touch one the server sees gone.
     */
    private static final long ENTITY_LATE = 600L;

    // Netty thread only
    private BoatPhysics.Tracker tracker;
    private double trackerTolerance;
    private int trackedVehicle = -1;
    private boolean held;
    private double advantage;

    /** The last VEHICLE_MOVE: position and move (x, y, z, mx, my, mz). Written by Netty, read by the main thread. */
    private volatile double[] last;
    /** The blocks around the boat. Written by the main thread, read by Netty. */
    private volatile CollisionSnapshot snapshot;
    /** The last time the main thread saw something close to the boat. */
    private volatile long disturbedAt;
    /** What the engine said of the last packet (for the bench). */
    private volatile BoatPhysics.Verdict lastVerdict;

    public BoatPhysicsCheck(PlayerData data) {
        super(data, "Movement", "boatphysics");
    }

    /** The engine's verdict on the last VEHICLE_MOVE, or null before the first one. For the bench. */
    public BoatPhysics.Verdict getLastVerdict() {
        return lastVerdict;
    }

    /** Does this rider's boat get judged at all? Both threads ask. */
    private boolean judges(MovementContext c) {
        return c.inBoat && c.vehicleControl == MovementContext.CONTROL_YES && !data.isBedrockClient()
                && data.getPhysicsProtocol() == BOAT_PROTOCOL;
    }

    // =====================================================================
    //  Main thread: what is around the boat
    // =====================================================================

    /**
     * Main thread: the box (minX, minY, minZ, maxX, maxY, maxZ) in which a mob, another boat or a minecart
     * counts as close to this rider's boat, or null when the boat is not judged (nothing to sample then). It
     * goes ahead of the boat by the ticks the client is ahead of the server.
     */
    public double[] range() {
        MovementContext c = data.getContext();
        double[] l = last;
        if (!c.inBoat) {
            last = null;
            snapshot = null;
            return null;
        }
        if (l == null || !judges(c) || !isEnabled()) {
            snapshot = null;
            return null;
        }
        int ticks = 2 + (int) Math.ceil(Math.max(0, data.getTransactionPing()) / 50.0);
        double ax = Math.max(-ENTITY_AHEAD, Math.min(ENTITY_AHEAD, l[3] * ticks));
        double ay = Math.max(-ENTITY_AHEAD, Math.min(ENTITY_AHEAD, l[4] * ticks));
        double az = Math.max(-ENTITY_AHEAD, Math.min(ENTITY_AHEAD, l[5] * ticks));
        double side = BoatPhysics.HALF_WIDTH + ENTITY_SIDE;
        return new double[]{
                l[0] + Math.min(0.0, ax) - side,
                l[1] + Math.min(0.0, ay) - ENTITY_UP,
                l[2] + Math.min(0.0, az) - side,
                l[0] + Math.max(0.0, ax) + side,
                l[1] + Math.max(0.0, ay) + BoatPhysics.HEIGHT + ENTITY_UP,
                l[2] + Math.max(0.0, az) + side};
    }

    /**
     * Main thread, once a tick, after {@link #range()} gave a box: the blocks around the boat and whether
     * something that can move it is close.
     *
     * @param source    the world's blocks (null: they could not be read, this tick has no snapshot)
     * @param disturbed a mob, another boat or a minecart in the box of {@link #range()}, or a leash on the boat
     */
    public void sample(BlockSource source, boolean disturbed) {
        long now = dev.prisma.ac.util.Clock.millis();
        if (disturbed) {
            disturbedAt = now;
        }
        double[] l = last;
        if (l == null || source == null) {
            snapshot = null;
            return;
        }
        snapshot = BoatPhysics.snapshot(source, l[0], l[1], l[2], l[3], l[4], l[5], now, snapshot);
    }

    // =====================================================================
    //  Netty thread: one packet, one boat tick
    // =====================================================================

    /** From the Netty thread: the boat's position and yaw as the client driving it sends them. */
    public void onVehicleMove(double x, double y, double z, float yaw) {
        if (!isEnabled()) {
            return;
        }
        MovementContext c = data.getContext();
        if (!c.inBoat) {
            forget();
            return;
        }
        double tolerance = setting("tolerance", 0.001); // config.yml
        if (tracker == null || tolerance != trackerTolerance) {
            tracker = new BoatPhysics.Tracker(tolerance);
            trackerTolerance = tolerance;
        }
        if (c.vehicleId != trackedVehicle || data.recentlyTeleported()) {
            // another boat, or the same one somewhere else: nothing of the old one holds
            trackedVehicle = c.vehicleId;
            tracker.reset();
            last = null;
            held = true;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        String skip = reason(c, now, hold);
        if (skip != null) {
            held = true;
        } else if (held) {
            // one more tick: what moved the boat may show in the move after the cause is gone
            held = false;
            skip = dev.prisma.ac.gui.Lang.t("subito dopo un tick saltato", "right after a skipped tick");
        }

        double[] before = last;
        // the currents and the columns of a 26.x client on 1.21.11 rules stay out of the model
        tracker.forces(!data.getExactEngine().isVfp26());
        BoatPhysics.Verdict verdict = tracker.step(x, y, z, yaw, snapshot, now, hold, skip);
        lastVerdict = verdict;
        last = before == null ? new double[]{x, y, z, 0.0, 0.0, 0.0}
                : new double[]{x, y, z, x - before[0], y - before[1], z - before[2]};

        if (!verdict.judged || verdict.warming) {
            return;
        }
        if (!verdict.flag) {
            advantage = Math.max(0.0, advantage - setting("decay", 0.002)); // config.yml
            decreaseBuffer(setting("reward", 0.01)); // config.yml
            return;
        }
        advantage += verdict.excess;
        if (advantage > setting("maxAdvantage", 0.3)) { // config.yml
            double sum = advantage;
            advantage = 0.0;
            double speed = before == null ? 0.0 : Math.hypot(x - before[0], z - before[2]);
            increaseBuffer(1.0, setting("maxBuffer", 2.0), verdict.reason // config.yml
                    + dev.prisma.ac.gui.Lang.t(" oltre=", " beyond=") + MathUtil.round(verdict.excess, 4)
                    + dev.prisma.ac.gui.Lang.t(" somma=", " sum=") + MathUtil.round(sum, 3)
                    + " v=" + MathUtil.round(speed, 3));
        }
    }

    /** Why this tick is not for the engine, or null. */
    private String reason(MovementContext c, long now, long hold) {
        if (c.vehicleControl != MovementContext.CONTROL_YES) {
            return dev.prisma.ac.gui.Lang.t("non e' lui a guidare la barca", "not the one steering the boat");
        }
        if (data.isBedrockClient()) {
            return dev.prisma.ac.gui.Lang.t("client Bedrock", "Bedrock client");
        }
        if (data.getPhysicsProtocol() != BOAT_PROTOCOL) {
            return dev.prisma.ac.gui.Lang.t("client di un'altra versione", "client of another version");
        }
        if (now - c.vehicleMountedAt < 1000L) {
            return dev.prisma.ac.gui.Lang.t("appena salito", "just mounted");
        }
        if (now - c.vehicleCorrectedAt < 1000L) {
            return dev.prisma.ac.gui.Lang.t("barca corretta dal server", "boat corrected by the server");
        }
        if (now - c.vehiclePushedAt < 1500L) {
            return dev.prisma.ac.gui.Lang.t("barca spinta dal server", "boat pushed by the server");
        }
        if (now - disturbedAt < hold + ENTITY_LATE) {
            return dev.prisma.ac.gui.Lang.t("entita' vicina alla barca", "entity close to the boat");
        }
        return null;
    }

    private void forget() {
        if (tracker != null) {
            tracker.reset();
        }
        trackedVehicle = -1;
        last = null;
        lastVerdict = null;
        held = true;
        advantage = 0.0;
    }
}
