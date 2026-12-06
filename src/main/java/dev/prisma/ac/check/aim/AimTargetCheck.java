package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.EvictingList;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 11 - Correlation with the target.
 *
 * <h3>Why it exists</h3>
 * Checks 1 to 10 look at the SHAPE of the rotation: quantization,
 * regularity, constant speed, ratios, round steps. A well-written killaura
 * (like "KillauraLegit") beats them all at once, and I verified it by
 * simulating it against my own code:
 * <pre>
 *   check 1  quantization    -> BLIND: it produces whole ticks, the rotations
 *                                stay exact multiples of the quantum
 *   check 2  pattern (CV)    -> BLIND: non-constant speed by construction
 *   check 4  smoothing       -> BLIND: irregular jerk, no fixed ratio
 *   check 10 cluster         -> BLIND: no repeated movement
 * </pre>
 * The reason is that this cheat does NOT try to look regular: it tries to look
 * human, with stochastic dynamics, heavy-tailed jitter, multi-frequency drift
 * and sub-tick dithering that preserves quantization. Against statistics of
 * the rotation alone, no threshold holds up.
 *
 * <h3>The one thing an aimbot cannot NOT do</h3>
 * It has to aim at the target, otherwise it deals no damage. So every time there is
 * a target in combat, its rotation ALWAYS goes in the direction that
 * reduces the angle to the target. A human does not: they react late, over-correct,
 * stop, look elsewhere, re-aim. We measure exactly this.
 *
 * <h3>Tracking ratio</h3>
 * Over blocks of 40 ticks in combat, the fraction of movements that bring
 * the crosshair CLOSER to the target. Measured:
 * <pre>
 *                        median    blocks above 0.85
 *   KillauraLegit         0.949          91%
 *   realistic human       0.615           0%
 * </pre>
 * A human chasing a target reduces the angle about 6 times out of 10; the aimbot about 9.5.
 * The 0.85 threshold separates the two worlds with margin.
 *
 * <h3>The cost</h3>
 * This is the only check that needs the target's POSITION, so it
 * runs on the main thread (the rest is on the Netty thread). It compares the player's
 * rotation with the direction toward the last attacked entity. Heavier
 * than the others, but it is the only one that catches "legit" cheats.
 *
 * The sampling of the direction to the target is updated by the main thread
 * (see PrismaPlugin.syncTask); here we only consume values that are already prepared.
 */
public final class AimTargetCheck extends Check {

    private static final int BLOCK = 40;

    /** For each tick: 1 if the movement brought it closer to the target, 0 if it moved away. */
    private final EvictingList<Integer> tracking = new EvictingList<>(BLOCK);
    private int moved;

    /** Bench only: receives the ratio of each block. In production it stays null. */
    public static volatile java.util.function.DoubleConsumer testRatios;

    public AimTargetCheck(PlayerData data) {
        super(data, "Aim", "target");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (isOutOfScope(800.0)) {
            tracking.clear();
            moved = 0;
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        // We compute the angle HERE, for this exact packet, using the
        // starting rotation and the ending one. The main thread only
        // told us where the target is.
        double angleBefore = data.angleToTarget(update.getFrom().getX(), update.getFrom().getY());
        double angleAfter = data.angleToTarget(update.getTo().getX(), update.getTo().getY());
        if (angleBefore < 0.0 || angleAfter < 0.0) {
            return;
        }

        double motion = Math.abs(update.getDeltaYaw()) + Math.abs(update.getDeltaPitch());
        if (motion < 0.05) {
            return;
        }

        moved++;
        // Real approach (with a small threshold so that noise is not counted).
        tracking.add(angleAfter < angleBefore - 1e-3 ? 1 : 0);

        if (!tracking.isFull()) {
            return;
        }

        int toward = 0;
        for (int value : tracking) {
            toward += value;
        }
        double ratio = (double) toward / tracking.size();
        tracking.clear();

        // Enough movements in the block are needed, otherwise the ratio is noise.
        if (moved < BLOCK / 2) {
            moved = 0;
            return;
        }
        moved = 0;
        java.util.function.DoubleConsumer probe = testRatios;
        if (probe != null) {
            probe.accept(ratio);
        }

        // 0.12: a single block is not enough. Someone tracking well an opponent who
        // strafes reaches 0.90-0.975 (killaura bench), like a "legit"
        // killaura. With the old count (buffer above 0.85) 3% of the sessions
        // of fast humans ended up flagged. Now `needed` blocks above
        // `trackingRatio` are required out of the last `history` (4 of 5 above 0.925): humans 0%
        // over 400 sessions, auras 0-15% (for auras there is mostly
        // "reaction"). New key (trackingRatio): the old
        // maxTrackingRatio 0.85 left in existing configs no longer counts.
        int keep = (int) Math.max(2, Math.min(recent.length, setting("history", 5.0)));
        int needed = (int) Math.max(1, Math.min(keep, setting("needed", 4.0)));
        double limit = setting("trackingRatio", 0.925);
        recent[recentNext] = ratio > limit;
        recentNext = (recentNext + 1) % recent.length;
        recentCount = Math.min(recentCount + 1, recent.length);
        int over = 0;
        int seen = Math.min(keep, recentCount);
        for (int i = 1; i <= seen; i++) {
            if (recent[(recentNext - i + recent.length) % recent.length]) {
                over++;
            }
        }
        data.debug("&7target tracking=" + MathUtil.round(ratio, 3) + dev.prisma.ac.gui.Lang.t(" sopra ", " above ") + over + "/" + seen);
        if (over >= needed) {
            recentCount = 0; // the next flag requires new blocks
            fail("tracking=" + MathUtil.round(ratio, 3) + ", " + over + "/" + seen + dev.prisma.ac.gui.Lang.t(" blocchi sopra ", " blocks above ")
                    + MathUtil.round(limit, 3));
        }
    }

    /** The latest blocks: true if above the threshold. */
    private final boolean[] recent = new boolean[8];
    private int recentCount;
    private int recentNext;
}
