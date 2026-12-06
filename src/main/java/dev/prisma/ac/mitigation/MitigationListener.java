package dev.prisma.ac.mitigation;

import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * 0.12.1: enforces the corrections on the main thread (placements, breaks and clicks cancelled after a flag) and
 * keeps the safe position where needed: a teleport (including the setback itself), a respawn, a world
 * change move it to the destination.
 */
public final class MitigationListener implements Listener {

    private final DataManager dataManager;

    public MitigationListener(DataManager dataManager) {
        this.dataManager = dataManager;
    }

    private PlayerData data(Player player) {
        return player == null || player.hasPermission("prisma.bypass") ? null : dataManager.get(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        PlayerData data = data(event.getPlayer());
        if (data != null && data.getMitigation().isPlacingBlocked(dev.prisma.ac.util.Clock.millis())) {
            event.setCancelled(true);
            Mitigation.countBlockCancelled(data);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        PlayerData data = data(event.getPlayer());
        if (data != null && data.getMitigation().isBreakingBlocked(dev.prisma.ac.util.Clock.millis())) {
            event.setCancelled(true);
            Mitigation.countBlockCancelled(data);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        PlayerData data = data(player);
        if (data != null && data.getMitigation().areClicksBlocked(dev.prisma.ac.util.Clock.millis())) {
            event.setCancelled(true);
        }
    }

    /** Auto totem: the hand swap (F key) like the clicks. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        PlayerData data = data(event.getPlayer());
        if (data != null && data.getMitigation().areClicksBlocked(dev.prisma.ac.util.Clock.millis())) {
            event.setCancelled(true);
        }
    }

    /**
     * Fast use: the held item is not used (experience bottles, throwables, fireworks). Doors and blocks still
     * open: only the use of the item is denied. Events already "cancelled" too (clicks in the air).
     */
    @EventHandler(priority = EventPriority.LOW)
    public void onUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK
                || event.getItem() == null) {
            return;
        }
        PlayerData data = data(event.getPlayer());
        if (data != null && data.getMitigation().isUseBlocked(dev.prisma.ac.util.Clock.millis())) {
            event.setUseItemInHand(Event.Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        reset(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        reset(event.getPlayer(), event.getRespawnLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorld(PlayerChangedWorldEvent event) {
        reset(event.getPlayer(), event.getPlayer().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        reset(event.getPlayer(), event.getPlayer().getLocation());
    }

    private void reset(Player player, Location to) {
        PlayerData data = player == null ? null : dataManager.get(player.getUniqueId());
        if (data == null) {
            return;
        }
        if (to == null) {
            data.getMitigation().forget();
            return;
        }
        data.getMitigation().resetTo(to.getX(), to.getY(), to.getZ(), dev.prisma.ac.util.Clock.millis());
    }
}
