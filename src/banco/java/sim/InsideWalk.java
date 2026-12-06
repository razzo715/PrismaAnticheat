package sim;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Entity.checkInsideBlocks of the 1.21.2+ client, written for the bench from the game's code (Entity,
 * BlockGetter.forEachBlockIntersectedBetween and addCollisionsAlongTravel, BlockPos.betweenCornersInDirection,
 * Direction.axisStepOrder, AABB.clip), apart from the engine's InsideBlocks: bancoUnita compares the two.
 * {@link #walk} gives one entry per cell, at its first visit in the tick, in the game's order:
 * {x, y, z, touched (1/0), long step (1/0)}. A bubble column pushes only at a touched visit.
 */
final class InsideWalk {

    /** The game's 1.0E-5F, widened. */
    private static final double EPS = (double) 1.0E-5F;

    private final double half;
    private final double height;
    private final List<int[]> cells = new ArrayList<>();
    /** Entity.visitedBlocks: one visit per cell in the tick. */
    private final Set<String> tickCells = new HashSet<>();
    /** The check in progress: its step limit, the last step seen, its long step and its box. */
    private int limit;
    private int lastStep;
    private boolean longStep;
    private double[] box;

    private InsideWalk(double half, double height) {
        this.half = half;
        this.height = height;
    }

    /**
     * The tick's one movement, from {@code from} to {@code to}. {@code byAxis}: Entity.move recorded it with the
     * requested horizontal displacement (askX, askZ), walked one axis at a time; without it, in one go.
     */
    static List<int[]> walk(double[] from, double[] to, boolean byAxis, double askX, double askZ, double half,
                            double height) {
        InsideWalk w = new InsideWalk(half, height);
        double[] delta = {to[0] - from[0], to[1] - from[1], to[2] - from[2]};
        int left = 16;
        if (byAxis && delta[0] * delta[0] + delta[1] * delta[1] + delta[2] * delta[2] > 0.0) {
            double[] at = from.clone();
            for (int axis : stepOrder(askX, askZ)) {
                if (delta[axis] == 0.0) {
                    continue;
                }
                double[] next = at.clone();
                next[axis] = at[axis] + delta[axis];
                left -= w.check(at, next, left);
                at = next;
            }
        } else {
            left -= w.check(from, to, 16);
        }
        if (left <= 0) {
            // the budget ran out: the box at the end once more, one step
            w.check(to, to, 1);
        }
        return w.cells;
    }

    /** Direction.axisStepOrder: Y first, then Z before X only when |x| < |z|. */
    private static int[] stepOrder(double vx, double vz) {
        return Math.abs(vx) < Math.abs(vz) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
    }

    /** One Entity.checkInsideBlocks(from, to, ..., limit): the steps it used. */
    private int check(double[] from, double[] to, int stepLimit) {
        // makeBoundingBox(to).deflate(1.0E-5F)
        box = new double[]{to[0] - half + EPS, to[1] + EPS, to[2] - half + EPS,
                to[0] + half - EPS, to[1] + height - EPS, to[2] + half - EPS};
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        longStep = dx * dx + dy * dy + dz * dz > 0.9999900000002526 * 0.9999900000002526;
        limit = stepLimit;
        lastStep = 0;
        between(from, to);
        return lastStep + 1;
    }

    /** The visitor: false stops the whole walk of this check. */
    private boolean step(int x, int y, int z, int s) {
        if (s >= limit) {
            return false;
        }
        lastStep = s;
        if (tickCells.add(x + "," + y + "," + z)) {
            // AABB.intersects(BlockPos), skipped by a long step
            boolean touched = longStep || box[0] < x + 1 && box[3] > x && box[1] < y + 1 && box[4] > y
                    && box[2] < z + 1 && box[5] > z;
            cells.add(new int[]{x, y, z, touched ? 1 : 0, longStep ? 1 : 0});
        }
        return true;
    }

    /** BlockGetter.forEachBlockIntersectedBetween(from, to, box). */
    private void between(double[] from, double[] to) {
        double[] travel = {to[0] - from[0], to[1] - from[1], to[2] - from[2]};
        if (travel[0] * travel[0] + travel[1] * travel[1] + travel[2] * travel[2] < (double) (1.0E-5F * 1.0E-5F)) {
            // BlockPos.betweenClosed(box): x fastest, z slowest
            for (int z = fl(box[2]); z <= fl(box[5]); z++) {
                for (int y = fl(box[1]); y <= fl(box[4]); y++) {
                    for (int x = fl(box[0]); x <= fl(box[3]); x++) {
                        if (!step(x, y, z, 0)) {
                            return;
                        }
                    }
                }
            }
            return;
        }
        Set<String> seen = new HashSet<>();
        // the box where the step starts (box.move(travel.scale(-1)))
        for (int[] c : corners(fl(box[0] - travel[0]), fl(box[1] - travel[1]), fl(box[2] - travel[2]),
                fl(box[3] - travel[0]), fl(box[4] - travel[1]), fl(box[5] - travel[2]), travel)) {
            if (!step(c[0], c[1], c[2], 0)) {
                return;
            }
            seen.add(c[0] + "," + c[1] + "," + c[2]);
        }
        int crossed = alongTravel(seen, travel);
        if (crossed < 0) {
            return;
        }
        for (int[] c : corners(fl(box[0]), fl(box[1]), fl(box[2]), fl(box[3]), fl(box[4]), fl(box[5]), travel)) {
            if (seen.add(c[0] + "," + c[1] + "," + c[2]) && !step(c[0], c[1], c[2], crossed + 1)) {
                return;
            }
        }
    }

    /** BlockGetter.addCollisionsAlongTravel: the leading corner's ray, cell by cell. -1 = the walk stopped. */
    private int alongTravel(Set<String> seen, double[] travel) {
        double[] size = {box[3] - box[0], box[4] - box[1], box[5] - box[2]};
        int[] corner = furthestCorner(travel);
        double[] lead = new double[3];
        double[] start = new double[3];
        int[] cell = new int[3];
        int[] sign = new int[3];
        double[] delta = new double[3];
        double[] next = new double[3];
        for (int a = 0; a < 3; a++) {
            // AABB.getCenter (Mth.lerp 0.5), pushed to the corner
            double center = box[a] + 0.5 * (box[a + 3] - box[a]);
            lead[a] = center + size[a] * 0.5 * (double) corner[a];
            start[a] = lead[a] - travel[a];
            cell[a] = fl(start[a]);
            sign[a] = travel[a] == 0.0 ? 0 : travel[a] > 0.0 ? 1 : -1;
            delta[a] = sign[a] == 0 ? Double.MAX_VALUE : (double) sign[a] / travel[a];
            double frac = start[a] - (double) (long) Math.floor(start[a]);
            next[a] = delta[a] * (sign[a] > 0 ? 1.0 - frac : frac);
        }
        int crossed = 0;
        while (next[0] <= 1.0 || next[1] <= 1.0 || next[2] <= 1.0) {
            int a;
            if (next[0] < next[1]) {
                a = next[0] < next[2] ? 0 : 2;
            } else {
                a = next[1] < next[2] ? 1 : 2;
            }
            cell[a] += sign[a];
            next[a] += delta[a];
            double[] hit = clip(cell[0], cell[1], cell[2], start, lead);
            if (hit == null) {
                continue;
            }
            crossed++;
            int[] far = new int[3];
            for (int b = 0; b < 3; b++) {
                // Mth.clamp(hit, cell + 1.0E-5F, cell + 1 - 1.0E-5F)
                double lo = cell[b] + EPS;
                double h = hit[b] < lo ? lo : Math.min(hit[b], cell[b] + 1.0 - EPS);
                far[b] = fl(h - size[b] * (double) corner[b]);
            }
            for (int[] c : corners(cell[0], cell[1], cell[2], far[0], far[1], far[2], travel)) {
                if (seen.add(c[0] + "," + c[1] + "," + c[2]) && !step(c[0], c[1], c[2], crossed)) {
                    return -1;
                }
            }
        }
        return crossed;
    }

    /** BlockGetter.getFurthestCorner (as the game writes it). */
    private static int[] furthestCorner(double[] v) {
        double ax = Math.abs(v[0]);
        double ay = Math.abs(v[1]);
        double az = Math.abs(v[2]);
        int i = v[0] >= 0.0 ? 1 : -1;
        int j = v[1] >= 0.0 ? 1 : -1;
        int k = v[2] >= 0.0 ? 1 : -1;
        if (ax <= ay && ax <= az) {
            return new int[]{-i, -k, j};
        }
        return ay <= az ? new int[]{k, -j, -i} : new int[]{-j, i, -k};
    }

    /**
     * BlockPos.betweenCornersInDirection: the cells between two corners, the first axis of axisStepOrder slowest and
     * the last fastest, each from the side the travel leaves.
     */
    private static List<int[]> corners(int x1, int y1, int z1, int x2, int y2, int z2, double[] dir) {
        int[] lo = {Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2)};
        int[] hi = {Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2)};
        int[] order = stepOrder(dir[0], dir[2]);
        List<int[]> out = new ArrayList<>();
        int[] p = new int[3];
        for (int i0 = 0; i0 <= hi[order[0]] - lo[order[0]]; i0++) {
            p[order[0]] = along(lo, hi, dir, order[0], i0);
            for (int i1 = 0; i1 <= hi[order[1]] - lo[order[1]]; i1++) {
                p[order[1]] = along(lo, hi, dir, order[1], i1);
                for (int i2 = 0; i2 <= hi[order[2]] - lo[order[2]]; i2++) {
                    p[order[2]] = along(lo, hi, dir, order[2], i2);
                    out.add(p.clone());
                }
            }
        }
        return out;
    }

    private static int along(int[] lo, int[] hi, double[] dir, int a, int i) {
        return dir[a] >= 0.0 ? lo[a] + i : hi[a] - i;
    }

    /** AABB.clip(cell, from, to): where the segment enters the cell through a face, null if it does not. */
    private static double[] clip(int x, int y, int z, double[] from, double[] to) {
        double[] min = {x, y, z};
        double[] max = {x + 1, y + 1, z + 1};
        double[] d = {to[0] - from[0], to[1] - from[1], to[2] - from[2]};
        double best = 1.0;
        boolean found = false;
        for (int a = 0; a < 3; a++) {
            double plane;
            if (d[a] > 1.0E-7) {
                plane = min[a];
            } else if (d[a] < -1.0E-7) {
                plane = max[a];
            } else {
                continue;
            }
            int b = (a + 1) % 3;
            int c = (a + 2) % 3;
            double t = (plane - from[a]) / d[a];
            double pb = from[b] + t * d[b];
            double pc = from[c] + t * d[c];
            if (0.0 < t && t < best && min[b] - 1.0E-7 < pb && pb < max[b] + 1.0E-7
                    && min[c] - 1.0E-7 < pc && pc < max[c] + 1.0E-7) {
                best = t;
                found = true;
            }
        }
        if (!found) {
            return null;
        }
        return new double[]{from[0] + best * d[0], from[1] + best * d[1], from[2] + best * d[2]};
    }

    private static int fl(double v) {
        return (int) Math.floor(v);
    }
}
