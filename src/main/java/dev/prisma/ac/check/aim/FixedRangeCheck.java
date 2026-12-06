package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

import java.util.Arrays;

/**
 * CHECK - the aim locks on and lets go always at the same distance (0.12.1).
 *
 * Many aimbots have a range setting and never vary it: they start aiming when the target comes within it and let
 * go the moment it leaves it. LiquidBounce's Aimbot module is the example: with the target running away it holds
 * the crosshair on the box down to 4.2 blocks and then the view jumps away. A hand lets go when it wants to, at a
 * different distance every time.
 *
 * <h3>What is measured</h3>
 * At every client tick, against the target: the entity hit within {@code combatWindow} ms, otherwise the player
 * closest to the crosshair within {@code engageDistance} blocks. Its box is the one the client drew, the
 * "early" and "late" candidates of {@link ClientEntityView#displayCenter}. Players and mobs with {@code mobs: 1}
 * (the default): the entity hit, or out of combat the mob closest to the crosshair when no player is closer to it
 * (the zombie of /prisma target; on the recordings of 18/11 the Aimbot fought mobs). With {@code mobs: 0} only
 * players, hit or not, for a mob farm that flags: it brings the mobs always to the same spot.
 * <ul>
 *   <li><b>on the target</b>: the view ray enters one of the two boxes grown by {@code grow} blocks;</li>
 *   <li><b>distance</b>: from the eyes at the tick start to the nearest point of the nearer box, as the clients
 *       measure their range.</li>
 * </ul>
 * <ul>
 *   <li><b>End of a lock</b>: at least {@code lockTicks} ticks on the target, then {@code offTicks} off, with the
 *       distance rising (the first tick off farther than {@code trendTicks} ticks before by more than
 *       {@code trendMin}). The event is the distance of the last tick on.</li>
 *   <li><b>Start of a lock</b>: at least {@code offTicks} ticks off, then {@code lockTicks} on, with the distance
 *       falling the same way. The event is the distance of the first tick on.</li>
 * </ul>
 * Only events between {@code minRange} and {@code maxRange} blocks count: below 3 blocks every fight is close.
 * Starts and ends are two separate series. A series flags when, among its last {@code window} events, at least
 * {@code cluster} fall within {@code width} blocks and the target spent at most {@code maxShare} of the judged
 * ticks between {@code minRange} and {@code maxRange} in that band (centred on the cluster): a fight that stays at
 * the same distance makes clusters by itself (bancoAura: the opponent strafes at 2.2-3.4 blocks, the bands of the
 * humans held the target in 55-72% of the ticks; NearSim's human who chases an opponent just out of reach 36-47%).
 * After a flag the series starts again. Events older than
 * {@code memoryMs} drop out, the ticks of the share in two halves of it.
 * On the recordings (bancoTraccia, 18/11): the Aimbot ends 29 locks at 3 blocks or more, 19 of them between 3.94
 * and 4.37, and flags twice in six minutes, its target in the band in 21% and 17% of the ticks; the 15 legit
 * recordings (35910 judged ticks) start 20 locks and end 12, at different distances.
 *
 * <h3>What it is not</h3>
 * Not the jump of the view after the release: many releases of the Aimbot go on at a few degrees per tick, and the
 * bot with LiquidBounce's AI aim lets go slowly too. Not reach: the distance is where the aim starts or stops, not
 * where the hits land.
 *
 * <h3>Guards</h3>
 * The history of the lock starts again when the target changes, disappears (dead, out of sight, another world,
 * not in step), when a tick arrives more than {@code gapMs} after the one before (packets bunched by lag) and on
 * the ticks it does not judge: no tick clock, Bedrock, vehicle, glide, riptide, cinematic camera, view turned by
 * the server (teleport, respawn).
 *
 * <h3>Limits</h3>
 * It needs at least {@code cluster} locks that start or end at 3 blocks or more: an aimbot that fights only up
 * close, a range that changes with every target, or a target that stays near the range in more than
 * {@code maxShare} of the ticks, is not seen. A KillAura that rotates only on the packets does
 * not hold the real view on the target (its recordings of 17-18/11 give 0 flags). Alerts on,
 * {@code punishable: 0} and {@code mitigate: 0}; its flags do not arm rnn.
 */
