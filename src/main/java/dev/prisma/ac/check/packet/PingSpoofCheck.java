package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CHECK - Ping spoof (0.12): keepalive replies deliberately held back.
 *
 * <h3>Why it matters</h3>
 * The ping seen by the server, by staff and by this anticheat comes from
 * keepalives. Many checks widen their windows with ping (attribute
 * hold-back, teleports, hits through walls) and reach A goes
 * silent above 400 ms. A client that replies to keepalives late buys itself
 * all that tolerance without having real lag.
 *
 * <h3>How it shows</h3>
 * The vanilla client replies to a keepalive as soon as it receives it, on the
 * network thread; it replies to the transaction PING only when the main thread
 * processes it (up to a frame later). Right after every keepalive a
 * transaction is sent, on the same channel: the keepalive reply must arrive
 * BEFORE the transaction reply. If it arrives after it, and by at least
 * {@code minLateMs}, it was held back.
 *
 * The only vanilla case in the reverse order is a frozen game (window
 * dragged on Windows): the client sends the keepalive back at the end of the
 * stall, but in the same frame as the transaction, less than a millisecond apart.
 * Keepalives arrive every 15 seconds: several cases are needed, and the buffer
 * goes down with every clean reply.
 *
 * With {@code useRealPing: 1}, as long as the player holds back keepalives the
 * checks use the ping measured with transactions. No Bedrock (Geyser
 * answers PINGs on its own).
 *
 * <h3>B - PINGs held back, nothing else (0.12.1)</h3>
 * LiquidBounce's PingSpoof holds back keepalives AND PINGs together (the order
 * between the two stays correct, A does not see it) and lets everything else through,
 * knockback included. The client applies the push right away and replies to the PING
 * sent BEFORE it half a second later. Vanilla processes packets in
 * order: it cannot have a push in the movement before the reply to that
 * PING. It is recognized by the vertical, which in the push tick is
 * exactly the push's own ({@code earlyTolerance}). Before, it was
 * velocity that flagged "presa 0%" (0% taken), because it judged the wrong ticks.
 */
public final class PingSpoofCheck extends Check {

    /** pending keepalives: id -> {sent (ms), transaction behind it, its send time (ms)}. */
    private final Map<Long, long[]> pending = new ConcurrentHashMap<>();

    private volatile long lastRealRtt = -1L;
    private volatile long lastDeclaredRtt = -1L;
    private volatile boolean holding;
    private volatile int judged;
    private volatile int late;

    public PingSpoofCheck(PlayerData data) {
        super(data, "Packet", "pingspoof");
    }

    /** Netty thread, after the actual send of the keepalive and of the transaction sent right behind it. */
    public void onKeepAliveSent(long id, long now, int marker) {
        pending.put(id, new long[]{now, marker});
        if (pending.size() > 32) {
            pending.values().removeIf(p -> now - p[0] > 120_000L);
        }
    }

    /** Netty thread: the client's reply to a keepalive. */
    public void onKeepAliveResponse(long id, long now) {
        long[] sent = pending.remove(id);
        if (sent == null || !judgeable()) {
            return;
        }
        long declared = now - sent[0];
        lastDeclaredRtt = declared;
        long ack = sent[1] == 0L ? 0L : data.getTransactions().markerAckTime((int) sent[1]);
        judged++;
        if (ack == 0L) {
            // the transaction has not come back yet: the keepalive arrived first, as in vanilla
            holding = false;
            decreaseBuffer(setting("reward", 0.5));
            return;
        }
        lastRealRtt = Math.max(0L, ack - sent[0]);
        long lateMs = now - ack;
        if (lateMs < (long) setting("minLateMs", 100.0)) {
            holding = false;
            decreaseBuffer(setting("reward", 0.5));
            return;
        }
        late++;
        holding = true;
        increaseBuffer(1.0, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("keepalive trattenuto: risposta ", "keepalive held back: reply ") + lateMs
                + dev.prisma.ac.gui.Lang.t(" ms DOPO la transazione partita subito dietro (ping dichiarato ", " ms AFTER the transaction sent right behind it (declared ping ") + declared
                + dev.prisma.ac.gui.Lang.t(" ms, vero ", " ms, real ") + lastRealRtt + " ms)");
    }

    private double bufferB;
    private volatile int early;
    private volatile long lastEarlyAt = Long.MIN_VALUE / 2;

    /** B: maximum offset between the movement's vertical and the push's. */
    public double earlyTolerance() {
        return setting("earlyTolerance", 0.001);
    }

    /**
     * B, Netty thread: the movement already contains {@code push}, but the client has not yet replied to the PING
     * sent before it; {@code unanswered} PINGs are still unanswered.
     */
    public void onEarlyKnockback(dev.prisma.ac.data.PendingVelocity push, long unanswered) {
        if (!judgeable()) {
            return;
        }
        early++;
        long now = dev.prisma.ac.util.Clock.millis();
        // the buffer halves every halfLifeB: with PingSpoof on, cases arrive every few seconds, a
        // rare coincidence (out-of-phase transactions on the server) does not add up with the next one ten minutes later
        double halfLife = Math.max(1000.0, setting("halfLifeBMs", 30000.0));
        bufferB = bufferB * Math.pow(0.5, Math.max(0L, now - lastEarlyAt) / halfLife) + 1.0;
        lastEarlyAt = now;
        String info = dev.prisma.ac.gui.Lang.t("B: knockback applicato prima di rispondere al PING partito prima di lui (", "B: knockback applied before answering the PING sent before it (") + unanswered
                + dev.prisma.ac.gui.Lang.t(" PING senza risposta, ~", " PINGs unanswered, ~") + unanswered * 50L + dev.prisma.ac.gui.Lang.t(" ms trattenuti)", " ms held back)");
        data.debug("&7pingspoof buffer B: " + dev.prisma.ac.math.MathUtil.round(bufferB, 2) + " " + info);
        if (bufferB > setting("maxBufferB", 1.0)) {
            bufferB = 0.0;
            fail(info);
        }
    }

    /**
     * B: true if recently ({@code heldMs}) a knockback arrived before the reply to the PING that
     * precedes it. The transaction windows do not apply: velocity uses the wide one.
     */
    public boolean pingsHeld(long now) {
        return isEnabled() && now - lastEarlyAt < (long) setting("heldMs", 30000.0);
    }

    /**
     * The ping to use in checks: the keepalive one, or the real one
     * from transactions if the player is holding back keepalives.
     */
    public int correctedPing(int declared) {
        if (holding && lastRealRtt >= 0L && setting("useRealPing", 1.0) >= 0.5 && isEnabled()) {
            return (int) Math.min(declared, lastRealRtt);
        }
        return declared;
    }

    private boolean judgeable() {
        return isEnabled() && data.getTransactions().isWorking()
                // Bedrock (Geyser/Floodgate): Geyser answers PINGs without going through the client
                && data.getUuid().getMostSignificantBits() != 0L;
    }

    /** {keepalives judged, held back, last declared ping, last real ping, knockback before the PING}. */
    public long[] getStats() {
        return new long[]{judged, late, lastDeclaredRtt, lastRealRtt, early};
    }

    public boolean isHolding() {
        return holding;
    }
}
