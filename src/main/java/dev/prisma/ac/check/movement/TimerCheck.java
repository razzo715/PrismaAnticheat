package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TransactionTracker;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Timer (the sped-up game).
 *
 * <h3>Why it was needed</h3>
 * Timer is the speed hack no other check could see: instead of
 * moving more per tick, the client runs MORE TICKS per second. Every single
 * tick is perfectly vanilla, and the prediction engine finds them all
 * clean. At 1.1x you run 10% faster without going over by a thousandth.
 * The only way to see it is to count ticks against time.
 *
 * <h3>How to count without being fooled by lag (Grim's idea, rewritten)</h3>
 * The classic count ("20 packets per second") does not work: network lag
 * holds back the packets and then delivers them all together, and the honest player seems
 * to run at 3x for an instant. Here instead:
 * <ul>
 *   <li>every tick packet advances a "client clock" by 50 ms;</li>
 *   <li>that clock can NEVER exceed the server's real time: a vanilla
 *       client cannot have lived more time than has actually passed;</li>
 *   <li>the accumulated delay (lag, client stalled) is recovered only up to the
 *       moment the server sent the last confirmed PING, minus
 *       a tolerance: that is the proof the client was alive at least up to
 *       that point. This way time cannot be set aside to spend later, and
 *       a burst after lag does not count as advance, because the PONGs that
 *       travel in the same burst are old.</li>
 * </ul>
 * Every packet that would bring the clock past real time is a tick that
 * the client could not have had.
 *
 * <h3>0.12.1: the client that freezes (the false flag on join)</h3>
 * When joining the server the client freezes several times (chunks, resources), and so it does now and
 * then during play (GC, window being dragged). Once the freeze ends, Minecraft processes the arrived packets
 * FIRST, so it answers the backlogged PINGs right away (fresh PONGs: the clock floor jumps to "now"), and THEN
 * catches up on the lost ticks, up to 10 at once. Those 10 ticks looked like 300 ms of advance; two freezes
 * close together caused a flag. Now, at the end of a tick-end silence, the catch-up is allowed: at most
 * {@code maxCatchUpTicks} ticks and never more than the time actually lost. Nothing is gained: only the time
 * spent frozen is spent.
 *
 * <h3>The frame measured from its start</h3>
 * The catch-up measured the silence after the LAST tick of the previous frame. In the first seconds after the join
 * the client's ticks are slow (chunk meshes, lighting, the JIT) and now and then one holds a GC pause: a frame of
 * 300 ms showed a silence of 80 ms, because the rest went into running the previous frame's ticks. No catch-up, the
 * floor jumped to the fresh PONG and the last ticks of the frame came out a few ms ahead ("ahead=0.6ms"); a dozen
 * in the first seconds were a flag. Now the first tick packet after a new PONG opens a frame (Minecraft answers the
 * PINGs before running the ticks), and the time lost is measured from the opening of the previous one. Thresholds
 * unchanged, and still nothing is gained: the catch-up only lowers the floor, it never lets a tick past the
 * server's clock.
 * <p>
 * On 26.3 every join also left about 7 ticks ahead (buffer 6-7 out of 10 right after the load): after
 * JOIN_GAME the checks pause until the second movement after the load, and that movement is the second of the 10
 * ticks the client runs after the first render. The pause zeroed the catch-up the first of them had just measured
 * (1.5 s of render), so the other 8 found the floor on the fresh PONG. Now a pause lets the catch-up run down tick
 * by tick, like the ticks it judges: it reaches past the pause only within the same burst, at most
 * {@code maxCatchUpTicks} ticks after the silence that earned it.
 *
 * <h3>Who ignores the PINGs</h3>
 * Without PONGs there is no clock, and a client could turn off this check
 * simply by not answering. This is why we also flag whoever keeps
 * sending movement while leaving hundreds of PINGs unanswered: a
 * vanilla client answers all of them, always, in order.
 *
 * <h3>C - the slowed-down game (timer under 1.0)</h3>
 * A cannot see a client that runs FEWER ticks: falling behind real time is what lag does too. C counts the
 * tick ends (1.21.2+ clients only: older ones get them invented by ViaVersion) over windows of
 * {@code windowMs} and compares them with the time the client surely lived, anchored to two PONGs:
 * <ul>
 *   <li>the client answers a PING at the start of a frame and then runs that frame's ticks, so the tick ends
 *       between PONG a and PONG b are the ticks of the frames from a to b;</li>
 *   <li>between the two answers at least {@code sent(b) - arrival(a)} passed on the client: PING b left after
 *       that instant and PONG a arrived after the answer. Network delay only makes the real time longer;</li>
 *   <li>a frame longer than {@code maxCatchUpTicks} ticks loses the ticks beyond the catch-up (vanilla runs at
 *       most 10 at once): they are counted as done, from the gaps between PONGs (a frozen client answers
 *       nothing);</li>
 *   <li>the last frame before b is still running its ticks: its length (the gap before PONG b) is added to the
 *       margin.</li>
 * </ul>
 * A window short by more than {@code slackTicks} (and by more than {@code 1 - minRatio} of the expected ticks)
 * adds one to a buffer, a clean one takes {@code decay} away, and the flag comes above {@code maxBuffer}. Windows
 * with a gap longer than {@code maxGapMs} (loading screens, long freezes, server stalls), a teleport, a /tick pace
 * other than 20 or no PONGs are dropped: no verdict. Own section ({@link TimerDeficitCheck}): its own switch,
 * alerts and punishments.
 */
public final class TimerCheck extends Check {

    private static final long TICK_NANOS = 50_000_000L;

    /** Only for the bench (no server): the /tick pace; null = 20. */
    public static volatile java.util.function.DoubleSupplier testTickRate;

    /** Only for the bench: each judged window of signal C, missing ticks minus the margin (above 0 = suspicious). */
    public static volatile java.util.function.DoubleConsumer testDeficitProbe;

    /** C: the window opened at the arrival of a confirmed PONG (server nanos); 0 = none open. */
    private final TimerDeficitCheck deficit;
    private long deficitStart;
    private int deficitTicks;
    /** C: ticks lost in freezes inside the window (gaps between PONGs beyond the catch-up). */
    private double deficitCredit;
    /** C: the longest gap between PONGs in the last batch (the frame that was still running at the anchor). */
    private long deficitLastGap;
    private long deficitPongsSeen;
    private long deficitLastTick;
    private long deficitQuietUntil;
    private double deficitBuffer;

    private long balance = Long.MIN_VALUE;
    private int packetsWithoutPong;
    private long ackedAtLastPacket;
    private double multiBuffer;
    /** 0.12.1: the last tick packet, and the catch-up still allowed after a client freeze. */
    private long lastTickNanos;
    private long catchUpNanos;
    /** the first tick packet after a new PONG (the start of a client frame), and the PONG count then. */
    private long frameStartNanos;
    private long pongsAtFrameStart = -1L;

    public TimerCheck(PlayerData data) {
        super(data, "Movement", "timer");
        this.deficit = new TimerDeficitCheck(data);
    }

    /** C's own check (name, switch, alerts): to be registered with the others. */
    public TimerDeficitCheck deficit() {
        return deficit;
    }

    /**
     * B - more movement packets in the same client tick (1.21.2+).
     *
     * The client sends at most ONE position per tick (plus the duplicate that
     * precedes using an item, already discounted by the caller). Two or more
     * different positions between two "tick ends" are packets held back and
     * released together (blink, fake lag) or made up (packet step, burst
     * timer). Small buffer: it can happen once for a teleport
     * straddling the tick, not continuously.
     */
    public void onMultipleMoves(int moves) {
        if (!isEnabled()) {
            return;
        }
        multiBuffer += moves - 1;
        if (multiBuffer > setting("multiMoveBuffer", 3.0)) {
            multiBuffer = 0.0;
            fail("B: " + moves + dev.prisma.ac.gui.Lang.t(" movimenti nello stesso tick del client", " movements in the same client tick"));
        }
    }

    /**
     * 0.12.1: another position within the same client tick (1.21.2+), {@code distance} blocks from the
     * tick-start position. A teleport split into many small steps is seen by no engine: each step, taken
     * alone, looks like a normal tick. The flag stays in {@link #onMultipleMoves} (tick end, with its
     * buffer); here, the immediate correction when the movement within the tick is beyond
     * {@code multiMoveDistance} (a vanilla tick, even with sprint and jump, stays below). See
     * Mitigation.impossibleMove.
     */
    public void onSplitMove(double distance, int moves) {
        if (!isEnabled() || distance <= setting("multiMoveDistance", 1.0)) {
            return;
        }
        dev.prisma.ac.mitigation.Mitigation.impossibleMove(data, this::setting, distance,
                "timer (" + moves + dev.prisma.ac.gui.Lang.t(" posizioni in un tick)", " positions in one tick)"), true);
    }

    /** Every movement/rotation/state packet, from the Netty thread. */
    public void onTickPacket(boolean duplicate) {
        if (!isEnabled() || duplicate) {
            return;
        }
        multiBuffer = Math.max(0.0, multiBuffer - 0.02);
        TransactionTracker tx = data.getTransactions();

        // --- who does not answer the PINGs ---
        long acked = tx.ackedSeq();
        if (acked != ackedAtLastPacket) {
            ackedAtLastPacket = acked;
            packetsWithoutPong = 0;
        } else if (tx.lastSentSeq() - acked > 40) {
            // We count only if there really are PINGs pending: if our
            // sending were broken, nobody must be accused.
            packetsWithoutPong++;
            if (packetsWithoutPong > (int) setting("maxPacketsWithoutPong", 600.0)) {
                packetsWithoutPong = 0;
                fail(dev.prisma.ac.gui.Lang.t("nessuna risposta ai ping (", "no reply to pings (") + (tx.lastSentSeq() - acked) + dev.prisma.ac.gui.Lang.t(" in sospeso)", " pending)"));
            }
        }

        // --- the catch-up after a client freeze (0.12.1) ---
        long now = dev.prisma.ac.util.Clock.nanos();
        long gap = lastTickNanos == 0L ? 0L : now - lastTickNanos;
        lastTickNanos = now;
        // a new PONG opens a new client frame (Minecraft answers the PINGs before running the frame's
        // ticks). The time lost is the whole previous frame, from its first tick packet: the silence after its
        // last one misses the time the client spent running those ticks (slow ticks, GC pauses after the join)
        long pongs = tx.pongCount();
        if (pongs != pongsAtFrameStart) {
            pongsAtFrameStart = pongs;
            if (frameStartNanos != 0L) {
                gap = Math.max(gap, now - frameStartNanos);
            }
            frameStartNanos = now;
        }
        if (gap >= 3 * TICK_NANOS) {
            long maxCatchUp = (long) Math.max(0.0, setting("maxCatchUpTicks", 10.0)) * TICK_NANOS;
            catchUpNanos = Math.min(gap, maxCatchUp);
        }

        // --- the clock ---
        if (!tx.isWorking() || tx.ackedSentNanos() == 0L || data.recentlyTeleported()) {
            balance = Long.MIN_VALUE;
            // it runs down tick by tick, as below. Zeroed, a pause that ends inside a burst (26.3:
            // the join's pause ends at the second movement after the load, the 2nd tick of the 10 that follow
            // the first render) left the rest of the burst with no catch-up: 7 ticks ahead at every join
            catchUpNanos = Math.max(0L, catchUpNanos - TICK_NANOS);
            return;
        }
        long drift = (long) (setting("driftMs", 120.0) * 1_000_000.0);
        // the ticks lost in the freeze can still be caught up: the floor drops by what remains
        long floor = tx.ackedSentNanos() - drift - catchUpNanos;
        catchUpNanos = Math.max(0L, catchUpNanos - TICK_NANOS);
        if (balance == Long.MIN_VALUE) {
            balance = floor;
        }

        balance += TICK_NANOS;
        if (balance > now) {
            double aheadMs = (balance - now) / 1_000_000.0;
            increaseBuffer(1.0, setting("maxBuffer", 10.0),
                    dev.prisma.ac.gui.Lang.t("anticipo=", "ahead=") + MathUtil.round(aheadMs, 1) + "ms");
            // The excess tick is not counted: the next one starts from real time.
            balance -= TICK_NANOS;
        } else {
            decreaseBuffer(setting("reward", 0.005));
        }
        balance = Math.max(balance, floor);
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.TICK_END) {
            onDeficitTick();
        }
    }

    /** C: a tick end of a 1.21.2+ client (Netty thread, in order with the PONGs). */
    private void onDeficitTick() {
        long now = Clock.nanos();
        long lastTick = deficitLastTick;
        deficitLastTick = now;
        TransactionTracker tx = data.getTransactions();
        long pongs = tx.pongCount();
        long maxGap = (long) (deficit.value("maxGapMs", 1000.0) * 1_000_000.0);
        double rate = serverTickRate();
        if (Math.abs(rate - 20.0) > 0.01) {
            // /tick rate, freeze, step, sprint: the client's pace is not 20 (and it learns of a change late)
            deficitQuietUntil = now + 2_000_000_000L;
        }
        if (!deficit.active() || data.getClientProtocol() < PlayerData.PROTOCOL_1_21_2 || data.isBedrockClient()
                || !tx.isWorking() || data.recentlyTeleported() || now < deficitQuietUntil
                || (lastTick != 0L && now - lastTick > maxGap) || pongs - deficitPongsSeen > 60L) {
            deficitStart = 0L;
            deficitPongsSeen = pongs;
            return;
        }
        if (pongs != deficitPongsSeen) {
            onDeficitPongs(tx, pongs, maxGap);
        }
        if (deficitStart != 0L) {
            deficitTicks++;
        }
    }

    /** C: the PONGs that arrived since the previous tick end; the newest one can close the window. */
    private void onDeficitPongs(TransactionTracker tx, long pongs, long maxGap) {
        long catchUp = (long) Math.max(0.0, setting("maxCatchUpTicks", 10.0)) * TICK_NANOS;
        double credit = 0.0;
        long longest = 0L;
        boolean broken = false;
        for (long p = deficitPongsSeen; p < pongs; p++) {
            long arrival = tx.pongArrivalNanos(p);
            long previous = tx.pongArrivalNanos(p - 1L);
            if (arrival == 0L || previous == 0L) {
                continue;
            }
            long gap = arrival - previous;
            broken |= gap > maxGap;
            longest = Math.max(longest, gap);
            credit += Math.max(0L, gap - catchUp) / (double) TICK_NANOS;
        }
        deficitPongsSeen = pongs;
        long anchor = tx.ackedArrivalNanos();
        if (broken || anchor != tx.pongArrivalNanos(pongs - 1L)) {
            // a long gap, or the newest PONG answered an old PING (never on vanilla): no verdict
            deficitStart = 0L;
            deficitLastGap = longest;
            return;
        }
        if (deficitStart != 0L) {
            long window = tx.ackedSentNanos() - deficitStart;
            if (window < (long) (deficit.value("windowMs", 8000.0) * 1_000_000.0)) {
                deficitCredit += credit;
                deficitLastGap = longest;
                return;
            }
            judgeDeficit(window, Math.max(longest, deficitLastGap));
        }
        // the newest PONG opens the next window; the ticks of its frame come after it
        deficitStart = anchor;
        deficitTicks = 0;
        deficitCredit = credit;
        deficitLastGap = longest;
    }

    private void judgeDeficit(long window, long lastFrame) {
        double expected = window / (double) TICK_NANOS;
        double done = deficitTicks + deficitCredit;
        double margin = Math.max(deficit.value("slackTicks", 3.0), expected * (1.0 - deficit.value("minRatio", 0.98)))
                + lastFrame / (double) TICK_NANOS;
        double missing = expected - done;
        java.util.function.DoubleConsumer probe = testDeficitProbe;
        if (probe != null) {
            probe.accept(missing - margin);
        }
        if (missing <= margin) {
            deficitBuffer = Math.max(0.0, deficitBuffer - deficit.value("decay", 0.25));
            return;
        }
        deficitBuffer += 1.0;
        String info = "C: " + deficitTicks + "/" + Math.round(expected) + " tick in "
                + MathUtil.round(window / 1.0e9, 1) + " s (<= " + MathUtil.round(done / expected, 2) + "x)";
        data.debug("&7timerdeficit buffer: " + MathUtil.round(deficitBuffer, 2) + " " + info);
        if (deficitBuffer > deficit.value("maxBuffer", 2.0)) {
            deficitBuffer = 0.0;
            deficit.report(info + dev.prisma.ac.gui.Lang.t(", meno tick del tempo trascorso",
                    ", fewer ticks than the time elapsed"));
        }
    }

    private static double serverTickRate() {
        Platform platform = Platform.get();
        if (platform != null) {
            return platform.tickRate();
        }
        java.util.function.DoubleSupplier test = testTickRate;
        return test == null ? 20.0 : test.getAsDouble();
    }
}
