package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.BoatPhysicsCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.BoatPhysics;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Boat bench, part C: the bench boat through the real check ({@link BoatPhysicsCheck}), with the two
 * threads in the order the server has them. Every server tick the main thread asks the check for its range and
 * hands it the blocks and whether an entity is close, as the plugin's sampler does; then the packets of that tick
 * reach the check. So the snapshot is the boat's own, taken around the last packet the server had, and the flags
 * are the check's (sum, buffer), not the engine's single ticks.
 *
 * <p>Honest rides must end with no flag; what is outside the model must be skipped; the bench cheats are reported
 * with the numbers they get.
 */
final class BoatRides {

    private static final int L = BoatLaps.L;
    private static final int R = BoatLaps.R;
    private static final int U = BoatLaps.U;
    private static final int D = BoatLaps.D;

    private static int honestRides;
    private static long honestPackets;
    private static long honestJudged;
    private static long honestOdd;
    private static int honestFlags;

    private BoatRides() {
    }

    // =====================================================================
    //  One ride
    // =====================================================================

    static final class Ride {
        final BoatClient boat;
        final BoatLaps.Blocks blocks;
        final PlayerData data;
        final MovementContext c;
        final BoatPhysicsCheck check;
        private final ArrayDeque<double[]> wire = new ArrayDeque<>();
        private final Random net;
        private int stall;
        /** The client stops sending for some ticks, then everything arrives together. */
        boolean bursts;
        /** What the main thread would find around the boat: boxes (minX, minY, minZ, maxX, maxY, maxZ). */
        final List<double[]> entities = new ArrayList<>();
        /** false: the sampler does not say that an entity is close (to see what the skip is worth). */
        boolean tells = true;
        /** The packets go through PlayerData, as from the listener, instead of straight to the check. */
        boolean throughData;
        /** the round trip (ms) and how much later a packet may arrive on top of half of it (ms). */
        private int ping;
        private int jitter;
        private long lastArrival;
        /** velocities the server sent for the boat, on their way: {arrival, vx, vy, vz, eject}. */
        private final ArrayDeque<double[]> toClient = new ArrayDeque<>();
        /** the server sends the bubble column's push (AbstractBoat.tickBubbleColumn) to the client. */
        boolean launches;
        /** server ticks in a row the boat the server knows was above a column. */
        private int aboveTicks;
        private double[] serverAt;
        /** the rider was thrown out of the boat: nothing more is sent. */
        boolean ejected;
        int sentVelocities;

        int packets;
        int judged;
        int matched;
        int skipped;
        int warming;
        /** Ticks the engine could not explain (the check sums them, it does not flag them one by one). */
        int odd;
        int flags;
        int firstFlag;
        String flagInfo = "";
        final Map<String, Integer> reasons = new TreeMap<>();
        /** Per packet: why it was not judged, or "" when it was. */
        final List<String> trace = new ArrayList<>();

        Ride(World world, double x, double y, double z, long seed) {
            this(world, world, x, y, z, seed);
        }

        /** {@code client}: the world the boat moves in. {@code seen}: the world the server reads. */
        Ride(World client, World seen, double x, double y, double z, long seed) {
            Clock.set(1_000_000_000L);
            boat = new BoatClient(client, x, y, z, 0.0F);
            blocks = new BoatLaps.Blocks(seen);
            net = new Random(seed);
            data = new PlayerData(new UUID(126L, seed), "barca");
            c = data.getContext();
            c.inBoat = true;
            c.vehicleId = 126;
            c.vehicleControl = MovementContext.CONTROL_YES;
            c.vehicleMountedAt = Clock.millis() - 10_000L;
            data.setInVehicle(true);
            data.onTickEnd();
            check = data.getBoatPhysicsCheck();
            Check.testSink = (from, info) -> {
                if (from == check) {
                    flags++;
                    if (flags == 1) {
                        firstFlag = packets + 1;
                        flagInfo = info;
                    }
                }
            };
        }

