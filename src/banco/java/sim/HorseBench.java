package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.HorsePhysicsCheck;
import dev.prisma.ac.check.movement.MountSpeedCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.HorsePhysics;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Horse bench. Part A: the bench horse ({@link Client} with {@code horse}) against numbers of the vanilla
 * 1.21.11 horse worked out here from the game's constants. Part B: the bench horse through the real check
 * ({@link HorsePhysicsCheck}) with the two threads in the server's order, next to mountspeed fed the same ride:
 * honest rides must end with no flag, the moments out of model must be skipped, and the bench cheats are reported
 * with what each of the two checks does with them.
 */
public final class HorseBench {

    private static final float RAD = 0.017453292F;
    /** Horse box (EntityType.HORSE, MULE): 1.3964844 x 1.6; the donkey is 1.5 tall. */
    private static final float WIDTH = 1.3964844F;
    private static final float HORSE_HEIGHT = 1.6F;
    private static final float DONKEY_HEIGHT = 1.5F;
    private static final int[] POWERS = {5, 20, 40, 60, 80, 89, 90, 100};

    private static int failures;
    private static int checks;

    private static int honestRides;
    private static long honestPackets;
    private static long honestJudged;
    private static long honestOdd;
    private static int honestFlags;
    private static int honestMountSpeed;

    private static int cheats;
    private static int cheatsCaught;
    private static int cheatsBeyond;
    private static int cheatsMountSpeed;
    private static final List<String> cheatLines = new ArrayList<>();

    private HorseBench() {
    }

    public static void main(String[] args) {
        System.out.println("HORSE BENCH - part A: the bench horse against the numbers of the vanilla 1.21.11 horse");
        scales();
        gallop();
        sideAndBack();
        jumps();
        honeyJump();
        jumpPush();
        System.out.println("HORSE BENCH - part B: the bench horse in the real check (horsephysics), with mountspeed");
        honest();
        forces();
        skips();
        cheats();
        System.out.println();
        System.out.printf("HUMANS: %d rides, %d packets, %d ticks judged, %d odd ticks, horsephysics flags %d,"
                        + " mountspeed flags %d%n", honestRides, honestPackets, honestJudged, honestOdd, honestFlags,
                honestMountSpeed);
        System.out.printf("CHEATS: %d cases, caught by horsephysics %d, caught by mountspeed %d, caught only by"
                + " horsephysics %d%n", cheats, cheatsCaught, cheatsMountSpeed, cheatsBeyond);
        for (String line : cheatLines) {
            System.out.println("  " + line);
        }
        System.out.println(failures == 0 ? "HORSE BENCH: ALL OK (" + checks + " checks)"
                : "HORSE BENCH: " + failures + " CHECKS FAILED out of " + checks);
        System.exit(failures == 0 ? 0 : 1);
    }

    // =====================================================================
    //  Part A
    // =====================================================================

    private static Client horseOn(World w, double x, double y, double z, float speed, double jump) {
        Client h = new Client(w, x, y, z);
        h.mountHorse(speed, jump, WIDTH, HORSE_HEIGHT);
        return h;
    }

    /** A few ticks still, so the horse stands on the ground as after any tick (the first one starts with vy 0). */
    private static void settle(Client h) {
        for (int i = 0; i < 3; i++) {
            h.tick(Client.Input.of(0.0F, 0.0F, false, false));
        }
    }

    private static World lane() {
        return new World().floor(-4, 4, -4, 500, 63, "STONE");
    }

    private static void scales() {
        near("jump charged to 0", HorsePhysics.jumpScale(0), 0.4, 1.0E-7);
        near("jump charged to 45", HorsePhysics.jumpScale(45), 0.6, 1.0E-6);
        near("jump charged to 89", HorsePhysics.jumpScale(89), 0.4 + 0.4 * 89.0 / 90.0, 1.0E-6);
        near("jump charged to 90 and beyond", HorsePhysics.jumpScale(90) + HorsePhysics.jumpScale(100), 2.0, 0.0);
    }

