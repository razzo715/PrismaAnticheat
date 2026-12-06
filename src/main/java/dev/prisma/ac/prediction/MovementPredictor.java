package dev.prisma.ac.prediction;

/**
 * Horizontal movement prediction: the client's math replayed
 * on the server side.
 *
 * <h3>What changes compared to a threshold check</h3>
 * A threshold check says "you cannot go faster than 0.28". It is a number
 * picked by hand that only holds in the average case: it changes with the terrain, with
 * potions, with momentum, with the direction you press. Every exception has to be
 * written by hand, and every forgotten exception is a false positive.
 *
 * Here instead we compute how much the player <b>can</b> move in this
 * exact tick, given their conditions. There is no threshold to guess:
 * either the movement can be produced by the physics or it cannot.
 *
 * <h3>Why it can be done today and not before</h3>
 * The missing piece has always been the input: the server did not know which keys
 * you were pressing, and prediction engines had to try every
 * combination and keep the most favourable one. Since Minecraft 1.21.2 the client
 * sends its keys in a dedicated packet. That barrier is gone.
 *
 * <h3>The formulas</h3>
 * They are the client's own, not approximations:
 * <pre>
 *   f          = friction of the block under the feet (0.6 normal, 0.98 ice)
 *   decay      = f * 0.91          on ground,  0.91 in air
 *   ground acceleration = baseSpeed * 0.216 / friction^3
 *   air acceleration    = 0.02   (0.026 while sprinting)
 *   v = (v + input * acceleration) * decay
 * </pre>
 * The base speed starts at 0.1, +30% when sprinting, +20% per level of
 * Speed, -15% per level of Slowness. The input is worth 0.3 when sneaking and
 * 0.2 while using an item.
 *
 * This class deliberately does not touch Bukkit: it is pure math, so it can be
 * verified against the known Minecraft constants without a running server.
 */
public final class MovementPredictor {

    /** Base walking speed of the player attribute. */
    public static final double BASE_SPEED = 0.1;
    /**
     * Client constant linking acceleration and friction: 0.6^3, i.e.
     * the friction of normal ground. On normal ground the acceleration
     * therefore coincides with the base speed of the attribute.
     */
    private static final double ACCEL_CONSTANT = 0.21600002;

    /**
     * Prediction result.
     *
     * It distinguishes two things that are easy to confuse, and confusing them throws everything off
     * by almost a factor of two:
     * <ul>
     *   <li>{@code moveX/moveZ} — the DISPLACEMENT of this tick, i.e. what
     *       ends up in the position packet and is the only thing the
     *       server sees;</li>
     *   <li>{@code nextVelocityX/Z} — the velocity left for the next tick,
     *       i.e. the displacement already multiplied by the friction.</li>
     * </ul>
     * In the client the order is: apply the input, move, then apply the friction.
     * The comparison must be made with the value before friction.
     */
    public static final class Result {
        public final double moveX;
        public final double moveZ;
        public final double nextVelocityX;
        public final double nextVelocityZ;

        Result(double moveX, double moveZ, double nextVelocityX, double nextVelocityZ) {
            this.moveX = moveX;
            this.moveZ = moveZ;
            this.nextVelocityX = nextVelocityX;
            this.nextVelocityZ = nextVelocityZ;
        }

        /** Predicted displacement in this tick, in blocks. */
        public double distance() {
            return Math.sqrt(moveX * moveX + moveZ * moveZ);
        }
    }

    private MovementPredictor() {
    }

    /**
     * @param velocityX  velocity of the previous tick
     * @param velocityZ  velocity of the previous tick
     * @param yaw        where it is looking, in degrees
     * @param forward    +1 forward, -1 backward, 0 still
     * @param sideways   +1 left, -1 right, 0 still
     * @param onGround   really on the ground (verified, not declared)
     * @param friction   friction of the block below: 0.6 normal, 0.98 ice, 0.8 slime
     */
    public static Result predict(double velocityX, double velocityZ, float yaw,
                                 float forward, float sideways,
                                 boolean onGround, double friction,
                                 boolean sprinting, boolean sneaking, boolean usingItem,
                                 int speedAmplifier, int slownessAmplifier) {

        double decay = onGround ? friction * 0.91 : 0.91;

        double baseSpeed = BASE_SPEED;
        if (sprinting) {
            baseSpeed *= 1.3;
        }
        if (speedAmplifier > 0) {
            baseSpeed *= 1.0 + 0.2 * speedAmplifier;
        }
        if (slownessAmplifier > 0) {
            baseSpeed *= Math.max(0.0, 1.0 - 0.15 * slownessAmplifier);
        }

        double acceleration = onGround
                ? baseSpeed * ACCEL_CONSTANT / (friction * friction * friction)
                : (sprinting ? 0.026 : 0.02);

        // The input is reduced before being applied.
        double inputForward = forward;
        double inputSideways = sideways;
        if (sneaking) {
            inputForward *= 0.3;
            inputSideways *= 0.3;
        }
        if (usingItem) {
            inputForward *= 0.2;
            inputSideways *= 0.2;
        }

        // The input vector is normalized if it exceeds 1: pressing forward and
        // sideways together does not go faster than pressing forward alone.
        double magnitude = Math.sqrt(inputForward * inputForward + inputSideways * inputSideways);
        if (magnitude > 1.0) {
            inputForward /= magnitude;
            inputSideways /= magnitude;
        }
        inputForward *= acceleration;
        inputSideways *= acceleration;

        // Rotation into the world frame according to the view direction.
        double radians = Math.toRadians(yaw);
        double sin = Math.sin(radians);
        double cos = Math.cos(radians);

        // 1. apply the input: this is already the velocity at which we move
        double moveX = velocityX + inputSideways * cos - inputForward * sin;
        double moveZ = velocityZ + inputForward * cos + inputSideways * sin;

        // 2. friction is applied AFTER the displacement, and applies to the next tick
        return new Result(moveX, moveZ, moveX * decay, moveZ * decay);
    }

