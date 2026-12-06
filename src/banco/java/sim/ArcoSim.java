package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.ProjectileAimCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.12.1: bench of {@code projectileaim}, ballistic aim with the bow.
 *
 * <p>One shooter with a bow against one player target, through the same network as {@code AuraSim}: latency with
 * jitter in both directions, a ping every server tick, the target's position every 2 server ticks (absolute every
 * 60) and the client's 3-step interpolation. The bow is drawn with a USE_ITEM and released with RELEASE_USE before
 * the tick's movement packet, as the client does: the server shoots with the rotation of the tick before.
 *
 * <p>The trajectory here is the bench's own: the arrow is flown tick by tick (move, then drag 0.99, then gravity
 * 0.05) and the low arc found by scan and bisection, independent of the check's closed form.
 *
 * <h3>Humans</h3>
 * They see the target as the client draws it, late by a reaction of 3-6 ticks, and its velocity averaged over 4
 * ticks. The lead is guessed (a gain on the velocity times the flight time), the arc learned (a pitch error that
 * grows with the arc), and the hand follows with tremor; the release comes when the hand is on its own aim.
 * <ul>
 *   <li>AVG, GOOD, EXPERT: three levels of the same hand (EXPERT is a very good player: lead gain 1.0 +- 0.1,
 *       0.3 degrees of yaw error per shot).</li>
 *   <li>MOD: a trajectory preview mod, so the arc is exact; the lead is still by eye.</li>
 *   <li>ANTICIPATOR: a GOOD hand that reads the target: on 70% of the shots it aims at where the target really
 *       will be (the server's future path), and it releases 1-2 ticks after a change of direction.</li>
 *   <li>CLOSE: GOOD at 6-14 blocks (under the check's minimum distance).</li>
 * </ul>
 *
 * <h3>Aimbots</h3>
 * <ul>
 *   <li>EXACT: the exact solution from the drawn target, lead from the last tick's velocity; per session the display
 *       before or after the interpolation step, lead 3D or horizontal, shooter's movement compensated or not.
 *       Releases at 21-23 ticks of draw, 1-4 ticks between shots.</li>
 *   <li>NOISE03, NOISE08: EXACT plus a random error (standard deviation 0.3 and 0.8 degrees per axis).</li>
 *   <li>NOLEAD: the exact arc on the target as drawn, no lead (not caught by design).</li>
 *   <li>SNAP: a GOOD hand, and on the tick before the release the exact rotation (silent).</li>
 *   <li>V3_EYES: lead from the velocity over 3 ticks, aimed at the eyes.</li>
 *   <li>SIMPLE: the vacuum parabola (no drag), flight time distance / 3.</li>
 * </ul>
 * All rotations go through the mouse's quantum (GCD), the aimbots' too.
 *
 * <p>Usage: {@code [sessions] [seconds] [profiles]} (default 10 x 120 s, all profiles), or
 * {@code info PROFILE MOTION PING [sessions]} for the check's traces.
 */
public final class ArcoSim {

    enum Profile {
        AVG(true), GOOD(true), EXPERT(true), MOD(true), ANTICIPATOR(true), CLOSE(true),
        EXACT(false), NOISE03(false), NOISE08(false), NOLEAD(false), SNAP(false), V3_EYES(false), SIMPLE(false);

        final boolean human;

        Profile(boolean human) {
            this.human = human;
        }
    }

    enum Motion { STILL, STRAIGHT, STRAFE, RHYTHM, JUMP }

    private static final int SELF_ID = 7;
    private static final int TARGET_ID = 42;
    private static final double EYE = 1.62;
    private static final double SPEED = 3.0;
    private static final double GRAVITY = 0.05;
    private static final double DRAG = 0.99;
    private static final double GROUND = 64.0;
    private static final int[] LATENCIES = {20, 86, 150, 300};

    private static final Pattern A_LINE = Pattern.compile("(?:scarto mediano|median error) ([0-9.]+)");
    private static final Pattern AGAIN = Pattern.compile("(?:scelta di prima|previous choice) ([0-9.]+)");
    private static final Pattern B_LINE = Pattern.compile("(?:nuova direzione|new direction) (\\d+)/(\\d+)");

    /** info mode: the check's flags and traces. */
    static volatile BiConsumer<String, String> infoSink;
    static volatile Consumer<String> traceSink;

    static final class Result {
        final Map<String, Integer> flags = new TreeMap<>();
        int fired;
        int hits;
        int judged;
        int moving;
        final List<Double> withLead = new ArrayList<>();
        final List<Double> windows = new ArrayList<>();
        final List<Double> again = new ArrayList<>();
        final List<Double> costs = new ArrayList<>();
        final List<int[]> flips = new ArrayList<>();
        long nanos;
        long maxNanos;
        int timed;

        int projectile() {
            return flags.getOrDefault("projectileaim", 0);
        }
    }

    /** How a human aims. */
    private static final class Skill {
        final double gainMean;
        final double gainSd;
        final double yawSd;
        final double pitchAbs;
        final double pitchPct;
        final double tremor;
        final int delayMin;
        final int delayMax;

        Skill(double gainMean, double gainSd, double yawSd, double pitchAbs, double pitchPct, double tremor,
              int delayMin, int delayMax) {
            this.gainMean = gainMean;
            this.gainSd = gainSd;
            this.yawSd = yawSd;
            this.pitchAbs = pitchAbs;
            this.pitchPct = pitchPct;
            this.tremor = tremor;
            this.delayMin = delayMin;
            this.delayMax = delayMax;
        }

        static Skill of(Profile p) {
            switch (p) {
                case AVG:
                    return new Skill(0.65, 0.3, 1.2, 0.8, 0.06, 0.2, 4, 6);
                case EXPERT:
                    return new Skill(1.0, 0.1, 0.3, 0.2, 0.015, 0.06, 3, 4);
                case MOD:
                    return new Skill(0.9, 0.15, 0.5, 0.1, 0.0, 0.12, 3, 5);
                default:
                    return new Skill(0.9, 0.18, 0.6, 0.4, 0.03, 0.12, 3, 5);
            }
        }
    }

    /** The mouse: follows its aim with a gain, the aim's own speed, and tremor. */
    private static final class Hand {
        double yaw;
        double pitch;
        double kp;
        double kv;
        double tremor;

        void step(double wantYaw, double wantPitch, double rateYaw, double ratePitch, Random rnd) {
            yaw += wrap(wantYaw - yaw) * kp + rateYaw * kv + rnd.nextGaussian() * tremor;
            pitch += (wantPitch - pitch) * kp + ratePitch * kv + rnd.nextGaussian() * tremor * 0.7;
            pitch = Math.max(-90.0, Math.min(90.0, pitch));
        }
    }

    private static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    private static void enqueue(ArrayDeque<Packet> queue, long[] last, long arrival, Runnable action) {
        long at = Math.max(arrival, last[0]);
        last[0] = at;
        queue.addLast(new Packet(at, action));
    }

    private ArcoSim() {
    }

    // =====================================================================
    //  the trajectory (the bench's own: tick by tick)
    // =====================================================================

    /** Height above the launch point at horizontal distance d for launch angle theta: {height, ticks}. */
    private static boolean flight(double theta, double d, double[] out) {
        double vh = SPEED * Math.cos(theta);
        double vy = SPEED * Math.sin(theta);
        double x = 0.0;
        double y = 0.0;
        for (int n = 1; n <= 300; n++) {
            double nx = x + vh;
            double ny = y + vy;
            if (nx >= d) {
                double f = (d - x) / vh;
                out[0] = y + (ny - y) * f;
                out[1] = n - 1 + f;
                return true;
            }
            x = nx;
            y = ny;
            vh *= DRAG;
            vy = vy * DRAG - GRAVITY;
            if (vh < 1e-3) {
                return false;
            }
        }
        return false;
    }

    /** The low arc to distance d and height h: {launch angle (radians, up), flight ticks}. */
    private static boolean lowArc(double d, double h, double[] out) {
        double[] f = new double[2];
        double a = Math.atan2(h, d);
        if (!flight(a, d, f)) {
            return false;
        }
        double b = a;
        double fb = f[0] - h;
        double step = Math.toRadians(1.0);
        while (fb < 0.0) {
            a = b;
            b = a + step;
            if (b > Math.toRadians(70.0) || !flight(b, d, f)) {
                return false;
            }
            fb = f[0] - h;
        }
        for (int k = 0; k < 50; k++) {
            double m = 0.5 * (a + b);
            if (!flight(m, d, f)) {
                return false;
            }
            if (f[0] - h < 0.0) {
                a = m;
            } else {
                b = m;
            }
        }
        double theta = 0.5 * (a + b);
        flight(theta, d, f);
        out[0] = theta;
        out[1] = f[1];
        return true;
    }

    /**
     * The exact aim from (sx, sy, sz) at the point (tx, ty, tz) moving by (vx, vy, vz) per tick, with the shooter's
     * movement (ux, uz) compensated: {yaw, pitch, ticks}.
     */
    private static boolean aim(double sx, double sy, double sz, double tx, double ty, double tz,
                               double vx, double vy, double vz, double ux, double uz, double[] out) {
        double t = 0.0;
        double[] arc = new double[2];
        double dx = 0.0;
        double dz = 0.0;
        for (int it = 0; it < 10; it++) {
            double reach = (1.0 - Math.pow(DRAG, t)) / (1.0 - DRAG);
            dx = tx + vx * t - ux * reach - sx;
            double dy = ty + vy * t - sy;
            dz = tz + vz * t - uz * reach - sz;
            double d = Math.hypot(dx, dz);
            if (d < 1.0 || !lowArc(d, dy, arc)) {
                return false;
            }
            boolean done = Math.abs(arc[1] - t) < 0.01;
            t = arc[1];
            if (done) {
                break;
            }
        }
        out[0] = Math.toDegrees(Math.atan2(-dx, dz));
        out[1] = -Math.toDegrees(arc[0]);
        out[2] = t;
        return true;
    }

    /** The vacuum parabola (no drag), flight time distance / speed: the simple aimbot. */
    private static boolean aimVacuum(double sx, double sy, double sz, double tx, double ty, double tz,
                                     double vx, double vz, double[] out) {
        double d0 = Math.hypot(tx - sx, tz - sz);
        double t = d0 / SPEED;
        double dx = tx + vx * t - sx;
        double dz = tz + vz * t - sz;
        double d = Math.hypot(dx, dz);
        double h = ty - sy;
        double v2 = SPEED * SPEED;
        double disc = v2 * v2 - GRAVITY * (GRAVITY * d * d + 2.0 * h * v2);
        if (disc < 0.0 || d < 1.0) {
            return false;
        }
        double theta = Math.atan((v2 - Math.sqrt(disc)) / (GRAVITY * d));
        out[0] = Math.toDegrees(Math.atan2(-dx, dz));
        out[1] = -Math.toDegrees(theta);
        out[2] = t;
        return true;
    }

    // =====================================================================
    //  the target's path (server side)
    // =====================================================================

    private static void path(Motion motion, Random rnd, double dmin, double dmax, double[] xs, double[] ys,
                             double[] zs) {
        double ang = rnd.nextDouble() * Math.PI * 2.0;
        double r0 = dmin + rnd.nextDouble() * (dmax - dmin);
        double x = -Math.sin(ang) * r0;
        double z = Math.cos(ang) * r0;
        double y = GROUND;
        double vx = 0.0;
        double vz = 0.0;
        double vy = 0.0;
        boolean air = false;
        double speed = 0.2 + rnd.nextDouble() * 0.08;
        int dir = rnd.nextBoolean() ? 1 : -1;
        int dirTicks = 5;
        double rWant = r0;
        double heading = rnd.nextDouble() * Math.PI * 2.0;
        for (int i = 0; i < xs.length; i++) {
            xs[i] = x;
            ys[i] = y;
            zs[i] = z;
            double rr = Math.max(0.5, Math.hypot(x, z));
            double nx = x / rr;
            double nz = z / rr;
            double wx = 0.0;
            double wz = 0.0;
            switch (motion) {
                case STILL:
                    break;
                case STRAIGHT: {
                    double hx = -Math.sin(heading);
                    double hz = Math.cos(heading);
                    double radial = hx * nx + hz * nz;
                    if ((rr > dmax && radial > 0.0) || (rr < dmin && radial < 0.0)) {
                        // turn back into the ring: the heading mirrored on the tangent
                        hx -= 2.0 * radial * nx;
                        hz -= 2.0 * radial * nz;
                        heading = Math.atan2(-hx, hz);
                    }
                    wx = hx * speed;
                    wz = hz * speed;
                    break;
                }
                default: {
                    if (--dirTicks <= 0) {
                        dir = -dir;
                        dirTicks = motion == Motion.RHYTHM ? 8 + rnd.nextInt(5) : 3 + rnd.nextInt(18);
                    }
                    if (i % 100 == 0) {
                        rWant = dmin + rnd.nextDouble() * (dmax - dmin);
                    }
                    double radial = Math.max(-0.12, Math.min(0.12, (rWant - rr) * 0.05));
                    wx = -nz * dir * speed + nx * radial;
                    wz = nx * dir * speed + nz * radial;
                    if (motion == Motion.JUMP && !air && rnd.nextDouble() < 0.08) {
                        air = true;
                        vy = 0.42;
                    }
                    break;
                }
            }
            // on the ground the speed comes in fast (friction 0.546), in the air slowly
            double k = air ? 0.1 : 0.45;
            vx += (wx - vx) * k;
            vz += (wz - vz) * k;
            x += vx;
            z += vz;
            if (air) {
                y += vy;
                vy = (vy - 0.08) * 0.98;
                if (y <= GROUND) {
                    y = GROUND;
                    vy = 0.0;
                    air = false;
                }
            }
        }
    }

    // =====================================================================
    //  one session
    // =====================================================================

    public static Result run(Profile profile, Motion motion, long seed, int seconds, int latencyMs, int jitterMs) {
        Random rnd = new Random(seed);
        Result res = new Result();
        Check.testSink = (check, info) -> {
            res.flags.merge(check.getName(), 1, Integer::sum);
            BiConsumer<String, String> dbg = infoSink;
            if (dbg != null) {
                dbg.accept(check.getName(), info);
            }
        };
        ProjectileAimCheck.testShots = shot -> {
            res.judged++;
            if (shot[5] > 0.5) {
                res.moving++;
                res.withLead.add(shot[3]);
            }
        };
        ProjectileAimCheck.testTrace = line -> {
            String clean = line.replaceAll("&[0-9a-fk-or]", "");
            Matcher a = A_LINE.matcher(clean);
            if (a.find()) {
                res.windows.add(Double.parseDouble(a.group(1)));
            }
            Matcher r = AGAIN.matcher(clean);
            if (r.find()) {
                res.again.add(Double.parseDouble(r.group(1)));
            }
            Matcher b = B_LINE.matcher(clean);
            if (b.find()) {
                res.flips.add(new int[]{Integer.parseInt(b.group(1)), Integer.parseInt(b.group(2))});
            }
            Consumer<String> t = traceSink;
            if (t != null) {
                t.accept(clean);
            }
        };
        PlayerData data = new PlayerData(new UUID(0xA7L, seed), "arco");
        data.setEntityId(SELF_ID);
        MovementContext ctx = data.getContext();
        ctx.heldItemType = "BOW";
        ctx.heldItemChangedAt = 0L;

        final long start = 1_000_000L;
        long now = start;
        Clock.set(now);

        // ---- session ----
        double slider = rnd.nextDouble() < 0.33 ? 0.5 : (10 + rnd.nextInt(123)) / 142.0;
        double sens = slider * 0.6F + 0.2F;
        double quantum = (float) (sens * sens * sens * 8.0) * 0.15F;
        boolean close = profile == Profile.CLOSE;
        double dmin = close ? 6.0 : 18.0;
        double dmax = close ? 14.0 : 70.0;
        int serverTicks = seconds * 20 + 500;
        double[] tX = new double[serverTicks];
        double[] tY = new double[serverTicks];
        double[] tZ = new double[serverTicks];
        path(motion, rnd, dmin, dmax, tX, tY, tZ);

        boolean shooterMoves = rnd.nextDouble() < 0.4;
        Skill skill = Skill.of(profile);
        int delay = skill.delayMin + rnd.nextInt(skill.delayMax - skill.delayMin + 1);
        double pursuit = 0.7 + rnd.nextDouble() * 0.3;
        double aimHeight = 0.6 + rnd.nextDouble() * 0.7;
        Hand hand = new Hand();
        hand.kp = 0.35 + rnd.nextDouble() * 0.2;
        hand.kv = 0.8 + rnd.nextDouble() * 0.2;
        hand.tremor = skill.tremor;
        // the aimbot's choices
        boolean post = rnd.nextBoolean();
        boolean lead3d = rnd.nextBoolean();
        boolean compensate = rnd.nextBoolean();

        // ---- network and client display ----
        ArrayDeque<Packet> down = new ArrayDeque<>();
        ArrayDeque<Packet> up = new ArrayDeque<>();
        long[] lastDown = {0L};
        long[] lastUp = {0L};
        final double[] disp = {tX[0], tY[0], tZ[0]};
        final double[] lerpT = {tX[0], tY[0], tZ[0]};
        final double[] base = {tX[0], tY[0], tZ[0]};
        final int[] steps = {0};
        final List<Long> pongs = new ArrayList<>();
        long pingSeq = 0;
        double sentX = tX[0];
        double sentY = tY[0];
        double sentZ = tZ[0];
        Bersaglio.spawn(data.getEntityView(), TARGET_ID, sentX, sentY, sentZ, pingSeq);
        enqueue(down, lastDown, now + latencyMs, () -> {
            steps[0] = 0;
        });

        int clientTicks = seconds * 20 + 100;
        double[] hX = new double[clientTicks];
        double[] hY = new double[clientTicks];
        double[] hZ = new double[clientTicks];
        double[] qX = new double[clientTicks];
        double[] qY = new double[clientTicks];
        double[] qZ = new double[clientTicks];

        // ---- shooter ----
        double cax = 0.0;
        double caz = 0.0;
        double cvx = 0.0;
        double cvz = 0.0;
        int sDir = rnd.nextBoolean() ? 1 : -1;
        int sDirTicks = 10 + rnd.nextInt(20);
        double startYaw = Math.toDegrees(Math.atan2(-tX[0], tZ[0]));
        double viewYaw = startYaw;
        double viewPitch = 0.0;
        hand.yaw = viewYaw;
        hand.pitch = viewPitch;
        final double[] srv = {0.0, 0.0, 0.0, 0.0};
        final List<double[]> fired = new ArrayList<>();

        // ---- the shot ----
        final int idle = 0;
        final int drawing = 1;
        final int aimed = 2;
        int state = idle;
        int drawStart = 0;
        int nextDraw = 40 + rnd.nextInt(20);
        int releaseAt = 21;
        double gain = 1.0;
        double yawBias = 0.0;
        double pitchZ = 0.0;
        int holdMin = 0;
        int holdMax = 40;
        double alignTol = 0.5;
        boolean clairvoyant = false;
        double prevSolYaw = Double.NaN;
        double prevSolPitch = 0.0;
        double[] sol = new double[3];
        double[] exact = new double[3];

        long nextServerTick = now;
        long nextClientTick = now + 7 + rnd.nextInt(40);
        long end = now + seconds * 1000L;
        int serverTick = 0;
        int k = 0;
        while (now < end) {
            long next = Math.min(nextServerTick, nextClientTick);
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().arrival);
            }
            now = next;
            Clock.set(now);
            while (!up.isEmpty() && up.peekFirst().arrival <= now) {
                up.pollFirst().action.run();
            }

            if (now == nextServerTick) {
                serverTick++;
                double tx = tX[serverTick];
                double ty = tY[serverTick];
                double tz = tZ[serverTick];
                final long seq = ++pingSeq;
                enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> pongs.add(seq));
                if (serverTick % 60 == 0) {
                    final double px = tx;
                    final double py = ty;
                    final double pz = tz;
                    sentX = tx;
                    sentY = ty;
                    sentZ = tz;
                    data.getEntityView().onAbsolute(TARGET_ID, px, py, pz, pingSeq, false);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] = px;
                        base[1] = py;
                        base[2] = pz;
                        lerpT[0] = px;
                        lerpT[1] = py;
                        lerpT[2] = pz;
                        steps[0] = 3;
                    });
                } else if (serverTick % 2 == 0) {
                    final double dx = Math.round((tx - sentX) * 4096.0) / 4096.0;
                    final double dy = Math.round((ty - sentY) * 4096.0) / 4096.0;
                    final double dz = Math.round((tz - sentZ) * 4096.0) / 4096.0;
                    sentX += dx;
                    sentY += dy;
                    sentZ += dz;
                    data.getEntityView().onRelativeMove(TARGET_ID, dx, dy, dz, pingSeq);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] += dx;
                        base[1] += dy;
                        base[2] += dz;
                        lerpT[0] = base[0];
                        lerpT[1] = base[1];
                        lerpT[2] = base[2];
                        steps[0] = 3;
                    });
                }
                nextServerTick += 50;
            }

            if (now == nextClientTick) {
                k++;
                while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                    down.pollFirst().action.run();
                }
                final List<Long> acks = new ArrayList<>(pongs);
                pongs.clear();
                // the target as drawn at the start of the tick, and after this tick's interpolation step
                hX[k] = disp[0];
                hY[k] = disp[1];
                hZ[k] = disp[2];
                if (steps[0] > 0) {
                    qX[k] = disp[0] + (lerpT[0] - disp[0]) / steps[0];
                    qY[k] = disp[1] + (lerpT[1] - disp[1]) / steps[0];
                    qZ[k] = disp[2] + (lerpT[2] - disp[2]) / steps[0];
                } else {
                    qX[k] = disp[0];
                    qY[k] = disp[1];
                    qZ[k] = disp[2];
                }

                // the shooter walks slowly while drawing (20% of the speed)
                double prevX = cax;
                double prevZ = caz;
                if (shooterMoves) {
                    if (--sDirTicks <= 0) {
                        sDir = -sDir;
                        sDirTicks = 10 + rnd.nextInt(20);
                    }
                    double rx = hX[k] - cax;
                    double rz = hZ[k] - caz;
                    double r = Math.max(0.5, Math.hypot(rx, rz));
                    double wx = -rz / r * sDir * 0.043;
                    double wz = rx / r * sDir * 0.043;
                    cvx += (wx - cvx) * 0.45;
                    cvz += (wz - cvz) * 0.45;
                    cax += cvx;
                    caz += cvz;
                }
                double ux = cax - prevX;
                double uz = caz - prevZ;
                double sx = cax;
                double sy = GROUND + EYE - 0.1;
                double sz = caz;

                // ---- the shot's state ----
                boolean useNow = false;
                boolean releaseNow = false;
                if (state == aimed) {
                    releaseNow = true;
                    state = idle;
                    nextDraw = k + (profile.human ? 4 + rnd.nextInt(16) : 1 + rnd.nextInt(4));
                } else if (state == idle && k >= nextDraw) {
                    useNow = true;
                    state = drawing;
                    drawStart = k;
                    releaseAt = 21 + rnd.nextInt(3);
                    gain = Math.max(0.0, Math.min(1.6, skill.gainMean + rnd.nextGaussian() * skill.gainSd));
                    yawBias = rnd.nextGaussian() * skill.yawSd;
                    pitchZ = rnd.nextGaussian();
                    holdMin = rnd.nextInt(8);
                    holdMax = 25 + rnd.nextInt(20);
                    alignTol = 0.3 + rnd.nextDouble() * 0.4;
                    clairvoyant = rnd.nextDouble() < 0.7;
                }
                int elapsed = k - drawStart;

                // ---- the aim ----
                boolean handAimed = profile.human || profile == Profile.SNAP;
                boolean haveExact = false;
                if (k > 8) {
                    // the aimbot's exact solution from the drawn target
                    double[] ax = post ? qX : hX;
                    double[] ay = post ? qY : hY;
                    double[] az = post ? qZ : hZ;
                    int span = profile == Profile.V3_EYES ? 3 : 1;
                    double vx = (ax[k] - ax[k - span]) / span;
                    double vy = (ay[k] - ay[k - span]) / span;
                    double vz = (az[k] - az[k - span]) / span;
                    double height = profile == Profile.V3_EYES ? EYE : 0.9;
                    double cux = compensate ? ux : 0.0;
                    double cuz = compensate ? uz : 0.0;
                    switch (profile) {
                        case NOLEAD:
                            haveExact = aim(sx, sy, sz, ax[k], ay[k] + height, az[k], 0.0, 0.0, 0.0, cux, cuz, exact);
                            break;
                        case SIMPLE:
                            haveExact = aimVacuum(sx, sy, sz, ax[k], ay[k] + height, az[k], vx, vz, exact);
                            break;
                        case SNAP:
                            haveExact = aim(sx, sy, sz, hX[k], hY[k] + 0.9, hZ[k], hX[k] - hX[k - 1], 0.0,
                                    hZ[k] - hZ[k - 1], 0.0, 0.0, exact);
                            break;
                        default:
                            haveExact = aim(sx, sy, sz, ax[k], ay[k] + height, az[k], vx, lead3d ? vy : 0.0, vz,
                                    cux, cuz, exact);
                            break;
                    }
                }
                double sendYaw;
                double sendPitch;
                if (handAimed) {
                    double wantYaw = hand.yaw;
                    double wantPitch = hand.pitch;
                    double rateYaw = 0.0;
                    double ratePitch = 0.0;
                    int kp = k - delay;
                    if (kp - 4 >= 1) {
                        double vx = (hX[kp] - hX[kp - 4]) / 4.0;
                        double vz = (hZ[kp] - hZ[kp - 4]) / 4.0;
                        double ex = hX[kp] + vx * delay * pursuit;
                        double ez = hZ[kp] + vz * delay * pursuit;
                        double ey = hY[kp] + aimHeight;
                        boolean ok;
                        if (profile == Profile.ANTICIPATOR && clairvoyant) {
                            // where the target really will be when the arrow gets there
                            double at0 = (now + 50.0 + latencyMs + jitterMs / 2.0 - start) / 50.0 + 1.0;
                            double t = 15.0;
                            ok = false;
                            for (int it = 0; it < 5; it++) {
                                double at = Math.min(serverTicks - 2, at0 + t);
                                int i0 = (int) Math.floor(at);
                                double f = at - i0;
                                double fx = tX[i0] + (tX[i0 + 1] - tX[i0]) * f;
                                double fy = tY[i0] + (tY[i0 + 1] - tY[i0]) * f;
                                double fz = tZ[i0] + (tZ[i0 + 1] - tZ[i0]) * f;
                                ok = aim(sx, sy, sz, fx, fy + aimHeight, fz, 0.0, 0.0, 0.0, 0.0, 0.0, sol);
                                if (!ok) {
                                    break;
                                }
                                t = sol[2];
                            }
                        } else {
                            ok = aim(sx, sy, sz, ex, ey, ez, vx * gain, 0.0, vz * gain, 0.0, 0.0, sol);
                        }
                        if (ok) {
                            double d = Math.hypot(ex - sx, ez - sz);
                            double line = -Math.toDegrees(Math.atan2(ey - sy, d));
                            double arc = Math.abs(line - sol[1]);
                            if (!Double.isNaN(prevSolYaw)) {
                                rateYaw = wrap(sol[0] - prevSolYaw);
                                ratePitch = sol[1] - prevSolPitch;
                                // a new shot's bias is not a movement of the target
                                if (Math.abs(rateYaw) > 3.0) {
                                    rateYaw = 0.0;
                                }
                                if (Math.abs(ratePitch) > 3.0) {
                                    ratePitch = 0.0;
                                }
                            }
                            prevSolYaw = sol[0];
                            prevSolPitch = sol[1];
                            wantYaw = sol[0] + yawBias;
                            wantPitch = sol[1] + pitchZ * (skill.pitchAbs + skill.pitchPct * arc);
                        }
                    }
                    hand.step(wantYaw, wantPitch, rateYaw, ratePitch, rnd);
                    viewYaw += Math.round(wrap(hand.yaw - viewYaw) / quantum) * quantum;
                    viewPitch += Math.round((hand.pitch - viewPitch) / quantum) * quantum;
                    viewPitch = Math.max(-90.0, Math.min(90.0, viewPitch));
                    sendYaw = viewYaw;
                    sendPitch = viewPitch;
                    if (state == drawing && profile.human && elapsed >= 21 + holdMin) {
                        boolean aimedNow;
                        if (profile == Profile.ANTICIPATOR) {
                            aimedNow = turned(hX, hZ, k) || turned(hX, hZ, k - 1) || elapsed >= 21 + holdMax + 20;
                        } else {
                            double err = Math.hypot(wrap(wantYaw - hand.yaw) * Math.cos(Math.toRadians(wantPitch)),
                                    wantPitch - hand.pitch);
                            aimedNow = err < alignTol || elapsed >= 21 + holdMax;
                        }
                        if (aimedNow) {
                            state = aimed;
                        }
                    } else if (state == drawing && profile == Profile.SNAP && elapsed >= releaseAt - 1 && haveExact) {
                        // silent: the exact rotation on the tick before the release only
                        sendYaw = viewYaw + Math.round(wrap(exact[0] - viewYaw) / quantum) * quantum;
                        sendPitch = viewPitch + Math.round((exact[1] - viewPitch) / quantum) * quantum;
                        state = aimed;
                    }
                } else {
                    if (haveExact) {
                        double wy = exact[0];
                        double wp = exact[1];
                        if (profile == Profile.NOISE03 || profile == Profile.NOISE08) {
                            double sd = profile == Profile.NOISE03 ? 0.3 : 0.8;
                            wy += rnd.nextGaussian() * sd;
                            wp += rnd.nextGaussian() * sd;
                        }
                        viewYaw += Math.round(wrap(wy - viewYaw) / quantum) * quantum;
                        viewPitch += Math.round((wp - viewPitch) / quantum) * quantum;
                        viewPitch = Math.max(-90.0, Math.min(90.0, viewPitch));
                    }
                    sendYaw = viewYaw;
                    sendPitch = viewPitch;
                    if (state == drawing && elapsed >= releaseAt - 1) {
                        state = aimed;
                    }
                }

                final boolean use = useNow;
                final boolean release = releaseNow;
                final float fy = (float) sendYaw;
                final float fp = (float) sendPitch;
                final double px = cax;
                final double pz = caz;
                enqueue(up, lastUp, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                    for (long a : acks) {
                        data.getEntityView().onAck(a);
                    }
                    if (use) {
                        data.onUseItemPacket();
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.USE, 0));
                    }
                    if (release) {
                        int before = res.judged;
                        long t0 = System.nanoTime();
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.RELEASE_USE, 0));
                        long dt = System.nanoTime() - t0;
                        if (res.judged > before) {
                            res.nanos += dt;
                            res.maxNanos = Math.max(res.maxNanos, dt);
                            res.timed++;
                            res.costs.add(dt / 1000.0);
                        }
                        fired.add(new double[]{Clock.millis(), data.getRotation().getX(), data.getRotation().getY(),
                                srv[0], srv[1], srv[0] - srv[2], srv[1] - srv[3]});
                    }
                    data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                    data.handleMovement(GROUND, px, pz, true);
                    srv[2] = srv[0];
                    srv[3] = srv[1];
                    srv[0] = px;
                    srv[1] = pz;
                    data.handleRotation(new Vec2f(fy, fp));
                    data.onTickEnd();
                });

                if (steps[0] > 0) {
                    disp[0] += (lerpT[0] - disp[0]) / steps[0];
                    disp[1] += (lerpT[1] - disp[1]) / steps[0];
                    disp[2] += (lerpT[2] - disp[2]) / steps[0];
                    steps[0]--;
                }
                nextClientTick += 50;
            }
        }
        // the arrows, flown on the server against the target's real path
        for (double[] f : fired) {
            res.fired++;
            int j = (int) Math.ceil((f[0] - start) / 50.0) + 1;
            if (arrowHits(f, j, tX, tY, tZ, rnd)) {
                res.hits++;
            }
        }
        Check.testSink = null;
        ProjectileAimCheck.testShots = null;
        ProjectileAimCheck.testTrace = null;
        return res;
    }

    /** A change of direction drawn on tick k (as the check sees one). */
    private static boolean turned(double[] xs, double[] zs, int k) {
        if (k < 7) {
            return false;
        }
        double nx = xs[k] - xs[k - 1];
        double nz = zs[k] - zs[k - 1];
        double ox = (xs[k - 3] - xs[k - 6]) / 3.0;
        double oz = (zs[k - 3] - zs[k - 6]) / 3.0;
        return Math.hypot(nx - ox, nz - oz) >= 0.12;
    }

    /** The arrow of a shot {ms, yaw, pitch, x, z, ux, uz}, from server tick j: does it hit the target? */
    private static boolean arrowHits(double[] f, int j, double[] tX, double[] tY, double[] tZ, Random rnd) {
        double yaw = Math.toRadians(f[1]);
        double pitch = Math.toRadians(f[2]);
        double dx = -Math.sin(yaw) * Math.cos(pitch);
        double dy = -Math.sin(pitch);
        double dz = Math.cos(yaw) * Math.cos(pitch);
        double n = Math.sqrt(dx * dx + dy * dy + dz * dz);
        // bow inaccuracy 1.0: a triangle of 0.0172275 on each component
        dx = dx / n + (rnd.nextDouble() - rnd.nextDouble()) * 0.0172275;
        dy = dy / n + (rnd.nextDouble() - rnd.nextDouble()) * 0.0172275;
        dz = dz / n + (rnd.nextDouble() - rnd.nextDouble()) * 0.0172275;
        double vx = dx * SPEED + f[5];
        double vy = dy * SPEED;
        double vz = dz * SPEED + f[6];
        double x = f[3];
        double y = GROUND + EYE - 0.1;
        double z = f[4];
        for (int t = 0; t < 120 && j + t < tX.length; t++) {
            int i = j + t;
            // the player's box inflated by 0.3 (the projectile's entity search)
            double minX = tX[i] - 0.6;
            double maxX = tX[i] + 0.6;
            double minY = tY[i] - 0.3;
            double maxY = tY[i] + 2.1;
            double minZ = tZ[i] - 0.6;
            double maxZ = tZ[i] + 0.6;
            if (segmentHits(x, y, z, x + vx, y + vy, z + vz, minX, minY, minZ, maxX, maxY, maxZ)) {
                return true;
            }
            x += vx;
            y += vy;
            z += vz;
            vx *= DRAG;
            vy = vy * DRAG - GRAVITY;
            vz *= DRAG;
            if (y < GROUND - 1.0) {
                return false;
            }
        }
        return false;
    }

    private static boolean segmentHits(double x0, double y0, double z0, double x1, double y1, double z1,
                                       double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double t0 = 0.0;
        double t1 = 1.0;
        double[] o = {x0, y0, z0};
        double[] d = {x1 - x0, y1 - y0, z1 - z0};
        double[] lo = {minX, minY, minZ};
        double[] hi = {maxX, maxY, maxZ};
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1e-12) {
                if (o[a] < lo[a] || o[a] > hi[a]) {
                    return false;
                }
                continue;
            }
            double ta = (lo[a] - o[a]) / d[a];
            double tb = (hi[a] - o[a]) / d[a];
            if (ta > tb) {
                double s = ta;
                ta = tb;
                tb = s;
            }
            t0 = Math.max(t0, ta);
            t1 = Math.min(t1, tb);
            if (t0 > t1) {
                return false;
            }
        }
        return true;
    }

    private static double wrap(double deg) {
        deg %= 360.0;
        if (deg >= 180.0) {
            deg -= 360.0;
        }
        if (deg < -180.0) {
            deg += 360.0;
        }
        return deg;
    }

    private static int jitterOf(int latency) {
        return latency <= 15 ? 3 : latency <= 60 ? 20 : latency <= 150 ? 50 : 120;
    }

    private static long seedOf(Profile p, Motion m, int session, int latency) {
        return 1000L * session + latency * 7L + p.ordinal() * 31L + m.ordinal() * 131L;
    }

    private static double percentile(List<Double> values, double p) {
        if (values.isEmpty()) {
            return Double.NaN;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int i = (int) Math.min(sorted.size() - 1, Math.max(0, Math.round(p * (sorted.size() - 1))));
        return sorted.get(i);
    }

    // =====================================================================

    public static void main(String[] args) {
        PeStub.install();
        if (args.length > 0 && args[0].equals("info")) {
            Profile p = Profile.valueOf(args[1]);
            Motion m = Motion.valueOf(args[2]);
            int lat = Integer.parseInt(args[3]);
            int sessions = args.length > 4 ? Integer.parseInt(args[4]) : 4;
            for (int s = 0; s < sessions; s++) {
                final int session = s;
                infoSink = (check, info) -> System.out.println("session " + session + ": FLAG " + check + " " + info);
                traceSink = line -> System.out.println("session " + session + ": " + line);
                Result r = run(p, m, seedOf(p, m, s, lat), 120, lat, jitterOf(lat));
                System.out.printf("session %d: %d shots, %d judged, %d moving, %d hits%n", s, r.fired,
                        r.judged, r.moving, r.hits);
            }
            infoSink = null;
            traceSink = null;
            return;
        }
        int sessions = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 120;
        List<Profile> profiles = new ArrayList<>();
        if (args.length > 2) {
            for (String name : args[2].split(",")) {
                profiles.add(Profile.valueOf(name.trim()));
            }
        } else {
            Collections.addAll(profiles, Profile.values());
        }
        System.out.printf("projectileaim, bow bench: %d sessions of %d s per row and ping (20, 86, 150, 300 ms)%n",
                sessions, seconds);
        System.out.println("profile     target    | flagged per ping    | shots judg. moving | error with lead p10 p50"
                + " | A windows   min | A on the previous choice: n  min  p10  p50 <=.25 <=.35 | B >=5 | hit");
        int humanFlagged = 0;
        int humanSessions = 0;
        long nanos = 0;
        long maxNanos = 0;
        int timed = 0;
        Map<Profile, int[]> caught = new TreeMap<>();
        Map<String, Integer> others = new TreeMap<>();
        List<Double> costs = new ArrayList<>();
        for (Profile p : profiles) {
            for (Motion m : Motion.values()) {
                StringBuilder perPing = new StringBuilder();
                int fired = 0;
                int hits = 0;
                int judged = 0;
                int moving = 0;
                List<Double> withLead = new ArrayList<>();
                List<Double> windows = new ArrayList<>();
                List<Double> again = new ArrayList<>();
                int flipWindows = 0;
                int flipHigh = 0;
                for (int lat : LATENCIES) {
                    int flagged = 0;
                    for (int s = 0; s < sessions; s++) {
                        Result r = run(p, m, seedOf(p, m, s, lat), seconds, lat, jitterOf(lat));
                        if (r.projectile() > 0) {
                            flagged++;
                        }
                        fired += r.fired;
                        hits += r.hits;
                        judged += r.judged;
                        moving += r.moving;
                        withLead.addAll(r.withLead);
                        windows.addAll(r.windows);
                        again.addAll(r.again);
                        costs.addAll(r.costs);
                        for (int[] f : r.flips) {
                            flipWindows++;
                            if (f[0] >= 5) {
                                flipHigh++;
                            }
                        }
                        nanos += r.nanos;
                        maxNanos = Math.max(maxNanos, r.maxNanos);
                        timed += r.timed;
                        for (Map.Entry<String, Integer> e : r.flags.entrySet()) {
                            if (!e.getKey().equals("projectileaim")) {
                                others.merge(p + " " + e.getKey(), e.getValue(), Integer::sum);
                            }
                        }
                    }
                    perPing.append(String.format("%3d/%-2d ", flagged, sessions));
                    if (p.human) {
                        humanFlagged += flagged;
                        humanSessions += sessions;
                    } else {
                        int[] c = caught.computeIfAbsent(p, x -> new int[2]);
                        c[0] += flagged;
                        c[1] += sessions;
                    }
                }
                long low = again.stream().filter(w -> w <= 0.35).count();
                long lower = again.stream().filter(w -> w <= 0.25).count();
                double min = windows.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
                double againMin = again.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
                System.out.printf("%-11s %-9s | %s| %5d %5d | %6.2f %6.2f | %4d %5.2f | %4d %5.2f %5.2f %5.2f %5d %5d"
                                + " | %2d/%-3d | %3.0f%%%n",
                        p, m, perPing, judged, moving, percentile(withLead, 0.1), percentile(withLead, 0.5),
                        windows.size(), min, again.size(), againMin, percentile(again, 0.1), percentile(again, 0.5),
                        lower, low, flipHigh, flipWindows, fired == 0 ? 0.0 : 100.0 * hits / fired);
            }
        }
        System.out.println();
        System.out.printf("HUMANS: %d sessions flagged out of %d%n", humanFlagged, humanSessions);
        for (Map.Entry<Profile, int[]> e : caught.entrySet()) {
            System.out.printf("%-8s caught in %d sessions out of %d%n", e.getKey(), e.getValue()[0], e.getValue()[1]);
        }
        if (timed > 0) {
            System.out.printf("cost per judged shot: mean %.0f us, p99 %.0f us, max %.0f us (%d shots)%n",
                    nanos / 1000.0 / timed, percentile(costs, 0.99), maxNanos / 1000.0, timed);
        }
        if (!others.isEmpty()) {
            System.out.println("other checks (flags): " + others);
        }
    }
}
