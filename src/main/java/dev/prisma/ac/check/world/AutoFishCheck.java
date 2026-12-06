package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.util.Clock;

/**
 * AutoFish, the rod pulled in by a module as soon as a fish bites.
 *
 * <p>The bite is decided by the server ({@code FishingHook.catchingFish}): the Bukkit listener receives
 * {@code PlayerFishEvent} BITE before the splash sound, the particles and the bobber data that make the client
 * show it, and sends a marked PING right there. The client answers the PING when it processes the bite packets, at
 * the start of a frame and before that frame's ticks; the pull is a {@code USE_ITEM} with the rod in hand, sent from
 * a tick. On a client with END TICK (1.21.2+) the reaction is counted in client ticks between the two: network and
 * server lag stay out of it. 0 = the pull went out in the first tick after the client got the bite.
 *
 * <p>A person who reacts sees the bobber sink or hears the splash and needs at least 150 ms, 3 ticks or more. A
 * person who watches the wake can also time the pull to the fish reaching the bobber (it always comes at the same
 * speed) and then pulls within 0-1 ticks quite often: a quick reaction alone is no proof. What a hand never does is
 * hit the same tick count again and again: the click falls anywhere inside a tick, so even a very steady hand
 * spreads over two or three counts. A module pulls in the first tick, or after a delay set in its options, always
 * the same count, and never early. Over the last {@code window} outcomes, all of them reactions (no early pull, no
 * missed bite, no other outcome):
 * <ul>
 *   <li>at least {@code sameNeed} of them on the same tick count (instant module, fixed delay);</li>
 *   <li>or at least {@code fastNeed} of {@code fastTicks} ticks or less (factory: 15 in the first tick, an instant
 *       module that now and then lands one tick late; above {@code window} = off).</li>
 * </ul>
 * Each suspicious window adds 1 (2 if both), every other outcome takes {@code decay} away; above
 * {@code maxBuffer} = flag.
 *
 * <p>A frozen client (one slow frame right after the bite) runs no tick while the hand already clicks; the click
 * then goes out with the first tick after the freeze. A pull of 1 tick or less that reached the server more than
 * {@code stallMs} after the PONG is such a case and is not counted (PONG and pull travel on the same connection, so
 * the gap is client time).
 *
 * <p>Clients without END TICK (before 1.21.2, also through ViaVersion): only the server time between the PONG and
 * the pull, with the network in between; a reaction counts as fast below {@code legacyFastMs} and only
 * {@code fastNeed} judges them, so with the factory values they are hardly ever flagged (a network that bunches the
 * PONG and the pull would make a hand look instant). Bedrock is not judged. Pulls without a bite (rod pulled in empty, bobber hooked to
 * an entity) and bites older than 4 s are not reactions.
 *
 * <p>Known limits: a random delay (for example 0-10 or 4-8 ticks) spreads like a hand and is not caught by the
 * reaction alone; a module that now and then pulls early or lets a fish go on purpose clears its window (it pays
 * for it in fish).
 */
public final class AutoFishCheck extends Check {

    /** Outcomes in the window: a reaction in client ticks (0 or more), or one of these. */
    static final int EARLY = -1;
    static final int MISSED = -2;
    static final int LEGACY_FAST = -3;
    static final int LEGACY_SLOW = -4;

    private static final int MAX_WINDOW = 64;
    /** The nibble lasts at most 40 ticks (2 s): a pull later than this belongs to nothing. */
    private static final long STALE_MS = 4000L;
    /** A pull this close to the bite (in ticks) that took longer than stallMs is a frozen client. */
    private static final long STALL_TICKS = 1L;
    /** Tick counts above this share the last slot of the histogram (the nibble is over long before). */
    private static final int MAX_TICKS = 63;

    /** The PING sent with the pending bite; 0 = no bite pending. */
    private int marker;
    private boolean rodMain;
    private boolean rodOff;
    private long biteAt;
    private boolean acked;
    private long ackTick;
    private long ackAt;
    /** The fish is swimming toward the bobber (LURED) and has not bitten yet. */
    private boolean lured;

    private final int[] window = new int[MAX_WINDOW];
    private int size;
    private int head;

    public AutoFishCheck(PlayerData data) {
        super(data, "World", "autofish");
    }

    /** Main thread, before the PING: false = no need to send one (check off, Bedrock). */
    public boolean wantsBite() {
        return isEnabled() && !data.isBedrockClient();
    }

    /**
     * Main thread: the server has just decided a bite. {@code marker} = the PING sent right after (0 if it did not
     * go out); {@code rodMain}/{@code rodOff} = the hands holding a fishing rod.
     */
    public synchronized void onBite(int marker, boolean rodMain, boolean rodOff) {
        lured = false;
        if (marker == 0 || (!rodMain && !rodOff)) {
            this.marker = 0;
            return;
        }
        this.marker = marker;
        this.rodMain = rodMain;
        this.rodOff = rodOff;
        this.biteAt = Clock.millis();
        this.acked = false;
    }

