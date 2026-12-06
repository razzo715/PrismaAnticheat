package dev.prisma.ac.prediction;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;

/**
 * The prediction engine, v4.
 *
 * <h3>The philosophy: an upper bound anchored to reality</h3>
 * The engine does not try to guess the exact movement (that would need the
 * entire collision world, as in Grim). It computes the MAXIMUM movement that
 * physics allows in this tick, and every tick it restarts from the player's
 * REAL position. A model error does not accumulate, and since only the
 * excess is summed, when in doubt the engine widens.
 *
 * <h3>What changed in v4 (the fly and simulation false positives)</h3>
 * <ol>
 *   <li><b>Network jitter accused players who were falling.</b> The ticks
 *       "covered" by a packet were estimated from the server clock: two
 *       packets arriving back to back followed by a 100 ms pause became
 *       "2 ticks", and the rise limit was computed as the SUM of two gravity
 *       ticks. When falling, the sum of two negative numbers is more negative
 *       than one alone: the limit became TIGHTER and a player falling
 *       normally "rose" 0.6 blocks beyond physics. Now (a) on 1.21.2+
 *       clients ticks are counted with the tick-end packets, exactly, and
 *       (b) the limit is the MAXIMUM over 1..N ticks, never a blind sum: an
 *       extra tick can only widen.</li>
 *   <li><b>Bunny hopping flagged on the third jump.</b> Ground that was
 *       declared but not yet seen by the main thread had 2 ticks of trust,
 *       recharged only by a support seen AT THE SAME instant as the packet.
 *       When jumping continuously the main thread always arrives later, so
 *       the trust never recharged: from the third jump on the engine denied
 *       the jump and accused 0.5 blocks of flight. Now the trust also
 *       recharges when the main thread confirms the support AFTERWARDS
 *       (after-the-fact corroboration).</li>
 *   <li><b>Steps and inherited velocity.</b> In a step tick the movement
 *       (up to 0.6) is not the velocity: vanilla zeroes the vertical.
 *       Previously the engine restarted from that 0.6 as if it were velocity
 *       and granted a whole extra jump on the next tick. Now the base of the
 *       next tick never inherits more than the physical candidate.</li>
 *   <li><b>Bumping the head on the ceiling.</b> If the rise is cut off by a
 *       block, vanilla zeroes the velocity and on the next tick the player
 *       drops 0.0784 "out of nowhere". Previously the ceiling had to be seen
 *       by the main thread; now physics is enough: a rising tick that got
 *       cut off authorizes a fall from rest on the next tick.</li>
 *   <li><b>Real attributes.</b> Speed, sneaking, jump, gravity and step
 *       height come from the server's ATTRIBUTES (potions, items, plugins,
 *       datapacks), held for one ping when they decrease. Jump Boost and
 *       Slow Falling no longer switch the engine off: they are modeled.</li>
 *   <li><b>Min/max friction and collisions.</b> Friction is read where the
 *       client reads it (half a block below the feet, on every supporting
 *       block: a carpet on ice is ice). After a wall the client zeroes the
 *       velocity on that axis: that is now a candidate.</li>
 * </ol>
 *
 * <h3>The vertical: candidates, not a single number</h3>
 * (Grim's design, rewritten.) Gravity, jump, server pushes, step:
 * the movement is clean if it stays below the most generous admissible one.
 */
public final class PredictionEngine {

    /** Forward bonus of the sprint jump. */
    private static final double SPRINT_JUMP_BOOST = 0.2;
    /** Horizontal air decay. */
    private static final double AIR_DECAY = 0.91;
    /** Vertical tolerance per tick: float rounding and network noise. */
    private static final double VERTICAL_TOLERANCE = 0.01;
    /** Below this threshold the client zeroes the velocity component. */
    private static final double VELOCITY_ZEROING = 0.003;
    /** Ticks of trust given to a declared and not (yet) corroborated ground. */
    private static final int CLAIM_GRACE_TICKS = 2;
    /** Entry ticks: at login the engine state does not exist yet. */
    private static final int WARMUP_TICKS = 5;
    /** Maximum push from a touching entity per tick (0.05 per axis). */
    private static final double ENTITY_PUSH = 0.0708;
    /** How long a seen ceiling stays valid (ms). */
    private static final long CEILING_MEMORY_MS = 300L;
    /** Exit from a special WORLD state (water, ladder, cobweb...). */
    private static final long WORLD_WINDOW = 150L;
    /** 0.12.1 (26.2+): after a bounce the stronger rise stays out of the old engine's model a little longer. */
    private static final long BOUNCE_WINDOW_262 = 400L;
    /** 0.12.1 (26.2): after leaving a geyser's column the launch still carries the player up for a while. */
    private static final long GEYSER_WINDOW = 1500L;
    private static final long PISTON_WINDOW = 1000L;
    private static final long ENTITY_SUPPORT_WINDOW = 500L;
    /** Ladder climbing speed: 0.2 then gravity -> 0.1176/tick. */
    private static final double CLIMB_SPEED = (0.2 - 0.08) * 0.98;
    /**
     * 0.12.1: from the third movement judged without a world sample in between, we are inside a burst
     * (after a network silence): the world is read from the map taken during the silence.
     */
    private static final int STALE_MOVES = 3;
    /** Ticks out of model after the last one that touched a special block in the burst (exiting water). */
    private static final int STALE_SPECIAL_HOLD = 3;
    /** Start of the reason for out-of-model burst ticks (the speed check reads it too, see SpeedCheck). */
    public static final String STALE_PREFIX = "raffica";
    /** The same start when the plugin speaks English. */
    public static final String STALE_PREFIX_EN = "burst";
    /** 0.12.1: beyond this the main thread sampler is stalled: it is the SERVER lagging, not the client. */
    private static final long SERVER_STALL_MS = 150L;

    // ----- horizontal state -----
    private double lastDeltaX;
    private double lastDeltaZ;
    private double lastDecayMin = AIR_DECAY;
    private double lastDecayMax = AIR_DECAY;
    private boolean lastCollided;

    // ----- vertical state -----
    /** Vertical velocity AFTER the collisions of the previous tick. */
    private double velocityY;
    private boolean verticalCutLast;
    private int pendingClaimTicks;
    private long pendingClaimSince;

