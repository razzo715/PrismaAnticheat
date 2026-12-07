package dev.prisma.ac.data;

import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.aim.AimFactorCheck;
import dev.prisma.ac.check.aim.AimHeuristicCheck;
import dev.prisma.ac.check.aim.AimInvalidCheck;
import dev.prisma.ac.check.aim.AimModelCheck;
import dev.prisma.ac.check.aim.AimPerfectRotationCheck;
import dev.prisma.ac.check.aim.AimPatternCheck;
import dev.prisma.ac.check.aim.AimQuantizationCheck;
import dev.prisma.ac.check.aim.AimRoundingCheck;
import dev.prisma.ac.check.aim.AimSmoothingCheck;
import dev.prisma.ac.check.aim.AimSnapCheck;
import dev.prisma.ac.check.aim.AimTargetCheck;
import dev.prisma.ac.check.movement.BoatFlyCheck;
import dev.prisma.ac.check.movement.FastClimbCheck;
import dev.prisma.ac.check.movement.FlyCheck;
import dev.prisma.ac.check.movement.JesusCheck;
import dev.prisma.ac.check.movement.NoClipCheck;
import dev.prisma.ac.check.movement.PredictionCheck;
import dev.prisma.ac.check.movement.NoFallCheck;
import dev.prisma.ac.check.movement.NoSlowCheck;
import dev.prisma.ac.check.movement.SpeedCheck;
import dev.prisma.ac.check.combat.ReachCheck;
import dev.prisma.ac.check.combat.VelocityCheck;
import dev.prisma.ac.check.packet.BadPacketsCheck;
import dev.prisma.ac.check.world.ScaffoldCheck;
import dev.prisma.ac.math.EvictingList;
import dev.prisma.ac.math.Vec2f;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * All the state of a player. Lives from login to logout.
 *
 * THREADING: the fields are written only by the player's Netty thread
 * (PacketEvents guarantees ordering per channel), so no locks are needed.
 * Any call to the Bukkit API must instead be deferred to the main thread.
 */
public final class PlayerData {

    /** Beyond this value the pitch is clamped by the client and the deltas are no longer multiples of the quantum. */
    private static final float PITCH_CLAMP = 89.99f;

    private final UUID uuid;
    private final String name;
    private final List<Check> checks = new ArrayList<>();
    private final VelocityCheck velocityCheck;
    /** The engine runs once per tick, before all the checks. */
    private final dev.prisma.ac.prediction.PredictionEngine engine =
            new dev.prisma.ac.prediction.PredictionEngine();
    private volatile dev.prisma.ac.prediction.Prediction lastPrediction;
    /** 0.12.1: the exact engine (client physics redone tick by tick) and the world around it, from the main thread. */
    private final dev.prisma.ac.physics.ExactEngine exactEngine = new dev.prisma.ac.physics.ExactEngine();
    /** the Riptide launch window of the old engine's movement checks, and its answer for this movement. */
    private final RiptideWindow riptideWindow = new RiptideWindow();
    /** volatile: written on the network thread, read on the main thread too (Check#silencedByRiptide via fail). */
    private volatile boolean riptideWindowNow;
    private boolean riptideConfirmedNow;
    /** the exact engine judged this movement off (not within 1e-3), a Riptide tick inside the window too. */
    private boolean exactOffNow;
    private volatile dev.prisma.ac.physics.CollisionSnapshot collisionSnapshot;
    private final Set<UUID> debugViewers = ConcurrentHashMap.newKeySet();

    private final SensitivityResolver sensitivity = new SensitivityResolver();
    private final dev.prisma.ac.modcheck.ModCheck modCheck = new dev.prisma.ac.modcheck.ModCheck(this);
    private final CinematicDetector cinematic = new CinematicDetector();

    /** Rotation history, useful for inspecting a session after the fact. */
    private final EvictingList<Vec2f> rotationHistory = new EvictingList<>(400);

    private Vec2f rotation = Vec2f.ZERO;
    /**
     * Latest rotations with their sequence number, most recent first.
     * Safe from any thread (copied on every update).
     */
    private volatile Rot[] recentRotations = new Rot[0];
    private volatile int rotationSeq;
    private volatile int flyingSeq;

    /** A received rotation and its sequence number. */
    public static final class Rot {
        public final float yaw;
        public final float pitch;
        public final int seq;
        /** client tick in which it arrived (1.21.2+). */
        public final long tick;

        Rot(float yaw, float pitch, int seq, long tick) {
            this.yaw = yaw;
            this.pitch = pitch;
            this.seq = seq;
            this.tick = tick;
        }
    }
    private boolean firstRotation = true;
    private boolean quantizationBroken;

    private float lastDeltaYaw;
    private float lastDeltaPitch;

    private long lastAttack;
    /** 0.12.1: hits seen since joining (/prisma info: whether hits reach the checks at all). */
    private volatile long hitsSeen;
    /** 0.12.1 (26.1+): an ATTACK packet already arrived from this player (logged once). */
    private volatile boolean attackPacketSeen;
    /** v10: last mouse rotation (none arrive while a screen is open). */
    private volatile long lastLookAt;
    /**
     * "Timed" teleports (0.12.1: only those without client confirmation, long ones, the rotation forced
     * by the server, respawn): the pause lasts as before, at least 1 s from sending.
     */
    private volatile long lastTeleport;
    private volatile long lastTeleportConfirm;
    /** 0.12.1: the last confirmation was for a teleport over the budget (shorter pause after the confirmation). */
    private volatile boolean lastConfirmOverBudget;
    /** 0.12.1: movements that arrived after the last teleport confirmation. */
    private volatile int movesSinceConfirm = 2;
    /**
     * 0.12.1 (1.21.2+ clients; before, 26.3+ only): a JOIN_GAME or RESPAWN was sent and its teleport is not
     * confirmed yet. After that confirmation the client does not tick until the new level is loaded, which can take
     * seconds: it sends only the tick ends.
     */
    private volatile boolean respawnAwaitingConfirm;
    /**
     * 0.12.1: the last confirmation came after a JOIN_GAME/RESPAWN on a 1.21.2+ client, or during the load that
     * followed it (see {@link #RESPAWN_LOAD_MS}).
     */
    private volatile boolean confirmAfterRespawn;
    /**
     * 0.12.1: after a JOIN_GAME or RESPAWN (portal, death) a 1.21.2+ client sends its first movement only once the
     * level is loaded: the pause after the confirmation waits for it up to this long instead of 1 s.
     */
    private static final long RESPAWN_LOAD_MS = 15_000L;
    /**
     * the player ticks again after the last JOIN_GAME/RESPAWN, so the level is loaded: a movement packet
     * other than the PosRot reply arrived after the spawn teleport was confirmed (while loading the client sends
     * only tick ends). true until the first JOIN_GAME/RESPAWN seen.
     */
    private volatile boolean levelLoaded = true;
    /** when {@link #levelLoaded} became true, and when the last JOIN_GAME/RESPAWN was sent. */
    private volatile long levelLoadedAt;
    private volatile long spawnSentAt;
    /** the last spawn was a join (no packets of an old player can still be on the way). */
    private volatile boolean spawnIsJoin;
    /** 0.12.1: unconfirmed events that turn the view (forced rotation, respawn, clients without confirmation). */
    private volatile long lastViewEvent;
    /** 0.12.1: a teleport confirmation turned the view: the rotation samples to skip. */
    private volatile long viewTurnAt;
    private volatile int viewTurnSamples;
    /** 0.12.1: the last teleport sent (ms) and the client tick of the last confirmation (jumpreset). */
    private volatile long teleportSentAt;
    private volatile long teleportConfirmTick = -1L;
    private volatile long attackBlockedUntil;
    /** 0.12.1: safe position and corrections in progress */
    private final dev.prisma.ac.mitigation.PlayerMitigation mitigation = new dev.prisma.ac.mitigation.PlayerMitigation();

    // Updated by the MAIN THREAD, read by the Netty thread. volatile because
    // written and read by different threads.
    //
    // IMPORTANT: here we store the DIRECTION toward the target, not the angle
    // already computed. The first version stored the angle, and on a real trace
    // it became clear why that was wrong: the main thread runs every 10 ticks,
    // so the angle stayed identical for 500ms in a row and the comparison
    // "before vs after" was always between two equal numbers. The check could not
    // fire even in theory.
    // The direction instead changes slowly (the target moves little in
    // 100ms), so we sample it rarely and the angle is computed by the Netty thread
    // on every single packet, with the exact rotation of that tick.
    private volatile int lastAttackedEntityId = -1;
    private volatile float desiredYaw;
    private volatile float desiredPitch;
    private volatile long targetValidUntil;

    // Vertical state, written by the Netty thread (also read by the main thread).
    private volatile double lastY;
    private volatile double lastX;
    private volatile double lastZ;
    private boolean firstPosition = true;
    private long lastOnGround;
    private double lastDeltaXZ;
    private boolean claimedGround;
    private boolean groundTrusted;

    // Flags sampled by the MAIN THREAD every 2 ticks: from Netty you cannot
    // ask anything of the world or the player.
    private volatile boolean canFlyLegitimately;
    private volatile boolean gliding;
    private volatile boolean inLiquid;
    private volatile boolean verticalEffect;
    private volatile boolean spectator;
    private volatile int entityId = -1;
    private final double[][] targetHistory = new double[8][];
    private int targetHistoryIndex;

    /** Movement context, filled by the main thread every 2 ticks. */
    private final MovementContext context = new MovementContext();
    private final TransactionTracker transactions = new TransactionTracker();
    private final PendingVelocity.Queue pendingVelocities = new PendingVelocity.Queue();
    /** 0.12.1 (pingspoof B): the vertical of the previous movement, if it was a single tick (NaN otherwise). */
    private double prevMoveDeltaY = Double.NaN;
    private final dev.prisma.ac.check.movement.TimerCheck timerCheck;
    private dev.prisma.ac.check.movement.BoatFlyCheck boatFlyCheck;
    /** the exact engine for a boat steered by its rider. */
    private dev.prisma.ac.check.movement.BoatPhysicsCheck boatPhysicsCheck;
    private dev.prisma.ac.check.movement.HorsePhysicsCheck horsePhysicsCheck;
    /** the exact engine for a pig steered with a carrot on a stick. */
    private dev.prisma.ac.check.movement.PigPhysicsCheck pigPhysicsCheck;
    /** the exact engine for a strider steered with a warped fungus on a stick. */
    private dev.prisma.ac.check.movement.StriderPhysicsCheck striderPhysicsCheck;
    /** the exact engine on the ticks of a Riptide launch. */
    private dev.prisma.ac.check.movement.RiptidePhysicsCheck riptidePhysicsCheck;
    private dev.prisma.ac.check.combat.HandNoClipCheck handNoClipCheck;
    /** 0.12.1: hits, digging and placements together with a use (LiquidBounce MultiActions). */
    private dev.prisma.ac.check.combat.MultiActionCheck multiActionCheck;
    private dev.prisma.ac.check.world.AbortBreakingCheck abortBreakingCheck;
    /** 0.12.1: a burst of hits on a boat or minecart in one tick (LiquidBounce VehicleOneHit). */
    private dev.prisma.ac.check.combat.VehicleOneHitCheck vehicleOneHitCheck;
    /** The lure test's measure (an invisible decoy in front of the crosshair). */
    private dev.prisma.ac.check.combat.LureCheck lureCheck;
    /** 0.12.1: last USE_ITEM from the client (network thread), for multiaction. */
    private volatile long lastUseItemAt;
    private dev.prisma.ac.check.world.AirPlaceCheck airPlaceCheck;
    private dev.prisma.ac.check.combat.AutoTotemCheck autoTotemCheck;
    private dev.prisma.ac.check.movement.NoSaddleCheck noSaddleCheck;
    private dev.prisma.ac.check.movement.ElytraCheck elytraCheck;
    private dev.prisma.ac.check.world.BreakCheck breakCheck;
    private dev.prisma.ac.check.combat.InventoryCheck inventoryCheck;
    private ScaffoldCheck scaffoldCheck;
    private BadPacketsCheck badPacketsCheck;
    private dev.prisma.ac.check.world.NukerCheck nukerCheck;
    private dev.prisma.ac.check.combat.HitboxCheck hitboxCheck;

    public dev.prisma.ac.check.combat.HitboxCheck getHitboxCheck() {
        return hitboxCheck;
    }

    public dev.prisma.ac.check.world.NukerCheck getNukerCheck() {
        return nukerCheck;
    }

    private dev.prisma.ac.check.world.BaritoneCheck baritoneCheck;

    public dev.prisma.ac.check.world.BaritoneCheck getBaritoneCheck() {
        return baritoneCheck;
    }

    private dev.prisma.ac.check.world.GodBridgeCheck godBridgeCheck;

    public dev.prisma.ac.check.world.GodBridgeCheck getGodBridgeCheck() {
        return godBridgeCheck;
    }

    private dev.prisma.ac.check.combat.SuperKnockbackCheck superKnockbackCheck;
    private dev.prisma.ac.check.combat.JumpResetCheck jumpResetCheck;
    private dev.prisma.ac.record.AimRecorder aimRecorder;

    public dev.prisma.ac.check.combat.SuperKnockbackCheck getSuperKnockbackCheck() {
        return superKnockbackCheck;
    }

    public dev.prisma.ac.check.combat.JumpResetCheck getJumpResetCheck() {
        return jumpResetCheck;
    }

    private dev.prisma.ac.check.combat.SmartCritCheck smartCritCheck;

    public dev.prisma.ac.check.combat.SmartCritCheck getSmartCritCheck() {
        return smartCritCheck;
    }

    private dev.prisma.ac.check.packet.BlinkCheck blinkCheck;

    public dev.prisma.ac.check.packet.BlinkCheck getBlinkCheck() {
        return blinkCheck;
    }

    private dev.prisma.ac.check.packet.AutoRespawnCheck autoRespawnCheck;

    public dev.prisma.ac.check.packet.AutoRespawnCheck getAutoRespawnCheck() {
        return autoRespawnCheck;
    }

    /** The answers to the server's resource pack. */
    private dev.prisma.ac.check.packet.ResourcePackCheck resourcePackCheck;

    public dev.prisma.ac.check.packet.ResourcePackCheck getResourcePackCheck() {
        return resourcePackCheck;
    }

    /** AutoFish (reaction to the bite, in client ticks). */
    private dev.prisma.ac.check.world.AutoFishCheck autoFishCheck;

    public dev.prisma.ac.check.world.AutoFishCheck getAutoFishCheck() {
        return autoFishCheck;
    }

    /** v8.2: the other players as the client sees them (for the triggerbot). */
    private final ClientEntityView entityView = new ClientEntityView();
    /** 0.12.1: the ids of all the entities the client has ("decoy" hits at nonexistent ids). */
    private final SeenEntities seenEntities = new SeenEntities();
    /** 0.12.1: when the client has the server's changes to its own attributes and effects (HeldValue). */
    private final StateSync stateSync = new StateSync();
    private dev.prisma.ac.check.combat.TriggerBotCheck triggerBotCheck;
    private dev.prisma.ac.check.combat.BacktrackCheck backtrackCheck;
    // ---- v9.3 ----
    private dev.prisma.ac.check.combat.MaceCheck maceCheck;
    private dev.prisma.ac.check.combat.KeepSprintCheck keepSprintCheck;
    private ReachCheck reachCheck;

    public ReachCheck getReachCheck() {
        return reachCheck;
    }
    private dev.prisma.ac.check.combat.CriticalsCheck criticalsCheck;

    // =====================================================================
    //  v9.3: client version
    // =====================================================================

