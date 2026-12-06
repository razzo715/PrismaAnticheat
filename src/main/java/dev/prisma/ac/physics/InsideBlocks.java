package dev.prisma.ac.physics;

import java.util.HashSet;
import java.util.Set;

/**
 * the cells Entity.checkInsideBlocks visits in one tick (1.21.2 and newer, the same in 26.x), in the game's
 * order and with the game's arithmetic, for the blocks whose effect depends on that order (the bubble column changes
 * the vertical velocity, and its cap makes two pushes not commute).
 *
 * <p>The tick has one movement here (the engine moves once per tick): Entity.move records it with its requested
 * displacement, and then the cells are walked one axis at a time (Y first, then the larger horizontal one); without a
 * recorded move the game walks from the tick start to the position in one go. Each walk is
 * BlockGetter.forEachBlockIntersectedBetween with the box at the end of that step, deflated by 1e-5: the cells of
 * the box where the step began, the cells the leading corner crosses on the way, the cells of the box where it ends.
 * A walk stops at the step budget (16 per movement, shared by its axis steps), and a movement that used it all
 * checks its end box once more.
 *
 * <p>Only the first visit of a cell counts (the visited set of the tick): the game consumes the cell there, even when
 * the box at that step does not touch it (the flag {@code false}: a bubble column then does nothing).
 */
final class InsideBlocks {

    /** A first visit of a cell. */
    interface Visitor {
        /**
         * @param flag     the block is told the entity is in it: a long step, or the box at the end of the step
         *                 overlaps the cell (strict)
         * @param longStep the step was longer than 0.99999 (the game does not test the box then)
         * @param edge     moving the box by {@link #EDGE} would change {@code flag}: the client's box, a little
         *                 different from ours, may decide the other way
         */
        void visit(int x, int y, int z, boolean flag, boolean longStep, boolean edge);
    }

    /** the game's 1.0E-5F, as a double (EntityDimensions deflate, the hit clamp). */
    static final double EPSILON = (double) 1.0E-5F;
    /** BUBBLE_EDGE, how close to a cell face a box face is too close to tell whether it touches. */
    static final double EDGE = 1.0E-7;
    /** Mth.square(0.9999900000002526): longer steps do not test the box (Entity.checkInsideBlocks). */
    private static final double LONG_STEP = 0.9999900000002526 * 0.9999900000002526;
    /** Mth.square(1.0E-5F), in float as in the game, then widened. */
    private static final double SHORT_TRAVEL = (double) (1.0E-5F * 1.0E-5F);
    /** the step budget of a movement (Entity.checkInsideBlocks(List, ...)). */
    private static final int STEPS = 16;

    private static final int X = 0;
    private static final int Y = 1;
    private static final int Z = 2;

    private InsideBlocks() {
    }

    /**
     * Entity.checkInsideBlocks for the one movement of the tick, from (fx, fy, fz) to (tx, ty, tz).
     * {@code axis}: Entity.move recorded it with its requested displacement (askX, askZ decide the order of the
     * horizontal axes); without it the movement is walked in one go. {@code half} and {@code height}: the
     * EntityDimensions of the box (width / 2 and height, floats widened).
     */
    static void visit(double fx, double fy, double fz, double tx, double ty, double tz, boolean axis, double askX,
                      double askZ, double half, double height, Visitor out) {
        Walk walk = new Walk(half, height, out);
        double dx = tx - fx;
        double dy = ty - fy;
        double dz = tz - fz;
        int left = STEPS;
        if (axis && dx * dx + dy * dy + dz * dz > 0.0) {
            // Direction.axisStepOrder: Y, then Z before X only when |x| < |z|
            int[] order = Math.abs(askX) < Math.abs(askZ) ? new int[]{Y, Z, X} : new int[]{Y, X, Z};
            double ax = fx;
            double ay = fy;
            double az = fz;
            for (int a : order) {
                double d = a == X ? dx : a == Y ? dy : dz;
                if (d != 0.0) {
                    // Vec3.relative(axis positive, d)
                    double bx = a == X ? ax + d : ax;
                    double by = a == Y ? ay + d : ay;
                    double bz = a == Z ? az + d : az;
                    left -= walk.check(ax, ay, az, bx, by, bz, left);
                    ax = bx;
                    ay = by;
                    az = bz;
                }
            }
        } else {
            left -= walk.check(fx, fy, fz, tx, ty, tz, STEPS);
        }
        if (left <= 0) {
            walk.check(tx, ty, tz, tx, ty, tz, 1);
        }
    }

