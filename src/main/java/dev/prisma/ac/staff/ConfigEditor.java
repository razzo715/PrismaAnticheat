package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.log.DataFiles;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Reads and writes config.yml on behalf of the GUI.
 *
 * The file remains the source of truth (backup, diff, copy between servers), but
 * staff no longer open it: each click writes the value, saves and reloads.
 * Bukkit (1.18.1+) keeps comments when it rewrites the file, so the
 * explanations stay in place.
 *
 * The default values come from the config.yml inside the jar: they are used to
 * show "fabbrica: 4.0" (default: 4.0) next to the value and for the reset button.
 */
public final class ConfigEditor {

    /** 0/1 keys that become toggles in the GUI. */
    private static final Set<String> TOGGLES = Set.of(
            "combatOnly", "cancel", "challenge", "setback", "punishable", "autoPunish", "alerts",
            "alertProtection", "alertNoResponse", "tickOrder", "damage", "invisible", "standalone", "ignoreAfterDamage");

    /** Keys handled by the buttons at the top of a check's menu, not by the parameter list. */
    private static final Set<String> MANAGED = Set.of(
            "enabled", "alerts", "sensitivity", "punishable", "autoPunish", "hitCancelMs", "vlWeight",
            "punishAfter");

    /** A check as the GUI sees it. */
    public record CheckInfo(String name, String category) {
    }

    private final PrismaPlugin plugin;
    private YamlConfiguration defaults = new YamlConfiguration();
    /**
     * 0.12.1: the jar's config.yml is English; this is the same file with the Italian comments, used for the
     * explanations shown in the menus with {@code gui.language: it}.
     */
    private YamlConfiguration italianComments = new YamlConfiguration();
    private List<CheckInfo> checks = Collections.emptyList();

    public ConfigEditor(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load() {
        InputStream stream = plugin.getResource("config.yml");
        if (stream != null) {
            defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        InputStream italian = plugin.getResource("lang/config-it.yml");
        if (italian != null) {
            italianComments = YamlConfiguration.loadConfiguration(new InputStreamReader(italian, StandardCharsets.UTF_8));
        }
        // Checks are taken from the code, not from the file: this way even
        // the new ones that the server's config.yml does not have yet show up.
        List<CheckInfo> list = new ArrayList<>();
        try {
            PlayerData probe = new PlayerData(new java.util.UUID(0L, 1L), "gui-probe");
            Set<String> seen = new LinkedHashSet<>();
            for (Check check : probe.getChecks()) {
                if (seen.add(check.getName())) {
                    list.add(new CheckInfo(check.getName(), check.getCategory()));
                }
            }
        } catch (Throwable error) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("GUI: non riesco a elencare i check dal codice (", "GUI: cannot list the checks from the code (")
                    + error + dev.prisma.ac.gui.Lang.t("), uso quelli del config.", "), using the ones from the config."));
        }
        // Config sections the code does not have (renamed or future checks).
        ConfigurationSection section = cfg().getConfigurationSection("checks");
        if (section != null) {
            for (String name : section.getKeys(false)) {
                if (list.stream().noneMatch(c -> c.name().equals(name))) {
                    list.add(new CheckInfo(name, "?"));
                }
            }
        }
        this.checks = list;
    }

    public FileConfiguration cfg() {
        return plugin.getConfig();
    }

    public List<CheckInfo> getChecks() {
        return checks;
    }

    public CheckInfo getCheck(String name) {
        for (CheckInfo info : checks) {
            if (info.name().equals(name)) {
                return info;
            }
        }
        return new CheckInfo(name, "?");
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * Falls back to the jar only where the plugin does the same. The punishment
     * ladder does NOT: PunishmentService reads only the server file, so
     * a step without builtInBan is "false" even if the default step
     * with the same name had "true". Showing the jar value would display
     * in the menu an action different from the one that really fires.
     */
    private boolean factoryApplies(String path) {
        return !path.startsWith("punish.ladder.") && defaults.isSet(path);
    }

    /** Value in the file; if missing, the default value; if that is missing too, {@code fallback}. */
    public double getDouble(String path, double fallback) {
        if (cfg().isSet(path)) {
            return cfg().getDouble(path, fallback);
        }
        return factoryApplies(path) ? defaults.getDouble(path, fallback) : fallback;
    }

    public boolean getBoolean(String path, boolean fallback) {
        if (cfg().isSet(path)) {
            return cfg().getBoolean(path, fallback);
        }
        return factoryApplies(path) ? defaults.getBoolean(path, fallback) : fallback;
    }

    public String getString(String path, String fallback) {
        if (cfg().isSet(path)) {
            return cfg().getString(path, fallback);
        }
        return factoryApplies(path) ? defaults.getString(path, fallback) : fallback;
    }

    /** The step exists in the server's config.yml (not in the jar). */
    public boolean hasLadderStep(String key) {
        ConfigurationSection ladder = cfg().getConfigurationSection("punish.ladder");
        return ladder != null && ladder.getKeys(false).contains(key);
    }

    public Double factoryValue(String path) {
        if (!defaults.isSet(path)) {
            return null;
        }
        Object value = defaults.get(path);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? 1.0 : 0.0;
        }
        return null;
    }