    /** Steady gallop on stone: every tick v = v * 0.6 * 0.91 + 0.98 * speed. */
    private static void gallop() {
        for (float speed : new float[]{0.1125F, 0.225F, 0.3375F}) {
            Client h = horseOn(lane(), 0.5, 64.0, 0.5, speed, 0.7);
            double last = 0.0;
            for (int i = 0; i < 120; i++) {
                double z0 = h.z;
                h.tick(Client.Input.of(1.0F, 0.0F, false, false));
                last = h.z - z0;
            }
            double want = 0.98F * speed * (0.21600002F / (0.6F * 0.6F * 0.6F)) / (1.0 - 0.6F * 0.91F);
            near("steady gallop, speed " + speed, last, want, 1.0E-6);
        }
    }

    /** Sideways the horse takes half of the keys, backwards a quarter. */
    private static void sideAndBack() {
        float speed = 0.3375F;
        double full = 0.98F * speed * (0.21600002F / (0.6F * 0.6F * 0.6F)) / (1.0 - 0.6F * 0.91F);
        Client side = horseOn(lane(), 0.5, 64.0, 0.5, speed, 0.7);
        Client back = horseOn(lane(), 0.5, 64.0, 400.5, speed, 0.7);
        settle(side);
        double ds = 0.0;
        double db = 0.0;
        for (int i = 0; i < 120; i++) {
            double x0 = side.x;
            double z0 = back.z;
            side.tick(Client.Input.of(0.0F, 1.0F, false, false));
            back.tick(Client.Input.of(-1.0F, 0.0F, false, false));
            if (i < 8) {
                ds = side.x - x0;
            }
            db = back.z - z0;
        }
        // sideways it is stopped by the lane's edge after a while: the 8th tick is still in the open
        double want8 = 0.0;
        double v = 0.0;
        for (int i = 0; i < 8; i++) {
            v += 0.5F * 0.98F * speed * (0.21600002F / (0.6F * 0.6F * 0.6F));
            want8 = v;
            v *= 0.6F * 0.91F;
        }
        near("sideways: half of the keys (8 ticks from standing)", ds, want8, 1.0E-6);
        near("backwards: a quarter of the keys, steady", -db, 0.25 * full, 1.0E-6);
    }

    /** The first tick of a charged jump climbs by its whole power, with Jump Boost on top. */
    private static void jumps() {
        double[][] cases = {{100, -1}, {45, -1}, {10, -1}, {100, 0}, {100, 1}};
        for (double[] cs : cases) {
            int power = (int) cs[0];
            int boost = (int) cs[1];
            Client h = horseOn(lane(), 0.5, 64.0, 0.5, 0.225F, 0.7);
            h.jumpBoost = boost;
            settle(h);
            h.horseCharge = HorsePhysics.jumpScale(power);
            double y0 = h.y;
            h.tick(Client.Input.of(0.0F, 0.0F, false, false));
            float want = 0.7F * HorsePhysics.jumpScale(power) + (boost >= 0 ? 0.1F * (boost + 1.0F) : 0.0F);
            near("standing jump, power " + power + (boost >= 0 ? ", Jump Boost " + (boost + 1) : ""), h.y - y0,
                    want, 1.0E-7);
            double top = h.y;
            for (int i = 0; i < 100 && !h.onGround; i++) {
                h.tick(Client.Input.of(0.0F, 0.0F, false, false));
                top = Math.max(top, h.y);
            }
            truth("  and lands again", h.onGround && Math.abs(h.y - 64.0) < 1.0E-9, "y " + h.y);
            if (power == 100 && boost < 0) {
                System.out.printf("       (height of the full jump with strength 0.7: %.4f blocks)%n", top - 64.0);
            }
        }
    }

