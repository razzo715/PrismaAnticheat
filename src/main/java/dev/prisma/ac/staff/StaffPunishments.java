package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The punishments given by staff (and by the automatic ladder, when it is on).
 *
 * <ul>
 *   <li>{@code punizioni.yml}: the preset reasons of the /punish menu, the
 *       messages, the optional use of another ban plugin's commands.</li>
 *   <li>{@code storico.yml}: all punishments per player. Used for
 *       repeat offences ("second time: 30 days") and to answer "why am I
 *       banned".</li>
 *   <li>{@code punishments.log}: the same line as always, also for
 *       manual punishments.</li>
 * </ul>
 *
 * All public methods must be called from the MAIN THREAD.
 */
public final class StaffPunishments {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** A history entry. {@code revoked}: ban lifted with /punban, does not count for repeat offences. */
    public record Entry(long when, String staff, String type, String duration, String reasonId, String reason,
                        boolean revoked) {
    }

    private final PrismaPlugin plugin;
    private final File file;
    private final File historyFile;
    private YamlConfiguration yml = new YamlConfiguration();
    private YamlConfiguration history = new YamlConfiguration();
    private final Map<String, PunishReason> reasons = new LinkedHashMap<>();
    /** A file could not be read: it is not rewritten, otherwise everything is lost. */
    private boolean reasonsReadOnly;
    private boolean historyReadOnly;

