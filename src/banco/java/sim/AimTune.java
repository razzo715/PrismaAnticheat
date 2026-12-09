package sim;

import dev.prisma.ac.check.aim.AimRnnCheck;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 0.12: tuning of the aim checks on the killaura bench (opponent that
 * strafes). For each AuraSim profile it collects the probability of MX's
 * network on every window and prints its distribution: where the threshold lies that
 * separates humans from auras.
 *
 * Arguments: sessions per profile, seconds per session, ping (ms, one way).
 */
public final class AimTune {

    public static void main(String[] args) {
        PeStub.install();
        if (args.length > 0 && args[0].equals("aim")) {
            aim(args.length > 1 ? Integer.parseInt(args[1]) : 60, args.length > 2 ? Integer.parseInt(args[2]) : 3000);
            return;
        }
        if (args.length > 0 && args[0].equals("flags")) {
            // flags <check> <sessions> <seconds> <ping...>: sessions flagged by that check
            String check = args[1];
            int n = Integer.parseInt(args[2]);
            int secs = Integer.parseInt(args[3]);
            for (int a = 4; a < args.length; a++) {
                int lat = Integer.parseInt(args[a]);
                StringBuilder sb = new StringBuilder(String.format("%s, network %d ms:", check, lat));
                for (AuraSim.Profile profile : AuraSim.Profile.values()) {
                    int flagged = 0;
                    for (int s = 0; s < n; s++) {
                        AuraSim.Result r = AuraSim.run(profile, 7919L * s + lat * 31 + profile.slot(), secs, lat,
                                lat / 3);
                        if (r.flags.containsKey(check)) {
                            flagged++;
                        }
                    }
                    sb.append(String.format(" %s=%d%%", profile.name().toLowerCase(), 100 * flagged / n));
                }
                System.out.println(sb);
            }
            return;
        }
        if (args.length > 0 && args[0].equals("targetrules")) {
            targetRules();
            return;
        }
        if (args.length > 0 && args[0].equals("rnnprofili")) {
            rnnProfiles(args.length > 1 ? Integer.parseInt(args[1]) : 20, args.length > 2 ? Integer.parseInt(args[2]) : 120,
                    args.length > 3 && args[3].equals("tutti"));
            return;
        }
        if (args.length > 0 && args[0].equals("rnnwindows")) {
            rnnWindows(args.length > 1 ? Integer.parseInt(args[1]) : 20, args.length > 2 ? Integer.parseInt(args[2]) : 120);
            return;
        }
        if (args.length > 0 && args[0].equals("rnnrules")) {
            rnnRules();
            return;
        }
        if (args.length > 0 && args[0].equals("randomizer")) {
            randomizer();
            return;
        }
        if (args.length > 0 && args[0].equals("cluster")) {
            cluster();
            return;
        }
        if (args.length > 0 && args[0].equals("target")) {
            target(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            return;
        }
        int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 120;
        int latency = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        double[] cuts = {0.911, 0.94, 0.96, 0.97, 0.98, 0.99};
        System.out.printf("rnn, %d sessions of %d s, network %d ms%n", seeds, seconds, latency);
        System.out.printf("%-18s %6s %6s %6s %6s %6s", "profile", "win.", "p50", "p90", "p99", "max");
        for (double c : cuts) {
            System.out.printf(" >%-6s", c);
        }
        System.out.println();
        for (AuraSim.Profile profile : AuraSim.Profile.values()) {
            List<Double> all = new ArrayList<>();
            AimRnnCheck.testProbabilities = all::add;
            for (int s = 0; s < seeds; s++) {
                AuraSim.run(profile, 7919L * s + latency * 31 + profile.slot(), seconds, latency, latency / 3);
            }
            AimRnnCheck.testProbabilities = null;
            if (all.isEmpty()) {
                System.out.printf("%-18s %6d%n", profile, 0);
                continue;
            }
            Collections.sort(all);
            System.out.printf("%-18s %6d %6.3f %6.3f %6.3f %6.3f", profile, all.size(), q(all, 0.5), q(all, 0.9),
                    q(all, 0.99), all.get(all.size() - 1));
            for (double c : cuts) {
                int over = 0;
                for (double p : all) {
                    if (p > c) {
                        over++;
                    }
                }
                System.out.printf(" %6.1f%%", 100.0 * over / all.size());
            }
            System.out.println();
        }
    }

    /**
     * the MX network with our rule and with MX's on the sessions of bancoAura (the seeds, networks and
     * profiles of {@code AuraSim.verify}; humans only, every profile with "tutti"). Per profile and rule: the windows,
     * how many pass the threshold, MX's bands, and the sessions it would flag standalone, armed as today and armed
     * also by stillsnap; then how many sessions stillsnap flagged in, the windows only stillsnap armed and the
     * sessions flagged only thanks to it. One pass per speedNorm (it acts before the network): ours with the factory
     * settings untouched, as bancoAura runs, then MX's.
     * <pre>java sim.AimTune rnnprofili 20 120 [tutti]</pre>
     */
    static void rnnProfiles(int seeds, int seconds, boolean all) {
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
        java.util.Map<String, String> categories = new java.util.HashMap<>();
        for (dev.prisma.ac.check.Check c : new dev.prisma.ac.data.PlayerData(new java.util.UUID(0x88L, 0x88L), "rnn")
                .getChecks()) {
            categories.put(c.getName(), c.getCategory());
        }
        double model = dev.prisma.ac.ml.rnn.RnnService.model().getThreshold();
        List<AuraSim.Profile> profiles = new ArrayList<>();
        for (AuraSim.Profile p : AuraSim.Profile.values()) {
            if (!all && !p.human) {
                continue;
            }
            profiles.add(p);
        }
        RnnReplay.Rule[] rules = {RnnReplay.OURS, RnnReplay.MX};
        RnnReplay[][][][] logs = new RnnReplay[rules.length][nets.length][profiles.size()][seeds];
        int mismatches = 0;
        for (int r = 0; r < rules.length; r++) {
            if (r > 0) {
                RnnReplay.loadSettings("checks:\n" + RnnReplay.speedNormYaml(rules[r]));
            }
            for (int n = 0; n < nets.length; n++) {
                for (int i = 0; i < profiles.size(); i++) {
                    AuraSim.Profile p = profiles.get(i);
                    for (int s = 0; s < seeds; s++) {
                        RnnReplay log = new RnnReplay();
                        AimRnnCheck.testProbabilities = log::window;
                        AuraSim.infoSink = (name, info) -> log.flag(name, categories.get(name));
                        AuraSim.run(p, 1000L * s + nets[n][0] * 7 + p.slot(), seconds, nets[n][0], nets[n][1]);
                        logs[r][n][i][s] = log;
                        // the real check ran with the factory rule, armed as today
                        if (log.judge(RnnReplay.OURS, model, RnnReplay.Armers.TODAY).flags != log.realFlags()) {
                            mismatches++;
                        }
                    }
                }
            }
        }
        AimRnnCheck.testProbabilities = null;
        AuraSim.infoSink = null;
        System.out.printf("%nRNN - %d sessions of %d s per profile and network (seeds and networks of bancoAura)%n", seeds, seconds);
        for (RnnReplay.Rule rule : rules) {
            System.out.printf("rule %s: %s%n", rule.name(), rule.describe(model));
        }
        System.out.println("columns: windows, over threshold, p max, MX bands >0.6/>0.7/>0.8/>0.9 (% of the windows);"
                + " sessions with a flag: standalone / armed as today / armed also by stillsnap;"
                + " sessions with a stillsnap flag, windows armed only by stillsnap, sessions flagged only thanks"
                + " to stillsnap");
        int[][][] totals = new int[2][rules.length][6];
        for (int n = 0; n < nets.length; n++) {
            System.out.printf("%n-- network %d+-%d ms --%n", nets[n][0], nets[n][1]);
            for (int i = 0; i < profiles.size(); i++) {
                AuraSim.Profile p = profiles.get(i);
                for (int r = 0; r < rules.length; r++) {
                    int windows = 0;
                    int over = 0;
                    double max = 0.0;
                    int[] bands = new int[RnnReplay.BANDS.length];
                    int[] row = new int[6];
                    for (RnnReplay log : logs[r][n][i]) {
                        RnnReplay.Outcome alone = log.judge(rules[r], model, RnnReplay.Armers.STANDALONE);
                        RnnReplay.Outcome today = log.judge(rules[r], model, RnnReplay.Armers.TODAY);
                        RnnReplay.Outcome still = log.judge(rules[r], model, RnnReplay.Armers.STILLSNAP);
                        windows += alone.windows;
                        over += alone.over;
                        max = Math.max(max, log.maxProbability());
                        for (int b = 0; b < bands.length; b++) {
                            bands[b] += log.windowsAbove(RnnReplay.BANDS[b]);
                        }
                        row[0] += alone.flags > 0 ? 1 : 0;
                        row[1] += today.flags > 0 ? 1 : 0;
                        row[2] += still.flags > 0 ? 1 : 0;
                        row[3] += log.stillsnapFlags() > 0 ? 1 : 0;
                        row[4] += still.stillWindows;
                        row[5] += still.stillFlags > 0 ? 1 : 0;
                    }
                    int kind = p.human ? 0 : 1;
                    for (int k = 0; k < row.length; k++) {
                        totals[kind][r][k] += row[k];
                    }
                    StringBuilder b = new StringBuilder();
                    for (int k = 0; k < bands.length; k++) {
                        b.append(String.format("%s%5.1f", k == 0 ? "" : "/", 100.0 * bands[k] / Math.max(1, windows)));
                    }
                    System.out.printf("%-6s %-18s %-6s %5d %5.1f%% %5.3f  %s%%  %2d/%2d/%2d  st %2d win %3d %2d%n",
                            p.human ? "human" : "cheat", r == 0 ? p.name() : "", rules[r].name(), windows,
                            100.0 * over / Math.max(1, windows), max, b, row[0], row[1], row[2], row[3], row[4], row[5]);
                }
            }
        }
        System.out.printf("%nTOTAL (4 networks, %d sessions per profile and network)%n", seeds);
        for (int kind = 0; kind < 2; kind++) {
            boolean human = kind == 0;
            long count = profiles.stream().filter(p -> p.human == human).count();
            if (count == 0) {
                continue;
            }
            long sessions = count * nets.length * seeds;
            for (int r = 0; r < rules.length; r++) {
                int[] t = totals[kind][r];
                System.out.printf("%-6s %-6s sessions with an rnn flag: standalone %d/%d, armed as today %d, armed also"
                                + " by stillsnap %d; sessions with a stillsnap flag %d, windows armed only by"
                                + " stillsnap %d, sessions flagged only thanks to stillsnap %d%n",
                        human ? "humans" : "cheat", rules[r].name(), t[0], sessions, t[1], t[2], t[3], t[4], t[5]);
            }
        }
        System.out.println(mismatches == 0 ? "check: the redone judgment matches the real check in every session"
                : "WARNING: the redone judgment does not match the real check in " + mismatches + " sessions");
    }

    /** The same distribution on the classic bench (AimSim: rhythmic target, AimGen's aimbot). */
    static void aim(int players, int rotations) {
        double[] cuts = {0.911, 0.94, 0.96, 0.97, 0.98, 0.99};
        for (double pace : new double[]{0.5, 1.0, 2.0}) {
            System.out.printf("%nrnn on AimSim, pace x%.1f, %d players x %d rotations%n", pace, players, rotations);
            for (AimGen.Kind kind : AimGen.Kind.values()) {
                List<Double> all = new ArrayList<>();
                AimRnnCheck.testProbabilities = all::add;
                for (int p = 0; p < players; p++) {
                    AimSim.run(kind, 1_000_003L * (p + 1) + (long) (pace * 97), rotations, pace, 400);
                }
                AimRnnCheck.testProbabilities = null;
                if (all.isEmpty()) {
                    continue;
                }
                Collections.sort(all);
                System.out.printf("%-12s %6d %6.3f %6.3f %6.3f %6.3f", kind, all.size(), q(all, 0.5), q(all, 0.9),
                        q(all, 0.99), all.get(all.size() - 1));
                for (double c : cuts) {
                    int over = 0;
                    for (double v : all) {
                        if (v > c) {
                            over++;
                        }
                    }
                    System.out.printf(" %6.1f%%", 100.0 * over / all.size());
                }
                System.out.println();
            }
        }
    }

    /** Target check: the "towards the target" ratio of each 40-tick block, per profile. */
    static void target(int seeds, int seconds, int latency) {
        double[] cuts = {0.85, 0.9, 0.925, 0.95, 0.975};
        System.out.printf("target, %d sessions of %d s, network %d ms%n", seeds, seconds, latency);
        for (AuraSim.Profile profile : AuraSim.Profile.values()) {
            List<Double> all = new ArrayList<>();
            dev.prisma.ac.check.aim.AimTargetCheck.testRatios = all::add;
            for (int s = 0; s < seeds; s++) {
                AuraSim.run(profile, 7919L * s + latency * 31 + profile.slot(), seconds, latency, latency / 3);
            }
            dev.prisma.ac.check.aim.AimTargetCheck.testRatios = null;
            if (all.isEmpty()) {
                System.out.printf("%-18s %6d%n", profile, 0);
                continue;
            }
            Collections.sort(all);
            System.out.printf("%-18s %6d %6.3f %6.3f %6.3f %6.3f", profile, all.size(), q(all, 0.5), q(all, 0.9),
                    q(all, 0.99), all.get(all.size() - 1));
            for (double c : cuts) {
                int over = 0;
                for (double v : all) {
                    if (v > c) {
                        over++;
                    }
                }
                System.out.printf(" >%s %5.1f%%", c, 100.0 * over / all.size());
            }
            System.out.println();
        }
    }

    /** Cluster rules (heuristic): percentage of windows in which each one fires, per profile. */
    static void cluster() {
        String[] names = {"sync>8", "aggr>8", "aim>7", "aim>8", "const>3", "const>6", "const>8", "sync10+aim>7"};
        java.util.function.Function<int[], boolean[]> rules = c -> new boolean[]{
                c[0] > 8, c[1] > 8, c[2] > 7, c[2] > 8, c[3] > 3, c[3] > 6, c[3] > 8, c[0] > 9 && c[2] > 7};
        StringBuilder head = new StringBuilder(String.format("%-22s %6s", "profile", "win."));
        for (String n : names) {
            head.append(String.format(" %12s", n));
        }
        System.out.println("cluster windows, killaura (AuraSim, 60 ms, 10 x 120 s)");
        System.out.println(head);
        for (AuraSim.Profile profile : AuraSim.Profile.values()) {
            List<int[]> all = new ArrayList<>();
            dev.prisma.ac.check.aim.heuristic.ClusterComponent.testCounts = all::add;
            for (int s = 0; s < 10; s++) {
                AuraSim.run(profile, 7919L * s + 60 * 31 + profile.slot(), 120, 60, 20);
            }
            printRules(profile.name(), all, rules, names.length);
        }
        System.out.println("cluster windows, rhythmic target (AimSim, 40 x 3000)");
        for (double pace : new double[]{1.0, 2.0}) {
            for (AimGen.Kind kind : AimGen.Kind.values()) {
                List<int[]> all = new ArrayList<>();
                dev.prisma.ac.check.aim.heuristic.ClusterComponent.testCounts = all::add;
                for (int p = 0; p < 40; p++) {
                    AimSim.run(kind, 1_000_003L * (p + 1) + (long) (pace * 97), 3000, pace, 400);
                }
                printRules(kind + " x" + pace, all, rules, names.length);
            }
        }
        dev.prisma.ac.check.aim.heuristic.ClusterComponent.testCounts = null;
    }

    /** Network rules: sessions flagged with "k windows above t over the last n". */
    /**
     * How many windows in a row the MX network needs (history and needed, threshold 0.6, speedNorm 0, standalone):
     * the bancoAura sessions run once with the factory settings, then every rule judges the same window
     * probabilities. For each rule: sessions with at least one flag, flags in all, and the window that raised the
     * first flag (median and 90th percentile, 1 = the first window of the session).
     */
    static void rnnWindows(int seeds, int seconds) {
        int[][] nets = {{15, 3}, {60, 20}, {150, 50}, {300, 120}};
        java.util.Map<String, String> categories = new java.util.HashMap<>();
        for (dev.prisma.ac.check.Check c : new dev.prisma.ac.data.PlayerData(new java.util.UUID(0x89L, 0x89L), "rnn")
                .getChecks()) {
            categories.put(c.getName(), c.getCategory());
        }
        double model = dev.prisma.ac.ml.rnn.RnnService.model().getThreshold();
        RnnReplay.Rule[] rules = {
                new RnnReplay.Rule("1 of 1", 0.0, 0.6, 1, 1),
                new RnnReplay.Rule("2 of 2", 0.0, 0.6, 2, 2),
                new RnnReplay.Rule("2 of 3", 0.0, 0.6, 3, 2),
                new RnnReplay.Rule("3 of 3", 0.0, 0.6, 3, 3),
                new RnnReplay.Rule("3 of 4", 0.0, 0.6, 4, 3)};
        AuraSim.Profile[] profiles = AuraSim.Profile.values();
        int[][][] perProfile = new int[profiles.length][rules.length][1];
        int[][] flagged = new int[2][rules.length];
        long[][] flags = new long[2][rules.length];
        List<List<List<Integer>>> first = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            List<List<Integer>> byRule = new ArrayList<>();
            for (int r = 0; r < rules.length; r++) {
                byRule.add(new ArrayList<>());
            }
            first.add(byRule);
        }
        int[] sessions = new int[2];
        long windows = 0;
        int mismatches = 0;
        for (int[] net : nets) {
            for (int i = 0; i < profiles.length; i++) {
                AuraSim.Profile p = profiles[i];
                for (int s = 0; s < seeds; s++) {
                    RnnReplay log = new RnnReplay();
                    AimRnnCheck.testProbabilities = log::window;
                    AuraSim.infoSink = (name, info) -> log.flag(name, categories.get(name));
                    AuraSim.run(p, 1000L * s + net[0] * 7 + p.slot(), seconds, net[0], net[1]);
                    int kind = p.human ? 0 : 1;
                    sessions[kind]++;
                    for (int r = 0; r < rules.length; r++) {
                        RnnReplay.Outcome o = log.judge(rules[r], model, RnnReplay.Armers.STANDALONE);
                        if (r == 0) {
                            windows += o.windows;
                        }
                        // the real check ran with the factory rule (3 of 3): the replay must agree with it
                        if (r == 3 && o.flags != log.realFlags()) {
                            mismatches++;
                        }
                        flags[kind][r] += o.flags;
                        if (o.flags > 0) {
                            flagged[kind][r]++;
                            perProfile[i][r][0]++;
                            first.get(kind).get(r).add(o.firstFlagWindow);
                        }
                    }
                }
            }
        }
        AimRnnCheck.testProbabilities = null;
        AuraSim.infoSink = null;
        System.out.printf("%nRNN WINDOWS - bancoAura sessions: %d seeds x %d s x 4 networks, threshold 0.6,"
                + " speedNorm 0, standalone; %d windows judged%n", seeds, seconds, windows);
        StringBuilder head = new StringBuilder(String.format("%-28s", "sessions with a flag"));
        for (RnnReplay.Rule r : rules) {
            head.append(String.format(" %8s", r.name()));
        }
        System.out.println(head);
        for (int i = 0; i < profiles.length; i++) {
            StringBuilder row = new StringBuilder(String.format("%-6s %-21s", profiles[i].human ? "human" : "cheat",
                    profiles[i].name()));
            for (int r = 0; r < rules.length; r++) {
                row.append(String.format(" %8d", perProfile[i][r][0]));
            }
            System.out.println(row);
        }
        System.out.printf("%nTOTAL (%d sessions per profile)%n", seeds * nets.length);
        for (int k = 0; k < 2; k++) {
            for (int r = 0; r < rules.length; r++) {
                List<Integer> f = first.get(k).get(r);
                java.util.Collections.sort(f);
                String when = f.isEmpty() ? "-" : f.get(f.size() / 2) + " / " + f.get(Math.min(f.size() - 1,
                        (int) Math.ceil(f.size() * 0.9) - 1));
                System.out.printf("%-6s %-7s sessions flagged %4d/%d (%5.1f%%), flags %5d, first flag at window"
                                + " (median / p90) %s%n", k == 0 ? "humans" : "cheats", rules[r].name(), flagged[k][r],
                        sessions[k], 100.0 * flagged[k][r] / Math.max(1, sessions[k]), flags[k][r], when);
            }
        }
        System.out.println(mismatches == 0 ? "check: the replayed 3 of 3 matches the real check in every session"
                : "WARNING: the replayed 3 of 3 does not match the real check in " + mismatches + " sessions");
    }

