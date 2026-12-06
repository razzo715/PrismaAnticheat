package sim;

import dev.prisma.ac.data.ClientEntityView;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

/**
 * phase 1 (bench only): the speed shape of the combat turns that take three ticks or more, measured by
 * {@link TurnShapeProbe} on the bancoAura sessions and on the real recordings.
 *
 * <h3>The question</h3>
 * stillsnap judges the turns of one tick from a still view. LiquidBounce's Aimbot with Linear 5-10 degrees per
 * tick or with Interpolation needs three ticks or more for the same turn; a hand's turn is bell-shaped (minimum
 * jerk). Do the two candidate rules of the probe ({@code INTERP}: the peak first, then a constant share;
 * {@code LINEAR}: the same speed, then a dead stop) mark the cheats and leave the humans at 0? The human side only
 * counts on real recordings: the bench humans are a model.
 *
 * <h3>Sources, never mixed</h3>
 * Simulated: the bancoAura sessions (every profile, the 4 networks, the same seeds). Real: {@code /prisma record}
 * recordings with {@code #AIM} rows, through {@link Traccia#replayAim}; {@code legit*} files are humans,
 * {@code cheat-v*} AutoVariantTest cheats, other {@code cheat*} files cheats recorded by hand; files without a label
 * are skipped.
 *
 * <h3>The aim generators</h3>
 * The same sessions and replays also carry {@link MotorProbe} (ideas 2-5: one-count steps on a still
 * target, step over error, dead zone, reaction), and the turns get their speed's centre in time and the peak's place
 * (idea 1). The aim generators of {@link MotorAim} are the bancoAura profiles {@code MOTOR_*}.
 *
 * <pre>./gradlew bancoForma --args="semi=20 secondi=120 C:/path/records"</pre>
 * Options: {@code semi=}, {@code secondi=}, {@code profili=HUMAN,AIMBOT_} (name prefixes), {@code senza=sim|veri},
 * {@code turni=<file.csv>} (every turn of three ticks or more, tick by tick, for scripts). {@code DATI;} lines are
 * for scripts.
 */
public final class TurnShape {

