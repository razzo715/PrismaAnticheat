package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.compat.Floodgate;
import dev.prisma.ac.data.CheckGate;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.listener.PacketLimiter;
import dev.prisma.ac.listener.ZoneService;
import dev.prisma.ac.log.FlagLog;
import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.log.ReplayBuffer;
import dev.prisma.ac.log.ReplayService;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.staff.AlertFilters;
import dev.prisma.ac.staff.AlertGroups;
import dev.prisma.ac.util.Clock;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Bench for the 0.12 staff features: grouped alerts and filters, exemptions and zones,
 * flag history, statistics, replay, autoarmor check, packet
 * limiter. {@code ./gradlew bancoStaff}.
 */
public final class StaffSim {

    private static int failures;
    private static int total;
    private static final List<String> flags = new ArrayList<>();

    private static void check(String name, boolean ok, String detail) {
        total++;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-66s %s%n", ok ? "OK" : "ERROR", name, detail == null ? "" : detail);
    }

    public static void main(String[] args) throws Exception {
        PeStub.install();
        Clock.set(5_000_000L);

        alertGroups();
        alertFilters();
        gate();
        zones();
        flagLog();
        stats();
        toolText();
        replay();
        autoArmor();
        limiter();
        spear();
        pingSpoof();
        mountSpeed();
        tickEnd();
        disablerFixes();
        teleports();
        physicsShorter();
        heldValues();
        alts();
        audit();
        punishmentRecords();

        System.out.println();
        System.out.println(failures == 0 ? "All " + total + " tests passed." : failures + " tests of " + total + " FAILED.");
        if (failures > 0) {
            System.exit(1);
        }
    }

