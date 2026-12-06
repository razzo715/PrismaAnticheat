package sim;

import dev.prisma.ac.check.Check;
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
 * Bench for the BACKTRACK check: server, network and client simulated to the millisecond.
 *
 * <ul>
 *   <li><b>server</b>: 20 ticks per second (with occasional stalls), one PING
 *       per tick, the opponent's movement every 2 ticks (relative,
 *       quantized to 1/4096) and a sync every 60. The opponent
 *       fights: it approaches, strafes, and every hit it takes pushes it
 *       back (knockback). Fights (25 s) alternate with rest
 *       (12 s, the opponent moves away).</li>
 *   <li><b>network</b>: latency and jitter in both directions, guaranteed
 *       ordering; in the "hard" honest runs also random network stalls
 *       (200-600 ms).</li>
 *   <li><b>client</b>: runs in FRAMES (variable FPS: in the "slow" honest runs
 *       8-25 FPS in combat, 60+ at rest), processes packets every
 *       frame and answers PINGs immediately, runs ticks when it is time, interpolates
 *       the opponent in 3 steps, aims at the opponent it sees and hits with
 *       full cooldown.</li>
 *   <li><b>legacy backtrack</b>: if the crosshair is not on the opponent but is on
 *       one of its positions shown in the last N ms, it hits anyway;</li>
 *   <li><b>modern backtrack</b>: while the opponent (at 2.5-6 blocks) moves
 *       away, the client only processes packets that arrived at least N
 *       ms ago; when it stops, it processes them all at once.</li>
 * </ul>
 */
public final class BacktrackSim {

    enum Profile {
        HONEST, HONEST_LOWFPS, HONEST_SPIKES, HONEST_WORST,
        LEGACY_150, LEGACY_300, HISTORY_300, MODERN_150, MODERN_250
    }

    private static final int TARGET = 42;
    static boolean DEBUG = false;
    static final java.util.ArrayDeque<String> TRACE = new java.util.ArrayDeque<>();

    private void trace(String line) {
        if (DEBUG) {
            TRACE.addLast(now + " " + line);
            while (TRACE.size() > 60) {
                TRACE.removeFirst();
            }
        }
    }
    private static final double RANGE = 3.0;
    private static final double EYE = 1.62;

    static final class Packet {
        final long arrival;
        final Runnable action;
        /** Opponent position (legacy backtrack holds back only these). */
        final boolean entity;

        Packet(long arrival, Runnable action, boolean entity) {
            this.arrival = arrival;
            this.action = action;
            this.entity = entity;
        }
    }

    static final class Result {
        int flagsA;
        int flagsB;
        int attacks;
        int staleAttacks;
        int holdAttacks;
        /** Hits from an honest client that the check saw as "clearly outside" the shown hitbox. */
        int honestOffHits;
    }

    // ---- run state (one at a time) ----
    private final Profile p;
    /** true = 1.8 combat (no cooldown, 7-10 CPS), false = 1.9+ with the sword. */
    private final boolean noCooldown;
    private final Random rnd;
    private final int latency;
    private final int jitter;
    private final PlayerData data;
    private final Result result = new Result();
    private final List<String> flags = new ArrayList<>();

    private long now;
    // server
    private double tx = 0.0;
    private double tz = 8.0;
    private double kbx;
    private double kbz;
    private double strafe = 0.2;
    private int strafeTicks = 10;
    /** Remaining retreat ticks (the opponent runs away or makes room). */
    private int retreatTicks;
    private long serverTick;
    private long pingSeq;
    private double sentX;
    private double sentZ;
    private long stallUntil;
    private final java.util.Map<Long, Long> pingSentAt = new java.util.HashMap<>();
    private boolean pendingKnockback;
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
    private final ArrayDeque<double[]> shown = new ArrayDeque<>();
    private float yaw;
    private float pitch;
    private double aimErr;
    private double aimVel;
    private long clientTick;
    private long lastClick = -100;
    private long nextTickAt;
    private boolean firstMove = true;
    /**
     * -Dbacktrack.old=true: a 1.21.1 client (protocol 767): no tick end, a packet only when the rotation changes,
     * the server closes the tick on each movement packet (only A judges these clients).
     */
    static final boolean OLD_CLIENT = Boolean.getBoolean("backtrack.old");
    private float sentYaw = Float.NaN;
    private float sentPitch = Float.NaN;
    private double lastShownDist = 99;
    private boolean holding;

