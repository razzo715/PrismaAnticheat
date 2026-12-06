package dev.prisma.ac.gui;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;

/** Dispatches menu clicks. Every click in one of our menus is cancelled. */
public final class MenuListener implements Listener {

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        Menu menu = Menu.find(top);
        if (menu == null) {
            return;
        }
        event.setCancelled(true);
        Inventory clicked = event.getClickedInventory();
        // equals and not ==: the inventory may arrive in a new wrapper
        if (clicked == null || !clicked.equals(top)) {
            return; // click in the player's inventory: just cancelled
        }
        menu.handle(event.getRawSlot(), event.getClick());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (Menu.find(event.getView().getTopInventory()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        Menu.closed(event.getInventory());
    }
}
