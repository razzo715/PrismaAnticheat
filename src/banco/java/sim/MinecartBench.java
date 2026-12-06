package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * Minecart bench. Only the server moves a minecart and its passenger: handleMoveVehicle drops a
 * VEHICLE_MOVE unless its sender controls the vehicle (getControllingPassenger, null for a minecart), the vanilla
 * client never sends one from a minecart (only its rotation and its keys), and the server drops the passenger's
 * position too. So there is no engine to write. The bench checks that the checks we already have behave around
 * minecarts ({@link Bench#RIDE}).
 * <ul>
 *   <li>Part A: a modified client (EntityControl, VehicleFly) sends VEHICLE_MOVE from a minecart that is still,
 *   running, going uphill, or just switched to from a boat. Nosaddle must judge every packet outside the grace after
 *   the mount and after the teleport, and flag at the 11th judged packet.</li>
 *   <li>Part B: honest rides must end with no flag at all. The cases are: flat; up and down a hill, with exits at the
 *   bottom, on the slopes and at the top; the shift exit; minecart to boat to minecart, on foot and with a direct
 *   switch; teleports while seated; exits next to the minecart. Each runs with 1.21.11, 26.3 and 1.21.1 clients.</li>
 * </ul>
 * The exact engine judges the 1.21.1 walks only with the key search on, as on a server started with
 * -Dprisma.physics121=true: run it with JAVA_TOOL_OPTIONS=-Dprisma.physics121=true to cover that too.
 */
public final class MinecartBench {

    /** A minecart on a flat rail laid on a block whose top is at 64 (the rail sits 1/16 above it). */
    private static final double RAIL = 64.0625;
    /** The z of the flat track (away from the hill) and of the hill track. */
    private static final double FLAT_Z = -10.5;
    private static final double HILL_Z = 0.5;

    private static final Bench.Net[] NETS = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.STALLS,
            Scenarios.TERRIBLE, new Bench.Net("ping 250ms", 250, 30, 0, 0)};
    private static final long[] SEEDS = {1L, 2L};
    private static final String[] VERSIONS = {"1.21.11", "26.3", "1.21.1"};

    private static int failures;
    private static int checks;

    private static int cheatRuns;
    private static int cheatCaught;
    private static int cheatEleventh;
    private static long cheatMoves;
    private static long cheatJudged;
    private static long cheatFlags;

    private static int honestRuns;
    private static int honestFlagged;
    private static long honestBoatMoves;
    private static final Map<String, Integer> honestByCheck = new TreeMap<>();

    private MinecartBench() {
    }

    public static void main(String[] args) {
        System.out.println("MINECART BENCH - part A: VEHICLE_MOVE from a minecart (modified client: EntityControl,"
                + " VehicleFly)");
        partA();
        System.out.println();
        System.out.println("MINECART BENCH - part B: honest minecart rides (climbs, descents, exits, changes of"
                + " vehicle, teleport)");
        partB();
        System.out.println();
        System.out.printf("CHEAT: %d runs, caught by nosaddle %d, first alert at the 11th judged packet in %d;"
                + " VEHICLE_MOVE %d, judged %d, nosaddle alerts %d%n", cheatRuns, cheatCaught, cheatEleventh,
                cheatMoves, cheatJudged, cheatFlags);
        System.out.printf("HUMANS: %d runs, %d with flags%s; boat VEHICLE_MOVE %d, judged by nosaddle 0 expected%n",
                honestRuns, honestFlagged, honestByCheck.isEmpty() ? "" : " " + honestByCheck, honestBoatMoves);
        System.out.println(failures == 0 ? "MINECART BENCH: ALL OK (" + checks + " tests)"
                : "MINECART BENCH: " + failures + " TESTS FAILED of " + checks);
        System.exit(failures == 0 ? 0 : 1);
    }

    // =====================================================================
    //  The world and the tracks
    // =====================================================================

    /** The top of the column at block (x, z): the hill (z -6..8) climbs from x 10 to 15, stays flat to 25, goes down to 30. */
    static int top(int x, int z) {
        if (z < -6 || z > 8) {
            return 64;
        }
        if (x >= 10 && x <= 15) {
            return 65 + (x - 10);
        }
        if (x >= 16 && x <= 25) {
            return 70;
        }
        if (x >= 26 && x <= 30) {
            return 70 - (x - 25);
        }
        return 64;
    }

    static World world() {
        World w = new World().floor(-40, 40, -40, 40, 63, "STONE");
        for (int x = 10; x <= 30; x++) {
            for (int z = -6; z <= 8; z++) {
                for (int y = 64; y < top(x, z); y++) {
                    w.block(x, y, z, "STONE");
                }
            }
        }
        return w;
    }

    /** The rail's height at x along the hill track (ascending rails go one block up or down per block). */
    static double railY(double x) {
        if (x <= 10) {
            return RAIL;
        }
        if (x <= 16) {
            return RAIL + (x - 10);
        }
        if (x <= 25) {
            return RAIL + 6;
        }
        if (x <= 31) {
            return RAIL + 6 - (x - 25);
        }
        return RAIL;
    }

    /** A minecart along +x at z, starting from x0: still until t0, then {@code speed} blocks a tick up to t1, then still. */
    static IntFunction<double[]> track(double x0, double z, int t0, int t1, double speed, boolean hill) {
        return t -> {
            double x = x0 + speed * Math.max(0, Math.min(t, t1) - t0);
            return new double[]{x, hill ? railY(x) : RAIL, z, -90.0};
        };
    }

    /** Where Entity.dismountTo puts the rider: the next cell across the rail ({@code side} +1 or -1), on its top. */
    static double[] beside(Bench.Ride.Vehicle cart, int tick, double side) {
        double[] v = cart.at(tick);
        int cx = (int) Math.floor(v[0]);
        double z = v[2] + side;
        return new double[]{cx + 0.5, top(cx, (int) Math.floor(z)), z};
    }

    /** How many ticks before the dismount the shift must go down to reach the server in time on this network. */
    static int lead(Bench.Net net) {
        return (int) Math.ceil((2.0 * net.latency + net.jitter + net.stallMs + 1) / 50.0) + 2;
    }

    // =====================================================================
    //  A case: the ride, the keys, where it starts
    // =====================================================================

    private static final class Keys implements IntFunction<Client.Input> {
        private final List<int[]> sneak = new ArrayList<>();
        private final List<int[]> forward = new ArrayList<>();

        Keys sneak(int from, int to) {
            sneak.add(new int[]{from, to});
            return this;
        }

        Keys forward(int from, int to) {
            forward.add(new int[]{from, to});
            return this;
        }

        private static boolean in(List<int[]> spans, int i) {
            for (int[] s : spans) {
                if (i >= s[0] && i < s[1]) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Client.Input apply(int i) {
            Client.Input in = Client.Input.of(in(forward, i) ? 1f : 0f, 0f, false, false);
            in.sneak = in(sneak, i);
            return in;
        }
    }

    private static final class Case {
        final String name;
        final Bench.Ride ride = new Bench.Ride();
        final Keys keys = new Keys();
        double sx;
        double sz;
        int ticks;
        IntFunction<Float> yaws = i -> 0f;

        Case(String name) {
            this.name = name;
        }

        Case start(double x, double z) {
            sx = x;
            sz = z;
            return this;
        }

        /** a shift exit: the shift held from {@code lead} ticks before the server's dismount to 5 ticks after */
        Case shiftExit(int tick, double[] to, double[] via, Bench.Net net) {
            ride.dismount(tick, to, via, true);
            keys.sneak(Math.max(0, tick - lead(net)), tick + 5);
            return this;
        }
    }

    private static Bench.Result go(Case c, Bench.Net net, long seed, int version) {
        c.ride.v26 = version == 1;
        Bench.RIDE = c.ride;
        boolean old = Bench.V1211;
        Bench.V1211 = version == 2;
        try {
            return Bench.run(world(), c.sx, 64.0, c.sz, c.ticks, c.keys, c.yaws, null, net, true, seed,
                    cl -> cl.vanilla = true, null);
        } finally {
            Bench.RIDE = null;
            Bench.V1211 = old;
        }
    }

    // =====================================================================
    //  Part A: VEHICLE_MOVE from a minecart
    // =====================================================================

    private static void partA() {
        List<Function<Bench.Net, Case>> cases = new ArrayList<>();
        cases.add(net -> {
            Case c = new Case("minecart standing still").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 0, 0, 0.0, false));
            c.ride.mount(20, cart, null);
            c.ticks = 150;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("minecart moving (0.4 per tick)").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 25, 150, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ticks = 150;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("minecart going uphill and downhill").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 25, 150, 0.3, true));
            c.ride.mount(20, cart, null);
            c.ticks = 150;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("right after the change boat -> minecart").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 0, 0, 0.0, false));
            Bench.Ride.Vehicle boat = c.ride.boat(0.5, 64.0, FLAT_Z - 3.5, 0f);
            c.ride.mount(20, boat, null);
            c.ride.mount(60, cart, new double[]{2.0, 64.0, FLAT_Z - 3.5});
            c.ticks = 190;
            return c;
        });
        String[] cheatNames = {"EntityControl", "VehicleFly"};
        for (Function<Bench.Net, Case> build : cases) {
            for (int cheat = 1; cheat <= 2; cheat++) {
                for (int version = 0; version < VERSIONS.length; version++) {
                    String name = null;
                    int runs = 0;
                    int caught = 0;
                    int eleventh = 0;
                    long moves = 0;
                    long judged = 0;
                    long flags = 0;
                    long expected = 0;
                    int firstMoveSum = 0;
                    List<String> bad = new ArrayList<>();
                    Map<String, Integer> others = new TreeMap<>();
                    for (Bench.Net net : NETS) {
                        for (long seed : SEEDS) {
                            Case c = build.apply(net);
                            c.ride.cheat = cheat;
                            name = c.name;
                            Bench.Result r = go(c, net, seed, version);
                            int ns = r.flags.getOrDefault("nosaddle", 0);
                            runs++;
                            moves += r.rideMoves;
                            judged += r.rideJudged;
                            flags += ns;
                            expected += r.expectedNoSaddle;
                            if (ns > 0) {
                                caught++;
                                firstMoveSum += r.firstNoSaddleMove;
                            }
                            if (r.firstNoSaddleJudged == 11) {
                                eleventh++;
                            }
                            for (Map.Entry<String, Integer> f : r.flags.entrySet()) {
                                if (!f.getKey().equals("nosaddle")) {
                                    others.merge(f.getKey(), f.getValue(), Integer::sum);
                                }
                            }
                            boolean ok = r.rideJudged > 0 && ns > 0 && ns == r.expectedNoSaddle
                                    && r.firstNoSaddleJudged == 11;
                            if (!ok) {
                                bad.add(String.format("%s seed %d: VEHICLE_MOVE %d, judged %d, nosaddle %d"
                                                + " (expected %d), first alert at judged %d %s", net.name, seed,
                                        r.rideMoves, r.rideJudged, ns, r.expectedNoSaddle, r.firstNoSaddleJudged,
                                        r.messages));
                            }
                        }
                    }
                    cheatRuns += runs;
                    cheatCaught += caught;
                    cheatEleventh += eleventh;
                    cheatMoves += moves;
                    cheatJudged += judged;
                    cheatFlags += flags;
                    report(bad.isEmpty(), cheatNames[cheat - 1] + ", " + name + " (" + VERSIONS[version] + ")",
                            String.format("caught %d/%d, at the 11th judged %d/%d, VEHICLE_MOVE %d, judged %d,"
                                            + " nosaddle %d (expected %d), first alert on average at packet %.1f%s",
                                    caught, runs, eleventh, runs, moves, judged, flags, expected,
                                    caught > 0 ? firstMoveSum / (double) caught : 0.0,
                                    others.isEmpty() ? "" : ", other flags " + others));
                    for (String b : bad) {
                        System.out.println("         " + b);
                    }
                }
            }
        }
    }

    // =====================================================================
    //  Part B: honest rides
    // =====================================================================

    private static void partB() {
        List<Function<Bench.Net, Case>> cases = new ArrayList<>();
        cases.add(net -> {
            Case c = new Case("flat: ride, then exit beside the stopped minecart").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 90, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ride.dismount(110, beside(cart, 110, -1), null, false);
            c.keys.forward(115, 140);
            c.yaws = i -> 180f;
            c.ticks = 140;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("flat: W held, exit with shift while moving").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 130, 0.4, false));
            c.ride.mount(20, cart, null);
            c.keys.forward(25, 70);
            c.shiftExit(100, beside(cart, 100, -1), null, net);
            c.keys.forward(110, 135);
            c.yaws = i -> 180f;
            c.ticks = 135;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("flat: exit beside the moving minecart").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 200, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ride.dismount(70, beside(cart, 70, -1), null, false);
            c.keys.forward(75, 100);
            c.yaws = i -> 180f;
            c.ticks = 100;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("still: exit with shift, then on foot along the minecart").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 0, 0, 0.0, false));
            c.ride.mount(20, cart, null);
            c.shiftExit(60, beside(cart, 60, -1), null, net);
            c.keys.forward(70, 95);
            c.yaws = i -> -90f;
            c.ticks = 95;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("uphill: exit with shift halfway up").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 30, 160, 0.3, true));
            c.ride.mount(20, cart, null);
            c.shiftExit(72, beside(cart, 72, 1), null, net);
            c.keys.forward(82, 100);
            c.ticks = 100;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("uphill: exit with shift at the top").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 30, 160, 0.3, true));
            c.ride.mount(20, cart, null);
            c.shiftExit(95, beside(cart, 95, 1), null, net);
            c.keys.forward(105, 125);
            c.ticks = 125;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("downhill: exit with shift halfway down").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 30, 160, 0.3, true));
            c.ride.mount(20, cart, null);
            c.shiftExit(122, beside(cart, 122, 1), null, net);
            c.keys.forward(132, 150);
            c.ticks = 150;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("uphill and downhill: exit at the bottom").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 30, 160, 0.3, true));
            c.ride.mount(20, cart, null);
            c.ride.dismount(165, beside(cart, 165, 1), null, false);
            c.keys.forward(170, 190);
            c.ticks = 190;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("minecart -> boat -> minecart, on foot").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 0, 0, 0.0, false));
            Bench.Ride.Vehicle boat = c.ride.boat(0.5, 64.0, FLAT_Z - 3.5, 0f);
            c.ride.mount(20, cart, null);
            c.shiftExit(60, beside(cart, 60, -1), null, net);
            c.keys.forward(70, 73);
            c.ride.mount(85, boat, null);
            c.shiftExit(125, new double[]{2.0, 64.0, FLAT_Z - 3.5}, null, net);
            c.ride.mount(150, cart, null);
            c.shiftExit(190, beside(cart, 190, -1), null, net);
            c.keys.forward(198, 220);
            c.yaws = i -> i < 150 ? 180f : -90f;
            c.ticks = 220;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("direct change minecart -> boat -> minecart").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 0, 0, 0.0, false));
            Bench.Ride.Vehicle boat = c.ride.boat(0.5, 64.0, FLAT_Z - 3.5, 0f);
            c.ride.mount(20, cart, null);
            c.ride.mount(60, boat, beside(cart, 60, -1));
            c.ride.mount(100, cart, new double[]{2.0, 64.0, FLAT_Z - 3.5});
            c.ride.dismount(140, beside(cart, 140, -1), null, false);
            c.keys.forward(145, 170);
            c.yaws = i -> -90f;
            c.ticks = 170;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("short /tp from the moving minecart (one teleport)").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 130, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ride.dismount(70, new double[]{-5.5, 64.0, -20.5}, null, false);
            c.keys.forward(80, 100);
            c.yaws = i -> 180f;
            c.ticks = 100;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("short /tp from the moving minecart (Paper: dismount + meta)").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 130, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ride.dismount(70, new double[]{-5.5, 64.0, -20.5}, beside(cart, 70, -1), false);
            c.keys.forward(80, 100);
            c.yaws = i -> 180f;
            c.ticks = 100;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("far /tp, 58 blocks (Paper: dismount + meta)").start(0.5, FLAT_Z - 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, FLAT_Z, 30, 130, 0.4, false));
            c.ride.mount(20, cart, null);
            c.ride.dismount(70, new double[]{-38.5, 64.0, -30.5}, beside(cart, 70, -1), false);
            c.keys.forward(80, 100);
            c.yaws = i -> 180f;
            c.ticks = 100;
            return c;
        });
        cases.add(net -> {
            Case c = new Case("/tp from the minecart going uphill to the flat").start(0.5, HILL_Z + 1);
            Bench.Ride.Vehicle cart = c.ride.cart(track(0.5, HILL_Z, 30, 160, 0.3, true));
            c.ride.mount(20, cart, null);
            c.ride.dismount(72, new double[]{-5.5, 64.0, 4.5}, null, false);
            c.keys.forward(80, 100);
            c.ticks = 100;
            return c;
        });
        for (Function<Bench.Net, Case> build : cases) {
            for (int version = 0; version < VERSIONS.length; version++) {
                String name = null;
                int runs = 0;
                int flagged = 0;
                long boatMoves = 0;
                String engine = "";
                Map<String, Integer> flags = new TreeMap<>();
                List<String> bad = new ArrayList<>();
                for (Bench.Net net : NETS) {
                    for (long seed : SEEDS) {
                        Case c = build.apply(net);
                        name = c.name;
                        Bench.Result r = go(c, net, seed, version);
                        if (net == Scenarios.PERFECT && seed == SEEDS[0]) {
                            // what the exact engine judged on foot and where the server has the player at the end:
                            // the honest rides must really get out and walk, not pass with nothing judged
                            List<String> lines = r.data.getExactEngine().getStats().lines();
                            StringBuilder s = new StringBuilder();
                            for (String l : lines) {
                                if (!l.startsWith("&8")) {
                                    s.append(s.length() == 0 ? "" : " | ").append(l.replaceAll("&[0-9a-fk-or]", ""));
                                }
                            }
                            engine = String.format("perfect network: %s | end at %.2f %.2f %.2f", s,
                                    r.data.getLastX(), r.data.getLastY(), r.data.getLastZ());
                        }
                        runs++;
                        boatMoves += r.rideMoves;
                        for (Map.Entry<String, Integer> f : r.flags.entrySet()) {
                            flags.merge(f.getKey(), f.getValue(), Integer::sum);
                            honestByCheck.merge(f.getKey(), f.getValue(), Integer::sum);
                        }
                        if (!r.flags.isEmpty() || r.rideJudged > 0) {
                            flagged++;
                            bad.add(String.format("%s seed %d: flags %s, VEHICLE_MOVE judged %d %s", net.name,
                                    seed, r.flags, r.rideJudged, r.messages));
                        }
                    }
                }
                honestRuns += runs;
                honestFlagged += flagged;
                honestBoatMoves += boatMoves;
                report(bad.isEmpty(), name + " (" + VERSIONS[version] + ")",
                        String.format("runs %d, with flags %d%s%s", runs, flagged,
                                flags.isEmpty() ? "" : " " + flags,
                                boatMoves > 0 ? ", boat VEHICLE_MOVE " + boatMoves : ""));
                System.out.println("         " + engine);
                for (String b : bad) {
                    System.out.println("         " + b);
                }
            }
        }
    }

    private static void report(boolean ok, String name, String detail) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-66s %s%n", ok ? "OK" : "ERROR", name, detail);
    }
}
