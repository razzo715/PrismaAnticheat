package dev.prisma.ac.log;

import dev.prisma.ac.gui.Lang;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The files PrismaAC keeps in its folder (Paper: plugins/PrismaAC, Fabric: config/prismaac), and their move from the
 * Italian names and keys of older builds.
 *
 * <p>{@link #migrate} runs at startup, before any service reads a file. For every old file whose new one does not
 * exist yet:
 * <ul>
 *   <li>a log or text file moves to its new name: its content does not change;</li>
 *   <li>a YAML file whose keys changed is written under its new name, and the old one stays next to it as
 *       {@code <old>.old};</li>
 *   <li>banwave.yml and account-ip.yml keep their names: they are rewritten in place after a {@code .old} copy.</li>
 * </ul>
 * When the new file exists nothing is touched (one line in the log if the old one is there too), so a second start
 * does nothing.
 *
 * <p>The same key tables ({@link #upgrade}) apply when a service reads a file that still has old keys (a part pasted
 * by hand, a file the migration had to leave): the old keys are read, and the next save writes the new ones.
 */
public final class DataFiles {

    public static final String PUNISHMENTS = "punishments.yml";
    public static final String PUNISHMENT_HISTORY = "punishment-history.yml";
    public static final String WATCHLIST = "watchlist.yml";
    public static final String BANWAVE = "banwave.yml";
    public static final String ALTS = "account-ip.yml";
    public static final String CHANNELS_LOG = "channels.log";
    public static final String CHANNEL_STATS = "channel-stats.txt";
    public static final String FLAGS = "flags";
    public static final String FLAG_NAMES = "names.txt";
    public static final String VERDICTS = "verdicts.log";
    public static final String FALSE_POSITIVES = "false-positives.log";
    public static final String REPORTS = "reports.log";
    public static final String CONFIG_CHANGES = "config-changes.log";
    public static final String STAFF_ACTIONS = "staff-actions.log";
    /** The label of the watched players' recordings ({@code records/watched_*.csv}). */
    public static final String WATCHED_LABEL = "watched";
    /** The same label in older builds: those recordings keep their names. */
    public static final String OLD_WATCHED_LABEL = "sorvegliato";
    /** The suffix of the copy of a YAML file that could not be read ({@code <file>.broken-<time>}). */
    public static final String BROKEN = ".broken-";
    /** The reason id of a punishment given without a preset reason. */
    public static final String CUSTOM_REASON = "custom";
    /** The same id in the history of older builds. */
    public static final String OLD_CUSTOM_REASON = "personalizzato";

    /** The YAML files whose keys changed: the name, and the old name (null: the same). */
    public enum Kind {
        REASONS(PUNISHMENTS, "punizioni.yml"),
        HISTORY(PUNISHMENT_HISTORY, "storico.yml"),
        WATCHED(WATCHLIST, "sorvegliati.yml"),
        WAVE(BANWAVE, null),
        ALT_ACCOUNTS(ALTS, null);

        private final String fileName;
        private final String oldName;

        Kind(String fileName, String oldName) {
            this.fileName = fileName;
            this.oldName = oldName;
        }

        public String fileName() {
            return fileName;
        }

        public String oldName() {
            return oldName;
        }
    }

    /** New name -> old name, for {@link #pick}; the files move inside their folder. */
    private static final Map<String, String> OLD_NAMES = new LinkedHashMap<>();
    /** The files that only change name, with their path from the data folder: old, new. */
    private static final String[][] MOVES = {
            {"canali.log", CHANNELS_LOG},
            {"canali.log.1", CHANNELS_LOG + ".1"},
            {"canali-statistiche.txt", CHANNEL_STATS},
            {FLAGS + "/nomi.txt", FLAGS + "/" + FLAG_NAMES},
            {FLAGS + "/verdetti.log", FLAGS + "/" + VERDICTS},
            {FLAGS + "/falsi-positivi.log", FLAGS + "/" + FALSE_POSITIVES},
            {FLAGS + "/segnalazioni.log", FLAGS + "/" + REPORTS},
            {"modifiche-config.log", CONFIG_CHANGES},
            {"staff-azioni.log", STAFF_ACTIONS},
    };

    static {
        for (Kind kind : Kind.values()) {
            if (kind.oldName != null) {
                OLD_NAMES.put(kind.fileName, kind.oldName);
            }
        }
        for (String[] move : MOVES) {
            OLD_NAMES.put(move[1].substring(move[1].lastIndexOf('/') + 1), move[0].substring(move[0].lastIndexOf('/') + 1));
        }
    }

    // ------------------------------------------------------------------
    // Key tables: old, new (the order matters: "durate" wins over the older "durata", as the old readers did)
    // ------------------------------------------------------------------

    private static final String[] REASONS_TOP = {"motivi", "reasons", "messaggi", "messages",
            "annuncio-pubblico", "public-broadcast", "comandi-esterni", "external-commands"};
    private static final String[] REASON_FIELDS = {"nome", "name", "tipo", "type", "durate", "durations",
            "durata", "durations", "motivo", "reason", "icona", "icon"};
    private static final String[] MESSAGES = {"schermata-ban", "ban-screen", "schermata-kick", "kick-screen",
            "avviso", "warning", "ricorso", "appeal", "pubblico", "public"};
    private static final String[] EXTERNAL_COMMANDS = {"attivi", "enabled"};
    private static final String[] HISTORY_TOP = {"_nomi", "_names", "giocatori", "players"};
    private static final String[] HISTORY_PLAYER = {"nome", "name", "voci", "entries"};
    private static final String[] HISTORY_ENTRY = {"quando", "when", "tipo", "type", "durata", "duration",
            "motivoId", "reasonId", "motivo", "reason", "annullato", "revoked"};
    /** An orphan entry of the history: a name never seen with its UUID. */
    private static final String OLD_ORPHAN = "nome-";
    public static final String ORPHAN = "name-";
    private static final String[] WAVE_TOP = {"prossima", "next", "ogni", "everyMinutes", "accesa", "enabled",
            "coda", "queue"};
    private static final String[] WAVE_ENTRY = {"nome", "name", "tipo", "kind", "motivo", "reasonId", "testo", "text",
            "durata", "duration", "comando", "command", "da", "by", "quando", "when"};
    private static final String[] WATCHED_TOP = {"sorvegliati", "watched", "esclusi", "dismissed"};
    private static final String[] WATCHED_ENTRY = {"nome", "name", "da", "by", "motivo", "reason", "dal", "since"};
    private static final String[] ALTS_TOP = {"sale", "salt", "impronte", "fingerprints"};
    private static final String[] ALTS_ACCOUNT = {"nome", "name", "visto", "seen"};

    /** Words of the old default punizioni.yml header (it explains the Italian keys): that header is replaced. */
    private static final Pattern OLD_HEADER = Pattern.compile("\\b(motivi|durate|icona|storico\\.yml)\\b");
    /** A plain "key: value" line of punishments.yml. */
    private static final Pattern KEY_LINE = Pattern.compile("^(\\s*)([A-Za-z0-9_][A-Za-z0-9_.-]*):((?:\\s.*)?)$");
    /** The value of an old warning type, with its quotes and comment. */
    private static final Pattern WARNING_VALUE = Pattern.compile("^(\\s*[\"']?)(?i:avviso)([\"']?\\s*(?:#.*)?)$");

    private DataFiles() {
    }

    /**
     * The file to read or write: its new name, or the old one while only the old one exists (the migration could not
     * move it). {@code folder} is the folder the file lives in.
     */
    public static File pick(File folder, String name) {
        File file = new File(folder, name);
        String oldName = OLD_NAMES.get(name);
        if (oldName == null || file.exists()) {
            return file;
        }
        File old = new File(folder, oldName);
        return old.exists() ? old : file;
    }

    // ------------------------------------------------------------------
    // Migration
    // ------------------------------------------------------------------

    /**
     * Moves the files of older builds to their new names and keys (see the class comment). Call it before any
     * service reads its file.
     *
     * @return what changed, one line per file (empty: nothing to do)
     */
    public static List<String> migrate(File folder, Logger logger) {
        List<String> done = new ArrayList<>();
        if (folder == null || !folder.isDirectory()) {
            return done;
        }
        reasons(folder, logger, done);
        renamed(folder, Kind.HISTORY, logger, done);
        renamed(folder, Kind.WATCHED, logger, done);
        inPlace(folder, Kind.WAVE, logger, done);
        inPlace(folder, Kind.ALT_ACCOUNTS, logger, done);
        for (String[] move : MOVES) {
            move(folder, move[0], move[1], logger, done);
        }
        if (!done.isEmpty()) {
            logger.info(Lang.t("File dei dati con i nomi nuovi (inglesi): ", "Data files under their new (English) names: ")
                    + String.join(", ", done));
        }
        return done;
    }

    /** punizioni.yml, edited by hand: renamed line by line, so the comments, the order and the line ends stay. */
    private static void reasons(File folder, Logger logger, List<String> done) {
        File old = new File(folder, Kind.REASONS.oldName);
        File target = new File(folder, Kind.REASONS.fileName);
        if (!old.isFile() || leave(old, target, logger)) {
            return;
        }
        String text;
        Object root;
        try {
            text = Files.readString(old.toPath(), StandardCharsets.UTF_8);
            root = yaml().load(text);
        } catch (IOException | RuntimeException unreadable) {
            unreadable(old, unreadable, logger);
            return;
        }
        String upgraded = upgradeReasonsText(text, jarHeader(PUNISHMENTS));
        boolean comments = upgraded != null;
        if (upgraded == null) {
            Map<Object, Object> map = root instanceof Map ? cast(root) : new LinkedHashMap<>();
            upgrade(Kind.REASONS, map);
            upgraded = yaml().dump(map);
        }
        String backup = write(target, upgraded, old, logger);
        if (backup == null) {
            return;
        }
        done.add(old.getName() + " -> " + target.getName() + " (" + Lang.t("copia: ", "copy: ") + backup + ")");
        if (!comments) {
            logger.warning(target.getName() + Lang.t(": riscritto senza i commenti di ", ": written without the comments of ")
                    + old.getName() + Lang.t(" (sono in ", " (they are in ") + backup + ").");
        }
    }

    /** A YAML file that changes name and keys (the history, the watchlist): written by the plugin, no comments. */
    private static void renamed(File folder, Kind kind, Logger logger, List<String> done) {
        File old = new File(folder, kind.oldName);
        File target = new File(folder, kind.fileName);
        if (!old.isFile() || leave(old, target, logger)) {
            return;
        }
        String text;
        Object root;
        try {
            text = Files.readString(old.toPath(), StandardCharsets.UTF_8);
            root = yaml().load(text);
        } catch (IOException | RuntimeException unreadable) {
            unreadable(old, unreadable, logger);
            return;
        }
        if (root instanceof Map) {
            Map<Object, Object> map = cast(root);
            if (upgrade(kind, map)) {
                text = yaml().dump(map);
            }
        }
        String backup = write(target, text, old, logger);
        if (backup != null) {
            done.add(old.getName() + " -> " + target.getName() + " (" + Lang.t("copia: ", "copy: ") + backup + ")");
        }
    }

    /** banwave.yml and account-ip.yml: same name, the keys renamed in place after a copy. */
    private static void inPlace(File folder, Kind kind, Logger logger, List<String> done) {
        File file = new File(folder, kind.fileName);
        if (!file.isFile()) {
            return;
        }
        Map<Object, Object> map;
        try {
            Object root = yaml().load(Files.readString(file.toPath(), StandardCharsets.UTF_8));
            if (!(root instanceof Map)) {
                return;
            }
            map = cast(root);
        } catch (IOException | RuntimeException unreadable) {
            // the service reports it, and does not rewrite the file
            return;
        }
        if (!upgrade(kind, map)) {
            return;
        }
        File copy = backupFile(file);
        try {
            Files.copy(file.toPath(), copy.toPath());
        } catch (IOException failed) {
            logger.warning(Lang.t("Non riesco a copiare ", "Cannot copy ") + file.getName() + Lang.t(" prima di aggiornarlo: resta com'e' (", " before updating it: it stays as it is (") + failed.getMessage() + ").");
            return;
        }
        if (replace(file, yaml().dump(map), logger)) {
            done.add(file.getName() + " (" + Lang.t("chiavi nuove, copia: ", "new keys, copy: ") + copy.getName() + ")");
        }
    }

    private static void move(File folder, String oldPath, String newPath, Logger logger, List<String> done) {
        File old = new File(folder, oldPath);
        File target = new File(folder, newPath);
        if (!old.exists() || leave(old, target, logger)) {
            return;
        }
        try {
            Files.move(old.toPath(), target.toPath());
            done.add(oldPath + " -> " + newPath);
        } catch (IOException failed) {
            logger.warning(Lang.t("Non riesco a rinominare ", "Cannot rename ") + oldPath + " -> " + newPath + ": "
                    + failed.getMessage() + Lang.t(" (si continua a usare il vecchio)", " (the old one stays in use)"));
        }
    }

    /** True (leave both as they are) when the new file exists; a warning when the old one is there too. */
    private static boolean leave(File old, File target, Logger logger) {
        if (!target.exists()) {
            return false;
        }
        logger.warning(Lang.t("Ci sono sia ", "Both ") + old.getName() + Lang.t(" che ", " and ") + target.getName()
                + Lang.t(": uso ", " exist: using ") + target.getName() + Lang.t(", l'altro resta com'e'.", ", the other one stays as it is."));
        return true;
    }

    private static void unreadable(File old, Exception error, Logger logger) {
        logger.warning(old.getName() + Lang.t(" illeggibile, resta com'e' e si legge col suo nome: ", " unreadable: it stays as it is and is read under its name: ")
                + error.getMessage());
    }

    /**
     * Writes the new file (first to a temporary one, then moved in place) and renames the old one to its copy.
     *
     * @return the copy's name, or null if nothing was done
     */
    private static String write(File target, String text, File old, Logger logger) {
        if (!replace(target, text, logger)) {
            return null;
        }
        File copy = backupFile(old);
        try {
            Files.move(old.toPath(), copy.toPath());
            return copy.getName();
        } catch (IOException failed) {
            // the old file stays under its name: the next start finds both and leaves them
            logger.warning(Lang.t("Non riesco a rinominare ", "Cannot rename ") + old.getName() + " -> " + copy.getName()
                    + ": " + failed.getMessage());
            return old.getName();
        }
    }

    private static boolean replace(File file, String text, Logger logger) {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            Files.write(tmp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException noAtomic) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException failed) {
            logger.warning(Lang.t("Non riesco a scrivere ", "Cannot write ") + file.getName() + ": " + failed.getMessage());
            tmp.delete();
            return false;
        }
    }

    /** {@code <name>.old}, or {@code <name>.old-<time>} when that one exists already. */
    private static File backupFile(File file) {
        File copy = new File(file.getParentFile(), file.getName() + ".old");
        return copy.exists() ? new File(file.getParentFile(), file.getName() + ".old-" + System.currentTimeMillis()) : copy;
    }

    /** The leading comments of a file in the jar (its header), or null. */
    private static String jarHeader(String resource) {
        try (InputStream in = DataFiles.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            String[] lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\r?\n", -1);
            int end = 0;
            while (end < lines.length && (lines[end].isBlank() || lines[end].trim().startsWith("#"))) {
                end++;
            }
            return String.join("\n", Arrays.asList(lines).subList(0, end));
        } catch (IOException | RuntimeException broken) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Old keys
    // ------------------------------------------------------------------

    /**
     * A file's text with its old keys and values renamed, or null when it has none or cannot be read (the
     * caller's own reader then reports it). For the readers that take a text (Bukkit's YamlConfiguration).
     */
    public static String upgradeText(Kind kind, String text) {
        Object root;
        try {
            root = yaml().load(text);
        } catch (RuntimeException unreadable) {
            return null;
        }
        if (!(root instanceof Map)) {
            return null;
        }
        Map<Object, Object> map = cast(root);
        return upgrade(kind, map) ? yaml().dump(map) : null;
    }

    /**
     * Renames the old keys and values of a file of this kind, in place and keeping the order. A key whose new name
     * is already there stays as it is (the new one is read).
     *
     * @return true if something changed
     */
    public static boolean upgrade(Kind kind, Map<?, ?> rawRoot) {
        Map<Object, Object> root = cast(rawRoot);
        boolean changed = false;
        switch (kind) {
            case REASONS -> {
                changed |= rename(root, REASONS_TOP);
                for (Map<Object, Object> reason : maps(root.get("reasons"))) {
                    changed |= rename(reason, REASON_FIELDS);
                    changed |= value(reason, "type", "AVVISO", "WARNING");
                }
                Object messages = root.get("messages");
                if (messages instanceof Map) {
                    changed |= rename(cast(messages), MESSAGES);
                }
                Object external = root.get("external-commands");
                if (external instanceof Map) {
                    changed |= rename(cast(external), EXTERNAL_COMMANDS);
                }
            }
            case HISTORY -> {
                changed |= rename(root, HISTORY_TOP);
                Object players = root.get("players");
                if (players instanceof Map) {
                    Map<Object, Object> byKey = cast(players);
                    changed |= orphans(byKey);
                    for (Map<Object, Object> player : maps(byKey)) {
                        changed |= rename(player, HISTORY_PLAYER);
                        if (player.get("entries") instanceof List<?> entries) {
                            for (Object item : entries) {
                                if (item instanceof Map) {
                                    Map<Object, Object> entry = cast(item);
                                    changed |= rename(entry, HISTORY_ENTRY);
                                    changed |= value(entry, "type", "AVVISO", "WARNING");
                                    changed |= value(entry, "reasonId", OLD_CUSTOM_REASON, CUSTOM_REASON);
                                }
                            }
                        }
                    }
                }
            }
            case WATCHED -> {
                changed |= rename(root, WATCHED_TOP);
                for (Map<Object, Object> entry : maps(root.get("watched"))) {
                    changed |= rename(entry, WATCHED_ENTRY);
                    changed |= value(entry, "by", "segnalazioni", "reports");
                }
            }
            case WAVE -> {
                changed |= rename(root, WAVE_TOP);
                for (Map<Object, Object> entry : maps(root.get("queue"))) {
                    changed |= rename(entry, WAVE_ENTRY);
                    changed |= value(entry, "kind", "MOTIVO", "REASON");
                    changed |= value(entry, "kind", "COMANDO", "COMMAND");
                }
            }
            case ALT_ACCOUNTS -> {
                changed |= rename(root, ALTS_TOP);
                for (Map<Object, Object> accounts : maps(root.get("fingerprints"))) {
                    for (Map<Object, Object> account : maps(accounts)) {
                        changed |= rename(account, ALTS_ACCOUNT);
                    }
                }
            }
        }
        return changed;
    }

    /** History entries given to a name ("nome-steve" -> "name-steve"). */
    private static boolean orphans(Map<Object, Object> players) {
        List<String> pairs = new ArrayList<>();
        for (Object key : players.keySet()) {
            if (key instanceof String s && s.startsWith(OLD_ORPHAN)) {
                pairs.add(s);
                pairs.add(ORPHAN + s.substring(OLD_ORPHAN.length()));
            }
        }
        return !pairs.isEmpty() && rename(players, pairs.toArray(new String[0]));
    }

    /** Renames keys (pairs old, new) keeping the order; a key whose new name exists stays. */
    private static boolean rename(Map<Object, Object> map, String... pairs) {
        boolean any = false;
        for (int i = 0; i < pairs.length; i += 2) {
            if (map.containsKey(pairs[i]) && !map.containsKey(pairs[i + 1])) {
                any = true;
                break;
            }
        }
        if (!any) {
            return false;
        }
        Map<Object, Object> copy = new LinkedHashMap<>(map);
        map.clear();
        for (Map.Entry<Object, Object> e : copy.entrySet()) {
            Object key = e.getKey();
            for (int i = 0; i < pairs.length; i += 2) {
                if (pairs[i].equals(key) && !copy.containsKey(pairs[i + 1]) && !map.containsKey(pairs[i + 1])) {
                    key = pairs[i + 1];
                    break;
                }
            }
            map.put(key, e.getValue());
        }
        return true;
    }

    /** An old value (any case) replaced by the new one. */
    private static boolean value(Map<Object, Object> map, String key, String oldValue, String newValue) {
        if (map.get(key) instanceof String s && s.trim().equalsIgnoreCase(oldValue)) {
            map.put(key, newValue);
            return true;
        }
        return false;
    }

    private static List<Map<Object, Object>> maps(Object section) {
        List<Map<Object, Object>> out = new ArrayList<>();
        if (section instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                if (value instanceof Map) {
                    out.add(cast(value));
                }
            }
        }
        return out;
    }

    /**
     * punizioni.yml renamed line by line: comments, order, quotes and line ends stay; the old default header (it
     * explains the Italian keys) becomes the jar's. Null when the result does not read back as the same file with
     * the new keys (a quoted key, a block of text that looks like keys...): the caller writes it with the YAML
     * library instead.
     */
    static String upgradeReasonsText(String text, String newHeader) {
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = text.split("\r?\n", -1);
        List<String> out = new ArrayList<>();
        int body = 0;
        while (body < lines.length && (lines[body].isBlank() || lines[body].trim().startsWith("#"))) {
            body++;
        }
        String head = String.join("\n", Arrays.asList(lines).subList(0, body));
        if (newHeader != null && body < lines.length && OLD_HEADER.matcher(head).find()) {
            out.addAll(Arrays.asList(newHeader.split("\n", -1)));
        } else {
            out.addAll(Arrays.asList(lines).subList(0, body));
        }
        List<Integer> indents = new ArrayList<>();
        List<String> path = new ArrayList<>();
        for (int n = body; n < lines.length; n++) {
            String line = lines[n];
            Matcher m = KEY_LINE.matcher(line);
            if (line.isBlank() || line.trim().startsWith("#") || !m.matches()) {
                out.add(line);
                continue;
            }
            int indent = m.group(1).length();
            while (!indents.isEmpty() && indents.get(indents.size() - 1) >= indent) {
                indents.remove(indents.size() - 1);
                path.remove(path.size() - 1);
            }
            String key = newKey(path, m.group(2));
            String rest = m.group(3);
            if (key.equals("type") && path.size() == 2 && path.get(0).equals("reasons")) {
                Matcher v = WARNING_VALUE.matcher(rest);
                if (v.matches()) {
                    rest = v.group(1) + "WARNING" + v.group(2);
                }
            }
            indents.add(indent);
            path.add(key);
            out.add(m.group(1) + key + ":" + rest);
        }
        String result = String.join(eol, out);
        try {
            Object before = yaml().load(text);
            Object after = yaml().load(result);
            Map<Object, Object> expected = before instanceof Map ? cast(before) : new LinkedHashMap<>();
            upgrade(Kind.REASONS, expected);
            Map<Object, Object> got = after instanceof Map ? cast(after) : new LinkedHashMap<>();
            return expected.equals(got) ? result : null;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** The new name of a key of punishments.yml at this place (the parents' new names). */
    private static String newKey(List<String> parents, String key) {
        String[] table = switch (parents.size()) {
            case 0 -> REASONS_TOP;
            case 1 -> parents.get(0).equals("messages") ? MESSAGES
                    : parents.get(0).equals("external-commands") ? EXTERNAL_COMMANDS : null;
            case 2 -> parents.get(0).equals("reasons") ? REASON_FIELDS : null;
            default -> null;
        };
        if (table != null) {
            for (int i = 0; i < table.length; i += 2) {
                if (table[i].equals(key)) {
                    return table[i + 1];
                }
            }
        }
        return key;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> cast(Object map) {
        return (Map<Object, Object>) map;
    }

    private static Yaml yaml() {
        DumperOptions dump = new DumperOptions();
        dump.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dump.setIndent(2);
        dump.setWidth(4096);
        return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(dump), dump);
    }
}
