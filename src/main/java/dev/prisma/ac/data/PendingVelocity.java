package dev.prisma.ac.data;

import java.util.ArrayList;
import java.util.List;

/**
 * A server push (knockback or explosion) waiting to be applied by the
 * client, with the tick window in which it CAN appear in the movement.
 *
 * <h3>The window, thanks to transactions</h3>
 * At send time we note the last PING already on the wire (before) and the
 * first one that will follow it (after = before + 1). The client processes in order:
 * <pre>
 *   ... PING(before)  VELOCITY  PING(after) ...
 * </pre>
 * <ul>
 *   <li>before the PONG of before comes back: the client does not have the push yet,
 *       the movement CANNOT contain it;</li>
 *   <li>between the PONG of before and that of after: it may or may not contain it;</li>
 *   <li>after the PONG of after: the client has received it, and the first following
 *       movement MUST contain it. 2 are tolerated for safety.</li>
 * </ul>
 * Three or four ticks in all, against the 20 "blind" ones of before: the engine
 * grants the push only where it can exist, and the velocity check demands it
 * exactly where it must be.
 *
 * If transactions don't work (the client does not answer the PINGs) we fall back
 * to the wide window of 20 movements, a generous one: better to miss an
 * antiknockback than to accuse someone with an odd connection.
 */
public final class PendingVelocity {

    public enum Kind {
        /** Knockback: the client REPLACES its velocity with this one. */
        SET,
        /** Explosion: the client ADDS this to its velocity. */
        ADD
    }

    private static final int FALLBACK_WINDOW = 20;
    private static final int MOVES_AFTER_CONFIRM = 2;
    /**
     * WIDE window for the vertical only (the fly check): the push remains a
     * candidate for 20 movements from the send, as in v2, whatever the
     * transactions say. On a real server transactions can be wrong
     * for reasons the plugin does not control (other plugins that
     * modify knockback, PINGs from other anticheats): for fly a window error
     * means "push jump mistaken for flying", i.e. a
     * false positive. The exact window remains for the velocity check and for
     * speed, where it is really needed.
     */
    public static final int LOOSE_WINDOW = 20;

    public final Kind kind;
    public final double x;
    public final double y;
    public final double z;
    private final long beforeSeq;
    private final long afterSeq;
    private boolean fallback;

    private int movesSinceCreated;
    private int movesAfterConfirm;
    /** client ticks (tick ends) ended after the confirmation. */
    private int ticksAfterConfirm;
    private boolean active;
    private boolean closing;
    private boolean graded;
    /** A more recent knockback overwrote it before it was applied. */
    private boolean superseded;

    /** Best fit found so far (written by the engine, read by the check). */
    private double bestOffset = Double.MAX_VALUE;
    private double bestTaken = 0.0;

    PendingVelocity(Kind kind, double x, double y, double z,
                    long beforeSeq, boolean fallback) {
        this.kind = kind;
        this.x = x;
        this.y = y;
        this.z = z;
        this.beforeSeq = beforeSeq;
        this.afterSeq = beforeSeq + 1;
        this.fallback = fallback;
    }

    /** Updates the state for the movement that just arrived. */
    void tick(TransactionTracker tracker) {
        movesSinceCreated++;
        if (!fallback && !tracker.isWorking() && movesSinceCreated > 40) {
            fallback = true;
        }
        if (graded) {
            // Already judged: it only remains as a wide candidate for the vertical.
            active = false;
            closing = false;
            return;
        }
        if (movesSinceCreated > 60) {
            // Confirmation never arrived (lost PING, packet cancelled by others):
            // it is closed anyway, otherwise it would stay "active" forever and
            // would hand out the push as momentum at any moment.
            active = false;
            closing = true;
            return;
        }
        if (fallback) {
            active = true;
            closing = movesSinceCreated >= FALLBACK_WINDOW;
            return;
        }
        long acked = tracker.ackedSeq();
        if (acked >= afterSeq) {
            movesAfterConfirm++;
            active = movesAfterConfirm <= MOVES_AFTER_CONFIRM;
            closing = movesAfterConfirm >= MOVES_AFTER_CONFIRM;
        } else {
            active = acked >= beforeSeq;
            closing = false;
        }
    }