    // ----- previous tick state -----
    private boolean groundAtStart;
    /** v9.3: consecutive ticks on the ground before this one (for the jump reset). */
    private int groundRunTicks;
    private double frictionMinAtStart = 0.6;
    private double frictionMaxAtStart = 0.6;
    private float prevInputForward;
    private float prevInputSideways;
    private boolean prevSneakBoth;
    private double lastJumpPower = 0.42;
    private long jumpPowerChangedAt;

    // ----- airborne phase -----
    private boolean airborne;
    private boolean airJumped;
    private boolean airTainted;
    private int airTicks;
    private double airStartY;
    private double airMaxRise;
    private double airApex;
    private double airDistance;
    private double airExcess;
    private double lastGroundY = Double.NaN;

    // ----- lifecycle -----
    /** 0.12.1: ticks still out of model after a special block seen inside a burst. */
    private int staleSpecialTicks;
    private int warmup = WARMUP_TICKS;
    /** v9.4: number of the last movement that ended on the ground. */
    private long lastGroundMove = -1L;
    private int graceTicks;
    /** on a "tridente" tick, the reason the checks after it would have given (null = none). */
    private String afterTridentReason;

    /**
     * on a tick this engine skips as "tridente", the reason the next checks in its list would give
     * (vehicle, elytra, flight, teleport, push, burst, levitation), or null. Only meaningful right after
     * {@link #run} returned that reason.
     */
    public String getAfterTridentReason() {
        return afterTridentReason;
    }

