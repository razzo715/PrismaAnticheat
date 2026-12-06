package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.physics.FluidTouch;
import dev.prisma.ac.prediction.PredictionEngine;
import dev.prisma.ac.util.Clock;

/**
 * CHECK 16 - NoSlow.
 *
 * While you eat, drink, draw a bow or raise the shield, Minecraft reduces your
 * speed to 20%. It's a strict client rule: it depends neither on the terrain nor
 * on potions, so the allowed maximum is much easier to pin down
 * than in the speed check.
 *
 * NoSlow removes that reduction, and it's one of the most used modules in PvP
 * because it lets you eat without slowing down.
 *
 * <h3>The tricky part</h3>
 * It's not the calculation, it's knowing <b>when</b> the player is really using an
 * item. That data comes from the main thread and is sampled every 2 ticks:
 * if the player stops eating between one sample and the next, for 100 ms
 * they still appear slowed down while they've already regained speed.
 *
 * That's why the check waits to see the excess for several ticks in a row before
 * accumulating: a single tick of misalignment must not count.
 *
 * <h3>0.12.1: in a liquid the engine leaves out</h3>
 * Eating while standing still in flowing water flagged. The exact engine does not model currents, and on those ticks
 * the check used its fixed walking maximum (0.10 x 0.2 = 0.02), while a current alone carries a player at 0.07
 * blocks a tick. In a liquid the tick now follows vanilla: the speed of a tick is at most the previous one times the
 * friction of the liquid (water 0.8, 0.9 sprinting, 0.96 with Dolphin's Grace; lava 0.5), plus the push of a current
 * (0.014 in water, 0.007 in lava, only where a touched cell flows), plus the swimming acceleration with the item in
 * use (0.02 x 0.277 on the diagonal, more with Depth Strider). It holds whatever the current, the item and the
 * direction. The previous speed counts at most up to the limit of its own tick, so a NoSlow client (full
 * acceleration, 0.0196) cannot build its own margin: the limit stays at the vanilla one (0.033 in still water, 0.103
 * with the current) while the client settles at 0.098 and 0.168. Not judged here: entities in contact, pushes,
 * packets that cover more than one tick, the first tick after a teleport. Bedrock clients keep the fixed maximum.
 *
 * <h3>0.12.1: the walking maximum</h3>
 * {@code walkSpeed} was 0.10, the speed attribute, not the distance per tick (0.216): walking diagonally with an item
 * in use on a tick out of the model (0.061 in vanilla, for example on top of a boat) went over 0.02. The factory
 * value is now 0.22, and the item reduction follows the client's input, which is 1.41 times longer on the diagonal
 * (up to the full input): 0.22 x 0.2 x 1.41 = 0.062.
 */
public final class NoSlowCheck extends AdvantageCheck {

    /** how long a higher liquid limit (sprint, Dolphin's Grace, Depth Strider, an entity) is kept. */
    private static final long HOLD_MS = 1500L;
    /** the largest push of a water current in one tick (Entity.updateFluidHeightAndDoFluidPushing). */
    private static final double WATER_PUSH = 0.014;
    /** the largest push of a lava current: 0.007 in ultrawarm dimensions, at least 0.0045 nearly still. */
    private static final double LAVA_PUSH = 0.007;
    /** the swimming acceleration without Depth Strider (travelInFluid), also the one in lava. */
    private static final double FLUID_SPEED = 0.02;
    /** rounding margin of the liquid rule. */
    private static final double LIQUID_EPS = 0.001;
    /** the lowest box (swimming, crawling): a liquid it touches, the real box touches too. */
    private static final double LOW_HEIGHT = 0.6;
    /** the highest box (standing): every current that can push the player touches it. */
    private static final double STANDING_HEIGHT = 1.8;
    private static final long NEVER = Long.MIN_VALUE / 2;

    /** bench only, every tick the liquid rule judged as {speed, limit, excess}; null on a server. */
    public static volatile java.util.function.Consumer<double[]> testEvents;

    private int streak;

    // the previous movement, for the liquid rule
    private boolean havePrevious;
    private double previousSpeed;
    /** The liquid limit of the previous movement, infinite if the liquid rule did not judge it. */
    private double previousLimit = Double.POSITIVE_INFINITY;
    /** The liquid limit of this movement (set by judge). */
    private double liquidLimit = Double.POSITIVE_INFINITY;
    /** The liquids surely touched at its start (lowest box), {@link FluidTouch#UNKNOWN} if not looked at. */
    private int previousInside = FluidTouch.UNKNOWN;
    /** The liquids and currents the highest box touched at its start. */
    private int previousAround = FluidTouch.UNKNOWN;

