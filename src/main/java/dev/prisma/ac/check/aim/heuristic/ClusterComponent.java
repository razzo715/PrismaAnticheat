package dev.prisma.ac.check.aim.heuristic;

import dev.prisma.ac.math.MathUtil;

import java.util.List;

/**
 * COMPONENT 1 - Movements clustered around a value.
 *
 * Ported from MX (AimBasicCheck, the variables robotizedAmount /
 * aggressiveAim / machineKnownMovement / constantRotations): how many
 * movements in the window are close to the FIRST one. Counting does not get
 * diluted: if the bot keeps a constant speed for part of the window, those
 * movements stay identical anyway.
 *
 * <h3>0.12: MX's thresholds again</h3>
 * Up to 0.11, 4 "very close" movements out of 10 were enough (MX wants
 * more than 7), and 8 "in the same zone" at any sensitivity (MX: more than 8,
 * and only above 65%). Someone chasing a strafing opponent turns at the same
 * speed for a few ticks in a row: on the killaura bench 5-25% of the human
 * sessions ended up flagged, always because of this component. Now the
 * rules are MX's, with its weights (scaled to the buffer):
 * <pre>
 *                          close to first         count    sensitivity   weight
 *   sync        (MX 125)   within 2,   above 2.5  > 8      > 65%          2.8
 *   aim         (MX 100)   within 0.99, above 4   > 7      > 65%          2.3
 *                                                 > 8      <= 65%
 *   constant    (MX  65)   within 0.02, above 3   > 3      > 65%          1.5
 *                                                 > 6      <= 65%
 *   aggressive  (MX  50)   within 2,   above 3    > 8      > 65%          1.1
 * </pre>
 * Distances are still normalized to the 100% resolution (v10, see
 * AimHeuristicCheck).
 */
public final class ClusterComponent implements HeuristicComponent {

    private String detail = "";
    /** Sensitivity in percent (0-200), -1 if unknown: set by the container. */
    private double sensitivity = -1.0;

    /** Bench only: {sync, aggressive, aim, constant, above 65%} of each window. */
    public static volatile java.util.function.Consumer<int[]> testCounts;

    public void setSensitivity(double percent) {
        this.sensitivity = percent;
    }

    @Override
    public String name() {
        return "cluster";
    }

    @Override
    public double evaluate(List<Double> window) {
        double reference = window.get(0);

        int sync = 0;
        int aggressive = 0;
        int aim = 0;
        int constant = 0;

        for (double value : window) {
            double distance = Math.abs(value - reference);
            if (distance < 2.0 && value > 2.5) {
                sync++;
            }
            if (distance < 2.0 && value > 3.0) {
                aggressive++;
            }
            if (distance < 0.99 && value > 4.0) {
                aim++;
            }
            if (distance < 0.02 && value > 3.0) {
                constant++;
            }
        }

        // MX: calculateSensitivity() > 65 (unknown = -1: strict rules)
        boolean high = sensitivity > 65.0;
        java.util.function.Consumer<int[]> probe = testCounts;
        if (probe != null) {
            probe.accept(new int[]{sync, aggressive, aim, constant, high ? 1 : 0});
        }
        // On the bench (flagged windows, humans / aimbot):
        //   sync > 8        1.7-4.4% / 10-25%   <- someone chasing a strafing player
        //   aggressive > 8  0.6-1.4% /  6-15%   <- same
        //   aim > 7         0-0.05%  /  1-8%
        //   aim > 8         0        / 0.6-6.5%
        //   constant > 3    0-0.15%  / 0.1-3.8%
        // sync and aggressive alone are no longer used: they remain only in the
        // details. What counts are the rules a human never triggers.
        double weight = 0.0;
        StringBuilder why = new StringBuilder();
        if (aim > 8) {
            weight += 3.0;
            why.append("aim ");
        } else if (aim > 7) {
            weight += 2.0;
            why.append("aim ");
        }
        if (constant > (high ? 3 : 6)) {
            weight += 1.5;
            why.append("constant ");
        }
        if (weight > 0.0) {
            this.detail = why.toString().trim() + " sync=" + sync + " aim=" + aim + " const=" + constant
                    + " ref=" + MathUtil.round(reference, 2);
        }
        return weight;
    }

    @Override
    public String detail() {
        return detail;
    }

    @Override
    public boolean scaledToQuantum() {
        return true;
    }
}
