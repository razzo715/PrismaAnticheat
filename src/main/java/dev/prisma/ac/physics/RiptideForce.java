package dev.prisma.ac.physics;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * the push of a Riptide launch for each enchantment level. The push is data-driven (the
 * trident_spin_attack_strength effect of the riptide enchantment: 1.5 + 0.75 per level above the first in vanilla), so
 * a datapack can change it. A level counts as known only after the server has seen one launch with it give the
 * vanilla push; any other push marks every level unknown until the server restarts. Unknown = NaN: the exact engine
 * keeps that launch out of the model.
 */
public final class RiptideForce {

    /** The highest enchantment level the server keeps. */
    public static final int MAX_LEVEL = 255;
    /** How close a seen push must be to the vanilla one. */
    private static final double TOLERANCE = 1.0E-3;

    /** 1 = the level gave the vanilla push. */
    private static final AtomicIntegerArray CONFIRMED = new AtomicIntegerArray(MAX_LEVEL + 1);
    /** A push other than vanilla was seen (datapack): every level unknown. */
    private static volatile boolean datapack;

    private RiptideForce() {
    }

    /** The vanilla push of level {@code level} (1..255). */
    public static float vanilla(int level) {
        return 1.5F + 0.75F * (float) (level - 1);
    }

    /**
     * A launch seen by the server: {@code level} of the trident's Riptide, {@code force} the length of the push it
     * gave (0 or less = none).
     */
    public static void learn(int level, double force) {
        if (Double.isNaN(force) || Double.isInfinite(force)) {
            return;
        }
        if (level <= 0) {
            if (force > TOLERANCE) {
                datapack = true; // a push with no Riptide: another enchantment gives it
            }
            return;
        }
        if (level > MAX_LEVEL) {
            return;
        }
        if (Math.abs(force - vanilla(level)) <= TOLERANCE) {
            CONFIRMED.set(level, 1);
        } else {
            datapack = true;
        }
    }

    /**
     * The push for a trident with Riptide at {@code level}: 0 with no Riptide, NaN when unknown (a level never seen,
     * a datapack, {@code level} below 0 = an enchantment of another namespace on the trident).
     */
    public static float force(int level) {
        if (level < 0 || datapack) {
            return Float.NaN;
        }
        if (level == 0) {
            return 0.0F;
        }
        if (level > MAX_LEVEL || CONFIRMED.get(level) == 0) {
            return Float.NaN;
        }
        return vanilla(level);
    }

    /** Bench and tests: forget everything. */
    public static void reset() {
        datapack = false;
        for (int i = 0; i <= MAX_LEVEL; i++) {
            CONFIRMED.set(i, 0);
        }
    }
}
