package sim;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.aim.AimModelCheck;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.ml.AimModel;
import dev.prisma.ac.ml.FeatureExtractor;
import dev.prisma.ac.ml.rnn.RnnService;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.IntFunction;

/**
 * the load bench. The cost of PrismaAC per server tick with 10-100 players, measured, never changed.
 *
 * <p>Every simulated player is a real {@link PlayerData} driven by an existing bench driver on a thread of its own:
 * {@link Bench#run} for walking, digging and standing (the exact engine on, as a 1.21.11 client) and
 * {@link AuraSim#run} for combat (human aim profiles against a moving target). The drivers stop at every
 * {@link LoadGate} point, with the bench time of the work and the thread it would run on in the server.
 *
 * <p>Two ways of running a scenario:
 * <ul>
 *   <li><b>Turns</b> (the measure): {@link Clock} is one global static, so only one driver runs at a time, in the
 *   order of bench time (a turn per gate point, the lowest time first). The bench clock is set once per turn: no
 *   driver ever reads another one's time. Each turn is timed (System.nanoTime) and its allocations counted
 *   (ThreadMXBean), and the time goes to its 50 ms server tick: main thread work to "main", packet work to the sum
 *   of the packet threads. Inside a main thread turn the bench marks its own work ({@link LoadGate#part}), so the
 *   cost of PrismaAC alone is known too. No contention between the main thread and the packet threads is measured
 *   here.</li>
 *   <li><b>Real time</b> (the cross-check): the drivers run at the wall clock's pace, one main thread lock and four
 *   packet thread locks (each player pinned to one), the rnn on its own thread (RnnService started) as on the
 *   server. Here the main thread and the packet threads really run at the same time, so their contention is in the
 *   numbers; the bench clock is shared by the threads and can be off by the pacing lag (a few ms), so its flags are
 *   not counted.</li>
 * </ul>
 *
 * <p>Each scenario runs in a JVM of its own (the JIT of one does not warm up the next), started by the parent with
 * the same class path. The timing runs have no profiler; the JFR runs (CPU and allocation samples) are apart and
 * only rank the checks.
 *
 * <p>The checks' values come from {@code src/main/resources/config.yml} ("factory"), or the same file with every
 * check enabled and {@code alerts: 1} ("all on"), in memory only. The factory file turns off one check only
 * ({@code noise}), and the {@code model} check computes only with a model.yml (none in the repository), so "all on"
 * also gives {@code model} a fake model. Alerts go to a counting sink: the cost of making the flag is inside the
 * measure. The fake model is written to a temporary folder outside the repository and deleted at the end; rnn runs
 * on the bundled weights.
 *
 * <p>Usage: {@code ./gradlew bancoCarico --args="corto|completo|reale"}; {@code -PcaricoArgs="-Dload.secs=300 ..."}.
 */
public final class LoadBench {

    static final int TICK_MS = 50;
    static final int[] PINGS = {20, 50, 100, 200};
    static final AuraSim.Profile[] HUMANS = {AuraSim.Profile.HUMAN, AuraSim.Profile.HUMAN_FAST,
            AuraSim.Profile.HUMAN_PREDICT, AuraSim.Profile.HUMAN_SHAKY, AuraSim.Profile.HUMAN_LAZY};
    /** Bench time of the first server tick in each driver, minus 25 ms: server ticks fall in the middle of a window. */
    static final long BENCH_EPOCH = 100_000L;
    static final long AURA_EPOCH = 1_000_000L - 25L;
    static final String FACTORY = "fabbrica";
    static final String ALL_ON = "tutto-acceso";

    static int warmSeconds = Integer.getInteger("load.warm", 30);
    static int measureSeconds = Integer.getInteger("load.secs", 300);

    enum Kind {
        WALK("cammino"), COMBAT("combattimento"), DIG("scavo"), IDLE("fermo");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    // ------------------------------------------------------------------ the players

    static final class Player {
        final int id;
        final Kind kind;
        final int ping;
        final long seed;
        final long epoch;
        PlayerData data;
        Throwable error;
        // turns
        final Condition wake;
        boolean go;
        long norm;
        int nextKind;
        // the open segment
        int segKind = -1;
        long segNorm;
        long segNanos;
        long segAlloc;
        long segGcCount;
        long segGcMillis;
        // the open part of a main thread segment
        int part;
        long partNanos;
        long partAllocAt;
        final long[] partNs = new long[3];
        final long[] partAlloc = new long[3];
        // real time: the lock held
        ReentrantLock held;
        boolean first = true;

        Player(int id, Kind kind, int ping, long seed, Condition wake) {
            this.id = id;
            this.kind = kind;
            this.ping = ping;
            this.seed = seed;
            this.epoch = kind == Kind.COMBAT ? AURA_EPOCH : BENCH_EPOCH;
            this.wake = wake;
        }

        String describe() {
            return "player " + id + " (" + kind.label + (kind == Kind.COMBAT ? " " + HUMANS[id % HUMANS.length] : "")
                    + ", ping " + ping + ")";
        }
    }

