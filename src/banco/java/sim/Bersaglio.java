package sim;

import dev.prisma.ac.data.ClientEntityView;

/**
 * 0.12.1: the benches' target as a player (default) or as a MOB ({@code -Dsim.mob=true}, gradle
 * {@code -Pmob}): same movements, but the replica tracks it as a mob (no player measurement, the measurement comes
 * from the mob sampler as on the server). Used to prove that the combat checks also work on mobs.
 */
final class Bersaglio {

    static final boolean MOB = Boolean.getBoolean("sim.mob");

    private Bersaglio() {
    }

    /** SPAWN of target {@code id}; as a mob, with the bounding box of an adult zombie (0.6 x 1.95). */
    static void spawn(ClientEntityView view, int id, double x, double y, double z, long seq) {
        if (MOB) {
            ClientEntityView.noteMobDimensions(id, 0.6, 1.95, dev.prisma.ac.util.Clock.millis());
            view.onSpawn(id, x, y, z, seq, false);
        } else {
            view.onSpawn(id, x, y, z, seq);
        }
    }

    static String label() {
        return MOB ? " (MOB target: zombie 0.6 x 1.95)" : "";
    }
}