    public Prediction run(PlayerData data, MovementUpdate update) {
        MovementContext c = data.getContext();
        long now = Clock.millis();
        boolean txWorking = data.getTransactions().isWorking();
        boolean groundNow = data.isGroundTrusted();
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        int ticks = Math.max(1, Math.min(3, update.getTicks()));

        String reason = unpredictableReason(data, c, txWorking, hold, update);
        if (warmup > 0) {
            warmup--;
            reason = reason != null ? reason : dev.prisma.ac.gui.Lang.t("ingresso", "join");
        }
        boolean predictable = reason == null && graceTicks == 0;
        if (reason != null) {
            graceTicks = 1;
        } else if (graceTicks > 0) {
            graceTicks--;
            reason = dev.prisma.ac.gui.Lang.t("riallineamento", "realignment");
        }

        List<PendingVelocity> pushes = data.getPendingVelocities().active();
        List<PendingVelocity> loosePushes = data.getPendingVelocities().recent();
        boolean pushed = !loosePushes.isEmpty();

        // ---------- KEY STATE ----------
        boolean sprintFlag = c.sprinting || c.packetSprinting;
        float inF = c.inputForward;
        float inS = c.inputSideways;
        boolean sprintPossible = sprintFlag
                && (!c.inputKnown || inF > 0f || prevInputForward > 0f);
        boolean sneakBoth = c.sneaking && c.packetSneaking;
        boolean sneakReduce = sneakBoth && prevSneakBoth;

        // ---------- VERTICAL: the ground ----------
        boolean claimed = update.isOnGround();
        if (groundNow) {
            pendingClaimTicks = 0;
        } else if (pendingClaimTicks > 0 && c.lastSupportedAt >= pendingClaimSince) {
            // After-the-fact corroboration: after the declaration the main
            // thread really did see a support. This was the missing piece that
            // made consecutive jumps flag.
            pendingClaimTicks = 0;
        }
        boolean groundVertical;
        if (groundNow) {
            groundVertical = true;
        } else if (claimed) {
            if (pendingClaimTicks == 0) {
                pendingClaimSince = now;
            }
            // A declaration consumes trust only if the main thread has
            // already had a chance to verify it (and did not confirm it). After
            // a network stall, 5-6 "on ground" ticks arrive all at once,
            // before any sample: previously, from the third one on, the player
            // appeared suspended and the next jump flagged.
            boolean verifiable = c.sampledAt > pendingClaimSince;
            if (!verifiable || pendingClaimTicks < CLAIM_GRACE_TICKS) {
                groundVertical = true;
                pendingClaimTicks++;
            } else {
                groundVertical = false;
            }
        } else {
            groundVertical = false;
        }

        double deltaY = update.getDeltaY();
        double gravityUp = gravityForRise(c, hold);
        double gravityDown = Math.max(0.0, c.attributesKnown ? c.attrGravityMax : 0.08);
        double jumpPower = jumpPower(c);
        if (Math.abs(jumpPower - lastJumpPower) > 1.0e-6) {
            lastJumpPower = jumpPower;
            jumpPowerChangedAt = now;
        }
        double stepHeight = c.attributesKnown ? Math.max(0.6, c.attrStep) : 0.6;
        boolean ceilingRecent = now - c.ceilingAt < CEILING_MEMORY_MS;

        // Candidates for the velocity the client moves with in THIS tick.
        double gravityFirst = decay(velocityY, gravityUp);
        double maxFirst = gravityFirst;
        double maxUp = prefixMax(gravityFirst, gravityUp, ticks);
        double expectedY = gravityFirst;
        if (groundAtStart) {
            maxFirst = Math.max(maxFirst, jumpPower);
            maxUp = Math.max(maxUp, prefixMax(jumpPower, gravityUp, ticks));
            expectedY = jumpPower;
        }
        double gravityFirstDown = decay(velocityY, gravityDown);
        double minFirst = gravityFirstDown;
        if (verticalCutLast) {
            minFirst = Math.min(minFirst, decay(0.0, gravityDown));
        }
        // v9.4: the minimum vertical velocity WITHOUT pushes (for explosions).
        final double minFirstNoPush = minFirst;
        for (PendingVelocity p : loosePushes) {
            double startUp = p.kind == PendingVelocity.Kind.SET ? p.y : gravityFirst + p.y;
            double startDown = p.kind == PendingVelocity.Kind.SET ? p.y : gravityFirstDown + p.y;
            maxFirst = Math.max(maxFirst, startUp);
            maxUp = Math.max(maxUp, prefixMax(startUp, gravityUp, ticks));
            minFirst = Math.min(minFirst, startDown);
        }
        if (groundVertical || groundAtStart) {
            maxUp = Math.max(maxUp, stepHeight);
        }
        if (groundVertical) {
            expectedY = 0.0;
        }
        double verticalOffset = deltaY - (maxUp + VERTICAL_TOLERANCE * ticks);

        // Low jump (lowhop): the takeoff tick rises LESS than the impulse.
        boolean jumpTick = groundAtStart && !groundVertical && deltaY > 0.0;
        double jumpDeficit = 0.0;
        if (jumpTick && ticks == 1 && !pushed && !ceilingRecent
                && now - jumpPowerChangedAt > hold + 500L) {
            jumpDeficit = jumpPower - deltaY - 0.005;
        }
        boolean lowJump = jumpDeficit > 0.0;

        // Falling faster than gravity (also on landing: it is the
        // "reverse step"). A collision can only SLOW the fall.
        double minDown = prefixMin(minFirst, gravityDown, ticks);
        if (ceilingRecent) {
            minDown = Math.min(minDown, prefixMin(decay(0.0, gravityDown), gravityDown, ticks));
        }
        double downwardOffset = minDown - deltaY - VERTICAL_TOLERANCE * ticks;

        // ---------- HORIZONTAL: the magnitude ----------
        double speedBase = speedBase(c);
        double sneakFactor = c.attributesKnown ? c.attrSneak : Math.min(1.0, 0.3 + 0.15 * c.swiftSneak);
        // 0.12.1: diagonally (or with unknown keys) shift and items slow down less; an item slows down as much as
        // its use_effects says (the weaker slowdown of the two hands)
        boolean diagonal = !c.inputKnown || (c.inputForward != 0f && c.inputSideways != 0f);
        double itemFactor = c.usingItem ? maxUseSpeed(c) : 1.0;
        double accelItem = MovementPredictor.accelerationFromAttribute(groundAtStart, frictionMinAtStart,
                speedBase, sprintPossible, sneakReduce, sneakFactor, itemFactor, diagonal);
        // For everything except noslow the in-use item reduction is ignored:
        // the state arrives late, and the noslow check takes care of that.
        double accelFree = MovementPredictor.accelerationFromAttribute(groundAtStart, frictionMinAtStart,
                speedBase, sprintPossible, sneakReduce, sneakFactor, 1.0, diagonal);

        double startDecay = groundAtStart ? frictionMaxAtStart * 0.91 : AIR_DECAY;
        double endDecay = groundNow ? c.frictionMax * 0.91 : AIR_DECAY;
        double decayMax = Math.max(startDecay, endDecay);
        double decayMin = Math.min(groundAtStart ? frictionMinAtStart * 0.91 : AIR_DECAY,
                groundNow ? c.frictionMin * 0.91 : AIR_DECAY);

        double momentum = Math.hypot(lastDeltaX, lastDeltaZ) * lastDecayMax;
        for (PendingVelocity p : pushes) {
            double h = p.horizontal();
            momentum = p.kind == PendingVelocity.Kind.SET
                    ? Math.max(momentum, h) : Math.max(momentum, momentum + h);
        }
        double pushSlack = ENTITY_PUSH * Math.min(4, c.nearbyPushers);
        boolean boostPossible = groundAtStart && deltaY > 0.0 && sprintPossible && !lowJump;

        double allowedFree = allowedMagnitude(momentum, accelFree, decayMax, ticks, boostPossible, pushSlack);
        double allowedItem = allowedMagnitude(momentum, accelItem, decayMax, ticks, boostPossible, pushSlack);
        double magnitudeOffset = update.getDeltaXZ() - allowedFree;

        // ---------- HORIZONTAL: the direction ----------
        double directional = Double.NEGATIVE_INFINITY;
        boolean collisionPossible = lastCollided || MovementContext.recent(c.lastWallAt, WORLD_WINDOW);
        if (ticks == 1) {
            directional = directionalOffset(update.getDeltaX(), update.getDeltaZ(),
                    c, pushes, accelFree, boostPossible, pushSlack, inF, inS, collisionPossible);
        }
        double horizontalOffset = Math.max(magnitudeOffset, directional);

        // ---------- KNOCKBACK, FOR THE VELOCITY CHECK ----------
        // v9.3: a sprint hit on a player multiplies the velocity
        // by 0.6 before the movement (vanilla): how many times at most.
        int slowCount = data.getAttackSlowCount();
        double slowFactor = Math.pow(0.6, Math.min(4, slowCount));
        gradePushes(data, update, c, pushes, predictable && ticks == 1,
                accelFree, boostPossible, pushSlack, inF, inS, ceilingRecent,
                jumpPower, slowFactor, groundRunTicks, minFirstNoPush, collisionPossible);

        // ---------- LADDER: maximum climb ----------
        double climbMaxUp = Double.NaN;
        if (c.onClimbable || MovementContext.recent(c.lastClimbableAt, WORLD_WINDOW)) {
            climbMaxUp = Math.max(CLIMB_SPEED, Math.max(gravityFirst, groundAtStart ? jumpPower : 0.0));
            for (PendingVelocity p : loosePushes) {
                climbMaxUp = Math.max(climbMaxUp, p.kind == PendingVelocity.Kind.SET ? p.y : gravityFirst + p.y);
            }
            if (groundVertical || groundAtStart) {
                climbMaxUp = Math.max(climbMaxUp, stepHeight);
            }
        }

        // ---------- AIRBORNE PHASE (high jump, long jump) ----------
        Prediction prediction = new Prediction(predictable, reason,
                allowedFree, update.getDeltaXZ(),
                expectedY, verticalOffset,
                horizontalOffset, downwardOffset, jumpDeficit);
        prediction.withDetail(magnitudeOffset, directional, allowedItem, jumpTick, groundAtStart,
                groundVertical, pushed, ticks, jumpPower, stepHeight, maxUp);
        prediction.withClimb(climbMaxUp);
        // ---------- v9.3: braking after knockback, keepsprint ----------
        if (predictable && ticks == 1 && warmup == 0) {
            judgeBrake(prediction, update, c, pushes, loosePushes, accelFree, pushSlack,
                    inF, inS, slowFactor, collisionPossible);
            if (data.isAttackSlowCertain() && pushes.isEmpty() && !collisionPossible) {
                double slowed = Math.hypot(lastDeltaX, lastDeltaZ) * lastDecayMax * 0.6;
                double allowedSlow = allowedMagnitude(slowed, accelFree, decayMax, 1, boostPossible, pushSlack);
                prediction.withKeepSprint(update.getDeltaXZ() - allowedSlow - 0.003, allowedSlow);
            }
        }
        trackAir(prediction, update, groundVertical, jumpTick, predictable, pushed, ticks,
                jumpPower, gravityUp, horizontalOffset);

        // ---------- ANCHORING TO REALITY ----------
        lastDeltaX = update.getDeltaX();
        lastDeltaZ = update.getDeltaZ();
        lastDecayMin = decayMin;
        lastDecayMax = decayMax;
        lastCollided = update.isHorizontalCollision();

        if (groundVertical) {
            velocityY = 0.0;
            verticalCutLast = false;
        } else if (predictable && deltaY > maxFirst + VERTICAL_TOLERANCE) {
            // Step (or excess): the velocity does NOT inherit the extra part.
            // Only in ticks the engine can judge: out of model (water,
            // elytra, teleport, entry) the candidates do not apply and the
            // real velocity is the measured one. Cutting it there made the
            // first "normal" tick start from a wrong velocity.
            velocityY = maxFirst;
            verticalCutLast = false;
        } else {
            velocityY = deltaY;
            // Rise cut off by something above the head: the client zeroes the
            // velocity and on the next tick it can fall from rest.
            verticalCutLast = deltaY >= -1.0e-9 && maxFirst > 0.0 && deltaY < maxFirst - 1.0e-3;
        }

        groundAtStart = groundVertical;
        groundRunTicks = groundVertical ? Math.min(1000, groundRunTicks + ticks) : 0;
        if (groundVertical) {
            lastGroundMove = data.getMoveIndex();
        }
        frictionMinAtStart = c.frictionMin;
        frictionMaxAtStart = c.frictionMax;
        prevInputForward = inF;
        prevInputSideways = inS;
        prevSneakBoth = sneakBoth;
        return prediction;
    }

