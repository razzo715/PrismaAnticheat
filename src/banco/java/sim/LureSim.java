package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.LureCheck;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Bench for the lure test (LureCheck): a fight against a strafing mob while an invisible decoy, known only to the
 * client, jumps every 6 ticks to the crosshair line plus a random sideways offset, 4 blocks away, as LureTest does on
 * the server. Options: -Dlure.sigma (offset, blocks), -Dlure.hold (ticks per segment), -Dlure.placebo=true (the
 * statistic sees offsets never sent: the null distribution) and -Dlure.flip=true (it sees them with the sign flipped:
 * a human whose median z moves with the sign would mean the decoy leaks into the bench's hand).
 *
 * The network is simulated both ways (latency + jitter): the decoy's movements reach the client after the one-way
 * latency, the client slides it there over 3 ticks, every server tick ends with a PING whose PONG goes back to the
 * server's entity replica (onAck), exactly the information the check has on a real server.
 *
 * Players:
 * <ul>
 *   <li>HUMAN, HUMAN_FAST, HUMAN_SHAKY, HUMAN_PREDICT: a hand (150-250 ms of delay, or 100-150 for FAST) aiming at
 *       the visible mob with integer mouse counts; the decoy is invisible: the hand never sees it;</li>
 *   <li>LB_SOFT (Interpolation 26-35% / 20-25%), LB_INTERP (80-85% / 20-25%), LB_LINEAR (180 degrees per tick): the
 *       LiquidBounce Aimbot on top of the same hand. Every tick it takes, among the mob and the decoy in range, the
 *       one closest to the crosshair (priority Direction), aims at the point of its box closest to the eyes and
 *       closes that share of the gap, rounded to the mouse step. *_CLICK: only while the attack key is held
 *       (Requires Click; held in bursts, about half of the time).</li>
 * </ul>
 * For each kind and ping: share of tests flagged (A), median z, and for the humans the highest z.
 *
 * Usage: LureSim [players per kind] [seconds per test] [tests in a row per player]
 */
public final class LureSim {

    private LureSim() {
    }

    enum Kind {
        HUMAN(true, 0, false), HUMAN_FAST(true, 0, false), HUMAN_SHAKY(true, 0, false), HUMAN_PREDICT(true, 0, false),
        LB_SOFT(false, 1, false), LB_SOFT_CLICK(false, 1, true), LB_INTERP(false, 2, false),
        LB_INTERP_CLICK(false, 2, true), LB_LINEAR(false, 3, false), LB_LINEAR_CLICK(false, 3, true);

        final boolean human;
        final int assist;
        final boolean click;

        Kind(boolean human, int assist, boolean click) {
            this.human = human;
            this.assist = assist;
            this.click = click;
        }
    }

    static final int MOB = 7;
    static final int LURE = 9;
    static final int PHANTOM = -10;
    static final double EYE = 1.62;
    /** Debug: client ticks with the assist active, and those in which it chose the decoy. */
    static final long[] PICKS = new long[2];
    /** Sideways offset (blocks, standard deviation) and ticks each offset is held: -Dlure.sigma, -Dlure.hold. */
    static final double SIGMA = Double.parseDouble(System.getProperty("lure.sigma", "0.8"));
    static final int HOLD = Integer.getInteger("lure.hold", 6);
    static final boolean PLACEBO = Boolean.getBoolean("lure.placebo");
    static final boolean FLIP = Boolean.getBoolean("lure.flip");
    private static final Random placeboRnd = new Random(4242L);

    private static final class Packet {
        final long at;
        final Runnable action;

        Packet(long at, Runnable action) {
            this.at = at;
            this.action = action;
        }
    }

    private static void send(ArrayDeque<Packet> q, long[] last, long at, Runnable r) {
        long t = Math.max(at, last[0]); // TCP: in order
        last[0] = t;
        q.addLast(new Packet(t, r));
    }

    static final class Result {
        double response = Double.NaN;
        double z = Double.NaN;
        int ticks;
        boolean flagged;
    }

    /** One test of {@code seconds}; the same PlayerData can run several in a row (memory between tests). */
    static Result test(PlayerData data, Kind kind, Random rnd, int seconds, int latency, int jitter, long[] clock) {
        Result result = new Result();
        boolean[] flagged = {false};
        Check.testSink = (check, info) -> {
            if (check.getName().equals("lure")) {
                flagged[0] = true;
            }
        };
        ClientEntityView view = data.getEntityView();
        long now = clock[0];
        Clock.set(now);
        double slider = rnd.nextDouble() < 0.33 ? 0.5 : (20 + rnd.nextInt(101)) / 142.0;
        double sd = slider * 0.6 + 0.2;
        double mouseF = sd * sd * sd * 8.0;
        double q = (float) mouseF * 0.15F;
        int delay = kind == Kind.HUMAN_FAST ? 2 + rnd.nextInt(2) : 3 + rnd.nextInt(3);
        double kp = 4 + rnd.nextDouble() * 4;
        double tremor = kind == Kind.HUMAN_SHAKY ? 0.5 : 0.12;
        boolean predict = kind == Kind.HUMAN_PREDICT;
        double fYawLo = kind.assist == 1 ? 0.26 : 0.80;
        double fYawHi = kind.assist == 1 ? 0.35 : 0.85;

        // server: player at the origin, mob strafing at 2-3 blocks, decoy 4 blocks along the crosshair
        double px = 0.0;
        double pz = 0.0;
        double py = 64.0;
        double angle = rnd.nextDouble() * 360.0;
        double r0 = 2.0 + rnd.nextDouble();
        double mx = px - Math.sin(Math.toRadians(angle)) * r0;
        double mz = pz + Math.cos(Math.toRadians(angle)) * r0;
        double vLat = 0.0;
        double vWant = 0.15;
        int dirTicks = 8;
        float yaw = (float) angle;
        float pitch = 10f;
        // decoy anchor in front of the crosshair
        double[] anchor = new double[4];
        placeAnchor(anchor, px, py, pz, yaw, pitch);
        double lx = anchor[0];
        double lz = anchor[2];
        double ly = anchor[1];
        long[] pingSeq = {data.getTransactions().lastSentSeq()};
        final long[] seqBox = {pingSeq[0] + 1000};
        ClientEntityView.noteMobDimensions(MOB, 0.6, 1.95, now);
        ClientEntityView.noteMobDimensions(LURE, LureCheck.WIDTH, LureCheck.HEIGHT, now);
        long spawnSeq = seqBox[0];
        view.onSpawn(MOB, mx, py, mz, spawnSeq, false);
        view.onSpawn(LURE, lx, ly, lz, spawnSeq, false);
        view.onSpawn(PHANTOM, lx, ly, lz, spawnSeq, false);
        final double[] offsetBox = {0.0};
        int holdLeft = 0;
        double heldOffset = 0.0;
        data.getLureCheck().beginTest(LURE, PHANTOM, lz);
        int segmentNo = 0;

        ArrayDeque<Packet> down = new ArrayDeque<>();
        ArrayDeque<Packet> up = new ArrayDeque<>();
        long[] lastDown = {0L};
        long[] lastUp = {0L};
        // client state
        final double[] mobT = {mx, py, mz};
        final double[] mobD = {mx, py, mz};
        final int[] mobSteps = {0};
        final double[] lureT = {lx, ly, lz};
        final double[] lureD = {lx, ly, lz};
        final int[] lureSteps = {0};
        final List<Long> pongs = new ArrayList<>();
        // the PING of the spawn: acked right away (the decoy appears)
        send(down, lastDown, now + latency, () -> pongs.add(spawnSeq + 1));
        seqBox[0] = spawnSeq + 1;

        double[] histYaw = new double[16];
        double[] histPitch = new double[16];
        double[] histVel = new double[16];
        double carryY = 0;
        double carryP = 0;
        boolean clicking = !kind.click;
        int clickLeft = 20;
        long end = now + seconds * 1000L;
        long nextServer = now;
        long nextClient = now + 7 + rnd.nextInt(40);
        int clientTick = 0;
        while (now < end) {
            long next = Math.min(nextServer, nextClient);
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().at);
            }
            if (!down.isEmpty()) {
                next = Math.min(next, down.peekFirst().at);
            }
            now = next;
            Clock.set(now);
            while (!up.isEmpty() && up.peekFirst().at <= now) {
                up.pollFirst().action.run();
            }
            if (now >= nextServer) {
                nextServer += 50;
                // mob strafes
                if (--dirTicks <= 0) {
                    vWant = (rnd.nextBoolean() ? 1 : -1) * (0.08 + rnd.nextDouble() * 0.2);
                    dirTicks = 5 + rnd.nextInt(15);
                }
                vLat += (vWant - vLat) * 0.4;
                double toX = mx - px;
                double toZ = mz - pz;
                double d = Math.hypot(toX, toZ);
                mx += -toZ / d * vLat;
                mz += toX / d * vLat;
                final double smx = mx;
                final double smz = mz;
                // segments: the decoy jumps to the view the server knows plus a random sideways offset, then stays
                boolean newSegment = --holdLeft <= 0;
                if (newSegment) {
                    holdLeft = HOLD;
                    placeAnchor(anchor, px, py, pz, data.getRotation().getX(), data.getRotation().getY());
                    heldOffset = Math.max(-2 * SIGMA, Math.min(2 * SIGMA, rnd.nextGaussian() * SIGMA));
                    segmentNo++;
                    // -Dlure.placebo=true: the statistic sees an offset never sent (for the null distribution)
                    data.getLureCheck().onSegment(segmentNo, PLACEBO ? Math.max(-2 * SIGMA, Math.min(2 * SIGMA, placeboRnd.nextGaussian() * SIGMA)) : FLIP ? -heldOffset : heldOffset);
                }
                double offset = heldOffset;
                double nlx = newSegment ? anchor[0] + sideX(anchor) * offset : lx;
                double nlz = newSegment ? anchor[2] + sideZ(anchor) * offset : lz;
                double dx = Math.round((nlx - lx) * 4096.0) / 4096.0;
                double dz = Math.round((nlz - lz) * 4096.0) / 4096.0;
                lx += dx;
                lz += dz;
                final double slx = lx;
                final double slz = lz;
                long wire = seqBox[0];
                view.onAbsolute(MOB, smx, py, smz, wire, false);
                view.onRelativeMove(LURE, dx, 0.0, dz, wire);
                double ostep = Math.round((offset - offsetBox[0]) * 4096.0) / 4096.0;
                offsetBox[0] += ostep;
                view.onRelativeMove(PHANTOM, ostep, 0.0, newSegment ? 1.0 : 0.0, wire);
                final long ping = ++seqBox[0];
                long at = now + latency + rnd.nextInt(jitter + 1);
                send(down, lastDown, at, () -> {
                    mobT[0] = smx;
                    mobT[2] = smz;
                    mobSteps[0] = 3;
                    lureT[0] = slx;
                    lureT[2] = slz;
                    lureSteps[0] = 3;
                });
                send(down, lastDown, at, () -> pongs.add(ping));
            }
            // packets reaching the client
            while (!down.isEmpty() && down.peekFirst().at <= now) {
                down.pollFirst().action.run();
            }
            if (now >= nextClient) {
                nextClient += 50;
                clientTick++;
                // what the client saw this tick: the pongs go out at tick start
                final List<Long> acks = new ArrayList<>(pongs);
                pongs.clear();
                // --- the hand: aims at the mob as it saw it a reaction time ago
                double myaw = Math.toDegrees(Math.atan2(-(mobD[0] - px), mobD[2] - pz));
                double mdist = Math.hypot(mobD[0] - px, mobD[2] - pz);
                double mpitch = -Math.toDegrees(Math.atan2(mobD[1] + 1.0 - (py + EYE), mdist));
                histYaw[clientTick & 15] = myaw;
                histPitch[clientTick & 15] = mpitch;
                histVel[clientTick & 15] = clientTick > 1 ? wrap(myaw - histYaw[(clientTick - 1) & 15]) : 0;
                int seen = (clientTick - delay) & 15;
                double ey = wrap(histYaw[seen] - yaw);
                double ep = histPitch[seen] - pitch;
                double dYaw = kp * ey / 20.0 + (predict ? 0.8 * histVel[seen] : 0.4 * histVel[seen])
                        + rnd.nextGaussian() * tremor;
                double dPitch = kp * 0.8 * ep / 20.0 + rnd.nextGaussian() * tremor * 0.6;
                double cy = dYaw / q + carryY;
                double cp = dPitch / q + carryP;
                long ny = Math.round(cy);
                long np = Math.round(cp);
                carryY = cy - ny;
                carryP = cp - np;
                float newYaw = yaw + (float) (ny * mouseF) * 0.15F;
                float newPitch = Math.max(-90f, Math.min(90f, pitch + (float) (np * mouseF) * 0.15F));
                // --- the assist (LiquidBounce Aimbot): the target closest to the crosshair, its closest point
                if (!kind.human) {
                    if (kind.click && --clickLeft <= 0) {
                        clicking = !clicking;
                        clickLeft = 10 + rnd.nextInt(30);
                    }
                    if (clicking) {
                        double[] aimMob = aimAt(px, py + EYE, pz, mobD);
                        double[] aimLure = aimAt(px, py + EYE, pz, lureD);
                        // priority Direction: the angle between the crosshair and the CENTER of each box
                        double offMob = crosshairAngle(px, py + EYE, pz, mobD, newYaw, newPitch);
                        double offLure = crosshairAngle(px, py + EYE, pz, lureD, newYaw, newPitch);
                        double[] aim = offLure < offMob ? aimLure : aimMob;
                        PICKS[0]++;
                        if (offLure < offMob) {
                            PICKS[1]++;
                        }
                        double gy = wrap(aim[0] - newYaw);
                        double gp = aim[1] - newPitch;
                        double fy;
                        double fp;
                        if (kind.assist == 3) {
                            fy = 1.0;
                            fp = 1.0;
                        } else {
                            fy = fYawLo + rnd.nextDouble() * (fYawHi - fYawLo);
                            fp = 0.20 + rnd.nextDouble() * 0.05;
                        }
                        // the frames interpolate toward it: the tick ends at the last frame (partial tick 0.7-1)
                        double partial = 0.7 + rnd.nextDouble() * 0.3;
                        double sy = Math.round(gy * fy * partial / q) * q;
                        double sp = Math.round(gp * fp * partial / q) * q;
                        newYaw = (float) (newYaw + sy);
                        newPitch = (float) Math.max(-90, Math.min(90, newPitch + sp));
                    }
                }
                yaw = newYaw;
                pitch = newPitch;
                final float fyaw = yaw;
                final float fpitch = pitch;
                final boolean attack = clientTick % 10 == 0;
                send(up, lastUp, now + latency + rnd.nextInt(jitter + 1), () -> {
                    for (long a : acks) {
                        view.onAck(a);
                    }
                    if (attack) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, MOB));
                        data.handleAttack(MOB);
                    }
                    data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                    data.handleMovement(64.0, 0.0, 0.0, true);
                    data.handleRotation(new Vec2f(fyaw, fpitch));
                    data.onTickEnd();
                });
                // client interpolation step (3 steps toward the last received position)
                step(mobD, mobT, mobSteps);
                step(lureD, lureT, lureSteps);
            }
        }
        // drain the uplink
        while (!up.isEmpty()) {
            Packet p = up.pollFirst();
            now = Math.max(now, p.at);
            Clock.set(now);
            p.action.run();
        }
        double[] r = data.getLureCheck().endTest();
        result.response = r[0];
        result.z = r[1];
        result.ticks = (int) r[2];
        result.flagged = flagged[0];
        view.onDestroy(new int[]{MOB, LURE, PHANTOM});
        clock[0] = now + 2000;
        Check.testSink = null;
        return result;
    }

    private static void step(double[] disp, double[] target, int[] steps) {
        if (steps[0] > 0) {
            disp[0] += (target[0] - disp[0]) / steps[0];
            disp[1] += (target[1] - disp[1]) / steps[0];
            disp[2] += (target[2] - disp[2]) / steps[0];
            steps[0]--;
        }
    }

    /** Anchor {x, feet, z, yaw}: the box center 4 blocks from the eyes along the crosshair (pitch included). */
    private static void placeAnchor(double[] a, double px, double py, double pz, float yaw, float pitch) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(Math.max(-60, Math.min(60, pitch)));
        a[0] = px - Math.sin(rad) * Math.cos(prad) * 4.0;
        a[2] = pz + Math.cos(rad) * Math.cos(prad) * 4.0;
        a[1] = py + EYE - Math.sin(prad) * 4.0 - LureCheck.HEIGHT / 2.0;
        a[3] = yaw;
    }

    /** Angle (degrees) between the crosshair and the direction to the center of a 0.6 x 1.95 box (feet at d[1]). */
    private static double crosshairAngle(double ex, double ey, double ez, double[] d, float yaw, float pitch) {
        double dx = d[0] - ex;
        double dy = d[1] + 0.975 - ey;
        double dz = d[2] - ez;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double ry = Math.toRadians(yaw);
        double rp = Math.toRadians(pitch);
        double lx = -Math.sin(ry) * Math.cos(rp);
        double ly = -Math.sin(rp);
        double lz = Math.cos(ry) * Math.cos(rp);
        double dot = (dx * lx + dy * ly + dz * lz) / Math.max(1e-9, len);
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, dot))));
    }

    private static double sideX(double[] a) {
        return Math.cos(Math.toRadians(a[3]));
    }

    private static double sideZ(double[] a) {
        return Math.sin(Math.toRadians(a[3]));
    }

    /** Yaw and pitch toward the point of a 0.6 x 1.95 box (feet at d[1]) closest to the eyes. */
    private static double[] aimAt(double ex, double ey, double ez, double[] d) {
        double cx = Math.max(d[0] - 0.3, Math.min(d[0] + 0.3, ex));
        double cy = Math.max(d[1], Math.min(d[1] + 1.95, ey));
        double cz = Math.max(d[2] - 0.3, Math.min(d[2] + 0.3, ez));
        double yaw = Math.toDegrees(Math.atan2(-(cx - ex), cz - ez));
        double pitch = -Math.toDegrees(Math.atan2(cy - ey, Math.hypot(cx - ex, cz - ez)));
        return new double[]{yaw, pitch};
    }

    private static double wrap(double a) {
        a %= 360.0;
        if (a >= 180.0) {
            a -= 360.0;
        }
        if (a < -180.0) {
            a += 360.0;
        }
        return a;
    }

    public static void main(String[] args) {
        PeStub.install();
        int tests = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        int series = args.length > 2 ? Integer.parseInt(args[2]) : 10;
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}};
        System.out.printf("LURE: %d players per kind and network, %d tests of %d s in a row each (memory between the tests)%n",
                tests, series, seconds);
        int humanFlags = 0;
        for (Kind kind : Kind.values()) {
            StringBuilder row = new StringBuilder(String.format("%-16s", kind));
            for (int[] net : nets) {
                int flaggedPlayers = 0;
                int flaggedFirst = 0;
                List<Double> zs = new ArrayList<>();
                double worst = -99;
                for (int p = 0; p < tests; p++) {
                    Random rnd = new Random(31L * (p + 1) + kind.ordinal() * 1000L + net[0]);
                    PlayerData data = new PlayerData(new UUID(1234L + p, 99L + kind.ordinal()), "lure");
                    data.setEntityId(1);
                    long[] clock = {1_000_000L};
                    boolean any = false;
                    for (int s = 0; s < series; s++) {
                        Result r = test(data, kind, rnd, seconds, net[0], net[1], clock);
                        if (!Double.isNaN(r.z)) {
                            zs.add(r.z);
                            worst = Math.max(worst, r.z);
                        }
                        if (r.flagged) {
                            any = true;
                            if (s == 0) {
                                flaggedFirst++;
                            }
                        }
                    }
                    if (any) {
                        flaggedPlayers++;
                    }
                }
                zs.sort(null);
                double median = zs.isEmpty() ? Double.NaN : zs.get(zs.size() / 2);
                row.append(String.format(java.util.Locale.ROOT, "  %3dms: caught %3.0f%% (at the 1st test %3.0f%%) z median %5.1f max %5.1f",
                        net[0], 100.0 * flaggedPlayers / tests, 100.0 * flaggedFirst / tests, median, worst));
                if (kind.human) {
                    humanFlags += flaggedPlayers;
                }
            }
            System.out.println((kind.human ? "HUMAN " : "cheat ") + row);
        }
        System.out.println(humanFlags == 0 ? "\nLURE: no human flagged" : "\nLURE: " + humanFlags + " HUMANS FLAGGED");
    }
}
