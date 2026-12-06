package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/** Legit scenarios (must stay clean) and cheat scenarios (must be caught). */
public final class Scenarios {

    static final Bench.Net PERFECT = new Bench.Net("perfetta", 40, 0, 0, 0);
    static final Bench.Net JITTER = new Bench.Net("jitter 0-90ms", 40, 90, 0, 0);
    static final Bench.Net STALLS = new Bench.Net("jitter+blocchi 250ms", 60, 60, 37, 250);
    static final Bench.Net TERRIBLE = new Bench.Net("terrible network 150+150, stalls 600ms", 150, 150, 23, 600);

    interface Maker {
        Bench.Result run(Bench.Net net, boolean tickEnd, long seed);
    }

    static final class Case {
        final String name;
        final boolean cheat;
        final String expected;
        final Maker maker;

        Case(String name, boolean cheat, String expected, Maker maker) {
            this.name = name;
            this.cheat = cheat;
            this.expected = expected;
            this.maker = maker;
        }
    }

    static World flat() {
        return new World().floor(-40, 200, -40, 40, 63, "STONE");
    }

    static IntFunction<Client.Input> constant(float f, float s, boolean jump, boolean sprint) {
        return i -> Client.Input.of(f, s, jump, sprint);
    }

    /** 0.12: ten platforms, 4 blocks long, each {@code drop} blocks lower (walking towards +x, yaw -90). */
    static World ledges(int drop) {
        World w = new World();
        for (int k = 0; k < 10; k++) {
            w.floor(k * 4, k * 4 + 3, -3, 3, 100 - drop * k, "STONE");
        }
        w.floor(40, 80, -3, 3, 100 - drop * 10, "STONE");
        return w;
    }

    /**
     * 0.12.1: frozen lake (from the video: false fly and simulation flags jumping from the ice into the water with
     * lag). Ice at y 63, water below down to the bottom at 57, a 6-wide hole every 16 blocks (heading towards +x,
     * yaw -90).
     */
    static World frozenLake() {
        World w = new World();
        w.floor(-10, 300, -6, 6, 57, "STONE");
        w.water(-10, 300, 58, 62, -6, 6);
        for (int x = -10; x <= 300; x++) {
            if (x >= 8 && (x - 8) % 16 < 6) {
                w.water(x, x, 63, 63, -6, 6);
            } else {
                w.floor(x, x, -6, 6, 63, "ICE");
            }
        }
        return w;
    }

    /** 0.12.1: the server main thread stalled for 0.8-1.2 s every 3 s (no world samples in the meantime). */
    static Bench.Result withServerStalls(java.util.function.Supplier<Bench.Result> run) {
        long[][] stalls = new long[20][];
        for (int i = 0; i < stalls.length; i++) {
            stalls[i] = new long[]{1500L + i * 3000L, 800L + (i % 3) * 200L};
        }
        Bench.SERVER_STALLS = stalls;
        try {
            return run.get();
        } finally {
            Bench.SERVER_STALLS = new long[0][];
        }
    }

