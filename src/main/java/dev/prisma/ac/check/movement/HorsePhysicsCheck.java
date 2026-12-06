package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.CollisionSnapshot;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;
import dev.prisma.ac.physics.StriderPhysics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * the exact engine for a horse, a donkey or a mule steered by its rider ({@link HorsePhysics}), as a
 * check: the horse's counterpart of {@link BoatPhysicsCheck}.
 *
 * <p>{@code mountspeed} gives a horse a ceiling on its horizontal speed; here every VEHICLE_MOVE is one horse
 * tick, redone by the engine from the previous position: the horse has to be where its own physics takes it,
 * with the keys its rider can press and the jump its rider charged. That also covers what a ceiling does not see:
 * a jump higher or longer than the charge allows, a horse that rises or hovers, one that is not slowed by water,
 * soul sand, honey or cobwebs.
 *
 * <h3>Who knows what</h3>
 * The engine knows the blocks and the horse's values (speed, jump strength, gravity, step, effects), which the
 * main thread reads every tick and keeps for a second and a half: any of them may be the one the client had.
 * This class tells it when not to judge:
 * <ul>
 * <li>the rider is not the one steering, plays on Bedrock, or with a client that is not 1.21.11 (the only horse
 * that has been read);</li>
 * <li>the first second after mounting, a teleport, a correction of the horse from the server;</li>
 * <li>a velocity sent for the horse (explosions, fishing rods, plugins);</li>
 * <li>a mob, a boat or a minecart close to the horse, or a leash on it (the main thread says so);</li>
 * </ul>
 * and keeps the reason for one more tick after it ends.
 *
 * <h3>When it flags</h3>
 * As the boat: a tick the engine cannot explain adds how far it landed beyond the tolerance to a sum, a tick it
 * explains takes a little off, the sum over {@code maxAdvantage} is one step of the buffer and it takes more than
 * {@code maxBuffer} steps to flag.
 *
 * <p>New, with no recording of a real horse behind it yet: {@code alerts: 0} and {@code punishable: 0} by
 * default, and no correction.
 *
 * <p>{@link PigPhysicsCheck} is the same check for a pig steered with a carrot on a stick,
 * {@link StriderPhysicsCheck} for a strider steered with a warped fungus on a stick.
 */
public class HorsePhysicsCheck extends Check {

    /** 1.21.11: the only client whose horse has been read. */
    private static final int HORSE_PROTOCOL = HorsePhysics.PROTOCOL;
    /** How close a mob or a boat counts (blocks, to the side and above or below). */
    private static final double ENTITY_SIDE = 2.0;
    private static final double ENTITY_UP = 1.0;
    /** How far ahead of the horse the entities are looked for at most. */
    private static final double ENTITY_AHEAD = 16.0;
    /** As the boat's: the client shows the others late, it can still touch one the server sees gone. */
    private static final long ENTITY_LATE = 600L;
    /** How long a value of the horse may still be the client's (the spec: a second and a half). */
    private static final long MOUNT_HOLD = 1500L;

    // Netty thread only
    private HorsePhysics.Tracker tracker;
    private double trackerTolerance;
    private int trackedVehicle = -1;
    private boolean held;
    private double advantage;

    /** The last VEHICLE_MOVE: position and move (x, y, z, mx, my, mz). Written by Netty, read by the main thread. */
    private volatile double[] last;
    /** The blocks around the horse. Written by the main thread, read by Netty. */
    private volatile CollisionSnapshot snapshot;
    /** The last time the main thread saw something close to the horse. */
    private volatile long disturbedAt;
    /** The horse's values of the last second and a half. Written by the main thread, read by Netty. */
    private volatile List<HorsePhysics.Mount> mounts = Collections.emptyList();
    /** Main thread only: when each of {@link #mounts} was last seen. */
    private final List<long[]> seen = new ArrayList<>();
    private final List<HorsePhysics.Mount> seenMounts = new ArrayList<>();
    private int seenVehicle = -1;
    /** A horse jump the rider sent (Netty), for the next VEHICLE_MOVE. */
    private int jumpPower = -1;
    /** What the engine said of the last packet (for the bench). */
    private volatile HorsePhysics.Verdict lastVerdict;
    /**
     * whose check this is ({@link HorsePhysics.Tracker#HORSE}, {@link HorsePhysics.Tracker#PIG},
     * {@link HorsePhysics.Tracker#STRIDER}): its type, its engine, its reasons.
     */
    private final int kind;
    private final boolean pig;
    private final boolean strider;

    public HorsePhysicsCheck(PlayerData data) {
        this(data, "Movement", "horsephysics", HorsePhysics.Tracker.HORSE);
    }

