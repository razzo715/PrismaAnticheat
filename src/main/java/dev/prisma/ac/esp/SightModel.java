package dev.prisma.ac.esp;

/**
 * Sight as in Minecraft: where the player looks from, what stops the
 * view and what does not. Computations only (no Bukkit): it is tested in the bench with a
 * fake world ({@code ./gradlew bancoEsp}).
 *
 * <h3>What stops the view</h3>
 * The ray crosses the world block by block (DDA, like rendering):
 * <ul>
 *   <li>{@link #OPAQUE} full opaque blocks (stone, dirt, wood...): they stop it;</li>
 *   <li>{@link #SHAPED} solid non-full blocks (slabs, stairs, walls,
 *       beds, carpets, snow, chests...): they stop it ONLY where their
 *       shape is (above a slab you can see);</li>
 *   <li>{@link #LEAVES} leaves: with "fancy" graphics they have holes, so you
 *       can see through a few leaves; after {@link #MAX_LEAVES} in a row you cannot;</li>
 *   <li>{@link #LAVA} lava: stops it below its surface;</li>
 *   <li>{@link #SEE} everything else (glass, glass panes, bars, ice,
 *       water, fences, doors, trapdoors, grass, flowers...): you can see through.</li>
 * </ul>
 * When in doubt, let it be seen: hiding a visible mob is the serious harm
 * (it appears out of nowhere), showing a hidden one only costs a bit of effectiveness.
 *
 * <h3>Where it looks from</h3>
 * The eyes now, the eyes in a few ticks (someone turning the corner) and, if
 * enabled, the third-person camera (F5): up to 4 blocks behind or
 * in front of the head, stopped by blocks as in the game.
 *
 * <h3>What is looked at</h3>
 * Not just the center of the mob: its real box at levels every 0.6 blocks
 * (corners and, for wide mobs, the middle of the sides: a window or a slit
 * never falls between two points) and the corners of the enlarged box (margin
 * + where it will be in a few ticks if it moves). A single clear point is enough to
 * show it.
 */
public final class SightModel {

    public static final byte AIR = 0;
    public static final byte OPAQUE = 1;
    public static final byte SEE = 2;
    public static final byte LEAVES = 3;
    public static final byte SHAPED = 4;
    public static final byte LAVA = 5;

    /** Through up to this many leaves you can still see (fancy graphics). */
    public static final int MAX_LEAVES = 3;
    /** Third-person camera distance (vanilla: 4 blocks). */
    public static final double CAMERA_DISTANCE = 4.0;

    private static final double INF = Double.POSITIVE_INFINITY;
    private static final double EPS = 1.0e-7;

    private SightModel() {
    }

    /** The world as seen by the model. */
    public interface Voxels {
        /** What type of block is there (AIR, OPAQUE, SEE, LEAVES, SHAPED, LAVA). */
        byte kind(int x, int y, int z);

        /**
         * Only for SHAPED: the boxes of the shape in block coordinates
         * (0..1), 6 numbers per box (minX, minY, minZ, maxX, maxY, maxZ).
         * Empty or null = no shape (you can see through).
         */
        double[] shape(int x, int y, int z);

        /** Only for LAVA: height of the surface within the block (0..1). */
        double fluidHeight(int x, int y, int z);
    }

    // =====================================================================
    //  ray
    // =====================================================================

