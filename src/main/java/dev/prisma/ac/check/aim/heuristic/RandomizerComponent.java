package dev.prisma.ac.check.aim.heuristic;

import java.util.List;

/**
 * COMPONENT 2 - Randomizer.
 *
 * Ported from MX (AimBasicCheck, the aggressivePatternI /
 * aggressivePatternD counters). It's the only place in the whole anticheat that looks
 * for ADDED noise instead of regularity.
 *
 * <h3>The idea</h3>
 * A cheat that knows it's too regular adds jitter: every tick it adds
 * or subtracts a pinch from the speed. The result is that the difference between one
 * movement and the next changes sign almost every time, and always within a
 * narrow band. A real hand doesn't do that: it accelerates for a few ticks in a row,
 * then decelerates for a few ticks in a row, with much more varied amplitudes.
 *
 * So we count, within the window, how many times the difference rises slightly
 * and how many times it falls slightly. If both happen many times in the same
 * window, someone is alternating on purpose.
 *
 * <pre>
 *   bot with randomizer       87.9% of windows flagged
 *   constant-speed bot         0.0%   (caught by the cluster component)
 *   simulated human            1.7%
 * </pre>
 * Note that this component is blind to the perfectly constant bot, and the
 * cluster component is blind to the one with the randomizer. Together they cover
 * both ways of hiding.
 */
public final class RandomizerComponent implements HeuristicComponent {

    private String detail = "";

    /** Bench only: {rises, falls} of each window. */
    public static volatile java.util.function.Consumer<int[]> testCounts;

    @Override
    public String name() {
        return "randomizer";
    }

    @Override
    public double evaluate(List<Double> window) {
        int increases = 0;
        int decreases = 0;

        for (int i = 2; i < window.size(); i++) {
            double difference = window.get(i) - window.get(i - 1);
            if (difference > 0.01 && difference < 2.0) {
                increases++;
            } else if (difference < -0.01 && difference > -2.0) {
                decreases++;
            }
        }

        java.util.function.Consumer<int[]> probe = testCounts;
        if (probe != null) {
            probe.accept(new int[]{increases, decreases});
        }
        if (increases > 3 && decreases > 3) {
            this.detail = "up=" + increases + " down=" + decreases;
            return 1.0;
        }
        return 0.0;
    }

    @Override
    public String detail() {
        return detail;
    }
}