        void run(int keys, int count) {
            for (int i = 0; i < count; i++) {
                tick(keys);
            }
        }

        /** the packets take {@code rtt / 2} ms each way, plus up to {@code extra} ms at random. */
        Ride ping(int rtt, int extra) {
            ping = rtt;
            jitter = extra;
            data.setTransactionPing(rtt);
            return this;
        }

        /** the server sends a velocity for the boat (stamped by the listener), the client has it later. */
        void velocity(double vx, double vy, double vz, boolean eject) {
            c.vehiclePushedAt = Clock.millis();
            toClient.addLast(new double[]{arrival(), vx, vy, vz, eject ? 1.0 : 0.0});
            sentVelocities++;
        }

        /** When a packet sent now arrives at the other side: in order, half the ping and the jitter later. */
        private long arrival() {
            long at = Math.max(lastArrival, Clock.millis() + ping / 2 + (jitter > 0 ? net.nextInt(jitter + 1) : 0));
            lastArrival = at;
            return at;
        }

        /** One server tick: the sampler, one client tick, the packets that arrive. */
        void tick(int keys) {
            Clock.set(Clock.millis() + 50L);
            if (ejected) {
                return;
            }
            double[] range = check.range();
            if (range != null) {
                check.sample(blocks, tells && near(range));
            }
            while (!toClient.isEmpty() && toClient.peekFirst()[0] <= Clock.millis()) {
                double[] v = toClient.pollFirst();
                boat.vx = v[1];
                boat.vy = v[2];
                boat.vz = v[3];
                if (v[4] != 0.0) {
                    // the rider is thrown out: nothing more to steer
                    ejected = true;
                    return;
                }
            }
            boat.tick((keys & L) != 0, (keys & R) != 0, (keys & U) != 0, (keys & D) != 0);
            wire.addLast(new double[]{boat.x, boat.y, boat.z, boat.yaw, ping > 0 || jitter > 0 ? arrival() : 0.0});
            if (bursts) {
                if (stall == 0) {
                    int p = net.nextInt(1000);
                    stall = p < 3 ? 20 : p < 80 ? 1 + net.nextInt(4) : 0;
                }
                if (stall > 0) {
                    stall--;
                    return;
                }
            }
            while (!wire.isEmpty() && wire.peekFirst()[4] <= Clock.millis()) {
                double[] p = wire.pollFirst();
                if (throughData) {
                    data.handleVehicleMove(p[0], p[1], p[2], (float) p[3]);
                } else {
                    check.onVehicleMove(p[0], p[1], p[2], (float) p[3]);
                }
                data.onTickEnd();
                count(check.getLastVerdict());
                serverAt = p;
            }
            if (launches && serverAt != null) {
                launch();
            }
        }

        /**
         * AbstractBoat on the server: above a column (the air over it) the bubble time runs; after 60 ticks
         * an up column throws the boat up (2.7 with a player in it, the server's own speed being zero), a down one
         * pulls it (-0.7) and throws the rider out. The server sends that velocity.
         */
        private void launch() {
            Boolean down = above(boat.world, serverAt[0], serverAt[1], serverAt[2]);
            aboveTicks = down == null ? 0 : aboveTicks + 1;
            if (aboveTicks >= 60) {
                aboveTicks = 0;
                velocity(0.0, down ? -0.7 : 2.7, 0.0, down);
            }
        }

        private boolean near(double[] r) {
            for (double[] e : entities) {
                if (e[0] < r[3] && e[3] > r[0] && e[1] < r[4] && e[4] > r[1] && e[2] < r[5] && e[5] > r[2]) {
                    return true;
                }
            }
            return false;
        }

