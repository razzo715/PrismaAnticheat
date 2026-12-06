package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Bench for the VELOCITY check (and for keepsprint): server, network and client
 * simulated to the millisecond, with the real client physics ({@link Client}).
 *
 * <ul>
 *   <li><b>server</b>: 20 ticks per second, one PING per tick, an opponent
 *       that fights (closes in, strafes, hits with the sword cooldown
 *       or as in 1.8) and sends vanilla knockback: 0.4 (0.7 with a
 *       sprint hit), vertical 0.4 on the ground, the server's "old" one
 *       in the air (even negative). After every knockback a PING right behind
 *       it, like the real plugin. Combat (25 s) and rest (12 s).</li>
 *   <li><b>network</b>: latency and jitter in both directions, random stalls
 *       in the "hard" honest profiles.</li>
 *   <li><b>client</b>: per frame (variable FPS), processes the packets and
 *       answers the PINGs; on ticks: hits the opponent (with the vanilla
 *       x0.6 slowdown if sprinting), jumps (sometimes continuously, sometimes to
 *       anticipate the hit: the human jump reset, with a 40-90 ms error),
 *       keys toward the opponent with strafe and steps back.</li>
 *   <li><b>versions</b>: 1.21.2+ (tick end and keys), 1.8 through
 *       ViaVersion (no tick end, no keys, no cooldown).</li>
 *   <li><b>v9.4</b>: explosions (in the honest profiles and in the profiles that remove them),
 *       forced knockback executed as on the server (teleport + velocity),
 *       and above all the forced trajectory against the client.</li>
 * </ul>
 *
 * Arguments (optional): profile names (only those), {@code traiettoria}
 * (only the trajectory), {@code NOSETBACK} (forced knockbacks counted but not
 * executed), {@code NOEXPLOSION}, {@code DEBUG} (prints the E flags and those
 * of the honest profiles), {@code DEBUGB} (B counts per session), {@code fisica} (0.12.1: faithful vanilla
 * client and exact engine on: the physics check in combat).
 */
public final class VelocitySim {

    enum Profile {
        HONEST, HONEST_TRADER, HONEST_HOPPER, HONEST_WORST,
        VEL_90, VEL_70, VEL_0, VEL_VERT, REDUCE_3, INTAVE, DELAY, LAG, JUMPRESET_BOT, KEEPSPRINT,
        // v9.4: "Velocity" with explosions at 0% and at 50% (Meteor, LiquidBounce)
        ANTI_EXPLOSION, EXPLOSION_50,
        // 0.12: the human who tries the jump reset on EVERY hit, skilled (error
        // 25-45 ms, short presses), and LiquidBounce 0.40: Velocity JumpReset
        // (hurtTime 9, on the ground, sprinting; Chance 100% and 70%) and Intave (50%)
        HONEST_JUMPER, LB_JUMPRESET, LB_JUMPRESET_70, LB_INTAVE_JR,
        // 0.12.1: the honest player with high CPS (~18 per second, even 2 clicks in one tick, misses out of reach);
        // half of the sessions resume sprint with the key, half with a double tap of W (W-tap after the hit)
        HONEST_CLICKER,
        // 0.12.1: LiquidBounce PingSpoof: PINGs held for 500 ms (and sent back in order), the rest passes, knockback
        // included. velocity must not report "presa 0%" (taken 0%) on knockbacks all taken; pingspoof (B) catches it
        LB_PINGSPOOF
    }

    private static final int ATTACKER = 77;
    static boolean MARGINS = false;
    /**
     * 0.12.1: {@code fisica} argument: faithful vanilla client and a snapshot of the blocks on every tick, so the
     * exact engine (physics check) also plays the combat: knockback, sprint hits (x0.6), explosions.
     */
    static boolean FISICA = false;
    /**
     * 0.12.1: {@code sfasate} argument: one knockback in five reaches the client AFTER the PING that follows it
     * (1-2 ticks), as on a real server with out-of-step transactions (plugins that delay the knockback, batched
     * packets, PINGs from other anticheats). The client applies it outside the exact window.
     */
    static boolean SFASATE = false;
    /**
     * 0.12.1: {@code teletrasporti} argument: 4-9 ticks after each knockback the server teleports the player
     * in place (with id and client confirmation), as the forced knockback and the setback of the
     * corrections do when another check flags during combat.
     */
    static boolean TELEPORTS = false;
    private static final double GROUND = 64.0;

    static final class Result {
        final Map<String, Integer> flags = new LinkedHashMap<>();
        int knockbacks;
        int trades;
        int exactJumps;
        int groundKb;
        int sprintHits;
        double worstA;
        double worstB;
        double worstKs;
        double forcedCorrection;
        int groundKbJudged;
        int exactJudged;
        // v9.4
        int explosions;
        int setbacks;
        int requests;
        double worstE;
        double travel;
        int travelCount;
        int cheatEvents;
        int teleports;
        int jrAttempts;
        int jrRobotic;
        String sample = "";
        String physics = "";
        String physicsSample = "";

        int flag(String part) {
            return flags.getOrDefault(part, 0);
        }
    }

    static final class Packet {
        final long arrival;
        final Runnable action;
        final boolean velocity;

        Packet(long arrival, Runnable action, boolean velocity) {
            this.arrival = arrival;
            this.action = action;
            this.velocity = velocity;
        }
    }

    // ---- run ----
    private final Profile p;
    private final boolean legacy;
    private final Random rnd;
    private final Random xrnd;
    private final int latency;
    private final int jitter;
    private final PlayerData data;
    private final World world;
    private final BenchBlocks blocks;
    /** 0.12.1 (sfasate): knockbacks that arrive out of order, after the PING */
    private final java.util.List<Packet> lateDown = new java.util.ArrayList<>();
    private final Random srnd;
    /** 0.12.1 (teletrasporti): server tick of the next teleport, 0 = none */
    private int tpCountdown;
    private int tpId = 1000;
    private final Client client;
    private final Result result = new Result();

