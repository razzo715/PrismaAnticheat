package sim;

import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.BoatPhysics;
import dev.prisma.ac.physics.CellInfo;
import dev.prisma.ac.physics.CollisionSnapshot;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Boat bench, part B: laps of the bench boat ({@link BoatClient}) judged by the boat engine
 * ({@link BoatPhysics}). Honest laps and edge cases must end with no flag; what the engine does not redo
 * (currents, bubble columns, soul sand, entities, blocks just changed) must be skipped, never flagged; the bench
 * cheats are reported with the numbers they get.
 */
final class BoatLaps {

    static final int L = 1;
    static final int R = 2;
    static final int U = 4;
    static final int D = 8;

    /** The widest snapshot the bench builds (blocks to each side). Beyond it the engine does not see the move. */
    private static final int CAP = 12;

    private static int honestLaps;
    private static long honestTicks;
    private static long honestJudged;
    private static int honestFlags;

    private BoatLaps() {
    }

    // =====================================================================
    //  The blocks the server sees
    // =====================================================================

    /**
     * The bench world as the server's sampler reads it, kept per cell (the bench source builds a key for every
     * cell it is asked), plus cells the bench boat's world does not have: a current, a bubble column.
     */
    static final class Blocks implements BlockSource {
        private final BenchBlocks base;
        private final Map<Long, CellInfo> cache = new HashMap<>();
        private final Map<Long, CellInfo> overlay = new HashMap<>();

        Blocks(World world) {
            base = new BenchBlocks(world);
        }

        void put(int x, int y, int z, CellInfo cell) {
            overlay.put(key(x, y, z), cell);
        }

        boolean overlaid(int x, int y, int z) {
            return overlay.containsKey(key(x, y, z));
        }

        /** The world changed: read it again. */
        void changed() {
            cache.clear();
        }

        @Override
        public CellInfo cell(int x, int y, int z) {
            long k = key(x, y, z);
            CellInfo over = overlay.get(k);
            if (over != null) {
                return over;
            }
            CellInfo c = cache.get(k);
            if (c == null) {
                c = base.cell(x, y, z);
                cache.put(k, c);
            }
            return c;
        }

        private static long key(int x, int y, int z) {
            return ((long) x & 0x1FFFFFL) << 42 | ((long) y & 0x1FFFFFL) << 21 | ((long) z & 0x1FFFFFL);
        }
    }

    // =====================================================================
    //  One lap
    // =====================================================================

    static final class Lap {
        final BoatClient boat;
        final Blocks blocks;
        final BoatPhysics.Tracker tracker = new BoatPhysics.Tracker();
        private final ArrayDeque<double[]> trail = new ArrayDeque<>();
        private final Random clock = new Random(126L);
        /** How many ticks behind the boat the server's snapshot is taken. */
        int lag;
        /** Packets that arrive in bursts and after pauses, instead of one every 50 ms. */
        boolean jitter;
        long hold = 300L;
        long now = 1_000_000L;
        private CollisionSnapshot snap;
        private double lastMove;

        int ticks;
        int judged;
        int matched;
        int skipped;
        int warming;
        int flags;
        int blindFlags;
        int firstFlag;
        /** Ticks in which the boat hit a block sideways. */
        int bumps;
        /** ticks that began with the hull touching a current or a bubble column. */
        int forced;
        double maxOffset;
        double maxExcess;
        String flagReason = "";
        final Map<String, Integer> reasons = new TreeMap<>();

        Lap(World world, double x, double y, double z, float yaw) {
            this(world, world, x, y, z, yaw);
        }

        /** {@code client}: the world the boat moves in. {@code seen}: the world the server reads. */
        Lap(World client, World seen, double x, double y, double z, float yaw) {
            boat = new BoatClient(client, x, y, z, yaw);
            blocks = new Blocks(seen);
        }

        void run(int keys, int count) {
            for (int i = 0; i < count; i++) {
                tick(keys, null);
            }
        }

        void tick(int keys) {
            tick(keys, null);
        }

