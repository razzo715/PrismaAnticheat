package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.prediction.Prediction;

/**
 * CHECK - Simulation (the offset between real movement and physics, in 3D).
 *
 * <h3>Grim's idea</h3>
 * In Grim the core is the SIMULATION: the client's physics is replayed and the
 * offset is measured between where the player could have arrived and where they
 * arrived. Fly, speed, step, lowhop: to the simulation they are all the same
 * thing. The response is not just an alert: it is the SETBACK.
 *
 * <h3>v4: why it flagged honest players, and what changed</h3>
 * <ol>
 *   <li><b>An exact-engine threshold on an approximate engine.</b> The threshold
 *       per tick was 0.01 blocks. Grim can afford it because it simulates
 *       exact collisions; PrismaAC's engine is an upper bound with
 *       ~2% known offset, and 0.01 is less than the offset of a sprint. Now the
 *       default threshold is 0.03 and only the part ABOVE the threshold is summed.</li>
 *   <li><b>The buffer never forgot.</b> +1 for every tick above the threshold, -0.02
 *       for every clean tick: a single dirty tick required 50 clean ticks
 *       to be forgiven, so one desync every two seconds was enough to make
 *       the buffer grow forever. Now the buffer only rises when the accumulated
 *       ADVANTAGE (in blocks) exceeds {@code maxAdvantage}, and it
 *       drains on every clean tick.</li>
 *   <li>The engine's own false positives (jitter, bunny hop, late world
 *       sample) are fixed at the source: see PredictionEngine.</li>
 * </ol>
 *
 * <h3>Setback</h3>
 * ON BY DEFAULT ({@code setback: 1}): on a flag the player is sent back to the last safe
 * position (see Mitigation; {@code mitigation.setback: false} turns setbacks off for every
 * check). {@code setback: 0} = alerts only.
 *
 * <h3>0.12.1: client teleports</h3>
 * An offset of {@code instantCancel} blocks (0.5) in a single packet
 * immediately cancels hits and block actions; from {@code instantSetback} (1.0) it
 * also sends the player back, on the first packet: see Mitigation.impossibleMove. Before,
 * a "forward, hit, back" (or a dodged splash) were two wrong packets
 * and the buffer stopped at 2 out of 2.
 */
public final class SimulationCheck extends Check {

    private double advantage;

    public SimulationCheck(PlayerData data) {
        super(data, "Movement", "simulation");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        Prediction prediction = data.getPrediction();
        if (prediction == null || !prediction.isPredictable()) {
            // Out of model: no judgment.
            advantage *= decay();
            decreaseBuffer(setting("reward", 0.01));
            return;
        }

        double horizontal = Math.max(0.0, prediction.getOffset());
        // The rise after damage is already judged cautiously by fly: here we
        // are just as cautious, so as not to setback on knockback.
        boolean damaged = data.recentlyDamaged();
        double up = damaged ? 0.0 : Math.max(0.0, prediction.getVerticalOffset());
        double down = damaged ? 0.0
                : Math.max(0.0, Math.max(prediction.getDownwardOffset(), prediction.getJumpDeficit()));
        double offset = Math.sqrt(horizontal * horizontal + up * up + down * down);
        if (prediction.isConfirmedByExactEngine()) {
            offset = 0.0; // redone to the thousandth by the exact engine, a clean tick
        }
        // 0.12.1: an impossible jump in ONE packet (client teleport) is corrected immediately, without
        // waiting for the buffer: there and back are two packets, and the flag only comes on the third.
        // With two or more pushes in the window (knockback and explosion together) the engine does not know the order
        // in which the client summed them: an honest player's offset reaches a whole push (bancoVelocity: up to 0.96
        // blocks, always with 2+ pushes). For the instant correction only the offset beyond their sum counts.
        double pushes = 0.0;
        java.util.List<dev.prisma.ac.data.PendingVelocity> active = data.getPendingVelocities().active();
        if (active.size() >= 2) {
            for (dev.prisma.ac.data.PendingVelocity v : active) {
                pushes += Math.sqrt(v.x * v.x + v.y * v.y + v.z * v.z);
            }
        }
        dev.prisma.ac.mitigation.Mitigation.impossibleMove(data, this::setting, offset - pushes, "simulation", true);

        double threshold = setting("threshold", 0.03);
        if (offset <= threshold) {
            advantage = Math.max(0.0, advantage * decay() - setting("advantageDecay", 0.002));
            decreaseBuffer(setting("reward", 0.01));
            return;
        }

        double excess = offset - threshold;
        advantage = Math.min(advantage + excess, setting("maxCeiling", 4.0));
        String what = horizontal >= Math.max(up, down) ? dev.prisma.ac.gui.Lang.t("orizzontale", "horizontal")
                : (up >= down ? dev.prisma.ac.gui.Lang.t("salita", "rising") : dev.prisma.ac.gui.Lang.t("discesa", "falling"));
        String info = "offset=" + String.format(java.util.Locale.ROOT, "%.4f", offset)
                + " (" + what + dev.prisma.ac.gui.Lang.t(") vantaggio=", ") advantage=") + String.format(java.util.Locale.ROOT, "%.3f", advantage);

        boolean immediate = offset >= setting("immediateSetback", 0.5);
        if (advantage >= setting("maxAdvantage", 0.6) || immediate) {
            // 0.12.1: the setback (setback: 1) is done by Mitigation on every flag, for all the movement checks
            increaseBuffer(1.0, setting("maxBuffer", 2.0), info);
            advantage = 0.0;
        } else {
            data.debug("&7simulation " + info);
        }
    }

    /** 0.12.1: a multiplier, at most 1: above 1 the advantage grew on its own on clean ticks. */
    private double decay() {
        return Math.max(0.0, Math.min(1.0, setting("decay", 0.98)));
    }
}
