package dev.prisma.ac.data;

/**
 * Movement context sampled by the MAIN THREAD every 2 ticks.
 *
 * The Netty thread cannot ask anything of the world or of the player, so
 * everything the movement checks need is deposited here.
 *
 * The fields are individually volatile. Between one field and another there can be
 * a skew of one sample: that is acceptable, because 100 ms of delay on
 * "is in water" does not change the verdict, while a lock on every read
 * would cost on every movement packet.
 */
public final class MovementContext {

    public volatile boolean sprinting;
    public volatile boolean sneaking;
    public volatile boolean usingItem;
    /** 0.12.1: first server sample with the item in use, 0 if it is not in use (multiaction). */
    public volatile long usingSince;
    public volatile boolean inWater;
    public volatile boolean onClimbable;
    public volatile boolean onIce;
    public volatile boolean riptiding;
    /**
     * how many times the sampler has read {@link #riptiding} (written after it: whoever reads this count
     * first, then the flag, sees a flag at least as new as the count).
     */
    public volatile int riptideSamples;
    public volatile boolean inBoat;
    /** true if the vehicle rests on something: ground, water or a block. */
    public volatile boolean vehicleSupported;
    public volatile double vehicleY;
    /**
     * true if there really is a solid block under the feet.
     *
     * It is the only way to tell someone standing still on the ground from someone standing still in
     * mid-air: in the packets they are identical (dY = 0, onGround = true). The
     * difference exists only in the world, and only the main thread
     * can read the world.
     */
    public volatile boolean supportedByBlock = true;
    /**
     * true if there is water under the feet.
     *
     * Used by the jesus check, and the reason is the key to everything: in Minecraft
     * water has NO collision box. You cannot stand resting on top of it,
     * period. So "I declare I am on the ground" + "underneath there is water and
     * nothing else" is a flat contradiction, not a statistic.
     */
    public volatile boolean waterBelow;
    /**
     * true if the player's bounding box overlaps that of a block
     * that cannot be passed through. Computed on the main thread: it requires reading
     * the shapes of the blocks, not just their names.
     */
    public volatile boolean insideBlock;
    /** the cells that changed with the player inside them, for {@link #insideBlock} (sampler thread). */
    public final dev.prisma.ac.check.movement.NoClipCells noclipCells = new dev.prisma.ac.check.movement.NoClipCells();

    /**
     * 0.12: since when (ms) the player's bounding box has been overlapping a Nether
     * portal, continuously; 0 if it is not inside one. Computed on the main
     * thread every tick. Used by inventory D: inside a portal the vanilla
     * client closes every screen by itself (LocalPlayer.handleNetherPortalClient).
     */
    public volatile long portalSince;

    /**
     * Keys pressed, sent by the client from Minecraft 1.21.2 onward.
     *
     * It is the piece that makes prediction possible: before, the server did not know
     * which keys you were pressing and the engines had to try all the
     * combinations, keeping the one most favorable to the player.
     * The packet only arrives when the input CHANGES, so the last known
     * state is kept here.
     */
    public volatile boolean inputKnown;
    public volatile float inputForward;
    public volatile float inputSideways;

    /** Name of the block under the feet, to derive its friction. */
    public volatile String blockBelowName = "";

    // Situations that make the physics non-standard. Each one of these,
    // if not watched for, is a fly or speed false positive.
    public volatile boolean inWeb;
    /** 0.12.1: Weaving effect (1.21): the cobweb slows down half as much (noweb). */
    public volatile boolean weaving;
    public volatile boolean inPowderSnow;
    public volatile boolean inBubbleColumn;
    public volatile boolean inBerryBush;
    public volatile boolean dolphinsGrace;
    public volatile int jumpBoostAmplifier;

