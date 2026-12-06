package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - Strafe (turning the momentum in mid-air).
 *
 * In the air the client can change its horizontal velocity by at most
 * 0.02 per tick (0.026 while sprinting), and only in the direction of the pressed keys.
 * Strafe reorients ALL of the momentum toward the keys every tick: the speed
 * stays the same (speed does not see it), but the direction makes curves that
 * physics does not allow. It is the module that makes bunny hops "fully
 * controlled" in PvP.
 *
 * The engine measures how much of the movement falls OUTSIDE the set of reachable
 * points (conserved momentum + acceleration in the direction of the
 * keys, declared by 1.21.2+ clients). Here only the DIRECTION part in the air
 * is looked at: the magnitude is already judged by prediction, and on the ground the
 * direction is a matter for the sprint check (omni-sprint).
 */
public final class StrafeCheck extends AdvantageCheck {

    public StrafeCheck(PlayerData data) {
        super(data, "Movement", "strafe");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.02); // config.yml
    }

    @Override
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.25); // config.yml
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction p = data.getPrediction();
        if (p == null || !p.isPredictable() || !p.isInAir() || p.isPushed()
                || p.getTicks() != 1 || data.recentlyDamaged()) {
            idle();
            return;
        }
        double directional = p.getDirectionalOffset();
        if (Double.isInfinite(directional)) {
            idle();
            return;
        }
        // Only when it is the DIRECTION that is wrong, not the magnitude.
        double excess = directional - Math.max(0.0, p.getMagnitudeOffset());
        feedAdvantage(excess, dev.prisma.ac.gui.Lang.t("fuori direzione=", "off-direction=") + MathUtil.round(directional, 4)
                + " v=" + MathUtil.round(update.getDeltaXZ(), 3));
    }
}
