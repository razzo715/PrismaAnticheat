package dev.prisma.ac.data;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where a player's CLIENT sees the other players, tick by tick.
 *
 * <h3>Why it is needed</h3>
 * A triggerbot hits in the tick in which the crosshair enters the hitbox <i>as
 * the client sees it</i>. That hitbox is not where the server keeps the
 * target now: it is where the server had sent it one ping ago, and on top of
 * that the client does not move it instantly but slides it toward the new position
 * over 3 ticks (interpolation). To know in which tick the crosshair entered,
 * that exact box has to be reconstructed, with tick precision.
 *
 * <h3>How (Grim's transaction idea, rewritten)</h3>
 * <ol>
 *   <li>Every position packet sent to the client (spawn, relative
 *       movement, teleport, synchronization) is tagged with the
 *       number of the last PING sent before it on the wire.</li>
 *   <li>The client processes packets in order: when the PONG of PING
 *       k comes back, it has seen all the positions sent before k. Those sent
 *       right after k (same server tick, same flush) it has <i>almost</i>
 *       certainly seen at the same moment, but it is not guaranteed.</li>
 *   <li>The client's interpolation is simulated: at every tick end the displayed
 *       position covers 1/steps_remaining of the way toward the last one received.</li>
 * </ol>
 * Where doubt remains, several candidates are kept instead of guessing:
 * <ul>
 *   <li><b>tardo</b> (late): only the positions certainly seen;</li>
 *   <li><b>presto</b> (early): also those right after the last confirmed PING;</li>
 *   <li><b>secco</b> (snap): the last position received without interpolation, in
 *       case a client interpolates faster than vanilla;</li>
 *   <li>the destination and the second-to-last destination of <b>tardo</b>, and the two
 *       candidates at the <b>previous tick</b>: on direction reversals (strafe)
 *       with one update arriving late and the next one on time,
 *       the true position touches the reversal point that "tardo" and
 *       "presto" both overshoot.</li>
 * </ul>
 * On the bench (bancoTrigger, network up to 300 +/- 150 ms): never "outside" when
 * the client was on it, over more than 800,000 ticks with the crosshair on the hitbox.
 * Whoever uses this data must say "on the hitbox" if it is so in AT LEAST one
 * candidate, and "outside" only if it is so in ALL of them: the doubt always goes in
 * favor of the player.
 *
 * THREADING: everything from the player's Netty thread (incoming and outgoing
 * packets of the same channel run on the same event loop). The methods are
 * synchronized anyway: it costs nothing and protects against surprises.
 */
public final class ClientEntityView {

    /** Vanilla client interpolation steps for players. */
    public static final int STEPS = 3;

    /**
     * The hitbox of each player according to the server (entity id -> 9 values), written by the main thread every
     * tick through {@link #noteDimensions}:
     * <ul>
     *   <li>[0] width, [1] height, [2] since when: the HELD size. When the box shrinks (crawling, gliding,
     *       swimming) the old one stays for 1.5 s: the client sees the change half a ping later, and until then it
     *       hits the big hitbox. Most checks read these two.</li>
     *   <li>[3] width, [4] height, [5] when: the RAW size of the last sample.</li>
     *   <li>[6] since when the raw shape has not changed (width, and upright or not; crouching keeps it)
     *       and the player has been neither a spectator nor riding;
     *       [7] the last sample with the player crouched or lower (-1e12: never). For the checks that need the
     *       box to be surely the one the client draws (droppedattack).</li>
     *   <li>[8] 1 if the player can be the target of an engagement by distance, 0 if not (spectator,
     *       dead, invisible, vanished, Bedrock). An entity without an entry here (an NPC) never can.</li>
     * </ul>
     */
    public static final Map<Integer, double[]> DIMENSIONS = new ConcurrentHashMap<>();

    /** Main thread, every server tick: a player's current box size (see {@link #DIMENSIONS}). */
    public static void noteDimensions(int id, double width, double height, long nowMs) {
        noteDimensions(id, width, height, nowMs, true);
    }

    /**
     * Like {@link #noteDimensions(int, double, double, long)}; {@code steady} false (a spectator, which vanilla
     * cannot pick, or a player riding, whose replica follows the vehicle) keeps the shape "just changed".
     */
    public static void noteDimensions(int id, double width, double height, long nowMs, boolean steady) {
        noteDimensions(id, width, height, nowMs, steady, true);
    }

