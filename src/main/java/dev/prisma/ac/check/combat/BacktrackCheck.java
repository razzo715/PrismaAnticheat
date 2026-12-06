package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.CrawlPose;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;

import java.util.Arrays;
import java.util.List;

/**
 * CHECK - Backtrack.
 *
 * <h3>The trick</h3>
 * The Minecraft server does NOT keep a history of positions to compensate for
 * lag: it judges the hit on the current position, and with a lot of
 * tolerance. Anticheats do keep a history (this one too: reach and
 * hitbox accept a hit on any position of the last few hundred
 * ms, because a player with ping sees the target late). Backtrack exploits
 * exactly that window: it makes you hit the opponent's "shadow", where it was
 * a moment ago, instead of where it is now. In practice it comes in two forms:
 * <ul>
 *   <li><b>legacy</b>: the client remembers the target's old positions
 *       and, if the crosshair is not on the target but on one of its old
 *       positions, it hits anyway. The client answers PINGs on
 *       time: it knows perfectly well where the target is now;</li>
 *   <li><b>modern</b> (incoming fake lag): when the opponent moves
 *       away (after a hit, with knockback) the client HOLDS all incoming
 *       packets for 100-300 ms, so it still sees the opponent close and
 *       hits them; then it releases them all at once. The PINGs are held too,
 *       so the transactions say the client "has not seen yet" the
 *       new position: for a reach check the hit is consistent.</li>
 * </ul>
 *
 * <h3>A - hit on a position already superseded (legacy)</h3>
 * From the transactions we know which positions the client has ALREADY received and
 * where, at the tick of the hit, it was showing the target ({@link ClientEntityView}:
 * 7 candidates that cover every network and interpolation doubt, tested
 * on the bench). The hit starts from that tick's aim. If the aim is
 * clearly OUTSIDE all the candidates (by at least {@code offMargin}) but
 * passes through a hitbox the client was showing 2 or more ticks EARLIER, the client
 * hit a position it was no longer showing. A vanilla client cannot:
 * it only hits what is under the crosshair right now. On the bench the
 * reconstructed view never said "outside" when the crosshair was on it.
 *
 * <h3>B - server packets held during combos (modern)</h3>
 * After every hit on a player a window of {@code windowTicks}
 * ticks is examined (one at a time: each window is a different piece of combat).
 * The window is "held" ("trattenuta") if:
 * <ul>
 *   <li><b>silence</b>: the client keeps doing its ticks but for at least
 *       T ticks in a row does not answer a PING. This is the start of the hold.
 *       T is learned at rest (99th percentile + 2, at least
 *       {@code minStreak}): someone with a "bursty" network has a higher T;</li>
 *   <li><b>constant delay</b>: for the whole window the client sees the world
 *       late (median) beyond the 90th percentile at rest, by more than one
 *       client frame + {@code delayMargin}. The frame is read from how
 *       its ticks arrive: with low FPS they arrive in groups, and a slow PC
 *       that answers PINGs late is not mistaken for a backtrack.</li>
 * </ul>
 * Every {@code sampleSize} windows: if at least {@code minHeld} are held,
 * suspicious sample. Windows with incoming chunks (they are heavy and
 * slow everything down) or with the server lagging (the PINGs are not sent) are discarded.
 *
 * <h3>What it does not catch</h3>
 * A modern backtrack that is always on, even outside combat, is real
 * lag in every respect: it cannot be told apart from a slow connection. One with a
 * small delay (150 ms or less) blends in with jitter and low FPS; a legacy one
 * under ~150 ms stays within the uncertainty of the reconstructed view.
 *
 * Clients with tick end (1.21.2+); on 1.9 - 1.21.1 clients only A, over windows that are surely one tick (see
 * endPacketTick). Against players and mobs (0.12.1: all
 * living mobs followed by the replica, with their true size; a mob of unknown size is not judged).
 */
public final class BacktrackCheck extends Check {