    // =====================================================================
    //  airborne phase
    // =====================================================================

    private void trackAir(Prediction prediction, MovementUpdate update, boolean groundEnd, boolean jumpTick,
                          boolean predictable, boolean pushed, int ticks, double jumpPower,
                          double gravity, double horizontalOffset) {
        if (!groundEnd) {
            if (!airborne) {
                airborne = true;
                airJumped = jumpTick;
                airTainted = false;
                airTicks = 0;
                airStartY = Double.isNaN(lastGroundY) ? update.getY() - update.getDeltaY() : lastGroundY;
                airMaxRise = 0.0;
                airDistance = 0.0;
                airExcess = 0.0;
                airApex = apex(jumpPower, gravity);
            }
            airTicks++;
            airDistance += update.getDeltaXZ();
            airExcess += Math.max(0.0, horizontalOffset);
            airMaxRise = Math.max(airMaxRise, update.getY() - airStartY);
            // A jump boosted mid-phase (effect arrived) raises the ceiling.
            airApex = Math.max(airApex, apex(jumpPower, gravity));
            airTainted |= !predictable || pushed || ticks > 1;
            prediction.withAir(true, airJumped, airTainted, airTicks, airMaxRise, airApex,
                    airDistance, airExcess);
            return;
        }
        if (airborne) {
            prediction.withLanding(airJumped, airTainted || !predictable || pushed, airTicks,
                    airDistance, airExcess);
        }
        airborne = false;
        lastGroundY = update.getY();
        prediction.withAir(false, false, false, 0, 0.0, 0.0, 0.0, 0.0);
    }

    /** Maximum height of a jump with this impulse and this gravity. */
    static double apex(double impulse, double gravity) {
        double v = impulse;
        double sum = 0.0;
        for (int i = 0; i < 60 && v > 0.0; i++) {
            sum += v;
            v = decay(v, gravity);
        }
        return sum;
    }

    // =====================================================================
    //  physics building blocks
    // =====================================================================

    /** One vanilla gravity tick, with the zeroing below 0.003. */
    static double decay(double v, double gravity) {
        double next = (v - gravity) * 0.98;
        return Math.abs(next) < VELOCITY_ZEROING ? 0.0 : next;
    }

    /**
     * The maximum among "1 tick", "2 ticks"... "n ticks" starting from {@code first}
     * as the movement of the first tick. With more ticks covered the limit can
     * only widen: if the packet covered a single tick, the first one applies.
     */
    static double prefixMax(double first, double gravity, int ticks) {
        double sum = first;
        double best = first;
        double v = first;
        for (int i = 1; i < ticks; i++) {
            v = decay(v, gravity);
            sum += v;
            best = Math.max(best, sum);
        }
        return best;
    }

    /** Like {@link #prefixMax}, but the minimum (the fastest possible fall). */
    static double prefixMin(double first, double gravity, int ticks) {
        double sum = first;
        double best = first;
        double v = first;
        for (int i = 1; i < ticks; i++) {
            v = decay(v, gravity);
            sum += v;
            best = Math.min(best, sum);
        }
        return best;
    }

    private static double allowedMagnitude(double momentum, double accel, double decay, int ticks,
                                           boolean boost, double pushSlack) {
        double allowed = 0.0;
        double carried = momentum;
        for (int i = 0; i < ticks; i++) {
            carried += accel;
            allowed += carried;
            carried *= decay;
        }
        if (boost) {
            allowed += SPRINT_JUMP_BOOST * ticks;
        }
        return allowed + pushSlack;
    }

    /** Gravity most favorable to RISING: the recent minimum, and 0.01 with Slow Falling. */
    private static double gravityForRise(MovementContext c, long hold) {
        double g = c.attributesKnown ? c.attrGravityMin : 0.08;
        if (MovementContext.recent(c.lastSlowFallingAt, hold)) {
            g = Math.min(g, 0.01);
        }
        return Math.max(0.0, g);
    }

    /** Jump impulse: JUMP_STRENGTH attribute + 0.1 per Jump Boost level. */
    private static double jumpPower(MovementContext c) {
        double base = c.attributesKnown ? c.attrJump : 0.42;
        return base + 0.1 * Math.max(0, c.jumpBoostAmplifier);
    }

