package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * CHECK - Auto Clicker.
 *
 * <h3>What counts as a click</h3>
 * Every left click sends the arm animation. Not all animations are left
 * clicks, and confusing them was the sure way to accuse honest players:
 * <ul>
 *   <li>while digging a block the client sends a swing EVERY tick:
 *       excluded, from the start of the digging to the end;</li>
 *   <li>after a broken block (FINISHED, not a cancelled digging)
 *       the client waits 5 ticks (destroyDelay) before the next START, and
 *       with the button held on a block it still swings in each of them,
 *       with no dig packet. Up to 5 swings after a FINISHED are excluded,
 *       until the next START, if they do not come right after an attack, a
 *       use, a drop or a dig packet. The delay only runs down while the
 *       crosshair is on a block, so these swings can also come several
 *       ticks later (a tunnel: the crosshair crosses the air first);</li>
 *   <li>placing a block or using an item also sends a swing, at a fixed
 *       rhythm (4 ticks): someone building a bridge would look like a
 *       perfect autoclicker. Swings that follow a right click in the same
 *       tick are excluded.</li>
 *   <li>0.12.1: dropping an item (Q) sends the swing right after the drop
 *       packet. With the Q key held down, the system's key repeat drops
 *       about thirty per second: "30 CPS". The swing that arrives RIGHT
 *       after a drop is excluded, one per drop: a real hit sends the attack
 *       first and then the swing, and any other packet in between removes
 *       the excuse.</li>
 * </ul>
 *
 * <h3>Time is measured in client ticks</h3>
 * Since 1.9 clicks are consumed once per tick: the "real" time between two
 * clicks does not exist, only the number of ticks does. With 1.21.2+
 * clients the boundary between ticks is exact (tick end packet); for older
 * ones the server clock divided by 50 ms is used, which is noisier (and
 * therefore more lenient, not less). Except in a lag spike, which
 * delivers the clicks of several ticks in one burst and makes an honest 10
 * CPS read as 30: for 1.9 - 1.21.1 clients A also counts the movement packets
 * between two clicks and keeps the longer of the two readings. B, C and D take
 * the packets only where they count at least one tick more than the clock: the
 * zeros of a burst would read as a flat distribution (D).
 *
 * <h3>The tests, from the most solid to the most statistical</h3>
 * <ul>
 *   <li><b>A - CPS</b>: average over the last 20 clicks above maxCps;</li>
 *   <li><b>B - consistency</b>: near-zero deviation of the intervals. A
 *       hand does not always hit the same number of ticks;</li>
 *   <li><b>C - periodic rhythm</b>: the sum of 5 consecutive intervals is
 *       nearly constant. It is the test that sees fixed-rhythm clickers even
 *       when the ticks "fray" them into 2,3,2,3...;</li>
 *   <li><b>D - flat distribution</b>: "randomized" clickers draw uniform
 *       intervals (very negative kurtosis); human clicks have the long tail
 *       of hesitations (high kurtosis).</li>
 * </ul>
 * B, C and D are statistical: NOT TUNED on real players. Keep them as
 * alerts and look at who triggers them before giving weight to the number.
 * A, B, C and D each have their own buffer and reward (the bench
 * {@code bancoClick} measures them against honest clicking, jitter and
 * butterfly included). With one shared buffer a C here and a D there added
 * up, and it only went down when no test spoke: a very even hand climbed to a
 * flag on signals that never repeated on their own.
 *
 * <h3>E - hits on the exact cooldown tick (0.12)</h3>
 * "Cooldown" clickers (LiquidBounce KillAura: Clicker with AttackCooldown
 * and ItemCooldown, both 0.37 and 0.40, {@code isEnforcedClick}) do not
 * click to a rhythm: they hit on the FIRST tick in which the client's charge
 * is 100%, that is always after the same exact number of ticks from the
 * previous hit (13 with the sword: 20 / 1.6 = 12.5, rounded up). More than
 * 10 ticks pass between one hit and the next, so A-D do not see them. A
 * human waiting for the charge is off by one or two ticks (50-100 ms) on
 * every hit: out of 12 hits in a row they never land 11 at the same exact
 * interval. Time is measured in client ticks: with the real tick end
 * (1.21.2+ clients), or on 1.9 - 1.21.1 clients by counting their movement
 * packets, only when every window between the two hits is surely one tick.
 */
