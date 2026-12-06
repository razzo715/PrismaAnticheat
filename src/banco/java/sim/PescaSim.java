package sim;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.world.AutoFishCheck;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TransactionTracker;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

/**
 * Bench for AutoFish (AutoFishCheck): one bite after another for the same player, with the server, the
 * network both ways and the client's frames and ticks simulated.
 *
 * <p>Server: ticks of 50 ms (slow server: 55-90 ms of work, 3% spikes of 200-500 ms). The fish is LURED, swims for
 * 20-80 ticks, bites (BITE: marked PING, splash sound right away, the bobber data at the end of the tick) and stays
 * on for 20-40 ticks (FAILED_ATTEMPT). A pull is handled by the main thread when the tick's work is over: before the
 * bite tick = empty rod (REEL_IN), inside the nibble = catch, after it = missed.
 *
 * <p>Network: one-way latency + jitter, 0.5% of the packets 200-600 ms late, TCP order kept. Two packets sent close
 * together on the same connection (PING then bobber data, PONG and pull) share most of the trip: the second one adds
 * at most a fifth of the jitter.
 *
 * <p>Client: frames (50-240 fps; low FPS = 15-30 fps with 2% frames frozen for 150-800 ms). Each frame first handles
 * the packets (the PONG goes out here, after the ticks counted so far), then runs the ticks that are due (10 at most,
 * the rest are dropped). A click is read at the end of its frame and used by the first tick of a later frame: the
 * pull goes out from that tick.
 *
 * <p>Players:
 * <ul>
 *   <li>UMANO: reacts to the splash (sound) or to the bobber going down (picture), 220-320 ms median, lapses,
 *       3-8% early pulls (100-1500 ms before), 3% missed bites;</li>
 *   <li>UMANO_ALLENATO: 170-200 ms, narrow spread, 2% early, 1% missed;</li>
 *   <li>UMANO_ANTICIPA: pulls on the wake of the fish reaching the bobber (80% of the bites), offset -20..+60 ms,
 *       spread 40-80 ms; PRECISO: always a bit late (+40..+120 ms) with a spread of 25-45 ms;</li>
 *   <li>TASTO_TENUTO: use key held (the rod is cast and pulled every 4 ticks: never a bite);</li>
 *   <li>FARM_AFK: vanilla AFK fish farm. The use key is held on a note block (the block takes the use). The bite moves
 *       the bobber onto a pressure plate and an iron trapdoor closes over the note block 2-5 server ticks later
 *       (fixed per player, one tick more or less on half the bites). The held use, every 4 client ticks on a grid
 *       of its own, then goes past the trapdoor to the rod. After the catch, while the trapdoor is still closed, the
 *       rod is cast again, 0-2 times pulled in empty and cast again. _10FPS: the window left alone (inactivity
 *       limit of the client, 10 fps); _SERVER_LENTO;</li>
 *   <li>AUTO_*: a module that sees the bite (from the sound, or from the bobber data: half the players each) and
 *       pulls in the first tick after it, or after a fixed delay, or after a random delay of 0-10 ticks;</li>
 *   <li>*_SERVER_LENTO, *_FPS_BASSI, *_VECCHIO (client without END TICK, before 1.21.2).</li>
 * </ul>
 * For each kind and network: share of players flagged and the median number of bites before the first flag. Then
 * the most pulls on one tick count seen in a window of reactions only ("same", the margin of the humans to
 * sameNeed), the highest buffer the check reached after a bite ("buffer", the margin to maxBuffer), and how the
 * pulls went over all networks: early (E), missed (M), skipped as a frozen client (S), reaction in ticks; for the
 * old clients the share of pulls within legacyFastMs (L).
 *
 * <p>Settings: -Dpesca.set="key=value,key=value;key=value" runs the bench once per set (';' between sets) with
 * those values in checks.autofish; an empty set = the values in the code.
 *
 * Usage: PescaSim [players per kind and network] [bites per player]
 */
