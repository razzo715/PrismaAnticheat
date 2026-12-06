package dev.prisma.ac.physics;

/**
 * 0.12.1: the blocks around the player, snapshotted by the main thread every tick and read by the Netty thread.
 *
 * The exact engine can't read the world (only the main thread reads it): every tick the sampler copies here
 * the blocks in a box around the player (2 blocks to each side, 4 below, 3 above). The movement of a
 * tick almost always stays inside; if it goes out, that tick is not judged.
 *
 * <h3>The world as the client sees it</h3>
 * The client sees a block that was just placed or removed one ping later. For every cell we remember when it
 * last changed: the engine does not judge a tick that touches a cell changed less than ping + 300 ms ago (we
 * don't know whether the client already saw it).
 */
public final class CollisionSnapshot {

    /** Half horizontal width, blocks below and above the position. */
    public static final int RADIUS_XZ = 2;
    public static final int DOWN = 4;
    public static final int UP = 3;

    public final int minX;
    public final int minY;
    public final int minZ;
    public final int sizeX;
    public final int sizeY;
    public final int sizeZ;
    private final CellInfo[] cells;
    private final long[] changedAt;
    public final long builtAt;
    /** {@link #striderView}, made once on demand. */
    private volatile CollisionSnapshot striderView;
    /** {@link #bubbleView}, made once on demand. */
    private volatile CollisionSnapshot bubbleView;