    /** Netty thread: one of our PONGs. The bite's one says when the client got it. */
    public synchronized void onPong(int id, long clientTick) {
        if (marker != 0 && id == marker && !acked) {
            acked = true;
            ackTick = clientTick;
            ackAt = Clock.millis();
        }
    }

    /** Netty thread: USE_ITEM. With a bite pending and the rod in that hand, it is the pull. */
    public void onUseItem(boolean offHand, long clientTick) {
        int outcome;
        synchronized (this) {
            if (marker == 0 || !(offHand ? rodOff : rodMain)) {
                return;
            }
            marker = 0;
            long now = Clock.millis();
            if (now - biteAt > STALE_MS) {
                return;
            }
            if (!acked) {
                // pulled before the client got the bite: on the particles, or by luck
                outcome = EARLY;
            } else if (data.supportsTickEnd()) {
                long ticks = Math.max(0L, Math.min(10_000L, clientTick - ackTick));
                if (ticks <= STALL_TICKS && now - ackAt > setting("stallMs", 150.0)) {
                    // Few ticks but a long time: the client froze right after it got the bite (a slow frame).
                    // A hand had the time to hear the splash and click during the freeze, and the click went out
                    // with the first tick after it. Not a reaction to count.
                    return;
                }
                outcome = (int) ticks;
            } else {
                outcome = now - ackAt < setting("legacyFastMs", 30.0) ? LEGACY_FAST : LEGACY_SLOW;
            }
        }
        record(outcome);
    }

    /** Netty thread: the held slot changed; the pending bite is no longer judged. */
    public synchronized void onSlotChange() {
        marker = 0;
    }

    /** Main thread: the fish started swimming toward the bobber (LURED). */
    public synchronized void onLured() {
        lured = true;
    }

    /** Main thread: the bite ended without a pull (FAILED_ATTEMPT). */
    public void onMissed() {
        boolean pending;
        synchronized (this) {
            pending = marker != 0;
            marker = 0;
            lured = false;
        }
        if (pending) {
            record(MISSED);
        }
    }

    /** Main thread: rod pulled in empty (REEL_IN). While the fish was coming closer, it is an early pull. */
    public void onReelIn() {
        boolean early;
        synchronized (this) {
            early = lured;
            lured = false;
            marker = 0;
        }
        if (early) {
            record(EARLY);
        }
    }

    /** Main thread: any other end of the fishing (new cast, catch, bobber on the ground or on an entity). */
    public synchronized void onFishingOver() {
        marker = 0;
        lured = false;
    }

    private void record(int outcome) {
        if (!isEnabled()) {
            return;
        }
        double add = 0.0;
        String info = null;
        synchronized (this) {
            window[head] = outcome;
            head = (head + 1) % MAX_WINDOW;
            size = Math.min(size + 1, MAX_WINDOW);
            int w = (int) Math.max(4, Math.min(MAX_WINDOW, setting("window", 16.0)));
            if (size < w) {
                return;
            }
            int fastTicks = (int) setting("fastTicks", 0.0);
            int[] counts = new int[MAX_TICKS + 1];
            int fast = 0;
            int evidence = 0;
            int ticks = 0;
            int min = Integer.MAX_VALUE;
            int max = Integer.MIN_VALUE;
            for (int i = 0; i < w; i++) {
                int v = window[(head - 1 - i + MAX_WINDOW) % MAX_WINDOW];
                if (v >= 0) {
                    ticks++;
                    counts[Math.min(v, MAX_TICKS)]++;
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                    if (v <= fastTicks) {
                        fast++;
                    }
                } else if (v == LEGACY_FAST) {
                    fast++;
                } else if (v == EARLY || v == MISSED) {
                    evidence++;
                }
            }
            int mode = 0;
            for (int t = 1; t <= MAX_TICKS; t++) {
                if (counts[t] > counts[mode]) {
                    mode = t;
                }
            }
            boolean quick = fast >= setting("fastNeed", 15.0);
            boolean same = ticks == w && counts[mode] >= setting("sameNeed", 16.0);
            if (evidence == 0 && (quick || same)) {
                add = (quick ? 1.0 : 0.0) + (same ? 1.0 : 0.0);
                info = (quick ? Lang.t("reazioni entro " + fastTicks + " tick: " + fast + " su " + w,
                        "reactions within " + fastTicks + " ticks: " + fast + " of " + w) : "")
                        + (quick && same ? ", " : "")
                        + (same ? Lang.t(counts[mode] + " reazioni su " + w + " sempre a " + mode + " tick",
                        counts[mode] + " reactions of " + w + " always at " + mode + " ticks") : "")
                        + (ticks > 0 ? Lang.t(" (tick " + min + "-" + max + ")",
                        " (ticks " + min + "-" + max + ")") : "")
                        + Lang.t(", nessun tiro anticipato o abboccata persa", ", no early pull or missed bite");
            }
        }
        if (add > 0.0) {
            increaseBuffer(add, setting("maxBuffer", 3.0), info);
        } else {
            decreaseBuffer(setting("decay", 0.25));
        }
    }
}
