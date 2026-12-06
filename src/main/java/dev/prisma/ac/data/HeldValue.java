package dev.prisma.ac.data;

import dev.prisma.ac.util.Clock;

/**
 * A value read from the server that, when it changes in the direction "unfavorable" to the
 * player, is held for a while longer.
 *
 * <h3>Why it is needed</h3>
 * When an effect ends (Speed, Jump Boost, Slow Falling) the server removes it
 * IMMEDIATELY, but the client only finds out when the packet reaches it:
 * half a ping later, plus the tick in which it applies it. In that window the
 * client still runs fast and still jumps high, and an anticheat that reads
 * the server attribute accuses it. It is a false positive that happens with every
 * potion that expires in PvP.
 *
 * Here the "old" value stays valid for {@code holdMs} after the drop, then
 * the new one applies. In the favorable direction (the effect arrives) it updates
 * immediately: the server is ahead of the client, so it is already generous.
 *
 * <h3>0.12.1: held until the client confirms</h3>
 * With a {@link Confirm} (the movement values in WorldSampler) the hold no longer ends after a fixed time: it ends
 * at the first sample after the client answered a PING sent behind the packet that carried the change
 * ({@link StateSync}). A client that confirms in 50 ms stops getting the old value after the next sample, a client
 * in a lag spike keeps it until it really has the new one, up to {@link #PENDING_CAP_MS}. When the packet was not
 * seen ({@link StateSync.Status#UNKNOWN}) it falls back to {@code holdMs} as before.
 */
public final class HeldValue {

    /** 0.12.1: the longest hold while the client has not answered (a client that never answers gains no more). */
    public static final long PENDING_CAP_MS = 1500L;

    /** 0.12.1: whether the client already moves with what the server had when the change was first seen. */
    @FunctionalInterface
    public interface Confirm {
        StateSync.Status status(long changedAt);
    }

    private final boolean keepHighest;
    private double current;
    private double held;
    private long changedAt;
    /** 0.12.1: the hold ended early because the client confirmed the new value. */
    private boolean released = true;
    /** 0.12.1: what the last sample knew about the running hold (UNKNOWN = time only, as before). */
    private StateSync.Status lastStatus = StateSync.Status.UNKNOWN;

    /**
     * @param keepHighest true = holds the highest value (speed,
     *                    jump, step); false = the lowest (gravity).
     */
    public HeldValue(double initial, boolean keepHighest) {
        this.keepHighest = keepHighest;
        this.current = initial;
        this.held = initial;
    }

    /** New reading from the server (time-based hold only). */
    public synchronized void update(double value, long holdMs) {
        update(value, holdMs, null);
    }

    /**
     * New reading from the server. 0.12.1: with {@code confirm}, a running hold ends as soon as the client confirms
     * the change, never on the sample that first saw it (the packet of a change made in the same tick as the sample
     * only goes out at the end of the tick).
     */
    public synchronized void update(double value, long holdMs, Confirm confirm) {
        if (confirm != null && !released && Clock.millis() - changedAt <= maxHold(holdMs)) {
            lastStatus = confirm.status(changedAt);
            if (lastStatus == StateSync.Status.CONFIRMED) {
                released = true;
            }
        }
        double effective = get(holdMs);
        boolean worse = keepHighest ? value < effective : value > effective;
        if (worse) {
            if (!active(holdMs) || !(keepHighest ? held > value : held < value)) {
                // Start a new hold period starting from the value
                // that the client is still using.
                held = effective;
                changedAt = Clock.millis();
                released = false;
                // first sight: never released here, but the cap already follows what is known
                lastStatus = confirm == null ? StateSync.Status.UNKNOWN : confirm.status(changedAt);
                if (lastStatus == StateSync.Status.CONFIRMED) {
                    lastStatus = StateSync.Status.PENDING;
                }
            }
        }
        current = value;
    }

    /** The value to use now: the more favorable between current and held. */
    public synchronized double get(long holdMs) {
        if (active(holdMs)) {
            return keepHighest ? Math.max(current, held) : Math.min(current, held);
        }
        return current;
    }

    private boolean active(long holdMs) {
        return !released && Clock.millis() - changedAt <= maxHold(holdMs);
    }

    /** UNKNOWN: the fixed time as before; PENDING: until the client answers, at most {@link #PENDING_CAP_MS}. */
    private long maxHold(long holdMs) {
        return lastStatus == StateSync.Status.UNKNOWN ? holdMs : Math.max(holdMs, PENDING_CAP_MS);
    }
}
