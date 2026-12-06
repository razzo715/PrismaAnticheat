package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK 24 - NoClip (passing through blocks).
 *
 * <h3>Why "I am inside a block" is not enough</h3>
 * The obvious way would be to look at which block is at the player's coordinates.
 * It is wrong right away: someone standing on a slab or on a stair is in the
 * <i>cell</i> of that block, but its collision box only takes up half the
 * height and the player stands on top of it, not inside.
 *
 * The right question is whether the <b>collision boxes</b> overlap: the player's
 * and the block's. With slabs, stairs, walls and fence gates
 * it comes out right on its own, without hand-written exceptions for every shape.
 *
 * <h3>Being inside a block is legitimate more often than it seems</h3>
 * <ul>
 *   <li><b>powder snow</b> and <b>scaffolding</b>: you enter them on purpose;</li>
 *   <li><b>pistons</b>: they can push a block onto you, and for an instant
 *       you are inside it without having done anything;</li>
 *   <li><b>blocks placed onto you</b> and <b>lag</b>: they produce single ticks of
 *       overlap.</li>
 * </ul>
 * The first two are excluded by name. The other two produce isolated episodes,
 * and for this reason a series of consecutive ticks is needed: a piston crushes you for
 * a moment, a NoClip keeps you inside the wall for the whole crossing.
 *
 * <h3>Which box: the lowest pose</h3>
 * The samplers judge the server's bounding box cut to the height of the crawling box (see
 * {@link #judgedBox}). Vanilla gives a player the first pose that fits where it stands (standing or crouching,
 * else the swimming one, 0.6 * scale tall and as wide as the others): with that box free, the client always has
 * a pose that touches no block. The server's pose can be a taller one for a while: it is updated in the
 * connection tick, after the sampler, and it stays as it is where not even the low box fits. A player crawling in
 * a tunnel 1 block high (under a trapdoor) had the server's standing box inside the ceiling. Who passes through a
 * wall has the low box inside it too; who walks upright through a 1 block hole is judged by {@code physics},
 * which knows the crawling speed.
 *
 * <h3>Not tuned</h3>
 * Like the other recent movement checks, {@code hitCancelMs} is 0.
 * Look at the alerts before punishing: if your server has piston
 * machines or odd builds, that is where you will discover the missing exceptions.
 */
public final class NoClipCheck extends Check {

    /** How much the samplers shrink the box on every side: standing on a block touches its top face exactly. */
    public static final double SHRINK = 0.0625;

    private int streak;

    public NoClipCheck(PlayerData data) {
        super(data, "Movement", "noclip");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }

        if (data.isSpectator() || data.isInVehicle() || data.recentlyTeleported()) {
            streak = 0;
            return;
        }

        if (!data.getContext().insideBlock) {
            streak = 0;
            decreaseBuffer(0.5);
            return;
        }

        streak++;
        if (streak < (int) setting("minStreak", 4.0)) {
            return;
        }
        streak = 0;

        increaseBuffer(2.0, setting("maxBuffer", 4.0), dev.prisma.ac.gui.Lang.t("dentro un blocco solido", "inside a solid block"));
    }

    /**
     * the box the samplers compare with the blocks, from the server's bounding box: as wide, at most as
     * tall as it is wide (the crawling box: all the poses are 0.6 * scale wide, the swimming one as tall), shrunk
     * by {@link #SHRINK} on every side. {minX, minY, minZ, maxX, maxY, maxZ}.
     */
    public static double[] judgedBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double top = Math.min(maxY, minY + (maxX - minX));
        return new double[]{minX + SHRINK, minY + SHRINK, minZ + SHRINK, maxX - SHRINK, top - SHRINK, maxZ - SHRINK};
    }
}