    static void rnnRules() {
        double[][] rules = {{0.911, 3, 5}, {0.94, 3, 5}, {0.94, 4, 5}, {0.95, 3, 5}, {0.95, 4, 6}, {0.955, 3, 6}};
        StringBuilder head = new StringBuilder(String.format("%-22s", "profile"));
        for (double[] r : rules) {
            head.append(String.format(" %14s", ">" + r[0] + " " + (int) r[1] + "/" + (int) r[2]));
        }
        for (int mode = 0; mode < 2; mode++) {
            System.out.println(mode == 0 ? "rnn, killaura (AuraSim, 15/60/150 ms, 3 x 10 x 120 s)"
                    : "rnn, rhythmic target (AimSim, 60 x 3000, pace x1 and x2)");
            System.out.println(head);
            List<Object[]> runs = new ArrayList<>();
            if (mode == 0) {
                for (AuraSim.Profile profile : AuraSim.Profile.values()) {
                    runs.add(new Object[]{profile.name(), profile});
                }
            } else {
                for (AimGen.Kind kind : AimGen.Kind.values()) {
                    runs.add(new Object[]{kind.name(), kind});
                }
            }
            for (Object[] run : runs) {
                List<List<Double>> sessions = new ArrayList<>();
                if (mode == 0) {
                    AuraSim.Profile profile = (AuraSim.Profile) run[1];
                    for (int lat : new int[]{15, 60, 150}) {
                        for (int s = 0; s < 10; s++) {
                            List<Double> ps = new ArrayList<>();
                            AimRnnCheck.testProbabilities = ps::add;
                            AuraSim.run(profile, 7919L * s + lat * 31 + profile.slot(), 120, lat, lat / 3);
                            sessions.add(ps);
                        }
                    }
                } else {
                    for (double pace : new double[]{1.0, 2.0}) {
                        for (int p = 0; p < 60; p++) {
                            List<Double> ps = new ArrayList<>();
                            AimRnnCheck.testProbabilities = ps::add;
                            AimSim.run((AimGen.Kind) run[1], 1_000_003L * (p + 1) + (long) (pace * 97), 3000, pace, 400);
                            sessions.add(ps);
                        }
                    }
                }
                AimRnnCheck.testProbabilities = null;
                StringBuilder sb = new StringBuilder(String.format("%-22s", run[0]));
                for (double[] r : rules) {
                    int flagged = 0;
                    for (List<Double> ps : sessions) {
                        if (flags(ps, r[0], (int) r[1], (int) r[2])) {
                            flagged++;
                        }
                    }
                    sb.append(String.format(" %13.0f%%", 100.0 * flagged / sessions.size()));
                }
                System.out.println(sb);
            }
        }
    }

