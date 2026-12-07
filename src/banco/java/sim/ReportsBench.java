package sim;

import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.log.Tuning;
import dev.prisma.ac.staff.Reports;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * 0.12.1: true/false votes on alerts (precision and threshold advice) and player reports
 * (inside bancoUnita).
 */
public final class ReportsBench {

    private ReportsBench() {
    }

    public static void run(BiConsumer<String, Boolean> expect) {
        try {
            votes(expect);
        } catch (Exception broken) {
            expect.accept("votes: temporary files (" + broken + ")", false);
        }
        tuning(expect);
        reports(expect);
        try {
            flagsFolder(expect);
        } catch (Exception broken) {
            expect.accept("flags/ cleanup: temporary files (" + broken + ")", false);
        }
    }

    /**
     * Found while renaming the data files: at every start the flag log cleanup went through every *.log of flags/, and emptied the
     * votes, the reports and the old false positives file (their lines are not flag lines), or deleted them when
     * older than keepDays. Only the players' logs ({@code <uuid>.log}) are cleaned, as before.
     */
    private static void flagsFolder(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = Files.createTempDirectory("prisma-flags").toFile();
        File flags = new File(dir, "flags");
        Files.createDirectories(flags.toPath());
        long now = System.currentTimeMillis();
        long old = now - 40L * 86_400_000L;
        UUID anna = new UUID(31, 31);
        UUID luigi = new UUID(32, 32);
        // votes (6 fields), a report (7 fields, the fourth a name), the old false positives (5 fields), under their
        // names and under those of older builds (a server whose files could not be moved)
        java.util.Map<String, byte[]> others = new java.util.LinkedHashMap<>();
        others.put(dev.prisma.ac.log.DataFiles.VERDICTS, (now + "\tAnna\tLuigi\tspeed\tV\ttroppo veloce\n"
                + (now + 1) + "\tAnna\tLuigi\tfly\tF\tvolo\n").getBytes(StandardCharsets.UTF_8));
        others.put(dev.prisma.ac.log.DataFiles.REPORTS, (now + "\tAnna\t" + anna + "\tLuigi\t" + luigi + "\tcomando\tvola\n")
                .getBytes(StandardCharsets.UTF_8));
        others.put(dev.prisma.ac.log.DataFiles.FALSE_POSITIVES, "1000\tVecchio\tMario\tspeed\tvecchio dettaglio\n"
                .getBytes(StandardCharsets.UTF_8));
        others.put("verdetti.log", others.get(dev.prisma.ac.log.DataFiles.VERDICTS));
        others.put("segnalazioni.log", others.get(dev.prisma.ac.log.DataFiles.REPORTS));
        others.put("falsi-positivi.log", others.get(dev.prisma.ac.log.DataFiles.FALSE_POSITIVES));
        for (java.util.Map.Entry<String, byte[]> e : others.entrySet()) {
            Files.write(new File(flags, e.getKey()).toPath(), e.getValue());
        }
        // no vote for 40 days: the old cleanup deleted the file
        new File(flags, dev.prisma.ac.log.DataFiles.FALSE_POSITIVES).setLastModified(old);
        new File(flags, "falsi-positivi.log").setLastModified(old);
        // a player's log with a line from 40 days ago, and one not written for 40 days
        String recent = now + "\treach\tCombat\t1.0\t40\tworld\trecente";
        File own = new File(flags, luigi + ".log");
        Files.write(own.toPath(), (old + "\treach\tCombat\t1.0\t40\tworld\tvecchio\n" + recent + "\n")
                .getBytes(StandardCharsets.UTF_8));
        File stale = new File(flags, anna + ".log");
        Files.write(stale.toPath(), (old + "\tfly\tMovement\t1.0\t40\tworld\tvecchio\n").getBytes(StandardCharsets.UTF_8));
        stale.setLastModified(old);
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger("banco");
        for (int start = 1; start <= 2; start++) {
            dev.prisma.ac.log.FlagLog log = new dev.prisma.ac.log.FlagLog(dir, logger);
            log.configure(true, 30, 20_000);
            log.start();
            log.shutdown();
            boolean same = true;
            for (java.util.Map.Entry<String, byte[]> e : others.entrySet()) {
                File file = new File(flags, e.getKey());
                same &= file.isFile() && Arrays.equals(Files.readAllBytes(file.toPath()), e.getValue());
            }
            expect.accept("flags/ cleanup, start " + start + ": votes, reports, old false positives untouched", same);
            List<String> kept = own.isFile() ? Files.readAllLines(own.toPath(), StandardCharsets.UTF_8) : List.of();
            expect.accept("flags/ cleanup, start " + start + ": <uuid>.log loses the line from 40 days ago ("
                    + kept.size() + " left)", kept.equals(List.of(recent)));
            expect.accept("flags/ cleanup, start " + start + ": a <uuid>.log older than keepDays is deleted",
                    !stale.exists());
        }
    }

