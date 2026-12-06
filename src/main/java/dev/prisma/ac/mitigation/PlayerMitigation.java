package dev.prisma.ac.mitigation;

import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.physics.ExactEngine;
import dev.prisma.ac.prediction.Prediction;

/**
 * 0.12.1: the state of a player's corrections: the last safe position (where to bring them back) and until when
 * placements, breaks and clicks stay cancelled.
 *
 * <h3>The safe position</h3>
 * A movement on the ground (declared AND verified by the engine), which the old engine can predict and finds clean
 * (offsets within 0.03 horizontally, going up and going down), which the exact engine does not contradict, and with no
 * movement flag in the last second. Someone flying does not touch the ground: the safe position stays the takeoff
 * one. It is reset on every teleport (it becomes the destination) and on world change.
 *
 * Threads: updated by the network thread, read by the main thread (volatile fields, immutable position).
 */
public final class PlayerMitigation {

    /** Maximum offset (blocks per tick) for a movement to count as clean. */
    static final double CLEAN = 0.03;
    /** After a movement flag the positions are not safe for this long. */
    static final long AFTER_FLAG_MS = 1000L;

    private volatile double[] safe;
    private volatile long safeAt;
    private volatile long movementFlagAt;
    volatile long lastSetbackAt;
    volatile long lastDismountAt;
    volatile long lastCloseAt;
    private volatile long placeBlockedUntil;
    private volatile long breakBlockedUntil;
    private volatile long clickBlockedUntil;
    private volatile long useBlockedUntil;
    /** How many corrections were sent (for /prisma info). */
    volatile int setbacks;
    volatile int blocksCancelled;
    /** 0.12.1: impossible moves corrected immediately (Mitigation.impossibleMove). */
    volatile int instant;

    /** Network thread, after the checks: if the movement is clean, the position becomes the safe one. */
    public void afterMovement(MovementUpdate u, Prediction p, ExactEngine.Result exact, long now) {
        if (isClean(u, p, exact, now)) {
            safe = new double[]{u.getX(), u.getY(), u.getZ()};
            safeAt = now;
        }
    }

    boolean isClean(MovementUpdate u, Prediction p, ExactEngine.Result exact, long now) {
        // on the ground you do not descend: the first tick past an edge (with fake declared ground) is not safe
        return p != null && p.isPredictable() && u.isOnGround() && p.isGroundAtEnd() && u.getDeltaY() >= -1.0e-3
                && p.getOffset() <= CLEAN && p.getVerticalOffset() <= CLEAN && p.getDownwardOffset() <= CLEAN
                && (exact == null || !exact.judged || exact.offset <= CLEAN)
                && now - movementFlagAt > AFTER_FLAG_MS;
    }

    /** A movement flag: for one second no position is safe. */
    public void noteMovementFlag(long now) {
        movementFlagAt = now;
    }

    /** Teleport (ours too) or respawn: the destination is safe. */
    public void resetTo(double x, double y, double z, long now) {
        safe = new double[]{x, y, z};
        safeAt = now;
    }

    /** World change: no safe position until a new one arrives. */
    public void forget() {
        safe = null;
    }

    /** {x, y, z} of the last safe position, null if there is none. */
    public double[] getSafe() {
        return safe;
    }

    public long getSafeAt() {
        return safeAt;
    }

    public void blockPlacing(long millis, long now) {
        placeBlockedUntil = Math.max(placeBlockedUntil, now + millis);
    }

    public void blockBreaking(long millis, long now) {
        breakBlockedUntil = Math.max(breakBlockedUntil, now + millis);
    }

    public void blockClicks(long millis, long now) {
        clickBlockedUntil = Math.max(clickBlockedUntil, now + millis);
    }

    public void blockUse(long millis, long now) {
        useBlockedUntil = Math.max(useBlockedUntil, now + millis);
    }

    public boolean isUseBlocked(long now) {
        return now < useBlockedUntil;
    }

    public boolean isPlacingBlocked(long now) {
        return now < placeBlockedUntil;
    }

    public boolean isBreakingBlocked(long now) {
        return now < breakBlockedUntil;
    }

    public boolean areClicksBlocked(long now) {
        return now < clickBlockedUntil;
    }

    public int getSetbacks() {
        return setbacks;
    }

    public int getBlocksCancelled() {
        return blocksCancelled;
    }

    public int getInstant() {
        return instant;
    }

    void countBlockCancelled() {
        blocksCancelled++;
    }
}