public final class PescaSim {

    private PescaSim() {
    }

    enum Style { REACT, TRAINED, ANTICIPATE, PRECISE, HOLD, FARM, MODULE }

    enum Kind {
        UMANO(Style.REACT), UMANO_ALLENATO(Style.TRAINED), UMANO_ANTICIPA(Style.ANTICIPATE),
        UMANO_PRECISO(Style.PRECISE), TASTO_TENUTO(Style.HOLD),
        FARM_AFK(Style.FARM), FARM_AFK_10FPS(Style.FARM, false, false, false, true),
        FARM_AFK_SERVER_LENTO(Style.FARM, true, false, false),
        UMANO_SERVER_LENTO(Style.REACT, true, false, false), PRECISO_SERVER_LENTO(Style.PRECISE, true, false, false),
        ALLENATO_FPS_BASSI(Style.TRAINED, false, true, false), PRECISO_FPS_BASSI(Style.PRECISE, false, true, false),
        ALLENATO_VECCHIO(Style.TRAINED, false, false, true), ANTICIPA_VECCHIO(Style.ANTICIPATE, false, false, true),
        PRECISO_VECCHIO(Style.PRECISE, false, false, true),
        AUTO_0(0, 0), AUTO_FISSO_3(3, 3), AUTO_FISSO_5(5, 5), AUTO_FISSO_10(10, 10), AUTO_CASUALE_0_10(0, 10),
        AUTO_0_SERVER_LENTO(0, 0, true, false, false), AUTO_0_FPS_BASSI(0, 0, false, true, false),
        AUTO_FISSO_5_FPS_BASSI(5, 5, false, true, false), AUTO_0_VECCHIO(0, 0, false, false, true),
        AUTO_FISSO_5_VECCHIO(5, 5, false, false, true);

        final Style style;
        final int dMin;
        final int dMax;
        final boolean slow;
        final boolean lowFps;
        final boolean legacy;
        /** The window is left alone: the client limits itself to 10 fps (inactivity limit, 1.21.2+). */
        final boolean idle;

        Kind(Style style) {
            this(style, false, false, false);
        }

        Kind(Style style, boolean slow, boolean lowFps, boolean legacy) {
            this(style, slow, lowFps, legacy, false);
        }

        Kind(Style style, boolean slow, boolean lowFps, boolean legacy, boolean idle) {
            this.style = style;
            this.dMin = 0;
            this.dMax = 0;
            this.slow = slow;
            this.lowFps = lowFps;
            this.legacy = legacy;
            this.idle = idle;
        }

        Kind(int dMin, int dMax) {
            this(dMin, dMax, false, false, false);
        }

        Kind(int dMin, int dMax, boolean slow, boolean lowFps, boolean legacy) {
            this.style = Style.MODULE;
            this.dMin = dMin;
            this.dMax = dMax;
            this.slow = slow;
            this.lowFps = lowFps;
            this.legacy = legacy;
            this.idle = false;
        }

        boolean human() {
            return style != Style.MODULE;
        }
    }

    /** Outcomes as the bench sees them (for the summary only; the check decides on its own). */
    static final int EARLY = -1;
    static final int MISSED = -2;
    static final int LEGACY_FAST = -3;
    static final int LEGACY_SLOW = -4;
    static final int SKIPPED = -5;
    static final int NONE = -6;

    static final class Player {
        final Kind kind;
        int latency;
        int jitter;
        double fps;
        double stallChance;
        double stallMin;
        double stallMax;
        double median;
        double sigma;
        double lapse;
        double early;
        double miss;
        boolean sound;
        double anticipate;
        double mu;
        double sd;
        boolean dataCue;
        /** FARM: server ticks from the bite to the trapdoor over the note block (bobber, plate, redstone). */
        int farmDelay;

        Player(Kind kind) {
            this.kind = kind;
        }
    }

    static double u(Random r, double a, double b) {
        return a + (b - a) * r.nextDouble();
    }