    private static void votes(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = Files.createTempDirectory("prisma-voti").toFile();
        File legacy = new File(dir, "false-positives.log");
        // a line from the old file (5 fields): counts as "false"
        Files.write(legacy.toPath(), "1000\tVecchio\tMario\tspeed\tvecchio dettaglio\n".getBytes(StandardCharsets.UTF_8));
        FlagStats s = new FlagStats(legacy);
        long now = 10_000_000_000L;
        s.load(now);
        expect.accept("votes: the old false-positives.log counts as false", s.falsePositives("speed") == 1);
        String v1 = s.markTrue("Anna", "Luigi", "speed", "troppo veloce", now);
        String twice = s.markTrue("Anna", "Luigi", "speed", null, now + 1000);
        expect.accept("votes: [V] only once (double click)", v1 != null && twice == null && s.truePositives("speed") == 1);
        String flip = s.markFalsePositive("Anna", "Luigi", "speed", "troppo veloce", now + 2000);
        expect.accept("votes: change of mind within a minute -> the last vote counts",
                flip != null && s.truePositives("speed") == 0 && s.falsePositives("speed") == 2);
        String other = s.markTrue("Bruno", "Luigi", "speed", "troppo veloce", now + 3000);
        expect.accept("votes: another staff member on the same alert counts", other != null && s.truePositives("speed") == 1);
        s.append(v1);
        s.append(flip);
        s.append(other);
        FlagStats reloaded = new FlagStats(legacy);
        reloaded.load(now + 10_000);
        expect.accept("votes: the same after a restart (verdicts.log + old file) "
                        + reloaded.truePositives("speed") + "/" + reloaded.falsePositives("speed"),
                reloaded.truePositives("speed") == 1 && reloaded.falsePositives("speed") == 2);
        FlagStats.Row row = null;
        s.onFlag("speed", "Movement", new UUID(1, 1), "troppo veloce", now);
        for (FlagStats.Row r : s.rows(3_600_000L, now + 4000)) {
            if (r.check().equals("speed")) {
                row = r;
            }
        }
        expect.accept("votes: the /prisma stats row has the precision " + (row == null ? "-" : Tuning.percent(row.precision())),
                row != null && row.tpTotal() == 1 && row.fpTotal() == 2 && Math.abs(row.precision() - 1.0 / 3.0) < 1e-9);
        expect.accept("votes: the signal is the word before the colon",
                FlagStats.signal("C: faccia nascosta").equals("C") && FlagStats.signal("flight: volo").equals("flight")
                        && FlagStats.signal("offset=0.3 (orizzontale)").equals("-")
                        && FlagStats.signal("molto lungo prima dei due punti: x").equals("-"));
    }

    private static void tuning(BiConsumer<String, Boolean> expect) {
        FlagStats s = new FlagStats(null);
        long now = 10_000_000_000L;
        s.load(now);
        // scaffold: 2 correct, 4 false, 3 of the false ones from signal C
        int t = 0;
        for (String[] v : new String[][]{{"V", "B: rotazione"}, {"V", "C: faccia"}, {"F", "C: faccia"},
                {"F", "C: faccia"}, {"F", "C: faccia"}, {"F", "M: piano"}}) {
            s.vote("staff" + t, "p" + t, "scaffold", v[1], v[0].equals("V"), now + t++ * 1000L);
        }
        // reach: 6 correct, 1 false (86%)
        for (int i = 0; i < 7; i++) {
            s.vote("staff", "r" + i, "reach", "3.4", i > 0, now + i * 1000L);
        }
        // fly: 3 correct, 1 false (75%)
        for (int i = 0; i < 4; i++) {
            s.vote("staff", "f" + i, "fly", "hover", i > 0, now + i * 1000L);
        }
        // killaura: 12 correct, 0 false
        for (int i = 0; i < 12; i++) {
            s.vote("staff", "k" + i, "killaura", "A: angolo", true, now + i * 1000L);
        }
        // speed: 1 vote
        s.vote("staff", "x", "speed", "veloce", false, now);
        java.util.Map<String, Double> cfg = new java.util.HashMap<>();
        cfg.put("scaffold.maxBuffer", 10.0);
        cfg.put("fly.maxBuffer", 6.0);
        cfg.put("reach.maxBuffer", 4.0);
        cfg.put("killaura.punishable", 0.0);
        List<Tuning.Advice> advice = Tuning.advise(s, (check, key) -> cfg.get(check + "." + key), 5);
        Tuning.Advice scaffold = find(advice, "scaffold");
        expect.accept("tuning: scaffold 33% -> raise maxBuffer 10 -> 15, signal C " + (scaffold == null ? "-" : scaffold.text()),
                scaffold != null && scaffold.level() == Tuning.Level.ALZA && "maxBuffer".equals(scaffold.key())
                        && scaffold.to() == 15.0 && scaffold.text().contains("segnale C fa 3 dei 4"));
        Tuning.Advice reach = find(advice, "reach");
        expect.accept("tuning: reach 86% (6/7) -> fine, no advice", reach == null);
        Tuning.Advice fly = find(advice, "fly");
        expect.accept("tuning: fly 75% but 4 votes -> too few votes, no thresholds",
                fly != null && fly.level() == Tuning.Level.POCHI_VOTI && fly.key() == null);
        Tuning.Advice aura = find(advice, "killaura");
        expect.accept("tuning: killaura 100% of 12 -> reliable, can punish",
                aura != null && aura.level() == Tuning.Level.AFFIDABILE && "punishable".equals(aura.key()) && aura.to() == 1.0);
        expect.accept("tuning: precision sorted from the worst",
                s.precision().get(0).check().equals("speed") || s.precision().get(0).check().equals("scaffold"));
        cfg.put("fly.maxBuffer", 6.0);
        s.vote("staff", "f9", "fly", "hover", true, now + 60_000L);
        Tuning.Advice fly5 = find(Tuning.advise(s, (check, key) -> cfg.get(check + "." + key), 5), "fly");
        expect.accept("tuning: fly 80% of 5 votes -> to watch, maxBuffer 6 -> 7.5",
                fly5 != null && fly5.level() == Tuning.Level.GUARDA && fly5.to() == 7.5);
    }

