package dev.prisma.ac.physics;

/**
 * 0.12.1: the changes the client has just made to ITS world and that the server has not confirmed yet.
 *
 * <h3>The problem</h3>
 * The exact engine reads the snapshot of the SERVER's world ({@link CollisionSnapshot}), taken every tick by the
 * main thread. But since 1.19 the client "predicts" blocks: it removes the dug block immediately, when it sends
 * "finished digging", and keeps it removed until the server confirms that packet (ACKNOWLEDGE_BLOCK_CHANGES with
 * the sequence number). On confirmation the client restores the server's real state: if the server did not break
 * the block (break postponed because the client finished before the server's count, protected zone, plugin) the
 * block reappears, and if the player is inside it the client puts them back where they were when they dug (a
 * snap). Seen on a real server: whoever digs the block under their feet falls into the hole while for the server
 * the block is still there (free-fall offsets 0.08, 0.23, 0.46, 0.77...), and then the snap looks like an
 * "unpredicted jump".
 *
 * <h3>The idea (Grim's "compensated" world, written from scratch)</h3>
 * The engine uses the world as the client sees it: the changes predicted by the client are applied to the
 * server's snapshot until the client has received the server's confirmation. "Received" is known through
 * PrismaAC's PINGs: when the server sends the confirmation, the PING that goes out right after it is recorded;
 * the client processes them in order, so the reply to that PING arrives after the client has applied the
 * confirmation.
 * <ul>
 *   <li>{@link #BREAK}: "finished digging" (or a dig start in creative): for the client it is air;</li>
 *   <li>{@link #MAYBE_BREAK}: dig start in survival: air only if the block breaks on the first hit, which cannot
 *       be known from here: alternative world;</li>
 *   <li>{@link #PLACE}: placement against a face: a full block in the adjacent cell, if the client really placed
 *       it (item in hand, free space): an alternative world as well.</li>
 *   <li>{@link #TOGGLE}: a main-hand click on a block the hand opens and closes (a door, a trapdoor, a
 *       fence gate): the vanilla client toggles it in its own world before the move of that tick
 *       (MultiPlayerGameMode.useItemOn runs useWithoutItem), while the server's snapshot shows the change a tick
 *       later. A click toggles or places, never both, so the toggles are a third world ({@link #applyToggles}).</li>
 * </ul>
 * After the confirmation: if the server kept the block and the player was inside it, the snap movement is not
 * judged ({@link #revertedInto}).
 *
 * A client that sends "finished digging" for blocks it did not dig gets at most one ping of fake air: the server
 * confirms with the real block, and noclip sees it on the server's world.
 *
 * Threads: the changes and the engine on the player's network thread; the confirmation from the sending thread
 * (synchronized).
 */
public final class ClientEdits {

    public static final int BREAK = 0;
    public static final int MAYBE_BREAK = 1;
    public static final int PLACE = 2;
    /** a click on a block the hand opens and closes, at the clicked cell. */
    public static final int TOGGLE = 3;

    /** Without confirmation (PINGs stalled, old client) a change expires anyway after this time. */
    static final long MAX_UNCONFIRMED_MS = 2000L;
    /** For how long, after the confirmation, the snap out of a restored block is not judged. */
    static final long REVERT_MS = 150L;

    private static final int SIZE = 16;
    private final int[] xs = new int[SIZE];
    private final int[] ys = new int[SIZE];
    private final int[] zs = new int[SIZE];
    private final int[] kinds = new int[SIZE];
    private final int[] seqs = new int[SIZE];
    private final long[] at = new long[SIZE];
    /** The PING that proves the client received the confirmation (0 = confirmation not sent yet). */
    private final long[] proofPing = new long[SIZE];
    /** When the client applied the confirmation (0 = not yet). */
    private final long[] syncedAt = new long[SIZE];
    private int next;
    private int count;

    /** A client change with the sequence number of its packet (-1 if there is none). Network thread. */
    public synchronized void note(int kind, int x, int y, int z, long now, int sequence) {
        if (kind == PLACE) {
            places++;
        }
        xs[next] = x;
        ys[next] = y;
        zs[next] = z;
        kinds[next] = kind;
        seqs[next] = sequence;
        at[next] = now;
        proofPing[next] = 0L;
        syncedAt[next] = 0L;
        next = (next + 1) % SIZE;
        count = Math.min(SIZE, count + 1);
    }

    /** placements noted so far (the engine reads when one arrives, for the edge timing). */
    private int places;

    public synchronized int places() {
        return places;
    }

    /** The server confirms up to {@code sequence}: the client will have applied it when it replies to {@code ping}. */
    public synchronized void serverAck(int sequence, long ping) {
        for (int i = 0; i < count; i++) {
            if (syncedAt[i] == 0L && proofPing[i] == 0L && seqs[i] >= 0 && seqs[i] <= sequence) {
                proofPing[i] = ping;
            }
        }
    }

