package dev.prisma.ac.physics;

/**
 * 0.12.1: how many ticks before the player leaves the block, if they do NOT press shift (or do not jump).
 * The exact engine redoes the following ticks with the same keys, shift and jump released.
 * <p>
 * {@link #ticksToFall} counts the ticks before the first one that ends in the air. In vanilla the vertical collision
 * is resolved before the horizontal movement, so the tick in which the box walks past the edge still ends on the
 * ground; the player is in the air one tick later. Hence:
 * <ul>
 *   <li>shift: the last tick in which it still stops the player at the edge is the one in which the box crosses it:
 *       {@link #shiftK} = ticksToFall - 1, 0 = the last moment (Eagle);</li>
 *   <li>jump: the last tick that starts on the ground: {@link #jumpK} = ticksToFall, 0 = the last moment (automatic
 *       parkour).</li>
 * </ul>
 */
public final class EdgeTiming {

    /** No edge within the simulated ticks. */
    public static final int NONE = Integer.MAX_VALUE;
    /** The engine cannot redo one of the ticks (special block, outside the snapshot), or already in the air. */
    public static final int UNKNOWN = -1;

    private EdgeTiming() {
    }

    /**
     * @param start the state at the start of the tick (on the ground)
     * @param keys  the keys of the tick: shift and jump are released for the simulation
     * @param v     the client version's rules; the sneaking slowdown and box are not applied
     * @param max   the most ticks to simulate
     * @return the number of ticks before the first one that ends in the air (0..max), {@link #NONE} if none does,
     *         or {@link #UNKNOWN}
     */
    public static int ticksToFall(PlayerPhysics.State start, PlayerPhysics.Input keys, PlayerPhysics.Env env,
                                  PlayerPhysics.Variant v, CollisionSnapshot w, int max) {
        if (start == null || !start.onGround || w == null) {
            return UNKNOWN;
        }
        PlayerPhysics.State s = start.copy();
        PlayerPhysics.Input in = keys.copy();
        in.shift = false;
        in.jump = false;
        PlayerPhysics.Variant free = new PlayerPhysics.Variant(v.inputMode, v.horizontalZero, false, false);
        for (int t = 0; t <= max; t++) {
            PlayerPhysics.Result r;
            try {
                r = PlayerPhysics.tick(s, in, env, free, w);
            } catch (RuntimeException outside) {
                return UNKNOWN;
            }
            if (r.outOfModel != null) {
                return UNKNOWN;
            }
            if (!r.after.onGround) {
                return t;
            }
            s = r.after;
        }
        return NONE;
    }

    /** k of a shift press from {@link #ticksToFall}: 0 = the last tick that still stops the player at the edge. */
    public static int shiftK(int ticksToFall) {
        if (ticksToFall == NONE || ticksToFall == UNKNOWN) {
            return ticksToFall;
        }
        return ticksToFall >= 1 ? ticksToFall - 1 : UNKNOWN; // 0: already past the edge, shift no longer stops it
    }

    /** k of a jump from {@link #ticksToFall}: 0 = the last tick that starts on the ground. */
    public static int jumpK(int ticksToFall) {
        return ticksToFall;
    }
}
