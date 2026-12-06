package dev.prisma.ac.check.combat;

import dev.prisma.ac.platform.BlockWorld;

import java.util.ArrayList;
import java.util.List;

/**
 * Hand no clip: hitting a player, or opening a chest, THROUGH a wall.
 *
 * The vanilla client, before hitting or using a block, casts a ray
 * from the eyes along the view and takes the FIRST thing it meets. If there
 * is a wall in between, the hit or the click lands on the wall. The cheat skips
 * this ray and sends the server the hit (or the click on the chest) as if
 * the wall were not there.
 *
 * <h3>How the ray is reconstructed without accusing anyone</h3>
 * Every doubt goes in the player's favor:
 * <ul>
 *   <li>possible eye heights (standing, crouching...);</li>
 *   <li>for hits: the positions where the client may have seen the
 *       target within its ping, and many points of its hitbox;</li>
 *   <li>for blocks: the exact clicked point declared by the client, the
 *       center and the corners of the clicked face;</li>
 *   <li>TWO rays for each test: one with the collision shapes and one with the
 *       outlines. A block "covers" only if it stops BOTH. So a fence
 *       (collision 1.5 high, outline 1 high) does not cover what is visible
 *       above its outline, and tall grass (outline but no collision)
 *       covers nothing.</li>
 * </ul>
 * ONE combination with a clear path is enough to say "visible". Only what
 * is really behind a solid block remains "blocked".
 */
public final class HitRaycast {

    /** Outcome of the test. */
    public enum Result {
        VISIBLE,
        BLOCKED,
        /** Not judgeable: eyes inside a block, missing world... */
        UNKNOWN
    }

    /** Vanilla hitbox margin for the hit. */
    private static final double HITBOX_MARGIN = 0.1;

    /** The block that stopped the last ray, {x, y, z}, or null. */
    private int[] lastBlocker;

    public int[] getLastBlocker() {
        return lastBlocker;
    }

    // ------------------------------------------------------------------
    // Hits on entities
    // ------------------------------------------------------------------

    /**
     * @param eyeHeights  eye heights to try, from the feet
     * @param boxes       candidate hitboxes of the target: {minX,minY,minZ,maxX,maxY,maxZ}
     */
    public Result testEntity(BlockWorld world, double footX, double footY, double footZ,
                             double[] eyeHeights, List<double[]> boxes, float yaw, float pitch) {
        lastBlocker = null;
        if (world == null || boxes.isEmpty()) {
            return Result.UNKNOWN;
        }
        double[] look = HitboxMath.look(yaw, pitch);

        boolean anyEyeUsable = false;
        for (double eyeHeight : eyeHeights) {
            double ex = footX;
            double ey = footY + eyeHeight;
            double ez = footZ;
            if (eyeInsideBlock(world, ex, ey, ez)) {
                continue;
            }
            anyEyeUsable = true;
            for (double[] raw : boxes) {
                double[] box = {
                        raw[0] - HITBOX_MARGIN, raw[1] - HITBOX_MARGIN, raw[2] - HITBOX_MARGIN,
                        raw[3] + HITBOX_MARGIN, raw[4] + HITBOX_MARGIN, raw[5] + HITBOX_MARGIN};
                if (inside(ex, ey, ez, box)) {
                    return Result.VISIBLE;
                }
                for (double[] point : entityPoints(ex, ey, ez, look, box)) {
                    if (clear(world, ex, ey, ez, point, null)) {
                        return Result.VISIBLE;
                    }
                }
            }
        }
        return anyEyeUsable ? Result.BLOCKED : Result.UNKNOWN;
    }

    // ------------------------------------------------------------------
    // Click on a block (chest, doors, buttons, placements, digging)
    // ------------------------------------------------------------------

    /**
     * @param target   the clicked block {x, y, z}
     * @param points   points of the block to try (the first should be
     *                 the exact one declared by the client)
     */
    public Result testBlock(BlockWorld world, double footX, double footY, double footZ,
                            double[] eyeHeights, int[] target, List<double[]> points) {
        lastBlocker = null;
        if (world == null || target == null || points.isEmpty()) {
            return Result.UNKNOWN;
        }
        boolean anyEyeUsable = false;
        for (double eyeHeight : eyeHeights) {
            double ex = footX;
            double ey = footY + eyeHeight;
            double ez = footZ;
            if (eyeInsideBlock(world, ex, ey, ez)) {
                continue;
            }
            anyEyeUsable = true;
            // Eyes inside the cell of the clicked block: no wall in between.
            if ((int) Math.floor(ex) == target[0] && (int) Math.floor(ey) == target[1]
                    && (int) Math.floor(ez) == target[2]) {
                return Result.VISIBLE;
            }
            for (double[] point : points) {
                if (clear(world, ex, ey, ez, point, target)) {
                    return Result.VISIBLE;
                }
            }
        }
        return anyEyeUsable ? Result.BLOCKED : Result.UNKNOWN;
    }

