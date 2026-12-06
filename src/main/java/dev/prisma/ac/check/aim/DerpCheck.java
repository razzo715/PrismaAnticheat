package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Derp (0.12): the head that turns on its own.
 *
 * <h3>The modules</h3>
 * "Derp" (Wurst, Vape, LiquidBounce) sends fake rotations to the server to
 * show the others a crazy head: random yaw and pitch every tick
 * ("random"), or a continuous spin at a fixed speed ("spin"). The
 * player sees their normal view; the rotations are only in the packets.
 * "NoHead" sends a pitch beyond +-90 degrees: that one is already caught by
 * {@code invalid}. It is not a combat advantage, but it is the sure
 * signature of a modified client.
 *
 * <h3>A - impossible reversals (random)</h3>
 * A hand does not reverse the direction of the view by 45 degrees every tick:
 * a tick lasts 50 ms, the wrist moves at most at 8-10 Hz and with amplitudes
 * of a few millimeters. Out of 16 consecutive rotations (never more than
 * {@code gapMs} apart) {@code bigMin} are "big" (at least {@code bigYaw} degrees
 * of yaw or {@code bigPitch} of pitch) AND {@code flipsMin} (5) reverse the
 * direction of the turn compared to the previous one, both of at least 20
 * degrees. A lag that bunches up packets makes big rotations, but all in the
 * same direction.
 *
 * <h3>B - constant-speed spin (spin)</h3>
 * A turn made by hand has a bell-shaped profile: it starts, speeds up, slows
 * down. A module adds the same number of degrees every tick. Consecutive
 * rotations in the same direction are counted, of at least {@code spinMin}
 * degrees, with the speed within {@code spinSpread} (8%) of the first one:
 * {@code spinTicks} in a row (60 = 3 seconds). A controller stick at full
 * deflection also has a constant speed, but it does not keep up a whole
 * turn for three seconds.
 *
 * Excluded: teleports, vehicles, Bedrock, spectators. Does not punish by
 * default.
 */
public final class DerpCheck extends Check {

    private static final int WINDOW = 16;

    // A
    private final boolean[] big = new boolean[WINDOW];
    private final boolean[] flip = new boolean[WINDOW];
    private int head;
    private int filled;
    private double prevYawDelta;
    private long lastAt;

    // B
    private int spinCount;
    private int spinSign;
    private double spinFirst;

    public DerpCheck(PlayerData data) {
        super(data, "Aim", "derp");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }
        long now = Clock.millis();
        if (data.viewTurnedByServer() || data.isInVehicle() || data.isBedrockClient() || data.isSpectator()) {
            reset();
            lastAt = now;
            return;
        }
        double dyaw = MathUtil.wrapDegrees(update.getTo().getX() - update.getFrom().getX());
        double dpitch = update.getTo().getY() - update.getFrom().getY();
        if (Math.abs(dyaw) < 1.0e-4 && Math.abs(dpitch) < 1.0e-4) {
            return;
        }
        long gap = now - lastAt;
        lastAt = now;
        if (gap > (long) setting("gapMs", 400.0)) {
            reset(); // pause: the window restarts
        }
        // 0.12.1: the buffer never went down (it matters only if maxBuffer is raised above 1: by default it triggers at once)
        decreaseBuffer(setting("reward", 0.002));

        // ---- A: big rotations that reverse direction ----
        boolean isBig = Math.abs(dyaw) >= setting("bigYaw", 45.0) || Math.abs(dpitch) >= setting("bigPitch", 40.0);
        boolean flips = Math.abs(dyaw) >= 20.0 && Math.abs(prevYawDelta) >= 20.0 && dyaw * prevYawDelta < 0.0;
        prevYawDelta = dyaw;
        big[head] = isBig;
        flip[head] = flips;
        head = (head + 1) % WINDOW;
        filled = Math.min(WINDOW, filled + 1);
        if (filled == WINDOW) {
            int bigs = 0;
            int inversions = 0;
            for (int i = 0; i < WINDOW; i++) {
                if (big[i]) {
                    bigs++;
                }
                if (flip[i]) {
                    inversions++;
                }
            }
            if (bigs >= (int) setting("bigMin", 12.0) && inversions >= (int) setting("flipsMin", 5.0)) {
                reset();
                increaseBuffer(1.0, setting("maxBuffer", 0.5), "A: " + bigs + dev.prisma.ac.gui.Lang.t(" rotazioni grandi su ", " big rotations out of ") + WINDOW
                        + dev.prisma.ac.gui.Lang.t(" con ", " with ") + inversions + dev.prisma.ac.gui.Lang.t(" inversioni di verso (testa che gira a caso)", " direction reversals (head spinning at random)"));
                return;
            }
        }

        // ---- B: constant-speed spin ----
        double speed = Math.abs(dyaw);
        int sign = dyaw > 0.0 ? 1 : -1;
        if (speed >= setting("spinMin", 8.0) && speed <= 120.0 && Math.abs(dpitch) < 5.0
                && (spinCount == 0 || (sign == spinSign
                && Math.abs(speed - spinFirst) <= spinFirst * setting("spinSpread", 0.08)))) {
            if (spinCount == 0) {
                spinSign = sign;
                spinFirst = speed;
            }
            spinCount++;
            if (spinCount >= (int) setting("spinTicks", 60.0)) {
                int n = spinCount;
                spinCount = 0;
                increaseBuffer(1.0, setting("maxBuffer", 0.5), "B: " + n + dev.prisma.ac.gui.Lang.t(" rotazioni di fila a ", " rotations in a row at ")
                        + MathUtil.round(spinFirst, 1) + dev.prisma.ac.gui.Lang.t(" gradi a tick, sempre nello stesso verso (giro a", " degrees per tick, always in the same direction (spinning at")
                        + dev.prisma.ac.gui.Lang.t(" velocita' costante)", " constant speed)"));
            }
        } else {
            spinCount = 0;
            if (speed >= setting("spinMin", 8.0) && speed <= 120.0 && Math.abs(dpitch) < 5.0) {
                spinCount = 1;
                spinSign = sign;
                spinFirst = speed;
            }
        }
    }

    private void reset() {
        java.util.Arrays.fill(big, false);
        java.util.Arrays.fill(flip, false);
        head = 0;
        filled = 0;
        prevYawDelta = 0.0;
        spinCount = 0;
    }
}