        private void count(BoatPhysics.Verdict v) {
            packets++;
            if (v == null || !v.judged) {
                skipped++;
                String reason = v == null || v.reason == null ? "?" : v.reason;
                reasons.merge(reason, 1, Integer::sum);
                trace.add(reason);
                return;
            }
            trace.add("");
            judged++;
            if (v.flag) {
                odd++;
            } else if (v.warming) {
                warming++;
            } else {
                matched++;
            }
        }

        int skippedFor(String reason) {
            return reasons.getOrDefault(reason, 0);
        }

        String line() {
            StringBuilder sb = new StringBuilder(String.format(
                    "packets %d: judged %d, skipped %d, warming up %d, odd ticks %d, flags %d",
                    packets, judged, skipped, warming, odd, flags));
            boolean first = true;
            for (Map.Entry<String, Integer> e : reasons.entrySet()) {
                sb.append(first ? " [" : ", ").append(e.getKey()).append(' ').append(e.getValue());
                first = false;
            }
            return first ? sb.toString() : sb + "]";
        }

        String bare() {
            return String.format("odd ticks %d of %d judged, check flags %d", odd, judged, flags);
        }

        String caught() {
            if (flags == 0) {
                return String.format("NOT CAUGHT: flag 0 (odd ticks %d of %d judged, skipped %d)", odd, judged,
                        skipped);
            }
            return String.format("flags %d, the first at packet %d (%.1f s); odd ticks %d of %d judged", flags,
                    firstFlag, firstFlag / 20.0, odd, judged);
        }
    }

    // =====================================================================
    //  The cases
    // =====================================================================

    static void run() {
        try {
            System.out.println("BOAT BENCH - part C: the real check (boatphysics) with its snapshot, honest laps"
                    + " (0 flags)");
            for (int pass = 0; pass < 2; pass++) {
                boolean bursts = pass == 1;
                String how = bursts ? ", packets in bursts" : "";
                land(bursts, how);
                arena("ICE", 24, 42L, bursts, "ice: random lap in a pen" + how);
                arena("BLUE_ICE", 30, 43L, bursts, "blue ice: random lap in a pen" + how);
                water(bursts, how);
                drop(bursts, how);
                wall(bursts, how);
                forces(bursts, how);
            }
            lagging();
            launched();
            System.out.printf("HONEST (check): %d laps, %d packets, %d judged, odd ticks %d, flags %d%n",
                    honestRides, honestPackets, honestJudged, honestOdd, honestFlags);
            BoatBench.truth("honest: no flag of the check in all of part C", honestFlags == 0,
                    honestFlags + " flags");
            BoatBench.truth("honest: no tick the engine cannot explain", honestOdd == 0, honestOdd + " ticks");

            System.out.println("BOAT BENCH - part C: outside the model (skipped, never flagged)");
            otherVersion();
            mob();
            otherBoat();
            pushed("STONE", 200);
            pushed("ICE", 900);
            wallRemovedLate();
            blockPlacedLate();
            oneMoreTick();
            notJudged();
            wiring();

            System.out.println("BOAT BENCH - part C: simulated cheats through the check (the numbers as they are)");
            cheats();
        } finally {
            Check.testSink = null;
            Clock.release();
        }
    }

    // ---- honest ----

    private static void land(boolean bursts, String how) {
        World w = BoatLaps.arena("STONE", 10);
        w.block(3, 64, 3, "STONE").block(3, 65, 3, "STONE").block(5, 64, -3, "STONE");
        w.slab(-4, 64, 2).slab(-4, 64, 3).carpet(2, 64, -5).carpet(3, 64, -5);
        w.add(new World.Box(-2.625, 64.0, -5.625, -2.375, 65.5, -5.375, "OAK_FENCE"));
        Ride ride = new Ride(w, 0.5, 64.0, 0.5, 41L);
        ride.bursts = bursts;
        drive(ride, 41L, 6000);
        honest("ground: random lap among walls, slab, carpet, fence" + how, ride);
    }

