package sim;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Aim assist lab (0.12.1): candidate statistics on {@code /prisma record} recordings, to compare real humans with
 * the aim assist bots (server-locale/bot/aimassist.js: a synthetic hand plus a LiquidBounce-like pull).
 *
 * <ul>
 *   <li><b>yaw grid</b>: the vanilla mouse turns yaw and pitch by whole counts of the same step (the sensitivity).
 *       The step is taken from the pitch; an assist that adds an unrounded turn only to the yaw leaves the yaw off
 *       that grid. Reported: share of yaw movements more than 0.1 counts off the grid.</li>
 *   <li><b>early response</b>: when the target reverses its sideways motion the human hand answers after its
 *       reaction time (150-250 ms); a pull toward the target answers at the next tick. Reported: the mean yaw
 *       acceleration toward the new direction in the 2 ticks after the reversal, relative to the target's change,
 *       and the same in ticks 4-6 (the human response) for comparison.</li>
 * </ul>
 * <pre>java sim.AssistLab a.csv b.csv ...</pre>
 */
public final class AssistLab {

    private AssistLab() {
    }

    /** One client tick of a recording. */
    static final class Tick {
        long tick;
        double yaw = Double.NaN;
        double pitch;
        double dYaw;
        double dPitch;
        boolean combat;
        boolean hasTarget;
        double eyeX;
        double eyeY;
        double eyeZ;
        double tx;
        double ty;
        double tz;
        double height;
    }