    private static final int NONE = Integer.MIN_VALUE;

    private final ClientEntityView view;

    // ---- current tick ----
    private int attackedThisTick = NONE;
    private boolean moveSeen;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private long lastSneakChangeTick = -1000L;
    private boolean sneaking;

    // ---- B: transactions (Netty thread) ----
    /** Send time (nanos) of the most recent PING confirmed by the client. */
    private volatile long ackedSentNanos;
    /** Time (nanos) of the last PING sent. */
    private volatile long lastPingNanos;
    /** Last chunk sent to this client (ms): it is heavy and slows everything down. */
    private volatile long lastHeavyAt;
    /** Delays at rest (ms), the last 30 seconds of ticks outside combat. */
    private final Ring idle = new Ring(600);
    /** Streaks of ticks without PONG at rest (how "bursty" the PINGs arrive). */
    private final Ring idleStreaks = new Ring(300);
    /** Distance (ms) between one tick end and the next: with low FPS they arrive in groups. */
    private final Ring tickGaps = new Ring(20);
    private long lastTickEndAt;
    /** Client ticks since our last PONG. */
    private int ticksNoPong;
    /** The last server lag seen (ms): the PINGs are not sent, it is not the client. */
    private volatile long serverLagAt = -100_000L;
    /** Last hit on a player (ms), to know what "rest" is. */
    private volatile long lastHitAt = -100_000L;

    // ---- B: the window after a hit ----
    /**
     * An observation window: after a hit dealt (B) or, since v9.3,
     * after a knockback received (C of the velocity check: the "velocity lag"
     * that holds the server packets as soon as the knockback arrives).
     */
    private static final class HoldWindow {
        boolean open;
        int left;
        int maxStreak;
        boolean spoiled;
        final Ring delays = new Ring(40);
        int windows;
        int held;
        String lastReason = "";
    }

    private final HoldWindow hitWindow = new HoldWindow();
    private final HoldWindow kbWindow = new HoldWindow();
    /** v9.3: a knockback was sent to the client (Netty thread). */
    private volatile boolean knockbackPending;
    /** v9.3: last knockback received (ms): rest excludes these moments too. */
    private volatile long lastKnockbackAt = -100_000L;

    // ---- separate buffers: A and B measure different things ----
    private double bufferA;
    private double bufferB;

    // ---- samples ----
    private int staleHits;
    private int cleanHits;
    private int lastStaleAgeTicks;

    public BacktrackCheck(PlayerData data, ClientEntityView view) {
        super(data, "Combat", "backtrack");
        this.view = view;
    }

    // =====================================================================
    //  inputs from the listeners (Netty thread)
    // =====================================================================

    /** PONG of one of our PINGs sent at {@code sentNanos}. */
    public void onAck(long sentNanos) {
        if (sentNanos > ackedSentNanos) {
            ackedSentNanos = sentNanos;
        }
        // The streak of ticks without an answer ends here.
        long nowMs = dev.prisma.ac.util.Clock.millis();
        if (resting(nowMs) && explainable(nowMs) == null) {
            idleStreaks.add(ticksNoPong);
        }
        ticksNoPong = 0;
    }

    /** true if the player is "at rest": no hit dealt nor knockback taken for a while. */
    private boolean resting(long nowMs) {
        long idleAfter = (long) setting("idleAfterMs", 5000.0);
        return nowMs - lastHitAt > idleAfter && nowMs - lastKnockbackAt > idleAfter;
    }

    /**
     * v9.3: a knockback (server push with a horizontal component) was sent to
     * the client. Opens the window of the velocity check's C at the next tick.
     */
    public void onKnockback() {
        lastKnockbackAt = dev.prisma.ac.util.Clock.millis();
        knockbackPending = true;
    }

