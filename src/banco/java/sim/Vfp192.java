package sim;

import dev.prisma.ac.physics.ExactEngine;

import java.util.function.IntFunction;

/**
 * the 26.2/26.3 movement branches that are not about fluids, for a 26.3 client with ViaFabricPlus set to
 * 1.21.11 (protocol 774). The one left after the ViaFabricPlus rollbacks: the head hitting a ceiling over slime or a
 * bed stops a rising velocity, where 1.21.11 keeps it (the engine switch {@code Env.vfp26}). Client
 * kinds:
 * <ul>
 *   <li>"1.21.11" and "26.3" (protocol 777): the native clients;</li>
 *   <li>{@link #RAW}: the 26.x physics at 774 without any rollback (the ViaFabricPlus kind, an upper bound);</li>
 *   <li>{@link #VFP}: the 26.x physics at 774 with the rollbacks of ViaFabricPlus 5.1.3 ({@link Client#vfp1211}).</li>
 * </ul>
 *
 * <p>{@code bancoFisica --args="vfp192 [seeds] [ticks] [scene|tutte] [kind|tutti]"}: per scene, kind and ping
 * 0/100/300 the physics flags (before and after the switch), the other checks' flags, the runs switched and the
 * latest switch tick, the max offset of the judged ticks and how many are over 1e-6 / 1e-4 / 1e-3 / 0.03.
 */
final class Vfp192 {

    static final String RAW = "26.x-a-774";
    static final String VFP = "26.3-come-1.21.11";

    static int DUMP;

    private Vfp192() {
    }

    static final String[] SCENES = {"slime-caduta", "slime-salti", "slime-cammina", "slime-fermo", "slime-shift",
            "slime-muro", "letto-caduta", "letto-salti", "slime-soffitto", "letto-soffitto", "slime-soffitto-alto",
            "parziali", "acqua-muro"};

    private static final class Scene {
        World world;
        double sx = 0.5;
        double sy = 64;
        double sz = 0.5;
        IntFunction<Client.Input> in;
        IntFunction<Float> yaw = i -> (float) (i * 3.0);
    }

    private static Client.Input keys(float forward, boolean jump, boolean sneak) {
        Client.Input in = Client.Input.of(forward, 0, jump, false);
        in.sneak = sneak;
        return in;
    }

