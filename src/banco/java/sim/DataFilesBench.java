package sim;

import dev.prisma.ac.log.DataFiles;
import dev.prisma.ac.log.FlagLog;
import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.log.PunishmentRecords;
import dev.prisma.ac.log.StaffAudit;
import dev.prisma.ac.staff.BanwaveQueue;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.StaffModule;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * the data files of older builds under their new (English) names and keys, and the reason ids of both
 * (inside bancoUnita). Every case starts the migration twice: the second start changes nothing.
 */
public final class DataFilesBench {

    private DataFilesBench() {
    }

    private interface Case {
        void run(BiConsumer<String, Boolean> expect) throws Exception;
    }

    private static final List<String> WARNINGS = new ArrayList<>();
    private static final Logger LOG = logger();
    private static final long PAST = 1_700_000_000_000L;

    private static Logger logger() {
        Logger logger = Logger.getLogger("prisma-data-files-bench");
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    WARNINGS.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    public static void run(BiConsumer<String, Boolean> expect) {
        Map<String, Case> cases = new LinkedHashMap<>();
        cases.put("punishments", DataFilesBench::punishments);
        cases.put("punishments fallback", DataFilesBench::punishmentsFallback);
        cases.put("history", DataFilesBench::history);
        cases.put("banwave", DataFilesBench::banwave);
        cases.put("watchlist", DataFilesBench::watchlist);
        cases.put("alt accounts", DataFilesBench::alts);
        cases.put("channels", DataFilesBench::channels);
        cases.put("flags", DataFilesBench::flags);
        cases.put("staff logs", DataFilesBench::logs);
        cases.put("both files", DataFilesBench::both);
        cases.put("broken old file", DataFilesBench::broken);
        cases.put("old names", DataFilesBench::aliases);
        cases.put("reason ids", DataFilesBench::reasonIds);
        for (Map.Entry<String, Case> c : cases.entrySet()) {
            try {
                c.getValue().run(expect);
            } catch (Exception | AssertionError error) {
                expect.accept("data files: " + c.getKey() + " (" + error + ")", false);
            }
        }
    }

    // ------------------------------------------------------------------
    // punishments.yml
    // ------------------------------------------------------------------

    /** The old default punizioni.yml header and three reasons, one the server's own, with CRLF line ends. */
    private static final String OLD_REASONS = String.join("\r\n",
            "# =====================================================",
            "#  PrismaAC - staff punishments",
            "#    durate: \"7d, 30d, perm\" = 7 days the first time, 30 the second,",
            "#    (storico.yml) for that reason.",
            "#  (The keys of this file are in Italian: motivi = reasons, nome = name,",
            "# =====================================================",
            "",
            "motivi:",
            "  killaura:",
            "    nome: \"Killaura / Aimbot\"",
            "    tipo: BAN",
            "    durate: \"30d, perm\"",
            "    motivo: \"Use of killaura or aimbot\"",
            "    icona: DIAMOND_SWORD",
            "  # the server's own reason",
            "  hacker:",
            "    nome: 'Hacker'   # kept",
            "    tipo: avviso",
            "    durata: \"1d\"",
            "    motivo: \"Hacking\"",
            "    icona: PAPER",
            "  movimento:",
            "    nome: \"Movement\"",
            "    tipo: BAN",
            "    durate: \"14d, 30d, perm\"",
            "    motivo: \"Modified movement\"",
            "    icona: FEATHER",
            "",
            "messaggi:",
            "  schermata-ban: \"&cBanned: %reason%\"",
            "  schermata-kick: \"&6Kicked: %reason%\"",
            "  avviso: \"&cWarning: %reason%\"",
            "  ricorso: \"&7Appeal: on the forum\"",
            "  pubblico: \"&c%player% is gone\"",
            "annuncio-pubblico: true",
            "comandi-esterni:",
            "  attivi: true",
            "  ban: \"ban %player% %reason%\"",
            "");

    private static void punishments(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("reasons");
        write(new File(dir, "punizioni.yml"), OLD_REASONS);
        // the same file read as it is, without the migration (a server whose file could not be moved)
        File asItIs = folder("reasons-as-it-is");
        write(new File(asItIs, "punizioni.yml"), OLD_REASONS);
        PunishmentRecords before = records(asItIs);

        List<String> done = DataFiles.migrate(dir, LOG);
        File file = new File(dir, DataFiles.PUNISHMENTS);
        File copy = new File(dir, "punizioni.yml.old");
        String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        expect.accept("data files: punizioni.yml -> punishments.yml, the old one kept as .old (same bytes)",
                done.size() == 1 && file.isFile() && !new File(dir, "punizioni.yml").exists()
                        && Files.readString(copy.toPath(), StandardCharsets.UTF_8).equals(OLD_REASONS));
        String header = jarHeaderFirstLines();
        expect.accept("data files: punishments.yml keeps comments, order and CRLF; the old header becomes the jar's",
                text.contains("\r\n  # the server's own reason\r\n") && text.contains("\r\n    name: 'Hacker'   # kept\r\n")
                        && text.contains("\r\n    type: WARNING\r\n") && text.contains("\r\n    durations: \"1d\"\r\n")
                        && !text.replace("\r\n", "").contains("\n") && !text.contains("motivi = reasons")
                        && header != null && text.startsWith(header)
                        && text.indexOf("  killaura:") < text.indexOf("  hacker:")
                        && text.indexOf("  hacker:") < text.indexOf("  movimento:"));
        PunishmentRecords after = records(dir);
        expect.accept("data files: the same reasons and messages as the old file read as it is",
                sameReasons(before, after) && after.reasons().size() == 3
                        && after.reason("hacker").getType() == PunishReason.Type.WARNING
                        && after.reason("hacker").getDurationsText().equals("1d")
                        && after.message("ban-screen").equals("&cBanned: %reason%")
                        && after.message("kick-screen").equals("&6Kicked: %reason%")
                        && after.message("warning").equals("&cWarning: %reason%")
                        && after.message("appeal").equals("&7Appeal: on the forum")
                        && after.message("public").equals("&c%player% is gone")
                        && after.isPublicBroadcast() && after.isExternalCommands()
                        && after.externalCommand("ban").equals("ban %player% %reason%"));
        expect.accept("data files: the server's reason ids stay (movimento), the English one finds it",
                after.reason("movimento") != null && after.reason("movement") == after.reason("movimento"));
        secondStart(expect, "punishments", dir);
    }

    /** A reason with both "durate" and the older "durata": the line rename would lose one, the YAML library writes it. */
    private static void punishmentsFallback(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("reasons-fallback");
        String old = "# my reasons\nmotivi:\n  test:\n    nome: Test\n    tipo: BAN\n    durate: \"3d, perm\"\n"
                + "    durata: \"9d\"\n    motivo: Test\n";
        write(new File(dir, "punizioni.yml"), old);
        int warnings = WARNINGS.size();
        DataFiles.migrate(dir, LOG);
        PunishmentRecords r = records(dir);
        expect.accept("data files: durate + durata -> written by the YAML library, a warning, durate still wins",
                new File(dir, DataFiles.PUNISHMENTS).isFile()
                        && Files.readString(new File(dir, "punizioni.yml.old").toPath()).equals(old)
                        && WARNINGS.size() == warnings + 1 && WARNINGS.get(warnings).contains("punizioni.yml.old")
                        && r.reason("test") != null && r.reason("test").getDurationsText().equals("3d, perm"));
        secondStart(expect, "punishments fallback", dir);
    }

    // ------------------------------------------------------------------
    // punishment-history.yml
    // ------------------------------------------------------------------

    private static void history(BiConsumer<String, Boolean> expect) throws Exception {
        UUID mario = new UUID(218, 1);
        UUID luigi = new UUID(218, 2);
        UUID steve = new UUID(218, 3);
        String old = "_nomi:\n  mario: " + mario + "\n  luigi: " + luigi + "\n"
                + "giocatori:\n"
                + "  " + mario + ":\n    nome: Mario\n    voci:\n"
                + "    - quando: 1000\n      staff: Anna\n      tipo: BAN\n      durata: 7 giorni\n"
                + "      motivoId: killaura\n      motivo: Killaura\n      annullato: true\n"
                + "    - quando: 2000\n      staff: Anna\n      tipo: AVVISO\n      durata: '-'\n"
                + "      motivoId: personalizzato\n      motivo: stop\n"
                + "    - quando: 3000\n      staff: Toad\n      tipo: BAN\n      durata: 30 giorni\n"
                + "      motivoId: killaura\n      motivo: Killaura\n"
                + "  " + luigi + ":\n    nome: Luigi\n    voci:\n"
                + "    - quando: 4000\n      staff: Anna\n      tipo: KICK\n      durata: '-'\n"
                + "      motivoId: espulsione\n      motivo: Kick\n"
                + "    - quando: 5000\n      staff: Anna\n      tipo: UNBAN\n      durata: '-'\n"
                + "      motivoId: unban\n      motivo: sbagliato\n"
                + "  nome-steve:\n    nome: Steve\n    voci:\n"
                + "    - quando: 6000\n      staff: Anna\n      tipo: BAN\n      durata: 7 giorni\n"
                + "      motivoId: xray\n      motivo: X-ray\n";
        File dir = folder("history");
        write(new File(dir, "storico.yml"), old);
        File asItIs = folder("history-as-it-is");
        write(new File(asItIs, "storico.yml"), old);
        PunishmentRecords before = records(asItIs);

        DataFiles.migrate(dir, LOG);
        expect.accept("data files: storico.yml -> punishment-history.yml, the old one kept as .old (same bytes)",
                new File(dir, DataFiles.PUNISHMENT_HISTORY).isFile() && !new File(dir, "storico.yml").exists()
                        && Files.readString(new File(dir, "storico.yml.old").toPath()).equals(old));
        String text = Files.readString(new File(dir, DataFiles.PUNISHMENT_HISTORY).toPath());
        expect.accept("data files: the history has only the new keys and values",
                text.contains("_names:") && text.contains("players:") && text.contains("entries:")
                        && text.contains("reasonId: custom") && text.contains("type: WARNING")
                        && text.contains("revoked: true") && text.contains(DataFiles.ORPHAN + "steve:")
                        && !text.contains("voci") && !text.contains("motivoId") && !text.contains("AVVISO")
                        && !text.contains("nome"));
        PunishmentRecords after = records(dir);
        List<PunishmentRecords.Entry> m = after.history(mario.toString());
        expect.accept("data files: the history reads the same (entries, revoked ban, counts, known names)",
                m.equals(before.history(mario.toString())) && m.size() == 3 && m.get(0).revoked()
                        && m.get(1).type().equals("WARNING") && m.get(1).reasonId().equals(DataFiles.CUSTOM_REASON)
                        && after.countFor(mario.toString(), "killaura") == 1
                        && after.history(luigi.toString()).equals(before.history(luigi.toString()))
                        && after.history(luigi.toString()).size() == 2
                        && mario.equals(after.knownUuid("Mario")) && luigi.equals(after.knownUuid("luigi")));
        expect.accept("data files: an entry given to a name (nome-steve) is name-steve, and moves on join",
                after.key("Steve", null).equals(DataFiles.ORPHAN + "steve")
                        && after.history(DataFiles.ORPHAN + "steve").size() == 1);
        after.remember("Steve", steve);
        secondStart(expect, "history", dir);
        PunishmentRecords again = records(dir);
        expect.accept("data files: after the join the entry is under the UUID, also after a restart",
                again.history(steve.toString()).size() == 1 && again.history(DataFiles.ORPHAN + "steve").isEmpty()
                        && steve.equals(again.knownUuid("steve")));
    }

    // ------------------------------------------------------------------
    // banwave.yml, watchlist.yml, account-ip.yml
    // ------------------------------------------------------------------

    private static void banwave(BiConsumer<String, Boolean> expect) throws Exception {
        UUID mario = new UUID(218, 11);
        UUID luigi = new UUID(218, 12);
        UUID peach = new UUID(218, 13);
        String old = "prossima: 123456\nogni: 60\naccesa: true\ncoda:\n"
                + "  " + mario + ":\n    nome: Mario\n    tipo: MOTIVO\n    motivo: killaura\n"
                + "    testo: Uso di killaura\n    durata: 2592000000\n    da: 'staff: Anna'\n    quando: 1000\n"
                + "  " + luigi + ":\n    nome: Luigi\n    tipo: BAN\n    testo: Reach\n    durata: 604800000\n"
                + "    da: 'staff: Toad'\n    quando: 1001\n"
                + "  " + peach + ":\n    nome: Peach\n    tipo: COMANDO\n    comando: litebans:ban %player% 30d Fly\n"
                + "    da: 'scala: 3'\n    quando: 1002\n";
        File dir = folder("banwave");
        write(new File(dir, DataFiles.BANWAVE), old);
        DataFiles.migrate(dir, LOG);
        YamlConfiguration yml = new YamlConfiguration();
        yml.loadFromString(Files.readString(new File(dir, DataFiles.BANWAVE).toPath()));
        List<BanwaveQueue.Entry> q = BanwaveQueue.load(yml).snapshot();
        expect.accept("data files: banwave.yml rewritten in place, the old one kept as .old (same bytes)",
                Files.readString(new File(dir, "banwave.yml.old").toPath()).equals(old)
                        && yml.getLong("next") == 123456L && yml.getInt("everyMinutes") == 60 && yml.getBoolean("enabled")
                        && !yml.contains("coda") && !yml.contains("prossima"));
        expect.accept("data files: the banwave queue keeps order, kinds and fields (MOTIVO, BAN, COMANDO)",
                q.size() == 3 && q.get(0).name().equals("Mario") && q.get(0).kind() == BanwaveQueue.Kind.REASON
                        && q.get(0).reasonId().equals("killaura") && q.get(0).text().equals("Uso di killaura")
                        && q.get(0).duration() == 2_592_000_000L && q.get(0).source().equals("staff: Anna")
                        && q.get(0).added() == 1000L
                        && q.get(1).kind() == BanwaveQueue.Kind.BAN && q.get(1).duration() == 604_800_000L
                        && q.get(2).kind() == BanwaveQueue.Kind.COMMAND
                        && q.get(2).command().equals("litebans:ban %player% 30d Fly") && q.get(2).source().equals("scala: 3"));
        secondStart(expect, "banwave", dir);
    }

    private static void watchlist(BiConsumer<String, Boolean> expect) throws Exception {
        UUID mario = new UUID(218, 21);
        UUID luigi = new UUID(218, 22);
        UUID peach = new UUID(218, 23);
        String old = "sorvegliati:\n"
                + "  " + mario + ":\n    nome: Mario\n    da: segnalazioni\n    motivo: 3 reports\n    dal: 1000\n"
                + "  " + luigi + ":\n    nome: Luigi\n    da: Anna\n    motivo: ''\n    dal: 2000\n"
                + "esclusi:\n- " + peach + "\n";
        File dir = folder("watchlist");
        write(new File(dir, "sorvegliati.yml"), old);
        DataFiles.migrate(dir, LOG);
        YamlConfiguration yml = new YamlConfiguration();
        yml.loadFromString(Files.readString(new File(dir, DataFiles.WATCHLIST).toPath()));
        expect.accept("data files: sorvegliati.yml -> watchlist.yml (watched, dismissed), the old one kept as .old",
                !new File(dir, "sorvegliati.yml").exists()
                        && Files.readString(new File(dir, "sorvegliati.yml.old").toPath()).equals(old)
                        && "Mario".equals(yml.getString("watched." + mario + ".name"))
                        && "reports".equals(yml.getString("watched." + mario + ".by"))
                        && "3 reports".equals(yml.getString("watched." + mario + ".reason"))
                        && yml.getLong("watched." + mario + ".since") == 1000L
                        && "Anna".equals(yml.getString("watched." + luigi + ".by"))
                        && yml.getLong("watched." + luigi + ".since") == 2000L
                        && yml.getStringList("dismissed").equals(List.of(peach.toString())));
        secondStart(expect, "watchlist", dir);
    }

    private static void alts(BiConsumer<String, Boolean> expect) throws Exception {
        UUID mario = new UUID(218, 31);
        UUID luigi = new UUID(218, 32);
        // written as the plugin writes it: hashes and salt that look like numbers are quoted
        YamlConfiguration oldYml = new YamlConfiguration();
        oldYml.set("sale", "0123456701234567012345670123456701234567");
        String[] hashes = {"01234567", "98765432", "a1b2c3d4"};
        for (String hash : hashes) {
            oldYml.set("impronte." + hash + "." + mario + ".nome", "Mario");
            oldYml.set("impronte." + hash + "." + mario + ".visto", 1000L);
        }
        oldYml.set("impronte.a1b2c3d4." + luigi + ".nome", "Luigi");
        oldYml.set("impronte.a1b2c3d4." + luigi + ".visto", 2000L);
        String old = oldYml.saveToString();
        File dir = folder("alts");
        write(new File(dir, DataFiles.ALTS), old);
        DataFiles.migrate(dir, LOG);
        YamlConfiguration yml = new YamlConfiguration();
        yml.loadFromString(Files.readString(new File(dir, DataFiles.ALTS).toPath()));
        ConfigurationSection prints = yml.getConfigurationSection("fingerprints");
        boolean same = prints != null && prints.getKeys(false).equals(oldYml.getConfigurationSection("impronte").getKeys(false));
        for (String hash : hashes) {
            same &= "Mario".equals(yml.getString("fingerprints." + hash + "." + mario + ".name"))
                    && yml.getLong("fingerprints." + hash + "." + mario + ".seen") == 1000L;
        }
        expect.accept("data files: account-ip.yml rewritten in place (salt, fingerprints), numeric-looking keys intact",
                same && "0123456701234567012345670123456701234567".equals(yml.getString("salt"))
                        && "Luigi".equals(yml.getString("fingerprints.a1b2c3d4." + luigi + ".name"))
                        && Files.readString(new File(dir, "account-ip.yml.old").toPath()).equals(old));
        secondStart(expect, "alt accounts", dir);
    }

    // ------------------------------------------------------------------
    // Files that only change name
    // ------------------------------------------------------------------

    private static void channels(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("channels");
        Map<String, String> moves = new LinkedHashMap<>();
        moves.put("canali.log", DataFiles.CHANNELS_LOG);
        moves.put("canali.log.1", DataFiles.CHANNELS_LOG + ".1");
        moves.put("canali-statistiche.txt", DataFiles.CHANNEL_STATS);
        expect.accept("data files: the channel log, its previous part and the statistics move unchanged",
                moved(dir, moves));
        secondStart(expect, "channels", dir);
    }

    private static void flags(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("flags");
        File flags = new File(dir, DataFiles.FLAGS);
        UUID mario = new UUID(218, 41);
        // the names file as FlagLog writes it, under its old name
        File gen = folder("flags-gen");
        FlagLog log = new FlagLog(gen, LOG);
        log.configure(true, 30, 20_000);
        log.start();
        log.record(mario, "Mario", new FlagLog.Entry(System.currentTimeMillis(), "speed", "Movement", 1, 20, "world", "x"));
        log.shutdown();
        File genFlags = new File(gen, DataFiles.FLAGS);
        flags.mkdirs();
        Files.copy(new File(genFlags, DataFiles.FLAG_NAMES).toPath(), new File(flags, "nomi.txt").toPath());
        Files.copy(new File(genFlags, mario + ".log").toPath(), new File(flags, mario + ".log").toPath());
        // votes as FlagStats writes them, under their old names
        long now = 10_000_000_000L;
        FlagStats votes = new FlagStats(new File(folder("flags-votes"), "x.log"));
        votes.load(now);
        String lines = votes.markTrue("Anna", "Luigi", "speed", "troppo veloce", now) + "\n"
                + votes.markFalsePositive("Bruno", "Luigi", "reach", "3.4", now + 1000) + "\n";
        write(new File(flags, "verdetti.log"), lines);
        write(new File(flags, "falsi-positivi.log"), "1000\tVecchio\tMario\tfly\tvecchio dettaglio\n");
        write(new File(flags, "segnalazioni.log"), "1000\tLuigi\t" + new UUID(218, 42) + "\tMario\t" + mario + "\tfly\t-\n");
        FlagStats before = new FlagStats(DataFiles.pick(flags, DataFiles.FALSE_POSITIVES));
        before.load(now + 5000);

        Map<String, String> moves = new LinkedHashMap<>();
        moves.put(DataFiles.FLAGS + "/nomi.txt", DataFiles.FLAGS + "/" + DataFiles.FLAG_NAMES);
        moves.put(DataFiles.FLAGS + "/verdetti.log", DataFiles.FLAGS + "/" + DataFiles.VERDICTS);
        moves.put(DataFiles.FLAGS + "/falsi-positivi.log", DataFiles.FLAGS + "/" + DataFiles.FALSE_POSITIVES);
        moves.put(DataFiles.FLAGS + "/segnalazioni.log", DataFiles.FLAGS + "/" + DataFiles.REPORTS);
        String playerLog = Files.readString(new File(flags, mario + ".log").toPath());
        expect.accept("data files: names, votes, old false positives and reports move unchanged; the players' logs stay",
                moved(dir, moves) && Files.readString(new File(flags, mario + ".log").toPath()).equals(playerLog));
        FlagStats after = new FlagStats(DataFiles.pick(flags, DataFiles.FALSE_POSITIVES));
        after.load(now + 5000);
        expect.accept("data files: the votes read the same after the move ("
                        + after.truePositives("speed") + "/" + after.falsePositives("reach") + "/" + after.falsePositives("fly") + ")",
                after.truePositives("speed") == 1 && after.falsePositives("reach") == 1 && after.falsePositives("fly") == 1
                        && after.truePositives("speed") == before.truePositives("speed")
                        && after.falsePositives("reach") == before.falsePositives("reach")
                        && after.falsePositives("fly") == before.falsePositives("fly"));
        secondStart(expect, "flags", dir);
        FlagLog again = new FlagLog(dir, LOG);
        again.configure(true, 30, 20_000);
        again.start();
        again.query(mario, null, 0, 10).get(10, java.util.concurrent.TimeUnit.SECONDS); // the names load on the log thread
        boolean names = mario.equals(again.uuidOf("mario")) && "Mario".equals(again.nameOf(mario));
        again.shutdown();
        expect.accept("data files: the flag history finds the names in names.txt", names);
    }

    private static void logs(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("logs");
        java.time.format.DateTimeFormatter stamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        String line = java.time.LocalDateTime.now().minusDays(2).format(stamp) + "\tAnna\tunban\tX\t-\t-\n";
        Map<String, String> moves = new LinkedHashMap<>();
        moves.put("modifiche-config.log", DataFiles.CONFIG_CHANGES);
        moves.put("staff-azioni.log", DataFiles.STAFF_ACTIONS);
        Map<String, String> content = new LinkedHashMap<>();
        content.put("staff-azioni.log", line);
        expect.accept("data files: the config changes and the staff log move unchanged", moved(dir, moves, content));
        StaffAudit audit = new StaffAudit(dir, LOG);
        audit.configure(true, 365, false, 60.0, 10.0);
        audit.start();
        int total = audit.query(null, 0, 50).get(10, java.util.concurrent.TimeUnit.SECONDS).total();
        audit.shutdown();
        expect.accept("data files: the staff log reads its lines back from staff-actions.log",
                audit.getFile().getName().equals(DataFiles.STAFF_ACTIONS) && total == 1);
        secondStart(expect, "staff logs", dir);
    }

    // ------------------------------------------------------------------
    // Old and new together, broken files, old names
    // ------------------------------------------------------------------

    private static void both(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("both");
        write(new File(dir, "punizioni.yml"), "motivi:\n  vecchio:\n    nome: Vecchio\n    tipo: KICK\n");
        write(new File(dir, DataFiles.PUNISHMENTS), "reasons:\n  nuovo:\n    name: Nuovo\n    type: KICK\n");
        write(new File(dir, "storico.yml"), "giocatori: {}\n");
        write(new File(dir, DataFiles.PUNISHMENT_HISTORY), "players: {}\n");
        write(new File(dir, "canali.log"), "old\n");
        write(new File(dir, DataFiles.CHANNELS_LOG), "new\n");
        Map<String, String> before = snapshot(dir);
        int warnings = WARNINGS.size();
        List<String> done = DataFiles.migrate(dir, LOG);
        PunishmentRecords r = records(dir);
        expect.accept("data files: old and new both there -> nothing touched, one warning each, the new one read",
                done.isEmpty() && snapshot(dir).equals(before) && WARNINGS.size() == warnings + 3
                        && WARNINGS.get(warnings).contains("punizioni.yml") && WARNINGS.get(warnings).contains(DataFiles.PUNISHMENTS)
                        && r.reason("nuovo") != null && r.reason("vecchio") == null);
        secondStart(expect, "both files", dir);
    }

    private static void broken(BiConsumer<String, Boolean> expect) throws Exception {
        File dir = folder("broken");
        String reasons = "motivi: [ rotto\n";
        String history = "giocatori: [ rotto\n";
        write(new File(dir, "punizioni.yml"), reasons);
        write(new File(dir, "storico.yml"), history);
        Map<String, String> before = snapshot(dir);
        int warnings = WARNINGS.size();
        List<String> done = DataFiles.migrate(dir, LOG);
        expect.accept("data files: a broken old file stays as it is under its name, with a warning",
                done.isEmpty() && snapshot(dir).equals(before) && WARNINGS.size() == warnings + 2
                        && !new File(dir, DataFiles.PUNISHMENTS).exists() && !new File(dir, DataFiles.PUNISHMENT_HISTORY).exists());
        PunishmentRecords r = records(dir);
        r.record(r.key("Luigi", null), "Luigi", "Staff", "KICK", "-", DataFiles.CUSTOM_REASON, "test");
        expect.accept("data files: the broken old files are read under their names (jar reasons, history not rewritten)",
                r.reason("killaura") != null
                        && Files.readString(new File(dir, "storico.yml").toPath()).equals(history)
                        && Files.readString(new File(dir, "punizioni.yml").toPath()).equals(reasons)
                        && dir.listFiles((d, n) -> n.startsWith("storico.yml" + DataFiles.BROKEN)).length == 1);
        secondStart(expect, "broken old file", dir);
    }

    private static void aliases(BiConsumer<String, Boolean> expect) throws Exception {
        expect.accept("data files: the punishment types of older builds (AVVISO, warn) are WARNING",
                PunishReason.Type.parse("AVVISO") == PunishReason.Type.WARNING
                        && PunishReason.Type.parse("warn") == PunishReason.Type.WARNING
                        && PunishReason.Type.parse("WARNING") == PunishReason.Type.WARNING
                        && PunishReason.Type.parse("kick") == PunishReason.Type.KICK
                        && PunishReason.Type.parse("?") == PunishReason.Type.BAN);
        UUID id = new UUID(218, 51);
        YamlConfiguration hand = new YamlConfiguration();
        hand.loadFromString("queue:\n  " + id + ":\n    name: Mario\n    kind: motivo\n    reasonId: killaura\n"
                + "  " + new UUID(218, 52) + ":\n    name: Peach\n    kind: COMANDO\n    command: ban %player%\n"
                + "  " + new UUID(218, 53) + ":\n    name: Toad\n    kind: QUALCOSA\n    text: x\n");
        List<BanwaveQueue.Entry> q = BanwaveQueue.load(hand).snapshot();
        expect.accept("data files: the banwave kinds of older builds (MOTIVO, COMANDO) keep their meaning",
                q.size() == 3 && q.get(0).kind() == BanwaveQueue.Kind.REASON && q.get(1).kind() == BanwaveQueue.Kind.COMMAND
                        && q.get(2).kind() == BanwaveQueue.Kind.BAN);
        String part = DataFiles.upgradeText(DataFiles.Kind.REASONS, "messaggi:\n  ricorso: x\n");
        expect.accept("data files: old keys pasted by hand are read under the new names; a new file is left alone",
                part != null && part.contains("messages:") && part.contains("appeal: x")
                        && DataFiles.upgradeText(DataFiles.Kind.REASONS, "messages:\n  appeal: x\n") == null
                        && DataFiles.upgradeText(DataFiles.Kind.REASONS, "motivi: [ rotto") == null);
    }

    /**
     * D1: a migrated server keeps the Italian reason ids, a new one has the English ones; every default reference
     * in the code (the per-check reasons, modcheck's "client", the ladder step's fallback) finds a reason on both.
     */
    private static void reasonIds(BiConsumer<String, Boolean> expect) throws Exception {
        String jar = jarText();
        File fresh = folder("ids-new");
        PunishmentRecords english = records(fresh);
        File migrated = folder("ids-migrated");
        write(new File(migrated, "punizioni.yml"), italian(jar));
        DataFiles.migrate(migrated, LOG);
        PunishmentRecords italian = records(migrated);
        List<String> refs = defaultReferences();
        List<String> missing = new ArrayList<>();
        for (String id : refs) {
            if (english.reason(id) == null) {
                missing.add("new:" + id);
            }
            if (italian.reason(id) == null) {
                missing.add("migrated:" + id);
            }
        }
        expect.accept("data files: every default reason reference (" + refs.size() + ") resolves on a new and a migrated server"
                        + (missing.isEmpty() ? "" : " " + missing),
                missing.isEmpty() && english.reason("movement").getId().equals("movement")
                        && italian.reason("movement").getId().equals("movimento")
                        && italian.reason("bug-abuse").getId().equals("abuso")
                        && italian.reason("kick").getId().equals("espulsione")
                        && italian.reason("warning").getId().equals("avviso")
                        && english.reason("abuso").getId().equals("bug-abuse"));
        File twoKicks = folder("ids-both");
        write(new File(twoKicks, DataFiles.PUNISHMENTS), "reasons:\n  kick:\n    name: Kick A\n    type: KICK\n"
                + "  espulsione:\n    name: Kick B\n    type: KICK\n");
        PunishmentRecords both = records(twoKicks);
        expect.accept("data files: with both kick and espulsione the exact id is used",
                both.reason("kick").getName().equals("Kick A") && both.reason("espulsione").getName().equals("Kick B"));
    }

    /** Every reason id the code names by default: the per-check reasons, modcheck's, the ladder step's fallback. */
    private static List<String> defaultReferences() {
        String[] names = {"autototem", "velocity", "jumpreset", "reach", "hitbox", "autoclicker", "scaffold", "breaking",
                "nuker", "airplace", "abortbreaking", "baritone", "autofish", "autocrystal", "autoanchor", "blink",
                "pingspoof", "fakelag", "autorespawn", "derp", "vehicleonehit", "modcheck"};
        String[] categories = {"Aim", "Combat", "Movement", "World", "Scaffold", "Other"};
        Set<String> ids = new java.util.LinkedHashSet<>();
        for (String name : names) {
            ids.add(StaffModule.defaultReason(name, "Other"));
        }
        for (String category : categories) {
            ids.add(StaffModule.defaultReason("-", category));
        }
        ids.add("client"); // checks.modcheck.punishReason in config.yml and ModCheckService's fallback
        ids.add("killaura"); // LadderStepMenu: the first reason when there is none
        return new ArrayList<>(ids);
    }

    /** The jar's punishments.yml as an older build shipped it: Italian keys and the four Italian ids. */
    private static String italian(String jar) {
        String[][] ids = {{"movement", "movimento"}, {"bug-abuse", "abuso"}, {"kick", "espulsione"}, {"warning", "avviso"}};
        String text = jar.replace("\r\n", "\n");
        int body = text.indexOf("\nreasons:\n");
        String head = text.substring(0, body + 1);
        text = text.substring(body + 1);
        for (String[] id : ids) {
            text = text.replace("\n  " + id[0] + ":\n    name:", "\n  " + id[1] + ":\n    name:");
        }
        String[][] keys = {{"reasons:", "motivi:"}, {"    name:", "    nome:"}, {"    type:", "    tipo:"},
                {"    durations:", "    durate:"}, {"    reason:", "    motivo:"}, {"    icon:", "    icona:"},
                {"messages:", "messaggi:"}, {"  ban-screen:", "  schermata-ban:"}, {"  kick-screen:", "  schermata-kick:"},
                {"  warning: \"", "  avviso: \""}, {"  appeal:", "  ricorso:"}, {"  public:", "  pubblico:"},
                {"public-broadcast:", "annuncio-pubblico:"}, {"external-commands:", "comandi-esterni:"},
                {"  enabled:", "  attivi:"}, {"tipo: WARNING", "tipo: AVVISO"}};
        for (String[] key : keys) {
            text = text.replace(key[0], key[1]);
        }
        return head + text;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static File folder(String name) throws IOException {
        return Files.createTempDirectory("prisma-data-" + name).toFile();
    }

    private static void write(File file, String text) throws IOException {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String jarText() throws IOException {
        try (InputStream in = DataFilesBench.class.getClassLoader().getResourceAsStream(DataFiles.PUNISHMENTS)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The first two lines of the jar's punishments.yml header. */
    private static String jarHeaderFirstLines() throws IOException {
        String[] lines = jarText().split("\r?\n");
        return lines.length < 2 || !lines[0].startsWith("#") ? null : lines[0] + "\r\n" + lines[1] + "\r\n";
    }

    private static PunishmentRecords records(File dir) throws IOException {
        PunishmentRecords r = new PunishmentRecords(dir, LOG);
        try (InputStream defaults = DataFilesBench.class.getClassLoader().getResourceAsStream(DataFiles.PUNISHMENTS)) {
            r.load(defaults);
        }
        return r;
    }

    private static boolean sameReasons(PunishmentRecords a, PunishmentRecords b) {
        if (a.reasons().size() != b.reasons().size()) {
            return false;
        }
        for (PunishReason x : a.reasons()) {
            PunishReason y = b.reason(x.getId());
            if (y == null || !y.getId().equals(x.getId()) || !y.getName().equals(x.getName()) || y.getType() != x.getType()
                    || !y.getDurationsText().equals(x.getDurationsText()) || !y.getReason().equals(x.getReason())
                    || !y.getIcon().equals(x.getIcon())) {
                return false;
            }
        }
        for (String key : List.of("ban-screen", "kick-screen", "warning", "appeal", "public", "staff")) {
            if (!a.message(key).equals(b.message(key))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Writes each old file (a line of text and a date in the past), migrates, and checks that each one is under its
     * new name with the same bytes and date, and gone from the old one.
     */
    private static boolean moved(File dir, Map<String, String> moves) throws IOException {
        return moved(dir, moves, Map.of());
    }

    private static boolean moved(File dir, Map<String, String> moves, Map<String, String> content) throws IOException {
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        for (String old : moves.keySet()) {
            File file = new File(dir, old);
            if (!file.exists()) {
                write(file, content.getOrDefault(old.substring(old.lastIndexOf('/') + 1), "line of " + old + "\n"));
                file.setLastModified(PAST);
            }
            bytes.put(old, Files.readAllBytes(file.toPath()));
            file.setLastModified(PAST);
        }
        DataFiles.migrate(dir, LOG);
        for (Map.Entry<String, String> move : moves.entrySet()) {
            File old = new File(dir, move.getKey());
            File now = new File(dir, move.getValue());
            if (old.exists() || !now.isFile() || !Arrays.equals(Files.readAllBytes(now.toPath()), bytes.get(move.getKey()))
                    || Math.abs(now.lastModified() - PAST) > 2000L) {
                return false;
            }
        }
        return true;
    }

    /** Starts the migration again: nothing to do, every file with the same bytes and date, no new copy. */
    private static void secondStart(BiConsumer<String, Boolean> expect, String what, File dir) throws IOException {
        Map<String, String> before = snapshot(dir);
        List<String> done = DataFiles.migrate(dir, LOG);
        expect.accept("data files: " + what + ", a second start changes nothing",
                done.isEmpty() && snapshot(dir).equals(before));
    }

    private static Map<String, String> snapshot(File dir) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(dir.toPath())) {
            for (Path path : (Iterable<Path>) files::iterator) {
                if (Files.isRegularFile(path)) {
                    out.put(dir.toPath().relativize(path).toString().replace('\\', '/'),
                            new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1) + "@"
                                    + Files.getLastModifiedTime(path).toMillis());
                }
            }
        }
        return out;
    }
}
