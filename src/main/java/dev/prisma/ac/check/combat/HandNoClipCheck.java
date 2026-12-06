package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Hand no clip (hitting or using things THROUGH walls).
 *
 * Two forms of the same cheat:
 * <ul>
 *   <li><b>A - hits</b>: hitting a player (or a mob) that is behind a
 *       wall;</li>
 *   <li><b>B - blocks</b>: opening a chest, pressing a button, using a
 *       door, digging or placing against a block that is behind a wall.
 *       This is what "chest auras" and stealing from other people's chests
 *       through walls do.</li>
 * </ul>
 * The test is in {@link HitRaycast}: the client's ray reconstructed with
 * every doubt in the player's favor. "Blocked" means that no
 * eye height, no recent position of the target and no point
 * of the target had a clear path.
 *
 * <h3>Mitigation comes before the alert</h3>
 * The blocked hit or RIGHT click is CANCELLED immediately by the listener
 * (the chest does not open, the hit does no damage), even before this check
 * fires. The buffer only serves the alerts: an isolated case can be a
 * block placed or broken right in that tick, two in a row cannot.
 * 0.12.1: LEFT clicks (digging) are no longer cancelled immediately. The fast
 * test was wrong at the edges, and a cancelled dig left a ghost
 * block: the client broke it anyway, the server put it back, and the
 * following clicks went "through" a wall the client did not see. For
 * the same reason a wall the player has just dug out does not count.
 * Breaking through walls is caught by nuker, at the moment of the break.
 *
 * <h3>0.12.1: false B with high CPS</h3>
 * In combat every click that misses the opponent and lands on the ground is a
 * left click on a block. Of ground seen edge-on, behind a step, sometimes
 * only a strip along an edge stays uncovered: the vanilla crosshair
 * catches it, while the center and the inset corners of the face alone were all
 * covered. With 10-15 clicks per second on the same spot two clicks were enough
 * for the flag (and 3 s of cancelled hits). Now: a 5x5 grid up to one
 * hundredth from the edges, the look of the last rotation, and for left
 * clicks the flag only after the client's REAL ray, redone with the
 * exact rotation of the click's tick ({@link HitRaycast#testLook}).
 * 0.12.1, after another report ("dirt usato attraverso grass_block" with
 * the autoclicker, client 26.3 via ViaFabricPlus): if that ray does not pass
 * exactly through the dug block (UNKNOWN) it is no longer flagged. A click outside
 * the look does not prove a wall in between; flag B for left clicks
 * requires the real ray that reaches the block past a wall.
 * 0.12.1, third report ("stone usato attraverso oak_planks" while digging
 * in a tunnel, mouse at 8 degrees per tick, the same block clicked several
 * times in a row): the MOST RECENT stamp of the block was used, which with many
 * clicks arriving together was already that of the next click (another rotation),
 * with this click's eyes. Now each recent click on the block carries the
 * position it was sent from, and all of them are redone: one that sees the block
 * is enough not to flag. The message has the coordinates of the block and of the
 * wall.
 */
public final class HandNoClipCheck extends Check {

    public HandNoClipCheck(PlayerData data) {
        super(data, "Combat", "handnoclip");
    }

    /**
     * 0.12.1: the hit or click through the wall is cancelled only if the check is on and not suspended for
     * this player (zone, exemption). Before, WorldListener only looked at {@code cancel}: with the check off the
     * hits were cancelled anyway. Silent mode already brings {@code cancel} to 0.
     */
    public boolean cancelsThroughWalls() {
        return isEnabled() && setting("cancel", 1.0) >= 0.5;
    }

    /** Hit on an entity (main thread). */
    @Override
    public void onAttackContext(AttackInfo info) {
        if (!isEnabled()) {
            return;
        }
        if (data.recentlyTeleported() || data.isInVehicle() || !info.isVisibilityKnown()) {
            return;
        }
        if (info.getDistance() < setting("minDistance", 0.5)) {
            return;
        }
        if (!info.hasLineOfSight()) {
            increaseBuffer(1.0, setting("maxBuffer", 1.0),
                    dev.prisma.ac.gui.Lang.t("A: colpo attraverso ", "A: hit through ") + info.getBlocker().toLowerCase()
                            + dev.prisma.ac.gui.Lang.t(" a ", " at ") + MathUtil.round(info.getDistance(), 2) + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        } else {
            decreaseBuffer(setting("reward", 0.1));
        }
    }

    /** Click on a block (main thread): {@code blocked} from the listener's raycast. */
    public void onBlockInteract(boolean blocked, String target, String blocker, double distance) {
        if (!isEnabled() || data.recentlyTeleported() || data.isInVehicle()) {
            return;
        }
        if (blocked) {
            increaseBuffer(1.0, setting("maxBuffer", 1.0),
                    "B: " + target.toLowerCase() + dev.prisma.ac.gui.Lang.t(" usato attraverso ", " used through ") + blocker.toLowerCase()
                            + dev.prisma.ac.gui.Lang.t(" a ", " at ") + MathUtil.round(distance, 2) + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        } else {
            decreaseBuffer(setting("reward", 0.1));
        }
    }
}