public final class FixedRangeCheck extends Check {

    /** The most events a series keeps, whatever {@code window} says. */
    static final int MAX_WINDOW = 64;

    private final ClientEntityView view;

    // ---- eyes at tick start ----
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;

    private long lastTickMs;
    /** The entity the lock history is about; {@link Integer#MIN_VALUE} = none. */
    private int target = Integer.MIN_VALUE;
    private final Lock lock = new Lock();
    private final Series starts = new Series();
    private final Series ends = new Series();
    private final Occupancy occupancy = new Occupancy();

    /** Bench only: debug lines. Stays null in production. */
    public static volatile java.util.function.Consumer<String> testTrace;
    /** Bench only: called once per judged tick. Stays null in production. */
    public static volatile Runnable testJudged;

    public FixedRangeCheck(PlayerData data, ClientEntityView view) {
        super(data, "Aim", "fixedrange");
        this.view = view;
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
            case TICK_END:
            case PACKET_TICK:
                try {
                    endTick();
                    if (signal.getValue() == 0 && signal.getType() == PacketSignal.Type.PACKET_TICK) {
                        // 1.9 - 1.21.1: a window that may hold ticks standing still: the history starts again
                        forget();
                    }
                } finally {
                    moveSeen = false;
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

    private void forget() {
        lock.reset();
        target = Integer.MIN_VALUE;
    }

    private void endTick() {
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY() + eyeHeight();
            eyeZ = data.getLastZ();
        }
        long now = Clock.millis();
        long gap = now - lastTickMs;
        lastTickMs = now;
        // ticks bunched by lag: the client ran them, but the replica of the target did not move with them
        if (gap > (long) setting("gapMs", 400.0) || !judgeable()) {
            forget();
            return;
        }
        double[] look = look();
        if (look == null) {
            forget();
            return;
        }
        int id = (int) look[0];
        if (id != target) {
            lock.reset();
            target = id;
        }
        Runnable judged = testJudged;
        if (judged != null) {
            judged.run();
        }
        long memory = (long) setting("memoryMs", 1_800_000.0);
        occupancy.add(look[2], now, memory);
        int event = lock.tick(look[1] != 0.0, look[2], (int) setting("lockTicks", 8.0),
                (int) setting("offTicks", 5.0), (int) setting("trendTicks", 3.0), setting("trendMin", 0.05));
        if (event == Lock.NONE) {
            return;
        }
        double range = lock.value();
        double minRange = setting("minRange", 3.0);
        double maxRange = setting("maxRange", 8.0);
        if (range < minRange || range > maxRange) {
            return;
        }
        boolean start = event == Lock.START;
        Series series = start ? starts : ends;
        series.add(range, now, (int) setting("window", 12.0), memory);
        double width = setting("width", 0.5);
        int best = series.largest(width);
        String what = start ? dev.prisma.ac.gui.Lang.t("inizio aggancio", "lock start")
                : dev.prisma.ac.gui.Lang.t("fine aggancio", "lock end");
        trace("&7fixedrange " + what + dev.prisma.ac.gui.Lang.t(" a ", " at ") + MathUtil.round(range, 2)
                + dev.prisma.ac.gui.Lang.t(" blocchi, ", " blocks, ") + best + "/" + series.size()
                + dev.prisma.ac.gui.Lang.t(" nella stessa fascia", " in the same band"));
        if (best < (int) setting("cluster", 8.0)) {
            return;
        }
        // a fight that stays at the same distance makes clusters by itself: the band of the cluster counts only if
        // the target spent a small share of the judged ticks in it (bancoAura: an opponent strafing at 2.2-3.4
        // blocks puts every event of 3 blocks or more in the half block above 3; NearSim: an opponent kept at
        // 3.5-4.5 blocks puts the target in the band in 36-47% of the ticks, the Aimbot of 18/11 17-21%)
        double centre = (series.low() + series.high()) / 2.0;
        double share = occupancy.share(centre - width / 2.0, centre + width / 2.0, minRange, maxRange);
        trace("&7fixedrange " + dev.prisma.ac.gui.Lang.t("fascia ", "band ")
                + MathUtil.round(centre - width / 2.0, 2) + "-" + MathUtil.round(centre + width / 2.0, 2)
                + dev.prisma.ac.gui.Lang.t(": il bersaglio c'era nel ", ": the target was in it in ")
                + Math.round(100.0 * share) + dev.prisma.ac.gui.Lang.t("% dei tick giudicati fra minRange e maxRange",
                "% of the judged ticks between minRange and maxRange"));
        if (share > setting("maxShare", 0.33)) {
            return;
        }
        String info = (start ? dev.prisma.ac.gui.Lang.t("l'aggancio parte sempre alla stessa distanza: ",
                "the lock always starts at the same distance: ")
                : dev.prisma.ac.gui.Lang.t("l'aggancio molla sempre alla stessa distanza: ",
                "the lock always lets go at the same distance: "))
                + best + dev.prisma.ac.gui.Lang.t(" degli ultimi ", " of the last ") + series.size()
                + dev.prisma.ac.gui.Lang.t(" fra ", " between ") + MathUtil.round(series.low(), 2)
                + dev.prisma.ac.gui.Lang.t(" e ", " and ") + MathUtil.round(series.high(), 2)
                + dev.prisma.ac.gui.Lang.t(" blocchi, il bersaglio in quella fascia nel ",
                " blocks, the target in that band in ") + Math.round(100.0 * share)
                + dev.prisma.ac.gui.Lang.t("% dei tick", "% of the ticks");
        series.clear();
        fail(info);
    }

    /**
     * The target of this tick.
     *
     * @return {id, 1 when the view ray enters one of its grown boxes else 0, distance from the eyes to the nearest
     *         point of the nearer box}; null when there is nothing to judge
     */
    private double[] look() {
        if (!view.isAcking()) {
            return null;
        }
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        boolean combat = data.isInCombat((long) setting("combatWindow", 3000.0));
        double engage = setting("engageDistance", 8.0);
        // mobs: 0 = only players, for a mob farm that brings them always to the same spot
        boolean mobs = setting("mobs", 1.0) != 0.0;
        int id;
        if (combat) {
            id = data.getLastAttackedEntityId();
            if (!mobs && !view.isPlayer(id)) {
                return null;
            }
        } else {
            // before the first hit the target is the player closest to the crosshair (or mob)
            if (engage <= 0.0) {
                return null;
            }
            double[] near = view.nearestToCrosshair(eyeX, eyeY, eyeZ, yaw, pitch, engage);
            if (mobs) {
                near = closer(near, view.nearestMobToCrosshair(eyeX, eyeY, eyeZ, yaw, pitch, engage));
            }
            if (near == null) {
                return null;
            }
            id = (int) near[0];
        }
        double[] shown = view.displayCenter(id);
        // a mob without a known size is not judged (an invented box moves the distance)
        double[] dims = shown == null ? null : view.boxDims(id);
        if (dims == null) {
            return null;
        }
        double[] eye = {eyeX, eyeY, eyeZ};
        double ry = Math.toRadians(yaw);
        double rp = Math.toRadians(pitch);
        double[] dir = {-Math.sin(ry) * Math.cos(rp), -Math.sin(rp), Math.cos(ry) * Math.cos(rp)};
        double[] judged = judge(eye, dir, shown, dims[0], dims[1], setting("grow", 0.1));
        if (!combat && judged[1] > engage) {
            return null;
        }
        return new double[]{id, judged[0], judged[1]};
    }

    /**
     * with {@code mobs: 1}: of the player and the mob closest to the crosshair, the one closer to it;
     * between two under the crosshair the nearer one, the player on a tie.
     *
     * @param player {@link ClientEntityView#nearestToCrosshair}, or null
     * @param mob    {@link ClientEntityView#nearestMobToCrosshair}, or null
     */
    public static double[] closer(double[] player, double[] mob) {
        if (player == null || mob == null) {
            return player == null ? mob : player;
        }
        boolean same = Math.abs(player[1] - mob[1]) <= 1.0e-9;
        return mob[1] < player[1] && !same || same && mob[2] < player[2] ? mob : player;
    }

    /**
     * On the target and distance, against the two candidates of where the client drew it.
     *
     * @param eye    eyes at the tick start
     * @param dir    view direction, length 1
     * @param shown  {@link ClientEntityView#displayCenter}: early feet at 0-2, late feet at 4-6
     * @param width  box width
     * @param height box height
     * @param grow   how much the box grows on every side for "on the target"
     * @return {1 when the ray enters one of the grown boxes else 0, distance to the nearest point of the nearer box}
     */
    public static double[] judge(double[] eye, double[] dir, double[] shown, double width, double height,
                                 double grow) {
        boolean on = false;
        double distance = Double.MAX_VALUE;
        double half = width / 2.0;
        for (int c = 0; c <= 4; c += 4) {
            double[] min = {shown[c] - half, shown[c + 1], shown[c + 2] - half};
            double[] max = {shown[c] + half, shown[c + 1] + height, shown[c + 2] + half};
            double sq = 0.0;
            for (int a = 0; a < 3; a++) {
                double off = Math.max(0.0, Math.max(min[a] - eye[a], eye[a] - max[a]));
                sq += off * off;
            }
            distance = Math.min(distance, Math.sqrt(sq));
            if (!on) {
                double[] gMin = {min[0] - grow, min[1] - grow, min[2] - grow};
                double[] gMax = {max[0] + grow, max[1] + grow, max[2] + grow};
                on = ClientEntityView.angleToBox(eye, dir, gMin, gMax) == 0.0;
            }
        }
        return new double[]{on ? 1.0 : 0.0, distance};
    }

    private boolean judgeable() {
        // 1.9 - 1.21.1: their movement packet closes the tick; only windows that are surely one tick, with the
        // replica back in step
        boolean clock = data.supportsTickEnd() && data.isModernClient()
                || data.isPacketTickClient() && data.hasTickClock() && data.isTickViewSettled();
        if (!isEnabled() || !clock || data.isBedrockClient()) {
            return false;
        }
        return !data.viewTurnedByServer() && !data.isInVehicle() && !data.isGliding() && !data.isSpectator()
                && !data.getCinematic().isCinematic() && !data.getContext().riptiding;
    }

    private void trace(String message) {
        data.debug(message);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            sink.accept(message);
        }
    }

