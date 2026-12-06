package dev.prisma.ac.check.movement;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Mount speed (0.12): horses, donkeys, mules, skeleton and zombie
 * horses, camels.
 *
 * <h3>The hole</h3>
 * Whoever rides a horse sends the server the horse's position, and the vanilla
 * server accepts it as long as it does not exceed 10 blocks in a tick. The
 * "EntitySpeed" modules of cheat clients give the horse whatever speed they
 * want; boatfly and nosaddle did not look at it.
 *
 * <h3>The limit</h3>
 * A ridden horse accelerates like any entity on the ground: per tick it gains
 * {@code speed * 0.216 / friction^3} and keeps {@code friction * 0.91}
 * of its velocity. At steady state it covers {@code speed / (1 - 0.91 * friction)}
 * per tick: 2.20 times the MOVEMENT_SPEED attribute on normal ground, 2.23 on
 * blue ice (on ice it accelerates slowly but brakes very little). Jumping on a
 * horse adds up to 0.4 blocks forward, and on ice the momentum
 * lasts. So, over the average of one second:
 * <pre>
 *   limit = speed x groundFactor x tolerance + margin
 *           (+ iceBonus on ice, + jumpBonus after a jump)
 * </pre>
 * The speed is the real attribute of THAT horse (from 0.1125 to 0.3375 for
 * normal horses, plus potions and plugins), the maximum over the last second
 * and a half. Wide on purpose: it catches EntitySpeed from 1.5x upward, and it does
 * not accuse someone who gallops on ice while jumping.
 *
 * <h3>When it stays silent</h3>
 * Right after mounting, when pushed by the server (hits, explosions, wind charges),
 * corrected or teleported by the server, in water; with the camel for two
 * seconds after the dash. The other mounts (pigs, striders, happy ghasts,
 * nautiluses) and boats are not covered: they have their own rules (boatfly for boats).
 */
public final class MountSpeedCheck extends Check {

    // ---- from the main thread (mount sampler) ----
    private volatile int sampledMount = -1;
    private volatile boolean supported;
    private volatile boolean camel;
    private volatile double speedAttr;
    private volatile long sampledAt;
    private volatile long iceAt = -100_000L;
    private volatile long waterAt = -100_000L;
    // ---- from the Netty thread ----
    private volatile long lastJumpAt = -100_000L;

    private int mountId = -1;
    private boolean has;
    private double lastX;
    private double lastZ;
    private long lastTick;
    private final double[] dist = new double[64];
    private final int[] ticks = new int[64];
    private int head;
    private int count;

    private volatile double worstRatio;

    public MountSpeedCheck(PlayerData data) {
        super(data, "Movement", "mountspeed");
    }

    /**
     * Main thread, every two ticks: the mount being ridden. {@code speed} =
     * MOVEMENT_SPEED attribute (already with the recent maximum), {@code ice} = on
     * ice, {@code water} = in water.
     */
    public void sample(int entityId, boolean supportedType, boolean isCamel, double speed, boolean ice,
                       boolean water, long now) {
        sampledMount = entityId;
        supported = supportedType;
        camel = isCamel;
        speedAttr = speed;
        if (ice) {
            iceAt = now;
        }
        if (water) {
            waterAt = now;
        }
        sampledAt = now;
    }

    /** Netty thread: the player presses jump on the horse (camel dash). */
    public void onMountJump(long now) {
        lastJumpAt = now;
    }

    /** Netty thread: the position of the mount the client is riding. */
    public void onVehicleMove(double x, double z) {
        long now = Clock.millis();
        long tick = data.getClientTick();
        int mount = data.getContext().vehicleId;
        if (!has || mount != mountId) {
            reset(x, z, tick, mount);
            return;
        }
        int dt = data.supportsTickEnd() && data.isModernClient() ? (int) Math.max(1L, Math.min(20L, tick - lastTick))
                : 1;
        double d = Math.hypot(x - lastX, z - lastZ);
        lastX = x;
        lastZ = z;
        lastTick = tick;
        if (d > 10.0 || !judgeable(now)) {
            count = 0; // teleport or a moment that cannot be judged: the average restarts
            return;
        }
        dist[head] = d;
        ticks[head] = dt;
        head = (head + 1) % dist.length;
        int window = (int) Math.max(5, Math.min(dist.length, setting("windowTicks", 20.0)));
        count = Math.min(count + 1, dist.length);
        double sumD = 0.0;
        int sumT = 0;
        int taken = 0;
        for (int k = 1; k <= count && sumT < window; k++) {
            int i = (head - k + dist.length) % dist.length;
            sumD += dist[i];
            sumT += ticks[i];
            taken++;
        }
        if (sumT < window) {
            return;
        }
        double average = sumD / sumT;
        double limit = limit(now);
        worstRatio = Math.max(worstRatio, average / limit);
        if (average > limit) {
            count = 0; // a whole new second before the next judgment
            increaseBuffer(1.0, setting("maxBuffer", 3.0), (camel ? dev.prisma.ac.gui.Lang.t("cammello", "camel") : dev.prisma.ac.gui.Lang.t("cavallo", "horse")) + dev.prisma.ac.gui.Lang.t(" a ", " at ")
                    + MathUtil.round(average, 3) + dev.prisma.ac.gui.Lang.t(" blocchi/tick di media su ", " blocks/tick on average over ") + sumT + dev.prisma.ac.gui.Lang.t(" tick (massimo ", " tick (max ")
                    + MathUtil.round(limit, 3) + dev.prisma.ac.gui.Lang.t(" con velocita' ", " with speed ") + MathUtil.round(speedAttr, 4) + ")");
        } else {
            decreaseBuffer(setting("reward", 0.02) * taken / window);
        }
    }

    /** The limit of the per-tick average, right now. */
    double limit(long now) {
        double limit = speedAttr * setting("groundFactor", 2.25) * setting("tolerance", 1.15)
                + setting("margin", 0.05);
        if (now - iceAt < 1500L) {
            limit += setting("iceBonus", 0.45);
        }
        if (now - lastJumpAt < 1500L) {
            limit += setting("jumpBonus", 0.25);
        }
        return limit;
    }

    private boolean judgeable(long now) {
        if (!isEnabled() || !supported || sampledMount != mountId || now - sampledAt > 1000L) {
            return false;
        }
        MovementContext c = data.getContext();
        if (c.vehicleControl != MovementContext.CONTROL_YES || data.recentlyTeleported()) {
            return false;
        }
        if (now - c.vehiclePushedAt < 1500L || now - c.vehicleCorrectedAt < 1000L
                || now - c.vehicleMountedAt < 1000L || now - waterAt < 1000L) {
            return false;
        }
        return !(camel && now - lastJumpAt < 2000L);
    }

    private void reset(double x, double z, long tick, int mount) {
        has = true;
        mountId = mount;
        lastX = x;
        lastZ = z;
        lastTick = tick;
        count = 0;
    }

    /** For /prisma info and the bench: the worst average/limit ratio seen. */
    public double getWorstRatio() {
        return worstRatio;
    }
}