    /** 0.12.1: the weakest slowdown among the items in the two hands (use_effects; 0.2 by default). */
    public static double maxUseSpeed(MovementContext c) {
        float[] speeds = c.useSpeeds;
        double max = 0.2;
        if (speeds != null) {
            for (float s : speeds) {
                max = Math.max(max, s);
            }
        }
        return max;
    }

    private static double speedBase(MovementContext c) {
        if (c.attributesKnown) {
            return Math.max(0.0, c.attrSpeed);
        }
        double base = MovementPredictor.BASE_SPEED;
        if (c.speedAmplifier > 0) {
            base *= 1.0 + 0.2 * c.speedAmplifier;
        }
        if (c.slownessAmplifier > 0) {
            base *= Math.max(0.0, 1.0 - 0.15 * c.slownessAmplifier);
        }
        return base;
    }

    // =====================================================================
    //  direction
    // =====================================================================

    /**
     * How much of the horizontal movement lies outside the set of reachable
     * points. Negative = inside.
     */
    private double directionalOffset(double dx, double dz, MovementContext context,
                                     List<PendingVelocity> pushes, double accel,
                                     boolean boostPossible, double pushSlack,
                                     float inF, float inS, boolean collisionPossible) {
        boolean inputsKnown = context.inputKnown && context.yawKnown;
        double[][] dirs = inputsKnown ? inputDirections(context.yaw, inF, inS) : null;

        double[] boost = null;
        double extraRadius = 0.0;
        if (boostPossible) {
            if (context.yawKnown) {
                double rad = Math.toRadians(context.yaw);
                boost = new double[]{-Math.sin(rad) * SPRINT_JUMP_BOOST, Math.cos(rad) * SPRINT_JUMP_BOOST};
            } else {
                extraRadius += SPRINT_JUMP_BOOST;
            }
        }

        // Candidate momentum segments: [start, end].
        List<double[]> segments = new ArrayList<>(6);
        double sx = lastDeltaX;
        double sz = lastDeltaZ;
        segments.add(new double[]{sx * lastDecayMin, sz * lastDecayMin, sx * lastDecayMax, sz * lastDecayMax});
        if (collisionPossible) {
            // After a wall the client zeroes the velocity on the hit axis.
            segments.add(new double[]{0.0, sz * lastDecayMin, 0.0, sz * lastDecayMax});
            segments.add(new double[]{sx * lastDecayMin, 0.0, sx * lastDecayMax, 0.0});
            segments.add(new double[]{0.0, 0.0, 0.0, 0.0});
        }
        for (PendingVelocity p : pushes) {
            if (p.kind == PendingVelocity.Kind.SET) {
                segments.add(new double[]{p.x, p.z, p.x, p.z});
            } else {
                segments.add(new double[]{sx * lastDecayMin + p.x, sz * lastDecayMin + p.z,
                        sx * lastDecayMax + p.x, sz * lastDecayMax + p.z});
            }
        }

        double radius = VELOCITY_ZEROING + 1.0e-4 + pushSlack + extraRadius
                + (inputsKnown ? 0.1 * accel : 0.0);
        double best = Double.MAX_VALUE;
        double maxSegment = 0.0;

        for (double[] seg : segments) {
            maxSegment = Math.max(maxSegment, Math.hypot(seg[2] - seg[0], seg[3] - seg[1]));
            for (int k = 0; k <= 4; k++) {
                double mx = seg[0] + (seg[2] - seg[0]) * k / 4.0;
                double mz = seg[1] + (seg[3] - seg[1]) * k / 4.0;
                for (int b = 0; b < (boost != null ? 2 : 1); b++) {
                    double bx = mx + (b == 1 ? boost[0] : 0.0);
                    double bz = mz + (b == 1 ? boost[1] : 0.0);
                    if (!inputsKnown) {
                        best = Math.min(best, unexplained(dx, dz, bx, bz) - accel);
                        continue;
                    }
                    if (dirs.length == 0) {
                        best = Math.min(best, unexplained(dx, dz, bx, bz));
                        continue;
                    }
                    for (double[] dir : dirs) {
                        for (int t = 0; t <= 10; t++) {
                            double a = accel * t / 10.0;
                            best = Math.min(best, unexplained(dx, dz, bx + dir[0] * a, bz + dir[1] * a));
                        }
                    }
                }
            }
        }
        double slack = maxSegment / 8.0 + (inputsKnown ? accel * 0.05 : 0.0);
        return best - radius - slack;
    }

