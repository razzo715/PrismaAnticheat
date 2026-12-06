package dev.prisma.ac.prediction;

/**
 * The engine's verdict for one tick. It is computed ONCE, before the
 * checks, and every check reads it instead of redoing the math on its own.
 *
 * Main measures, each read by the check it belongs to:
 * <ul>
 *   <li>{@link #getOffset()} - overall horizontal excess (prediction,
 *       simulation). It is the maximum of {@link #getMagnitudeOffset()} (too
 *       fast) and {@link #getDirectionalOffset()} (impossible direction:
 *       strafe, omni-sprint);</li>
 *   <li>{@link #getVerticalOffset()} - rise excess (fly, step);</li>
 *   <li>{@link #getDownwardOffset()} and {@link #getJumpDeficit()} - vertical
 *       movement BELOW physics (lowhop, reverse step);</li>
 *   <li>the AIRBORNE PHASE ({@link #isAirborne()}, {@link #getAirRise()} ...):
 *       how much it rose and how much it gained horizontally since the last
 *       takeoff, for high jump and long jump.</li>
 * </ul>
 */
public final class Prediction {

    private boolean predictable;
    private String reason;
    private final double allowed;
    private final double actual;
    private final double expectedDeltaY;
    private final double verticalOffset;
    private final double horizontalOffset;
    private final double downwardOffset;
    private final double jumpDeficit;

    // ---- v4 ----
    private double magnitudeOffset;
    private double directionalOffset;
    private double allowedWithItem;
    private boolean jumpTick;
    private boolean groundAtStart;
    private boolean groundAtEnd;
    private boolean pushed;
    private int ticks = 1;
    private double jumpPower = 0.42;
    private double stepHeight = 0.6;
    private double maxUp;
    private boolean inAir;
    private boolean airborne;
    private boolean airJumped;
    private boolean airTainted;
    private int airTicks;
    private double airRise;
    private double airApex;
    private double airDistance;
    private double airExcess;
    private boolean landed;
    private boolean landedJumped;
    private boolean landedTainted;
    private int landedTicks;
    private double landedDistance;
    private double landedExcess;
    private double climbMaxUp = Double.NaN;

    /** Compatibility: used by the tests and by whoever does not measure the direction. */
    public Prediction(boolean predictable, String reason,
                      double allowed, double actual,
                      double expectedDeltaY, double verticalOffset) {
        this(predictable, reason, allowed, actual, expectedDeltaY, verticalOffset,
                actual - allowed, 0.0, 0.0);
    }

    public Prediction(boolean predictable, String reason,
                      double allowed, double actual,
                      double expectedDeltaY, double verticalOffset,
                      double horizontalOffset, double downwardOffset, double jumpDeficit) {
        this.predictable = predictable;
        this.reason = reason;
        this.allowed = allowed;
        this.actual = actual;
        this.expectedDeltaY = expectedDeltaY;
        this.verticalOffset = verticalOffset;
        this.horizontalOffset = horizontalOffset;
        this.downwardOffset = downwardOffset;
        this.jumpDeficit = jumpDeficit;
        this.magnitudeOffset = horizontalOffset;
        this.allowedWithItem = allowed;
    }

    /**
     * 0.12.1 (physics phase 2): the exact engine has redone this tick in water, on the ladder, on slime... and
     * it matches. There the old engine reads the world one tick late (the main thread sampler): on the tick the
     * player enters the ladder or bounces on slime it expected normal physics, and lowhop, fastfall and
     * simulation flagged. The checks that read this verdict do not judge the tick.
     */
    public void explainedByExactEngine(String why) {
        this.predictable = false;
        this.reason = why;
        this.explained = true;
    }

    private boolean explained;

    private boolean confirmed;

    /**
     * the exact engine has redone this tick (not a special one) and it matches vanilla to the thousandth.
     * The old engine's movement checks take it as a clean tick: their approximation does not get the last word
     * over an exact replay (stairs going down: physics 0.0000, simulation and fly flagging). Unlike
     * {@link #explainedByExactEngine}, the tick stays predictable: setbacks, replay and recordings read it as before.
     */
    public void confirmedByExactEngine() {
        this.confirmed = true;
    }

