package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - Long Jump.
 *
 * The vanilla sprint jump adds EXACTLY +0.2 forward in the takeoff
 * tick; in the air you can then only accelerate by 0.026 per tick. Long jump
 * works in two ways, and we look at both:
 * <ul>
 *   <li><b>A - push at takeoff</b>: in the jump tick the horizontal
 *       displacement exceeds what momentum + acceleration + jump bonus
 *       allow. It is the "burst" long jump, the most common;</li>
 *   <li><b>B - gain over the whole phase</b>: on landing the horizontal
 *       excesses of all the airborne ticks are summed. A "soft" long jump
 *       that adds little on each tick stays below the threshold tick by tick, but
 *       over the whole jump gains half a block or more.</li>
 * </ul>
 * Gliding (reduced gravity) is already caught by fly; this check measures
 * only the distance.
 */
public final class LongJumpCheck extends Check {

    public LongJumpCheck(PlayerData data) {
        super(data, "Movement", "longjump");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction p = data.getPrediction();
        if (p == null || data.recentlyDamaged()) {
            return;
        }

        // A: the push in the takeoff tick.
        // not on a takeoff redone to the thousandth by the exact engine (B, the whole jump, stays as it is)
        if (p.isJumpTick() && p.isPredictable() && !p.isConfirmedByExactEngine() && !p.isPushed() && p.getTicks() == 1) {
            double boost = p.getOffset();
            if (boost > setting("boostTolerance", 0.08)) {
                increaseBuffer(1.0, setting("maxBuffer", 1.5),
                        dev.prisma.ac.gui.Lang.t("A: spinta al salto +", "A: jump boost +") + MathUtil.round(boost, 3) + dev.prisma.ac.gui.Lang.t(" blocchi (v=", " blocks (v=")
                                + MathUtil.round(update.getDeltaXZ(), 3) + ")");
                return;
            }
        }

        // B: the balance of the whole jump, on landing.
        if (p.hasLanded() && p.isLandedJumped()) {
            if (p.isLandedTainted()) {
                return;
            }
            double excess = p.getLandedExcess();
            if (excess > setting("maxExcess", 0.35)) {
                increaseBuffer(1.0, setting("maxBuffer", 1.5),
                        dev.prisma.ac.gui.Lang.t("B: salto di ", "B: jump of ") + MathUtil.round(p.getLandedDistance(), 2) + dev.prisma.ac.gui.Lang.t(" blocchi in ", " blocks in ")
                                + p.getLandedTicks() + dev.prisma.ac.gui.Lang.t(" tick, ", " ticks, ") + MathUtil.round(excess, 3)
                                + dev.prisma.ac.gui.Lang.t(" oltre la fisica", " beyond physics"));
            } else {
                decreaseBuffer(setting("reward", 0.2));
            }
        }
    }
}
