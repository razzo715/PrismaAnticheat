package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * doors, trapdoors and fence gates that close on the player (cases of bancoFisica, all named "PORTA",
 * "BOTOLA" or "CANCELLETTO"; {@code --args="2 PORTA"} and so on).
 *
 * <p>On the local server a player who clicked a door while standing in it got {@code physics} and {@code noclip}
 * flags. Vanilla lets a player stand inside a door, a trapdoor or a gate that closed on them: a block shape the box
 * already overlaps on the moving axis does not stop it (VoxelShape.collide), so the player walks out, jumps and lands
 * on the top of the door as usual. The client opens and closes the block in its own world before the move of that
 * tick (MultiPlayerGameMode.useItemOn runs useWithoutItem on the client), while the server changes it when it
 * processes the click and the snapshot shows it a tick later.
 *
 * <p>The honest players close the block on themselves with a click, or the server closes it (a plugin, redstone),
 * and then stand still, jump or walk out. The cheats open the block in their own world only (no click, or a click on
 * an iron door, which no hand opens) and pass through it, or fall through its top.
 */
final class DoorBench {

    private DoorBench() {
    }

    /** The bench's clicks and the blocks the cheat opens in its own world only. */
    static final class Clicks implements Bench.Cheat {
        private final java.util.Map<Integer, int[]> clicks = new java.util.HashMap<>();
        private final java.util.Map<Integer, int[]> ghosts = new java.util.HashMap<>();

        /** A main-hand click on the -x face of the cell at tick {@code tick}. */
        Clicks click(int tick, int x, int y, int z) {
            clicks.put(tick, new int[]{x, y, z, 3, -1, 0, 0});
            return this;
        }

        /** A click every {@code every} ticks over [from, to). */
        Clicks clickEvery(int from, int to, int every, int x, int y, int z) {
            for (int t = from; t < to; t += every) {
                click(t, x, y, z);
            }
            return this;
        }

        /** The cheat: opens or closes the cell in the client's world only, without a packet, at tick {@code tick}. */
        Clicks ghost(int tick, int x, int y, int z) {
            ghosts.put(tick, new int[]{x, y, z});
            return this;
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
            int[] g = ghosts.get(tick);
            if (g != null) {
                c.world.flip(g[0], g[1], g[2]);
            }
            return clicks.get(tick);
        }
    }

    static Bench.ServerEdit serverToggle(long at, int x, int y, int z) {
        return new Bench.ServerEdit(at, x, x, y, y, z, z, "TOGGLE");
    }

    static Bench.Result go(World w, double sx, double sy, double sz, int ticks, IntFunction<Client.Input> in,
                           List<Bench.ServerEdit> edits, Bench.Cheat cheat, Bench.Net net, long seed,
                           java.util.function.BiConsumer<dev.prisma.ac.data.MovementContext, Integer> server) {
        Bench.SERVER_EDITS = new ArrayList<>(edits);
        try {
            return Bench.run(w, sx, sy, sz, ticks, in, i -> -90f, cheat, net, true, seed, c -> c.vanilla = true,
                    server);
        } finally {
            Bench.SERVER_EDITS = new ArrayList<>();
        }
    }

    static IntFunction<Client.Input> still() {
        return i -> Client.Input.of(0, 0, false, false);
    }

    static IntFunction<Client.Input> jumps(int from, int to) {
        return i -> Client.Input.of(0, 0, i >= from && i < to, false);
    }

    static IntFunction<Client.Input> walksOut(int from) {
        return i -> Client.Input.of(i >= from ? 1 : 0, 0, false, false);
    }

    /** The door, the trapdoor and the gate of the cases, in the cell (cx, 64, 0) of a flat floor. */
    enum Kind {
        /** turned: closed, a plate on the -x face (x 0..3/16), open on the -z face, out of the box at z 0.5 */
        DOOR("PORTA", 0.1),
        /** open on the +z face (z 13/16..1), closed in the bottom of the cell: under the feet, inside the box */
        TRAPDOOR("BOTOLA", 0.5),
        /** turned: closed, a bar 1.5 high at x 0.375..0.625 */
        GATE("CANCELLETTO", 0.5);

