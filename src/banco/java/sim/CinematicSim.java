package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Bench for the cinematic camera detector (0.12.1).
 *
 * The cinematic camera ("smooth camera", F8) is a client-side filter: no packet says it is on, PrismaAC has to
 * recognize it from the rotations, and while it is recognized the aim checks stand aside (the filter puts every
 * rotation off the mouse grid, like an aimbot would). Whatever the detector accepts as "cinematic" is therefore an
 * exemption: an aimbot that passes for cinematic switches the aim checks off.
 *
 * Every player first plays WARM ticks with the normal camera (the sensitivity gets learned, as on a real server),
 * then:
 * <ul>
 *   <li>CINE_FIGHT / CINE_LOOK: presses F8. A human hand (integer mouse counts) through the smooth camera, fighting
 *       a strafing target or looking around with pauses, now and then opening the chat or the inventory (the camera
 *       freezes, the filter keeps its state). The filter is modeled on the observed behavior of the client: per
 *       axis it chases the accumulated mouse input, covering a share of the remaining distance proportional to the
 *       frame time and to the sensitivity factor, and a growing step only grows halfway toward the new value each
 *       frame. Frames come at the player's fps (40-240), the rotation is a float like the client's;</li>
 *   <li>HUMAN and the AimGen aimbots (LERP, RANDOM_LERP...) with the normal camera;</li>
 *   <li>SLOW_LERP: exponential approach with a slow factor (0.05-0.2), the closest an aimbot gets to the filter;</li>
 *   <li>FAKE_TAIL: an aimbot that knows the detector: LERP 0.35, and every 6 s a fake 8-tick tail with the decay of
 *       the player's sensitivity on both axes.</li>
 * </ul>
 * For each kind: share of rotations judged cinematic and share of players flagged by each aim check (only after the
 * warm-up).
 *
 * Usage: CinematicSim [players] [ticks] [warm-up ticks]
 */
public final class CinematicSim {

    private CinematicSim() {
    }

    enum Kind { HUMAN, CINE_FIGHT, CINE_LOOK, LERP, RANDOM_LERP, CONSTANT, GCD_LERP, ASSIST, LOCK, SLOW_LERP, FAKE_TAIL }

    /** Rotations, one per tick: {delta yaw, delta pitch, yaw, pitch}; both deltas 0 = no rotation packet. */
    private static final class Stream {
        final List<float[]> ticks = new ArrayList<>();
        int warm;
    }

    /** One axis of the smooth camera. */
    static final class Smooth {
        double target;
        double done;
        double last;

        /** @param input mouse input of this frame (counts x factor), @param share frame time x factor */
        double frame(double input, double share) {
            target += input;
            double gap = target - done;
            double half = (last + gap) * 0.5;
            if (Math.signum(gap) * gap > Math.signum(gap) * last) {
                gap = half; // a step that grows only grows halfway per frame
            }
            last = half;
            done += gap * share;
            return gap * share;
        }
    }

    static double slider(long seed) {
        Random r = new Random(seed ^ 0x5DEECE66DL);
        return r.nextDouble() < 0.33 ? 0.5 : (20 + r.nextInt(101)) / 142.0;
    }

    static double factor(double slider) {
        double sd = slider * 0.6 + 0.2;
        return sd * sd * sd * 8.0;
    }

    // ------------------------------------------------------------------ the hand

