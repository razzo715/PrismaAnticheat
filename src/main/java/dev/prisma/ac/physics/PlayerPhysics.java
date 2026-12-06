package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 0.12.1: one tick of the client's physics (LocalPlayer 1.21.11), redone on the server line by line.
 *
 * <h3>What is included</h3>
 * The order and the constants of {@code LivingEntity.aiStep} and {@code travelInAir}: zeroing of small
 * velocities, jump (with the sprint bonus and the 10-tick delay), input (0.98, item in use 0.2, sneaking,
 * the 1.21.5 "square" input), acceleration with the cube of friction, {@code move} with the collisions of
 * every box of every block, steps with the 1.21 method (candidate heights), the sneaking edge
 * ({@code maybeBackOffFromEdge}), the supporting block (friction and jump are read there), velocity zeroed
 * on the hit axes, the block speed factor, final gravity and friction in float as in the game. The sine
 * and cosine functions are Minecraft's table-based ones.
 *
 * <h3>Phase 2 (0.12.1)</h3>
 * <ul>
 *   <li><b>still liquids</b> ({@code Entity.updateFluidHeightAndDoFluidPushing}, {@code travelInWater},
 *       {@code travelInLava}): liquid height at tick start, jumping in water (+0.04), shift sinking
 *       (-0.04), acceleration 0.02, friction 0.8/0.9 (Depth Strider and Dolphin's Grace), gravity
 *       /16 in water and /4 in lava, exiting over the edge (0.3). With a current the tick is out of model;</li>
 *   <li><b>ladders and vines</b> ({@code handleOnClimbable}): horizontal up to 0.15, descent up to
 *       0.15, stationary while holding shift, 0.2 climbing against the wall or with jump;</li>
 *   <li><b>blocks that trap</b> ({@code makeStuckInBlock}, {@code Entity.move}): cobwebs (Weaving
 *       included), berry bushes, powder snow without leather boots, along the path of the bounding box
 *       like {@code checkInsideBlocks};</li>
 *   <li><b>honey, slime, beds, soul sand</b>: speed and jump factors, sliding down the sides of
 *       honey, bounces ({@code updateEntityMovementAfterFallOn}), slime slowing down whoever walks on it
 *       ({@code stepOn}).</li>
 * </ul>
 *
 * <h3>What is missing (out of model: judged by the old engine)</h3>
 * Liquid currents and bubble columns, scaffolding whose state is unknown, trapdoors above ladders, powder snow
 * with leather boots or when falling from more than 2.5 blocks, Soul Speed, elytra, vehicles, granted flight,
 * low poses (swimming), entities being stood on (boats, shulkers).
 *
 * <h3>Slow Falling and Levitation</h3>
 * Both reset the fall distance every tick before travel. Slow Falling caps gravity at 0.01 while falling
 * ({@code getEffectiveGravity}): in liquids "falling" is the velocity at the start of travel; in the air 1.21.1 reads
 * it there too, 1.21.11 and 26.x after the move (collisions applied, before the ladder's 0.2), see
 * {@link Env#slowFallRule}. Levitation replaces gravity in the air only: {@code vy += (0.05 (amp + 1) - vy) 0.2},
 * with vy after the ladder's 0.2; in liquids it does nothing.
 *
 * <h3>Where vanilla is uncertain</h3>
 * Two details change between recent versions and cannot be verified without the client at hand: where the
 * input's 0.98 is applied and the threshold below which velocity is zeroed. They are {@link Variant} values:
 * the engine tries them all, keeps the one that matches, and counts which one wins (/prisma fisica): the
 * server's data tells which one is the real one.
 */
public final class PlayerPhysics {

    private PlayerPhysics() {
    }

    static final double EPS = 1.0E-7;
    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);
    private static final float[] SIN = new float[65536];

    static {
        for (int i = 0; i < SIN.length; i++) {
            SIN[i] = (float) Math.sin(i * Math.PI * 2.0 / 65536.0);
        }
    }

    /** The game's Mth.sin (table-based). */
    static float sin(float v) {
        return SIN[(int) (v * 10430.378F) & 65535];
    }

    static float cos(float v) {
        return SIN[(int) (v * 10430.378F + 16384.0F) & 65535];
    }

    // =====================================================================
    //  state, input, attributes, variants
    // =====================================================================

    /** The client state between one tick and the next. */
    public static final class State {
        public double x;
        public double y;
        public double z;
        public double vx;
        public double vy;
        public double vz;
        public boolean onGround;
        public boolean horizontalCollision;
        public int noJumpDelay;
        public double fallDistance;
        public boolean hasSupport;
        public int supportX;
        public int supportY;
        public int supportZ;
        public boolean onGroundNoBlocks;
        /** 0.12.1 (phase 2): Entity.stuckSpeedMultiplier, the movement of the next tick (0 = none). */
        public double stuckX;
        public double stuckY;
        public double stuckZ;

        public State copy() {
            State s = new State();
            s.x = x;
            s.y = y;
            s.z = z;
            s.vx = vx;
            s.vy = vy;
            s.vz = vz;
            s.onGround = onGround;
            s.horizontalCollision = horizontalCollision;
            s.noJumpDelay = noJumpDelay;
            s.fallDistance = fallDistance;
            s.hasSupport = hasSupport;
            s.supportX = supportX;
            s.supportY = supportY;
            s.supportZ = supportZ;
            s.onGroundNoBlocks = onGroundNoBlocks;
            s.stuckX = stuckX;
            s.stuckY = stuckY;
            s.stuckZ = stuckZ;
            return s;
        }
    }

    /** The keys and the client state in this tick. */
    public static final class Input {
        /** +1 forward (W), -1 backward. */
        public float forward;
        /** +1 left (A), -1 right. */
        public float strafe;
        public boolean jump;
        /** Sneak key pressed right now. */
        public boolean shift;
        public boolean sprinting;
        public boolean usingItem;
        /** Slowdown from the item in use: use_effects.speed_multiplier (1.21.11), 0.2 by default. */
        public float useSpeed = 0.2F;
        public float yaw;
        /** the pitch, for the swimming push toward the look direction (Player.travel). */
        public float pitch;
        /** The jump does not start even though the conditions are met (10-tick delay unknown to the engine). */
        public boolean jumpBlocked;
        /**
         * the strength of a Riptide launch released right before this tick (TridentItem.releaseUsing, from
         * the handleKeybinds of the client tick, before the entity tick): 1.5, 2.25, 3.0 for levels I-III by default;
         * 0 = no launch. See {@link #riptideLaunch}.
         */
        public float riptide;

        public Input copy() {
            Input i = new Input();
            i.forward = forward;
            i.strafe = strafe;
            i.jump = jump;
            i.shift = shift;
            i.sprinting = sprinting;
            i.usingItem = usingItem;
            i.useSpeed = useSpeed;
            i.yaw = yaw;
            i.pitch = pitch;
            i.jumpBlocked = jumpBlocked;
            i.riptide = riptide;
            return i;
        }
    }

    /** Attributes and effects, as the server sees them. */
    public static final class Env {
        /** MOVEMENT_SPEED without the sprint modifier (sprint is x1.3). */
        public double speed = 0.1;
        public double sneakSpeed = 0.3;
        public double jumpStrength = 0.42;
        public double gravity = 0.08;
        public double stepHeight = 0.6;
        public double scale = 1.0;
        /** Jump Boost level (-1 = none). */
        public int jumpBoost = -1;
        /** 0.12.1 (phase 2): Weaving effect (the cobweb slows half as much). */
        public boolean weaving;
        /** 0.12.1 (phase 2): WATER_MOVEMENT_EFFICIENCY (Depth Strider, 1/3 per level). */
        public double waterEfficiency;
        /** 0.12.1 (phase 2): MOVEMENT_EFFICIENCY (brings the block speed factor closer to 1). */
        public double movementEfficiency;
        /** 0.12.1 (phase 2): Dolphin's Grace (water friction 0.96). */
        public boolean dolphinsGrace;
        /** 0.12.1 (phase 2): leather boots (you walk on powder snow: out of model). */
        public boolean leatherBoots;
        /** 0.12.1 (phase 2): Soul Speed on the boots (attributes that change on soul blocks: out of model). */
        public boolean soulSpeed;
        /**
         * 0.12.1 (26.x): the client's protocol. The client moves with ITS version's physics (through ViaVersion
         * it can differ from the server's): 776 = 26.2 brings the friction and air drag attributes and the new
         * bounce. Default: 1.21.11.
         */
        public int protocol = 774;
        /** 0.12.1 (26.2+): the friction_modifier, air_drag_modifier and bounciness attributes. */
        public double frictionModifier = 1.0;
        public double airDragModifier = 1.0;
        public double bounciness;
        /** the Levitation amplifier (0..255), -1 = none. */
        public int levitation = -1;
        /** Slow Falling. */
        public boolean slowFalling;
        /**
         * which vertical velocity tells "falling" for Slow Falling in the air. 0 = by the protocol
         * (1.21.1 and older: at the start of travel; newer: after the move), {@link #FALLING_BEFORE_MOVE} or
         * {@link #FALLING_AFTER_MOVE} to force one (1.21.2-1.21.4 are not verified: the engine tries both).
         */
        public int slowFallRule;
        public static final int FALLING_BEFORE_MOVE = 1;
        public static final int FALLING_AFTER_MOVE = 2;
        /**
         * the lava of the player's world is fast (dimensionType().ultraWarm(), the Nether): a lava current
         * pushes 0.007 per tick instead of 0.0023333. -1 = unknown (a lava current is out of the model), 0 = no,
         * 1 = yes.
         */
        public int fastLava = -1;
        /**
         * a cell a current reads (FlowingFluid.getFlow) that changed after this time
         * (CollisionSnapshot.changedAt) may still be the old one on the client: that current is out of the model.
         * Long.MAX_VALUE = no cell is too recent.
         */
        public long flowChangedAfter = Long.MAX_VALUE;
        /**
         * the bubble columns of the snapshot push (the player's exact engine, which hands a
         * {@link #playerView}). Off: every column stays out of the model as before (boats, other callers).
         * the mounts (HorsePhysics) switch their currents with it too, off for a client whose rules are not known.
         */
        public boolean bubbles;
        /**
         * the player may be flying, or was allowed to lately (allowFlight, flying, creative): a flying
         * player is not pushed by a column (1.21.2+), and whether the client was flying is not known.
         */
        public boolean mayFly;
        /**
         * the 26.x rules that a client which announced 1.21.11 (774) keeps, probably 26.x with
         * ViaFabricPlus, which does not restore them:
         * <ul>
         *   <li>the lava push after the move ({@link #move}) and the lava height read after the move for the
         *   0.4 test, as on 26.1+;</li>
         *   <li>a head hit over slime or a bed (getOnPosLegacy) with a rising velocity stops it, as against
         *   any ceiling (its restitute bounces only a falling velocity); 1.21.11 keeps it.</li>
         * </ul>
         * Only those terms: everything else stays on {@link #protocol}. Set by the exact engine after it saw them match
         * (ExactEngine.VFP26_CONFIRMS), never by a setting.
         */
        public boolean vfp26;
        /**
         * who the forces of the world push ({@link WorldForces}): {@link #PLAYER}, or {@link #MOB} for a
         * ridden horse, pig or strider, whose averaged current is normalized (Entity.updateFluidHeightAndDoFluidPushing
         * leaves only a player's as it is), or {@link #BOAT}: normalized as a mob's, and a column under the air above
         * it does not move a boat on the client (AbstractBoat.onAboveBubbleColumn: the server's bubble time does).
         */
        public int mover = PLAYER;
        public static final int PLAYER = 0;
        public static final int MOB = 1;
        public static final int BOAT = 2;
    }

    /** 1.21 and 1.21.1 (no input packet: the keys are tried, see ExactEngine.keyCandidates). */
    static final int PROTOCOL_1_21_1 = 767;
    /** 0.12.1: 26.1 = protocol 775 (EntityFluidInteraction); 26.2 = 776; 26.3 = 777 (the shelf mushroom). */
    static final int PROTOCOL_26_1 = 775;
    static final int PROTOCOL_26_2 = 776;
    static final int PROTOCOL_26_3 = 777;

    /**
     * the clients whose bubble columns are modeled: 1.21.1 (767, Entity.checkInsideBlocks inside move)
     * and 1.21.11 or newer (774+, the visit of Entity.applyEffectsFromBlocks). 1.21.2-1.21.10 (768-773) are not
     * verified on their own jars: their columns stay out of the model.
     */
    public static boolean bubblesModeled(int protocol) {
        return protocol == PROTOCOL_1_21_1 || protocol >= 774;
    }

    /**
     * the snapshot as the player's exact engine judges it: on a modeled client the columns of known
     * direction become pushing cells ({@link CollisionSnapshot#bubbleView}); otherwise the snapshot as it is.
     */
    public static CollisionSnapshot playerView(CollisionSnapshot w, int protocol) {
        return w != null && bubblesModeled(protocol) ? w.bubbleView() : w;
    }

    /** 0.12.1: the 26.2+ rules (friction and air drag attributes, Entity.restituteMovementAfterCollisions). */
    static boolean rules262(Env env) {
        return env.protocol >= PROTOCOL_26_2;
    }

    /** 0.12.1 (26.2+): LivingEntity.computeModifiedFriction, in float as in the game. */
    static float modifiedFriction(float friction, float modifier) {
        float f = 1.0F - (1.0F - friction) * modifier;
        return f < 0.0F ? 0.0F : Math.min(f, 1.0F);
    }

    /** 0.12.1: the vertical air drag (0.98, or modified by air_drag_modifier from 26.2). */
    static float verticalAirDrag(Env env) {
        return rules262(env) ? modifiedFriction(0.98F, (float) env.airDragModifier) : 0.98F;
    }

    /** The differences between client versions and the uncertain points of the tick (shift, pose). */
    public static final class Variant {
        /** 0: 1.21.5+ (normalized keys, 0.98 and square input in modifyInput); 2: 1.21.2-1.21.4. */
        public final int inputMode;
        /** true: horizontal velocity zeroed below a magnitude of 0.003 (1.21.5+ players); false: axis by axis. */
        public final boolean horizontalZero;
        /** Slowed by sneaking in this tick. */
        public final boolean slow;
        /** Sneaking bounding box (1.5 tall) in this tick. */
        public final boolean crouchBox;
        /**
         * crawling, the SWIMMING pose out of liquids: box 0.6 x 0.6, eyes at 0.4. The slowdown is the
         * sneak one (LocalPlayer.isMovingSlowly) and comes with {@link #slow}.
         */
        public final boolean crawlBox;
        /**
         * the swimming flag of this tick (Entity.updateSwimming, in baseTick): Player.travel pushes the
         * velocity toward the look direction. The box is {@link #crawlBox}'s when the flag was on in the tick before.
         */
        public final boolean swim;

        public Variant(int inputMode, boolean horizontalZero, boolean slow, boolean crouchBox) {
            this(inputMode, horizontalZero, slow, crouchBox, false, false);
        }

        public Variant(int inputMode, boolean horizontalZero, boolean slow, boolean crouchBox, boolean crawlBox) {
            this(inputMode, horizontalZero, slow, crouchBox, crawlBox, false);
        }

        public Variant(int inputMode, boolean horizontalZero, boolean slow, boolean crouchBox, boolean crawlBox,
                       boolean swim) {
            this.inputMode = inputMode;
            this.horizontalZero = horizontalZero;
            this.slow = slow;
            this.crouchBox = crouchBox;
            this.crawlBox = crawlBox;
            this.swim = swim;
        }

        public String label() {
            return "in" + inputMode + (horizontalZero ? "h" : "a") + (slow ? "s" : "") + (crouchBox ? "c" : "")
                    + (crawlBox ? "k" : "") + (swim ? "n" : "");
        }
    }

    /** The result of a tick. */
    public static final class Result {
        public final State after;
        /** The tick's displacement (what ends up in the position packet). */
        public final double dx;
        public final double dy;
        public final double dz;
        /** Non-null: the tick touched something the engine cannot redo. */
        public final String outOfModel;
        /** The horizontal friction applied at the tick end (to realign the velocity). */
        public final float drag;
        /** 0.12.1 (phase 2): the vertical one (0.98 in air, 0.8 in water, 0.5 in deep lava). */
        public final double dragY;
        /** 0.12.1 (phase 2): the tick passed through a liquid (for statistics and realignments). */
        public final boolean fluid;
        /**
         * 0.12.1 (phase 2): how much the tick-end velocity depends on the starting one, axis by axis (for
         * realignment: velocity += offset x factor). Usually the friction; 0 where the game rewrites it anyway:
         * the ladder (0.2), exiting water (0.3), sliding on honey, the tick after a cobweb, the ladder's 0.15
         * cap. Previously the realignment added the offset there too: while climbing a ladder an offset of
         * 0.2 became an up/down seesaw that decayed by only 2% per tick.
         */
        public final double alignX;
        public final double alignY;
        public final double alignZ;
        /**
         * 0.12.1 (phase 2): the tick passed through water, lava, a ladder, cobweb, bush, snow, honey, slime,
         * bed or soul blocks. If it matches, the old engine's checks (which read the world one tick late there)
         * stay silent.
         */
        public final boolean special;
        /**
         * Slow Falling in the air makes gravity depend on the sign of the velocity (0.01 falling, the
         * normal one rising), which the linear realignment does not see. The "falling" flag the tick used, and how
         * much the tick-end vertical velocity would change with the other flag (0 = it does not matter).
         */
        public final boolean slowFallFalling;
        public final double slowFallFlip;
        /**
         * the tick left the model in the bubble column code (a cell above the column outside the snapshot,
         * an edge, a long step...), or anywhere after a column already pushed in the tick. The pushes depend on the box
         * and on the cells it visits, so another candidate of the same tick (the other pose above all) that stays in
         * the model may end in the same place with another velocity: the engine does not judge the tick (ExactEngine).
         * After a push: on 1.21.1 the column pushes inside the move, then jumpOutOfFluid at the pool's rim reads the
         * cells above the box; rising at 0.7 a tick that read left the snapshot for the candidate with the right keys,
         * one with another key that met no wall stayed in (0.0145 off) and its velocity, without the 0.3 of the hop
         * out, was 0.355 off in the next tick.
         */
        public final boolean bubbleOut;
        /**
         * a bubble column pushed in the tick. The pushes depend on the box (the cells it visits), so only
         * then ExactEngine keeps the other box's candidate that ends in the same place with another velocity.
         */
        public final boolean bubbled;
        /**
         * on the 1.21.11 rules the head hit a ceiling over slime or a bed (not holding shift) with a rising
         * velocity, the one tick where the rule of {@link Env#vfp26} changes the velocity the next tick starts from.
         */
        public final boolean bounceCeiling;

        Result(State after, double dx, double dy, double dz, String outOfModel, float drag, double dragY,
               boolean fluid, Trace align) {
            this.after = after;
            this.dx = dx;
            this.dy = dy;
            this.dz = dz;
            this.outOfModel = outOfModel;
            this.drag = drag;
            this.dragY = dragY;
            this.fluid = fluid;
            this.alignX = align.x;
            this.alignY = align.y;
            this.alignZ = align.z;
            this.special = align.special;
            this.slowFallFalling = align.fallingUsed;
            this.slowFallFlip = align.fallFlip;
            this.bubbleOut = align.bubbleOut;
            this.bubbled = align.bubbled;
            this.bounceCeiling = align.bounceCeiling;
        }
    }

    /** Outside the snapshot or in a cell the engine cannot redo yet. */
    static final class OutOfModel extends RuntimeException {
        /** met by the bubble column code (see {@link Result#bubbleOut}). */
        final boolean bubble;

        OutOfModel(String reason) {
            this(reason, false);
        }

        OutOfModel(String reason, boolean bubble) {
            super(reason, null, false, false);
            this.bubble = bubble;
        }
    }

    /** 0.12.1 (phase 2): the liquids at tick start (Entity.baseTick). */
    static final class Fluids {
        boolean water;
        boolean lava;
        double waterHeight;
        double lavaHeight;
    }

    /**
     * 0.12.1 (phase 2): what happened in the tick besides the position: how much the final velocity
     * depends on the starting one (x, y, z: see Result.alignX) and whether it passed through a special
     * block or liquid.
     */
    static final class Trace {
        double x = 1.0;
        double y = 1.0;
        double z = 1.0;
        boolean special;
        /** see {@link Result#slowFallFalling} and {@link Result#slowFallFlip}. */
        boolean fallingUsed;
        double fallFlip;
        /** see {@link Result#bubbleOut}. */
        boolean bubbleOut;
        /** see {@link Result#bubbled}. */
        boolean bubbled;
        /** see {@link Result#bounceCeiling}. */
        boolean bounceCeiling;
    }

    /** 0.12.1 (phase 2): the Entity.move displacement, for the blocks passed through (checkInsideBlocks). */
    static final class Move {
        final double fromX;
        final double fromY;
        final double fromZ;
        final double toX;
        final double toY;
        final double toZ;
        /** The requested displacement (after cobweb and edge): decides the order of the axes. */
        final double askX;
        final double askZ;
        /** Entity.move recorded it (addMovementThisTick). */
        final boolean recorded;
        /** 0.12.1 (phase 2): stuck since the previous tick: the velocity was zeroed. */
        boolean stuckReset;
        /** 0.12.1 (phase 2): the block speed factor applied at the end. */
        float speedFactor = 1.0F;
        /** 0.12.1 (phase 2): slime or a bed made it bounce. */
        boolean bounced;
        /** see {@link Result#bounceCeiling}. */
        boolean bounceCeiling;
        /** a current pushed after the move (LivingEntity.checkFallDamage). */
        boolean pushed;
        /** a bubble column pushed inside the move; {@link #bubbleCut}: its cap bit. */
        boolean bubbled;
        boolean bubbleCut;
        /** the vertical was cut by a collision (Entity.verticalCollision). */
        boolean vertical;

        Move(double fromX, double fromY, double fromZ, double toX, double toY, double toZ, double askX, double askZ,
             boolean recorded) {
            this.fromX = fromX;
            this.fromY = fromY;
            this.fromZ = fromZ;
            this.toX = toX;
            this.toY = toY;
            this.toZ = toZ;
            this.askX = askX;
            this.askZ = askZ;
            this.recorded = recorded;
        }
    }

    // =====================================================================
    //  the tick
    // =====================================================================

    public static Result tick(State start, Input in, Env env, Variant v, CollisionSnapshot w) {
        State s = start.copy();
        double startX = s.x;
        double startY = s.y;
        double startZ = s.z;
        boolean wet = false;
        // 0.12.1 (phase 2): how much the final velocity depends on the starting one (see Result.alignX)
        Trace k = new Trace();
        try {
            // floats as in EntityDimensions (0.6F = 0.60000002): the box edge of the game, to the last bit. With 0.6 the
            // edge was 1.2e-8 off, inside the 1e-7 tolerance of the collisions: pressed against a wall, a step up onto
            // the slab beside it seemed to gain that much, and the engine took a step the client did not
            double width = 0.6F * (float) env.scale;
            double height = (v.crawlBox ? 0.6F : v.crouchBox ? 1.5F : 1.8F) * (float) env.scale;
            float eye = (v.crawlBox ? 0.4F : v.crouchBox ? 1.27F : 1.62F) * (float) env.scale;
            double jumpThreshold = eye < 0.4F ? 0.0 : 0.4;

            if (in.riptide > 0.0F) {
                // the launch comes before the entity tick, so baseTick already sees where the step took the box
                riptideLaunch(s, in, env, width, height, w, k);
            }

            // ---- Entity.baseTick: liquids, at tick start (valid for the whole tick) ----
            // the currents are in the model: water, then lava, push the velocity here (see push)
            Fluids fl = fluids(s, width, height, w, env.protocol, true);
            if (fl.water) {
                WorldForces.push(s, width, height, w, env, true);
            }
            if (fl.lava) {
                WorldForces.push(s, width, height, w, env, false);
            }
            wet = fl.water || fl.lava;
            k.special |= wet;
            if (v.crawlBox && fl.lava) {
                // the low pose in lava is not modeled (only water was compared with the client)
                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("posa bassa nella lava", "low pose in lava"));
            }
            if (v.swim && !fl.water) {
                // updateSwimming keeps the flag only in water (the engine does not try it elsewhere)
                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("nuoto fuori dall'acqua", "swimming out of water"));
            }
            if (fl.water) {
                s.fallDistance = 0.0;
            }
            // ---- LocalPlayer.aiStep: shift in water sinks ----
            if (fl.water && in.shift) {
                s.vy += (double) -0.04F;
            }

            // ---- LivingEntity.aiStep ----
            if (s.noJumpDelay > 0) {
                s.noJumpDelay--;
            }
            if (v.horizontalZero) {
                if (s.vx * s.vx + s.vz * s.vz < 9.0E-6) {
                    s.vx = 0.0;
                    s.vz = 0.0;
                }
            } else {
                if (Math.abs(s.vx) < 0.003) {
                    s.vx = 0.0;
                }
                if (Math.abs(s.vz) < 0.003) {
                    s.vz = 0.0;
                }
            }
            if (Math.abs(s.vy) < 0.003) {
                s.vy = 0.0;
            }
            if (in.jump) {
                // jumping in liquids: inside (over 0.4) it is a 0.04 push, on a shallow bottom a real jump
                double depth = fl.lava ? fl.lavaHeight : fl.waterHeight;
                boolean inWater = fl.water && depth > 0.0;
                if (!inWater || s.onGround && depth <= jumpThreshold) {
                    if (!fl.lava || s.onGround && depth <= jumpThreshold) {
                        if ((s.onGround || inWater && depth <= jumpThreshold) && s.noJumpDelay == 0 && !in.jumpBlocked) {
                            k.special |= jumpFactor(s, w) != 1.0F;
                            jumpFromGround(s, in, env, w);
                            s.noJumpDelay = 10;
                        }
                    } else {
                        s.vy += (double) 0.04F;
                    }
                } else {
                    s.vy += (double) 0.04F;
                }
            } else {
                s.noJumpDelay = 0;
            }
            float[] xz = input(in, env, v);
            if (v.swim) {
                // Player.travel while swimming, before LivingEntity.travel: the vertical velocity moves toward
                // the look direction, unless looking up without jump and the block 0.9 above the feet has no liquid
                double look = -(double) lookSin(in.pitch, env.protocol);
                double rate = look < -0.2 ? 0.085 : 0.06;
                if (look <= 0.0 || in.jump || cell(w, CollisionSnapshot.floor(s.x), CollisionSnapshot.floor(s.y + 1.0 - 0.1),
                        CollisionSnapshot.floor(s.z)).fluid != CellInfo.NO_FLUID) {
                    s.vy += (look - s.vy) * rate;
                    k.y *= 1.0 - rate;
                }
            }
            // aiStep, just before travel: either effect resets the fall distance, every tick
            if (env.slowFalling || env.levitation >= 0) {
                s.fallDistance = 0.0;
            }
            // the velocity at the start of travel (1.21.1 tests Slow Falling on it, liquids always do)
            boolean fallingAtStart = s.vy <= 0.0;

            // ---- LivingEntity.travel ----
            float drag;
            double dragY;
            Move mv;
            if (wet) {
                // travelInFluid
                boolean falling = fallingAtStart;
                double oldY = s.y;
                double gravity = effectiveGravity(env, falling);
                if (fl.water) {
                    float slow = in.sprinting ? 0.9F : 0.8F;
                    float speed = 0.02F;
                    float walker = (float) env.waterEfficiency;
                    if (!s.onGround) {
                        walker *= 0.5F;
                    }
                    if (walker > 0.0F) {
                        slow += (0.54600006F - slow) * walker;
                        speed += ((float) (env.speed * (in.sprinting ? 1.3 : 1.0)) - speed) * walker;
                    }
                    if (env.dolphinsGrace) {
                        slow = 0.96F;
                    }
                    moveRelative(s, speed, xz[0], xz[1], in.yaw);
                    mv = move(s, in, env, width, height, w);
                    afterMove(k, mv);
                    if (s.horizontalCollision && onClimbable(s, w)) {
                        s.vy = 0.2;
                        k.y = 0.0;
                    }
                    s.vx *= (double) slow;
                    s.vy *= (double) 0.8F;
                    s.vz *= (double) slow;
                    fluidFalling(s, gravity, falling, in.sprinting);
                    drag = slow;
                    dragY = (double) 0.8F;
                    k.x *= (double) slow;
                    k.y *= dragY;
                    k.z *= (double) slow;
                } else {
                    moveRelative(s, 0.02F, xz[0], xz[1], in.yaw);
                    // out of the water at tick start: the currents push again after the move
                    mv = move(s, in, env, width, height, w, true);
                    afterMove(k, mv);
                    // 26.1: LivingEntity.checkFallDamage (inside move, when not in water) refreshes the whole fluid
                    // interaction: the shallow lava test reads the height AFTER the move (1.21.11: the tick-start one)
                    // the 26.1 read (after the move, depth in double) also for a 774 client on 26.1 fluid
                    // rules (Env.vfp26)
                    double lavaHeight = env.protocol >= PROTOCOL_26_1 || env.vfp26
                            ? fluids(s, width, height, w, Math.max(env.protocol, PROTOCOL_26_1), true).lavaHeight
                            : fl.lavaHeight;
                    if (lavaHeight <= jumpThreshold) {
                        s.vx *= 0.5;
                        s.vy *= (double) 0.8F;
                        s.vz *= 0.5;
                        fluidFalling(s, gravity, falling, in.sprinting);
                        dragY = (double) 0.8F;
                    } else {
                        s.vx *= 0.5;
                        s.vy *= 0.5;
                        s.vz *= 0.5;
                        dragY = 0.5;
                    }
                    if (gravity != 0.0) {
                        s.vy += -gravity / 4.0;
                    }
                    drag = 0.5F;
                    k.x *= 0.5;
                    k.y *= dragY;
                    k.z *= 0.5;
                }
                // jumpOutOfFluid: against an edge, if 0.6 higher is free (no blocks or liquids), 0.3
                if (s.horizontalCollision && isFree(s, s.vx, s.vy + (double) 0.6F - s.y + oldY, s.vz, width, height, w,
                        in.shift, env.protocol)) {
                    s.vy = (double) 0.3F;
                    k.y = 0.0;
                }
            } else {
                // travelInAir
                float friction = s.onGround ? cellBelow(s, w).friction : 1.0F;
                boolean r262 = rules262(env);
                if (r262 && s.onGround) {
                    friction = modifiedFriction(friction, (float) env.frictionModifier);
                }
                float f1 = friction * (r262 ? modifiedFriction(0.91F, (float) env.airDragModifier) : 0.91F);
                float base = (float) (env.speed * (in.sprinting ? 1.3 : 1.0));
                // 26.2: getFrictionInfluencedSpeed boosts only above friction 0.6 (a 0.6F block is 0.60000002: boosted)
                float speed = s.onGround
                        ? (r262 && !((double) friction > 0.6D) ? base : base * (0.21600002F / (friction * friction * friction)))
                        : (in.sprinting ? 0.025999999F : 0.02F);
                moveRelative(s, speed, xz[0], xz[1], in.yaw);
                if (onClimbable(s, w)) {
                    // handleOnClimbable (with the cap the velocity no longer depends on the previous one)
                    k.special = true;
                    s.fallDistance = 0.0;
                    if (Math.abs(s.vx) > (double) 0.15F) {
                        k.x = 0.0;
                    }
                    if (Math.abs(s.vz) > (double) 0.15F) {
                        k.z = 0.0;
                    }
                    if (s.vy < (double) -0.15F) {
                        k.y = 0.0;
                    }
                    s.vx = clamp(s.vx, (double) -0.15F, (double) 0.15F);
                    s.vz = clamp(s.vz, (double) -0.15F, (double) 0.15F);
                    s.vy = Math.max(s.vy, (double) -0.15F);
                    if (s.vy < 0.0 && in.shift && !cell(w, CollisionSnapshot.floor(s.x), CollisionSnapshot.floor(s.y),
                            CollisionSnapshot.floor(s.z)).has(CellInfo.SCAFFOLDING)) {
                        // isSuppressingSlidingDownLadder, but not with the feet in scaffolding (getInBlockState):
                        // there shift goes down
                        s.vy = 0.0;
                        k.y = 0.0;
                    }
                }
                // out of the water at tick start: the currents push again after the move
                mv = move(s, in, env, width, height, w, true);
                afterMove(k, mv);
                // 1.21.11 reads the entity's velocity here (collisions applied) for Slow Falling
                boolean fallingAfterMove = s.vy <= 0.0;
                if ((s.horizontalCollision || in.jump) && onClimbable(s, w)) {
                    s.vy = 0.2;
                    k.y = 0.0;
                    k.special = true;
                }
                double d0;
                if (env.levitation >= 0) {
                    // Levitation replaces gravity (on the velocity after the ladder's 0.2)
                    d0 = s.vy + (0.05 * (double) (env.levitation + 1) - s.vy) * 0.2;
                    k.y *= 0.8;
                } else {
                    boolean falling = fallingBeforeMove(env) ? fallingAtStart : fallingAfterMove;
                    d0 = s.vy - effectiveGravity(env, falling);
                    k.fallingUsed = falling;
                    k.fallFlip = effectiveGravity(env, falling) - effectiveGravity(env, !falling);
                }
                float vDrag = verticalAirDrag(env);
                s.vx = s.vx * (double) f1;
                s.vy = d0 * (double) vDrag;
                s.vz = s.vz * (double) f1;
                drag = f1;
                dragY = (double) vDrag;
                k.x *= (double) f1;
                k.y *= dragY;
                k.z *= (double) f1;
                k.fallFlip *= dragY;
            }

            // ---- LivingEntity.aiStep: applyEffectsFromBlocks (after travel) ----
            effects(s, in, env, mv, width, height, w, k);
            return new Result(s, s.x - startX, s.y - startY, s.z - startZ, null, drag, dragY, wet, k);
        } catch (OutOfModel out) {
            Trace fallback = new Trace();
            fallback.x = 0.91F;
            fallback.y = 0.98F;
            fallback.z = 0.91F;
            // or left after a column pushed in the tick (see Result.bubbleOut)
            fallback.bubbleOut = out.bubble || k.bubbled;
            return new Result(s, s.x - startX, s.y - startY, s.z - startZ, out.getMessage(), 0.91F, (double) 0.98F, wet,
                    fallback);
        }
    }

    /**
     * TridentItem.releaseUsing with Riptide, on the client right before the entity tick (handleKeybinds).
     * The push toward the look direction, in float as the game: (-sin(yaw) cos(pitch), -sin(pitch), cos(yaw)
     * cos(pitch)), each times f / length, added to the velocity (Entity.push); then, on the ground,
     * Entity.move(SELF, (0, 1.1999999F, 0)). 1.21.11 and newer take Mth.sin and Mth.cos of a double (the float radians
     * widened), 1.21.1 the float table ({@link #lookSin}, {@link #lookCos}). The step leaves the model where what the
     * game does there is not replayed: a trap still pending from the tick before (Entity.move would eat the push), a
     * block in the hull of the step that traps or makes slide, a bubble column, lava, a shape that depends on who
     * touches it, an unknown cell (the 1.21.1 checkInsideBlocks in the move, the 1.21.11 visit of the movements of the
     * tick), a current the fall step would push (LivingEntity.checkFallDamage, which depends on wasTouchingWater, not
     * known before baseTick), a 26.2+ bounciness against a ceiling. 1.21.2-1.21.10 (768-773) are not verified on their
     * own jars: out of the model, as their bubble columns.
     */
    static void riptideLaunch(State s, Input in, Env env, double width, double height, CollisionSnapshot w, Trace k) {
        if (!bubblesModeled(env.protocol)) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("lancio Riptide su un client non verificato",
                    "Riptide launch on an unverified client"));
        }
        float x = -lookSin(in.yaw, env.protocol) * lookCos(in.pitch, env.protocol);
        float y = -lookSin(in.pitch, env.protocol);
        float z = lookCos(in.yaw, env.protocol) * lookCos(in.pitch, env.protocol);
        float len = (float) Math.sqrt((double) (x * x + y * y + z * z));
        float f = in.riptide;
        x = x * (f / len);
        y = y * (f / len);
        z = z * (f / len);
        s.vx += (double) x;
        s.vy += (double) y;
        s.vz += (double) z;
        k.special = true;
        if (!s.onGround) {
            return;
        }
        if (s.stuckX * s.stuckX + s.stuckY * s.stuckY + s.stuckZ * s.stuckZ > 1.0E-7) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("lancio Riptide da incastrato", "Riptide launch while stuck"));
        }
        // the bytecode of 1.21.1, 1.21.11 and 26.3: ldc 1.1999999F, then the double 1.1999999284744263 (not 1.2F)
        double up = 1.1999999284744263;
        double half = width / 2.0;
        int x0 = CollisionSnapshot.floor(s.x - half);
        int x1 = CollisionSnapshot.floor(s.x + half);
        int y0 = CollisionSnapshot.floor(s.y);
        int y1 = CollisionSnapshot.floor(s.y + up + height);
        int z0 = CollisionSnapshot.floor(s.z - half);
        int z1 = CollisionSnapshot.floor(s.z + half);
        for (int cx = x0; cx <= x1; cx++) {
            for (int cy = y0; cy <= y1; cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    CellInfo c = cell(w, cx, cy, cz);
                    if (c.stuck != 0 || c.has(CellInfo.HONEY) || c.has(CellInfo.COMPLEX) || c.has(CellInfo.BUBBLE)
                            || c.has(CellInfo.BUBBLE_UP) || c.has(CellInfo.BUBBLE_DOWN)
                            || c.fluid == CellInfo.LAVA_FLUID) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("blocco speciale nel passo del lancio Riptide",
                                "special block in the Riptide launch step"));
                    }
                }
            }
        }
        Move mv = move(s, in, env, width, height, w, false, 0.0, up, 0.0);
        if (mv.vertical && rules262(env) && env.bounciness != 0.0) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("lancio Riptide contro un soffitto con rimbalzo",
                    "Riptide launch into a ceiling with bounciness"));
        }
        State copy = s.copy();
        boolean touched = WorldForces.push(copy, width, height, w, env, true);
        if (env.protocol >= PROTOCOL_26_1) {
            touched |= WorldForces.push(copy, width, height, w, env, false);
        }
        if (touched && (copy.vx != s.vx || copy.vy != s.vy || copy.vz != s.vz)) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("corrente nel passo del lancio Riptide",
                    "current in the Riptide launch step"));
        }
        afterMove(k, mv);
    }

    /** The factors after Entity.move: the cobweb zeroes the velocity, the block multiplies it horizontally. */
    static void afterMove(Trace k, Move mv) {
        k.special |= mv.stuckReset || mv.bounced || mv.speedFactor != 1.0F || mv.pushed || mv.bubbled;
        k.bubbled |= mv.bubbled;
        k.bounceCeiling |= mv.bounceCeiling;
        if (mv.bubbleCut) {
            // a column's cap set the vertical velocity, which no longer follows the previous one
            k.y = 0.0;
        }
        if (mv.stuckReset) {
            k.x = 0.0;
            k.y = 0.0;
            k.z = 0.0;
        }
        k.x *= (double) mv.speedFactor;
        k.z *= (double) mv.speedFactor;
    }

    /** LivingEntity.getEffectiveGravity: Slow Falling caps gravity at 0.01 while falling. */
    static double effectiveGravity(Env env, boolean falling) {
        return falling && env.slowFalling ? Math.min(env.gravity, 0.01) : env.gravity;
    }

    /** see {@link Env#slowFallRule}. */
    static boolean fallingBeforeMove(Env env) {
        return env.slowFallRule == 0 ? env.protocol <= PROTOCOL_1_21_1 : env.slowFallRule == Env.FALLING_BEFORE_MOVE;
    }

    private static double clamp(double value, double min, double max) {
        return value < min ? min : Math.min(value, max);
    }

    /** getFluidFallingAdjustedMovement: in water and shallow lava gravity is /16 (with the "stop" at -0.003). */
    static void fluidFalling(State s, double gravity, boolean falling, boolean sprinting) {
        if (gravity != 0.0 && !sprinting) {
            if (falling && Math.abs(s.vy - 0.005) >= 0.003 && Math.abs(s.vy - gravity / 16.0) < 0.003) {
                s.vy = -0.003;
            } else {
                s.vy = s.vy - gravity / 16.0;
            }
        }
    }

    /** jumpFromGround: jump power (attribute x block factor + Jump Boost), sprint bonus. */
    private static void jumpFromGround(State s, Input in, Env env, CollisionSnapshot w) {
        float power = (float) env.jumpStrength * jumpFactor(s, w)
                + (env.jumpBoost >= 0 ? 0.1F * (env.jumpBoost + 1.0F) : 0.0F);
        if (!(power <= 1.0E-5F)) {
            s.vy = Math.max((double) power, s.vy);
            if (in.sprinting) {
                float f1 = in.yaw * DEG_TO_RAD;
                s.vx += (double) (-sin(f1)) * 0.2;
                s.vz += (double) cos(f1) * 0.2;
            }
        }
    }

    /** The tick input after the reductions: {xxa, zza}. */
    static float[] input(Input in, Env env, Variant v) {
        float x = in.strafe;
        float y = in.forward;
        if (v.inputMode == 2) {
            // 1.21.2 - 1.21.4: item and sneaking on the impulses, then x0.98 in LivingEntity.aiStep
            if (in.usingItem) {
                x *= 0.2F;
                y *= 0.2F;
            }
            if (v.slow) {
                float f = (float) env.sneakSpeed;
                x *= f;
                y *= f;
            }
            return new float[]{x * 0.98F, y * 0.98F};
        }
        // KeyboardInput.tick (1.21.5+): new Vec2(left, forward).normalized(). Without it, sneaking diagonally or
        // with an item in use, the square input would give 41% more (and would cover those who do not normalize).
        float keys = (float) Math.sqrt(x * x + y * y);
        if (keys < 1.0E-4F) {
            return new float[]{0.0F, 0.0F};
        }
        x = x / keys;
        y = y / keys;
        // LocalPlayer.modifyInput
        x *= 0.98F;
        y *= 0.98F;
        if (in.usingItem) {
            x *= in.useSpeed;
            y *= in.useSpeed;
        }
        if (v.slow) {
            float f = (float) env.sneakSpeed;
            x *= f;
            y *= f;
        }
        // modifyInputSpeedForSquareMovement (1.21.5)
        float len = (float) Math.sqrt(x * x + y * y);
        if (len > 0.0F) {
            float inv = 1.0F / len;
            float nx = x * inv;
            float ny = y * inv;
            float ax = Math.abs(nx);
            float ay = Math.abs(ny);
            float r = ay > ax ? ax / ay : ay / ax;
            float dist = (float) Math.sqrt(1.0F + r * r);
            float f2 = Math.min(len * dist, 1.0F);
            x = nx * f2;
            y = ny * f2;
        }
        return new float[]{x, y};
    }

    /** Entity.moveRelative / getInputVector. */
    static void moveRelative(State s, float speed, float xxa, float zza, float yaw) {
        double rx = xxa;
        double rz = zza;
        double d0 = rx * rx + rz * rz;
        if (d0 < 1.0E-7) {
            return;
        }
        if (d0 > 1.0) {
            double len = Math.sqrt(d0);
            if (len < 1.0E-5F) {
                return;
            }
            rx /= len;
            rz /= len;
        }
        rx *= speed;
        rz *= speed;
        float f = sin(yaw * DEG_TO_RAD);
        float f1 = cos(yaw * DEG_TO_RAD);
        s.vx += rx * (double) f1 - rz * (double) f;
        s.vz += rz * (double) f1 + rx * (double) f;
    }

    // =====================================================================
    //  0.12.1 (phase 2): liquids
    // =====================================================================

    /**
     * Entity.updateFluidHeightAndDoFluidPushing for water and lava: the bounding box shrunk by 0.001
     * touches a liquid below its surface; how deep it is above the feet. With a current (non-null getFlow)
     * the push is not in the model: the tick is not judged.
     * 0.12.1 (26.1, EntityFluidInteraction): the surface is computed in double ((double) y + height, not the float
     * sum) and the depth is measured from the real bottom of the box (1.21.11: from the bottom shrunk by 0.001,
     * so every depth is 1 mm larger); the cells counted are the same.
     */
    static Fluids fluids(State s, double width, double height, CollisionSnapshot w, int protocol) {
        return fluids(s, width, height, w, protocol, false);
    }

    /**
     * {@code currents}: a current is not out of the model (the player's tick pushes it, see
     * {@link WorldForces#push}); a bubble column still is.
     */
    static Fluids fluids(State s, double width, double height, CollisionSnapshot w, int protocol, boolean currents) {
        boolean v261 = protocol >= PROTOCOL_26_1;
        Fluids out = new Fluids();
        double[] b = box(s.x, s.y, s.z, width, height);
        double minY = b[1] + 0.001;
        int x0 = CollisionSnapshot.floor(b[0] + 0.001);
        int x1 = ceil(b[3] - 0.001);
        int y0 = CollisionSnapshot.floor(minY);
        int y1 = ceil(b[4] - 0.001);
        int z0 = CollisionSnapshot.floor(b[2] + 0.001);
        int z1 = ceil(b[5] - 0.001);
        for (int x = x0; x < x1; x++) {
            for (int y = y0; y < y1; y++) {
                for (int z = z0; z < z1; z++) {
                    CellInfo c = cell(w, x, y, z);
                    if (c.fluid == CellInfo.NO_FLUID) {
                        continue;
                    }
                    if (c.has(CellInfo.BUBBLE)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column"));
                    }
                    float h = fluidHeight(w, x, y, z, c);
                    double top = v261 ? (double) y + (double) h : (double) ((float) y + h);
                    double base = v261 ? b[1] : minY;
                    if (top >= minY) {
                        if (!currents && flowing(w, x, y, z, c)) {
                            throw new OutOfModel(c.fluid == CellInfo.WATER_FLUID ? dev.prisma.ac.gui.Lang.t("corrente d'acqua", "water current") : dev.prisma.ac.gui.Lang.t("corrente di lava", "lava current"));
                        }
                        if (c.fluid == CellInfo.WATER_FLUID) {
                            out.water = true;
                            out.waterHeight = Math.max(top - base, out.waterHeight);
                        } else {
                            out.lava = true;
                            out.lavaHeight = Math.max(top - base, out.lavaHeight);
                        }
                    }
                }
            }
        }
        return out;
    }

    /** FlowingFluid.getHeight: 1 with the same liquid above, otherwise amount / 9. */
    static float fluidHeight(CollisionSnapshot w, int x, int y, int z, CellInfo c) {
        return cell(w, x, y + 1, z).fluid == c.fluid ? 1.0F : c.ownHeight();
    }

    /**
     * Is FlowingFluid.getFlow non-zero? A neighbor with the same liquid lower (or higher), an empty
     * non-solid neighbor with liquid below it, a falling liquid: there is a current.
     */
    static boolean flowing(CollisionSnapshot w, int x, int y, int z, CellInfo c) {
        if (c.fluidFalling) {
            return true;
        }
        float own = c.ownHeight();
        int[][] dirs = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};
        for (int[] d : dirs) {
            CellInfo n = cell(w, x + d[0], y, z + d[1]);
            if (!affectsFlow(n, c)) {
                continue;
            }
            float nh = n.fluid == c.fluid ? n.ownHeight() : 0.0F;
            float distance = 0.0F;
            if (nh == 0.0F) {
                if (!n.fullCube) {
                    CellInfo below = cell(w, x + d[0], y - 1, z + d[1]);
                    if (affectsFlow(below, c)) {
                        float bh = below.fluid == c.fluid ? below.ownHeight() : 0.0F;
                        if (bh > 0.0F) {
                            if (n.solid()) {
                                // blocksMotion of a non-full block (slabs, fences): unknown
                                throw new OutOfModel(dev.prisma.ac.gui.Lang.t("liquido accanto a un blocco non pieno", "liquid next to a non-full block"));
                            }
                            distance = own - (bh - 0.8888889F);
                        }
                    }
                }
            } else if (nh > 0.0F) {
                distance = own - nh;
            }
            if (distance != 0.0F) {
                return true;
            }
        }
        return false;
    }

    /** FlowingFluid.affectsFlow: a neighbor with no liquid or with the same one. */
    static boolean affectsFlow(CellInfo n, CellInfo c) {
        return n.fluid == CellInfo.NO_FLUID || n.fluid == c.fluid;
    }

    /** Entity.isFree: the moved bounding box touches no blocks or liquids (containsAnyLiquid). */
    /**
     * Entity.isFree: no collision and no liquid. 0.12.1 (26.3): LevelReader.containsAnyLiquid scans up to floor(max)
     * inclusive (before: up to ceil(max) - 1), so a box face exactly on a block edge (pressed against a wall) also
     * checks the next cell. Scaffolding as the player sees it (the feet at s.y, holding shift or not).
     */
    static boolean isFree(State s, double dx, double dy, double dz, double width, double height,
                          CollisionSnapshot w, boolean shift, int protocol) {
        double[] b = moved(box(s.x, s.y, s.z, width, height), dx, dy, dz);
        // Level.noCollision joins the shapes (Shapes.joinIsNotEmpty): IndirectMerger merges coordinates
        // closer than 1.0E-7, so an overlap thinner than that is no collision. The float half width (0.3F) of a box
        // pressed against a wall overlaps it by about 1.2E-8 when the reported position is the double one
        double e = 1.0E-7;
        if (anyIntersects(new double[]{b[0] + e, b[1] + e, b[2] + e, b[3] - e, b[4] - e, b[5] - e}, w, s.y, shift)) {
            return false;
        }
        boolean v263 = protocol >= PROTOCOL_26_3;
        int x1 = v263 ? CollisionSnapshot.floor(b[3]) + 1 : ceil(b[3]);
        int y1 = v263 ? CollisionSnapshot.floor(b[4]) + 1 : ceil(b[4]);
        int z1 = v263 ? CollisionSnapshot.floor(b[5]) + 1 : ceil(b[5]);
        for (int x = CollisionSnapshot.floor(b[0]); x < x1; x++) {
            for (int y = CollisionSnapshot.floor(b[1]); y < y1; y++) {
                for (int z = CollisionSnapshot.floor(b[2]); z < z1; z++) {
                    if (cell(w, x, y, z).fluid != CellInfo.NO_FLUID) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static int ceil(double v) {
        int i = (int) v;
        return v > i ? i + 1 : i;
    }

    // =====================================================================
    //  0.12.1 (phase 2): ladders, blocks passed through (cobwebs, bushes, snow, honey), slime
    // =====================================================================

    /** LivingEntity.onClimbable: the block at the feet is a ladder, a vine or scaffolding. */
    static boolean onClimbable(State s, CollisionSnapshot w) {
        int fx = CollisionSnapshot.floor(s.x);
        int fy = CollisionSnapshot.floor(s.y);
        int fz = CollisionSnapshot.floor(s.z);
        CellInfo feet = cell(w, fx, fy, fz);
        if (feet.has(CellInfo.CLIMBABLE)) {
            if (feet.has(CellInfo.COMPLEX) && !feet.has(CellInfo.SCAFFOLDING)) {
                // scaffolding whose state is not known
                throw new OutOfModel("impalcatura");
            }
            return true;
        }
        if (feet.has(CellInfo.OPEN_TRAPDOOR) && cell(w, fx, fy - 1, fz).has(CellInfo.LADDER)) {
            // trapdoorUsableAsLadder depends on the direction of the two: unknown
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("botola sopra una scala", "trapdoor above a ladder"));
        }
        return false;
    }

    /**
     * applyEffectsFromBlocks: slime under the feet (stepOn), then the blocks crossed by the bounding box along
     * the movement (checkInsideBlocks): cobwebs, bushes and powder snow trap for the next movement, honey
     * makes whoever falls beside it slide.
     */
    static void effects(State s, Input in, Env env, Move mv, double width, double height,
                        CollisionSnapshot w, Trace k) {
        if (s.onGround) {
            CellInfo on = onPosLegacyCell(s, w);
            if (on.name.equals("SLIME_BLOCK") && !in.shift) {
                // SlimeBlock.stepOn
                double ay = Math.abs(s.vy);
                if (ay < 0.1) {
                    double scale = 0.4 + ay * 0.2;
                    s.vx *= scale;
                    s.vz *= scale;
                    k.x *= scale;
                    k.z *= scale;
                    k.special = true;
                }
            }
        }
        int stuck = 0;
        boolean slid = false;
        int feetX = CollisionSnapshot.floor(s.x);
        int feetY = CollisionSnapshot.floor(s.y);
        int feetZ = CollisionSnapshot.floor(s.z);
        for (long key : sweptCells(mv, s, width, height)) {
            int x = (int) (key >> 42);
            int y = (int) (key << 22 >> 43);
            int z = (int) (key << 43 >> 43);
            CellInfo c = cell(w, x, y, z);
            if (c.stuck != 0) {
                if (c.stuck == CellInfo.STUCK_POWDER && cell(w, feetX, feetY, feetZ).stuck != CellInfo.STUCK_POWDER) {
                    // PowderSnowBlock.entityInside: only with the feet in the snow
                    continue;
                }
                if (stuck != 0 && stuck != c.stuck) {
                    throw new OutOfModel(dev.prisma.ac.gui.Lang.t("due blocchi che incastrano diversi", "two different entangling blocks"));
                }
                stuck = c.stuck;
            }
            if (c.has(CellInfo.HONEY) && honeySliding(x, y, z, s, width)) {
                double old = s.vy / (double) 0.98F + 0.08;
                if (old < -0.13) {
                    k.x *= -0.05 / old;
                    k.z *= -0.05 / old;
                }
                k.y = 0.0;
                k.special = true;
                honeySlide(s);
                slid = true;
            }
        }
        if (stuck != 0) {
            k.special = true;
            // makeStuckInBlock: for the next Entity.move
            makeStuck(s, stuck, env.weaving);
            s.fallDistance = 0.0;
        }
        if (env.bubbles) {
            try {
                // honey and a column both set the vertical velocity, in the order of the visit: not modeled
                if (slid && mv.bubbled) {
                    throw new OutOfModel(dev.prisma.ac.gui.Lang.t("miele e bolle nello stesso tick", "honey and bubbles in the same tick"));
                }
                // a column of unknown direction is out of the model on every protocol; 1.21.1 pushed inside the move
                if (WorldForces.bubbleNear(mv, width, height, w) && env.protocol >= 774) {
                    WorldForces.bubbles(s, env, mv, width, height, w, k, slid);
                }
            } catch (OutOfModel out) {
                throw WorldForces.bubbleOut(out);
            }
        }
    }

    /** Entity.makeStuckInBlock: the multiplier of the next Entity.move for that block. */
    static void makeStuck(State s, int stuck, boolean weaving) {
        if (stuck == CellInfo.STUCK_WEB) {
            s.stuckX = weaving ? 0.5 : 0.25;
            s.stuckY = weaving ? 0.25 : (double) 0.05F;
            s.stuckZ = s.stuckX;
        } else if (stuck == CellInfo.STUCK_BERRY) {
            s.stuckX = (double) 0.8F;
            s.stuckY = 0.75;
            s.stuckZ = (double) 0.8F;
        } else {
            s.stuckX = (double) 0.9F;
            s.stuckY = 1.5;
            s.stuckZ = (double) 0.9F;
        }
    }

    /**
     * 0.12.1 (found with a Baritone test run): the block that traps the stationary bounding box with the feet at (x, y, z),
     * or 0. Powder snow counts only with the feet inside (PowderSnowBlock.entityInside). For the engine's
     * resyncs, which do not have the whole movement: the bounding box on arrival (shrunk by 1e-5 like
     * checkInsideBlocks).
     */
    public static int stuckAt(CollisionSnapshot w, double x, double y, double z, double width, double height) {
        double h = width / 2.0 - 1.0E-5;
        int feet = stuckOf(w, CollisionSnapshot.floor(x), CollisionSnapshot.floor(y), CollisionSnapshot.floor(z));
        int found = 0;
        for (int cx = CollisionSnapshot.floor(x - h); cx <= CollisionSnapshot.floor(x + h); cx++) {
            for (int cy = CollisionSnapshot.floor(y + 1.0E-5); cy <= CollisionSnapshot.floor(y + height - 1.0E-5); cy++) {
                for (int cz = CollisionSnapshot.floor(z - h); cz <= CollisionSnapshot.floor(z + h); cz++) {
                    int k = stuckOf(w, cx, cy, cz);
                    if (k == 0 || k == CellInfo.STUCK_POWDER && feet != CellInfo.STUCK_POWDER) {
                        continue;
                    }
                    found = k;
                }
            }
        }
        return found;
    }

    /** 0.12.1: after a resync, the multiplier of the next movement as the block leaves it (or none). */
    public static void restartStuck(State s, int stuck, boolean weaving) {
        s.stuckX = 0.0;
        s.stuckY = 0.0;
        s.stuckZ = 0.0;
        if (stuck != 0) {
            makeStuck(s, stuck, weaving);
        }
    }

    private static int stuckOf(CollisionSnapshot w, int x, int y, int z) {
        CellInfo c = w.get(x, y, z);
        return c == null ? 0 : c.stuck;
    }

    /**
     * The cells the bounding box (shrunk by 1e-5) passes through in the movement, axis by axis as
     * Entity.move records it (first Y, then X and Z in the order of Direction.axisStepOrder); when
     * stationary: the box on arrival.
     */
    private static Set<Long> sweptCells(Move mv, State s, double width, double height) {
        Set<Long> out = new LinkedHashSet<>();
        double e = (double) 1.0E-5F;
        double half = width / 2.0;
        boolean travelled = mv.recorded && (mv.toX != mv.fromX || mv.toY != mv.fromY || mv.toZ != mv.fromZ);
        if (!travelled) {
            hull(out, s.x, s.y, s.z, s.x, s.y, s.z, half, height, e);
            return out;
        }
        int[] order = Math.abs(mv.askX) < Math.abs(mv.askZ) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
        double px = mv.fromX;
        double py = mv.fromY;
        double pz = mv.fromZ;
        for (int axis : order) {
            double step = axis == 0 ? mv.toX - mv.fromX : axis == 1 ? mv.toY - mv.fromY : mv.toZ - mv.fromZ;
            if (step == 0.0) {
                continue;
            }
            double nx = axis == 0 ? px + step : px;
            double ny = axis == 1 ? py + step : py;
            double nz = axis == 2 ? pz + step : pz;
            hull(out, px, py, pz, nx, ny, nz, half, height, e);
            px = nx;
            py = ny;
            pz = nz;
        }
        return out;
    }

    private static void hull(Set<Long> out, double ax, double ay, double az, double bx, double by, double bz,
                             double half, double height, double e) {
        int x0 = CollisionSnapshot.floor(Math.min(ax, bx) - half + e);
        int x1 = CollisionSnapshot.floor(Math.max(ax, bx) + half - e);
        int y0 = CollisionSnapshot.floor(Math.min(ay, by) + e);
        int y1 = CollisionSnapshot.floor(Math.max(ay, by) + height - e);
        int z0 = CollisionSnapshot.floor(Math.min(az, bz) - half + e);
        int z1 = CollisionSnapshot.floor(Math.max(az, bz) + half - e);
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    out.add(((long) x << 42) | (((long) y & 0x1FFFFFL) << 21) | ((long) z & 0x1FFFFFL));
                }
            }
        }
    }

    /** HoneyBlock.isSlidingDown: in the air, beside honey, below its edge, falling. */
    private static boolean honeySliding(int x, int y, int z, State s, double width) {
        if (s.onGround) {
            return false;
        }
        if (s.y > (double) y + 0.9375 - 1.0E-7) {
            return false;
        }
        if (s.vy / (double) 0.98F + 0.08 >= -0.08) {
            return false;
        }
        double dx = Math.abs((double) x + 0.5 - s.x);
        double dz = Math.abs((double) z + 0.5 - s.z);
        double overlap = 0.4375 + (double) ((float) width / 2.0F);
        return dx + 1.0E-7 > overlap || dz + 1.0E-7 > overlap;
    }

    /** HoneyBlock.doSlideMovement: the fall slowed to 0.05, the horizontal reduced if it was falling fast. */
    private static void honeySlide(State s) {
        double old = s.vy / (double) 0.98F + 0.08;
        if (old < -0.13) {
            double factor = -0.05 / old;
            s.vx *= factor;
            s.vz *= factor;
        }
        s.vy = (-0.05 - 0.08) * (double) 0.98F;
        s.fallDistance = 0.0;
    }

    // =====================================================================
    //  Entity.move
    // =====================================================================

    static Move move(State s, Input in, Env env, double width, double height, CollisionSnapshot w) {
        return move(s, in, env, width, height, w, false);
    }

    /**
     * {@code pushAfter}: the player's tick started out of the water, so LivingEntity.checkFallDamage pushes
     * the currents again where the move took the box ({@link WorldForces#push}), with the velocity before the hit axes are
     * zeroed. A horse and a pig ask for it the same way (LivingEntity.checkFallDamage), a strider only out of
     * lava (Strider.checkFallDamage).
     */
    static Move move(State s, Input in, Env env, double width, double height, CollisionSnapshot w,
                     boolean pushAfter) {
        return move(s, in, env, width, height, w, pushAfter, s.vx, s.vy, s.vz);
    }

    /**
     * Entity.move(SELF) by a displacement that is not the velocity ({@code mx}, {@code my}, {@code mz}): the
     * 1.2 step of a Riptide launch on the ground. The rest is the same move: collisions, onGround, the hit axes, the
     * bounce, the block speed factor on the velocity.
     */
    static Move move(State s, Input in, Env env, double width, double height, CollisionSnapshot w,
                     boolean pushAfter, double mx, double my, double mz) {
        // 0.12.1 (phase 2): stuck in the previous tick (cobweb, bush, snow): movement multiplied,
        // velocity zeroed
        boolean stuckReset = false;
        boolean bounced = false;
        boolean bounceCeiling = false;
        if (s.stuckX * s.stuckX + s.stuckY * s.stuckY + s.stuckZ * s.stuckZ > 1.0E-7) {
            stuckReset = true;
            mx *= s.stuckX;
            my *= s.stuckY;
            mz *= s.stuckZ;
            s.stuckX = 0.0;
            s.stuckY = 0.0;
            s.stuckZ = 0.0;
            s.vx = 0.0;
            s.vy = 0.0;
            s.vz = 0.0;
        }
        float step = (float) env.stepHeight;
        // maybeBackOffFromEdge: whoever holds shift does not fall off the edge (scaffolding holding shift: it has no
        // top, so it is an edge one can fall from)
        if (!(my > 0.0) && in.shift && isAboveGround(s, step, width, in.shift, w)) {
            double d0 = mx;
            double d1 = mz;
            double d3 = Math.signum(d0) * 0.05;
            double d4 = Math.signum(d1) * 0.05;
            while (d0 != 0.0 && canFallAtLeast(s, d0, 0.0, step, width, in.shift, w)) {
                if (Math.abs(d0) <= 0.05) {
                    d0 = 0.0;
                    break;
                }
                d0 -= d3;
            }
            while (d1 != 0.0 && canFallAtLeast(s, 0.0, d1, step, width, in.shift, w)) {
                if (Math.abs(d1) <= 0.05) {
                    d1 = 0.0;
                    break;
                }
                d1 -= d4;
            }
            while (d0 != 0.0 && d1 != 0.0 && canFallAtLeast(s, d0, d1, step, width, in.shift, w)) {
                if (Math.abs(d0) <= 0.05) {
                    d0 = 0.0;
                } else {
                    d0 -= d3;
                }
                if (Math.abs(d1) <= 0.05) {
                    d1 = 0.0;
                } else {
                    d1 -= d4;
                }
            }
            mx = d0;
            mz = d1;
        }

        double fromX = s.x;
        double fromY = s.y;
        double fromZ = s.z;
        double[] box = box(s.x, s.y, s.z, width, height);
        // the shape of powder snow depends on who touches it: with leather boots, or falling from over 2.5
        boolean powderUnknown = env.leatherBoots || s.fallDistance > 2.5;
        double[] c = collide(mx, my, mz, box, s.onGround, step, w, powderUnknown, in.shift);
        double lenSq = c[0] * c[0] + c[1] * c[1] + c[2] * c[2];
        double mLenSq = mx * mx + my * my + mz * mz;
        boolean recorded = lenSq > 1.0E-7 || mLenSq - lenSq < 1.0E-7;
        if (recorded) {
            s.x += c[0];
            s.y += c[1];
            s.z += c[2];
        }
        boolean colX = !mthEqual(mx, c[0]);
        boolean colZ = !mthEqual(mz, c[2]);
        s.horizontalCollision = colX || colZ;
        boolean vertical = my != c[1];
        boolean below = vertical && my < 0.0;
        s.onGround = below;
        checkSupportingBlock(s, below, c[0], c[2], width, in.shift, w);
        boolean pushed = false;
        if (pushAfter) {
            // before the fall step (Entity.checkFallDamage): 1.21.x water only, 26.1+ water then lava;
            // touched water resets the fall
            if (WorldForces.push(s, width, height, w, env, true)) {
                s.fallDistance = 0.0;
                pushed = true;
            }
            // also a 774 client on 26.1 fluid rules (Env.vfp26); push() keeps its own cut
            if (env.protocol >= PROTOCOL_26_1 || env.vfp26) {
                pushed |= WorldForces.push(s, width, height, w, env, false);
            }
        }
        if (below) {
            s.fallDistance = 0.0;
        } else if (c[1] < 0.0) {
            s.fallDistance -= c[1];
        }
        if (rules262(env)) {
            bounced = restitute(s, in, env, colX, colZ, vertical, below, c[1], w);
        } else {
            if (s.horizontalCollision) {
                if (colX) {
                    s.vx = 0.0;
                }
                if (colZ) {
                    s.vz = 0.0;
                }
            }
            if (vertical) {
                // updateEntityMovementAfterFallOn of the block below (getOnPosLegacy): slime and beds bounce
                // (when not holding shift), the others stop the vertical
                CellInfo on = onPosLegacyCell(s, w);
                if (on.has(CellInfo.BOUNCE) && !in.shift) {
                    bounced = true;
                    if (s.vy < 0.0) {
                        s.vy = on.bed ? -s.vy * (double) 0.66F : -s.vy;
                    } else if (s.vy > 0.0) {
                        // the head hit a ceiling over slime or a bed; 1.21.11 keeps the rising velocity,
                        // a 26.x client with ViaFabricPlus on 1.21.11 stops it (Env.vfp26)
                        bounceCeiling = true;
                        if (env.vfp26) {
                            s.vy = 0.0;
                        }
                    }
                } else {
                    s.vy = 0.0;
                }
            }
        }
        // Entity.checkInsideBlocks runs here, inside move, before the block speed factor
        int bubbled;
        try {
            bubbled = env.bubbles && env.protocol == PROTOCOL_1_21_1 ? WorldForces.bubblesLegacy(s, env, width, height, w) : 0;
        } catch (OutOfModel e) {
            throw WorldForces.bubbleOut(e);
        }
        float f = blockSpeedFactor(s, env, w);
        s.vx *= f;
        s.vz *= f;
        Move out = new Move(fromX, fromY, fromZ, s.x, s.y, s.z, mx, mz, recorded);
        out.stuckReset = stuckReset;
        out.speedFactor = f;
        out.bounced = bounced;
        out.bounceCeiling = bounceCeiling;
        out.pushed = pushed;
        out.bubbled = bubbled != 0;
        out.bubbleCut = bubbled > 1;
        out.vertical = vertical;
        return out;
    }

    /**
     * 0.12.1 (26.2+): Entity.restituteMovementAfterCollisions, which replaces the zeroing of the hit axes and
     * updateEntityMovementAfterFallOn. The player's bounciness (attribute, 0 = vanilla) reflects the hit horizontal
     * axes; landing faster than gravity on a block with a bounce restitution (slime 1, beds 0.75, shelf mushroom 0.75;
     * not holding shift, not honey) gives {@code vy = (d3 * g - vy) * lerp(d3, 1, air drag) * restitution}, with d3
     * the share of the vertical movement done before touching. Without a bounce the vertical stops (also against a
     * ceiling, which 1.21.11 did not do above slime). true = it bounced.
     */
    private static boolean restitute(State s, Input in, Env env, boolean colX, boolean colZ, boolean vertical,
                                     boolean below, double movedY, CollisionSnapshot w) {
        double d0 = in.shift ? 0.0 : env.bounciness;
        double vx = s.vx;
        double vy = s.vy;
        double vz = s.vz;
        if (colX) {
            s.vx = -vx * d0;
        }
        if (colZ) {
            s.vz = -vz * d0;
        }
        boolean bounced = d0 > 0.0 && (colX || colZ);
        if (vertical) {
            if (below) {
                CellInfo on = onPosLegacyCell(s, w);
                // the shelf mushroom exists only from 26.3: an older client (ViaBackwards) sees another block
                float restitution = on.shelfMushroom && env.protocol < PROTOCOL_26_3 ? 0.0F : on.bounceRestitution;
                // 26.2: -vy >= g; 26.3: -vy > g (only exact equality differs)
                // getEffectiveGravity on the velocity before the collision
                double g = effectiveGravity(env, vy <= 0.0);
                boolean fast = env.protocol >= PROTOCOL_26_3 ? -vy > g : -vy >= g;
                d0 = fast && !in.shift && !on.name.equals("HONEY_BLOCK") ? Math.max(d0, restitution) : 0.0;
            }
            double d1;
            double d2;
            if (d0 > 0.0) {
                double d3 = movedY / vy;
                d1 = d3 * effectiveGravity(env, vy <= 0.0);
                d2 = 1.0 + d3 * ((double) verticalAirDrag(env) - 1.0);
                bounced = true;
            } else {
                d1 = 0.0;
                d2 = 1.0;
            }
            s.vy = (d1 - vy) * d2 * d0;
        }
        return bounced;
    }

    private static boolean mthEqual(double a, double b) {
        return Math.abs(b - a) < 1.0E-5F;
    }

    private static boolean isAboveGround(State s, float step, double width, boolean shift, CollisionSnapshot w) {
        return s.onGround || s.fallDistance < (double) step
                && !canFallAtLeast(s, 0.0, 0.0, step - s.fallDistance, width, shift, w);
    }

    private static boolean canFallAtLeast(State s, double x, double z, double distance, double width, boolean shift,
                                          CollisionSnapshot w) {
        double half = width / 2.0;
        double[] q = {s.x - half + 1.0E-7 + x, s.y - distance - 1.0E-7, s.z - half + 1.0E-7 + z,
                s.x + half - 1.0E-7 + x, s.y, s.z + half - 1.0E-7 + z};
        return !anyIntersects(q, w, s.y, shift);
    }

    /** ScaffoldingBlock.UNSTABLE_SHAPE_BOTTOM: the bottom slab that a hanging scaffolding holds from above. */
    private static final double[] SCAFFOLD_BOTTOM = {0.0, 0.0, 0.0, 1.0, 0.125, 1.0};
    private static final double[] NO_BOXES = new double[0];
    /** LiquidBlock.STABLE_SHAPE, the half-block floor a strider stands on over lava. */
    private static final double[] LAVA_SLAB = {0.0, 0.0, 0.0, 1.0, 0.5, 1.0};

    /**
     * The collision boxes of a cell for an entity with its feet at {@code bottom}, holding shift or not
     * (EntityCollisionContext: entityBottom and isDescending). Scaffolding with its state known
     * (ScaffoldingBlock.getCollisionShape): its full shape when the feet are above its top (isAbove: less 1e-5F)
     * without shift, the bottom slab when it hangs and the feet are above its base, nothing otherwise. The other
     * cells: their boxes. {@code bottom} = {@link Double#MAX_VALUE} without shift is CollisionContext.empty, the
     * full shape (what the server reads). A lava source a strider stands on ({@link CellInfo#LAVA_FLOOR},
     * LiquidBlock.getCollisionShape) has its half-block floor when the feet are above its top (less 1e-5F), nothing
     * otherwise and nothing for CollisionContext.empty.
     */
    static double[] boxes(CellInfo cell, int by, double bottom, boolean descending) {
        if (cell.has(CellInfo.LAVA_FLOOR)) {
            return bottom != Double.MAX_VALUE && bottom > (double) by + 0.5 - (double) 1.0E-5F ? LAVA_SLAB : NO_BOXES;
        }
        if (!cell.has(CellInfo.SCAFFOLDING)) {
            return cell.boxes;
        }
        if (bottom > (double) by + 1.0 - (double) 1.0E-5F && !descending) {
            return cell.boxes;
        }
        if (cell.scaffoldBottom && bottom > (double) by + 0.0 - (double) 1.0E-5F) {
            return SCAFFOLD_BOTTOM;
        }
        return NO_BOXES;
    }

    /** Does a box of a block intersect q (strictly)? Scaffolding with its full shape (CollisionContext.empty). */
    static boolean anyIntersects(double[] q, CollisionSnapshot w) {
        return anyIntersects(q, w, Double.MAX_VALUE, false);
    }

    /**
     * Does a box of a block intersect q (strictly), for the player with the feet at {@code bottom}, holding shift or
     * not? Scaffolding with the shape from who touches it ({@link #boxes}).
     */
    static boolean anyIntersects(double[] q, CollisionSnapshot w, double bottom, boolean descending) {
        int x0 = CollisionSnapshot.floor(q[0]);
        int y0 = CollisionSnapshot.floor(q[1]);
        int z0 = CollisionSnapshot.floor(q[2]);
        int x1 = CollisionSnapshot.floor(q[3]);
        int y1 = CollisionSnapshot.floor(q[4]);
        int z1 = CollisionSnapshot.floor(q[5]);
        for (int bx = x0; bx <= x1; bx++) {
            for (int by = y0 - 1; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    double[] b = boxes(cell(w, bx, by, bz), by, bottom, descending);
                    for (int i = 0; i < b.length; i += 6) {
                        if (q[0] < bx + b[i + 3] && q[3] > bx + b[i] && q[1] < by + b[i + 4] && q[4] > by + b[i + 1]
                                && q[2] < bz + b[i + 5] && q[5] > bz + b[i + 2]) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** The cell from the snapshot; outside or out of model = the tick is not judged. */
    static CellInfo cell(CollisionSnapshot w, int x, int y, int z) {
        CellInfo cell = w.get(x, y, z);
        if (cell == null) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("fuori dalla fotografia del mondo", "outside the world snapshot"));
        }
        if (cell.has(CellInfo.UNKNOWN)) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("chunk non caricato", "chunk not loaded"));
        }
        return cell;
    }

    static double[] box(double x, double y, double z, double width, double height) {
        double half = width / 2.0;
        return new double[]{x - half, y, z - half, x + half, y + height, z + half};
    }

    /**
     * the client crouches by itself, also without shift: at the position of {@code s} the standing box
     * (1.8) does not fit and the crouching one (1.5) does. Player.updatePlayerPose then gives the crouching pose (its
     * box) and LocalPlayer.aiStep the sneak speed (isMovingSlowly). False when the snapshot cannot tell (a cell
     * outside it or not loaded, an out-of-model block in the standing box): the box then comes from shift. When
     * neither box fits the pose is the swimming one, which is not judged (the low pose).
     */
    public static boolean forcedCrouch(State s, double scale, CollisionSnapshot w) {
        double width = 0.6F * (float) scale;
        try {
            return !fits(s, width, 1.8F * (float) scale, w) && fits(s, width, 1.5F * (float) scale, w);
        } catch (OutOfModel e) {
            return false;
        }
    }

    /**
     * the pose Player.updatePlayerPose gives at the position of {@code s} (out of the swimming flag and of
     * flying): TRUE crawling (the 0.6 box fits and the 1.5 one does not), FALSE standing or crouching (the 1.5 box
     * fits), null when it cannot tell: the 0.6 box does not fit either (the pose stays the previous one), or a cell
     * of the snapshot cannot say.
     */
    public static Boolean crawlFit(State s, double scale, CollisionSnapshot w) {
        double width = 0.6F * (float) scale;
        try {
            if (!fits(s, width, 0.6F * (float) scale, w)) {
                return null;
            }
            return !fits(s, width, 1.5F * (float) scale, w);
        } catch (OutOfModel e) {
            return null;
        }
    }

    /**
     * the sine of the pitch in Entity.calculateViewVector: 1.21.11 takes Mth.sin of a double (the float
     * radians widened), older clients the float table lookup.
     */
    static float lookSin(float pitch, int protocol) {
        float f = pitch * 0.017453292F;
        return protocol >= 774 ? BoatPhysics.sin((double) f) : sin(f);
    }

    /** the cosine twin of {@link #lookSin} (TridentItem.releaseUsing takes both for yaw and pitch). */
    static float lookCos(float angle, int protocol) {
        float f = angle * 0.017453292F;
        return protocol >= 774 ? BoatPhysics.cos((double) f) : cos(f);
    }

    /**
     * Player.canPlayerFitWithinBlocksAndEntitiesWhen(CROUCHING) at the position of {@code s}: null when a
     * cell cannot say.
     */
    public static Boolean crouchFits(State s, double scale, CollisionSnapshot w) {
        try {
            return fits(s, 0.6F * (float) scale, 1.5F * (float) scale, w);
        } catch (OutOfModel e) {
            return null;
        }
    }

    /**
     * Entity.updateFluidOnEyes for water: the block at the eyes has water whose surface ((float) block y +
     * FluidState.getHeight) is above the eyes. Null when moving the eyes by {@code margin} on any axis changes the
     * answer (the client can be that far from the position the engine has), or outside the snapshot.
     */
    public static Boolean eyeInWater(double x, double y, double z, float eye, CollisionSnapshot w, double margin) {
        try {
            return eyeInWaterOrThrow(x, y, z, eye, w, margin);
        } catch (OutOfModel e) {
            return null;
        }
    }

    private static Boolean eyeInWaterOrThrow(double x, double y, double z, float eye, CollisionSnapshot w,
                                             double margin) {
        Boolean out = null;
        for (int i = 0; i < 8; i++) {
            double px = x + ((i & 1) == 0 ? -margin : margin);
            double py = y + (double) eye + ((i & 2) == 0 ? -margin : margin);
            double pz = z + ((i & 4) == 0 ? -margin : margin);
            int bx = CollisionSnapshot.floor(px);
            int by = CollisionSnapshot.floor(py);
            int bz = CollisionSnapshot.floor(pz);
            CellInfo c = cell(w, bx, by, bz);
            boolean in = c.fluid == CellInfo.WATER_FLUID
                    && (double) ((float) by + fluidHeight(w, bx, by, bz, c)) > py;
            if (out == null) {
                out = in;
            } else if (out != in) {
                return null;
            }
        }
        return out;
    }

    /**
     * the level.getFluidState(blockPosition()).is(WATER) of Entity.updateSwimming, the feet block. Null
     * when a move of {@code margin} on any axis changes the answer, or outside the snapshot (the start of the movement
     * before can be out of it).
     */
    public static Boolean waterAtFeet(double x, double y, double z, CollisionSnapshot w, double margin) {
        try {
            return waterAtFeetOrThrow(x, y, z, w, margin);
        } catch (OutOfModel e) {
            return null;
        }
    }

    private static Boolean waterAtFeetOrThrow(double x, double y, double z, CollisionSnapshot w, double margin) {
        Boolean out = null;
        for (int i = 0; i < 8; i++) {
            CellInfo c = cell(w, CollisionSnapshot.floor(x + ((i & 1) == 0 ? -margin : margin)),
                    CollisionSnapshot.floor(y + ((i & 2) == 0 ? -margin : margin)),
                    CollisionSnapshot.floor(z + ((i & 4) == 0 ? -margin : margin)));
            boolean in = c.fluid == CellInfo.WATER_FLUID;
            if (out == null) {
                out = in;
            } else if (out != in) {
                return null;
            }
        }
        return out;
    }

    /**
     * Entity.isInWater at the start of a tick (updateInWaterStateAndDoFluidPushing) for the box of that
     * tick: null when the liquids are out of model there (bubble columns; not the currents).
     */
    public static Boolean touchingWater(State s, double scale, boolean crawlBox, boolean crouchBox, CollisionSnapshot w,
                                        int protocol) {
        double width = 0.6F * (float) scale;
        double height = (crawlBox ? 0.6F : crouchBox ? 1.5F : 1.8F) * (float) scale;
        try {
            return fluids(s, width, height, w, protocol, true).water;
        } catch (OutOfModel e) {
            return null;
        }
    }

    /**
     * the standing box (it holds the crouching and crawling ones) touches lava at this state; false when
     * the liquids are out of model there.
     */
    public static boolean touchingLava(State s, double scale, CollisionSnapshot w, int protocol) {
        try {
            return fluids(s, 0.6F * (float) scale, 1.8F * (float) scale, w, protocol, true).lava;
        } catch (OutOfModel e) {
            return false;
        }
    }

    /** The eye height of a box, as tick() uses it. */
    public static float eyeHeight(double scale, boolean crawlBox, boolean crouchBox) {
        return (crawlBox ? 0.4F : crouchBox ? 1.27F : 1.62F) * (float) scale;
    }

    /** Player.canPlayerFitWithinBlocksAndEntitiesWhen: the box of that height, shrunk by 1e-7, touches no block. */
    private static boolean fits(State s, double width, double height, CollisionSnapshot w) {
        double[] q = box(s.x, s.y, s.z, width, height);
        for (int i = 0; i < 3; i++) {
            q[i] += EPS;
            q[i + 3] -= EPS;
        }
        for (int bx = CollisionSnapshot.floor(q[0]); bx <= CollisionSnapshot.floor(q[3]); bx++) {
            for (int by = CollisionSnapshot.floor(q[1]); by <= CollisionSnapshot.floor(q[4]); by++) {
                for (int bz = CollisionSnapshot.floor(q[2]); bz <= CollisionSnapshot.floor(q[5]); bz++) {
                    if (cell(w, bx, by, bz).outOfModel() && overlapsCell(q, bx, by, bz)) {
                        throw new OutOfModel("out-of-model block in the box");
                    }
                }
            }
        }
        // the context is the entity's (feet at s.y); the pose that matters is the one without shift
        return !anyIntersects(q, w, s.y, false);
    }

    // =====================================================================
    //  Entity.collide (steps with the 1.21 method)
    // =====================================================================

    /** The shapes (absolute boxes of a block) that intersect q; scaffolding is out of model (boats). */
    static List<double[]> shapesIn(double[] q, CollisionSnapshot w, boolean powderUnknown) {
        return shapesIn(q, w, powderUnknown, false, Double.MAX_VALUE, false);
    }

    /**
     * As above; {@code player}: scaffolding with its state known is in model, with the shape that the player with
     * the feet at {@code bottom}, holding shift or not, sees ({@link #boxes}).
     */
    private static List<double[]> shapesIn(double[] q, CollisionSnapshot w, boolean powderUnknown, boolean player,
                                           double bottom, boolean descending) {
        List<double[]> out = new ArrayList<>();
        // no block sticks out sideways from its cell; fences and walls (1.5 tall) stick out above: -1 below
        int x0 = CollisionSnapshot.floor(q[0] - EPS);
        int y0 = CollisionSnapshot.floor(q[1] - EPS) - 1;
        int z0 = CollisionSnapshot.floor(q[2] - EPS);
        int x1 = CollisionSnapshot.floor(q[3] + EPS);
        int y1 = CollisionSnapshot.floor(q[4] + EPS);
        int z1 = CollisionSnapshot.floor(q[5] + EPS);
        // the game's order (BlockCollisions, Cursor3D: x fastest, then y, then z): Shapes.collide zeroes a movement
        // left under 1e-7 only when another shape follows, so the order decides a residual of 1e-8 against a face,
        // and with it whether a step up "gains" anything (a step onto a slab beside a full block, not taken by the
        // client)
        for (int bz = z0; bz <= z1; bz++) {
            for (int by = y0; by <= y1; by++) {
                for (int bx = x0; bx <= x1; bx++) {
                    CellInfo cell = cell(w, bx, by, bz);
                    if ((player ? cell.outOfModel() : cell.has(CellInfo.OUT_OF_MODEL)) && overlapsCell(q, bx, by, bz)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("blocco fuori modello (", "out-of-model block (") + cell.name + ")");
                    }
                    if (powderUnknown && cell.stuck == CellInfo.STUCK_POWDER && overlapsCell(q, bx, by, bz)) {
                        throw new OutOfModel(dev.prisma.ac.gui.Lang.t("neve polverosa con gli stivali di cuoio o cadendo", "powder snow with leather boots or while falling"));
                    }
                    double[] b = player ? boxes(cell, by, bottom, descending) : cell.boxes;
                    if (b.length == 0) {
                        continue;
                    }
                    boolean hit = false;
                    for (int i = 0; i < b.length && !hit; i += 6) {
                        hit = q[0] < bx + b[i + 3] && q[3] > bx + b[i] && q[1] < by + b[i + 4] && q[4] > by + b[i + 1]
                                && q[2] < bz + b[i + 5] && q[5] > bz + b[i + 2];
                    }
                    if (!hit) {
                        continue;
                    }
                    double[] abs = new double[b.length];
                    for (int i = 0; i < b.length; i += 6) {
                        abs[i] = bx + b[i];
                        abs[i + 1] = by + b[i + 1];
                        abs[i + 2] = bz + b[i + 2];
                        abs[i + 3] = bx + b[i + 3];
                        abs[i + 4] = by + b[i + 4];
                        abs[i + 5] = bz + b[i + 5];
                    }
                    out.add(abs);
                }
            }
        }
        return out;
    }

    /** Does the bounding box enter the cell's cube (strictly, like isInWater with the shrunk box)? */
    private static boolean overlapsCell(double[] q, int bx, int by, int bz) {
        return q[0] < bx + 1 && q[3] > bx && q[1] < by + 1 && q[4] > by && q[2] < bz + 1 && q[5] > bz;
    }

    /**
     * Entity.collide. The collision context is the entity before the move (the feet at box[1]), also for the step
     * up: scaffolding has the shape that it sees, holding shift ({@code descending}) or not.
     */
    private static double[] collide(double mx, double my, double mz, double[] box, boolean onGround, float step,
                                    CollisionSnapshot w, boolean powderUnknown, boolean descending) {
        List<double[]> shapes = shapesIn(expandTowards(box, mx, my, mz), w, powderUnknown, true, box[1], descending);
        double[] c = mx * mx + my * my + mz * mz == 0.0 ? new double[]{mx, my, mz}
                : collideWithShapes(mx, my, mz, box, shapes);
        boolean fx = mx != c[0];
        boolean fy = my != c[1];
        boolean fz = mz != c[2];
        boolean fallingHit = fy && my < 0.0;
        if (step > 0.0F && (fallingHit || onGround) && (fx || fz)) {
            double[] box1 = fallingHit ? moved(box, 0.0, c[1], 0.0) : box;
            double[] box2 = expandTowards(box1, mx, step, mz);
            if (!fallingHit) {
                box2 = expandTowards(box2, 0.0, -1.0E-5F, 0.0);
            }
            List<double[]> shapes2 = shapesIn(box2, w, powderUnknown, true, box[1], descending);
            float skip = (float) c[1];
            float[] heights = stepHeights(box1, shapes2, step, skip);
            for (float h : heights) {
                double[] c2 = collideWithShapes(mx, h, mz, box1, shapes2);
                if (c2[0] * c2[0] + c2[2] * c2[2] > c[0] * c[0] + c[2] * c[2]) {
                    double d0 = box[1] - box1[1];
                    return new double[]{c2[0], c2[1] - d0, c2[2]};
                }
            }
        }
        return c;
    }

    /** collectCandidateStepUpHeights: the Y values of the shapes between 0 and the step height, ascending. */
    private static float[] stepHeights(double[] box, List<double[]> shapes, float maxStep, float skip) {
        java.util.TreeSet<Float> set = new java.util.TreeSet<>();
        for (double[] shape : shapes) {
            // VoxelShape.getCoords(Y): the distinct Y values of the shape, ascending
            java.util.TreeSet<Double> ys = new java.util.TreeSet<>();
            for (int i = 0; i < shape.length; i += 6) {
                ys.add(shape[i + 1]);
                ys.add(shape[i + 4]);
            }
            for (double y : ys) {
                float f = (float) (y - box[1]);
                if (!(f < 0.0F) && f != skip) {
                    if (f > maxStep) {
                        break;
                    }
                    set.add(f);
                }
            }
        }
        float[] out = new float[set.size()];
        int i = 0;
        for (float f : set) {
            out[i++] = f;
        }
        return out;
    }

    /** collideWithShapes: Y, then X and Z in the game's order (the shorter axis first). */
    static double[] collideWithShapes(double mx, double my, double mz, double[] box, List<double[]> shapes) {
        if (shapes.isEmpty()) {
            return new double[]{mx, my, mz};
        }
        double rx = 0.0;
        double ry = 0.0;
        double rz = 0.0;
        if (my != 0.0) {
            ry = collideAxis(1, box, shapes, my);
        }
        if (Math.abs(mx) < Math.abs(mz)) {
            if (mz != 0.0) {
                rz = collideAxis(2, moved(box, 0.0, ry, 0.0), shapes, mz);
            }
            if (mx != 0.0) {
                rx = collideAxis(0, moved(box, 0.0, ry, rz), shapes, mx);
            }
        } else {
            if (mx != 0.0) {
                rx = collideAxis(0, moved(box, 0.0, ry, 0.0), shapes, mx);
            }
            if (mz != 0.0) {
                rz = collideAxis(2, moved(box, rx, ry, 0.0), shapes, mz);
            }
        }
        return new double[]{rx, ry, rz};
    }

    /** Shapes.collide: shape by shape, with 0 below 1e-7. */
    private static double collideAxis(int axis, double[] box, List<double[]> shapes, double desired) {
        for (double[] shape : shapes) {
            if (Math.abs(desired) < EPS) {
                return 0.0;
            }
            for (int i = 0; i < shape.length; i += 6) {
                desired = boxCollide(axis, shape, i, box, desired);
            }
        }
        return desired;
    }

    /** How far the bounding box can move along the axis before touching box s[i..i+5]. */
    private static double boxCollide(int axis, double[] s, int i, double[] box, double offset) {
        int a = axis;
        int b = (axis + 1) % 3;
        int c = (axis + 2) % 3;
        // strict overlap on the other two axes
        if (s[i + b] - box[3 + b] >= -EPS || s[i + 3 + b] - box[b] <= EPS
                || s[i + c] - box[3 + c] >= -EPS || s[i + 3 + c] - box[c] <= EPS) {
            return offset;
        }
        if (offset >= 0.0) {
            double max = s[i + a] - box[3 + a];
            if (max < -EPS) {
                return offset;
            }
            return Math.min(max, offset);
        }
        double max = s[i + 3 + a] - box[a];
        if (max > EPS) {
            return offset;
        }
        return Math.max(max, offset);
    }

    static double[] moved(double[] b, double x, double y, double z) {
        return new double[]{b[0] + x, b[1] + y, b[2] + z, b[3] + x, b[4] + y, b[5] + z};
    }

    static double[] expandTowards(double[] b, double x, double y, double z) {
        double[] r = b.clone();
        if (x < 0.0) {
            r[0] += x;
        } else {
            r[3] += x;
        }
        if (y < 0.0) {
            r[1] += y;
        } else {
            r[4] += y;
        }
        if (z < 0.0) {
            r[2] += z;
        } else {
            r[5] += z;
        }
        return r;
    }

    // =====================================================================
    //  the supporting block (mainSupportingBlockPos), friction, jump, speed
    // =====================================================================

    /** Entity.checkSupportingBlock, after the move: scaffolding as the player at its new feet sees it. */
    private static void checkSupportingBlock(State s, boolean onGround, double cx, double cz, double width,
                                             boolean shift, CollisionSnapshot w) {
        if (!onGround) {
            s.onGroundNoBlocks = false;
            s.hasSupport = false;
            return;
        }
        double half = width / 2.0;
        double[] q = {s.x - half, s.y - 1.0E-6, s.z - half, s.x + half, s.y, s.z + half};
        int[] found = findSupporting(q, s, shift, w);
        if (found == null && !s.onGroundNoBlocks) {
            found = findSupporting(moved(q, -cx, 0.0, -cz), s, shift, w);
        }
        s.hasSupport = found != null;
        if (found != null) {
            s.supportX = found[0];
            s.supportY = found[1];
            s.supportZ = found[2];
        }
        s.onGroundNoBlocks = found == null;
    }

    /**
     * Entity.setOnGround(true), i.e. checkSupportingBlock(true, null) outside the move (Strider.floatStrider):
     * on the ground, with the block under the feet; with no block and no ground without blocks before, the old
     * support stays (there is no movement to look back along).
     */
    static void setOnGround(State s, double width, CollisionSnapshot w) {
        s.onGround = true;
        double half = width / 2.0;
        double[] q = {s.x - half, s.y - 1.0E-6, s.z - half, s.x + half, s.y, s.z + half};
        int[] found = findSupporting(q, s, false, w);
        if (found != null || s.onGroundNoBlocks) {
            s.hasSupport = found != null;
            if (found != null) {
                s.supportX = found[0];
                s.supportY = found[1];
                s.supportZ = found[2];
            }
        }
        s.onGroundNoBlocks = found == null;
    }

    private static int[] findSupporting(double[] q, State s, boolean shift, CollisionSnapshot w) {
        int[] best = null;
        double bestDist = Double.MAX_VALUE;
        // no block sticks out sideways from its cell; fences and walls (1.5 tall) stick out above: -1 below
        int x0 = CollisionSnapshot.floor(q[0] - EPS);
        int y0 = CollisionSnapshot.floor(q[1] - EPS) - 1;
        int z0 = CollisionSnapshot.floor(q[2] - EPS);
        int x1 = CollisionSnapshot.floor(q[3] + EPS);
        int y1 = CollisionSnapshot.floor(q[4] + EPS);
        int z1 = CollisionSnapshot.floor(q[5] + EPS);
        for (int bx = x0; bx <= x1; bx++) {
            for (int by = y0; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    double[] b = boxes(cell(w, bx, by, bz), by, s.y, shift);
                    boolean hit = false;
                    for (int i = 0; i < b.length && !hit; i += 6) {
                        hit = q[0] < bx + b[i + 3] && q[3] > bx + b[i] && q[1] < by + b[i + 4] && q[4] > by + b[i + 1]
                                && q[2] < bz + b[i + 5] && q[5] > bz + b[i + 2];
                    }
                    if (!hit) {
                        continue;
                    }
                    double ddx = bx + 0.5 - s.x;
                    double ddy = by + 0.5 - s.y;
                    double ddz = bz + 0.5 - s.z;
                    double d = ddx * ddx + ddy * ddy + ddz * ddz;
                    if (d < bestDist || d == bestDist && (best == null || compare(best, bx, by, bz) < 0)) {
                        best = new int[]{bx, by, bz};
                        bestDist = d;
                    }
                }
            }
        }
        return best;
    }

    /** BlockPos.compareTo: first Y, then Z, then X. */
    private static int compare(int[] a, int x, int y, int z) {
        if (a[1] != y) {
            return a[1] - y;
        }
        return a[2] != z ? a[2] - z : a[0] - x;
    }

    /** getBlockPosBelowThatAffectsMyMovement: getOnPos(0.500001F). */
    static CellInfo cellBelow(State s, CollisionSnapshot w) {
        int by = CollisionSnapshot.floor(s.y - (double) 0.500001F);
        if (s.hasSupport) {
            return modelCell(w, s.supportX, by, s.supportZ);
        }
        return modelCell(w, CollisionSnapshot.floor(s.x), by, CollisionSnapshot.floor(s.z));
    }

    /**
     * 0.12.1 (phase 2): getOnPosLegacy, i.e. getOnPos(0.2F): the block that decides bounces and stepOn.
     * On top of a fence, a wall or a gate it is that block; otherwise the column of the supporting block,
     * 0.2 below the feet.
     */
    static CellInfo onPosLegacyCell(State s, CollisionSnapshot w) {
        int by = CollisionSnapshot.floor(s.y - (double) 0.2F);
        if (s.hasSupport) {
            CellInfo support = cell(w, s.supportX, s.supportY, s.supportZ);
            if (support.has(CellInfo.FENCE_LIKE)) {
                return support;
            }
            return modelCell(w, s.supportX, by, s.supportZ);
        }
        return modelCell(w, CollisionSnapshot.floor(s.x), by, CollisionSnapshot.floor(s.z));
    }

    /** The block at the feet (blockPosition). */
    static CellInfo cellFeet(State s, CollisionSnapshot w) {
        return modelCell(w, CollisionSnapshot.floor(s.x), CollisionSnapshot.floor(s.y), CollisionSnapshot.floor(s.z));
    }

    /**
     * A cell that decides friction, jump or speed: if it is out of model the tick does not count (scaffolding with
     * its state known has the default friction and factors).
     */
    private static CellInfo modelCell(CollisionSnapshot w, int x, int y, int z) {
        CellInfo cell = cell(w, x, y, z);
        if (cell.outOfModel()) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("blocco fuori modello (", "out-of-model block (") + cell.name + ")");
        }
        return cell;
    }

    static float jumpFactor(State s, CollisionSnapshot w) {
        float f = cellFeet(s, w).jumpFactor;
        float f1 = cellBelow(s, w).jumpFactor;
        return (double) f == 1.0 ? f1 : f;
    }

    /**
     * Entity.getBlockSpeedFactor (in water only the block at the feet counts), then LivingEntity: brought
     * closer to 1 by MOVEMENT_EFFICIENCY. With Soul Speed on soul blocks the attributes change with every
     * step: out of model.
     */
    private static float blockSpeedFactor(State s, Env env, CollisionSnapshot w) {
        CellInfo feet = cellFeet(s, w);
        CellInfo used = feet;
        if (!feet.waterBlock && (double) feet.speedFactor == 1.0) {
            used = cellBelow(s, w);
        }
        if (env.soulSpeed && (feet.has(CellInfo.SOUL) || used.has(CellInfo.SOUL))) {
            throw new OutOfModel(dev.prisma.ac.gui.Lang.t("velocita' dell'anima", "soul speed"));
        }
        float f = used.speedFactor;
        float efficiency = (float) env.movementEfficiency;
        return f + efficiency * (1.0F - f);
    }
}
