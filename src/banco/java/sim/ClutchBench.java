package sim;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * 0.12.1: saves from falls (MLG) for bancoFisica, judged by {@code clutch}.
 *
 * <p>The physics is vanilla: the player walks down a staircase of platforms 16 blocks long, 5 to 60 blocks apart
 * (some landings on slabs), with a water bucket in the main hand, and saves every fall. The bench places no water:
 * up to the landing tick the motion is the same, and the check reads only the fall, the view and the clicks. Hands
 * (skilled ones too) must stay at 0 on every check, every module must be caught in every run.
 */
final class ClutchBench {

    private static final int FALLS = 8;
    private static final int LENGTH = 16;
    private static final int TICKS = 110 * FALLS + 60;
    private static final double EYE = 1.62;
    private static final double REACH = 4.5;
    private static final int[] DROPS = {5, 8, 12, 15, 20, 25, 30, 40, 45, 60};

    private ClutchBench() {
    }

    /** The staircase: platform k spans x 16k..16k+15 and z -3..3, with its top at tops[k]. */
    static final class Course {
        final World world = new World();
        final double[] tops = new double[FALLS + 1];

        Course(long seed) {
            Random r = new Random(seed * 7919L + 67L);
            int[] drops = DROPS.clone();
            for (int k = drops.length - 1; k > 0; k--) {
                int j = r.nextInt(k + 1);
                int t = drops[k];
                drops[k] = drops[j];
                drops[j] = t;
            }
            int base = 64;
            for (int k = 0; k < FALLS; k++) {
                base += drops[k];
            }
            for (int k = 0; k <= FALLS; k++) {
                boolean slab = k > 0 && r.nextInt(3) == 0;
                for (int x = LENGTH * k; x < LENGTH * k + LENGTH; x++) {
                    for (int z = -3; z <= 3; z++) {
                        if (slab) {
                            world.slab(x, base, z);
                        } else {
                            world.block(x, base, z, "STONE");
                        }
                    }
                }
                tops[k] = base + (slab ? 0.5 : 1.0);
                if (k < FALLS) {
                    base -= drops[k];
                }
            }
        }
    }

    /** Who saves: the keys, the click and the pitch of tick i, from the client after tick i - 1. */
    private abstract static class Saver implements IntFunction<Client.Input> {
        final Client[] cl = new Client[1];
        final Course course;
        final Random rnd;
        /** the pitch of each tick (NaN: the player's own view) and the clicks */
        final float[] plan = new float[TICKS + 64];
        final boolean[] clicks = new boolean[TICKS + 64];
        /** the view moves with the plan (a hand) or stays where it was (a module's rotation of its own) */
        final boolean follows;
        final float low;
        final float high;
        final double drift;
        /** the platform under the player, or the one the fall started from */
        int plat;
        boolean wasGround = true;
        /** the first air tick of the fall in progress, or -1 */
        int air = -1;
        int landedAt = -1;
        /** the landing predicted when the fall started, or -1 */
        int expectedLanding = -1;
        int restUntil;
        /** the player's own view */
        float base;
        float pitch;

        Saver(Course course, long seed, boolean follows, float low, float high, double drift) {
            this.course = course;
            this.rnd = new Random(seed * 104729L + 67L);
            this.follows = follows;
            this.low = low;
            this.high = high;
            this.drift = drift;
            Arrays.fill(plan, Float.NaN);
            base = low + rnd.nextFloat() * (high - low);
        }

        /** The top of the platform the fall in progress lands on. */
        double floor() {
            return course.tops[Math.min(plat + 1, FALLS)];
        }

        Float pitchOf(int i) {
            return pitch;
        }

        @Override
        public Client.Input apply(int i) {
            Client c = cl[0];
            Client.Input in = Client.Input.of(1, 0, false, false);
            if (i < 3) {
                // the first tick starts with no vertical speed, so it ends without touching the floor
                wasGround = true;
                in.forward = 0;
                pitch = base;
                return in;
            }
            if (c.onGround && !wasGround && air >= 0) {
                landedAt = i - 1;
                if (expectedLanding >= 0 && landedAt != expectedLanding) {
                    throw new IllegalStateException("landing expected at tick " + expectedLanding
                            + ", happened at " + landedAt);
                }
                expectedLanding = -1;
                plat++;
                air = -1;
                restUntil = i + 8 + rnd.nextInt(8);
            }
            boolean left = !c.onGround && wasGround;
            wasGround = c.onGround;
            if (left) {
                if (plat >= FALLS) {
                    throw new IllegalStateException("fall past the last platform");
                }
                air = i - 1;
                left(i, c);
            }
            if (i < restUntil || plat >= FALLS) {
                in.forward = 0;
            }
            tick(i, c);
            if (Float.isNaN(plan[i])) {
                base = (float) Math.max(low, Math.min(high, base + rnd.nextGaussian() * drift));
                pitch = base;
            } else {
                pitch = Math.max(-90f, Math.min(90f, plan[i]));
                if (follows) {
                    base = pitch;
                }
            }
            in.click = clicks[i];
            return in;
        }