public final class AutoClickerCheck extends Check {

    /** Beyond this interval (ticks) the burst is considered interrupted. */
    private static final double STREAK_BREAK = 10.0;
    /**
     * the code defaults of maxBufferB/C/D and rewardB/C/D (config.yml has the same values). C and D wait
     * longer than B: an honest jitter click (11 - 14 CPS, steady) gives them a signal now and then, never B.
     */
    private static final double DEFAULT_LIMIT_B = 5.0;
    private static final double DEFAULT_LIMIT_CD = 8.0;
    private static final double DEFAULT_REWARD = 0.5;

    // ---- E: hits at a fixed interval ----
    private long lastAttackTick = Long.MIN_VALUE;
    private final int[] attackIntervals = new int[12];
    private int attackCount;
    private double bufferE;

    private boolean tickEndKnown;
    private long tickCounter;
    /** 1.9 - 1.21.1: the windows closed by their movement packets (E, and A's spans). */
    private long packetTickCounter;
    private boolean usedThisTick;
    private boolean digging;
    private long digEndTick = -1000L;
    private long digEndAt;
    /** the destroyDelay swings the client may still send after a FINISHED (see above). */
    private int delaySwings;
    /** The signal before the current one: a destroyDelay swing does not follow an action of its own. */
    private PacketSignal.Type lastSignal;

    /** 0.12.1: drops that just arrived, each one excuses the swing that immediately follows it (see above). */
    private int dropSwings;

    private double lastClickTick = Double.NaN;
    private final Deque<Double> intervals = new ArrayDeque<>();
    private int clicksSinceStats;
    /** A's intervals; on 1.9 - 1.21.1 never shorter than the client ticks counted in between (onSwing). */
    private final Deque<Double> spans = new ArrayDeque<>();
    private long lastClickClientTick = Long.MIN_VALUE;
    /** the buffers of B, C and D (the base buffer is A's alone). */
    private double bufferB;
    private double bufferC;
    private double bufferD;

    public AutoClickerCheck(PlayerData data) {
        super(data, "Combat", "autoclicker");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        PacketSignal.Type previous = lastSignal;
        lastSignal = signal.getType();
        if (signal.getType() != PacketSignal.Type.SWING && signal.getType() != PacketSignal.Type.DROP) {
            dropSwings = 0; // the drop's swing arrives right after the drop, with nothing else in between
        }
        switch (signal.getType()) {
            case TICK_END:
                tickEndKnown = true;
                tickCounter++;
                usedThisTick = false;
                break;
            case PACKET_TICK:
                // a window that may hold several ticks spoils the interval E is measuring
                if (signal.getValue() == 0) {
                    lastAttackTick = Long.MIN_VALUE;
                }
                packetTickCounter++;
                break;
            case MOVE:
                if (!tickEndKnown) {
                    usedThisTick = false;
                }
                break;
            case USE:
                usedThisTick = true;
                break;
            case DIG_START:
                digging = true;
                delaySwings = 0; // a START comes after the delay, or with a click that skips it
                break;
            case DIG_END:
                if (signal.getValue() == 1 && digging) {
                    delaySwings = 5; // FINISHED of a digging the client started: its destroyDelay
                }
                digging = false;
                digEndTick = tickCounter;
                digEndAt = dev.prisma.ac.util.Clock.millis();
                break;
            case DROP:
                dropSwings = Math.min(dropSwings + 1, 4);
                break;
            case SWING:
                if (dropSwings > 0) {
                    dropSwings--; // the drop's swing: not a click
                    break;
                }
                if (delaySwings > 0 && !digging && !swingingAction(previous)) {
                    delaySwings--; // a destroyDelay swing: not a click
                    break;
                }
                onSwing();
                break;
            case ATTACK:
                onAttackPacket();
                break;
            default:
                break;
        }
    }

    /** an action whose own swing follows it in the same tick (a hit's swing is a click). */
    private static boolean swingingAction(PacketSignal.Type type) {
        return type == PacketSignal.Type.ATTACK || type == PacketSignal.Type.USE || type == PacketSignal.Type.DROP
                || type == PacketSignal.Type.DIG_START || type == PacketSignal.Type.DIG_END;
    }