    /**
     * Like {@link #noteDimensions(int, double, double, long, boolean)}; {@code engageable} false: a player the
     * others do not see or do not fight (spectator, dead, invisible, vanished, Bedrock), never picked by
     * {@link #nearestToCrosshair}.
     */
    public static void noteDimensions(int id, double width, double height, long nowMs, boolean steady,
                                      boolean engageable) {
        double[] prev = DIMENSIONS.get(id);
        double heldW = width;
        double heldH = height;
        double heldAt = nowMs;
        if (prev != null && prev.length >= 3 && !(width >= prev[0] && height >= prev[1])
                && nowMs - (long) prev[2] <= 1500L) {
            heldW = Math.max(width, prev[0]);
            heldH = Math.max(height, prev[1]);
            heldAt = prev[2];
        }
        boolean full = prev != null && prev.length >= 8;
        boolean upright = height > width * 2.0;
        boolean sameShape = full && nowMs - (long) prev[5] <= 250L && Math.abs(width - prev[3]) < 1.0e-6
                && (upright && prev[4] > prev[3] * 2.0 || Math.abs(height - prev[4]) < 1.0e-6);
        double stableSince = sameShape && steady ? prev[6] : nowMs;
        // standing is 3 widths tall, crouching 2.5
        double crouchAt = height < width * 2.9 ? nowMs : full ? prev[7] : -1.0e12;
        DIMENSIONS.put(id, new double[]{heldW, heldH, heldAt, width, height, nowMs, stableSince, crouchAt,
                engageable ? 1.0 : 0.0});
    }

    /**
     * 0.12: the hitboxes of the MOBS that were hit (entity id -> {width, height,
     * timestamp ms}). Written by the main thread on the hit (WorldListener): the
     * checks against mobs (lockpoint, reaction, hitbox) need the
     * real box, a villager is not 1.8 tall. Cleaned up by age.
     */
    public static final Map<Integer, double[]> MOB_DIMENSIONS = new ConcurrentHashMap<>();

    /** The known dimensions of an entity (player or hit mob), or null. */
    public static double[] dimensionsOf(int id) {
        double[] d = DIMENSIONS.get(id);
        return d != null ? d : MOB_DIMENSIONS.get(id);
    }

    /**
     * Main thread: the box of a mob. 0.12.1: not only on the hit but also from the sampler of mobs near
     * players (PrismaPlugin, every 5 ticks): the checks that look at mobs BEFORE the hit (triggerbot, backtrack,
     * reach B) need the real size, and without a size a mob is not judged.
     */
    public static void noteMobDimensions(int id, double width, double height, long now) {
        MOB_DIMENSIONS.put(id, new double[]{width, height, now});
    }

    /** Main thread, every now and then: drop the sizes of mobs not seen for {@code maxAgeMs}. */
    public static void pruneMobDimensions(long now, long maxAgeMs) {
        MOB_DIMENSIONS.entrySet().removeIf(e -> now - (long) e.getValue()[2] > maxAgeMs);
    }

    /**
     * 0.12.1: a mob farther than this distance from the player is tracked (positions, PING) but not
     * interpolated tick by tick: no check looks at it and it would cost. When it comes back in range,
     * 10 ticks of settling.
     */
    public static final double ACTIVE_RANGE = 40.0;
    /** Hysteresis: it only "falls asleep" beyond ACTIVE_RANGE + this, so as not to oscillate at the edge. */
    private static final double DORMANT_MARGIN = 4.0;
    /** 0.12.1: safety cap on tracked mobs per player (huge farms): beyond it, new distant ones are ignored. */
    public static final int MAX_MOBS = 600;

    private static final class Update {
        final long index;
        final long wireSeq;
        final double x;
        final double y;
        final double z;
        final boolean snap;
        /**
         * when (ms) the "early" candidates take this update, for one that left with the PING before it
         * already answered; -1 = at the PONG of that PING, the normal case.
         */
        long earlyAt = -1L;

        Update(long index, long wireSeq, double x, double y, double z, boolean snap) {
            this.index = index;
            this.wireSeq = wireSeq;
            this.x = x;
            this.y = y;
            this.z = z;
            this.snap = snap;
        }
    }

    /** One simulation of the client's interpolation. */
    private static final class Lerp {
        double x;
        double y;
        double z;
        double tx;
        double ty;
        double tz;
        int steps;
        long applied = -1L;
        boolean init;
        /** The destination before the last one: where the client may still be. */
        double px;
        double py;
        double pz;

        void apply(Update u) {
            px = init ? tx : u.x;
            py = init ? ty : u.y;
            pz = init ? tz : u.z;
            if (!init || u.snap) {
                x = u.x;
                y = u.y;
                z = u.z;
                steps = 0;
                init = true;
            } else {
                steps = STEPS;
            }
            tx = u.x;
            ty = u.y;
            tz = u.z;
            applied = u.index;
        }

        void step() {
            if (steps > 0) {
                x += (tx - x) / steps;
                y += (ty - y) / steps;
                z += (tz - z) / steps;
                steps--;
            }
        }

        /** 0.12.1: mob at rest (far away): jumps straight to the destination, without steps. */
        void settle() {
            if (steps > 0) {
                x = tx;
                y = ty;
                z = tz;
                steps = 0;
            }
        }
    }