        /** One client tick and its VEHICLE_MOVE. {@code skip}: the caller's reason not to judge it, or null. */
        void tick(int keys, String skip) {
            trail.addLast(new double[]{boat.x, boat.y, boat.z});
            while (trail.size() > lag + 1) {
                trail.removeFirst();
            }
            double[] at = trail.peekFirst();
            int radius = Math.min(CAP, 3 + (int) Math.ceil((lag + 1) * (lastMove + 0.06)));
            snap = CollisionSnapshot.build(blocks, at[0], at[1], at[2], radius, 4, 3, now, snap);
            double x = boat.x;
            double z = boat.z;
            if (MountWorlds.inForce(boat.world, x, boat.y, z, 2.0 * BoatClient.HALF, BoatClient.HEIGHT)) {
                forced++;
            }
            boat.tick((keys & L) != 0, (keys & R) != 0, (keys & U) != 0, (keys & D) != 0);
            lastMove = Math.hypot(boat.x - x, boat.z - z);
            if (boat.horizontalCollision) {
                bumps++;
            }
            now += jitter ? pause() : 50L;
            count(tracker.step(boat.x, boat.y, boat.z, boat.yaw, snap, now, hold, skip));
        }

        private long pause() {
            int p = clock.nextInt(100);
            return p < 10 ? 0L : p < 80 ? 50L : p < 95 ? 100L : p < 99 ? 150L : 2000L;
        }

        private void count(BoatPhysics.Verdict v) {
            ticks++;
            if (!v.judged) {
                skipped++;
                reasons.merge(v.reason == null ? "?" : v.reason, 1, Integer::sum);
            } else {
                judged++;
                if (v.flag) {
                    flags++;
                    if (v.blind) {
                        blindFlags++;
                    }
                    if (flags == 1) {
                        firstFlag = ticks;
                        flagReason = v.reason;
                    }
                    maxExcess = Math.max(maxExcess, v.excess);
                } else if (v.warming) {
                    warming++;
                } else {
                    matched++;
                    maxOffset = Math.max(maxOffset, v.offset);
                }
            }
        }

        String line() {
            String s = String.format(
                    "ticks %d (bumps %d): judged %d, skipped %d, warming up %d, flags %d, max offset %.1e",
                    ticks, bumps, judged, skipped, warming, flags, maxOffset);
            if (flags > 0) {
                s += String.format(" | first flag at tick %d (%s), max excess %.4f", firstFlag, flagReason, maxExcess);
            }
            return s;
        }

