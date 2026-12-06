package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.PigPhysicsCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Pig bench. Part A: the bench pig ({@link Client} with {@code pigSteered}) and the boost of the carrot
 * on a stick against numbers worked out here from the game's constants. Part B: the bench pig through the real check
 * ({@link PigPhysicsCheck}) with the two threads in the server's order: the server's boost and the client's boost
 * are counted apart (the client starts its boost when the synced data reaches it), honest rides must end with no
 * flag, a boost only the client holds must be followed, the moments out of model must be skipped, and the bench
 * cheats are reported.
 */
public final class PigBench {

    /** Pig box (EntityType.PIG): 0.9 x 0.9. */
    private static final float WIDTH = 0.9F;
    private static final float HEIGHT = 0.9F;
    /** The pig's MOVEMENT_SPEED. */
    private static final double ATTR = 0.25;

    private static int failures;
    private static int checks;

    private static int honestRides;
    private static long honestPackets;
    private static long honestJudged;
    private static long honestOdd;
    private static int honestFlags;
    private static int honestBoosts;
    private static int phantomRides;
    private static int phantomLocked;
    private static int phantomLockMax;

    private static int cheats;
    private static int cheatsCaught;
    private static final List<String> cheatLines = new ArrayList<>();

    private PigBench() {
    }

    public static void main(String[] args) {
        System.out.println("PIG BENCH - part A: the bench pig and the carrot boost against the vanilla 1.21.11 numbers");
        numbers();
        straight();
        sinks();
        System.out.println("PIG BENCH - part B: the bench pig in the real check (pigphysics)");
        honest();
        forces();
        phantoms();
        skips();
        cheats();
        System.out.println();
        System.out.printf("HUMANS: %d rides, %d packets, %d ticks judged, %d odd ticks, %d boosts, pigphysics flags"
                + " %d%n", honestRides, honestPackets, honestJudged, honestOdd, honestBoosts, honestFlags);
        System.out.printf("BOOSTS ONLY THE CLIENT HOLDS: %d rides, locked %d, at most %d packets to lock them%n",
                phantomRides, phantomLocked, phantomLockMax);
        System.out.printf("CHEATS: %d cases, caught by pigphysics %d%n", cheats, cheatsCaught);
        for (String line : cheatLines) {
            System.out.println("  " + line);
        }
        System.out.println(failures == 0 ? "PIG BENCH: ALL OK (" + checks + " checks)"
                : "PIG BENCH: " + failures + " CHECKS FAILED out of " + checks);
        System.exit(failures == 0 ? 0 : 1);
    }

    // =====================================================================
    //  Part A
    // =====================================================================

    /** The bench's own boost factor: 1 + 1.15 sin(time / total * pi), the 1.21.11 sine table. */
    static float factor(int time, int total) {
        return 1.0F + 1.15F * BoatClient.sin((double) ((float) time / (float) total * 3.1415927F));
    }

    private static void numbers() {
        near("ridden speed without boost (0.25 x 0.225)", PigPhysics.riddenSpeed(ATTR, 1.0F), 0.05625, 1.0E-7);
        near("boost halfway (2.15 times)", PigPhysics.boostFactor(300, 600), 2.15, 1.0E-6);
        boolean same = true;
        for (int total = 140; total <= 980; total += 7) {
            for (int t = 1; t <= total + 1; t++) {
                same &= PigPhysics.boostFactor(t, total) == factor(t, total);
            }
        }
        truth("boost curve equal to the bench's (every length 140-980)", same, "");
        truth("outside the boost: 1", PigPhysics.boostFactor(0, 600) == 1.0F && PigPhysics.boostFactor(602, 600) == 1.0F
                && PigPhysics.boostFactor(5, 0) == 1.0F, "");
        List<Float> none = PigPhysics.speeds(ATTR, 0, 0);
        List<Float> some = PigPhysics.speeds(ATTR, 10, 300);
        truth("speeds tried: without boost one, with the boost also the 4 counts ahead",
                none.size() == 1 && some.size() == 5 && some.get(0) == PigPhysics.riddenSpeed(ATTR, 1.0F)
                        && some.get(1) == PigPhysics.riddenSpeed(ATTR, factor(10, 300)), none + " " + some);
    }