    static Scene scene(String name) {
        Scene s = new Scene();
        switch (name) {
            case "slime-caduta": // a fall of 7 blocks on slime, then the bounces die out
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.sy = 71;
                s.in = i -> keys(0, false, false);
                break;
            case "slime-salti": // walking in circles and jumping on slime
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.in = i -> keys(1, i % 40 < 20, false);
                break;
            case "slime-cammina": // walking in circles on slime, no jump
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.in = i -> keys(1, false, false);
                break;
            case "slime-fermo": // standing on slime (the resting phase)
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.in = i -> keys(0, false, false);
                break;
            case "slime-shift": // jumping and walking on slime holding shift (no bounce)
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.in = i -> keys(i % 60 < 40 ? 1 : 0, i % 30 < 10, true);
                break;
            case "slime-muro": // into a stone wall on slime, jumping (the horizontal hit of restitute)
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                for (int y = 64; y <= 67; y++) {
                    s.world.floor(4, 4, -40, 40, y, "STONE");
                }
                s.in = i -> keys(1, i % 30 < 12, false);
                s.yaw = i -> (float) (-90.0 + 40.0 * Math.sin(i * 0.05));
                break;
            case "letto-caduta": // a fall of 7 blocks on beds
                s.world = PhysicsBench.flat();
                for (int x = -6; x <= 6; x++) {
                    for (int z = -6; z <= 6; z++) {
                        s.world.bed(x, 64, z);
                    }
                }
                s.sy = 71;
                s.in = i -> keys(0, false, false);
                break;
            case "letto-salti": // jumping on beds, in small circles
                s.world = PhysicsBench.flat();
                for (int x = -6; x <= 6; x++) {
                    for (int z = -6; z <= 6; z++) {
                        s.world.bed(x, 64, z);
                    }
                }
                s.sy = 64.5625;
                s.in = i -> keys(i % 50 < 15 ? 1 : 0, i % 25 < 10, false);
                s.yaw = i -> (float) (i * 6.0);
                break;
            case "slime-soffitto": // slime under top trapdoors: 0.0125 of head room, the head hits right over the slime
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                for (int x = -10; x <= 10; x++) {
                    for (int z = -10; z <= 10; z++) {
                        s.world.trapdoor(x, 65, z, true);
                    }
                }
                s.in = i -> keys(i % 50 < 20 ? 1 : 0, i % 20 < 8, false);
                s.yaw = i -> (float) (i * 4.0);
                break;
            case "letto-soffitto": // beds under top slabs: 0.1375 of head room, the head hits right over the bed
                s.world = PhysicsBench.flat();
                for (int x = -6; x <= 6; x++) {
                    for (int z = -6; z <= 6; z++) {
                        s.world.bed(x, 64, z);
                        s.world.add(new World.Box(x, 66.5, z, x + 1, 67, z + 1, "SLAB"));
                    }
                }
                s.sy = 64.5625;
                s.in = i -> keys(i % 50 < 15 ? 1 : 0, i % 20 < 8, false);
                s.yaw = i -> (float) (i * 6.0);
                break;
            case "slime-soffitto-alto": // slime under stone two blocks up: the head hits 1.2 over the slime (control)
                s.world = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
                s.world.floor(-10, 10, -10, 10, 66, "STONE");
                s.in = i -> keys(i % 50 < 20 ? 1 : 0, i % 20 < 8, false);
                s.yaw = i -> (float) (i * 4.0);
                break;
            case "parziali": // slabs, carpets, bottom trapdoors and a slab ceiling, walking and jumping across
                s.world = PhysicsBench.flat();
                for (int z = -6; z <= 6; z++) {
                    for (int x = 2; x <= 4; x++) {
                        s.world.slab(x, 64, z);
                    }
                    for (int x = 5; x <= 6; x++) {
                        s.world.carpet(x, 64, z);
                    }
                    for (int x = 7; x <= 8; x++) {
                        s.world.trapdoor(x, 64, z, false);
                    }
                    for (int x = 9; x <= 12; x++) {
                        s.world.add(new World.Box(x, 66.5, z, x + 1, 67, z + 1, "SLAB"));
                    }
                }
                s.sx = -1.5;
                s.in = i -> keys(1, i % 16 < 5, false);
                s.yaw = i -> (i / 120) % 2 == 0 ? -90f : 90f;
                break;
            case "acqua-muro": // swimming in water into a one-block bank and jumping out (isFree), then back in
                s.world = new World().floor(-40, 40, -40, 40, 62, "STONE");
                s.world.water(-10, 4, 63, 63, -10, 10);
                s.world.floor(5, 40, -10, 10, 63, "STONE");
                s.world.floor(-40, -11, -10, 10, 63, "STONE");
                s.sy = 63.2;
                s.in = i -> keys(1, true, false);
                s.yaw = i -> (i / 100) % 2 == 0 ? -90f : 90f;
                break;
            default:
                throw new IllegalArgumentException(name);
        }
        return s;
    }

    static Bench.Result run(String name, String kind, Bench.Net net, long seed, int ticks) {
        return run(name, kind, net, seed, ticks, null, 0);
    }

