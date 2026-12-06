package dev.prisma.ac.check.combat;

import java.util.List;

/**
 * v9: reconstruction of the hit for the hitbox check, without Bukkit (tested on
 * the bench).
 *
 * <h3>What the client saw</h3>
 * The server sends the target's position at time S; the client receives it
 * half a ping later and slides it over 3 ticks (player positions
 * arrive every 2 ticks); it hits; the hit reaches the server half a ping later,
 * at time A. So the target drawn at the moment of the hit is among the
 * server positions in {@code [A - ping - 250 ms, A - ping]}, plus a
 * margin for jitter.
 *
 * 0.8 used {@code [adesso - ping - 300 ms, adesso]}: with a running
 * target, the union of all those boxes was meters wide, and no expanded
 * hitbox could end up outside it. That is why the check caught nothing.
 *
 * <h3>The hitbox</h3>
 * Since 1.9 the client aims at the entity's exact box (the 0.1 margin
 * belonged to 1.8). Only {@code expand} is allowed, for rounding.
 */
public final class HitboxResolver {

    private HitboxResolver() {
    }

    /** Start and end of the window of visible samples, in server ms. */
    public static long[] window(long arrivedAt, int pingMs) {
        int ping = Math.max(0, pingMs);
        long jitter = 60L + (long) (ping * 0.15);
        long from = arrivedAt - ping - 250L - jitter;
        long to = arrivedAt - ping + 50L + jitter;
        return new long[]{from, to};
    }

