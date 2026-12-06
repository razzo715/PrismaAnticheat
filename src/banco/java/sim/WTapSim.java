package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.SuperKnockbackCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Bench only: a W-tap module that releases every movement key at once with fixed times, and
 * three ideas measured on it and on real recordings.
 *
 * <p>The module is written from a description of the module, nothing else: after an attack packet (mode 0) it waits a
 * delay in milliseconds of real time, then at every client tick it releases forward, backward, left and right
 * together; once the release time has passed it presses forward again, if the player still holds it. CHOSEN (the
 * description does not say it): the release time counts from the first tick that applies it, which gives the
 * expected sequence with the default values (release one tick after the hit, forward again two ticks
 * later). Mode 1 starts when the client sees the target hurt (a round trip after the hit): shown only.
 *
 * <p>The client is the vanilla order of one tick: the attack (handleKeybinds), PLAYER_INPUT when a key changes,
 * STOP/START sprint when the client's sprint changes (it drops without forward, it comes back with forward and the
 * sprint key; a sprint hit drops it on the client, which turns it back on in the same tick without telling the
 * server), the movement, the tick end. A tick runs at the first frame after its time (60, 144 or 240 frames a
 * second), so the delays in ms give nearly fixed ticks, not exact ones. Packets reach the server in order; the
 * checks count client ticks, so the network delay changes nothing here and is not modelled.
 *
 * <p>The probe reuses superknockback C's attempts without copying them: a second {@link SuperKnockbackCheck}, on
 * its own {@link PlayerData}, sees the forward key as its "sprint key" (with forward always held, so a W-tap does
 * not break the attempt) and a STOP/START that mirror forward, and every hit as a sprint hit. Its own windows
 * ({@code earlyDrop}, {@code lateDrop}, {@code maxResetTicks}) and its own {@code Attempt} decide which releases of
 * forward go with a hit; the bench reads each attempt (reflection on {@code open}) when the check closes it. The
 * plugin's code is not touched.
 *
 * <p>Measured, per variant of the generator and per recording:
 * <ul>
 *   <li>idea 1: of the attempts made while A or D was held, how many release A/D in the same PLAYER_INPUT as W;</li>
 *   <li>idea 2: offset (release tick - hit tick) and duration (press tick - release tick): mean, standard
 *       deviation and share of the most frequent value;</li>
 *   <li>idea 3: share of the hits within 3.5 blocks followed by an attempt;</li>
 *   <li>the releases of forward with a hit within 10 ticks that fall outside C's windows (no attempt).</li>
 * </ul>
 * The plugin's own superknockback (A, B, C) runs on the same packets: its flags and C attempts are shown.
 *
 * <p>Recordings ({@code /prisma record}): the arguments are CSV files or folders (only files whose name starts with
 * {@code legit}). A hit is the #AIM row (one per client tick end) whose {@code hitAgo} starts again, its distance
 * the one from the eyes to the box of the target in that row; the keys are the #INPUT rows of source
 * {@code input} (1.21.2+) before it. The recordings do not hold the sprint packets: for the plugin's superknockback
 * the sprint is rebuilt from the keys with the vanilla rule (an approximation: only shown). Without arguments only
 * the generator runs.
 */
public final class WTapSim {

    enum Mode { NONE, HIT, HURT }

    /** One setting of the module. NONE = the same player without the module. */
    static final class Variant {
        final String name;
        final Mode mode;
        final int delayMs;
        final int releaseMs;
        final int everyMin;
        final int everyMax;
        final double chance;
        final double maxDistance;

        Variant(String name, Mode mode, int delayMs, int releaseMs, int everyMin, int everyMax, double chance,
                double maxDistance) {
            this.name = name;
            this.mode = mode;
            this.delayMs = delayMs;
            this.releaseMs = releaseMs;
            this.everyMin = everyMin;
            this.everyMax = everyMax;
            this.chance = chance;
            this.maxDistance = maxDistance;
        }
    }

