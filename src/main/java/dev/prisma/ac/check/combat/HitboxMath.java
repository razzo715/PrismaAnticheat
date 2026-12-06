package dev.prisma.ac.check.combat;

/**
 * Hit geometry: how far a ray (the view) misses a box (the
 * hitbox). No dependency on Bukkit: it can be verified by hand.
 */
public final class HitboxMath {

    private HitboxMath() {
    }

    /**
     * Minimum distance between the view segment [0, maxT] and the box.
     * 0 if the ray goes through it.
     *
     * The point-box distance along a line is a convex function of the
     * parameter, so a ternary search is enough: no special cases.
     */
    public static double miss(double ox, double oy, double oz,
                              double dx, double dy, double dz,
                              double[] box, double margin, double maxT) {
        double[] b = {box[0] - margin, box[1] - margin, box[2] - margin,
                box[3] + margin, box[4] + margin, box[5] + margin};
        if (HitRaycast.rayBoxEntry(ox, oy, oz, dx, dy, dz, b) >= 0.0) {
            return 0.0;
        }
        double lo = 0.0;
        double hi = maxT;
        for (int i = 0; i < 60; i++) {
            double m1 = lo + (hi - lo) / 3.0;
            double m2 = hi - (hi - lo) / 3.0;
            if (distance(ox + dx * m1, oy + dy * m1, oz + dz * m1, b)
                    <= distance(ox + dx * m2, oy + dy * m2, oz + dz * m2, b)) {
                hi = m2;
            } else {
                lo = m1;
            }
        }
        double t = (lo + hi) / 2.0;
        return distance(ox + dx * t, oy + dy * t, oz + dz * t, b);
    }

    /** Unit view vector, Minecraft conventions. */
    public static double[] look(float yaw, float pitch) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(pitch);
        return new double[]{-Math.sin(rad) * Math.cos(prad), -Math.sin(prad), Math.cos(rad) * Math.cos(prad)};
    }

    private static double distance(double x, double y, double z, double[] b) {
        double ex = Math.max(Math.max(b[0] - x, 0.0), x - b[3]);
        double ey = Math.max(Math.max(b[1] - y, 0.0), y - b[4]);
        double ez = Math.max(Math.max(b[2] - z, 0.0), z - b[5]);
        return Math.sqrt(ex * ex + ey * ey + ez * ez);
    }
}
