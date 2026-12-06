package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.HitboxResolver;
import dev.prisma.ac.data.AttackInfo;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Bench for REACH B (the hitbox the client was showing): server, network and client
 * simulated to the millisecond, like the backtrack bench.
 *
 * The opponent stays at 2.7-3.6 blocks (the edge of the range, where
 * reach matters), strafes, backs off and takes knockback. The client
 * interpolates it in 3 steps, aims with an oscillating error and hits when the
 * ray from the view enters the hitbox within ITS range: 3.0 for the
 * legit players, 3.1 / 3.1-3.3 random (Raven, always on) / 3.5 for cheats.
 *
 * Two clients: 1.21.2+ (real tick end) and 1.8 through ViaVersion (no
 * tick end: the movement sent every tick acts as the clock; the ray's hitbox
 * is expanded by 0.1 and positions arrive in 1/32 of a block).
 *
 * Only with {@code -Dreach.extra=true} (the factory run does not change): the "smart" reach and the enlarged
 * hitboxes of a description of the modules ({@link Variant}, no client code), standing still and
 * with an attacker that runs; reach A and the hitbox verdict of the plugin's listener are redone here on the hits.
 */
public final class ReachSim {

    /**
     * An opt-in run. {@code smart} &gt; 0: the "smart" reach of the description, at most that value, only
     * while running ({@link #smartReach}); {@code width} and {@code height}: the hitbox the client draws, as a share
     * of the real one, centered; {@code wide}: the aim of who uses a bigger hitbox, loose in yaw and in pitch;
     * {@code running}: the attacker runs ({@link #RUN} blocks per tick, turning slowly toward the target it sees, plus
     * a strafe up to 0.1 within a block of the run) and the target runs with the run, drawn as far as when standing
     * still.
     */
    static final class Variant {
        final String name;
        final double smart;
        final double width;
        final double height;
        final boolean wide;
        final boolean running;

        Variant(String name, double smart, double width, double height, boolean wide, boolean running) {
            this.name = name;
            this.smart = smart;
            this.width = width;
            this.height = height;
            this.wide = wide;
            this.running = running;
        }
    }

    enum Profile {
        HONEST, HONEST_LOWFPS, HONEST_WORST, REACH_31, REACH_RAVEN, REACH_35, HITBOX_02
    }

    private static final int TARGET = 42;
    static double HITBOX_EXTRA = 0.2;
    private static final double EYE = 1.62;
    /** How fast the attacker runs in the running runs, blocks per tick. */
    private static final double RUN = 0.26;

    static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    static final class Result {
        int flags;
        int hitboxFlags;
        int attacks;
        int longAttacks;
        double worst = Double.NEGATIVE_INFINITY;
        String sample = "";
        // opt-in runs
        int flagsA;
        /** Hits whose ray missed the real hitbox (the enlarged one took them). */
        int outside;
        int hitboxJudged;
        /** Hits the listener's hitbox verdict sees more than 0.08 outside the box (maxMiss). */
        int hitboxOver;
    }

    private final Profile p;
    private final boolean legacy;
    /**
     * -Dreach.old=true: the modern runs become a 1.21.1 client (protocol 767): no tick end, a packet only when the
     * rotation changes, the server closes the tick on each movement packet.
     */
    static final boolean OLD_CLIENT = Boolean.getBoolean("reach.old");
    private float sentYaw = Float.NaN;
    private float sentPitch = Float.NaN;
    private final Random rnd;
    private final int latency;
    private final int jitter;
    private final PlayerData data;
    private final Result result = new Result();