    /**
     * Last instant (ms) in which there really was a block under the feet.
     *
     * Ground support is sampled by the main thread, packets arrive from Netty:
     * on the landing tick the sample can be one round old and
     * say "in the air" while the client is already on the ground. A short
     * tolerance window on THIS timestamp removes the intermittent false positive
     * on jumps, without trusting the client: the window opens only if a
     * block under the feet really was there, a very few ms ago.
     */
    public volatile long lastSupportedAt;

    public volatile int speedAmplifier;
    public volatile int slownessAmplifier;
    public volatile int depthStrider;

    // ---------- added for speed/velocity/timer ----------

    /**
     * Yaw of the CURRENT movement packet, written by the listener before
     * running the engine. The direction of the client's push depends
     * on the look of that tick, not of the one before.
     */
    public volatile float yaw;
    public volatile boolean yawKnown;
    /** Pitch of the current movement packet (needed for elytra). */
    public volatile float pitch;

    /**
     * Sprint and sneak from the client's packets, immediately. Those from
     * Bukkit (sprinting/sneaking above) arrive 1-3 ticks late: the
     * engine uses the UNION to grant (sprint is possible if either of
     * the two says so) and the INTERSECTION to take away (the sneaking
     * reduction applies only if both say so).
     */
    public volatile boolean packetSprinting;
    public volatile boolean packetSneaking;
    /**
     * how many times packetSneaking changed on a client that does not send its keys (written by the
     * network thread only). On a 1.21.6+ server a 1.21.1 client comes through ViaBackwards, which turns its shift
     * packets into an invented PLAYER_INPUT; before 1.21.6 they are the shift entity actions. RotationListener counts
     * both. A 1.21.1 client sends its position only when it moves: shift can go down and up between two movements,
     * and the exact engine learns it from this count.
     */
    public volatile int sneakChanges;

    /**
     * dead, from the death event until the next respawn packet. The dead body is not the living
     * player (the game skips its block effects and it flies off with the last knockback): nothing judges it.
     */
    public volatile boolean dead;

    /** Last instant (ms) with a block above the head, within jump reach. */
    public volatile long ceilingAt;

    /**
     * Adjacent walls in the four directions, sampled ONLY while there is a
     * pending knockback (that way it costs little). Used by the velocity check: a
     * knockback against a wall moves no one, honest or not.
     */
    public volatile boolean blockedPosX;
    public volatile boolean blockedNegX;
    public volatile boolean blockedPosZ;
    public volatile boolean blockedNegZ;
    public volatile long blockedAt;
    /** The main thread samples the walls only when this is true. */
    public volatile boolean velocityPending;

    /** Swift Sneak level on the leggings: raises the speed while sneaking. */
    public volatile int swiftSneak;
    /**
     * Entities in contact: each one can push the player by up to 0.05/tick. Also counted above the head, where a
     * strider on the lava pushes a player swimming up under it (EntityContact).
     */
    public volatile int nearbyPushers;
    /**
     * The solid ones (boats, rafts, shulkers, happy ghasts): the client collides with them or stands on them. Also
     * counted above the head, where a boat stops a player swimming up (EntityContact).
     */
    public volatile int nearbyHardColliders;
    /**
     * the lava of the player's world is fast (ultraWarm, the Nether): a lava current pushes 0.007 per tick
     * instead of 0.0023333. Filled on the main thread from the world: -1 = unknown (lava currents stay out of the
     * model), 0 = no, 1 = yes.
     */
    public volatile int fastLava = -1;

