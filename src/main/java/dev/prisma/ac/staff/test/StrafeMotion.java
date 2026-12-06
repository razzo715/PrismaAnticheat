package dev.prisma.ac.staff.test;

import dev.prisma.ac.platform.BlockWorld;

import java.util.Random;

/**
 * The movement of the strafe target ({@code /prisma target}): a player-sized box (0.6 x 1.95) that circles its
 * owner at 2.5-3.2 blocks, turns at random intervals, taps in and out and jumps like a player. Pure: no Bukkit, the
 * blocks come from a {@link BlockWorld}; one {@link #tick} is one server tick. {@link StrafeTargets} teleports the
 * real entity to {@link #x()}, {@link #y()}, {@link #z()} after each tick.
 *
 * <h3>Rules</h3>
 * <ul>
 *   <li>horizontal: polar motion around the owner's feet; the radial part (back to the wanted distance) comes
 *       first, the tangential part (the strafe) takes what is left of the speed;</li>
 *   <li>on the ground the strafe speed eases in with the ground friction (0.546), so a turn is not a jump in
 *       velocity; in the air it keeps its value;</li>
 *   <li>never inside a block: the next spot must be free (feet to head) and have ground at most a jump below the
 *       last standing level, or be a step (up to 0.6) with room above; otherwise the same way without the
 *       radial part is tried, then the other direction, and if all are blocked the target stands still;</li>
 *   <li>vertical: the vanilla arc (jump 0.42, then (vy - 0.08) * 0.98 per tick); walking off an edge falls, a
 *       ceiling stops the rise.</li>
 * </ul>
 */
public final class StrafeMotion {

    /** Strafe speeds in blocks per tick (slow, normal, fast). */
    public static final double SLOW = 0.15;
    public static final double NORMAL = 0.22;
    public static final double FAST = 0.28;
    /** The horizontal distance band from the owner. */
    public static final double MIN_DISTANCE = 2.5;
    public static final double MAX_DISTANCE = 3.2;
    /** Where the target appears: in front of the owner, inside the band. */
    public static final double SPAWN_DISTANCE = 2.8;
    /** Ticks between two direction changes. */
    public static final int MIN_TURN = 6;
    public static final int MAX_TURN = 30;
    public static final double JUMP = 0.42;
    public static final double GRAVITY = 0.08;
    public static final double DRAG = 0.98;
    /** The highest step climbed without a jump. */
    public static final double STEP = 0.6;
    /** The deepest drop accepted below the last standing level (about a jump's height). */
    public static final double MAX_DROP = 1.25;
    public static final double HALF_WIDTH = 0.3;
    public static final double HEIGHT = 1.95;
    /** Ground friction of a player (block slipperiness 0.6 times 0.91). */
    static final double FRICTION = 0.546;
    /** One jump every this many ground ticks, on average. */
    static final int JUMP_ODDS = 40;
    /** One w-tap or s-tap every this many ground ticks, on average. */
    static final int TAP_ODDS = 50;
    /** A tap lasts 3 to 6 ticks. */
    static final int TAP_MIN = 3;
    static final int TAP_MAX = 6;
    /** The wanted distance is drawn inside the band, this far from its edges. */
    static final double MARGIN = 0.1;
    private static final double EPSILON = 1e-6;

    private double x;
    private double y;
    private double z;
    private double vy;
    private boolean onGround = true;
    /** The level the target last stood on: the drop limit is measured from here. */
    private double groundY;
    /** +1: the polar angle grows; -1: it shrinks. */
    private int dir;
    /** The tangential speed (signed, blocks per tick). */
    private double along;
    private int turnIn;
    private double wanted;
    private int tapTicks;
    /** -1 w-tap (in toward the owner), +1 s-tap (back out). */
    private int tapSign;
    private double speed;

