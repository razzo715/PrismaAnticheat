package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * Base for the movement checks that measure an EXCESS instead of counting events.
 *
 * The idea comes from Grim's OffsetHandler. A check that counts "how many times it
 * went too fast" treats someone who goes over by a thousandth the same as someone
 * going twice as fast. Here instead we sum by how much it went over, in blocks: a tick
 * just above the threshold weighs almost nothing and drains by itself, while a small
 * but continuous advantage accumulates and gets caught anyway.
 *
 * <h3>The bug that made everyone flag sooner or later (v4)</h3>
 * The episode buffer NEVER drained: every advantage episode
 * (even just one every ten minutes, due to a desync) stayed there for
 * the whole session, and after 3-4 episodes the alert fired. On a long
 * match that meant flagging anyone. Now every clean tick also drains the
 * buffer ({@code bufferDecay}, default 0.01: an episode is
 * forgotten in about 10 seconds of clean play).
 */
public abstract class AdvantageCheck extends Check {

    private double advantage;

    protected AdvantageCheck(PlayerData data, String category, String name) {
        super(data, category, name);
    }

    /*
     * The thresholds. A check whose section in config.yml has other values overrides them with the same
     * values as fallbacks: the benches (no config.yml) and a config.yml without the key then use the shipped
     * thresholds, not these (Units.configFallbacks compares them).
     */

    /** Excess per tick below which the tick counts as clean. */
    protected double tolerance() {
        return setting("tolerance", 0.01);
    }

    /** How much the advantage drains on a clean tick. */
    protected double decay() {
        return setting("decay", 0.01);
    }

    /** Advantage, in blocks, that makes an episode. */
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.5);
    }

    /** Episodes (2 each) before the alert. */
    protected double maxBuffer() {
        return setting("maxBuffer", 4.0);
    }

    /** How much the buffer drains on a clean tick. */
    protected double bufferDecay() {
        return setting("bufferDecay", 0.01);
    }

    /**
     * @param excess how much it exceeded the allowed maximum, in blocks per tick.
     *               Negative or zero means within limits.
     */
    protected void feedAdvantage(double excess, String detail) {
        if (silencedByRiptide()) {
            idle(); // a Riptide window counts as an out-of-model tick (see Check#silencedByRiptide)
            return;
        }
        dev.prisma.ac.prediction.Prediction prediction = data.getPrediction();
        if (prediction != null && prediction.isConfirmedByExactEngine()) {
            excess = 0.0; // the exact engine redid this tick and it matches vanilla
        }
        if (excess > tolerance()) {
            advantage += excess;
        } else {
            advantage = Math.max(0.0, advantage - decay());
            decreaseBuffer(bufferDecay());
        }
        if (advantage > maxAdvantage()) {
            double reached = advantage;
            advantage = 0.0;
            increaseBuffer(2.0, maxBuffer(),
                    "vantaggio=" + MathUtil.round(reached, 3) + dev.prisma.ac.gui.Lang.t(" blocchi ", " blocks ") + detail);
        }
    }

    protected void resetAdvantage() {
        this.advantage = 0.0;
    }

    /** Out-of-model tick: the advantage is reset and the buffer drains as on a clean tick. */
    protected void idle() {
        this.advantage = 0.0;
        decreaseBuffer(bufferDecay());
    }

    protected double getAdvantage() {
        return advantage;
    }
}