    /**
     * For the velocity check: how far this tick's movement is
     * from having REALLY taken every active push.
     *
     * v9.4: EXPLOSIONS too (wind charges, crystals, TNT, beds and
     * anchors): Grim's "AntiExplosion". The client ADDS the push to its
     * velocity, so the minimum along the push is the momentum (the one that
     * goes most AGAINST it, among the candidates) plus the push, minus the keys.
     * And for each push the starting state is recorded (position, velocity,
     * ground), which the velocity check's forced push needs.
     */
    private void gradePushes(PlayerData data, MovementUpdate update, MovementContext context,
                             List<PendingVelocity> pushes, boolean judgeable,
                             double accel, boolean boostPossible, double pushSlack,
                             float inF, float inS, boolean ceilingRecent,
                             double jumpPower, double slowFactor, int groundRun,
                             double minFirstY, boolean collisionPossible) {
        if (pushes.isEmpty()) {
            return;
        }
        boolean inputsKnown = context.inputKnown && context.yawKnown;
        double[][] dirs = inputsKnown ? inputDirections(context.yaw, inF, inS) : null;
        boolean wallsFresh = Clock.millis() - context.blockedAt < 250L;
        double startX = update.getX() - update.getDeltaX();
        double startY = update.getY() - update.getDeltaY();
        double startZ = update.getZ() - update.getDeltaZ();
        long move = data.getMoveIndex();
        boolean sprint = context.packetSprinting || context.sprinting;

        for (PendingVelocity p : pushes) {
            if (p.isSuperseded()) {
                continue;
            }
            // Another active push in the same tick, sent AFTER this one:
            // the order in the client can be "this one, then the other", and the
            // movement contains both. For a knockback only a later
            // explosion counts (a later knockback replaces it,
            // and then this one is "superseded"); for an explosion any
            // other push.
            boolean mixedHere = false;
            for (PendingVelocity q : pushes) {
                // Even a "superseded" knockback counts: the client applies it
                // anyway when it receives it (only the check does not judge it).
                if (q == p) {
                    continue;
                }
                if (p.kind == PendingVelocity.Kind.ADD
                        || (q.kind == PendingVelocity.Kind.ADD && q.getBeforeSeq() > p.getBeforeSeq())) {
                    mixedHere = true;
                }
            }
            boolean add = p.kind == PendingVelocity.Kind.ADD;
            if (mixedHere) {
                p.markConcurrent();
            }
            double h = p.horizontal();
            double ux = h >= 0.05 ? p.x / h : 0.0;
            double uz = h >= 0.05 ? p.z / h : 0.0;

            // Starting momentum (explosions only): among the candidates the one
            // that pushes most AGAINST the push. It is needed by the judgment (the
            // minimum) and by the forced push (so as never to push more than the
            // vanilla minimum).
            double momX = 0.0;
            double momZ = 0.0;
            double momAlong = 0.0;
            if (add) {
                double bestAlong = Double.MAX_VALUE;
                double[] decays = {lastDecayMin, lastDecayMax};
                for (double d : decays) {
                    double[][] cands = collisionPossible
                            ? new double[][]{{lastDeltaX * d, lastDeltaZ * d}, {0.0, lastDeltaZ * d},
                                             {lastDeltaX * d, 0.0}, {0.0, 0.0}}
                            : new double[][]{{lastDeltaX * d, lastDeltaZ * d}};
                    for (double[] m : cands) {
                        double along = h >= 0.05 ? m[0] * ux + m[1] * uz : 0.0;
                        if (along < bestAlong) {
                            bestAlong = along;
                            momX = m[0];
                            momZ = m[1];
                        }
                    }
                }
                momAlong = bestAlong;
            }
            double startVy = add ? minFirstY + p.y : p.y;
            if (p.isFirstConfirmedMove()) {
                p.noteStart(startX, startY, startZ,
                        add ? momX + p.x : p.x, startVy, add ? momZ + p.z : p.z,
                        groundAtStart, move);
            }
            p.noteSlow(slowFactor);

            if (!judgeable || mixedHere) {
                if (add && mixedHere) {
                    p.markMixed();
                } else {
                    p.offer(0.0, 1.0);
                }
                continue;
            }
            // v9.3: the sprint-jump bonus is granted only if the jump
            // really happened. In the knockback tick the vertical is
            // max(jump, push): if the jump is higher than the push it
            // SHOWS (0.42 instead of 0.36-0.40); if it is lower (or a ceiling
            // cuts it off) there is no way to know, and it is granted. Previously it was
            // always granted: a 0.2 discount on every hit taken on the ground while facing
            // the opponent, i.e. an invisible 50% antiknockback.
            // Rose MORE than the push: only a jump (or a step) does that.
            // Not compared against exactly 0.42: with Jump Boost arriving or expiring
            // the real impulse may not be what the server believes.
            boolean jumpSeen = groundAtStart && update.getDeltaY() > startVy + 2.0e-3;
            boolean jumpHidden = groundAtStart && (startVy >= jumpPower - 2.0e-3 || ceilingRecent);
            boolean boostHere = boostPossible && (jumpSeen || jumpHidden);
            double deficitH = 0.0;
            double taken = 1.0;
            if (h >= 0.05) {
                double proj = update.getDeltaX() * ux + update.getDeltaZ() * uz;
                taken = (proj - momAlong) / h;
                double against;
                if (!inputsKnown) {
                    against = accel;
                } else {
                    double worst = 0.0;
                    for (double[] dir : dirs) {
                        worst = Math.min(worst, dir[0] * ux + dir[1] * uz);
                    }
                    against = -worst * accel + 0.1 * accel;
                }
                if (boostHere) {
                    if (context.yawKnown) {
                        double rad = Math.toRadians(context.yaw);
                        double along = -Math.sin(rad) * ux + Math.cos(rad) * uz;
                        against += Math.max(0.0, -along) * SPRINT_JUMP_BOOST;
                    } else {
                        against += SPRINT_JUMP_BOOST;
                    }
                }
                // v9.3: the sprint hit in the same tick (x0.6, vanilla),
                // which for an explosion applies to momentum + push together.
                double base = add ? momAlong + h : h;
                if (base > 0.0) {
                    base *= slowFactor;
                }
                double minProj = base - against - pushSlack - VELOCITY_ZEROING;
                boolean nearX = wallsFresh && (p.x > 0 ? context.blockedPosX : context.blockedNegX);
                boolean nearZ = wallsFresh && (p.z > 0 ? context.blockedPosZ : context.blockedNegZ);
                boolean wallX = nearX && Math.abs(ux) > 0.3;
                boolean wallZ = nearZ && Math.abs(uz) > 0.3;
                // a wall on an axis that carries little of the push (a hit almost along the wall)
                // stops only that axis's share of the projection; the push along the wall is still judged.
                if (nearX && base > 0.0) {
                    minProj -= base * ux * ux;
                }
                if (nearZ && base > 0.0) {
                    minProj -= base * uz * uz;
                }
                // Sneaking on the ground, vanilla does not step off the edge: a
                // horizontal push toward the void stops there.
                boolean edgeSneak = add && groundAtStart && (context.sneaking || context.packetSneaking);
                if (!wallX && !wallZ && !edgeSneak) {
                    deficitH = Math.max(0.0, minProj - proj);
                }
            }
            double deficitV = 0.0;
            double minRise = add ? 0.05 : VELOCITY_ZEROING;
            if (startVy > minRise && !ceilingRecent) {
                deficitV = Math.max(0.0, startVy - update.getDeltaY() - VELOCITY_ZEROING);
                if (h < 0.05) {
                    taken = update.getDeltaY() / startVy;
                }
            }
            p.offer(Math.hypot(deficitH, deficitV), taken, groundAtStart, jumpSeen, groundRun, sprint, move);
        }
    }


