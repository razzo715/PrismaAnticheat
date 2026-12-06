package sim;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Slow Falling and Levitation in the exact engine (cases of bancoFisica, all named "effetto").
 *
 * The server gives the effects by server tick ({@link Fx}). The server samples them every tick, as WorldSampler and
 * FabricSampler do; the client gets them one latency after the server tick and keeps them until the server removes
 * them, as a vanilla client does. So at the edges the client is a tick or two behind the server, and the engine
 * must try both states. The cheats are on the client only. Run them on 1.21.1 with
 * {@code JAVA_TOOL_OPTIONS="-Dbench.v1211=true -Dprisma.physics121=true"} and the filter {@code EFFETTO}.
 */
final class EffectBench {

    private EffectBench() {
    }

    /** The effects by server tick: Levitation (amplifier) over [levFrom, levTo), Slow Falling over [slowFrom, slowTo). */
    static final class Fx {
        final int amp;
        final int levFrom;
        final int levTo;
        final int slowFrom;
        final int slowTo;

        Fx(int amp, int levFrom, int levTo, int slowFrom, int slowTo) {
            this.amp = amp;
            this.levFrom = levFrom;
            this.levTo = levTo;
            this.slowFrom = slowFrom;
            this.slowTo = slowTo;
        }

        int lev(int k) {
            return k >= levFrom && k < levTo ? amp : -1;
        }

        boolean slow(int k) {
            return k >= slowFrom && k < slowTo;
        }

        boolean any(int k) {
            return lev(k) >= 0 || slow(k);
        }
    }

    private static final int FOREVER = Integer.MAX_VALUE;

    static Fx lev(int amp, int from, int to) {
        return new Fx(amp, from, to, 0, 0);
    }

    static Fx slow(int from, int to) {
        return new Fx(-1, 0, 0, from, to);
    }

    /** The server's sampler at server tick k: the effects now, and the old "last seen" times. */
    private static void server(MovementContext c, Fx fx, int k) {
        long now = Clock.millis();
        int amp = fx.lev(k);
        boolean slow = fx.slow(k);
        c.sampleVerticalEffects(amp, slow, now);
        if (amp >= 0) {
            c.lastLevitationAt = now;
        }
        if (slow) {
            c.lastSlowFallingAt = now;
        }
    }

