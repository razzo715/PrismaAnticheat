package dev.prisma.ac.log;

import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.util.Durations;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The staff's punishments without a platform: the preset reasons, messages and options of {@code punishments.yml},
 * the per-player history of {@code punishment-history.yml} (repeat offences, "why am I banned") and the line in
 * {@code punishments.log}. Same files and same layout as the Bukkit plugin's staff/StaffPunishments, so a server
 * that moves between Paper and Fabric keeps them. The platform bans, kicks and sends the messages.
 *
 * Main thread only.
 */
public final class PunishmentRecords {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** A history entry. {@code revoked}: a ban lifted with unban, it no longer counts for repeat offences. */
    public record Entry(long when, String staff, String type, String duration, String reasonId, String reason,
                        boolean revoked) {
    }

    private final File reasonsFile;
    private final File historyFile;
    private final File logFile;
    private final Logger logger;
    private Map<String, Object> options = new LinkedHashMap<>();
    private Map<String, Object> defaults = new LinkedHashMap<>();
    private Map<String, Object> history = new LinkedHashMap<>();
    private final Map<String, PunishReason> reasons = new LinkedHashMap<>();
    /** The history file could not be read: it is not rewritten, otherwise every entry would be lost. */
    private boolean historyReadOnly;

    public PunishmentRecords(File folder, Logger logger) {
        this.reasonsFile = DataFiles.pick(folder, DataFiles.PUNISHMENTS);
        this.historyFile = DataFiles.pick(folder, DataFiles.PUNISHMENT_HISTORY);
        this.logFile = new File(folder, "punishments.log");
        this.logger = logger;
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    /** Reads the reasons and the history; {@code jarDefaults}: the default punishments.yml, for missing keys. */
    public void load(InputStream jarDefaults) {
        if (jarDefaults != null) {
            try (Reader in = new InputStreamReader(jarDefaults, StandardCharsets.UTF_8)) {
                defaults = asMap(yaml().load(in));
            } catch (Exception broken) {
                defaults = new LinkedHashMap<>();
            }
        }
        Map<String, Object> loaded = reasonsFile.isFile() ? read(reasonsFile, DataFiles.Kind.REASONS) : null;
        options = loaded != null ? loaded : new LinkedHashMap<>(defaults);
        reasons.clear();
        Map<String, Object> section = asMap(get(options, "reasons"));
        if (section.isEmpty()) {
            section = asMap(get(defaults, "reasons"));
        }
        for (Map.Entry<String, Object> e : section.entrySet()) {
            Map<String, Object> r = asMap(e.getValue());
            if (r.isEmpty()) {
                continue;
            }
            String id = e.getKey();
            PunishReason reason = new PunishReason(id.toLowerCase(Locale.ROOT), text(r, "name", id),
                    PunishReason.Type.parse(text(r, "type", "BAN")), text(r, "durations", ""),
                    text(r, "reason", text(r, "name", id)), text(r, "icon", "PAPER"));
            if (reason.hasInvalidDurations()) {
                logger.warning(reasonsFile.getName() + Lang.t(": il motivo '", ": the reason '") + id
                        + Lang.t("' ha durate non valide: uso 7d, 30d, perm finche' non le correggi.",
                        "' has invalid durations: using 7d, 30d, perm until you fix them."));
            }
            reasons.put(reason.getId(), reason);
        }
        if (historyFile.isFile()) {
            Map<String, Object> h = read(historyFile, DataFiles.Kind.HISTORY);
            historyReadOnly = h == null;
            history = h == null ? new LinkedHashMap<>() : h;
        } else {
            historyReadOnly = false;
            history = new LinkedHashMap<>();
        }
    }

    /**
     * A YAML file as a map, the keys of older builds under their new names; null (and a copy of the file) if it is
     * broken, so that it is not rewritten.
     */
    private Map<String, Object> read(File source, DataFiles.Kind kind) {
        try (Reader in = Files.newBufferedReader(source.toPath(), StandardCharsets.UTF_8)) {
            Object root = yaml().load(in);
            if (root instanceof Map<?, ?> map) {
                DataFiles.upgrade(kind, map);
            }
            return root == null ? new LinkedHashMap<>() : asMap(root);
        } catch (Exception error) {
            File copy = new File(source.getParentFile(), source.getName() + DataFiles.BROKEN + System.currentTimeMillis());
            try {
                Files.copy(source.toPath(), copy.toPath());
            } catch (IOException ignored) {
                // the copy is only a courtesy
            }
            logger.severe(Lang.t("Non riesco a leggere ", "Cannot read ") + source.getName() + ": " + error.getMessage());
            logger.severe(Lang.t("Il file NON verra' riscritto finche' non lo correggi (copia: ",
                    "The file will NOT be rewritten until you fix it (copy: ") + copy.getName() + ").");
            return null;
        }
    }

    private void saveHistory() {
        if (historyReadOnly) {
            logger.warning(historyFile.getName() + Lang.t(" non salvato: al caricamento era rotto (vedi sopra).",
                    " not saved: it was broken when loaded (see above)."));
            return;
        }
        try (Writer out = Files.newBufferedWriter(historyFile.toPath(), StandardCharsets.UTF_8)) {
            yaml().dump(history, out);
        } catch (IOException error) {
            logger.warning(Lang.t("Non riesco a salvare ", "Cannot save ") + historyFile.getName() + ": " + error.getMessage());
        }
    }

    private static Yaml yaml() {
        DumperOptions dump = new DumperOptions();
        dump.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dump.setIndent(2);
        dump.setWidth(4096);
        return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(dump), dump);
    }

