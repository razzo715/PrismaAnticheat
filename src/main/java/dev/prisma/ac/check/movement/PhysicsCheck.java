package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.ExactEngine;

/**
 * CHECK - Physics (0.12.1): movement replayed tick by tick, on Grim's model.
 *
 * The other movement checks compare movement against a MAXIMUM: whoever stays just below passes (a 3% speed, a
 * glide that falls a bit slower, a strafe that turns momentum without accelerating). This one reads the exact
 * engine ({@link ExactEngine}): the position the client SHOULD have had, with its keys and the world around it,
 * versus the one it sent. The offset beyond {@code tolerance} is summed in blocks (like simulation): an isolated
 * spike drains by itself, a small but constant advantage accumulates.
 *
 * Phase 1: ground and air, with the real collisions of every block. Water, ladders, cobwebs, slime, beds,
 * vehicles, elytra and flight stay with the old engine (here the tick is not judged). Only 1.21.2+ clients (the
 * keys are needed). Does not punish by default: watch it with /prisma fisica on the real server before trusting it.
 *
 * <h3>0.12.1</h3>
 * {@code ignoreAfterDamage} stays silent only while a server knockback is within its transaction window (before:
 * 1.5 s after every damage, and in PvP hits arrive every half second: in combat it never judged).
 * {@code setback: 1} (off by default) sets the player back like Grim: on every flag and on every tick with an
 * offset beyond {@code setbackOffset}. To be turned on after seeing /prisma fisica clean on honest players.
 */
public final class PhysicsCheck extends Check {

    private double advantage;

    public PhysicsCheck(PlayerData data) {
        super(data, "Movement", "physics");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        ExactEngine.Result r = data.getExactEngine().getLast();
        boolean pushWindow = setting("ignoreAfterDamage", 1.0) >= 0.5 && !data.getPendingVelocities().active().isEmpty();
        // a tick of a Riptide launch is judged by riptidephysics (before, the engine skipped it)
        if (r == null || !r.judged || r.riptide || pushWindow) {
            advantage *= decay();
            decreaseBuffer(setting("reward", 0.01));
            return;
        }
        double tolerance = setting("tolerance", 0.003);
        // 0.12.1: only the error that is an advantage (farther or sideways; stopping short counts shorterWeight)
        double counted = countedOffset(r, setting("shorterWeight", 0.0));
        if (counted <= tolerance) {
            advantage = Math.max(0.0, advantage * decay() - setting("advantageDecay", 0.002));
            decreaseBuffer(setting("reward", 0.01));
            return;
        }
        // 0.12.1: an impossible jump in ONE packet is corrected immediately (Mitigation.impossibleMove). By
        // default off here (instantCancel/instantSetback 0, like setback): simulation does it
        dev.prisma.ac.mitigation.Mitigation.impossibleMove(data, this::setting, counted, "physics", false);
        boolean setbackOn = setting("setback", 0.0) >= 0.5;
        advantage = Math.min(advantage + (counted - tolerance), setting("maxCeiling", 4.0));
        String what = r.horizontal >= Math.abs(r.vertical) ? dev.prisma.ac.gui.Lang.t("orizzontale", "horizontal") : (r.vertical > 0.0 ? dev.prisma.ac.gui.Lang.t("salita", "rise") : dev.prisma.ac.gui.Lang.t("discesa", "descent"));
        String info = "scarto=" + String.format(java.util.Locale.ROOT, "%.4f", r.offset)
                + (counted < r.offset - 1.0e-4
                ? dev.prisma.ac.gui.Lang.t(" contato=", " counted=") + String.format(java.util.Locale.ROOT, "%.4f", counted)
                : "")
                + " (" + what
                + dev.prisma.ac.gui.Lang.t(") vantaggio=", ") advantage=") + String.format(java.util.Locale.ROOT, "%.3f", advantage)
                // 0.12.1: to understand flags after a knockback (jump reset)
                + (r.sincePush <= 20 ? dev.prisma.ac.gui.Lang.t(" spinta ", " push ") + r.sincePush + dev.prisma.ac.gui.Lang.t(" tick fa", " tick ago") : "")
                // 0.12.1: an unpredicted jump says why (key, ground, wait, resync)
                + (r.jumpHint != null ? " (" + r.jumpHint + ")" : "");
        if (advantage >= setting("maxAdvantage", 0.3) || counted >= setting("immediate", 0.5)) {
            // the flag's setback is done by Mitigation (with setback: 1)
            increaseBuffer(1.0, setting("maxBuffer", 2.0), info);
            if (setting("trace", 1.0) >= 0.5) {
                // the movements that led here, to understand the alert afterwards
                dev.prisma.ac.log.PhysicsTrace.write(data, info);
            }
            advantage = 0.0;
        } else {
            data.debug("&7physics " + info + " &8" + r.variant);
            if (setbackOn && counted >= setting("setbackOffset", 0.1)
                    && dev.prisma.ac.mitigation.Mitigation.allowed(this::setting)) {
                dev.prisma.ac.mitigation.Mitigation.setback(data);
            }
        }
    }

    /**
     * 0.12.1: the part of the offset that is an advantage. The error is split along the predicted horizontal
     * displacement: a player who stops SHORT of it (between standing still and the predicted point) was held back
     * by something the model does not know (an entity, a ghost block, a slowdown the client saw first) and gains
     * nothing, so that part counts {@code shorterWeight} (0 by default, 1 = as before). Going farther, sideways or
     * backwards past the start counts in full, and so does the vertical error (falling faster is an advantage too).
     */
    static double countedOffset(dev.prisma.ac.physics.ExactEngine.Result r, double shorterWeight) {
        if (shorterWeight >= 1.0) {
            return r.offset;
        }
        return countedOffset(r.errX, r.errZ, r.vertical, r.predX, r.predZ, shorterWeight);
    }

    /** The same, from the components (blocks); public for the bench. */
    public static double countedOffset(double errX, double errZ, double vertical, double predX, double predZ,
                                       double shorterWeight) {
        double w = Math.max(0.0, Math.min(1.0, shorterWeight));
        double len = Math.hypot(predX, predZ);
        double h2;
        if (len < 1.0e-4) {
            h2 = errX * errX + errZ * errZ; // no predicted direction: everything counts
        } else {
            double along = (errX * predX + errZ * predZ) / len;
            double across = (errZ * predX - errX * predZ) / len;
            double a = along;
            if (along < 0.0) {
                double shortPart = Math.max(along, -len); // stopped between the start and the predicted point
                double backPart = along - shortPart;      // went backwards past the start: counts in full
                a = shortPart * w + backPart;
            }
            h2 = a * a + across * across;
        }
        return Math.sqrt(h2 + vertical * vertical);
    }

    /** A multiplier, at most 1: above 1 the advantage would grow by itself on clean ticks. */
    private double decay() {
        return Math.max(0.0, Math.min(1.0, setting("decay", 0.98)));
    }
}
