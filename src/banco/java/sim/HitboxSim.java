package sim;

import dev.prisma.ac.check.combat.HitboxResolver;
import dev.prisma.ac.data.EntityHistory;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;

/**
 * Bench for the hitbox check.
 *
 * Server: the target runs, changes direction, jumps; every tick the server
 * records the box, sends a transaction, and every 2 ticks the position.
 * Network: delay + jitter, but IN ORDER (TCP), with occasional lag spikes.
 * Client: processes the packets at tick start, answers the transactions,
 * hits (before the interpolation step), interpolates in 3 steps.
 * Legit attacker: aims inside the DRAWN box. Hitbox mod: outside
 * the drawn box by an amount between half and all of the expansion.
 */
public final class HitboxSim {

    static final class Result {
        int attacks;
        int over;
        double maxMiss;
    }

    public static void main(String[] args) {
        double threshold = args.length > 0 ? Double.parseDouble(args[0]) : 0.05;
        double expand = args.length > 1 ? Double.parseDouble(args[1]) : 0.03;
        int[][] nets = {{20, 0, 0}, {80, 30, 0}, {150, 60, 1}, {300, 120, 1}};
        double[] cheats = {0.0, 0.1, 0.2, 0.3, 0.5};
        System.out.printf("A: miss > %.2f with margin %.2f%n", threshold, expand);
        System.out.printf("%-26s", "network (rtt, jitter, lag)");
        for (double c : cheats) {
            System.out.printf("| %-19s", c == 0.0 ? "honest" : "hitbox +" + c);
        }
        System.out.println();
        boolean ok = true;
        for (int[] net : nets) {
            System.out.printf("%-26s", net[0] + " ms, 0-" + net[1] + (net[2] == 1 ? ", spike" : ""));
            for (double cheat : cheats) {
                Result r = new Result();
                for (int seed = 1; seed <= 8; seed++) {
                    run(new Random(seed * 7919L + net[0]), net[0], net[1], net[2] == 1, cheat, threshold, expand, r);
                }
                double pct = 100.0 * r.over / Math.max(1, r.attacks);
                System.out.printf("| %5.1f%% max %-8.3f", pct, r.maxMiss);
                if (cheat == 0.0 && r.over > 0) {
                    ok = false;
                }
                if (cheat >= 0.3 && pct < 25.0) {
                    ok = false;
                }
            }
            System.out.println();
        }
        System.out.println(ok ? "HITBOX: OK (honest never above the threshold, hitbox +0.3 and over caught often)" : "HITBOX: ERROR");
        Clock.release();
    }

    /** A server->client packet: type 0 position, 1 transaction. */
    static final class Down {
        long arrive;
        int type;
        double x;
        double y;
        double z;
        int txId;
    }

    /** A client->server packet: type 0 pong, 1 hit(+rotation), 2 tick end. */
    static final class Up {
        long arrive;
        int type;
        int txId;
        float yaw;
        float pitch;
    }

