package dev.prisma.ac.data;

/**
 * 0.12.1: when the client has applied the server's changes to its OWN attributes and effects.
 *
 * Every UPDATE_ATTRIBUTES, ENTITY_EFFECT and REMOVE_ENTITY_EFFECT about the player itself is noted when it really
 * goes out (EntityTrackListener, MONITOR, not cancelled) together with the sequence of the last PING already on the
 * wire, and a PING is sent right behind it. The client processes packets in order: once it answers a PING newer than
 * that one, it is moving with the new values.
 *
 * {@link HeldValue} uses this instead of a fixed "ping + 300 ms": a value that gets worse for the player (Speed or
 * Jump Boost ending, a slower attribute) is held exactly until the client has the new one. The fixed window was too
 * long for a client that answers in 50 ms (a free advantage) and too short for one in a lag spike (a false flag).
 */
public final class StateSync {

    /** Where the change of a value, first seen by the sampler at a given moment, stands on the client. */
    public enum Status {
        /** The packet that carried it went out and the client answered a PING sent after it. */
        CONFIRMED,
        /** The packet went out and the client has not answered yet. */
        PENDING,
        /** No state packet near the change (attribute not synced, transactions down): the caller uses time. */
        UNKNOWN
    }

    /**
     * How far before the sampler's first sight a state packet still counts as the one that carried the change. The
     * sampler runs every 2 ticks, the packet goes out at the end of the tick of the change: normally within 100 ms.
     */
    public static final long NEAR_MS = 250L;

    private volatile long lastSentAt;
    private volatile long lastSeqBefore = -1L;

    /** Netty: a state packet about the player went out now; {@code seqBefore} = last PING already on the wire. */
    public void onStateSent(long now, long seqBefore) {
        this.lastSeqBefore = seqBefore;
        this.lastSentAt = now;
    }

    /**
     * The status of a change first seen at {@code changedAt}. Only the NEWEST state packet is looked at: if another
     * one went out after it, that one must be answered too (a slightly longer hold, never a shorter one).
     */
    public Status status(long changedAt, long ackedSeq, boolean transactionsWorking) {
        long sentAt = lastSentAt;
        if (!transactionsWorking || sentAt == 0L || sentAt < changedAt - NEAR_MS) {
            return Status.UNKNOWN;
        }
        return ackedSeq > lastSeqBefore ? Status.CONFIRMED : Status.PENDING;
    }

    public long getLastSentAt() {
        return lastSentAt;
    }
}
