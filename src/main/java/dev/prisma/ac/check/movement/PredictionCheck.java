package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK 25 - Prediction.
 *
 * It does no math: it reads the engine's verdict ({@link
 * dev.prisma.ac.prediction.PredictionEngine}), which runs once per tick
 * before all checks. Here it only decides what to do with it.
 *
 * The ticks in which the player is using an item are left to the noslow check,
 * which flags the same thing under a more precise name: two checks accusing
 * the same movement would double the score without adding anything.
 */
public final class PredictionCheck extends AdvantageCheck {

    public PredictionCheck(PlayerData data) {
        super(data, "Movement", "prediction");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.008); // config.yml
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        // v4: the engine's limit already ignores the slowdown of the item in
        // use (that is judged by noslow), so there is no longer any need to skip the
        // ticks in which the player eats: before, they were a hole speed slipped through.
        if (prediction == null || !prediction.isPredictable()) {
            idle();
            return;
        }
        feedAdvantage(prediction.getOffset(),
                "reale=" + MathUtil.round(prediction.getActual(), 4)
                        + dev.prisma.ac.gui.Lang.t(" consentito=", " allowed=") + MathUtil.round(prediction.getAllowed(), 4));
    }
}