    // ---------- boat ----------
    /** Last instant (ms) with a solid block under the boat, as seen from the world. */
    public volatile long vehicleSupportedAt;
    /** Last instant (ms) with water under or inside the boat. */
    public volatile long vehicleWaterAt;
    /** Last instant (ms) above slime or a bed (bounce). */
    public volatile long vehicleBounceAt;
    /** Getting into the boat: the first ticks are a teleport, not physics. */
    public volatile long vehicleMountedAt;
    /** v9: last time seen on a vehicle (main thread). */
    public volatile long lastVehicleAt;
    /** The server corrected/moved the boat (outgoing VEHICLE_MOVE). */
    public volatile long vehicleCorrectedAt;
    /** The boat received a push (ENTITY_VELOCITY on its id). */
    public volatile long vehiclePushedAt;
    public volatile int vehicleId = -1;
    /**
     * the paddles of the last STEER_BOAT. The boat ticks before its passenger, so the client sends them
     * every tick right before that tick's VEHICLE_MOVE: they are the keys the boat really used in that tick
     * (left paddle = forward, or right without left; right paddle = forward, or left without right), while
     * PLAYER_INPUT declares the keys one tick early.
     */
    public volatile boolean paddleLeft;
    public volatile boolean paddleRight;
    /** true if a STEER_BOAT arrived after the last VEHICLE_MOVE: the paddles belong to the next one. */
    public volatile boolean paddleFresh;
    /** Type name of the block under the centre of the boat, sampled by the main thread ("" when not in a boat). */
    public volatile String vehicleGround = "";

    // ---------- vehicle steering (no saddle) ----------
    public static final int CONTROL_UNKNOWN = -1;
    public static final int CONTROL_NO = 0;
    public static final int CONTROL_YES = 1;
    /** Can the player steer the vehicle they are on? Sampled by the main thread every tick. */
    public volatile int vehicleControl = CONTROL_UNKNOWN;
    /** Last instant (ms) in which they could steer it. */
    public volatile long vehicleControlAt;
    public volatile String vehicleTypeName = "";
    /** What is missing to steer it (for the alert). */
    public volatile String vehicleMissing = "";
    /**
     * for a saddled pig or strider ridden in front, the hotbar slots (bit 0 = slot 0 ... bit 8) and the
     * off hand (bit 9) that hold the stick that steers it, sampled by the main thread; 0 for any other vehicle.
     */
    public volatile int vehicleStickSlots;
    /** Jump key pressed (input packet, 1.21.2+). */
    public volatile boolean inputJump;
    /** Sprint key pressed (input packet, 1.21.2+). */
    public volatile boolean inputSprint;

    // =====================================================================
    //  v4 - sampling on the player's BOUNDING BOX, at BOTH positions
    //
    //  Everything that follows is written by the WorldSampler (main thread, every
    //  tick) looking both at the position the server has already accepted and at
    //  the last position that arrived from Netty. Packets are judged on
    //  Netty BEFORE the main thread processes them: with a single position the
    //  sample was always 1-3 ticks late, and that was the common cause of
    //  almost all the fly and simulation false positives.
    //
    //  The "special" conditions (water, cobweb, ladder...) are stored as the
    //  INSTANT of the last time they were seen: the engine considers them
    //  active for a short window afterwards, so a one-tick skew between
    //  the two threads does not turn into an accusation.
    // =====================================================================

    /** Last time (ms) with water inside the bounding box (also waterlogged blocks, seagrass/kelp, bubbles). */
    public volatile long lastWaterAt;
    /**
     * 0.12.1: the special blocks around, captured while the packets are silent, to judge the burst that
     * arrives afterwards (see {@link NearbySpecials}). Null almost always.
     */
    public volatile NearbySpecials nearby;
    /** Main thread only: since when the silence has been over (to throw away the map). */
    public long nearbyQuietSince;
    public volatile long lastLavaAt;
    public volatile long lastClimbableAt;
    public volatile long lastWebAt;
    public volatile long lastPowderSnowAt;
    public volatile long lastBerryBushAt;
    public volatile long lastBubbleAt;
    /**
     * 0.12.1 (26.2): last time the player was above a geyser (potent sulfur with an open column above: it adds 0.2
     * to the vertical velocity every tick, on the client too, after the player's tick). Not in either engine's model.
     */
    public volatile long lastGeyserAt;
    /** Honey block in contact (sliding down the walls). */
    public volatile long lastHoneyAt;
    /** Slime, bed or honey under the feet (bounce / reduced jump). */
    public volatile long lastBounceAt;
    public volatile long lastSoulSandAt;
    /** Resting on an ENTITY (boat, shulker, happy ghast): it moves under the feet. */
    public volatile long lastEntitySupportAt;
    /** A piston moved blocks near the player. */
    public volatile long lastPistonAt;
    /** A wall in contact in any direction (horizontal collision possible). */
    public volatile long lastWallAt;
    /** Scaffolding or powder snow under the feet (supports that depend on context). */
    public volatile long lastSoftSupportAt;

