package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;

import java.util.ArrayDeque;
import java.util.List;

/**
 * CHECK - Automatic jump reset, from the jump key (0.12).
 *
 * <h3>The limit of velocity D</h3>
 * velocity D counts the knockbacks taken on the ground and wants the jump in
 * the exact tick in 19 out of 20. LiquidBounce 0.40 (Velocity "JumpReset")
 * only jumps if the player is sprinting and has a "Chance"; the "Intave" mode
 * jumps 50% of the time; "JumpByReceivedHits" only every so many hits. The
 * knockbacks without a jump lower the average and D sees nothing.
 *
 * <h3>The idea: count the ATTEMPTS, not the knockbacks</h3>
 * Since 1.21.2 the client declares its keys (PLAYER_INPUT): you can see when
 * the jump is PRESSED, even when it does not produce a jump (pressed late,
 * when the knockback has already lifted you). A jump reset attempt is a
 * press that starts from {@code early} ticks before to {@code late} ticks
 * after the knockback tick, with the feet on the ground before.
 * <ul>
 *   <li>a human cannot react (they see the hit when the knockback arrives):
 *       they anticipate from the opponent's rhythm, with an error of tens of
 *       ms, and hold the key as long as a finger holds it (70-150 ms, usually
 *       2-3 ticks). They get the right tick, and for one tick only, in a
 *       small fraction of the attempts;</li>
 *   <li>the module presses in the exact tick (hurtTime == 9, the first tick
 *       with the knockback) and on the next tick the key goes back to what it
 *       was: ONE tick. Always, whatever the Chance: when the module does not
 *       jump there is no attempt to count.</li>
 * </ul>
 * "Robotic" = the press starts in the knockback tick and lasts a single
 * tick. {@code minRobotic} robotic attempts out of {@code window} = module.
 * Someone holding the jump key (bhop) makes no attempts: there is no press
 * that starts. The knockback tick is the one of the movement that best
 * explains the knockback (the prediction engine, within the transaction
 * window; see PendingVelocity.getBestMove).
 *
 * Only native 1.21.2+ clients (the keys of old clients are made up by
 * ViaBackwards), not Bedrock. Does not punish by default.
 *
 * <h3>0.12.1: why it did not trigger on the real server</h3>
 * <ul>
 *   <li><b>teleports</b>: an attempt was discarded if the player had been
 *       teleported in the last second (or in twice the ping). But in combat
 *       they are teleported on every hit: the forced knockback of velocity,
 *       the pull-back of the corrections when another check flags. The
 *       module at 100% was never counted (on the bench, with a teleport after
 *       every hit: 0 sessions caught out of 6). Now it is discarded only if
 *       the client applied a teleport (the tick in which it confirms it)
 *       right in the ticks around the hit;</li>
 *   <li><b>the window</b>: blocks of 20 attempts with 19 robotic, i.e.
 *       40 hits taken before a sure verdict. Now it always counts the
 *       last {@code window} (14) and flags at {@code minRobotic} (13): the
 *       module falls in about fifteen hits, a skilled human (up to 30% of
 *       robotic attempts) has less than one chance in 600 000 per
 *       window;</li>
 *   <li><b>the hit tick</b>: first of all the one from the exact engine,
 *       which knows in which movement the knockback arrived even with the
 *       jump inside it.</li>
 * </ul>
 */
public final class JumpResetCheck extends Check {

    private static final int RING = 64;

    /** For every closed tick: its number, the jump key and feet on the ground at the end. */
    private final long[] tickOf = new long[RING];
    private final boolean[] jumpAt = new boolean[RING];
    private final boolean[] groundAt = new boolean[RING];
    /** 0.12.1: in the tick the client applied (confirmed) a teleport */
    private final boolean[] tpAt = new boolean[RING];
    /** For every recent movement: its number and the tick in which it arrived. */
    private final long[] moveOf = new long[RING];
    private final long[] moveTick = new long[RING];

