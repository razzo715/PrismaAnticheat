package dev.prisma.ac.staff.test;

import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerHurtAnimation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.12: the bot of the aurabot test, seen by all threads.
 *
 * The bot is a fake player that exists ONLY in the client of the player
 * under test: the server does not know it, the other players do not
 * receive it. {@link BotTest} moves it from the main thread; the Netty
 * thread looks it up here on every hit (INTERACT_ENTITY with its id) and
 * the tick loop uses it for pushes.
 *
 * It keeps the positions sent to the client with the send time: the client
 * draws it where it had been sent one ping ago, and on top of that slides
 * it over 3 ticks towards the new position. Whoever judges a hit takes ALL
 * the positions of that period (the benefit of the doubt goes to the player).
 */
public final class AuraBot implements dev.prisma.ac.check.combat.AuraBotCheck.Bot {

    /** The active bots, per player under test. */
    private static final Map<UUID, AuraBot> ACTIVE = new ConcurrentHashMap<>();

    /** Width and height of the hitbox of a standing player. */
    public static final double WIDTH = 0.6;
    public static final double HEIGHT = 1.8;

    /** Positions kept (3 seconds): enough for every judgeable ping. */
    private static final int HISTORY = 60;
    /** Vanilla invulnerability after a hit: one animation every half second. */
    private static final long HURT_EVERY_MS = 500L;

    /** That player's bot, null if they are not under test. From any thread. */
    public static AuraBot of(UUID target) {
        return target == null || ACTIVE.isEmpty() ? null : ACTIVE.get(target);
    }

    static void register(UUID target, AuraBot bot) {
        ACTIVE.put(target, bot);
    }

    static void unregister(UUID target, AuraBot bot) {
        ACTIVE.remove(target, bot);
    }

    private final int entityId;
    private final UUID uuid;
    private final String name;
    /** 0.12.1: UUID, name and skin of a real, distant player (see BotGuardListener). */
    private volatile boolean borrowed;
    /** 0.12.1: why the test must be cancelled (the real player arrived or left), null if everything is fine. */
    private volatile String conflict;
    /** {x, feet, z, send time, 1 = above the head}; oldest first. */
    private final ArrayDeque<double[]> sent = new ArrayDeque<>();
    /** Hitboxes of nearby real mobs and players (already expanded), from the main thread. */
    private volatile List<double[]> others = new ArrayList<>();
    private volatile float yaw;
    private volatile long lastHurt;

    /** Public for the bench (bancoBot); in game only BotTest creates it. */
    public AuraBot(int entityId, UUID uuid, String name) {
        this.entityId = entityId;
        this.uuid = uuid;
        this.name = name;
    }

    @Override
    public int entityId() {
        return entityId;
    }

    /** true if the bot uses the identity of a real player (no entry of its own in the player list). */
    public boolean borrowed() {
        return borrowed;
    }

    void setBorrowed(boolean borrowed) {
        this.borrowed = borrowed;
    }

    /** From any thread: the test cannot continue (the first reason wins). */
    public void conflict(String why) {
        if (conflict == null) {
            conflict = why;
        }
    }

    String conflictReason() {
        return conflict;
    }

    public UUID uuid() {
        return uuid;
    }

    public String name() {
        return name;
    }

    /** The main thread sent this position (feet) to the client. Public for the bench. */
    public synchronized void recordSent(double x, double y, double z, float yaw, long millis, boolean overhead) {
        sent.addLast(new double[]{x, y, z, millis, overhead ? 1.0 : 0.0});
        while (sent.size() > HISTORY) {
            sent.pollFirst();
        }
        this.yaw = yaw;
    }

    /**
     * Where the client may have the bot between {@code from} and {@code to} (ms):
     * ONE box that contains the hitbox of all the positions sent in
     * that period and of the last one sent before it (the client may still
     * be standing there).
     *
     * The client does not jump from one position to the next: every tick it
     * covers a third of the way towards the last one received, and if a new
     * one arrives halfway it cuts the curve. The point it draws is always an
     * average of the received positions, so it lies inside this box, whatever
     * the delay of each packet. On the bench, with single points and halfway
     * points, a bot circling around someone spinning in place with 300 +/- 150
     * ms of ping ended up "fuori dal mirino" (outside the crosshair) even for
     * a human; with the box never.
     *
     * @return a list with one box, empty if there is nothing
     */
    @Override
    public synchronized List<double[]> boxes(long from, long to) {
        double[] hull = null;
        double[] before = null;
        for (double[] p : sent) {
            if (p[3] < from) {
                before = p;
            } else if (p[3] <= to) {
                hull = grow(hull, p);
            }
        }
        if (before != null) {
            hull = grow(hull, before);
        }
        List<double[]> out = new ArrayList<>(1);
        if (hull != null) {
            out.add(hull);
        }
        return out;
    }