    /**
     * Points of the clicked face: center, four inset corners and (0.12.1) a 5x5 grid that reaches to one
     * hundredth from the edges. Of a face seen edge-on, behind a taller block, only a strip along an edge may
     * remain uncovered: the vanilla ray hits it, the center and the corners at 0.1 from the edge alone do not
     * (in combat, with many CPS, clicks end up there too).
     */
    public static List<double[]> facePoints(int bx, int by, int bz, int modX, int modY, int modZ) {
        List<double[]> out = new ArrayList<>(30);
        double cx = bx + 0.5 + modX * 0.499;
        double cy = by + 0.5 + modY * 0.499;
        double cz = bz + 0.5 + modZ * 0.499;
        out.add(new double[]{cx, cy, cz});
        double in = 0.4;
        double[][] offsets = {{-in, -in}, {-in, in}, {in, -in}, {in, in}};
        for (double[] o : offsets) {
            out.add(onFace(cx, cy, cz, modX, modY, o[0], o[1]));
        }
        double[] grid = {-0.49, -0.25, 0.0, 0.25, 0.49};
        for (double a : grid) {
            for (double b : grid) {
                if (a != 0.0 || b != 0.0) {
                    out.add(onFace(cx, cy, cz, modX, modY, a, b));
                }
            }
        }
        // center of the block: for small ones (buttons, levers) that is what counts
        out.add(new double[]{bx + 0.5, by + 0.5, bz + 0.5});
        return out;
    }

    private static double[] onFace(double cx, double cy, double cz, int modX, int modY, double a, double b) {
        if (modX != 0) {
            return new double[]{cx, cy + a, cz + b};
        } else if (modY != 0) {
            return new double[]{cx + a, cy, cz + b};
        }
        return new double[]{cx + a, cy + b, cz};
    }

    /**
     * 0.12.1: the client's REAL ray, like Minecraft.pick: from the eyes along the view. If for one of the
     * rotations (and one of the eye heights) it enters the cell of the clicked block before any other block
     * that would stop it, the block was under the crosshair: VISIBLE. BLOCKED if the ray reaches it but after a
     * wall, UNKNOWN if no ray passes through the cell (rotation that does not look there) or the eyes are all
     * inside a block. With the exact rotation of the click a vanilla client always gives VISIBLE.
     */
    public Result testLook(BlockWorld world, double footX, double footY, double footZ, double[] eyeHeights,
                           int[] target, List<float[]> rotations, double reach) {
        lastBlocker = null;
        if (world == null || target == null || rotations == null || rotations.isEmpty()) {
            return Result.UNKNOWN;
        }
        // half a hundredth of margin: the client computes sines and cosines with the tables (Mth), a ray grazing the
        // edge may enter the cell for it and miss it by a hair here
        double m = 0.005;
        double[] cell = {target[0] - m, target[1] - m, target[2] - m,
                target[0] + 1.0 + m, target[1] + 1.0 + m, target[2] + 1.0 + m};
        boolean crossed = false;
        int[] blocker = null;
        for (float[] rotation : rotations) {
            double[] look = HitboxMath.look(rotation[0], rotation[1]);
            for (double eyeHeight : eyeHeights) {
                double ex = footX;
                double ey = footY + eyeHeight;
                double ez = footZ;
                if (eyeInsideBlock(world, ex, ey, ez)) {
                    continue;
                }
                double entry = rayBoxEntry(ex, ey, ez, look[0], look[1], look[2], cell);
                if (entry < 0.0 || entry > reach) {
                    continue;
                }
                crossed = true;
                // one hundredth inside the cell: the ray must reach it with no walls before
                double[] point = {ex + look[0] * (entry + 0.01), ey + look[1] * (entry + 0.01),
                        ez + look[2] * (entry + 0.01)};
                if (clear(world, ex, ey, ez, point, target)) {
                    lastBlocker = null;
                    return Result.VISIBLE;
                }
                if (blocker == null) {
                    blocker = lastBlocker;
                }
            }
        }
        lastBlocker = blocker;
        return crossed ? Result.BLOCKED : Result.UNKNOWN;
    }

    // ------------------------------------------------------------------