    /** Target check: sessions flagged with the current rule and with "k blocks above t over the last n". */
    static void targetRules() {
        double[][] rules = {{0.925, 3, 4}, {0.925, 4, 5}, {0.95, 3, 4}, {0.95, 3, 5}, {0.9, 4, 5}, {0.95, 2, 2}};
        StringBuilder head = new StringBuilder(String.format("%-22s", "profile"));
        for (double[] r : rules) {
            head.append(String.format(" %12s", r[1] == 0 ? "now" : ">" + r[0] + " " + (int) r[1] + "/" + (int) r[2]));
        }
        System.out.println("target, killaura (AuraSim, 15/60 ms, 2 x 40 x 120 s)");
        System.out.println(head);
        for (AuraSim.Profile profile : AuraSim.Profile.values()) {
            List<List<Double>> sessions = new ArrayList<>();
            for (int lat : new int[]{15, 60}) {
                for (int s = 0; s < 40; s++) {
                    List<Double> rs = new ArrayList<>();
                    dev.prisma.ac.check.aim.AimTargetCheck.testRatios = rs::add;
                    AuraSim.run(profile, 7919L * s + lat * 31 + profile.slot(), 120, lat, lat / 3);
                    sessions.add(rs);
                }
            }
            dev.prisma.ac.check.aim.AimTargetCheck.testRatios = null;
            StringBuilder sb = new StringBuilder(String.format("%-22s", profile.name()));
            for (double[] r : rules) {
                int flagged = 0;
                for (List<Double> rs : sessions) {
                    boolean hit;
                    if (r[1] == 0) {
                        double buffer = 0.0;
                        hit = false;
                        for (double v : rs) {
                            if (v > 0.85) {
                                buffer = Math.min(buffer + 1.0, 12.0);
                                if (buffer > 4.0) {
                                    hit = true;
                                    buffer = 0.0;
                                }
                            } else {
                                buffer = Math.max(0.0, buffer - 1.0);
                            }
                        }
                    } else {
                        hit = flags(rs, r[0], (int) r[1], (int) r[2]);
                    }
                    if (hit) {
                        flagged++;
                    }
                }
                sb.append(String.format(" %11.0f%%", 100.0 * flagged / sessions.size()));
            }
            System.out.println(sb);
        }
    }