        /** The player left the edge in tick i - 1 (the client is after it). */
        void left(int i, Client c) {
        }

        /** Every tick, after the edge and the landing. */
        void tick(int i, Client c) {
        }

        /**
         * {first useful tick, landing tick} of the fall in progress, from the client after tick i - 1: a click in
         * tick j happens at the position after tick j - 1, in reach with the eyes at most 4.5 above the floor.
         */
        int[] predict(Client c, int i) {
            double top = floor();
            double y = c.y;
            double v = c.vy;
            int first = -1;
            for (int j = i; j < i + 400; j++) {
                if (first < 0 && y + EYE - top <= REACH) {
                    first = j;
                }
                y += v;
                if (y <= top + 1.0e-9) {
                    return new int[]{first < 0 ? j : first, j};
                }
                v = (v - 0.08) * 0.98;
            }
            throw new IllegalStateException("endless fall");
        }

        /** From {@code from} at tick a to {@code to} at tick b, with a bell-shaped speed (a hand). */
        void bell(int a, int b, float from, float to) {
            for (int t = a; t <= b; t++) {
                double s = b == a ? 1.0 : (t - a) / (double) (b - a);
                plan[t] = (float) (from + (to - from) * s * s * (3.0 - 2.0 * s));
            }
        }

        /** Holds the view near {@code at} from tick a to b (a hand trembles a little). */
        void hold(int a, int b, float at) {
            for (int t = a; t <= b; t++) {
                plan[t] = (float) Math.min(90.0, at + rnd.nextGaussian() * 0.3);
            }
        }

        /** A module's rotation overlapping another: the lower view wins. */
        void put(int t, float v) {
            plan[t] = Float.isNaN(plan[t]) ? v : Math.max(plan[t], v);
        }

        int gauss(double mean, double sigma) {
            return (int) Math.max(0, Math.round(mean + rnd.nextGaussian() * sigma));
        }
    }

    /**
     * By hand. 0: the view down over 3-10 ticks with a bell-shaped speed, a click every 4 ticks; 1: the same with
     * one click; 2: the skilled one, the view down right after the edge, one click in the first useful tick and the
     * pickup in the tick after the landing; 3: a flick in two ticks that stays on the floor; 4: a flick in two ticks
     * and straight back up, the pickup later. The view stays down until the pickup, then goes up slowly.
     */
    private static final class Hand extends Saver {
        final int style;

        Hand(Course course, long seed, int style) {
            super(course, seed, true, 0f, 40f, 0.4);
            this.style = style;
        }