    private CollisionSnapshot(int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ, CellInfo[] cells,
                              long[] changedAt, long builtAt) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.cells = cells;
        this.changedAt = changedAt;
        this.builtAt = builtAt;
    }

    /**
     * Main thread: the snapshot around (x, y, z), compared with the previous one for changed cells.
     *
     * a bubble column cell pushes as "above" or "inside" by the cell over it (no collision, no fluid
     * there: above). A player rising in a column touches the top layer, whose cell above is one layer higher:
     * when the top layer holds a bubble column, the snapshot grows by that one layer ({@link #growUp}). Away from
     * the columns it costs a look at the top layer's flags.
     */
    public static CollisionSnapshot build(BlockSource source, double x, double y, double z, long now,
                                          CollisionSnapshot previous) {
        CollisionSnapshot snapshot = build(source, x, y, z, RADIUS_XZ, DOWN, UP, now, previous);
        return snapshot.bubbleOnTop() ? snapshot.growUp(source, now, previous) : snapshot;
    }

    /** how far along the look (and the last movement) the snapshot of a Riptide player reaches. */
    public static final double RIPTIDE_REACH = 6.0;

    /** the step up of a launch from the ground (TridentItem.releaseUsing, 1.1999999F). */
    private static final double RIPTIDE_STEP = 1.2;

    /**
     * main thread: the snapshot of a player who can launch with Riptide, or spins. A level III launch
     * moves 3 blocks in its tick (4.2 up from the ground), past the 2 around of {@link #build}: out of the snapshot,
     * that tick was not judged and the engine went on from the client's velocity. This one is {@link #build} grown
     * to hold also the same box {@link #RIPTIDE_REACH} blocks along the look (the launch pushes along it, after the
     * step up from the ground) and along the last movement, twice it up to that reach (the spin goes on where the
     * launch went, also when the player turns). A push up to twice the level III one is judged; a stronger one, or
     * a launch along a look turned since this snapshot, stays out of it (not judged).
     *
     * @param yaw   the player's yaw, degrees (Entity.calculateViewVector)
     * @param pitch the player's pitch, degrees
     * @param moveX the last movement (from the center of the snapshot before to this one), x; moveY, moveZ the same
     */
    public static CollisionSnapshot buildRiptide(BlockSource source, double x, double y, double z, float yaw,
                                                 float pitch, double moveX, double moveY, double moveZ, long now,
                                                 CollisionSnapshot previous) {
        double yawRad = Math.toRadians(-yaw);
        double pitchRad = Math.toRadians(pitch);
        double flat = Math.cos(pitchRad);
        double lookX = x + Math.sin(yawRad) * flat * RIPTIDE_REACH;
        double lookY = y - Math.sin(pitchRad) * RIPTIDE_REACH + RIPTIDE_STEP;
        double lookZ = z + Math.cos(yawRad) * flat * RIPTIDE_REACH;
        double length = Math.sqrt(moveX * moveX + moveY * moveY + moveZ * moveZ);
        double ahead = length * 2.0 > RIPTIDE_REACH ? RIPTIDE_REACH / length : 2.0;
        double moveToX = x + moveX * ahead;
        double moveToY = y + moveY * ahead;
        double moveToZ = z + moveZ * ahead;
        int minX = floor(Math.min(x, Math.min(lookX, moveToX))) - RADIUS_XZ;
        int minY = floor(Math.min(y, Math.min(lookY, moveToY))) - DOWN;
        int minZ = floor(Math.min(z, Math.min(lookZ, moveToZ))) - RADIUS_XZ;
        int maxX = floor(Math.max(x, Math.max(lookX, moveToX))) + RADIUS_XZ;
        int maxY = floor(Math.max(y, Math.max(lookY, moveToY))) + UP;
        int maxZ = floor(Math.max(z, Math.max(lookZ, moveToZ))) + RADIUS_XZ;
        CollisionSnapshot snapshot = buildBox(source, minX, minY, minZ, maxX, maxY, maxZ, now, previous);
        return snapshot.bubbleOnTop() ? snapshot.growUp(source, now, previous) : snapshot;
    }

    /** does the top layer hold a bubble column cell? */
    private boolean bubbleOnTop() {
        for (int ix = 0; ix < sizeX; ix++) {
            for (int iz = 0; iz < sizeZ; iz++) {
                CellInfo info = cells[(ix * sizeZ + iz) * sizeY + sizeY - 1];
                if (info != null && info.has(CellInfo.BUBBLE)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** this snapshot with one more layer on top, read from the source like the others. */
    private CollisionSnapshot growUp(BlockSource source, long now, CollisionSnapshot previous) {
        int grown = sizeY + 1;
        CellInfo[] copy = new CellInfo[sizeX * grown * sizeZ];
        long[] changed = new long[copy.length];
        int by = minY + sizeY;
        for (int ix = 0; ix < sizeX; ix++) {
            for (int iz = 0; iz < sizeZ; iz++) {
                int from = (ix * sizeZ + iz) * sizeY;
                int to = (ix * sizeZ + iz) * grown;
                System.arraycopy(cells, from, copy, to, sizeY);
                System.arraycopy(changedAt, from, changed, to, sizeY);
                int bx = minX + ix;
                int bz = minZ + iz;
                CellInfo info = source.cell(bx, by, bz);
                copy[to + sizeY] = info;
                if (previous != null && previous.inside(bx, by, bz)) {
                    int prev = previous.index(bx, by, bz);
                    changed[to + sizeY] = previous.cells[prev] != info ? now : previous.changedAt[prev];
                }
            }
        }
        return new CollisionSnapshot(minX, minY, minZ, sizeX, grown, sizeZ, copy, changed, builtAt);
    }

    /**
     * the same snapshot with a size of its own. A boat on ice covers several blocks a tick, so its
     * snapshot is wider than the player's.
     */
    public static CollisionSnapshot build(BlockSource source, double x, double y, double z, int radiusXz, int down,
                                          int up, long now, CollisionSnapshot previous) {
        int minX = floor(x) - radiusXz;
        int minY = floor(y) - down;
        int minZ = floor(z) - radiusXz;
        return buildBox(source, minX, minY, minZ, minX + radiusXz * 2, minY + down + up, minZ + radiusXz * 2, now,
                previous);
    }

    /**
     * the snapshot of the block box [minX..maxX] x [minY..maxY] x [minZ..maxZ]. A fast boat needs the
     * blocks ahead of it, not all around: its snapshot is long in the direction it moves.
     */
    public static CollisionSnapshot buildBox(BlockSource source, int minX, int minY, int minZ, int maxX, int maxY,
                                             int maxZ, long now, CollisionSnapshot previous) {
        int sizeX = maxX - minX + 1;
        int sizeY = maxY - minY + 1;
        int sizeZ = maxZ - minZ + 1;
        CellInfo[] cells = new CellInfo[sizeX * sizeY * sizeZ];
        long[] changed = new long[cells.length];
        for (int ix = 0; ix < sizeX; ix++) {
            for (int iz = 0; iz < sizeZ; iz++) {
                for (int iy = 0; iy < sizeY; iy++) {
                    int bx = minX + ix;
                    int by = minY + iy;
                    int bz = minZ + iz;
                    int index = (ix * sizeZ + iz) * sizeY + iy;
                    CellInfo info = source.cell(bx, by, bz);
                    cells[index] = info;
                    if (previous != null && previous.inside(bx, by, bz)) {
                        int prev = previous.index(bx, by, bz);
                        changed[index] = previous.cells[prev] != info ? now : previous.changedAt[prev];
                    }
                }
            }
        }
        return new CollisionSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ, cells, changed, now);
    }

    public boolean inside(int x, int y, int z) {
        return x >= minX && y >= minY && z >= minZ && x < minX + sizeX && y < minY + sizeY && z < minZ + sizeZ;
    }

    private int index(int x, int y, int z) {
        return ((x - minX) * sizeZ + (z - minZ)) * sizeY + (y - minY);
    }

    /** The cell, or null outside the snapshot. */
    public CellInfo get(int x, int y, int z) {
        return inside(x, y, z) ? cells[index(x, y, z)] : null;
    }

    /**
     * 0.12.1: the same snapshot with one cell different: the world as the client sees it ({@link ClientEdits}).
     * Outside the snapshot, or with the same cell: the same instance.
     */
    public CollisionSnapshot with(int x, int y, int z, CellInfo info) {
        if (!inside(x, y, z) || cells[index(x, y, z)] == info) {
            return this;
        }
        CellInfo[] copy = cells.clone();
        copy[index(x, y, z)] = info;
        return new CollisionSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ, copy, changedAt, builtAt);
    }

    /**
     * the same snapshot as a strider sees it: every lava source whose cell above holds no lava becomes
     * its {@link CellInfo#LAVA_FLOOR} copy (LiquidBlock: a strider stands on lava with no lava above it). A source
     * on the top layer, whose cell above is not in the snapshot, stays as it is. The same change times.
     */
    public CollisionSnapshot striderView() {
        CollisionSnapshot view = striderView;
        if (view != null) {
            return view;
        }
        CellInfo[] copy = null;
        for (int ix = 0; ix < sizeX; ix++) {
            for (int iz = 0; iz < sizeZ; iz++) {
                for (int iy = 0; iy + 1 < sizeY; iy++) {
                    int index = (ix * sizeZ + iz) * sizeY + iy;
                    CellInfo cell = cells[index];
                    if (cell != null && cell.lavaSource() && cells[index + 1] != null
                            && cells[index + 1].fluid != CellInfo.LAVA_FLUID) {
                        if (copy == null) {
                            copy = cells.clone();
                        }
                        copy[index] = cell.lavaFloor();
                    }
                }
            }
        }
        view = copy == null ? this
                : new CollisionSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ, copy, changedAt, builtAt);
        view.striderView = view;
        striderView = view;
        return view;
    }

    /**
     * the same snapshot as the player's exact engine sees it: every bubble column whose direction is known
     * ({@link CellInfo#knownBubble}) becomes its {@link CellInfo#bubbleFree} copy, so it is no longer out of model
     * and {@link PlayerPhysics} pushes with it. A column of unknown direction stays as it is. The same change times.
     */
    public CollisionSnapshot bubbleView() {
        CollisionSnapshot view = bubbleView;
        if (view != null) {
            return view;
        }
        CellInfo[] copy = null;
        for (int i = 0; i < cells.length; i++) {
            CellInfo cell = cells[i];
            if (cell != null && cell.knownBubble()) {
                if (copy == null) {
                    copy = cells.clone();
                }
                copy[i] = cell.bubbleFree();
            }
        }
        view = copy == null ? this
                : new CollisionSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ, copy, changedAt, builtAt);
        view.bubbleView = view;
        bubbleView = view;
        return view;
    }

    /** When the cell last changed (0: never seen changing). */
    public long changedAt(int x, int y, int z) {
        return inside(x, y, z) ? changedAt[index(x, y, z)] : 0L;
    }

    /** Are all the cells of the block box [x0..x1] x [y0..y1] x [z0..z1] in the snapshot? */
    public boolean covers(int x0, int y0, int z0, int x1, int y1, int z1) {
        return inside(x0, y0, z0) && inside(x1, y1, z1);
    }

    public static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
