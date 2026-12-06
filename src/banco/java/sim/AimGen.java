package sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Combat rotation generator for the bench: a simulated human and
 * various kinds of aimbot, against the same moving target.
 *
 * The target is an opponent strafing at 2-4 blocks: its angular position
 * changes speed every 0.3-1.2 s, with occasional jumps (pitch).
 *
 * The human:
 * <ul>
 *   <li>sees the target with 150-250 ms of delay and tracks it with a
 *       proportional control + lead on the estimated velocity;</li>
 *   <li>has motor noise proportional to speed and correlated in time,
 *       tremor, "jerky" movements at 5-8 Hz;</li>
 *   <li>now and then looks elsewhere or does a flick with over/under-correction;</li>
 *   <li>the mouse produces integer counts: the rotation per tick is an
 *       exact multiple of the quantum of its sensitivity (with the remainder
 *       staying in the sensor for the next tick).</li>
 * </ul>
 * Ticks without movement produce no packet (like the 1.21 client) and do not
 * end up in the list.
 */
public final class AimGen {

    public enum Kind {
        HUMAN,
        /** constant angular speed toward the target */
        CONSTANT,
        /** fixed-factor interpolation */
        LERP,
        /** random-factor interpolation every tick + jitter */
        RANDOM_LERP,
        /** random interpolation rounded to the mouse quantum (GCD fix) */
        GCD_LERP,
        /** human + pull toward the target (aim assist) */
        ASSIST,
        /** exact lock onto a random point of the hitbox, speed limit */
        LOCK
    }

    private AimGen() {
    }

    /** If >= 0, all generated players use this slider value (0..1). */
    public static volatile double sliderOverride = -1;
    /** If > 0, forced frames per tick (otherwise 2-12, i.e. 40-240 fps). */
    public static volatile int framesOverride = -1;

    /** Randomly splits n mouse steps among the frames of the tick. */
    private static long[] split(long n, int frames, Random r) {
        long[] out = new long[frames];
        long sign = Long.signum(n);
        for (long i = 0; i < Math.abs(n); i++) {
            out[r.nextInt(frames)] += sign;
        }
        return out;
    }

    /** Rotation quantum for one mouse count (client formula). */
    public static double quantum(double slider) {
        double f = slider * 0.6 + 0.2;
        return f * f * f * 8.0 * 0.15;
    }

    /** n non-zero rotations: {delta yaw, delta pitch, yaw, pitch}. */
    public static List<float[]> generate(Kind kind, long seed, int n) {
        return generate(kind, seed, n, 1.0);
    }

