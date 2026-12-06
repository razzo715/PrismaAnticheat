package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 17 - Jesus (walking on water).
 *
 * <h3>The previous version flagged for the wrong reason</h3>
 * I looked at two statistical things: horizontal speed above the water
 * maximum and vertical speed nearly zero. It seems reasonable, but anyone
 * swimming normally at the surface with Aqua Affinity does both too. The check
 * fired, except it fired on legit swimmers.
 *
 * <h3>How Grim solves it, and what I took</h3>
 * Grim doesn't reason with thresholds: it replays the collisions and finds that the
 * player is in a position the vanilla client can't produce. The part of that
 * reasoning you can have without a complete collision engine is
 * this one, and it's clear-cut:
 *
 * <b>in Minecraft water has no collision box.</b>
 *
 * It's not a matter of how fast you are or how deep you sink: you can't
 * <i>stand on</i> water. So "I claim to be on the ground" +
 * "below me there's water and no solid block" is a flat contradiction,
 * like NoFall. A swimmer never claims to be on the ground, so they can't
 * end up in it by mistake.
 *
 * <h3>What's left out</h3>
 * Lily pads and ice blocks on water are real supports: there the block
 * under the feet is solid and the check stays silent on its own, with no need for
 * hand-written exceptions.
 */
public final class JesusCheck extends Check {

    private int streak;

    public JesusCheck(PlayerData data) {
        super(data, "Movement", "jesus");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }

        if (data.isInVehicle() || data.canFlyLegitimately() || data.isGliding()
                || data.getContext().riptiding || data.hasVerticalEffect()
                || data.recentlyTeleported() || data.recentlyDamaged()) {
            streak = 0;
            decreaseBuffer(0.5);
            return;
        }

        boolean standingOnWater = data.isClaimedGround()
                && !data.getContext().supportedByBlock
                && data.getContext().waterBelow;

        if (!standingOnWater) {
            streak = 0;
            decreaseBuffer(0.5);
            return;
        }

        streak++;
        if (streak < (int) setting("minStreak", 5.0)) {
            return;
        }
        streak = 0;

        increaseBuffer(2.0, setting("maxBuffer", 4.0),
                dev.prisma.ac.gui.Lang.t("dice di essere appoggiato sull'acqua, v=", "claims to be standing on water, v=")
                        + MathUtil.round(update.getDeltaXZ(), 3));
    }
}