    /** the state of one Entity.checkInsideBlocks call (the visited set of the tick). */
    private static final class Walk {
        final double half;
        final double height;
        final Visitor out;
        final Set<Long> visited = new HashSet<>();
        // the check in progress
        int max;
        int counter;
        boolean longStep;
        double bx0;
        double by0;
        double bz0;
        double bx1;
        double by1;
        double bz1;

        Walk(double half, double height, Visitor out) {
            this.half = half;
            this.height = height;
            this.out = out;
        }

        /** Entity.checkInsideBlocks(from, to, ..., max): the steps it used (the last step seen + 1). */
        int check(double fx, double fy, double fz, double tx, double ty, double tz, int max) {
            // makeBoundingBox(to).deflate(1.0E-5F)
            bx0 = tx - half + EPSILON;
            by0 = ty + EPSILON;
            bz0 = tz - half + EPSILON;
            bx1 = tx + half - EPSILON;
            by1 = ty + height - EPSILON;
            bz1 = tz + half - EPSILON;
            double ddx = tx - fx;
            double ddy = ty - fy;
            double ddz = tz - fz;
            longStep = ddx * ddx + ddy * ddy + ddz * ddz > LONG_STEP;
            this.max = max;
            counter = 0;
            between(fx, fy, fz, tx, ty, tz);
            return counter + 1;
        }

        /** The visitor of Entity.checkInsideBlocks: false stops the walk. */
        private boolean visit(int x, int y, int z, int step) {
            if (step >= max) {
                return false;
            }
            counter = step;
            if (visited.add(key(x, y, z))) {
                boolean flag = longStep || overlaps(x, y, z, 0.0);
                boolean edge = !longStep && overlaps(x, y, z, EDGE) != overlaps(x, y, z, -EDGE);
                out.visit(x, y, z, flag, longStep, edge);
            }
            return true;
        }

        /** AABB.intersects(cell) for the box of the step, inflated by {@code m} (deflated when negative). */
        private boolean overlaps(int x, int y, int z, double m) {
            return bx0 - m < x + 1 && bx1 + m > x && by0 - m < y + 1 && by1 + m > y && bz0 - m < z + 1 && bz1 + m > z;
        }

        /** BlockGetter.forEachBlockIntersectedBetween(from, to, box). */
        private void between(double fx, double fy, double fz, double tx, double ty, double tz) {
            double vx = tx - fx;
            double vy = ty - fy;
            double vz = tz - fz;
            if (vx * vx + vy * vy + vz * vz < SHORT_TRAVEL) {
                // BlockPos.betweenClosed(box): x fastest, then y, then z
                int x0 = floor(bx0);
                int x1 = floor(bx1);
                int y0 = floor(by0);
                int y1 = floor(by1);
                int z0 = floor(bz0);
                int z1 = floor(bz1);
                for (int z = z0; z <= z1; z++) {
                    for (int y = y0; y <= y1; y++) {
                        for (int x = x0; x <= x1; x++) {
                            if (!visit(x, y, z, 0)) {
                                return;
                            }
                        }
                    }
                }
                return;
            }
            Set<Long> seen = new HashSet<>();
            // the box where the step began: box.move(travel.scale(-1))
            if (!corners(floor(bx0 + -vx), floor(by0 + -vy), floor(bz0 + -vz), floor(bx1 + -vx), floor(by1 + -vy),
                    floor(bz1 + -vz), vx, vy, vz, seen, 0, false)) {
                return;
            }
            int steps = alongTravel(seen, vx, vy, vz);
            if (steps < 0) {
                return;
            }
            corners(floor(bx0), floor(by0), floor(bz0), floor(bx1), floor(by1), floor(bz1), vx, vy, vz, seen, steps + 1,
                    true);
        }