    static final Variant[] VARIANTS = {
            new Variant("senza modulo", Mode.NONE, 0, 0, 1, 1, 0.0, 0.0),
            new Variant("fabbrica 40/60", Mode.HIT, 40, 60, 1, 1, 1.0, 3.5),
            new Variant("tempi 0/30", Mode.HIT, 0, 30, 1, 1, 1.0, 3.5),
            new Variant("tempi 100/100", Mode.HIT, 100, 100, 1, 1, 1.0, 3.5),
            new Variant("tempi 200/150", Mode.HIT, 200, 150, 1, 1, 1.0, 3.5),
            new Variant("ogni 2-3 colpi", Mode.HIT, 40, 60, 2, 3, 1.0, 3.5),
            new Variant("probabilita' 50%", Mode.HIT, 40, 60, 1, 1, 0.5, 3.5),
            new Variant("modo 1 (ferito)", Mode.HURT, 40, 60, 1, 1, 1.0, 7.0),
    };

    /** A hit is followed by a W-tap if C opened an attempt on it. Releases this close to a hit are "occasions". */
    private static final int NEAR_TICKS = 10;
    /** A release of forward is a W-tap only if forward comes back within this many ticks. */
    private static final int MAX_TAP_TICKS = 20;

    private static final Field OPEN;
    private static final Method SETTING;

    static {
        try {
            OPEN = SuperKnockbackCheck.class.getDeclaredField("open");
            OPEN.setAccessible(true);
            SETTING = Check.class.getDeclaredMethod("setting", String.class, double.class);
            SETTING.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // ================================================================ the measures

    /** One attempt closed by the probe, with what the bench knows about its release. */
    static final class Tap {
        long hit;
        long drop;
        long press = Long.MIN_VALUE;
        boolean sideBefore;
        boolean sideReleased;
    }

    /** What a session (or a recording) gives. */
    static final class Stats {
        int ticks;
        int hits;
        int sprintHits;
        int nearHits;
        int nearHitsWithTap;
        int occasionsIn;
        int occasionsOut;
        final List<Tap> taps = new ArrayList<>();
        int realFlagsA;
        int realFlagsB;
        int realFlagsC;
        int realAttemptsC;
        int realRoboticC;
        int probeRobotic;
        int otherFlags;

        void add(Stats o) {
            ticks += o.ticks;
            hits += o.hits;
            sprintHits += o.sprintHits;
            nearHits += o.nearHits;
            nearHitsWithTap += o.nearHitsWithTap;
            occasionsIn += o.occasionsIn;
            occasionsOut += o.occasionsOut;
            taps.addAll(o.taps);
            realFlagsA += o.realFlagsA;
            realFlagsB += o.realFlagsB;
            realFlagsC += o.realFlagsC;
            realAttemptsC += o.realAttemptsC;
            realRoboticC += o.realRoboticC;
            probeRobotic += o.probeRobotic;
            otherFlags += o.otherFlags;
        }
    }

    // ================================================================ the packets, server side

    /**
     * The server side: the plugin's PlayerData with its superknockback, and the probe (a second superknockback on
     * its own PlayerData). One call per packet, in the order of a client tick.
     */
    static final class Server {
        final PlayerData data;
        final PlayerData probeData;
        final SuperKnockbackCheck probe;
        final Stats stats;
        final long earlyDrop;
        final long lateDrop;
        /** The keys as the server last saw them. */
        float forward;
        float sideways;
        boolean sprintKey;
        boolean keysKnown;
        boolean serverSprint;
        Object lastOpen;
        final List<long[]> hits = new ArrayList<>();
        /** {release tick, press tick or MIN, side held before, side released in the same packet}. */
        final List<long[]> releases = new ArrayList<>();
        final Map<Long, long[]> releaseByTick = new HashMap<>();

        Server(long seed, Stats stats) {
            this.stats = stats;
            this.data = new PlayerData(new UUID(207L, seed), "wtap");
            data.setEntityId(9);
            data.setClientProtocol(774);
            this.probeData = new PlayerData(new UUID(2070L, seed), "sonda");
            probeData.setEntityId(10);
            probeData.setClientProtocol(774);
            this.probe = new SuperKnockbackCheck(probeData);
            probeData.getContext().packetSprinting = true;
            try {
                this.earlyDrop = (long) (double) SETTING.invoke(probe, "earlyDrop", 3.0);
                this.lateDrop = (long) (double) SETTING.invoke(probe, "lateDrop", 2.0);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            Check.testSink = (check, info) -> {
                if (check == probe) {
                    return;
                }
                if (check.getName().equals("superknockback")) {
                    if (info.startsWith("A")) {
                        stats.realFlagsA++;
                    } else if (info.startsWith("B")) {
                        stats.realFlagsB++;
                    } else {
                        stats.realFlagsC++;
                    }
                } else {
                    stats.otherFlags++;
                }
            };
        }

        void attack(double distance) {
            long tick = data.getClientTick();
            stats.hits++;
            if (data.getContext().packetSprinting) {
                stats.sprintHits++;
            }
            boolean near = distance <= 3.5;
            if (near) {
                stats.nearHits++;
            }
            hits.add(new long[]{tick, near ? 1 : 0});
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 1));
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
            probe.onPacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, 1));
            poll();
        }