    static void run(Random rnd, int rtt, int jitter, boolean spikes, double cheat, double threshold,
                    double expand, Result out) {
        EntityHistory history = new EntityHistory();
        int targetId = 42;
        double w = 0.6;
        double h = 1.8;
        double tx = 3.0;
        double ty = 64.0;
        double tz = 0.0;
        double vx = 0;
        double vz = 0;
        double vy = 0;
        boolean ground = true;
        double ax = 0.0;
        double ay = 64.0;
        double az = 0.0;
        double eye = 1.62;
        int d1 = rtt / 2;
        int d2 = rtt - d1;
        long base = 10_000_000L;
        int phase = rnd.nextInt(2);

        Deque<Down> down = new ArrayDeque<>();
        Deque<Up> up = new ArrayDeque<>();
        long lastDown = 0;
        long lastUp = 0;
        long spikeUntil = 0;
        // client
        double cx = tx;
        double cy = ty;
        double cz = tz;
        double lx = tx;
        double ly = ty;
        double lz = tz;
        int steps = 0;
        long clientOffset = 1 + rnd.nextInt(49);
        // server: transactions, replies, client ticks, positions sent
        int txCounter = 0;
        java.util.Map<Integer, Integer> pongTicks = new java.util.HashMap<>();
        int clientTicks = 0;
        List<double[]> sentUpdates = new ArrayList<>();
        int rotationSeq = 0;
        List<float[]> rotationsBySeq = new ArrayList<>();
        rotationsBySeq.add(new float[]{0f, 0f});
        List<Integer> rotationTicks = new ArrayList<>();
        rotationTicks.add(0);
        List<int[]> pendingAttacks = new ArrayList<>();

        for (int tick = 0; tick < 1200; tick++) {
            long now = base + tick * 50L;
            Clock.set(now);
            if (spikes && rnd.nextDouble() < 0.01) {
                spikeUntil = now + 200 + rnd.nextInt(400);
            }
            // ---- server, tick start: arrivals from the client (in order) ----
            while (!up.isEmpty() && up.peekFirst().arrive <= now) {
                Up u = up.pollFirst();
                if (u.type == 0) {
                    pongTicks.put(u.txId, clientTicks);
                    continue;
                }
                if (u.type == 2) {
                    clientTicks++;
                    continue;
                }
                if (u.type == 3) {
                    rotationSeq++;
                    rotationsBySeq.add(new float[]{u.yaw, u.pitch});
                    rotationTicks.add(clientTicks);
                    // a hit waiting for the rotation of its tick
                    continue;
                }
                pendingAttacks.add(new int[]{rotationSeq, clientTicks});
                continue;
            }
            // judging the hits (main thread, end of packet processing)
            for (int[] pa : pendingAttacks) {
                int stampSeq = pa[0];
                int stampTick = pa[1];
                List<float[]> cand = new ArrayList<>();
                float[] exact = null;
                for (int s2 = stampSeq + 1; s2 <= rotationSeq; s2++) {
                    if (rotationTicks.get(s2) == stampTick) {
                        exact = rotationsBySeq.get(s2);
                        break;
                    }
                }
                if (exact != null) {
                    cand.add(exact);
                } else if (clientTicks > stampTick) {
                    cand.add(rotationsBySeq.get(stampSeq));
                } else {
                    cand.add(rotationsBySeq.get(stampSeq));
                    if (stampSeq + 1 <= rotationSeq) {
                        cand.add(rotationsBySeq.get(stampSeq + 1));
                    }
                }
                List<double[]> recent = sentUpdates.subList(Math.max(0, sentUpdates.size() - 20), sentUpdates.size());
                List<double[]> centers = HitboxResolver.displayCenters(new ArrayList<>(recent),
                        seq -> pongTicks.getOrDefault((int) seq, -1), stampTick);
                if (centers.isEmpty()) {
                    continue;
                }
                List<double[]> boxes = new ArrayList<>();
                for (double[] c : centers) {
                    boxes.add(new double[]{c[0] - w / 2, c[1], c[2] - w / 2, c[0] + w / 2, c[1] + h, c[2] + w / 2});
                }
                double miss = HitboxResolver.miss(ax, ay, az, new double[]{eye}, cand, boxes, expand, 7.0);
                if (miss == Double.MAX_VALUE) {
                    continue;
                }
                out.attacks++;
                out.maxMiss = Math.max(out.maxMiss, miss);
                if (miss > threshold) {
                    out.over++;
                }
            }
            pendingAttacks.clear();
            // ---- server: transaction (scheduler), then the target moves ----
            int id = txCounter++;
            if (tick % 8 == 0) {
                double ang = rnd.nextDouble() * Math.PI * 2;
                double sp = 0.15 + rnd.nextDouble() * 0.15;
                vx = Math.cos(ang) * sp;
                vz = Math.sin(ang) * sp;
            }
            if (ground && rnd.nextDouble() < 0.1) {
                vy = 0.42;
                ground = false;
            }
            tx += vx;
            tz += vz;
            double dist = Math.hypot(tx - ax, tz - az);
            if (dist > 3.2 || dist < 1.8) {
                double k = (dist > 3.2 ? 3.0 : 2.0) / dist;
                tx = ax + (tx - ax) * k;
                tz = az + (tz - az) * k;
            }
            if (!ground) {
                ty += vy;
                vy = (vy - 0.08) * 0.98;
                if (ty <= 64.0) {
                    ty = 64.0;
                    ground = true;
                    vy = 0;
                }
            }
            // sample recorded at the scheduler (position already updated by the packets)
            history.record(targetId, tx - w / 2, ty, tz - w / 2, tx + w / 2, ty + h, tz + w / 2);
            long delay = d1 + rnd.nextInt(jitter + 1) + (now < spikeUntil ? spikeUntil - now : 0);
            Down t = new Down();
            t.type = 1;
            t.txId = id;
            t.arrive = Math.max(lastDown, now + delay);
            lastDown = t.arrive;
            down.addLast(t);
            if (tick % 2 == phase) {
                Down p = new Down();
                p.type = 0;
                p.x = tx;
                p.y = ty;
                p.z = tz;
                p.arrive = Math.max(lastDown, now + 1 + delay);
                lastDown = p.arrive;
                down.addLast(p);
                sentUpdates.add(new double[]{id, tx, ty, tz});
            }

            // ---- client: one tick ----
            long ct = now + clientOffset;
            List<Up> sent = new ArrayList<>();
            while (!down.isEmpty() && down.peekFirst().arrive <= ct) {
                Down d = down.pollFirst();
                if (d.type == 0) {
                    lx = d.x;
                    ly = d.y;
                    lz = d.z;
                    steps = 3;
                } else {
                    Up pong = new Up();
                    pong.type = 0;
                    pong.txId = d.txId;
                    sent.add(pong);
                }
            }
            // hit (before the interpolation step)
            if (tick > 40 && rnd.nextDouble() < 0.25) {
                double minX = cx - w / 2;
                double minZ = cz - w / 2;
                double px;
                double py;
                double pz;
                if (cheat <= 0.0) {
                    px = minX + 0.02 + rnd.nextDouble() * (w - 0.04);
                    py = cy + 0.05 + rnd.nextDouble() * (h - 0.1);
                    pz = minZ + 0.02 + rnd.nextDouble() * (w - 0.04);
                } else {
                    double extra = cheat * (0.5 + 0.5 * rnd.nextDouble());
                    double ang = Math.atan2(cz - az, cx - ax) + Math.PI / 2 * (rnd.nextBoolean() ? 1 : -1);
                    px = cx + Math.cos(ang) * (w / 2 + extra);
                    pz = cz + Math.sin(ang) * (w / 2 + extra);
                    py = cy + 0.3 + rnd.nextDouble() * (h - 0.6);
                }
                double dx = px - ax;
                double dy = py - (ay + eye);
                double dz = pz - az;
                Up a = new Up();
                a.type = 1;
                a.yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                a.pitch = (float) Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz)));
                sent.add(a);
                Up rot = new Up();
                rot.type = 3;
                rot.yaw = a.yaw;
                rot.pitch = a.pitch;
                sent.add(rot);
            } else {
                // follows the drawn center with a bit of noise
                double dx = cx + (rnd.nextDouble() - 0.5) * 0.3 - ax;
                double dy = cy + 1.0 + (rnd.nextDouble() - 0.5) * 0.6 - (ay + eye);
                double dz = cz + (rnd.nextDouble() - 0.5) * 0.3 - az;
                Up rot = new Up();
                rot.type = 3;
                rot.yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                rot.pitch = (float) Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz)));
                sent.add(rot);
            }
            Up end = new Up();
            end.type = 2;
            sent.add(end);
            long upDelay = d2 + rnd.nextInt(jitter + 1) + (now < spikeUntil ? spikeUntil - now : 0);
            for (Up u : sent) {
                u.arrive = Math.max(lastUp, ct + upDelay);
                lastUp = u.arrive;
                up.addLast(u);
            }
            if (steps > 0) {
                cx += (lx - cx) / steps;
                cy += (ly - cy) / steps;
                cz += (lz - cz) / steps;
                steps--;
            }
        }
    }
}