        /**
         * BlockPos.betweenCornersInDirection(x1..z2, travel), each cell visited at {@code step}. {@code onlyNew}: only
         * the cells {@code seen} did not have (the end box, the crossed cells); otherwise every cell, then added.
         */
        private boolean corners(int x1, int y1, int z1, int x2, int y2, int z2, double vx, double vy, double vz,
                                Set<Long> seen, int step, boolean onlyNew) {
            int minX = Math.min(x1, x2);
            int minY = Math.min(y1, y2);
            int minZ = Math.min(z1, z2);
            int sizeX = Math.max(x1, x2) - minX;
            int sizeY = Math.max(y1, y2) - minY;
            int sizeZ = Math.max(z1, z2) - minZ;
            int startX = vx >= 0.0 ? minX : minX + sizeX;
            int startY = vy >= 0.0 ? minY : minY + sizeY;
            int startZ = vz >= 0.0 ? minZ : minZ + sizeZ;
            int sx = vx >= 0.0 ? 1 : -1;
            int sy = vy >= 0.0 ? 1 : -1;
            int sz = vz >= 0.0 ? 1 : -1;
            // Direction.axisStepOrder(travel): Y slowest, then Z before X only when |x| < |z|, the last one fastest
            boolean zFirst = Math.abs(vx) < Math.abs(vz);
            int size2 = zFirst ? sizeZ : sizeX;
            int size3 = zFirst ? sizeX : sizeZ;
            for (int i1 = 0; i1 <= sizeY; i1++) {
                for (int i2 = 0; i2 <= size2; i2++) {
                    for (int i3 = 0; i3 <= size3; i3++) {
                        int x = startX + sx * (zFirst ? i3 : i2);
                        int y = startY + sy * i1;
                        int z = startZ + sz * (zFirst ? i2 : i3);
                        if (onlyNew) {
                            if (seen.add(key(x, y, z)) && !visit(x, y, z, step)) {
                                return false;
                            }
                        } else {
                            if (!visit(x, y, z, step)) {
                                return false;
                            }
                            seen.add(key(x, y, z));
                        }
                    }
                }
            }
            return true;
        }

        /** BlockGetter.addCollisionsAlongTravel: the cells the leading corner crosses; -1 if the walk stopped. */
        private int alongTravel(Set<Long> seen, double vx, double vy, double vz) {
            double xs = bx1 - bx0;
            double ys = by1 - by0;
            double zs = bz1 - bz0;
            int[] corner = furthestCorner(vx, vy, vz);
            // AABB.getCenter: Mth.lerp(0.5, min, max)
            double cx = bx0 + 0.5 * (bx1 - bx0);
            double cy = by0 + 0.5 * (by1 - by0);
            double cz = bz0 + 0.5 * (bz1 - bz0);
            double ex = cx + xs * 0.5 * (double) corner[0];
            double ey = cy + ys * 0.5 * (double) corner[1];
            double ez = cz + zs * 0.5 * (double) corner[2];
            double fx = ex - vx;
            double fy = ey - vy;
            double fz = ez - vz;
            int x = floor(fx);
            int y = floor(fy);
            int z = floor(fz);
            int sx = sign(vx);
            int sy = sign(vy);
            int sz = sign(vz);
            double tdx = sx == 0 ? Double.MAX_VALUE : (double) sx / vx;
            double tdy = sy == 0 ? Double.MAX_VALUE : (double) sy / vy;
            double tdz = sz == 0 ? Double.MAX_VALUE : (double) sz / vz;
            double tmx = tdx * (sx > 0 ? 1.0 - frac(fx) : frac(fx));
            double tmy = tdy * (sy > 0 ? 1.0 - frac(fy) : frac(fy));
            double tmz = tdz * (sz > 0 ? 1.0 - frac(fz) : frac(fz));
            int steps = 0;
            while (tmx <= 1.0 || tmy <= 1.0 || tmz <= 1.0) {
                if (tmx < tmy) {
                    if (tmx < tmz) {
                        x += sx;
                        tmx += tdx;
                    } else {
                        z += sz;
                        tmz += tdz;
                    }
                } else if (tmy < tmz) {
                    y += sy;
                    tmy += tdy;
                } else {
                    z += sz;
                    tmz += tdz;
                }
                double[] hit = clip(x, y, z, x + 1, y + 1, z + 1, fx, fy, fz, ex, ey, ez);
                if (hit == null) {
                    continue;
                }
                steps++;
                double hx = clamp(hit[0], x + EPSILON, x + 1.0 - EPSILON);
                double hy = clamp(hit[1], y + EPSILON, y + 1.0 - EPSILON);
                double hz = clamp(hit[2], z + EPSILON, z + 1.0 - EPSILON);
                int x2 = floor(hx - xs * (double) corner[0]);
                int y2 = floor(hy - ys * (double) corner[1]);
                int z2 = floor(hz - zs * (double) corner[2]);
                if (!corners(x, y, z, x2, y2, z2, vx, vy, vz, seen, steps, true)) {
                    return -1;
                }
            }
            return steps;
        }
    }

