package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK 18 - Fast Climb.
 *
 * On ladders and vines the client, if it presses against the ladder or holds jump,
 * sets the vertical velocity to 0.2 and then applies gravity:
 * <pre>
 *   (0.2 - 0.08) * 0.98 = 0.1176 blocks per tick
 * </pre>
 * It is not an average: it is the value the client writes, always the same.
 *
 * <h3>v4: jumping on the ladder</h3>
 * The previous version compared every tick against 0.1176, but vanilla does NOT
 * cut the upward velocity you already have: jumping against a ladder the
 * first tick rises by 0.42, and someone arriving at a ladder while running
 * kept their momentum. These were false positives on every jump onto a ladder.
 * Now the limit comes from the engine: the maximum of 0.1176, the remaining
 * vertical momentum, the jump if it started from the ground, and the server's pushes.
 */
public final class FastClimbCheck extends AdvantageCheck {

    public FastClimbCheck(PlayerData data) {
        super(data, "Movement", "fastclimb");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.005); // config.yml
    }

    @Override
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.3); // config.yml
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        if (prediction == null || Double.isNaN(prediction.getClimbMaxUp())
                || !data.getContext().onClimbableNowOrRecently()
                || data.isInVehicle() || data.canFlyLegitimately() || data.isGliding()
                || data.recentlyTeleported() || data.recentlyDamaged()
                || data.getContext().creative
                // v8: a ladder in water (or with Levitation, or in a bubble
                // column) rises by the water rules, not the ladder ones.
                || data.isInLiquid() || data.getContext().inWaterNowOrRecently()
                || MovementContext.recent(data.getContext().lastBubbleAt, 500L)
                || MovementContext.recent(data.getContext().lastLevitationAt,
                        Math.max(500L, data.getTransactionPing() + 300L))) {
            idle();
            return;
        }

        double deltaY = update.getDeltaY();
        if (deltaY <= 0.0) {
            idle();
            return;
        }
        double max = prediction.getClimbMaxUp() * prediction.getTicks();
        feedAdvantage(deltaY - max,
                "dY=" + MathUtil.round(deltaY, 4) + " max=" + MathUtil.round(max, 4));
    }
}
