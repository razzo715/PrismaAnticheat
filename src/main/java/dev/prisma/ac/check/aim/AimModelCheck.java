package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.ml.AimModel;
import dev.prisma.ac.ml.FeatureExtractor;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * CHECK 9 - Trained model.
 *
 * Collects windows of 40 rotations in combat, extracts ten
 * features from them and passes them to the model. If the model has not been loaded
 * the check does nothing: better off than guessing.
 *
 * It does not replace the other checks, it complements them. Checks 1 to 8 look for precise
 * signatures that we know how to describe in words. This one looks for what is left:
 * combinations of features that, on your data, separate cheaters from
 * honest players even if nobody can explain why.
 *
 * <h3>How the blocks add up</h3>
 * The check used to count the blocks above a threshold (+1 above, -1 below, a flag above 4). A block at
 * p = 0.51 weighed like one at 0.99, and the threshold came from a percentile of the training data. Now
 * each block brings its evidence and the check adds it up, a CUSUM (the repeated form of Wald's SPRT):
 * <pre>
 *   llr = log(p / (1 - p))                      the logit of the block: model.yml is calibrated by
 *                                               tools/train_model.py, so this is already the log of
 *                                               P(block | cheat) / P(block | honest)
 *   S   = max(0, S * 0.5^(dt / halfLife) + clip(llr, -maxBlock, +maxBlock))
 *   flag when S >= h, then S = 0
 *   h   = ln(1800 * falseFlagHours) * sensitivity
 * </pre>
 * <ul>
 *   <li>A block near p = 0.5 has llr near 0 and moves nothing. An honest block has a negative llr and pulls
 *       S down. One odd block weighs at most maxBlock, far below h, so it never flags on its own: it takes
 *       several suspicious blocks close together.</li>
 *   <li>Where h comes from. Lorden's bound for CUSUM: on honest blocks with a calibrated llr, the average
 *       number of blocks between two false flags is at least e^h. At 20 rotations a second a block of 40
 *       lasts at least 2 seconds, so an hour of combat has at most 1800 blocks, and e^h = 1800 *
 *       falseFlagHours blocks are at least falseFlagHours hours of combat. The decay only lowers S, so it
 *       keeps the bound. Clipping the negative llr at -maxBlock leaves S a little higher than the pure sum,
 *       and the calibration is only as good as the data, so the bound is an estimate: train_model.py
 *       measures the real false flags on honest recordings held out from the training.</li>
 *   <li>The decay (half-life halfLife seconds) makes the evidence of a fight long ago fade, so it does not
 *       add up with a short streak much later.</li>
 *   <li>The global sensitivity multiplies h, as it multiplies the buffers of the other checks.</li>
 * </ul>
 * Blocks only in combat (combatWindow): the model was trained on fights. Leaving combat empties the block
 * being filled; S stays and fades with time. Blocks of 40 one after the other: overlapping blocks (step 20)
 * were measured and did not catch more cheats on the recordings, so they are not used.
 */
public final class AimModelCheck extends Check {

    /** Only for the bench: the model used when the plugin is not there. In production it stays null. */
    public static volatile AimModel testModel;

    /**
     * Only for the bench: each judged block as {ten features, llr, S before the reset, 1 if it flagged else 0}.
     * In production it stays null.
     */
    public static volatile Consumer<double[]> testBlocks;

    /** 20 rotations a second, 40 per block: at most 1800 blocks in an hour of combat. */
    private static final double BLOCKS_PER_HOUR = 1800.0;

    private final List<Double> window = new ArrayList<>(FeatureExtractor.WINDOW);
    private double sum;
    private long lastBlockMs = Long.MIN_VALUE;

    public AimModelCheck(PlayerData data) {
        super(data, "Aim", "model");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }

        Platform platform = Platform.get();
        AimModel model = platform != null ? platform.aimModel() : testModel;
        if (model == null || !model.isLoaded()) {
            return;
        }

        if (!data.isInCombat((long) setting("combatWindow", 3000.0))) {
            window.clear();
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        double deltaYaw = update.getDeltaYaw();
        double deltaPitch = update.getDeltaPitch();
        double magnitude = Math.sqrt(deltaYaw * deltaYaw + deltaPitch * deltaPitch);

        if (magnitude < 0.05 || magnitude > 60.0) {
            return;
        }

        window.add(magnitude);
        if (window.size() < FeatureExtractor.WINDOW) {
            return;
        }

        double[] features = FeatureExtractor.extract(window);
        window.clear();
        judge(model, features, platform);
    }

    private void judge(AimModel model, double[] features, Platform platform) {
        double llr = model.logit(features);
        double cap = setting("maxBlock", 3.0);
        long now = Clock.millis();
        if (lastBlockMs != Long.MIN_VALUE) {
            sum *= Math.pow(0.5, (now - lastBlockMs) / (setting("halfLife", 30.0) * 1000.0));
        }
        lastBlockMs = now;
        sum = Math.max(0.0, sum + Math.max(-cap, Math.min(cap, llr)));

        double sensitivity = platform == null ? 1.0 : platform.settings().getSensitivityFactor(getName());
        double h = Math.log(BLOCKS_PER_HOUR * setting("falseFlagHours", 100.0)) * sensitivity;
        double reached = sum;
        boolean flag = sum >= h;
        String info = "S=" + MathUtil.round(reached, 2) + "/" + MathUtil.round(h, 2)
                + " llr=" + MathUtil.round(llr, 2) + " " + model.explain(features);
        data.debug("&7model " + info);
        if (flag) {
            sum = 0.0;
            fail(info);
        }

        Consumer<double[]> blocks = testBlocks;
        if (blocks != null) {
            double[] row = java.util.Arrays.copyOf(features, features.length + 3);
            row[features.length] = llr;
            row[features.length + 1] = reached;
            row[features.length + 2] = flag ? 1.0 : 0.0;
            blocks.accept(row);
        }
    }
}
