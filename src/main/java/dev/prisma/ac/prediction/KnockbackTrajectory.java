package dev.prisma.ac.prediction;

/**
 * v9.4 - The trajectory of a knockback, tick by tick, for the FORCED KNOCKBACK
 * of the velocity check (Grim's setback, rewritten for PrismaAC).
 *
 * Vanilla physics WITHOUT keys: the tick starts from the knockback velocity,
 * moves with collisions (first the vertical, then the two horizontal axes,
 * the longer one first, like Direction.axisStepOrder), then gravity
 * {@code (vy - 0.08) * 0.98} and horizontal friction. The friction is read with
 * the state at the START of the tick (LivingEntity.travel): 0.546 if the
 * knockback was taken on the ground, then 0.91 in the air.
 *
 * Whatever the simple physics does not model SHORTENS it, never lengthens it:
 * <ul>
 *   <li>no steps (against a low wall it stops);</li>
 *   <li>on landing it stops (on the ground it would still slide a bit);</li>
 *   <li>water, cobwebs, ladders, powder snow: it stops before entering them;</li>
 *   <li>ice friction is not used (0.546 for all blocks).</li>
 * </ul>
 * This way the forced position is never farther than the one that
 * vanilla, without keys, would have reached.
 */
public final class KnockbackTrajectory {

    /** The world as seen by the trajectory. On the server: the collision shapes of the blocks. */
    public interface Collider {
        /** Movement along the axis (0=x, 1=y, 2=z), shortened by collisions. */
        double clip(double[] box, int axis, double move);

        /** true if the bounding box touches a solid block. */
        boolean collides(double[] box);

        /** true if the bounding box touches something the simple physics does not know. */
        boolean special(double[] box);
    }

    /** Where and how the trajectory ends. */
    public static final class State {
        public final double x;
        public final double y;
        public final double z;
        public final double vx;
        public final double vy;
        public final double vz;
        /** Simulated ticks. */
        public final int ticks;
        /** Landed (or stopped by a special block): zero velocity. */
        public final boolean stopped;

        State(double x, double y, double z, double vx, double vy, double vz, int ticks, boolean stopped) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.vx = vx;
            this.vy = vy;
            this.vz = vz;
            this.ticks = ticks;
            this.stopped = stopped;
        }
    }

    public static final double GROUND_DECAY = 0.6 * 0.91;
    public static final double AIR_DECAY = 0.91;

    private KnockbackTrajectory() {
    }

    /**
     * @param minTicks     minimum ticks to simulate (those already elapsed since the knockback)
     * @param maxTicks     cap
     * @param untilLanding true = continue until landing (or the cap)
     * @return null if the start is already inside a block
     */
    public static State simulate(Collider world, double x, double y, double z,
                                 double vx, double vy, double vz, boolean startGround,
                                 double width, double height, double gravity,
                                 int minTicks, int maxTicks, boolean untilLanding) {
        double half = width / 2.0;
        double[] box = {x - half, y, z - half, x + half, y + height, z + half};
        if (world.collides(box)) {
            return null;
        }
        int limit = Math.max(1, Math.min(maxTicks, untilLanding ? maxTicks : Math.max(1, minTicks)));
        for (int t = 1; t <= limit; t++) {
            double[] before = box.clone();
            double dy = world.clip(box, 1, vy);
            shift(box, 0, dy, 0);
            double dx;
            double dz;
            if (Math.abs(vx) < Math.abs(vz)) {
                dz = world.clip(box, 2, vz);
                shift(box, 0, 0, dz);
                dx = world.clip(box, 0, vx);
                shift(box, dx, 0, 0);
            } else {
                dx = world.clip(box, 0, vx);
                shift(box, dx, 0, 0);
                dz = world.clip(box, 2, vz);
                shift(box, 0, 0, dz);
            }
            if (world.special(box)) {
                // Before entering them: the physics there is different.
                return state(before, half, 0.0, 0.0, 0.0, t - 1, true);
            }
            boolean landed = vy < 0.0 && dy != vy;
            if (landed) {
                return state(box, half, 0.0, 0.0, 0.0, t, true);
            }
            if (dy != vy) {
                vy = 0.0; // ceiling
            }
            if (dx != vx) {
                vx = 0.0;
            }
            if (dz != vz) {
                vz = 0.0;
            }
            vy = (vy - gravity) * 0.98;
            double decay = t == 1 && startGround ? GROUND_DECAY : AIR_DECAY;
            vx *= decay;
            vz *= decay;
        }
        return state(box, half, vx, vy, vz, limit, false);
    }

    private static State state(double[] box, double half, double vx, double vy, double vz,
                               int ticks, boolean stopped) {
        return new State(box[0] + half, box[1], box[2] + half, vx, vy, vz, ticks, stopped);
    }

    private static void shift(double[] b, double dx, double dy, double dz) {
        b[0] += dx;
        b[3] += dx;
        b[1] += dy;
        b[4] += dy;
        b[2] += dz;
        b[5] += dz;
    }

    /**
     * Collision of a bounding box moving along one axis against a fixed
     * box: the shortened movement. Shared by the server and the bench.
     */
    public static double clipAgainst(double[] b, int axis, double move,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ) {
        boolean ox = b[0] < maxX && b[3] > minX;
        boolean oy = b[1] < maxY && b[4] > minY;
        boolean oz = b[2] < maxZ && b[5] > minZ;
        if (axis == 0 && oy && oz) {
            if (move > 0 && b[3] <= minX + 1e-7) {
                move = Math.min(move, minX - b[3]);
            } else if (move < 0 && b[0] >= maxX - 1e-7) {
                move = Math.max(move, maxX - b[0]);
            }
        } else if (axis == 1 && ox && oz) {
            if (move > 0 && b[4] <= minY + 1e-7) {
                move = Math.min(move, minY - b[4]);
            } else if (move < 0 && b[1] >= maxY - 1e-7) {
                move = Math.max(move, maxY - b[1]);
            }
        } else if (axis == 2 && ox && oy) {
            if (move > 0 && b[5] <= minZ + 1e-7) {
                move = Math.min(move, minZ - b[5]);
            } else if (move < 0 && b[2] >= maxZ - 1e-7) {
                move = Math.max(move, maxZ - b[2]);
            }
        }
        return move;
    }
}