    static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                           IntFunction<Float> yaws, Fx fx, Bench.Net net, long seed, Consumer<Client> extra) {
        IntFunction<Float> look = yaws != null ? yaws : i -> -90f;
        Bench.VERTICAL_EFFECT = fx::any;
        try {
            return Bench.run(w, sx, sy, sz, ticks, in, look, null, net, true, seed, c -> {
                c.vanilla = true;
                if (extra != null) {
                    extra.accept(c);
                }
            }, (ctx, k) -> server(ctx, fx, k), (c, i) -> {
                // the effect packets of server tick k (sent at 25 + 50k ms) that reached the client before its tick i
                int k = Math.floorDiv(50 * i - 25 - net.latency, 50);
                c.levitation = k >= 0 ? fx.lev(k) : -1;
                c.slowFalling = k >= 0 && fx.slow(k);
            }, null);
        } finally {
            Bench.VERTICAL_EFFECT = null;
        }
    }

    private static IntFunction<Client.Input> keys(float f, float s, boolean jump, boolean sprint) {
        return i -> Client.Input.of(f, s, jump, sprint);
    }

    /**
     * {@link PhysicsBench#flat} with a 5x5 platform at y 93 from x -2 to 2. The cases start at x 2.5 (stand at 94),
     * 0.2 from the east edge: walking east for a few ticks they fall 30 blocks.
     */
    private static World tower() {
        World w = PhysicsBench.flat();
        w.floor(-2, 2, -2, 2, 93, "STONE");
        return w;
    }

    /** Walks off the tower (W for 12 ticks: off the edge after about 8), then no keys. */
    private static IntFunction<Client.Input> offTower() {
        return i -> Client.Input.of(i < 12 ? 1 : 0, 0, false, false);
    }

    /** A wall at x 3 with ladders on its west side from 64 to 73 and a platform on top (as in PhysicsBench). */
    private static World ladderWall() {
        World w = PhysicsBench.flat();
        for (int yy = 64; yy <= 73; yy++) {
            w.floor(3, 3, -2, 2, yy, "STONE");
        }
        w.floor(4, 60, -2, 2, 73, "STONE");
        for (int yy = 64; yy <= 73; yy++) {
            for (int zz = -2; zz <= 2; zz++) {
                w.ladder(2, yy, zz, 'W');
            }
        }
        return w;
    }

    /** A pool of water from x 0 to 40, y 61 to 63, with a way out at x 41 (as in PhysicsBench). */
    private static World pool() {
        World w = new World().floor(-5, 120, -8, 8, 60, "STONE");
        for (int yy = 61; yy <= 64; yy++) {
            w.floor(-5, 120, -8, -6, yy, "STONE");
            w.floor(-5, 120, 6, 8, yy, "STONE");
            w.floor(-5, -1, -5, 5, yy, "STONE");
        }
        for (int yy = 61; yy <= 63; yy++) {
            w.floor(41, 120, -5, 5, yy, "STONE");
        }
        w.water(0, 40, 61, 63, -5, 5);
        return w;
    }

    static List<PhysicsBench.Case> cases() {
        List<PhysicsBench.Case> list = new ArrayList<>();
        // ------------------------------ HONEST ------------------------------
        list.add(new PhysicsBench.Case("effetto caduta lenta: caduta da 30 blocchi", false, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 260, offTower(), null, slow(0, FOREVER), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: comincia e finisce a meta' caduta", false, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 200, offTower(), null, slow(22, 60), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: salti da fermo", false, (net, seed) ->
                go(PhysicsBench.flat(), 0.5, 64, 0.5, 300, keys(0, 0, true, false), null, slow(0, FOREVER), net, seed,
                        null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: bunny hop sprintato col mouse", false, (net, seed) ->
                go(PhysicsBench.flat(), 0.5, 64, 0.5, 400, keys(1, 0, true, true),
                        i -> (float) (-90.0 + Math.sin(i / 11.0) * 30.0), slow(0, FOREVER), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: scala a pioli, su col salto e giu' lasciando i tasti", false,
                (net, seed) -> go(ladderWall(), 1.5, 64, 0.5, 500, i -> i < 120 ? Client.Input.of(0, 0, true, false)
                        : i < 140 ? Client.Input.of(1, 0, false, false) : Client.Input.of(0, 0, false, false),
                        null, slow(0, FOREVER), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: scala a pioli, sale e scende sulla piattaforma", false,
                (net, seed) -> go(ladderWall(), 1.5, 64, 0.5, 400, keys(1, 0, false, false), null, slow(0, FOREVER),
                        net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: in acqua, su col salto e giu' con shift", false,
                (net, seed) -> go(pool(), 2.5, 61, 0.5, 500, i -> {
                    Client.Input in = Client.Input.of(1, (i / 30) % 2 == 0 ? 1 : -1, (i / 50) % 2 == 0, false);
                    in.sneak = !in.jump && i % 7 < 3;
                    return in;
                }, i -> (float) (-90.0 + Math.sin(i / 17.0) * 40.0), slow(0, FOREVER), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta: cade in una ragnatela e ne esce", false, (net, seed) -> {
            World w = PhysicsBench.flat();
            w.floor(-2, 2, -2, 2, 72, "STONE");
            w.web(3, 5, 64, 66, -2, 2);
            return go(w, 0.5, 73, 0.5, 400, keys(1, 0, false, false), null, slow(0, FOREVER), net, seed, null);
        }));
        list.add(new PhysicsBench.Case("effetto levitazione 0 all'aperto, fermo (finisce a meta' salita)", false,
                (net, seed) -> go(PhysicsBench.flat(), 0.5, 64, 0.5, 220, keys(0, 0, false, false), null,
                        lev(0, 10, 70), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto levitazione 1 all'aperto, cammina col mouse (finisce a meta' salita)",
                false, (net, seed) -> go(PhysicsBench.flat(), 0.5, 64, 0.5, 260, keys(1, 0, false, false),
                        i -> (float) (-90.0 + Math.sin(i / 13.0) * 50.0), lev(1, 10, 70), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto levitazione 4 all'aperto, corre e salta (finisce a meta' salita)", false,
                (net, seed) -> go(PhysicsBench.flat(), 0.5, 64, 0.5, 320, keys(1, 0, true, true), null,
                        lev(4, 10, 70), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto levitazione 1 contro un soffitto, cammina", false, (net, seed) -> {
            World w = PhysicsBench.flat();
            w.floor(-10, 80, -4, 4, 67, "STONE");
            return go(w, 0.5, 64, 0.5, 260, keys(1, 0, false, false), null, lev(1, 10, 120), net, seed, null);
        }));
        list.add(new PhysicsBench.Case("effetto levitazione 4 contro un soffitto basso, salta", false, (net, seed) -> {
            World w = PhysicsBench.flat();
            w.floor(-10, 10, -4, 4, 66, "STONE");
            return go(w, 0.5, 64, 0.5, 240, keys(0, 0, true, false), null, lev(4, 10, 120), net, seed, null);
        }));
        list.add(new PhysicsBench.Case("effetto levitazione 1 che comincia mentre cade", false, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 260, offTower(), null, lev(1, 22, 80), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto levitazione 0 su una scala a pioli", false, (net, seed) ->
                go(ladderWall(), 1.5, 64, 0.5, 300, keys(1, 0, false, false), null, lev(0, 10, 120), net, seed,
                        null)));
        list.add(new PhysicsBench.Case("effetto levitazione 1 in acqua (nel liquido non conta), poi esce", false,
                (net, seed) -> go(pool(), 2.5, 61, 0.5, 500, i -> Client.Input.of(i < 40 ? 0 : 1, 0, true, false),
                        null, lev(1, 10, 320), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta e levitazione insieme, poi solo caduta lenta", false,
                (net, seed) -> go(PhysicsBench.flat(), 0.5, 64, 0.5, 300, keys(1, 0, false, false), null,
                        new Fx(1, 10, 50, 10, 130), net, seed, null)));
        list.add(new PhysicsBench.Case("effetto caduta lenta e levitazione insieme, la caduta lenta finisce prima",
                false, (net, seed) -> go(tower(), 2.5, 94, 0.5, 260, offTower(), null, new Fx(0, 30, 90, 0, 60), net,
                        seed, null)));

        // ------------------------------ CHEATS ------------------------------
        list.add(new PhysicsBench.Case("EFFETTO CADUTA LENTA che scende piu' veloce (gravita' 0.02)", true, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 200, offTower(), null, slow(0, FOREVER), net, seed,
                        c -> c.cheatSlowFallGravity = 0.02)));
        list.add(new PhysicsBench.Case("EFFETTO CADUTA LENTA sospeso a mezz'aria", true, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 200, i -> Client.Input.of(i < 12 || i % 40 < 10 ? 1 : 0, 0, false, false),
                        null, slow(0, FOREVER), net, seed, c -> c.cheatHover = true)));
        list.add(new PhysicsBench.Case("EFFETTO LEVITAZIONE 4 che sale meno (80%)", true, (net, seed) ->
                go(PhysicsBench.flat(), 0.5, 64, 0.5, 200, keys(0, 0, false, false), null, lev(4, 10, 100), net, seed,
                        c -> c.cheatLevitationScale = 0.8)));
        list.add(new PhysicsBench.Case("EFFETTO LEVITAZIONE 1 ignorata, resta a terra", true, (net, seed) ->
                go(PhysicsBench.flat(), 0.5, 64, 0.5, 200, keys(1, 0, false, false), null, lev(1, 10, 100), net, seed,
                        c -> c.cheatIgnoreLevitation = true)));
        list.add(new PhysicsBench.Case("EFFETTO LEVITAZIONE 1 ignorata mentre cade", true, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 200, offTower(), null, lev(1, 22, 80), net, seed,
                        c -> c.cheatIgnoreLevitation = true)));
        list.add(new PhysicsBench.Case("EFFETTO LEVITAZIONE 1 sospeso a mezz'aria", true, (net, seed) ->
                go(tower(), 2.5, 94, 0.5, 200, offTower(), null, lev(1, 22, 80), net, seed,
                        c -> c.cheatHover = true)));
        return list;
    }
}
