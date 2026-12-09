package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.ml.rnn.RnnModel;
import dev.prisma.ac.ml.rnn.RnnService;

/**
 * CHECK 12 - MX neural network (v10).
 *
 * Uses the already-trained recurrent network of MX Anticheat 5.4 (see
 * {@link RnnModel}): unlike the "model" check, which starts disabled until
 * you train a model on your own players, this one works right away.
 *
 * <h3>How MX uses it, and the stricter settings</h3>
 * MX collects 150 rotations in the 3 seconds after a hit, passes the window
 * to the network and flags from 0.6 up. The defaults here do the same
 * (speedNorm 0, threshold 0.6, standalone 1), except that three windows in a row
 * must be above it (history 3, needed 3): one or two unlucky windows are not a flag. Tested on
 * simulated rotations, used this way the network mostly flags whoever turns
 * FAST: a human aiming 2-3 times faster exceeds the threshold in 44-49% of the
 * windows, more than many aimbots. Three settings make it stricter:
 * <ol>
 *   <li><b>speed normalization</b> ({@code speedNorm}): before passing the
 *       window to the network it is brought back to a fixed mean speed.
 *       The shape of the movements stays identical, the scale disappears.
 *       Human: from 9-49% of the windows to 1-4%, at any speed;</li>
 *   <li><b>model threshold</b> (0.911, the one chosen by MX's training)
 *       with {@code threshold} 0, instead of 0.6;</li>
 *   <li><b>3 suspicious windows out of the last 5</b> ({@code history} 5,
 *       {@code needed} 3), not one: one unlucky
 *       window is not enough. On 300 simulated humans (20 windows each,
 *       12 hours of combat) no flags; aimbots caught between 17% and 97%
 *       depending on the type.</li>
 * </ol>
 * It does not catch "humanized" random-interpolation aimbots: for those there
 * are the "target" and "smoothing" checks.
 *
 * By default it only flags ({@code punishable: 0}): it is a network trained
 * on another server; before letting it punish, watch how it behaves on yours.
 */
public final class AimRnnCheck extends Check {

    private double[] yaw = new double[150];
    private double[] pitch = new double[150];
    private int size;

    private final double[] history = new double[8];
    private int historyCount;
    private int historyNext;

    public AimRnnCheck(PlayerData data) {
        super(data, "Aim", "rnn");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        // The network learned on the rotations of the 3 s after a hit.
        if (!data.isInCombat((long) setting("combatWindow", 3000.0))) {
            size = 0;
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            size = 0; // a window must not span a teleport or cinematic mode
            return;
        }
        RnnModel model = RnnService.model();
        if (model == null) {
            return;
        }
        int length = (int) Math.max(40, Math.min(600, setting("window", 150.0)));
        if (yaw.length != length) {
            yaw = new double[length];
            pitch = new double[length];
            size = 0;
        }
        yaw[size] = update.getDeltaYaw();
        pitch[size] = update.getDeltaPitch();
        if (++size < length) {
            return;
        }
        size = 0;
        double[] y = yaw.clone();
        double[] p = pitch.clone();
        if (!RnnModel.normalize(y, p, setting("speedNorm", 0.0))) {
            return;
        }
        RnnService.submit(() -> judge(model, model.probability(y, p)));
    }

    /** Bench only: receives the probability of every window. Stays null in production. */
    public static volatile java.util.function.DoubleConsumer testProbabilities;

    /** From the neural network thread: an evaluated window. */
    synchronized void judge(RnnModel model, double probability) {
        java.util.function.DoubleConsumer probe = testProbabilities;
        if (probe != null) {
            probe.accept(probability);
        }
        dev.prisma.ac.platform.Platform platform = dev.prisma.ac.platform.Platform.get();
        if (platform != null && !platform.isRunning()) {
            return; // window finished after the plugin was disabled
        }
        double custom = setting("threshold", 0.6);
        double threshold = custom > 0.0 ? custom : model.getThreshold();
        int keep = (int) Math.max(1, Math.min(history.length, setting("history", 3.0)));
        int needed = (int) Math.max(1, Math.min(keep, setting("needed", 3.0)));

        history[historyNext] = probability;
        historyNext = (historyNext + 1) % history.length;
        historyCount = Math.min(historyCount + 1, history.length);

        int over = 0;
        int seen = Math.min(keep, historyCount);
        for (int i = 1; i <= seen; i++) {
            double h = history[(historyNext - i + history.length) % history.length];
            if (h > threshold) {
                over++;
            }
        }
        data.debug("&7rnn p=" + MathUtil.round(probability, 3) + dev.prisma.ac.gui.Lang.t(" sopra soglia ", " above threshold ") + over + "/" + seen);
        if (over >= needed) {
            // standalone 0: second opinion. On the killaura bench (opponent
            // strafing) the network gives humans the same values as the auras:
            // 20-65% of the windows above threshold for everyone, max 0.96, and
            // no rule (threshold, k windows out of n) separates the two. On its own
            // it flagged 7-43% of human sessions. With standalone 0 it flags only
            // if another aim or aura check has flagged recently. The history stays: if
            // the other check comes later, the next window counts.
            boolean standalone = setting("standalone", 1.0) >= 0.5;
            long since = dev.prisma.ac.util.Clock.millis() - data.getLastAimFlag();
            if (!standalone && (data.getLastAimFlag() == 0L || since > (long) setting("corroborateMs", 60000.0))) {
                data.debug("&7rnn: " + over + "/" + seen + dev.prisma.ac.gui.Lang.t(" sopra soglia, ma nessun altro check di mira: non segnala", " above threshold, but no other aim check: not flagging"));
                return;
            }
            historyCount = 0; // the next flag needs new evidence
            fail("p=" + MathUtil.round(probability, 3) + " " + over + "/" + seen
                    + dev.prisma.ac.gui.Lang.t(" finestre sopra ", " windows above ") + MathUtil.round(threshold, 3) + dev.prisma.ac.gui.Lang.t(" (rete MX)", " (MX network)"));
        }
    }
}