    /** see {@link #confirmedByExactEngine}. */
    public boolean isConfirmedByExactEngine() {
        return confirmed;
    }

    /** 0.12.1 (physics phase 2): see {@link #explainedByExactEngine}; the safety nets (speed, noslow) stay silent. */
    public boolean isExplainedByExactEngine() {
        return explained;
    }

    /** false if the tick is outside the model: water, ladders, vehicles... */
    public boolean isPredictable() {
        return predictable;
    }

    /** Why it is not predictable. Useful in debug to understand why the engine is silent. */
    public String getReason() {
        return reason;
    }

    /** Maximum allowed horizontal movement, WITHOUT the reduction of the item in use. */
    public double getAllowed() {
        return allowed;
    }

    /** Maximum allowed horizontal movement WITH the reduction of the item in use (noslow). */
    public double getAllowedWithItem() {
        return allowedWithItem;
    }

    public double getActual() {
        return actual;
    }

    /**
     * How far the horizontal movement is outside physics, in blocks.
     * Negative = within the limits. Considers magnitude AND direction.
     */
    public double getOffset() {
        return horizontalOffset;
    }

    /** Magnitude only: how much faster than the maximum it went. */
    public double getMagnitudeOffset() {
        return magnitudeOffset;
    }

    /** Direction only: how much of the movement falls outside the reachable set. */
    public double getDirectionalOffset() {
        return directionalOffset;
    }

    /** The deltaY that physics expected for this tick (for debug purposes). */
    public double getExpectedDeltaY() {
        return expectedDeltaY;
    }

    /**
     * How much it ROSE beyond what physics allows, in blocks.
     * Negative or zero = within the limits.
     */
    public double getVerticalOffset() {
        return verticalOffset;
    }

    /** How much faster than gravity it DESCENDED. Positive = impossible. */
    public double getDownwardOffset() {
        return downwardOffset;
    }

    /** On the jump tick: how much is missing from the real impulse. Positive = low jump. */
    public double getJumpDeficit() {
        return jumpDeficit;
    }

    /** Takeoff tick: started from the ground, now airborne and rising. */
    public boolean isJumpTick() {
        return jumpTick;
    }

    public boolean isGroundAtStart() {
        return groundAtStart;
    }

    /** The engine considers the player on the ground at the tick end. */
    public boolean isGroundAtEnd() {
        return groundAtEnd;
    }

    /** A server push could act on this tick (wide window). */
    public boolean isPushed() {
        return pushed;
    }

    public int getTicks() {
        return ticks;
    }

    public double getJumpPower() {
        return jumpPower;
    }

    public double getStepHeight() {
        return stepHeight;
    }

    /** Maximum rise allowed on this tick (all candidates). */
    public double getMaxUp() {
        return maxUp;
    }

    /** In the air both at the start and at the end of the tick. */
    public boolean isInAir() {
        return inAir;
    }

    /** Airborne phase in progress (since the last support). */
    public boolean isAirborne() {
        return airborne;
    }

    /** The airborne phase began with a jump. */
    public boolean isAirJumped() {
        return airJumped;
    }

    /** During the airborne phase there was something outside the model (pushes, water...). */
    public boolean isAirTainted() {
        return airTainted;
    }

    public int getAirTicks() {
        return airTicks;
    }

    /** Maximum height reached above the takeoff point. */
    public double getAirRise() {
        return airRise;
    }

    /** Maximum height physics allows with this phase's jump. */
    public double getAirApex() {
        return airApex;
    }

    public double getAirDistance() {
        return airDistance;
    }

    /** Sum of the horizontal excesses of the airborne phase. */
    public double getAirExcess() {
        return airExcess;
    }

    /** An airborne phase ended on this tick (landing). */
    public boolean hasLanded() {
        return landed;
    }

    public boolean isLandedJumped() {
        return landedJumped;
    }