    private long now;
    // server
    private double tx = 0.0;
    private double tz = 3.2;
    private double kbx;
    private double kbz;
    private double strafe = 0.15;
    private int strafeTicks = 10;
    private double want = 3.0;
    private int wantTicks;
    private long serverTick;
    private double sentX;
    private double sentZ;
    private long stallUntil;
    private boolean pendingKnockback;
    private final java.util.Map<Integer, Long> pingSent = new java.util.HashMap<>();
    // network
    private final ArrayDeque<Packet> down = new ArrayDeque<>();
    private final ArrayDeque<Packet> up = new ArrayDeque<>();
    private long lastDown;
    private long lastUp;
    private long netStallUntil;
    // client
    private final double[] disp = new double[3];
    private final double[] lerp = new double[3];
    private int steps;
    private final double[] base = new double[3];
    private float yaw;
    private float pitch;
    private double aimErr;
    private double aimVel;
    private long clientTick;
    private long lastClick = -100;
    private long nextTickAt;
    private boolean firstMove = true;
    // the opt-in run (null in the factory run), the attacker (client: position at the tick start and last
    // movement; server: last position received), the target where the server has it, its speed as drawn
    private final Variant variant;
    private final Random rndA;
    private double atkX;
    private double atkZ;
    private double atkVx;
    private double atkVz;
    private double strafeA;
    private int strafeTicksA;
    // where the run is (without the strafe), its direction and the strafe's offset from it
    private double runX;
    private double runZ;
    private double runDirX;
    private double runDirZ = 1.0;
    private double side;
    private double serverAtkX;
    private double serverAtkZ;
    private double curX;
    private double curZ;
    private double prevDispX = Double.NaN;
    private double prevDispZ;
    private double dispVx;
    private double dispVz;
    private double pitchErr;
    private double pitchVel;

    private ReachSim(Profile p, boolean legacy, long seed, int latency, int jitter) {
        this(p, null, legacy, seed, latency, jitter);
    }

    private ReachSim(Profile p, Variant variant, boolean legacy, long seed, int latency, int jitter) {
        this.p = p;
        this.variant = variant;
        this.rndA = new Random(seed * 31L + 204L);
        this.legacy = legacy;
        this.rnd = new Random(seed);
        this.latency = latency;
        this.jitter = jitter;
        Check.testSink = (check, info) -> {
            if (check.getName().equals("reach") && info.startsWith("B:")) {
                result.flags++;
                if (result.sample.isEmpty()) {
                    result.sample = info;
                }
            } else if (check.getName().equals("hitbox")) {
                result.hitboxFlags++;
                if (result.sample.isEmpty()) {
                    result.sample = "hitbox " + info;
                }
            } else if (check.getName().equals("reach") && info.startsWith("A:")) {
                result.flagsA++;
            }
        };
        this.data = new PlayerData(new UUID(41L, seed), "reach");
        data.setEntityId(7);
        data.setClientProtocol(legacy ? 47 : OLD_CLIENT ? 767 : 774);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrEntityRange = 3.0;
        c.attrAttackSpeed = legacy ? 1024.0 : 1.6;
    }

    private boolean honest() {
        return p.name().startsWith("HONEST");
    }

    private double reachNow() {
        switch (p) {
            case REACH_31:
                return 3.1;
            case REACH_RAVEN:
                return 3.1 + rnd.nextDouble() * 0.2;
            case REACH_35:
                return 3.5;
            default:
                return 3.0;
        }
    }

    private boolean fighting(long t) {
        long cycle = (t - 1_000_000L) % 37_000L;
        return t - 1_000_000L >= 12_000L && cycle >= 12_000L;
    }

    private void toClient(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastDown);
        if (arrival < netStallUntil) {
            arrival = netStallUntil + rnd.nextInt(5);
        }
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
        sentX = tx;
        sentZ = tz;
        disp[0] = tx; disp[1] = 64; disp[2] = tz;
        lerp[0] = tx; lerp[1] = 64; lerp[2] = tz;
        base[0] = tx; base[1] = 64; base[2] = tz;
        Bersaglio.spawn(data.getEntityView(), TARGET, tx, 64, tz, 0);
        if (variant != null) {
            // the positions sent to the client, for the hitbox verdict (as the plugin's tracker)
            data.onTrackedSpawn(TARGET, tx, 64, tz);
            curX = tx;
            curZ = tz;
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
        result.worst = data.getReachCheck().getWorstB();
        Check.testSink = null;
        Clock.release();
        return result;
    }

    private long frameLength() {
        boolean lowFps = (p == Profile.HONEST_LOWFPS || p == Profile.HONEST_WORST) && fighting(now);
        if (lowFps) {
            return 40 + rnd.nextInt(p == Profile.HONEST_WORST ? 85 : 30);
        }
        return 7 + rnd.nextInt(10);
    }