    /**
     * A human hand for n ticks: the normal camera for the first {@code warm} ticks, then (if {@code smooth}) the
     * cinematic one. Fight: tracks a strafing target; otherwise pans with pauses.
     */
    static Stream hand(boolean fight, boolean smooth, long seed, int n, int warm, double slider) {
        Random r = new Random(seed);
        double factor = factor(slider);
        double q = factor * 0.15;
        double fps = 40 + r.nextDouble() * 200;
        Smooth sx = new Smooth();
        Smooth sy = new Smooth();
        float yaw = (float) (r.nextDouble() * 360 - 180);
        float pitch = (float) (r.nextGaussian() * 8);
        Stream out = new Stream();
        out.warm = warm;
        out.ticks.add(new float[]{0, 0, yaw, pitch});
        double time = 0;
        double nextFrame = 1.0 / fps;
        double tYaw = yaw;
        double tPitch = pitch;
        double tv = 0;
        double tvWant = 0;
        int change = 0;
        int pause = 0;
        int panLeft = 0;
        double panYaw = 0;
        double panPitch = 0;
        double carryX = 0;
        double carryY = 0;
        double[] seenYaw = new double[8];
        double[] seenPitch = new double[8];
        int delay = 3 + r.nextInt(3);
        double kp = 3 + r.nextDouble() * 4;
        int frozen = 0;
        // where the hand believes the view is: the real view with the normal camera, where the camera will settle
        // (the view at F8 + all the input since) with the cinematic one
        double handYaw = yaw;
        double handPitch = pitch;
        double switchYaw = 0;
        double switchPitch = 0;
        for (int tick = 1; tick <= n; tick++) {
            boolean filter = smooth && tick > warm;
            if (filter && tick == warm + 1) {
                switchYaw = yaw;
                switchPitch = pitch;
            }
            if (filter) {
                handYaw = switchYaw + sx.target * 0.15;
                handPitch = switchPitch + sy.target * 0.15;
            } else {
                handYaw = yaw;
                handPitch = pitch;
            }
            double wantYaw;
            double wantPitch;
            // F8 is pressed while looking around: the fight starts 5-10 s later
            if (fight && tick > warm + (smooth ? 100 + (int) (seed % 100) : 0)) {
                if (--change <= 0) {
                    tvWant = r.nextGaussian() * (15 + r.nextDouble() * 35) / 20.0;
                    change = 6 + r.nextInt(18);
                    if (r.nextDouble() < 0.05) {
                        tYaw += r.nextGaussian() * 40; // another target, or a sudden move
                    }
                }
                tv += (tvWant - tv) * 0.3;
                tYaw += tv;
                tPitch += r.nextGaussian() * 0.1;
                seenYaw[tick & 7] = tYaw;
                seenPitch[tick & 7] = tPitch;
                int s = (tick - delay) & 7;
                wantYaw = kp * (seenYaw[s] - handYaw) / 20.0 + r.nextGaussian() * 0.15;
                wantPitch = kp * (seenPitch[s] - handPitch) / 20.0 * 0.8 + r.nextGaussian() * 0.1;
            } else if (pause > 0) {
                pause--;
                wantYaw = 0;
                wantPitch = 0;
                tYaw = handYaw;
                tPitch = handPitch;
            } else {
                if (panLeft <= 0) {
                    panLeft = 5 + r.nextInt(20);
                    panYaw = r.nextGaussian() * 50 / panLeft;
                    panPitch = r.nextGaussian() * 12 / panLeft;
                }
                double bell = Math.sin(Math.PI * (panLeft - 0.5) / (panLeft + 1)) * 1.5;
                wantYaw = panYaw * bell + r.nextGaussian() * 0.1;
                wantPitch = panPitch * bell + r.nextGaussian() * 0.05;
                if (--panLeft <= 0) {
                    pause = r.nextDouble() < 0.7 ? 3 + r.nextInt(30) : 0;
                }
                tYaw = handYaw;
                tPitch = handPitch;
                for (int i = 0; i < 8; i++) {
                    seenYaw[i] = tYaw;
                    seenPitch[i] = tPitch;
                }
            }
            // chat or inventory open: the mouse is released, the camera stops where it is (filter state kept)
            if (frozen == 0 && r.nextDouble() < 0.004) {
                frozen = 20 + r.nextInt(100);
            }
            if (frozen > 0) {
                frozen--;
                wantYaw = 0;
                wantPitch = 0;
            }
            double cx = wantYaw / q + carryX;
            double cy = wantPitch / q + carryY;
            long nx = Math.max(-4000, Math.min(4000, Math.round(cx))); // a hand has a top speed
            long ny = Math.max(-4000, Math.min(4000, Math.round(cy)));
            carryX = cx - nx;
            carryY = cy - ny;
            // the frames of this tick: the counts arrive spread over them
            double tickEnd = tick * 0.05;
            List<Double> frameTimes = new ArrayList<>();
            while (nextFrame <= tickEnd) {
                frameTimes.add(nextFrame);
                nextFrame += (1.0 / fps) * (1 + r.nextGaussian() * 0.08);
            }
            long[] fx = new long[Math.max(1, frameTimes.size())];
            long[] fy = new long[fx.length];
            for (long i = 0; i < Math.abs(nx); i++) {
                fx[r.nextInt(fx.length)] += Long.signum(nx);
            }
            for (long i = 0; i < Math.abs(ny); i++) {
                fy[r.nextInt(fy.length)] += Long.signum(ny);
            }
            float before = yaw;
            float beforePitch = pitch;
            for (int f = 0; f < frameTimes.size(); f++) {
                double e = frameTimes.get(f) - time;
                time = frameTimes.get(f);
                if (frozen > 0) {
                    continue; // the camera is not turned while a screen is open
                }
                double ox;
                double oy;
                if (filter) {
                    ox = sx.frame(fx[f] * factor, e * factor);
                    oy = sy.frame(fy[f] * factor, e * factor);
                } else {
                    ox = fx[f] * factor;
                    oy = fy[f] * factor;
                }
                yaw += (float) ox * 0.15F;
                pitch += (float) oy * 0.15F;
                pitch = Math.max(-90.0F, Math.min(90.0F, pitch));
            }
            out.ticks.add(new float[]{yaw - before, pitch - beforePitch, yaw, pitch});
        }
        return out;
    }

