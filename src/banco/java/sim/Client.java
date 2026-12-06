package sim;

/**
 * A simplified vanilla client, but faithful in the parts that matter for the
 * movement checks (LivingEntity.aiStep / travel / move, 1.21):
 * zeroing below 0.003, jump with noJumpDelay, sprint-jump bonus,
 * ground/air acceleration, 1.21.5 "square" input, axis-by-axis collisions
 * with step-up, zeroing of the velocity on the axes that collided, gravity
 * after the move, friction after the move.
 */
public final class Client {

    public final World world;
    public double x;
    public double y;
    public double z;
    public double vx;
    public double vy;
    public double vz;
    public float yaw;
    public float pitch;
    public boolean onGround;
    public boolean horizontalCollision;
    public boolean sprinting;
    public int noJumpDelay;

    public double speedAttr = 0.1;
    public double jumpPower = 0.42;
    public double gravity = 0.08;
    public double stepHeight = 0.6;
    public double sneakSpeed = 0.3;

    public double width = 0.6;
    public double height = 1.8;

    /** true in the tick in which a jump started (for the tests' tricks). */
    public boolean jumpedThisTick;
    /** 0.12.1: in water at the start of the last tick (baseTick), and for how many ticks. */
    public boolean inWater;
    public int waterTicks;

    // ---- elytra ----
    public boolean gliding;
    public int fireworkTicks;

    private static final float[] SIN = new float[65536];

    static {
        for (int i = 0; i < 65536; i++) {
            SIN[i] = (float) Math.sin(i * Math.PI * 2.0 / 65536.0);
        }
    }

    /** The client's Mth.sin / Mth.cos: table-based, as in the game. */
    static float mthSin(float v) {
        return SIN[(int) (v * 10430.378F) & 65535];
    }

    static float mthCos(float v) {
        return SIN[(int) (v * 10430.378F + 16384.0F) & 65535];
    }

    /** View vector like the client's calculateViewVector. */
    public double[] look() {
        float f = pitch * ((float) Math.PI / 180F);
        float f1 = -yaw * ((float) Math.PI / 180F);
        float f2 = mthCos(f1);
        float f3 = mthSin(f1);
        float f4 = mthCos(f);
        float f5 = mthSin(f);
        return new double[]{f3 * f4, -f5, f2 * f4};
    }

    /** One gliding tick: updateFallFlyingMovement + move, 1.21. */
    private void glideTick() {
        double[] look = look();
        float f = pitch * ((float) Math.PI / 180F);
        double d0 = Math.sqrt(look[0] * look[0] + look[2] * look[2]);
        double d1 = Math.sqrt(vx * vx + vz * vz);
        double d2 = gravity;
        double d3 = Math.cos(f) * Math.cos(f);
        vy += d2 * (-1.0 + d3 * 0.75);
        if (vy < 0.0 && d0 > 0.0) {
            double d4 = vy * -0.1 * d3;
            vx += look[0] * d4 / d0;
            vy += d4;
            vz += look[2] * d4 / d0;
        }
        if (f < 0.0F && d0 > 0.0) {
            double d5 = d1 * (double) (-mthSin(f)) * 0.04;
            vx += -look[0] * d5 / d0;
            vy += d5 * 3.2;
            vz += -look[2] * d5 / d0;
        }
        if (d0 > 0.0) {
            vx += (look[0] / d0 * d1 - vx) * 0.1;
            vz += (look[2] / d0 * d1 - vz) * 0.1;
        }
        vx *= 0.99F;
        vy *= 0.98F;
        vz *= 0.99F;
        move(vx, vy, vz);
        if (onGround) {
            gliding = false;
        }
        if (fireworkTicks > 0) {
            // the rocket pushes AFTER the player's tick
            double[] l = look();
            vx += l[0] * 0.1 + (l[0] * 1.5 - vx) * 0.5;
            vy += l[1] * 0.1 + (l[1] * 1.5 - vy) * 0.5;
            vz += l[2] * 0.1 + (l[2] * 1.5 - vz) * 0.5;
            fireworkTicks--;
        }
    }

    public Client(World world, double x, double y, double z) {
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
        this.onGround = true;
    }

    public static final class Input {
        public float forward;
        public float strafe;
        public boolean jump;
        public boolean sprint;
        public boolean sneak;
        public boolean item;
        /** 0.12.1: one click with the item in this tick (a USE, no use in progress, no slowdown) */
        public boolean click;

        public static Input of(float forward, float strafe, boolean jump, boolean sprint) {
            Input in = new Input();
            in.forward = forward;
            in.strafe = strafe;
            in.jump = jump;
            in.sprint = sprint;
            return in;
        }
    }

    // ---- 0.12.1: faithful vanilla mode (1.21.11) for the exact engine ----
    /** true: tick() follows the 1.21.11 client to the letter (see {@link #vanillaTick}). */
    public boolean vanilla;
    /** Crouching pose decided at the end of the previous tick (updatePlayerPose after aiStep). */
    public boolean crouchPose;
    /**
     * the SWIMMING pose out of water (crawling), decided at the end of the previous tick like
     * {@link #crouchPose}: box 0.6 high, the sneak speed, no sprint start.
     */
    public boolean crawlPose;
    /** bench trick: crawling does not slow down (Speed while crawling). */
    public boolean cheatNoCrawlSlow;
    /** bench trick: the sprint starts while crawling (vanilla only keeps one already on). */
    public boolean cheatCrawlSprint;
    /** Bench trick: the item in use does not slow down (NoSlow). */
    public boolean cheatNoSlow;
    /** bench trick: the crouch forced by a low ceiling (no shift) does not slow down (NoSlow). */
    public boolean cheatNoCrouchSlow;
    /** Bench trick: the keys are not normalized (diagonally while crouching or eating +41%). */
    public boolean cheatRawKeys;
    /** Bench trick: cobwebs do not slow down (NoWeb). */
    public boolean cheatNoWeb;
    /** 0.12.1: the cobweb multiplier for the next movement (Entity.stuckSpeedMultiplier). */
    private double stuckX;
    private double stuckY;
    private double stuckZ;
    /**
     * the dead body (death screen, until the respawn). It has no keys (LivingEntity.isImmobile), no block
     * effects (it flies through a berry bush) and keeps the sprint flag it died with: the real client sent no
     * STOP_SPRINTING before the respawn and no START_SPRINTING after it.
     */
    public boolean dead;
    /** 0.12.1 (phase 2): bench tricks (NoSlow on bushes, snow, soul sand and honey). */
    public boolean cheatNoBerry;
    public boolean cheatNoSlowBlocks;
    /** 0.12.1 (phase 2): multiplied slime and bed bounce (1 = vanilla). */
    public double cheatBounce = 1.0;
    /**
     * 0.12.1 (26.x): a 26.2+ client (Entity.restituteMovementAfterCollisions: the bounce from the restitution of
     * the block, beds 0.75 instead of 0.66, no bounce when resting; written here from the game's formula, apart
     * from the engine's).
     */
    public boolean v262;
    /**
     * with {@link #v262}, a 26.3 client with ViaFabricPlus set to 1.21.11 (its v26_1 movement mixins):
     * restitute keeps running, but every vertical hit goes through the bounce test (ceiling too), the bounce
     * happens iff vy < 0 (not -vy > g), the new vy is -vy * restitution (no gravity or drag share) and beds are
     * 0.66 again. The ceil liquid scan is the bench's anyway (vFree).
     */
    public boolean vfp1211;
    /** 1.21.1 (protocol 767): the rules of that version where they differ (see Bench.V1211). */
    public boolean v1211;
    /** 0.12.1 (phase 2): FastClimb (ladder climb, 0 = vanilla 0.2), horizontal cap, free descent. */
    public double cheatClimbSpeed;
    public double cheatClimbCap;
    public boolean cheatFastDown;
    /**
     * the Levitation amplifier the client has now (0..255, -1 = none) and Slow Falling. The client takes
     * them from the server's packets (the bench sets them per tick, half a ping after the server); written from
     * the game's code (LivingEntity.travelInAir, getEffectiveGravity, 1.21.1 travel), apart from the engine.
     */
    public int levitation = -1;
    public boolean slowFalling;
    /** cheats: the gravity with Slow Falling instead of 0.01 (0 = vanilla): it falls faster. */
    public double cheatSlowFallGravity;
    /** cheats: the Levitation target times this (1 = vanilla): it rises less. */
    public double cheatLevitationScale = 1.0;
    /** cheats: moves as without Levitation (normal gravity). */
    public boolean cheatIgnoreLevitation;
    /** cheats: with either effect the vertical speed stays 0 in the air (it floats where it is). */
    public boolean cheatHover;
    /** goes through the top of scaffolding without shift (its shape as if descending). */
    public boolean cheatScaffoldPhase;
    /** 0.12.1 (phase 2): water friction instead of 0.8 (0 = vanilla). */
    public double cheatWaterDrag;
    /**
     * Entity.isSwimming, set by updateSwimming in baseTick (kept with sprint while in water, started with
     * sprint, the eyes under water in the tick before and water in the feet block). With it the pose at the end of the
     * tick is SWIMMING: {@link #crawlPose}, the 0.6 box.
     */
    public boolean swimming;
    /** the eyes in water at the last baseTick (updateFluidOnEyes): Player.wasUnderwater of the next tick. */
    public boolean eyeInWater;
    /** the water_movement_efficiency attribute (Depth Strider: level / 3). */
    public double waterEfficiency;
    /** Dolphin's Grace (water friction 0.96). */
    public boolean dolphinsGrace;
    /** cheats: the sprint starts and stays in shallow water (isInShallowWater ignored). */
    public boolean cheatWaterSprint;
    /** cheats: swimming without the push toward the look direction (stays level looking down). */
    public boolean cheatNoSwimPush;
    /** cheats: added to the vertical velocity in every swimming tick (rises without looking up). */
    public double cheatSwimRise;
    /** cheats: the horizontal water friction while swimming (0 = vanilla). */
    public double cheatSwimDrag;
    /** cheats: the current's push multiplied by this (1 = vanilla, 0 = no push, 2 = doubled). */
    public double cheatCurrent = 1.0;
    /** cheats: a falling liquid next to a wall does not push down (the waterfall ignored). */
    public boolean cheatNoWaterfall;
    /** cheats: the lava push (0 = vanilla: 0.007 where the lava is fast, 0.0023333 elsewhere). */
    public double cheatLavaPush;
    /** cheats: a bubble column's push multiplied by this (1 = vanilla, 0 = no push, 2 = doubled). */
    public double cheatBubble = 1.0;
    /** cheats: the bubble column's caps ignored (0.7 and 1.8 up, -0.3 and -0.9 down). */
    public boolean cheatBubbleNoCap;
    /** cheats: every column pushes as from above (1.8 up: an up column used to fly). */
    public boolean cheatBubbleTop;
    /** The slowdown the client applies with the item in use (0.2 by default; a NoSlow cheat changes it). */
    public float useSpeed = 0.2F;
    /**
     * use_effects.speed_multiplier of the item in use, set by the server (NaN = none: useSpeed). Only the
     * clients that read it use it (1.21.11, protocol 774): a 1.21.1 client slows down by 0.2 whatever the item
     * (LocalPlayer.aiStep, 1.21.1 bytecode: a constant 0.2F), as the engine expects. Before, the bench's 1.21.1
     * client used it too and the honest plugin item was flagged.
     */
    public float useEffects = Float.NaN;
    private boolean hasSupport;
    private int supportX;
    private int supportZ;
    private boolean groundNoBlocks;
    private double fallDistance;
    /** water touched at the start of this tick (wasTouchingWater): then no second push after the move. */
    private boolean tickWater;

