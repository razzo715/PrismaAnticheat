package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 1 - Mouse quantization.
 *
 * It is the most solid aim check, because it does not judge HOW the player rotates
 * but whether that rotation can physically be produced by a mouse.
 *
 * The heavy lifting is done by {@link SensitivityResolver}: it keeps alive only the
 * sensitivity values compatible with the player's whole history.
 * Here we just collect its verdict and turn it into violations.
 *
 * <h3>What it does NOT do</h3>
 * It does not touch players with non-quantized input (trackpad, controller, raw
 * input disabled). For them the very concept of a quantum does not exist and
 * any threshold would be a false positive generator. Those players
 * are covered by the statistical check, not by this one.
 *
 * <h3>The honest limitation</h3>
 * A cheat that is already active at login and never turns off never manages to
 * lock a sensitivity, so it ends up in the "non-quantized" category and
 * this check lets it through. The /prisma info command shows that state
 * precisely for this reason: a player who after half an hour still does not have a
 * locked sensitivity deserves a human look.
 */
public final class AimQuantizationCheck extends Check {

    /** 0.11: failed attempts seen OUTSIDE combat since the quantum was last locked. */
    private int idleFailures;

    /** 0.12.1 B: yaw movements judged in the current window, and those off the pitch's step. */
    private int yawMoves;
    private int yawOff;

    public AimQuantizationCheck(PlayerData data) {
        super(data, "Aim", "quantization");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }

        SensitivityResolver resolver = data.getSensitivity();

        if (resolver.isUnquantized()) {
            idleFailures = 0;
            return;
        }
        if (resolver.isLocked()) {
            idleFailures = 0;
        }
        // 0.11: the solver no longer gives up by itself (an aimbot keeps
        // being flagged). If the attempts fail even away from
        // combat, the mouse is really gone (controller, zoom
        // mod always on): that is not a killaura, which rotates only
        // while fighting. After idleFailures failed attempts outside
        // combat (since the last lock) the player becomes "non-quantized".
        if (data.isQuantizationBroken() && resolver.getRelearnFailures() > 0
                && !data.isInCombat((long) setting("combatWindow", 3000.0))) {
            if (++idleFailures >= (int) setting("idleFailures", 4.0)) {
                resolver.giveUp();
                idleFailures = 0;
                data.debug(dev.prisma.ac.gui.Lang.t("&7input cambiato fuori dal combattimento: check quantization spento", "&7input changed outside of combat: quantization check off"));
                return;
            }
        }
        // v4: by default only in combat. Outside combat the
        // zoom mods (Zoomify, Lunar, Feather) change the mouse
        // sensitivity while looking far away: the rotation is no longer a multiple
        // of the learned quantum and the check mistook it for an aimbot, with
        // cancelled hits and all. Nobody zooms during a fight.
        if (setting("combatOnly", 1.0) >= 0.5
                && !data.isInCombat((long) setting("combatWindow", 3000.0))) {
            return;
        }
        if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
            return;
        }

        if (resolver.isLocked()) {
            judgeYaw(update, resolver.getQuantum());
        }

        if (data.isQuantizationBroken()) {
            // Increasing weight: the first break can be a slider change,
            // the third in a row no longer is. (0.11: failed attempts no
            // longer have a limit, each one weighs 5 and triggers the flag)
            double weight = 1.0 + Math.min(resolver.getRelearnFailures(), 4);
            increaseBuffer(weight, setting("maxBuffer", 4.0),
                    "sens=" + (resolver.getPercent() < 0 ? "?" : (int) resolver.getPercent() + "%")
                            + " relearnFail=" + resolver.getRelearnFailures());
        } else if (resolver.isLocked()) {
            // Every rotation that confirms the locked sensitivity cleans up.
            decreaseBuffer(0.02);
        } else {
            // v10: also while relearning (before, the buffer stayed still)
            decreaseBuffer(0.005);
        }
    }

    /**
     * 0.12.1 B: the yaw on the pitch's grid. The vanilla mouse turns yaw and pitch by whole counts of the SAME step
     * (MouseHandler.turnPlayer: both deltas times the same sensitivity factor). The resolver learns the step from the
     * pitch; an assist that adds an unrounded turn only to the yaw (LiquidBounce Aimbot/AimAssist with Axis:
     * Horizontal, which sets the rotation directly) leaves the pitch on the grid and the yaw off it. On the bots
     * 44% of the yaw movements are off the step, on real recordings (clean and with a rounding killaura) none.
     * Movements of more than 60 steps are skipped (the step estimate's error grows with the count), and so is a yaw
     * so large that the float cannot tell a step apart.
     */
    private void judgeYaw(RotationUpdate update, double q) {
        double from = update.getFrom().getX();
        double to = update.getTo().getX();
        double delta = to - from;
        delta -= 360.0 * Math.rint(delta / 360.0); // a client that wraps its yaw jumps by 360: the turn is the rest
        double abs = Math.abs(delta);
        double magnitude = Math.max(Math.abs(from), Math.abs(to));
        if (abs < q * 0.5 || Math.round(abs / q) > 60
                || 64.0 * Math.ulp((float) Math.max(magnitude, 1.0)) > q * 0.2) {
            return;
        }
        yawMoves++;
        if (!SensitivityResolver.fitsQuantum(delta, magnitude, q)) {
            yawOff++;
        }
        if (yawMoves < (int) setting("yawWindow", 40.0)) {
            return;
        }
        if (yawOff >= yawMoves * setting("yawOffRatio", 0.25)) {
            increaseBuffer(setting("yawWeight", 2.0), setting("maxBuffer", 4.0),
                    dev.prisma.ac.gui.Lang.t("B: yaw fuori dal passo del mouse in ", "B: yaw off the mouse step in ")
                            + yawOff + "/" + yawMoves + dev.prisma.ac.gui.Lang.t(" movimenti (passo ", " movements (step ")
                            + MathUtil.round(q, 5) + dev.prisma.ac.gui.Lang.t(" dal pitch)", " from the pitch)"));
        }
        yawMoves = 0;
        yawOff = 0;
    }

    @Override
    public void onAttack() {
        SensitivityResolver resolver = data.getSensitivity();
        if (resolver.isLocked()) {
            data.debug(dev.prisma.ac.gui.Lang.t("&7sens bloccata: &f", "&7sens locked: &f") + (int) Math.round(resolver.getPercent()) + "%"
                    + dev.prisma.ac.gui.Lang.t(" &7quanto=&f", " &7quantum=&f") + MathUtil.round(resolver.getQuantum(), 6));
        } else if (resolver.isUnquantized()) {
            data.debug(dev.prisma.ac.gui.Lang.t("&7input non quantizzato (check quantization spento)", "&7unquantized input (quantization check off)"));
        } else {
            data.debug(dev.prisma.ac.gui.Lang.t("&7apprendimento sens: campioni &f", "&7sens learning: samples &f") + resolver.getSamples()
                    + dev.prisma.ac.gui.Lang.t(" &7residuo tol=&f", " &7residual tol=&f") + MathUtil.round(MathUtil.tolerance(45.0), 7));
        }
    }
}