    private BacktrackSim(Profile p, boolean noCooldown, long seed, int latency, int jitter) {
        this.p = p;
        this.noCooldown = noCooldown;
        this.rnd = new Random(seed);
        this.latency = latency;
        this.jitter = jitter;
        Check.testSink = (check, info) -> {
            if (check.getName().equals("backtrack")) {
                flags.add(info);
            }
        };
        this.data = new PlayerData(new UUID(11L, seed), "bt");
        if (OLD_CLIENT) {
            this.data.setClientProtocol(767);
        }
        data.setEntityId(7);
        MovementContext c = data.getContext();
        c.attributesKnown = true;
        c.attrEntityRange = RANGE;
        c.attrAttackSpeed = noCooldown ? 1024.0 : 1.6;
    }

    private boolean honest() {
        return p.name().startsWith("HONEST");
    }

    private boolean fighting(long t) {
        // 12 s of initial rest, then 25 s of combat and 12 of rest
        long cycle = (t - 1_000_000L) % 37_000L;
        return t - 1_000_000L >= 12_000L && cycle >= 12_000L;
    }

    private void toClient(long at, Runnable r) {
        toClient(at, r, false);
    }

    private void toClient(long at, Runnable r, boolean entity) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastDown);
        if (arrival < netStallUntil) {
            arrival = netStallUntil + rnd.nextInt(5);
        }
        lastDown = arrival;
        down.addLast(new Packet(arrival, r, entity));
    }

    private void toServer(long at, Runnable r) {
        long arrival = Math.max(at + latency + rnd.nextInt(jitter + 1), lastUp);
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
        sentX = tx;
        sentZ = tz;
        disp[0] = tx; disp[1] = 64; disp[2] = tz;
        lerp[0] = tx; lerp[1] = 64; lerp[2] = tz;
        base[0] = tx; base[1] = 64; base[2] = tz;
        Bersaglio.spawn(data.getEntityView(), TARGET, tx, 64, tz, 0);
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
        result.flagsA = (int) flags.stream().filter(f -> f.startsWith("A:")).count();
        result.flagsB = (int) flags.stream().filter(f -> f.startsWith("B:")).count();
        Check.testSink = null;
        return result;
    }

    private long frameLength() {
        boolean lowFps = (p == Profile.HONEST_LOWFPS || p == Profile.HONEST_WORST) && fighting(now);
        if (lowFps) {
            // 8-25 FPS in combat
            return 40 + rnd.nextInt(p == Profile.HONEST_WORST ? 85 : 30);
        }
        return 7 + rnd.nextInt(10); // 60-140 FPS
    }

    // ------------------------------------------------------------------ server

    private void serverTickRun() {
        serverTick++;
        boolean spikes = p == Profile.HONEST_SPIKES || p == Profile.HONEST_WORST;
        if (spikes && rnd.nextDouble() < 1.0 / 800.0) {
            stallUntil = now + 150 + rnd.nextInt(250); // the server stalls
        }
        if (spikes && rnd.nextDouble() < 1.0 / 300.0) {
            netStallUntil = now + 200 + rnd.nextInt(400); // the network stalls
        }
        // opponent movement
        double dx = tx;
        double dz = tz;
        double dist = Math.max(0.01, Math.hypot(dx, dz));
        double ux = dx / dist;
        double uz = dz / dist;
        if (pendingKnockback) {
            kbx += ux * 0.45;
            kbz += uz * 0.45;
            pendingKnockback = false;
        }
        double want = fighting(now) ? 2.3 : 12.0;
        double radial = Math.max(-0.22, Math.min(0.22, (want - dist) * 0.25));
        // In combat it retreats every now and then (makes room, runs away, looks for the
        // next hit): that is where backtrack is useful.
        if (fighting(now)) {
            if (retreatTicks <= 0 && rnd.nextDouble() < 0.02) {
                retreatTicks = 15 + rnd.nextInt(30);
            }
            if (retreatTicks > 0) {
                retreatTicks--;
                radial = dist < 5.5 ? 0.12 + rnd.nextDouble() * 0.1 : 0.0;
            }
        }
        if (--strafeTicks <= 0) {
            strafe = (rnd.nextBoolean() ? 1 : -1) * (0.1 + rnd.nextDouble() * 0.15);
            strafeTicks = 5 + rnd.nextInt(20);
        }
        tx += ux * radial - uz * strafe + kbx;
        tz += uz * radial + ux * strafe + kbz;
        kbx *= 0.6;
        kbz *= 0.6;
        // PING
        final long seq = ++pingSeq;
        pingSentAt.put(seq, now * 1_000_000L);
        data.getBacktrackCheck().onPingSent(now * 1_000_000L);
        toClient(now, () -> clientPing(seq));
        // tracker
        if (serverTick % 60 == 0) {
            final double ax = tx;
            final double az = tz;
            sentX = tx;
            sentZ = tz;
            data.getEntityView().onAbsolute(TARGET, ax, 64, az, pingSeq, false);
            toClient(now, () -> clientPos(ax, az, true), true);
        } else if (serverTick % 2 == 0) {
            final double ddx = Math.round((tx - sentX) * 4096.0) / 4096.0;
            final double ddz = Math.round((tz - sentZ) * 4096.0) / 4096.0;
            sentX += ddx;
            sentZ += ddz;
            data.getEntityView().onRelativeMove(TARGET, ddx, 0, ddz, pingSeq);
            trace("S move seq " + pingSeq + " -> " + String.format("%.3f,%.3f", sentX, sentZ));
            toClient(now, () -> clientPos(ddx, ddz, false), true);
        }
    }

    // ------------------------------------------------------------------ client

    private void clientPing(long seq) {
        trace("C ping " + seq);
        final Long sent = pingSentAt.remove(seq);
        // the client answers IMMEDIATELY, in the frame where it processes the PING
        toServer(now, () -> {
            trace("S pong " + seq);
            data.getEntityView().onAck(seq);
            if (sent != null) {
                data.getBacktrackCheck().onAck(sent);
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
        lerp[0] = base[0];
        lerp[2] = base[2];
        steps = 3;
        trace("C pos -> " + String.format("%.3f,%.3f", base[0], base[2]));
    }

    private int holdMs() {
        switch (p) {
            case MODERN_150:
            case LEGACY_150:
                return 150;
            case MODERN_250:
            case LEGACY_300:
                return p == Profile.LEGACY_300 ? 300 : 250;
            default:
                return 0;
        }
    }

    /** The held-back opponent positions (legacy), in order of arrival. */
    private final ArrayDeque<Packet> heldEntity = new ArrayDeque<>();

    private void frame() {
        // modern backtrack: holds back packets while the opponent moves away
        int hold = holdMs();
        double shownDist = Math.hypot(disp[0], disp[2]);
        if (hold > 0) {
            holding = fighting(now) && shownDist > 2.5 && shownDist < 6.0 && shownDist > lastShownDist - 0.01;
        }
        boolean legacy = p == Profile.LEGACY_150 || p == Profile.LEGACY_300;
        if (legacy) {
            // Legacy: everything passes immediately (PINGs included), except the positions
            // of the opponent, which stay "hold" ms behind.
            while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                Packet next = down.pollFirst();
                if (next.entity) {
                    heldEntity.addLast(next);
                } else {
                    next.action.run();
                }
            }
            long entityCutoff = holding ? now - hold : now;
            while (!heldEntity.isEmpty() && heldEntity.peekFirst().arrival <= entityCutoff) {
                heldEntity.pollFirst().action.run();
            }
        } else {
            long cutoff = holding ? now - hold : now;
            while (!down.isEmpty() && down.peekFirst().arrival <= cutoff) {
                down.pollFirst().action.run();
            }
        }
        while (nextTickAt <= now) {
            clientTickRun();
            nextTickAt += 50;
        }
    }

    private void clientTickRun() {
        clientTick++;
        lastShownDist = Math.hypot(disp[0], disp[2]);
        // aim: follows the shown position, with an oscillating error
        double cx = disp[0];
        double cz = disp[2];
        double dist = Math.max(0.01, Math.hypot(cx, cz));
        double half = Math.toDegrees(Math.atan2(0.3, dist));
        aimVel += -0.25 * aimErr - 0.3 * aimVel + rnd.nextGaussian() * half * 0.25;
        aimErr += aimVel;
        yaw = (float) (Math.toDegrees(Math.atan2(-cx, cz)) + aimErr);
        pitch = (float) Math.toDegrees(Math.atan2(EYE - 1.0, dist));

        trace("C tick " + clientTick + " disp " + String.format("%.3f,%.3f", disp[0], disp[2]) + " steps " + steps);
        double[] now0 = box(disp[0], disp[2]);
        boolean on = hits(now0);
        boolean stale = false;
        int legacy = p == Profile.HISTORY_300 ? 6 : 0;
        if (!on && legacy > 0) {
            int age = 0;
            for (double[] old : shown) {
                if (++age > legacy) {
                    break;
                }
                if (hits(box(old[0], old[1]))) {
                    stale = true;
                    break;
                }
            }
        }
        shown.addFirst(new double[]{disp[0], disp[2]});
        while (shown.size() > 10) {
            shown.removeLast();
        }
        boolean charged = clientTick - lastClick >= (noCooldown ? 2 : 13);
        boolean attack = fighting(now) && charged && (on || stale) && rnd.nextDouble() < (noCooldown ? 0.45 : 0.6);
        if (attack) {
            lastClick = clientTick;
            result.attacks++;
            if (!on) {
                result.staleAttacks++;
            }
            if (holding) {
                result.holdAttacks++;
            }
        }
        final boolean sendAttack = attack;
        final boolean sendFirst = firstMove;
        final boolean trueOn = on;
        final double tdx = disp[0];
        final double tdz = disp[2];
        final int tsteps = steps;
        final float sy = yaw;
        final float sp = pitch;
        final boolean sendMove = !OLD_CLIENT || sendFirst || sy != sentYaw || sp != sentPitch;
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
                if (honest() && trueOn && (!OLD_CLIENT || data.isTickViewSettled()) && offForCheck(sy, sp)) {
                    result.honestOffHits++;
                    if (DEBUG) {
                        StringBuilder sb = new StringBuilder("OUT t=" + now + " true x,z=" + String.format("%.3f,%.3f", tdx, tdz)
                                + " steps=" + tsteps + " stallServer=" + (now - stallUntil) + " stallNet=" + (now - netStallUntil)
                                + " cand:");
                        for (double[] b : data.getEntityView().candidates().get(TARGET)) {
                            sb.append(String.format(" (%.3f,%.3f)", (b[0] + b[3]) / 2, (b[2] + b[5]) / 2));
                        }
                        System.out.println(sb);
                        for (String line : TRACE) {
                            System.out.println("   " + line);
                        }
                    }
                }
            }
            if (!sendMove) {
                return; // 1.21.1 standing still: nothing closes this tick
            }
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            if (sendFirst) {
                data.handleMovement(64.0, 0.0, 0.0, true);
            }
            data.handleRotation(new Vec2f(sy, sp));
            double[] ml = data.getEntityView().debugLate(TARGET);
            trace("S tickend model late " + (ml == null ? "-" : String.format("%.3f,%.3f", ml[0], ml[2])));
            if (OLD_CLIENT) {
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

    private static double[] box(double x, double z) {
        return new double[]{x - 0.3, 64.0, z - 0.3, x + 0.3, 65.8, z + 0.3};
    }

    private boolean hits(double[] b) {
        return ray(yaw, pitch, b, 0.0) <= RANGE;
    }

    /** Entry distance of the ray into the expanded box of m, or infinity. */
    private static double ray(float yaw, float pitch, double[] b, double m) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(pitch);
        double[] d = {-Math.sin(rad) * Math.cos(prad), -Math.sin(prad), Math.cos(rad) * Math.cos(prad)};
        double[] o = {0.0, 64.0 + EYE, 0.0};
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

    /** Does the check's view say "clearly outside" (0.1) for all the candidates? */
    private boolean offForCheck(float y, float pch) {
        List<double[]> boxes = data.getEntityView().candidates().get(TARGET);
        if (boxes == null) {
            return false;
        }
        for (double[] b : boxes) {
            if (ray(y, pch, b, 0.1) <= RANGE + 0.1) {
                return false;
            }
        }
        return true;
    }

    // =====================================================================

    public static void main(String[] args) {
        int failures = verify();
        System.out.println(failures == 0 ? "\nBACKTRACK: ALL OK" : "\nBACKTRACK: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }

    static int verify() {
        int[][] nets = {{20, 5}, {80, 30}, {180, 100}};
        int seeds = 6;
        int seconds = 300;
        int failures = 0;
        System.out.println("BACKTRACK - " + seeds + " sessions of " + seconds + " s per profile, style and network (ms, one way)");
        System.out.println("honest: normal FPS, FPS 13-25 in combat, network and server stalls, all together");
        System.out.println("style: 1.9 = sword with the cooldown, 1.8 = no cooldown (7-10 CPS)");
        System.out.printf("%-6s %-14s %-4s %-9s %6s %6s %7s %7s %7s %6s %s%n", "", "profile", "", "network", "flagA",
                "flagB", "hits", "stale", "held", "out", "sessions caught");
        for (Profile p : Profile.values()) {
            for (boolean nocd : new boolean[]{false, true}) {
                for (int[] net : nets) {
                    int fa = 0;
                    int fb = 0;
                    int attacks = 0;
                    int stale = 0;
                    int held = 0;
                    int off = 0;
                    int caught = 0;
                    for (int s = 0; s < seeds; s++) {
                        Result r = new BacktrackSim(p, nocd, 31L * s + net[0] * 7L + p.ordinal() + (nocd ? 5000 : 0),
                                net[0], net[1]).run(seconds);
                        fa += r.flagsA;
                        fb += r.flagsB;
                        attacks += r.attacks;
                        stale += r.staleAttacks;
                        held += r.holdAttacks;
                        off += r.honestOffHits;
                        if (r.flagsA + r.flagsB > 0) {
                            caught++;
                        }
                    }
                    boolean ok;
                    String expect;
                    if (p.name().startsWith("HONEST")) {
                        ok = fa == 0 && fb == 0 && off == 0;
                        expect = "(honest: 0 expected)";
                    } else if ((p == Profile.LEGACY_300 || p == Profile.MODERN_250 && !OLD_CLIENT) && net[0] <= 80) {
                        // 1.21.1: B (the held connection) stays with the real tick end, only A judges
                        // the two to catch: on normal networks almost always
                        ok = caught >= seeds - 1;
                        expect = "(to catch)";
                    } else {
                        ok = true;
                        expect = "(not required)";
                    }
                    if (!ok) {
                        failures++;
                    }
                    System.out.printf("%-6s %-14s %-4s %-9s %6d %6d %7d %7d %7d %6d %d/%d %s%n", ok ? "OK" : "ERROR", p,
                            nocd ? "1.8" : "1.9", net[0] + "+-" + net[1], fa, fb, attacks, stale, held, off, caught, seeds, expect);
                }
            }
        }
        return failures;
    }
}
