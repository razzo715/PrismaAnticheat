package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Blink / FakeLag (0.12): packets held back by the client.
 *
 * <h3>What the modules do</h3>
 * LiquidBounce's BlinkManager (0.37 and 0.40) queues ALL outgoing
 * packets: movements, tick ends, replies to PINGs and to
 * keepalives (only chat and commands get through; a teleport or death
 * empties the queue). Then it releases them all at once:
 * <ul>
 *   <li><b>FakeLag</b> (Combat): holds for 300-600 ms when there is an enemy
 *       within 2-5 blocks, and releases EXACTLY when a hit, a use on a
 *       block or an action goes out (FlushOn), or when a
 *       knockback arrives; then 250 ms of "recoil" without holding;</li>
 *   <li><b>Blink</b> (Player): holds until the player turns it off
 *       (seconds), or AutoReset after N ticks.</li>
 * </ul>
 * On the server you see a silence and then a burst: N tick ends arriving
 * in the same millisecond. A real network lag produces the same burst: the
 * burst alone says nothing. Two details do say something.
 *
 * <h3>A - the hit is in the LAST tick of the burst (FakeLag)</h3>
 * The release is CAUSED by the hit: the queue goes out, then the hit, then the
 * movement and the tick end of the same tick (the recoil lets everything
 * through for 250 ms), in the same millisecond. So the hit always sits
 * between the second-to-last and the last tick end of the burst. With real lag the
 * held ticks are all alike: a hit falls in the last tick of the
 * burst one time in N (in a close fight, one burst in
 * 12-15). Bursts are counted (a silence of at least {@code minHoldMs},
 * at least {@code minBurstTicks} ticks together): {@code minActionHolds} out of
 * {@code sampleHolds} with the hit in the last tick = FakeLag.
 *
 * <h3>B - the client was receiving while holding (Blink)</h3>
 * During a Blink the client keeps RECEIVING: the PING sent by the
 * server during the silence arrives, the client processes it in its tick and queues the
 * PONG in the right place, among the held ticks. In the burst the
 * FIRST of these PONGs is followed by many held tick ends. With a real
 * network lag (which stops both directions) the PING reaches the
 * client after the stall: the PONG is in the first normal tick, followed at
 * most by that tick's tick end ({@code minTicksAfterPong}: 2). With the
 * game frozen (window dragged, GC) the client first processes the
 * backlogged packets and then catches up to 10 ticks: the PONGs come BEFORE
 * all the ticks. What remains is an upload-only stall (Wi-Fi losing an
 * upstream packet): a short burst, with the replies in the middle. This is why B
 * requires silences of at least {@code blinkMs} (1.5 s: a Blink),
 * {@code minBlinks} times within {@code blinkSpanMs}.
 *
 * Only 1.21.2+ clients with the real tick end (time is measured on the
 * tick ends), no Bedrock. Does not punish by default.
 */
public final class BlinkCheck extends Check {

    private static final long NONE = Long.MIN_VALUE / 4;

    // ---- the burst in progress (Netty thread) ----
    private long lastTickEndNs = NONE;
    private boolean inBurst;
    /** The last tick end before the silence and the first one of the burst. */
    private long silenceStartNs;
    private long burstStartNs;
    private int burstTicks;
    /** The first PONG of a PING sent during the silence arrived inside the burst, and how many ticks after it. */
    private boolean silencePong;
    private int ticksAfterPong;
    /** After how many tick ends of the burst the last action arrived (-1: none). */
    private int actionTickIndex = -1;

    // ---- A ----
    private final boolean[] actionRing = new boolean[8];
    private int holdsInSample;
    private double bufferA;
    // ---- B ----
    private final long[] blinks = new long[8];
    private int blinkIndex;

    // ---- statistics (bench, /prisma info) ----
    private int totalHolds;
    private int actionHolds;
    private int interleavedHolds;
    private int longHolds;

    public BlinkCheck(PlayerData data) {
        super(data, "Packet", "blink");
    }

