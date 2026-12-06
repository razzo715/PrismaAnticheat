package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * 0.12.1: bench for the exact engine (bancoFisica).
 *
 * The client is the faithful vanilla one (1.21.11, {@code Client.vanilla}): honest players must have an offset of
 * almost zero and no flags, cheats tuned to stay just below the old engine's maximums must be caught by
 * physics. For each case it also prints what the old checks see.
 */
public final class PhysicsBench {

    interface Run {
        Bench.Result run(Bench.Net net, long seed);
    }

    static final class Case {
        final String name;
        final boolean cheat;
        final Run run;
        /**
         * A known limit, reported only: printed with its verdict, not counted in the exit code.
         */
        final boolean limit;
        /**
         * an honest known limit held to the numbers it has today: at most these flags per check (summed
         * over the nets and seeds, physics 0), all on the first launch of a run. Over it, the excess counts as
         * honest flags. Null: not bounded.
         */
        Map<String, Integer> limitMax;
        /**
         * the check that must catch this cheat instead of physics (null: physics, riptidephysics
         * included). Its count gives the verdict and the missed cheats.
         */
        String catcher;

        Case(String name, boolean cheat, Run run) {
            this(name, cheat, false, run);
        }

        Case(String name, boolean cheat, boolean limit, Run run) {
            this.name = limit ? name + " [limite noto]" : name;
            this.cheat = cheat;
            this.limit = limit;
            this.run = run;
        }

        /** when this case is a known limit, the most it may give (see {@link #limitMax}). */
        Case bounded(Map<String, Integer> max) {
            limitMax = limit ? max : null;
            return this;
        }

        /** a cheat that {@code check} must catch instead of physics (see {@link #catcher}). */
        Case caughtBy(String check) {
            catcher = check;
            return this;
        }
    }

    /** Long floor towards +x (yaw -90): even the 600-tick bunny hop stays on it. */
    static World flat() {
        return new World().floor(-40, 420, -40, 40, 63, "STONE");
    }

