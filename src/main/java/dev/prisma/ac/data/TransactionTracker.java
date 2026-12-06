package dev.prisma.ac.data;

import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The "transactions": a clock shared between server and client.
 *
 * <h3>The idea (from Grim's design, rewritten from scratch)</h3>
 * The server sends the client a PING packet with a number; the vanilla client
 * sends it back as a PONG as soon as it processes it. Since the client processes
 * packets IN THE ORDER in which they arrive, the PONG says something precise:
 * "the client has processed everything you sent it before this
 * PING". Hence two uses:
 * <ul>
 *   <li><b>knockback</b>: a PING right after the velocity packet tells
 *       the EXACT tick in which the client received the knockback. Before, the
 *       velocity check looked at "the 3 ticks after sending", which with real ping
 *       are often ticks BEFORE the knockback: false positives with high ping and
 *       partial antiknockback invisible with low ping;</li>
 *   <li><b>timer</b>: the moment the server sent the last confirmed PING
 *       is a reliable lower bound of the client's clock, which cannot be
 *       faked and does not suffer from lag spikes.</li>
 * </ul>
 *
 * <h3>Why the order is recorded at the actual send</h3>
 * PINGs leave from two threads (the main thread every tick, Netty after every
 * push). The order in which they end up on the wire is NOT the order in which
 * they were created. This is why the sequence number is assigned in
 * {@link #onPingSent}, called from the packet send event: that is the
 * real order on the wire, the same in which the client will process them.
 *
 * <h3>Cost</h3>
 * One 9-byte packet per player per tick, written without flush (it goes out
 * together with the other packets of the tick). It is the same order of magnitude
 * as what prediction anticheats do.
 */
public final class TransactionTracker {

    /** The ids are negative, in the short range: vanilla only uses positive ones. */
    private final AtomicInteger counter = new AtomicInteger(0);

    /** Id -> sequence on the wire, assigned at the actual send. */
    private final Map<Integer, long[]> sentById = new ConcurrentHashMap<>();
    /** Ids we emitted that have not yet gone through the send event. */
    private final Map<Integer, Boolean> ours = new ConcurrentHashMap<>();

    /** Sequence of the last PING that went over the wire. */
    private volatile long lastSentSeq;
    /** Highest sequence confirmed by the client. */
    private volatile long ackedSeq;
    /** Instant (nanos) at which the last confirmed PING left. */
    private volatile long ackedSentNanos;
    /** Last time (ms) one of our PONGs arrived. */
    private volatile long lastPongAt;
    /** Timer C: when the confirmed PONG arrived, and the arrival times of the last 64 PONGs (a ring). */
    private volatile long ackedArrivalNanos;
    private final long[] pongArrivals = new long[64];
    private volatile long pongCount;
    /**
     * 0.12.1 (fakelag): minimum PING response time in the current second and in the last closed one. The time
     * starts when the PING actually goes out on the wire (see {@link #onPingOnWire}), not when it is written:
     * since 1.20.2 the server holds writes until the tick end, and the tick time is not the client's.
     */
    private long rttWindowStartNanos;
    private long rttWindowMinNanos = Long.MAX_VALUE;
    private volatile double lastMinRttMs = -1.0;

    private volatile User user;

    public void setUser(User user) {
        if (user != null) {
            this.user = user;
        }
    }

    /**
     * Id base for 1.17+ clients: an integer OUTSIDE the short range.
     *
     * Why it matters: other plugins send PINGs too. Grim, for example,
     * uses negative shorts (-1, -2, -3...), i.e. EXACTLY the same ids
     * this class used. With two anticheats on the server, each one received
     * the other's PONGs as if they were its own: confirmations arrived out of
     * phase, the knockback window opened in the wrong tick, and the knockback
     * jump looked like flying. With a range of its own they don't collide.
     */
    private static final int MODERN_BASE = 0x50520000;

    /** Id of the next PING. */
    private int nextId(User current) {
        int n = counter.incrementAndGet();
        boolean modern = true;
        try {
            com.github.retrooper.packetevents.protocol.player.ClientVersion version = current.getClientVersion();
            modern = version == null
                    || version.isNewerThanOrEquals(com.github.retrooper.packetevents.protocol.player.ClientVersion.V_1_17);
        } catch (Throwable ignored) {
            // unknown version: assume modern
        }
        if (modern) {
            return MODERN_BASE + (n & 0xFFFF);
        }
        // Old clients (ViaVersion): the PING becomes a window
        // confirmation with a short id. The lower half of the negative shorts is used,
        // far from the first ids that other plugins use.
        return -16384 - (n & 0x3FFF);
    }

    /**
     * Writes a PING. Callable from any thread: the sequence number
     * is assigned only when the packet actually passes through the encoder.
     *
     * @return the PING id, 0 if it did not go out.
     */
    public int send() {
        User current = this.user;
        if (current == null) {
            return 0;
        }
        try {
            if (current.getEncoderState() != ConnectionState.PLAY) {
                return 0;
            }
            int id = nextId(current);
            ours.put(id, Boolean.TRUE);
            current.writePacket(new WrapperPlayServerPing(id));
            return id;
        } catch (Throwable ignored) {
            // The channel can close between the check and the write: a
            // lost PING breaks nothing, another one is sent on the next tick.
            return 0;
        }
    }

    /** "Marked" ids: for these we want to know the exact instant of the response. */
    private final Map<Integer, Boolean> marked = new ConcurrentHashMap<>();
    private final Map<Integer, Long> markerAcks = new ConcurrentHashMap<>();

    /**
     * Sends a PING whose response instant is remembered. Called RIGHT
     * AFTER sending something to the client (an inventory change, for
     * example): the PONG says when the client saw it.
     *
     * @return the id to pass to {@link #markerAckTime}, 0 if it did not go out.
     */
    public int sendMarker() {
        int id = send();
        if (id != 0) {
            mark(id);
        }
        return id;
    }

    /**
     * 0.12.1: ids restart every 65536 PINGs (about an hour of play). The saved response of an old PING with
     * the same id stayed in markerAcks: after an hour markerAckTime answered with the instant from 50 minutes
     * earlier, and pingspoof saw "keepalive trattenuto di 3.123.151 ms" (keepalive held back) at every keepalive
     * (totem and inventory also read wrong times). Every new marker clears the old response of its id.
     */
    private void mark(int id) {
        markerAcks.remove(id);
        marked.put(id, Boolean.TRUE);
        if (marked.size() > 64) {
            marked.clear();
            markerAcks.clear();
        }
        if (markerAcks.size() > 256) {
            long cutoff = dev.prisma.ac.util.Clock.millis() - 120_000L;
            markerAcks.values().removeIf(at -> at < cutoff);
        }
    }

    /** Instant (ms) at which the client answered the marked PING; 0 if not yet. */
    public long markerAckTime(int id) {
        Long at = markerAcks.get(id);
        return at == null ? 0L : at;
    }

    /** From the send event: the PING is on the wire now. */
    public void onPingSent(int id) {
        if (ours.remove(id) == null) {
            return;
        }
        long seq = ++lastSentSeq;
        sentById.put(id, new long[]{seq, dev.prisma.ac.util.Clock.nanos(), 0L});
        // Cleanup: if the client does not answer something, don't accumulate.
        if (sentById.size() > 2000) {
            long cutoff = dev.prisma.ac.util.Clock.nanos() - 60_000_000_000L;
            sentById.values().removeIf(v -> v[1] < cutoff);
        }
    }

    /**
     * 0.12.1: the PING {@code id} went out on the wire just now (after the channel flush: called from the
     * packet's "after send" tasks). Same thread as the PONG.
     */
    public void onPingOnWire(int id, long nanos) {
        long[] entry = sentById.get(id);
        if (entry != null && entry.length > 2) {
            entry[2] = nanos;
        }
    }

    /**
     * From the client's PONG.
     *
     * @return the confirmed sequence, or -1 if the PONG was not ours
     *         (in that case the event must NOT be cancelled).
     */
    public long onPong(int id) {
        long[] entry = sentById.remove(id);
        if (entry == null) {
            return -1L;
        }
        lastPongAt = dev.prisma.ac.util.Clock.millis();
        if (marked.remove(id) != null) {
            markerAcks.put(id, lastPongAt);
        }
        long nowNanos = dev.prisma.ac.util.Clock.nanos();
        pongArrivals[(int) (pongCount & (pongArrivals.length - 1))] = nowNanos;
        pongCount++;
        if (nowNanos - rttWindowStartNanos >= 1_000_000_000L) {
            lastMinRttMs = rttWindowMinNanos == Long.MAX_VALUE ? -1.0 : rttWindowMinNanos / 1_000_000.0;
            rttWindowStartNanos = nowNanos;
            rttWindowMinNanos = Long.MAX_VALUE;
        }
        // only the PINGs whose actual departure time is known (without it, the server tick would be counted too)
        if (entry.length > 2 && entry[2] > 0L) {
            long rtt = nowNanos - entry[2];
            if (rtt >= 0L && rtt < rttWindowMinNanos) {
                rttWindowMinNanos = rtt;
            }
        }
        if (entry[0] > ackedSeq) {
            long previous = ackedSeq;
            ackedSeq = entry[0];
            ackedSentNanos = entry[1];
            ackedArrivalNanos = nowNanos;
            outOfOrderAgainst = -1L;
            skippedByLast = entry[0] - previous > 1L ? resolveSkipped(previous, entry[0]) : 0;
        } else {
            // 0.12: the response to a PING older than the last confirmed one.
            // The vanilla client answers in order: here someone has reshuffled them.
            outOfOrderAgainst = ackedSeq;
            skippedByLast = 0;
        }
        return entry[0];
    }

    /**
     * 0.12.1: the PINGs sent between the old confirmed one and this one and still without a response. The
     * vanilla client answers all of them and in order: if it answers a newer one, it has processed those and
     * kept the response to itself. Whoever does it on purpose skips the "marked" PING (totem, inventory) and
     * those checks no longer knew when to judge: now the marked one counts as seen now. They stay in sentById:
     * if the response arrives later, it is also out of order.
     */
    private int resolveSkipped(long from, long to) {
        int skipped = 0;
        long now = lastPongAt;
        for (Map.Entry<Integer, long[]> e : sentById.entrySet()) {
            long seq = e.getValue()[0];
            if (seq > from && seq < to) {
                skipped++;
                if (marked.remove(e.getKey()) != null) {
                    markerAcks.put(e.getKey(), now);
                }
            }
        }
        return skipped;
    }

    /** How many PINGs the last PONG skipped (see {@link #resolveSkipped}). Same thread as the PONG. */
    private volatile int skippedByLast;

    public int skippedByLast() {
        return skippedByLast;
    }

    /** Newest sequence already confirmed, if the last PONG arrived out of order. */
    private volatile long outOfOrderAgainst = -1L;

    /**
     * 0.12: after {@link #onPong}, the newest sequence the client had
     * already confirmed when this old PONG arrived; -1 if the PONG
     * was in order. Same thread as the PONG.
     */
    public long outOfOrderAgainst() {
        return outOfOrderAgainst;
    }

    /**
     * ONLY for the bench (no network): a transaction that goes out and,
     * if {@code ack}, comes back immediately. Returns its sequence.
     */
    public long simulateForTest(boolean ack) {
        long seq = ++lastSentSeq;
        if (ack) {
            ackedSeq = seq;
            lastPongAt = dev.prisma.ac.util.Clock.millis();
        }
        return seq;
    }

    /**
     * ONLY for the bench (no network): "writes" a PING and returns its
     * id; then the bench calls {@link #onPingSent} and {@link #onPong} as
     * the real listeners would.
     */
    public int createForTest() {
        int id = MODERN_BASE + (counter.incrementAndGet() & 0xFFFF);
        ours.put(id, Boolean.TRUE);
        return id;
    }

    /** ONLY for the bench: like {@link #createForTest}, but marked (see {@link #sendMarker}). */
    public int createMarkerForTest() {
        int id = createForTest();
        mark(id);
        return id;
    }

    /** ONLY for the bench: sets the counter to {@code n}, to test ids that wrap around. */
    public void setCounterForTest(int n) {
        counter.set(n);
    }

    /** Sequence of the last PING that went over the wire (real order). */
    public long lastSentSeq() {
        return lastSentSeq;
    }

    public long ackedSeq() {
        return ackedSeq;
    }

    /**
     * 0.12.1: the minimum, over the last closed second, of the time between sending a PING and its response
     * (ms); -1 if there is none. The client answers on the next frame: the minimum over about twenty PINGs is
     * almost the network ping, plus whatever the client adds on purpose (fakelag).
     */
    public double minRttMs() {
        return lastMinRttMs;
    }

    /** Lower bound of the client's clock, in server nanos. */
    public long ackedSentNanos() {
        return ackedSentNanos;
    }

    /**
     * When the PONG of {@link #ackedSentNanos} arrived (server nanos): the client answered it no later than
     * this. Same thread as the PONG.
     */
    public long ackedArrivalNanos() {
        return ackedArrivalNanos;
    }

    /** How many of our PONGs have arrived so far (in or out of order). Same thread as the PONG. */
    public long pongCount() {
        return pongCount;
    }

    /**
     * Arrival time (server nanos) of PONG number {@code n} (0 = the first, {@link #pongCount()} - 1 = the last);
     * 0 if it is not among the last 64. Same thread as the PONG.
     */
    public long pongArrivalNanos(long n) {
        long count = pongCount;
        if (n < 0L || n >= count || count - n > pongArrivals.length) {
            return 0L;
        }
        return pongArrivals[(int) (n & (pongArrivals.length - 1))];
    }

    /**
     * true if the player is answering the PINGs. If not (client just
     * joined, huge lag, odd proxies) whoever depends on transactions falls
     * back to the method without them, instead of making up data.
     */
    public boolean isWorking() {
        return dev.prisma.ac.util.Clock.millis() - lastPongAt < 3000L;
    }
}
