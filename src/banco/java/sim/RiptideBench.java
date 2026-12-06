package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Riptide launches and spins in the exact engine (cases of bancoFisica: the honest ones named "tridente",
 * the cheats "TRIDENTE"; the filter {@code TRIDENTE} runs them all).
 *
 * The client launches as TridentItem.releaseUsing does (see {@link Client}); the server runs the launch on the
 * RELEASE_USE and spins 20 of its ticks, its flag reaching the client a ping later (see {@link Bench#run}). The
 * trident is in the main hand. Run them on 26.3 with {@code JAVA_TOOL_OPTIONS=-Dbench.v26=true} and on 1.21.1 with
 * {@code JAVA_TOOL_OPTIONS="-Dbench.v1211=true -Dprisma.physics121=true"}; {@code -Dbench.pings=0,100,300} runs them
 * with those pings, each also with a jitter of 0-90 ms; {@code -Driptide.off=true} turns the model off (the skip
 * "tridente" of before) for the coverage before and after.
 */
final class RiptideBench {

    private RiptideBench() {
    }

    /** The pitches of the launches in the water, one per release: level, up, down, straight up and down, and between. */
    private static final float[] PITCHES = {0f, -45f, 45f, -90f, 90f, -20f, 30f, -70f};

    static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                           IntFunction<Float> yaws, IntFunction<Float> pitches, Bench.Cheat cheat, Bench.Net net,
                           long seed, Consumer<Client> extra) {
        IntFunction<Float> look = yaws != null ? yaws : i -> -90f;
        return Bench.run(w, sx, sy, sz, ticks, in, look, cheat, net, true, seed, c -> {
            c.vanilla = true;
            c.elytraWorn = false;
            if (extra != null) {
                extra.accept(c);
            }
        }, null, null, pitches);
    }

    /**
     * The trident in use for {@code hold} ticks every {@code every} from tick {@code first} (released at
     * first + hold + k * every), with the keys of {@code move} (none if null).
     */
    static IntFunction<Client.Input> trident(int first, int every, int hold, IntFunction<Client.Input> move) {
        return i -> {
            Client.Input in = move != null ? move.apply(i) : new Client.Input();
            int k = i - first;
            in.item = k >= 0 && k % every < hold;
            return in;
        };
    }

    /** One value per use of the trident ({@link #trident} with the same first and every), in turn. */
    static IntFunction<Float> perUse(int first, int every, float... values) {
        return i -> values[Math.floorMod(Math.floorDiv(i - first, every), values.length)];
    }

    private static IntFunction<Client.Input> keys(float f, float s, boolean jump, boolean sprint) {
        return i -> Client.Input.of(f, s, jump, sprint);
    }

    /**
     * A lake: water from y 56 to 63 over x and z -40..40 on a stone bottom at y 55, stone walls around it under the
     * ground, the ground (stone at y 63) around it out to 120 blocks. A launch out of the water lands on the ground.
     */
    static World lake() {
        World w = new World();
        w.floor(-41, 41, -41, 41, 55, "STONE");
        w.water(-40, 40, 56, 63, -40, 40);
        for (int y = 56; y <= 62; y++) {
            w.floor(-41, 41, -41, -41, y, "STONE");
            w.floor(-41, 41, 41, 41, y, "STONE");
            w.floor(-41, -41, -40, 40, y, "STONE");
            w.floor(41, 41, -40, 40, y, "STONE");
        }
        for (int x = -120; x <= 120; x++) {
            for (int z = -120; z <= 120; z++) {
                if (Math.abs(x) > 40 || Math.abs(z) > 40) {
                    w.block(x, 63, z, "STONE");
                }
            }
        }
        return w;
    }

    /** {@link PhysicsBench#flat} in the rain (every column rained on, settled before the run). */
    private static World rain() {
        World w = PhysicsBench.flat();
        w.raining = true;
        return w;
    }

    /**
     * The launches in the lake: the trident used for {@code hold} ticks every 80 from tick 20, east and west in turn,
     * at the {@code pitches} in turn; jump held (at the surface) or not (to the bottom, then launches from it).
     */
    private static Bench.Result inLake(World w, int level, int hold, boolean jump, float[] pitches, Bench.Cheat cheat,
                                       Bench.Net net, long seed, Consumer<Client> extra) {
        int every = 80;
        return go(w, 0.5, 62.0, 0.5, 20 + every * pitches.length + 40,
                trident(20, every, hold, keys(0, 0, jump, false)), perUse(20, every, -90f, 90f),
                perUse(20, every, pitches), cheat, net, seed, c -> {
                    c.riptideLevel = level;
                    if (extra != null) {
                        extra.accept(c);
                    }
                });
    }

    /** The launches in the rain on {@code w}, standing, east, every 70 ticks, at the {@code pitches} in turn. */
    private static Bench.Result inRain(World w, int level, int hold, float[] pitches, Bench.Net net, long seed,
                                       Consumer<Client> extra) {
        int every = 70;
        return go(w, 0.5, 64, 0.5, 20 + every * pitches.length + 40, trident(20, every, hold, null), null,
                perUse(20, every, pitches), null, net, seed, c -> {
                    c.riptideLevel = level;
                    if (extra != null) {
                        extra.accept(c);
                    }
                });
    }

    /**
     * The lake with two zombies (boxes 0.6 x 1.95) floating 6 blocks east and west of the start: the launches east
     * and west hit them (the spin bounces back and ends). They push the client when the boxes touch (Entity.push at
     * the end of aiStep) and the server sees them (nearbyPushers, the living entities near).
     */
    private static Bench.Result mobs(Bench.Net net, long seed, Bench.Cheat cheat) {
        double[][] boxes = {{5.7, 61.0, 0.2, 6.3, 62.95, 0.8}, {-5.3, 61.0, 0.2, -4.7, 62.95, 0.8}};
        Bench.Cheat pushes = new Bench.Cheat() {
            public void apply(Client c, Client.Input input, int i) {
                if (cheat != null) {
                    cheat.apply(c, input, i);
                }
                double hw = c.width / 2.0;
                for (double[] s : boxes) {
                    if (c.x - hw < s[3] && c.x + hw > s[0] && c.y < s[4] && c.y + c.height > s[1]
                            && c.z - hw < s[5] && c.z + hw > s[2]) {
                        double[] push = PhysicsBench.vanillaPush((s[0] + s[3]) / 2.0 - c.x, (s[2] + s[5]) / 2.0 - c.z);
                        c.vx += push[0];
                        c.vz += push[1];
                    }
                }
            }

            public double[][] serverMobs(int serverTick) {
                return boxes;
            }
        };
        return inLake(lake(), 3, 12, true, new float[]{0f, 0f, -5f, 5f, 0f, -10f}, pushes, net, seed, c -> {
            for (double[] b : boxes) {
                c.living.add(b);
            }
        });
    }

    /**
     * in the rain under the edge of a roof (x 8-14, y 68): the feet at x 8.0, on the line between a
     * column rained on and a covered one (the server cannot tell the rain there; the client is in the covered one).
     * The trident used every 70 ticks from tick 20, level III; the launches go south and north in turn along the
     * edge (it stays under the feet), at the pitches in turn, when {@code launch}.
     */
    private static Bench.Result roofEdge(Bench.Net net, long seed, boolean launch, Consumer<Client> extra) {
        World w = rain();
        w.floor(8, 14, -40, 40, 68, "STONE");
        return go(w, 8.0, 64, 0.5, 400, trident(20, 70, 12, null), perUse(20, 70, 0f, 180f),
                launch ? perUse(20, 70, 0f, -20f, 10f, -10f, 0f) : null, null, net, seed, c -> {
                    c.riptideLevel = 3;
                    extra.accept(c);
                });
    }

    static List<PhysicsBench.Case> cases() {
        List<PhysicsBench.Case> list = new ArrayList<>();
        // ------------------------------ HONEST ------------------------------
        for (int level = 1; level <= 3; level++) {
            int lv = level;
            String name = lv == 1 ? "I" : lv == 2 ? "II" : "III";
            list.add(new PhysicsBench.Case("tridente: Riptide " + name + " in acqua a galla, 8 inclinazioni", false,
                    (net, seed) -> inLake(lake(), lv, 12, true, PITCHES, null, net, seed, null)));
        }
        list.add(new PhysicsBench.Case("tridente: Riptide III dal fondo del lago (senza salto)", false,
                (net, seed) -> inLake(lake(), 3, 14, false, new float[]{0f, -30f, -60f, -90f, 20f, -15f}, null, net,
                        seed, null)));
        list.add(new PhysicsBench.Case("tridente: nuota a sprint in cerchio e lancia (posa del nuoto)", false,
                (net, seed) -> go(lake(), 0.5, 61.0, 0.5, 640, trident(30, 50, 11, keys(1, 0, false, true)),
                        i -> (float) (-90.0 + i * 1.5), perUse(30, 50, 0f, 15f, -15f, 30f, 5f), null, net, seed,
                        c -> c.riptideLevel = 3)));
        list.add(new PhysicsBench.Case("tridente: Riptide II e III sotto la pioggia, a terra", false,
                (net, seed) -> inRain(rain(), seed % 2 == 0 ? 2 : 3, 12, new float[]{0f, -30f, -60f, -90f, 10f},
                        net, seed, null)));
        list.add(new PhysicsBench.Case("tridente: sotto la pioggia saltando (rilascio a ogni fase del salto)", false,
                (net, seed) -> go(rain(), 0.5, 64, 0.5, 520, trident(15, 37, 12, keys(0, 0, true, false)), null,
                        perUse(15, 37, 0f, -20f, 20f, -45f, 0f, 10f), null, net, seed, c -> c.riptideLevel = 3)));
        list.add(new PhysicsBench.Case("tridente: sotto la pioggia giu' dalla torre, lanci in caduta e in volo", false,
                (net, seed) -> {
                    World w = rain();
                    w.floor(-2, 2, -2, 2, 93, "STONE");
                    return go(w, 2.5, 94, 0.5, 420,
                            trident(15, 40, 12, i -> Client.Input.of(i < 12 ? 1 : 0, 0, false, false)), null,
                            perUse(15, 40, 30f, -30f, 0f, -60f, 45f, -10f, 20f, -45f, 0f, 60f), null, net, seed,
                            c -> c.riptideLevel = 3);
                }));
        list.add(new PhysicsBench.Case("tridente: al bordo della pioggia, dentro e fuori da un tetto", false,
                (net, seed) -> {
                    World w = rain();
                    w.floor(8, 14, -40, 40, 68, "STONE");
                    return go(w, 0.5, 64, 0.5, 640, trident(10, 30, 12, keys(1, 0, false, false)),
                            i -> i % 320 < 160 ? -90f : 90f, perUse(10, 30, 90f, 80f, 90f, 60f), null, net, seed,
                            c -> c.riptideLevel = 3);
                }));
        list.add(new PhysicsBench.Case("tridente: soffitto basso sopra il lago", false, (net, seed) -> {
            World w = lake();
            w.floor(-40, 40, -40, 40, 66, "STONE");
            return inLake(w, 3, 12, true, new float[]{-90f, -45f, -20f, 0f, -60f, 30f}, null, net, seed, null);
        }));
        list.add(new PhysicsBench.Case("tridente: contro un muro (lo spin finisce prima)", false, (net, seed) -> {
            World w = lake();
            for (int y = 56; y <= 72; y++) {
                w.floor(7, 7, -40, 40, y, "STONE");
                w.floor(-7, -7, -40, 40, y, "STONE");
            }
            return inLake(w, 3, 12, true, new float[]{0f, -15f, 10f, -30f, 0f, 20f}, null, net, seed, null);
        }));
        list.add(new PhysicsBench.Case("tridente: contro uno zombie (rimbalzo)", false,
                (net, seed) -> mobs(net, seed, null)));
        list.add(new PhysicsBench.Case("tridente: fuori dal lago sulla riva e di nuovo dentro", false,
                (net, seed) -> go(lake(), 30.5, 62.0, 0.5, 820,
                        trident(20, 80, 12, i -> {
                            int k = Math.floorMod(i - 20, 80);
                            return Client.Input.of(k >= 35 ? 1 : 0, 0, k >= 35 || k < 12, k >= 35);
                        }),
                        i -> Math.floorMod(i - 20, 80) < 25 ? -90f : 90f, perUse(20, 80, -20f, -10f, 0f, -30f, -5f),
                        null, net, seed, c -> c.riptideLevel = 3)));
        list.add(new PhysicsBench.Case("tridente: tra colonne di bolle e una corrente", false, (net, seed) -> {
            World w = lake();
            w.bubbles(6, 7, 56, 63, 0, 1, false);
            w.bubbles(-7, -6, 56, 63, 0, 1, true);
            for (int k = 1; k <= 7; k++) {
                w.level(14 + k, 14 + k, 63, 63, -40, 40, k);
            }
            return inLake(w, 3, 12, true, new float[]{0f, 20f, -10f, 45f, 0f, 10f}, null, net, seed, null);
        }));
        list.add(new PhysicsBench.Case("tridente: evento annullato da un plugin (il server non fa lo spin)", false,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                        c -> c.riptideServerCancels = true)));
        list.add(new PhysicsBench.Case("tridente: tridente che si rompe (nessun lancio)", false,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed, c -> c.tridentBreaks = true)));
        list.add(new PhysicsBench.Case("tridente: primo lancio (spinta del livello non ancora vista)", false,
                (net, seed) -> inLake(lake(), 2, 12, true, PITCHES, null, net, seed, c -> c.riptideKnown = false)));
        // launches only the client makes (the server does not launch): the release window must hold
        // while the exact engine explains them, with the rain sure (the window closes on the samples, the engine
        // explains the rest) and uncertain (the window waits for the engine). On 1.21.1 a known limit held to its
        // numbers: the first movement after the join realigns (no position while still), so the first launch of a
        // run, made by the client alone, gives 2-4 speed flags in all; a carry from a release the server never
        // confirmed would give one to every cheat that just joined
        list.add(new PhysicsBench.Case("tridente: solo il client lancia, evento annullato sotto la pioggia", false,
                Bench.V1211, (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> c.riptideServerCancels = true)).bounded(java.util.Map.of("speed", 2)));
        list.add(new PhysicsBench.Case("tridente: solo il client lancia, pioggia appena cominciata per il server",
                false, Bench.V1211, (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net,
                        seed, c -> {
                    c.serverRainUnsettled = true;
                    c.riptideServerCancels = true;
                })).bounded(java.util.Map.of("speed", 2)));
        list.add(new PhysicsBench.Case("tridente: solo il client lancia, uso di 10 tick (il server ne conta 9)", false,
                Bench.V1211, (net, seed) -> inRain(rain(), 3, 10, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> c.riptideServerCancels = true)).bounded(java.util.Map.of("speed", 4)));
        list.add(new PhysicsBench.Case("tridente: solo il client lancia, slot cambiato durante l'uso", false,
                Bench.V1211, (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> {
                    c.heldChangeAtUse = 9;
                    c.riptideServerCancels = true;
                })).bounded(java.util.Map.of("speed", 2)));

        // ------------------------------ CHEATS ------------------------------
        // on 1.21.1 the use count is not known (no tick end): an inflated or turned launch matches
        // neither "no launch" nor "launch f" and stays out of the model there, never a flag (known limit)
        for (double mul : new double[]{1.2, 1.5, 2.0}) {
            list.add(new PhysicsBench.Case("TRIDENTE spinta x" + mul + " in acqua", true, Bench.V1211,
                    (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                            c -> c.cheatRiptideMul = mul)));
        }
        list.add(new PhysicsBench.Case("TRIDENTE spinta x1.5 sotto la pioggia", true, Bench.V1211,
                (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> c.cheatRiptideMul = 1.5)));
        // a known limit: no Riptide = no launch in the model, so physics judges the release tick (one
        // offense of 3 blocks per launch, its buffer wants 3 close together; physics is unchanged in this PR)
        list.add(new PhysicsBench.Case("TRIDENTE lancio senza Riptide (tridente normale)", true, true,
                (net, seed) -> inLake(lake(), 0, 12, true, PITCHES, null, net, seed,
                        c -> c.cheatRiptideNoTrident = true)));
        list.add(new PhysicsBench.Case("TRIDENTE lancio all'asciutto (ne' acqua ne' pioggia)", true,
                (net, seed) -> inRain(PhysicsBench.flat(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> c.cheatRiptideDry = true)));
        // on 1.21.1 the use count is not known (no tick end): a short use is out of the model there
        list.add(new PhysicsBench.Case("TRIDENTE uso corto (5 tick)", true, Bench.V1211,
                (net, seed) -> inLake(lake(), 3, 5, true, PITCHES, null, net, seed,
                        c -> c.cheatRiptideShort = true)));
        list.add(new PhysicsBench.Case("TRIDENTE spinta girata di 30 gradi dalla vista", true, Bench.V1211,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                        c -> c.cheatRiptideYaw = 30f)));
        list.add(new PhysicsBench.Case("TRIDENTE fly durante lo spin (+0.1 in su a tick)", true,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed, c -> c.cheatSpinLift = 0.1)));
        list.add(new PhysicsBench.Case("TRIDENTE speed durante lo spin (x1.3)", true,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                        c -> c.cheatSpinSpeed = 1.3)));
        list.add(new PhysicsBench.Case("TRIDENTE glide durante lo spin (non cade)", true,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                        c -> c.cheatSpinGlide = true)));
        // a known limit: the second push leaves the snapshot grown along the look ("outside the
        // world snapshot"); fly and simulation flag it
        list.add(new PhysicsBench.Case("TRIDENTE seconda spinta a meta' spin senza rilascio", true, true,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed,
                        c -> c.cheatRiptideAgain = 10)));
        list.add(new PhysicsBench.Case("TRIDENTE spinta x1.5 sotto la pioggia e fly nello spin", true,
                (net, seed) -> inRain(rain(), 3, 12, new float[]{-30f, 0f, -60f, 10f}, net, seed, c -> {
                    c.cheatRiptideMul = 1.5;
                    c.cheatSpinLift = 0.08;
                })));
        // a release sent without the launch, the server launching neither (a use shorter on its side),
        // then fly or speed. The window it opens for the old engine's movement checks closes when the server's flag
        // does not come (2 samples); at the edge of a roof (the rain in doubt) also when the exact engine does not
        // explain the release tick as a launch
        list.add(new PhysicsBench.Case("TRIDENTE rilascio finto + fly sotto la pioggia (certo)", true,
                (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed, c -> {
                    c.cheatFakeRelease = true;
                    c.cheatFakeLift = 0.1;
                })));
        list.add(new PhysicsBench.Case("TRIDENTE rilascio finto + fly al bordo di un tetto (incerto)", true,
                (net, seed) -> roofEdge(net, seed, false, c -> {
                    c.cheatFakeRelease = true;
                    c.cheatFakeLift = 0.1;
                })));
        list.add(new PhysicsBench.Case("TRIDENTE rilascio finto + speed in acqua (certo)", true,
                (net, seed) -> inLake(lake(), 3, 12, true, PITCHES, null, net, seed, c -> {
                    c.cheatFakeRelease = true;
                    c.cheatFakeSpeed = 0.6;
                })));
        // a known limit: the client pushes itself as a launch where the server does not launch, at the
        // edge of a roof (the rain in doubt): the exact engine explains it as a launch and the window holds
        list.add(new PhysicsBench.Case("TRIDENTE lancio finto al bordo di un tetto (asciutto, pioggia incerta)", true,
                true, (net, seed) -> roofEdge(net, seed, true, c -> c.cheatRiptideDry = true)));
        // real launches swimming, the spin sped up x3 three ticks before its end, then 15 ticks of speed
        // after the spin, draining as the air does (x0.91) in the water. speed must catch it: it judges there (out of
        // the old engine's model), and the momentum it allows after the window comes only from what the spin can
        // still have. The exact engine does not judge the swim's start and end ticks: physics is not the
        // one that catches it here
        list.add(new PhysicsBench.Case("TRIDENTE fine dello spin x3, poi speed dopo la finestra", true,
                (net, seed) -> go(lake(), 0.5, 61.0, 0.5, 640, trident(30, 50, 11, keys(1, 0, false, true)),
                        i -> (float) (-90.0 + i * 1.5), perUse(30, 50, 0f, 15f, -15f, 30f, 5f), null, net, seed, c -> {
                            c.riptideLevel = 3;
                            c.cheatSpinEndAt = 3;
                            c.cheatSpinEndMul = 3.0;
                            c.cheatAfterTicks = 15;
                        })).caughtBy("speed"));

        // ---------------- launches that end in water, forward and sprint held ----------------
        // the client comes back into the water in the spin pose (eyes at 0.4): it keeps the sprint and starts
        // swimming at once, where the standing eyes would still be out of the water
        float[] looks = {-30f, 0f, 30f};
        float[] shore = {0f, 10f, -10f, 5f, -5f, 20f};
        list.add(new PhysicsBench.Case("tridente: dalla riva nel lago a sprint, nuota subito (sguardo in alto, "
                + "dritto, in basso)", false,
                (net, seed) -> intoWater(rainLake(), 44.5, 64, shore, looks, 0, net, seed, null)));
        list.add(new PhysicsBench.Case("tridente: dalla riva nel lago a sprint e ricarica a galla", false,
                (net, seed) -> intoWater(rainLake(), 44.5, 64, shore, looks, 20, net, seed, null)));
        list.add(new PhysicsBench.Case("tridente: dalla riva giu' nel lago profondo a sprint", false,
                (net, seed) -> intoWater(rainLake(), 44.5, 64, new float[]{30f, 45f, 60f, 25f}, looks, 0, net, seed,
                        null)));
        list.add(new PhysicsBench.Case("tridente: dal lago in alto e di nuovo nel lago a sprint", false,
                (net, seed) -> intoWater(rainLake(), 20.5, 62, new float[]{-20f, -30f, -15f, -40f, -25f, -10f}, looks,
                        0, net, seed, null)));
        for (boolean flowing : new boolean[]{false, true}) {
            String pit = flowing ? "pozza di acqua che scorre (livello 1)" : "pozza profonda un blocco";
            list.add(new PhysicsBench.Case("tridente: " + pit + " in una grotta, a sprint", false,
                    (net, seed) -> intoWater(tarn(flowing), 2.5, 61, TARN_PITCHES, looks, 0, net, seed, null)));
            list.add(new PhysicsBench.Case("tridente: " + pit + " in una grotta, ricarica a galla", false,
                    (net, seed) -> intoWater(tarn(flowing), 2.5, 61, TARN_PITCHES, looks, 20, net, seed, null)));
        }
        // cheats: what the swim rules police, right after a launch that ends in water
        list.add(new PhysicsBench.Case("TRIDENTE nel lago a sprint, sale guardando in basso (+0.03 a tick)", true,
                (net, seed) -> intoWater(rainLake(), 20.5, 62, new float[]{-20f, -30f, -15f, -25f},
                        new float[]{15f, 10f, 20f}, 0, net, seed, c -> c.cheatSwimRise = 0.03)));
        list.add(new PhysicsBench.Case("TRIDENTE nel lago a sprint, nuoto veloce (attrito 0.93)", true,
                (net, seed) -> intoWater(rainLake(), 44.5, 64, shore, looks, 0, net, seed,
                        c -> c.cheatSwimDrag = 0.93)));
        // a known limit on 1.21.1: after a launch the honest player swims with the sprint in the pit too (the spin
        // pose), so this cheat only shows before the first launch; there the keys a 1.21.1 client does not send are
        // guessed (a back key explains the slowdown of the trident use) and the advantage stays under maxAdvantage.
        // The case that stops in the pit after the spin (below) is caught on 1.21.1 too
        list.add(new PhysicsBench.Case("TRIDENTE pozza bassa, sprint senza gli occhi sott'acqua", true, Bench.V1211,
                (net, seed) -> intoWater(tarn(false), 2.5, 61, TARN_PITCHES, looks, 0, net, seed,
                        c -> c.cheatWaterSprint = true)));
        list.add(new PhysicsBench.Case("TRIDENTE pozza bassa, nuoto veloce (attrito 0.93)", true,
                (net, seed) -> intoWater(tarn(false), 2.5, 61, TARN_PITCHES, looks, 0, net, seed,
                        c -> c.cheatSwimDrag = 0.93)));
        list.add(new PhysicsBench.Case("TRIDENTE pozza bassa, sale a galla (+0.03 a tick)", true,
                (net, seed) -> intoWater(tarn(false), 2.5, 61, TARN_PITCHES, new float[]{10f, 20f, 15f}, 0, net, seed,
                        c -> c.cheatSwimRise = 0.03)));
        // after the spin window the player stops in the pit (the swim ends, standing: the eyes out of the
        // water), then forward and sprint again: no sprint in shallow water, only the cheat has it
        list.add(new PhysicsBench.Case("tridente: pozza bassa, dopo lo spin fermo in piedi e di nuovo avanti a sprint",
                false, (net, seed) -> intoWater(tarn(false), 2.5, 61, TARN_PITCHES, looks, 0, 40, net, seed, null)));
        list.add(new PhysicsBench.Case("TRIDENTE pozza bassa, dopo lo spin fermo in piedi, poi sprint senza gli occhi "
                + "sott'acqua", true, (net, seed) -> intoWater(tarn(false), 2.5, 61, TARN_PITCHES, looks, 0, 40, net,
                seed, c -> c.cheatWaterSprint = true)));

        // real launches in the rain with a fly module that sets the velocity every tick of the spin (3
        // across and none up, or 1 across and 1 up): the old engine's checks leave the spin alone, riptidephysics
        // must catch it
        list.add(new PhysicsBench.Case("TRIDENTE velocita' impostata nello spin (3 in orizzontale, dy 0)", true,
                (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed,
                        c -> c.cheatSpinSetSpeed = 3.0)));
        list.add(new PhysicsBench.Case("TRIDENTE velocita' impostata nello spin (1 in orizzontale, salita 1)", true,
                (net, seed) -> inRain(rain(), 3, 12, new float[]{0f, -30f, -60f, -90f, 10f}, net, seed, c -> {
                    c.cheatSpinSetSpeed = 1.0;
                    c.cheatSpinSetRise = 1.0;
                })));
        return list;
    }

    /** the launches in the pit (see {@link #tarn}): up into the ceiling, and west into the wall. */
    private static final float[] TARN_PITCHES = {-90f, -15f, -80f, -30f, -85f, -5f};

    /** the ticks a player stands still in the pit after a launch (see {@link #intoWater}). */
    private static final int STOP_TICKS = 8;

    /**
     * -Driptide.vfp=true: the launches that end in water with a 26.3 client on ViaFabricPlus 1.21.11 (the
     * 26.x physics, protocol 774), as on the live server.
     */
    private static final boolean VFP = Boolean.getBoolean("riptide.vfp");

    /** {@link #lake} in the rain: a launch from the shore lands in the lake, one from the water too. */
    private static World rainLake() {
        World w = lake();
        w.raining = true;
        return w;
    }

    /**
     * a pit one block deep in a cave, as on the live server: stone under it (y 60), the water at y 61 over
     * x -5..20 and z -5..5 (still, or flowing with level 1 all over, so no current), the cave floor around it at y 61
     * (its top above the water), a wall on the west edge of the pit, the cave walls 7 blocks out and a ceiling at
     * y 65.
     */
    static World tarn(boolean flowing) {
        World w = new World();
        w.floor(-12, 27, -12, 12, 60, "STONE");
        w.water(-5, 20, 61, 61, -5, 5);
        if (flowing) {
            w.level(-5, 20, 61, 61, -5, 5, 1);
        }
        for (int x = -12; x <= 27; x++) {
            for (int z = -12; z <= 12; z++) {
                if (x < -5 || x > 20 || Math.abs(z) > 5) {
                    w.block(x, 61, z, "STONE");
                }
                if (x == -12 || x == 27 || Math.abs(z) == 12 || x == -6 && Math.abs(z) <= 6) {
                    for (int y = 62; y <= 64; y++) {
                        w.block(x, y, z, "STONE");
                    }
                }
            }
        }
        w.floor(-12, 27, -12, 12, 65, "STONE");
        return w;
    }

    /**
     * launches west that end in water, forward and sprint always held. The trident is used for 12 ticks
     * every 90 from tick 20, released at the {@code launch} pitches in turn; 6 ticks after the release the player
     * looks at the {@code looks} pitches in turn (swimming up, level, down) and turns east, back toward the start
     * (the shore, the middle of the pit). With {@code reuse} > 0 the trident is used again from {@code reuse} ticks
     * after the release until the next one (charged while afloat).
     */
    private static Bench.Result intoWater(World w, double sx, double sy, float[] launch, float[] looks, int reuse,
                                          Bench.Net net, long seed, Consumer<Client> extra) {
        return intoWater(w, sx, sy, launch, looks, reuse, 0, net, seed, extra);
    }

    /**
     * As above; with {@code stop} > 0 every key is released from {@code stop} ticks after the release for
     * {@link #STOP_TICKS} ticks (the swim ends with the sprint, the player stands), then forward and sprint again.
     */
    private static Bench.Result intoWater(World w, double sx, double sy, float[] launch, float[] looks, int reuse,
                                          int stop, Bench.Net net, long seed, Consumer<Client> extra) {
        int first = 20;
        int every = 90;
        int hold = 12;
        int uses = Math.max(launch.length, looks.length);
        IntFunction<Client.Input> in = i -> {
            int t = Math.floorMod(i - first, every);
            boolean still = stop > 0 && i >= first && t >= hold + stop && t < hold + stop + STOP_TICKS;
            Client.Input k = still ? Client.Input.of(0, 0, false, false) : Client.Input.of(1, 0, false, true);
            k.item = i >= first && (t < hold || reuse > 0 && t >= hold + reuse);
            return k;
        };
        // west (90) up to 6 ticks after the release, then east (-90)
        IntFunction<Float> yaws = i -> i >= first && Math.floorMod(i - first, every) < hold + 6 ? 90f : -90f;
        IntFunction<Float> pitches = i -> {
            int use = Math.max(0, Math.floorDiv(i - first, every));
            return i >= first && Math.floorMod(i - first, every) < hold + 6 ? launch[use % launch.length]
                    : looks[use % looks.length];
        };
        Consumer<dev.prisma.ac.data.PlayerData> setup = Bench.DATA_SETUP;
        if (VFP) {
            Bench.DATA_SETUP = d -> d.setClientProtocol(774);
        }
        try {
            return go(w, sx, sy, 0.5, first + every * uses + 40, in, yaws, pitches, null, net, seed, c -> {
                c.riptideLevel = 3;
                if (VFP) {
                    c.v262 = true;
                }
                if (extra != null) {
                    extra.accept(c);
                }
            });
        } finally {
            Bench.DATA_SETUP = setup;
        }
    }
}