    // the higher liquid limits, kept for HOLD_MS after they were last seen
    private long sprintSeenAt = NEVER;
    private long dolphinSeenAt = NEVER;
    private long pushersSeenAt = NEVER;
    private double heldSwimSpeed = FLUID_SPEED;
    private long heldSwimSpeedAt = NEVER;

    public NoSlowCheck(PlayerData data) {
        super(data, "Movement", "noslow");
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            havePrevious = false;
            return;
        }

        MovementContext context = data.getContext();
        long now = Clock.millis();
        holdLiquidLimits(context, now);
        // the liquids at the start of this movement, looked at only while an item is in use
        int inside = FluidTouch.UNKNOWN;
        int around = FluidTouch.UNKNOWN;
        if (context.usingItem && !data.isBedrockClient()) {
            double scale = context.attributesKnown ? context.attrScale : 1.0;
            double width = 0.6F * (float) scale;
            double x = update.getX() - update.getDeltaX();
            double y = update.getY() - update.getDeltaY();
            double z = update.getZ() - update.getDeltaZ();
            int protocol = data.getClientProtocol();
            inside = FluidTouch.at(data.getCollisionSnapshot(), now, x, y, z, width, LOW_HEIGHT * scale, protocol,
                    false);
            around = FluidTouch.at(data.getCollisionSnapshot(), now, x, y, z, width, STANDING_HEIGHT * scale,
                    protocol, true);
        }
        liquidLimit = Double.POSITIVE_INFINITY;
        judge(update, context, now, inside, around);
        havePrevious = update.getTicks() == 1 && !data.recentlyTeleported();
        previousSpeed = update.getDeltaXZ();
        previousLimit = liquidLimit;
        previousInside = inside;
        previousAround = around;
    }

    private void judge(MovementUpdate update, MovementContext context, long now, int inside, int around) {
        if (!context.usingItem || data.isInVehicle() || data.isGliding()
                || data.canFlyLegitimately() || context.riptiding || data.inRiptideWindow()
                || data.recentlyTeleported() || data.recentlyDamaged()) {
            // the Riptide window too, so no streak built in its tail flags on the first tick after it
            streak = 0;
            idle();
            return;
        }

        // If the engine can predict this tick, the limit comes from it: the
        // reduction to 20% is already inside its maximum acceleration.
        // Otherwise we fall back on the textbook threshold.
        dev.prisma.ac.prediction.Prediction prediction = data.getPrediction();
        if (prediction != null && prediction.isExplainedByExactEngine()) {
            // 0.12.1 (physics phase 2): the exact engine redid the tick (item in use included) and it matches
            streak = 0;
            idle();
            return;
        }
        double max;
        String where = "";
        if (prediction != null && prediction.isPredictable()) {
            max = prediction.getAllowedWithItem();
        } else if (inside > 0) {
            // in a liquid (currents included), the previous tick bounds this one
            if (!havePrevious || update.getTicks() != 1 || data.recentlyPushed() || now - pushersSeenAt <= HOLD_MS) {
                streak = 0;
                idle();
                return;
            }
            max = liquidMax(context, now, inside, around);
            liquidLimit = max;
            where = " " + dev.prisma.ac.gui.Lang.t("(in un liquido)", "(in a liquid)");
        } else {
            max = fixedMax(update, context);
        }

        double excess = update.getDeltaXZ() - max;
        java.util.function.Consumer<double[]> events = testEvents;
        if (events != null && liquidLimit != Double.POSITIVE_INFINITY) {
            events.accept(new double[]{update.getDeltaXZ(), max, excess});
        }
        if (excess <= 0.0) {
            streak = 0;
            idle();
            return;
        }

        // Continuity is needed: a single tick can be a sampling misalignment.
        streak++;
        if (streak < (int) setting("minStreak", 4.0)) {
            return;
        }

        feedAdvantage(excess, "v=" + MathUtil.round(update.getDeltaXZ(), 3)
                + " max=" + MathUtil.round(max, 3) + where);
    }

    /** The textbook maximum, for the ticks the engines leave out on land (and for Bedrock clients). */
    private double fixedMax(MovementUpdate update, MovementContext context) {
        double base = context.sprinting ? setting("sprintSpeed", 0.28) : setting("walkSpeed", 0.22);
        if (context.speedAmplifier > 0) {
            base *= 1.0 + 0.2 * context.speedAmplifier;
        }
        // on the diagonal the reduced input is 1.41 times longer, up to the full input
        double max = base * Math.min(1.0, useMultiplier(context) * Math.sqrt(2.0));
        if (!update.isOnGround()) {
            max *= setting("airMultiplier", 1.35);
        }
        return max;
    }

    /** 0.12.1: an item that slows down less (use_effects from plugins or datapacks) raises the multiplier. */
    private double useMultiplier(MovementContext context) {
        return setting("useMultiplier", 0.2) * Math.max(1.0, PredictionEngine.maxUseSpeed(context) / 0.2);
    }

    /**
     * LivingEntity.travelInFluid. The speed left from the previous tick (times the friction of the medium
     * it started in), plus the push of a current, plus the acceleration of the input reduced by the item.
     */
    private double liquidMax(MovementContext context, long now, int inside, int around) {
        boolean sprint = now - sprintSeenAt <= HOLD_MS;
        boolean dolphin = now - dolphinSeenAt <= HOLD_MS;
        double waterFriction = dolphin ? 0.96 : sprint ? 0.9 : 0.8;
        double friction;
        if (previousInside > 0 && (previousInside & FluidTouch.WATER) != 0) {
            friction = waterFriction;
        } else if (previousInside == FluidTouch.LAVA && previousAround > 0
                && (previousAround & FluidTouch.WATER) == 0) {
            friction = 0.5;
        } else {
            // out of the liquid, or unknown: the air is the most (0.91, more with the 26.2 air_drag_modifier)
            double air = 1.0 - (1.0 - 0.91) * Math.max(0.0, context.attrAirDragModMin);
            friction = Math.max(Math.min(1.0, air), waterFriction);
        }

        // the push comes from the cells touched now or at the previous tick (the order differs between versions)
        int touched = (around > 0 ? around : 0) | (previousAround > 0 ? previousAround : 0);
        double push = 0.0;
        if (around < 0 || (touched & FluidTouch.WATER_CURRENT) != 0) {
            push += WATER_PUSH;
        }
        if (around < 0 || (touched & FluidTouch.LAVA_CURRENT) != 0) {
            push += LAVA_PUSH;
        }

        // the input reduced by the item: 0.98 x 0.2, 1.41 times longer on the diagonal, at most 1
        double input = Math.min(1.0, 0.98 * Math.sqrt(2.0) * useMultiplier(context));
        boolean water = around < 0 || ((around | inside) & FluidTouch.WATER) != 0;
        double speed = water ? Math.max(FLUID_SPEED, heldSwimSpeed) : FLUID_SPEED;
        // an excess of the previous tick does not raise this limit
        double carry = Math.min(previousSpeed, previousLimit);
        return friction * carry + push + speed * input + LIQUID_EPS;
    }

    /** sprint, Dolphin's Grace, entities in contact and the Depth Strider speed, kept for HOLD_MS. */
    private void holdLiquidLimits(MovementContext context, long now) {
        if (context.sprinting) {
            sprintSeenAt = now;
        }
        if (context.dolphinsGrace) {
            dolphinSeenAt = now;
        }
        if (context.nearbyPushers + context.nearbyHardColliders > 0) {
            pushersSeenAt = now;
        }
        // travelInFluid: speed += (getSpeed() - speed) x water efficiency (Depth Strider), getSpeed() with sprint
        double attr = context.attributesKnown ? context.attrSpeed
                : 0.1 * (1.0 + 0.2 * Math.max(0, context.speedAmplifier));
        double efficiency = Math.max(context.attrWaterEffMax, context.depthStrider / 3.0);
        efficiency = Math.max(0.0, Math.min(1.0, efficiency));
        boolean sprint = now - sprintSeenAt <= HOLD_MS;
        double swim = FLUID_SPEED + Math.max(0.0, attr * (sprint ? 1.3 : 1.0) - FLUID_SPEED) * efficiency;
        if (swim >= heldSwimSpeed || now - heldSwimSpeedAt > HOLD_MS) {
            heldSwimSpeed = swim;
            heldSwimSpeedAt = now;
        }
    }
}