        @Override
        void left(int i, Client c) {
            int[] fl = predict(c, i);
            int f = fl[0];
            int l = fl[1];
            expectedLanding = l;
            float from = base;
            float down = 82f + rnd.nextFloat() * 8f;
            int click;
            int pickup;
            if (style <= 1) {
                int d = 3 + rnd.nextInt(8);
                click = f + Math.min(l - f, gauss(1.5, 1.2));
                int arrive = Math.max(i + 1, click - rnd.nextInt(3));
                bell(Math.max(i, arrive - d), arrive, from, down);
                if (style == 0) {
                    // a click every 4 ticks from about when the view is down, one of them in the useful window: the
                    // first one after the landing picks the water up
                    int k = click;
                    while (k - 4 >= Math.max(i + 1, arrive - 2)) {
                        k -= 4;
                    }
                    for (; k <= l; k += 4) {
                        clicks[k] = true;
                    }
                    pickup = k;
                } else {
                    clicks[click] = true;
                    pickup = l + Math.max(1, gauss(2.5, 1.0));
                }
                hold(arrive + 1, pickup, down);
            } else if (style == 2) {
                int d = Math.max(1, Math.min(4 + rnd.nextInt(5), f - i));
                bell(i, i + d, from, down);
                click = f;
                pickup = l + 1;
                hold(i + d + 1, pickup, down);
                clicks[click] = true;
            } else {
                click = f + Math.min(l - f, gauss(1.5, 1.2));
                plan[click - 1] = from + (down - from) * (0.45f + 0.2f * rnd.nextFloat());
                plan[click] = down;
                clicks[click] = true;
                if (style == 3) {
                    pickup = l + Math.max(1, gauss(2.0, 1.0));
                    hold(click + 1, pickup, down);
                } else {
                    float up = (float) Math.max(0.0, Math.min(down - 32.0, 30.0 + rnd.nextGaussian() * 8.0));
                    plan[click + 1] = down - (down - up) * (0.55f + 0.2f * rnd.nextFloat());
                    plan[click + 2] = up;
                    pickup = l + 3 + rnd.nextInt(3);
                    int again = Math.max(click + 2, pickup - 3 - rnd.nextInt(4));
                    hold(click + 3, again, up);
                    bell(again, pickup, up, 82f + rnd.nextFloat() * 8f);
                }
            }
            clicks[pickup] = true;
            bell(pickup, pickup + 5 + rnd.nextInt(8), plan[pickup], low + rnd.nextFloat() * (high - low));
        }
    }

    /**
     * The module: a rotation of its own (the player's view does not move), one click when the floor is in reach,
     * the pickup in the tick after the landing. 0: 90 for one tick in the first useful tick; 1: the rotation in two
     * ticks (half way, 90, half way); 2: a random delay of 0-1 ticks; 3: a delay of 0-2 ticks and no pickup.
     */
    private static final class Module extends Saver {
        final int style;
        int savedAt = -1;
        int wait = -1;

        Module(Course course, long seed, int style) {
            super(course, seed, false, 0f, 25f, 0.25);
            this.style = style;
        }

        float half() {
            return (base + 90f) / 2f;
        }

        @Override
        void left(int i, Client c) {
            savedAt = -1;
            wait = -1;
        }

        @Override
        void tick(int i, Client c) {
            if (i == landedAt + 1 && savedAt >= 0) {
                savedAt = -1;
                if (style != 3) {
                    put(i, 90f);
                    clicks[i] = true;
                    if (style == 1) {
                        put(i + 1, half());
                    }
                }
                return;
            }
            if (air < 0) {
                return;
            }
            double top = floor();
            boolean landsNow = c.y + c.vy <= top + 1.0e-9;
            boolean reach = c.y + EYE - top <= REACH;
            if (savedAt < 0 && reach) {
                if (wait < 0) {
                    wait = style == 2 ? rnd.nextInt(2) : style == 3 ? rnd.nextInt(3) : 0;
                }
                if (wait == 0 || landsNow) {
                    put(i, 90f);
                    clicks[i] = true;
                    savedAt = i;
                    if (style == 1) {
                        put(i + 1, half());
                    }
                } else {
                    wait--;
                }
            } else if (savedAt < 0 && style == 1 && c.y + c.vy + EYE - top <= REACH) {
                put(i, half());
            }
            if (style == 1 && savedAt >= 0 && landsNow) {
                put(i, half());
            }
        }
    }

    private interface Maker {
        Saver make(Course course, long seed);
    }

    /** kind 0 = by hand (must stay at 0), 1 = a module (caught in every run), 2 = a known limit (reported only) */
    private record Profile(String name, int kind, Maker make) {
    }

    private static List<Profile> profiles() {
        List<Profile> list = new ArrayList<>();
        list.add(new Profile("by hand: view down in 3-10 ticks, click every 4 ticks", 0, (c, s) -> new Hand(c, s, 0)));
        list.add(new Profile("by hand: view down in 3-10 ticks, one click", 0, (c, s) -> new Hand(c, s, 1)));
        list.add(new Profile("by hand, skilled: down at once, first tick, pickup", 0, (c, s) -> new Hand(c, s, 2)));
        list.add(new Profile("by hand: snap in 2 ticks, stays down", 0, (c, s) -> new Hand(c, s, 3)));
        list.add(new Profile("by hand: snap in 2 ticks and back", 0, (c, s) -> new Hand(c, s, 4)));
        list.add(new Profile("AutoMLG: 1 tick, first useful tick, pickup", 1, (c, s) -> new Module(c, s, 0)));
        list.add(new Profile("AutoMLG: rotation in 2 ticks", 1, (c, s) -> new Module(c, s, 1)));
        list.add(new Profile("AutoMLG: random delay of 0-1 ticks", 1, (c, s) -> new Module(c, s, 2)));
        list.add(new Profile("AutoMLG without pickup, delay 0-2 (limit)", 2, (c, s) -> new Module(c, s, 3)));
        return list;
    }

