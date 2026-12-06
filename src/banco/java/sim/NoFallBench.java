package sim;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.mitigation.Mitigation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * NoFall with one fake "on the ground" packet now and then, inside bancoUnita.
 *
 * The cheats only change the onGround field of the packet (the client keeps falling with the real physics): a fake
 * packet every 1, 2 or 3 blocks of descent, a single one just before landing, a single one in the middle of a long
 * fall (also with Jump Boost II) and of a 4-block fall. Each must be flagged by nofall and get back a fall distance
 * above 3 blocks (Mitigation.fallDamage). The same fake packet on a 4-block fall with Jump Boost II hides no damage
 * (one safe block more per level): it must not be flagged.
 *
 * The new signal reads the exact engine, so it is required where the engine sees the fake packet: with tick end
 * (the input packet) on the perfect and the jitter networks. On the TERRIBLE network the fake packet can fall on a
 * tick the engine skips (outside the world snapshot during a fast fall), and without tick end (clients before
 * 1.21.2) the engine judges nothing: there only the series rule works, as before. Those runs are printed, not
 * required.
 *
 * The honest players stay at 0 nofall flags and no fall damage given back: straight falls, a ladder, full and half
 * block steps (also sprinting and jumping, landing on block edges), landing on slime, a bed, hay, water and
 * cobweb, a hit and a teleport during the fall. Every case with 3 networks (TERRIBLE: lag and bundled packets),
 * with and without tick end, and the honest ones again with a 1.21.1 client (no input packet).
 */
final class NoFallBench {