    // ---- a trident with Riptide in the main hand (TridentItem.releaseUsing, checkAutoSpinAttack) ----
    /** The Riptide level of the trident held (0 = no Riptide: a release does not launch). */
    public int riptideLevel;
    /** The trident would break at this use (TridentItem.releaseUsing does nothing). */
    public boolean tridentBreaks;
    /** The use key held in the ticks before (the item in use since then), and for how many ticks. */
    private boolean usePrev;
    private int useTicks;
    /** This tick launched (a push was given), and whether the server launches too (the vanilla conditions held). */
    public boolean launchedThisTick;
    public boolean launchLegit;
    /** LivingEntity.autoSpinAttackTicks: the spin ticks left. */
    public int spinTicks;
    /** The spin ended in this tick (the 20 ticks, a wall, a living entity). */
    public boolean spinEndedThisTick;
    /** The spin bounced off a living entity in this tick (the velocity turned back x -0.2). */
    public boolean spinBouncedThisTick;
    /** The server's spin flag as this client has it (the bench sets it, a ping after the launch). */
    public boolean spinFlag;
    /** The SPIN_ATTACK pose (box 0.6, eyes 0.4), set at the end of the tick from {@link #spinFlag}. */
    public boolean spinPose;
    /** The living entities the spin can hit: boxes {minX, minY, minZ, maxX, maxY, maxZ}. */
    public final java.util.List<double[]> living = new java.util.ArrayList<>();
    /** The server already saw a launch with this level (RiptideForce knows its push); false = the first one. */
    public boolean riptideKnown = true;
    /** The server does not spin (a plugin cancelled the launch): the client still launches. */
    public boolean riptideServerCancels;
    /** the bench's server sees an elytra worn (the bench default; the Riptide cases take it off). */
    public boolean elytraWorn = true;
    /** Cheats: the push multiplied; a launch with no water nor rain; with a use under 10 ticks; with no Riptide. */
    public double cheatRiptideMul = 1.0;
    public boolean cheatRiptideDry;
    public boolean cheatRiptideShort;
    public boolean cheatRiptideNoTrident;
    /** Cheats: the push turned this many degrees of yaw away from the view. */
    public float cheatRiptideYaw;
    /** Cheats: a second push at this spin tick (spinTicks left) with no new release; 0 = none. */
    public int cheatRiptideAgain;
    /** Cheats during the spin: vertical velocity added each tick; horizontal velocity multiplied; no falling. */
    public double cheatSpinLift;
    public double cheatSpinSpeed = 1.0;
    public boolean cheatSpinGlide;
    /**
     * cheat: the release of a use of 10 ticks or more sent without the launch, wet or dry (the server does
     * not launch either, as when the use was shorter on its side), then for 20 ticks {@link #cheatFakeLift} added to
     * the vertical velocity and the horizontal speed set to {@link #cheatFakeSpeed} along the look (0 = left alone).
     */
    public boolean cheatFakeRelease;
    public double cheatFakeLift;
    public double cheatFakeSpeed;
    /** the fake releases sent ({@link #cheatFakeRelease}). */
    public int fakeReleases;
    private int fakeTicks;
    /**
     * cheat: a real launch whose spin is sped up {@link #cheatSpinEndMul} times at the tick with
     * {@link #cheatSpinEndAt} spin ticks left (0 = never), then for {@link #cheatAfterTicks} ticks after the spin the
     * horizontal speed drains only x0.91 a tick (the air's friction, in the water too): as much as the momentum of
     * the spin's end would allow.
     */
    public int cheatSpinEndAt;
    public double cheatSpinEndMul = 1.0;
    public int cheatAfterTicks;
    private int afterTicks;
    private double afterSpeed;
    /**
     * cheat: during a real spin the velocity set every tick, {@link #cheatSpinSetSpeed} across along the
     * look (0 = left alone) and {@link #cheatSpinSetRise} up; the travel then adds the keys and moves: the constant
     * speed of a fly module during a launch.
     */
    public double cheatSpinSetSpeed;
    public double cheatSpinSetRise;
    /**
     * at this tick of a use (1 = the first) the server marks the held item as maybe changed (a slot or
     * hand change it sees, ExactEngine.onHeldItemMaybeChanged); 0 = never. Set for the packet of that tick.
     */
    public int heldChangeAtUse;
    public boolean heldChangeThisTick;
    /** the server's weather has not held for 5 s yet (RainGrid not settled: its rain unknown). */
    public boolean serverRainUnsettled;

    /**
     * the new player at the spawn (ClientPacketListener.handleRespawn, then the teleport): alive, still,
     * not on the ground yet. The sprint flag stays (see dead).
     */
    public void respawn(double nx, double ny, double nz) {
        x = nx;
        y = ny;
        z = nz;
        vx = 0.0;
        vy = 0.0;
        vz = 0.0;
        onGround = false;
        horizontalCollision = false;
        hasSupport = false;
        crouchPose = false;
        crawlPose = false;
        noJumpDelay = 0;
        fallDistance = 0.0;
        stuckX = 0.0;
        stuckY = 0.0;
        stuckZ = 0.0;
        dead = false;
    }

    // ---- a horse, a donkey or a mule the client steers (tick() with horse = true) ----
    /** true: tick() is one tick of the ridden horse (AbstractHorse.travelRidden), the input is the rider's keys. */
    public boolean horse;
    /** playerJumpPendingScale: the charged jump, used by the next tick that starts on the ground. */
    public float horseCharge;
    /** The horse's jump_strength attribute. */
    public double jumpStrength = 0.7;
    /** The horse's Jump Boost amplifier, -1 without. */
    public int jumpBoost = -1;
    /** Rearing (isStanding): ticks left; on the ground with no charge the rider's keys do nothing. */
    public int horseStanding;
    /** The type is in can_float_while_ridden (the horses are). */
    public boolean horseFloats = true;
    /** Cheats: speed, jump height and jump push multipliers; vertical speed added in the air; no falling in the air. */
    public double horseSpeedMul = 1.0;
    public double horseJumpMul = 1.0;
    public double horsePushMul = 1.0;
    public double horseLift;
    public boolean horseHover;
    /**
     * a pig steered with a carrot on a stick (Pig.getRiddenInput): straight ahead whatever the keys, no
     * jump, {@link #speedAttr} is its ridden speed (the boost included).
     */
    public boolean pigSteered;
    /**
     * a strider steered with a warped fungus on a stick, written from the 1.21.11 Strider: steered as the
     * pig, its ridden speed worked out here at each tick from its warmth (Strider.tick, getRiddenSpeed) as
     * {@link #striderAttr} times 0.55F warm or the attribute with the suffocating modifier times 0.35F cold, times
     * {@link #striderFactor}; it walks on lava sources with no lava above ({@link World#striderLava}), travels as on
     * the ground with lava at its feet and floats up through deeper lava (floatStrider).
     */
    public boolean striderSteered;
    /** the strider's MOVEMENT_SPEED without the suffocating modifier. */
    public double striderAttr = 0.17499999701976776;
    /** this tick's boost factor (ItemBasedSteering.boostFactor), 1 without a boost. */
    public float striderFactor = 1.0F;
    /** the strider's warmth in its last tick (for the bench). */
    public boolean striderWarm;
    /** the lava height of the last tick start, what getFluidHeight(LAVA) holds when Strider.tick reads it. */
    private double striderLastLava;
    /** cheats: a warm strider's speed away from the lava; no floatStrider (sinks in deep lava). */
    public boolean cheatStriderWarm;
    public boolean cheatStriderNoFloat;

    /** Turns this client into a horse: the box, the one-block step, the attributes. */
    public void mountHorse(float speed, double jump, float boxWidth, float boxHeight) {
        horse = true;
        vanilla = true;
        sprinting = false;
        speedAttr = speed;
        jumpStrength = jump;
        width = boxWidth;
        height = boxHeight;
        stepHeight = 1.0;
        gravity = 0.08;
    }

    public void tick(Input in) {
        jumpedThisTick = false;
        if (horse) {
            horseTick(in);
            return;
        }
        if (gliding) {
            glideTick();
            return;
        }
        if (vanilla) {
            vanillaTick(in);
            return;
        }
        if (Math.abs(vx) < 0.003) {
            vx = 0.0;
        }
        if (Math.abs(vy) < 0.003) {
            vy = 0.0;
        }
        if (Math.abs(vz) < 0.003) {
            vz = 0.0;
        }
        if (noJumpDelay > 0) {
            noJumpDelay--;
        }
        // sprint: needs the forward key, and you cannot sprint while crouching/using items
        if (in.sprint && in.forward > 0f && !in.sneak && !in.item) {
            sprinting = true;
        }
        if (in.forward <= 0f || in.sneak) {
            sprinting = false;
        }

        // 0.12.1: water (baseTick: the state holds for the whole tick)
        double[] start = box(x, y, z);
        inWater = world.inWater(start[0], start[1], start[2], start[3], start[4], start[5]);
        waterTicks = inWater ? waterTicks + 1 : 0;
        if (inWater) {
            // in water without swimming the sprint stops (LocalPlayer: isInWater && !isUnderWater)
            sprinting = false;
        }
        double depth = inWater ? world.waterDepth(start[0], start[1], start[2], start[3], start[4], start[5]) : 0.0;
        if (inWater && in.jump && !(onGround && depth <= 0.4)) {
            // jumpInLiquid: in deep water the jump is a push of 0.04 per tick
            vy += 0.04;
            noJumpDelay = 0;
        } else if (in.jump) {
            if (onGround && noJumpDelay == 0) {
                vy = Math.max(jumpPower, vy);
                if (sprinting) {
                    double rad = Math.toRadians(yaw);
                    vx += -Math.sin(rad) * 0.2;
                    vz += Math.cos(rad) * 0.2;
                }
                noJumpDelay = 10;
                jumpedThisTick = true;
            }
        } else {
            noJumpDelay = 0;
        }

        String below = world.nameAt(x, y - 0.500001, z);
        if (onGround) {
            // 0.12.1: the friction of the supporting block (on the edge of a hole: the ice, not the water under the centre)
            String support = world.supportingName(x, y, z, width / 2.0);
            if (support != null) {
                below = support;
            }
        }
        double f = onGround ? friction(below) : 1.0;
        double f1 = f * 0.91;
        double speed = onGround ? speedAttr * (sprinting ? 1.3 : 1.0) * 0.21600002 / (f * f * f)
                : (sprinting ? 0.025999999 : 0.02);
        if (inWater) {
            // travelInFluid: acceleration 0.02, water friction
            speed = 0.02;
        }

        double fw = in.forward;
        double st = in.strafe;
        if (in.sneak) {
            fw *= sneakSpeed;
            st *= sneakSpeed;
        }
        if (in.item) {
            fw *= 0.2;
            st *= 0.2;
        }
        double len = Math.sqrt(fw * fw + st * st);
        if (len > 0.0) {
            double ux = st / len;
            double uz = fw / len;
            double a = Math.abs(ux);
            double b = Math.abs(uz);
            double r = b > a ? a / b : b / a;
            double d = Math.sqrt(1.0 + r * r);
            double scaled = Math.min(len * d, 1.0);
            st = ux * scaled;
            fw = uz * scaled;
        }
        double lenSq = fw * fw + st * st;
        if (lenSq >= 1.0e-7) {
            if (lenSq > 1.0) {
                double n = Math.sqrt(lenSq);
                fw /= n;
                st /= n;
            }
            fw *= speed;
            st *= speed;
            double rad = Math.toRadians(yaw);
            double sin = Math.sin(rad);
            double cos = Math.cos(rad);
            vx += st * cos - fw * sin;
            vz += fw * cos + st * sin;
        }

        if (inWater) {
            boolean falling = vy <= 0.0;
            double yBefore = y;
            move(vx, vy, vz);
            double drag = sprinting ? 0.9 : 0.8;
            vx *= drag;
            vy *= 0.8;
            vz *= drag;
            if (gravity != 0.0 && !sprinting) {
                // getFluidFallingAdjustedMovement
                if (falling && Math.abs(vy - 0.005) >= 0.003 && Math.abs(vy - gravity / 16.0) < 0.003) {
                    vy = -0.003;
                } else {
                    vy -= gravity / 16.0;
                }
            }
            // against an edge: if 0.6 higher is free (no blocks or water) you get out with 0.3
            if (horizontalCollision) {
                double[] b = box(x + vx, y + vy + 0.6 - y + yBefore, z + vz);
                if (!world.collides(b[0], b[1], b[2], b[3], b[4], b[5]) && !world.anyWater(b[0], b[1], b[2], b[3], b[4], b[5])) {
                    vy = 0.3;
                }
            }
            return;
        }

        move(vx, vy, vz);

        vy = (vy - gravity) * 0.98;
        vx *= f1;
        vz *= f1;
    }

