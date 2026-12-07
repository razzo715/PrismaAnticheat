package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.log.DataFiles;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Watchlist (0.12.1): the players the staff wants to keep an eye on.
 *
 * <ul>
 *   <li>{@code /prisma watch <player> [reason]}, {@code /prisma unwatch <player>}, {@code /prisma
 *       watchlist}. The file is {@code watchlist.yml}: it survives restarts;</li>
 *   <li>when a watched player joins, the staff with alerts on is told (and Discord, if enabled);</li>
 *   <li>recording starts on its own ({@code /prisma record}, label "watched"), stopped and saved when
 *       they leave or after {@code recordMinutes}; traces older than {@code recordKeepDays} are deleted;</li>
 *   <li>while they fight, the test bot starts on its own every {@code botEveryMinutes} (if the aurabot check is
 *       enabled and the server is not in silent mode);</li>
 *   <li>their alerts are prefixed with {@code [S]} in orange;</li>
 *   <li>someone the staff removes from the list does not get back in on their own (AltGuard): they stay among
 *       the "dismissed" until someone puts them back by hand.</li>
 * </ul>
 */
public final class Watchlist implements Listener {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
            .withZone(ZoneId.systemDefault());

    /** An entry of the list. */
    public record Entry(UUID uuid, String name, String by, String reason, long since) {
    }

    private final PrismaPlugin plugin;
    private final File file;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    /** Removed by hand by the staff: the automatic watch (AltGuard) does not put them back. */
    private final Set<UUID> dismissed = ConcurrentHashMap.newKeySet();
    /** Recordings started from here -> when; those started by hand by the staff are not touched. */
    private final Map<UUID, Long> ourRecordings = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastBot = new HashMap<>();

    private boolean enabled = true;
    private boolean record = true;
    private boolean discord = true;
    private long botEveryMs = 300_000L;
    private long recordMaxMs = 3_600_000L;
    private long recordKeepMs = 14L * 24 * 3600 * 1000;

    public Watchlist(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.file = DataFiles.pick(plugin.getDataFolder(), DataFiles.WATCHLIST);
    }

    /** The settings ({@code watchlist.*} in config.yml). */
    public void load(FileConfiguration config) {
        enabled = config.getBoolean("watchlist.enabled", true);
        record = config.getBoolean("watchlist.record", true);
        discord = config.getBoolean("watchlist.discord", true);
        botEveryMs = (long) (Math.max(0.0, config.getDouble("watchlist.botEveryMinutes", 5.0)) * 60_000.0);
        recordMaxMs = (long) (Math.max(1.0, config.getDouble("watchlist.recordMinutes", 60.0)) * 60_000.0);
        recordKeepMs = (long) (Math.max(1.0, config.getDouble("watchlist.recordKeepDays", 14.0)) * 24 * 3600 * 1000);
    }

