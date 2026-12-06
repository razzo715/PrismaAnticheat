package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - High Jump (jump higher than possible).
 *
 * A vanilla jump starts with the JUMP_STRENGTH impulse (0.42, +0.1 per level
 * of Jump Boost) and then decays with gravity. The maximum height is therefore a
 * precise number: 1.2522 blocks without effects. The check measures the height
 * actually reached above the takeoff point, across the whole airborne phase,
 * and compares it with that ceiling.
 *
 * <h3>Why over the whole phase and not tick by tick</h3>
 * The jump tick can legitimately rise up to 0.6 instead of 0.42: if
 * you jump against a step, the client climbs the step in the same tick. But in
 * that case the vertical is reset to zero and the jump ends there. Looking at the
 * total height the step does not count (0.6 < 1.25), while a high jump that
 * fires 0.6 and then keeps rising exceeds the ceiling in two or three ticks.
 *
 * Exempt: phases with something out of model: server pushes, slime,
 * water, ladders, pistons (the engine marks them "tainted").
 */
public final class HighJumpCheck extends Check {

    private boolean flaggedThisPhase;

    public HighJumpCheck(PlayerData data) {
        super(data, "Movement", "highjump");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction p = data.getPrediction();
        if (p == null || !p.isAirborne()) {
            if (p != null && p.hasLanded() && !flaggedThisPhase) {
                decreaseBuffer(setting("reward", 0.25));
            }
            flaggedThisPhase = false;
            return;
        }
        if (flaggedThisPhase || !p.isAirJumped() || p.isAirTainted() || !p.isPredictable()
                || data.recentlyDamaged()) {
            return;
        }
        double excess = p.getAirRise() - p.getAirApex();
        if (excess > setting("tolerance", 0.05)) {
            flaggedThisPhase = true;
            increaseBuffer(1.0, setting("maxBuffer", 1.0),
                    dev.prisma.ac.gui.Lang.t("salito di ", "rose ") + MathUtil.round(p.getAirRise(), 3) + dev.prisma.ac.gui.Lang.t(" blocchi (max ", " blocks (max ")
                            + MathUtil.round(p.getAirApex(), 3) + dev.prisma.ac.gui.Lang.t(", salto ", ", jump ") + MathUtil.round(p.getJumpPower(), 3) + ")");
        }
    }
}