    /** Movement with collisions and step-up (classic version). */
    public void move(double mx, double my, double mz) {
        double[] box = box(x, y, z);
        double dy = world.clip(box, 1, my);
        shift(box, 0, dy, 0);
        double dx;
        double dz;
        if (Math.abs(mx) < Math.abs(mz)) {
            dz = world.clip(box, 2, mz);
            shift(box, 0, 0, dz);
            dx = world.clip(box, 0, mx);
            shift(box, dx, 0, 0);
        } else {
            dx = world.clip(box, 0, mx);
            shift(box, dx, 0, 0);
            dz = world.clip(box, 2, mz);
            shift(box, 0, 0, dz);
        }
        boolean vertical = dy != my;
        boolean below = vertical && my < 0.0;
        boolean horizontal = dx != mx || dz != mz;
        if (stepHeight > 0.0 && (onGround || below) && horizontal) {
            double baseY = below ? y + dy : y;
            double[] s = box(x, baseY, z);
            double sy = world.clip(s, 1, stepHeight);
            shift(s, 0, sy, 0);
            double sx;
            double sz;
            if (Math.abs(mx) < Math.abs(mz)) {
                sz = world.clip(s, 2, mz);
                shift(s, 0, 0, sz);
                sx = world.clip(s, 0, mx);
                shift(s, sx, 0, 0);
            } else {
                sx = world.clip(s, 0, mx);
                shift(s, sx, 0, 0);
                sz = world.clip(s, 2, mz);
                shift(s, 0, 0, sz);
            }
            double down = world.clip(s, 1, -sy);
            if (sx * sx + sz * sz > dx * dx + dz * dz + 1.0e-12) {
                dx = sx;
                dz = sz;
                dy = baseY - y + sy + down;
                vertical = true;
                below = my < 0.0;
                horizontal = sx != mx || sz != mz;
            }
        }
        x += dx;
        y += dy;
        z += dz;
        horizontalCollision = horizontal;
        onGround = below;
        if (vertical) {
            vy = 0.0;
        }
        if (dx != mx) {
            vx = 0.0;
        }
        if (dz != mz) {
            vz = 0.0;
        }
    }

    public double[] box(double px, double py, double pz) {
        double h = width / 2.0;
        return new double[]{px - h, py, pz - h, px + h, py + height, pz + h};
    }

    private static void shift(double[] b, double dx, double dy, double dz) {
        b[0] += dx;
        b[3] += dx;
        b[1] += dy;
        b[4] += dy;
        b[2] += dz;
        b[5] += dz;
    }

    // =====================================================================
    //  0.12.1: the 1.21.11 client to the letter (written separately from the exact
    //  engine, so that the two check each other)
    // =====================================================================

    private static final float RAD = (float) (Math.PI / 180.0);

