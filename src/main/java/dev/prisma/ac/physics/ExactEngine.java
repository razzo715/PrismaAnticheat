package dev.prisma.ac.physics;

import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.MovementUpdate;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.prediction.Prediction;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 0.12.1: the exact engine (phase 1), modeled on Grim. One per player, Netty thread.
 *
 * <h3>The difference from the old engine</h3>
 * The old engine computes the MAXIMUM the player can do and flags only what exceeds it: a fly, a speed or a
 * strafe tuned to stay just below that maximum gets through. This one instead replays the client's tick
 * ({@link PlayerPhysics}) with the keys the client declared (input packet, 1.21.2+), the surrounding world
 * ({@link CollisionSnapshot}) and the state of the previous tick, and compares the predicted position with the
 * one that arrived. The offset is the advantage: if a client goes 3% faster, the offset is that 3%.
 *
 * <h3>Candidates</h3>
 * Where the server cannot know for sure what happened in the client, every possibility is tried and the
 * closest one wins: the server's pushes (knockback, explosions) within their transaction window, the tick in
 * which shift was just pressed or released, the item just used or released (with the slowdown of each item in
 * the two hands). The key rules, instead, are a single set per client version: one more candidate is also one
 * more margin for cheats.
 *
 * <h3>The state</h3>
 * The position restarts every tick from the client's; the velocity stays the one predicted by the winning
 * candidate (the cheat cannot "move the base"). After a tick that cannot be judged (water, ladders,
 * teleport...) the velocity is derived from the observed movement and the first ticks are not judged, until
 * the state realigns.
 */
public final class ExactEngine {

    /**
     * Offset beyond which the velocity realigns to the observed movement (a hole in the model). Below it the
     * predicted velocity is kept, like Grim: a jump 0.46 high instead of 0.42 is off by 0.04 at EVERY tick of
     * the jump, not just the first.
     */
    private static final double RESYNC_OFFSET = 0.1;
    /**
     * 0.12.1: inside the window of a push (where physics does not judge) the velocity already realigns from this
     * offset. It used to be 0.1 there too: a jump in the knockback tick (jump reset) modeled 0.02-0.06 wrong
     * stayed in the predicted velocity and, once the window closed, the rest of the jump piled up "rise" until
     * a flag.
     */
    private static final double PUSH_ALIGN = 0.001;
    /**
     * 0.12.1: beyond this offset the pushes of the WIDE window are also tried (20 movements from sending, as
     * the old engine does for the vertical): on a real server transactions can be out of phase. If one
     * explains the movement within this same offset, the tick is not judged.
     */
    private static final double LOOSE_TRY = 0.01;
    /** swimming and not swimming closer than this are a tie (the flag stays unknown). */
    private static final double SWIM_TIE = 1.0e-6;
    /** ticks simulated ahead for the edge timing */
    private static final int EDGE_TICKS = 6;
    /** Ticks not judged after a realignment. */
    private static final int WARMUP = 3;
    /**
     * Entity pushing (Entity.push): each pushable entity in contact adds at most 0.05 per horizontal axis to the
     * client's velocity, at the end of its tick, so it shows up in the next movement. Instead of skipping the tick,
     * that much horizontal error per axis is allowed for each entity in contact (at most {@link #MAX_PUSHERS}), and
     * the part it explains goes into the velocity: pushes do not pile up, and whatever goes beyond them still counts.
     * Solid entities (boats, shulkers, happy ghasts: the client collides with them or stands on them) stay out of
     * the model, for a ping after the server last saw one in contact.
     */
    private static final double PUSH_PER_ENTITY = 0.05;
    private static final int MAX_PUSHERS = 4;
    /** The horizontal slack of the tick being judged (entity pushes), per axis; read by the search. */
    private double pushSlack;
    /** Entities in contact seen recently: the client meets them up to a ping after the server's sample. */
    private int heldPushers;
    private long heldPushersAt;
    /** When the server last saw a solid entity in contact (0 = never). */
    private long heldSolidAt;
    /**
     * 0.12.1 (phase 2): the old engine's reasons that the exact engine can replay on its own (still liquids,
     * ladders, cobwebs, bushes, powder snow, honey, slime and beds, soul sand, scaffolding). The cells it cannot
     * replay yet (bubble columns of unknown direction, scaffolding whose state is unknown...) it recognizes by itself
     * from the snapshot.
     */
    private static final java.util.Set<String> HANDLED = java.util.Set.of("acqua", "lava", "scala", "ragnatela",
            "neve polverosa", "cespuglio", "miele", "rimbalzo", "blocco speciale", "impalcatura", "scaffolding",
            // the same reasons when the plugin speaks English (the old engine's reasons are localized)
            "water", "ladder", "cobweb", "powder snow", "berry bush", "honey", "bounce", "special block",
            // the old engine realigning after its own unjudgeable ticks: this one has its own realignment
            "riallineamento", "realignment",
            // Levitation (the old engine's reason is localized)
            "levitazione", "levitation",
            // bubble columns of known direction (the old engine's reason is localized)
            "colonna di bolle", "bubble column");

    /** The verdict of a tick. */
    public static final class Result {
        public final boolean judged;
        public final double offset;
        public final double horizontal;
        /** Signed vertical: positive = the client is higher than predicted. */
        public final double vertical;
        public final String reason;
        public final String variant;
        /** The client declares ground and the physics does not, or the other way round. */
        public final boolean groundMismatch;
        /** 0.12.1: movements since the last push window (0 = inside; to understand flags after a knockback). */
        public final int sincePush;
        /**
         * 0.12.1: the client rose by as much as a jump and the engine did not predict it: why (key, ground,
         * delay between jumps, movements since the resync). Null in the other cases. Goes into the physics alert.
         */
        public String jumpHint;
        /** 0.12.1 (phase 2): the winning candidate went through a special block or liquid (PlayerPhysics). */
        public boolean special;
        /**
         * a tick of a Riptide launch or of its spin, judged with the launch push: riptidephysics judges
         * it, physics does not (and the clean-tick readers skip it).
         */
        public boolean riptide;
        /**
         * the release tick of a launch the engine is sure of (no guess): the push happens once per
         * launch, so riptidephysics weighs an offense on this tick more ({@code launchWeight}).
         */
        public boolean riptideLaunch;
        /** a tick of the spin window the winning candidate explained with the launch's push. */
        public boolean riptidePushed;
        /**
         * 0.12.1: the horizontal error (reported minus predicted) and the predicted horizontal displacement, in
         * blocks. PhysicsCheck uses them to count only the error that takes the player FARTHER than physics
         * allows ({@code shorterWeight}). Zero on unjudged ticks.
         */
        public double errX;
        public double errZ;
        public double predX;
        public double predZ;

        Result(boolean judged, double offset, double horizontal, double vertical, String reason, String variant,
               boolean groundMismatch, int sincePush) {
            this.judged = judged;
            this.offset = offset;
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.reason = reason;
            this.variant = variant;
            this.groundMismatch = groundMismatch;
            this.sincePush = sincePush;
        }

        static Result skip(String reason, int sincePush) {
            return new Result(false, 0.0, 0.0, 0.0, reason, null, false, sincePush);
        }
    }

    private PlayerPhysics.State state;
    private int warmup;
    /**
     * Ticks during which the delay between one jump and the next (10 ticks while holding) is not known: after a
     * realignment the engine does not know when the client last jumped, and jump/no jump are both candidates.
     */
    private int jumpUnknown;
    /** The client does not send its keys (1.21.1): they are tried (see keyCandidates). */
    private boolean keysUnknown;
    /**
     * Keys unknown (1.21.1): the other candidates of the last judged tick that ended it where the winner did, with
     * another velocity; they are more starting states for the next tick. On a ladder, a vine or
     * scaffolding the game rewrites the vertical velocity after the move (1.21.1 bytecode,
     * LivingEntity.handleRelativeFrictionAndCalculateMovement: {@code (horizontalCollision || jumping) &&
     * onClimbable()} gives vy 0.2), so W against the ladder, the jump and no key end the tick in the same place, and
     * only the next tick tells them apart. Before, only the other jump key was kept: W against the ladder won the tie
     * (it is tried first) and the client that let go of the keys and slid down, or held shift, was flagged
     * "(discesa)". Empty for clients that send their keys.
     */
    private List<PlayerPhysics.State> sameSpot = java.util.Collections.emptyList();
    /** at most this many alternatives are kept (the cost of the next tick). */
    private static final int MAX_SAME_SPOT = 4;
    /** two candidates end in the same place within this (see Search.samePlace). */
    private static final double SAME_PLACE = 1.0e-7;
    /**
     * still ticks a 1.21.1 client may have played before a movement without sending its position, tried
     * when nothing explains the movement as one tick (1.21.1 bytecode, LocalPlayer.sendPosition: the position goes out
     * only if it is more than 2e-4 from the last one sent, or 20 ticks after it; a tick that only turned sends a
     * rotation, one that only changed onGround a status, and the engine sees neither). Without the tick end the
     * server counts one tick per position: at rest on slime or a bed the velocity flips every tick while the client
     * stays put, and on a ladder with shift it decays, so the movement after a rest looked wrong.
     */
    private static final int MAX_UNSENT = 2;
    /** (2e-4)^2, the squared distance from the last position sent that makes a 1.21.1 client send it. */
    private static final double UNSENT_MOVE_SQ = 4.0e-8;
    /** Still being validated: the key search for 1.21.1 clients runs only with -Dprisma.physics121=true. */
    private static final boolean KEYS_121 = Boolean.getBoolean("prisma.physics121");
    /** 0.12.1: judged or realignment movements since the last resync */
    private int sinceResync = 1000;
    private boolean prevShift;
    /** {@link MovementContext#sneakChanges} at the last movement (shift changed since, if different). */
    private int sneakChangesAtMove;
    /**
     * the pose of the last simulated movement, from the engine's own geometry ({@link
     * PlayerPhysics#crawlFit}): 0 unknown (after a resync), 1 standing or crouching, 2 crawling.
     */
    private int lastPose;
    /**
     * the pose of the movement just seen, for the combat checks (their eyes): 0 unknown (not judged), 1
     * standing or crouching, 2 crawling, 3 a pose change (both poses tried). Network thread.
     */
    public volatile int crawlPose;
    /** the sprint flag of the previous movement, to see a sprint start. */
    private boolean prevPacketSprinting;
    /**
     * a sprint started while crawling. LocalPlayer.canStartSprinting wants !isMovingSlowly, so a vanilla
     * client cannot start one (a sprint already on is kept): the crawling candidates run without it until the sprint
     * stops or the player stands up.
     */
    private boolean crawlSprintBlocked;
    /** the poses the next Search tries (false standing or crouching, true crawling). */
    private boolean[] searchPoses = {false};
    /** the crawling candidates of the next Search run without sprint (see crawlSprintBlocked). */
    private boolean crawlNoSprint;
    /** crawling always has the sneak speed (LocalPlayer.isMovingSlowly). */
    private static final boolean[] ALWAYS_SLOW = {true};
    private static final boolean[] ONLY_FALSE = {false};
    private static final boolean[] ONLY_TRUE = {true};
    private static final boolean[] FALSE_TRUE = {false, true};
    /**
     * how far the eyes or the feet may be from the reported position for the water tests (a client that
     * moved less than 2e-4 does not send it): closer to a block or surface edge the answer is unknown.
     */
    private static final double SWIM_MARGIN = 2.5e-4;
    /**
     * how long the server's own swimming flag (MovementContext.serverSwimming) must have said "no" before
     * an unknown flag (lastSwim 0) stops trying "was swimming": the server runs updateSwimming too, with the sprint
     * the client sent, up to a ping behind. A sprint in shallow water (the eyes never under) ends in the same place
     * as a swimmer there, so only this tells them apart.
     */
    private static final long SWIM_SERVER_QUIET = 1500L;
    /**
     * the swimming flag of the last judged tick (Entity.updateSwimming): 0 unknown (after a resync), 1
     * no, 2 yes. With it on, the next tick has the 0.6 box (Player.updatePlayerPose) and keeps swimming while in
     * water with sprint.
     */
    private int lastSwim;
    /** the start of the previous movement (where its baseTick looked at the eyes), when it had one tick. */
    private double lastFromX;
    private double lastFromY;
    private double lastFromZ;
    private boolean hasLastFrom;
    /** the eye height of the previous movement's box (NaN when that movement was not judged). */
    private float lastEye = Float.NaN;
    /**
     * the previous movement may have had the Riptide spin pose (SPIN_ATTACK: eyes at 0.4) while a candidate
     * with another box won (in the air they move alike): its eyes were at 0.4 or at {@link #lastEye}.
     */
    private boolean lastEyeSpin;
    /** what the next Search knows about the swimming flag (set by judge before the candidates). */
    private boolean swimSprintPrev;
    private Boolean swimEyeBefore;
    /**
     * {@link #swimEyeBefore} is unknown only because of the spin pose: the winner's eyes were out of the
     * water, the spin pose's were not. The sprint is tried both ways (see poseTries).
     */
    private boolean swimEyeSpin;
    private Boolean swimFeet;
    private boolean swimAttack;
    private boolean swimWasPossible;

    /**
     * one pose of a tick: the swimming flag of the tick before ({@code was}: the 0.6 box), the box, the
     * swimming flag of this tick, whether the box touches water, the sneak speeds to try and whether sprint is off.
     */
    private static final class PoseTry {
        final boolean was;
        final boolean crawl;
        final boolean crouchBox;
        final boolean swim;
        /** the 0.6 box out of water (Player.isVisuallyCrawling): the sneak speed, no sprint start */
        final boolean visualCrawl;
        final boolean[] slows;
        final boolean noSprint;
        /** the Riptide spin pose (SPIN_ATTACK: the 0.6 box of the tick before, eyes 0.4) */
        final boolean spin;

        PoseTry(boolean was, boolean crawl, boolean crouchBox, boolean swim, boolean visualCrawl, boolean[] slows,
                boolean noSprint) {
            this(was, crawl, crouchBox, swim, visualCrawl, slows, noSprint, false);
        }

        PoseTry(boolean was, boolean crawl, boolean crouchBox, boolean swim, boolean visualCrawl, boolean[] slows,
                boolean noSprint, boolean spin) {
            this.was = was;
            this.crawl = crawl;
            this.crouchBox = crouchBox;
            this.swim = swim;
            this.visualCrawl = visualCrawl;
            this.slows = slows;
            this.noSprint = noSprint;
            this.spin = spin;
        }
    }

    /**
     * receives the edge timing of the keys (EdgeTimingCheck). Network thread, like the engine.
     */
    public interface EdgeListener {
        /** Shift pressed: k = ticks before the box would lose its support without it ({@link EdgeTiming}). */
        void onShiftStart(int k);

        /** A block placed (the place packet arrived before this tick's movement). */
        void onPlace();

        /** Shift released, {@code sincePlace} client ticks after the last placement (-1: none yet). */
        void onShiftRelease(int sincePlace);

        /** A jump from the ground: k = ticks before the box would lose its support without jumping. */
        void onJump(int k);
    }

    private EdgeListener edgeListener;
    private long engineTicks;
    private int seenPlaces;
    private long lastPlaceTick = Long.MIN_VALUE;
    /** set by judge() for this tick: k of a shift start, k of a jump (UNKNOWN / none) */
    private int shiftK;
    private int jumpK;
    private boolean jumped;

    public void setEdgeListener(EdgeListener listener) {
        this.edgeListener = listener;
    }

    /**
     * the yaw the client moved with, read from the acceleration of its keys (MoveFixCheck). Called for
     * every movement the engine sees, after the verdict. Network thread, like the engine.
     */
    public interface YawListener {
        void onMove(YawSample s);
    }

