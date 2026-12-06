package dev.prisma.ac.check.movement;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

/**
 * CHECK 15 - Speed.
 *
 * Compares the horizontal displacement per tick with the maximum that the
 * player can reach, given what they are doing.
 *
 * <h3>The numbers it starts from</h3>
 * <pre>
 *   walking             ~0.216 blocks/tick (the attribute is 0.10: on the ground it settles at 0.098/(1-0.546))
 *   sprint              ~0.28
 *   speed potion        +20% per level
 *   slowness            -15% per level
 *   ice                 friction 0.98 instead of 0.6: speed rises a lot
 *   sprint-jump         bursts well above average in the ticks right after the jump
 * </pre>
 *
 * <h3>Why comparing and flagging is not enough</h3>
 * Sprint-jumping produces single ticks well beyond the average, and they are legitimate.
 * That is why the check does not count the overshoots but sums them in blocks
 * (see {@link AdvantageCheck}): a short burst drains by itself, a
 * constant advantage does not.
 *
 * <h3>What is missing, stated plainly</h3>
 * The maximums below are textbook values, <b>not measured on your server</b>.
 * Also missing are the exceptions for pistons, slime, elytra wind, snow
 * layers and blocks with friction modified by datapacks. Keep {@code hitCancelMs}
 * at 0 and watch the alerts until you have recorded a session of normal
 * running with /prisma record.
 *
 * <h3>0.12.1: momentum</h3>
 * Fixed maximums do not know where the player is coming from. Someone jumping from ice (0.5 blocks per tick) into a
 * water hole enters the out-of-model ticks still fast, and the water maximum (0.16) flagged them. Now momentum
 * counts too: the speed of the last tick judged clean by the engine, which drains on every out-of-model tick
 * as in vanilla (x0.91, air friction, the most generous). Only a momentum that wears off is allowed:
 * someone holding a constant speed goes back to the fixed maximum within a few ticks.
 *
 * <h3>0.12.1: walking on out-of-model ground</h3>
 * The walking maximum was 0.10, the speed attribute, not the distance per tick: a player walking on top of a boat
 * (every tick out of model, "on top of an entity") settles at 0.216 once the momentum of the last judged tick has
 * drained, and was flagged after a few seconds. The factory value is now 0.22, as the sprint one (0.28) was
 * already the distance per tick; sneaking and using an item scale it as in vanilla (0.065 and 0.043).
 */
public final class SpeedCheck extends AdvantageCheck {

    /** Air friction: momentum drains at least this much on every tick (in water 0.8, on the ground more). */
    private static final double CARRY_DECAY = 0.91;

    /** 0.12.1: the momentum of the last tick judged by the engine, which drains in the out-of-model ticks. */
    private double carry;

    /** the push of Riptide III (TridentItem), for a window opened by the server's flag alone. */
    private static final double RIPTIDE_PUSH = 3.0;
    /**
     * the most speed a tick of a Riptide spin adds to the speed the tick before kept: the air input with
     * sprint (0.026 x 0.91), a water current (0.014), the input on ice. With Dolphin's Grace the water keeps 0.96 of
     * it, and Depth Strider on the bottom makes the input the speed attribute (LivingEntity.travelInFluid).
     */
    private static final double SPIN_INPUT = 0.05;
    private static final double DOLPHIN_KEEP = 0.96;
    private static final double DOLPHIN_INPUT = 0.2;

    /**
     * the most horizontal speed the Riptide spin of the window can have on this movement (NaN: no window).
     * On the release, the speed before it plus the launch's push; then at most what the tick before kept plus the
     * input: after its launch a spin only loses speed. A tick a cheat speeds up is held to it, and so are the ticks
     * after it, which the exact engine, realigned to the sped-up one, explains.
     */
    private double spinMax = Double.NaN;
    /** the horizontal speed of the movement before. */
    private double lastSpeed;

    public SpeedCheck(PlayerData data) {
        super(data, "Movement", "speed");
    }

    @Override
    protected double maxAdvantage() {
        return setting("maxAdvantage", 0.8); // config.yml
    }