    /** The client's REAL protocol (with ViaVersion it can be older than the server). -1 = not yet known. */
    private volatile int clientProtocol = -1;
    /** 1.21.2: the first client with the tick end and the declared keys. */
    public static final int PROTOCOL_1_21_2 = 768;
    /** 1.9: the first client with the attack cooldown. */
    public static final int PROTOCOL_1_9 = 107;
    /** 1.21.9: velocity travels as LpVec3 (before: 1/8000 of a block, max 3.9). */
    public static final int PROTOCOL_1_21_9 = 773;
    /** 26.1, 26.2, 26.3 (PacketEvents 2.14.0's ClientVersion). */
    public static final int PROTOCOL_26_1 = 775;
    public static final int PROTOCOL_26_2 = 776;
    public static final int PROTOCOL_26_3 = 777;

    public int getClientProtocol() {
        return clientProtocol;
    }

    /** 0.12.1: the server's protocol (set when PacketEvents starts; 1.21.11 on the bench). */
    public static volatile int serverProtocol = 774;

    /**
     * 0.12.1 (26.x): the protocol whose physics the client runs: its own, or the server's while unknown (without
     * ViaVersion only clients of the server's version join).
     */
    public int getPhysicsProtocol() {
        int p = clientProtocol;
        return p > 0 ? p : serverProtocol;
    }

    public void setClientProtocol(int protocol) {
        if (protocol > 0) {
            this.clientProtocol = protocol;
        }
    }

    /**
     * true for 1.21.2+ clients (or of still unknown version: without
     * ViaVersion on the server only clients of the server's version join).
     *
     * Older clients join with ViaVersion/ViaBackwards, which INVENTS
     * the packets the client doesn't send: the tick end on a timer (not the
     * client's real tick) and the pressed keys derived from movement (a
     * backward push becomes "S key"). For these clients those two
     * packets are not used: the checks fall back to the behavior without them.
     */
    public boolean isModernClient() {
        int p = clientProtocol;
        return p < 0 || p >= PROTOCOL_1_21_2;
    }

    /** true for 1.8 and earlier clients (no attack cooldown). */
    public boolean isLegacyCombatClient() {
        int p = clientProtocol;
        return p > 0 && p < PROTOCOL_1_9;
    }

    // =====================================================================
    //  v9.3: hits in the tick (the sprint-hit slowdown)
    // =====================================================================
    //
    // In vanilla, hitting a PLAYER with sprint on (and the hit
    // charged over 90% since 1.9) multiplies the attacker's velocity
    // by 0.6 and turns off sprint, before that tick's movement (1.21.11:
    // Player.causeExtraKnockback, also run on the client because
    // RemotePlayer.hurtClient returns true; not on mobs). It is legitimate, and
    // the velocity check must allow it: whoever trades hits takes the
    // knockback multiplied by 0.6. It is also what keepsprint removes.

    private int hitsSinceMove;
    private int extraSlowSinceMove;
    private boolean sprintHitSinceMove;
    private boolean certainSlowSinceMove;
    /** Client ticks since the attack strength restarted from zero. */
    private int strengthTicks;
    /** false while an item change makes the cooldown uncertain. */
    private boolean strengthKnown;
    /** In the current tick there was a hit, a block action or a use (to recognize the empty swing). */
    private boolean tickHadAction;

    /**
     * Netty: an attack packet toward {@code entityId}.
     *
     * The vanilla slowdown (causeExtraKnockback) triggers on the client when
     * the hit "lands" there too: players (RemotePlayer) and End crystals
     * (EndCrystal.hurtClient), with sprint and a charged hit, or
     * always with the ATTACK_KNOCKBACK attribute. For the minimums (velocity A and B)
     * it is allowed with any target: better to miss a "reduce" on
     * mobs than to accuse someone hitting a crystal. For keepsprint a
     * CERTAIN slowdown is needed: player target, sprint, hit certainly
     * charged, positive damage, no spear.
     */
    private void noteAttackForSlow(int entityId) {
        // 0.12: the replica also follows mobs, here only players count
        boolean player = entityView.isPlayer(entityId) || ClientEntityView.DIMENSIONS.containsKey(entityId);
        hitsSinceMove++;
        if (context.heldSpear && context.heldSpearLunge) {
            // 0.12.1: also a normal hit with the spear with Lunge (lungedRecently)
            lungeAt = dev.prisma.ac.util.Clock.millis();
        }
        boolean sprint = context.packetSprinting;
        double speed = context.attrAttackSpeed > 0.0 ? context.attrAttackSpeed : 4.0;
        double delay = 20.0 / speed;
        boolean legacy = isLegacyCombatClient();
        // The tick count is reliable only with the real tick end,
        // after a hit (which also resets it on the client) and without recent item
        // changes (including those made by the server).
        long now = dev.prisma.ac.util.Clock.millis();
        boolean clock = strengthKnown && supportsTickEnd && isModernClient()
                && now - context.heldItemChangedAt > (long) (delay * 50.0) + 1000L;
        boolean uncharged = !legacy && clock && strengthTicks <= 0.9 * delay - 1.5;
        boolean charged = legacy || (clock && strengthTicks >= Math.ceil(0.9 * delay) + 2);
        if (context.attrAttackKnockback > 0.0) {
            // With ATTACK_KNOCKBACK the slowdown happens on every hit.
            extraSlowSinceMove++;
        }
        if (sprint && !sprintHitSinceMove && !uncharged) {
            sprintHitSinceMove = true;
            certainSlowSinceMove = charged && player && context.attrAttackDamage > 0.5
                    && !context.heldSpear && context.attrAttackKnockback <= 0.0;
        }
        tickHadAction = true;
        strengthTicks = 0;
        strengthKnown = true;
    }

    /**
     * How many times, at most, the hit may have multiplied the velocity by 0.6
     * before this movement. Since 1.9 once (sprint turns off
     * and the next hit is uncharged), plus one per hit with ATTACK_KNOCKBACK;
     * in 1.8 every hit with the Knockback enchantment does it again.
     */
    public int getAttackSlowCount() {
        if (hitsSinceMove == 0) {
            return 0;
        }
        if (isLegacyCombatClient() && context.heldKnockbackLevel > 0) {
            return hitsSinceMove;
        }
        return Math.min(hitsSinceMove, (sprintHitSinceMove ? 1 : 0) + extraSlowSinceMove);
    }

    /** true if before this movement there was certainly a sprinted, charged hit on a player. */
    public boolean isAttackSlowCertain() {
        return certainSlowSinceMove;
    }

    private void clearAttackSlow() {
        hitsSinceMove = 0;
        extraSlowSinceMove = 0;
        stabSinceMove = false;
        sprintHitSinceMove = false;
        certainSlowSinceMove = false;
    }

    /** Netty: main-hand swing (after a hit or a miss). */
    public void onSwingPacket() {
        replay.swing();
        if (!tickHadAction) {
            // Swing without a hit, digging or use: a missed hit (which resets the
            // attack strength) or continued digging (which doesn't reset it), or
            // a click on a block that doesn't go through (adventure, world
            // border). We can't tell: the cooldown becomes uncertain.
            strengthKnown = false;
        }
    }

    /** Netty: a block action or an item use in the tick. */
    public void onTickAction() {
        tickHadAction = true;
    }

    /**
     * Netty: a digging packet. Stopping digging resets the attack
     * strength (MultiPlayerGameMode.stopDestroyBlock), the spear
     * hit (STAB) is an attack: in any case the cooldown becomes uncertain, and the
     * spear can slow down like a sprinted hit.
     */
    public void onDigPacket(String action) {
        if ("START_DIGGING".equals(action) || "FINISHED_DIGGING".equals(action) || "STAB".equals(action)) {
            replay.event(dev.prisma.ac.util.Clock.millis(), "DIG", action);
        }
        tickHadAction = true;
        strengthTicks = 0;
        strengthKnown = false;
        // 0.12.1: a spear hit counts only with the spear in hand, one per movement. Before, every STAB was a
        // hit (slowdown allowed) and just holding the spear turned off the velocity check
        if ("STAB".equals(action) && acceptStab(context.heldSpear, context.spearSeenAt,
                dev.prisma.ac.util.Clock.millis(), stabSinceMove)) {
            stabSinceMove = true;
            hitsSinceMove++;
            extraSlowSinceMove++;
            if (context.heldSpearLunge) {
                lungeAt = dev.prisma.ac.util.Clock.millis();
            }
        }
    }

    /** 0.12.1: last spear hit with Lunge (it pushes the attacker). */
    private volatile long lungeAt;
    private boolean stabSinceMove;

    /** Spear in hand now or up to 500 ms ago (the sampler sees the slot change a tick later). */
    public static boolean acceptStab(boolean heldSpear, long spearSeenAt, long now, boolean alreadyThisMove) {
        return !alreadyThisMove && (heldSpear || (spearSeenAt != 0L && now - spearSeenAt <= 500L));
    }

    /**
     * 0.12.1: true if a spear hit with Lunge started in the last {@code millis}: the forward push
     * adds to the knockback. The velocity check stays silent only then, no longer for the spear in hand.
     */
    public boolean lungedRecently(long millis) {
        return lungeAt != 0L && dev.prisma.ac.util.Clock.millis() - lungeAt <= millis;
    }

    /** Netty: slot change or inventory click: the cooldown becomes uncertain. */
    public void onHeldItemMaybeChanged() {
        strengthTicks = 0;
        strengthKnown = false;
        // the trident of a use may have changed hand or item
        exactEngine.onHeldItemMaybeChanged();
    }

    public dev.prisma.ac.check.combat.KeepSprintCheck getKeepSprintCheck() {
        return keepSprintCheck;
    }

    public dev.prisma.ac.check.combat.MaceCheck getMaceCheck() {
        return maceCheck;
    }

    public dev.prisma.ac.check.combat.CriticalsCheck getCriticalsCheck() {
        return criticalsCheck;
    }

    /** Movements (not duplicates) that arrived in the client's current tick. */
    public int getMovesThisTick() {
        return movesThisTick;
    }

    /** v9.3: packets with a new POSITION that arrived in the current tick (rotation-only ones don't count). */
    private int positionMovesThisTick;

    public int getPositionMovesThisTick() {
        return positionMovesThisTick;
    }

    /**
     * v9.3: end of tick of a 1.8 client (after each of its movement
     * packets, which it sends every tick). It advances only the view of the
     * other players and reach B; the rest of the per-tick checks stays as is.
     */
    public void onLegacyTick() {
        handlePacketSignal(new PacketSignal(PacketSignal.Type.LEGACY_TICK, 0));
        entityView.onClientTick();
        // The hits of this tick only count for its movement.
        clearAttackSlow();
    }

    // =====================================================================
    //  1.9 - 1.21.1 clients: the movement packet as the tick end
    // =====================================================================

    /*
     * These clients have no tick end, but they send their movement packet at the END of the tick
     * (LocalPlayer.sendPosition), after the hits, swings, uses, slot changes and clicks of that tick: the packet
     * closes the tick. Only a tick in which the player moved (over 2e-4 blocks), turned or touched/left the ground
     * sends one, so between two packets there can be ticks spent standing still with the mouse still, and their
     * actions end up in the same window. A window is CERTAIN (exactly one client tick) when the movement before it
     * could not stop within one tick (in the air away from the top of a jump; on the ground with more momentum than
     * the keys can brake, no wall, no slow block) or when the packets keep the 50 ms beat, and it closes within
     * 80 ms. The checks that accept PACKET_TICK judge only certain windows and restart their history on the others.
     */
    private boolean packetTicks;
    private volatile boolean packetTickCertain;
    /** Certain windows in a row: after 3 the replica of the other entities has taken exact steps again. */
    private volatile int certainPacketTicks;
    /** Arrival of the movement that opened the current window (0 = none yet). */
    private volatile long packetTickAt;
    /** The last movement forces a packet in the next tick. */
    private boolean packetTickForced;
    /** A same-position PosRot: the tick end, unless the next packet is the item use it precedes (1.17+). */
    private volatile boolean pendingPacketTick;
    /** The PosRot that follows a teleport confirmation is the reply, not a tick end. */
    private boolean packetTickReply;
    /** What the movement packet being handled was: 0 a tick end, 1 a duplicate, 2 a same-position PosRot. */
    private int flyingKind;
    /** Last movement packet with a new position (the reminder comes only after 20 ticks without one). */
    private long packetPositionMoveAt;

    /** Netty: the kind of the movement packet being handled (RotationListener.handleFlying). */
    public void noteFlyingKind(boolean duplicate, boolean samePositionPosRot) {
        this.flyingKind = duplicate ? 1 : samePositionPosRot ? 2 : 0;
    }

    /** true for clients from 1.9 to 1.21.1 (no tick end, attack cooldown). */
    public boolean isPacketTickClient() {
        int p = clientProtocol;
        return p >= PROTOCOL_1_9 && p < PROTOCOL_1_21_2;
    }

    /**
     * true if the client's ticks are known: the real tick end (1.21.2+) or the movement packets of a 1.9 - 1.21.1
     * client. Only for the checks that also read {@link #isTickCertain()}.
     */
    public boolean hasTickClock() {
        return supportsTickEnd || packetTicks;
    }

    /**
     * true if the current tick window is surely one client tick: always with the real tick end; for a 1.9 - 1.21.1
     * client if the window was certain when it opened and is not older than 80 ms.
     */
    public boolean isTickCertain() {
        if (supportsTickEnd) {
            return true;
        }
        return packetTicks && packetTickCertain && dev.prisma.ac.util.Clock.millis() - packetTickAt <= 80L;
    }

    /** {@link #isTickCertain()} and the replica of the others has had exact steps for the last 3 ticks. */
    public boolean isTickViewSettled() {
        return supportsTickEnd || isTickCertain() && certainPacketTicks >= 3;
    }

    public boolean hasPendingPacketTick() {
        return pendingPacketTick;
    }

    /** The PosRot left pending was the duplicate before an item use: no tick end, and the window is not certain. */
    public void cancelPendingPacketTick() {
        pendingPacketTick = false;
        packetTickCertain = false;
    }

    /**
     * A movement packet of a 1.9 - 1.21.1 client has been handled (Netty thread). The duplicate sent before an item
     * use (1.17+, same position and rotation) is not a tick end; a same-position PosRot may be that duplicate or a
     * reminder with a turn, decided by the next packet ({@link #hasPendingPacketTick}).
     */
    public void onPacketMove() {
        int kind = flyingKind;
        flyingKind = 0;
        if (kind == 1) {
            return;
        }
        if (packetTickReply) {
            // the reply to a teleport, sent when the client handled it (before its tick)
            packetTickReply = false;
            packetTickCertain = false;
            return;
        }
        if (kind == 2) {
            // vanilla sends one only as the reminder of a player standing still (every 20 ticks without moving) or as
            // the duplicate before an item use: any other is a rotation inside the tick (packet rotations), which must
            // not move the clock
            if (dev.prisma.ac.util.Clock.millis() - packetPositionMoveAt >= 900L) {
                pendingPacketTick = true;
            }
            return;
        }
        onPacketTick();
    }

    /** Closes the current window of a 1.9 - 1.21.1 client and opens the next one. */
    public void onPacketTick() {
        pendingPacketTick = false;
        long now = dev.prisma.ac.util.Clock.millis();
        boolean certain = isTickCertain();
        long gap = packetTickAt == 0L ? -1L : now - packetTickAt;
        packetTicks = true;
        // for a window that is not certain, as many ticks as its duration suggests; the tick number advances
        // before the signal, as in onTickEnd
        int steps = certain || gap < 0L ? 1 : (int) Math.max(1L, Math.min(20L, Math.round(gap / 50.0)));
        clientTick += steps;
        handlePacketSignal(new PacketSignal(PacketSignal.Type.PACKET_TICK, certain ? 1 : 0));
        // the client's interpolation takes its steps after the checks that judge the start-of-tick view
        entityView.setViewer(lastX, lastZ);
        for (int i = 0; i < steps; i++) {
            entityView.onClientTick();
        }
        if (clientTick % 100 < steps) {
            entityView.pruneFar(lastX, lastZ, 256.0);
        }
        certainPacketTicks = certain ? Math.min(1000, certainPacketTicks + 1) : 0;
        // the next window: certain if this movement cannot stop in one tick, or if the beat is regular
        packetTickCertain = packetTickForced || gap >= 30L && gap <= 70L;
        packetTickForced = false;
        packetTickAt = now;
        tickHadAction = false;
        clearAttackSlow();
    }