    private long now;
    // server
    private double ax = 0.0;
    private double az = 3.0;
    private double strafe = 0.15;
    private int strafeTicks;
    private long serverTick;
    private int attackerCooldown;
    private final double[] serverPos = {0.0, GROUND, 0.0};
    private boolean serverSprint;
    private boolean serverGround = true;
    private long stallUntil;
    private long netStallUntil;
    private final Map<Integer, Long> pings = new java.util.HashMap<>();
    // network
    private final ArrayDeque<Packet> down = new ArrayDeque<>();
    private final ArrayDeque<Packet> up = new ArrayDeque<>();
    private long lastDown;
    private long lastUp;
    // client
    private long nextTickAt;
    private long clientTick;
    private double seenAx = 0.0;
    private double seenAz = 3.0;
    private int hurtTime;
    private boolean kbJustApplied;
    private long kbArrivalAt = -1;
    private long jumpPressAt = -10_000;
    /** 0.12: how long the jump stays pressed (ms): a finger, 50-200 ms. */
    private long jumpHold = 90;
    /** 0.12: separate generator for the presses and the modules' randomness (the rest stays identical). */
    private final Random jrnd;
    private int bhopTicks;
    private int backTicks;
    private int strafeKey;
    private int strafeKeyTicks;
    private int myCooldown;
    /** 0.12.1 (HONEST_CLICKER): session with a double tap of W instead of the sprint key */
    private Boolean tapper;
    private int wtapTicks;
    private float lastForward;
    private boolean lastSentSprint;
    private float lastInF = 99;
    private float lastInS = 99;
    private boolean lastInJ;
    private final ArrayDeque<double[]> delayed = new ArrayDeque<>();
    private int delayTicks;
    private int lagTicks;
    private final ArrayDeque<Packet> held = new ArrayDeque<>();
    // v9.4: forced knockbacks requested by the check (executed at the following server tick)
    private final ArrayDeque<Object[]> enforceQueue = new ArrayDeque<>();
    /** knockback to measure: {x, z, ux, uz, ticks left}. */
    private final java.util.List<double[]> travels = new java.util.ArrayList<>();
    private int explosionFollowUp;

    VelocitySim(Profile p, boolean legacy, long seed, int latency, int jitter) {
        this.p = p;
        this.legacy = legacy;
        this.rnd = new Random(seed);
        // v9.4: explosions have their own generator, so the rest of the
        // session (hits, keys, network) stays identical to that of v9.3
        this.xrnd = new Random(seed * 31L + 7L);
        this.jrnd = new Random(seed * 131L + 3L);
        this.latency = latency;
        this.jitter = jitter;
        this.world = new World().floor(-70, 70, -70, 70, (int) GROUND - 1, "STONE");
        this.client = new Client(world, 0.0, GROUND, 0.0);
        this.client.onGround = true;
        this.client.vanilla = FISICA;
        this.blocks = FISICA ? new BenchBlocks(world) : null;
        this.srnd = new Random(seed * 31L + 7L);
        Check.testSink = (check, info) -> {
            if (check.getCategory().equals("Aim")) {
                return; // synthetic rotations: aim has its own benches
            }
            String key = check.getName();
            if (key.equals("velocity") && info.length() > 1 && info.charAt(1) == ':') {
                key = "velocity " + info.charAt(0);
            }
            result.flags.merge(key, 1, Integer::sum);
            if (ONLY.contains("DEBUG") && (key.equals("velocity E") || honest())) {
                System.out.println("   [" + p + (legacy ? " 1.8" : " 1.21") + " t=" + (now - 1_000_000L) + "] "
                        + key + ": " + info);
            }
            if (result.sample.isEmpty() && (key.startsWith("velocity") || key.equals("keepsprint")
                    || key.equals("jumpreset") || key.equals("superknockback"))) {
                result.sample = key + ": " + info;
            }
            if (result.physicsSample.isEmpty() && key.equals("physics")) {
                result.physicsSample = "t=" + (now - 1_000_000L) + " " + info;
            }
        };
        dev.prisma.ac.check.combat.JumpResetCheck.testTrace = ONLY.contains("TRACEJR")
                ? line -> {
                    if (!line.startsWith("ROBOT") || ONLY.contains("TRACEALL")) {
                        System.out.println("   [" + p + " " + latency + "ms t=" + (now - 1_000_000L) + "] " + line);
                    }
                } : null;
        dev.prisma.ac.check.combat.KnockbackEnforcer.testHook = ONLY.contains("NOSETBACK") ? null
                : (push, full) -> enforceQueue.addLast(new Object[]{push, full});
        this.data = new PlayerData(new UUID(21L, seed), "vel");
        data.setEntityId(9);
        data.setClientProtocol(legacy ? 47 : 774);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrSpeed = 0.1;
        c.attrJump = 0.42;
        c.attrGravityMin = 0.08;
        c.attrGravityMax = 0.08;
        c.attrStep = 0.6;
        c.attrSneak = 0.3;
        c.attrEntityRange = 3.0;
        c.attrAttackSpeed = legacy ? 1024.0 : 1.6;
    }

    private boolean honest() {
        return p.name().startsWith("HONEST");
    }

    /**
     * Explosions are present in the honest profiles (no false positive, not even
     * with a wind charge in the face and knockback in the same tick) and in the
     * profiles that remove them. Not in the other cheats: combat stays the
     * same as in v9.3, and the results are compared.
     */
    private boolean explosions() {
        return !ONLY.contains("NOEXPLOSION")
                && (honest() || p == Profile.ANTI_EXPLOSION || p == Profile.EXPLOSION_50);
    }

    private boolean fighting(long t) {
        long cycle = (t - 1_000_000L) % 37_000L;
        return t - 1_000_000L >= 12_000L && cycle >= 12_000L;
    }

