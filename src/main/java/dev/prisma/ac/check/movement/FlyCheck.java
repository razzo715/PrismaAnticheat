package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK 13 - Fly.
 *
 * The physics lives in one place only, the {@link
 * dev.prisma.ac.prediction.PredictionEngine}: this check reads {@link
 * Prediction#getVerticalOffset()}, i.e. how much the player rose beyond
 * what gravity, jump, step and server pushes allow, and sums
 * the excess in blocks.
 * <ul>
 *   <li><b>hover</b> - dY = 0 when physics requires -0.078: excess 0.078
 *       per tick, threshold reached in about 8 ticks;</li>
 *   <li><b>constant climb</b> - dY that doesn't decay: excess ~0.09 per tick;</li>
 *   <li><b>glide</b> - falls less than it should: small but continuous excess.</li>
 * </ul>
 *
 * <h3>v4: where the false positives came from</h3>
 * Not from this file but from the engine and the sampling: the network jitter that
 * tightened the limit while falling, the ground trust that didn't
 * recharge during bunny hopping, the world sample taken at the
 * wrong point (see PredictionEngine and WorldSampler). On top of that, here the
 * buffer is drained on clean ticks, which never happened before.
 */
public final class FlyCheck extends AdvantageCheck {

    public FlyCheck(PlayerData data) {
        super(data, "Movement", "fly");
    }

    @Override
    protected double decay() {
        return setting("decay", 0.02); // config.yml
    }

    @Override
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.6); // config.yml
    }

    @Override
    protected double maxBuffer() {
        return setting("maxBuffer", 6.0); // config.yml
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }

        Prediction prediction = data.getPrediction();
        // 1.5 s after any damage fly stays silent: transactions give the exact
        // window of the knockback, but for fly an error there is an unfair
        // accusation and the pause costs very little.
        if (data.recentlyDamaged()) {
            idle();
            return;
        }
        if (prediction == null || !prediction.isPredictable()) {
            idle();
            return;
        }

        feedAdvantage(prediction.getVerticalOffset(),
                "dY=" + MathUtil.round(update.getDeltaY(), 4)
                        + " max=" + MathUtil.round(prediction.getMaxUp(), 4));
    }
}