    /** bancoAura's networks: latency and jitter, ms. */
    static final int[][] NETS = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};

    static final String[] GROUPS = {"simulated humans", "beyond human (sim.)", "simulated cheats", "real humans",
            "real cheats by hand", "AutoVariantTest cheats"};
    static final int HUMAN = 0;
    static final int BEYOND = 1;
    static final int CHEAT = 2;
    static final int REAL_HUMAN = 3;
    static final int REAL_CHEAT = 4;
    static final int REAL_AUTO = 5;

    /** Bench profiles beyond a human on purpose (bancoAura expects reaction, hitflick, stillsnap on them). */
    static final Set<String> BEYOND_PROFILES = Set.of("HUMAN_ST_FAST", "HUMAN_ST_FLICKBACK");

    /** As bancoTraccia's replay with the target: the scaffold gate on. */
    static final String GATE_ON = "checks:\n  factor:\n    scaffoldGate: 1\n  snap:\n    scaffoldGate: 1\n";

    /** One line of the tables: a profile, a recording or a group. */
    static final class Row {
        final String label;
        final int group;
        final TurnShapeProbe.Tally tally = new TurnShapeProbe.Tally();
        /** The aim generators' ideas 2-5. */
        final MotorProbe.Tally motor = new MotorProbe.Tally();
        /** Sessions some existing Aim or Combat check flagged. */
        int caught;
        /** Per check: the sessions it flagged. */
        final Map<String, Integer> caughtBy = new java.util.TreeMap<>();

        Row(String label, int group) {
            this.label = label;
            this.group = group;
        }
    }

    private TurnShape() {
    }

    public static void main(String[] args) throws IOException {
        PeStub.install();
        int seeds = 20;
        int seconds = 120;
        List<String> prefixes = new ArrayList<>();
        boolean sim = true;
        boolean real = true;
        Path dump = null;
        List<String> paths = new ArrayList<>();
        for (String a : args) {
            int eq = a.indexOf('=');
            String key = eq > 0 ? a.substring(0, eq) : "";
            String value = eq > 0 ? a.substring(eq + 1) : a;
            switch (key) {
                case "semi" -> seeds = Integer.parseInt(value);
                case "secondi" -> seconds = Integer.parseInt(value);
                case "profili" -> prefixes.addAll(Arrays.asList(value.split(",")));
                case "senza" -> {
                    sim &= !value.equals("sim");
                    real &= !value.equals("veri");
                }
                case "turni" -> dump = Paths.get(value);
                default -> paths.add(a);
            }
        }
        System.out.println("FORMA - the speed shape of the turns of 3 ticks or more in combat ("
                + " phase 1, bench only) and the aim generators' ideas 1-5");
        System.out.printf("turn: from a still view (tick before <= %.0f%% of the peak), toward the target, at least %.0f"
                        + " degrees; ends at a stop, a reversal or after %d ticks%n", TurnShapeProbe.STILL * 100,
                TurnShapeProbe.MIN_TOTAL, TurnShapeProbe.MAX_TICKS);
        System.out.println("INTERP = peak at the first tick, then every tick 0.30-0.85 of the previous one with spread <= 0.15;"
                + " LINEAR = first tick >= 0.6 of the peak, every tick before the last >= 0.5 of the peak, then stop");
        System.out.println("the ticks the cinematic detector marks are counted apart and their turns are not"
                + " judged");
        if (!selfTest()) {
            System.out.println("ERROR: the probe's self-test does not pass");
            System.exit(1);
        }
        List<Row> rows = new ArrayList<>();
        if (sim) {
            runSim(rows, seeds, seconds, prefixes);
        }
        if (real) {
            runReal(rows, paths);
        }
        print(rows);
        if (dump != null) {
            dump(rows, dump);
        }
    }

    // =====================================================================
    //  self-test
    // =====================================================================

    /** Synthetic turns: a hand's bell, Interpolation's constant share, Linear's flat speed and stop. */
    static boolean selfTest() {
        boolean ok = true;
        // minimum jerk over 3 ticks, 21/58/21 of 20 degrees
        TurnShapeProbe.Shape bell = TurnShapeProbe.shape(new double[]{4.2, 11.6, 4.2}, new double[]{0, 0, 0}, true);
        ok &= !bell.interp && !bell.linear;
        // minimum jerk over 5 ticks
        TurnShapeProbe.Shape bell5 = TurnShapeProbe.shape(new double[]{1.0, 4.6, 6.8, 4.6, 1.0},
                new double[]{0.3, 1.2, 1.8, 1.2, 0.3}, true);
        ok &= !bell5.interp && !bell5.linear;
        // Interpolation: 40% of the rest of 20 degrees every tick
        double rest = 20.0;
        double[] interp = new double[5];
        for (int i = 0; i < interp.length; i++) {
            interp[i] = rest * 0.4;
            rest -= interp[i];
        }
        TurnShapeProbe.Shape in = TurnShapeProbe.shape(interp, new double[5], false);
        ok &= in.interp && !in.linear;
        // Linear 8 degrees per tick on a 20 degree turn: 8, 8, 4, then a stop
        TurnShapeProbe.Shape lin = TurnShapeProbe.shape(new double[]{8, 8, 4}, new double[]{1, 1, 0.5}, true);
        ok &= lin.linear && !lin.interp && lin.straight < 0.01;
        System.out.printf("self-test: bell 3 ticks %s, bell 5 ticks %s, Interpolation %s, Linear %s%n",
                rule(bell), rule(bell5), rule(in), rule(lin));
        return ok;
    }

    private static String rule(TurnShapeProbe.Shape s) {
        return s.interp ? "INTERP" : s.linear ? "LINEAR" : "none";
    }

    // =====================================================================
    //  running
    // =====================================================================

    static boolean wanted(AuraSim.Profile p, List<String> prefixes) {
        if (prefixes.isEmpty()) {
            return true;
        }
        for (String prefix : prefixes) {
            if (p.name().startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    static void runSim(List<Row> rows, int seeds, int seconds, List<String> prefixes) {
        System.out.printf("%nSIMULATED - bancoAura: %d sessions of %d s per profile and network%n", seeds, seconds);
        Map<AuraSim.Profile, Row> byProfile = new LinkedHashMap<>();
        for (int n = 0; n < NETS.length; n++) {
            int[] net = NETS[n];
            int sessions = 0;
            for (AuraSim.Profile p : AuraSim.Profile.values()) {
                if (!wanted(p, prefixes)) {
                    continue;
                }
                int group = p.human ? (BEYOND_PROFILES.contains(p.name()) ? BEYOND : HUMAN) : CHEAT;
                Row row = byProfile.computeIfAbsent(p, k -> new Row(k.name(), group));
                for (int s = 0; s < seeds; s++) {
                    TurnShapeProbe[] probe = new TurnShapeProbe[1];
                    MotorProbe[] motor = new MotorProbe[1];
                    AuraSim.sessionHook = d -> {
                        probe[0] = new TurnShapeProbe(d, row.tally);
                        d.getChecks().add(probe[0]);
                        motor[0] = new MotorProbe(d);
                        d.getChecks().add(motor[0]);
                    };
                    AuraSim.Result r;
                    try {
                        r = AuraSim.run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                    } finally {
                        AuraSim.sessionHook = null;
                    }
                    if (probe[0] != null) {
                        row.tally.endSession(probe[0]);
                    }
                    if (motor[0] != null) {
                        motor[0].finish();
                        row.motor.endSession(motor[0]);
                    }
                    row.caught += r.flags.isEmpty() ? 0 : 1;
                    r.flags.keySet().forEach(k -> row.caughtBy.merge(k, 1, Integer::sum));
                    sessions++;
                }
            }
            System.out.printf("   network %d+-%d ms: %d sessions%n", net[0], net[1], sessions);
        }
        rows.addAll(byProfile.values());
        // the simulated target's size must not reach the recordings
        ClientEntityView.DIMENSIONS.clear();
        ClientEntityView.MOB_DIMENSIONS.clear();
    }

    static void runReal(List<Row> rows, List<String> given) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String arg : given) {
            Path p = Paths.get(arg);
            if (Files.isDirectory(p)) {
                try (java.util.stream.Stream<Path> list = Files.list(p)) {
                    list.filter(f -> f.getFileName().toString().endsWith(".csv")).sorted().forEach(files::add);
                }
            } else {
                files.add(p);
            }
        }
        System.out.printf("%nREAL - /prisma record recordings with #AIM rows: %d files given%n", files.size());
        if (files.isEmpty()) {
            System.out.println("   no recording: pass a file or a folder (--args=\"... C:/path/records\")");
            return;
        }
        Traccia.loadSettings(GATE_ON);
        int unlabeled = 0;
        int old = 0;
        for (Path f : files) {
            String name = f.getFileName().toString();
            int group = name.startsWith("legit") ? REAL_HUMAN : name.startsWith("cheat-v") ? REAL_AUTO
                    : name.startsWith("cheat") ? REAL_CHEAT : -1;
            if (group < 0) {
                unlabeled++;
                continue;
            }
            if (!Files.exists(f)) {
                System.out.printf("   %s: missing%n", name);
                continue;
            }
            List<Traccia.Tick> ticks = Traccia.readTicks(f);
            if (ticks == null || ticks.isEmpty()) {
                old++;
                continue;
            }
            ClientEntityView.DIMENSIONS.clear();
            ClientEntityView.MOB_DIMENSIONS.clear();
            String label = name.endsWith(".csv") ? name.substring(0, name.length() - 4) : name;
            Row row = new Row(label, group);
            TurnShapeProbe[] probe = new TurnShapeProbe[1];
            MotorProbe[] motor = new MotorProbe[1];
            Traccia.sessionHook = d -> {
                probe[0] = new TurnShapeProbe(d, row.tally);
                d.getChecks().add(probe[0]);
                motor[0] = new MotorProbe(d);
                d.getChecks().add(motor[0]);
            };
            Map<String, Integer> flags;
            try {
                flags = Traccia.replayAim(ticks, new int[1]);
            } finally {
                Traccia.sessionHook = null;
            }
            if (probe[0] != null) {
                row.tally.endSession(probe[0]);
            }
            if (motor[0] != null) {
                motor[0].finish();
                row.motor.endSession(motor[0]);
            }
            // as bancoTraccia: the hits are rebuilt, the checks that judge the hit itself do not count
            flags.keySet().removeAll(Traccia.HIT_JUDGES);
            row.caught += flags.isEmpty() ? 0 : 1;
            flags.keySet().forEach(k -> row.caughtBy.merge(k, 1, Integer::sum));
            rows.add(row);
        }
        if (unlabeled > 0 || old > 0) {
            System.out.printf("   skipped: %d without a label (neither legit nor cheat), %d without #AIM rows%n", unlabeled, old);
        }
    }

    // =====================================================================
    //  the tables
    // =====================================================================

    static void print(List<Row> rows) {
        Row[] groups = new Row[GROUPS.length];
        for (int g = 0; g < GROUPS.length; g++) {
            groups[g] = new Row(GROUPS[g], g);
        }
        for (Row r : rows) {
            groups[r.group].tally.merge(r.tally);
            groups[r.group].caught += r.caught;
            r.caughtBy.forEach((k, v) -> groups[r.group].caughtBy.merge(k, v, Integer::sum));
            groups[r.group].motor.merge(r.motor);
        }
        System.out.printf("%nCOUNTS - tick = judgeable ticks without the cinematic camera; turns = 3 ticks or more outside"
                + " the cinematic camera; /1000 = per 1000 ticks; sess. = sessions with at least one turn%n");
        header();
        for (int g = 0; g < GROUPS.length; g++) {
            boolean any = false;
            for (Row r : rows) {
                if (r.group == g) {
                    if (!any) {
                        System.out.printf("-- %s%n", GROUPS[g]);
                        any = true;
                    }
                    line(r);
                }
            }
        }
        System.out.printf("%nPER GROUP%n");
        header();
        for (Row g : groups) {
            if (g.tally.sessions > 0) {
                line(g);
            }
        }
        System.out.printf("%nMETRICS - p10/p50/p90 over the turns of 3 ticks or more (outside the cinematic camera)%n");
        System.out.printf("%-24s %6s %-14s %-14s %5s %-14s %-14s %-14s %-14s %-14s %-14s %-14s %-14s%n", "group",
                "turns", "tick", "degrees", "pk1%", "1st weight", "1st/peak", "ratio", "spread", "equal",
                "penult/peak", "last/peak", "crooked");
        for (Row g : groups) {
            if (!g.tally.shapes.isEmpty()) {
                metrics(g.label, g.tally.shapes);
            }
        }
        // the profiles and files of the issue, one by one
        System.out.printf("%nMETRICS PER PROFILE OR FILE (only those with turns)%n");
        for (Row r : rows) {
            if (!r.tally.shapes.isEmpty()) {
                metrics(r.label, r.tally.shapes);
            }
        }
        printIdeas(rows, groups);
    }

    // =====================================================================
    //  the aim generators: ideas 1-5
    // =====================================================================

    /** The aim generators' ideas 1-5: per group, then per profile or file. */
    static void printIdeas(List<Row> rows, Row[] groups) {
        List<Row> all = new ArrayList<>();
        for (Row g : groups) {
            if (g.tally.sessions > 0 || g.motor.sessions > 0) {
                all.add(g);
            }
        }
        all.add(null);
        all.addAll(rows);
        System.out.printf("%nIDEA 1 - turns of 3+ ticks: centre of the speed in time (0.5 = symmetric, below ="
                + " early peak) and place of the peak (0 = first tick, 1 = last), p10/p50/p90; %% of turns with the"
                + " centre below 0.45 and above 0.55, with the peak at the last and at the second-to-last tick%n");
        System.out.printf("%-44s %6s %-14s %-14s %-14s %6s %6s %6s %6s%n", "group, profile or file", "turns", "tick",
                "centre", "peak", "<0.45", ">0.55", "last", "penult");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (!r.tally.shapes.isEmpty()) {
                idea1(r.label, r.tally.shapes);
            }
        }
        System.out.printf("%nIDEA 2 - one-quantum steps: ticks that start with the crosshair on the box and the target still"
                + " (< %.2f degrees/tick), sensitivity locked; turning = %% that turn; 1q = %% of those that turn by"
                + " exactly one quantum on one axis only; /1000 = 1q steps every 1000 still ticks; runs = 2-4 equal in a"
                + " row; per session or file: %% 1q p10/p50/p90; quantum p50 (degrees)%n", MotorProbe.STILL_TARGET);
        System.out.printf("%-44s %5s %8s %7s %6s %7s %6s %7s %-16s %8s%n", "group, profile or file", "sess", "still",
                "turning", "1q", "/1000", "runs", "noSens", "1q per sess.", "quantum");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (r.motor.stillOn > 0 || r.motor.noQuantum > 0) {
                idea2(r.label, r.motor);
            }
        }
        System.out.printf("%nIDEA 3 - step/error: ticks that start outside the box (error > half the width and > 1"
                + " degree); r = step projected on the error / error, p10/p50/p90; over = %% with r > 1; CV of r in the"
                + " runs of 3+ ticks in a row, p10/p50/p90%n");
        System.out.printf("%-44s %8s %-16s %6s %6s %-16s%n", "group, profile or file", "tick", "r", "over", "runs",
                "CV runs");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (r.motor.approach > 0) {
                idea3(r.label, r.motor);
            }
        }
        System.out.printf("%nIDEA 4 - dead zone: crosshair close to the target; ticks with the target at 0.5-4 degrees/s in yaw"
                + " (band above 4-8) and 0.5-6 in pitch (above 6-12): how many and %% with no turn on that axis;"
                + " tracking gains (target >= 8 degrees/s) yaw, pitch and pitch/yaw; yaw gain in the slow band"
                + " and in the one above (gYl, gYs)%n");
        System.out.printf("%-44s %8s %6s %8s %6s %8s %6s %8s %6s %6s %6s %6s %6s %6s%n", "group, profile or file",
                "Y slow", "still", "Y above", "still", "P slow", "still", "P above", "still", "gY", "gP", "gP/gY",
                "gYl", "gYs");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (r.motor.dead[0] + r.motor.dead[2] + r.motor.dead[4] + r.motor.dead[6] > 0) {
                idea4(r.label, r.motor);
            }
        }
        System.out.printf("%nPER SESSION (ideas 3 and 4) - one value per session or file: median of r (at least %d ticks),"
                + " median of the CV (at least %d runs), gP (at least %d ticks), gYl (at least %d ticks); how many sessions"
                + " have the value, then min/p10/p50/p90/max%n", MotorProbe.MIN_RATIOS, MotorProbe.MIN_RUNS,
                MotorProbe.MIN_GAIN, MotorProbe.MIN_GAIN);
        System.out.printf("%-44s %-30s %-30s %-30s %-30s%n", "group, profile or file", "median r", "median CV", "gP",
                "gYl");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (!r.motor.perSession.isEmpty()) {
                System.out.printf("%-44s %-30s %-30s %-30s %-30s%n", cut(r.label, 44), spread(r.motor.perSession, 0),
                        spread(r.motor.perSession, 1), spread(r.motor.perSession, 2), spread(r.motor.perSession, 3));
            }
        }
        System.out.printf("%nIDEA 5 - reaction to the target's reversal (ticks up to the turn in the new direction):"
                + " measures, early, no answer within %d ticks, distinct values, p10/p50/p90, tail = (p90-p50)/"
                + "(p50-p10), counts for 0..8+ ticks%n", MotorProbe.REACTION_MAX);
        System.out.printf("%-44s %6s %6s %6s %5s %-10s %6s %s%n", "group, profile or file", "meas.", "early",
                "none", "val.", "p10/50/90", "tail", "0 1 2 3 4 5 6 7 8+");
        for (Row r : all) {
            if (r == null) {
                System.out.println("--");
            } else if (!r.motor.reactions.isEmpty()) {
                idea5(r.label, r.motor);
            }
        }
    }

    private static void idea1(String label, List<TurnShapeProbe.Shape> shapes) {
        int n = shapes.size();
        long early = shapes.stream().filter(s -> s.centroid < 0.45).count();
        long late = shapes.stream().filter(s -> s.centroid > 0.55).count();
        long last = shapes.stream().filter(s -> s.peakAt == s.ticks).count();
        long penult = shapes.stream().filter(s -> s.peakAt == s.ticks - 1).count();
        System.out.printf(Locale.ROOT, "%-44s %6d %-14s %-14s %-14s %6.1f %6.1f %6.1f %6.1f%n", cut(label, 44), n,
                q(shapes, s -> s.ticks), q(shapes, s -> s.centroid), q(shapes, s -> s.peakPos), 100.0 * early / n,
                100.0 * late / n, 100.0 * last / n, 100.0 * penult / n);
    }

    private static void idea2(String label, MotorProbe.Tally t) {
        List<Double> perSession = new ArrayList<>();
        List<Double> quanta = new ArrayList<>();
        for (double[] s : t.microSessions) {
            if (s[1] > 0) {
                perSession.add(100.0 * s[2] / s[1]);
            }
            quanta.add(s[3]);
        }
        System.out.printf(Locale.ROOT, "%-44s %5d %8d %7.1f %6.1f %7.1f %6d %7d %-16s %8s%n", cut(label, 44),
                t.microSessions.size(), t.stillOn, pctOf(t.stillMoved, t.stillOn), pctOf(t.oneCount, t.stillMoved),
                t.stillOn == 0 ? 0.0 : 1000.0 * t.oneCount / t.stillOn, t.oneRuns, t.noQuantum, qd(perSession),
                quanta.isEmpty() ? "-" : String.format(Locale.ROOT, "%.4f", at(sorted(quanta), 0.5)));
    }

    private static void idea3(String label, MotorProbe.Tally t) {
        System.out.printf(Locale.ROOT, "%-44s %8d %-16s %6.1f %6d %-16s%n", cut(label, 44), t.approach, qd(t.ratios),
                pctOf(t.overshoot, t.approach), t.runCv.size(), qd(t.runCv));
    }

    private static void idea4(String label, MotorProbe.Tally t) {
        long[] d = t.dead;
        double gy = t.gainYawXX > 0 ? t.gainYawXY / t.gainYawXX : Double.NaN;
        double gp = t.gainPitchXX > 0 ? t.gainPitchXY / t.gainPitchXX : Double.NaN;
        double[] g = t.slowGain;
        double gSlow = g[1] > 0 ? g[0] / g[1] : Double.NaN;
        double gAbove = g[3] > 0 ? g[2] / g[3] : Double.NaN;
        System.out.printf(Locale.ROOT, "%-44s %8d %6.1f %8d %6.1f %8d %6.1f %8d %6.1f %6s %6s %6s %6s %6s%n",
                cut(label, 44), d[0], pctOf(d[1], d[0]), d[2], pctOf(d[3], d[2]), d[4], pctOf(d[5], d[4]), d[6],
                pctOf(d[7], d[6]), num2(gy), num2(gp), num2(gp / gy), num2(gSlow), num2(gAbove));
    }

    private static void idea5(String label, MotorProbe.Tally t) {
        int[] hist = new int[9];
        java.util.Set<Integer> distinct = new java.util.TreeSet<>();
        List<Double> values = new ArrayList<>();
        for (int r : t.reactions) {
            hist[Math.min(8, r)]++;
            distinct.add(r);
            values.add((double) r);
        }
        double[] v = sorted(values);
        double p10 = at(v, 0.1);
        double p50 = at(v, 0.5);
        double p90 = at(v, 0.9);
        StringBuilder h = new StringBuilder();
        for (int c : hist) {
            h.append(h.length() == 0 ? "" : " ").append(c);
        }
        System.out.printf(Locale.ROOT, "%-44s %6d %6d %6d %5d %-10s %6.2f %s%n", cut(label, 44), t.reactions.size(),
                t.anticipated, t.unanswered, distinct.size(),
                String.format(Locale.ROOT, "%.0f/%.0f/%.0f", p10, p50, p90), (p90 - p50) / Math.max(1.0, p50 - p10), h);
    }

    private static double pctOf(long part, long whole) {
        return whole == 0 ? 0.0 : 100.0 * part / whole;
    }

    private static double[] sorted(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).filter(x -> !Double.isNaN(x)).sorted().toArray();
    }

    /** p10/p50/p90 of a list, or "-". */
    private static String qd(List<Double> values) {
        double[] v = sorted(values);
        if (v.length == 0) {
            return "-";
        }
        return String.format(Locale.ROOT, "%s/%s/%s", num(at(v, 0.1)), num(at(v, 0.5)), num(at(v, 0.9)));
    }

    /** How many sessions have value {@code at}, then its min/p10/p50/p90/max over them, or "-". */
    private static String spread(List<double[]> sessions, int at) {
        List<Double> values = new ArrayList<>();
        for (double[] s : sessions) {
            values.add(s[at]);
        }
        double[] v = sorted(values);
        if (v.length == 0) {
            return "-";
        }
        return String.format(Locale.ROOT, "%d %s/%s/%s/%s/%s", v.length, num2(v[0]), num2(at(v, 0.1)),
                num2(at(v, 0.5)), num2(at(v, 0.9)), num2(v[v.length - 1]));
    }

    private static String num2(double x) {
        return Double.isNaN(x) || Double.isInfinite(x) ? "-" : String.format(Locale.ROOT, "%.2f", x);
    }

    private static void header() {
        System.out.printf("%-44s %5s %5s %8s %5s %6s %6s %6s %6s %6s %7s %6s %7s %6s %6s%n", "profile or file", "sess",
                "catch", "tick", "cine%", "1tick", "2tick", "turns", "cineT", "nohit", "INTERP", "/1000", "LINEAR",
                "/1000", "sess.I/L");
    }

    private static void line(Row r) {
        TurnShapeProbe.Tally t = r.tally;
        long plain = t.plainTicks();
        double cine = t.judgedTicks == 0 ? 0.0 : 100.0 * t.cineTicks / t.judgedTicks;
        double perI = plain == 0 ? 0.0 : 1000.0 * t.interp / plain;
        double perL = plain == 0 ? 0.0 : 1000.0 * t.linear / plain;
        System.out.printf(Locale.ROOT, "%-44s %5d %5d %8d %5.1f %6d %6d %6d %6d %6d %7d %6.2f %7d %6.2f %3d/%-3d%n",
                cut(r.label, 44), t.sessions, r.caught, plain, cine, t.oneTick, t.twoTick, t.turns - t.cineTurns,
                t.cineTurns, t.noHitTurns, t.interp, perI, t.linear, perL, t.sessionsInterp, t.sessionsLinear);
        System.out.printf(Locale.ROOT, "DATI;%s;%d;%d;%d;%d;%d;%d;%d;%d;%d;%d;%d;%d;%d;%d%n", r.label, r.group,
                t.sessions, r.caught, t.judgedTicks, t.cineTicks, t.oneTick, t.twoTick, t.turns, t.cineTurns,
                t.noHitTurns, t.interp, t.linear, t.sessionsInterp, t.sessionsLinear);
        if (!r.caughtBy.isEmpty()) {
            System.out.println("   caught by (sessions): " + r.caughtBy);
        }
    }

    private static void metrics(String label, List<TurnShapeProbe.Shape> shapes) {
        long peakFirst = shapes.stream().filter(s -> s.peakAt == 1).count();
        System.out.printf(Locale.ROOT, "%-24s %6d %-14s %-14s %5.1f %-14s %-14s %-14s %-14s %-14s %-14s %-14s %-14s%n",
                cut(label, 24), shapes.size(), q(shapes, s -> s.ticks), q(shapes, s -> s.total),
                100.0 * peakFirst / shapes.size(), q(shapes, s -> s.firstWeight), q(shapes, s -> s.startRatio),
                q(shapes, s -> s.ratioMean), q(shapes, s -> s.ratioCv), q(shapes, s -> s.equal),
                q(shapes, s -> s.tail), q(shapes, s -> s.last), q(shapes, s -> s.straight));
    }

    /** p10/p50/p90 of the values that are numbers, or "-". */
    private static String q(List<TurnShapeProbe.Shape> shapes, ToDoubleFunction<TurnShapeProbe.Shape> f) {
        double[] v = shapes.stream().mapToDouble(f).filter(x -> !Double.isNaN(x)).sorted().toArray();
        if (v.length == 0) {
            return "-";
        }
        return String.format(Locale.ROOT, "%s/%s/%s", num(at(v, 0.1)), num(at(v, 0.5)), num(at(v, 0.9)));
    }

    private static double at(double[] sorted, double quantile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.floor(quantile * sorted.length))];
    }

    private static String num(double x) {
        return Math.abs(x) >= 10 ? String.format(Locale.ROOT, "%.0f", x) : String.format(Locale.ROOT, "%.2f", x);
    }

    private static String cut(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }

    /** Every turn of three ticks or more, one per line: who, the rules, the deltas per tick. */
    static void dump(List<Row> rows, Path file) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write("gruppo;etichetta;tick;gradi;interp;linear;stop;inbox;nocolpo;dy;dp\n");
            for (Row r : rows) {
                for (TurnShapeProbe.Shape s : r.tally.shapes) {
                    StringBuilder dy = new StringBuilder();
                    StringBuilder dp = new StringBuilder();
                    for (int i = 0; i < s.ticks; i++) {
                        dy.append(i == 0 ? "" : " ").append(String.format(Locale.ROOT, "%.3f", s.dy[i]));
                        dp.append(i == 0 ? "" : " ").append(String.format(Locale.ROOT, "%.3f", s.dp[i]));
                    }
                    w.write(String.format(Locale.ROOT, "%d;%s;%d;%.2f;%d;%d;%d;%d;%d;%s;%s%n", r.group, r.label,
                            s.ticks, s.total, s.interp ? 1 : 0, s.linear ? 1 : 0, s.stopped ? 1 : 0,
                            s.inBoxEnd ? 1 : 0, s.noHit ? 1 : 0, dy, dp));
                }
            }
        }
        System.out.printf("%nturns written to %s%n", file);
    }
}
