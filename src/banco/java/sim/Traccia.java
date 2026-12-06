package sim;

import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.aim.AimRnnCheck;
import dev.prisma.ac.data.ClientEntityView;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Replay of a real recording ({@code /prisma record}) inside the real AIM checks (0.12.1).
 *
 * <h3>What it is for</h3>
 * Recordings of a session with a cheat are the only real data there is: before, they were read by hand
 * (Python scripts); now they are fed back through {@code PlayerData} and you see which checks would fire with
 * the current code. You can also compare with a different setting (e.g. the scaffold gate off).
 *
 * <h3>Two replays</h3>
 * <ul>
 *   <li><b>Rotations only</b> (every recording): one row per rotation packet, sent 50 ms apart, and a hit every 13
 *       rows with {@code inCombat} true (the rhythm of the sword cooldown). It holds for the checks that look at
 *       rotations and at being in combat (factor, snap, smoothing, quantization, heuristic, pattern, ...).</li>
 *   <li><b>With the target</b> (recordings with {@code #AIM} rows): tick by tick, in the order of the client: the
 *       hit, the movement packet (eyes at the start of the next tick), the rotation, the tick end. The target is put
 *       exactly where the client drew it ({@link ClientEntityView#benchShow}, both candidates), so the checks that
 *       need it (reaction, assist, lockpoint, triggerbot...) see what they saw on the server.</li>
 * </ul>
 *
 * <h3>What is NOT faithful</h3>
 * The real attacks are not recorded: a hit is made up when the crosshair of the tick is on the target's box within
 * 3 blocks, at most one every {@link #HIT_TICKS} ticks (the sword cooldown). The checks that judge the hit itself
 * (its timing, reach, the box at that moment) are reported apart and do not count ({@link #HIT_JUDGES}). The feet
 * are the eyes minus 1.62 (sneaking is not recorded) and the client is always on ground: only Aim and Combat flags
 * are reported.
 *
 * <pre>./gradlew bancoTraccia --args="C:\path\a.csv C:\path\records"</pre>
 * A folder stands for all the {@code .csv} files in it.
 */
public final class Traccia {

    private Traccia() {
    }

    /** Rotation rows: tick,yaw,pitch,deltaYaw,deltaPitch,onGround,inCombat,... (not the #MOVE rows or the header). */
    private static List<double[]> read(Path csv) throws IOException {
        List<double[]> rows = new ArrayList<>();
        try (BufferedReader in = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("tick")) {
                    continue;
                }
                String[] c = line.split(",");
                if (c.length < 7) {
                    continue;
                }
                rows.add(new double[]{Double.parseDouble(c[1]), Double.parseDouble(c[2]),
                        c[6].equals("true") ? 1.0 : 0.0});
            }
        }
        return rows;
    }

    /** Standing eye height: the feet are the recorded eyes minus this. */
    private static final double EYE = 1.62;

    /** Fewest ticks between two made-up hits (sword cooldown, 12.5 ticks). */
    private static final int HIT_TICKS = 12;

    /** Checks that judge the hit itself: on made-up hits their flags mean nothing. */
    static final Set<String> HIT_JUDGES = Set.of("autoclicker", "reach", "hitbox", "backtrack", "hitflick",
            "triggerbot", "criticals", "multiaction", "keepsprint");

    /** true if the view (yaw, pitch) from the eyes hits the box within 3 blocks (slab test). */
    static boolean onTarget(double[] eye, float yaw, float pitch, double[] feet, double width, double height) {
        double ry = Math.toRadians(yaw);
        double rp = Math.toRadians(pitch);
        double[] dir = {-Math.sin(ry) * Math.cos(rp), -Math.sin(rp), Math.cos(ry) * Math.cos(rp)};
        double half = width / 2.0;
        double[] min = {feet[0] - half, feet[1], feet[2] - half};
        double[] max = {feet[0] + half, feet[1] + height, feet[2] + half};
        double near = 0.0;
        double far = 3.0;
        for (int a = 0; a < 3; a++) {
            if (Math.abs(dir[a]) < 1e-9) {
                if (eye[a] < min[a] || eye[a] > max[a]) {
                    return false;
                }
                continue;
            }
            double t1 = (min[a] - eye[a]) / dir[a];
            double t2 = (max[a] - eye[a]) / dir[a];
            near = Math.max(near, Math.min(t1, t2));
            far = Math.min(far, Math.max(t1, t2));
            if (near > far) {
                return false;
            }
        }
        return true;
    }

    /** One client tick of a recording with #AIM rows. */
    static final class Tick {
        float yaw;
        float pitch;
        boolean rotated;
        boolean inCombat;
        int target;
        double[] eye;
        /** Where the client drew the target (null: not judgeable in that tick). */
        double[] early;
        double[] late;
        double width;
        double height;
        /** ms since the last hit given; -1 never, -2 a recording without the column. */
        long hitAgo = -2L;
        /** the player closest to the crosshair within the recorder's distance (0: nobody or not known). */
        int near;
        double[] nearEarly;
        double[] nearLate;
        double nearWidth;
        double nearHeight;
        /** a click (attack or arm swing) arrived in the tick; false also when the column is missing. */
        boolean click;
        /** the mob closest to the crosshair within the recorder's distance (0: none, or not known). */
        int mob;
        double[] mobEarly;
        double[] mobLate;
        double mobWidth;
        double mobHeight;
    }

    /**
     * The ticks of a recording, in order: the rotation rows since the previous #AIM row, closed by the #AIM row
     * (written at the client tick end: eyes at the start of the tick, target as drawn, final rotation).
     * Null if the recording has no #AIM rows.
     */
    static List<Tick> readTicks(Path csv) throws IOException {
        List<Tick> ticks = new ArrayList<>();
        Tick open = new Tick();
        boolean combat = false;
        try (BufferedReader in = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#AIM ") && !line.startsWith("#AIM tick")) {
                    String[] c = line.substring(5).split(",", -1);
                    if (c.length < 15) {
                        continue;
                    }
                    open.target = Integer.parseInt(c[1]);
                    open.eye = new double[]{Double.parseDouble(c[2]), Double.parseDouble(c[3]), Double.parseDouble(c[4])};
                    if (!c[5].isEmpty()) {
                        open.early = new double[]{Double.parseDouble(c[5]), Double.parseDouble(c[6]), Double.parseDouble(c[7])};
                        open.late = new double[]{Double.parseDouble(c[8]), Double.parseDouble(c[9]), Double.parseDouble(c[10])};
                        open.width = Double.parseDouble(c[11]);
                        open.height = Double.parseDouble(c[12]);
                    }
                    if (!open.rotated) {
                        open.yaw = Float.parseFloat(c[13]);
                        open.pitch = Float.parseFloat(c[14]);
                    }
                    if (c.length >= 28) {
                        open.hitAgo = c[15].isEmpty() ? -1L : Long.parseLong(c[15]);
                        if (!c[17].isEmpty() && !c[20].isEmpty()) {
                            open.near = Integer.parseInt(c[17]);
                            open.nearEarly = new double[]{Double.parseDouble(c[20]), Double.parseDouble(c[21]),
                                    Double.parseDouble(c[22])};
                            open.nearLate = new double[]{Double.parseDouble(c[23]), Double.parseDouble(c[24]),
                                    Double.parseDouble(c[25])};
                            open.nearWidth = Double.parseDouble(c[26]);
                            open.nearHeight = Double.parseDouble(c[27]);
                        }
                        open.click = c.length >= 29 && c[28].equals("1");
                        if (c.length >= 41 && !c[30].isEmpty() && !c[33].isEmpty()) {
                            open.mob = Integer.parseInt(c[30]);
                            open.mobEarly = new double[]{Double.parseDouble(c[33]), Double.parseDouble(c[34]),
                                    Double.parseDouble(c[35])};
                            open.mobLate = new double[]{Double.parseDouble(c[36]), Double.parseDouble(c[37]),
                                    Double.parseDouble(c[38])};
                            open.mobWidth = Double.parseDouble(c[39]);
                            open.mobHeight = Double.parseDouble(c[40]);
                        }
                    }
                    open.inCombat = combat;
                    ticks.add(open);
                    open = new Tick();
                } else if (!line.isEmpty() && Character.isDigit(line.charAt(0))) {
                    String[] c = line.split(",");
                    if (c.length < 7) {
                        continue;
                    }
                    open.yaw = Float.parseFloat(c[1]);
                    open.pitch = Float.parseFloat(c[2]);
                    open.rotated = true;
                    combat = c[6].equals("true");
                }
            }
        }
        return ticks.isEmpty() ? null : ticks;
    }

    /**
     * Replay with the target: the flags of the Aim and Combat checks; {@code blocks[0]} receives how many blocks the
     * reaction check evaluated (0 = the target never changed direction enough to measure anything).
     */
    static Map<String, Integer> replayAim(List<Tick> ticks, int[] blocks) {
        Map<String, Integer> flags = new TreeMap<>();
        replayHits = 0;
        replaySwings = 0;
        Check.testSink = (check, info) -> {
            String cat = check.getCategory();
            if (cat.equals("Aim") || cat.equals("Combat")) {
                flags.merge(check.getName(), 1, Integer::sum);
                RnnReplay log = rnnLog;
                if (log != null) {
                    log.flag(check.getName(), cat);
                }
            }
        };
        dev.prisma.ac.check.combat.KillAuraReactionCheck.testBlocks = b -> blocks[0]++;
        PlayerData d = new PlayerData(new UUID(0x77L, 0x78L), "traccia");
        d.setEntityId(9);
        hookSession(d);
        ClientEntityView view = d.getEntityView();
        long clock = 10_000_000L;
        Clock.set(clock);
        Tick first = ticks.get(0);
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
        d.handleMovement(first.eye[1] - EYE, first.eye[0], first.eye[2], true);
        d.handleRotation(new Vec2f(first.yaw, first.pitch));
        d.onTickEnd();
        Set<Integer> known = new HashSet<>();
        int sinceHit = HIT_TICKS;
        // a recording with the hitAgo column carries the real hits, and who is near the crosshair
        boolean realHits = false;
        for (Tick t : ticks) {
            realHits |= t.hitAgo != -2L;
        }
        long hitAgoBefore = -1L;
        int nearShown = 0;
        int mobShown = 0;
        for (int i = 0; i < ticks.size(); i++) {
            Tick t = ticks.get(i);
            clock += 50L;
            Clock.set(clock);
            // the player closest to the crosshair: the only one the recording knows about, so the only one the
            // checks may find without a hit (a size is what makes a player findable)
            if (nearShown != 0 && nearShown != t.near) {
                ClientEntityView.DIMENSIONS.remove(nearShown);
                nearShown = 0;
            }
            if (t.near != 0) {
                ClientEntityView.noteDimensions(t.near, t.nearWidth, t.nearHeight, clock, true, true);
                view.benchShow(t.near, true, t.nearEarly[0], t.nearEarly[1], t.nearEarly[2], t.nearLate[0],
                        t.nearLate[1], t.nearLate[2]);
                nearShown = t.near;
            }
            // the mob closest to the crosshair, the same way (a size is what makes a mob findable); a
            // target drawn below is not drawn twice, and keeps its size
            if (mobShown != 0 && mobShown != t.mob) {
                if (!known.contains(mobShown)) {
                    ClientEntityView.MOB_DIMENSIONS.remove(mobShown);
                }
                mobShown = 0;
            }
            if (t.mob != 0) {
                if (t.mob != t.target || t.late == null) {
                    ClientEntityView.noteMobDimensions(t.mob, t.mobWidth, t.mobHeight, clock);
                    view.benchShow(t.mob, false, t.mobEarly[0], t.mobEarly[1], t.mobEarly[2], t.mobLate[0],
                            t.mobLate[1], t.mobLate[2]);
                }
                mobShown = t.mob;
            }
            // what the client draws during this tick (the replica steps only at the tick end)
            if (t.late != null) {
                boolean player = Math.abs(t.height - 1.8) < 0.05;
                if (known.add(t.target) && !player) {
                    ClientEntityView.noteMobDimensions(t.target, t.width, t.height, clock);
                }
                view.benchShow(t.target, player, t.early[0], t.early[1], t.early[2], t.late[0], t.late[1], t.late[2]);
            } else if (known.contains(t.target)) {
                view.desync(t.target);
            }
            // an old recording has no hits: one when the crosshair is on the target, before the movement packet as
            // in vanilla, at most one per sword cooldown
            sinceHit++;
            // with the column: a hit fell in this tick when the time since the last one went back down (in the
            // first tick: when it is shorter than a tick)
            boolean hit = realHits
                    ? t.hitAgo >= 0L && (i == 0 ? t.hitAgo <= 50L : hitAgoBefore < 0L || t.hitAgo < hitAgoBefore)
                    : t.inCombat && t.late != null && sinceHit >= HIT_TICKS
                            && onTarget(t.eye, t.yaw, t.pitch, t.late, t.width, t.height);
            hitAgoBefore = t.hitAgo;
            if (hit) {
                sinceHit = 0;
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, t.target));
                d.handleAttack(t.target);
                // the swing of the hit: the click column of this tick says the same click, not one more
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                replayHits++;
                replaySwings++;
            } else if (t.click) {
                // a click that hit nobody: without a hit stillsnap counts a tick only with one
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                replaySwings++;
            }
            // the movement packet ends at the eyes the next tick starts from
            double[] end = i + 1 < ticks.size() ? ticks.get(i + 1).eye : t.eye;
            d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
            d.handleMovement(end[1] - EYE, end[0], end[2], true);
            if (t.rotated) {
                d.handleRotation(new Vec2f(t.yaw, t.pitch));
            }
            d.onTickEnd();
        }
        if (nearShown != 0) {
            ClientEntityView.DIMENSIONS.remove(nearShown);
        }
        if (mobShown != 0 && !known.contains(mobShown)) {
            ClientEntityView.MOB_DIMENSIONS.remove(mobShown);
        }
        Check.testSink = null;
        dev.prisma.ac.check.combat.KillAuraReactionCheck.testBlocks = null;
        return flags;
    }

    /** Bench only: the hits and the arm swings the last {@link #replayAim} sent to the checks. */
    static int replayHits;
    static int replaySwings;

    /** when set, the replays write the rnn windows and the aim flags here. */
    static volatile RnnReplay rnnLog;

    /** when set, called with the replay's player before the first packet (a bench probe joins its checks). */
    static volatile java.util.function.Consumer<PlayerData> sessionHook;

    private static void hookSession(PlayerData d) {
        java.util.function.Consumer<PlayerData> hook = sessionHook;
        if (hook != null) {
            hook.accept(d);
        }
    }

    static void loadSettings(String yaml) {
        try {
            java.lang.reflect.Field f = Check.class.getDeclaredField("FACTORY");
            f.setAccessible(true);
            Settings s = (Settings) f.get(null);
            YamlConfiguration config = new YamlConfiguration();
            config.loadFromString(yaml);
            s.load(new dev.prisma.ac.compat.BukkitConfigView(config));
        } catch (ReflectiveOperationException | org.bukkit.configuration.InvalidConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, Integer> replay(List<double[]> rows) {
        Map<String, Integer> flags = new TreeMap<>();
        Check.testSink = (check, info) -> {
            String cat = check.getCategory();
            if (cat.equals("Aim") || cat.equals("Combat")) {
                flags.merge(check.getName(), 1, Integer::sum);
                RnnReplay log = rnnLog;
                if (log != null) {
                    log.flag(check.getName(), cat);
                }
            }
        };
        PlayerData d = new PlayerData(new UUID(0x77L, 0x77L), "traccia");
        d.setEntityId(9);
        hookSession(d);
        long clock = 10_000_000L;
        Clock.set(clock);
        d.onTickEnd();
        int sinceHit = 0;
        for (double[] r : rows) {
            clock += 50L;
            Clock.set(clock);
            if (r[2] > 0.5 && sinceHit++ % 13 == 0) {
                d.handleAttack(5);
            }
            d.handleRotation(new Vec2f((float) r[0], (float) r[1]));
            d.onTickEnd();
        }
        Check.testSink = null;
        return flags;
    }

    /** runs a replay with the rnn windows and the aim flags going into {@code log}. */
    private static <T> T withRnn(RnnReplay log, java.util.function.Supplier<T> replay) {
        rnnLog = log;
        AimRnnCheck.testProbabilities = log::window;
        try {
            return replay.get();
        } finally {
            rnnLog = null;
            AimRnnCheck.testProbabilities = null;
        }
    }

    /**
     * the MX network on one replay, with our rule and with MX's (each on its own speedNorm): the windows,
     * how many pass the threshold and MX's bands, and the flags standalone, armed as today and armed also by
     * stillsnap (only the replay with the target has stillsnap).
     */
    private static void printRnn(String replay, RnnReplay ours, RnnReplay mx, boolean target) {
        double model = dev.prisma.ac.ml.rnn.RnnService.model().getThreshold();
        for (RnnReplay.Rule rule : List.of(RnnReplay.OURS, RnnReplay.MX)) {
            RnnReplay log = rule == RnnReplay.OURS ? ours : mx;
            RnnReplay.Outcome alone = log.judge(rule, model, RnnReplay.Armers.STANDALONE);
            RnnReplay.Outcome today = log.judge(rule, model, RnnReplay.Armers.TODAY);
            RnnReplay.Outcome still = log.judge(rule, model, RnnReplay.Armers.STILLSNAP);
            StringBuilder bands = new StringBuilder();
            for (double band : RnnReplay.BANDS) {
                bands.append(String.format(" >%s %d", band, log.windowsAbove(band)));
            }
            System.out.printf("   rnn %s, %s (%s): %d windows, over threshold %d, max over threshold %d of %d, p max %.3f;"
                            + " bands%s%n", replay, rule.name(), rule.describe(model), alone.windows, alone.over,
                    alone.maxOver, rule.history(), log.maxProbability(), bands);
            System.out.printf("      flags: standalone %d, armed as today %d%s%n", alone.flags, today.flags,
                    target ? String.format(", armed also by stillsnap %d (%d thanks to stillsnap; windows"
                            + " armed only by stillsnap: %d, stillsnap flags %d)", still.flags, still.stillFlags,
                            still.stillWindows, log.stillsnapFlags()) : "");
        }
        // the real check (factory rule, armed as today) must have done what the log says
        for (RnnReplay log : List.of(ours, mx)) {
            int replayed = log.judge(RnnReplay.OURS, model, RnnReplay.Armers.TODAY).flags;
            if (replayed != log.realFlags()) {
                System.out.printf("      WARNING: redone from the log %d rnn flags, the real check %d%n", replayed,
                        log.realFlags());
            }
        }
    }

    /** how many starts (or ends) of a lock fixedrange traced, and their distances in order. */
    private static String lockEvents(List<String> trace, boolean starts) {
        java.util.regex.Pattern number = java.util.regex.Pattern.compile(" (?:a|at) ([0-9.]+) (?:blocchi|blocks)");
        List<String> out = new ArrayList<>();
        for (String line : trace) {
            boolean start = line.contains("inizio aggancio") || line.contains("lock start");
            java.util.regex.Matcher m = number.matcher(line);
            if (start == starts && m.find()) {
                out.add(m.group(1));
            }
        }
        return out.size() + (out.isEmpty() ? "" : " " + out);
    }

    /** for every full cluster of fixedrange, its band and the share of the ticks the target spent in it. */
    private static String bandShares(List<String> trace) {
        java.util.regex.Pattern band = java.util.regex.Pattern.compile("(?:fascia|band) ([0-9.]+-[0-9.]+): .*? ([0-9]+)%");
        List<String> out = new ArrayList<>();
        for (String line : trace) {
            java.util.regex.Matcher m = band.matcher(line);
            if (m.find()) {
                out.add(m.group(1) + " " + m.group(2) + "%");
            }
        }
        return out.isEmpty() ? "" : "; full bands (target in the band) " + out;
    }

    private static String minOf(List<Double> values) {
        return values.isEmpty() ? "-" : String.format(java.util.Locale.ROOT, "%.2f",
                values.stream().mapToDouble(Double::doubleValue).min().getAsDouble());
    }

    private static String medianOf(List<Double> values) {
        if (values.isEmpty()) {
            return "-";
        }
        double[] v = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        int n = v.length;
        return String.format(java.util.Locale.ROOT, "%.2f", n % 2 == 1 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2.0);
    }

    public static void main(String[] args) throws IOException {
        PeStub.install();
        String home = System.getProperty("user.home");
        String[] given = args.length > 0 ? args : new String[]{
                home + "/Downloads/legit_razzo05_20260916-124819.csv",
                home + "/Downloads/cheat_razzo05_20260928-162254.csv",
                home + "/Downloads/cheat_razzo05_20260928-162845.csv",
                home + "/Downloads/cheat_razzo05_20260928-163126.csv",
                home + "/Downloads/cheat_razzo05_20260916-125344.csv"};
        List<String> files = new ArrayList<>();
        for (String arg : given) {
            Path p = Paths.get(arg);
            if (Files.isDirectory(p)) {
                // a folder: every recording in it, in name order
                try (java.util.stream.Stream<Path> list = Files.list(p)) {
                    list.filter(f -> f.getFileName().toString().endsWith(".csv")).sorted()
                            .forEach(f -> files.add(f.toString()));
                }
            } else {
                files.add(arg);
            }
        }
        // -Ddet.pitch=0.40 (./gradlew bancoTraccia -PtracciaArgs="-Ddet.pitch=0.40") turns on determinism's
        // pitch rule, off in the factory config
        String pitchRule = System.getProperty("det.pitch");
        String detYaml = pitchRule == null ? "" : "  determinism:\n    maxPitchScore: " + Double.parseDouble(pitchRule) + "\n";
        String gateOn = "checks:\n  factor:\n    scaffoldGate: 1\n  snap:\n    scaffoldGate: 1\n" + detYaml;
        String gateOff = "checks:\n  factor:\n    scaffoldGate: 0\n  snap:\n    scaffoldGate: 0\n" + detYaml;
        System.out.println("TRACCIA - real aim checks on real recordings (rotations 50 ms apart, a hit every 13 rows in combat)");
        if (pitchRule != null) {
            System.out.println("determinism: pitch rule on, maxPitchScore " + Double.parseDouble(pitchRule));
        }
        for (String file : files) {
            Path path = Paths.get(file);
            if (!Files.exists(path)) {
                System.out.printf("%-46s (missing)%n", path.getFileName());
                continue;
            }
            List<double[]> rows = read(path);
            loadSettings(gateOff);
            Map<String, Integer> before = replay(rows);
            loadSettings(gateOn);
            RnnReplay rotOurs = new RnnReplay();
            Map<String, Integer> after = withRnn(rotOurs, () -> replay(rows));
            // the network again with MX's speedNorm (the probability depends on it)
            loadSettings(gateOn + RnnReplay.speedNormYaml(RnnReplay.MX));
            RnnReplay rotMx = new RnnReplay();
            withRnn(rotMx, () -> replay(rows));
            loadSettings(gateOn);
            System.out.printf("%-46s %5d rows%n", path.getFileName(), rows.size());
            System.out.printf("   scaffold gate off: %s%n", before.isEmpty() ? "no flag" : before);
            System.out.printf("   scaffold gate on:  %s%n", after.isEmpty() ? "no flag" : after);
            printRnn("rotations only", rotOurs, rotMx, false);
            List<Tick> ticks = readTicks(path);
            if (ticks == null) {
                System.out.println("   with target: no #AIM rows (old recording)");
                continue;
            }
            int[] blocks = {0};
            int combat = 0;
            int drawn = 0;
            for (Tick t : ticks) {
                combat += t.inCombat ? 1 : 0;
                drawn += t.late != null ? 1 : 0;
            }
            // how many ticks stillsnap judged and how many one-tick turns it counted (the replay puts
            // the ticks 50 ms apart: its guard on the arrival of the ticks never fires here)
            int[] still = {0, 0};
            dev.prisma.ac.check.combat.StillSnapCheck.testJudged = () -> still[0]++;
            dev.prisma.ac.check.combat.StillSnapCheck.testTrace = line -> still[1]++;
            // the ticks hugeturn judged and its events (A there and back, B onto the target and staying)
            int[] huge = {0, 0};
            dev.prisma.ac.check.aim.HugeTurnCheck.testJudged = () -> huge[0]++;
            dev.prisma.ac.check.aim.HugeTurnCheck.testTrace = line -> huge[1]++;
            // the ticks fixedrange judged and its events (starts and ends of a lock within the ranges)
            int[] fixed = {0};
            List<String> fixedEvents = new ArrayList<>();
            dev.prisma.ac.check.aim.FixedRangeCheck.testJudged = () -> fixed[0]++;
            dev.prisma.ac.check.aim.FixedRangeCheck.testTrace = fixedEvents::add;
            // determinism's blocks, total and pitch scores (the pitch only where it can be judged)
            List<Double> detTotal = new ArrayList<>();
            List<Double> detPitch = new ArrayList<>();
            dev.prisma.ac.check.combat.AimDeterminismCheck.testScores = detTotal::add;
            dev.prisma.ac.check.combat.AimDeterminismCheck.testPitchScores = detPitch::add;
            RnnReplay aimOurs = new RnnReplay();
            Map<String, Integer> aim = withRnn(aimOurs, () -> replayAim(ticks, blocks));
            dev.prisma.ac.check.combat.StillSnapCheck.testJudged = null;
            dev.prisma.ac.check.combat.StillSnapCheck.testTrace = null;
            dev.prisma.ac.check.aim.HugeTurnCheck.testJudged = null;
            dev.prisma.ac.check.aim.HugeTurnCheck.testTrace = null;
            dev.prisma.ac.check.aim.FixedRangeCheck.testJudged = null;
            dev.prisma.ac.check.aim.FixedRangeCheck.testTrace = null;
            dev.prisma.ac.check.combat.AimDeterminismCheck.testScores = null;
            dev.prisma.ac.check.combat.AimDeterminismCheck.testPitchScores = null;
            Map<String, Integer> hitOnly = new TreeMap<>();
            aim.keySet().removeIf(k -> {
                if (HIT_JUDGES.contains(k)) {
                    hitOnly.put(k, aim.get(k));
                    return true;
                }
                return false;
            });
            System.out.printf("   with target: %d ticks, %d in combat, target visible in %d; reaction blocks evaluated: %d%n",
                    ticks.size(), combat, drawn, blocks[0]);
            System.out.printf("   with target, flags: %s%n", aim.isEmpty() ? "no flag" : aim);
            System.out.printf("   stillsnap: %d ticks judged, %d snaps from standstill, %d flags%n", still[0], still[1],
                    aim.getOrDefault("stillsnap", 0));
            System.out.printf("   hugeturn: %d ticks judged, %d huge turns (turn and return, snap onto the target), %d flags%n",
                    huge[0], huge[1], aim.getOrDefault("hugeturn", 0));
            System.out.printf("   fixedrange: %d ticks judged, lock starts %s, ends %s, %d flags%s%n", fixed[0],
                    lockEvents(fixedEvents, true), lockEvents(fixedEvents, false), aim.getOrDefault("fixedrange", 0),
                    bandShares(fixedEvents));
            System.out.printf("   determinism: %d blocks, total min %s, pitch judged in %d (min %s, median %s), %d flags%n",
                    detTotal.size(), minOf(detTotal), detPitch.size(), minOf(detPitch), medianOf(detPitch),
                    aim.getOrDefault("determinism", 0));
            if (!hitOnly.isEmpty()) {
                System.out.printf("   (checks on the hits, not reliable with made-up hits: %s)%n", hitOnly);
            }
            loadSettings(gateOn + RnnReplay.speedNormYaml(RnnReplay.MX));
            RnnReplay aimMx = new RnnReplay();
            withRnn(aimMx, () -> replayAim(ticks, new int[1]));
            loadSettings(gateOn);
            printRnn("with target", aimOurs, aimMx, true);
        }
    }
}
