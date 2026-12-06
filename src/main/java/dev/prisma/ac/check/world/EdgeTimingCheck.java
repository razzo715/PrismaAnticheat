package dev.prisma.ac.check.world;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.physics.EdgeTiming;
import dev.prisma.ac.physics.ExactEngine;

/**
 * CHECK - Edge timing: Eagle and automatic parkour.
 *
 * <h3>What it catches</h3>
 * <ul>
 *   <li><b>Eagle</b> ("legit scaffold"): presses shift only when the player is about to fall off the edge and
 *       releases it as soon as the block is under the feet.</li>
 *   <li><b>Automatic parkour</b>: jumps by itself in the last tick before leaving the block.</li>
 * </ul>
 * The physics is vanilla in both (shift really stops at the edge, the jump is real), so {@code scaffold} and the
 * physics engines see nothing.
 *
 * <h3>How</h3>
 * The exact engine redoes, from the start of the tick in which shift is pressed (or the player jumps), the following
 * ticks with the same keys but without shift (without the jump), in the world as the client sees it: k = the ticks
 * before the box would lose its support ({@link EdgeTiming}). The module always acts at k = 0, the last useful tick,
 * and Eagle releases shift in the tick of the placement or the next one. A hand taps shift on a rhythm, not on a
 * position: its start falls on k = 0..3 with an error of about one tick, and its release comes with a delay of its
 * own, different every time.
 * <ul>
 *   <li>Eagle: a bridging cycle is shift pressed at k &lt;= {@code maxK}, a block placed, shift released. Robotic =
 *       start at k = 0 and release within {@code maxRelease} ticks of the placement.</li>
 *   <li>Parkour: a jump at k &lt;= {@code maxK}. Robotic = k = 0. Only in combat by default
 *       ({@code parkourCombatOnly}): parkour players train exactly the last-tick jump.</li>
 * </ul>
 * Out of the last {@code window} cycles, {@code minRobotic} robotic make a flag ({@code parkourMinRobotic} out of the
 * last {@code window} jumps for parkour: experts aim for the last tick on purpose); the window then starts over.
 * Holding shift for the whole bridge makes no cycle. Clients without the input packet (before 1.21.2) and
 * Bedrock are not judged (the exact engine does not run for them). Alerts and punishments are off by default.
 */
public final class EdgeTimingCheck extends Check implements ExactEngine.EdgeListener {

    private final boolean[] eagle = new boolean[32];
    private int eagleCount;
    private int eagleNext;
    private final boolean[] parkour = new boolean[32];
    private int parkourCount;
    private int parkourNext;

    /** the open bridging cycle: k of its shift start, or -1 */
    private int cycleK = -1;
    private boolean cyclePlaced;

    /** Bench only: every cycle {0 = eagle / 1 = parkour, k, ticks from the placement to the release (eagle)}. */
    public static volatile java.util.function.Consumer<int[]> testEvents;

    public EdgeTimingCheck(PlayerData data) {
        super(data, "World", "edgetiming");
        data.getExactEngine().setEdgeListener(this);
    }

    @Override
    public void onShiftStart(int k) {
        if (!isEnabled() || k == EdgeTiming.UNKNOWN || k > (int) setting("maxK", 3.0)) {
            cycleK = -1;
            return;
        }
        cycleK = k;
        cyclePlaced = false;
    }

    @Override
    public void onPlace() {
        if (cycleK >= 0) {
            cyclePlaced = true;
        }
    }

    @Override
    public void onShiftRelease(int sincePlace) {
        int k = cycleK;
        boolean placed = cyclePlaced;
        cycleK = -1;
        if (!isEnabled() || k < 0 || !placed || sincePlace < 0) {
            return;
        }
        java.util.function.Consumer<int[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new int[]{0, k, sincePlace});
        }
        boolean robotic = k == 0 && sincePlace <= (int) setting("maxRelease", 1.0);
        eagle[eagleNext] = robotic;
        eagleNext = (eagleNext + 1) % window();
        eagleCount = Math.min(window(), eagleCount + 1);
        judge(eagle, eagleCount, (int) setting("minRobotic", 8.0), "Eagle", Lang.t("shift solo all'ultimo tick prima del bordo e rilasciato subito dopo il blocco",
                "shift only in the last tick before the edge and released right after the block"));
    }

    @Override
    public void onJump(int k) {
        if (!isEnabled() || k == EdgeTiming.UNKNOWN || k > (int) setting("maxK", 3.0)) {
            return;
        }
        java.util.function.Consumer<int[]> sink = testEvents;
        if (sink != null) {
            sink.accept(new int[]{1, k, -1});
        }
        if (setting("parkourCombatOnly", 1.0) >= 0.5 && !data.isInCombat((long) setting("combatMs", 10000.0))) {
            return;
        }
        parkour[parkourNext] = k == 0;
        parkourNext = (parkourNext + 1) % window();
        parkourCount = Math.min(window(), parkourCount + 1);
        judge(parkour, parkourCount, (int) setting("parkourMinRobotic", 10.0), "Parkour", Lang.t("salto sempre nell'ultimo tick prima del bordo",
                "jump always in the last tick before the edge"));
    }

    private int window() {
        return Math.max(2, Math.min(eagle.length, (int) setting("window", 10.0)));
    }

    private void judge(boolean[] ring, int count, int minRobotic, String what, String why) {
        int n = window();
        if (count < n) {
            return;
        }
        int robotic = 0;
        for (int i = 0; i < n; i++) {
            robotic += ring[i] ? 1 : 0;
        }
        if (robotic >= minRobotic) {
            increaseBuffer(1.0, 0.5, what + ": " + why + " (" + robotic + "/" + n + ")");
            java.util.Arrays.fill(ring, false);
            if (ring == eagle) {
                eagleCount = 0;
            } else {
                parkourCount = 0;
            }
        }
    }
}