    /** 0.12.1: alt accounts, the address fingerprint (never in clear text). */
    private static void alts() throws Exception {
        System.out.println("--- alt accounts (address fingerprints)");
        java.util.function.BiConsumer<String, Boolean> ok = (name, cond) -> check(name, cond, "");
        java.net.InetAddress a = java.net.InetAddress.getByName("192.0.2.10");
        java.net.InetAddress b = java.net.InetAddress.getByName("192.0.2.11");
        java.net.InetAddress v6a = java.net.InetAddress.getByName("2001:db8::1");
        java.net.InetAddress v6b = java.net.InetAddress.getByName("2001:db8::abcd:ffff");
        java.net.InetAddress v6c = java.net.InetAddress.getByName("2001:db8:0:1::1");
        String fa = dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", a);
        ok.accept("same address, same fingerprint",
                fa.equals(dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", a)));
        ok.accept("nearby address (.11), different fingerprint",
                !fa.equals(dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", b)));
        ok.accept("IPv6: same home (/64), last 64 bits different -> same fingerprint",
                dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", v6a)
                        .equals(dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", v6b)));
        ok.accept("IPv6: other /64 network -> different fingerprint",
                !dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", v6a)
                        .equals(dev.prisma.ac.staff.AltGuard.fingerprintForTest("sale-di-prova", v6c)));
        ok.accept("other server (other salt) -> different fingerprint for the same address",
                !fa.equals(dev.prisma.ac.staff.AltGuard.fingerprintForTest("un-altro-sale", a)));
        ok.accept("the fingerprint is 16 hex characters and does not contain the address",
                fa.matches("[0-9a-f]{16}") && !fa.contains("192") && !fa.contains("168"));
    }

    // ------------------------------------------------------------------

    private static void alertGroups() {
        System.out.println("--- grouped alerts");
        UUID mario = new UUID(1, 1);
        AlertGroups g = new AlertGroups();
        int immediate = 0;
        for (int i = 0; i < 12; i++) {
            if (g.onFlag(mario, "Mario", "speed", "Movement", "info " + i, 5, 40, 1000 + i * 100L, 5000)) {
                immediate++;
            }
        }
        List<AlertGroups.Summary> s = g.flush(6000, 5000);
        check("12 flags in 1 s: 1 line at once + 1 summary x12", immediate == 1 && s.size() == 1 && s.get(0).count() == 12
                && s.get(0).lastInfo().equals("info 11"), "immediate=" + immediate + " summaries=" + s);
        List<AlertGroups.Summary> quiet = g.flush(11_500, 5000);
        boolean again = g.onFlag(mario, "Mario", "speed", "Movement", "x", 5, 40, 11_600, 5000);
        check("after a window without flags the group closes and the flag goes out at once", quiet.isEmpty() && again,
                "summaries=" + quiet.size() + " immediate=" + again);

        // 20 seconds of continuous flags, 10 per second: 200 flags
        g = new AlertGroups();
        int lines = 0;
        for (long t = 0; t < 20_000; t += 100) {
            if (g.onFlag(mario, "Mario", "fly", "Movement", "i", 5, 40, t, 5000)) {
                lines++;
            }
            if (t % 500 == 0) {
                lines += g.flush(t, 5000).size();
            }
        }
        lines += g.flush(25_000, 5000).size();
        check("200 flags in 20 s become few lines (<= 6)", lines <= 6 && lines >= 4, lines + " lines");
        check("window 0 = one line per flag", new AlertGroups().onFlag(mario, "M", "a", "b", "c", 0, 0, 0, 0)
                && new AlertGroups().onFlag(mario, "M", "a", "b", "c", 0, 0, 1, 0), null);

        // two different checks, two players: separate groups
        g = new AlertGroups();
        UUID luigi = new UUID(2, 2);
        boolean a = g.onFlag(mario, "Mario", "speed", "Movement", "", 0, 0, 0, 5000);
        boolean b = g.onFlag(mario, "Mario", "reach", "Combat", "", 0, 0, 0, 5000);
        boolean c = g.onFlag(luigi, "Luigi", "speed", "Movement", "", 0, 0, 0, 5000);
        check("separate groups per player and per check", a && b && c && g.size() == 3, null);
        g.forget(mario);
        check("who leaves: their groups close", g.size() == 1, null);
    }

    private static void alertFilters() {
        System.out.println("--- personal filters");
        UUID staff = new UUID(9, 9);
        UUID other = new UUID(8, 8);
        UUID mario = new UUID(1, 1);
        UUID luigi = new UUID(2, 2);
        AlertFilters f = new AlertFilters();
        f.mute(staff, mario, 10_000);
        check("muted: no alerts from Mario for whoever muted him", !f.wants(staff, mario, 5_000)
                && f.wants(other, mario, 5_000) && f.wants(staff, luigi, 5_000), null);
        check("the mute expires", f.wants(staff, mario, 10_001), null);
        f.focus(staff, luigi);
        check("follow Luigi: only his", f.wants(staff, luigi, 0) && !f.wants(staff, mario, 0)
                && f.wants(other, mario, 0), null);
        f.focus(staff, null);
        check("follow off: everyone again", f.wants(staff, mario, 20_000), null);
    }

    private static void gate() {
        System.out.println("--- exemptions and zones");
        CheckGate g = new CheckGate();
        long t = 100_000;
        check("no exemption: nothing stopped", !g.blocks("speed", "Movement", t), null);
        g.exempt("movement", 3000, t);
        check("category exemption: speed stopped, reach not", g.blocks("speed", "Movement", t + 100)
                && !g.blocks("reach", "Combat", t + 100), null);
        check("the exemption expires", !g.blocks("speed", "Movement", t + 3001), null);
        g.exempt("REACH", 1000, t);
        check("exemption by name (upper case included)", g.blocks("reach", "Combat", t + 10), null);
        g.exempt("*", 500, t);
        check("'*' stops everything", g.blocks("timer", "Movement", t + 10) && g.blocks("rnn", "Aim", t + 10), null);
        g.unexempt("*");
        check("unexempt('*') removes everything", !g.blocks("reach", "Combat", t + 20), null);
        g.exempt("speed", 1000, t);
        g.exempt("speed", 200, t);
        check("a shorter exemption does not shorten the long one", g.blocks("speed", "Movement", t + 500), null);

        CheckGate.graceMs = 2000;
        g = new CheckGate();
        g.setZone(Set.of("*"), "mondo minigiochi", t);
        check("zone '*': everything stopped", g.blocks("reach", "Combat", t), null);
        g.setZone(Set.of(), "", t + 1000);
        check("left: still stopped during leaveGraceMs", g.blocks("reach", "Combat", t + 2500), null);
        check("after leaveGraceMs it runs again", !g.blocks("reach", "Combat", t + 3001), null);
        g.setZone(Set.of("movement"), "regione parkour", t + 5000);
        check("category zone: movement stopped, combat not", g.blocks("fly", "Movement", t + 5000)
                && !g.blocks("reach", "Combat", t + 5000), null);

        // inside a real check: the exemption stops the flag
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName());
        PlayerData d = autoArmorPlayer(new UUID(7, 7));
        d.getGate().exempt("inventory", 60_000, Clock.millis());
        cheaterPost(d, 6);
        check("an exempted check (by category) does not flag", !flags.contains("autoarmor"), flags.toString());
    }

    private static void zones() {
        System.out.println("--- zones (worlds and regions)");
        Map<String, Set<String>> worlds = Map.of("minigiochi", Set.of("*"), "world_the_end", Set.of("elytra"));
        Map<String, Set<String>> regions = Map.of("parkour", Set.of("movement"), "spawn", Set.of("speed", "fly"));
        StringBuilder label = new StringBuilder();
        Set<String> r = ZoneService.resolve("Minigiochi", List.of(), worlds, regions, label);
        check("world without checks (case ignored)", r.equals(Set.of("*")) && label.toString().contains("minigiochi"
                .substring(1)), r + " " + label);
        label = new StringBuilder();
        r = ZoneService.resolve("world", List.of("PARKOUR", "spawn", "altro"), worlds, regions, label);
        check("overlapping regions: they add up", r.equals(Set.of("movement", "speed", "fly")), r + " " + label);
        r = ZoneService.resolve("world", List.of(), worlds, regions, new StringBuilder());
        check("outside everything: nothing stopped", r.isEmpty(), null);
    }

    private static void flagLog() throws Exception {
        System.out.println("--- flag history");
        File dir = Files.createTempDirectory("prisma-flaglog").toFile();
        Logger logger = Logger.getLogger("banco");
        FlagLog log = new FlagLog(dir, logger);
        log.configure(true, 30, 20_000);
        log.start();
        UUID mario = new UUID(11, 11);
        UUID luigi = new UUID(12, 12);
        long now = System.currentTimeMillis();
        for (int i = 0; i < 25; i++) {
            boolean reach = i < 15;
            log.record(mario, "Mario", new FlagLog.Entry(now - (25 - i) * 1000L, reach ? "reach" : "speed",
                    reach ? "Combat" : "Movement", i, 40, "world", "flag\tnumero " + i + "\n"));
        }
        log.record(luigi, "Luigi", new FlagLog.Entry(now, "fly", "Movement", 1, 20, "world", "x"));
        FlagLog.Page p = log.query(mario, null, 0, 10).get();
        check("history: 25 flags, 3 pages, newest first", p.total() == 25 && p.pages() == 3
                && p.entries().size() == 10 && p.entries().get(0).info().contains("24"),
                "total=" + p.total() + " pages=" + p.pages() + " first=" + p.entries().get(0).info());
        check("count per check (reach 15, speed 10)", p.perCheck().get("reach") == 15
                && p.perCheck().get("speed") == 10, p.perCheck().toString());
        check("tabs and newlines in the detail do not break the line", p.entries().get(0).info().equals("flag numero 24 "),
                "'" + p.entries().get(0).info() + "'");
        FlagLog.Page last = log.query(mario, null, 2, 10).get();
        check("last page: the 5 oldest", last.entries().size() == 5 && last.page() == 2, null);
        FlagLog.Page speed = log.query(mario, "speed", 0, 10).get();
        FlagLog.Page movement = log.query(mario, "movement", 0, 10).get();
        check("filter by check and by category", speed.total() == 10 && movement.total() == 10, null);
        FlagLog.Page other = log.query(luigi, null, 0, 10).get();
        check("one file per player", other.total() == 1, null);
        log.shutdown();

        // restart: names from names.txt, old lines removed
        File marioFile = new File(new File(dir, "flags"), mario + ".log");
        String old = (now - 40L * 86_400_000L) + "\treach\tCombat\t1.0\t40\tworld\tvecchissimo\n";
        Files.write(marioFile.toPath(), (old + new String(Files.readAllBytes(marioFile.toPath()))).getBytes());
        FlagLog again = new FlagLog(dir, logger);
        again.configure(true, 30, 20_000);
        again.start();
        FlagLog.Page reloaded = again.query(mario, null, 0, 50).get();
        check("after the restart: history read, lines from 40 days ago removed (keepDays 30)",
                reloaded.total() == 25, "total=" + reloaded.total());
        check("after the restart: the name leads to the UUID (offline too)", mario.equals(again.uuidOf("mario"))
                && "Mario".equals(again.nameOf(mario)), String.valueOf(again.uuidOf("mario")));
        again.shutdown();
    }

    private static void stats() throws Exception {
        System.out.println("--- check statistics");
        File fp = new File(Files.createTempDirectory("prisma-stats").toFile(), "false-positives.log");
        FlagStats s = new FlagStats(fp);
        long now = 10_000_000_000L;
        s.load(now - 2 * 3_600_000L);
        List<UUID> online = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            online.add(new UUID(100, i));
        }
        s.sampleOnline(online, now - 1000);
        for (int i = 0; i < 3; i++) {
            for (int k = 0; k < 5; k++) {
                s.onFlag("speed", "Movement", online.get(i), "troppo veloce", now - 500);
            }
        }
        s.onFlag("reach", "Combat", online.get(0), "3.4 blocchi", now - 400);
        s.onFlag("fly", "Movement", online.get(4), "vecchio", now - 2 * 3_600_000L + 60_000L);
        List<FlagStats.Row> rows = s.rows(3_600_000L, now);
        FlagStats.Row speed = rows.get(0);
        check("speed: 15 flags, 3 players of 10 online = 30%", speed.check().equals("speed") && speed.flags() == 15
                && speed.players() == 3 && speed.online() == 10 && Math.round(speed.percent()) == 30, speed.toString());
        check("a flag from 2 hours ago does not count in the last hour (but does in the 24)",
                rows.stream().noneMatch(r -> r.check().equals("fly"))
                        && s.rows(24 * 3_600_000L, now).stream().anyMatch(r -> r.check().equals("fly")), null);
        String line = s.markFalsePositive("Staffer", "Mario", "speed", s.lastInfo(online.get(0), "speed"), now);
        String twice = s.markFalsePositive("Staffer", "Mario", "speed", null, now + 1000);
        s.append(line);
        check("false positive marked only once in a minute", line != null && twice == null
                && s.rows(3_600_000L, now).get(0).fpWindow() == 1, line);
        FlagStats reloaded = new FlagStats(fp);
        reloaded.load(now + 5000);
        check("false positives stay after the restart", reloaded.falsePositives("speed") == 1, null);
    }

    /** Reasons, history and durations of the staff punishments without a platform (the Fabric mod's /pban). */
    private static void punishmentRecords() throws Exception {
        System.out.println("--- staff punishments without a platform (Fabric: /pban, /punban, /pkick)");
        check("durations: 7 = days, 1d12h, perm, invalid text", dev.prisma.ac.util.Durations.parse("7") == 7 * 86_400_000L
                && dev.prisma.ac.util.Durations.parse("1d12h") == 36 * 3_600_000L && dev.prisma.ac.util.Durations.parse("perm") == 0L
                && dev.prisma.ac.util.Durations.parse("3O d") == -1L, null);
        check("short durations for external commands: 30d, 12h, 45m, perm", dev.prisma.ac.util.Durations.shortForm(30 * 86_400_000L).equals("30d")
                && dev.prisma.ac.util.Durations.shortForm(12 * 3_600_000L).equals("12h")
                && dev.prisma.ac.util.Durations.shortForm(45 * 60_000L).equals("45m") && dev.prisma.ac.util.Durations.shortForm(0L).equals("perm"), null);
        File dir = Files.createTempDirectory("prisma-punish").toFile();
        Logger log = Logger.getLogger("prisma-punish-test");
        dev.prisma.ac.log.PunishmentRecords r = new dev.prisma.ac.log.PunishmentRecords(dir, log);
        try (java.io.InputStream defaults = StaffSim.class.getClassLoader().getResourceAsStream("punishments.yml")) {
            r.load(defaults);
        }
        dev.prisma.ac.staff.PunishReason killaura = r.reason("killaura");
        check("reasons from the jar's punishments.yml (server file missing)", killaura != null && r.reasons().size() >= 5
                && !r.message("ban-screen").isEmpty(), String.valueOf(r.reasons().size()));
        String key = r.key("Mario", null);
        check("without a UUID the history uses the name", key.equals("name-mario"), key);
        long first = r.nextDuration(key, killaura);
        r.record(key, "Mario", "Staff", "BAN", "7 giorni", "killaura", "Killaura");
        long second = r.nextDuration(key, killaura);
        check("repeat offence: the second time the next duration", r.countFor(key, "killaura") == 1 && second != first,
                first + " -> " + second);
        r.revokeLastBan(key);
        check("ban removed: no longer counts for repeat offences", r.countFor(key, "killaura") == 0
                && r.nextDuration(key, killaura) == first, null);
        UUID id = new UUID(300, 1);
        r.remember("Mario", id);
        check("on join the name's history moves to the UUID", r.knownUuid("mario").equals(id)
                && r.history(id.toString()).size() == 1 && r.history("name-mario").isEmpty(),
                String.valueOf(r.history(id.toString())));
        dev.prisma.ac.log.PunishmentRecords reloaded = new dev.prisma.ac.log.PunishmentRecords(dir, log);
        reloaded.load(null);
        check("punishment-history.yml read back from disk (UUID, revoked entry)", reloaded.history(id.toString()).size() == 1
                && reloaded.history(id.toString()).get(0).revoked() && id.equals(reloaded.knownUuid("Mario")), null);
        File broken = new File(dir, "punishment-history.yml");
        Files.writeString(broken.toPath(), "players: [ broken");
        dev.prisma.ac.log.PunishmentRecords readOnly = new dev.prisma.ac.log.PunishmentRecords(dir, log);
        readOnly.load(null);
        readOnly.record(readOnly.key("Luigi", null), "Luigi", "Staff", "KICK", "-", "custom", "test");
        check("broken punishment-history.yml: not rewritten (.broken- copy)", Files.readString(broken.toPath()).equals("players: [ broken")
                && dir.listFiles((d, n) -> n.startsWith("punishment-history.yml.broken-")).length == 1, null);
        String screen = r.banScreen("Killaura", "7 giorni", 0L, "Staff");
        check("ban screen: reason, duration, staff, expiry 'never' for permanent ones", screen.contains("Killaura")
                && screen.contains("7 giorni") && screen.contains("Staff") && !screen.contains("%"), screen);
        check("punishments.log scritto", new File(dir, "punishments.log").isFile()
                && Files.readString(new File(dir, "punishments.log").toPath()).contains("Mario | BAN 7 giorni"), null);
    }

    /** The text of /prisma logs, stats, exempt, physics: shared by the Bukkit plugin and the Fabric mod. */
    private static void toolText() {
        System.out.println("--- staff command text (Bukkit and Fabric)");
        check("stats: window 6h, 48 -> 24 h, odd text or nothing -> 1 h",
                ToolText.window("6h") == 6 * 3_600_000L && ToolText.window("48") == 24 * 3_600_000L
                        && ToolText.window("ieri") == 3_600_000L && ToolText.window(null) == 3_600_000L, null);
        FlagStats.Row red = new FlagStats.Row("speed", "Movement", 9, 3, 10, 0, 0, 0, 0);
        FlagStats.Row yellow = new FlagStats.Row("speed", "Movement", 9, 1, 10, 0, 0, 0, 0);
        FlagStats.Row voted = new FlagStats.Row("speed", "Movement", 1, 1, 100, 1, 1, 0, 0);
        FlagStats.Row green = new FlagStats.Row("speed", "Movement", 1, 1, 100, 0, 0, 0, 0);
        check("stats: red dot, yellow (half threshold or false positive), green",
                ToolText.health(red, 20.0).startsWith("&c") && ToolText.health(yellow, 20.0).startsWith("&e")
                        && ToolText.health(voted, 20.0).startsWith("&e") && ToolText.health(green, 20.0).startsWith("&a"),
                null);
        FlagStats s = new FlagStats(null);
        long now = 20_000_000_000L;
        s.load(now - 2 * 3_600_000L);
        s.onFlag("reach", "Combat", new UUID(200, 1), "3.4", now - 100);
        List<String> lines = ToolText.stats(s, 3_600_000L, now, 20.0);
        check("stats: header and one line per check", lines.size() == 2 && lines.get(1).contains("reach"),
                lines.toString());
        FlagStats fresh = new FlagStats(null);
        fresh.load(now);
        String startup = ToolText.stats(fresh, 3_600_000L, now, 20.0).get(0);
        check("stats right after startup: 'less than a minute', not 'permanent'", !startup.contains("permanent")
                && (startup.contains("meno di un minuto") || startup.contains("less than a minute")), startup);
        check("usage of /prisma fisica: <giocatore> in the Italian text", !ToolText.physicsUsage().contains("fisica <player>"),
                ToolText.physicsUsage());

        ToolText.LogsQuery q = ToolText.logsQuery(new String[]{"logs", "Mario", "speed", "3"}, 2);
        ToolText.LogsQuery all = ToolText.logsQuery(new String[]{"tutti"}, 0);
        check("logs: filter and page in any order, 'tutti' = no filter",
                "speed".equals(q.check()) && q.page() == 2 && all.check() == null && all.page() == 0, q.toString());
        Map<String, Integer> perCheck = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 10; i++) {
            perCheck.put("check" + i, 10 - i);
        }
        FlagLog.Page first = new FlagLog.Page("Mario", new UUID(11, 11), List.of(), 25, 0, 3, perCheck, 1L, 2L);
        FlagLog.Page middle = new FlagLog.Page("Mario", new UUID(11, 11), List.of(), 25, 1, 3, perCheck, 1L, 2L);
        List<ToolText.Button> nav = ToolText.logsNav(first, null);
        List<ToolText.Button> navFiltered = ToolText.logsNav(middle, "speed");
        check("logs: first page only 'next'", nav.size() == 1 && nav.get(0).command().equals("/prisma logs Mario 2"),
                nav.toString());
        check("logs: middle page with filter: previous, next, all checks", navFiltered.size() == 3
                && navFiltered.get(0).command().equals("/prisma logs Mario speed 1")
                && navFiltered.get(1).command().equals("/prisma logs Mario speed 3")
                && navFiltered.get(2).command().equals("/prisma logs Mario"), navFiltered.toString());
        List<ToolText.Button> checks = ToolText.logsChecks(first);
        check("logs: at most 8 checks clickable as a filter", checks.size() == 8
                && checks.get(0).command().equals("/prisma logs Mario check0"), String.valueOf(checks.size()));
        FlagLog.Entry longInfo = new FlagLog.Entry(1L, "reach", "Combat", 3.0, 40, "world", "x".repeat(80));
        check("logs: long detail shortened in the line, whole on mouse hover",
                ToolText.logsEntry(longInfo).endsWith("x".repeat(57) + "...")
                        && ToolText.logsEntryHover(longInfo).contains("x".repeat(80)), null);

        PlayerData d = new PlayerData(new UUID(201, 1), "Luigi");
        long t = Clock.millis();
        String ok = ToolText.exempt(d, "Luigi", "Reach", "5", t);
        check("exempt reach 5: reach stopped, speed not", d.getGate().blocks("reach", "Combat", t + 4000)
                && !d.getGate().blocks("reach", "Combat", t + 5001) && !d.getGate().blocks("speed", "Movement", t + 10)
                && ok.contains("reach"), ok);
        check("exempt without arguments: the active exemptions", ToolText.exempt(d, "Luigi", null, null, t).contains("reach &8(5 s)"),
                ToolText.exempt(d, "Luigi", null, null, t));
        String nan = ToolText.exempt(d, "Luigi", "*", "NaN", t);
        String word = ToolText.exempt(d, "Luigi", "*", "dieci", t);
        String missing = ToolText.exempt(d, "Luigi", "*", null, t);
        check("exempt: invalid (NaN, text) or missing seconds do not exempt",
                !d.getGate().blocks("speed", "Movement", t + 10) && nan.startsWith("&c") && word.startsWith("&c")
                        && missing.startsWith("&c"), nan + " | " + word);
        String capped = ToolText.exempt(d, "Luigi", "*", "1e9", t);
        check("exempt: at most one hour", d.getGate().blocks("speed", "Movement", t + 3_599_000L)
                && !d.getGate().blocks("speed", "Movement", t + 3_600_001L) && capped.contains("3600"), capped);
        ToolText.exempt(d, "Luigi", "off", null, t);
        check("exempt off: everything runs again", !d.getGate().blocks("reach", "Combat", t + 10)
                && !d.getGate().blocks("speed", "Movement", t + 10), null);
        List<String> physics = ToolText.physics(d);
        check("physics: header with the name and the engine lines", physics.size() >= 4
                && physics.get(1).contains("Luigi"), physics.toString());
        check("numbers and durations as before (4, 0.05, 1 h 30 min)", ToolText.number(4.0).equals("4")
                && ToolText.number(0.05).equals("0.05") && ToolText.duration(90 * 60_000L).contains("1")
                && ToolText.duration(90 * 60_000L).contains("30"), ToolText.duration(90 * 60_000L));
    }

    /** The staff log (staff-actions.log, /prisma audit): who did what. */
    private static void audit() throws Exception {
        System.out.println("--- staff log");
        File dir = Files.createTempDirectory("prisma-audit").toFile();
        Logger logger = Logger.getLogger("banco");
        File file = new File(dir, StaffAudit.FILE);
        java.time.format.DateTimeFormatter stamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        // before the start: a line beyond keepDays, one that cannot be read, a recent one
        String old = java.time.LocalDateTime.now().minusDays(400).format(stamp) + "\tVecchio\tban\tX\t-\t-\n";
        String recent = java.time.LocalDateTime.now().minusDays(2).format(stamp) + "\tAnna\tunban\tX\t-\t-\n";
        Files.write(file.toPath(), (old + "riga rotta\n" + recent).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        StaffAudit.log("Nessuno", null, StaffAudit.BAN, "X", ""); // no log installed: nothing happens
        StaffAudit audit = new StaffAudit(dir, logger);
        audit.configure(true, 365, true, 60.0, 10.0);
        List<String> discord = java.util.Collections.synchronizedList(new ArrayList<>());
        audit.setNotifier(discord::add);
        StaffAudit.install(audit);
        audit.start();

        UUID mario = new UUID(300, 1);
        UUID anna = new UUID(300, 2);
        StaffAudit.log("Mario", mario, StaffAudit.BAN, "Luigi", "7d: Cheating\tcon tab\na capo");
        StaffAudit.log("Mario", mario, StaffAudit.STAFF_ADD, "Anna", "");
        StaffAudit.log("CONSOLE", null, StaffAudit.BANWAVE_ADD, "Wario", "Cheating");
        StaffAudit.log("Anna", anna, StaffAudit.BANWAVE_START, "-", "1");
        StaffAudit.log("Anna", anna, StaffAudit.CONFIG, "-", "checks.reach.maxBuffer: 3 -> 4");
        StaffAudit.log("Anna", anna, StaffAudit.CONFIG, "-", "punish.ladder.kick.command: kick %player% -> op %player%");
        StaffAudit.log("Anna", anna, StaffAudit.CONFIG, "-", "external-commands.ban: ban %player% -> op %player% (punishments.yml)");
        PlayerData d = new PlayerData(new UUID(300, 3), "Toad");
        long t = Clock.millis();
        ToolText.exempt(d, "Toad", "*", "30", t, "Mario", mario);
        ToolText.exempt(d, "Toad", "reach", "5", t, "Mario", mario);
        ToolText.exempt(d, "Toad", "off", null, t, "Mario", mario);
        ToolText.exempt(d, "Toad", "*", "dieci", t, "Mario", mario); // invalid: nothing applied, nothing written
        ToolText.exempt(d, "Toad", "speed", "5", t); // without who: not written
        for (int i = 0; i < 1000; i++) {
            StaffAudit.apiExempt("JumpPads", "P" + (i % 7), i % 10 == 0 ? "*" : "movement", 1500L);
        }
        StaffAudit.apiExempt("Arena", "Toad", "*", 120_000L);

        StaffAudit.Page all = audit.query(null, 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS);
        check("log: 11 actions + 1 old one still valid, the line from 400 days ago removed",
                all.total() == 12 && all.entries().stream().noneMatch(e -> e.actor().equals("Vecchio")),
                "total=" + all.total());
        check("log: the unreadable line stays in the file (it is evidence)",
                new String(Files.readAllBytes(file.toPath())).contains("riga rotta"), null);
        check("log: newest first", all.entries().get(0).action().equals(StaffAudit.EXEMPT_API)
                && all.entries().get(0).target().equals("Toad"), all.entries().get(0).toString());
        StaffAudit.Entry ban = all.entries().stream().filter(e -> e.action().equals(StaffAudit.BAN)).findFirst()
                .orElse(null);
        check("log: tabs and newlines in the detail do not break the line, UUID of the actor",
                ban != null && ban.detail().equals("7d: Cheating con tab a capo") && mario.equals(ban.actorId()),
                String.valueOf(ban));
        check("log: exempt from a command written with check and duration, off too; invalid ones and those without an actor not",
                all.entries().stream().filter(e -> e.action().equals(StaffAudit.EXEMPT)).map(StaffAudit.Entry::detail)
                        .toList().equals(List.of("reach 5 s", "* 30 s"))
                        && all.entries().stream().filter(e -> e.action().equals(StaffAudit.EXEMPT_OFF)).count() == 1,
                all.entries().stream().filter(e -> e.action().startsWith("exempt")).map(StaffAudit.Entry::detail)
                        .toList().toString());
        int byMario = audit.query("mario", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        int byLuigi = audit.query("Luigi", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        int byAnna = audit.query("Anna", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        int banwave = audit.query("banwave", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        int exempt = audit.query("exempt", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        check("filters: actor (Mario 5), target (Luigi 1), both (Anna 6), group (banwave 2, exempt 4)",
                byMario == 5 && byLuigi == 1 && byAnna == 6 && banwave == 2 && exempt == 4,
                byMario + " " + byLuigi + " " + byAnna + " " + banwave + " " + exempt);
        StaffAudit.Page second = audit.query(null, 1, 5).get(10, java.util.concurrent.TimeUnit.SECONDS);
        check("pages: 12 lines at 5 per page = 3 pages", second.pages() == 3 && second.page() == 1
                && second.entries().size() == 5, second.pages() + " " + second.entries().size());
        int fromApi = audit.query("JumpPads", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        check("API: 1000 short exemptions do not make 1000 lines (only the summary, later)", fromApi == 0,
                String.valueOf(fromApi));
        check("Discord: only appointment, ladder command, external commands, * exemption from a command and from the API",
                discord.size() == 5, discord.toString());
        audit.shutdown();

        StaffAudit again = new StaffAudit(dir, logger);
        again.configure(true, 365, true, 60.0, 10.0);
        StaffAudit.install(again);
        again.start();
        StaffAudit.Page api = again.query("jumppads", 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS);
        check("API: at shutdown one summary per plugin (1000 exemptions, 7 players)", api.total() == 1
                && api.entries().get(0).detail().startsWith("1000 ") && api.entries().get(0).detail().contains(" 7 "),
                api.total() == 0 ? "-" : api.entries().get(0).detail());
        again.configure(false, 365, true, 60.0, 10.0);
        StaffAudit.log("Mario", mario, StaffAudit.RELOAD, "-", "");
        again.configure(true, 365, true, 60.0, 10.0);
        int total = again.query(null, 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        check("log off (audit.enabled false): no lines", total == 13, String.valueOf(total));
        again.shutdown();
        StaffAudit.install(null);

        check("config values: webhook hidden, long text shortened",
                !StaffAudit.shown("discord.webhook", "https://example.invalid/x").contains("example")
                        && StaffAudit.shown("punish.ladder.a.command", "x".repeat(80)).length() == 60, null);
        StaffAudit.Entry appoint = new StaffAudit.Entry(0L, "Mario", mario, StaffAudit.STAFF_ADD, "Anna", "");
        StaffAudit.Entry tune = new StaffAudit.Entry(0L, "Anna", anna, StaffAudit.CONFIG, "-", "checks.reach.maxBuffer: 3 -> 4");
        check("chat line: risky actions in red", StaffAudit.line(appoint).contains("&c")
                && !StaffAudit.line(tune).contains("&c"), StaffAudit.line(appoint));
        StaffAudit.Query q = StaffAudit.parseQuery(new String[]{"audit", "Mario", "2"}, 1);
        StaffAudit.Query none = StaffAudit.parseQuery(new String[]{"audit", "*"}, 1);
        check("/prisma audit Mario 2: filter and page; * = everything", "Mario".equals(q.filter()) && q.page() == 1
                && none.filter() == null && none.page() == 0, q.toString());
    }

    private static void replay() throws Exception {
        System.out.println("--- replay");
        ReplayBuffer b = new ReplayBuffer(40);
        long t = 1_000_000;
        for (int i = 0; i < 100; i++) {
            if (i % 5 == 0) {
                b.swing();
                b.swing();
                b.attack();
            }
            b.tick(t + i * 50L, i * 0.2, 64, 0, i, 0, ReplayBuffer.GROUND, i % 2 == 0 ? 0.001f : Float.NaN, i);
        }
        b.event(t + 4900, "FLAG", "Combat reach: 3.41 blocchi");
        b.event(t + 4000, "VELOCITY", "0.1 0.4 0.1");
        ReplayBuffer.Snapshot snap = b.snapshot(t + 5000, 60_000);
        check("ring: the last 40 stay, in order", snap.rows().size() == 40
                && snap.rows().get(0).clientTick() == 60 && snap.rows().get(39).clientTick() == 99, null);
        int swings = snap.rows().stream().mapToInt(ReplayBuffer.Row::swings).sum();
        int attacks = snap.rows().stream().mapToInt(ReplayBuffer.Row::attacks).sum();
        check("clicks and hits end up in the line of their tick", swings == 16 && attacks == 8,
                swings + " clicks, " + attacks + " hits");
        ReplayBuffer.Snapshot window = b.snapshot(t + 5000, 1000);
        check("the window cuts the old lines", window.rows().size() == 20, window.rows().size() + " lines");
        ReplayService.Meta meta = new ReplayService.Meta("Mario", new UUID(1, 1), "Killaura (30d)", "Staffer",
                System.currentTimeMillis(), "fabric", 774, 45, 19.9);
        String text = ReplayService.render(snap, meta);
        check("file: header, flags, events and ticks", text.contains("# giocatore: Mario")
                && text.contains("Combat reach: 3.41 blocchi") && text.contains("-100,FLAG,")
                && text.split("\n").length > 40, null);
        check("file: max CPS in the summary", text.contains("CPS max 8"), text.lines()
                .filter(l -> l.startsWith("# durata")).findFirst().orElse(""));
        File out = new File(Files.createTempDirectory("prisma-replay").toFile(), "replay/Mario_1.txt");
        ReplayService.write(snap, meta, out);
        check("file written to disk", out.exists() && out.length() > 1000, out.length() + " bytes");
        File folder = out.getParentFile().getParentFile();
        Files.write(new File(out.getParentFile(), "Mario_20260925-101010.txt").toPath(), new byte[]{1});
        Files.write(new File(out.getParentFile(), "Mario_x_20260925-101011.txt").toPath(), new byte[]{1});
        List<File> list = new ReplayService(null, folder).list("mario");
        check("replay list: only the files of that name (not Mario_x's)", list.size() == 1
                && list.get(0).getName().equals("Mario_20260925-101010.txt"), list.toString());
    }

    // ------------------------------------------------------------------
    // AutoArmor
    // ------------------------------------------------------------------

    private static PlayerData autoArmorPlayer(UUID uuid) {
        PlayerData d = new PlayerData(uuid, "armor");
        d.setEntityId(10);
        d.handleRotation(new Vec2f(0, 0));
        d.onTickEnd();
        return d;
    }

    private static float yaw;

    /** One tick: [click before] -> movement (with rotation) -> [click after] -> tick end. */
    private static void tick(PlayerData d, boolean rotate, int clickBefore, int clickAfter, double moveX) {
        Clock.set(Clock.millis() + 50);
        if (clickBefore > 0) {
            d.getAutoArmorCheck().onWindowClick(0, clickBefore);
        }
        d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
        if (moveX != 0.0) {
            d.handleMovement(64, moveX, 0, true);
        }
        if (rotate) {
            yaw += 3.7f;
            d.handleRotation(new Vec2f(yaw, 5));
        }
        if (clickAfter > 0) {
            d.getAutoArmorCheck().onWindowClick(0, clickAfter);
        }
        d.onTickEnd();
    }

    /** Autoarmor "post": in the tick, after the movement. */
    private static void cheaterPost(PlayerData d, int sets) {
        for (int k = 0; k < sets; k++) {
            for (int slot = 5; slot <= 8; slot++) {
                tick(d, true, 0, slot, 0);
            }
            for (int i = 0; i < 40; i++) {
                tick(d, true, 0, 0, 0);
            }
        }
    }

    private static int armorFlags(Runnable scenario) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        scenario.run();
        return (int) flags.stream().filter(f -> f.startsWith("autoarmor")).count();
    }

    private static void autoArmor() {
        System.out.println("--- autoarmor");
        // A: start of tick (like Meteor/Wurst): click, then movement with the view turning
        int a = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 1));
            for (int k = 0; k < 3; k++) {
                for (int i = 0; i < 10; i++) {
                    tick(d, true, 0, 0, 0);
                }
                for (int slot = 5; slot <= 8; slot++) {
                    tick(d, true, slot, 0, 0);
                }
            }
        });
        check("A: autoarmor at tick start while aiming", a > 0, a + " flag");

        int p = armorFlags(() -> cheaterPost(autoArmorPlayer(new UUID(20, 2)), 3));
        check("P: autoarmor after the movement, inside the tick", p > 0, p + " flag");

        // B: walks with the forward key held and equips without turning the view
        int keys = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 3));
            MovementContext c = d.getContext();
            c.inputKnown = true;
            c.inputForward = 1f;
            d.getAutoArmorCheck().onInput(1f, 0f, false);
            double x = 0;
            for (int i = 0; i < 5; i++) {
                tick(d, false, 0, 0, x += 0.25);
            }
            for (int k = 0; k < 3; k++) {
                for (int slot = 5; slot <= 8; slot++) {
                    tick(d, false, slot, 0, x += 0.25);
                }
            }
        });
        check("B: autoarmor while walking with keys held", keys > 0, keys + " flag");

        // human: walks and aims, opens the inventory (keys released, view still),
        // equips one piece by hand every 2-4 ticks, closes and resumes aiming
        int human = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 4));
            MovementContext c = d.getContext();
            java.util.Random rnd = new java.util.Random(4);
            double x = 0;
            for (int round = 0; round < 30; round++) {
                c.inputKnown = true;
                c.inputForward = 1f;
                d.getAutoArmorCheck().onInput(1f, 0f, false);
                for (int i = 0; i < 20; i++) {
                    tick(d, true, 0, 0, x += 0.25);
                }
                // the tick in which it opens: the rotation accumulated before, then "no keys"
                c.inputForward = 0f;
                d.getAutoArmorCheck().onInput(0f, 0f, false);
                tick(d, true, 0, 0, x += 0.1);
                // screen open: no rotations; the clicks arrive between ticks
                for (int slot = 5; slot <= 8; slot++) {
                    int gap = 2 + rnd.nextInt(3);
                    for (int g = 0; g < gap; g++) {
                        tick(d, false, 0, 0, 0);
                    }
                    tick(d, false, slot, 0, 0);
                }
                tick(d, false, 0, 0, 0);
            }
        });
        check("human: opens the inventory and equips by hand (30 times)", human == 0, human + " flag");

        // very fast human: the piece is right under the cursor when it opens
        int fast = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 5));
            for (int round = 0; round < 30; round++) {
                for (int i = 0; i < 10; i++) {
                    tick(d, true, 0, 0, 0);
                }
                tick(d, false, 6, 0, 0); // click immediately, screen open: no rotation in this tick
                tick(d, true, 0, 0, 0);  // closed: aiming again
            }
        });
        check("human: click in the first instant after opening (30 times)", fast == 0, fast + " flag");

        // Mouse Tweaks: shift + drag over the four pieces in the same tick, with the screen open
        int tweaks = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 6));
            for (int round = 0; round < 20; round++) {
                for (int i = 0; i < 10; i++) {
                    tick(d, true, 0, 0, 0);
                }
                tick(d, false, 0, 0, 0);
                tick(d, false, 0, 0, 0);
                Clock.set(Clock.millis() + 50);
                for (int slot = 5; slot <= 8; slot++) {
                    d.getAutoArmorCheck().onWindowClick(0, slot);
                }
                d.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                d.onTickEnd();
                tick(d, false, 0, 0, 0);
            }
        });
        check("human with Mouse Tweaks: 4 pieces in the same tick", tweaks == 0, tweaks + " flag");

        // teleport: the client replies with a position outside the tick
        int tp = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 7));
            for (int round = 0; round < 10; round++) {
                d.setLastTeleport(Clock.millis());
                tick(d, true, 0, 7, 0);
            }
        });
        check("teleport: click after the reply position does not count", tp == 0, tp + " flag");

        int bedrock = armorFlags(() -> cheaterPost(autoArmorPlayer(new UUID(0L, 55L)), 3));
        check("Bedrock (Floodgate) excluded", bedrock == 0, bedrock + " flag");

        int other = armorFlags(() -> {
            PlayerData d = autoArmorPlayer(new UUID(20, 8));
            for (int i = 0; i < 100; i++) {
                d.getAutoArmorCheck().onWindowClick(0, -1); // click that equips nothing
                d.getAutoArmorCheck().onWindowClick(3, 6);  // a container, not the inventory
                tick(d, true, 0, 0, 0);
            }
        });
        check("clicks that equip nothing: ignored", other == 0, other + " flag");
    }

    // ------------------------------------------------------------------
    // Packet limiter
    // ------------------------------------------------------------------

    private static void limiter() {
        System.out.println("--- packet limiter");
        PacketLimiter.Limits limits = new PacketLimiter.Limits();
        StringBuilder why = new StringBuilder();

        // honest: 40 packets per second for 60 s, with a network stall of
        // 7 seconds after which everything arrives at once (280 packets in an instant)
        PacketLimiter.State honest = new PacketLimiter.State();
        boolean bad = false;
        long t = 0;
        for (int s = 0; s < 60 && !bad; s++) {
            int count = s == 20 ? 280 : (s > 12 && s < 20 ? 0 : 40);
            for (int i = 0; i < count; i++) {
                bad |= PacketLimiter.judge(honest, null, 0, s * 1000L + i, limits, why) != PacketLimiter.Verdict.PASS;
            }
        }
        check("honest with lag that bunches packets: never blocked", !bad, why.toString());

        // Mouse Tweaks: 60 clicks in one second, then normal
        PacketLimiter.State tweaks = new PacketLimiter.State();
        bad = false;
        for (int i = 0; i < 60; i++) {
            bad |= PacketLimiter.judge(tweaks, "click", 0, 10_000 + i * 15L, limits, why) != PacketLimiter.Verdict.PASS;
        }
        check("60 clicks in one second (Mouse Tweaks): pass", !bad, null);

        // flood of arbitrary packets
        PacketLimiter.State flood = new PacketLimiter.State();
        PacketLimiter.Verdict v = PacketLimiter.Verdict.PASS;
        int sent = 0;
        while (v == PacketLimiter.Verdict.PASS && sent < 100_000) {
            v = PacketLimiter.judge(flood, null, 0, 50_000 + sent / 10, limits, why);
            sent++;
        }
        check("flood (10000/s): kicked within 3600 packets", v == PacketLimiter.Verdict.KICK && sent <= 3600,
                sent + " packets");
        check("after the kick everything that arrives is dropped",
                PacketLimiter.judge(flood, null, 0, 60_000, limits, new StringBuilder()) == PacketLimiter.Verdict.BLOCK,
                null);

        // 150 clicks in one second: those over 100 are dropped, no kick
        PacketLimiter.State clicks = new PacketLimiter.State();
        int blocked = 0;
        boolean kicked = false;
        for (int i = 0; i < 150; i++) {
            PacketLimiter.Verdict r = PacketLimiter.judge(clicks, "click", 0, 70_000 + i * 6L, limits, new StringBuilder());
            blocked += r == PacketLimiter.Verdict.BLOCK ? 1 : 0;
            kicked |= r == PacketLimiter.Verdict.KICK;
        }
        check("150 clicks in one second: 50 dropped, no kick", blocked == 50 && !kicked, blocked + " dropped");

        // click crash: 1000 in one second
        PacketLimiter.State crash = new PacketLimiter.State();
        v = PacketLimiter.Verdict.PASS;
        int n = 0;
        while (v != PacketLimiter.Verdict.KICK && n < 1000) {
            v = PacketLimiter.judge(crash, "click", 0, 80_000 + n, limits, why);
            n++;
        }
        check("click crash (1000/s): kicked at 401", v == PacketLimiter.Verdict.KICK && n == 401, n + " clicks");

        // 0.12.1: command suggestions. Arrow key held down in the chat history (30 per second for 3 s)
        // while typing fast (another 15 per second): never dropped. The Tab exploit (1000 per second): kicked.
        PacketLimiter.State chat = new PacketLimiter.State();
        boolean lost = false;
        for (int s = 0; s < 3; s++) {
            for (int i = 0; i < 45; i++) {
                lost |= PacketLimiter.judge(chat, "tab", 0, 120_000 + s * 1000L + i * 22L, limits, new StringBuilder())
                        != PacketLimiter.Verdict.PASS;
            }
        }
        check("chat scrolled with the arrows and commands typed fast (45 suggestions per second): never dropped", !lost, null);
        PacketLimiter.State tabCrash = new PacketLimiter.State();
        v = PacketLimiter.Verdict.PASS;
        n = 0;
        while (v != PacketLimiter.Verdict.KICK && n < 1000) {
            v = PacketLimiter.judge(tabCrash, "tab", 0, 130_000 + n, limits, why);
            n++;
        }
        check("Tab exploit (1000/s): kicked at 241", v == PacketLimiter.Verdict.KICK && n == 241, n + " requests");

        // books: 4 per second go through, the fifth does not
        PacketLimiter.State books = new PacketLimiter.State();
        int passed = 0;
        for (int i = 0; i < 5; i++) {
            passed += PacketLimiter.judge(books, "book", 0, 90_000 + i * 100L, limits, new StringBuilder())
                    == PacketLimiter.Verdict.PASS ? 1 : 0;
        }
        check("books: 4 per second, the fifth is dropped", passed == 4, passed + " passed");

        PacketLimiter.State creative = new PacketLimiter.State();
        StringBuilder big = new StringBuilder();
        check("2 MB creative item: dropped",
                PacketLimiter.judge(creative, "creative", 2_000_000, 95_000, limits, big) == PacketLimiter.Verdict.BLOCK
                        && PacketLimiter.judge(creative, "creative", 3_000, 95_001, limits, new StringBuilder())
                        == PacketLimiter.Verdict.PASS, big.toString());

        PacketLimiter.Limits soft = new PacketLimiter.Limits();
        soft.kick = false;
        PacketLimiter.State noKick = new PacketLimiter.State();
        boolean everKick = false;
        boolean reported = false;
        for (int i = 0; i < 5000; i++) {
            PacketLimiter.Verdict r = PacketLimiter.judge(noKick, i % 2 == 0 ? "click" : null, 0, 100_000 + i / 10,
                    soft, new StringBuilder());
            everKick |= r == PacketLimiter.Verdict.KICK;
            reported |= r == PacketLimiter.Verdict.REPORT;
        }
        check("kick: 0 = never kicked, only reported and dropped", !everKick && reported, null);
        check("recognized kinds", "click".equals(PacketLimiter.kindOf(
                com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Client.CLICK_WINDOW))
                && PacketLimiter.kindOf(com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Client
                .PLAYER_POSITION) == null, null);
    }

    // ------------------------------------------------------------------
    // Spear: reach A with the item's range
    // ------------------------------------------------------------------

    private static int reachFlags(double itemReach, double margin, double distance, int hits) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        PlayerData d = new PlayerData(new UUID(30, (long) (distance * 1000) + (long) (itemReach * 10)), "lancia");
        d.getContext().itemReach = itemReach;
        d.getContext().itemReachMargin = margin;
        for (int i = 0; i < hits; i++) {
            d.getReachCheck().onAttackContext(new dev.prisma.ac.data.AttackInfo(distance, distance, true, 50));
        }
        return (int) flags.stream().filter(f -> f.startsWith("reach")).count();
    }

    private static void spear() {
        System.out.println("--- spear (reach)");
        check("sword: hits at 4.3 blocks (from the center) caught by reach A", reachFlags(0, 0, 4.3, 12) > 0, null);
        check("spear: honest hits at 4.3 and 4.9 from the center not flagged",
                reachFlags(4.5, 0.125, 4.3, 12) == 0 && reachFlags(4.5, 0.125, 4.9, 12) == 0, null);
        check("spear: reach at 5.6 blocks caught anyway (before, with the spear in hand it was not judged)",
                reachFlags(4.5, 0.125, 5.6, 12) > 0, null);
        check("item with range 3 (datapack): like a sword", reachFlags(3.0, 0.0, 4.3, 12) > 0, null);
    }

    // ------------------------------------------------------------------
    // Ping spoof
    // ------------------------------------------------------------------

    /**
     * A keepalive: it is sent, the transaction right behind it, then the replies.
     * {@code kaDelay}/{@code pongDelay}: ms from sending to arrival of the two replies.
     */
    private static void keepAlive(PlayerData d, long id, long kaDelay, long pongDelay) {
        dev.prisma.ac.data.TransactionTracker tx = d.getTransactions();
        tx.simulateForTest(true); // transactions work
        long t0 = Clock.millis();
        int marker = tx.createMarkerForTest();
        tx.onPingSent(marker);
        d.getPingSpoofCheck().onKeepAliveSent(id, t0, marker);
        if (kaDelay <= pongDelay) {
            Clock.set(t0 + kaDelay);
            d.getPingSpoofCheck().onKeepAliveResponse(id, Clock.millis());
            Clock.set(t0 + pongDelay);
            tx.onPong(marker);
        } else {
            Clock.set(t0 + pongDelay);
            tx.onPong(marker);
            Clock.set(t0 + kaDelay);
            d.getPingSpoofCheck().onKeepAliveResponse(id, Clock.millis());
        }
        Clock.set(t0 + 15_000L); // the next keepalive in 15 s
    }

    private static int spoofFlags(UUID uuid, java.util.function.LongFunction<long[]> delays, int count) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        PlayerData d = new PlayerData(uuid, "ping");
        for (int i = 0; i < count; i++) {
            long[] ka = delays.apply(i);
            keepAlive(d, 1000 + i, ka[0], ka[1]);
        }
        lastPingData = d;
        return (int) flags.stream().filter(f -> f.startsWith("pingspoof")).count();
    }

    private static PlayerData lastPingData;

    private static void pingSpoof() {
        System.out.println("--- ping spoof");
        java.util.Random rnd = new java.util.Random(11);
        // honest: the keepalive always arrives first (network thread); the transaction
        // after the tick flush (0-50 ms) and the client frame (1-60 ms, low FPS)
        int honest = spoofFlags(new UUID(31, 1), i -> {
            long rtt = 20 + rnd.nextInt(280);
            return new long[]{rtt, rtt + rnd.nextInt(50) + 1 + rnd.nextInt(60)};
        }, 200);
        check("honest (ping 20-300 ms, low FPS): 200 keepalives, 0 flag", honest == 0, honest + " flag");
        // window dragged: the keepalive goes out in the same frame as the transaction, right after it
        int frozen = spoofFlags(new UUID(31, 2), i -> {
            long rtt = 60 + rnd.nextInt(40);
            return i % 2 == 0 ? new long[]{rtt + 2000, rtt + 2000 - 1} : new long[]{rtt, rtt + 20};
        }, 100);
        check("window frozen for half of the keepalives: 0 flag", frozen == 0, frozen + " flag");
        int spoof = spoofFlags(new UUID(31, 3), i -> new long[]{80 + 300, 80 + 20}, 10);
        check("ping spoof +300 ms: caught (three keepalives)", spoof > 0, spoof + " flag");
        check("ping spoof: the checks use the real ping (100 instead of 380)",
                lastPingData.getPingSpoofCheck().correctedPing(380) == 100,
                String.valueOf(lastPingData.getPingSpoofCheck().correctedPing(380)));
        int small = spoofFlags(new UUID(31, 4), i -> new long[]{80 + 60, 80 + 20}, 10);
        check("ping spoof +60 ms: under the threshold (not caught, little advantage)", small == 0, small + " flag");
        int bedrock = spoofFlags(new UUID(0L, 31L), i -> new long[]{80 + 300, 80 + 20}, 10);
        check("Bedrock excluded", bedrock == 0, bedrock + " flag");
    }

    // ------------------------------------------------------------------
    // Mount speed
    // ------------------------------------------------------------------

    /**
     * A ridden horse, vanilla physics: on the ground it accelerates by
     * speed*0.216/friction^3 and keeps friction*0.91; in the air 0.1*speed and 0.91;
     * the jump adds 0.4 forward. {@code cheat} = movement
     * multiplier (EntitySpeed), {@code fixed} = fixed blocks/tick (0 = no).
     */
    private static int ride(double speed, double friction, int jumpEvery, double cheat, double fixed, int seconds,
                            boolean bunching, long seed) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        PlayerData d = new PlayerData(new UUID(40, seed), "cavallo");
        MovementContext c = d.getContext();
        c.vehicleId = 77;
        c.vehicleControl = MovementContext.CONTROL_YES;
        c.vehicleMountedAt = Clock.millis() - 10_000L;
        d.setInVehicle(true);
        d.onTickEnd();
        dev.prisma.ac.check.movement.MountSpeedCheck check = d.getMountSpeedCheck();
        Horse horse = new Horse(speed, friction, jumpEvery, new java.util.Random(seed));
        boolean ice = friction > 0.9;
        double x = 0.0;
        for (int t = 0; t < seconds * 20; t++) {
            Clock.set(Clock.millis() + 50);
            check.sample(77, true, false, speed, ice, false, Clock.millis());
            double moved = horse.step(t, check);
            double step = fixed > 0.0 ? fixed : moved * cheat;
            if (bunching && horse.rnd.nextInt(6) == 0 && t + 1 < seconds * 20) {
                // two ticks in a single packet (lag): the second step goes into the first
                d.onTickEnd();
                t++;
                Clock.set(Clock.millis() + 50);
                moved = horse.step(t, check);
                step += fixed > 0.0 ? fixed : moved * cheat;
            }
            x += step;
            check.onVehicleMove(x, 0.0);
            d.onTickEnd();
        }
        lastWorstRatio = check.getWorstRatio();
        return (int) flags.stream().filter(f -> f.startsWith("mountspeed")).count();
    }

    /** The physics of one tick of the ridden horse (forward, key held). */
    private static final class Horse {
        final double speed;
        final double friction;
        final int jumpEvery;
        final java.util.Random rnd;
        double v;
        int air;

        Horse(double speed, double friction, int jumpEvery, java.util.Random rnd) {
            this.speed = speed;
            this.friction = friction;
            this.jumpEvery = jumpEvery;
            this.rnd = rnd;
        }

        /** The horizontal movement of this tick. */
        double step(int t, dev.prisma.ac.check.movement.MountSpeedCheck check) {
            double a;
            double keep;
            if (air > 0) {
                a = 0.1 * speed;
                keep = 0.91;
                air--;
            } else {
                a = speed * 0.21600002 / (friction * friction * friction);
                keep = friction * 0.91;
                if (jumpEvery > 0 && t % jumpEvery == 0) {
                    v += 0.4;
                    air = 12 + rnd.nextInt(5);
                    check.onMountJump(Clock.millis());
                }
            }
            double moved = v + a;
            v = moved * keep;
            return moved;
        }
    }

    /** The worst average/limit ratio of the last run (1.0 = at the limit). */
    private static double lastWorstRatio;

    // ------------------------------------------------------------------
    // badpackets tickEnd: 1.21.2+ client without tick end
    // ------------------------------------------------------------------

    /**
     * {@code moves} movements; the first tick end after {@code tickEndAfter}
     * movements (-1 = never). Returns the badpackets tickEnd flags.
     */
    private static int tickEndFlags(UUID uuid, int protocol, int moves, int tickEndAfter) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        PlayerData d = new PlayerData(uuid, "tick");
        d.setClientProtocol(protocol);
        for (int i = 0; i < moves; i++) {
            if (i == tickEndAfter) {
                d.onTickEnd();
            }
            d.countMovePacket();
            if (tickEndAfter >= 0 && i > tickEndAfter) {
                d.onTickEnd(); // from here on every tick
            }
        }
        return (int) flags.stream().filter(f -> f.startsWith("badpackets: tickEnd")).count();
    }

    private static void tickEnd() {
        System.out.println("--- badpackets tickEnd (tick end never arrived)");
        int modern = PlayerData.PROTOCOL_1_21_2 + 6; // 1.21.11
        check("1.21.2+ that never sends the tick end: flagged at 200 movements",
                tickEndFlags(new UUID(50, 1), modern, 250, -1) == 1, null);
        check("1.21.2+ that sends it from the first tick: nothing",
                tickEndFlags(new UUID(50, 2), modern, 3000, 0) == 0, null);
        check("first tick end after 150 movements (slow join): nothing",
                tickEndFlags(new UUID(50, 3), modern, 3000, 150) == 0, null);
        check("1.8 client via ViaVersion that does not send it: excluded",
                tickEndFlags(new UUID(50, 4), 47, 3000, -1) == 0, null);
        check("1.21.1 client via ViaVersion that does not send it: excluded",
                tickEndFlags(new UUID(50, 5), PlayerData.PROTOCOL_1_21_2 - 1, 3000, -1) == 0, null);
        check("version still unknown: not judged",
                tickEndFlags(new UUID(50, 6), -1, 3000, -1) == 0, null);
        check("Bedrock (Floodgate) 1.21.11: excluded",
                tickEndFlags(new UUID(0L, 50L), modern, 3000, -1) == 0, null);
        check("keeps not sending it: again after another 2400 movements (2 flags at 2600)",
                tickEndFlags(new UUID(50, 7), modern, 2600, -1) == 2, null);
    }

    // ------------------------------------------------------------------
    // 0.12.1: "disabler" fixes (ways to turn off the checks)
    // ------------------------------------------------------------------

    private static long countFlags(String prefix) {
        return flags.stream().filter(f -> f.startsWith(prefix)).count();
    }

    private static void disablerFixes() {
        System.out.println("--- Bedrock decided by Floodgate (bedrock.mode)");
        Floodgate.Mode auto = Floodgate.Mode.AUTO;
        check("normal UUID: never Bedrock", !Floodgate.decide(false, Boolean.TRUE, auto, true), null);
        check("Bedrock UUID that Floodgate knows: Bedrock", Floodgate.decide(true, Boolean.TRUE, auto, false), null);
        check("Bedrock UUID that Floodgate does NOT know: not Bedrock (fake)",
                !Floodgate.decide(true, Boolean.FALSE, auto, true), null);
        check("without Floodgate, behind a proxy (Floodgate on the proxy): Bedrock",
                Floodgate.decide(true, null, auto, true), null);
        check("without Floodgate and without a proxy: no real Bedrock can have it",
                !Floodgate.decide(true, null, auto, false), null);
        check("mode floodgate without Floodgate: nobody", !Floodgate.decide(true, null, Floodgate.Mode.FLOODGATE, true), null);
        check("mode uuid: as before (the UUID is enough)", Floodgate.decide(true, Boolean.FALSE, Floodgate.Mode.UUID, false), null);
        int modern = PlayerData.PROTOCOL_1_21_2 + 6;
        try {
            org.bukkit.configuration.file.YamlConfiguration cfg = new org.bukkit.configuration.file.YamlConfiguration();
            cfg.set("bedrock.mode", "auto");
            Floodgate.load(new dev.prisma.ac.compat.BukkitConfigView(cfg), dev.prisma.ac.compat.BukkitProxy.behindProxy());
            check("config auto (bench: no Floodgate, no proxy): UUID 0 is not Bedrock",
                    !new PlayerData(new UUID(0L, 60L), "finto").isBedrockClient(), null);
            check("...and the fake Bedrock that does not send the tick end is flagged",
                    tickEndFlags(new UUID(0L, 61L), modern, 250, -1) == 1, null);
        } finally {
            org.bukkit.configuration.file.YamlConfiguration cfg = new org.bukkit.configuration.file.YamlConfiguration();
            cfg.set("bedrock.mode", "uuid");
            Floodgate.load(new dev.prisma.ac.compat.BukkitConfigView(cfg), dev.prisma.ac.compat.BukkitProxy.behindProxy());
        }
        check("mode uuid restored: UUID 0 is Bedrock (the other tests of the bench)",
                new PlayerData(new UUID(0L, 62L), "bedrock").isBedrockClient(), null);

        System.out.println("--- damage: only damage with knockback stops the checks for 1.5 s");
        long t0 = Clock.millis();
        PlayerData dmg = new PlayerData(new UUID(51, 1), "danno");
        dmg.setTransactionPing(50);
        dmg.getTransactions().simulateForTest(true); // answers PINGs: the ping is known
        dmg.setLastSoftDamage(Clock.millis());
        Clock.set(t0 + 300);
        check("poison/fire: short pause (2 pings + 300 ms) still open at 300 ms", dmg.recentlyDamaged(), null);
        Clock.set(t0 + 500);
        check("poison/fire: pause closed at 500 ms (before 1.5 s, always open with poison)", !dmg.recentlyDamaged(), null);
        dmg.setLastDamage(Clock.millis());
        Clock.set(t0 + 1800);
        check("hit with knockback: full pause still open at 1.3 s", dmg.recentlyDamaged(), null);
        PlayerData mute = new PlayerData(new UUID(51, 3), "senza ping");
        mute.setLastSoftDamage(Clock.millis());
        Clock.set(Clock.millis() + 1000);
        check("without PING replies (unknown ping): full pause for poison too", mute.recentlyDamaged(), null);
        check("small velocity right after damage without knockback: short pause",
                PlayerData.isSoftDamagePush(50L, 5000L, 0.0, -0.0784, 0.0), null);
        check("real knockback (hit just before): full pause",
                !PlayerData.isSoftDamagePush(50L, 50L, 0.4, 0.36, 0.0), null);
        check("jump pad while burning: full pause", !PlayerData.isSoftDamagePush(50L, 5000L, 1.5, 1.0, 0.0), null);
        PlayerData push = new PlayerData(new UUID(51, 2), "spinta");
        push.setTransactionPing(50);
        Clock.set(t0 + 10_000);
        push.getTransactions().simulateForTest(true);
        push.setLastSoftDamage(Clock.millis());
        Clock.set(t0 + 10_050);
        push.handleServerVelocity(0.0, -0.0784, 0.0);
        Clock.set(t0 + 10_600);
        check("the velocity sent back by poison does not keep speed off for 1.5 s", !push.recentlyPushed(), null);
        push.handleServerVelocity(0.4, 0.36, 0.2);
        Clock.set(t0 + 11_600);
        check("a real push does (1 s later it is still open)", push.recentlyPushed(), null);

        System.out.println("--- spear: STAB only with the spear, velocity silent only after a Lunge");
        long now = Clock.millis();
        check("STAB without a spear: does not count", !PlayerData.acceptStab(false, 0L, now, false), null);
        check("STAB with the spear: counts", PlayerData.acceptStab(true, now, now, false), null);
        check("second STAB in the same movement: does not count", !PlayerData.acceptStab(true, now, now, true), null);
        check("spear seen 300 ms ago (slot change): counts", PlayerData.acceptStab(false, now - 300, now, false), null);
        check("spear seen 800 ms ago: does not count", !PlayerData.acceptStab(false, now - 800, now, false), null);
        PlayerData sp = new PlayerData(new UUID(52, 1), "lancia");
        for (int i = 0; i < 5; i++) {
            sp.onDigPacket("STAB");
        }
        check("burst of STAB without a spear: no slowdown allowed", sp.getAttackSlowCount() == 0,
                sp.getAttackSlowCount() + "");
        check("...and velocity does not turn off", !sp.lungedRecently(1000L), null);
        sp.getContext().heldSpear = true;
        sp.getContext().spearSeenAt = Clock.millis();
        sp.getContext().heldSpearLunge = false;
        sp.onDigPacket("STAB");
        check("spear without Lunge in hand + STAB: velocity does not turn off", !sp.lungedRecently(1000L), null);
        sp.onLegacyTick(); // new movement
        sp.getContext().heldSpearLunge = true;
        sp.onDigPacket("STAB");
        check("spear with Lunge + STAB: velocity silent", sp.lungedRecently(1000L), null);
        Clock.set(Clock.millis() + 1200);
        check("1.2 s after the Lunge: velocity restarts", !sp.lungedRecently(1000L), null);

        System.out.println("--- skipped PINGs (pongSkip)");
        dev.prisma.ac.data.TransactionTracker tx = new dev.prisma.ac.data.TransactionTracker();
        int a = tx.createForTest();
        int b = tx.createForTest();
        int c = tx.createForTest();
        tx.onPingSent(a);
        tx.onPingSent(b);
        tx.onPingSent(c);
        tx.onPong(a);
        boolean inOrder = tx.skippedByLast() == 0;
        tx.onPong(c);
        int skipped = tx.skippedByLast();
        tx.onPong(b);
        check("replies in order: no PING skipped", inOrder, null);
        check("reply to the third before the second: 1 skipped", skipped == 1, skipped + "");
        check("the late reply is also out of order (pongOrder)", tx.outOfOrderAgainst() >= 0L
                && tx.skippedByLast() == 0, null);
        int marker = tx.createMarkerForTest();
        int next = tx.createForTest();
        tx.onPingSent(marker);
        tx.onPingSent(next);
        tx.onPong(next);
        check("marked PING (totem/inventory) skipped: counts as seen", tx.markerAckTime(marker) != 0L, null);
        flags.clear();
        Check.testSink = (ch, info) -> flags.add(ch.getName() + ": " + info);
        PlayerData ps = new PlayerData(new UUID(53, 1), "salta");
        ps.getBadPacketsCheck().onPongSkipped(10, 1);
        check("one PING skipped: debug only", countFlags("badpackets: pongSkip") == 0, null);
        ps.getBadPacketsCheck().onPongSkipped(20, 1);
        check("two within 60 s: flagged", countFlags("badpackets: pongSkip") == 1, null);
        PlayerData pb = new PlayerData(new UUID(0L, 53L), "bedrock");
        pb.getBadPacketsCheck().onPongSkipped(10, 1);
        pb.getBadPacketsCheck().onPongSkipped(20, 1);
        check("Bedrock: excluded", countFlags("badpackets: pongSkip") == 1, null);

        System.out.println("--- tick end stopped after sending it");
        check("100 normal ticks then 60 movements without: flagged at 40",
                tickEndStopFlags(new UUID(54, 1), modern, 100, 60) == 1, null);
        check("100 normal ticks then 30 movements without (under threshold): nothing",
                tickEndStopFlags(new UUID(54, 2), modern, 100, 30) == 0, null);
        check("keeps on: again after another 2400 (2 flags at 2500)",
                tickEndStopFlags(new UUID(54, 3), modern, 100, 2500) == 2, null);
        check("1.21.1 client via ViaVersion: excluded",
                tickEndStopFlags(new UUID(54, 4), PlayerData.PROTOCOL_1_21_2 - 1, 100, 60) == 0, null);
        check("Bedrock: excluded", tickEndStopFlags(new UUID(0L, 54L), modern, 100, 60) == 0, null);
        check("two movements per tick (use in the air) for 3000 ticks: nothing",
                tickEndStopFlags(new UUID(54, 5), modern, 3000, 0, 2) == 0, null);

        System.out.println("--- hits on entities the client does not have (attackUnknown)");
        flags.clear();
        PlayerData at = new PlayerData(new UUID(55, 1), "esca");
        at.setClientProtocol(modern);
        at.getSeenEntities().markComplete();
        at.getSeenEntities().onSpawn(10, false);
        at.handleAttack(10);
        at.handleAttack(999);
        check("bait after the real hit: the target stays the real one", at.getLastAttackedEntityId() == 10,
                at.getLastAttackedEntityId() + "");
        at.handleAttack(998);
        check("two baits: debug only", countFlags("badpackets: attackUnknown") == 0, null);
        at.handleAttack(997);
        check("three baits within 20 s: flagged", countFlags("badpackets: attackUnknown") == 1, null);
        flags.clear();
        at.getSeenEntities().onDestroy(10, Clock.millis());
        Clock.set(Clock.millis() + 200);
        at.handleAttack(10);
        at.handleAttack(10);
        at.handleAttack(10);
        check("hits on an entity gone 200 ms ago (not yet seen disappearing): nothing",
                countFlags("badpackets: attackUnknown") == 0 && at.getLastAttackedEntityId() == 10, null);
        at.getSeenEntities().onSpawn(500, true);
        at.handleAttack(503);
        check("dragon part (dragon id+3): hittable", at.getLastAttackedEntityId() == 503, null);
        flags.clear();
        PlayerData rl = new PlayerData(new UUID(55, 2), "reload");
        rl.setClientProtocol(modern);
        for (int i = 0; i < 5; i++) {
            rl.handleAttack(900 + i);
        }
        check("joined before a reload (incomplete view): not judged",
                countFlags("badpackets: attackUnknown") == 0 && rl.getLastAttackedEntityId() == 904, null);
        PlayerData old = new PlayerData(new UUID(55, 3), "via");
        old.setClientProtocol(PlayerData.PROTOCOL_1_21_2 - 1);
        old.getSeenEntities().markComplete();
        for (int i = 0; i < 5; i++) {
            old.handleAttack(900 + i);
        }
        check("1.21.1 client via ViaVersion: excluded", countFlags("badpackets: attackUnknown") == 0, null);
        PlayerData seen = new PlayerData(new UUID(55, 4), "visto");
        seen.setClientProtocol(modern);
        seen.getSeenEntities().markComplete();
        seen.getSeenEntities().onSpawn(42, false);
        seen.getSeenEntities().onJoinGame();
        seen.handleAttack(42);
        check("after JOIN_GAME (reconfiguration) the old entities are gone",
                seen.getLastAttackedEntityId() != 42, null);
    }

    // ------------------------------------------------------------------
    // 0.12.1: held movement values last until the client confirms (StateSync)
    // ------------------------------------------------------------------

    /** A Speed I hold (0.13 -> 0.10) with the packet sent at +40 and first seen by the sampler at +50. */
    private static dev.prisma.ac.data.HeldValue speedEnding(dev.prisma.ac.data.StateSync sync, long[] acked,
                                                            long t, boolean working) {
        dev.prisma.ac.data.HeldValue v = new dev.prisma.ac.data.HeldValue(0.13, true);
        dev.prisma.ac.data.HeldValue.Confirm confirm = at -> sync.status(at, acked[0], working);
        Clock.set(t);
        v.update(0.13, 350, confirm);
        Clock.set(t + 40);
        sync.onStateSent(Clock.millis(), acked[0]); // the last PING already on the wire = the last answered one
        Clock.set(t + 50);
        v.update(0.10, 350, confirm);
        return v;
    }

    private static void sample(dev.prisma.ac.data.HeldValue v, dev.prisma.ac.data.StateSync sync, long[] acked,
                               long at, boolean working) {
        Clock.set(at);
        v.update(0.10, 350, changed -> sync.status(changed, acked[0], working));
    }

    private static void heldValues() {
        System.out.println("--- held values (speed, jump, gravity): until the client confirms");
        long t = Clock.millis() + 50_000L;

        dev.prisma.ac.data.StateSync sync = new dev.prisma.ac.data.StateSync();
        long[] acked = {10L};
        dev.prisma.ac.data.HeldValue v = speedEnding(sync, acked, t, true);
        check("Speed ended, the client does not have the packet yet: old speed", near(v.get(350), 0.13), null);
        acked[0] = 11L; // the PING behind the packet is answered 60 ms later
        sample(v, sync, acked, t + 150, true);
        check("client confirmed in 60 ms: from the next sample the new one applies (before, another 250 ms free)",
                near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        acked[0] = 20L;
        v = speedEnding(sync, acked, t, true);
        sample(v, sync, acked, t + 450, true);
        check("lag spike: past ping + 300 ms without confirmation the old one stays (before: false flag)",
                near(v.get(350), 0.13), null);
        acked[0] = 21L;
        sample(v, sync, acked, t + 650, true);
        check("...and as soon as the client confirms the new one applies", near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        acked[0] = 30L;
        v = speedEnding(sync, acked, t, true);
        sample(v, sync, acked, t + 1400, true);
        boolean heldAt1400 = near(v.get(350), 0.13);
        sample(v, sync, acked, t + 1600, true);
        check("client that never replies: held at most 1.5 s", heldAt1400 && near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        acked[0] = 40L;
        sync.onStateSent(t - 5000, 39L); // an old packet, long answered
        v = new dev.prisma.ac.data.HeldValue(0.13, true);
        dev.prisma.ac.data.StateSync syncOld = sync;
        Clock.set(t);
        v.update(0.13, 350, changed -> syncOld.status(changed, 40L, true));
        Clock.set(t + 50);
        v.update(0.10, 350, changed -> syncOld.status(changed, 40L, true)); // no packet near the change
        sample(v, sync, acked, t + 300, true);
        boolean heldAt300 = near(v.get(350), 0.13);
        sample(v, sync, acked, t + 450, true);
        check("packet never seen (attribute not synced): as before, ping + 300 ms",
                heldAt300 && near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        acked[0] = 50L;
        Clock.set(t - 100);
        sync.onStateSent(Clock.millis(), 49L); // an unrelated packet (sprint), already answered
        v = new dev.prisma.ac.data.HeldValue(0.13, true);
        Clock.set(t);
        dev.prisma.ac.data.StateSync syncRace = sync;
        v.update(0.13, 350, changed -> syncRace.status(changed, 50L, true));
        Clock.set(t + 5);
        v.update(0.10, 350, changed -> syncRace.status(changed, 50L, true)); // change seen before its packet
        check("sample before the packet of the change: never released at first sight", near(v.get(350), 0.13),
                null);
        Clock.set(t + 40);
        sync.onStateSent(Clock.millis(), 50L); // the packet of the change goes out at the end of the tick
        sample(v, sync, acked, t + 105, true);
        check("...at the next sample it waits for the reply to the right packet", near(v.get(350), 0.13), null);
        acked[0] = 51L;
        sample(v, sync, acked, t + 205, true);
        check("...and the new one applies when it arrives", near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        acked[0] = 60L;
        v = speedEnding(sync, acked, t, false);
        acked[0] = 61L;
        sample(v, sync, acked, t + 150, false);
        boolean heldNoTx = near(v.get(350), 0.13);
        sample(v, sync, acked, t + 450, false);
        check("transactions stopped: as before, ping + 300 ms", heldNoTx && near(v.get(350), 0.10), null);

        t += 10_000L;
        sync = new dev.prisma.ac.data.StateSync();
        dev.prisma.ac.data.HeldValue up = new dev.prisma.ac.data.HeldValue(0.10, true);
        Clock.set(t);
        dev.prisma.ac.data.StateSync syncUp = sync;
        up.update(0.10, 350, changed -> syncUp.status(changed, 70L, true));
        Clock.set(t + 50);
        up.update(0.13, 350, changed -> syncUp.status(changed, 70L, true));
        check("Speed arriving (favorable direction): at once", near(up.get(350), 0.13), null);

        dev.prisma.ac.data.HeldValue old = new dev.prisma.ac.data.HeldValue(0.13, true);
        Clock.set(t + 1000);
        old.update(0.10, 350);
        Clock.set(t + 1300);
        boolean oldHeld = near(old.get(350), 0.13);
        Clock.set(t + 1400);
        check("without confirmation (reach, items): held on a timer as before", oldHeld && near(old.get(350), 0.10), null);
    }

    // ------------------------------------------------------------------
    // 0.12.1: physics counts only the error that is an advantage (shorterWeight)
    // ------------------------------------------------------------------

    private static boolean near(double a, double b) {
        return Math.abs(a - b) < 1.0e-9;
    }

    private static void physicsShorter() {
        System.out.println("--- physics: stopping short of the prediction is not an advantage (shorterWeight)");
        // predicted 0.2 blocks along +X
        double c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.1, 0.0, 0.0, 0.2, 0.0, 0.0);
        check("stopped halfway (entity, ghost block): does not count", near(c, 0.0), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.2, 0.0, 0.0, 0.2, 0.0, 0.0);
        check("fully still where it should have moved: does not count", near(c, 0.0), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(0.008, 0.0, 0.0, 0.28, 0.0, 0.0);
        check("3% speed (0.008 more per tick): counts in full", near(c, 0.008), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(0.0, 0.05, 0.0, 0.2, 0.0, 0.0);
        check("sideways (strafe in the air): counts in full", near(c, 0.05), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.1, 0.05, 0.0, 0.2, 0.0, 0.0);
        check("stopped short but moved sideways: only the side counts", near(c, 0.05), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.3, 0.0, 0.0, 0.2, 0.0, 0.0);
        check("went back past the start (0.1): that piece counts", near(c, 0.1), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.1, 0.0, -0.08, 0.2, 0.0, 0.0);
        check("the vertical always counts (fast fall)", near(c, 0.08), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(0.05, 0.0, 0.0, 0.0, 0.0, 0.0);
        check("no movement predicted: counts in full", near(c, 0.05), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.07, -0.07, 0.0, 0.1, 0.1, 0.0);
        check("predicted diagonally, stopped on the same diagonal: does not count", near(c, 0.0), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.1, 0.0, 0.0, 0.2, 0.0, 1.0);
        check("shorterWeight 1: as before 0.12.1", near(c, 0.1), c + "");
        c = dev.prisma.ac.check.movement.PhysicsCheck.countedOffset(-0.1, 0.0, 0.0, 0.2, 0.0, 0.5);
        check("shorterWeight 0.5: half", near(c, 0.05), c + "");
    }

    // ------------------------------------------------------------------
    // 0.12.1: client-provoked teleports (check pause)
    // ------------------------------------------------------------------

    private static PlayerData tpPlayer(long uuid, int protocol) {
        PlayerData d = new PlayerData(new UUID(56, uuid), "tp");
        d.setClientProtocol(protocol);
        d.setTransactionPing(50);
        d.handleMovement(64, 0, 0, true);
        d.handleRotation(new Vec2f(10f, 5f));
        return d;
    }

    /** The client confirms: reply movement (at the teleport point) and the movement of the next tick. */
    private static void tpRespond(PlayerData d, int id) {
        d.onTeleportConfirm(id);
        d.handleMovement(64, 0.5, 0.5, true);
        d.handleMovement(64, 0.5, 0.5, true);
    }

    /** Short in-place teleport (relative rotation 0, like a correction or a setback). */
    private static void tpShort(PlayerData d, int id) {
        d.onTeleportSent(id, 0.5, 64.0, 0.5, false, false, false, 0f, 0f, true, true);
    }

    private static void teleports() {
        System.out.println("--- teleports: the check pause lasts until the confirmation");
        int modern = PlayerData.PROTOCOL_1_21_2 + 6;
        long t = Clock.millis() + 100_000L;
        Clock.set(t);
        PlayerData d = tpPlayer(1, modern);
        tpShort(d, 1);
        Clock.set(t + 40);
        check("short, before the confirmation: pause", d.recentlyTeleported(), null);
        Clock.set(t + 60);
        d.onTeleportConfirm(1);
        check("confirmation arrived, the reply not: pause", d.recentlyTeleported(), null);
        d.handleMovement(64, 0.5, 0.5, true);
        d.handleMovement(64, 0.5, 0.5, true);
        Clock.set(t + 260);
        check("200 ms after the confirmation: pause (under the budget the 250 ms stay)", d.recentlyTeleported(), null);
        Clock.set(t + 400);
        check("340 ms after the confirmation: checks on again (before: off up to 1 s)", !d.recentlyTeleported(), null);

        t += 10_000L;
        Clock.set(t);
        PlayerData never = tpPlayer(2, modern);
        tpShort(never, 1);
        Clock.set(t + 900);
        check("never confirmed: pause up to 1 s", never.recentlyTeleported(), null);
        boolean any = false;
        for (int i = 1; i <= 5; i++) {
            Clock.set(t + 1000L * i);
            tpShort(never, 1 + i); // the server resends it every second, with a new id
            Clock.set(t + 1000L * i + 500);
            any |= never.recentlyTeleported();
        }
        check("never confirmed and resent every second: no endless pause", !any, null);

        t += 20_000L;
        Clock.set(t);
        PlayerData far = tpPlayer(3, modern);
        far.onTeleportSent(1, 500.0, 64.0, 0.0, false, false, false, 0f, 0f, true, true);
        Clock.set(t + 60);
        far.onTeleportConfirm(1);
        Clock.set(t + 800);
        check("long (500 blocks, chunks to load): timed pause as before (800 ms)", far.recentlyTeleported(), null);

        t += 20_000L;
        Clock.set(t);
        PlayerData old = tpPlayer(4, 47);
        tpShort(old, 1);
        Clock.set(t + 10);
        old.onTeleportConfirm(1); // ViaVersion confirms immediately in place of the 1.8 client
        Clock.set(t + 800);
        check("1.8 client via ViaVersion (proxy confirmation): timed pause as before", old.recentlyTeleported(), null);

        System.out.println("--- teleports provoked in bursts (corrections, setbacks)");
        t += 20_000L;
        Clock.set(t);
        PlayerData chain = tpPlayer(5, modern);
        int exempt = 0;
        int samples = 0;
        int id = 1;
        // the cheater provokes a correction every tick: the server sends it, they confirm after 40 ms (reply and
        // right away the wrong movement that triggers the next correction) and meanwhile they hit. 10 s.
        for (long ms = 0; ms < 10_000L; ms += 50L) {
            Clock.set(t + ms);
            tpShort(chain, id);
            for (long k = 10; k <= 30; k += 10) {
                Clock.set(t + ms + k);
                samples++;
                exempt += chain.recentlyTeleported() ? 1 : 0;
            }
            Clock.set(t + ms + 40);
            tpRespond(chain, id);
            samples++;
            exempt += chain.recentlyTeleported() ? 1 : 0;
            id++;
        }
        double share = exempt * 100.0 / samples;
        check("a correction provoked every tick for 10 s: checks on almost always", share < 10.0,
                String.format(java.util.Locale.ROOT, "paused %.0f%% of the time (before 100%%)", share));
        t += 20_000L;
        Clock.set(t);
        PlayerData few = tpPlayer(6, modern);
        boolean allPaused = true;
        for (int i = 0; i < PlayerData.TELEPORT_BUDGET; i++) {
            Clock.set(t + i * 1000L);
            tpShort(few, 100 + i);
            Clock.set(t + i * 1000L + 20);
            allPaused &= few.recentlyTeleported();
            tpRespond(few, 100 + i);
        }
        check(PlayerData.TELEPORT_BUDGET + " teleports in 6 s (setbacks, pearls): pause for all", allPaused, null);
        Clock.set(t + 20_000L);
        tpShort(few, 200);
        Clock.set(t + 20_020L);
        check("budget expired (10 s later): pause again", few.recentlyTeleported(), null);

        System.out.println("--- teleports and aim checks (only the samples turned by the server)");
        t += 40_000L;
        Clock.set(t);
        PlayerData aim = tpPlayer(7, modern);
        aim.onTeleportSent(1, 0.5, 64.0, 0.5, false, false, false, 10f, 5f, false, false);
        Clock.set(t + 30);
        check("before the confirmation the aim is the mouse's: judged", !aim.viewTurnedByServer(), null);
        aim.handleRotation(new Vec2f(14f, 6f)); // the mouse keeps moving
        aim.onTeleportConfirm(1);               // the client goes back to 10/5: a 4-degree jump
        check("at the confirmation with a different rotation: sample skipped", aim.viewTurnedByServer(), null);
        aim.handleRotation(new Vec2f(10f, 5f)); // reply
        check("...the second too (acceleration of the jump)", aim.viewTurnedByServer(), null);
        aim.handleRotation(new Vec2f(11f, 5f));
        check("...then judged again", !aim.viewTurnedByServer(), null);
        aim.onTeleportSent(2, 0.5, 64.0, 0.5, false, false, false, 0f, 0f, true, true);
        Clock.set(t + 60);
        aim.onTeleportConfirm(2);
        check("relative rotation 0 (pearl, in-place correction): aim does not stop", !aim.viewTurnedByServer(), null);
        aim.setLastTeleport(Clock.millis()); // rotation set by the server (PLAYER_ROTATION): without confirmation
        Clock.set(t + 900);
        check("rotation set by the server: timed pause as before", aim.viewTurnedByServer(), null);
        Clock.set(t + 5000);
        PlayerData victim = tpPlayer(8, modern);
        tpShort(victim, 1);
        Clock.set(t + 5060);
        tpRespond(victim, 1);
        Clock.set(t + 5700);
        check("whoever hits a player just teleported: timed pause (sees it after their ping)",
                victim.teleportSentRecently() && !victim.recentlyTeleported(), null);
    }

    private static int tickEndStopFlags(UUID uuid, int protocol, int ticks, int movesAfter) {
        return tickEndStopFlags(uuid, protocol, ticks, movesAfter, 1);
    }

    /** {@code ticks} ticks with tick end and {@code perTick} movements, then {@code movesAfter} movements without. */
    private static int tickEndStopFlags(UUID uuid, int protocol, int ticks, int movesAfter, int perTick) {
        flags.clear();
        Check.testSink = (c, info) -> flags.add(c.getName() + ": " + info);
        PlayerData d = new PlayerData(uuid, "stop");
        d.setClientProtocol(protocol);
        for (int i = 0; i < ticks; i++) {
            for (int k = 0; k < perTick; k++) {
                d.countMovePacket();
            }
            d.onTickEnd();
        }
        for (int i = 0; i < movesAfter; i++) {
            d.countMovePacket();
        }
        return (int) countFlags("badpackets: tickEnd");
    }

    private static void mountSpeed() {
        System.out.println("--- mount speed");
        int flagsHonest = 0;
        String worst = "";
        double worstRatio = 0.0;
        String worstCase = "";
        double[] speeds = {0.1125, 0.225, 0.3375, 0.4725};
        double[] frictions = {0.6, 0.98, 0.989};
        for (double s : speeds) {
            for (double f : frictions) {
                for (int jump : new int[]{0, 14, 18}) {
                    int n = ride(s, f, jump, 1.0, 0.0, 60, true, (long) (s * 1e4 + f * 1e3 + jump));
                    if (lastWorstRatio > worstRatio) {
                        worstRatio = lastWorstRatio;
                        worstCase = "s=" + s + " friction=" + f + " jump=" + jump;
                    }
                    if (n > 0) {
                        flagsHonest += n;
                        worst += " s=" + s + " f=" + f + " jump=" + jump;
                    }
                }
            }
        }
        check("honest: 4 speeds x ground/ice/blue ice x jumps, lag, 36 minutes: 0 flag",
                flagsHonest == 0, (flagsHonest == 0 ? "" : worst) + String.format(java.util.Locale.ROOT,
                        " worst %.0f%% of the limit (%s)", worstRatio * 100, worstCase));
        check("EntitySpeed x1.5 on an average horse: caught", ride(0.225, 0.6, 0, 1.5, 0.0, 30, false, 1) > 0, null);
        check("EntitySpeed x2 jumping continuously: caught", ride(0.225, 0.6, 14, 2.0, 0.0, 30, false, 2) > 0,
                String.format(java.util.Locale.ROOT, "%.0f%% of the limit", lastWorstRatio * 100));
        check("EntitySpeed x1.5 jumping continuously: NOT caught (the jump margin, we declare it)",
                ride(0.225, 0.6, 14, 1.5, 0.0, 30, false, 6) == 0,
                String.format(java.util.Locale.ROOT, "%.0f%% of the limit", lastWorstRatio * 100));
        check("fixed speed 30 m/s (1.5 blocks/tick) on the fastest horse: caught",
                ride(0.3375, 0.6, 0, 1.0, 1.5, 30, false, 3) > 0, null);
        check("fixed speed 10 m/s on the slowest horse: caught",
                ride(0.1125, 0.6, 0, 1.0, 0.5, 30, false, 4) > 0, null);
        check("x1.15 on a fast horse: NOT caught (under the tolerance, we declare it)",
                ride(0.3375, 0.6, 0, 1.15, 0.0, 30, false, 5) == 0, null);
    }
}