    /** Friction of the block that governs the movement: minimum and maximum among the candidates. */
    public volatile double frictionMin = 0.6;
    public volatile double frictionMax = 0.6;

    // ---------- attributes (read by the main thread, held for one ping) ----------
    /** MOVEMENT_SPEED without the sprint modifier (0.1 base). */
    public volatile double attrSpeed = 0.1;
    /**
     * 0.12.1 (physics phase 2): the recent minimum of MOVEMENT_SPEED (without sprint). Different from attrSpeed
     * while the speed is changing: freezing in powder snow lowers it every tick (the server sends it to the
     * client one ping later), potions and plugins. The exact engine tries the whole range.
     */
    public volatile double attrSpeedMin = 0.1;
    /** SNEAKING_SPEED (0.3 base, Swift Sneak raises it). */
    public volatile double attrSneak = 0.3;
    /** JUMP_STRENGTH (0.42 base). */
    public volatile double attrJump = 0.42;
    /** Recent minimum and maximum GRAVITY (0.08 base). */
    public volatile double attrGravityMin = 0.08;
    public volatile double attrGravityMax = 0.08;
    /** STEP_HEIGHT (0.6 base). */
    public volatile double attrStep = 0.6;
    /** BLOCK_INTERACTION_RANGE (4.5 base, 5 in creative). */
    public volatile double attrBlockRange = 4.5;
    /** SCALE (1.0 base). */
    public volatile double attrScale = 1.0;
    /**
     * 0.12.1 (physics phase 2): WATER_MOVEMENT_EFFICIENCY (Depth Strider) and MOVEMENT_EFFICIENCY (Soul Speed),
     * recent minimum and maximum (0 base). Different from each other = just changed: the exact engine stays silent.
     */
    public volatile double attrWaterEffMin;
    public volatile double attrWaterEffMax;
    public volatile double attrMoveEffMin;
    public volatile double attrMoveEffMax;
    /**
     * 0.12.1 (26.2+): friction_modifier, air_drag_modifier and bounciness, recent minimum and maximum (1, 1 and 0 when
     * the server does not have them: 1.21.11 and 26.1). Minimum and maximum differ = it changed just now.
     */
    public volatile double attrFrictionModMin = 1.0;
    public volatile double attrFrictionModMax = 1.0;
    public volatile double attrAirDragModMin = 1.0;
    public volatile double attrAirDragModMax = 1.0;
    public volatile double attrBouncinessMin;
    public volatile double attrBouncinessMax;
    /** 0.12.1 (physics phase 2): leather boots (powder snow) and Soul Speed on the boots. */
    public volatile boolean leatherBoots;
    public volatile boolean soulSpeed;
    /** v8.2: ENTITY_INTERACTION_RANGE (3.0 base), for the triggerbot. */
    public volatile double attrEntityRange = 3.0;
    /** v8.2: ATTACK_SPEED of the held item (4.0 bare-handed, 1.6 sword). */
    public volatile double attrAttackSpeed = 4.0;
    /**
     * v9.3: Knockback level of the held item. On 1.8 clients
     * every hit with Knockback slows down the attacker (x0.6), even several
     * times in the same tick; from 1.9 on the client does not know it and it does not count.
     */
    public volatile int heldKnockbackLevel;
    /** v9.3: spear in hand (1.21.11). 0.12: reach judges it with its own range (itemReach). */
    public volatile boolean heldSpear;
    /**
     * 0.12.1: the spear in hand has Lunge, the only hit that pushes the one who performs it (true even if the
     * server cannot tell). And the last time a spear was seen in hand: the slot change reaches the
     * sampler one tick after the hit.
     */
    public volatile boolean heldSpearLunge;
    public volatile long spearSeenAt;
    /**
     * 0.12.1: slowdown of the item in use (use_effects component, 1.21.11: 0.2 by default), the different values
     * seen in the two hands over the last pings + 300 ms. The exact engine tries them all.
     */
    public volatile float[] useSpeeds = {0.2F};
    /**
     * 0.12: attack range of the held item (attack_range component:
     * the spear 4.5), the maximum over the last pings + 300 ms (the client sees
     * item changes half a ping later; "attribute swapping"). 0 = no
     * item with its own range: attrEntityRange applies.
     */
    public volatile double itemReach;
    /** 0.12: hitbox margin of the same item (spear 0.125), recent maximum. */
    public volatile double itemReachMargin;
    /** v9.3: ATTACK_DAMAGE (with Weakness it can reach 0: no hit slowdown). */
    public volatile double attrAttackDamage = 1.0;
    /** v9.3: ATTACK_KNOCKBACK (if > 0 every hit slows down the attacker). */
    public volatile double attrAttackKnockback;
    /** v9.3: last held-item change seen by the server (ms): the client cooldown restarts. */
    public volatile long heldItemChangedAt;
    /** v9.3: type of the held item at the last sample (main thread). */
    public volatile String heldItemType = "";
    /** v8.2: low pose (swimming, gliding, sleeping; crawling is apart): eyes not at 1.62/1.27. */
    public volatile boolean lowPose;
    /**
     * {@link #lowPose} without the SWIMMING pose (gliding, sleeping, a spin attack...): the poses the exact
     * engine still skips. Swimming in water it judges itself.
     */
    public volatile boolean lowPoseNotSwimming;
    /**
     * the server's pose is the SWIMMING one with no liquid in the box: the player crawls (box 0.6 x 0.6,
     * eyes at 0.4). Sampled on the main thread every tick: the client changes pose up to a ping earlier.
     */
    public volatile boolean crawling;
    /**
     * the server's own Entity.isSwimming (its updateSwimming runs on the server player too, with the sprint
     * the client sent and the server's position): sampled every tick, up to a ping behind the client.
     */
    public volatile boolean serverSwimming;
    /** when {@link #serverSwimming} was first sampled or last changed (0 = never sampled: no answer). */
    public volatile long serverSwimChangedAt;
    /** when {@link #crawling} last changed (ms). */
    public volatile long crawlChangedAt;
    /**
     * the tridents in the two hands as the server has them now (see {@link RiptideHands}), sampled on the
     * main thread every tick. One immutable value, so the network thread never reads half of a change.
     */
    public volatile RiptideHands riptideHands = RiptideHands.NONE;
    /**
     * the server's pose is SPIN_ATTACK (box 0.6 x 0.6, eyes at 0.4). The client takes it from the server's
     * flag, so up to a ping later.
     */
    public volatile boolean spinPose;
    /**
     * last time (ms) a living entity was near a player who holds a Riptide trident or spins: the spin
     * bounces off the first one it touches (velocity x -0.2).
     */
    public volatile long livingNearAt;
    /** the weather and the rain columns around the player, for isInRain at a Riptide launch. */
    public volatile RainGrid rain = RainGrid.NONE;
    /** true if the attributes have been read at least once. */
    public volatile boolean attributesKnown;