    /** one movement as MoveFixCheck needs it. The same object every time (no allocations). */
    public static final class YawSample {
        /** The packet's yaw (the vanilla client moves with it in the same tick). */
        public float yaw;
        /** The keys: +1 forward (W), +1 left (A). For a client that does not send them, the engine's best guess. */
        public float forward;
        public float strafe;
        /** The client declared its keys (1.21.2+). */
        public boolean keysKnown;
        /** The engine judged this movement (any verdict). */
        public boolean judged;
        /**
         * A judged movement the yaw can be read from: one tick, movement keys pressed, no server push, no entity
         * push, nothing special around (liquids, ladders, cobwebs, slime...), and enough acceleration.
         */
        public boolean clean;
        /** The horizontal acceleration of the keys in this tick (blocks per tick); NaN when not computed. */
        public double accel;
        /** The horizontal error of the prediction (blocks); NaN when not computed. */
        public double error;
        /**
         * Degrees from the packet's yaw to the yaw that explains the movement (positive: a larger yaw); 0 when the
         * prediction already matches; NaN when no turn of the keys explains the error.
         */
        public double gap;
    }

    private YawListener yawListener;
    private final YawSample yawSample = new YawSample();
    /** below this horizontal error the packet's yaw explains the movement. */
    private static final double FIT_EXACT = 1.0e-5;
    /** below this acceleration of the keys the direction is too uncertain to read a yaw from it. */
    private static final double FIT_MIN_ACCEL = 0.004;
    /** a turn keeps the length: the observed acceleration within 5% of the predicted one. */
    private static final double FIT_SCALE = 0.05;
    /** the turned candidate must remove at least 90% of the error (or leave less than FIT_REST_ABS). */
    private static final double FIT_REST = 0.1;
    private static final double FIT_REST_ABS = 1.0e-4;

    public void setYawListener(YawListener listener) {
        this.yawListener = listener;
    }
    /** 0.12.1 (phase 2): the client declared ground in the previous movement (slime bounce phase). */
    private boolean prevClaimGround;
    /**
     * 0.12.1 (phase 2): judged ticks that stay "special" after a special one. The old engine reads the world one
     * tick (or two) late: after the slime bounce, the rise of the following tick, which no longer touches anything
     * special, was a 0.658 step for it (step A).
     */
    private int specialTicks;
    /** 0.12.1: movements since the last push window */
    private int sincePush = 1000;
    private boolean lastUsing;
    private long usingChangedAt;
    /** 0.12.1 (phase 2): Dolphin's Grace, Weaving and boots (leather, Soul Speed), and when they changed. */
    private int envBits = -1;
    private long envChangedAt;
    private volatile long useSignalAt;
    private volatile Result last;
    /** 0.12.1: the changes the client has made to its world and the server not yet (digging, placements). */
    private final ClientEdits edits = new ClientEdits();
    private static volatile boolean bugLogged;
    private final Stats stats = new Stats();

    /** Netty: a USE or RELEASE_USE packet (the item in use may change in this tick). */
    public void onUseSignal() {
        useSignalAt = Clock.millis();
    }

    /** the push of each Riptide level when the server does not know it yet (levels I-III by default). */
    private static final float[] UNKNOWN_FORCES = {1.5F, 2.25F, 3.0F};
    private static final float[] NO_FORCES = {0.0F};
    /** the spin lasts 20 ticks (LivingEntity.autoSpinAttackTicks). */
    private static final long SPIN_WINDOW = 1000L;
    /**
     * a 1.21.11+ client counted this many ticks of use or fewer did not launch (TridentItem.releaseUsing
     * wants 10; one tick of margin on the count).
     */
    private static final int SHORT_USE = 8;
    /**
     * riptidephysics is on. Off, the engine does exactly what it did before: the spin is skipped as the
     * old engine says ("tridente") and no launch is tried.
     */
    private volatile boolean riptideModel;
    /**
     * the hand of the last USE_ITEM (true: off hand) and the client ticks (TickEnd) since then, -1 when no
     * use is going on.
     */
    private volatile boolean useOff;
    private volatile int useTickEnds = -1;
    /**
     * a RELEASE_USE the next movement has not read yet: the ticks of use counted (-1: no USE_ITEM seen),
     * the hand, and whether a TickEnd came after it (the release was not in the movement's tick).
     */
    private volatile boolean releasePending;
    private volatile int releaseTicks = -1;
    private volatile boolean releaseOff;
    private volatile boolean releaseTickEnd;
    /** when the held item may have changed (slot change, swap with the off hand); 0 = never. */
    private volatile long heldChangedAt;
    /**
     * the release read by the movement {@link #decidedFor} (see {@link #decideRelease}): the pushes to try
     * (null: surely no launch, or no release), whether the engine could not tell, the end of the spin with the ping
     * margin (ms).
     */
    private MovementUpdate decidedFor;
    private float[] decidedForces;
    private boolean decidedGuess;
    private long decidedUntil;
    /** the transaction ping (ms) in {@link #decidedUntil}'s margin. */
    private long decidedPing;
    /** until when (ms) a Riptide spin may be going on in the client; 0 = none. */
    private long riptideUntil;
    /** the spin of the window already bounced off a living entity (it ends there). */
    private boolean spinBounced;
    /** when the server's pose was SPIN_ATTACK last (ms). */
    private long spinPoseAt;
    /**
     * what the next Search tries: the launch pushes (0 = no launch), whether the launch is uncertain (a
     * tick only it could explain is skipped), the spin pose and the bounce off a living entity.
     */
    private float[] searchRiptides = NO_FORCES;
    private boolean searchRiptideGuess;
    private boolean searchSpin;
    private boolean searchBounce;

    /** riptidephysics on or off (PlayerData, before every movement). */
    public void setRiptideModel(boolean on) {
        riptideModel = on;
    }

    /** riptidephysics models the launch (the sampler then takes the snapshot of a Riptide player). */
    public boolean riptideModel() {
        return riptideModel;
    }

    /** Netty: a USE_ITEM packet (the use of an item starts in this client tick). */
    public void onUseItem(boolean offHand) {
        useOff = offHand;
        useTickEnds = 0;
    }

    /** Netty: a TickEnd packet (1.21.2+: the end of a client tick). */
    public void onTickEnd() {
        int n = useTickEnds;
        if (n >= 0) {
            useTickEnds = Math.min(1000, n + 1);
        }
        if (releasePending) {
            releaseTickEnd = true;
        }
    }

    /** Netty: a RELEASE_USE packet (a Riptide launch comes in the same client tick). */
    public void onReleaseUse() {
        releaseTicks = useTickEnds;
        releaseOff = useOff;
        releaseTickEnd = false;
        releasePending = true;
        useTickEnds = -1;
    }

    /**
     * reads the RELEASE_USE before this movement, once, before the engines (PlayerData): whether the client
     * may have launched in this tick (TridentItem.releaseUsing: a Riptide trident in the hand of the use, used long
     * enough, water or rain), with riptidephysics on or off. The old engine's movement checks leave the launch alone
     * from this movement on (RiptideWindow); with riptidephysics on, this engine models it (judge).
     */
    public void decideRelease(PlayerData data, MovementUpdate u) {
        decidedFor = u;
        decidedForces = null;
        decidedGuess = false;
        decidedUntil = 0L;
        decidedPing = 0L;
        boolean released = releasePending;
        releasePending = false;
        if (!released) {
            return;
        }
        int relTicks = releaseTicks;
        boolean relOff = releaseOff;
        boolean relTickEnd = releaseTickEnd;
        physicsProtocol = data.getPhysicsProtocol();
        long now = Clock.millis();
        long ping = Math.max(0, data.getTransactionPing());
        long hold = ping + 300L;
        // the inputs judge gives it: this movement's start, and the previous one's (not updated yet)
        CollisionSnapshot w = PlayerPhysics.playerView(data.getCollisionSnapshot(), data.getPhysicsProtocol());
        float[] forces = releaseForces(data, data.getContext(), w, Math.max(1, u.getTicks()),
                u.getX() - u.getDeltaX(), u.getY() - u.getDeltaY(), u.getZ() - u.getDeltaZ(), lastFromX, lastFromY,
                lastFromZ, hasLastFrom, now, hold, relTicks, relOff, relTickEnd);
        if (forces != null) {
            decidedForces = forces;
            decidedGuess = releaseGuess;
            decidedUntil = now + SPIN_WINDOW + hold;
            decidedPing = ping;
        }
    }

    /** the release read by this movement may have launched the client (see {@link #decideRelease}). */
    public boolean releaseMayLaunch() {
        return decidedForces != null;
    }

    /** ... and the engine is sure of the launch conditions (use count, hand, water or rain). */
    public boolean releaseSure() {
        return decidedForces != null && !decidedGuess;
    }

    /**
     * the end of that launch's spin with the ping margin (ms), the transaction ping counted up to
     * {@code maxPing} (this engine's own spin window counts all of it).
     */
    public long releaseUntil(long maxPing) {
        return decidedUntil - Math.max(0L, decidedPing - maxPing);
    }

    /** the strongest push that launch may have had (blocks per tick; 0: no launch). */
    public float releasePush() {
        float max = 0.0F;
        if (decidedForces != null) {
            for (float f : decidedForces) {
                max = Math.max(max, f);
            }
        }
        return max;
    }

    /** the held item may have changed (slot change, swap with the off hand). Any thread. */
    public void onHeldItemMaybeChanged() {
        heldChangedAt = Clock.millis();
    }

    public Result getLast() {
        return last;
    }

    /** 0.12.1: from the network thread, the digging and placement packets (see ClientEdits). */
    public ClientEdits clientEdits() {
        return edits;
    }

    public Stats getStats() {
        return stats;
    }

    /** Bench only: every verdict with its movement. */
    public static volatile java.util.function.BiConsumer<Result, MovementUpdate> TRACE;

    /**
     * 0.12.1: the last observed movements, for the physics trace when physics flags:
     * position, keys, ground, jump delay before and after, verdict. A few numbers in fixed arrays (no allocations
     * per movement); network thread, read by the main thread only to write them into the trace.
     */
    private static final int TRAIL = 16;
    private final double[] trailY = new double[TRAIL];
    private final double[] trailDy = new double[TRAIL];
    private final double[] trailOffset = new double[TRAIL];
    private final int[] trailTicks = new int[TRAIL];
    private final int[] trailDelayBefore = new int[TRAIL];
    private final int[] trailDelayAfter = new int[TRAIL];
    private final int[] trailBits = new int[TRAIL];
    private final String[] trailWhat = new String[TRAIL];
    /** Horizontal: the displacement sent, the predicted one, the error; keys; entity-push slack. */
    private final double[] trailH = new double[TRAIL];
    private final double[] trailPredH = new double[TRAIL];
    private final double[] trailErrH = new double[TRAIL];
    private final float[] trailForward = new float[TRAIL];
    private final float[] trailSideways = new float[TRAIL];
    private final double[] trailPush = new double[TRAIL];
    private int trailNext;
    private long trailCount;
    /** The scale and the Weaving of the judgement in progress (for resync, which lacks the context). */
    private double seenScale = 1.0;
    private boolean seenWeaving;

    public Result run(PlayerData data, MovementUpdate update) {
        Result result;
        PlayerPhysics.State before = state;
        engineTicks += Math.max(1, update.getTicks());
        int places = edits.places();
        EdgeListener edge = edgeListener;
        if (places != seenPlaces) {
            seenPlaces = places;
            lastPlaceTick = engineTicks;
            if (edge != null) {
                edge.onPlace();
            }
        }
        shiftK = EdgeTiming.UNKNOWN;
        jumped = false;
        YawListener yawWatch = yawListener;
        if (yawWatch != null) {
            MovementContext yc = data.getContext();
            YawSample ys = yawSample;
            ys.yaw = yc.yaw;
            ys.forward = yc.inputForward;
            ys.strafe = yc.inputSideways;
            ys.keysKnown = data.isModernClient() && yc.inputKnown && !data.isBedrockClient();
            ys.judged = false;
            ys.clean = false;
            ys.accel = Double.NaN;
            ys.error = Double.NaN;
            ys.gap = Double.NaN;
        }
        try {
            result = judge(data, update);
        } catch (RuntimeException bug) {
            // an error in the new engine must not stop the other checks: the tick is not judged
            state = null;
            result = Result.skip(dev.prisma.ac.gui.Lang.t("errore del motore (", "engine error (") + bug.getClass().getSimpleName() + ")", sincePush);
            if (!bugLogged) {
                bugLogged = true;
                dev.prisma.ac.platform.Platform plugin = dev.prisma.ac.platform.Platform.get();
                if (plugin != null) {
                    plugin.logger().log(java.util.logging.Level.WARNING, dev.prisma.ac.gui.Lang.t("motore esatto: errore (una volta sola)", "exact engine: error (logged only once)"), bug);
                }
            }
        }
        java.util.function.BiConsumer<Result, MovementUpdate> trace = TRACE;
        if (trace != null) {
            trace.accept(result, update);
        }
        last = result;
        stats.record(result);
        trail(data, update, before, result);
        if (yawWatch != null) {
            yawSample.judged = result.judged;
            yawWatch.onMove(yawSample);
        }
        boolean shiftNow = data.getContext().packetSneaking;
        if (edge != null) {
            if (shiftNow && !prevShift) {
                edge.onShiftStart(shiftK);
            } else if (!shiftNow && prevShift) {
                edge.onShiftRelease(lastPlaceTick == Long.MIN_VALUE ? -1 : (int) Math.min(1000L, engineTicks - lastPlaceTick));
            }
            if (jumped) {
                edge.onJump(jumpK);
            }
        }
        prevShift = shiftNow;
        sneakChangesAtMove = data.getContext().sneakChanges;
        prevClaimGround = update.isOnGround();
        return result;
    }

    /** 0.12.1 (26.x): the physics version of the last judged movement (for resync). */
    private int physicsProtocol = 774;

    /**
     * the ticks a 774 client must move exactly on the 26.x rules, where the 1.21.11 ones miss,
     * before the engine switches it to them ({@link PlayerPhysics.Env#vfp26}). A 26.x client with ViaFabricPlus on
     * 1.21.11 announces 774 but keeps the 26.1 lava push after the move, the lava height read after the move (188) and
     * stops a rising velocity when the head hits a ceiling over slime or a bed (192). One count for both: the
     * confirmations may come from lava ticks, ceiling ticks or a mix of them.
     */
    static final int VFP26_CONFIRMS = 3;
    /** the confirmations so far (this session: the engine lives as long as the PlayerData). */
    private int vfp26Count;
    /**
     * the state the 26.x rules leave after the last judged tick in lava or against a ceiling over a
     * bouncing block (null: none). All these terms act after the move, on the velocity only: a tick moves the same on
     * both rules, the next one starts from another velocity. So the 26.x rules are judged from this chain, not from
     * the engine's (1.21.11) state.
     */
    private PlayerPhysics.State vfp26Chain;
    /** the tick that left {@link #vfp26Chain} hit a ceiling over a bouncing block. */
    private boolean vfp26ChainCeiling;
    /** on the switch, the 26.x state the engine moves to after adopt() (null: none). */
    private PlayerPhysics.State vfp26Adopt;
    /** switched to the 26.x rules, one way, until the player leaves. */
    private volatile boolean vfp26;
    /** the note of the switch for /prisma physics (null: none). */
    private volatile String vfp26Note;
    /** the engine tick of the switch (bench report; -1: none). */
    private volatile long vfp26Tick = -1;

    /** the player was switched to the 26.x rules (see VFP26_CONFIRMS). */
    public boolean isVfp26() {
        return vfp26;
    }

    /** the engine tick of the switch (-1: none). */
    public long getVfp26Tick() {
        return vfp26Tick;
    }

    /** the note of the switch, for /prisma physics (null: none). */
    public String getVfp26Note() {
        return vfp26Note;
    }

