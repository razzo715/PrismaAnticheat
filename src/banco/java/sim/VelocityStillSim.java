package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PendingVelocity;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * a player standing still on the ground who takes none of the knockback (LiquidBounce Velocity 0%),
 * for the velocity check's A.
 *
 * <p>Server, network and client as in {@link VelocityWallSim} (20 ticks per second, one PING per tick and one right
 * behind every knockback, latency and jitter both ways, client frames and ticks). The attacker is a zombie (one hit
 * per second, 0.4 away from it, vertical {@code min(0.4, oldY/2 + 0.4)} on the ground) or a player (sword cooldown,
 * 0.4, or 0.7 with a sprint hit). The client sends its movement as vanilla 1.21.11 does
 * ({@code LocalPlayer.sendPosition}: the position only after a move over 2e-4 or as the 20-tick reminder, the
 * rotation alone when only the view turned) and the tick end every tick; the server side does what
 * {@code RotationListener.handleFlying} does (a position equal to the last one does not reach
 * {@code handleMovement}, the tick end only from 1.21.2+ clients).
 *
 * <p>For every knockback it tells how its window ended (judged with a movement, explained by a movement the engine
 * could not judge, judged with no movement, superseded, dropped from the queue, still waiting at the end), whether
 * it ended at a tick end, and after how long. Expected: a still client that takes no knockback is flagged in every
 * session; honest players get no velocity flag, also still in the places where a knockback moves them little
 * (against a wall, under a slab or a trapdoor, in a cobweb or powder snow, on a ladder, vines, honey or scaffolding,
 * crouched on an edge, in netherite armor, a lag with the burst of ticks after a second of silence); a client without
 * the tick end is judged as before; no knockback is judged twice.
 *
 * <p>Exit code 1 when: an honest player gets a velocity flag; an antiknockback (0%) still or walking in the open
 * or against the wall gets fewer than {@link #MIN_FLAGS_PER_MINUTE} velocity A flags per minute in a session; a
 * 1.21.1 client has a window closed at a tick end; a knockback is judged twice.
 *
 * <p>The join: the session starts with JOIN_GAME and the teleport to the spawn, and the client loads the
 * level for 1-10 s, sending only tick ends meanwhile (a 26.3, a 26.3 that declares 774 as behind ViaFabricPlus, a
 * 1.21.11 with its PosRot reply), hit by a zombie as soon as the server can (PLAYER_LOADED or 60 ticks) or 1-3 ticks
 * after its first movement after the load, also floating in water and with explosions. Expected: honest players get
 * no velocity flag; an antiknockback (0%) standing still is flagged after its first movement, within
 * {@link #JOIN_FLAG_MS}; walking, the antiknockback 0% and 50% are flagged. Hit {@link #LATE_HIT_MS} after the join
 * with the level not loaded: an antiknockback that never ticks after the join (tick ends only, its position reminder
 * held back) is flagged within {@link #JOIN_FLAG_MS} of the first hit (the load counts at most 15 s).
 *
 * <p>Arguments (optional): none = the CI set (two networks, fewer sessions, under two minutes); {@code COMPLETO} =
 * every case (four networks for the open field, three sessions of 60 s each); {@code DEBUG} prints the life of
 * every knockback in the first session of each case; {@code PARZIALI} runs only the partial antiknockbacks (the
 * lift taken, the horizontal 0% or 50%: not required, the first movement after still ticks is not judged);
 * {@code INGRESSO} runs only the join.
 */
public final class VelocityStillSim {

    enum Attacker { ZOMBIE, PLAYER }

    /** STILL: never moves on its own; STILL_THEN_WALK: 3-10 s still, 1-2 s walking; WALK: walks back and forth. */
    enum Move { STILL, STILL_THEN_WALK, WALK }

    /**
     * Where the player stands. All but OPEN, EDGE and the water have a wall in the direction of the hit (+x, within
     * 30 deg). The join only: WATER floating in deep water with the jump key held, WATER_SINK with no key
     * (sinking slowly).
     */
    enum Scene {
        OPEN, WALL, SLAB, TRAPDOOR, WEB, POWDER, LADDER, VINE, HONEY, SCAFFOLD, EDGE, NETHERITE, LAG, WATER, WATER_SINK;

        boolean water() {
            return this == WATER || this == WATER_SINK;
        }
    }

    /**
     * the client that joins. {@code declared}: the protocol it declares; {@code reply}: the PosRot reply
     * right after the teleport confirmation (before 26.3); {@code quietLoad}: the tick in which the level becomes
     * loaded sends no movement (26.3). A 26.3 behind ViaFabricPlus on a 1.21.11 server behaves as a 26.3 and
     * declares 774.
     */
    enum Joiner {
        V26_3(777, false, true, "26.3"),
        V26_3_AS_774(774, false, true, "26.3/774"),
        V1_21_11(774, true, false, "1.21.11");

        final int declared;
        final boolean reply;
        final boolean quietLoad;
        final String label;

        Joiner(int declared, boolean reply, boolean quietLoad, String label) {
            this.declared = declared;
            this.reply = reply;
            this.quietLoad = quietLoad;
            this.label = label;
        }
    }

    /**
     * the first hit after the join. LOAD: as soon as the server can hit (PLAYER_LOADED arrived, or 60
     * ticks from the join: during a long load); MOVE: 1-3 ticks after the server got the first movement packet after
     * the load (a position, a rotation or the ground flag).
     */
    enum HitAt { LOAD, MOVE }

    /**
     * how the server side learns of the join. PACKET: the JOIN_GAME seen by the listener
     * ({@code onRespawnPacket(true)}), then the spawn teleport; EVENT: the data made at the join event
     * ({@code onJoin}), before the spawn teleport; LATE: the data made after the spawn teleport went out, so its
     * confirmation is not one of ours.
     */
    enum Seen { PACKET, EVENT, LATE }

    enum Fate { MOVE, UNJUDGEABLE, NO_MOVE, FALLBACK, SUPERSEDED, DROPPED, PENDING }

    private static final double GROUND = 64.0;
    /**
     * An antiknockback (0%) must get at least this many velocity A flags per minute in every session. Measured: about
     * 29 a minute still and 27 walking with a zombie, about 43 with a player (one flag every second knockback).
     */
    static final double MIN_FLAGS_PER_MINUTE = 10.0;
    /**
     * an antiknockback (0%) that joins must get its first velocity A (or E) flag within this long from its
     * first movement after the load.
     */
    static final long JOIN_FLAG_MS = 6000L;
    /**
     * the late hit, past the 15 s the load counts at most: the antiknockback that never ticks after the
     * join, and an honest client whose load takes longer (only shown).
     */
    static final long LATE_HIT_MS = 16_000L;
    private static boolean debug;

    private static final Field LIST = field(PendingVelocity.Queue.class, "list");
    private static final Field GRADED = field(PendingVelocity.class, "graded");

    private static Field field(Class<?> type, String name) {
        try {
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One knockback, from the send to its verdict. */
    static final class Kb {
        final int n;
        final long sentAt;
        final double h;
        final double y;
        Fate fate = Fate.PENDING;
        long endAt = -1L;
        double offset = Double.NaN;
        boolean atTickEnd;

        Kb(int n, long sentAt, double h, double y) {
            this.n = n;
            this.sentAt = sentAt;
            this.h = h;
            this.y = y;
        }
    }

    static final class Result {
        final List<Kb> kbs = new ArrayList<>();
        int flagsA;
        int flagsVelocity;
        int flagsOther;
        int reminders;
        int remindersPending;
        /** Windows that ended (graded, not superseded) and the knockbacks velocity A judged: never more. */
        int closedJudgeable;
        int gradedA;
        /** from the join to the first movement packet after the load (server, ms); -1 = none. */
        long firstMove = -1L;
        /**
         * velocity A/E flags, those before that packet, and from it to the first one after it (ms; -1 =
         * none).
         */
        int flagsAE;
        int flagsBeforeMove;
        long firstFlagAfterMove = -1L;
        /** from the join to the first velocity A/E flag (ms; -1 = none). */
        long firstFlag = -1L;
    }

    private static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    private final Attacker attacker;
    private final Move move;
    /** 0 honest, 1 Velocity 0% (the packet dropped), 2 horizontal 0% (only the lift), 3 horizontal 50%. */
    private final int cheat;
    private final Scene scene;
    private final boolean wall;
    /** false: a 1.21.1 client (no tick end; the server ignores the one ViaVersion makes up). */
    private final boolean tickEnd;
    private final int latency;
    private final int jitter;
    private final Random rnd;
    private final World world = new World();
    private final PlayerData data;
    private final Client client;
    private final Result result = new Result();
    private final Map<PendingVelocity, Kb> tracked = new IdentityHashMap<>();
    private final List<PendingVelocity> ungradedBefore = new ArrayList<>();
    private final double homeX;
    private final double floorY;
    private final double face;

    private long now;
    private final double[] serverPos = new double[3];
    private boolean serverGround = true;
    private int hitCooldown;
    private final ArrayDeque<Packet> down = new ArrayDeque<>();
    private final ArrayDeque<Packet> up = new ArrayDeque<>();
    private long lastDown;
    private long lastUp;
    // client
    private long nextTickAt;
    private long freezeAt;
    private int sinceKb = 100;
    private int phaseTicks;
    private boolean walking;
    private float walkYaw = 90f;
    private float lookYaw = 90f;
    private float lookPitch = 5f;
    private double sentX;
    private double sentY;
    private double sentZ;
    private float sentYaw = Float.NaN;
    private float sentPitch = Float.NaN;
    private boolean sentGround = true;
    private boolean sentColl;
    private int reminder;
    private float lastInF = 99f;
    private boolean lastSneak;
    // the join (joiner null: the session starts in game)
    private Joiner joiner;
    private long loadMs;
    private HitAt hitAt;
    private Seen seen = Seen.PACKET;
    private long firstHitDelay;
    /** the server hits from this long after the join, whatever the load (-1: by {@link #hitAt}). */
    private long hitFromJoin = -1L;
    /** The hits are explosions (velocity E): the client adds them to its velocity. */
    private boolean explosions;
    /** client: JOIN_GAME and its teleport arrived; loaded from the first tick at or after loadAt. */
    private boolean joined;
    private boolean loaded = true;
    private long loadAt = Long.MAX_VALUE;
    /** server: the join, when the player can be hit (PLAYER_LOADED, or 60 ticks), the first movement after the load. */
    private long joinAt;
    private long vulnerableAt;
    private long firstMoveAt = -1L;
    private boolean hitsStarted;

    VelocityStillSim(Attacker attacker, Move move, int cheat, Scene scene, boolean tickEnd, long seed, int latency,
                     int jitter) {
        this.attacker = attacker;
        this.move = move;
        this.cheat = cheat;
        this.scene = scene;
        this.wall = scene != Scene.OPEN && scene != Scene.EDGE && !scene.water();
        this.tickEnd = tickEnd;
        this.latency = latency;
        this.jitter = jitter;
        this.rnd = new Random(seed);
        for (int x = -40; x <= 40; x++) {
            for (int z = -40; z <= 40; z++) {
                world.add(new World.Box(x, GROUND - 1, z, x + 1, GROUND, z + 1, "STONE"));
            }
        }
        this.floorY = buildScene();
        this.face = scene == Scene.LADDER ? 1.0 - 3.0 / 16.0 : 1.0;
        if (scene == Scene.EDGE) {
            this.homeX = 0.95;
        } else if (wall) {
            this.homeX = face - 0.3 - rnd.nextDouble() * 0.3;
        } else {
            this.homeX = 0.0;
        }
        this.client = new Client(world, homeX, floorY, 0.0);
        client.vanilla = scene != Scene.OPEN && scene != Scene.WALL;
        if (scene == Scene.SLAB || scene == Scene.EDGE) {
            client.crouchPose = true;
            client.height = 1.5;
        }
        client.onGround = !scene.water();
        serverGround = client.onGround;
        client.yaw = lookYaw;
        client.pitch = lookPitch;
        serverPos[0] = homeX;
        serverPos[1] = floorY;
        serverPos[2] = 0.0;
        sentX = homeX;
        sentY = floorY;
        sentZ = 0.0;
        this.data = new PlayerData(new UUID(211L, seed), "fermo");
        data.setEntityId(9);
        data.setClientProtocol(tickEnd ? 774 : 767);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrSpeed = 0.1;
        c.attrJump = 0.42;
        c.attrGravityMin = 0.08;
        c.attrGravityMax = 0.08;
        c.attrStep = 0.6;
        c.attrSneak = 0.3;
        c.attrEntityRange = 3.0;
        c.attrAttackSpeed = 1.6;
        Check.testSink = (check, info) -> {
            if (check.getCategory().equals("Aim")) {
                return;
            }
            if (check.getName().equals("velocity")) {
                result.flagsVelocity++;
                if (info.startsWith("A")) {
                    result.flagsA++;
                }
                if (joiner != null && (info.startsWith("A") || info.startsWith("E"))) {
                    result.flagsAE++;
                    if (result.firstFlag < 0L) {
                        result.firstFlag = now - joinAt;
                    }
                    if (firstMoveAt < 0L) {
                        result.flagsBeforeMove++;
                    } else if (result.firstFlagAfterMove < 0L) {
                        result.firstFlagAfterMove = now - firstMoveAt;
                    }
                }
                if (debug) {
                    System.out.println("      t=" + (now - 1_000_000L) + " FLAG velocity " + info);
                }
            } else {
                result.flagsOther++;
                if (debug) {
                    System.out.println("      t=" + (now - 1_000_000L) + " flag " + check.getName() + " " + info);
                }
            }
        };
    }

    /** Builds the place and returns the height of the player's feet. */
    private double buildScene() {
        int y = (int) GROUND;
        if (wall) {
            int top = scene == Scene.HONEY || scene == Scene.SCAFFOLD ? 3 : 2;
            for (int z = -40; z <= 40; z++) {
                for (int k = 0; k < top; k++) {
                    world.add(new World.Box(1, y + k, z, 2, y + k + 1, z + 1, "STONE"));
                }
            }
        }
        switch (scene) {
            case SLAB:
                // a top slab over the head: a crouching player (1.5) fits exactly, the knockback cannot lift
                for (int x = -6; x <= 0; x++) {
                    for (int z = -8; z <= 8; z++) {
                        world.add(new World.Box(x, y + 1.5, z, x + 1, y + 2, z + 1, "SLAB"));
                    }
                }
                return GROUND;
            case TRAPDOOR:
                // closed trapdoors in the top half of the cell over the head: 0.0125 of room
                for (int x = -6; x <= 0; x++) {
                    for (int z = -8; z <= 8; z++) {
                        world.trapdoor(x, y + 1, z, true);
                    }
                }
                return GROUND;
            case WEB:
                world.web(-6, 0, y, y + 1, -8, 8);
                return GROUND;
            case POWDER:
                world.special(-6, 0, y, y, -8, 8, "POWDER_SNOW");
                return GROUND;
            case LADDER:
                for (int z = -8; z <= 8; z++) {
                    world.ladder(0, y, z, 'W');
                    world.ladder(0, y + 1, z, 'W');
                }
                return GROUND;
            case VINE:
                world.special(0, 0, y, y + 1, -8, 8, "VINE");
                return GROUND;
            case HONEY:
                for (int x = -6; x <= 0; x++) {
                    for (int z = -8; z <= 8; z++) {
                        world.honey(x, y, z);
                    }
                }
                return GROUND + 0.9375;
            case SCAFFOLD:
                for (int x = -6; x <= 0; x++) {
                    for (int z = -8; z <= 8; z++) {
                        world.scaffold(x, y, z, false);
                    }
                }
                return GROUND + 1.0;
            case WATER:
            case WATER_SINK:
                // a pool 2 deep (surface at 66), floating with the feet 0.55 under it as on the local server
                world.water(-8, 8, y, y + 1, -8, 8);
                return GROUND + 2.0 - 0.5524;
            case EDGE:
                // a step of slabs ending at x = 1 (half a block: the player walks back up): crouched on its edge,
                // the hit toward the drop
                for (int x = -40; x <= 0; x++) {
                    for (int z = -40; z <= 40; z++) {
                        world.slab(x, y, z);
                    }
                }
                return GROUND + 0.5;
            default:
                return GROUND;
        }
    }

    // ================================================================ reflection on the queue

    @SuppressWarnings("unchecked")
    private List<PendingVelocity> queue() {
        try {
            PendingVelocity.Queue q = data.getPendingVelocities();
            synchronized (q) {
                return new ArrayList<>((List<PendingVelocity>) LIST.get(q));
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean graded(PendingVelocity p) {
        try {
            return GRADED.getBoolean(p);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================ run

    private void toClient(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastDown);
        lastDown = arrival;
        down.addLast(new Packet(arrival, r));
    }

    private void toServer(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastUp);
        lastUp = arrival;
        up.addLast(new Packet(arrival, r));
    }

    Result run(int seconds) {
        now = 1_000_000L;
        Clock.set(now);
        long end = now + seconds * 1000L;
        long nextServer = now;
        long nextFrame = now + 3;
        nextTickAt = now + 7 + rnd.nextInt(40);
        freezeAt = now + 3000 + rnd.nextInt(3000);
        hitCooldown = 40 + rnd.nextInt(20);
        phaseTicks = 60 + rnd.nextInt(140);
        final double sx = serverPos[0];
        if (joiner == null) {
            toServer(now, () -> {
                data.rememberPacketPosition(sx, floorY, 0.0);
                data.handleMovement(floorY, sx, 0.0, true);
            });
        } else {
            // JOIN_GAME (RotationListener: onRespawnPacket(true)) and the teleport to the spawn
            joinAt = now;
            vulnerableAt = now + 3000L;
            if (move == Move.WALK) {
                phaseTicks = 1;
            }
            if (seen == Seen.PACKET) {
                data.onRespawnPacket(true);
            } else {
                data.onJoin();
            }
            if (seen != Seen.LATE) {
                data.onTeleportSent(1, sx, floorY, 0.0, false, false, false, 0f, 0f, true, true);
            }
            toClient(now, this::clientJoin);
        }
        while (now < end) {
            long next = Math.min(nextServer, nextFrame);
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().arrival);
            }
            now = next;
            Clock.set(now);
            while (!up.isEmpty() && up.peekFirst().arrival <= now) {
                up.pollFirst().action.run();
            }
            if (now == nextServer) {
                serverTick();
                nextServer += 50;
            }
            if (now == nextFrame) {
                frame();
                nextFrame = now + 7 + rnd.nextInt(10);
                if (scene == Scene.LAG && nextFrame >= freezeAt) {
                    // the client stops for a second (no frames: no packets read, no ticks), then catches up
                    nextFrame = freezeAt + 1000;
                    freezeAt = nextFrame + 3000 + rnd.nextInt(3000);
                }
            }
        }
        Clock.release();
        Check.testSink = null;
        result.gradedA = data.getVelocityCheck().getStats()[0];
        result.kbs.addAll(tracked.values());
        result.kbs.sort((a, b) -> Integer.compare(a.n, b.n));
        return result;
    }

    private void sampleWall(double reachPush) {
        MovementContext c = data.getContext();
        // PrismaPlugin.sampleWalls for the one wall: points 0.35 + 0.45 k from the centre, up to the reach
        double reach = Math.min(2.0, Math.max(0.75, 0.35 + reachPush));
        double gap = face - serverPos[0];
        boolean near = false;
        for (double d = 0.35; d - 0.45 < reach; d += 0.45) {
            if (d >= gap) {
                near = true;
                break;
            }
        }
        c.blockedPosX = wall && near;
        c.blockedNegX = false;
        c.blockedPosZ = false;
        c.blockedNegZ = false;
        c.blockedAt = Clock.millis();
    }

    private void serverTick() {
        MovementContext c = data.getContext();
        Bench.sample(world, data, serverPos, client);
        if (wall && c.velocityPending) {
            sampleWall(data.getPendingVelocities().maxUngraded()[0]);
        }
        if (joiner != null && !hitsStarted) {
            // the server hits once the client counts as loaded, or right after its first movement
            boolean wait = hitFromJoin >= 0L ? now < joinAt + hitFromJoin
                    : hitAt == HitAt.LOAD ? now < vulnerableAt : firstMoveAt < 0L || now < firstMoveAt + firstHitDelay;
            if (wait) {
                sendPing();
                return;
            }
            hitsStarted = true;
            hitCooldown = 1;
        }
        if (--hitCooldown <= 0) {
            double strength;
            double extra = 0.0;
            if (attacker == Attacker.ZOMBIE) {
                hitCooldown = 20;
                strength = 0.4;
            } else {
                hitCooldown = 11 + rnd.nextInt(6);
                strength = 0.4;
                extra = rnd.nextDouble() < 0.35 ? 0.5 : 0.0;
            }
            if (scene == Scene.NETHERITE) {
                // knockback_resistance 0.4: LivingEntity.knockback multiplies the strength by 0.6
                strength *= 0.6;
                extra *= 0.6;
            }
            // LivingEntity.knockback: old/2 - strength * direction, vertical min(0.4, oldY/2 + strength) on the
            // ground; the sprint hit adds a second knockback (the first one's velocity halved, still on the ground)
            double vy = Math.min(0.4, -0.0784 / 2.0 + strength);
            double h = strength;
            if (extra > 0.0) {
                vy = Math.min(0.4, vy / 2.0 + extra);
                h = strength / 2.0 + extra;
            }
            if (!serverGround) {
                // off the ground the vertical is the server's old one: small in water
                vy = scene.water() ? (rnd.nextDouble() - 0.5) * 0.06 : -0.25 + rnd.nextDouble() * 0.45;
            }
            // the direction: anywhere around, or toward the wall / the drop (+x, within 30 degrees)
            double a = scene == Scene.OPEN || scene.water() ? rnd.nextDouble() * 2.0 * Math.PI
                    : Math.toRadians((rnd.nextDouble() - 0.5) * 60.0);
            double vx = Math.cos(a) * h + (rnd.nextDouble() - 0.5) * 0.01;
            double vz = Math.sin(a) * h + (rnd.nextDouble() - 0.5) * 0.01;
            if (wall) {
                sampleWall(Math.hypot(vx, vz));
            }
            if (explosions) {
                data.handleServerExplosion(vx, vy, vz);
            } else {
                data.handleServerVelocity(vx, vy, vz);
            }
            List<PendingVelocity> q = queue();
            Kb kb = new Kb(tracked.size() + 1, now, Math.hypot(vx, vz), vy);
            tracked.put(q.get(q.size() - 1), kb);
            // a knockback that was waiting and is no longer in the queue was dropped (at most 8 kept)
            for (Map.Entry<PendingVelocity, Kb> e : tracked.entrySet()) {
                Kb k = e.getValue();
                if (k.fate == Fate.PENDING && !graded(e.getKey()) && !containsIdentity(q, e.getKey())) {
                    k.fate = Fate.DROPPED;
                    k.endAt = now;
                }
            }
            final double fx = vx;
            final double fy = vy;
            final double fz = vz;
            toClient(now, () -> clientVelocity(fx, fy, fz));
            sendPing();
        }
        sendPing();
    }

    private static boolean containsIdentity(List<PendingVelocity> list, PendingVelocity p) {
        for (PendingVelocity q : list) {
            if (q == p) {
                return true;
            }
        }
        return false;
    }

    private void sendPing() {
        int id = data.getTransactions().createForTest();
        data.getTransactions().onPingSent(id);
        data.getBacktrackCheck().onPingSent(Clock.nanos());
        toClient(now, () -> toServer(now, () -> {
            long seq = data.getTransactions().onPong(id);
            if (seq >= 0) {
                data.recordPongTick(seq);
                data.getEntityView().onAck(seq);
                data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
            }
        }));
    }

    private void clientVelocity(double vx, double vy, double vz) {
        sinceKb = 0;
        if (cheat == 1) {
            return; // Velocity 0%: the packet is dropped
        }
        double keep = cheat == 2 ? 0.0 : cheat == 3 ? 0.5 : 1.0;
        if (explosions) {
            // an explosion is added to the velocity
            client.vx += vx * keep;
            client.vy += vy;
            client.vz += vz * keep;
            return;
        }
        client.vx = vx * keep;
        client.vy = vy;
        client.vz = vz * keep;
    }

    private void frame() {
        while (!down.isEmpty() && down.peekFirst().arrival <= now) {
            down.pollFirst().action.run();
        }
        // Minecraft.runTick: at most 10 ticks per frame, the rest is lost
        int due = 0;
        while (nextTickAt <= now) {
            if (due < 10) {
                clientTick();
            }
            due++;
            nextTickAt += 50;
        }
    }

    private void clientTick() {
        long tickTime = nextTickAt;
        if (joiner != null && !loaded) {
            if (!joined) {
                return; // still in the configuration phase, no play packets
            }
            if (tickTime < loadAt) {
                tickEndOnly(tickTime); // the level is loading: Minecraft ticks, the player does not
                return;
            }
            loaded = true;
            // PLAYER_LOADED (1.21.4+): from now on the server can hurt the player
            toServer(tickTime, () -> vulnerableAt = Math.min(vulnerableAt, now));
            if (joiner.quietLoad) {
                tickEndOnly(tickTime); // 26.3: the tick in which the level becomes loaded sends no movement
                return;
            }
        }
        sinceKb++;
        float forward = 0f;
        float yaw;
        if (move == Move.WALK || move == Move.STILL_THEN_WALK) {
            if (--phaseTicks <= 0) {
                walking = move == Move.WALK || !walking;
                phaseTicks = walking ? 20 + rnd.nextInt(20) : 60 + rnd.nextInt(140);
                // around the spot: toward it, give or take 60 degrees
                walkYaw = towardHome() + (float) ((rnd.nextDouble() - 0.5) * 120.0);
            }
        }
        if (walking) {
            forward = 1f;
            yaw = walkYaw;
        } else {
            // a human watching the attacker: the view moves a little on some ticks
            if (rnd.nextDouble() < 0.4) {
                lookYaw += (float) (rnd.nextGaussian() * 1.5);
                lookPitch = (float) Math.max(-10.0, Math.min(20.0, lookPitch + rnd.nextGaussian() * 0.5));
            }
            yaw = lookYaw;
            // a player who is pushed walks back to the spot after the knockback
            if (cheat != 1 && move == Move.STILL && sinceKb > 6 && Math.hypot(client.x - homeX, client.z) > 0.08) {
                yaw = towardHome();
                forward = 1f;
            }
        }
        boolean sneak = scene == Scene.SLAB || scene == Scene.EDGE;
        client.yaw = (float) (Math.round(yaw / 0.15) * 0.15);
        client.pitch = (float) (Math.round(lookPitch / 0.15) * 0.15);
        final boolean jump = scene == Scene.WATER; // floating: the jump key held
        Client.Input in = Client.Input.of(forward, 0f, jump, false);
        in.sneak = sneak;
        client.tick(in);

        // LocalPlayer.sendPosition (1.21.11)
        reminder++;
        double dx = client.x - sentX;
        double dy = client.y - sentY;
        double dz = client.z - sentZ;
        final boolean hasPos = dx * dx + dy * dy + dz * dz > 2.0e-4 * 2.0e-4 || reminder >= 20;
        final boolean hasRot = client.yaw != sentYaw || client.pitch != sentPitch;
        final boolean status = !hasPos && !hasRot && (client.onGround != sentGround
                || client.horizontalCollision != sentColl);
        final boolean isReminder = hasPos && dx * dx + dy * dy + dz * dz <= 2.0e-4 * 2.0e-4;
        if (hasPos) {
            sentX = client.x;
            sentY = client.y;
            sentZ = client.z;
            reminder = 0;
        }
        if (hasRot) {
            sentYaw = client.yaw;
            sentPitch = client.pitch;
        }
        sentGround = client.onGround;
        sentColl = client.horizontalCollision;
        final float fIn = in.forward;
        final boolean inputChanged = fIn != lastInF || sneak != lastSneak;
        lastInF = fIn;
        lastSneak = sneak;
        final double px = sentX;
        final double py = sentY;
        final double pz = sentZ;
        final boolean ground = client.onGround;
        final boolean coll = client.horizontalCollision;
        final float sy = client.yaw;
        final float sp = client.pitch;
        toServer(tickTime, () -> {
            MovementContext c = data.getContext();
            if (inputChanged && tickEnd) {
                c.inputForward = fIn;
                c.inputSideways = 0f;
                c.inputJump = jump;
                c.inputKnown = true;
                data.getSuperKnockbackCheck().onInput(fIn, fIn > 0f);
                data.getJumpResetCheck().onInput(jump);
            }
            if (inputChanged) {
                c.sneaking = sneak;
                c.packetSneaking = sneak;
            }
            if (hasPos || hasRot || status) {
                if (joiner != null && firstMoveAt < 0L) {
                    firstMoveAt = now; // the player ticks, the level is loaded
                    result.firstMove = now - joinAt;
                }
                // RotationListener.handleFlying (the PosRot reply to a confirmation is taken first)
                boolean reply = data.takeTeleportReply();
                data.setOnGround(ground);
                boolean same = hasPos && data.isSamePacketPosition(px, py, pz);
                if (isReminder) {
                    result.reminders++;
                    if (data.getPendingVelocities().hasUngraded()) {
                        result.remindersPending++;
                    }
                }
                data.handleTickPacket(same && hasRot);
                if (!same) {
                    data.countMovePacket(reply);
                }
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                if (hasRot) {
                    c.yaw = sy;
                    c.pitch = sp;
                    c.yawKnown = true;
                }
                if (hasPos && !same) {
                    data.rememberPacketPosition(px, py, pz);
                    snapshot();
                    data.handleMovement(py, px, pz, ground, coll);
                    closed(false);
                    serverPos[0] = px;
                    serverPos[1] = py;
                    serverPos[2] = pz;
                    serverGround = ground;
                }
                if (hasRot) {
                    data.handleRotation(new Vec2f(sy, sp));
                }
            }
            // RotationListener: the tick end only from 1.21.2+ clients
            if (tickEnd && data.isModernClient()) {
                snapshot();
                data.onTickEnd();
                closed(true);
            }
        });
    }

    /**
     * the session starts with the join. The server sends JOIN_GAME and the teleport to the spawn; the
     * client confirms it (before 26.3 the PosRot reply follows), then loads the level for {@code loadMs}: until then
     * it sends only the tick ends, and the knockbacks it gets wait in its velocity. Loaded, it sends PLAYER_LOADED.
     */
    void join(Joiner j, long loadMs, HitAt hitAt, boolean explosions, Seen seen) {
        this.seen = seen;
        this.joiner = j;
        this.loadMs = loadMs;
        this.hitAt = hitAt;
        this.explosions = explosions;
        this.loaded = false;
        this.firstHitDelay = 50L * (1 + rnd.nextInt(3));
        data.setClientProtocol(j.declared);
    }

    /** client: JOIN_GAME and the teleport arrive. */
    private void clientJoin() {
        joined = true;
        loadAt = now + loadMs;
        toServer(now, () -> data.onTeleportConfirm(1)); // RotationListener: TELEPORT_CONFIRM
        if (!joiner.reply) {
            return;
        }
        // before 26.3: the PosRot reply right after the confirmation, at the spawn, not on the ground
        final double px = client.x;
        final double py = client.y;
        final double pz = client.z;
        final float sy = client.yaw;
        final float sp = client.pitch;
        sentYaw = sy;
        sentPitch = sp;
        toServer(now, () -> {
            boolean reply = data.takeTeleportReply();
            data.setOnGround(false);
            boolean same = data.isSamePacketPosition(px, py, pz);
            data.handleTickPacket(same);
            if (!same) {
                data.countMovePacket(reply);
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            MovementContext c = data.getContext();
            c.yaw = sy;
            c.pitch = sp;
            c.yawKnown = true;
            if (!same) {
                data.rememberPacketPosition(px, py, pz);
                snapshot();
                data.handleMovement(py, px, pz, false, false);
                closed(false);
            }
            data.handleRotation(new Vec2f(sy, sp));
        });
    }

    /** a client tick that sends only its tick end (loading, or the 26.3's loaded tick). */
    private void tickEndOnly(long tickTime) {
        toServer(tickTime, () -> {
            if (tickEnd && data.isModernClient()) {
                snapshot();
                data.onTickEnd();
                closed(true);
            }
        });
    }

    /** The yaw that walks toward the spot (yaw 0 = +z, -90 = +x). */
    private float towardHome() {
        return (float) Math.toDegrees(Math.atan2(-(homeX - client.x), -client.z));
    }

    // ================================================================ bookkeeping on the server side

    private void snapshot() {
        ungradedBefore.clear();
        for (PendingVelocity p : queue()) {
            if (!graded(p)) {
                ungradedBefore.add(p);
            }
        }
    }

    /** The knockbacks whose window ended in the call just made (a movement, or a tick end). */
    private void closed(boolean atTickEnd) {
        for (PendingVelocity p : ungradedBefore) {
            if (!graded(p)) {
                continue;
            }
            Kb k = tracked.get(p);
            if (k == null || k.fate != Fate.PENDING) {
                continue;
            }
            k.endAt = now;
            k.atTickEnd = atTickEnd;
            if (!p.isSuperseded()) {
                result.closedJudgeable++;
            }
            if (p.isSuperseded()) {
                k.fate = Fate.SUPERSEDED;
            } else if (p.isFallback()) {
                k.fate = Fate.FALLBACK;
                k.offset = p.getBestOffset() == Double.MAX_VALUE ? Double.NaN : p.getBestOffset();
            } else if (p.getBestOffset() == Double.MAX_VALUE) {
                k.fate = Fate.NO_MOVE;
                k.offset = k.h + Math.max(0.0, k.y);
            } else if (!p.isBestKnown() && p.getBestOffset() == 0.0) {
                k.fate = Fate.UNJUDGEABLE;
                k.offset = 0.0;
            } else {
                k.fate = Fate.MOVE;
                k.offset = p.getBestOffset();
            }
            if (debug) {
                System.out.printf(Locale.ROOT, "      t=%d kb %d (sent at t=%d) closed %s: %s offset %.3f%n",
                        now - 1_000_000L, k.n, k.sentAt - 1_000_000L, atTickEnd ? "at a tick end" : "by a movement",
                        k.fate, k.offset);
            }
        }
    }

    // =====================================================================

    public static void main(String[] args) {
        boolean onlyPartial = false;
        boolean onlyJoin = false;
        boolean full = false;
        for (String a : args) {
            if (a.equalsIgnoreCase("DEBUG")) {
                debug = true;
            } else if (a.equalsIgnoreCase("PARZIALI")) {
                onlyPartial = true;
            } else if (a.equalsIgnoreCase("COMPLETO")) {
                full = true;
            } else if (a.equalsIgnoreCase("INGRESSO")) {
                onlyJoin = true;
            }
        }
        long started = System.nanoTime();
        int failures = 0;
        int[][] nets = full ? new int[][]{{10, 4}, {21, 6}, {60, 25}, {100, 30}} : new int[][]{{21, 6}, {60, 25}};
        int[][] twoNets = {{21, 6}, {60, 25}};
        int seeds = full ? 3 : 2;
        int seconds = full ? 60 : 30;
        System.out.println("VELOCITY STANDING STILL - " + seeds + " sessions of " + seconds + " s per case"
                + (full ? "" : " (CI set; COMPLETO = every case)")
                + ", client 1.21.11 (position only when it moves or every 20 ticks, tick end every tick)");
        System.out.println("closed with: move = judged on an evaluated movement; unjudged = explained by a"
                + " movement the engine does not judge ('taken 100%'); none = no movement in the window");
        System.out.println("others: sup. = superseded by a later knockback; drop = dropped from the queue (8 at most)"
                + " without a verdict; wait = never closed at the end of the session; t-end = windows closed at a tick end");
        System.out.println("A = velocity A flags; catch = sessions with at least " + (int) MIN_FLAGS_PER_MINUTE
                + " A flags per minute; vel = velocity flags (A-E); other = flags of other checks (only shown);"
                + " twice = knockbacks judged twice");
        if (!onlyPartial && !onlyJoin) {
            header();
            for (int cheat : new int[]{1, 0}) {
                for (Attacker att : Attacker.values()) {
                    for (Move m : Move.values()) {
                        for (int[] net : nets) {
                            failures += runCase(att, m, cheat, Scene.OPEN, true, net, seeds, seconds);
                        }
                    }
                }
            }
            System.out.println("honest players standing still where the knockback moves them little (zombie, hit toward the wall or the"
                    + " drop within 30 degrees), and the antiknockback in the same places (only shown away from the wall)");
            header();
            for (Scene s : Scene.values()) {
                if (s == Scene.OPEN || s.water()) {
                    continue;
                }
                for (int cheat : full || s == Scene.WALL ? new int[]{0, 1} : new int[]{0}) {
                    for (int[] net : twoNets) {
                        failures += runCase(Attacker.ZOMBIE, Move.STILL, cheat, s, true, net, seeds, seconds);
                    }
                }
            }
            for (int[] net : twoNets) {
                failures += runCase(Attacker.PLAYER, Move.STILL, 0, Scene.WALL, true, net, seeds, seconds);
                failures += runCase(Attacker.ZOMBIE, Move.STILL_THEN_WALK, 0, Scene.WALL, true, net, seeds, seconds);
            }
            System.out.println("client 1.21.1 (no tick end): as before, the antiknockback standing still is not"
                    + " judged (a limit)");
            header();
            for (int cheat : new int[]{1, 0}) {
                for (int[] net : full ? twoNets : new int[][]{{21, 6}}) {
                    failures += runCase(Attacker.ZOMBIE, Move.STILL, cheat, Scene.OPEN, false, net, seeds, seconds);
                }
            }
        }
        if (!onlyPartial) {
            failures += joinFamily(full);
        }
        if (full || onlyPartial) {
            System.out.println("partial antiknockbacks (the vertical taken, not required): horiz0 = horizontal 0%,"
                    + " horiz50 = 50%");
            header();
            for (int cheat : new int[]{2, 3}) {
                for (Attacker att : Attacker.values()) {
                    for (Move m : Move.values()) {
                        for (int[] net : twoNets) {
                            failures += runCase(att, m, cheat, Scene.OPEN, true, net, seeds, seconds);
                        }
                    }
                }
            }
        }
        System.out.printf(Locale.ROOT, "%nduration %.0f s%n", (System.nanoTime() - started) / 1.0e9);
        System.out.println(failures == 0 ? "VELOCITY STANDING STILL: ALL OK" : "VELOCITY STANDING STILL: " + failures
                + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** the join family; returns the cases not as expected. */
    private static int joinFamily(boolean full) {
        int failures = 0;
        int[][] pings = {{0, 0}, {50, 8}, {150, 25}};
        long[] loads = {1000, 3000, 5000, 10_000};
        int seeds = full ? 10 : 3;
        System.out.println("join: JOIN_GAME and the teleport to the spawn, the level loaded after 1, 3, 5"
                + " or 10 s (only tick ends until then), " + seeds + " sessions per load. client 26.3 ="
                + " declares 26.3; 26.3/774 = a 26.3 that declares 774 (ViaFabricPlus); 1.21.11 = declares 774, PosRot"
                + " reply after the confirmation");
        System.out.println("hit: load = from when the server can hit (PLAYER_LOADED or 60 ticks: during a long load),"
                + " move = 1-3 ticks after the first movement packet after the load (position, rotation or ground"
                + " flag). A/E = velocity A or E flags; before = those before that packet; 1st pkt = that packet from"
                + " the join (mean s); 1st flag = the first A/E flag from that packet (worst s)");
        joinHeader();
        for (int cheat : new int[]{0, 1}) {
            for (Joiner jn : Joiner.values()) {
                for (HitAt at : HitAt.values()) {
                    for (int[] net : pings) {
                        failures += runJoin(jn, at, Move.STILL, cheat, Scene.OPEN, false, new int[][]{net}, loads,
                                seeds);
                    }
                }
            }
        }
        System.out.println("walking from the load on (antiknockback 0% and horizontal 50%), explosions (velocity E),"
                + " floating in water (the local server's case: a zombie soon after the join); pings 0, 100, 300");
        joinHeader();
        for (int cheat : new int[]{1, 3}) {
            for (Joiner jn : Joiner.values()) {
                failures += runJoin(jn, HitAt.MOVE, Move.WALK, cheat, Scene.OPEN, false, pings, loads, seeds);
            }
        }
        for (int cheat : new int[]{0, 1}) {
            for (Joiner jn : Joiner.values()) {
                failures += runJoin(jn, cheat == 0 ? HitAt.LOAD : HitAt.MOVE, Move.STILL, cheat, Scene.OPEN, true,
                        pings, loads, seeds);
            }
        }
        for (Scene water : new Scene[]{Scene.WATER, Scene.WATER_SINK}) {
            for (Joiner jn : Joiner.values()) {
                for (HitAt at : HitAt.values()) {
                    failures += runJoin(jn, at, Move.STILL, 0, water, false, pings, loads, seeds);
                }
            }
        }
        System.out.println("the data made at the join event (event: before the spawn teleport; late: after it, its"
                + " confirmation not ours), ping 100. Late with the 1.21.11: its PosRot reply is not known as one,"
                + " so it ends the load (a limit, only shown)");
        joinHeader();
        for (Seen s : new Seen[]{Seen.EVENT, Seen.LATE}) {
            for (int cheat : new int[]{0, 1}) {
                for (Joiner jn : Joiner.values()) {
                    failures += runJoin(jn, cheat == 0 ? HitAt.LOAD : HitAt.MOVE, Move.STILL, cheat, Scene.OPEN,
                            false, s, new int[][]{pings[1]}, loads, seeds);
                }
            }
        }
        System.out.println("hit from " + LATE_HIT_MS / 1000L + " s after the join, the level not loaded by then; pings"
                + " 0, 100, 300. antikb: never ticks after the join (tick ends only, its position reminder held"
                + " back), 1st flag from the first hit; honest: its load takes 20 s (only shown: the load counts at"
                + " most 15 s)");
        joinHeader();
        for (int cheat : new int[]{1, 0}) {
            for (Joiner jn : Joiner.values()) {
                failures += runLateHit(jn, cheat, pings, seeds);
            }
        }
        return failures;
    }

    private static void joinHeader() {
        System.out.printf("%-6s %-8s %-15s %-5s %-9s %-7s %-4s %-12s | %4s %4s | %4s %6s %4s %5s | %8s %9s %6s%n",
                "", "client", "move", "place", "push", "player", "hit", "network", "runs", "kb", "A/E", "before",
                "vel", "other", "1st pkt", "1st flag", "caught");
    }

    /** one join case over the networks and the loads, {@code seeds} sessions each. */
    private static int runJoin(Joiner jn, HitAt at, Move m, int cheat, Scene scene, boolean explosions, int[][] nets,
                               long[] loads, int seeds) {
        return runJoin(jn, at, m, cheat, scene, explosions, Seen.PACKET, nets, loads, seeds);
    }

    private static int runJoin(Joiner jn, HitAt at, Move m, int cheat, Scene scene, boolean explosions, Seen seen,
                               int[][] nets, long[] loads, int seeds) {
        int runs = 0;
        int kbs = 0;
        int flags = 0;
        int before = 0;
        int flagsVelocity = 0;
        int flagsOther = 0;
        int caught = 0;
        int doubles = 0;
        long moveSum = 0L;
        int moveN = 0;
        long worstFlag = -1L;
        for (int[] net : nets) {
            for (long load : loads) {
                for (int s = 0; s < seeds; s++) {
                    boolean dbg = debug && runs == 0;
                    if (dbg) {
                        System.out.println("   --- join " + jn.label + " " + at + " " + m + " " + label(cheat) + " "
                                + scene + " load " + load + " " + net[0] + "ms");
                    }
                    boolean saved = debug;
                    debug = dbg;
                    long l = load + 37L * s;
                    VelocityStillSim sim = new VelocityStillSim(Attacker.ZOMBIE, m, cheat, scene, true,
                            236L + 31L * s + l + jn.ordinal() * 1000L + at.ordinal() * 101L + net[0] + cheat * 7L
                                    + scene.ordinal() * 13L + (explosions ? 59L : 0L),
                            net[0], net[1]);
                    sim.join(jn, l, at, explosions, seen);
                    Result r = sim.run((int) (l / 1000L) + 10);
                    debug = saved;
                    runs++;
                    kbs += r.kbs.size();
                    flags += r.flagsAE;
                    before += r.flagsBeforeMove;
                    flagsVelocity += r.flagsVelocity;
                    flagsOther += r.flagsOther;
                    doubles += Math.max(0, r.gradedA - r.closedJudgeable);
                    if (r.firstMove >= 0L) {
                        moveSum += r.firstMove;
                        moveN++;
                    }
                    if (r.firstFlagAfterMove >= 0L) {
                        caught++;
                        worstFlag = Math.max(worstFlag, r.firstFlagAfterMove);
                    } else {
                        worstFlag = Long.MAX_VALUE;
                    }
                }
            }
        }
        boolean ok;
        String note;
        if (doubles > 0) {
            ok = false;
            note = "(judged twice)";
        } else if (seen == Seen.LATE && jn.reply) {
            ok = true;
            note = "(a limit: only shown)";
        } else if (cheat == 0) {
            ok = flagsVelocity == 0;
            note = "(honest: 0 expected)";
        } else {
            ok = caught == runs && worstFlag <= JOIN_FLAG_MS;
            note = "(to catch within " + JOIN_FLAG_MS / 1000L + " s of the first movement)";
        }
        StringBuilder net = new StringBuilder();
        for (int[] n : nets) {
            net.append(net.length() == 0 ? "" : "/").append(2 * n[0]);
        }
        String first = worstFlag < 0L ? "-" : worstFlag == Long.MAX_VALUE ? "never"
                : String.format(Locale.ROOT, "%.2f", worstFlag / 1000.0);
        System.out.printf(Locale.ROOT, "%-6s %-8s %-15s %-5s %-9s %-7s %-4s %-12s | %4d %4d | %4d %6d %4d %5d |"
                        + " %8.2f %9s %3d/%-2d %s%n",
                ok ? "OK" : "ERROR", jn.label, m,
                scene == Scene.WATER ? "water" : scene == Scene.WATER_SINK ? "sink" : "open",
                explosions ? "explosion"
                        : seen == Seen.PACKET ? "knockback" : "kb " + seen.name().toLowerCase(Locale.ROOT),
                label(cheat), at.name().toLowerCase(Locale.ROOT),
                "ping " + net, runs, kbs, flags, before, flagsVelocity, flagsOther,
                moveN == 0 ? -1.0 : moveSum / 1000.0 / moveN, first, caught, runs, note);
        return ok ? 0 : 1;
    }

    /**
     * hit from {@link #LATE_HIT_MS} after the join, the level not loaded by then. The antiknockback (0%)
     * never ticks after the join (its load never ends: tick ends only) and must be caught in every session within
     * {@link #JOIN_FLAG_MS} of the first hit. The honest client loads for 20 s: its flags are only shown.
     */
    private static int runLateHit(Joiner jn, int cheat, int[][] nets, int seeds) {
        long load = cheat == 0 ? 20_000L : 3_600_000L;
        int runs = 0;
        int kbs = 0;
        int flags = 0;
        int before = 0;
        int flagsVelocity = 0;
        int flagsOther = 0;
        int caught = 0;
        int doubles = 0;
        long moveSum = 0L;
        int moveN = 0;
        long worstFlag = -1L;
        for (int[] net : nets) {
            for (int s = 0; s < seeds; s++) {
                boolean dbg = debug && runs == 0;
                if (dbg) {
                    System.out.println("   --- late hit " + jn.label + " " + label(cheat) + " " + net[0] + "ms");
                }
                boolean saved = debug;
                debug = dbg;
                VelocityStillSim sim = new VelocityStillSim(Attacker.ZOMBIE, Move.STILL, cheat, Scene.OPEN, true,
                        2360L + 31L * s + jn.ordinal() * 1000L + net[0] + cheat * 7L, net[0], net[1]);
                sim.join(jn, load, HitAt.LOAD, false, Seen.PACKET);
                sim.hitFromJoin = LATE_HIT_MS;
                Result r = sim.run((int) (LATE_HIT_MS / 1000L) + 10);
                debug = saved;
                runs++;
                kbs += r.kbs.size();
                flags += r.flagsAE;
                before += r.flagsBeforeMove;
                flagsVelocity += r.flagsVelocity;
                flagsOther += r.flagsOther;
                doubles += Math.max(0, r.gradedA - r.closedJudgeable);
                if (r.firstMove >= 0L) {
                    moveSum += r.firstMove;
                    moveN++;
                }
                if (r.firstFlag >= 0L) {
                    caught++;
                    worstFlag = Math.max(worstFlag, r.firstFlag - LATE_HIT_MS);
                } else {
                    worstFlag = Long.MAX_VALUE;
                }
            }
        }
        boolean ok;
        String note;
        if (doubles > 0) {
            ok = false;
            note = "(judged twice)";
        } else if (cheat == 0) {
            ok = true;
            note = "(a limit: only shown)";
        } else {
            ok = caught == runs && worstFlag <= JOIN_FLAG_MS;
            note = "(to catch within " + JOIN_FLAG_MS / 1000L + " s of the first hit)";
        }
        StringBuilder net = new StringBuilder();
        for (int[] n : nets) {
            net.append(net.length() == 0 ? "" : "/").append(2 * n[0]);
        }
        String first = worstFlag < 0L ? "-" : worstFlag == Long.MAX_VALUE ? "never"
                : String.format(Locale.ROOT, "%.2f", worstFlag / 1000.0);
        System.out.printf(Locale.ROOT, "%-6s %-8s %-15s %-5s %-9s %-7s %-4s %-12s | %4d %4d | %4d %6d %4d %5d |"
                        + " %8.2f %9s %3d/%-2d %s%n",
                ok ? "OK" : "ERROR", jn.label, Move.STILL, "open", "knockback", label(cheat),
                LATE_HIT_MS / 1000L + "s", "ping " + net, runs, kbs, flags, before, flagsVelocity, flagsOther,
                moveN == 0 ? -1.0 : moveSum / 1000.0 / moveN, first, caught, runs, note);
        return ok ? 0 : 1;
    }

    private static void header() {
        System.out.printf("%-6s %-8s %-15s %-9s %-7s %-7s %4s | %5s %8s %5s %4s %5s %6s %6s | %7s %7s | %4s %5s"
                        + " %3s %5s %5s%n",
                "", "who", "move", "place", "client", "network", "kb", "move", "unjudged", "none", "sup.", "drop",
                "wait", "t-end", "mean s", "remind.", "A", "catch", "vel", "other", "twice");
    }

    private static String label(int cheat) {
        return cheat == 0 ? "honest" : cheat == 1 ? "antikb" : cheat == 2 ? "horiz0" : "horiz50";
    }

    /** One case, {@code seeds} sessions: returns 1 if it is not as expected. */
    private static int runCase(Attacker att, Move m, int cheat, Scene scene, boolean tickEnd, int[] net, int seeds,
                               int seconds) {
        int[] fates = new int[Fate.values().length];
        int kbs = 0;
        int flagsA = 0;
        int flagsVelocity = 0;
        int flagsOther = 0;
        int caught = 0;
        int atTickEnd = 0;
        int doubles = 0;
        long waitSum = 0L;
        int waitN = 0;
        int reminders = 0;
        int remindersPending = 0;
        for (int s = 0; s < seeds; s++) {
            boolean dbg = debug && s == 0;
            if (dbg) {
                System.out.println("   --- " + att + " " + m + " " + label(cheat) + " " + scene + " " + net[0] + "ms");
            }
            boolean saved = debug;
            debug = dbg;
            VelocityStillSim sim = new VelocityStillSim(att, m, cheat, scene, tickEnd,
                    211L + 31L * s + att.ordinal() * 1000L + m.ordinal() * 101L + net[0] + cheat * 7L
                            + (scene == Scene.OPEN ? 0L : 5000L + scene.ordinal() * 13L) + (tickEnd ? 0L : 77L),
                    net[0], net[1]);
            Result r = sim.run(seconds);
            debug = saved;
            kbs += r.kbs.size();
            flagsA += r.flagsA;
            flagsVelocity += r.flagsVelocity;
            flagsOther += r.flagsOther;
            if (r.flagsA >= MIN_FLAGS_PER_MINUTE * seconds / 60.0) {
                caught++;
            }
            doubles += Math.max(0, r.gradedA - r.closedJudgeable);
            reminders += r.reminders;
            remindersPending += r.remindersPending;
            for (Kb k : r.kbs) {
                fates[k.fate.ordinal()]++;
                if (k.atTickEnd) {
                    atTickEnd++;
                }
                if (k.endAt >= 0 && k.fate != Fate.DROPPED) {
                    waitSum += k.endAt - k.sentAt;
                    waitN++;
                }
            }
        }
        boolean ok;
        String note;
        if (doubles > 0) {
            ok = false;
            note = "(judged twice)";
        } else if (cheat == 0) {
            ok = flagsVelocity == 0;
            note = "(honest: 0 expected)";
        } else if (cheat == 1 && !tickEnd) {
            ok = atTickEnd == 0;
            note = "(as before: none closed at a tick end)";
        } else if (cheat == 1 && (scene == Scene.OPEN || scene == Scene.WALL)) {
            ok = caught == seeds;
            note = "(to catch)";
        } else {
            ok = true;
            note = cheat == 1 && (scene == Scene.SLAB || scene == Scene.TRAPDOOR)
                    ? "(ceiling: not judged when still)" : "(only shown)";
        }
        System.out.printf(Locale.ROOT, "%-6s %-8s %-15s %-9s %-7s %-7s %4d | %5d %8d %5d %4d %5d %6d %6d | %7.2f"
                        + " %3d/%-3d | %4d %3d/%-1d %3d %5d %5d  %s%n",
                ok ? "OK" : "ERROR", att == Attacker.ZOMBIE ? "zombie" : "player", m,
                scene.name().toLowerCase(Locale.ROOT), label(cheat) + (tickEnd ? "" : "-121"),
                net[0] + "+-" + net[1], kbs,
                fates[Fate.MOVE.ordinal()], fates[Fate.UNJUDGEABLE.ordinal()], fates[Fate.NO_MOVE.ordinal()],
                fates[Fate.SUPERSEDED.ordinal()], fates[Fate.DROPPED.ordinal()], fates[Fate.PENDING.ordinal()],
                atTickEnd, waitN == 0 ? 0.0 : waitSum / 1000.0 / waitN, remindersPending, reminders,
                flagsA, caught, seeds, flagsVelocity, flagsOther, doubles, note);
        if (fates[Fate.FALLBACK.ordinal()] > 0) {
            System.out.println("         (without transactions: " + fates[Fate.FALLBACK.ordinal()] + ")");
        }
        return ok ? 0 : 1;
    }
}
