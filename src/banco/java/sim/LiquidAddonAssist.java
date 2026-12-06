package sim;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * The "humanized" aim assist of the LiquidAddon add-on for LiquidBounce, profile A, rebuilt from its described
 * behaviour, not from its code (GPL-3.0). It works on the real view, in whole mouse counts, on top
 * of the simulated hand: every tick it gets the hand's counts and the angles towards the target and returns the
 * counts that reach the view.
 * <ul>
 *   <li>Base: range 3.4 (to the hitbox), field of view 24 degrees, strength 35% of the error per tick, at most 7
 *       degrees per tick, pitch at half strength, a one-tick lead ({@code Predict}, in AuraSim), an aim height drawn
 *       once per engagement between the centre and the eyes with a small tremble.</li>
 *   <li>Gates, multiplied: {@code HandOnly} (only while the hand moves at least one count; off at once when it
 *       stops, back in 4 ticks), {@code HandCoherence} (per axis: full towards the target, 0.35 otherwise),
 *       {@code ChaseLoad} (1 down to 0.55 as the error nears the field of view), {@code OnlyOnCrosshair} (the
 *       crosshair within the entity's cone, {@code atan(max(width, height) / 2 / distance)}, fading over 1.5 degrees
 *       beyond it), reaction delay 200 +- 100 ms and fade-in 300 ms (x0.75-1.35, three curve shapes) at every
 *       engagement, {@code IdleChance} 15% with irregular pauses, a rise limited to 2-6 ticks.</li>
 *   <li>Noise: mouse noise up to 2 counts, overshoot 10%, strength spread 20%, dead zone 0.4 degrees (never under one
 *       count).</li>
 *   <li>{@code Friction} 20%: inside the same cone it takes whole counts away from the hand (with a carry), less with
 *       distance, rising at the start of each engagement.</li>
 *   <li>Sequence guards: {@code RepeatGuard} (never three identical steps; the third moves by one count, alternating
 *       sign and axis), {@code PatternGuard} (no cycle of 2-6 steps repeated three times: the closing step moves by
 *       1-2 counts and the debt is given back on the next step).</li>
 *   <li>{@code AttackSync} (holds the click until the crosshair is on the entity) is in AuraSim's click.</li>
 * </ul>
 * Single layers can be turned off to see which layer hides which signal ({@link #setOff}, or
 * {@code -Dla.off=HandOnly,RepeatGuard,...}): HandOnly, HandCoherence, ChaseLoad, OnlyOnCrosshair, Delay (reaction
 * and fade-in), Idle, Rise, Noise, Friction, RepeatGuard, PatternGuard, AttackSync; for LA_HITSELECT also HitSelect
 * (in AuraSim's click).
 */
final class LiquidAddonAssist {

    static final double RANGE = 3.4;
    static final double FOV = 24.0;
    static final double STRENGTH = 0.35;
    static final double MAX_SPEED = 7.0;
    static final double FRICTION = 0.20;
    static final double CONE_BAND = 1.5;
    /** The layers that can be turned off; "Assist" is the pull itself (friction and guards stay). */
    static final String[] LAYERS = {"Assist", "HandOnly", "HandCoherence", "ChaseLoad", "OnlyOnCrosshair", "Delay",
            "Idle", "Rise", "Noise", "Friction", "RepeatGuard", "PatternGuard", "AttackSync"};
    private static volatile Set<String> offLayers = parse(System.getProperty("la.off", ""));
    /**
     * For the "la" table, summed over the sessions until {@link #resetStats}: ticks, ticks with the assist on, |assist
     * counts|, |hand counts|, counts taken by the friction, RepeatGuard and PatternGuard interventions. Atomic: the
     * normal bench runs sessions in parallel (only the sequential "la" mode prints them).
     */
    static final java.util.concurrent.atomic.AtomicLongArray STATS = new java.util.concurrent.atomic.AtomicLongArray(7);

    private final Random rnd;
    private final double range;
    private final double fov;
    // engagement
    private boolean engaged;
    private int engagedTicks;
    private int reactionTicks;
    private double fadeTicks;
    private int fadeShape;
    private int riseTicks;
    private double aimHeight = 1.2;
    private double gate;
    // hand
    private int handMovingTicks;
    // idle pauses
    private int idleLeft;
    private int idleCheckIn;
    // quantization of the assist, of the friction and the guards
    private double carryY;
    private double carryP;
    private double frictionY;
    private double frictionP;
    private final ArrayDeque<long[]> recent = new ArrayDeque<>();
    private boolean flip;
    private long debtY;
    private long debtP;

    LiquidAddonAssist(Random rnd) {
        this.rnd = rnd;
        this.range = RANGE;
        this.fov = FOV;
        this.idleCheckIn = 10 + rnd.nextInt(20);
    }

    private static double wrap(double deg) {
        deg %= 360.0;
        if (deg >= 180.0) {
            deg -= 360.0;
        }
        if (deg < -180.0) {
            deg += 360.0;
        }
        return deg;
    }

    private static Set<String> parse(String list) {
        return Set.of(list.toLowerCase(Locale.ROOT).split(","));
    }

    /** Comma-separated layers to turn off ("" = all on). */
    static void setOff(String list) {
        offLayers = parse(list);
    }

    static boolean off(String layer) {
        return offLayers.contains(layer.toLowerCase(Locale.ROOT));
    }

    static void resetStats() {
        for (int i = 0; i < STATS.length(); i++) {
            STATS.set(i, 0L);
        }
    }

    /** "assist on x% of the ticks, assist/hand counts, friction, guards per minute", from {@link #STATS}. */
    static String stats() {
        long ticks = Math.max(1L, STATS.get(0));
        double minutes = ticks / 1200.0;
        return String.format("assist on %d%% of the ticks, assist/hand counts %.2f, friction %.1f%% of the hand,"
                        + " RepeatGuard %.1f/min, PatternGuard %.1f/min", 100 * STATS.get(1) / ticks,
                STATS.get(2) / (double) Math.max(1L, STATS.get(3)), 100.0 * STATS.get(4) / Math.max(1L, STATS.get(3)),
                STATS.get(5) / minutes, STATS.get(6) / minutes);
    }

    /** 1 inside the entity's cone, down to 0 over {@link #CONE_BAND} degrees beyond it. */
    static double coneWeight(double angle, double cone) {
        if (angle <= cone) {
            return 1.0;
        }
        return Math.max(0.0, 1.0 - (angle - cone) / CONE_BAND);
    }

    /** The height of the aim point above the target's feet for this engagement (centre to eyes, small tremble). */
    double aimHeight() {
        return aimHeight + (off("Noise") ? 0.0 : rnd.nextGaussian() * 0.04);
    }

    /**
     * One client tick.
     *
     * @param handY       the hand's yaw counts this tick (already quantized)
     * @param handP       the hand's pitch counts this tick
     * @param yawErr      degrees from the view to the aim point's bearing (with the lead)
     * @param pitchErr    degrees from the view to the aim point
     * @param entityAngle degrees between the crosshair and the entity's centre
     * @param cone        the entity's cone in degrees
     * @param distance    blocks from the eyes to the hitbox
     * @param quantum     degrees per mouse count
     * @return {yaw counts, pitch counts} that reach the view
     */
    long[] step(long handY, long handP, double yawErr, double pitchErr, double entityAngle, double cone,
                double distance, double quantum) {
        boolean inReach = distance <= range && entityAngle <= fov;
        if (inReach && !engaged) {
            engaged = true;
            engagedTicks = 0;
            reactionTicks = off("Delay") ? 0
                    : (int) Math.round(Math.max(100.0, Math.min(300.0, 200.0 + rnd.nextGaussian() * 50.0)) / 50.0);
            fadeTicks = off("Delay") ? 0.0 : 6.0 * (0.75 + rnd.nextDouble() * 0.6);
            fadeShape = rnd.nextInt(3);
            riseTicks = 2 + rnd.nextInt(5);
            aimHeight = 0.9 + rnd.nextDouble() * 0.72; // between the centre (0.9) and the eyes (1.62)
        } else if (!inReach) {
            engaged = false;
        }
        engagedTicks++;

        boolean handMoves = handY != 0 || handP != 0;
        handMovingTicks = handMoves ? handMovingTicks + 1 : 0;
        double coneW = coneWeight(entityAngle, cone);

        // the gates
        double target = 0.0;
        if (engaged && engagedTicks > reactionTicks) {
            double g = 1.0;
            if (fadeTicks > 0) {
                double t = Math.min(1.0, (engagedTicks - reactionTicks) / fadeTicks);
                g *= fadeShape == 0 ? t : fadeShape == 1 ? t * t : Math.sqrt(t);
            }
            if (!off("HandOnly")) {
                g *= handMoves ? Math.min(1.0, handMovingTicks / 4.0) : 0.0;
            }
            if (!off("ChaseLoad")) {
                g *= 1.0 - 0.45 * Math.min(1.0, entityAngle / fov);
            }
            if (!off("OnlyOnCrosshair")) {
                g *= coneW;
            }
            if (!off("Idle")) {
                if (idleLeft > 0) {
                    idleLeft--;
                    g = 0.0;
                } else if (--idleCheckIn <= 0) {
                    idleCheckIn = 10 + rnd.nextInt(30);
                    if (rnd.nextDouble() < 0.15) {
                        idleLeft = 4 + rnd.nextInt(16);
                    }
                }
            }
            target = g;
        }
        // the assist climbs back in 2-6 ticks, it drops at once
        if (off("Rise") || target <= gate) {
            gate = target;
        } else {
            gate = Math.min(target, gate + 1.0 / riseTicks);
        }

        // the assist step, in degrees
        double sy = 0.0;
        double sp = 0.0;
        boolean pulls = gate > 0.0 && !off("Assist");
        if (pulls) {
            double strength = STRENGTH * (off("Noise") ? 1.0 : 0.8 + rnd.nextDouble() * 0.4);
            // Bezier-like approach: a little softer far from the target, full near it
            double x = Math.min(1.0, entityAngle / fov);
            double curve = 1.0 - 0.3 * x * x * (3 - 2 * x);
            double wantY = yawErr * strength * curve;
            double wantP = pitchErr * strength * 0.5 * curve;
            double coherY = off("HandCoherence") || Math.signum(handY) == Math.signum(yawErr) ? 1.0 : 0.35;
            double coherP = off("HandCoherence") || Math.signum(handP) == Math.signum(pitchErr) ? 1.0 : 0.35;
            double dead = Math.max(0.4, quantum);
            sy = Math.abs(yawErr) < dead ? 0.0 : wantY * gate * coherY;
            sp = Math.abs(pitchErr) < dead ? 0.0 : wantP * gate * coherP;
            if (!off("Noise") && rnd.nextDouble() < 0.10) {
                double over = 1.1 + rnd.nextDouble() * 0.3; // overshoot
                sy *= over;
                sp *= over;
            }
            sy = Math.max(-MAX_SPEED, Math.min(MAX_SPEED, sy));
            sp = Math.max(-MAX_SPEED, Math.min(MAX_SPEED, sp));
        }
        double cy = sy / quantum + carryY;
        double cp = sp / quantum + carryP;
        long ay = Math.round(cy);
        long ap = Math.round(cp);
        carryY = cy - ay;
        carryP = cp - ap;
        if (pulls && !off("Noise")) {
            ay += Math.round(Math.max(-2.0, Math.min(2.0, rnd.nextGaussian() * 0.7 * gate)));
            ap += Math.round(Math.max(-2.0, Math.min(2.0, rnd.nextGaussian() * 0.4 * gate)));
        }

        // Friction: inside the cone the hand loses whole counts (with a carry)
        long hy = handY;
        long hp = handP;
        if (!off("Friction") && engaged && coneW > 0.0) {
            double w = FRICTION * coneW * (1.0 - 0.5 * Math.min(1.0, distance / range))
                    * Math.min(1.0, engagedTicks / 10.0);
            frictionY += hy * w;
            frictionP += hp * w;
            long takeY = Math.round(frictionY);
            long takeP = Math.round(frictionP);
            frictionY -= takeY;
            frictionP -= takeP;
            hy -= takeY;
            hp -= takeP;
            STATS.addAndGet(4, Math.abs(takeY) + Math.abs(takeP));
        }
        STATS.incrementAndGet(0);
        STATS.addAndGet(1, pulls ? 1 : 0);
        STATS.addAndGet(2, Math.abs(ay) + Math.abs(ap));
        STATS.addAndGet(3, Math.abs(handY) + Math.abs(handP));

        long y = hy + ay + debtY;
        long p = hp + ap + debtP;
        debtY = 0;
        debtP = 0;
        long[] out = guards(y, p);
        remember(out);
        return out;
    }

    /** RepeatGuard and PatternGuard on the step about to leave. */
    private long[] guards(long y, long p) {
        if (!off("RepeatGuard") && recent.size() >= 2) {
            Iterator<long[]> back = recent.descendingIterator();
            long[] a = back.next();
            long[] b = back.next();
            if (a[0] == y && a[1] == p && b[0] == y && b[1] == p) {
                STATS.incrementAndGet(5);
                flip = !flip;
                long s = flip ? 1 : -1;
                boolean rest = y == 0 && p == 0;
                if (rest ? flip : Math.abs(y) >= Math.abs(p)) {
                    y += s;
                } else {
                    p += s;
                }
            }
        }
        if (!off("PatternGuard")) {
            long[][] hist = recent.toArray(new long[0][]);
            int n = hist.length;
            for (int len = 2; len <= 6; len++) {
                // would this step complete a cycle of len steps repeated three times?
                if (n < 3 * len - 1) {
                    continue;
                }
                boolean cycle = hist[n - len][0] == y && hist[n - len][1] == p;
                for (int i = n - 3 * len + 1; cycle && i < n - len; i++) {
                    cycle = hist[i][0] == hist[i + len][0] && hist[i][1] == hist[i + len][1];
                }
                // a cycle of rests is a still mouse, not a pattern
                if (cycle && !(y == 0 && p == 0 && allZero(hist, n - 3 * len + 1))) {
                    STATS.incrementAndGet(6);
                    long shift = (rnd.nextBoolean() ? 1 : -1) * (1 + rnd.nextInt(2));
                    if (Math.abs(y) >= Math.abs(p)) {
                        y += shift;
                        debtY -= shift;
                    } else {
                        p += shift;
                        debtP -= shift;
                    }
                    break;
                }
            }
        }
        return new long[]{y, p};
    }

    private static boolean allZero(long[][] hist, int from) {
        for (int i = Math.max(0, from); i < hist.length; i++) {
            if (hist[i][0] != 0 || hist[i][1] != 0) {
                return false;
            }
        }
        return true;
    }

    private void remember(long[] step) {
        recent.addLast(step);
        while (recent.size() > 18) {
            recent.pollFirst();
        }
    }
}