    /** Whatever the keys, the pig goes straight ahead along the rider's view at its ridden speed. */
    private static void straight() {
        double[] end = new double[4];
        float[][] keys = {{1, 0}, {0, 0}, {-1, 0}, {0, 1}};
        for (int i = 0; i < keys.length; i++) {
            Client p = pigOn(lane(), 0.5, 64.0, 0.5);
            for (int t = 0; t < 100; t++) {
                p.tick(Client.Input.of(keys[i][0], keys[i][1], false, false));
            }
            end[i] = p.z;
            if (Math.abs(p.x - 0.5) > 1.0E-9) {
                end[i] = Double.NaN;
            }
        }
        truth("straight whatever the key (forward, nothing, backward, sideways)", end[0] == end[1] && end[1] == end[2]
                && end[2] == end[3] && end[0] > 10.0, String.format("z after 100 ticks %.4f", end[0]));
        // steady speed on stone: v = s / (1 - 0.6 * 0.91), the move of a tick
        Client p = pigOn(lane(), 0.5, 64.0, 0.5);
        double z0 = 0;
        for (int t = 0; t < 200; t++) {
            z0 = p.z;
            p.tick(Client.Input.of(1.0F, 0.0F, false, false));
        }
        near("steady step on stone (0.05625 / 0.454)", p.z - z0, 0.05625F / (1.0 - 0.6F * 0.91F), 1.0E-6);
    }

    /** The pig does not float with its rider: in deep water it sinks, a horse would rise. */
    private static void sinks() {
        Client p = pigOn(BoatLaps.pool(30, 4), 0.5, 63.0, 0.5);
        double low = p.y;
        for (int t = 0; t < 200; t++) {
            p.tick(Client.Input.of(1.0F, 0.0F, false, false));
            low = Math.min(low, p.y);
        }
        truth("in deep water the pig sinks", low < 60.5, String.format("lowest y %.3f", low));
    }

    private static Client pigOn(World w, double x, double y, double z) {
        Client p = new Client(w, x, y, z);
        p.mountHorse((float) PigPhysics.riddenSpeed(ATTR, 1.0F), 0.42, WIDTH, HEIGHT);
        p.pigSteered = true;
        p.horseFloats = false;
        p.speedAttr = PigPhysics.riddenSpeed(ATTR, 1.0F);
        return p;
    }

    private static World lane() {
        return new World().floor(-4, 4, -4, 500, 63, "STONE");
    }

    // =====================================================================
    //  The ride through the check
    // =====================================================================

    static final class Ride {
        final Client pig;
        final World world;
        final BoatLaps.Blocks blocks;
        final PlayerData data;
        final MovementContext c;
        final PigPhysicsCheck check;
        final Random rnd;
        /** A mob or another vehicle close to the pig, as the sampler would say. */
        boolean disturbed;
        /** Ticks between the server's boost and the client's (the synced data on its way): one at least. */
        int lag = 1;

        // the server's boost (ItemBasedSteering on the server)
        boolean sBoosting;
        int sTime;
        int sTotal;
        /** PigSampler: the pig's last boost length. */
        int lastTotal;
        // the client's boost
        boolean cBoosting;
        int cTime;
        int cTotal;
        /** Ticks until the client starts the boost the server started, -1 none. */
        int cStartIn = -1;
        int cStartTotal;

        /** Cheats: the client's boost factor held at this value (NaN: none). */
        float heldFactor = Float.NaN;
        /** Cheat: the client boosts on its own (the server knows nothing). */
        boolean ownBoost;

        private Client.Input prev = Client.Input.of(1.0F, 0.0F, false, false);

        int packets;
        int judged;
        int skipped;
        int warming;
        int odd;
        int flags;
        int boosts;
        int horseJudged;
        int phantomStart = -1;
        int lockedAfter = -1;
        String flagInfo = "";
        final Map<String, Integer> reasons = new TreeMap<>();