    /** for {@link PigPhysicsCheck}, which names its check and category itself. */
    protected HorsePhysicsCheck(PlayerData data, String category, String name, boolean pig) {
        this(data, category, name, pig ? HorsePhysics.Tracker.PIG : HorsePhysics.Tracker.HORSE);
    }

    /** for the pig's and the strider's checks, which name their check and category themselves. */
    protected HorsePhysicsCheck(PlayerData data, String category, String name, int kind) {
        super(data, category, name);
        this.kind = kind;
        this.pig = kind == HorsePhysics.Tracker.PIG;
        this.strider = kind == HorsePhysics.Tracker.STRIDER;
    }

    /** The engine's verdict on the last VEHICLE_MOVE, or null before the first one. For the bench. */
    public HorsePhysics.Verdict getLastVerdict() {
        return lastVerdict;
    }

    private boolean onHorse(MovementContext c) {
        return c.vehicleId != -1 && (strider ? StriderPhysics.isStrider(c.vehicleTypeName)
                : pig ? PigPhysics.isPig(c.vehicleTypeName)
                : HorsePhysics.isHorse(c.vehicleTypeName));
    }

    /** Netty thread, before the engine: the values to try this packet ({@code sampled}: the main thread's). */
    protected List<HorsePhysics.Mount> candidates(List<HorsePhysics.Mount> sampled) {
        return sampled;
    }

    /** Netty thread, after the engine: its verdict on this packet. */
    protected void judged(HorsePhysics.Verdict verdict, double tolerance) {
    }

    /** Netty thread: the rider is on another animal, or on none. */
    protected void vehicleChanged() {
    }

    /** Does this rider's horse get judged at all? Both threads ask. */
    private boolean judges(MovementContext c) {
        return onHorse(c) && c.vehicleControl == MovementContext.CONTROL_YES && !data.isBedrockClient()
                && data.getPhysicsProtocol() == HORSE_PROTOCOL;
    }

    // =====================================================================
    //  Main thread: what is around the horse
    // =====================================================================

    /**
     * Main thread: the box (minX, minY, minZ, maxX, maxY, maxZ) in which a mob, a boat or a minecart counts as
     * close to this rider's horse, or null when the horse is not judged (nothing to sample then).
     */
    public double[] range() {
        MovementContext c = data.getContext();
        double[] l = last;
        if (!onHorse(c)) {
            last = null;
            snapshot = null;
            clearMounts();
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
        double side = HorsePhysics.MAX_HALF_WIDTH + ENTITY_SIDE;
        return new double[]{
                l[0] + Math.min(0.0, ax) - side,
                l[1] + Math.min(0.0, ay) - ENTITY_UP,
                l[2] + Math.min(0.0, az) - side,
                l[0] + Math.max(0.0, ax) + side,
                l[1] + Math.max(0.0, ay) + HorsePhysics.MAX_HEIGHT + ENTITY_UP,
                l[2] + Math.max(0.0, az) + side};
    }

    /**
     * Main thread, once a tick, after {@link #range()} gave a box: the blocks around the horse, whether something
     * that can move it is close, and the horse's values now.
     *
     * @param source    the world's blocks (null: they could not be read, this tick has no snapshot)
     * @param disturbed a mob, a boat or a minecart in the box of {@link #range()}, or a leash on the horse
     * @param now       the horse's values this tick (empty: not read)
     */
    public void sample(BlockSource source, boolean disturbed, List<HorsePhysics.Mount> now) {
        long time = dev.prisma.ac.util.Clock.millis();
        if (disturbed) {
            disturbedAt = time;
        }
        remember(now, time);
        double[] l = last;
        if (l == null || source == null) {
            snapshot = null;
            return;
        }
        snapshot = HorsePhysics.snapshot(source, l[0], l[1], l[2], l[3], l[4], l[5], time, snapshot);
    }

    /** Main thread: keeps every set of values seen in the last second and a half, the newest first. */
    private void remember(List<HorsePhysics.Mount> now, long time) {
        int vehicle = data.getContext().vehicleId;
        if (vehicle != seenVehicle) {
            seen.clear();
            seenMounts.clear();
            seenVehicle = vehicle;
        }
        if (now != null) {
            for (HorsePhysics.Mount m : now) {
                int i = seenMounts.indexOf(m);
                if (i >= 0) {
                    seenMounts.remove(i);
                    seen.remove(i);
                }
                seenMounts.add(0, m);
                seen.add(0, new long[]{time});
            }
        }
        for (int i = seen.size() - 1; i >= 0; i--) {
            if (time - seen.get(i)[0] > MOUNT_HOLD) {
                seen.remove(i);
                seenMounts.remove(i);
            }
        }
        mounts = Collections.unmodifiableList(new ArrayList<>(seenMounts));
    }

    private void clearMounts() {
        if (!seenMounts.isEmpty()) {
            seen.clear();
            seenMounts.clear();
            mounts = Collections.emptyList();
        }
        seenVehicle = -1;
    }

    // =====================================================================
    //  Netty thread: one packet, one horse tick
    // =====================================================================

    /** From the Netty thread: the rider sent a horse jump (START_JUMPING_WITH_HORSE) with this power. */
    public void onRidingJump(int power) {
        jumpPower = power;
    }

    /** From the Netty thread: the horse's position and yaw as the client steering it sends them. */
    public void onVehicleMove(double x, double y, double z, float yaw) {
        if (!isEnabled()) {
            return;
        }
        MovementContext c = data.getContext();
        if (!onHorse(c)) {
            forget();
            return;
        }
        double tolerance = setting("tolerance", 0.001); // config.yml
        if (tracker == null || tolerance != trackerTolerance) {
            tracker = new HorsePhysics.Tracker(tolerance, kind);
            trackerTolerance = tolerance;
        }
        if (c.vehicleId != trackedVehicle || data.recentlyTeleported()) {
            // another horse, or the same one somewhere else: nothing of the old one holds
            trackedVehicle = c.vehicleId;
            tracker.reset();
            last = null;
            held = true;
            vehicleChanged();
        }
        if (jumpPower >= 0) {
            tracker.jump(jumpPower);
            jumpPower = -1;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        String skip = reason(c, now, hold);
        if (skip != null) {
            held = true;
        } else if (held) {
            // one more tick: what moved the horse may show in the move after the cause is gone
            held = false;
            skip = dev.prisma.ac.gui.Lang.t("subito dopo un tick saltato", "right after a skipped tick");
        }

        double[] before = last;
        tracker.mounts(candidates(mounts));
        // the lava of the rider's world, and the currents and columns out of model for a 26.x client
        tracker.world(c.fastLava, !data.getExactEngine().isVfp26());
        HorsePhysics.Verdict verdict = tracker.step(x, y, z, yaw, c.inputKnown, c.inputForward, c.inputSideways,
                snapshot, now, hold, skip);
        judged(verdict, tolerance);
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
                    + " v=" + MathUtil.round(speed, 3)
                    + " dy=" + MathUtil.round(before == null ? 0.0 : y - before[1], 3));
        }
    }