    /**
     * a confirmation of the 26.x rules. Only a 774 client in lava (188) or whose head hits a
     * ceiling over slime or a bed (192), and the tick after. The 26.x rules start from {@link #vfp26Chain}, the state
     * they left after the tick before (or from the engine's state when there is none). When the 1.21.11 rules match
     * exactly, the winning candidate runs again on the 26.x rules: same move, the velocity it leaves goes on the
     * chain. When they miss (beyond the exact 1e-6), the same search runs on the 26.x rules from the chain: a tick
     * counts only if that one matches within the exact 1e-6 and lands somewhere else than the 1.21.11 winner, in lava,
     * against such a ceiling or right after one. After {@link #VFP26_CONFIRMS} the player is switched for the rest of
     * the session, never back (a cheat cannot pick the rule per tick). This tick stays judged on the 1.21.11 rules;
     * the switch acts from the next one, which starts from the 26.x chain. No tolerance is involved: both rules are
     * vanilla and both are judged exact. A tick the 26.x rules do not explain ends the chain.
     */
    private void countVfp26(PlayerData data, MovementUpdate u, Search search, PlayerPhysics.Input[] bases,
                                CollisionSnapshot seen, int mode, boolean zero, boolean[] slows, boolean[] usings,
                                float[] useSpeeds, int attackSlows, boolean[] blocks,
                                List<PendingVelocity[]> options) {
        PlayerPhysics.State chain = vfp26Chain;
        boolean chainCeiling = vfp26ChainCeiling;
        vfp26Chain = null;
        vfp26ChainCeiling = false;
        if (vfp26 || physicsProtocol != 774 || search.best == null || search.unsent
                || chain == null && !search.best.fluid && !search.best.bounceCeiling) {
            return; // without a fluid, a bouncing ceiling and a chain the 26.x terms are not in the tick
        }
        PlayerPhysics.Env env = search.env;
        boolean lava = PlayerPhysics.touchingLava(state, env.scale, seen, env.protocol)
                || PlayerPhysics.touchingLava(search.best.after, env.scale, seen, env.protocol);
        if (chain != null && (chain.x != state.x || chain.y != state.y || chain.z != state.z)) {
            chain = null; // not the tick before (a skipped or resynced tick in between)
            chainCeiling = false;
        }
        if (!lava && chain == null && !search.best.bounceCeiling) {
            return;
        }
        PlayerPhysics.Env rulesVfp = withSpeed(env, env.speed);
        rulesVfp.vfp26 = true;
        PlayerPhysics.Result alt;
        if (search.offset <= 1.0e-6) {
            // the client moved as the 1.21.11 rules say: the same candidate on the 26.x rules, from the same start
            alt = search.rerunWith(rulesVfp);
            if (alt == null || Math.abs(alt.after.x - u.getX()) > 1.0e-6 || Math.abs(alt.after.y - u.getY()) > 1.0e-6
                    || Math.abs(alt.after.z - u.getZ()) > 1.0e-6) {
                return;
            }
        } else {
            PlayerPhysics.State keep = state;
            Search other;
            try {
                if (chain != null) {
                    state = chain;
                }
                other = new Search(u, rulesVfp, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows,
                        blocks, search.ticks);
                other.run(options);
            } finally {
                state = keep;
            }
            // nor a Riptide launch, spin or bounce that left the model or could not be told
            if (other.best == null || other.bubbleOut != null || other.riptideOut != null || other.riptideGuess
                    || other.offset > 1.0e-6) {
                return;
            }
            alt = other.best;
            double dx = alt.after.x - search.best.after.x;
            double dy = alt.after.y - search.best.after.y;
            double dz = alt.after.z - search.best.after.z;
            if ((lava || alt.bounceCeiling || chainCeiling) && Math.sqrt(dx * dx + dy * dy + dz * dz) > 1.0e-6) {
                vfp26Count++;
            }
        }
        if (!lava && !alt.bounceCeiling) {
            return; // the chain goes one tick past the lava or the ceiling (the velocity it left), then ends
        }
        PlayerPhysics.State next = adopted(alt, u, false);
        if (vfp26Count < VFP26_CONFIRMS) {
            vfp26Chain = next;
            vfp26ChainCeiling = alt.bounceCeiling;
            return;
        }
        vfp26 = true;
        vfp26Adopt = next;
        vfp26Tick = engineTicks;
        vfp26Note = dev.prisma.ac.gui.Lang.t("regole 26.x (ViaFabricPlus?)", "26.x rules (ViaFabricPlus?)");
        data.debug("&7physics &f" + vfp26Note + dev.prisma.ac.gui.Lang.t(" &8dopo ", " &8after ") + VFP26_CONFIRMS
                + dev.prisma.ac.gui.Lang.t(" tick (lava o soffitto)", " ticks (lava or ceiling)"));
    }

