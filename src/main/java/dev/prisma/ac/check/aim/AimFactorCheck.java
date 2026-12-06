package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 7 - Triplet analysis.
 *
 * Ported from MX (AimFactorCheck). It is the complement of the "snap" check: instead of
 * looking at two ticks it looks at a window of three, and searches for two shapes that a hand
 * does not produce.
 *
 * <pre>
 *   SHAPE A:   small -> HUGE -> small
 *              the cheat snaps onto the target and immediately goes back to where it was.
 *              A hand turning 40 degrees gets there and moves on,
 *              it does not do it in a single tick surrounded by stillness.
 *
 *   SHAPE B:   HUGE -> still -> HUGE
 *              snap onto the target, hit, snap back.
 *              It is the classic signature of the killaura that hides the rotation.
 * </pre>
 *
 * The weight grows with the amplitude of the central snap: turning 170 degrees in
 * one tick between two still ticks is much more unlikely than turning 40.
 */
public final class AimFactorCheck extends Check {

    private double first;
    private double second;
    private int filled;
    // 0.12.1: which of the three packets was a scaffold reset (see ScaffoldReset)
    private boolean firstReset;
    private boolean secondReset;

    public AimFactorCheck(PlayerData data) {
        super(data, "Aim", "factor");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (isOutOfScope(2000.0)
                || data.viewTurnedByServer()
                || data.isInVehicle()) {
            filled = 0;
            return;
        }

        double current = Math.abs(update.getDeltaYaw());
        boolean currentReset = setting("scaffoldGate", 1.0) >= 0.5
                && ScaffoldReset.matches(update, data.getSensitivity().getQuantum(),
                setting("scaffoldMinTurn", 3.0), setting("scaffoldMinPitch", 44.0));

        if (filled < 2) {
            shift(current, currentReset);
            filled++;
            return;
        }

        double small = setting("smallThreshold", 1.2);
        double huge = setting("hugeThreshold", 35.0);
        double veryHuge = setting("veryHugeThreshold", 55.0);

        // 0.12.1: a jump that is a scaffold reset (Telly, God Bridge) is not an aim snap
        // SHAPE A: small -> HUGE -> small
        boolean spike = second > huge && first < small && current < small && !secondReset;
        // SHAPE B: HUGE -> still -> HUGE
        boolean returnSwing = first > veryHuge && second < 2.0 && current > veryHuge
                && !firstReset && !currentReset;

        if (spike || returnSwing) {
            double centre = spike ? second : Math.max(first, current);
            double weight = centre > 160.0 ? 3.0 : centre < 60.0 ? 1.0 : 2.0;
            increaseBuffer(weight, setting("maxBuffer", 4.0),
                    (spike ? "spike" : "return") + " ["
                            + MathUtil.round(first, 2) + ", "
                            + MathUtil.round(second, 2) + ", "
                            + MathUtil.round(current, 2) + "]");
        } else {
            // 0.12.1: the buffer never went down, and rare honest snaps added up for the whole match
            decreaseBuffer(setting("reward", 0.0002));
        }

        shift(current, currentReset);
    }

    private void shift(double value, boolean reset) {
        this.first = this.second;
        this.second = value;
        this.firstReset = this.secondReset;
        this.secondReset = reset;
    }
}
