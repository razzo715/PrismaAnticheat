package dev.prisma.ac.staff;

import com.github.retrooper.packetevents.PacketEvents;
import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.listener.PacketLimiter;
import dev.prisma.ac.listener.ZoneService;
import dev.prisma.ac.log.DataFiles;
import dev.prisma.ac.log.FlagLog;
import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.log.ReplayService;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The staff's work tools added in 0.12, in one place:
 * <ul>
 *   <li>flag history on file ({@code /prisma logs});</li>
 *   <li>check statistics and false positives ({@code /prisma stats}, [FP]);</li>
 *   <li>replay saved as evidence at every ban;</li>
 *   <li>zones without checks (worlds, regions) and exemptions ({@code /prisma exempt}, API);</li>
 *   <li>packet limiter (anti-crash).</li>
 * </ul>
 * Grouped alerts and personal filters are in {@link Alerts}.
 *
 * The plugin creates it before the staff; the staff calls {@link #load} again at
 * every reload and at every change from the GUI.
 */
public final class StaffTools implements Listener {

    private final PrismaPlugin plugin;
    private final FlagLog flagLog;
    private final dev.prisma.ac.log.StaffAudit audit;
    private final FlagStats stats;
    private final ReplayService replays;
    private final ZoneService zones;
    private final PacketLimiter limiter;

    private volatile boolean consoleFlags;
    private volatile long groupWindowMs = 5000L;
    private volatile boolean alertButtons = true;
    private volatile double warnPercent = 20.0;

    public StaffTools(PrismaPlugin plugin) {
        this.plugin = plugin;
        File folder = plugin.getDataFolder();
        this.flagLog = new FlagLog(folder, plugin.getLogger());
        this.audit = new dev.prisma.ac.log.StaffAudit(folder, plugin.getLogger());
        // risky actions (appointments, exemptions from every check, console commands) also go to Discord
        audit.setNotifier(message -> {
            if (plugin.getStaff() != null) {
                plugin.getStaff().getDiscord().info(message);
            }
        });
        dev.prisma.ac.log.StaffAudit.install(audit);
        this.stats = new FlagStats(DataFiles.pick(new File(folder, DataFiles.FLAGS), DataFiles.FALSE_POSITIVES));
        this.replays = new ReplayService(plugin, folder);
        this.zones = new ZoneService(plugin);
        this.limiter = new PacketLimiter(plugin);
    }

    /** onEnable, before the staff (which calls {@link #load}). */
    public void enable() {
        load(plugin.getConfig());
        flagLog.start();
        audit.start();
        stats.load(System.currentTimeMillis());
        PacketEvents.getAPI().getEventManager().registerListener(limiter);
        // 0.12: keepalive (pingspoof), mount positions and jumps (mountspeed)
        PacketEvents.getAPI().getEventManager().registerListener(
                new dev.prisma.ac.listener.ExtraPacketListener(plugin.getDataManager()));
        dev.prisma.ac.listener.MountSampler mounts = new dev.prisma.ac.listener.MountSampler(plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, mounts::tick, 20L, 2L);
        Bukkit.getPluginManager().registerEvents(limiter, plugin);
        Bukkit.getPluginManager().registerEvents(this, plugin);

        Bukkit.getScheduler().runTaskTimer(plugin, zones::tick, 20L, 10L);
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (plugin.getStaff() != null) {
                plugin.getStaff().getAlerts().flushGroups();
            }
        }, 10L, 10L);
        Bukkit.getScheduler().runTaskTimer(plugin, flagLog::flushAsync, 40L, 40L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::sampleOnline, 20L, 400L);
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            replays.tick();
            limiter.prune();
        }, 1200L, 1200L);
    }

    /** Reads the config sections (startup, /prisma reload, changes from the GUI). */
    public void load(FileConfiguration config) {
        flagLog.configure(config.getBoolean("logs.enabled", true), config.getInt("logs.keepDays", 30),
                config.getInt("logs.maxLinesPerPlayer", 20_000));
        consoleFlags = config.getBoolean("logs.console", false);
        audit.configure(config.getBoolean("audit.enabled", true), config.getInt("audit.keepDays", 365),
                config.getBoolean("audit.discord", true), config.getDouble("audit.apiLongSeconds", 60.0),
                config.getDouble("audit.apiSummaryMinutes", 10.0));
        groupWindowMs = (long) (Math.max(0.0, config.getDouble("alert-group-seconds", 5.0)) * 1000L);
        alertButtons = config.getBoolean("alert-buttons", true);
        warnPercent = Math.max(1.0, config.getDouble("stats.warnPercent", 20.0));
        replays.load(config);
        zones.load(config);
    }

    public void disable() {
        flagLog.shutdown();
        audit.shutdown();
        if (dev.prisma.ac.log.StaffAudit.get() == audit) {
            dev.prisma.ac.log.StaffAudit.install(null);
        }
        replays.shutdown();
    }

    /** Every flag, from the main thread (after the bypass checks). */
    public void onFlag(PlayerData data, Check check, String info) {
        Player player = org.bukkit.Bukkit.getPlayer(data.getUuid());
        String world = player == null ? "-" : player.getWorld().getName();
        long now = System.currentTimeMillis();
        flagLog.record(data.getUuid(), data.getName(), new FlagLog.Entry(now, check.getName(), check.getCategory(),
                data.getTotalVl(), data.getTransactionPing(), world, info));
        stats.onFlag(check.getName(), check.getCategory(), data.getUuid(), info, now);
        if (consoleFlags) {
            plugin.getLogger().info("[flag] " + data.getName() + " -> " + check.getName() + " (" + info + ")");
        }
    }

    private void sampleOnline() {
        List<UUID> online = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            online.add(player.getUniqueId());
            flagLog.remember(player.getUniqueId(), player.getName());
        }
        stats.sampleOnline(online, System.currentTimeMillis());
    }

    /** Before the plugin removes the data (MONITOR): the replay stays for a while, alert groups are closed. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        PlayerData data = plugin.getDataManager().get(event.getPlayer().getUniqueId());
        if (data != null) {
            replays.onQuit(data);
        }
        stats.forget(event.getPlayer().getUniqueId());
        if (plugin.getStaff() != null) {
            plugin.getStaff().getAlerts().forget(event.getPlayer().getUniqueId());
        }
    }

    /**
     * A punishment went out (ban, kick, or ban queued for the
     * banwave): saves the replay as evidence. Main thread.
     */
    public void onPunish(UUID uuid, String name, String reason, String by, boolean ban) {
        if (uuid == null) {
            uuid = flagLog.uuidOf(name);
        }
        replays.onPunish(uuid, name, reason, by, ban);
    }

    /** The UUID of a name, even offline: online, seen in flags, seen by punishments. */
    public UUID resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        UUID uuid = flagLog.uuidOf(name);
        if (uuid == null && plugin.getStaff() != null) {
            uuid = plugin.getStaff().getPunishments().knownUuid(name);
        }
        return uuid;
    }

    public dev.prisma.ac.log.StaffAudit getAudit() {
        return audit;
    }

    public FlagLog getFlagLog() {
        return flagLog;
    }

    public FlagStats getStats() {
        return stats;
    }

    public ReplayService getReplays() {
        return replays;
    }

    public ZoneService getZones() {
        return zones;
    }

    public long getGroupWindowMs() {
        return groupWindowMs;
    }

    public boolean isAlertButtons() {
        return alertButtons;
    }

    public double getWarnPercent() {
        return warnPercent;
    }
}