    private boolean jumpKey;
    private boolean inputSeen;
    private boolean ground = true;
    /** Knockback ticks to judge when the ticks after them are closed. */
    private final ArrayDeque<Long> pending = new ArrayDeque<>();
    private long lastQueued = Long.MIN_VALUE;
    private long lastClosed = -1;

    /** 0.12.1: the outcomes of the latest attempts (true = robotic), sliding window */
    private final boolean[] recent = new boolean[64];
    private int recentPos;
    private int recentCount;

    /** Bench only: one line for every judged attempt. */
    public static volatile java.util.function.Consumer<String> testTrace;

    // ---- statistics for the bench ----
    private int totalAttempts;
    private int totalRobotic;

    public JumpResetCheck(PlayerData data) {
        super(data, "Combat", "jumpreset");
        java.util.Arrays.fill(tickOf, -1L);
        java.util.Arrays.fill(moveOf, -1L);
    }

    private static int slot(long n) {
        return (int) Math.floorMod(n, (long) RING);
    }

    // =====================================================================
    //  Inputs (Netty thread)
    // =====================================================================

    /** PLAYER_INPUT (1.21.2+): the jump key. */
    public void onInput(boolean jump) {
        jumpKey = jump;
        inputSeen = true;
    }

    @Override
    public void onMovement(MovementUpdate update) {
        ground = update.isOnGround();
        long move = data.getMoveIndex();
        int s = slot(move);
        moveOf[s] = move;
        moveTick[s] = data.getClientTick();
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() != PacketSignal.Type.TICK_END) {
            return;
        }
        // the counter has already advanced: this is the tick being closed
        long closed = data.getClientTick() - 1;
        int s = slot(closed);
        tickOf[s] = closed;
        jumpAt[s] = jumpKey;
        groundAt[s] = ground;
        // the client applies the teleport in the tick in which it confirms it: before that the position is still its own
        tpAt[s] = data.getTeleportConfirmTick() == closed;
        lastClosed = closed;
        long late = (long) setting("late", 2.0);
        while (!pending.isEmpty() && pending.peekFirst() + late <= closed) {
            evaluate(pending.pollFirst());
        }
    }

    /**
     * The knockbacks that close the window in this movement (the same as
     * velocity A). The real knockbacks, confirmed by the transactions,
     * are taken and their tick is queued.
     */
    public void onClosing(List<PendingVelocity> closing) {
        for (PendingVelocity p : closing) {
            if (p.kind != PendingVelocity.Kind.SET || p.isSuperseded() || p.isFallback() || p.isEarly()) {
                continue;
            }
            if (p.y < setting("minY", 0.2) || p.horizontal() < setting("minHorizontal", 0.2)) {
                continue;
            }
            // the tick in which the client applied the knockback: the movement that
            // explains it best (if actually taken), otherwise the first one after the confirmation
            long move;
            if (p.getExactMove() >= 0) {
                // 0.12.1: the exact engine knows in which movement the knockback arrived
                move = p.getExactMove();
            } else if (p.getBestMove() >= 0 && p.getBestOffset() <= setting("maxFitOffset", 0.03)) {
                move = p.getBestMove();
            } else if (p.getStart() != null) {
                move = p.getStartMove();
            } else {
                continue;
            }
            int s = slot(move);
            if (moveOf[s] != move) {
                continue;
            }
            long k = moveTick[s];
            if (k == lastQueued) {
                continue;
            }
            lastQueued = k;
            if (k + (long) setting("late", 2.0) <= lastClosed) {
                evaluate(k);
            } else {
                pending.addLast(k);
                while (pending.size() > 16) {
                    pending.pollFirst();
                }
            }
        }
    }

    // =====================================================================
    //  Judgement
    // =====================================================================

    private boolean known(long tick) {
        return tick >= 0 && tickOf[slot(tick)] == tick;
    }

    private boolean jump(long tick) {
        return jumpAt[slot(tick)];
    }

    private void evaluate(long k) {
        if (!isEnabled() || !inputSeen || !data.supportsTickEnd() || !data.isModernClient()
                || data.isBedrockClient() || data.isInVehicle() || data.canFlyLegitimately()) {
            return;
        }
        int early = (int) setting("early", 3.0);
        int late = (int) setting("late", 2.0);
        // 0.12.1: a teleport applied by the client around the hit: position and ground in those ticks are not
        // its own. The ones before or after (forced knockback, pull-back) do not touch the keys of the hit.
        for (long w = k - early - 1; w <= k + late; w++) {
            if (known(w) && tpAt[slot(w)]) {
                return;
            }
        }
        int groundTicks = Math.max(1, (int) setting("minGroundTicks", 1.0));
        // the press that starts closest to the knockback tick
        long press = Long.MIN_VALUE;
        for (int d = 0; d <= Math.max(early, late) && press == Long.MIN_VALUE; d++) {
            for (long w : new long[]{k - d, k + d}) {
                if (w < k - early || w > k + late || !known(w) || !known(w - 1)) {
                    continue;
                }
                if (jump(w) && !jump(w - 1)) {
                    press = w;
                    break;
                }
            }
        }
        if (press == Long.MIN_VALUE) {
            return; // no attempt: the jump was not pressed around the hit
        }
        // feet on the ground before (the press or the knockback, whichever comes first)
        long base = Math.min(press, k);
        for (long w = base - groundTicks; w < base; w++) {
            if (!known(w) || !groundAt[slot(w)]) {
                return;
            }
        }
        if (!known(k + 1)) {
            return;
        }
        boolean robot = press == k && !jump(k + 1);
        java.util.function.Consumer<String> sink = testTrace;
        if (sink != null) {
            StringBuilder keys = new StringBuilder();
            for (long w = k - early - 1; w <= k + late; w++) {
                keys.append(w == k ? "[" : "").append(known(w) ? (jump(w) ? "J" : "-") : "?")
                        .append(known(w) ? (groundAt[slot(w)] ? "g" : "a") : "?").append(w == k ? "]" : "").append(' ');
            }
            sink.accept((robot ? "ROBOT " : dev.prisma.ac.gui.Lang.t("umano ", "human ")) + "k=" + k + " press=" + (press - k) + " " + keys);
        }
        totalAttempts++;
        if (robot) {
            totalRobotic++;
        }
        // 0.12.1: the last `window` attempts, always (before: separate blocks)
        recent[recentPos] = robot;
        recentPos = (recentPos + 1) % recent.length;
        recentCount = Math.min(recentCount + 1, recent.length);
        int window = Math.max(4, Math.min(recent.length, (int) setting("window", 14.0)));
        if (recentCount < window) {
            return;
        }
        int robots = 0;
        for (int i = 1; i <= window; i++) {
            if (recent[Math.floorMod(recentPos - i, recent.length)]) {
                robots++;
            }
        }
        if (robots >= (int) setting("minRobotic", 13.0)) {
            recentCount = 0; // one verdict per group of attempts
            increaseBuffer(1.0, setting("maxBuffer", 0.5), dev.prisma.ac.gui.Lang.t("salto premuto nel tick esatto del knockback", "jump pressed on the exact knockback tick")
                    + dev.prisma.ac.gui.Lang.t(" e per un tick solo in ", " and for one tick only in ") + robots + dev.prisma.ac.gui.Lang.t(" degli ultimi ", " of the last ") + window + dev.prisma.ac.gui.Lang.t(" tentativi (jump reset automatico)", " attempts (automatic jump reset)"));
        } else if (!robot) {
            decreaseBuffer(setting("reward", 0.5) / window);
        }
    }

    /** For the bench: {attempts, of which robotic}. */
    public int[] getStats() {
        return new int[]{totalAttempts, totalRobotic};
    }
}