    /**
     * the end of a client tick (1.21.2+ clients only). A still client sends no position (the 20-tick
     * reminder repeats the same one and is not a movement), so the window, counted in movements, stayed open: the
     * knockbacks piled up (8 at most, the oldest dropped unjudged) and the first movement after the pause, covering
     * many ticks and so not judgeable, explained them all. The window also closes {@link #MOVES_AFTER_CONFIRM} client
     * ticks after the confirmation, but only a window with no movement in it: none after the confirmation and none
     * that explained the push. Any other window waits for its movements as before, so a client that moves keeps the
     * old judgement; a window closed here always goes to velocity A's "no movement" branch, with its guards.
     */
    void tickEnd(TransactionTracker tracker) {
        if (graded || closing || fallback || early || !tracker.isWorking()) {
            return;
        }
        if (movesAfterConfirm > 0 || bestOffset != Double.MAX_VALUE) {
            return;
        }
        if (tracker.ackedSeq() < afterSeq) {
            return;
        }
        ticksAfterConfirm++;
        if (ticksAfterConfirm >= MOVES_AFTER_CONFIRM) {
            active = false;
            closing = true;
        }
    }

    public boolean isActive() {
        return active;
    }

    /**
     * v9.4: the first movement after the PONG of "after": the push and the PING
     * that follows it leave together and the client processes them together, so it
     * is almost always the tick in which the push was applied.
     */
    public boolean isFirstConfirmedMove() {
        return !fallback && movesAfterConfirm == 1;
    }

    public boolean isClosing() {
        return closing;
    }

    public boolean isFallback() {
        return fallback;
    }

    public boolean isSuperseded() {
        return superseded;
    }

    public double horizontal() {
        return Math.hypot(x, z);
    }

    /** v9.4: the last PING sent before the push (order between pushes). */
    public long getBeforeSeq() {
        return beforeSeq;
    }

    /** The engine notes how well this movement explains the push. */
    public void offer(double offset, double taken) {
        if (offset < bestOffset) {
            bestOffset = offset;
            bestTaken = taken;
            bestKnown = false;
            bestMove = -1L;
        }
    }

    // v9.3: what the player was like in the tick that best explains the push (the
    // tick in which it was taken), for automatic jump reset.
    private boolean bestKnown;
    private boolean bestGround;
    private boolean bestJumped;
    private int bestGroundRun;
    private boolean bestSprint;
    /** 0.12: the number of the best movement (-1 if unknown), for jump reset. */
    private long bestMove = -1L;

    public void offer(double offset, double taken, boolean groundAtStart, boolean jumped,
                      int groundRun, boolean sprint) {
        offer(offset, taken, groundAtStart, jumped, groundRun, sprint, -1L);
    }

    /** 0.12: as above, with the movement number (PlayerData.getMoveIndex()). */
    public void offer(double offset, double taken, boolean groundAtStart, boolean jumped,
                      int groundRun, boolean sprint, long move) {
        if (offset < bestOffset) {
            bestMove = move;
            bestOffset = offset;
            bestTaken = taken;
            bestKnown = true;
            bestGround = groundAtStart;
            bestJumped = jumped;
            bestGroundRun = groundRun;
            bestSprint = sprint;
        }
    }

    /** true if the best tick was judged in detail (on ground, jump...). */
    public boolean isBestKnown() {
        return bestKnown;
    }

    public boolean isBestGround() {
        return bestGround;
    }

    public boolean isBestJumped() {
        return bestJumped;
    }

    public int getBestGroundRun() {
        return bestGroundRun;
    }

    public boolean isBestSprint() {
        return bestSprint;
    }

    /**
     * 0.12: the movement that best explains the push, i.e. the tick in which the
     * client applied it (-1 if the best one was not judged in
     * detail). More precise than {@link #getStartMove()}: the PING that follows
     * the push can be processed one frame later, with the tick already over.
     */
    public long getBestMove() {
        return bestKnown ? bestMove : -1L;
    }

    /** 0.12.1: the movement in which the exact engine saw this push applied (-1 = never). */
    private volatile long exactMove = -1L;

    /** 0.12.1: from the exact engine, the first time the winning candidate contains this push. */
    public void noteExactMove(long move) {
        if (exactMove < 0L) {
            exactMove = move;
        }
    }

