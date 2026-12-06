package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.SensitivityResolver;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.Random;
import java.util.UUID;

/**
 * 0.12: bench for the ROUNDING check (rotations rounded to two decimals).
 *
 * The client sums the mouse movements like vanilla, in float
 * ({@code (float)(scatti * m) * 0.15F}, pitch clamped to +-90), with any
 * sensitivity slider. The old check (rebuilt identical here) and the new one
 * (the real one, via Check.testSink) are compared, in combat (one
 * hit every 10 ticks):
 * <ul>
 *   <li>human fighting starting from a round pitch (0.0, as after a
 *       teleport), with ticks in which they only move horizontally;</li>
 *   <li>human pillaring: pitch clamped at 90 and yaw turns;</li>
 *   <li>human at 0% and at 200% sensitivity (25 steps = round number);</li>
 *   <li>cheat that rounds the rotation to two decimals or to one, after 400
 *       human rotations (on the server you join and look around a bit before
 *       fighting).</li>
 * </ul>
 * Arguments: players per scenario, rotations per player.
 */
public final class RoundingSim {

    enum Kind { FIGHT, PILLAR, EXTREME_SENS, ROUND2, ROUND1 }

    public static void main(String[] args) {
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 200;
        int ticks = args.length > 1 ? Integer.parseInt(args[1]) : 3000;
        System.out.printf("rounding: %d players x %d rotations per scenario, in combat%n", players, ticks);
        System.out.printf("%-34s %14s %14s%n", "scenario", "before", "0.12");
        boolean ok = true;
        for (Kind kind : Kind.values()) {
            int oldFlagged = 0;
            int newFlagged = 0;
            for (int p = 0; p < players; p++) {
                int[] r = run(kind, 99_991L * (p + 1) + kind.ordinal(), ticks);
                if (r[0] > 0) {
                    oldFlagged++;
                }
                if (r[1] > 0) {
                    newFlagged++;
                }
            }
            boolean cheat = kind == Kind.ROUND2 || kind == Kind.ROUND1;
            String name = (cheat ? "cheat " : "human ") + describe(kind);
            System.out.printf("%-34s %13.1f%% %13.1f%%%n", name, 100.0 * oldFlagged / players,
                    100.0 * newFlagged / players);
            if (!cheat && newFlagged > 0) {
                ok = false;
            }
            if (kind == Kind.ROUND2 && newFlagged < players * 0.9) {
                ok = false;
            }
        }
        System.out.println(ok ? "ROUNDING: ALL OK" : "ROUNDING: SOMETHING IS WRONG");
        if (!ok) {
            System.exit(1);
        }
    }

    static String describe(Kind kind) {
        switch (kind) {
            case FIGHT: return "fights from a round pitch";
            case PILLAR: return "pillar (pitch at 90) and turns";
            case EXTREME_SENS: return "sensitivity 0% or 200%";
            case ROUND2: return "rounds to 2 decimals";
            default: return "rounds to 1 decimal";
        }
    }

    /** @return {flags of the old check, flags of the 0.12 check} */
    static int[] run(Kind kind, long seed, int ticks) {
        Random r = new Random(seed);
        int[] flags = new int[2];
        Check.testSink = (check, info) -> {
            if (check.getName().equals("rounding")) {
                flags[1]++;
            }
        };
        PlayerData data = new PlayerData(new UUID(seed, 11L), "round");
        data.setEntityId(42);
        double slider;
        if (kind == Kind.EXTREME_SENS) {
            slider = r.nextBoolean() ? 0.0 : 1.0;
        } else if (r.nextDouble() < 0.33) {
            slider = 0.5;
        } else {
            slider = r.nextInt(143) / 142.0;
        }
        double sd = slider * 0.6F + 0.2F;
        double mouseF = sd * sd * sd * 8.0;
        float yaw = 0.0f;
        float pitch = kind == Kind.PILLAR ? 60.0f : 0.0f;
        long t = 1_000_000L;
        Clock.set(t);
        data.handleRotation(new Vec2f(yaw, pitch));
        double oldBuffer = 0.0;
        boolean cheat = kind == Kind.ROUND2 || kind == Kind.ROUND1;
        double targetYaw = 0.0;
        double targetPitch = 10.0;
        for (int i = 0; i < ticks; i++) {
            t += 50;
            Clock.set(t);
            if (i % 10 == 0) {
                data.handleAttack(7);
            }
            float fromYaw = yaw;
            float fromPitch = pitch;
            if (cheat && i >= 400) {
                // moving target; the cheat goes to it and rounds
                targetYaw += r.nextGaussian() * 6.0;
                targetPitch = Math.max(-30.0, Math.min(40.0, targetPitch + r.nextGaussian() * 2.0));
                double scale = kind == Kind.ROUND2 ? 100.0 : 10.0;
                double wantYaw = yaw + (targetYaw - yaw) * 0.5;
                double wantPitch = pitch + (targetPitch - pitch) * 0.5;
                yaw = (float) (Math.round(wantYaw * scale) / scale);
                pitch = (float) (Math.round(wantPitch * scale) / scale);
            } else {
                int dx = (int) Math.round(r.nextGaussian() * 18.0);
                int dy;
                if (kind == Kind.PILLAR) {
                    dy = r.nextDouble() < 0.8 ? 40 + r.nextInt(40) : -r.nextInt(6);
                } else {
                    dy = r.nextDouble() < 0.3 ? 0 : (int) Math.round(r.nextGaussian() * 6.0);
                }
                float fx = (float) (dx * mouseF) * 0.15F;
                float fy = (float) (dy * mouseF) * 0.15F;
                yaw = yaw + fx;
                pitch = Math.max(-90.0f, Math.min(90.0f, pitch + fy));
            }
            // the old check, rebuilt identical
            SensitivityResolver resolver = data.getSensitivity();
            if (resolver.isLocked() && !oldDegenerate(resolver.getQuantum())) {
                float dPitch = pitch - fromPitch;
                float dYaw = MathUtil.wrapDegrees(yaw - fromYaw);
                if (!(Math.abs(dPitch) < 1.5f && Math.abs(dYaw) < 3.0f)) {
                    if (twoDecimals(pitch)) {
                        oldBuffer = Math.min(oldBuffer + 1.0, 18.0);
                        if (oldBuffer > 6.0) {
                            oldBuffer = 0.0;
                            flags[0]++;
                        }
                    } else {
                        oldBuffer = Math.max(0.0, oldBuffer - 1.0);
                    }
                }
            }
            data.handleRotation(new Vec2f(yaw, pitch));
        }
        Check.testSink = null;
        return flags;
    }

    private static boolean oldDegenerate(double quantum) {
        double scaled = quantum * 100.0;
        for (int m = 1; m <= 4; m++) {
            double v = scaled * m;
            if (Math.abs(v - Math.round(v)) < 5e-5 * m) {
                return true;
            }
        }
        return false;
    }

    private static boolean twoDecimals(float value) {
        double scaled = value * 100.0;
        double tolerance = Math.max(MathUtil.tolerance(value) * 100.0, 1e-6);
        return Math.abs(scaled - Math.round(scaled)) < tolerance;
    }
}
