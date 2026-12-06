package sim;

import java.util.List;

/**
 * Bench boat with a rider: the boat tick of the vanilla 1.21.11 client, written again from its
 * behaviour. One {@link #tick} is one client tick; after it the public fields hold what the client sends that
 * tick: the paddles (STEER_BOAT), the keys (PLAYER_INPUT, used by the boat on the next tick) and the boat's
 * position and yaw (VEHICLE_MOVE).
 *
 * <p>the water's currents push the boat at the tick start (the bench's {@link Client} code, normalized as
 * for any entity that is not a player), water covering the boat that is not a source is UNDER_FLOWING_WATER, and the
 * bubble columns push after the move, in the two visits of Entity.applyEffectsFromBlocks ({@link InsideWalk}), from
 * inside only (a column with the air above it moves nothing on the client).
 */
public final class BoatClient {

    /** Half of the boat's width (1.375) and its height. */
    public static final double HALF = 0.6875;
    public static final double HEIGHT = 0.5625;
    private static final float HEIGHT_F = 0.5625F;

    public enum Status { IN_WATER, UNDER_WATER, UNDER_FLOWING_WATER, ON_LAND, IN_AIR }

    public final World world;

    public double x, y, z;
    public double vx, vy, vz;
    /** The boat's yaw: never wrapped, as in the game. */
    public float yaw;
    public float deltaRotation;

    public Status status;
    public Status oldStatus;
    public boolean onGround;
    public boolean horizontalCollision;

    /** STEER_BOAT of this tick. */
    public boolean paddleLeft, paddleRight;
    /** The keys held during this tick (PLAYER_INPUT): the boat uses them on the next tick. */
    public boolean left, right, up, down;

    // ---- bench cheats: off by default ----
    /** Multiplies the paddles' thrust (a boat speed cheat). */
    public double cheatThrust = 1.0;
    /** Replaces the ground friction when greater than 0 (ice speed on plain ground). */
    public float cheatFriction;
    /** Added to the vertical speed every tick (a boat that climbs or glides). */
    public double cheatLift;
    /** multiplies the water current's push (0: no current). */
    public double cheatCurrent = 1.0;
    /** the bubble columns do nothing. */
    public boolean cheatNoBubbles;
    /** multiplies a column's push. */
    public double cheatBubble = 1.0;
    /** a column with the air above it pushes too, as it pushes a player (up to 1.8 up, -0.9 down). */
    public boolean cheatBubbleTop;

    private double waterLevel;
    private float landFriction;
    private double lastYd;
    /** the last move as Entity.move recorded it: where it began, the displacement asked, recorded. */
    private double moveFromX, moveFromY, moveFromZ;
    private double askX, askZ;
    private boolean recorded;

    private static final float[] SIN = new float[65536];

    static {
        for (int i = 0; i < 65536; i++) {
            SIN[i] = (float) Math.sin(i / 10430.378350470453);
        }
    }

    /** The 1.21.11 sine and cosine tables (the argument is a double there). */
    static float sin(double v) {
        return SIN[(int) ((long) (v * 10430.378350470453) & 65535L)];
    }

    static float cos(double v) {
        return SIN[(int) ((long) (v * 10430.378350470453 + 16384.0) & 65535L)];
    }

    public BoatClient(World world, double x, double y, double z, float yaw) {
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
    }

    public double[] box() {
        return new double[]{x - HALF, y, z - HALF, x + HALF, y + HEIGHT, z + HALF};
    }

    /**
     * One client tick. The boat moves with the keys of the previous tick; the keys given here are the ones held
     * now (they are sent now and steer the boat on the next tick).
     */
    public void tick(boolean left, boolean right, boolean up, boolean down) {
        double[] start = {x, y, z};
        oldStatus = status;
        status = computeStatus();
        if (cheatCurrent != 0.0) {
            // Entity.baseTick, after the status: the water's current
            double[] v = Client.mobWaterPush(world, x, y, z, vx, vy, vz, 2.0 * HALF, HEIGHT, 0.014 * cheatCurrent);
            vx = v[0];
            vy = v[1];
            vz = v[2];
        }
        floatBoat();
        controlBoat();
        move(vx, vy, vz);
        if (!cheatNoBubbles) {
            // Entity.applyEffectsFromBlocks twice: the recorded move (or from the tick start), then from the
            // tick start in one go
            double[] end = {x, y, z};
            bubbles(InsideWalk.walk(recorded ? new double[]{moveFromX, moveFromY, moveFromZ} : start, end, recorded,
                    askX, askZ, HALF, HEIGHT));
            bubbles(InsideWalk.walk(start, end, false, 0.0, 0.0, HALF, HEIGHT));
        }
        this.left = left;
        this.right = right;
        this.up = up;
        this.down = down;
    }

