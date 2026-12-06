package sim;

import java.util.Random;

/**
 * Bench only: a "zero-sum" autoclicker in the client's tick, written from a description of its behaviour in
 * words. No code, class or constant table of any client is in here.
 *
 * <p>Described ("from the description"): the target CPS is drawn uniformly between min and max every 30 ticks exactly,
 * and the interval is 20 / CPS ticks. Every 40 ticks it draws a pattern of 20 offsets, uniform in [-0.5, +0.6) ticks,
 * and keeps the first draw whose sum is under 0.05, trying up to 1024 times, so the mean interval stays 20 / CPS.
 * The next click is the last one plus the interval plus offset[i % 20], and a late clicker clicks several times in
 * the same tick. A "double click" with chance p adds one click at once and then skips the next one. The press lasts
 * min(100 ms, half the interval). The default setting is 8-8 CPS and a double-click chance of 0.
 *
 * <p>CHOSEN ("chosen, not derived"): the sum is compared in absolute value ("almost zero"); if none of the 1024
 * draws passes, the one with the smallest sum is kept; when the button goes down the clicker starts again (CPS,
 * pattern, offset index, the 30- and 40-tick timers) and clicks in that same tick; the offset index runs on across
 * patterns; the doubled click is in the same tick; the skipped click still uses its offset.
 */
final class ZeroSumClicker {

    /** Described: the CPS is drawn again every this many ticks. */
    static final int CPS_TICKS = 30;
    /** Described: a new pattern of offsets every this many ticks. */
    static final int PATTERN_TICKS = 40;
    /** Described: the pattern's length and the range of its offsets, ticks. */
    static final int PATTERN = 20;
    static final double OFFSET_LO = -0.5;
    static final double OFFSET_HI = 0.6;
    /** Described: the largest accepted sum of a pattern and the number of tries. */
    static final double SUM_MAX = 0.05;
    static final int TRIES = 1024;
    /** Described: the press lasts min(100 ms, half the interval). */
    static final double HOLD_MAX_MS = 100.0;

    private final Random rnd;
    private final double cpsMin;
    private final double cpsMax;
    private final double doubleChance;
    private final double[] pattern = new double[PATTERN];
    private final double[] draft = new double[PATTERN];

    private long startTick;
    private double interval;
    private double next;
    private long index;
    private boolean skip;

    ZeroSumClicker(Random rnd, double cpsMin, double cpsMax, double doubleChance) {
        this.rnd = rnd;
        this.cpsMin = cpsMin;
        this.cpsMax = cpsMax;
        this.doubleChance = doubleChance;
    }

    /** The button goes down in this client tick: everything starts again, the first click is in this tick. */
    void start(long tick) {
        startTick = tick;
        drawCps();
        drawPattern();
        next = tick;
        index = 0;
        skip = false;
    }

    /** The clicks of this client tick (0, 1 or more); call it once per tick while the button is down. */
    int clicks(long tick) {
        long since = tick - startTick;
        if (since > 0 && since % CPS_TICKS == 0) {
            drawCps();
        }
        if (since > 0 && since % PATTERN_TICKS == 0) {
            drawPattern();
        }
        int n = 0;
        while (next <= tick) {
            if (skip) {
                skip = false;
            } else {
                n++;
                if (doubleChance > 0.0 && rnd.nextDouble() < doubleChance) {
                    n++;
                    skip = true;
                }
            }
            next += interval + pattern[(int) (index++ % PATTERN)];
        }
        return n;
    }

    /** How long a press lasts now, ms: min(100 ms, half the interval). */
    double holdMs() {
        return Math.min(HOLD_MAX_MS, interval * 50.0 / 2.0);
    }

    private void drawCps() {
        double cps = cpsMin + rnd.nextDouble() * (cpsMax - cpsMin);
        interval = 20.0 / cps;
    }

    private void drawPattern() {
        double best = Double.MAX_VALUE;
        for (int t = 0; t < TRIES; t++) {
            double sum = 0.0;
            for (int k = 0; k < PATTERN; k++) {
                draft[k] = OFFSET_LO + rnd.nextDouble() * (OFFSET_HI - OFFSET_LO);
                sum += draft[k];
            }
            if (Math.abs(sum) < best) {
                best = Math.abs(sum);
                System.arraycopy(draft, 0, pattern, 0, PATTERN);
            }
            if (Math.abs(sum) < SUM_MAX) {
                return;
            }
        }
    }
}