    private static Tuning.Advice find(List<Tuning.Advice> list, String check) {
        for (Tuning.Advice a : list) {
            if (a.check().equals(check)) {
                return a;
            }
        }
        return null;
    }

    private static void reports(BiConsumer<String, Boolean> expect) {
        List<String> rules = Arrays.asList("report", "reportplayer", "ticket:2");
        expect.accept("reports: /report Mario usa la killaura",
                Arrays.equals(Reports.parse("/report Mario usa la killaura", rules), new String[]{"report", "Mario", "usa la killaura"}));
        expect.accept("reports: command with the plugin name (/advancedreports:report)",
                Arrays.equals(Reports.parse("/AdvancedReports:Report Mario", rules), new String[]{"report", "Mario", ""}));
        expect.accept("reports: /report without a name (opens a menu) -> nothing", Reports.parse("/report", rules) == null);
        expect.accept("reports: name in the second word (ticket:2)",
                Arrays.equals(Reports.parse("/ticket report Mario fly", rules), new String[]{"ticket", "Mario", "fly"}));
        expect.accept("reports: other commands and impossible names -> nothing",
                Reports.parse("/msg Mario ciao", rules) == null && Reports.parse("/report \u00A7cMario", rules) == null);
        expect.accept("reports: Bedrock with the Floodgate prefix", Reports.validName(".Steve_Ps4")
                && !Reports.validName("a") && !Reports.validName("nome con spazi"));
        expect.accept("reports: the reason without colors or line breaks",
                Reports.cleanReason("\u00A7cusa &4kill\naura").equals("cusa 4killaura"));

        Reports.Book book = new Reports.Book();
        long now = 50_000_000L;
        UUID mario = new UUID(5, 5);
        UUID luigi = new UUID(6, 6);
        UUID anna = new UUID(7, 7);
        book.add(new Reports.Report(now, "Luigi", luigi, "Mario", mario, "fly", "/segnala"));
        expect.accept("reports: the reporter waits for the cooldown", book.cooldownLeft(luigi, now + 10_000, 60_000L) == 50_000L
                && book.cooldownLeft(anna, now, 60_000L) == 0L);
        book.add(new Reports.Report(now + 120_000, "Luigi", luigi, "Mario", mario, "ancora", "/segnala"));
        book.add(new Reports.Report(now + 130_000, "Anna", anna, "Mario", mario, "speed", "/report"));
        expect.accept("reports: 3 reports, 2 different people", book.of(mario, now + 140_000).size() == 3
                && book.distinctReporters(mario, now + 140_000) == 2);
        expect.accept("reports: replay and Discord at most every targetMinutes",
                book.actionDue(mario, now, 600_000L) && !book.actionDue(mario, now + 60_000, 600_000L)
                        && book.actionDue(mario, now + 700_000, 600_000L));
        book.markWatch(luigi, now);
        book.markWatch(luigi, now + 1000);
        expect.accept("reports: how many watches the reporter started (daily limit)",
                book.watchesBy(luigi, now + 2000) == 2 && book.watchesBy(anna, now) == 0
                        && book.watchesBy(luigi, now + 25L * 3_600_000L) == 0);
        expect.accept("reports: after 24 hours they no longer count", book.of(mario, now + 25L * 3_600_000L).isEmpty());
    }
}
