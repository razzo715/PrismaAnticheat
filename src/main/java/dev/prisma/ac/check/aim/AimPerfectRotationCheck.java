package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 8 - "Perfect" rotations.
 *
 * Idea taken from AntiCheatAddition (PacketAnalysisPerfectRotation): some cheats
 * rotate in round steps, exact multiples of 0.1 or 0.25 degrees. A real mouse
 * has no reason to always land on round numbers.
 *
 * <h3>The two flaws of the original, measured</h3>
 * <b>1. It does not catch the cheat it is supposed to catch.</b> It uses a fixed
 * tolerance of 1e-10 on the ratio. But yaw and pitch are 32-bit floats, so the
 * reconstructed delta always carries a rounding error proportional to the
 * magnitude of the angle. Simulating a cheat that uses exact 0.1 steps:
 * <pre>
 *   tolerance 1e-10 (original)          ->  19.70% of cases detected
 *   tolerance scaled to float32         -> 100.00%
 * </pre>
 *
 * <b>2. It fires on the most widely used sensitivity in the world.</b> At 100% the
 * quantum is 0.15, and exactly half of its multiples are also multiples of 0.1:
 * <pre>
 *   legit at sens 100%  -> 49.94% of rotations look "perfect"
 *   legit at sens  50%  ->  0.00%
 * </pre>
 * The original defends itself with an up/down counter, but it is still keeping
 * on a test that at sens 100% is pure noise.
 *
 * <h3>The fix</h3>
 * Two changes. Tolerance scaled to the float's precision, and above all the
 * check runs ONLY on players whose quantum we do not know. If we do know the
 * quantum, check 1 is already strictly stronger and this one would only
 * add noise. If we do not know it (non-quantized input, the phase 1
 * gap) this is exactly the place where it is needed:
 * <pre>
 *   cheat with 0.1 steps          -> 100.00%
 *   legit non-quantized           ->   0.06%
 * </pre>
 */
public final class AimPerfectRotationCheck extends Check {

    /** The round steps that cheats use most often. */
    private static final double[] PATTERNS = {0.1, 0.25};

    public AimPerfectRotationCheck(PlayerData data) {
        super(data, "Aim", "perfect");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }

        SensitivityResolver resolver = data.getSensitivity();
        // If we know the quantum, check 1 already does a better job.
        // Here we work only where it is blind: NON-QUANTIZED players.
        //
        // v4: before, "not yet locked" was enough, which also covers the first
        // minutes of every session, while the solver is still learning.
        // At sensitivity 100% the quantum is 0.15 and HALF of its multiples are
        // also multiples of 0.1: every player at 100% was flagged
        // as soon as they joined. The README already said so: the check must run only
        // on non-quantized players.
        if (!resolver.isUnquantized()) {
            return;
        }
        if (isOutOfScope(3000.0)) {
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        double deltaYaw = Math.abs(update.getDeltaYaw());
        double deltaPitch = Math.abs(update.getDeltaPitch());

        if (deltaYaw < 0.1 && deltaPitch < 0.1) {
            return;
        }

        // The tolerance depends on the magnitude of the angle, not of the delta:
        // that is where the 32-bit float loses precision.
        double yawAngle = Math.max(Math.abs(update.getFrom().getX()), Math.abs(update.getTo().getX()));
        double pitchAngle = Math.max(Math.abs(update.getFrom().getY()), Math.abs(update.getTo().getY()));

        boolean suspicious = false;
        double matched = 0.0;

        for (double pattern : PATTERNS) {
            if (isMultiple(deltaYaw, pattern, yawAngle) || isMultiple(deltaPitch, pattern, pitchAngle)) {
                suspicious = true;
                matched = pattern;
                break;
            }
        }

        if (suspicious) {
            increaseBuffer(1.0, setting("maxBuffer", 12.0),
                    "step=" + matched
                            + " dYaw=" + MathUtil.round(deltaYaw, 4)
                            + " dPitch=" + MathUtil.round(deltaPitch, 4));
        } else {
            decreaseBuffer(1.0);
        }
    }

    /** true if delta is an integer multiple of the step, within float precision. */
    private boolean isMultiple(double delta, double pattern, double angleMagnitude) {
        if (delta <= 0.0) {
            return false;
        }
        long nearest = Math.round(delta / pattern);
        if (nearest <= 0L) {
            return false;
        }
        return Math.abs(delta - nearest * pattern) <= MathUtil.tolerance(angleMagnitude);
    }
}
