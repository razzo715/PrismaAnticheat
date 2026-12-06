package dev.prisma.ac.staff;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The banwave queue: who will be banned in the next wave, and with what.
 * Data only (no server): it is tested on the bench without Bukkit running.
 *
 * A player is there at most once (same UUID or same name): the
 * first reason stays, the later ones are not queued.
 */
public final class BanwaveQueue {

    /** What to do at the wave. */
    public enum Kind {
        /** a reason from punizioni.yml (duration according to repeat offenses) */
        MOTIVO,
        /** ban with fixed text and duration */
        BAN,
        /** a command (a ladder step with another ban plugin) */
        COMANDO;

        static Kind parse(String raw) {
            try {
                return raw == null ? BAN : valueOf(raw.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException error) {
                return BAN;
            }
        }
    }

    public static final class Entry {
        private final UUID uuid;
        private final String name;
        private final Kind kind;
        private final String reasonId;
        private final String text;
        private final long duration;
        private final String command;
        private final String source;
        private final long added;

        public Entry(UUID uuid, String name, Kind kind, String reasonId, String text, long duration,
                     String command, String source, long added) {
            this.uuid = uuid;
            this.name = name;
            this.kind = kind;
            this.reasonId = reasonId == null ? "" : reasonId;
            this.text = text == null ? "" : text;
            this.duration = Math.max(0L, duration);
            this.command = command == null ? "" : command;
            this.source = source == null ? "" : source;
            this.added = added;
        }

        /**
         * {@code text} and {@code duration}: the text and the duration it would
         * have had now. They are needed if at the wave the reason no longer exists
         * (never a permanent ban in place of a 7-day one).
         */
        public static Entry reason(UUID uuid, String name, String reasonId, String text, long duration,
                                   String source, long now) {
            return new Entry(uuid, name, Kind.MOTIVO, reasonId, text, duration, "", source, now);
        }

        public static Entry ban(UUID uuid, String name, String text, long duration, String source, long now) {
            return new Entry(uuid, name, Kind.BAN, "", text, duration, "", source, now);
        }

        public static Entry command(UUID uuid, String name, String command, String source, long now) {
            return new Entry(uuid, name, Kind.COMANDO, "", "", 0L, command, source, now);
        }

        public UUID uuid() {
            return uuid;
        }

        public String name() {
            return name;
        }

        public Kind kind() {
            return kind;
        }

        public String reasonId() {
            return reasonId;
        }

        public String text() {
            return text;
        }

        public long duration() {
            return duration;
        }

        public String command() {
            return command;
        }

        public String source() {
            return source;
        }

        public long added() {
            return added;
        }
    }

    private final Map<UUID, Entry> entries = new LinkedHashMap<>();

    /** @return false if that player (UUID or name) is already queued. */
    public boolean add(Entry entry) {
        if (entry == null || entry.uuid() == null || entry.name() == null || entry.name().isBlank()) {
            return false;
        }
        if (entries.containsKey(entry.uuid()) || findByName(entry.name()) != null) {
            return false;
        }
        entries.put(entry.uuid(), entry);
        return true;
    }

    public Entry get(UUID uuid) {
        return uuid == null ? null : entries.get(uuid);
    }

    public Entry findByName(String name) {
        if (name == null) {
            return null;
        }
        for (Entry entry : entries.values()) {
            if (entry.name().equalsIgnoreCase(name)) {
                return entry;
            }
        }
        return null;
    }

    public boolean contains(UUID uuid, String name) {
        return get(uuid) != null || findByName(name) != null;
    }

    /** Removes by UUID or by name. @return the removed entry, or null. */
    public Entry remove(UUID uuid, String name) {
        Entry removed = uuid == null ? null : entries.remove(uuid);
        if (removed == null) {
            Entry byName = findByName(name);
            if (byName != null) {
                removed = entries.remove(byName.uuid());
            }
        }
        return removed;
    }

    public List<Entry> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(entries.values()));
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public void clear() {
        entries.clear();
    }

    // ------------------------------------------------------------------
    // File (banwave.yml, section "coda")
    // ------------------------------------------------------------------

    public void save(YamlConfiguration yml) {
        yml.set("coda", null);
        for (Entry e : entries.values()) {
            String base = "coda." + e.uuid();
            yml.set(base + ".nome", e.name());
            yml.set(base + ".tipo", e.kind().name());
            if (!e.reasonId().isEmpty()) {
                yml.set(base + ".motivo", e.reasonId());
            }
            if (!e.text().isEmpty()) {
                yml.set(base + ".testo", e.text());
            }
            if (e.duration() > 0L) {
                yml.set(base + ".durata", e.duration());
            }
            if (!e.command().isEmpty()) {
                yml.set(base + ".comando", e.command());
            }
            yml.set(base + ".da", e.source());
            yml.set(base + ".quando", e.added());
        }
    }

    /** Unreadable entries (wrong UUID, missing name) are skipped. */
    public static BanwaveQueue load(ConfigurationSection root) {
        BanwaveQueue queue = new BanwaveQueue();
        ConfigurationSection section = root == null ? null : root.getConfigurationSection("coda");
        if (section == null) {
            return queue;
        }
        for (String key : section.getKeys(false)) {
            ConfigurationSection s = section.getConfigurationSection(key);
            if (s == null) {
                continue;
            }
            UUID uuid;
            try {
                uuid = UUID.fromString(key);
            } catch (IllegalArgumentException error) {
                continue;
            }
            queue.add(new Entry(uuid, s.getString("nome"), Kind.parse(s.getString("tipo")),
                    s.getString("motivo"), s.getString("testo"), s.getLong("durata", 0L),
                    s.getString("comando"), s.getString("da"), s.getLong("quando", 0L)));
        }
        return queue;
    }

    // ------------------------------------------------------------------
    // Rules
    // ------------------------------------------------------------------

    /**
     * Is a ladder command a ban? (ban, tempban, ipban, banip,
     * litebans:ban...). Only those go in the queue: kicks and warnings
     * stay immediate.
     */
    public static boolean looksLikeBan(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String label = command.trim();
        if (label.startsWith("/")) {
            label = label.substring(1);
        }
        label = label.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1);
        }
        return label.contains("ban") && !label.contains("unban") && !label.startsWith("pardon")
                && !label.startsWith("banwave") && !label.equals("banlist");
    }

    /** When the next automatic wave starts; 0 = only on command. */
    public static long nextRun(long now, int everyMinutes) {
        return everyMinutes <= 0 ? 0L : now + everyMinutes * 60_000L;
    }

    /** Key for someone who never joined (no known UUID): stable and without asking Mojang anything. */
    public static UUID offlineKey(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name.toLowerCase(Locale.ROOT))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