    /**
     * v9.3 - B of the velocity check: the BRAKING after knockback.
     *
     * In the air the horizontal physics is simple: the velocity at tick start
     * is the previous tick's displacement times 0.91 (times 0.546 if that tick
     * had started on the ground), then the key acceleration is added (0.02, 0.026
     * with sprint) and the player moves. Along the momentum, therefore, the
     * displacement cannot drop below {@code slancio*0.91 - accelerazione}, barring
     * a wall, a server push or the sprint hit (x0.6).
     *
     * "Smart" antiknockbacks take the whole push in the first tick (and
     * pass part A) and remove it afterwards: "reduce" with 3 hits in a row,
     * "Intave" which multiplies by 0.6 on every hit from the 5th tick on, braking
     * in the air. Only the 20 movements after a knockback are examined, in ticks
     * spent airborne from start to end and with no incoming pushes.
     */
    private void judgeBrake(Prediction prediction, MovementUpdate update, MovementContext c,
                            List<PendingVelocity> pushes, List<PendingVelocity> loosePushes,
                            double accel, double pushSlack, float inF, float inS,
                            double slowFactor, boolean collisionPossible) {
        // A wall in THIS tick (declared by the client or just sampled)
        // shortens the movement: it is not braking.
        if (groundAtStart || !pushes.isEmpty() || collisionPossible || update.isHorizontalCollision()
                || MovementContext.recent(c.blockedAt, 250L)
                && (c.blockedPosX || c.blockedNegX || c.blockedPosZ || c.blockedNegZ)) {
            return;
        }
        boolean afterKnockback = false;
        PendingVelocity source = null;
        for (PendingVelocity p : loosePushes) {
            // v9.4: an explosion still to be applied (window open) can
            // arrive in any tick: not judged. One already closed is
            // inside the measured momentum like a knockback, and counts as
            // a momentum source.
            if (p.kind == PendingVelocity.Kind.ADD && !p.isGraded()) {
                return;
            }
            if (p.horizontal() >= 0.1) {
                afterKnockback = true;
                // For the forced push: only if since that push the
                // player has always been airborne (if they landed, the
                // trajectory of that push no longer matters).
                if (!p.isSuperseded() && !p.isConcurrent() && p.getStartMove() > lastGroundMove) {
                    source = p;
                }
            }
        }
        if (!afterKnockback) {
            return;
        }
        // Careful: friction is applied with the START state of the
        // previous tick (LivingEntity.travel reads onGround before moving). The
        // knockback tick taken on the ground ends in the air, but the momentum it
        // leaves is times 0.546, not 0.91: the engine keeps it in
        // lastDecayMin.
        double ex = lastDeltaX * lastDecayMin;
        double ez = lastDeltaZ * lastDecayMin;
        double e = Math.hypot(ex, ez);
        if (e < 0.06) {
            return;
        }
        double ux = ex / e;
        double uz = ez / e;
        double against;
        boolean inputsKnown = c.inputKnown && c.yawKnown;
        if (inputsKnown) {
            double worst = 0.0;
            for (double[] dir : inputDirections(c.yaw, inF, inS)) {
                worst = Math.min(worst, dir[0] * ux + dir[1] * uz);
            }
            against = -worst * accel + 0.1 * accel;
        } else {
            against = accel;
        }
        double proj = update.getDeltaX() * ux + update.getDeltaZ() * uz;
        double minProj = e * slowFactor - against - pushSlack - VELOCITY_ZEROING - 1.0e-3;
        prediction.withBrake(minProj - proj, e);
        prediction.withBrakePush(source);
    }

    private double[][] inputDirections(float yaw, float inF, float inS) {
        double[] now = worldDirection(yaw, inF, inS);
        double[] prev = worldDirection(yaw, prevInputForward, prevInputSideways);
        if (now == null && prev == null) {
            return new double[0][];
        }
        if (now == null) {
            return new double[][]{prev};
        }
        if (prev == null || (Math.abs(now[0] - prev[0]) < 1e-6 && Math.abs(now[1] - prev[1]) < 1e-6)) {
            return new double[][]{now};
        }
        return new double[][]{now, prev};
    }

    private static double[] worldDirection(float yaw, float forward, float sideways) {
        double len = Math.hypot(forward, sideways);
        if (len < 1.0e-6) {
            return null;
        }
        double f = forward / len;
        double s = sideways / len;
        double rad = Math.toRadians(yaw);
        double sin = Math.sin(rad);
        double cos = Math.cos(rad);
        return new double[]{s * cos - f * sin, f * cos + s * sin};
    }

    /**
     * How much of the movement (dx, dz) can NOT be explained starting from the point (px, pz)
     * with collisions alone: a wall shortens an axis toward zero, never
     * lengthens it nor flips its sign.
     */
    static double unexplained(double dx, double dz, double px, double pz) {
        double ex = axisExcess(dx, px);
        double ez = axisExcess(dz, pz);
        return Math.sqrt(ex * ex + ez * ez);
    }

    private static double axisExcess(double d, double p) {
        if (d == 0.0) {
            return 0.0;
        }
        if (p == 0.0 || (d > 0.0) != (p > 0.0)) {
            return Math.abs(d);
        }
        return Math.max(0.0, Math.abs(d) - Math.abs(p));
    }

    // =====================================================================
    //  when to stay silent
    // =====================================================================