    private void toClient(long at, Runnable r, boolean velocity) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastDown);
        if (arrival < netStallUntil) {
            arrival = netStallUntil + rnd.nextInt(5);
        }
        lastDown = arrival;
        down.addLast(new Packet(arrival, r, velocity));
    }

    private void toServer(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastUp);
        if (arrival < netStallUntil) {
            arrival = netStallUntil + rnd.nextInt(5);
        }
        lastUp = arrival;
        up.addLast(new Packet(arrival, r, false));
    }

    Result run(int seconds) {
        now = 1_000_000L;
        Clock.set(now);
        long end = now + seconds * 1000L;
        long nextServer = now;
        long nextFrame = now + 3;
        nextTickAt = now + 7 + rnd.nextInt(40);
        data.getEntityView().onSpawn(ATTACKER, ax, GROUND, az, 0);
        // initial position
        toServer(now, () -> {
            data.rememberPacketPosition(0.0, GROUND, 0.0);
            data.handleMovement(GROUND, 0.0, 0.0, true);
        });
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
                serverTickRun();
                nextServer += 50;
                if (now < stallUntil) {
                    nextServer = stallUntil;
                }
            }
            if (now == nextFrame) {
                frame();
                nextFrame = now + frameLength();
            }
        }
        Clock.release();
        Check.testSink = null;
        dev.prisma.ac.check.combat.KnockbackEnforcer.testHook = null;
        double[] worst = data.getVelocityCheck().getWorst();
        result.worstA = worst[0];
        result.worstB = worst[1];
        result.worstE = worst[2];
        result.worstKs = data.getKeepSprintCheck().getWorst();
        int[] st = data.getVelocityCheck().getStats();
        result.groundKbJudged = st[4];
        result.exactJudged = st[5];
        result.requests = st[9];
        int[] jst = data.getJumpResetCheck().getStats();
        result.jrAttempts = jst[0];
        result.jrRobotic = jst[1];
        if (FISICA) {
            result.physics = String.join(" | ", data.getExactEngine().getStats().lines()).replaceAll("&[0-9a-fk-or]", "");
        }
        if (ONLY.contains("DEBUGB")) {
            System.out.println("   [" + p + (legacy ? " 1.8" : " 1.21") + " " + latency + "ms] B judged " + st[2]
                    + " failed " + st[3] + " flag B " + result.flag("velocity B") + " worst " + worst[1]);
        }
        return result;
    }

    private long frameLength() {
        if (p == Profile.HONEST_WORST && fighting(now)) {
            return 40 + rnd.nextInt(85); // 8-25 FPS
        }
        return 7 + rnd.nextInt(10);
    }

    // ================================================================ server

    private void serverTickRun() {
        serverTick++;
        if (p == Profile.HONEST_WORST) {
            if (rnd.nextDouble() < 1.0 / 800.0) {
                stallUntil = now + 150 + rnd.nextInt(250);
            }
            if (rnd.nextDouble() < 1.0 / 300.0) {
                netStallUntil = now + 200 + rnd.nextInt(400);
            }
        }
        // main thread: world context from the accepted position
        MovementContext c = data.getContext();
        c.sprinting = serverSprint;
        Bench.sample(world, data, serverPos, client);
        c.nearbyPushers = 0;
        if (blocks != null) {
            data.setCollisionSnapshot(dev.prisma.ac.physics.CollisionSnapshot.build(blocks, serverPos[0], serverPos[1],
                    serverPos[2], now, data.getCollisionSnapshot()));
        }

        // opponent: stays 2.6-3.2 from the player (12 at rest), strafe
        double dx = serverPos[0] - ax;
        double dz = serverPos[2] - az;
        double dist = Math.max(0.01, Math.hypot(dx, dz));
        double ux = dx / dist;
        double uz = dz / dist;
        double want = fighting(now) ? 2.6 + rnd.nextDouble() * 0.6 : 12.0;
        double radial = Math.max(-0.25, Math.min(0.25, (dist - want) * 0.3));
        if (--strafeTicks <= 0) {
            strafe = (rnd.nextBoolean() ? 1 : -1) * (0.05 + rnd.nextDouble() * 0.2);
            strafeTicks = 5 + rnd.nextInt(25);
        }
        ax += ux * radial - uz * strafe;
        az += uz * radial + ux * strafe;
        // the center of the arena: the opponent pulls toward the origin
        ax -= ax * 0.01;
        az -= az * 0.01;
        final double sax = ax;
        final double saz = az;
        toClient(now, () -> {
            seenAx = sax;
            seenAz = saz;
        }, false);

        // opponent's hit
        if (attackerCooldown > 0) {
            attackerCooldown--;
        }
        if (fighting(now) && attackerCooldown == 0 && dist <= 3.2 && rnd.nextDouble() < 0.5) {
            // The target stays invulnerable for 10 ticks after a hit (also
            // for 1.8 clients: the invulnerability belongs to the 1.21 server).
            attackerCooldown = legacy ? 10 + rnd.nextInt(3) : 11 + rnd.nextInt(4);
            boolean sprintHit = rnd.nextDouble() < 0.5;
            double strength = sprintHit ? 0.7 : 0.4;
            strength *= 0.9 + rnd.nextDouble() * 0.2;
            double vx = ux * strength;
            double vz = uz * strength;
            double vy = serverGround ? 0.36 + rnd.nextDouble() * 0.04 : -0.25 + rnd.nextDouble() * 0.45;
            result.knockbacks++;
            data.handleServerVelocity(vx, vy, vz);
            if (TELEPORTS && tpCountdown <= 0) {
                tpCountdown = 4 + srnd.nextInt(6);
            }
            if (SFASATE && srnd.nextDouble() < 0.2) {
                // the PING after the knockback arrives before it
                // never before what the server sent before it (TCP), network stalls included
                long late = Math.max(now + latency + 50L * (1 + srnd.nextInt(2)), lastDown);
                lateDown.add(new Packet(late, () -> clientVelocity(vx, vy, vz), true));
            } else {
                toClient(now, () -> clientVelocity(vx, vy, vz), true);
            }
            sendPing();
        }

        // v9.4: explosions (opponent's wind charge under the feet, sometimes
        // two in a row, sometimes with the damage knockback in the same tick
        // like crystals and TNT: first the explosion, then the server velocity)
        boolean explode = explosionFollowUp > 0 && --explosionFollowUp == 0;
        if (explosions() && fighting(now) && xrnd.nextDouble() < 1.0 / 120.0) {
            explode = true;
            if (xrnd.nextDouble() < 0.1) {
                explosionFollowUp = 1 + xrnd.nextInt(2);
            }
        }
        if (explode) {
            double hs = 0.1 + xrnd.nextDouble() * 0.8;
            double ang = Math.atan2(uz, ux) + xrnd.nextGaussian() * 0.4;
            final double ex = Math.cos(ang) * hs;
            final double ez = Math.sin(ang) * hs;
            final double ey = xrnd.nextDouble() < 0.15 ? -0.1 + xrnd.nextDouble() * 0.2 : 0.2 + xrnd.nextDouble() * 0.8;
            result.explosions++;
            data.handleServerExplosion(ex, ey, ez);
            toClient(now, () -> clientExplosion(ex, ey, ez), true);
            sendPing();
            if (xrnd.nextDouble() < 0.2) {
                final double kx = ex + ux * 0.4;
                final double kz = ez + uz * 0.4;
                final double ky = Math.max(ey, 0.4);
                result.knockbacks++;
                data.handleServerVelocity(kx, ky, kz);
                toClient(now, () -> clientVelocity(kx, ky, kz), true);
                sendPing();
            }
        }
        runEnforcements();
        if (tpCountdown > 0 && --tpCountdown == 0) {
            teleportInPlace();
        }
        sendPing();
    }

    /** 0.12.1 (teletrasporti): an in-place teleport, with id and client confirmation as in the real game. */
    private void teleportInPlace() {
        final int id = tpId++;
        // 0.12.1: like the real listener (destination and rotation): PlayerData decides the pause
        data.onTeleportSent(id, serverPos[0], serverPos[1], serverPos[2], false, false, false, 0f, 0f, true, true);
        result.teleports++;
        toClient(now, () -> {
            client.vx = 0.0;
            client.vy = 0.0;
            client.vz = 0.0;
            toServer(now, () -> data.onTeleportConfirm(id));
        }, false);
    }

    /**
     * v9.4: the forced knockback as the plugin does it on the main thread: plan
     * from the accepted position, teleport (the client resets its velocity),
     * then the remaining velocity.
     */
    private void runEnforcements() {
        while (!enforceQueue.isEmpty()) {
            Object[] req = enforceQueue.pollFirst();
            dev.prisma.ac.data.PendingVelocity push = (dev.prisma.ac.data.PendingVelocity) req[0];
            boolean full = (Boolean) req[1];
            dev.prisma.ac.check.combat.KnockbackEnforcer.Plan plan =
                    dev.prisma.ac.check.combat.KnockbackEnforcer.plan(new SimCollider(world), push, full,
                            data.getMoveIndex(), serverPos[0], serverPos[1], serverPos[2], 0.6, 1.8, 0.08);
            if (plan == null) {
                continue;
            }
            final dev.prisma.ac.prediction.KnockbackTrajectory.State end = plan.end;
            result.forcedCorrection += plan.correction;
            result.setbacks++;
            data.getVelocityCheck().onEnforced();
            // 0.12.1: the plugin's teleport has an id and a confirmation like the others
            final int id = tpId++;
            data.onTeleportSent(id, end.x, end.y, end.z, false, false, false, 0f, 0f, true, true);
            toClient(now, () -> {
                client.x = end.x;
                client.y = end.y;
                client.z = end.z;
                client.vx = 0.0;
                client.vy = 0.0;
                client.vz = 0.0;
                client.onGround = end.stopped;
                toServer(now, () -> data.onTeleportConfirm(id));
            }, false);
            sendPing();
            if (!end.stopped && end.vx * end.vx + end.vy * end.vy + end.vz * end.vz > 1.0e-4) {
                data.handleServerVelocity(end.vx, end.vy, end.vz);
                toClient(now, () -> clientVelocity(end.vx, end.vy, end.vz), true);
                sendPing();
            }
        }
    }

    /** The bench world for the forced trajectory. */
    static final class SimCollider implements dev.prisma.ac.prediction.KnockbackTrajectory.Collider {
        private final World world;

        SimCollider(World world) {
            this.world = world;
        }

        @Override
        public double clip(double[] box, int axis, double move) {
            return world.clip(box, axis, move);
        }

        @Override
        public boolean collides(double[] b) {
            return world.collides(b[0] + 1e-7, b[1] + 1e-7, b[2] + 1e-7, b[3] - 1e-7, b[4] - 1e-7, b[5] - 1e-7);
        }

        @Override
        public boolean special(double[] box) {
            return false;
        }
    }

    private void sendPing() {
        int id = data.getTransactions().createForTest();
        data.getTransactions().onPingSent(id);
        data.getBacktrackCheck().onPingSent(Clock.nanos());
        toClient(now, () -> clientPing(id), false);
    }

    // ================================================================ client

    /** 0.12.1 (LB_PINGSPOOF): {instant at which the cheat lets the PING through, id}. */
    private final ArrayDeque<long[]> heldPings = new ArrayDeque<>();

    private void clientPing(int id) {
        if (p == Profile.LB_PINGSPOOF) {
            heldPings.addLast(new long[]{now + 500L, id});
            return;
        }
        pong(id);
    }

    private void pong(int id) {
        toServer(now, () -> {
            long seq = data.getTransactions().onPong(id);
            if (seq >= 0) {
                data.recordPongTick(seq);
                data.getEntityView().onAck(seq);
                data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
            }
        });
    }

    private void clientVelocity(double vx, double vy, double vz) {
        kbArrivalAt = now;
        hurtTime = 10;
        double hk = Math.hypot(vx, vz);
        if (hk >= 0.3 && fighting(now)) {
            travels.add(new double[]{client.x, client.z, vx / hk, vz / hk, 12});
        }
        switch (p) {
            case VEL_0:
                return;
            case DELAY:
                delayed.addLast(new double[]{vx, vy, vz});
                delayTicks = 3;
                return;
            case LAG:
                lagTicks = 5;
                break;
            default:
                break;
        }
        client.vx = vx;
        client.vy = vy;
        client.vz = vz;
        kbJustApplied = true;
        if (p == Profile.VEL_90 || p == Profile.VEL_70) {
            double f = p == Profile.VEL_90 ? 0.9 : 0.7;
            client.vx *= f;
            client.vz *= f;
        } else if (p == Profile.VEL_VERT) {
            client.vx = 0.0;
            client.vz = 0.0;
        }
        // The human jump reset: anticipates the hit with a 40-90 ms error
        // (here we decide now when it "will press", starting from the true
        // arrival instant: a human does not know it, they estimate it from the rhythm).
        if (p == Profile.HONEST_JUMPER) {
            // 0.12: always tries, skilled: 25-45 ms error, short presses
            double sigma = 25 + jrnd.nextInt(20);
            jumpPressAt = now + (long) (jrnd.nextGaussian() * sigma) + 10;
            jumpHold = Math.max(50L, Math.min(150L, Math.round(70 + jrnd.nextGaussian() * 15)));
        } else if (honest() && rnd.nextDouble() < (p == Profile.HONEST_HOPPER ? 0.2 : 0.45)) {
            double sigma = 40 + rnd.nextInt(50);
            jumpPressAt = now + (long) (rnd.nextGaussian() * sigma) + 10;
            // 0.12: the finger stays down 50-200 ms (before: always a single tick)
            jumpHold = Math.max(50L, Math.min(200L, Math.round(95 + jrnd.nextGaussian() * 25)));
        }
    }

    /** v9.4: the explosion is ADDED to the velocity (the cheat removes it or halves it). */
    private void clientExplosion(double vx, double vy, double vz) {
        double f = 1.0;
        if (p == Profile.ANTI_EXPLOSION) {
            return;
        } else if (p == Profile.EXPLOSION_50) {
            f = 0.5;
        }
        client.vx += vx * f;
        client.vy += vy * f;
        client.vz += vz * f;
    }

    private void frame() {
        while (!heldPings.isEmpty() && heldPings.peekFirst()[0] <= now) {
            pong((int) heldPings.pollFirst()[1]);
        }
        if (lagTicks > 0) {
            // velocity lag: everything stays queued until the ticks have passed
            while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                held.addLast(down.pollFirst());
            }
        } else {
            while (!held.isEmpty()) {
                held.pollFirst().action.run();
            }
            while (true) {
                // 0.12.1: in arrival order, as over TCP. Before, the delayed knockbacks (SFASATE) jumped ahead
                // of everything: after a network stall the client applied the knockback before the PING sent BEFORE
                // it, which a real client cannot do (and which pingspoof B recognizes as held PINGs).
                Packet late = null;
                for (Packet lp : lateDown) {
                    if (lp.arrival <= now && (late == null || lp.arrival < late.arrival)) {
                        late = lp;
                    }
                }
                Packet first = down.isEmpty() || down.peekFirst().arrival > now ? null : down.peekFirst();
                if (late != null && (first == null || late.arrival <= first.arrival)) {
                    lateDown.remove(late);
                    late.action.run();
                    continue;
                }
                if (first == null) {
                    break;
                }
                Packet next = down.pollFirst();
                next.action.run();
                if (lagTicks > 0) {
                    // the packet just processed was the knockback: from here on it is held back
                    break;
                }
            }
            if (lagTicks > 0) {
                while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                    held.addLast(down.pollFirst());
                }
            }
        }
        while (nextTickAt <= now) {
            clientTickRun();
            nextTickAt += 50;
        }
    }

    private void clientTickRun() {
        clientTick++;
        long tickTime = nextTickAt;
        if (lagTicks > 0) {
            lagTicks--;
        }
        if (delayTicks > 0 && --delayTicks == 0) {
            while (!delayed.isEmpty()) {
                double[] v = delayed.pollFirst();
                client.vx = v[0];
                client.vy = v[1];
                client.vz = v[2];
                kbJustApplied = true;
            }
        }
        boolean kbTick = kbJustApplied;
        kbJustApplied = false;
        if (kbTick) {
            result.knockbacks += 0;
            if (client.onGround) {
                result.groundKb++;
            }
        }
        if (hurtTime > 0) {
            hurtTime--;
        }
        boolean fight = fighting(tickTime);

        // ---- aim: toward the seen opponent ----
        double dx = seenAx - client.x;
        double dz = seenAz - client.z;
        double dist = Math.hypot(dx, dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)) + rnd.nextGaussian() * 3.0);
        client.yaw = (float) (Math.round(yaw / 0.15) * 0.15);
        client.pitch = (float) (Math.round((5.0 + rnd.nextGaussian() * 3.0) / 0.15) * 0.15);

        // ---- keys ----
        if (--strafeKeyTicks <= 0) {
            strafeKey = rnd.nextInt(3) - 1;
            strafeKeyTicks = 8 + rnd.nextInt(25);
        }
        if (backTicks > 0) {
            backTicks--;
        } else if (fight && rnd.nextDouble() < 0.01) {
            backTicks = 5 + rnd.nextInt(15);
        }
        if (bhopTicks > 0) {
            bhopTicks--;
        } else if (rnd.nextDouble() < (p == Profile.HONEST_HOPPER ? 0.03 : 0.006)) {
            bhopTicks = 20 + rnd.nextInt(60);
        }
        float forward = fight ? (backTicks > 0 ? -1f : (dist > 1.2 ? 1f : 0f)) : (rnd.nextDouble() < 0.7 ? 1f : 0f);
        float strafeIn = strafeKey;
        boolean jump = bhopTicks > 0;
        if (tickTime >= jumpPressAt && tickTime < jumpPressAt + jumpHold) {
            jump = true;
        }
        if (p == Profile.JUMPRESET_BOT && kbTick && client.onGround) {
            jump = true;
        }
        // 0.12: LiquidBounce 0.40 jumps in the first tick with the knockback (hurtTime 9),
        // on the ground; JumpReset only while sprinting and with its Chance, Intave at 50%
        if (kbTick && client.onGround && hurtTime == 9) {
            if ((p == Profile.LB_JUMPRESET && client.sprinting)
                    || (p == Profile.LB_JUMPRESET_70 && client.sprinting && jrnd.nextDouble() < 0.7)
                    || (p == Profile.LB_INTAVE_JR && jrnd.nextDouble() < 0.5)) {
                jump = true;
                result.cheatEvents++;
            }
        }
        boolean sprintKey = forward > 0f;
        if (p == Profile.HONEST_CLICKER) {
            if (tapper == null) {
                tapper = rnd.nextBoolean();
            }
            if (tapper) {
                if (wtapTicks > 0) {
                    wtapTicks--;
                    forward = 0f;
                }
                // without the sprint key: it resumes only by pressing forward again (double tap)
                sprintKey = forward > 0f && lastForward <= 0f;
            }
            lastForward = forward;
        }
        Client.Input in = Client.Input.of(forward, strafeIn, jump, sprintKey);

        // ---- hits (before movement, like handleKeybinds) ----
        if (myCooldown > 0) {
            myCooldown--;
        }
        int attacks = 0;
        boolean charged = legacy || myCooldown == 0;
        boolean trade = fight && dist <= 3.0 && charged
                && rnd.nextDouble() < (p == Profile.HONEST_TRADER ? 0.5 : 0.25);
        if (trade) {
            attacks = 1;
            myCooldown = legacy ? 2 : 12 + rnd.nextInt(3);
        }
        if (p == Profile.REDUCE_3 && kbTick && fight) {
            attacks = 3;
        }
        if (p == Profile.INTAVE && hurtTime >= 5 && hurtTime <= 7 && fight && dist <= 3.0) {
            attacks = Math.max(attacks, 1);
        }
        int swings = 0;
        if (p == Profile.HONEST_CLICKER && fight) {
            // 0.12.1: 0, 1 or 2 clicks in the tick; out of reach they are misses (they reset the charge too)
            double r = rnd.nextDouble();
            int clicks = r < 0.3 ? 0 : (r < 0.8 ? 1 : 2);
            if (dist <= 3.0) {
                attacks = clicks;
            } else {
                swings = clicks;
            }
        }
        for (int i = 0; i < attacks; i++) {
            boolean sprintNow = client.sprinting;
            // 0.12.1: the second hit of the same tick is uncharged (the first reset the charge): no x0.6
            if (sprintNow && (legacy || (charged && i == 0) || p == Profile.REDUCE_3)) {
                if (i == 0) {
                    result.sprintHits++;
                }
                if (p != Profile.KEEPSPRINT) {
                    client.vx *= 0.6;
                    client.vz *= 0.6;
                    client.sprinting = false;
                    if (p == Profile.HONEST_CLICKER && Boolean.TRUE.equals(tapper)) {
                        wtapTicks = 1 + rnd.nextInt(3);
                    }
                }
            } else if (p == Profile.REDUCE_3 && kbTick) {
                // the cheat puts sprint back and redoes the hit
                client.vx *= 0.6;
                client.vz *= 0.6;
            }
            if (p == Profile.INTAVE && hurtTime >= 5 && hurtTime <= 7) {
                client.vx *= 0.6;
                client.vz *= 0.6;
                result.cheatEvents++;
            }
        }
        if (attacks > 0 && kbTick) {
            result.trades++;
        }
        if (attacks > 0) {
            // the hit resets the charge (vanilla), the cheat's one too
            myCooldown = legacy ? 2 : 12 + rnd.nextInt(3);
        } else if (swings > 0 && !legacy) {
            myCooldown = 12 + rnd.nextInt(3);
        }

        // ---- physics ----
        boolean groundBefore = client.onGround;
        client.tick(in);
        for (java.util.Iterator<double[]> it = travels.iterator(); it.hasNext(); ) {
            double[] t = it.next();
            if (--t[4] <= 0) {
                result.travel += (client.x - t[0]) * t[2] + (client.z - t[1]) * t[3];
                result.travelCount++;
                it.remove();
            }
        }
        if (kbTick && client.jumpedThisTick && groundBefore) {
            result.exactJumps++;
        }

        // ---- packets ----
        final int sendAttacks = attacks;
        final int sendSwings = swings;
        final boolean sprintState = client.sprinting;
        final boolean sprintChanged = client.sprinting != lastSentSprint;
        lastSentSprint = client.sprinting;
        final float fIn = in.forward;
        final float sIn = in.strafe;
        final boolean jIn = in.jump;
        final boolean inputChanged = fIn != lastInF || sIn != lastInS || jIn != lastInJ;
        lastInF = fIn;
        lastInS = sIn;
        lastInJ = jIn;
        final double px = client.x;
        final double py = client.y;
        final double pz = client.z;
        final boolean ground = client.onGround;
        final boolean coll = client.horizontalCollision;
        final float sy = client.yaw;
        final float sp = client.pitch;
        final boolean modern = !legacy;
        toServer(tickTime, () -> {
            for (int i = 0; i < sendAttacks; i++) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, ATTACKER));
                data.getCriticalsCheck().onAttackPacket(ATTACKER);
                data.handleAttack(ATTACKER);
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                data.onSwingPacket();
            }
            for (int i = 0; i < sendSwings; i++) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                data.onSwingPacket();
            }
            MovementContext c = data.getContext();
            if (modern && inputChanged) {
                c.inputForward = fIn;
                c.inputSideways = sIn;
                c.inputJump = jIn;
                c.inputKnown = true;
                // 0.12: like the real PLAYER_INPUT (sprint key = forward)
                data.getSuperKnockbackCheck().onInput(fIn, fIn > 0f);
                data.getJumpResetCheck().onInput(jIn);
            }
            if (sprintChanged) {
                c.packetSprinting = sprintState;
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, sprintState ? 1 : 0));
            }
            boolean same = data.isSamePacketPosition(px, py, pz);
            data.handleTickPacket(false);
            if (!same) {
                data.countMovePacket();
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            c.yaw = sy;
            c.pitch = sp;
            c.yawKnown = true;
            if (!same) {
                data.rememberPacketPosition(px, py, pz);
                data.handleMovement(py, px, pz, ground, coll);
                serverPos[0] = px;
                serverPos[1] = py;
                serverPos[2] = pz;
                serverGround = ground;
            }
            serverSprint = sprintState;
            data.handleRotation(new Vec2f(sy, sp));
            if (modern) {
                data.onTickEnd();
            }
        });
    }

    // =====================================================================

    /** Only these profiles (bench arguments); empty = all. "traiettoria" = only the trajectory. */
    static final java.util.Set<String> ONLY = new java.util.HashSet<>();

    public static void main(String[] args) {
        for (String a : args) {
            ONLY.add(a.toUpperCase(java.util.Locale.ROOT));
        }
        FISICA = ONLY.remove("FISICA");
        SFASATE = ONLY.remove("SFASATE");
        TELEPORTS = ONLY.remove("TELETRASPORTI");
        int failures = verify();
        System.out.println(failures == 0 ? "\nVELOCITY: ALL OK" : "\nVELOCITY: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }

    static int verify() {
        int failures = verifyTrajectory();
        int[][] nets = {{20, 5}, {80, 30}, {180, 100}};
        int seeds = 6;
        int seconds = 300;
        System.out.println("\nVELOCITY - " + seeds + " sessions of " + seconds + " s per profile, version and network (ms, one way)");
        System.out.println("version: 1.21 = tick end and keys; 1.8 = ViaVersion (no tick, no keys, no cooldown)");
        System.out.println("push = forced pushes executed (teleports, v9.4); displ = mean displacement along the knockback 12 ticks later (blocks)");
        System.out.println("JR = jumpreset (0.12, jump key: robotic attempts/attempts), SK = superknockback");
        System.out.printf("%-6s %-15s %-5s %-9s %5s %5s %5s %5s %5s %5s %4s %4s %5s %6s %6s %5s %6s %6s %s%n", "", "profile", "", "network",
                "A", "B", "C", "D", "E", "KS", "JR", "SK", "push", "other", "kb", "expl", "trades", "displ", "sessions caught");
        if (ONLY.contains("TRAIETTORIA")) {
            return failures;
        }
        for (Profile p : Profile.values()) {
            if (!ONLY.isEmpty() && !ONLY.contains(p.name())) {
                continue;
            }
            for (boolean legacy : new boolean[]{false, true}) {
                for (int[] net : nets) {
                    int a = 0, b = 0, c = 0, d = 0, e = 0, ks = 0, other = 0, kb = 0, trades = 0, caught = 0;
                    int jr = 0, sk = 0, jrTried = 0, jrRobot = 0;
                    int expl = 0, forced = 0, requests = 0, travelN = 0;
                    double travel = 0.0;
                    double wa = 0, wb = Double.NEGATIVE_INFINITY, wk = Double.NEGATIVE_INFINITY, we = 0;
                    int gj = 0, ej = 0;
                    String sample = "";
                    String physics = "";
                    String physicsSample = "";
                    Map<String, Integer> others = new LinkedHashMap<>();
                    for (int s = 0; s < seeds; s++) {
                        Result r = new VelocitySim(p, legacy, 97L * s + net[0] * 13L + p.ordinal() * 7L + (legacy ? 9000 : 0),
                                net[0], net[1]).run(seconds);
                        a += r.flag("velocity A");
                        b += r.flag("velocity B");
                        c += r.flag("velocity C");
                        d += r.flag("velocity D");
                        e += r.flag("velocity E");
                        ks += r.flag("keepsprint");
                        jr += r.flag("jumpreset");
                        sk += r.flag("superknockback");
                        jrTried += r.jrAttempts;
                        jrRobot += r.jrRobotic;
                        for (Map.Entry<String, Integer> en : r.flags.entrySet()) {
                            if (!en.getKey().startsWith("velocity") && !en.getKey().equals("keepsprint")
                                    && !en.getKey().equals("jumpreset") && !en.getKey().equals("superknockback")
                                    && !IGNORED.contains(en.getKey())) {
                                other += en.getValue();
                                others.merge(en.getKey(), en.getValue(), Integer::sum);
                            }
                        }
                        kb += r.knockbacks;
                        trades += r.trades;
                        expl += r.explosions;
                        forced += r.setbacks;
                        requests += r.requests;
                        travel += r.travel;
                        travelN += r.travelCount;
                        wa = Math.max(wa, r.worstA);
                        wb = Math.max(wb, r.worstB);
                        wk = Math.max(wk, r.worstKs);
                        we = Math.max(we, r.worstE);
                        gj += r.groundKbJudged;
                        ej += r.exactJudged;
                        if (sample.isEmpty()) {
                            sample = r.sample;
                        }
                        if (physics.isEmpty()) {
                            physics = r.physics;
                        }
                        if (physicsSample.isEmpty()) {
                            physicsSample = r.physicsSample;
                        }
                        if (caughtBy(p, r)) {
                            caught++;
                        }
                    }
                    boolean ok;
                    String expect;
                    if (p.name().startsWith("HONEST")) {
                        ok = a + b + c + d + e + ks + jr + sk + forced + requests == 0 && !others.containsKey("pingspoof");
                        expect = "(honest: 0 expected)";
                    } else if (required(p, legacy) && net[0] <= 80) {
                        ok = caught >= seeds - 1
                                && (!setbackExpected(p) || forced > 0 || ONLY.contains("NOSETBACK"));
                        expect = setbackExpected(p) ? "(to catch and force)" : "(to catch)";
                    } else {
                        ok = true;
                        expect = "(not required)";
                    }
                    if (!ok) {
                        failures++;
                    }
                    System.out.printf("%-6s %-15s %-5s %-9s %5d %5d %5d %5d %5d %5d %4d %4d %5d %6d %6d %5d %6d %6.2f %d/%d %s%s%n",
                            ok ? "OK" : "ERROR", p, legacy ? "1.8" : "1.21", net[0] + "+-" + net[1],
                            a, b, c, d, e, ks, jr, sk, forced, other, kb, expl, trades,
                            travelN == 0 ? 0.0 : travel / travelN,
                            caught, seeds, expect, others.isEmpty() ? "" : " others=" + others);
                    if (!ok && !sample.isEmpty()) {
                        System.out.println("       e.g. " + sample);
                    }
                    if (FISICA && !legacy) {
                        System.out.println("       exact engine: " + physics);
                        if (!physicsSample.isEmpty()) {
                            System.out.println("       physics e.g. " + physicsSample);
                        }
                    }
                    if (p.name().startsWith("HONEST") || MARGINS) {
                        System.out.printf("       worst: A %.4f  B %.4f  E %.4f  KS %.4f   exact jumps %d/%d on the ground"
                                        + "   robotic jump resets %d/%d attempts%n",
                                wa, wb, we, wk, ej, gj, jrRobot, jrTried);
                    } else if (p.name().startsWith("LB_") || p == Profile.JUMPRESET_BOT) {
                        System.out.printf("       robotic jump resets %d/%d attempts, exact jumps %d/%d on the ground%n",
                                jrRobot, jrTried, ej, gj);
                    }
                }
            }
        }
        return failures;
    }

    /** Profiles for which the forced knockback must trigger (clear-cut antiknockback). */
    private static boolean setbackExpected(Profile p) {
        switch (p) {
            case VEL_70:
            case VEL_0:
            case VEL_VERT:
            case ANTI_EXPLOSION:
                return true;
            default:
                return false;
        }
    }

    // =====================================================================
    //  v9.4: the forced trajectory against the client physics
    // =====================================================================

    /**
     * The trajectory of the forced knockback must NEVER carry further
     * than the vanilla client without keys (same start, same world): walls,
     * steps, edges, ceilings, random worlds. And on flat ground it must match.
     */
    static int verifyTrajectory() {
        int failures = 0;
        System.out.println("TRAJECTORY OF THE FORCED PUSH against the vanilla client without keys");
        // 1) flat: same trajectory until landing
        {
            World w = new World().floor(-30, 30, -30, 30, 63, "STONE");
            double[] err = compare(w, 0.0, 64.0, 0.0, 0.42, 0.4, 0.13, true, 20, true);
            boolean ok = err[0] < 0.01 && err[2] >= 5;
            failures += ok ? 0 : 1;
            System.out.printf("%-6s flat, knockback on the ground: deviation %.5f in %d ticks (along the push %.3f)%n",
                    ok ? "OK" : "ERROR", err[0], (int) err[2], err[3]);
            double[] air = compare(w, 0.0, 66.0, 0.0, -0.3, 0.1, 0.35, false, 20, true);
            ok = air[0] < 0.01;
            failures += ok ? 0 : 1;
            System.out.printf("%-6s flat, knockback in the air: deviation %.5f in %d ticks%n", ok ? "OK" : "ERROR", air[0], (int) air[2]);
        }
        // 2) random worlds: never beyond the client (walls, half blocks, holes, ceilings)
        Random rnd = new Random(4242L);
        int worlds = 400;
        int over = 0;
        double worst = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < worlds; i++) {
            World w = new World().floor(-12, 12, -12, 12, 63, "STONE");
            for (int k = 0; k < 40; k++) {
                int bx = rnd.nextInt(17) - 8;
                int bz = rnd.nextInt(17) - 8;
                if (Math.abs(bx) <= 1 && Math.abs(bz) <= 1) {
                    continue;
                }
                int kind = rnd.nextInt(4);
                if (kind == 0) {
                    w.block(bx, 64, bz, "STONE");
                    if (rnd.nextBoolean()) {
                        w.block(bx, 65, bz, "STONE");
                    }
                } else if (kind == 1) {
                    w.slab(bx, 64, bz);
                } else if (kind == 2) {
                    w.block(bx, 66 + rnd.nextInt(2), bz, "STONE"); // ceiling
                } else {
                    w.block(bx, 64, bz, "STONE");
                }
            }
            double ang = rnd.nextDouble() * Math.PI * 2;
            double h = 0.2 + rnd.nextDouble() * 0.9;
            double vy = rnd.nextBoolean() ? 0.36 + rnd.nextDouble() * 0.06 : -0.3 + rnd.nextDouble() * 1.2;
            boolean ground = vy > 0.3 && rnd.nextBoolean();
            double y0 = ground ? 64.0 : 64.0 + rnd.nextDouble() * 0.8;
            double[] r = compare(w, 0.0, y0, 0.0, Math.cos(ang) * h, vy, Math.sin(ang) * h, ground,
                    1 + rnd.nextInt(20), rnd.nextBoolean());
            if (Double.isNaN(r[1])) {
                continue;
            }
            worst = Math.max(worst, r[1]);
            if (r[1] > 0.01) {
                over++;
            }
        }
        boolean ok = over == 0;
        failures += ok ? 0 : 1;
        System.out.printf("%-6s %d random worlds: the forced trajectory beyond the client in %d (worst %+.4f blocks)%n",
                ok ? "OK" : "ERROR", worlds, over, worst);
        return failures;
    }

    /**
     * Compares the forced trajectory with the client without keys.
     * @return {position offset, excess along the knockback (trajectory - client), ticks, along the knockback}
     */
    private static double[] compare(World w, double x, double y, double z, double vx, double vy, double vz,
                                    boolean ground, int ticks, boolean full) {
        dev.prisma.ac.prediction.KnockbackTrajectory.State end = dev.prisma.ac.prediction.KnockbackTrajectory
                .simulate(new SimCollider(w), x, y, z, vx, vy, vz, ground, 0.6, 1.8, 0.08, ticks, 20, full);
        if (end == null) {
            return new double[]{Double.NaN, Double.NaN, 0, 0};
        }
        Client c = new Client(w, x, y, z);
        c.onGround = ground;
        c.vx = vx;
        c.vy = vy;
        c.vz = vz;
        Client.Input none = Client.Input.of(0f, 0f, false, false);
        for (int t = 0; t < end.ticks; t++) {
            c.tick(none);
        }
        double h = Math.hypot(vx, vz);
        double ux = vx / h;
        double uz = vz / h;
        double alongT = (end.x - x) * ux + (end.z - z) * uz;
        double alongC = (c.x - x) * ux + (c.z - z) * uz;
        double err = Math.sqrt((end.x - c.x) * (end.x - c.x) + (end.y - c.y) * (end.y - c.y)
                + (end.z - c.z) * (end.z - c.z));
        return new double[]{err, alongT - alongC, end.ticks, alongT};
    }

    /** Checks that the bench does not model (aim and hit geometry: here the hits do not aim). */
    private static final java.util.Set<String> IGNORED = new java.util.HashSet<>(java.util.Arrays.asList(
            "triggerbot", "backtrack", "hitbox", "killaura", "autoclicker", "reach", "handnoclip", "aimtarget",
            // 0.12.1: the bench aim is independent noise on every tick (+-3 degrees): with many hits
            // (HONEST_CLICKER) every now and then it draws a "snap and return" that a real mouse does not make
            "silentaura"));

    private static boolean caughtBy(Profile p, Result r) {
        switch (p) {
            case ANTI_EXPLOSION:
            case EXPLOSION_50:
                return r.flag("velocity E") > 0;
            case KEEPSPRINT:
                return r.flag("keepsprint") > 0;
            case JUMPRESET_BOT:
                return r.flag("velocity D") + r.flag("jumpreset") > 0;
            case LB_JUMPRESET:
            case LB_JUMPRESET_70:
            case LB_INTAVE_JR:
                return r.flag("jumpreset") > 0;
            case LAG:
                return r.flag("velocity C") > 0;
            case LB_PINGSPOOF:
                // caught by pingspoof, and velocity silent: it takes all the knockbacks
                return r.flag("pingspoof") > 0 && r.flag("velocity A") + r.flag("velocity B") + r.flag("velocity D") == 0;
            case REDUCE_3:
            case INTAVE:
                return r.flag("velocity A") + r.flag("velocity B") > 0;
            default:
                return r.flag("velocity A") + r.flag("velocity B") + r.flag("velocity C") + r.flag("velocity D") > 0;
        }
    }

    /** Which cheats must be caught (and with which client version). */
    private static boolean required(Profile p, boolean legacy) {
        switch (p) {
            case VEL_90:
            case VEL_70:
            case VEL_0:
            case VEL_VERT:
            case REDUCE_3:
            case DELAY:
                return true;
            case KEEPSPRINT:
            case ANTI_EXPLOSION:
            case EXPLOSION_50:
                return true;
            case INTAVE:
                // with 1.8 the hits come thick and fast and the airborne ticks to
                // judge are few: caught often, not always
                return !legacy;
            case LB_PINGSPOOF:
            case LAG:
            case JUMPRESET_BOT:
            case LB_JUMPRESET:
            case LB_JUMPRESET_70:
            case LB_INTAVE_JR:
                return !legacy;
            default:
                return false;
        }
    }
}
