package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.prediction.Prediction;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Sprint (impossible sprints). Ideas from Grim's SprintA..G family,
 * rewritten.
 *
 * <ul>
 *   <li><b>A - hunger</b>: with 6 hunger points or less vanilla does not let you
 *       sprint, and if you are already sprinting it takes it away. A ping
 *       and a second of margin are allowed: hunger is decided by the server and the client
 *       finds out late;</li>
 *   <li><b>B - blindness</b>: with Blindness you cannot START sprinting
 *       (whoever was already sprinting can continue, that is why the start is looked at);</li>
 *   <li><b>C - omni-sprint</b> (1.21.2+ clients, which declare the keys):
 *       sprint requires the forward key, and as soon as you release it the client
 *       turns it off. Sprinting sideways or backwards for several ticks, actually moving
 *       on the ground, is the "omni sprint" module. The prediction engine
 *       already sees its effect on the speed; this check names it.</li>
 * </ul>
 */
public final class SprintCheck extends Check {

    private int omniStreak;
    private int hungerStreak;

    public SprintCheck(PlayerData data) {
        super(data, "Movement", "sprint");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (!isEnabled() || signal.getType() != PacketSignal.Type.SPRINT_STATE || signal.getValue() != 1) {
            return;
        }
        MovementContext c = data.getContext();
        if (c.blind && !c.creative && !data.canFlyLegitimately()) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("B: inizia lo sprint con Cecita'", "B: starts sprinting with Blindness"));
        }
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }
        MovementContext c = data.getContext();
        // v8: both are needed. The state from packets is immediate but can
        // stay on if a "stop" is lost (respawn, world change);
        // the server's one only updates when the server applies it.
        boolean sprinting = c.packetSprinting && c.sprinting;
        if (!sprinting || c.creative || data.canFlyLegitimately() || data.isInVehicle()
                || data.isGliding() || data.isGlidingPacket() || c.inWaterNowOrRecently()
                || data.recentlyTeleported()) {
            omniStreak = 0;
            hungerStreak = 0;
            decreaseBuffer(setting("reward", 0.01));
            return;
        }

        // A: hunger.
        long grace = Math.max(0, data.getTransactionPing()) + (long) setting("hungerGraceMs", 1000.0);
        if (c.lowFoodSince != 0L && Clock.millis() - c.lowFoodSince > grace && c.foodLevel <= 6
                && update.getDeltaXZ() > 0.1) {
            hungerStreak++;
            if (hungerStreak >= (int) setting("minStreak", 5.0)) {
                hungerStreak = 0;
                increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("A: sprint con fame=", "A: sprint with food level=") + c.foodLevel);
            }
        } else {
            hungerStreak = 0;
        }

        // C: omni-sprint (needs to know the keys).
        Prediction p = data.getPrediction();
        boolean onGround = p != null && p.isGroundAtStart() && p.isGroundAtEnd();
        if (c.inputKnown && onGround && update.getDeltaXZ() > setting("omniMinSpeed", 0.2)
                && c.inputForward <= 0f && p.isPredictable() && !p.isPushed()) {
            omniStreak++;
            if (omniStreak >= (int) setting("minStreak", 5.0)) {
                omniStreak = 0;
                increaseBuffer(1.0, setting("maxBuffer", 2.0),
                        dev.prisma.ac.gui.Lang.t("C: sprint senza tasto avanti (v=", "C: sprint without the forward key (v=") + MathUtil.round(update.getDeltaXZ(), 3) + ")");
            }
        } else {
            omniStreak = 0;
            decreaseBuffer(setting("reward", 0.01));
        }
    }
}
