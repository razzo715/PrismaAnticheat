package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * CHECK 4 - Constant-factor smoothing.
 *
 * This is the only phase 1 check that does NOT depend on quantization,
 * so it also works on players marked UNQUANTIZED and on cheats enabled
 * from login, which check 1 lets slip through.
 *
 * <h3>The math</h3>
 * Almost all killauras with smoothing bring the view closer to the target like this:
 * <pre>
 *   new = current + (target - current) * s
 * </pre>
 * with s constant. The remaining distance shrinks by a factor (1 - s) every
 * tick, so the deltas form a geometric progression:
 * <pre>
 *   delta(n) / delta(n-1) = 1 - s     ->  ALWAYS THE SAME NUMBER
 * </pre>
 * A human hand never produces a constant ratio: the velocity profile
 * of an arm accelerates and decelerates irregularly.
 *
 * So we isolate the sequences of decreasing deltas and measure how much the
 * ratio between consecutive deltas varies. Constant ratio = interpolation.
 *
 * <h3>What it does NOT catch</h3>
 * Cheats that randomize s every tick. On those the ratio varies
 * again and this test sees them as human. It is a real limit, not bypassable
 * with a stricter threshold: it would take a model of human movement.
 */
public final class AimSmoothingCheck extends Check {

    private static final int MIN_RUN = 5;
    private static final int MAX_RUN = 24;

    private final List<Double> run = new ArrayList<>();
    private double lastMagnitude = Double.MAX_VALUE;

    public AimSmoothingCheck(PlayerData data) {
        super(data, "Aim", "smoothing");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (isOutOfScope(3000.0)) {
            run.clear();
            lastMagnitude = Double.MAX_VALUE;
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            run.clear();
            lastMagnitude = Double.MAX_VALUE;
            return;
        }

        double deltaYaw = update.getDeltaYaw();
        double deltaPitch = update.getDeltaPitch();
        // Smoothing acts on both axes together, so we look at the magnitude.
        double magnitude = Math.sqrt(deltaYaw * deltaYaw + deltaPitch * deltaPitch);

        if (magnitude < 0.01 || magnitude > 40.0) {
            evaluate();
            return;
        }

        if (magnitude < lastMagnitude) {
            // The sequence is still decreasing: continue.
            run.add(magnitude);
            if (run.size() > MAX_RUN) {
                evaluate();
                run.add(magnitude);
            }
        } else {
            // Rising again: the sequence has ended, let's evaluate it.
            evaluate();
            run.add(magnitude);
        }
        lastMagnitude = magnitude;
    }

    /** Closes the current sequence and measures how constant the ratio is. */
    private void evaluate() {
        if (run.size() < MIN_RUN) {
            run.clear();
            return;
        }

        List<Double> ratios = new ArrayList<>(run.size() - 1);
        for (int i = 1; i < run.size(); i++) {
            double previous = run.get(i - 1);
            if (previous <= 0.0) {
                continue;
            }
            ratios.add(run.get(i) / previous);
        }
        run.clear();

        if (ratios.size() < 3) {
            return;
        }

        double mean = MathUtil.average(ratios);
        if (mean <= 0.0) {
            return;
        }
        double coefficient = MathUtil.standardDeviation(ratios) / mean;

        if (coefficient < setting("maxRatioCv", 0.05)) {
            increaseBuffer(1.0, setting("maxBuffer", 3.0),
                    "ratioCv=" + MathUtil.round(coefficient, 5)
                            + " s=" + MathUtil.round(1.0 - mean, 3)
                            + " len=" + (ratios.size() + 1));
        } else {
            decreaseBuffer(0.5);
        }
    }
}