    /**
     * The lock on one target, tick by tick: when it starts and when it ends. No server state, so the bench can feed
     * it directly.
     */
    public static final class Lock {
        public static final int NONE = 0;
        public static final int START = 1;
        public static final int END = 2;
        /** Distances of the last ticks kept for the trend; {@code trendTicks} is held below it. */
        private static final int RING = 16;

        private final double[] recent = new double[RING];
        private int head;
        private int seen;
        private int onRun;
        private int offRun;
        /** Length of the run before the current one. */
        private int before;
        /** Distance of the first tick of the current run. */
        private double first;
        /** Distance of the last tick of the run before; NaN = none. */
        private double lastBefore = Double.NaN;
        /** Distance {@code trendTicks} ticks before the first tick of the current run; NaN = not known. */
        private double base = Double.NaN;
        private double value = Double.NaN;

        public void reset() {
            head = 0;
            seen = 0;
            onRun = 0;
            offRun = 0;
            before = 0;
            lastBefore = Double.NaN;
            base = Double.NaN;
        }

        /**
         * One judged tick in a row with the ones before, on the same target.
         *
         * @param on        the view ray enters the box
         * @param distance  eyes to the box
         * @param lockTicks ticks on that make a lock
         * @param offTicks  ticks off that end one, or come before one
         * @param trend     ticks back for the trend of the distance (1 - 15)
         * @param trendMin  how much the distance must change over them
         * @return {@link #START}, {@link #END} or {@link #NONE}; the distance of the event is {@link #value()}
         */
        public int tick(boolean on, double distance, int lockTicks, int offTicks, int trend, double trendMin) {
            int back = Math.max(1, Math.min(RING - 1, trend));
            recent[head] = distance;
            head = (head + 1) % RING;
            if (seen < RING) {
                seen++;
            }
            if (on ? onRun == 0 : offRun == 0) {
                // first tick of a new run
                before = on ? offRun : onRun;
                first = distance;
                lastBefore = seen >= 2 ? ago(1) : Double.NaN;
                base = seen > back ? ago(back) : Double.NaN;
                onRun = 0;
                offRun = 0;
            }
            if (on) {
                onRun++;
                if (onRun == Math.max(1, lockTicks) && before >= Math.max(1, offTicks) && first < base - trendMin) {
                    value = first;
                    return START;
                }
            } else {
                offRun++;
                if (offRun == Math.max(1, offTicks) && before >= Math.max(1, lockTicks) && first > base + trendMin) {
                    value = lastBefore;
                    return END;
                }
            }
            return NONE;
        }