    // ---------- effects ----------
    public volatile long lastLevitationAt;
    public volatile long lastSlowFallingAt;
    /**
     * Levitation and Slow Falling as the server has them now, sampled on the main thread every tick, with
     * the state before the last change and when it changed (the client gets a change up to a ping later). One
     * immutable value, so the network thread never reads half of a change.
     */
    public volatile VerticalEffects verticalEffects = VerticalEffects.NONE;
    /**
     * when Levitation runs out on the server (ms), from the ticks it had left at the last sample;
     * {@code Long.MAX_VALUE} = none or endless. A stronger Levitation that runs out over a weaker one goes back to the
     * weaker one with no Bukkit event, so the exact engine treats the time around this as an effect edge too.
     */
    public volatile long levitationEndsAt = Long.MAX_VALUE;
    /** Blindness active now (for sprint). */
    public volatile boolean blind;
    public volatile int foodLevel = 20;
    /** Since when hunger has been below the sprint threshold (0 = it is not). */
    public volatile long lowFoodSince;

    // ---------- elytra ----------
    /** Last time Bukkit saw the player gliding. */
    public volatile long lastGlideAt;
    /** The chest piece allows gliding (elytra). */
    public volatile boolean elytraWorn;
    /** the hotbar slots (bit 0 = slot 0 ... bit 8) that hold an axe, sampled by the main thread. */
    public volatile int hotbarAxes;
    /** v8: last time the server saw them with an item for gliding. */
    public volatile long lastElytraWornAt;
    /** Until when (ms) a rocket can push the player. */
    public volatile long fireworkUntil;
    /** Creative or spectator mode (general exemptions). */
    public volatile boolean creative;

