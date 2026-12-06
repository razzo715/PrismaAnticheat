package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Join and quit: name -> UUID index of the history, punishment scores. */
public final class StaffListener implements Listener {

    private final PrismaPlugin plugin;

    public StaffListener(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        plugin.getStaff().getPunishments().remember(event.getPlayer().getName(), event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        plugin.getPunishments().forget(event.getPlayer().getUniqueId());
        plugin.getStaff().forget(event.getPlayer().getUniqueId());
        plugin.getStaff().getChat().cancel(event.getPlayer());
    }
}
