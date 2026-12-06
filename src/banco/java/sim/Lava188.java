package sim;

import dev.prisma.ac.physics.ExactEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * a player in the flowing lava of the Nether, no fire resistance, the server's damage velocity (a SET, as
 * markHurt sends it) every 10 ticks. Client kinds: 1.21.11, 26.3 (protocol 777), "26.3-come-1.21.11" (a 26.3
 * client with ViaFabricPlus on 1.21.11: the 26.x physics, protocol 774), 1.21.1 (run with -Dbench.v1211
 * -Dprisma.physics121). The 774 client on the 26.1 fluid rules is switched by the engine after
 * {@code ExactEngine.VFP26_CONFIRMS} exact ticks ({@link ExactEngine#isVfp26()}).
 *
 * <p>{@code bancoFisica --args="lava188 [seeds] [ticks] [scene|tutte] [kind|tutti] [ping0]"}: the report for every scene, kind and ping 0/100/300
 * (flags, switch tick, offsets after it, path); the cases of {@link #cases} run in the normal bench too.
 */
final class Lava188 {

    static final String VFP = "26.3-come-1.21.11";

    private Lava188() {
    }

    /** A diamond of Nether lava on {@link PhysicsBench#flat}: the source at 0,0, one level less per block. */
    static World nether() {
        World w = PhysicsBench.flat();
        w.fastLava = true;
        int reach = 7;
        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                int d = Math.abs(x) + Math.abs(z);
                if (d > reach) {
                    continue;
                }
                w.lava(x, x, 64, 64, z, z);
                if (d > 0) {
                    w.level(x, x, 64, 64, z, z, d);
                }
            }
        }
        return w;
    }

    /** The scenes: still, jumping, walking in circles, walking in and out over the bank of the lava. */
    static final String[] SCENES = {"fermo", "salto", "giro", "riva"};

    /**
     * One run: {@code kind} is "1.21.11", "26.3" or {@link #VFP} ("1.21.1" with -Dbench.v1211); the cheat (if any)
     * acts from {@code cheatFrom}.
     */
    static Bench.Result run(String scene, String kind, Bench.Net net, long seed, int ticks, Bench.Cheat cheat,
                            int cheatFrom) {
        List<Bench.ServerPacket> hits = new ArrayList<>();
        for (int t = 20; t < ticks; t += 10) {
            hits.add(Bench.ServerPacket.velocity(t, 0.014, -0.02, 0.0, false));
        }
        IntFunction<Client.Input> in;
        IntFunction<Float> yaw;
        double sx = 2.5;
        switch (scene) {
            case "fermo":
                in = i -> Client.Input.of(0, 0, false, false);
                yaw = i -> -90f;
                break;
            case "salto":
                in = i -> Client.Input.of(0, 0, i % 20 < 8, false);
                yaw = i -> -90f;
                break;
            case "giro":
                in = i -> Client.Input.of(i % 30 < 18 ? 1 : 0, 0, i % 25 < 5, false);
                yaw = i -> (float) (-90.0 + i * 3.0);
                break;
            case "riva":
                // from the stone at x -10 across the lava to the stone at +10 and back (yaw +x, then -x)
                sx = -10.5;
                in = i -> Client.Input.of(1, 0, i % 40 < 6, false);
                yaw = i -> (i / 150) % 2 == 0 ? -90f : 90f;
                break;
            default:
                throw new IllegalArgumentException(scene);
        }
        Bench.Cheat late = cheat == null ? null : new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                if (i >= cheatFrom) {
                    cheat.apply(c, input, i);
                }
            }
        };
        boolean v26 = Bench.V26;
        Bench.V26 = kind.equals("26.3");
        Bench.SERVER_PACKETS = hits;
        try {
            return Bench.run(nether(), sx, 64, 0.5, ticks, in, yaw, late, net, true, seed, c -> {
                c.vanilla = true;
                if (kind.equals(VFP)) {
                    c.v262 = true; // the 26.x physics, protocol 774
                }
            }, null);
        } finally {
            Bench.SERVER_PACKETS = new ArrayList<>();
            Bench.V26 = v26;
        }
    }

    /** The player's box touches lava (its block, or the one at its feet): the gate of the cheats below. */
    private static boolean inLava(Client c) {
        int bx = (int) Math.floor(c.x);
        int bz = (int) Math.floor(c.z);
        return c.world.isLava(bx, (int) Math.floor(c.y), bz) || c.world.isLava(bx, (int) Math.floor(c.y + 0.5), bz);
    }

    /** NoSlow in lava: the lava keeps 0.8 of the horizontal speed instead of 0.5. */
    static Bench.Cheat noSlow() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (inLava(c)) {
                    c.vx *= 1.6;
                    c.vz *= 1.6;
                }
            }
        };
    }

    /** Speed in lava: the horizontal speed doubled, up to 0.2 a tick. */
    static Bench.Cheat speed() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (inLava(c)) {
                    c.vx *= 2.0;
                    c.vz *= 2.0;
                    double h = Math.hypot(c.vx, c.vz);
                    if (h > 0.2) {
                        c.vx *= 0.2 / h;
                        c.vz *= 0.2 / h;
                    }
                }
            }
        };
    }

    /** Jesus in lava: never sinks (a falling speed set to 0). */
    static Bench.Cheat jesus() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (inLava(c) && c.vy < 0.0) {
                    c.vy = 0.0;
                }
            }
        };
    }

    /**
     * The cases of the normal bench (named "LAVA VFP"): the honest {@link #VFP} client in the 4 scenes, 600 ticks;
     * the cheats on a 1.21.11 client (no switch), and on the {@link #VFP} client from tick 200, after the switch it
     * earned by moving legit.
     */
    static void cases(List<PhysicsBench.Case> list) {
        for (String scene : SCENES) {
            list.add(new PhysicsBench.Case("LAVA VFP onesto (" + VFP + "): " + scene, false,
                    (net, seed) -> run(scene, VFP, net, seed, 600, null, 0)));
        }
        String[][] cheats = {{"NoSlow (attrito 0.8)", "giro"}, {"Speed (x2)", "giro"}, {"Jesus (non affonda)", "salto"}};
        for (String[] ch : cheats) {
            list.add(new PhysicsBench.Case("LAVA VFP " + ch[0] + ", client 1.21.11", true,
                    (net, seed) -> run(ch[1], "1.21.11", net, seed, 600, cheat(ch[0]), 0)));
            list.add(new PhysicsBench.Case("LAVA VFP " + ch[0] + ", " + VFP + " dopo il passaggio", true,
                    (net, seed) -> run(ch[1], VFP, net, seed, 600, cheat(ch[0]), 200)));
            list.add(new PhysicsBench.Case("LAVA VFP " + ch[0] + ", client 1.21.11, passaggio forzato", true,
                    (net, seed) -> runForced(ch[1], net, seed, cheat(ch[0]))));
        }
    }

    /**
     * A 1.21.11 client cheating from the first tick on an engine already switched to the 26.1 fluid rules (the
     * switch set by hand: the worst case, a cheat that earned the switch and then moves on the 1.21.11 rules).
     */
    static Bench.Result runForced(String scene, Bench.Net net, long seed, Bench.Cheat cheat) {
        Bench.DATA_SETUP = data -> {
            try {
                java.lang.reflect.Field f = ExactEngine.class.getDeclaredField("vfp26");
                f.setAccessible(true);
                f.setBoolean(data.getExactEngine(), true);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        };
        try {
            return run(scene, "1.21.11", net, seed, 600, cheat, 0);
        } finally {
            Bench.DATA_SETUP = null;
        }
    }

    private static Bench.Cheat cheat(String name) {
        return name.startsWith("NoSlow") ? noSlow() : name.startsWith("Speed") ? speed() : jesus();
    }

    /** The report: per scene, kind and ping, flags, the switch tick and the offsets after it, the path. */
    public static void main(String[] args) {
        int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 1;
        int ticks = args.length > 2 ? Integer.parseInt(args[2]) : 600;
        String[] kinds = Bench.V1211 ? new String[]{"1.21.1"} : new String[]{"1.21.11", "26.3", VFP};
        Bench.Net[] nets = {new Bench.Net("ping 0", 0, 0, 0, 0), new Bench.Net("ping 100", 50, 0, 0, 0),
                new Bench.Net("ping 300", 150, 0, 0, 0)};
        double[] path = new double[1];
        double[] lavaPath = new double[2]; // the path in the ticks that end in lava, and those ticks
        World lavaWorld = nether();
        long[] count = new long[1];
        double[] after = new double[4]; // after the switch: max offset, ticks beyond 1e-6, 1e-4, 1e-3
        long[] switchAt = new long[1];
        java.util.Map<String, Double> paths = new java.util.LinkedHashMap<>();
        java.util.Map<String, Double> lavaSpeeds = new java.util.LinkedHashMap<>();
        String onlyScene = args.length > 3 ? args[3] : null;
        String onlyKind = args.length > 4 ? args[4] : null;
        if (args.length > 5) {
            nets = new Bench.Net[]{nets[0]};
        }
        for (String scene : SCENES) {
            if (onlyScene != null && !onlyScene.equals("tutte") && !onlyScene.equals(scene)) {
                continue;
            }
            for (String kind : kinds) {
                if (onlyKind != null && !onlyKind.equals("tutti") && !onlyKind.equals(kind)) {
                    continue;
                }
                for (Bench.Net net : nets) {
                    int flags = 0;
                    int switched = 0;
                    long switchMax = 0;
                    double maxAfter = 0.0;
                    long[] inexactAfter = new long[3];
                    double pathSum = 0.0;
                    double lavaSum = 0.0;
                    double lavaTicks = 0.0;
                    for (long seed = 1; seed <= seeds; seed++) {
                        path[0] = 0.0;
                        count[0] = 0;
                        lavaPath[0] = 0.0;
                        lavaPath[1] = 0.0;
                        after[0] = 0.0;
                        after[1] = 0;
                        after[2] = 0;
                        after[3] = 0;
                        switchAt[0] = -1;
                        ExactEngine.TRACE = (res, u) -> {
                            count[0] += Math.max(1, u.getTicks());
                            path[0] += u.getDeltaXZ();
                            int bx = (int) Math.floor(u.getX());
                            int bz = (int) Math.floor(u.getZ());
                            if (lavaWorld.isLava(bx, (int) Math.floor(u.getY()), bz)
                                    || lavaWorld.isLava(bx, (int) Math.floor(u.getY() + 0.5), bz)) {
                                lavaPath[0] += u.getDeltaXZ();
                                lavaPath[1] += Math.max(1, u.getTicks());
                            }
                            if (switchAt[0] >= 0 && count[0] > switchAt[0] && res.judged) {
                                after[0] = Math.max(after[0], res.offset);
                                after[1] += res.offset > 1.0e-6 ? 1 : 0;
                                after[2] += res.offset > 1.0e-4 ? 1 : 0;
                                after[3] += res.offset > 1.0e-3 ? 1 : 0;
                            }
                        };
                        // the switch tick is known only at the end: run twice, the second time with it
                        Bench.Result r = run(scene, kind, net, seed, ticks, null, 0);
                        long at = r.data.getExactEngine().getVfp26Tick();
                        if (at >= 0) {
                            switchAt[0] = at;
                            path[0] = 0.0;
                            count[0] = 0;
                            lavaPath[0] = 0.0;
                            lavaPath[1] = 0.0;
                            r = run(scene, kind, net, seed, ticks, null, 0);
                        }
                        ExactEngine.TRACE = null;
                        flags += r.flags.getOrDefault("physics", 0);
                        if (r.data.getExactEngine().isVfp26()) {
                            switched++;
                            switchMax = Math.max(switchMax, r.data.getExactEngine().getVfp26Tick());
                        }
                        maxAfter = Math.max(maxAfter, after[0]);
                        for (int k = 0; k < 3; k++) {
                            inexactAfter[k] += (long) after[k + 1];
                        }
                        pathSum += path[0];
                        lavaSum += lavaPath[0];
                        lavaTicks += lavaPath[1];
                    }
                    paths.put(scene + "|" + kind + "|" + net.name, pathSum / seeds);
                    lavaSpeeds.put(scene + "|" + kind + "|" + net.name, lavaTicks > 0 ? lavaSum / lavaTicks : 0.0);
                    Bench.Result last = run(scene, kind, net, 1, ticks, null, 0);
                    String stats = String.join(" | ", last.data.getExactEngine().getStats().lines())
                            .replaceAll("&[0-9a-fk-or]", "");
                    System.out.printf("== %-6s | %-17s | %-8s | flags %d | switches %d/%d%s | max offset after %.2e"
                                    + " (ticks over 1e-6/1e-4/1e-3: %d/%d/%d) | path %.3f%n      engine: %s%n", scene, kind, net.name,
                            flags, switched, seeds, switched > 0 ? " (at tick " + switchMax + " at the latest)" : "",
                            maxAfter, inexactAfter[0], inexactAfter[1], inexactAfter[2], pathSum / seeds, stats);
                }
            }
        }
        if (!Bench.V1211 && onlyScene == null && onlyKind == null) {
            // what a cheat gains by imitating the 26.1 rules on a 1.21.11 client: the horizontal speed of the VFP
            // kind in the ticks that end in lava, against the 1.21.11 one (the bank of riva walks on stone too)
            for (String scene : SCENES) {
                double vfp = lavaSpeeds.get(scene + "|" + VFP + "|ping 0");
                double nat = lavaSpeeds.get(scene + "|1.21.11|ping 0");
                System.out.printf("gain %-6s: in lava %s %.5f per tick against 1.21.11 %.5f (%+.5f per tick)%n",
                        scene, VFP, vfp, nat, vfp - nat);
            }
        }
    }
}