    // ------------------------------------------------------------------
    // Reasons and options
    // ------------------------------------------------------------------

    public Collection<PunishReason> reasons() {
        return Collections.unmodifiableCollection(reasons.values());
    }

    /** The exact id first, then its other name ({@link PunishReason#aliasOf}). */
    public PunishReason reason(String id) {
        return PunishReason.find(reasons, id);
    }

    /** A text of the {@code messages} section (the default file's when the server's one is from an older version). */
    public String message(String key) {
        Object value = get(options, "messages." + key);
        if (value == null) {
            value = get(defaults, "messages." + key);
        }
        return value == null ? "" : String.valueOf(value);
    }

    public boolean isPublicBroadcast() {
        return bool("public-broadcast");
    }

    public boolean isExternalCommands() {
        return bool("external-commands.enabled");
    }

    public String externalCommand(String key) {
        Object value = get(options, "external-commands." + key);
        if (value == null) {
            value = get(defaults, "external-commands." + key);
        }
        return value == null ? "" : String.valueOf(value);
    }

    private boolean bool(String path) {
        Object value = get(options, path);
        if (value == null) {
            value = get(defaults, path);
        }
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value));
    }

    /** The screen shown to whoever gets banned (with {@code &} colors, {@code |} = new line, as in the file). */
    public String banScreen(String reason, String duration, long expiresAt, String staff) {
        String text = message("ban-screen")
                .replace("%reason%", reason)
                .replace("%duration%", duration)
                .replace("%expires%", expiresAt > 0L ? Durations.date(expiresAt) : Lang.t("mai", "never"))
                .replace("%staff%", staff);
        String appeal = message("appeal");
        if (!appeal.isBlank()) {
            text = text + "||" + appeal;
        }
        return text.replace("|", "\n");
    }

    // ------------------------------------------------------------------
    // History
    // ------------------------------------------------------------------

    /**
     * The history key of a player: the UUID when it is known (online now, or seen before), so that whoever
     * changes name keeps the history and whoever takes an old name does not inherit it; otherwise the name.
     *
     * @param online the UUID if the player is online, otherwise null
     */
    public String key(String name, UUID online) {
        if (online != null) {
            remember(name, online);
            set(history, "_names." + nameKey(name), online.toString());
            return online.toString();
        }
        Object known = get(history, "_names." + nameKey(name));
        return known != null ? String.valueOf(known) : DataFiles.ORPHAN + nameKey(name);
    }

    /** The UUID of a name if the history knows it; null otherwise. Never asks Mojang. */
    public UUID knownUuid(String name) {
        Object known = get(history, "_names." + nameKey(name));
        if (known == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(known));
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    /** On join: the name belongs to this UUID now; entries given to the name before move to the UUID. */
    public void remember(String name, UUID uuid) {
        String nameKey = nameKey(name);
        String id = uuid.toString();
        Object current = get(history, "_names." + nameKey);
        if (id.equals(current)) {
            return;
        }
        boolean hasOwn = get(history, "players." + id) != null;
        boolean hasOrphan = get(history, "players." + DataFiles.ORPHAN + nameKey) != null;
        if (current == null && !hasOwn && !hasOrphan) {
            return; // never punished and the name is free: nothing to remember
        }
        set(history, "_names." + nameKey, id);
        List<Object> pending = asList(get(history, "players." + DataFiles.ORPHAN + nameKey + ".entries"));
        if (!pending.isEmpty()) {
            List<Object> merged = new ArrayList<>(asList(get(history, "players." + id + ".entries")));
            merged.addAll(pending);
            set(history, "players." + id + ".entries", merged);
            asMap(history.get("players")).remove(DataFiles.ORPHAN + nameKey);
        }
        if (hasOwn || hasOrphan) {
            set(history, "players." + id + ".name", name);
        }
        saveHistory();
    }

    public List<Entry> history(String key) {
        List<Entry> list = new ArrayList<>();
        for (Object item : asList(get(history, "players." + key + ".entries"))) {
            Map<String, Object> map = asMap(item);
            Object when = map.get("when");
            list.add(new Entry(when instanceof Number n ? n.longValue() : 0L, String.valueOf(map.get("staff")),
                    String.valueOf(map.get("type")), String.valueOf(map.get("duration")),
                    String.valueOf(map.get("reasonId")), String.valueOf(map.get("reason")),
                    Boolean.TRUE.equals(map.get("revoked"))));
        }
        return list;
    }

    /** How many times the player was already punished for this reason (lifted bans excluded). */
    public int countFor(String key, String reasonId) {
        int count = 0;
        for (Entry entry : history(key)) {
            if (!entry.revoked() && reasonId.equalsIgnoreCase(entry.reasonId())) {
                count++;
            }
        }
        return count;
    }

    /** The duration this reason would have now for this player (repeat offences). */
    public long nextDuration(String key, PunishReason reason) {
        return reason.durationFor(countFor(key, reason.getId()));
    }

    /**
     * Writes a punishment in the history and in punishments.log.
     *
     * @param type BAN, KICK, WARNING or UNBAN
     */
    public void record(String key, String name, String staff, String type, String duration, String reasonId,
                       String reason) {
        String path = "players." + key;
        List<Object> list = new ArrayList<>(asList(get(history, path + ".entries")));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("when", System.currentTimeMillis());
        entry.put("staff", staff);
        entry.put("type", type);
        entry.put("duration", duration);
        entry.put("reasonId", reasonId == null ? DataFiles.CUSTOM_REASON : reasonId);
        entry.put("reason", reason);
        list.add(entry);
        set(history, path + ".name", name);
        set(history, path + ".entries", list);
        saveHistory();
        appendLog(LocalDateTime.now().format(STAMP) + " | " + name + " | " + type + " " + duration + " | " + reason
                + " | staff=" + staff);
    }

    /** A lifted ban no longer counts for repeat offences: if it was a mistake the next one is not "30 days". */
    public void revokeLastBan(String key) {
        String path = "players." + key + ".entries";
        List<Object> list = new ArrayList<>(asList(get(history, path)));
        for (int i = list.size() - 1; i >= 0; i--) {
            Map<String, Object> map = asMap(list.get(i));
            if ("BAN".equals(String.valueOf(map.get("type"))) && !Boolean.TRUE.equals(map.get("revoked"))) {
                Map<String, Object> copy = new LinkedHashMap<>(map);
                copy.put("revoked", true);
                list.set(i, copy);
                set(history, path, list);
                saveHistory();
                return;
            }
        }
    }

    private void appendLog(String line) {
        try {
            Files.writeString(logFile.toPath(), line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) {
            logger.warning(Lang.t("Non riesco a scrivere punishments.log: ", "Cannot write punishments.log: ")
                    + error.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Nested maps ("a.b.c" paths, like Bukkit's configuration)
    // ------------------------------------------------------------------

    static String nameKey(String name) {
        return name.toLowerCase(Locale.ROOT).replace('.', '_');
    }

    private static Object get(Map<String, Object> root, String path) {
        Object node = root;
        for (String part : path.split("\\.")) {
            if (!(node instanceof Map<?, ?> map)) {
                return null;
            }
            node = map.get(part);
        }
        return node;
    }

    @SuppressWarnings("unchecked")
    private static void set(Map<String, Object> root, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> node = root;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = node.get(parts[i]);
            if (!(next instanceof Map)) {
                next = new LinkedHashMap<String, Object>();
                node.put(parts[i], next);
            }
            node = (Map<String, Object>) next;
        }
        node.put(parts[parts.length - 1], value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            // keep the same instance when it already has String keys, so that set() changes the real tree
            return map.keySet().stream().allMatch(k -> k instanceof String) ? (Map<String, Object>) map : out;
        }
        return new LinkedHashMap<>();
    }

    private static List<Object> asList(Object value) {
        return value instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
    }

    private static String text(Map<String, Object> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null ? fallback : String.valueOf(value);
    }
}
