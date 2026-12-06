package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * {@code noclip} for bancoFisica. Crawling in a hole one block high under a trapdoor gave false flags on
 * the local server: the server judged the box of a standing pose, inside the trapdoor, the client had the crawling
 * one under it.
 *
 * <p>The honest players crawl under trapdoors closed in the bottom and in the top half of the cell, under open ones,
 * under stone and slabs, entering walking and running, and every case leaves the tunnel. Each runs four ways: the
 * server's pose one movement late (Player.updatePlayerPose runs in the connection tick, after the sampler) or stuck
 * standing (the sustained flags seen in game), with the box judged before the crawling fix (the whole one) and now
 * (NoClipCheck.judgedBox). The cheats pass through walls, ceilings and floors with positions written by hand, with
 * the late pose and both boxes: one is caught when {@code noclip} or another check flags.
 */
final class NoClipBench {

    private NoClipBench() {
    }

    private interface Run {
        Bench.Result run(Bench.Net net, long seed);
    }

    private static final class Case {
        final String name;
        final boolean cheat;
        final Run run;

        Case(String name, boolean cheat, Run run) {
            this.name = name;
            this.cheat = cheat;
            this.run = run;
        }
    }

    /** What one way of running a case gave over the networks and the seeds. */
    private static final class Tally {
        int noclip;
        int runs;
        int caught;
        int insideTicks;
        int longestInside;
        final Map<String, Integer> others = new TreeMap<>();
        final List<String> messages = new ArrayList<>();

        int othersTotal() {
            int t = 0;
            for (int v : others.values()) {
                t += v;
            }
            return t;
        }
    }

    // ---- worlds ----

    private static World flat() {
        return new World().floor(-40, 420, -40, 40, 63, "STONE");
    }

    /**
     * A ceiling of closed trapdoors over x 1..{@code toX}, z -1..1: in the bottom half of the head cell (65, the
     * ceiling at 65.0) or in the top half of the feet cell (64, the ceiling at 64.8125).
     */
    private static World trapdoorTunnel(boolean top, int toX) {
        World w = flat();
        for (int x = 1; x <= toX; x++) {
            for (int z = -1; z <= 1; z++) {
                w.trapdoor(x, top ? 64 : 65, z, top);
            }
        }
        return w;
    }

    /** A stone ceiling at 65 over x 1..{@code toX}, z -1..1, and open trapdoors at 65 over x openFrom..openTo. */
    private static World stoneTunnel(int toX, int openFrom, int openTo) {
        World w = flat();
        for (int x = 1; x <= toX; x++) {
            for (int z = -1; z <= 1; z++) {
                w.block(x, 65, z, "STONE");
            }
        }
        for (int x = openFrom; x <= openTo; x++) {
            for (int z = -1; z <= 1; z++) {
                w.trapdoorOpen(x, 65, z);
            }
        }
        return w;
    }

    /** Bottom slabs at 65 over x 1..{@code toX}, z -1..1: a ceiling at 65.0 half a block thick. */
    private static World slabCeiling(int toX) {
        World w = flat();
        for (int x = 1; x <= toX; x++) {
            for (int z = -1; z <= 1; z++) {
                w.slab(x, 65, z);
            }
        }
        return w;
    }

    /** A floor of bottom slabs (64.5) over x -12..14, z -2..2, top trapdoors at 65 (65.8125) over x 1..toX: 1.3125. */
    private static World slabFloor(int toX) {
        World w = flat();
        for (int x = -12; x <= 14; x++) {
            for (int z = -2; z <= 2; z++) {
                w.slab(x, 64, z);
            }
        }
        for (int x = 1; x <= toX; x++) {
            for (int z = -1; z <= 1; z++) {
                w.trapdoor(x, 65, z, true);
            }
        }
        return w;
    }

    /** A stone wall {@code thick} blocks thick and {@code high} high, from x 5, z -3..3. */
    private static World wall(int thick, int high) {
        World w = flat();
        for (int x = 5; x < 5 + thick; x++) {
            for (int y = 64; y < 64 + high; y++) {
                for (int z = -3; z <= 3; z++) {
                    w.block(x, y, z, "STONE");
                }
            }
        }
        return w;
    }