    /** The list file. */
    public void loadFile() {
        entries.clear();
        dismissed.clear();
        if (!file.isFile()) {
            return;
        }
        YamlConfiguration yml;
        try {
            yml = DataYaml.load(file, DataFiles.Kind.WATCHED);
        } catch (Exception error) {
            // as YamlConfiguration.loadConfiguration: said in the log, read as empty
            plugin.getLogger().severe(dev.prisma.ac.gui.Lang.t("Non riesco a leggere ", "Cannot read ") + file.getName() + ": " + error.getMessage());
            yml = new YamlConfiguration();
        }
        ConfigurationSection root = yml.getConfigurationSection("watched");
        if (root != null) {
            for (String key : root.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    ConfigurationSection s = root.getConfigurationSection(key);
                    if (s != null) {
                        entries.put(uuid, new Entry(uuid, s.getString("name", "?"), s.getString("by", "?"),
                                s.getString("reason", ""), s.getLong("since", 0L)));
                    }
                } catch (IllegalArgumentException ignored) {
                    // corrupted entry: skip it
                }
            }
        }
        for (String id : yml.getStringList("dismissed")) {
            try {
                dismissed.add(UUID.fromString(id));
            } catch (IllegalArgumentException ignored) {
                // corrupted entry
            }
        }
    }

    private void save() {
        YamlConfiguration yml = new YamlConfiguration();
        yml.options().setHeader(List.of(dev.prisma.ac.gui.Lang.t("PrismaAC: lista sorvegliati (/prisma watch). Si puo' modificare a mano a server spento.", "PrismaAC: watched players list (/prisma watch). It can be edited by hand while the server is off."),
                dev.prisma.ac.gui.Lang.t("dismissed: tolti dallo staff, la sorveglianza automatica (account secondari) non li rimette.", "dismissed: removed by staff, the automatic watch (alt accounts) does not add them back.")));
        for (Entry e : entries.values()) {
            String path = "watched." + e.uuid();
            yml.set(path + ".name", e.name());
            yml.set(path + ".by", e.by());
            yml.set(path + ".reason", e.reason());
            yml.set(path + ".since", e.since());
        }
        List<String> out = new ArrayList<>();
        for (UUID uuid : dismissed) {
            out.add(uuid.toString());
        }
        yml.set("dismissed", out);
        try {
            yml.save(file);
        } catch (IOException error) {
            plugin.getLogger().warning(file.getName() + dev.prisma.ac.gui.Lang.t(" non salvato: ", " not saved: ") + error.getMessage());
        }
    }

    public void enable() {
        loadFile();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 200L, 20L);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, this::deleteOldRecordings);
        // after a /reload: the watched players already online
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (isWatched(player.getUniqueId())) {
                startWatching(player);
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isWatched(UUID uuid) {
        return uuid != null && enabled && entries.containsKey(uuid);
    }

    /** Removed by hand by the staff: the automatic watch does not put them back. */
    public boolean isDismissed(UUID uuid) {
        return uuid != null && dismissed.contains(uuid);
    }

    public Entry entry(UUID uuid) {
        return uuid == null ? null : entries.get(uuid);
    }

    public Collection<Entry> list() {
        List<Entry> out = new ArrayList<>(entries.values());
        out.sort((a, b) -> Long.compare(b.since(), a.since()));
        return out;
    }

    /** @return null if added, otherwise why not */
    public String add(String name, String by, String reason) {
        UUID uuid = resolve(name);
        if (uuid == null) {
            return dev.prisma.ac.gui.Lang.t("Giocatore sconosciuto: ", "Unknown player: ") + name + dev.prisma.ac.gui.Lang.t(" (deve essere entrato di recente).", " (they must have joined recently).");
        }
        Player online = Bukkit.getPlayer(uuid);
        String real = online != null ? online.getName() : name;
        boolean already = entries.containsKey(uuid);
        entries.put(uuid, new Entry(uuid, real, by, reason == null ? "" : reason, System.currentTimeMillis()));
        dismissed.remove(uuid); // put back by hand: no longer excluded
        save();
        if (!already && online != null && enabled) {
            startWatching(online);
        }
        return null;
    }

    /** Removed by the staff: stays among the excluded. @return the removed entry, null if it was not there */
    public Entry remove(String name) {
        UUID uuid = resolve(name);
        Entry removed = uuid == null ? null : entries.remove(uuid);
        if (removed == null) {
            for (Entry e : entries.values()) {
                if (e.name().equalsIgnoreCase(name)) {
                    removed = entries.remove(e.uuid());
                    break;
                }
            }
        }
        if (removed != null) {
            dismissed.add(removed.uuid());
            save();
            stopRecording(removed.uuid(), false);
            lastBot.remove(removed.uuid());
        }
        return removed;
    }

    /** /prisma record off: the recording is no longer ours (it is not stopped on quit). */
    public void forgetRecording(UUID uuid) {
        ourRecordings.remove(uuid);
    }

    /** 0.12.1: the UUID of a name (for reports), as for /prisma watch. null if unknown. */
    public UUID uuidOf(String name) {
        return resolve(name);
    }

    /**
     * The UUID of a name without reading the player files from disk (Bukkit.getOfflinePlayers on a large server
     * blocks): online players, Paper's cache, the list itself, the punishment history, the accounts seen.
     */
    private UUID resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        try {
            Object cached = Bukkit.class.getMethod("getOfflinePlayerIfCached", String.class).invoke(null, name);
            if (cached instanceof OfflinePlayer p) {
                return p.getUniqueId();
            }
        } catch (Throwable notPaper) {
            // Spigot: move on
        }
        for (Entry e : entries.values()) {
            if (e.name().equalsIgnoreCase(name)) {
                return e.uuid();
            }
        }
        if (plugin.getStaff() != null) {
            UUID known = plugin.getStaff().getPunishments().knownUuid(name);
            if (known != null) {
                return known;
            }
            return plugin.getStaff().getAlts().uuidOf(name);
        }
        return null;
    }

    // ------------------------------------------------------------------ join, quit, loop

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Entry e = entries.get(player.getUniqueId());
        if (!enabled || e == null) {
            return;
        }
        if (!e.name().equals(player.getName())) {
            entries.put(e.uuid(), new Entry(e.uuid(), player.getName(), e.by(), e.reason(), e.since()));
            save();
        }
        // one tick later: the player's data is ready
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) {
                announce(player, e);
                startWatching(player);
            }
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        stopRecording(event.getPlayer().getUniqueId(), entries.containsKey(event.getPlayer().getUniqueId()));
        lastBot.remove(event.getPlayer().getUniqueId());
    }

    private void announce(Player player, Entry e) {
        String reason = e.reason().isBlank() ? "" : " &7(" + e.reason() + "&7)";
        String message = "&6[S] &e" + player.getName() + dev.prisma.ac.gui.Lang.t(" &7e' entrato: e' nella lista sorvegliati", " &7joined: they are on the watchlist") + reason
                + dev.prisma.ac.gui.Lang.t(" &8da ", " &8by ") + e.by() + ", " + DATE.format(Instant.ofEpochMilli(e.since()));
        if (plugin.getStaff() != null) {
            plugin.getStaff().getAlerts().report(null, true, message);
            if (discord) {
                plugin.getStaff().getDiscord().info(dev.prisma.ac.gui.Lang.t("[Sorvegliato] ", "[Watched] ") + player.getName() + dev.prisma.ac.gui.Lang.t(" e' entrato", " joined")
                        + (e.reason().isBlank() ? "" : " (" + e.reason() + ")"));
            }
        }
    }

    private void startWatching(Player player) {
        if (!enabled || !record || plugin.getRecorder() == null) {
            return;
        }
        PlayerData data = plugin.getDataManager().get(player.getUniqueId());
        if (data == null || plugin.getRecorder().isRecording(player.getUniqueId())) {
            return;
        }
        plugin.getRecorder().start(data, DataFiles.WATCHED_LABEL);
        ourRecordings.put(player.getUniqueId(), System.currentTimeMillis());
    }

    private void stopRecording(UUID uuid, boolean tell) {
        if (ourRecordings.remove(uuid) == null || plugin.getRecorder() == null) {
            return;
        }
        File saved = plugin.getRecorder().stop(uuid);
        if (tell && saved != null && plugin.getStaff() != null) {
            Entry e = entries.get(uuid);
            plugin.getStaff().getAlerts().report(null, true, "&6[S] &e" + (e == null ? uuid : e.name())
                    + dev.prisma.ac.gui.Lang.t(" &7traccia salvata in &frecords/", " &7trace saved in &frecords/") + saved.getName());
        }
    }

    /** Every second: recording duration limit, test bot on watched players who are fighting. */
    private void tick() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> r : new ArrayList<>(ourRecordings.entrySet())) {
            if (now - r.getValue() > recordMaxMs) {
                stopRecording(r.getKey(), true); // the next one at the following join
            }
        }
        if (!enabled || botEveryMs <= 0L || entries.isEmpty() || plugin.getStaff() == null) {
            return;
        }
        // same gates as the automatic tests: aurabot check enabled, server not silent
        if (!plugin.getSettings().isCheckEnabled("aurabot") || plugin.getSettings().isSilent()) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!entries.containsKey(player.getUniqueId())) {
                continue;
            }
            PlayerData data = plugin.getDataManager().get(player.getUniqueId());
            if (data == null || !data.isInCombat(5000L)) {
                continue;
            }
            Long last = lastBot.get(player.getUniqueId());
            if (last != null && now - last < botEveryMs) {
                continue;
            }
            String error = plugin.getStaff().getTests().start("bot", player, null, true);
            // even if it does not start (creative, vehicle, already in a test) retry in 30 seconds, not immediately
            lastBot.put(player.getUniqueId(), error == null ? now : now - botEveryMs + 30_000L);
        }
    }

    /** At startup, on another thread: the watched players' traces older than recordKeepDays. */
    private void deleteOldRecordings() {
        File folder = new File(plugin.getDataFolder(), "records");
        // the older builds' label too: those recordings keep their names
        File[] files = folder.listFiles((dir, n) -> (n.startsWith(DataFiles.WATCHED_LABEL + "_")
                || n.startsWith(DataFiles.OLD_WATCHED_LABEL + "_")) && n.endsWith(".csv"));
        if (files == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - recordKeepMs;
        int deleted = 0;
        for (File f : files) {
            if (f.lastModified() < cutoff && f.delete()) {
                deleted++;
            }
        }
        if (deleted > 0) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("Cancellate ", "Deleted ") + deleted + dev.prisma.ac.gui.Lang.t(" tracce di sorvegliati piu' vecchie di ", " watched-player traces older than ")
                    + (recordKeepMs / (24 * 3600 * 1000)) + dev.prisma.ac.gui.Lang.t(" giorni.", " days."));
        }
    }

    /** For /prisma info. */
    public String describe(UUID uuid) {
        Entry e = entry(uuid);
        if (e == null) {
            return null;
        }
        return dev.prisma.ac.gui.Lang.t("&6si' &7", "&6yes &7") + (e.reason().isBlank() ? "" : "(" + e.reason() + ") ") + dev.prisma.ac.gui.Lang.t("&8da ", "&8by ") + e.by() + ", "
                + DATE.format(Instant.ofEpochMilli(e.since()));
    }

    /** For /prisma watchlist. */
    public List<String> lines() {
        List<String> out = new ArrayList<>();
        for (Entry e : list()) {
            boolean online = Bukkit.getPlayer(e.uuid()) != null;
            out.add((online ? "&a● " : "&8● ") + "&f" + e.name()
                    + (e.reason().isBlank() ? "" : " &7- " + e.reason())
                    + " &8(" + e.by() + ", " + DATE.format(Instant.ofEpochMilli(e.since())) + ")");
        }
        return out;
    }
}