    /**
     * A 1.9 - 1.21.1 client's movement: true if the next tick surely moves it by more than 2e-4 (so it sends a packet
     * whatever the keys do). Out of the simple cases (liquids, climbing, slow or soft blocks, walls, vehicles,
     * gliding, sneaking at an edge) false: the window then counts as certain only by its beat.
     */
    private boolean forcesNextPacket(double dx, double dy, double dz, boolean onGround) {
        long hold = Math.max(0, getTransactionPing()) + 300L;
        MovementContext c = context;
        if (inVehicle || isGliding() || c.inWater || c.onClimbable || c.inWeb || c.insideBlock
                || MovementContext.recent(c.lastWaterAt, hold) || MovementContext.recent(c.lastLavaAt, hold)
                || MovementContext.recent(c.lastClimbableAt, hold) || MovementContext.recent(c.lastWebAt, hold)
                || MovementContext.recent(c.lastPowderSnowAt, hold) || MovementContext.recent(c.lastBerryBushAt, hold)
                || MovementContext.recent(c.lastBubbleAt, hold) || MovementContext.recent(c.lastHoneyAt, hold)
                || MovementContext.recent(c.lastSoulSandAt, hold) || MovementContext.recent(c.lastWallAt, hold)
                || MovementContext.recent(c.lastEntitySupportAt, hold) || MovementContext.recent(c.lastPistonAt, hold)
                || MovementContext.recent(c.ceilingAt, hold) || MovementContext.recent(c.lastSlowFallingAt, hold)
                || MovementContext.recent(c.lastLevitationAt, hold) || recentlyTeleported()) {
            return false;
        }
        double h = Math.hypot(dx, dz);
        if (!onGround) {
            // gravity changes the vertical speed every tick; the horizontal one keeps 91% (air control 0.026)
            double nextDy = (dy - c.attrGravityMax) * 0.98;
            return Math.abs(nextDy) > 0.003 || h * 0.91 > 0.026 * Math.max(1.0, c.attrSpeed / 0.1) + 0.005;
        }
        if (c.packetSneaking) {
            return false; // the sneak stops the player at the edges
        }
        // on the ground the momentum left must exceed the strongest braking of the keys (sprint, slippery
        // blocks accelerate less) plus the pushes of the entities in contact
        double friction = Math.max(0.05, c.frictionMin);
        double brake = Math.max(0.1, c.attrSpeed) * 1.3 * (0.21600002 / (friction * friction * friction))
                + 0.05 * Math.max(0, c.nearbyPushers);
        return h * friction * 0.91 > brake + 0.005;
    }

    /** Last right click on a block (main thread), for the scaffold cursor. */
    public static final class Interaction {
        public final int x;
        public final int y;
        public final int z;
        /** The clicked face (BlockFace name: UP, NORTH...), or null. */
        public final String face;
        public final double[] point;
        public final long at;