    // ------------------------------------------------------------------ cheats not in AimGen

    /** A strafing target and an aimbot chasing it with an exponential approach (after a normal warm-up). */
    static Stream lerp(long seed, int n, int warm, double slider, boolean fakeTail) {
        Random r = new Random(seed * 31 + 7);
        Stream out = hand(false, false, seed, warm, warm, slider);
        float[] last = out.ticks.get(out.ticks.size() - 1);
        double decay = Math.exp(-0.05 * factor(slider));
        double k = fakeTail ? 0.35 : 0.05 + r.nextDouble() * 0.15;
        float yaw = last[2];
        float pitch = last[3];
        double tYaw = yaw;
        double tPitch = pitch;
        double tv = 0;
        double tvWant = 0;
        int change = 0;
        int tail = 0;
        double lastYaw = 0;
        double lastPitch = 0;
        for (int tick = 1; tick <= n - warm; tick++) {
            if (--change <= 0) {
                tvWant = r.nextGaussian() * (15 + r.nextDouble() * 35) / 20.0;
                change = 6 + r.nextInt(18);
            }
            tv += (tvWant - tv) * 0.3;
            tYaw += tv;
            tPitch += r.nextGaussian() * 0.15;
            double dYaw;
            double dPitch;
            if (fakeTail && tick % 120 == 0) {
                tail = 8;
            }
            if (tail > 0) {
                tail--;
                if (Math.abs(lastYaw) < 0.05) {
                    lastYaw = 0.5;
                }
                if (Math.abs(lastPitch) < 0.05) {
                    lastPitch = 0.2;
                }
                dYaw = lastYaw * decay;
                dPitch = lastPitch * decay;
            } else {
                dYaw = (tYaw - yaw) * k;
                dPitch = (tPitch - pitch) * k;
            }
            float ny = (float) (yaw + dYaw);
            float np = (float) Math.max(-90, Math.min(90, pitch + dPitch));
            lastYaw = ny - yaw;
            lastPitch = np - pitch;
            out.ticks.add(new float[]{ny - yaw, np - pitch, ny, np});
            yaw = ny;
            pitch = np;
        }
        return out;
    }

    /** An AimGen aimbot after a normal warm-up with the same sensitivity. */
    static Stream fromAimGen(AimGen.Kind kind, long seed, int n, int warm, double slider) {
        Stream out = hand(false, false, seed, warm, warm, slider);
        float[] last = out.ticks.get(out.ticks.size() - 1);
        AimGen.sliderOverride = slider;
        List<float[]> deltas = AimGen.generate(kind, seed, n - warm, 1.0);
        AimGen.sliderOverride = -1;
        float[] first = deltas.get(0);
        float offYaw = last[2] - (first[2] - first[0]);
        float offPitch = last[3] - (first[3] - first[1]);
        for (float[] d : deltas) {
            out.ticks.add(new float[]{d[0], d[1], d[2] + offYaw, Math.max(-90f, Math.min(90f, d[3] + offPitch))});
        }
        return out;
    }

