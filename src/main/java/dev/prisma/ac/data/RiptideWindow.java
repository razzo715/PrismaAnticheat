package dev.prisma.ac.data;

/**
 * the window in which the old engine's movement checks leave a Riptide launch alone.
 *
 * <p>Before, the window was only the server's flag ({@code LivingEntity.isAutoSpinAttack}), sampled on the main
 * thread every 2 ticks ({@link MovementContext#riptiding}). The server raises it only after it has run the release
 * (TridentItem.releaseUsing, on the main thread), while the movements of the launch are judged on the network thread
 * as soon as they arrive: the first ticks of a launch were judged with normal physics (highjump, step, fly,
 * simulation, prediction, lowhop, fastfall and speed flagged them).
 *
 * <p>Now the window also opens on the movement that reads the RELEASE_USE, when the exact engine's look at the
 * release says the client may have launched (a Riptide trident in the hand of the use, used long enough, water or
 * rain: see ExactEngine#decideRelease). The window is the sampled flag OR this one, so it only grows. It ends:
 * <ul>
 *   <li>after the server's flag was seen on and then off, once a transaction sent after that is acknowledged (the
 *   movements the client sent while still spinning have arrived);</li>
 *   <li>when the server's flag has not come on after {@link #SURE_SAMPLES} samples taken after the release: the server
 *   runs the release before its next tick and the sampler reads the flag every 2 ticks, so the flag of a real launch
 *   is on by the second sample (2-4 server ticks). A server that does not launch (event cancelled, a dry column for
 *   it) leaves nothing to exempt;</li>
 *   <li>except for a release the engine could not tell (use count unknown, water or rain uncertain, a hand that may
 *   have changed) with riptidephysics on: there the client may have launched alone, and the window stays while the
 *   exact engine explains the release tick with the launch's push and every tick after it within 1e-3. It closes
 *   before the first movement after a tick it did not explain (that tick itself was already in the window).</li>
 * </ul>
 * In every case it lasts at most the spin plus the ping margin from the release, the transaction ping counted up to
 * {@link #MAX_PING}: a client that holds back its transactions, or a player the sampler does not read, cannot keep it
 * open (the sampled flag still counts on its own). A new release opens it again. All on the network thread (the
 * movements of one player).
 */
public final class RiptideWindow {

    /** Samples of the server's flag after a release before the window closes without it (see the class). */
    static final int SURE_SAMPLES = 2;

    /**
     * The most of the transaction ping (ms) the window's end counts: at most 2.3 s from the release (the spin, this,
     * 300 ms). The window starts at the movement of the release and the spin's movements follow it at the client's
     * tick rate: a ping does not delay them, only jitter and stalls do. A client that holds back its acknowledgements
     * raises the measured ping without limit, and after a real launch it would keep the old engine's checks away
     * until then. Not N ticks after the server's flag goes off instead: the spin's last movements that a stall
     * delayed past those ticks would be judged with normal physics (false flags on the launch); the acknowledgement
     * keeps them in order. The exact engine's own spin window counts all the ping.
     */
    public static final long MAX_PING = 1000L;

    private boolean open;
    private boolean sure;
    private boolean modelOn;
    private boolean serverSeen;
    private int samplesAtRelease;
    private long until;
    /** The transaction whose acknowledgement closes the window after the server's flag went off; -1: not yet. */
    private long closeAtAck = -1L;
    /** The exact engine explained the release tick with the launch's push and every tick after it, so far. */
    private boolean exactLaunch;
    /** The next exact verdict is the release tick's. */
    private boolean exactFirst;

    /**
     * A release read by this movement after which the client may have launched: {@code sure} when the exact engine
     * is sure of the launch conditions, {@code modelOn} riptidephysics on (the exact engine models the launch),
     * {@code until} the end of the spin with the ping margin (ms), {@code samples} the sampler's count of the server's
     * flag ({@link MovementContext#riptideSamples}).
     */
    public void onRelease(boolean sure, boolean modelOn, long until, int samples) {
        open = true;
        this.sure = sure;
        this.modelOn = modelOn;
        this.until = until;
        serverSeen = false;
        samplesAtRelease = samples;
        closeAtAck = -1L;
        exactLaunch = false;
        exactFirst = true;
    }

    /**
     * Every movement, before the engines: whether the window holds this tick. {@code sampled} the server's flag as
     * last sampled, {@code samples} the sampler's count, {@code sentSeq} and {@code ackedSeq} the transactions.
     */
    public boolean update(boolean sampled, int samples, long now, long sentSeq, long ackedSeq) {
        if (sampled) {
            serverSeen |= open;
            closeAtAck = -1L;
            return true;
        }
        if (!open) {
            return false;
        }
        if (now > until) {
            open = false;
        } else if (serverSeen) {
            if (closeAtAck < 0L) {
                closeAtAck = sentSeq;
            }
            if (ackedSeq >= closeAtAck) {
                open = false;
            }
        } else if (samples - samplesAtRelease >= SURE_SAMPLES && (sure || !modelOn || !exactLaunch)) {
            open = false;
        }
        return open;
    }

    /**
     * Every movement, after the exact engine: {@code explained} the tick was judged within 1e-3, {@code pushed} by a
     * candidate with the launch's push (the release tick's must be).
     */
    public void onExactTick(boolean explained, boolean pushed) {
        if (!open) {
            return;
        }
        if (exactFirst) {
            exactFirst = false;
            exactLaunch = explained && pushed;
        } else {
            exactLaunch &= explained;
        }
    }

    /** Whether a release window is open (the sampled flag aside). */
    public boolean isOpen() {
        return open;
    }

    /** Whether the server's flag came on for the release of the open window: the launch is the server's too. */
    public boolean serverLaunched() {
        return open && serverSeen;
    }
}