    // ------------------------------------------------------------------ server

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
        double dist = Math.max(0.01, Math.hypot(tx, tz));
        double ux = tx / dist;
        double uz = tz / dist;
        if (pendingKnockback) {
            kbx += ux * 0.45;
            kbz += uz * 0.45;
            pendingKnockback = false;
        }
        if (--wantTicks <= 0) {
            want = fighting(now) ? 2.7 + rnd.nextDouble() * 0.9 : 12.0;
            wantTicks = 10 + rnd.nextInt(40);
        }
        double radial = Math.max(-0.22, Math.min(0.22, (want - dist) * 0.25));
        if (--strafeTicks <= 0) {
            strafe = (rnd.nextBoolean() ? 1 : -1) * (0.05 + rnd.nextDouble() * 0.2);
            strafeTicks = 5 + rnd.nextInt(20);
        }
        tx += ux * radial - uz * strafe + kbx;
        tz += uz * radial + ux * strafe + kbz;
        kbx *= 0.6;
        kbz *= 0.6;
        // PING
        int id = data.getTransactions().createForTest();
        data.getTransactions().onPingSent(id);
        final long sentNanos = Clock.nanos();
        data.getBacktrackCheck().onPingSent(sentNanos);
        toClient(now, () -> clientPing(id));
        final long seq = data.getTransactions().lastSentSeq();
        double px = tx;
        double pz = tz;
        if (variant != null && variant.running) {
            // the target runs with the attacker's run (not with its strafe), ahead by the delay of the
            // network and of the interpolation, so that the client draws it as far as when standing still
            double lead = RUN * (latency + jitter / 2.0 + 125.0) / 50.0;
            px = tx + runX + runDirX * lead;
            pz = tz + runZ + runDirZ * lead;
        }
        // tracker
        if (serverTick % 60 == 0) {
            final double ax = px;
            final double az = pz;
            sentX = px;
            sentZ = pz;
            data.getEntityView().onAbsolute(TARGET, ax, 64, az, seq, false);
            if (variant != null) {
                data.onTrackedMove(TARGET, ax, 64, az, false, false, false);
            }
            toClient(now, () -> clientPos(ax, az, true));
        } else if (serverTick % 2 == 0) {
            final double ddx = Math.round((px - sentX) * 4096.0) / 4096.0;
            final double ddz = Math.round((pz - sentZ) * 4096.0) / 4096.0;
            sentX += ddx;
            sentZ += ddz;
            data.getEntityView().onRelativeMove(TARGET, ddx, 0, ddz, seq);
            if (variant != null) {
                data.onTrackedMove(TARGET, ddx, 0, ddz, true, true, true);
            }
            toClient(now, () -> clientPos(ddx, ddz, false));
        }
        if (variant != null) {
            curX = px;
            curZ = pz;
            if (serverTick % 2 == 0) {
                // the plugin's task: the target's center every 2 ticks, for reach A
                data.pushTargetPosition(TARGET, px, 64.9, pz);
            }
        }
    }

    // ------------------------------------------------------------------ client

    private void clientPing(int id) {
        toServer(now, () -> {
            long seq = data.getTransactions().onPong(id);
            if (seq >= 0) {
                data.recordPongTick(seq);
                data.getEntityView().onAck(seq);
                data.getBacktrackCheck().onAck(data.getTransactions().ackedSentNanos());
            }
        });
    }

    private void clientPos(double a, double b, boolean absolute) {
        if (absolute) {
            base[0] = a;
            base[2] = b;
        } else {
            base[0] += a;
            base[2] += b;
        }
        double bx = base[0];
        double bz = base[2];
        if (legacy) {
            // ViaVersion: 1.8 receives positions in 1/32 of a block
            bx = Math.round(bx * 32.0) / 32.0;
            bz = Math.round(bz * 32.0) / 32.0;
        }
        lerp[0] = bx;
        lerp[2] = bz;
        steps = 3;
    }

    private void frame() {
        while (!down.isEmpty() && down.peekFirst().arrival <= now) {
            down.pollFirst().action.run();
        }
        while (nextTickAt <= now) {
            clientTickRun();
            nextTickAt += 50;
        }
    }

    private void clientTickRun() {
        clientTick++;
        double cx = disp[0];
        double cz = disp[2];
        if (variant != null) {
            // the target's speed as drawn, from the last tick
            if (!Double.isNaN(prevDispX)) {
                dispVx = disp[0] - prevDispX;
                dispVz = disp[2] - prevDispZ;
            }
            prevDispX = disp[0];
            prevDispZ = disp[2];
            cx -= atkX;
            cz -= atkZ;
        }
        double dist = Math.max(0.01, Math.hypot(cx, cz));
        double half = Math.toDegrees(Math.atan2(0.3, dist));
        // those using expanded hitboxes aim "wide": the hit goes through anyway
        double noise = p == Profile.HITBOX_02 || variant != null && variant.wide ? 0.75 : 0.25;
        aimVel += -0.25 * aimErr - 0.3 * aimVel + rnd.nextGaussian() * half * noise;
        aimErr += aimVel;
        yaw = (float) (Math.toDegrees(Math.atan2(-cx, cz)) + aimErr);
        pitch = (float) Math.toDegrees(Math.atan2(EYE - 1.0, dist));
        if (variant != null && variant.wide) {
            // loose in pitch too, as much as in yaw
            pitchVel += -0.25 * pitchErr - 0.3 * pitchVel + rndA.nextGaussian() * half * noise;
            pitchErr += pitchVel;
            pitch = (float) (Math.toDegrees(Math.atan2(EYE - 1.0, dist)) + pitchErr);
        }

        double reach = reachNow();
        double grow = (legacy ? 0.1 : 0.0) + (p == Profile.HITBOX_02 ? HITBOX_EXTRA : 0.0);
        double hitAt;
        boolean outside = false;
        if (variant == null) {
            hitAt = ray(yaw, pitch, box(disp[0], disp[2]), grow);
        } else {
            // from where the attacker stands, against the hitbox it draws
            hitAt = rayFrom(atkX, atkZ, yaw, pitch, scaledBox(disp[0], disp[2], variant.width, variant.height), grow);
            if (variant.smart > 0.0) {
                reach = smartReach(yaw);
            }
            outside = rayFrom(atkX, atkZ, yaw, pitch, box(disp[0], disp[2]), grow) > reach;
        }
        boolean on = hitAt <= reach;
        boolean charged = clientTick - lastClick >= (legacy ? 2 : 13);
        boolean attack = fighting(now) && charged && on && rnd.nextDouble() < (legacy ? 0.45 : 0.6);
        if (attack) {
            lastClick = clientTick;
            result.attacks++;
            if (hitAt > 3.0) {
                result.longAttacks++;
            }
            if (outside) {
                result.outside++;
            }
        }
        // the hit started from the tick start; then the attacker runs at the target it sees
        final double feetX = atkX;
        final double feetZ = atkZ;
        final boolean running = variant != null && variant.running;
        if (running) {
            // the run turns slowly toward the target it sees; the strafe stays within a block of it
            double rx = disp[0] - atkX;
            double rz = disp[2] - atkZ;
            double rd = Math.max(0.01, Math.hypot(rx, rz));
            runDirX += (rx / rd - runDirX) * 0.1;
            runDirZ += (rz / rd - runDirZ) * 0.1;
            double norm = Math.max(1e-6, Math.hypot(runDirX, runDirZ));
            runDirX /= norm;
            runDirZ /= norm;
            runX += runDirX * RUN;
            runZ += runDirZ * RUN;
            if (--strafeTicksA <= 0) {
                strafeA = (rndA.nextBoolean() ? 1 : -1) * rndA.nextDouble() * 0.1;
                strafeTicksA = 5 + rndA.nextInt(20);
            }
            if (Math.abs(side + strafeA) > 1.0) {
                strafeA = -strafeA;
            }
            side += strafeA;
            double nx = runX - runDirZ * side;
            double nz = runZ + runDirX * side;
            atkVx = nx - atkX;
            atkVz = nz - atkZ;
            atkX = nx;
            atkZ = nz;
        }
        final double newX = atkX;
        final double newZ = atkZ;
        final boolean sendAttack = attack;
        final boolean sendFirst = firstMove;
        final float sy = yaw;
        final float sp = pitch;
        final boolean sendMove = running || legacy || !OLD_CLIENT || sendFirst || sy != sentYaw || sp != sentPitch;
        if (sendMove) {
            sentYaw = sy;
            sentPitch = sp;
        }
        firstMove = false;
        toServer(now, () -> {
            if (sendAttack) {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET));
                data.handleAttack(TARGET);
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                pendingKnockback = true;
                if (variant != null) {
                    attackContext();
                }
            }
            if (!sendMove) {
                return; // 1.21.1 standing still: nothing closes this tick
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            if (running) {
                data.handleMovement(64.0, newX, newZ, true);
                serverAtkX = newX;
                serverAtkZ = newZ;
            } else if (sendFirst) {
                data.handleMovement(64.0, 0.0, 0.0, true);
            }
            data.handleRotation(new Vec2f(sy, sp));
            if (sendAttack && variant != null) {
                judgeHitbox(sy, sp, feetX, feetZ);
            }
            if (legacy) {
                data.onLegacyTick();
            } else if (OLD_CLIENT) {
                data.onPacketMove();
            } else {
                data.onTickEnd();
            }
        });
        // interpolation step, after the hit
        if (steps > 0) {
            disp[0] += (lerp[0] - disp[0]) / steps;
            disp[2] += (lerp[2] - disp[2]) / steps;
            steps--;
        }
    }

    /**
     * The "smart" reach of the description, only while the attacker runs (more than 0.1 blocks per tick)
     * within 25 degrees of where it looks: the attacker's speed along the look (at most 0.28) plus the target's
     * (at most 0.3) if the target moves too, else the attacker's (at most 0.5); at most +0.5 and at most the set value.
     */
    private double smartReach(float yawDeg) {
        double speed = Math.hypot(atkVx, atkVz);
        if (speed <= 0.1) {
            return 3.0;
        }
        double lx = -Math.sin(Math.toRadians(yawDeg));
        double lz = Math.cos(Math.toRadians(yawDeg));
        double along = atkVx * lx + atkVz * lz;
        if (along < speed * Math.cos(Math.toRadians(25.0))) {
            return 3.0;
        }
        double extra = Math.hypot(dispVx, dispVz) > 0.1
                ? Math.min(0.28, along) + Math.min(0.3, Math.abs(dispVx * lx + dispVz * lz))
                : along;
        return Math.min(variant.smart, 3.0 + Math.min(0.5, extra));
    }

    /**
     * What the plugin's listener (WorldListener) gives reach A when the hit lands: the distance from the
     * eyes to the target's feet now, or to its center in the last 8 samples if closer.
     */
    private void attackContext() {
        double ey = 64.0 + EYE;
        double raw = Math.sqrt((curX - serverAtkX) * (curX - serverAtkX) + (64.0 - ey) * (64.0 - ey)
                + (curZ - serverAtkZ) * (curZ - serverAtkZ));
        double best = raw;
        for (double[] past : data.getTargetHistory()) {
            if (past == null || (int) past[0] != TARGET) {
                continue;
            }
            double dx = past[1] - serverAtkX;
            double dy = past[2] - ey;
            double dz = past[3] - serverAtkZ;
            best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        data.handleAttackContext(new AttackInfo(best, raw, true, data.getTransactionPing(), "VISIBLE", ""));
    }

    /**
     * The hitbox verdict of the plugin's listener (WorldListener): the view of the hit's tick, from the
     * position the hit started from, against the boxes the client could draw (0.6 x 1.8), margin 0.03. Only where
     * the plugin has them: 1.21.2+ clients.
     */
    private void judgeHitbox(float yaw, float pitch, double x, double z) {
        PlayerData.AttackStamp stamp = data.findAttackStamp(TARGET);
        if (stamp == null || stamp.displayCenters == null || stamp.displayCenters.isEmpty()) {
            return;
        }
        List<double[]> boxes = new ArrayList<>(stamp.displayCenters.size());
        for (double[] c : stamp.displayCenters) {
            boxes.add(new double[]{c[0] - 0.3, c[1], c[2] - 0.3, c[0] + 0.3, c[1] + 1.8, c[2] + 0.3});
        }
        List<float[]> rotations = java.util.Collections.singletonList(new float[]{yaw, pitch});
        double[] eyes = {EYE};
        double miss = HitboxResolver.miss(x, 64.0, z, eyes, rotations, boxes, 0.03, 7.0);
        if (miss == Double.MAX_VALUE) {
            return;
        }
        double exact = miss <= 0.0 ? HitboxResolver.miss(x, 64.0, z, eyes, rotations, boxes, 0.0, 7.0) : miss + 0.03;
        result.hitboxJudged++;
        if (miss > 0.08) {
            result.hitboxOver++;
        }
        data.getHitboxCheck().judge(miss, exact);
    }

    private static double[] box(double x, double z) {
        return new double[]{x - 0.3, 64.0, z - 0.3, x + 0.3, 65.8, z + 0.3};
    }

    /** The box the client draws, {@code w} and {@code h} times the real one, centered. */
    private static double[] scaledBox(double x, double z, double w, double h) {
        return new double[]{x - 0.3 * w, 64.9 - 0.9 * h, z - 0.3 * w, x + 0.3 * w, 64.9 + 0.9 * h, z + 0.3 * w};
    }

    /** Entry distance of the ray into the expanded box of m, or infinity. */
    private static double ray(float yaw, float pitch, double[] b, double m) {
        return rayFrom(0.0, 0.0, yaw, pitch, b, m);
    }

    /** The same from the eyes of a player standing at x, z. */
    private static double rayFrom(double x, double z, float yaw, float pitch, double[] b, double m) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(pitch);
        double[] d = {-Math.sin(rad) * Math.cos(prad), -Math.sin(prad), Math.cos(rad) * Math.cos(prad)};
        double[] o = {x, 64.0 + EYE, z};
        double tMin = 0.0;
        double tMax = 8.0;
        for (int axis = 0; axis < 3; axis++) {
            double lo = b[axis] - m;
            double hi = b[axis + 3] + m;
            if (Math.abs(d[axis]) < 1e-9) {
                if (o[axis] < lo || o[axis] > hi) {
                    return Double.MAX_VALUE;
                }
                continue;
            }
            double t1 = (lo - o[axis]) / d[axis];
            double t2 = (hi - o[axis]) / d[axis];
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return Double.MAX_VALUE;
            }
        }
        return tMin;
    }

    // =====================================================================

    /**
     * {@code -Dreach.extra=true} (with {@code -Dreach.old=true} for the 1.21.1 client): the honest player,
     * the "smart" reach and the enlarged hitboxes, standing still and running, on the factory networks and clients.
     * Numbers only: nothing here is a requirement yet.
     */
    static void extraRuns() {
        int[][] nets = {{20, 5}, {80, 30}, {180, 100}};
        int seeds = Integer.getInteger("reach.extra.semi", 6);
        int seconds = 300;
        List<Variant> variants = new ArrayList<>();
        for (boolean running : new boolean[]{false, true}) {
            if (running) {
                variants.add(new Variant("HONEST", 0.0, 1.0, 1.0, false, true));
                for (double smart : new double[]{3.1, 3.3, 3.5}) {
                    variants.add(new Variant("SMART_" + Math.round(smart * 10), smart, 1.0, 1.0, false, true));
                }
            }
            variants.add(new Variant("HONEST_LARGO", 0.0, 1.0, 1.0, true, running));
            for (double f : new double[]{1.1, 1.2, 1.3}) {
                variants.add(new Variant("HITBOX_" + Math.round(f * 100), 0.0, f, f, true, running));
            }
            variants.add(new Variant("HITBOX_200_150", 0.0, 2.0, 1.5, true, running));
        }
        System.out.println("SMART REACH AND HITBOX - " + seeds + " sessions of " + seconds + " s per row, client and network");
        System.out.println("A, B: reach flags; hitbox: flags; out: hits with the ray outside the real hitbox; over/judged:"
                + " hits the listener sees over 0.08, of those judged; caught: sessions with a flag (reach A or B for SMART,"
                + " hitbox for HITBOX, any flag for the honest ones)");
        System.out.printf("%-5s %-15s %-6s %-9s %5s %5s %6s %6s %7s %6s %13s %9s %s%n", "scene", "profile", "client",
                "network", "A", "B", "hitbox", "hits", "over 3", "out", "over/judged", "worst", "caught");
        for (int v = 0; v < variants.size(); v++) {
            Variant variant = variants.get(v);
            for (boolean legacy : new boolean[]{false, true}) {
                for (int[] net : nets) {
                    int flagsA = 0, flagsB = 0, hb = 0, attacks = 0, longAttacks = 0, outside = 0, over = 0;
                    int judged = 0, caught = 0;
                    double worst = Double.NEGATIVE_INFINITY;
                    for (int s = 0; s < seeds; s++) {
                        Result r = new ReachSim(Profile.HONEST, variant, legacy,
                                53L * s + net[0] * 11L + 900L + v * 3L + (legacy ? 7000 : 0), net[0], net[1]).run(seconds);
                        flagsA += r.flagsA;
                        flagsB += r.flags;
                        hb += r.hitboxFlags;
                        attacks += r.attacks;
                        longAttacks += r.longAttacks;
                        outside += r.outside;
                        over += r.hitboxOver;
                        judged += r.hitboxJudged;
                        worst = Math.max(worst, r.worst);
                        boolean flagged = variant.smart > 0.0 ? r.flagsA + r.flags > 0
                                : variant.name.startsWith("HITBOX") ? r.hitboxFlags > 0
                                : r.flagsA + r.flags + r.hitboxFlags > 0;
                        if (flagged) {
                            caught++;
                        }
                    }
                    System.out.printf("%-5s %-15s %-6s %-9s %5d %5d %6d %6d %7d %6d %6d/%-6d %9.4f %d/%d%n",
                            variant.running ? "run" : "still", variant.name,
                            legacy ? "1.8" : OLD_CLIENT ? "1.21.1" : "1.21", net[0] + "+-" + net[1], flagsA, flagsB, hb,
                            attacks, longAttacks, outside, over, judged, worst, caught, seeds);
                }
            }
        }
    }

    public static void main(String[] args) {
        if (Boolean.getBoolean("reach.extra")) {
            extraRuns();
            return;
        }
        int[][] nets = {{20, 5}, {80, 30}, {180, 100}};
        int seeds = 6;
        int seconds = 300;
        int failures = 0;
        System.out.println("REACH B - " + seeds + " sessions of " + seconds + " s per profile, client and network (ms, one way)");
        System.out.printf("%-6s %-14s %-5s %-9s %6s %6s %7s %8s %9s %s%n", "", "profile", "", "network", "flagB",
                "hitbox", "hits", "over 3", "worst", "sessions caught");
        for (Profile p : Profile.values()) {
            for (boolean legacy : new boolean[]{false, true}) {
                for (int[] net : nets) {
                    int flags = 0, hb = 0, attacks = 0, longAttacks = 0, caught = 0;
                    double worst = Double.NEGATIVE_INFINITY;
                    String sample = "";
                    for (int s = 0; s < seeds; s++) {
                        Result r = new ReachSim(p, legacy, 53L * s + net[0] * 11L + p.ordinal() * 3L + (legacy ? 7000 : 0),
                                net[0], net[1]).run(seconds);
                        flags += r.flags;
                        hb += r.hitboxFlags;
                        attacks += r.attacks;
                        longAttacks += r.longAttacks;
                        worst = Math.max(worst, r.worst);
                        if (p == Profile.HITBOX_02 ? r.hitboxFlags > 0 : r.flags > 0) {
                            caught++;
                        }
                        if (sample.isEmpty()) {
                            sample = r.sample;
                        }
                    }
                    boolean ok;
                    String expect;
                    if (p.name().startsWith("HONEST")) {
                        ok = flags == 0 && hb == 0;
                        expect = "(honest: 0 expected)";
                    } else if (p == Profile.HITBOX_02) {
                        // Hitbox +0.2 (Raven) with "wide" aim: it shows up mostly
                        // as reach (the expanded edge is closer). From +0.5
                        // upward the hitbox check also catches it on 1.8 clients.
                        ok = true;
                        expect = "(not required)";
                    } else if (p != Profile.REACH_31 && net[0] <= 80 && (legacy || !OLD_CLIENT || net[1] <= 5)) {
                        ok = caught >= seeds - 1;
                        expect = "(to be caught)";
                    } else {
                        ok = true;
                        expect = "(not required)";
                    }
                    if (!ok) {
                        failures++;
                    }
                    System.out.printf("%-6s %-14s %-5s %-9s %6d %6d %7d %8d %9.4f %d/%d %s%n", ok ? "OK" : "ERROR", p,
                            legacy ? "1.8" : OLD_CLIENT ? "1.21.1" : "1.21", net[0] + "+-" + net[1], flags, hb, attacks, longAttacks, worst,
                            caught, seeds, expect);
                    if (!ok && !sample.isEmpty()) {
                        System.out.println("       e.g. " + sample);
                    }
                }
            }
        }
        System.out.println(failures == 0 ? "\nREACH: ALL OK" : "\nREACH: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }
}
