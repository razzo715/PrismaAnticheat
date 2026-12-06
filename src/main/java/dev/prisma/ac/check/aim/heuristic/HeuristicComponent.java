package dev.prisma.ac.check.aim.heuristic;

import java.util.List;

/**
 * A single piece of heuristics inside AimHeuristicCheck.
 *
 * The structure is MX's (HeuristicComponent + AimHeuristicCheck): a
 * container collects the window of rotations only once and passes it to
 * all the components, instead of having every check recompute the same window.
 *
 * Each component does not punish on its own: it returns a weight. Zero means
 * clean, higher means more suspicious. It is the container that decides whether and
 * when that weight becomes a violation, so the thresholds live in a single
 * place and the components stay small and readable.
 */
public interface HeuristicComponent {

    /** Short name, appears in debug messages. */
    String name();

    /**
     * @param window movements of the window, in degrees, already in absolute value
     * @return suspicion weight: 0 = clean
     */
    double evaluate(List<Double> window);

    /** Last useful detail to show in debug. */
    String detail();

    /**
     * v10: true if the component's thresholds are distances in degrees between
     * movements, tuned at 100% sensitivity: then it receives the movements
     * scaled to the resolution of the 0.15 quantum (see AimHeuristicCheck).
     */
    default boolean scaledToQuantum() {
        return false;
    }
}