    // ---- where the boat is ----

    private Status computeStatus() {
        Status under = underwater();
        if (under != null) {
            waterLevel = y + HEIGHT;
            return under;
        }
        if (checkInWater()) {
            return Status.IN_WATER;
        }
        float friction = groundFriction();
        if (friction > 0.0F) {
            landFriction = friction;
            return Status.ON_LAND;
        }
        return Status.IN_AIR;
    }

    private float fluidHeight(int cx, int cy, int cz) {
        return (float) world.waterHeight(cx, cy, cz);
    }

    private Status underwater() {
        double[] b = box();
        double top = b[4] + 0.001;
        boolean under = false;
        for (int cx = floor(b[0]); cx < ceil(b[3]); cx++) {
            for (int cy = floor(b[4]); cy < ceil(top); cy++) {
                for (int cz = floor(b[2]); cz < ceil(b[5]); cz++) {
                    if (world.isWater(cx, cy, cz) && top < (double) ((float) cy + fluidHeight(cx, cy, cz))) {
                        if (world.fluidLevel(cx, cy, cz) != 0) {
                            return Status.UNDER_FLOWING_WATER;   // not a source
                        }
                        under = true;
                    }
                }
            }
        }
        return under ? Status.UNDER_WATER : null;
    }

    private boolean checkInWater() {
        double[] b = box();
        boolean in = false;
        waterLevel = -Double.MAX_VALUE;
        for (int cx = floor(b[0]); cx < ceil(b[3]); cx++) {
            for (int cy = floor(b[1]); cy < ceil(b[1] + 0.001); cy++) {
                for (int cz = floor(b[2]); cz < ceil(b[5]); cz++) {
                    if (world.isWater(cx, cy, cz)) {
                        float level = (float) cy + fluidHeight(cx, cy, cz);
                        waterLevel = Math.max((double) level, waterLevel);
                        in |= b[1] < (double) level;
                    }
                }
            }
        }
        return in;
    }

    /** The water surface above the boat, between its top now and its top one tick ago. */
    private float waterLevelAbove() {
        double[] b = box();
        int y0 = floor(b[4]);
        int y1 = ceil(b[4] - lastYd);
        layers:
        for (int cy = y0; cy < y1; cy++) {
            float height = 0.0F;
            for (int cx = floor(b[0]); cx < ceil(b[3]); cx++) {
                for (int cz = floor(b[2]); cz < ceil(b[5]); cz++) {
                    if (world.isWater(cx, cy, cz)) {
                        height = Math.max(height, fluidHeight(cx, cy, cz));
                    }
                    if (height >= 1.0F) {
                        continue layers;
                    }
                }
            }
            if (height < 1.0F) {
                return (float) cy + height;
            }
        }
        return (float) (y1 + 1);
    }

    /**
     * The mean friction of the blocks under the hull (a slice 0.001 thick under the box). The game also scans a
     * margin of one cell, but a block never reaches out of its cell sideways, so the margin adds nothing here.
     */
    private float groundFriction() {
        double[] b = box();
        double lowY = b[1] - 0.001;
        float sum = 0.0F;
        int count = 0;
        for (int cx = floor(b[0]); cx < ceil(b[3]); cx++) {
            for (int cz = floor(b[2]); cz < ceil(b[5]); cz++) {
                for (int cy = floor(lowY) - 1; cy < ceil(b[1]) + 1; cy++) {
                    List<World.Box> in = world.inCell(cx, cy, cz);
                    boolean touches = false;
                    for (World.Box box : in) {
                        touches |= box.intersects(b[0], lowY, b[2], b[3], b[1], b[5]);
                    }
                    if (touches) {
                        sum += (float) Client.friction(in.get(0).name);
                        count++;
                    }
                }
            }
        }
        float mean = sum / count;   // nothing under the hull: 0/0, not a number, "in the air"
        return cheatFriction > 0.0F && mean > 0.0F ? cheatFriction : mean;
    }

    // ---- friction, gravity, buoyancy ----