    /** One of our PINGs was sent just now. */
    public void onPingSent(long nanos) {
        long previous = lastPingNanos;
        if (previous != 0L && (nanos - previous) / 1_000_000.0 > setting("serverLagMs", 120.0)) {
            // The server had stalled: for a while the delays say nothing.
            serverLagAt = dev.prisma.ac.util.Clock.millis();
        }
        lastPingNanos = nanos;
    }

    /** A chunk (or a batch of chunks) was sent to this client. */
    public void onHeavyInbound(long millis) {
        lastHeavyAt = millis;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        switch (signal.getType()) {
            case ATTACK:
                if (attackedThisTick == NONE) {
                    attackedThisTick = signal.getValue();
                }
                break;
            case SNEAK_STATE:
                boolean now = signal.getValue() == 1;
                if (now != sneaking) {
                    sneaking = now;
                    lastSneakChangeTick = data.getClientTick();
                }
                break;
            case MOVE:
                // The hit starts from the tick START position.
                if (!moveSeen) {
                    moveSeen = true;
                    eyeX = data.getLastX();
                    eyeY = data.getLastY();
                    eyeZ = data.getLastZ();
                }
                break;
            case TICK_END:
                try {
                    endTick();
                } finally {
                    attackedThisTick = NONE;
                    moveSeen = false;
                }
                break;
            case PACKET_TICK:
                try {
                    endPacketTick();
                } finally {
                    attackedThisTick = NONE;
                    moveSeen = false;
                }
                break;
            default:
                break;
        }
    }

    /**
     * 1.9 - 1.21.1: their movement packet closes the tick. Only A, on windows that are surely one tick with the
     * replica back in step (its old boxes then have their exact age up to 3 ticks back, so a hit "2 ticks old" is
     * really that). B and the velocity's C learn the rest from tick counts, which windows merging still ticks
     * would distort: they stay with the real tick end.
     */
    private void endPacketTick() {
        long tick = data.getClientTick();
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        boolean packetSneak = data.getContext().packetSneaking;
        if (packetSneak != sneaking) {
            sneaking = packetSneak;
            lastSneakChangeTick = tick;
        }
        int attacked = attackedThisTick;
        if (!isEnabled() || attacked == NONE || !data.isTickViewSettled() || !view.isAcking()
                || !view.isTracked(attacked)) {
            return;
        }
        lastHitAt = dev.prisma.ac.util.Clock.millis();
        if (judgeable()) {
            judgeGeometry(attacked, tick);
        }
    }

    // =====================================================================
    //  client tick end
    // =====================================================================

    private void endTick() {
        long tick = data.getClientTick();
        if (!moveSeen) {
            eyeX = data.getLastX();
            eyeY = data.getLastY();
            eyeZ = data.getLastZ();
        }
        boolean packetSneak = data.getContext().packetSneaking;
        if (packetSneak != sneaking) {
            sneaking = packetSneak;
            lastSneakChangeTick = tick;
        }
        // v9.3: the same measurement serves the velocity C: it is done if at least
        // one of the two checks is enabled.
        boolean backtrackOn = isEnabled();
        boolean lagOn = data.getVelocityCheck().isLagJudged();
        if ((!backtrackOn && !lagOn) || !data.supportsTickEnd() || !view.isAcking()) {
            knockbackPending = false;
            return;
        }
        long nowMs = dev.prisma.ac.util.Clock.millis();
        int attacked = attackedThisTick;
        boolean hitPlayer = attacked != NONE && view.isTracked(attacked);

        // ---- B: this tick ----
        ticksNoPong++;
        if (lastTickEndAt != 0L) {
            tickGaps.add(nowMs - lastTickEndAt);
        }
        lastTickEndAt = nowMs;
        double delay = viewDelayMs();
        String excuse = explainable(nowMs);
        boolean usable = delay > 0.0 && delay < 5000.0 && excuse == null;
        boolean resting = resting(nowMs);
        if (usable && resting && !hitPlayer) {
            idle.add(delay);
        }
        advance(hitWindow, usable, delay);
        advance(kbWindow, usable, delay);
        if (knockbackPending) {
            knockbackPending = false;
            if (lagOn && !kbWindow.open && judgeable()) {
                // The hold starts when the client RECEIVES the knockback:
                // the window also covers the trip (one ping) before.
                int rttTicks = (int) Math.ceil(Math.max(0, data.getTransactionPing()) / 50.0);
                openWindow(kbWindow, (int) setting("windowTicks", 12.0) + rttTicks + 2, usable, delay);
            }
        }
        if (!hitPlayer) {
            return;
        }
        lastHitAt = nowMs;
        if (!backtrackOn || !judgeable()) {
            return;
        }
        if (!hitWindow.open) {
            // One window at a time: each window is a different piece of
            // combat, so a single network stall does not
            // count for multiple hits.
            openWindow(hitWindow, (int) setting("windowTicks", 12.0), usable, delay);
        }

        // ---- A: was the hit on a position shown right now? ----
        judgeGeometry(attacked, tick);
    }