    private static void arena(String ground, int r, long seed, boolean bursts, String name) {
        Ride ride = new Ride(BoatLaps.arena(ground, r), 0.5, 64.0, 0.5, seed);
        ride.bursts = bursts;
        drive(ride, seed, 6000);
        honest(name, ride);
    }

    private static void water(boolean bursts, String how) {
        World w = BoatLaps.pool(12, 1);
        for (int x = 4; x <= 7; x++) {
            for (int z = -6; z <= -3; z++) {
                w.slab(x, 62, z);
            }
        }
        Ride ride = new Ride(w, 0.5, 63.2, 0.5, 44L);
        ride.bursts = bursts;
        drive(ride, 44L, 6000);
        honest("still water: dive from standstill and random lap in a pool" + how, ride);
    }

    private static void drop(boolean bursts, String how) {
        World w = new World().floor(-3, 3, -3, 10, 63, "STONE").floor(-3, 3, 11, 60, 59, "STONE");
        Ride ride = new Ride(w, 0.5, 64.0, 0.5, 45L);
        ride.bursts = bursts;
        ride.run(U, 260);
        honest("drop: fall of 4 blocks onto the ground" + how, ride);
    }

    private static void wall(boolean bursts, String how) {
        World w = new World().floor(-30, 30, -3, 22, 63, "STONE");
        for (int x = -30; x <= 30; x++) {
            w.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
        }
        Ride ride = new Ride(w, 0.5, 64.0, 0.5, 46L);
        ride.bursts = bursts;
        ride.run(U, 260);
        ride.run(U | L, 60);
        ride.run(U, 200);
        ride.run(U | R, 80);
        ride.run(U, 150);
        ride.run(D, 100);
        honest("wall: into it, slanting along the wall, away in reverse" + how, ride);
    }

    /** a river and a pool of columns, partly under a ceiling, at random. */
    private static void forces(boolean bursts, String how) {
        Ride river = new Ride(BoatLaps.river(1), 0.5, 64.2, 0.5, 47L);
        river.bursts = bursts;
        drive(river, 47L, 6000);
        honest("current: river 1 deep, random lap" + how, river);
        Ride pool = new Ride(BoatLaps.columnPool(3), 0.5, 63.2, 0.5, 48L);
        pool.bursts = bursts;
        drive(pool, 48L, 6000);
        honest("bubble columns: pool 3 deep, partly under a slab ceiling" + how, pool);
    }

    /** the same with the packets late: 300 and 600 ms of ping, with jitter. */
    private static void lagging() {
        int[][] pings = {{300, 100}, {600, 250}};
        for (int[] p : pings) {
            String how = ", ping " + p[0] + " ms and up to " + p[1] + " ms of jitter";
            Ride river = new Ride(BoatLaps.river(2), 0.5, 64.2, 0.5, 49L).ping(p[0], p[1]);
            drive(river, 49L, 6000);
            honest("current: river 2 deep" + how, river);
            Ride pool = new Ride(BoatLaps.columnPool(5), 0.5, 63.2, 0.5, 50L).ping(p[0], p[1]);
            drive(pool, 50L, 6000);
            honest("bubble columns: pool 5 deep" + how, pool);
        }
    }

    /**
     * a pool whose water is all one column: the boat stays above it, where the client does not push it.
     * The server throws it up after three seconds and sends the velocity, which reaches the client half a ping later
     * (300 and 600 ms, with jitter): the boat, left alone, flies, falls back on the column and is thrown again. Or the
     * server pulls it down and throws the rider out; or it does not send anything.
     */
    private static void launched() {
        int[][] pings = {{300, 100}, {600, 250}};
        for (int[] p : pings) {
            Ride up = new Ride(columns(false), 0.5, 63.2, 0.5, 51L).ping(p[0], p[1]);
            up.launches = true;
            up.run(0, 4000);
            honest("upward column under the still boat, launched by the server " + up.sentVelocities
                    + " times, ping " + p[0] + " ms", up);
        }
        Ride down = new Ride(columns(true), 0.5, 63.2, 0.5, 52L).ping(300, 100);
        down.launches = true;
        drive(down, 52L, 600);
        honest("downward column under the boat: pulled down and the rider thrown out, ping 300 ms", down);
        boolean[] dirs = {false, true};
        for (boolean d : dirs) {
            Ride quiet = new Ride(columns(d), 0.5, 63.2, 0.5, 53L).ping(300, 100);
            drive(quiet, 53L, 4000);
            honest("column pushing " + (d ? "down" : "up") + " under the boat, the server does not send the VELOCITY",
                    quiet);
        }
    }