    /** A player the client knows about. */
    public static final class Tracked {
        public final int id;
        /** 0.12: player (true) or mob (false): some checks apply only to players. */
        final boolean player;
        /** 0.12.1: distant mob, tracked without interpolating (see ACTIVE_RANGE). */
        boolean dormant;
        double baseX;
        double baseY;
        double baseZ;
        boolean synced;
        /** Up to which client tick nothing is judged (teleports, jumps). */
        long unstableUntil;
        final ArrayDeque<Update> pending = new ArrayDeque<>();
        /** some pending update waits for its {@code earlyAt}. */
        boolean held;
        final Lerp late = new Lerp();
        final Lerp early = new Lerp();
        /**
         * v9.2: two "mixed" candidates. Each update can reach the
         * client early or late independently of the others: with one early
         * and the next one late, the true position leaves those of "all
         * early" and "all late". Here every other update, in both
         * ways: with the 3-tick interpolation only the last two matter.
         */
        final Lerp mixA = new Lerp();
        final Lerp mixB = new Lerp();
        /**
         * The positions displayed at the previous tick, in the two candidates. On
         * direction reversals (strafe) the true position can lie outside
         * the current segment between "tardo" and "presto": when the client
         * has processed a packet one tick after the "presto", its curve
         * is that of the "presto" shifted by one tick. These cover it.
         */
        double[] prevLate;
        double[] prevEarly;
        double[] prevMixA;
        double[] prevMixB;
        /**
         * v9.2: the positions DISPLAYED in the last ticks (backtrack), the most
         * recent first: {tick, tardoX, tardoY, tardoZ, prestoX, prestoY, prestoZ}.
         */
        final ArrayDeque<double[]> history = new ArrayDeque<>();

        Tracked(int id, boolean player) {
            this.id = id;
            this.player = player;
        }
    }

    private final Map<Integer, Tracked> tracked = new HashMap<>();
    private int mobs;
    /** 0.12.1: where the viewing player is (to put distant mobs to sleep); NaN = unknown. */
    private double viewerX = Double.NaN;
    private double viewerZ = Double.NaN;
    private long updateCounter;
    private long ticks;
    private volatile long lastAckAt;
    /** The highest PING number the client has answered so far. */
    private long lastAckSeq = -1L;
    /** how long (ms) after it leaves an update can show in the client's packets at the earliest. */
    private volatile long earlyHoldMs;
    /** A round trip that dips below the minimum of the last second: the early candidates must not be late for it. */
    private static final long RTT_SLACK_MS = 10L;

    /**
     * The minimum round trip of the viewer's connection (ms, {@code TransactionTracker.minRttMs}; below 0 = unknown).
     * Only for the updates of {@link #holdAcked}.
     */
    public void setMinRtt(double ms) {
        earlyHoldMs = ms > RTT_SLACK_MS ? (long) (ms - RTT_SLACK_MS) : 0L;
    }

    // ------------------------------------------------------------------
    //  outgoing packets
    // ------------------------------------------------------------------

    /** SPAWN of a player: the client creates it there, without interpolating. */
    public synchronized void onSpawn(int id, double x, double y, double z, long wireSeq) {
        onSpawn(id, x, y, z, wireSeq, true);
    }

    /**
     * 0.12: SPAWN of a player or of a mob (living entity). Mobs
     * move with the same packets as players and the client
     * interpolates them the same way (3 steps): the replica applies to them too.
     */
    public synchronized void onSpawn(int id, double x, double y, double z, long wireSeq, boolean player) {
        if (!player && mobs >= MAX_MOBS && !tracked.containsKey(id)
                && (Double.isNaN(viewerX) || Math.hypot(x - viewerX, z - viewerZ) > ACTIVE_RANGE)) {
            // huge farm: new distant ones are not tracked (nearby ones are, those are the ones that get hit)
            return;
        }
        Tracked old = tracked.get(id);
        if (old != null && !old.player) {
            mobs--;
        }
        if (!player) {
            mobs++;
        }
        Tracked t = new Tracked(id, player);
        t.baseX = x;
        t.baseY = y;
        t.baseZ = z;
        t.synced = true;
        t.pending.add(new Update(++updateCounter, wireSeq, x, y, z, true));
        tracked.put(id, t);
    }