    public static List<Case> cases() {
        List<Case> list = new ArrayList<>();
        // 0.12.1: in the water of the holes in the ice, with the network stalls increasing
        list.add(new Case("frozen lake: in the holes, under the ice and out", false, null, (net, te, seed) -> {
            Client[] ref = new Client[1];
            return Bench.run(frozenLake(), 0.5, 64, 0.5, 1200,
                    i -> Client.Input.of(1, 0, ref[0] != null && ref[0].waterTicks > 30, false),
                    i -> -90f, null, net, te, seed, c -> ref[0] = c, null);
        }));
        list.add(new Case("frozen lake: sprint jumps in the holes", false, null, (net, te, seed) ->
                Bench.run(frozenLake(), 0.5, 64, 0.5, 1200, constant(1, 0, true, true),
                        i -> -90f, null, net, te, seed, null, null)));
        // 0.12.1: the same with the SERVER freezing (main thread stalled for 0.8-1.2 s, as when someone joins)
        list.add(new Case("frozen lake: server stalled every 3 s", false, null, (net, te, seed) ->
                withServerStalls(() -> Bench.run(frozenLake(), 0.5, 64, 0.5, 1200, constant(1, 0, true, true),
                        i -> -90f, null, net, te, seed, null, null))));
        list.add(new Case("sprint and jumps, server stalled every 3 s", false, null, (net, te, seed) ->
                withServerStalls(() -> Bench.run(flat(), 0.5, 64, 0.5, 1200, constant(1, 0, true, true),
                        null, null, net, te, seed, null, null))));

        // ------------------------------ LEGIT ------------------------------
        list.add(new Case("walking", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, false), null, null, net, te, seed, null, null)));
        list.add(new Case("sprint", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, true), null, null, net, te, seed, null, null)));
        list.add(new Case("sprinting bunny hop (jump held)", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 600, constant(1, 0, true, true), null, null, net, te, seed, null, null)));
        list.add(new Case("bunny hop with strafe and mouse", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 600,
                        i -> Client.Input.of(1, (i / 25) % 2 == 0 ? 1 : -1, true, true),
                        i -> (float) (Math.sin(i / 9.0) * 35.0), null, net, te, seed, null, null)));
        list.add(new Case("repeated standing jumps", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 400, constant(0, 0, true, false), null, null, net, te, seed, null, null)));
        list.add(new Case("fall from 30 blocks", false, null, (net, te, seed) -> {
            World w = flat();
            w.floor(-2, 2, -2, 2, 93, "STONE");
            return Bench.run(w, 0.5, 94, 0.5, 200,
                    i -> Client.Input.of(i < 12 ? 1 : 0, 0, false, false), null, null, net, te, seed, null, null);
        }));
        // 0.12: repeated falls by honest players (fastfall must not flag)
        list.add(new Case("nine falls of 6 blocks running", false, null, (net, te, seed) ->
                Bench.run(ledges(6), 0.5, 101, 0.5, 260, constant(1, 0, false, true), i -> -90f, null, net, te, seed,
                        null, null)));
        list.add(new Case("nine falls of 3 blocks walking", false, null, (net, te, seed) ->
                Bench.run(ledges(3), 0.5, 101, 0.5, 260, constant(1, 0, false, false), i -> -90f, null, net, te, seed,
                        null, null)));
        list.add(new Case("nine falls of 1 block running and jumping", false, null, (net, te, seed) ->
                Bench.run(ledges(1), 0.5, 101, 0.5, 260, constant(1, 0, true, true), i -> -90f, null, net, te, seed,
                        null, null)));
        list.add(new Case("block staircase jumping (sprint)", false, null, (net, te, seed) -> {
            World w = flat();
            for (int k = 0; k < 30; k++) {
                for (int h = 0; h <= k; h++) {
                    w.floor(4 + k, 4 + k, -3, 3, 64 + h, "STONE");
                }
            }
            return Bench.run(w, 0.5, 64, 0.5, 400, constant(1, 0, true, true),
                    i -> -90f, null, net, te, seed, null, null);
        }));
        list.add(new Case("slab stairs (step 0.5)", false, null, (net, te, seed) -> {
            World w = flat();
            for (int k = 0; k < 40; k++) {
                int yy = 64 + k / 2;
                if (k % 2 == 0) {
                    for (int zz = -3; zz <= 3; zz++) {
                        w.slab(4 + k, yy, zz);
                    }
                } else {
                    w.floor(4 + k, 4 + k, -3, 3, yy, "STONE");
                }
                for (int below = 64; below < yy; below++) {
                    w.floor(4 + k, 4 + k, -3, 3, below, "STONE");
                }
            }
            return Bench.run(w, 0.5, 64, 0.5, 400, constant(1, 0, false, true),
                    i -> -90f, null, net, te, seed, null, null);
        }));
        list.add(new Case("tunnel 2 high (head hitter)", false, null, (net, te, seed) -> {
            World w = flat();
            w.floor(-40, 200, -3, 3, 66, "STONE");
            return Bench.run(w, 0.5, 64, 0.5, 500, constant(1, 0, true, true), null, null, net, te, seed, null, null);
        }));
        list.add(new Case("ceiling at 3 blocks (head bumps)", false, null, (net, te, seed) -> {
            World w = flat();
            w.floor(-40, 200, -3, 3, 67, "STONE");
            return Bench.run(w, 0.5, 64, 0.5, 500, constant(1, 0, true, true), null, null, net, te, seed, null, null);
        }));
        list.add(new Case("down the terraces (1-block jumps)", false, null, (net, te, seed) -> {
            World w = new World();
            for (int k = 0; k < 40; k++) {
                w.floor(k * 3, k * 3 + 2, -3, 3, 100 - k, "STONE");
            }
            return Bench.run(w, 0.5, 101, 0.5, 500, constant(1, 0, false, true),
                    i -> -90f, null, net, te, seed, null, null);
        }));
        list.add(new Case("ice sprint + jumps", false, null, (net, te, seed) -> {
            World w = new World().floor(-40, 300, -40, 40, 63, "PACKED_ICE");
            return Bench.run(w, 0.5, 64, 0.5, 500, i -> Client.Input.of(1, 0, i > 100, true),
                    null, null, net, te, seed, null, null);
        }));
        list.add(new Case("carpet on ice", false, null, (net, te, seed) -> {
            World w = new World().floor(-40, 300, -40, 40, 62, "PACKED_ICE");
            for (int xx = -40; xx <= 300; xx++) {
                for (int zz = -40; zz <= 40; zz++) {
                    w.carpet(xx, 63, zz);
                }
            }
            return Bench.run(w, 0.5, 63.0625, 0.5, 300, constant(1, 0, false, true),
                    null, null, net, te, seed, null, null);
        }));
        list.add(new Case("into a wall and away (collisions)", false, null, (net, te, seed) -> {
            World w = flat();
            for (int yy = 64; yy < 70; yy++) {
                w.floor(-40, 200, 3, 3, yy, "STONE");
            }
            return Bench.run(w, 0.5, 64, 0.5, 400,
                    i -> Client.Input.of(1, 0, i % 40 > 30, true),
                    i -> (float) ((i / 20) % 2 == 0 ? 30f : 150f), null, net, te, seed, null, null);
        }));
        list.add(new Case("pearls/food in the air (duplicate)", false, null, (net, te, seed) -> {
            IntFunction<Client.Input> in = i -> {
                Client.Input x = Client.Input.of(1, 0, true, true);
                x.item = false;
                return x;
            };
            // the item use: the duplicate with the changed rotation
            IntFunction<Client.Input> withItem = i -> {
                Client.Input x = in.apply(i);
                x.item = i % 7 == 3;
                return x;
            };
            return Bench.run(flat(), 0.5, 64, 0.5, 500, withItem,
                    i -> (float) (i * 3.0), null, net, te, seed, null, null);
        }));
        list.add(new Case("Jump Boost II", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 400, constant(1, 0, true, true), null, null, net, te, seed,
                        c -> c.jumpPower = 0.42 + 0.2, (ctx, t) -> ctx.jumpBoostAmplifier = 2)));
        list.add(new Case("Speed II", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 400, constant(1, 0, true, true), null, null, net, te, seed,
                        c -> c.speedAttr = 0.1 * 1.4, (ctx, t) -> ctx.attrSpeed = 0.1 * 1.4)));
        list.add(new Case("crouching on the edge", false, null, (net, te, seed) -> {
            IntFunction<Client.Input> in = i -> {
                Client.Input x = Client.Input.of(i % 60 < 30 ? 1 : -1, 0, false, false);
                x.sneak = true;
                return x;
            };
            return Bench.run(flat(), 0.5, 64, 0.5, 300, in, null, null, net, te, seed, null, null);
        }));

        list.add(new Case("elytra: dives, climbs, turns, rockets", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 160, 0.5, 700, i -> Client.Input.of(0, 0, i == 2, false),
                        i -> (float) (i * 0.7 + Math.sin(i / 23.0) * 40.0), null, net, te, seed, null, null,
                        (c, i) -> {
                            if (i == 6) {
                                c.gliding = true;
                            }
                            if (i == 250 || i == 480) {
                                c.fireworkTicks = 32;
                            }
                        },
                        i -> (float) (Math.sin(i / 31.0) * 35.0 + 5.0))));

        list.add(new Case("jumps against rows of slabs (step during the jump)", false, null, (net, te, seed) -> {
            World w = flat();
            for (int k = 0; k < 12; k++) {
                int xx = 5 + k * 6;
                for (int zz = -3; zz <= 3; zz++) {
                    w.slab(xx, 64, zz);
                    w.slab(xx + 1, 64, zz);
                }
            }
            return Bench.run(w, 0.5, 64, 0.5, 500, i -> Client.Input.of(1, 0, i % 9 < 2, true),
                    i -> -90f, null, net, te, seed, null, null);
        }));
        list.add(new Case("bunny hop with 180 degree turns", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 600, constant(1, 0, true, true),
                        i -> (float) ((i / 30) % 2 == 0 ? 0.0 : 180.0), null, net, te, seed, null, null)));
        list.add(new Case("very fast mouse in the air (legit strafe)", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 600,
                        i -> Client.Input.of(1, (i / 4) % 2 == 0 ? 1 : -1, true, true),
                        i -> (float) (Math.sin(i / 3.0) * 70.0), null, net, te, seed, null, null)));
        list.add(new Case("sprint, releases forward, resumes", false, null, (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 400,
                        i -> Client.Input.of(i % 40 < 30 ? 1 : 0, i % 40 < 30 ? 0 : 1, i % 17 == 0, true),
                        null, null, net, te, seed, null, null)));
        list.add(new Case("elytra into a wall", false, null, (net, te, seed) -> {
            World w = flat();
            for (int yy = 64; yy < 200; yy++) {
                w.floor(-20, 20, 30, 30, yy, "STONE");
            }
            return Bench.run(w, 0.5, 150, 0.5, 400, i -> Client.Input.of(0, 0, i == 2, false),
                    i -> (float) (i < 120 ? 0.0 : 40.0), null, net, te, seed, null, null,
                    (c, i) -> {
                        if (i == 6) {
                            c.gliding = true;
                        }
                        if (i == 40) {
                            c.fireworkTicks = 30;
                        }
                    },
                    i -> 0f);
        }));

        // ------------------------------ CHEAT ------------------------------
        list.add(new Case("ELYTRA FLY (still in the air)", true, "elytra", (net, te, seed) ->
                Bench.run(flat(), 0.5, 160, 0.5, 400, i -> Client.Input.of(0, 0, i == 2, false),
                        i -> 30f,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 60 && c.gliding) {
                                    c.y -= c.vy;
                                    c.vy = 0;
                                }
                            }
                        }, net, te, seed, null, null,
                        (c, i) -> {
                            if (i == 6) {
                                c.gliding = true;
                            }
                        },
                        i -> 0f)));
        list.add(new Case("ELYTRA BOOST (no rockets)", true, "elytra", (net, te, seed) ->
                Bench.run(flat(), 0.5, 200, 0.5, 400, i -> Client.Input.of(0, 0, i == 2, false),
                        i -> 30f,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 60 && c.gliding) {
                                    double[] l = c.look();
                                    c.x += l[0] * 0.08;
                                    c.y += l[1] * 0.08;
                                    c.z += l[2] * 0.08;
                                    c.vx += l[0] * 0.08;
                                    c.vy += l[1] * 0.08;
                                    c.vz += l[2] * 0.08;
                                }
                            }
                        }, net, te, seed, null, null,
                        (c, i) -> {
                            if (i == 6) {
                                c.gliding = true;
                            }
                        },
                        i -> -5f)));
        list.add(new Case("FLY hover", true, "fly", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 20 && i < 30) {
                                    c.y += 0.3;
                                    c.onGround = false;
                                }
                                if (i >= 30) {
                                    c.vy = 0;
                                    c.onGround = false;
                                }
                            }
                        }, net, te, seed, null, null)));
        // 0.12.1: the same above the frozen lake with holes (the nearby water must not cover it up)
        list.add(new Case("FLY hover above the frozen lake", true, "fly", (net, te, seed) ->
                Bench.run(frozenLake(), 0.5, 64, 0.5, 600, constant(1, 0, false, false), i -> -90f,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 20 && i < 30) {
                                    c.y += 0.3;
                                    c.onGround = false;
                                }
                                if (i >= 30) {
                                    c.vy = 0;
                                    c.onGround = false;
                                }
                            }
                        }, net, te, seed, null, null)));
        list.add(new Case("FLY hover above the lake, server stalled every 3 s", true, "fly", (net, te, seed) ->
                withServerStalls(() -> Bench.run(frozenLake(), 0.5, 64, 0.5, 600, constant(1, 0, false, false), i -> -90f,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 20 && i < 30) {
                                    c.y += 0.3;
                                    c.onGround = false;
                                }
                                if (i >= 30) {
                                    c.vy = 0;
                                    c.onGround = false;
                                }
                            }
                        }, net, te, seed, null, null))));
        list.add(new Case("FLY with fake ground (NoFall/spoof)", true, "fly", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 20 && i < 26) {
                                    c.y += 0.4;
                                }
                                if (i >= 20) {
                                    c.vy = 0;
                                }
                            }

                            public boolean spoofGround(Client c, int i) {
                                return true;
                            }
                        }, net, te, seed, null, null)));
        list.add(new Case("SPEED +30%", true, "prediction", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, true), null,
                        new Bench.Cheat() {
                            double px = Double.NaN;
                            double pz;

                            public void apply(Client c, Client.Input in, int i) {
                                if (!Double.isNaN(px)) {
                                    double dx = c.x - px;
                                    double dz = c.z - pz;
                                    c.x += dx * 0.3;
                                    c.z += dz * 0.3;
                                }
                                px = c.x;
                                pz = c.z;
                            }
                        }, net, te, seed, null, null)));
        list.add(new Case("HIGH JUMP (0.6)", true, "highjump", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, true, true), null, null, net, te, seed,
                        c -> c.jumpPower = 0.6, null)));
        list.add(new Case("LONG JUMP (+0.6 at the jump)", true, "longjump", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, true, true), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (c.jumpedThisTick) {
                                    double rad = Math.toRadians(c.yaw);
                                    c.x += -Math.sin(rad) * 0.6;
                                    c.z += Math.cos(rad) * 0.6;
                                    c.vx += -Math.sin(rad) * 0.6;
                                    c.vz += Math.cos(rad) * 0.6;
                                }
                            }
                        }, net, te, seed, null, null)));
        list.add(new Case("STEP 1.5", true, "step", (net, te, seed) -> {
            World w = flat();
            for (int k = 0; k < 20; k++) {
                w.floor(6 + k * 4, 200, -3, 3, 64 + k, "STONE");
            }
            return Bench.run(w, 0.5, 64, 0.5, 300, constant(1, 0, false, true), i -> -90f, null, net, te, seed,
                    c -> c.stepHeight = 1.5, null);
        }));
        list.add(new Case("STRAFE (momentum turned in the air)", true, "strafe", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 500,
                        i -> Client.Input.of(1, (i / 6) % 2 == 0 ? 1 : -1, true, true),
                        null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (!c.onGround) {
                                    double speed = Math.hypot(c.vx, c.vz);
                                    double rad = Math.toRadians(c.yaw);
                                    double fw = in.forward;
                                    double st = in.strafe;
                                    double len = Math.hypot(fw, st);
                                    fw /= len;
                                    st /= len;
                                    double dx = st * Math.cos(rad) - fw * Math.sin(rad);
                                    double dz = fw * Math.cos(rad) + st * Math.sin(rad);
                                    double px = c.vx;
                                    double pz = c.vz;
                                    c.vx = dx * speed;
                                    c.vz = dz * speed;
                                    // this tick's movement follows the new direction
                                    c.x += (c.vx - px) / 0.91;
                                    c.z += (c.vz - pz) / 0.91;
                                }
                            }
                        }, net, te, seed, null, null)));
        list.add(new Case("REVERSE STEP", true, "step", (net, te, seed) -> {
            World w = new World();
            for (int k = 0; k < 40; k++) {
                w.floor(k * 3, k * 3 + 2, -3, 3, 100 - k, "STONE");
            }
            return Bench.run(w, 0.5, 101, 0.5, 400, constant(1, 0, false, true), i -> -90f,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            if (!c.onGround && c.vy < 0) {
                                // drops straight down to the block below
                                double drop = c.world.clip(c.box(c.x, c.y, c.z), 1, -3.0);
                                c.y += drop;
                                if (drop > -3.0) {
                                    c.onGround = true;
                                    c.vy = 0;
                                }
                            }
                        }
                    }, net, te, seed, null, null);
        }));

        // ---- 0.12: the other movement hacks from the list (coverage check) ----
        // GLIDE: in the air the vertical velocity never goes below -0.05 (slow fall)
        list.add(new Case("GLIDE (slow fall at -0.05)", true, "fly|simulation", (net, te, seed) -> {
            World w = flat();
            w.floor(-2, 2, -2, 2, 93, "STONE");
            return Bench.run(w, 0.5, 94, 0.5, 300,
                    i -> Client.Input.of(i < 14 ? 1 : 0, 0, false, false), null,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            if (i > 20 && !c.onGround && c.vy < -0.05) {
                                c.vy = -0.05;
                                c.y += 0.05 + (c.y - c.y); // the position follows the replaced velocity
                            }
                        }
                    }, net, te, seed, null, null);
        }));
        // FASTFALL: falls twice as much as gravity allows
        list.add(new Case("FASTFALL (gravity x2)", true, "simulation|step|fly", (net, te, seed) -> {
            World w = flat();
            w.floor(-2, 2, -2, 2, 93, "STONE");
            return Bench.run(w, 0.5, 94, 0.5, 300,
                    i -> Client.Input.of(i < 14 ? 1 : 0, 0, false, false), null,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            if (i > 20 && !c.onGround && c.vy < 0) {
                                double drop = c.world.clip(c.box(c.x, c.y, c.z), 1, c.vy);
                                c.y += drop;
                                c.vy *= 1.9;
                            }
                        }
                    }, net, te, seed, null, null);
        }));
        // FASTFALL the way clients do it: during the fall the vertical velocity
        // is set to a fixed value (-1.0 and -0.6), and on the next tick the client moves by that amount.
        // One velocity jump per fall: the fastfall check sums them over 5 minutes.
        for (double speed : new double[]{1.0, 0.6}) {
            list.add(new Case("FASTFALL (motionY = -" + speed + ", 9 falls of 6 blocks)", true, "fastfall",
                    (net, te, seed) -> Bench.run(ledges(6), 0.5, 101, 0.5, 260, constant(1, 0, false, true),
                            i -> -90f,
                            new Bench.Cheat() {
                                public void apply(Client c, Client.Input in, int i) {
                                    if (!c.onGround && c.vy > -speed) {
                                        c.vy = -speed;
                                    }
                                }
                            }, net, te, seed, null, null)));
        }
        // Spaced-out FASTFALL: one fall every ~10 seconds (the simulation buffer drains between one and the next)
        list.add(new Case("FASTFALL (motionY = -1.0, one fall every 10 s)", true, "fastfall", (net, te, seed) -> {
            World w = new World();
            for (int k = 0; k < 6; k++) {
                w.floor(k * 60, k * 60 + 59, -3, 3, 100 - 6 * k, "STONE");
            }
            return Bench.run(w, 0.5, 101, 0.5, 1300, constant(1, 0, false, true), i -> -90f,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            if (!c.onGround && c.vy > -1.0) {
                                c.vy = -1.0;
                            }
                        }
                    }, net, te, seed, null, null);
        }));
        // NOFALL / GROUND SPOOF: claims "on ground" for the whole fall
        list.add(new Case("NOFALL (dichiara terra in caduta)", true, "nofall|fly|simulation", (net, te, seed) -> {
            World w = flat();
            w.floor(-2, 2, -2, 2, 93, "STONE");
            return Bench.run(w, 0.5, 94, 0.5, 300,
                    i -> Client.Input.of(i < 14 ? 1 : 0, 0, false, false), null,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                        }

                        public boolean spoofGround(Client c, int i) {
                            return true;
                        }
                    }, net, te, seed, null, null);
        }));
        // the same fake ground over a fall that ends on top of a scaffolding tower
        list.add(new Case("NOFALL landing on scaffolding", true, "nofall|fly|simulation", (net, te, seed) -> {
            World w = flat();
            for (int yy = 64; yy <= 73; yy++) {
                w.scaffold(0, yy, 0, false);
            }
            return Bench.run(w, 0.5, 94, 0.5, 300, constant(0, 0, false, false), null,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                        }

                        public boolean spoofGround(Client c, int i) {
                            return true;
                        }
                    }, net, te, seed, null, null);
        }));
        // TOWER: repeated jump in mid-air every 3 ticks (the module places below and climbs back up)
        list.add(new Case("TOWER (rises 0.42 every 3 ticks in the air)", true, "fly|simulation|highjump", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(0, 0, true, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i > 10 && i % 3 == 0) {
                                    c.vy = 0.42;
                                    c.onGround = false;
                                }
                            }
                        }, net, te, seed, null, null)));
        // SPIDER: climbs 0.25 per tick against a wall (no ladder)
        list.add(new Case("SPIDER (tall wall, climbs 0.25 per tick)", true, "fly|simulation|prediction", (net, te, seed) -> {
            World w = flat();
            for (int y = 64; y <= 120; y++) {
                w.floor(4, 6, -3, 3, y, "STONE");
            }
            return Bench.run(w, 0.5, 64, 0.5, 260, constant(1, 0, false, true), i -> -90f,
                    new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            if (c.horizontalCollision) {
                                c.y += 0.25;
                                c.vy = 0;
                                c.onGround = false;
                            }
                        }
                    }, net, te, seed, null, null);
        }));
        // VCLIP: every 40 ticks the packet rises by 6 blocks (vertical teleport)
        list.add(new Case("VCLIP (+6 blocks in one packet)", true, "fly|step|simulation|highjump", (net, te, seed) ->
                Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i % 40 == 20) {
                                    c.y += 6.0;
                                    c.vy = 0;
                                }
                            }
                        }, net, te, seed, null, null)));
        // TELEPORT / HCLIP: every 30 ticks the packet jumps 8 blocks forward
        list.add(new Case("TELEPORT (HClip +8 blocks in one packet)", true, "prediction|simulation|speed",
                (net, te, seed) ->
                        Bench.run(flat(), 0.5, 64, 0.5, 300, constant(1, 0, false, true), null,
                                new Bench.Cheat() {
                                    public void apply(Client c, Client.Input in, int i) {
                                        if (i % 30 == 15) {
                                            double rad = Math.toRadians(c.yaw);
                                            c.x += -Math.sin(rad) * 8.0;
                                            c.z += Math.cos(rad) * 8.0;
                                        }
                                    }
                                }, net, te, seed, null, null)));
        return list;
    }

    public static void main(String[] args) {
        Bench.Net[] nets = {PERFECT, JITTER, STALLS, TERRIBLE};
        int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        // 0.12: optional second argument = only the scenarios whose name contains it, with all flags
        String only = args.length > 1 ? args[1].toUpperCase(java.util.Locale.ROOT) : null;
        boolean[] modes = {true, false};
        int legitFlags = 0;
        int cheatMisses = 0;
        StringBuilder report = new StringBuilder();
        for (Case c : cases()) {
            if (only != null && !c.name.toUpperCase(java.util.Locale.ROOT).contains(only)) {
                continue;
            }
            StringBuilder row = new StringBuilder(String.format("%-40s", c.name));
            for (boolean te : modes) {
                for (Bench.Net net : nets) {
                    int total = 0;
                    Map<String, Integer> merged = new java.util.TreeMap<>();
                    List<String> msgs = new ArrayList<>();
                    for (long seed = 1; seed <= seeds; seed++) {
                        Bench.Result r = c.maker.run(net, te, seed);
                        total += r.total();
                        r.flags.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                        if (msgs.size() < 4) {
                            msgs.addAll(r.messages.subList(0, Math.min(2, r.messages.size())));
                        }
                    }
                    if (only != null) {
                        System.out.println("   " + (te ? "1.21.2+ " : "legacy  ") + net.name + " -> " + merged);
                    }
                    if (c.cheat) {
                        // 0.12: several expected checks ("a|b"): one is enough
                        int hit = 0;
                        for (String name : c.expected.split("\\|")) {
                            hit += merged.getOrDefault(name, 0);
                        }
                        row.append(String.format(" | %s%s:%s", te ? "T" : "L", net.name.substring(0, 3),
                                hit > 0 ? "CAUGHT(" + hit + ")" : "MISSED"));
                        if (hit == 0) {
                            cheatMisses++;
                            report.append("MISSED ").append(c.name).append(" [").append(te ? "1.21.2+" : "legacy")
                                    .append(", ").append(net.name).append("] others=").append(merged).append('\n');
                        }
                    } else {
                        row.append(String.format(" | %s%s:%d", te ? "T" : "L", net.name.substring(0, 3), total));
                        if (total > 0) {
                            legitFlags += total;
                            report.append("FALSE POSITIVE ").append(c.name).append(" [").append(te ? "1.21.2+" : "legacy")
                                    .append(", ").append(net.name).append("] ").append(merged).append('\n');
                            for (String m : msgs) {
                                report.append("    ").append(m).append('\n');
                            }
                        }
                    }
                }
            }
            System.out.println(row);
        }
        System.out.println();
        System.out.println(report);
        System.out.println("TOTAL false positives: " + legitFlags + "   cheats missed: " + cheatMisses);
        System.exit(legitFlags + cheatMisses == 0 ? 0 : 1);
    }
}
