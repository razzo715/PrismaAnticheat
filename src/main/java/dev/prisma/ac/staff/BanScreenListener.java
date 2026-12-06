package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.BanEntry;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.util.concurrent.TimeUnit;

/**
 * Whoever was banned by PrismaAC and tries to rejoin sees the PrismaAC
 * screen (reason, expiry, staff, appeal line) instead of Minecraft's generic
 * message. Bans from other plugins are not touched.
 *
 * <p>0.12.1: it used to listen to PlayerLoginEvent, which Paper has deprecated and which
 * on its own disables the reconfiguration APIs for all the plugins on the server
 * (in the log: "HorriblePlayerLoginEventHack ... [PrismaAC]"). Now the login is
 * refused earlier, in AsyncPlayerPreLoginEvent (Spigot and Paper), with the same
 * screen: Minecraft's ban check, which comes after, does not even
 * start. Bukkit's ban list is not made to be read from another
 * thread: the main thread reads it, and the login thread waits.
 */
public final class BanScreenListener implements Listener {

    /** How long the login thread waits for the main thread; beyond that, Minecraft's screen. */
    private static final long WAIT_SECONDS = 3L;

    private final PrismaPlugin plugin;

    public BanScreenListener(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.HIGH)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return; // another plugin has already decided (whitelist, its own ban...): do not touch
        }
        String name = event.getName();
        String screen = Bukkit.isPrimaryThread() ? screenFor(name) : onMainThread(name);
        if (screen != null) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, screen);
        }
    }

    private String onMainThread(String name) {
        try {
            return Bukkit.getScheduler().callSyncMethod(plugin, () -> screenFor(name)).get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception error) {
            // main thread stalled or plugin shutting down: Minecraft's ban check decides
            return null;
        }
    }

    /** The PrismaAC screen if this name has an active PrismaAC ban, otherwise null. Main thread. */
    private String screenFor(String name) {
        try {
            BanEntry<?> entry = plugin.getStaff().getPunishments().activeBan(name);
            if (entry == null || entry.getSource() == null || !entry.getSource().startsWith("PrismaAC")) {
                return null;
            }
            String staff = entry.getSource().contains(":") ? entry.getSource().substring(entry.getSource().indexOf(':') + 1)
                    : "PrismaAC";
            long expires = entry.getExpiration() == null ? 0L : entry.getExpiration().getTime();
            long left = expires == 0L ? 0L : Math.max(60_000L, expires - System.currentTimeMillis());
            String duration = expires == 0L ? dev.prisma.ac.gui.Lang.t("permanente", "permanent")
                    : dev.prisma.ac.gui.Lang.english() ? Text.formatDuration(left) + " left" : "ancora " + Text.formatDuration(left);
            return plugin.getStaff().getPunishments().banScreen(
                    entry.getReason() == null ? "" : entry.getReason(), duration, expires, staff);
        } catch (RuntimeException error) {
            return null; // Minecraft's screen is perfectly fine anyway
        }
    }
}
