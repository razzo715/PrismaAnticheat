package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - Silent Kill Aura: snap and return (0.11).
 *
 * "Silent" auras do not turn the player's view: they only turn the
 * rotation SENT to the server, and only for the tick of the hit. From the
 * server it looks like this:
 * <pre>
 *   tick k    jump of D degrees towards the target + hit
 *   tick k+1  jump of -D degrees (back to where the player was looking)
 * </pre>
 * (sometimes the hit is in the tick after the jump, sometimes the return
 * arrives one tick later). A hand that flicks, hits and returns exactly
 * where it was in 50-100 ms does not exist: a human's return is slower and
 * does not match.
 *
 * It is checked at tick end (1.21.2+; on 1.9 - 1.21.1 clients their movement packet, only over windows that are
 * surely one tick): a jump of at least {@code snapAngle}
 * degrees, a hit in the tick of the jump or the one after, and within two
 * ticks of the hit the rotation goes back by the same amount (remainder below
 * 20% of the jump and below 3 degrees), with the view almost still in between.
 * Each snap raises the score by 1, each clean hit lowers it by
 * {@code snapDecay}: several snaps in a short time are needed.
 *
 * Bench (./gradlew bancoAura): silent aura 65-85% of the 2-minute
 * sessions; simulated humans 0 flags in 133 hours (a few isolated snaps, never
 * three close together).
 *
 * It does not catch silent auras that return slowly over several ticks:
 * those rotate towards the target in the same tick in which it moves, and
 * the {@code reaction} check sees them.
 */
public final class SilentAuraCheck extends Check {

    private static final int HISTORY = 4;

    // rotation of each tick (sum of the tick's packets) and hit yes/no,
    // the last 4 ticks: index 0 = the tick just closed
    private final float[] tickYaw = new float[HISTORY];
    private final float[] tickPitch = new float[HISTORY];
    private final boolean[] tickAttack = new boolean[HISTORY];
    private int ticks;
    private float yawThisTick;
    private float pitchThisTick;
    private boolean attackedThisTick;
    private double score;

    public SilentAuraCheck(PlayerData data) {
        super(data, "Combat", "silentaura");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        yawThisTick += update.getDeltaYaw();
        pitchThisTick += update.getDeltaPitch();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        // 0.12: not the hits on End crystals (aim judged by
        // autocrystal D): in crystal PvP the view is snapped down and back up.
        if (signal.getType() == PacketSignal.Type.ATTACK
                && !data.getAutoCrystalCheck().isCrystal(signal.getValue())) {
            attackedThisTick = true;
        } else if (signal.getType() == PacketSignal.Type.TICK_END) {
            endTick();
        } else if (signal.getType() == PacketSignal.Type.PACKET_TICK) {
            endTick();
            if (signal.getValue() == 0) {
                // 1.9 - 1.21.1: a window that may hold ticks standing still: the history starts again after it
                ticks = 0;
            }
        }
    }

    private void endTick() {
        System.arraycopy(tickYaw, 0, tickYaw, 1, HISTORY - 1);
        System.arraycopy(tickPitch, 0, tickPitch, 1, HISTORY - 1);
        System.arraycopy(tickAttack, 0, tickAttack, 1, HISTORY - 1);
        tickYaw[0] = yawThisTick;
        tickPitch[0] = pitchThisTick;
        tickAttack[0] = attackedThisTick;
        yawThisTick = 0.0f;
        pitchThisTick = 0.0f;
        attackedThisTick = false;
        if (ticks < HISTORY) {
            ticks++;
        }
        if (!judgeable() || ticks < HISTORY || !data.isTickCertain()) {
            return;
        }
        double minSnap = setting("snapAngle", 10.0);
        // the jump is at tick j (1..3 ticks ago), the full return now
        for (int j = 1; j < HISTORY; j++) {
            double jump = Math.hypot(tickYaw[j], tickPitch[j]);
            if (jump < minSnap) {
                continue;
            }
            // hit in the tick of the jump or the one after (but not in the return)
            boolean attack = tickAttack[j] || (j >= 2 && tickAttack[j - 1]);
            if (!attack) {
                continue;
            }
            // sum from the jump (included) up to now: it must come back to zero
            double sumYaw = 0.0;
            double sumPitch = 0.0;
            double between = 0.0;
            for (int k = j; k >= 0; k--) {
                sumYaw += tickYaw[k];
                sumPitch += tickPitch[k];
                if (k != j && k != 0) {
                    between = Math.max(between, Math.hypot(tickYaw[k], tickPitch[k]));
                }
            }
            double rest = Math.hypot(sumYaw, sumPitch);
            double back = Math.hypot(tickYaw[0], tickPitch[0]);
            if (back >= jump * 0.6 && rest <= Math.min(3.0, jump * 0.2) && between <= jump * 0.3) {
                score += 1.0;
                data.debug(dev.prisma.ac.gui.Lang.t("&7silentaura scatto e ritorno ", "&7silentaura snap and return ") + Math.round(jump) + dev.prisma.ac.gui.Lang.t(" gradi, punteggio ", " degrees, score ")
                        + MathUtil.round(score, 2));
                if (score > setting("maxBuffer", 2.0)) {
                    score = 0.0;
                    fail(dev.prisma.ac.gui.Lang.t("scatto di ", "snap of ") + Math.round(jump) + dev.prisma.ac.gui.Lang.t(" gradi sul colpo e ritorno (resto ", " degrees on the hit and return (remainder ")
                            + MathUtil.round(rest, 2) + ")");
                }
                // only one signal per snap
                java.util.Arrays.fill(tickAttack, false);
                return;
            }
        }
        // a hit from 3 ticks ago that produced no snap: clean hit
        if (tickAttack[HISTORY - 1]) {
            score = Math.max(0.0, score - setting("snapDecay", 0.02));
        }
    }

    private boolean judgeable() {
        return isEnabled() && data.hasTickClock()
                && !data.recentlyTeleported() && !data.isInVehicle()
                && !data.getCinematic().isCinematic();
    }
}