    /** Why this tick is not for the engine, or null. */
    private String reason(MovementContext c, long now, long hold) {
        if (c.vehicleControl != MovementContext.CONTROL_YES) {
            return strider ? dev.prisma.ac.gui.Lang.t("non e' lui a guidare lo strider",
                    "not the one steering the strider")
                    : pig ? dev.prisma.ac.gui.Lang.t("non e' lui a guidare il maiale", "not the one steering the pig")
                    : dev.prisma.ac.gui.Lang.t("non e' lui a guidare il cavallo", "not the one steering the horse");
        }
        if (data.isBedrockClient()) {
            return dev.prisma.ac.gui.Lang.t("client Bedrock", "Bedrock client");
        }
        if (data.getPhysicsProtocol() != HORSE_PROTOCOL) {
            return dev.prisma.ac.gui.Lang.t("client di un'altra versione", "client of another version");
        }
        if (now - c.vehicleMountedAt < 1000L) {
            return dev.prisma.ac.gui.Lang.t("appena salito", "just mounted");
        }
        if (now - c.vehicleCorrectedAt < 1000L) {
            return strider ? dev.prisma.ac.gui.Lang.t("strider corretto dal server", "strider corrected by the server")
                    : pig ? dev.prisma.ac.gui.Lang.t("maiale corretto dal server", "pig corrected by the server")
                    : dev.prisma.ac.gui.Lang.t("cavallo corretto dal server", "horse corrected by the server");
        }
        if (now - c.vehiclePushedAt < 1500L) {
            return strider ? dev.prisma.ac.gui.Lang.t("strider spinto dal server", "strider pushed by the server")
                    : pig ? dev.prisma.ac.gui.Lang.t("maiale spinto dal server", "pig pushed by the server")
                    : dev.prisma.ac.gui.Lang.t("cavallo spinto dal server", "horse pushed by the server");
        }
        if (now - disturbedAt < hold + ENTITY_LATE) {
            return strider ? dev.prisma.ac.gui.Lang.t("entita' vicina allo strider", "entity close to the strider")
                    : pig ? dev.prisma.ac.gui.Lang.t("entita' vicina al maiale", "entity close to the pig")
                    : dev.prisma.ac.gui.Lang.t("entita' vicina al cavallo", "entity close to the horse");
        }
        return null;
    }

    private void forget() {
        if (tracker != null) {
            tracker.reset();
        }
        if (trackedVehicle != -1) {
            vehicleChanged();
        }
        trackedVehicle = -1;
        last = null;
        lastVerdict = null;
        held = true;
        advantage = 0.0;
        jumpPower = -1;
    }
}