    // ---- outside the model ----

    /** a 26.x client on 1.21.11 rules: its boat's currents and columns stay out of the model. */
    private static void otherVersion() {
        Ride ride = new Ride(BoatLaps.river(1), 0.5, 64.2, 0.5, 54L);
        try {
            java.lang.reflect.Field f = dev.prisma.ac.physics.ExactEngine.class.getDeclaredField("vfp26");
            f.setAccessible(true);
            f.setBoolean(ride.data.getExactEngine(), true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        drive(ride, 54L, 2000);
        outside("current: 26.x client on the 1.21.11 rules", ride);
    }

    /** A mob beside the lane pushes the boat while it passes. The sampler sees it in the range and says so. */
    private static void mob() {
        for (int pass = 0; pass < 2; pass++) {
            Ride ride = new Ride(new World().floor(-4, 4, -3, 80, 63, "STONE"), 0.5, 64.0, 0.5, 51L);
            ride.tells = pass == 0;
            ride.entities.add(new double[]{1.4, 64.0, 9.7, 2.0, 65.95, 10.3});
            for (int t = 0; t < 300; t++) {
                if (Math.abs(ride.boat.z - 10.0) < 0.9) {
                    ride.boat.vx -= 0.02;
                }
                ride.tick(U);
            }
            if (ride.tells) {
                outside("mob beside the lane pushing the boat", ride);
                BoatBench.truth("mob close: the ticks skipped for the entity",
                        ride.skippedFor(Lang.t("entita' vicina alla barca", "entity close to the boat")) > 18,
                        ride.line());
            } else {
                note("pushing mob, if the sampler does not say so", ride.bare());
            }
        }
    }

    /** Another boat is a wall only the client has. */
    private static void otherBoat() {
        for (int pass = 0; pass < 2; pass++) {
            World seen = new World().floor(-4, 4, -3, 80, 63, "STONE");
            World client = seen.copy();
            double[] box = {0.5 - BoatClient.HALF, 64.0, 20.0 - BoatClient.HALF, 0.5 + BoatClient.HALF,
                    64.0 + BoatClient.HEIGHT, 20.0 + BoatClient.HALF};
            client.add(new World.Box(box[0], box[1], box[2], box[3], box[4], box[5], "BOAT"));
            Ride ride = new Ride(client, seen, 0.5, 64.0, 0.5, 52L);
            ride.tells = pass == 0;
            ride.entities.add(box);
            for (int t = 0; t < 420; t++) {
                ride.tick(t < 260 ? U : D | L);
            }
            if (ride.tells) {
                outside("bump with another boat", ride);
            } else {
                note("bump with another boat, if the sampler does not say so", ride.bare());
            }
        }
    }

    /** A velocity sent for the boat (explosion, plugin): the listener stamps vehiclePushedAt. */
    private static void pushed(String ground, int length) {
        for (int pass = 0; pass < 2; pass++) {
            boolean told = pass == 0;
            Ride ride = new Ride(new World().floor(-2, 2, -2, length, 63, ground), 0.5, 64.0, 0.5, 53L);
            for (int t = 0; t < 300; t++) {
                if (t == 100 && told) {
                    ride.c.vehiclePushedAt = Clock.millis();
                }
                if (t == 101) {
                    ride.boat.vz += 0.8;
                }
                ride.tick(U);
            }
            String where = "STONE".equals(ground) ? "ground" : "ice";
            if (told) {
                outside(where + ": pushed by the server by 0.8 (vehiclePushedAt)", ride);
            } else {
                note(where + ": pushed by the server, without vehiclePushedAt", ride.bare());
            }
        }
    }

    /** The server removes a wall the boat is pushing against; the client goes on seeing it for some ticks. */
    private static void wallRemovedLate() {
        int[] lates = {4, 12};
        for (int late : lates) {
            World seen = new World().floor(-3, 3, -3, 80, 63, "STONE");
            for (int x = -3; x <= 3; x++) {
                seen.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
            }
            World client = seen.copy();
            Ride ride = new Ride(client, seen, 0.5, 64.0, 0.5, 54L);
            for (int t = 0; t < 400; t++) {
                if (t == 220 || t == 220 + late) {
                    World target = t == 220 ? seen : client;
                    for (int x = -3; x <= 3; x++) {
                        target.remove(x, 64, 20);
                        target.remove(x, 65, 20);
                    }
                    ride.blocks.changed();
                }
                ride.tick(U);
            }
            if (late == 4) {
                outside("wall removed by the server, the client sees it 4 ticks later", ride);
            } else {
                note("wall removed by the server, the client sees it " + late + " ticks later (beyond the wait)", ride.bare());
            }
        }
    }

    /** The server puts a block right in front of the bow; the client drives on through it for some ticks. */
    private static void blockPlacedLate() {
        int[] lates = {4, 12};
        for (int late : lates) {
            World seen = new World().floor(-3, 3, -3, 80, 63, "STONE");
            World client = seen.copy();
            Ride ride = new Ride(client, seen, 0.5, 64.0, 0.5, 55L);
            int z = 0;
            for (int t = 0; t < 300; t++) {
                if (t == 100) {
                    z = (int) Math.floor(ride.boat.z + BoatClient.HALF) + 1;
                }
                if (t == 100 || t == 100 + late) {
                    World target = t == 100 ? seen : client;
                    target.block(0, 64, z, "STONE").block(0, 65, z, "STONE");
                    ride.blocks.changed();
                }
                ride.tick(U);
            }
            if (late == 4) {
                outside("block placed in front of the bow, the client sees it 4 ticks later", ride);
            } else {
                note("block placed in front of the bow, the client sees it " + late + " ticks later", ride.bare());
            }
        }
    }

    /** After the reason not to judge ends, exactly one more packet is skipped. */
    private static void oneMoreTick() {
        Ride ride = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 56L);
        ride.run(U, 60);
        ride.c.vehiclePushedAt = Clock.millis();
        int from = ride.trace.size();
        ride.run(U, 60);
        String pushed = Lang.t("barca spinta dal server", "boat pushed by the server");
        String after = Lang.t("subito dopo un tick saltato", "right after a skipped tick");
        int i = from;
        while (i < ride.trace.size() && pushed.equals(ride.trace.get(i))) {
            i++;
        }
        int held = i - from;
        boolean one = i + 1 < ride.trace.size() && after.equals(ride.trace.get(i))
                && ride.trace.get(i + 1).isEmpty();
        BoatBench.truth("push without a push: 1.5 s skipped, then only one tick more", held >= 29 && one
                && ride.flags == 0, "skipped " + held + ", " + ride.line());
    }

    /** Riders the check does not judge at all, each with a thrust doubled. */
    private static void notJudged() {
        Ride other = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 57L);
        other.data.setClientProtocol(PlayerData.PROTOCOL_26_1);
        other.boat.cheatThrust = 2.0;
        other.run(U, 300);
        BoatBench.truth("client 26.1: never judged (its boat was not read)", other.judged == 0
                && other.flags == 0, other.line());

        Ride passenger = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 58L);
        passenger.c.vehicleControl = MovementContext.CONTROL_NO;
        passenger.boat.cheatThrust = 2.0;
        passenger.run(U, 300);
        BoatBench.truth("passenger who does not steer: never judged", passenger.judged == 0 && passenger.flags == 0,
                passenger.line());