    /**
     * Is the segment from A to B clear? The block where the ray starts (the
     * eyes) does not count; the one where it ends does, up to point B.
     *
     * @param budget {@code budget[0]} blocks still traversable; it is decremented
     *               (computation cost). Once the budget runs out the ray counts
     *               as clear (when in doubt, show).
     */
    public static boolean clear(Voxels w, double ax, double ay, double az, double bx, double by, double bz,
                                int[] budget) {
        double dx = bx - ax;
        double dy = by - ay;
        double dz = bz - az;
        if (dx * dx + dy * dy + dz * dz < 1.0e-8) {
            return true;
        }
        int x = floor(ax);
        int y = floor(ay);
        int z = floor(az);
        int sx = dx > 0 ? 1 : dx < 0 ? -1 : 0;
        int sy = dy > 0 ? 1 : dy < 0 ? -1 : 0;
        int sz = dz > 0 ? 1 : dz < 0 ? -1 : 0;
        double tMaxX = sx > 0 ? (x + 1 - ax) / dx : sx < 0 ? (x - ax) / dx : INF;
        double tMaxY = sy > 0 ? (y + 1 - ay) / dy : sy < 0 ? (y - ay) / dy : INF;
        double tMaxZ = sz > 0 ? (z + 1 - az) / dz : sz < 0 ? (z - az) / dz : INF;
        double tDeltaX = sx != 0 ? sx / dx : INF;
        double tDeltaY = sy != 0 ? sy / dy : INF;
        double tDeltaZ = sz != 0 ? sz / dz : INF;
        double t0 = 0.0;
        int leaves = 0;
        boolean first = true;
        for (int guard = 0; guard < 2048; guard++) {
            double t1 = Math.min(Math.min(tMaxX, tMaxY), Math.min(tMaxZ, 1.0));
            if (!first) {
                if (budget != null && --budget[0] < 0) {
                    return true;
                }
                byte k = w.kind(x, y, z);
                switch (k) {
                    case OPAQUE:
                        return false;
                    case LEAVES:
                        if (++leaves > MAX_LEAVES) {
                            return false;
                        }
                        break;
                    case SHAPED:
                        if (hitsShape(w.shape(x, y, z), x, y, z, ax, ay, az, dx, dy, dz, t0, t1)) {
                            return false;
                        }
                        break;
                    case LAVA:
                        if (underSurface(w.fluidHeight(x, y, z), y, ay, dy, t0, t1)) {
                            return false;
                        }
                        break;
                    default:
                        break;
                }
            }
            first = false;
            if (t1 >= 1.0) {
                return true;
            }
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                x += sx;
                t0 = tMaxX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                y += sy;
                t0 = tMaxY;
                tMaxY += tDeltaY;
            } else {
                z += sz;
                t0 = tMaxZ;
                tMaxZ += tDeltaZ;
            }
        }
        return true;
    }

    /** Does the stretch [t0, t1] of the ray touch one of the shape's boxes? */
    static boolean hitsShape(double[] boxes, int bx, int by, int bz, double ax, double ay, double az,
                             double dx, double dy, double dz, double t0, double t1) {
        if (boxes == null) {
            return false;
        }
        for (int i = 0; i + 5 < boxes.length; i += 6) {
            // the shape stays within its block (walls that are 1.5 "tall" for collisions look 1 tall)
            double minX = bx + clamp01(boxes[i]);
            double minY = by + clamp01(boxes[i + 1]);
            double minZ = bz + clamp01(boxes[i + 2]);
            double maxX = bx + clamp01(boxes[i + 3]);
            double maxY = by + clamp01(boxes[i + 4]);
            double maxZ = bz + clamp01(boxes[i + 5]);
            if (maxX - minX < EPS || maxY - minY < EPS || maxZ - minZ < EPS) {
                continue;
            }
            double lo = t0;
            double hi = t1;
            double[] r = slab(ax, dx, minX, maxX, lo, hi);
            if (r == null) {
                continue;
            }
            r = slab(ay, dy, minY, maxY, r[0], r[1]);
            if (r == null) {
                continue;
            }
            r = slab(az, dz, minZ, maxZ, r[0], r[1]);
            if (r != null && r[1] - r[0] > EPS) {
                return true;
            }
        }
        return false;
    }

    private static double[] slab(double a, double d, double min, double max, double lo, double hi) {
        if (Math.abs(d) < 1.0e-12) {
            return a > min && a < max ? new double[]{lo, hi} : null;
        }
        double ta = (min - a) / d;
        double tb = (max - a) / d;
        double enter = Math.max(lo, Math.min(ta, tb));
        double exit = Math.min(hi, Math.max(ta, tb));
        return enter < exit ? new double[]{enter, exit} : null;
    }

    /** In the stretch [t0, t1] inside the block at height {@code by}, does the ray pass below the surface? */
    static boolean underSurface(double height, int by, double ay, double dy, double t0, double t1) {
        double y0 = ay + dy * t0 - by;
        double y1 = ay + dy * t1 - by;
        return Math.min(y0, y1) < height - EPS;
    }

    private static double clamp01(double v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    // =====================================================================
    //  third-person camera
    // =====================================================================

    /**
     * How far the third-person camera moves away along {@code dir}
     * (unit vector) before a block: as in the game, it stops just short of it.
     */
    public static double cameraDistance(Voxels w, double ex, double ey, double ez, double dirX, double dirY,
                                        double dirZ, double max) {
        double bx = ex + dirX * max;
        double by = ey + dirY * max;
        double bz = ez + dirZ * max;
        double dx = bx - ex;
        double dy = by - ey;
        double dz = bz - ez;
        int x = floor(ex);
        int y = floor(ey);
        int z = floor(ez);
        int sx = dx > 0 ? 1 : dx < 0 ? -1 : 0;
        int sy = dy > 0 ? 1 : dy < 0 ? -1 : 0;
        int sz = dz > 0 ? 1 : dz < 0 ? -1 : 0;
        double tMaxX = sx > 0 ? (x + 1 - ex) / dx : sx < 0 ? (x - ex) / dx : INF;
        double tMaxY = sy > 0 ? (y + 1 - ey) / dy : sy < 0 ? (y - ey) / dy : INF;
        double tMaxZ = sz > 0 ? (z + 1 - ez) / dz : sz < 0 ? (z - ez) / dz : INF;
        double tDeltaX = sx != 0 ? sx / dx : INF;
        double tDeltaY = sy != 0 ? sy / dy : INF;
        double tDeltaZ = sz != 0 ? sz / dz : INF;
        double t0 = 0.0;
        for (int guard = 0; guard < 64; guard++) {
            if (guard > 0) {
                byte k = w.kind(x, y, z);
                if (k == OPAQUE || k == LEAVES || k == SHAPED) {
                    return Math.max(0.0, t0 * max - 0.1);
                }
            }
            double t1 = Math.min(Math.min(tMaxX, tMaxY), Math.min(tMaxZ, 1.0));
            if (t1 >= 1.0) {
                return max;
            }
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                x += sx;
                t0 = tMaxX;
                tMaxX += tDeltaX;
            } else if (tMaxY <= tMaxZ) {
                y += sy;
                t0 = tMaxY;
                tMaxY += tDeltaY;
            } else {
                z += sz;
                t0 = tMaxZ;
                tMaxZ += tDeltaZ;
            }
        }
        return max;
    }

    /**
     * Where it can look from: the eyes, the eyes in a few ticks
     * ({@code predicted}, null = still) and, with {@code thirdPerson}, the two
     * F5 cameras (behind and in front) along {@code look} (unit vector).
     */
    public static double[][] viewpoints(Voxels w, double[] eye, double[] predicted, double[] look,
                                        boolean thirdPerson) {
        double[][] out = new double[4][];
        int n = 0;
        out[n++] = eye;
        if (predicted != null) {
            out[n++] = predicted;
        }
        if (thirdPerson && look != null) {
            double back = cameraDistance(w, eye[0], eye[1], eye[2], -look[0], -look[1], -look[2], CAMERA_DISTANCE);
            if (back > 0.3) {
                out[n++] = new double[]{eye[0] - look[0] * back, eye[1] - look[1] * back, eye[2] - look[2] * back};
            }
            double front = cameraDistance(w, eye[0], eye[1], eye[2], look[0], look[1], look[2], CAMERA_DISTANCE);
            if (front > 0.3) {
                out[n++] = new double[]{eye[0] + look[0] * front, eye[1] + look[1] * front, eye[2] + look[2] * front};
            }
        }
        double[][] trimmed = new double[n][];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    /**
     * Where the eyes will be in {@code ahead} ticks, from the position of
     * {@code ticks} ticks ago: displacement at most {@code maxShift} and NEVER
     * into or past a block (someone running towards a wall or jumping under a
     * ceiling must not "see" through to the other side). null = still or
     * teleported.
     */
    public static double[] predict(Voxels w, double[] eye, double[] prev, double ticks, double ahead,
                                   double maxShift) {
        if (prev == null) {
            return null;
        }
        double t = Math.max(1.0, ticks);
        double mx = (eye[0] - prev[0]) / t * ahead;
        double my = (eye[1] - prev[1]) / t * ahead;
        double mz = (eye[2] - prev[2]) / t * ahead;
        double len = Math.sqrt(mx * mx + my * my + mz * mz);
        if (len < 0.01 || len > 20.0) {
            return null;
        }
        double want = Math.min(len, maxShift);
        double ux = mx / len;
        double uy = my / len;
        double uz = mz / len;
        double free = cameraDistance(w, eye[0], eye[1], eye[2], ux, uy, uz, want);
        if (free < 0.05) {
            return null; // against a wall: the eyes do not go anywhere
        }
        return new double[]{eye[0] + ux * free, eye[1] + uy * free, eye[2] + uz * free};
    }

    // =====================================================================
    //  the target
    // =====================================================================

    /**
     * The enlarged target box: where it is now joined with where it will be
     * in {@code ticks} ticks (velocity per tick, maximum displacement
     * {@code maxShift}), plus {@code margin} all around.
     * @return minX, minY, minZ, maxX, maxY, maxZ
     */
    public static double[] expand(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                  double vx, double vy, double vz, double ticks, double maxShift, double margin) {
        double mx = vx * ticks;
        double my = vy * ticks;
        double mz = vz * ticks;
        double len = Math.sqrt(mx * mx + my * my + mz * mz);
        if (len > maxShift && len > 0) {
            double k = maxShift / len;
            mx *= k;
            my *= k;
            mz *= k;
        }
        // downwards the margin only if it is descending: below the feet there is the floor
        return new double[]{
                Math.min(minX, minX + mx) - margin, Math.min(minY, minY + my) - (my < 0 ? margin : 0.0),
                Math.min(minZ, minZ + mz) - margin,
                Math.max(maxX, maxX + mx) + margin, Math.max(maxY, maxY + my) + margin,
                Math.max(maxZ, maxZ + mz) + margin};
    }

    /** Maximum distance between two levels of points on the real box (a window is 1 tall). */
    static final double LEVEL_STEP = 0.6;

    /**
     * The points to try: on the REAL box at levels every
     * {@link #LEVEL_STEP} (a window one block tall never falls between two
     * points), corners and, for wide mobs, the middle of the sides; then the corners
     * of the ENLARGED box (margin and movement). The center first.
     */
    public static double[][] points(double[] b, double[] ex) {
        return points(b, ex, false);
    }

    /**
     * @param coarse 0.12, for distant targets (beyond farDistance): only the
     *               center, the top and bottom corners of the real box
     *               and the center and top corners of the enlarged one.
     *               At 40+ blocks a mob covers half a degree: the intermediate
     *               levels add nothing and cost long rays.
     */
    public static double[][] points(double[] b, double[] ex, boolean coarse) {
        java.util.List<double[]> out = new java.util.ArrayList<>(48);
        double cx = (b[0] + b[3]) / 2.0;
        double cy = (b[1] + b[4]) / 2.0;
        double cz = (b[2] + b[5]) / 2.0;
        out.add(new double[]{cx, cy, cz});
        double ix = Math.min(0.03, (b[3] - b[0]) / 4.0);
        double iy = Math.min(0.03, (b[4] - b[1]) / 4.0);
        double iz = Math.min(0.03, (b[5] - b[2]) / 4.0);
        double x0 = b[0] + ix;
        double x1 = b[3] - ix;
        double z0 = b[2] + iz;
        double z1 = b[5] - iz;
        double y0 = b[1] + iy;
        double y1 = b[4] - iy;
        int levels = coarse ? 2 : Math.max(2, (int) Math.ceil((y1 - y0) / LEVEL_STEP) + 1);
        boolean wide = !coarse && Math.max(b[3] - b[0], b[5] - b[2]) > 1.0;
        for (int i = levels - 1; i >= 0; i--) {
            double y = y0 + (y1 - y0) * i / (levels - 1);
            out.add(new double[]{x0, y, z0});
            out.add(new double[]{x1, y, z0});
            out.add(new double[]{x0, y, z1});
            out.add(new double[]{x1, y, z1});
            if (wide) {
                out.add(new double[]{cx, y, z0});
                out.add(new double[]{cx, y, z1});
                out.add(new double[]{x0, y, cz});
                out.add(new double[]{x1, y, cz});
            }
        }
        if (ex != null) {
            double ex0 = ex[0] + 0.02;
            double ex1 = ex[3] - 0.02;
            double ey0 = ex[1] + 0.02;
            double ey1 = ex[4] - 0.02;
            double ez0 = ex[2] + 0.02;
            double ez1 = ex[5] - 0.02;
            out.add(new double[]{(ex0 + ex1) / 2, (ey0 + ey1) / 2, (ez0 + ez1) / 2});
            for (double x : new double[]{ex0, ex1}) {
                for (double y : coarse ? new double[]{ey1} : new double[]{ey1, ey0}) {
                    for (double z : new double[]{ez0, ez1}) {
                        out.add(new double[]{x, y, z});
                    }
                }
            }
        }
        return out.toArray(new double[0][]);
    }

    /** Outcome of {@link #visible}. */
    public static final int HIDDEN = 0;
    public static final int VISIBLE = 1;
    public static final int NO_BUDGET = -1;

    /**
     * Is at least one point of the target visible from at least one viewpoint?
     * First all points from the eyes, then from the future eyes, then from the
     * cameras.
     */
    public static int visible(Voxels w, double[][] viewpoints, double[][] points, int[] budget) {
        for (double[] v : viewpoints) {
            for (double[] p : points) {
                if (budget != null && budget[0] <= 0) {
                    return NO_BUDGET;
                }
                boolean clear = clear(w, v[0], v[1], v[2], p[0], p[1], p[2], budget);
                if (budget != null && budget[0] < 0) {
                    // 0.12: the ray was cut off by the budget, it did not
                    // see anything: before, it counted as "visible", and with many
                    // mobs the entity on which the budget ran out was shown
                    return NO_BUDGET;
                }
                if (clear) {
                    return VISIBLE;
                }
            }
        }
        return HIDDEN;
    }
}
