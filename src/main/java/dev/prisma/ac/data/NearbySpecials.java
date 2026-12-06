package dev.prisma.ac.data;

import java.util.BitSet;

/**
 * 0.12.1: the "special" blocks around the player (water, lava, ladders and vines, cobwebs, powder
 * snow, bubble columns, bushes, honey, slime, beds, soul sand, scaffolding), taken by the
 * main thread while their packets are silent.
 *
 * <h3>The false positive it closes (from the video: jump from ice into a water hole)</h3>
 * Movements are judged on the Netty thread as soon as they arrive; the world is read by the main thread every
 * tick (WorldSampler). Usually at most one tick passes between a packet and its sample, and the engine's
 * 150 ms windows are enough. After an upstream network silence (in the video: 850-1000 ms, ping 313) the
 * held-back ticks all arrive together, 17-20 in the same millisecond, and the engine judges ALL of them before
 * the sampler sees a single one. Someone who had jumped from ice into a water hole during the silence came out
 * as being in free fall for 17 ticks: "cade troppo piano" (falls too slowly) (fly,
 * {@code dY=-0.40 max=-0.96}) and "sale" (rises) (simulation, {@code (salita)}).
 *
 * During the silence the sampler runs anyway: it leaves here the map of the special blocks around
 * the last accepted position. Burst ticks whose bounding box touches one of these blocks are out of
 * model (like those in water sampled normally); those far away are judged as always.
 *
 * <h3>Why "burst = don't judge" is not enough</h3>
 * A Blink or a lag switch make bursts on purpose: if every burst were out of model, fly and speed
 * would get through inside the bursts. Here only the tick that REALLY touches water (or something else) in the
 * map is exempted, and the map only lives from the silence until half a second after.
 */
public final class NearbySpecials {

    /** Horizontal radius, and how far below and above the feet we look. */
    public static final int RADIUS_XZ = 6;
    public static final int DOWN = 6;
    public static final int UP = 3;
    /** Silence of the position packets after which the map is needed (3 ticks). */
    public static final long SILENCE_MS = 150L;
    /** Beyond this the player is standing still, not lagging: no map. */
    public static final long MAX_SILENCE_MS = 10_000L;
    public static final long REFRESH_MS = 1000L;
    /** Once the silence is over, the map stays a little longer (the burst arrives and is judged). */
    public static final long KEEP_AFTER_MS = 500L;

    /** Who can read the world (main thread). */
    public interface Cells {
        /** true if the block is special; false also if the chunk is not loaded (it does not get loaded). */
        boolean special(int x, int y, int z);
    }

    private final int minX;
    private final int minY;
    private final int minZ;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final BitSet bits;
    private final int count;
    public final long builtAt;

    private NearbySpecials(int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ, BitSet bits, long builtAt) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.bits = bits;
        this.count = bits.cardinality();
        this.builtAt = builtAt;
    }

    /** Main thread: the map around (x, y, z). */
    public static NearbySpecials build(double x, double y, double z, long now, Cells cells) {
        int cx = floor(x);
        int cy = floor(y);
        int cz = floor(z);
        int minX = cx - RADIUS_XZ;
        int minY = cy - DOWN;
        int minZ = cz - RADIUS_XZ;
        int sizeX = RADIUS_XZ * 2 + 1;
        int sizeY = DOWN + UP + 1;
        int sizeZ = RADIUS_XZ * 2 + 1;
        BitSet bits = new BitSet(sizeX * sizeY * sizeZ);
        for (int ix = 0; ix < sizeX; ix++) {
            for (int iz = 0; iz < sizeZ; iz++) {
                for (int iy = 0; iy < sizeY; iy++) {
                    if (cells.special(minX + ix, minY + iy, minZ + iz)) {
                        bits.set((ix * sizeZ + iz) * sizeY + iy);
                    }
                }
            }
        }
        return new NearbySpecials(minX, minY, minZ, sizeX, sizeY, sizeZ, bits, now);
    }

    /**
     * The player's bounding box at (x, y, z), with 20 cm below the feet (honey, slime, beds, soul sand, as in
     * scanBelow): 1 touches a special block, 0 entirely inside the map and clean, -1 goes outside the map. Nothing
     * more: someone hovering half a block above the water of a hole is NOT in water (the bench's fly did that).
     */
    public int touches(double x, double y, double z, double halfWidth, double height) {
        int x0 = floor(x - halfWidth) - minX;
        int x1 = floor(x + halfWidth) - minX;
        int y0 = floor(y - 0.2) - minY;
        int y1 = floor(y + height) - minY;
        int z0 = floor(z - halfWidth) - minZ;
        int z1 = floor(z + halfWidth) - minZ;
        if (x0 < 0 || z0 < 0 || y0 < 0 || x1 >= sizeX || z1 >= sizeZ || y1 >= sizeY) {
            return -1;
        }
        if (count == 0) {
            return 0;
        }
        for (int ix = x0; ix <= x1; ix++) {
            for (int iz = z0; iz <= z1; iz++) {
                for (int iy = y0; iy <= y1; iy++) {
                    if (bits.get((ix * sizeZ + iz) * sizeY + iy)) {
                        return 1;
                    }
                }
            }
        }
        return 0;
    }

    /** Is the center still less than 2 blocks from (x, y, z)? */
    boolean centeredNear(double x, double y, double z) {
        return Math.abs(floor(x) - (minX + RADIUS_XZ)) <= 2 && Math.abs(floor(y) - (minY + DOWN)) <= 2
                && Math.abs(floor(z) - (minZ + RADIUS_XZ)) <= 2;
    }

    /**
     * Main thread, at every sample: builds (or refreshes) the map while the position packets are silent,
     * keeps it for another {@link #KEEP_AFTER_MS} afterwards, then drops it.
     *
     * @param sinceMove ms since the last position packet
     */
    public static void maintain(MovementContext c, long sinceMove, double x, double y, double z, long now, Cells cells) {
        NearbySpecials current = c.nearby;
        if (sinceMove >= SILENCE_MS && sinceMove <= MAX_SILENCE_MS) {
            c.nearbyQuietSince = 0L;
            if (current == null || now - current.builtAt >= REFRESH_MS || !current.centeredNear(x, y, z)) {
                c.nearby = build(x, y, z, now, cells);
            }
            return;
        }
        if (current == null) {
            return;
        }
        if (sinceMove > MAX_SILENCE_MS) {
            c.nearby = null;
            return;
        }
        if (c.nearbyQuietSince == 0L) {
            c.nearbyQuietSince = now;
        } else if (now - c.nearbyQuietSince > KEEP_AFTER_MS) {
            c.nearby = null;
            c.nearbyQuietSince = 0L;
        }
    }

    /** The names of the special blocks (as the WorldSampler recognizes them). */
    public static boolean specialName(String name) {
        switch (name) {
            case "WATER":
            case "BUBBLE_COLUMN":
            case "KELP":
            case "KELP_PLANT":
            case "SEAGRASS":
            case "TALL_SEAGRASS":
            case "LAVA":
            case "COBWEB":
            case "POWDER_SNOW":
            case "SWEET_BERRY_BUSH":
            case "HONEY_BLOCK":
            case "SLIME_BLOCK":
            case "SOUL_SAND":
            case "SOUL_SOIL":
            case "SCAFFOLDING":
            case "LADDER":
            case "VINE":
                return true;
            default:
                return name.endsWith("_BED") || name.startsWith("CAVE_VINES") || name.startsWith("TWISTING_VINES")
                        || name.startsWith("WEEPING_VINES");
        }
    }

    private static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
