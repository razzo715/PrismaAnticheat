package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.KillAuraReactionCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Bench for the KILLAURA checks (0.11): server, network and client simulated to the
 * millisecond, like the triggerbot bench.
 *
 * <ul>
 *   <li><b>server</b>: the opponent strafes around the player at 2.2-3.4
 *       blocks (direction changes every 3-20 ticks, or at a fixed "ADAD" rhythm),
 *       jumps now and then; every tick a PING, every 2 ticks the relative
 *       movement (quantized to 1/4096), every 60 an absolute position. Every
 *       10 ticks the target direction for the target check, like the main
 *       thread task;</li>
 *   <li><b>network</b>: latency with jitter in both directions, order guaranteed;</li>
 *   <li><b>client</b>: processes the packets, answers the PINGs, interpolates
 *       the opponent in 3 steps; the player can strafe too. Aim and
 *       clicks according to the profile: humans (visual delay 100-250 ms, motor
 *       noise, mouse in whole steps with any sensitivity) or killaura
 *       (constant speed, fixed or random interpolation, lock-on, with or
 *       without "GCD fix", silent, with delay, aim assist).</li>
 * </ul>
 */
public final class AuraSim {

    enum Profile {
        HUMAN(true), HUMAN_FAST(true), HUMAN_PREDICT(true), HUMAN_SHAKY(true), HUMAN_LAZY(true),
        /** 0.12: aims at the head (at the height of its own eyes), the worst case for lockpoint. */
        HUMAN_HEAD(true),
        /** 0.12: at the head AND leads the target: effective delay almost zero on straight strafes. */
        HUMAN_HEAD_PREDICT(true),
        AURA_CONSTANT(false), AURA_LERP(false), AURA_RANDOM(false), AURA_LOCK(false),
        AURA_CONSTANT_GCD(false), AURA_LERP_GCD(false), AURA_RANDOM_GCD(false), AURA_LOCK_GCD(false),
        AURA_POSTSTEP(false), AURA_SILENT(false), AURA_DELAY3(false), ASSIST(false),
        /**
         * silent aim with whole mouse counts, a dead zone, and a guard that never lets the same step out three
         * ticks in a row (a one-count nudge, alternating sign, and axis on a rest): the "rest" check
         */
        AURA_GUARDED(false),
        // 0.12: LiquidBounce 0.40 (RotationManager, PointTracker, AngleSmooth), from the sources
        /** default: Linear 180 (snap to the closest point), server-side rotation only */
        LB_LINEAR(false),
        /** Linear with speed 40-60 degrees per tick */
        LB_LINEAR60(false),
        /** Interpolation: yaw 80-85%, pitch 20-25%, sigmoid and Bezier */
        LB_INTERP(false),
        /** Acceleration: acceleration limited to 20-25 degrees/tick^2 with random errors */
        LB_ACCEL(false),
        /** RotationTiming Snap: aims only in the tick before the click, 5 ticks of waiting, return */
        LB_SNAP(false),
        /** RotationTiming OnTick: fake rotation, hit and real rotation in the same tick */
        LB_ONTICK(false),
        /**
         * 0.12.1: HitFlick (mode 2): human aim and clicks, but in the tick before each click the sent yaw jumps
         * 30-90 degrees off the target; the click tick sends the view again (the knockback follows the yaw of the tick before)
         */
        HITFLICK(false),
        /** stress (0.12.1): 1-tick reaction (50 ms, beyond human), leads, tracks smoothly */
        HUMAN_ST_FAST(true),
        /** stress (0.12.1): 2-tick reaction, leads the target */
        HUMAN_ST_PRED2(true),
        /**
         * stress (0.12.1): gamepad, limited angular speed (3 degrees/tick yaw, 2 pitch), linear stick. The
         * view turns in every frame by stick times speed times frame time (no quantum), with stick noise whose values
         * were chosen before running the benches and are NOT measured on a real controller, all on the low (smooth)
         * side of what is plausible:
         * <ul>
         * <li>60-144 FPS per session (common refresh rates and frame caps), every frame 15% longer or shorter; the
         * tick reads the view at the first frame after its 50 ms;</li>
         * <li>scaled radial dead zone 0.10 of the stick's travel (controller mods and games use about 0.05-0.27,
         * XInput suggests 0.27 for the right stick);</li>
         * <li>thumb tremor 0.5% of the travel (standard deviation, each axis) at 8-12 Hz, the band of physiological
         * tremor: a few hundredths of a millimetre on a stick that travels about 8 mm, more when the thumb holds it
         * against its spring, plus the sensor's noise.</li>
         * </ul>
         */
        HUMAN_ST_PAD(true),
        /**
         * stress (0.12.1, against hitflick): every few seconds glances 20-60 degrees off the target in 2-4 ticks,
         * holds 0-3 ticks, comes back onto it in ONE tick with a hand's error (1 degree + 5% of the angle) and
         * always clicks right on the way back (a hit only if that error leaves the crosshair on the box)
         */
        HUMAN_ST_FLICKBACK(true),
        /**
         * stress (against hitflick on long turns away): like HUMAN_ST_FLICKBACK, but holds 0-8 ticks and comes back
         * with the fastest movement a hand makes: a minimum-jerk flick of 100-160 ms starting at a random moment of
         * the tick (so it spreads over 2-4 ticks), and hits in the first tick with the crosshair on the box
         */
        HUMAN_ST_GLANCE(true),
        /**
         * the "humanized" aim assist of the LiquidAddon add-on, profile A ({@link LiquidAddonAssist}): the
         * simulated hand plus a gated pull of whole mouse counts on the real view, friction, sequence guards, and
         * AttackSync on the click. Last in the list: the seeds of the other profiles depend on their ordinal.
         */
        LA_PROFILE_A(false),
        /**
         * profile A, an autoclicker at 8-12 CPS and HitSelect: for 10 ticks (+-25%) after each hit
         * that lands, the clicks' attacks are dropped and their swings stay
         */
        LA_HITSELECT(false),
        /**
         * sword and axe, the target raises the shield now and then; 200-400 ms after seeing it the hand
         * switches to the axe (one time in five it anticipates), goes back to the sword 3-12 ticks after the hit
         */
        HUMAN_AXE(true),
        /** stress: 150 +- 25 ms, always the axe */
        HUMAN_ST_AXE(true),
        /** the axe 0-1 tick after the shield is seen, back to the sword in the tick after the hit */
        SHIELD_BREAKER(false),
        /** the axe a fixed 3 or 4 ticks after the shield is seen (the check must see the dispersion) */
        SHIELD_BREAKER_DELAY(false),
        /** axe, hit and sword in the same tick (autoweapon C) */
        SILENT_AXE(false),
        /**
         * LiquidBounce's Aimbot MODULE (not the killaura) as in the live test: it turns the real view,
         * "Requires: Click" (it works only in the ticks with the attack key down), aim point = the point of the
         * hitbox closest to the eyes, range 4.2, Angle Smooth Linear 180 degrees per tick on both axes (the whole
         * turn in one tick). The hand rests for stretches and aims for others; the player clicks when the weapon
         * is charged, wherever the crosshair is.
         */
        AIMBOT_LINEAR(false),
        /** the same module, Linear 30-60 degrees per tick */
        AIMBOT_LINEAR60(false),
        /** the same module, Linear 10-20 degrees per tick (a large offset takes several ticks) */
        AIMBOT_LINEAR20(false),
        /**
         * HUMAN with the pitch of the real legit recordings. The other humans' pitch is an exact controller
         * (gain 0.2-0.36 on the vertical error, residual about 0.2 of the step); on the recordings the gain toward
         * the body is 0.01-0.12 and the residual 0.6-1.7 of the step: the vertical speed follows its last two steps
         * (autocorrelation 0.7 at one tick, a swing back after about 5) with noise that grows with the horizontal
         * step, and only a weak pull toward the target. Its own random numbers; last in the list (the seeds of the
         * other profiles depend on their ordinal)
         */
        HUMAN_LOOSE_PITCH(true),
        /**
         * a player who jumps and hits on the way down. A jump 1-6 ticks after landing, one click per jump
         * drawn around 6.5-8.5 ticks after the jump (sigma 1.0-1.6 ticks; the first critical tick is the 7th after
         * the jump); a quarter of the sessions spam-click at 6-12 CPS instead. The five smartcrit profiles have their
         * own random numbers and stay last in the list
         */
        HUMAN_CRIT(true),
        /** stress, the steadiest hand: the click centred 6.2-6.8 ticks after the jump, sigma 0.6 ticks (30 ms) */
        HUMAN_ST_CRIT(true),
        /**
         * the space bar held and a sword: jumps again on landing (every 12 ticks, as many as the charge
         * needs) and clicks once per jump, centred 7-10 ticks after the jump, sigma 0.6 ticks (30 ms), rounded to
         * the nearest tick
         */
        HUMAN_BHOP_CRIT(true),
        /**
         * KillAura with smart criticals: jumps again on landing and holds the charged hit (12 ticks) until
         * the first tick the server counts as a critical
         */
        AURA_SMARTCRIT(false),
        /**
         * as AURA_SMARTCRIT with one tick of delay on a share of the jumps (half; the crit mode sweeps the
         * share), counted from the tick it would hit (critical, charged, on the target): where the check stops
         * seeing it
         */
        AURA_SMARTCRIT_JITTER(false),
        /**
         * An aim assist that turns the real view by whole mouse counts, one step per tick, with the
         * proportional model of {@link MotorAim} (about 45% of the error per tick, never past it). Aim point one tick
         * ahead of the target, still while the cheater stands still, +-0.0375 blocks of noise while it moves; it hits
         * with the crosshair on the box at a charge of 90-120%. The four MOTOR_ profiles have their own random
         * numbers, stay last in the list and run only when asked for (prefix MOTOR), never in the factory run
         */
        MOTOR_PROP(false),
        /** The same with the minimum jerk point-to-point model (Fitts, quintic, one-count micro steps) */
        MOTOR_MJ(false),
        /** The same with minimum jerk plus pursuit (dead zone 4/6 degrees/s, pitch x0.3, catch-ups) */
        MOTOR_MJ_TRACK(false),
        /** The same with Fitts and the sigma-lognormal profile (curved, short, corrections, tremor) */
        MOTOR_LOGN(false),
        /**
         * The same aim assist with WindMouse (Ben Land, rewritten from its public description) at the default
         * speed 4 (max step 40 counts, end zone 32), the target 0.5 tick ahead (the factory prediction) and the
         * zero-sum clicker at 8-8 CPS, whose clicks go out only with the crosshair on the box. Run only when asked for
         * (prefix MOTOR), like the other MOTOR_ profiles
         */
        MOTOR_WIND(false),
        /** The same at speed 2 (max step 20 counts, target area 16) */
        MOTOR_WIND_SLOW(false);

        final boolean human;

        Profile(boolean human) {
            this.human = human;
        }

        /**
         * The number in the session seeds: the place in the list, counting six places left empty (three after
         * HITFLICK, one after LA_PROFILE_A, two after AIMBOT_LINEAR20), so that every profile keeps its sessions.
         */
        int slot() {
            int slot = ordinal();
            if (ordinal() > HITFLICK.ordinal()) {
                slot += 3;
            }
            if (ordinal() > LA_PROFILE_A.ordinal()) {
                slot++;
            }
            if (ordinal() > AIMBOT_LINEAR20.ordinal()) {
                slot += 2;
            }
            return slot;
        }
    }

    private static final int TARGET_ID = 42;

    /** droppedattack: the arena is open ground, nothing stands in the line of sight. */
    private static final dev.prisma.ac.platform.BlockWorld OPEN_ARENA = new dev.prisma.ac.platform.BlockWorld() {
        @Override
        public boolean isChunkLoaded(int chunkX, int chunkZ) {
            return true;
        }

        @Override
        public boolean isSolid(int x, int y, int z) {
            return false;
        }

        @Override
        public String blockName(int x, int y, int z) {
            return "AIR";
        }

        @Override
        public java.util.List<double[]> collisionBoxes(int x, int y, int z) {
            return java.util.Collections.emptyList();
        }

        @Override
        public double[] rayTrace(double x, double y, double z, double dx, double dy, double dz, double distance,
                                 boolean collision) {
            return null;
        }
    };
    /** For the analysis: receives {check, info} of every flag. */
    static volatile java.util.function.BiConsumer<String, String> infoSink;
    /** receives the PlayerData of every new session, to add bench-only probes to its checks. */
    static volatile java.util.function.Consumer<PlayerData> sessionHook;
    /** the share of AURA_SMARTCRIT_JITTER's jumps whose hit leaves one tick late. */
    static volatile double critJitter = 0.5;
    private static final double EYE = 1.62;
    // 0.12.1: try other ranges/targets/speeds without touching the defaults:
    //   -Daura.range=8 -Daura.dist0=6.2:7.8 -Daura.distw=6.2:7.8 -Daura.vscale=0.5
    private static final double RANGE = Double.parseDouble(System.getProperty("aura.range", "3.0"));
    private static final double[] DIST0 = parseRange(System.getProperty("aura.dist0", "2.6:3.2"));
    private static final double[] DISTW = parseRange(System.getProperty("aura.distw", "2.3:3.3"));
    private static final double VSCALE = Double.parseDouble(System.getProperty("aura.vscale", "1.0"));
    /**
     * frames per tick of every session (1 = 20 FPS, 2 = 40 FPS); 0 = the drawn 2-12 (40-240 FPS) of the
     * normal runs. Bench only: -PauraArgs="-Daura.frames=1". Under 20 FPS (several ticks per frame) is not simulated.
     */
    private static final int FRAMES = Integer.parseInt(System.getProperty("aura.frames", "0"));
    /**
     * -Daura.stops=0.3: at each change of direction the opponent stands still instead, with this probability, for
     * 10-40 ticks (the "rest" check needs a target that stops: the view of a hand then rests too). Default 0: the
     * opponent never stops and no extra random number is drawn, so the normal bench is unchanged.
     */
    private static final double STOPS = Double.parseDouble(System.getProperty("aura.stops", "0"));
    /**
     * CHOSEN: the point the MOTOR_ generators aim at. "centre" (default): a fixed
     * point at half the target's height. "box": the point of the box nearest to the crosshair, the box shrunk to 60%
     * of its size, so a crosshair already inside does not move for the aim point.
     */
    private static final boolean MOTOR_BOX = "box".equals(System.getProperty("motor.point", "centre"));
    /**
     * -Daura.straight=true: the opponent never strafes, it walks straight at the player and keeps its
     * distance, like the zombies of the real LiquidBounce recording; the view moves only for the player's own strafe,
     * the knockback and the jumps. Settable by the "la" mode.
     */
    static volatile boolean straight = Boolean.getBoolean("aura.straight");
    // a server below 20 TPS. Defaults = 20 TPS, nothing changes in the normal bench (same instants, same
    // random numbers). Set by the "tps" mode.
    /** Nominal length of a server tick (ms): 50, or 83 with "/tick rate 12" (the world slows down with it). */
    static volatile int tickMs = 50;
    /** Length of a client tick (ms): 50; with "/tick rate 12" the client slows down to the server's rate. */
    static volatile int clientMs = 50;
    /** Main-thread work of every server tick (ms). Above tickMs the server is overloaded: it ticks every workMs. */
    static volatile int workMs = 0;
    /** Overload in bursts: every stallEveryMs one tick takes stallMs more, then the server catches up. 0 = never. */
    static volatile int stallEveryMs = 0;
    static volatile int stallMs = 0;
    /**
     * Where in the tick's work the entity tracker sends the positions: 0 = right behind the PING (the work comes
     * after: entities, block entities), 1 = at the end (the work comes first: plugins, chunks).
     */
    static volatile double trackerAt = 0.0;
    /**
     * The replica as it was before the low-TPS fix ("tps ... prima"): a ping so long that an update sent after the PONG of
     * its PING waits for the next PONG, as it used to.
     */
    static volatile boolean oldReplica = false;
    // 0.12.1: HitFlick bypass options of the ghost clients (HITFLICK profile only):
    //   -PauraArgs="-Daura.flickChance=0.2 -Daura.flickDelayMs=2000"
    private static final double FLICK_CHANCE = Double.parseDouble(System.getProperty("aura.flickChance", "1.0"));
    private static final long FLICK_DELAY_TICKS = Long.parseLong(System.getProperty("aura.flickDelayMs", "0")) / 50L;
    //   -Daura.flickTicks=3 (turn away in 3 ticks) -Daura.flickError=4 (way back off by up to 2 degrees)
    //   -Daura.flickPitch=10 (the pitch moves too and does not come back exactly)
    private static final int FLICK_TICKS = Math.max(1, Integer.parseInt(System.getProperty("aura.flickTicks", "1")));
    private static final double FLICK_ERROR = Double.parseDouble(System.getProperty("aura.flickError", "0"));
    private static final double FLICK_PITCH = Double.parseDouble(System.getProperty("aura.flickPitch", "0"));
    //   -Daura.flickTrace=true: prints the sent yaw turn of every tick around each flick (from 2 ticks before to 1 after)
    private static final boolean FLICK_TRACE = Boolean.getBoolean("aura.flickTrace");

    /** A turn of whole mouse counts, with the client's float rounding (Entity.turn). */
    private static float mouseTurn(long counts, double mouseF) {
        return (float) (counts * mouseF) * 0.15F;
    }

    private static float clampPitch(float pitch) {
        return Math.max(-90.0F, Math.min(90.0F, pitch));
    }

    private static double[] parseRange(String s) {
        String[] p = s.split(":");
        return new double[]{Double.parseDouble(p[0]), Double.parseDouble(p[1])};
    }

    private static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    static final class Result {
        final Map<String, Integer> flags = new TreeMap<>();
        int attacks;
        int misses;
        /** client ticks, and those with the crosshair (the hit's rotation) on the target's box ("la" table) */
        int ticks;
        int onTicks;
        /** the jumps of the crit profiles */
        int jumps;
        /** the human crit clicks off the box: out of reach, off in yaw, off in pitch */
        final int[] missWhy = new int[3];
        /** the yaw error summed over the clicks off in yaw (degrees) */
        double missYawSum;
        final List<double[]> blocks = new ArrayList<>();
        /** flickstudy: every hit whose previous tick's yaw was off the target, {off, rest, len, toward, iso, after} */
        final List<double[]> flickCases = new ArrayList<>();
        /** the session's PlayerData (the load bench measures its heap) */
        PlayerData data;
    }

    /** flickstudy: per client tick the sent yaw (not wrapped), the bearing of the shown target and the hit. */
    private static final boolean FLICK_STUDY = Boolean.getBoolean("aura.flickStudy");

    /**
     * flickstudy: for each hit at tick k, o = sent yaw - bearing of the target. A case is a hit whose tick k-1 was at
     * least 12 degrees off the target while some tick of the 13 before was within 10 degrees of it (on the target,
     * then off, then back on the hit). off = |o(k-1)|, rest = |o(k) - o(m)| (m = last tick on the target), len = k-1-m,
     * toward = turn of tick k-1 towards the target / off, iso = max(|turn k-1|, |turn k+1|) / |turn k|.
     */
    private static void flickStudy(float[] sent, double[] bearing, boolean[] hit, int n, List<double[]> out) {
        for (int k = 15; k < n - 1; k++) {
            if (!hit[k]) {
                continue;
            }
            double ok = wrap(sent[k] - bearing[k]);
            double o1 = wrap(sent[k - 1] - bearing[k - 1]);
            if (Math.abs(o1) < 12.0) {
                continue;
            }
            int m = -1;
            for (int t = k - 2; t >= k - 14; t--) {
                if (hit[t]) {
                    break;
                }
                if (Math.abs(wrap(sent[t] - bearing[t])) <= 10.0) {
                    m = t;
                    break;
                }
            }
            if (m < 0) {
                continue;
            }
            double om = wrap(sent[m] - bearing[m]);
            double turnK = sent[k] - sent[k - 1];
            double turn1 = sent[k - 1] - sent[k - 2];
            double turnA = sent[k + 1] - sent[k];
            double o2 = wrap(sent[k - 2] - bearing[k - 2]);
            double oA = wrap(sent[k + 1] - bearing[k + 1]);
            // in offset terms (the target's own motion removed): how much of the way back happened in the tick
            // before the hit, and how much the view still moves after it
            double toward = Math.signum(o1) * (o2 - o1) / Math.abs(o1);
            double tail = Math.abs(oA - ok) / Math.abs(o1);
            out.add(new double[]{Math.abs(o1), Math.abs(ok - om), k - 1 - m, toward, tail, Math.abs(ok)});
        }
    }

