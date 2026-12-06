package dev.prisma.ac.physics;

/**
 * Where the server looks for the entities that touch the player (the movement context, sampled every 2 ticks around
 * the player's position, the feet). Boxes are {minX, minY, minZ, maxX, maxY, maxZ}.
 *
 * One region for all of them: 1 block sideways from the feet, 1.5 below them and up to 1 block over the standing
 * head, because the sample is up to 2 ticks and a ping older than the movement it is used for. Pushable entities
 * (mobs, players, boats, minecarts) push the player whenever their box overlaps the player's, the head included: a
 * strider standing on the lava pushes a player swimming up under it as soon as the head touches its bottom, 1.7
 * above the feet (the pushers were counted only up to 1.5 above the feet). Solid ones (boats, rafts,
 * shulkers, happy ghasts: the client collides with them) stop the player there: a boat floating on the water stops a
 * player swimming up, its bottom on the head 1.8 above the feet.
 */
public final class EntityContact {

    /** Sideways reach from the feet (centre of the box). */
    public static final double SIDE = 1.0;
    /** Reach below the feet. */
    public static final double VERTICAL = 1.5;
    /** Reach above the head. */
    public static final double OVER_HEAD = 1.0;
    /** The standing box's height: the client stands up again as soon as it fits. */
    public static final double STANDING = 1.8;

    private EntityContact() {
    }

    /**
     * The region of the entities in contact around the feet at (x, y, z), pushing or solid. {@code top} is the top of
     * the player's box as the server sees it (pose and scale); a lower pose counts as standing.
     */
    public static double[] region(double x, double y, double z, double top) {
        double head = Math.max(top, y + STANDING);
        return new double[]{x - SIDE, y - VERTICAL, z - SIDE, x + SIDE, head + OVER_HEAD, z + SIDE};
    }

    /** Strict overlap of two boxes, like the server's entity lookup (touching faces do not count). */
    public static boolean overlaps(double[] a, double[] b) {
        return a[0] < b[3] && a[3] > b[0] && a[1] < b[4] && a[4] > b[1] && a[2] < b[5] && a[5] > b[2];
    }
}
