package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - Fast Use (fast XP, fast throw, fast place).
 *
 * <h3>The vanilla rule</h3>
 * While the right button is held, the client repeats the use (throwing
 * experience bottles, snowballs, eggs, splash potions, fireworks, placing
 * blocks...) ONCE every 4 ticks: after each use there is a fixed 4-tick
 * delay, decided by the client. The server does not check it, and that is
 * why "fast use" works: the cheat zeroes the delay and the client uses the
 * item on EVERY tick (20 per second instead of 5).
 * It is the classic "fast XP" to repair armor with mending in an instant.
 *
 * <h3>What is looked at</h3>
 * The client ticks with at least one use are counted, along with the
 * intervals between those ticks. The sign of the cheat is a PERFECT rhythm
 * below 4 ticks:
 * <ul>
 *   <li>a use on every single tick for 60 ticks in a row (3 seconds);</li>
 *   <li>or always the same interval of 2 or 3 ticks, 16 times in a
 *       row (cheats with a reduced rather than zeroed delay).</li>
 * </ul>
 * Someone clicking by hand very fast (even with drag click) gets above 5 uses
 * per second, but not with a perfect rhythm: human clicks land randomly in
 * the ticks, and sooner or later a tick stays empty or an interval changes.
 * Simulated: human clicks up to 20 CPS and drag click up to 35 CPS, 0 alerts
 * in 20 minutes; continuous drag click at 50 CPS grazes the threshold (if it
 * is normal on your server, raise everyTickUses).
 *
 * The boundary between ticks is given by the tick end packet: only
 * 1.21.2+ clients. For older ones the check stays silent.
 */
public final class FastUseCheck extends Check {

    private boolean tickEndKnown;
    private boolean usedThisTick;
    private long tick;

    private long lastUseTick = -1L;
    private long lastInterval = -1L;
    private int sameInterval;

    public FastUseCheck(PlayerData data) {
        super(data, "Packet", "fastuse");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case USE:
                usedThisTick = true;
                break;
            case TICK_END:
                tickEndKnown = true;
                if (usedThisTick) {
                    onUseTick(tick);
                }
                usedThisTick = false;
                tick++;
                break;
            default:
                break;
        }
    }

    private void onUseTick(long t) {
        if (!isEnabled() || !tickEndKnown) {
            lastUseTick = t;
            return;
        }
        if (lastUseTick >= 0L) {
            long interval = t - lastUseTick;
            if (interval < 4L && interval == lastInterval) {
                sameInterval++;
            } else {
                sameInterval = interval < 4L ? 1 : 0;
                // 0.12.1: the series broke, the rhythm is not a machine's: the buffer drains a bit
                // (before, it never went down and three perfect series scattered over hours made a flag)
                decreaseBuffer(setting("reward", 0.1));
            }
            lastInterval = interval;

            int needed = interval == 1L
                    ? (int) setting("everyTickUses", 60.0)
                    : (int) setting("sameIntervalUses", 16.0);
            if (interval < 4L && sameInterval >= needed) {
                double perSecond = 20.0 / interval;
                increaseBuffer(1.0, setting("maxBuffer", 2.0),
                        dev.prisma.ac.gui.Lang.t("uso ogni ", "use every ") + interval + dev.prisma.ac.gui.Lang.t(" tick per ", " tick for ") + sameInterval + dev.prisma.ac.gui.Lang.t(" volte di fila (", " times in a row (")
                                + Math.round(perSecond) + dev.prisma.ac.gui.Lang.t("/s, vanilla tenendo premuto: 5/s)", "/s, vanilla holding the key: 5/s)"));
                sameInterval = 0;
            }
        }
        lastUseTick = t;
    }
}
