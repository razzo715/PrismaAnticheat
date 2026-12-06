package dev.prisma.ac.esp;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps each player's "floor" up to date for {@link DepthMask}:
 * every 2 ticks, and immediately when they join, teleport or respawn (before
 * the destination chunks are sent).
 *
 * Someone falling fast gets an extra margin (how far they drop in about 12 ticks):
 * the chunks below them arrive real before they get there.
 */
public final class DepthTracker implements Listener {

    /** beyond this many blocks in 2 ticks it is not a fall, it is a teleport */
    private static final double MAX_DROP = 20.0;

    private final PrismaPlugin plugin;
    private final Map<UUID, Double> lastY = new HashMap<>();

    public DepthTracker(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            AntiXrayService xray = plugin.getAntiXray();
            if (xray == null) {
                return;
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                double y = player.getLocation().getY();
                Double before = lastY.put(player.getUniqueId(), y);
                double drop = before == null ? 0.0 : before - y;
                if (drop < 0.0 || drop > MAX_DROP) {
                    drop = 0.0;
                }
                xray.updateFloor(player, drop * 6.0);
            }
        }, 20L, 2L);
        for (Player player : Bukkit.getOnlinePlayers()) {
            plugin.getAntiXray().setFloorSilently(player, player.getLocation());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        plugin.getAntiXray().setFloorSilently(event.getPlayer(), event.getPlayer().getLocation());
    }

    /**
     * Teleport: the destination floor applies immediately, so the
     * new chunks are sent correctly. If it got lower in the same world, on the
     * next tick the chunks already loaded around the arrival point are resent too.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Location to = event.getTo();
        if (to == null) {
            return;
        }
        Player player = event.getPlayer();
        lastY.put(player.getUniqueId(), to.getY());
        boolean sameWorld = event.getFrom().getWorld() != null && event.getFrom().getWorld().equals(to.getWorld());
        int previous = plugin.getAntiXray().setFloorSilently(player, to);
        lowered(player, to, previous, sameWorld);
    }

    /** The floor got lower and the chunks around the arrival point had already been sent: they are resent. */
    private void lowered(Player player, Location to, int previous, boolean sameWorld) {
        int now = plugin.getAntiXray().getFloor(player);
        if (!sameWorld || previous == DepthMask.NONE || (now != DepthMask.NONE && now >= previous)) {
            return;
        }
        plugin.getAntiXray().refreshNear(player, to);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        lastY.put(player.getUniqueId(), event.getRespawnLocation().getY());
        // (the respawn sends all chunks from scratch anyway)
        plugin.getAntiXray().setFloorSilently(player, event.getRespawnLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        lastY.remove(event.getPlayer().getUniqueId());
    }
}
