package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 3 - Snap.
 *
 * Killaura without smoothing does something very recognizable: a huge jump
 * in rotation in a single tick, and right after almost total stillness because
 * the target is already centered.
 *
 * A human cannot stop the mouse like that: after a wide movement there is
 * always a correction, a bounce, a residue. It is the inertia of the hand.
 *
 * Here we look for the sequence: huge delta -> practically zero delta,
 * while the player is fighting.
 */
public final class AimSnapCheck extends Check {

    private float previousDeltaYaw;
    private float previousDeltaPitch;
    // 0.12.1: the previous jump was a scaffold reset (see ScaffoldReset)
    private boolean previousReset;

    public AimSnapCheck(PlayerData data) {
        super(data, "Aim", "snap");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        boolean reset = setting("scaffoldGate", 1.0) >= 0.5
                && ScaffoldReset.matches(update, data.getSensitivity().getQuantum(),
                setting("scaffoldMinTurn", 3.0), setting("scaffoldMinPitch", 44.0));
        if (!isEnabled()) {
            previousDeltaYaw = Math.abs(update.getDeltaYaw());
            previousDeltaPitch = Math.abs(update.getDeltaPitch());
            previousReset = reset;
            return;
        }

        float deltaYaw = Math.abs(update.getDeltaYaw());
        float deltaPitch = Math.abs(update.getDeltaPitch());

        if (isOutOfScope(1000.0)
                || data.viewTurnedByServer()
                || data.isInVehicle()) {
            previousDeltaYaw = deltaYaw;
            previousDeltaPitch = deltaPitch;
            previousReset = reset;
            return;
        }

        double snapThreshold = setting("snapThreshold", 30.0);
        double freezeThreshold = setting("freezeThreshold", 0.35);

        // 0.12.1: a scaffold reset is not an aim snap: no evidence
        boolean bigJump = previousDeltaYaw > snapThreshold && !previousReset;
        boolean frozen = deltaYaw < freezeThreshold && deltaPitch < freezeThreshold;

        if (bigJump && frozen) {
            increaseBuffer(1.0, setting("maxBuffer", 3.0),
                    "jump=" + MathUtil.round(previousDeltaYaw, 2)
                            + " then=" + MathUtil.round(deltaYaw, 3));
        } else if (previousDeltaYaw > snapThreshold && !previousReset) {
            // Wide jump but with a correction afterwards: human behavior, reward it.
            // (A scaffold reset neither adds nor removes evidence: it would be a lever to lower the buffer.)
            decreaseBuffer(0.5);
        }

        previousDeltaYaw = deltaYaw;
        previousDeltaPitch = deltaPitch;
        previousReset = reset;
    }

    @Override
    public void onAttack() {
        // Attacking exactly in the snap tick makes the signal stronger.
        if (!isEnabled()) {
            return;
        }
        if (previousDeltaYaw > setting("snapThreshold", 30.0) && !previousReset) {
            increaseBuffer(0.5, setting("maxBuffer", 3.0), "attack-on-snap");
        }
    }
}
