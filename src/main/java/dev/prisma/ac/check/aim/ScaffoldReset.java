package dev.prisma.ac.check.aim;

import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * The scaffold rotation reset (Telly, God Bridge) is NOT aiming.
 *
 * <h3>Why it is needed (0.12.1, from the real session with LiquidBounce)</h3>
 * In the killaura recording (creative, mobs) the three {@code factor} flags
 * and the {@code snap} flag that fired between 16:28:48 and 16:29:08 did not
 * come from the killaura's aim: they came from the resets of the scaffold running
 * alongside it (yaw brought to an exact multiple of 45 degrees with the pitch below
 * the horizon, then back). In creative {@code godbridge} stays silent, so no
 * check attributed those jumps to bridging, and the two aim checks took them
 * for a killaura snap: false flags, and every flag cancels hits for
 * 2.5 seconds.
 *
 * <h3>Rule (geometric, does not depend on the game mode)</h3>
 * A rotation packet is a scaffold reset if:
 * <ul>
 *   <li>the yaw moved by at least {@code minTurn} degrees;</li>
 *   <li>it lands on a multiple of 45 within half a mouse quantum (the client
 *       brings the value onto the quantum grid from the previous rotation);</li>
 *   <li>the pitch is at least {@code minPitch} (looking down at the block to
 *       place).</li>
 * </ul>
 * It also applies to the RETURN: the packet that starts from a multiple of 45 with
 * the pitch low and goes back to aiming. Without this the return (which sits between
 * two small packets) was still a "spike" for factor: the scaffold-only recording
 * (162254) stayed at 3 flags, and at 0 with the symmetric return
 * (independent review, 0.12.1).
 * A hand lands on an exact multiple of 45 with a probability of about 1/300
 * per packet, and usually with the pitch near the horizon: the cost for
 * a human is one fewer evidence packet, never one more flag.
 *
 * <h3>Declared limitation</h3>
 * The gate does not check whether the player is really building: a cheat that deliberately
 * brings the aim packet onto a multiple of 45 with the pitch low (target
 * less than 1.7 blocks away, yaw within 0.1 degrees) hides that packet from
 * factor and snap. It costs one evidence packet, not the whole signal: the other
 * aim checks do not use it.
 */
public final class ScaffoldReset {

    private ScaffoldReset() {
    }

    /**
     * @param quantum mouse step in degrees, 0 if unknown (a wide tolerance is used)
     */
    public static boolean matches(RotationUpdate update, double quantum, double minTurn, double minPitch) {
        float from = update.getFrom().getX();
        float to = update.getTo().getX();
        double turn = Math.abs(MathUtil.wrapDegrees(to - from));
        if (turn < minTurn) {
            return false;
        }
        double tolerance = quantum > 0.0 ? quantum * 0.5 + 0.02 : 0.1;
        // outbound: lands on the grid; return: starts from the grid (same tolerance and same low pitch)
        return update.getTo().getY() >= minPitch && onGrid(to, tolerance)
                || update.getFrom().getY() >= minPitch && onGrid(from, tolerance);
    }

    private static boolean onGrid(float yaw, double tolerance) {
        double m = Math.abs(yaw) % 45.0;
        return Math.min(m, 45.0 - m) <= tolerance;
    }
}