        public Interaction(int x, int y, int z, String face, double[] point, long at) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.point = point;
            this.at = at;
        }
    }

    private volatile Interaction lastInteraction;
    private volatile double lastMoveX;
    private volatile double lastMoveZ;

    public Interaction getLastInteraction() {
        return lastInteraction;
    }

    public void setLastInteraction(Interaction interaction) {
        this.lastInteraction = interaction;
    }

    public double getLastMoveX() {
        return lastMoveX;
    }

    public double getLastMoveZ() {
        return lastMoveZ;
    }

    // ---- v4: client tick, Netty position, gliding ----
    /** The client sends the tick end (1.21.2+): ticks are counted exactly. */
    private volatile boolean supportsTickEnd;
    /**
     * Movement packets that arrived since joining without any tick
     * end. A 1.21.2+ client that NEVER sends it silently keeps
     * all the per-tick checks off: badpackets (tickEnd) flags it.
     */
    private long movesWithoutTickEnd;
    /** Tick ends that arrived since the last position packet. */
    private int ticksSinceMove;
    /** Movement packets within the client's current tick. */
    private int movesThisTick;
    /** Item uses "in the air" in the tick (each one is preceded by an extra position). */
    private int useItemsThisTick;
    /**
     * one of our teleports was just confirmed and its PosRot reply (clients before 26.3) is the next
     * movement packet. Set by the confirmation, taken by that packet ({@link #takeTeleportReply}), dropped at the
     * tick end. Network thread.
     */
    private boolean teleportReplyPending;
    /** the movement packet being handled is that PosRot reply ({@link #takeTeleportReply}). */
    private boolean replyMovement;
    /** teleport replies among this tick's movement packets: sent when the client handles the teleport. */
    private int teleportRepliesThisTick;
    /** 0.12.1: the position at the last tick end (NaN until there is one). Network thread. */
    private double tickStartX = Double.NaN;
    private double tickStartY = Double.NaN;
    private double tickStartZ = Double.NaN;
    /** Client tick counter (tick ends received). */
    private volatile long clientTick;
    private volatile long lastMoveAt;
    private boolean lastMoveIdle = true;
    /** Last position that arrived from Netty, read by the sampler on the main thread. */
    private volatile double[] packetPosition;
    /**
     * All the positions that arrived from Netty since the last sample, with the arrival
     * time: {x, y, z, ms}. The sampler looks at ALL of them. With jitter,
     * the landing and the following jump often arrive between two server
     * ticks: looking only at the last position the main thread never saw
     * the player on the ground, and the ground trust never recharged.
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<double[]> recentPositions =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /**
     * 0.12.1: positions that arrived from Netty since the main thread's last sample. Normally 1-2; in a
     * burst after a network silence 15-20, and the engine judges them without the world having seen them.
     */
    private final java.util.concurrent.atomic.AtomicInteger unsampledMoves = new java.util.concurrent.atomic.AtomicInteger();
    /** Last "start gliding" (START_FALL_FLYING) sent by the client. */
    private volatile long glidePacketAt;
    private volatile boolean glidePacketActive;
    /** Last time the server allowed them to fly. */
    private volatile long couldFlyAt;
    private volatile long lastDamage;
    /** 0.12.1: last damage WITHOUT knockback (fire, poison, magma, cactus, fall...). */
    private volatile long lastSoftDamage;
    /** Last push sent by the server (ENTITY_VELOCITY), even without damage. */
    private volatile long lastPush;
    /** 0.12.1: the velocity the server sends right after damage without knockback (small). */
    private volatile long lastSoftPush;
    private boolean inVehicle;
    private boolean onGround;
    private int transactionPing;

    private double totalVl;
    /**
     * Score that leads to punishments, kept SEPARATE from totalVl.
     * Only checks marked punishable contribute to it: this way a check still
     * being tuned can fill the alerts without being able to ban anyone.
     */
    private double punishVl;

    public PlayerData(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
        // Check registration. To add one, a single line here is enough.
        this.checks.add(new AimQuantizationCheck(this));
        this.checks.add(new AimPatternCheck(this));
        this.checks.add(new AimSnapCheck(this));
        this.checks.add(new AimSmoothingCheck(this));
        this.checks.add(new AimInvalidCheck(this));
        this.checks.add(new AimRoundingCheck(this));
        this.checks.add(new AimFactorCheck(this));
        this.checks.add(new AimPerfectRotationCheck(this));
        this.checks.add(new AimModelCheck(this));
        this.checks.add(new AimHeuristicCheck(this));
        this.checks.add(new dev.prisma.ac.check.aim.AimRestCheck(this));
        this.checks.add(new dev.prisma.ac.check.aim.AimNoiseCheck(this));
        this.checks.add(new AimTargetCheck(this));
        this.checks.add(new dev.prisma.ac.check.aim.AimRnnCheck(this));
        this.checks.add(modCheck);
        this.scaffoldCheck = new ScaffoldCheck(this);
        this.checks.add(scaffoldCheck);
        this.checks.add(new FlyCheck(this));
        this.badPacketsCheck = new BadPacketsCheck(this);
        this.checks.add(badPacketsCheck);
        this.checks.add(new SpeedCheck(this));
        this.checks.add(new NoSlowCheck(this));
        this.checks.add(new JesusCheck(this));
        this.checks.add(new FastClimbCheck(this));
        this.boatFlyCheck = new BoatFlyCheck(this);
        this.checks.add(boatFlyCheck);
        this.boatPhysicsCheck = new dev.prisma.ac.check.movement.BoatPhysicsCheck(this);
        this.checks.add(boatPhysicsCheck);
        this.horsePhysicsCheck = new dev.prisma.ac.check.movement.HorsePhysicsCheck(this);
        this.checks.add(horsePhysicsCheck);
        this.pigPhysicsCheck = new dev.prisma.ac.check.movement.PigPhysicsCheck(this);
        this.checks.add(pigPhysicsCheck);
        this.striderPhysicsCheck = new dev.prisma.ac.check.movement.StriderPhysicsCheck(this);
        this.checks.add(striderPhysicsCheck);
        this.riptidePhysicsCheck = new dev.prisma.ac.check.movement.RiptidePhysicsCheck(this);
        this.checks.add(riptidePhysicsCheck);
        this.checks.add(new NoFallCheck(this));
        this.checks.add(new NoClipCheck(this));
        this.checks.add(new PredictionCheck(this));
        this.reachCheck = new ReachCheck(this);
        this.checks.add(reachCheck);
        this.handNoClipCheck = new dev.prisma.ac.check.combat.HandNoClipCheck(this);
        this.checks.add(handNoClipCheck);
        this.multiActionCheck = new dev.prisma.ac.check.combat.MultiActionCheck(this);
        this.checks.add(multiActionCheck);
        this.abortBreakingCheck = new dev.prisma.ac.check.world.AbortBreakingCheck(this);
        this.checks.add(abortBreakingCheck);
        this.vehicleOneHitCheck = new dev.prisma.ac.check.combat.VehicleOneHitCheck(this);
        this.checks.add(vehicleOneHitCheck);
        this.checks.add(new dev.prisma.ac.check.movement.NoWebCheck(this));
        this.velocityCheck = new VelocityCheck(this);
        this.checks.add(velocityCheck);
        this.checks.add(new dev.prisma.ac.check.movement.LowHopCheck(this));
        this.hitboxCheck = new dev.prisma.ac.check.combat.HitboxCheck(this);
        this.checks.add(hitboxCheck);
        this.criticalsCheck = new dev.prisma.ac.check.combat.CriticalsCheck(this);
        this.checks.add(criticalsCheck);
        this.checks.add(new dev.prisma.ac.check.combat.AutoClickerCheck(this));
        this.checks.add(new dev.prisma.ac.check.combat.KillAuraCheck(this));
        this.airPlaceCheck = new dev.prisma.ac.check.world.AirPlaceCheck(this);
        this.checks.add(airPlaceCheck);
        this.checks.add(new dev.prisma.ac.check.movement.SimulationCheck(this));
        this.checks.add(new dev.prisma.ac.check.movement.PhysicsCheck(this));
        this.autoTotemCheck = new dev.prisma.ac.check.combat.AutoTotemCheck(this);
        this.checks.add(autoTotemCheck);
        this.noSaddleCheck = new dev.prisma.ac.check.movement.NoSaddleCheck(this);
        this.checks.add(noSaddleCheck);
        this.checks.add(new dev.prisma.ac.check.packet.FastUseCheck(this));

        this.timerCheck = new dev.prisma.ac.check.movement.TimerCheck(this);
        this.checks.add(timerCheck);
        this.checks.add(timerCheck.deficit());

        // ---- v4: new checks ----
        this.checks.add(new dev.prisma.ac.check.movement.StepCheck(this));
        this.checks.add(new dev.prisma.ac.check.movement.HighJumpCheck(this));
        this.checks.add(new dev.prisma.ac.check.movement.LongJumpCheck(this));
        this.checks.add(new dev.prisma.ac.check.movement.StrafeCheck(this));
        this.elytraCheck = new dev.prisma.ac.check.movement.ElytraCheck(this);
        this.checks.add(elytraCheck);
        this.checks.add(new dev.prisma.ac.check.movement.SprintCheck(this));
        this.breakCheck = new dev.prisma.ac.check.world.BreakCheck(this);
        this.checks.add(breakCheck);
        this.inventoryCheck = new dev.prisma.ac.check.combat.InventoryCheck(this);
        this.checks.add(inventoryCheck);
        // ---- v9 ----
        this.nukerCheck = new dev.prisma.ac.check.world.NukerCheck(this);
        this.checks.add(nukerCheck);

        // ---- v8.2 ----
        this.triggerBotCheck = new dev.prisma.ac.check.combat.TriggerBotCheck(this, entityView);
        this.checks.add(triggerBotCheck);
        // ---- v9.2 ----
        this.backtrackCheck = new dev.prisma.ac.check.combat.BacktrackCheck(this, entityView);
        this.checks.add(backtrackCheck);
        // ---- v9.3 ----
        this.maceCheck = new dev.prisma.ac.check.combat.MaceCheck(this);
        this.checks.add(maceCheck);
        this.keepSprintCheck = new dev.prisma.ac.check.combat.KeepSprintCheck(this);
        this.checks.add(keepSprintCheck);
        // ---- 0.11: killaura ----
        // 0.12.1: aim assist reads the reaction check's blocks (same-tick response only)
        dev.prisma.ac.check.combat.AimAssistCheck assistCheck = new dev.prisma.ac.check.combat.AimAssistCheck(this);
        this.checks.add(new dev.prisma.ac.check.combat.KillAuraReactionCheck(this, entityView, assistCheck));
        this.checks.add(assistCheck);
        this.checks.add(new dev.prisma.ac.check.combat.AimDeterminismCheck(this, entityView));
        this.lureCheck = new dev.prisma.ac.check.combat.LureCheck(this, entityView);
        this.checks.add(lureCheck);
        this.checks.add(new dev.prisma.ac.check.combat.DroppedAttackCheck(this, entityView));
        this.checks.add(new dev.prisma.ac.check.combat.SilentAuraCheck(this));
        // 0.12.1: the view flicked off the target in the tick before the hit (knockback turned)
        this.checks.add(new dev.prisma.ac.check.combat.HitFlickCheck(this));
        this.checks.add(new dev.prisma.ac.check.combat.SwitchAuraCheck(this));
        // ---- 0.12: path bots ----
        this.baritoneCheck = new dev.prisma.ac.check.world.BaritoneCheck(this);
        this.checks.add(baritoneCheck);
        // ---- 0.12: LiquidBounce (aim, rotations within the tick, god bridge) ----
        this.checks.add(new dev.prisma.ac.check.combat.LockPointCheck(this, entityView));
        // 0.12.1: LiquidBounce's Aimbot module with "Requires: Click" (the real view, one tick into the hitbox)
        this.checks.add(new dev.prisma.ac.check.combat.StillSnapCheck(this, entityView));
        // 0.12.1: the same module when the view is not still: 90 degrees and more in one tick, there
        // and back or straight into the hitbox
        this.checks.add(new dev.prisma.ac.check.aim.HugeTurnCheck(this, entityView));
        // 0.12.1: the aim that locks on and lets go always at the same distance (a fixed range)
        this.checks.add(new dev.prisma.ac.check.aim.FixedRangeCheck(this, entityView));
        // 0.12.1: the #AIM rows of /prisma record
        this.aimRecorder = new dev.prisma.ac.record.AimRecorder(this, entityView);
        // 0.12.1: ballistic aim (bow, crossbow, trident, thrown items) against the exact trajectory
        this.checks.add(new dev.prisma.ac.check.combat.ProjectileAimCheck(this, entityView));
        this.checks.add(new dev.prisma.ac.check.aim.MultiRotationCheck(this));
        this.godBridgeCheck = new dev.prisma.ac.check.world.GodBridgeCheck(this);
        this.checks.add(godBridgeCheck);
        // Eagle and automatic parkour, from the exact engine's edge timing
        this.checks.add(new dev.prisma.ac.check.world.EdgeTimingCheck(this));
        // automatic saves from falls (AutoMLG)
        this.checks.add(new dev.prisma.ac.check.movement.ClutchCheck(this));
        // anti-AFK macros (the repeated movements of a macro, not being AFK)
        this.checks.add(new dev.prisma.ac.check.world.AfkMacroCheck(this));
        // silent rotations seen from the movement (the exact engine's yaw of the keys)
        this.checks.add(new dev.prisma.ac.check.movement.MoveFixCheck(this));
        // ---- 0.12: SuperKnockback (sprint reset) and jump reset from the key ----
        this.superKnockbackCheck = new dev.prisma.ac.check.combat.SuperKnockbackCheck(this);
        this.checks.add(superKnockbackCheck);
        this.jumpResetCheck = new dev.prisma.ac.check.combat.JumpResetCheck(this);
        this.checks.add(jumpResetCheck);
        // the hit held back to the first critical tick of every jump (smart criticals)
        this.smartCritCheck = new dev.prisma.ac.check.combat.SmartCritCheck(this, entityView);
        this.checks.add(smartCritCheck);
        // ---- 0.12: Blink / FakeLag ----
        this.blinkCheck = new dev.prisma.ac.check.packet.BlinkCheck(this);
        this.checks.add(blinkCheck);
        // ---- 0.12: FastFall, AutoRespawn, Derp (from the hack list) ----
        this.checks.add(new dev.prisma.ac.check.movement.FastFallCheck(this));
        this.autoRespawnCheck = new dev.prisma.ac.check.packet.AutoRespawnCheck(this);
        this.checks.add(autoRespawnCheck);
        this.resourcePackCheck = new dev.prisma.ac.check.packet.ResourcePackCheck(this);
        this.checks.add(resourcePackCheck);
        this.autoFishCheck = new dev.prisma.ac.check.world.AutoFishCheck(this);
        this.checks.add(autoFishCheck);
        this.checks.add(new dev.prisma.ac.check.aim.DerpCheck(this));
        // ---- 0.12 staff: automatic armor, packet limiter ----
        this.autoArmorCheck = new dev.prisma.ac.check.combat.AutoArmorCheck(this);
        this.checks.add(autoArmorCheck);
        this.packetLimitCheck = new dev.prisma.ac.check.packet.PacketLimitCheck(this);
        this.checks.add(packetLimitCheck);
        // ---- 0.12 staff: ping spoof, mount speed ----
        this.pingSpoofCheck = new dev.prisma.ac.check.packet.PingSpoofCheck(this);
        this.checks.add(pingSpoofCheck);
        this.fakeLagCheck = new dev.prisma.ac.check.packet.FakeLagCheck(this);
        this.checks.add(fakeLagCheck);
        this.mountSpeedCheck = new dev.prisma.ac.check.movement.MountSpeedCheck(this);
        this.checks.add(mountSpeedCheck);
        // ---- 0.12: End crystals and anchors ----
        this.autoCrystalCheck = new dev.prisma.ac.check.combat.AutoCrystalCheck(this);
        this.checks.add(autoCrystalCheck);
        // weapon only for the tick of the hit (slot change after the hit, same tick)
        this.autoWeaponCheck = new dev.prisma.ac.check.combat.AutoWeaponCheck(this);
        this.checks.add(autoWeaponCheck);
        this.autoAnchorCheck = new dev.prisma.ac.check.combat.AutoAnchorCheck(this);
        this.checks.add(autoAnchorCheck);
        // ---- 0.12: anti cactus ----
        this.antiCactusCheck = new dev.prisma.ac.check.movement.AntiCactusCheck(this);
        this.checks.add(antiCactusCheck);
        // ---- 0.12: the invisible bot for killaura ----
        this.auraBotCheck = new dev.prisma.ac.check.combat.AuraBotCheck(this);
        this.checks.add(auraBotCheck);
    }

    // =====================================================================
    //  0.12: packet order within the tick, crystals and anchors
    // =====================================================================

    /** The packet tape of the client tick (see TickTape). */
    private final TickTape tickTape = new TickTape(this);
    private final dev.prisma.ac.check.combat.AutoCrystalCheck autoCrystalCheck;
    private final dev.prisma.ac.check.combat.AutoWeaponCheck autoWeaponCheck;
    private final dev.prisma.ac.check.combat.AutoAnchorCheck autoAnchorCheck;

    public TickTape getTickTape() {
        return tickTape;
    }

    public dev.prisma.ac.check.combat.AutoCrystalCheck getAutoCrystalCheck() {
        return autoCrystalCheck;
    }

    /** the shield seen by the client comes from the packet send task (ShieldWatch). */
    public dev.prisma.ac.check.combat.AutoWeaponCheck getAutoWeaponCheck() {
        return autoWeaponCheck;
    }

    public dev.prisma.ac.check.combat.AutoAnchorCheck getAutoAnchorCheck() {
        return autoAnchorCheck;
    }

    private final dev.prisma.ac.check.movement.AntiCactusCheck antiCactusCheck;

    public dev.prisma.ac.check.movement.AntiCactusCheck getAntiCactusCheck() {
        return antiCactusCheck;
    }

    private final dev.prisma.ac.check.combat.AuraBotCheck auraBotCheck;

    public dev.prisma.ac.check.combat.AuraBotCheck getAuraBotCheck() {
        return auraBotCheck;
    }

    // =====================================================================
    //  0.12 staff: exemptions and zones, replay, automatic armor, limiter
    // =====================================================================

    /** Timed exemptions (API, /prisma exempt) and zones without checks (worlds, regions). */
    private final CheckGate gate = new CheckGate();
    /** The player's last seconds, for the evidence saved on ban. */
    private final dev.prisma.ac.log.ReplayBuffer replay = new dev.prisma.ac.log.ReplayBuffer();
    private final dev.prisma.ac.check.combat.AutoArmorCheck autoArmorCheck;
    private final dev.prisma.ac.check.packet.PacketLimitCheck packetLimitCheck;
    private final dev.prisma.ac.check.packet.PingSpoofCheck pingSpoofCheck;
    /** 0.12.1: constant delay added by the client (game ping versus TCP network ping). */
    private final dev.prisma.ac.check.packet.FakeLagCheck fakeLagCheck;
    private final dev.prisma.ac.check.movement.MountSpeedCheck mountSpeedCheck;
    /** The last prediction already written to the replay (one line per movement, not per rotation). */
    private dev.prisma.ac.prediction.Prediction replayPrediction;

    public CheckGate getGate() {
        return gate;
    }

    public dev.prisma.ac.log.ReplayBuffer getReplay() {
        return replay;
    }

    public dev.prisma.ac.check.combat.AutoArmorCheck getAutoArmorCheck() {
        return autoArmorCheck;
    }

    public dev.prisma.ac.check.packet.PacketLimitCheck getPacketLimitCheck() {
        return packetLimitCheck;
    }

    public dev.prisma.ac.check.packet.PingSpoofCheck getPingSpoofCheck() {
        return pingSpoofCheck;
    }

    public dev.prisma.ac.check.packet.FakeLagCheck getFakeLagCheck() {
        return fakeLagCheck;
    }

    public dev.prisma.ac.check.movement.MountSpeedCheck getMountSpeedCheck() {
        return mountSpeedCheck;
    }

    public dev.prisma.ac.check.movement.BoatPhysicsCheck getBoatPhysicsCheck() {
        return boatPhysicsCheck;
    }

    public dev.prisma.ac.check.movement.HorsePhysicsCheck getHorsePhysicsCheck() {
        return horsePhysicsCheck;
    }

    public dev.prisma.ac.check.movement.PigPhysicsCheck getPigPhysicsCheck() {
        return pigPhysicsCheck;
    }

    public dev.prisma.ac.check.movement.StriderPhysicsCheck getStriderPhysicsCheck() {
        return striderPhysicsCheck;
    }

    public dev.prisma.ac.check.movement.RiptidePhysicsCheck getRiptidePhysicsCheck() {
        return riptidePhysicsCheck;
    }

    public dev.prisma.ac.check.movement.NoSaddleCheck getNoSaddleCheck() {
        return noSaddleCheck;
    }

    /** A replay line for the last movement packet (Netty thread). */
    public void recordReplayTick() {
        double[] pos = packetPosition;
        if (pos == null) {
            return;
        }
        float offset = Float.NaN;
        dev.prisma.ac.prediction.Prediction prediction = lastPrediction;
        if (prediction != null && prediction != replayPrediction) {
            replayPrediction = prediction;
            if (prediction.isPredictable()) {
                offset = (float) prediction.getOffset();
            }
        }
        byte state = 0;
        if (onGround) {
            state |= dev.prisma.ac.log.ReplayBuffer.GROUND;
        }
        if (context.packetSprinting) {
            state |= dev.prisma.ac.log.ReplayBuffer.SPRINT;
        }
        if (context.packetSneaking) {
            state |= dev.prisma.ac.log.ReplayBuffer.SNEAK;
        }
        if (context.usingItem) {
            state |= dev.prisma.ac.log.ReplayBuffer.USING;
        }
        if (inVehicle) {
            state |= dev.prisma.ac.log.ReplayBuffer.VEHICLE;
        }
        replay.tick(dev.prisma.ac.util.Clock.millis(), pos[0], pos[1], pos[2],
                Float.isNaN(pktYaw) ? 0f : pktYaw, pktPitch, state, offset, (int) clientTick);
    }

    public ClientEntityView getEntityView() {
        return entityView;
    }

    public SeenEntities getSeenEntities() {
        return seenEntities;
    }

    public StateSync getStateSync() {
        return stateSync;
    }

    public dev.prisma.ac.check.combat.BacktrackCheck getBacktrackCheck() {
        return backtrackCheck;
    }

    public dev.prisma.ac.check.combat.TriggerBotCheck getTriggerBotCheck() {
        return triggerBotCheck;
    }

    public void handleRotation(Vec2f newRotation) {
        if (firstRotation) {
            this.rotation = newRotation;
            this.firstRotation = false;
            return;
        }

        RotationUpdate update = new RotationUpdate(this, this.rotation, newRotation);
        this.rotation = newRotation;
        this.rotationHistory.add(newRotation);
        // Copy readable from the main thread (the history above is Netty-only).
        Rot[] previous = this.recentRotations;
        Rot[] next = new Rot[Math.min(16, previous.length + 1)];
        next[0] = new Rot(newRotation.getX(), newRotation.getY(), ++rotationSeq, clientTick);
        System.arraycopy(previous, 0, next, 1, next.length - 1);
        this.recentRotations = next;

        // The guards and the resolver run BEFORE the checks,
        // so the checks read a state that is already consistent for this tick.
        this.cinematic.process(update);
        this.quantizationBroken = feedResolver(update);

        Platform plugin = Platform.get();
        if (plugin != null && plugin.recorder() != null) {
            plugin.recorder().record(this, update);
        }

        if (!update.isStationary()) {
            this.lastLookAt = dev.prisma.ac.util.Clock.millis();
            for (Check check : checks) {
                check.onRotation(update);
            }
        }

        this.lastDeltaYaw = update.getDeltaYaw();
        this.lastDeltaPitch = update.getDeltaPitch();
        if (viewTurnSamples > 0) {
            viewTurnSamples--; // 0.12.1: a sample after the teleport confirmation has gone by
        }
    }

    /**
     * Feeds the sensitivity resolver using the PITCH.
     *
     * Why the pitch and not the yaw: the pitch lives between -90 and +90, so the 32-bit
     * float always represents it with good precision. The yaw instead
     * accumulates without limits (a player spinning in place reaches
     * thousands of degrees) and there an ulp becomes huge compared to the quantum.
     */
    private boolean feedResolver(RotationUpdate update) {
        if (cinematic.isCinematic() || viewTurnedByServer() || inVehicle) {
            return false;
        }

        float from = update.getFrom().getY();
        float to = update.getTo().getY();

        // Pitch clamped at the top or bottom: the client truncates the movement
        // and the resulting delta is no longer a multiple of the quantum.
        if (Math.abs(from) >= PITCH_CLAMP || Math.abs(to) >= PITCH_CLAMP) {
            return false;
        }

        // in double: subtracting two floats in float would round
        double delta = Math.abs((double) to - (double) from);
        if (delta < 0.02 || delta > 30.0) {
            return false;
        }

        return sensitivity.feed(delta, Math.max(Math.abs(from), Math.abs(to)));
    }

    /** Compatibility: without the collision flag. */
    public void handleMovement(double y, double x, double z, boolean onGround) {
        handleMovement(y, x, z, onGround, false);
    }

    /** Called by the Netty thread on every packet that changes the position. */
    public void handleMovement(double y, double x, double z, boolean onGround, boolean horizontalCollision) {
        // We do NOT trust onGround: it comes from the client, and every fly cheat and
        // every NoFall sends it as true precisely for this reason. The claim
        // counts only if the sampler saw a real support (with the collision
        // box, at the packet's position or at the accepted one), or
        // saw one in the last 250 ms.
        this.packetPosition = new double[]{x, y, z};
        long arrived = dev.prisma.ac.util.Clock.millis();
        recentPositions.add(new double[]{x, y, z, arrived});
        if (onGround && !firstPosition && (x != lastX || z != lastZ)) {
            // 0.12.1: vanilla resolves the vertical move first, at the start-of-tick x/z: a client landing on the
            // edge of a step and moving past it in the same tick (going down stairs) is on ground for that tick with
            // nothing under its final position. The sampler also looks there, at the new height.
            recentPositions.add(new double[]{lastX, y, lastZ, arrived});
        }
        unsampledMoves.incrementAndGet();
        // 0.12.1: 60 (was 16): a burst after a second of silence carries 20 ticks, the sampler sees them all (up to two
        // points per tick: the end position and, on a landing that moved, the start-of-tick x/z)
        while (recentPositions.size() > 60) {
            recentPositions.poll();
        }
        this.claimedGround = onGround;
        boolean supportedRecently = dev.prisma.ac.util.Clock.millis() - context.lastSupportedAt < 250L;
        this.groundTrusted = onGround && (context.supportedByBlock || supportedRecently);
        if (groundTrusted) {
            this.lastOnGround = dev.prisma.ac.util.Clock.millis();
        }
        if (onGround) {
            // Touching the ground ends gliding client-side.
            this.glidePacketActive = false;
        }

        // How many client ticks this packet covers.
        long now = dev.prisma.ac.util.Clock.millis();
        // The vanilla client sends ONE position for each tick in which it moves:
        // even when it lags (runs several ticks in a row) each tick has its own
        // packet, they just arrive grouped. Estimating the ticks
        // from the server clock (as v7 did) mistook network jitter
        // for merged ticks. On 1.21.2+ clients the tick ends are counted
        // (exact: >1 only after idle ticks, which the client skips); on the others
        // a packet is a tick.
        int ticks;
        boolean exact;
        if (supportsTickEnd) {
            ticks = Math.max(1, ticksSinceMove);
            exact = true;
        } else {
            ticks = 1;
            exact = false;
        }
        this.ticksSinceMove = 0;
        this.lastMoveAt = now;
        this.positionMovesThisTick++;
        this.moveIndex++;

        if (firstPosition) {
            this.lastY = y;
            this.lastX = x;
            this.lastZ = z;
            this.firstPosition = false;
            return;
        }
        double deltaY = y - lastY;
        this.lastY = y;

        // "Airborne" state, for the criticals check.
        if (groundTrusted) {
            if (!wasGroundTrustedForAir) {
                this.lastFlightRise = airRise;
                this.lastFlightDrop = takeoffY - y;
                this.landedAt = dev.prisma.ac.util.Clock.millis();
            }
            this.takeoffY = y;
            this.airRise = 0.0;
            this.takeoffAt = dev.prisma.ac.util.Clock.millis();
        } else {
            this.airRise = Math.max(airRise, y - takeoffY);
        }
        this.wasGroundTrustedForAir = groundTrusted;
        if (Math.abs(deltaY) < 1.0e-9 && !onGround && context.supportedByBlock) {
            this.standingNotClaimedTicks++;
        } else {
            this.standingNotClaimedTicks = 0;
        }

        double deltaX = x - lastX;
        double deltaZ = z - lastZ;
        double deltaXZ = Math.hypot(deltaX, deltaZ);
        this.lastX = x;
        this.lastZ = z;
        this.lastDeltaXZ = deltaXZ;
        this.lastMoveX = deltaX;
        this.lastMoveZ = deltaZ;
        this.lastMoveIdle = deltaXZ < 0.01 && Math.abs(deltaY) < 0.01;
        if (isPacketTickClient()) {
            this.packetTickForced = forcesNextPacket(deltaX, deltaY, deltaZ, onGround);
            this.packetPositionMoveAt = now;
        }

        MovementUpdate update = new MovementUpdate(deltaX, deltaY, deltaZ, deltaXZ, onGround,
                x, y, z, horizontalCollision, ticks, exact);
        badPacketsCheck.onPosition(x, y, z, deltaXZ, deltaY);

        // First the state of the pushes (which ones can appear in THIS
        // movement, according to the transactions), then the engine, then the checks:
        // all of them read the same verdict.
        pendingVelocities.tick(transactions);
        // 0.12.1: a knockback already in the movement when the client hasn't yet answered the PING sent before
        // it: PINGs held back on purpose (PingSpoof). The pushes move to the wide window, pingspoof takes note.
        // Only a vertical the player wouldn't make on their own: not one that continues the previous movement
        // (a plugin, or the forced push, sending the player back the velocity it already has), not still, not a jump.
        double naturalAir = (prevMoveDeltaY - context.attrGravityMax) * (double) 0.98F;
        boolean natural = Double.isNaN(prevMoveDeltaY) || Math.abs(deltaY - naturalAir) < 0.01
                || Math.abs(deltaY) < 0.01
                || Math.abs(deltaY - (context.attrJump + 0.1 * Math.max(0, context.jumpBoostAmplifier))) < 0.01;
        if (!natural && !inVehicle && !recentlyTeleported() && !isBedrockClient()) {
            PendingVelocity early = pendingVelocities.findEarly(deltaX, deltaY, deltaZ, transactions,
                    pingSpoofCheck.earlyTolerance(), Math.max(0.15, context.attrSpeed * 1.3 + 0.03));
            if (early != null) {
                pingSpoofCheck.onEarlyKnockback(early, transactions.lastSentSeq() - transactions.ackedSeq());
            }
        }
        this.prevMoveDeltaY = update.getTicks() <= 1 ? deltaY : Double.NaN;
        // the Riptide launch window, before the engines: a release read by this movement opens it (the
        // sampler's count before its flag, see MovementContext#riptideSamples)
        exactEngine.decideRelease(this, update);
        int riptideSamples = context.riptideSamples;
        boolean riptideSampled = context.riptiding;
        if (exactEngine.releaseMayLaunch()) {
            riptideWindow.onRelease(exactEngine.releaseSure(), riptidePhysicsCheck.modelOn(),
                    exactEngine.releaseUntil(RiptideWindow.MAX_PING), riptideSamples);
        }
        riptideWindowNow = riptideWindow.update(riptideSampled, riptideSamples, dev.prisma.ac.util.Clock.millis(),
                transactions.lastSentSeq(), transactions.ackedSeq());
        riptideConfirmedNow = riptideSampled || riptideWindow.serverLaunched();
        this.lastPrediction = engine.run(this, update);
        // 0.12.1: the exact engine, after the old engine (it uses the old one's reasons for not judging)
        // the launch is modeled only with riptidephysics on (off: the "trident" skip of before)
        exactEngine.setRiptideModel(riptidePhysicsCheck.modelOn());
        dev.prisma.ac.physics.ExactEngine.Result exactTick = exactEngine.run(this, update);
        // an uncertain release keeps its window while the exact engine explains the launch (RiptideWindow)
        riptideWindow.onExactTick(exactTick != null && exactTick.judged && exactTick.offset < 1.0e-3,
                exactTick != null && exactTick.riptidePushed);
        exactOffNow = exactTick != null && exactTick.judged && exactTick.offset >= 1.0e-3;
        // a Riptide tick inside the spin stays the old skip (main never judged it there); the ones outside
        // it (end of the hold) were judged before and stay explained as before. The spin is the window
        if (exactTick != null && exactTick.judged && (!exactTick.riptide || !riptideWindowNow)
                && exactTick.offset < 1.0e-3 && lastPrediction != null) {
            if (exactTick.special) {
                // 0.12.1 (phase 2): water, ladder, slime... redone to the thousandth: the old engine's checks stay silent
                lastPrediction.explainedByExactEngine(dev.prisma.ac.gui.Lang.t("spiegato dal motore esatto", "explained by the exact engine"));
            } else {
                // any other tick redone to the thousandth is a clean tick for the old engine's checks
                lastPrediction.confirmedByExactEngine();
            }
        }

        for (Check check : checks) {
            check.onMovement(update);
        }
        // 0.12.1: several positions in the same client tick (vanilla sends one): a teleport
        // split into small steps. The displacement since the tick start counts (timer, Mitigation.impossibleMove).
        // Before afterMovement: the position after the jump must not become the safe one.
        if (supportsTickEnd && positionMovesThisTick >= 2 && !Double.isNaN(tickStartX)
                && !inVehicle && !recentlyTeleported()) {
            double sx = x - tickStartX;
            double sy = y - tickStartY;
            double sz = z - tickStartZ;
            timerCheck.onSplitMove(Math.sqrt(sx * sx + sy * sy + sz * sz), positionMovesThisTick);
        }
        // 0.12.1: a clean on-ground movement becomes the position to bring them back to (Mitigation)
        mitigation.afterMovement(update, lastPrediction, exactEngine.getLast(), dev.prisma.ac.util.Clock.millis());
        // a movement other than the PosRot reply: the player ticks (RotationListener already said so
        // through takeTeleportReply; this covers the callers that do not take the reply)
        boolean reply = replyMovement;
        this.replyMovement = false;
        if (!reply) {
            onPlayerTicking();
        }
        if (movesSinceConfirm < 2) {
            movesSinceConfirm++; // 0.12.1: the response to a teleport and the movement after it (recentlyTeleported)
        }
        velocityCheck.gradeClosing(pendingVelocities.closing());
        // 0.12: the knockback tick for the jump reset (even with velocity off)
        jumpResetCheck.onClosing(pendingVelocities.closing());
        pendingVelocities.cleanup();
        context.velocityPending = pendingVelocities.hasUngraded();
        // v9.3: the hits before this movement have been consumed.
        clearAttackSlow();
        Platform plugin = Platform.get();
        if (plugin != null && plugin.recorder() != null) {
            plugin.recorder().recordMovement(this, update, lastPrediction);
        }
    }

    // =====================================================================
    //  v4: client tick, gliding, position for the sampler
    // =====================================================================

    /** End of the client tick (1.21.2+), from the Netty thread. */
    public void onTickEnd() {
        this.supportsTickEnd = true;
        this.movesWithoutTickEnd = 0L;
        // the knockback windows also count the client's ticks (a still client sends no position). Not with
        // PINGs held back (the window is not known) nor on Bedrock: there nothing changes.
        if (!isBedrockClient() && !pingSpoofCheck.pingsHeld(dev.prisma.ac.util.Clock.millis())
                && pendingVelocities.tickEnd(transactions)) {
            List<PendingVelocity> closingNow = pendingVelocities.closing();
            velocityCheck.gradeClosing(closingNow);
            jumpResetCheck.onClosing(closingNow);
            pendingVelocities.cleanup();
            context.velocityPending = pendingVelocities.hasUngraded();
        }
        // the ticks of use of a trident (TridentItem.releaseUsing wants 10)
        exactEngine.onTickEnd();
        // 0.12: the tape closes the tick with ITS number, before it advances.
        tickTape.onTickEnd();
        // 0.12.1: multiaction C (digging in progress: one swing every tick)
        multiActionCheck.onTickEnd(clientTick);
        // 0.12.1: abortbreaking (dig left open instead of aborted)
        abortBreakingCheck.onTickEnd(clientTick);
        // 0.12.1: vehicleonehit (when the tick ended: the time the next tick's clicks had)
        vehicleOneHitCheck.onTickEnd(clientTick);
        // nosaddle (the move of a number key waits for this tick's slot change)
        noSaddleCheck.onTickEnd();
        this.clientTick++;
        this.ticksSinceMove++;
        breakCheck.onTickEnd();
        scaffoldCheck.onTickEnd();
        // the reply to a teleport is not one of the tick's movements. Vanilla handles the teleport
        // before its tick and sends the confirmation and the PosRot reply right away, then the tick sends its own
        // movement: 2 packets in the tick. Over the teleport budget the pause after the confirmation covers only
        // those 2 movements, and the tick end came right after: each dismount (and each server correction on top of
        // a boat) added 1 to timer B.
        int moves = movesThisTick - teleportRepliesThisTick;
        int allowed = 1 + useItemsThisTick;
        if (moves > allowed && !recentlyTeleported()) {
            timerCheck.onMultipleMoves(moves - useItemsThisTick);
        }
        this.movesThisTick = 0;
        this.teleportRepliesThisTick = 0;
        this.teleportReplyPending = false;
        this.replyMovement = false;
        this.positionMovesThisTick = 0;
        this.useItemsThisTick = 0;
        // 0.12.1: where the next tick starts from (positions split within the same tick, timer onSplitMove)
        if (!firstPosition) {
            this.tickStartX = lastX;
            this.tickStartY = lastY;
            this.tickStartZ = lastZ;
        }
        // On 1.21.2+ clients the timer's clock is the tick end: exact,
        // and it doesn't confuse position duplicates with real ticks.
        timerCheck.onTickPacket(false);
        handlePacketSignal(new PacketSignal(PacketSignal.Type.TICK_END, 0));
        // v9.2: the client's interpolation takes its step AFTER the hit and
        // after all the checks that judge the start-of-tick view
        // (triggerbot, backtrack).
        entityView.setViewer(lastX, lastZ);
        entityView.onClientTick();
        if (clientTick % 100 == 0) {
            // 0.12.1: only a safety net for memory (distant mobs sleep, they are not forgotten:
            // a mob forgotten and then back nearby stayed invisible, the server doesn't resend the SPAWN)
            entityView.pruneFar(lastX, lastZ, 256.0);
        }
        // v9.3: the attack strength counter advances by one tick; the hits
        // of a tick without movement don't count for the next tick.
        if (strengthTicks < 1000) {
            strengthTicks++;
        }
        tickHadAction = false;
        clearAttackSlow();
    }

    /** A movement/rotation packet (not a duplicate) within the current tick. */
    public void countMovePacket() {
        countMovePacket(false);
    }

    /**
     * A movement/rotation packet (not a duplicate) within the current tick; {@code teleportReply} if it is the
     * PosRot reply to a confirmed teleport ({@link #takeTeleportReply}): counted, but not as one of the
     * tick's movements for timer B.
     */
    public void countMovePacket(boolean teleportReply) {
        this.movesThisTick++;
        this.flyingSeq++;
        if (teleportReply) {
            this.teleportRepliesThisTick++;
        }
        // A 1.21.2+ client that stops sending the tick end but keeps
        // moving: vanilla never does this, and without tick ends the timer
        // would be left without a clock. It is flagged and we go back to counting
        // movements.
        int moves = movesThisTick - teleportRepliesThisTick;
        if (supportsTickEnd && !teleportReply && moves == 4 && !recentlyTeleported()) {
            timerCheck.onMultipleMoves(moves);
        }
        // 0.12.1: the tick end was there and then vanished: the timer counts movements again, but the per-tick
        // checks stay off. badpackets (tickEnd) reports it, as for those who never sent it.
        if (supportsTickEnd) {
            badPacketsCheck.onMovesAfterLastTickEnd(movesThisTick);
        }
        // A 1.21.2+ client that NEVER sent the tick end: without
        // it timer B, killaura post, autoarmor, triggerbot and the other per-tick
        // checks stay off without saying anything. badpackets (tickEnd) decides:
        // excluding Bedrock and old clients that join with ViaVersion.
        if (!supportsTickEnd) {
            badPacketsCheck.onMoveWithoutTickEnd(++movesWithoutTickEnd);
        }
    }

    /**
     * true if this movement packet is the PosRot reply to the teleport just confirmed. Called once for
     * every movement packet, duplicates included, before it is counted (RotationListener.handleFlying): only the
     * first packet after a confirmation of ours can be the reply, so a client gets at most one movement for each
     * teleport the server really sent. Network thread.
     */
    public boolean takeTeleportReply() {
        boolean reply = teleportReplyPending;
        this.teleportReplyPending = false;
        this.replyMovement = reply;
        if (!reply) {
            onPlayerTicking(); // any other movement packet comes from a player that ticks
        }
        return reply;
    }

    /**
     * a movement packet that is not the PosRot reply. After the spawn teleport of a JOIN_GAME/RESPAWN is
     * confirmed, the first one says the level is loaded: the pause after the confirmation restarts from here (see
     * {@link #recentlyTeleported}). Before the confirmation the packets can still be the old player's.
     */
    private void onPlayerTicking() {
        if (levelLoaded || respawnAwaitingConfirm && !spawnIsJoin) {
            return;
        }
        long now = dev.prisma.ac.util.Clock.millis();
        this.levelLoaded = true;
        this.levelLoadedAt = now;
        if (confirmAfterRespawn) {
            this.movesSinceConfirm = 0;
        }
        // a join whose spawn teleport went out before the data existed: that confirmation is not one of ours
        this.respawnAwaitingConfirm = false;
        replay.event(now, "LOADED", "ticking after " + (now - spawnSentAt) + " ms");
    }

    /**
     * false from a JOIN_GAME/RESPAWN until the player ticks again (the level loaded): a client still
     * loading sends tick ends and no position, and a knockback cannot move it. Velocity A and E do not judge a window
     * with no movement before that. At most {@link #RESPAWN_LOAD_MS} from the spawn, as the pause after the
     * confirmation: a client that sends no movement after the join (its position reminder held back) is judged again
     * from there.
     */
    public boolean isLevelLoaded() {
        return levelLoaded || dev.prisma.ac.util.Clock.millis() - spawnSentAt >= RESPAWN_LOAD_MS;
    }

    /** PLAYER_LOADED (1.21.4+). Only noted in the replay and in /prisma debug: it decides nothing. */
    public void onPlayerLoaded() {
        long now = dev.prisma.ac.util.Clock.millis();
        long after = now - spawnSentAt;
        replay.event(now, "PLAYER_LOADED", after + " ms");
        debug(dev.prisma.ac.gui.Lang.t("&7livello caricato dopo ", "&7level loaded after ") + after + " ms");
    }

    /** true if the client sends the tick end but has skipped several in a row. */
    private boolean tickEndMissing() {
        return supportsTickEnd && movesThisTick > 2;
    }

    public boolean supportsTickEnd() {
        return supportsTickEnd;
    }

    public long getClientTick() {
        return clientTick;
    }

    /** The client asked to glide (START_FALL_FLYING), from the Netty thread. */
    public void onStartGlide() {
        long now = dev.prisma.ac.util.Clock.millis();
        elytraCheck.onStartGlide(claimedGround, glidePacketActive || isGliding());
        this.glidePacketAt = now;
        long hold = Math.max(0, transactionPing) + 300L;
        this.glidePacketActive = context.elytraWorn
                || (context.lastElytraWornAt != 0L && now - context.lastElytraWornAt < hold);
    }

    /**
     * true if the client is (probably) gliding according to ITS packets:
     * it asked to glide recently, has elytra and hasn't touched the ground.
     * It arrives before the Bukkit flag, which is sampled every 2 ticks.
     */
    public boolean isGlidingPacket() {
        return glidePacketActive && dev.prisma.ac.util.Clock.millis() - glidePacketAt < 60_000L;
    }

    public long getGlidePacketAt() {
        return glidePacketAt;
    }

    /** Last position that arrived from Netty (x, y, z), or null. */
    public double[] getPacketPosition() {
        return packetPosition;
    }

    /** Main thread: takes (and removes) the positions that arrived since the last sample. */
    public java.util.List<double[]> drainRecentPositions() {
        java.util.List<double[]> out = new java.util.ArrayList<>(4);
        unsampledMoves.set(0);
        double[] p;
        while ((p = recentPositions.poll()) != null) {
            out.add(p);
        }
        return out;
    }

    /**
     * The server allows them to fly now. From the main thread (sampled every 2
     * ticks) and, 0.12, from the Netty thread when the abilities packet that
     * tells them so goes out: the client can fly as soon as it receives it, before
     * the next sample. The more recent of the two is kept.
     */
    public void markCouldFly(long at) {
        if (at > this.couldFlyAt) {
            this.couldFlyAt = at;
        }
    }

    /** 0.12: last time they were in spectator mode (or it was given to them). */
    private volatile long spectatorAt;

    public void markSpectator(long at) {
        if (at > this.spectatorAt) {
            this.spectatorAt = at;
        }
    }

    /** Like {@link #couldFlyRecently}: the client learns about the mode change half a ping later. */
    public boolean wasSpectatorRecently(long millis) {
        return spectatorAt != 0L && dev.prisma.ac.util.Clock.millis() - spectatorAt <= millis;
    }

    /** 0.12.1: the Bedrock verdict, asked once (null = not yet). */
    private volatile Boolean bedrock;

    /**
     * Bedrock client via Floodgate/Geyser: its Java packets are written by the proxy. Since 0.12.1 (config 28)
     * Floodgate decides it when present (bedrock.mode): the UUID alone can be faked and turns off many checks.
     */
    public boolean isBedrockClient() {
        Boolean known = bedrock;
        if (known == null) {
            known = dev.prisma.ac.compat.Floodgate.isBedrock(uuid);
            bedrock = known;
        }
        return known;
    }

    /**
     * true if they could fly in the last {@code millis}: when flight is
     * taken away (/fly off, mode change) the client learns it half a ping later and
     * meanwhile is still flying.
     */
    public boolean couldFlyRecently(long millis) {
        return couldFlyAt != 0L && dev.prisma.ac.util.Clock.millis() - couldFlyAt <= millis;
    }

    public dev.prisma.ac.check.movement.ElytraCheck getElytraCheck() {
        return elytraCheck;
    }

    public dev.prisma.ac.check.world.BreakCheck getBreakCheck() {
        return breakCheck;
    }

    public dev.prisma.ac.check.combat.InventoryCheck getInventoryCheck() {
        return inventoryCheck;
    }

    public ScaffoldCheck getScaffoldCheck() {
        return scaffoldCheck;
    }

    public BadPacketsCheck getBadPacketsCheck() {
        return badPacketsCheck;
    }

    /** Called by the MAIN THREAD when the player places a block. */
    public void handleBlockPlace(PlaceInfo info) {
        replay.event(dev.prisma.ac.util.Clock.millis(), "PLACE", "");
        for (Check check : checks) {
            check.onBlockPlace(info);
        }
    }

    /** true if the player is moving horizontally, not just looking around. */
    public boolean isMovingHorizontally() {
        return lastDeltaXZ > 0.03;
    }

    /** 0.12.1: positions judged since the last world sample (burst: 15-20). */
    public int getUnsampledMoves() {
        return unsampledMoves.get();
    }

    /** 0.12.1: ms since the last position arrived (the network silence, for the sampler). */
    public long millisSinceMove() {
        return dev.prisma.ac.util.Clock.millis() - lastMoveAt;
    }

    /** 0.12: a new position arrived in the last {@code millis} ms (scaffold H). */
    public boolean movedWithin(long millis) {
        return dev.prisma.ac.util.Clock.millis() - lastMoveAt < millis;
    }

    /** true if the client claims to be on the ground (it might be lying). */
    public boolean isClaimedGround() {
        return claimedGround;
    }

    /** true if the "I'm on the ground" claim is compatible with the movement. */
    public boolean isGroundTrusted() {
        return groundTrusted;
    }

    public boolean wasOnGroundRecently(long millis) {
        return dev.prisma.ac.util.Clock.millis() - lastOnGround < millis;
    }

    public boolean recentlyDamaged() {
        long now = dev.prisma.ac.util.Clock.millis();
        return now - lastDamage < 1500L || now - lastSoftDamage < softWindow();
    }

    /**
     * 0.12.1: the pause after damage without knockback. The only push is the velocity the server sends back
     * (hurtMarked), and it arrives after one ping: that is enough. With a fixed 1.5 s, poison (one damage
     * every 1.25 s), fire or wither kept fly, speed and the others off for the whole duration of the effect.
     */
    private long softWindow() {
        if (!transactions.isWorking()) {
            return 1500L; // without PING responses the ping is unknown: as before
        }
        return Math.min(1500L, 2L * Math.max(0, transactionPing) + 300L);
    }

    /** Damage with knockback (hits, projectiles, explosions): the full pause. */
    public void setLastDamage(long lastDamage) {
        this.lastDamage = lastDamage;
    }

    /** 0.12.1: damage without knockback: the short pause ({@link #recentlyDamaged}). */
    public void setLastSoftDamage(long at) {
        this.lastSoftDamage = at;
    }

    public boolean canFlyLegitimately() {
        return canFlyLegitimately;
    }

    public boolean isGliding() {
        return gliding;
    }

    public boolean isInLiquid() {
        return inLiquid;
    }

    /**
     * Levitation, slow falling, jump: any effect that changes the vertical.
     *
     * The Jump Boost potion was missing, and it is a guard taken from AntiGuard (MIT):
     * it makes you rise more than basic physics predicts, so without this
     * the check read the boosted jump as a gained advantage.
     */
    public boolean hasVerticalEffect() {
        return verticalEffect;
    }

    public void updateMovementFlags(boolean canFly, boolean gliding, boolean inLiquid,
                                    boolean effect, boolean spectator) {
        this.canFlyLegitimately = canFly;
        this.gliding = gliding;
        this.inLiquid = inLiquid;
        this.verticalEffect = effect;
        this.spectator = spectator;
        if (spectator) {
            markSpectator(dev.prisma.ac.util.Clock.millis());
        }
    }

    public boolean isSpectator() {
        return spectator;
    }

    public MovementContext getContext() {
        return context;
    }

    /** The prediction engine's verdict for the current tick. */
    public dev.prisma.ac.prediction.Prediction getPrediction() {
        return lastPrediction;
    }

    /**
     * why the old engine would skip this movement if the trident were not there (see
     * PredictionEngine#getAfterTridentReason), null when it would judge it.
     */
    public String getAfterTridentReason() {
        return engine.getAfterTridentReason();
    }

    /**
     * this movement is in a Riptide launch window: the server's flag as sampled, or a release after which
     * the client may have launched (see {@link RiptideWindow}). For the old engine's movement checks; the combat and
     * aim checks keep the sampled flag.
     */
    public boolean inRiptideWindow() {
        return riptideWindowNow;
    }

    /** the server's flag is on, or was seen on for the release of the open window: a launch it ran too. */
    public boolean riptideLaunchConfirmed() {
        return riptideConfirmedNow;
    }

    /**
     * the exact engine judged this movement and did not redo it within 1e-3, a Riptide tick inside the
     * window too: not a vanilla tick. False when it redid it, or did not judge it.
     */
    public boolean exactJudgedOff() {
        return exactOffNow;
    }

    /** 0.12.1: the exact engine (see {@link dev.prisma.ac.physics.ExactEngine}). */
    public dev.prisma.ac.physics.ExactEngine getExactEngine() {
        return exactEngine;
    }

    /** 0.12.1: the surrounding blocks, snapshotted by the main thread every tick (null = not yet). */
    public dev.prisma.ac.physics.CollisionSnapshot getCollisionSnapshot() {
        return collisionSnapshot;
    }

    public void setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot snapshot) {
        this.collisionSnapshot = snapshot;
    }

    /** Called by the Netty thread: the server sent a push to the player. */
    /**
     * Called by the Netty thread while the velocity packet passes toward
     * the client. The push becomes a candidate for the engine and the velocity
     * check, in the exact window indicated by the transactions.
     */
    public void handleServerVelocity(double x, double y, double z) {
        replay.event(dev.prisma.ac.util.Clock.millis(), "VELOCITY",
                String.format(java.util.Locale.ROOT, "%.3f %.3f %.3f", x, y, z));
        // v9.4 (the idea of Grim's VectorPrecisionConverter): clients before
        // 1.21.9 receive velocity in 1/8000 of a block, limited to
        // +-3.9 per axis (ViaVersion converts it that way). A plugin that launches
        // at 5 blocks/tick (jump pads, cannons) reaches those clients at 3.9:
        // expecting 5 was a sure "knockback non preso" (knockback not taken).
        int protocol = clientProtocol;
        if (protocol > 0 && protocol < PROTOCOL_1_21_9) {
            x = Math.max(-3.9, Math.min(3.9, x));
            y = Math.max(-3.9, Math.min(3.9, y));
            z = Math.max(-3.9, Math.min(3.9, z));
        }
        pendingVelocities.add(PendingVelocity.Kind.SET, x, y, z, transactions,
                pingSpoofCheck.pingsHeld(dev.prisma.ac.util.Clock.millis()));
        context.velocityPending = true;
        long pushAt = dev.prisma.ac.util.Clock.millis();
        // 0.12.1: the velocity sent back after damage without knockback (small, right after the damage) opens the
        // short pause, not 1.5 s: it was the way to keep speed off with poison
        if (isSoftDamagePush(pushAt - lastSoftDamage, pushAt - lastDamage, x, y, z)) {
            this.lastSoftPush = pushAt;
        } else {
            this.lastPush = pushAt;
        }
        // v9.3: a real knockback (with a horizontal part): opens the window of the
        // "velocity lag" (C of the velocity check).
        if (Math.hypot(x, z) >= 0.1) {
            backtrackCheck.onKnockback();
        }
    }

    public VelocityCheck getVelocityCheck() {
        return velocityCheck;
    }

    /** Explosions and wind charges: the push is ADDED to the client's velocity. */
    public void handleServerExplosion(double x, double y, double z) {
        pendingVelocities.add(PendingVelocity.Kind.ADD, x, y, z, transactions,
                pingSpoofCheck.pingsHeld(dev.prisma.ac.util.Clock.millis()));
        context.velocityPending = true;
        this.lastPush = dev.prisma.ac.util.Clock.millis();
    }

    private volatile double takeoffY;
    private volatile double airRise;
    private volatile long takeoffAt;
    private volatile int standingNotClaimedTicks;

    private boolean wasGroundTrustedForAir = true;
    private volatile double lastFlightRise;
    private volatile double lastFlightDrop;
    private volatile long landedAt;

    /**
     * How much (at most) they rose above the last real support. If they
     * landed in the last 300 ms the just-ended flight also counts.
     */
    public double getAirRise() {
        double rise = airRise;
        if (dev.prisma.ac.util.Clock.millis() - landedAt < 300L) {
            rise = Math.max(rise, lastFlightRise);
        }
        return rise;
    }

    /** How far they are now BELOW the height of the last real support (likewise, with the just-ended flight). */
    public double getDropBelowTakeoff() {
        double drop = takeoffY - lastY;
        if (dev.prisma.ac.util.Clock.millis() - landedAt < 300L) {
            drop = Math.max(drop, lastFlightDrop);
        }
        return drop;
    }

    /** How many ms since they last touched real ground. */
    public long getMillisSinceTakeoff() {
        return dev.prisma.ac.util.Clock.millis() - takeoffAt;
    }

    /** Consecutive ticks standing still above a block while claiming NOT to be on the ground. */
    public int getStandingNotClaimedTicks() {
        return standingNotClaimedTicks;
    }

    public dev.prisma.ac.check.world.AbortBreakingCheck getAbortBreakingCheck() {
        return abortBreakingCheck;
    }

    public dev.prisma.ac.check.combat.VehicleOneHitCheck getVehicleOneHitCheck() {
        return vehicleOneHitCheck;
    }

    public dev.prisma.ac.check.combat.LureCheck getLureCheck() {
        return lureCheck;
    }

    public dev.prisma.ac.check.combat.MultiActionCheck getMultiActionCheck() {
        return multiActionCheck;
    }

    /** 0.12.1: when the last USE_ITEM arrived (0 = never). */
    public long getLastUseItemAt() {
        return lastUseItemAt;
    }

    public dev.prisma.ac.check.combat.HandNoClipCheck getHandNoClipCheck() {
        return handNoClipCheck;
    }

    public dev.prisma.ac.check.combat.AutoTotemCheck getAutoTotemCheck() {
        return autoTotemCheck;
    }

    public dev.prisma.ac.check.world.AirPlaceCheck getAirPlaceCheck() {
        return airPlaceCheck;
    }

    /** Block positions changed recently (sent to the client or broken by it). */
    private final java.util.Map<Long, Long> recentBlockChanges = new java.util.concurrent.ConcurrentHashMap<>();

    private static long blockKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }

    // 0.12.1: the cells whose state the server will resend for a player packet. After EVERY right click on
    // a block Paper resends the clicked cell and the adjacent one (handleUseItemOn), and after some digs the dug
    // cell, even if nothing changed. Before, every BLOCK_CHANGE was "block just changed":
    // an airplace toward a direction exempted itself (the resend of the adjacent cell covered the next placement),
    // and the same held for handnoclip's walls. Real changes still arrive with the tick-end packet, and
    // cancelled placements and breaks (the client had a ghost block) are marked by WorldListener.
    private final long[] resyncKeys = new long[16];
    private final long[] resyncAt = new long[16];
    private int resyncNext;

    /** Network thread, player packet: the server will resend the state of this cell. */
    public synchronized void expectResync(int x, int y, int z) {
        resyncKeys[resyncNext] = blockKey(x, y, z);
        resyncAt[resyncNext] = dev.prisma.ac.util.Clock.millis();
        resyncNext = (resyncNext + 1) % resyncKeys.length;
    }

    /** Send thread: this cell's BLOCK_CHANGE is the expected resend (consumed only once). */
    public synchronized boolean consumeResync(int x, int y, int z) {
        long key = blockKey(x, y, z);
        long now = dev.prisma.ac.util.Clock.millis();
        for (int i = 0; i < resyncKeys.length; i++) {
            if (resyncAt[i] != 0L && resyncKeys[i] == key && now - resyncAt[i] < 1000L) {
                resyncAt[i] = 0L;
                return true;
            }
        }
        return false;
    }

    /** From any thread: that block has just changed. */
    public void markBlockChange(int x, int y, int z) {
        long now = dev.prisma.ac.util.Clock.millis();
        recentBlockChanges.put(blockKey(x, y, z), now);
        if (recentBlockChanges.size() > 512) {
            recentBlockChanges.values().removeIf(t -> now - t > 3000L);
        }
    }

    /** true if that block changed in the last {@code millis}. */
    public boolean blockChangedRecently(int x, int y, int z, long millis) {
        Long at = recentBlockChanges.get(blockKey(x, y, z));
        return at != null && dev.prisma.ac.util.Clock.millis() - at < millis;
    }

    public double getLastX() {
        return lastX;
    }

    public double getLastY() {
        return lastY;
    }

    public double getLastZ() {
        return lastZ;
    }

    /** From the Netty thread: position and yaw of the boat declared by the client driving it. */
    public void handleVehicleMove(double x, double y, double z, float yaw) {
        boatFlyCheck.onVehicleMove(x, y, z);
        boatPhysicsCheck.onVehicleMove(x, y, z, yaw);
        horsePhysicsCheck.onVehicleMove(x, y, z, yaw);
        pigPhysicsCheck.onVehicleMove(x, y, z, yaw);
        striderPhysicsCheck.onVehicleMove(x, y, z, yaw);
        noSaddleCheck.onVehicleMove();
    }

    /** Every client "tick" packet (movement, rotation, status only). */
    public void handleTickPacket(boolean duplicate) {
        if (!supportsTickEnd || tickEndMissing()) {
            timerCheck.onTickPacket(duplicate);
        }
    }

    /** Use of an item in the air (USE_ITEM): the client precedes it with a position. */
    public void onUseItemPacket() {
        this.useItemsThisTick++;
        this.lastUseItemAt = dev.prisma.ac.util.Clock.millis();
    }

    private double pktX = Double.NaN;
    private double pktY;
    private double pktZ;
    private float pktYaw = Float.NaN;
    private float pktPitch;

    /** true if position AND rotation are identical to the last packet. */
    public boolean isDuplicateMove(double x, double y, double z, float yaw, float pitch) {
        return x == pktX && y == pktY && z == pktZ && yaw == pktYaw && pitch == pktPitch;
    }

    /** true if the position is identical to the last one received (duplicate or reminder). */
    public boolean isSamePacketPosition(double x, double y, double z) {
        return x == pktX && y == pktY && z == pktZ;
    }

    public void rememberPacketPosition(double x, double y, double z) {
        this.pktX = x;
        this.pktY = y;
        this.pktZ = z;
    }

    public void rememberPacketRotation(float yaw, float pitch) {
        this.pktYaw = yaw;
        this.pktPitch = pitch;
    }

    public TransactionTracker getTransactions() {
        return transactions;
    }

    /** v9.4: progressive number of movements (for the forced push). */
    private volatile long moveIndex;

    public long getMoveIndex() {
        return moveIndex;
    }

    public PendingVelocity.Queue getPendingVelocities() {
        return pendingVelocities;
    }

    /** true if the server sent a push recently (even without damage). */
    /** 0.12.1: the velocity arrives within 150 ms of damage without knockback, no real hit, and it is small. */
    public static boolean isSoftDamagePush(long sinceSoft, long sinceDamage, double x, double y, double z) {
        return sinceSoft >= 0L && sinceSoft <= 150L && sinceDamage > 150L
                && Math.hypot(x, z) < 0.3 && Math.abs(y) < 0.5;
    }

    public boolean recentlyPushed() {
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastSoftPush < softWindow()) {
            return true;
        }
        return now - lastPush < 1500L;
    }

    /** Called by the MAIN THREAD when a hit by the player lands. */
    public void handleAttackContext(AttackInfo info) {
        for (Check check : checks) {
            check.onAttackContext(info);
        }
    }

    /** The player's entity id, used to recognize pushes directed at them. */
    public int getEntityId() {
        return entityId;
    }

    public void setEntityId(int entityId) {
        this.entityId = entityId;
    }

    /** Last known positions of the target, to compensate for the delay in reach. */
    public double[][] getTargetHistory() {
        return targetHistory;
    }

    /**
     * Positions are saved TOGETHER with the entity's id.
     *
     * Before, the history was anonymous, and reach took the minimum distance over
     * everything: if you had first hit a nearby entity and then hit a
     * distant one, the minimum stayed the old one. Reach saw nothing and
     * ghost hands excluded itself because the distance seemed below the
     * minimum. Those were two checks turned off by a single mistake.
     */
    public void pushTargetPosition(int entityId, double x, double y, double z) {
        targetHistory[targetHistoryIndex] = new double[]{entityId, x, y, z};
        targetHistoryIndex = (targetHistoryIndex + 1) % targetHistory.length;
    }

    /** Forwards to the checks a raw signal read from a packet. */
    public void handlePacketSignal(PacketSignal signal) {
        if (signal.getType() == PacketSignal.Type.USE || signal.getType() == PacketSignal.Type.RELEASE_USE) {
            exactEngine.onUseSignal();
        }
        if (signal.getType() == PacketSignal.Type.RELEASE_USE) {
            // a Riptide launch comes in the client tick of the release
            exactEngine.onReleaseUse();
        }
        for (Check check : checks) {
            check.onPacketSignal(signal);
        }
        aimRecorder.onPacketSignal(signal);
    }

    /**
     * v9: the exact moment of a hit, taken on the Netty thread when the
     * packet arrives: target, arrival time, last rotation received.
     * The main thread uses it to reconstruct what the client saw.
     */
    public static final class AttackStamp {
        public final int targetId;
        public final long arrivedAt;
        public final int rotationSeq;
        /** client tick of the hit. */
        public final long clientTick;
        /** possible DRAWN positions of the target {x, feet, z}; null if not reconstructible. */
        public final java.util.List<double[]> displayCenters;

        AttackStamp(int targetId, long arrivedAt, int rotationSeq, long clientTick,
                    java.util.List<double[]> displayCenters) {
            this.targetId = targetId;
            this.arrivedAt = arrivedAt;
            this.rotationSeq = rotationSeq;
            this.clientTick = clientTick;
            this.displayCenters = displayCenters;
        }
    }

    // ---- v9: replica of the player positions sent to THIS client (Netty only) ----
    private final java.util.Map<Integer, java.util.ArrayDeque<double[]>> trackedTargets = new java.util.HashMap<>();
    private final java.util.Map<Integer, double[]> trackedPos = new java.util.HashMap<>();
    private final long[] pongSeqRing = new long[1024];
    private final int[] pongTickRing = new int[1024];

    /** Netty: a player appeared for this client. */
    public void onTrackedSpawn(int entityId, double x, double y, double z) {
        trackedPos.put(entityId, new double[]{x, y, z});
        java.util.ArrayDeque<double[]> list = new java.util.ArrayDeque<>();
        trackedTargets.put(entityId, list);
        addTrackedUpdate(entityId, list, x, y, z);
    }

    /** Netty: new position of a tracked player (relative or absolute). */
    public void onTrackedMove(int entityId, double x, double y, double z, boolean relX, boolean relY, boolean relZ) {
        double[] pos = trackedPos.get(entityId);
        java.util.ArrayDeque<double[]> list = trackedTargets.get(entityId);
        if (pos == null || list == null) {
            return;
        }
        pos[0] = relX ? pos[0] + x : x;
        pos[1] = relY ? pos[1] + y : y;
        pos[2] = relZ ? pos[2] + z : z;
        addTrackedUpdate(entityId, list, pos[0], pos[1], pos[2]);
    }

    public void onTrackedRemove(int entityId) {
        trackedPos.remove(entityId);
        trackedTargets.remove(entityId);
    }

    public void clearTracked() {
        trackedPos.clear();
        trackedTargets.clear();
    }

    private void addTrackedUpdate(int entityId, java.util.ArrayDeque<double[]> list, double x, double y, double z) {
        list.addLast(new double[]{transactions.lastSentSeq(), x, y, z});
        while (list.size() > 24) {
            list.pollFirst();
        }
    }

    /** Netty: the response to transaction {@code seq} arrived in this client tick. */
    public void recordPongTick(long seq) {
        if (seq < 0) {
            return;
        }
        int i = (int) (seq & 1023);
        pongSeqRing[i] = seq;
        pongTickRing[i] = (int) clientTick;
    }

    private int pongTickOf(long seq) {
        int i = (int) (seq & 1023);
        return pongSeqRing[i] == seq && seq > 0 ? pongTickRing[i] : -1;
    }

    private final java.util.concurrent.ConcurrentLinkedDeque<AttackStamp> attackStamps =
            new java.util.concurrent.ConcurrentLinkedDeque<>();

    /** Main thread: the most recent hit against that target (within 2 s), or null. */
    public AttackStamp findAttackStamp(int targetId) {
        long now = dev.prisma.ac.util.Clock.millis();
        java.util.Iterator<AttackStamp> it = attackStamps.descendingIterator();
        while (it.hasNext()) {
            AttackStamp s = it.next();
            if (now - s.arrivedAt > 2000L) {
                break;
            }
            if (s.targetId == targetId) {
                return s;
            }
        }
        return null;
    }

    public long getHitsSeen() {
        return hitsSeen;
    }

    /** true the first time only: the ATTACK packet of 26.x clients reached the checks. */
    public boolean markAttackPacketSeen() {
        if (attackPacketSeen) {
            return false;
        }
        attackPacketSeen = true;
        return true;
    }

    public void handleAttack(int entityId) {
        hitsSeen++;
        replay.attack();
        replay.event(dev.prisma.ac.util.Clock.millis(), "ATTACK", dev.prisma.ac.gui.Lang.t("entita' ", "entity ") + entityId);
        this.lastAttack = dev.prisma.ac.util.Clock.millis();
        // 0.12.1: a hit to an id the client doesn't have (a decoy after the real hit) doesn't move the target of the
        // checks that follow it (lockpoint, reaction): before, they jumped
        if (attackOnUnknown(entityId)) {
            badPacketsCheck.onAttackUnknown(entityId);
        } else {
            this.lastAttackedEntityId = entityId;
        }
        java.util.List<double[]> centers = null;
        java.util.ArrayDeque<double[]> updates = trackedTargets.get(entityId);
        if (updates != null && supportsTickEnd && transactions.isWorking()) {
            try {
                centers = dev.prisma.ac.check.combat.HitboxResolver.displayCenters(
                        new java.util.ArrayList<>(updates), this::pongTickOf, (int) clientTick);
            } catch (Throwable ignored) {
                centers = null;
            }
        }
        attackStamps.addLast(new AttackStamp(entityId, lastAttack, rotationSeq, clientTick, centers));
        while (attackStamps.size() > 8) {
            attackStamps.pollFirst();
        }
        noteAttackForSlow(entityId);
        for (Check check : checks) {
            check.onAttack();
        }
    }

    /**
     * 0.12.1: true if {@code id} is not an entity the client has (neither recently removed nor a
     * dragon part). Only with the complete view (since joining, not after a reload), native 1.21.2+
     * clients, not Bedrock.
     */
    private boolean attackOnUnknown(int id) {
        if (!seenEntities.isComplete() || clientProtocol < PROTOCOL_1_21_2 || isBedrockClient()) {
            return false;
        }
        long grace = Math.max(1500L, 2L * Math.max(0, transactionPing) + 500L);
        return !seenEntities.canTarget(id, dev.prisma.ac.util.Clock.millis(), grace);
    }

    /**
     * true if the player has hit someone recently.
     * Almost all aim checks run ONLY in this window: outside of
     * combat rotations are free and false positives explode.
     */
    /** v10: milliseconds since the last mouse rotation. */
    public long sinceLastLook() {
        return dev.prisma.ac.util.Clock.millis() - lastLookAt;
    }

    public boolean isInCombat(long windowMillis) {
        return dev.prisma.ac.util.Clock.millis() - lastAttack < windowMillis;
    }

    /**
     * Cancels the player's hits for a while.
     *
     * It is MX's best idea (setAttackBlockToTime) and it is the right answer
     * to the problem of unvalidated thresholds: instead of banning on a number
     * we are not sure about, we remove the advantage. If it is a cheater they stop
     * killing, if it is a false positive they lose a few hits and not an account.
     */
    /** 0.12.1: safe position and corrections in progress (Mitigation). */
    public dev.prisma.ac.mitigation.PlayerMitigation getMitigation() {
        return mitigation;
    }

    public void blockAttacks(long millis) {
        long until = dev.prisma.ac.util.Clock.millis() + millis;
        if (until > this.attackBlockedUntil) {
            this.attackBlockedUntil = until;
        }
    }

    public boolean areAttacksBlocked() {
        return dev.prisma.ac.util.Clock.millis() < attackBlockedUntil;
    }

    public long getAttackBlockRemaining() {
        return Math.max(0L, attackBlockedUntil - dev.prisma.ac.util.Clock.millis());
    }

    /**
     * v8: the window after a teleport depends on the ping. With a fixed
     * second, a player at 800 ms received the teleport when the
     * window was almost over, and the first movement from the new position
     * (even 100 blocks) arrived outside the window.
     * TELEPORT_CONFIRM closes the exact case: the client sends it together
     * with the new position, so the movement right after is always covered.
     */
    public boolean recentlyTeleported() {
        long now = dev.prisma.ac.util.Clock.millis();
        long window = teleportWindow();
        if (now - lastTeleport < window) {
            return true;
        }
        // 0.12.1: a confirmable teleport counts until the client confirms it (at most the window from the
        // OLDEST unconfirmed one: a client that never confirms doesn't get a free pause on every new send),
        // then 250 ms. Before, the pause lasted at least 1 s from sending even if the client confirmed in 50 ms:
        // provoking a correction (wrong position, setback) was enough to turn checks off for a second, repeatedly.
        long[] oldest = pendingTeleports.peek();
        if (oldest != null && now - oldest[1] < window) {
            for (long[] p : pendingTeleports) {
                if (p[2] == 0L) {
                    return true;
                }
            }
        }
        // after the confirmation: the response movement (the jump) and the one after (velocity restarts from zero,
        // the engine re-anchors). Over the budget only those; under it, also 250 ms as before
        long sinceConfirm = now - lastTeleportConfirm;
        boolean response;
        if (confirmAfterRespawn) {
            // 0.12.1 (1.21.2+ after a JOIN_GAME/RESPAWN; before, 26.3+ only): the client loads the level
            // and sends no movement until then (tick ends only): paused while it loads, at most RESPAWN_LOAD_MS. Once
            // the player ticks (its first packet that is not the PosRot reply) the response is the usual one, counted
            // from there: 2 movements, at most 1 s (a still player sends no second movement)
            response = levelLoaded ? movesSinceConfirm < 2 && now - Math.max(levelLoadedAt, lastTeleportConfirm) < 1000L
                    : sinceConfirm < RESPAWN_LOAD_MS;
        } else {
            response = movesSinceConfirm < 2 && sinceConfirm < 1000L;
        }
        return lastConfirmOverBudget ? response : response || sinceConfirm < 250L;
    }

    private long teleportWindow() {
        return Math.max(1000L, 2L * Math.max(0, transactionPing) + 500L);
    }

    /**
     * 0.12.1: for the AIM checks. A teleport changes the rotation only when the client applies it (at
     * confirmation), and only if its rotation differs from the client's: the 2 samples after that
     * confirmation are skipped (the jump and its acceleration), not a whole second. Between sending and
     * confirmation the mouse is the player's.
     * Unconfirmed events (forced rotation, respawn, clients without confirmation) remain timed.
     */
    public boolean viewTurnedByServer() {
        long now = dev.prisma.ac.util.Clock.millis();
        if (now - lastViewEvent < teleportWindow()) {
            return true;
        }
        return viewTurnSamples > 0 && now - viewTurnAt < 1000L;
    }

    /**
     * 0.12.1: a teleport sent recently (at least 1 s, timed, as before): for those hitting THIS
     * player, who see them move after their own ping and not after this player's confirmation.
     */
    public boolean teleportSentRecently() {
        long now = dev.prisma.ac.util.Clock.millis();
        return now - Math.max(teleportSentAt, lastTeleport) < teleportWindow();
    }

    /** 0.12.1: beyond this distance (or vertically) the teleport is "long": chunks may be missing. */
    private static final double LONG_TELEPORT = 48.0;
    /** 0.12.1: short confirmable teleports (within TELEPORT_BUDGET_MS) beyond which they no longer give pauses. */
    public static final int TELEPORT_BUDGET = 6;
    public static final long TELEPORT_BUDGET_MS = 10_000L;
    private final java.util.ArrayDeque<Long> shortTeleports = new java.util.ArrayDeque<>();

    /** The client confirms teleports (1.9+). 1.8 via ViaVersion and Bedrock: confirmation by the proxy, timed. */
    private boolean confirmsTeleports() {
        int p = clientProtocol;
        return p >= 107 && !isBedrockClient();
    }

    /** v8: the server sent RESPAWN (death, dimension change). */
    public void onRespawnPacket() {
        onRespawnPacket(false);
    }

    /**
     * v8: the server sent RESPAWN (death, dimension change) or, with join, JOIN_GAME. The client's sneak
     * state restarts from zero. Sprint only on JOIN_GAME: on RESPAWN the game builds the new
     * player with the old one's "was sprinting", so a client that keeps sprinting sends no new START_SPRINTING
     * and the last packet still holds.
     */
    public void onRespawnPacket(boolean join) {
        if (maceCheck != null) {
            maceCheck.resetFall();
        }
        onHeldItemMaybeChanged();
        if (join) {
            context.packetSprinting = false;
        }
        context.packetSneaking = false;
        // alive again (the teleport below covers the dead body's movements still on the way)
        context.dead = false;
        setLastTeleport(dev.prisma.ac.util.Clock.millis());
        badPacketsCheck.resetActionStates();
        startLevelLoad(join);
    }

    /**
     * the player joined and its data was just made (Bukkit's join event, Fabric's JOIN): the JOIN_GAME may
     * have gone out before the data existed, unseen. The level loads as after a JOIN_GAME.
     */
    public void onJoin() {
        startLevelLoad(true);
    }

    /**
     * a JOIN_GAME/RESPAWN was sent and the client loads the level. Every 1.21.2+ client does, also one that
     * declares 1.21.x (a 26.3 behind ViaFabricPlus declares 774): after the confirmation it sends only tick ends
     * until the level is loaded.
     */
    private void startLevelLoad(boolean join) {
        this.respawnAwaitingConfirm = getPhysicsProtocol() >= PROTOCOL_1_21_2;
        this.levelLoaded = false;
        this.spawnIsJoin = join;
        this.spawnSentAt = dev.prisma.ac.util.Clock.millis();
    }

    /**
     * Teleports sent and not yet confirmed, in send order:
     * {id, sent (ms), over budget (0/1), yaw (bits), pitch (bits), relative yaw, relative pitch,
     * x (bits), y (bits), z (bits), absolute position (0/1)}.
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<long[]> pendingTeleports =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** From the Netty thread: the server sends a teleport with this id (destination and rotation unknown). */
    public void onTeleportSent(int id) {
        onTeleportSent(id, 0.0, 0.0, 0.0, true, true, true, Float.NaN, Float.NaN, false, false);
    }

    /**
     * From the Netty thread: the server sends a teleport (0.12.1: with destination and rotation, to decide the
     * pause). Long (beyond {@link #LONG_TELEPORT} blocks) or to a client that doesn't confirm: timed pause as
     * before. Short: pause until confirmation, and short ones beyond {@link #TELEPORT_BUDGET} within
     * {@link #TELEPORT_BUDGET_MS} (provoked corrections, burst setbacks) no longer give one.
     */
    public void onTeleportSent(int id, double x, double y, double z, boolean relX, boolean relY, boolean relZ,
                               float yaw, float pitch, boolean relYaw, boolean relPitch) {
        long now = dev.prisma.ac.util.Clock.millis();
        replay.event(now, "TELEPORT", "id " + id);
        teleportSentAt = now;
        double dx = relX ? x : x - lastX;
        double dy = relY ? y : y - lastY;
        double dz = relZ ? z : z - lastZ;
        boolean far = Math.hypot(dx, dz) > LONG_TELEPORT || Math.abs(dy) > LONG_TELEPORT;
        boolean overBudget = false;
        if (far || !confirmsTeleports()) {
            this.lastTeleport = now;
            if (!confirmsTeleports()) {
                this.lastViewEvent = now;
            }
        } else {
            synchronized (shortTeleports) {
                shortTeleports.addLast(now);
                while (!shortTeleports.isEmpty() && now - shortTeleports.peekFirst() > TELEPORT_BUDGET_MS) {
                    shortTeleports.pollFirst();
                }
                overBudget = shortTeleports.size() > TELEPORT_BUDGET;
            }
            if (overBudget) {
                debug(dev.prisma.ac.gui.Lang.t("&7teletrasporti brevi: piu' di ", "&7short teleports: more than ") + TELEPORT_BUDGET + " in " + (TELEPORT_BUDGET_MS / 1000L)
                        + dev.prisma.ac.gui.Lang.t(" s, niente pausa dei check", " s, no check pause"));
            }
        }
        pendingTeleports.add(new long[]{id, now, overBudget ? 1L : 0L, Float.floatToRawIntBits(yaw),
                Float.floatToRawIntBits(pitch), relYaw ? 1L : 0L, relPitch ? 1L : 0L,
                Double.doubleToRawLongBits(x), Double.doubleToRawLongBits(y), Double.doubleToRawLongBits(z),
                relX || relY || relZ ? 0L : 1L});
        while (pendingTeleports.size() > 20) {
            pendingTeleports.poll();
        }
    }

    /**
     * The client confirmed a teleport (TELEPORT_CONFIRM). It counts only
     * if the id is one of those sent: the server ignores the others.
     *
     * @return true if the id was one of our teleports still to be confirmed (0.12)
     */
    public boolean onTeleportConfirm(int id) {
        for (java.util.Iterator<long[]> it = pendingTeleports.iterator(); it.hasNext(); ) {
            long[] p = it.next();
            if (p[0] != id) {
                continue;
            }
            it.remove();
            long now = dev.prisma.ac.util.Clock.millis();
            this.lastTeleportConfirm = now;
            this.lastConfirmOverBudget = p[2] != 0L;
            this.movesSinceConfirm = 0;
            this.teleportConfirmTick = getClientTick();
            // before 26.3 the PosRot reply follows the confirmation right away (timer B)
            this.teleportReplyPending = getPhysicsProtocol() < PROTOCOL_26_3;
            // a teleport confirmed during the load (a plugin moving the player on join) keeps the pause
            this.confirmAfterRespawn = respawnAwaitingConfirm || confirmAfterRespawn && !levelLoaded;
            this.respawnAwaitingConfirm = false;
            if (getPhysicsProtocol() >= PROTOCOL_26_3 && p[10] != 0L) {
                // 0.12.1 (26.3+): the confirmation carries the position and no PosRot reply follows, so nothing else
                // moves lastX/Y/Z to the destination: the next movement starts from there (after a portal it used
                // to be judged as one tick from the old dimension)
                reanchor(Double.longBitsToDouble(p[7]), Double.longBitsToDouble(p[8]), Double.longBitsToDouble(p[9]));
            }
            if (isPacketTickClient()) {
                this.packetTickReply = true;
            }
            // 0.12.1: the client applies the teleport's rotation now: if it differs from its own, the 2
            // rotation samples that follow (the jump, then its acceleration) are not from the mouse
            if (turnsView(rotation, Float.intBitsToFloat((int) p[3]), Float.intBitsToFloat((int) p[4]),
                    p[5] != 0L, p[6] != 0L)) {
                this.viewTurnAt = now;
                // over the budget only the jump: the sample after is already from the mouse (or the killaura)
                this.viewTurnSamples = p[2] != 0L ? 1 : 2;
            }
            return true;
        }
        return false;
    }

    /** 0.12.1: the client is at (x, y, z) by a teleport, not by a movement of its own: the next delta starts here. */
    private void reanchor(double x, double y, double z) {
        if (firstPosition) {
            return; // the first movement sets the position anyway
        }
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
        this.tickStartX = x;
        this.tickStartY = y;
        this.tickStartZ = z;
        this.prevMoveDeltaY = Double.NaN;
        this.lastDeltaXZ = 0.0;
        this.lastMoveX = 0.0;
        this.lastMoveZ = 0.0;
    }

    /**
     * 0.12.1: true if the teleport's rotation moves the client's view (over 0.1 degrees, on the raw
     * values the checks see: a yaw at 725 brought to 5 is a jump even if the direction is the same).
     * Unknown rotation (NaN): yes.
     */
    public static boolean turnsView(Vec2f current, float yaw, float pitch, boolean relYaw, boolean relPitch) {
        if (Float.isNaN(yaw) || Float.isNaN(pitch) || current == null) {
            return true;
        }
        float dYaw = relYaw ? yaw : yaw - current.getX();
        float dPitch = relPitch ? pitch : pitch - current.getY();
        return Math.abs(dYaw) > 0.1f || Math.abs(dPitch) > 0.1f;
    }

    /**
     * 0.12.1: a teleport sent and not yet confirmed by the client (for at most 3 s: a lost id must not
     * stay "pending" forever). In the ticks where it is true, the client's position and ground are not its own.
     */
    public boolean isTeleportPending() {
        long[] oldest = pendingTeleports.peek();
        return oldest != null && dev.prisma.ac.util.Clock.millis() - oldest[1] < 3000L;
    }

    /** 0.12.1: the client tick in which the last teleport confirmation arrived (-1 = none). */
    public long getTeleportConfirmTick() {
        return teleportConfirmTick;
    }

    /** The online player on this server (main thread), or null. */
    public dev.prisma.ac.platform.PlayerHandle getHandle() {
        Platform platform = Platform.get();
        return platform == null ? null : platform.player(uuid);
    }

    public void debug(String message) {
        Platform platform = Platform.get();
        if (debugViewers.isEmpty() || platform == null) {
            return;
        }
        platform.sendDebug(this, message);
    }

    // v10: synchronized - violations arrive from the network thread, from the main
    // thread and now also from the neural network thread.
    public synchronized void addVl(double amount) {
        this.totalVl += amount;
    }

    public synchronized void addPunishVl(double amount) {
        this.punishVl += amount;
    }

    public double getPunishVl() {
        return punishVl;
    }

    public synchronized void decayVl(double amount) {
        this.totalVl = Math.max(0.0, this.totalVl - amount);
        // The punishment score decays more slowly: it must survive
        // a pause between one episode and the next, otherwise stopping for
        // a few seconds would be enough to reset it.
        this.punishVl = Math.max(0.0, this.punishVl - amount * 0.25);
    }

    // --- getter / setter ---

    public UUID getUuid() {
        return uuid;
    }

    public String getName() {
        return name;
    }

    public List<Check> getChecks() {
        return checks;
    }

    /** v10: the trap sign (the logic is in ModCheckService). */
    public dev.prisma.ac.modcheck.ModCheck getModCheck() {
        return modCheck;
    }

    public SensitivityResolver getSensitivity() {
        return sensitivity;
    }

    public CinematicDetector getCinematic() {
        return cinematic;
    }

    public EvictingList<Vec2f> getRotationHistory() {
        return rotationHistory;
    }

    public Vec2f getRotation() {
        return rotation;
    }

    /** Latest rotations (most recent first), from any thread. */
    public Rot[] getRecentRotations() {
        return recentRotations;
    }

    /**
     * v9: the rotation with which the client performed an action (hit, digging)
     * arrived with the last rotation {@code seq} in tick {@code tick}.
     * The client decides the target at the start of the tick and sends the action BEFORE the
     * tick's movement: the right rotation is the one of the same tick's
     * movement, or, if it didn't turn in that tick, the last one before.
     * If the tick is not yet closed both are tried.
     */
    public java.util.List<float[]> rotationsForAction(int seq, long tick) {
        java.util.List<float[]> out = rotationsForAction(seq, tick, true);
        return out == null ? new java.util.ArrayList<>() : out;
    }

    /**
     * Like above, but if the action's tick is not yet closed (the
     * same tick's rotation may still be on its way) and
     * {@code force} is false, it returns null: the caller retries later.
     * The main thread handles the hit as soon as it arrives, often BEFORE the
     * same tick's movement has been received.
     */
    public java.util.List<float[]> rotationsForAction(int seq, long tick, boolean force) {
        java.util.List<float[]> out = new java.util.ArrayList<>(2);
        Rot[] recent = recentRotations;
        Rot before = null;
        Rot sameTick = null;
        Rot after = null;
        for (Rot r : recent) {
            if (r.seq == seq) {
                before = r;
            } else if (r.seq > seq) {
                if (supportsTickEnd && r.tick == tick && (sameTick == null || r.seq < sameTick.seq)) {
                    sameTick = r;
                }
                if (r.seq == seq + 1) {
                    after = r;
                }
            }
        }
        if (sameTick != null) {
            out.add(new float[]{sameTick.yaw, sameTick.pitch});
            return out;
        }
        if (!force && supportsTickEnd && clientTick <= tick) {
            return null;
        }
        if (before != null) {
            out.add(new float[]{before.yaw, before.pitch});
        }
        if ((!supportsTickEnd || clientTick <= tick) && after != null) {
            out.add(new float[]{after.yaw, after.pitch});
        }
        return out;
    }

    /** Sequence number of the last rotation received. */
    public int getRotationSeq() {
        return rotationSeq;
    }

    /** Sequence number of the last movement/rotation packet. */
    public int getFlyingSeq() {
        return flyingSeq;
    }

    /** true if in this tick no sensitivity could explain the rotation anymore. */
    public boolean isQuantizationBroken() {
        return quantizationBroken;
    }

    public float getLastDeltaYaw() {
        return lastDeltaYaw;
    }

    public float getLastDeltaPitch() {
        return lastDeltaPitch;
    }

    public long getLastAttack() {
        return lastAttack;
    }

    public int getLastAttackedEntityId() {
        return lastAttackedEntityId;
    }

    /** Called by the main thread: direction toward the target, valid for a while. */
    public void updateTarget(float yaw, float pitch, long validForMillis) {
        this.desiredYaw = yaw;
        this.desiredPitch = pitch;
        this.targetValidUntil = dev.prisma.ac.util.Clock.millis() + validForMillis;
    }

    public void clearTarget() {
        this.targetValidUntil = 0L;
    }

    public boolean hasTarget() {
        return dev.prisma.ac.util.Clock.millis() < targetValidUntil;
    }

    /**
     * Angle between any rotation and the target's direction, in degrees.
     * The Netty thread can call it for every packet, with from and to.
     * Returns -1 if right now we don't know a target.
     */
    public double angleToTarget(float yaw, float pitch) {
        if (!hasTarget()) {
            return -1.0;
        }
        double deltaYaw = dev.prisma.ac.math.MathUtil.wrapDegrees(yaw - desiredYaw);
        double deltaPitch = pitch - desiredPitch;
        return Math.sqrt(deltaYaw * deltaYaw + deltaPitch * deltaPitch);
    }

    /** An unconfirmed event (rotation forced by the server, respawn): timed pause for all checks. */
    public void setLastTeleport(long lastTeleport) {
        this.lastTeleport = lastTeleport;
        this.lastViewEvent = lastTeleport;
    }

    public boolean isInVehicle() {
        return inVehicle;
    }

    public void setInVehicle(boolean inVehicle) {
        this.inVehicle = inVehicle;
    }

    public boolean isOnGround() {
        return onGround;
    }

    public void setOnGround(boolean onGround) {
        this.onGround = onGround;
    }

    public int getTransactionPing() {
        return transactionPing;
    }

    public void setTransactionPing(int transactionPing) {
        this.transactionPing = transactionPing;
    }

    /** 0.12: last flag from an aim or aura check (not network), ms. */
    private volatile long lastAimFlag;

    public void noteAimFlag(long millis) {
        this.lastAimFlag = millis;
    }

    public long getLastAimFlag() {
        return lastAimFlag;
    }

    public double getTotalVl() {
        return totalVl;
    }

    /** Staff member watching this player's debug. */
    public Set<UUID> getDebugViewers() {
        return debugViewers;
    }

    public boolean isDebug() {
        return !debugViewers.isEmpty();
    }
}
