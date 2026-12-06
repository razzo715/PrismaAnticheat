package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - Step (climbing blocks without jumping) and Reverse Step.
 *
 * <h3>A - step</h3>
 * Vanilla climbs steps on its own up to the STEP_HEIGHT attribute (0.6:
 * slabs, stairs, carpets). Step raises that value to 1, 1.5, 2 blocks and
 * the player "slides" up walls without jumping. In the tick in which it leaves or
 * reaches the ground, the maximum rise is the largest of step, jump (if it
 * leaves the ground) and server pushes: everything the engine allows.
 * Beyond that, the block was climbed in a way the client cannot
 * produce.
 *
 * <h3>B - reverse step</h3>
 * The opposite: going down from a high step while LANDING in the same tick,
 * instead of falling tick by tick. From standstill gravity allows 0.0784 in the
 * first tick; reverse step goes down a whole block and declares ground.
 * A collision can only slow down the fall, never speed it up: it is a
 * flat contradiction.
 *
 * Classification idea from Grim (for Grim, Step is an offset of the
 * simulation); here it is rewritten on PrismaAC's engine.
 */
public final class StepCheck extends Check {

    public StepCheck(PlayerData data) {
        super(data, "Movement", "step");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction p = data.getPrediction();
        // a tick redone to the thousandth by the exact engine is clean
        if (p == null || !p.isPredictable() || p.isConfirmedByExactEngine() || p.isPushed() || data.recentlyDamaged()) {
            decreaseBuffer(setting("reward", 0.02));
            return;
        }
        boolean groundTick = p.isGroundAtStart() || p.isGroundAtEnd();

        // A: rise from the ground beyond the step and beyond the jump.
        double up = p.getVerticalOffset();
        if (groundTick && update.getDeltaY() > 0.0 && up > setting("tolerance", 0.03)
                && !startedOnBounce(update)) {
            increaseBuffer(setting("weight", 1.0), setting("maxBuffer", 1.5),
                    dev.prisma.ac.gui.Lang.t("A: salita di ", "A: rise of ") + MathUtil.round(update.getDeltaY(), 3)
                            + dev.prisma.ac.gui.Lang.t(" blocchi in un tick (max ", " blocks in one tick (max ") + MathUtil.round(p.getMaxUp(), 3) + ")");
            return;
        }

        // B: reverse step, landing while descending faster than gravity.
        double down = p.getDownwardOffset();
        if (p.isGroundAtEnd() && update.getDeltaY() < 0.0 && down > setting("reverseTolerance", 0.05)) {
            increaseBuffer(setting("weight", 1.0), setting("maxBuffer", 1.5),
                    dev.prisma.ac.gui.Lang.t("B: discesa di ", "B: drop of ") + MathUtil.round(-update.getDeltaY(), 3)
                            + dev.prisma.ac.gui.Lang.t(" blocchi atterrando nello stesso tick", " blocks while landing in the same tick"));
            return;
        }
        decreaseBuffer(setting("reward", 0.02));
    }

    /**
     * 0.12.1: the tick starts from above a slime block or a bed (world snapshot, 0.2 and 0.5 below the feet at the
     * corners of the bounding box): rising more than a step is the bounce. The old engine knows about the slime from
     * the sampler, one tick late: after a long fall the "bounce" had expired and the 0.658 rise of the
     * tick after landing was a step.
     */
    private boolean startedOnBounce(MovementUpdate update) {
        dev.prisma.ac.physics.CollisionSnapshot w = data.getCollisionSnapshot();
        if (w == null) {
            return false;
        }
        double x = update.getX() - update.getDeltaX();
        double y = update.getY() - update.getDeltaY();
        double z = update.getZ() - update.getDeltaZ();
        double scale = data.getContext().attributesKnown ? data.getContext().attrScale : 1.0;
        double half = 0.3 * scale - 0.001;
        for (double dx : new double[]{-half, half}) {
            for (double dz : new double[]{-half, half}) {
                for (double dy : new double[]{0.2, 0.5}) {
                    dev.prisma.ac.physics.CellInfo cell = w.get(dev.prisma.ac.physics.CollisionSnapshot.floor(x + dx),
                            dev.prisma.ac.physics.CollisionSnapshot.floor(y - dy),
                            dev.prisma.ac.physics.CollisionSnapshot.floor(z + dz));
                    if (cell != null && cell.has(dev.prisma.ac.physics.CellInfo.BOUNCE)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