    static Player player(Kind kind, Random r, int[] net) {
        Player p = new Player(kind);
        p.latency = net[0];
        p.jitter = net[1];
        if (kind.lowFps) {
            p.fps = u(r, 15, 30);
            p.stallChance = 0.02;
            p.stallMin = 150;
            p.stallMax = 800;
        } else if (kind.idle) {
            p.fps = u(r, 9.5, 10.5);
            p.stallChance = 0.001;
            p.stallMin = 150;
            p.stallMax = 400;
        } else {
            p.fps = u(r, 50, 240);
            p.stallChance = 0.001;
            p.stallMin = 80;
            p.stallMax = 250;
        }
        switch (kind.style) {
            case REACT -> {
                p.median = u(r, 220, 320);
                p.sigma = 0.25;
                p.lapse = 0.10;
                p.early = u(r, 0.03, 0.08);
                p.miss = 0.03;
                p.sound = r.nextDouble() < 0.7;
            }
            case TRAINED -> {
                p.median = u(r, 170, 200);
                p.sigma = 0.15;
                p.lapse = 0.05;
                p.early = 0.02;
                p.miss = 0.01;
                p.sound = r.nextDouble() < 0.9;
            }
            case ANTICIPATE -> {
                p.anticipate = 0.8;
                p.mu = u(r, -20, 60);
                p.sd = u(r, 40, 80);
                p.median = u(r, 200, 260);
                p.sigma = 0.2;
                p.lapse = 0.05;
                p.early = 0.02;
                p.miss = 0.01;
                p.sound = r.nextDouble() < 0.8;
            }
            case PRECISE -> {
                p.anticipate = 0.9;
                p.mu = u(r, 40, 120);
                p.sd = u(r, 25, 45);
                p.median = u(r, 180, 220);
                p.sigma = 0.15;
                p.lapse = 0.05;
                p.early = 0.01;
                p.miss = 0.005;
                p.sound = r.nextDouble() < 0.9;
            }
            case MODULE -> p.dataCue = r.nextBoolean();
            case FARM -> p.farmDelay = 2 + r.nextInt(4);
            default -> {
            }
        }
        return p;
    }

    /** One-way trip of the first packet of a burst. */
    static double trip(Player p, Random r) {
        return p.latency + u(r, 0, p.jitter) + spike(r);
    }

    /** What a packet sent a few ms after another on the same connection adds to that one's trip. */
    static double extra(Player p, Random r) {
        return u(r, 0, p.jitter * 0.2) + spike(r);
    }

    static double spike(Random r) {
        return r.nextDouble() < 0.005 ? u(r, 200, 600) : 0.0;
    }

    static double frame(Player p, Random r) {
        if (r.nextDouble() < p.stallChance) {
            return u(r, p.stallMin, p.stallMax);
        }
        return 1000.0 / p.fps * u(r, 0.85, 1.15);
    }

    static double reaction(Player p, Random r) {
        double rt = Math.max(100.0, p.median * Math.exp(p.sigma * r.nextGaussian()));
        return rt + (r.nextDouble() < p.lapse ? u(r, 100, 600) : 0.0);
    }

    /** When the main thread handles a packet that arrived at {@code at}: at once if idle, else after the tick's work. */
    static double handled(double[] start, double[] workEnd, double at) {
        for (int i = 0; i < start.length; i++) {
            if (at >= start[i] && (i + 1 == start.length || at < start[i + 1])) {
                return Math.max(at, workEnd[i]);
            }
        }
        return at;
    }

    private static final class Event {
        final double at;
        final int what;
        final long tick;

        Event(double at, int what) {
            this(at, what, 0L);
        }

        Event(double at, int what, long tick) {
            this.at = at;
            this.what = what;
            this.tick = tick;
        }
    }