    private boolean judgeable() {
        if (data.recentlyTeleported() || data.isInVehicle() || data.canFlyLegitimately()
                || data.isGliding() || data.isInLiquid() || data.isSpectator()) {
            return false;
        }
        MovementContext c = data.getContext();
        // crawling is not a low pose: judged, with the eyes at 0.4 (CrawlPose). The hit on an old
        // position is geometry from the eyes, nothing else depends on the standing pose.
        return !(c.creative || c.riptiding || c.lowPose);
    }

    /** How old (ms) the last PING the client answered is. */
    private double viewDelayMs() {
        long sent = ackedSentNanos;
        if (sent == 0L) {
            return -1.0;
        }
        return (dev.prisma.ac.util.Clock.nanos() - sent) / 1_000_000.0;
    }

    /** An honest reason for a high delay right now, or null. */
    private String explainable(long nowMs) {
        if (nowMs - lastHeavyAt < (long) setting("chunkGraceMs", 1500.0)) {
            return "chunk";
        }
        long lastPing = lastPingNanos;
        if (lastPing != 0L && (dev.prisma.ac.util.Clock.nanos() - lastPing) / 1_000_000.0
                > setting("serverLagMs", 120.0)) {
            return dev.prisma.ac.gui.Lang.t("server in lag", "server lagging");
        }
        if (nowMs - serverLagAt < (long) setting("serverLagGraceMs", 1500.0)) {
            return dev.prisma.ac.gui.Lang.t("server appena uscito dal lag", "server just recovered from lag");
        }
        return null;
    }

    // ---------------------------------------------------------------------
    //  B
    // ---------------------------------------------------------------------

    /**
     * End of the window after a hit. "Held" if:
     * <ul>
     *   <li><b>silence</b>: the client did at least T ticks in a row without
     *       answering a PING, with T = max(minStreak, 99th percentile at
     *       rest + 2). This is the start of the hold: the ticks go on,
     *       the PINGs stay still;</li>
     *   <li><b>constant delay</b>: the median delay of the window exceeds
     *       the 90th percentile at rest by more than the duration of a client
     *       frame (read from how its ticks arrive: with low FPS
     *       they arrive in groups) + delayMargin. This is the hold that continues
     *       for the whole combo.</li>
     * </ul>
     */
    private void openWindow(HoldWindow w, int ticks, boolean usable, double delay) {
        w.open = true;
        w.left = ticks;
        w.maxStreak = ticksNoPong;
        w.spoiled = !usable;
        w.delays.clear();
        if (usable) {
            w.delays.add(delay);
        }
    }

    private void advance(HoldWindow w, boolean usable, double delay) {
        if (!w.open) {
            return;
        }
        w.maxStreak = Math.max(w.maxStreak, ticksNoPong);
        if (usable) {
            w.delays.add(delay);
        } else {
            w.spoiled = true;
        }
        if (--w.left <= 0) {
            closeWindow(w);
        }
    }

