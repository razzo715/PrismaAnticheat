package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.physics.CellInfo;
import dev.prisma.ac.physics.CollisionSnapshot;

/**
 * CHECK - NoWeb (0.12.1): moving through a cobweb as if it were not there.
 *
 * <h3>The vanilla rule (Entity.move, WebBlock.entityInside)</h3>
 * An entity that touches a cobweb at the end of its movement gets "stuck": the NEXT movement is multiplied by
 * (0.25, 0.05, 0.25) (with the Weaving effect 0.5, 0.25, 0.5) and the velocity is reset to zero. So, once inside
 * the cobweb for at least two movements (the velocity of the previous tick has already been zeroed), a tick moves
 * at most:
 * <pre>
 *   horizontal   (key acceleration on the ground + 0.2 from the sprint jump + pushes) x 0.25   about 0.09
 *   rising       (jump + pushes) x 0.05                                                        about 0.02
 *   falling      (gravity 0.0784 + pushes) x 0.05                                              about 0.004
 * </pre>
 * A NoWeb (LiquidBounce, Meteor, Wurst) removes the slowdown: walking (0.1-0.28 per tick) or falling normally
 * exceeds these limits several times over. Before, no check looked at cobwebs: speed skips them and the two
 * prediction engines declare them outside the model.
 *
 * <h3>Where the cobwebs are</h3>
 * From the server's world snapshot ({@link CollisionSnapshot}, every tick) and from the one as the client sees it
 * (cobwebs just cut: ClientEdits): only a cobweb that is present in both and has not just changed counts. The
 * bounding box is the sneaking one (1.5 high): if that one touches it, the standing one touches it too. Crawling,
 * or near a pose change, the crawling one (0.6 high): it touches only what every pose touches. A step
 * still goes up (the step-up does not go through the multiplier): rising up to the step height, ending on the
 * ground, does not count.
 */
public final class NoWebCheck extends Check {

    /** Consecutive movements ending inside a cobweb (up to 2). */
    private int insideStreak;

    public NoWebCheck(PlayerData data) {
        super(data, "Movement", "noweb");
    }