    private static final int LURED = 0;
    private static final int BITE = 1;
    private static final int PONG = 2;
    private static final int USE = 3;
    private static final int CAUGHT = 4;
    private static final int FAILED = 5;
    private static final int REEL_IN = 6;
    private static final int OVER = 7;
    /** USE_ITEM that casts the rod again (FISHING), no bite pending. */
    private static final int CAST = 8;
    /** USE_ITEM that pulls the rod in with nothing on it (REEL_IN), no bite pending. */
    private static final int EMPTY = 9;

    /** One bite (or the attempt at one). Returns the outcome as the bench sees it. */
    static int fish(PlayerData data, Player pl, Random r, long[] clock, double stallMs, double legacyMs) {
        AutoFishCheck check = data.getAutoFishCheck();
        TransactionTracker tx = data.getTransactions();
        Kind kind = pl.kind;
        boolean module = kind.style == Style.MODULE;
        boolean farm = kind.style == Style.FARM;
        // server ticks from the LURED one
        int approach = 20 + r.nextInt(61);
        int nibble = 20 + r.nextInt(21);
        int count = approach + nibble + 200;
        double[] start = new double[count];
        double[] workEnd = new double[count];
        double t = clock[0];
        for (int i = 0; i < count; i++) {
            double work = kind.slow ? (r.nextDouble() < 0.03 ? u(r, 200, 500) : u(r, 55, 90))
                    : (r.nextDouble() < 0.005 ? u(r, 60, 150) : u(r, 5, 25));
            start[i] = t;
            workEnd[i] = t + work;
            t += Math.max(50.0, work);
        }
        double lured = start[0] + u(r, 0, 3);
        double bite = start[approach] + u(r, 0, (workEnd[approach] - start[approach]) * 0.6);
        double dataSent = u(r, bite + 1.0, Math.max(bite + 2.0, workEnd[approach]));
        double nibbleEnd = start[approach + nibble] + u(r, 0, 3);
        // to the client: PING and splash together, the bobber data a little later (same connection)
        double down = trip(pl, r);
        double cP = bite + down;
        double cD = Math.max(cP, dataSent + down + extra(pl, r));
        // FARM: the trapdoor closes over the note block a few server ticks after the bite (the bobber on the plate,
        // then the redstone); its block update reaches the client after the bobber data (TCP order)
        double cT = Double.NaN;
        int phase = 0;
        if (farm) {
            double roll = r.nextDouble();
            int d = Math.max(1, pl.farmDelay + (roll < 0.25 ? -1 : roll < 0.75 ? 0 : 1));
            int tt = approach + d;
            double sentT = u(r, start[tt] + 1.0, Math.max(start[tt] + 2.0, workEnd[tt]));
            cT = Math.max(cD, sentT + trip(pl, r));
            // the held use fires every 4 client ticks; where the bite falls on that grid is random
            phase = r.nextInt(4);
        }

        // the hand's plan
        double click = Double.NaN;
        double react = Double.NaN;
        boolean miss = false;
        if (!module && !farm) {
            double roll = r.nextDouble();
            if (roll < pl.miss) {
                miss = true;
            } else if (roll < pl.miss + pl.early) {
                click = cP - u(r, 100, 1500);
            } else if (r.nextDouble() < pl.anticipate) {
                click = cP + pl.mu + pl.sd * r.nextGaussian();
            } else {
                react = reaction(pl, r);
            }
        }
        int delay = module ? kind.dMin + r.nextInt(kind.dMax - kind.dMin + 1) : 0;
        double cue = module ? (pl.dataCue ? cD : cP) : Double.NaN;

        // client frames
        double t0 = Math.min(cP, Double.isNaN(click) ? cP : click) - 150.0;
        double nextTick = t0 + u(r, 0, 50);
        double f = t0 + u(r, 0, 1000.0 / pl.fps);
        long ct = 0;
        double pongDep = Double.NaN;
        long ackTick = 0;
        double useDep = Double.NaN;
        long useTick = 0;
        boolean dataSeen = false;
        int seen = -1;
        double limit = cP + 6000.0;
        while (f < limit && (Double.isNaN(useDep) || Double.isNaN(pongDep))) {
            if (Double.isNaN(pongDep) && cP <= f) {
                pongDep = f;
                ackTick = ct;
            }
            boolean dataNow = !dataSeen && cD <= f;
            dataSeen |= dataNow;
            double fd = frame(pl, r);
            if (dataNow && !module && !miss && Double.isNaN(click)) {
                double picture = f + fd + u(r, 5, 20);
                double sound = pl.sound ? pongDep + u(r, 20, 60) : Double.POSITIVE_INFINITY;
                click = Math.min(picture, sound) + react;
            }
            int due = 0;
            while (nextTick <= f) {
                due++;
                nextTick += 50.0;
            }
            int run = Math.min(due, 10);
            for (int j = 0; j < run && Double.isNaN(useDep); j++) {
                boolean pull;
                if (module) {
                    pull = cue <= f && ++seen == delay;
                } else if (farm) {
                    // the tick's pick sees the closed trapdoor: the held use goes past it to the rod
                    pull = cT <= f && (ct + phase) % 4 == 0;
                } else {
                    pull = !Double.isNaN(click) && click < f;
                }
                if (pull) {
                    useDep = f + 0.05 * j;
                    useTick = ct;
                }
                ct++;
            }
            f += fd;
        }
        // back to the server, in order
        double up = trip(pl, r);
        double pongArr;
        double useArr = Double.NaN;
        if (!Double.isNaN(useDep) && useDep < pongDep) {
            useArr = useDep + up;
            pongArr = Math.max(useArr, pongDep + up + extra(pl, r));
        } else {
            pongArr = pongDep + up;
            if (!Double.isNaN(useDep)) {
                useArr = Math.max(pongArr, useDep + up + extra(pl, r));
            }
        }
        double handledAt = Double.isNaN(useArr) ? Double.NaN : handled(start, workEnd, useArr);

        List<Event> events = new ArrayList<>();
        events.add(new Event(lured, LURED));
        int outcome;
        if (!Double.isNaN(handledAt) && handledAt < start[approach]) {
            // rod pulled in before the fish bit: no bite at all
            events.add(new Event(useArr, USE));
            events.add(new Event(handledAt, REEL_IN));
            outcome = handledAt >= lured ? EARLY : NONE;
        } else {
            events.add(new Event(bite, BITE));
            events.add(new Event(pongArr, PONG));
            if (Double.isNaN(useArr)) {
                events.add(new Event(nibbleEnd, FAILED));
                events.add(new Event(nibbleEnd + 500.0, OVER));
                outcome = MISSED;
            } else {
                events.add(new Event(useArr, USE));
                if (handledAt < nibbleEnd) {
                    events.add(new Event(handledAt, CAUGHT));
                    if (farm) {
                        // the trapdoor is still closed: the held use casts again, maybe pulls in empty and casts
                        // again (0-2 times), every 4 ticks, until the trapdoor opens with the rod out
                        int empty = r.nextInt(3);
                        double at = handledAt;
                        long tick = useTick;
                        for (int i = 0; i <= empty; i++) {
                            at += 200.0 + u(r, 0, 2);
                            tick += 4;
                            events.add(new Event(at, CAST, tick));
                            if (i < empty) {
                                at += 200.0 + u(r, 0, 2);
                                tick += 4;
                                events.add(new Event(at, EMPTY, tick));
                            }
                        }
                    }
                } else {
                    events.add(new Event(nibbleEnd, FAILED));
                    events.add(new Event(handledAt, REEL_IN));
                }
                if (useArr >= nibbleEnd) {
                    outcome = MISSED;
                } else if (useArr < pongArr) {
                    outcome = EARLY;
                } else if (kind.legacy) {
                    outcome = useArr - pongArr < legacyMs ? LEGACY_FAST : LEGACY_SLOW;
                } else {
                    long k = useTick - ackTick;
                    outcome = k <= 1 && useArr - pongArr > stallMs ? SKIPPED : (int) Math.min(k, 1000);
                }
            }
        }
        events.sort((a, b) -> Double.compare(a.at, b.at));
        int id = 0;
        double last = clock[0];
        for (Event e : events) {
            Clock.set((long) e.at);
            last = Math.max(last, e.at);
            switch (e.what) {
                case LURED -> check.onLured();
                case BITE -> {
                    id = tx.createMarkerForTest();
                    tx.onPingSent(id);
                    check.onBite(id, true, false);
                }
                case PONG -> {
                    if (tx.onPong(id) >= 0) {
                        check.onPong(id, ackTick);
                    }
                }
                case USE -> check.onUseItem(false, useTick);
                case CAUGHT, OVER -> check.onFishingOver();
                case FAILED -> check.onMissed();
                case REEL_IN -> check.onReelIn();
                case CAST -> {
                    check.onUseItem(false, e.tick);
                    check.onFishingOver();
                }
                case EMPTY -> {
                    check.onUseItem(false, e.tick);
                    check.onReelIn();
                }
                default -> {
                }
            }
        }
        clock[0] = (long) last + 5000L + r.nextInt(20_000);
        return outcome;
    }