    /** Points of the hitbox to try, in order of probability. */
    private static List<double[]> entityPoints(double ex, double ey, double ez, double[] look, double[] b) {
        List<double[]> points = new ArrayList<>(16);
        double t = rayBoxEntry(ex, ey, ez, look[0], look[1], look[2], b);
        if (t >= 0.0) {
            points.add(new double[]{ex + look[0] * t, ey + look[1] * t, ez + look[2] * t});
        }
        points.add(new double[]{clamp(ex, b[0], b[3]), clamp(ey, b[1], b[4]), clamp(ez, b[2], b[5])});
        double cx = (b[0] + b[3]) * 0.5;
        double cz = (b[2] + b[5]) * 0.5;
        points.add(new double[]{cx, (b[1] + b[4]) * 0.5, cz});
        points.add(new double[]{cx, b[4] - 0.15, cz});
        double in = 0.05;
        double[] ys = {(b[1] + b[4]) * 0.5, b[4] - 0.15, b[1] + 0.15};
        double[][] corners = {{b[0] + in, b[2] + in}, {b[0] + in, b[5] - in},
                {b[3] - in, b[2] + in}, {b[3] - in, b[5] - in}};
        for (double y : ys) {
            for (double[] c : corners) {
                points.add(new double[]{c[0], y, c[1]});
            }
        }
        return points;
    }

    /**
     * Clear path between the eyes and the point? Covered only if a block
     * OTHER than the target stops both the collision ray and the outline
     * ray before reaching the point.
     */
    private boolean clear(BlockWorld world, double ex, double ey, double ez, double[] p, int[] target) {
        double dx = p[0] - ex;
        double dy = p[1] - ey;
        double dz = p[2] - ez;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 1.0e-4) {
            return true;
        }
        double ux = dx / dist;
        double uy = dy / dist;
        double uz = dz / dist;
        int[] collider = obstruction(world.rayTrace(ex, ey, ez, ux, uy, uz, dist, true), ex, ey, ez, dist, target);
        if (collider == null) {
            return true;
        }
        int[] outline = obstruction(world.rayTrace(ex, ey, ez, ux, uy, uz, dist, false), ex, ey, ez, dist, target);
        if (outline == null) {
            return true;
        }
        if (!fullCube(world, collider)) {
            // a thin block in between (trapdoor, slab, pane, fence...): standing inside or against it, the eyes the
            // server computes differ from the client's by a few hundredths and the ray grazes its edge. Through-wall
            // hits and clicks go through walls: only a full block counts as one
            return true;
        }
        lastBlocker = collider;
        return false;
    }

    /** Is the block's collision shape the whole cube? */
    private static boolean fullCube(BlockWorld world, int[] block) {
        for (double[] b : world.collisionBoxes(block[0], block[1], block[2])) {
            if (b[3] - b[0] > 0.999 && b[4] - b[1] > 0.999 && b[5] - b[2] > 0.999) {
                return true;
            }
        }
        return false;
    }

    /** The block that stops the ray BEFORE the point (excluding the target), or null. */
    private static int[] obstruction(double[] hit, double ex, double ey, double ez, double dist, int[] target) {
        if (hit == null) {
            return null;
        }
        int[] block = {(int) hit[3], (int) hit[4], (int) hit[5]};
        if (target != null && block[0] == target[0] && block[1] == target[1] && block[2] == target[2]) {
            return null;
        }
        double hx = hit[0] - ex;
        double hy = hit[1] - ey;
        double hz = hit[2] - ez;
        // The block must be BEFORE the point, with a margin: a block that
        // touches the hitbox (the target leaning against the wall) is not in between.
        if (Math.sqrt(hx * hx + hy * hy + hz * hz) >= dist - 0.05) {
            return null;
        }
        return block;
    }

    private static boolean eyeInsideBlock(BlockWorld world, double x, double y, double z) {
        return world.isSolid((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    /** Entry distance of the ray into the box, or -1 if it misses it. */
    public static double rayBoxEntry(double ox, double oy, double oz,
                              double dx, double dy, double dz, double[] b) {
        double tMin = 0.0;
        double tMax = 8.0;
        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        for (int axis = 0; axis < 3; axis++) {
            double min = b[axis];
            double max = b[axis + 3];
            if (Math.abs(d[axis]) < 1.0e-9) {
                if (o[axis] < min || o[axis] > max) {
                    return -1.0;
                }
                continue;
            }
            double t1 = (min - o[axis]) / d[axis];
            double t2 = (max - o[axis]) / d[axis];
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return -1.0;
            }
        }
        return tMin;
    }

    private static boolean inside(double x, double y, double z, double[] b) {
        return x >= b[0] && x <= b[3] && y >= b[1] && y <= b[4] && z >= b[2] && z <= b[5];
    }

    private static double clamp(double v, double min, double max) {
        return v < min ? min : (v > max ? max : v);
    }
}
