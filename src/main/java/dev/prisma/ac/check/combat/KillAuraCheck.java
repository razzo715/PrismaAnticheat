package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - Kill Aura (packet order).
 *
 * The aim checks look at HOW you rotate; this one looks at WHAT you send and in
 * what order. Within a tick the vanilla client always follows the same sequence:
 * <pre>
 *   click (hit, then arm swing)  ->  movement  ->  tick end
 * </pre>
 * because keys are handled BEFORE moving the player, and the hit targets
 * the only entity under the crosshair, computed at the start of the tick. Hence
 * three things an unmodified client cannot do:
 * <ul>
 *   <li><b>hit without swing</b>: after every hit vanilla sends the arm
 *       animation. "Silent" auras skip it;</li>
 *   <li><b>two targets in the same tick</b>: the crosshair targets a single
 *       entity per tick. Multi-auras hit more than one;</li>
 *   <li><b>hit after the movement</b>: auras in "post" mode rotate,
 *       send the rotation and THEN hit, in the same tick. Vanilla
 *       always hits before sending the position.</li>
 * </ul>
 *
 * The boundary between ticks is given by the tick end packet, which exists
 * only since 1.21.2. For 1.9 - 1.21.1 clients the movement packet closes the
 * tick (PACKET_TICK): the swing is judged there too (hit and swing travel in
 * the same tick), two targets only in windows that are surely one tick, and the
 * hit after the movement never (the movement IS the end of their tick).
 * The three signals are deterministic: there is no noise to filter, the buffer
 * only serves to avoid reacting to a single anomalous packet.
 */
public final class KillAuraCheck extends Check {

    private boolean tickEndKnown;
    private int attackedThisTick = Integer.MIN_VALUE;
    private boolean awaitingSwing;
    private boolean movedThisTick;
    /** 0.12.1: in this tick there was a hit with something wrong. */
    private boolean oddThisTick;

    public KillAuraCheck(PlayerData data) {
        super(data, "Combat", "killaura");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                onAttackPacket(signal.getValue());
                break;
            case SWING:
                awaitingSwing = false;
                break;
            case MOVE:
                movedThisTick = true;
                break;
            case TICK_END:
            case PACKET_TICK:
                if (awaitingSwing && judgeable()) {
                    increaseBuffer(1.0, setting("maxBufferNoSwing", 3.0), dev.prisma.ac.gui.Lang.t("colpo senza swing del braccio", "hit without an arm swing"));
                } else if (attackedThisTick != Integer.MIN_VALUE && !oddThisTick && judgeable()) {
                    // 0.12.1: a clean hit (swing, before the movement, one target) drains the buffer:
                    // before, it never went down and rare oddities added up over the whole match
                    decreaseBuffer(setting("reward", 0.05));
                }
                tickEndKnown = true;
                attackedThisTick = Integer.MIN_VALUE;
                awaitingSwing = false;
                movedThisTick = false;
                oddThisTick = false;
                break;
            default:
                break;
        }
    }

    private void onAttackPacket(int entityId) {
        if (judgeable()) {
            // 0.12: the "post" hit on a crystal is judged (and cancelled) by autocrystal C.
            if (movedThisTick && data.supportsTickEnd() && !data.getAutoCrystalCheck().isCrystal(entityId)) {
                oddThisTick = true;
                increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("colpo dopo il movimento (aura post)", "hit after the movement (post aura)"));
            }
            // 0.12: not if the FIRST of the two is an End crystal. Mods that
            // optimize crystals (Marlow's Crystal Optimizer) remove it
            // as soon as it is hit and redo the crosshair right away: the next click of the
            // same tick hits the entity that was behind it. That is allowed; the
            // opposite (first a player, then a crystal) is not.
            if (attackedThisTick != Integer.MIN_VALUE && attackedThisTick != entityId && data.isTickCertain()
                    && !data.getAutoCrystalCheck().isCrystal(attackedThisTick)) {
                oddThisTick = true;
                increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("due bersagli nello stesso tick", "two targets in the same tick"));
            }
        }
        attackedThisTick = entityId;
        awaitingSwing = true;
    }

    private boolean judgeable() {
        return isEnabled() && tickEndKnown
                && !data.recentlyTeleported() && !data.isInVehicle();
    }
}
