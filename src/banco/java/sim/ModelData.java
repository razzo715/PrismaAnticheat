package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.RotationUpdate;
import dev.prisma.ac.util.Clock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Bench only: writes the rotations of the simulated {@link AuraSim} sessions as recordings in the
 * {@code /prisma record} format, for {@code tools/train_model.py}.
 *
 * <ul>
 *   <li>The cheat profiles become {@code cheat_banco-<profile>-s<n>.csv}: cheat data for the training.</li>
 *   <li>The human profiles become {@code banco-umano_<profile>-s<n>.csv}. They do not start with {@code legit_},
 *       so the trainer never takes them as honest data: they only measure how the model judges humans who are not
 *       the one player of the real recordings.</li>
 * </ul>
 *
 * <p>A row is written for each rotation. The rotations with the cinematic camera, a view turned by the server or a
 * vehicle get a {@code #VEHICLE} line before them, the mark the trainer skips, as {@code AimModelCheck} skips them
 * (without emptying the block). {@code inCombat} is {@code isInCombat(3000)}, as in the recorder. One {@code #AIM} line per 50 ms of the bench clock stands for a
 * client tick, so the trainer reads the time the same way as on a real recording.
 *
 * <pre>./gradlew bancoModello --args="C:/path/folder [seconds] [sessions]"</pre>
 * The folder must be outside the repo: the CSVs are never committed.
 */
final class ModelData {

    private ModelData() {
    }

    /** Collects the rows of one session. Units uses it too, for the Java/Python parity test of the features. */
    static final class Tap extends Check {
        private final StringBuilder out = new StringBuilder(1 << 20);
        private long lastTick = Long.MIN_VALUE;
        private int index;

        Tap(PlayerData data) {
            super(data, "Bench", "modeltap");
            out.append("tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,sensLocked,sensPercent,targetAngle\n");
            out.append("#AIM tick\n");
        }

        @Override
        public void onRotation(RotationUpdate update) {
            long tick = Clock.millis() / 50L;
            if (lastTick == Long.MIN_VALUE) {
                lastTick = tick - 1;
            }
            while (lastTick < tick) {
                lastTick++;
                out.append("#AIM ").append(index).append('\n');
            }
            if (data.getCinematic().isCinematic() || data.viewTurnedByServer() || data.isInVehicle()) {
                out.append("#VEHICLE ").append(index).append('\n');
            }
            out.append(index++).append(',').append(update.getTo().getX()).append(',').append(update.getTo().getY())
                    .append(',').append(update.getDeltaYaw()).append(',').append(update.getDeltaPitch())
                    .append(",true,").append(data.isInCombat(3000L)).append(",false,0,-1.0,-1.0\n");
        }

        String csv() {
            return out.toString();
        }
    }

    public static void main(String[] args) throws IOException {
        PeStub.install();
        if (args.length < 1) {
            System.out.println("usage: bancoModello --args=\"<folder outside the repo> [seconds] [sessions]\"");
            return;
        }
        Path folder = Paths.get(args[0]);
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 120;
        int sessions = args.length > 2 ? Integer.parseInt(args[2]) : 4;
        Files.createDirectories(folder);
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
        int files = 0;
        for (AuraSim.Profile p : AuraSim.Profile.values()) {
            String prefix = p.human ? "banco-umano_" : "cheat_banco-";
            for (int s = 0; s < sessions; s++) {
                int[] net = nets[s % nets.length];
                Tap[] tap = new Tap[1];
                AuraSim.sessionHook = d -> {
                    tap[0] = new Tap(d);
                    d.getChecks().add(tap[0]);
                };
                AuraSim.run(p, 159_000L + 1000L * s + p.slot(), seconds, net[0], net[1]);
                AuraSim.sessionHook = null;
                String name = prefix + p.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-') + "-s" + s + ".csv";
                Files.write(folder.resolve(name), tap[0].csv().getBytes(StandardCharsets.UTF_8));
                files++;
            }
        }
        System.out.println(files + " files written in " + folder.toAbsolutePath());
    }
}
