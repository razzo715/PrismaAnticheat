package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.aim.heuristic.ClusterComponent;
import dev.prisma.ac.check.aim.heuristic.HeuristicComponent;
import dev.prisma.ac.check.aim.heuristic.RandomizerComponent;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;

import java.util.ArrayList;
import java.util.List;

/**
 * CHECK 10 - Component-based heuristics.
 *
 * Same structure as AimHeuristicCheck in MX: a container collects the
 * rotation window once and passes it to all the components.
 *
 * The advantage is not aesthetic. Each component looks at the same ten
 * movements from a different angle and returns a weight; the container sums
 * them. That way two weak, independent suspicions in the same window
 * count more than two weak suspicions scattered over different moments, which is
 * exactly the behavior you want: the cheat leaves several traces
 * at the same time, the unlucky player does not.
 *
 * The two current components are complementary by construction:
 * <ul>
 *   <li><b>cluster</b> catches whoever keeps a constant speed, even only for
 *       part of the window (where the "pattern" check gets diluted);</li>
 *   <li><b>randomizer</b> catches whoever adds jitter on purpose so as not to look
 *       constant, and is blind to the perfectly regular bot.</li>
 * </ul>
 * To add a third one, just implement HeuristicComponent and put it
 * in the list below.
 */
public final class AimHeuristicCheck extends Check {

    private static final int WINDOW = 10;

    private final ClusterComponent cluster = new ClusterComponent();
    private final List<HeuristicComponent> components = List.of(
            cluster,
            new RandomizerComponent()
    );

    private final List<Double> window = new ArrayList<>(WINDOW);
    private final List<Double> scaledWindow = new ArrayList<>(WINDOW);
    private double windowQuantum;

    public AimHeuristicCheck(PlayerData data) {
        super(data, "Aim", "heuristic");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (isOutOfScope(3000.0)) {
            window.clear();
            scaledWindow.clear();
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        double magnitude = Math.abs(update.getDeltaYaw());
        // Below half a degree it is noise, above 40 it is an abrupt recentering:
        // in neither case do the heuristics say anything useful.
        if (magnitude < 0.5 || magnitude > 40.0) {
            return;
        }
        // v4: with a large quantum (high sensitivity or a low-DPI mouse) the
        // movements of a few mouse "steps" repeat identically by
        // nature: 2 steps at 200% are always 2.4 degrees. The cluster mistook
        // them for a bot. Only movements of many steps are considered.
        double quantum = data.getSensitivity().isLocked() ? data.getSensitivity().getQuantum() : 0.0;
        if (quantum > 0.0 && magnitude < quantum * setting("minCounts", 12.0)) {
            return;
        }

        // v10: the component thresholds are in degrees and were tuned at
        // 100% sensitivity (quantum 0.15). With a larger quantum the hand
        // has less resolution: 0.99 degrees at quantum 0.3 is just 3 steps,
        // and a human's wide movements necessarily fell "close". Since
        // v10 the sensitivity is locked in for everyone (not only at 0/100/200%) and
        // the simulated human at high sensitivity ended up flagged in 12-25%
        // of cases. Movements are brought back to the 100% resolution.
        // Only the cluster (distances between movements); the randomizer looks at the
        // raw differences. If the quantum changes mid-window, it starts over.
        // (the quantum is continuously refined by a few millionths: only
        // a real change, above 1%, counts)
        if (Math.abs(quantum - windowQuantum) > 0.01 * Math.max(quantum, windowQuantum)) {
            window.clear();
            scaledWindow.clear();
            windowQuantum = quantum;
        }
        double scale = quantum > 0.15 ? 0.15 / quantum : 1.0;
        window.add(magnitude);
        scaledWindow.add(magnitude * scale);
        if (window.size() < WINDOW) {
            return;
        }

        double total = 0.0;
        StringBuilder reasons = new StringBuilder();
        // 0.12: the cluster thresholds change above 65%, as in MX
        cluster.setSensitivity(data.getSensitivity().isLocked() ? data.getSensitivity().getPercent() : -1.0);

        double clusterWeight = 0.0;
        double randomizerWeight = 0.0;
        for (HeuristicComponent component : components) {
            double weight = component.evaluate(component.scaledToQuantum() ? scaledWindow : window);
            if (weight > 0.0) {
                if (component == cluster) {
                    clusterWeight = weight;
                } else {
                    randomizerWeight = weight;
                }
                reasons.append(component.name()).append('(').append(component.detail()).append(") ");
            }
        }
        // 0.12: the randomizer alone does not discriminate enough (bench: it fires
        // in 12% of a human's windows and in 22% of the "random" aimbot's);
        // it only counts as reinforcement, at half weight, if in the same window
        // the cluster fires too.
        total = clusterWeight > 0.0 ? clusterWeight + 0.5 * randomizerWeight : 0.0;
        window.clear();
        scaledWindow.clear();

        // 0.12: long memory as in MX (localVl_fade 5 out of 400 per window):
        // several suspicious windows over time are needed, not a burst. Before,
        // every clean window removed 1.5 and 3-4 "close" windows
        // in a row were enough, which even someone chasing a strafing player does.
        if (total > 0.0) {
            increaseBuffer(total, setting("maxBuffer", 9.0), reasons.toString().trim());
        }
        decreaseBuffer(setting("decay", 0.1));
    }
}
