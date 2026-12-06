package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - LowHop (low jumps and forced falls).
 *
 * The sprinted bunny hop gives +0.2 of boost on every jump. Whoever jumps LOWER,
 * or brings themselves back to the ground faster than gravity, lands sooner and
 * collects that bonus more often: it is the core of "hopping" speeds
 * (lowhop, y-port, fastfall). Horizontally every tick can look clean;
 * it is the vertical that gives them away, because it goes BELOW physics instead of above.
 *
 * The engine measures two things, summed here as an excess in blocks:
 * <ul>
 *   <li>the low jump: in the takeoff tick vanilla rises exactly
 *       by the impulse (0.42 + Jump Boost), unless a ceiling cuts it;</li>
 *   <li>the forced fall: in the air the deltaY can never be more
 *       negative than what gravity allows from the previous tick.</li>
 * </ul>
 * When one of the two fires, the sprint-jump bonus is also removed
 * from the horizontal limit, so the resulting speed is seen by the
 * prediction check.
 */
public final class LowHopCheck extends AdvantageCheck {

    public LowHopCheck(PlayerData data) {
        super(data, "Movement", "lowhop");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.0); // config.yml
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
        if (prediction == null || !prediction.isPredictable() || data.recentlyDamaged()) {
            idle();
            return;
        }
        double deficit = prediction.getJumpDeficit();
        // The too-fast descent that ends ON THE GROUND is the reverse step:
        // the step check judges it. Here only the forced fall in the air.
        double fall = prediction.isGroundAtEnd() ? 0.0 : prediction.getDownwardOffset();
        double excess = Math.max(deficit, fall);
        String what = deficit >= fall ? dev.prisma.ac.gui.Lang.t("salto basso", "low jump") : dev.prisma.ac.gui.Lang.t("caduta forzata", "forced fall");
        feedAdvantage(excess, what + " dY=" + MathUtil.round(update.getDeltaY(), 4)
                + dev.prisma.ac.gui.Lang.t(" atteso=", " expected=") + MathUtil.round(prediction.getExpectedDeltaY(), 4));
    }
}