    public static Result run(Profile profile, long seed, int seconds, int latencyMs, int jitterMs) {
        Random rnd = new Random(seed);
        Result result = new Result();
        Check.testSink = (check, info) -> {
            String cat = check.getCategory();
            if (cat.equals("Aim") || cat.equals("Combat")) {
                result.flags.merge(check.getName(), 1, Integer::sum);
                java.util.function.BiConsumer<String, String> dbg = infoSink;
                if (dbg != null) {
                    dbg.accept(check.getName(), info);
                }
            }
        };
        KillAuraReactionCheck.testBlocks = result.blocks::add;
        dev.prisma.ac.check.combat.DroppedAttackCheck.testWorld = OPEN_ARENA;
        // the size of the target is per session: the clock starts again
        dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(TARGET_ID);
        PlayerData data = new PlayerData(new UUID(0x51L, seed), "aura");
        data.setEntityId(7);
        java.util.function.Consumer<PlayerData> hook = sessionHook;
        if (hook != null) {
            hook.accept(data);
        }
        if (OLD_CLIENT) {
            data.setClientProtocol(767);
        }
        // x, z, y, ground (1 or 0)
        double[] lastSentPos = {Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        float[] lastSentRot = {Float.NaN, Float.NaN};
        MovementContext ctx = data.getContext();
        ctx.attributesKnown = true;
        ctx.attrEntityRange = RANGE;
        ctx.attrAttackSpeed = 1.6;

        long now = 1_000_000L;
        Clock.set(now);

        // ---- session ----
        double slider = rnd.nextDouble() < 0.33 ? 0.5 : (10 + rnd.nextInt(123)) / 142.0;
        double sd = slider * 0.6F + 0.2F;
        double mouseF = sd * sd * sd * 8.0;
        double quantum = mouseF * 0.15F;
        int drawnFrames = 2 + rnd.nextInt(11);
        // the draw happens anyway, so with -Daura.frames the rest of the session keeps its random sequence
        int frames = FRAMES > 0 ? FRAMES : drawnFrames;
        boolean strafer = rnd.nextDouble() < 0.5;
        boolean rhythmic = rnd.nextDouble() < 0.3;
        boolean mirror = rnd.nextDouble() < 0.3;
        // the human who "follows the combo": on the click already raises the aim (knows the
        // target will fly upward) and the click makes the mouse shake
        boolean anticipate = rnd.nextDouble() < 0.5;
        // recoil of the hits on the target: {pending, vx, vy, vz}
        final double[] kb = new double[4];
        int mirrorDelay = 3 + rnd.nextInt(4);
        double[] strafeHist = new double[64];
        int rhythm = 5 + rnd.nextInt(4);

        // human
        int delay;
        switch (profile) {
            case HUMAN_FAST:
                delay = 2 + rnd.nextInt(2);
                break;
            case HUMAN_ST_FAST:
                delay = 1;
                break;
            case HUMAN_ST_PRED2:
                delay = 2;
                break;
            case HUMAN_ST_PAD:
                delay = 3;
                break;
            case HUMAN_PREDICT:
            case HUMAN_HEAD_PREDICT:
                delay = 3 + rnd.nextInt(2);
                break;
            default:
                delay = 3 + rnd.nextInt(3);
                break;
        }
        double kp = (profile == Profile.HUMAN_LAZY ? 0.12 : 0.25) + rnd.nextDouble() * 0.2;
        double kv = profile == Profile.HUMAN_LAZY ? 0.4 : 0.6 + rnd.nextDouble() * 0.4;
        if (profile == Profile.HUMAN_ST_FAST) {
            kp = 0.5 + rnd.nextDouble() * 0.2;
            kv = 0.95 + rnd.nextDouble() * 0.05;
        } else if (profile == Profile.HUMAN_ST_PRED2) {
            kp = 0.4 + rnd.nextDouble() * 0.2;
            kv = 0.85 + rnd.nextDouble() * 0.1;
        }
        double noiseRel = (profile == Profile.HUMAN_SHAKY ? 0.35 : 0.12) + rnd.nextDouble() * 0.15;
        double tremor = profile == Profile.HUMAN_SHAKY ? 0.35 : 0.1;
        double burstHz = 5 + rnd.nextDouble() * 3;
        double burstPhase = rnd.nextDouble() * Math.PI * 2;
        double arY = 0;
        double arP = 0;
        double carryY = 0;
        double carryP = 0;
        long guardY1 = Long.MIN_VALUE;
        long guardP1 = Long.MIN_VALUE;
        long guardY2 = Long.MIN_VALUE;
        long guardP2 = Long.MIN_VALUE;
        boolean guardFlip = false;
        int lookAway = 0;
        double awayYaw = 0;
        // killaura
        double cap = 8 + rnd.nextDouble() * 32;
        double lerp = 0.25 + rnd.nextDouble() * 0.35;
        double assist = 0.2 + rnd.nextDouble() * 0.2;
        double offYaw = 0;
        boolean head = profile == Profile.HUMAN_HEAD || profile == Profile.HUMAN_HEAD_PREDICT;
        boolean predict = profile == Profile.HUMAN_PREDICT || profile == Profile.HUMAN_HEAD_PREDICT
                || profile == Profile.HUMAN_ST_FAST || profile == Profile.HUMAN_ST_PRED2;
        double offHeight = head ? 1.5 + rnd.nextDouble() * 0.25 : 1.0 + rnd.nextDouble() * 0.5;
        // LiquidAddon's assist (its own random numbers: the hand's stream stays the one of its seed)
        final LiquidAddonAssist laAssist = profile == Profile.LA_PROFILE_A || profile == Profile.LA_HITSELECT
                ? new LiquidAddonAssist(new Random(seed * 31L + 0x1AL)) : null;
        long laHeld = 0;
        // the aim generators, with their own random numbers (the hand's stream stays the one of its seed):
        // the model, then the aim point's noise and the charge of the next hit
        final MotorAim motor = motorMode(profile) == null ? null
                : new MotorAim(motorMode(profile), new Random(seed * 191L + 206L));
        final Random mrnd = new Random(seed * 193L + 206L);
        // the target where it was drawn last tick {x, y, z}, the eye of the last movement {x, z}, the charge (ticks)
        final double[] motorPrev = {Double.NaN, 0.0, 0.0};
        final double[] motorEye = {Double.NaN, 0.0};
        final long[] motorCharge = {13L};
        // the WindMouse profiles click with the zero-sum clicker (its own random numbers), started at the
        // first tick and running all the time; a click goes out only with the crosshair on the box (chosen)
        final boolean wind = profile == Profile.MOTOR_WIND || profile == Profile.MOTOR_WIND_SLOW;
        final ZeroSumClicker windClicker = wind ? new ZeroSumClicker(new Random(seed * 197L + 203L), 8.0, 8.0, 0.0)
                : null;
        final boolean[] windStarted = {false};
        // LA_HITSELECT: the autoclicker's click debt (CPS / 20 per tick) and the end of HitSelect's pause
        double laClicks = 0.0;
        long laPauseUntil = -1;
        // the shield profiles (sword in slot 0, axe in slot 1, a target that raises the shield), with their
        // own random numbers: the other profiles keep their streams
        final WeaponKit.Mode weaponMode = weaponMode(profile);
        final WeaponKit kit = weaponMode == null ? null : new WeaponKit(weaponMode, new Random(seed * 131L + 15L));
        final Random wrnd = new Random(seed * 137L + 15L);
        // HUMAN_LOOSE_PITCH's vertical hand, with its own random numbers (the hand's stream stays the one
        // of its seed): gain toward the target, the weights of the last two vertical steps, noise per tick (degrees)
        final Random prnd = new Random(seed * 157L + 100L);
        final double pGain = 0.01 + prnd.nextDouble() * 0.11;
        final double pA1 = 0.9 + prnd.nextDouble() * 0.2;
        final double pA2 = -0.35 - prnd.nextDouble() * 0.15;
        final double pSigma = 0.25 + prnd.nextDouble() * 0.75;
        double pV1 = 0;
        double pV2 = 0;
        // HUMAN_ST_PAD's frames and stick, with their own random numbers (values in the profile's comment):
        // frame time, tremor frequency, time of the last frame read by a tick after its start, tremor phases
        final Random padRnd = new Random(seed * 163L + 100L);
        final double padFrameMs = 1000.0 / (60.0 + padRnd.nextDouble() * 84.0);
        final double padTremorHz = 8.0 + padRnd.nextDouble() * 4.0;
        final double padDead = 0.10;
        final double padTremor = 0.005 * Math.sqrt(2.0);
        double padLagMs = padRnd.nextDouble() * padFrameMs;
        double padPhaseX = padRnd.nextDouble() * 2.0 * Math.PI;
        double padPhaseY = padRnd.nextDouble() * 2.0 * Math.PI;
        // the jump and the critical hits, with their own random numbers: the other profiles keep their
        // streams and never leave the ground (feet at 64, ground claimed, as before)
        final boolean crit = profile == Profile.HUMAN_CRIT || profile == Profile.HUMAN_ST_CRIT
                || profile == Profile.HUMAN_BHOP_CRIT || profile == Profile.AURA_SMARTCRIT
                || profile == Profile.AURA_SMARTCRIT_JITTER;
        final Random crnd = new Random(seed * 173L + 14L);
        final boolean critSteady = profile == Profile.HUMAN_ST_CRIT;
        final boolean critBhop = profile == Profile.HUMAN_BHOP_CRIT;
        final double critMu = critBhop ? 7.0 + crnd.nextDouble() * 3.0
                : critSteady ? 6.2 + crnd.nextDouble() * 0.6 : 6.5 + crnd.nextDouble() * 2.0;
        final double critSigma = critSteady || critBhop ? 0.6 : 1.0 + crnd.nextDouble() * 0.6;
        final double critCps = profile == Profile.HUMAN_CRIT && crnd.nextDouble() < 0.25 ? 6.0 + crnd.nextDouble() * 6.0 : 0.0;
        final double critLate = profile == Profile.AURA_SMARTCRIT_JITTER ? critJitter : 0.0;
        // the distance the crit profiles keep from the target they chase (blocks)
        final double critKeep = 2.0 + crnd.nextDouble() * 0.6;
        double cay = 64.0; // feet
        double cvy = 0.0; // vertical speed of the next move
        double cfall = 0.0; // fall distance
        boolean cground = true;
        long cNextJump = 1 + crnd.nextInt(6);
        long critClickAt = -1;
        int critReady = 0; // ticks in a row in which the aura could hit (critical, charged, on the target)
        int critDelay = 0; // this jump's delay (jitter)
        final boolean[] clientShield = {false};
        final List<Integer> markerInbox = new ArrayList<>();
        boolean shieldUp = false;
        long shieldNext = 40;
        long shieldDown = 0;
        if (kit != null) {
            // a native 1.21.11 client: the order inside the tick is judged (autoweapon C)
            data.setClientProtocol(774);
            data.getContext().hotbarAxes = 0b10;
            data.getTickTape().onSlotChange(0);
        }

        // ---- LiquidBounce (0.12): the SENT rotation is handled by the
        // RotationManager; the real view (viewYaw/viewPitch) stays the mouse
        // of the simulated human. The quantum is the client's ((float) f * 0.15f).
        final boolean lb = profile.name().startsWith("LB_");
        // ---- LiquidBounce's Aimbot module (the real view, Requires Click, Linear) ----
        final boolean aimbot = profile.name().startsWith("AIMBOT_");
        final double abLo = profile == Profile.AIMBOT_LINEAR60 ? 30.0 : profile == Profile.AIMBOT_LINEAR20 ? 10.0 : 180.0;
        final double abHi = profile == Profile.AIMBOT_LINEAR60 ? 60.0 : profile == Profile.AIMBOT_LINEAR20 ? 20.0 : 180.0;
        // share of the stretches in which the hand rests and lets the click aim: low, as in the live recordings
        // (about 7 one-tick turns from a still view per 1000 ticks of fight), so the bench is not easier than them
        final double abLazy = aimbot ? 0.05 + rnd.nextDouble() * 0.25 : 0;
        // the player still looks at the target: the click waits until the crosshair is this close to the hitbox
        // (degrees of yaw), the module does the rest...
        final double abSloppy = aimbot ? 3.0 + rnd.nextDouble() * 9.0 : 0;
        // ...except the clicks made without looking (this share of them)
        final double abBlind = aimbot ? 0.05 + rnd.nextDouble() * 0.25 : 0;
        long abRolledFor = -1;
        boolean abBlindNow = false;
        boolean abResting = true;
        int abStretch = 0;
        int abHeld = 0;
        long abClickAt = -1;
        boolean abMissed = false;
        boolean abPress = false;
        final double lbQ = (float) mouseF * 0.15F;
        float lbYaw = 0f;
        float lbPitch = 0f;
        float lbPrevYaw = 0f;
        float lbPrevPitch = 0f;
        double lbTargetYaw = 0.0;
        double lbTargetPitch = 0.0;
        boolean lbActive = false;
        int lbSinceRequest = 99;

        // ---- server ----
        double ax = 0.0;
        double az = 0.0;
        double ay = 64.0;
        double angle0 = rnd.nextDouble() * Math.PI * 2;
        double r0 = DIST0[0] + rnd.nextDouble() * (DIST0[1] - DIST0[0]);
        double tx = ax - Math.sin(angle0) * r0;
        double tz = az + Math.cos(angle0) * r0;
        double ty = 64.0;
        double vLat = 0.2 * VSCALE;
        double vLatWant = 0.2 * VSCALE;
        int dirTicks = 6;
        double rWant = r0;
        int jump = -1;
        long serverTick = 0;
        long emitTick = 0;
        long pingSeq = 0;
        double sentX = tx;
        double sentY = ty;
        double sentZ = tz;
        double[] serverSeesA = {ax, ay, az};

        ArrayDeque<Packet> down = new ArrayDeque<>();
        ArrayDeque<Packet> up = new ArrayDeque<>();
        long[] lastDown = {0L};
        long[] lastUp = {0L};

        // ---- client ----
        final double[] disp = {tx, ty, tz};
        final double[] lerpT = {tx, ty, tz};
        final int[] steps = {0};
        final double[] base = {tx, ty, tz};
        final List<Long> pongs = new ArrayList<>();
        long nextClientTick = now + 7 + rnd.nextInt(40);
        long nextServerTick = now;
        // the target moves on the nominal clock (a player moves at its own client's pace also when the
        // server is overloaded), the server sends PING and positions when its tick really runs
        long nextMotion = now;
        long idealTick = now;
        long trackerDue = -1L;
        long nextStall = now + stallEveryMs;
        long end = now + seconds * 1000L;
        double cax = ax;
        double caz = az;
        double strafeV = 0.0;
        int strafeTicks = 0;

        float yaw = (float) (Math.toDegrees(Math.atan2(-(tx - ax), tz - az)) + rnd.nextGaussian() * 8);
        // arbitrary starting pitch (a round value like 12.0 would make
        // the following rotations look "two-decimal" to the rounding check)
        float pitch = (float) (6 + rnd.nextDouble() * 10);
        float viewYaw = yaw;
        float viewPitch = pitch;
        double[] histBeta = new double[64];
        double[][] histTarget = new double[64][3];
        double[] histPitch = new double[64];
        float[] histYaw = new float[64];
        long clientTickNo = 0;
        long lastClickTick = -100;
        long scheduledClick = -1;
        long lastFlickTick = -100_000;
        long flickFor = -1;
        long flickCounts = 0;
        long flickPitchCounts = 0;
        float lastSentYaw = yaw;
        float lastSentPitch = pitch;
        float[] sentTurns = new float[64];
        int studyN = seconds * 20 + 64;
        float[] studySent = FLICK_STUDY ? new float[studyN] : null;
        double[] studyBearing = FLICK_STUDY ? new double[studyN] : null;
        boolean[] studyHit = FLICK_STUDY ? new boolean[studyN] : null;
        long flickTraceFrom = -1;
        long flickTraceHit = -1;
        int glanceTick = -1;
        int glanceBackTick = -1;
        double glanceBackMs = 0.0;
        double glancePhaseMs = 0.0;
        int glanceTurn = 0;
        int glanceHold = 0;
        long glanceCounts = 0;
        boolean silentBack = false;

        Bersaglio.spawn(data.getEntityView(), TARGET_ID, tx, ty, tz, pingSeq);
        final double sx = tx;
        final double sy = ty;
        final double sz = tz;
        enqueue(down, lastDown, now + latencyMs, () -> {
            disp[0] = sx; disp[1] = sy; disp[2] = sz;
            lerpT[0] = sx; lerpT[1] = sy; lerpT[2] = sz;
            base[0] = sx; base[1] = sy; base[2] = sz;
            steps[0] = 0;
        });
        enqueue(up, lastUp, now + 5 + latencyMs, () -> {
            data.handleMovement(64.0, 0.0, 0.0, true);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET_ID));
            data.handleAttack(TARGET_ID);
            data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
        });

