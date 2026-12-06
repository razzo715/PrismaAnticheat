package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Criticals (critical hits without jumping).
 *
 * The vanilla critical hit (+50% damage) requires FALLING: off the ground
 * and with a bit of fall behind. The server decides it based on the movement
 * packets, so the cheat fakes them: it sends a hop of a few centimeters (or
 * several "in the air" packets in a row) without leaving the block, and every
 * hit becomes a critical while standing still.
 *
 * <h3>What is looked at</h3>
 * Only the hits the server has DECLARED critical (Paper API). For those we
 * ask whether the player had really left the ground:
 * <ul>
 *   <li><b>A - fake jump</b>: since the last real ground contact they rose less
 *       than 0.2 blocks and did not drop below the starting height. A real
 *       jump rises 1.25, and someone falling off a step drops below the start:
 *       the 0.06 hop does neither;</li>
 *   <li><b>B - on the ground but "in the air"</b>: standing on a block (zero
 *       vertical movement for 2+ ticks) while claiming not to be on the
 *       ground. The vanilla client computes ground contact from collision:
 *       standing on a block, it always claims to be on it.</li>
 * </ul>
 * Exempt: low ceilings (a jump under a block rises little and is honest),
 * ladders, water, vehicles.
 *
 * <h3>C - positions before the hit (v9.3, client 1.21.2+)</h3>
 * In the 1.21.11 client tick the order is fixed: first the keys (the hit),
 * then movement, then the tick end (Minecraft.tick: handleKeybinds,
 * tickEntities, ServerboundClientTickEndPacket). The vanilla client never
 * sends a position between the end of the previous tick and the hit, except
 * to respond to a teleport. That is exactly what "packet" criticals do (a
 * 0.0625 hop before the hit), and mace tricks (rising 22 blocks and coming
 * back in the same tick, to make the server believe they fell): they send the
 * fake positions right before the attack packet. The hit is cancelled before
 * the server processes it, and on a series the flag fires. Older clients
 * (ViaVersion) do not have the real tick end: for them C stays silent.
 */
public final class CriticalsCheck extends Check {

    public CriticalsCheck(PlayerData data) {
        super(data, "Combat", "criticals");
    }

    private double bufferC;

    /**
     * C, from the Netty thread when the attack packet arrives.
     *
     * @return true if the hit must be cancelled
     */
    public boolean onAttackPacket(int targetId) {
        if (!isEnabled() || !data.isModernClient() || !data.supportsTickEnd()) {
            return false;
        }
        // Positions only: the server can make the player rotate (1.21.2+,
        // PLAYER_ROTATION) and the client responds immediately with a rotation,
        // even before the hit. The fake positions, instead, are what the trick needs.
        int moves = data.getPositionMovesThisTick();
        if (moves <= 0) {
            bufferC = Math.max(0.0, bufferC - setting("rewardC", 0.05));
            return false;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        if (data.recentlyTeleported() || data.isInVehicle()
                || now - data.getContext().lastVehicleAt < 1500L) {
            return false;
        }
        bufferC += 1.0;
        String info = "C: " + moves + (moves == 1 ? dev.prisma.ac.gui.Lang.t(" posizione mandata", " position sent") : dev.prisma.ac.gui.Lang.t(" posizioni mandate", " positions sent"))
                + dev.prisma.ac.gui.Lang.t(" prima del colpo nello stesso tick", " before the hit in the same tick");
        data.debug("&7criticals buffer C: " + MathUtil.round(bufferC, 2) + " " + info);
        if (bufferC > setting("maxBufferC", 2.0)) {
            bufferC = 0.0;
            fail(info);
        }
        return setting("cancel", 1.0) >= 0.5;
    }

    @Override
    public void onAttackContext(AttackInfo info) {
        if (!isEnabled() || info.getCritical() == null || !info.getCritical()) {
            return;
        }
        MovementContext context = data.getContext();
        if (data.recentlyTeleported() || data.isInVehicle() || data.isInLiquid()
                || context.onClimbable || context.inWeb
                || dev.prisma.ac.util.Clock.millis() - context.ceilingAt < 500L) {
            return;
        }

        if (data.getStandingNotClaimedTicks() >= 2) {
            increaseBuffer(1.0, setting("maxBuffer", 3.0),
                    dev.prisma.ac.gui.Lang.t("B: critico da fermo su un blocco dichiarando di essere in aria", "B: standing critical on a block while claiming to be in the air"));
            return;
        }

        // If they have not touched real ground for a long time (elytra, slime, long falls), the
        // starting height no longer tells anything.
        if (data.getMillisSinceTakeoff() > 3000L) {
            return;
        }
        double rise = data.getAirRise();
        double drop = data.getDropBelowTakeoff();
        if (rise < setting("minRise", 0.2) && drop < setting("minDrop", 0.05)) {
            increaseBuffer(1.0, setting("maxBuffer", 3.0),
                    dev.prisma.ac.gui.Lang.t("A: critico con un salto di ", "A: critical with a jump of ") + MathUtil.round(rise, 3) + dev.prisma.ac.gui.Lang.t(" blocchi", " blocks"));
        } else {
            decreaseBuffer(setting("reward", 0.5));
        }
    }
}
