package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.DoubleSupplier;

/**
 * Bench for the sensitivity solver (v10): simulated humans with the slider in
 * every way a real client can have it, fps from 40 to 240.
 *
 * For each family: how many lock the quantum, error of the locked quantum
 * relative to the real one, "breaks" of the lock (cheat signals: they must
 * be zero) and flags from the quantization and pattern checks.
 */
public final class SensSim {

    public static void main(String[] args) {
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 60;
        int rotations = args.length > 1 ? Integer.parseInt(args[1]) : 2000;
        AimGen.framesOverride = args.length > 2 ? Integer.parseInt(args[2]) : -1;
        double pace = args.length > 3 ? Double.parseDouble(args[3]) : 1.0;
        Random pick = new Random(5);
        Object[][] families = {
                {"slider 100% (0.5)", (DoubleSupplier) () -> 0.5},
                {"griglia vecchia j/200", (DoubleSupplier) () -> pick.nextInt(201) / 200.0},
                {"trascinato 1/142", (DoubleSupplier) () -> pick.nextInt(143) / 142.0},
                {"GUI x2 1/284", (DoubleSupplier) () -> pick.nextInt(285) / 284.0},
                {"GUI x3 1/426", (DoubleSupplier) () -> pick.nextInt(427) / 426.0},
                {"frecce 0.5+n*(1f/142f)", (DoubleSupplier) () -> {
                    double v = 0.5;
                    int n = pick.nextInt(121) - 60;
                    for (int i = 0; i < Math.abs(n); i++) {
                        v += (n > 0 ? 1 : -1) * (double) (1.0F / 142.0F);
                    }
                    return Math.max(0, Math.min(1, v));
                }},
                {"options.txt a caso", (DoubleSupplier) pick::nextDouble},
        };
        int totalBreaks = 0;
        int totalQuantFlags = 0;
        int totalPatternFlags = 0;
        for (Object[] family : families) {
            DoubleSupplier slider = (DoubleSupplier) family[1];
            int locked = 0;
            int breaks = 0;
            int quantFlags = 0;
            int patternFlags = 0;
            double worstError = 0;
            for (int p = 0; p < players; p++) {
                double s = slider.getAsDouble();
                AimGen.sliderOverride = s;
                double sd = s * 0.6F + 0.2F;
                double trueQ = sd * sd * sd * 8.0 * 0.15F;
                int[] flags = new int[2];
                Check.testSink = (check, info) -> {
                    if (check.getName().equals("quantization")) {
                        flags[0]++;
                    } else if (check.getName().equals("pattern")) {
                        flags[1]++;
                    }
                };
                long seed = 7919L * (p + 1) + family[0].hashCode();
                List<float[]> rot = AimGen.generate(AimGen.Kind.HUMAN, seed, rotations, pace);
                PlayerData data = new PlayerData(new UUID(seed, 3L), "sens");
                long t = 1_000_000L;
                Clock.set(t);
                float[] first = rot.get(0);
                data.handleRotation(new Vec2f(first[2] - first[0], first[3] - first[1]));
                int i = 0;
                for (float[] d : rot) {
                    t += 50;
                    Clock.set(t);
                    if (i++ % 10 == 0) {
                        data.handleAttack(7);
                    }
                    data.handleRotation(new Vec2f(d[2], d[3]));
                    if (data.isQuantizationBroken()) {
                        breaks++;
                    }
                }
                if (data.getSensitivity().isLocked()) {
                    locked++;
                    double q = data.getSensitivity().getQuantum();
                    // the real quantum or an integer multiple of it (mice with interpolated DPI)
                    double ratio = q / trueQ;
                    double err = Math.abs(ratio - Math.round(ratio)) / Math.max(1, Math.round(ratio));
                    worstError = Math.max(worstError, err);
                }
                quantFlags += flags[0] > 0 ? 1 : 0;
                patternFlags += flags[1] > 0 ? 1 : 0;
            }
            Check.testSink = null;
            AimGen.sliderOverride = -1;
            totalBreaks += breaks;
            totalQuantFlags += quantFlags;
            totalPatternFlags += patternFlags;
            System.out.printf("%-24s locked %3d/%d  quantum error max %.1e  breaks %d  quantization %d  pattern %d%n",
                    family[0], locked, players, worstError, breaks, quantFlags, patternFlags);
        }
        System.out.println(totalBreaks == 0 && totalQuantFlags == 0 && totalPatternFlags == 0
                ? "solver: NO false signal" : "solver: FALSE SIGNALS");
    }
}