        Ride(World w, double x, double y, double z, long seed) {
            Clock.set(1_000_000_000L);
            world = w;
            pig = pigOn(w, x, y, z);
            blocks = new BoatLaps.Blocks(w);
            rnd = new Random(seed);
            data = new PlayerData(new java.util.UUID(152L, seed), "maiale");
            c = data.getContext();
            c.vehicleId = 152;
            c.vehicleTypeName = "PIG";
            c.vehicleControl = MovementContext.CONTROL_YES;
            c.vehicleMountedAt = Clock.millis() - 10_000L;
            data.setInVehicle(true);
            data.onTickEnd();
            check = data.getPigPhysicsCheck();
            Check.testSink = (from, info) -> {
                if (from == check) {
                    flags++;
                    if (flags == 1) {
                        flagInfo = info;
                    }
                }
            };
        }

        /** The pig's values as the main thread reads them (HorseSampler for the pig, then PigSampler). */
        List<HorsePhysics.Mount> mounts() {
            HorsePhysics.Mount base = new HorsePhysics.Mount(0.0F, 0.42, pig.gravity, 0.6, WIDTH, HEIGHT,
                    pig.jumpBoost, pig.levitation, pig.slowFalling, false, false, 0.0, 0.0, false);
            List<HorsePhysics.Mount> out = new ArrayList<>();
            for (float s : PigPhysics.speeds(ATTR, sBoosting ? sTime : 0, sBoosting ? sTotal : 0)) {
                out.add(base.steered(s));
            }
            return out;
        }

        /** PigSampler.phantomTotal. */
        int phantomTotal() {
            if (sBoosting) {
                lastTotal = sTotal;
                return 0;
            }
            return lastTotal;
        }

        /** The rider uses the carrot on a stick (Pig.boost: not while the server counts a boost). */
        boolean useStick() {
            if (sBoosting) {
                return false;
            }
            sBoosting = true;
            sTime = 0;
            sTotal = 140 + rnd.nextInt(841);
            if (sTotal != lastTotal) {
                // the client starts a boost only when the length in the synced data changes
                cStartIn = lag;
                cStartTotal = sTotal;
            }
            boosts++;
            return true;
        }

        /** The client sees a pig again: a full boost of the last length starts, the server has none. */
        void phantom(int total) {
            lastTotal = total;
            cBoosting = true;
            cTime = 0;
            cTotal = total;
            phantomStart = packets;
            lockedAfter = -1;
        }

        /** One server tick: the sampler, the server's boost, one client tick with its boost, its packet. */
        void tick() {
            Clock.set(Clock.millis() + 50L);
            c.fastLava = world.fastLavaUnknown ? -1 : world.fastLava ? 1 : 0; // as the main thread's sampler
            check.phantom(phantomTotal(), ATTR);
            if (check.range() != null) {
                check.sample(blocks, disturbed, mounts());
            }
            // the server's pig: ItemBasedSteering.tickBoost while its rider steers it
            if (sBoosting && sTime++ > sTotal) {
                sBoosting = false;
            }
            // the client's pig
            if (cStartIn >= 0 && cStartIn-- == 0) {
                cBoosting = true;
                cTime = 0;
                cTotal = cStartTotal;
                cStartIn = -1;
            }
            if (ownBoost && !cBoosting) {
                // the cheat: a new boost as soon as the last one ends, the server knows nothing
                cBoosting = true;
                cTime = 0;
            }
            if (cBoosting && cTime++ > cTotal) {
                cBoosting = false;
            }
            float f = cBoosting ? factor(cTime, cTotal) : 1.0F;
            if (!Float.isNaN(heldFactor)) {
                f = heldFactor;
            }
            pig.speedAttr = PigPhysics.riddenSpeed(ATTR, f);
            pig.tick(prev);
            c.inputKnown = true;
            c.inputForward = prev.forward;
            c.inputSideways = prev.strafe;
            data.handleVehicleMove(pig.x, pig.y, pig.z, pig.yaw);
            data.onTickEnd();
            count(check.getLastVerdict());
            HorsePhysics.Verdict horse = data.getHorsePhysicsCheck().getLastVerdict();
            if (horse != null && horse.judged) {
                horseJudged++;
            }
            if (phantomStart >= 0 && lockedAfter < 0 && !check.getPhantomCounts().isEmpty()) {
                lockedAfter = packets - phantomStart;
            }
        }