    /** BlockGetter.getFurthestCorner. */
    static int[] furthestCorner(double vx, double vy, double vz) {
        double ax = Math.abs(vx);
        double ay = Math.abs(vy);
        double az = Math.abs(vz);
        int i = vx >= 0.0 ? 1 : -1;
        int j = vy >= 0.0 ? 1 : -1;
        int k = vz >= 0.0 ? 1 : -1;
        if (ax <= ay && ax <= az) {
            return new int[]{-i, -k, j};
        }
        if (ay <= az) {
            return new int[]{k, -j, -i};
        }
        return new int[]{-j, i, -k};
    }

    /** AABB.clip(min, max, from, to): where the segment enters the box, or null. */
    static double[] clip(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, double fx,
                         double fy, double fz, double tx, double ty, double tz) {
        double[] t = {1.0};
        double dx = tx - fx;
        double dy = ty - fy;
        double dz = tz - fz;
        boolean hit = false;
        if (dx > 1.0E-7) {
            hit |= clipPoint(t, dx, dy, dz, minX, minY, maxY, minZ, maxZ, fx, fy, fz);
        } else if (dx < -1.0E-7) {
            hit |= clipPoint(t, dx, dy, dz, maxX, minY, maxY, minZ, maxZ, fx, fy, fz);
        }
        if (dy > 1.0E-7) {
            hit |= clipPoint(t, dy, dz, dx, minY, minZ, maxZ, minX, maxX, fy, fz, fx);
        } else if (dy < -1.0E-7) {
            hit |= clipPoint(t, dy, dz, dx, maxY, minZ, maxZ, minX, maxX, fy, fz, fx);
        }
        if (dz > 1.0E-7) {
            hit |= clipPoint(t, dz, dx, dy, minZ, minX, maxX, minY, maxY, fz, fx, fy);
        } else if (dz < -1.0E-7) {
            hit |= clipPoint(t, dz, dx, dy, maxZ, minX, maxX, minY, maxY, fz, fx, fy);
        }
        if (!hit) {
            return null;
        }
        double d = t[0];
        return new double[]{fx + d * dx, fy + d * dy, fz + d * dz};
    }

    /** AABB.clipPoint: true if the plane is hit earlier than t[0] (then t[0] is the new time). */
    private static boolean clipPoint(double[] t, double da, double db, double dc, double plane, double minB, double maxB,
                                     double minC, double maxC, double sa, double sb, double sc) {
        double tt = (plane - sa) / da;
        double b = sb + tt * db;
        double c = sc + tt * dc;
        if (0.0 < tt && tt < t[0] && minB - 1.0E-7 < b && b < maxB + 1.0E-7 && minC - 1.0E-7 < c && c < maxC + 1.0E-7) {
            t[0] = tt;
            return true;
        }
        return false;
    }

    /** The cell key of PlayerPhysics.hull. */
    static long key(int x, int y, int z) {
        return ((long) x << 42) | (((long) y & 0x1FFFFF) << 21) | ((long) z & 0x1FFFFF);
    }

    /** Mth.floor. */
    static int floor(double v) {
        int i = (int) v;
        return v < (double) i ? i - 1 : i;
    }

    /** Mth.frac: d - Mth.lfloor(d). */
    private static double frac(double v) {
        long i = (long) v;
        long f = v < (double) i ? i - 1L : i;
        return v - (double) f;
    }

    /** Mth.sign. */
    private static int sign(double v) {
        if (v == 0.0) {
            return 0;
        }
        return v > 0.0 ? 1 : -1;
    }

    /** Mth.clamp(double). */
    private static double clamp(double v, double min, double max) {
        return v < min ? min : Math.min(v, max);
    }
}