    private boolean judgeable() {
        return data.isModernClient() && data.supportsTickEnd() && !data.isBedrockClient();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case TICK_END:
                onTickEnd();
                break;
            case ATTACK:
            case USE:
            case DIG_START:
                if (inBurst) {
                    actionTickIndex = burstTicks;
                }
                break;
            default:
                break;
        }
    }

    /** Netty thread: one of OUR PONGs, with the instant (nanos) at which its PING was sent. */
    public void onPong(long sentNs) {
        if (!inBurst || silencePong) {
            return;
        }
        if (sentNs > silenceStartNs && sentNs < burstStartNs) {
            // the PING sent during the silence: the client received it and replied
            // while (according to the packets) it was silent
            silencePong = true;
            ticksAfterPong = 0;
        }
    }

    private void onTickEnd() {
        long now = Clock.nanos();
        long last = lastTickEndNs;
        lastTickEndNs = now;
        if (last == NONE || !judgeable() || !isEnabled()) {
            inBurst = false;
            return;
        }
        long gap = now - last;
        long burstGap = (long) (setting("burstGapMs", 25.0) * 1_000_000.0);
        long minHold = (long) (setting("minHoldMs", 250.0) * 1_000_000.0);
        if (inBurst) {
            if (gap <= burstGap) {
                burstTicks++;
                if (silencePong) {
                    ticksAfterPong++;
                }
                return;
            }
            // the burst ended at the last tick end
            closeBurst();
            inBurst = false;
        }
        if (gap >= minHold) {
            inBurst = true;
            silenceStartNs = last;
            burstStartNs = now;
            burstTicks = 1;
            silencePong = false;
            ticksAfterPong = 0;
            actionTickIndex = -1;
        }
    }

    private void closeBurst() {
        if (burstTicks < (int) setting("minBurstTicks", 4.0)) {
            return;
        }
        double silenceMs = (burstStartNs - silenceStartNs) / 1_000_000.0;
        // the hit between the second-to-last and the last tick end of the burst
        boolean actionEnd = actionTickIndex == burstTicks - 1;
        boolean interleaved = silencePong && ticksAfterPong >= (int) setting("minTicksAfterPong", 2.0);
        totalHolds++;
        if (actionEnd) {
            actionHolds++;
        }
        if (interleaved) {
            interleavedHolds++;
        }
        data.debug(dev.prisma.ac.gui.Lang.t("&7blink: raffica di ", "&7blink: burst of ") + burstTicks + dev.prisma.ac.gui.Lang.t(" tick dopo ", " ticks after ") + Math.round(silenceMs) + " ms"
                + (actionEnd ? dev.prisma.ac.gui.Lang.t(" &ccolpo nell'ultimo tick", " &chit in the last tick") : "") + (interleaved ? dev.prisma.ac.gui.Lang.t(" &crisposte ai PING in mezzo", " &cPING replies in between") : ""));
        if (data.recentlyTeleported() || data.isInVehicle()) {
            return; // a teleport empties the client's queue: not judged
        }

        // A
        actionRing[holdsInSample % actionRing.length] = actionEnd;
        holdsInSample++;
        int sample = Math.max(3, Math.min(actionRing.length, (int) setting("sampleHolds", 5.0)));
        if (holdsInSample >= sample) {
            int ended = 0;
            for (int i = 0; i < sample; i++) {
                if (actionRing[i]) {
                    ended++;
                }
            }
            holdsInSample = 0;
            if (ended >= (int) setting("minActionHolds", 3.0)) {
                bufferA += 1.0;
                if (bufferA > setting("maxBufferA", 1.0)) {
                    bufferA = 0.0;
                    fail("A: in " + ended + dev.prisma.ac.gui.Lang.t(" raffiche su ", " bursts out of ") + sample + dev.prisma.ac.gui.Lang.t(" il colpo (o l'uso) sta nell'ultimo tick", " the hit (or use) comes in the last tick")
                            + dev.prisma.ac.gui.Lang.t(" trattenuto (FakeLag: i pacchetti partono quando serve il colpo)", " of the held burst (FakeLag: the packets go out when the hit is needed)"));
                }
            } else {
                bufferA = Math.max(0.0, bufferA - setting("rewardA", 0.5));
            }
        }

        // B
        if (interleaved && silenceMs >= setting("blinkMs", 1500.0)) {
            longHolds++;
            long now = Clock.millis();
            blinks[blinkIndex] = now;
            blinkIndex = (blinkIndex + 1) % blinks.length;
            long span = (long) setting("blinkSpanMs", 60000.0);
            int within = 0;
            for (long at : blinks) {
                if (at != 0L && now - at <= span) {
                    within++;
                }
            }
            if (within >= (int) setting("minBlinks", 2.0)) {
                java.util.Arrays.fill(blinks, 0L);
                fail("B: " + within + dev.prisma.ac.gui.Lang.t(" raffiche di almeno ", " bursts of at least ") + Math.round(setting("blinkMs", 1500.0) / 1000.0)
                        + dev.prisma.ac.gui.Lang.t(" s con le risposte ai PING in mezzo: il client riceveva mentre tratteneva i suoi pacchetti", " s with PING replies in between: the client was receiving while holding back its packets")
                        + " (Blink)");
            }
        }
    }

    /** {bursts, ending with an action, with the replies in the middle, long with the replies in the middle}. */
    public int[] getStats() {
        return new int[]{totalHolds, actionHolds, interleavedHolds, longHolds};
    }
}