    public synchronized void onDestroy(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int id : ids) {
            Tracked t = tracked.remove(id);
            if (t != null && !t.player) {
                mobs--;
            }
        }
    }

    /** 0.12.1: the position of the viewing player, before the tick-end step. */
    public synchronized void setViewer(double x, double z) {
        viewerX = x;
        viewerZ = z;
    }

    /** 0.12.1: how many mobs this client is tracking now (bench, /prisma). */
    public synchronized int mobCount() {
        return mobs;
    }

    /** 0.12.1: true if the entity is a tracked mob but at rest (far away). Bench only. */
    public synchronized boolean isDormant(int id) {
        Tracked t = tracked.get(id);
        return t != null && t.dormant;
    }

    /** Relative movement: added to the base, as the client does. */
    public synchronized void onRelativeMove(int id, double dx, double dy, double dz, long wireSeq) {
        Tracked t = tracked.get(id);
        if (t == null || !t.synced) {
            return;
        }
        t.baseX += dx;
        t.baseY += dy;
        t.baseZ += dz;
        queue(t, new Update(++updateCounter, wireSeq, t.baseX, t.baseY, t.baseZ, false));
        holdAcked(t);
    }

    /**
     * Absolute position (teleport or synchronization). If it moves the entity
     * by a lot, the client applies it instantly: in that case the
     * player is marked as unstable for a few ticks, so no check judges
     * across the jump.
     */
    public synchronized void onAbsolute(int id, double x, double y, double z, long wireSeq, boolean teleport) {
        Tracked t = tracked.get(id);
        if (t == null) {
            return;
        }
        double jump = Math.abs(x - t.baseX) + Math.abs(y - t.baseY) + Math.abs(z - t.baseZ);
        boolean snap = !t.synced || jump > 8.0;
        t.baseX = x;
        t.baseY = y;
        t.baseZ = z;
        if (teleport || snap || jump > 1.0) {
            t.unstableUntil = ticks + 10;
            // The positions from before the jump are not "old": they are elsewhere.
            t.history.clear();
        }
        t.synced = true;
        queue(t, new Update(++updateCounter, wireSeq, x, y, z, snap));
        holdAcked(t);
    }

    /**
     * Bench only ({@code bancoTraccia}): puts entity {@code id} where a recording says the client drew it (early and
     * late candidates, see {@link #displayCenter}), with nothing left to interpolate, and counts as an acknowledged
     * ping. Spawns it if unknown. Never called by the plugin.
     */
    public synchronized void benchShow(int id, boolean player, double ex, double ey, double ez,
                                       double lx, double ly, double lz) {
        Tracked t = tracked.get(id);
        if (t == null) {
            onSpawn(id, lx, ly, lz, 0L, player);
            t = tracked.get(id);
            if (t == null) {
                return;
            }
        }
        t.baseX = lx;
        t.baseY = ly;
        t.baseZ = lz;
        t.synced = true;
        t.dormant = false;
        t.pending.clear();
        hold(t.late, lx, ly, lz);
        hold(t.early, ex, ey, ez);
        hold(t.mixA, lx, ly, lz);
        hold(t.mixB, ex, ey, ez);
        lastAckAt = dev.prisma.ac.util.Clock.millis();
    }

    private static void hold(Lerp l, double x, double y, double z) {
        l.px = l.init ? l.tx : x;
        l.py = l.init ? l.ty : y;
        l.pz = l.init ? l.tz : z;
        l.x = x;
        l.y = y;
        l.z = z;
        l.tx = x;
        l.ty = y;
        l.tz = z;
        l.steps = 0;
        l.init = true;
    }

    /** The packet cannot be decoded (e.g. relative teleport): wait for the next absolute one. */
    public synchronized void desync(int id) {
        Tracked t = tracked.get(id);
        if (t != null) {
            t.synced = false;
            t.unstableUntil = ticks + 10;
            t.history.clear();
        }
    }

    /** Respawn or world change of the viewing player: the client throws everything away. */
    public synchronized void clear() {
        tracked.clear();
        mobs = 0;
    }

    private static void queue(Tracked t, Update u) {
        t.pending.add(u);
        // A client that does not answer PINGs must not make us accumulate memory.
        while (t.pending.size() > 200) {
            t.pending.removeFirst();
            t.synced = false;
        }
    }

    // ------------------------------------------------------------------
    //  incoming packets
    // ------------------------------------------------------------------

    /** PONG of PING number {@code seq}: the client has seen everything sent before it. */
    public synchronized void onAck(long seq) {
        lastAckAt = dev.prisma.ac.util.Clock.millis();
        lastAckSeq = Math.max(lastAckSeq, seq);
        for (Tracked t : tracked.values()) {
            apply(t, seq);
        }
    }

    /**
     * the update just queued leaves when the client has ALREADY answered the PING before it. The "early"
     * candidates have the client apply an update at the PONG of that PING, the earliest it can show in the client's
     * packets; with that PONG already in, they would wait for the next one together with the "late" ones, and until
     * then no candidate would follow a client that receives the update half a ping from now. It takes a main thread
     * that stalls between the PING and the entity tracker for longer than the player's ping (an overloaded server; on
     * a healthy one, a ping of a few ms): the target jumps on the client's screen, the replica stays behind for up to
     * a whole slow tick and reach B and backtrack A flag a legit player. So the early candidates take such an update
     * one round trip after it leaves (the instant the PONG marks in the normal case; at once while the ping is
     * unknown), the late ones at the next PONG as always.
     */
    private void holdAcked(Tracked t) {
        Update u = t.pending.peekLast();
        if (u == null || lastAckSeq < 0L || u.wireSeq > lastAckSeq) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        u.earlyAt = now + earlyHoldMs;
        t.held = true;
        applyHeld(t, now);
    }

    /** The held updates of {@code t} (see {@link #holdAcked}) whose time has come, in order. */
    private static void applyHeld(Tracked t, long now) {
        long due = -1L;
        for (Update u : t.pending) {
            if (u.earlyAt >= 0L && u.earlyAt <= now && u.index > t.early.applied) {
                due = u.index;
            }
        }
        boolean left = false;
        for (Update u : t.pending) {
            if (u.earlyAt < 0L || u.index <= t.early.applied) {
                continue;
            }
            if (u.index > due) {
                left = true;
                continue;
            }
            t.early.apply(u);
            Lerp mix = (u.index & 1L) == 1L ? t.mixA : t.mixB;
            if (u.index > mix.applied) {
                mix.apply(u);
            }
        }
        t.held = left;
    }

    /** The updates of {@code t} that the client may ("early") or must ("late") have seen when it answered {@code seq}. */
    private static void apply(Tracked t, long seq) {
        for (Update u : t.pending) {
            if (u.index > t.late.applied && u.wireSeq < seq) {
                t.late.apply(u);
            }
            if (u.index > t.early.applied && u.wireSeq <= seq) {
                t.early.apply(u);
            }
            boolean odd = (u.index & 1L) == 1L;
            if (u.index > t.mixA.applied && (odd ? u.wireSeq <= seq : u.wireSeq < seq)) {
                t.mixA.apply(u);
            }
            if (u.index > t.mixB.applied && (odd ? u.wireSeq < seq : u.wireSeq <= seq)) {
                t.mixB.apply(u);
            }
        }
        long done = Math.min(Math.min(t.late.applied, t.early.applied),
                Math.min(t.mixA.applied, t.mixB.applied));
        while (!t.pending.isEmpty() && t.pending.peekFirst().index <= done) {
            t.pending.removeFirst();
        }
    }

    /** Client tick end: the interpolation takes a step. */
    public synchronized void onClientTick() {
        ticks++;
        long now = dev.prisma.ac.util.Clock.millis();
        for (Tracked t : tracked.values()) {
            if (t.held) {
                applyHeld(t, now);
            }
            if (!t.player && !Double.isNaN(viewerX)) {
                double x = t.late.init ? t.late.tx : t.baseX;
                double z = t.late.init ? t.late.tz : t.baseZ;
                double d = Math.hypot(x - viewerX, z - viewerZ);
                if (d > ACTIVE_RANGE + (t.dormant ? 0.0 : DORMANT_MARGIN)) {
                    if (!t.dormant) {
                        t.dormant = true;
                        t.history.clear();
                        t.prevLate = null;
                        t.prevEarly = null;
                        t.prevMixA = null;
                        t.prevMixB = null;
                    }
                    t.late.settle();
                    t.early.settle();
                    t.mixA.settle();
                    t.mixB.settle();
                    continue;
                }
                if (t.dormant) {
                    // back in range: the replica realigns to the client in a few steps (the error drops at every step)
                    t.dormant = false;
                    t.unstableUntil = Math.max(t.unstableUntil, ticks + 10);
                }
            }
            if (t.late.init && t.early.init) {
                t.prevLate = new double[]{t.late.x, t.late.y, t.late.z};
                t.prevEarly = new double[]{t.early.x, t.early.y, t.early.z};
                t.prevMixA = new double[]{t.mixA.x, t.mixA.y, t.mixA.z};
                t.prevMixB = new double[]{t.mixB.x, t.mixB.y, t.mixB.z};
                t.history.addFirst(new double[]{ticks, t.late.x, t.late.y, t.late.z,
                        t.early.x, t.early.y, t.early.z});
                while (t.history.size() > HISTORY_TICKS) {
                    t.history.removeLast();
                }
            }
            t.late.step();
            t.early.step();
            t.mixA.step();
            t.mixB.step();
        }
    }

    /** true if PINGs come back (without them, the data is not reliable). */
    public boolean isAcking() {
        return dev.prisma.ac.util.Clock.millis() - lastAckAt < 3000L;
    }

    // ------------------------------------------------------------------
    //  reading
    // ------------------------------------------------------------------

    /**
     * The candidate hitboxes of every judgeable player, as the
     * client sees them at this moment (that is, at the start of the client tick, before
     * the interpolation step): {minX, minY, minZ, maxX, maxY, maxZ}.
     */
    public synchronized Map<Integer, List<double[]>> candidates() {
        Map<Integer, List<double[]>> out = new HashMap<>();
        for (Tracked t : tracked.values()) {
            if (!t.synced || t.dormant || ticks < t.unstableUntil || !t.late.init || !t.early.init
                    || !t.mixA.init || !t.mixB.init) {
                continue;
            }
            double[] wh = dims(t);
            if (wh == null) {
                // mob whose size the server has not given yet: better not to judge than to make it up
                continue;
            }
            double width = wh[0];
            double height = wh[1];
            List<double[]> boxes = new ArrayList<>(11);
            boxes.add(box(t.late.x, t.late.y, t.late.z, width, height));
            boxes.add(box(t.early.x, t.early.y, t.early.z, width, height));
            boxes.add(box(t.early.tx, t.early.ty, t.early.tz, width, height));
            // The "tardo" already arrived at its destination: when the client receives
            // an update late and the next one on time, its
            // position touches the reversal point that the "tardo" (still
            // travelling) and the "presto" (already turned) both overshoot.
            boxes.add(box(t.late.tx, t.late.ty, t.late.tz, width, height));
            // ...and the previous destination: if the "tardo" has already received
            // the following update too, the client may still be stopped
            // on the second-to-last one.
            boxes.add(box(t.late.px, t.late.py, t.late.pz, width, height));
            // The two mixed ones (early/late alternated), now and at the previous tick.
            boxes.add(box(t.mixA.x, t.mixA.y, t.mixA.z, width, height));
            boxes.add(box(t.mixB.x, t.mixB.y, t.mixB.z, width, height));
            if (t.prevLate != null) {
                boxes.add(box(t.prevLate[0], t.prevLate[1], t.prevLate[2], width, height));
                boxes.add(box(t.prevEarly[0], t.prevEarly[1], t.prevEarly[2], width, height));
                boxes.add(box(t.prevMixA[0], t.prevMixA[1], t.prevMixA[2], width, height));
                boxes.add(box(t.prevMixB[0], t.prevMixB[1], t.prevMixB[2], width, height));
            }
            out.put(t.id, boxes);
        }
        return out;
    }

    /**
     * 0.11 (killaura): where the client DRAWS player {@code id} now,
     * at the start of its tick (before the interpolation step).
     * Returns {x, feet, z, offset, xTardo, feetTardo, zTardo}: the first
     * position is the "presto" (early) candidate (the positions sent right after
     * the last confirmed PING travel in the same flush and the client
     * almost always processes them together with the PING), the last three are
     * the "tardo" (late) one; the offset is the distance between the two (blocks).
     * Null if the player is not judgeable (not synchronized, just teleported).
     */
    public synchronized double[] displayCenter(int id) {
        Tracked t = tracked.get(id);
        if (t == null || !t.synced || t.dormant || ticks < t.unstableUntil || !t.late.init || !t.early.init) {
            return null;
        }
        double spread = Math.abs(t.late.x - t.early.x) + Math.abs(t.late.y - t.early.y)
                + Math.abs(t.late.z - t.early.z);
        return new double[]{t.early.x, t.early.y, t.early.z, spread, t.late.x, t.late.y, t.late.z};
    }

    /**
     * the player closest to the crosshair among those the client draws within {@code maxDistance} blocks
     * of the eyes. Only real players the main thread marked as engageable (see {@link #DIMENSIONS}, [8]) and
     * judgeable now (as for {@link #displayCenter}); the box of each is the one that holds both candidates, held
     * size. The closest is the one with the smallest {@link #angleToBox}; between two under the crosshair, the
     * nearer one.
     *
     * @return {id, angle in degrees (0 = crosshair on the box), distance from the eyes to the closest point of the
     *         box, how many players are within the distance}, or null when there is none
     */
    public synchronized double[] nearestToCrosshair(double eyeX, double eyeY, double eyeZ, float yaw, float pitch,
                                                    double maxDistance) {
        return nearest(eyeX, eyeY, eyeZ, yaw, pitch, maxDistance, false);
    }

    /**
     * as {@link #nearestToCrosshair}, among the mobs instead of the players: the entities that are not
     * players, judgeable now, with a size the main thread sampled ({@link #MOB_DIMENSIONS}; a mob without one is
     * skipped, as everywhere). For the #AIM rows of the recordings (the aim against a mob, such as the zombie of
     * /prisma target, before the first hit on it) and for fixedrange with {@code mobs: 1}.
     *
     * @return {id, angle in degrees (0 = crosshair on the box), distance from the eyes to the closest point of the
     *         box, how many mobs with a size are within the distance}, or null when there is none
     */
    public synchronized double[] nearestMobToCrosshair(double eyeX, double eyeY, double eyeZ, float yaw,
                                                       float pitch, double maxDistance) {
        return nearest(eyeX, eyeY, eyeZ, yaw, pitch, maxDistance, true);
    }

    /** The search of {@link #nearestToCrosshair} ({@code mobs} false) and {@link #nearestMobToCrosshair} (true). */
    private double[] nearest(double eyeX, double eyeY, double eyeZ, float yaw, float pitch, double maxDistance,
                             boolean mobs) {
        double ry = Math.toRadians(yaw);
        double rp = Math.toRadians(pitch);
        double[] eye = {eyeX, eyeY, eyeZ};
        double[] dir = {-Math.sin(ry) * Math.cos(rp), -Math.sin(rp), Math.cos(ry) * Math.cos(rp)};
        int best = -1;
        double bestAngle = Double.MAX_VALUE;
        double bestDistance = Double.MAX_VALUE;
        int count = 0;
        for (Tracked t : tracked.values()) {
            if (t.player == mobs || !t.synced || t.dormant || ticks < t.unstableUntil || !t.late.init
                    || !t.early.init) {
                continue;
            }
            double[] wh;
            if (mobs) {
                wh = dims(t);
                if (wh == null) {
                    continue;
                }
            } else {
                double[] known = DIMENSIONS.get(t.id);
                if (known == null || known.length < 9 || known[8] == 0.0) {
                    continue;
                }
                wh = dims(t);
            }
            double half = wh[0] / 2.0;
            double[] min = {Math.min(t.early.x, t.late.x) - half, Math.min(t.early.y, t.late.y),
                    Math.min(t.early.z, t.late.z) - half};
            double[] max = {Math.max(t.early.x, t.late.x) + half, Math.max(t.early.y, t.late.y) + wh[1],
                    Math.max(t.early.z, t.late.z) + half};
            double sq = 0.0;
            for (int a = 0; a < 3; a++) {
                double off = Math.max(0.0, Math.max(min[a] - eye[a], eye[a] - max[a]));
                sq += off * off;
            }
            double distance = Math.sqrt(sq);
            if (distance > maxDistance) {
                continue;
            }
            count++;
            double angle = angleToBox(eye, dir, min, max);
            boolean same = Math.abs(angle - bestAngle) <= 1.0e-9;
            if (angle < bestAngle && !same || same && (distance < bestDistance
                    || distance == bestDistance && t.id < best)) {
                best = t.id;
                bestAngle = angle;
                bestDistance = distance;
            }
        }
        return best < 0 ? null : new double[]{best, bestAngle, bestDistance, count};
    }

    /**
     * How far the crosshair is from a box, in degrees: 0 when the view ray crosses the box (or starts inside it),
     * otherwise about the smallest angle between the ray and a point of the box. "About": the point is the one of
     * the box closest to where the ray is when it is as far as the box centre, which is the true one for a box
     * small against its distance and a little more than the true one for a box close by.
     *
     * @param eye start of the ray
     * @param dir its direction, length 1
     * @param min lowest corner of the box
     * @param max highest corner of the box
     */
    public static double angleToBox(double[] eye, double[] dir, double[] min, double[] max) {
        double near = 0.0;
        double far = Double.MAX_VALUE;
        boolean crosses = true;
        for (int a = 0; a < 3 && crosses; a++) {
            if (Math.abs(dir[a]) < 1.0e-9) {
                crosses = eye[a] >= min[a] && eye[a] <= max[a];
                continue;
            }
            double t1 = (min[a] - eye[a]) / dir[a];
            double t2 = (max[a] - eye[a]) / dir[a];
            near = Math.max(near, Math.min(t1, t2));
            far = Math.min(far, Math.max(t1, t2));
            crosses = near <= far;
        }
        if (crosses) {
            return 0.0;
        }
        double along = 0.0;
        for (int a = 0; a < 3; a++) {
            along += ((min[a] + max[a]) / 2.0 - eye[a]) * dir[a];
        }
        along = Math.max(0.0, along);
        double dot = 0.0;
        double length = 0.0;
        for (int a = 0; a < 3; a++) {
            double v = Math.max(min[a], Math.min(max[a], eye[a] + dir[a] * along)) - eye[a];
            dot += v * dir[a];
            length += v * v;
        }
        length = Math.sqrt(length);
        if (length < 1.0e-9) {
            return 0.0;
        }
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, dot / length))));
    }

    /** Ticks of history kept for backtrack (1.5 seconds). */
    public static final int HISTORY_TICKS = 30;

    /**
     * v9.2 (backtrack): the hitboxes the client was DISPLAYING from {@code minAge} to
     * {@code maxAge} ticks ago, in the two candidates "tardo" and "presto". Each one is
     * {age in ticks, minX, minY, minZ, maxX, maxY, maxZ}. Empty if the
     * player is not judgeable now (teleport, vehicle, not
     * synchronized). To be called before the tick-end step, like
     * {@link #candidates()}: the candidates already cover age 0 and 1.
     */
    public synchronized List<double[]> staleBoxes(int id, int minAge, int maxAge) {
        List<double[]> out = new ArrayList<>();
        Tracked t = tracked.get(id);
        if (t == null || !t.synced || t.dormant || ticks < t.unstableUntil) {
            return out;
        }
        double[] wh = dims(t);
        if (wh == null) {
            return out;
        }
        for (double[] h : t.history) {
            int age = (int) (ticks - (long) h[0]) + 1;
            if (age < minAge) {
                continue;
            }
            if (age > maxAge) {
                break;
            }
            double[] a = box(h[1], h[2], h[3], wh[0], wh[1]);
            double[] b = box(h[4], h[5], h[6], wh[0], wh[1]);
            out.add(new double[]{age, a[0], a[1], a[2], a[3], a[4], a[5]});
            out.add(new double[]{age, b[0], b[1], b[2], b[3], b[4], b[5]});
        }
        return out;
    }

    /**
     * Width and height to use for the hitbox of a player or a mob.
     * 0.12.1: a mob with no known size returns null (not judged): the old 0.6 x 1.8 fallback box
     * was SMALLER than an iron golem or a spider, that is, it wronged an honest player.
     */
    private static double[] dims(Tracked t) {
        double[] player = DIMENSIONS.get(t.id);
        if (player != null) {
            double width = player[0];
            double height = player[1];
            // Crouching (1.5) counts as standing: the bigger
            // box makes "on the hitbox" easier and "outside" harder,
            // that is, the doubt goes to the player. Swimming and
            // gliding (as tall as wide) stay as they are. Only
            // players crouch: it does not apply to mobs.
            if (height > width * 1.5) {
                height = Math.max(height, width * 3.0);
            }
            return new double[]{width, height};
        }
        double[] mob = MOB_DIMENSIONS.get(t.id);
        if (mob != null) {
            return new double[]{mob[0], mob[1]};
        }
        return t.player ? new double[]{0.6, 1.8} : null;
    }

    /**
     * 0.12.1: width and height for the checks that aim at a point of the box (lockpoint):
     * the known ones, 0.6 x 1.8 for a player with no size, null for a mob with no size (not judged).
     */
    public synchronized double[] boxDims(int id) {
        double[] known = dimensionsOf(id);
        if (known != null) {
            return new double[]{known[0], known[1]};
        }
        Tracked t = tracked.get(id);
        return t != null && !t.player ? null : new double[]{0.6, 1.8};
    }

    public synchronized boolean isTracked(int id) {
        return tracked.containsKey(id);
    }

    /** 0.12: true if the entity is tracked AND is a player (not a mob). */
    public synchronized boolean isPlayer(int id) {
        Tracked t = tracked.get(id);
        return t != null && t.player;
    }

    /**
     * Only a safety net against memory leaks: drop mobs beyond {@code maxDistance}.
     * 0.12.1: no longer needed to save resources (distant ones sleep, see ACTIVE_RANGE). They used to be
     * forgotten at 48 blocks, and a mob that came back near stayed invisible forever: the server does not
     * resend the SPAWN of an entity the client already has. Beyond the server's tracking range (which sends
     * DESTROY first) it removes nothing the client still has.
     */
    public synchronized void pruneFar(double px, double pz, double maxDistance) {
        Iterator<Tracked> it = tracked.values().iterator();
        while (it.hasNext()) {
            Tracked t = it.next();
            if (t.player) {
                continue;
            }
            double x = t.late.init ? t.late.tx : t.baseX;
            double z = t.late.init ? t.late.tz : t.baseZ;
            if (Math.hypot(x - px, z - pz) > maxDistance) {
                it.remove();
                mobs--;
            }
        }
    }

    public synchronized Collection<Integer> ids() {
        return new ArrayList<>(tracked.keySet());
    }

    /** Bench only: position displayed in the "tardo" candidate. */
    public synchronized double[] debugLate(int id) {
        Tracked t = tracked.get(id);
        return t == null ? null : new double[]{t.late.x, t.late.y, t.late.z};
    }

    private static double[] box(double x, double y, double z, double width, double height) {
        double half = width / 2.0;
        return new double[]{x - half, y, z - half, x + half, y + height, z + half};
    }

    /** Periodic cleanup: nothing to do, entries die with DESTROY or with the respawn. */
    public synchronized void prune() {
        Iterator<Tracked> it = tracked.values().iterator();
        while (it.hasNext()) {
            if (it.next().pending.size() > 150) {
                it.remove();
            }
        }
    }
}