        /** The distance of the last event: the first tick on for a start, the last tick on for an end. */
        public double value() {
            return value;
        }

        private double ago(int ticks) {
            return recent[Math.floorMod(head - 1 - ticks, RING)];
        }
    }

    /** The events of one kind (starts or ends), the latest last. */
    public static final class Series {
        private final double[] values = new double[MAX_WINDOW];
        private final long[] times = new long[MAX_WINDOW];
        private int size;
        private double low;
        private double high;

        /**
         * Adds an event and drops what falls out of the window or of the memory.
         *
         * @param window   events kept (1 - {@link #MAX_WINDOW})
         * @param memoryMs older events drop out; 0 or less = never
         */
        public void add(double value, long now, int window, long memoryMs) {
            int keep = Math.max(1, Math.min(MAX_WINDOW, window));
            int from = 0;
            while (from < size && (size - from >= keep || memoryMs > 0L && now - times[from] > memoryMs)) {
                from++;
            }
            if (from > 0) {
                System.arraycopy(values, from, values, 0, size - from);
                System.arraycopy(times, from, times, 0, size - from);
                size -= from;
            }
            values[size] = value;
            times[size] = now;
            size++;
        }

        /**
         * The most events that fall within {@code width} of each other; {@link #low()} and {@link #high()} are
         * their ends.
         */
        public int largest(double width) {
            double[] sorted = Arrays.copyOf(values, size);
            Arrays.sort(sorted);
            int best = 0;
            int a = 0;
            for (int k = 0; k < sorted.length; k++) {
                while (sorted[k] - sorted[a] > width) {
                    a++;
                }
                if (k - a + 1 > best) {
                    best = k - a + 1;
                    low = sorted[a];
                    high = sorted[k];
                }
            }
            return best;
        }

