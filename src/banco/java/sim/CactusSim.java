package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.AntiCactusCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 0.12: bench for the ANTICACTUS check.
 *
 * The server has the real world (cactus inset by 1/16 on the sides, 15/16 high).
 * The human is the vanilla client of the movement bench on the same world; the
 * cheat is the same client with a world in which the cactus is a full block
 * (Wurst AntiCactus, Meteor Collisions). Every tick: client physics,
 * movement packet (only if it moved, like vanilla), tick end,
 * judgment on the main thread against the real shapes.
 *
 * Arguments: trials per scenario (default 60).
 */
public final class CactusSim {

    static final double G = 1.0 / 16.0;
    static boolean DEBUG = Boolean.getBoolean("cactus.debug");

    /** A test world: floor, cactus and blocks, seen by the server or by the client with the cheat. */
    static final class Layout {
        final Set<Long> cactus = new HashSet<>();
        final List<int[]> stone = new ArrayList<>();

        Layout cactus(int x, int y, int z) {
            cactus.add(key(x, y, z));
            return this;
        }

        Layout stone(int x, int y, int z) {
            stone.add(new int[]{x, y, z});
            return this;
        }

        World build(boolean fullCactus) {
            World w = new World();
            w.floor(-12, 12, -12, 12, 63, "STONE");
            for (int[] s : stone) {
                w.block(s[0], s[1], s[2], "STONE");
            }
            for (long k : cactus) {
                int x = (int) (k >> 40);
                int y = (int) ((k >> 20) & 0xFFFFF);
                int z = (int) (k & 0xFFFFF) - 0x80000;
                x -= 0x80000;
                if (fullCactus) {
                    w.add(new World.Box(x, y, z, x + 1, y + 1, z + 1, "CACTUS"));
                } else {
                    w.add(new World.Box(x + G, y, z + G, x + 1 - G, y + 1 - G, z + 1 - G, "CACTUS"));
                }
            }
            return w;
        }

        static long key(int x, int y, int z) {
            return ((long) (x + 0x80000) << 40) | ((long) y << 20) | (z + 0x80000);
        }
    }

    /** The real shapes for the check. */
    static final class TrueShapes implements AntiCactusCheck.Shapes {
        final World world;
        final Layout layout;

        TrueShapes(World world, Layout layout) {
            this.world = world;
            this.layout = layout;
        }

        @Override
        public boolean cactus(int x, int y, int z) {
            return layout.cactus.contains(Layout.key(x, y, z));
        }