    private void vanillaTick(Input in) {
        boolean deadSprint = dead && sprinting;
        if (dead) {
            in = Input.of(0f, 0f, false, false);
        }
        // Player.tick, before baseTick: wasUnderwater is the eyes in water at the last baseTick
        boolean wasUnder = eyeInWater;
        height = spinPose || crawlPose ? 0.6F : crouchPose ? 1.5F : 1.8F; // the spin pose is 0.6 high
        // handleKeybinds, before the player's tick: releasing the use key launches with Riptide
        riptideRelease(in);
        if (fakeTicks > 0) {
            // cheat: fly or speed after the fake release
            fakeTicks--;
            vy += cheatFakeLift;
            if (cheatFakeSpeed > 0.0) {
                float yr = yaw * RAD;
                vx = -Math.sin(yr) * cheatFakeSpeed;
                vz = Math.cos(yr) * cheatFakeSpeed;
            }
        }
        if (spinTicks > 0 && !launchedThisTick) {
            // cheats: fly, glide or speed during the spin
            vy += cheatSpinLift;
            vx *= cheatSpinSpeed;
            vz *= cheatSpinSpeed;
            if (cheatSpinGlide && vy < 0.0) {
                vy = 0.0;
            }
            if (spinTicks == cheatSpinEndAt) {
                // cheat: the spin's end sped up
                vx *= cheatSpinEndMul;
                vz *= cheatSpinEndMul;
            }
            if (cheatSpinSetSpeed > 0.0) {
                // cheat: the velocity set every tick of the spin
                float yr = yaw * RAD;
                vx = -Math.sin(yr) * cheatSpinSetSpeed;
                vz = Math.cos(yr) * cheatSpinSetSpeed;
                vy = cheatSpinSetRise;
            }
        }
        if (afterTicks > 0) {
            // cheat: speed after the spin, draining x0.91 a tick
            afterTicks--;
            double h = Math.hypot(vx, vz);
            if (h > 1.0e-6) {
                vx *= afterSpeed / h;
                vz *= afterSpeed / h;
            }
            afterSpeed *= 0.91;
        }
        // LivingEntity.aiStep takes the box before the travel for checkAutoSpinAttack
        double half0 = width / 2.0;
        double[] spinFrom = {x - half0, y, z - half0, x + half0, y + height, z + half0};

        // ---- 0.12.1 (phase 2) Entity.baseTick: liquids at tick start ----
        double[] wet = vFluids();
        vFluidPush(); // the current, in the same phase
        boolean water = wet[0] >= 0.0;
        tickWater = water;
        boolean lava = wet[1] >= 0.0;
        // updateFluidOnEyes, then updateSwimming with the sprint flag of the tick before
        eyeInWater = vEyeInWater();
        if (swimming) {
            swimming = sprinting && water;
        } else {
            swimming = sprinting && wasUnder
                    && world.isWater((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        }
        // LocalPlayer.aiStep crouches (isMovingSlowly, the sneak speed) also without shift when the standing
        // box does not fit here and the crouching one does: a ceiling 1.5 above the feet. Never while
        // swimming, and in water only where the crouching box fits (a tunnel 1 high: no sneak speed)
        boolean slowed = !swimming && (in.sneak && (!water || vFits(1.5)) || !cheatNoCrouchSlow && forcedCrouch());
        // isMovingSlowly also when isVisuallyCrawling (the SWIMMING pose, not in water at tick start)
        if (crawlPose && !water && !cheatNoCrawlSlow) {
            slowed = true;
        }
        // LocalPlayer.canStartSprinting wants !isMovingSlowly, so no start while crawling; a sprint
        // already on is kept (shouldStopRunSprinting does not look at the pose). In water without the eyes
        // under it in the tick before (isInShallowWater) no sprint starts or stays; a swimming sprint stops only out
        // of water, or without forward keys in mid water and without shift (shouldStopSwimSprinting)
        boolean shallowWater = water && !wasUnder && !cheatWaterSprint;
        if (in.sprint && in.forward > 0f && !in.sneak && !in.item && !shallowWater
                && (water || !crawlPose || cheatCrawlSprint)) {
            sprinting = true;
        }
        if (swimming) {
            if (!water || in.forward <= 0f && !onGround && !in.sneak) {
                sprinting = false;
            }
        } else if (in.forward <= 0f || in.sneak || in.item || shallowWater) {
            sprinting = false;
        }
        if (deadSprint) {
            sprinting = true; // see dead
        }
        double waterDepth = Math.max(0.0, wet[0]);
        double lavaDepth = Math.max(0.0, wet[1]);
        inWater = water;
        waterTicks = water ? waterTicks + 1 : 0;
        if (water) {
            fallDistance = 0.0;
        }
        // LocalPlayer.aiStep: shift in water -> goDownInWater
        if (water && in.sneak) {
            vy += (double) -0.04F;
        }
        // LivingEntity.aiStep
        if (noJumpDelay > 0) {
            noJumpDelay--;
        }
        if (v1211) {
            // 1.21.1 zeroes each horizontal axis on its own (LivingEntity.aiStep, 1.21.1 bytecode:
            // |v| < 0.003), as the engine's legacy input does
            if (Math.abs(vx) < 0.003) {
                vx = 0.0;
            }
            if (Math.abs(vz) < 0.003) {
                vz = 0.0;
            }
        } else if (vx * vx + vz * vz < 9.0E-6) {
            vx = 0.0;
            vz = 0.0;
        }
        if (Math.abs(vy) < 0.003) {
            vy = 0.0;
        }
        if (in.jump) {
            double depth = lava ? lavaDepth : waterDepth;
            boolean swimUp = water && depth > 0.0;
            boolean shallow = onGround && depth <= 0.4;
            if (swimUp && !shallow) {
                vy += (double) 0.04F; // jumpInLiquid(WATER)
            } else if (lava && !shallow) {
                vy += (double) 0.04F; // jumpInLiquid(LAVA)
            } else if ((onGround || swimUp && depth <= 0.4) && noJumpDelay == 0) {
                float power = (float) jumpPower * vJumpFactor();
                vy = Math.max((double) power, vy);
                if (sprinting) {
                    float r = yaw * RAD;
                    vx += (double) (-mthSin(r)) * 0.2;
                    vz += (double) mthCos(r) * 0.2;
                }
                noJumpDelay = 10;
                jumpedThisTick = true;
            }
        } else {
            noJumpDelay = 0;
        }
        // KeyboardInput.tick (1.21.5+): new Vec2(left, forward).normalized()
        float ix = in.strafe;
        float iz = in.forward;
        float keys = (float) Math.sqrt(ix * ix + iz * iz);
        if (keys < 1.0E-4F) {
            ix = 0.0F;
            iz = 0.0F;
        } else if (!cheatRawKeys) {
            ix = ix / keys;
            iz = iz / keys;
        }
        // LocalPlayer.modifyInput (1.21.5+)
        if (ix * ix + iz * iz != 0.0F) {
            ix *= 0.98F;
            iz *= 0.98F;
            if (in.item && !cheatNoSlow) {
                float use = !v1211 && !Float.isNaN(useEffects) ? useEffects : useSpeed;
                ix *= use;
                iz *= use;
            }
            if (slowed) {
                ix *= (float) sneakSpeed;
                iz *= (float) sneakSpeed;
            }
            float len = (float) Math.sqrt(ix * ix + iz * iz);
            float nx = ix * (1.0F / len);
            float nz = iz * (1.0F / len);
            float a = Math.abs(nx);
            float b = Math.abs(nz);
            float ratio = b > a ? a / b : b / a;
            float scale = Math.min(len * (float) Math.sqrt(1.0F + ratio * ratio), 1.0F);
            ix = nx * scale;
            iz = nz * scale;
        }
        // LivingEntity.aiStep, just before travel: either effect resets the fall distance every tick
        if (slowFalling || levitation >= 0) {
            fallDistance = 0.0;
        }
        // Player.travel while swimming: the vertical velocity moves toward the look direction (the y of the
        // view vector), looking up only with jump or a liquid in the block 0.9 above the feet
        if (swimming && !cheatNoSwimPush) {
            float pr = pitch * 0.017453292F;
            double look = -(double) (v1211 ? mthSin(pr) : mthSinD((double) pr));
            double rate = look < -0.2 ? 0.085 : 0.06;
            int hx = (int) Math.floor(x);
            int hy = (int) Math.floor(y + 1.0 - 0.1);
            int hz = (int) Math.floor(z);
            if (look <= 0.0 || in.jump || world.isWater(hx, hy, hz) || world.isLava(hx, hy, hz)) {
                vy += (look - vy) * rate;
            }
        }
        if (swimming && cheatSwimRise != 0.0) {
            vy += cheatSwimRise;
        }
        // the velocity at the start of travel (1.21.1 reads Slow Falling from it everywhere; 1.21.2+ in
        // the liquids only, in the air from the velocity after the move)
        boolean startFalling = vy <= 0.0;
        if (water || lava) {
            // ---- 0.12.1 (phase 2) travelInWater / travelInLava ----
            boolean falling = startFalling;
            double fluidGravity = slowGravity(falling);
            double yBefore = y;
            if (water) {
                // travelInWater with water_movement_efficiency (halved off the ground) and Dolphin's Grace
                float drag = sprinting ? 0.9F : 0.8F;
                float speed = 0.02F;
                float eff = (float) waterEfficiency;
                if (!onGround) {
                    eff *= 0.5F;
                }
                if (eff > 0.0F) {
                    drag += (0.54600006F - drag) * eff;
                    speed += ((float) (speedAttr * (sprinting ? 1.3 : 1.0)) - speed) * eff;
                }
                if (dolphinsGrace) {
                    drag = 0.96F;
                }
                accelerate(ix, iz, speed);
                vanillaMove(in.sneak);
                if (horizontalCollision && vClimbable()) {
                    vy = 0.2;
                }
                double keep = cheatWaterDrag > 0.0 ? cheatWaterDrag : (double) drag;
                if (swimming && cheatSwimDrag > 0.0) {
                    keep = cheatSwimDrag;
                }
                vx *= keep;
                vy *= (double) 0.8F;
                vz *= keep;
                vFluidGravity(falling, fluidGravity);
            } else {
                accelerate(ix, iz, 0.02F);
                vanillaMove(in.sneak);
                // 26.1+: the lava depth after the move (checkFallDamage refreshes the fluids)
                double lavaNow = v262 ? vFluids()[1] : lavaDepth;
                if (lavaNow <= 0.4) {
                    vx *= 0.5;
                    vy *= (double) 0.8F;
                    vz *= 0.5;
                    vFluidGravity(falling, fluidGravity);
                } else {
                    vx *= 0.5;
                    vy *= 0.5;
                    vz *= 0.5;
                }
                vy += -fluidGravity / 4.0;
            }
            if (horizontalCollision && vFree(vx, vy + (double) 0.6F - y + yBefore, vz, in.sneak)) {
                vy = (double) 0.3F;
            }
        } else {
            // travelInAir
            float fr = onGround ? (float) friction(underVanilla()) : 1.0F;
            float speed = onGround ? (float) (speedAttr * (sprinting ? 1.3 : 1.0)) * (0.21600002F / (fr * fr * fr))
                    : (sprinting ? 0.025999999F : 0.02F);
            accelerate(ix, iz, speed);
            if (vClimbable()) {
                // 0.12.1 (phase 2) handleOnClimbable: slow on the ladder, stationary while holding shift
                fallDistance = 0.0;
                double cap = cheatClimbCap > 0.0 ? cheatClimbCap : (double) 0.15F;
                vx = Math.max(-cap, Math.min(cap, vx));
                vz = Math.max(-cap, Math.min(cap, vz));
                if (vy < (double) -0.15F && !cheatFastDown) {
                    vy = (double) -0.15F;
                }
                // in scaffolding shift does not stop the slide (it is how you go down)
                if (vy < 0.0 && in.sneak && !vInScaffolding()) {
                    vy = 0.0;
                }
            }
            vanillaMove(in.sneak);
            // the entity's velocity after the move (getEffectiveGravity reads it in 1.21.2+), before
            // the climb's 0.2, which only the returned vector has
            double moved = vy;
            if ((horizontalCollision || in.jump) && vClimbable()) {
                vy = cheatClimbSpeed > 0.0 ? cheatClimbSpeed : 0.2;
            }
            double ny;
            if (levitation >= 0 && !cheatIgnoreLevitation) {
                // Levitation takes the place of gravity: 1/5 of the way to 0.05 per level, every tick
                ny = vy + (0.05 * (double) (levitation + 1) * cheatLevitationScale - vy) * 0.2;
            } else {
                ny = vy - slowGravity(v1211 ? startFalling : moved <= 0.0);
            }
            vx *= (double) (fr * 0.91F);
            vy = ny * (double) 0.98F;
            vz *= (double) (fr * 0.91F);
            if (cheatHover && (slowFalling || levitation >= 0)) {
                vy = 0.0;
            }
        }
        // ---- 0.12.1 (phase 2) applyEffectsFromBlocks, after the travel ----
        vEffects(in.sneak);
        // LivingEntity.aiStep after the travel: the spin counts down, then checkAutoSpinAttack on the box
        // before and after the travel: a living entity in it turns the velocity back x -0.2 and ends the spin; with no
        // entity in it a horizontal collision ends the spin
        spinEndedThisTick = false;
        spinBouncedThisTick = false;
        if (spinTicks > 0) {
            spinTicks--;
            double half = width / 2.0;
            double ax0 = Math.min(spinFrom[0], x - half);
            double ay0 = Math.min(spinFrom[1], y);
            double az0 = Math.min(spinFrom[2], z - half);
            double ax1 = Math.max(spinFrom[3], x + half);
            double ay1 = Math.max(spinFrom[4], y + height);
            double az1 = Math.max(spinFrom[5], z + half);
            boolean hit = false;
            for (double[] e : living) {
                if (ax0 < e[3] && ax1 > e[0] && ay0 < e[4] && ay1 > e[1] && az0 < e[5] && az1 > e[2]) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                spinTicks = 0;
                vx *= -0.2;
                vy *= -0.2;
                vz *= -0.2;
                spinBouncedThisTick = true;
            } else if (horizontalCollision) {
                spinTicks = 0;
            }
            spinEndedThisTick = spinTicks == 0;
            if (spinEndedThisTick) {
                afterTicks = cheatAfterTicks;
                afterSpeed = Math.hypot(vx, vz);
            }
        }
        // Player.updatePlayerPose: shift crouches; without it the player stands if the box fits, and crouches if
        // only the crouching one does. When not even the crouching box fits but the 0.6 one does, the
        // SWIMMING pose (crawling); when not even 0.6 fits the pose stays as it is. Swimming wants the
        // SWIMMING pose wherever the 0.6 box fits. The server's spin flag wants SPIN_ATTACK (after
        // swimming, before shift), the same 0.6 box
        if (vFits(0.6)) {
            spinPose = spinFlag && !swimming;
            crawlPose = !spinPose && (swimming || !vFits(1.5));
        }
        crouchPose = !crawlPose && !spinPose && (in.sneak || forcedCrouch());
    }

    /**
     * TridentItem.releaseUsing with Riptide, in handleKeybinds before the player's tick: the release of the
     * use key after 10 ticks of use or more, in water (wasTouchingWater of the tick before) or rain, with a trident that
     * does not break; the push along the view (Mth of a double from 1.21.11, the float table on 1.21.1), then on the
     * ground Entity.move(SELF, (0, 1.1999999F, 0)). The cheats on top.
     */
    private void riptideRelease(Input in) {
        boolean release = usePrev && !in.item;
        int used = useTicks;
        useTicks = in.item ? useTicks + 1 : 0;
        heldChangeThisTick = heldChangeAtUse > 0 && useTicks == heldChangeAtUse;
        usePrev = in.item;
        launchedThisTick = false;
        launchLegit = false;
        if (release) {
            boolean wet = tickWater || isInRain();
            launchLegit = riptideLevel > 0 && !tridentBreaks && used >= 10 && wet;
            boolean cheat = (riptideLevel > 0 || cheatRiptideNoTrident) && !tridentBreaks
                    && (used >= 10 || cheatRiptideShort) && (wet || cheatRiptideDry);
            if (cheatFakeRelease && riptideLevel > 0 && used >= 10) {
                fakeReleases++;
                fakeTicks = 20;
            } else if (launchLegit || cheat) {
                riptidePush(in);
            }
        } else if (cheatRiptideAgain > 0 && spinTicks == cheatRiptideAgain) {
            riptidePush(in);
        }
    }

    private void riptidePush(Input in) {
        int level = riptideLevel > 0 ? riptideLevel : 3;
        float f = (1.5F + 0.75F * (float) (level - 1)) * (float) cheatRiptideMul;
        float yr = (yaw + cheatRiptideYaw) * 0.017453292F;
        float pr = pitch * 0.017453292F;
        float sy = v1211 ? mthSin(yr) : BoatClient.sin((double) yr);
        float cy = v1211 ? mthCos(yr) : BoatClient.cos((double) yr);
        float sp = v1211 ? mthSin(pr) : BoatClient.sin((double) pr);
        float cp = v1211 ? mthCos(pr) : BoatClient.cos((double) pr);
        float px = -sy * cp;
        float py = -sp;
        float pz = cy * cp;
        float len = (float) Math.sqrt((double) (px * px + py * py + pz * pz));
        px = px * (f / len);
        py = py * (f / len);
        pz = pz * (f / len);
        vx += (double) px;
        vy += (double) py;
        vz += (double) pz;
        launchedThisTick = true;
        spinTicks = 20;
        if (onGround) {
            vanillaMoveBy(0.0, 1.1999999284744263, 0.0, in.sneak);
        }
    }

    /**
     * Entity.isInRain (the bench's weather is level.isRaining with every column rained on): the column's
     * highest MOTION_BLOCKING block under the feet' block or under the top's block.
     */
    public boolean isInRain() {
        if (!world.raining) {
            return false;
        }
        int top = world.topMotionBlocking((int) Math.floor(x), (int) Math.floor(z));
        return top < (int) Math.floor(y) || top < (int) Math.floor(y + height);
    }

    /**
     * one tick of a ridden horse in 1.21.11 (LivingEntity.aiStep with AbstractHorse.travelRidden,
     * getRiddenInput, tickRidden, getRiddenSpeed and travelInFluid), written from the game's order on the bench's own
     * world, with the cheats on top. The input is the rider's keys of the previous tick.
     */
    private void horseTick(Input in) {
        sprinting = false;
        if (striderSteered) {
            // ---- Strider.tick, before its own tick: warm with lava at its feet, in the block it stands on, or
            // touched at the start of the last tick; setSuffocating, then getRiddenSpeed ----
            boolean warm = world.isLava((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z))
                    || onBlockLegacy().equals("LAVA") || striderLastLava > 0.0;
            striderWarm = warm;
            boolean asWarm = warm || cheatStriderWarm;
            double attr = asWarm ? striderAttr : striderAttr + striderAttr * -0.3400000035762787;
            speedAttr = (float) (attr * (double) (asWarm ? 0.55F : 0.35F) * (double) striderFactor);
        }
        // ---- Entity.baseTick: liquids at tick start ----
        double[] wet = vFluids();
        striderLastLava = Math.max(0.0, wet[1]);
        vFluidPush();
        // out of the water the current pushes again after the move (LivingEntity.checkFallDamage); a
        // strider in lava does not (Strider.checkFallDamage: isInLava, the lava height of the tick start above 0)
        tickWater = wet[0] >= 0.0 || striderSteered && wet[1] > 0.0;
        boolean water = wet[0] >= 0.0;
        boolean lava = wet[1] >= 0.0;
        double waterDepth = Math.max(0.0, wet[0]);
        double lavaDepth = Math.max(0.0, wet[1]);
        inWater = water;
        waterTicks = water ? waterTicks + 1 : 0;
        if (water) {
            fallDistance = 0.0;
        }
        // ---- LivingEntity.aiStep: the small speeds, each axis on its own ----
        if (Math.abs(vx) < 0.003) {
            vx = 0.0;
        }
        if (Math.abs(vy) < 0.003) {
            vy = 0.0;
        }
        if (Math.abs(vz) < 0.003) {
            vz = 0.0;
        }
        if (slowFalling || levitation >= 0) {
            fallDistance = 0.0;
        }
        // ---- the rider's keys (KeyboardInput, LocalPlayer.modifyInput), then the horse's share ----
        float ix = in.strafe;
        float iz = in.forward;
        float keys = (float) Math.sqrt(ix * ix + iz * iz);
        if (keys < 1.0E-4F) {
            ix = 0.0F;
            iz = 0.0F;
        } else {
            ix = ix / keys;
            iz = iz / keys;
        }
        if (ix * ix + iz * iz != 0.0F) {
            ix *= 0.98F;
            iz *= 0.98F;
            float len = (float) Math.sqrt(ix * ix + iz * iz);
            float nx = ix * (1.0F / len);
            float nz = iz * (1.0F / len);
            float a = Math.abs(nx);
            float b = Math.abs(nz);
            float ratio = b > a ? a / b : b / a;
            float scale = Math.min(len * (float) Math.sqrt(1.0F + ratio * ratio), 1.0F);
            ix = nx * scale;
            iz = nz * scale;
        }
        float xxa = ix * 0.5F;
        float zza = iz <= 0.0F ? iz * 0.25F : iz;
        if (pigSteered || striderSteered) {
            xxa = 0.0F;
            zza = 1.0F;
            horseCharge = 0.0F;
        }
        if (horseStanding > 0) {
            horseStanding--;
            if (onGround && horseCharge == 0.0F) {
                xxa = 0.0F;
                zza = 0.0F;
            }
        }
        // ---- tickRidden: the charged jump, on the ground ----
        if (onGround) {
            if (horseCharge > 0.0F) {
                float power = (float) jumpStrength * horseCharge * vJumpFactor()
                        + (jumpBoost >= 0 ? 0.1F * ((float) jumpBoost + 1.0F) : 0.0F);
                vy = (double) power * horseJumpMul;
                if (zza > 0.0F) {
                    float s = BoatClient.sin((double) (yaw * RAD));
                    float c = BoatClient.cos((double) (yaw * RAD));
                    vx += (double) (-0.4F * s * horseCharge) * horsePushMul;
                    vz += (double) (0.4F * c * horseCharge) * horsePushMul;
                }
                jumpedThisTick = true;
            }
            horseCharge = 0.0F;
        }
        // ---- LivingEntity.travel ----
        boolean falling = vy <= 0.0;
        // canStandOnFluid: a strider with lava at its feet travels as on the ground
        boolean standsOnFluid = striderSteered
                && world.isLava((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        if ((water || lava) && !standsOnFluid) {
            double fluidGravity = slowGravity(falling);
            double yBefore = y;
            if (water) {
                horseAccelerate(xxa, zza, 0.02F);
                vanillaMove(false);
                double keep = cheatWaterDrag > 0.0 ? cheatWaterDrag : (double) 0.8F;
                vx *= keep;
                vy *= (double) 0.8F;
                vz *= keep;
                vFluidGravity(falling, fluidGravity);
            } else {
                horseAccelerate(xxa, zza, 0.02F);
                vanillaMove(false);
                if (lavaDepth <= 0.4) {
                    vx *= 0.5;
                    vy *= (double) 0.8F;
                    vz *= 0.5;
                    vFluidGravity(falling, fluidGravity);
                } else {
                    vx *= 0.5;
                    vy *= 0.5;
                    vz *= 0.5;
                }
                vy += -fluidGravity / 4.0;
            }
            if (horizontalCollision && vFree(vx, vy + (double) 0.6F - y + yBefore, vz, false)) {
                vy = (double) 0.3F;
            }
            // AbstractHorse.travelInFluid: the horse floats with its rider in deep water
            if (water && horseFloats && waterDepth > 0.4) {
                vy += (double) 0.04F;
            }
        } else {
            float fr = onGround ? (float) friction(underVanilla()) : 1.0F;
            float base = (float) (speedAttr * horseSpeedMul);
            float speed = onGround ? base * (0.21600002F / (fr * fr * fr)) : base * 0.1F;
            horseAccelerate(xxa, zza, speed);
            vanillaMove(false);
            double ny;
            if (levitation >= 0) {
                ny = vy + (0.05 * (double) (levitation + 1) - vy) * 0.2;
            } else {
                ny = vy - slowGravity(vy <= 0.0);
            }
            vx *= (double) (fr * 0.91F);
            vy = ny * (double) 0.98F;
            vz *= (double) (fr * 0.91F);
            if (!onGround) {
                vy += horseLift;
                if (horseHover && vy < 0.0) {
                    vy = 0.0;
                }
            }
        }
        // ---- applyEffectsFromBlocks ----
        vEffects(false);
        if (striderSteered && !cheatStriderNoFloat && wet[1] > 0.0) {
            // ---- Strider.floatStrider, after its tick (isInLava: the lava at tick start) ----
            int bx = (int) Math.floor(x);
            int by = (int) Math.floor(y);
            int bz = (int) Math.floor(z);
            if (y > (double) by + 0.5 - (double) 1.0E-5F && !world.isLava(bx, by + 1, bz)) {
                // setOnGround(true): checkSupportingBlock with no move
                onGround = true;
                double half = width / 2.0;
                int[] sup = supportCell(new double[]{x - half, y - 1.0E-6, z - half, x + half, y, z + half}, false);
                if (sup != null || groundNoBlocks) {
                    hasSupport = sup != null;
                    if (sup != null) {
                        supportX = sup[0];
                        supportZ = sup[2];
                    }
                }
                groundNoBlocks = sup == null;
            } else {
                vx *= 0.5;
                vy = vy * 0.5 + 0.05;
                vz *= 0.5;
            }
        }
    }

    /** Entity.moveRelative for the horse: the 1.21.11 sine of a double argument (not the table). */
    private void horseAccelerate(float xxa, float zza, float speed) {
        double rx = xxa;
        double rz = zza;
        double d = rx * rx + rz * rz;
        if (d < 1.0E-7) {
            return;
        }
        if (d > 1.0) {
            double l = Math.sqrt(d);
            rx /= l;
            rz /= l;
        }
        rx *= speed;
        rz *= speed;
        float s = BoatClient.sin((double) (yaw * RAD));
        float c = BoatClient.cos((double) (yaw * RAD));
        vx += rx * (double) c - rz * (double) s;
        vz += rz * (double) c + rx * (double) s;
    }

    /** Mth.sin of a double (1.21.11 Entity.calculateViewVector): the same table, a double index. */
    static float mthSinD(double v) {
        return SIN[(int) ((long) (v * 10430.378350470453) & 65535L)];
    }

    /**
     * Entity.updateFluidOnEyes for water: the block at the eyes (y + the eye height of the box) has water
     * whose surface ((float) block y + its height) is above them.
     */
    private boolean vEyeInWater() {
        double eye = y + (double) (crawlPose || spinPose ? 0.4F : crouchPose ? 1.27F : 1.62F); // spin 0.4
        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(eye);
        int bz = (int) Math.floor(z);
        if (!world.isWater(bx, by, bz)) {
            return false;
        }
        float h = world.isWater(bx, by + 1, bz) ? 1.0F : world.ownHeight(bx, by, bz);
        return (double) ((float) by + h) > eye;
    }

    /** the standing box (1.8) touches a block here and the crouching one (1.5) does not. */
    private boolean forcedCrouch() {
        return !vFits(1.8) && vFits(1.5);
    }

    /**
     * Player.canPlayerFitWithinBlocksAndEntitiesWhen: the box of that height, deflated by 1e-7, touches no block.
     * without shift (with shift the pose and the speed come from shift anyway).
     */
    private boolean vFits(double h) {
        double half = width / 2.0;
        return !world.collides(x - half + 1.0E-7, y + 1.0E-7, z - half + 1.0E-7, x + half - 1.0E-7, y + h - 1.0E-7,
                z + half - 1.0E-7, y, false);
    }

    /** Entity.moveRelative with the game's getInputVector (table-based sine and cosine). */
    private void accelerate(float ix, float iz, float speed) {
        double d = (double) ix * ix + (double) iz * iz;
        if (d >= 1.0E-7) {
            double rx = ix;
            double rz = iz;
            if (d > 1.0) {
                double l = Math.sqrt(d);
                rx /= l;
                rz /= l;
            }
            rx *= speed;
            rz *= speed;
            float s = mthSin(yaw * RAD);
            float c = mthCos(yaw * RAD);
            vx += rx * (double) c - rz * (double) s;
            vz += rz * (double) c + rx * (double) s;
        }
    }

    /**
     * 0.12.1 (phase 2): updateFluidHeightAndDoFluidPushing in the test world (still sources): {depth of
     * the water, of the lava} above the feet, -1 if outside. Cell height: 1 with liquid above, 8/9 (float).
     */
    private double[] vFluids() {
        double half = width / 2.0;
        double minX = x - half + 0.001;
        double minY = y + 0.001;
        double minZ = z - half + 0.001;
        double maxX = x + half - 0.001;
        double maxY = y + height - 0.001;
        double maxZ = z + half - 0.001;
        double[] out = {-1.0, -1.0};
        for (int bx = (int) Math.floor(minX); bx < (int) Math.ceil(maxX); bx++) {
            for (int by = (int) Math.floor(minY); by < (int) Math.ceil(maxY); by++) {
                for (int bz = (int) Math.floor(minZ); bz < (int) Math.ceil(maxZ); bz++) {
                    for (int k = 0; k < 2; k++) {
                        boolean here = k == 0 ? world.isWater(bx, by, bz) : world.isLava(bx, by, bz);
                        if (!here) {
                            continue;
                        }
                        boolean above = k == 0 ? world.isWater(bx, by + 1, bz) : world.isLava(bx, by + 1, bz);
                        float h = above ? 1.0F : world.ownHeight(bx, by, bz); // 8/9 for a source
                        // 26.1+ (v262 implies it): the top in double and the depth from the real bottom
                        double top = v262 ? (double) by + (double) h : (double) ((float) by + h);
                        if (top >= minY) {
                            out[k] = Math.max(out[k], top - (v262 ? y : minY));
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Entity.updateFluidHeightAndDoFluidPushing, the push of a current. Each touched cell (top above the
     * feet) gives its flow (FlowingFluid.getFlow, a unit vector), scaled by the depth reached so far when that is
     * below 0.4; the sum is averaged over the cells, x0.014 for water and x0.0023333 for lava (overworld), at least
     * 0.0045 when the player is almost still. Water first, then lava, at tick start.
     */
    private void vFluidPush() {
        vPush(true, 0.014 * cheatCurrent);
        vPush(false, lavaStrength());
    }

    /** the lava push: 0.007 where the lava is fast (the Nether), 0.0023333 elsewhere. */
    private double lavaStrength() {
        return cheatLavaPush > 0.0 ? cheatLavaPush : (world.fastLava ? 0.007 : 0.0023333333333333335) * cheatCurrent;
    }

    /**
     * one liquid of updateFluidHeightAndDoFluidPushing (1.21.x) or EntityFluidInteraction (26.1+), from the
     * bytecode: cells in x, y, z order, the running depth, the flows summed in 3D (a waterfall pushes down), then
     * averaged (x 1/n, not normalized: a player; normalized for a ridden mob), x the strength, and the
     * 0.0045000000000000005 minimum with the velocity before the push. 1.21.x pushes when the sum has a length; 26.1+
     * skips a sum with lengthSqr under 1e-5F. True if a cell was touched (wasTouchingWater for water).
     */
    private boolean vPush(boolean water, double strength) {
        double half = width / 2.0;
        double minX = x - half + 0.001;
        double minY = y + 0.001;
        double minZ = z - half + 0.001;
        double maxX = x + half - 0.001;
        double maxY = y + height - 0.001;
        double maxZ = z + half - 0.001;
        double depth = 0.0;
        double fx = 0.0;
        double fy = 0.0;
        double fz = 0.0;
        int cells = 0;
        for (int bx = (int) Math.floor(minX); bx < (int) Math.ceil(maxX); bx++) {
            for (int by = (int) Math.floor(minY); by < (int) Math.ceil(maxY); by++) {
                for (int bz = (int) Math.floor(minZ); bz < (int) Math.ceil(maxZ); bz++) {
                    if (!(water ? world.isWater(bx, by, bz) : world.isLava(bx, by, bz))) {
                        continue;
                    }
                    boolean above = water ? world.isWater(bx, by + 1, bz) : world.isLava(bx, by + 1, bz);
                    float h = above ? 1.0F : world.ownHeight(bx, by, bz);
                    double top = v262 ? (double) by + (double) h : (double) ((float) by + h);
                    if (top >= minY) {
                        depth = Math.max(top - (v262 ? y : minY), depth);
                        double[] flow = vFlow(bx, by, bz, water);
                        if (depth < 0.4) {
                            flow[0] *= depth;
                            flow[1] *= depth;
                            flow[2] *= depth;
                        }
                        fx += flow[0];
                        fy += flow[1];
                        fz += flow[2];
                        cells++;
                    }
                }
            }
        }
        double sq = fx * fx + fy * fy + fz * fz;
        if (v262 ? cells == 0 || sq < 9.999999747378752E-6 : !(Math.sqrt(sq) > 0.0)) {
            return cells > 0;
        }
        double inv = 1.0 / (double) cells;
        fx *= inv;
        fy *= inv;
        fz *= inv;
        if (horse) {
            // a mob is not a Player: the averaged flow is normalized (1.21.11 bytecode, offsets 315-327)
            double[] n = vNormalize(fx, fy, fz);
            fx = n[0];
            fy = n[1];
            fz = n[2];
        }
        fx *= strength;
        fy *= strength;
        fz *= strength;
        if (Math.abs(vx) < 0.003 && Math.abs(vz) < 0.003
                && Math.sqrt(fx * fx + fy * fy + fz * fz) < 0.0045000000000000005) {
            double[] n = vNormalize(fx, fy, fz);
            fx = n[0] * 0.0045000000000000005;
            fy = n[1] * 0.0045000000000000005;
            fz = n[2] * 0.0045000000000000005;
        }
        vx += fx;
        vy += fy;
        vz += fz;
        return true;
    }

    /**
     * the water current's push at the tick start of a 1.21.11 entity that is not a player (the boat,
     * {@link BoatClient}): {@link #vPush} with the flow normalized. The velocity after it.
     */
    static double[] mobWaterPush(World world, double x, double y, double z, double vx, double vy, double vz,
                                 double width, double height, double strength) {
        Client c = new Client(world, x, y, z);
        c.width = width;
        c.height = height;
        c.horse = true;
        c.vx = vx;
        c.vy = vy;
        c.vz = vz;
        c.vPush(true, strength);
        return new double[]{c.vx, c.vy, c.vz};
    }

    /** Vec3.normalize: zero under 1.0E-4 in 1.21.1, under 1.0E-5F in 1.21.11 and 26.x. */
    private double[] vNormalize(double a, double b, double c) {
        double len = Math.sqrt(a * a + b * b + c * c);
        return len < (v1211 ? 1.0E-4 : 9.999999747378752E-6) ? new double[3] : new double[]{a / len, b / len, c / len};
    }

    /**
     * FlowingFluid.getFlow in the test world, normalized; {0, 0, 0} without a current. 3D, a
     * neighbor without liquid blocks by {@link World#blocksFlow} (signs, banners...), and a falling cell with a solid
     * side next to it (or above that) adds (0, -6, 0) to the normalized flow: the waterfall pushes down.
     */
    private double[] vFlow(int bx, int by, int bz, boolean water) {
        float own = world.ownHeight(bx, by, bz);
        double dx = 0.0;
        double dz = 0.0;
        int[][] dirs = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};
        for (int[] d : dirs) {
            int nx = bx + d[0];
            int nz = bz + d[1];
            if (!vAffectsFlow(nx, by, nz, water)) {
                continue;
            }
            float nh = world.ownHeight(nx, by, nz);
            float distance = 0.0F;
            if (nh == 0.0F) {
                // an empty cell that does not block motion, with the same liquid below: the liquid falls there
                if (!world.blocksFlow(nx, by, nz) && vAffectsFlow(nx, by - 1, nz, water)) {
                    float below = world.ownHeight(nx, by - 1, nz);
                    if (below > 0.0F) {
                        distance = own - (below - 0.8888889F);
                    }
                }
            } else if (nh > 0.0F) {
                distance = own - nh;
            }
            if (distance != 0.0F) {
                dx += (double) ((float) d[0] * distance);
                dz += (double) ((float) d[1] * distance);
            }
        }
        double dy = 0.0;
        if (world.isFalling(bx, by, bz) && !cheatNoWaterfall) {
            for (int[] d : dirs) {
                int nx = bx + d[0];
                int nz = bz + d[1];
                if (world.solidFace(nx, by, nz, water) || world.solidFace(nx, by + 1, nz, water)) {
                    double[] n = vNormalize(dx, 0.0, dz);
                    dx = n[0];
                    dy = n[1] + -6.0;
                    dz = n[2];
                    break;
                }
            }
        }
        return vNormalize(dx, dy, dz);
    }

    /** FlowingFluid.affectsFlow: a cell without liquid or with the same one. */
    private boolean vAffectsFlow(int bx, int by, int bz, boolean water) {
        return water ? !world.isLava(bx, by, bz) : !world.isWater(bx, by, bz);
    }

    /** getFluidFallingAdjustedMovement (without sprint): gravity /16, with the "stop" at -0.003. */
    private void vFluidGravity(boolean falling, double g) {
        if (g != 0.0 && !sprinting) {
            boolean stop = falling && Math.abs(vy - 0.005) >= 0.003 && Math.abs(vy - g / 16.0) < 0.003;
            vy = stop ? -0.003 : vy - g / 16.0;
        }
    }

    /**
     * LivingEntity.getEffectiveGravity (1.21.1: the start of travel): with Slow Falling and the velocity
     * not going up, at most 0.01.
     */
    private double slowGravity(boolean falling) {
        if (!slowFalling || !falling) {
            return gravity;
        }
        return Math.min(gravity, cheatSlowFallGravity > 0.0 ? cheatSlowFallGravity : 0.01);
    }

    /** isFree: the moved bounding box does not touch blocks or liquids (scaffolding seen from y). */
    private boolean vFree(double dx, double dy, double dz, boolean shift) {
        double[] b = box(x + dx, y + dy, z + dz);
        if (world.collides(b[0], b[1], b[2], b[3], b[4], b[5], y, shift)) {
            return false;
        }
        for (int bx = (int) Math.floor(b[0]); bx < (int) Math.ceil(b[3]); bx++) {
            for (int by = (int) Math.floor(b[1]); by < (int) Math.ceil(b[4]); by++) {
                for (int bz = (int) Math.floor(b[2]); bz < (int) Math.ceil(b[5]); bz++) {
                    if (world.isWater(bx, by, bz) || world.isLava(bx, by, bz)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** onClimbable: the block at the feet is a ladder, a vine or scaffolding. */
    private boolean vClimbable() {
        String feet = world.cellName((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        return feet.equals("LADDER") || feet.equals("VINE") || feet.equals("SCAFFOLDING");
    }

    /** getInBlockState is scaffolding (handleOnClimbable: shift does not hold you there). */
    boolean vInScaffolding() {
        return world.scaffoldAt((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)) != null;
    }

    /** getBlockJumpFactor: honey below (or where you stand) halves the jump. */
    private float vJumpFactor() {
        String feet = world.cellName((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        if (feet.equals("HONEY_BLOCK")) {
            return 0.5F;
        }
        return underVanilla().equals("HONEY_BLOCK") ? 0.5F : 1.0F;
    }

    /** getBlockSpeedFactor: soul sand and honey 0.4 (first the block at the feet, if it is neutral the one below). */
    private float vSpeedFactor() {
        String feet = world.cellName((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        if (feet.equals("WATER") || feet.equals("BUBBLE_COLUMN")) {
            // a bubble column is water too (its speed factor is the block's own 1.0)
            return 1.0F;
        }
        float here = feet.equals("SOUL_SAND") || feet.equals("HONEY_BLOCK") ? 0.4F : 1.0F;
        if (here != 1.0F) {
            return here;
        }
        String under = underVanilla();
        return under.equals("SOUL_SAND") || under.equals("HONEY_BLOCK") ? 0.4F : 1.0F;
    }

    /** getOnPosLegacy: the block 0.2 below the feet in the column of the supporting one. */
    private String onBlockLegacy() {
        int by = (int) Math.floor(y - (double) 0.2F);
        if (hasSupport) {
            return world.cellName(supportX, by, supportZ);
        }
        return world.cellName((int) Math.floor(x), by, (int) Math.floor(z));
    }

    // the last Entity.move, for the blocks passed through
    private double moveFromX;
    private double moveFromY;
    private double moveFromZ;
    private double moveAskX;
    private double moveAskZ;
    private boolean moveRecorded;

    /**
     * 0.12.1 (phase 2) applyEffectsFromBlocks: slime slows whoever walks on it (stepOn), then the cells crossed
     * by the bounding box (shrunk by 1e-5) axis by axis: cobwebs, bushes and powder snow get you stuck for the
     * next movement, honey makes whoever falls beside it slide.
     */
    private void vEffects(boolean sneak) {
        if (dead) {
            return; // see dead
        }
        if (onGround && onBlockLegacy().equals("SLIME_BLOCK") && !sneak && Math.abs(vy) < 0.1 && !cheatNoSlowBlocks) {
            double f = 0.4 + Math.abs(vy) * 0.2;
            vx *= f;
            vz *= f;
        }
        java.util.LinkedHashSet<String> cells = new java.util.LinkedHashSet<>();
        double e = (double) 1.0E-5F;
        double half = width / 2.0;
        boolean moved = moveRecorded && (x != moveFromX || y != moveFromY || z != moveFromZ);
        if (!moved) {
            addCells(cells, x, y, z, x, y, z, half, e);
        } else {
            double[] p = {moveFromX, moveFromY, moveFromZ};
            double[] to = {x, y, z};
            int[] axes = Math.abs(moveAskX) < Math.abs(moveAskZ) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
            for (int axis : axes) {
                if (to[axis] == p[axis]) {
                    continue;
                }
                double[] q = p.clone();
                q[axis] = to[axis];
                addCells(cells, p[0], p[1], p[2], q[0], q[1], q[2], half, e);
                p = q;
            }
        }
        String feet = world.cellName((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        double sx = 0.0;
        double sy = 0.0;
        double sz = 0.0;
        for (String key : cells) {
            String[] parts = key.split(",");
            int cx = Integer.parseInt(parts[0]);
            int cy = Integer.parseInt(parts[1]);
            int cz = Integer.parseInt(parts[2]);
            String name = world.cellName(cx, cy, cz);
            if (name.equals("COBWEB") && !cheatNoWeb) {
                sx = 0.25;
                sy = (double) 0.05F;
                sz = 0.25;
            } else if (name.equals("SWEET_BERRY_BUSH") && !cheatNoBerry) {
                sx = (double) 0.8F;
                sy = 0.75;
                sz = (double) 0.8F;
            } else if (name.equals("POWDER_SNOW") && feet.equals("POWDER_SNOW") && !cheatNoBerry) {
                sx = (double) 0.9F;
                sy = 1.5;
                sz = (double) 0.9F;
            } else if (name.equals("HONEY_BLOCK") && !onGround && y <= cy + 0.9375 - 1.0E-7
                    && vy / (double) 0.98F + 0.08 < -0.08 && !cheatNoSlowBlocks) {
                double reach = 0.4375 + (double) ((float) width / 2.0F);
                if (Math.abs(cx + 0.5 - x) + 1.0E-7 > reach || Math.abs(cz + 0.5 - z) + 1.0E-7 > reach) {
                    double before = vy / (double) 0.98F + 0.08;
                    if (before < -0.13) {
                        vx *= -0.05 / before;
                        vz *= -0.05 / before;
                    }
                    vy = (-0.05 - 0.08) * (double) 0.98F;
                    fallDistance = 0.0;
                }
            }
        }
        if (sx != 0.0 || sy != 0.0 || sz != 0.0) {
            stuckX = sx;
            stuckY = sy;
            stuckZ = sz;
            fallDistance = 0.0;
        }
        if (!v1211) {
            // 1.21.2+ Entity.checkInsideBlocks: a bubble column pushes at the first visit of its cell in
            // the tick, when the box touches it (or the step is long); 1.21.1 pushes inside the move (vanillaMove)
            double[] from = moved ? new double[]{moveFromX, moveFromY, moveFromZ} : new double[]{x, y, z};
            for (int[] c : InsideWalk.walk(from, new double[]{x, y, z}, moved, moveAskX, moveAskZ, half, height)) {
                Boolean down = c[3] == 1 ? world.bubbleAt(c[0], c[1], c[2]) : null;
                if (down != null) {
                    // BubbleColumnBlock.entityInside: above when the cell over it has no collision and no fluid
                    vBubble(down, world.inCell(c[0], c[1] + 1, c[2]).isEmpty() && !world.isWater(c[0], c[1] + 1, c[2])
                            && !world.isLava(c[0], c[1] + 1, c[2]));
                }
            }
        }
    }

    /** vBubble from this velocity and fall: {vertical velocity, fall distance} after. */
    double[] bubbleForTest(double startVy, double fall, boolean down, boolean above) {
        vy = startVy;
        fallDistance = fall;
        vBubble(down, above);
        return new double[]{vy, fallDistance};
    }

    /**
     * Entity.onAboveBubbleColumn (above: up to 1.8 up, -0.9 down) and onInsideBubbleColumn (inside: up to
     * 0.7 up, -0.3 down, the fall forgotten).
     */
    private void vBubble(boolean down, boolean above) {
        boolean top = above || cheatBubbleTop;
        double push = (down ? -0.03 : top ? 0.1 : 0.06) * cheatBubble;
        double ny = vy + push;
        if (!cheatBubbleNoCap) {
            ny = down ? Math.max(top ? -0.9 : -0.3, ny) : Math.min(top ? 1.8 : 0.7, ny);
        }
        vy = ny;
        if (!top) {
            fallDistance = 0.0;
        }
    }

    private void addCells(java.util.Set<String> out, double ax, double ay, double az, double bx, double by, double bz,
                          double half, double e) {
        int x0 = (int) Math.floor(Math.min(ax, bx) - half + e);
        int x1 = (int) Math.floor(Math.max(ax, bx) + half - e);
        int y0 = (int) Math.floor(Math.min(ay, by) + e);
        int y1 = (int) Math.floor(Math.max(ay, by) + height - e);
        int z0 = (int) Math.floor(Math.min(az, bz) - half + e);
        int z1 = (int) Math.floor(Math.max(az, bz) + half - e);
        for (int cx = x0; cx <= x1; cx++) {
            for (int cy = y0; cy <= y1; cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    out.add(cx + "," + cy + "," + cz);
                }
            }
        }
    }

    /** The block below that decides the friction: column of the supporting block, half a block below the feet. */
    private String underVanilla() {
        // 0.12.1 (phase 2): the cell (getBlockState), not the point: honey is inset by 1/16 on the sides
        int below = (int) Math.floor(y - (double) 0.500001F);
        if (hasSupport) {
            return world.cellName(supportX, below, supportZ);
        }
        return world.cellName((int) Math.floor(x), below, (int) Math.floor(z));
    }

    private void vanillaMove(boolean shift) {
        vanillaMoveBy(vx, vy, vz, shift);
    }

    /** Entity.move(SELF) by a displacement that is not the velocity (the step of a Riptide launch). */
    private void vanillaMoveBy(double mx, double my, double mz, boolean shift) {
        // 0.12.1 (Entity.move): stuck in the previous tick -> movement multiplied and velocity zeroed
        if (stuckX * stuckX + stuckY * stuckY + stuckZ * stuckZ > 1.0E-7) {
            mx *= stuckX;
            my *= stuckY;
            mz *= stuckZ;
            stuckX = 0.0;
            stuckY = 0.0;
            stuckZ = 0.0;
            vx = 0.0;
            vy = 0.0;
            vz = 0.0;
        }
        float step = (float) stepHeight;
        if (!(my > 0.0) && shift && (onGround || fallDistance < step && !canFall(0.0, 0.0, step - fallDistance, shift))) {
            double d0 = mx;
            double d1 = mz;
            double sx = Math.signum(d0) * 0.05;
            double sz = Math.signum(d1) * 0.05;
            while (d0 != 0.0 && canFall(d0, 0.0, step, shift)) {
                if (Math.abs(d0) <= 0.05) {
                    d0 = 0.0;
                    break;
                }
                d0 -= sx;
            }
            while (d1 != 0.0 && canFall(0.0, d1, step, shift)) {
                if (Math.abs(d1) <= 0.05) {
                    d1 = 0.0;
                    break;
                }
                d1 -= sz;
            }
            while (d0 != 0.0 && d1 != 0.0 && canFall(d0, d1, step, shift)) {
                d0 = Math.abs(d0) <= 0.05 ? 0.0 : d0 - sx;
                d1 = Math.abs(d1) <= 0.05 ? 0.0 : d1 - sz;
            }
            mx = d0;
            mz = d1;
        }
        moveFromX = x;
        moveFromY = y;
        moveFromZ = z;
        moveAskX = mx;
        moveAskZ = mz;
        double half = width / 2.0;
        double[] box = {x - half, y, z - half, x + half, y + height, z + half};
        boolean descending = shift || cheatScaffoldPhase;
        double[] c = vCollide(mx, my, mz, box, step, descending);
        double cl = c[0] * c[0] + c[1] * c[1] + c[2] * c[2];
        double ml = mx * mx + my * my + mz * mz;
        moveRecorded = cl > 1.0E-7 || ml - cl < 1.0E-7;
        if (moveRecorded) {
            x += c[0];
            y += c[1];
            z += c[2];
        }
        boolean hx = Math.abs(c[0] - mx) >= 1.0E-5F;
        boolean hz = Math.abs(c[2] - mz) >= 1.0E-5F;
        horizontalCollision = hx || hz;
        boolean vert = my != c[1];
        onGround = vert && my < 0.0;
        // LivingEntity.checkFallDamage, before the fall step: out of water at tick start, the current pushes
        // again where the move took the box (1.21.x water only; 26.1+ water, then lava); touched water resets the fall
        if (!tickWater) {
            if (vPush(true, 0.014 * cheatCurrent)) {
                fallDistance = 0.0;
            }
            if (v262) {
                vPush(false, lavaStrength());
            }
        }
        if (onGround) {
            double[] q = {x - half, y - 1.0E-6, z - half, x + half, y, z + half};
            int[] sup = supportCell(q, descending);
            if (sup == null && !groundNoBlocks) {
                sup = supportCell(new double[]{q[0] - c[0], q[1], q[2] - c[2], q[3] - c[0], q[4], q[5] - c[2]},
                        descending);
            }
            hasSupport = sup != null;
            if (sup != null) {
                supportX = sup[0];
                supportZ = sup[2];
            }
            groundNoBlocks = sup == null;
            fallDistance = 0.0;
        } else {
            hasSupport = false;
            groundNoBlocks = false;
            if (c[1] < 0.0) {
                fallDistance -= c[1];
            }
        }
        if (v262) {
            double bx = vx;
            double by = vy;
            double bz = vz;
            if (hx) {
                vx = -bx * 0.0; // the player's bounciness attribute: 0
            }
            if (hz) {
                vz = -bz * 0.0;
            }
            if (vert) {
                double r = 0.0;
                // getEffectiveGravity with the velocity before the collision
                double g = slowGravity(by <= 0.0);
                if (vfp1211) {
                    String on = onBlockLegacy();
                    double rest = on.equals("SLIME_BLOCK") ? 1.0
                            : on.endsWith("_BED") && !on.equals("STRAW_BED") ? (double) 0.66F : 0.0;
                    r = by < 0.0 && !shift && !on.equals("HONEY_BLOCK") ? rest : 0.0;
                } else if (onGround) {
                    String on = onBlockLegacy();
                    double rest = on.equals("SLIME_BLOCK") ? 1.0
                            : on.endsWith("_BED") && !on.equals("STRAW_BED") || on.equals("SHELF_MUSHROOM") ? (double) 0.75F : 0.0;
                    r = -by > g && !shift && !on.equals("HONEY_BLOCK") ? rest : 0.0;
                }
                if (vfp1211) {
                    vy = -by * r * cheatBounce;
                } else if (r > 0.0) {
                    double part = c[1] / by;
                    vy = (part * g - by) * (1.0 + part * ((double) 0.98F - 1.0)) * r * cheatBounce;
                } else {
                    vy = 0.0;
                }
            }
            float f262 = cheatNoSlowBlocks ? 1.0F : vSpeedFactor();
            vx *= (double) f262;
            vz *= (double) f262;
            return;
        }
        if (hx) {
            vx = 0.0;
        }
        if (hz) {
            vz = 0.0;
        }
        if (vert) {
            // 0.12.1 (phase 2) updateEntityMovementAfterFallOn: slime and beds bounce (when not crouching)
            String on = onBlockLegacy();
            if (on.equals("SLIME_BLOCK") && !shift) {
                if (vy < 0.0) {
                    vy = -vy * cheatBounce;
                }
            } else if (on.endsWith("_BED") && !shift) {
                if (vy < 0.0) {
                    vy = -vy * (double) 0.66F * cheatBounce;
                }
            } else {
                vy = 0.0;
            }
        }
        if (v1211) {
            // 1.21.1 Entity.checkInsideBlocks (tryCheckInsideBlocks in move): every cell of the box shrunk by
            // 1e-7, x then y then z, each one pushing; above when the cell over the column is air
            int x0 = (int) Math.floor(x - half + 1.0E-7);
            int x1 = (int) Math.floor(x + half - 1.0E-7);
            int y0 = (int) Math.floor(y + 1.0E-7);
            int y1 = (int) Math.floor(y + height - 1.0E-7);
            int z0 = (int) Math.floor(z - half + 1.0E-7);
            int z1 = (int) Math.floor(z + half - 1.0E-7);
            for (int cx = x0; cx <= x1; cx++) {
                for (int cy = y0; cy <= y1; cy++) {
                    for (int cz = z0; cz <= z1; cz++) {
                        Boolean down = world.bubbleAt(cx, cy, cz);
                        if (down != null) {
                            vBubble(down, world.cellName(cx, cy + 1, cz).equals("AIR"));
                        }
                    }
                }
            }
        }
        // 0.12.1 (phase 2) the block's speed factor (soul sand and honey 0.4)
        float f = cheatNoSlowBlocks ? 1.0F : vSpeedFactor();
        vx *= (double) f;
        vz *= (double) f;
    }

    private boolean canFall(double dx, double dz, double dist, boolean shift) {
        double half = width / 2.0;
        return world.intersecting(x - half + 1.0E-7 + dx, y - dist - 1.0E-7, z - half + 1.0E-7 + dz,
                x + half - 1.0E-7 + dx, y, z + half - 1.0E-7 + dz, y, shift).isEmpty();
    }

    /** Among the cells under the feet, the one with the closest centre (at equal distance the "greater" one). */
    private int[] supportCell(double[] q, boolean shift) {
        int[] best = null;
        double bestDist = Double.MAX_VALUE;
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (World.Box b : world.intersecting(q[0], q[1], q[2], q[3], q[4], q[5], y, shift)) {
            int cx = (int) Math.floor(b.minX);
            int cy = (int) Math.floor(b.minY);
            int cz = (int) Math.floor(b.minZ);
            if (!seen.add(((long) cx << 40) ^ ((long) cy << 20) ^ cz)) {
                continue;
            }
            double ddx = cx + 0.5 - x;
            double ddy = cy + 0.5 - y;
            double ddz = cz + 0.5 - z;
            double dd = ddx * ddx + ddy * ddy + ddz * ddz;
            boolean greater = best != null && (best[1] != cy ? best[1] < cy : best[2] != cz ? best[2] < cz : best[0] < cx);
            if (dd < bestDist || dd == bestDist && (best == null || greater)) {
                best = new int[]{cx, cy, cz};
                bestDist = dd;
            }
        }
        return best;
    }

    /** shift and the feet at the start of the move (box[1]) decide the scaffolding's shape, also for the step. */
    private double[] vCollide(double mx, double my, double mz, double[] box, float step, boolean shift) {
        double[] q = grow(box, mx, my, mz);
        java.util.List<World.Box> list = world.intersecting(q[0], q[1], q[2], q[3], q[4], q[5], box[1], shift);
        double[] c = mx == 0.0 && my == 0.0 && mz == 0.0 ? new double[]{0.0, 0.0, 0.0} : axes(mx, my, mz, box, list);
        boolean fx = mx != c[0];
        boolean fy = my != c[1];
        boolean fz = mz != c[2];
        boolean down = fy && my < 0.0;
        if (step > 0.0F && (down || onGround) && (fx || fz)) {
            double[] b1 = down ? new double[]{box[0], box[1] + c[1], box[2], box[3], box[4] + c[1], box[5]} : box;
            double[] b2 = grow(b1, mx, step, mz);
            if (!down) {
                b2 = grow(b2, 0.0, -1.0E-5F, 0.0);
            }
            java.util.List<World.Box> list2 = world.intersecting(b2[0], b2[1], b2[2], b2[3], b2[4], b2[5], box[1], shift);
            java.util.TreeSet<Float> heights = new java.util.TreeSet<>();
            float skip = (float) c[1];
            for (World.Box b : list2) {
                for (double yy : new double[]{b.minY, b.maxY}) {
                    float f = (float) (yy - b1[1]);
                    if (f >= 0.0F && f != skip && f <= step) {
                        heights.add(f);
                    }
                }
            }
            for (float h : heights) {
                double[] c2 = axes(mx, h, mz, b1, list2);
                if (c2[0] * c2[0] + c2[2] * c2[2] > c[0] * c[0] + c[2] * c[2]) {
                    return new double[]{c2[0], c2[1] - (box[1] - b1[1]), c2[2]};
                }
            }
        }
        return c;
    }

    static double[] grow(double[] b, double dx, double dy, double dz) {
        return new double[]{b[0] + Math.min(dx, 0.0), b[1] + Math.min(dy, 0.0), b[2] + Math.min(dz, 0.0),
                b[3] + Math.max(dx, 0.0), b[4] + Math.max(dy, 0.0), b[5] + Math.max(dz, 0.0)};
    }

    /** First Y, then X and Z in the order of Direction.axisStepOrder (Z before X if |x| < |z|). */
    static double[] axes(double mx, double my, double mz, double[] box, java.util.List<World.Box> list) {
        if (list.isEmpty()) {
            return new double[]{mx, my, mz};
        }
        double ry = my == 0.0 ? 0.0 : clipAll(1, box, list, my);
        double[] b = {box[0], box[1] + ry, box[2], box[3], box[4] + ry, box[5]};
        double rx = 0.0;
        double rz = 0.0;
        if (Math.abs(mx) < Math.abs(mz)) {
            rz = mz == 0.0 ? 0.0 : clipAll(2, b, list, mz);
            b = new double[]{b[0], b[1], b[2] + rz, b[3], b[4], b[5] + rz};
            rx = mx == 0.0 ? 0.0 : clipAll(0, b, list, mx);
        } else {
            rx = mx == 0.0 ? 0.0 : clipAll(0, b, list, mx);
            b = new double[]{b[0] + rx, b[1], b[2], b[3] + rx, b[4], b[5]};
            rz = mz == 0.0 ? 0.0 : clipAll(2, b, list, mz);
        }
        return new double[]{rx, ry, rz};
    }

    private static double clipAll(int axis, double[] box, java.util.List<World.Box> list, double off) {
        for (World.Box s : list) {
            if (Math.abs(off) < 1.0E-7) {
                return 0.0;
            }
            double[] sb = {s.minX, s.minY, s.minZ, s.maxX, s.maxY, s.maxZ};
            int a1 = (axis + 1) % 3;
            int a2 = (axis + 2) % 3;
            if (sb[a1] - box[3 + a1] >= -1.0E-7 || sb[3 + a1] - box[a1] <= 1.0E-7
                    || sb[a2] - box[3 + a2] >= -1.0E-7 || sb[3 + a2] - box[a2] <= 1.0E-7) {
                continue;
            }
            if (off >= 0.0) {
                double max = sb[axis] - box[3 + axis];
                if (max >= -1.0E-7) {
                    off = Math.min(max, off);
                }
            } else {
                double max = sb[3 + axis] - box[axis];
                if (max <= 1.0E-7) {
                    off = Math.max(max, off);
                }
            }
        }
        return off;
    }

    public static double friction(String name) {
        if (name.contains("BLUE_ICE")) {
            return 0.989;
        }
        if (name.contains("ICE")) {
            return 0.98;
        }
        if (name.contains("SLIME")) {
            return 0.8;
        }
        return 0.6;
    }
}
