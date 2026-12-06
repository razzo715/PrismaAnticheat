package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK - A view that never rests.
 *
 * <h3>The idea</h3>
 * A hand repeats itself all the time: a slow pan goes +1, +1, +1 mouse counts, and the moment the mouse is not
 * moved the view stays exactly where it is, tick after tick (0, 0, 0). Some aim cheats send their own rotations
 * (silent aim) and, to escape the checks that count identical rotations, never let the same step leave three
 * ticks in a row: a steady chase gets a one-count nudge every third tick, and a view that should rest "breathes"
 * one count out and one count back.
 *
 * <h3>What is measured</h3>
 * In combat, every client tick, the step of the view in mouse counts (the sensitivity quantum must be locked;
 * otherwise nothing is judged). Over a window of {@code windowTicks} ticks: how many runs of three identical steps
 * (resting included) there were, and how many one-count steps. Suspicious: no run of three at all, with at least
 * {@code minNudges} one-count steps. A person who keeps the mouse moving without ever pausing for 150 ms and
 * without ever repeating a step is not the problem; the many one-count nudges with no rest in between are.
 *
 * <h3>First phase</h3>
 * Alerts off by default: the flags only go to the flag log, so the thresholds are chosen on real players first.
 */
public final class AimRestCheck extends Check {

    /** Bench only: {runs of three, one-count steps, ticks} of every judged window. In production null. */
    public static volatile java.util.function.Consumer<int[]> testWindows;

    private boolean have;
    private float lastYaw;
    private float lastPitch;
    private long prevStep = Long.MIN_VALUE;
    private int run;
    private int ticks;
    private int runs;
    private int nudges;

    public AimRestCheck(PlayerData data) {
        super(data, "Aim", "rest");
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.TICK_END) {
            endTick();
        }
    }

    private void endTick() {
        float yaw = data.getRotation().getX();
        float pitch = data.getRotation().getY();
        SensitivityResolver resolver = data.getSensitivity();
        if (!judgeable(resolver)) {
            have = false;
            prevStep = Long.MIN_VALUE;
            run = 0;
            if (!data.isInCombat((long) setting("resetMs", 30000.0))) {
                ticks = 0;
                runs = 0;
                nudges = 0;
            }
            return;
        }
        if (!have) {
            have = true;
            lastYaw = yaw;
            lastPitch = pitch;
            return;
        }
        double q = resolver.getQuantum();
        long countsYaw = Math.round(MathUtil.wrapDegrees(yaw - lastYaw) / q);
        long countsPitch = Math.round((pitch - lastPitch) / q);
        lastYaw = yaw;
        lastPitch = pitch;
        if (Math.abs(countsYaw) > 2000 || Math.abs(countsPitch) > 2000) {
            prevStep = Long.MIN_VALUE; // a turn of the server or a huge flick: not a step to compare
            run = 0;
            return;
        }
        long step = (countsYaw << 20) ^ (countsPitch & 0xFFFFF);
        run = step == prevStep ? run + 1 : 1;
        prevStep = step;
        if (run == 3) {
            runs++;
        }
        if (Math.abs(countsYaw) + Math.abs(countsPitch) == 1) {
            nudges++;
        }
        ticks++;
        if (ticks >= (int) setting("windowTicks", 400.0)) {
            judge();
        }
    }

    private boolean judgeable(SensitivityResolver resolver) {
        if (!isEnabled() || !resolver.isLocked() || resolver.isUnquantized() || resolver.getQuantum() <= 0.0) {
            return false;
        }
        if (data.isPacketTickClient() || data.getUuid().getMostSignificantBits() == 0L) {
            return false; // 1.9 - 1.21.1: no tick of their own; Bedrock: consoles have aim assist
        }
        if (data.viewTurnedByServer() || data.isInVehicle() || data.isGliding() || data.isSpectator()
                || data.getCinematic().isCinematic()) {
            return false;
        }
        return data.isInCombat((long) setting("combatWindow", 3000.0));
    }

    private void judge() {
        int window = ticks;
        int repeated = runs;
        int ones = nudges;
        ticks = 0;
        runs = 0;
        nudges = 0;
        java.util.function.Consumer<int[]> sink = testWindows;
        if (sink != null) {
            sink.accept(new int[]{repeated, ones, window});
        }
        data.debug("&7rest " + repeated + " runs of 3, " + ones + " one-count steps in " + window + " ticks");
        if (repeated == 0 && ones >= (int) setting("minNudges", 40.0)) {
            increaseBuffer(1.0, setting("maxBuffer", 1.0), dev.prisma.ac.gui.Lang.t(
                    "mai tre passi uguali di fila in ", "never three identical steps in a row in ") + window
                    + dev.prisma.ac.gui.Lang.t(" tick, ", " ticks, ") + ones
                    + dev.prisma.ac.gui.Lang.t(" passi da un conteggio", " one-count steps"));
        } else {
            decreaseBuffer(setting("decay", 1.0));
        }
    }
}