    /**
     * 0.12.1: the real tick of the push according to the exact engine (offset below a tenth of a millimetre, so
     * exact even with a jump in the tick of the hit); -1 if the exact engine has not judged it.
     */
    public long getExactMove() {
        return exactMove;
    }

    // =====================================================================
    //  v9.4: the starting state, for the forced push (setback)
    // =====================================================================

    /**
     * v9.4: an explosion that arrived together with another push (the damage
     * knockback, another explosion): the order between the two in the client is
     * not known, so it is not judged. The damage knockback already contains it
     * (the server sends its velocity, which includes the explosion).
     */
    private boolean mixed;
    private double[] start;
    private boolean startGround;
    private long startMove;
    private double minSlow = 1.0;
    private boolean enforced;

    public void markMixed() {
        this.mixed = true;
    }

    /** v9.4: another push active in the same tick (the trajectory alone is not enough). */
    private volatile boolean concurrent;

    public void markConcurrent() {
        this.concurrent = true;
    }

    public boolean isConcurrent() {
        return concurrent || mixed;
    }

    public boolean isMixed() {
        return mixed;
    }

    /**
     * The engine notes what the player was like at the start of the first tick in which
     * the push could be applied: position, starting velocity
     * (for an explosion: momentum + push), ground and movement number.
     * Only the first time.
     */
    public void noteStart(double x, double y, double z, double vx, double vy, double vz,
                          boolean ground, long moveIndex) {
        if (start == null) {
            start = new double[]{x, y, z, vx, vy, vz};
            startGround = ground;
            startMove = moveIndex;
        }
    }

    /** The sprinting hit (x0.6) seen in a tick of the window: the minimum. */
    public void noteSlow(double factor) {
        minSlow = Math.min(minSlow, factor);
    }

    /** {x, y, z, vx, vy, vz} at the start of the first possible tick, or null. */
    public double[] getStart() {
        return start;
    }

    public boolean isStartGround() {
        return startGround;
    }

    public long getStartMove() {
        return startMove;
    }

    public double getMinSlow() {
        return minSlow;
    }

    /** true the first time: a push is forced at most once. */
    public synchronized boolean claimEnforcement() {
        if (enforced) {
            return false;
        }
        enforced = true;
        return true;
    }

    public boolean isGraded() {
        return graded;
    }

    /**
     * 0.12.1: the push appeared in the movement BEFORE the client answered the PING sent before it.
     * The vanilla client processes in order, so it cannot: it holds back the PINGs and lets the rest through
     * (LiquidBounce's PingSpoof). The transaction windows are wrong (before, velocity said "presa 0%" (taken 0%)
     * on knockbacks taken in full): all pushes still to be judged move to the wide window, this one becomes
     * active immediately, and the evidence goes to pingspoof.
     */
    private volatile boolean early;

    public boolean isEarly() {
        return early;
    }

    public double getBestOffset() {
        return bestOffset;
    }

    public double getBestTaken() {
        return bestTaken;
    }

    /** All in-flight pushes for a player. Netty thread only. */
    public static final class Queue {
        private final List<PendingVelocity> list = new ArrayList<>();

        public synchronized void add(Kind kind, double x, double y, double z,
                                     TransactionTracker tracker) {
            add(kind, x, y, z, tracker, false);
        }

        /** 0.12.1: {@code unreliable} = PINGs held back recently (pingspoof B): wide window from the start. */
        public synchronized void add(Kind kind, double x, double y, double z,
                                     TransactionTracker tracker, boolean unreliable) {
            if (kind == Kind.SET) {
                // A knockback that has not been processed yet gets
                // overwritten by the new one: the client will apply only the last one.
                // It remains a candidate for the engine, but it is not judged.
                for (PendingVelocity old : list) {
                    if (old.kind == Kind.SET && !old.fallback
                            && tracker.ackedSeq() < old.afterSeq) {
                        old.superseded = true;
                    }
                }
            }
            if (list.size() >= 8) {
                list.remove(0);
            }
            list.add(new PendingVelocity(kind, x, y, z, tracker.lastSentSeq(),
                    !tracker.isWorking() || unreliable));
        }

        synchronized void tick(TransactionTracker tracker) {
            for (PendingVelocity p : list) {
                p.tick(tracker);
            }
        }

        /** the end of a client tick; true if a push closes its window here (see {@link #closing}). */
        synchronized boolean tickEnd(TransactionTracker tracker) {
            boolean any = false;
            for (PendingVelocity p : list) {
                p.tickEnd(tracker);
                any |= p.closing;
            }
            return any;
        }

