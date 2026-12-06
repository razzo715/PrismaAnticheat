package dev.prisma.ac.check.movement;

import java.util.HashMap;
import java.util.Map;

/**
 * the blocks that changed while the player was already inside them, for the samplers' "inside a block"
 * ({@code MovementContext.insideBlock}, read by {@link NoClipCheck}).
 *
 * <h3>The vanilla rule</h3>
 * The collision ignores a block shape the player's box already overlaps on the moving axis
 * (VoxelShape.collide): a door, a trapdoor or a fence gate that closes on a player (their own click, a plugin,
 * redstone), a block placed onto them, does not stop them. They stand inside it, jump, land on what is under it and
 * walk out as usual. Once the box no longer overlaps that shape, the collision stops it again: the only way back in
 * is through a wall.
 *
 * <h3>The rule here</h3>
 * Each tick the sampler passes every cell of the player's box (the whole box, shrunk by {@link NoClipCheck#SHRINK},
 * and the layer under it, where a fence, a wall or a gate 1.5 high reaches into the box), with a token of the cell's
 * state and whether its shape overlaps that box. A cell whose state changed since the
 * tick before while its shape overlaps the box is "held": its overlap does not count. It stays held as long as its
 * shape keeps overlapping the box and its state does not change, and is dropped as soon as the box is out of it.
 * Everything else counts as before: who walks into a closed door, a wall or a block that did not change is inside
 * it, and who has a door closed on them and then goes into the stone beside it is inside the stone.
 *
 * <h3>What it lets through</h3>
 * Only a cell that changed while the player was in it. A client that closes a door on itself and then moves inside
 * that door's cell is not judged by noclip there; that is what vanilla allows too, and {@code physics} judges where
 * the box goes. A cell that changes exactly in the tick the box first reaches it has no earlier state here: it
 * counts as entered, as before this issue (the noclip streak needs several ticks in a row).
 *
 * Thread: the sampler's (the main thread); the bench calls it from its loop.
 */
public final class NoClipCells {

    private static final class Cell {
        final Object token;
        final boolean held;

        Cell(Object token, boolean held) {
            this.token = token;
            this.held = held;
        }
    }

    private Map<Long, Cell> previous = new HashMap<>();
    private Map<Long, Cell> current = new HashMap<>();
    private Object world;

    /**
     * The start of a sample, in {@code world} (another world: nothing from before counts). After a teleport the
     * cells are other cells, with no earlier state: nothing is held.
     */
    public void begin(Object world) {
        if (world != this.world) {
            previous.clear();
            this.world = world;
        }
        current.clear();
    }

    /**
     * A cell of the box: {@code token} is its state (equal when the state is the same), {@code overlaps} whether its
     * shape overlaps the box. True if it is held: an overlap with it does not count as being inside a block.
     */
    public boolean held(int x, int y, int z, Object token, boolean overlaps) {
        long key = key(x, y, z);
        Cell before = previous.get(key);
        boolean held = overlaps && before != null && (!before.token.equals(token) || before.held);
        current.put(key, new Cell(token, held));
        return held;
    }

    /** The end of a sample: this sample's cells are the ones the next compares with. */
    public void end() {
        Map<Long, Cell> swap = previous;
        previous = current;
        current = swap;
        current.clear();
    }

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }
}
