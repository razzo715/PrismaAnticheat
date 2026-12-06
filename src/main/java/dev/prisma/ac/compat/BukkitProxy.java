package dev.prisma.ac.compat;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

/** Bukkit/Paper: whether the server sits behind a proxy (read from spigot.yml and the Paper configs). */
public final class BukkitProxy {

    private BukkitProxy() {
    }

    /**
     * true if the server is behind a proxy (BungeeCord or Velocity): the TCP connection it sees is the one with
     * the proxy, so its ping is not the player's.
     */
    @SuppressWarnings("deprecation")
    public static boolean behindProxy() {
        try {
            if (Bukkit.spigot().getSpigotConfig().getBoolean("settings.bungeecord", false)) {
                return true;
            }
        } catch (Throwable ignored) {
            // without spigot.yml
        }
        try {
            // the method of the public interface (CraftServer's real class is not public)
            Object spigot = Bukkit.spigot();
            Object paper = Server.Spigot.class.getMethod("getPaperConfig").invoke(spigot);
            if (paper instanceof ConfigurationSection section
                    && (section.getBoolean("proxies.velocity.enabled", false)
                    || section.getBoolean("proxies.proxy-protocol", false)
                    || section.getBoolean("settings.velocity-support.enabled", false))) {
                return true;
            }
        } catch (Throwable ignored) {
            // not Paper, or the API changed
        }
        try {
            // Paper 1.19+: config/paper-global.yml, next to the server folder
            java.io.File global = new java.io.File("config", "paper-global.yml");
            if (global.isFile()) {
                YamlConfiguration yml =
                        YamlConfiguration.loadConfiguration(global);
                // Velocity, or a proxy in front (TCPShield, HAProxy...) with the PROXY protocol
                if (yml.getBoolean("proxies.velocity.enabled", false) || yml.getBoolean("proxies.proxy-protocol", false)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // unreadable file
        }
        return false;
    }
}