        Ride fresh = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 59L);
        fresh.c.vehicleMountedAt = Clock.millis();
        fresh.run(U, 100);
        int mounted = fresh.skippedFor(Lang.t("appena salito", "just mounted"));
        BoatBench.truth("just mounted: the first second skipped, then judged", mounted >= 18 && fresh.judged > 0
                && fresh.flags == 0, fresh.line());
    }

    /** The packets through PlayerData, as the listener hands them over. */
    private static void wiring() {
        Ride clean = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 60L);
        clean.throughData = true;
        clean.run(U, 600);
        Ride fast = new Ride(new World().floor(-2, 2, -2, 200, 63, "STONE"), 0.5, 64.0, 0.5, 61L);
        fast.throughData = true;
        fast.boat.cheatThrust = 2.0;
        fast.run(U, 600);
        BoatBench.truth("from PlayerData.handleVehicleMove: honest 0 flags, push x2 flagged", clean.flags == 0
                && clean.judged > 0 && fast.flags > 0, "honest: " + clean.line() + " | x2: " + fast.caught());
    }

    // ---- cheats ----

    private static void cheats() {
        double[] factors = {1.02, 1.1, 1.5, 2.0};
        for (double f : factors) {
            Ride ride = new Ride(new World().floor(-2, 2, -2, 300, 63, "STONE"), 0.5, 64.0, 0.5, 70L);
            ride.boat.cheatThrust = f;
            ride.run(U, 1200);
            cheat("ground: push x" + f + " for 60 s", ride);
        }
        Ride onOff = new Ride(new World().floor(-2, 2, -2, 300, 63, "STONE"), 0.5, 64.0, 0.5, 71L);
        for (int t = 0; t < 2400; t++) {
            onOff.boat.cheatThrust = t % 100 < 10 ? 1.5 : 1.0;
            onOff.tick(U);
        }
        cheat("ground: push x1.5 for 10 ticks every 100, 120 s", onOff);

        Ride ice = new Ride(new World().floor(-2, 2, -2, 1400, 63, "ICE"), 0.5, 64.0, 0.5, 72L);
        ice.boat.cheatThrust = 1.1;
        ice.run(U, 600);
        cheat("ice: push x1.1 for 30 s", ice);

        Ride water = new Ride(BoatLaps.channel(400), 0.5, 63.2, 0.5, 73L);
        water.run(0, 60);
        water.boat.cheatThrust = 1.5;
        water.run(U, 600);
        cheat("water: push x1.5 for 30 s", water);

        Ride arena = new Ride(BoatLaps.arena("STONE", 10), 0.5, 64.0, 0.5, 74L);
        arena.boat.cheatThrust = 1.1;
        drive(arena, 74L, 3000);
        cheat("ground: push x1.1 in a random lap", arena);

        Ride burst = new Ride(BoatLaps.arena("STONE", 10), 0.5, 64.0, 0.5, 75L);
        burst.boat.cheatThrust = 1.5;
        burst.bursts = true;
        drive(burst, 75L, 3000);
        cheat("ground: push x1.5 in a random lap, packets in bursts", burst);

        Ride slick = new Ride(new World().floor(-2, 2, -2, 1400, 63, "STONE"), 0.5, 64.0, 0.5, 76L);
        slick.boat.cheatFriction = 0.98F;
        slick.run(U, 600);
        cheat("ground: ice friction on stone", slick);

        Ride lift = new Ride(new World().floor(-2, 2, -2, 120, 63, "STONE"), 0.5, 64.0, 0.5, 77L);
        lift.boat.cheatLift = 0.05;
        lift.run(U, 100);
        cheat("ground: the boat rises (0.05 per tick) for 5 s", lift);

        World ledge = new World().floor(-3, 3, -3, 10, 63, "STONE").floor(-3, 3, 11, 120, 43, "STONE");
        Ride glide = new Ride(ledge, 0.5, 64.0, 0.5, 78L);
        glide.boat.cheatLift = 0.03;
        glide.run(U, 300);
        cheat("drop: braked fall (0.03 less per tick)", glide);

        // the currents and the columns are redone now
        Ride thrust = new Ride(BoatLaps.river(1), 0.5, 64.2, 0.5, 79L);
        thrust.boat.cheatThrust = 1.5;
        drive(thrust, 79L, 3000);
        cheat("current: push x1.5 in the river", thrust);
        Ride still = new Ride(BoatLaps.river(1), 0.5, 64.2, 0.5, 80L);
        still.boat.cheatCurrent = 0.0;
        drive(still, 80L, 3000);
        cheat("current: the boat ignores it", still);
        Ride noBubbles = new Ride(BoatLaps.columnPool(3), 0.5, 63.2, 0.5, 81L);
        noBubbles.boat.cheatNoBubbles = true;
        drive(noBubbles, 81L, 3000);
        cheat("bubble columns: the boat ignores them", noBubbles);
        Ride top = new Ride(BoatLaps.columnPool(3), 0.5, 63.2, 0.5, 82L);
        top.boat.cheatBubbleTop = true;
        drive(top, 82L, 3000);
        cheat("bubble columns: they push from above too", top);
    }

    /** a walled pool of radius 8, three deep, whose water is all one column (true: down). */
    private static World columns(boolean down) {
        return BoatLaps.pool(8, 3).bubbles(-8, 8, 60, 62, -8, 8, down);
    }

    /**
     * the column under the boat at (x, y, z) whose cell above has no block and no liquid (the direction,
     * true: down), or null: BubbleColumnBlock.entityInside calls onAboveBubbleColumn there.
     */
    private static Boolean above(World w, double x, double y, double z) {
        double e = 1.0E-5;
        int x0 = (int) Math.floor(x - BoatClient.HALF + e);
        int x1 = (int) Math.floor(x + BoatClient.HALF - e);
        int z0 = (int) Math.floor(z - BoatClient.HALF + e);
        int z1 = (int) Math.floor(z + BoatClient.HALF - e);
        for (int cx = x0; cx <= x1; cx++) {
            for (int cy = (int) Math.floor(y + e); cy <= (int) Math.floor(y + BoatClient.HEIGHT - e); cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    Boolean down = w.bubbleAt(cx, cy, cz);
                    if (down != null && w.inCell(cx, cy + 1, cz).isEmpty() && !w.isWater(cx, cy + 1, cz)) {
                        return down;
                    }
                }
            }
        }
        return null;
    }

    // =====================================================================
    //  Helpers
    // =====================================================================

    private static void drive(Ride ride, long seed, int ticks) {
        BoatLaps.Driver driver = new BoatLaps.Driver(seed);
        for (int t = 0; t < ticks; t++) {
            ride.tick(driver.next());
        }
    }

    /** An honest ride: no flag from the check, and it did judge. */
    private static void honest(String name, Ride ride) {
        honestRides++;
        honestPackets += ride.packets;
        honestJudged += ride.judged;
        honestOdd += ride.odd;
        honestFlags += ride.flags;
        BoatBench.report(ride.flags == 0 && ride.judged > 0, name, ride.line());
    }

    /** A case outside the model: no flag, and the ticks it is about were skipped. */
    private static void outside(String name, Ride ride) {
        BoatBench.report(ride.flags == 0 && ride.skipped > 2, name, ride.line());
    }

    private static void cheat(String name, Ride ride) {
        System.out.printf("%-6s %-58s %s%n", "CHEAT", name, ride.caught());
    }

    private static void note(String name, String detail) {
        System.out.printf("%-6s %-58s %s%n", "NOTE", name, detail);
    }
}
