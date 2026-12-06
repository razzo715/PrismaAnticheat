package dev.prisma.ac.util;

/**
 * The clock of the whole plugin.
 *
 * In production it is simply System.currentTimeMillis() / nanoTime().
 * It exists because the trickiest false positives depend on TIMING: two
 * packets arriving back to back due to network jitter, a main thread
 * sample one tick late. With a replaceable clock those cases can
 * be reproduced in a test, tick by tick, without a running server.
 *
 * The plugin never calls {@link #set}: only the bench uses it.
 */
public final class Clock {

    private static volatile boolean fixed;
    private static volatile long fixedMillis;
    private static volatile long fixedNanos;

    private Clock() {
    }

    public static long millis() {
        return fixed ? fixedMillis : System.currentTimeMillis();
    }

    public static long nanos() {
        return fixed ? fixedNanos : System.nanoTime();
    }

    /** Tests only: freezes the clock at a precise instant. */
    public static void set(long millis) {
        fixedMillis = millis;
        fixedNanos = millis * 1_000_000L;
        fixed = true;
    }

    /** Tests only: goes back to the real clock. */
    public static void release() {
        fixed = false;
    }
}