    private static double[] grow(double[] hull, double[] p) {
        double[] b = box(p[0], p[1], p[2]);
        if (hull == null) {
            return b;
        }
        for (int i = 0; i < 3; i++) {
            hull[i] = Math.min(hull[i], b[i]);
            hull[i + 3] = Math.max(hull[i + 3], b[i + 3]);
        }
        return hull;
    }

    /**
     * true if in that period the bot was always above the head. If it passed
     * through the reserve spot behind the shoulders, a human spinning around
     * could find it under the crosshair: the "nel vuoto" (into empty space)
     * hits do not count.
     */
    @Override
    public synchronized boolean overheadOnly(long from, long to) {
        double[] before = null;
        for (double[] p : sent) {
            if (p[3] < from) {
                before = p;
            } else if (p[3] <= to && p[4] < 0.5) {
                return false;
            }
        }
        return before == null || before[4] >= 0.5;
    }

    /**
     * Can the bot touch the player with feet at (x, y, z)? The client
     * pushes away whoever it touches: needed by the movement engine, which
     * for that tick must accept a push like that of a real player.
     */
    public synchronized boolean mayPush(double x, double y, double z, long now, long windowMs) {
        for (double[] p : sent) {
            if (now - p[3] > windowMs) {
                continue;
            }
            if (Math.abs(p[0] - x) < 1.2 && Math.abs(p[2] - z) < 1.2 && Math.abs(p[1] - y) < 2.1) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<double[]> others() {
        return others;
    }

    void setOthers(List<double[]> others) {
        this.others = others;
    }

    /**
     * Hit (Netty thread): the hit animation as on a real player. A bot
     * that never reacts can be recognized: some cheats stop hitting whoever
     * does not "take" the hits.
     */
    @Override
    public void onHit(User user, long now) {
        if (user == null || now - lastHurt < HURT_EVERY_MS) {
            return;
        }
        lastHurt = now;
        try {
            user.sendPacketSilently(new WrapperPlayServerHurtAnimation(entityId, yaw));
        } catch (Throwable ignored) {
            // client too old for the animation: nothing
        }
    }

    // ------------------------------------------------------------------
    //  Geometry (without Bukkit: the bench uses it too)
    // ------------------------------------------------------------------

    /** Hitbox {minX, minY, minZ, maxX, maxY, maxZ} of a player with feet there. */
    public static double[] box(double x, double y, double z) {
        return new double[]{x - WIDTH / 2.0, y, z - WIDTH / 2.0, x + WIDTH / 2.0, y + HEIGHT, z + WIDTH / 2.0};
    }

    /**
     * One step of the orbit: the bot's angle (degrees, like Minecraft's
     * yaw) approaches the desired one by at most {@code maxStep}.
     * The bot circles around the player instead of cutting through the
     * middle: the chord between two steps stays far from the player even
     * while the client interpolates it.
     */
    public static double orbitStep(double current, double wanted, double maxStep) {
        double diff = wrap(wanted - current);
        if (Math.abs(diff) <= maxStep) {
            return wanted;
        }
        return current + Math.signum(diff) * maxStep;
    }

    /**
     * The bot's feet at angle {@code angle} (degrees, like the yaw: the
     * view with a given yaw points towards (-sin, cos)), {@code radius} blocks
     * horizontally from the player's feet and {@code height} higher.
     * Behind the shoulders = yaw + 180.
     */
    public static double[] at(double cx, double cy, double cz, double angle, double radius, double height) {
        double rad = Math.toRadians(angle);
        return new double[]{cx - Math.sin(rad) * radius, cy + height, cz + Math.cos(rad) * radius};
    }

    /**
     * The yaw the player will have when the client draws the bot. The
     * bot leaves now, arrives in half a ping and slides over 3 ticks, and the
     * server's yaw is already half a ping old: someone spinning around at
     * constant speed would find it in front of them. It is anticipated by the
     * rotation speed (degrees per tick, average of the last ticks) for that
     * delay, at most half a turn.
     */
    public static double leadYaw(double yaw, double rate, int ping) {
        double lead = rate * (Math.max(0, ping) + 150.0) / 50.0;
        return yaw + Math.max(-180.0, Math.min(180.0, lead));
    }

    /**
     * The same for the position: where the feet will be when the client
     * draws the bot, with the average velocity (blocks per tick) for the
     * same delay, at most 3 blocks. Without it, someone walking backwards
     * while looking up finds the bot (left behind) in front of them.
     */
    public static double[] leadPosition(double x, double z, double vx, double vz, int ping) {
        double ticks = (Math.max(0, ping) + 150.0) / 50.0;
        double dx = vx * ticks;
        double dz = vz * ticks;
        double length = Math.hypot(dx, dz);
        if (length > 3.0) {
            dx *= 3.0 / length;
            dz *= 3.0 / length;
        }
        return new double[]{x + dx, z + dz};
    }

    /** Angle in [-180, 180). */
    public static double wrap(double degrees) {
        double d = degrees % 360.0;
        if (d >= 180.0) {
            d -= 360.0;
        } else if (d < -180.0) {
            d += 360.0;
        }
        return d;
    }
}