    private Result judge(PlayerData data, MovementUpdate u) {
        List<PlayerPhysics.State> sameSpotStarts = sameSpot;
        sameSpot = java.util.Collections.emptyList();
        physicsProtocol = data.getPhysicsProtocol();
        MovementContext c = data.getContext();
        long now = Clock.millis();
        // a RELEASE_USE before this movement, read once (a skipped tick consumes it too); read
        // by decideRelease before the engines, here only when nobody did
        if (decidedFor != u) {
            decideRelease(data, u);
        }
        decidedFor = null;
        float[] relForces = decidedForces;
        boolean relGuess = decidedGuess;
        long relUntil = decidedUntil;
        boolean riptideOn = riptideModel;
        searchRiptides = NO_FORCES;
        searchRiptideGuess = false;
        searchSpin = false;
        searchBounce = false;
        if (c.spinPose) {
            spinPoseAt = now;
        }
        // the sprint flag of the tick before (Entity.updateSwimming reads it in baseTick, before this
        // tick's aiStep), and where the previous movement started (its baseTick looked at the eyes there)
        boolean sprintPrev = prevPacketSprinting;
        double oldFromX = lastFromX;
        double oldFromY = lastFromY;
        double oldFromZ = lastFromZ;
        boolean oldFrom = hasLastFrom;
        float oldEye = lastEye;
        boolean oldEyeSpin = lastEyeSpin;
        double fromX = u.getX() - u.getDeltaX();
        double fromY = u.getY() - u.getDeltaY();
        double fromZ = u.getZ() - u.getDeltaZ();
        lastFromX = fromX;
        lastFromY = fromY;
        lastFromZ = fromZ;
        hasLastFrom = u.getTicks() <= 1;
        lastEye = Float.NaN;
        lastEyeSpin = false;
        // a sprint that starts in this movement (the flag arrives before the position)
        boolean sprintStart = c.packetSprinting && !prevPacketSprinting;
        prevPacketSprinting = c.packetSprinting;
        if (!c.packetSprinting) {
            crawlSprintBlocked = false;
        } else if (sprintStart && c.crawling) {
            // also when the tick is not simulated (a skip): the server already sees the player crawling
            crawlSprintBlocked = true;
        }
        crawlPose = 0;
        seenScale = c.attributesKnown ? c.attrScale : 1.0;
        seenWeaving = c.weaving;
        List<PendingVelocity> pushes = data.getPendingVelocities().active();
        sincePush = pushes.isEmpty() ? Math.min(1000, sincePush + 1) : 0;
        long hold = Math.max(0, data.getTransactionPing()) + 300L;
        if (c.usingItem != lastUsing) {
            lastUsing = c.usingItem;
            usingChangedAt = now;
        }
        int bits = (c.dolphinsGrace ? 1 : 0) | (c.weaving ? 2 : 0) | (c.leatherBoots ? 4 : 0) | (c.soulSpeed ? 8 : 0);
        if (bits != envBits) {
            if (envBits != -1) {
                envChangedAt = now;
            }
            envBits = bits;
        }

        // 1.21.1 clients (protocol 767) do not send their keys: every combination is tried (keyCandidates)
        keysUnknown = KEYS_121 && data.getClientProtocol() == PlayerPhysics.PROTOCOL_1_21_1;
        edgeTiming(data, c, u, now);
        if (c.nearbyHardColliders > 0) {
            heldSolidAt = now;
        }
        // the snapshot with the bubble columns the client's version pushes with
        CollisionSnapshot w = PlayerPhysics.playerView(data.getCollisionSnapshot(), data.getPhysicsProtocol());
        boolean sureLaunch = false;
        if (riptideOn && relForces != null) {
            // the launch the client may have made at the release (TridentItem.releaseUsing, in this tick)
            searchRiptides = relForces;
            searchRiptideGuess = relGuess;
            riptideUntil = relUntil;
            spinBounced = false;
            sureLaunch = !relGuess;
        }
        // a spin may be going on in the client (20 ticks from the launch, plus the ping of the pose)
        boolean inSpin = riptideOn && now <= riptideUntil;
        String reason = null;
        Prediction p = data.getPrediction();
        String oldReason = p == null ? "?" : p.getReason();
        boolean oldSkip = p == null || !p.isPredictable() && !HANDLED.contains(oldReason);
        if (oldSkip && p != null && inSpin && PlayerPhysics.bubblesModeled(physicsProtocol)
                && dev.prisma.ac.gui.Lang.t("tridente", "trident").equals(oldReason)) {
            // the old engine skips the whole spin (the server's flag); this engine judges it with the
            // launch, unless a reason that comes after the trident in the old engine skips the tick anyway
            String after = data.getAfterTridentReason();
            oldSkip = after != null && !HANDLED.contains(after);
            oldReason = after;
        }
        boolean elytra = c.elytraWorn || MovementContext.recent(c.lastElytraWornAt, hold)
                || MovementContext.recent(c.lastGlideAt, hold);
        if (oldSkip) {
            reason = dev.prisma.ac.gui.Lang.t("motore di prima: ", "old engine: ") + oldReason;
        } else if (inSpin && elytra) {
            // gliding can start or go on during the spin: out of the model
            reason = dev.prisma.ac.gui.Lang.t("Riptide con le elitre", "Riptide with elytra");
        } else if (data.recentlyTeleported()) {
            // the old engine names a handled cell first ("cespuglio", "acqua"... still 150 ms after leaving
            // it) and the teleport only after: the respawn of a body that died in a berry bush was judged as a jump
            reason = dev.prisma.ac.gui.Lang.t("teletrasporto", "teleport");
        } else if (data.isModernClient() ? !c.inputKnown : !keysUnknown) {
            reason = dev.prisma.ac.gui.Lang.t("client senza il pacchetto dei tasti (prima della 1.21.2)", "client without the input packet (before 1.21.2)");
        } else if (data.isBedrockClient()) {
            reason = "bedrock";
        } else if (c.lowPoseNotSwimming && !(inSpin && c.spinPose)) {
            // crawling is not here any more (MovementContext.crawling): the engine judges it;
            // nor swimming; nor the spin of a launch the engine tried
            reason = dev.prisma.ac.gui.Lang.t("posa bassa (plana o dorme)", "low pose (gliding or sleeping)");
        } else if (Math.abs(c.attrGravityMax - c.attrGravityMin) > 1.0e-9) {
            reason = dev.prisma.ac.gui.Lang.t("gravita' che cambia", "changing gravity");
        } else if (Math.abs(c.attrWaterEffMax - c.attrWaterEffMin) > 1.0e-9
                || Math.abs(c.attrMoveEffMax - c.attrMoveEffMin) > 1.0e-9) {
            // 0.12.1 (phase 2): Depth Strider or movement efficiency just changed (armor)
            reason = dev.prisma.ac.gui.Lang.t("efficienza che cambia", "changing efficiency");
        } else if (MovementContext.recent(c.lastGeyserAt, 1500L)) {
            // 0.12.1 (26.2): a geyser launches the player (+0.2 per tick, after the player's tick): not modeled
            reason = "geyser";
        } else if (Math.abs(c.attrFrictionModMax - c.attrFrictionModMin) > 1.0e-9
                || Math.abs(c.attrAirDragModMax - c.attrAirDragModMin) > 1.0e-9
                || Math.abs(c.attrBouncinessMax - c.attrBouncinessMin) > 1.0e-9) {
            // 0.12.1 (26.2+): friction, air drag or bounciness attribute just changed
            reason = dev.prisma.ac.gui.Lang.t("attrito o rimbalzo che cambia", "changing friction or bounciness");
        } else if (now - envChangedAt < hold) {
            // 0.12.1 (phase 2): the client sees the change half a ping later (sampled every 2 ticks)
            reason = dev.prisma.ac.gui.Lang.t("effetto o stivali appena cambiati", "effect or boots just changed");
        } else if (u.getTicks() > 3) {
            reason = dev.prisma.ac.gui.Lang.t("tick saltati", "skipped ticks");
        } else if (MovementContext.recent(heldSolidAt, hold)) {
            // 0.12.1: an entity in contact pushes the player (up to 0.05 per tick, in the client): entity pushing
            // happens one phase later. Needed since physics also judges in combat.
            // Pushable ones are a slack (pushSlack); a solid one is collided with or stood on: not modeled. Held
            // for a ping like the pushers: the client sees a moving boat up to a ping (and its 3 interpolation
            // ticks) after the server, and meets it after the server's sample.
            reason = dev.prisma.ac.gui.Lang.t("entita' solida a contatto (barca, shulker)",
                    "solid entity in contact (boat, shulker)");
        }
        int pushers = c.nearbyPushers;
        if (pushers > 0) {
            heldPushers = now - heldPushersAt <= hold ? Math.max(heldPushers, pushers) : pushers;
            heldPushersAt = now;
        }
        int inContact = now - heldPushersAt <= hold ? heldPushers : 0;
        pushSlack = inContact > 0 ? PUSH_PER_ENTITY * Math.min(MAX_PUSHERS, inContact) + 0.001 : 0.0;
        if (reason == null && (w == null || now - w.builtAt > 250L)) {
            reason = dev.prisma.ac.gui.Lang.t("mondo non fotografato", "world not snapshotted");
        }
        if (reason == null && changedNear(w, u, now, hold)) {
            reason = dev.prisma.ac.gui.Lang.t("blocco appena cambiato", "block just changed");
        }
        // 0.12.1: server confirmations the client has already applied (PING replies after the confirmation), and
        // the client's snap out of a block the server put back (ClientEdits)
        edits.clientAnswered(data.getTransactions().ackedSeq(), now);
        if (reason == null && state != null) {
            double scale = c.attributesKnown ? c.attrScale : 1.0;
            double half = 0.3 * scale;
            double[] box = {state.x - half, state.y, state.z - half, state.x + half, state.y + 1.8 * scale,
                    state.z + half};
            if (edits.revertedInto(w, box, now)) {
                reason = dev.prisma.ac.gui.Lang.t("blocco rimesso dal server (il client esce dal blocco)", "block put back by the server (the client moves out of the block)");
            }
        }
        if (reason != null) {
            resync(u, w);
            return Result.skip(reason, sincePush);
        }
        if (state == null) {
            resync(u, w);
            return Result.skip(dev.prisma.ac.gui.Lang.t("riallineamento", "realignment"), sincePush);
        }

        // ---------- candidates ----------
        PlayerPhysics.Env env = envOf(data, c);
        // the 26.x rules, once this player switched (see vfp26)
        env.vfp26 = vfp26;
        // a current next to a cell changed within the hold is out of the model (as changedNear)
        env.flowChangedAfter = now - hold;
        // the bubble columns push; a player who may be flying is not pushed (1.21.2+)
        env.bubbles = true;
        env.mayFly = data.canFlyLegitimately() || data.couldFlyRecently(hold);
        // on an edge of Levitation or Slow Falling the client may still move under the other state (it
        // gets the change up to a ping later): both are tried, and a tick neither explains is skipped (below)
        MovementContext.VerticalEffects fx = c.verticalEffects;
        boolean fxEdge = fx.changedAt != 0L && now - fx.changedAt < hold
                || now > c.levitationEndsAt - 150L && now - c.levitationEndsAt < hold;
        List<PlayerPhysics.Env> fxOthers = effectAlternatives(env, fx, fxEdge);
        PlayerPhysics.Input base = keysOf(c);
        PlayerPhysics.Input[] bases = keysUnknown ? keyCandidates(base) : new PlayerPhysics.Input[]{base};

        int protocol = data.getClientProtocol();
        // 0.12.1: a single key rule per version. Since 1.21.5 (770) the client normalizes the keys, applies
        // 0.98, item, shift and square input, and zeroes the horizontal velocity below 0.003 in magnitude; before
        // none of this. Also trying the rules of the other versions gave a cheat a candidate
        // 41% faster diagonally (crouching or with an item in use).
        boolean legacyInput = protocol > 0 && protocol < 770;
        int mode = legacyInput ? 2 : 0;
        boolean zero = !legacyInput;
        boolean useUncertain = now - usingChangedAt < hold || now - useSignalAt < hold;
        boolean[] usings = useUncertain ? new boolean[]{c.usingItem, !c.usingItem} : new boolean[]{c.usingItem};
        // with the item in use: every slowdown seen in the two hands (use_effects, 1.21.11 = 774)
        float[] useSpeeds = protocol > 0 && protocol < 774 ? new float[]{0.2F} : c.useSpeeds;
        if (useSpeeds == null || useSpeeds.length == 0) {
            useSpeeds = new float[]{0.2F};
        }
        boolean[] slows = base.shift != prevShift ? new boolean[]{base.shift, prevShift} : new boolean[]{base.shift};
        // 0.12.1: the slowing hit (Player.attack: horizontal velocity x0.6 with sprint and a charged hit,
        // or with ATTACK_KNOCKBACK), before the tick. From 0 to the maximum possible: the same count as the old engine
        // (keepsprint, i.e. the hit WITHOUT slowdown, is judged by its own check).
        int attackSlows = Math.max(0, Math.min(4, data.getAttackSlowCount()));

        int ticks = Math.max(1, u.getTicks());

        // 0.12.1 (phase 2): on the ground with jump held, also "not jumped yet": the vanilla client can be one tick
        // late (a server push, freezing, the ground phase in snow or on slime). Not jumping gives no
        // advantage; jumping before the 10-tick delay (NoJumpDelay) remains impossible for the engine.
        boolean[] blocks = !keysUnknown && base.jump && state.onGround ? new boolean[]{false, true} : new boolean[]{false};
        // 0.12.1: the world as the client sees it: the blocks it has already dug are air even if the server has not
        // processed the digging yet (ClientEdits)
        CollisionSnapshot seen = edits.apply(w, now, false);
        // the pose of the tick (Player.updatePlayerPose at the end of the previous one, at the start
        // position): crawling when the 0.6 box fits and the 1.5 one does not, from the engine's own geometry (the
        // server's pose comes one or two ticks late). When it changes, or is unknown, both poses are tried, and if
        // neither explains the movement the tick is skipped (below). Only then: inside a low tunnel the standing box
        // overlaps the ceiling, and the collision ignores the boxes it already overlaps, so a standing candidate
        // would move as in the open and explain a speed cheat.
        Boolean crawlFit = PlayerPhysics.crawlFit(state, env.scale, seen);
        int pose = crawlFit == null ? lastPose : crawlFit ? 2 : 1;
        boolean bothPoses = pose == 0 || lastPose != 0 && pose != lastPose;
        searchPoses = bothPoses ? new boolean[]{false, true} : new boolean[]{pose == 2};
        crawlNoSprint = crawlSprintBlocked || sprintStart;
        // the swimming flag of this tick (Entity.updateSwimming, in baseTick after the water state). Kept
        // while in water with the sprint of the tick before; started with that sprint, the eyes under water in the
        // tick before (Player.wasUnderwater) and water in the feet block. The Search tries every answer the engine
        // cannot exclude (see poseTries), and a tick only an untried answer could explain is skipped (below).
        swimSprintPrev = sprintPrev;
        swimAttack = attackSlows > 0;
        swimFeet = PlayerPhysics.waterAtFeet(fromX, fromY, fromZ, seen, SWIM_MARGIN);
        swimEyeBefore = oldFrom ? eyeBefore(oldFromX, oldFromY, oldFromZ, oldEye, env.scale, seen) : null;
        // back in the water in the spin pose (set by the server's flag, a ping after the launch) the
        // client's eyes are 0.4 above the feet: under water where the standing ones are not. It then keeps the
        // sprint (LocalPlayer.isInShallowWater) and starts swimming: both answers are tried, the sprint too
        swimEyeSpin = oldFrom && oldEyeSpin && Boolean.FALSE.equals(swimEyeBefore)
                && !Boolean.FALSE.equals(eyeBefore(oldFromX, oldFromY, oldFromZ,
                PlayerPhysics.eyeHeight(env.scale, true, false), env.scale, seen));
        if (swimEyeSpin) {
            swimEyeBefore = null;
        }
        // never sampled (a replay without it): no answer
        boolean serverDry = c.serverSwimChangedAt != 0L && !c.serverSwimming
                && now - c.serverSwimChangedAt > SWIM_SERVER_QUIET;
        swimWasPossible = lastSwim == 2 || lastSwim == 0 && !serverDry
                && (!Boolean.FALSE.equals(PlayerPhysics.touchingWater(state, env.scale, true, false, seen, env.protocol))
                || oldFrom && !Boolean.FALSE.equals(PlayerPhysics.waterAtFeet(oldFromX, oldFromY, oldFromZ, seen,
                SWIM_MARGIN)));
        crawlPose = lastSwim == 2 ? 2 : bothPoses ? 3 : swimWasPossible && pose != 2 ? 3 : pose;
        // the SPIN_ATTACK pose (0.6 box, set by the server's flag a ping after the launch) is tried during
        // the spin and while the server shows it; the bounce off a living entity (velocity x -0.2 at the end of the
        // tick that hit it) once per spin, when one was near
        searchSpin = riptideOn && (inSpin || MovementContext.recent(spinPoseAt, hold));
        searchBounce = inSpin && !spinBounced && MovementContext.recent(c.livingNearAt, hold);
        Search search = new Search(u, env, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks, ticks);
        // no push, every push of the exact window, and (0.12.1) two pushes in the same tick (knockback and
        // explosion: the one sent first goes first)
        List<PendingVelocity[]> options = new ArrayList<>();
        options.add(new PendingVelocity[0]);
        for (int i = 0; i < pushes.size(); i++) {
            options.add(new PendingVelocity[]{pushes.get(i)});
            for (int j = i + 1; j < pushes.size(); j++) {
                options.add(new PendingVelocity[]{pushes.get(i), pushes.get(j)});
            }
        }
        search.run(options);
        for (PlayerPhysics.Env other : fxOthers) {
            if (search.best != null && search.offset <= 1.0e-6) {
                break;
            }
            Search alt = new Search(u, other, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks,
                    ticks);
            alt.run(options);
            if (alt.best != null && (search.best == null || alt.offset < search.offset)) {
                search = alt;
                env = other;
            }
        }
        double speedMin = Math.min(c.attrSpeedMin, c.attrSpeed);
        if (c.attrSpeed - speedMin > 1.0e-9 && search.best != null && search.offset > 1.0e-4) {
            // 0.12.1 (phase 2): the speed changed recently (freezing, potions, plugins): the client has a value
            // between the recent minimum and maximum. First the minimum, then the one best explaining the horizontal
            // (acceleration is linear in speed). Never beyond the maximum: a speed cheat gains nothing from it.
            Search low = new Search(u, withSpeed(env, speedMin), bases, seen, mode, zero, slows, usings, useSpeeds,
                    attackSlows, blocks, ticks);
            low.run(options);
            if (low.best != null) {
                double dx = low.best.after.x - search.best.after.x;
                double dz = low.best.after.z - search.best.after.z;
                double ex = u.getX() - search.best.after.x;
                double ez = u.getZ() - search.best.after.z;
                double len = dx * dx + dz * dz;
                double fit = len > 1.0e-12 ? Math.max(0.0, Math.min(1.0, (ex * dx + ez * dz) / len)) : 0.0;
                Search best = low.offset < search.offset ? low : search;
                if (fit > 0.0 && fit < 1.0) {
                    Search mid = new Search(u, withSpeed(env, c.attrSpeed + (speedMin - c.attrSpeed) * fit), bases,
                            seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks, ticks);
                    mid.run(options);
                    if (mid.best != null && mid.offset < best.offset) {
                        best = mid;
                    }
                }
                search = best;
            }
        }
        PlayerPhysics.State bounceRest = bounceRest(seen);
        if (bounceRest != null) {
            // 0.12.1 (phase 2): standing on slime or a bed the client alternates "touch and bounce" and "still"
            // at the same height, and after a resync the engine can end up in the opposite phase (thinks it is in
            // the air, no jump). If the client declared ground and is resting exactly on the block, that phase is
            // tried too: the one that best explains the movement wins.
            PlayerPhysics.State saved = state;
            state = bounceRest;
            Search rest = new Search(u, env, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks,
                    ticks);
            rest.run(options);
            if (rest.best != null && rest.offset < search.offset) {
                search = rest;
            } else {
                state = saved;
            }
        }
        if (!sameSpotStarts.isEmpty() && search.offset > 1.0e-6) {
            // keys unknown (or the swim flag unknown): the previous tick ended in the same place with
            // other keys or another swim answer and another velocity (see sameSpot); the start that explains this
            // movement best
            PlayerPhysics.State start = state;
            for (PlayerPhysics.State alt : sameSpotStarts) {
                state = alt;
                Search other = new Search(u, env, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows,
                        blocks, ticks);
                other.run(options);
                if (other.best != null && other.offset < search.offset) {
                    search = other;
                    start = alt;
                }
            }
            state = start;
        }
        if (keysUnknown && ticks == 1 && search.best != null && search.offset > 1.0e-6) {
            // still ticks the client did not send before this movement (see MAX_UNSENT), one more at a
            // time while they explain it better. Each must keep the client within 2e-4 of the last position sent
            // and keep the onGround sent last, or the candidate is dropped: a cheat gains no movement from them.
            // When shift changed since the last movement (MovementContext.sneakChanges), the still ticks are also
            // tried with the other shift: held on a ladder the client stays put with no vertical speed, and the movement after the
            // release starts from there, not from the slide (LocalPlayer.sendPosition sends the shift packet before
            // the position; LocalPlayer.aiStep slows down with the shift of the tick before, and
            // Player.updatePlayerPose crouches with the shift of the tick that ends)
            boolean shiftChanged = c.sneakChanges != sneakChangesAtMove;
            for (int extra = 1; extra <= MAX_UNSENT && search.offset > 1.0e-6; extra++) {
                boolean anyStill = false;
                for (int shiftTry = 0; shiftTry < (shiftChanged ? 2 : 1); shiftTry++) {
                    boolean otherShift = shiftTry == 1;
                    Search more = new Search(u, env, bases, seen, mode, zero,
                            otherShift ? new boolean[]{!base.shift} : slows, usings, useSpeeds, attackSlows, blocks,
                            ticks + extra);
                    more.unsent = true;
                    if (otherShift) {
                        more.idleShift = !base.shift;
                    }
                    more.run(options);
                    if (more.best == null) {
                        continue;
                    }
                    anyStill = true;
                    if (more.offset < search.offset) {
                        String held = !otherShift ? "" : base.shift ? "-shift" : "+shift";
                        more.variant += dev.prisma.ac.gui.Lang.t("+" + extra + "fermi" + held, "+" + extra + "still" + held);
                        search = more;
                    }
                }
                if (!anyStill) {
                    // the first still tick already moves or leaves the model: more of them cannot help
                    break;
                }
            }
        }
        if (search.offset > LOOSE_TRY && edits.hasMaybe(now)) {
            // 0.12.1: a dig start that may have broken the block on the first hit, or a block just placed:
            // the alternative world, if it explains the movement better
            CollisionSnapshot maybe = edits.apply(w, now, true);
            if (maybe != seen) {
                Search alt = new Search(u, env, bases, maybe, mode, zero, slows, usings, useSpeeds, attackSlows, blocks,
                        ticks);
                alt.run(options);
                if (alt.best != null && alt.offset < search.offset) {
                    search = alt;
                    seen = maybe;
                }
            }
        }
        if (search.offset > LOOSE_TRY && edits.hasToggle(now)) {
            // a click on a door, a trapdoor or a fence gate the server has not answered yet: the client
            // already opened or closed it in its own world. A click toggles or places, never both: its own world,
            // on top of the certain breaks, if it explains the movement better
            CollisionSnapshot toggled = edits.applyToggles(edits.apply(w, now, false), now);
            if (toggled != seen) {
                Search alt = new Search(u, env, bases, toggled, mode, zero, slows, usings, useSpeeds, attackSlows,
                        blocks, ticks);
                alt.run(options);
                if (alt.best != null && alt.offset < search.offset) {
                    search = alt;
                    seen = toggled;
                }
            }
        }
        if (search.best == null) {
            resync(u, w);
            return Result.skip(search.outReason == null ? dev.prisma.ac.gui.Lang.t("nessun candidato", "no candidate") : search.outReason, sincePush);
        }
        if (search.bubbleOut != null) {
            // a candidate left the model in a bubble column while another stayed in. The pushes depend on
            // the box and on the cells it visits: after a realignment both poses are tried, the standing box reached a
            // cell above the column outside the snapshot (a fast rise), the 0.6 box with fewer pushes won and its
            // velocity reached the judged ticks. Skipped, never flagged
            resync(u, w);
            return Result.skip(search.bubbleOut, sincePush);
        }
        if (search.offset > LOOSE_TRY) {
            // 0.12.1: a push outside the exact window (out-of-phase transactions): it is tried, and if it explains the
            // movement the tick is not judged
            List<PendingVelocity[]> loose = new ArrayList<>();
            for (PendingVelocity pv : data.getPendingVelocities().recent()) {
                if (!pushes.contains(pv)) {
                    loose.add(new PendingVelocity[]{pv});
                }
            }
            if (!loose.isEmpty()) {
                Search late = new Search(u, env, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks,
                        ticks);
                late.run(loose);
                if (late.best != null && late.offset < search.offset && late.offset <= LOOSE_TRY) {
                    late.notePushes(data);
                    noteTick(late, pose, sprintStart);
                    adopt(late.best, u, late.offset, true);
                    return new Result(false, late.offset, 0.0, 0.0, dev.prisma.ac.gui.Lang.t("spinta fuori dalla finestra delle transazioni", "push outside the transaction window"),
                            late.variant, false, sincePush);
                }
            }
        }
        if (bothPoses && search.offset > LOOSE_TRY) {
            // a pose change that neither pose explains: skipped, never flagged
            resync(u, w);
            return Result.skip(dev.prisma.ac.gui.Lang.t("cambio di posa (striscia)", "pose change (crawling)"), sincePush);
        }
        if (fxEdge && search.offset > LOOSE_TRY) {
            // an effect edge that neither state explains: skipped, never flagged
            resync(u, w);
            return Result.skip(dev.prisma.ac.gui.Lang.t("effetto che cambia (levitazione o caduta lenta)",
                    "changing effect (levitation or slow falling)"), sincePush);
        }
        if (search.swimGuess && search.offset > LOOSE_TRY && warmup == 0) {
            // the swimming flag the engine could not tell (an eye or the feet on a water edge, a hit that
            // may have stopped the sprint, ticks together): no answer explains the movement, skipped, never flagged.
            // not in the realignment ticks after a resync (not judged anyway): skipped there, the engine
            // resynced again and the eyes stayed unknown (in a pool one block deep the eye heights never agree), so
            // every tick was skipped until the player left the water
            resync(u, w);
            return Result.skip(dev.prisma.ac.gui.Lang.t("inizio o fine del nuoto", "swimming start or end"), sincePush);
        }
        if (search.riptideOut != null && search.offset > LOOSE_TRY) {
            // a launch candidate left the model (a client version the launch was not studied on, lava in
            // the spin box) and nothing else explains the movement: skipped, never flagged
            resync(u, w);
            return Result.skip(search.riptideOut, sincePush);
        }
        if (search.riptideGuess && search.offset > LOOSE_TRY) {
            // a launch the engine could not tell (the use count, the hand, the water or the rain unknown;
            // the force of a level never seen; ticks together with the spin pose): skipped, never flagged
            resync(u, w);
            return Result.skip(dev.prisma.ac.gui.Lang.t("lancio Riptide fuori modello", "Riptide launch out of model"),
                    sincePush);
        }
        countVfp26(data, u, search, bases, seen, mode, zero, slows, usings, useSpeeds, attackSlows, blocks,
                options);
        noteTick(search, pose, sprintStart);
        PlayerPhysics.Result best = search.best;
        double bestOffset = search.offset;
        String bestVariant = search.variant;
        if (bestOffset <= LOOSE_TRY) {
            search.notePushes(data); // the push tick for jumpreset
        }

        double ex = slack(u.getX() - best.after.x);
        double ey = u.getY() - best.after.y;
        double ez = slack(u.getZ() - best.after.z);
        // 0.12.1: the predicted horizontal displacement, before adopt() moves the state to the reported position
        double predX = best.after.x - state.x;
        double predZ = best.after.z - state.z;
        boolean judged = warmup == 0;
        String jumpHint = null;
        if (ey > 0.3 && bestOffset > RESYNC_OFFSET) {
            // 0.12.1: a jump the engine did not predict: the state it started from, to understand the alert
            jumpHint = dev.prisma.ac.gui.Lang.t("salto non previsto: tasto ", "unexpected jump: key ") + (keysUnknown ? "?" : base.jump ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no")
                    + dev.prisma.ac.gui.Lang.t(", terra ", ", ground ") + (state.onGround ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no")
                    + dev.prisma.ac.gui.Lang.t(", attesa ", ", delay ") + state.noJumpDelay + (jumpUnknown > 0 ? dev.prisma.ac.gui.Lang.t(" incerta", " uncertain") : "")
                    + (search.ticks > 1 ? ", " + search.ticks + dev.prisma.ac.gui.Lang.t(" tick insieme", " ticks at once") : "")
                    + (sinceResync < 100 ? dev.prisma.ac.gui.Lang.t(", ripartito ", ", resynced ") + sinceResync + dev.prisma.ac.gui.Lang.t(" mov. fa", " moves ago") : "");
        }
        if (sinceResync < 1000) {
            sinceResync++;
        }
        if (yawListener != null) {
            fitYaw(search, best, u, judged, search.ticks);
        }
        // a tick of the spin window (launch, spin pose, bounce): judged by riptidephysics, not by physics
        boolean riptideTick = riptideOn && now <= riptideUntil;
        if (riptideTick) {
            // the launch follows the look, not the keys: no yaw read from it
            yawSample.clean = false;
            yawSample.gap = Double.NaN;
            if (search.bestBounce) {
                spinBounced = true;
            }
        }
        // inside a push window it almost always realigns (see PUSH_ALIGN)
        boolean align = !judged || bestOffset > (pushes.isEmpty() ? RESYNC_OFFSET : PUSH_ALIGN);
        adopt(best, u, bestOffset, align);
        if (vfp26Adopt != null) {
            // the switch: the next tick starts from the 26.x chain
            state = vfp26Adopt;
            vfp26Adopt = null;
        }
        if (!search.ties.isEmpty()) {
            sameSpot = new ArrayList<>(search.ties.size());
            for (PlayerPhysics.Result tie : search.ties) {
                sameSpot.add(adopted(tie, u, align));
            }
        }
        if (warmup > 0) {
            warmup--;
        }
        if (jumpUnknown > 0) {
            // an observed jump makes the delay known (it restarts from 10); after 10 ticks it has expired anyway
            jumpUnknown = best.after.noJumpDelay == 10 ? 0 : jumpUnknown - 1;
        }
        // in the spin the ground the client declares is its own (the launch on the ground moves it up
        // 1.2 first): not a ground lie for physics
        boolean groundMismatch = !riptideTick && u.isOnGround() != best.after.onGround;
        if (!judged) {
            return new Result(false, bestOffset, Math.sqrt(ex * ex + ez * ez), ey,
                    dev.prisma.ac.gui.Lang.t("riallineamento", "realignment"), bestVariant, groundMismatch, sincePush);
        }
        Result judgedResult = new Result(true, bestOffset, Math.sqrt(ex * ex + ez * ez), ey, null, bestVariant,
                groundMismatch, sincePush);
        judgedResult.jumpHint = jumpHint;
        judgedResult.riptide = riptideTick;
        judgedResult.riptideLaunch = riptideTick && sureLaunch;
        judgedResult.riptidePushed = riptideTick && search.bestRiptide > 0.0F;
        judgedResult.errX = ex;
        judgedResult.errZ = ez;
        judgedResult.predX = predX;
        judgedResult.predZ = predZ;
        if (best.special) {
            specialTicks = 3;
        }
        judgedResult.special = specialTicks > 0;
        if (specialTicks > 0) {
            specialTicks--;
        }
        return judgedResult;
    }

    /**
     * The state of the next tick: position from the client; velocity predicted by the candidate, or (align)
     * realigned to the observed movement: one wrong tick does not drag the following ones along.
     */
    private void adopt(PlayerPhysics.Result best, MovementUpdate u, double offset, boolean align) {
        state = adopted(best, u, align);
    }

    /** The state adopt() moves to, without moving there. */
    private PlayerPhysics.State adopted(PlayerPhysics.Result best, MovementUpdate u, boolean align) {
        PlayerPhysics.State next = best.after.copy();
        if (align) {
            // 0.12.1 (phase 2): how much the end-of-tick velocity depends on the starting one (0 on ladders, in the
            // tick after a cobweb, leaving water, on honey: there the game rewrites the velocity)
            next.vx += (u.getX() - best.after.x) * best.alignX;
            next.vy += (u.getY() - best.after.y) * best.alignY;
            next.vz += (u.getZ() - best.after.z) * best.alignZ;
            if (best.slowFallFlip != 0.0 && best.alignY != 0.0 && !(best.slowFallFalling && best.dy > 0.0)) {
                // with Slow Falling the gravity depends on the sign of the velocity. A candidate on the
                // ground under a jump it did not predict used 0.01 (falling), the client rising used the normal one:
                // the realignment kept 0.07 x 0.98 too much velocity, below RESYNC_OFFSET, so it never realigned
                // again and the error dragged on for the whole jump. The client was falling if it did not go up
                // (a candidate that went up while "falling" stepped or hit a ceiling: left as it is)
                if (u.getDeltaY() <= 0.0 != best.slowFallFalling) {
                    next.vy += best.slowFallFlip;
                }
            }
            if (next.onGround && !u.isOnGround() && u.getY() - best.after.y > 1.0e-3) {
                // the candidate stayed on the ground, the client flew off it (a push it missed). With the
                // candidate's ground the next ticks used ground friction (0.546 instead of 0.91) and drifted off
                next.onGround = false;
                next.onGroundNoBlocks = false;
                next.hasSupport = false;
            }
        } else if (pushSlack > 0.0) {
            // the part of the horizontal error that entity pushes explain is the client's real velocity: kept, so
            // a push is counted once and pushes in a row do not pile up
            double rx = u.getX() - best.after.x;
            double rz = u.getZ() - best.after.z;
            next.vx += (rx - slack(rx)) * best.alignX;
            next.vz += (rz - slack(rz)) * best.alignZ;
        }
        next.x = u.getX();
        next.y = u.getY();
        next.z = u.getZ();
        return next;
    }

    /**
     * the yaw the client moved with, read from the acceleration of its keys ({@link YawSample}). Before
     * adopt(): the winning candidate runs again from the same start, without the keys (what the tick inherits) and
     * then turned by the angle between the predicted and the observed acceleration. A turn that keeps the length
     * and removes the error is a yaw different from the packet's; anything else (speed, collisions) is not.
     */
    private void fitYaw(Search search, PlayerPhysics.Result best, MovementUpdate u, boolean judged, int ticks) {
        YawSample ys = yawSample;
        PlayerPhysics.Input keys = search.bestBase;
        if (keys == null || keysUnknown) {
            // guessed keys absorb part of a silent yaw and read honest turns as silent: movefix needs the declared keys
            return;
        }
        ys.forward = keys.forward;
        ys.strafe = keys.strafe;
        if (!judged || ticks != 1 || keys.forward == 0.0F && keys.strafe == 0.0F || search.bestOption.length > 0
                || pushSlack > 0.0 || best.special || specialTicks > 0 || best.after.horizontalCollision
                || Math.abs(u.getY() - best.after.y) > 1.0e-3) {
            return;
        }
        double hx = u.getX() - best.after.x;
        double hz = u.getZ() - best.after.z;
        double error = Math.sqrt(hx * hx + hz * hz);
        ys.error = error;
        PlayerPhysics.Result still = search.rerun(0.0F, true);
        if (still == null) {
            return;
        }
        double px = best.after.x - still.after.x;
        double pz = best.after.z - still.after.z;
        double accel = Math.sqrt(px * px + pz * pz);
        ys.accel = accel;
        if (accel < FIT_MIN_ACCEL) {
            return;
        }
        ys.clean = true;
        if (error < FIT_EXACT) {
            ys.gap = 0.0;
            return;
        }
        double ox = u.getX() - still.after.x;
        double oz = u.getZ() - still.after.z;
        if (Math.abs(Math.sqrt(ox * ox + oz * oz) / accel - 1.0) > FIT_SCALE) {
            return;
        }
        // the yaw grows with the angle of the (x, z) vector: moveRelative moves forward along (-sin yaw, cos yaw)
        double turn = Math.toDegrees(Math.atan2(px * oz - pz * ox, px * ox + pz * oz));
        PlayerPhysics.Result turned = search.rerun((float) turn, false);
        if (turned == null) {
            return;
        }
        double rx = u.getX() - turned.after.x;
        double rz = u.getZ() - turned.after.z;
        if (Math.sqrt(rx * rx + rz * rz) <= Math.max(FIT_REST_ABS, FIT_REST * error)) {
            ys.gap = turn;
        }
    }

    /**
     * The keys of a client that does not send them: forward/back x left/right x jump. Sprinting needs the forward
     * key (the client stops sprinting in the same tick otherwise, and the stop would arrive before this movement).
     */
    static PlayerPhysics.Input[] keyCandidates(PlayerPhysics.Input known) {
        float[] forwards = known.sprinting ? new float[]{1.0F} : new float[]{1.0F, 0.0F, -1.0F};
        float[] strafes = {0.0F, 1.0F, -1.0F};
        PlayerPhysics.Input[] out = new PlayerPhysics.Input[forwards.length * strafes.length * 2];
        int n = 0;
        for (float f : forwards) {
            for (float st : strafes) {
                for (int j = 0; j < 2; j++) {
                    PlayerPhysics.Input in = known.copy();
                    in.forward = f;
                    in.strafe = st;
                    in.jump = j == 1;
                    out[n++] = in;
                }
            }
        }
        return out;
    }

    private static String keysLabel(PlayerPhysics.Input in) {
        return (in.forward > 0 ? "W" : in.forward < 0 ? "S" : "") + (in.strafe > 0 ? "A" : in.strafe < 0 ? "D" : "")
                + (in.jump ? "J" : "") + (in.forward == 0 && in.strafe == 0 && !in.jump ? "-" : "");
    }

    /** A horizontal error on one axis minus what entity pushes can explain ({@link #pushSlack}). */
    private double slack(double error) {
        double s = pushSlack;
        if (s <= 0.0) {
            return error;
        }
        return Math.signum(error) * Math.max(0.0, Math.abs(error) - s);
    }

    /**
     * the pose of the winning candidate, for the next tick. A sprint that started while crawling stays
     * refused (crawlSprintBlocked); standing up allows it again.
     */
    /** the launch read by the last {@link #releaseForces} could not be told (see there). */
    private boolean releaseGuess;

    /**
     * the launch a RELEASE_USE read by this movement may have made (TridentItem.releaseUsing): the pushes
     * to try, 0 (no launch) first, or null when the client surely did not launch (no window, nothing tried).
     * {@link #releaseGuess} when the engine could not tell: the count of the ticks of use (unknown before 1.21.2, no
     * USE_ITEM seen, a TickEnd between the release and the movement, 9 ticks or fewer before 1.21.11), the hand (it
     * may have just changed), the water or the rain, or a push never seen for that level. A tick only such a launch
     * could explain is skipped, never flagged.
     */
    private float[] releaseForces(PlayerData data, MovementContext c, CollisionSnapshot w, int ticks, double fromX,
                                  double fromY, double fromZ, double oldFromX, double oldFromY, double oldFromZ,
                                  boolean oldFrom, long now, long hold, int relTicks, boolean relOff,
                                  boolean relTickEnd) {
        releaseGuess = false;
        boolean guess = relTickEnd;
        int protocol = data.getClientProtocol();
        if (relTicks < 0 || protocol <= 0 || protocol < 768) {
            // no USE_ITEM seen (the use started before the engine), or no TickEnd to count with (before 1.21.2)
            guess = true;
        } else if (relTicks <= SHORT_USE) {
            if (protocol >= 774) {
                // TridentItem.releaseUsing: fewer than 10 ticks of use, no launch (one of margin on the count)
                return null;
            }
            // 1.21.2 to 1.21.10: a client this engine did not study (its launch leaves the model anyway)
            guess = true;
        }
        MovementContext.RiptideHands hands = c.riptideHands;
        boolean handsUncertain = MovementContext.recent(heldChangedAt, hold + 150L)
                || MovementContext.recent(hands.changedAt, hold);
        float[] forces;
        if (relTicks < 0 || handsUncertain) {
            // the hand of the use unknown, or the item in it may have changed: every hand that may launch
            guess = true;
            forces = handForces(hands, null);
            if (forces == null) {
                if (!handsUncertain) {
                    return null;
                }
                forces = UNKNOWN_FORCES;
            }
        } else {
            forces = handForces(hands, relOff);
            if (forces == null) {
                // no trident, no Riptide, or one that breaks on the next damage (TridentItem.isTooDamagedToUse)
                return null;
            }
        }
        for (float f : forces) {
            if (Float.isNaN(f)) {
                guess = true;
            }
        }
        Boolean wet = wetAtRelease(c, w, ticks, fromX, fromY, fromZ, oldFromX, oldFromY, oldFromZ, oldFrom, now, hold);
        if (Boolean.FALSE.equals(wet)) {
            // Player.isInWaterOrRain false: TridentItem.releaseUsing does not launch
            return null;
        }
        if (wet == null) {
            guess = true;
        }
        float[] out = new float[forces.length + 1];
        int n = 1;
        for (float f : forces) {
            boolean dup = false;
            for (int i = 1; i < n; i++) {
                dup |= Float.compare(out[i], f) == 0;
            }
            if (!dup) {
                out[n++] = f;
            }
        }
        // a force never seen (NaN, see RiptideForce): every vanilla level instead
        boolean unknown = false;
        for (int i = 1; i < n; i++) {
            unknown |= Float.isNaN(out[i]);
        }
        if (unknown) {
            float[] known = new float[n + UNKNOWN_FORCES.length];
            int m = 1;
            for (int i = 1; i < n; i++) {
                if (!Float.isNaN(out[i])) {
                    known[m++] = out[i];
                }
            }
            for (float f : UNKNOWN_FORCES) {
                boolean dup = false;
                for (int i = 1; i < m; i++) {
                    dup |= Float.compare(known[i], f) == 0;
                }
                if (!dup) {
                    known[m++] = f;
                }
            }
            out = known;
            n = m;
        }
        releaseGuess = guess;
        return java.util.Arrays.copyOf(out, n);
    }

    /**
     * the pushes of the hands that may launch: {@code off} the hand of the use, null both. NaN for a level
     * whose push is not known yet. Null when none may launch.
     */
    private static float[] handForces(MovementContext.RiptideHands hands, Boolean off) {
        float[] out = new float[2];
        int n = 0;
        for (int h = 0; h < 2; h++) {
            boolean offHand = h == 1;
            if (off != null && off != offHand) {
                continue;
            }
            float f = hands.force(offHand);
            if (hands.trident(offHand) && f != 0.0F && !hands.breaks(offHand)) {
                out[n++] = f;
            }
        }
        return n == 0 ? null : java.util.Arrays.copyOf(out, n);
    }

    /**
     * Player.isInWaterOrRain at the launch (handleKeybinds, before the player's tick): wasTouchingWater,
     * set by the baseTick of the tick before at its start position, or isInRain at the start of this tick. TRUE or
     * FALSE when the engine is sure, null in doubt. The start of the tick before is this movement's start when ticks
     * came together (the idle ones stay within 2e-4 of it), or the previous movement's start when that one was a
     * single tick.
     */
    private Boolean wetAtRelease(MovementContext c, CollisionSnapshot w, int ticks, double fromX, double fromY,
                                 double fromZ, double oldFromX, double oldFromY, double oldFromZ, boolean oldFrom,
                                 long now, long hold) {
        double scale = c.attributesKnown ? c.attrScale : 1.0;
        Boolean water;
        if (ticks >= 2) {
            water = waterAround(fromX, fromY, fromZ, scale, w);
        } else if (oldFrom) {
            water = waterAround(oldFromX, oldFromY, oldFromZ, scale, w);
        } else {
            water = null;
        }
        Boolean rain = c.rain.rainAt(fromX, fromY, fromZ, 0.6 * scale, 1.8 * scale, now, hold);
        if (Boolean.TRUE.equals(water) || Boolean.TRUE.equals(rain)) {
            return Boolean.TRUE;
        }
        if (Boolean.FALSE.equals(water) && Boolean.FALSE.equals(rain)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * the box touching water at ({@code x}, {@code y}, {@code z}) with every pose the tick before may have
     * had (0.6, crouching, standing) and {@link #SWIM_MARGIN} around: an answer only when all agree.
     */
    private Boolean waterAround(double x, double y, double z, double scale, CollisionSnapshot w) {
        if (w == null) {
            return null;
        }
        Boolean out = null;
        PlayerPhysics.State s = new PlayerPhysics.State();
        for (int box = 0; box < 3; box++) {
            for (int i = 0; i < 9; i++) {
                int b = i - 1;
                s.x = x + (i == 0 ? 0.0 : (b & 1) == 0 ? -SWIM_MARGIN : SWIM_MARGIN);
                s.y = y + (i == 0 ? 0.0 : (b & 2) == 0 ? -SWIM_MARGIN : SWIM_MARGIN);
                s.z = z + (i == 0 ? 0.0 : (b & 4) == 0 ? -SWIM_MARGIN : SWIM_MARGIN);
                Boolean in = PlayerPhysics.touchingWater(s, scale, box == 0, box == 1, w, physicsProtocol);
                if (in == null || out != null && !in.equals(out)) {
                    return null;
                }
                out = in;
            }
        }
        return out;
    }

    private void notePose(boolean crawled, boolean visualCrawl, boolean sprintStart) {
        lastPose = crawled ? 2 : 1;
        if (!visualCrawl) {
            crawlSprintBlocked = false;
        } else if (sprintStart) {
            crawlSprintBlocked = true;
        }
    }

    /**
     * the pose and the swimming flag of the winning candidate, for the next tick. The geometric pose
     * (lastPose) of a 0.6 box that came from swimming is the one of the geometry ({@code geoPose}).
     */
    private void noteTick(Search s, int geoPose, boolean sprintStart) {
        PoseTry p = s.bestPose;
        // after the spin pose the geometric one comes back, as after swimming
        notePose(p.was || p.spin ? geoPose == 2 : p.crawl, p.visualCrawl, sprintStart);
        lastSwim = p.swim ? 2 : 1;
        if (warmup > 0 || Math.abs(s.swimOffset - s.dryOffset) <= SWIM_TIE) {
            // in the ticks after a realignment (the velocity guessed) and when swimming and not swimming
            // end in the same place (the bottom, the surface with the velocity at zero) the movement does not tell
            // the flag: it stays unknown and the next tick tries both. Chosen there, a swimmer floating at the
            // surface (eyes out: no new start) stayed "not swimming" for good
            lastSwim = 0;
        }
        lastEye = PlayerPhysics.eyeHeight(s.env.scale, p.crawl, p.crouchBox);
        // the 0.6 boxes (crawling, swimming, the spin pose) already have the eyes at 0.4
        lastEyeSpin = searchSpin && !p.crawl;
    }

    /**
     * Player.wasUnderwater for this tick: the eyes of the previous movement's start in water. With that
     * box unknown (the movement was not judged) every eye height is tried: an answer only when they agree.
     */
    private static Boolean eyeBefore(double x, double y, double z, float eye, double scale, CollisionSnapshot w) {
        if (!Float.isNaN(eye)) {
            return PlayerPhysics.eyeInWater(x, y, z, eye, w, SWIM_MARGIN);
        }
        Boolean out = null;
        float[] eyes = {PlayerPhysics.eyeHeight(scale, true, false), PlayerPhysics.eyeHeight(scale, false, true),
                PlayerPhysics.eyeHeight(scale, false, false)};
        for (int i = 0; i < eyes.length; i++) {
            Boolean in = PlayerPhysics.eyeInWater(x, y, z, eyes[i], w, SWIM_MARGIN);
            if (in == null || i > 0 && !in.equals(out)) {
                return null;
            }
            out = in;
        }
        return out;
    }

    /** both known and true; false when one is false; null otherwise. */
    private static Boolean both(Boolean a, Boolean b) {
        if (Boolean.FALSE.equals(a) || Boolean.FALSE.equals(b)) {
            return Boolean.FALSE;
        }
        return a == null || b == null ? null : Boolean.TRUE;
    }

    /** The candidates of a tick, with the pushes to try; keeps the best one. */
    private final class Search {
        private final MovementUpdate u;
        private final PlayerPhysics.Env env;
        /** The keys to try: the declared ones, or every combination for a client that does not send them. */
        private final PlayerPhysics.Input[] bases;
        /** The keys of the candidate being computed. */
        private PlayerPhysics.Input base;
        private final CollisionSnapshot w;
        private final int mode;
        private final boolean zero;
        private final boolean[] slows;
        /**
         * the poses to try (false standing or crouching, true crawling: the 0.6 box, the eyes at 0.4, the
         * sneak speed of LocalPlayer.isMovingSlowly once, whatever shift does), and whether crawling has no sprint.
         */
        private final boolean[] crawls;
        private final boolean noCrawlSprint;
        /** every pose with its swimming flag (see poseTries). */
        private final PoseTry[] poses;
        /** a swimming flag the engine could not tell was tried both ways (or not at all). */
        boolean swimGuess;
        /** the best offset of the candidates that swim, and of those that do not. */
        double swimOffset = Double.MAX_VALUE;
        double dryOffset = Double.MAX_VALUE;
        /**
         * at the start of the tick the standing box does not fit and the crouching one does, so the client
         * crouches also without shift ({@link PlayerPhysics#forcedCrouch}): the 1.5 box and the sneak speed in every
         * candidate. Before, the box came from shift alone: with the head already in a low ceiling the engine
         * predicted a swim (or a jump) up that the client could not make, "(discesa)".
         */
        private final boolean forcedCrouch;
        private final boolean[] usings;
        private final float[] useSpeeds;
        private final int attackSlows;
        private final boolean[] blocks;
        private final int ticks;
        /**
         * the Riptide launch forces tried at the packet's tick (0: no launch; only 0 outside a release),
         * and the bounce off a living entity (velocity x -0.2 before the tick) tried or not.
         */
        private final float[] riptides;
        private final boolean[] bounces;
        private float curRiptide;
        private boolean curBounce;
        /** a launch the engine could not tell was tried (see judge): never flagged, skipped. */
        boolean riptideGuess;
        /** the reason a launch, spin or bounce candidate left the model (null: none). */
        String riptideOut;
        private float bestRiptide;
        /** the winning candidate bounced off a living entity (once per spin). */
        boolean bestBounce;
        /** the ticks before the last are still ticks the client did not send (see MAX_UNSENT). */
        boolean unsent;
        /** the shift of the unsent still ticks, when it is not the packet's one (null: the packet's). */
        Boolean idleShift;
        PlayerPhysics.Result best;
        String variant;
        double offset = Double.MAX_VALUE;
        String outReason;
        /** the reason of a candidate that left the model in the bubble column code (null: none). */
        String bubbleOut;
        /** the pushes of the winning candidate */
        PendingVelocity[] bestOption = new PendingVelocity[0];
        /** the rest of the winning candidate, to run it again (see rerun) */
        private PlayerPhysics.Input bestBase;
        /** the pose of the winning candidate */
        PoseTry bestPose;
        private boolean bestSlow;
        private boolean bestUsing;
        private int bestK;
        private int bestHits;
        private boolean bestBlocked;
        private boolean bestIdleHeld;
        /**
         * keys unknown, the candidates that end the tick where the winner does (1e-9) with another
         * velocity (1e-9 on vx, vy or vz), one per velocity (see sameSpot); with known keys only those with
         * the other swim answer; or the other box in a tick a bubble column pushed (see {@link #otherPose});
         * empty otherwise.
         */
        final List<PlayerPhysics.Result> ties = new ArrayList<>(2);

        /** 0.12.1: the pushes of the winning candidate arrived in this movement. */
        void notePushes(PlayerData data) {
            for (PendingVelocity pv : bestOption) {
                pv.noteExactMove(data.getMoveIndex());
            }
        }

        Search(MovementUpdate u, PlayerPhysics.Env env, PlayerPhysics.Input[] bases, CollisionSnapshot w, int mode,
               boolean zero, boolean[] slows, boolean[] usings, float[] useSpeeds, int attackSlows, boolean[] blocks,
               int ticks) {
            this.u = u;
            this.env = env;
            this.bases = bases;
            this.base = bases[0];
            this.w = w;
            this.mode = mode;
            this.zero = zero;
            this.forcedCrouch = PlayerPhysics.forcedCrouch(state, env.scale, w);
            this.slows = forcedCrouch ? new boolean[]{true} : slows;
            this.crawls = searchPoses;
            this.noCrawlSprint = crawlNoSprint;
            this.riptides = searchRiptides;
            this.riptideGuess = searchRiptideGuess;
            this.bounces = searchBounce ? FALSE_TRUE : ONLY_FALSE;
            this.poses = poseTries();
            this.usings = usings;
            this.useSpeeds = useSpeeds;
            this.attackSlows = attackSlows;
            this.blocks = blocks;
            this.ticks = ticks;
        }

        /**
         * the poses of the tick. The box comes from the swimming flag of the tick before (the 0.6 one) or
         * from the geometry (crawls). This tick swims (Entity.updateSwimming) only with the box touching water and the
         * sprint of the tick before: kept when it swam, started with the eyes under water in the tick before and water
         * in the feet block. When the engine cannot tell (an edge, a hit before the tick that may have stopped the
         * sprint) both answers are tried. The sneak speed (LocalPlayer.isMovingSlowly): none while swimming (not
         * crouching); the 0.6 box in water crouches only as the standing rules say (Player.isVisuallyCrawling wants it
         * out of water); out of water it always has it. Sprint: in water without swimming the client keeps it only
         * with the eyes under water in the tick before (LocalPlayer.isSprintingPossible: not in shallow water).
         */
        private PoseTry[] poseTries() {
            List<PoseTry> out = new ArrayList<>(4);
            boolean[] wasSet = lastSwim == 2 ? ONLY_TRUE : swimWasPossible ? FALSE_TRUE : ONLY_FALSE;
            for (boolean was : wasSet) {
                for (boolean crawl : was ? ONLY_TRUE : crawls) {
                    boolean crouchBox = !crawl && (prevShift || forcedCrouch);
                    Boolean water = PlayerPhysics.touchingWater(state, env.scale, crawl, crouchBox, w, env.protocol);
                    boolean wet = Boolean.TRUE.equals(water);
                    boolean[] swims = ONLY_FALSE;
                    if (wet && swimSprintPrev) {
                        Boolean rule = was ? Boolean.TRUE : both(swimEyeBefore, swimFeet);
                        if (rule == null || rule && swimAttack) {
                            swims = FALSE_TRUE;
                            swimGuess = true;
                        } else if (rule) {
                            swims = ONLY_TRUE;
                        }
                    }
                    for (boolean swim : swims) {
                        boolean[] sl;
                        if (swim) {
                            sl = ONLY_FALSE;
                        } else if (crawl && wet) {
                            Boolean crouchFits = PlayerPhysics.crouchFits(state, env.scale, w);
                            sl = crouchFits == null ? FALSE_TRUE : !crouchFits ? ONLY_FALSE
                                    : forcedCrouch ? ONLY_TRUE : slows;
                        } else if (crawl) {
                            sl = water == null ? FALSE_TRUE : ALWAYS_SLOW;
                        } else {
                            sl = slows;
                        }
                        boolean noSprint = crawl && !wet && noCrawlSprint
                                || wet && !swim && Boolean.FALSE.equals(swimEyeBefore);
                        out.add(new PoseTry(was, crawl, !crawl && crouchBox, swim, crawl && !wet, sl, noSprint));
                        if (wet && !swim && swimEyeSpin) {
                            // the eyes out of the water (the spin pose not on yet or already off: the
                            // sprint stops in shallow water) or under it (the spin pose: the sprint stays)
                            out.add(new PoseTry(was, crawl, !crawl && crouchBox, false, crawl && !wet, sl, true));
                        }
                    }
                }
            }
            if (searchSpin) {
                // the spin pose (Player.updatePlayerPose: SPIN_ATTACK while the server's flag is on, after
                // the swimming one): the 0.6 box, not crouching, not visually crawling. The flag comes a ping late and
                // goes with the bounce or a wall, so it is tried next to the poses above, never in their place. The
                // sneak speed is tried when a pose above may have it (the pose of the tick before is not known)
                boolean anySwim = false;
                boolean anySlow = false;
                for (PoseTry t : out) {
                    anySwim |= t.swim;
                    for (boolean b : t.slows) {
                        anySlow |= b;
                    }
                }
                out.add(new PoseTry(false, true, false, false, false, anySlow ? FALSE_TRUE : ONLY_FALSE, false, true));
                if (anySwim) {
                    out.add(new PoseTry(false, true, false, true, false, ONLY_FALSE, false, true));
                }
            }
            return out.toArray(new PoseTry[0]);
        }

        void run(List<PendingVelocity[]> options) {
            for (PlayerPhysics.Input keys : bases) {
                base = keys;
                runKeys(options);
            }
        }

        private void runKeys(List<PendingVelocity[]> options) {
            // every launch force (0 first: no launch) and, once per spin, the bounce
            for (float riptide : riptides) {
                curRiptide = riptide;
                for (boolean bounce : bounces) {
                    curBounce = bounce;
                    for (PendingVelocity[] option : options) {
                        for (PoseTry pose : poses) {
                            for (boolean slow : pose.slows) {
                                for (boolean using : usings) {
                                    for (int k = 0; k < (using ? useSpeeds.length : 1); k++) {
                                        for (int hits = 0; hits <= attackSlows; hits++) {
                                            for (boolean blocked : blocks) {
                                                one(option, pose, slow, using, k, hits, blocked, false);
                                                if (ticks > 1 && base.jump) {
                                                    one(option, pose, slow, using, k, hits, blocked, true);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        /**
         * @param idleHeld 0.12.1 (found with a Baritone test run): in the idle ticks (no packet) jump was held. With the key held
         *                 on the ground the 10-tick delay counts down without resetting and the jump does not start
         *                 (had it started, the client would have moved); with the key released the delay resets
         *                 (the other candidate, as before). Baritone in powder snow: jumps, falls back in 6 ticks,
         *                 waits 4 ticks on the ground barely moving; if one of those ticks is idle the next
         *                 movement covers two, and with only "key released" the engine reset the delay and
         *                 expected the jump one tick before the client.
         */
        private void one(PendingVelocity[] option, PoseTry pose, boolean slow, boolean using, int k, int hits,
                         boolean blocked, boolean idleHeld) {
            if (ticks > 1 && (pose.swim || pose.was)) {
                // the swimming flag and the box can change in every tick the client did not send
                if (pose.swim) {
                    swimGuess = true;
                }
                outReason = dev.prisma.ac.gui.Lang.t("nuoto con tick saltati", "swimming with skipped ticks");
                return;
            }
            if (ticks > 1 && pose.spin) {
                // the spin pose can end in a tick the client did not send (a wall, the bounce): tried, and
                // if nothing explains the movement the tick is skipped (see judge)
                riptideGuess = true;
            }
            PlayerPhysics.Result r = simulate(base, option, pose, slow, using, k, hits, blocked, idleHeld);
            if (r == null) {
                return;
            }
            if (r.outOfModel != null) {
                outReason = r.outOfModel;
                if (r.bubbleOut) {
                    bubbleOut = r.outOfModel;
                }
                if (curRiptide > 0.0F || curBounce || pose.spin) {
                    riptideOut = r.outOfModel;
                }
                return;
            }
            double ex = slack(u.getX() - r.after.x);
            double ey = u.getY() - r.after.y;
            double ez = slack(u.getZ() - r.after.z);
            double off = Math.sqrt(ex * ex + ey * ey + ez * ez);
            if (pose.swim) {
                swimOffset = Math.min(swimOffset, off);
            } else {
                dryOffset = Math.min(dryOffset, off);
            }
            if (off < offset) {
                // a swimming and a not swimming candidate that end in the same place (a realignment tick, a
                // tick in mid water where the push does not show yet) leave two velocities: both stay, like keys
                // what was kept stays only if it ends where the new winner does, the old winner too
                ties.removeIf(t -> !samePlace(t, r) || sameVelocity(t, r));
                if (best != null && (keysUnknown || otherPose(bestPose, pose, best, r))) {
                    tie(best, r);
                }
                offset = off;
                best = r;
                bestOption = option;
                bestBase = base;
                bestPose = pose;
                bestSlow = slow;
                bestUsing = using;
                bestK = k;
                bestHits = hits;
                bestBlocked = blocked;
                bestIdleHeld = idleHeld;
                bestRiptide = curRiptide;
                bestBounce = curBounce;
                variant = variantOf(pose, slow).label() + (keysUnknown ? "+" + keysLabel(base) : "")
                        + (curRiptide > 0.0F ? dev.prisma.ac.gui.Lang.t("+tridente", "+trident")
                        + (riptides.length > 2 ? "x" + curRiptide : "") : "")
                        + (curBounce ? dev.prisma.ac.gui.Lang.t("+rimbalzo", "+bounce") : "")
                        + (pose.spin ? dev.prisma.ac.gui.Lang.t("+giro", "+spin") : "")
                        + (idleHeld ? dev.prisma.ac.gui.Lang.t("+fermocolsalto", "+idlejump") : "")
                        + (option.length == 1 ? dev.prisma.ac.gui.Lang.t("+spinta", "+push") : option.length > 1 ? dev.prisma.ac.gui.Lang.t("+spinte", "+pushes") : "")
                        + (using ? "+uso" + (useSpeeds[k] != 0.2F ? "x" + useSpeeds[k] : "") : "")
                        + (hits > 0 ? dev.prisma.ac.gui.Lang.t("+colpo", "+hit") + (hits > 1 ? "x" + hits : "") : "");
            } else if (best != null && (keysUnknown || otherPose(bestPose, pose, best, r))) {
                tie(r, best);
            }
        }

        /**
         * the other swim answer; or the other box (the 0.6 one of a swimmer or a crawler against
         * the standing one) when a bubble column pushed one of the two. The box decides the cells the tick visits: the
         * standing box touches one layer more and gets one push more, so after a realignment (the swim flag of the tick
         * before unknown) the two boxes end in the same place with different velocities, and the first one tried won.
         * On a checkerboard of columns the wrong one left 0.13 blocks in the next tick, judged. Only with a push: away
         * from the columns the engine stays as it was.
         */
        private boolean otherPose(PoseTry a, PoseTry b, PlayerPhysics.Result ra, PlayerPhysics.Result rb) {
            return a.swim != b.swim || a.crawl != b.crawl && (ra.bubbled || rb.bubbled);
        }

        /** keeps {@code r} if it ends where {@code winner} does with a velocity not kept yet. */
        private void tie(PlayerPhysics.Result r, PlayerPhysics.Result winner) {
            if (ties.size() >= MAX_SAME_SPOT || !samePlace(r, winner) || sameVelocity(r, winner)) {
                return;
            }
            for (PlayerPhysics.Result t : ties) {
                if (sameVelocity(t, r)) {
                    return;
                }
            }
            ties.add(r);
        }

        /**
         * 1e-7, not 1e-9. The box half width is the float 0.3F (0.30000001192), so W against a wall stops
         * 1.2e-8 away from where no key stops; at the water-exit hop by a wall (vy 0.3 with the collision, 0.235
         * without) the 1.21.1 client that held W lost its velocity and was flagged for 10 ticks. Still far under what
         * a client could gain: a tie only gives the next tick another starting velocity.
         */
        private boolean samePlace(PlayerPhysics.Result a, PlayerPhysics.Result b) {
            return Math.abs(a.after.x - b.after.x) <= SAME_PLACE && Math.abs(a.after.y - b.after.y) <= SAME_PLACE
                    && Math.abs(a.after.z - b.after.z) <= SAME_PLACE;
        }

        private boolean sameVelocity(PlayerPhysics.Result a, PlayerPhysics.Result b) {
            return Math.abs(a.after.vx - b.after.vx) <= 1.0e-9 && Math.abs(a.after.vy - b.after.vy) <= 1.0e-9
                    && Math.abs(a.after.vz - b.after.vz) <= 1.0e-9;
        }

        /** the winning candidate again from the same start on other rules (null: none or out of model). */
        PlayerPhysics.Result rerunWith(PlayerPhysics.Env rules) {
            if (best == null || bestBase == null) {
                return null;
            }
            // with the winner's launch and bounce, as rerun
            curRiptide = bestRiptide;
            curBounce = bestBounce;
            PlayerPhysics.Result r = simulate(bestBase.copy(), bestOption, bestPose, bestSlow, bestUsing, bestK,
                    bestHits, bestBlocked, bestIdleHeld, rules);
            return r == null || r.outOfModel != null ? null : r;
        }

        /**
         * the winning candidate again from the same start, with the yaw turned by {@code turn} degrees, or
         * ({@code still}) without the movement keys and the jump: what is left is the velocity the tick inherits.
         * Null without a winner or when it leaves the model.
         */
        PlayerPhysics.Result rerun(float turn, boolean still) {
            if (best == null || bestBase == null) {
                return null;
            }
            PlayerPhysics.Input keys = bestBase.copy();
            keys.yaw += turn;
            if (still) {
                keys.forward = 0.0F;
                keys.strafe = 0.0F;
                keys.jump = false;
            }
            curRiptide = bestRiptide;
            curBounce = bestBounce;
            PlayerPhysics.Result r = simulate(keys, bestOption, bestPose, bestSlow, bestUsing, bestK, bestHits,
                    bestBlocked, !still && bestIdleHeld);
            return r == null || r.outOfModel != null ? null : r;
        }

        /**
         * The rules of a candidate: the crouching box with shift (the pose of the previous tick) or when only it fits;
         * crawling, the 0.6 box and the sneak speed.
         */
        private PlayerPhysics.Variant variantOf(PoseTry pose, boolean slow) {
            return variantOf(pose, slow, prevShift);
        }

        /** the crouching box comes from the shift of the tick before (Player.updatePlayerPose). */
        private PlayerPhysics.Variant variantOf(PoseTry pose, boolean slow, boolean shiftBefore) {
            // the sneak speed comes from the pose's slows (crawling out of water always has it)
            return new PlayerPhysics.Variant(mode, zero, slow, !pose.crawl && (shiftBefore || forcedCrouch), pose.crawl,
                    pose.swim);
        }

        /** One candidate from the state at the start of the tick; outOfModel set when it leaves the model. */
        private PlayerPhysics.Result simulate(PlayerPhysics.Input keys, PendingVelocity[] option, PoseTry pose,
                                              boolean slow, boolean using, int k, int hits, boolean blocked,
                                              boolean idleHeld) {
            return simulate(keys, option, pose, slow, using, k, hits, blocked, idleHeld, env);
        }

        /** the same on the given rules. */
        private PlayerPhysics.Result simulate(PlayerPhysics.Input keys, PendingVelocity[] option, PoseTry pose,
                                              boolean slow, boolean using, int k, int hits, boolean blocked,
                                              boolean idleHeld, PlayerPhysics.Env rules) {
            PlayerPhysics.Variant v = variantOf(pose, slow);
            // after an unsent still tick the box is the one of that tick's shift
            PlayerPhysics.Variant later = unsent ? variantOf(pose, slow, idleShift != null ? idleShift : keys.shift) : v;
            PlayerPhysics.State s = state.copy();
            if (keysUnknown) {
                // without the keys the history of the jump key is unknown, and so is the 10-tick delay
                s.noJumpDelay = 0;
            }
            PlayerPhysics.Result r = null;
            if (curBounce) {
                // LivingEntity.checkAutoSpinAttack, at the end of the tick before (after the position was
                // computed): a living entity in the spin box turns the velocity back, x -0.2, and ends the spin
                s.vx *= -0.2;
                s.vy *= -0.2;
                s.vz *= -0.2;
            }
            for (int t = 0; t < ticks; t++) {
                if (t == ticks - 1) {
                    // the push lands in the packet's tick (the last one). A client that sends nothing is
                    // standing still, and the push is what makes it move and send: applied before the idle ticks,
                    // ground friction ate it and the candidate lost to "no push"
                    for (PendingVelocity pv : option) {
                        if (pv.kind == PendingVelocity.Kind.SET) {
                            s.vx = pv.x;
                            s.vy = pv.y;
                            s.vz = pv.z;
                        } else {
                            s.vx += pv.x;
                            s.vy += pv.y;
                            s.vz += pv.z;
                        }
                    }
                }
                PlayerPhysics.Input in = keys.copy();
                if (pose.noSprint) {
                    in.sprinting = false;
                }
                in.usingItem = using;
                in.useSpeed = using ? useSpeeds[k] : 0.2F;
                // the launch (TridentItem.releaseUsing in handleKeybinds, before the player's tick) in the
                // packet's tick: the RELEASE_USE packet came right before this movement
                in.riptide = t == ticks - 1 ? curRiptide : 0.0F;
                // 0.12.1: "not jumped yet" is the packet's tick (the last one), not the first of the idle ticks
                in.jumpBlocked = blocked && t == ticks - 1;
                if (t < ticks - 1) {
                    // the ticks without a packet: still (it would have moved more than 2e-4), so no jump started
                    in.forward = 0.0F;
                    in.strafe = 0.0F;
                    in.jump = idleHeld;
                    in.jumpBlocked = true;
                    if (idleShift != null) {
                        in.shift = idleShift;
                    }
                } else {
                    // the hit arrived right before this movement
                    for (int h = 0; h < hits; h++) {
                        s.vx *= 0.6;
                        s.vz *= 0.6;
                    }
                }
                r = PlayerPhysics.tick(s, in, rules, t == 0 ? v : later, w);
                if (r.outOfModel != null) {
                    break;
                }
                if (unsent && t < ticks - 1 && !unsentStill(r.after)) {
                    // a tick that moved or changed onGround would have been sent
                    return null;
                }
                s = r.after;
            }
            return r;
        }

        /**
         * an unsent still tick ends within 2e-4 of the last position sent (the engine's start, moved there
         * by adopt) with the onGround of the last movement packet (else a status packet goes out).
         */
        private boolean unsentStill(PlayerPhysics.State s) {
            double dx = s.x - state.x;
            double dy = s.y - state.y;
            double dz = s.z - state.z;
            return dx * dx + dy * dy + dz * dz <= UNSENT_MOVE_SQ && s.onGround == prevClaimGround;
        }
    }

    /**
     * 0.12.1 (phase 2): the "on ground" phase on slime or a bed, if the engine thinks it is in the air while the
     * client declared ground and is resting exactly on top of the block; null otherwise.
     */
    private PlayerPhysics.State bounceRest(CollisionSnapshot w) {
        if (state == null || state.onGround || !prevClaimGround || Math.abs(state.vy) > 0.0785) {
            return null;
        }
        int[] cell = restingOnBounce(w, state.x, state.y, state.z);
        if (cell == null) {
            return null;
        }
        PlayerPhysics.State s = state.copy();
        s.onGround = true;
        s.vy = 0.0;
        s.fallDistance = 0.0;
        s.hasSupport = true;
        s.supportX = cell[0];
        s.supportY = cell[1];
        s.supportZ = cell[2];
        s.onGroundNoBlocks = false;
        return s;
    }

    /** 0.12.1 (phase 2): the same attributes with a different speed (see attrSpeedMin). */
    private static PlayerPhysics.Env withSpeed(PlayerPhysics.Env env, double speed) {
        PlayerPhysics.Env e = new PlayerPhysics.Env();
        e.speed = speed;
        e.sneakSpeed = env.sneakSpeed;
        e.jumpStrength = env.jumpStrength;
        e.gravity = env.gravity;
        e.stepHeight = env.stepHeight;
        e.scale = env.scale;
        e.jumpBoost = env.jumpBoost;
        e.weaving = env.weaving;
        e.waterEfficiency = env.waterEfficiency;
        e.movementEfficiency = env.movementEfficiency;
        e.dolphinsGrace = env.dolphinsGrace;
        e.leatherBoots = env.leatherBoots;
        e.soulSpeed = env.soulSpeed;
        e.protocol = env.protocol;
        e.frictionModifier = env.frictionModifier;
        e.airDragModifier = env.airDragModifier;
        e.bounciness = env.bounciness;
        e.levitation = env.levitation;
        e.slowFalling = env.slowFalling;
        e.slowFallRule = env.slowFallRule;
        e.fastLava = env.fastLava;
        e.flowChangedAfter = env.flowChangedAfter;
        e.bubbles = env.bubbles;
        e.mayFly = env.mayFly;
        e.vfp26 = env.vfp26;
        return e;
    }

    /**
     * the other effect states to try. On an edge the state before the last change. With Slow Falling on
     * a 1.21.2-1.21.4 client (768-769, not verified in the bytecode) also the other "falling" rule.
     */
    private static List<PlayerPhysics.Env> effectAlternatives(PlayerPhysics.Env env, MovementContext.VerticalEffects fx,
                                                             boolean edge) {
        List<PlayerPhysics.Env> others = new ArrayList<>(3);
        List<PlayerPhysics.Env> states = new ArrayList<>(2);
        states.add(env);
        if (edge && (fx.levitationBefore != fx.levitation || fx.slowFallingBefore != fx.slowFalling)) {
            PlayerPhysics.Env before = withSpeed(env, env.speed);
            before.levitation = fx.levitationBefore;
            before.slowFalling = fx.slowFallingBefore;
            others.add(before);
            states.add(before);
        }
        if (env.protocol == 768 || env.protocol == 769) {
            for (PlayerPhysics.Env s : states) {
                if (s.slowFalling && s.levitation < 0) {
                    PlayerPhysics.Env rule = withSpeed(s, s.speed);
                    rule.slowFallRule = PlayerPhysics.fallingBeforeMove(s)
                            ? PlayerPhysics.Env.FALLING_AFTER_MOVE : PlayerPhysics.Env.FALLING_BEFORE_MOVE;
                    others.add(rule);
                }
            }
        }
        return others;
    }

    /** The slime or bed cell under the feet (getOnPosLegacy) if the feet are exactly on its top; or null. */
    private static int[] restingOnBounce(CollisionSnapshot w, double x, double y, double z) {
        int bx = CollisionSnapshot.floor(x);
        int by = CollisionSnapshot.floor(y - (double) 0.2F);
        int bz = CollisionSnapshot.floor(z);
        CellInfo below = w.get(bx, by, bz);
        if (below == null || !below.has(CellInfo.BOUNCE)) {
            return null;
        }
        for (int i = 4; i < below.boxes.length; i += 6) {
            if (Math.abs(by + below.boxes[i] - y) < 1.0e-6) {
                return new int[]{bx, by, bz};
            }
        }
        return null;
    }

    /** The attributes and effects of the tick, as the server sees them. */
    private static PlayerPhysics.Env envOf(PlayerData data, MovementContext c) {
        PlayerPhysics.Env env = new PlayerPhysics.Env();
        env.speed = c.attrSpeed;
        env.sneakSpeed = c.attrSneak;
        env.jumpStrength = c.attrJump;
        env.gravity = c.attrGravityMax;
        env.stepHeight = c.attrStep;
        env.scale = c.attributesKnown ? c.attrScale : 1.0;
        env.jumpBoost = c.jumpBoostAmplifier - 1;
        // 0.12.1 (phase 2): cobwebs, water, soul sand, powder snow
        env.weaving = c.weaving;
        env.waterEfficiency = c.attrWaterEffMax;
        env.movementEfficiency = c.attrMoveEffMax;
        env.dolphinsGrace = c.dolphinsGrace;
        env.leatherBoots = c.leatherBoots;
        env.soulSpeed = c.soulSpeed;
        // 0.12.1 (26.x): the client's version decides the physics; the 26.2 attributes (stable here, see above)
        env.protocol = data.getPhysicsProtocol();
        env.frictionModifier = c.attrFrictionModMax;
        env.airDragModifier = c.attrAirDragModMax;
        env.bounciness = c.attrBouncinessMax;
        // Levitation and Slow Falling (the state before the last change: effectAlternatives)
        MovementContext.VerticalEffects fx = c.verticalEffects;
        env.levitation = fx.levitation;
        env.slowFalling = fx.slowFalling;
        // how fast the lava of the player's world is (read on the main thread)
        env.fastLava = c.fastLava;
        return env;
    }

    /** The keys the client declared for the tick. */
    private static PlayerPhysics.Input keysOf(MovementContext c) {
        PlayerPhysics.Input base = new PlayerPhysics.Input();
        base.forward = c.inputForward;
        base.strafe = c.inputSideways;
        base.jump = c.inputJump;
        base.shift = c.packetSneaking;
        base.sprinting = c.packetSprinting;
        base.usingItem = c.usingItem;
        base.yaw = c.yaw;
        base.pitch = c.pitch;
        return base;
    }

    /**
     * in the tick shift is pressed, or the player jumps from the ground, how many ticks before leaving the
     * block without it ({@link EdgeTiming}), from the state at the start of the tick and the world as the client sees
     * it. Also on ticks the engine does not judge (a block just placed by the bridge itself): the state is then the
     * one rebuilt from the last movement, close enough to tell 0 from 1-3 ticks.
     */
    private void edgeTiming(PlayerData data, MovementContext c, MovementUpdate u, long now) {
        if (edgeListener == null || state == null || !state.onGround || u.getTicks() > 1 || keysUnknown
                || !data.isModernClient() || !c.inputKnown || data.isBedrockClient()) {
            return;
        }
        boolean shiftStart = c.packetSneaking && !prevShift;
        boolean jump = c.inputJump && !u.isOnGround() && u.getY() - state.y > 0.3;
        if (!shiftStart && !jump) {
            return;
        }
        CollisionSnapshot w = PlayerPhysics.playerView(data.getCollisionSnapshot(), data.getPhysicsProtocol());
        if (w == null || now - w.builtAt > 250L) {
            return;
        }
        CollisionSnapshot seen = edits.apply(w, now, false);
        PlayerPhysics.Env env = envOf(data, c);
        // as in the judged tick
        env.vfp26 = vfp26;
        // as in the judged tick, a current next to a cell changed lately is out of the model
        env.flowChangedAfter = now - (Math.max(0, data.getTransactionPing()) + 300L);
        // as in the judged tick
        env.bubbles = true;
        env.mayFly = data.canFlyLegitimately() || data.couldFlyRecently(Math.max(0, data.getTransactionPing()) + 300L);
        // crawling the standing rules below do not hold (box, speed): no edge timing
        Boolean crawl = PlayerPhysics.crawlFit(state, env.scale, seen);
        if ((crawl == null ? lastPose == 2 : crawl) || lastSwim == 2) {
            // nor after a swimming tick (the 0.6 box)
            return;
        }
        int protocol = data.getClientProtocol();
        boolean legacyInput = protocol > 0 && protocol < 770;
        PlayerPhysics.Variant rules = new PlayerPhysics.Variant(legacyInput ? 2 : 0, !legacyInput, false, false);
        int ticksToFall = EdgeTiming.ticksToFall(state, keysOf(c), env, rules, seen, EDGE_TICKS);
        if (shiftStart) {
            shiftK = EdgeTiming.shiftK(ticksToFall);
        }
        if (jump) {
            jumped = true;
            jumpK = EdgeTiming.jumpK(ticksToFall);
        }
    }

    /** After an unjudgeable tick: position from the client, velocity estimated from the observed movement. */
    private void resync(MovementUpdate u, CollisionSnapshot w) {
        sameSpot = java.util.Collections.emptyList();
        PlayerPhysics.State s = new PlayerPhysics.State();
        s.x = u.getX();
        s.y = u.getY();
        s.z = u.getZ();
        boolean ground = u.isOnGround();
        double drag = ground ? 0.6F * 0.91F : 0.91F;
        s.vx = u.getDeltaX() * drag;
        s.vz = u.getDeltaZ() * drag;
        // 0.12.1: on the ground the client's vertical velocity at tick end is gravity already applied
        // ((0 - 0.08) x 0.98 = -0.0784), not zero: with zero, on the next tick the engine moved 0 vertically,
        // did not touch the floor and thought it was in the air. A jump right after a resync (pause menu,
        // teleport) became impossible, and the realignment with air friction left a horizontal offset
        // that dragged on for the whole jump.
        s.vy = ground ? -0.08 * (double) 0.98F : (u.getDeltaY() - 0.08) * (double) 0.98F;
        // (26.2+: resting on slime does not bounce, -vy is below gravity: the normal ground velocity)
        if (ground && w != null && physicsProtocol < PlayerPhysics.PROTOCOL_26_2
                && restingOnBounce(w, s.x, s.y, s.z) != null) {
            // 0.12.1 (phase 2): on slime or a bed, whoever declares ground just touched and bounced: the vertical is
            // almost zero (the next tick it resets and does not touch), not gravity. With -0.0784 the engine ended up
            // in the opposite phase of the bounce and kept it (fixed offsets and the "unpredicted" jump)
            s.vy = 0.0;
        }
        if (w != null) {
            // 0.12.1 (found with a Baritone test run): inside powder snow, cobwebs, bushes. If the movement just seen
            // started stuck, Entity.move zeroed the velocity (the tick's gravity remains), and the next
            // movement has the block's multiplier. Before, the resync kept the velocity of the observed movement
            // and no multiplier: after every jump in the snow (0.63) three realignment ticks with offsets of
            // 0.66, 0.08, 0.17, and the jump delay copied from candidates that did not match.
            double width = 0.6F * (float) seenScale;
            double height = 1.8F * (float) seenScale;
            if (PlayerPhysics.stuckAt(w, u.getX() - u.getDeltaX(), u.getY() - u.getDeltaY(), u.getZ() - u.getDeltaZ(),
                    width, height) != 0) {
                s.vx = 0.0;
                s.vz = 0.0;
                s.vy = -0.08 * (double) 0.98F;
            }
            PlayerPhysics.restartStuck(s, PlayerPhysics.stuckAt(w, s.x, s.y, s.z, width, height), seenWeaving);
        }
        s.onGround = ground;
        state = s;
        warmup = WARMUP;
        sinceResync = 0;
        jumpUnknown = 11;
        // the pose of the next tick comes from the geometry alone (both poses when it cannot tell)
        lastPose = 0;
        // the swimming flag too (both are tried where the box touches water)
        lastSwim = 0;
    }

    private void trail(PlayerData data, MovementUpdate u, PlayerPhysics.State before, Result r) {
        int i = trailNext;
        MovementContext c = data.getContext();
        trailY[i] = u.getY();
        trailDy[i] = u.getDeltaY();
        trailTicks[i] = u.getTicks();
        trailOffset[i] = r.offset;
        trailDelayBefore[i] = before == null ? -1 : before.noJumpDelay;
        trailDelayAfter[i] = state == null ? -1 : state.noJumpDelay;
        trailBits[i] = (u.isOnGround() ? 1 : 0) | (c.inputJump ? 2 : 0) | (before != null && before.onGround ? 4 : 0)
                | (state != null && state.onGround ? 8 : 0) | (r.judged ? 16 : 0)
                | (c.inputForward != 0f || c.inputSideways != 0f ? 32 : 0)
                | (before != null && before.stuckY != 0.0 ? 64 : 0)
                | (c.packetSprinting ? 128 : 0) | (c.sprinting ? 256 : 0) | (c.inputSprint ? 512 : 0)
                | (c.packetSneaking ? 1024 : 0);
        trailWhat[i] = r.judged ? r.variant : r.reason;
        trailH[i] = u.getDeltaXZ();
        trailPredH[i] = r.judged ? Math.sqrt(r.predX * r.predX + r.predZ * r.predZ) : -1.0;
        trailErrH[i] = r.horizontal;
        trailForward[i] = c.inputForward;
        trailSideways[i] = c.inputSideways;
        trailPush[i] = pushSlack;
        trailNext = (i + 1) % TRAIL;
        trailCount++;
    }

    private static String yesNo(int bits, int bit) {
        return (bits & bit) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no";
    }

    /** 0.12.1: the last movements, oldest first (for the physics trace). */
    public List<String> trailLines() {
        List<String> out = new ArrayList<>();
        int n = (int) Math.min(TRAIL, trailCount);
        for (int k = n; k >= 1; k--) {
            int i = Math.floorMod(trailNext - k, TRAIL);
            int b = trailBits[i];
            out.add(String.format(java.util.Locale.ROOT,
                    dev.prisma.ac.gui.Lang.t("    %3d y=%.4f dy=%+.4f tick=%d terra(client)=%s salto=%s tasti=%s | motore: terra %s->%s attesa %d->%d", "    %3d y=%.4f dy=%+.4f tick=%d ground(client)=%s jump=%s keys=%s | engine: ground %s->%s delay %d->%d")
                            + dev.prisma.ac.gui.Lang.t(" incastro=%s | %s %.4f %s", " stuck=%s | %s %.4f %s"),
                    -k + 1, trailY[i], trailDy[i], trailTicks[i], (b & 1) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no", (b & 2) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no",
                    (b & 32) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no", (b & 4) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no", (b & 8) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no",
                    trailDelayBefore[i], trailDelayAfter[i], (b & 64) != 0 ? dev.prisma.ac.gui.Lang.t("si", "yes") : "no",
                    (b & 16) != 0 ? dev.prisma.ac.gui.Lang.t("giudicato", "judged") : dev.prisma.ac.gui.Lang.t("non giudicato", "not judged"), trailOffset[i], trailWhat[i])
                    + String.format(java.util.Locale.ROOT,
                    dev.prisma.ac.gui.Lang.t(" | oriz. %.4f previsto %s errore %.4f | avanti %+.0f lato %+.0f | sprint pacchetto %s server %s tasto %s | sneak %s | spinte %.3f",
                            " | horiz. %.4f predicted %s error %.4f | forward %+.0f side %+.0f | sprint packet %s server %s key %s | sneak %s | pushes %.3f"),
                    trailH[i], trailPredH[i] < 0.0 ? "-" : String.format(java.util.Locale.ROOT, "%.4f", trailPredH[i]), trailErrH[i],
                    trailForward[i], trailSideways[i], yesNo(b, 128), yesNo(b, 256), yesNo(b, 512), yesNo(b, 1024), trailPush[i]));
        }
        return out;
    }

    /** A cell changed less than ping + 300 ms ago near the position (the client may not see it yet). */
    private static boolean changedNear(CollisionSnapshot w, MovementUpdate u, long now, long hold) {
        int x0 = CollisionSnapshot.floor(u.getX()) - 1;
        int y0 = CollisionSnapshot.floor(u.getY()) - 2;
        int z0 = CollisionSnapshot.floor(u.getZ()) - 1;
        for (int x = x0; x <= x0 + 2; x++) {
            for (int y = y0; y <= y0 + 4; y++) {
                for (int z = z0; z <= z0 + 2; z++) {
                    long at = w.changedAt(x, y, z);
                    if (at != 0L && now - at < hold) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // =====================================================================
    //  statistics (/prisma fisica): used to tune the engine on the real server
    // =====================================================================

    public static final class Stats {
        /** Limits of the offset bands (blocks). */
        public static final double[] BUCKETS = {1.0e-4, 1.0e-3, 1.0e-2, 0.03, 0.1, 0.5};
        private long ticks;
        private long judged;
        /** of the ticks judged, the ones with a Riptide launch or spin in the model. */
        private long riptideJudged;
        private final long[] buckets = new long[BUCKETS.length + 1];
        private final Map<String, Long> reasons = new LinkedHashMap<>();
        private final Map<String, Long> variants = new LinkedHashMap<>();
        private double maxOffset;
        private final Deque<String> worst = new ArrayDeque<>();

        synchronized void record(Result r) {
            ticks++;
            if (!r.judged) {
                String key = r.reason == null ? "?" : r.reason;
                if (reasons.size() < 40 || reasons.containsKey(key)) {
                    reasons.merge(key, 1L, Long::sum);
                }
                return;
            }
            judged++;
            if (r.riptide) {
                riptideJudged++;
            }
            int i = 0;
            while (i < BUCKETS.length && r.offset >= BUCKETS[i]) {
                i++;
            }
            buckets[i]++;
            if (r.variant != null && r.offset < 1.0e-3) {
                variants.merge(r.variant, 1L, Long::sum);
            }
            maxOffset = Math.max(maxOffset, r.offset);
            if (r.offset >= 0.01) {
                worst.addFirst(String.format(java.util.Locale.ROOT, dev.prisma.ac.gui.Lang.t("%.4f (or %.4f, vert %+.4f) %s%s", "%.4f (hor %.4f, vert %+.4f) %s%s"), r.offset,
                        r.horizontal, r.vertical, r.variant,
                        r.sincePush <= 20 ? dev.prisma.ac.gui.Lang.t(" spinta ", " push ") + r.sincePush + dev.prisma.ac.gui.Lang.t(" tick fa", " ticks ago") : ""));
                while (worst.size() > 5) {
                    worst.removeLast();
                }
            }
        }

        /** the ticks seen (the bench totals the coverage of the currents). */
        public synchronized long ticks() {
            return ticks;
        }

        /** the ticks judged. */
        public synchronized long judged() {
            return judged;
        }

        /** the ticks judged with a Riptide launch or spin (the bench's coverage of the trident). */
        public synchronized long riptideJudged() {
            return riptideJudged;
        }

        /** a copy of the reasons of the ticks not judged, with their counts. */
        public synchronized Map<String, Long> reasons() {
            return new LinkedHashMap<>(reasons);
        }

        public synchronized List<String> lines() {
            List<String> out = new ArrayList<>();
            out.add(dev.prisma.ac.gui.Lang.t("&7Tick visti: &f", "&7Ticks seen: &f") + ticks + dev.prisma.ac.gui.Lang.t(" &7giudicati: &f", " &7judged: &f") + judged
                    + (ticks > 0 ? " &8(" + Math.round(judged * 100.0 / ticks) + "%)" : ""));
            if (judged > 0) {
                StringBuilder sb = new StringBuilder(dev.prisma.ac.gui.Lang.t("&7Scarti: ", "&7Offsets: "));
                String[] labels = {"<0.0001", "<0.001", "<0.01", "<0.03", "<0.1", "<0.5", ">=0.5"};
                for (int i = 0; i < buckets.length; i++) {
                    if (buckets[i] > 0) {
                        sb.append("&f").append(labels[i]).append(" &7").append(Math.round(buckets[i] * 1000.0 / judged) / 10.0)
                                .append("%  ");
                    }
                }
                out.add(sb.toString().trim());
                out.add(dev.prisma.ac.gui.Lang.t("&7Scarto massimo: &f", "&7Max offset: &f") + String.format(java.util.Locale.ROOT, "%.4f", maxOffset));
            }
            if (!variants.isEmpty()) {
                out.add(dev.prisma.ac.gui.Lang.t("&7Varianti che combaciano: &f", "&7Matching variants: &f") + top(variants, 4));
            }
            if (!reasons.isEmpty()) {
                out.add(dev.prisma.ac.gui.Lang.t("&7Non giudicati: &f", "&7Not judged: &f") + top(reasons, 5));
            }
            for (String w : worst) {
                out.add("&8  " + w);
            }
            return out;
        }

        private static String top(Map<String, Long> map, int n) {
            List<Map.Entry<String, Long>> list = new ArrayList<>(map.entrySet());
            list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(n, list.size()); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(list.get(i).getKey()).append(" x").append(list.get(i).getValue());
            }
            return sb.toString();
        }
    }
}
