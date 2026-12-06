package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.EvictingList;
import dev.prisma.ac.math.MathUtil;

import java.util.List;

/**
 * CHECK 2 - Statistical pattern analysis.
 *
 * The quantization check catches cheats that write computed rotations.
 * This one catches the others: those that respect the quantum ("GCD-aware"
 * cheats, which round to the right multiple) but stay too regular for a hand.
 *
 * It is also the only net left for players with non-quantized input, where
 * check 1 is necessarily off: for them we raise the bar here.
 *
 * Two signals over a window of 20 rotations in combat:
 *
 *  1) COEFFICIENT OF VARIATION TOO LOW
 *     A human chasing a target accelerates, decelerates, corrects: the
 *     angular speed oscillates a lot. A constant-speed aimbot does not.
 *     We divide the standard deviation by the mean, so the threshold works
 *     both for small movements and for large ones.
 *
 *  2) TOO MANY EXACT DUPLICATES
 *     Repeating the same delta to the hundredth of a degree, dozens of times,
 *     with a real mouse is nearly impossible.
 */
public final class AimPatternCheck extends Check {

    private static final int WINDOW = 20;

    private final EvictingList<Double> pitchSamples = new EvictingList<>(WINDOW);
    private final EvictingList<Double> yawSamples = new EvictingList<>(WINDOW);

    public AimPatternCheck(PlayerData data) {
        super(data, "Aim", "pattern");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        if (isOutOfScope(3000.0)) {
            pitchSamples.clear();
            yawSamples.clear();
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        double deltaPitch = Math.abs(update.getDeltaPitch());
        double deltaYaw = Math.abs(update.getDeltaYaw());

        // Below this threshold it is just noise, above it is an abrupt recentering:
        // in both cases the statistics say nothing useful.
        if (deltaPitch < 0.05 || deltaYaw < 0.05 || deltaPitch > 30.0 || deltaYaw > 30.0) {
            return;
        }


        pitchSamples.add(deltaPitch);
        yawSamples.add(deltaYaw);

        if (!pitchSamples.isFull()) {
            return;
        }

        List<Double> pitch = pitchSamples.asList();
        List<Double> yaw = yawSamples.asList();

        double average = MathUtil.average(pitch);
        double deviation = MathUtil.standardDeviation(pitch);
        double coefficient = average > 0.0 ? deviation / average : 1.0;
        // v4: duplicates count only among movements of MANY mouse
        // steps. With a large quantum (high sensitivity, low-DPI mouse)
        // movements of 1-3 steps naturally repeat identically: at 200%
        // two steps are always 2.4 degrees. Before, this was a false positive for
        // anyone playing with high sensitivity.
        double quantum = data.getSensitivity().isLocked() ? data.getSensitivity().getQuantum() : 0.0;
        // 0.12.1: the config key is cvMinCounts (minCounts was read, which the config does not have: the value
        // from the config never applied). Default 8, what the bench has always measured.
        double minMove = quantum * setting("cvMinCounts", setting("minCounts", 8.0));
        int duplicates = MathUtil.duplicates(filterAbove(pitch, minMove))
                + MathUtil.duplicates(filterAbove(yaw, minMove));

        // If check 1 is off because of non-quantized input, here we tighten:
        // it is the only net left for that player.
        double multiplier = data.getSensitivity().isUnquantized()
                ? setting("unquantizedMultiplier", 1.6)
                : 1.0;

        // A window of pitch steps of a few mouse counts says nothing about the hand: at high sensitivity (quantum
        // near half a degree) small corrections ARE one count each, so twenty identical steps give cv = 0, and with
        // steps of 2-4 counts the rounding alone keeps the variation under 0.40. The coefficient is judged only when
        // the average step is at least cvMinCounts counts, the same floor as the duplicates.
        // fallback = config.yml's value: the benches do not read config.yml and used to test 0.08, a
        // threshold no server runs
        boolean tooConsistent = coefficient < setting("minCoefficient", 0.40) * multiplier
                && average > Math.max(0.1, minMove);
        boolean tooManyDuplicates = duplicates >= setting("maxDuplicates", 22.0) / multiplier;

        if (tooConsistent || tooManyDuplicates) {
            increaseBuffer(1.0, setting("maxBuffer", 5.0),
                    "cv=" + MathUtil.round(coefficient, 4)
                            + " dup=" + duplicates
                            + " avg=" + MathUtil.round(average, 3));
        } else {
            decreaseBuffer(1.0);
        }

        pitchSamples.clear();
        yawSamples.clear();
    }

    private static List<Double> filterAbove(List<Double> values, double min) {
        if (min <= 0.0) {
            return values;
        }
        List<Double> out = new java.util.ArrayList<>(values.size());
        for (double v : values) {
            if (v >= min) {
                out.add(v);
            }
        }
        return out;
    }
}