    /** The MLG section of bancoFisica: {flags on the saves by hand, modules not caught in every run}. */
    static int[] run(Bench.Net[] nets, int seeds) {
        Bench.Net[] all = Arrays.copyOf(nets, nets.length + 1);
        all[nets.length] = new Bench.Net("ping 250ms", 250, 30, 0, 0);
        System.out.println();
        System.out.println("MLG (clutch; the physics is vanilla; " + FALLS + " falls of 5-60 blocks per game, "
                + all.length * seeds + " games)");
        List<int[]> events = java.util.Collections.synchronizedList(new ArrayList<>());
        dev.prisma.ac.check.movement.ClutchCheck.testEvents = events::add;
        int falseFlags = 0;
        int missed = 0;
        try {
            for (Profile pr : profiles()) {
                Map<String, Integer> merged = new TreeMap<>();
                int runs = 0;
                int caught = 0;
                int judged = 0;
                int firstMin = Integer.MAX_VALUE;
                int firstMax = 0;
                int[] signs = new int[6];
                for (Bench.Net net : all) {
                    for (long seed = 1; seed <= seeds; seed++) {
                        events.clear();
                        Course course = new Course(seed * 31L + net.name.hashCode());
                        Saver s = pr.make().make(course, seed);
                        Bench.Result r = Bench.run(course.world, 8.5, course.tops[0], 0.5, TICKS, s, t -> -90f, null,
                                net, true, seed, c -> {
                                    c.vanilla = true;
                                    s.cl[0] = c;
                                }, (ctx, t) -> ctx.heldItemType = "WATER_BUCKET", null, s::pitchOf);
                        if (s.plat != FALLS) {
                            throw new IllegalStateException(pr.name() + ": " + s.plat + " falls out of " + FALLS);
                        }
                        r.flags.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                        runs++;
                        int n = 0;
                        int at = -1;
                        synchronized (events) {
                            for (int[] e : events) {
                                n++;
                                for (int k = 0; k < signs.length; k++) {
                                    signs[k] += e[k];
                                }
                                if (e[8] == 1 && at < 0) {
                                    at = n;
                                }
                            }
                        }
                        judged += n;
                        if (at > 0) {
                            caught++;
                            firstMin = Math.min(firstMin, at);
                            firstMax = Math.max(firstMax, at);
                        }
                    }
                }
                int clutch = merged.getOrDefault("clutch", 0);
                Map<String, Integer> others = new TreeMap<>(merged);
                others.remove("clutch");
                int otherFlags = others.values().stream().mapToInt(Integer::intValue).sum();
                String verdict;
                if (pr.kind() == 0) {
                    verdict = clutch == 0 ? "clean" : "FALSE(" + clutch + ")";
                    falseFlags += clutch + otherFlags;
                } else if (pr.kind() == 1) {
                    verdict = caught == runs ? "CAUGHT(" + clutch + ")" : "MISSED(" + (runs - caught) + "/" + runs + ")";
                    if (caught < runs) {
                        missed++;
                    }
                } else {
                    verdict = caught > 0 ? "caught " + caught + "/" + runs : "not caught";
                }
                System.out.printf("%-50s clutch: %-12s others: %s%n", pr.name(), verdict,
                        others.isEmpty() ? "-" : others);
                System.out.printf("      saves judged %d/%d, robotic %d (snap %d, back %d, one click %d,"
                                + " first tick %d, pickup %d)%s%n", judged, runs * FALLS, signs[0], signs[1],
                        signs[2], signs[3], signs[4], signs[5], caught == 0 ? "" : ", flag at save "
                                + (firstMin == firstMax ? "" + firstMin : firstMin + "-" + firstMax) + " in " + caught
                                + "/" + runs + " games");
            }
        } finally {
            dev.prisma.ac.check.movement.ClutchCheck.testEvents = null;
        }
        return new int[]{falseFlags, missed};
    }
}
