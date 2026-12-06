package dev.prisma.ac.compat;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.Settings;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.BlockWorld;
import dev.prisma.ac.platform.ConfigView;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.platform.PlayerHandle;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.File;
import java.util.UUID;
import java.util.logging.Logger;

/** The Bukkit/Paper platform: the plugin's services behind the platform-independent core. */
public final class BukkitPlatform extends Platform {

    private final PrismaPlugin plugin;
    private volatile Boolean proxy;

    public BukkitPlatform(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public Logger logger() {
        return plugin.getLogger();
    }

    @Override
    public File dataFolder() {
        return plugin.getDataFolder();
    }

    @Override
    public boolean isRunning() {
        return plugin.isEnabled();
    }

    @Override
    public Settings settings() {
        return plugin.getSettings();
    }

    @Override
    public ConfigView config() {
        return new BukkitConfigView(plugin.getConfig());
    }

    @Override
    public String name() {
        return "bukkit";
    }

    @Override
    public void runSync(Runnable task) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    @Override
    public void runAsync(Runnable task) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }
    }

    @Override
    public PlayerHandle player(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        return player == null ? null : new BukkitPlayerHandle(player);
    }

    @Override
    public BlockWorld world(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        return player == null ? null : new BukkitBlockWorld(player.getWorld());
    }

    @Override
    public boolean allowFlag(PlayerData data, Check check, String info, boolean punishable) {
        // v8.2: staff in vanish fly, teleport, pass through things: no alerts, no cancelled hits, no punishments
        if (plugin.getVanish() != null && plugin.getVanish().isVanished(data.getUuid())) {
            return false;
        }
        // API: another plugin can cancel the flag (jump pads, minigames...)
        if (dev.prisma.ac.api.PrismaFlagEvent.hasListeners()) {
            dev.prisma.ac.api.PrismaFlagEvent event = new dev.prisma.ac.api.PrismaFlagEvent(
                    Bukkit.getPlayer(data.getUuid()), data.getUuid(), data.getName(), check.getName(),
                    check.getCategory(), info, data.getTotalVl(), punishable);
            plugin.getServer().getPluginManager().callEvent(event);
            return !event.isCancelled();
        }
        return true;
    }

    @Override
    public void handleViolation(PlayerData data, Check check, String info) {
        plugin.handleViolation(data, check, info);
    }

    @Override
    public void sendDebug(PlayerData data, String message) {
        plugin.sendDebug(data, message);
    }

    @Override
    public dev.prisma.ac.record.RecorderService recorder() {
        return plugin.getRecorder();
    }

    @Override
    public dev.prisma.ac.ml.AimModel aimModel() {
        return plugin.getModel();
    }

    @Override
    public dev.prisma.ac.check.combat.AuraBotCheck.Bot testBot(UUID player) {
        return dev.prisma.ac.staff.test.AuraBot.of(player);
    }

    @Override
    public boolean onUpdateSign(com.github.retrooper.packetevents.event.PacketReceiveEvent event, PlayerData data) {
        return plugin.getModCheck() != null && plugin.getModCheck().onUpdateSign(event, data);
    }

    @Override
    public boolean behindProxy() {
        Boolean known = proxy;
        if (known == null) {
            known = BukkitProxy.behindProxy();
            proxy = known;
        }
        return known;
    }

    /** /tick, read at most every 250 ms (it is asked on every client tick); false once the API is missing. */
    private volatile boolean tickApi = true;
    private volatile double tickRate = 20.0;
    private volatile long tickRateAt;

    @Override
    public double tickRate() {
        if (!tickApi) {
            return 20.0;
        }
        long now = System.nanoTime();
        if (now - tickRateAt < 250_000_000L) {
            return tickRate;
        }
        try {
            org.bukkit.ServerTickManager ticks = Bukkit.getServerTickManager();
            tickRate = ticks.isFrozen() || ticks.isStepping() || ticks.isSprinting() ? -1.0 : ticks.getTickRate();
        } catch (Throwable missing) {
            tickApi = false; // servers without /tick: always 20
            tickRate = 20.0;
        }
        tickRateAt = now;
        return tickRate;
    }

    /** Loads the core settings and the Bukkit-only sections (Floodgate) from the plugin's config. */
    public static void loadSettings(Settings settings, org.bukkit.configuration.file.FileConfiguration config) {
        settings.load(new BukkitConfigView(config));
        Floodgate.locator = () -> {
            org.bukkit.plugin.Plugin floodgate = Bukkit.getPluginManager().getPlugin("floodgate");
            return floodgate != null && floodgate.isEnabled() ? floodgate.getClass().getClassLoader() : null;
        };
        Floodgate.load(new BukkitConfigView(config), BukkitProxy.behindProxy());
    }
}