    /**
     * Maximum acceleration the player can add to themselves in one tick.
     *
     * It already includes the input reductions (sneaking, item in use): it is
     * the largest possible push with the keys pressed in the most
     * favourable way. That is what an upper bound needs, because
     * only the excess accumulates.
     */
    public static double maxAcceleration(boolean onGround, double friction,
                                         boolean sprinting, boolean sneaking, boolean usingItem,
                                         int speedAmplifier, int slownessAmplifier) {
        return maxAcceleration(onGround, friction, sprinting, sneaking, usingItem,
                speedAmplifier, slownessAmplifier, 0);
    }

    /**
     * As above, with Swift Sneak: since 1.19 sneaking is no longer
     * always 0.3 but 0.3 + 0.15 per level (max 1). Without this, anyone
     * with enchanted leggings was taken for speed every time they crouch-walked.
     */
    public static double maxAcceleration(boolean onGround, double friction,
                                         boolean sprinting, boolean sneaking, boolean usingItem,
                                         int speedAmplifier, int slownessAmplifier, int swiftSneak) {
        double baseSpeed = BASE_SPEED;
        if (sprinting) {
            baseSpeed *= 1.3;
        }
        if (speedAmplifier > 0) {
            baseSpeed *= 1.0 + 0.2 * speedAmplifier;
        }
        if (slownessAmplifier > 0) {
            baseSpeed *= Math.max(0.0, 1.0 - 0.15 * slownessAmplifier);
        }
        double acceleration = onGround
                ? baseSpeed * ACCEL_CONSTANT / (friction * friction * friction)
                : (sprinting ? 0.026 : 0.02);
        if (sneaking) {
            acceleration *= Math.min(1.0, 0.3 + 0.15 * swiftSneak);
        }
        if (usingItem) {
            acceleration *= 0.2;
        }
        return acceleration;
    }

    /**
     * v4: maximum acceleration starting from the speed ATTRIBUTE read by the
     * server (already including potions, slowness, soul speed,
     * plugin and item modifiers), instead of rebuilding it from the potions.
     * Before, every modifier that was not a vanilla potion (custom
     * boots, datapack attributes, freezing powder snow) was a
     * prediction and simulation false positive.
     *
     * @param speedBase    MOVEMENT_SPEED without the sprint modifier
     * @param sneakFactor  SNEAKING_SPEED (0.3 by default, Swift Sneak raises it)
     */
    public static double accelerationFromAttribute(boolean onGround, double friction, double speedBase,
                                                   boolean sprinting, boolean sneaking, double sneakFactor,
                                                   boolean usingItem) {
        return accelerationFromAttribute(onGround, friction, speedBase, sprinting, sneaking, sneakFactor,
                usingItem ? 0.2 : 1.0, false);
    }

    /**
     * 0.12.1: {@code itemFactor} = slowdown of the item in use (use_effects, 0.2 by default; 1 = no
     * item); {@code diagonal} = the keys can be diagonal. When sneaking or with an item in use, vanilla
     * gives up to sqrt(2) times the straight input diagonally, never more than 1: since 1.21.5 because of the
     * "square" input, before that because the keys were not normalized (0.0916 blocks per tick sneaking, not 0.0648).
     */
    public static double accelerationFromAttribute(boolean onGround, double friction, double speedBase,
                                                   boolean sprinting, boolean sneaking, double sneakFactor,
                                                   double itemFactor, boolean diagonal) {
        double speed = speedBase * (sprinting ? 1.3 : 1.0);
        double acceleration = onGround
                ? speed * ACCEL_CONSTANT / (friction * friction * friction)
                : (sprinting ? 0.025999999 : 0.02);
        double reduce = Math.max(0.0, Math.min(1.0, itemFactor));
        if (sneaking) {
            reduce *= Math.max(0.0, Math.min(1.0, sneakFactor));
        }
        if (diagonal && reduce < 1.0) {
            reduce = Math.min(1.0, reduce * Math.sqrt(2.0));
        }
        return acceleration * reduce;
    }

    /** Block friction, derived from the name to survive version changes. */
    public static double frictionOf(String blockName) {
        if (blockName == null) {
            return 0.6;
        }
        if (blockName.contains("BLUE_ICE")) {
            return 0.989;
        }
        if (blockName.contains("ICE")) {
            return 0.98;
        }
        if (blockName.contains("SLIME")) {
            return 0.8;
        }
        // Everything else, air included, is 0.6 in vanilla.
        return 0.6;
    }
}