        /**
         * A rider: the yaw drifting up to {@code turn} degrees a tick, now and then a sharp turn, the keys at random
         * (they do not move a pig), the stick used {@code boosts} in a thousand per tick while not boosting.
         */
        void drive(int ticks, double turn, int boostRate) {
            for (int i = 0; i < ticks; i++) {
                pig.yaw += (float) ((rnd.nextDouble() * 2.0 - 1.0) * turn);
                if (rnd.nextInt(100) == 0) {
                    pig.yaw += (float) (rnd.nextInt(181) - 90);
                }
                if (boostRate > 0 && rnd.nextInt(1000) < boostRate) {
                    useStick();
                }
                if (rnd.nextInt(20) == 0) {
                    prev = Client.Input.of((float) (rnd.nextInt(3) - 1), (float) (rnd.nextInt(3) - 1), false,
                            false);
                }
                tick();
            }
        }

        private void count(HorsePhysics.Verdict v) {
            packets++;
            if (v == null || !v.judged) {
                skipped++;
                reasons.merge(v == null || v.reason == null ? "?" : v.reason, 1, Integer::sum);
                return;
            }
            judged++;
            if (v.flag) {
                odd++;
            } else if (v.warming) {
                warming++;
            }
        }

        int skippedFor(String reason) {
            return reasons.getOrDefault(reason, 0);
        }

        String line() {
            StringBuilder sb = new StringBuilder(String.format(
                    "packets %d: judged %d, skipped %d, warming up %d, odd ticks %d, boosts %d, flags %d",
                    packets, judged, skipped, warming, odd, boosts, flags));
            if (phantomStart >= 0) {
                sb.append(lockedAfter >= 0 ? ", client boost locked after " + lockedAfter + " packets"
                        : ", client boost NEVER locked");
            }
            boolean first = true;
            for (Map.Entry<String, Integer> e : reasons.entrySet()) {
                sb.append(first ? " [" : ", ").append(e.getKey()).append(' ').append(e.getValue());
                first = false;
            }
            if (flags > 0) {
                sb.append(" first flag: ").append(flagInfo);
            }
            return first ? sb.toString() : sb + "]";
        }
    }

    // =====================================================================
    //  Worlds
    // =====================================================================

    private static World arena(String ground) {
        return high(BoatLaps.arena(ground, 40), 40, 66);
    }

    private static World pool(int r, int depth) {
        return high(BoatLaps.pool(r, depth), r, 65);
    }

    private static World high(World w, int r, int y0) {
        for (int y = y0; y <= 76; y++) {
            for (int i = -r - 1; i <= r + 1; i++) {
                w.block(i, y, -r - 1, "STONE").block(i, y, r + 1, "STONE").block(-r - 1, y, i, "STONE")
                        .block(r + 1, y, i, "STONE");
            }
        }
        return w;
    }

    /** Stone with single blocks, slabs and two-block pillars scattered around. */
    private static World steps(long seed) {
        World w = arena("STONE");
        Random r = new Random(seed);
        for (int i = 0; i < 260; i++) {
            int x = r.nextInt(77) - 38;
            int z = r.nextInt(77) - 38;
            if (Math.abs(x) < 3 && Math.abs(z) < 3) {
                continue;
            }
            int kind = r.nextInt(10);
            if (kind < 5) {
                w.block(x, 64, z, "STONE");
            } else if (kind < 8) {
                w.slab(x, 64, z);
            } else {
                w.block(x, 64, z, "STONE").block(x, 65, z, "STONE");
            }
        }
        return w;
    }