    @Override
    public void onMovement(MovementUpdate update) {
        if (!isEnabled()) {
            return;
        }

        MovementContext context = data.getContext();

        // what the Riptide spin of the window can still have (spinMax), on every movement of the window
        double speed = update.getDeltaXZ();
        double before = lastSpeed;
        lastSpeed = speed;
        if (!data.inRiptideWindow()) {
            spinMax = Double.NaN;
        } else if (data.getExactEngine().releaseMayLaunch() || Double.isNaN(spinMax)) {
            double push = data.getExactEngine().releasePush();
            spinMax = Math.min(speed, before + (push > 0.0 ? push : RIPTIDE_PUSH) + SPIN_INPUT);
        } else {
            spinMax = Math.min(speed, spinMax * (context.dolphinsGrace ? DOLPHIN_KEEP : CARRY_DECAY)
                    + (context.dolphinsGrace ? DOLPHIN_INPUT : SPIN_INPUT));
        }

        // Where the prediction engine can answer, it answers (check
        // "prediction"), with a computed limit instead of a hand-picked one.
        // This check remains only as a safety net on the ticks that the engine
        // declares unpredictable, so the same movement is not
        // accused twice.
        dev.prisma.ac.prediction.Prediction prediction = data.getPrediction();
        if (prediction != null && (prediction.isPredictable() || prediction.isExplainedByExactEngine())) {
            // 0.12.1 (physics phase 2): also the ticks in water, on ladders, on slime... redone by the exact engine
            carry = update.getDeltaXZ();
            idle();
            return;
        }
        carry *= CARRY_DECAY;
        // 0.12.1: ticks of a burst after a network silence, in water (or on ladders, cobwebs...) according to the
        // map taken during the silence. The main thread has not seen them yet: this check's data too (ice,
        // water, sprint) are from before the silence, and the ice under sprint jumps disappears.
        if (prediction != null && dev.prisma.ac.prediction.PredictionEngine.isStale(prediction.getReason())) {
            idle();
            return;
        }

        // Situations where the horizontal speed is not governed by
        // walking: here the check has nothing to say.
        //
        // recentlyPushed covers pushes WITHOUT damage (jump pad, /launch, wind
        // burst): they arrive as ENTITY_VELOCITY and do not go through
        // EntityDamageEvent, so recentlyDamaged did not see them. They were a
        // guaranteed false positive on every server with launch pads.
        if (data.inRiptideWindow() && data.riptideLaunchConfirmed()) {
            // the speed of a Riptide launch or spin is momentum the player keeps after it (the spin ends
            // at full speed): it drains after the window as the momentum of a judged tick. Only from a launch the
            // server ran too (its flag seen): a release window it never confirmed gives none. Never from a tick the
            // exact engine judged off; a tick it redid within 1e-3, or did not judge (the swim's start or end, the
            // spin with riptidephysics off), gives what the spin can still have (spinMax)
            if (!data.exactJudgedOff()) {
                carry = spinMax;
            }
        }
        if (data.canFlyLegitimately() || data.isGliding() || data.isInVehicle()
                || data.inRiptideWindow() || data.recentlyTeleported() || data.recentlyDamaged()
                || data.recentlyPushed()
                || context.inWeb || context.inBubbleColumn) {
            idle();
            return;
        }

        double max = context.sprinting ? setting("sprintSpeed", 0.28) : setting("walkSpeed", 0.22);

        if (context.sneaking) {
            max *= 0.3;
        }
        if (context.usingItem) {
            max *= 0.2;
        }
        if (context.speedAmplifier > 0) {
            max *= 1.0 + 0.2 * context.speedAmplifier;
        }
        if (context.slownessAmplifier > 0) {
            max *= Math.max(0.0, 1.0 - 0.15 * context.slownessAmplifier);
        }
        if (context.inWater) {
            // WARNING, this is where the worst false positive of the check was: the
            // old maximum was 0.13, but vanilla sprint-swimming at the surface
            // reaches ~0.28 blocks/tick and with Dolphin's Grace almost 0.5.
            // Every honest swimmer was flagged. These maximums are
            // deliberately wide: this check is the safety net on the
            // ticks that the engine declares out of model, not the main
            // detector, and a tight safety net catches only honest players.
            max = context.sprinting
                    ? setting("swimSprintSpeed", 0.36)
                    : setting("waterSpeed", 0.16);
            max *= 1.0 + 0.35 * context.depthStrider;
            if (context.dolphinsGrace) {
                max *= setting("dolphinMultiplier", 1.8);
            }
        }
        if (context.onIce) {
            max *= setting("iceMultiplier", 1.1); // config.yml (2.5 let any Speed pass on ice)
        }
        if (!update.isOnGround()) {
            // Jump momentum is worth more than ground speed.
            max *= setting("airMultiplier", 1.35);
        }

        // the momentum the player had when the engine stopped judging (plus 0.03 of push)
        if (carry + 0.03 > max) {
            max = carry + 0.03;
        }
        feedAdvantage(update.getDeltaXZ() - max,
                "v=" + MathUtil.round(update.getDeltaXZ(), 3) + " max=" + MathUtil.round(max, 3));
    }
}