    static Stream stream(Kind kind, long seed, int n, int warm) {
        double slider = slider(seed);
        switch (kind) {
            case CINE_FIGHT:
                return hand(true, true, seed, n, warm, slider);
            case CINE_LOOK:
                return hand(false, true, seed, n, warm, slider);
            case SLOW_LERP:
                return lerp(seed, n, warm, slider, false);
            case FAKE_TAIL:
                return lerp(seed, n, warm, slider, true);
            default:
                return fromAimGen(AimGen.Kind.valueOf(kind.name()), seed, n, warm, slider);
        }
    }

    // ------------------------------------------------------------------ run

    static final class Result {
        final Set<String> flagged = new TreeSet<>();
        int rotations;
        int cinematic;
        int firstCinematic = -1;
        /** Why it went off: "scaduta" (no tail or calm tick in time), "dead stop", "input N°". */
        final Map<String, Integer> off = new TreeMap<>();
    }

    static Result run(Kind kind, long seed, int n, int warm) {
        Result res = new Result();
        boolean[] judging = {false};
        Check.testSink = (check, info) -> {
            if (judging[0] && check.getCategory().equals("Aim")) {
                res.flagged.add(check.getName());
            }
        };
        PlayerData data = new PlayerData(new UUID(seed, 11L), "cine");
        data.setEntityId(42);
        Stream s = stream(kind, seed, n, warm);
        long t = 1_000_000L;
        Clock.set(t);
        float[] first = s.ticks.get(0);
        data.handleRotation(new Vec2f(first[2], first[3]));
        boolean was = false;
        for (int i = 1; i < s.ticks.size(); i++) {
            float[] d = s.ticks.get(i);
            judging[0] = i > s.warm;
            t += 50;
            Clock.set(t);
            if (i % 10 == 0) {
                data.handleAttack(7);
            }
            if (d[0] != 0.0f || d[1] != 0.0f) {
                data.handleRotation(new Vec2f(d[2], d[3]));
                boolean now = data.getCinematic().isCinematic();
                if (judging[0] && was && !now) {
                    String why = data.getCinematic().getReason();
                    res.off.merge(why.equals("tail") ? "scaduta" : why.startsWith("input") ? "input" : why, 1, Integer::sum);
                }
                was = now;
                if (judging[0]) {
                    res.rotations++;
                    if (now) {
                        res.cinematic++;
                        if (res.firstCinematic < 0) {
                            res.firstCinematic = i - s.warm;
                        }
                    }
                }
            }
            data.onTickEnd();
        }
        Check.testSink = null;
        return res;
    }

    /**
     * "stats": with the true decay of each player's sensitivity, the hand input the inverted filter asks for
     * (|delta - P x previous| / (1 - P), max of the axes) and, over 20-tick windows, that input relative to the
     * movement itself: the filter can only be what a hand drives.
     */
    static void stats(int players, int ticks, int warm) {
        System.out.printf("%-12s %8s %8s %8s %8s   %s%n", "kind", "in p50", "in p90", "in p99", "in max", "20-tick windows: input/movement p10 p50 p90");
        for (Kind kind : Kind.values()) {
            List<Double> inputs = new ArrayList<>();
            List<Double> windows = new ArrayList<>();
            for (int p = 0; p < players; p++) {
                long seed = 7_000_001L * (p + 1) + kind.ordinal();
                double decay = Math.exp(-0.05 * factor(slider(seed)));
                Stream s = stream(kind, seed, ticks, warm);
                double lastY = Double.NaN;
                double lastP = Double.NaN;
                double inSum = 0;
                double moveSum = 0;
                int count = 0;
                for (int i = s.warm + 1; i < s.ticks.size(); i++) {
                    float[] d = s.ticks.get(i);
                    if (d[0] == 0.0f && d[1] == 0.0f) {
                        lastY = Double.NaN;
                        continue;
                    }
                    if (!Double.isNaN(lastY)) {
                        double in = Math.max(Math.abs(d[0] - decay * lastY), Math.abs(d[1] - decay * lastP)) / (1 - decay);
                        inputs.add(in);
                        inSum += in;
                        moveSum += Math.max(Math.abs(d[0]), Math.abs(d[1]));
                        if (++count == 20) {
                            windows.add(inSum / Math.max(1e-6, moveSum));
                            inSum = 0;
                            moveSum = 0;
                            count = 0;
                        }
                    }
                    lastY = d[0];
                    lastP = d[1];
                }
            }
            inputs.sort(null);
            windows.sort(null);
            System.out.printf("%-12s %8.2f %8.2f %8.2f %8.1f   %6.2f %6.2f %6.2f%n", kind, pct(inputs, 0.5), pct(inputs, 0.9),
                    pct(inputs, 0.99), pct(inputs, 1.0), pct(windows, 0.1), pct(windows, 0.5), pct(windows, 0.9));
        }
    }

