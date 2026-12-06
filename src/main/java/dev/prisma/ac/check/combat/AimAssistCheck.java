package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Aim assist: the view pulled toward the target in the same tick (0.12.1).
 *
 * <h3>What it catches</h3>
 * An aimbot that only helps the hand (LiquidBounce's Aimbot, aim assist modules): the player still moves the
 * mouse and clicks, and on top of that every tick the view is pulled by a share of the error toward the target.
 * The {@code reaction} check does not see it: most of the movement is still the hand, so the response within one
 * tick is a minority of the total ({@code minShare}). But a hand cannot answer a change of the target in the
 * SAME tick it happens, not even a very fast one (which answers one tick later); a pull computed from the target's
 * position of the tick does.
 *
 * <h3>How</h3>
 * The {@code reaction} check keeps a second copy of its regression (rotation against the target's movement at
 * delays -6..8, target drawn as the client draws it) with a longer memory ({@code memory}, 0.95 = about 100 s of
 * combat) and hands over, at every block, the delay-0 coefficient and its standard error. A single block of the
 * reaction check is too short for an assist: its pull is a fraction of the movement and the evidence needs time.
 * Suspicious when the coefficient is above {@code margin} (the most a hand reaches, also predicting the target)
 * by at least {@code minZ} standard errors.
 *
 * <h3>Limits</h3>
 * It needs a target that changes direction (players strafing); a mob walking straight gives nothing to measure.
 * Light assists (pull close to the margin) need long fights or stay below. Alerts are off by default: the flags
 * only go to the flag log.
 */
public final class AimAssistCheck extends Check {

    /**
     * Bench only: {blocks seen in this fight, delay-0 gain of the block, delay-0 gain over the long memory, its
     * standard error} of every block. In production null.
     */
    public static volatile java.util.function.Consumer<double[]> testBlocks;

    private int blocks;

    public AimAssistCheck(PlayerData data) {
        super(data, "Combat", "assist");
    }

    /** Memory of the long regression kept by the reaction check, per block. */
    double memory() {
        return Math.max(0.5, Math.min(0.99, setting("memory", 0.95)));
    }

    /**
     * From the reaction check (player's network thread), at every evaluated block: the delay-0 coefficient of the
     * block, and the one over the long memory with its standard error.
     */
    void onBlock(double blockGain, double gain, double error) {
        if (!isEnabled() || Double.isNaN(gain) || Double.isInfinite(gain) || !(error > 0.0)) {
            return;
        }
        blocks++;
        java.util.function.Consumer<double[]> sink = testBlocks;
        if (sink != null) {
            sink.accept(new double[]{blocks, blockGain, gain, error});
        }
        if (blocks < (int) setting("minBlocks", 6.0)) {
            return; // the long memory is still short: the standard error is not reliable yet
        }
        double z = (gain - setting("margin", 0.12)) / error;
        data.debug("&7assist: same-tick response " + MathUtil.round(gain, 2) + " +- " + MathUtil.round(error, 2)
                + " (block " + MathUtil.round(blockGain, 2) + "), z over the margin " + MathUtil.round(z, 1));
        if (z >= setting("minZ", 2.5)) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t(
                    "la mira segue il bersaglio nello stesso tick: ", "the aim follows the target in the same tick: ")
                    + MathUtil.round(gain, 2) + " +- " + MathUtil.round(error, 2) + " (z " + MathUtil.round(z, 1) + ")");
        } else {
            decreaseBuffer(setting("decay", 0.5));
        }
    }

    /** The reaction check started a new fight from scratch. */
    void reset() {
        blocks = 0;
    }
}