    /** E: the interval in client ticks between a hit and the previous one. */
    private void onAttackPacket() {
        if (!isEnabled()) {
            return;
        }
        boolean modern = tickEndKnown && data.isModernClient() && data.supportsTickEnd();
        if (!modern && !(data.isPacketTickClient() && data.hasTickClock())) {
            return;
        }
        if (!modern && !data.isTickCertain()) {
            lastAttackTick = Long.MIN_VALUE;
            return;
        }
        long now = modern ? tickCounter : packetTickCounter;
        long last = lastAttackTick;
        lastAttackTick = now;
        if (last == Long.MIN_VALUE) {
            return;
        }
        long interval = now - last;
        if (interval < (long) setting("fixedMinInterval", 10.0) || interval > 60L) {
            // burst (A-D) or pause: not a "cooldown" hit
            return;
        }
        attackIntervals[attackCount % attackIntervals.length] = (int) interval;
        attackCount++;
        if (attackCount % attackIntervals.length != 0) {
            return;
        }
        int best = 0;
        int mode = 0;
        for (int v : attackIntervals) {
            int n = 0;
            for (int w : attackIntervals) {
                if (w == v) {
                    n++;
                }
            }
            if (n > best) {
                best = n;
                mode = v;
            }
        }
        if (best >= (int) setting("fixedMin", 11.0)) {
            bufferE += 1.0;
            if (bufferE > setting("maxBufferE", 1.5)) {
                bufferE = 0.0;
                fail("E: " + best + dev.prisma.ac.gui.Lang.t(" colpi su ", " hits out of ") + attackIntervals.length + dev.prisma.ac.gui.Lang.t(" allo stesso intervallo esatto di ", " at the same exact interval of ")
                        + mode + dev.prisma.ac.gui.Lang.t(" tick (colpo al tick del cooldown, letto dal client)", " ticks (hit on the cooldown tick, read by the client)"));
            }
        } else {
            bufferE = Math.max(0.0, bufferE - setting("rewardE", 0.5));
        }
    }

    private void onSwing() {
        if (!isEnabled()) {
            return;
        }
        // Digging, right after digging, or the swing of a right click: not a click.
        if (digging || usedThisTick || (tickEndKnown && tickCounter - digEndTick <= 2)
                || dev.prisma.ac.util.Clock.millis() - digEndAt < 150L) {
            return;
        }
        double now = tickEndKnown ? tickCounter : dev.prisma.ac.util.Clock.millis() / 50.0;
        // a lag spike delivers several ticks of a 1.9 - 1.21.1 client at once, and the clock reads their
        // clicks as one burst; their movement packets still count those ticks (one per packet: PlayerData's client
        // tick estimate jumps by the whole freeze on the first one). A takes the longer of the two readings for each
        // interval: the clock comes out short in a burst, the packets while standing still (no packet), and a longer
        // reading only makes A more lenient. B, C and D keep the clock, which is noisier and so more lenient, unless
        // the packets count at least one tick more: the zeros of a burst would read as a flat distribution (D) and
        // break the rhythm of a clicker (C).
        long clientTick = packetTickCounter;
        boolean packetClock = !tickEndKnown && data.isPacketTickClient() && data.hasTickClock();
        if (!Double.isNaN(lastClickTick)) {
            double interval = now - lastClickTick;
            if (interval <= STREAK_BREAK) {
                long ticks = packetClock && lastClickClientTick != Long.MIN_VALUE ? clientTick - lastClickClientTick : -1L;
                intervals.addLast(ticks >= interval + 1.0 ? (double) ticks : interval);
                while (intervals.size() > 100) {
                    intervals.removeFirst();
                }
                spans.addLast(ticks >= 0L ? Math.max(interval, (double) ticks) : interval);
                while (spans.size() > 20) {
                    spans.removeFirst();
                }
                clicksSinceStats++;
                evaluate();
            }
        }
        lastClickTick = now;
        lastClickClientTick = clientTick;
    }

