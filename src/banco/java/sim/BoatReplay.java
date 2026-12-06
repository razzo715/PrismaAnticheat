package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.movement.BoatPhysicsCheck;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.physics.BlockSource;
import dev.prisma.ac.physics.BoatPhysics;
import dev.prisma.ac.physics.CellInfo;
import dev.prisma.ac.util.Clock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Boat bench on a real recording: the #VEHICLE rows of a {@code /prisma record} file through the real
 * check ({@link BoatPhysicsCheck}). {@code ./gradlew bancoBarca --args="file.csv"}; the recording stays outside the
 * repo.
 *
 * <p>A recording does not carry the blocks around the boat, only the block under its centre. The world is put
 * together from that: every column the centre went over gets the block the row names, at the height the row
 * names it; a column the centre never went over gets what the nearest known column has. So open water and open
 * ice are right, a shore, a wall or a step the centre did not cross is a guess, and a mob or another boat is not
 * there at all: what does not match there says nothing about the engine. The ticks close to a change of ground
 * are counted apart ("edge"), the ticks with every column around the boat seen are counted too ("world
 * seen"), and the odd ticks are put in runs under the first cause the rows can tell: the boat ran into
 * something, or a column was never seen. A run with neither is the engine's to explain: only those make the
 * bench fail. The flags of the check are printed, but in a guessed world they prove nothing either way.
 */
final class BoatReplay {

    private static final double[] FULL_BOX = {0, 0, 0, 1, 1, 1};
    private static final CellInfo WATER = CellInfo.fromName("WATER", CellInfo.NO_BOXES, false, 0, false);
    private static final CellInfo ROCK = CellInfo.fromName("STONE", FULL_BOX, false);
    /** How far a column looks for a known one (blocks). */
    private static final int REACH = 8;
    /** A tick counts as inside a stretch of one ground when the rows this close all name it. */
    private static final int INSIDE = 5;

    private BoatReplay() {
    }

    private static final class Row {
        long clientTick;
        double x;
        double y;
        double z;
        float yaw;
        boolean onGround;
        int control;
        String type;
        String ground;
        long mountedAgo;
        long correctedAgo;
        long pushedAgo;
        int ping;
        String keys;
    }

    private static final class Column {
        final int top;
        final CellInfo cell;
        final boolean water;

        Column(int top, CellInfo cell, boolean water) {
            this.top = top;
            this.cell = cell;
            this.water = water;
        }
    }

    /** The world put together from the rows. It never changes while the rows are replayed. */
    private static final class Guess implements BlockSource {
        private final Map<Long, Column> known = new HashMap<>();
        private final Map<Long, Integer> air = new HashMap<>();
        private final Map<Long, Column> near = new HashMap<>();
        private static final Column NONE = new Column(0, CellInfo.AIR, false);

        private static long key(int x, int z) {
            return ((long) x << 32) | (z & 0xFFFFFFFFL);
        }

        void learn(Row r) {
            int x = (int) Math.floor(r.x);
            int z = (int) Math.floor(r.z);
            int y = (int) Math.floor(r.y - 0.05);
            long k = key(x, z);
            String g = r.ground;
            if (g.isEmpty()) {
                return;
            }
            if (g.equals("AIR") || g.equals("SNOW") || passable(g)) {
                air.merge(k, y, Math::min);
                return;
            }
            if (g.equals("WATER") || g.equals("KELP") || g.contains("SEAGRASS")) {
                known.put(k, new Column(y, WATER, true));
                return;
            }
            double h = 1.0;
            if (g.contains("SLAB")) {
                h = 0.5;
            }
            known.put(k, new Column(y, CellInfo.fromName(g, new double[]{0, 0, 0, 1, h, 1}, false), false));
        }

        private static boolean passable(String g) {
            return g.contains("FLOWER") || g.contains("PETALS") || g.equals("SHORT_GRASS") || g.equals("TALL_GRASS")
                    || g.contains("FERN") || g.contains("LEAF_LITTER");
        }

        private Column column(int x, int z) {
            long k = key(x, z);
            Column own = known.get(k);
            if (own != null) {
                return own;
            }
            Column found = near.get(k);
            if (found == null) {
                found = NONE;
                double best = Double.MAX_VALUE;
                for (int dx = -REACH; dx <= REACH; dx++) {
                    for (int dz = -REACH; dz <= REACH; dz++) {
                        Column c = known.get(key(x + dx, z + dz));
                        double d = dx * dx + dz * dz;
                        if (c != null && d < best) {
                            best = d;
                            found = c;
                        }
                    }
                }
                near.put(k, found);
            }
            return found == NONE ? null : found;
        }

        /** Did the centre of the boat ever go over every column under this box? */
        boolean seen(double minX, double minZ, double maxX, double maxZ) {
            for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
                for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                    long k = key(x, z);
                    if (!known.containsKey(k) && !air.containsKey(k)) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Override
        public CellInfo cell(int x, int y, int z) {
            Integer open = air.get(key(x, z));
            if (open != null && y >= open) {
                return CellInfo.AIR;
            }
            Column c = column(x, z);
            if (c == null || y > c.top) {
                return CellInfo.AIR;
            }
            if (c.water) {
                return WATER;
            }
            return y == c.top ? c.cell : ROCK;
        }
    }

    private static final class Stat {
        int rows;
        int skipped;
        int judged;
        int matched;
        int warming;
        int odd;
        final List<Double> offsets = new ArrayList<>();

        void add(BoatPhysics.Verdict v) {
            rows++;
            if (v == null || !v.judged) {
                skipped++;
                return;
            }
            judged++;
            if (v.flag) {
                odd++;
            } else if (v.warming) {
                warming++;
            } else {
                matched++;
            }
            if (!Double.isNaN(v.offset)) {
                offsets.add(v.offset);
            }
        }

        String line() {
            List<Double> s = new ArrayList<>(offsets);
            Collections.sort(s);
            String err = s.isEmpty() ? "no comparison" : String.format(
                    "error p50 %.2e  p99 %.2e  p99.9 %.2e  max %.2e", at(s, 0.50), at(s, 0.99), at(s, 0.999),
                    s.get(s.size() - 1));
            return String.format("rows %5d  skipped %5d  judged %5d (match %5d, warming up %3d, odd %3d)  %s",
                    rows, skipped, judged, matched, warming, odd, err);
        }

        private static double at(List<Double> sorted, double q) {
            return sorted.get((int) Math.min(sorted.size() - 1, Math.floor(q * sorted.size())));
        }
    }

    static int run(String file) throws IOException {
        return run(file, -1, -1);
    }

    /** {@code show0}-{@code show1}: the rows to print one by one (-1: none). */
    static int run(String file, int show0, int show1) throws IOException {
        List<Row> rows = read(file);
        System.out.println("BOAT BENCH - real recording: " + Paths.get(file).getFileName() + ", " + rows.size()
                + " #VEHICLE rows");
        if (rows.isEmpty()) {
            System.out.println("No #VEHICLE row.");
            return 1;
        }
        Guess world = new Guess();
        for (Row r : rows) {
            world.learn(r);
        }

        Clock.set(1_000_000_000L);
        PlayerData data = new PlayerData(new UUID(126L, 1L), "registrazione");
        MovementContext c = data.getContext();
        BoatPhysicsCheck check = data.getBoatPhysicsCheck();
        List<String> flags = new ArrayList<>();
        Check.testSink = (from, info) -> {
            if (from == check) {
                flags.add(info);
            }
        };

        Map<String, Stat> inside = new LinkedHashMap<>();
        Map<String, Stat> edge = new LinkedHashMap<>();
        for (String s : new String[]{"terra", "acqua", "ghiaccio", "aria", "altro"}) {
            inside.put(s, new Stat());
            edge.put(s, new Stat());
        }
        Stat all = new Stat();
        Map<String, Integer> reasons = new TreeMap<>();
        List<String> worst = new ArrayList<>();
        List<double[]> worstKeys = new ArrayList<>();
        int[] over = new int[5];
        double[] limits = {1e-4, 1e-3, 1e-2, 1e-1, 1.0};
        int stretches = 0;
        int vehicle = 100;
        long before = Long.MIN_VALUE;
        double[] last = null;
        double maxSum = 0.0;
        double sum = 0.0;
        // why an odd tick is odd, as far as the rows alone can tell (null: matched, or not judged)
        String[] cause = new String[rows.size()];
        double[] error = new double[rows.size()];
        Stat seen = new Stat();
        double[] move = null;

        try {
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                Clock.set(Clock.millis() + 50L);
                long now = Clock.millis();
                boolean boat = r.type.contains("BOAT") || r.type.contains("RAFT");
                if (r.clientTick != before + 1) {
                    // a gap: another ride (or packets missing from the file), nothing of the last one holds
                    stretches++;
                    vehicle++;
                    last = null;
                }
                before = r.clientTick;
                c.inBoat = boat;
                c.vehicleId = vehicle;
                c.vehicleControl = r.control;
                c.vehicleMountedAt = r.mountedAgo < 0 ? 0L : now - r.mountedAgo;
                c.vehicleCorrectedAt = r.correctedAgo < 0 ? 0L : now - r.correctedAgo;
                c.vehiclePushedAt = r.pushedAgo < 0 ? 0L : now - r.pushedAgo;
                data.setInVehicle(true);
                data.setTransactionPing(Math.max(0, r.ping));

                double[] range = check.range();
                if (range != null) {
                    check.sample(world, false);
                }
                check.onVehicleMove(r.x, r.y, r.z, r.yaw);
                data.onTickEnd();
                BoatPhysics.Verdict v = check.getLastVerdict();

                String state = state(r.ground);
                boolean in = steady(rows, i);
                if (i >= show0 && i <= show1) {
                    System.out.printf("%5d t%6d %-11s %s %-9s x=%.4f y=%.4f z=%.4f yaw=%.2f d=(%+.4f %+.4f %+.4f) %s%n", i,
                            r.clientTick, r.ground, r.onGround ? "G" : "-", r.keys, r.x, r.y, r.z, r.yaw,
                            last == null ? 0.0 : r.x - last[0], last == null ? 0.0 : r.y - last[1],
                            last == null ? 0.0 : r.z - last[2],
                            v == null ? "-" : !v.judged ? "skipped: " + v.reason
                                    : String.format("%s error %.5f thrust %.3f", v.flag ? "ODD"
                                    : v.warming ? "warmup" : "ok", v.offset, v.thrust));
                }
                (in ? inside : edge).get(state).add(v);
                all.add(v);
                double[] now3 = last == null ? null : new double[]{r.x - last[0], r.y - last[1], r.z - last[2]};
                double reach = BoatPhysics.HALF_WIDTH + 0.3 + (now3 == null ? 0.0
                        : Math.max(Math.abs(now3[0]), Math.abs(now3[2])));
                boolean whole = world.seen(r.x - reach, r.z - reach, r.x + reach, r.z + reach);
                if (whole) {
                    seen.add(v);
                }
                if (v != null && v.judged && v.flag) {
                    error[i] = v.offset;
                    cause[i] = stopped(move, now3) ? URTO : !whole ? COLONNA : snow(rows, i) ? NEVE : RESTO;
                }
                move = now3;
                if (v == null || !v.judged) {
                    reasons.merge(v == null || v.reason == null ? "?" : v.reason, 1, Integer::sum);
                } else {
                    if (v.flag) {
                        sum += v.excess;
                    } else if (!v.warming) {
                        sum = Math.max(0.0, sum - 0.002);
                    }
                    maxSum = Math.max(maxSum, sum);
                    if (!Double.isNaN(v.offset)) {
                        for (int k = 0; k < limits.length; k++) {
                            if (v.offset > limits[k]) {
                                over[k]++;
                            }
                        }
                        if (v.offset > 1e-4) {
                            double speed = last == null ? 0.0 : Math.hypot(r.x - last[0], r.z - last[2]);
                            double fall = last == null ? 0.0 : r.y - last[1];
                            worstKeys.add(new double[]{v.offset, worst.size()});
                            worst.add(String.format(
                                    "  row %5d tick %7d %-11s %-5s %s%s error %.5f thrust %.3f v=%.4f dy=%+.4f y=%.4f",
                                    i, r.clientTick, r.ground, in ? "inside" : "edge", r.onGround ? "G" : "-",
                                    v.flag ? " ODD   " : v.warming ? " warmup" : "       ", v.offset, v.thrust, speed,
                                    fall, r.y));
                        }
                    }
                }
                last = new double[]{r.x, r.y, r.z};
            }
        } finally {
            Check.testSink = null;
            Clock.release();
        }

        System.out.println("Stretches (rows one tick apart): " + stretches);
        System.out.println("ALL             " + all.line());
        for (String s : inside.keySet()) {
            if (inside.get(s).rows > 0) {
                System.out.printf("%-8s inside  %s%n", s, inside.get(s).line());
            }
            if (edge.get(s).rows > 0) {
                System.out.printf("%-8s edge    %s%n", s, edge.get(s).line());
            }
        }
        System.out.println("world seen      " + seen.line());
        System.out.println("  (world seen: the centre of the boat went over every column under and beside the"
                + " boat; the rest of the world is guessed)");
        int open = episodes(rows, cause, error);
        System.out.println("Why skipped:");
        for (Map.Entry<String, Integer> e : reasons.entrySet()) {
            System.out.printf("  %5d  %s%n", e.getValue(), e.getKey());
        }
        System.out.printf("Comparisons with error over 1e-4: %d, over 1e-3: %d, over 1e-2: %d, over 0.1: %d, over 1:"
                + " %d%n", over[0], over[1], over[2], over[3], over[4]);
        System.out.printf("Sum of the check (over the tolerance, minus 0.002 per clean tick): max %.4f of 0.3%n",
                maxSum);
        System.out.println("CHECK FLAGS in the guessed world (they prove nothing: the blocks beside and the"
                + " entities are missing): " + flags.size());
        for (String f : flags) {
            System.out.println("  " + f);
        }
        worstKeys.sort((a, b) -> Double.compare(b[0], a[0]));
        int show = Math.min(40, worstKeys.size());
        System.out.println("The " + show + " worst comparisons (of " + worstKeys.size() + " over 1e-4), in order of"
                + " row:");
        List<Integer> picked = new ArrayList<>();
        for (int k = 0; k < show; k++) {
            picked.add((int) worstKeys.get(k)[1]);
        }
        Collections.sort(picked);
        for (int p : picked) {
            System.out.println(worst.get(p));
        }
        System.out.println(open == 0 ? "RESULT: no group of odd ticks is left without a cause."
                : "RESULT: " + open + " groups of odd ticks without a cause: to look at.");
        return open == 0 ? 0 : 1;
    }

    private static final String URTO = "urto: un asse si ferma di colpo (blocco o entita' che la registrazione non ha)";
    private static final String COLONNA = "colonna mai attraversata sotto o accanto alla barca";
    private static final String NEVE = "strato di neve (spessore ignoto)";
    private static final String RESTO = "da guardare";

    /** An axis that was moving lost more than half of its move in one tick: the boat ran into something. */
    private static boolean stopped(double[] before, double[] now) {
        if (before == null || now == null) {
            return false;
        }
        for (int a = 0; a < 3; a += 2) {
            if (Math.abs(before[a]) > 0.02 && Math.abs(now[a]) < 0.5 * Math.abs(before[a])) {
                return true;
            }
        }
        return false;
    }

    private static boolean snow(List<Row> rows, int i) {
        for (int k = Math.max(0, i - INSIDE); k <= Math.min(rows.size() - 1, i + INSIDE); k++) {
            if (rows.get(k).ground.equals("SNOW")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The odd ticks in runs (no more than three matched ticks between two of them), each run under the first
     * cause that explains it: after the boat ran into something the rows do not carry, the engine is off until
     * it finds the boat again.
     */
    private static int episodes(List<Row> rows, String[] cause, double[] error) {
        String[] order = {URTO, COLONNA, NEVE, RESTO};
        Map<String, double[]> table = new LinkedHashMap<>();
        for (String o : order) {
            table.put(o, new double[3]);
        }
        List<String> open = new ArrayList<>();
        int i = 0;
        while (i < cause.length) {
            if (cause[i] == null) {
                i++;
                continue;
            }
            int start = i;
            int end = i;
            int ticks = 0;
            double worst = 0.0;
            int best = order.length;
            while (i < cause.length && i - end <= 4) {
                if (cause[i] != null) {
                    end = i;
                    ticks++;
                    worst = Math.max(worst, error[i]);
                    for (int o = 0; o < order.length; o++) {
                        if (order[o].equals(cause[i])) {
                            best = Math.min(best, o);
                        }
                    }
                }
                i++;
            }
            i = end + 1;
            double[] t = table.get(order[best]);
            t[0]++;
            t[1] += ticks;
            t[2] = Math.max(t[2], worst);
            if (order[best].equals(RESTO)) {
                open.add(String.format("  rows %5d-%5d  %3d odd ticks  max error %.5f  %s %s", start, end,
                        ticks, worst, rows.get(start).ground, rows.get(start).onGround ? "G" : "-"));
            }
        }
        System.out.println("Odd ticks in groups, by the first cause that explains them:");
        for (Map.Entry<String, double[]> e : table.entrySet()) {
            System.out.printf("  %4.0f groups  %4.0f ticks  max error %.5f  %s%n", e.getValue()[0],
                    e.getValue()[1], e.getValue()[2], e.getKey());
        }
        for (String o : open) {
            System.out.println(o);
        }
        return open.size();
    }

    private static String state(String ground) {
        if (ground.equals("WATER") || ground.equals("KELP") || ground.contains("SEAGRASS")) {
            return "acqua";
        }
        if (ground.contains("ICE")) {
            return "ghiaccio";
        }
        if (ground.equals("AIR")) {
            return "aria";
        }
        return ground.isEmpty() ? "altro" : "terra";
    }

    /** The rows around this one all name the same kind of ground, and follow one another. */
    private static boolean steady(List<Row> rows, int i) {
        String s = state(rows.get(i).ground);
        for (int k = Math.max(0, i - INSIDE); k <= Math.min(rows.size() - 1, i + INSIDE); k++) {
            Row r = rows.get(k);
            if (!state(r.ground).equals(s) || r.clientTick - rows.get(i).clientTick != k - i) {
                return false;
            }
        }
        return true;
    }

    private static List<Row> read(String file) throws IOException {
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(file), StandardCharsets.UTF_8)) {
            if (!line.startsWith("#VEHICLE ") || line.startsWith("#VEHICLE tick")) {
                continue;
            }
            String[] f = line.substring(9).trim().split(",", -1);
            if (f.length < 22) {
                continue;
            }
            Row r = new Row();
            r.clientTick = Long.parseLong(f[1]);
            r.x = Double.parseDouble(f[2]);
            r.y = Double.parseDouble(f[3]);
            r.z = Double.parseDouble(f[4]);
            r.yaw = Float.parseFloat(f[5]);
            r.onGround = Boolean.parseBoolean(f[7]);
            r.type = f[12];
            r.control = Integer.parseInt(f[13]);
            r.ground = f[14];
            r.mountedAgo = ago(f[18]);
            r.correctedAgo = ago(f[19]);
            r.pushedAgo = ago(f[20]);
            r.ping = f[21].isEmpty() ? 0 : Integer.parseInt(f[21]);
            r.keys = (f[8].isEmpty() ? "?" : f[8].startsWith("t") ? "L" : "-")
                    + (f[9].isEmpty() ? "?" : f[9].startsWith("t") ? "R" : "-") + " " + f[10] + "/" + f[11];
            rows.add(r);
        }
        return rows;
    }

    private static long ago(String field) {
        return field.isEmpty() ? -1L : Long.parseLong(field);
    }
}