        public int size() {
            return size;
        }

        public double low() {
            return low;
        }

        public double high() {
            return high;
        }

        public void clear() {
            size = 0;
        }
    }

    /**
     * Where the target was: the judged ticks by distance, in bins of {@link #BIN} blocks from 0 to 16, over two
     * halves of the memory (when a new half starts, the older one drops out).
     */
    public static final class Occupancy {
        static final double BIN = 0.05;
        static final int BINS = 320;

        private int[] current = new int[BINS];
        private int[] older = new int[BINS];
        /** Start of the current half; {@link Long#MIN_VALUE} = none yet. */
        private long since = Long.MIN_VALUE;

        /**
         * One judged tick.
         *
         * @param memoryMs the two halves together; 0 or less = never forget
         */
        public void add(double distance, long now, long memoryMs) {
            if (since == Long.MIN_VALUE) {
                since = now;
            } else if (memoryMs > 0L && now - since >= memoryMs) {
                Arrays.fill(current, 0);
                Arrays.fill(older, 0);
                since = now;
            } else if (memoryMs > 0L && now - since >= Math.max(1L, memoryMs / 2L)) {
                int[] dropped = older;
                older = current;
                Arrays.fill(dropped, 0);
                current = dropped;
                since = now;
            }
            int bin = (int) Math.floor(distance / BIN);
            if (bin >= 0 && bin < BINS) {
                current[bin]++;
            }
        }

        /**
         * The share of the ticks between {@code low} and {@code high} blocks that fall between {@code from} and
         * {@code to}; 0 when there are none.
         */
        public double share(double from, double to, double low, double high) {
            long all = count(low, high);
            if (all == 0L) {
                return 0.0;
            }
            return (double) count(Math.max(from, low), Math.min(to, high)) / all;
        }

        private long count(double from, double to) {
            int a = Math.max(0, (int) Math.floor(from / BIN + 1.0e-9));
            int b = Math.min(BINS - 1, (int) Math.floor(to / BIN - 1.0e-9));
            long sum = 0L;
            for (int i = a; i <= b; i++) {
                sum += current[i] + older[i];
            }
            return sum;
        }
    }
}
