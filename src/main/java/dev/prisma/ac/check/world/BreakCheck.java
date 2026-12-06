package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Breaking (fast break, nuker, breaking from far away or without swinging).
 *
 * Techniques from Grim's "breaking" family (FastBreak, MultiBreak, FarBreak,
 * NoSwingBreak), rewritten from scratch.
 *
 * <ul>
 *   <li><b>A - fast break</b>: vanilla breaks a block when the sum of the
 *       "damage per tick" reaches 1. The server computes the damage per tick
 *       with {@code Block#getBreakSpeed(Player)} (tool, enchantments,
 *       Haste, Mining Fatigue, water, in the air) and we sample it every tick
 *       while the player digs, keeping the MAXIMUM. The minimum time is
 *       {@code (ceil(1 / danno) - 1) * 50 ms} (danno = damage; v8: the start
 *       tick already counts as the first hit): whoever finishes earlier gains
 *       time, and the gained time adds up in a balance (like Grim) that fires
 *       beyond one second of advantage. A packet delayed by the network is not
 *       enough: several blocks in a row are needed.</li>
 *   <li>(v8: the old B signal on the rhythm between one block and the next was
 *       removed: the vanilla 5-tick delay resets when switching blocks
 *       in some cases, and the signal was not reliable.)</li>
 *   <li><b>C - nuker</b> (client 1.21.2+): two DIFFERENT blocks started or
 *       finished in the same client tick. The client works on one block
 *       at a time.</li>
 *   <li><b>D - far away</b>: the broken block is beyond reach
 *       (BLOCK_INTERACTION_RANGE attribute) from the eyes. v8: only if it is the
 *       block the client was digging; breaks made by other plugins
 *       (vein miner, tree feller) go through the same event.</li>
 *   <li><b>E - without swinging</b> (1.21.2+): digging without sending the
 *       arm animation in the same tick. The client always sends it
 *       while digging.</li>
 * </ul>
 */
public final class BreakCheck extends Check {

    // ---- digging in progress (Netty writes, main thread samples the damage) ----
    private volatile int targetX;
    private volatile int targetY;
    private volatile int targetZ;
    private volatile boolean digging;
    private volatile double maxDamage;
    private long startAt;
    private double breakBalance;

    // ---- per client tick ----
    private boolean touchedThisTick;
    private long lastPosThisTick = Long.MIN_VALUE;
    private boolean swungThisTick;
    private boolean dugThisTick;

    public BreakCheck(PlayerData data) {
        super(data, "World", "breaking");
    }

    /** From the Netty thread: START, CANCELLED, FINISHED. */
    public void onDig(String action, int x, int y, int z) {
        if (!isEnabled()) {
            return;
        }
        long now = Clock.millis();
        boolean start = action.equals("START_DIGGING");
        boolean finish = action.equals("FINISHED_DIGGING");
        boolean cancel = action.equals("CANCELLED_DIGGING");
        if (!start && !finish && !cancel) {
            return;
        }
        boolean creative = data.getContext().creative;

        // C: nuker - different blocks in the same client tick.
        if (!cancel && data.supportsTickEnd()) {
            long pos = key(x, y, z);
            if (touchedThisTick && pos != lastPosThisTick && !creative) {
                increaseBuffer(1.0, setting("maxBuffer", 2.0),
                        dev.prisma.ac.gui.Lang.t("C: due blocchi nello stesso tick (", "C: two blocks in the same tick (") + x + "," + y + "," + z + ")");
            }
            touchedThisTick = true;
            lastPosThisTick = pos;
            dugThisTick = true;
        }

        if (start) {
            this.targetX = x;
            this.targetY = y;
            this.targetZ = z;
            this.maxDamage = 0.0;
            this.startAt = now;
            this.digging = true;
            return;
        }
        if (cancel) {
            if (sameTarget(x, y, z)) {
                digging = false;
            }
            return;
        }

        // FINISHED
        if (!digging || !sameTarget(x, y, z) || creative) {
            digging = false;
            return;
        }
        digging = false;
        double damage = maxDamage;
        if (damage <= 0.0 || damage >= 1.0) {
            // never sampled, or instant block: nothing to measure
            return;
        }
        // The client already adds the damage in the START tick, so the
        // FINISHED comes after ceil(1/damage) - 1 ticks.
        double predicted = (Math.ceil(1.0 / damage) - 1.0) * 50.0;
        double real = now - startAt;
        double diff = predicted - real;
        clamp();
        if (diff < setting("slackMs", 25.0)) {
            breakBalance *= 0.9;
        } else {
            breakBalance += diff;
        }
        if (breakBalance > setting("maxBalanceMs", 1000.0)) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0),
                    dev.prisma.ac.gui.Lang.t("A: blocco rotto in ", "A: block broken in ") + (long) real + dev.prisma.ac.gui.Lang.t(" ms (minimo ", " ms (minimum ") + (long) predicted
                            + dev.prisma.ac.gui.Lang.t(" ms, anticipo accumulato ", " ms, accumulated lead ") + (long) breakBalance + " ms)");
            breakBalance = 0.0;
        }
    }

    /** From the Netty thread: arm animation. */
    public void onSwing() {
        swungThisTick = true;
    }

    /** From the Netty thread: client tick end. */
    public void onTickEnd() {
        if (isEnabled() && dugThisTick && !swungThisTick && !data.getContext().creative) {
            increaseBuffer(0.5, setting("maxBuffer", 2.0), dev.prisma.ac.gui.Lang.t("E: scava senza muovere il braccio", "E: digs without swinging the arm"));
        }
        touchedThisTick = false;
        swungThisTick = false;
        dugThisTick = false;
    }

    /**
     * MAIN THREAD, every tick: the block they are digging and the damage per
     * tick that the server computes for them right now.
     */
    public boolean isDigging() {
        return digging;
    }

    public int[] getTarget() {
        return new int[]{targetX, targetY, targetZ};
    }

    public void sampleDamage(double damagePerTick) {
        if (damagePerTick > maxDamage) {
            maxDamage = damagePerTick;
        }
    }

    /** MAIN THREAD, from BlockBreakEvent: distance of the eyes from the block. */
    public void onBreak(int x, int y, int z, double distance, double range) {
        if (!isEnabled() || !sameTarget(x, y, z)) {
            // not the block the client was digging: a break by a plugin
            return;
        }
        double limit = range + setting("rangeSlack", 0.5);
        if (distance > limit) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0),
                    dev.prisma.ac.gui.Lang.t("D: blocco rotto a ", "D: block broken at ") + MathUtil.round(distance, 2) + dev.prisma.ac.gui.Lang.t(" blocchi (max ", " blocks (max ") + MathUtil.round(range, 2) + ")");
        } else {
            decreaseBuffer(setting("reward", 0.1));
        }
    }

    private boolean sameTarget(int x, int y, int z) {
        return x == targetX && y == targetY && z == targetZ;
    }

    private void clamp() {
        double limit = Math.max(1000.0, data.getTransactionPing());
        breakBalance = Math.max(-limit, Math.min(limit, breakBalance));
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }
}