    /** A room 2 high (64..66) with a stone ceiling {@code thick} blocks thick, x -3..3, z -3..3. */
    private static World ceiling(int thick) {
        World w = flat();
        for (int y = 66; y < 66 + thick; y++) {
            w.floor(-3, 3, -3, 3, y, "STONE");
        }
        return w;
    }

    /** A stone floor {@code thick} blocks thick with its top at 64, a cave 3 high under it. */
    private static World floorOver(int thick) {
        World w = new World().floor(-40, 40, -40, 40, 64 - thick - 4, "STONE");
        for (int y = 64 - thick; y <= 63; y++) {
            w.floor(-40, 40, -40, 40, y, "STONE");
        }
        return w;
    }

    // ---- runs ----

    private static Bench.ServerEdit edit(long at, int x0, int x1, int y, String name) {
        return new Bench.ServerEdit(at, x0, x1, y, y, -1, 1, name);
    }

    private static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                                   List<Bench.ServerEdit> edits, Bench.Cheat cheat, Bench.Net net, long seed,
                                   int[] inside) {
        Bench.SERVER_EDITS = new ArrayList<>(edits);
        int[] run = new int[1];
        try {
            return Bench.run(w, sx, sy, sz, ticks, in, i -> -90f, cheat, net, true, seed, c -> c.vanilla = true,
                    (ctx, t) -> {
                        if (ctx.insideBlock) {
                            inside[0]++;
                            run[0]++;
                            inside[1] = Math.max(inside[1], run[0]);
                        } else {
                            run[0] = 0;
                        }
                    });
        } finally {
            Bench.SERVER_EDITS = new ArrayList<>();
        }
    }

    private static IntFunction<Client.Input> walk(int from) {
        return i -> Client.Input.of(i >= from ? 1 : 0, 0, false, false);
    }

    private static IntFunction<Client.Input> runs() {
        return i -> Client.Input.of(1, 0, false, true);
    }

    /**
     * A cheat that writes the positions by hand from tick {@code from}: from (x0, y0) by (dx, dy) a tick up to (x1,
     * y1), z 0.5, without speed; on the ground when it moves only along x and at the end. At the end it stays there
     * ({@code stay}) or lets the client go on from there.
     */
    private static Bench.Cheat phase(int from, double x0, double y0, double x1, double y1, double step, boolean stay) {
        double dist = Math.hypot(x1 - x0, y1 - y0);
        int steps = (int) Math.ceil(dist / step - 1.0E-9);
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                if (i < from || (!stay && i - from > steps)) {
                    return;
                }
                int k = Math.min(i - from, steps);
                double f = k == steps ? 1.0 : k * step / dist;
                c.x = x0 + (x1 - x0) * f;
                c.y = y0 + (y1 - y0) * f;
                c.z = 0.5;
                c.vx = 0.0;
                c.vy = 0.0;
                c.vz = 0.0;
                c.onGround = y1 == y0 || k == steps;
            }
        };
    }

    private static int phaseTicks(int from, double x0, double y0, double x1, double y1, double step) {
        return from + (int) Math.ceil(Math.hypot(x1 - x0, y1 - y0) / step) + 60;
    }

    private static Run cheatRun(World w, double x1, double y1, double step, boolean stay) {
        int ticks = phaseTicks(20, 0.5, 64, x1, y1, step) + (stay ? 100 : 0);
        return (net, seed) -> go(w.copy(), 0.5, 64, 0.5, ticks, i -> Client.Input.of(0, 0, false, false), List.of(),
                phase(20, 0.5, 64, x1, y1, step, stay), net, seed, new int[2]);
    }

    private static final String BOTTOM = "TRAPDOOR_BOTTOM";
    private static final String TOP = "TRAPDOOR_TOP";
    private static final String OPEN = "TRAPDOOR_OPEN";

    /** The honest cases; {@code inside} gets {inside ticks, longest series} of the run. */
    private interface Honest {
        Bench.Result run(Bench.Net net, long seed, int[] inside);
    }

    private static List<String> honestNames = new ArrayList<>();

    private static List<Honest> honest() {
        List<Honest> list = new ArrayList<>();
        honestNames = new ArrayList<>();
        // the trapdoors close over the head (the player closes them, or the server): the pose becomes the low one
        honestNames.add("bottom trapdoor closed (ceiling 65), walking");
        list.add((net, seed, in) -> go(trapdoorTunnel(false, 8), 0.5, 64, 0.5, 280, walk(40),
                List.of(edit(1000L, 0, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("bottom trapdoor closed, running (sprint held)");
        list.add((net, seed, in) -> go(trapdoorTunnel(false, 8), -8.5, 64, 0.5, 280, runs(),
                List.of(edit(1000L, -6, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("bottom trapdoor closed: forward, stop, back out backwards");
        list.add((net, seed, in) -> go(trapdoorTunnel(false, 8), 0.5, 64, 0.5, 320,
                i -> Client.Input.of(i >= 40 && i < 120 ? 1 : i >= 150 ? -1 : 0, 0, false, false),
                List.of(edit(1000L, 0, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("bottom trapdoor closed, jumps against the ceiling");
        list.add((net, seed, in) -> go(trapdoorTunnel(false, 8), 0.5, 64, 0.5, 280,
                i -> Client.Input.of(i >= 40 ? 1 : 0, 0, i >= 50 && i < 150, false),
                List.of(edit(1000L, 0, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("top trapdoor closed (ceiling 64.8125), walking");
        list.add((net, seed, in) -> go(trapdoorTunnel(true, 8), 0.5, 64, 0.5, 280, walk(40),
                List.of(edit(1000L, 0, 0, 64, TOP)), null, net, seed, in));
        honestNames.add("top trapdoor closed, running (sprint held)");
        list.add((net, seed, in) -> go(trapdoorTunnel(true, 8), -8.5, 64, 0.5, 280, runs(),
                List.of(edit(1000L, -6, 0, 64, TOP)), null, net, seed, in));
        honestNames.add("top trapdoor closed, with shift in and out");
        list.add((net, seed, in) -> go(trapdoorTunnel(true, 8), 0.5, 64, 0.5, 320, i -> {
            Client.Input k = Client.Input.of(i >= 40 ? 1 : 0, 0, false, false);
            k.sneak = i >= 30;
            return k;
        }, List.of(edit(1000L, 0, 0, 64, TOP)), null, net, seed, in));
        // open trapdoors: a vertical plate on the +z face of the head cell
        honestNames.add("open trapdoor: closes, reopens (standing), closes again, walks in");
        list.add((net, seed, in) -> go(stoneTunnel(8, 0, 0), 0.5, 64, 0.5, 360, walk(100),
                List.of(edit(1000L, 0, 0, 65, BOTTOM), edit(2500L, 0, 0, 65, OPEN), edit(4000L, 0, 0, 65, BOTTOM)),
                null, net, seed, in));
        honestNames.add("open trapdoors closing while running");
        list.add((net, seed, in) -> go(stoneTunnel(8, -6, 0), -8.5, 64, 0.5, 280, runs(),
                List.of(edit(1000L, -6, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("open trapdoor with the slab above the head (z 0.7): stays low");
        list.add((net, seed, in) -> go(stoneTunnel(8, 0, 0), 0.5, 64, 0.7, 360, walk(100),
                List.of(edit(1000L, 0, 0, 65, BOTTOM), edit(2500L, 0, 0, 65, OPEN)), null, net, seed, in));
        // other ceilings and floors
        honestNames.add("stone tunnel 1 high, walking");
        list.add((net, seed, in) -> go(stoneTunnel(8, 1, 0), 0.5, 64, 0.5, 280, walk(40),
                List.of(edit(1000L, 0, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("slab ceiling (65-65.5), running");
        list.add((net, seed, in) -> go(slabCeiling(8), -8.5, 64, 0.5, 280, runs(),
                List.of(edit(1000L, -6, 0, 65, BOTTOM)), null, net, seed, in));
        honestNames.add("slab floor, top trapdoors (gap 1.3125)");
        list.add((net, seed, in) -> go(slabFloor(8), 0.5, 64.5, 0.5, 280, walk(40),
                List.of(edit(1000L, 0, 0, 65, TOP)), null, net, seed, in));
        // a door, a trapdoor and a gate closed on the player, by their click or by the server
        int cx = 3;
        for (DoorBench.Kind k : DoorBench.Kind.values()) {
            double sx = cx + k.at;
            String n = k.label.toLowerCase(java.util.Locale.ROOT);
            honestNames.add(n + " closed on the player with a click, standing still");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 200,
                    DoorBench.still(), List.of(), new DoorBench.Clicks().click(30, cx, 64, 0), net, seed, in));
            honestNames.add(n + " closed on the player with a click, jumping");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 260,
                    DoorBench.jumps(40, 200), List.of(), new DoorBench.Clicks().click(30, cx, 64, 0), net, seed, in));
            honestNames.add(n + " closed on the player with a click, walks out");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 160,
                    DoorBench.walksOut(60), List.of(), new DoorBench.Clicks().click(30, cx, 64, 0), net, seed, in));
            honestNames.add(n + " closed on the player by the server, standing still");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 200,
                    DoorBench.still(), List.of(DoorBench.serverToggle(1500L, cx, 64, 0)), null, net, seed, in));
            honestNames.add(n + " closed on the player by the server, jumping");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 260,
                    DoorBench.jumps(40, 200), List.of(DoorBench.serverToggle(1500L, cx, 64, 0)), null, net, seed,
                    in));
            honestNames.add(n + " closed on the player by the server, walks out");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 160,
                    DoorBench.walksOut(60), List.of(DoorBench.serverToggle(1500L, cx, 64, 0)), null, net, seed,
                    in));
            honestNames.add(n + " opened and closed while jumping in it (click every 4 ticks)");
            list.add((net, seed, in) -> go(DoorBench.with(k, cx, true, false), sx, 64, 0.5, 260,
                    DoorBench.jumps(20, 220), List.of(), new DoorBench.Clicks().clickEvery(40, 200, 4, cx, 64, 0),
                    net, seed, in));
        }
        return list;
    }

    /** a cheat that writes the positions (see {@link #phase}) and clicks too. */
    private static Bench.Cheat clicking(Bench.Cheat moves, DoorBench.Clicks clicks) {
        return new Bench.Cheat() {
            public void apply(Client c, Client.Input in, int i) {
                moves.apply(c, in, i);
            }

            public boolean editsWorld() {
                return true;
            }

            public int[] edit(Client c, int i) {
                return clicks.edit(c, i);
            }
        };
    }

    /** a flat floor with a closed door turned to the -x face of the cell (x, 64, 0). */
    private static World doorWorld(int x, boolean iron) {
        World w = flat();
        w.door(x, 64, 0, false, iron, true);
        return w;
    }

    private static List<String> cheatNames = new ArrayList<>();

    private static List<Run> cheats() {
        List<Run> list = new ArrayList<>();
        cheatNames = new ArrayList<>();
        cheatNames.add("PHASE wall 1x2 at 0.05/tick");
        list.add(cheatRun(wall(1, 2), 8.5, 64, 0.05, false));
        cheatNames.add("PHASE wall 1x2 at 0.1/tick");
        list.add(cheatRun(wall(1, 2), 8.5, 64, 0.1, false));
        cheatNames.add("PHASE wall 1x2 walking (0.2158/tick)");
        list.add(cheatRun(wall(1, 2), 8.5, 64, 0.2158, false));
        cheatNames.add("PHASE wall 3x2 walking (0.2158/tick)");
        list.add(cheatRun(wall(3, 2), 10.5, 64, 0.2158, false));
        cheatNames.add("PHASE wall 3x2 running (0.2806/tick)");
        list.add(cheatRun(wall(3, 2), 10.5, 64, 0.2806, false));
        cheatNames.add("PHASE into the 3x2 wall and stays there (0.1/tick)");
        list.add(cheatRun(wall(3, 2), 6.5, 64, 0.1, true));
        cheatNames.add("PHASE up through a ceiling 1 thick at 0.05/tick");
        list.add(cheatRun(ceiling(1), 0.5, 67, 0.05, false));
        cheatNames.add("PHASE up through a ceiling 1 thick at 0.1/tick");
        list.add(cheatRun(ceiling(1), 0.5, 67, 0.1, false));
        cheatNames.add("PHASE up through a ceiling 1 thick at 0.2/tick");
        list.add(cheatRun(ceiling(1), 0.5, 67, 0.2, false));
        cheatNames.add("PHASE up through a ceiling 3 thick at 0.2/tick");
        list.add(cheatRun(ceiling(3), 0.5, 69, 0.2, false));
        cheatNames.add("PHASE down through a floor 1 thick at 0.1/tick");
        list.add(cheatRun(floorOver(1), 0.5, 60, 0.1, false));
        cheatNames.add("PHASE down through a floor 1 thick at 0.2/tick");
        list.add(cheatRun(floorOver(1), 0.5, 60, 0.2, false));
        cheatNames.add("PHASE down through a floor 3 thick at 0.2/tick");
        list.add(cheatRun(floorOver(3), 0.5, 58, 0.2, false));
        cheatNames.add("FULL STEP in the tunnel 1 high (0.2158/tick, not 0.0645)");
        list.add(cheatRun(stoneTunnel(8, 1, 0), 10.5, 64, 0.2158, false));
        // closed doors that no hand changed
        cheatNames.add("PHASE closed door walking (0.2158/tick)");
        list.add(cheatRun(doorWorld(5, false), 8.5, 64, 0.2158, false));
        cheatNames.add("PHASE into the closed door and stays there (0.1/tick)");
        list.add(cheatRun(doorWorld(5, false), 5.1, 64, 0.1, true));
        cheatNames.add("PHASE into the iron door and stays there, clicking it");
        list.add((net, seed) -> go(doorWorld(5, true), 0.5, 64, 0.5, 260,
                i -> Client.Input.of(0, 0, false, false), List.of(),
                clicking(phase(20, 0.5, 64, 5.1, 64, 0.1, true),
                        new DoorBench.Clicks().clickEvery(70, 250, 10, 5, 64, 0)), net, seed, new int[2]));
        cheatNames.add("PHASE into the closed door, clicking the open one beside it");
        list.add((net, seed) -> {
            World w = doorWorld(5, false);
            w.door(4, 64, 0, true, false, true);
            return go(w, 0.5, 64, 0.5, 260, i -> Client.Input.of(0, 0, false, false), List.of(),
                    clicking(phase(20, 0.5, 64, 5.1, 64, 0.1, true),
                            new DoorBench.Clicks().clickEvery(70, 250, 10, 4, 64, 0)), net, seed, new int[2]);
        });
        cheatNames.add("closes the door on itself, then PHASE into the stone beside it and stays there");
        list.add((net, seed) -> {
            World w = flat();
            w.door(5, 64, 0, true, false, true);
            w.block(6, 64, 0, "STONE");
            w.block(6, 65, 0, "STONE");
            return go(w, 5.1, 64, 0.5, 260, i -> Client.Input.of(0, 0, false, false), List.of(),
                    clicking(phase(60, 5.1, 64, 6.5, 64, 0.1, true), new DoorBench.Clicks().click(30, 5, 64, 0)),
                    net, seed, new int[2]);
        });
        return list;
    }

    /** One way of running: {whole box as before the crawling fix, server's pose stuck standing}. */
    private static Tally tally(Bench.Net[] nets, int seeds, boolean fullBox, boolean standing, Honest h, Run r) {
        Tally t = new Tally();
        Bench.NOCLIP_FULL_BOX = fullBox;
        Bench.NOCLIP_STANDING = standing;
        try {
            for (Bench.Net net : nets) {
                for (long seed = 1; seed <= seeds; seed++) {
                    int[] inside = new int[2];
                    Bench.Result res = h != null ? h.run(net, seed, inside) : r.run(net, seed);
                    int nc = res.flags.getOrDefault("noclip", 0);
                    int other = 0;
                    for (Map.Entry<String, Integer> e : res.flags.entrySet()) {
                        if (!e.getKey().equals("noclip")) {
                            t.others.merge(e.getKey(), e.getValue(), Integer::sum);
                            other += e.getValue();
                        }
                    }
                    t.noclip += nc;
                    t.runs++;
                    t.caught += nc + other > 0 ? 1 : 0;
                    t.insideTicks += inside[0];
                    t.longestInside = Math.max(t.longestInside, inside[1]);
                    for (String m : res.messages) {
                        if (t.messages.size() < 3 && !m.startsWith("noclip")) {
                            t.messages.add(m);
                        }
                    }
                }
            }
        } finally {
            Bench.NOCLIP_FULL_BOX = false;
            Bench.NOCLIP_STANDING = false;
        }
        return t;
    }

    /** {honest flags with the box of now, cheats missed with the box of now}. */
    static int[] run(Bench.Net[] nets, int seeds) {
        System.out.println();
        System.out.println("NOCLIP (server box: whole before / low now; server pose one"
                + " movement late, or stuck standing; " + nets.length * seeds + " runs per row)");
        int falseFlags = 0;
        int missed = 0;
        List<Honest> hs = honest();
        for (int k = 0; k < hs.size(); k++) {
            Tally lateOld = tally(nets, seeds, true, false, hs.get(k), null);
            Tally lateNew = tally(nets, seeds, false, false, hs.get(k), null);
            Tally stuckOld = tally(nets, seeds, true, true, hs.get(k), null);
            Tally stuckNew = tally(nets, seeds, false, true, hs.get(k), null);
            falseFlags += lateNew.noclip + stuckNew.noclip + lateNew.othersTotal();
            boolean clean = lateNew.noclip + stuckNew.noclip + lateNew.othersTotal() == 0;
            System.out.printf("%-66s %s  noclip late %d -> %d, standing %d -> %d   others: %s%s%n",
                    honestNames.get(k), clean ? "clean " : "FALSE ", lateOld.noclip, lateNew.noclip,
                    stuckOld.noclip, stuckNew.noclip, lateNew.others.isEmpty() ? "-" : lateNew.others,
                    lateOld.others.equals(lateNew.others) ? "" : "   (before: " + lateOld.others + ")");
            System.out.printf("      ticks inside (longest series): late %d (%d) -> %d (%d), standing %d (%d)"
                            + " -> %d (%d)%n", lateOld.insideTicks, lateOld.longestInside, lateNew.insideTicks,
                    lateNew.longestInside, stuckOld.insideTicks, stuckOld.longestInside, stuckNew.insideTicks,
                    stuckNew.longestInside);
            if (!clean) {
                for (String m : lateNew.messages) {
                    System.out.println("      " + m);
                }
            }
        }
        List<Run> cs = cheats();
        for (int k = 0; k < cs.size(); k++) {
            Tally old = tally(nets, seeds, true, false, null, cs.get(k));
            Tally now = tally(nets, seeds, false, false, null, cs.get(k));
            boolean caught = now.noclip + now.othersTotal() > 0;
            if (!caught) {
                missed++;
            }
            System.out.printf("%-66s %s  noclip %d -> %d   caught %d/%d -> %d/%d   others now: %s%n",
                    cheatNames.get(k), caught ? "CAUGHT " : "MISSED ", old.noclip, now.noclip, old.caught, old.runs,
                    now.caught, now.runs, now.others.isEmpty() ? "-" : now.others);
        }
        return new int[]{falseFlags, missed};
    }
}
