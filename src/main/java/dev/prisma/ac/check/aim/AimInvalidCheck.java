package dev.prisma.ac.check.aim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 5 - Impossible rotations.
 *
 * The vanilla client clamps the pitch between -90 and +90 before even sending it
 * (Entity#setXRot saturates it). A packet with a pitch outside that range
 * cannot come from an unmodified client: it is a modified client.
 *
 * It costs two comparisons and has no false positives, so there is no reason not to
 * have it. It does not catch serious cheats, but broken clients and badly made patches it does.
 */
public final class AimInvalidCheck extends Check {

    private static final float PITCH_LIMIT = 90.0f;

    public AimInvalidCheck(PlayerData data) {
        super(data, "Aim", "invalid");
    }

    @Override
    public void onRotation(RotationUpdate update) {
        if (!isEnabled()) {
            return;
        }

        float pitch = update.getTo().getY();

        if (Math.abs(pitch) > PITCH_LIMIT) {
            // No buffer: it is impossible, so once is enough.
            fail("pitch=" + MathUtil.round(pitch, 3));
        }
    }
}