    /**
     * The client ticks of a recording, in file order: every #AIM row closes a client tick (it is written at the tick
     * end), the rotation rows before it belong to that tick. A tick without a rotation row kept the last rotation.
     * (The {@code tick} column counts rotation rows, not client ticks.)
     */
    static List<Tick> read(Path csv) throws IOException {
        List<Tick> ticks = new ArrayList<>();
        double yaw = Double.NaN;
        double pitch = 0;
        double dYaw = 0;
        double dPitch = 0;
        boolean combat = false;
        boolean rotated = false;
        long index = 0;
        try (BufferedReader in = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#AIM ")) {
                    String[] c = line.substring(5).split(",", -1);
                    if (c.length < 15 || c[0].equals("tick")) {
                        continue;
                    }
                    Tick t = new Tick();
                    t.tick = index++;
                    t.yaw = yaw;
                    t.pitch = pitch;
                    t.dYaw = rotated ? dYaw : 0;
                    t.dPitch = rotated ? dPitch : 0;
                    t.combat = combat;
                    if (!c[1].isEmpty() && !c[5].isEmpty()) {
                        t.hasTarget = true;
                        t.eyeX = d(c[2]);
                        t.eyeY = d(c[3]);
                        t.eyeZ = d(c[4]);
                        t.tx = d(c[5]);
                        t.ty = d(c[6]);
                        t.tz = d(c[7]);
                        t.height = c[12].isEmpty() ? 1.8 : d(c[12]);
                    }
                    ticks.add(t);
                    rotated = false;
                } else if (!line.isEmpty() && !line.startsWith("#") && !line.startsWith("tick")) {
                    String[] c = line.split(",", -1);
                    if (c.length < 7) {
                        continue;
                    }
                    double newYaw = d(c[1]);
                    double newPitch = d(c[2]);
                    // the row's deltas are per packet; per tick they add up
                    dYaw = rotated ? dYaw + d(c[3]) : d(c[3]);
                    dPitch = rotated ? dPitch + d(c[4]) : d(c[4]);
                    yaw = newYaw;
                    pitch = newPitch;
                    combat = c[6].equals("true");
                    rotated = true;
                }
            }
        }
        return ticks;
    }

    private static double d(String s) {
        return Double.parseDouble(s);
    }

    /** Degrees per mouse count for a sensitivity option value (0..1). */
    static double step(double sens) {
        double f = sens * 0.6 + 0.2;
        return f * f * f * 8.0 * 0.15;
    }

    /** The step that puts the pitch movements on whole counts best (brute force over the slider). */
    static double pitchStep(List<Tick> ticks) {
        List<Double> moves = new ArrayList<>();
        for (Tick t : ticks) {
            if (!Double.isNaN(t.yaw) && Math.abs(t.dPitch) > 1e-4 && Math.abs(t.dPitch) < 30) {
                moves.add(Math.abs(t.dPitch));
            }
        }
        // the LARGEST step that fits (any divisor of the real step fits too, like for a GCD)
        for (int i = 2000; i >= 0; i--) {
            double s = step(i / 2000.0);
            double score = 0;
            for (double m : moves) {
                double c = m / s;
                score += Math.abs(c - Math.rint(c));
            }
            score /= Math.max(1, moves.size());
            if (score < 0.02) {
                return refine(moves, s);
            }
        }
        return Double.NaN;
    }

    /** The exact step near the slider value found (the slider is continuous: a 0.1% error adds up on long moves). */
    private static double refine(List<Double> moves, double coarse) {
        double best = coarse;
        double bestScore = Double.MAX_VALUE;
        for (int i = -4000; i <= 4000; i++) {
            double s = coarse * (1.0 + i * 2.5e-6);
            double score = 0;
            for (double m : moves) {
                double c = m / s;
                score += Math.abs(c - Math.rint(c));
            }
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /** Share of yaw movements more than 0.1 counts off the pitch grid. */
    static double yawOffGrid(List<Tick> ticks, double s) {
        int n = 0;
        int off = 0;
        for (Tick t : ticks) {
            if (Double.isNaN(t.yaw) || !t.combat || Math.abs(t.dYaw) < 1e-4 || Math.abs(t.dYaw) > 40) {
                continue;
            }
            double c = t.dYaw / s;
            n++;
            if (Math.abs(c - Math.rint(c)) > 0.1) {
                off++;
            }
        }
        return n == 0 ? Double.NaN : (double) off / n;
    }

    static double wrap(double a) {
        a %= 360.0;
        if (a > 180) {
            a -= 360;
        } else if (a < -180) {
            a += 360;
        }
        return a;
    }

    /** {early, late, events}: player yaw acceleration toward the new side after target reversals, per target change. */
    static double[] earlyResponse(List<Tick> ticks) {
        int size = ticks.size();
        double[] theta = new double[size];
        double[] yaw = new double[size];
        boolean[] ok = new boolean[size];
        for (int i = 0; i < size; i++) {
            Tick t = ticks.get(i);
            if (!t.hasTarget || Double.isNaN(t.yaw) || !t.combat) {
                continue;
            }
            double dx = t.tx - t.eyeX;
            double dz = t.tz - t.eyeZ;
            if (Math.hypot(dx, dz) < 0.8 || Math.hypot(dx, dz) > 6) {
                continue;
            }
            theta[i] = Math.toDegrees(Math.atan2(-dx, dz));
            yaw[i] = t.yaw;
            ok[i] = true;
        }
        double early = 0;
        double late = 0;
        int events = 0;
        for (int i = 4; i + 7 < size; i++) {
            boolean run = true;
            for (int k = i - 4; k <= i + 7; k++) {
                run &= ok[k] && ticks.get(k).tick == ticks.get(i).tick + (k - i);
            }
            if (!run) {
                continue;
            }
            // target angular velocity before (i-3..i-1) and after (i..i+2) the tick i
            double before = wrap(theta[i - 1] - theta[i - 4]) / 3.0;
            double after = wrap(theta[i + 2] - theta[i - 1]) / 3.0;
            if (Math.signum(before) == Math.signum(after) || Math.abs(before) < 1.5 || Math.abs(after) < 1.5) {
                continue;
            }
            double change = after - before;                     // the target's angular velocity change
            double vBefore = wrap(yaw[i - 1] - yaw[i - 3]) / 2.0;
            double vEarly = wrap(yaw[i + 1] - yaw[i - 1]) / 2.0; // ticks i, i+1
            double vLate = wrap(yaw[i + 6] - yaw[i + 3]) / 3.0;  // ticks i+4..i+6
            early += (vEarly - vBefore) / change;
            late += (vLate - vBefore) / change;
            events++;
            i += 6;                                             // one event per reversal
        }
        return events == 0 ? new double[]{Double.NaN, Double.NaN, 0} : new double[]{early / events, late / events, events};
    }

    public static void main(String[] args) throws IOException {
        System.out.println("ASSIST LAB - candidate statistics for the aim assist");
        System.out.printf("%-44s %6s %8s %8s %7s %7s %6s%n", "recording", "tick", "step", "yaw-off", "early",
                "late", "events");
        for (String file : args) {
            Path path = Paths.get(file);
            List<Tick> ticks = read(path);
            double s = pitchStep(ticks);
            double off = Double.isNaN(s) ? Double.NaN : yawOffGrid(ticks, s);
            double[] r = earlyResponse(ticks);
            System.out.printf("%-44s %6d %8.4f %7.1f%% %7.2f %7.2f %6d%n", path.getFileName(), ticks.size(), s,
                    off * 100, r[0], r[1], (int) r[2]);
        }
    }
}
