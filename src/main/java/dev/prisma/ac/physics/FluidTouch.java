package dev.prisma.ac.physics;

/**
 * which liquids the player's bounding box touches, with the same cells and surface heights as the
 * exact engine (Entity.updateFluidHeightAndDoFluidPushing): the box shrunk by 0.001, and a cell counts when the
 * surface of its liquid is at or above the bottom of the box.
 *
 * Unlike the engine it does not stop at a current or a bubble column. A check that judges the ticks the engine
 * leaves out only needs to know in which liquid the player is and whether a current can push them, not whether
 * the tick can be predicted.
 */
public final class FluidTouch {

    /** The box touches no liquid. */
    public static final int NONE = 0;
    /** Bit: the box touches water. */
    public static final int WATER = 1;
    /** Bit: the box touches lava. */
    public static final int LAVA = 2;
    /** Bit: a touched water cell flows (FlowingFluid.getFlow non-zero), or the snapshot cannot tell. */
    public static final int WATER_CURRENT = 4;
    /** Bit: a touched lava cell flows, or the snapshot cannot tell. */
    public static final int LAVA_CURRENT = 8;
    /** The snapshot cannot tell: missing, older than {@link #MAX_AGE_MS}, a cell outside it or not loaded. */
    public static final int UNKNOWN = -1;

    /** The same age limit as the exact engine ("world not snapshotted"). */
    private static final long MAX_AGE_MS = 250L;

    private FluidTouch() {
    }

    /**
     * The liquids touched by a box of {@code width} x {@code height} with its feet at (x, y, z): a mask of
     * {@link #WATER} and {@link #LAVA} (with {@code currents}, also {@link #WATER_CURRENT} and
     * {@link #LAVA_CURRENT}), {@link #NONE}, or {@link #UNKNOWN}.
     *
     * @param protocol the client's protocol: from 26.1 the surface is computed in double (as in the engine)
     * @param currents also look for currents; a neighbor the snapshot cannot tell counts as a current
     */
    public static int at(CollisionSnapshot w, long now, double x, double y, double z, double width, double height,
                         int protocol, boolean currents) {
        if (w == null || now - w.builtAt > MAX_AGE_MS) {
            return UNKNOWN;
        }
        boolean v261 = protocol >= PlayerPhysics.PROTOCOL_26_1;
        double[] b = PlayerPhysics.box(x, y, z, width, height);
        double minY = b[1] + 0.001;
        int x0 = CollisionSnapshot.floor(b[0] + 0.001);
        int x1 = PlayerPhysics.ceil(b[3] - 0.001);
        int y0 = CollisionSnapshot.floor(minY);
        int y1 = PlayerPhysics.ceil(b[4] - 0.001);
        int z0 = CollisionSnapshot.floor(b[2] + 0.001);
        int z1 = PlayerPhysics.ceil(b[5] - 0.001);
        int mask = NONE;
        try {
            for (int bx = x0; bx < x1; bx++) {
                for (int by = y0; by < y1; by++) {
                    for (int bz = z0; bz < z1; bz++) {
                        CellInfo c = PlayerPhysics.cell(w, bx, by, bz);
                        if (c.fluid == CellInfo.NO_FLUID) {
                            continue;
                        }
                        float h = PlayerPhysics.fluidHeight(w, bx, by, bz, c);
                        double top = v261 ? (double) by + (double) h : (double) ((float) by + h);
                        if (top >= minY) {
                            boolean water = c.fluid == CellInfo.WATER_FLUID;
                            mask |= water ? WATER : LAVA;
                            if (currents && flows(w, bx, by, bz, c)) {
                                mask |= water ? WATER_CURRENT : LAVA_CURRENT;
                            }
                        }
                    }
                }
            }
        } catch (PlayerPhysics.OutOfModel e) {
            return UNKNOWN;
        }
        return mask;
    }

    /** {@link PlayerPhysics#flowing}; a neighbor the snapshot cannot tell (outside it, a non-full block) counts. */
    private static boolean flows(CollisionSnapshot w, int x, int y, int z, CellInfo c) {
        try {
            return PlayerPhysics.flowing(w, x, y, z, c);
        } catch (PlayerPhysics.OutOfModel e) {
            return true;
        }
    }
}
