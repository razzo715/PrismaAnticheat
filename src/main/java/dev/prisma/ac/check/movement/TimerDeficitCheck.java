package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

/**
 * CHECK - Timer C, the slowed-down game (timer under 1.0).
 *
 * Only the name, the switch and the settings of signal C: the counting is in {@link TimerCheck}, which sees
 * the same tick ends and PONGs. It is a check of its own so that it can be turned off, kept out of the alerts and
 * out of the punishments without touching timer A and B: it starts in observation (flag log only).
 *
 * No correction: a slowed-down client gains no distance to take back.
 */
public final class TimerDeficitCheck extends Check {

    public TimerDeficitCheck(PlayerData data) {
        super(data, "Movement", "timerdeficit");
    }

    /** Enabled in the config and not exempted for this player right now. */
    boolean active() {
        return isEnabled();
    }

    double value(String key, double fallback) {
        return setting(key, fallback);
    }

    void report(String info) {
        fail(info);
    }
}