    /** Stone with patches of {@code name} in the floor (soul sand, honey) or above it (cobweb). */
    private static World patches(String name, long seed) {
        World w = arena("STONE");
        Random r = new Random(seed);
        for (int i = 0; i < 40; i++) {
            int x0 = r.nextInt(70) - 35;
            int z0 = r.nextInt(70) - 35;
            int size = 2 + r.nextInt(5);
            for (int x = x0; x < x0 + size; x++) {
                for (int z = z0; z < z0 + size; z++) {
                    if (Math.abs(x) < 3 && Math.abs(z) < 3) {
                        continue;
                    }
                    switch (name) {
                        case "SOUL_SAND" -> {
                            w.set(x, 63, z, "AIR");
                            w.soulSand(x, 63, z);
                        }
                        case "HONEY_BLOCK" -> {
                            w.set(x, 63, z, "AIR");
                            w.honey(x, 63, z);
                        }
                        default -> w.web(x, x, 64, 64, z, z);
                    }
                }
            }
        }
        return w;
    }

    private static World shallow() {
        return arena("STONE").water(-40, 40, 64, 64, -40, 40);
    }

    private static World tower() {
        return arena("STONE").floor(-3, 3, -3, 3, 79, "STONE");
    }

    private static World soulSandFloor() {
        World w = new World();
        for (int x = -41; x <= 41; x++) {
            for (int z = -41; z <= 41; z++) {
                w.soulSand(x, 63, z);
            }
        }
        for (int y = 64; y <= 76; y++) {
            for (int i = -41; i <= 41; i++) {
                w.block(i, y, -41, "STONE").block(i, y, 41, "STONE").block(-41, y, i, "STONE")
                        .block(41, y, i, "STONE");
            }
        }
        return w;
    }

    // =====================================================================
    //  Honest rides
    // =====================================================================

    private static Ride honestRide(String name, Ride ride) {
        honestRides++;
        honestPackets += ride.packets;
        honestJudged += ride.judged;
        honestOdd += ride.odd;
        honestFlags += ride.flags;
        honestBoosts += ride.boosts;
        boolean inside = ride.pig.y > 55.0 && Math.abs(ride.pig.x) < 42.0 && Math.abs(ride.pig.z) < 42.0;
        report(ride.flags == 0 && ride.judged > 0 && inside && ride.horseJudged == 0, name,
                ride.line() + (inside ? "" : " OUT OF THE ARENA")
                        + (ride.horseJudged == 0 ? "" : " JUDGED BY HORSEPHYSICS " + ride.horseJudged));
        return ride;
    }