    /**
     * @param pace scales the target's speed: 0.3 = distant and slow
     *             opponent, 2.5 = tight and fast strafe
     */
    public static List<float[]> generate(Kind kind, long seed, int n, double pace) {
        Random r = new Random(seed);
        // The client slider has steps of 1/142 (width 150 px - 8): one
        // player in three keeps the default 100% (0.5), the others have
        // moved it. sliderOverride >= 0 forces it.
        double slider = sliderOverride >= 0 ? sliderOverride
                : (r.nextDouble() < 0.33 ? 0.5 : (20 + r.nextInt(101)) / 142.0);
        double q = quantum(slider);
        double sd = slider * 0.6F + 0.2F;
        double mouseF = sd * sd * sd * 8.0;
        int frames = framesOverride > 0 ? framesOverride : 2 + r.nextInt(11);
        boolean mouse = false;
        long countsYaw = 0;
        long countsPitch = 0;

        // target
        double tYaw = r.nextDouble() * 360 - 180;
        double tPitch = 5 + r.nextGaussian() * 6;
        double tvYaw = 0;
        double tvWant = 0;
        int nextChange = 0;
        int jump = -1;
        double pitchBase = tPitch;

        // view (float like the client)
        float yaw = (float) (tYaw + r.nextGaussian() * 10);
        float pitch = (float) (tPitch + r.nextGaussian() * 4);

        // human
        int delay = 3 + r.nextInt(3);                 // 150-250 ms
        double kp = 5 + r.nextDouble() * 5;           // 1/s
        double kv = 0.55 + r.nextDouble() * 0.45;
        double noiseRel = 0.12 + r.nextDouble() * 0.15;
        double burstHz = 5 + r.nextDouble() * 3;
        double burstPhase = r.nextDouble() * Math.PI * 2;
        double arYaw = 0;
        double arPitch = 0;
        double carryYaw = 0;
        double carryPitch = 0;
        int lookAway = 0;
        double awayYaw = 0;
        double awayPitch = 0;
        double[] histYaw = new double[16];
        double[] histPitch = new double[16];
        double[] histVel = new double[16];

        // cheat
        double lerp = 0.25 + r.nextDouble() * 0.35;
        double speed = 6 + r.nextDouble() * 14;
        double assist = 0.2 + r.nextDouble() * 0.25;
        double offYaw = 0;
        double offPitch = 0;

        List<float[]> out = new ArrayList<>(n);
        int tick = 0;
        int guard = 0;
        while (out.size() < n && guard++ < n * 20) {
            tick++;
            // --- target
            if (--nextChange <= 0) {
                tvWant = pace * r.nextGaussian() * (15 + r.nextDouble() * 35) / 20.0;
                nextChange = 6 + r.nextInt(18);
                if (r.nextDouble() < 0.05) {
                    tYaw += pace * r.nextGaussian() * 40; // target change / sudden move
                }
            }
            tvYaw += (tvWant - tvYaw) * 0.3;
            tYaw += tvYaw;
            if (jump < 0 && r.nextDouble() < 0.03) {
                jump = 0;
            }
            if (jump >= 0) {
                double ph = jump / 12.0;
                tPitch = pitchBase - 7 * pace * Math.sin(Math.PI * Math.min(1, ph));
                if (++jump > 12) {
                    jump = -1;
                }
            } else {
                pitchBase += pace * r.nextGaussian() * 0.15;
                pitchBase = Math.max(-30, Math.min(40, pitchBase));
                tPitch = pitchBase;
            }
            histYaw[tick & 15] = tYaw;
            histPitch[tick & 15] = tPitch;
            histVel[tick & 15] = tvYaw;

            double eYaw = tYaw - yaw;
            double ePitch = tPitch - pitch;
            double dYaw;
            double dPitch;

            switch (kind) {
                case CONSTANT: {
                    double dist = Math.hypot(eYaw, ePitch);
                    double step = Math.min(dist, speed + r.nextGaussian() * 0.15);
                    dYaw = dist < 1e-9 ? 0 : eYaw / dist * step;
                    dPitch = dist < 1e-9 ? 0 : ePitch / dist * step;
                    break;
                }
                case LERP:
                    dYaw = eYaw * lerp;
                    dPitch = ePitch * lerp;
                    break;
                case RANDOM_LERP:
                case GCD_LERP: {
                    double s = 0.15 + r.nextDouble() * 0.55;
                    dYaw = eYaw * s + r.nextGaussian() * 0.3;
                    dPitch = ePitch * s + r.nextGaussian() * 0.2;
                    if (kind == Kind.GCD_LERP) {
                        dYaw = Math.round(dYaw / q) * q;
                        dPitch = Math.round(dPitch / q) * q;
                    }
                    break;
                }
                case LOCK: {
                    if (tick % 10 == 0) {
                        offYaw = r.nextGaussian() * 1.5;
                        offPitch = r.nextGaussian() * 2.5;
                    }
                    double ey = eYaw + offYaw;
                    double ep = ePitch + offPitch;
                    double dist = Math.hypot(ey, ep);
                    double k = dist > 40 ? 40 / dist : 1;
                    dYaw = ey * k;
                    dPitch = ep * k;
                    break;
                }
                default: {
                    // --- human (also the base of the aim assist)
                    int seen = (tick - delay) & 15;
                    double pYaw = histYaw[seen];
                    double pPitch = histPitch[seen];
                    if (tick <= delay) {
                        pYaw = tYaw;
                        pPitch = tPitch;
                    }
                    if (lookAway > 0) {
                        lookAway--;
                        pYaw += awayYaw;
                        pPitch += awayPitch;
                    } else if (r.nextDouble() < 0.01) {
                        lookAway = 6 + r.nextInt(12);
                        awayYaw = r.nextGaussian() * 30;
                        awayPitch = r.nextGaussian() * 10;
                    }
                    double ey = pYaw - yaw;
                    double ep = pPitch - pitch;
                    double vYaw = kp * ey / 20.0 + kv * histVel[seen];
                    double vPitch = kp * ep / 20.0 * 0.8;
                    double burst = 1 + 0.35 * Math.sin(2 * Math.PI * burstHz * tick / 20.0 + burstPhase);
                    arYaw = arYaw * 0.7 + r.nextGaussian() * 0.3;
                    arPitch = arPitch * 0.7 + r.nextGaussian() * 0.3;
                    dYaw = vYaw * burst * (1 + noiseRel * arYaw) + r.nextGaussian() * 0.12;
                    dPitch = vPitch * burst * (1 + noiseRel * arPitch) + r.nextGaussian() * 0.08;
                    if (Math.abs(ey) > 25 && r.nextDouble() < 0.5) {
                        // flick: arrives in 2-4 ticks with an error of 3% +- 8%
                        double over = 1 + 0.03 + r.nextGaussian() * 0.08;
                        dYaw = ey * over / (2 + r.nextInt(3));
                    }
                    if (kind == Kind.ASSIST) {
                        dYaw += eYaw * assist;
                        dPitch += ePitch * assist;
                    }
                    // integer mouse counts, the remainder stays in the sensor
                    double cy = dYaw / q + carryYaw;
                    double cp = dPitch / q + carryPitch;
                    long ny = Math.round(cy);
                    long np = Math.round(cp);
                    carryYaw = cy - ny;
                    carryPitch = cp - np;
                    countsYaw = ny;
                    countsPitch = np;
                    mouse = true;
                    dYaw = 0;
                    dPitch = 0;
                    break;
                }
            }

            float newYaw;
            float newPitch;
            if (mouse) {
                // Like the client (MouseHandler#turnPlayer + Entity#turn): on
                // every frame the counts that arrived become degrees with
                // float arithmetic and are added to the float rotation. The player's
                // fps (40-240) decide how many frames per tick.
                mouse = false;
                newYaw = yaw;
                newPitch = pitch;
                int frameCount = Math.max(1, frames + r.nextInt(3) - 1);
                long[] fy = split(countsYaw, frameCount, r);
                long[] fp = split(countsPitch, frameCount, r);
                for (int frame = 0; frame < frameCount; frame++) {
                    if (fy[frame] == 0 && fp[frame] == 0) {
                        continue;
                    }
                    newYaw += (float) (fy[frame] * mouseF) * 0.15F;
                    newPitch += (float) (fp[frame] * mouseF) * 0.15F;
                    newPitch = Math.max(-90.0F, Math.min(90.0F, newPitch));
                }
            } else {
                newYaw = (float) (yaw + dYaw);
                newPitch = (float) Math.max(-90, Math.min(90, pitch + dPitch));
            }
            float sy = newYaw - yaw;
            float sp = newPitch - pitch;
            yaw = newYaw;
            pitch = newPitch;
            if (sy == 0.0f && sp == 0.0f) {
                continue;
            }
            out.add(new float[]{sy, sp, yaw, pitch}); // delta + absolute rotation
        }
        return out;
    }
}
