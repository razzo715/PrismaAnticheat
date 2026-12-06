package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Bench for the aim checks: each simulated player ({@link AimGen}) fights
 * for N rotations with one hit every 10 ticks; for each check, the
 * percentage of players flagged at least once is counted.
 *
 * Usage: AimSim [players] [rotations] [only-check|-] [human rotations before the cheat]
 */
public final class AimSim {

    public static void main(String[] args) {
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 120;
        int rotations = args.length > 1 ? Integer.parseInt(args[1]) : 3000;
        String only = args.length > 2 && !args[2].equals("-") ? args[2] : null;
        int warmup = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        double[] paces = {0.5, 1.0, 2.0};
        boolean humanClean = true;
        for (double pace : paces) {
            System.out.printf("%n=== target pace x%.1f, %d players x %d rotations ===%n", pace, players, rotations);
            for (AimGen.Kind kind : AimGen.Kind.values()) {
                Map<String, Integer> flagged = new TreeMap<>();
                for (int p = 0; p < players; p++) {
                    for (String check : run(kind, 1_000_003L * (p + 1) + (long) (pace * 97), rotations, pace, warmup)) {
                        flagged.merge(check, 1, Integer::sum);
                    }
                }
                StringBuilder sb = new StringBuilder(String.format("%-12s", kind));
                for (Map.Entry<String, Integer> e : flagged.entrySet()) {
                    if (only != null && !only.equals(e.getKey())) {
                        continue;
                    }
                    sb.append(String.format(" %s=%.0f%%", e.getKey(), 100.0 * e.getValue() / players));
                }
                if (only != null && !flagged.containsKey(only)) {
                    sb.append(" ").append(only).append("=0%");
                }
                System.out.println(sb);
                if (kind == AimGen.Kind.HUMAN && flagged.containsKey("rnn")) {
                    humanClean = false;
                }
            }
        }
        System.out.println(humanClean ? "\nrnn: NO human flagged" : "\nrnn: HUMANS FLAGGED");
    }

    /** The checks that flagged this player. */
    static java.util.Set<String> run(AimGen.Kind kind, long seed, int n, double pace) {
        return run(kind, seed, n, pace, 0);
    }

    /**
     * @param warmup human rotations (same mouse, same sensitivity)
     *               before turning the cheat on: on real servers you join, you
     *               walk, you look around, and only then do you fight
     */
    static java.util.Set<String> run(AimGen.Kind kind, long seed, int n, double pace, int warmup) {
        java.util.Set<String> hit = new java.util.TreeSet<>();
        Check.testSink = (check, info) -> {
            if (check.getCategory().equals("Aim")) {
                hit.add(check.getName());
            }
        };
        PlayerData data = new PlayerData(new UUID(seed, 7L), "aim");
        data.setEntityId(42);
        List<float[]> deltas = AimGen.generate(kind, seed, n, pace);
        long t = 1_000_000L;
        Clock.set(t);
        int i = 0;
        float offYaw = 0.0f;
        float offPitch = 0.0f;
        if (warmup > 0 && kind != AimGen.Kind.HUMAN) {
            List<float[]> human = AimGen.generate(AimGen.Kind.HUMAN, seed, warmup, pace);
            float[] h0 = human.get(0);
            data.handleRotation(new Vec2f(h0[2] - h0[0], h0[3] - h0[1]));
            for (float[] d : human) {
                t += 50;
                Clock.set(t);
                if (i++ % 10 == 0) {
                    data.handleAttack(7);
                }
                data.handleRotation(new Vec2f(d[2], d[3]));
            }
            float[] last = human.get(human.size() - 1);
            float[] c0 = deltas.get(0);
            offYaw = last[2] - (c0[2] - c0[0]);
            offPitch = last[3] - (c0[3] - c0[1]);
            Check.testSink = (check, info) -> {
                if (check.getCategory().equals("Aim")) {
                    hit.add(check.getName());
                }
            };
            hit.clear();
        } else {
            float[] first = deltas.get(0);
            data.handleRotation(new Vec2f(first[2] - first[0], first[3] - first[1]));
        }
        for (float[] d : deltas) {
            t += 50;
            Clock.set(t);
            if (i++ % 10 == 0) {
                data.handleAttack(7);
            }
            data.handleRotation(new Vec2f(d[2] + offYaw, Math.max(-90f, Math.min(90f, d[3] + offPitch))));
        }
        Check.testSink = null;
        return hit;
    }
}