    /** The client has replied to the PINGs up to {@code ackedPing}: the confirmations preceding them are applied. */
    public synchronized void clientAnswered(long ackedPing, long now) {
        for (int i = 0; i < count; i++) {
            if (syncedAt[i] == 0L && proofPing[i] != 0L && ackedPing >= proofPing[i]) {
                syncedAt[i] = now;
            }
        }
    }

    /** Bench only: the client has applied the confirmations up to {@code sequence}. */
    public synchronized void syncedForTest(int sequence, long now) {
        for (int i = 0; i < count; i++) {
            if (syncedAt[i] == 0L && seqs[i] <= sequence) {
                syncedAt[i] = now;
            }
        }
    }

    private boolean pending(int i, long now) {
        return syncedAt[i] == 0L && now - at[i] < MAX_UNCONFIRMED_MS;
    }

    /** Is there an uncertain change not confirmed yet (the alternative world may be needed)? */
    public synchronized boolean hasMaybe(long now) {
        for (int i = 0; i < count; i++) {
            if (kinds[i] != BREAK && kinds[i] != TOGGLE && pending(i, now)) {
                return true;
            }
        }
        return false;
    }

    /** is there a click on a toggleable block not confirmed yet ({@link #applyToggles})? */
    public synchronized boolean hasToggle(long now) {
        for (int i = 0; i < count; i++) {
            if (kinds[i] == TOGGLE && pending(i, now)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code w} with the unconfirmed clicks on doors, trapdoors and fence gates applied, as the client
     * sees it: each click flips the cell to its other state ({@link CellInfo#toggled}), and on a door the other
     * half too. A cell the server changed after the click is the server's answer and is left as it is, so two
     * clicks before the server's answer flip it twice and one after it once. The same instance if nothing changes.
     */
    public synchronized CollisionSnapshot applyToggles(CollisionSnapshot w, long now) {
        CollisionSnapshot out = w;
        for (int k = count; k > 0; k--) {
            int i = Math.floorMod(next - k, SIZE);
            if (kinds[i] != TOGGLE || !pending(i, now)) {
                continue;
            }
            int x = xs[i];
            int y = ys[i];
            int z = zs[i];
            if (!w.inside(x, y, z) || w.changedAt(x, y, z) >= at[i]) {
                continue;
            }
            CellInfo cell = out.get(x, y, z);
            if (cell == null || cell.toggled == null) {
                continue; // nothing the hand opens: the click did not toggle anything
            }
            out = out.with(x, y, z, cell.toggled);
            int half = cell.doorHalf;
            if (half != 0 && w.inside(x, y + half, z) && w.changedAt(x, y + half, z) < at[i]) {
                CellInfo other = out.get(x, y + half, z);
                if (other != null && other.toggled != null && other.doorHalf == -half) {
                    out = out.with(x, y + half, z, other.toggled);
                }
            }
        }
        return out;
    }

    /**
     * The snapshot as the client sees it: the certain unconfirmed breaks and, with {@code maybe}, also the
     * uncertain ones and the placements. The same instance if nothing changes.
     */
    public synchronized CollisionSnapshot apply(CollisionSnapshot w, long now, boolean maybe) {
        CollisionSnapshot out = w;
        // from the oldest to the newest: the last change to a cell wins
        for (int k = count; k > 0; k--) {
            int i = Math.floorMod(next - k, SIZE);
            if (!pending(i, now) || kinds[i] == TOGGLE || (!maybe && kinds[i] != BREAK)) {
                continue;
            }
            int x = xs[i];
            int y = ys[i];
            int z = zs[i];
            if (!w.inside(x, y, z) || w.changedAt(x, y, z) >= at[i]) {
                continue; // outside the snapshot, or the server has already changed it since: client and server agree
            }
            CellInfo cell = w.get(x, y, z);
            if (kinds[i] == PLACE) {
                if (cell == null || !cell.solid()) {
                    out = out.with(x, y, z, CellInfo.FULL);
                }
            } else {
                out = out.with(x, y, z, CellInfo.AIR);
            }
        }
        return out;
    }

    /**
     * The client recently applied a confirmation that PUT BACK a block (the server had not broken it), and that
     * block touches the bounding box {@code box} (where the player was): the client moves the player out, the
     * movement is not judged.
     */
    public synchronized boolean revertedInto(CollisionSnapshot w, double[] box, long now) {
        for (int i = 0; i < count; i++) {
            if (syncedAt[i] == 0L || now - syncedAt[i] >= REVERT_MS || kinds[i] == PLACE || kinds[i] == TOGGLE) {
                continue;
            }
            CellInfo cell = w.get(xs[i], ys[i], zs[i]);
            if (cell == null || !cell.solid()) {
                continue; // the server really broke it: nothing reappears
            }
            if (box[0] < xs[i] + 1 && box[3] > xs[i] && box[1] < ys[i] + 1 && box[4] > ys[i]
                    && box[2] < zs[i] + 1 && box[5] > zs[i]) {
                return true;
            }
        }
        return false;
    }

    /** Teleport, world change: the earlier changes no longer count. */
    public synchronized void clear() {
        count = 0;
        next = 0;
    }
}