    /** The reason this tick is out of the model, or null. */
    private String unpredictableReason(PlayerData data, MovementContext c, boolean txWorking, long hold,
                                       MovementUpdate update) {
        if (c.dead) {
            // also the reason the exact engine skips ("old engine"), so neither judges the dead body
            return dev.prisma.ac.gui.Lang.t("giocatore morto", "dead player");
        }
        if (c.creative) {
            return dev.prisma.ac.gui.Lang.t("creativa", "creative");
        }
        // 0.12.1: before everything else, because with the server stalled, water, ladders and the ground below are
        // also those from before the stall (and speed must know the tick is "non campionato" (not sampled))
        String serverStall = serverStallReason(data, c);
        if (serverStall != null) {
            return serverStall;
        }
        if (data.isInLiquid() || MovementContext.recent(c.lastWaterAt, WORLD_WINDOW)
                || c.inWater) {
            return dev.prisma.ac.gui.Lang.t("acqua", "water");
        }
        if (MovementContext.recent(c.lastLavaAt, WORLD_WINDOW)) {
            return "lava";
        }
        if (c.onClimbable || MovementContext.recent(c.lastClimbableAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("scala", "ladder");
        }
        if (c.inWeb || MovementContext.recent(c.lastWebAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("ragnatela", "cobweb");
        }
        if (c.inPowderSnow || MovementContext.recent(c.lastPowderSnowAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("neve polverosa", "powder snow");
        }
        if (MovementContext.recent(c.lastGeyserAt, GEYSER_WINDOW)) {
            return "geyser"; // 0.12.1 (26.2)
        }
        if (c.inBubbleColumn || MovementContext.recent(c.lastBubbleAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column");
        }
        if (c.inBerryBush || MovementContext.recent(c.lastBerryBushAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("cespuglio", "berry bush");
        }
        if (MovementContext.recent(c.lastHoneyAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("miele", "honey");
        }
        // 0.12.1 (26.2+): the bounce adds d3 x gravity and keeps lifting along a ladder for a few ticks more
        if (MovementContext.recent(c.lastBounceAt,
                data.getPhysicsProtocol() >= PlayerData.PROTOCOL_26_2 ? BOUNCE_WINDOW_262 : WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("rimbalzo", "bounce");
        }
        if (MovementContext.recent(c.lastSoulSandAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("blocco speciale", "special block");
        }
        if (MovementContext.recent(c.lastSoftSupportAt, WORLD_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("impalcatura", "scaffolding");
        }
        if (MovementContext.recent(c.lastPistonAt, PISTON_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("pistone", "piston");
        }
        if (MovementContext.recent(c.lastEntitySupportAt, ENTITY_SUPPORT_WINDOW)) {
            return dev.prisma.ac.gui.Lang.t("sopra un'entita'", "on top of an entity");
        }
        if (data.inRiptideWindow()) {
            // the server's flag or a release that may have launched (RiptideWindow)
            // what the reasons after this one say, for the exact engine when it judges a Riptide launch.
            // Read without touching this engine's state: here the tick stays "tridente" exactly as before.
            // outside the server's flag the burst counter moves on, as it did when these ticks were judged
            afterTridentReason = afterTrident(data, c, txWorking, hold, update, !c.riptiding);
            return dev.prisma.ac.gui.Lang.t("tridente", "trident");
        }
        return afterTrident(data, c, txWorking, hold, update, true);
    }

    /** the reasons that come after "tridente" ({@code commit} false = without moving the stale counter). */
    private String afterTrident(PlayerData data, MovementContext c, boolean txWorking, long hold,
                                MovementUpdate update, boolean commit) {
        if (data.isInVehicle()) {
            return dev.prisma.ac.gui.Lang.t("veicolo", "vehicle");
        }
        if (data.isGliding() || data.isGlidingPacket() || MovementContext.recent(c.lastGlideAt, WORLD_WINDOW)) {
            return "elytra";
        }
        if (data.canFlyLegitimately() || data.couldFlyRecently(hold)) {
            return dev.prisma.ac.gui.Lang.t("volo concesso", "flight allowed");
        }
        if (data.recentlyTeleported()) {
            return dev.prisma.ac.gui.Lang.t("teletrasporto", "teleport");
        }
        if (!txWorking && data.recentlyDamaged()) {
            return dev.prisma.ac.gui.Lang.t("spinta", "push");
        }
        String stale = staleBurstReason(data, c, update, commit);
        if (stale != null) {
            return stale;
        }
        // last, because the exact engine judges Levitation (ExactEngine.HANDLED) and must still see the
        // reasons above
        if (MovementContext.recent(c.lastLevitationAt, hold)) {
            return dev.prisma.ac.gui.Lang.t("levitazione", "levitation");
        }
        return null;
    }

    /**
     * 0.12.1: inside a burst (many movements arriving together after a network silence) the sampler has
     * not yet seen these positions: water, ladders, cobwebs... are read from the map taken during the silence
     * ({@link dev.prisma.ac.data.NearbySpecials}). From the video: a jump from ice into a water hole with 313
     * ping and 850-1000 ms silences, 17 ticks in water judged as free fall (fly and simulation).
     */
    /**
     * 0.12.1: the server's main thread is stalled (someone joins and chunks are loaded, a heavy plugin, the
     * world save): movements arrive and are judged, but nobody looks at the world, and without a client
     * silence there is not even the map. Whoever entered water at that moment appeared to be in free fall.
     * The client cannot stall the server: until the sampler restarts, we stay silent.
     */
    /** Whether the reason is one of a burst tick, in either language. */
    public static boolean isStale(String reason) {
        return reason != null && (reason.startsWith(STALE_PREFIX) || reason.startsWith(STALE_PREFIX_EN));
    }

    private String serverStallReason(PlayerData data, MovementContext c) {
        if (data.getUnsampledMoves() >= STALE_MOVES && c.sampledAt != 0L
                && Clock.millis() - c.sampledAt > SERVER_STALL_MS) {
            staleSpecialTicks = STALE_SPECIAL_HOLD;
            return dev.prisma.ac.gui.Lang.t(STALE_PREFIX + ": server in ritardo, mondo non campionato",
                    STALE_PREFIX_EN + ": server lagging, world not sampled");
        }
        return null;
    }

    private String staleBurstReason(PlayerData data, MovementContext c, MovementUpdate update, boolean commit) {
        if (data.getUnsampledMoves() >= STALE_MOVES) {
            dev.prisma.ac.data.NearbySpecials near = c.nearby;
            double scale = c.attributesKnown ? Math.max(0.0625, c.attrScale) : 1.0;
            if (near != null && near.touches(update.getX(), update.getY(), update.getZ(), 0.3 * scale, 1.8 * scale) == 1) {
                if (commit) {
                    staleSpecialTicks = STALE_SPECIAL_HOLD;
                }
                return dev.prisma.ac.gui.Lang.t(STALE_PREFIX + ": acqua o blocco speciale non ancora campionato",
                        STALE_PREFIX_EN + ": water or special block not sampled yet");
            }
        }
        if (staleSpecialTicks > 0) {
            if (commit) {
                staleSpecialTicks--;
            }
            return dev.prisma.ac.gui.Lang.t(STALE_PREFIX + ": appena fuori da un blocco speciale",
                    STALE_PREFIX_EN + ": just out of a special block");
        }
        return null;
    }
}
