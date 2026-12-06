package dev.prisma.ac.listener;

import dev.prisma.ac.check.combat.AutoAnchorCheck;
import dev.prisma.ac.data.DataManager;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.data.TickTape;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * 0.12: End crystals and respawn anchors (autocrystal and autoanchor
 * checks), main thread side.
 *
 * Here we figure out WHAT was clicked (the anchor, the obsidian, with which
 * item and how many charges): the packet thread knows neither the world nor
 * the inventory. The ORDER of the packets in the tick, instead, only the
 * packet thread knows: it is carried by the stamps of the {@link TickTape},
 * which the check finds again through the position of the clicked block and
 * the hand. The server processes packets in order, so every click finds its
 * stamp.
 *
 * Everything by name ("RESPAWN_ANCHOR", "END_CRYSTAL"): no Paper classes,
 * the plugin also loads on Spigot.
 */
public final class CrystalAnchorListener implements Listener {

    private final DataManager dataManager;

    public CrystalAnchorListener(DataManager dataManager) {
        this.dataManager = dataManager;
    }

    /** The per-tick loop that closes the judgments still waiting for the client's tick end. */
    public void start(Plugin plugin) {
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private void tick() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerData data = dataManager.get(player.getUniqueId());
            if (data == null) {
                continue;
            }
            try {
                data.getAutoCrystalCheck().tickMain();
                data.getAutoAnchorCheck().tickMain();
            } catch (Throwable error) {
                // one odd player must not stop the loop for the others
            }
        }
    }

    /**
     * Every right click on a block: the tape delivers the stamp of THIS
     * packet (LOWEST: before everyone, even those who cancel it), so every
     * handler of the same click finds it again with pollUseStamp.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onAnyClick(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) {
            return;
        }
        PlayerData data = dataManager.get(event.getPlayer().getUniqueId());
        if (data == null) {
            return;
        }
        Block block = event.getClickedBlock();
        double[] point = null;
        try {
            // the clicked point relative to the block (Bukkit, also on recent Spigot)
            org.bukkit.util.Vector clicked = event.getClickedPosition();
            if (clicked != null) {
                point = new double[]{clicked.getX(), clicked.getY(), clicked.getZ()};
            }
        } catch (Throwable olderApi) {
            // API without the point: matched by block and hand
        }
        data.getTickTape().beginInteraction(block.getX(), block.getY(), block.getZ(),
                event.getHand() == EquipmentSlot.OFF_HAND ? TickTape.OFF_HAND : TickTape.MAIN_HAND, point);
    }

    /**
     * Right click on a block. HIGHEST: this is where we decide whether to
     * cancel, and a click already cancelled by others is looked at too (the
     * packet order does not depend on who cancels it).
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }
        Player player = event.getPlayer();
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null || player.hasPermission("prisma.bypass")) {
            return;
        }
        int hand = event.getHand() == EquipmentSlot.OFF_HAND ? TickTape.OFF_HAND : TickTape.MAIN_HAND;
        String clicked = block.getType().name();
        ItemStack item = event.getItem();
        String held = item == null ? "AIR" : item.getType().name();
        boolean cancel = false;

        if (clicked.equals("RESPAWN_ANCHOR")) {
            int kind = anchorKind(player, block, event.getHand(), held);
            TickTape.UseStamp stamp = data.getTickTape().pollUseStamp(block.getX(), block.getY(), block.getZ(), hand);
            cancel = data.getAutoAnchorCheck().onAnchorClick(stamp, kind, block.getX(), block.getY(), block.getZ());
        } else if (held.equals("END_CRYSTAL") && (clicked.equals("OBSIDIAN") || clicked.equals("BEDROCK"))) {
            TickTape.UseStamp stamp = data.getTickTape().pollUseStamp(block.getX(), block.getY(), block.getZ(), hand);
            cancel = data.getAutoCrystalCheck().onPlaceClick(stamp, block.getX(), block.getY(), block.getZ());
        }
        // Placing the anchor is a block like any other: it is judged by
        // scaffold (order in the tick, clicked point, crosshair) and airplace.

        if (cancel) {
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
            event.setCancelled(true);
            // The client has already removed the crystal or the glowstone
            // from its inventory (it predicts it): the real one is sent back.
            Bukkit.getScheduler().runTask(dev.prisma.ac.PrismaPlugin.getInstance(), () -> {
                if (player.isOnline()) {
                    player.updateInventory();
                }
            });
        }
    }

    /** Anchor placed (MONITOR, not cancelled): the player's client already sees it as an anchor. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAnchorPlace(org.bukkit.event.block.BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (!placed.getType().name().equals("RESPAWN_ANCHOR")) {
            return;
        }
        PlayerData data = dataManager.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.getAutoAnchorCheck().onOwnAnchorPlaced(placed.getX(), placed.getY(), placed.getZ());
        }
    }

    /**
     * Crystal placed (MONITOR, not cancelled). The crystal is about to be
     * added to the world and its spawn will go out right after: a PING now
     * reaches the client right BEFORE the spawn, and its PONG tells in which
     * tick the client saw it appear (autocrystal check, A and F).
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCrystalPlace(EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof EnderCrystal)) {
            return;
        }
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        PlayerData data = dataManager.get(player.getUniqueId());
        if (data == null) {
            return;
        }
        // The PING goes to everyone close enough to hit it: for
        // each of them, a hit arriving before their PONG is a "blind" hit.
        org.bukkit.Location at = event.getEntity().getLocation();
        for (Player viewer : at.getWorld().getPlayers()) {
            if (viewer.getLocation().distanceSquared(at) > 24.0 * 24.0) {
                continue;
            }
            PlayerData other = dataManager.get(viewer.getUniqueId());
            if (other != null) {
                other.getTransactions().send();
            }
        }
        Block block = event.getBlock();
        data.getAutoCrystalCheck().onCrystalPlaced(event.getEntity().getEntityId(),
                block.getX(), block.getY(), block.getZ());
    }

    /**
     * What this click on the anchor does, as in vanilla 1.21
     * ({@code RespawnAnchorBlock.useItemOn / useWithoutItem}).
     */
    private static int anchorKind(Player player, Block block, EquipmentSlot slot, String held) {
        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        boolean mainEmpty = main == null || main.getType().name().endsWith("AIR");
        boolean offEmpty = off == null || off.getType().name().endsWith("AIR");
        // Sneaking with something in hand the block is not used: the item is used.
        if (player.isSneaking() && !(mainEmpty && offEmpty)) {
            return AutoAnchorCheck.OTHER;
        }
        int charges;
        int max;
        try {
            org.bukkit.block.data.type.RespawnAnchor anchor =
                    (org.bukkit.block.data.type.RespawnAnchor) block.getBlockData();
            charges = anchor.getCharges();
            max = anchor.getMaximumCharges();
        } catch (Throwable notAnAnchor) {
            return AutoAnchorCheck.OTHER;
        }
        boolean glowstone = held.equals("GLOWSTONE");
        if (glowstone && charges < max) {
            return AutoAnchorCheck.CHARGE;
        }
        if (slot != EquipmentSlot.HAND) {
            return AutoAnchorCheck.OTHER;
        }
        boolean offGlowstone = off != null && off.getType().name().equals("GLOWSTONE");
        if (!glowstone && offGlowstone && charges < max) {
            // the main hand passes: the glowstone in the off hand charges it
            return AutoAnchorCheck.OTHER;
        }
        boolean works;
        try {
            works = block.getWorld().isRespawnAnchorWorks();
        } catch (Throwable api) {
            works = block.getWorld().getEnvironment() == org.bukkit.World.Environment.NETHER;
        }
        if (charges > 0 && !works) {
            return AutoAnchorCheck.EXPLODE;
        }
        return AutoAnchorCheck.OTHER;
    }
}