    public boolean isLandedTainted() {
        return landedTainted;
    }

    public int getLandedTicks() {
        return landedTicks;
    }

    public double getLandedDistance() {
        return landedDistance;
    }

    public double getLandedExcess() {
        return landedExcess;
    }

    /** On ladder/vine: maximum rise allowed. NaN if not climbing. */
    public double getClimbMaxUp() {
        return climbMaxUp;
    }

    // ---------------- writing, from the engine only ----------------

    Prediction withDetail(double magnitude, double directional, double allowedItem,
                          boolean jumpTick, boolean groundAtStart, boolean groundAtEnd,
                          boolean pushed, int ticks, double jumpPower, double stepHeight, double maxUp) {
        this.magnitudeOffset = magnitude;
        this.directionalOffset = directional;
        this.allowedWithItem = allowedItem;
        this.jumpTick = jumpTick;
        this.groundAtStart = groundAtStart;
        this.groundAtEnd = groundAtEnd;
        this.pushed = pushed;
        this.ticks = ticks;
        this.jumpPower = jumpPower;
        this.stepHeight = stepHeight;
        this.maxUp = maxUp;
        this.inAir = !groundAtStart && !groundAtEnd;
        return this;
    }

    Prediction withAir(boolean airborne, boolean jumped, boolean tainted, int ticks,
                       double rise, double apex, double distance, double excess) {
        this.airborne = airborne;
        this.airJumped = jumped;
        this.airTainted = tainted;
        this.airTicks = ticks;
        this.airRise = rise;
        this.airApex = apex;
        this.airDistance = distance;
        this.airExcess = excess;
        return this;
    }

    Prediction withLanding(boolean jumped, boolean tainted, int ticks, double distance, double excess) {
        this.landed = true;
        this.landedJumped = jumped;
        this.landedTainted = tainted;
        this.landedTicks = ticks;
        this.landedDistance = distance;
        this.landedExcess = excess;
        return this;
    }

    Prediction withClimb(double climbMaxUp) {
        this.climbMaxUp = climbMaxUp;
        return this;
    }

    // ---------------- v9.3: velocity B and keepsprint ----------------

    private boolean brakeJudged;
    private double brakeDeficit;
    private double brakeMomentum;
    private boolean keepSprintJudged;
    private double keepSprintExcess;
    private double keepSprintAllowed;

    /** true if this tick (airborne, after a knockback) was judged for braking. */
    public boolean isBrakeJudged() {
        return brakeJudged;
    }

    /** How far the movement stays below the minimum possible along the momentum (positive = impossible braking). */
    public double getBrakeDeficit() {
        return brakeDeficit;
    }

    /** The momentum (velocity at tick start) along which the braking was measured. */
    public double getBrakeMomentum() {
        return brakeMomentum;
    }

    /** true if on this tick a sprinting, charged hit was certain to slow the player down. */
    public boolean isKeepSprintJudged() {
        return keepSprintJudged;
    }

    /** How much the movement exceeds the maximum with the hit's slowdown (positive = slowdown skipped). */
    public double getKeepSprintExcess() {
        return keepSprintExcess;
    }

    public double getKeepSprintAllowed() {
        return keepSprintAllowed;
    }

    /** v9.4: the knockback the braked momentum comes from (for the forced push). */
    private dev.prisma.ac.data.PendingVelocity brakePush;

    public dev.prisma.ac.data.PendingVelocity getBrakePush() {
        return brakePush;
    }

    Prediction withBrakePush(dev.prisma.ac.data.PendingVelocity push) {
        this.brakePush = push;
        return this;
    }

    Prediction withBrake(double deficit, double momentum) {
        this.brakeJudged = true;
        this.brakeDeficit = deficit;
        this.brakeMomentum = momentum;
        return this;
    }

    Prediction withKeepSprint(double excess, double allowed) {
        this.keepSprintJudged = true;
        this.keepSprintExcess = excess;
        this.keepSprintAllowed = allowed;
        return this;
    }
}