    private void evaluate() {
        // --- A: CPS over the last 20 ---
        if (spans.size() >= 20) {
            double sum = 0.0;
            int n = 0;
            for (double v : spans) {
                sum += v;
                n++;
            }
            double cps = sum <= 0.0 ? 999.0 : n / (sum * 0.05);
            if (cps > setting("maxCps", 20.0)) {
                increaseBuffer(0.5, setting("maxBuffer", 5.0), "A: " + MathUtil.round(cps, 1) + " CPS");
            }
        }

        // --- B, C, D: every 25 new clicks, over full windows ---
        if (clicksSinceStats < 25 || intervals.size() < 50) {
            return;
        }
        clicksSinceStats = 0;

        double[] all = new double[intervals.size()];
        int i = 0;
        for (double v : intervals) {
            all[i++] = v;
        }
        double[] last50 = java.util.Arrays.copyOfRange(all, all.length - 50, all.length);

        double mean50 = mean(last50);
        double std50 = Math.sqrt(variance(last50, mean50));
        // 0.12.1: the A-D buffer never went down: an occasional honest hit added up over the whole match.
        // A's buffer drains every 25 clicks, B, C and D each drain their own (judge).
        decreaseBuffer(setting("reward", 0.5));
        bufferB = judge(bufferB, mean50 <= 5.0 && std50 < setting("minDeviation", 0.2), 2.0, "B", DEFAULT_LIMIT_B,
                dev.prisma.ac.gui.Lang.t("intervalli costanti (media ", "constant intervals (mean ") + MathUtil.round(mean50, 2)
                        + dev.prisma.ac.gui.Lang.t(" tick, deviazione ", " ticks, deviation ") + MathUtil.round(std50, 3) + ")");

        if (all.length >= 100) {
            double mean = mean(all);
            double var = variance(all, mean);

            // C - periodic rhythm. Clicks are consumed in whole ticks, so
            // a fixed-rhythm clicker (8 CPS = 2.5 ticks) comes out as 2,3,2,3...
            // and the deviation of the single interval does not expose it. But the
            // sum of 5 consecutive intervals of a fixed rhythm is almost
            // always the same; that of a hand is not, because the small
            // hesitations add up.
            int k = 5;
            double[] sums = new double[all.length - k + 1];
            for (int s0 = 0; s0 < sums.length; s0++) {
                double q = 0.0;
                for (int j = 0; j < k; j++) {
                    q += all[s0 + j];
                }
                sums[s0] = q;
            }
            double sumStd = Math.sqrt(variance(sums, mean(sums)));
            bufferC = judge(bufferC, mean <= 4.0 && sumStd < setting("minRhythmDeviation", 0.9), 1.5, "C", DEFAULT_LIMIT_CD,
                    dev.prisma.ac.gui.Lang.t("ritmo periodico (deviazione su 5 click ", "periodic rhythm (deviation over 5 clicks ") + MathUtil.round(sumStd, 3) + ")");

            // D - flat distribution: no tail of hesitations.
            double excessKurtosis = 0.0;
            if (var > 0.05) {
                double m4 = 0.0;
                for (double v : all) {
                    double d = v - mean;
                    m4 += d * d * d * d;
                }
                m4 /= all.length;
                excessKurtosis = m4 / (var * var) - 3.0;
            }
            bufferD = judge(bufferD, var > 0.05 && mean <= 5.0 && excessKurtosis < setting("minKurtosis", -1.2), 1.5, "D",
                    DEFAULT_LIMIT_CD,
                    dev.prisma.ac.gui.Lang.t("distribuzione piatta (curtosi ", "flat distribution (kurtosis ") + MathUtil.round(excessKurtosis, 2) + ")");
        }
    }

    /**
     * one evaluation of B, C or D on its own buffer. A signal adds {@code amount} and flags beyond
     * maxBuffer&lt;test&gt;; an evaluation without it takes away reward&lt;test&gt;. Each test has to repeat by
     * itself: an even hand that hits C once and D once in a while no longer adds the two up.
     */
    private double judge(double held, boolean signal, double amount, String test, double defaultLimit, String info) {
        if (!signal) {
            return Math.max(0.0, held - setting("reward" + test, DEFAULT_REWARD));
        }
        double limit = setting("maxBuffer" + test, defaultLimit);
        held = Math.min(held + amount, limit * 3.0);
        data.debug("&7" + getName() + " " + test + " buffer: " + Math.round(held * 100.0) / 100.0 + "/" + limit + " " + info);
        if (held > limit) {
            fail(test + ": " + info);
            return 0.0;
        }
        return held;
    }

    private static double mean(double[] values) {
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.length;
    }

    private static double variance(double[] values, double mean) {
        double sum = 0.0;
        for (double v : values) {
            double d = v - mean;
            sum += d * d;
        }
        return sum / values.length;
    }
}