    /**
     * How far, in the most favorable case, the look misses the box.
     *
     * @param eyeHeights  possible eye heights above the feet
     * @param rotations   candidate rotations {yaw, pitch}; the yaw and pitch
     *                    of two nearby candidates are also tried
     * @param boxes       candidate hitboxes {minX, minY, minZ, maxX, maxY, maxZ}
     * @return 0 if a ray hits; Double.MAX_VALUE if there is nothing to try
     */
    public static double miss(double feetX, double feetY, double feetZ, double[] eyeHeights,
                              List<float[]> rotations, List<double[]> boxes, double expand, double reach) {
        double best = Double.MAX_VALUE;
        int n = rotations.size();
        for (int i = 0; i < n; i++) {
            for (int j = Math.max(0, i - 1); j <= Math.min(n - 1, i + 1); j++) {
                float yaw = rotations.get(i)[0];
                float pitch = rotations.get(j)[1];
                double[] look = HitboxMath.look(yaw, pitch);
                for (double eye : eyeHeights) {
                    double ey = feetY + eye;
                    for (double[] box : boxes) {
                        double m = HitboxMath.miss(feetX, ey, feetZ, look[0], look[1], look[2], box, expand, reach);
                        if (m < best) {
                            best = m;
                            if (best <= 0.0) {
                                return 0.0;
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * v9: the positions DRAWN by the client at the moment of the hit, reconstructed
     * by redoing its interpolation tick by tick (idea from Grim's entity
     * replication, rewritten).
     *
     * <h3>What is known, exactly</h3>
     * <ul>
     *   <li>the positions the server sent to THIS client for that
     *       target, and for each one the transaction sent just before it
     *       ({@code seqBefore}): one transaction per tick, so the packet
     *       lies between transaction {@code s} and {@code s+1};</li>
     *   <li>for each transaction, the client tick in which the reply came
     *       back (1.21.2+ clients close every tick with a packet):
     *       the position was processed between those two ticks;</li>
     *   <li>the client tick in which the hit arrived.</li>
     * </ul>
     * The client processes packets at the start of the tick, then hits, then does one
     * interpolation step: {@code pos += (target - pos) / steps}, with 3
     * steps for each new position. All the still-possible processing ticks
     * are tried for the last positions (usually just one), which yields
     * the few possible drawn positions.
     *
     * @param updates  {seqBefore, x, y, z} in send order
     * @param pongTick transaction seq -> client tick of the reply, -1 if not yet
     * @return possible bottom centers {x, y, z}; empty if it cannot be reconstructed
     */
    public static List<double[]> displayCenters(List<double[]> updates,
                                                java.util.function.LongToIntFunction pongTick,
                                                int attackTick) {
        List<double[]> out = new java.util.ArrayList<>();
        int n = updates.size();
        if (n == 0) {
            return out;
        }
        // For each position: the first and the last possible processing tick.
        int[] lo = new int[n];
        int[] hi = new int[n];
        boolean[] maybeLater = new boolean[n];
        int firstKnown = -1;
        for (int i = 0; i < n; i++) {
            long seq = (long) updates.get(i)[0];
            int before = pongTick.applyAsInt(seq);
            int after = pongTick.applyAsInt(seq + 1);
            if (before < 0) {
                // the previous transaction has not come back yet: the client has not
                // processed this position either
                lo[i] = Integer.MAX_VALUE;
                hi[i] = Integer.MAX_VALUE;
                maybeLater[i] = true;
                continue;
            }
            lo[i] = before;
            if (after >= 0) {
                hi[i] = Math.min(after, attackTick);
                maybeLater[i] = after > attackTick;
            } else {
                hi[i] = attackTick;
                maybeLater[i] = true;
            }
            if (lo[i] > attackTick) {
                lo[i] = Integer.MAX_VALUE;
                hi[i] = Integer.MAX_VALUE;
                maybeLater[i] = true;
            }
            if (firstKnown < 0) {
                firstKnown = i;
            }
        }
        if (firstKnown < 0) {
            return out;
        }
        // Start from a position already reached: at least 4 updates
        // before the last ones, or the first known one.
        int last = n - 1;
        while (last >= 0 && lo[last] == Integer.MAX_VALUE) {
            last--;
        }
        if (last < 0) {
            return out;
        }
        int start = Math.max(firstKnown, last - 12);
        int free = Math.max(start + 1, last - 2);
        int[] ticks = new int[n];
        enumerate(updates, lo, hi, maybeLater, start, free, last, free, ticks, attackTick, out);
        return out;
    }

    /** Tries all the possible processing ticks (in order) for the last positions. */
    private static void enumerate(List<double[]> updates, int[] lo, int[] hi, boolean[] maybeLater,
                                  int start, int free, int last, int index, int[] ticks,
                                  int attackTick, List<double[]> out) {
        if (out.size() > 64) {
            return;
        }
        if (index > last) {
            simulate(updates, lo, start, free, last, ticks, attackTick, out);
            return;
        }
        int min = lo[index];
        if (index > free) {
            min = Math.max(min, ticks[index - 1] == Integer.MAX_VALUE ? Integer.MAX_VALUE : ticks[index - 1]);
        }
        if (min != Integer.MAX_VALUE) {
            for (int t = min; t <= hi[index]; t++) {
                ticks[index] = t;
                enumerate(updates, lo, hi, maybeLater, start, free, last, index + 1, ticks, attackTick, out);
            }
        }
        if (maybeLater[index]) {
            // not yet processed at the moment of the hit: neither are the following ones
            for (int k = index; k <= last; k++) {
                ticks[k] = Integer.MAX_VALUE;
            }
            simulate(updates, lo, start, free, last, ticks, attackTick, out);
        }
    }

    private static void simulate(List<double[]> updates, int[] lo, int start, int free, int last,
                                 int[] ticks, int attackTick, List<double[]> out) {
        // the old positions: processed at the first possible tick
        int[] when = new int[last + 1];
        for (int i = start; i <= last; i++) {
            when[i] = i < free ? lo[i] : ticks[i];
        }
        double[] pos = null;
        double[] target = null;
        int steps = 0;
        int from = when[start];
        int next = start;
        for (int t = from; t <= attackTick; t++) {
            while (next <= last && when[next] == t) {
                double[] u = updates.get(next);
                double[] p = {u[1], u[2], u[3]};
                if (pos == null) {
                    pos = p;
                    target = p;
                    steps = 0;
                } else {
                    target = p;
                    steps = 3;
                }
                next++;
            }
            if (t == attackTick) {
                if (pos != null) {
                    out.add(pos.clone());
                }
                return;
            }
            if (pos != null && steps > 0) {
                pos = step(pos, target, steps);
                steps--;
            }
            // skips the empty ticks when there is nothing to interpolate
            if (steps == 0 && next <= last && when[next] != Integer.MAX_VALUE && when[next] > t + 1) {
                t = Math.min(when[next], attackTick) - 1;
            } else if (steps == 0 && (next > last || when[next] == Integer.MAX_VALUE)) {
                t = attackTick - 1;
            }
        }
    }

    private static double[] step(double[] pos, double[] target, int steps) {
        return new double[]{pos[0] + (target[0] - pos[0]) / steps, pos[1] + (target[1] - pos[1]) / steps,
                pos[2] + (target[2] - pos[2]) / steps};
    }

    /** Bottom center (x, feet, z) of a sample. */
    private static double[] center(double[] s) {
        return new double[]{(s[1] + s[4]) / 2.0, s[2], (s[3] + s[6]) / 2.0};
    }

    /** Width x, height, width z of a sample. */
    private static double[] size(double[] s) {
        return new double[]{s[4] - s[1], s[5] - s[2], s[6] - s[3]};
    }

    private static double[] box(double[] c, double[] size) {
        return new double[]{c[0] - size[0] / 2, c[1], c[2] - size[2] / 2,
                c[0] + size[0] / 2, c[1] + size[1], c[2] + size[2] / 2};
    }
}
