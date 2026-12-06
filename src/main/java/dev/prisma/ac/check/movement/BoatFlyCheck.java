package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 19 - Boat Fly.
 *
 * Boats are a historic hole in Minecraft: the vehicle's movement is decided
 * by the client driving it, and the server accepts it. Boat Fly exploits
 * exactly this and keeps the boat hovering in the air, or makes it climb.
 *
 * <h3>Why the previous version caught nothing</h3>
 * Two mistakes, each sufficient on its own:
 * <ul>
 *   <li>it ran on the PLAYER's position packets, which the client no longer
 *       sends inside a vehicle: the check simply never started;</li>
 *   <li>it considered the boat "resting" if {@code vehicle.isOnGround()}.
 *       Since 1.21.4 the server takes that value from the client's packet,
 *       i.e. from the cheat: the same mistake as NoFall, client data used
 *       as a guard against that very client.</li>
 * </ul>
 *
 * <h3>How it works now</h3>
 * VEHICLE_MOVE packets are read, i.e. the boat position the client sends
 * every tick, and compared against the boat physics:
 * <pre>
 *   in air:   vy(tick) = vy(prev tick) - 0.04        (no vertical friction)
 *             vh(tick) = vh(prev tick) * 0.9 + 0.04 (forward paddling)
 * </pre>
 * Every tick, the amount by which the boat rose or ran BEYOND this physics
 * is summed. A hover is worth 0.04 per tick, a climb much more.
 * Support (solid block, water) is sampled by the main thread by looking at
 * the world below the boat, NOT at what the client says.
 *
 * Landing cuts the fall (and would look like "rising relative to
 * gravity") for a single tick: this is why the excess of a single tick is
 * capped, and a series is needed to flag.
 */
public final class BoatFlyCheck extends AdvantageCheck {

    private static final double BOAT_GRAVITY = 0.04;
    private static final double AIR_INV_FRICTION = 0.9;
    private static final double PADDLE = 0.04;
    /** Cap on the excess of a single tick (landing produces one). */
    private static final double MAX_TICK_EXCESS = 0.1;

    private double lastX;
    private double lastY;
    private double lastZ;
    private boolean hasSample;
    private double lastDeltaY;
    private double lastDeltaH;

    public BoatFlyCheck(PlayerData data) {
        super(data, "Movement", "boatfly");
    }

    @Override
    protected double tolerance() {
        return setting("tolerance", 0.0); // config.yml
    }

    @Override
    protected double decay() {
        return setting("decay", 0.02); // config.yml
    }

    /** From the Netty thread: the boat position declared by the client. */
    public void onVehicleMove(double x, double y, double z) {
        if (!isEnabled()) {
            return;
        }
        MovementContext context = data.getContext();
        long now = dev.prisma.ac.util.Clock.millis();

        if (!context.inBoat
                || data.recentlyTeleported()
                || now - context.vehicleMountedAt < 1000L
                || now - context.vehicleCorrectedAt < 1000L
                || now - context.vehiclePushedAt < 1500L) {
            hasSample = false;
            resetAdvantage();
            return;
        }
        if (!hasSample) {
            store(x, y, z, 0.0, 0.0);
            hasSample = true;
            return;
        }

        double deltaY = y - lastY;
        double deltaH = Math.hypot(x - lastX, z - lastZ);

        // REALLY resting (according to the world, not the client), in water, or
        // on top of a block that makes it bounce: air physics does not apply.
        boolean supported = now - context.vehicleSupportedAt < 250L
                || now - context.vehicleWaterAt < 500L
                || now - context.vehicleBounceAt < 1500L;
        if (supported) {
            store(x, y, z, deltaY, deltaH);
            feedAdvantage(0.0, "");
            return;
        }

        double maxDeltaY = lastDeltaY - BOAT_GRAVITY;
        double maxDeltaH = lastDeltaH * AIR_INV_FRICTION + PADDLE;
        double excessY = deltaY - maxDeltaY - setting("verticalTolerance", 0.005);
        double excessH = deltaH - maxDeltaH - setting("horizontalTolerance", 0.01);
        double excess = Math.min(MAX_TICK_EXCESS, Math.max(excessY, excessH));

        store(x, y, z, deltaY, deltaH);
        feedAdvantage(excess, (excessY >= excessH ? dev.prisma.ac.gui.Lang.t("barca che non cade", "boat not falling") : dev.prisma.ac.gui.Lang.t("barca che accelera in aria", "boat accelerating in the air"))
                + " dY=" + MathUtil.round(deltaY, 4)
                + dev.prisma.ac.gui.Lang.t(" massimo=", " max=") + MathUtil.round(maxDeltaY, 4)
                + " v=" + MathUtil.round(deltaH, 3));
    }

    private void store(double x, double y, double z, double deltaY, double deltaH) {
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
        this.lastDeltaY = deltaY;
        this.lastDeltaH = deltaH;
    }
}