    /** Use key held: cast and pull every 4 ticks, the fish never comes. */
    static int hold(PlayerData data, Random r, long[] clock) {
        AutoFishCheck check = data.getAutoFishCheck();
        for (int i = 0; i < 10; i++) {
            clock[0] += 200;
            Clock.set(clock[0]);
            check.onFishingOver();
            clock[0] += 200 + r.nextInt(5);
            Clock.set(clock[0]);
            check.onUseItem(false, clock[0] / 50);
            check.onReelIn();
        }
        return NONE;
    }

    static void apply(String set) {
        YamlConfiguration y = new YamlConfiguration();
        for (String pair : set.split(",")) {
            String[] kv = pair.split("=");
            if (kv.length == 2) {
                y.set("checks.autofish." + kv[0].trim(), Double.parseDouble(kv[1].trim()));
            }
        }
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            ((Settings) f.get(null)).load(new dev.prisma.ac.compat.BukkitConfigView(y));
        } catch (ReflectiveOperationException broken) {
            throw new IllegalStateException(broken);
        }
    }

    static double value(String set, String key, double fallback) {
        for (String pair : set.split(",")) {
            String[] kv = pair.split("=");
            if (kv.length == 2 && kv[0].trim().equals(key)) {
                return Double.parseDouble(kv[1].trim());
            }
        }
        return fallback;
    }

    public static void main(String[] args) {
        PeStub.install();
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 30;
        int bites = args.length > 1 ? Integer.parseInt(args[1]) : 150;
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 80}};
        String sets = System.getProperty("pesca.set", "");
        for (String set : sets.split(";", -1)) {
            apply(set);
            double stallMs = value(set, "stallMs", 150.0);
            double legacyMs = value(set, "legacyFastMs", 30.0);
            System.out.printf("%nFISHING: %d players per kind and network, %d bites each, values: %s%n",
                    players, bites, set.isBlank() ? "the ones in the code" : set);
            int humanFlags = 0;
            int w = (int) Math.max(4, Math.min(64, value(set, "window", 16.0)));
            int humanSame = 0;
            double humanBuffer = 0.0;
            for (Kind kind : Kind.values()) {
                StringBuilder row = new StringBuilder(String.format("%-24s", kind));
                int[] tally = new int[8]; // E, M, S, k0, k1, k2-3, k4+, L
                int samples = 0;
                int maxSame = 0;
                double maxBuffer = 0.0;
                for (int[] net : nets) {
                    int flaggedPlayers = 0;
                    List<Integer> firsts = new ArrayList<>();
                    for (int p = 0; p < players; p++) {
                        Random rnd = new Random(53L * (p + 1) + kind.ordinal() * 1000L + net[0]);
                        Player pl = player(kind, rnd, net);
                        PlayerData data = new PlayerData(new UUID(4321L + p, 77L + kind.ordinal()), "pesca");
                        data.setEntityId(1);
                        long[] clock = {1_000_000L};
                        Clock.set(clock[0]);
                        if (!kind.legacy) {
                            data.onTickEnd();
                        }
                        int[] first = {-1};
                        int[] at = {0};
                        Check.testSink = (check, info) -> {
                            if (check.getName().equals("autofish") && first[0] < 0) {
                                first[0] = at[0] + 1;
                            }
                        };
                        int[] ring = new int[w];
                        int filled = 0;
                        for (int b = 0; b < bites; b++) {
                            at[0] = b;
                            int o = kind.style == Style.HOLD ? hold(data, rnd, clock)
                                    : fish(data, pl, rnd, clock, stallMs, legacyMs);
                            maxBuffer = Math.max(maxBuffer, data.getAutoFishCheck().getBuffer());
                            if (o == NONE) {
                                continue;
                            }
                            if (o != SKIPPED) {
                                ring[filled % w] = o;
                                filled++;
                                if (filled >= w) {
                                    maxSame = Math.max(maxSame, same(ring));
                                }
                            }
                            samples++;
                            if (o == EARLY) {
                                tally[0]++;
                            } else if (o == MISSED) {
                                tally[1]++;
                            } else if (o == SKIPPED) {
                                tally[2]++;
                            } else if (o == LEGACY_FAST) {
                                tally[7]++;
                            } else if (o == 0) {
                                tally[3]++;
                            } else if (o == 1) {
                                tally[4]++;
                            } else if (o == 2 || o == 3) {
                                tally[5]++;
                            } else if (o >= 4) {
                                tally[6]++;
                            }
                        }
                        Check.testSink = null;
                        Clock.release();
                        if (first[0] > 0) {
                            flaggedPlayers++;
                            firsts.add(first[0]);
                        }
                    }
                    firsts.sort(null);
                    String median = firsts.isEmpty() ? "-" : String.valueOf(firsts.get(firsts.size() / 2));
                    row.append(String.format(Locale.ROOT, " %3dms %3.0f%% (%4s)", net[0],
                            100.0 * flaggedPlayers / players, median));
                    if (kind.human()) {
                        humanFlags += flaggedPlayers;
                    }
                }
                if (kind.human()) {
                    humanSame = Math.max(humanSame, maxSame);
                    humanBuffer = Math.max(humanBuffer, maxBuffer);
                }
                double n = Math.max(1, samples);
                row.append(String.format(Locale.ROOT, " | same %2d/%d | buffer %4.2f", maxSame, w, maxBuffer));
                row.append(String.format(Locale.ROOT, " | E%3.0f M%3.0f S%3.0f k0 %3.0f k1 %3.0f k2-3 %3.0f k4+ %3.0f L%3.0f",
                        100 * tally[0] / n, 100 * tally[1] / n, 100 * tally[2] / n, 100 * tally[3] / n,
                        100 * tally[4] / n, 100 * tally[5] / n, 100 * tally[6] / n, 100 * tally[7] / n));
                System.out.println((kind.human() ? "HUMAN " : "cheat ") + row);
            }
            System.out.println((humanFlags == 0 ? "FISHING: no human flagged"
                    : "FISHING: " + humanFlags + " HUMANS FLAGGED")
                    + " (humans: at most " + humanSame + " pulls out of " + w + " on the same tick count, buffer "
                    + String.format(Locale.ROOT, "%.2f of %.0f", humanBuffer, value(set, "maxBuffer", 3.0)) + ")");
        }
        apply("");
    }

    /** The most reactions of the window on one tick count; 0 if the window holds anything else. */
    static int same(int[] ring) {
        int[] counts = new int[64];
        int best = 0;
        for (int v : ring) {
            if (v < 0) {
                return 0;
            }
            best = Math.max(best, ++counts[Math.min(v, 63)]);
        }
        return best;
    }
}