    /** Instant at which the sampler last ran (diagnostics). */
    public volatile long sampledAt;

    /** On a ladder/climbable now, or up to 150 ms ago (skew between the threads). */
    public boolean onClimbableNowOrRecently() {
        return onClimbable || recent(lastClimbableAt, 150L);
    }

    /** In water now, or up to 150 ms ago. */
    public boolean inWaterNowOrRecently() {
        return inWater || recent(lastWaterAt, 150L);
    }

    /**
     * the sampler's Levitation amplifier (-1 = none; the server keeps it within 0..255) and Slow Falling,
     * every tick. A change keeps the previous state as {@link VerticalEffects#levitationBefore} and
     * {@link VerticalEffects#slowFallingBefore}.
     */
    public void sampleVerticalEffects(int levitation, boolean slowFalling, long now) {
        int amp = levitation < 0 ? -1 : Math.min(255, levitation);
        VerticalEffects v = verticalEffects;
        if (amp != v.levitation || slowFalling != v.slowFalling) {
            verticalEffects = new VerticalEffects(amp, slowFalling, v.levitation, v.slowFalling, now);
        }
    }

    /**
     * the per-tick sample, with the ticks left on Levitation ({@code -1} = none or endless), which sets
     * {@link #levitationEndsAt}.
     */
    public void sampleVerticalEffects(int levitation, boolean slowFalling, int levitationTicksLeft, long now) {
        sampleVerticalEffects(levitation, slowFalling, now);
        levitationEndsAt = levitation >= 0 && levitationTicksLeft >= 0 ? now + 50L * levitationTicksLeft : Long.MAX_VALUE;
    }

    /** see {@link #verticalEffects}. */
    public static final class VerticalEffects {
        public static final VerticalEffects NONE = new VerticalEffects(-1, false, -1, false, 0L);
        /** The Levitation amplifier now (0..255), -1 = none. */
        public final int levitation;
        public final boolean slowFalling;
        /** The state before the last change. */
        public final int levitationBefore;
        public final boolean slowFallingBefore;
        /** When the last change was sampled (ms), 0 = never. */
        public final long changedAt;

        public VerticalEffects(int levitation, boolean slowFalling, int levitationBefore, boolean slowFallingBefore,
                               long changedAt) {
            this.levitation = levitation;
            this.slowFalling = slowFalling;
            this.levitationBefore = levitationBefore;
            this.slowFallingBefore = slowFallingBefore;
            this.changedAt = changedAt;
        }

