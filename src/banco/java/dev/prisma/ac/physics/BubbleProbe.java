package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.List;

/**
 * opens the engine's package-private bubble column code to bancoUnita, which compares it with
 * the bench client's own port (sim.InsideWalk and Client.vBubble).
 */
public final class BubbleProbe {

    private BubbleProbe() {
    }

    /**
     * InsideBlocks.visit: one entry per first-visited cell, in order: {x, y, z, touched (1/0), long step (1/0),
     * at the edge (1/0)}.
     */
    public static List<int[]> visits(double[] from, double[] to, boolean axis, double askX, double askZ, double half,
                                     double height) {
        List<int[]> out = new ArrayList<>();
        InsideBlocks.visit(from[0], from[1], from[2], to[0], to[1], to[2], axis, askX, askZ, half, height,
                (x, y, z, flag, longStep, edge) -> out.add(new int[]{x, y, z, flag ? 1 : 0, longStep ? 1 : 0,
                        edge ? 1 : 0}));
        return out;
    }

    /** WorldForces.bubblePush on a state with this vertical velocity: {vy after, fall distance after}. */
    public static double[] push(double vy, double fallDistance, boolean down, boolean onTop) {
        PlayerPhysics.State s = new PlayerPhysics.State();
        s.vy = vy;
        s.fallDistance = fallDistance;
        WorldForces.bubblePush(s, down, onTop);
        return new double[]{s.vy, s.fallDistance};
    }
}
