package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.NoSaddleCheck;
import dev.prisma.ac.check.movement.StriderPhysicsCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.physics.PigPhysics;
import dev.prisma.ac.physics.StriderPhysics;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Strider bench. Part A: the bench strider ({@link Client} with {@code striderSteered}, written from the
 * 1.21.11 Strider on the bench's own world) against numbers worked out here from the game's constants: its ridden
 * speed warm and cold, its attribute, standing and walking on a lava lake, floating up through deep lava. Part B:
 * the bench strider through the real check ({@link StriderPhysicsCheck}) with the two threads in the server's order,
 * as the pig's bench ({@link PigBench}): honest rides on lava, on land and across the shore must end with no flag, a
 * boost only the client holds must be followed, the moments out of model must be skipped, and the bench cheats are
 * reported. Part C: nosaddle while the hand moves on the hotbar (scroll wheel, number keys) on a strider
 * and a pig, before and after the fix, against entity control.
 */
public final class StriderBench {

    /** Strider box (EntityType.STRIDER): 0.9 x 1.7. */
    private static final float WIDTH = 0.9F;
    private static final float HEIGHT = 1.7F;
    /** The strider's MOVEMENT_SPEED (Strider.createAttributes: 0.175F). */
    private static final double ATTR = 0.17499999701976776;
    /** The same with the suffocating modifier (-0.34F, ADD_MULTIPLIED_BASE): the bench's own sum. */
    private static final double COLD_ATTR = ATTR + ATTR * (double) -0.34F;

    private static int failures;
    private static int checks;

    private static int honestRides;
    private static long honestPackets;
    private static long honestJudged;
    private static long honestOdd;
    private static int honestFlags;
    private static int honestBoosts;
    private static long honestWarm;
    private static long honestCold;
    private static int phantomRides;
    private static int phantomLocked;
    private static int phantomLockMax;

    private static int cheats;
    private static int cheatsCaught;
    private static final List<String> cheatLines = new ArrayList<>();

    private StriderBench() {
    }

    public static void main(String[] args) {
        System.out.println("STRIDER BENCH - part A: the bench strider against the vanilla 1.21.11 numbers");
        numbers();
        onLava();
        floats();
        System.out.println("STRIDER BENCH - part B: the bench strider in the real check (striderphysics)");
        honest();
        forces();
        phantoms();
        skips();
        cheats();
        System.out.println("STRIDER BENCH - part C: nosaddle with the hand on the hotbar");
        hotbar();
        System.out.println();
        System.out.printf("HUMANS: %d rides, %d packets, %d ticks judged (%d warm, %d cold), %d odd ticks,"
                        + " %d boosts, striderphysics flags %d%n", honestRides, honestPackets, honestJudged, honestWarm,
                honestCold, honestOdd, honestBoosts, honestFlags);
        System.out.printf("BOOSTS ONLY THE CLIENT HOLDS: %d rides, locked %d, at most %d packets to lock them%n",
                phantomRides, phantomLocked, phantomLockMax);
        System.out.printf("CHEATS: %d cases, caught by striderphysics %d%n", cheats, cheatsCaught);
        for (String line : cheatLines) {
            System.out.println("  " + line);
        }
        System.out.printf("NOSADDLE WITH THE HOTBAR: %d human rides, %d moves, flags before %d, after %d; entity control %d"
                        + " rides, caught before %d, after %d%n", hotbarRides, hotbarMoves, hotbarFlagsBefore,
                hotbarFlagsAfter, hotbarCheats, hotbarCaughtBefore, hotbarCaughtAfter);
        System.out.println(failures == 0 ? "STRIDER BENCH: ALL OK (" + checks + " checks)"
                : "STRIDER BENCH: " + failures + " CHECKS FAILED out of " + checks);
        System.exit(failures == 0 ? 0 : 1);
    }

    // =====================================================================
    //  Part A
    // =====================================================================

    private static void numbers() {
        near("ridden speed warm (0.175 x 0.55)", StriderPhysics.riddenSpeed(ATTR, false, 1.0F),
                (float) (ATTR * (double) 0.55F), 0.0);
        near("attribute cold (0.175 - 34%)", StriderPhysics.attribute(ATTR,
                new double[]{StriderPhysics.SUFFOCATING_AMOUNT}, new int[]{StriderPhysics.ADD_MULTIPLIED_BASE}),
                COLD_ATTR, 0.0);
        near("ridden speed cold (0.1155 x 0.35)", StriderPhysics.riddenSpeed(COLD_ATTR, true, 1.0F),
                (float) (COLD_ATTR * (double) 0.35F), 0.0);
        near("speed warm with the boost halfway (2.15 times)",
                StriderPhysics.riddenSpeed(ATTR, false, PigBench.factor(300, 600)),
                (float) (ATTR * (double) 0.55F * (double) PigBench.factor(300, 600)), 0.0);
        // AttributeInstance.calculateValue: (base + adds) * (1 + sum of the base multipliers) * each total multiplier
        double want = (ATTR + 0.05) + (ATTR + 0.05) * 0.2 + (ATTR + 0.05) * -0.34;
        want *= 1.0 + 0.1;
        near("attribute with one addition, two base multipliers and one total multiplier",
                StriderPhysics.attribute(ATTR, new double[]{0.2, 0.05, 0.1, -0.34},
                        new int[]{StriderPhysics.ADD_MULTIPLIED_BASE, StriderPhysics.ADD_VALUE,
                                StriderPhysics.ADD_MULTIPLIED_TOTAL, StriderPhysics.ADD_MULTIPLIED_BASE}), want, 1.0E-15);
        double[] lanes = StriderPhysics.lanes(ATTR, COLD_ATTR);
        truth("two lanes: warm times 0.55, cold times 0.35", lanes.length == 2
                && lanes[0] == ATTR * (double) 0.55F && lanes[1] == COLD_ATTR * (double) 0.35F, "");
        HorsePhysics.Mount base = new HorsePhysics.Mount(0.0F, 0.42, 0.08, 0.6, WIDTH, HEIGHT, -1, -1, false, false,
                false, 0.0, 0.0, false);
        List<HorsePhysics.Mount> none = StriderPhysics.mounts(List.of(base), ATTR, COLD_ATTR, 0, 0);
        List<HorsePhysics.Mount> some = StriderPhysics.mounts(List.of(base), ATTR, COLD_ATTR, 10, 300);
        boolean speeds = none.size() == 2 && none.get(0).speed == StriderPhysics.riddenSpeed(ATTR, false, 1.0F)
                && none.get(0).strider == HorsePhysics.Mount.STRIDER_WARM
                && none.get(1).speed == StriderPhysics.riddenSpeed(COLD_ATTR, true, 1.0F)
                && none.get(1).strider == HorsePhysics.Mount.STRIDER_COLD && some.size() == 10;
        truth("values tried: warm and cold, with the boost also the 4 counts ahead", speeds,
                none.size() + " " + some.size());
    }

    /**
     * On a lava lake one block deep the strider stands on the lava (half a block up), is warm and goes at its warm
     * speed; on stone it is cold.
     */
    private static void onLava() {
        Client s = striderOn(lake(), 0.5, 63.5, 0.5);
        double z0 = 0.0;
        boolean level = true;
        boolean warm = true;
        // 120 ticks: steady well before, and short of the wall at z 41
        for (int t = 0; t < 120; t++) {
            z0 = s.z;
            s.tick(Client.Input.of(1.0F, 0.0F, false, false));
            level &= s.y == 63.5 && s.onGround;
            warm &= s.striderWarm;
        }
        truth("on lava it stands half a block up, warm", level && warm,
                String.format("y %.4f, on ground %b, warm %b", s.y, s.onGround, warm));
        near("steady step on lava (0.09625 / 0.454)", s.z - z0,
                (float) (ATTR * (double) 0.55F) / (1.0 - 0.6F * 0.91F), 1.0E-6);
        Client c = striderOn(BoatLaps.arena("STONE", 40), 0.5, 64.0, 0.5);
        boolean cold = true;
        for (int t = 0; t < 200; t++) {
            z0 = c.z;
            c.tick(Client.Input.of(1.0F, 0.0F, false, false));
            cold &= !c.striderWarm;
        }
        truth("on stone it is cold", cold, "");
        near("steady step on stone (0.0404 / 0.454)", c.z - z0,
                (float) (COLD_ATTR * (double) 0.35F) / (1.0 - 0.6F * 0.91F), 1.0E-6);
    }

    /** In deep lava the strider floats up and stands on the top; without floatStrider it stays down. */
    private static void floats() {
        Client s = striderOn(deep(3), 0.5, 60.0, 0.5);
        int up = -1;
        for (int t = 0; t < 400 && up < 0; t++) {
            s.tick(Client.Input.of(1.0F, 0.0F, false, false));
            if (s.y == 62.5 && s.onGround) {
                up = t;
            }
        }
        truth("in deep lava it floats up and stands on top", up > 0, "after " + up + " tick, y " + s.y);
        Client d = striderOn(deep(3), 0.5, 60.0, 0.5);
        d.cheatStriderNoFloat = true;
        double high = d.y;
        for (int t = 0; t < 200; t++) {
            d.tick(Client.Input.of(1.0F, 0.0F, false, false));
            high = Math.max(high, d.y);
        }
        truth("without floatStrider it stays on the bottom", high < 60.01, String.format("highest y %.3f", high));
    }

    private static Client striderOn(World w, double x, double y, double z) {
        w.striderLava = true;
        Client s = new Client(w, x, y, z);
        s.mountHorse(StriderPhysics.riddenSpeed(ATTR, false, 1.0F), 0.42, WIDTH, HEIGHT);
        s.striderSteered = true;
        s.horseFloats = false;
        s.striderAttr = ATTR;
        return s;
    }

    // =====================================================================
    //  The ride through the check
    // =====================================================================

    static final class Ride {
        final Client strider;
        final World world;
        final BoatLaps.Blocks blocks;
        final PlayerData data;
        final MovementContext c;
        final StriderPhysicsCheck check;
        final Random rnd;
        /** A mob or another vehicle close to the strider, as the sampler would say. */
        boolean disturbed;
        /** The strider rides another strider: the sampler reads nothing. */
        boolean tower;
        /** Ticks between the server's boost and the client's (the synced data on its way): one at least. */
        int lag = 1;

        // the server's boost (ItemBasedSteering on the server)
        boolean sBoosting;
        int sTime;
        int sTotal;
        /** PigSampler.lastBoost: the strider's last boost length. */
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
        int warmJudged;
        int skipped;
        int warming;
        int odd;
        int flags;
        int boosts;
        int othersJudged;
        int phantomStart = -1;
        int lockedAfter = -1;
        String flagInfo = "";
        final Map<String, Integer> reasons = new TreeMap<>();

        Ride(World w, double x, double y, double z, long seed) {
            Clock.set(1_000_000_000L);
            world = w;
            strider = striderOn(w, x, y, z);
            blocks = new BoatLaps.Blocks(w);
            rnd = new Random(seed);
            data = new PlayerData(new java.util.UUID(1522L, seed), "strider");
            c = data.getContext();
            c.vehicleId = 152;
            c.vehicleTypeName = "STRIDER";
            c.vehicleControl = MovementContext.CONTROL_YES;
            c.vehicleMountedAt = Clock.millis() - 10_000L;
            data.setInVehicle(true);
            data.onTickEnd();
            check = data.getStriderPhysicsCheck();
            Check.testSink = (from, info) -> {
                if (from == check) {
                    flags++;
                    if (flags == 1) {
                        flagInfo = info;
                    }
                }
            };
        }

        /** The strider's values as the main thread reads them (HorseSampler, then StriderSampler). */
        List<HorsePhysics.Mount> mounts() {
            if (tower) {
                return new ArrayList<>(0);
            }
            HorsePhysics.Mount base = new HorsePhysics.Mount(0.0F, 0.42, strider.gravity, 0.6, WIDTH, HEIGHT,
                    strider.jumpBoost, strider.levitation, strider.slowFalling, false, false, 0.0, 0.0, false);
            return StriderPhysics.mounts(List.of(base), ATTR, COLD_ATTR, sBoosting ? sTime : 0,
                    sBoosting ? sTotal : 0);
        }

        /** StriderSampler.phantomTotal. */
        int phantomTotal() {
            if (sBoosting) {
                lastTotal = sTotal;
                return 0;
            }
            return lastTotal;
        }

        /** The rider uses the warped fungus on a stick (ItemBasedSteering.boost: not while the server counts one). */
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

        /** The client sees the strider again: a full boost of the last length starts, the server has none. */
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
            check.phantom(phantomTotal(), tower ? null : new double[]{ATTR, COLD_ATTR});
            if (check.range() != null) {
                check.sample(blocks, disturbed, mounts());
            }
            // the server's strider: ItemBasedSteering.tickBoost while its rider steers it
            if (sBoosting && sTime++ > sTotal) {
                sBoosting = false;
            }
            // the client's strider
            if (cStartIn >= 0 && cStartIn-- == 0) {
                cBoosting = true;
                cTime = 0;
                cTotal = cStartTotal;
                cStartIn = -1;
            }
            if (ownBoost && !cBoosting) {
                cBoosting = true;
                cTime = 0;
            }
            if (cBoosting && cTime++ > cTotal) {
                cBoosting = false;
            }
            float f = cBoosting ? PigBench.factor(cTime, cTotal) : 1.0F;
            if (!Float.isNaN(heldFactor)) {
                f = heldFactor;
            }
            strider.striderFactor = f;
            strider.tick(prev);
            c.inputKnown = true;
            c.inputForward = prev.forward;
            c.inputSideways = prev.strafe;
            data.handleVehicleMove(strider.x, strider.y, strider.z, strider.yaw);
            data.onTickEnd();
            HorsePhysics.Verdict v = check.getLastVerdict();
            count(v);
            if (v != null && v.judged && strider.striderWarm) {
                warmJudged++;
            }
            HorsePhysics.Verdict horse = data.getHorsePhysicsCheck().getLastVerdict();
            HorsePhysics.Verdict pig = data.getPigPhysicsCheck().getLastVerdict();
            if (horse != null && horse.judged || pig != null && pig.judged) {
                othersJudged++;
            }
            if (phantomStart >= 0 && lockedAfter < 0 && !check.getPhantomCounts().isEmpty()) {
                lockedAfter = packets - phantomStart;
            }
        }

        /**
         * A rider: the yaw drifting up to {@code turn} degrees a tick, now and then a sharp turn, the keys at random
         * (they do not move a strider), the stick used {@code boosts} in a thousand per tick while not boosting.
         */
        void drive(int ticks, double turn, int boostRate) {
            for (int i = 0; i < ticks; i++) {
                strider.yaw += (float) ((rnd.nextDouble() * 2.0 - 1.0) * turn);
                if (rnd.nextInt(100) == 0) {
                    strider.yaw += (float) (rnd.nextInt(181) - 90);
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
                    "packets %d: judged %d (warm %d), skipped %d, warming up %d, odd ticks %d, boosts %d,"
                            + " flags %d", packets, judged, warmJudged, skipped, warming, odd, boosts, flags));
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

    private static final int R = 40;

    /** Walls from y0 to 76 around the square of radius r. */
    private static World high(World w, int r, int y0) {
        for (int y = y0; y <= 76; y++) {
            for (int i = -r - 1; i <= r + 1; i++) {
                w.block(i, y, -r - 1, "STONE").block(i, y, r + 1, "STONE").block(-r - 1, y, i, "STONE")
                        .block(r + 1, y, i, "STONE");
            }
        }
        return w;
    }

    /** A walled lava lake one block deep: lava sources in the cells at y 63 on stone. */
    private static World lake() {
        return high(new World().floor(-R - 1, R + 1, -R - 1, R + 1, 62, "STONE").lava(-R, R, 63, 63, -R, R), R, 63);
    }

    /** A walled lava lake {@code depth} blocks deep, its top in the cells at y 62, on stone. */
    private static World deep(int depth) {
        int bottom = 62 - depth;
        return high(new World().floor(-R - 1, R + 1, -R - 1, R + 1, bottom, "STONE")
                .lava(-R, R, bottom + 1, 62, -R, R), R, bottom + 1);
    }

    /** Stone ground (its top at 64) with pools of lava one block deep scattered in it. */
    private static World pools(long seed) {
        World w = BoatLaps.arena("STONE", R);
        high(w, R, 64);
        for (int x = -R; x <= R; x++) {
            for (int z = -R; z <= R; z++) {
                w.block(x, 62, z, "STONE");
            }
        }
        Random r = new Random(seed);
        for (int i = 0; i < 45; i++) {
            int x0 = r.nextInt(72) - 36;
            int z0 = r.nextInt(72) - 36;
            int size = 2 + r.nextInt(7);
            for (int x = x0; x < x0 + size; x++) {
                for (int z = z0; z < z0 + size; z++) {
                    if (Math.abs(x) < 3 && Math.abs(z) < 3 || w.isLava(x, 63, z)) {
                        continue;
                    }
                    w.set(x, 63, z, "AIR");
                    w.lava(x, x, 63, 63, z, z);
                }
            }
        }
        return w;
    }

    /** Half lava lake (x below 0), half stone ground half a block higher: the shore along x = 0. */
    private static World shore() {
        World w = new World().floor(-R - 1, R + 1, -R - 1, R + 1, 62, "STONE");
        for (int x = 0; x <= R + 1; x++) {
            for (int z = -R - 1; z <= R + 1; z++) {
                w.block(x, 63, z, "STONE");
            }
        }
        return high(w.lava(-R, -1, 63, 63, -R, R), R, 64);
    }

    /** The lava lake with stone in it: blocks level with the lava cells, and two-block pillars. */
    private static World islands(long seed) {
        World w = high(new World().floor(-R - 1, R + 1, -R - 1, R + 1, 62, "STONE"), R, 63);
        Random r = new Random(seed);
        java.util.Set<Long> stone = new java.util.HashSet<>();
        for (int i = 0; i < 300; i++) {
            int x = r.nextInt(77) - 38;
            int z = r.nextInt(77) - 38;
            if (Math.abs(x) < 3 && Math.abs(z) < 3 || !stone.add(((long) x << 32) ^ (z & 0xffffffffL))) {
                continue;
            }
            w.block(x, 63, z, "STONE");
            if (r.nextInt(4) == 0) {
                w.block(x, 64, z, "STONE");
            }
        }
        for (int x = -R; x <= R; x++) {
            for (int z = -R; z <= R; z++) {
                if (!stone.contains(((long) x << 32) ^ (z & 0xffffffffL))) {
                    w.lava(x, x, 63, 63, z, z);
                }
            }
        }
        return w;
    }

    /** The lava lake one block deep with patches two blocks deep (lava above lava: no floor there). */
    private static World holes(long seed) {
        World w = high(new World().floor(-R - 1, R + 1, -R - 1, R + 1, 61, "STONE"), R, 63);
        for (int x = -R; x <= R; x++) {
            for (int z = -R; z <= R; z++) {
                w.block(x, 62, z, "STONE");
            }
        }
        Random r = new Random(seed);
        for (int i = 0; i < 40; i++) {
            int x0 = r.nextInt(72) - 36;
            int z0 = r.nextInt(72) - 36;
            int size = 2 + r.nextInt(5);
            for (int x = x0; x < x0 + size; x++) {
                for (int z = z0; z < z0 + size; z++) {
                    if (Math.abs(x) < 3 && Math.abs(z) < 3) {
                        continue;
                    }
                    w.set(x, 62, z, "AIR");
                    w.lava(x, x, 62, 62, z, z);
                }
            }
        }
        return w.lava(-R, R, 63, 63, -R, R);
    }

    /** Stone with shallow water (one block above it). */
    private static World shallow() {
        return high(BoatLaps.arena("STONE", R), R, 66).water(-R, R, 64, 64, -R, R);
    }

    /** The lava lake with a stone platform 16 blocks above its middle. */
    private static World tower() {
        return lake().floor(-3, 3, -3, 3, 79, "STONE");
    }

    /** The lava lake with a strip of flowing lava (a current) along z. */
    private static World current() {
        World w = lake();
        for (int x = 5; x <= 12; x++) {
            w.level(x, x, 63, 63, -R, R, 1 + (x - 5) % 7);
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
        honestWarm += ride.warmJudged;
        honestCold += ride.judged - ride.warmJudged;
        honestOdd += ride.odd;
        honestFlags += ride.flags;
        honestBoosts += ride.boosts;
        boolean inside = ride.strider.y > 55.0 && Math.abs(ride.strider.x) < 42.0 && Math.abs(ride.strider.z) < 42.0;
        report(ride.flags == 0 && ride.judged > 0 && inside && ride.othersJudged == 0, name,
                ride.line() + (inside ? "" : " OUT OF THE ARENA")
                        + (ride.othersJudged == 0 ? "" : " JUDGED BY HORSEPHYSICS OR PIGPHYSICS "
                        + ride.othersJudged));
        return ride;
    }

    private static void honest() {
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, seed);
            r.drive(1500, 6.0, 0);
            honestRide("lava lake, no boost (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 10 + seed);
            r.drive(2500, 6.0, 20);
            honestRide("lava lake, with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 15 + seed);
            r.drive(1500, 40.0, 20);
            honestRide("tight turns (40 degrees a tick) on lava, with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(BoatLaps.arena("STONE", R), 0.5, 64.0, 0.5, 18 + seed);
            r.drive(1500, 6.0, 20);
            honestRide("land (cold), with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(pools(seed), 0.5, 64.0, 0.5, 20 + seed);
            r.drive(2500, 8.0, 15);
            honestRide("land with lava pools (warm and cold), with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(shore(), -5.5, 63.5, 0.5, 25 + seed);
            r.drive(2500, 10.0, 15);
            honestRide("shore between lava and land, with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(islands(seed), 0.5, 63.5, 0.5, 30 + seed);
            r.drive(2000, 8.0, 15);
            honestRide("islands and pillars in the lava, with the fungus (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = new Ride(holes(seed), 0.5, 63.5, 0.5, 35 + seed);
            r.drive(2500, 8.0, 15);
            honestRide("patches of lava 2 deep (lava above lava), with the fungus (seed " + seed + ")", r);
        }
        for (int depth : new int[]{2, 4}) {
            Ride r = new Ride(deep(depth), 0.5, 62.0 - depth + 1.0, 0.5, 40 + depth);
            r.drive(2000, 8.0, 15);
            honestRide("from the bottom of lava " + depth + " deep up to the top, with the fungus", r);
        }
        for (int lag : new int[]{2, 8, 24}) {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 50 + lag);
            r.lag = lag;
            r.drive(3000, 6.0, 25);
            honestRide("boosts with the client " + lag + " ticks late", r);
        }
        {
            Ride r = new Ride(shallow(), 0.5, 64.0, 0.5, 80);
            r.drive(2000, 8.0, 15);
            honestRide("shallow water (one block above the stone), with the fungus", r);
        }
        {
            Ride r = new Ride(tower(), 0.5, 80.0, 0.5, 82);
            r.drive(600, 6.0, 15);
            honestRide("fall of 16 blocks onto the lava, then riding around", r);
        }
        {
            Ride r = new Ride(islands(9L), 0.5, 63.5, 0.5, 83);
            r.drive(500, 6.0, 0);
            r.useStick();
            r.drive(2000, 6.0, 30);
            honestRide("boosts one after the other among the islands", r);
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
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 100 + i);
            r.drive(200, 6.0, 0);
            r.phantom(totals[i]);
            r.drive(totals[i] + 300, 6.0, 0);
            phantomRide("boost only the client holds, length " + totals[i] + ", halfway through a ride on the lava", r);
        }
        for (int i = 0; i < 2; i++) {
            Ride r = new Ride(pools(5L + i), 0.5, 64.0, 0.5, 110 + i);
            r.c.vehicleMountedAt = Clock.millis();
            r.phantom(totals[i + 1]);
            r.drive(totals[i + 1] + 300, 8.0, 0);
            phantomRide("boost only the client holds, length " + totals[i + 1] + ", just mounted, among the pools", r);
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 120);
            r.drive(100, 6.0, 0);
            r.phantom(700);
            r.drive(250, 6.0, 0);
            r.useStick();
            r.drive(1500, 6.0, 15);
            phantomRide("boost only the client holds, then the fungus (a real boost)", r);
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 122);
            r.drive(100, 6.0, 0);
            r.lastTotal = 600;
            r.drive(1200, 6.0, 0);
            phantomRide("past boost the client does not have (nothing to lock)", r);
        }
    }

    // =====================================================================
    //  currents and bubble columns
    // =====================================================================

    /** Stone ground (its top at 64) with a river {@code depth} deep across it (lava or water), z -30 to 30. */
    private static World riverLand(int depth, boolean lava, boolean nether) {
        World w = MountWorlds.river(high(BoatLaps.arena("STONE", R), R, 64), -R, R, -30, 30, depth, lava);
        w.fastLava = nether;
        return w;
    }

    /** {@link Ride#drive}, one tick at a time: how many ticks the strider's box touched a current. */
    private static int forced(Ride r, int ticks, double turn, int boostRate) {
        int n = 0;
        for (int i = 0; i < ticks; i++) {
            r.drive(1, turn, boostRate);
            if (MountWorlds.inForce(r.world, r.strider.x, r.strider.y, r.strider.z, r.strider.width,
                    r.strider.height)) {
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
            Ride r = new Ride(netherCurrent(), 0.5, 63.5, 0.5, 60 + seed);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("flowing lava in the Nether (push 0.007), with the fungus (seed " + seed + ")", r, n);
        }
        for (boolean nether : new boolean[]{false, true}) {
            Ride r = new Ride(riverLand(1, true, nether), 0.5, 63.0, 12.5, nether ? 63 : 64);
            int n = forced(r, 2500, 8.0, 15);
            String where = nether ? " Nether" : " Overworld";
            forceRide("lava river in the ground, in and out over the bank, in the" + where, r, n);
        }
        for (boolean nether : new boolean[]{false, true}) {
            Ride r = new Ride(riverLand(2, true, nether), 0.5, 64.0, 30.5, nether ? 65 : 66);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("lava river 2 deep (falling underneath), in the" + (nether ? " Nether" : " Overworld"), r, n);
        }
        {
            Ride r = new Ride(riverLand(1, false, false), 0.5, 64.0, 30.5, 67);
            int n = forced(r, 2500, 8.0, 15);
            forceRide("water river in the ground (cold), with the fungus", r, n);
        }
        {
            World w = current();
            w.fastLavaUnknown = true;
            Ride r = new Ride(w, 0.5, 63.5, 0.5, 68);
            r.drive(2500, 8.0, 15);
            int unknown = r.skippedFor(Lang.t("corrente di lava", "lava current"));
            truth("flowing lava in a world of unknown type: skipped, no flag", unknown > 0 && r.flags == 0
                    && r.judged > 0, r.line());
        }
    }

    // =====================================================================
    //  Moments out of model
    // =====================================================================

    private static void skips() {
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 130);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehiclePushedAt = Clock.millis();
                r.strider.vx += 0.8;
                r.strider.vy += 0.4;
                r.drive(60, 6.0, 0);
            }
            int pushed = r.skippedFor(Lang.t("strider spinto dal server", "strider pushed by the server"));
            truth("server pushes: skipped", pushed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 131);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.disturbed = true;
                for (int i = 0; i < 20; i++) {
                    r.strider.vx += 0.05;
                    r.drive(1, 6.0, 0);
                }
                r.disturbed = false;
                r.drive(60, 6.0, 0);
            }
            int close = r.skippedFor(Lang.t("entita' vicina allo strider", "entity close to the strider"));
            truth("mob pushing the strider: skipped", close > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 132);
            r.drive(200, 6.0, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehicleCorrectedAt = Clock.millis();
                r.strider.x += 0.6;
                r.strider.vx = 0.0;
                r.strider.vz = 0.0;
                r.drive(60, 6.0, 0);
            }
            int fixed = r.skippedFor(Lang.t("strider corretto dal server", "strider corrected by the server"));
            truth("server corrections: skipped", fixed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 133);
            r.c.vehicleTypeName = "PIG";
            r.strider.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0);
            truth("pig: not judged by striderphysics", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 134);
            r.c.vehicleControl = MovementContext.CONTROL_NO;
            r.strider.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0);
            truth("passenger not steering: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 135);
            r.c.vehicleMountedAt = Clock.millis();
            r.strider.horseSpeedMul = 1.6;
            r.drive(16, 6.0, 0);
            r.strider.horseSpeedMul = 1.0;
            r.drive(400, 6.0, 0);
            int mounted = r.skippedFor(Lang.t("appena salito", "just mounted"));
            truth("just mounted: the first second skipped, then judged", mounted >= 15 && r.flags == 0
                    && r.judged > 0, r.line());
        }
        {
            Ride r = new Ride(lake(), 0.5, 63.5, 0.5, 136);
            r.tower = true;
            r.strider.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0);
            truth("strider on top of another strider: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(current(), 0.5, 63.5, 0.5, 137);
            r.drive(2500, 8.0, 15);
            truth("flowing lava: no flag", r.flags == 0 && r.judged > 0, r.line());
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
        cheat("speed 1.1x on lava", true, lake(), 63.5, 0, r -> r.strider.horseSpeedMul = 1.1);
        cheat("speed 1.1x on lava, with the fungus", true, lake(), 63.5, 20, r -> r.strider.horseSpeedMul = 1.1);
        cheat("speed 1.5x on lava", true, lake(), 63.5, 0, r -> r.strider.horseSpeedMul = 1.5);
        cheat("speed 1.1x on land (cold)", true, BoatLaps.arena("STONE", R), 64.0, 0,
                r -> r.strider.horseSpeedMul = 1.1);
        cheat("warm speed on land", true, BoatLaps.arena("STONE", R), 64.0, 0,
                r -> r.strider.cheatStriderWarm = true);
        cheat("warm speed outside the pools", true, pools(7L), 64.0, 0,
                r -> r.strider.cheatStriderWarm = true);
        cheat("full boost always, no fungus", true, lake(), 63.5, 0, r -> r.heldFactor = 2.15F);
        cheat("boost at 1.5x always, with a past boost", true, lake(), 63.5, 0, r -> {
            r.lastTotal = 600;
            r.heldFactor = 1.5F;
        });
        cheat("client boost without the server", true, lake(), 63.5, 0, r -> {
            r.cBoosting = true;
            r.cTime = 0;
            r.cTotal = 700;
        });
        cheat("client boost repeated at every end", true, lake(), 63.5, 0, r -> {
            r.phantom(300);
            r.ownBoost = true;
        });
        cheat("flies (+0.1 a tick in the air)", true, islands(3L), 63.5, 0, r -> r.strider.horseLift = 0.1);
        cheat("hovers in the air", true, islands(4L), 63.5, 0, r -> r.strider.horseHover = true);
        cheat("no floating in deep lava", true, deep(4), 59.0, 0,
                r -> r.strider.cheatStriderNoFloat = true);
        cheat("no slowdown in water", true, shallow(), 64.0, 0, r -> r.strider.cheatWaterDrag = 0.91);
        // the forces of the world
        cheat("ignores the lava current in the Nether", true, netherCurrent(), 63.5, 15,
                r -> r.strider.cheatCurrent = 0.0);
        cheat("Overworld lava push in the Nether", false, netherCurrent(), 63.5, 15,
                r -> r.strider.cheatLavaPush = 0.0023333333333333335);
    }

    /**
     * the lava lake flowing all over, in the Nether (the lava current pushes 0.007): along +x in stretches
     * of eight cells, levels 0 to 7.
     */
    private static World netherCurrent() {
        World w = lake();
        for (int x = -R; x <= R; x++) {
            int level = Math.floorMod(x + R, 8);
            if (level > 0) {
                w.level(x, x, 63, 63, -R, R, level);
            }
        }
        w.fastLava = true;
        return w;
    }

    // =====================================================================
    //  Part C: nosaddle with the hand on the hotbar
    // =====================================================================

    private static final int SCROLL_FAST = 0;
    private static final int SCROLL_SLOW = 1;
    private static final int SWEEP = 2;
    private static final int KEYS = 3;
    private static final int MIXED = 4;
    private static final int STICK_ALWAYS = 5;

    private static final int HUMAN = 0;
    private static final int NO_STICK = 1;
    private static final int STICK_NOT_HELD = 2;
    private static final int NO_SADDLE = 3;

    private static final int SET = 0;
    private static final int MOVE = 1;
    private static final int END = 2;

    private static int hotbarRides;
    private static long hotbarMoves;
    private static int hotbarFlagsBefore;
    private static int hotbarFlagsAfter;
    private static int hotbarCheats;
    private static int hotbarCaughtBefore;
    private static int hotbarCaughtAfter;

    /**
     * one ride with the hand on the hotbar, through the real {@link NoSaddleCheck} with the two threads in
     * the server's order. The client follows the 1.21.11 tick: the slot change of the scroll wheel (turned between two
     * ticks) at the start of the tick, then the number keys, then the move of the vehicle only if the slot in hand
     * holds the stick, then the tick end. The packets keep their order, with latency, jitter and bunches, and the
     * client freezes now and then. Netty judges them as they arrive; the main thread applies a slot change between two
     * of its ticks (after the busy part of the tick) and samples at the start of the next one. With {@code fixed}
     * false the main thread leaves the stick mask at 0, which is the check before the fix.
     */
    static final class Hotbar {
        /** The mount, in microseconds. */
        static final long MOUNT = 1_000_000_000_000L;

        final boolean fixed;
        final int cheat;
        final Random rnd;
        final PlayerData data;
        final MovementContext c;
        final NoSaddleCheck check;
        final boolean[] stick = new boolean[9];
        boolean saddled = true;
        int serverSlot;
        int moves;
        int flags;
        long firstFlag = -1L;

        Hotbar(String type, boolean fixed, int cheat, long seed) {
            this.fixed = fixed;
            this.cheat = cheat;
            rnd = new Random(seed);
            Clock.set(MOUNT / 1000L);
            data = new PlayerData(new java.util.UUID(1682L, seed), "hotbar");
            c = data.getContext();
            c.vehicleId = 168;
            c.vehicleTypeName = type;
            c.vehicleMountedAt = MOUNT / 1000L;
            data.setInVehicle(true);
            check = data.getNoSaddleCheck();
            Check.testSink = (from, info) -> {
                if (from == check) {
                    flags++;
                    if (firstFlag < 0L) {
                        firstFlag = Clock.millis() - MOUNT / 1000L;
                    }
                }
            };
        }

        /** The main thread at the start of its tick (PrismaPlugin.sampleVehicle). */
        void sample(long now) {
            boolean can = saddled && stick[serverSlot];
            c.vehicleControl = can ? MovementContext.CONTROL_YES : MovementContext.CONTROL_NO;
            if (can) {
                c.vehicleControlAt = now / 1000L;
            }
            c.vehicleMissing = saddled ? "the stick in hand" : "a saddle";
            int mask = 0;
            for (int slot = 0; saddled && slot < 9; slot++) {
                if (stick[slot]) {
                    mask |= 1 << slot;
                }
            }
            c.vehicleStickSlots = fixed ? mask : 0;
        }

        void ride(int pattern, int seconds) {
            int n = seconds * 20;
            int f = rnd.nextInt(9);
            int start = f;
            if (cheat != NO_STICK) {
                stick[f] = true;
            }
            if (cheat == NO_STICK || cheat == STICK_NOT_HELD) {
                start = other(f);
            }
            if (cheat == NO_SADDLE) {
                saddled = false;
            }
            long[] ticks = clientTicks(n);
            List<long[]> scrolls = new ArrayList<>();
            Map<Integer, Integer> keys = new TreeMap<>();
            if (cheat == HUMAN) {
                plan(pattern, f, ticks, scrolls, keys);
            }
            // the client
            List<long[]> sent = new ArrayList<>();
            int slot = start;
            int lastSent = start;
            int si = 0;
            for (int k = 0; k < n; k++) {
                long t = ticks[k];
                while (si < scrolls.size() && scrolls.get(si)[0] < t) {
                    slot = (int) scrolls.get(si++)[1];
                }
                if (slot != lastSent) {
                    sent.add(new long[] {t, SET, slot});
                    lastSent = slot;
                }
                Integer key = keys.get(k);
                if (key != null) {
                    slot = key;
                }
                if (cheat != HUMAN || stick[slot]) {
                    sent.add(new long[] {t + 1L, MOVE, slot});
                }
                sent.add(new long[] {t + 2L, END, 0});
            }
            // the network: the order is kept, with latency, jitter and bunches
            long oneWay = 5_000L + rnd.nextInt(115_001);
            long[] arrival = new long[sent.size()];
            long last = 0L;
            for (int i = 0; i < arrival.length; i++) {
                long a = sent.get(i)[0] + oneWay + (long) (-Math.log(1.0 - rnd.nextDouble()) * 3_000.0);
                if (rnd.nextDouble() < 0.003) {
                    a += 50_000L + rnd.nextInt(250_001);
                }
                last = Math.max(a, last);
                arrival[i] = last;
            }
            // the server: Netty as the packets arrive, the main thread between its ticks
            serverSlot = start;
            data.getTickTape().onServerSlot(start);
            sample(MOUNT);
            java.util.ArrayDeque<long[]> tasks = new java.util.ArrayDeque<>();
            long tick = MOUNT + rnd.nextInt(50_000);
            long busyStart = 0L;
            long busyEnd = 0L;
            int i = 0;
            while (i < arrival.length || !tasks.isEmpty()) {
                long ta = i < arrival.length ? arrival[i] : Long.MAX_VALUE;
                long tt = tasks.isEmpty() ? Long.MAX_VALUE : tasks.peekFirst()[0];
                if (tt <= ta && tt <= tick) {
                    serverSlot = (int) tasks.pollFirst()[1];
                } else if (ta < tick) {
                    Clock.set(ta / 1000L);
                    long[] p = sent.get(i++);
                    if (p[1] == SET) {
                        data.getTickTape().onSlotChange((int) p[2]);
                        check.onSlotChange((int) p[2]);
                        tasks.addLast(new long[] {ta >= busyStart && ta < busyEnd ? busyEnd : ta, p[2]});
                    } else if (p[1] == MOVE) {
                        moves++;
                        check.onVehicleMove();
                    } else {
                        data.onTickEnd();
                    }
                } else {
                    Clock.set(tick / 1000L);
                    sample(tick);
                    long busy = 2_000L + rnd.nextInt(33_001);
                    if (rnd.nextDouble() < 0.005) {
                        busy += 50_000L + rnd.nextInt(350_001);
                    }
                    busyStart = tick;
                    busyEnd = tick + busy;
                    tick = Math.max(tick + 50_000L, busyEnd + 200L);
                }
            }
        }

        /** The client's ticks (microseconds): 50 ms with a little jitter; after a freeze the missed ones in a row. */
        long[] clientTicks(int n) {
            long[] ticks = new long[n];
            long v = MOUNT + rnd.nextInt(50_000);
            long freezeEnd = 0L;
            int behind = 0;
            for (int k = 0; k < n; k++) {
                if (rnd.nextDouble() < 0.002) {
                    freezeEnd = v + 100_000L + rnd.nextInt(300_001);
                }
                long at = v - 1_000L + rnd.nextInt(2_001);
                if (at < freezeEnd) {
                    at = freezeEnd + 50L * behind++;
                } else {
                    behind = 0;
                }
                ticks[k] = k == 0 ? at : Math.max(at, ticks[k - 1] + 10L);
                v += 50_000L;
            }
            return ticks;
        }

        /** The hand on the hotbar: scroll notches (time, slot) between the ticks, number keys (tick, slot). */
        void plan(int pattern, int f, long[] ticks, List<long[]> scrolls, Map<Integer, Integer> keys) {
            int n = ticks.length;
            long end = ticks[n - 1];
            long t = ticks[0] + rnd.nextInt(2_000_000);
            int e = (f + (rnd.nextBoolean() ? 1 : 8)) % 9;
            int slot = f;
            if (pattern == SCROLL_FAST || pattern == SCROLL_SLOW) {
                boolean fast = pattern == SCROLL_FAST;
                while (t < end) {
                    t += 1_000L * (fast ? 20 + rnd.nextInt(281) : 50 + rnd.nextInt(2_951));
                    scrolls.add(new long[] {t, e});
                    t += 1_000L * (fast ? 20 + rnd.nextInt(1_481) : 500 + rnd.nextInt(3_501));
                    scrolls.add(new long[] {t, f});
                }
            } else if (pattern == SWEEP) {
                while (t < end) {
                    int dir = rnd.nextBoolean() ? 1 : 8;
                    int steps = 1 + rnd.nextInt(12);
                    for (int s = 0; s < steps; s++) {
                        t += 1_000L * (8 + rnd.nextInt(53));
                        slot = (slot + dir) % 9;
                        scrolls.add(new long[] {t, slot});
                    }
                    t += 1_000L * rnd.nextInt(801);
                }
            } else if (pattern == KEYS) {
                for (int k = 1 + rnd.nextInt(40); k < n; k += 1 + rnd.nextInt(40)) {
                    keys.put(k, other(f));
                    k += 1 + rnd.nextInt(60);
                    keys.put(k, f);
                }
            } else if (pattern == MIXED) {
                while (t < end) {
                    t += 1_000L * (20 + rnd.nextInt(1_481));
                    if (rnd.nextBoolean()) {
                        slot = e;
                        scrolls.add(new long[] {t, e});
                    } else {
                        slot = other(f);
                        t = key(ticks, t, slot, keys);
                    }
                    t += 1_000L * (20 + rnd.nextInt(1_481));
                    if (slot == e && rnd.nextBoolean()) {
                        scrolls.add(new long[] {t, f});
                    } else {
                        t = key(ticks, t, f, keys);
                    }
                    slot = f;
                }
            }
        }

        /** A number key in the first tick after {@code t}: returns that tick's time. */
        private static long key(long[] ticks, long t, int slot, Map<Integer, Integer> keys) {
            int k = 0;
            while (k < ticks.length && ticks[k] <= t) {
                k++;
            }
            if (k >= ticks.length) {
                return Long.MAX_VALUE / 2L;
            }
            keys.put(k, slot);
            return ticks[k];
        }

        int other(int f) {
            int o = rnd.nextInt(8);
            return o >= f ? o + 1 : o;
        }
    }

    private static void hotbar() {
        humans("fast scroll wheel between fungus and empty hand", "STRIDER", SCROLL_FAST, true);
        humans("scroll wheel, back after more than half a second", "STRIDER", SCROLL_SLOW, false);
        humans("scroll wheel over the whole hotbar", "STRIDER", SWEEP, false);
        humans("number keys", "STRIDER", KEYS, false);
        humans("scroll wheel and number keys together", "STRIDER", MIXED, false);
        humans("fungus always in hand", "STRIDER", STICK_ALWAYS, false);
        humans("pig, fast scroll wheel between carrot and empty hand", "PIG", SCROLL_FAST, false);
        humans("pig, number keys", "PIG", KEYS, false);
        entity("no fungus in the hotbar", "STRIDER", NO_STICK);
        entity("fungus in the hotbar but not in hand", "STRIDER", STICK_NOT_HELD);
        entity("strider without a saddle, fungus in hand", "STRIDER", NO_SADDLE);
        entity("pig, carrot in the hotbar but not in hand", "PIG", STICK_NOT_HELD);
    }

    /** Humans: the same rides (same seed) before and after the fix. */
    private static void humans(String name, String type, int pattern, boolean reproduces) {
        int rides = 200;
        int seconds = 60;
        int before = 0;
        int ridesBefore = 0;
        int after = 0;
        long moves = 0L;
        for (int s = 0; s < rides; s++) {
            Hotbar b = new Hotbar(type, false, HUMAN, 16_800L + s);
            b.ride(pattern, seconds);
            Hotbar a = new Hotbar(type, true, HUMAN, 16_800L + s);
            a.ride(pattern, seconds);
            before += b.flags;
            ridesBefore += b.flags > 0 ? 1 : 0;
            after += a.flags;
            moves += a.moves;
        }
        hotbarRides += rides;
        hotbarMoves += moves;
        hotbarFlagsBefore += before;
        hotbarFlagsAfter += after;
        report(after == 0, "humans: " + name, String.format("%d rides of %d s, %d moves; flags before %d (in %d rides),"
                + " after %d", rides, seconds, moves, before, ridesBefore, after));
        if (reproduces) {
            report(before > 0, "without the fix: " + name, "flags before " + before + " (the case in the issue)");
        }
    }

    /** Entity control: the client steers every tick without being able to. */
    private static void entity(String name, String type, int cheat) {
        int rides = 100;
        int caughtBefore = 0;
        int caughtAfter = 0;
        long sumBefore = 0L;
        long sumAfter = 0L;
        long worstAfter = 0L;
        for (int s = 0; s < rides; s++) {
            Hotbar b = new Hotbar(type, false, cheat, 26_800L + s);
            b.ride(STICK_ALWAYS, 10);
            Hotbar a = new Hotbar(type, true, cheat, 26_800L + s);
            a.ride(STICK_ALWAYS, 10);
            if (b.flags > 0) {
                caughtBefore++;
                sumBefore += b.firstFlag;
            }
            if (a.flags > 0) {
                caughtAfter++;
                sumAfter += a.firstFlag;
                worstAfter = Math.max(worstAfter, a.firstFlag);
            }
        }
        hotbarCheats += rides;
        hotbarCaughtBefore += caughtBefore;
        hotbarCaughtAfter += caughtAfter;
        report(caughtBefore == rides && caughtAfter == rides, "entity control: " + name,
                String.format("caught before %d/%d (first flag on average at %d ms), after %d/%d (on average at %d ms, at most %d"
                                + " ms)", caughtBefore, rides, caughtBefore == 0 ? 0L : sumBefore / caughtBefore,
                        caughtAfter, rides, caughtAfter == 0 ? 0L : sumAfter / caughtAfter, worstAfter));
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