    private static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                                   IntFunction<Float> yaws, Bench.Cheat cheat, Bench.Net net, long seed,
                                   java.util.function.Consumer<Client> extra) {
        return go(w, sx, sy, sz, ticks, in, yaws, cheat, net, seed, extra, null);
    }

    private static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                                   IntFunction<Float> yaws, Bench.Cheat cheat, Bench.Net net, long seed,
                                   java.util.function.Consumer<Client> extra,
                                   java.util.function.BiConsumer<dev.prisma.ac.data.MovementContext, Integer> server) {
        IntFunction<Float> look = yaws != null ? yaws : i -> -90f;
        return Bench.run(w, sx, sy, sz, ticks, in, look, cheat, net, true, seed, c -> {
            c.vanilla = true;
            if (extra != null) {
                extra.accept(c);
            }
        }, server);
    }

    /** {@link #go} with the pitch too (swimming follows the look). */
    private static Bench.Result swim(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                                     IntFunction<Float> yaws, IntFunction<Float> pitches, Bench.Cheat cheat,
                                     Bench.Net net, long seed, java.util.function.Consumer<Client> extra,
                                     java.util.function.BiConsumer<dev.prisma.ac.data.MovementContext, Integer> server) {
        IntFunction<Float> look = yaws != null ? yaws : i -> -90f;
        return Bench.run(w, sx, sy, sz, ticks, in, look, cheat, net, true, seed, c -> {
            c.vanilla = true;
            if (extra != null) {
                extra.accept(c);
            }
        }, server, null, pitches);
    }

    /** the yaw turning slowly from +x to -x and back ({@code period} ticks for half a turn and back). */
    private static IntFunction<Float> backForth(double period) {
        return i -> (float) (-90.0 + 90.0 * (1.0 - Math.cos(i * Math.PI * 2.0 / period)));
    }

    /** W+A with shift or the item in use (intermittently, like eating). */
    private static IntFunction<Client.Input> diagonal(boolean sneak, boolean item) {
        return i -> {
            Client.Input in = Client.Input.of(1, 1, false, false);
            in.sneak = sneak;
            in.item = item && i % 80 >= 20;
            return in;
        };
    }

    private static IntFunction<Client.Input> keys(float f, float s, boolean jump, boolean sprint) {
        return i -> Client.Input.of(f, s, jump, sprint);
    }

    static List<Case> cases() {
        List<Case> list = new ArrayList<>();
        // ------------------------------ HONEST ------------------------------
        list.add(new Case("camminata", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 300, keys(1, 0, false, false), null, null, net, seed, null)));
        list.add(new Case("sprint", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 300, keys(1, 0, false, true), null, null, net, seed, null)));
        list.add(new Case("diagonale W+A col mouse", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, keys(1, 1, false, true),
                        i -> (float) (-90.0 + Math.sin(i / 13.0) * 50.0), null, net, seed, null)));
        list.add(new Case("bunny hop sprintato", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, null, net, seed, null)));
        list.add(new Case("bunny hop con strafe e mouse", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, i -> Client.Input.of(1, (i / 25) % 2 == 0 ? 1 : -1, true, true),
                        i -> (float) (-90.0 + Math.sin(i / 9.0) * 35.0), null, net, seed, null)));
        list.add(new Case("salti da fermo", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, keys(0, 0, true, false), null, null, net, seed, null)));
        list.add(new Case("W-tap (sprint a scatti)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, i -> Client.Input.of(i % 14 < 10 ? 1 : 0, 0, false, true),
                        null, null, net, seed, null)));
        list.add(new Case("caduta da 30 blocchi", false, (net, seed) -> {
            World w = flat();
            w.floor(-2, 2, -2, 2, 93, "STONE");
            return go(w, 0.5, 94, 0.5, 200, i -> Client.Input.of(i < 12 ? 1 : 0, 0, false, false), null, null, net,
                    seed, null);
        }));
        list.add(new Case("scalinata saltando (sprint)", false, (net, seed) -> {
            World w = flat();
            for (int k = 0; k < 30; k++) {
                for (int h = 0; h <= k; h++) {
                    w.floor(4 + k, 4 + k, -3, 3, 64 + h, "STONE");
                }
            }
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, true, true), i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("scale in discesa camminando (scalini, soffitto basso)", false, (net, seed) ->
                go(stairsDown(), 0.5, 80, 0.5, 300, keys(1, 0, false, false), i -> -90f, null, net, seed, null)));
        list.add(new Case("scale in discesa correndo (scalini, soffitto basso)", false, (net, seed) ->
                go(stairsDown(), 0.5, 80, 0.5, 300, keys(1, 0, false, true), i -> -90f, null, net, seed, null)));
        list.add(new Case("scale in discesa saltando (scalini, soffitto basso)", false, (net, seed) ->
                go(stairsDown(), 0.5, 80, 0.5, 300, keys(1, 0, true, true), i -> -90f, null, net, seed, null)));
        // without the start-of-tick point the old engine flags (physics stays clean): walking fly 1,
        // sprinting fly and simulation 46 each, jumping 24 each, diagonally 26 each (on stairs 10 wide, so the player
        // does not leave them from the side); the low-ceiling ones above stay clean either way (a block over the head
        // relaxes the old checks)
        list.add(new Case("scale in discesa all'aperto camminando", false, (net, seed) ->
                go(stairsOpen(0, 1), 0.5, 80, 0.5, 260, keys(1, 0, false, false), i -> -90f, null, net, seed, null)));
        list.add(new Case("scale in discesa all'aperto correndo", false, (net, seed) ->
                go(stairsOpen(0, 1), 0.5, 80, 0.5, 260, keys(1, 0, false, true), i -> -90f, null, net, seed, null)));
        list.add(new Case("scale in discesa all'aperto saltando", false, (net, seed) ->
                go(stairsOpen(0, 1), 0.5, 80, 1.0, 260, keys(1, 0, true, true), i -> -90f, null, net, seed, null)));
        list.add(new Case("scale in discesa all'aperto in diagonale", false, (net, seed) ->
                go(stairsOpen(-4, 5), 0.5, 80, 1.0, 260, keys(1, 0, false, true), i -> -80f, null, net, seed, null)));
        list.add(new Case("scale di lastre (gradino 0.5)", false, (net, seed) -> {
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
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, false, true), i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("tappeti (gradino 1/16)", false, (net, seed) -> {
            World w = flat();
            for (int k = 0; k < 40; k += 3) {
                for (int zz = -3; zz <= 3; zz++) {
                    w.carpet(4 + k, 64, zz);
                }
            }
            return go(w, 0.5, 64, 0.5, 300, keys(1, 0, false, true), i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("tunnel alto 2 (head hitter)", false, (net, seed) -> {
            World w = flat();
            w.floor(-40, 200, -3, 3, 66, "STONE");
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, null);
        }));
        list.add(new Case("ghiaccio sprint + salti", false, (net, seed) -> {
            World w = new World().floor(-40, 300, -6, 6, 63, "ICE");
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("ghiaccio blu, sprint e curve", false, (net, seed) -> {
            World w = new World().floor(-200, 200, -200, 200, 63, "BLUE_ICE");
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, false, true), i -> (float) (i * 1.5), null, net, seed, null);
        }));
        list.add(new Case("accovacciato verso il bordo", false, (net, seed) -> {
            World w = new World();
            w.floor(-3, 3, -3, 3, 70, "STONE");
            w.floor(-40, 40, -40, 40, 60, "STONE");
            return go(w, 0.5, 71, 0.5, 300, i -> {
                Client.Input in = Client.Input.of(1, i % 60 < 30 ? 0 : 1, false, false);
                in.sneak = true;
                return in;
            }, i -> (float) (-90 + (i / 60) * 45), null, net, seed, null);
        }));
        list.add(new Case("staccionate (alte 1.5) da saltare", false, (net, seed) -> {
            World w = flat();
            for (int k = 6; k < 120; k += 9) {
                for (int zz = -3; zz <= 3; zz++) {
                    w.add(new World.Box(k + 0.375, 64, zz, k + 0.625, 65.5, zz + 1, "OAK_FENCE"));
                }
            }
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, true, true), i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("mangia camminando (oggetto in uso)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.item = i % 80 >= 20;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("diagonale W+A accovacciato", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 300, diagonal(true, false), null, null, net, seed, null)));
        list.add(new Case("diagonale W+A mangiando", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, diagonal(false, true), null, null, net, seed, null)));
        // 0.12.1: blocks the client changes before the server (ClientEdits). From the real server: whoever digs the block
        // under their feet falls into the hole while the server still has the block (free-fall offsets 0.08, 0.23,
        // 0.46, 0.77 and "unexpected jump" when leaving the hole)
        list.add(new Case("scava sotto i piedi, cade nel buco ed esce", false, (net, seed) -> {
            World w = flat();
            w.floor(-40, 420, -40, 40, 62, "STONE");
            return go(w, 0.5, 64, 0.5, 600, i -> {
                int k = i % 60;
                return k >= 40 && k < 52 ? Client.Input.of(1, 0, true, false) : Client.Input.of(0, 0, false, false);
            }, null, digUnderFeet(false), net, seed, null);
        }));
        // 0.12.1: the same, but the server does NOT break the block (Paper defers the break when the client finishes before
        // its own count; or a protected zone): on confirmation the block reappears and the client is back on top (the snap)
        list.add(new Case("scava sotto i piedi, il server rifiuta la rottura", false, (net, seed) -> {
            World w = flat();
            w.floor(-40, 420, -40, 40, 62, "STONE");
            return go(w, 0.5, 64, 0.5, 600, i -> {
                int k = i % 60;
                return k >= 40 && k < 52 ? Client.Input.of(1, 0, true, false) : Client.Input.of(0, 0, false, false);
            }, null, digUnderFeet(true), net, seed, null);
        }));
        list.add(new Case("pilastro (salta e piazza sotto i piedi)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, keys(0, 0, true, false), null, pillar(), net, seed, null)));
        list.add(new Case("oggetto di plugin (use_effects 0.5)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, diagonal(false, true), null, null, net, seed,
                        c -> c.useEffects = 0.5F, (ctx, t) -> ctx.useSpeeds = new float[]{0.2F, 0.5F})));

        // ------------------------- 0.12.1 PHASE 2: HONEST -------------------------
        list.add(new Case("acqua: dal fondo a galla col salto, poi esce sul bordo", false, (net, seed) ->
                go(pool(false), 2.5, 61, 0.5, 500, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), null, null,
                        net, seed, null)));
        list.add(new Case("acqua: cammina sul fondo", false, (net, seed) ->
                go(pool(false), 2.5, 61, 0.5, 400, keys(1, 0, false, false), null, null, net, seed, null)));
        list.add(new Case("acqua: su col salto e giu' con shift, a zig zag", false, (net, seed) ->
                go(pool(false), 2.5, 61, 0.5, 600, i -> {
                    Client.Input in = Client.Input.of(1, (i / 30) % 2 == 0 ? 1 : -1, (i / 50) % 2 == 0, false);
                    in.sneak = !in.jump && i % 7 < 3;
                    return in;
                }, i -> (float) (-90.0 + Math.sin(i / 17.0) * 40.0), null, net, seed, null)));
        list.add(new Case("acqua: tuffo da 6 blocchi", false, (net, seed) -> {
            World w = pool(false);
            w.floor(-1, 4, -1, 1, 67, "STONE");
            return go(w, 0.5, 68, 0.5, 300, i -> Client.Input.of(i < 15 ? 1 : 0, 0, i > 60, false), null, null, net,
                    seed, null);
        }));
        // under a ceiling 1.5 above the feet the client crouches by itself (Player.updatePlayerPose), with
        // the 1.5 box and the sneak speed also without shift. The engine took the 1.8 box from shift: with the head
        // already in the ceiling it predicted a swim (or a jump) up that the client could not make, "(descent)"
        list.add(new Case("acqua: salto tenuto in una galleria alta 2, accovacciato da solo (soffitto a 1.5)", false,
                (net, seed) -> go(floodedTunnel(), 10.5, 61.3, 0.5, 500,
                        i -> Client.Input.of((i / 60) % 3 == 1 ? 1 : 0, 0, (i < 300 || i >= 340) && i % 50 >= 4, false),
                        i -> (float) (-90.0 + Math.sin(i / 23.0) * 30.0), null, net, seed, c -> c.crouchPose = true)));
        list.add(new Case("galleria alta 1.5 fuori dall'acqua: entra con shift, lo lascia, cammina e salta", false,
                (net, seed) -> go(slabTunnel(), 0.5, 64, 0.5, 500, i -> {
                    Client.Input in = Client.Input.of(i % 120 < 100 ? 1 : 0, 0, i >= 160 && i % 40 < 6, false);
                    in.sneak = i < 140;
                    return in;
                }, null, null, net, seed, null)));
        // a boat floating on the water stops a player swimming up under it. The server looked for the
        // solid entities only up to 1.5 above the feet (the head is at 1.8) and for no ping after the sample: the
        // engine predicted the swim up, "(descent)"
        list.add(new Case("acqua: nuoto in su contro il fondo di una barca ferma, dentro e fuori", false,
                (net, seed) -> underBoat(net, seed, 10.5, 600, i -> {
                    int f = (i / 30) % 4 == 1 ? 1 : (i / 30) % 4 == 3 ? -1 : 0;
                    int s = (i / 40) % 4 == 1 ? 1 : (i / 40) % 4 == 3 ? -1 : 0;
                    Client.Input in = Client.Input.of(f, s, i % 60 < 45, false);
                    in.sneak = i % 60 >= 50;
                    return in;
                }, i -> (float) (-90.0 + Math.sin(i / 23.0) * 30.0), t -> 10.5, null)));
        list.add(new Case("acqua: una barca passa sopra mentre nuoto in su contro il fondo", false,
                (net, seed) -> underBoat(net, seed, 14.5, 720, i -> {
                    int phase = i % 120;
                    Client.Input in = Client.Input.of(0, 0, phase >= 50 && phase < 85, false);
                    in.sneak = phase >= 85 && phase < 110;
                    return in;
                }, null, t -> drifting(t, 0.175), null)));
        list.add(new Case("acqua: una barca veloce passa sopra mentre nuoto in su contro il fondo", false,
                (net, seed) -> underBoat(net, seed, 14.5, 720, i -> {
                    int phase = i % 120;
                    Client.Input in = Client.Input.of(0, 0, phase >= 20 && phase < 95, false);
                    in.sneak = phase >= 95 && phase < 115;
                    return in;
                }, null, t -> drifting(t, 0.4), null)));
        // swimming (the sprint with the eyes under water: the SWIMMING pose, the push toward the look, no
        // fluid gravity). Its start and end are the hard part: every case passes through them many times
        list.add(new Case("nuoto: sott'acqua con lo sprint, sguardo su e giu', avanti e indietro", false,
                (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 700, keys(1, 0, false, true), backForth(380),
                        i -> (float) (55.0 * Math.sin(i / 37.0)), null, net, seed, null, null)));
        list.add(new Case("nuoto: su verso la superficie guardando in alto, a galla, col salto a tratti", false,
                (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 600,
                        i -> Client.Input.of(1, 0, (i / 40) % 3 == 2, true), backForth(380),
                        i -> (float) (-35.0 + 15.0 * Math.sin(i / 23.0)), null, net, seed, null, null)));
        list.add(new Case("nuoto: lascia e riprende W (lo sprint si ferma e riparte), sguardo vicino al piano",
                false, (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 700,
                        i -> Client.Input.of(i % 90 < 70 ? 1 : 0, 0, false, true), backForth(380),
                        i -> (float) (-10.0 + 25.0 * Math.sin(i / 31.0)), null, net, seed, null, null)));
        list.add(new Case("nuoto: lascia W in fondo e a mezz'acqua, con shift a tratti", false,
                (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 700, i -> {
                    Client.Input in = Client.Input.of(i % 70 < 45 ? 1 : 0, 0, false, true);
                    in.sneak = i % 70 >= 55;
                    return in;
                }, backForth(380), i -> (float) (40.0 * Math.sin(i / 41.0)), null, net, seed, null, null)));
        list.add(new Case("nuoto: fino al bordo ed esce col salto, poi corre", false,
                (net, seed) -> swim(pool(false), 30.5, 61, 0.5, 300, i -> Client.Input.of(1, 0, i > 50, true), null,
                        i -> i < 50 ? -25f : -5f, null, net, seed, null, null)));
        list.add(new Case("nuoto: sprint col salto dalla riva in acqua, poi giu' sotto e nuota", false,
                (net, seed) -> swim(pool(false), 60.5, 64, 0.5, 400,
                        i -> Client.Input.of(1, 0, i % 20 == 0 && i < 100, true), i -> 90f,
                        i -> i < 70 ? 0f : 40f, null, net, seed, null, null)));
        list.add(new Case("nuoto: galleria d'acqua alta 1, lascia W a tratti", false,
                (net, seed) -> swim(swimTunnel(), 2.5, 61, 0.5, 450,
                        i -> Client.Input.of(i < 100 || i % 100 < 80 ? 1 : 0, 0, false, true), null,
                        i -> (float) (20.0 + 15.0 * Math.sin(i / 19.0)), null, net, seed, null, null)));
        list.add(new Case("acqua bassa (1 blocco): sprint premuto, cammina e salta", false,
                (net, seed) -> swim(shallowWater(), 0.5, 64, 0.5, 400,
                        i -> Client.Input.of(1, 0, i % 50 >= 40, true), null, i -> 0f, null, net, seed, null, null)));
        for (int lvl = 1; lvl <= 3; lvl++) {
            double eff = lvl / 3.0;
            list.add(new Case("nuoto: Depth Strider " + lvl + ", sul fondo e poi sprint", false,
                    (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 600,
                            i -> Client.Input.of(1, 0, i >= 400 && i % 60 < 20, i >= 150), backForth(300),
                            i -> (float) (20.0 * Math.sin(i / 29.0)), null, net, seed, c -> c.waterEfficiency = eff,
                            (ctx, t) -> {
                                ctx.attrWaterEffMin = eff;
                                ctx.attrWaterEffMax = eff;
                            })));
        }
        list.add(new Case("nuoto: Dolphin's Grace, sprint e senza", false,
                (net, seed) -> swim(pool(false), 2.5, 61, 0.5, 500,
                        i -> Client.Input.of(i % 120 < 100 ? 1 : 0, 0, false, i % 240 < 160), backForth(120),
                        i -> (float) (30.0 * Math.sin(i / 23.0)), null, net, seed, c -> c.dolphinsGrace = true,
                        (ctx, t) -> ctx.dolphinsGrace = true)));
        list.add(new Case("nuoto: sprint in su contro il fondo di una barca ferma", false,
                (net, seed) -> underBoat(net, seed, 10.5, 600,
                        i -> Client.Input.of((i / 30) % 4 == 1 ? 1 : 0, 0, i % 60 < 45, true),
                        i -> (float) (-90.0 + Math.sin(i / 23.0) * 30.0), t -> 10.5, null,
                        i -> (float) (-40.0 + 30.0 * Math.sin(i / 17.0)))));
        list.add(new Case("lava: a galla col salto e fuori sul bordo", false, (net, seed) ->
                go(pool(true), 2.5, 61, 0.5, 600, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), null, null,
                        net, seed, null)));
        // a strider on the lava pushes whoever swims up under it as soon as the head touches its bottom
        // (63.5, the feet 1.7 below). The server counted the pushing mobs only up to 1.5 above the feet: 0 pushers,
        // the push unexplained, "physics" horizontal 0.077-0.079 (29/11)
        list.add(new Case("lava: salgo col salto sotto uno strider fermo e ci nuoto contro", false,
                (net, seed) -> underStrider(net, seed, 11.9, 0.7, 600,
                        i -> Client.Input.of((i / 40) % 3 == 1 ? 0 : 1, 0, i % 80 < 60, false),
                        i -> (float) (-90.0 + Math.sin(i / 23.0) * 25.0), t -> 12.5, null)));
        list.add(new Case("lava: a galla col salto tenuto sotto uno strider fermo", false,
                (net, seed) -> underStrider(net, seed, 12.2, 0.4, 600,
                        i -> Client.Input.of((i / 50) % 2 == 1 ? 1 : 0, 0, true, false),
                        i -> (float) (-90.0 + Math.sin(i / 31.0) * 40.0), t -> 12.5, null)));
        list.add(new Case("lava: uno strider passa sopra mentre salgo col salto", false,
                (net, seed) -> underStrider(net, seed, 14.5, 0.5, 720,
                        i -> Client.Input.of(0, 0, i % 120 < 90, false), null, t -> drifting(t, 0.06), null)));
        // jump on every other tick: the player stays with the head just under the strider's bottom (feet near 61.8)
        list.add(new Case("lava: a mezz'acqua col salto a colpetti, uno strider passa sopra", false,
                (net, seed) -> underStrider(net, seed, 14.5, 0.5, 720,
                        i -> Client.Input.of(0, 0, i < 20 || i % 2 == 0, false), null, t -> drifting(t, 0.06), null)));
        list.add(new Case("lava: a mezz'acqua col salto a colpetti, uno strider va avanti e indietro sopra", false,
                (net, seed) -> underStrider(net, seed, 12.5, 0.7, 720,
                        i -> Client.Input.of(0, 0, i < 20 || i % 2 == 0, false),
                        i -> (float) (-90.0 + Math.sin(i / 31.0) * 40.0), t -> 12.5 + 1.5 * Math.sin(t / 60.0),
                        null)));
        list.add(new Case("scala a pioli: sale e scende sulla piattaforma", false, (net, seed) ->
                go(ladderWall(false), 1.5, 64, 0.5, 400, i -> Client.Input.of(1, 0, false, false), null, null, net,
                        seed, null)));
        list.add(new Case("scala a pioli: salita col salto, poi giu' lasciando i tasti", false, (net, seed) ->
                go(ladderWall(false), 1.5, 64, 0.5, 500, i -> i < 120 ? Client.Input.of(0, 0, true, false)
                        : i < 140 ? Client.Input.of(1, 0, false, false) : Client.Input.of(0, 0, false, false),
                        null, null, net, seed, null)));
        list.add(new Case("scala a pioli: ferma con shift a meta'", false, (net, seed) ->
                go(ladderWall(false), 1.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(i < 60 ? 1 : 0, 0, false, false);
                    in.sneak = i >= 60 && i % 80 < 60;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("rampicanti: salita contro il muro", false, (net, seed) ->
                go(ladderWall(true), 1.5, 64, 0.5, 400, keys(1, 0, false, false), null, null, net, seed, null)));
        // scaffolding in the exact engine (its shape depends on who touches it and on shift)
        list.add(new Case("impalcatura: torre su col salto, giu' con shift", false, (net, seed) ->
                go(scaffoldTower(71), 3.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(0, 0, i < 100, false);
                    in.sneak = i >= 140 && i < 260;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("impalcatura: ferma dentro la torre col mouse", false, (net, seed) ->
                go(scaffoldTower(71), 3.5, 68.4, 0.5, 300, keys(0, 0, false, false),
                        i -> (float) (-90.0 + Math.sin(i / 11.0) * 40.0), null, net, seed, null)));
        list.add(new Case("impalcatura: cammina in cima, si ferma, poi scende dal bordo", false, (net, seed) ->
                go(scaffoldPlatform(), 3.5, 65, 0.5, 300, i -> Client.Input.of(i < 25 || i >= 80 && i < 140 ? 1 : 0,
                        0, false, false), null, null, net, seed, null)));
        list.add(new Case("impalcatura: shift dalla cima, poi risale col salto", false, (net, seed) ->
                go(scaffoldPlatform(), 5.5, 65, 0.5, 300, i -> {
                    Client.Input in = Client.Input.of(0, 0, i >= 140 && i < 200, false);
                    in.sneak = i >= 40 && i < 90;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("impalcatura sospesa sopra la testa: passa sotto saltando", false, (net, seed) ->
                go(hangingScaffolds(66), 0.5, 64, 0.5, 300, keys(1, 0, true, true), null, null, net, seed, null)));
        list.add(new Case("impalcatura sospesa ad altezza testa: la attraversa", false, (net, seed) ->
                go(hangingScaffolds(65), 0.5, 64, 0.0, 300, keys(1, 0, false, false), null, null, net, seed, null)));
        list.add(new Case("impalcatura sospesa: sul fondo col salto, in cima, giu' e via", false, (net, seed) ->
                go(hangingScaffolds(65), 6.5, 64, 0.5, 320, i -> {
                    Client.Input in = Client.Input.of(i >= 230 && i < 280 ? -1 : 0, 0, i < 120, false);
                    in.sneak = i >= 160 && i < 220;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("impalcatura: salto da una torre all'altra, giu' con shift", false, (net, seed) ->
                go(scaffoldTowers(), 3.5, 68, 0.5, 240, i -> {
                    Client.Input in = Client.Input.of(i < 14 ? 1 : 0, 0, i < 3, true);
                    in.sneak = i >= 60 && i < 140;
                    return in;
                }, null, null, net, seed, null)));
        // crawling (the SWIMMING pose out of water): the server closes trapdoors over the head, then a
        // tunnel one block high, a ceiling of top trapdoors, a pit under the ceiling
        list.add(new Case("striscia: si chiude la botola, tunnel basso, esce in piedi", false, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 280, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, false), null,
                        null, net, seed, null)));
        list.add(new Case("striscia: corre sotto le botole che si chiudono, sprint tenuto", false, (net, seed) ->
                crawl(lowTunnel(1, 8), -6, -8.5, 260, keys(1, 0, false, true), null, null, net, seed, null)));
        list.add(new Case("striscia: gira col mouse e va di lato nella stanza bassa", false, (net, seed) ->
                crawl(lowTunnel(3, 8), 0, 0.5, 300, i -> Client.Input.of(i >= 40 ? 1 : 0,
                        i >= 100 && i % 50 < 20 ? 1 : 0, false, false),
                        i -> (float) (-90.0 + (i >= 60 ? Math.sin((i - 60) / 17.0) * 60.0 : 0.0)), null, net, seed,
                        null)));
        list.add(new Case("striscia: salta contro il soffitto del tunnel", false, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 280, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, i >= 50, false), null,
                        null, net, seed, null)));
        list.add(new Case("striscia: sotto le botole in alto (0,81), salta, esce", false, (net, seed) ->
                crawl(topTrapdoors(lowTunnel(1, 2), 3, 9), 0, 0.5, 300, i -> Client.Input.of(i >= 40 ? 1 : 0, 0,
                        i >= 90 && i < 200, false), null, null, net, seed, null)));
        list.add(new Case("striscia: con shift dentro e fuori dal tunnel", false, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 320, i -> {
                    Client.Input in = Client.Input.of(i >= 40 ? 1 : 0, 0, false, false);
                    in.sneak = i >= 30;
                    return in;
                }, null, null, net, seed, null)));
        list.add(new Case("striscia: avanti nel tunnel, ferma, poi torna fuori all'indietro", false, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 300, i -> Client.Input.of(i >= 40 && i < 120 ? 1 : i >= 150 ? -1 : 0, 0,
                        false, false), null, null, net, seed, null)));
        list.add(new Case("striscia: esce in una buca sotto il soffitto e cade", false, (net, seed) ->
                crawl(pitUnderCeiling(), 0, 0.5, 260, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, false), null,
                        null, net, seed, null)));
        list.add(new Case("ragnatele: corridoio camminando e saltando", false, (net, seed) -> {
            World w = flat();
            w.web(5, 60, 64, 65, -2, 2);
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, null);
        }));
        list.add(new Case("cespugli di bacche: attraversati", false, (net, seed) -> {
            World w = flat();
            w.special(5, 60, 64, 64, -2, 2, "SWEET_BERRY_BUSH");
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, true, true), null, null, net, seed, null);
        }));
        // the blow that kills. The dead body has no
        // keys and no block effects: it flies into the bushes with the knockback and is not stuck there. The respawn
        // brings back a living player at the spawn, and the bushes count again
        list.add(new Case("colpo mortale: il corpo vola nei cespugli di bacche, poi respawn", false, (net, seed) -> {
            World w = flat();
            w.special(6, 12, 64, 64, -2, 2, "SWEET_BERRY_BUSH");
            return withServer(List.of(Bench.ServerPacket.velocity(14, 0.52, 0.4, 0.04 * seed, true),
                    Bench.ServerPacket.respawn(60, 0.5, 64, 0.5)), () -> go(w, 0.5, 64, 0.5, 140,
                    i -> i >= 14 && i < 60 ? Client.Input.of(0, 0, false, false) : Client.Input.of(1, 0, false, true),
                    null, null, net, seed, null));
        }));
        // standing still the client sends no position (only the tick end), and the push is what makes it
        // move and send: the server gets several ticks in one movement, with the push in the last one. As on the
        // local server (13:49:10, not lethal): a player without keys hit again and again, each push 16-18 ticks after
        // the last one. It flies 9 ticks, slides 6, stops, and the next push comes 0-2 ticks later. The vanilla
        // knockback of a player at rest on the ground: 0.4 horizontal, 0.3608 up (half of the resting -0.0784, + 0.4)
        list.add(new Case("colpo da fermo dopo tick senza pacchetti", false, (net, seed) -> {
            List<Bench.ServerPacket> hits = new ArrayList<>();
            int tick = 20;
            for (int k = 0; k < 16; k++) {
                double angle = 0.7 * k + 0.3 * seed;
                hits.add(Bench.ServerPacket.velocity(tick, -0.4 * Math.sin(angle), 0.3608, 0.4 * Math.cos(angle),
                        false));
                tick += 16 + (k + (int) seed) % 3;
            }
            int ticks = tick + 30;
            return withServer(hits, () -> idle(() -> go(flat(), 0.5, 64, 0.5, ticks,
                    i -> Client.Input.of(0, 0, false, false), null, null, net, seed, null)));
        }));
        // killed while sprinting, then the respawn with sprint held: the new client player inherits "was
        // sprinting" and sends no START_SPRINTING, the new server player is not sprinting. Sprint jumps right after
        list.add(new Case("colpo mortale con lo scatto: salti subito dopo il respawn", false, (net, seed) ->
                withServer(List.of(Bench.ServerPacket.velocity(30, -0.45, 0.4, 0.1, true),
                        Bench.ServerPacket.respawn(70, 0.5, 64, 0.5)), () -> go(flat(), 0.5, 64, 0.5, 200,
                        i -> i >= 30 && i < 70 ? Client.Input.of(0, 0, false, false)
                                : Client.Input.of(1, 0, i >= 70 + seed, true), null, null, net, seed, null))));
        list.add(new Case("neve polverosa: dentro la buca e fuori", false, (net, seed) -> {
            World w = new World().floor(-40, 200, -40, 40, 60, "STONE");
            for (int yy = 61; yy <= 63; yy++) {
                w.floor(-40, 4, -40, 40, yy, "STONE");
                w.floor(40, 200, -40, 40, yy, "STONE");
            }
            w.special(5, 39, 61, 63, -40, 40, "POWDER_SNOW");
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, false, false), null, null, net, seed, null);
        }));
        // 0.12.1 (phase 2): from the real server (client without mods): small hops with jump held inside powder snow
        list.add(new Case("neve polverosa: saltelli dentro la buca, avanti e indietro", false, (net, seed) -> {
            World w = new World().floor(-40, 200, -40, 40, 60, "STONE");
            for (int yy = 61; yy <= 63; yy++) {
                w.floor(-40, 4, -40, 40, yy, "STONE");
                w.floor(40, 200, -40, 40, yy, "STONE");
            }
            w.special(5, 39, 61, 63, -40, 40, "POWDER_SNOW");
            return go(w, 0.5, 64, 0.5, 600, i -> Client.Input.of(i < 30 ? 1 : (i / 60) % 2 == 0 ? 1 : -1,
                    (i / 45) % 3 - 1, i > 30, false), i -> (float) (-90.0 + Math.sin(i / 23.0) * 30.0), null, net, seed,
                    null);
        }));
        // 0.12.1 (phase 2): freezing lowers the speed every tick (down to half); the client receives it from the
        // server one ping later and the server keeps the recent minimum and maximum (attrSpeedMin, attrSpeed)
        list.add(new Case("neve polverosa: congelamento (velocita' che cala, il client la vede dopo)", false,
                (net, seed) -> {
                    World w = new World().floor(-40, 200, -40, 40, 60, "STONE");
                    for (int yy = 61; yy <= 63; yy++) {
                        w.floor(-40, 4, -40, 40, yy, "STONE");
                        w.floor(40, 200, -40, 40, yy, "STONE");
                    }
                    w.special(5, 39, 61, 63, -40, 40, "POWDER_SNOW");
                    java.util.function.IntToDoubleFunction speed = k -> k < 40 ? 0.1
                            : 0.1 - 0.05 * Math.min(1.0, (k - 40) / 140.0);
                    return go(w, 0.5, 64, 0.5, 400, i -> Client.Input.of(i < 30 ? 1 : (i / 60) % 2 == 0 ? 1 : -1,
                            0, i > 30 && i % 50 < 25, false), null, new Bench.Cheat() {
                        public void apply(Client c, Client.Input in, int i) {
                            c.speedAttr = speed.applyAsDouble(i + 1 - 4);
                        }
                    }, net, seed, null, (ctx, tick) -> {
                        double max = 0.0;
                        double min = 1.0;
                        for (int k = tick - 8; k <= tick; k++) {
                            max = Math.max(max, speed.applyAsDouble(k));
                            min = Math.min(min, speed.applyAsDouble(k));
                        }
                        ctx.attrSpeed = max;
                        ctx.attrSpeedMin = min;
                    });
                }));
        // 0.12.1: powder snow traps (found with a Baritone test run): the server puts powder snow under the feet of
        // whoever runs, the client sees it one ping later and falls into it; after a while the snow turns into air
        list.add(new Case("neve polverosa: il server la mette sotto i piedi (prof. 1)", false,
                (net, seed) -> trap(net, seed, 1, false)));
        list.add(new Case("neve polverosa: il server la mette sotto i piedi (prof. 2, salto tenuto)", false,
                (net, seed) -> trap(net, seed, 2, true)));
        // 0.12.1: from a Baritone test run (Baritone idle at the bottom of the pit, jump held): in the snow the jump
        // lasts 6 ticks (the push resets every tick), then 4 ticks idle on the ground waiting for the delay to end:
        // idle = no position packet
        list.add(new Case("neve polverosa: fermo nella buca col salto tenuto (Baritone)", false,
                (net, seed) -> idle(() -> go(snowPit(), 7.5, 63, 0.5, 300, i -> Client.Input.of(0, 0, true, false),
                        null, null, net, seed, null))));
        list.add(new Case("neve polverosa: fermo nella buca, salto premuto e lasciato", false,
                (net, seed) -> idle(() -> go(snowPit(), 7.5, 63, 0.5, 300,
                        i -> Client.Input.of(0, 0, i % 9 != 4 && i % 13 != 7, false), null, null, net, seed, null))));
        // 0.12.1: from a Baritone test run (the engine trace under the flags): Baritone with jump held moves a
        // little every tick (position every tick), but for one tick it stays idle on the ground waiting for the end
        // of the delay: that tick has no packet and the next movement covers two. There the engine reset the delay
        // (key released in the idle ticks) and expected the jump one tick earlier: "unexpected jump"
        list.add(new Case("neve polverosa: salto tenuto, un tick fermo mentre aspetta (Baritone)", false,
                (net, seed) -> idle(() -> go(snowPit(), 7.5, 63, 0.5, 400,
                        i -> Client.Input.of(0, i % 10 == 8 ? 0 : (i / 4) % 2 == 0 ? 1 : -1, true, false),
                        null, null, net, seed, null))));
        list.add(new Case("neve polverosa: salto tenuto, tick fermi a caso mentre aspetta", false,
                (net, seed) -> idle(() -> go(snowPit(), 7.5, 63, 0.5, 400,
                        i -> Client.Input.of(0, (i * 7 + 3) % 11 < 2 ? 0 : (i / 4) % 2 == 0 ? 1 : -1, true, false),
                        null, null, net, seed, null))));
        list.add(new Case("neve polverosa: contro il bordo della buca col salto tenuto", false,
                (net, seed) -> idle(() -> go(snowPit(), 7.5, 63, 0.5, 300,
                        i -> Client.Input.of(i % 60 < 30 ? 1 : 0, 0, true, i % 60 < 30), null, null, net, seed, null))));
        list.add(new Case("miele: cammina e salta", false, (net, seed) -> {
            World w = new World().floor(-40, 4, -40, 40, 63, "STONE");
            for (int xx = 5; xx <= 200; xx++) {
                for (int zz = -4; zz <= 4; zz++) {
                    w.honey(xx, 63, zz);
                }
            }
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, null);
        }));
        list.add(new Case("miele: scivola giu' di fianco a una torre", false, (net, seed) -> {
            World w = flat();
            for (int yy = 64; yy <= 84; yy++) {
                w.honey(5, yy, 0);
            }
            return go(w, 4.76, 82, 0.5, 300, keys(1, 0, false, false), null, null, net, seed, null);
        }));
        list.add(new Case("slime: caduta da 7 blocchi e rimbalzi", false, (net, seed) -> {
            World w = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
            return go(w, 0.5, 71, 0.5, 300, keys(0, 0, false, false), null, null, net, seed, null);
        }));
        list.add(new Case("slime: cammina e salta", false, (net, seed) -> {
            World w = new World().floor(-40, 4, -40, 40, 63, "STONE");
            w.floor(5, 300, -6, 6, 63, "SLIME_BLOCK");
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, null);
        }));
        // 0.12.1 (phase 2): from the real server (15/10): climbing the ladder by jumping off the slime, physics gave
        // a climb/descent seesaw (the realignment added the offset even where the ladder rewrites the
        // velocity) and after a resync on the slime the "unexpected" jump (opposite bounce phase)
        list.add(new Case("slime: cammina senza saltare", false, (net, seed) -> {
            World w = new World().floor(-40, 300, -6, 6, 63, "SLIME_BLOCK");
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, false, false), null, null, net, seed, null);
        }));
        list.add(new Case("scala sopra lo slime: su col salto e giu' sullo slime", false, (net, seed) -> {
            World w = new World().floor(-20, 40, -10, 10, 63, "SLIME_BLOCK");
            for (int yy = 64; yy <= 73; yy++) {
                w.floor(3, 3, -2, 2, yy, "STONE");
                for (int zz = -2; zz <= 2; zz++) {
                    w.ladder(2, yy, zz, 'W');
                }
            }
            return go(w, 0.5, 64, 0.5, 600, i -> {
                int k = i % 120;
                return k < 20 ? Client.Input.of(1, 0, false, false) : k < 60 ? Client.Input.of(0, 0, true, false)
                        : k < 75 ? Client.Input.of(-1, 0, true, false) : Client.Input.of(0, 0, false, false);
            }, i -> -90f, null, net, seed, null);
        }));
        list.add(new Case("scala: salta via e ricade sullo slime sotto la scala", false, (net, seed) -> {
            World w = new World().floor(-20, 40, -10, 10, 63, "SLIME_BLOCK");
            for (int yy = 64; yy <= 73; yy++) {
                w.floor(3, 3, -2, 2, yy, "STONE");
                for (int zz = -2; zz <= 2; zz++) {
                    w.ladder(2, yy, zz, 'W');
                }
            }
            return go(w, 1.5, 64, 0.5, 600, i -> {
                int k = i % 150;
                return k < 70 ? Client.Input.of(1, 0, false, false) : k < 74 ? Client.Input.of(-1, 0, true, false)
                        : k < 80 ? Client.Input.of(-1, 0, false, false) : Client.Input.of(1, 0, k > 110, false);
            }, i -> -90f, null, net, seed, null);
        }));
        // 0.12.1 (phase 2): from the real server: jumping high on slime and falling back, step A flagged the rise of the
        // bounce (0.658 in one tick) as a step: the old engine sees the slime one tick late
        list.add(new Case("slime: salti tenuti da una torre alta 20", false, (net, seed) -> {
            World w = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
            w.floor(-1, 1, -1, 1, 83, "STONE");
            return go(w, 0.5, 84, 0.5, 500, i -> Client.Input.of(i < 12 ? 1 : 0, 0, i > 40 && i % 90 < 50, false),
                    null, null, net, seed, null);
        }));
        list.add(new Case("slime: torre alta 20, campionatore in ritardo sullo slime", false, (net, seed) -> {
            World w = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
            w.floor(-1, 1, -1, 1, 83, "STONE");
            // as on the real server when landing and bounce arrive in the same tick: the sampler sees the
            // slime one tick later (the old engine's "bounce" arrives late)
            long[] st = {0L, 0L}; // the real value of the previous tick, the one shown
            return go(w, 0.5, 84, 0.5, 500, i -> Client.Input.of(i < 12 ? 1 : 0, 0, i > 40 && i % 90 < 50, false),
                    null, null, net, seed, null, (ctx, t) -> {
                        long v = ctx.lastBounceAt;
                        long real = v != st[1] ? v : st[0]; // did the sampler write a new value?
                        ctx.lastBounceAt = st[0];
                        st[1] = st[0];
                        st[0] = real;
                    });
        }));
        list.add(new Case("letti: caduta da 6 blocchi e rimbalzi", false, (net, seed) -> {
            World w = new World();
            for (int xx = -10; xx <= 10; xx++) {
                for (int zz = -10; zz <= 10; zz++) {
                    w.bed(xx, 63, zz);
                }
            }
            return go(w, 0.5, 70, 0.5, 300, keys(0, 0, false, false), null, null, net, seed, null);
        }));
        list.add(new Case("sabbia delle anime: sprint e salti", false, (net, seed) -> {
            World w = new World().floor(-40, 4, -40, 40, 63, "STONE");
            for (int xx = 5; xx <= 300; xx++) {
                for (int zz = -4; zz <= 4; zz++) {
                    w.soulSand(xx, 63, zz);
                }
            }
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, null);
        }));

        // entities in contact: Entity.push on the client (at most 0.05 per axis, after the tick), the server sees them
        list.add(new Case("spinto da un mob al fianco, sprint", false, (net, seed) ->
                pushedBy(net, seed, 400, keys(1, 0, false, true), null, i -> new double[][]{sideMob(i, 1)}, 400)));
        list.add(new Case("spinto da un mob al fianco, salti sprintati", false, (net, seed) ->
                pushedBy(net, seed, 400, keys(1, 0, true, true), null, i -> new double[][]{sideMob(i, 1)}, 400)));
        list.add(new Case("due mob ai lati, camminata", false, (net, seed) ->
                pushedBy(net, seed, 400, keys(1, 0, false, false), null,
                        i -> new double[][]{sideMob(i, 1), sideMob(i + 17, -1)}, 400)));
        list.add(new Case("folla di 4 mob intorno, salti", false, (net, seed) ->
                pushedBy(net, seed, 400, keys(1, 0, true, true), null, i -> new double[][]{sideMob(i, 1),
                        sideMob(i + 9, -1), {0.45 + 0.05 * Math.sin(i * 0.2), 0.1}, {-0.5, -0.1 * Math.cos(i * 0.17)}},
                        400)));
        list.add(new Case("mob che spinge e poi se ne va (il server lo vede andare via prima)", false, (net, seed) ->
                pushedBy(net, seed, 400, keys(1, 0, true, true), null,
                        i -> i < 200 ? new double[][]{sideMob(i, 1)} : new double[0][], 197)));
        // ------------------------------ CHEATS ------------------------------
        list.add(new Case("DIAGONALE ACCOVACCIATO tasti grezzi (+41%)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 300, diagonal(true, false), null, null, net, seed,
                        c -> c.cheatRawKeys = true)));
        list.add(new Case("DIAGONALE MANGIANDO tasti grezzi (+41%)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, diagonal(false, true), null, null, net, seed,
                        c -> c.cheatRawKeys = true)));
        list.add(new Case("NOSLOW parziale (0.25 invece di 0.2)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.item = true;
                    return in;
                }, null, null, net, seed, c -> c.useSpeed = 0.25F)));
        list.add(new Case("SPEED +3% (sotto il massimo di prima)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, false, true), null, scaleMove(1.03), net, seed, null)));
        list.add(new Case("SPEED +3% saltando", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, scaleMove(1.03), net, seed, null)));
        list.add(new Case("GLIDE leggero (cade il 25% piu' piano)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (!c.onGround && c.vy < 0.0) {
                            c.vy *= 0.75;
                        }
                    }
                }, net, seed, null)));
        list.add(new Case("STRAFE (slancio girato verso lo sguardo)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), i -> (float) (-90.0 + Math.sin(i / 7.0) * 60.0),
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (!c.onGround) {
                                    double speed = Math.hypot(c.vx, c.vz);
                                    double rad = Math.toRadians(c.yaw);
                                    c.vx = -Math.sin(rad) * speed;
                                    c.vz = Math.cos(rad) * speed;
                                }
                            }
                        }, net, seed, null)));
        list.add(new Case("STEP 1.0 (scalini senza saltare)", true, (net, seed) -> {
            World w = flat();
            for (int k = 0; k < 30; k++) {
                for (int h = 0; h <= k; h++) {
                    w.floor(4 + k, 4 + k, -3, 3, 64 + h, "STONE");
                }
            }
            return go(w, 0.5, 64, 0.5, 300, keys(1, 0, false, true), i -> -90f, null, net, seed, c -> c.stepHeight = 1.0);
        }));
        list.add(new Case("HIGH JUMP 0.46 (invece di 0.42)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, null, net, seed, c -> c.jumpPower = 0.46)));
        list.add(new Case("NOSLOW (mangia senza rallentare)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.item = true;
                    return in;
                }, null, null, net, seed, c -> c.cheatNoSlow = true)));
        list.add(new Case("LOW HOP (salti a 0.3)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, null, net, seed, c -> c.jumpPower = 0.3)));
        // 0.12.1: LiquidBounce's Criticals Jump with Height below 0.42 (at 0.42 it is a real jump, there is nothing to see)
        list.add(new Case("LOW HOP 0.3425 (Criticals Jump, LowJump)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, null, net, seed, c -> c.jumpPower = 0.3425)));
        list.add(new Case("HOP 0.1 (Criticals Jump, Hop)", true, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, null, net, seed, c -> c.jumpPower = 0.1)));
        // 0.12.1: LiquidBounce's NoJumpDelay (resets the 10-tick delay between jumps). On flat ground nothing changes
        // (a jump lasts 12 ticks), on steps and under a ceiling it does, like on the hill of the real server
        list.add(new Case("NO JUMP DELAY scalinata sprintando", true, (net, seed) ->
                go(staircase(), 0.5, 64, 0.5, 400, keys(1, 0, true, true), i -> -90f, noJumpDelay(), net, seed, null)));
        list.add(new Case("NO JUMP DELAY scalinata camminando", true, (net, seed) ->
                go(staircase(), 0.5, 64, 0.5, 400, keys(1, 0, true, false), i -> -90f, noJumpDelay(), net, seed, null)));
        list.add(new Case("NO JUMP DELAY in piano (non cambia niente)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), null, noJumpDelay(), net, seed, null)));
        // 0.12.1: the pause menu (keys released, the idle client does not send its position), then it jumps
        list.add(new Case("menu di pausa, poi salto da fermo", false, (net, seed) ->
                idle(() -> go(flat(), 0.5, 64, 0.5, 400, pause(60, 140, 0, true, false), null, null, net, seed, null))));
        list.add(new Case("menu di pausa, poi salto sprintato", false, (net, seed) ->
                idle(() -> go(flat(), 0.5, 64, 0.5, 400, pause(60, 140, 1, true, true), null, null, net, seed, null))));
        list.add(new Case("menu di pausa, 2 tick di corsa e salto", false, (net, seed) ->
                idle(() -> go(flat(), 0.5, 64, 0.5, 400, i -> i >= 60 && i < 140 ? Client.Input.of(0, 0, false, false)
                        : Client.Input.of(1, 0, i < 60 || i >= 142, true), null, null, net, seed, null))));
        list.add(new Case("menu aperto saltando la scalinata, poi salto", false, (net, seed) ->
                idle(() -> go(staircase(), 0.5, 64, 0.5, 300, pause(25, 105, 1, true, true), i -> -90f, null, net, seed,
                        null))));
        list.add(new Case("fermo ogni tanto e salti (pacchetti vanilla)", false, (net, seed) ->
                idle(() -> go(flat(), 0.5, 64, 0.5, 600, i -> (i / 40) % 2 == 0 ? Client.Input.of(0, 0, false, false)
                        : Client.Input.of(i % 7 < 4 ? 1 : 0, 0, true, i % 3 == 0), null, null, net, seed, null))));
        // water and lava currents (Entity.updateFluidHeightAndDoFluidPushing, FlowingFluid.getFlow): a river
        // in steps, a puddle around a source, waterfalls, the lava of the Overworld and of the Nether, a still pool held
        // back by signs and banners, water spreading under the player. All named "corrente"
        list.add(new Case("corrente: cammina a valle nel fiume a gradini", false, (net, seed) ->
                go(river(4, 1, false, false), 0.5, 63, 0.5, 400, keys(1, 0, false, false), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: risale il fiume a gradini col salto", false, (net, seed) ->
                go(river(4, 1, false, false), 30.5, 60, 0.5, 500, i -> Client.Input.of(1, 0, i % 10 < 6, false),
                        i -> 90f, null, net, seed, null)));
        list.add(new Case("corrente: di traverso e a zig zag nel fiume, fermo a tratti", false, (net, seed) ->
                go(river(4, 1, false, false), 0.5, 63, -3.5, 500,
                        i -> Client.Input.of(i % 60 < 45 ? 1 : 0, 0, false, false),
                        i -> (float) (Math.sin(i / 17.0) * 70.0), null, net, seed, null)));
        list.add(new Case("corrente: sprint e salti a valle nel fiume", false, (net, seed) ->
                go(river(4, 1, false, false), 0.5, 63, 0.5, 400, keys(1, 0, true, true), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: nuoto nel fiume profondo 2 (sotto l'acqua cade), a valle e a monte", false,
                (net, seed) -> swim(river(4, 2, false, false), 2.5, 62, 0.5, 700, keys(1, 0, false, true),
                        backForth(380), i -> (float) (40.0 * Math.sin(i / 29.0)), null, net, seed, null, null)));
        list.add(new Case("corrente: a galla nel fiume profondo contro il muro, salto tenuto", false,
                (net, seed) -> go(river(4, 2, false, false), 3.5, 62, 4.6, 400,
                        i -> Client.Input.of(i % 80 < 30 ? 1 : 0, 0, true, false), i -> 0f, null, net, seed, null)));
        list.add(new Case("corrente: pozza da una sorgente, giro intorno e fermo a tratti", false, (net, seed) ->
                go(puddle(false, false), 2.5, 64, 0.5, 500,
                        i -> Client.Input.of(i % 70 < 50 ? 1 : 0, 0, false, false), i -> (float) (-90.0 + i * 1.5),
                        null, net, seed, null)));
        list.add(new Case("corrente: entra nella pozza dalla riva, la attraversa ed esce", false, (net, seed) ->
                go(puddle(false, false), -10.5, 64, 0.5, 400, keys(1, 0, false, false), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: cade nel fiume da 3 blocchi", false, (net, seed) -> {
            World w = river(4, 1, false, false);
            w.floor(-4, -1, -3, 3, 65, "STONE");
            return go(w, -2.5, 66, 0.5, 200, i -> Client.Input.of(i < 15 ? 1 : 0, 0, false, false), null, null,
                    net, seed, null);
        }));
        list.add(new Case("corrente: lava che scorre nell'Overworld, a valle e a monte", false, (net, seed) ->
                go(river(3, 1, true, false), 0.5, 63, 0.5, 500, keys(1, 0, false, false), backForth(300), null, net,
                        seed, null)));
        list.add(new Case("corrente: pozza di lava nell'Overworld, giro intorno", false, (net, seed) ->
                go(puddle(true, false), 1.5, 64, 0.5, 300,
                        i -> Client.Input.of(i % 70 < 50 ? 1 : 0, 0, false, false), i -> (float) (-90.0 + i * 2.5),
                        null, net, seed, null)));
        list.add(new Case("corrente: lava del Nether che scorre, a valle e a monte", false, (net, seed) ->
                go(river(3, 1, true, true), 0.5, 63, 0.5, 500, keys(1, 0, false, false), backForth(300), null, net,
                        seed, null)));
        list.add(new Case("corrente: pozza di lava nel Nether, giro intorno", false, (net, seed) ->
                go(puddle(true, true), 2.5, 64, 0.5, 400,
                        i -> Client.Input.of(i % 70 < 50 ? 1 : 0, 0, false, false), i -> (float) (-90.0 + i * 1.5),
                        null, net, seed, null)));
        list.add(new Case("corrente: cascata contro un muro, salto tenuto sotto", false, (net, seed) ->
                go(waterfall("STONE", false), 0.5, 61, 0.5, 300, keys(0, 0, true, false), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: cascata contro un muro, mezzo dentro e mezzo fuori, salto tenuto", false,
                (net, seed) -> go(waterfall("STONE", false), 0.9, 61, 0.5, 300, keys(0, 0, true, false), null, null,
                        net, seed, null)));
        list.add(new Case("corrente: cascata libera, risale col salto", false, (net, seed) ->
                go(waterfall(null, false), 0.5, 61, 0.5, 400, keys(0, 0, true, false), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: cascata contro il ghiaccio, risale col salto", false, (net, seed) ->
                go(waterfall("ICE", false), 0.5, 61, 0.5, 400, keys(0, 0, true, false), null, null, net, seed,
                        null)));
        list.add(new Case("corrente: tuffo nella cascata dall'alto, poi nuota nella pozza", false, (net, seed) ->
                go(waterfall("STONE", true), 2.5, 73, 0.5, 300,
                        i -> Client.Input.of(i < 12 || i > 150 ? 1 : 0, 0, i > 150 && i % 20 < 8, false),
                        i -> i < 150 ? 90f : (float) (i * 3.0), null, net, seed, null)));
        list.add(new Case("corrente: pozza ferma trattenuta da cartelli, stendardi e lastre sopra un salto", false,
                (net, seed) -> go(heldPool(), 3.5, 63, -2.5, 300, keys(1, 0, false, false),
                        i -> i < 35 ? -90f : i < 90 ? 0f : i < 150 ? 180f : -90f, null, net, seed, null)));
        list.add(new Case("corrente: la corrente cambia (acqua versata a 2 blocchi, si allarga mentre e' fermo)",
                false, (net, seed) -> spreading(net, seed)));

        // bubble columns (all named "bolle"), in a deep pool: up over soul sand, down over magma. The
        // columns are {x0, x1, z0, z1, down (1) or up (0)} (see bubblePool)
        list.add(new Case("bolle: sale dalla sabbia delle anime fino in superficie (lancio), poi esce col salto", false,
                (net, seed) -> go(bubblePool(70, new int[]{0, 0, 0, 0, 0}), 0.5, 61, 0.5, 320,
                        i -> Client.Input.of(i >= 120 && i < 220 ? 1 : 0, 0, i >= 120 && i < 220, i >= 120),
                        null, null, net, seed, null)));
        list.add(new Case("bolle: tirato giu' dal magma fino al fondo, poi risale nuotando di lato", false,
                (net, seed) -> go(bubblePool(70, new int[]{0, 0, 0, 0, 1}), 0.5, 70, 0.5, 450,
                        i -> Client.Input.of(i >= 150 ? 1 : 0, 0, i >= 150, false), null, null, net, seed, null)));
        list.add(new Case("bolle: cammina sul fondo e attraversa 2 colonne in su, avanti e indietro", false,
                (net, seed) -> go(bubblePool(66, new int[]{0, 1, -3, 3, 0}), -2.5, 61, 0.5, 500,
                        keys(1, 0, false, false), backForth(240), null, net, seed, null)));
        list.add(new Case("bolle: nuota a sprint attraverso 4 colonne in giu', avanti e indietro", false,
                (net, seed) -> swim(bubblePool(66, new int[]{-1, 2, -3, 3, 1}), -2.5, 64, 0.5, 500,
                        keys(1, 0, false, true), backForth(240), i -> (float) (20.0 * Math.sin(i / 31.0)), null, net,
                        seed, null, null)));
        list.add(new Case("bolle: a galla attraversa 2 colonne in su e 2 in giu', salto tenuto", false,
                (net, seed) -> go(bubblePool(66, new int[]{-1, 0, -3, 3, 0}, new int[]{1, 2, -3, 3, 1}), -2.5, 66,
                        0.5, 500, keys(1, 0, true, false), backForth(200), null, net, seed, null)));
        list.add(new Case("bolle: nuota in diagonale su una scacchiera di colonne su e giu'", false,
                (net, seed) -> swim(bubblePool(66, checker()), -2.0, 63, 2.0, 500,
                        i -> Client.Input.of(1, 0, i % 70 < 30, i % 140 < 100),
                        i -> (float) (-135.0 + 180.0 * ((i / 26) % 2) + 15.0 * Math.sin(i / 11.0)),
                        i -> (float) (30.0 * Math.sin(i / 23.0)), null, net, seed, null, null)));
        list.add(new Case("bolle: nuota dentro una colonna 2x2 in su, sprint, sguardo su e giu'", false,
                (net, seed) -> swim(bubblePool(68, new int[]{0, 1, 0, 1, 0}), 1.0, 62, 1.0, 500,
                        keys(1, 0, false, true), i -> (float) (-90.0 + i * 4.0),
                        i -> (float) (60.0 * Math.sin(i / 20.0)), null, net, seed, null, null)));
        list.add(new Case("bolle: fermo a galla sopra una colonna in su", false, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 1, -1, 1, 0}), 0.5, 66, 0.5, 400, keys(0, 0, false, false), null,
                        null, net, seed, null)));
        list.add(new Case("bolle: salto tenuto sopra una colonna in giu'", false, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 1, -1, 1, 1}), 0.5, 66, 0.5, 400, keys(0, 0, true, false), null,
                        null, net, seed, null)));
        list.add(new Case("bolle: mangia nuotando in una colonna in su e in una in giu'", false, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 0, -3, 3, 0}, new int[]{1, 2, -3, 3, 1}), -2.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.item = i % 80 >= 20;
                    return in;
                }, backForth(200), null, net, seed, null)));
        list.add(new Case("bolle: cade da 3 blocchi in una colonna in giu'", false, (net, seed) -> {
            World w = bubblePool(66, new int[]{-3, -1, -1, 1, 1});
            w.floor(-6, -4, -1, 1, 69, "STONE");
            return go(w, -4.5, 70, 0.5, 250, i -> Client.Input.of(i < 15 ? 1 : 0, 0, false, false), null, null, net,
                    seed, null);
        }));
        list.add(new Case("bolle: cade da 3 blocchi in una colonna in su", false, (net, seed) -> {
            World w = bubblePool(66, new int[]{-3, -1, -1, 1, 0});
            w.floor(-6, -4, -1, 1, 69, "STONE");
            return go(w, -4.5, 70, 0.5, 250, i -> Client.Input.of(i < 15 ? 1 : 0, 0, false, false), null, null, net,
                    seed, null);
        }));
        list.add(new Case("bolle: colonna in su sotto un soffitto di pietra, spinto contro il soffitto", false,
                (net, seed) -> {
                    World w = bubblePool(66, new int[]{-1, 1, -1, 1, 0});
                    w.floor(-1, 1, -1, 1, 67, "STONE");
                    return go(w, 0.5, 61, 0.5, 400, i -> Client.Input.of(i % 80 >= 40 ? 1 : 0, 0, false, false),
                            backForth(160), null, net, seed, null);
                }));
        list.add(new Case("bolle: colonna in su con cartelli sopra (sopra dalla 1.21.2, dentro nella 1.21.1)", false,
                (net, seed) -> {
                    World w = bubblePool(66, new int[]{-1, 1, -1, 1, 0});
                    w.special(-1, 1, 67, 67, -1, 1, "OAK_SIGN");
                    return go(w, 0.5, 61, 0.5, 300, i -> Client.Input.of(i >= 200 && i % 40 < 20 ? 1 : 0, 0, false,
                            false), i -> (float) (-90.0 + i * 2.0), null, net, seed, null);
                }));
        list.add(new Case("bolle: colonna in giu' con cartelli sopra, salto tenuto", false, (net, seed) -> {
            World w = bubblePool(66, new int[]{-1, 1, -1, 1, 1});
            w.special(-1, 1, 67, 67, -1, 1, "OAK_SIGN");
            return go(w, 0.5, 66, 0.5, 300, keys(0, 0, true, false), null, null, net, seed, null);
        }));
        list.add(new Case("bolle: la colonna in su compare sotto il giocatore a galla (sabbia delle anime messa)", false,
                (net, seed) -> bubbleChange(net, seed, "BUBBLE_UP", -1)));
        list.add(new Case("bolle: la colonna in giu' compare sotto il giocatore a galla (magma messo)", false,
                (net, seed) -> bubbleChange(net, seed, "BUBBLE_DOWN", -1)));
        list.add(new Case("bolle: la colonna in su sparisce sotto il giocatore (sabbia delle anime tolta)", false,
                (net, seed) -> bubbleChange(net, seed, "WATER", 0)));
        list.add(new Case("bolle: colonna in su sotto una barca ferma, spinto contro il fondo della barca", false,
                (net, seed) -> {
                    World w = pool(false);
                    w.bubbles(10, 10, 61, 63, 0, 0, false);
                    return underBoat(w, net, seed, 10.5, 500, i -> {
                        int f = (i / 30) % 4 == 1 ? 1 : (i / 30) % 4 == 3 ? -1 : 0;
                        Client.Input in = Client.Input.of(f, 0, i % 60 < 45, false);
                        in.sneak = i % 60 >= 50;
                        return in;
                    }, i -> (float) (-90.0 + Math.sin(i / 23.0) * 30.0), t -> 10.5, null, null);
                }));
        list.add(new Case("bolle: nuota sul fondo di un canale lungo tutto in una colonna in giu', salto tenuto", false,
                (net, seed) -> go(bubbleChannel(true), 2.5, 61, 0.5, 500,
                        i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), null, null, net, seed, null)));
        // ------------------------- 0.12.1 PHASE 2: CHEATS -------------------------
        list.add(new Case("ACQUA nuoto veloce (attrito 0.86 invece di 0.8)", true, (net, seed) ->
                go(pool(false), 2.5, 61, 0.5, 500, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), null, null,
                        net, seed, c -> c.cheatWaterDrag = 0.86)));
        // the crouch forced by the low ceiling without its slowdown (before the fix the engine expected the
        // walking speed there and missed it)
        list.add(new Case("NOSLOW accovacciato in una galleria alta 1.5 (senza shift)", true, (net, seed) ->
                go(slabTunnel(), 0.5, 64, 0.5, 400, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.sneak = i < 140;
                    return in;
                }, null, null, net, seed, c -> c.cheatNoCrouchSlow = true)));
        // the solid entity's window ends a ping after the contact: whoever swims away from the boat with
        // a faster swim is judged again
        list.add(new Case("ACQUA nuoto veloce (attrito 0.86) dopo il fondo di una barca", true, (net, seed) ->
                underBoat(net, seed, 10.5, 500, i -> Client.Input.of(i < 40 ? 0 : 1, 0, i % 60 < 45, false), null,
                        t -> 10.5, c -> c.cheatWaterDrag = 0.86)));
        // the pushes of a strider explain at most 0.05 a tick: a faster swim under it is still judged
        list.add(new Case("LAVA nuoto veloce (x2.5) sotto uno strider che spinge", true,
                (net, seed) -> underStrider(net, seed, 11.9, 0.7, 600,
                        i -> Client.Input.of((i / 40) % 3 == 1 ? 0 : 1, 0, i % 80 < 60, false),
                        i -> (float) (-90.0 + Math.sin(i / 23.0) * 25.0), t -> 12.5, inLava(2.5, 0.2, 0.0))));
        list.add(new Case("LAVA sale veloce (+0.04 a tick) sotto uno strider che spinge", true,
                (net, seed) -> underStrider(net, seed, 12.2, 0.4, 600,
                        i -> Client.Input.of((i / 50) % 2 == 1 ? 1 : 0, 0, i % 80 < 60, false),
                        i -> (float) (-90.0 + Math.sin(i / 31.0) * 40.0), t -> 12.5, inLava(1.0, 1.0, 0.04))));
        // swimming
        list.add(new Case("NUOTO veloce (attrito 0.93 invece di 0.9)", true, (net, seed) ->
                swim(pool(false), 2.5, 61, 0.5, 500, keys(1, 0, false, true), backForth(380),
                        i -> (float) (30.0 * Math.sin(i / 37.0)), null, net, seed, c -> c.cheatSwimDrag = 0.93, null)));
        list.add(new Case("NUOTO in piano guardando in basso (senza la spinta)", true, (net, seed) ->
                swim(pool(false), 2.5, 61, 0.5, 600, keys(1, 0, false, true), backForth(380),
                        i -> (i / 40) % 2 == 0 ? -40f : 45f, new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                c.cheatNoSwimPush = c.pitch > 0f;
                            }
                        }, net, seed, null, null)));
        list.add(new Case("NUOTO sale guardando in basso (+0.03 a tick)", true, (net, seed) ->
                swim(pool(false), 2.5, 62, 0.5, 500, keys(1, 0, false, true), backForth(380),
                        // mid water, looking just below the plane: an honest swimmer sinks slowly, this one rises
                        i -> (float) (14.0 + 6.0 * Math.sin(i / 23.0)), null, net, seed,
                        c -> c.cheatSwimRise = 0.03, null)));
        list.add(new Case("SPRINT in acqua bassa (isInShallowWater ignorato)", true, (net, seed) ->
                swim(shallowWater(), 0.5, 64, 0.5, 400, keys(1, 0, false, true), null, i -> 0f, null, net, seed,
                        c -> c.cheatWaterSprint = true, null)));
        list.add(new Case("DEPTH STRIDER III senza l'attributo", true, (net, seed) ->
                swim(pool(false), 2.5, 61, 0.5, 500, i -> Client.Input.of(1, 0, false, i >= 150), backForth(300),
                        i -> (float) (20.0 * Math.sin(i / 29.0)), null, net, seed, c -> c.waterEfficiency = 1.0,
                        null)));
        list.add(new Case("DOLPHIN'S GRACE senza l'effetto", true, (net, seed) ->
                swim(pool(false), 2.5, 61, 0.5, 500, keys(1, 0, false, true), backForth(120),
                        i -> (float) (30.0 * Math.sin(i / 23.0)), null, net, seed, c -> c.dolphinsGrace = true,
                        null)));
        list.add(new Case("JESUS (non affonda)", true, (net, seed) ->
                go(pool(false), 2.5, 63.5, 0.5, 400, keys(1, 0, false, false), null, new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (c.inWater && c.vy < 0.0) {
                            c.vy = 0.0;
                        }
                    }
                }, net, seed, null)));
        list.add(new Case("FASTCLIMB (sale a 0.3 invece di 0.2)", true, (net, seed) ->
                go(ladderWall(false), 1.5, 64, 0.5, 400, keys(1, 0, false, false), null, null, net, seed,
                        c -> c.cheatClimbSpeed = 0.3)));
        list.add(new Case("SCALA discesa libera (senza il tetto 0.15)", true, (net, seed) ->
                go(ladderWall(false), 2.4, 73, 0.5, 300, keys(0, 0, false, false), null, null, net, seed,
                        c -> c.cheatFastDown = true)));
        // scaffolding
        list.add(new Case("IMPALCATURA FASTCLIMB (sale a 0.3 invece di 0.2)", true, (net, seed) ->
                go(scaffoldTower(71), 3.5, 64, 0.5, 300, keys(0, 0, true, false), null, null, net, seed,
                        c -> c.cheatClimbSpeed = 0.3)));
        list.add(new Case("IMPALCATURA FLY ferma a mezz'aria dentro, senza tasti", true, (net, seed) ->
                go(scaffoldTower(71), 3.5, 64, 0.5, 300, i -> Client.Input.of(0, 0, i < 22, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i >= 22 && c.vInScaffolding()) {
                                    c.vy = 0.0;
                                }
                            }
                        }, net, seed, null)));
        // still in the air a 1.21.1 client sends nothing (no tick-end packet): here it keeps moving sideways
        list.add(new Case("IMPALCATURA FLY ferma a mezz'aria dentro, spostandosi di lato", true, (net, seed) ->
                go(scaffoldTowers(), 7.5, 64, 0.5, 300, i -> Client.Input.of(0, i < 12 ? 0 : i % 10 < 5 ? 1 : -1,
                        i < 12, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i >= 12 && c.vInScaffolding()) {
                                    c.vy = 0.0;
                                }
                            }
                        }, net, seed, null)));
        list.add(new Case("IMPALCATURA attraversa la cima senza shift", true, (net, seed) ->
                go(scaffoldPlatform(), 5.5, 65, 0.5, 300, i -> Client.Input.of(0, 0, i % 60 < 20, false), null, null,
                        net, seed, c -> c.cheatScaffoldPhase = true)));
        // crawling
        list.add(new Case("STRISCIA SPEED (strisciando non rallenta)", true, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 260, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, false), null,
                        null, net, seed, c -> c.cheatNoCrawlSlow = true)));
        list.add(new Case("STRISCIA SPRINT che parte strisciando", true, (net, seed) ->
                crawl(lowTunnel(1, 8), 0, 0.5, 260, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, i >= 60), null,
                        null, net, seed, c -> c.cheatCrawlSprint = true)));
        list.add(new Case("STRISCIA FLY sopra la buca, sotto il soffitto", true, (net, seed) ->
                crawl(pitUnderCeiling(), 0, 0.5, 260, i -> Client.Input.of(i >= 40 ? 1 : 0, 0, false, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (c.crawlPose && c.x > 9.35) {
                                    c.vy = 0.0;
                                }
                            }
                        }, net, seed, null)));
        list.add(new Case("SPEED +30% spinto da un mob al fianco", true, (net, seed) ->
                pushedBy(net, seed, 600, keys(1, 0, true, true), scaleMove(1.3, 0.8), i -> new double[][]{sideMob(i, 1)},
                        600)));
        list.add(new Case("GLIDE leggero spinto da un mob al fianco", true, (net, seed) ->
                pushedBy(net, seed, 600, keys(1, 0, true, true), new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (!c.onGround && c.vy < 0.0) {
                            c.vy *= 0.75;
                        }
                    }
                }, i -> new double[][]{sideMob(i, 1)}, 600)));
        list.add(new Case("NOWEB nel motore esatto", true, (net, seed) -> {
            World w = flat();
            w.web(5, 60, 64, 65, -2, 2);
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed, c -> c.cheatNoWeb = true);
        }));
        list.add(new Case("NOSLOW cespugli di bacche", true, (net, seed) -> {
            World w = flat();
            w.special(5, 60, 64, 64, -2, 2, "SWEET_BERRY_BUSH");
            return go(w, 0.5, 64, 0.5, 400, keys(1, 0, true, true), null, null, net, seed, c -> c.cheatNoBerry = true);
        }));
        list.add(new Case("NOSLOW sabbia delle anime", true, (net, seed) -> {
            World w = new World().floor(-40, 4, -40, 40, 63, "STONE");
            for (int xx = 5; xx <= 300; xx++) {
                for (int zz = -4; zz <= 4; zz++) {
                    w.soulSand(xx, 63, zz);
                }
            }
            return go(w, 0.5, 64, 0.5, 500, keys(1, 0, true, true), null, null, net, seed,
                    c -> c.cheatNoSlowBlocks = true);
        }));
        list.add(new Case("MIELE scivolata libera (NoSlow)", true, (net, seed) -> {
            World w = flat();
            for (int yy = 64; yy <= 84; yy++) {
                w.honey(5, yy, 0);
            }
            return go(w, 4.76, 82, 0.5, 300, keys(1, 0, false, false), null, null, net, seed,
                    c -> c.cheatNoSlowBlocks = true);
        }));
        list.add(new Case("SLIME rimbalzo +10%", true, (net, seed) -> {
            World w = new World().floor(-40, 40, -40, 40, 63, "SLIME_BLOCK");
            return go(w, 0.5, 71, 0.5, 300, keys(0, 0, false, false), null, null, net, seed, c -> c.cheatBounce = 1.1);
        }));

        // cheats in the currents (all named "CORRENTE"). Known limits for physics (reported, not counted):
        // resisting the current is a move shorter than the engine's, and stopping short counts shorterWeight (0); the
        // Nether's lava push in the Overworld is off by at most 0.0086 a tick, under the advantage threshold
        list.add(new Case("CORRENTE NOPUSH: fermo nel fiume senza la spinta", true, true, (net, seed) ->
                go(river(4, 1, false, false), 2.5, 63, 0.5, 300, keys(0, 0, false, false), null, null, net, seed,
                        c -> c.cheatCurrent = 0.0)));
        list.add(new Case("CORRENTE spinta a meta', fermo nel fiume", true, true, (net, seed) ->
                go(river(4, 1, false, false), 2.5, 63, 0.5, 300, keys(0, 0, false, false), null, null, net, seed,
                        c -> c.cheatCurrent = 0.5)));
        list.add(new Case("CORRENTE raddoppiata (0.028) a valle", true, (net, seed) ->
                go(river(4, 1, false, false), 0.5, 63, 0.5, 300, keys(1, 0, false, false), null, null, net, seed,
                        c -> c.cheatCurrent = 2.0)));
        list.add(new Case("CORRENTE CASCATA ignorata: sale col salto contro la cascata col muro", true,
                (net, seed) -> go(waterfall("STONE", false), 0.5, 61, 0.5, 300, keys(0, 0, true, false), null, null,
                        net, seed, c -> c.cheatNoWaterfall = true)));
        list.add(new Case("CORRENTE LAVA con la spinta del Nether nell'Overworld (0.007), fermo", true, true,
                (net, seed) -> go(river(3, 1, true, false), 1.5, 63, 0.5, 300, keys(0, 0, false, false), null, null,
                        net, seed, c -> c.cheatLavaPush = 0.007)));
        list.add(new Case("CORRENTE LAVA del Nether senza la spinta, fermo", true, true, (net, seed) ->
                go(river(3, 1, true, true), 1.5, 63, 0.5, 300, keys(0, 0, false, false), null, null, net, seed,
                        c -> c.cheatCurrent = 0.0)));
        list.add(new Case("CORRENTE JESUS su un fiume profondo (non affonda)", true, (net, seed) ->
                go(river(4, 2, false, false), 2.5, 63.5, 0.5, 400, keys(1, 0, false, false), null, new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (c.inWater && c.vy < 0.0) {
                            c.vy = 0.0;
                        }
                    }
                }, net, seed, null)));
        list.add(new Case("CORRENTE NOSLOW (mangia senza rallentare)", true, (net, seed) ->
                go(river(4, 1, false, false), 0.5, 63, 0.5, 300, i -> {
                    Client.Input in = Client.Input.of(1, 0, false, false);
                    in.item = true;
                    return in;
                }, null, null, net, seed, c -> c.cheatNoSlow = true)));
        list.add(new Case("CORRENTE nuoto veloce (attrito 0.86)", true, (net, seed) ->
                go(river(4, 2, false, false), 2.5, 62, 0.5, 400, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false),
                        null, null, net, seed, c -> c.cheatWaterDrag = 0.86)));

        // cheats in the bubble columns (all named "BOLLE"). Known physics limits (reported, not counted):
        // a push five times stronger without its cap rises in steps longer than a block, out of the model on 1.21.2+
        // (the reviewer's choice for this PR); the doubled pull of a down column reaches its -0.3 cap a tick early
        // (at most 0.005 a tick, 0.024 on 1.21.1); a fast swim in the 7x7 pool is stopped by its walls (at most 0.0368
        // a tick; the long channel below is caught); on 1.21.1 a player still on the bottom sends a position only now
        // and then (8 ticks seen in 300), too few to judge
        list.add(new Case("BOLLE NOPUSH: a galla sopra una colonna in giu' senza la spinta", true, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 1, -1, 1, 1}), 0.5, 66, 0.5, 300, keys(0, 0, false, false), null,
                        null, net, seed, c -> c.cheatBubble = 0.0)));
        list.add(new Case("BOLLE NOPUSH: resta sul fondo di una colonna in su", true, Bench.V1211, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 1, -1, 1, 0}), 0.5, 61, 0.5, 300, keys(0, 0, false, false), null,
                        null, net, seed, c -> c.cheatBubble = 0.0)));
        list.add(new Case("BOLLE spinta raddoppiata, sale su una colonna in su", true, (net, seed) ->
                go(bubblePool(70, new int[]{-1, 1, -1, 1, 0}), 0.5, 61, 0.5, 300, keys(0, 0, false, false), null,
                        null, net, seed, c -> c.cheatBubble = 2.0)));
        list.add(new Case("BOLLE spinta x5 senza tetto, sale su una colonna in su", true, !Bench.V1211, (net, seed) ->
                go(bubblePool(70, new int[]{-1, 1, -1, 1, 0}), 0.5, 61, 0.5, 300, keys(0, 0, false, false), null,
                        null, net, seed, c -> {
                            c.cheatBubble = 5.0;
                            c.cheatBubbleNoCap = true;
                        })));
        list.add(new Case("BOLLE spinta raddoppiata, tirato giu' da una colonna in giu'", true, true, (net, seed) ->
                go(bubblePool(70, new int[]{-1, 1, -1, 1, 1}), 0.5, 70, 0.5, 300, keys(0, 0, false, false), null,
                        null, net, seed, c -> c.cheatBubble = 2.0)));
        list.add(new Case("BOLLE FLY: ogni cella della colonna spinge come quella in cima (fino a 1.8)", true,
                (net, seed) -> go(bubblePool(70, new int[]{-1, 1, -1, 1, 0}), 0.5, 61, 0.5, 300,
                        keys(0, 0, false, false), null, null, net, seed, c -> c.cheatBubbleTop = true)));
        list.add(new Case("BOLLE FLY: dopo il lancio continua a salire (vy 0.3 fuori dall'acqua)", true, (net, seed) ->
                go(bubblePool(66, new int[]{-1, 1, -1, 1, 0}), 0.5, 61, 0.5, 300, keys(0, 0, false, false), null,
                        new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (!c.inWater && c.y > 67.0 && c.y < 74.0 && c.vy < 0.3) {
                                    c.vy = 0.3;
                                }
                            }
                        }, net, seed, null)));
        list.add(new Case("BOLLE NOSLOW (mangia senza rallentare) in una colonna in su e in una in giu'", true,
                (net, seed) -> go(bubblePool(66, new int[]{-1, 0, -3, 3, 0}, new int[]{1, 2, -3, 3, 1}), -2.5, 64,
                        0.5, 400, i -> {
                            Client.Input in = Client.Input.of(1, 0, false, false);
                            in.item = true;
                            return in;
                        }, backForth(200), null, net, seed, c -> c.cheatNoSlow = true)));
        list.add(new Case("BOLLE JESUS sopra le colonne in giu' (non affonda)", true, (net, seed) ->
                go(bubblePool(66, new int[]{-3, 3, -3, 3, 1}), -2.5, 66.5, 0.5, 400, keys(1, 0, false, false),
                        backForth(200), new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (c.inWater && c.vy < 0.0) {
                                    c.vy = 0.0;
                                }
                            }
                        }, net, seed, null)));
        list.add(new Case("BOLLE nuoto veloce (attrito 0.86) tra una colonna in su e una in giu'", true, true,
                (net, seed) -> go(bubblePool(66, new int[]{-1, 0, -3, 3, 0}, new int[]{1, 2, -3, 3, 1}), -2.5, 62,
                        0.5, 400, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), backForth(200), null, net,
                        seed, c -> c.cheatWaterDrag = 0.86)));
        list.add(new Case("BOLLE nuoto veloce (attrito 0.86) sul fondo di un canale lungo tutto in una colonna in giu'",
                true, (net, seed) -> go(bubbleChannel(true), 2.5, 61, 0.5, 500,
                        i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false), null, null, net, seed,
                        c -> c.cheatWaterDrag = 0.86)));

        // Slow Falling and Levitation (honest and cheats, all named "effetto")
        list.addAll(EffectBench.cases());

        // doors, trapdoors and gates closed on the player (honest and cheats, "PORTA", "BOTOLA", "CANCELLETTO")
        list.addAll(DoorBench.cases());

        // a 26.3 client on ViaFabricPlus 1.21.11 in Nether lava (honest and cheats, all named "LAVA VFP")
        Lava188.cases(list);
        // the same client jumping on beds and slime under a low ceiling (honest and cheats, "SOFFITTO VFP")
        Vfp192.cases(list);

        // Riptide launches and spins (honest "tridente", cheats "TRIDENTE")
        list.addAll(RiptideBench.cases());

        // --------------------- edge timing, honest (edgetiming must stay at 0) ---------------------
        list.add(new Case("ponte all'indietro con shift tenuto", false, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> 0, 0, 0, true))));
        list.add(new Case("ponte con shift a tempo (umano: k 0-3, rilascio 2-6 tick)", false, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> gauss(r, 1.5, 1.0), 2, 6, false))));
        list.add(new Case("ponte con shift a tempo (esperto: k sigma 0.5, rilascio 1-3)", false, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> gauss(r, 0.7, 0.5), 1, 3, false))));
        list.add(new Case("parkour saltando a occhio (umano)", false, (net, seed) ->
                parkour(net, seed, new Jumper(seed, r -> gauss(r, 1.2, 0.9)))));
        list.add(new Case("parkour all'ultimo tick (esperto, sigma 30 ms)", false, (net, seed) ->
                parkour(net, seed, new Jumper(seed, r -> gauss(r, 0.5, 0.6)))));

        return list;
    }

    // ------------------------------- edge timing -------------------------------

    /** Eagle and automatic parkour: caught by edgetiming (the physics is vanilla, physics stays silent). */
    static List<Case> edgeCheats() {
        List<Case> list = new ArrayList<>();
        list.add(new Case("EAGLE (shift at k = 0, release in the block's tick)", true, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> 0, 0, 0, false))));
        list.add(new Case("EAGLE with release 0-1 ticks after the block", true, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> 0, 0, 1, false))));
        // reported only: an Eagle that also presses one tick early at random is half robotic (a known limit)
        list.add(new Case("EAGLE with a random early press of 0-1 ticks (limit)", false, (net, seed) ->
                bridge(net, seed, new Bridger(seed, r -> r.nextInt(2), 0, 1, false))));
        // reported only: parkour is judged in combat (parkourCombatOnly), the bench has no fight here
        list.add(new Case("automatic PARKOUR (k = 0, out of combat)", false, (net, seed) ->
                parkour(net, seed, new Jumper(seed, r -> 0))));
        return list;
    }

    // ------------------------------- silent rotations (movefix) -------------------------------

    /**
     * Honest players (movefix must stay at 0, like physics and the others), the silent auras with and without the
     * movement correction, and the strict correction (vanilla physics: the declared limit). With -Dbench.v1211 the
     * key packet does not exist and movefix reads nothing: a cheat it does not catch there is not counted as missed.
     */
    static List<Case> moveFixCases() {
        List<Case> list = new ArrayList<>();
        // ---- honest: the movement uses the packet's yaw, the keys follow the hand ----
        list.add(new Case("corsa col mouse (deriva e flick)", false, (net, seed) ->
                go(field("STONE"), 0.5, 64, 0.5, 600, i -> Client.Input.of(1, 0, i % 90 > 70, true), mouse(seed),
                        null, net, seed, null)));
        list.add(new Case("corsa guardando i passanti", false, (net, seed) -> {
            Client[] cl = new Client[1];
            double[][] v = victims();
            return go(flat(), 0.5, 64, 0.5, 900, keys(1, 0, false, true),
                    follow(cl, c -> nearest(c, v, 2.0, 6.0), i -> (float) (-90.0 + 4.0 * Math.sin(i / 70.0)), seed),
                    null, net, seed, c -> cl[0] = c);
        }));
        list.add(new Case("strafe circolare (A tenuto, mira sul bersaglio)", false, (net, seed) -> {
            Client[] cl = new Client[1];
            return go(field("STONE"), 0.5, 64, 0.5, 600, keys(0, 1, false, false),
                    follow(cl, c -> new double[]{0.5, 3.5}, null, seed), null, net, seed, c -> cl[0] = c);
        }));
        list.add(new Case("strafe circolare saltando (D, mira sul bersaglio)", false, (net, seed) -> {
            Client[] cl = new Client[1];
            return go(field("STONE"), 0.5, 64, 0.5, 600, keys(0, -1, true, false),
                    follow(cl, c -> new double[]{0.5, 3.5}, null, seed), null, net, seed, c -> cl[0] = c);
        }));
        // freelook turns only the camera: the packets and the movement keep the player's yaw
        list.add(new Case("freelook (la camera gira, lo yaw resta)", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 600, keys(1, 0, true, true), i -> -90f, null, net, seed, null)));
        list.add(new Case("fuga: W, giro di 180 gradi e S", false, (net, seed) ->
                go(flat(), 0.5, 64, 0.5, 720, i -> {
                    int k = i % 120;
                    boolean back = k >= 63 && k < 113;
                    return Client.Input.of(back ? -1 : 1, 0, false, !back);
                }, i -> {
                    int k = i % 120;
                    if (k < 60) {
                        return -90f;
                    }
                    if (k < 66) {
                        return -90f + (k - 59) * 30f;
                    }
                    if (k < 110) {
                        return 90f;
                    }
                    return k < 116 ? 90f - (k - 109) * 30f : -90f;
                }, null, net, seed, null)));
        list.add(new Case("ADAD in combattimento col mouse che trema", false, (net, seed) -> {
            java.util.Random r = new java.util.Random(seed * 31L + 5L);
            int[] st = {1, 0};
            java.util.Random aim = new java.util.Random(seed * 37L + 11L);
            return go(flat(), 0.5, 64, 0.5, 600, i -> {
                if (--st[1] <= 0) {
                    st[0] = -st[0];
                    st[1] = 3 + r.nextInt(5);
                }
                return Client.Input.of(i % 100 < 50 ? 1 : 0, st[0], i % 40 == 0, true);
            }, i -> (float) (-90.0 + 3.0 * Math.sin(i / 11.0) + aim.nextGaussian() * 0.8), null, net, seed, null);
        }));
        list.add(new Case("W e W+A a scatti col mouse che trema", false, (net, seed) -> {
            java.util.Random r = new java.util.Random(seed * 41L + 13L);
            int[] st = {0, 0};
            float[] yaw = {-90f};
            return go(flat(), 0.5, 64, 0.5, 600, i -> {
                if (--st[1] <= 0) {
                    st[0] = 1 - st[0];
                    st[1] = 2 + r.nextInt(7);
                }
                return Client.Input.of(1, st[0], false, true);
            }, i -> {
                yaw[0] += (float) ((-90.0 - yaw[0]) * 0.2 + r.nextGaussian() * 1.0);
                return yaw[0];
            }, null, net, seed, null);
        }));
        list.add(new Case("ghiaccio blu: curve e tasti che cambiano", false, (net, seed) ->
                go(field("BLUE_ICE"), 0.5, 64, 0.5, 500, i -> {
                    int k = (i / 15) % 4;
                    return Client.Input.of(1, k == 1 ? 1 : k == 3 ? -1 : 0, i % 60 == 30, true);
                }, i -> (float) (-90.0 + i * 1.5), null, net, seed, null)));
        // stress for B: a hand that keeps running towards +x while it looks at the passers-by, correcting its keys
        list.add(new Case("umano che corregge i tasti a mano (riflesso 1-5 tick, errore 8 gradi)", false,
                (net, seed) -> handFix(net, seed, 8.0, 1, 5)));
        list.add(new Case("esperto che corregge i tasti a mano (riflesso 0-2 tick, errore 3 gradi)", false,
                (net, seed) -> handFix(net, seed, 3.0, 0, 2)));
        // the declared limit: the strict correction moves with the sent yaw and the user's keys (vanilla physics)
        list.add(new Case("AURA con correzione strict (limite: fisica vanilla)", false,
                (net, seed) -> aura(net, seed, 3, false)));

        // ---- cheats ----
        list.add(new Case("AURA silenziosa senza correzione", true, (net, seed) -> aura(net, seed, 0, false)));
        list.add(new Case("AURA silenziosa senza correzione, saltando", true, (net, seed) -> aura(net, seed, 0, true)));
        list.add(new Case("AURA con MoveFix, tasti corretti dichiarati", true,
                (net, seed) -> aura(net, seed, 1, false)));
        list.add(new Case("AURA con MoveFix, tasti corretti dichiarati, saltando", true,
                (net, seed) -> aura(net, seed, 1, true)));
        list.add(new Case("AURA con MoveFix, dichiara i tasti dell'utente", true,
                (net, seed) -> aura(net, seed, 2, false)));
        list.add(new Case("AURA con MoveFix su chi gira attorno, tasti corretti dichiarati", true,
                (net, seed) -> orbit(net, seed, 1)));
        // the targets stay within 30 degrees of the camera: the rounded keys never change, the sent yaw moves with W
        list.add(new Case("AURA con MoveFix a componenti arrotondate, bersagli davanti (limite: i tasti non cambiano)",
                false, (net, seed) -> aura(net, seed, 4, false)));
        list.add(new Case("AURA con MoveFix a componenti arrotondate su chi gira attorno", true,
                (net, seed) -> orbit(net, seed, 4)));
        return list;
    }

    /** A wide floor for the runs that turn anywhere. */
    static World field(String block) {
        return new World().floor(-200, 200, -200, 200, 63, block);
    }

    /** Passers-by along the path towards +x, 1.5 blocks to alternate sides of z = 0.5. */
    static double[][] victims() {
        double[][] v = new double[12][];
        for (int k = 0; k < v.length; k++) {
            v[k] = new double[]{20.0 + k * 30.0, 0.5 + (k % 2 == 0 ? 1.5 : -1.5)};
        }
        return v;
    }

    /** The nearest of {@code v} between {@code min} and {@code max} blocks away, or null. */
    static double[] nearest(Client c, double[][] v, double min, double max) {
        double best = max * max;
        double[] found = null;
        for (double[] p : v) {
            double dx = p[0] - c.x;
            double dz = p[1] - c.z;
            double d = dx * dx + dz * dz;
            if (d < best && d >= min * min) {
                best = d;
                found = p;
            }
        }
        return found;
    }

    /** The yaw that looks from the client at {@code p} (x, z). */
    static float yawTo(Client c, double[] p) {
        return (float) (Math.toDegrees(Math.atan2(p[1] - c.z, p[0] - c.x)) - 90.0);
    }

    static double wrapDeg(double d) {
        d %= 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        } else if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }

    /** A hand on the mouse: a wandering turn with sudden flicks (seeded). */
    private static IntFunction<Float> mouse(long seed) {
        java.util.Random r = new java.util.Random(seed * 104729L + 3L);
        float[] st = {-90f, 0f, 0f};
        return i -> {
            if (st[2] == 0f && r.nextInt(80) == 0) {
                st[2] = (r.nextBoolean() ? 1f : -1f) * (60 + r.nextInt(60));
            }
            float flick = Math.signum(st[2]) * Math.min(Math.abs(st[2]), 35f);
            st[2] -= flick;
            st[1] = (float) (st[1] * 0.85 + r.nextGaussian() * 1.2);
            st[0] += st[1] + flick;
            return st[0];
        };
    }

    /**
     * A hand that aims at {@code point} (null: at {@code free}): it closes half of the gap each tick and trembles.
     */
    private static IntFunction<Float> follow(Client[] cl, java.util.function.Function<Client, double[]> point,
                                             IntFunction<Float> free, long seed) {
        java.util.Random r = new java.util.Random(seed * 7919L + 17L);
        float[] last = {Float.NaN};
        return i -> {
            double[] p = point.apply(cl[0]);
            float to = p != null ? yawTo(cl[0], p) : free.apply(i);
            if (Float.isNaN(last[0])) {
                last[0] = to;
            }
            last[0] += (float) (wrapDeg(to - last[0]) * 0.5 + r.nextGaussian() * 0.5);
            return last[0];
        };
    }

    /** The silent aura on the passers-by (see {@link SilentAura}), the user running towards +x. */
    private static Bench.Result aura(Bench.Net net, long seed, int fix, boolean jump) {
        double[][] v = victims();
        return go(flat(), 0.5, 64, 0.5, 900, i -> Client.Input.of(1, 0, jump, true),
                i -> (float) (-90.0 + 4.0 * Math.sin(i / 70.0)), new SilentAura(fix, (c, t) -> nearest(c, v, 0.0, 6.0)),
                net, seed, null);
    }

    /**
     * The silent aura with the corrected keys on a fighter that circles the user at 3 blocks and turns back every few
     * seconds; the user runs towards +x and looks ahead.
     */
    private static Bench.Result orbit(Bench.Net net, long seed, int fix) {
        java.util.Random r = new java.util.Random(seed * 6151L + 19L);
        double[] st = {r.nextDouble() * 360.0, 1.0, 60 + r.nextInt(60), -1};
        return go(flat(), 0.5, 64, 0.5, 900, i -> Client.Input.of(1, 0, false, true),
                i -> (float) (-90.0 + 4.0 * Math.sin(i / 70.0)), new SilentAura(fix, (c, t) -> {
                    if (t != st[3]) {
                        st[3] = t;
                        if (--st[2] <= 0) {
                            st[1] = -st[1];
                            st[2] = 60 + r.nextInt(60);
                        }
                        st[0] += st[1] * (2.0 + r.nextDouble() * 2.0);
                    }
                    double a = Math.toRadians(st[0]);
                    return new double[]{c.x + 3.0 * Math.cos(a), c.z + 3.0 * Math.sin(a)};
                }), net, seed, null);
    }

    private static Bench.Result handFix(Bench.Net net, long seed, double sigma, int delayMin, int delayMax) {
        HandFix h = new HandFix(seed, sigma, delayMin, delayMax);
        double[][] v = victims();
        return go(flat(), 0.5, 64, 0.5, 900, h,
                follow(h.cl, c -> nearest(c, v, 0.0, 6.0), i -> (float) (-90.0 + 4.0 * Math.sin(i / 70.0)), seed),
                null, net, seed, c -> h.cl[0] = c);
    }

    /**
     * A silent aura: it aims at its target and sends that yaw. fix 0 = moves with the
     * camera (no correction); 1 = moves with the sent yaw and the corrected keys, and declares them; 2 = the same
     * movement, the key packet keeps the user's keys; 3 = strict: the sent yaw with the user's keys; 4 = like 1, but
     * the keys come from the user's turned and rounded one by one.
     */
    private static final class SilentAura implements Bench.Cheat {
        final int fix;
        /** the target at this tick (x, z), or null */
        final java.util.function.BiFunction<Client, Integer, double[]> target;

        SilentAura(int fix, java.util.function.BiFunction<Client, Integer, double[]> target) {
            this.fix = fix;
            this.target = target;
        }

        @Override
        public void apply(Client c, Client.Input in, int tick) {
            // the movement is chosen in silent(): nothing after the tick
        }

        @Override
        public Bench.Silent silent(Client c, Client.Input in, int tick) {
            double[] p = target.apply(c, tick);
            if (p == null) {
                return null;
            }
            // the rotation of the aura, rounded to the mouse's quantum like the real ones
            float sent = c.yaw + (float) (Math.round(wrapDeg(yawTo(c, p) - c.yaw) / 0.15) * 0.15);
            Bench.Silent s = new Bench.Silent();
            s.sent = sent;
            s.moveWithSent = fix > 0;
            if (fix == 1 || fix == 2) {
                s.keys = corrected(in, c.yaw, sent);
            } else if (fix == 4) {
                s.keys = components(in, c.yaw, sent);
            }
            s.declareMoved = fix == 1 || fix == 4;
            return s;
        }
    }

    /** The movement correction: of the 8 key sets, the one whose direction under {@code sent} is nearest the user's. */
    static Client.Input corrected(Client.Input in, float camera, float sent) {
        if (in.forward == 0f && in.strafe == 0f) {
            return in;
        }
        double phi = Math.toDegrees(Math.atan2(-Math.signum(in.strafe), Math.signum(in.forward)));
        return keysOf(Math.round(wrapDeg(camera + phi - sent) / 45.0) * 45.0, in);
    }

    /** The other movement correction: the user's keys turned by the gap between the yaws, each rounded on its own. */
    static Client.Input components(Client.Input in, float camera, float sent) {
        double m = Math.hypot(in.forward, in.strafe);
        if (m == 0.0) {
            return in;
        }
        double phi = Math.toRadians(Math.toDegrees(Math.atan2(-in.strafe, in.forward)) + camera - sent);
        Client.Input out = Client.Input.of((float) Math.round(m * Math.cos(phi)), (float) Math.round(-m * Math.sin(phi)),
                in.jump, in.sprint);
        out.sneak = in.sneak;
        out.item = in.item;
        return out;
    }

    /** The keys of a direction from the yaw (W 0, W+A -45, A -90, S 180, D 90), the rest from {@code like}. */
    static Client.Input keysOf(double phi, Client.Input like) {
        double rad = Math.toRadians(phi);
        Client.Input out = Client.Input.of((float) Math.round(Math.cos(rad)), (float) -Math.round(Math.sin(rad)),
                like.jump, like.sprint);
        out.sneak = like.sneak;
        out.item = like.item;
        return out;
    }

    /**
     * stress for B: a hand that keeps running towards +x while it looks at the passers-by and changes the
     * keys by itself. It reads the sector from what it saw last tick, misjudges each edge by {@code sigma} degrees and
     * presses {@code delayMin..delayMax} ticks late.
     */
    private static final class HandFix implements IntFunction<Client.Input> {
        final Client[] cl = new Client[1];
        final java.util.Random rnd;
        final double sigma;
        final int delayMin;
        final int delayMax;
        double bias;
        double phi;
        double pending = Double.NaN;
        int at;

        HandFix(long seed, double sigma, int delayMin, int delayMax) {
            this.rnd = new java.util.Random(seed * 1299709L + 29L);
            this.sigma = sigma;
            this.delayMin = delayMin;
            this.delayMax = delayMax;
            this.bias = rnd.nextGaussian() * sigma;
        }

        @Override
        public Client.Input apply(int i) {
            double seen = Math.round(wrapDeg(-90.0 - cl[0].yaw + bias) / 45.0) * 45.0;
            if (Math.abs(wrapDeg(seen - phi)) < 1.0e-6) {
                pending = Double.NaN;
            } else if (Double.isNaN(pending) || Math.abs(wrapDeg(seen - pending)) > 1.0e-6) {
                pending = seen;
                at = i + delayMin + rnd.nextInt(delayMax - delayMin + 1);
            }
            if (!Double.isNaN(pending) && i >= at) {
                phi = pending;
                pending = Double.NaN;
                bias = rnd.nextGaussian() * sigma;
            }
            return keysOf(phi, Client.Input.of(1, 0, false, true));
        }
    }

    /** -Dmovefix.debug=true: every chain of 3 or more links, with the yaw's turn and the interval's width. */
    static final boolean FIX_DEBUG = Boolean.getBoolean("movefix.debug");

    /**
     * A: the clean ticks and the gap of the movement's yaw; B: the chains of key changes by length, why the chains of
     * 3 or more ended (1 no keys, 2 not adjacent or not against, 3 out of the sector, 4 does not fit, 5 not judged,
     * 6 turned back),
     * the changes that broke a chain, the highest proof and B's flags.
     */
    private static String fixSummary(List<double[]> events) {
        int clean = 0;
        int off = 0;
        int[] gap = new int[5];
        int[][] chains = new int[2][4];
        int[][] why = new int[2][7];
        int[] broke = new int[2];
        int[] flags = new int[2];
        double[] best = new double[2];
        StringBuilder[] links = {new StringBuilder(), new StringBuilder()};
        StringBuilder debug = new StringBuilder();
        synchronized (events) {
            for (double[] e : events) {
                if (e[0] == 0) {
                    clean++;
                    double g = Math.abs(e[1]);
                    gap[Double.isNaN(g) ? 4 : g < 0.5 ? 0 : g < 2.0 ? 1 : g < 10.0 ? 2 : 3]++;
                    if (g >= 2.0 && e[2] >= 3.0e-4) {
                        off++;
                    }
                } else if (e[0] == 2) {
                    int k = (int) e[5];
                    if (e[1] == 1) {
                        links[k].setLength(0);
                    }
                    links[k].append(String.format(java.util.Locale.ROOT, " %.1f/%.1f", e[2], e[3]));
                    best[k] = Math.max(best[k], e[4]);
                } else if (e[0] == 3) {
                    broke[(int) e[2]]++;
                } else if (e[0] == 4) {
                    flags[(int) e[2]]++;
                } else {
                    int k = (int) e[3];
                    chains[k][Math.min(4, (int) e[1]) - 1]++;
                    if (e[1] >= 3) {
                        why[k][(int) e[2]]++;
                        if (FIX_DEBUG) {
                            debug.append(System.lineSeparator()).append("        ").append(k == 0 ? "22.5" : "30")
                                    .append(": chain ").append((int) e[1]).append(" (").append((int) e[2])
                                    .append("): turn/interval").append(links[k]);
                        }
                    }
                    links[k].setLength(0);
                }
            }
        }
        StringBuilder out = new StringBuilder(String.format("A: clean ticks %d, gap <0.5/0.5-2/2-10/10+/n.a."
                + " %d/%d/%d/%d/%d, silent %d", clean, gap[0], gap[1], gap[2], gap[3], gap[4], off));
        for (int k = 0; k < 2; k++) {
            out.append(String.format(java.util.Locale.ROOT, "%n      B at %s: chains 1/2/3/4+ %d/%d/%d/%d, end of the 3+"
                            + " %d/%d/%d/%d/%d/%d, broken %d, max proof %.1f, flags %d", k == 0 ? "22.5" : "30",
                    chains[k][0], chains[k][1], chains[k][2], chains[k][3], why[k][1], why[k][2], why[k][3],
                    why[k][4], why[k][5], why[k][6], broke[k], best[k], flags[k]));
        }
        return out.append(debug).toString();
    }

    private static int gauss(java.util.Random r, double mean, double sigma) {
        return (int) Math.max(0, Math.round(mean + r.nextGaussian() * sigma));
    }

    /** Platform x -6..0 at y 63; the bridge grows towards +x along z = 0 (walking backwards, yaw 90). */
    static World bridgeWorld() {
        return new World().floor(-6, 0, -2, 2, 63, "STONE");
    }

    /** Platforms 4 blocks long with 2-block gaps at the same height (sprinting towards +x, yaw -90). */
    static World parkourWorld() {
        World w = new World();
        for (int k = 0; k < 30; k++) {
            w.floor(k * 6, k * 6 + 3, -2, 2, 63, "STONE");
        }
        return w;
    }

    private static Bench.Result bridge(Bench.Net net, long seed, Bridger b) {
        return go(bridgeWorld(), -2.5, 64, 0.5, 1200, b, i -> 90f, b, net, seed, c -> b.cl[0] = c);
    }

    private static Bench.Result parkour(Bench.Net net, long seed, Jumper j) {
        return go(parkourWorld(), 0.5, 64, 0.5, 900, j, i -> -90f, null, net, seed, c -> j.cl[0] = c);
    }

    /**
     * k on the client side, with the server's own helper: ticks before the box loses its support without shift and
     * without jump, from the client's state at the start of the tick and its world.
     */
    static int clientK(Client c, Client.Input in, float yaw, boolean jump) {
        dev.prisma.ac.physics.PlayerPhysics.State s = new dev.prisma.ac.physics.PlayerPhysics.State();
        s.x = c.x;
        s.y = c.y;
        s.z = c.z;
        s.vx = c.vx;
        s.vy = c.vy;
        s.vz = c.vz;
        s.onGround = c.onGround;
        dev.prisma.ac.physics.PlayerPhysics.Input keys = new dev.prisma.ac.physics.PlayerPhysics.Input();
        keys.forward = in.forward;
        keys.strafe = in.strafe;
        keys.sprinting = in.sprint;
        keys.yaw = yaw;
        dev.prisma.ac.physics.CollisionSnapshot w = dev.prisma.ac.physics.CollisionSnapshot.build(
                new BenchBlocks(c.world), c.x, c.y, c.z, 0L, null);
        int t = dev.prisma.ac.physics.EdgeTiming.ticksToFall(s, keys, new dev.prisma.ac.physics.PlayerPhysics.Env(),
                new dev.prisma.ac.physics.PlayerPhysics.Variant(0, true, false, false), w, 6);
        return jump ? dev.prisma.ac.physics.EdgeTiming.jumpK(t) : dev.prisma.ac.physics.EdgeTiming.shiftK(t);
    }

    /**
     * Bridges walking backwards along z = 0: presses shift when k reaches the cycle's target (or holds it all the
     * time), places the next block once at the edge, releases shift {@code relMin..relMax} ticks after the block.
     */
    private static final class Bridger implements IntFunction<Client.Input>, Bench.Cheat {
        final Client[] cl = new Client[1];
        final java.util.Random rnd;
        final java.util.function.ToIntFunction<java.util.Random> targets;
        final int relMin;
        final int relMax;
        final boolean hold;
        boolean sneaking;
        int target;
        int releaseAt = -1;
        int nextX = 1;
        boolean placeNow;

        Bridger(long seed, java.util.function.ToIntFunction<java.util.Random> targets, int relMin, int relMax,
                boolean hold) {
            this.rnd = new java.util.Random(seed * 7919L + 18L);
            this.targets = targets;
            this.relMin = relMin;
            this.relMax = relMax;
            this.hold = hold;
            this.target = targets.applyAsInt(rnd);
        }

        @Override
        public Client.Input apply(int i) {
            placeNow = false;
            if (nextX > 60) {
                // the bridge is long enough: stand still, crouched, at its end
                Client.Input still = Client.Input.of(0, 0, false, false);
                still.sneak = true;
                return still;
            }
            Client.Input in = Client.Input.of(-1, 0, false, false);
            Client c = cl[0];
            if (c == null || !c.onGround) {
                in.sneak = sneaking || hold;
                return in;
            }
            int k = i < 10 ? dev.prisma.ac.physics.EdgeTiming.UNKNOWN : clientK(c, in, 90f, false);
            if (sneaking || hold) {
                if (k == 0 && releaseAt < 0) {
                    placeNow = true; // at the edge: the block under the next step
                    releaseAt = hold ? -1 : i + relMin + rnd.nextInt(relMax - relMin + 1);
                }
                if (!hold && releaseAt >= 0 && i >= releaseAt) {
                    sneaking = false;
                    releaseAt = -1;
                    target = targets.applyAsInt(rnd);
                }
            } else if (k >= 0 && k <= target) {
                sneaking = true;
            }
            in.sneak = sneaking || hold;
            if (hold && placeNow) {
                releaseAt = -1;
            }
            return in;
        }

        @Override
        public void apply(Client c, Client.Input in, int tick) {
        }

        @Override
        public boolean editsWorld() {
            return true;
        }

        @Override
        public int[] edit(Client c, int tick) {
            if (!placeNow) {
                return null;
            }
            placeNow = false;
            return new int[]{nextX++, 63, 0, 1};
        }
    }

    /** Sprints towards +x and jumps when k reaches the jump's target. */
    private static final class Jumper implements IntFunction<Client.Input> {
        final Client[] cl = new Client[1];
        final java.util.Random rnd;
        final java.util.function.ToIntFunction<java.util.Random> targets;
        int target;

        Jumper(long seed, java.util.function.ToIntFunction<java.util.Random> targets) {
            this.rnd = new java.util.Random(seed * 104729L + 18L);
            this.targets = targets;
            this.target = targets.applyAsInt(rnd);
        }

        @Override
        public Client.Input apply(int i) {
            Client.Input in = Client.Input.of(1, 0, false, true);
            Client c = cl[0];
            if (c == null || !c.onGround) {
                return in;
            }
            int k = i < 10 ? dev.prisma.ac.physics.EdgeTiming.UNKNOWN : clientK(c, in, -90f, true);
            if (k >= 0 && k <= target) {
                in.jump = true;
                target = targets.applyAsInt(rnd);
            }
            return in;
        }
    }

    /** Keys: up to {@code from} running with jump, then the menu (no keys) up to {@code to}, then the given keys. */
    private static IntFunction<Client.Input> pause(int from, int to, float forward, boolean jump, boolean sprint) {
        return i -> i < from ? Client.Input.of(1, 0, true, true)
                : i < to ? Client.Input.of(0, 0, false, false)
                : Client.Input.of(forward, 0, jump, sprint);
    }

    /**
     * 0.12.1 (phase 2): a pool (water or lava) between walls, bottom at y 61, liquid 61-63 from x 0 to 40; at x 41
     * the edge (stone up to 63, you get out above it) and the ground up to x 120.
     */
    private static World pool(boolean lava) {
        World w = new World().floor(-5, 120, -8, 8, 60, "STONE");
        for (int yy = 61; yy <= 64; yy++) {
            w.floor(-5, 120, -8, -6, yy, "STONE");
            w.floor(-5, 120, 6, 8, yy, "STONE");
            w.floor(-5, -1, -5, 5, yy, "STONE");
        }
        for (int yy = 61; yy <= 63; yy++) {
            w.floor(41, 120, -5, 5, yy, "STONE");
        }
        if (lava) {
            w.lava(0, 40, 61, 63, -5, 5);
        } else {
            w.water(0, 40, 61, 63, -5, 5);
        }
        return w;
    }

    /**
     * a deep pool for the bubble columns: bottom at y 60, water from y 61 to {@code top} over x and z -3..3,
     * walls of stone around it and the ground at {@code top} + 1 (stone at y {@code top}, from x -20 to 60 and z -20
     * to 20). Each column {x0, x1, z0, z1, down} rises from its block at the bottom (magma when down is 1, soul sand
     * when 0) to the surface.
     */
    private static World bubblePool(int top, int[]... cols) {
        World w = new World();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                String bottom = "STONE";
                for (int[] c : cols) {
                    if (x >= c[0] && x <= c[1] && z >= c[2] && z <= c[3]) {
                        bottom = c[4] == 1 ? "MAGMA_BLOCK" : "SOUL_SAND";
                    }
                }
                if (bottom.equals("SOUL_SAND")) {
                    w.soulSand(x, 60, z);
                } else {
                    w.block(x, 60, z, bottom);
                }
            }
        }
        for (int x = -20; x <= 60; x++) {
            for (int z = -20; z <= 20; z++) {
                if (Math.abs(x) <= 3 && Math.abs(z) <= 3) {
                    continue;
                }
                w.block(x, top, z, "STONE");
                if (Math.abs(x) <= 4 && Math.abs(z) <= 4) {
                    for (int yy = 61; yy < top; yy++) {
                        w.block(x, yy, z, "STONE");
                    }
                }
            }
        }
        w.water(-3, 3, 61, top, -3, 3);
        for (int[] c : cols) {
            w.bubbles(c[0], c[1], 61, top, c[2], c[3], c[4] == 1);
        }
        return w;
    }

    /**
     * the {@link #pool} channel (water x 0..40, y 61..63, z -5..5) as one bubble column from end to end
     * ({@code down}: pulling down), with air above it. The bench reads the column from its cells, the floor stays stone.
     */
    private static World bubbleChannel(boolean down) {
        return pool(false).bubbles(0, 40, 61, 63, -5, 5, down);
    }

    /** the whole {@link #bubblePool} in columns, up and down like a chessboard. */
    private static int[][] checker() {
        List<int[]> out = new ArrayList<>();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                out.add(new int[]{x, x, z, z, (x + z) & 1});
            }
        }
        return out.toArray(new int[0][]);
    }

    /**
     * a bubble column appears (or goes) under a player floating in a {@link #bubblePool} 66 deep: from
     * 1.5 s the cells of x 0, z 0 become {@code name} ("BUBBLE_UP", "BUBBLE_DOWN", or "WATER": the column goes) from
     * the bottom up, one every 5 ticks (250 ms), as the game spreads a column when soul sand or magma is placed (or
     * taken away) under the water. {@code was}: the column there at the start (-1 none, 0 up, 1 down). The player
     * floats with jump held for 6 s, then swims around.
     */
    private static Bench.Result bubbleChange(Bench.Net net, long seed, String name, int was) {
        World w = was < 0 ? bubblePool(66) : bubblePool(66, new int[]{0, 0, 0, 0, was});
        List<Bench.ServerEdit> edits = new ArrayList<>();
        for (int y = 61; y <= 66; y++) {
            edits.add(new Bench.ServerEdit(1500L + 250L * (y - 61), 0, 0, y, y, 0, 0, name));
        }
        Bench.SERVER_EDITS = edits;
        try {
            return go(w, 0.5, 66, 0.5, 300,
                    i -> Client.Input.of(i < 120 ? 0 : i % 50 < 35 ? 1 : 0, 0, i < 120 || i % 40 < 20, false),
                    i -> i < 120 ? -90f : (float) (-90.0 + (i - 120) * 3.0), null, net, seed, null);
        } finally {
            Bench.SERVER_EDITS = new ArrayList<>();
        }
    }

    /**
     * {@link #pool} with a boat floating at the surface, at z 0.5: a solid box 1.375 wide and 0.5625 high,
     * its bottom at 63.75 (the water at 63.89). The client collides with it like vanilla (Entity.collide also takes
     * the boats), while the server's snapshot has blocks only: the server counts it around its accepted position
     * (Cheat.serverSolids, like the plugin). {@code boatX(t)} is its x at server tick t; the client sees it its
     * latency and 3 interpolation ticks later. The player starts on the bottom at x {@code sx}, z 0.5.
     */
    private static Bench.Result underBoat(Bench.Net net, long seed, double sx, int ticks,
                                          IntFunction<Client.Input> in, IntFunction<Float> yaws,
                                          java.util.function.IntToDoubleFunction boatX,
                                          java.util.function.Consumer<Client> extra) {
        return underBoat(net, seed, sx, ticks, in, yaws, boatX, extra, null);
    }

    /** {@link #underBoat} with the pitch (swimming). */
    private static Bench.Result underBoat(Bench.Net net, long seed, double sx, int ticks,
                                          IntFunction<Client.Input> in, IntFunction<Float> yaws,
                                          java.util.function.IntToDoubleFunction boatX,
                                          java.util.function.Consumer<Client> extra, IntFunction<Float> pitches) {
        return underBoat(pool(false), net, seed, sx, ticks, in, yaws, boatX, extra, pitches);
    }

    /** {@link #underBoat} in the world {@code w}: a {@link #pool} with a bubble column under the boat. */
    private static Bench.Result underBoat(World w, Bench.Net net, long seed, double sx, int ticks,
                                          IntFunction<Client.Input> in, IntFunction<Float> yaws,
                                          java.util.function.IntToDoubleFunction boatX,
                                          java.util.function.Consumer<Client> extra, IntFunction<Float> pitches) {
        int late = 3 + (net.latency + net.jitter / 2 + 49) / 50;
        double half = 1.375 / 2.0;
        IntFunction<World.Box> boatAt = t -> new World.Box(boatX.applyAsDouble(t) - half, 63.75, 0.5 - half,
                boatX.applyAsDouble(t) + half, 63.75 + 0.5625, 0.5 + half, "BOAT");
        World.Box[] shown = new World.Box[1];
        Bench.Cheat boat = new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                // the boat for the client's next tick
                c.world.removeBox(shown[0]);
                shown[0] = boatAt.apply(i + 1 - late);
                c.world.add(shown[0]);
            }

            public boolean editsWorld() {
                return true; // the boat is in the client's world only
            }

            public double[][] serverSolids(int serverTick) {
                World.Box b = boatAt.apply(serverTick);
                return new double[][]{{b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ}};
            }
        };
        return swim(w, sx, 61, 0.5, ticks, in, yaws, pitches, boat, net, seed, c -> {
            shown[0] = boatAt.apply(-late);
            c.world.add(shown[0]);
            if (extra != null) {
                extra.accept(c);
            }
        }, null);
    }

    /** a boat going back and forth on the pool, from x 4 to 25 and back, {@code speed} blocks per tick. */
    private static double drifting(int t, double speed) {
        double p = ((t * speed) % 42.0 + 42.0) % 42.0;
        return p < 21.0 ? 4.0 + p : 25.0 - (p - 21.0);
    }

    /**
     * {@link #pool} of lava with a strider standing on it at z 0.5: a box 0.9 wide and 1.7 high, its
     * bottom at 63.5 (it stands on the lava source as on a half block). A player does not collide with it, but it
     * pushes the player like any mob: Entity.push on the client after each of its ticks while the boxes overlap,
     * also when only the head is under its bottom. The server sees it around its accepted position
     * (Cheat.serverMobs, like the plugin). {@code striderX(t)} is its x at server tick t; the client sees it its
     * latency and 3 interpolation ticks later. The player starts on the bottom at x {@code sx}, z {@code sz}; the
     * {@code cheat} (if any) runs before the push.
     */
    private static Bench.Result underStrider(Bench.Net net, long seed, double sx, double sz, int ticks,
                                             IntFunction<Client.Input> in, IntFunction<Float> yaws,
                                             java.util.function.IntToDoubleFunction striderX, Bench.Cheat cheat) {
        int late = 3 + (net.latency + net.jitter / 2 + 49) / 50;
        double half = 0.45;
        IntFunction<double[]> striderAt = t -> new double[]{striderX.applyAsDouble(t) - half, 63.5, 0.5 - half,
                striderX.applyAsDouble(t) + half, 63.5 + 1.7, 0.5 + half};
        Bench.Cheat pushes = new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                if (cheat != null) {
                    cheat.apply(c, input, i);
                }
                double[] s = striderAt.apply(i - late);
                double hw = c.width / 2.0;
                if (c.x - hw < s[3] && c.x + hw > s[0] && c.y < s[4] && c.y + c.height > s[1]
                        && c.z - hw < s[5] && c.z + hw > s[2]) {
                    double[] push = vanillaPush((s[0] + s[3]) / 2.0 - c.x, (s[2] + s[5]) / 2.0 - c.z);
                    c.vx += push[0];
                    c.vz += push[1];
                }
            }

            public double[][] serverMobs(int serverTick) {
                return new double[][]{striderAt.apply(serverTick)};
            }
        };
        return go(pool(true), sx, 61, sz, ticks, in, yaws, pushes, net, seed, null);
    }

    /**
     * a cheat in the lava of {@link #pool} (feet below the surface, inside the pool): the horizontal
     * speed stretched by {@code factor} up to {@code cap} a tick, {@code rise} added to the vertical one.
     */
    private static Bench.Cheat inLava(double factor, double cap, double rise) {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (c.x < 41.0 && c.y < 63.8) {
                    c.vx *= factor;
                    c.vz *= factor;
                    double speed = Math.hypot(c.vx, c.vz);
                    if (speed > cap) {
                        c.vx *= cap / speed;
                        c.vz *= cap / speed;
                    }
                    c.vy += rise;
                }
            }
        };
    }

    /**
     * a flooded tunnel 2 high towards +x (water at y 61 and 62 from x -4 to 70, z -2 to 2, stone below and
     * at y 63 above). A player floating at the top, feet above 61.2, does not fit standing: the client crouches by
     * itself, and with jump held the 1.5 box stays pressed against the ceiling.
     */
    private static World floodedTunnel() {
        World w = new World().floor(-5, 70, -6, 6, 60, "STONE").floor(-5, 70, -6, 6, 63, "STONE");
        for (int yy = 61; yy <= 62; yy++) {
            w.floor(-5, 70, -6, -3, yy, "STONE");
            w.floor(-5, 70, 3, 6, yy, "STONE");
            w.floor(-5, -5, -2, 2, yy, "STONE");
        }
        w.water(-4, 70, 61, 62, -2, 2);
        return w;
    }

    /**
     * a pool 3 deep (water 61-63 from x 0 to 15, z -1 to 1) that goes on as a flooded tunnel 1 high (water
     * at y 61, stone at 62 and 63) from x 16 to 60; stone all around. Only the SWIMMING pose fits in the tunnel.
     */
    private static World swimTunnel() {
        World w = new World().floor(-5, 65, -6, 6, 60, "STONE");
        for (int yy = 61; yy <= 64; yy++) {
            w.floor(-5, 65, -6, -2, yy, "STONE");
            w.floor(-5, 65, 2, 6, yy, "STONE");
            w.floor(-5, -1, -1, 1, yy, "STONE");
            w.floor(61, 65, -1, 1, yy, "STONE");
        }
        w.floor(16, 60, -1, 1, 62, "STONE").floor(16, 60, -1, 1, 63, "STONE");
        w.water(0, 15, 61, 63, -1, 1);
        w.water(16, 60, 61, 61, -1, 1);
        return w;
    }

    /** {@link #flat} with water 1 deep on it (y 64, x -2 to 300, z -5 to 5): the eyes never go under. */
    private static World shallowWater() {
        World w = flat();
        w.water(-2, 300, 64, 64, -5, 5);
        return w;
    }

    /**
     * a river in steps going down toward +x between walls (z -5 to 5): {@code segments} stretches, each one
     * block lower than the one before, with a source at its start and the level growing toward its end (water and
     * the lava of the Nether by 1, 8 blocks; the lava of the Overworld by 2, 4 blocks). The top layer of stretch k is
     * at y 63 - k, {@code depth} cells deep: the layers under the top one are falling liquid (liquid above them), and
     * the ones next to a wall push down. The last cell of a stretch flows over the edge onto the source below. After
     * the last stretch a bank one block above its liquid, then dry ground.
     */
    private static World river(int segments, int depth, boolean lava, boolean fast) {
        int step = lava && !fast ? 2 : 1;
        int len = 8 / step;
        World w = new World();
        w.fastLava = fast;
        for (int k = 0; k < segments; k++) {
            int x0 = k * len;
            int x1 = x0 + len - 1;
            int top = 63 - k;
            w.floor(x0, x1, -5, 5, top - depth, "STONE");
            for (int y = top - depth; y <= top + 1; y++) {
                w.floor(x0, x1, -6, -6, y, "STONE");
                w.floor(x0, x1, 6, 6, y, "STONE");
            }
            for (int y = top - depth + 1; y <= top; y++) {
                if (lava) {
                    w.lava(x0, x1, y, y, -5, 5);
                } else {
                    w.water(x0, x1, y, y, -5, 5);
                }
            }
            for (int i = 0; i < len; i++) {
                if (i > 0) {
                    w.level(x0 + i, x0 + i, top, top, -5, 5, i * step);
                }
                if (depth > 1) {
                    w.level(x0 + i, x0 + i, top - depth + 1, top - 1, -5, 5, 8);
                }
            }
        }
        // the wall behind the first source
        for (int y = 63 - depth; y <= 64; y++) {
            w.floor(-1, -1, -6, 6, y, "STONE");
        }
        // the bank after the last stretch, one block above its liquid, and the dry ground after it
        int end = segments * len;
        int topLast = 63 - (segments - 1);
        for (int y = topLast - depth + 1; y <= topLast; y++) {
            w.floor(end, end, -5, 5, y, "STONE");
        }
        w.floor(end + 1, end + 60, -6, 6, topLast, "STONE");
        return w;
    }

    /**
     * a puddle on {@link #flat}: a source at (0, 64, 0) and the liquid spread around it in a diamond, the
     * level growing by 1 per block (water and the lava of the Nether, reach 7) or by 2 (the lava of the Overworld,
     * reach 3).
     */
    private static World puddle(boolean lava, boolean fast) {
        World w = flat();
        w.fastLava = fast;
        int step = lava && !fast ? 2 : 1;
        int reach = 7 / step;
        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                int d = Math.abs(x) + Math.abs(z);
                if (d > reach) {
                    continue;
                }
                if (lava) {
                    w.lava(x, x, 64, 64, z, z);
                } else {
                    w.water(x, x, 64, 64, z, z);
                }
                if (d > 0) {
                    w.level(x, x, 64, 64, z, z, d * step);
                }
            }
        }
        return w;
    }

    /**
     * a waterfall: a column of falling water at x 0, z 0 from y 63 to 71 under a source at 72, into a pool
     * (sources at y 61 and 62, x and z -4 to 4, walls around up to y 63). {@code wall}: a column of that block at
     * x -1 from y 63 to 73 next to the waterfall ("STONE": a solid side, the water pushes down; "ICE": ice is not a
     * solid side), or null (a free waterfall). {@code platform}: a ledge at y 72 from x 1 to 4 to dive in from.
     */
    private static World waterfall(String wall, boolean platform) {
        World w = new World().floor(-6, 6, -6, 6, 60, "STONE");
        for (int y = 61; y <= 63; y++) {
            w.floor(-6, 6, -6, -5, y, "STONE");
            w.floor(-6, 6, 5, 6, y, "STONE");
            w.floor(-6, -5, -4, 4, y, "STONE");
            w.floor(5, 6, -4, 4, y, "STONE");
        }
        w.water(-4, 4, 61, 62, -4, 4);
        w.water(0, 0, 63, 72, 0, 0);
        w.level(0, 0, 63, 71, 0, 0, 8);
        if (wall != null) {
            for (int y = 63; y <= 73; y++) {
                w.block(-1, y, 0, wall);
            }
        }
        if (platform) {
            w.floor(1, 4, -1, 1, 72, "STONE");
        }
        return w;
    }

    /**
     * a still pool held over a drop by blocks the water does not flow into (FlowingFluid.getFlow skips a
     * neighbor that blocks motion; the tag blocks_fluid_flow in 26.3): sources at y 63 from x 0 to 7 (bottom at 62);
     * at its edge, x 8, signs (z -5 to -2 and 2 to 3), banners (z -1 to 1) and bottom slabs (z 4 and 5); under the
     * edge a lower pool of sources at y 62 from x 8 to 20 (bottom at 61). Walls around. No cell has a current.
     */
    private static World heldPool() {
        World w = new World().floor(0, 7, -5, 5, 62, "STONE").floor(8, 20, -5, 5, 61, "STONE");
        for (int y = 61; y <= 64; y++) {
            w.floor(-1, 21, -6, -6, y, "STONE");
            w.floor(-1, 21, 6, 6, y, "STONE");
            w.floor(21, 21, -5, 5, y, "STONE");
            if (y >= 62) {
                w.floor(-1, -1, -5, 5, y, "STONE");
            }
        }
        w.water(0, 7, 63, 63, -5, 5);
        w.water(8, 20, 62, 62, -5, 5);
        w.special(8, 8, 63, 63, -5, -2, "OAK_SIGN");
        w.special(8, 8, 63, 63, -1, 1, "WHITE_BANNER");
        w.special(8, 8, 63, 63, 2, 3, "OAK_SIGN");
        w.slab(8, 63, 4);
        w.slab(8, 63, 5);
        return w;
    }

    /**
     * water poured 2 blocks from the player, who stands in a {@link #puddle}: at 1.5 s a source appears at
     * (5, 64, 0) and the water spreads from it, one block every 5 ticks (250 ms): every cell whose level drops (or
     * that gets water) changes at its turn, as the server sends it. The player stands at (3.5, 64, 0.5) for 5 s,
     * then walks around.
     */
    private static Bench.Result spreading(Bench.Net net, long seed) {
        List<Bench.ServerEdit> edits = new ArrayList<>();
        for (int x = -2; x <= 12; x++) {
            for (int z = -7; z <= 7; z++) {
                int before = Math.abs(x) + Math.abs(z);
                int after = Math.abs(x - 5) + Math.abs(z);
                if (after <= 7 && after < Math.min(before, 8)) {
                    edits.add(new Bench.ServerEdit(1500L + 250L * after, x, x, 64, 64, z, z,
                            after == 0 ? "WATER" : "WATER_" + after));
                }
            }
        }
        edits.sort(java.util.Comparator.comparingLong(e -> e.at)); // the bench applies them in order
        Bench.SERVER_EDITS = new ArrayList<>(edits);
        try {
            return go(puddle(false, false), 3.5, 64, 0.5, 300,
                    i -> Client.Input.of(i < 100 ? 0 : i % 50 < 35 ? 1 : 0, 0, false, false),
                    i -> i < 100 ? -90f : (float) (-90.0 + (i - 100) * 2.0), null, net, seed, null);
        } finally {
            Bench.SERVER_EDITS = new ArrayList<>();
        }
    }

    /**
     * a tunnel 1.5 high on the flat ground (top slabs at y 65 from x 6 to 80, walls at z -3 and 3): the
     * standing box does not fit, the crouching one does. The player gets in with shift and can then let it go.
     */
    private static World slabTunnel() {
        World w = flat();
        for (int x = 6; x <= 80; x++) {
            for (int z = -2; z <= 2; z++) {
                w.add(new World.Box(x, 65.5, z, x + 1, 66.0, z + 1, "SLAB"));
            }
            for (int yy = 64; yy <= 65; yy++) {
                w.block(x, yy, -3, "STONE");
                w.block(x, yy, 3, "STONE");
            }
        }
        return w;
    }

    /**
     * 0.12.1 (phase 2): a wall at x 3, from 64 to 73 high, with ladders (or vines) on the west side from 64 to
     * 73 and a platform on top (stone at y 73, towards +x).
     */
    private static World ladderWall(boolean vines) {
        World w = flat();
        for (int yy = 64; yy <= 73; yy++) {
            w.floor(3, 3, -2, 2, yy, "STONE");
        }
        w.floor(4, 60, -2, 2, 73, "STONE");
        if (vines) {
            w.special(2, 2, 64, 73, -2, 2, "VINE");
        } else {
            for (int yy = 64; yy <= 73; yy++) {
                for (int zz = -2; zz <= 2; zz++) {
                    w.ladder(2, yy, zz, 'W');
                }
            }
        }
        return w;
    }

    /** a column of standing scaffolding at x 3, z 0, from 64 to {@code top} (its top face at top + 1). */
    private static World scaffoldTower(int top) {
        World w = flat();
        for (int yy = 64; yy <= top; yy++) {
            w.scaffold(3, yy, 0, false);
        }
        return w;
    }

    /** tower A (x 3, z 0) and tower B (x 6..8, z -1..1), both from 64 to 67, two blocks of air apart. */
    private static World scaffoldTowers() {
        World w = scaffoldTower(67);
        for (int xx = 6; xx <= 8; xx++) {
            for (int zz = -1; zz <= 1; zz++) {
                for (int yy = 64; yy <= 67; yy++) {
                    w.scaffold(xx, yy, zz, false);
                }
            }
        }
        return w;
    }

    /** a floor of standing scaffolding on the stone, x 3..12, z -1..1 at y 64 (its top at 65). */
    private static World scaffoldPlatform() {
        World w = flat();
        for (int xx = 3; xx <= 12; xx++) {
            for (int zz = -1; zz <= 1; zz++) {
                w.scaffold(xx, 64, zz, false);
            }
        }
        return w;
    }

    /** a row of hanging scaffolding (air below it), x 5..30, z -1..1 at height {@code y}. */
    private static World hangingScaffolds(int y) {
        World w = flat();
        for (int xx = 5; xx <= 30; xx++) {
            for (int zz = -1; zz <= 1; zz++) {
                w.scaffold(xx, y, zz, true);
            }
        }
        return w;
    }

    /** a stone ceiling at 65 over x 1..{@code toX}, z -{@code zr}..{@code zr}: a tunnel one block high. */
    private static World lowTunnel(int zr, int toX) {
        World w = flat();
        for (int xx = 1; xx <= toX; xx++) {
            for (int zz = -zr; zz <= zr; zz++) {
                w.block(xx, 65, zz, "STONE");
            }
        }
        return w;
    }

    /** closed trapdoors in the top half of the feet cell (64, their bottom at 64.8125), x0..x1, z -1..1. */
    private static World topTrapdoors(World w, int x0, int x1) {
        for (int xx = x0; xx <= x1; xx++) {
            for (int zz = -1; zz <= 1; zz++) {
                w.trapdoor(xx, 64, zz, true);
            }
        }
        return w;
    }

    /** the tunnel goes on to x 14, and from x 9 to 14 its floor is one block lower (a pit 1 deep). */
    private static World pitUnderCeiling() {
        World w = lowTunnel(1, 14);
        for (int xx = 9; xx <= 14; xx++) {
            for (int zz = -1; zz <= 1; zz++) {
                w.remove(xx, 63, zz);
                w.block(xx, 62, zz, "STONE");
            }
        }
        return w;
    }

    /**
     * {@link #go} from (sx, 64, 0.5) with the server closing trapdoors at head height (65, the bottom
     * half) over x fromX..0, z -1..1, after 1 s: the 1.5 box no longer fits and the pose becomes the crawling one.
     */
    private static Bench.Result crawl(World w, int fromX, double sx, int ticks, IntFunction<Client.Input> in,
                                      IntFunction<Float> yaws, Bench.Cheat cheat, Bench.Net net, long seed,
                                      java.util.function.Consumer<Client> extra) {
        Bench.SERVER_EDITS = new ArrayList<>(List.of(new Bench.ServerEdit(1000L, fromX, 0, 65, 65, -1, 1,
                "TRAPDOOR_BOTTOM")));
        try {
            return go(w, sx, 64, 0.5, ticks, in, yaws, cheat, net, seed, extra);
        } finally {
            Bench.SERVER_EDITS = new ArrayList<>();
        }
    }

    /** The case runs with the packets of the idle vanilla client (Bench.IDLE_PACKETS). */
    /**
     * 0.12.1: the powder snow trap of a Baritone test run. Stone floor 3 deep; 1 s after the start the server turns a 3-wide strip
     * under the running player into powder snow (1 or 2 deep), at 6 s the snow turns into air.
     */
    private static Bench.Result trap(Bench.Net net, long seed, int depth, boolean jump) {
        World w = new World().floor(-40, 420, -40, 40, 60, "STONE");
        for (int yy = 61; yy <= 63; yy++) {
            w.floor(-40, 420, -40, 40, yy, "STONE");
        }
        Bench.SERVER_EDITS = new java.util.ArrayList<>(java.util.Arrays.asList(
                new Bench.ServerEdit(1000L, 2, 30, 64 - depth, 63, -1, 1, "POWDER_SNOW"),
                new Bench.ServerEdit(6000L, 2, 30, 64 - depth, 63, -1, 1, "AIR")));
        try {
            return go(w, 0.5, 64, 0.5, 200, i -> Client.Input.of(1, 0, jump && i > 30 && i % 40 < 20, true), null,
                    null, net, seed, null);
        } finally {
            Bench.SERVER_EDITS = new java.util.ArrayList<>();
        }
    }

    /** 0.12.1: the pit of the course trap: stone up to 62, at 63 powder snow from x 6 to 8 (3x3), stone around it. */
    private static World snowPit() {
        World w = new World().floor(-40, 200, -40, 40, 61, "STONE").floor(-40, 200, -40, 40, 62, "STONE");
        for (int x = -40; x <= 200; x++) {
            for (int z = -40; z <= 40; z++) {
                if (x < 6 || x > 8 || z < -1 || z > 1) {
                    w.block(x, 63, z, "STONE");
                }
            }
        }
        w.special(6, 8, 63, 63, -1, 1, "POWDER_SNOW");
        return w;
    }

    /** a run with what the server sends (Bench.SERVER_PACKETS), then back to nothing. */
    private static Bench.Result withServer(List<Bench.ServerPacket> sent,
                                           java.util.function.Supplier<Bench.Result> run) {
        Bench.SERVER_PACKETS = sent;
        try {
            return run.get();
        } finally {
            Bench.SERVER_PACKETS = new ArrayList<>();
        }
    }

    private static Bench.Result idle(java.util.function.Supplier<Bench.Result> run) {
        Bench.IDLE_PACKETS = true;
        try {
            return run.get();
        } finally {
            Bench.IDLE_PACKETS = false;
        }
    }

    /**
     * The same staircase in the open, as in the user's recording: oak stairs from zMin to zMax (two wide in the
     * recording), no ceiling and no walls, a stone platform at the top. Going down, the client lands on the edge of
     * a step and passes it in the same tick.
     */
    private static World stairsOpen(int zMin, int zMax) {
        World w = flat();
        int top = 80;
        int steps = 14;
        for (int x = -10; x <= 3; x++) {
            for (int below = 64; below < top; below++) {
                w.floor(x, x, zMin - 2, zMax + 2, below, "STONE");
            }
        }
        for (int k = 0; k < steps; k++) {
            int x = 4 + k;
            int y = top - 1 - k;
            for (int z = zMin; z <= zMax; z++) {
                w.add(new World.Box(x, y, z, x + 1, y + 0.5, z + 1, "OAK_STAIRS"));
                w.add(new World.Box(x, y + 0.5, z, x + 0.5, y + 1, z + 1, "OAK_STAIRS"));
            }
            for (int below = 64; below < y; below++) {
                w.floor(x, x, zMin, zMax, below, "STONE");
            }
        }
        return w;
    }

    /**
     * Stairs going down towards +x, one block per block, as in a mined staircase tunnel: each stair is the vanilla
     * shape (bottom half, plus the top half on the -x side, the high side behind the player going down), with a
     * stepped ceiling 3 blocks above each tread. Top landing at y 80, bottom landing at y 66.
     */
    private static World stairsDown() {
        World w = flat();
        int top = 80;
        int steps = 14;
        for (int x = -10; x <= 3; x++) {
            w.floor(x, x, -1, 1, top - 1, "STONE");
            w.floor(x, x, -1, 1, top + 2, "STONE");
            for (int below = 64; below < top - 1; below++) {
                w.floor(x, x, -1, 1, below, "STONE");
            }
        }
        for (int k = 0; k < steps; k++) {
            int x = 4 + k;
            int y = top - 1 - k;
            for (int z = -1; z <= 1; z++) {
                w.add(new World.Box(x, y, z, x + 1, y + 0.5, z + 1, "BRICK_STAIRS"));
                w.add(new World.Box(x, y + 0.5, z, x + 0.5, y + 1, z + 1, "BRICK_STAIRS"));
            }
            for (int below = 64; below < y; below++) {
                w.floor(x, x, -1, 1, below, "STONE");
            }
            w.floor(x, x, -1, 1, y + 3, "STONE");
        }
        int bottom = top - steps;
        for (int x = 4 + steps; x <= 60; x++) {
            w.floor(x, x, -1, 1, bottom - 1, "STONE");
            w.floor(x, x, -1, 1, bottom + 2, "STONE");
            for (int below = 64; below < bottom - 1; below++) {
                w.floor(x, x, -1, 1, below, "STONE");
            }
        }
        return w;
    }

    /** The staircase of "scalinata saltando": a one-block step every block, towards +x. */
    private static World staircase() {
        World w = flat();
        for (int k = 0; k < 30; k++) {
            for (int h = 0; h <= k; h++) {
                w.floor(4 + k, 4 + k, -3, 3, 64 + h, "STONE");
            }
        }
        return w;
    }

    /**
     * 0.12.1: every 60 ticks, standing still on the ground, digs the block under the feet (the server removes it
     * later, or with {@code rejected} does not remove it at all).
     */
    private static Bench.Cheat digUnderFeet(boolean rejected) {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
            }

            public boolean editsWorld() {
                return true;
            }

            public int[] edit(Client c, int i) {
                if (i % 60 == 20 && c.onGround) {
                    return new int[]{(int) Math.floor(c.x), (int) Math.floor(c.y) - 1, (int) Math.floor(c.z),
                            rejected ? 2 : 0};
                }
                return null;
            }
        };
    }

    /** 0.12.1: jumps while holding the key and, as soon as the feet are one block higher, places the block below. */
    private static Bench.Cheat pillar() {
        return new Bench.Cheat() {
            int base = 64;
            boolean placed;

            public void apply(Client c, Client.Input in, int i) {
            }

            public boolean editsWorld() {
                return true;
            }

            public int[] edit(Client c, int i) {
                if (c.onGround) {
                    placed = false;
                    base = (int) Math.round(c.y);
                }
                if (!placed && !c.onGround && c.y >= base + 1.0) {
                    placed = true;
                    return new int[]{(int) Math.floor(c.x), base, (int) Math.floor(c.z), 1};
                }
                return null;
            }
        };
    }

    /** NoJumpDelay: after every tick the delay between jumps goes back to zero (the key stays the real one). */
    private static Bench.Cheat noJumpDelay() {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                c.noJumpDelay = 0;
            }
        };
    }

    /** After the tick, stretches the horizontal displacement (and the velocity) by a factor. */
    /** A mob walking alongside: {x, z} relative to the player, on the {@code side} (+1 / -1) of the path, wobbling. */
    static double[] sideMob(int i, int side) {
        return new double[]{0.15 * Math.sin(i * 0.13), side * (0.5 + 0.08 * Math.sin(i * 0.31))};
    }

    /** Entity.push as the vanilla client applies it to the player, for an entity at {@code dx, dz} from it. */
    static double[] vanillaPush(double dx, double dz) {
        double d = Math.max(Math.abs(dx), Math.abs(dz));
        if (d < 0.01) {
            return new double[]{0.0, 0.0};
        }
        d = Math.sqrt(d);
        dx /= d;
        dz /= d;
        double f = Math.min(1.0, 1.0 / d);
        return new double[]{-dx * f * 0.05, -dz * f * 0.05};
    }

    /**
     * Flat ground; the entities {@code mobs(i)} (positions relative to the player) push the client after each of its
     * ticks (the end of aiStep, where vanilla pushes), on top of {@code cheat} if any. The server sees them in
     * contact until server tick {@code serverUntil} (nearbyPushers).
     */
    private static Bench.Result pushedBy(Bench.Net net, long seed, int ticks, IntFunction<Client.Input> in,
                                         Bench.Cheat cheat, IntFunction<double[][]> mobs, int serverUntil) {
        Bench.Cheat pushes = new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                if (cheat != null) {
                    cheat.apply(c, input, i);
                }
                for (double[] mob : mobs.apply(i)) {
                    double[] push = vanillaPush(mob[0], mob[1]);
                    c.vx += push[0];
                    c.vz += push[1];
                }
            }
        };
        return go(flat(), 0.5, 64, 0.5, ticks, in, null, pushes, net, seed, null, (ctx, tick) -> {
            int n = tick <= serverUntil ? mobs.apply(Math.max(0, Math.min(tick, ticks - 1))).length : 0;
            ctx.nearbyPushers = n;
        });
    }

    private static Bench.Cheat scaleMove(double factor) {
        return scaleMove(factor, Double.POSITIVE_INFINITY);
    }

    /**
     * The same with the horizontal speed capped at {@code cap} blocks per tick. Needed above about 1.1: the factor
     * compounds every tick and in the air (friction 0.91) 0.91 x factor above 1 grows without end, jump after jump,
     * until the simulated world is asked for collisions thousands of blocks wide (the bench never ended).
     */
    private static Bench.Cheat scaleMove(double factor, double cap) {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                c.vx *= factor;
                c.vz *= factor;
                double speed = Math.hypot(c.vx, c.vz);
                if (speed > cap) {
                    c.vx *= cap / speed;
                    c.vz *= cap / speed;
                }
            }
        };
    }

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("lava188")) {
            Lava188.main(args);
            return;
        }
        if (args.length > 0 && args[0].equals("vfp192")) {
            Vfp192.main(args);
            return;
        }
        Bench.Net[] nets = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.STALLS};
        // -Dbench.pings=0,100,300: these pings instead, each one also with a jitter of 0-90 ms
        String pings = System.getProperty("bench.pings");
        if (pings != null) {
            List<Bench.Net> chosen = new ArrayList<>();
            for (String p : pings.split(",")) {
                int ms = Integer.parseInt(p.trim());
                chosen.add(new Bench.Net("ping " + ms, ms, 0, 0, 0));
                chosen.add(new Bench.Net("ping " + ms + " + jitter 0-90ms", ms, 90, 0, 0));
            }
            nets = chosen.toArray(new Bench.Net[0]);
        }
        // -Driptide.off=true: the Riptide model off (checks.riptidephysics.enabled false), the engine of
        // before (the skip "tridente"), for the coverage before and after
        if (Boolean.getBoolean("riptide.off")) {
            org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
            y.set("checks.riptidephysics.enabled", false);
            loadFactory(y);
            System.out.println("Riptide model off (checks.riptidephysics.enabled false)");
        }
        int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 2;
        String only = args.length > 1 ? args[1].toUpperCase(java.util.Locale.ROOT) : null;
        int honestPhysics = 0;
        int honestOld = 0;
        int missed = 0;
        int honestFix = 0;
        StringBuilder report = new StringBuilder();
        List<int[]> edgeEvents = java.util.Collections.synchronizedList(new ArrayList<>());
        dev.prisma.ac.check.world.EdgeTimingCheck.testEvents = edgeEvents::add;
        int limits = 0;
        // runs switched to the 26.x rules outside the "VFP" cases (must stay 0)
        int switchesOthers = 0;
        // the coverage of the currents: ticks seen, judged, not judged for a current (honest cases; and
        // the "corrente" cases alone)
        // [3] not judged for a bubble column, [4] of them for a long step, [5] at the edge of a column;
        // coverBubble: the "bolle" cases alone
        // [6] not judged for the trident, [7] judged with a Riptide launch or spin; coverTrident: the
        // "tridente" cases alone
        long[] coverHonest = new long[8];
        long[] coverCurrent = new long[8];
        long[] coverBubble = new long[8];
        long[] coverTrident = new long[8];
        for (Case c : cases()) {
            if (only != null && !c.name.toUpperCase(java.util.Locale.ROOT).contains(only)) {
                continue;
            }
            Map<String, Integer> merged = new TreeMap<>();
            List<String> msgs = new ArrayList<>();
            String stats = null;
            int fix = 0;
            long[] cover = new long[8];
            int switches = 0;
            edgeEvents.clear();
            // the release window without the server's flag: movements, longest run, fake releases
            int windowMoves = 0;
            int windowLongest = 0;
            int fakeReleases = 0;
            int afterFirst = 0;
            for (Bench.Net net : nets) {
                for (long seed = 1; seed <= seeds; seed++) {
                    Bench.Result r = c.run.run(net, seed);
                    r.flags.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                    windowMoves += r.windowMoves;
                    windowLongest = Math.max(windowLongest, r.windowLongest);
                    fakeReleases += r.fakeReleases;
                    afterFirst += r.flagsAfterFirstRelease;
                    fix += r.aim.getOrDefault("movefix", 0);
                    countCurrents(r.data.getExactEngine().getStats(), cover);
                    if (r.data.getExactEngine().isVfp26()) {
                        switches++;
                    }
                    if (msgs.size() < 3) {
                        for (String m : r.messages) {
                            // honest cases: also why the other checks flagged
                            // and why riptidephysics flagged
                            if ((m.startsWith("physics") || m.startsWith("riptidephysics") || !c.cheat)
                                    && msgs.size() < 3) {
                                msgs.add(m);
                            }
                        }
                    }
                    if (stats == null && net == nets[0]) {
                        stats = String.join(" | ", r.data.getExactEngine().getStats().lines())
                                .replaceAll("&[0-9a-fk-or]", "");
                    }
                }
            }
            // riptidephysics judges the ticks of a Riptide launch or spin: its flags count as physics
            int riptide = merged.getOrDefault("riptidephysics", 0);
            int physics = merged.getOrDefault("physics", 0) + riptide;
            int others = 0;
            for (Map.Entry<String, Integer> e : merged.entrySet()) {
                if (!e.getKey().equals("physics") && !e.getKey().equals("riptidephysics")) {
                    others += e.getValue();
                }
            }
            String verdict;
            int caught = c.catcher == null ? physics : merged.getOrDefault(c.catcher, 0);
            if (c.cheat) {
                verdict = caught > 0 ? "CAUGHT(" + caught + ")" : "MISSED";
            } else {
                verdict = physics == 0 ? "clean" : "FALSE(" + physics + ")";
            }
            // a bounded known limit: what goes over its bound counts as honest flags
            int over = 0;
            if (c.limit && c.limitMax != null) {
                over = physics + afterFirst;
                for (Map.Entry<String, Integer> e : merged.entrySet()) {
                    if (!e.getKey().equals("physics") && !e.getKey().equals("riptidephysics")) {
                        over += Math.max(0, e.getValue() - c.limitMax.getOrDefault(e.getKey(), 0));
                    }
                }
            }
            if (c.limit) {
                limits++; // reported only: a known limit, not counted
                honestOld += over;
            } else if (c.cheat) {
                if (caught == 0) {
                    missed++;
                }
            } else {
                honestPhysics += physics;
                // the honest "tridente" cases count too (the old engine's checks have the release window)
                honestOld += others;
                honestFix += fix;
            }
            System.out.printf("%-44s %s: %-12s others: %s%s%s%n", c.name, c.catcher == null ? "physics" : c.catcher,
                    verdict, others == 0 ? "-" : merged,
                    fix > 0 ? "   movefix: " + fix : "", riptide > 0 ? "   of which riptidephysics: " + riptide : "");
            if (!c.cheat || physics == 0) {
                System.out.println("      engine: " + stats);
            }
            if (c.limit && c.limitMax != null) {
                System.out.println("      known limit bounded to " + c.limitMax + " on the first launch: "
                        + (over == 0 ? "within it" : "OVER IT (" + over + ", of which after the first launch "
                        + afterFirst + ")"));
            }
            if (windowMoves > 0 || fakeReleases > 0) {
                // how long the window a release opens stays open without the server's flag
                System.out.println("      release window without the server's flag: " + windowMoves
                        + " movements, longest run " + windowLongest
                        + (fakeReleases > 0 ? ", fake releases " + fakeReleases + " ("
                        + String.format(java.util.Locale.ROOT, "%.1f", windowMoves / (double) fakeReleases)
                        + " movements each)" : ""));
            }
            if (switches > 0) {
                System.out.println("      26.x rules (ViaFabricPlus?): " + switches + " runs out of " + nets.length * seeds);
            }
            if (!c.name.contains("VFP")) {
                switchesOthers += switches;
            }
            boolean currentCase = c.name.toUpperCase(java.util.Locale.ROOT).contains("CORRENTE");
            if (cover[2] > 0 || currentCase) {
                System.out.println("      coverage: ticks " + cover[0] + ", judged " + cover[1]
                        + ", skipped for a current " + cover[2]);
            }
            boolean bubbleCase = c.name.toUpperCase(java.util.Locale.ROOT).contains("BOLLE");
            if (cover[3] > 0 || bubbleCase) {
                System.out.println("      bubble coverage: ticks " + cover[0] + ", judged " + cover[1]
                        + ", skipped for the bubbles " + cover[3] + " (long step " + cover[4] + ", at the edge "
                        + cover[5] + ")");
            }
            boolean tridentCase = c.name.toUpperCase(java.util.Locale.ROOT).contains("TRIDENTE");
            if (cover[6] > 0 || cover[7] > 0 || tridentCase) {
                System.out.println("      trident coverage: ticks " + cover[0] + ", judged " + cover[1]
                        + ", judged with the trident " + cover[7] + ", skipped for the trident " + cover[6]);
            }
            if (!c.cheat && (!c.limit || c.limitMax != null)) {
                for (int k = 0; k < 8; k++) {
                    coverHonest[k] += cover[k];
                    coverCurrent[k] += currentCase ? cover[k] : 0;
                    coverBubble[k] += bubbleCase ? cover[k] : 0;
                    coverTrident[k] += tridentCase ? cover[k] : 0;
                }
            }
            for (String m : msgs) {
                System.out.println("      " + m);
            }
            if (!edgeEvents.isEmpty()) {
                System.out.println("      edge: " + edgeSummary(edgeEvents));
            }
        }
        // Eagle and automatic parkour have vanilla physics: they must be caught by edgetiming
        int edgeMissed = 0;
        if (only == null || "EAGLE PARKOUR BORDO".contains(only)) {
            System.out.println();
            System.out.println("EDGE (edgetiming; the physics is vanilla)");
            for (Case c : edgeCheats()) {
                Map<String, Integer> merged = new TreeMap<>();
                edgeEvents.clear();
                for (Bench.Net net : nets) {
                    for (long seed = 1; seed <= seeds; seed++) {
                        Bench.Result r = c.run.run(net, seed);
                        r.flags.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                    }
                }
                int edge = merged.getOrDefault("edgetiming", 0);
                String verdict = edge > 0 ? "CAUGHT(" + edge + ")" : (c.cheat ? "MISSED" : "not caught");
                if (c.cheat && edge == 0) {
                    edgeMissed++;
                }
                System.out.printf("%-52s edgetiming: %-10s others: %s%n", c.name, verdict, merged);
                System.out.println("      edge: " + edgeSummary(edgeEvents));
            }
        }
        dev.prisma.ac.check.world.EdgeTimingCheck.testEvents = null;
        // silent rotations seen from the movement (movefix; the other aim checks see synthetic rotations)
        int fixMissed = 0;
        List<double[]> fixEvents = java.util.Collections.synchronizedList(new ArrayList<>());
        dev.prisma.ac.check.movement.MoveFixCheck.testEvents = fixEvents::add;
        // -Dmovefix.set=proof=5,miss=2: other values of checks.movefix without a rebuild (the bench reads the fallbacks)
        String fixSet = System.getProperty("movefix.set");
        if (fixSet != null) {
            org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
            for (String pair : fixSet.split(",")) {
                String[] kv = pair.split("=");
                y.set("checks.movefix." + kv[0].trim(), Double.parseDouble(kv[1].trim()));
            }
            if (Boolean.getBoolean("riptide.off")) {
                y.set("checks.riptidephysics.enabled", false); // keeps the model off
            }
            loadFactory(y);
            System.out.println("movefix with " + fixSet);
        }
        boolean fixSection = only == null || "MOVEFIX".contains(only);
        boolean fixTitle = false;
        for (Case c : moveFixCases()) {
            if (!fixSection && !c.name.toUpperCase(java.util.Locale.ROOT).contains(only)) {
                continue;
            }
            if (!fixTitle) {
                fixTitle = true;
                System.out.println();
                System.out.println("MOVEFIX (silent rotations seen from the movement)");
            }
            Map<String, Integer> merged = new TreeMap<>();
            List<String> msgs = new ArrayList<>();
            int fix = 0;
            fixEvents.clear();
            for (Bench.Net net : nets) {
                for (long seed = 1; seed <= seeds; seed++) {
                    Bench.Result r = c.run.run(net, seed);
                    r.flags.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                    fix += r.aim.getOrDefault("movefix", 0);
                    for (String m : r.messages) {
                        if ((m.startsWith("movefix") || !c.cheat) && msgs.size() < 3) {
                            msgs.add(m);
                        }
                    }
                }
            }
            String verdict;
            if (c.cheat) {
                verdict = fix > 0 ? "CAUGHT(" + fix + ")" : "MISSED";
                if (fix == 0 && Bench.V1211) {
                    // 1.21.1 sends no keys: movefix reads only declared keys (the declared limit)
                    verdict = "limit";
                } else if (fix == 0) {
                    fixMissed++;
                }
            } else {
                verdict = fix == 0 ? "clean" : "FALSE(" + fix + ")";
                honestFix += fix;
                for (Map.Entry<String, Integer> e : merged.entrySet()) {
                    if (e.getKey().equals("physics")) {
                        honestPhysics += e.getValue();
                    } else {
                        honestOld += e.getValue();
                    }
                }
            }
            System.out.printf("%-68s movefix: %-10s others: %s%n", c.name, verdict, merged.isEmpty() ? "-" : merged);
            System.out.println("      " + fixSummary(fixEvents));
            for (String m : msgs) {
                System.out.println("      " + m);
            }
        }
        dev.prisma.ac.check.movement.MoveFixCheck.testEvents = null;
        // saves from falls by hand and by a module (AutoMLG) have vanilla physics: judged by clutch
        int clutchFalse = 0;
        int clutchMissed = 0;
        if (only == null || "MLG CLUTCH AUTOMLG".contains(only)) {
            int[] mlg = ClutchBench.run(nets, seeds);
            clutchFalse = mlg[0];
            clutchMissed = mlg[1];
        }
        // noclip crawling under trapdoors, and the cheats that pass through walls
        int noclipFalse = 0;
        int noclipMissed = 0;
        if (only == null || "NOCLIP".contains(only)) {
            int[] nc = NoClipBench.run(nets, seeds);
            noclipFalse = nc[0];
            noclipMissed = nc[1];
        }
        System.out.println();
        if (limits > 0) {
            System.out.println("KNOWN LIMITS (reported, not counted): " + limits + " cases \"[limite noto]\"");
        }
        System.out.println("COVERAGE currents, honest cases: ticks " + coverHonest[0] + ", judged " + coverHonest[1]
                + ", skipped for a current " + coverHonest[2] + "; only the \"corrente\" cases: ticks " + coverCurrent[0]
                + ", judged " + coverCurrent[1] + ", skipped for a current " + coverCurrent[2]);
        System.out.println("COVERAGE bubbles, honest cases: ticks " + coverHonest[0] + ", judged " + coverHonest[1]
                + ", skipped for the bubbles " + coverHonest[3] + " (long step " + coverHonest[4] + ", at the edge "
                + coverHonest[5] + "); only the \"bolle\" cases: ticks " + coverBubble[0] + ", judged "
                + coverBubble[1] + ", skipped for the bubbles " + coverBubble[3] + " (long step " + coverBubble[4]
                + ", at the edge " + coverBubble[5] + ")");
        System.out.println("COVERAGE trident, honest cases: ticks " + coverHonest[0] + ", judged " + coverHonest[1]
                + ", judged with the trident " + coverHonest[7] + ", skipped for the trident " + coverHonest[6]
                + "; only the \"tridente\" cases: ticks " + coverTrident[0] + ", judged " + coverTrident[1]
                + ", judged with the trident " + coverTrident[7] + ", skipped for the trident " + coverTrident[6]);
        System.out.println("HONEST: physics flags " + honestPhysics + ", flags of the other checks " + honestOld
                + ", movefix flags " + honestFix + ", flags on the MLGs by hand " + clutchFalse
                + ", flags in the noclip test " + noclipFalse
                + "   CHEATS missed by physics: " + missed + "   by edgetiming: " + edgeMissed
                + "   by movefix: " + fixMissed + "   by clutch: " + clutchMissed + "   in the noclip test: "
                + noclipMissed + "   switches to the 26.x rules outside the VFP cases: " + switchesOthers);
        // exit code for CI: honest flags or missed cheats fail the build
        System.exit(honestPhysics + honestOld + honestFix + missed + edgeMissed + fixMissed + clutchFalse
                + clutchMissed + noclipFalse + noclipMissed + switchesOthers == 0 ? 0 : 1);
    }

    /**
     * adds to {@code cover} the ticks the engine saw, the ones it judged and the ones it did not judge for a
     * current (a reason with "corrente" or "current" in it). And the ones not judged for a bubble column
     * ("bolle", "bubble"), of them the long steps and the edges.
     */
    private static void countCurrents(dev.prisma.ac.physics.ExactEngine.Stats st, long[] cover) {
        cover[0] += st.ticks();
        cover[1] += st.judged();
        cover[7] += st.riptideJudged();
        for (Map.Entry<String, Long> e : st.reasons().entrySet()) {
            String k = e.getKey().toLowerCase(java.util.Locale.ROOT);
            // not judged for the trident (the engine of before, a launch out of the model, the elytra)
            if (k.contains("tridente") || k.contains("trident") || k.contains("riptide")) {
                cover[6] += e.getValue();
            }
            if (k.contains("corrente") || k.contains("current")) {
                cover[2] += e.getValue();
            }
            if (k.contains("bolle") || k.contains("bubble")) {
                cover[3] += e.getValue();
                if (k.contains("passo lungo") || k.contains("long step")) {
                    cover[4] += e.getValue();
                }
                if (k.contains("al bordo") || k.contains("edge")) {
                    cover[5] += e.getValue();
                }
            }
        }
    }

    /**
     * Loads {@code y} into the factory settings the checks read (Check.FACTORY), as the server does on a reload. Issue
     * 177: shared by -Dmovefix.set and -Driptide.off.
     */
    private static void loadFactory(org.bukkit.configuration.file.YamlConfiguration y) {
        try {
            java.lang.reflect.Field f = dev.prisma.ac.check.Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            ((dev.prisma.ac.Settings) f.get(null)).load(new dev.prisma.ac.compat.BukkitConfigView(y));
        } catch (ReflectiveOperationException broken) {
            throw new IllegalStateException(broken);
        }
    }

    /** k of the shift starts (Eagle cycles) and of the jumps, and the release delays after the block. */
    private static String edgeSummary(List<int[]> events) {
        int[] shiftK = new int[5];
        int[] jumpK = new int[5];
        int[] release = new int[4];
        int cycles = 0;
        int jumps = 0;
        synchronized (events) {
            for (int[] e : events) {
                if (e[0] == 0) {
                    cycles++;
                    shiftK[Math.min(4, e[1])]++;
                    release[Math.min(3, e[2])]++;
                } else {
                    jumps++;
                    jumpK[Math.min(4, e[1])]++;
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (cycles > 0) {
            sb.append(String.format("cycles %d, shift k 0/1/2/3: %d/%d/%d/%d, release after the block 0/1/2/3+: %d/%d/%d/%d",
                    cycles, shiftK[0], shiftK[1], shiftK[2], shiftK[3], release[0], release[1], release[2], release[3]));
        }
        if (jumps > 0) {
            sb.append(sb.length() > 0 ? "; " : "").append(String.format("jumps %d, k 0/1/2/3: %d/%d/%d/%d",
                    jumps, jumpK[0], jumpK[1], jumpK[2], jumpK[3]));
        }
        return sb.length() == 0 ? "no event" : sb.toString();
    }
}
