package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - Air Place (A).
 *
 * In vanilla a block can be placed ONLY against the face of a block that the
 * view ray has hit, and that ray passes through air and
 * liquids: you cannot place "against nothing". "Air place" scaffolds
 * and some build hacks send the server a click on an empty position, and the
 * server (which does not check) puts the block in mid-air.
 *
 * <h3>Grim's idea, reapplied</h3>
 * Grim looks at the supporting block in the world AS THE CLIENT SEES IT, and
 * found that almost all of its false positives came from blocks
 * changed right at that moment: the player breaks grass and places in the
 * same tick, a block falls, explodes, is updated while the packet
 * is in flight. Here the same reasoning is applied server-side: if the
 * supporting position changed in the last (ping + 300 ms) - broken by the
 * player or sent to the client as a block change - the client may
 * have seen it solid, and no accusation is made.
 *
 * <h3>Mitigation</h3>
 * The impossible placement is cancelled immediately (cancel), before the
 * block stays in the world: the air place scaffold simply stops
 * working. The alert fires from the second case on (a single desync is still
 * possible, two in a row are not). Creative excluded, as in Grim.
 */
public final class AirPlaceCheck extends Check {

    public AirPlaceCheck(PlayerData data) {
        super(data, "World", "airplace");
    }

    /**
     * 0.12.1: the powder snow bucket. CraftBukkit gives the placed block itself as the supporting block: the real
     * clicked block is the one from the right click. Offset from the clicked block to the placed block: 0 = same cell
     * (a replaceable block was clicked), 1 = adjacent (the clicked face), -1 = does not match (not judged).
     */
    public static int bucketClick(int dx, int dy, int dz) {
        int d = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
        return d == 0 ? 0 : d == 1 ? 1 : -1;
    }

    /** MAIN THREAD, from BlockPlaceEvent. */
    public void onPlace(boolean againstNothing, String against) {
        if (!isEnabled()) {
            return;
        }
        if (againstNothing) {
            increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t("A: blocco piazzato contro ", "A: block placed against ") + against);
        } else {
            decreaseBuffer(setting("reward", 0.05));
        }
    }
}