    private static void honest() {
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, seed);
            r.drive(1500, 6.0, 0);
            honestRide("stone road, no boost (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 10 + seed);
            r.drive(2500, 6.0, 20);
            honestRide("stone road, with the carrot (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 15 + seed);
            r.drive(1500, 40.0, 20);
            honestRide("tight turns (40 degrees a tick), with the carrot (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(steps(seed), 0.5, 64.0, 0.5, 20 + seed);
            r.drive(2000, 8.0, 15);
            honestRide("steps, slabs and pillars, with the carrot (seed " + seed + ")", r);
        }
        for (int lag : new int[]{2, 4, 8, 16, 24}) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 30 + lag);
            r.lag = lag;
            r.drive(3000, 6.0, 25);
            honestRide("boosts with the client " + lag + " ticks late", r);
        }
        for (String ground : new String[]{"ICE", "PACKED_ICE", "BLUE_ICE"}) {
            Ride r = new Ride(arena(ground), 0.5, 64.0, 0.5, 40 + ground.length());
            r.drive(2000, 8.0, 15);
            honestRide("ice " + ground + ", with the carrot", r);
        }
        String[] slow = {"SOUL_SAND", "HONEY_BLOCK", "COBWEB"};
        String[] slowName = {"soul sand", "honey", "cobwebs"};
        for (int i = 0; i < slow.length; i++) {
            for (long seed = 1; seed <= 2; seed++) {
                Ride r = new Ride(patches(slow[i], seed), 0.5, 64.0, 0.5, 50 + 10 * i + seed);
                r.drive(2000, 8.0, 15);
                honestRide(slowName[i] + " in patches, with the carrot (seed " + seed + ")", r);
            }
        }
        {
            Ride r = new Ride(shallow(), 0.5, 64.0, 0.5, 80);
            r.drive(2000, 8.0, 15);
            honestRide("shallow water (one block above the stone), with the carrot", r);
        }
        {
            Ride r = new Ride(pool(30, 2), 0.5, 61.0, 0.5, 81);
            r.drive(2000, 8.0, 15);
            honestRide("deep water 2 blocks (the pig goes to the bottom), with the carrot", r);
        }
        {
            Ride r = new Ride(tower(), 0.5, 80.0, 0.5, 82);
            r.drive(600, 6.0, 15);
            honestRide("fall of 16 blocks, then riding around", r);
        }
        {
            Ride r = new Ride(steps(9L), 0.5, 64.0, 0.5, 83);
            r.drive(500, 6.0, 0);
            r.useStick();
            r.drive(2000, 6.0, 30);
            honestRide("boosts one after the other on the steps", r);
        }
    }

    // =====================================================================
    //  currents and bubble columns
    // =====================================================================

    /**
     * A river {@code depth} deep from wall to wall along z (x -30 to 30), banks of stone at both ends: a pig driven at
     * random runs along the walls, in the river there.
     */
    private static World river(int depth) {
        return MountWorlds.river(arena("STONE"), -30, 30, -40, 40, depth, false);
    }

    /** A pool of radius 12, three deep, full of bubble columns. */
    private static World bubblePool() {
        return MountWorlds.bubblePool(pool(12, 3), 12, 3);
    }

    /** {@link Ride#drive}, one tick at a time: how many ticks the pig's box touched a current or a column. */
    private static int forced(Ride r, int ticks, double turn, int boostRate) {
        int n = 0;
        for (int i = 0; i < ticks; i++) {
            r.drive(1, turn, boostRate);
            if (MountWorlds.inForce(r.world, r.pig.x, r.pig.y, r.pig.z, r.pig.width, r.pig.height)) {
                n++;
            }
        }
        return n;
    }

    private static void forceRide(String name, Ride r, int forced) {
        honestRide(name + " [in the forces " + forced + "]", r);
        if (forced < 300) {
            truth(name + ": too few ticks in the forces", false, "in the forces " + forced);
        }
    }

    private static void forces() {
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(river(1), 0.5, 63.0, 12.5, 90 + seed);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("river flowing from wall to wall, 1 deep, banks at both ends, with the carrot (seed " + seed
                    + ")", r, n);
        }
        {
            Ride r = new Ride(river(2), 0.5, 64.0, 30.5, 93);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("river 2 deep (falling water underneath), with the carrot", r, n);
        }
        {
            Ride r = new Ride(MountWorlds.curtains(arena("STONE"), -36, 40, 8, -40, 40), 0.5, 64.0, 0.5, 94);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("waterfalls against the walls, with the carrot", r, n);
        }
        {
            Ride r = new Ride(bubblePool(), 0.5, 60.0, 0.5, 95);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("bubble columns up and down, 2 to 5 wide, in water 3 deep (inside and on top)", r, n);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(MountWorlds.bubbleTrenches(arena("STONE"), -40, 40, -40, 40), 0.5, 64.0, 0.5, 96 + seed);
            int n = forced(r, 2500, 10.0, 15);
            forceRide("trenches of bubble columns: in and out from the side, with the carrot (seed " + seed + ")", r, n);
        }
        {
            World w = bubblePool();
            w.bubbleUnknown = true;
            Ride r = new Ride(w, 0.5, 60.0, 0.5, 99);
            r.drive(2500, 8.0, 15);
            int unknown = r.skippedFor(Lang.t("colonna di bolle", "bubble column"));
            truth("bubble columns of unknown direction: skipped, no flag", unknown > 0 && r.flags == 0
                    && r.judged > 0, r.line());
        }
    }

    // =====================================================================
    //  The boost only the client holds
    // =====================================================================

    private static Ride phantomRide(String name, Ride ride) {
        phantomRides++;
        if (ride.lockedAfter >= 0) {
            phantomLocked++;
            phantomLockMax = Math.max(phantomLockMax, ride.lockedAfter);
        }
        honestRide(name, ride);
        return ride;
    }

    private static void phantoms() {
        int[] totals = {140, 333, 560, 980};
        for (int i = 0; i < totals.length; i++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 100 + i);
            r.drive(200, 6.0, 0);
            r.phantom(totals[i]);
            r.drive(totals[i] + 300, 6.0, 0);
            phantomRide("boost only the client holds, length " + totals[i] + ", halfway through a ride", r);
        }
        for (int i = 0; i < totals.length; i++) {
            Ride r = new Ride(steps(5L + i), 0.5, 64.0, 0.5, 110 + i);
            r.c.vehicleMountedAt = Clock.millis();
            r.phantom(totals[i]);
            r.drive(totals[i] + 300, 8.0, 0);
            phantomRide("boost only the client holds, length " + totals[i] + ", just mounted, on the steps", r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 120);
            r.drive(100, 6.0, 0);
            r.phantom(700);
            r.drive(250, 6.0, 0);
            r.useStick();
            r.drive(1500, 6.0, 15);
            phantomRide("boost only the client holds, then the carrot (a real boost)", r);
        }
        {
            Ride r = new Ride(patches("SOUL_SAND", 3L), 0.5, 64.0, 0.5, 121);
            r.drive(100, 6.0, 0);
            r.phantom(500);
            r.drive(900, 8.0, 0);
            phantomRide("boost only the client holds on patches of soul sand", r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 122);
            r.drive(100, 6.0, 0);
            r.lastTotal = 600;
            r.drive(1200, 6.0, 0);
            phantomRide("past boost the client does not have (nothing to lock)", r);
        }
    }

    // =====================================================================
    //  Moments out of model
    // =====================================================================

    private static void skips() {
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 130);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehiclePushedAt = Clock.millis();
                r.pig.vx += 0.8;
                r.pig.vy += 0.4;
                r.drive(60, 6.0, 0);
            }
            int pushed = r.skippedFor(Lang.t("maiale spinto dal server", "pig pushed by the server"));
            truth("server pushes: skipped", pushed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 131);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.disturbed = true;
                for (int i = 0; i < 20; i++) {
                    r.pig.vx += 0.05;
                    r.drive(1, 6.0, 0);
                }
                r.disturbed = false;
                r.drive(60, 6.0, 0);
            }
            int close = r.skippedFor(Lang.t("entita' vicina al maiale", "entity close to the pig"));
            truth("mob pushing the pig: skipped", close > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 132);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehicleCorrectedAt = Clock.millis();
                r.pig.x += 0.6;
                r.pig.vx = 0.0;
                r.pig.vz = 0.0;
                r.drive(60, 6.0, 0);
            }
            int fixed = r.skippedFor(Lang.t("maiale corretto dal server", "pig corrected by the server"));
            truth("server corrections: skipped", fixed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 133);
            r.c.vehicleTypeName = "STRIDER";
            r.pig.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0);
            truth("strider: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 134);
            r.c.vehicleControl = MovementContext.CONTROL_NO;
            r.pig.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0);
            truth("passenger not steering: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 135);
            r.c.vehicleMountedAt = Clock.millis();
            r.pig.horseSpeedMul = 1.6;
            r.drive(16, 6.0, 0);
            r.pig.horseSpeedMul = 1.0;
            r.drive(400, 6.0, 0);
            int mounted = r.skippedFor(Lang.t("appena salito", "just mounted"));
            truth("just mounted: the first second skipped, then judged", mounted >= 15 && r.flags == 0
                    && r.judged > 0, r.line());
        }
    }

    // =====================================================================
    //  Cheats
    // =====================================================================

    private interface Setup {
        void apply(Ride ride);
    }

    private static void cheat(String name, boolean expected, World w, double y, int boostRate, Setup setup) {
        Ride r = new Ride(w, 0.5, y, 0.5, 200 + cheats);
        r.drive(60, 6.0, 0);
        setup.apply(r);
        r.drive(1500, 6.0, boostRate);
        cheats++;
        boolean caught = r.flags > 0;
        if (caught) {
            cheatsCaught++;
        }
        cheatLines.add(String.format("%-58s %s (flags %d, odd ticks %d of %d)", name,
                caught ? "CAUGHT" : "NOT CAUGHT", r.flags, r.odd, r.judged));
        if (expected) {
            report(caught, "cheat: " + name, r.line());
        } else {
            System.out.printf("%-6s %-58s %s%n", "INFO", "cheat: " + name, r.line());
        }
    }

    private static void cheats() {
        cheat("speed 1.1x", true, arena("STONE"), 64.0, 0, r -> r.pig.horseSpeedMul = 1.1);
        cheat("speed 1.1x, with the carrot", true, arena("STONE"), 64.0, 20, r -> r.pig.horseSpeedMul = 1.1);
        cheat("speed 1.5x", true, arena("STONE"), 64.0, 0, r -> r.pig.horseSpeedMul = 1.5);
        cheat("speed 1.1x on blue ice", false, arena("BLUE_ICE"), 64.0, 0, r -> r.pig.horseSpeedMul = 1.1);
        cheat("speed 1.2x on blue ice", true, arena("BLUE_ICE"), 64.0, 0, r -> r.pig.horseSpeedMul = 1.2);
        cheat("full boost always, no carrot", true, arena("STONE"), 64.0, 0, r -> r.heldFactor = 2.15F);
        cheat("full boost always, with a past boost", true, arena("STONE"), 64.0, 0, r -> {
            r.lastTotal = 980;
            r.heldFactor = 2.15F;
        });
        cheat("boost at 1.5x always, with a past boost", true, arena("STONE"), 64.0, 0, r -> {
            r.lastTotal = 600;
            r.heldFactor = 1.5F;
        });
        cheat("client boost without the server", true, arena("STONE"), 64.0, 0, r -> {
            r.cBoosting = true;
            r.cTime = 0;
            r.cTotal = 700;
        });
        cheat("client boost repeated at every end", true, arena("STONE"), 64.0, 0, r -> {
            r.phantom(300);
            r.ownBoost = true;
        });
        cheat("rises (+0.02 a tick in the air)", false, steps(3L), 64.0, 0, r -> r.pig.horseLift = 0.02);
        cheat("flies (+0.1 a tick in the air)", true, steps(3L), 64.0, 0, r -> r.pig.horseLift = 0.1);
        cheat("hovers in the air", true, steps(4L), 64.0, 0, r -> r.pig.horseHover = true);
        cheat("floats in deep water like a horse", true, pool(30, 2), 61.0, 0,
                r -> r.pig.horseFloats = true);
        cheat("no slowdown in water", true, pool(30, 2), 61.0, 0, r -> r.pig.cheatWaterDrag = 0.91);
        cheat("no slowdown on soul sand", true, soulSandFloor(), 63.875, 0,
                r -> r.pig.cheatNoSlowBlocks = true);
        // the forces of the world
        cheat("ignores the river current", true, river(1), 63.0, 15, r -> r.pig.cheatCurrent = 0.0);
        cheat("ignores the bubble columns", true, bubblePool(), 60.0, 15, r -> r.pig.cheatBubble = 0.0);
    }

    // =====================================================================
    //  Report
    // =====================================================================

    private static void near(String name, double got, double want, double tolerance) {
        boolean ok = Math.abs(got - want) <= tolerance;
        report(ok, name, "got " + got + ", expected " + want);
    }

    private static void truth(String name, boolean ok, String detail) {
        report(ok, name, detail);
    }

    private static void report(boolean ok, String name, String detail) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-58s %s%n", ok ? "OK" : "ERROR", name, detail);
    }
}
