package sim;

import dev.prisma.ac.esp.SightModel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Bench for the entity anti-ESP ({@link SightModel}), without a server.
 *
 * <ol>
 *   <li>The ray: what stops the line of sight and what does not (stone, glass, leaves,
 *       slabs, stairs, walls, lava, fences...), including the old
 *       defect (glass or leaves in front of a wall = mob visible).</li>
 *   <li>The block-by-block ray compared with a very fine march
 *       (1 mm step) over thousands of random worlds and rays.</li>
 *   <li>Game simulation: a player who walks, sprints, turns corners,
 *       passes in front of doors and windows, in a forest, on a hill, in
 *       third person; stationary and moving mobs. Every tick compares what
 *       the client WOULD actually see (150 points on the mob's box, from the
 *       real eyes) with what the client HAS, given the anti-ESP (decisions every 2
 *       ticks, 0.7 s before hiding, 3 network ticks). "Late
 *       appearance" = the mob would be visible but the client does not have it: must be 0.</li>
 * </ol>
 */
public final class EspSim {

    static int failures;
    static boolean DEBUG = Boolean.getBoolean("esp.debug");

    static void expect(String what, boolean ok, Object detail) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-66s %s%n", ok ? "OK" : "ERROR", what, detail == null ? "" : detail);
    }

    // =====================================================================
    //  fake world
    // =====================================================================

    static final class FakeWorld implements SightModel.Voxels {
        final Map<Long, Byte> kinds = new HashMap<>();
        final Map<Long, double[]> shapes = new HashMap<>();
        final Map<Long, Double> fluid = new HashMap<>();
        int floorY = Integer.MIN_VALUE;

        static long key(int x, int y, int z) {
            return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
        }

        void set(int x, int y, int z, byte kind) {
            kinds.put(key(x, y, z), kind);
        }

        void box(int x0, int y0, int z0, int x1, int y1, int z1, byte kind) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        set(x, y, z, kind);
                    }
                }
            }
        }

        void shaped(int x, int y, int z, double... boxes) {
            set(x, y, z, SightModel.SHAPED);
            shapes.put(key(x, y, z), boxes);
        }

        void lava(int x, int y, int z, double height) {
            set(x, y, z, SightModel.LAVA);
            fluid.put(key(x, y, z), height);
        }

        @Override
        public byte kind(int x, int y, int z) {
            Byte k = kinds.get(key(x, y, z));
            if (k != null) {
                return k;
            }
            return y <= floorY ? SightModel.OPAQUE : SightModel.AIR;
        }

        @Override
        public double[] shape(int x, int y, int z) {
            return shapes.get(key(x, y, z));
        }

        @Override
        public double fluidHeight(int x, int y, int z) {
            Double h = fluid.get(key(x, y, z));
            return h == null ? 0.0 : h;
        }
    }

    static boolean ray(FakeWorld w, double ax, double ay, double az, double bx, double by, double bz) {
        return SightModel.clear(w, ax, ay, az, bx, by, bz, new int[]{1 << 20});
    }

    // =====================================================================
    //  1. the ray
    // =====================================================================

    static void rays() {
        FakeWorld w = new FakeWorld();
        expect("open field: visible", ray(w, 0.5, 65.6, 0.5, 0.5, 65.6, 20.5), null);

        w.box(-3, 64, 5, 3, 67, 5, SightModel.OPAQUE);
        expect("stone wall in between: not visible", !ray(w, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);

        FakeWorld g = new FakeWorld();
        g.box(-3, 64, 5, 3, 67, 5, SightModel.SEE);          // glass
        expect("glass wall: visible", ray(g, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);
        g.box(-3, 64, 6, 3, 67, 6, SightModel.OPAQUE);       // stone behind the glass
        expect("glass + stone behind: NOT visible (before, the ray got stuck in the glass)",
                !ray(g, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);

        FakeWorld l = new FakeWorld();
        l.box(-3, 64, 5, 3, 67, 7, SightModel.LEAVES);       // leaves 3 blocks thick
        expect("through 3 leaves: visible (fancy graphics)", ray(l, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);
        l.box(-3, 64, 8, 3, 67, 8, SightModel.LEAVES);       // 4
        expect("through 4 leaves: not visible", !ray(l, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);
        FakeWorld l2 = new FakeWorld();
        l2.box(-3, 64, 5, 3, 67, 5, SightModel.LEAVES);
        l2.box(-3, 64, 6, 3, 67, 6, SightModel.OPAQUE);
        expect("leaf + trunk behind: not visible (before: visible)", !ray(l2, 0.5, 65.6, 0.5, 0.5, 65, 10.5), null);

        FakeWorld s = new FakeWorld();
        for (int x = -3; x <= 3; x++) {
            s.shaped(x, 64, 5, 0, 0, 0, 1, 0.5, 1);          // bottom slabs
        }
        expect("over a row of bottom slabs: visible", ray(s, 0.5, 65.6, 0.5, 0.5, 64.8, 10.5), null);
        expect("through the slab: not visible", !ray(s, 0.5, 64.2, 0.5, 0.5, 64.2, 10.5), null);
        FakeWorld d = new FakeWorld();
        d.shaped(0, 65, 5, 0, 0, 0, 1, 1, 1);               // double slab
        expect("double slab (full): not visible", !ray(d, 0.5, 65.6, 0.5, 0.5, 65.5, 10.5), null);

        FakeWorld st = new FakeWorld();
        // stairs: full bottom step + top half toward north (high z)
        st.shaped(0, 64, 5, 0, 0, 0, 1, 0.5, 1, 0, 0.5, 0.5, 1, 1, 1);
        expect("stairs: above the step (empty half) visible", ray(st, 0.5, 64.75, 0.5, 0.5, 64.75, 5.4), null);
        expect("stairs: inside the high part not visible", !ray(st, 0.5, 64.75, 0.5, 0.5, 64.75, 10.5), null);

        FakeWorld wall = new FakeWorld();
        wall.shaped(0, 64, 5, 0.25, 0, 0, 0.75, 1.5, 1);     // wall: collision 1.5 high
        expect("wall: above (y +1.2) visible (the shape stops at the block)",
                ray(wall, 0.5, 65.2, 0.5, 0.5, 65.2, 10.5), null);
        expect("wall: through it not visible", !ray(wall, 0.5, 64.5, 0.5, 0.5, 64.5, 10.5), null);

        FakeWorld lava = new FakeWorld();
        lava.lava(0, 64, 5, 8.0 / 9.0);
        expect("lava source: above the surface visible", ray(lava, 0.5, 64.95, 0.5, 0.5, 64.95, 10.5), null);
        expect("lava source: below the surface not", !ray(lava, 0.5, 64.5, 0.5, 0.5, 64.5, 10.5), null);
        lava.lava(1, 64, 5, 1.0);
        expect("lava fall (full): not", !ray(lava, 1.5, 64.95, 0.5, 1.5, 64.95, 10.5), null);

        FakeWorld see = new FakeWorld();
        see.box(-3, 64, 5, 3, 67, 5, SightModel.SEE);        // fences, glass panes, doors, bars
        see.box(-3, 64, 6, 3, 67, 6, SightModel.SEE);
        see.box(-3, 64, 7, 3, 67, 7, SightModel.SEE);
        expect("fences, glass panes, doors, bars (even many): visible", ray(see, 0.5, 65.6, 0.5, 0.5, 65, 10.5),
                null);

        FakeWorld in = new FakeWorld();
        in.set(0, 65, 0, SightModel.OPAQUE);
        expect("the block of the eyes does not count", ray(in, 0.5, 65.6, 0.5, 0.5, 65.6, 10.5), null);
        FakeWorld end = new FakeWorld();
        end.set(0, 65, 10, SightModel.OPAQUE);
        expect("point inside a full block: not visible", !ray(end, 0.5, 65.6, 0.5, 0.5, 65.6, 10.5), null);

        // the "predicted" eyes do not go through walls
        FakeWorld run = new FakeWorld();
        run.box(-5, 64, 5, 5, 67, 5, SightModel.OPAQUE);
        double[] runEye = {0.5, 65.62, 4.3};
        double[] runPrev = {0.5, 65.62, 3.74};
        double[] runPred = SightModel.predict(run, runEye, runPrev, 2, 5, 1.5);
        expect("running against a thin wall: the predicted eyes stay on this side",
                runPred == null || runPred[2] < 5.0, runPred == null ? "still" : String.format("z %.2f", runPred[2]));
        double[][] runViews = SightModel.viewpoints(run, runEye, runPred, new double[]{0, 0, 1}, false);
        double[] behind = {0.2, 64, 11.7, 0.8, 65.95, 12.3};
        expect("...and the mob behind the wall stays hidden",
                SightModel.visible(run, runViews, SightModel.points(behind, behind), new int[]{1 << 20})
                        == SightModel.HIDDEN, null);
        FakeWorld roof = new FakeWorld();
        roof.box(-5, 67, -5, 5, 67, 5, SightModel.OPAQUE);
        double[] jumpEye = {0.5, 66.1, 0.5};
        double[] jumpPrev = {0.5, 65.62, 0.5};
        double[] jumpPred = SightModel.predict(roof, jumpEye, jumpPrev, 2, 5, 1.5);
        expect("jump under a ceiling: the predicted eyes stay below",
                jumpPred == null || jumpPred[1] < 67.0, jumpPred == null ? "still" : String.format("y %.2f", jumpPred[1]));

        FakeWorld cam = new FakeWorld();
        double free = SightModel.cameraDistance(cam, 0.5, 65.6, 0.5, 0, 0, -1, 4.0);
        expect("F5 camera in open field: 4 blocks", Math.abs(free - 4.0) < 1e-9, free);
        cam.box(-3, 64, -3, 3, 67, -3, SightModel.OPAQUE);
        double blocked = SightModel.cameraDistance(cam, 0.5, 65.6, 0.5, 0, 0, -1, 4.0);
        expect("F5 camera with a wall 2.5 behind: stops before it", Math.abs(blocked - 2.4) < 1e-6, blocked);
    }

    // =====================================================================
    //  2. ray versus fine march
    // =====================================================================

    static void dda() {
        Random r = new Random(7);
        int total = 0;
        int differ = 0;
        long voxels = 0;
        for (int world = 0; world < 300; world++) {
            FakeWorld w = new FakeWorld();
            for (int i = 0; i < 120; i++) {
                byte k = r.nextInt(3) == 0 ? SightModel.SEE : SightModel.OPAQUE;
                w.set(r.nextInt(12), r.nextInt(12), r.nextInt(12), k);
            }
            for (int i = 0; i < 60; i++) {
                double ax = r.nextDouble() * 12;
                double ay = r.nextDouble() * 12;
                double az = r.nextDouble() * 12;
                double bx = r.nextDouble() * 12;
                double by = r.nextDouble() * 12;
                double bz = r.nextDouble() * 12;
                int[] budget = {1 << 20};
                boolean fast = SightModel.clear(w, ax, ay, az, bx, by, bz, budget);
                voxels += (1 << 20) - budget[0];
                boolean slow = march(w, ax, ay, az, bx, by, bz);
                total++;
                if (fast != slow) {
                    differ++;
                }
            }
        }
        double rate = differ / (double) total;
        expect("block-by-block ray = fine march (18 000 rays)", rate < 0.002,
                String.format("%d differ of %d (%.2f%%, only rays that graze an edge)", differ, total,
                        rate * 100));
    }

    /** March in 1 mm steps: the slow truth (only full and transparent blocks). */
    static boolean march(FakeWorld w, double ax, double ay, double az, double bx, double by, double bz) {
        double len = Math.sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az));
        int steps = (int) Math.ceil(len / 0.001);
        int sx = floor(ax);
        int sy = floor(ay);
        int sz = floor(az);
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            int x = floor(ax + (bx - ax) * t);
            int y = floor(ay + (by - ay) * t);
            int z = floor(az + (bz - az) * t);
            if (x == sx && y == sy && z == sz) {
                continue;
            }
            if (w.kind(x, y, z) == SightModel.OPAQUE) {
                return false;
            }
        }
        return true;
    }

    static int floor(double v) {
        return (int) Math.floor(v);
    }

    // =====================================================================
    //  3. game simulation
    // =====================================================================

    static final int STAGGER = 2;
    static final int GRACE_TICKS = 14;      // 0.7 s
    static final int NET_TICKS = 3;         // decision -> client
    static final double ALWAYS_VISIBLE = 2.0;   // 0.12: was 8 (the caves under the feet were visible)
    static final double FAR = 40.0;             // 0.12: beyond this, coarse check (farDistance)

    /** A path at constant speed between points (x, z), with fixed or variable y. */
    static final class Path {
        final List<double[]> points = new ArrayList<>();
        final double speed;

        Path(double speed, double... xyz) {
            this.speed = speed;
            for (int i = 0; i + 2 < xyz.length; i += 3) {
                points.add(new double[]{xyz[i], xyz[i + 1], xyz[i + 2]});
            }
        }

        double length() {
            double total = 0;
            for (int i = 1; i < points.size(); i++) {
                total += dist(points.get(i - 1), points.get(i));
            }
            return total;
        }

        double[] at(int tick) {
            double left = tick * speed;
            for (int i = 1; i < points.size(); i++) {
                double[] a = points.get(i - 1);
                double[] b = points.get(i);
                double d = dist(a, b);
                if (left <= d || i == points.size() - 1) {
                    double t = d < 1e-9 ? 1 : Math.min(1.0, left / d);
                    return new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t};
                }
                left -= d;
            }
            return points.get(points.size() - 1).clone();
        }

        static double dist(double[] a, double[] b) {
            return Math.sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1])
                    + (a[2] - b[2]) * (a[2] - b[2]));
        }
    }

    static final class Scenario {
        final String name;
        final FakeWorld world;
        final Path player;
        final Path mob;
        final double mobWidth;
        final double mobHeight;
        /** where it looks (null = toward the mob) */
        final double[] fixedLook;
        /** the player plays in third person (the truth is seen from the camera) */
        boolean playerInThirdPerson;
        int ticks;

        Scenario(String name, FakeWorld world, Path player, Path mob, double w, double h, double[] fixedLook) {
            this.name = name;
            this.world = world;
            this.player = player;
            this.mob = mob;
            this.mobWidth = w;
            this.mobHeight = h;
            this.fixedLook = fixedLook;
            this.ticks = (int) Math.ceil(Math.max(player.speed > 0 ? player.length() / player.speed : 0,
                    mob.speed > 0 ? mob.length() / mob.speed : 0)) + 20;
        }
    }

    /** Result of a simulation. */
    static final class Result {
        int visibleTicks;
        int popTicks;
        int invisibleTicks;
        int hiddenWhileInvisible;
        int rays;
        double nearestPop = Double.MAX_VALUE;
    }

    static double[] mobBox(Scenario s, double[] feet) {
        double hw = s.mobWidth / 2;
        return new double[]{feet[0] - hw, feet[1], feet[2] - hw, feet[0] + hw, feet[1] + s.mobHeight, feet[2] + hw};
    }

    static double[] look(Scenario s, double[] eye, double[] mobFeet) {
        double[] l;
        if (s.fixedLook != null) {
            l = s.fixedLook.clone();
        } else {
            l = new double[]{mobFeet[0] - eye[0], mobFeet[1] + s.mobHeight / 2 - eye[1], mobFeet[2] - eye[2]};
        }
        double n = Math.sqrt(l[0] * l[0] + l[1] * l[1] + l[2] * l[2]);
        return new double[]{l[0] / n, l[1] / n, l[2] / n};
    }

    /** The truth: 150 points on the faces of the real box, from the eyes (or from the camera). */
    static boolean trulyVisible(FakeWorld w, double[] from, double[] b) {
        int n = 5;
        for (int face = 0; face < 6; face++) {
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    double u = (i + 0.5) / n;
                    double v = (j + 0.5) / n;
                    double x;
                    double y;
                    double z;
                    switch (face) {
                        case 0: x = b[0] + 1e-4; y = b[1] + u * (b[4] - b[1]); z = b[2] + v * (b[5] - b[2]); break;
                        case 1: x = b[3] - 1e-4; y = b[1] + u * (b[4] - b[1]); z = b[2] + v * (b[5] - b[2]); break;
                        case 2: y = b[1] + 1e-4; x = b[0] + u * (b[3] - b[0]); z = b[2] + v * (b[5] - b[2]); break;
                        case 3: y = b[4] - 1e-4; x = b[0] + u * (b[3] - b[0]); z = b[2] + v * (b[5] - b[2]); break;
                        case 4: z = b[2] + 1e-4; x = b[0] + u * (b[3] - b[0]); y = b[1] + v * (b[4] - b[1]); break;
                        default: z = b[5] - 1e-4; x = b[0] + u * (b[3] - b[0]); y = b[1] + v * (b[4] - b[1]); break;
                    }
                    if (SightModel.clear(w, from[0], from[1], from[2], x, y, z, null)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static Result simulate(Scenario s, boolean thirdPersonOption) {
        Result r = new Result();
        FakeWorld w = s.world;
        boolean[] decided = new boolean[s.ticks + NET_TICKS + 1];   // state on the server (true = shown)
        boolean shown = true;
        int lastVisible = -1000;
        // as if the match had already started: 2 ticks earlier we were already walking
        double[] p0 = s.player.at(0);
        double[] p1 = s.player.at(STAGGER);
        double[] prevEye = {2 * p0[0] - p1[0], 2 * p0[1] - p1[1] + 1.62, 2 * p0[2] - p1[2]};
        int prevEyeTick = -STAGGER;
        double[] m0 = s.mob.at(0);
        double[] m1 = s.mob.at(STAGGER);
        double[] prevMob = {2 * m0[0] - m1[0], 2 * m0[1] - m1[1], 2 * m0[2] - m1[2]};
        int prevMobTick = -STAGGER;
        for (int t = 0; t < s.ticks; t++) {
            double[] feet = s.player.at(t);
            double[] eye = {feet[0], feet[1] + 1.62, feet[2]};
            double[] mob = s.mob.at(t);
            double[] box = mobBox(s, mob);
            double[] look = look(s, eye, mob);
            if (t % STAGGER == 0) {
                double[] predicted = SightModel.predict(w, eye, prevEye, t - prevEyeTick, STAGGER + 3, 1.5);
                prevEye = eye;
                prevEyeTick = t;
                double vx = 0;
                double vy = 0;
                double vz = 0;
                if (prevMob != null) {
                    double ticks = t - prevMobTick;
                    vx = (mob[0] - prevMob[0]) / ticks;
                    vy = (mob[1] - prevMob[1]) / ticks;
                    vz = (mob[2] - prevMob[2]) / ticks;
                }
                prevMob = mob;
                prevMobTick = t;
                double dist = Path.dist(new double[]{mob[0], mob[1], mob[2]}, eye);
                boolean see;
                if (dist <= ALWAYS_VISIBLE) {
                    see = true;
                } else {
                    // 0.12: beyond FAR the check is coarse (like VisibilityService)
                    boolean far = dist > FAR;
                    double[][] views = SightModel.viewpoints(w, eye, predicted, look, thirdPersonOption && !far);
                    double[] ex = SightModel.expand(box[0], box[1], box[2], box[3], box[4], box[5], vx, vy, vz,
                            STAGGER + 3, 2.0, 0.3);
                    int[] budget = {1 << 20};
                    double[][] pts = SightModel.points(box, ex, far);
                    see = SightModel.visible(w, views, pts, budget) == SightModel.VISIBLE;
                    r.rays += (1 << 20) - budget[0];
                }
                if (see) {
                    lastVisible = t;
                    shown = true;
                } else if (t - lastVisible >= GRACE_TICKS) {
                    shown = false;
                }
            }
            decided[t] = shown;
            boolean client = t < NET_TICKS || decided[t - NET_TICKS];
            double[] from = eye;
            if (s.playerInThirdPerson) {
                double back = SightModel.cameraDistance(w, eye[0], eye[1], eye[2], -look[0], -look[1], -look[2], 4.0);
                from = new double[]{eye[0] - look[0] * back, eye[1] - look[1] * back, eye[2] - look[2] * back};
            }
            boolean truth = trulyVisible(w, from, box);
            if (truth) {
                r.visibleTicks++;
                if (!client) {
                    r.popTicks++;
                    r.nearestPop = Math.min(r.nearestPop, Path.dist(mob, feet));
                    if (DEBUG) {
                        System.out.printf("  POP %s t=%d eye=(%.2f,%.2f,%.2f) mob=(%.2f,%.2f) dist=%.1f last=%d dec=%s%n",
                                s.name, t, eye[0], eye[1], eye[2], mob[0], mob[2],
                                Path.dist(mob, feet), lastVisible, java.util.Arrays.toString(
                                        java.util.Arrays.copyOfRange(decided, Math.max(0, t - 8), t + 1)));
                    }
                }
            } else {
                r.invisibleTicks++;
                if (!client) {
                    r.hiddenWhileInvisible++;
                }
            }
        }
        return r;
    }

    static FakeWorld flat() {
        FakeWorld w = new FakeWorld();
        w.floorY = 63;
        return w;
    }

    static List<Scenario> scenarios() {
        List<Scenario> list = new ArrayList<>();
        double walk = 0.2159;
        double sprint = 0.2806;

        // A. corridor with a door: you pass in front of the door, the mob is behind it
        FakeWorld a = flat();
        a.box(-30, 64, 0, 30, 66, 0, SightModel.OPAQUE);
        a.box(0, 64, 0, 1, 65, 0, SightModel.AIR);
        list.add(new Scenario("door in the wall, mob standing behind, walking in front", a,
                new Path(walk, -20, 64, -4, 20, 64, -4), new Path(0, 1.0, 64, 12), 0.6, 1.95, new double[]{1, 0, 0}));
        list.add(new Scenario("door in the wall, mob passing behind, running in front", a,
                new Path(sprint, 20, 64, -4, -20, 64, -4), new Path(0.23, -15, 64, 10, 15, 64, 10), 0.6, 1.95, null));

        // B. corner of a building: the mob is just behind the corner
        FakeWorld b = flat();
        b.box(0, 64, 0, 10, 69, 10, SightModel.OPAQUE);
        list.add(new Scenario("corner of a house, running past, mob behind the corner", b,
                new Path(sprint, -3, 64, -15, -3, 64, 20), new Path(0, 5, 64, 14), 0.6, 1.95, null));
        list.add(new Scenario("corner of a house, walking, horse behind the corner", b,
                new Path(walk, -2.5, 64, -12, -2.5, 64, 18), new Path(0, 6, 64, 13), 1.4, 1.6, null));

        // C. pillar: the mob walks out from behind it
        FakeWorld c = flat();
        c.box(0, 64, 12, 2, 67, 14, SightModel.OPAQUE);
        list.add(new Scenario("pillar, the mob comes out from behind to the right", c,
                new Path(0, 1, 64, 0), new Path(0.23, 1, 64, 17, 12, 64, 17), 0.6, 1.95, new double[]{0, 0, 1}));
        list.add(new Scenario("pillar, a spider (wide) comes out from behind", c,
                new Path(0, 1, 64, 0), new Path(0.3, 1, 64, 18, -10, 64, 18), 1.4, 0.9, new double[]{0, 0, 1}));

        // D. 1x1 window in a wall: a chicken passes behind it
        FakeWorld d = flat();
        d.box(-20, 64, 0, 20, 68, 0, SightModel.OPAQUE);
        d.set(0, 64, 0, SightModel.SEE);    // glass pane, at floor height
        list.add(new Scenario("1x1 window low (glass pane), chicken passing behind", d,
                new Path(0, 0.5, 64, -9), new Path(0.15, -8, 64, 4, 8, 64, 4), 0.4, 0.7, new double[]{0, 0, 1}));
        list.add(new Scenario("1x1 window, zombie standing behind, walking in front", d,
                new Path(walk, -12, 64, -10, 12, 64, -10), new Path(0, 0.5, 64, 6), 0.6, 1.95, null));

        // D2. 1x1 window at mid height (y 65), zombie and horse passing behind it
        FakeWorld d2 = flat();
        d2.box(-20, 64, 0, 20, 68, 0, SightModel.OPAQUE);
        d2.set(0, 65, 0, SightModel.AIR);
        list.add(new Scenario("1x1 window at mid height, zombie passing behind", d2,
                new Path(0, 0.5, 64, -6), new Path(0.2, -10, 64, 3, 10, 64, 3), 0.6, 1.95, new double[]{0, 0, 1}));
        list.add(new Scenario("1x1 window at mid height, horse passing behind", d2,
                new Path(0, 0.5, 64, -6), new Path(0.25, -10, 64, 4, 10, 64, 4), 1.4, 1.6, new double[]{0, 0, 1}));
        list.add(new Scenario("1x1 window at mid height, walking, zombie standing", d2,
                new Path(walk, -10, 64, -8, 10, 64, -8), new Path(0, 0.5, 64, 5), 0.6, 1.95, null));
        // D3. vertical slit 1 wide, 3 high: horse standing still, you pass in front
        FakeWorld d3 = flat();
        d3.box(-20, 64, 0, 20, 68, 0, SightModel.OPAQUE);
        d3.box(0, 64, 0, 0, 66, 0, SightModel.AIR);
        list.add(new Scenario("vertical slit, horse standing behind, running in front", d3,
                new Path(sprint, -12, 64, -7, 12, 64, -7), new Path(0, 0.5, 64, 9), 1.4, 1.6, null));

        // D4. low half-height slit (slabs): only a strip of the mob is visible
        FakeWorld d4 = flat();
        d4.box(-20, 64, 0, 20, 68, 0, SightModel.OPAQUE);
        for (int x = -3; x <= 3; x++) {
            d4.shaped(x, 65, 0, 0, 0, 0, 1, 0.5, 1);   // bottom slab: free from y 65.5 to 66
        }
        list.add(new Scenario("half-block slit of slabs, zombie standing, walking", d4,
                new Path(walk, -10, 64, -9, 10, 64, -9), new Path(0, 0.5, 64, 7), 0.6, 1.95, null));

        // E. forest: trees with trunk and leaf canopy
        FakeWorld e = flat();
        Random rnd = new Random(3);
        for (int i = 0; i < 70; i++) {
            int tx = rnd.nextInt(60) - 30;
            int tz = rnd.nextInt(60) - 10;
            e.box(tx - 2, 67, tz - 2, tx + 2, 68, tz + 2, SightModel.LEAVES);
            e.box(tx - 1, 69, tz - 1, tx + 1, 69, tz + 1, SightModel.LEAVES);
            e.box(tx, 64, tz, tx, 68, tz, SightModel.OPAQUE);
        }
        list.add(new Scenario("bosco, si cammina, mob che gira fra gli alberi", e,
                new Path(walk, -20, 64, 0, 20, 64, 5, 0, 64, 25), new Path(0.2, 10, 64, 30, -15, 64, 20, 5, 64, 10),
                0.6, 1.95, null));

        // F. hill: you climb and the mob behind the top appears
        FakeWorld f = flat();
        for (int z = 0; z < 16; z++) {
            int h = z < 8 ? z / 2 : (15 - z) / 2;
            f.box(-10, 64, z, 10, 64 + h, z, SightModel.OPAQUE);
        }
        Path up = new Path(walk, 0.5, 64, -6, 0.5, 64, -1, 0.5, 65, 1, 0.5, 66, 3, 0.5, 67, 5, 0.5, 68, 7);
        list.add(new Scenario("hill, climbing toward the top, mob on the other side", f,
                up, new Path(0, 0.5, 64, 26), 0.6, 1.95, new double[]{0, 0, 1}));

        // G. glass wall with a wall behind it (the old defect): the mob must never be shown
        FakeWorld g = flat();
        g.box(-10, 64, 5, 10, 68, 5, SightModel.SEE);
        g.box(-10, 64, 6, 10, 68, 6, SightModel.OPAQUE);
        list.add(new Scenario("vetrata con muro dietro, mob fermo dietro", g,
                new Path(walk, -8, 64, -6, 8, 64, -6), new Path(0, 0, 64, 16), 0.6, 1.95, null));

        // H. third person behind a 2-block wall, looking down
        FakeWorld h = flat();
        h.box(-10, 64, 3, 10, 65, 3, SightModel.OPAQUE);
        Scenario f5 = new Scenario("terza persona (F5) dietro un muro di 2, guardando giu'", h,
                new Path(0.1, -6, 64, 1.5, 6, 64, 1.5), new Path(0, 0, 64, 13), 0.6, 1.95,
                new double[]{0, -0.6, 0.8});
        f5.playerInThirdPerson = true;
        list.add(f5);

        // I. caves under the feet (0.12): with "always visible within 8" they were visible
        FakeWorld i1 = flat();
        i1.box(-20, 58, -2, 20, 60, 2, SightModel.AIR);     // tunnel 4-6 blocks below the surface (63)
        list.add(new Scenario("caverna 5 blocchi sotto, si cammina sopra, zombie nella galleria", i1,
                new Path(walk, -15, 64, 0, 15, 64, 0), new Path(0.2, 15, 58, 0, -15, 58, 0), 0.6, 1.95,
                new double[]{1, 0, 0}));
        FakeWorld i2 = flat();
        i2.box(-20, 50, -2, 20, 52, 2, SightModel.AIR);
        list.add(new Scenario("caverna 12 blocchi sotto, si corre sopra, zombie nella galleria", i2,
                new Path(sprint, -15, 64, 0, 15, 64, 0), new Path(0.2, 15, 50, 0, -15, 50, 0), 0.6, 1.95,
                new double[]{1, 0, 0}));
        // I3. tunnel just below with a hole in the floor: it is visible through the hole, and must appear in time
        FakeWorld i3 = flat();
        i3.box(-20, 60, -2, 20, 62, 2, SightModel.AIR);
        i3.set(0, 63, 0, SightModel.AIR);
        list.add(new Scenario("caverna subito sotto con un buco nel pavimento, zombie fermo sotto il buco", i3,
                new Path(walk, -12, 64, 0.5, 12, 64, 0.5), new Path(0, 0.5, 60, 0.5), 0.6, 1.95,
                new double[]{0.6, -0.8, 0}));

        // J. the opposite: you are underground and the mob is ABOVE, on the surface
        FakeWorld j1 = flat();
        j1.box(-20, 50, -2, 20, 52, 2, SightModel.AIR);     // tunnel at y 50-52, surface at 64
        list.add(new Scenario("sottoterra in galleria (12 sotto), zombie in superficie sopra", j1,
                new Path(walk, -15, 50, 0, 15, 50, 0), new Path(0.2, 15, 64, 0, -15, 64, 0), 0.6, 1.95,
                new double[]{0.6, 0.8, 0}));
        list.add(new Scenario("sottoterra in galleria (12 sotto), mucca in superficie 6 blocchi di lato", j1,
                new Path(walk, -15, 50, 0, 15, 50, 0), new Path(0.15, 15, 64, 6, -15, 64, 6), 0.9, 1.4,
                new double[]{0, 1, 0}));
        FakeWorld j2 = flat();
        j2.box(-20, 59, -2, 20, 61, 2, SightModel.AIR);     // tunnel 3 blocks below the surface
        list.add(new Scenario("sottoterra in galleria (3 sotto), zombie in superficie sopra", j2,
                new Path(walk, -15, 59, 0, 15, 59, 0), new Path(0.2, 15, 64, 0, -15, 64, 0), 0.6, 1.95,
                new double[]{0.6, 0.8, 0}));
        // J3. the tunnel comes out on the surface through a shaft: from the shaft the mob above is visible, and in time
        FakeWorld j3 = flat();
        j3.box(-20, 59, -2, 20, 61, 2, SightModel.AIR);
        j3.box(0, 62, 0, 0, 63, 0, SightModel.AIR);
        list.add(new Scenario("sottoterra con un pozzo verso l'alto, zombie fermo sopra il pozzo", j3,
                new Path(walk, -12, 59, 0.5, 12, 59, 0.5), new Path(0, 0.5, 64, 0.5), 0.6, 1.95,
                new double[]{0.6, 0.8, 0}));
        // K. same level: the mob behind a hill, you walk in front
        FakeWorld k = flat();
        k.box(-8, 64, 5, 8, 69, 8, SightModel.OPAQUE);
        list.add(new Scenario("same level, hill in front, zombie standing behind", k,
                new Path(walk, -14, 64, 0, 14, 64, 0), new Path(0, 0, 64, 12), 0.6, 1.95, null));

        // L. far away (0.12): beyond farDistance the check is coarse.
        // Zombie 70 blocks away behind a low hill, walking sideways: visible only at the sides
        FakeWorld l1 = flat();
        l1.box(-4, 64, 60, 4, 67, 63, SightModel.OPAQUE);
        list.add(new Scenario("lontano (70), collina bassa davanti, zombie che cammina dietro", l1,
                new Path(walk, -20, 64, 0, 20, 64, 0), new Path(0.15, 15, 64, 70, -15, 64, 70), 0.6, 1.95,
                new double[]{0, 0, 1}));
        // L2. open field: the distant mob is always visible, and must never disappear
        FakeWorld l2 = flat();
        list.add(new Scenario("lontano (60-80), campo aperto, mucca che cammina", l2,
                new Path(walk, -20, 64, 0, 20, 64, 0), new Path(0.15, 20, 64, 70, -20, 64, 70), 0.9, 1.4,
                new double[]{0, 0, 1}));
        // L3. far and below: zombie in a cave 60 blocks away, 12 below
        FakeWorld l3 = flat();
        l3.box(40, 50, -2, 80, 52, 2, SightModel.AIR);
        list.add(new Scenario("lontano (60), caverna 12 sotto, zombie nella galleria", l3,
                new Path(walk, -5, 64, 0, 5, 64, 0), new Path(0.15, 75, 50, 0, 45, 50, 0), 0.6, 1.95,
                new double[]{1, 0, 0}));
        return list;
    }

    static void game() {
        System.out.println();
        System.out.printf("%-62s %8s %8s %10s%n", "scenario", "visible", "late", "hidden");
        System.out.printf("%-62s %8s %8s %10s%n", "", "(ticks)", "appear.", "when not");
        System.out.printf("%-62s %8s %8s %10s%n", "", "", "(ticks)", "seen");
        int pop = 0;
        for (Scenario s : scenarios()) {
            Result r = simulate(s, true);
            pop += r.popTicks;
            System.out.printf("%-62s %8d %8d %9s%n", s.name, r.visibleTicks, r.popTicks,
                    r.invisibleTicks == 0 ? "-" : String.format("%.0f%%", 100.0 * r.hiddenWhileInvisible / r.invisibleTicks));
            if (s.name.startsWith("vetrata")) {
                expect("glass wall with a wall behind: the mob stays hidden (before it was visible to ESP)",
                        r.visibleTicks == 0 && r.hiddenWhileInvisible >= r.invisibleTicks - GRACE_TICKS - NET_TICKS
                                - 30, r.hiddenWhileInvisible + "/" + r.invisibleTicks);
            }
            if (s.name.startsWith("terza persona")) {
                Result off = simulate(s, false);
                expect("F5: with thirdPerson off the mob would appear late", off.popTicks > 0,
                        off.popTicks + " ticks");
            }
            if (s.name.startsWith("caverna") && !s.name.contains("buco")) {
                expect("cave: the mob is never visible and stays hidden",
                        r.visibleTicks == 0 && r.hiddenWhileInvisible >= r.invisibleTicks - GRACE_TICKS - NET_TICKS
                                - 30, r.hiddenWhileInvisible + "/" + r.invisibleTicks);
            }
            if (s.name.startsWith("sottoterra in galleria")) {
                expect("underground: the mob on the surface is never visible and stays hidden",
                        r.visibleTicks == 0 && r.hiddenWhileInvisible >= r.invisibleTicks - GRACE_TICKS - NET_TICKS
                                - 30, r.hiddenWhileInvisible + "/" + r.invisibleTicks);
            }
            if (s.name.startsWith("sottoterra con un pozzo")) {
                expect("shaft upward: visible from the shaft, hidden elsewhere", r.visibleTicks > 0
                        && r.hiddenWhileInvisible > r.invisibleTicks / 2, r.visibleTicks + " / " + r.invisibleTicks);
            }
            if (s.name.startsWith("lontano (70)")) {
                expect("far behind the hill: hidden when not seen, visible at the sides",
                        r.visibleTicks > 0 && r.hiddenWhileInvisible > r.invisibleTicks / 2,
                        r.visibleTicks + " / " + r.hiddenWhileInvisible + "/" + r.invisibleTicks);
            }
            if (s.name.startsWith("lontano (60-80)")) {
                expect("far in open field: always visible, never hidden", r.invisibleTicks == 0 && r.popTicks == 0,
                        r.visibleTicks + " visible");
            }
            if (s.name.startsWith("lontano (60), caverna")) {
                expect("far and in a cave: never visible and hidden",
                        r.visibleTicks == 0 && r.hiddenWhileInvisible >= r.invisibleTicks - GRACE_TICKS - NET_TICKS
                                - 30, r.hiddenWhileInvisible + "/" + r.invisibleTicks);
            }
            if (s.name.contains("buco nel pavimento")) {
                expect("hole in the floor: visible through the hole, hidden elsewhere", r.visibleTicks > 0
                        && r.hiddenWhileInvisible > r.invisibleTicks / 2, r.visibleTicks + " / " + r.invisibleTicks);
            }
            if (s.name.startsWith("bosco")) {
                expect("forest: visible through a few leaves, but not always (not behind canopies and trunks)",
                        r.visibleTicks > 0 && r.invisibleTicks > 0, r.visibleTicks + " / " + r.invisibleTicks);
            }
        }
        expect("in every scenario: no mob appears late", pop == 0, pop + " ticks");
    }

    // =====================================================================
    //  4. random test: players and mobs wandering around in random worlds
    // =====================================================================

    static void randomGames() {
        Random r = new Random(11);
        int pop = 0;
        int visible = 0;
        int invisible = 0;
        int hidden = 0;
        int games = 0;
        long rays = 0;
        double nearest = Double.MAX_VALUE;
        for (int i = 0; i < 400; i++) {
            FakeWorld w = flat();
            // random walls, pillars and houses
            for (int k = 0; k < 25; k++) {
                int x = r.nextInt(50) - 25;
                int z = r.nextInt(50) - 25;
                int sx = 1 + r.nextInt(6);
                int sz = 1 + r.nextInt(6);
                int h = 1 + r.nextInt(4);
                byte kind = r.nextInt(8) == 0 ? SightModel.LEAVES : r.nextInt(10) == 0 ? SightModel.SEE
                        : SightModel.OPAQUE;
                w.box(x, 64, z, x + sx - 1, 64 + h - 1, z + sz - 1, kind);
            }
            double speedP = r.nextBoolean() ? 0.2159 : 0.2806;
            Path p = new Path(speedP, r.nextInt(40) - 20 + 0.5, 64, r.nextInt(40) - 20 + 0.5,
                    r.nextInt(40) - 20 + 0.5, 64, r.nextInt(40) - 20 + 0.5,
                    r.nextInt(40) - 20 + 0.5, 64, r.nextInt(40) - 20 + 0.5);
            Path m = new Path(r.nextDouble() * 0.3, r.nextInt(40) - 20 + 0.5, 64, r.nextInt(40) - 20 + 0.5,
                    r.nextInt(40) - 20 + 0.5, 64, r.nextInt(40) - 20 + 0.5);
            // anyone walking inside a wall does not count: the paths are cleared
            clearPath(w, p, 3);
            clearPath(w, m, 3);
            double[] size = r.nextInt(3) == 0 ? new double[]{0.4, 0.7} : r.nextInt(2) == 0
                    ? new double[]{1.4, 1.6} : new double[]{0.6, 1.95};
            Scenario s = new Scenario("case " + i + " v=" + String.format("%.2f", m.speed) + " p=" + speedP
                    + " size=" + size[0], w, p, m, size[0], size[1], null);
            Result res = simulate(s, true);
            games++;
            pop += res.popTicks;
            visible += res.visibleTicks;
            invisible += res.invisibleTicks;
            hidden += res.hiddenWhileInvisible;
            rays += res.rays;
            nearest = Math.min(nearest, res.nearestPop);
        }
        // What remains is only someone who changes direction abruptly while a narrow opening
        // lines up: the client gets the mob 1 tick (50 ms) later. Never up close.
        expect("400 random games: late appearances < 1 per 10 000 ticks, never within 12 blocks",
                pop * 10_000L < visible && nearest > 12.0,
                pop + " ticks of " + visible + " in sight" + (pop > 0 ? String.format(", the closest at %.0f blocks",
                        nearest) : ""));
        System.out.printf("       hidden when not seen: %.0f%% of the ticks; blocks crossed per check: %d%n",
                100.0 * hidden / Math.max(1, invisible), rays / Math.max(1, (visible + invisible) / STAGGER));
    }

    /** Removes the blocks from the path (height h) so player and mob do not walk inside walls. */
    static void clearPath(FakeWorld w, Path p, int h) {
        for (int i = 1; i < p.points.size(); i++) {
            double[] a = p.points.get(i - 1);
            double[] b = p.points.get(i);
            double d = Path.dist(a, b);
            int n = (int) Math.ceil(d / 0.2);
            for (int k = 0; k <= n; k++) {
                double t = n == 0 ? 0 : k / (double) n;
                double x = a[0] + (b[0] - a[0]) * t;
                double z = a[2] + (b[2] - a[2]) * t;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int y = 64; y < 64 + h; y++) {
                            w.kinds.remove(FakeWorld.key(floor(x + dx * 0.8), y, floor(z + dz * 0.8)));
                        }
                    }
                }
            }
        }
    }

    /**
     * 0.12.1: "hidden up close, not at 200 blocks". How far the anti-ESP checks, compared with the
     * Paper and Spigot tracker rule (ChunkMap.TrackedEntity.updatePlayer): an entity is sent if
     * dx*dx + dz*dz &lt;= min(tracking distance, view distance * 16)^2, at ANY height.
     * Before, the anti-ESP used the 3D distance from the eyes, a cube around the eyes and one chunk less: mobs
     * in far and deep caves, and players between 112 and 128 blocks, were sent without ever being hidden.
     */
    static void trackingRange() {
        System.out.println();
        int view = 8;
        double eyeX = 0.3, eyeY = 81.62, eyeZ = -0.4; // standing at y 80
        double oldCap = Math.max(32.0, (view - 1) * 16.0);
        double newCap = Math.max(32.0, view * 16.0);
        double oldSearch = Math.max(64.0, Math.min(128, oldCap) + 2.0);
        double newSearch = Math.max(64.0, Math.min(128, newCap) + 2.0);
        org.bukkit.util.BoundingBox box = dev.prisma.ac.esp.VisibilityService.trackingBox(eyeX, eyeZ, newSearch,
                -64, 320);
        Random rnd = new Random(42);
        int sent = 0;
        int newMissed = 0;
        int oldMissed = 0;
        int deepOld = 0;
        for (int i = 0; i < 20000; i++) {
            boolean player = i % 4 == 0;
            int tracking = player ? 128 : 96;
            double x = eyeX + (rnd.nextDouble() * 2 - 1) * 140;
            double z = eyeZ + (rnd.nextDouble() * 2 - 1) * 140;
            double y = -60 + rnd.nextDouble() * 370;
            double flat = Math.hypot(x - eyeX, z - eyeZ);
            boolean server = flat <= Math.min(tracking, view * 16.0);
            if (!server) {
                continue;
            }
            sent++;
            double newRange = Math.max(player ? 64.0 : 48.0, Math.min(tracking, newCap) + 2.0);
            boolean now = box.contains(x, y, z)
                    && dev.prisma.ac.esp.VisibilityService.trackedDistance(eyeX, eyeZ, x, z) <= newRange;
            double oldRange = Math.max(player ? 64.0 : 48.0, Math.min(tracking, oldCap) + 2.0);
            double d3 = Math.sqrt((x - eyeX) * (x - eyeX) + (y - eyeY) * (y - eyeY) + (z - eyeZ) * (z - eyeZ));
            boolean before = Math.abs(x - eyeX) <= oldSearch && Math.abs(y - eyeY) <= oldSearch
                    && Math.abs(z - eyeZ) <= oldSearch && d3 <= oldRange;
            if (!now) {
                newMissed++;
            }
            if (!before) {
                oldMissed++;
                if (Math.abs(y - eyeY) > 40) {
                    deepOld++;
                }
            }
        }
        expect("range: every entity the server sends is checked (in plan, at every height)",
                newMissed == 0, newMissed + "/" + sent + " missed");
        expect("range: the old rule (3D, cube, one chunk less) let some through",
                oldMissed > sent / 10, oldMissed + "/" + sent + ", " + deepOld + " more than 40 blocks above or below");
        // the cases of whoever wrote "at 200 blocks the ESP sees them": 90 horizontally and 60 below, deep under the feet
        double[][] cases = {{90, 20, 0}, {0, -50, 30}, {70, -55, 60}};
        for (double[] c : cases) {
            double flat = dev.prisma.ac.esp.VisibilityService.trackedDistance(eyeX, eyeZ, c[0], c[2]);
            expect(String.format("range: mob at %.0f in plan and y %.0f checked", flat, c[1]),
                    box.contains(c[0], c[1], c[2]) && flat <= 98.0, null);
        }
    }

    public static void main(String[] args) {
        trackingRange();
        rays();
        dda();
        game();
        randomGames();
        System.out.println(failures == 0 ? "ANTI-ESP: ALL TESTS PASSED" : "ANTI-ESP: " + failures + " ERRORS");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