    public boolean isInteger(String path) {
        if (cfg().isSet(path)) {
            return cfg().isInt(path) || cfg().isLong(path);
        }
        return defaults.isInt(path) || defaults.isLong(path);
    }

    /** What is at a path (first the server file, then the jar). */
    public enum Kind { SECTION, BOOLEAN, NUMBER, LIST, STRING, NONE }

    public Kind kind(String path) {
        org.bukkit.configuration.Configuration source = cfg().isSet(path) ? cfg()
                : factoryApplies(path) ? defaults : null;
        if (source == null) {
            return Kind.NONE;
        }
        if (source.isConfigurationSection(path)) {
            return Kind.SECTION;
        }
        if (source.isBoolean(path)) {
            return Kind.BOOLEAN;
        }
        if (source.isInt(path) || source.isLong(path) || source.isDouble(path)) {
            return Kind.NUMBER;
        }
        if (source.isList(path)) {
            return Kind.LIST;
        }
        return source.isString(path) ? Kind.STRING : Kind.NONE;
    }

    /** All direct keys of a section: first in the jar order, then the server-only ones. */
    public List<String> keys(String sectionPath) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        ConfigurationSection factory = defaults.getConfigurationSection(sectionPath);
        if (factory != null) {
            keys.addAll(factory.getKeys(false));
        }
        if (cfg().isSet(sectionPath)) {
            ConfigurationSection own = cfg().getConfigurationSection(sectionPath);
            if (own != null) {
                keys.addAll(own.getKeys(false));
            }
        }
        return new ArrayList<>(keys);
    }

    public List<String> getStringList(String path) {
        if (cfg().isSet(path)) {
            return cfg().getStringList(path);
        }
        return factoryApplies(path) ? defaults.getStringList(path) : new ArrayList<>();
    }

    public boolean isToggle(String key) {
        // 0.12: also the toggles of the individual signals (checkSlot, checkFlight...)
        return TOGGLES.contains(key)
                || (key.length() > 5 && key.startsWith("check") && Character.isUpperCase(key.charAt(5)));
    }

    public boolean isManaged(String key) {
        return MANAGED.contains(key);
    }

    /**
     * The numeric keys of a section: first the default ones
     * (in the order of the jar file), then those only the server file has.
     */
    public List<String> numericKeys(String sectionPath) {
        Map<String, Boolean> keys = new LinkedHashMap<>();
        collectNumeric(defaults.getConfigurationSection(sectionPath), keys);
        // isSet first: getConfigurationSection on a path that exists only
        // in the jar defaults CREATES an empty section in the server config.
        if (cfg().isSet(sectionPath)) {
            collectNumeric(cfg().getConfigurationSection(sectionPath), keys);
        }
        return new ArrayList<>(keys.keySet());
    }

    private static void collectNumeric(ConfigurationSection section, Map<String, Boolean> into) {
        if (section == null) {
            return;
        }
        for (String key : section.getKeys(false)) {
            if (section.isInt(key) || section.isLong(key) || section.isDouble(key)) {
                into.put(key, Boolean.TRUE);
            }
        }
    }

    /**
     * The comment lines above a key, without the hash sign, from the first source that has them.
     */
    public List<String> comments(String path) {
        for (ConfigurationSection source : commentSources()) {
            List<String> lines = cleanComments(safeComments(source, path));
            if (!lines.isEmpty()) {
                return lines;
            }
        }
        return Collections.emptyList();
    }

    /**
     * Where the explanations come from, in the menu language. 0.12.1: a server config.yml written by an older
     * version keeps its Italian comments, so in English the jar's (English) comments come first and the server file
     * only covers keys added by hand; in Italian the Italian copy comes first.
     */
    private List<ConfigurationSection> commentSources() {
        return dev.prisma.ac.gui.Lang.english() ? List.of(defaults, cfg()) : List.of(italianComments, cfg(), defaults);
    }

    /**
     * The lines of the check's comments that talk about this key: that is
     * where the config explains what each number is for.
     */
    public List<String> keyHelp(String checkPath, String key) {
        List<String> result = new ArrayList<>();
        List<String> own = comments(checkPath + "." + key);
        result.addAll(own);
        List<String> inline = Collections.emptyList();
        for (ConfigurationSection source : commentSources()) {
            inline = cleanComments(safeInline(source, checkPath + "." + key));
            if (!inline.isEmpty()) {
                break;
            }
        }
        for (String line : inline) {
            result.add(line.trim());
        }
        if (!result.isEmpty()) {
            return result;
        }
        List<String> all = comments(checkPath);
        String needle = key.toLowerCase(Locale.ROOT);
        int keyIndent = -1;
        for (String line : all) {
            String trimmed = line.trim();
            int indent = line.length() - line.stripLeading().length();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (keyIndent < 0 && (lower.startsWith(needle + " ") || lower.startsWith(needle + ":"))) {
                // "maxBuffer: peso accumulato..." or "tolerance     eccesso..."
                String rest = trimmed.substring(key.length()).replaceFirst("^[:\\s]+", "");
                if (!rest.isEmpty()) {
                    result.add(rest);
                }
                keyIndent = indent;
            } else if (keyIndent >= 0 && !trimmed.isEmpty() && indent > keyIndent && result.size() < 6) {
                result.add(trimmed); // continuation line, more indented
            } else if (keyIndent >= 0) {
                break;
            }
        }
        return result;
    }

    private static List<String> safeComments(ConfigurationSection section, String path) {
        try {
            List<String> list = section.getComments(path);
            return list == null ? Collections.emptyList() : list;
        } catch (Throwable error) {
            return Collections.emptyList();
        }
    }

    private static List<String> safeInline(ConfigurationSection section, String path) {
        try {
            List<String> list = section.getInlineComments(path);
            return list == null ? Collections.emptyList() : list;
        } catch (Throwable error) {
            return Collections.emptyList();
        }
    }

    private static List<String> cleanComments(List<String> raw) {
        List<String> lines = new ArrayList<>();
        for (String line : raw) {
            // Bukkit represents the blank lines between comments as null
            String text = line == null ? "" : line.replace("\t", "  ");
            if (text.trim().chars().allMatch(c -> c == '-' || c == '=')) {
                continue; // separator lines
            }
            lines.add(text);
        }
        // no blank lines at the start or at the end
        while (!lines.isEmpty() && lines.get(0).isBlank()) {
            lines.remove(0);
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isBlank()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    // ------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------

    /** Writes a number respecting the file's type (an integer stays an integer). */
    public void setNumber(String path, double value) {
        Map<String, Object> before = leaves(path);
        touch(path);
        if (isInteger(path)) {
            cfg().set(path, Math.round(value));
        } else {
            cfg().set(path, BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP)
                    .stripTrailingZeros().doubleValue());
        }
        record(path, before);
    }

    public void set(String path, Object value) {
        Map<String, Object> before = leaves(path);
        touch(path);
        cfg().set(path, value);
        record(path, before);
    }

    /** The anti-ESP must be reloaded only if it changed itself (reloading it shows everyone again for a moment). */
    private boolean visibilityDirty;

    private void touch(String path) {
        if (path.startsWith("antiEsp")) {
            visibilityDirty = true;
        }
    }

    /** Resets a whole section (or a key) to the default values. */
    public void resetToFactory(String path) {
        Map<String, Object> before = leaves(path);
        resetLeaves(path);
        record(path, before);
    }

    private void resetLeaves(String path) {
        touch(path);
        if (defaults.isConfigurationSection(path)) {
            ConfigurationSection factory = defaults.getConfigurationSection(path);
            for (String key : factory.getKeys(true)) {
                if (!factory.isConfigurationSection(key)) {
                    cfg().set(path + "." + key, factory.get(key));
                }
            }
            // keys added by the GUI that the defaults do not have
            ConfigurationSection own = cfg().getConfigurationSection(path);
            if (own != null) {
                for (String key : own.getKeys(false)) {
                    if (!factory.contains(key) && isManaged(key)) {
                        cfg().set(path + "." + key, null);
                    }
                }
            }
        } else if (defaults.isSet(path)) {
            cfg().set(path, defaults.get(path));
        } else {
            cfg().set(path, null);
        }
    }

    /**
     * Saves the file and applies immediately: check settings, punishment
     * ladder, anti-ESP. Like /prisma reload, but without re-reading from disk
     * (the changes are already in memory).
     *
     * 0.12: applies immediately, but the file is written one second later and off
     * the main thread. Before, every click rewrote the whole config.yml (almost 2000
     * lines) on the main thread: ten clicks on "+" were ten synchronous writes.
     * Now the clicks of that second end up in a single write.
     */
    public void saveAndApply() {
        scheduleSave();
        dev.prisma.ac.compat.BukkitPlatform.loadSettings(plugin.getSettings(), cfg());
        plugin.getPunishments().load(cfg());
        if (visibilityDirty) {
            // like /prisma reload: everything is shown again before reloading
            visibilityDirty = false;
            plugin.getVisibility().showAll();
            plugin.getVisibility().load(cfg());
            plugin.getAntiXray().load(cfg());
            plugin.getFakeStats().load(new dev.prisma.ac.compat.BukkitConfigView(cfg()));
        }
        if (plugin.getStaff() != null) {
            plugin.getStaff().applyConfig();
        }
    }

    // ------------------------------------------------------------------
    // 0.12: deferred disk write
    // ------------------------------------------------------------------

    private static final long SAVE_DELAY_TICKS = 20L;

    /** Pending write (main thread). */
    private BukkitTask pendingSave;
    /** Version of the last config snapshot taken for the disk (main thread). */
    private long saveVersion;
    private final Object fileLock = new Object();
    /** Version of the last snapshot actually written (under fileLock). */
    private long writtenVersion;

    private void scheduleSave() {
        if (pendingSave != null) {
            return; // the clicks of this second end up in the same write
        }
        try {
            pendingSave = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                pendingSave = null;
                save(true);
            }, SAVE_DELAY_TICKS);
        } catch (RuntimeException disabled) {
            save(false); // plugin shutting down: immediately
        }
    }

    /**
     * Writes NOW whatever is pending. To be called before re-reading the
     * config from disk (/prisma reload) and on shutdown: a change made
     * less than a second earlier would be lost.
     */
    public void flushSave() {
        boolean pending = pendingSave != null;
        if (pending) {
            pendingSave.cancel();
            pendingSave = null;
        }
        boolean behind;
        synchronized (fileLock) {
            behind = writtenVersion < saveVersion; // async write not done yet
        }
        if (pending || behind) {
            save(false);
        }
    }

    private void save(boolean async) {
        // The snapshot is taken on the main thread (the config is modified only
        // here); outside it, only the writing of the text remains.
        String text = cfg().saveToString();
        long version = ++saveVersion;
        File file = new File(plugin.getDataFolder(), "config.yml");
        Runnable write = () -> writeConfig(file, text, version);
        if (async) {
            runAsync(write);
        } else {
            write.run();
        }
    }

    private void writeConfig(File file, String text, long version) {
        synchronized (fileLock) {
            if (version <= writtenVersion) {
                return; // a newer snapshot is already on disk
            }
            Path target = file.toPath();
            try {
                Files.createDirectories(target.getParent());
                // First a separate file, then the swap: a crash halfway through
                // the write does not leave a truncated config.yml.
                Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                Files.writeString(tmp, text, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException moveFailed) {
                    // file opened by an editor on Windows, file system without atomic move
                    Files.writeString(target, text, StandardCharsets.UTF_8);
                    Files.deleteIfExists(tmp);
                }
                writtenVersion = version;
            } catch (IOException error) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a salvare config.yml: ", "Could not save config.yml: ") + error.getMessage());
            }
        }
    }

    private void runAsync(Runnable task) {
        if (plugin.isEnabled()) {
            try {
                Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
                return;
            } catch (RuntimeException disabled) {
                // shutting down: done here
            }
        }
        task.run();
    }

    // ------------------------------------------------------------------
    // 0.12: change log and "annulla" (undo)
    //
    // With several admins, when a false positive shows up the first question is
    // "who touched what". Every write made by the GUI ends up in
    // config-changes.log (time, staff, key, before -> after) and in the history
    // shown in the main menu, from which everyone can undo their own.
    // ------------------------------------------------------------------

    /** A changed key: value in the file before and after (null = it was not there). */
    public record Change(String path, Object before, Object after) {
    }

    /** Everything a click (or a chat reply) changed. */
    public record Edit(long at, UUID actorId, String actor, List<Change> changes, boolean undo) {
    }

    private static final int HISTORY = 50;
    private static final int UNDO_DEPTH = 20;

    /** The latest changes, most recent first (main thread). */
    private final Deque<Edit> history = new ArrayDeque<>();
    private final Map<UUID, Deque<Edit>> undoStacks = new HashMap<>();
    private final Object logLock = new Object();

    private UUID actorId;
    private String actorName;
    /** Keys changed by the current click; null outside a click. */
    private List<Change> open;

    /**
     * Main thread: from here to {@link #endEdit()} every write belongs to this
     * staff member and counts as ONE change (a click can change several keys:
     * the punishment changes two, the reset all those of the check).
     */
    public void beginEdit(Player actor) {
        endEdit();
        this.actorId = actor == null ? null : actor.getUniqueId();
        this.actorName = actor == null ? "console" : actor.getName();
        this.open = new ArrayList<>();
    }

    public void endEdit() {
        List<Change> done = open;
        UUID id = actorId;
        String name = actorName;
        open = null;
        actorId = null;
        actorName = null;
        if (done != null && !done.isEmpty()) {
            commit(new Edit(System.currentTimeMillis(), id, name, done, false));
        }
    }

    public List<Edit> getHistory() {
        return new ArrayList<>(history);
    }

    /** The last change by this staff member that can be undone, or null. */
    public Edit lastEditOf(UUID actor) {
        Deque<Edit> stack = undoStacks.get(actor);
        return stack == null ? null : stack.peekFirst();
    }

    /**
     * Undoes the last change by this staff member. Keys changed again in the
     * meantime (by another staff member, by a /prisma reload) are not touched:
     * someone else's work would be lost.
     *
     * @return {restored, skipped}, or null if there is nothing to undo
     */
    public int[] undoLast(Player actor) {
        Deque<Edit> stack = undoStacks.get(actor.getUniqueId());
        Edit edit = stack == null ? null : stack.pollFirst();
        if (edit == null) {
            return null;
        }
        List<Change> reverted = new ArrayList<>();
        int skipped = 0;
        List<Change> backwards = new ArrayList<>(edit.changes());
        Collections.reverse(backwards);
        for (Change change : backwards) {
            if (!same(cfg().get(change.path(), null), change.after())) {
                skipped++;
                continue;
            }
            touch(change.path());
            cfg().set(change.path(), copy(change.before()));
            reverted.add(new Change(change.path(), change.after(), change.before()));
        }
        if (!reverted.isEmpty()) {
            commit(new Edit(System.currentTimeMillis(), actor.getUniqueId(), actor.getName(), reverted, true));
        }
        return new int[]{reverted.size(), skipped};
    }

    /** Compares the leaves of {@code path} before and after a write. */
    private void record(String path, Map<String, Object> before) {
        Map<String, Object> after = leaves(path);
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        List<Change> changes = new ArrayList<>();
        for (String key : keys) {
            Object was = before.get(key);
            Object now = after.get(key);
            if (!same(was, now)) {
                changes.add(new Change(key, was, now));
            }
        }
        if (changes.isEmpty()) {
            return;
        }
        if (open != null) {
            open.addAll(changes);
        } else {
            // write outside a click (plugin code): counts on its own
            commit(new Edit(System.currentTimeMillis(), null, "plugin", changes, false));
        }
    }

    private void commit(Edit edit) {
        history.addFirst(edit);
        while (history.size() > HISTORY) {
            history.removeLast();
        }
        if (!edit.undo() && edit.actorId() != null) {
            Deque<Edit> stack = undoStacks.computeIfAbsent(edit.actorId(), k -> new ArrayDeque<>());
            stack.addFirst(edit);
            while (stack.size() > UNDO_DEPTH) {
                stack.removeLast();
            }
        }
        log(edit);
        audit(edit);
    }

    /**
     * The staff log: one line per changed key, at most {@link dev.prisma.ac.log.StaffAudit#CONFIG_LINES} per click
     * (a reset changes a whole check; every key stays in config-changes.log), but a command run by the console is
     * always written. Writes by the plugin's own code (config upgrades) are not staff actions.
     */
    private void audit(Edit edit) {
        if (edit.actorId() == null && "plugin".equals(edit.actor())) {
            return;
        }
        int written = 0;
        int skipped = 0;
        for (Change change : edit.changes()) {
            String detail = change.path() + ": " + show(change.path(), change.before()) + " -> "
                    + show(change.path(), change.after()) + (edit.undo() ? " [undo]" : "");
            dev.prisma.ac.log.StaffAudit.Entry entry = new dev.prisma.ac.log.StaffAudit.Entry(edit.at(), edit.actor(),
                    edit.actorId(), dev.prisma.ac.log.StaffAudit.CONFIG, "-", detail);
            if (written < dev.prisma.ac.log.StaffAudit.CONFIG_LINES || dev.prisma.ac.log.StaffAudit.risky(entry)) {
                dev.prisma.ac.log.StaffAudit.log(edit.actor(), edit.actorId(), dev.prisma.ac.log.StaffAudit.CONFIG,
                        "-", detail);
                written++;
            } else {
                skipped++;
            }
        }
        if (skipped > 0) {
            dev.prisma.ac.log.StaffAudit.log(edit.actor(), edit.actorId(), dev.prisma.ac.log.StaffAudit.CONFIG, "-",
                    dev.prisma.ac.gui.Lang.t("altre ", "") + skipped + dev.prisma.ac.gui.Lang.t(
                            " chiavi cambiate nello stesso click (" + DataFiles.CONFIG_CHANGES + ")",
                            " more keys changed in the same click (" + DataFiles.CONFIG_CHANGES + ")"));
        }
    }

    private void log(Edit edit) {
        String when = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        StringBuilder text = new StringBuilder();
        for (Change change : edit.changes()) {
            text.append(when).append(' ').append(edit.actor()).append(edit.undo() ? dev.prisma.ac.gui.Lang.t(" [annulla] ", " [undo] ") : " ")
                    .append(change.path()).append(": ").append(show(change.path(), change.before()))
                    .append(" -> ").append(show(change.path(), change.after())).append(System.lineSeparator());
        }
        File file = new File(plugin.getDataFolder(), DataFiles.CONFIG_CHANGES);
        String lines = text.toString();
        runAsync(() -> {
            synchronized (logLock) {
                try {
                    Files.write(file.toPath(), lines.getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException error) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a scrivere ", "Could not write ") + file.getName() + ": " + error.getMessage());
                }
            }
        });
    }

    /**
     * A value to show or write to the log. Discord webhooks (and
     * similar) are passwords: they do not go into the log.
     */
    public static String show(String path, Object value) {
        if (value == null) {
            return "(vuoto)";
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("webhook") || lower.contains("token") || lower.contains("password")
                || lower.contains("secret")) {
            return "(nascosto)";
        }
        String text = value instanceof Number number ? Text.number(number.doubleValue()) : String.valueOf(value);
        return text.length() > 60 ? text.substring(0, 57) + "..." : text;
    }

    /** The leaves (keys with a value) under a path, as they were in the file. */
    private Map<String, Object> leaves(String path) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object value = cfg().get(path, null);
        if (value instanceof ConfigurationSection section) {
            for (String key : section.getKeys(true)) {
                Object leaf = section.get(key, null);
                if (!(leaf instanceof ConfigurationSection)) {
                    out.put(path + "." + key, copy(leaf));
                }
            }
        } else if (value != null) {
            out.put(path, copy(value));
        }
        return out;
    }

    private static Object copy(Object value) {
        return value instanceof List<?> list ? new ArrayList<>(list) : value;
    }

    /** 4 and 4.0 are the same value (the file writes them in different ways). */
    private static boolean same(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return Math.abs(x.doubleValue() - y.doubleValue()) < 1e-12;
        }
        return Objects.equals(a, b);
    }

    // ------------------------------------------------------------------
    // Steps of the +/- buttons
    // ------------------------------------------------------------------

    /**
     * A "round" step for the value: 4 -> 0.5, 0.85 -> 0.05, 3000 -> 500,
     * 0.01 -> 0.005. For integer keys at least 1.
     */
    public static double niceStep(double value, boolean integer) {
        double magnitude = Math.abs(value);
        double step;
        if (magnitude < 1e-9) {
            step = integer ? 1.0 : 0.01;
        } else {
            double pow = Math.pow(10, Math.floor(Math.log10(magnitude)));
            step = pow / 2.0;
        }
        if (integer) {
            step = Math.max(1.0, Math.round(step));
        }
        return step;
    }
}
