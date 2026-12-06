package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Multiple different rotations in the same client tick (0.12).
 *
 * <h3>The vanilla rule</h3>
 * The mouse moves the view between one tick and the next (MouseHandler.turnPlayer
 * turns per frame, outside Minecraft.tick): WITHIN a tick the rotation does not
 * change. All the movement packets of a tick therefore carry the same
 * rotation: the tick's own (LocalPlayer.sendPosition) and the possible
 * "duplicate" that precedes using an item in the air (useItem). Two
 * DIFFERENT rotations between one tick end and the next cannot come from an
 * unmodified client.
 *
 * <h3>Who does it</h3>
 * Clients that send a fake rotation, act, and send the real one back in the
 * same tick: LiquidBounce with "RotationTiming OnTick" (killaura and
 * scaffold: fake PosRot, hit or placement, real PosRot), the
 * "None + SendRotationPacket" mode, the BlockPlacer of crystal aura and packet
 * mine, Freeze. With the same position in both packets the
 * {@code timer} check does not count them (they are not movements) and
 * {@code silentaura} sees a zero sum over the tick: here rotations are counted,
 * not movements.
 *
 * <h3>What does NOT count</h3>
 * After a teleport (or a rotation imposed by the server) the client
 * immediately replies with the received rotation and then sends the tick's
 * own: two rotations in the same tick, legitimately. It stays silent for the
 * {@code recentlyTeleported} window. Vehicles, Bedrock and clients without
 * tick end (before 1.21.2, also via ViaVersion) are excluded.
 *
 * Deterministic: the buffer only serves to not react to an isolated anomalous
 * packet. Does not punish by default; if you want, {@code punishable: 1}.
 */
public final class MultiRotationCheck extends Check {

    private int rotationsThisTick;
    private boolean tickClean = true;
    private float firstYaw;
    private float firstPitch;
    private float lastYaw;
    private float lastPitch;

    public MultiRotationCheck(PlayerData data) {
        super(data, "Aim", "multirotation");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        // handleRotation calls the checks only for CHANGED rotations: the
        // in-air use duplicate (same rotation) does not get here.
        if (rotationsThisTick == 0) {
            firstYaw = update.getTo().getX();
            firstPitch = update.getTo().getY();
        }
        lastYaw = update.getTo().getX();
        lastPitch = update.getTo().getY();
        rotationsThisTick++;
        if (data.recentlyTeleported() || data.isInVehicle()) {
            tickClean = false;
        }
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.TICK_END) {
            endTick();
        }
    }

    private void endTick() {
        int rotations = rotationsThisTick;
        boolean clean = tickClean;
        rotationsThisTick = 0;
        tickClean = true;
        if (!isEnabled() || !data.supportsTickEnd() || !data.isModernClient() || data.isBedrockClient()) {
            return;
        }
        if (!clean || data.recentlyTeleported() || data.isInVehicle() || data.isSpectator()
                || Clock.millis() - data.getContext().lastVehicleAt < 1500L) {
            return;
        }
        if (rotations >= 2) {
            increaseBuffer(1.0, setting("maxBuffer", 2.0), rotations + dev.prisma.ac.gui.Lang.t(" rotazioni diverse nello stesso tick (", " different rotations in the same tick (")
                    + MathUtil.round(firstYaw, 2) + "/" + MathUtil.round(firstPitch, 2) + " -> "
                    + MathUtil.round(lastYaw, 2) + "/" + MathUtil.round(lastPitch, 2) + ")");
        } else {
            // very slow: an occasional anomalous packet does not accumulate
            decreaseBuffer(setting("decay", 0.001));
        }
    }
}
