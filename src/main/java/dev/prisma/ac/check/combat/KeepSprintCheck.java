package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - KeepSprint (v9.3): hitting without the hit slowdown.
 *
 * <h3>Vanilla</h3>
 * A hit dealt to a PLAYER with sprint on and the attack charged (over
 * 90% since 1.9; always in 1.8) applies extra knockback to the target and,
 * in exchange, multiplies the attacker's velocity by 0.6 and turns off their
 * sprint (1.21.11: Player.causeExtraKnockback). It also happens on the client,
 * before that tick's movement. Not on mobs: on the client a hit on a mob
 * doesn't "land" (Entity.hurtClient) and there is no slowdown.
 *
 * <h3>The cheat</h3>
 * Keepsprint skips the multiplication (or reduces it): you keep running
 * at full speed while dealing hits with full knockback. In
 * chases it's a clear advantage.
 *
 * <h3>The signal</h3>
 * Only the ticks where the slowdown was CERTAIN are judged: player
 * target, sprint declared by the client, attack surely charged (ticks
 * counted since the last hit, empty swing or item switch; 1.21.2+ client
 * for the tick clock, or 1.8 client without cooldown). The engine computes the
 * maximum movement with velocity x0.6 and the key acceleration: whoever
 * exceeds it skipped the slowdown. Not punishable by default.
 */
public final class KeepSprintCheck extends Check {

    private int judged;
    private int failed;
    private double worst = Double.NEGATIVE_INFINITY;

    /** For the bench: the worst excess seen. */
    public double getWorst() {
        return worst;
    }

    public KeepSprintCheck(PlayerData data) {
        super(data, "Combat", "keepsprint");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        if (prediction == null || !prediction.isKeepSprintJudged()) {
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()) {
            return;
        }
        judged++;
        double excess = prediction.getKeepSprintExcess();
        worst = Math.max(worst, excess);
        if (excess > setting("threshold", 0.01)) {
            failed++;
            increaseBuffer(1.0 + Math.min(1.0, excess * 10.0), setting("maxBuffer", 3.0),
                    dev.prisma.ac.gui.Lang.t("colpo sprintato senza rallentare: ", "sprint hit without slowing down: ") + MathUtil.round(update.getDeltaXZ(), 3)
                            + dev.prisma.ac.gui.Lang.t(" invece di al massimo ", " instead of at most ") + MathUtil.round(prediction.getKeepSprintAllowed(), 3));
        } else {
            decreaseBuffer(setting("reward", 0.5));
        }
    }

    /** {hits judged, hits without slowdown}. */
    public int[] getStats() {
        return new int[]{judged, failed};
    }
}