    private static final int TICKS = 240;
    private static final long SEED = 7L;
    private static final Bench.Net[] NETS = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.TERRIBLE};

    private NoFallBench() {
    }

    /** Where the client was after each tick of an honest run, and its longest fall. */
    private static final class Path {
        final double[] y = new double[TICKS + 1];
        final boolean[] ground = new boolean[TICKS + 1];
        /** the first tick in the air of the longest fall, its landing tick, its height */
        int start = -1;
        int landing = -1;
        double top;
        double drop;

        void find() {
            int i = 1;
            while (i <= TICKS) {
                if (ground[i]) {
                    i++;
                    continue;
                }
                int a = i;
                double high = y[a - 1];
                while (i <= TICKS && !ground[i]) {
                    high = Math.max(high, y[i]);
                    i++;
                }
                if (i <= TICKS && high - y[i] > drop) {
                    drop = high - y[i];
                    top = high;
                    start = a;
                    landing = i;
                }
            }
        }
    }

    private static final class Case {
        final String name;
        final boolean cheat;
        final Supplier<World> world;
        final double sx;
        final double sy;
        final IntFunction<Client.Input> in;
        final float yaw;
        final Function<Path, Bench.Cheat> spoof;
        final Function<Path, List<Bench.ServerPacket>> sent;
        /** Jump Boost as MovementContext counts it (0 none, else level): one more safe block per level */
        int jumpBoost;

        Case(String name, boolean cheat, Supplier<World> world, double sx, double sy, IntFunction<Client.Input> in,
             float yaw, Function<Path, Bench.Cheat> spoof, Function<Path, List<Bench.ServerPacket>> sent) {
            this.name = name;
            this.cheat = cheat;
            this.world = world;
            this.sx = sx;
            this.sy = sy;
            this.in = in;
            this.yaw = yaw;
            this.spoof = spoof;
            this.sent = sent;
        }

        Case jumpBoost(int level) {
            jumpBoost = level;
            return this;
        }

        BiConsumer<MovementContext, Integer> context() {
            return jumpBoost == 0 ? null : (ctx, t) -> ctx.jumpBoostAmplifier = jumpBoost;
        }
    }

    static void run(BiConsumer<String, Boolean> expect) {
        BiConsumer<dev.prisma.ac.data.PlayerData, String> hook = Mitigation.testHook;
        List<Bench.ServerPacket> packets = Bench.SERVER_PACKETS;
        boolean v1211 = Bench.V1211;
        try {
            for (Case c : cases()) {
                one(c, false, expect);
            }
            // 1.21.1: the exact engine does not judge these clients, so only the series rule reads them, as before
            Bench.V1211 = true;
            for (Case c : cases()) {
                one(c, true, expect);
            }
        } finally {
            Bench.V1211 = v1211;
            Bench.SERVER_PACKETS = packets;
            Mitigation.testHook = hook;
        }
    }

    private static void one(Case c, boolean v1211, BiConsumer<String, Boolean> expect) {
        int runs = 0;
        int caught = 0;
        int flags = 0;
        // with tick end (the engine judges): all, and the required ones (perfect and jitter networks)
        int keyRuns = 0;
        int keyCaught = 0;
        int needRuns = 0;
        int needCaught = 0;
        double minBack = Double.MAX_VALUE;
        double maxBack = 0.0;
        int given = 0;
        double fall = 0.0;
        Map<String, Integer> others = new TreeMap<>();
        List<String> missed = new ArrayList<>();
        String first = null;
        for (boolean te : v1211 ? new boolean[]{true} : new boolean[]{true, false}) {
            for (Bench.Net net : NETS) {
                Path path = record(c, net, te);
                fall = Math.max(fall, path.drop);
                List<Double> back = new ArrayList<>();
                Mitigation.testHook = (d, a) -> {
                    if (a.startsWith("caduta ")) {
                        back.add(Double.parseDouble(a.substring(7)));
                    }
                };
                Bench.SERVER_PACKETS = c.sent == null ? new ArrayList<>() : c.sent.apply(path);
                Bench.Result r;
                try {
                    r = Bench.run(c.world.get(), c.sx, c.sy, 0.5, TICKS, c.in, i -> c.yaw,
                            c.spoof == null ? null : c.spoof.apply(path), net, te, SEED,
                            cl -> cl.vanilla = true, c.context());
                } finally {
                    Bench.SERVER_PACKETS = new ArrayList<>();
                    Mitigation.testHook = null;
                }
                runs++;
                int n = r.flags.getOrDefault("nofall", 0);
                flags += n;
                double most = back.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
                boolean hit = n > 0 && most > 3.0;
                if (hit) {
                    caught++;
                } else if (c.cheat && te && !v1211) {
                    missed.add(net == Scenarios.PERFECT ? "perfect" : net == Scenarios.JITTER ? "jitter" : "terrible");
                }
                if (te && !v1211) {
                    keyRuns++;
                    keyCaught += hit ? 1 : 0;
                    if (net != Scenarios.TERRIBLE) {
                        needRuns++;
                        needCaught += hit ? 1 : 0;
                    }
                }
                if (!back.isEmpty()) {
                    given++;
                    minBack = Math.min(minBack, most);
                    maxBack = Math.max(maxBack, most);
                }
                r.flags.forEach((k, v) -> {
                    if (!k.equals("nofall")) {
                        others.merge(k, v, Integer::sum);
                    }
                });
                if (first == null) {
                    for (String m : r.messages) {
                        if (m.startsWith("nofall")) {
                            first = m;
                            break;
                        }
                    }
                }
            }
        }
        String name = "nofall 138" + (v1211 ? " (1.21.1)" : "") + ": " + (c.cheat ? "CHEAT " : c.spoof != null ? "harmless " : "honest ") + c.name
                + " (" + runs + " runs, fall " + r1(fall) + ") -> " + flags + " flags"
                + (c.cheat ? ", caught " + caught + "/" + runs : "")
                + (c.cheat && !v1211 ? " (with tick end " + keyCaught + "/" + keyRuns + ", without "
                + (caught - keyCaught) + "/" + (runs - keyRuns) + ")" : "")
                + (given == 0 ? "" : ", fall given back " + r1(minBack) + "-" + r1(maxBack) + " in " + given)
                + (missed.isEmpty() ? "" : ", missed with tick end " + missed)
                + (others.isEmpty() ? "" : ", others " + others) + (first == null ? "" : " | " + first);
        if (c.cheat && v1211) {
            // not judged by the exact engine: only the old series rule; reported, not required
            System.out.println("INFO   " + name);
            return;
        }
        expect.accept(name, c.cheat ? needRuns > 0 && needCaught == needRuns : flags == 0 && given == 0);
    }

    /** The same run without cheat and without server packets: the client moves the same (only the packet lies). */
    private static Path record(Case c, Bench.Net net, boolean te) {
        Path path = new Path();
        Bench.SERVER_PACKETS = new ArrayList<>();
        BiConsumer<dev.prisma.ac.data.PlayerData, String> hook = Mitigation.testHook;
        Mitigation.testHook = (d, a) -> {
        };
        try {
            Bench.run(c.world.get(), c.sx, c.sy, 0.5, TICKS, c.in, i -> c.yaw, new Bench.Cheat() {
                public void apply(Client cl, Client.Input in, int tick) {
                }

                public boolean spoofGround(Client cl, int tick) {
                    if (tick >= 0 && tick <= TICKS) {
                        path.y[tick] = cl.y;
                        path.ground[tick] = cl.onGround;
                    }
                    return cl.onGround;
                }
            }, net, te, SEED, cl -> cl.vanilla = true, c.context());
        } finally {
            Mitigation.testHook = hook;
        }
        path.find();
        return path;
    }

    // ---------------- the cheats (only the onGround field of the packet) ----------------

    /** A fake "on the ground" every {@code blocks} of descent. */
    private static Function<Path, Bench.Cheat> every(double blocks) {
        return path -> new Bench.Cheat() {
            double ref = Double.NaN;

            public void apply(Client c, Client.Input in, int tick) {
            }

            public boolean spoofGround(Client c, int tick) {
                if (c.onGround || Double.isNaN(ref)) {
                    ref = c.y;
                    return c.onGround;
                }
                ref = Math.max(ref, c.y);
                if (ref - c.y >= blocks) {
                    ref = c.y;
                    return true;
                }
                return false;
            }
        };
    }

    /** One fake "on the ground" on the last tick in the air of the longest fall. */
    private static Function<Path, Bench.Cheat> beforeLanding() {
        return path -> at(path.landing - 1);
    }

    /** One fake "on the ground" halfway down the longest fall. */
    private static Function<Path, Bench.Cheat> halfway() {
        return path -> {
            int tick = path.start;
            while (tick < path.landing && path.top - path.y[tick] < path.drop / 2.0) {
                tick++;
            }
            return at(tick);
        };
    }

    private static Bench.Cheat at(int fake) {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int tick) {
            }

            public boolean spoofGround(Client c, int tick) {
                return tick == fake || c.onGround;
            }
        };
    }

    // ---------------- the worlds ----------------

    /**
     * A platform {@code h} blocks above the ground, x -12..2 (the player starts at x -10.5 and walks off the +x
     * edge). The landing zone x 3..12 is {@code landing}; the rest of the ground is stone.
     */
    private static Supplier<World> platform(int h, String landing) {
        return () -> new World().floor(-40, 2, -10, 10, 63, "STONE")
                .floor(3, 12, -10, 10, 63, landing)
                .floor(13, 80, -10, 10, 63, "STONE")
                .floor(-12, 2, -3, 3, 63 + h, "STONE");
    }

    private static Supplier<World> beds(int h) {
        return () -> {
            World w = platform(h, "STONE").get();
            for (int x = 3; x <= 12; x++) {
                for (int z = -3; z <= 3; z++) {
                    w.bed(x, 64, z);
                }
            }
            return w;
        };
    }

    private static Supplier<World> water(int h) {
        return () -> platform(h, "STONE").get().water(3, 12, 64, 66, -10, 10);
    }

    private static Supplier<World> cobweb(int h) {
        return () -> platform(h, "STONE").get().web(3, 12, 64, 65, -10, 10);
    }

    /** A wall with a ladder on its east face, {@code h} blocks tall: the player slides down it. */
    private static Supplier<World> ladder(int h) {
        return () -> {
            World w = new World().floor(-40, 80, -10, 10, 63, "STONE");
            for (int y = 64; y < 64 + h; y++) {
                w.block(0, y, 0, "STONE");
                w.ladder(1, y, 0, 'E');
            }
            return w;
        };
    }

    /** Eight steps down along +x, one block each, three blocks long. */
    private static Supplier<World> steps() {
        return () -> {
            World w = new World().floor(-40, 80, -10, 10, 63, "STONE");
            for (int k = 0; k < 8; k++) {
                w.floor(-6 + 3 * k, -4 + 3 * k, -3, 3, 71 - k, "STONE");
            }
            return w;
        };
    }

    /** Sixteen steps down along +x, half a block each (full blocks and slabs), two blocks long. */
    private static Supplier<World> halfSteps() {
        return () -> {
            World w = new World().floor(-40, 80, -10, 10, 63, "STONE");
            for (int k = 0; k < 16; k++) {
                int x0 = -6 + 2 * k;
                double top = 72.0 - 0.5 * k;
                if (k % 2 == 0) {
                    w.floor(x0, x0 + 1, -3, 3, (int) top - 1, "STONE");
                } else {
                    for (int x = x0; x <= x0 + 1; x++) {
                        for (int z = -3; z <= 3; z++) {
                            w.slab(x, (int) Math.floor(top), z);
                        }
                    }
                }
            }
            return w;
        };
    }

    private static List<Case> cases() {
        IntFunction<Client.Input> walk = i -> Client.Input.of(1, 0, false, false);
        IntFunction<Client.Input> sprintJump = i -> Client.Input.of(1, 0, true, true);
        IntFunction<Client.Input> still = i -> Client.Input.of(0, 0, false, false);
        List<Case> list = new ArrayList<>();
        // the cheats
        list.add(new Case("a fake \"on ground\" every block", true, platform(24, "STONE"), -10.5, 88, walk, -90f, every(1.0), null));
        list.add(new Case("a fake \"on ground\" every 2 blocks", true, platform(24, "STONE"), -10.5, 88, walk, -90f, every(2.0), null));
        list.add(new Case("a fake \"on ground\" every 3 blocks", true, platform(24, "STONE"), -10.5, 88, walk, -90f, every(3.0), null));
        list.add(new Case("a fake \"on ground\" every 2 blocks, short fall", true, platform(8, "STONE"), -10.5, 72, walk, -90f, every(2.0), null));
        list.add(new Case("a single fake \"on ground\" just before landing", true, platform(12, "STONE"), -10.5, 76, walk, -90f, beforeLanding(), null));
        list.add(new Case("a single fake \"on ground\" just before landing, long fall", true, platform(24, "STONE"), -10.5, 88, walk, -90f, beforeLanding(), null));
        list.add(new Case("a single fake \"on ground\" halfway through a long fall", true, platform(30, "STONE"), -10.5, 94, walk, -90f, halfway(), null));
        list.add(new Case("a single fake \"on ground\" halfway through a long fall, with Jump Boost II", true, platform(30, "STONE"), -10.5, 94, walk, -90f, halfway(), null)
                .jumpBoost(2));
        list.add(new Case("a single fake \"on ground\" halfway through a 4-block fall", true, platform(4, "STONE"), -10.5, 68, walk, -90f, halfway(), null));
        // the same fake packet, but with Jump Boost II a 4-block fall does not hurt: nothing hidden, nothing to flag
        list.add(new Case("a single fake \"on ground\" halfway through a 4-block fall, with Jump Boost II (no damage)", false, platform(4, "STONE"), -10.5, 68, walk, -90f, halfway(), null)
                .jumpBoost(2));
        // the honest players
        list.add(new Case("fall from 3 blocks", false, platform(3, "STONE"), -10.5, 67, walk, -90f, null, null));
        list.add(new Case("fall from 12 blocks", false, platform(12, "STONE"), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("fall from 24 blocks", false, platform(24, "STONE"), -10.5, 88, walk, -90f, null, null));
        list.add(new Case("slides down a 12-block ladder", false, ladder(12), 1.5, 75, still, 90f, null, null));
        list.add(new Case("one-block steps, walking", false, steps(), -5.5, 72, walk, -90f, null, null));
        list.add(new Case("one-block steps, sprint and jumps (block edges)", false, steps(), -5.5, 72, sprintJump, -90f, null, null));
        list.add(new Case("half-block steps, sprint and jumps", false, halfSteps(), -5.5, 72, sprintJump, -90f, null, null));
        list.add(new Case("landing on slime from 12 blocks", false, platform(12, "SLIME_BLOCK"), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("landing on a bed from 12 blocks", false, beds(12), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("landing on hay from 12 blocks", false, platform(12, "HAY_BLOCK"), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("landing in water from 12 blocks", false, water(12), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("landing in a cobweb from 12 blocks", false, cobweb(12), -10.5, 76, walk, -90f, null, null));
        list.add(new Case("hit with an upward push halfway through a 24-block fall", false, platform(24, "STONE"), -10.5, 88, walk, -90f, null,
                path -> List.of(Bench.ServerPacket.velocity(path.start + 6, 0.3, 0.4, 0.0, false))));
        list.add(new Case("teleport in the air halfway through a 24-block fall", false, platform(24, "STONE"), -10.5, 88, walk, -90f, null,
                path -> List.of(Bench.ServerPacket.respawn(path.start + 8, 30.5, 80.0, 0.5))));
        return list;
    }

    /** One decimal, for the console. */
    private static double r1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