    private void floatBoat() {
        double gravity = -0.04;
        double buoyancy = 0.0;
        float friction = 0.05F;
        if (oldStatus == Status.IN_AIR && status != Status.IN_AIR && status != Status.ON_LAND) {
            // the tick it lands on water: put on the surface, no friction and no gravity
            waterLevel = y + HEIGHT;
            double target = (double) (waterLevelAbove() - HEIGHT_F) + 0.101;
            double[] b = box();
            double dy = target - y;
            if (!world.collides(b[0], b[1] + dy, b[2], b[3], b[4] + dy, b[5])) {
                y = target;
                vy = 0.0;
                lastYd = 0.0;
            }
            status = Status.IN_WATER;
            return;
        }
        if (status == Status.IN_WATER) {
            buoyancy = (waterLevel - y) / (double) HEIGHT_F;
            friction = 0.9F;
        } else if (status == Status.UNDER_FLOWING_WATER) {
            gravity = -7.0E-4;
            friction = 0.9F;
        } else if (status == Status.UNDER_WATER) {
            buoyancy = 0.009999999776482582;
            friction = 0.45F;
        } else if (status == Status.IN_AIR) {
            friction = 0.9F;
        } else if (status == Status.ON_LAND) {
            friction = landFriction;
        }
        vx *= (double) friction;
        vy += gravity + cheatLift;
        vz *= (double) friction;
        deltaRotation *= friction;
        if (buoyancy > 0.0) {
            vy = (vy + buoyancy * (0.04 / 0.65)) * 0.75;
        }
    }

    // ---- the rider's keys ----

    private void controlBoat() {
        float thrust = 0.0F;
        if (left) {
            deltaRotation--;
        }
        if (right) {
            deltaRotation++;
        }
        if (right != left && !up && !down) {
            thrust += 0.005F;
        }
        yaw += deltaRotation;
        if (up) {
            thrust += 0.04F;
        }
        if (down) {
            thrust -= 0.005F;
        }
        vx += (double) (sin((double) (-yaw * 0.017453292F)) * thrust) * cheatThrust;
        vz += (double) (cos((double) (yaw * 0.017453292F)) * thrust) * cheatThrust;
        paddleLeft = right && !left || up;
        paddleRight = left && !right || up;
    }

    // ---- the move: world collisions, no step up ----

    private void move(double mx, double my, double mz) {
        double[] b = box();
        double[] q = Client.grow(b, mx, my, mz);
        List<World.Box> list = world.intersecting(q[0], q[1], q[2], q[3], q[4], q[5]);
        double[] c = mx == 0.0 && my == 0.0 && mz == 0.0 ? new double[]{0.0, 0.0, 0.0} : Client.axes(mx, my, mz, b, list);
        double moved = c[0] * c[0] + c[1] * c[1] + c[2] * c[2];
        double wanted = mx * mx + my * my + mz * mz;
        moveFromX = x;
        moveFromY = y;
        moveFromZ = z;
        askX = mx;
        askZ = mz;
        recorded = moved > 1.0E-7 || wanted - moved < 1.0E-7;
        if (recorded) {
            x += c[0];
            y += c[1];
            z += c[2];
        }
        boolean hitX = !equal(mx, c[0]);
        boolean hitZ = !equal(mz, c[2]);
        horizontalCollision = hitX || hitZ;
        boolean hitY = my != c[1];
        onGround = hitY && my < 0.0;
        lastYd = vy;
        if (horizontalCollision) {
            vx = hitX ? 0.0 : vx;
            vz = hitZ ? 0.0 : vz;
        }
        if (hitY) {
            vy = 0.0;
        }
        double factor = speedFactor();
        vx *= factor;
        vz *= factor;
    }

    /**
     * one Entity.applyEffectsFromBlocks: BubbleColumnBlock.entityInside at each touched first visit.
     * AbstractBoat.onAboveBubbleColumn (the air above the column) changes nothing on the client; from inside,
     * Entity.onInsideBubbleColumn: up to 0.7 up, down to -0.3.
     */
    private void bubbles(List<int[]> visits) {
        for (int[] c : visits) {
            Boolean down = c[3] == 1 ? world.bubbleAt(c[0], c[1], c[2]) : null;
            if (down == null) {
                continue;
            }
            boolean above = world.inCell(c[0], c[1] + 1, c[2]).isEmpty() && !world.isWater(c[0], c[1] + 1, c[2])
                    && !world.isLava(c[0], c[1] + 1, c[2]);
            if (above && !cheatBubbleTop) {
                continue;
            }
            double ny = vy + (down ? -0.03 : above ? 0.1 : 0.06) * cheatBubble;
            vy = down ? Math.max(above ? -0.9 : -0.3, ny) : Math.min(above ? 1.8 : 0.7, ny);
        }
    }

    /** Soul sand and honey slow whatever stands on them (0.4), a boat too. */
    private double speedFactor() {
        String at = world.cellName(floor(x), floor(y), floor(z));
        if (slows(at)) {
            return (double) 0.4F;
        }
        return slows(world.cellName(floor(x), floor(y - 0.500001), floor(z))) ? (double) 0.4F : 1.0;
    }

    private static boolean slows(String name) {
        return name.equals("SOUL_SAND") || name.equals("HONEY_BLOCK");
    }

    private static boolean equal(double a, double b) {
        return Math.abs(b - a) < (double) 1.0E-5F;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    private static int ceil(double v) {
        return (int) Math.ceil(v);
    }
}