        while (now < end) {
            long next = Math.min(Math.min(nextServerTick, nextMotion), nextClientTick);
            if (trackerDue >= 0L) {
                next = Math.min(next, trackerDue);
            }
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().arrival);
            }
            now = next;
            // the load bench's turn (no-op without it): the packets that arrive now
            LoadGate.at(now, LoadGate.PACKET);
            Clock.set(now);
            while (!up.isEmpty() && up.peekFirst().arrival <= now) {
                up.pollFirst().action.run();
            }

            if (now == nextMotion) {
                LoadGate.at(now, LoadGate.SIM);
                serverTick++;
                nextMotion += tickMs;
                double rx = tx - serverSeesA[0];
                double rz = tz - serverSeesA[2];
                double r = Math.max(0.3, Math.hypot(rx, rz));
                double lx = -rz / r;
                double lz = rx / r;
                if (straight) {
                    vLatWant = 0.0;
                } else if (mirror && strafer && serverTick > 10) {
                    // the opponent turns in the same direction as the player
                    // (circle strafe), reacting with 150-300 ms of delay
                    double seenStrafe = strafeHist[(int) ((serverTick - mirrorDelay) & 63)];
                    // not while it stands still (aura.stops): signum(0) would restart it on the next tick
                    if (seenStrafe != 0.0 && vLatWant != 0.0 && Math.signum(seenStrafe) != Math.signum(vLatWant)) {
                        vLatWant = Math.signum(seenStrafe) * ((0.10 + rnd.nextDouble() * 0.18) * VSCALE);
                        dirTicks = 8 + rnd.nextInt(10);
                    }
                }
                if (straight) {
                    // no change of direction (it keeps walking at the player)
                } else if (--dirTicks <= 0 && STOPS > 0.0 && rnd.nextDouble() < STOPS) {
                    // aura.stops: the opponent stands still for a while (it slows down as vanilla does)
                    vLatWant = 0.0;
                    dirTicks = 10 + rnd.nextInt(31);
                } else if (dirTicks <= 0) {
                    double speed = (0.10 + rnd.nextDouble() * 0.18) * VSCALE;
                    boolean flip = rhythmic || rnd.nextDouble() < 0.7;
                    // after a stop (aura.stops) it sets off to either side; otherwise vLatWant is never 0 and no
                    // extra random number is drawn
                    double sign = Math.signum(vLatWant) != 0 ? Math.signum(vLatWant) : rnd.nextBoolean() ? 1 : -1;
                    vLatWant = (flip ? -sign : sign) * speed;
                    dirTicks = rhythmic ? rhythm + rnd.nextInt(3) - 1 : 3 + rnd.nextInt(18);
                    if (rnd.nextDouble() < 0.15) {
                        rWant = DISTW[0] + rnd.nextDouble() * (DISTW[1] - DISTW[0]);
                    }
                }
                // vanilla movement acceleration: the speed reaches the
                // new value in 3-4 ticks (ground friction), not all at once
                vLat += (vLatWant - vLat) * 0.45;
                double vRad = 0.08 * (rWant - r);
                tx += lx * vLat + rx / r * vRad;
                tz += lz * vLat + rz / r * vRad;
                if (kb[0] > 0) {
                    // hit arrived at the server: push away from the player
                    kb[0] = 0;
                    kb[1] = rx / r * 0.4;
                    kb[3] = rz / r * 0.4;
                    kb[2] = 0.36;
                    jump = -1;
                }
                if (kb[1] != 0 || kb[2] != 0 || kb[3] != 0) {
                    tx += kb[1];
                    tz += kb[3];
                    ty += kb[2];
                    kb[1] *= 0.6;
                    kb[3] *= 0.6;
                    kb[2] = (kb[2] - 0.08) * 0.98;
                    if (ty <= 64.0) {
                        ty = 64.0;
                        kb[2] = 0;
                    }
                    if (Math.abs(kb[1]) + Math.abs(kb[3]) < 0.003 && kb[2] == 0) {
                        kb[1] = 0;
                        kb[3] = 0;
                    }
                }
                if (jump < 0 && rnd.nextDouble() < 0.02) {
                    jump = 0;
                }
                if (jump >= 0 && kb[2] == 0) {
                    double ph = jump / 12.0;
                    ty = 64.0 + 1.25 * Math.sin(Math.PI * Math.min(1, ph));
                    if (++jump > 12) {
                        jump = -1;
                        ty = 64.0;
                    }
                }
            }

            if (now == nextServerTick) {
                LoadGate.at(now, LoadGate.MAIN);
                emitTick++;
                if (!Bersaglio.MOB) {
                    // the server's player sampler: the target's bounding box (standing) every tick
                    dev.prisma.ac.data.ClientEntityView.noteDimensions(TARGET_ID, 0.6, 1.8, now);
                }
                final long seq = ++pingSeq;
                enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> pongs.add(seq));
                long cost = workMs;
                if (stallEveryMs > 0 && now >= nextStall) {
                    cost += stallMs;
                    nextStall = now + stallEveryMs;
                }
                // behind schedule the server does not sleep: the next tick starts as soon as this one ends, until it
                // has caught up (vanilla gives up beyond 2 seconds)
                idealTick += tickMs;
                if (now - idealTick > 2000L) {
                    idealTick = now;
                }
                nextServerTick = Math.max(idealTick, now + Math.max(cost, idealTick <= now ? 1L : 0L));
                trackerDue = now + Math.max(0L, Math.min((long) (trackerAt * cost), nextServerTick - now - 1L));
            }

            if (now == trackerDue) {
                // the entity tracker's packets (the view of the target), updateTarget every 10 ticks
                LoadGate.at(now, LoadGate.PACKET);
                trackerDue = -1L;
                if (emitTick % 60 == 0) {
                    final double px = tx;
                    final double py = ty;
                    final double pz = tz;
                    sentX = tx;
                    sentY = ty;
                    sentZ = tz;
                    data.getEntityView().onAbsolute(TARGET_ID, px, py, pz, pingSeq, false);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] = px; base[1] = py; base[2] = pz;
                        lerpT[0] = px; lerpT[1] = py; lerpT[2] = pz;
                        steps[0] = 3;
                    });
                } else if (emitTick % 2 == 0) {
                    final double dx = Math.round((tx - sentX) * 4096.0) / 4096.0;
                    final double dy = Math.round((ty - sentY) * 4096.0) / 4096.0;
                    final double dz = Math.round((tz - sentZ) * 4096.0) / 4096.0;
                    sentX += dx;
                    sentY += dy;
                    sentZ += dz;
                    data.getEntityView().onRelativeMove(TARGET_ID, dx, dy, dz, pingSeq);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] += dx; base[1] += dy; base[2] += dz;
                        lerpT[0] = base[0]; lerpT[1] = base[1]; lerpT[2] = base[2];
                        steps[0] = 3;
                    });
                }
                // main thread task (every 10 ticks): target direction
                if (emitTick % 10 == 0 && data.isInCombat(1000L)) {
                    double ex = serverSeesA[0];
                    double ez = serverSeesA[2];
                    double dx = tx - ex;
                    double dy = (ty + 0.9) - (serverSeesA[1] + EYE);
                    double dz = tz - ez;
                    data.updateTarget((float) Math.toDegrees(Math.atan2(-dx, dz)),
                            (float) Math.toDegrees(Math.atan2(-dy, Math.hypot(dx, dz))), 150L);
                }
                if (kit != null) {
                    // the entity data with the shield up, then the marked PING behind it (ShieldWatch)
                    if (!shieldUp && emitTick >= shieldNext) {
                        shieldUp = true;
                        shieldDown = emitTick + 10 + wrnd.nextInt(31);
                        final int marker = data.getTransactions().createMarkerForTest();
                        data.getTransactions().onPingSent(marker);
                        data.getAutoWeaponCheck().onShieldShown(TARGET_ID, marker);
                        kit.onServerRaise(clientTickNo);
                        enqueue(down, lastDown, now + latencyMs + wrnd.nextInt(jitterMs + 1), () -> {
                            clientShield[0] = true;
                            markerInbox.add(marker);
                        });
                    } else if (shieldUp && emitTick >= shieldDown) {
                        shieldUp = false;
                        shieldNext = emitTick + 20 + wrnd.nextInt(61);
                        data.getAutoWeaponCheck().onShieldLowered(TARGET_ID);
                        enqueue(down, lastDown, now + latencyMs + wrnd.nextInt(jitterMs + 1), () -> clientShield[0] = false);
                    }
                }
            }

            if (now == nextClientTick) {
                LoadGate.at(now, LoadGate.SIM);
                clientTickNo++;
                while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                    down.pollFirst().action.run();
                }
                List<Long> acks = new ArrayList<>(pongs);
                pongs.clear();
                final List<Integer> markerAcks = new ArrayList<>(markerInbox);
                markerInbox.clear();

                // LiquidBounce computes the aim at tick start, from the position
                // of the last movement sent (before this tick's strafe)
                final double lbEyeX = cax;
                final double lbEyeZ = caz;
                // vanilla handles the keys before the player's tick: the click of this tick sees the state
                // after the last movement, its eye height and whether it is a critical (in the air, falling)
                final double eyeBaseY = cay;
                final boolean critState = !cground && cfall > 0.0;
                // the human crit profiles move toward the target as seen d ticks ago, the delay of their
                // aim: they see it as late with the keys as with the mouse
                double steerX = disp[0];
                double steerZ = disp[2];
                if (crit && profile.human && clientTickNo > delay + 3) {
                    double[] seenPos = histTarget[(int) ((clientTickNo - delay) & 63)];
                    steerX = seenPos[0];
                    steerZ = seenPos[1];
                }
                // player movement (strafe around the target)
                if (strafer) {
                    if (--strafeTicks <= 0) {
                        strafeV = (rnd.nextBoolean() ? 1 : -1) * (0.15 + rnd.nextDouble() * 0.1) * VSCALE;
                        strafeTicks = 4 + rnd.nextInt(14);
                    }
                    double rx = steerX - cax;
                    double rz = steerZ - caz;
                    double r = Math.max(0.3, Math.hypot(rx, rz));
                    cax += -rz / r * strafeV;
                    caz += rx / r * strafeV;
                }
                strafeHist[(int) (clientTickNo & 63)] = strafer ? strafeV : 0.0;
                if (crit) {
                    // the crit profiles chase the target, as a player jumping at it does: the knockback of
                    // every hit would keep it out of reach for a few jumps. A step toward critKeep blocks from it, at
                    // most 0.28 blocks, and at most 0.3 together with the strafe
                    double fx = steerX - cax;
                    double fz = steerZ - caz;
                    double fr = Math.max(0.3, Math.hypot(fx, fz));
                    double side = strafer ? Math.abs(strafeV) : 0.0;
                    double chase = Math.min(Math.min(0.28, Math.sqrt(Math.max(0.0, 0.09 - side * side))),
                            0.5 * (fr - critKeep));
                    if (chase > 0.0) {
                        cax += fx / fr * chase;
                        caz += fz / fr * chase;
                    }
                    // this tick's vertical move (LivingEntity.travel): the jump sets 0.42, then the move,
                    // then gravity (vy - 0.08) * 0.98F; the fall distance grows while falling, the landing resets it
                    boolean critJump = cground && (!profile.human || critBhop || clientTickNo >= cNextJump);
                    if (critJump) {
                        result.jumps++;
                        cvy = 0.42;
                        critDelay = crnd.nextDouble() < critLate ? 1 : 0;
                        if (profile.human && critCps == 0.0) {
                            double drawn = critMu + critSigma * crnd.nextGaussian();
                            critClickAt = clientTickNo + Math.max(1L, critBhop ? Math.round(drawn) : (long) Math.ceil(drawn));
                        }
                    }
                    if (critJump || !cground) {
                        double ny = cay + cvy;
                        if (ny <= 64.0) {
                            ny = 64.0;
                            cground = true;
                            cvy = 0.0;
                            cfall = 0.0;
                            cNextJump = clientTickNo + 1 + crnd.nextInt(6);
                        } else {
                            if (cvy < 0.0) {
                                cfall -= cvy;
                            }
                            cground = false;
                            cvy = (cvy - 0.08) * (double) 0.98F;
                        }
                        cay = ny;
                    }
                }

                // interpolation step BEFORE the aim ("post-step" aura)
                double[] shown = disp.clone();
                if (profile == Profile.AURA_POSTSTEP && steps[0] > 0) {
                    shown[0] += (lerpT[0] - shown[0]) / steps[0];
                    shown[1] += (lerpT[1] - shown[1]) / steps[0];
                    shown[2] += (lerpT[2] - shown[2]) / steps[0];
                }
                // the crit profiles aim and click from the position of the last movement (vanilla handles the
                // keys before the player's tick, so this tick's strafe comes after the hit)
                double dxT = shown[0] - (crit ? lbEyeX : cax);
                double dzT = shown[2] - (crit ? lbEyeZ : caz);
                double distT = Math.hypot(dxT, dzT);
                double beta = Math.toDegrees(Math.atan2(-dxT, dzT));
                double pitchTo = Math.toDegrees(Math.atan2(-((shown[1] + offHeight) - (eyeBaseY + EYE)), distT));
                int slot = (int) (clientTickNo & 63);
                histBeta[slot] = beta;
                histTarget[slot][0] = shown[0];
                histTarget[slot][1] = shown[2];
                histTarget[slot][2] = shown[1];
                histPitch[slot] = pitchTo;
                histYaw[slot] = viewYaw;

                double dYaw = 0;
                double dPitch = 0;
                boolean humanAim = profile.human || profile == Profile.ASSIST || profile == Profile.AURA_SILENT
                        || profile == Profile.HITFLICK || lb || aimbot || laAssist != null || kit != null;
                if (motor != null) {
                    // at the tick start, from the eye of the last movement: the target one tick ahead (its
                    // last step, at most 0.29 blocks across and 0.43 up or down), at half its height on level ground;
                    // while the cheater moves, +-0.0375 blocks of noise on each axis, a still point otherwise
                    double motorEyeY = eyeBaseY + EYE;
                    boolean have = !Double.isNaN(motorPrev[0]);
                    double mvx = have ? shown[0] - motorPrev[0] : 0.0;
                    double mvy = have ? shown[1] - motorPrev[1] : 0.0;
                    double mvz = have ? shown[2] - motorPrev[2] : 0.0;
                    double across = Math.hypot(mvx, mvz);
                    if (across > 0.29) {
                        mvx *= 0.29 / across;
                        mvz *= 0.29 / across;
                    }
                    mvy = Math.max(-0.43, Math.min(0.43, mvy));
                    if (wind) {
                        // the default prediction, half a tick ahead (chosen: after the caps)
                        mvx *= 0.5;
                        mvy *= 0.5;
                        mvz *= 0.5;
                    }
                    double px = shown[0] + mvx;
                    double py = shown[1] + mvy + 0.9;
                    double pz = shown[2] + mvz;
                    boolean selfMoving = !Double.isNaN(motorEye[0])
                            && Math.hypot(lbEyeX - motorEye[0], lbEyeZ - motorEye[1]) > 1.0e-4;
                    if (selfMoving) {
                        px += (mrnd.nextDouble() - 0.5) * 0.075;
                        py += (mrnd.nextDouble() - 0.5) * 0.075;
                        pz += (mrnd.nextDouble() - 0.5) * 0.075;
                    }
                    double flatAim = Math.max(0.1, Math.hypot(px - lbEyeX, pz - lbEyeZ));
                    double flatCentre = Math.max(0.1, Math.hypot(shown[0] - lbEyeX, shown[2] - lbEyeZ));
                    double motorAimYaw = Math.toDegrees(Math.atan2(-(px - lbEyeX), pz - lbEyeZ));
                    double motorAimPitch = Math.toDegrees(Math.atan2(-(py - motorEyeY), flatAim));
                    if (MOTOR_BOX) {
                        double halfYaw = 0.6 * Math.toDegrees(Math.atan2(0.3, flatAim));
                        double halfPitch = 0.6 * 0.5 * (Math.toDegrees(Math.atan2(-(py - 0.9 - motorEyeY), flatAim))
                                - Math.toDegrees(Math.atan2(-(py + 0.9 - motorEyeY), flatAim)));
                        double motorOff = Math.IEEEremainder(viewYaw - motorAimYaw, 360.0);
                        motorAimYaw += Math.max(-halfYaw, Math.min(halfYaw, motorOff));
                        motorAimPitch += Math.max(-halfPitch, Math.min(halfPitch, viewPitch - motorAimPitch));
                    }
                    long[] c = motor.step(viewYaw, viewPitch, motorAimYaw, motorAimPitch,
                            Math.toDegrees(Math.atan2(-(shown[0] - lbEyeX), shown[2] - lbEyeZ)),
                            Math.toDegrees(Math.atan2(-((shown[1] + 0.9) - motorEyeY), flatCentre)),
                            Math.toDegrees(2.0 * Math.atan2(0.3, flatCentre)),
                            Math.toDegrees(2.0 * Math.atan2(0.9, flatCentre)), quantum);
                    viewYaw += mouseTurn(c[0], mouseF);
                    viewPitch = clampPitch(viewPitch + mouseTurn(c[1], mouseF));
                    motorPrev[0] = shown[0];
                    motorPrev[1] = shown[1];
                    motorPrev[2] = shown[2];
                    motorEye[0] = lbEyeX;
                    motorEye[1] = lbEyeZ;
                } else if (humanAim) {
                    int seen = (int) ((clientTickNo - delay) & 63);
                    int seenOld = (int) ((clientTickNo - delay - 3) & 63);
                    double seenBeta = clientTickNo > delay + 3 ? histBeta[seen] : beta;
                    // the hand knows where the player is going: the shift
                    // of the direction caused by its OWN movement is compensated
                    // immediately (target seen d ticks ago, but from where I am now)
                    if (clientTickNo > delay + 3) {
                        double[] seenPos = histTarget[seen];
                        // the crit profiles click from the position of the last movement: from there
                        double selfX = crit ? lbEyeX : cax;
                        double selfZ = crit ? lbEyeZ : caz;
                        seenBeta = Math.toDegrees(Math.atan2(-(seenPos[0] - selfX), seenPos[1] - selfZ));
                    }
                    double seenOldBeta = clientTickNo > delay + 3 ? histBeta[seenOld] : beta;
                    double seenPitch = clientTickNo > delay + 3 ? histPitch[seen] : pitchTo;
                    // the crit profiles see their own jump and steps as well: the target seen d ticks
                    // ago, from this tick's eye, in yaw and pitch (the older sight from here too, so the speed is
                    // the target's and not its own steps'). Only through the error, with the hand's gain: a turn
                    // that followed its own movement in full at once (the pitch its rise or fall asks, the yaw its
                    // step asks, added every tick) moved in step with it. With the space bar held the hit, and so
                    // the target's knockback, falls on the same tick of every jump and reaction saw a response
                    // within a tick; a strafe that changes side turned a still view into a one-tick turn onto the
                    // box (stillsnap)
                    if (crit && clientTickNo > delay + 3) {
                        double[] seenPos = histTarget[seen];
                        double[] oldPos = histTarget[seenOld];
                        seenPitch = Math.toDegrees(Math.atan2(-((seenPos[2] + offHeight) - (eyeBaseY + EYE)),
                                Math.hypot(seenPos[0] - lbEyeX, seenPos[1] - lbEyeZ)));
                        seenOldBeta = Math.toDegrees(Math.atan2(-(oldPos[0] - lbEyeX), oldPos[1] - lbEyeZ));
                    }
                    double vel = wrap(seenBeta - seenOldBeta) / 3.0;
                    double want = seenBeta;
                    // at two or three blocks a strafing target crosses its own width in a few ticks, and a
                    // hand that only followed where it was seen would miss most of its clicks: the crit profiles
                    // pursue it ahead by their reaction delay, as a player fighting in reach does
                    if (predict || crit) {
                        want += vel * delay;
                    }
                    if (lookAway > 0) {
                        lookAway--;
                        want += awayYaw;
                    } else if (rnd.nextDouble() < 0.008) {
                        lookAway = 6 + rnd.nextInt(12);
                        awayYaw = rnd.nextGaussian() * 35;
                    }
                    double e = wrap(want - viewYaw);
                    double ep = seenPitch - viewPitch;
                    double burst = 1 + 0.3 * Math.sin(2 * Math.PI * burstHz * clientTickNo / 20.0 + burstPhase);
                    arY = arY * 0.7 + rnd.nextGaussian() * 0.3;
                    arP = arP * 0.7 + rnd.nextGaussian() * 0.3;
                    dYaw = (kp * e + kv * vel) * burst * (1 + noiseRel * arY) + rnd.nextGaussian() * tremor;
                    dPitch = kp * 0.8 * ep * (1 + noiseRel * arP) + rnd.nextGaussian() * tremor * 0.6;
                    if (Math.abs(e) > 25 && rnd.nextDouble() < 0.5) {
                        dYaw = e * (1.03 + rnd.nextGaussian() * 0.08) / (2 + rnd.nextInt(3));
                    }
                    if (profile == Profile.HUMAN_ST_PAD) {
                        dYaw = Math.max(-3.0, Math.min(3.0, kp * e + kv * vel));
                        dPitch = Math.max(-2.0, Math.min(2.0, kp * 0.8 * ep));
                    }
                    if (profile == Profile.HUMAN_LOOSE_PITCH) {
                        double v = pA1 * pV1 + pA2 * pV2 + pGain * ep
                                + prnd.nextGaussian() * pSigma * (1.0 + 0.1 * Math.abs(dYaw));
                        pV2 = pV1;
                        pV1 = v;
                        dPitch = v;
                    }
                    if (profile == Profile.ASSIST) {
                        dYaw += wrap(beta - viewYaw) * assist;
                        dPitch += (pitchTo - viewPitch) * assist;
                    }
                    if (aimbot) {
                        // the hand rests for a stretch (the click aims) and aims by itself for the next one; it
                        // wakes up when the target is about to leave the screen
                        if (--abStretch <= 0) {
                            abResting = rnd.nextDouble() < abLazy;
                            abStretch = abResting ? 6 + rnd.nextInt(20) : 10 + rnd.nextInt(40);
                        }
                        if (abResting && Math.abs(wrap(beta - viewYaw)) > 50) {
                            abResting = false;
                            abStretch = 6 + rnd.nextInt(10);
                        }
                        if (abResting) {
                            dYaw = 0;
                            dPitch = 0;
                        }
                    }
                    double cy = dYaw / quantum + carryY;
                    double cp = dPitch / quantum + carryP;
                    long ny = Math.round(cy);
                    long np = Math.round(cp);
                    carryY = cy - ny;
                    carryP = cp - np;
                    if (laAssist != null) {
                        // the assist sees the target as drawn this tick, one tick ahead (Predict), at the height it
                        // drew for this engagement; range to the hitbox, cone from the box's largest side
                        double lead = clientTickNo > 1 ? wrap(beta - histBeta[(int) ((clientTickNo - 1) & 63)]) : 0.0;
                        double laPitch = Math.toDegrees(Math.atan2(-((shown[1] + laAssist.aimHeight()) - (64.0 + EYE)), distT));
                        double centrePitch = Math.toDegrees(Math.atan2(-((shown[1] + 0.9) - (64.0 + EYE)), distT));
                        double entityAngle = Math.hypot(wrap(beta - viewYaw), centrePitch - viewPitch);
                        double cone = Math.toDegrees(Math.atan(0.9 / Math.max(0.3, distT)));
                        long[] la = laAssist.step(ny, np, wrap(beta + lead - viewYaw), laPitch - viewPitch,
                                entityAngle, cone, Math.max(0.0, distT - 0.3), quantum);
                        ny = la[0];
                        np = la[1];
                    }
                    float newYaw = viewYaw;
                    float newPitch = viewPitch;
                    int frameCount = Math.max(1, frames + rnd.nextInt(3) - 1);
                    long[] fy = split(ny, frameCount, rnd);
                    long[] fp = split(np, frameCount, rnd);
                    boolean pad = profile == Profile.HUMAN_ST_PAD;
                    if (pad) {
                        // a gamepad (Controlify, MidnightControls) turns the view in every frame by the
                        // stick value times the speed and the frame time, not by whole mouse counts: no quantum. The
                        // hand sets the stick once per tick; the thumb's tremor and the dead zone act per frame. The
                        // counts above are still drawn, so the hand's random sequence is unchanged
                        double stickX = Math.max(-1.0, Math.min(1.0, dYaw / 3.0));
                        double stickY = Math.max(-1.0, Math.min(1.0, dPitch / 2.0));
                        double padNow = padLagMs;
                        while (padNow < 50.0) {
                            double padDt = padFrameMs * (0.85 + padRnd.nextDouble() * 0.3);
                            padNow += padDt;
                            padPhaseX += 2.0 * Math.PI * padTremorHz * padDt / 1000.0;
                            padPhaseY += 2.0 * Math.PI * padTremorHz * padDt / 1000.0;
                            double thumbX = Math.max(-1.0, Math.min(1.0, stickX + padTremor * Math.sin(padPhaseX)));
                            double thumbY = Math.max(-1.0, Math.min(1.0, stickY + padTremor * Math.sin(padPhaseY)));
                            double thumbR = Math.hypot(thumbX, thumbY);
                            double scale = thumbR <= padDead ? 0.0 : (thumbR - padDead) / ((1.0 - padDead) * thumbR);
                            double outX = Math.max(-1.0, Math.min(1.0, thumbX * scale));
                            double outY = Math.max(-1.0, Math.min(1.0, thumbY * scale));
                            newYaw += (float) (outX * 3.0 * padDt / 50.0);
                            newPitch += (float) (outY * 2.0 * padDt / 50.0);
                            newPitch = Math.max(-90.0F, Math.min(90.0F, newPitch));
                        }
                        padLagMs = padNow - 50.0;
                    }
                    for (int f = 0; f < frameCount && !pad; f++) {
                        if (fy[f] == 0 && fp[f] == 0) {
                            continue;
                        }
                        newYaw += (float) (fy[f] * mouseF) * 0.15F;
                        newPitch += (float) (fp[f] * mouseF) * 0.15F;
                        newPitch = Math.max(-90.0F, Math.min(90.0F, newPitch));
                    }
                    viewYaw = newYaw;
                    viewPitch = newPitch;
                } else {
                    if (clientTickNo % 10 == 0) {
                        double half = Math.toDegrees(Math.atan2(0.3, Math.max(0.5, distT)));
                        offYaw = rnd.nextGaussian() * half * 0.4;
                    }
                    double useBeta = beta;
                    double usePitch = pitchTo;
                    if (profile == Profile.AURA_DELAY3 && clientTickNo > 4) {
                        useBeta = histBeta[(int) ((clientTickNo - 3) & 63)];
                        usePitch = histPitch[(int) ((clientTickNo - 3) & 63)];
                    }
                    double e = wrap(useBeta + offYaw - viewYaw);
                    double ep = usePitch - viewPitch;
                    switch (profile) {
                        case AURA_CONSTANT:
                        case AURA_CONSTANT_GCD: {
                            double dist = Math.hypot(e, ep);
                            double step = Math.min(dist, cap + rnd.nextGaussian() * 0.2);
                            dYaw = dist < 1e-9 ? 0 : e / dist * step;
                            dPitch = dist < 1e-9 ? 0 : ep / dist * step;
                            break;
                        }
                        case AURA_LERP:
                        case AURA_LERP_GCD:
                            dYaw = e * lerp;
                            dPitch = ep * lerp;
                            break;
                        case AURA_RANDOM:
                        case AURA_RANDOM_GCD: {
                            double s = 0.15 + rnd.nextDouble() * 0.55;
                            dYaw = e * s + rnd.nextGaussian() * 0.3;
                            dPitch = ep * s + rnd.nextGaussian() * 0.2;
                            break;
                        }
                        case AURA_GUARDED: {
                            double dist = Math.hypot(e, ep);
                            double s = dist < 0.4 ? 0.0 : lerp * (0.85 + rnd.nextDouble() * 0.3);
                            dYaw = e * s;
                            dPitch = ep * s;
                            break;
                        }
                        default: // LOCK, LOCK_GCD, POSTSTEP, DELAY3
                            dYaw = e;
                            dPitch = ep;
                            break;
                    }
                    if (profile.name().endsWith("_GCD")) {
                        dYaw = Math.round(dYaw / quantum) * quantum;
                        dPitch = Math.round(dPitch / quantum) * quantum;
                    }
                    if (profile == Profile.AURA_GUARDED) {
                        long gy = Math.round(dYaw / quantum);
                        long gp = Math.round(dPitch / quantum);
                        if (gy == guardY1 && gp == guardP1 && gy == guardY2 && gp == guardP2) {
                            guardFlip = !guardFlip;
                            long s = guardFlip ? 1 : -1;
                            boolean rest = gy == 0 && gp == 0;
                            if (rest && guardFlip) {
                                gy += s;
                            } else if (rest) {
                                gp += s;
                            } else if (Math.abs(gy) >= Math.abs(gp)) {
                                gy += s;
                            } else {
                                gp += s;
                            }
                        }
                        guardY2 = guardY1;
                        guardP2 = guardP1;
                        guardY1 = gy;
                        guardP1 = gp;
                        dYaw = gy * quantum;
                        dPitch = gp * quantum;
                    }
                    viewYaw = (float) (viewYaw + dYaw);
                    viewPitch = (float) Math.max(-90, Math.min(90, viewPitch + dPitch));
                }

                // click
                double eyeY = eyeBaseY + EYE;
                double[] box = {shown[0] - 0.3, shown[1], shown[2] - 0.3, shown[0] + 0.3, shown[1] + 1.8, shown[2] + 0.3};
                boolean charged = clientTickNo - lastClickTick >= 13;
                abPress = false;
                if (aimbot) {
                    // the click: weapon charged and target close, wherever the crosshair is; after a miss, again
                    // 2-4 ticks later. The key stays down 1-2 ticks.
                    if (abClickAt < 0 && distT - 0.3 < 4.0 && (charged || abMissed && clientTickNo - lastClickTick >= 2)) {
                        if (abRolledFor != lastClickTick) {
                            abRolledFor = lastClickTick;
                            abBlindNow = rnd.nextDouble() < abBlind;
                        }
                        double off = Math.abs(wrap(beta - viewYaw)) - Math.toDegrees(Math.atan2(0.3, Math.max(0.3, distT)));
                        if (abBlindNow || off <= abSloppy) {
                            abClickAt = clientTickNo + (abMissed ? rnd.nextInt(3) : rnd.nextInt(4));
                        }
                    }
                    if (abClickAt >= 0 && abClickAt <= clientTickNo) {
                        abClickAt = -1;
                        abPress = true;
                        abHeld = 1 + rnd.nextInt(2);
                    }
                    if (abHeld > 0) {
                        abHeld--;
                        // the module, at the tick start with the key down: the closest point of the hitbox seen
                        // from the eyes of the last movement sent, a Linear turn of the REAL view on both axes,
                        // in whole mouse counts (GCD fix). The click of this tick picks with the turned view.
                        double[] pt = nearestOnBox(lbEyeX, eyeY, lbEyeZ, box, rnd);
                        double flat = Math.hypot(pt[0] - lbEyeX, pt[2] - lbEyeZ);
                        if (Math.sqrt(flat * flat + (pt[1] - eyeY) * (pt[1] - eyeY)) <= 4.2) {
                            double toYaw = wrap(Math.toDegrees(Math.atan2(-(pt[0] - lbEyeX), pt[2] - lbEyeZ)) - viewYaw);
                            double toPitch = Math.toDegrees(Math.atan2(-(pt[1] - eyeY), flat)) - viewPitch;
                            double hSpeed = abLo + rnd.nextDouble() * (abHi - abLo);
                            double vSpeed = abLo + rnd.nextDouble() * (abHi - abLo);
                            viewYaw += mouseTurn(Math.round(Math.max(-hSpeed, Math.min(hSpeed, toYaw)) / quantum), mouseF);
                            viewPitch = clampPitch(viewPitch
                                    + mouseTurn(Math.round(Math.max(-vSpeed, Math.min(vSpeed, toPitch)) / quantum), mouseF));
                        }
                    }
                }

                // ---- LiquidBounce 0.37/0.40 (RotationManager.update, ModuleKillAura) ----
                // In the previous tick the new rotation is computed (RotationManager at
                // priority 1000 on the GameTickEvent): closest point of the hitbox
                // to the eyes (grid of 128 projected points: +-0.035), smoothing,
                // rounding to the quantum from the last sent one. THEN the killaura
                // (tickHandler, priority 0) hits with THAT rotation, which goes out
                // right after in the movement (verified on the 0.37 bytecode: the
                // first version of the bench made it hit with the one from the previous
                // tick). The request stays alive 5 ticks, then it returns to the view
                // (within 2 degrees: the packet carries the real view directly).
                float[] lbExtra = null;
                float aimYaw = viewYaw;
                float aimPitch = viewPitch;
                if (lb) {
                    // KillAuraRange: aims up to range + 2..3 blocks (scan range),
                    // measured from the hitbox; the hit goes out only within 3 blocks
                    boolean inRange = distT - 0.3 < RANGE + 2.0;
                    double[] pt = nearestOnBox(lbEyeX, eyeY, lbEyeZ, box, rnd);
                    double wantYaw = Math.toDegrees(Math.atan2(-(pt[0] - lbEyeX), pt[2] - lbEyeZ));
                    double wantPitch = Math.toDegrees(Math.atan2(-(pt[1] - eyeY),
                            Math.hypot(pt[0] - lbEyeX, pt[2] - lbEyeZ)));
                    if (profile == Profile.LB_ONTICK) {
                        if (charged) {
                            float mYaw = lbGcd(viewYaw, wantYaw, lbQ, true);
                            float mPitch = lbGcd(viewPitch, wantPitch, lbQ, false);
                            aimYaw = mYaw;
                            aimPitch = mPitch;
                            lbExtra = new float[]{mYaw, mPitch, viewYaw, viewPitch};
                        }
                    } else {
                        // Snap: aims only if the click is possible on the next tick
                        boolean request = inRange && (profile != Profile.LB_SNAP || clientTickNo - lastClickTick >= 12);
                        if (request) {
                            lbSinceRequest = 0;
                            if (!lbActive) {
                                lbActive = true;
                                lbYaw = viewYaw;
                                lbPitch = viewPitch;
                                lbPrevYaw = viewYaw;
                                lbPrevPitch = viewPitch;
                            }
                            lbTargetYaw = wantYaw;
                            lbTargetPitch = wantPitch;
                        } else {
                            lbSinceRequest++;
                        }
                        if (lbActive) {
                            boolean resetting = lbSinceRequest > 5;
                            double tYaw = resetting ? viewYaw : lbTargetYaw;
                            double tPitch = resetting ? viewPitch : lbTargetPitch;
                            float[] step = lbStep(profile, lbYaw, lbPitch, lbPrevYaw, lbPrevPitch, tYaw, tPitch, distT, rnd);
                            float nYaw = lbGcd(lbYaw, step[0], lbQ, true);
                            float nPitch = lbGcd(lbPitch, step[1], lbQ, false);
                            lbPrevYaw = lbYaw;
                            lbPrevPitch = lbPitch;
                            lbYaw = nYaw;
                            lbPitch = nPitch;
                            // the hit uses THIS tick's rotation
                            aimYaw = lbYaw;
                            aimPitch = lbPitch;
                            if (resetting && Math.hypot(wrap(nYaw - viewYaw), nPitch - viewPitch) <= 2.0) {
                                lbActive = false;
                            }
                        }
                    }
                }
                boolean on = lb || crit ? rayHits(lbEyeX, eyeY, lbEyeZ, aimYaw, aimPitch, box)
                        : rayHits(cax, eyeY, caz, aimYaw, aimPitch, box);
                result.ticks++;
                result.onTicks += on ? 1 : 0;
                boolean attack = false;
                boolean swing = false;
                float sendYaw = lb && lbActive ? lbYaw : viewYaw;
                float sendPitch = lb && lbActive ? lbPitch : viewPitch;
                if (profile == Profile.AURA_SILENT) {
                    if (silentBack) {
                        silentBack = false;
                    }
                    if (charged && distT < RANGE) {
                        sendYaw = (float) (viewYaw + wrap(beta - viewYaw));
                        sendPitch = (float) pitchTo;
                        attack = true;
                        silentBack = true;
                    }
                } else if (aimbot) {
                    // a vanilla click: a hit with the crosshair on the box, a miss otherwise
                    if (abPress) {
                        attack = on;
                        swing = !on;
                    }
                } else if (crit && !profile.human) {
                    // the charged hit (12 ticks) held until the critical state, plus this jump's delay
                    // counted from the tick it could hit. A delay counted from the first critical tick alone is
                    // swallowed by the charge after one late hit when the jumps follow each other every 12 ticks
                    boolean ready = clientTickNo - lastClickTick >= 12 && on && critState;
                    critReady = ready ? critReady + 1 : 0;
                    attack = ready && critReady - 1 >= critDelay;
                } else if (crit) {
                    // one click per jump at the drawn tick, or 6-12 CPS of spam; off the box, a swing
                    boolean click = critCps > 0.0 ? crnd.nextDouble() < critCps / 20.0 : clientTickNo == critClickAt;
                    if (click) {
                        attack = on;
                        swing = !on;
                        if (!on) {
                            // why it missed: the box out of reach, the yaw off its half width, else the pitch
                            double nx = Math.max(box[0], Math.min(box[3], lbEyeX));
                            double ny = Math.max(box[1], Math.min(box[4], eyeY));
                            double nz = Math.max(box[2], Math.min(box[5], lbEyeZ));
                            double near = Math.sqrt((nx - lbEyeX) * (nx - lbEyeX) + (ny - eyeY) * (ny - eyeY)
                                    + (nz - lbEyeZ) * (nz - lbEyeZ));
                            double hd = Math.hypot(shown[0] - lbEyeX, shown[2] - lbEyeZ);
                            double yawErr = Math.abs(wrap(aimYaw
                                    - Math.toDegrees(Math.atan2(-(shown[0] - lbEyeX), shown[2] - lbEyeZ))));
                            if (near > RANGE) {
                                result.missWhy[0]++;
                            } else if (yawErr > Math.toDegrees(Math.atan2(0.3, Math.max(0.05, hd - 0.3)))) {
                                result.missWhy[1]++;
                                result.missYawSum += yawErr;
                            } else {
                                result.missWhy[2]++;
                            }
                        }
                    }
                } else if (motor != null) {
                    if (windClicker != null) {
                        // the zero-sum clicker's clicks, out only with the crosshair on the box
                        if (!windStarted[0]) {
                            windClicker.start(clientTickNo);
                            windStarted[0] = true;
                        }
                        attack = windClicker.clicks(clientTickNo) > 0 && on;
                    } else if (on && clientTickNo - lastClickTick >= motorCharge[0]) {
                        // the charge mode, a hit with the crosshair on the box once the charge is between
                        // 90% and 120% of the sword's 12.5 ticks, drawn again after every hit
                        attack = true;
                        motorCharge[0] = (long) Math.ceil(12.5 * (0.9 + mrnd.nextDouble() * 0.3));
                    }
                } else if (!profile.human && profile != Profile.ASSIST && profile != Profile.HITFLICK && laAssist == null
                        && kit == null) {
                    attack = charged && on;
                } else if (profile == Profile.LA_HITSELECT) {
                    // autoclicker 8-12 CPS (at most one click per tick); a vanilla client attacks on every click with
                    // the pick on the entity, charged or not. AttackSync: a click off the entity waits (up to 6
                    // ticks). HitSelect: in the pause after a hit, the attack is dropped and the swing stays.
                    laClicks += (8.0 + rnd.nextDouble() * 4.0) / 20.0;
                    if (laClicks >= 1.0) {
                        if (!on && laHeld < 6 && !LiquidAddonAssist.off("AttackSync")) {
                            // one click waits; the clicks the clicker makes meanwhile are not stacked up for later
                            laHeld++;
                            laClicks = 1.0;
                        } else {
                            laClicks -= 1.0;
                            laHeld = 0;
                            if (on && (clientTickNo >= laPauseUntil || LiquidAddonAssist.off("HitSelect"))) {
                                attack = true; // the pause starts below, if the vanilla pick lets the hit land
                            } else {
                                swing = true;
                            }
                        }
                    }
                } else {
                    if (on && charged && scheduledClick < 0) {
                        scheduledClick = clientTickNo + 2 + rnd.nextInt(4);
                    }
                    if (scheduledClick == clientTickNo && laAssist != null && !on && laHeld < 6
                            && !LiquidAddonAssist.off("AttackSync")) {
                        // AttackSync: the click waits (up to 6 ticks) for the crosshair to be on the entity
                        scheduledClick++;
                        laHeld++;
                    }
                    if (scheduledClick == clientTickNo) {
                        scheduledClick = -1;
                        laHeld = 0;
                        if (on) {
                            attack = true;
                        } else {
                            swing = true;
                        }
                    } else if (charged && !on && rnd.nextDouble() < 0.01) {
                        swing = true;
                    }
                }
                if (attack && anticipate && (profile.human || profile == Profile.ASSIST || profile == Profile.HITFLICK
                        || laAssist != null || kit != null)) {
                    // same tick as the click: aims 1-3 degrees higher and
                    // click shake, in whole mouse steps
                    long lookUp = Math.round(-(1 + rnd.nextDouble() * 2) / quantum);
                    long side = Math.round(rnd.nextGaussian() * 0.4 / quantum);
                    viewPitch = Math.max(-90f, Math.min(90f, viewPitch + (float) (lookUp * mouseF) * 0.15F));
                    viewYaw += (float) (side * mouseF) * 0.15F;
                    sendYaw = viewYaw;
                    sendPitch = viewPitch;
                }
                if (profile == Profile.HUMAN_ST_FLICKBACK) {
                    if (glanceTick < 0 && on && charged && rnd.nextDouble() < 0.03) {
                        glanceTick = 0;
                        glanceTurn = 2 + rnd.nextInt(3);
                        glanceHold = rnd.nextInt(4);
                        glanceCounts = (rnd.nextBoolean() ? 1L : -1L)
                                * Math.round((20.0 + rnd.nextDouble() * 40.0) / (mouseF * 0.15));
                    }
                    if (glanceTick >= 0) {
                        attack = false;
                        swing = false;
                        scheduledClick = -1;
                        if (glanceTick < glanceTurn + glanceHold) {
                            double t = Math.min(1.0, (glanceTick + 1.0) / glanceTurn);
                            sendYaw = viewYaw + mouseTurn(Math.round(glanceCounts * t * t * (3.0 - 2.0 * t)), mouseF);
                            glanceTick++;
                        } else {
                            // back onto the target in ONE tick with a hand's error, and a hit right on it
                            double amp = Math.abs(glanceCounts * mouseF * 0.15);
                            double err = rnd.nextGaussian() * (1.0 + 0.05 * amp);
                            sendYaw = viewYaw + mouseTurn(Math.round(err / (mouseF * 0.15)), mouseF);
                            attack = charged;
                            glanceTick = -1;
                        }
                    }
                }
                if (profile == Profile.HUMAN_ST_GLANCE) {
                    if (glanceTick < 0 && on && charged && rnd.nextDouble() < 0.03) {
                        glanceTick = 0;
                        glanceBackTick = -1;
                        glanceTurn = 2 + rnd.nextInt(3);
                        glanceHold = rnd.nextInt(9);
                        glanceBackMs = 100.0 + rnd.nextDouble() * 60.0;
                        glancePhaseMs = rnd.nextDouble() * 50.0;
                        glanceCounts = (rnd.nextBoolean() ? 1L : -1L)
                                * Math.round((20.0 + rnd.nextDouble() * 40.0) / (mouseF * 0.15));
                    }
                    if (glanceTick >= 0) {
                        attack = false;
                        swing = false;
                        scheduledClick = -1;
                        double share;
                        if (glanceTick < glanceTurn + glanceHold) {
                            double t = Math.min(1.0, (glanceTick + 1.0) / glanceTurn);
                            share = t * t * (3.0 - 2.0 * t);
                        } else {
                            // the way back: minimum jerk over glanceBackMs, started glancePhaseMs into the first tick
                            glanceBackTick++;
                            double u = Math.max(0.0, Math.min(1.0, (50.0 * (glanceBackTick + 1) - glancePhaseMs) / glanceBackMs));
                            share = 1.0 - u * u * u * (10.0 - 15.0 * u + 6.0 * u * u);
                        }
                        glanceTick++;
                        sendYaw = viewYaw + mouseTurn(Math.round(glanceCounts * share), mouseF);
                        boolean back = glanceBackTick >= 0;
                        if (back && rayHits(lbEyeX, eyeY, lbEyeZ, sendYaw, sendPitch, box)) {
                            attack = charged; // the first tick with the crosshair back on the box: hit
                            glanceTick = -1;
                        } else if (back && share <= 0.0) {
                            glanceTick = -1;
                        }
                    }
                }
                if (profile == Profile.HITFLICK) {
                    // like the test script: the click is held back, the sent rotation turns away in FLICK_TICKS
                    // ticks, then it comes back in one tick and the hit leaves
                    if (flickFor < 0 && attack && clientTickNo - lastFlickTick >= FLICK_DELAY_TICKS
                            && (FLICK_CHANCE >= 1.0 || rnd.nextDouble() < FLICK_CHANCE)) {
                        lastFlickTick = clientTickNo;
                        flickFor = clientTickNo + FLICK_TICKS;
                        // whole mouse counts (GCD fix): quantization cannot see it
                        flickCounts = (rnd.nextBoolean() ? 1L : -1L)
                                * Math.max(1L, Math.round((30.0 + rnd.nextDouble() * 60.0) / (mouseF * 0.15)));
                        flickPitchCounts = FLICK_PITCH > 0.0
                                ? Math.round((rnd.nextDouble() - 0.5) * FLICK_PITCH / (mouseF * 0.15)) : 0L;
                    }
                    if (flickFor >= 0) {
                        attack = false;
                        swing = false;
                        scheduledClick = -1;
                        if (clientTickNo < flickFor) {
                            double t = (double) (FLICK_TICKS - (flickFor - clientTickNo) + 1) / FLICK_TICKS;
                            double sm = t * t * (3.0 - 2.0 * t);
                            sendYaw = viewYaw + mouseTurn(Math.round(flickCounts * sm), mouseF);
                            sendPitch = clampPitch(viewPitch + mouseTurn(Math.round(flickPitchCounts * sm), mouseF));
                        } else {
                            // the hit tick: back in one tick, with the configured error on yaw and pitch
                            long errYaw = FLICK_ERROR > 0.0
                                    ? Math.round((rnd.nextDouble() - 0.5) * FLICK_ERROR / (mouseF * 0.15)) : 0L;
                            long errPitch = FLICK_PITCH > 0.0
                                    ? Math.round((rnd.nextDouble() - 0.5) * FLICK_PITCH / (mouseF * 0.15)) : 0L;
                            sendYaw = viewYaw + mouseTurn(errYaw, mouseF);
                            sendPitch = clampPitch(viewPitch + mouseTurn(errPitch, mouseF));
                            attack = true;
                            flickFor = -1;
                        }
                    }
                }
                int kitPre = -1;
                int kitPost = -1;
                if (kit != null) {
                    // the switch before the click, the hit as soon as on the target
                    kit.see(clientShield[0], clientTickNo);
                    kitPre = kit.preClick(clientTickNo);
                    if (kit.wantsHit(clientTickNo) && on && !attack) {
                        attack = true;
                        swing = false;
                        scheduledClick = -1;
                    }
                }
                if ((profile.human || aimbot || laAssist != null || kit != null || motor != null) && attack
                        && !rayHits(lbEyeX, eyeY, lbEyeZ, sendYaw, sendPitch, box)) {
                    // a vanilla client picks the target at the tick start, from the position of the last movement
                    // sent (before this tick's strafe), with the rotation this tick's movement packet carries: with
                    // the crosshair off the box there, the click is a miss, never a hit
                    attack = false;
                    swing = true;
                }
                if (kit != null) {
                    int[] silent = kit.afterClick(clientTickNo, attack);
                    if (silent != null) {
                        kitPre = silent[0];
                        kitPost = silent[1];
                    }
                }
                final int slotBefore = kitPre;
                final int slotAfter = kitPost;
                if (attack || swing) {
                    lastClickTick = clientTickNo;
                    abMissed = aimbot && !attack;
                }
                if (attack) {
                    result.attacks++;
                    if (profile == Profile.LA_HITSELECT) {
                        laPauseUntil = clientTickNo + Math.round(10.0 * (0.75 + rnd.nextDouble() * 0.5));
                    }
                } else if (swing) {
                    result.misses++;
                }

                final boolean sendAttack = attack;
                final boolean sendSwing = attack || swing;
                if (FLICK_TRACE && profile == Profile.HITFLICK) {
                    sentTurns[slot] = (float) wrap(sendYaw - lastSentYaw);
                    if (flickTraceFrom < 0 && flickFor >= 0) {
                        flickTraceFrom = clientTickNo - 2;
                    }
                    if (flickTraceFrom >= 0 && attack && flickTraceHit < 0) {
                        flickTraceHit = clientTickNo;
                    }
                    if (flickTraceHit >= 0 && clientTickNo == flickTraceHit + 1) {
                        StringBuilder tr = new StringBuilder("flick");
                        for (long t = flickTraceFrom; t <= clientTickNo; t++) {
                            tr.append(t == flickTraceHit ? " [" : " ").append(String.format("%.1f",
                                    sentTurns[(int) (t & 63)])).append(t == flickTraceHit ? "]" : "");
                        }
                        System.out.println(tr);
                        flickTraceFrom = -1;
                        flickTraceHit = -1;
                    }
                }
                if (FLICK_STUDY && clientTickNo < studyN) {
                    int st = (int) clientTickNo;
                    // the sent yaw unwrapped against the previous tick, the bearing near it
                    studySent[st] = st == 0 ? sendYaw : studySent[st - 1] + (float) wrap(sendYaw - studySent[st - 1]);
                    studyBearing[st] = studySent[st] + wrap(beta - studySent[st]);
                    studyHit[st] = attack;
                }
                lastSentYaw = sendYaw;
                lastSentPitch = sendPitch;
                final float fy = sendYaw;
                final float fp = sendPitch;
                final double px = cax;
                final double pz = caz;
                final double py = cay;
                final boolean pg = cground;
                final float[] extra = lbExtra;
                // 1.21.1: a movement packet only if the position, the ground flag or the rotation changed
                final boolean sendMove = !OLD_CLIENT || px != lastSentPos[0] || pz != lastSentPos[1]
                        || py != lastSentPos[2] || (pg ? 1.0 : 0.0) != lastSentPos[3]
                        || fy != lastSentRot[0] || fp != lastSentRot[1];
                if (sendMove) {
                    lastSentPos[0] = px;
                    lastSentPos[1] = pz;
                    lastSentPos[2] = py;
                    lastSentPos[3] = pg ? 1.0 : 0.0;
                    lastSentRot[0] = fy;
                    lastSentRot[1] = fp;
                }
                enqueue(up, lastUp, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                    for (int m : markerAcks) {
                        data.getTransactions().onPong(m);
                    }
                    // the normal PINGs of this bench do not go through the TransactionTracker: the ping from the link
                    data.getEntityView().setMinRtt(oldReplica ? 1.0e12 : 2.0 * latencyMs);
                    for (long a : acks) {
                        oldPending(data);
                        data.getEntityView().onAck(a);
                    }
                    if (extra != null && sendAttack) {
                        // OnTick: PosRot with the fake rotation (same position) before the hit
                        oldPending(data);
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                        data.handleRotation(new Vec2f(extra[0], extra[1]));
                        if (OLD_CLIENT) {
                            data.noteFlyingKind(false, true);
                            data.onPacketMove();
                        }
                    }
                    oldPending(data);
                    if (slotBefore >= 0) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, slotBefore));
                        data.getTickTape().onSlotChange(slotBefore);
                    }
                    if (sendAttack) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET_ID));
                        data.handleAttack(TARGET_ID);
                        kb[0] = 1;
                    }
                    if (sendSwing) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                    }
                    if (slotAfter >= 0) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SLOT_CHANGE, slotAfter));
                        data.getTickTape().onSlotChange(slotAfter);
                    }
                    if (extra != null && sendAttack) {
                        // ...and immediately the real rotation, still in the same tick
                        oldPending(data);
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                        data.handleRotation(new Vec2f(extra[2], extra[3]));
                        if (OLD_CLIENT) {
                            data.noteFlyingKind(false, true);
                            data.onPacketMove();
                        }
                    }
                    if (!sendMove) {
                        return; // 1.21.1 standing still with the mouse still: nothing closes this tick
                    }
                    oldPending(data);
                    data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                    data.handleMovement(py, px, pz, pg);
                    serverSeesA[0] = px;
                    serverSeesA[1] = py;
                    serverSeesA[2] = pz;
                    data.handleRotation(new Vec2f(fy, fp));
                    if (OLD_CLIENT) {
                        data.onPacketMove();
                    } else {
                        data.onTickEnd();
                    }
                });

                if (steps[0] > 0) {
                    disp[0] += (lerpT[0] - disp[0]) / steps[0];
                    disp[1] += (lerpT[1] - disp[1]) / steps[0];
                    disp[2] += (lerpT[2] - disp[2]) / steps[0];
                    steps[0]--;
                }
                nextClientTick += clientMs;
            }
        }
        Check.testSink = null;
        KillAuraReactionCheck.testBlocks = null;
        result.data = data;
        if (FLICK_STUDY) {
            flickStudy(studySent, studyBearing, studyHit, (int) Math.min(clientTickNo, studyN - 1), result.flickCases);
        }
        return result;
    }

    // =====================================================================
    //  LiquidBounce 0.40, from the sources (utils/aiming)
    // =====================================================================

    /**
     * PointTracker.findPoint: the point of the hitbox closest to the eyes,
     * chosen among 128 points projected onto the box from the eyes'
     * perspective. The grid moves the point by a few hundredths along the face.
     */
    static double[] nearestOnBox(double ex, double ey, double ez, double[] b, Random r) {
        double[] p = new double[3];
        double[] e = {ex, ey, ez};
        for (int a = 0; a < 3; a++) {
            double lo = b[a];
            double hi = b[a + 3];
            if (e[a] < lo) {
                p[a] = lo;
            } else if (e[a] > hi) {
                p[a] = hi;
            } else {
                // inside the interval: the grid samples along the face
                p[a] = Math.max(lo, Math.min(hi, e[a] + (r.nextDouble() - 0.5) * 0.07));
            }
        }
        return p;
    }

    /** Rotation.normalize: the movement rounded to the quantum (in double) and added in float. */
    static float lbGcd(float current, double target, double q, boolean yaw) {
        double diff = yaw ? wrap(target - current) : target - current;
        double g = Math.round(diff / q) * q;
        float out = current + (float) g;
        return yaw ? out : Math.max(-90f, Math.min(90f, out));
    }

    /** Rotation.towardsLinear: straight-line step limited per axis. */
    static float[] lbTowards(float cy, float cp, double dYaw, double dPitch, double hF, double vF) {
        double len = Math.hypot(dYaw, dPitch);
        if (len < 1.0e-9) {
            return new float[]{cy, cp};
        }
        double sy = Math.abs(dYaw / len) * hF;
        double sp = Math.abs(dPitch / len) * vF;
        return new float[]{(float) (cy + Math.max(-sy, Math.min(sy, dYaw))),
                (float) (cp + Math.max(-sp, Math.min(sp, dPitch)))};
    }

    /** InterpolationAngleSmooth.calculateFactor (midpoint 0.35, without direction change). */
    static double lbInterpFactor(double diff, double speed) {
        double t = Math.max(0.0, Math.min(1.0, diff / 180.0));
        double u = 1.0 - t;
        double bezier = (1 - u) * (1 - u) * 0.05 + 2 * (1 - u) * u + u * u;
        double sigmoid = 1.0 / (1.0 + Math.exp(-0.5 * (t - 0.3)));
        return t > 0.35 ? bezier * speed : sigmoid * Math.min(1.0, speed);
    }

    /** The step of the chosen smoothing, from the sent rotation toward the target. */
    static float[] lbStep(Profile p, float cy, float cp, float py, float pp, double ty, double tp, double distance,
                          Random r) {
        double dYaw = wrap(ty - cy);
        double dPitch = tp - cp;
        switch (p) {
            case LB_LINEAR60:
                return lbTowards(cy, cp, dYaw, dPitch, 40 + r.nextDouble() * 20, 40 + r.nextDouble() * 20);
            case LB_INTERP: {
                double fy = lbInterpFactor(Math.abs(dYaw), (80 + r.nextInt(6)) / 100.0);
                double fp = lbInterpFactor(Math.abs(dPitch), (20 + r.nextInt(6)) / 100.0);
                return lbTowards(cy, cp, dYaw, dPitch, fy * Math.abs(dYaw), fp * Math.abs(dPitch));
            }
            case LB_ACCEL: {
                // AccelerationAngleSmooth: acceleration limited to [-a, a] + coefDistance*distance
                // (-1.393, read even with DynamicAccel off), plus 10% error and constant 0.1
                double prevY = wrap(cy - py);
                double prevP = cp - pp;
                double shift = -1.393 * distance;
                double accY = Math.max(-(20 + r.nextDouble() * 5) + shift,
                        Math.min(20 + r.nextDouble() * 5 + shift, wrap(dYaw - prevY)));
                double accP = Math.max(-(20 + r.nextDouble() * 5) + shift,
                        Math.min(20 + r.nextDouble() * 5 + shift, dPitch - prevP));
                double velY = prevY + accY + accY * (r.nextDouble() * 0.2 - 0.1) + (r.nextDouble() * 0.2 - 0.1);
                double velP = prevP + accP + accP * (r.nextDouble() * 0.2 - 0.1) + (r.nextDouble() * 0.2 - 0.1);
                return new float[]{(float) (cy + velY), (float) (cp + velP)};
            }
            default:
                // Linear 180: on the target in one tick
                return new float[]{(float) (cy + dYaw), (float) (cp + dPitch)};
        }
    }

    private static long[] split(long n, int frames, Random r) {
        long[] out = new long[frames];
        long sign = Long.signum(n);
        for (long i = 0; i < Math.abs(n); i++) {
            out[r.nextInt(frames)] += sign;
        }
        return out;
    }

    private static void enqueue(ArrayDeque<Packet> queue, long[] last, long arrival, Runnable action) {
        long at = Math.max(arrival, last[0]);
        last[0] = at;
        queue.addLast(new Packet(at, action));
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

    private static boolean rayHits(double ox, double oy, double oz, float yaw, float pitch, double[] b) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(pitch);
        double[] d = {-Math.sin(rad) * Math.cos(prad), -Math.sin(prad), Math.cos(rad) * Math.cos(prad)};
        double[] o = {ox, oy, oz};
        double tMin = 0.0;
        double tMax = RANGE;
        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(d[axis]) < 1e-9) {
                if (o[axis] < b[axis] || o[axis] > b[axis + 3]) {
                    return false;
                }
                continue;
            }
            double t1 = (b[axis] - o[axis]) / d[axis];
            double t2 = (b[axis + 3] - o[axis]) / d[axis];
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return false;
            }
        }
        return true;
    }

    // =====================================================================

    /** Analysis: mean response b(L), distributions and candidate rules, per profile. */
    static void analyze(int seeds, int seconds, int latency, int jitter) {
        double[][] rules = {{5, 0.55}, {4, 0.55}, {5, 0.5}, {6, 0.6}};
        System.out.printf("%nnetwork %d+-%d ms, %d sessions of %d s%n", latency, jitter, seeds, seconds);
        StringBuilder head = new StringBuilder(String.format("%-18s %5s  %-42s %-23s %-23s", "profile", "blocks",
                "b(-1) b(0) b(1) ... b(5) means", "z p10/p50/p90/max", "share p10/p50/p90/max"));
        for (double[] r : rules) {
            head.append(String.format(" z%.0f/q%.2f", r[0], r[1]));
        }
        System.out.println(head);
        for (Profile p : Profile.values()) {
            List<double[]> all = new ArrayList<>();
            for (int s = 0; s < seeds; s++) {
                all.addAll(run(p, 7777L * (s + 1) + latency, seconds, latency, jitter).blocks);
            }
            double[] mean = new double[7];
            for (double[] b : all) {
                for (int i = 0; i < 7; i++) {
                    mean[i] += b[3 + 5 + i] / Math.max(1, all.size());
                }
            }
            double[] z = all.stream().mapToDouble(b -> b[1]).sorted().toArray();
            double[] q = all.stream().mapToDouble(b -> b[2]).sorted().toArray();
            StringBuilder sb = new StringBuilder();
            for (double m : mean) {
                sb.append(String.format("%6.2f", m));
            }
            StringBuilder rs = new StringBuilder();
            for (double[] r : rules) {
                long n = all.stream().filter(b -> b[1] >= r[0] && b[2] >= r[1]).count();
                rs.append(String.format(" %9.1f%%", 100.0 * n / Math.max(1, all.size())));
            }
            System.out.printf("%-18s %5d  %-42s %5.1f/%5.1f/%5.1f/%5.1f  %5.2f/%5.2f/%5.2f/%5.2f %s%n", p, all.size(), sb,
                    pct(z, 0.1), pct(z, 0.5), pct(z, 0.9), z.length == 0 ? 0 : z[z.length - 1],
                    pct(q, 0.1), pct(q, 0.5), pct(q, 0.9), q.length == 0 ? 0 : q[q.length - 1], rs);
        }
    }

    private static double pct(double[] sorted, double q) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        return sorted[Math.min(sorted.length - 1, (int) (q * sorted.length))];
    }

    /** For Units: returns the number of errors. */
    /**
     * -Daura.old=true: a 1.21.1 client (protocol 767): no tick end, a movement packet only when the position or the
     * rotation changed, the server closes the tick on each one (a same-position PosRot waits for the next packet).
     */
    static final boolean OLD_CLIENT = Boolean.getBoolean("aura.old");

    /** Like RotationListener: a pending same-position PosRot closes its tick when the next packet arrives. */
    private static void oldPending(PlayerData data) {
        if (OLD_CLIENT && data.hasPendingPacketTick()) {
            data.onPacketTick();
        }
    }

    public static int verify(int seeds, int seconds) {
        return verify(seeds, seconds, "");
    }

    /** @param only prefix of the profiles to test ("" = all) */
    public static int verify(int seeds, int seconds, String only) {
        int failures = 0;
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
        String[] watch = {"reaction", "silentaura", "hitflick", "switchaura", "killaura", "lockpoint", "stillsnap", "hugeturn", "fixedrange", "determinism", "multirotation", "target",
                "snap", "smoothing", "quantization", "heuristic", "rnn", "hitbox", "triggerbot", "pattern", "rounding",
                "factor", "perfect", "model", "backtrack", "assist", "droppedattack", "autoweapon", "smartcrit"};
        System.out.println();
        System.out.println("KILLAURA - " + seeds + " sessions of " + seconds + " s per profile and network (ms, one way)"
                + Bersaglio.label());
        System.out.println("share of sessions flagged per check; humans: 0 for reaction, silentaura, hitflick, switchaura, killaura, lockpoint, stillsnap, hugeturn, fixedrange, determinism, multirotation, backtrack, assist, droppedattack, autoweapon, smartcrit");
        for (int[] net : nets) {
            System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
            for (Profile p : Profile.values()) {
                if (!p.name().startsWith(only) && !(only.equals("LB") && p.human)) {
                    continue;
                }
                if (p.name().startsWith("MOTOR_") && !only.startsWith("MOTOR")) {
                    // the aim generators run only when asked for, never in the factory run
                    continue;
                }
                Map<String, Integer> sessions = new TreeMap<>();
                for (int s = 0; s < seeds; s++) {
                    Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                    for (String k : r.flags.keySet()) {
                        sessions.merge(k, 1, Integer::sum);
                    }
                }
                StringBuilder sb = new StringBuilder();
                for (String w : watch) {
                    Integer n = sessions.get(w);
                    if (n != null) {
                        sb.append(String.format(" %s=%d%%", w, 100 * n / seeds));
                    }
                }
                for (String k : sessions.keySet()) {
                    if (!java.util.Arrays.asList(watch).contains(k)) {
                        sb.append(String.format(" [%s=%d%%]", k, 100 * sessions.get(k) / seeds));
                    }
                }
                int ours = sessions.getOrDefault("reaction", 0) + sessions.getOrDefault("silentaura", 0)
                        + sessions.getOrDefault("switchaura", 0) + sessions.getOrDefault("killaura", 0)
                        + sessions.getOrDefault("lockpoint", 0) + sessions.getOrDefault("multirotation", 0)
                        + sessions.getOrDefault("hitflick", 0)
                        + sessions.getOrDefault("backtrack", 0) + sessions.getOrDefault("assist", 0)
                        + sessions.getOrDefault("droppedattack", 0) + sessions.getOrDefault("autoweapon", 0)
                        + sessions.getOrDefault("stillsnap", 0) + sessions.getOrDefault("determinism", 0)
                        + sessions.getOrDefault("hugeturn", 0) + sessions.getOrDefault("fixedrange", 0)
                        + sessions.getOrDefault("smartcrit", 0);
                // HUMAN_ST_FAST reacts in 1 tick (50 ms): beyond a human, it is a superhuman tracker and
                // reaction flags it on purpose (a measurement, not an error)
                boolean superhuman = p == Profile.HUMAN_ST_FAST;
                // HUMAN_ST_FLICKBACK comes back 20-60 degrees in ONE tick: faster than a hand (the fastest flick
                // lasts about 100 ms and spreads over 2-3 ticks, HUMAN_ST_GLANCE), so hitflick's second rule flags
                // it on purpose, and so does stillsnap when the look away was held still (the same one-tick
                // turn onto the hitbox); HUMAN_ST_GLANCE is the human limit and must stay clean
                boolean oneTickBack = p == Profile.HUMAN_ST_FLICKBACK;
                // the exception covers only reaction: lockpoint... on this profile remain errors
                boolean ok = !p.human || ours == 0 || (superhuman && ours == sessions.getOrDefault("reaction", 0))
                        || (oneTickBack && ours == sessions.getOrDefault("hitflick", 0) + sessions.getOrDefault("stillsnap", 0));
                if (!ok) {
                    failures++;
                }
                System.out.printf("%-6s %-18s%s%n", ok ? ((superhuman || oneTickBack) && ours > 0 ? "NOTE" : "OK") : "ERROR", p,
                        sb.length() == 0 ? " none" : sb);
            }
        }
        return failures;
    }

    /** one row of the mxlinear table. */
    private static void printMxLinear(String kind, String name, MxLinearProbe.Tally t) {
        long w = Math.max(1L, t.windows);
        long s = Math.max(1L, t.sessions);
        System.out.printf(java.util.Locale.ROOT, "%-6s %-22s %8d %4d %4.1f%% %8d %8d %8d%% %8d%%  %d/%d/%d%s%n", kind, name,
                t.windows, t.suspicious(), 100.0 * t.suspicious() / w, t.zeroVariance, t.oneOutlier,
                100 * t.sessionsFlagged / s, 100 * t.sessionsFlaggedGuarded / s, t.zvNoYaw, t.zvConstant, t.zvTurning,
                t.empty > 0 ? "  EMPTY WITH SD>0: " + t.empty : "");
    }

    /** MxLinearProbe.judge on four windows checked by hand (and in Python) before the measurement. */
    private static void mxLinearSelfTest() {
        float[] calm = {0.3F, -0.2F, 0.45F, 0.1F, -0.35F, 0.2F, 0.5F, -0.15F, 0.25F, 0.4F};
        float[] rest = new float[100];
        float[] flick = new float[100];
        for (int g = 0; g < 10; g++) {
            for (int i = 0; i < 10; i++) {
                rest[g * 10 + i] = calm[(i + g) % 10];
            }
        }
        System.arraycopy(rest, 0, flick, 0, 100);
        flick[4] = 40.0F; // one 40-degree tick in the first group, calm elsewhere
        float[] constant = new float[100];
        java.util.Arrays.fill(constant, 0.3F);
        float[] noYaw = new float[100];
        int[] got = {MxLinearProbe.judge(rest), MxLinearProbe.judge(flick), MxLinearProbe.judge(constant),
                MxLinearProbe.judge(noYaw)};
        int[] want = {MxLinearProbe.CLEAN, MxLinearProbe.ONE_OUTLIER, MxLinearProbe.ZERO_VARIANCE, MxLinearProbe.ZERO_VARIANCE};
        boolean ok = java.util.Arrays.equals(got, want);
        System.out.println("mxlinear self-check (calm, one 40-degree flick, constant yaw, pitch only): "
                + java.util.Arrays.toString(got) + (ok ? " OK" : " ERROR, expected " + java.util.Arrays.toString(want)));
        if (!ok) {
            System.exit(1);
        }
    }

    /** the weapon behaviour of the shield profiles, null for the others. */
    static WeaponKit.Mode weaponMode(Profile p) {
        return switch (p) {
            case HUMAN_AXE -> WeaponKit.Mode.HUMAN;
            case HUMAN_ST_AXE -> WeaponKit.Mode.HUMAN_STRESS;
            case SHIELD_BREAKER -> WeaponKit.Mode.BREAKER;
            case SHIELD_BREAKER_DELAY -> WeaponKit.Mode.BREAKER_DELAY;
            case SILENT_AXE -> WeaponKit.Mode.SILENT;
            default -> null;
        };
    }

    /** The aim generator of a MOTOR_ profile, null for the others. */
    static MotorAim.Mode motorMode(Profile p) {
        switch (p) {
            case MOTOR_PROP:
                return MotorAim.Mode.PROP;
            case MOTOR_MJ:
                return MotorAim.Mode.MJ;
            case MOTOR_MJ_TRACK:
                return MotorAim.Mode.MJ_TRACK;
            case MOTOR_LOGN:
                return MotorAim.Mode.LOGN;
            case MOTOR_WIND:
                return MotorAim.Mode.WIND;
            case MOTOR_WIND_SLOW:
                return MotorAim.Mode.WIND_SLOW;
            default:
                return null;
        }
    }

    /** "n min/p10/median" of a list of window values, for the "det" table. */
    /** p50/p90/max of a list, or "-". */
    private static String quantiles(java.util.List<Double> values) {
        java.util.List<Double> sorted = new java.util.ArrayList<>(values);
        java.util.Collections.sort(sorted);
        int n = sorted.size();
        if (n == 0) {
            return "-";
        }
        return String.format("%.2f/%.2f/%.2f", sorted.get(n / 2), sorted.get(Math.min(n - 1, n * 9 / 10)), sorted.get(n - 1));
    }

    private static String spread(java.util.List<Double> values) {
        java.util.List<Double> sorted = new java.util.ArrayList<>(values);
        java.util.Collections.sort(sorted);
        int n = sorted.size();
        if (n == 0) {
            return String.format("%-22s", "-");
        }
        return String.format("%-22s", String.format("%d %.2f/%.2f/%.2f", n, sorted.get(0), sorted.get(n / 10),
                sorted.get(n / 2)));
    }

    /**
     * the humans against a server below 20 TPS. Overload (the client stays at 20 TPS, PING and positions
     * arrive once per slow tick or in bursts after a stall) and "/tick rate 12" (the client slows down too). The
     * nets include the local one (1 ms): the PONG is back before the entity tracker runs, as in the live test.
     *
     * <p>{@code -Daura.tpsWho=hitflick} also lists who was flagged by that check (profile@latency=flags).
     *
     * @return the number of server cases in which a human was flagged by reach or backtrack
     */
    static int tps(int seeds, int seconds) {
        final String whoCheck = System.getProperty("aura.tpsWho", "");
        // name, tickMs, clientMs, workMs, stallEveryMs, stallMs, trackerAt
        // (2050 and not 2000: positions leave every other tick, a stall every 40 ticks would always hit a tick without)
        Object[][] cases = {
                {"20 TPS", 50, 50, 0, 0, 0, 0.0},
                {"overload 12 TPS, positions at tick start", 50, 50, 83, 0, 0, 0.0},
                {"overload 12 TPS, positions at mid tick", 50, 50, 83, 0, 0, 0.5},
                {"overload 12 TPS, positions at tick end", 50, 50, 83, 0, 0, 1.0},
                {"bursts: 600 ms stall every 2 s, positions at tick start", 50, 50, 5, 2050, 600, 0.0},
                {"bursts: 600 ms stall every 2 s, positions 60 ms after the PING", 50, 50, 5, 2050, 600, 0.1},
                {"bursts: 600 ms stall every 2 s, positions at mid tick", 50, 50, 5, 2050, 600, 0.5},
                {"bursts: 600 ms stall every 2 s, positions at tick end", 50, 50, 5, 2050, 600, 1.0},
                {"12 TPS + bursts: 83 ms per tick, 900 ms stall every 6 s, mid tick", 50, 50, 83, 6000, 900, 0.5},
                {"12 TPS + bursts: 83 ms per tick, 900 ms stall every 2 s, 100 ms after the PING", 50, 50, 83, 2000, 900, 0.1},
                {"/tick rate 12 (the client at 12 too)", 83, 83, 0, 0, 0, 0.0},
        };
        int[][] nets = {{1, 1}, {15, 3}, {40, 10}, {150, 50}};
        int failures = 0;
        System.out.println();
        System.out.println("SERVER BELOW 20 TPS - humans, " + seeds + " sessions of " + seconds
                + " s per profile and network; reach and backtrack must stay at 0"
                + (oldReplica ? " (REPLICA FROM BEFORE THE FIX: flags expected here)" : ""));
        try {
            for (Object[] c : cases) {
                tickMs = (Integer) c[1];
                clientMs = (Integer) c[2];
                workMs = (Integer) c[3];
                stallEveryMs = (Integer) c[4];
                stallMs = (Integer) c[5];
                trackerAt = (Double) c[6];
                int sessions = 0;
                Map<String, Integer> flagged = new TreeMap<>();
                Map<String, Integer> flags = new TreeMap<>();
                StringBuilder who = new StringBuilder();
                StringBuilder whoElse = new StringBuilder();
                for (Profile p : Profile.values()) {
                    if (!p.human) {
                        continue;
                    }
                    int reach = 0;
                    int backtrack = 0;
                    for (int[] net : nets) {
                        for (int s = 0; s < seeds; s++) {
                            Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                            sessions++;
                            for (Map.Entry<String, Integer> e : r.flags.entrySet()) {
                                flagged.merge(e.getKey(), 1, Integer::sum);
                                flags.merge(e.getKey(), e.getValue(), Integer::sum);
                            }
                            reach += r.flags.getOrDefault("reach", 0);
                            backtrack += r.flags.getOrDefault("backtrack", 0);
                            int w = whoCheck.isEmpty() ? 0 : r.flags.getOrDefault(whoCheck, 0);
                            if (w > 0) {
                                whoElse.append(String.format(" %s@%d=%d", p, net[0], w));
                            }
                        }
                    }
                    if (reach + backtrack > 0) {
                        who.append(String.format(" %s(reach %d, backtrack %d)", p, reach, backtrack));
                    }
                }
                boolean ok = !flagged.containsKey("reach") && !flagged.containsKey("backtrack");
                if (!ok) {
                    failures++;
                }
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, Integer> e : flagged.entrySet()) {
                    sb.append(String.format(" %s=%d/%d (%d flag)", e.getKey(), e.getValue(), sessions, flags.get(e.getKey())));
                }
                System.out.printf("%-6s %s:%s%n", ok ? "OK" : "ERROR", c[0], sb.length() == 0 ? " no flag" : sb);
                if (who.length() > 0) {
                    System.out.println("       who:" + who);
                }
                if (whoElse.length() > 0) {
                    System.out.println("       " + whoCheck + ":" + whoElse);
                }
            }
        } finally {
            tickMs = 50;
            clientMs = 50;
            workMs = 0;
            stallEveryMs = 0;
            stallMs = 0;
            trackerAt = 0.0;
            oldReplica = false;
        }
        return failures;
    }

    /**
     * one session of the model of smartcrit's rule, on drawn jumps with one click each and the target always
     * in reach (no world). Ticks are counted from the jump movement: the first critical tick is the seventh, the
     * landing the eleventh, hits count up to the thirteenth ({@code lateTicks} 2); a sword's charge is full 12 ticks
     * after the last hit or swing. Kinds: 0 = space held (a jump every 12 ticks, click on floor(mu + sigma g + 0.5)),
     * 1 = one jump at a time as HUMAN_ST_CRIT (a jump every 13-18 ticks, click on ceil(mu + sigma g)), 2 = an aura on
     * the first valid tick, space held, one tick after it with probability {@code late} (counted from the tick it could
     * hit, as AURA_SMARTCRIT_JITTER). A click that would fall on the next jump's tick or later is not made (with the
     * space held the next jump starts on the landing). {@code miss}: for a hand a click off the box
     * (a swing: it resets the charge), for the aura a jump with the target out of reach (no click).
     *
     * @return {jump cycles, click tick from the jump (-1 = none), 1 = hit or 0 = swing, the index of every attempt as
     * the check counts it (robotic = 0)}
     */
    static int[][] critModelSession(int kind, int jumps, Random rnd, double mu, double sigma, double late,
            double miss) {
        int[] cycles = new int[jumps];
        int[] clicks = new int[jumps];
        int[] hits = new int[jumps];
        int[] index = new int[jumps];
        int attempts = 0;
        long jump = 0;
        long reset = -100;
        for (int j = 0; j < jumps; j++) {
            int cycle = kind == 1 ? 13 + rnd.nextInt(6) : 12;
            cycles[j] = cycle;
            clicks[j] = -1;
            long t;
            if (kind == 2) {
                int d = rnd.nextDouble() < late ? 1 : 0;
                t = Math.max(7, reset + 12 - jump) + d;
                if (rnd.nextDouble() < miss || t >= cycle) {
                    jump += cycle;
                    continue;
                }
            } else {
                double g = rnd.nextGaussian();
                t = Math.max(1L, kind == 0 ? (long) Math.floor(mu + sigma * g + 0.5) : (long) Math.ceil(mu + sigma * g));
                if (t >= cycle) {
                    jump += cycle;
                    continue;
                }
                if (rnd.nextDouble() < miss) {
                    clicks[j] = (int) t;
                    reset = jump + t;
                    jump += cycle;
                    continue;
                }
            }
            clicks[j] = (int) t;
            hits[j] = 1;
            boolean charged = jump + t - reset >= 12;
            long firstValid = Math.max(7, reset + 12 - jump);
            if (charged && t <= 13) {
                index[attempts++] = (int) (t < 7 ? t - 7 : t - firstValid);
            } else if (!charged && t >= 7 && t <= 13) {
                // from the first critical tick on with the charge not yet full: counted from the tick it fills
                index[attempts++] = (int) (t - firstValid);
            }
            reset = jump + t;
            jump += cycle;
        }
        return new int[][]{cycles, clicks, hits, java.util.Arrays.copyOf(index, attempts)};
    }

    /** the most robotic attempts (index 0) in a row of {@code window}; 0 with fewer attempts. */
    static int critModelMost(int[] index, int window) {
        int best = 0;
        int in = 0;
        for (int i = 0; i < index.length; i++) {
            in += index[i] == 0 ? 1 : 0;
            if (i >= window) {
                in -= index[i - window] == 0 ? 1 : 0;
            }
            if (i >= window - 1) {
                best = Math.max(best, in);
            }
        }
        return best;
    }

    /** the attempts up to the first verdict ({@code minRobotic} of the last {@code window}), -1 = none. */
    static int critModelFirstFlag(int[] index, int window, int minRobotic) {
        int in = 0;
        for (int i = 0; i < index.length; i++) {
            in += index[i] == 0 ? 1 : 0;
            if (i >= window) {
                in -= index[i - window] == 0 ? 1 : 0;
            }
            if (i >= window - 1 && in >= minRobotic) {
                return i + 1;
            }
        }
        return -1;
    }

    /**
     * plays the jumps of {@link #critModelSession} on the real SmartCritCheck, to show that the model counts
     * the attempts and the robotic ones as the check does. The player jumps in place with vanilla vertical physics, a
     * player stands 2 blocks in front with the crosshair on its middle the whole time, sword attack speed; on the
     * drawn tick a hit (attack and swing) or an empty swing. The fight opens with a hit 12 ticks before the first
     * jump.
     *
     * @return {attempts, robotic, attempts at the first verdict (-1 = none)}
     */
    static int[] critModelReal(int[][] plan, long seed) {
        int[] cycles = plan[0];
        int[] clicks = plan[1];
        int[] hits = plan[2];
        int target = 980;
        PlayerData d = new PlayerData(new UUID(0x14L, seed), "modello");
        d.setEntityId(10);
        MovementContext c = d.getContext();
        c.attributesKnown = true;
        c.attrEntityRange = RANGE;
        c.attrAttackSpeed = 1.6;
        dev.prisma.ac.data.ClientEntityView view = d.getEntityView();
        long[] clock = {70_000_000L};
        double[] yv = {64.0, 0.0};
        Clock.set(clock[0]);
        try {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(64.0, 0.0, 0.0, true);
            d.handleRotation(new Vec2f(0.0f, 0.0f));
            d.onTickEnd();
            for (int k = 0; k < 12; k++) {
                critModelTick(d, view, target, clock, yv, k == 0 ? 1 : -1, false);
            }
            for (int j = 0; j < cycles.length; j++) {
                for (int k = 0; k < cycles[j]; k++) {
                    critModelTick(d, view, target, clock, yv, clicks[j] == k ? hits[j] : -1, k == 0);
                }
            }
            for (int k = 0; k < 16; k++) {
                critModelTick(d, view, target, clock, yv, -1, false);
            }
        } finally {
            dev.prisma.ac.data.ClientEntityView.DIMENSIONS.remove(target);
        }
        return d.getSmartCritCheck().getStats();
    }

    /** one tick of {@link #critModelReal}; click 1 = hit, 0 = empty swing, -1 = none. */
    private static void critModelTick(PlayerData d, dev.prisma.ac.data.ClientEntityView view, int target,
            long[] clock, double[] yv, int click, boolean jump) {
        clock[0] += 50L;
        Clock.set(clock[0]);
        dev.prisma.ac.data.ClientEntityView.noteDimensions(target, 0.6, 1.8, clock[0], true, true);
        view.benchShow(target, true, 0.0, 64.0, 2.0, 0.0, 64.0, 2.0);
        if (click == 1) {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, target));
            d.handleAttack(target);
        }
        if (click >= 0) {
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
        }
        // the crosshair on the middle of the target, from the eyes before this tick's movement
        float pitch = (float) -Math.toDegrees(Math.atan2(64.9 - (yv[0] + 1.62), 2.0));
        if (jump) {
            yv[1] = 0.42;
        }
        boolean ground = true;
        if (yv[1] != 0.0 || yv[0] > 64.0) {
            double ny = yv[0] + yv[1];
            if (ny <= 64.0) {
                ny = 64.0;
                yv[1] = 0.0;
            } else {
                ground = false;
                yv[1] = (yv[1] - 0.08) * (double) 0.98F;
            }
            yv[0] = ny;
        }
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
        d.handleMovement(yv[0], 0.0, 0.0, ground);
        d.handleRotation(new Vec2f(0.0f, pitch));
        d.onTickEnd();
    }

    /**
     * a row of the model, {@code sessions} sessions of {@code seconds}; the mean is drawn per session in
     * [muLo, muHi].
     *
     * @return {sessions flagged, attempts per session, P(0) in thousandths, the most robotic in 20/30/40/window,
     * median attempts at the first verdict (-1 = none)}
     */
    static int[] critModelRow(String label, int kind, int sessions, int seconds, double muLo, double muHi,
            double sigma, double late, double miss, int window, int minRobotic) {
        Random rnd = new Random(label.hashCode());
        int[] windows = {20, 30, 40, window};
        int[] most = new int[windows.length];
        long attempts = 0;
        long zeros = 0;
        int flagged = 0;
        List<Integer> firsts = new ArrayList<>();
        int jumps = (int) (seconds * 20 / (kind == 1 ? 15.5 : 12.0));
        for (int s = 0; s < sessions; s++) {
            double mu = muHi > muLo ? muLo + rnd.nextDouble() * (muHi - muLo) : muLo;
            int[] index = critModelSession(kind, jumps, rnd, mu, sigma, late, miss)[3];
            attempts += index.length;
            for (int v : index) {
                zeros += v == 0 ? 1 : 0;
            }
            for (int w = 0; w < windows.length; w++) {
                most[w] = Math.max(most[w], critModelMost(index, windows[w]));
            }
            int first = critModelFirstFlag(index, window, minRobotic);
            if (first >= 0) {
                flagged++;
                firsts.add(first);
            }
        }
        java.util.Collections.sort(firsts);
        return new int[]{flagged, (int) (attempts / sessions), (int) (1000 * zeros / Math.max(1, attempts)), most[0],
                most[1], most[2], most[3], firsts.isEmpty() ? -1 : firsts.get(firsts.size() / 2)};
    }

    private static void printCritModelRow(String label, int sessions, int[] r) {
        System.out.printf(java.util.Locale.ROOT, "%-58s %6d %5.1f%% %16s %6d/%-4d %s%n", label, r[1], r[2] / 10.0,
                r[3] + "/" + r[4] + "/" + r[5] + "/" + r[6], r[0], sessions, r[7] < 0 ? "-" : String.valueOf(r[7]));
    }

    public static void main(String[] args) {
        PeStub.install();
        // -Ddet.pitch=0.40 (./gradlew bancoAura -PauraArgs="-Ddet.pitch=0.40") turns on determinism's pitch
        // rule, off in the factory config
        String detPitch = System.getProperty("det.pitch");
        if (detPitch != null) {
            Traccia.loadSettings("checks:\n  determinism:\n    maxPitchScore: " + Double.parseDouble(detPitch) + "\n");
            System.out.println("determinism: pitch rule on, maxPitchScore " + Double.parseDouble(detPitch));
        }
        if (args.length > 0 && args[0].equals("info")) {
            Profile p = Profile.valueOf(args[1]);
            String only = args[2];
            int lat = Integer.parseInt(args[3]);
            int sessions = args.length > 4 ? Integer.parseInt(args[4]) : 12;
            for (int s = 0; s < sessions; s++) {
                final int session = s;
                infoSink = (check, info) -> {
                    if (check.equals(only)) {
                        System.out.println("session " + session + ": FLAG " + info);
                    }
                };
                if (only.equals("lockpoint")) {
                    // 0.12: also the debug lines of the windows
                    dev.prisma.ac.check.combat.LockPointCheck.testTrace = line ->
                            System.out.println("session " + session + ": " + line.replaceAll("&[0-9a-f]", ""));
                }
                final int[] still = {0, 0};
                if (only.equals("stillsnap")) {
                    // every one-tick turn counted, and how many ticks were judged
                    dev.prisma.ac.check.combat.StillSnapCheck.testTrace = line -> {
                        still[1]++;
                        System.out.println("session " + session + ": " + line.replaceAll("&[0-9a-f]", ""));
                    };
                    dev.prisma.ac.check.combat.StillSnapCheck.testJudged = () -> still[0]++;
                }
                if (only.equals("fixedrange")) {
                    // the lock events and, for every full cluster, the share of the target in its band
                    dev.prisma.ac.check.aim.FixedRangeCheck.testTrace = line ->
                            System.out.println("session " + session + ": " + line.replaceAll("&[0-9a-f]", ""));
                }
                // jitter as in the normal run (verify): 3, 20, 50, 120; seconds and jitter can be given
                // to replay the sessions of the "la" table (180 s, jitter 25 at 86 ms and 120 at 300 ms)
                int jitter = args.length > 6 ? Integer.parseInt(args[6])
                        : lat <= 15 ? 3 : lat <= 60 ? 20 : lat <= 150 ? 50 : 120;
                run(p, 1000L * s + lat * 7 + p.slot(), args.length > 5 ? Integer.parseInt(args[5]) : 120, lat, jitter);
                if (only.equals("stillsnap")) {
                    System.out.println("session " + session + ": " + still[0] + " ticks judged, " + still[1] + " snaps from still");
                }
            }
            infoSink = null;
            dev.prisma.ac.check.combat.LockPointCheck.testTrace = null;
            dev.prisma.ac.check.aim.FixedRangeCheck.testTrace = null;
            dev.prisma.ac.check.combat.StillSnapCheck.testTrace = null;
            dev.prisma.ac.check.combat.StillSnapCheck.testJudged = null;
            return;
        }
        if (args.length > 0 && args[0].equals("arma")) {
            // the shield profiles against autoweapon, with the reaction (A) and the way back (B) in ticks
            // ./gradlew bancoAura --args="arma 10 120"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 10;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            int[][] nets = {{15, 3}, {86, 25}, {150, 50}, {300, 120}};
            Profile[] list = {Profile.HUMAN_AXE, Profile.HUMAN_ST_AXE, Profile.SHIELD_BREAKER,
                    Profile.SHIELD_BREAKER_DELAY, Profile.SILENT_AXE};
            System.out.println("autoweapon: sessions flagged out of " + sessions + " of " + seconds + " s; reaction to the shield (A)"
                    + " in ticks: early/0/1/2/3/4/5+; way back (B): 0/1/2/3+");
            for (int[] net : nets) {
                System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                for (Profile p : list) {
                    int[] a = new int[7];
                    int[] b = new int[4];
                    dev.prisma.ac.check.combat.AutoWeaponCheck.testSamples = x -> {
                        if (x[0] == 0) {
                            a[x[1] < 0 ? 0 : Math.min(6, x[1] + 1)]++;
                        } else {
                            b[Math.min(3, x[1])]++;
                        }
                    };
                    Map<String, Integer> flagged = new TreeMap<>();
                    for (int s = 0; s < sessions; s++) {
                        Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                        for (String k : r.flags.keySet()) {
                            flagged.merge(k, 1, Integer::sum);
                        }
                    }
                    dev.prisma.ac.check.combat.AutoWeaponCheck.testSamples = null;
                    int aw = flagged.getOrDefault("autoweapon", 0);
                    flagged.remove("autoweapon");
                    System.out.printf("%-6s %-22s autoweapon %2d/%d  A %d/%d/%d/%d/%d/%d/%d  B %d/%d/%d/%d  others %s%n",
                            p.human ? "human" : "cheat", p, aw, sessions, a[0], a[1], a[2], a[3], a[4], a[5], a[6],
                            b[0], b[1], b[2], b[3], flagged.isEmpty() ? "-" : flagged);
                }
            }
            return;
        }
        if (args.length > 0 && args[0].equals("la")) {
            // LiquidAddon's assist against every aim and combat check, strafing and straight target, at
            // the pings of the issue; "ablation" repeats LA_PROFILE_A with one layer off at a time.
            // ./gradlew bancoAura --args="la 10 120 [LA_,ASSIST,HUMAN] [ablation]"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 10;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            String[] prefixes = (args.length > 3 ? args[3] : "LA_,ASSIST,HUMAN").split(",");
            boolean ablation = args.length > 4 && args[4].equals("ablation");
            boolean gates = args.length > 4 && args[4].equals("gates");
            List<String> variants = new ArrayList<>(List.of(""));
            String allOff = String.join(",", LiquidAddonAssist.LAYERS) + ",HitSelect";
            String gatesOff = "HandOnly,HandCoherence,ChaseLoad,OnlyOnCrosshair,Delay,Idle,Rise";
            if (ablation || gates) {
                // every layer off = the same hand with the same seeds and no add-on: the baseline of each row
                variants.add(allOff);
            }
            if (gates) {
                // the "ghost" base alone: the pull every tick in range, noise, friction and guards still on
                variants.add(gatesOff);
            }
            int[][] nets = {{15, 3}, {86, 25}, {150, 50}, {300, 120}};
            System.out.println("sessions flagged per check, out of " + sessions + " of " + seconds + " s" + Bersaglio.label());
            for (boolean walk : new boolean[]{false, true}) {
                straight = walk;
                System.out.printf("%n==== target %s ====%n", walk ? "walking straight" : "strafing");
                for (int[] net : nets) {
                    System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                    for (Profile p : Profile.values()) {
                        boolean wanted = false;
                        for (String prefix : prefixes) {
                            wanted |= p.name().startsWith(prefix);
                        }
                        if (!wanted) {
                            continue;
                        }
                        boolean addon = p.name().startsWith("LA_");
                        List<String> rows = new ArrayList<>(addon ? variants : List.of(""));
                        if (addon && ablation) {
                            // one layer off at a time: every layer for profile A; for HitSelect the drop of the
                            // attacks and AttackSync
                            rows.addAll(p == Profile.LA_PROFILE_A ? List.of(LiquidAddonAssist.LAYERS)
                                    : List.of("HitSelect", "AttackSync"));
                        }
                        for (String variant : rows) {
                            LiquidAddonAssist.setOff(variant);
                            LiquidAddonAssist.resetStats();
                            Map<String, Integer> flagged = new TreeMap<>();
                            long ticks = 0;
                            long onTicks = 0;
                            for (int s = 0; s < sessions; s++) {
                                Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                                for (String k : r.flags.keySet()) {
                                    flagged.merge(k, 1, Integer::sum);
                                }
                                ticks += r.ticks;
                                onTicks += r.onTicks;
                            }
                            StringBuilder sb = new StringBuilder();
                            for (Map.Entry<String, Integer> e : flagged.entrySet()) {
                                sb.append(' ').append(e.getKey()).append('=').append(e.getValue());
                            }
                            String name = variant.isEmpty() ? p.name()
                                    : variant.equals(allOff) ? p.name() + (p == Profile.LA_HITSELECT
                                    ? " hand and autoclicker only" : " hand only")
                                    : variant.equals(gatesOff) ? p.name() + " without gates" : p.name() + " -" + variant;
                            System.out.printf("%-6s %-30s on box %2d%% |%s%n", p.human ? "human" : "cheat", name,
                                    100 * onTicks / Math.max(1L, ticks), sb.length() == 0 ? " none" : sb);
                            if (addon) {
                                System.out.printf("%-6s %-30s %s%n", "", "", LiquidAddonAssist.stats());
                            }
                        }
                    }
                }
            }
            LiquidAddonAssist.setOff("");
            straight = false;
            return;
        }
        if (args.length > 0 && args[0].equals("mxlinear")) {
            // MX 5.4's "linear" rule (AimAnalysisCheck, "Invalid outliers") on every profile and network,
            // with the seeds of the normal run, to see whether it separates before porting it:
            // ./gradlew bancoAura --args="mxlinear 20 120 [profile prefix]"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 20;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            String only = args.length > 3 ? args[3] : "";
            mxLinearSelfTest();
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            System.out.println("MX linear - windows of 100 rotations within 3.5 s of the hit; suspicious = no outlier"
                    + " (zero variance) or only one between 10 and 100; MX flag = second suspicious one in a row");
            System.out.println("guard = zero-variance windows count as clean; zv: no yaw / constant yaw / mean turn >= 2.5");
            System.out.println(FRAMES > 0 ? "frames per tick: " + FRAMES + " +-1 (-Daura.frames, about " + 20 * FRAMES + " FPS)"
                    : "frames per tick: 2-12 drawn per session (40-240 FPS)");
            for (int[] net : nets) {
                System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                System.out.printf("%-6s %-22s %8s %10s %8s %8s %9s %9s  %s%n", "", "profile", "windows", "suspicious",
                        "var 0", "1 outl", "MX flag", "guarded", "zv: noyaw/const/turn");
                MxLinearProbe.Tally humans = new MxLinearProbe.Tally();
                MxLinearProbe.Tally cheats = new MxLinearProbe.Tally();
                for (Profile p : Profile.values()) {
                    if (!p.name().startsWith(only) && !(only.equals("LB") && p.human)) {
                        continue;
                    }
                    MxLinearProbe.Tally t = new MxLinearProbe.Tally();
                    for (int s = 0; s < sessions; s++) {
                        MxLinearProbe[] probe = new MxLinearProbe[1];
                        sessionHook = d -> {
                            probe[0] = new MxLinearProbe(d, t);
                            d.getChecks().add(probe[0]);
                        };
                        run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                        sessionHook = null;
                        t.endSession(probe[0]);
                    }
                    MxLinearProbe.Tally sum = p.human ? humans : cheats;
                    sum.windows += t.windows;
                    sum.zeroVariance += t.zeroVariance;
                    sum.empty += t.empty;
                    sum.oneOutlier += t.oneOutlier;
                    sum.zvNoYaw += t.zvNoYaw;
                    sum.zvConstant += t.zvConstant;
                    sum.zvTurning += t.zvTurning;
                    sum.sessions += t.sessions;
                    sum.sessionsFlagged += t.sessionsFlagged;
                    sum.sessionsFlaggedGuarded += t.sessionsFlaggedGuarded;
                    printMxLinear(p.human ? "human" : "cheat", p.name(), t);
                }
                printMxLinear("TOT", "humans", humans);
                printMxLinear("TOT", "cheat", cheats);
            }
            return;
        }
        if (args.length > 0 && args[0].equals("crit")) {
            // smartcrit on the crit profiles and every network: judged hits (in all and per session),
            // P(index 0), the robotic ones, the most robotic in a row of 20/30/40/64 judged hits (to choose window
            // and minRobotic), the most in 64 counting only the fully charged hits (the rule without the attempts
            // whose charge is not yet full), sessions flagged and judged hits before the first verdict; then the
            // jitter aura with a growing share of one-tick delays (where the check stops seeing it).
            // ./gradlew bancoAura --args="crit 8 120"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 8;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            int[] windows = {20, 30, 40, 64};
            Object[][] rows = {{Profile.HUMAN_CRIT, 0.5}, {Profile.HUMAN_ST_CRIT, 0.5}, {Profile.HUMAN_BHOP_CRIT, 0.5},
                    {Profile.AURA_SMARTCRIT, 0.5},
                    {Profile.AURA_SMARTCRIT_JITTER, 0.05}, {Profile.AURA_SMARTCRIT_JITTER, 0.1},
                    {Profile.AURA_SMARTCRIT_JITTER, 0.2}, {Profile.AURA_SMARTCRIT_JITTER, 0.3},
                    {Profile.AURA_SMARTCRIT_JITTER, 0.5}};
            System.out.println("SMARTCRIT - " + sessions + " sessions of " + seconds + " s per profile and network;"
                    + " index = hit tick - first valid tick of the jump (critical with full charge; 0 = robotic"
                    + " if the crosshair was on the target for 2 ticks); a hit in the critical window with the charge not yet full:"
                    + " from the tick it fills (negative). 64 charged = the most in 64 counting only the hits at"
                    + " full charge");
            for (int[] net : nets) {
                System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                System.out.printf("%-6s %-28s %9s %14s %6s %8s %16s %10s %9s %13s  %s%n", "", "profile", "attempts",
                        "per session", "P(0)", "robotic", "max 20/30/40/64", "64 charged", "flagged", "at 1st flag",
                        "indexes <=-6..+4, beyond");
                for (Object[] row : rows) {
                    Profile p = (Profile) row[0];
                    critJitter = (Double) row[1];
                    int attempts = 0;
                    int robotic = 0;
                    int flagged = 0;
                    int[] hist = new int[12];
                    int[] most = new int[windows.length];
                    int mostCharged = 0;
                    List<Integer> firsts = new ArrayList<>();
                    List<Integer> perSession = new ArrayList<>();
                    long jumps = 0;
                    long hits = 0;
                    long swings = 0;
                    int[] why = new int[3];
                    double whyYaw = 0.0;
                    for (int s = 0; s < sessions; s++) {
                        dev.prisma.ac.check.combat.SmartCritCheck[] probe = new dev.prisma.ac.check.combat.SmartCritCheck[1];
                        List<Boolean> seq = new ArrayList<>();
                        List<Boolean> charged = new ArrayList<>();
                        sessionHook = d -> probe[0] = d.getSmartCritCheck();
                        dev.prisma.ac.check.combat.SmartCritCheck.testTrace = t -> {
                            seq.add(t.startsWith("ROBOT"));
                            // the full charge of a sword with chargeMargin 0: 12 ticks
                            if (Integer.parseInt(t.substring(t.indexOf("charge=") + 7).trim()) >= 12) {
                                charged.add(t.startsWith("ROBOT"));
                            }
                        };
                        Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                        sessionHook = null;
                        dev.prisma.ac.check.combat.SmartCritCheck.testTrace = null;
                        jumps += r.jumps;
                        hits += r.attacks;
                        swings += r.misses;
                        for (int i = 0; i < 3; i++) {
                            why[i] += r.missWhy[i];
                        }
                        whyYaw += r.missYawSum;
                        int[] st = probe[0].getStats();
                        attempts += st[0];
                        perSession.add(st[0]);
                        robotic += st[1];
                        if (st[2] >= 0) {
                            firsts.add(st[2]);
                        }
                        flagged += r.flags.containsKey("smartcrit") ? 1 : 0;
                        int[] h = probe[0].getHistogram();
                        for (int i = 0; i < hist.length; i++) {
                            hist[i] += h[i];
                        }
                        for (int w = 0; w < windows.length; w++) {
                            int inWindow = 0;
                            for (int i = 0; i < seq.size(); i++) {
                                inWindow += seq.get(i) ? 1 : 0;
                                if (i >= windows[w]) {
                                    inWindow -= seq.get(i - windows[w]) ? 1 : 0;
                                }
                                if (i >= windows[w] - 1) {
                                    most[w] = Math.max(most[w], inWindow);
                                }
                            }
                        }
                        int inCharged = 0;
                        for (int i = 0; i < charged.size(); i++) {
                            inCharged += charged.get(i) ? 1 : 0;
                            if (i >= 64) {
                                inCharged -= charged.get(i - 64) ? 1 : 0;
                            }
                            if (i >= 63) {
                                mostCharged = Math.max(mostCharged, inCharged);
                            }
                        }
                    }
                    java.util.Collections.sort(firsts);
                    java.util.Collections.sort(perSession);
                    String label = p == Profile.AURA_SMARTCRIT_JITTER ? p + " " + Math.round(100 * critJitter) + "%" : p.name();
                    System.out.printf(java.util.Locale.ROOT,
                            "%-6s %-28s %9d %14s %5.1f%% %8d %16s %10d %6d/%-2d %13s  %s%n",
                            p.human ? "human" : "cheat", label, attempts,
                            perSession.get(0) + "/" + perSession.get(perSession.size() / 2) + "/"
                                    + perSession.get(perSession.size() - 1),
                            100.0 * hist[6] / Math.max(1, attempts), robotic,
                            most[0] + "/" + most[1] + "/" + most[2] + "/" + most[3], mostCharged, flagged, sessions,
                            firsts.isEmpty() ? "-" : firsts.get(0) + "/" + firsts.get(firsts.size() / 2) + "/"
                                    + firsts.get(firsts.size() - 1), java.util.Arrays.toString(hist));
                    if (p.human) {
                        // the jumps, the hits and the empty swings: a human click off the box is a swing, not an
                        // attempt; why it missed (out of reach, yaw with its mean error, pitch)
                        System.out.printf(java.util.Locale.ROOT, "%-6s %-28s jumps %d, hits %d, empty swings %d (out of"
                                        + " reach %d, yaw %d with mean error %.1f degrees, pitch %d)%n", "", "", jumps,
                                hits, swings, why[0], why[1], whyYaw / Math.max(1, why[1]), why[2]);
                    }
                }
            }
            critJitter = 0.5;
            return;
        }
        if (args.length > 0 && args[0].equals("modello")) {
            // the model of smartcrit's rule (critModelSession) for a hand that makes every jump an attempt
            // over long sessions, which the world of the bench does not give (its humans attempt on a quarter to a
            // third of their jumps): sessions flagged, the most robotic in 20/30/40/64; then the share flagged per
            // centre and sigma; then the aura with a share of one-tick delays; last a few sessions played on the
            // real SmartCritCheck, to show that the model counts as the check does.
            // ./gradlew bancoAura --args="modello 100 600 [window minRobotic]"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 100;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 600;
            int window = args.length > 3 ? Integer.parseInt(args[3]) : 64;
            int minRobotic = args.length > 4 ? Integer.parseInt(args[4]) : 58;
            System.out.println("SMARTCRIT MODEL - rule " + minRobotic + " of " + window + ", " + sessions
                    + " sessions of " + seconds + " s, one click per jump, every jump an attempt (except the clicks off"
                    + " the box); sigma 20/25/30 ms = 0.4/0.5/0.6 tick");
            System.out.printf("%-58s %6s %6s %16s %11s %s%n", "hand", "att.", "P(0)", "max 20/30/40/" + window,
                    "flagged", "at 1st flag");
            Object[][] rows = {
                    {"spazio tenuto, media 7-10, sigma 30 ms", 0, 7.0, 10.0, 0.6, 0.0},
                    {"spazio tenuto, media 7-10, sigma 25 ms", 0, 7.0, 10.0, 0.5, 0.0},
                    {"spazio tenuto, media 7-10, sigma 20 ms", 0, 7.0, 10.0, 0.4, 0.0},
                    {"spazio tenuto, centrata sul 7, sigma 30 ms", 0, 7.0, 7.0, 0.6, 0.0},
                    {"spazio tenuto, centrata sul 7, sigma 25 ms", 0, 7.0, 7.0, 0.5, 0.0},
                    {"spazio tenuto, centrata sul 7, sigma 20 ms", 0, 7.0, 7.0, 0.4, 0.0},
                    {"un salto alla volta (HUMAN_ST_CRIT), media 6.2-6.8, sigma 30 ms", 1, 6.2, 6.8, 0.6, 0.0},
                    {"spazio tenuto, media 7-10, sigma 30 ms, meta' clic fuori", 0, 7.0, 10.0, 0.6, 0.5},
                    {"spazio tenuto, centrata sul 7, sigma 25 ms, meta' clic fuori", 0, 7.0, 7.0, 0.5, 0.5}};
            for (Object[] row : rows) {
                String label = (String) row[0];
                printCritModelRow(label, sessions, critModelRow(label, (Integer) row[1], sessions, seconds,
                        (Double) row[2], (Double) row[3], (Double) row[4], 0.0, (Double) row[5], window, minRobotic));
            }
            double[] centres = {6.5, 7.0, 7.5, 8.0, 9.0};
            System.out.printf("%nspace held, sessions flagged per centre (" + (2 * sessions) + " sessions):%n%-10s",
                    "sigma");
            for (double mu : centres) {
                System.out.printf(java.util.Locale.ROOT, " %8s", "mean " + mu);
            }
            System.out.println();
            for (double sigma : new double[]{0.4, 0.5, 0.6}) {
                System.out.printf("%-10s", Math.round(sigma * 50) + " ms");
                for (double mu : centres) {
                    String label = "centro " + mu + " sigma " + sigma;
                    int[] r = critModelRow(label, 0, 2 * sessions, seconds, mu, mu, sigma, 0.0, 0.0, window, minRobotic);
                    System.out.printf(java.util.Locale.ROOT, " %7.1f%%", 100.0 * r[0] / (2 * sessions));
                }
                System.out.println();
            }
            System.out.printf("%naura on the first valid tick, target out of reach in 5%% of the jumps:%n");
            for (double late : new double[]{0.0, 0.05, 0.1, 0.2, 0.3, 0.5}) {
                String label = "aura, " + Math.round(100 * late) + "% dei colpi un tick dopo";
                printCritModelRow(label, sessions, critModelRow(label, 2, sessions, seconds, 0.0, 0.0, 0.0, late, 0.05,
                        window, minRobotic));
            }
            // the same drawn jumps on the real check: attempts, robotic and the first verdict must match
            int real = Math.min(sessions, 4);
            System.out.printf("%ncheck on the real SmartCritCheck (" + real + " sessions per row): attempts /"
                    + " robotic / at 1st flag, model -> check%n");
            Object[][] checks = {
                    {"spazio tenuto, centrata sul 7, sigma 25 ms, meta' clic fuori", 0, 7.0, 0.5, 0.0, 0.5},
                    {"spazio tenuto, media 8, sigma 30 ms", 0, 8.0, 0.6, 0.0, 0.0},
                    {"un salto alla volta, media 6.5, sigma 30 ms, meta' clic fuori", 1, 6.5, 0.6, 0.0, 0.5},
                    {"aura, 20% dei colpi un tick dopo", 2, 0.0, 0.0, 0.2, 0.05}};
            boolean same = true;
            for (Object[] row : checks) {
                String label = (String) row[0];
                int kind = (Integer) row[1];
                Random rnd = new Random(label.hashCode());
                int jumps = (int) (seconds * 20 / (kind == 1 ? 15.5 : 12.0));
                StringBuilder line = new StringBuilder();
                for (int s = 0; s < real; s++) {
                    int[][] plan = critModelSession(kind, jumps, rnd, (Double) row[2], (Double) row[3],
                            (Double) row[4], (Double) row[5]);
                    int[] index = plan[3];
                    int zeros = 0;
                    for (int v : index) {
                        zeros += v == 0 ? 1 : 0;
                    }
                    int first = critModelFirstFlag(index, window, minRobotic);
                    int[] st = critModelReal(plan, 1000L * s + kind);
                    same &= window != 64 || minRobotic != 58 || st[0] == index.length && st[1] == zeros && st[2] == first;
                    line.append(String.format("  %d/%d/%d -> %d/%d/%d", index.length, zeros, first, st[0], st[1], st[2]));
                }
                System.out.printf("%-58s%s%n", label, line);
            }
            System.out.println(same ? "model and check count the same" : "ERROR: the model does not count as the check does");
            return;
        }
        if (args.length > 0 && args[0].equals("det")) {
            // the determinism scores of every profile and network, to choose maxScore:
            // ./gradlew bancoAura --args="det 10 120 [profile prefix]"
            int sessions = args.length > 1 ? Integer.parseInt(args[1]) : 10;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            String only = args.length > 3 ? args[3] : "";
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            for (int[] net : nets) {
                System.out.printf("%n-- network %d+-%d ms --%n", net[0], net[1]);
                for (Profile p : Profile.values()) {
                    if (!p.name().startsWith(only)) {
                        continue;
                    }
                    java.util.List<Double> scores = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    java.util.List<Double> shapes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    java.util.List<Double> entropy = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    dev.prisma.ac.check.combat.AimDeterminismCheck.testScores = scores::add;
                    // the pitch score, only for the blocks where it can be judged
                    java.util.List<Double> pitch = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    dev.prisma.ac.check.combat.AimDeterminismCheck.testPitchScores = pitch::add;
                    // A: the ratio of the two KS distances (below 1 = closer to a generator than to a hand)
                    dev.prisma.ac.check.aim.AimNoiseCheck.testShapes = d -> shapes.add(d[0] / Math.max(1e-9, d[1]));
                    dev.prisma.ac.check.aim.AimNoiseCheck.testEntropy = entropy::add;
                    // rest: runs of three identical steps and one-count steps of every judged window
                    java.util.List<Double> restRuns = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    java.util.List<Double> restOnes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    dev.prisma.ac.check.aim.AimRestCheck.testWindows = w -> {
                        restRuns.add((double) w[0]);
                        restOnes.add((double) w[1]);
                    };
                    int det = 0;
                    int rest = 0;
                    int noise = 0;
                    for (int s = 0; s < sessions; s++) {
                        Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                        det += r.flags.containsKey("determinism") ? 1 : 0;
                        rest += r.flags.containsKey("rest") ? 1 : 0;
                        noise += r.flags.containsKey("noise") ? 1 : 0;
                    }
                    dev.prisma.ac.check.combat.AimDeterminismCheck.testScores = null;
                    dev.prisma.ac.check.combat.AimDeterminismCheck.testPitchScores = null;
                    dev.prisma.ac.check.aim.AimNoiseCheck.testShapes = null;
                    dev.prisma.ac.check.aim.AimNoiseCheck.testEntropy = null;
                    dev.prisma.ac.check.aim.AimRestCheck.testWindows = null;
                    System.out.printf("%-6s %-20s det %s pitch %s  KS g/e %s  entropy %s  rest runs %s one %s  flagged: det %d rest %d noise %d /%d%n",
                            p.human ? "human" : "cheat", p, spread(scores), spread(pitch), spread(shapes), spread(entropy),
                            spread(restRuns), spread(restOnes), det, rest, noise, sessions);
                }
            }
            return;
        }
        if (args.length > 0 && args[0].equals("flickstudy")) {
            // -Daura.flickStudy=true: java sim.AuraSim flickstudy SEEDS SECONDS PROFILE...
            int seeds = Integer.parseInt(args[1]);
            int seconds = Integer.parseInt(args[2]);
            for (int a = 3; a < args.length; a++) {
                Profile p = Profile.valueOf(args[a]);
                List<double[]> cases = new ArrayList<>();
                int hits = 0;
                for (int s = 0; s < seeds; s++) {
                    Result r = run(p, 4242L * (s + 1), seconds, 60, 20);
                    cases.addAll(r.flickCases);
                    hits += r.attacks;
                }
                System.out.printf("%-18s hits %6d, cases %5d (%.2f per minute)%n", p, hits, cases.size(),
                        cases.size() / (seeds * seconds / 60.0));
                for (double lim : new double[]{0.05, 0.1, 0.15, 0.2}) {
                    long n20 = cases.stream().filter(x -> x[0] >= 20.0).count();
                    long both = cases.stream().filter(x -> x[0] >= 20.0 && x[3] <= lim && x[4] <= lim).count();
                    System.out.printf("   off>=20: %d, of which toward and tail <= %.2f: %d (%.2f per minute)%n", n20, lim, both,
                            both / (seeds * seconds / 60.0));
                }
                String[] names = {"off", "rest", "len", "toward", "tail", "|o(k)|"};
                for (int c = 0; c < names.length; c++) {
                    final int cc = c;
                    double[] v = cases.stream().mapToDouble(x -> x[cc]).sorted().toArray();
                    System.out.printf("   %-7s p10 %6.2f  p50 %6.2f  p90 %6.2f  max %6.2f%n", names[c],
                            pct(v, 0.1), pct(v, 0.5), pct(v, 0.9), v.length == 0 ? Double.NaN : v[v.length - 1]);
                }
            }
            return;
        }
        if (args.length > 0 && args[0].equals("tps")) {
            // humans only, with the server below 20 TPS. Reach B and backtrack A must stay silent.
            int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 6;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            // "prima": the replica as it was before the fix, to see what the fix removes
            oldReplica = args.length > 3 && args[3].equals("prima");
            System.exit(tps(seeds, seconds) == 0 ? 0 : 1);
        }
        if (args.length > 0 && args[0].equals("umani")) {
            // long sessions of humans only: flags and suspicious blocks (the check's rule)
            int seeds = Integer.parseInt(args[1]);
            int seconds = Integer.parseInt(args[2]);
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            for (Profile p : Profile.values()) {
                if (!p.human) {
                    continue;
                }
                for (int[] net : nets) {
                    int flagged = 0;
                    int killaura = 0;
                    int blocks = 0;
                    int suspicious = 0;
                    double worstZ = -99;
                    // 0.12.1: hitflick cases below the alert too (how often a human makes the shape at all)
                    final int[] flickCases = {0};
                    dev.prisma.ac.check.combat.HitFlickCheck.testTrace = line -> flickCases[0]++;
                    for (int s = 0; s < seeds; s++) {
                        Result r = run(p, 99991L * (s + 1) + net[0], seconds, net[0], net[1]);
                        if (r.flags.containsKey("reaction")) {
                            flagged++;
                        }
                        if (r.flags.containsKey("killaura") || r.flags.containsKey("silentaura")
                                || r.flags.containsKey("switchaura") || r.flags.containsKey("hitflick")) {
                            killaura++;
                        }
                        for (double[] b : r.blocks) {
                            blocks++;
                            if (b[1] >= 5.0 && b[2] >= 0.55) {
                                suspicious++;
                            }
                            if (b[2] >= 0.55) {
                                worstZ = Math.max(worstZ, b[1]);
                            }
                        }
                    }
                    dev.prisma.ac.check.combat.HitFlickCheck.testTrace = null;
                    System.out.printf("%-14s network %3d+-%-3d  %d sessions of %d s: reaction %d, other aura %d, hitflick cases %d, suspicious blocks %d/%d, z max (share>=0.55) %.1f%n",
                            p, net[0], net[1], seeds, seconds, flagged, killaura, flickCases[0], suspicious, blocks, worstZ);
                }
            }
            return;
        }
        if (args.length > 0 && args[0].equals("regola2")) {
            // hitflick, the cases of each rule (also those below the alert) and the sessions it flags, per
            // profile and network, on the sessions of the default run (the same seeds):
            // ./gradlew bancoAura --args="regola2 20 120 [PROFILE...]" (PROFILE = start of the name, none = all)
            int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 20;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            List<String> only = java.util.Arrays.asList(args).subList(Math.min(3, args.length), args.length);
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            System.out.println("hitflick - " + seeds + " sessions of " + seconds + " s per profile and network, the same seeds"
                    + " as bancoAura; per network: rule 2 cases / rule 1 cases / sessions flagged");
            System.out.printf("%-20s %14s %14s %14s %14s%n", "profile", "15 ms", "60 ms", "150 ms", "300 ms");
            for (Profile p : Profile.values()) {
                if (!only.isEmpty() && only.stream().noneMatch(p.name()::startsWith)) {
                    continue;
                }
                StringBuilder row = new StringBuilder(String.format("%-20s", p));
                for (int[] net : nets) {
                    final int[] cases = {0, 0};
                    dev.prisma.ac.check.combat.HitFlickCheck.testTrace = line -> cases[line.startsWith("offset") ? 0 : 1]++;
                    int flagged = 0;
                    for (int s = 0; s < seeds; s++) {
                        Result r = run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                        flagged += r.flags.containsKey("hitflick") ? 1 : 0;
                    }
                    row.append(String.format(" %14s", cases[0] + "/" + cases[1] + "/" + flagged));
                }
                dev.prisma.ac.check.combat.HitFlickCheck.testTrace = null;
                System.out.println(row);
            }
            return;
        }
        if (args.length > 0 && args[0].equals("analisi")) {
            int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 10;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            analyze(seeds, seconds, 15, 3);
            analyze(seeds, seconds, 150, 50);
            return;
        }
        if (args.length > 0 && args[0].equals("b0")) {
            // aim assist: the same-tick response over the long memory, and candidate rules replayed on each
            // session (buffer +1 per suspicious block, -0.5 per clean one, flag above 2, from the 6th block)
            // ./gradlew bancoAura --args="b0 8 120"
            int seeds = args.length > 1 ? Integer.parseInt(args[1]) : 8;
            int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 120;
            // {margin, minimum z over the margin}
            double[][] rules = {{0.12, 3}, {0.12, 2.5}, {0.12, 2}, {0.10, 3}, {0.10, 2.5}, {0.08, 3}, {0.15, 2}, {0.10, 4}};
            int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
            StringBuilder head = new StringBuilder(String.format("%-6s %-20s %7s  %-20s %-20s", "", "profile", "blocks",
                    "b0 long p50/p90/max", "z(0.12) p50/p90/max"));
            for (double[] r : rules) {
                head.append(String.format(" %9s", String.format("%.2f/z%.1f", r[0], r[1])));
            }
            for (int[] net : nets) {
                System.out.printf("%n-- network %d+-%d ms --%n%s%n", net[0], net[1], head);
                for (Profile p : Profile.values()) {
                    List<Double> gains = new ArrayList<>();
                    List<Double> zs = new ArrayList<>();
                    int[] hits = new int[rules.length];
                    for (int s = 0; s < seeds; s++) {
                        List<double[]> seq = java.util.Collections.synchronizedList(new ArrayList<>());
                        dev.prisma.ac.check.combat.AimAssistCheck.testBlocks = seq::add;
                        run(p, 7777L * (s + 1) + net[0], seconds, net[0], net[1]);
                        dev.prisma.ac.check.combat.AimAssistCheck.testBlocks = null;
                        for (double[] m : seq) {
                            if (m[0] >= 6) {
                                gains.add(m[2]);
                                zs.add((m[2] - 0.12) / m[3]);
                            }
                        }
                        for (int i = 0; i < rules.length; i++) {
                            double buffer = 0.0;
                            for (double[] m : seq) {
                                if (m[0] < 6) {
                                    continue;
                                }
                                if ((m[2] - rules[i][0]) / m[3] >= rules[i][1]) {
                                    buffer += 1.0;
                                    if (buffer > 2.0) {
                                        hits[i]++;
                                        break;
                                    }
                                } else {
                                    buffer = Math.max(0.0, buffer - 0.5);
                                }
                            }
                        }
                    }
                    StringBuilder sb = new StringBuilder();
                    for (int h : hits) {
                        sb.append(String.format(" %9s", h + "/" + seeds));
                    }
                    System.out.printf("%-6s %-20s %7d  %-20s %-20s%s%n", p.human ? "human" : "cheat", p, gains.size(),
                            quantiles(gains), quantiles(zs), sb);
                }
            }
            return;
        }
        if (args.length > 0 && args[0].equals("vicino")) {
            // only the players near others who never hit anyone (NearSim)
            int failures = NearSim.verify(args.length > 1 ? Integer.parseInt(args[1]) : 12,
                    args.length > 2 ? Integer.parseInt(args[2]) : 120);
            System.out.println(failures == 0 ? "\nNEAR: ALL OK" : "\nNEAR: " + failures + " ERRORS");
            System.exit(failures == 0 ? 0 : 1);
        }
        int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 12;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 120;
        // third argument: profile prefix ("LB" = LiquidBounce plus the humans)
        int failures = verify(seeds, seconds, args.length > 2 ? args[2] : "");
        if (args.length <= 2) {
            failures += NearSim.verify(seeds, seconds);
        }
        System.out.println(failures == 0 ? "\nKILLAURA: ALL OK" : "\nKILLAURA: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }
}
