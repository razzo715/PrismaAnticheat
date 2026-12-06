package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * what is the pig's own when its rider steers it with a carrot on a stick, read from the mapped 1.21.11
 * bytecode. The tick itself is the horse's ({@link HorsePhysics}): the same LivingEntity.travelRidden, travel,
 * friction, gravity, liquids, one-block step ({@link HorsePhysics.Mount#steered}).
 * <ul>
 * <li>Pig.getRiddenInput: always (0, 0, 1), straight ahead along the rider's yaw, whatever the keys; no jump (the
 * pig's jump control only runs on the server);</li>
 * <li>Pig.getRiddenSpeed: MOVEMENT_SPEED times 0.225 times the boost factor, worked out in double;</li>
 * <li>ItemBasedSteering: a boost of {@code total} ticks (140 to 980) the server picks when the rider uses the
 * stick; tickBoost counts it before the speed is read, and the factor is 1 + 1.15 sin(time / total * pi), with
 * the 1.21.11 sine table, until the count passes the total;</li>
 * <li>the pig is not in can_float_while_ridden: it does not float up in water.</li>
 * </ul>
 *
 * <h3>The boost the server does not know</h3>
 * The client starts a boost whenever the pig's boost length changes in its synced data, and that includes the
 * first data of a pig it starts to see again: the length stays in the data after the boost has ended, so a client
 * that sees the pig again holds a full boost the server knows nothing about, which runs as soon as the rider steers
 * it. {@link Phantom} follows that boost along its curve, one tick per packet.
 */
public final class PigPhysics {

    /** 1.21.11, the only pig that has been read. */
    public static final int PROTOCOL = HorsePhysics.PROTOCOL;

    private PigPhysics() {
    }

    public static boolean isPig(String type) {
        return "PIG".equals(type);
    }

    /**
     * ItemBasedSteering.boostFactor for a boost at {@code time} (the count after tickBoost) of {@code total} ticks;
     * 1 without a boost.
     */
    public static float boostFactor(int time, int total) {
        if (total <= 0 || time <= 0 || time > total + 1) {
            return 1.0F;
        }
        return 1.0F + 1.15F * BoatPhysics.sin((double) ((float) time / (float) total * 3.1415927F));
    }

    /** Pig.getRiddenSpeed: (float) (MOVEMENT_SPEED * 0.225 * boostFactor). */
    public static float riddenSpeed(double movementSpeed, float factor) {
        return (float) (movementSpeed * 0.225 * (double) factor);
    }

    /**
     * The ridden speeds a client can have for a boost the server counts at {@code time} of {@code total}: no boost
     * (the client is not told of a boost as long as the same as the last), then the server's count and the few
     * ticks after it (a client running ahead of a server that lags). The older counts come from the last second
     * and a half of samples.
     */
    public static List<Float> speeds(double movementSpeed, int time, int total) {
        return speedsOf(movementSpeed * 0.225, time, total);
    }

    /**
     * {@link #speeds} for any animal steered with an item whose ridden speed is {@code (float) (lane * factor)}:
     * {@code lane} is the pig's MOVEMENT_SPEED times 0.225, the strider's attribute times its warmth factor
     * ({@link StriderPhysics}).
     */
    static List<Float> speedsOf(double lane, int time, int total) {
        List<Float> out = new ArrayList<>(5);
        out.add(laneSpeed(lane, 1.0F));
        if (total > 0) {
            for (int t = Math.max(1, time); t <= time + AHEAD && t <= total + 1; t++) {
                Float s = laneSpeed(lane, boostFactor(t, total));
                if (!out.contains(s)) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /** How many ticks a client may count ahead of the server (the server ticks slower than 20 a second). */
    static final int AHEAD = 3;

    /** The ridden speed of a lane at this boost factor, as the game works it out (left to right, in double). */
    static float laneSpeed(double lane, float factor) {
        return (float) (lane * (double) factor);
    }

    // =====================================================================
    //  The boost only the client holds
    // =====================================================================

    /**
     * Netty thread, one rider on one pig: a boost the client may hold without the server (see the class), followed
     * along its curve. The pig's last boost length is known from the main thread. Only after a judged tick misses,
     * the count is looked for: one packet tries every {@link #STEP}th count, the next ones the counts around the
     * closest one and around its mirror on the other side of the curve (the speed only grows with the count up to
     * the middle of the boost and only falls after it). Once found, the count moves on one tick per packet; a count
     * that stops fitting is dropped, and a boost that has run out is not looked for again.
     *
     * <p>The client's count only goes forward: after a count is found, a later look tries no count below it or below
     * its mirror (less {@link #MARGIN}, the counts that fit as well near the middle of the curve), moved on one tick
     * per packet. A
     * client that holds the top speed of the boost keeps it for a few seconds at most, not for the whole ride.
     *
     * <p>the strider's boost is the same ItemBasedSteering; its speed has two lanes, one per warmth
     * ({@link StriderPhysics#lanes}), and each count is tried in both.
     */
    public static final class Phantom {

        /** The step of the first look: at most 62 counts for the longest boost. */
        static final int STEP = 16;
        /** Looks around the closest count before giving up. */
        static final int TRIES = 3;
        /** Packets to wait after a look found nothing. */
        static final int REST = 40;
        /**
         * How far below a found count, or below its mirror, the client's count may be (near the middle many counts
         * fit the same).
         */
        static final int MARGIN = 3 * STEP;

        private static final int NONE = 0;
        private static final int GRID = 1;
        private static final int AROUND = 2;

        private int total;
        /** The speed lanes ({@link #laneSpeed}) and the strider mode of each ({@link HorsePhysics.Mount#strider}). */
        private double[] lanes = {Double.NaN};
        private int[] modes = {HorsePhysics.Mount.STRIDER_NONE};
        /** The client's counts that fitted the last tick (the same speed can be two counts). */
        private List<Integer> counts = Collections.emptyList();
        /** The last judged tick missed. */
        private boolean missed;
        /** The followed boost ran out: the client holds no other one until it sees the pig again. */
        private boolean spent;
        private int rest;
        /** What this packet tries. */
        private int offered;
        /** The counts to look around in this packet, or null. */
        private int[] around;
        private int tries;
        /** The lowest count the client can hold now, 0 before a count was found. */
        private int floor;
        /** The candidates of the current packet: mode and speed ({@link #key}) to counts. */
        private final Map<Long, List<Integer>> tried = new LinkedHashMap<>();

        public void reset() {
            counts = Collections.emptyList();
            missed = false;
            spent = false;
            rest = 0;
            offered = NONE;
            around = null;
            tries = 0;
            floor = 0;
            tried.clear();
        }

        /** The client's counts the engine follows now (for the bench). */
        public List<Integer> counts() {
            return counts;
        }

        /**
         * Before a packet: the mounts to try, {@code sampled} first then the ones of a boost only the client holds.
         *
         * @param total the length of the pig's last boost while the server holds none, 0 otherwise
         */
        public List<HorsePhysics.Mount> mounts(List<HorsePhysics.Mount> sampled, int total, double movementSpeed) {
            return mounts(sampled, total, new double[]{movementSpeed * 0.225},
                    new int[]{HorsePhysics.Mount.STRIDER_NONE});
        }

        /**
         * {@link #mounts(List, int, double)} for speed lanes: each count is tried at
         * {@code (float) (lanes[i] * factor)} as a mount of strider mode {@code modes[i]}.
         */
        public List<HorsePhysics.Mount> mounts(List<HorsePhysics.Mount> sampled, int total, double[] lanes,
                                               int[] modes) {
            tried.clear();
            offered = NONE;
            if (total != this.total || !Arrays.equals(lanes, this.lanes) || !Arrays.equals(modes, this.modes)) {
                reset();
                this.total = total;
                this.lanes = lanes.clone();
                this.modes = modes.clone();
            }
            // the client counted one more tick for this packet
            if (!counts.isEmpty()) {
                List<Integer> moved = new ArrayList<>(counts.size());
                for (int c : counts) {
                    if (c + 1 <= total + 1) {
                        moved.add(c + 1);
                    }
                }
                if (moved.isEmpty()) {
                    spent = true;
                }
                counts = moved;
            }
            if (floor > 0 && ++floor > total + 1) {
                spent = true;
            }
            if (around != null) {
                for (int i = 0; i < around.length; i++) {
                    around[i]++;
                }
            }
            if (total <= 0 || sampled.isEmpty() || unread()) {
                return sampled;
            }
            if (!counts.isEmpty()) {
                for (int c : counts) {
                    offer(c);
                }
            } else if (missed && !spent) {
                if (around != null) {
                    for (int center : around) {
                        for (int c = center - STEP; c <= center + STEP; c++) {
                            offer(c);
                        }
                    }
                    offered = AROUND;
                } else if (rest > 0) {
                    rest--;
                } else {
                    for (int c = 1; c <= total + 1; c += STEP) {
                        offer(c);
                    }
                    offered = GRID;
                }
            }
            if (tried.isEmpty()) {
                return sampled;
            }
            HorsePhysics.Mount base = sampled.get(0);
            List<HorsePhysics.Mount> out = new ArrayList<>(sampled.size() + tried.size());
            out.addAll(sampled);
            for (Long key : tried.keySet()) {
                HorsePhysics.Mount m = base.steered(Float.intBitsToFloat((int) (long) key), (int) (key >>> 32));
                if (!out.contains(m)) {
                    out.add(m);
                }
            }
            return out;
        }

        private void offer(int count) {
            if (count < 1 || count < floor || count > total + 1) {
                return;
            }
            float factor = boostFactor(count, total);
            for (int i = 0; i < lanes.length; i++) {
                List<Integer> list = tried.computeIfAbsent(key(modes[i], laneSpeed(lanes[i], factor)),
                        k -> new ArrayList<>(2));
                if (!list.contains(count)) {
                    list.add(count);
                }
            }
        }

        private boolean unread() {
            for (double lane : lanes) {
                if (Double.isNaN(lane)) {
                    return true;
                }
            }
            return lanes.length == 0;
        }

        /** The strider mode in the high half, the speed's bits in the low half. */
        private static long key(int mode, float speed) {
            return ((long) mode << 32) | (Float.floatToIntBits(speed) & 0xFFFFFFFFL);
        }

        /** After the packet: what the engine said of it. */
        public void verdict(HorsePhysics.Verdict v, double tolerance) {
            if (!v.judged) {
                return;
            }
            List<Integer> found = v.mount == null ? null : tried.get(key(v.mount.strider, v.mount.speed));
            if (v.offset <= tolerance) {
                missed = false;
                around = null;
                tries = 0;
                rest = 0;
                if (found != null) {
                    counts = found;
                    // a count found can be the mirror of the client's (the same speed on the other side of the
                    // middle, the sine table is not exactly symmetric): the lower of the two bounds the floor
                    int low = Integer.MAX_VALUE;
                    for (int c : found) {
                        low = Math.min(low, Math.min(c, total - c));
                    }
                    floor = Math.max(floor, Math.max(1, low - MARGIN));
                }
                return;
            }
            missed = true;
            if (!counts.isEmpty()) {
                // the followed count stopped fitting
                counts = Collections.emptyList();
                around = null;
                tries = 0;
                return;
            }
            if (offered == NONE) {
                return;
            }
            if (offered == AROUND && ++tries >= TRIES) {
                around = null;
                tries = 0;
                rest = REST;
                return;
            }
            // the closest count, or none of the boost (its ends) when no count of it came closest
            int center = found == null ? 0 : found.get(0);
            around = new int[]{center, total - center};
        }
    }
}
