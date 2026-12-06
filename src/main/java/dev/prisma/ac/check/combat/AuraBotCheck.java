package dev.prisma.ac.check.combat;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * CHECK - Aura bot (0.12): the invisible bot that only a killaura hits.
 *
 * During the test (/bot check, /prisma test ... bot, or automatic) the
 * player's client receives a fake, invisible player above the back of
 * their head (see {@code BotTest}). The server does not know it: every hit
 * on its id arrives here from the Netty thread, before all the other
 * checks, and is cancelled.
 *
 * <h3>Why a human does not hit it</h3>
 * The vanilla client only hits the entity under the crosshair. The bot is
 * invisible, a block and a half above the eyes and half a block behind: to
 * get it under the crosshair you have to look up and backwards, and nobody
 * has a reason to do that. A killaura picks its targets by distance, all
 * around: the bot is the closest one and it gets hit.
 *
 * <h3>Every hit on the bot is classified with the REAL rotation of the hit</h3>
 * (the one of the hit's tick, see PlayerData.rotationsForAction), from every
 * possible eye height, against the box that contains ALL the positions
 * where the client may have seen the bot (ping + 700 ms, see
 * AuraBot.boxes), expanded by half a block:
 * <ul>
 *   <li><b>fuori dal mirino</b> (outside the crosshair): no ray touches that
 *       box. Impossible for a vanilla client, with any delay: it is the
 *       signature of an aura without rotations (or with rotations that are
 *       only "fake" on the client side). Weighs 1;</li>
 *   <li><b>nel vuoto</b> (into empty space): the ray passes over the bot and
 *       behind it, within reach, there is nothing real. An aura that rotates
 *       towards the target does this; a human only if they click the air
 *       right there. Weighs {@code emptyWeight} (0.4: it takes three), and
 *       ONLY if the hits into empty space are at least twice the missed
 *       swings of the test: someone who spam-clicks the sky passes over it
 *       now and then, but for every hit on the bot they throw ten into the
 *       air; an aura instead hits the bot on every attack. It does not count
 *       if the bot was in the reserve spot behind the shoulders (low
 *       ceiling): there, someone spinning around finds it in front of them;</li>
 *   <li><b>coperto</b> (covered): there is also a real player or mob on the
 *       ray. The bot was in the way of the hit of someone aiming at that: it
 *       does not count.</li>
 * </ul>
 * Alert when the buffer exceeds {@code maxBuffer} (1.0: two hits outside the
 * crosshair, or three into empty space); at most three alerts per test. The
 * rest is reported by the test to whoever launched it.
 */
public final class AuraBotCheck extends Check {

    /** How the bot gets hit. */
    public enum Hit {
        OUT_OF_VIEW,
        EMPTY,
        COVERED,
        /** Hit rotation unknown or no bot position: not judged. */
        UNKNOWN
    }

    /** Possible eye heights: standing, crouching, swimming/crawling. */
    private static final double[] EYES = {1.62, 1.27, 0.4};
    /** How much the bot is expanded to say "the crosshair went through it" (in the player's favour). */
    static final double VIEW_MARGIN = 0.5;
    /** Beyond this distance from the eyes, a real target behind the bot does not count. */
    static final double COVER_REACH = 6.0;
    /** The hit is judged anyway after this time (tick never closed). */
    private static final long MAX_WAIT_MS = 1500L;
    /** At most this many alerts per test: the rest goes into the summary. */
    private static final int MAX_FLAGS_PER_TEST = 3;

    /** A hit on the bot waiting for the rotation of its tick. */
    private static final class Pending {
        final long at;
        final int rotationSeq;
        final long clientTick;
        final double x;
        final double y;
        final double z;
        final List<double[]> bot;
        final List<double[]> others;
        final boolean overhead;
        int legacyTicks;

        Pending(long at, int rotationSeq, long clientTick, double x, double y, double z,
                List<double[]> bot, List<double[]> others, boolean overhead) {
            this.at = at;
            this.rotationSeq = rotationSeq;
            this.clientTick = clientTick;
            this.x = x;
            this.y = y;
            this.z = z;
            this.bot = bot;
            this.others = others;
            this.overhead = overhead;
        }
    }

    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    /** Test in progress (the signals of all players pass through here: exit immediately). */
    private volatile boolean testing;
    /** During the test: arm swings, hits on real entities, hits on the bot. */
    private int swings;
    private int realAttacks;
    private int botHits;
    private int outOfView;
    private int empty;
    private int covered;
    private int unknown;
    private int flagsThisTest;

    public AuraBotCheck(PlayerData data) {
        super(data, "Combat", "aurabot");
    }

    /** Start of a test: counts and buffer from zero (main thread). */
    public synchronized void beginTest() {
        pending.clear();
        swings = 0;
        realAttacks = 0;
        botHits = 0;
        outOfView = 0;
        empty = 0;
        covered = 0;
        unknown = 0;
        flagsThisTest = 0;
        buffer = 0.0;
        testing = true;
    }

    /**
     * End of the test: judges the hits still waiting and returns
     * {outside the crosshair, into empty space, covered, not judgeable, missed swings}.
     */
    public synchronized int[] endTest() {
        while (!pending.isEmpty()) {
            judge(pending.pollFirst());
        }
        testing = false;
        return counts();
    }

    /** The counts so far: {outside, empty space, covered, not judgeable, missed swings}. */
    public synchronized int[] counts() {
        return new int[]{outOfView, empty, covered, unknown, airSwings()};
    }

    /** Swings that hit nothing (neither a real entity nor the bot). */
    private int airSwings() {
        return Math.max(0, swings - realAttacks - botHits);
    }

    /**
     * Netty thread: hit on the bot (INTERACT_ENTITY ATTACK with its id), before
     * the tick's movement. The player's position and the boxes are captured
     * now; the rotation arrives with the movement.
     */
    /** The test bot as this check reads it (staff.test.AuraBot implements it). */
    public interface Bot {
        /** The boxes the client showed the bot in, between the two times (ms). */
        List<double[]> boxes(long from, long to);

        /** The bot stayed only above the player's head in that time. */
        boolean overheadOnly(long from, long to);

        /** The boxes of the other entities near the bot. */
        List<double[]> others();

        /** The bot's entity id (it exists only in this client). */
        int entityId();

        /** The player hit the bot (Netty thread). */
        void onHit(com.github.retrooper.packetevents.protocol.player.User user, long now);
    }

    public void onBotAttack(Bot bot) {
        long now = dev.prisma.ac.util.Clock.millis();
        int ping = Math.max(0, data.getTransactionPing());
        List<double[]> botBoxes = bot.boxes(now - window(ping), now);
        boolean overhead = bot.overheadOnly(now - window(ping), now);
        List<double[]> others = new ArrayList<>(bot.others());
        for (List<double[]> boxes : data.getEntityView().candidates().values()) {
            for (double[] b : boxes) {
                others.add(inflate(b, 0.2));
            }
        }
        Pending hit = new Pending(now, data.getRotationSeq(), data.getClientTick(),
                data.getLastX(), data.getLastY(), data.getLastZ(), botBoxes, others, overhead);
        synchronized (this) {
            botHits++;
            pending.addLast(hit);
            while (pending.size() > 40) {
                judge(pending.pollFirst());
            }
        }
    }

    /** true while the test bot exists in this player's client (droppedattack skips those ticks). */
    public boolean isTesting() {
        return testing;
    }

    @Override
    public void onPacketSignal(PacketSignal signal) {
        if (!testing) {
            return;
        }
        PacketSignal.Type type = signal.getType();
        if (type == PacketSignal.Type.SWING || type == PacketSignal.Type.ATTACK) {
            synchronized (this) {
                if (type == PacketSignal.Type.SWING) {
                    swings++;
                } else {
                    realAttacks++;
                }
            }
            return;
        }
        if (type != PacketSignal.Type.TICK_END && type != PacketSignal.Type.LEGACY_TICK) {
            return;
        }
        synchronized (this) {
            if (pending.isEmpty()) {
                return;
            }
            long now = dev.prisma.ac.util.Clock.millis();
            Iterator<Pending> it = pending.iterator();
            while (it.hasNext()) {
                Pending p = it.next();
                // 1.21.2+: at tick end the rotation of the hit has arrived.
                // Before: the movement AFTER the one of the hit is needed (the second
                // movement packet), to get the "after" rotation.
                boolean ready = type == PacketSignal.Type.TICK_END
                        || ++p.legacyTicks >= 2
                        || now - p.at > MAX_WAIT_MS;
                if (ready) {
                    it.remove();
                    judge(p);
                }
            }
        }
    }

    /** Called with the lock held. */
    private void judge(Pending p) {
        List<float[]> rotations = data.rotationsForAction(p.rotationSeq, p.clientTick);
        Hit hit = classify(p.x, p.y, p.z, rotations, p.bot, p.others, p.overhead);
        data.debug(dev.prisma.ac.gui.Lang.t("&7aurabot: colpo al bot -> ", "&7aurabot: hit on the bot -> ") + hit);
        switch (hit) {
            case OUT_OF_VIEW:
                outOfView++;
                flag(1.0, dev.prisma.ac.gui.Lang.t("colpito il bot invisibile fuori dal mirino (", "hit the invisible bot out of view (") + outOfView + dev.prisma.ac.gui.Lang.t(" volte)", " times)"));
                break;
            case EMPTY:
                empty++;
                if (effectiveEmpty(empty, airSwings()) > 0) {
                    flag(setting("emptyWeight", 0.4), dev.prisma.ac.gui.Lang.t("colpito il bot invisibile mirando il vuoto (", "hit the invisible bot while aiming at nothing (") + empty
                            + dev.prisma.ac.gui.Lang.t(" volte, ", " times, ") + airSwings() + dev.prisma.ac.gui.Lang.t(" swing a vuoto)", " air swings)"));
                }
                break;
            case COVERED:
                covered++;
                break;
            default:
                unknown++;
                break;
        }
    }

    private void flag(double weight, String info) {
        if (!isEnabled() || flagsThisTest >= MAX_FLAGS_PER_TEST) {
            return;
        }
        double before = buffer;
        increaseBuffer(weight, setting("maxBuffer", 1.0), info);
        if (buffer < before + weight - 1.0e-9) {
            flagsThisTest++;
        }
    }

    /**
     * The heart of the check, stateless: where was the hit going?
     *
     * @param x,y,z     player's feet at the start of the hit's tick
     * @param rotations possible rotations of the hit {yaw, pitch}
     * @param botBoxes  bot hitboxes the client could have had in front of it
     * @param others    hitboxes (already expanded) of real players and mobs
     */
    public static Hit classify(double x, double y, double z, List<float[]> rotations,
                               List<double[]> botBoxes, List<double[]> others, boolean overheadOnly) {
        Hit hit = classify(x, y, z, rotations, botBoxes, others);
        // Bot in the reserve spot behind the shoulders (low ceiling): someone spinning around
        // while clicking can find it under the crosshair. Only
        // "fuori dal mirino" (outside the crosshair) counts, which stays impossible.
        return hit == Hit.EMPTY && !overheadOnly ? Hit.UNKNOWN : hit;
    }

    public static Hit classify(double x, double y, double z, List<float[]> rotations,
                               List<double[]> botBoxes, List<double[]> others) {
        if (rotations == null || rotations.isEmpty() || botBoxes == null || botBoxes.isEmpty()) {
            return Hit.UNKNOWN;
        }
        boolean aimed = false;
        boolean cover = false;
        for (float[] rotation : rotations) {
            double[] look = HitboxMath.look(rotation[0], rotation[1]);
            for (double eye : EYES) {
                double ey = y + eye;
                boolean onBot = false;
                for (double[] b : botBoxes) {
                    if (HitRaycast.rayBoxEntry(x, ey, z, look[0], look[1], look[2], inflate(b, VIEW_MARGIN)) >= 0.0) {
                        onBot = true;
                        break;
                    }
                }
                if (!onBot) {
                    continue;
                }
                aimed = true;
                for (double[] o : others) {
                    double t = HitRaycast.rayBoxEntry(x, ey, z, look[0], look[1], look[2], o);
                    if (t >= 0.0 && t <= COVER_REACH) {
                        cover = true;
                        break;
                    }
                }
            }
        }
        if (!aimed) {
            return Hit.OUT_OF_VIEW;
        }
        return cover ? Hit.COVERED : Hit.EMPTY;
    }

    /**
     * How far back to look at the bot's positions (ms): the ping, the 3
     * interpolation ticks and a wide margin for a jittery network
     * (a delay 300 ms beyond the measured ping is not enough to cause a mistake).
     */
    public static long window(int ping) {
        return Math.max(800L, ping + 700L);
    }

    /**
     * The verdict of a test: 2 = SOSPETTO (suspicious; the same count that
     * triggers the default alert: two outside the crosshair, one outside and one
     * into empty space, or three into empty space), 1 = DUBBIO (doubtful; a single hit), 0 = nothing.
     */
    /**
     * The hits into empty space that count: all of them if they are at least twice the missed
     * swings, otherwise none (spam-clicking the air: the bot happens to be there).
     */
    public static int effectiveEmpty(int empty, int airSwings) {
        return empty >= 2 * airSwings ? empty : 0;
    }

    public static int verdict(int outOfView, int empty) {
        if (outOfView >= 2 || (outOfView >= 1 && empty >= 1) || empty >= 3) {
            return 2;
        }
        return outOfView + empty >= 1 ? 1 : 0;
    }

    public static double[] inflate(double[] b, double m) {
        return new double[]{b[0] - m, b[1] - m, b[2] - m, b[3] + m, b[4] + m, b[5] + m};
    }
}