    static List<Player> roster(int n, long seed, ReentrantLock lock) {
        int walk = Math.round(n * 0.40f);
        int combat = Math.round(n * 0.25f);
        int dig = Math.round(n * 0.20f);
        int idle = n - walk - combat - dig;
        List<Player> out = new ArrayList<>();
        int[] counts = {walk, combat, dig, idle};
        Kind[] kinds = Kind.values();
        int id = 0;
        for (int k = 0; k < kinds.length; k++) {
            for (int j = 0; j < counts[k]; j++) {
                out.add(new Player(id, kinds[k], PINGS[j % PINGS.length], seed * 1_000L + id, lock.newCondition()));
                id++;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ the worlds and the scripts

    static final int FIELD = 200;

    /**
     * The walkers' field: a stone floor at y 63, one block in fifty raised at y 64 (they bump and slide), none on the
     * start cells (x and z multiples of 10).
     */
    static World field() {
        World w = new World().floor(-FIELD, FIELD, -FIELD, FIELD, 63, "STONE");
        Random r = new Random(114L);
        for (int x = -FIELD + 2; x <= FIELD - 2; x++) {
            for (int z = -FIELD + 2; z <= FIELD - 2; z++) {
                if (r.nextInt(50) == 0 && !(Math.floorMod(x, 10) == 0 && Math.floorMod(z, 10) == 0)) {
                    w.block(x, 64, z, "STONE");
                }
            }
        }
        return w;
    }

    static final int TUNNEL = 900;

    /** A digger's own world (the server changes it): a floor, and a two-high stone wall along +x to dig through. */
    static World tunnel() {
        World w = new World().floor(-4, TUNNEL + 4, -3, 3, 63, "STONE");
        for (int x = 2; x <= TUNNEL; x++) {
            w.block(x, 64, 0, "STONE");
            w.block(x, 65, 0, "STONE");
        }
        return w;
    }

    /** Walking in wide circles: forward, sprint most of the time, a jump now and then, short strafes. */
    static IntFunction<Client.Input> walkInputs(long seed, int ticks) {
        Random r = new Random(seed);
        Client.Input[] script = new Client.Input[ticks + 1];
        boolean sprint = true;
        float strafe = 0f;
        for (int t = 0; t <= ticks; t++) {
            if (r.nextInt(120) == 0) {
                sprint = !sprint || r.nextInt(4) != 0;
            }
            if (strafe == 0f && r.nextInt(200) == 0) {
                strafe = r.nextBoolean() ? 1f : -1f;
            } else if (strafe != 0f && r.nextInt(15) == 0) {
                strafe = 0f;
            }
            boolean jump = r.nextInt(45) == 0;
            script[t] = Client.Input.of(1f, strafe, jump, sprint && strafe == 0f);
        }
        return t -> script[Math.min(t, ticks)];
    }

    static IntFunction<Float> walkYaws(long seed) {
        Random r = new Random(seed ^ 0x5EEDL);
        float start = r.nextFloat() * 360f - 180f;
        double period = 500 + r.nextInt(500);
        double sign = r.nextBoolean() ? 1.0 : -1.0;
        double wiggle = 2.0 + r.nextDouble() * 4.0;
        return t -> (float) (start + sign * 360.0 * t / period + wiggle * Math.sin(t / 9.0));
    }

    /** Digging a tunnel: walk into the wall, dig the top block, then the bottom one, walk on. */
    static final class Digger implements Bench.Cheat {
        int nextX = 2;
        boolean top = true;
        int readyAt = 0;
        final int pause;

        Digger(long seed) {
            this.pause = 3 + new Random(seed).nextInt(4);
        }

        @Override
        public void apply(Client c, Client.Input in, int tick) {
        }

        @Override
        public boolean editsWorld() {
            return true;
        }

        @Override
        public int[] edit(Client c, int tick) {
            if (tick < readyAt || nextX > TUNNEL || c.x + 0.3 < nextX - 1.2) {
                return null;
            }
            readyAt = tick + pause;
            int[] dig = {nextX, top ? 65 : 64, 0, 0};
            if (!top) {
                nextX++;
            }
            top = !top;
            return dig;
        }
    }

    // ------------------------------------------------------------------ settings and weights

    static Settings factorySettings() {
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            return (Settings) f.get(null);
        } catch (ReflectiveOperationException broken) {
            throw new IllegalStateException(broken);
        }
    }

    static void loadSettings(boolean allOn, Set<String> off) {
        YamlConfiguration y = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        ConfigurationSection checks = y.getConfigurationSection("checks");
        if (checks == null) {
            throw new IllegalStateException("config.yml without checks");
        }
        for (String name : checks.getKeys(false)) {
            if (!checks.isConfigurationSection(name)) {
                continue;
            }
            if (allOn) {
                checks.set(name + ".enabled", true);
                checks.set(name + ".alerts", 1);
            }
            if (off.contains(name)) {
                checks.set(name + ".enabled", false);
            }
        }
        // a check with no section is on (Settings.isCheckEnabled): turning one off needs its section
        for (String name : off) {
            if (!checks.isConfigurationSection(name)) {
                checks.set(name + ".enabled", false);
            }
        }
        factorySettings().load(new dev.prisma.ac.compat.BukkitConfigView(y));
    }

    /** The checks of a PlayerData, by name, and whether each one computes in the settings loaded now. */
    static Map<String, Boolean> enabledChecks() {
        Settings s = factorySettings();
        Map<String, Boolean> out = new TreeMap<>();
        PlayerData probe = new PlayerData(new UUID(0x114L, 1L), "sonda");
        for (Check c : probe.getChecks()) {
            boolean on = s.isCheckEnabled(c.getName());
            if (c.getName().equals("model")) {
                on &= AimModelCheck.testModel != null && AimModelCheck.testModel.isLoaded();
            }
            out.put(c.getName(), on);
        }
        return out;
    }

    static Path fakeWeights;

    /** The temporary folder outside the repository for the fake model.yml of "all on". */
    static void installFakeWeights() throws IOException {
        fakeWeights = Files.createTempDirectory("prisma-carico-");
    }

    /**
     * "All on": the model check with a fake model.yml (ten features, as the extractor), in the same temporary folder.
     * Its bias keeps it from flagging: only its cost counts.
     */
    static void installFakeModel() throws IOException {
        StringBuilder yml = new StringBuilder("samples: 1\nbias: -20.0\n");
        Random r = new Random(114L);
        for (String list : new String[]{"weights", "mean", "std"}) {
            yml.append(list).append(":\n");
            for (int i = 0; i < FeatureExtractor.FEATURES; i++) {
                double v = list.equals("weights") ? r.nextGaussian() * 0.1 : list.equals("mean") ? 0.0 : 1.0;
                yml.append("  - ").append(String.format(Locale.ROOT, "%.4f", v)).append('\n');
            }
        }
        File file = new File(fakeWeights.toFile(), "model.yml");
        Files.write(file.toPath(), yml.toString().getBytes(StandardCharsets.UTF_8));
        java.util.logging.Logger quiet = java.util.logging.Logger.getLogger("prisma-carico-model");
        quiet.setUseParentHandlers(false);
        AimModel model = new AimModel();
        model.load(file, quiet);
        if (!model.isLoaded()) {
            throw new IllegalStateException("fake model.yml not loaded");
        }
        AimModelCheck.testModel = model;
    }

    static void deleteFakeWeights() {
        if (fakeWeights == null) {
            return;
        }
        new File(fakeWeights.toFile(), "model.yml").delete();
        fakeWeights.toFile().delete();
        System.out.println("fake weights deleted: " + !fakeWeights.toFile().exists());
    }

    // ------------------------------------------------------------------ one run

    static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    static final GarbageCollectorMXBean[] GCS =
            ManagementFactory.getGarbageCollectorMXBeans().toArray(new GarbageCollectorMXBean[0]);

    static long gcCount() {
        long n = 0;
        for (GarbageCollectorMXBean b : GCS) {
            n += Math.max(0, b.getCollectionCount());
        }
        return n;
    }

    static long gcMillis() {
        long n = 0;
        for (GarbageCollectorMXBean b : GCS) {
            n += Math.max(0, b.getCollectionTime());
        }
        return n;
    }

    static final int FLAG_LOG = 40;

    static final class Stats {
        final int windows;
        final long[][] ns;      // [kind][window]: PACKET, MAIN, SIM
        final long[][] alloc;   // [kind][window]
        final long[][] partNs;  // [part][window], main thread turns only
        final long[][] partAlloc;
        final boolean[] gc;     // a GC ran during a counted turn of this window
        final long[] gcMillis;
        final long[][] byType;  // [player kind][PACKET, MAIN] nanos in the measured windows
        final long[] segments = new long[3];
        final Map<String, LongAdder> flags = new ConcurrentHashMap<>();
        final Map<String, LongAdder> flagsByType = new ConcurrentHashMap<>();
        final List<String> flagLog = Collections.synchronizedList(new ArrayList<>());
        final Set<Integer> flaggedIds = ConcurrentHashMap.newKeySet();
        long cellsStart = -1;
        long cellsEnd;
        long positionsStart;
        long positionsEnd;
        // real time
        final AtomicLong maxLagNanos = new AtomicLong();
        final LongAdder lagSum = new LongAdder();
        final LongAdder lagCount = new LongAdder();
        final LongAdder mainWait = new LongAdder();
        final LongAdder packetWait = new LongAdder();

        Stats(int windows) {
            this.windows = windows;
            this.ns = new long[3][windows];
            this.alloc = new long[3][windows];
            this.partNs = new long[3][windows];
            this.partAlloc = new long[3][windows];
            this.gc = new boolean[windows];
            this.gcMillis = new long[windows];
            this.byType = new long[Kind.values().length][2];
        }
    }

    static final ThreadLocal<Player> CURRENT = new ThreadLocal<>();

    /** Closes the open segment of {@code me} and adds it to its window. */
    static void close(Stats s, Player me, int w0, int w1) {
        if (me.segKind < 0) {
            return;
        }
        long now = System.nanoTime();
        long allocNow = THREADS.getCurrentThreadAllocatedBytes();
        long dt = now - me.segNanos;
        long da = allocNow - me.segAlloc;
        me.partNs[me.part] += now - me.partNanos;
        me.partAlloc[me.part] += allocNow - me.partAllocAt;
        long gcs = gcCount();
        int w = (int) Math.floorDiv(me.segNorm, (long) TICK_MS);
        if (w >= 0 && w < s.windows) {
            synchronized (s) {
                s.ns[me.segKind][w] += dt;
                s.alloc[me.segKind][w] += da;
                if (me.segKind == LoadGate.MAIN) {
                    for (int p = 0; p < 3; p++) {
                        s.partNs[p][w] += me.partNs[p];
                        s.partAlloc[p][w] += me.partAlloc[p];
                    }
                }
                if (me.segKind != LoadGate.SIM && gcs != me.segGcCount) {
                    s.gc[w] = true;
                    s.gcMillis[w] += gcMillis() - me.segGcMillis;
                }
                if (w >= w0 && w < w1) {
                    s.segments[me.segKind]++;
                    if (me.segKind != LoadGate.SIM) {
                        s.byType[me.kind.ordinal()][me.segKind] += dt;
                    }
                }
            }
        }
        Arrays.fill(me.partNs, 0L);
        Arrays.fill(me.partAlloc, 0L);
        me.segKind = -1;
    }

    static void open(Player me, long norm, int kind) {
        me.segKind = kind;
        me.segNorm = norm;
        me.segGcCount = gcCount();
        me.segGcMillis = gcMillis();
        me.part = LoadGate.PART_PRISMA;
        me.segAlloc = THREADS.getCurrentThreadAllocatedBytes();
        me.partAllocAt = me.segAlloc;
        me.segNanos = System.nanoTime();
        me.partNanos = me.segNanos;
    }

    /** Inside the open segment: the work switches to {@code part}. */
    static void switchPart(int part) {
        Player me = CURRENT.get();
        if (me == null || me.segKind < 0 || me.part == part) {
            return;
        }
        long now = System.nanoTime();
        long allocNow = THREADS.getCurrentThreadAllocatedBytes();
        me.partNs[me.part] += now - me.partNanos;
        me.partAlloc[me.part] += allocNow - me.partAllocAt;
        me.part = part;
        me.partNanos = now;
        me.partAllocAt = allocNow;
    }

    /** Turns: one driver at a time, the lowest bench time first. */
    static final class Turns implements LoadGate.Hook {
        final ReentrantLock lock;
        final Condition arrived;
        final PriorityQueue<Player> queue = new PriorityQueue<>((a, b) -> {
            int c = Long.compare(a.norm, b.norm);
            if (c == 0) {
                c = Integer.compare(a.nextKind, b.nextKind);
            }
            return c != 0 ? c : Integer.compare(a.id, b.id);
        });
        final Stats stats;
        final BiConsumer<Check, String> sink;
        final int w0;
        final int w1;
        final Runnable onWarm;
        final Runnable onEnd;
        Player running;
        boolean started;
        int arrivedOrDone;
        int finished;
        boolean warm;
        boolean ended;

        Turns(ReentrantLock lock, Stats stats, BiConsumer<Check, String> sink, int w0, int w1,
              Runnable onWarm, Runnable onEnd) {
            this.lock = lock;
            this.arrived = lock.newCondition();
            this.stats = stats;
            this.sink = sink;
            this.w0 = w0;
            this.w1 = w1;
            this.onWarm = onWarm;
            this.onEnd = onEnd;
        }

        @Override
        public void at(long time, int kind) {
            Player me = CURRENT.get();
            if (me == null) {
                return;
            }
            close(stats, me, w0, w1);
            me.norm = time - me.epoch;
            me.nextKind = kind;
            lock.lock();
            try {
                queue.add(me);
                if (running == me) {
                    running = null;
                }
                arrivedOrDone++;
                arrived.signalAll();
                if (running == null && started) {
                    dispatch();
                }
                while (!me.go) {
                    me.wake.awaitUninterruptibly();
                }
                me.go = false;
            } finally {
                lock.unlock();
            }
            Clock.set(time);
            Check.testSink = sink;
            open(me, me.norm, kind);
        }

        @Override
        public void part(int part) {
            switchPart(part);
        }

        /** Under the lock: the next turn. */
        void dispatch() {
            Player next = queue.poll();
            if (next == null) {
                return;
            }
            long w = Math.floorDiv(next.norm, (long) TICK_MS);
            if (!warm && w >= w0) {
                warm = true;
                stats.cellsStart = LoadGate.cellReads;
                stats.positionsStart = LoadGate.samplePositions;
                if (onWarm != null) {
                    onWarm.run();
                }
            }
            if (warm && !ended && w >= w1) {
                ended = true;
                stats.cellsEnd = LoadGate.cellReads;
                stats.positionsEnd = LoadGate.samplePositions;
                if (onEnd != null) {
                    onEnd.run();
                }
            }
            running = next;
            next.go = true;
            next.wake.signal();
        }

        void done(Player me) {
            close(stats, me, w0, w1);
            lock.lock();
            try {
                if (running == me) {
                    running = null;
                }
                finished++;
                arrivedOrDone++;
                arrived.signalAll();
                if (running == null && started) {
                    dispatch();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** Real time: the wall clock's pace, one main thread lock, four packet thread locks. */
    static final class RealTime implements LoadGate.Hook {
        final ReentrantLock gate;
        final Condition arrived;
        final Condition startSignal;
        final ReentrantLock mainLock = new ReentrantLock();
        final ReentrantLock[] pool = {new ReentrantLock(), new ReentrantLock(), new ReentrantLock(), new ReentrantLock()};
        final Stats stats;
        final BiConsumer<Check, String> sink;
        final int w0;
        final int w1;
        int arrivedOrDone;
        volatile long startNanos;
        boolean started;

        RealTime(ReentrantLock gate, Stats stats, BiConsumer<Check, String> sink, int w0, int w1) {
            this.gate = gate;
            this.arrived = gate.newCondition();
            this.startSignal = gate.newCondition();
            this.stats = stats;
            this.sink = sink;
            this.w0 = w0;
            this.w1 = w1;
        }

        @Override
        public void at(long time, int kind) {
            Player me = CURRENT.get();
            if (me == null) {
                return;
            }
            close(stats, me, w0, w1);
            if (me.held != null) {
                me.held.unlock();
                me.held = null;
            }
            if (me.first) {
                me.first = false;
                gate.lock();
                try {
                    arrivedOrDone++;
                    arrived.signalAll();
                    while (!started) {
                        startSignal.awaitUninterruptibly();
                    }
                } finally {
                    gate.unlock();
                }
            }
            long norm = time - me.epoch;
            long target = startNanos + norm * 1_000_000L;
            long lag = System.nanoTime() - target;
            if (lag < 0) {
                LockSupport.parkNanos(-lag);
            } else {
                long w = Math.floorDiv(norm, (long) TICK_MS);
                if (w >= w0 && w < w1) {
                    stats.lagSum.add(lag);
                    stats.lagCount.increment();
                    stats.maxLagNanos.accumulateAndGet(lag, Math::max);
                }
            }
            if (kind != LoadGate.SIM) {
                ReentrantLock l = kind == LoadGate.MAIN ? mainLock : pool[me.id % pool.length];
                long before = System.nanoTime();
                l.lock();
                long waited = System.nanoTime() - before;
                (kind == LoadGate.MAIN ? stats.mainWait : stats.packetWait).add(waited);
                me.held = l;
            }
            Clock.set(time);
            Check.testSink = sink;
            open(me, norm, kind);
        }

        @Override
        public void part(int part) {
            switchPart(part);
        }

        void done(Player me) {
            close(stats, me, w0, w1);
            if (me.held != null) {
                me.held.unlock();
                me.held = null;
            }
            gate.lock();
            try {
                arrivedOrDone++;
                arrived.signalAll();
            } finally {
                gate.unlock();
            }
        }
    }

    /** One player alone, no turns: the bench clock and the sink as in the turns, nothing else. */
    static final class Alone implements LoadGate.Hook {
        final BiConsumer<Check, String> sink;

        Alone(BiConsumer<Check, String> sink) {
            this.sink = sink;
        }

        @Override
        public void at(long time, int kind) {
            Player me = CURRENT.get();
            if (me != null) {
                me.segNorm = time - me.epoch;
            }
            Clock.set(time);
            Check.testSink = sink;
        }
    }

    static final class Run {
        final int n;
        final String config;
        final boolean realTime;
        Stats stats;
        List<Player> players;
        double wallSeconds;
        double heapPerPlayerKb;
        int errors;
        long rnnQueueMax;
        double rnnQueueMean;
        long rnnCompleted;
        double rnnCpuSeconds;

        Run(int n, String config, boolean realTime) {
            this.n = n;
            this.config = config;
            this.realTime = realTime;
        }
    }

    static BiConsumer<Check, String> sinkFor(Stats stats) {
        return (check, info) -> {
            Player p = CURRENT.get();
            stats.flags.computeIfAbsent(check.getName(), k -> new LongAdder()).increment();
            if (p != null) {
                stats.flagsByType.computeIfAbsent(p.kind.label + " " + check.getName(), k -> new LongAdder())
                        .increment();
                stats.flaggedIds.add(p.id);
                if (stats.flagLog.size() < FLAG_LOG) {
                    stats.flagLog.add(String.format(Locale.ROOT, "%s, tick %d (bench time %d): %s %s",
                            p.describe(), Math.floorDiv(p.segNorm, (long) TICK_MS), Clock.millis(), check.getName(),
                            info));
                }
            }
        };
    }

    static Run run(int n, String config, long seed, boolean realTime, Runnable onWarm, Runnable onEnd)
            throws InterruptedException {
        Run result = new Run(n, config, realTime);
        int w0 = warmSeconds * 20;
        int w1 = (warmSeconds + measureSeconds) * 20;
        int seconds = warmSeconds + measureSeconds + 2;
        Stats stats = new Stats((seconds + 2) * 20);
        result.stats = stats;
        BiConsumer<Check, String> sink = sinkFor(stats);
        ReentrantLock lock = new ReentrantLock();
        List<Player> players = roster(n, seed, lock);
        result.players = players;
        World field = field();
        Turns turns = realTime ? null : new Turns(lock, stats, sink, w0, w1, onWarm, onEnd);
        RealTime rt = realTime ? new RealTime(lock, stats, sink, w0, w1) : null;
        LoadGate.hook = realTime ? rt : turns;
        long wallStart = System.nanoTime();
        List<Thread> threads = new ArrayList<>();
        AtomicInteger errors = new AtomicInteger();
        for (Player p : players) {
            Thread t = new Thread(() -> {
                CURRENT.set(p);
                try {
                    p.data = drive(p, seconds, field);
                } catch (Throwable broken) {
                    p.error = broken;
                    errors.incrementAndGet();
                    broken.printStackTrace();
                } finally {
                    if (realTime) {
                        rt.done(p);
                    } else {
                        turns.done(p);
                    }
                    CURRENT.remove();
                }
            }, "carico-" + p.id);
            threads.add(t);
        }
        // start one at a time: the setup before the first gate point never runs next to another driver
        for (int i = 0; i < threads.size(); i++) {
            threads.get(i).start();
            lock.lock();
            try {
                while ((realTime ? rt.arrivedOrDone : turns.arrivedOrDone) < i + 1) {
                    (realTime ? rt.arrived : turns.arrived).awaitUninterruptibly();
                }
            } finally {
                lock.unlock();
            }
        }
        ThreadSampler sampler = null;
        lock.lock();
        try {
            if (realTime) {
                rt.startNanos = System.nanoTime() + 200_000_000L;
                rt.started = true;
                rt.startSignal.signalAll();
            } else {
                turns.started = true;
                if (turns.running == null) {
                    turns.dispatch();
                }
            }
        } finally {
            lock.unlock();
        }
        if (realTime) {
            sampler = new ThreadSampler(rt.startNanos, w0, w1);
            sampler.start();
        }
        for (Thread t : threads) {
            t.join();
        }
        LoadGate.hook = null;
        Check.testSink = null;
        Clock.release();
        if (sampler != null) {
            sampler.halt();
            result.rnnQueueMax = sampler.queueMax;
            result.rnnQueueMean = sampler.queueSamples == 0 ? 0 : (double) sampler.queueSum / sampler.queueSamples;
            result.rnnCompleted = sampler.completed;
            result.rnnCpuSeconds = sampler.rnnCpuNanos / 1e9;
        }
        result.wallSeconds = (System.nanoTime() - wallStart) / 1e9;
        result.errors = errors.get();
        if (turns != null && stats.cellsStart >= 0 && stats.cellsEnd == 0) {
            stats.cellsEnd = LoadGate.cellReads;
            stats.positionsEnd = LoadGate.samplePositions;
        }
        // heap per player: the PlayerData kept, then dropped
        List<PlayerData> kept = new ArrayList<>();
        for (Player p : players) {
            if (p.data != null) {
                kept.add(p.data);
            }
            p.data = null;
        }
        long with = usedHeapAfterGc();
        int count = kept.size();
        kept.clear();
        long without = usedHeapAfterGc();
        result.heapPerPlayerKb = count == 0 ? 0 : (with - without) / 1024.0 / count;
        return result;
    }

    static PlayerData drive(Player p, int seconds, World field) {
        int ticks = seconds * 20;
        Bench.Net net = new Bench.Net("ping " + p.ping, p.ping / 2, Math.max(1, p.ping / 4), 0, 0);
        Random r = new Random(p.seed);
        switch (p.kind) {
            case COMBAT: {
                AuraSim.Result res = AuraSim.run(HUMANS[p.id % HUMANS.length], p.seed, seconds, p.ping / 2,
                        Math.max(1, p.ping / 4));
                return res.data;
            }
            case DIG: {
                Bench.Result res = Bench.run(tunnel(), 0.5, 64, 0.5, ticks,
                        Scenarios.constant(1f, 0f, false, false), t -> -90f, new Digger(p.seed), net, true, p.seed,
                        c -> c.vanilla = true, null);
                return res.data;
            }
            case IDLE: {
                float start = r.nextFloat() * 360f - 180f;
                double amp = 20 + r.nextInt(40);
                Bench.Result res = Bench.run(field, (r.nextInt(9) - 4) * 10 + 0.5, 64, (r.nextInt(9) - 4) * 10 + 0.5, ticks,
                        Scenarios.constant(0f, 0f, false, false), t -> (float) (start + amp * Math.sin(t / 37.0)),
                        null, net, true, p.seed, c -> c.vanilla = true, null);
                return res.data;
            }
            case WALK:
            default: {
                double sx = (r.nextInt(9) - 4) * 10 + 0.5;
                double sz = (r.nextInt(9) - 4) * 10 + 0.5;
                Bench.Result res = Bench.run(field, sx, 64, sz, ticks,
                        walkInputs(p.seed, ticks), walkYaws(p.seed), null, net, true, p.seed,
                        c -> c.vanilla = true, null);
                return res.data;
            }
        }
    }

    static long usedHeapAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
            try {
                Thread.sleep(150);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    /** Real time: the rnn queue every 50 ms, and the rnn thread's CPU. */
    static final class ThreadSampler extends Thread {
        final long startNanos;
        final int w0;
        final int w1;
        volatile boolean stop;
        long queueMax;
        long queueSum;
        long queueSamples;
        long completed;
        long rnnCpuNanos;

        ThreadSampler(long startNanos, int w0, int w1) {
            super("carico-campionatore");
            setDaemon(true);
            this.startNanos = startNanos;
            this.w0 = w0;
            this.w1 = w1;
        }

        @Override
        public void run() {
            ThreadPoolExecutor ex = rnnExecutor();
            long rnnId = -1;
            long cpuAtWarm = -1;
            long completedAtWarm = 0;
            boolean warmSeen = false;
            boolean endSeen = false;
            while (!stop) {
                long w = (System.nanoTime() - startNanos) / 1_000_000L / TICK_MS;
                if (rnnId < 0) {
                    rnnId = idOfThread("PrismaAC-rnn");
                    if (rnnId >= 0 && warmSeen) {
                        cpuAtWarm = 0; // the rnn thread started after the warm-up: all its CPU is measured
                    }
                }
                if (w >= w0 && !warmSeen && ex != null) {
                    warmSeen = true;
                    completedAtWarm = ex.getCompletedTaskCount();
                    if (rnnId >= 0) {
                        cpuAtWarm = THREADS.getThreadCpuTime(rnnId);
                    }
                }
                if (w >= w0 && w < w1 && ex != null) {
                    long q = ex.getQueue().size();
                    queueMax = Math.max(queueMax, q);
                    queueSum += q;
                    queueSamples++;
                }
                if (w >= w1 && warmSeen && !endSeen) {
                    endSeen = true;
                    completed = ex.getCompletedTaskCount() - completedAtWarm;
                    if (rnnId >= 0 && cpuAtWarm >= 0) {
                        rnnCpuNanos = THREADS.getThreadCpuTime(rnnId) - cpuAtWarm;
                    }
                }
                LockSupport.parkNanos(TICK_MS * 1_000_000L);
            }
        }

        void halt() throws InterruptedException {
            stop = true;
            join();
        }
    }

    static ThreadPoolExecutor rnnExecutor() {
        try {
            java.lang.reflect.Field f = RnnService.class.getDeclaredField("executor");
            f.setAccessible(true);
            return (ThreadPoolExecutor) f.get(null);
        } catch (ReflectiveOperationException broken) {
            return null;
        }
    }

    static long idOfThread(String name) {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals(name)) {
                return t.getId();
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ JFR

    static int jfrMillis() {
        return Integer.getInteger("load.jfrMs", 1);
    }

    static final class Profiler {
        jdk.jfr.Recording recording;
        Path file;

        void start() {
            try {
                file = Files.createTempFile("prisma-carico-", ".jfr");
            } catch (IOException broken) {
                throw new IllegalStateException(broken);
            }
            recording = new jdk.jfr.Recording();
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(jfrMillis()));
            recording.enable("jdk.ObjectAllocationSample").with("throttle", "5000/s");
            recording.setToDisk(true);
            recording.start();
        }

        void stop() {
            if (recording != null && recording.getState() == jdk.jfr.RecordingState.RUNNING) {
                recording.stop();
            }
        }

        /**
         * Into {@code into}: CPU samples per bucket ("cpu.bucket"), sampled allocation bytes per bucket
         * ("alloc.bucket") and per allocated class ("allocClass.class").
         */
        void attribute(Map<String, String> checkNames, Map<String, Long> into) throws IOException {
            stop();
            recording.dump(file);
            recording.close();
            for (jdk.jfr.consumer.RecordedEvent e : jdk.jfr.consumer.RecordingFile.readAllEvents(file)) {
                String type = e.getEventType().getName();
                boolean cpu = type.equals("jdk.ExecutionSample");
                boolean alloc = type.equals("jdk.ObjectAllocationSample");
                if (!cpu && !alloc) {
                    continue;
                }
                jdk.jfr.consumer.RecordedThread th = e.getThread(cpu ? "sampledThread" : "eventThread");
                if (th == null || th.getJavaName() == null || !th.getJavaName().startsWith("carico-")) {
                    continue;
                }
                jdk.jfr.consumer.RecordedStackTrace st = e.getStackTrace();
                if (st == null) {
                    continue;
                }
                String bucket = bucket(st, checkNames);
                if (cpu) {
                    into.merge("cpu." + bucket, 1L, Long::sum);
                    if (st.isTruncated()) {
                        into.merge("cpu.(pila troncata)", 1L, Long::sum);
                    }
                } else {
                    long weight = e.getLong("weight");
                    into.merge("alloc." + bucket, weight, Long::sum);
                    jdk.jfr.consumer.RecordedClass c = e.getClass("objectClass");
                    String where = topPrismaOrSimFrame(st);
                    into.merge("allocClass." + (c == null ? "?" : c.getName()) + " <- " + where, weight, Long::sum);
                }
            }
            Files.deleteIfExists(file);
        }
    }

    static boolean isDriverRun(jdk.jfr.consumer.RecordedMethod m) {
        String type = m.getType().getName();
        return (type.equals("sim.Bench") || type.equals("sim.AuraSim")) && m.getName().equals("run");
    }

    /**
     * The bucket of a stack: the outermost frame of a check class, else the outermost PrismaAC class below
     * PlayerData (CollisionSnapshot with the bench's block reads under it apart), else PlayerData, else the bench's
     * own method called by the driver, else the JDK.
     */
    static String bucket(jdk.jfr.consumer.RecordedStackTrace st, Map<String, String> checkNames) {
        List<jdk.jfr.consumer.RecordedFrame> frames = st.getFrames();
        String prisma = null;
        boolean playerData = false;
        boolean benchBlocks = false;
        boolean inDriver = false;
        String benchFrame = null;
        for (int i = frames.size() - 1; i >= 0; i--) {
            jdk.jfr.consumer.RecordedMethod m = frames.get(i).getMethod();
            String type = m.getType().getName();
            benchBlocks |= type.equals("sim.BenchBlocks") || type.startsWith("sim.World");
            if (checkNames.containsKey(type)) {
                return checkNames.get(type);
            }
            if (inDriver && benchFrame == null && type.startsWith("sim.") && !isDriverRun(m)) {
                benchFrame = type.substring(4) + "." + m.getName().replaceAll("\\$\\d+$", "");
            }
            if (isDriverRun(m)) {
                inDriver = true;
            }
            if (type.startsWith("dev.prisma.ac.")) {
                if (type.equals("dev.prisma.ac.data.PlayerData")) {
                    playerData = true;
                } else if (prisma == null) {
                    prisma = type.substring(type.lastIndexOf('.') + 1);
                }
            }
        }
        if ("CollisionSnapshot".equals(prisma) && benchBlocks) {
            return "(banco) blocchi letti per lo snapshot";
        }
        if (prisma != null) {
            return "(PrismaAC) " + prisma;
        }
        if (playerData) {
            return "(PrismaAC) PlayerData";
        }
        if (benchFrame != null) {
            return benchFrame.startsWith("LoadGate") || benchFrame.startsWith("LoadBench")
                    ? "(carico) cambio di turno" : "(banco) " + benchFrame;
        }
        return inDriver ? "(banco) corpo del driver" : "(JDK/altro)";
    }

    /** The innermost PrismaAC or bench method of a stack, for the allocation sources. */
    static String topPrismaOrSimFrame(jdk.jfr.consumer.RecordedStackTrace st) {
        for (jdk.jfr.consumer.RecordedFrame f : st.getFrames()) {
            String type = f.getMethod().getType().getName();
            if (type.startsWith("dev.prisma.ac.") || type.startsWith("sim.")) {
                return type.substring(type.lastIndexOf('.') + 1) + "." + f.getMethod().getName();
            }
        }
        return "?";
    }

    /** Check class name -> check name, from the checks of a PlayerData. */
    static Map<String, String> checkNames() {
        Map<String, String> out = new HashMap<>();
        PlayerData probe = new PlayerData(new UUID(0x114L, 0L), "sonda");
        for (Check c : probe.getChecks()) {
            out.put(c.getClass().getName(), c.getName());
        }
        return out;
    }

    // ------------------------------------------------------------------ numbers of one run

    /** Mean, p99 and max in ms of the windows [w0, w1), leaving out the windows marked in {@code skip}. */
    static double[] summary(long[] perWindow, int w0, int w1, boolean[] skip) {
        double[] v = new double[w1 - w0];
        int n = 0;
        double sum = 0;
        double max = 0;
        for (int i = w0; i < w1; i++) {
            if (skip != null && skip[i]) {
                continue;
            }
            v[n] = perWindow[i] / 1e6;
            sum += v[n];
            max = Math.max(max, v[n]);
            n++;
        }
        if (n == 0) {
            return new double[]{0, 0, 0};
        }
        double[] sorted = Arrays.copyOf(v, n);
        Arrays.sort(sorted);
        double p99 = sorted[Math.min(n - 1, (int) Math.ceil(n * 0.99) - 1)];
        return new double[]{sum / n, p99, max};
    }

    static long[] add(long[] a, long[] b, int sign) {
        long[] out = new long[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i] + sign * b[i];
        }
        return out;
    }

    static void put(Map<String, Double> out, String key, double[] s) {
        out.put(key + ".media", s[0]);
        out.put(key + ".p99", s[1]);
        out.put(key + ".max", s[2]);
    }

    /** The numbers of a run, by key (ms per tick unless the key says otherwise). */
    static Map<String, Double> numbers(Run r) {
        int w0 = warmSeconds * 20;
        int w1 = (warmSeconds + measureSeconds) * 20;
        int ticks = w1 - w0;
        Stats s = r.stats;
        Map<String, Double> out = new LinkedHashMap<>();
        long[] main = s.ns[LoadGate.MAIN];
        long[] pkt = s.ns[LoadGate.PACKET];
        long[] both = add(main, pkt, 1);
        long[] mainPrisma = add(main, s.partNs[LoadGate.PART_BENCH], -1);
        long[] bothPrisma = add(mainPrisma, pkt, 1);
        put(out, "main", summary(main, w0, w1, null));
        put(out, "pacchetti", summary(pkt, w0, w1, null));
        put(out, "somma", summary(both, w0, w1, null));
        put(out, "main.prisma", summary(mainPrisma, w0, w1, null));
        put(out, "somma.prisma", summary(bothPrisma, w0, w1, null));
        put(out, "main.senzagc", summary(main, w0, w1, s.gc));
        put(out, "pacchetti.senzagc", summary(pkt, w0, w1, s.gc));
        put(out, "somma.senzagc", summary(both, w0, w1, s.gc));
        put(out, "main.prisma.senzagc", summary(mainPrisma, w0, w1, s.gc));
        put(out, "somma.prisma.senzagc", summary(bothPrisma, w0, w1, s.gc));
        int gcTicks = 0;
        long gcMs = 0;
        long gcMax = 0;
        for (int w = w0; w < w1; w++) {
            if (s.gc[w]) {
                gcTicks++;
                gcMs += s.gcMillis[w];
                gcMax = Math.max(gcMax, s.gcMillis[w]);
            }
        }
        out.put("gc.tick", (double) gcTicks);
        out.put("gc.ms.totale", (double) gcMs);
        out.put("gc.ms.max", (double) gcMax);
        String[] parts = {"prisma", "banco", "snapshot"};
        long allocMain = 0;
        long allocPkt = 0;
        long[] partNs = new long[3];
        long[] partAlloc = new long[3];
        for (int w = w0; w < w1; w++) {
            allocMain += s.alloc[LoadGate.MAIN][w];
            allocPkt += s.alloc[LoadGate.PACKET][w];
            for (int p = 0; p < 3; p++) {
                partNs[p] += s.partNs[p][w];
                partAlloc[p] += s.partAlloc[p][w];
            }
        }
        out.put("alloc.main.KB", allocMain / 1024.0 / ticks);
        out.put("alloc.pacchetti.KB", allocPkt / 1024.0 / ticks);
        for (int p = 0; p < 3; p++) {
            out.put("parte." + parts[p] + ".ms", partNs[p] / 1e6 / ticks);
            out.put("parte." + parts[p] + ".allocKB", partAlloc[p] / 1024.0 / ticks);
        }
        Map<Kind, Integer> counts = new LinkedHashMap<>();
        for (Player p : r.players) {
            counts.merge(p.kind, 1, Integer::sum);
        }
        for (Kind k : Kind.values()) {
            int c = counts.getOrDefault(k, 0);
            if (c > 0) {
                double perTick = (double) c * ticks;
                out.put("tipo." + k.label + ".main.us", s.byType[k.ordinal()][LoadGate.MAIN] / 1e3 / perTick);
                out.put("tipo." + k.label + ".pacchetti.us", s.byType[k.ordinal()][LoadGate.PACKET] / 1e3 / perTick);
            }
        }
        int benchPlayers = r.n - counts.getOrDefault(Kind.COMBAT, 0);
        if (benchPlayers > 0) {
            double pt = (double) benchPlayers * ticks;
            out.put("snapshot.us.giocatore", partNs[LoadGate.PART_SNAPSHOT] / 1e3 / pt);
            out.put("banco.us.giocatore", partNs[LoadGate.PART_BENCH] / 1e3 / pt);
            if (!r.realTime && s.cellsStart >= 0) {
                out.put("celle.giocatore", (s.cellsEnd - s.cellsStart) / pt);
                out.put("posizioni.giocatore", (s.positionsEnd - s.positionsStart) / pt);
            }
        }
        out.put("heap.KB.giocatore", r.heapPerPlayerKb);
        out.put("giro.s", r.wallSeconds);
        out.put("errori", (double) r.errors);
        long total = 0;
        for (Map.Entry<String, LongAdder> e : s.flags.entrySet()) {
            total += e.getValue().sum();
            out.put("flag." + e.getKey(), (double) e.getValue().sum());
        }
        out.put("flag", (double) total);
        if (r.realTime) {
            out.put("ritardo.medio.ms", s.lagCount.sum() == 0 ? 0 : s.lagSum.sum() / 1e6 / s.lagCount.sum());
            out.put("ritardo.max.ms", s.maxLagNanos.get() / 1e6);
            out.put("attesa.main.ms", s.mainWait.sum() / 1e6 / ticks);
            out.put("attesa.pacchetti.ms", s.packetWait.sum() / 1e6 / ticks);
            out.put("rnn.coda.max", (double) r.rnnQueueMax);
            out.put("rnn.coda.media", r.rnnQueueMean);
            out.put("rnn.compiti", (double) r.rnnCompleted);
            out.put("rnn.cpu.ms", r.rnnCpuSeconds * 1e3 / ticks);
        }
        return out;
    }

    static String f3(Map<String, Double> m, String key) {
        Double v = m.get(key);
        return v == null ? "-" : String.format(Locale.ROOT, "%.3f", v);
    }

    static String trio(Map<String, Double> m, String key) {
        return "mean " + f3(m, key + ".media") + "  p99 " + f3(m, key + ".p99") + "  max " + f3(m, key + ".max");
    }

    static void print(Run r, Map<String, Double> m) {
        Stats s = r.stats;
        System.out.printf(Locale.ROOT, "CARICO players=%d config=%s %s  (run %.0f s, errors %d)%n", r.n, r.config,
                r.realTime ? "REAL TIME" : "turns", r.wallSeconds, r.errors);
        System.out.println("  main ms/tick:                     " + trio(m, "main"));
        System.out.println("  packets ms/tick (sum):            " + trio(m, "pacchetti"));
        System.out.println("  main+packets ms/tick:             " + trio(m, "somma"));
        System.out.println("  main PrismaAC only (no bench):    " + trio(m, "main.prisma"));
        System.out.println("  main+packets PrismaAC only:       " + trio(m, "somma.prisma"));
        System.out.printf(Locale.ROOT, "  ticks with a GC pause: %.0f (pauses %.0f ms in all, max %.0f ms in one tick)%n",
                m.get("gc.tick"), m.get("gc.ms.totale"), m.get("gc.ms.max"));
        System.out.println("  without GC ticks:    main " + trio(m, "main.senzagc"));
        System.out.println("                       packets " + trio(m, "pacchetti.senzagc"));
        System.out.println("                       sum " + trio(m, "somma.senzagc"));
        System.out.println("                       sum PrismaAC only " + trio(m, "somma.prisma.senzagc"));
        System.out.printf(Locale.ROOT,
                "  main split: PrismaAC %.3f, snapshot %.3f, bench %.3f ms/tick; allocations KB/tick: PrismaAC %.1f, snapshot %.1f, bench %.1f%n",
                m.get("parte.prisma.ms"), m.get("parte.snapshot.ms"), m.get("parte.banco.ms"),
                m.get("parte.prisma.allocKB"), m.get("parte.snapshot.allocKB"), m.get("parte.banco.allocKB"));
        System.out.printf(Locale.ROOT, "  allocations KB/tick: main %.1f  packets %.1f%n", m.get("alloc.main.KB"),
                m.get("alloc.pacchetti.KB"));
        for (Kind k : Kind.values()) {
            if (m.containsKey("tipo." + k.label + ".main.us")) {
                System.out.printf(Locale.ROOT, "  %-14s us/player/tick: main %.1f  packets %.1f%n", k.label,
                        m.get("tipo." + k.label + ".main.us"), m.get("tipo." + k.label + ".pacchetti.us"));
            }
        }
        if (m.containsKey("snapshot.us.giocatore")) {
            System.out.printf(Locale.ROOT,
                    "  walking/digging/standing, per player-tick: CollisionSnapshot.build %.1f us, bench work %.1f us, cells read %s, positions sampled %s%n",
                    m.get("snapshot.us.giocatore"), m.get("banco.us.giocatore"), f3(m, "celle.giocatore"),
                    f3(m, "posizioni.giocatore"));
        }
        System.out.printf(Locale.ROOT, "  segments measured: packets %d, main %d, simulation %d%n",
                s.segments[LoadGate.PACKET], s.segments[LoadGate.MAIN], s.segments[LoadGate.SIM]);
        System.out.printf(Locale.ROOT, "  heap per player: %.1f KB%n", r.heapPerPlayerKb);
        if (r.realTime) {
            System.out.printf(Locale.ROOT, "  delay behind real time: mean %.2f ms, max %.1f ms%n",
                    m.get("ritardo.medio.ms"), m.get("ritardo.max.ms"));
            System.out.printf(Locale.ROOT, "  wait on the locks: main %.3f ms/tick, packets %.3f ms/tick%n",
                    m.get("attesa.main.ms"), m.get("attesa.pacchetti.ms"));
            System.out.printf(Locale.ROOT, "  rnn: queue max %.0f, mean %.2f, tasks %.0f, CPU %.3f ms/tick%n",
                    m.get("rnn.coda.max"), m.get("rnn.coda.media"), m.get("rnn.compiti"), m.get("rnn.cpu.ms"));
        } else {
            System.out.println("  flags (all human): " + m.get("flag").longValue() + " " + new TreeMap<>(toLongs(s.flags)));
            if (!s.flagLog.isEmpty()) {
                System.out.println("  flags per type: " + new TreeMap<>(toLongs(s.flagsByType)));
                for (String line : s.flagLog) {
                    System.out.println("    flag: " + line);
                }
            }
        }
    }

    static Map<String, Long> toLongs(Map<String, LongAdder> in) {
        Map<String, Long> out = new HashMap<>();
        in.forEach((k, v) -> out.put(k, v.sum()));
        return out;
    }

    // ------------------------------------------------------------------ one scenario (a JVM of its own)

    /**
     * The child JVM: one scenario from the system properties load.n, load.config, load.rep, load.jfr, load.off,
     * load.kind (turni, reale, solo), load.id (solo), and its numbers written to load.out.
     */
    static void scenario() throws Exception {
        int n = Integer.getInteger("load.n", 50);
        String config = System.getProperty("load.config", FACTORY);
        int rep = Integer.getInteger("load.rep", 0);
        long seed = Long.getLong("load.seed", 114L) + rep;
        boolean jfr = Boolean.getBoolean("load.jfr");
        String offName = System.getProperty("load.off", "");
        String kind = System.getProperty("load.kind", "turni");
        Set<String> off = offName.isEmpty() ? Collections.emptySet() : Collections.singleton(offName);
        boolean allOn = config.equals(ALL_ON);
        Map<String, Long> out = new TreeMap<>();
        installFakeWeights();
        try {
            if (allOn) {
                installFakeModel();
            }
            loadSettings(allOn, off);
            Map<String, Boolean> enabled = enabledChecks();
            long on = enabled.values().stream().filter(b -> b).count();
            System.out.println("checks that compute (" + config + (off.isEmpty() ? "" : " without " + offName) + "): "
                    + on + " of " + enabled.size());
            if (kind.equals("solo")) {
                alone(n, seed, Integer.getInteger("load.id", 0));
                return;
            }
            Map<String, String> names = checkNames();
            Profiler prof = jfr ? new Profiler() : null;
            if (kind.equals("reale")) {
                RnnService.start(java.util.logging.Logger.getLogger("carico"));
            }
            Run r;
            try {
                r = run(n, config + (off.isEmpty() ? "" : " without " + offName), seed, kind.equals("reale"),
                        prof == null ? null : prof::start, prof == null ? null : prof::stop);
            } finally {
                if (kind.equals("reale")) {
                    RnnService.stop();
                }
            }
            Map<String, Double> m = numbers(r);
            print(r, m);
            Properties props = new Properties();
            m.forEach((k, v) -> props.setProperty("n." + k, Double.toString(v)));
            StringBuilder ids = new StringBuilder();
            for (int id : new TreeSet<>(r.stats.flaggedIds)) {
                ids.append(ids.length() == 0 ? "" : ",").append(id);
            }
            props.setProperty("flaggedIds", ids.toString());
            if (prof != null) {
                prof.attribute(names, out);
                out.forEach((k, v) -> props.setProperty("j." + k, Long.toString(v)));
            }
            String file = System.getProperty("load.out");
            if (file != null) {
                try (OutputStream o = new FileOutputStream(file)) {
                    props.store(o, null);
                }
            }
        } finally {
            AimModelCheck.testModel = null;
            Clock.release();
            deleteFakeWeights();
        }
    }

    /** One player of the roster alone, in this JVM: no other driver, no turns; its flags with their ticks. */
    static void alone(int n, long seed, int id) {
        Player p = roster(n, seed, new ReentrantLock()).get(id);
        Stats stats = new Stats(10);
        LoadGate.hook = new Alone(sinkFor(stats));
        CURRENT.set(p);
        int seconds = warmSeconds + measureSeconds + 2;
        try {
            drive(p, seconds, field());
        } finally {
            CURRENT.remove();
            LoadGate.hook = null;
            Check.testSink = null;
            Clock.release();
        }
        System.out.println("ALONE " + p.describe() + ", seed " + p.seed + ": flag " + new TreeMap<>(toLongs(stats.flags)));
        for (String line : stats.flagLog) {
            System.out.println("    flag: " + line);
        }
    }

    // ------------------------------------------------------------------ the parent: scenarios in fresh JVMs

    static Path argFile;

    /** The class path and the JVM options of this JVM, for the children, in an argument file. */
    static void writeArgFile() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("-cp\n\"").append(System.getProperty("java.class.path").replace('\\', '/')).append("\"\n");
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (a.startsWith("-agentlib") || a.startsWith("-javaagent") || a.startsWith("-Dload.")) {
                continue;
            }
            sb.append('"').append(a.replace('\\', '/')).append("\"\n");
        }
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith("load.")) {
                sb.append("\"-D").append(key).append('=').append(System.getProperty(key).replace('\\', '/'))
                        .append("\"\n");
            }
        }
        argFile = Files.createTempFile("prisma-carico-", ".args");
        Files.write(argFile, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** One scenario in a fresh JVM; its numbers. */
    static Properties fork(String... props) throws IOException, InterruptedException {
        Path out = Files.createTempFile("prisma-carico-", ".properties");
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
            cmd.add("@" + argFile.toString());
            for (String p : props) {
                cmd.add("-D" + p);
            }
            cmd.add("-Dload.out=" + out);
            cmd.add("sim.LoadBench");
            cmd.add("scenario");
            System.out.println();
            System.out.println("=== scenario " + String.join(" ", props));
            System.out.flush();
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            int code = proc.waitFor();
            Properties result = new Properties();
            if (Files.size(out) > 0) {
                try (InputStream in = new FileInputStream(out.toFile())) {
                    result.load(in);
                }
            }
            if (code != 0) {
                System.out.println("!!! scenario exited with code " + code);
                result.setProperty("uscita", Integer.toString(code));
            }
            return result;
        } finally {
            Files.deleteIfExists(out);
        }
    }

    static double num(Properties p, String key) {
        String v = p.getProperty("n." + key);
        return v == null ? Double.NaN : Double.parseDouble(v);
    }

    static double median(List<Double> v) {
        List<Double> sorted = new ArrayList<>(v);
        Collections.sort(sorted);
        return sorted.isEmpty() ? Double.NaN : sorted.get(sorted.size() / 2);
    }

    static final String[] TABLE_KEYS = {
            "main.media", "main.p99", "main.max", "pacchetti.media", "pacchetti.p99", "pacchetti.max",
            "somma.media", "somma.p99", "main.prisma.media", "main.prisma.p99", "somma.prisma.media",
            "somma.prisma.p99", "main.senzagc.p99", "pacchetti.senzagc.p99", "somma.senzagc.p99", "somma.senzagc.max",
            "somma.prisma.senzagc.p99", "gc.tick", "gc.ms.max", "parte.prisma.ms", "parte.snapshot.ms",
            "parte.banco.ms", "alloc.main.KB", "alloc.pacchetti.KB", "parte.prisma.allocKB",
            "parte.snapshot.allocKB", "parte.banco.allocKB", "snapshot.us.giocatore", "banco.us.giocatore",
            "celle.giocatore", "posizioni.giocatore", "tipo.cammino.main.us", "tipo.cammino.pacchetti.us",
            "tipo.combattimento.main.us", "tipo.combattimento.pacchetti.us", "tipo.scavo.main.us",
            "tipo.scavo.pacchetti.us", "tipo.fermo.main.us", "tipo.fermo.pacchetti.us", "heap.KB.giocatore",
            "flag", "giro.s"};

    static void printEnabled() throws IOException {
        Map<String, Map<String, Boolean>> byConfig = new LinkedHashMap<>();
        installFakeWeights();
        try {
            loadSettings(false, Collections.emptySet());
            byConfig.put(FACTORY, enabledChecks());
            installFakeModel();
            loadSettings(true, Collections.emptySet());
            byConfig.put(ALL_ON, enabledChecks());
        } finally {
            AimModelCheck.testModel = null;
            deleteFakeWeights();
        }
        Map<String, Boolean> a = byConfig.get(FACTORY);
        Map<String, Boolean> b = byConfig.get(ALL_ON);
        List<String> changed = new ArrayList<>();
        for (String name : a.keySet()) {
            if (!a.get(name).equals(b.get(name))) {
                changed.add(name + " (" + (a.get(name) ? "on" : "off") + " -> " + (b.get(name) ? "on" : "off") + ")");
            }
        }
        System.out.printf(Locale.ROOT, "CHECKS THAT COMPUTE: fabbrica %d of %d, tutto-acceso %d of %d; changing: %s%n",
                a.values().stream().filter(x -> x).count(), a.size(), b.values().stream().filter(x -> x).count(),
                b.size(), changed);
        System.out.println("  (alerts: 1 does not change the cost in the bench: without the plugin every flag goes to the sink, as with alerts 0)");
    }

    public static void main(String[] args) throws Exception {
        PeStub.install();
        String mode = args.length > 0 ? args[0] : "corto";
        if (mode.equals("scenario")) {
            scenario();
            return;
        }
        Runtime rt = Runtime.getRuntime();
        System.out.printf(Locale.ROOT, "machine: %s, %d logical cores, RAM %.0f GB, JDK %s, heap max %.1f GB, GC %s%n",
                System.getenv().getOrDefault("PROCESSOR_IDENTIFIER", System.getProperty("os.arch")),
                rt.availableProcessors(),
                ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
                        .getTotalMemorySize() / 1e9,
                System.getProperty("java.version"), rt.maxMemory() / 1e9,
                Arrays.stream(GCS).map(GarbageCollectorMXBean::getName).reduce((x, y) -> x + ", " + y).orElse("?"));
        System.out.printf(Locale.ROOT, "duration: %d s of warm-up + %d s measured per run; a new JVM per scenario%n",
                warmSeconds, measureSeconds);
        printEnabled();
        writeArgFile();
        try {
            if (mode.equals("reale")) {
                fork("load.kind=reale", "load.n=" + Integer.getInteger("load.players", 50));
                return;
            }
            boolean full = mode.equals("completo");
            int[] counts = full ? new int[]{10, 30, 50, 100} : new int[]{10, 50};
            String only = System.getProperty("load.players", "");
            if (!only.isEmpty()) {
                counts = Arrays.stream(only.split(",")).mapToInt(s -> Integer.parseInt(s.trim())).toArray();
            }
            int reps = Integer.getInteger("load.reps", full ? 3 : 1);
            int jfrReps = Integer.getInteger("load.jfrReps", full ? 3 : 1);
            Map<String, List<Properties>> timing = new LinkedHashMap<>();
            // the timing runs, no profiler: the configs alternate inside each repetition
            for (int n : counts) {
                for (int rep = 0; rep < reps; rep++) {
                    String[] order = rep % 2 == 0 ? new String[]{FACTORY, ALL_ON} : new String[]{ALL_ON, FACTORY};
                    for (String config : order) {
                        Properties p = fork("load.n=" + n, "load.config=" + config, "load.rep=" + rep);
                        timing.computeIfAbsent(n + " " + config, k -> new ArrayList<>()).add(p);
                    }
                }
            }
            // the JFR runs, apart: the ranking (50 players, factory, the same seeds)
            Map<String, Long> jfr = new TreeMap<>();
            for (int rep = 0; rep < jfrReps; rep++) {
                Properties p = fork("load.n=50", "load.config=" + FACTORY, "load.rep=" + rep, "load.jfr=true");
                for (String k : p.stringPropertyNames()) {
                    if (k.startsWith("j.")) {
                        jfr.merge(k.substring(2), Long.parseLong(p.getProperty(k)), Long::sum);
                    }
                }
            }
            // the flagged players alone (no other driver, no turns)
            Set<String> soloDone = new HashSet<>();
            for (Map.Entry<String, List<Properties>> e : timing.entrySet()) {
                int n = Integer.parseInt(e.getKey().split(" ")[0]);
                for (int rep = 0; rep < e.getValue().size(); rep++) {
                    String ids = e.getValue().get(rep).getProperty("flaggedIds", "");
                    for (String id : ids.isEmpty() ? new String[0] : ids.split(",")) {
                        String key = n + "/" + rep + "/" + id;
                        if (soloDone.size() < 6 && soloDone.add(key)) {
                            fork("load.kind=solo", "load.n=" + n, "load.rep=" + rep, "load.id=" + id,
                                    "load.config=" + e.getKey().split(" ")[1]);
                        }
                    }
                }
            }
            System.out.println();
            System.out.println("================================================================ SUMMARY");
            printEnabled();
            System.out.println("MEDIANS over " + reps + " repetitions (ms/tick unless written otherwise; [the values of each run]):");
            for (Map.Entry<String, List<Properties>> e : timing.entrySet()) {
                System.out.println("  " + e.getKey() + ":");
                for (String key : TABLE_KEYS) {
                    List<Double> v = new ArrayList<>();
                    for (Properties p : e.getValue()) {
                        double x = num(p, key);
                        if (!Double.isNaN(x)) {
                            v.add(x);
                        }
                    }
                    if (!v.isEmpty()) {
                        StringBuilder all = new StringBuilder();
                        for (double x : v) {
                            all.append(all.length() == 0 ? "" : " ").append(String.format(Locale.ROOT, "%.3f", x));
                        }
                        System.out.printf(Locale.ROOT, "    %-34s %10.3f   [%s]%n", key, median(v), all);
                    }
                }
            }
            Map<String, String> names = checkNames();
            printJfr(jfr, jfrReps, new HashSet<>(names.values()));
            if (full) {
                List<Properties> base = timing.get("50 " + FACTORY);
                ablation(jfr, new HashSet<>(names.values()), base);
                fork("load.kind=reale", "load.n=50");
            }
        } finally {
            Files.deleteIfExists(argFile);
        }
    }

    static List<Map.Entry<String, Long>> ranking(Map<String, Long> jfr, String prefix) {
        List<Map.Entry<String, Long>> list = new ArrayList<>();
        for (Map.Entry<String, Long> e : jfr.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                list.add(Map.entry(e.getKey().substring(prefix.length()), e.getValue()));
            }
        }
        list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        return list;
    }

    static void printJfr(Map<String, Long> jfr, int reps, Set<String> checks) {
        long total = 0;
        for (Map.Entry<String, Long> e : ranking(jfr, "cpu.")) {
            if (!e.getKey().startsWith("(pila")) {
                total += e.getValue();
            }
        }
        System.out.println("JFR 50 players, factory, sum of " + reps + " runs: " + total
                + " CPU samples (ExecutionSample " + jfrMillis() + " ms, player threads)");
        for (Map.Entry<String, Long> e : ranking(jfr, "cpu.")) {
            System.out.printf(Locale.ROOT, "  %-46s %7d  %5.1f%%%s%s%n", e.getKey(), e.getValue(),
                    100.0 * e.getValue() / Math.max(1, total), checks.contains(e.getKey()) ? "  [check]" : "",
                    e.getValue() < 50 ? "  noise" : "");
        }
        long allocTotal = 0;
        for (Map.Entry<String, Long> e : ranking(jfr, "alloc.")) {
            allocTotal += e.getValue();
        }
        System.out.printf(Locale.ROOT, "JFR sampled allocations (ObjectAllocationSample, estimated weight): %.0f MB%n",
                allocTotal / 1e6);
        for (Map.Entry<String, Long> e : ranking(jfr, "alloc.")) {
            if (e.getValue() * 200 >= allocTotal) {
                System.out.printf(Locale.ROOT, "  %-46s %9.1f MB  %5.1f%%%n", e.getKey(), e.getValue() / 1e6,
                        100.0 * e.getValue() / Math.max(1, allocTotal));
            }
        }
        System.out.println("  allocated classes (<- innermost PrismaAC or bench method), the first 25:");
        int shown = 0;
        for (Map.Entry<String, Long> e : ranking(jfr, "allocClass.")) {
            if (shown++ >= 25) {
                break;
            }
            System.out.printf(Locale.ROOT, "    %-80s %9.1f MB  %5.1f%%%n", e.getKey(), e.getValue() / 1e6,
                    100.0 * e.getValue() / Math.max(1, allocTotal));
        }
    }

    /** The top 10 checks of the JFR ranking, each turned off in turn: 50 players, factory, repetition 0's seed. */
    static void ablation(Map<String, Long> jfr, Set<String> checks, List<Properties> base)
            throws IOException, InterruptedException {
        List<String> top = new ArrayList<>();
        for (Map.Entry<String, Long> e : ranking(jfr, "cpu.")) {
            if (checks.contains(e.getKey()) && top.size() < 10) {
                top.add(e.getKey());
            }
        }
        System.out.println("ABLATION (50 players, factory, seed of repetition 0, one JVM per check): " + top);
        List<String> lines = new ArrayList<>();
        double baseMain = num(base.get(0), "main.media");
        double basePkt = num(base.get(0), "pacchetti.media");
        double spreadMain = 0;
        double spreadPkt = 0;
        for (Properties a : base) {
            for (Properties b : base) {
                spreadMain = Math.max(spreadMain, Math.abs(num(a, "main.media") - num(b, "main.media")));
                spreadPkt = Math.max(spreadPkt, Math.abs(num(a, "pacchetti.media") - num(b, "pacchetti.media")));
            }
        }
        for (String check : top) {
            Properties r = fork("load.n=50", "load.config=" + FACTORY, "load.rep=0", "load.off=" + check);
            lines.add(String.format(Locale.ROOT, "  without %-24s main %+.3f ms/tick  packets %+.3f ms/tick", check,
                    baseMain - num(r, "main.media"), basePkt - num(r, "pacchetti.media")));
        }
        System.out.println();
        System.out.println("ABLATION: mean saving when removing the check (base: factory 50, repetition 0, main "
                + String.format(Locale.ROOT, "%.3f", baseMain) + " packets " + String.format(Locale.ROOT, "%.3f", basePkt)
                + "); spread between the repetitions of the base: main "
                + String.format(Locale.ROOT, "%.3f", spreadMain) + " packets " + String.format(Locale.ROOT, "%.3f", spreadPkt));
        lines.forEach(System.out::println);
    }
}