    @Override
    public void onMovement(MovementUpdate u) {
        if (!isEnabled()) {
            insideStreak = 0;
            return;
        }
        int before = insideStreak;
        insideStreak = webAt(u.getX(), u.getY(), u.getZ()) == 1 ? Math.min(2, insideStreak + 1) : 0;
        if (before < 2 || exempt()) {
            return;
        }
        MovementContext c = data.getContext();
        boolean weaving = c.weaving;
        double mulH = weaving ? 0.5 : 0.25;
        double mulV = weaving ? 0.25 : 0.05;
        double pushH = 0.0;
        double pushUp = 0.0;
        double pushDown = 0.0;
        for (java.util.List<PendingVelocity> list : java.util.List.of(data.getPendingVelocities().active(),
                data.getPendingVelocities().recent())) {
            for (PendingVelocity v : list) {
                pushH = Math.max(pushH, Math.hypot(v.x, v.z));
                pushUp = Math.max(pushUp, v.y);
                pushDown = Math.max(pushDown, -v.y);
            }
        }
        int ticks = Math.max(1, Math.min(3, u.getTicks()));
        double margin = setting("margin", 0.03);
        // key acceleration on the ground with the most slippery block possible for acceleration (friction 0.6),
        // sprint included; plus the push of the sprint jump
        double accel = Math.max(0.1, c.attrSpeed) * 1.3 * 0.21600002 / (0.546 * 0.546 * 0.546);
        double maxH = (accel + 0.2 + pushH) * mulH * ticks + margin;
        double jump = Math.max(0.42, c.attrJump) + 0.1 * Math.max(0, c.jumpBoostAmplifier);
        double maxUp = (jump + pushUp) * mulV * ticks + margin;
        if (u.isOnGround()) {
            // the step-up (Entity.collide) climbs up to step even when stuck
            maxUp = Math.max(maxUp, c.attrStep + 0.01);
        }
        double maxDown = (Math.max(0.08, c.attrGravityMax) * 0.98 + pushDown) * mulV * ticks + margin;

        double h = u.getDeltaXZ();
        double dy = u.getDeltaY();
        String info = null;
        if (h > maxH) {
            info = dev.prisma.ac.gui.Lang.t("orizzontale ", "horizontal ") + MathUtil.round(h, 3) + dev.prisma.ac.gui.Lang.t(" a tick dentro una ragnatela (massimo ", " per tick inside a cobweb (max ") + MathUtil.round(maxH, 3) + ")";
        } else if (dy > maxUp) {
            info = dev.prisma.ac.gui.Lang.t("salita ", "rise ") + MathUtil.round(dy, 3) + dev.prisma.ac.gui.Lang.t(" a tick dentro una ragnatela (massimo ", " per tick inside a cobweb (max ") + MathUtil.round(maxUp, 3) + ")";
        } else if (-dy > maxDown) {
            info = dev.prisma.ac.gui.Lang.t("caduta ", "fall ") + MathUtil.round(-dy, 3) + dev.prisma.ac.gui.Lang.t(" a tick dentro una ragnatela (massimo ", " per tick inside a cobweb (max ") + MathUtil.round(maxDown, 3) + ")";
        }
        if (info != null) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), info + (weaving ? dev.prisma.ac.gui.Lang.t(" (Tessitura)", " (Weaving)") : ""));
        } else {
            decreaseBuffer(setting("reward", 0.1));
        }
    }

    private boolean exempt() {
        MovementContext c = data.getContext();
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        return data.recentlyTeleported() || data.isInVehicle() || data.isGliding() || data.isGlidingPacket()
                || c.riptiding || c.creative || c.lowPose || data.isBedrockClient()
                || data.canFlyLegitimately() || data.couldFlyRecently(hold)
                || c.inWater || MovementContext.recent(c.lastWaterAt, 500L) || MovementContext.recent(c.lastLavaAt, 500L)
                || c.inBubbleColumn || MovementContext.recent(c.lastPistonAt, 1000L)
                || MovementContext.recent(c.lastLevitationAt, hold);
    }

    /**
     * Does the (sneaking or crawling) bounding box at (x, y, z) touch a cobweb? 1 yes, 0 no, -1 unknown (outside the
     * snapshot, old snapshot, cobweb just changed or cut by the client).
     */
    private int webAt(double x, double y, double z) {
        CollisionSnapshot w = data.getCollisionSnapshot();
        long now = dev.prisma.ac.util.Clock.millis();
        if (w == null || now - w.builtAt > 250L) {
            return -1;
        }
        MovementContext c = data.getContext();
        double scale = c.attributesKnown ? Math.max(0.0625, c.attrScale) : 1.0;
        double half = 0.3 * scale - 0.001;
        double minY = y + 0.001;
        // crawling the box is 0.6 high; in doubt the 0.6 one too, the taller ones start at the feet too
        double height = CrawlPose.of(data) == CrawlPose.UPRIGHT ? 1.5 : CrawlPose.HEIGHT;
        double maxY = y + height * scale - 0.001;
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        CollisionSnapshot seen = data.getExactEngine().clientEdits().apply(w, now, true);
        boolean any = false;
        for (int bx = CollisionSnapshot.floor(x - half); bx <= CollisionSnapshot.floor(x + half); bx++) {
            for (int by = CollisionSnapshot.floor(minY); by <= CollisionSnapshot.floor(maxY); by++) {
                for (int bz = CollisionSnapshot.floor(z - half); bz <= CollisionSnapshot.floor(z + half); bz++) {
                    if (!w.inside(bx, by, bz)) {
                        return -1;
                    }
                    if (!isWeb(w.get(bx, by, bz))) {
                        continue;
                    }
                    long changed = w.changedAt(bx, by, bz);
                    if ((changed != 0L && now - changed < hold) || !isWeb(seen.get(bx, by, bz))) {
                        return -1;
                    }
                    any = true;
                }
            }
        }
        return any ? 1 : 0;
    }

    private static boolean isWeb(CellInfo cell) {
        return cell != null && "COBWEB".equals(cell.name);
    }
}