        @Override
        public boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            return world.collides(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    interface Script {
        /** Input of tick {@code t} (null = end). */
        Client.Input input(int t, Random rnd);
    }

    static final class Scenario {
        final String name;
        final Layout layout;
        final double x;
        final double y;
        final double z;
        final float yaw;
        final double jitter;
        final double scale;
        final Script script;

        Scenario(String name, Layout layout, double x, double y, double z, float yaw, double jitter,
                 double scale, Script script) {
            this.name = name;
            this.layout = layout;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.jitter = jitter;
            this.scale = scale;
            this.script = script;
        }
    }

    static final class Result {
        int sessions;
        int flagged;
        int stings;
        int touched;
        int detected;
        final TreeMap<String, Integer> letters = new TreeMap<>();
        String sample = "";
    }

    private static int seed;

    static Result run(Scenario sc, boolean cheat, int tries) {
        Result r = new Result();
        World truth = sc.layout.build(false);
        World seen = cheat ? sc.layout.build(true) : truth;
        TrueShapes shapes = new TrueShapes(truth, sc.layout);
        for (int i = 0; i < tries; i++) {
            Random rnd = new Random(1000L * sc.name.hashCode() + i);
            long t = 1_000_000L;
            Clock.set(t);
            List<String> flags = new ArrayList<>();
            Check.testSink = (c, info) -> {
                if (c.getName().equals("anticactus")) {
                    flags.add(info);
                }
            };
            PlayerData data = new PlayerData(new UUID(0xCAC7L, ++seed), "cactus");
            data.setClientProtocol(774);
            MovementContext ctx = data.getContext();
            ctx.attributesKnown = true;
            ctx.attrScale = sc.scale;
            double ox = sc.jitter > 0 ? (rnd.nextDouble() * 2 - 1) * sc.jitter : 0.0;
            Client c = new Client(seen, sc.x + ox, sc.y, sc.z);
            c.width = 0.6 * sc.scale;
            c.height = 1.8 * sc.scale;
            c.yaw = sc.yaw + (sc.jitter > 0 ? (float) ((rnd.nextDouble() * 2 - 1) * 8.0) : 0f);
            double lastX = c.x;
            double lastY = c.y;
            double lastZ = c.z;
            data.rememberPacketPosition(c.x, c.y, c.z);
            data.handleMovement(c.y, c.x, c.z, true, false);
            data.onTickEnd();
            int stings = 0;
            boolean touched = false;
            for (int tick = 0; tick < 400; tick++) {
                Client.Input in = sc.script.input(tick, rnd);
                if (in == null) {
                    break;
                }
                c.tick(in);
                t += 50;
                Clock.set(t);
                double dx = c.x - lastX;
                double dy = c.y - lastY;
                double dz = c.z - lastZ;
                // like RotationListener: only changed positions reach the checks (the
                // reminder every 20 ticks with the same position does not get there)
                if (DEBUG && cheat && i < 6 && c.horizontalCollision) {
                    System.out.printf("  dbg s%d t%d x=%.6f z=%.6f face=%.9f dx=%.6f dz=%.6f sent=%b%n", i, tick, c.x,
                            c.z, c.z + c.width / 2, dx, dz, dx * dx + dy * dy + dz * dz > 4.0e-8);
                }
                if (dx * dx + dy * dy + dz * dz > 4.0e-8) {
                    data.rememberPacketPosition(c.x, c.y, c.z);
                    data.handleMovement(c.y, c.x, c.z, c.onGround, c.horizontalCollision);
                    lastX = c.x;
                    lastY = c.y;
                    lastZ = c.z;
                }
                data.onTickEnd();
                if (data.getAntiCactusCheck().hasCandidates()
                        && data.getAntiCactusCheck().judge(shapes, sc.scale)) {
                    stings++;
                }
                // vanilla pricks when the bounding box enters the cactus cell
                double h = c.width / 2.0;
                for (long k : sc.layout.cactus) {
                    int kx = (int) (k >> 40) - 0x80000;
                    int ky = (int) ((k >> 20) & 0xFFFFF);
                    int kz = (int) (k & 0xFFFFF) - 0x80000;
                    if (c.x - h < kx + 1 - 1e-7 && c.x + h > kx + 1e-7 && c.y < ky + 1 - 1e-7
                            && c.y + c.height > ky + 1e-7 && c.z - h < kz + 1 - 1e-7 && c.z + h > kz + 1e-7) {
                        touched = true;
                    }
                }
            }
            r.sessions++;
            if (!flags.isEmpty()) {
                r.flagged++;
                if (r.sample.isEmpty()) {
                    r.sample = flags.get(0);
                }
                for (String f : flags) {
                    r.letters.merge(f.substring(0, 1), 1, Integer::sum);
                }
            }
            if (touched) {
                r.touched++;
            }
            if (stings > 0) {
                r.detected++;
            }
            r.stings += stings;
        }
        Check.testSink = null;
        return r;
    }

    static Client.Input walk(float forward, float strafe, boolean jump, boolean sneak) {
        Client.Input in = Client.Input.of(forward, strafe, jump, false);
        in.sneak = sneak;
        return in;
    }

    public static void main(String[] args) {
        int tries = args.length > 0 ? Integer.parseInt(args[0]) : 60;
        PeStub.install();
        // cactus at (0,64,3); the player starts from z=0.5 and goes towards +Z (yaw 0)
        Layout single = new Layout().cactus(0, 64, 3).cactus(0, 65, 3);
        Layout row = new Layout();
        for (int x = -4; x <= 4; x++) {
            row.cactus(x, 64, 3);
        }
        Layout mixed = new Layout().cactus(0, 64, 3).stone(1, 64, 3).stone(1, 65, 3);
        Layout stoneBeside = new Layout().cactus(0, 64, 3).stone(1, 64, 3);
        Layout corridor = new Layout().cactus(2, 64, 0).cactus(2, 64, 1).cactus(2, 64, 2).cactus(2, 64, 3)
                .stone(0, 64, 5).stone(1, 64, 5).stone(2, 64, 5);

        List<Scenario> list = new ArrayList<>();
        Script forward = (tk, rnd) -> tk < 80 ? walk(1f, 0f, false, false) : null;
        list.add(new Scenario("contro il cactus da sud", single, 0.5, 64, 0.5, 0f, 0.35, 1.0, forward));
        list.add(new Scenario("contro il cactus da nord", single, 0.5, 64, 6.5, 180f, 0.35, 1.0, forward));
        list.add(new Scenario("contro il cactus da ovest", single, -2.5, 64, 3.5, -90f, 0.35, 1.0,
                (tk, rnd) -> tk < 80 ? walk(1f, 0f, false, false) : null));
        list.add(new Scenario("contro il cactus da est", single, 3.5, 64, 3.5, 90f, 0.35, 1.0, forward));
        list.add(new Scenario("in diagonale sullo spigolo", single, -1.5, 64, 0.5, -45f, 0.3, 1.0, forward));
        list.add(new Scenario("lungo una fila di cactus", row, -3.0, 64, 1.5, -30f, 0.2, 1.0, forward));
        list.add(new Scenario("cactus accanto alla pietra, stesso muro", mixed, 1.0, 64, 0.5, 0f, 0.05, 1.0,
                forward));
        list.add(new Scenario("accovacciato contro il cactus", single, 0.5, 64, 0.5, 0f, 0.35, 1.0,
                (tk, rnd) -> tk < 120 ? walk(1f, 0f, false, true) : null));
        list.add(new Scenario("salti contro il cactus", single, 0.5, 64, 0.5, 0f, 0.35, 1.0,
                (tk, rnd) -> tk < 80 ? walk(1f, 0f, tk % 12 == 0, false) : null));
        list.add(new Scenario("caduta sopra il cactus", new Layout().cactus(0, 64, 3), 0.5, 67, 3.5, 0f, 0.2, 1.0,
                (tk, rnd) -> tk < 60 ? walk(0f, 0f, false, false) : null));
        list.add(new Scenario("in piedi su pietra e cactus", stoneBeside, 1.0, 66, 3.5, 0f, 0.25, 1.0,
                (tk, rnd) -> tk < 60 ? walk(0f, 0f, false, false) : null));
        list.add(new Scenario("scala 1.67 al centro, dritto accanto ai cactus", corridor, 1.5, 64, 0.5, 0f, 0.0,
                1.0 / 0.6, forward));
        list.add(new Scenario("corridoio: dritto fino al muro, cactus di lato", corridor, 1.2, 64, 0.5, 0f, 0.05,
                1.0, forward));
        // back and forth against the cactus, three times
        list.add(new Scenario("tre volte contro il cactus", single, 0.5, 64, 0.5, 0f, 0.35, 1.0,
                (tk, rnd) -> tk >= 180 ? null : (tk % 60) < 40 ? walk(1f, 0f, false, false)
                        : walk(-1f, 0f, false, false)));
        list.add(new Scenario("salta sul cactus due volte", new Layout().cactus(0, 64, 3), 0.5, 64, 1.5, 0f, 0.2,
                1.0, (tk, rnd) -> tk >= 160 ? null : (tk % 80) < 12 ? walk(1f, 0f, tk % 80 == 2, false)
                        : (tk % 80) < 50 ? walk(0f, 0f, false, false) : walk(-1f, 0f, false, false)));

        int failures = 0;
        System.out.println("ANTICACTUS - " + tries + " trials per scenario (human = vanilla client, cheat = full-block cactus)");
        System.out.println("columns: sessions with alerts (human), sessions with the case seen / with alerts (cheat),"
                + " stings given to the cheat, alert letters");
        System.out.printf("%-6s %-50s %-8s %-14s %-8s %s%n", "", "scenario", "human", "cheat", "stings", "letters");
        for (Scenario sc : list) {
            Result human = run(sc, false, tries);
            Result cheat = run(sc, true, tries);
            boolean ok = human.flagged == 0;
            if (!ok) {
                failures++;
            }
            System.out.printf("%-6s %-50s %3d/%-4d %3d / %3d/%-4d %-8d %s%s%n", ok ? "OK" : "ERROR", sc.name,
                    human.flagged, human.sessions, cheat.detected, cheat.flagged, cheat.sessions, cheat.stings,
                    cheat.letters, ok ? "" : "  human: " + human.sample);
            if (!human.sample.isEmpty() && ok) {
                System.out.println("       " + human.sample);
            }
        }
        Clock.release();
        System.out.println(failures == 0 ? "ANTICACTUS: ALL OK (humans never flagged)"
                : "ANTICACTUS: " + failures + " SCENARIOS WITH HUMANS FLAGGED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
