package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.ExactEngine;

/**
 * CHECK - riptidephysics: the exact engine on the ticks of a Riptide launch.
 *
 * Before, every tick the server saw as riptiding was skipped by the exact engine ("trident"). With this check on,
 * the engine replays the launch itself: the push of the trident's Riptide along the view, the 1.2 step on the
 * ground, the spin pose and the bounce off a living entity. The ticks it judges that way are marked
 * {@link ExactEngine.Result#riptide} and are judged here, not by {@link PhysicsCheck}, which stays as it was. The
 * offset beyond {@code tolerance} is summed in blocks, as in physics. The push happens once per launch: an offense
 * on the release tick of a launch the engine is sure of adds {@code launchWeight} to the buffer (3 = the first is
 * enough), the other ticks add 1.
 *
 * In doubt the launch stays out of the model (never a flag): rain on an uncertain column, a push not yet seen on
 * this server (datapack), a trident about to break, a hand changed during the use, clients between 1.21.2 and
 * 1.21.10, elytra, passengers.
 *
 * Off ({@code enabled: false}): the engine skips those ticks exactly as before. New: alerts 0, punishable 0 and no
 * correction by default.
 */
public final class RiptidePhysicsCheck extends Check {

    private double advantage;

    public RiptidePhysicsCheck(PlayerData data) {
        super(data, "Movement", "riptidephysics");
    }

    /** the exact engine models the launch for this player now (off = the "trident" skip of before). */
    public boolean modelOn() {
        return isEnabled();
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        ExactEngine.Result r = data.getExactEngine().getLast();
        boolean pushWindow = setting("ignoreAfterDamage", 1.0) >= 0.5 && !data.getPendingVelocities().active().isEmpty();
        if (r == null || !r.judged || !r.riptide || pushWindow) {
            advantage *= decay();
            decreaseBuffer(setting("reward", 0.01));
            return;
        }
        double tolerance = setting("tolerance", 0.003);
        double counted = PhysicsCheck.countedOffset(r, setting("shorterWeight", 0.0));
        if (counted <= tolerance) {
            advantage = Math.max(0.0, advantage * decay() - setting("advantageDecay", 0.002));
            decreaseBuffer(setting("reward", 0.01));
            return;
        }
        advantage = Math.min(advantage + (counted - tolerance), setting("maxCeiling", 4.0));
        String what = r.horizontal >= Math.abs(r.vertical) ? dev.prisma.ac.gui.Lang.t("orizzontale", "horizontal")
                : (r.vertical > 0.0 ? dev.prisma.ac.gui.Lang.t("salita", "rise") : dev.prisma.ac.gui.Lang.t("discesa", "descent"));
        String info = dev.prisma.ac.gui.Lang.t("tridente ", "trident ")
                + "scarto=" + String.format(java.util.Locale.ROOT, "%.4f", r.offset)
                + (counted < r.offset - 1.0e-4
                ? dev.prisma.ac.gui.Lang.t(" contato=", " counted=") + String.format(java.util.Locale.ROOT, "%.4f", counted)
                : "")
                + " (" + what
                + dev.prisma.ac.gui.Lang.t(") vantaggio=", ") advantage=") + String.format(java.util.Locale.ROOT, "%.3f", advantage)
                + " " + r.variant
                + (r.riptideLaunch ? dev.prisma.ac.gui.Lang.t(" (lancio)", " (launch)") : "");
        if (advantage >= setting("maxAdvantage", 0.3) || counted >= setting("immediate", 0.5)) {
            // one offense per launch is the whole cheat (an inflated or turned push): it weighs more
            double weight = r.riptideLaunch ? setting("launchWeight", 3.0) : 1.0;
            increaseBuffer(weight, setting("maxBuffer", 2.0), info);
            if (setting("trace", 1.0) >= 0.5) {
                dev.prisma.ac.log.PhysicsTrace.write(data, info);
            }
            advantage = 0.0;
        } else {
            data.debug("&7riptidephysics " + info);
        }
    }

    /** A multiplier, at most 1: above 1 the advantage would grow by itself on clean ticks. */
    private double decay() {
        return Math.max(0.0, Math.min(1.0, setting("decay", 0.98)));
    }
}