    private void closeWindow(HoldWindow w) {
        w.open = false;
        boolean kb = w == kbWindow;
        if (w.spoiled || idle.size() < (int) setting("minIdleSamples", 200.0)
                || idleStreaks.size() < 50 || w.delays.size() < 6) {
            return;
        }
        double p90 = idle.quantile(0.9);
        double p50 = idle.quantile(0.5);
        int streakLimit = (int) Math.max(setting("minStreak", 5.0), idleStreaks.quantile(0.99) + 2);
        double frame = Math.max(50.0, tickGaps.quantile(0.9));
        double excess = w.delays.quantile(0.5) - p90;
        boolean silent = w.maxStreak >= streakLimit;
        boolean late = excess >= frame + setting("delayMargin", 80.0);
        w.windows++;
        if (silent || late) {
            w.held++;
            w.lastReason = silent ? w.maxStreak + dev.prisma.ac.gui.Lang.t(" tick senza rispondere ai PING (a riposo al massimo ", " ticks without answering PINGs (at rest at most ")
                    + (streakLimit - 2) + ")" : "+" + Math.round(w.delays.quantile(0.5) - p50)
                    + dev.prisma.ac.gui.Lang.t(" ms di ritardo sul solito", " ms later than usual");
        }
        data.debug("&7" + (kb ? dev.prisma.ac.gui.Lang.t("velocity C: finestra dopo il knockback ", "velocity C: window after the knockback ") : dev.prisma.ac.gui.Lang.t("backtrack B: finestra ", "backtrack B: window "))
                + (silent || late ? dev.prisma.ac.gui.Lang.t("&ctrattenuta", "&cheld") : dev.prisma.ac.gui.Lang.t("&apulita", "&aclean"))
                + dev.prisma.ac.gui.Lang.t(" &8(silenzio ", " &8(silence ") + w.maxStreak + "/" + streakLimit + dev.prisma.ac.gui.Lang.t(" tick, ritardo +", " tick, delay +")
                + Math.round(excess) + "/" + Math.round(frame + setting("delayMargin", 80.0)) + " ms)");
        int size = (int) setting("sampleSize", 10.0);
        if (w.windows < size) {
            return;
        }
        if (kb) {
            // The verdict is given by the velocity check (C): same measurement, different moment.
            data.getVelocityCheck().onLagSample(w.held, w.windows, w.lastReason);
        } else if (w.held >= (int) setting("minHeld", 7.0)) {
            bufferB += 1.0;
            if (bufferB > setting("maxBuffer", 1.5)) {
                bufferB = 0.0;
                fail("B: in " + w.held + dev.prisma.ac.gui.Lang.t(" combo su ", " combos out of ") + w.windows
                        + dev.prisma.ac.gui.Lang.t(" il client ha trattenuto i pacchetti del server (", " the client held back the server's packets (") + w.lastReason + ")");
            }
        } else {
            bufferB = Math.max(0.0, bufferB - setting("reward", 0.5));
        }
        w.windows = 0;
        w.held = 0;
    }

    /** A ring of numbers with quantiles. */
    private static final class Ring {
        private final double[] values;
        private int count;
        private int next;

        Ring(int size) {
            this.values = new double[size];
        }

        void add(double value) {
            values[next] = value;
            next = (next + 1) % values.length;
            count = Math.min(count + 1, values.length);
        }

        void clear() {
            count = 0;
            next = 0;
        }

        int size() {
            return count;
        }

        double quantile(double q) {
            if (count == 0) {
                return 0.0;
            }
            double[] sorted = Arrays.copyOf(values, count);
            if (count < values.length) {
                sorted = Arrays.copyOfRange(values, 0, count);
            }
            Arrays.sort(sorted);
            return sorted[(int) Math.floor(q * (sorted.length - 1))];
        }
    }

    // ---------------------------------------------------------------------
    //  A
    // ---------------------------------------------------------------------