    public StrafeMotion(double x, double y, double z, double speed, Random random) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.groundY = y;
        this.speed = speed;
        this.dir = random.nextBoolean() ? 1 : -1;
        this.turnIn = interval(random);
        this.wanted = drawDistance(random);
    }

    /**
     * Where a new target stands: {@link #SPAWN_DISTANCE} in front of the owner (feet at px, py, pz, facing
     * {@code yaw}), or at the nearest free angle in steps of 30 degrees; null if no spot has room and ground.
     */
    public static StrafeMotion spawn(BlockWorld world, double px, double py, double pz, float yaw, double speed,
                                     Random random) {
        double face = Math.toRadians(yaw);
        for (int i = 0; i < 12; i++) {
            int k = (i + 1) / 2 * (i % 2 == 0 ? -1 : 1); // 0, 1, -1, 2, -2, ..., 6 (behind)
            double angle = face + Math.toRadians(30.0 * k);
            double nx = px - Math.sin(angle) * SPAWN_DISTANCE;
            double nz = pz + Math.cos(angle) * SPAWN_DISTANCE;
            double ground = maxTop(world, nx, nz, py - MAX_DROP, py + STEP + EPSILON);
            if (!Double.isNaN(ground) && free(world, nx, ground, nz)) {
                return new StrafeMotion(nx, ground, nz, speed, random);
            }
        }
        return null;
    }

    /** One server tick around the owner's feet at (cx, cz). */
    public void tick(BlockWorld world, double cx, double cz, Random random) {
        if (!loaded(world, x, z)) {
            return; // the blocks around are not known: hold still
        }
        if (--turnIn <= 0) {
            turn(random);
        }
        if (tapTicks == 0 && onGround && random.nextInt(TAP_ODDS) == 0) {
            tapTicks = TAP_MIN + random.nextInt(TAP_MAX - TAP_MIN + 1);
            tapSign = random.nextBoolean() ? -1 : 1;
        }
        boolean tapping = tapTicks > 0;
        if (tapping) {
            tapTicks--;
        }
        boolean jump = onGround && random.nextInt(JUMP_ODDS) == 0;

        if (onGround) {
            double target = dir * speed * (tapping ? 0.5 : 1.0);
            along = along * FRICTION + target * (1.0 - FRICTION);
        }
        double dx = x - cx;
        double dz = z - cz;
        double distance = Math.sqrt(dx * dx + dz * dz);
        double goal = tapping ? (tapSign < 0 ? MIN_DISTANCE + MARGIN / 2 : MAX_DISTANCE - MARGIN / 2) : wanted;
        boolean outside = distance < MIN_DISTANCE || distance > MAX_DISTANCE;
        double step = radial(distance, goal, outside || tapping ? speed : speed * 0.5);
        double room = Math.sqrt(Math.max(0.0, speed * speed - step * step));
        along = Math.max(-room, Math.min(room, along));

        horizontal(world, cx, cz, step, random);
        vertical(world, jump);
    }

    private void horizontal(BlockWorld world, double cx, double cz, double step, Random random) {
        // forward, forward without the radial part (it can push into a wall), then the same two the other way
        for (int i = 0; i < 4; i++) {
            boolean back = i >= 2;
            double[] next = orbit(cx, cz, x, z, back ? -along : along, i % 2 == 0 ? step : 0.0);
            double level = enter(world, next[0], next[1]);
            if (Double.isNaN(level)) {
                continue;
            }
            if (back) {
                along = -along;
                dir = -dir;
                turnIn = interval(random);
            }
            if (level > y) { // a step up
                y = level;
                vy = 0.0;
                onGround = true;
                groundY = level;
            }
            x = next[0];
            z = next[1];
            return;
        }
        along = 0.0; // blocked every way: stand still
    }

    /** The level at the spot (nx, nz): the current one if free with ground below, a step up, or NaN (refused). */
    private double enter(BlockWorld world, double nx, double nz) {
        if (free(world, nx, y, nz)) {
            double ground = maxTop(world, nx, nz, groundY - MAX_DROP, y + EPSILON);
            return Double.isNaN(ground) ? Double.NaN : y;
        }
        if (!onGround) {
            return Double.NaN;
        }
        double up = maxTop(world, nx, nz, y + EPSILON, y + STEP + EPSILON);
        if (Double.isNaN(up) || !free(world, nx, up, nz) || !free(world, x, up, z)) {
            return Double.NaN;
        }
        return up;
    }

    private void vertical(BlockWorld world, boolean jump) {
        if (onGround) {
            if (jump) {
                vy = JUMP;
                onGround = false;
            } else if (Double.isNaN(maxTop(world, x, z, y - EPSILON, y + EPSILON))) {
                vy = fall(0.0); // walked off an edge
                onGround = false;
            } else {
                return;
            }
        }
        if (vy > 0.0) {
            if (free(world, x, y + vy, z)) {
                y += vy;
            } else {
                vy = 0.0; // a ceiling
            }
            vy = fall(vy);
            return;
        }
        double land = maxTop(world, x, z, y + vy - EPSILON, y + EPSILON);
        if (Double.isNaN(land)) {
            y += vy;
            vy = fall(vy);
        } else {
            y = land;
            vy = 0.0;
            onGround = true;
            groundY = land;
        }
    }

    private void turn(Random random) {
        dir = -dir;
        turnIn = interval(random);
        wanted = drawDistance(random);
    }

    private static double drawDistance(Random random) {
        return MIN_DISTANCE + MARGIN + random.nextDouble() * (MAX_DISTANCE - MIN_DISTANCE - 2 * MARGIN);
    }

    /** Ticks until the next direction change: {@link #MIN_TURN} to {@link #MAX_TURN}. */
    public static int interval(Random random) {
        return MIN_TURN + random.nextInt(MAX_TURN - MIN_TURN + 1);
    }

    /** The vertical speed of the next tick (vanilla gravity, then drag). */
    public static double fall(double vy) {
        return (vy - GRAVITY) * DRAG;
    }

    /** The radial step from {@code distance} toward {@code wanted}, at most {@code limit} either way. */
    public static double radial(double distance, double wanted, double limit) {
        return Math.max(-limit, Math.min(limit, wanted - distance));
    }

    /**
     * The spot after one tick around the center: the distance changes by {@code radial} and the target travels
     * {@code along} sideways. The angle step uses the geometric mean of the two radii, so the chord never exceeds
     * hypot(radial, along).
     */
    public static double[] orbit(double cx, double cz, double x, double z, double along, double radial) {
        double dx = x - cx;
        double dz = z - cz;
        double r = Math.sqrt(dx * dx + dz * dz);
        double angle = r < EPSILON ? 0.0 : Math.atan2(dz, dx);
        double next = Math.max(0.0, r + radial);
        angle += along / Math.max(Math.sqrt(r * next), 0.5);
        return new double[]{cx + next * Math.cos(angle), cz + next * Math.sin(angle)};
    }

    /** {yaw, pitch} in degrees (Minecraft convention) to look from one point at another. */
    public static float[] look(double fx, double fy, double fz, double tx, double ty, double tz) {
        double dx = tx - fx;
        double dy = ty - fy;
        double dz = tz - fz;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(-Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        return new float[]{yaw, pitch};
    }

    /** The box at (x, y, z) touches no collision shape (a chunk not loaded counts as solid). */
    public static boolean free(BlockWorld world, double x, double y, double z) {
        return !world.collides(new double[]{x - HALF_WIDTH, y, z - HALF_WIDTH,
                x + HALF_WIDTH, y + HEIGHT, z + HALF_WIDTH});
    }

    /**
     * The highest collision top under the footprint at (x, z) within (lo, hi], or NaN: none, or a chunk under the
     * footprint is not loaded.
     */
    public static double maxTop(BlockWorld world, double x, double z, double lo, double hi) {
        double minX = x - HALF_WIDTH;
        double maxX = x + HALF_WIDTH;
        double minZ = z - HALF_WIDTH;
        double maxZ = z + HALF_WIDTH;
        double best = Double.NaN;
        for (int bx = (int) Math.floor(minX); bx <= (int) Math.floor(maxX); bx++) {
            for (int bz = (int) Math.floor(minZ); bz <= (int) Math.floor(maxZ); bz++) {
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    return Double.NaN;
                }
                for (int by = (int) Math.floor(lo) - 1; by <= (int) Math.floor(hi); by++) {
                    for (double[] p : world.collisionBoxes(bx, by, bz)) {
                        if (p[0] < maxX && p[3] > minX && p[2] < maxZ && p[5] > minZ && p[4] > lo && p[4] <= hi
                                && (Double.isNaN(best) || p[4] > best)) {
                            best = p[4];
                        }
                    }
                }
            }
        }
        return best;
    }

    private static boolean loaded(BlockWorld world, double x, double z) {
        for (int bx = (int) Math.floor(x - HALF_WIDTH); bx <= (int) Math.floor(x + HALF_WIDTH); bx++) {
            for (int bz = (int) Math.floor(z - HALF_WIDTH); bz <= (int) Math.floor(z + HALF_WIDTH); bz++) {
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    return false;
                }
            }
        }
        return true;
    }

    public double x() {
        return x;
    }

    public double y() {
        return y;
    }

    public double z() {
        return z;
    }

    public boolean onGround() {
        return onGround;
    }

    /** +1 or -1: the current strafe direction. */
    public int dir() {
        return dir;
    }

    public double speed() {
        return speed;
    }

    public void setSpeed(double speed) {
        this.speed = speed;
    }
}
