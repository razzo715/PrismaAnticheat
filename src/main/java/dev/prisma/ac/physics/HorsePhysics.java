package dev.prisma.ac.physics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * the exact engine for a horse, a donkey or a mule steered by its rider, the horse's counterpart of
 * {@link BoatPhysics}.
 *
 * <p>The client moves the horse and tells the server where it is (VEHICLE_MOVE), once per client tick. The engine
 * redoes that tick of the vanilla 1.21.11 horse from the previous position and compares. A horse is a
 * LivingEntity: friction, gravity, liquids, steps and the blocks that slow or trap are the player's code, and
 * {@link PlayerPhysics} redoes them here as it does for the player (the same methods, not a copy); so are the
 * currents and the bubble columns ({@link WorldForces}), with a mob's normalized current. What is the
 * horse's own is written here, read from the mapped 1.21.11 bytecode:
 * <ul>
 * <li>AbstractHorse.getRiddenInput: half the rider's strafe, a quarter of the rider's backward input; nothing
 * while it rears on the ground (that is the same as no keys, which is always tried);</li>
 * <li>tickRidden and executeRidersJump: the charged jump, when the horse starts its tick on the ground, with the
 * forward push of 0.4 times the charge when the rider pushes forward;</li>
 * <li>getRiddenSpeed and the friction-influenced speed: the MOVEMENT_SPEED attribute on the ground, a tenth of it
 * in the air;</li>
 * <li>maxUpStep: at least one block with a player steering;</li>
 * <li>floatInWaterWhileRidden: the horse floats up (0.04 a tick) with its rider in water deeper than 0.4;</li>
 * <li>Entity.getInputVector with the 1.21.11 sine table read with a double argument (the boat's).</li>
 * </ul>
 *
 * <h3>What is tried</h3>
 * The keys of the tick are the ones the rider declared one packet earlier (the horse ticks before its rider, so
 * it moves with the input of the previous client tick), then the current ones, then any of the nine key
 * combinations: none of them makes a horse faster than its own physics. The charge of a jump comes from the
 * jump packet; the horse's values (speed, jump strength, gravity, step, effects) are every set the main thread
 * saw in the last second and a half. Only a position that no combination explains is a miss.
 *
 * <h3>What is not judged</h3>
 * Whatever {@link PlayerPhysics} cannot redo (blocks out of model, a bubble column of unknown direction, a current or
 * a column a 26.x client may push by its own rules, {@link Tracker#world}), a block that changed
 * too recently for the client to have seen it, a move that leaves the world snapshot: those ticks are skipped,
 * never flagged. Entities are not known here: the caller names the reason and the tick is skipped. Only the
 * 1.21.11 horse has been read; skeleton and zombie horses, camels and llamas are not this engine's.
 *
 * <p>a pig steered with a carrot on a stick is the same LivingEntity.travelRidden with other inputs
 * ({@link Mount#steered}): {@link PigPhysics} gives its speed, this engine redoes its tick. A strider is the same,
 * with what is its own ({@link Mount#strider}, {@link StriderPhysics}): it stands on lava with no lava above, walks
 * on it as on the ground, floats up through deeper lava, and its speed depends on whether it is warm.
 */
public final class HorsePhysics {

    /** How far from the engine's position a tick may land. Wide on purpose until there are real recordings. */
    public static final double TOLERANCE = 1.0E-3;
    /** Judged ticks after a skipped one that may miss without a flag, while the speed is being found again. */
    public static final int WARMUP = 3;
    /** 1.21.11, the only horse that has been read. */
    public static final int PROTOCOL = 774;

    /** The three types this engine has been read for (the same AbstractHorse code); the others are not judged. */
    public static boolean isHorse(String type) {
        return "HORSE".equals(type) || "DONKEY".equals(type) || "MULE".equals(type);
    }

    private static final float RAD = 0.017453292F;
    /** What a realignment may move the position by at most: beyond, the tick is not trusted for the next one. */
    private static final double RESYNC_OFFSET = 0.1;
    /** The fall distance after a reset: unknown, so over the powder snow limit (2.5) and powder snow is skipped. */
    private static final double UNKNOWN_FALL = 3.0;

    /** How far ahead of the horse its snapshot goes at most (blocks, for two ticks). */
    private static final double SNAPSHOT_AHEAD = 16.0;
    /** What two ticks can add to a move across: a gallop's push and a jump's forward push. */
    private static final double SNAPSHOT_SIDE = 0.6;
    /** And up or down: the strongest jump, a step. */
    private static final double SNAPSHOT_UP = 1.8;
    /** The widest horse (1.3964844) with room to spare: what the snapshot is made for. */
    public static final double MAX_HALF_WIDTH = 0.75;
    public static final double MAX_HEIGHT = 1.7;

    private HorsePhysics() {
    }

    // =====================================================================
    //  The horse's own values
    // =====================================================================

    /** The values of one horse that the main thread reads, as the client has them. Immutable. */
    public static final class Mount {
        /** getRiddenSpeed: (float) MOVEMENT_SPEED. */
        public final float speed;
        public final double jumpStrength;
        public final double gravity;
        /** The STEP_HEIGHT attribute (the engine raises it to one block). */
        public final double stepHeight;
        /** EntityDimensions with the scale applied. */
        public final float width;
        public final float height;
        /** Effect amplifiers on the horse, -1 = none. */
        public final int jumpBoost;
        public final int levitation;
        public final boolean slowFalling;
        public final boolean dolphinsGrace;
        public final boolean weaving;
        public final double waterEfficiency;
        public final double movementEfficiency;
        /** The type is in the can_float_while_ridden tag. */
        public final boolean floats;
        /**
         * steered with an item (a pig and its carrot on a stick): the input is always straight ahead,
         * whatever the rider's keys, and there is no charged jump.
         */
        public final boolean steered;
        /**
         * a strider ({@link #STRIDER_WARM} or {@link #STRIDER_COLD}: the warmth its speed was taken
         * with), {@link #STRIDER_NONE} for any other mount.
         */
        public final int strider;

        public static final int STRIDER_NONE = 0;
        /** Warm (Strider.tick: lava at its feet, under it or touching it): not suffocating. */
        public static final int STRIDER_WARM = 1;
        /** Cold: suffocating, slower. */
        public static final int STRIDER_COLD = 2;

        public Mount(float speed, double jumpStrength, double gravity, double stepHeight, float width, float height,
                     int jumpBoost, int levitation, boolean slowFalling, boolean dolphinsGrace, boolean weaving,
                     double waterEfficiency, double movementEfficiency, boolean floats) {
            this(speed, jumpStrength, gravity, stepHeight, width, height, jumpBoost, levitation, slowFalling,
                    dolphinsGrace, weaving, waterEfficiency, movementEfficiency, floats, false, STRIDER_NONE);
        }

        private Mount(float speed, double jumpStrength, double gravity, double stepHeight, float width, float height,
                      int jumpBoost, int levitation, boolean slowFalling, boolean dolphinsGrace, boolean weaving,
                      double waterEfficiency, double movementEfficiency, boolean floats, boolean steered,
                      int strider) {
            this.speed = speed;
            this.jumpStrength = jumpStrength;
            this.gravity = gravity;
            this.stepHeight = stepHeight;
            this.width = width;
            this.height = height;
            this.jumpBoost = jumpBoost;
            this.levitation = levitation;
            this.slowFalling = slowFalling;
            this.dolphinsGrace = dolphinsGrace;
            this.weaving = weaving;
            this.waterEfficiency = waterEfficiency;
            this.movementEfficiency = movementEfficiency;
            this.floats = floats;
            this.steered = steered;
            this.strider = strider;
        }

        /** A vanilla horse with these values and no effects (for the bench). */
        public static Mount plain(float speed, double jumpStrength, float height) {
            return new Mount(speed, jumpStrength, 0.08, 1.0, 1.3964844F, height, -1, -1, false, false, false,
                    0.0, 0.0, true);
        }

        /** The same horse with other effects (for the bench). */
        public Mount withEffects(int jumpBoost, int levitation, boolean slowFalling, boolean dolphinsGrace) {
            return new Mount(speed, jumpStrength, gravity, stepHeight, width, height, jumpBoost, levitation,
                    slowFalling, dolphinsGrace, weaving, waterEfficiency, movementEfficiency, floats, steered, strider);
        }

        /** The same horse with another speed (for the bench). */
        public Mount withSpeed(float newSpeed) {
            return new Mount(newSpeed, jumpStrength, gravity, stepHeight, width, height, jumpBoost, levitation,
                    slowFalling, dolphinsGrace, weaving, waterEfficiency, movementEfficiency, floats, steered, strider);
        }

        /** the same values steered with an item, at this ridden speed (see {@link PigPhysics}). */
        public Mount steered(float riddenSpeed) {
            return steered(riddenSpeed, strider);
        }

        /**
         * the same values steered with an item, at this ridden speed, as a strider with this warmth
         * ({@link #STRIDER_NONE} for a pig; see {@link StriderPhysics}).
         */
        public Mount steered(float riddenSpeed, int striderMode) {
            return new Mount(riddenSpeed, jumpStrength, gravity, stepHeight, width, height, jumpBoost, levitation,
                    slowFalling, dolphinsGrace, weaving, waterEfficiency, movementEfficiency, floats, true,
                    striderMode);
        }

        PlayerPhysics.Env env() {
            PlayerPhysics.Env env = new PlayerPhysics.Env();
            env.protocol = PROTOCOL;
            env.speed = speed;
            env.jumpStrength = jumpStrength;
            env.gravity = gravity;
            // LivingEntity.maxUpStep: Math.max(STEP_HEIGHT, 1.0F) with a player steering (a horse and a pig)
            env.stepHeight = Math.max((float) stepHeight, 1.0F);
            env.jumpBoost = jumpBoost;
            env.levitation = levitation;
            env.slowFalling = slowFalling;
            env.dolphinsGrace = dolphinsGrace;
            env.weaving = weaving;
            env.waterEfficiency = waterEfficiency;
            env.movementEfficiency = movementEfficiency;
            // the currents and the bubble columns push it as a mob (Tracker.world can turn them off)
            env.mover = PlayerPhysics.Env.MOB;
            env.bubbles = true;
            return env;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Mount)) {
                return false;
            }
            Mount m = (Mount) o;
            return Float.compare(speed, m.speed) == 0 && Double.compare(jumpStrength, m.jumpStrength) == 0
                    && Double.compare(gravity, m.gravity) == 0 && Double.compare(stepHeight, m.stepHeight) == 0
                    && Float.compare(width, m.width) == 0 && Float.compare(height, m.height) == 0
                    && jumpBoost == m.jumpBoost && levitation == m.levitation && slowFalling == m.slowFalling
                    && dolphinsGrace == m.dolphinsGrace && weaving == m.weaving
                    && Double.compare(waterEfficiency, m.waterEfficiency) == 0
                    && Double.compare(movementEfficiency, m.movementEfficiency) == 0 && floats == m.floats
                    && steered == m.steered && strider == m.strider;
        }

        @Override
        public int hashCode() {
            int h = Float.floatToIntBits(speed);
            h = 31 * h + Double.hashCode(jumpStrength);
            h = 31 * h + Double.hashCode(gravity);
            h = 31 * h + Float.floatToIntBits(width) + 7 * Float.floatToIntBits(height);
            h = 31 * h + jumpBoost * 3 + levitation * 5 + (slowFalling ? 1 : 0) + (dolphinsGrace ? 2 : 0)
                    + (steered ? 4 : 0) + strider * 8;
            return h;
        }
    }

    /**
     * PlayerRideableJumping.getPlayerJumpPendingScale: the charge of a jump sent with the given power (0-100).
     * A negative power is taken as 0, as AbstractHorse.onPlayerJump does.
     */
    public static float jumpScale(int power) {
        int p = Math.max(0, power);
        return p >= 90 ? 1.0F : 0.4F + 0.4F * (float) p / 90.0F;
    }

    // =====================================================================
    //  The verdict of one tick
    // =====================================================================

    public static final class Verdict {
        public final boolean judged;
        public final boolean flag;
        /** Missed while the speed was being found again: not a flag. */
        public final boolean warming;
        /** Distance from the closest engine position (NaN when not compared). */
        public final double offset;
        /** How far beyond the allowed distance (0 without a flag). */
        public final double excess;
        /** The keys and charge that landed closest: forward, strafe, jump charge (NaN when not compared). */
        public final float forward;
        public final float strafe;
        public final float jump;
        /** Why the tick was not judged, or what the flag is. */
        public final String reason;
        /** the values whose tick landed closest (null when not compared). */
        public final Mount mount;

        private Verdict(boolean judged, boolean flag, boolean warming, double offset, double excess, float forward,
                        float strafe, float jump, String reason, Mount mount) {
            this.judged = judged;
            this.flag = flag;
            this.warming = warming;
            this.offset = offset;
            this.excess = excess;
            this.forward = forward;
            this.strafe = strafe;
            this.jump = jump;
            this.reason = reason;
            this.mount = mount;
        }

        private static Verdict skipped(String reason) {
            return new Verdict(false, false, false, Double.NaN, 0.0, Float.NaN, Float.NaN, Float.NaN, reason, null);
        }
    }

    /** The tick cannot be redone. {@code foreign}: something outside the blocks may move the horse. */
    private static final class Skip extends RuntimeException {
        final boolean foreign;

        Skip(String reason, boolean foreign) {
            super(reason, null, false, false);
            this.foreign = foreign;
        }
    }

    // =====================================================================
    //  One horse: packet after packet
    // =====================================================================

    /** The engine's memory for one rider's horse. A new horse, or a teleport, needs {@link #reset()}. */
    public static final class Tracker {

        private static final float[] AXIS = {1.0F, 0.0F, -1.0F};

        private final double tolerance;
        /** what the reasons name: {@link #HORSE}, {@link #PIG} or {@link #STRIDER}. */
        private final int kind;

        public static final int HORSE = 0;
        public static final int PIG = 1;
        public static final int STRIDER = 2;
        private boolean placed;
        private double px;
        private double py;
        private double pz;
        private boolean moved;
        private double dx;
        private double dy;
        private double dz;
        /** The horse's state the engine is sure of at the start of the next tick; null while it is being found. */
        private PlayerPhysics.State certain;
        private int warm;
        /** The keys the rider had declared when the last VEHICLE_MOVE arrived (the ones of the next horse tick). */
        private boolean keysKnown;
        private float keysForward;
        private float keysStrafe;
        /** The charge the horse holds for its next tick on the ground (playerJumpPendingScale), 0 = none. */
        private float pending;
        /** A jump the rider sent since the last VEHICLE_MOVE: it becomes the horse's charge after that move. */
        private float queued;
        /** The horse's values of the last ticks. */
        private List<Mount> mounts = Collections.emptyList();
        /** see {@link #world}. */
        private int fastLava = -1;
        private boolean forces = true;

        public Tracker() {
            this(TOLERANCE);
        }

        public Tracker(double tolerance) {
            this(tolerance, false);
        }

        public Tracker(double tolerance, boolean pig) {
            this(tolerance, pig ? PIG : HORSE);
        }

        /** with the reasons naming {@code kind} ({@link #HORSE}, {@link #PIG}, {@link #STRIDER}). */
        public Tracker(double tolerance, int kind) {
            this.tolerance = tolerance;
            this.kind = kind;
        }

        public void reset() {
            placed = false;
            moved = false;
            certain = null;
            warm = 0;
            pending = 0.0F;
            queued = 0.0F;
        }

        /** The rider sent a horse jump (START_JUMPING_WITH_HORSE) with this power (0-100). */
        public void jump(int power) {
            queued = jumpScale(power);
        }

        /** The horse's values the main thread saw in the last ticks (at least one). */
        public void mounts(List<Mount> list) {
            mounts = list == null ? Collections.<Mount>emptyList() : list;
        }

        /**
         * the rider's world for the next packets: how fast its lava is ({@link PlayerPhysics.Env#fastLava},
         * -1 unknown: a lava current is out of the model) and whether the client's rules for currents and bubble
         * columns are known ({@code false}: a 26.x client on 1.21.11 rules, both stay out of the model).
         */
        public void world(int fastLava, boolean forcesKnown) {
            this.fastLava = fastLava;
            this.forces = forcesKnown;
        }

        /**
         * One VEHICLE_MOVE: the horse's position and yaw after its tick.
         *
         * @param keysKnown whether the rider's keys are known (PLAYER_INPUT); {@code forward}/{@code strafe} are
         *                  the keys declared up to now (+1 forward/left, -1 backward/right)
         * @param w         the blocks around the horse (null: not judged)
         * @param now       the time of the packet, for the blocks that just changed
         * @param hold      how long a changed block stays in doubt (the ping plus a margin)
         * @param skip      the caller's reason not to judge this tick, or null
         */
        public Verdict step(double x, double y, double z, float yaw, boolean keysKnown, float forward, float strafe,
                            CollisionSnapshot w, long now, long hold, String skip) {
            if (Double.isNaN(x + y + z) || Double.isInfinite(x + y + z) || Float.isNaN(yaw) || Float.isInfinite(yaw)) {
                reset();
                return Verdict.skipped(dev.prisma.ac.gui.Lang.t("posizione non valida", "invalid position"));
            }
            if (!placed) {
                placed = true;
                px = x;
                py = y;
                pz = z;
                remember(keysKnown, forward, strafe);
                return Verdict.skipped(dev.prisma.ac.gui.Lang.t("primo pacchetto", "first packet"));
            }
            double mx = x - px;
            double my = y - py;
            double mz = z - pz;
            // a horse that starts its tick on the ground spends its charge (tickRidden), whatever it was
            boolean groundBefore = certain != null && certain.onGround;
            Verdict verdict;
            if (skip != null) {
                verdict = lose(skip);
            } else if (w == null) {
                verdict = lose(dev.prisma.ac.gui.Lang.t("nessuna fotografia del mondo", "no world snapshot"));
            } else if (mounts.isEmpty()) {
                verdict = lose(kind == STRIDER ? dev.prisma.ac.gui.Lang.t("valori dello strider non letti",
                        "strider values not read")
                        : kind == PIG ? dev.prisma.ac.gui.Lang.t("valori del maiale non letti", "pig values not read")
                        : dev.prisma.ac.gui.Lang.t("valori del cavallo non letti", "horse values not read"));
            } else if (!moved) {
                verdict = lose(dev.prisma.ac.gui.Lang.t("primo spostamento", "first move"));
            } else {
                verdict = judge(x, y, z, yaw, w, now, hold);
            }
            if (verdict.judged ? usedGround : groundBefore) {
                pending = 0.0F;
            }
            if (queued > 0.0F) {
                // the rider's jump came after the horse's tick of this packet: the next tick holds it
                pending = queued;
                queued = 0.0F;
            }
            px = x;
            py = y;
            pz = z;
            dx = mx;
            dy = my;
            dz = mz;
            moved = true;
            remember(keysKnown, forward, strafe);
            return verdict;
        }

        private void remember(boolean known, float forward, float strafe) {
            keysKnown = known;
            keysForward = forward;
            keysStrafe = strafe;
        }

        /** The last judged candidate started on the ground (its charge, if any, is spent). */
        private boolean usedGround;

        private Verdict lose(String reason) {
            certain = null;
            warm = WARMUP;
            return Verdict.skipped(reason);
        }

        private Verdict judge(double x, double y, double z, float yaw, CollisionSnapshot w, long now, long hold) {
            double mx = x - px;
            double my = y - py;
            double mz = z - pz;
            PlayerPhysics.Result best = null;
            PlayerPhysics.State bestStart = null;
            double bestOffset = Double.MAX_VALUE;
            float bestForward = Float.NaN;
            float bestStrafe = Float.NaN;
            float bestJump = Float.NaN;
            Mount bestMount = null;
            String unknown = null;
            String bubbleOut = null;
            try {
                float halfWidth = 0.0F;
                float height = 0.0F;
                for (Mount m : mounts) {
                    halfWidth = Math.max(halfWidth, m.width / 2.0F);
                    height = Math.max(height, m.height);
                }
                // the columns whose direction is known push (as for the player); the others stay out
                CollisionSnapshot fw = forces ? w.bubbleView() : w;
                scan(new double[]{px - halfWidth, py, pz - halfWidth, px + halfWidth, py + height, pz + halfWidth},
                        mx, my, mz, fw, now, hold);
                search:
                for (Mount m : mounts) {
                    // a strider sees the lava it stands on, and moves at the speed of its warmth
                    CollisionSnapshot mw = m.strider != Mount.STRIDER_NONE ? fw.striderView() : fw;
                    if (m.strider != Mount.STRIDER_NONE && certain != null) {
                        int warmth = striderWarmth(m, mw);
                        if (warmth != Mount.STRIDER_NONE && warmth != m.strider) {
                            continue;
                        }
                    }
                    PlayerPhysics.Env env = m.env();
                    // the rider's world; a block changed later than the client can have it is out of model
                    env.fastLava = fastLava;
                    env.flowChangedAfter = now - hold;
                    env.bubbles = forces;
                    for (PlayerPhysics.State start : starts(m, mw)) {
                        for (float[] keys : keys(m)) {
                            for (float charge : charges(m)) {
                                PlayerPhysics.Result r = tick(start, keys[0], keys[1], yaw, charge, m, env, mw);
                                if (r.outOfModel != null) {
                                    unknown = r.outOfModel;
                                    if (r.bubbleOut) {
                                        bubbleOut = r.outOfModel;
                                    }
                                    continue;
                                }
                                double ox = x - r.after.x;
                                double oy = y - r.after.y;
                                double oz = z - r.after.z;
                                double offset = Math.sqrt(ox * ox + oy * oy + oz * oz);
                                if (offset < bestOffset) {
                                    bestOffset = offset;
                                    best = r;
                                    bestStart = start;
                                    bestForward = keys[0];
                                    bestStrafe = keys[1];
                                    bestJump = charge;
                                    bestMount = m;
                                }
                                if (bestOffset <= tolerance) {
                                    break search;
                                }
                            }
                        }
                    }
                }
            } catch (Skip e) {
                return lose(e.getMessage());
            } catch (PlayerPhysics.OutOfModel e) {
                return lose(e.getMessage());
            }
            if (best == null) {
                return lose(unknown != null ? unknown
                        : dev.prisma.ac.gui.Lang.t("nessuna prova possibile", "nothing to try"));
            }
            if (bubbleOut != null) {
                // a candidate left the model in a bubble column while another stayed in (as ExactEngine):
                // the one that stayed may carry the wrong velocity into the next ticks. Skipped, never flagged
                return lose(bubbleOut);
            }
            usedGround = bestStart.onGround;
            if (bestOffset <= tolerance) {
                certain = adopt(best, x, y, z, mx, my, mz);
                warm = 0;
                return new Verdict(true, false, false, bestOffset, 0.0, bestForward, bestStrafe, bestJump, null,
                        bestMount);
            }
            if (unknown != null) {
                return lose(unknown);
            }
            // the closest tick, brought to where the client is, is the next start; too far, the next start is guessed
            // again from the move. Unless a bubble column pushed it: the column pushes after the move, so a
            // speed guessed from the move misses it until the mount leaves the column, while the pushed tick ends at
            // the column's speed whatever the start (its share of the start is what adopt corrects)
            certain = bestOffset <= RESYNC_OFFSET || best.bubbled ? adopt(best, x, y, z, mx, my, mz) : null;
            if (warm > 0) {
                warm--;
                return new Verdict(true, false, true, bestOffset, 0.0, bestForward, bestStrafe, bestJump,
                        dev.prisma.ac.gui.Lang.t("velocita' ancora da ritrovare", "speed still being found"), bestMount);
            }
            return new Verdict(true, true, false, bestOffset, bestOffset - tolerance, bestForward, bestStrafe, bestJump,
                    kind == STRIDER ? dev.prisma.ac.gui.Lang.t("lo strider non e' dove lo porta la sua fisica",
                            "the strider is not where its physics takes it")
                            : kind == PIG ? dev.prisma.ac.gui.Lang.t("il maiale non e' dove lo porta la sua fisica",
                            "the pig is not where its physics takes it")
                            : dev.prisma.ac.gui.Lang.t("il cavallo non e' dove lo porta la sua fisica",
                            "the horse is not where its physics takes it"), bestMount);
        }

        /**
         * The next start from the closest tick, brought to where the client is: the offset goes into the velocity
         * as much as the tick-end velocity depends on the starting one (as {@link ExactEngine} does).
         */
        private static PlayerPhysics.State adopt(PlayerPhysics.Result best, double x, double y, double z, double mx,
                                                 double my, double mz) {
            PlayerPhysics.State next = best.after.copy();
            next.vx += (x - best.after.x) * best.alignX;
            next.vy += (y - best.after.y) * best.alignY;
            next.vz += (z - best.after.z) * best.alignZ;
            if (best.slowFallFlip != 0.0 && best.alignY != 0.0 && !(best.slowFallFalling && my > 0.0)
                    && (my <= 0.0) != best.slowFallFalling) {
                next.vy += best.slowFallFlip;
            }
            if (next.onGround && y - best.after.y > 1.0E-3) {
                next.onGround = false;
                next.onGroundNoBlocks = false;
                next.hasSupport = false;
            }
            next.x = x;
            next.y = y;
            next.z = z;
            return next;
        }

        /**
         * Strider.tick, before the strider's travel: warm when the block at its feet or the one it stands
         * on (getOnPosLegacy) is lava, or when it touched lava at the start of its previous tick (getFluidHeight
         * still holds the previous baseTick's heights). From the sure start only; {@link Mount#STRIDER_NONE} when it
         * cannot be told (the previous start outside the snapshot, a block out of model): both are tried.
         */
        private int striderWarmth(Mount m, CollisionSnapshot w) {
            PlayerPhysics.State s = certain.copy();
            s.x = px;
            s.y = py;
            s.z = pz;
            try {
                if ("LAVA".equals(PlayerPhysics.cellFeet(s, w).name)
                        || "LAVA".equals(PlayerPhysics.onPosLegacyCell(s, w).name)) {
                    return Mount.STRIDER_WARM;
                }
                PlayerPhysics.State previous = new PlayerPhysics.State();
                previous.x = px - dx;
                previous.y = py - dy;
                previous.z = pz - dz;
                PlayerPhysics.Fluids fl = PlayerPhysics.fluids(previous, m.width, m.height, w, PROTOCOL, forces);
                return fl.lava && fl.lavaHeight > 0.0 ? Mount.STRIDER_WARM : Mount.STRIDER_COLD;
            } catch (PlayerPhysics.OutOfModel e) {
                return Mount.STRIDER_NONE;
            }
        }

        /** The states to start the tick from: the sure one, or the ones the last move allows. */
        private List<PlayerPhysics.State> starts(Mount m, CollisionSnapshot w) {
            List<PlayerPhysics.State> list = new ArrayList<>();
            if (certain != null) {
                PlayerPhysics.State s = certain.copy();
                s.x = px;
                s.y = py;
                s.z = pz;
                list.add(s);
                return list;
            }
            // After a free move the speed is the move itself times what the tick end took off it: on the ground the
            // block's friction times 0.91, in the air 0.91 and gravity. The warm-up ticks correct the rest.
            // An axis that hit a block was zeroed.
            int stuck = PlayerPhysics.stuckAt(w, px, py, pz, m.width, m.height);
            for (int ground = 0; ground < 2; ground++) {
                PlayerPhysics.State probe = new PlayerPhysics.State();
                probe.x = px;
                probe.y = py;
                probe.z = pz;
                probe.onGround = ground == 0;
                float f1 = 0.91F;
                if (probe.onGround) {
                    try {
                        f1 = PlayerPhysics.cellBelow(probe, w).friction * 0.91F;
                    } catch (PlayerPhysics.OutOfModel e) {
                        f1 = 0.546F;
                    }
                }
                double[] xs = dx == 0.0 ? new double[]{0.0} : new double[]{dx * f1, 0.0};
                double[] zs = dz == 0.0 ? new double[]{0.0} : new double[]{dz * f1, 0.0};
                for (double vx : xs) {
                    for (double vz : zs) {
                        PlayerPhysics.State s = probe.copy();
                        s.onGroundNoBlocks = s.onGround;
                        s.fallDistance = UNKNOWN_FALL;
                        s.vx = vx;
                        s.vz = vz;
                        s.vy = s.onGround ? -m.gravity * 0.98 : (dy - m.gravity) * 0.98;
                        PlayerPhysics.restartStuck(s, stuck, m.weaving);
                        list.add(s);
                    }
                }
            }
            return list;
        }

        /** One entry for an item-steered mount: its keys do not move it. */
        private static final List<float[]> NO_KEYS = Collections.singletonList(new float[]{0.0F, 0.0F});
        private static final float[] NO_CHARGE = {0.0F};

        /** The keys to try: the declared ones first, then every combination. */
        private List<float[]> keys(Mount m) {
            if (m.steered) {
                return NO_KEYS;
            }
            List<float[]> list = new ArrayList<>(11);
            if (keysKnown) {
                list.add(new float[]{keysForward, keysStrafe});
            }
            for (float f : AXIS) {
                for (float s : AXIS) {
                    if (keysKnown && f == keysForward && s == keysStrafe) {
                        continue;
                    }
                    list.add(new float[]{f, s});
                }
            }
            return list;
        }

        /** The charges to try: the one the horse holds, then none (an item-steered mount never jumps). */
        private float[] charges(Mount m) {
            if (m.steered) {
                return NO_CHARGE;
            }
            return pending > 0.0F ? new float[]{pending, 0.0F} : new float[]{0.0F};
        }
    }

    // =====================================================================
    //  One horse tick
    // =====================================================================

    /**
     * The horse tick from {@code start}: Entity.baseTick (liquids), LivingEntity.aiStep (the small speeds), then
     * travelRidden: the rider's input, tickRidden (the charged jump), travel, the blocks' effects. With
     * {@link PlayerPhysics.Env#bubbles} the currents ({@link WorldForces#push}) and the bubble columns of a snapshot
     * seen through {@link CollisionSnapshot#bubbleView} push it as they push any mob.
     *
     * @param forward the rider's forward key (+1, 0, -1) in the horse's tick
     * @param strafe  the rider's strafe key (+1 left, 0, -1 right)
     * @param yaw     the horse's yaw (the rider's, as tickRidden sets it)
     * @param charge  the jump charge the horse holds (playerJumpPendingScale), 0 = none
     */
    public static PlayerPhysics.Result tick(PlayerPhysics.State start, float forward, float strafe, float yaw,
                                            float charge, Mount m, CollisionSnapshot w) {
        return tick(start, forward, strafe, yaw, charge, m, m.env(), w);
    }

    static PlayerPhysics.Result tick(PlayerPhysics.State start, float forward, float strafe, float yaw, float charge,
                                     Mount m, PlayerPhysics.Env env, CollisionSnapshot w) {
        PlayerPhysics.State s = start.copy();
        double startX = s.x;
        double startY = s.y;
        double startZ = s.z;
        boolean wet = false;
        PlayerPhysics.Trace k = new PlayerPhysics.Trace();
        try {
            double width = m.width;
            double height = m.height;
            // getFluidJumpThreshold: the horse's eyes are well above 0.4
            double jumpThreshold = 0.4;
            // the rider: shift dismounts, sprint and items do not touch the horse
            PlayerPhysics.Input in = new PlayerPhysics.Input();
            in.forward = forward;
            in.strafe = strafe;
            in.yaw = yaw;

            // ---- Entity.baseTick: liquids, at tick start ----
            // with env.bubbles the currents are in the model: water, then lava, push as for any mob
            boolean forces = env.bubbles;
            PlayerPhysics.Fluids fl = PlayerPhysics.fluids(s, width, height, w, PROTOCOL, forces);
            if (forces && fl.water) {
                WorldForces.push(s, width, height, w, env, true);
            }
            if (forces && fl.lava) {
                WorldForces.push(s, width, height, w, env, false);
            }
            wet = fl.water || fl.lava;
            k.special |= wet;
            if (fl.water) {
                s.fallDistance = 0.0;
            }

            // ---- LivingEntity.aiStep: the small speeds (the horse itself never "jumps") ----
            s.noJumpDelay = 0;
            if (Math.abs(s.vx) < 0.003) {
                s.vx = 0.0;
            }
            if (Math.abs(s.vy) < 0.003) {
                s.vy = 0.0;
            }
            if (Math.abs(s.vz) < 0.003) {
                s.vz = 0.0;
            }
            if (m.slowFalling || m.levitation >= 0) {
                s.fallDistance = 0.0;
            }

            float xxa;
            float zza;
            if (m.steered) {
                // ---- travelRidden: Pig.getRiddenInput is (0, 0, 1), straight ahead whatever the keys ----
                xxa = 0.0F;
                zza = 1.0F;
            } else {
                // ---- travelRidden: AbstractHorse.getRiddenInput (LocalPlayer's xxa / zza, then the horse's share) ----
                float[] rider = PlayerPhysics.input(in, env, new PlayerPhysics.Variant(0, false, false, false));
                xxa = rider[0] * 0.5F;
                zza = rider[1] <= 0.0F ? rider[1] * 0.25F : rider[1];
            }

            // ---- tickRidden: the charged jump, on the ground ----
            if (s.onGround && charge > 0.0F) {
                float power = (float) m.jumpStrength * charge * PlayerPhysics.jumpFactor(s, w)
                        + (m.jumpBoost >= 0 ? 0.1F * ((float) m.jumpBoost + 1.0F) : 0.0F);
                k.special |= PlayerPhysics.jumpFactor(s, w) != 1.0F;
                s.vy = (double) power;
                k.y = 0.0;
                if (zza > 0.0F) {
                    float sin = BoatPhysics.sin((double) (yaw * RAD));
                    float cos = BoatPhysics.cos((double) (yaw * RAD));
                    s.vx += (double) (-0.4F * sin * charge);
                    s.vz += (double) (0.4F * cos * charge);
                }
            }

            // ---- LivingEntity.travel ----
            climbing(s, w);
            float drag;
            double dragY;
            PlayerPhysics.Move mv;
            // shouldTravelInFluid is false for a strider whose feet are in lava (canStandOnFluid), even
            // when it touches water too: it walks as on the ground
            boolean strider = m.strider != Mount.STRIDER_NONE;
            // out of the water at tick start the water current pushes again after the move
            // (LivingEntity.checkFallDamage); a strider in lava skips it (Strider.checkFallDamage: isInLava)
            boolean pushAfter = forces && !fl.water && !(strider && fl.lava && fl.lavaHeight > 0.0);
            if (wet && !(strider && PlayerPhysics.cellFeet(s, w).fluid == CellInfo.LAVA_FLUID)) {
                // travelInFluid
                boolean falling = s.vy <= 0.0;
                double oldY = s.y;
                double gravity = PlayerPhysics.effectiveGravity(env, falling);
                if (fl.water) {
                    float slow = 0.8F;
                    float speed = 0.02F;
                    float walker = (float) m.waterEfficiency;
                    if (!s.onGround) {
                        walker *= 0.5F;
                    }
                    if (walker > 0.0F) {
                        slow += (0.54600006F - slow) * walker;
                        speed += (m.speed - speed) * walker;
                    }
                    if (m.dolphinsGrace) {
                        slow = 0.96F;
                    }
                    moveRelative(s, speed, xxa, zza, yaw);
                    mv = PlayerPhysics.move(s, in, env, width, height, w);
                    PlayerPhysics.afterMove(k, mv);
                    climbing(s, w);
                    s.vx *= (double) slow;
                    s.vy *= (double) 0.8F;
                    s.vz *= (double) slow;
                    PlayerPhysics.fluidFalling(s, gravity, falling, false);
                    drag = slow;
                    dragY = (double) 0.8F;
                    k.x *= (double) slow;
                    k.y *= dragY;
                    k.z *= (double) slow;
                } else {
                    moveRelative(s, 0.02F, xxa, zza, yaw);
                    mv = PlayerPhysics.move(s, in, env, width, height, w, pushAfter);
                    PlayerPhysics.afterMove(k, mv);
                    if (fl.lavaHeight <= jumpThreshold) {
                        s.vx *= 0.5;
                        s.vy *= (double) 0.8F;
                        s.vz *= 0.5;
                        PlayerPhysics.fluidFalling(s, gravity, falling, false);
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
                // jumpOutOfFluid
                if (s.horizontalCollision && PlayerPhysics.isFree(s, s.vx, s.vy + (double) 0.6F - s.y + oldY, s.vz,
                        width, height, w, false, PROTOCOL)) {
                    s.vy = (double) 0.3F;
                    k.y = 0.0;
                }
                // AbstractHorse.travelInFluid: floatInWaterWhileRidden (the water at tick start)
                if (fl.water && m.floats && fl.waterHeight > jumpThreshold) {
                    s.vy += (double) 0.04F;
                }
            } else {
                // travelInAir: getFrictionInfluencedSpeed, getFlyingSpeed (a tenth of the speed with a player
                // steering: AbstractHorse and, for the pig, LivingEntity)
                float friction = s.onGround ? PlayerPhysics.cellBelow(s, w).friction : 1.0F;
                float f1 = friction * 0.91F;
                float speed = s.onGround ? m.speed * (0.21600002F / (friction * friction * friction)) : m.speed * 0.1F;
                moveRelative(s, speed, xxa, zza, yaw);
                mv = PlayerPhysics.move(s, in, env, width, height, w, pushAfter);
                PlayerPhysics.afterMove(k, mv);
                climbing(s, w);
                boolean falling = s.vy <= 0.0;
                double d0;
                if (m.levitation >= 0) {
                    d0 = s.vy + (0.05 * (double) (m.levitation + 1) - s.vy) * 0.2;
                    k.y *= 0.8;
                } else {
                    d0 = s.vy - PlayerPhysics.effectiveGravity(env, falling);
                    k.fallingUsed = falling;
                    k.fallFlip = PlayerPhysics.effectiveGravity(env, falling)
                            - PlayerPhysics.effectiveGravity(env, !falling);
                }
                float vDrag = 0.98F;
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

            // ---- LivingEntity.aiStep: applyEffectsFromBlocks ----
            PlayerPhysics.effects(s, in, env, mv, width, height, w, k);
            if (strider && fl.lava && fl.lavaHeight > 0.0) {
                // ---- Strider.floatStrider, after its whole tick (isInLava: the lava at tick start) ----
                int bx = CollisionSnapshot.floor(s.x);
                int by = CollisionSnapshot.floor(s.y);
                int bz = CollisionSnapshot.floor(s.z);
                if (s.y > (double) by + 0.5 - (double) 1.0E-5F
                        && PlayerPhysics.cell(w, bx, by + 1, bz).fluid != CellInfo.LAVA_FLUID) {
                    PlayerPhysics.setOnGround(s, width, w);
                } else {
                    s.vx *= 0.5;
                    s.vy = s.vy * 0.5 + 0.05;
                    s.vz *= 0.5;
                    drag *= 0.5F;
                    dragY *= 0.5;
                    k.x *= 0.5;
                    k.y *= 0.5;
                    k.z *= 0.5;
                    k.fallFlip *= 0.5;
                }
            }
            return new PlayerPhysics.Result(s, s.x - startX, s.y - startY, s.z - startZ, null, drag, dragY, wet, k);
        } catch (PlayerPhysics.OutOfModel out) {
            PlayerPhysics.Trace fallback = new PlayerPhysics.Trace();
            fallback.x = 0.91F;
            fallback.y = 0.98F;
            fallback.z = 0.91F;
            // or left after a column pushed in the tick (see Result.bubbleOut)
            fallback.bubbleOut = out.bubble || k.bubbled;
            return new PlayerPhysics.Result(s, s.x - startX, s.y - startY, s.z - startZ, out.getMessage(), 0.91F,
                    (double) 0.98F, wet, fallback);
        }
    }

    /**
     * LivingEntity.onClimbable holds for a horse too (handleOnClimbable, the 0.2 against a wall): the feet in a ladder,
     * a vine or scaffolding are not redone, the tick is skipped.
     */
    private static void climbing(PlayerPhysics.State s, CollisionSnapshot w) {
        if (PlayerPhysics.onClimbable(s, w)) {
            throw new PlayerPhysics.OutOfModel(dev.prisma.ac.gui.Lang.t("cavallo su una scala", "horse on a ladder"));
        }
    }

    /** Entity.moveRelative / getInputVector, with the 1.21.11 sine of a double argument. */
    private static void moveRelative(PlayerPhysics.State s, float speed, float xxa, float zza, float yaw) {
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
        float f = BoatPhysics.sin((double) (yaw * RAD));
        float f1 = BoatPhysics.cos((double) (yaw * RAD));
        s.vx += rx * (double) f1 - rz * (double) f;
        s.vz += rz * (double) f1 + rx * (double) f;
    }

    // =====================================================================
    //  What cannot be redone
    // =====================================================================

    /**
     * Looks at every cell the tick can touch: the horse's box swept along the client's move, one more cell around.
     * The blocks the player's physics cannot redo stop the tick on their own; here only the snapshot's edge, the
     * cells not loaded, the blocks that just changed and the ones that move by themselves.
     */
    private static void scan(double[] box, double mx, double my, double mz, CollisionSnapshot w, long now,
                             long hold) {
        double[] r = PlayerPhysics.expandTowards(box, mx, my, mz);
        int x0 = CollisionSnapshot.floor(r[0] - PlayerPhysics.EPS);
        int y0 = CollisionSnapshot.floor(r[1] - 0.001) - 1;
        int z0 = CollisionSnapshot.floor(r[2] - PlayerPhysics.EPS);
        int x1 = CollisionSnapshot.floor(r[3] + PlayerPhysics.EPS);
        int y1 = CollisionSnapshot.floor(r[4] + 0.001);
        int z1 = CollisionSnapshot.floor(r[5] + PlayerPhysics.EPS);
        if (x1 - x0 > 4096 || y1 - y0 > 4096 || z1 - z0 > 4096
                || !w.covers(x0 - 1, y0 - 1, z0 - 1, x1 + 1, y1 + 1, z1 + 1)) {
            throw new Skip(dev.prisma.ac.gui.Lang.t("fuori dalla fotografia del mondo", "outside the world snapshot"), false);
        }
        String doubt = null;
        for (int x = x0 - 1; x <= x1 + 1; x++) {
            for (int y = y0 - 1; y <= y1 + 1; y++) {
                for (int z = z0 - 1; z <= z1 + 1; z++) {
                    CellInfo c = w.get(x, y, z);
                    if (c.has(CellInfo.COMPLEX) || c.name.endsWith("SHULKER_BOX")) {
                        // a piston at work or a shulker box opening moves the horse by itself
                        throw new Skip(dev.prisma.ac.gui.Lang.t("blocco fuori modello (", "out-of-model block (") + c.name + ")", true);
                    }
                    if (doubt != null) {
                        continue;
                    }
                    if (c.has(CellInfo.UNKNOWN)) {
                        doubt = dev.prisma.ac.gui.Lang.t("chunk non caricato", "chunk not loaded");
                        continue;
                    }
                    long at = w.changedAt(x, y, z);
                    if (at != 0L && now - at < hold) {
                        throw new Skip(dev.prisma.ac.gui.Lang.t("blocco appena cambiato", "block just changed"), true);
                    }
                    if (x >= x0 && x <= x1 && y >= y0 && y <= y1 && z >= z0 && z <= z1 && c.has(CellInfo.BUBBLE)) {
                        doubt = dev.prisma.ac.gui.Lang.t("colonna di bolle", "bubble column");
                    }
                }
            }
        }
        if (doubt != null) {
            throw new Skip(doubt, false);
        }
    }

    // =====================================================================
    //  The blocks to copy for the next packets
    // =====================================================================

    /**
     * Main thread: the blocks the next two ticks of a horse can touch, for a horse last heard at (x, y, z) after a
     * move of (mx, my, mz): the box swept along two moves like the last one, with room for a gallop's push and the
     * strongest jump, two cells around and three below. A move that leaves it is skipped, never flagged.
     */
    public static CollisionSnapshot snapshot(BlockSource source, double x, double y, double z, double mx, double my,
                                             double mz, long now, CollisionSnapshot previous) {
        double ax = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * mx));
        double ay = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * my));
        double az = Math.max(-SNAPSHOT_AHEAD, Math.min(SNAPSHOT_AHEAD, 2.0 * mz));
        double side = MAX_HALF_WIDTH + SNAPSHOT_SIDE;
        return CollisionSnapshot.buildBox(source,
                CollisionSnapshot.floor(x + Math.min(0.0, ax) - side) - 2,
                CollisionSnapshot.floor(y + Math.min(0.0, ay) - SNAPSHOT_UP - 0.001) - 3,
                CollisionSnapshot.floor(z + Math.min(0.0, az) - side) - 2,
                CollisionSnapshot.floor(x + Math.max(0.0, ax) + side) + 2,
                CollisionSnapshot.floor(y + Math.max(0.0, ay) + MAX_HEIGHT + SNAPSHOT_UP + 0.001) + 2,
                CollisionSnapshot.floor(z + Math.max(0.0, az) + side) + 2,
                now, previous);
    }
}