        /** True when something is on now or was on before the last change. */
        public boolean anyNowOrBefore() {
            return levitation >= 0 || slowFalling || levitationBefore >= 0 || slowFallingBefore;
        }
    }

    /**
     * the tridents in the two hands. For each hand: whether it holds a trident, the push of its Riptide
     * ({@code 0} = none, NaN = unknown: a datapack enchantment or a level whose push was never seen) and whether the
     * next damage breaks it (then the client does not launch).
     */
    public static final class RiptideHands {
        public static final RiptideHands NONE = new RiptideHands(false, 0.0F, false, false, 0.0F, false, 0L);
        public final boolean mainTrident;
        public final float mainForce;
        public final boolean mainBreaks;
        public final boolean offTrident;
        public final float offForce;
        public final boolean offBreaks;
        /** When the sampler last saw the hands change (ms), 0 = never. */
        public final long changedAt;

        public RiptideHands(boolean mainTrident, float mainForce, boolean mainBreaks, boolean offTrident,
                            float offForce, boolean offBreaks, long changedAt) {
            this.mainTrident = mainTrident;
            this.mainForce = mainForce;
            this.mainBreaks = mainBreaks;
            this.offTrident = offTrident;
            this.offForce = offForce;
            this.offBreaks = offBreaks;
            this.changedAt = changedAt;
        }

        public boolean trident(boolean off) {
            return off ? offTrident : mainTrident;
        }

        public float force(boolean off) {
            return off ? offForce : mainForce;
        }

        public boolean breaks(boolean off) {
            return off ? offBreaks : mainBreaks;
        }

        /** True when a hand holds a trident that may launch (an unknown push counts). */
        public boolean mayLaunch() {
            return mainTrident && mainForce != 0.0F || offTrident && offForce != 0.0F;
        }

        /** This sample, or a new one changed at {@code now} if a hand differs. */
        public RiptideHands next(boolean mainTrident, float mainForce, boolean mainBreaks, boolean offTrident,
                                 float offForce, boolean offBreaks, long now) {
            if (mainTrident == this.mainTrident && Float.compare(mainForce, this.mainForce) == 0
                    && mainBreaks == this.mainBreaks && offTrident == this.offTrident
                    && Float.compare(offForce, this.offForce) == 0 && offBreaks == this.offBreaks) {
                return this;
            }
            return new RiptideHands(mainTrident, mainForce, mainBreaks, offTrident, offForce, offBreaks, now);
        }
    }

    /**
     * isInRain for the Riptide launch. The client rains on a column when its rain level is over 0.2 and
     * the MOTION_BLOCKING heightmap leaves the feet or the head block open (plus sky and biome, which only make it
     * dry, so they are left out: a wrong "it rains" only adds the no-launch try).
     * <ul>
     * <li>{@code storm} / {@code playerWeather}: the world's storm and whether a per-player weather is set (then out
     * of model).</li>
     * <li>{@code settledAt}: when the weather had held for {@link #SETTLE_TICKS} server ticks (the server moves the
     * rain level by 0.01 a tick, so it is 0 or 1 from then on); 0 = not yet.</li>
     * <li>the 5 x 5 columns around ({@code cx}, {@code cz}): the highest MOTION_BLOCKING block, {@link #UNKNOWN} when
     * the chunk is not loaded, and since when it is so.</li>
     * </ul>
     */
    public static final class RainGrid {
        public static final int HALF = 2;
        public static final int SIZE = 2 * HALF + 1;
        public static final int SETTLE_TICKS = 100;
        public static final int UNKNOWN = Integer.MIN_VALUE;
        /** The margin on the edges of the columns and of the heights. */
        public static final double EDGE = 0.01;
        public static final RainGrid NONE = new RainGrid(false, false, 0L, 0, 0, null, null);
        public final boolean storm;
        public final boolean playerWeather;
        public final long settledAt;
        public final int cx;
        public final int cz;
        private final int[] top;
        private final long[] since;