        String skips() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : reasons.entrySet()) {
                sb.append(sb.length() == 0 ? " [" : ", ").append(e.getKey()).append(' ').append(e.getValue());
            }
            return sb.length() == 0 ? "" : sb + "]";
        }

        /** An honest lap without the skip it needs: the flags it would get. */
        String bare() {
            return String.format("without the skip: flags %d of %d judged", flags, judged);
        }

        String caught() {
            if (flags == 0) {
                return String.format("NOT CAUGHT: flag 0 of %d judged (skipped %d)", judged, skipped);
            }
            return String.format("flags %d of %d judged (%d from the blind limit), first at tick %d, max excess %.4f",
                    flags, judged, blindFlags, firstFlag, maxExcess);
        }
    }

    /** A rider pressing keys at random: each choice is held for a while. */
    static final class Driver {
        private final Random random;
        private int keys;
        private int left;

        Driver(long seed) {
            random = new Random(seed);
        }

        int next() {
            if (left-- <= 0) {
                int p = random.nextInt(100);
                keys = p < 38 ? U : p < 50 ? U | L : p < 62 ? U | R : p < 70 ? L : p < 78 ? R : p < 84 ? D
                        : p < 88 ? U | D : p < 91 ? L | R : p < 94 ? D | L : p < 96 ? D | R : 0;
                left = 3 + random.nextInt(40);
            }
            return keys;
        }
    }

    // =====================================================================
    //  The cases
    // =====================================================================

    static void run() {
        System.out.println("BOAT BENCH - part B: honest laps and edge cases against the boat engine (0 flags)");
        straight();
        randomLand();
        randomIce();
        randomBlueIce();
        stripes();
        randomWater();
        landToWater();
        dropOnLand();
        dropInWater();
        startsUnderWater();
        wallAndSlide();
        iceToLand();
        stopAndGo();
        lagged();
        farBehind();
        rivers();
        curtains();
        columns();
        trenches();
        System.out.printf("HONEST: %d laps, %d ticks, %d judged, flags %d%n", honestLaps, honestTicks, honestJudged,
                honestFlags);
        BoatBench.truth("honest: no flag in all of part B", honestFlags == 0, honestFlags + " flags");

        System.out.println("BOAT BENCH - part B: outside the model (skipped, never flagged)");
        otherVersion();
        bubbles();
        lilyPad();
        slowBlocks();
        mob();
        otherBoat();
        blockRemovedLate();
        blockPlacedLate();

        System.out.println("BOAT BENCH - part B: simulated cheats (the numbers as they are)");
        cheats();
    }

    private static void straight() {
        Lap lap = new Lap(new World().floor(-2, 2, -2, 40, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 300);
        honest("ground: straight ahead from standstill", lap);
    }

    private static void randomLand() {
        World w = arena("STONE", 10);
        w.block(3, 64, 3, "STONE").block(3, 65, 3, "STONE").block(5, 64, -3, "STONE");
        w.slab(-4, 64, 2).slab(-4, 64, 3).carpet(2, 64, -5).carpet(3, 64, -5);
        w.add(new World.Box(-2.625, 64.0, -5.625, -2.375, 65.5, -5.375, "OAK_FENCE"));
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        drive(lap, 11L, 6000);
        honest("ground: random lap among walls, slab, carpet, fence", lap);
    }

    private static void randomIce() {
        Lap lap = new Lap(arena("ICE", 24), 0.5, 64.0, 0.5, 0.0F);
        drive(lap, 12L, 6000);
        honest("ice: random lap in a pen", lap);
    }

    private static void randomBlueIce() {
        Lap lap = new Lap(arena("BLUE_ICE", 30), 0.5, 64.0, 0.5, 0.0F);
        drive(lap, 13L, 6000);
        honest("blue ice: random lap in a pen", lap);
    }

    /** Stone, ice, blue ice and packed ice in patches smaller than the hull: the friction is a mean every tick. */
    private static void stripes() {
        String[] names = {"STONE", "ICE", "BLUE_ICE", "PACKED_ICE"};
        int r = 14;
        World w = walls(new World(), r, 64, 65);
        for (int x = -r - 1; x <= r + 1; x++) {
            for (int z = -r - 1; z <= r + 1; z++) {
                w.block(x, 63, z, names[Math.floorMod(Math.floorDiv(x, 2) + Math.floorDiv(z, 3), 4)]);
            }
        }
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        drive(lap, 14L, 5000);
        honest("stone and ice in patches: mean friction every tick", lap);
    }

    private static void randomWater() {
        World w = pool(12, 1);
        for (int x = 4; x <= 7; x++) {
            for (int z = -6; z <= -3; z++) {
                w.slab(x, 62, z);   // lower slabs with water inside: the hull passes just above them
            }
        }
        Lap lap = new Lap(w, 0.5, 63.2, 0.5, 0.0F);
        drive(lap, 15L, 6000);
        honest("still water: dive from standstill and random lap in a pool", lap);
    }

    private static void landToWater() {
        World w = new World();
        for (int y = 60; y <= 62; y++) {
            w.floor(-4, 4, -3, 9, y, "STONE");
        }
        w.floor(-4, 4, 10, 61, 60, "STONE");
        for (int y = 61; y <= 64; y++) {
            for (int z = 10; z <= 61; z++) {
                w.block(-4, y, z, "STONE").block(4, y, z, "STONE");
            }
            for (int x = -3; x <= 3; x++) {
                w.block(x, y, 61, "STONE");
            }
        }
        w.water(-3, 3, 61, 62, 10, 60);
        Lap lap = new Lap(w, 0.5, 63.0, 0.5, 0.0F);
        lap.run(U, 420);
        honest("from the bank to the water: slides down the edge and sails", lap);
    }

    private static void dropOnLand() {
        World w = new World().floor(-3, 3, -3, 10, 63, "STONE").floor(-3, 3, 11, 60, 59, "STONE");
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 260);
        honest("drop: fall of 4 blocks onto the ground", lap);
    }

    private static void dropInWater() {
        World w = new World();
        w.floor(-4, 4, -3, 9, 70, "STONE");
        w.floor(-4, 4, 10, 61, 60, "STONE");
        for (int y = 61; y <= 68; y++) {
            for (int z = 10; z <= 61; z++) {
                w.block(-4, y, z, "STONE").block(4, y, z, "STONE");
            }
            for (int x = -3; x <= 3; x++) {
                w.block(x, y, 61, "STONE");
                if (y < 70) {
                    w.block(x, y, 9, "STONE");
                }
            }
        }
        w.water(-3, 3, 61, 66, 10, 60);
        Lap lap = new Lap(w, 0.5, 71.0, 0.5, 0.0F);
        lap.run(U, 420);
        honest("drop: fall of 4 blocks into deep water", lap);
    }

    private static void startsUnderWater() {
        World w = pool(6, 5);
        Lap lap = new Lap(w, 0.5, 59.0, 0.5, 0.0F);
        lap.run(0, 60);
        lap.run(U, 200);
        lap.run(U | L, 200);
        honest("underwater: starts on the bottom, rises and sails", lap);
    }

    private static void wallAndSlide() {
        World w = new World().floor(-30, 30, -3, 22, 63, "STONE");
        for (int x = -30; x <= 30; x++) {
            w.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
        }
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 260);
        lap.run(U | L, 60);
        lap.run(U, 200);
        lap.run(U | R, 80);
        lap.run(U, 150);
        lap.run(D, 100);
        honest("wall: into it, slanting along the wall, away in reverse", lap);
    }

    private static void iceToLand() {
        World w = new World().floor(-2, 2, -2, 55, 63, "ICE").floor(-2, 2, 56, 140, 63, "STONE");
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 60);
        lap.run(0, 200);
        lap.run(U, 100);
        honest("from ice to stone: braking and restart", lap);
    }

    /** Coasting on ice until the boat is slower than the move the game ignores, then off again. */
    private static void stopAndGo() {
        World w = new World().floor(-2, 2, -2, 280, 63, "ICE");
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 40);
        lap.run(0, 700);
        lap.run(U, 100);
        honest("ice: slides to a full stop and starts again", lap);
    }

    private static void lagged() {
        for (int lag = 1; lag <= 3; lag++) {
            Lap lap = new Lap(arena("STONE", 10), 0.5, 64.0, 0.5, 0.0F);
            lap.lag = lag;
            lap.jitter = true;
            drive(lap, 20L + lag, 4000);
            honest("ground: snapshot behind by " + lag + " ticks, packets in bursts", lap);
        }
        Lap ice = new Lap(arena("ICE", 24), 0.5, 64.0, 0.5, 0.0F);
        ice.lag = 2;
        ice.jitter = true;
        drive(ice, 24L, 4000);
        honest("ice: snapshot 2 ticks behind, packets in bursts", ice);
        Lap water = new Lap(pool(12, 1), 0.5, 63.2, 0.5, 0.0F);
        water.lag = 2;
        water.jitter = true;
        drive(water, 25L, 4000);
        honest("water: snapshot 2 ticks behind, packets in bursts", water);
    }

    /** The snapshot is too far behind for a fast boat: the moves that leave it are skipped. */
    private static void farBehind() {
        Lap lap = new Lap(arena("BLUE_ICE", 30), 0.5, 64.0, 0.5, 0.0F);
        lap.lag = 6;
        lap.jitter = true;
        drive(lap, 26L, 4000);
        honest("blue ice: snapshot 6 ticks behind (too far)", lap);
        BoatBench.truth("blue ice, 6 ticks behind: the ticks outside the snapshot skipped", lap.skipped > 0,
                "no tick skipped");
    }

    // ---- the currents and the bubble columns ----

    /** Rivers 1 and 2 deep at random, with the snapshot behind and the packets in bursts too. */
    private static void rivers() {
        for (int depth = 1; depth <= 2; depth++) {
            Lap lap = new Lap(river(depth), 0.5, 64.2, 0.5, 0.0F);
            drive(lap, 80L + depth, 6000);
            forced("current: river depth " + depth + ", random lap between the banks", lap);
        }
        Lap late = new Lap(river(2), 0.5, 64.2, 0.5, 0.0F);
        late.lag = 2;
        late.jitter = true;
        drive(late, 83L, 6000);
        forced("current: river 2 deep, snapshot 2 ticks behind, packets in bursts", late);
        Lap straight = new Lap(river(1), -20.5, 64.2, 0.5, 270.0F);
        straight.run(U, 300);
        straight.run(0, 300);
        straight.run(D, 200);
        straight.run(U | L, 200);
        forced("current: river 1 deep, along the current, still, backwards, in circles", straight);
    }

    /** Curtains of falling water across the river 2 deep: under them the boat is covered and sinks a little. */
    private static void curtains() {
        Lap lap = new Lap(curtainRiver(), 0.5, 64.2, 0.5, 0.0F);
        drive(lap, 84L, 6000);
        forced("waterfalls on the river 2 deep: under the falling water", lap);
    }

    /**
     * Pools 3 and 5 deep full of up and down columns, part of them under a ceiling of slabs: at the open surface a
     * column moves nothing, under the ceiling it pushes, a down column pulls the boat to the bottom, an up one brings
     * it back.
     */
    private static void columns() {
        int[] depths = {3, 5};
        for (int depth : depths) {
            Lap lap = new Lap(columnPool(depth), 0.5, 63.2, 0.5, 0.0F);
            drive(lap, 85L + depth, 6000);
            forced("bubble columns: pool depth " + depth + ", partly under a slab ceiling", lap);
        }
        Lap late = new Lap(columnPool(3), 0.5, 63.2, 0.5, 0.0F);
        late.lag = 2;
        late.jitter = true;
        drive(late, 89L, 6000);
        forced("bubble columns: pool 3 deep, snapshot 2 ticks behind, packets in bursts", late);
    }

    /** Trenches of columns in a stone floor: the boat slides off the bank into them and drives along. */
    private static void trenches() {
        Lap lap = new Lap(MountWorlds.bubbleTrenches(arena("STONE", 24), -24, 24, -24, 24), 0.5, 64.2, 0.5, 0.0F);
        drive(lap, 90L, 6000);
        forced("bubble columns in trenches between stone banks", lap);
    }

    // ---- outside the model ----

    /** a client whose rules for the forces are not known: the ticks in a current or a column are skipped. */
    private static void otherVersion() {
        Lap lap = new Lap(river(1), 0.5, 64.2, 0.5, 0.0F);
        lap.tracker.forces(false);
        drive(lap, 81L, 2000);
        outside("current: client with unknown rules (26.x on 1.21.11)", lap);
    }

    private static void bubbles() {
        World w = channel();
        Lap lap = new Lap(w, 0.5, 63.2, 0.5, 0.0F);
        lap.blocks.put(0, 62, 25, CellInfo.fromName("BUBBLE_COLUMN", CellInfo.NO_BOXES, false));
        lap.run(U, 500);
        outside("bubble column on the route", lap);
    }

    /** A lily pad stops the boat until the server breaks it; the client sees it go a few ticks later. */
    private static void lilyPad() {
        World seen = channel();
        seen.add(new World.Box(0.0625, 63.0, 25.0625, 0.9375, 63.09375, 25.9375, "LILY_PAD"));
        World client = seen.copy();
        Lap lap = new Lap(client, seen, 0.5, 63.2, 0.5, 0.0F);
        for (int t = 0; t < 500; t++) {
            if (t == 300) {
                seen.remove(0, 63, 25);
                lap.blocks.changed();
            }
            if (t == 303) {
                client.remove(0, 63, 25);
            }
            lap.tick(U);
        }
        outside("lily pad: stops the boat, then the server breaks it", lap);
    }

    /**
     * Slime, honey and soul sand under the hull. The bench boat does the slowing of honey and soul sand; the
     * slowing of slime it does not do (the engine does not look at those ticks either way).
     */
    private static void slowBlocks() {
        World w = new World().floor(-2, 2, -2, 9, 63, "STONE").floor(-2, 2, 10, 14, 63, "SLIME_BLOCK")
                .floor(-2, 2, 25, 70, 62, "STONE");
        for (int x = -2; x <= 2; x++) {
            for (int z = 15; z <= 19; z++) {
                w.honey(x, 63, z);
            }
            for (int z = 20; z <= 24; z++) {
                w.soulSand(x, 63, z);
            }
        }
        Lap lap = new Lap(w, 0.5, 64.0, 0.5, 0.0F);
        lap.run(U, 700);
        outside("slime, honey and soul sand under the boat", lap);
    }

    /** A mob pushes the boat for some ticks. The caller knows it is near and says so, one tick longer. */
    private static void mob() {
        for (int pass = 0; pass < 2; pass++) {
            boolean told = pass == 0;
            Lap lap = new Lap(new World().floor(-4, 4, -3, 80, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
            for (int t = 0; t < 300; t++) {
                boolean near = t >= 100 && t <= 110;
                lap.tick(U, told && (near || t == 111) ? "entita' vicina" : null);
                if (near) {
                    lap.boat.vx += 0.02;
                }
            }
            if (told) {
                outside("bump with a mob: 11 ticks of pushes, told by the caller", lap);
            } else {
                note("bump with a mob, if the caller does not say so", lap.bare());
            }
        }
    }

    /** Another boat is a wall only the client has. */
    private static void otherBoat() {
        for (int pass = 0; pass < 2; pass++) {
            boolean told = pass == 0;
            World seen = new World().floor(-4, 4, -3, 80, 63, "STONE");
            World client = seen.copy();
            client.add(new World.Box(0.5 - BoatClient.HALF, 64.0, 20.0 - BoatClient.HALF, 0.5 + BoatClient.HALF,
                    64.0 + BoatClient.HEIGHT, 20.0 + BoatClient.HALF, "BOAT"));
            Lap lap = new Lap(client, seen, 0.5, 64.0, 0.5, 0.0F);
            boolean wasNear = false;
            for (int t = 0; t < 420; t++) {
                boolean near = Math.hypot(lap.boat.x - 0.5, lap.boat.z - 20.0) < 3.0;
                lap.tick(t < 260 ? U : D | L, told && (near || wasNear) ? "entita' vicina" : null);
                wasNear = near;
            }
            if (told) {
                outside("bump with another boat, told by the caller", lap);
            } else {
                note("bump with another boat, if the caller does not say so", lap.bare());
            }
        }
    }

    /** The server removes a wall the boat is pushing against; the client goes on seeing it for four ticks. */
    private static void blockRemovedLate() {
        for (int pass = 0; pass < 2; pass++) {
            World seen = new World().floor(-3, 3, -3, 80, 63, "STONE");
            for (int x = -3; x <= 3; x++) {
                seen.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
            }
            World client = seen.copy();
            Lap lap = new Lap(client, seen, 0.5, 64.0, 0.5, 0.0F);
            lap.hold = pass == 0 ? 300L : 0L;
            for (int t = 0; t < 400; t++) {
                if (t == 220 || t == 224) {
                    World target = t == 220 ? seen : client;
                    for (int x = -3; x <= 3; x++) {
                        target.remove(x, 64, 20);
                        target.remove(x, 65, 20);
                    }
                    lap.blocks.changed();
                }
                lap.tick(U);
            }
            if (pass == 0) {
                outside("wall removed by the server, the client sees it 4 ticks later", lap);
            } else {
                note("wall removed by the server, without the wait on changed blocks", lap.bare());
            }
        }
    }

    /** The server puts a block right in front of the bow; the client drives on through it for four ticks. */
    private static void blockPlacedLate() {
        for (int pass = 0; pass < 2; pass++) {
            World seen = new World().floor(-3, 3, -3, 80, 63, "STONE");
            World client = seen.copy();
            Lap lap = new Lap(client, seen, 0.5, 64.0, 0.5, 0.0F);
            lap.hold = pass == 0 ? 300L : 0L;
            int z = 0;
            for (int t = 0; t < 300; t++) {
                if (t == 100) {
                    z = (int) Math.floor(lap.boat.z + BoatClient.HALF) + 1;
                }
                if (t == 100 || t == 104) {
                    World target = t == 100 ? seen : client;
                    target.block(0, 64, z, "STONE").block(0, 65, z, "STONE");
                    lap.blocks.changed();
                }
                lap.tick(U);
            }
            if (pass == 0) {
                outside("block placed in front of the bow, the client sees it 4 ticks later", lap);
            } else {
                note("block placed in front of the bow, without the wait", lap.bare());
            }
        }
    }

    // ---- cheats ----

    private static void cheats() {
        double[] factors = {1.02, 1.1, 1.5, 2.0};
        for (double f : factors) {
            Lap lap = new Lap(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
            lap.boat.cheatThrust = f;
            lap.run(U, 300);
            cheat("ground: push x" + f, lap);
        }
        Lap ice = new Lap(new World().floor(-2, 2, -2, 700, 63, "ICE"), 0.5, 64.0, 0.5, 0.0F);
        ice.boat.cheatThrust = 1.1;
        ice.run(U, 300);
        cheat("ice: push x1.1", ice);

        Lap water = new Lap(channel(), 0.5, 63.2, 0.5, 0.0F);
        water.run(0, 60);
        water.boat.cheatThrust = 1.5;
        water.run(U, 90);
        cheat("water: push x1.5", water);

        Lap arena = new Lap(arena("STONE", 10), 0.5, 64.0, 0.5, 0.0F);
        arena.boat.cheatThrust = 1.1;
        drive(arena, 31L, 3000);
        cheat("ground: push x1.1 in a random lap", arena);

        Lap slick = new Lap(new World().floor(-2, 2, -2, 700, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        slick.boat.cheatFriction = 0.98F;
        slick.run(U, 300);
        cheat("ground: ice friction on stone", slick);

        Lap lift = new Lap(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        lift.boat.cheatLift = 0.05;
        lift.run(U, 100);
        cheat("ground: the boat rises (0.05 per tick)", lift);

        World ledge = new World().floor(-3, 3, -3, 10, 63, "STONE").floor(-3, 3, 11, 120, 43, "STONE");
        Lap glide = new Lap(ledge, 0.5, 64.0, 0.5, 0.0F);
        glide.boat.cheatLift = 0.03;
        glide.run(U, 300);
        cheat("drop: braked fall (0.03 less per tick)", glide);

        // the currents and the columns are redone now
        Lap thrust = new Lap(river(1), 0.5, 64.2, 0.5, 0.0F);
        thrust.boat.cheatThrust = 1.5;
        drive(thrust, 91L, 3000);
        cheat("current: push x1.5 in the river", thrust);
        double[] currents = {0.0, 0.5, 2.0};
        for (double f : currents) {
            Lap lap = new Lap(river(1), 0.5, 64.2, 0.5, 0.0F);
            lap.boat.cheatCurrent = f;
            drive(lap, 92L, 3000);
            cheat(f == 0.0 ? "current: the boat ignores it" : "current: push x" + f, lap);
        }
        Lap noBubbles = new Lap(columnPool(3), 0.5, 63.2, 0.5, 0.0F);
        noBubbles.boat.cheatNoBubbles = true;
        drive(noBubbles, 93L, 3000);
        cheat("bubble columns: the boat ignores them", noBubbles);
        Lap half = new Lap(columnPool(3), 0.5, 63.2, 0.5, 0.0F);
        half.boat.cheatBubble = 0.5;
        drive(half, 93L, 3000);
        cheat("bubble columns: half the push", half);
        Lap top = new Lap(columnPool(3), 0.5, 63.2, 0.5, 0.0F);
        top.boat.cheatBubbleTop = true;
        drive(top, 93L, 3000);
        cheat("bubble columns: they push from above too, as for a player", top);
    }

    // =====================================================================
    //  Worlds and helpers
    // =====================================================================

    /** A floor of one block with a wall two blocks high around it. */
    static World arena(String ground, int r) {
        return walls(new World().floor(-r - 1, r + 1, -r - 1, r + 1, 63, ground), r, 64, 65);
    }

    private static World walls(World w, int r, int y0, int y1) {
        for (int y = y0; y <= y1; y++) {
            for (int i = -r - 1; i <= r + 1; i++) {
                w.block(i, y, -r - 1, "STONE").block(i, y, r + 1, "STONE");
            }
            for (int i = -r; i <= r; i++) {
                w.block(-r - 1, y, i, "STONE").block(r + 1, y, i, "STONE");
            }
        }
        return w;
    }

    /** A walled pool of still water, {@code depth} blocks deep, with its surface in the cells at y 62. */
    static World pool(int r, int depth) {
        int bottom = 62 - depth;
        World w = new World().floor(-r - 1, r + 1, -r - 1, r + 1, bottom, "STONE");
        walls(w, r, bottom + 1, 64);
        return w.water(-r, r, bottom + 1, 62, -r, r);
    }

    /** A long walled channel of still water, one block deep. */
    static World channel() {
        return channel(90);
    }

    /** The channel, with its water up to {@code end} along z. */
    static World channel(int end) {
        World w = new World().floor(-4, 4, -4, end + 1, 61, "STONE");
        for (int y = 62; y <= 64; y++) {
            for (int z = -4; z <= end + 1; z++) {
                w.block(-4, y, z, "STONE").block(4, y, z, "STONE");
            }
            for (int x = -3; x <= 3; x++) {
                w.block(x, y, -4, "STONE").block(x, y, end + 1, "STONE");
            }
        }
        return w.water(-3, 3, 62, 62, -3, end);
    }

    /**
     * a river 13 cells wide from wall to wall of an arena, {@code depth} deep, flowing along +x in
     * stretches of eight levels ({@link MountWorlds#river}): its surface in the cells at y 63, the banks a block above.
     */
    static World river(int depth) {
        return MountWorlds.river(arena("STONE", 24), -24, 24, -6, 6, depth, false);
    }

    /**
     * the river 2 deep with a curtain of falling water across it every eight cells (y 64 to 66, sources at
     * y 67), a stone wall on its +x side from y 65 up, above the boat: the cells against it push down.
     */
    static World curtainRiver() {
        World w = river(2);
        for (int x = -20; x <= 20; x += 8) {
            w.water(x, x, 64, 67, -6, 6).level(x, x, 64, 66, -6, 6, 8);
            for (int y = 65; y <= 67; y++) {
                for (int z = -6; z <= 6; z++) {
                    w.block(x + 1, y, z, "STONE");
                }
            }
        }
        return w;
    }

    /**
     * a pool of radius 12 and {@code depth} cells full of up and down columns
     * ({@link MountWorlds#bubblePool}), with a ceiling of top slabs over the water for x from 3 up (y 63.5 to 64: a
     * floating boat, its top at 63.09, passes under it): there the cell above a column is not empty, and the columns
     * push the boat from inside.
     */
    static World columnPool(int depth) {
        World w = MountWorlds.bubblePool(pool(12, depth), 12, depth);
        for (int x = 3; x <= 12; x++) {
            for (int z = -12; z <= 12; z++) {
                w.add(new World.Box(x, 63.5, z, x + 1, 64.0, z + 1, "SLAB"));
            }
        }
        return w;
    }

    private static void drive(Lap lap, long seed, int ticks) {
        Driver driver = new Driver(seed);
        for (int t = 0; t < ticks; t++) {
            lap.tick(driver.next());
        }
    }

    /** An honest lap: no flag, and the engine did judge it. */
    private static void honest(String name, Lap lap) {
        honestLaps++;
        honestTicks += lap.ticks;
        honestJudged += lap.judged;
        honestFlags += lap.flags;
        BoatBench.report(lap.flags == 0 && lap.judged > 0, name, lap.line());
    }

    /** an honest lap that also spent at least 300 ticks touching a current or a column. */
    private static void forced(String name, Lap lap) {
        honestLaps++;
        honestTicks += lap.ticks;
        honestJudged += lap.judged;
        honestFlags += lap.flags;
        BoatBench.report(lap.flags == 0 && lap.judged > 0 && lap.forced >= 300, name,
                lap.line() + ", in a force " + lap.forced + lap.skips());
    }

    /** A case outside the model: no flag, and the ticks it is about were skipped. */
    private static void outside(String name, Lap lap) {
        BoatBench.report(lap.flags == 0 && lap.skipped > 2, name, lap.line() + lap.skips());
    }

    private static void cheat(String name, Lap lap) {
        System.out.printf("%-6s %-58s %s%n", "CHEAT", name, lap.caught());
    }

    private static void note(String name, String detail) {
        System.out.printf("%-6s %-58s %s%n", "NOTE", name, detail);
    }
}