    private static double pct(List<Double> sorted, double q) {
        if (sorted.isEmpty()) {
            return Double.NaN;
        }
        return sorted.get((int) Math.min(sorted.size() - 1, Math.floor(q * sorted.size())));
    }

    /** "trace KIND player": every state change of the detector after the warm-up, with the deltas around it. */
    static void trace(Kind kind, int player, int ticks, int warm) {
        long seed = 7_000_001L * (player + 1) + kind.ordinal();
        PlayerData data = new PlayerData(new UUID(seed, 11L), "cine");
        data.setEntityId(42);
        Stream s = stream(kind, seed, ticks, warm);
        long t = 1_000_000L;
        Clock.set(t);
        float[] first = s.ticks.get(0);
        data.handleRotation(new Vec2f(first[2], first[3]));
        String was = "";
        for (int i = 1; i < s.ticks.size(); i++) {
            float[] d = s.ticks.get(i);
            t += 50;
            Clock.set(t);
            if (i % 10 == 0) {
                data.handleAttack(7);
            }
            if (d[0] != 0.0f || d[1] != 0.0f) {
                data.handleRotation(new Vec2f(d[2], d[3]));
            }
            String now = data.getCinematic().isCinematic() + " " + data.getCinematic().getReason();
            if (i > warm && !now.equals(was)) {
                System.out.printf("tick %5d  dy %9.4f dp %9.4f  %s%n", i - warm, d[0], d[1], data.getCinematic().describe());
            }
            was = now;
            data.onTickEnd();
        }
    }

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("stats")) {
            stats(30, 2400, 600);
            return;
        }
        if (args.length > 2 && args[0].equals("trace")) {
            trace(Kind.valueOf(args[1]), Integer.parseInt(args[2]), 2400, 600);
            return;
        }
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 40;
        int ticks = args.length > 1 ? Integer.parseInt(args[1]) : 2400;
        int warm = args.length > 2 ? Integer.parseInt(args[2]) : 600;
        System.out.printf("Cinematic camera: %d players x %d ticks per kind (the first %d with the normal camera)%n",
                players, ticks, warm);
        System.out.printf("%-12s %9s %9s  %s%n", "kind", "cinem.%", "1st(tick)", "aim checks after the warm-up (players flagged)");
        for (Kind kind : Kind.values()) {
            Map<String, Integer> flagged = new TreeMap<>();
            long rotations = 0;
            long cinematic = 0;
            List<Integer> firsts = new ArrayList<>();
            Map<String, Integer> off = new TreeMap<>();
            for (int p = 0; p < players; p++) {
                Result res = run(kind, 7_000_001L * (p + 1) + kind.ordinal(), ticks, warm);
                res.off.forEach((k, v) -> off.merge(k, v, Integer::sum));
                rotations += res.rotations;
                cinematic += res.cinematic;
                if (res.firstCinematic >= 0) {
                    firsts.add(res.firstCinematic);
                }
                for (String c : res.flagged) {
                    flagged.merge(c, 1, Integer::sum);
                }
            }
            firsts.sort(null);
            String first = firsts.isEmpty() ? "-" : String.valueOf(firsts.get(firsts.size() / 2));
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : flagged.entrySet()) {
                sb.append(String.format(" %s=%.0f%%", e.getKey(), 100.0 * e.getValue() / players));
            }
            System.out.printf("%-12s %8.1f%% %9s %s%s%n", kind, 100.0 * cinematic / Math.max(1, rotations), first,
                    sb.length() == 0 ? " none" : sb.toString(), off.isEmpty() ? "" : "  | off: " + off);
        }
    }
}
