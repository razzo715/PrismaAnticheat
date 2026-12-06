package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 6 - Rounded rotations.
 *
 * Idea taken from MX (AimBasicCheck, the part called "randomizer flaw").
 * Many cheats round the rotation to two decimal places before sending it,
 * often to make the numbers look "clean". A real client never does:
 * its pitch is a sum of multiples of the quantum and lands wherever it lands.
 *
 * <h3>Why MX's implementation breaks</h3>
 * MX does {@code pitch % 0.01f == 0} and nothing else. At 100% sensitivity (the most
 * common) the quantum is 0.15 and all its multiples already have two decimals:
 * 67.94% of legitimate rotations looked rounded.
 *
 * <h3>0.12: rewritten from scratch</h3>
 * Up to 0.11 the check turned off for "degenerate" quanta and looked at the
 * ABSOLUTE pitch on every wide rotation, even outside combat. On the
 * bench ({@code RoundingSim}) it flagged 12.5% of those who fight starting from
 * a round pitch (after a teleport the server sets it to 0.0 and whoever turns
 * only horizontally leaves it there), 50.5% of those who pillar (the client
 * clamps the pitch to exactly 90.0) and 40.5% of those who play at 0% or 200% (25
 * steps make a round number). And it caught barely 1.5% of the cheats that
 * round: as soon as the cheat starts, its movements (multiples of 0.01)
 * make the resolver re-lock onto a quantum of 0.01, which turned out
 * "degenerate", and the check turned itself off.
 *
 * Now it counts a rotation only if, in combat:
 * <ul>
 *   <li>the pitch CHANGES and is far from the edge (+-90);</li>
 *   <li>the starting and the ending pitch both have two decimals;</li>
 *   <li>the movement is NOT a whole number of steps of the player's real
 *       quantum. A real client always moves in whole steps, even
 *       when its pitch is round (at 100% it always is): so it is never
 *       counted. The rounding cheat leaves the grid on almost every
 *       tick.</li>
 * </ul>
 * The "real" quantum is the last one locked by the resolver that is not round: a
 * quantum of 0.01, 0.1, 0.3... is produced by no mouse (the only truly round one is
 * the 0.15 of 100%), it is the cheat itself or a passing multiple. So some
 * normal aiming is needed before the cheat (on a server you join and look
 * around); whoever rounds from the very first movement is caught by the "quantization" check.
 */
public final class AimRoundingCheck extends Check {

    /** Beyond this the pitch is at the edge: the client clamps it to exactly 90.0. */
    private static final float CLAMP = 89.99f;

    /** The player's last credible quantum; -1 until it is known. */
    private double established = -1.0;

    public AimRoundingCheck(PlayerData data) {
        super(data, "Aim", "rounding");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        SensitivityResolver resolver = data.getSensitivity();
        if (resolver.isLocked() && !roundQuantum(resolver.getQuantum())) {
            established = resolver.getQuantum();
        }
        // Only in combat (like MX's heuristic, 3.5 s after a hit):
        // outside of it, building and looking around say nothing.
        if (!data.isInCombat((long) setting("combatWindow", 3000.0)) || established <= 0.0) {
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        float from = update.getFrom().getY();
        float to = update.getTo().getY();
        // The pitch did not change: it was not chosen in this tick, and if it is
        // round it is because of the server (teleport) or the edge.
        if (from == to || Math.abs(from) >= CLAMP || Math.abs(to) >= CLAMP) {
            return;
        }
        // Only on wide movements: on micro-movements the test does not discriminate.
        if (Math.abs(update.getDeltaPitch()) < 1.5f && Math.abs(update.getDeltaYaw()) < 3.0f) {
            return;
        }

        double delta = (double) to - (double) from;
        boolean rounded = hasTwoDecimals(to) && hasTwoDecimals(from);
        if (rounded && !SensitivityResolver.fitsQuantum(delta, Math.max(Math.abs(from), Math.abs(to)), established)) {
            increaseBuffer(1.0, setting("maxBuffer", 6.0), "pitch " + from + " -> " + to
                    + dev.prisma.ac.gui.Lang.t(", fuori dal quanto ", ", outside the quantum ") + MathUtil.round(established, 5));
        } else {
            decreaseBuffer(1.0);
        }
    }

    /**
     * true if the quantum has two round decimals (0.01, 0.1, 0.3...) and is not
     * the 0.15 of 100%: no mouse produces it, the resolver "learned" it
     * from the movements of a rounding cheat (or from a passing
     * multiple of the real quantum).
     */
    static boolean roundQuantum(double quantum) {
        double scaled = quantum * 100.0;
        long n = Math.round(scaled);
        return n != 15L && Math.abs(scaled - n) < 1.0e-4;
    }

    /**
     * true if the value has at most two decimal digits.
     * The tolerance follows 32-bit float precision: at 60 degrees one ulp
     * is already 7.6e-6, so an exact comparison would make no sense.
     */
    static boolean hasTwoDecimals(float value) {
        double scaled = value * 100.0;
        double tolerance = Math.max(MathUtil.tolerance(value) * 100.0, 1e-6);
        return Math.abs(scaled - Math.round(scaled)) < tolerance;
    }
}