        public RainGrid(boolean storm, boolean playerWeather, long settledAt, int cx, int cz, int[] top,
                        long[] since) {
            this.storm = storm;
            this.playerWeather = playerWeather;
            this.settledAt = settledAt;
            this.cx = cx;
            this.cz = cz;
            this.top = top;
            this.since = since;
        }

        /**
         * The grid sampled at {@code now} around ({@code cx}, {@code cz}), {@code tops} in the order of
         * {@link #index}: a column keeps its "since" from {@code before} when its top did not change. With
         * {@code tops} null only the weather is kept.
         */
        public static RainGrid sample(RainGrid before, boolean storm, boolean playerWeather, long settledAt, int cx,
                                      int cz, int[] tops, long now) {
            if (tops == null) {
                if (before != null && before.top == null && before.storm == storm
                        && before.playerWeather == playerWeather && before.settledAt == settledAt) {
                    return before;
                }
                return new RainGrid(storm, playerWeather, settledAt, cx, cz, null, null);
            }
            long[] since = new long[SIZE * SIZE];
            for (int dx = 0; dx < SIZE; dx++) {
                for (int dz = 0; dz < SIZE; dz++) {
                    int i = dx * SIZE + dz;
                    int x = cx - HALF + dx;
                    int z = cz - HALF + dz;
                    int was = before == null ? UNKNOWN : before.top(x, z);
                    since[i] = tops[i] != UNKNOWN && was == tops[i] ? before.since(x, z) : now;
                }
            }
            return new RainGrid(storm, playerWeather, settledAt, cx, cz, tops.clone(), since);
        }

        /** The index of column (x, z) in the grid, -1 outside or without columns. */
        public int index(int x, int z) {
            if (top == null) {
                return -1;
            }
            int dx = x - cx + HALF;
            int dz = z - cz + HALF;
            return dx < 0 || dx >= SIZE || dz < 0 || dz >= SIZE ? -1 : dx * SIZE + dz;
        }

        /** The highest MOTION_BLOCKING block of column (x, z), {@link #UNKNOWN} if not known. */
        public int top(int x, int z) {
            int i = index(x, z);
            return i < 0 ? UNKNOWN : top[i];
        }

        /** Since when column (x, z) has its top (ms), 0 if not known. */
        public long since(int x, int z) {
            int i = index(x, z);
            return i < 0 ? 0L : since[i];
        }

        /**
         * isInRain for feet at ({@code x}, {@code y}, {@code z}) with a box between {@code hMin} and {@code hMax}
         * tall: TRUE when it surely rains on every column the feet can be in, FALSE when it surely does not, null in
         * doubt. The client rains on a column when the top is under the head block: top &lt; floor(y + h).
         */
        public Boolean rainAt(double x, double y, double z, double hMin, double hMax, long now, long hold) {
            if (playerWeather || settledAt == 0L || now - settledAt < hold) {
                return null;
            }
            if (!storm) {
                return Boolean.FALSE;
            }
            int open = (int) Math.floor(y + hMin - EDGE);
            int covered = (int) Math.floor(y + hMax + EDGE);
            boolean allOpen = true;
            boolean allCovered = true;
            for (int bx = (int) Math.floor(x - EDGE); bx <= (int) Math.floor(x + EDGE); bx++) {
                for (int bz = (int) Math.floor(z - EDGE); bz <= (int) Math.floor(z + EDGE); bz++) {
                    int t = top(bx, bz);
                    long s = since(bx, bz);
                    if (t == UNKNOWN || s == 0L || now - s < hold) {
                        return null;
                    }
                    allOpen &= t < open;
                    allCovered &= t >= covered;
                }
            }
            return allOpen ? Boolean.TRUE : allCovered ? Boolean.FALSE : null;
        }
    }

    /** true if {@code at} is within {@code window} ms of now. */
    public static boolean recent(long at, long window) {
        return at != 0L && dev.prisma.ac.util.Clock.millis() - at <= window;
    }
}
