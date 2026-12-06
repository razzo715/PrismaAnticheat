package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Hitbox (enlarged hitboxes).
 *
 * "Hitbox" mods (and many "legit" auras) enlarge the targets' box on the
 * client: the crosshair can be NEXT TO the opponent and the hit still goes
 * through. Reach does not notice (the distance is normal), nor does aim
 * (the aim is human): the only sign is that the view, at the moment of the
 * hit, did not pass through the hitbox.
 *
 * <h3>v9: what the client REALLY saw</h3>
 * 0.8 compared the view with all the target's positions over the last
 * "ping + 300 ms": with a running target that meant metres of boxes, and no
 * enlarged hitbox ever turned out to be outside. That is why it caught
 * nothing.
 *
 * Now the position DRAWN by the client is reconstructed (idea from Grim's
 * entity replication, rewritten): the positions the server sent to that
 * client, the transaction right before each one, the client tick in which
 * each response came back, and its 3-step interpolation redone tick by
 * tick (see HitboxResolver). The rotation is the one from the movement
 * packet of the same tick as the hit. Usually only one possible position
 * remains, sometimes two or three.
 * <ul>
 *   <li><b>A</b>: the view misses the hitbox (plus {@code expand} for
 *       rounding) by more than {@code maxMiss};</li>
 *   <li><b>B</b>: statistical. Someone using a small enlargement hits
 *       "just outside" in an anomalous fraction of hits.</li>
 * </ul>
 * Requires a 1.21.2+ client (tick end) and active transactions; otherwise it
 * stays silent. Against players and living mobs (0.12.1: the replica follows
 * all mobs, the box is the server's real one at the time of the hit).
 */
public final class HitboxCheck extends Check {

    private int sampled;
    private int nearMisses;

    public HitboxCheck(PlayerData data) {
        super(data, "Combat", "hitbox");
    }

    @Override
    public void onAttackContext(AttackInfo info) {
        if (info.getHitboxMiss() >= 0.0) {
            judge(info.getHitboxMiss(), info.getHitboxMissVanilla());
        }
    }

    /**
     * v9: the verdict, called when the rotation of the hit is known (even
     * a few ticks after the hit).
     *
     * @param miss  missed with the {@code expand} margin
     * @param exact missed from the exact hitbox
     */
    public void judge(double miss, double exact) {
        if (!isEnabled() || miss < 0.0 || data.recentlyTeleported() || data.isInVehicle()) {
            return;
        }
        if (miss > setting("maxMiss", 0.08)) {
            double weight = 1.0 + Math.min(2.0, miss * 5.0);
            increaseBuffer(weight, setting("maxBuffer", 4.0),
                    dev.prisma.ac.gui.Lang.t("A: sguardo fuori dalla hitbox di ", "A: aim outside the hitbox by ") + MathUtil.round(miss, 3) + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        } else {
            decreaseBuffer(setting("reward", 0.25));
        }

        sampled++;
        if (exact > setting("nearMissDistance", 0.03)) {
            nearMisses++;
        }
        int window = (int) setting("sampleHits", 20.0);
        if (sampled >= window) {
            double ratio = nearMisses / (double) sampled;
            if (ratio >= setting("nearMissRatio", 0.3)) {
                increaseBuffer(2.0, setting("maxBuffer", 4.0),
                        "B: " + Math.round(ratio * 100) + dev.prisma.ac.gui.Lang.t("% dei colpi appena fuori dalla hitbox", "% of hits just outside the hitbox"));
            }
            sampled = 0;
            nearMisses = 0;
        }
    }
}