        final String label;
        final double at;

        Kind(String label, double at) {
            this.label = label;
            this.at = at;
        }

        void place(World w, int cx, boolean open, boolean iron) {
            switch (this) {
                case DOOR:
                    w.door(cx, 64, 0, open, iron, true);
                    break;
                case TRAPDOOR:
                    w.toggleBlock(cx, 64, 0, open ? "TD_OPEN" : "TD_BOTTOM");
                    break;
                default:
                    w.toggleBlock(cx, 64, 0, open ? "GATE_OPEN_X" : "GATE_CLOSED_X");
                    break;
            }
        }
    }

    static World flat() {
        return new World().floor(-40, 420, -40, 40, 63, "STONE");
    }

    static World with(Kind k, int cx, boolean open, boolean iron) {
        World w = flat();
        k.place(w, cx, open, iron);
        return w;
    }

    static List<PhysicsBench.Case> cases() {
        List<PhysicsBench.Case> list = new ArrayList<>();
        int cx = 2;
        for (Kind k : Kind.values()) {
            double sx = cx + k.at;
            // the player closes it on themselves with a click (the client changes it before the move of that tick)
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso con un clic, ferma", false, (net, seed) ->
                    go(with(k, cx, true, false), sx, 64, 0.5, 200, still(), List.of(),
                            new Clicks().click(30, cx, 64, 0), net, seed, null)));
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso con un clic, salta", false, (net, seed) ->
                    go(with(k, cx, true, false), sx, 64, 0.5, 260, jumps(40, 200), List.of(),
                            new Clicks().click(30, cx, 64, 0), net, seed, null)));
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso con un clic, esce camminando", false,
                    (net, seed) -> go(with(k, cx, true, false), sx, 64, 0.5, 160, walksOut(60), List.of(),
                            new Clicks().click(30, cx, 64, 0), net, seed, null)));
            // the server closes it (a plugin, redstone)
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso dal server, ferma", false, (net, seed) ->
                    go(with(k, cx, true, false), sx, 64, 0.5, 200, still(),
                            List.of(serverToggle(1500L, cx, 64, 0)), null, net, seed, null)));
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso dal server, salta", false, (net, seed) ->
                    go(with(k, cx, true, false), sx, 64, 0.5, 260, jumps(40, 200),
                            List.of(serverToggle(1500L, cx, 64, 0)), null, net, seed, null)));
            list.add(new PhysicsBench.Case(k.label + " chiusa addosso dal server, esce camminando", false,
                    (net, seed) -> go(with(k, cx, true, false), sx, 64, 0.5, 160, walksOut(60),
                            List.of(serverToggle(1500L, cx, 64, 0)), null, net, seed, null)));
            // clicks while jumping in it (the local server's case: up on the lower half, through the open top)
            list.add(new PhysicsBench.Case(k.label + " aperta e chiusa saltandoci dentro (clic ogni 7 tick)", false,
                    k == Kind.TRAPDOOR, // known limit: fly and simulation flag it, the same before the door fix
                    (net, seed) -> go(with(k, cx, true, false), sx, 64, 0.5, 260, jumps(20, 220), List.of(),
                            new Clicks().clickEvery(40, 200, 7, cx, 64, 0), net, seed, null)));
            list.add(new PhysicsBench.Case(k.label + " aperta e chiusa saltandoci dentro (clic ogni 4 tick)", false,
                    (net, seed) -> go(with(k, cx, true, false), sx, 64, 0.5, 260, jumps(20, 220), List.of(),
                            new Clicks().clickEvery(40, 200, 4, cx, 64, 0), net, seed, null)));
        }
        // the door top: the player stands on the upper half (66) and opens it, falls to the floor
        list.add(new PhysicsBench.Case("PORTA in piedi sopra, la apre con un clic e cade", false, (net, seed) ->
                go(with(Kind.DOOR, cx, false, false), cx + 0.1, 66, 0.5, 160, still(), List.of(),
                        new Clicks().click(30, cx, 65, 0), net, seed, null)));
        list.add(new PhysicsBench.Case("PORTA in piedi sopra, il server la apre e cade", false, (net, seed) ->
                go(with(Kind.DOOR, cx, false, false), cx + 0.1, 66, 0.5, 160, still(),
                        List.of(serverToggle(1500L, cx, 65, 0)), null, net, seed, null)));
        // walks through the doorway it opens with a click in the same tick
        list.add(new PhysicsBench.Case("PORTA aperta con un clic mentre ci cammina contro, la attraversa", false,
                (net, seed) -> go(with(Kind.DOOR, cx, false, false), 0.5, 64, 0.5, 120, walksOut(10), List.of(),
                        new Clicks().click(20, cx, 64, 0), net, seed, null)));

        // cheats: the block opens in the client's world only. Known limits for physics (reported, not counted):
        // through a plate 3/16 thick the offset stays under the threshold; falling through a door top is noclip's
        list.add(new PhysicsBench.Case("PORTA aperta solo nel client (nessun clic), la attraversa", true, true,
                (net, seed) -> go(with(Kind.DOOR, cx, false, false), 0.5, 64, 0.5, 120, walksOut(10), List.of(),
                        new Clicks().ghost(5, cx, 64, 0), net, seed, null)));
        list.add(new PhysicsBench.Case("PORTA aperta solo nel client, cade dal tetto della porta", true, true,
                (net, seed) -> go(with(Kind.DOOR, cx, false, false), cx + 0.1, 66, 0.5, 120, still(), List.of(),
                        new Clicks().ghost(30, cx, 65, 0), net, seed, null)));
        list.add(new PhysicsBench.Case("PORTA DI FERRO con un clic finto, la attraversa", true, true,
                (net, seed) -> go(with(Kind.DOOR, cx, false, true), 0.5, 64, 0.5, 120, walksOut(10), List.of(),
                        new Clicks().click(20, cx, 64, 0).ghost(20, cx, 64, 0), net, seed, null)));
        list.add(new PhysicsBench.Case("PORTA DI FERRO con un clic finto, cade dal tetto", true, true,
                (net, seed) -> go(with(Kind.DOOR, cx, false, true), cx + 0.1, 66, 0.5, 120, still(), List.of(),
                        new Clicks().click(30, cx, 65, 0).ghost(30, cx, 65, 0), net, seed, null)));
        list.add(new PhysicsBench.Case("PORTA: clic vero su una, attraversa la porta chiusa dopo", true, true,
                (net, seed) -> {
                    World w = with(Kind.DOOR, cx, false, false);
                    w.door(cx + 2, 64, 0, false, false, true);
                    return go(w, 0.5, 64, 0.5, 120, walksOut(10), List.of(),
                            new Clicks().click(20, cx, 64, 0).ghost(20, cx + 2, 64, 0), net, seed, null);
                }));
        list.add(new PhysicsBench.Case("BOTOLA aperta solo nel client, cade nel buco sotto", true, true,
                (net, seed) -> {
                    World w = flat();
                    w.remove(cx, 63, 0);
                    w.toggleBlock(cx, 63, 0, "TD_TOP");
                    return go(w, cx + 0.5, 64, 0.5, 120, still(), List.of(), new Clicks().ghost(30, cx, 63, 0),
                            net, seed, null);
                }));
        list.add(new PhysicsBench.Case("CANCELLETTO aperto solo nel client, lo attraversa", true, true,
                (net, seed) -> go(with(Kind.GATE, cx, false, false), 0.5, 64, 0.5, 120, walksOut(10), List.of(),
                        new Clicks().ghost(5, cx, 64, 0), net, seed, null)));
        return list;
    }
}