    /** {@code cheat} acts from tick {@code cheatFrom} on (null: honest). */
    static Bench.Result run(String name, String kind, Bench.Net net, long seed, int ticks, Bench.Cheat cheat,
                            int cheatFrom) {
        Scene s = scene(name);
        Bench.Cheat late = cheat == null ? null : new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                if (i >= cheatFrom) {
                    cheat.apply(c, input, i);
                }
            }
        };
        boolean v26 = Bench.V26;
        Bench.V26 = kind.equals("26.3");
        try {
            return Bench.run(s.world, s.sx, s.sy, s.sz, ticks, s.in, s.yaw, late, net, true, seed, c -> {
                c.vanilla = true;
                if (kind.equals(RAW) || kind.equals(VFP)) {
                    c.v262 = true; // the 26.x physics, protocol 774
                    c.vfp1211 = kind.equals(VFP);
                }
            }, null);
        } finally {
            Bench.V26 = v26;
        }
    }

    /**
     * The cases of the normal bench (named "SOFFITTO VFP"): the honest {@link #VFP} client jumping under the low
     * ceilings over beds and slime, 400 ticks, and the native 1.21.11 client in the same scenes (it must never be
     * switched); the cheats in the bed scene on a 1.21.11 client (no switch), on the {@link #VFP} client from tick
     * 200, after the switch it earned by moving legit, and on a 1.21.11 client with the switch set by hand. None with
     * -Dbench.v1211: every run becomes a 1.21.1 client there (protocol 767, never switched), and in the bed scene the
     * 1.21.1 engine and the bench's 1.21.1 client part ways on the bounce after a head hit (a 1.21.1 gap, not one of
     * this switch).
     */
    static void cases(java.util.List<PhysicsBench.Case> list) {
        if (Bench.V1211) {
            return;
        }
        for (String scene : new String[]{"letto-soffitto", "slime-soffitto"}) {
            list.add(new PhysicsBench.Case("SOFFITTO VFP onesto (" + VFP + "): " + scene, false,
                    (net, seed) -> run(scene, VFP, net, seed, 400)));
            list.add(new PhysicsBench.Case("SOFFITTO nativo onesto (1.21.11): " + scene, false,
                    (net, seed) -> run(scene, "1.21.11", net, seed, 400)));
        }
        for (String ch : new String[]{"Fly (non scende)", "Speed (x2)"}) {
            list.add(new PhysicsBench.Case("SOFFITTO VFP " + ch + ", client 1.21.11", true,
                    (net, seed) -> run("letto-soffitto", "1.21.11", net, seed, 400, cheat(ch), 0)));
            list.add(new PhysicsBench.Case("SOFFITTO VFP " + ch + ", " + VFP + " dopo il passaggio", true,
                    (net, seed) -> run("letto-soffitto", VFP, net, seed, 400, cheat(ch), 200)));
            list.add(new PhysicsBench.Case("SOFFITTO VFP " + ch + ", client 1.21.11, passaggio forzato", true,
                    (net, seed) -> runForced(net, seed, cheat(ch))));
        }
    }

    /** A 1.21.11 client cheating from the first tick on an engine already switched by hand (the worst case). */
    static Bench.Result runForced(Bench.Net net, long seed, Bench.Cheat cheat) {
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
            return run("letto-soffitto", "1.21.11", net, seed, 400, cheat, 0);
        } finally {
            Bench.DATA_SETUP = null;
        }
    }

    private static Bench.Cheat cheat(String name) {
        return name.startsWith("Fly") ? fly() : speed();
    }

    /** Fly: in the air the player never comes down (a falling speed set to 0): it hovers under the ceiling. */
    static Bench.Cheat fly() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (!c.onGround && c.vy < 0.0) {
                    c.vy = 0.0;
                }
            }
        };
    }

    /** Speed: the horizontal speed doubled, up to 0.2 a tick. */
    static Bench.Cheat speed() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                c.vx *= 2.0;
                c.vz *= 2.0;
                double h = Math.hypot(c.vx, c.vz);
                if (h > 0.2) {
                    c.vx *= 0.2 / h;
                    c.vz *= 0.2 / h;
                }
            }
        };
    }

    public static void main(String[] args) {
        int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int ticks = args.length > 2 ? Integer.parseInt(args[2]) : 400;
        String onlyScene = args.length > 3 ? args[3] : "tutte";
        String onlyKind = args.length > 4 ? args[4] : "tutti";
        DUMP = args.length > 5 ? Integer.parseInt(args[5]) : 0; // the first inexact ticks to print
        String[] kinds = {"1.21.11", "26.3", RAW, VFP};
        Bench.Net[] nets = {new Bench.Net("ping 0", 0, 0, 0, 0), new Bench.Net("ping 100", 50, 0, 0, 0),
                new Bench.Net("ping 300", 150, 0, 0, 0)};
        double[] st = new double[7]; // max offset, judged, >1e-6, >1e-4, >1e-3, >0.03, not judged
        for (String name : SCENES) {
            if (!onlyScene.equals("tutte") && !onlyScene.equals(name)) {
                continue;
            }
            for (String kind : kinds) {
                if (!onlyKind.equals("tutti") && !onlyKind.equals(kind)) {
                    continue;
                }
                for (Bench.Net net : nets) {
                    java.util.Arrays.fill(st, 0.0);
                    int physics = 0;
                    int others = 0;
                    int switched = 0;
                    long switchMax = -1;
                    int[] split = new int[2]; // physics flags before / after the switch
                    long[] count = new long[1];
                    boolean[] after = new boolean[1];
                    dev.prisma.ac.data.PlayerData[] holder = new dev.prisma.ac.data.PlayerData[1];
                    StringBuilder otherNames = new StringBuilder();
                    int[] dumped = {0};
                    ExactEngine.TRACE = (res, u) -> {
                        // the engine tick of this update, as ExactEngine counts it: a flag after this call belongs to
                        // it, and is after the switch only if the switch came on an earlier tick
                        count[0] += Math.max(1, u.getTicks());
                        ExactEngine e = holder[0] == null ? null : holder[0].getExactEngine();
                        after[0] = e != null && e.isVfp26() && count[0] > e.getVfp26Tick();
                        if (!res.judged) {
                            st[6]++;
                            return;
                        }
                        st[0] = Math.max(st[0], res.offset);
                        st[1]++;
                        st[2] += res.offset > 1.0e-6 ? 1 : 0;
                        st[3] += res.offset > 1.0e-4 ? 1 : 0;
                        st[4] += res.offset > 1.0e-3 ? 1 : 0;
                        st[5] += res.offset > 0.03 ? 1 : 0;
                        if (DUMP > 0 && (res.offset > 1.0e-6 || DUMP > 1000) && dumped[0] < DUMP % 1000) {
                            dumped[0]++;
                            System.out.printf("   t%d y=%.5f dy=%.5f ground=%b off=%.3e h=%.3e v=%+.3e %s %s%n", u.getTicks(),
                                    u.getY(), u.getDeltaY(), u.isOnGround(), res.offset, res.horizontal, res.vertical,
                                    res.variant, res.reason);
                        }
                    };
                    Bench.DATA_SETUP = d -> holder[0] = d;
                    Bench.FLAG_HOOK = check -> {
                        if (check.equals("physics")) {
                            split[after[0] ? 1 : 0]++;
                        }
                    };
                    for (long seed = 1; seed <= seeds; seed++) {
                        count[0] = 0;
                        after[0] = false;
                        holder[0] = null;
                        Bench.Result r = run(name, kind, net, seed, ticks);
                        if (r.data.getExactEngine().isVfp26()) {
                            switched++;
                            switchMax = Math.max(switchMax, r.data.getExactEngine().getVfp26Tick());
                        }
                        for (java.util.Map.Entry<String, Integer> e : r.flags.entrySet()) {
                            if (e.getKey().equals("physics")) {
                                physics += e.getValue();
                            } else if (e.getValue() > 0) {
                                others += e.getValue();
                                if (otherNames.indexOf(e.getKey()) < 0) {
                                    otherNames.append(' ').append(e.getKey());
                                }
                            }
                        }
                    }
                    ExactEngine.TRACE = null;
                    Bench.DATA_SETUP = null;
                    Bench.FLAG_HOOK = null;
                    System.out.printf("== %-19s | %-17s | %-8s | physics %3d (before %d, after %d) | switches %d/%d%s"
                                    + " | others %3d%s | max offset %.2e"
                                    + " | judged %5.0f, over 1e-6/1e-4/1e-3/0.03: %4.0f/%4.0f/%4.0f/%4.0f | not judged %4.0f%n",
                            name, kind, net.name, physics, split[0], split[1], switched, seeds,
                            switched > 0 ? " (tick " + switchMax + " at the latest)" : "", others, otherNames, st[0],
                            st[1], st[2], st[3], st[4], st[5], st[6]);
                }
            }
        }
    }
}