    private static boolean flags(List<Double> ps, double t, int k, int n) {
        for (int end = 1; end <= ps.size(); end++) {
            int over = 0;
            for (int i = Math.max(0, end - n); i < end; i++) {
                if (ps.get(i) > t) {
                    over++;
                }
            }
            if (over >= k) {
                return true;
            }
        }
        return false;
    }

    /** Randomizer (heuristic): windows with small rises and falls, per threshold. */
    static void randomizer() {
        String[] names = {"3/3", "4/4", "5/5", "3/3 streak2", "4/4 streak2"};
        for (int mode = 0; mode < 2; mode++) {
            System.out.println(mode == 0 ? "randomizer, killaura (AuraSim, 60 ms, 10 x 120 s)"
                    : "randomizer, rhythmic target (AimSim, 40 x 3000)");
            StringBuilder head = new StringBuilder(String.format("%-22s %6s", "profile", "win."));
            for (String n : names) {
                head.append(String.format(" %12s", n));
            }
            System.out.println(head);
            List<Object[]> runs = new ArrayList<>();
            if (mode == 0) {
                for (AuraSim.Profile profile : AuraSim.Profile.values()) {
                    runs.add(new Object[]{profile.name(), profile, 0.0});
                }
            } else {
                for (double pace : new double[]{1.0, 2.0}) {
                    for (AimGen.Kind kind : AimGen.Kind.values()) {
                        runs.add(new Object[]{kind + " x" + pace, kind, pace});
                    }
                }
            }
            for (Object[] run : runs) {
                List<int[]> all = new ArrayList<>();
                dev.prisma.ac.check.aim.heuristic.RandomizerComponent.testCounts = all::add;
                if (mode == 0) {
                    AuraSim.Profile profile = (AuraSim.Profile) run[1];
                    for (int s = 0; s < 10; s++) {
                        AuraSim.run(profile, 7919L * s + 60 * 31 + profile.slot(), 120, 60, 20);
                    }
                } else {
                    for (int p = 0; p < 40; p++) {
                        AimSim.run((AimGen.Kind) run[1], 1_000_003L * (p + 1) + (long) ((double) run[2] * 97), 3000,
                                (double) run[2], 400);
                    }
                }
                int[] hits = new int[names.length];
                boolean prev3 = false;
                boolean prev4 = false;
                for (int[] c : all) {
                    boolean h3 = c[0] > 3 && c[1] > 3;
                    boolean h4 = c[0] > 4 && c[1] > 4;
                    boolean h5 = c[0] > 5 && c[1] > 5;
                    if (h3) {
                        hits[0]++;
                    }
                    if (h4) {
                        hits[1]++;
                    }
                    if (h5) {
                        hits[2]++;
                    }
                    if (h3 && prev3) {
                        hits[3]++;
                    }
                    if (h4 && prev4) {
                        hits[4]++;
                    }
                    prev3 = h3;
                    prev4 = h4;
                }
                StringBuilder sb = new StringBuilder(String.format("%-22s %6d", run[0], all.size()));
                for (int h : hits) {
                    sb.append(String.format(" %11.2f%%", all.isEmpty() ? 0.0 : 100.0 * h / all.size()));
                }
                System.out.println(sb);
            }
        }
        dev.prisma.ac.check.aim.heuristic.RandomizerComponent.testCounts = null;
    }

    private static void printRules(String name, List<int[]> all, java.util.function.Function<int[], boolean[]> rules,
                                   int n) {
        int[] hits = new int[n];
        for (int[] c : all) {
            boolean[] b = rules.apply(c);
            for (int i = 0; i < n; i++) {
                if (b[i]) {
                    hits[i]++;
                }
            }
        }
        StringBuilder sb = new StringBuilder(String.format("%-22s %6d", name, all.size()));
        for (int i = 0; i < n; i++) {
            sb.append(String.format(" %11.2f%%", all.isEmpty() ? 0.0 : 100.0 * hits[i] / all.size()));
        }
        System.out.println(sb);
    }

    private static double q(List<Double> sorted, double quantile) {
        int i = (int) Math.min(sorted.size() - 1, Math.round(quantile * (sorted.size() - 1)));
        return sorted.get(i);
    }
}