        void input(float forward, float sideways, boolean sprintKey) {
            boolean wasForward = keysKnown && this.forward > 0f;
            boolean nowForward = forward > 0f;
            boolean sideBefore = keysKnown && this.sideways != 0f;
            long tick = data.getClientTick();
            MovementContext c = data.getContext();
            c.inputForward = forward;
            c.inputSideways = sideways;
            c.inputSprint = sprintKey;
            c.inputKnown = true;
            data.getSuperKnockbackCheck().onInput(forward, sprintKey);
            // the probe: forward is its "sprint key", with forward always held
            probe.onInput(1f, nowForward);
            poll();
            if (keysKnown && wasForward && !nowForward) {
                long[] r = {tick, Long.MIN_VALUE, sideBefore ? 1 : 0, sideBefore && sideways == 0f ? 1 : 0};
                releases.add(r);
                releaseByTick.put(tick, r);
                probe.onPacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 0));
                poll();
            } else if (keysKnown && !wasForward && nowForward) {
                for (int i = releases.size() - 1; i >= 0; i--) {
                    long[] r = releases.get(i);
                    if (r[1] == Long.MIN_VALUE) {
                        r[1] = tick;
                    }
                    break;
                }
                probe.onPacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, 1));
                poll();
            }
            this.forward = forward;
            this.sideways = sideways;
            this.sprintKey = sprintKey;
            this.keysKnown = true;
        }

        void sprint(boolean on) {
            serverSprint = on;
            data.getContext().packetSprinting = on;
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SPRINT_STATE, on ? 1 : 0));
        }

        void moveAndTickEnd() {
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            probe.onPacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            data.onTickEnd();
            probeData.onTickEnd();
            probe.onPacketSignal(new PacketSignal(PacketSignal.Type.TICK_END, 0));
            poll();
            stats.ticks++;
        }

        /** Reads the probe's open attempt: when it closes, it becomes a Tap. */
        private void poll() {
            Object now;
            try {
                now = OPEN.get(probe);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
            if (lastOpen != null && now != lastOpen) {
                close(lastOpen);
            }
            lastOpen = now;
        }

        private void close(Object attempt) {
            try {
                Class<?> k = attempt.getClass();
                Tap t = new Tap();
                t.hit = field(k, "hit").getLong(attempt);
                t.drop = field(k, "drop").getLong(attempt);
                pendingTaps.add(t);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        final List<Tap> pendingTaps = new ArrayList<>();

        /** End of the run: taps get their press and their A/D, occasions are counted. */
        void finish() {
            if (lastOpen != null) {
                close(lastOpen);
                lastOpen = null;
            }
            java.util.Set<Long> attemptDrops = new java.util.HashSet<>();
            java.util.Set<Long> attemptHits = new java.util.HashSet<>();
            for (Tap t : pendingTaps) {
                long[] r = releaseByTick.get(t.drop);
                if (r == null) {
                    continue;
                }
                if (r[1] != Long.MIN_VALUE && r[1] - r[0] <= MAX_TAP_TICKS) {
                    t.press = r[1];
                }
                t.sideBefore = r[2] == 1;
                t.sideReleased = r[3] == 1;
                attemptDrops.add(t.drop);
                attemptHits.add(t.hit);
                stats.taps.add(t);
            }
            for (long[] h : hits) {
                if (h[1] == 1 && attemptHits.contains(h[0])) {
                    stats.nearHitsWithTap++;
                }
            }
            int hi = 0;
            for (long[] r : releases) {
                if (r[1] == Long.MIN_VALUE || r[1] - r[0] > MAX_TAP_TICKS) {
                    continue;
                }
                while (hi < hits.size() && hits.get(hi)[0] < r[0] - NEAR_TICKS) {
                    hi++;
                }
                boolean nearHit = hi < hits.size() && hits.get(hi)[0] <= r[0] + NEAR_TICKS;
                if (attemptDrops.contains(r[0])) {
                    stats.occasionsIn++;
                } else if (nearHit) {
                    stats.occasionsOut++;
                }
            }
            int[] real = data.getSuperKnockbackCheck().getStats();
            stats.realAttemptsC += real[0];
            stats.realRoboticC += real[1];
            stats.probeRobotic += probe.getStats()[1];
            Check.testSink = null;
        }

        private static Field field(Class<?> k, String name) throws NoSuchFieldException {
            Field f = k.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }
    }

    // ================================================================ the generator

    /** One session of a player fighting a target, with the module of the variant (or none). */
    static Stats session(Variant v, long seed, int seconds) {
        Random rnd = new Random(seed);
        Stats stats = new Stats();
        Server server = new Server(seed, stats);
        int[] fpsChoice = {60, 144, 240};
        double frameMs = 1000.0 / fpsChoice[rnd.nextInt(fpsChoice.length)];
        int ping = 30 + rnd.nextInt(90);
        long base = 1_000_000L;
        int ticks = seconds * 20;
        double distance = 3.0;
        int cooldown = 0;
        int sideTicks = 0;
        float side = 0f;
        int backOff = 0;
        boolean sprinting = false;
        boolean sentSprint = false;
        boolean sentInput = false;
        float sentForward = 0f;
        float sentSide = 0f;
        int hitCounter = 0;
        int every = v.everyMin;
        double releaseFrom = Double.MAX_VALUE;
        double releaseFor = 0.0;
        double releaseUntil = -1.0;
        List<double[]> hurtSeen = new ArrayList<>();
        for (int k = 0; k < ticks; k++) {
            double t = base + k * 50.0 + rnd.nextDouble() * frameMs;
            Clock.set((long) t);
            // ---- the player's intent ----
            distance = Math.max(1.8, Math.min(4.6, distance + rnd.nextGaussian() * 0.12));
            if (--sideTicks <= 0) {
                double r = rnd.nextDouble();
                side = r < 0.4 ? 1f : (r < 0.8 ? -1f : 0f);
                sideTicks = 10 + rnd.nextInt(30);
            }
            if (backOff > 0) {
                backOff--;
            } else if (rnd.nextDouble() < 0.01) {
                // the player lets go of forward on their own (backing off, aiming): 3-20 ticks
                backOff = 3 + rnd.nextInt(18);
            }
            boolean wantForward = backOff == 0;
            // ---- handleKeybinds: the attack ----
            if (cooldown > 0) {
                cooldown--;
            }
            if (cooldown == 0 && distance <= 3.0 && rnd.nextDouble() < 0.8) {
                cooldown = 10 + rnd.nextInt(5);
                server.attack(distance);
                if (sprinting) {
                    // the sprint hit drops sprint on the client, which turns it back on below without a packet
                    sprinting = false;
                }
                if (v.mode == Mode.HIT && distance <= v.maxDistance) {
                    hitCounter++;
                    if (hitCounter >= every) {
                        hitCounter = 0;
                        every = v.everyMin + rnd.nextInt(v.everyMax - v.everyMin + 1);
                        if (rnd.nextDouble() < v.chance) {
                            releaseFrom = t + v.delayMs;
                            releaseFor = v.releaseMs;
                            releaseUntil = -1.0;
                        }
                    }
                } else if (v.mode == Mode.HURT && distance <= v.maxDistance) {
                    // the client sees the target hurt a round trip later
                    hurtSeen.add(new double[]{t + 2.0 * ping + rnd.nextInt(20)});
                }
            }
            if (v.mode == Mode.HURT) {
                for (int i = hurtSeen.size() - 1; i >= 0; i--) {
                    if (hurtSeen.get(i)[0] <= t) {
                        hurtSeen.remove(i);
                        hitCounter++;
                        if (hitCounter >= every) {
                            hitCounter = 0;
                            if (rnd.nextDouble() < v.chance) {
                                releaseFrom = t + v.delayMs;
                                releaseFor = v.releaseMs;
                                releaseUntil = -1.0;
                            }
                        }
                    }
                }
            }
            // ---- the keys of this tick ----
            float forward = wantForward ? 1f : 0f;
            float sideways = side;
            if (t >= releaseFrom) {
                if (releaseUntil < 0.0) {
                    // CHOSEN: the release time counts from the first tick that applies it
                    releaseUntil = t + releaseFor;
                }
                if (t < releaseUntil) {
                    forward = 0f;
                    sideways = 0f;
                } else {
                    releaseFrom = Double.MAX_VALUE;
                    releaseUntil = -1.0;
                }
            }
            if (!sentInput || forward != sentForward || sideways != sentSide) {
                server.input(forward, sideways, true);
                sentInput = true;
                sentForward = forward;
                sentSide = sideways;
            }
            // ---- the client's sprint ----
            if (sprinting && forward <= 0f) {
                sprinting = false;
            } else if (!sprinting && forward > 0f) {
                sprinting = true;
            }
            if (sprinting != sentSprint) {
                server.sprint(sprinting);
                sentSprint = sprinting;
            }
            server.moveAndTickEnd();
        }
        server.finish();
        return stats;
    }

    // ================================================================ the recordings

    /** One client tick of a recording: the hit (and its distance) and the PLAYER_INPUT rows before its end. */
    static final class RecTick {
        boolean hit;
        double distance = Double.NaN;
        final List<float[]> inputs = new ArrayList<>(1);
    }

    static List<RecTick> read(File file) throws IOException {
        List<RecTick> out = new ArrayList<>();
        RecTick cur = new RecTick();
        String[] aimCols = null;
        long prevHitAgo = Long.MIN_VALUE;
        try (BufferedReader in = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#AIM tick")) {
                    aimCols = line.substring(5).trim().split(",", -1);
                    continue;
                }
                if (line.startsWith("#INPUT ")) {
                    String[] p = line.substring(7).trim().split(",", -1);
                    if (p.length < 8 || p[0].isEmpty() || !Character.isDigit(p[0].charAt(0))
                            || !p[2].equals("input")) {
                        continue;
                    }
                    try {
                        cur.inputs.add(new float[]{Float.parseFloat(p[3]), Float.parseFloat(p[4]),
                                p[7].equals("true") ? 1f : 0f});
                    } catch (NumberFormatException e) {
                        // a broken row: skipped
                    }
                    continue;
                }
                if (line.startsWith("#AIM ") && aimCols != null) {
                    String[] p = line.substring(5).trim().split(",", -1);
                    Map<String, String> row = new HashMap<>();
                    for (int i = 0; i < Math.min(p.length, aimCols.length); i++) {
                        row.put(aimCols[i], p[i]);
                    }
                    String ha = row.getOrDefault("hitAgo", "");
                    if (!ha.isEmpty()) {
                        try {
                            long hv = (long) Double.parseDouble(ha);
                            if (prevHitAgo == Long.MIN_VALUE || hv < prevHitAgo) {
                                cur.hit = true;
                            }
                            prevHitAgo = hv;
                        } catch (NumberFormatException e) {
                            // not a number: no hit
                        }
                    }
                    cur.distance = distance(row);
                    out.add(cur);
                    cur = new RecTick();
                }
            }
        }
        return out;
    }

    /** From the eyes to the box of the target of the #AIM row (NaN if not known). */
    private static double distance(Map<String, String> row) {
        try {
            double ex = Double.parseDouble(row.get("eyeX"));
            double ey = Double.parseDouble(row.get("eyeY"));
            double ez = Double.parseDouble(row.get("eyeZ"));
            double tx = Double.parseDouble(row.get("earlyX"));
            double ty = Double.parseDouble(row.get("earlyY"));
            double tz = Double.parseDouble(row.get("earlyZ"));
            double w = Double.parseDouble(row.get("width"));
            double h = Double.parseDouble(row.get("height"));
            double dx = Math.max(Math.abs(ex - tx) - w / 2.0, 0.0);
            double dz = Math.max(Math.abs(ez - tz) - w / 2.0, 0.0);
            double dy = ey >= ty && ey <= ty + h ? 0.0 : Math.min(Math.abs(ey - ty), Math.abs(ey - ty - h));
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    static Stats replay(List<RecTick> ticks, long seed) {
        Stats stats = new Stats();
        Server server = new Server(seed, stats);
        long now = 1_000_000L;
        boolean sprinting = false;
        float forward = 0f;
        boolean sprintKey = false;
        for (RecTick t : ticks) {
            now += 50L;
            Clock.set(now);
            if (t.hit) {
                server.attack(Double.isNaN(t.distance) ? 99.0 : t.distance);
            }
            for (float[] in : t.inputs) {
                forward = in[0];
                sprintKey = in[2] > 0.5f;
                server.input(in[0], in[1], sprintKey);
            }
            // the sprint packets are not recorded: rebuilt from the keys (vanilla rule, approximate)
            if (sprinting && forward <= 0f) {
                sprinting = false;
            } else if (!sprinting && forward > 0f && sprintKey) {
                sprinting = true;
            }
            if (sprinting != server.serverSprint) {
                server.sprint(sprinting);
            }
            server.moveAndTickEnd();
        }
        server.finish();
        return stats;
    }

    // ================================================================ output

    private static String dist(List<Long> values) {
        if (values.isEmpty()) {
            return String.format(Locale.ROOT, "%-30s", "-");
        }
        double mean = 0.0;
        for (long x : values) {
            mean += x;
        }
        mean /= values.size();
        double var = 0.0;
        for (long x : values) {
            var += (x - mean) * (x - mean);
        }
        double sd = Math.sqrt(var / values.size());
        TreeMap<Long, Integer> counts = new TreeMap<>();
        for (long x : values) {
            counts.merge(x, 1, Integer::sum);
        }
        long mode = 0;
        int best = -1;
        for (Map.Entry<Long, Integer> e : counts.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                mode = e.getKey();
            }
        }
        return String.format(Locale.ROOT, "%5.2f sd %4.2f mode %3d (%3.0f%%)", mean, sd, mode,
                100.0 * best / values.size());
    }

    private static String spread(List<Long> values) {
        TreeMap<Long, Integer> counts = new TreeMap<>();
        for (long x : values) {
            counts.merge(x, 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Long, Integer> e : counts.entrySet()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    /** Per-session standard deviation of the offsets, min-max over the sessions. */
    private static String sdRange(List<Stats> sessions, boolean duration) {
        double lo = Double.MAX_VALUE;
        double hi = -1.0;
        for (Stats s : sessions) {
            List<Long> v = values(s, duration);
            if (v.size() < 5) {
                continue;
            }
            double mean = 0.0;
            for (long x : v) {
                mean += x;
            }
            mean /= v.size();
            double var = 0.0;
            for (long x : v) {
                var += (x - mean) * (x - mean);
            }
            double sd = Math.sqrt(var / v.size());
            lo = Math.min(lo, sd);
            hi = Math.max(hi, sd);
        }
        return hi < 0 ? "-" : String.format(Locale.ROOT, "%.2f-%.2f", lo, hi);
    }

    private static List<Long> values(Stats s, boolean duration) {
        List<Long> v = new ArrayList<>();
        for (Tap t : s.taps) {
            if (duration) {
                if (t.press != Long.MIN_VALUE) {
                    v.add(t.press - t.drop);
                }
            } else {
                v.add(t.drop - t.hit);
            }
        }
        return v;
    }

    private static void row(String name, Stats s, List<Stats> sessions) {
        int side = 0;
        int sideReleased = 0;
        for (Tap t : s.taps) {
            if (t.sideBefore) {
                side++;
                if (t.sideReleased) {
                    sideReleased++;
                }
            }
        }
        List<Long> offsets = values(s, false);
        List<Long> durations = values(s, true);
        System.out.printf(Locale.ROOT, "%-34s %6d %5d %5d | %5d %5d %5d | %4d/%-4d %5.1f%% | %s | %s | %5.1f%%"
                        + " | %3d %3d %3d %4d/%-4d %4d %5d%n",
                name, s.ticks, s.hits, s.nearHits, s.taps.size(), s.occasionsIn, s.occasionsOut,
                sideReleased, side, side == 0 ? 0.0 : 100.0 * sideReleased / side,
                dist(offsets), dist(durations),
                s.nearHits == 0 ? 0.0 : 100.0 * s.nearHitsWithTap / s.nearHits,
                s.realFlagsA, s.realFlagsB, s.realFlagsC, s.realRoboticC, s.realAttemptsC, s.probeRobotic,
                s.otherFlags);
        if (!offsets.isEmpty()) {
            System.out.println("       offset " + spread(offsets) + "   duration " + spread(durations)
                    + (sessions == null ? "" : "   sd per session: offset " + sdRange(sessions, false)
                    + ", duration " + sdRange(sessions, true)));
        }
    }

    private static void header() {
        System.out.println("                                     tick  hits <3.5 | tries occ.i occ.o |  idea 1 A/D    |"
                + " idea 2 offset (tick)          | idea 2 duration (tick)        | idea 3 |"
                + " superknockback A B C, C robot/tries, probe robot, other checks");
    }

    public static void main(String[] args) throws IOException {
        long started = System.nanoTime();
        int sessions = 20;
        int seconds = 120;
        List<File> files = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("SESSIONI=")) {
                sessions = Integer.parseInt(a.substring(9));
                continue;
            }
            File f = new File(a);
            if (f.isDirectory()) {
                File[] list = f.listFiles((d, n) -> n.startsWith("legit") && n.endsWith(".csv"));
                if (list != null) {
                    Arrays.sort(list);
                    files.addAll(Arrays.asList(list));
                }
            } else if (f.isFile()) {
                files.add(f);
            }
        }
        Server probeOfWindows = new Server(0L, new Stats());
        Check.testSink = null;
        System.out.println("W-TAP THAT RELEASES EVERY KEY - generator from a description of the module, "
                + sessions + " sessions of " + seconds + " s per variant");
        System.out.println("superknockback C windows reused (probe): release from " + probeOfWindows.earlyDrop
                + " ticks before to " + probeOfWindows.lateDrop + " ticks after the hit");
        System.out.println("tries = attempts opened by the probe (W released around a hit); occ.i / occ.o ="
                + " releases of W pressed again within " + MAX_TAP_TICKS + " ticks with a hit within " + NEAR_TICKS
                + " ticks, inside / outside the windows");
        System.out.println("idea 1 = attempts with A/D held: A/D released in the same PLAYER_INPUT as W;"
                + " idea 2 = offset (release - hit) and duration (press again - release): mean, sd, mode;"
                + " idea 3 = hits within 3.5 followed by an attempt");
        System.out.println("the plugin's superknockback on the same packets: flags A, B, C and C attempts"
                + " (robotic/total); probe robot = C's 'robotic' rule applied to W (only shown)");
        header();
        for (Variant v : VARIANTS) {
            Stats total = new Stats();
            List<Stats> per = new ArrayList<>();
            for (int s = 0; s < sessions; s++) {
                Stats st = session(v, 207L + 31L * s + v.name.hashCode(), seconds);
                per.add(st);
                total.add(st);
            }
            row(v.name + (v.mode == Mode.HURT ? " (only shown)" : ""), total, per);
        }
        if (!files.isEmpty()) {
            System.out.println();
            System.out.println("RECORDINGS (" + files.size() + " files): hit = hitAgo starting again, keys from the"
                    + " #INPUT rows; the sprint packets are not recorded, for the plugin's superknockback it is"
                    + " rebuilt from the keys (approximate, only shown)");
            header();
            Stats all = new Stats();
            List<Stats> per = new ArrayList<>();
            long seed = 1;
            for (File f : files) {
                Stats st = replay(read(f), seed++);
                String name = f.getName();
                row(name.length() > 34 ? name.substring(0, 34) : name, st, null);
                if (st.hits >= 30) {
                    per.add(st);
                    all.add(st);
                }
            }
            row("with combat (>= 30 hits): " + per.size(), all, per);
        }
        System.out.printf(Locale.ROOT, "%nduration %d s%n", (System.nanoTime() - started) / 1_000_000_000L);
    }
}