    private void judgeGeometry(int targetId, long tick) {
        List<double[]> boxes = view.candidates().get(targetId);
        if (boxes == null || boxes.isEmpty()) {
            return;
        }
        MovementContext c = data.getContext();
        double scale = c.attrScale > 0.0 ? c.attrScale : 1.0;
        double range = c.attrEntityRange > 0.0 ? c.attrEntityRange : 3.0;
        // crawling the eyes are at 0.4, near a pose change both poses (CrawlPose)
        double[] eyes = CrawlPose.eyes(data, tick - lastSneakChangeTick <= 3
                ? new double[]{1.62 * scale, 1.27 * scale}
                : new double[]{(sneaking ? 1.27 : 1.62) * scale}, scale);
        Vec2f rotation = data.getRotation();
        double[] look = HitboxMath.look(rotation.getX(), rotation.getY());
        double offMargin = setting("offMargin", 0.1);

        // Now: is the crosshair on one of the hitboxes the client shows?
        // "On" with a hair of margin; "outside" only if far from ALL of them.
        boolean clearlyOff = true;
        for (double eye : eyes) {
            double oy = eyeY + eye;
            for (double[] box : boxes) {
                double t = HitRaycast.rayBoxEntry(eyeX, oy, eyeZ, look[0], look[1], look[2], grow(box, offMargin));
                if (t >= 0.0 && t <= range + offMargin) {
                    clearlyOff = false;
                    break;
                }
            }
            if (!clearlyOff) {
                break;
            }
        }
        if (!clearlyOff) {
            cleanHits++;
            bufferA = Math.max(0.0, bufferA - setting("rewardA", 0.1));
            return;
        }

        // Outside everything it shows now: was it on something old?
        int minAge = (int) setting("minStaleTicks", 2.0);
        int maxAge = (int) setting("maxStaleTicks", 20.0);
        int youngest = -1;
        for (double[] entry : view.staleBoxes(targetId, minAge, maxAge)) {
            double[] box = Arrays.copyOfRange(entry, 1, 7);
            for (double eye : eyes) {
                double t = HitRaycast.rayBoxEntry(eyeX, eyeY + eye, eyeZ, look[0], look[1], look[2], box);
                if (t >= 0.0 && t <= range) {
                    int age = (int) entry[0];
                    if (youngest < 0 || age < youngest) {
                        youngest = age;
                    }
                }
            }
        }
        if (youngest < 0) {
            // It was not even on an old position: hitbox, reach or aura,
            // the other checks take care of it.
            return;
        }
        staleHits++;
        lastStaleAgeTicks = youngest;
        bufferA += 1.0;
        String info = dev.prisma.ac.gui.Lang.t("A: colpo sulla posizione di ", "A: hit on the position from ") + (youngest * 50)
                + dev.prisma.ac.gui.Lang.t(" ms fa, il client ne mostrava gia' una piu' nuova", " ms ago, the client was already showing a newer one");
        data.debug("&7backtrack " + info + " &8(buffer " + bufferA + ")");
        if (bufferA > setting("maxBufferA", 2.0)) {
            bufferA = 0.0;
            fail(info);
        }
    }

    private static double[] grow(double[] b, double m) {
        return new double[]{b[0] - m, b[1] - m, b[2] - m, b[3] + m, b[4] + m, b[5] + m};
    }

    /** For /prisma info and the bench: {clean hits, hits on old positions, late hits, hits in the sample}. */
    /** v9.3: windows after knockbacks {observed, held} in the current sample. */
    public int[] getKnockbackWindowStats() {
        return new int[]{kbWindow.windows, kbWindow.held};
    }

    public int[] getStats() {
        return new int[]{cleanHits, staleHits, hitWindow.held, hitWindow.windows};
    }

    /** Typical delay at rest (median, ms), -1 if not known yet. */
    public double getIdleMedian() {
        return idle.size() < 20 ? -1.0 : idle.quantile(0.5);
    }

    public int getLastStaleAgeTicks() {
        return lastStaleAgeTicks;
    }
}
