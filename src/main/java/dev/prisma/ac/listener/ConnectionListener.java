package dev.prisma.ac.listener;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.DataManager;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

public final class ConnectionListener implements Listener {

    private final DataManager dataManager;

    public ConnectionListener(DataManager dataManager) {
        this.dataManager = dataManager;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        dev.prisma.ac.data.PlayerData data = dataManager.create(player.getUniqueId(), player.getName());
        // the JOIN_GAME may have gone out before the data existed: the level loads as after it
        data.onJoin();
        // 0.12.1: entities are sent to the client after join, so from here on its view is complete
        // (hits on nonexistent ids). To be safe, also the ones already nearby; if that fails, it is not judged.
        try {
            java.util.List<int[]> near = new java.util.ArrayList<>();
            for (org.bukkit.entity.Entity e : player.getNearbyEntities(160.0, 160.0, 160.0)) {
                near.add(new int[]{e.getEntityId(), e instanceof org.bukkit.entity.EnderDragon ? 1 : 0});
                // 0.12.1: vehicleonehit (boats and minecarts already nearby)
                data.getVehicleOneHitCheck().onEntitySpawn(e.getEntityId(), e.getType().name());
            }
            data.getSeenEntities().addAll(near);
            data.getSeenEntities().markComplete();
        } catch (Throwable ignored) {
            // world not ready: the view stays incomplete
        }

        PrismaPlugin plugin = PrismaPlugin.getInstance();
        if (plugin.getAppointments() != null) {
            plugin.getAppointments().apply(player); // before the alerts: an appointed staffer has prisma.admin
        }
        if (plugin.getSettings().isAlertsByDefault() && player.hasPermission("prisma.admin")) {
            plugin.getAlertViewers().add(player.getUniqueId());
        }
        if (plugin.getSuspicion() != null) {
            plugin.getSuspicion().onJoin(player.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        dataManager.remove(event.getPlayer().getUniqueId());
        PrismaPlugin.getInstance().getVisibility().forget(event.getPlayer().getUniqueId());
        PrismaPlugin.getInstance().getFakeStats().forget(event.getPlayer().getUniqueId());
        if (PrismaPlugin.getInstance().getAppointments() != null) {
            PrismaPlugin.getInstance().getAppointments().forget(event.getPlayer().getUniqueId());
        }
        PrismaPlugin.getInstance().getAlertViewers().remove(event.getPlayer().getUniqueId());
        if (PrismaPlugin.getInstance().getSuspicion() != null) {
            PrismaPlugin.getInstance().getSuspicion().onQuit(event.getPlayer().getUniqueId());
        }
        if (PrismaPlugin.getInstance().getSusCommand() != null) {
            PrismaPlugin.getInstance().getSusCommand().forget(event.getPlayer().getUniqueId());
        }
    }
}