    public StaffPunishments(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "punizioni.yml");
        this.historyFile = new File(plugin.getDataFolder(), "storico.yml");
    }

    // ------------------------------------------------------------------
    // File
    // ------------------------------------------------------------------

    public void load() {
        if (!file.exists()) {
            plugin.saveResource("punizioni.yml", false);
        }
        YamlConfiguration loaded = loadSafely(file);
        reasonsReadOnly = loaded == null;
        yml = loaded == null ? new YamlConfiguration() : loaded;
        // New keys of the default file that are missing (updates).
        InputStream stream = plugin.getResource("punizioni.yml");
        if (stream != null) {
            YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(stream, StandardCharsets.UTF_8));
            yml.setDefaults(defaults);
        }
        reasons.clear();
        ConfigurationSection section = yml.getConfigurationSection("motivi");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                ConfigurationSection r = section.getConfigurationSection(id);
                if (r == null) {
                    continue;
                }
                PunishReason reason = new PunishReason(
                        id.toLowerCase(Locale.ROOT),
                        r.getString("nome", id),
                        PunishReason.Type.parse(r.getString("tipo", "BAN")),
                        r.getString("durate", r.getString("durata", "")),
                        r.getString("motivo", r.getString("nome", id)),
                        r.getString("icona", "PAPER"));
                if (reason.hasInvalidDurations()) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("punizioni.yml: il motivo '", "punizioni.yml: the reason '") + id + dev.prisma.ac.gui.Lang.t("' ha durate non valide (", "' has invalid durations (")
                            + r.getString("durate", "") + dev.prisma.ac.gui.Lang.t("): uso 7d, 30d, perm finche' non le correggi.", "): using 7d, 30d, perm until you fix them."));
                }
                reasons.put(reason.getId(), reason);
            }
        }
        if (historyFile.exists()) {
            YamlConfiguration h = loadSafely(historyFile);
            historyReadOnly = h == null;
            history = h == null ? new YamlConfiguration() : h;
        } else {
            historyReadOnly = false;
            history = new YamlConfiguration();
        }
    }

    /**
     * Reads a YAML file. If it is broken (a typo made by hand) it makes a
     * copy and returns null: the caller must NOT rewrite it, or it would empty it.
     */
    private YamlConfiguration loadSafely(File source) {
        YamlConfiguration config = new YamlConfiguration();
        try {
            config.load(source);
            return config;
        } catch (Exception error) {
            File copy = new File(source.getParentFile(), source.getName() + ".rotto-" + System.currentTimeMillis());
            try {
                java.nio.file.Files.copy(source.toPath(), copy.toPath());
            } catch (IOException ignored) {
                // the copy is only a courtesy
            }
            plugin.getLogger().severe(dev.prisma.ac.gui.Lang.t("Non riesco a leggere ", "Cannot read ") + source.getName() + ": " + error.getMessage());
            plugin.getLogger().severe(dev.prisma.ac.gui.Lang.t("Il file NON verra' riscritto finche' non lo correggi (copia: ", "The file will NOT be rewritten until you fix it (copy: ")
                    + copy.getName() + dev.prisma.ac.gui.Lang.t("). Poi /prisma reload.", "). Then /prisma reload."));
            return null;
        }
    }

    /** Rewrites the reasons into the file (current order) and saves. */
    public void saveReasons() {
        yml.set("motivi", null);
        for (PunishReason reason : reasons.values()) {
            String base = "motivi." + reason.getId();
            yml.set(base + ".nome", reason.getName());
            yml.set(base + ".tipo", reason.getType().name());
            yml.set(base + ".durate", reason.getDurationsText());
            yml.set(base + ".motivo", reason.getReason());
            yml.set(base + ".icona", reason.getIcon());
        }
        saveFile();
    }

    public void saveFile() {
        if (reasonsReadOnly) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("punizioni.yml non salvato: al caricamento era rotto (vedi sopra).", "punizioni.yml not saved: it was broken when loaded (see above)."));
            return;
        }
        try {
            yml.save(file);
        } catch (IOException error) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a salvare punizioni.yml: ", "Cannot save punizioni.yml: ") + error.getMessage());
        }
    }

    private void saveHistory() {
        if (historyReadOnly) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("storico.yml non salvato: al caricamento era rotto (vedi sopra).", "storico.yml not saved: it was broken when loaded (see above)."));
            return;
        }
        try {
            history.save(historyFile);
        } catch (IOException error) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a salvare storico.yml: ", "Cannot save storico.yml: ") + error.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Reasons
    // ------------------------------------------------------------------

    public Collection<PunishReason> getReasons() {
        return Collections.unmodifiableCollection(reasons.values());
    }

    public PunishReason getReason(String id) {
        return id == null ? null : reasons.get(id.toLowerCase(Locale.ROOT));
    }

    /** Creates a new reason (7-day ban) with an id derived from the name. */
    public PunishReason createReason(String name) {
        String base = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (base.isEmpty()) {
            base = "motivo";
        }
        String id = base;
        int n = 2;
        while (reasons.containsKey(id)) {
            id = base + "-" + n++;
        }
        PunishReason reason = new PunishReason(id, name, PunishReason.Type.BAN, "7d, 30d, perm", name, "PAPER");
        reasons.put(id, reason);
        saveReasons();
        return reason;
    }

    public void deleteReason(String id) {
        if (reasons.remove(id) != null) {
            saveReasons();
        }
    }

    // ------------------------------------------------------------------
    // Options (read and written directly on the file)
    // ------------------------------------------------------------------

    public String message(String key) {
        // No explicit default: this way the one from the file in the jar applies
        // (setDefaults) when the server's file is from an old version.
        String value = yml.getString("messaggi." + key);
        return value == null ? "" : value;
    }

    public void setMessage(String key, String value) {
        yml.set("messaggi." + key, value);
        saveFile();
    }

    public boolean isPublicBroadcast() {
        return yml.getBoolean("annuncio-pubblico");
    }

    public void setPublicBroadcast(boolean value) {
        yml.set("annuncio-pubblico", value);
        saveFile();
    }

    /**
     * 0.12.1 (security): external commands only with a name that can be put into a console command.
     * With a name like "@a" (offline server) the internal method is used (Bukkit ban list, kick), which treats
     * the name as text: the player is punished anyway, but no selector reaches the console.
     */
    private boolean useExternal(String name) {
        if (!isExternalCommands()) {
            return false;
        }
        if (dev.prisma.ac.util.ConsoleCommands.safeName(name)) {
            return true;
        }
        plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[sicurezza] il nome \"", "[security] the name \"") + dev.prisma.ac.util.ConsoleCommands.printable(name)
                + dev.prisma.ac.gui.Lang.t("\" non si puo' mettere in un comando della console: uso il metodo interno (ban list di Minecraft, kick) al posto del", "\" cannot be put in a console command: using the built-in method (Minecraft ban list, kick) instead of the")
                + dev.prisma.ac.gui.Lang.t(" comando esterno.", " external command."));
        return false;
    }

    public boolean isExternalCommands() {
        return yml.getBoolean("comandi-esterni.attivi");
    }

    public void setExternalCommands(boolean value) {
        yml.set("comandi-esterni.attivi", value);
        saveFile();
    }

    public String externalCommand(String key) {
        String value = yml.getString("comandi-esterni." + key);
        return value == null ? "" : value;
    }

    public void setExternalCommand(String key, String value) {
        yml.set("comandi-esterni." + key, value);
        saveFile();
    }

    // ------------------------------------------------------------------
    // Punishing
    // ------------------------------------------------------------------

    /** How many times the player has already been punished for this reason. */
    public int countFor(String target, String reasonId) {
        int count = 0;
        for (Entry entry : history(target)) {
            if (!entry.revoked() && reasonId.equalsIgnoreCase(entry.reasonId())) {
                count++;
            }
        }
        return count;
    }

    /** The duration this reason would have NOW for this player. */
    public long nextDuration(String target, PunishReason reason) {
        return reason.durationFor(countFor(target, reason.getId()));
    }

    /**
     * Applies a preset reason.
     *
     * @return null if all ok, otherwise the error to show.
     */
    public String apply(String target, PunishReason reason, String staff) {
        switch (reason.getType()) {
            case KICK:
                return kick(target, reason.getReason(), staff, reason.getId());
            case AVVISO:
                return warn(target, reason.getReason(), staff, reason.getId());
            case BAN:
            default:
                return ban(target, reason.getReason(), nextDuration(target, reason), staff, reason.getId());
        }
    }

    /**
     * Ban. {@code duration} 0 = permanent.
     *
     * @return null if ok, otherwise the error.
     */
    public String ban(String target, String reason, long duration, String staff, String reasonId) {
        Player online = Bukkit.getPlayerExact(target);
        String name = online != null ? online.getName() : target;
        String error = immune(online, staff);
        if (error != null) {
            return error;
        }
        String durationText = Text.formatDuration(duration);
        long expiresAt = duration > 0L ? System.currentTimeMillis() + duration : 0L;

        if (useExternal(name)) {
            String command = duration > 0L ? externalCommand("tempban") : externalCommand("ban");
            String failed = dispatch(command, name, reason, duration);
            if (failed != null) {
                return failed;
            }
        } else {
            BanEntry<?> entry = Bukkit.getBanList(BanList.Type.NAME).addBan(name, reason,
                    expiresAt > 0L ? new Date(expiresAt) : null, "PrismaAC:" + staff);
            if (entry == null) {
                return dev.prisma.ac.gui.Lang.t("Giocatore sconosciuto: ", "Unknown player: ") + name + dev.prisma.ac.gui.Lang.t(" non e' mai entrato nel server.", " has never joined the server.");
            }
            if (online != null) {
                online.kickPlayer(banScreen(reason, durationText, expiresAt, staff));
            }
        }
        markPunished(name);
        if (plugin.getTools() != null) {
            // 0.12: the player's last seconds, as evidence for the ban
            plugin.getTools().onPunish(online != null ? online.getUniqueId() : knownUuid(name), name,
                    reason + " (" + durationText + ")", staff, true);
        }
        if (plugin.getStaff() != null) {
            // banned outside the banwave: if the ban covers the queued one, it leaves the queue
            plugin.getStaff().getBanwave().bannedElsewhere(online != null ? online.getUniqueId() : knownUuid(name),
                    name, duration);
        }
        record(name, staff, PunishReason.Type.BAN, durationText, reasonId, reason);
        announce(name, staff, PunishReason.Type.BAN, reason, durationText);
        return null;
    }

    public String kick(String target, String reason, String staff, String reasonId) {
        Player online = Bukkit.getPlayerExact(target);
        if (online == null) {
            return target + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online.");
        }
        String error = immune(online, staff);
        if (error != null) {
            return error;
        }
        if (useExternal(online.getName())) {
            String failed = dispatch(externalCommand("kick"), online.getName(), reason, 0L);
            if (failed != null) {
                return failed;
            }
        } else {
            online.kickPlayer(Text.color(message("schermata-kick")
                    .replace("%reason%", reason).replace("%staff%", staff).replace("|", "\n")));
        }
        markPunished(online.getName());
        if (plugin.getTools() != null) {
            // 0.12: evidence for kicks too, if replay.onKick is on
            plugin.getTools().onPunish(online.getUniqueId(), online.getName(), reason, staff, false);
        }
        record(online.getName(), staff, PunishReason.Type.KICK, "-", reasonId, reason);
        announce(online.getName(), staff, PunishReason.Type.KICK, reason, "-");
        return null;
    }

    public String warn(String target, String reason, String staff, String reasonId) {
        Player online = Bukkit.getPlayerExact(target);
        if (online == null) {
            return target + dev.prisma.ac.gui.Lang.t(" non e' online: l'avviso deve leggerlo.", " is not online: they have to read the warning.");
        }
        online.sendMessage(Text.color(message("avviso").replace("%reason%", reason).replace("%staff%", staff)));
        try {
            online.sendTitle(Text.color(dev.prisma.ac.gui.Lang.t("&c&lAVVISO", "&c&lWARNING")), Text.color("&f" + reason), 10, 80, 20);
        } catch (Throwable ignored) {
            // title not essential
        }
        record(online.getName(), staff, PunishReason.Type.AVVISO, "-", reasonId, reason);
        notifyStaff(online.getName(), staff, PunishReason.Type.AVVISO, reason, "-");
        return null;
    }

    /** @return null if ok, otherwise the error. */
    public String unban(String target, String staff) {
        if (useExternal(target)) {
            String failed = dispatch(externalCommand("unban"), target, "", 0L);
            if (failed != null) {
                return failed;
            }
        } else {
            BanEntry<?> entry = activeBan(target);
            if (entry == null) {
                return target + dev.prisma.ac.gui.Lang.t(" non risulta bannato.", " does not appear to be banned.");
            }
            Bukkit.getBanList(BanList.Type.NAME).pardon(entry.getTarget());
        }
        revokeLastBan(target);
        record(target, staff, null, "-", "unban", dev.prisma.ac.gui.Lang.t("Ban tolto", "Ban lifted"));
        String line = Text.PREFIX + "&f" + target + dev.prisma.ac.gui.Lang.t(" &asbannato da &f", " &aunbanned by &f") + staff;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("prisma.punish")) {
                player.sendMessage(Text.color(line));
            }
        }
        plugin.getLogger().info(target + dev.prisma.ac.gui.Lang.t(" sbannato da ", " unbanned by ") + staff);
        plugin.getStaff().getDiscord().unban(target, staff);
        return null;
    }

    /** The active Bukkit ban, or null (with external commands we do not know it). */
    @SuppressWarnings({"rawtypes", "deprecation"})
    public BanEntry<?> activeBan(String target) {
        // We scan the list instead of isBanned(name): for a name never seen
        // isBanned asks Mojang for the profile and blocks the server.
        long now = System.currentTimeMillis();
        for (BanEntry entry : Bukkit.getBanList(BanList.Type.NAME).getBanEntries()) {
            String name = entry.getTarget();
            if (name != null && name.equalsIgnoreCase(target)
                    && (entry.getExpiration() == null || entry.getExpiration().getTime() > now)) {
                return entry;
            }
        }
        return null;
    }

    /** The screen shown to whoever gets banned, and to whoever tries to rejoin. */
    public String banScreen(String reason, String duration, long expiresAt, String staff) {
        String text = message("schermata-ban")
                .replace("%reason%", reason)
                .replace("%duration%", duration)
                .replace("%expires%", expiresAt > 0L ? Text.formatDate(expiresAt) : dev.prisma.ac.gui.Lang.t("mai", "never"))
                .replace("%staff%", staff);
        String appeal = message("ricorso");
        if (appeal != null && !appeal.isBlank()) {
            text = text + "||" + appeal;
        }
        return Text.color(text.replace("|", "\n"));
    }

    // ------------------------------------------------------------------
    // History
    // ------------------------------------------------------------------

    public List<Entry> history(String target) {
        List<Entry> list = new ArrayList<>();
        for (Map<?, ?> map : history.getMapList("giocatori." + key(target) + ".voci")) {
            Object when = map.get("quando");
            list.add(new Entry(
                    when instanceof Number ? ((Number) when).longValue() : 0L,
                    String.valueOf(map.get("staff")),
                    String.valueOf(map.get("tipo")),
                    String.valueOf(map.get("durata")),
                    String.valueOf(map.get("motivoId")),
                    String.valueOf(map.get("motivo")),
                    Boolean.TRUE.equals(map.get("annullato"))));
        }
        return list;
    }

    private void record(String target, String staff, PunishReason.Type type, String duration,
                        String reasonId, String reason) {
        String path = "giocatori." + key(target);
        List<Map<?, ?>> list = new ArrayList<>(history.getMapList(path + ".voci"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("quando", System.currentTimeMillis());
        entry.put("staff", staff);
        entry.put("tipo", type == null ? "UNBAN" : type.name());
        entry.put("durata", duration);
        entry.put("motivoId", reasonId == null ? "personalizzato" : reasonId);
        entry.put("motivo", reason);
        list.add(entry);
        history.set(path + ".nome", target);
        history.set(path + ".voci", list);
        saveHistory();

        plugin.getPunishments().log(LocalDateTime.now().format(STAMP)
                + " | " + target
                + " | " + (type == null ? "UNBAN" : type.name()) + " " + duration
                + " | " + reason
                + " | staff=" + staff);
        String action = type == null ? dev.prisma.ac.log.StaffAudit.UNBAN
                : type == PunishReason.Type.KICK ? dev.prisma.ac.log.StaffAudit.KICK
                : type == PunishReason.Type.AVVISO ? dev.prisma.ac.log.StaffAudit.WARN
                : dev.prisma.ac.log.StaffAudit.BAN;
        Audit.log(staff, action, target, type == PunishReason.Type.BAN ? duration + ": " + reason
                : type == null ? "" : reason);
    }

    /**
     * A ban lifted with /punban no longer counts for repeat offences: if it was a
     * mistake, next time the player must not start from "30 days".
     */
    private void revokeLastBan(String target) {
        String path = "giocatori." + key(target) + ".voci";
        List<Map<?, ?>> list = new ArrayList<>(history.getMapList(path));
        for (int i = list.size() - 1; i >= 0; i--) {
            Map<?, ?> map = list.get(i);
            if ("BAN".equals(String.valueOf(map.get("tipo"))) && !Boolean.TRUE.equals(map.get("annullato"))) {
                Map<Object, Object> copy = new LinkedHashMap<>(map);
                copy.put("annullato", true);
                list.set(i, copy);
                history.set(path, list);
                return;
            }
        }
    }

    /**
     * The history key: the UUID when we know it (online, or seen
     * joining), so whoever changes name carries their history along and whoever takes
     * an old name does not inherit someone else's. Without a UUID (a name never
     * seen by the plugin) the name is used.
     */
    private String key(String target) {
        Player online = Bukkit.getPlayerExact(target);
        if (online != null) {
            remember(online.getName(), online.getUniqueId());
            // the name -> UUID index is needed to find it when it is offline
            history.set("_nomi." + nameKey(online.getName()), online.getUniqueId().toString());
            return online.getUniqueId().toString();
        }
        String known = history.getString("_nomi." + nameKey(target));
        return known != null ? known : "nome-" + nameKey(target);
    }

    /** The UUID of a name, if known (online or already in the history); null if not. Does not ask Mojang anything. */
    public java.util.UUID knownUuid(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        String known = history.getString("_nomi." + nameKey(name));
        if (known == null) {
            return null;
        }
        try {
            return java.util.UUID.fromString(known);
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    /**
     * Called on join: the name now belongs to this UUID. The entries
     * given to that name while the UUID was unknown move to its history.
     */
    public void remember(String name, java.util.UUID uuid) {
        String nameKey = nameKey(name);
        String id = uuid.toString();
        String current = history.getString("_nomi." + nameKey);
        if (id.equals(current)) {
            return;
        }
        boolean hasOwn = history.isSet("giocatori." + id);
        boolean hasOrphan = history.isSet("giocatori.nome-" + nameKey);
        if (current == null && !hasOwn && !hasOrphan) {
            return; // never punished and name free: nothing to remember (the file stays small)
        }
        history.set("_nomi." + nameKey, id);
        String orphan = "giocatori.nome-" + nameKey;
        List<Map<?, ?>> pending = history.getMapList(orphan + ".voci");
        if (!pending.isEmpty()) {
            List<Map<?, ?>> merged = new ArrayList<>(history.getMapList("giocatori." + id + ".voci"));
            merged.addAll(pending);
            history.set("giocatori." + id + ".voci", merged);
            history.set(orphan, null);
        }
        if (hasOwn || hasOrphan) {
            history.set("giocatori." + id + ".nome", name);
        }
        saveHistory();
    }

    private static String nameKey(String name) {
        return name.toLowerCase(Locale.ROOT).replace('.', '_');
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private String immune(Player online, String staff) {
        if (online != null && online.hasPermission("prisma.immune")) {
            return online.getName() + dev.prisma.ac.gui.Lang.t(" e' protetto (prisma.immune): non puo' essere punito.", " is protected (prisma.immune): cannot be punished.");
        }
        return null;
    }

    /** true while an external command is running: if it calls PrismaAC back we do not enter an infinite loop. */
    private boolean dispatching;
    /** name (lowercase) -> when it was last banned or kicked */
    private final Map<String, Long> lastPunished = new java.util.concurrent.ConcurrentHashMap<>();

    /** Banned or kicked less than {@code millis} ms ago (so as not to punish twice for the same reason). */
    public boolean punishedRecently(String name, long millis) {
        Long when = lastPunished.get(name.toLowerCase(java.util.Locale.ROOT));
        return when != null && System.currentTimeMillis() - when < millis;
    }

    private void markPunished(String name) {
        long now = System.currentTimeMillis();
        lastPunished.put(name.toLowerCase(java.util.Locale.ROOT), now);
        if (lastPunished.size() > 500) {
            lastPunished.values().removeIf(t -> now - t > 60_000L);
        }
    }

    /**
     * Is the command ours (/ban, /kick of PrismaAC)? Then use the other
     * plugin's one with the same name (litebans:ban, essentials:ban...), or
     * Minecraft's: never ours, it would be an infinite loop.
     */
    private String notOurs(String line) {
        String[] parts = line.split(" ", 2);
        String label = parts[0].toLowerCase(java.util.Locale.ROOT);
        if (label.contains(":")) {
            return line;
        }
        // 0.12.1: the shortcuts are ours too (/ban registered on the first tick, StaffCommandLabels)
        if (!StaffCommandLabels.isOurs(label, plugin)) {
            return line;
        }
        String rest = parts.length > 1 ? " " + parts[1] : "";
        for (org.bukkit.plugin.Plugin other : Bukkit.getPluginManager().getPlugins()) {
            if (other == plugin || !other.isEnabled()) {
                continue;
            }
            String prefixed = other.getName().toLowerCase(java.util.Locale.ROOT).replace(' ', '_') + ":" + label;
            org.bukkit.command.PluginCommand theirs = Bukkit.getPluginCommand(prefixed);
            if (theirs != null && theirs.getPlugin() == other) {
                return prefixed + rest;
            }
        }
        return "minecraft:" + label + rest;
    }

    /** Runs a command of another plugin. @return null if ok, otherwise the error. */
    private String dispatch(String command, String name, String reason, long duration) {
        if (command == null || command.isBlank()) {
            return dev.prisma.ac.gui.Lang.t("Nessun comando impostato per questa azione (Punizioni -> comandi esterni).", "No command set for this action (Punishments -> external commands).");
        }
        if (dispatching) {
            return dev.prisma.ac.gui.Lang.t("Il comando esterno richiama PrismaAC: scegli il comando dell'altro plugin", "The external command calls PrismaAC again: choose the other plugin's command")
                    + dev.prisma.ac.gui.Lang.t(" (es. litebans:ban) in Punizioni -> comandi esterni.", " (e.g. litebans:ban) in Punishments -> external commands.");
        }
        // 0.12.1 (security): a name like "@a" (offline server, or typed by staff) does not get into the console
        String withName = dev.prisma.ac.util.ConsoleCommands.withPlayer(command, name, plugin.getLogger(), dev.prisma.ac.gui.Lang.t("comando esterno", "external command"));
        if (withName == null) {
            return dev.prisma.ac.gui.Lang.t("Il nome '", "The name '") + name + dev.prisma.ac.gui.Lang.t("' non si puo' mettere in un comando della console (es. @a = tutti):", "' cannot be put in a console command (e.g. @a = everyone):")
                    + dev.prisma.ac.gui.Lang.t(" comando non eseguito.", " command not run.");
        }
        String line = withName
                .replace("%reason%", reason)
                .replace("%duration%", Text.shortDuration(duration));
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        line = notOurs(line);
        boolean ok;
        dispatching = true;
        try {
            ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), line);
        } catch (RuntimeException error) {
            ok = false;
        } finally {
            dispatching = false;
        }
        if (!ok) {
            return dev.prisma.ac.gui.Lang.t("Il comando '/", "The command '/") + line + dev.prisma.ac.gui.Lang.t("' non e' andato a buon fine: il plugin di ban e' installato?", "' failed: is the ban plugin installed?")
                    + dev.prisma.ac.gui.Lang.t(" Nulla e' stato registrato.", " Nothing was recorded.");
        }
        return null;
    }

    private void announce(String name, String staff, PunishReason.Type type, String reason, String duration) {
        notifyStaff(name, staff, type, reason, duration);
        if (isPublicBroadcast()) {
            String line = message("pubblico").replace("%player%", name).replace("%reason%", reason)
                    .replace("%duration%", duration);
            for (Player player : Bukkit.getOnlinePlayers()) {
                player.sendMessage(Text.color(line));
            }
        }
    }

    private void notifyStaff(String name, String staff, PunishReason.Type type, String reason, String duration) {
        plugin.getStaff().getDiscord().punishment(name, staff, type.label(), reason, duration);
        String line = message("staff")
                .replace("%player%", name)
                .replace("%staff%", staff)
                .replace("%type%", type.label())
                .replace("%reason%", reason)
                .replace("%duration%", duration);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("prisma.punish")) {
                player.sendMessage(Text.color(line));
            }
        }
        plugin.getLogger().info(org.bukkit.ChatColor.stripColor(Text.color(line)));
    }
}