    /** Honey halves the jump. */
    private static void honeyJump() {
        World w = new World();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                w.honey(x, 63, z);
            }
        }
        Client h = horseOn(w, 0.5, 63.9375, 0.5, 0.225F, 0.7);
        settle(h);
        h.horseCharge = 1.0F;
        double y0 = h.y;
        h.tick(Client.Input.of(0.0F, 0.0F, false, false));
        near("jump on honey: half", h.y - y0, 0.7F * 0.5F, 1.0E-7);
    }

    /** A jump with forward pressed adds 0.4 * charge forward, on top of the gallop. */
    private static void jumpPush() {
        float speed = 0.3375F;
        Client h = horseOn(lane(), 0.5, 64.0, 0.5, speed, 0.7);
        double before = 0.0;
        for (int i = 0; i < 120; i++) {
            double z0 = h.z;
            h.tick(Client.Input.of(1.0F, 0.0F, false, false));
            before = h.z - z0;
        }
        h.horseCharge = 1.0F;
        double z0 = h.z;
        h.tick(Client.Input.of(1.0F, 0.0F, false, false));
        near("running jump: 0.4 more forward", h.z - z0 - before, 0.4F, 1.0E-6);
        float sin = BoatClient.sin((double) (90.0F * RAD));
        near("  sine of the jump (double argument)", sin, 1.0, 1.0E-6);
    }

    // =====================================================================
    //  Part B: one ride through the check
    // =====================================================================

    static final class Ride {
        final Client horse;
        final World world;
        final BoatLaps.Blocks blocks;
        final PlayerData data;
        final MovementContext c;
        final HorsePhysicsCheck check;
        final MountSpeedCheck mountSpeed;
        final Random rnd;
        /** A mob or another vehicle close to the horse, as the sampler would say. */
        boolean disturbed;
        private Client.Input prev = Client.Input.of(0.0F, 0.0F, false, false);
        private float forward;
        private float strafe;
        private int keyTicks;

        int packets;
        int judged;
        int skipped;
        int warming;
        int odd;
        int flags;
        int msFlags;
        String flagInfo = "";
        final Map<String, Integer> reasons = new TreeMap<>();

        Ride(World w, double x, double y, double z, long seed, float speed, double jump, float height) {
            Clock.set(1_000_000_000L);
            world = w;
            horse = new Client(w, x, y, z);
            horse.mountHorse(speed, jump, WIDTH, height);
            blocks = new BoatLaps.Blocks(w);
            rnd = new Random(seed);
            data = new PlayerData(new UUID(147L, seed), "cavallo");
            c = data.getContext();
            c.vehicleId = 147;
            c.vehicleTypeName = "HORSE";
            c.vehicleControl = MovementContext.CONTROL_YES;
            c.vehicleMountedAt = Clock.millis() - 10_000L;
            data.setInVehicle(true);
            data.onTickEnd();
            check = data.getHorsePhysicsCheck();
            mountSpeed = data.getMountSpeedCheck();
            Check.testSink = (from, info) -> {
                if (from == check) {
                    flags++;
                    if (flags == 1) {
                        flagInfo = info;
                    }
                } else if (from == mountSpeed) {
                    msFlags++;
                }
            };
        }

        /** The horse's values as the main thread reads them now (the cheats are not values of the horse). */
        HorsePhysics.Mount mount() {
            return new HorsePhysics.Mount((float) horse.speedAttr, horse.jumpStrength, horse.gravity,
                    horse.stepHeight, WIDTH, (float) horse.height, horse.jumpBoost, horse.levitation,
                    horse.slowFalling, false, false, 0.0, 0.0, horse.horseFloats);
        }

        /** One server tick: the samplers, one client tick with the previous keys, the packets of that tick. */
        void tick(Client.Input in, int jump) {
            Clock.set(Clock.millis() + 50L);
            c.fastLava = world.fastLavaUnknown ? -1 : world.fastLava ? 1 : 0; // as the main thread's sampler
            long now = Clock.millis();
            double[] range = check.range();
            if (range != null) {
                check.sample(blocks, disturbed, List.of(mount()));
            }
            String below = world.cellName((int) Math.floor(horse.x), (int) Math.floor(horse.y - 0.5000001),
                    (int) Math.floor(horse.z));
            mountSpeed.sample(147, true, false, horse.speedAttr, below.contains("ICE"), horse.inWater, now);
            horse.tick(prev);
            prev = in;
            c.inputKnown = true;
            c.inputForward = in.forward;
            c.inputSideways = in.strafe;
            if (jump >= 0) {
                check.onRidingJump(jump);
                mountSpeed.onMountJump(now);
                horse.horseCharge = HorsePhysics.jumpScale(jump);
            }
            data.handleVehicleMove(horse.x, horse.y, horse.z, horse.yaw);
            mountSpeed.onVehicleMove(horse.x, horse.z);
            data.onTickEnd();
            count(check.getLastVerdict());
        }

        /**
         * A rider: keys held for a few ticks, the yaw drifting up to {@code turn} degrees a tick, jumps of every
         * charge ({@code jumps} in a thousand per tick on the ground), rearing ({@code rears} in a thousand).
         */
        void drive(int ticks, double turn, int jumps, boolean allKeys, int rears) {
            for (int i = 0; i < ticks; i++) {
                if (keyTicks-- <= 0) {
                    int f = rnd.nextInt(100);
                    forward = f < 60 ? 1.0F : f < 85 ? 0.0F : -1.0F;
                    strafe = allKeys ? (float) (rnd.nextInt(3) - 1) : 0.0F;
                    keyTicks = 3 + rnd.nextInt(25);
                }
                horse.yaw += (float) ((rnd.nextDouble() * 2.0 - 1.0) * turn);
                int power = -1;
                if (jumps > 0 && horse.onGround && horse.horseCharge == 0.0F && rnd.nextInt(1000) < jumps) {
                    power = POWERS[rnd.nextInt(POWERS.length)];
                }
                if (rears > 0 && horse.onGround && horse.horseStanding == 0 && rnd.nextInt(1000) < rears) {
                    horse.horseStanding = 10 + rnd.nextInt(20);
                }
                tick(Client.Input.of(forward, strafe, false, false), power);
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
                    "packets %d: judged %d, skipped %d, warming up %d, odd ticks %d, flags %d, mountspeed %d",
                    packets, judged, skipped, warming, odd, flags, msFlags));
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

    /** The boat arena, its wall raised to y 76: a charged jump climbs over 5 blocks with Jump Boost. */
    private static World arena(String ground) {
        return high(BoatLaps.arena(ground, 40), 40, 66);
    }

    /** The boat pool, its wall raised the same way. */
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

    /** Stone with patches of {@code name} in the floor (soul sand, honey) or above it (cobweb, powder snow). */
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
                        case "COBWEB" -> w.web(x, x, 64, 64, z, z);
                        default -> w.special(x, x, 64, 64, z, z, name);
                    }
                }
            }
        }
        return w;
    }

    private static World ceiling() {
        World w = steps(7L);
        return w.floor(-40, 40, -40, 40, 66, "STONE");
    }

    private static World shallow() {
        return arena("STONE").water(-40, 40, 64, 64, -40, 40);
    }

    private static World tower() {
        return arena("STONE").floor(-3, 3, -3, 3, 79, "STONE");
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
        honestMountSpeed += ride.msFlags;
        // the horse still in its arena (not over the wall and falling in the void, where every tick fits)
        boolean inside = ride.horse.y > 55.0 && Math.abs(ride.horse.x) < 42.0 && Math.abs(ride.horse.z) < 42.0;
        report(ride.flags == 0 && ride.judged > 0 && inside, name, ride.line() + (inside ? "" : " OUT OF THE ARENA"));
        return ride;
    }

    private static void honest() {
        float[] speeds = {0.1125F, 0.225F, 0.3375F};
        String[] gaits = {"walk", "trot", "gallop"};
        for (int i = 0; i < speeds.length; i++) {
            for (long seed = 1; seed <= 3; seed++) {
                Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, seed, speeds[i], 0.7, HORSE_HEIGHT);
                r.drive(1200, 6.0, 0, true, 0);
                honestRide(gaits[i] + " on stone, random keys (seed " + seed + ")", r);
            }
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 10 + seed, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1200, 40.0, 0, true, 0);
            honestRide("tight turns (40 degrees a tick, seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(steps(seed), 0.5, 64.0, 0.5, 20 + seed, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1500, 8.0, 15, true, 0);
            honestRide("steps, slabs, pillars and jumps (seed " + seed + ")", r);
        }
        for (long seed = 1; seed <= 3; seed++) {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 30 + seed, 0.3375F, 0.4 + 0.2 * seed, HORSE_HEIGHT);
            r.drive(1500, 6.0, 60, true, 0);
            honestRide(String.format("jumps of every charge, strength %.1f (seed %d)", 0.4 + 0.2 * seed, seed), r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 40, 0.225F, 1.0, HORSE_HEIGHT);
            for (int i = 0; i < 800; i++) {
                int power = r.horse.onGround && r.horse.horseCharge == 0.0F && i % 30 == 5 ? POWERS[i / 30 % 8] : -1;
                r.horse.yaw += 3.0F;
                r.tick(Client.Input.of(0.0F, 0.0F, false, false), power);
            }
            honestRide("standing jumps of every charge", r);
        }
        {
            Ride r = new Ride(tower(), 0.5, 80.0, 0.5, 41, 0.3375F, 0.7, HORSE_HEIGHT);
            for (int i = 0; i < 60; i++) {
                r.tick(Client.Input.of(1.0F, 0.0F, false, false), -1);
            }
            r.drive(600, 6.0, 20, true, 0);
            honestRide("fall of 16 blocks, then riding around", r);
        }
        {
            Ride r = new Ride(tower(), 0.5, 80.0, 0.5, 42, 0.3375F, 0.7, HORSE_HEIGHT);
            for (int i = 0; i < 6; i++) {
                r.tick(Client.Input.of(1.0F, 0.0F, false, false), -1);
            }
            r.tick(Client.Input.of(1.0F, 0.0F, false, false), 100);
            r.drive(600, 6.0, 20, true, 0);
            honestRide("full jump off the tower, then riding around", r);
        }
        for (String ground : new String[]{"ICE", "PACKED_ICE", "BLUE_ICE"}) {
            Ride r = new Ride(arena(ground), 0.5, 64.0, 0.5, 50 + ground.length(), 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1500, 8.0, 15, true, 0);
            honestRide("ice " + ground, r);
        }
        String[] slow = {"SOUL_SAND", "HONEY_BLOCK", "COBWEB", "POWDER_SNOW"};
        String[] slowName = {"soul sand", "honey", "cobwebs", "powder snow"};
        for (int i = 0; i < slow.length; i++) {
            for (long seed = 1; seed <= 2; seed++) {
                Ride r = new Ride(patches(slow[i], seed), 0.5, 64.0, 0.5, 60 + 10 * i + seed, 0.3375F, 0.7,
                        HORSE_HEIGHT);
                r.drive(1500, 8.0, 15, true, 0);
                honestRide(slowName[i] + " in patches, with jumps (seed " + seed + ")", r);
            }
        }
        {
            Ride r = new Ride(shallow(), 0.5, 64.0, 0.5, 70, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1500, 8.0, 15, true, 0);
            honestRide("shallow water (one block above the stone)", r);
        }
        for (int depth : new int[]{2, 4}) {
            Ride r = new Ride(pool(30, depth), 0.5, 62.0 - depth + 1.0, 0.5, 71 + depth, 0.3375F, 0.7,
                    HORSE_HEIGHT);
            r.drive(1500, 8.0, 15, true, 0);
            honestRide("deep water " + depth + " blocks (the horse floats)", r);
        }
        {
            Ride r = new Ride(pool(30, 4), 0.5, 59.0, 0.5, 75, 0.3375F, 0.7, HORSE_HEIGHT);
            r.horse.horseFloats = false;
            r.drive(1000, 8.0, 15, true, 0);
            honestRide("deep water, a type that does not float", r);
        }
        {
            Ride r = new Ride(ceiling(), 0.5, 64.0, 0.5, 80, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1500, 8.0, 40, true, 0);
            honestRide("low ceiling (0.4 above the head), with jumps", r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 81, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(1500, 6.0, 15, true, 25);
            honestRide("rearing", r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 82, 0.3375F * 1.4F, 0.7, HORSE_HEIGHT);
            r.drive(1200, 6.0, 15, true, 0);
            honestRide("Speed II on the horse", r);
        }
        {
            Ride r = new Ride(steps(9L), 0.5, 64.0, 0.5, 83, 0.3375F, 0.7, HORSE_HEIGHT);
            r.horse.jumpBoost = 1;
            r.drive(1200, 6.0, 40, true, 0);
            honestRide("Jump Boost II on the horse", r);
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 84, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(400, 6.0, 15, true, 0);
            r.horse.speedAttr = 0.25F;
            r.drive(400, 6.0, 15, true, 0);
            r.horse.speedAttr = 0.3F;
            r.horse.jumpStrength = 0.9;
            r.drive(400, 6.0, 15, true, 0);
            honestRide("speed and jump change halfway through the ride", r);
        }
        {
            Ride r = new Ride(steps(11L), 0.5, 64.0, 0.5, 85, 0.175F, 0.5, DONKEY_HEIGHT);
            r.c.vehicleTypeName = "DONKEY";
            r.drive(1200, 8.0, 30, true, 0);
            honestRide("donkey (0.175, jump 0.5, 1.5 tall)", r);
        }
        {
            Ride r = new Ride(steps(12L), 0.5, 64.0, 0.5, 86, 0.175F, 0.5, HORSE_HEIGHT);
            r.c.vehicleTypeName = "MULE";
            r.drive(1200, 8.0, 30, true, 0);
            honestRide("mule (0.175, jump 0.5)", r);
        }
    }

    // =====================================================================
    //  currents and bubble columns
    // =====================================================================

    private static Ride ride(World w, double y, double z, long seed) {
        return new Ride(w, 0.5, y, z, seed, 0.3375F, 0.7, HORSE_HEIGHT);
    }

    /** A river {@code depth} deep across the arena (x -40 to 40, z -22 to 22), banks of stone on both sides. */
    private static World river(int depth) {
        return MountWorlds.river(arena("STONE"), -40, 40, -22, 22, depth, false);
    }

    /** Curtains of falling water against walls every eight cells across the arena. */
    private static World curtains() {
        return MountWorlds.curtains(arena("STONE"), -36, 40, 8, -40, 40);
    }

    /** A pool of radius 12, {@code depth} deep, full of bubble columns. */
    private static World bubblePool(int depth) {
        return MountWorlds.bubblePool(pool(12, depth), 12, depth);
    }

    /** Trenches of bubble columns every six cells across the arena, wall to wall. */
    private static World trenches() {
        return MountWorlds.bubbleTrenches(arena("STONE"), -40, 40, -40, 40);
    }

    /** {@link Ride#drive}, one tick at a time: how many ticks the horse's box touched a current or a column. */
    private static int forced(Ride r, int ticks, double turn, int jumps, boolean allKeys) {
        int n = 0;
        for (int i = 0; i < ticks; i++) {
            r.drive(1, turn, jumps, allKeys, 0);
            if (MountWorlds.inForce(r.world, r.horse.x, r.horse.y, r.horse.z, r.horse.width, r.horse.height)) {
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
            Ride r = ride(river(1), 64.0, 30.5, 200 + seed);
            int n = forced(r, 2500, 8.0, 15, true);
            forceRide("flowing river, 1 deep, in and out over the bank (seed " + seed + ")", r, n);
        }
        {
            Ride r = ride(river(2), 64.0, 30.5, 203);
            int n = forced(r, 2500, 8.0, 30, true);
            forceRide("river 2 deep (falling water underneath), with jumps", r, n);
        }
        {
            Ride r = ride(river(1), 63.0, 0.5, 204);
            int n = forced(r, 1500, 6.0, 15, false);
            forceRide("flowing river, only forward and backward", r, n);
        }
        {
            Ride r = ride(curtains(), 64.0, 0.5, 205);
            int n = forced(r, 2500, 8.0, 15, true);
            forceRide("waterfalls against the walls", r, n);
        }
        for (int depth : new int[]{3, 5}) {
            Ride r = ride(bubblePool(depth), 63.0 - depth, 0.5, 206 + depth);
            int n = forced(r, 2500, 8.0, 15, true);
            forceRide("bubble columns up and down, 2 to 5 wide, in water " + depth + " deep (inside and on top)", r,
                    n);
        }
        for (long seed = 1; seed <= 2; seed++) {
            Ride r = ride(trenches(), 64.0, 0.5, 212 + seed);
            int n = forced(r, 2500, 10.0, 20, true);
            forceRide("trenches of bubble columns: in and out from the side (seed " + seed + ")", r, n);
        }
        {
            World w = bubblePool(3);
            w.bubbleUnknown = true;
            Ride r = ride(w, 60.0, 0.5, 215);
            r.drive(2500, 8.0, 15, true, 0);
            int unknown = r.skippedFor(Lang.t("colonna di bolle", "bubble column"));
            truth("bubble columns of unknown direction: skipped, no flag", unknown > 0 && r.flags == 0
                    && r.judged > 0, r.line());
        }
        {
            Ride r = ride(river(1), 64.0, 30.5, 216);
            vfp26(r);
            r.drive(2500, 8.0, 15, true, 0);
            int current = r.skippedFor(Lang.t("corrente d'acqua", "water current"));
            truth("client 26.x (VFP rules): the current stays out of model, no flag", current > 0
                    && r.flags == 0 && r.judged > 0, r.line());
        }
    }

    /** The rider's exact engine switched to the 26.x rules, as after ExactEngine.VFP26_CONFIRMS. */
    static void vfp26(Ride r) {
        try {
            java.lang.reflect.Field f = dev.prisma.ac.physics.ExactEngine.class.getDeclaredField("vfp26");
            f.setAccessible(true);
            f.setBoolean(r.data.getExactEngine(), true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    // =====================================================================
    //  Moments out of model
    // =====================================================================

    private static void skips() {
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 90, 0.3375F, 0.7, HORSE_HEIGHT);
            r.c.vehicleMountedAt = Clock.millis();
            r.horse.horseSpeedMul = 1.6;
            r.drive(16, 6.0, 0, false, 0);
            r.horse.horseSpeedMul = 1.0;
            r.drive(400, 6.0, 0, true, 0);
            int mounted = r.skippedFor(Lang.t("appena salito", "just mounted"));
            truth("just mounted: the first second skipped, then judged", mounted >= 15 && r.flags == 0
                    && r.judged > 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 91, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(200, 6.0, 0, true, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehiclePushedAt = Clock.millis();
                r.horse.vx += 0.8;
                r.horse.vy += 0.4;
                r.drive(60, 6.0, 0, true, 0);
            }
            int pushed = r.skippedFor(Lang.t("cavallo spinto dal server", "horse pushed by the server"));
            truth("server pushes: skipped", pushed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 92, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(200, 6.0, 0, true, 0);
            for (int k = 0; k < 5; k++) {
                r.disturbed = true;
                for (int i = 0; i < 20; i++) {
                    r.horse.vx += 0.05;
                    r.drive(1, 6.0, 0, true, 0);
                }
                r.disturbed = false;
                r.drive(60, 6.0, 0, true, 0);
            }
            int close = r.skippedFor(Lang.t("entita' vicina al cavallo", "entity close to the horse"));
            truth("mob pushing the horse: skipped", close > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 93, 0.3375F, 0.7, HORSE_HEIGHT);
            r.drive(200, 6.0, 0, true, 0);
            for (int k = 0; k < 5; k++) {
                r.c.vehicleCorrectedAt = Clock.millis();
                r.horse.x += 0.6;
                r.horse.vx = 0.0;
                r.horse.vz = 0.0;
                r.drive(60, 6.0, 0, true, 0);
            }
            int fixed = r.skippedFor(Lang.t("cavallo corretto dal server", "horse corrected by the server"));
            truth("server corrections: skipped", fixed > 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 94, 0.3375F, 0.7, HORSE_HEIGHT);
            r.c.vehicleTypeName = "CAMEL";
            r.horse.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0, true, 0);
            truth("camel: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
        {
            Ride r = new Ride(arena("STONE"), 0.5, 64.0, 0.5, 95, 0.3375F, 0.7, HORSE_HEIGHT);
            r.c.vehicleControl = MovementContext.CONTROL_NO;
            r.horse.horseSpeedMul = 1.5;
            r.drive(300, 6.0, 0, true, 0);
            truth("passenger not steering: not judged", r.judged == 0 && r.flags == 0, r.line());
        }
    }

    // =====================================================================
    //  Cheats
    // =====================================================================

    private interface Setup {
        void apply(Client horse);
    }

    private static void cheat(String name, boolean expected, World w, double y, int jumps, Setup setup) {
        Ride r = new Ride(w, 0.5, y, 0.5, 100 + cheats, 0.3375F, 0.7, HORSE_HEIGHT);
        r.drive(60, 6.0, 0, true, 0);
        setup.apply(r.horse);
        r.drive(1200, 6.0, jumps, true, 0);
        cheats++;
        boolean caught = r.flags > 0;
        if (caught) {
            cheatsCaught++;
        }
        if (r.msFlags > 0) {
            cheatsMountSpeed++;
        }
        if (caught && r.msFlags == 0) {
            cheatsBeyond++;
        }
        cheatLines.add(String.format("%-44s horsephysics %s (flags %d, odd ticks %d of %d), mountspeed %s (flags %d)",
                name, caught ? "CAUGHT" : "NOT CAUGHT", r.flags, r.odd, r.judged, r.msFlags > 0 ? "CAUGHT" : "NOT CAUGHT",
                r.msFlags));
        if (expected) {
            report(caught, "cheat: " + name, r.line());
        } else {
            System.out.printf("%-6s %-58s %s%n", "INFO", "cheat: " + name, r.line());
        }
    }

    private static void cheats() {
        cheat("speed 1.1x", true, arena("STONE"), 64.0, 15, h -> h.horseSpeedMul = 1.1);
        cheat("speed 1.2x", true, arena("STONE"), 64.0, 15, h -> h.horseSpeedMul = 1.2);
        cheat("speed 1.1x on blue ice", true, arena("BLUE_ICE"), 64.0, 15, h -> h.horseSpeedMul = 1.1);
        cheat("higher jump (1.15x)", false, arena("STONE"), 64.0, 60, h -> h.horseJumpMul = 1.15);
        cheat("higher jump (1.3x)", true, arena("STONE"), 64.0, 60, h -> h.horseJumpMul = 1.3);
        cheat("higher jump (1.5x)", true, arena("STONE"), 64.0, 60, h -> h.horseJumpMul = 1.5);
        cheat("longer jump (push 1.5x)", false, arena("STONE"), 64.0, 60, h -> h.horsePushMul = 1.5);
        cheat("longer jump (push 2x)", true, arena("STONE"), 64.0, 60, h -> h.horsePushMul = 2.0);
        cheat("longer jump (push 3x)", true, arena("STONE"), 64.0, 60, h -> h.horsePushMul = 3.0);
        cheat("rises (+0.02 a tick in the air)", true, arena("STONE"), 64.0, 60, h -> h.horseLift = 0.02);
        cheat("hovers in the air", true, arena("STONE"), 64.0, 60, h -> h.horseHover = true);
        cheat("no slowdown in water", true, pool(30, 4), 60.0, 15, h -> h.cheatWaterDrag = 0.91);
        cheat("no slowdown on soul sand", true, soulSandFloor(), 63.875, 15,
                h -> h.cheatNoSlowBlocks = true);
        // the forces of the world
        cheat("ignores the river current", true, river(1), 63.0, 15, h -> h.cheatCurrent = 0.0);
        cheat("river current at half", false, river(1), 63.0, 15, h -> h.cheatCurrent = 0.5);
        cheat("ignores the waterfalls", false, curtains(), 64.0, 15, h -> h.cheatNoWaterfall = true);
        cheat("ignores the bubble columns", true, bubblePool(3), 60.0, 15, h -> h.cheatBubble = 0.0);
        cheat("bubble columns at half", true, bubblePool(3), 60.0, 15, h -> h.cheatBubble = 0.5);
        cheat("every column pushes as from on top", false, bubblePool(3), 60.0, 15, h -> h.cheatBubbleTop = true);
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
