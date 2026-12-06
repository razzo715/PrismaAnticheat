package dev.prisma.ac.platform;

import java.util.List;

/**
 * The blocks of a world as the platform-independent checks read them (main thread). Coordinates are block
 * coordinates; shapes are {minX, minY, minZ, maxX, maxY, maxZ} in world coordinates.
 */
public interface BlockWorld {

    boolean isChunkLoaded(int chunkX, int chunkZ);

    /** The block blocks movement (not passable: not air, grass, open doors...). */
    boolean isSolid(int x, int y, int z);

    /** The block's material name (upper case, Bukkit style: STONE, OAK_SLAB...). */
    String blockName(int x, int y, int z);

    /** The collision boxes of the block (empty for air). */
    List<double[]> collisionBoxes(int x, int y, int z);

    /**
     * Ray from the point along the unit direction, up to {@code distance}, fluids ignored. {@code collision}:
     * collision shapes; otherwise outline shapes (what the crosshair sees).
     * @return {hitX, hitY, hitZ, blockX, blockY, blockZ}, or null if nothing is hit
     */
    double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                      boolean collision);

    /** The block holds water (waterlogged slab, stairs, seagrass...). */
    default boolean isWaterlogged(int x, int y, int z) {
        return false;
    }

    /** true if the box (world coordinates) overlaps the collision shape of any block (unloaded chunk: yes). */
    default boolean collides(double[] box) {
        int x0 = (int) Math.floor(box[0]);
        int x1 = (int) Math.floor(box[3]);
        int y0 = (int) Math.floor(box[1]) - 1;
        int y1 = (int) Math.floor(box[4]);
        int z0 = (int) Math.floor(box[2]);
        int z1 = (int) Math.floor(box[5]);
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                if (!isChunkLoaded(bx >> 4, bz >> 4)) {
                    return true;
                }
                for (int by = y0; by <= y1; by++) {
                    for (double[] p : collisionBoxes(bx, by, bz)) {
                        if (p[0] < box[3] && p[3] > box[0] && p[1] < box[4] && p[4] > box[1]
                                && p[2] < box[5] && p[5] > box[2]) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