        /**
         * 0.12.1: a knockback that this movement shows as ALREADY taken, while the client has not yet answered
         * the PING sent before the knockback (see {@link #isEarly}). In the tick of the push the vertical is
         * exactly that of the push, and the horizontal is the push plus the keys ({@code horizontal}: the
         * ground speed while sprinting, 0.13 without potions).
         *
         * @return the push taken early (marked), or null
         */
        public synchronized PendingVelocity findEarly(double dx, double dy, double dz, TransactionTracker tracker,
                                                      double tolerance, double horizontal) {
            long acked = tracker.ackedSeq();
            // In the air the knockback's vertical is the one the server believes the player has (it tells nothing):
            // only hits taken on the ground, 0.36-0.40 upward, which no normal movement repeats.
            for (PendingVelocity p : list) {
                if (p.kind != Kind.SET || p.graded || p.early || p.y < 0.1 || acked >= p.beforeSeq) {
                    continue;
                }
                if (Math.abs(dy - p.y) <= tolerance && Math.hypot(dx - p.x, dz - p.z) <= horizontal
                        && !explainedByPossible(dx, dy, dz, acked, tolerance, horizontal)) {
                    p.early = true;
                    for (PendingVelocity q : list) {
                        if (!q.graded) {
                            q.fallback = true;
                        }
                    }
                    // this is the tick of the push: a candidate for the engine already now
                    p.active = true;
                    p.closing = false;
                    return p;
                }
            }
            return null;
        }

        /**
         * A knockback the client CAN already have (it answered the PING sent before it) explains the same
         * movement: an old knockback that arrived late (out-of-phase transactions) when another nearly
         * identical one was sent. Then it is not evidence.
         */
        private boolean explainedByPossible(double dx, double dy, double dz, long acked, double tolerance,
                                            double horizontal) {
            for (PendingVelocity q : list) {
                if (q.kind == Kind.SET && acked >= q.beforeSeq && Math.abs(dy - q.y) <= tolerance
                        && Math.hypot(dx - q.x, dz - q.z) <= horizontal) {
                    return true;
                }
            }
            return false;
        }

        /** Copy of the pushes active in this tick. */
        public synchronized List<PendingVelocity> active() {
            List<PendingVelocity> out = new ArrayList<>(2);
            for (PendingVelocity p : list) {
                if (p.active) {
                    out.add(p);
                }
            }
            return out;
        }

        /** The pushes that close their window in this tick (to be judged). */
        public synchronized List<PendingVelocity> closing() {
            List<PendingVelocity> out = new ArrayList<>(1);
            for (PendingVelocity p : list) {
                if (p.closing) {
                    out.add(p);
                }
            }
            return out;
        }

        /**
         * The pushes in the WIDE window (20 movements from the send), active or
         * not: candidates for the vertical.
         */
        public synchronized List<PendingVelocity> recent() {
            List<PendingVelocity> out = new ArrayList<>(2);
            for (PendingVelocity p : list) {
                if (p.movesSinceCreated <= LOOSE_WINDOW) {
                    out.add(p);
                }
            }
            return out;
        }

        synchronized void cleanup() {
            for (PendingVelocity p : list) {
                if (p.closing) {
                    p.graded = true;
                    p.closing = false;
                    p.active = false;
                }
            }
            list.removeIf(p -> p.graded && p.movesSinceCreated > LOOSE_WINDOW);
        }

        /** true if there is a push still to be judged (needed for wall sampling). */
        public synchronized boolean hasUngraded() {
            for (PendingVelocity p : list) {
                if (!p.graded) {
                    return true;
                }
            }
            return false;
        }

        public synchronized boolean isEmpty() {
            return list.isEmpty();
        }

        /** v9.4: maximum {horizontal, vertical} among the pushes still to be judged (wall sampling). */
        public synchronized double[] maxUngraded() {
            double h = 0.0;
            double y = 0.0;
            for (PendingVelocity p : list) {
                if (!p.graded) {
                    h = Math.max(h, p.horizontal());
                    y = Math.max(y, p.y);
                }
            }
            return new double[]{h, y};
        }

        public synchronized void clear() {
            list.clear();
        }
    }
}
