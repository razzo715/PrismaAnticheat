package dev.prisma.ac.sus;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The sus list GUI: one head per suspect, most suspicious first.
 *
 * <pre>
 *   left click       teleport to them (in vanish, see sus.vanishOnTeleport)
 *   right click      info card in chat (recent flags, checks, ping)
 *   shift + click    real-time buffer debug on/off
 * </pre>
 * Bottom row: vanish on/off, go back, refresh, alerts on/off, close.
 * The open menu refreshes itself every 2 seconds.
 */
public final class SusMenu implements InventoryHolder {

    private static final int SIZE = 54;
    private static final int SLOT_VANISH = 45;
    private static final int SLOT_BACK = 47;
    private static final int SLOT_REFRESH = 49;
    private static final int SLOT_ALERTS = 51;
    private static final int SLOT_CLOSE = 53;

    /**
     * Open menus, by inventory. The menu is recognized by comparing
     * the inventory, not with getHolder(): on Spigot getHolder() of a chest
     * builds a copy of the block on every click, across the whole server.
     * Main thread only.
     */
    private static final Map<Inventory, SusMenu> OPEN = new HashMap<>();

    private final PrismaPlugin plugin;
    private final Player viewer;
    private final Map<Integer, UUID> slots = new HashMap<>();
    /** Displayed order: the automatic refresh does not reshuffle it. */
    private final List<UUID> order = new ArrayList<>();
    private Inventory inventory;

    private SusMenu(PrismaPlugin plugin, Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    public static void open(PrismaPlugin plugin, Player viewer) {
        SusMenu menu = new SusMenu(plugin, viewer);
        List<SuspicionService.Suspect> list = plugin.getSuspicion().snapshot();
        menu.inventory = Bukkit.createInventory(menu, SIZE, color(dev.prisma.ac.gui.Theme.title("&8Sus list &7(" + list.size() + ")")));
        menu.render(list);
        viewer.openInventory(menu.inventory);
        OPEN.put(menu.inventory, menu);
    }

    /** On shutdown: no menu must stay open without anyone handling it. */
    public static void closeAll() {
        for (SusMenu menu : new ArrayList<>(OPEN.values())) {
            if (menu.viewer.isOnline() && menu.inventory.equals(menu.viewer.getOpenInventory().getTopInventory())) {
                menu.viewer.closeInventory();
            }
        }
        OPEN.clear();
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    /**
     * Every 2 seconds from the main thread. The order stays the one from when you
     * opened it (or pressed Refresh): if it reshuffled on its own, a click
     * arriving right after would take you to the wrong player. New
     * suspects are appended at the end, whoever leaves the list disappears.
     */
    public static void refreshAll() {
        java.util.Iterator<Map.Entry<Inventory, SusMenu>> it = OPEN.entrySet().iterator();
        while (it.hasNext()) {
            SusMenu menu = it.next().getValue();
            if (!menu.viewer.isOnline() || !menu.inventory.equals(menu.viewer.getOpenInventory().getTopInventory())) {
                it.remove();
                continue;
            }
            List<SuspicionService.Suspect> fresh = menu.plugin.getSuspicion().snapshot();
            Map<UUID, SuspicionService.Suspect> byId = new HashMap<>();
            for (SuspicionService.Suspect s : fresh) {
                byId.put(s.uuid, s);
            }
            List<SuspicionService.Suspect> stable = new ArrayList<>();
            for (UUID uuid : menu.order) {
                SuspicionService.Suspect s = byId.remove(uuid);
                if (s != null) {
                    stable.add(s);
                }
            }
            for (SuspicionService.Suspect s : fresh) {
                if (byId.containsKey(s.uuid)) {
                    stable.add(s);
                }
            }
            menu.render(stable);
        }
    }

    private void render(List<SuspicionService.Suspect> list) {
        SuspicionService suspicion = plugin.getSuspicion();
        inventory.clear();
        slots.clear();
        order.clear();
        int slot = 0;
        for (SuspicionService.Suspect s : list) {
            if (slot >= SLOT_VANISH) {
                break;
            }
            inventory.setItem(slot, head(s, suspicion));
            slots.put(slot, s.uuid);
            order.add(s.uuid);
            slot++;
        }
        if (list.isEmpty()) {
            inventory.setItem(22, item(Material.LIME_DYE, dev.prisma.ac.gui.Lang.t("&aNessun sospetto", "&aNo suspects"),
                    dev.prisma.ac.gui.Lang.t("&7Nessuno ha superato ", "&7Nobody has gone above ") + SuspicionService.round(suspicion.getMinScore()) + dev.prisma.ac.gui.Lang.t(" punti.", " points."),
                    dev.prisma.ac.gui.Lang.t("&7La lista si riempie da sola coi flag dei check.", "&7The list fills up by itself from check flags.")));
        }

        ItemStack glass = item(dev.prisma.ac.gui.Items.material(dev.prisma.ac.gui.Theme.border()), " ");
        for (int i = SLOT_VANISH; i < SIZE; i++) {
            inventory.setItem(i, glass);
        }
        boolean vanished = plugin.getVanish() != null && plugin.getVanish().isVanished(viewer);
        inventory.setItem(SLOT_VANISH, item(vanished ? Material.ENDER_EYE : Material.ENDER_PEARL,
                vanished ? dev.prisma.ac.gui.Lang.t("&bVanish: &aATTIVO", "&bVanish: &aON") : dev.prisma.ac.gui.Lang.t("&bVanish: &cspento", "&bVanish: &coff"),
                dev.prisma.ac.gui.Lang.t("&7Clicca per ", "&7Click to ") + (vanished ? dev.prisma.ac.gui.Lang.t("tornare visibile", "become visible again") : dev.prisma.ac.gui.Lang.t("sparire (anche dalla tab)", "vanish (from the tab list too)"))));
        if (plugin.getSusCommand() != null && plugin.getSusCommand().hasBack(viewer)) {
            inventory.setItem(SLOT_BACK, item(Material.COMPASS, dev.prisma.ac.gui.Lang.t("&eTorna indietro", "&eGo back"),
                    dev.prisma.ac.gui.Lang.t("&7Dove eri prima dell'ultimo teletrasporto", "&7Where you were before the last teleport"), "&8(/sus back)"));
        }
        inventory.setItem(SLOT_REFRESH, item(Material.CLOCK, dev.prisma.ac.gui.Lang.t("&fAggiorna", "&fRefresh"),
                dev.prisma.ac.gui.Lang.t("&7Il punteggio sale coi flag (peso del check,", "&7The score rises with flags (check weight,"),
                dev.prisma.ac.gui.Lang.t("&7di piu' se i check sono di categorie diverse)", "&7more if the checks are from different categories)"),
                dev.prisma.ac.gui.Lang.t("&7e si dimezza ogni ", "&7and halves every ") + SuspicionService.round(suspicion.getHalfLifeMinutes()) + dev.prisma.ac.gui.Lang.t(" minuti.", " minutes."),
                dev.prisma.ac.gui.Lang.t("&8Si aggiorna da solo ogni 2 secondi.", "&8Refreshes by itself every 2 seconds.")));
        boolean alerts = plugin.getAlertViewers().contains(viewer.getUniqueId());
        inventory.setItem(SLOT_ALERTS, item(Material.BELL, alerts ? dev.prisma.ac.gui.Lang.t("&fAlert: &aaccesi", "&fAlerts: &aon") : dev.prisma.ac.gui.Lang.t("&fAlert: &cspenti", "&fAlerts: &coff"),
                dev.prisma.ac.gui.Lang.t("&7Clicca per ", "&7Click to ") + (alerts ? dev.prisma.ac.gui.Lang.t("spegnerli", "turn them off") : dev.prisma.ac.gui.Lang.t("accenderli", "turn them on"))));
        inventory.setItem(SLOT_CLOSE, item(Material.BARRIER, dev.prisma.ac.gui.Lang.t("&cChiudi", "&cClose")));
    }

    private ItemStack head(SuspicionService.Suspect s, SuspicionService suspicion) {
        ItemStack stack = new ItemStack(s.isOnline() ? Material.PLAYER_HEAD : Material.SKELETON_SKULL);
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof SkullMeta && s.isOnline()) {
            Player online = Bukkit.getPlayer(s.uuid);
            OfflinePlayer owner = online != null ? online : Bukkit.getOfflinePlayer(s.uuid);
            try {
                ((SkullMeta) meta).setOwningPlayer(owner);
            } catch (Throwable ignored) {
                // head without skin: doesn't matter
            }
        }
        String c = suspicion.color(s.score);
        meta.setDisplayName(color(c + s.name + " &8- " + c + SuspicionService.round(s.score)
                + " &8(" + suspicion.level(s.score) + ")"));
        List<String> lore = new ArrayList<>();
        if (!s.recent.isEmpty()) {
            SuspicionService.Flag last = s.recent.get(0);
            lore.add(dev.prisma.ac.gui.Lang.t("&7Ultimo flag: &f", "&7Last flag: &f") + SuspicionService.ago(last.at) + " &8- &b" + last.check);
            lore.add("&8  " + SusCommand.cut(last.info, 42));
        }
        if (!s.counts.isEmpty()) {
            lore.add(dev.prisma.ac.gui.Lang.t("&7Check (ultimi 10 min):", "&7Checks (last 10 min):"));
            int n = 0;
            for (Map.Entry<String, Integer> e : s.counts.entrySet()) {
                if (n++ >= 5) {
                    break;
                }
                lore.add("&8 • &b" + e.getKey() + " &7x" + e.getValue());
            }
        }
        Player online = Bukkit.getPlayer(s.uuid);
        if (online != null) {
            PlayerData data = plugin.getDataManager().get(s.uuid);
            if (data != null) {
                lore.add("&7Ping: &f" + data.getTransactionPing() + "ms &8| &7VL: &f"
                        + MathUtil.round(data.getTotalVl(), 1)
                        + (data.isInCombat(3000L) ? dev.prisma.ac.gui.Lang.t(" &8| &cin combattimento", " &8| &cin combat") : ""));
            }
            String where = online.getWorld().getName();
            if (online.getWorld() == viewer.getWorld()) {
                where += " &8(" + (int) online.getLocation().distance(viewer.getLocation()) + dev.prisma.ac.gui.Lang.t(" blocchi da te)", " blocks from you)");
            }
            lore.add(dev.prisma.ac.gui.Lang.t("&7Mondo: &f", "&7World: &f") + where);
            lore.add("");
            boolean vanishTp = plugin.getConfig().getBoolean("sus.vanishOnTeleport", true);
            lore.add(dev.prisma.ac.gui.Lang.t("&eClick sinistro &7» teletrasporto", "&eLeft click &7» teleport") + (vanishTp ? " &8(in vanish)" : ""));
            lore.add(dev.prisma.ac.gui.Lang.t("&eClick destro &7» scheda in chat", "&eRight click &7» info card in chat"));
            boolean debugging = data != null && data.getDebugViewers().contains(viewer.getUniqueId());
            lore.add("&eShift+click &7» debug " + (debugging ? dev.prisma.ac.gui.Lang.t("&aattivo", "&aon") : dev.prisma.ac.gui.Lang.t("&8spento", "&8off")));
            lore.add(dev.prisma.ac.gui.Lang.t("&eQ &7» menu punizioni", "&eQ &7» punishment menu"));
        } else {
            lore.add(dev.prisma.ac.gui.Lang.t("&8Offline da ", "&8Offline for ") + SuspicionService.ago(s.offlineSince).replace(" fa", "").replace(" ago", ""));
            lore.add(dev.prisma.ac.gui.Lang.t("&eQ &7» menu punizioni", "&eQ &7» punishment menu"));
        }
        List<String> colored = new ArrayList<>();
        for (String line : lore) {
            colored.add(color(line));
        }
        meta.setLore(colored);
        stack.setItemMeta(meta);
        return stack;
    }

    private static ItemStack item(Material material, String name, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(dev.prisma.ac.gui.Theme.name(name)));
            List<String> lines = new ArrayList<>();
            for (String line : dev.prisma.ac.gui.Theme.lore(java.util.Arrays.asList(lore))) {
                lines.add(color(line));
            }
            meta.setLore(lines);
            dev.prisma.ac.gui.Items.hideExtras(meta);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private static String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text);
    }

    private void click(int slot, ClickType click) {
        SusCommand actions = plugin.getSusCommand();
        if (slot == SLOT_CLOSE) {
            later(viewer::closeInventory);
            return;
        }
        if (slot == SLOT_REFRESH) {
            render(plugin.getSuspicion().snapshot());
            return;
        }
        if (slot == SLOT_VANISH) {
            if (plugin.getVanish() == null || !viewer.hasPermission("prisma.vanish")) {
                viewer.sendMessage(color(dev.prisma.ac.gui.Lang.t("&cNon hai prisma.vanish.", "&cYou don't have prisma.vanish.")));
                return;
            }
            plugin.getVanish().toggle(viewer);
            render(plugin.getSuspicion().snapshot());
            return;
        }
        if (slot == SLOT_BACK && actions != null && actions.hasBack(viewer)) {
            later(() -> {
                viewer.closeInventory();
                actions.back(viewer);
            });
            return;
        }
        if (slot == SLOT_ALERTS) {
            if (!plugin.getAlertViewers().remove(viewer.getUniqueId())) {
                plugin.getAlertViewers().add(viewer.getUniqueId());
            }
            render(plugin.getSuspicion().snapshot());
            return;
        }
        UUID uuid = slots.get(slot);
        if (uuid == null || actions == null) {
            return;
        }
        // Q: the punishment menu (/ban) of that player, even if offline.
        if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
            if (!viewer.hasPermission("prisma.punish")) {
                viewer.sendMessage(color(dev.prisma.ac.gui.Lang.t("&cServe il permesso prisma.punish.", "&cYou need the prisma.punish permission.")));
                return;
            }
            Player online = Bukkit.getPlayer(uuid);
            String name = online != null ? online.getName() : Bukkit.getOfflinePlayer(uuid).getName();
            if (name != null && plugin.getStaff() != null) {
                later(() -> new dev.prisma.ac.gui.menu.PunishMenu(plugin, viewer, null, name).open());
            }
            return;
        }
        Player target = Bukkit.getPlayer(uuid);
        if (target == null) {
            viewer.sendMessage(color(dev.prisma.ac.gui.Lang.t("&7Non e' online.", "&7Not online.")));
            return;
        }
        if (click.isShiftClick()) {
            PlayerData data = plugin.getDataManager().get(uuid);
            if (data != null) {
                if (data.getDebugViewers().remove(viewer.getUniqueId())) {
                    viewer.sendMessage(color(dev.prisma.ac.gui.Lang.t("&7Debug su &f", "&7Debug on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &cdisattivato&7.", " &cdisabled&7.")));
                } else {
                    data.getDebugViewers().add(viewer.getUniqueId());
                    viewer.sendMessage(color(dev.prisma.ac.gui.Lang.t("&7Debug su &f", "&7Debug on &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &aattivato&7.", " &aenabled&7.")));
                }
            }
            render(plugin.getSuspicion().snapshot());
            return;
        }
        boolean right = click.isRightClick();
        later(() -> {
            viewer.closeInventory();
            if (!target.isOnline()) {
                return;
            }
            if (right) {
                actions.info(viewer, target);
            } else {
                actions.teleport(viewer, target);
            }
        });
    }

    /**
     * Closing the inventory or teleporting INSIDE the click event is
     * discouraged by Bukkit (the client may be left with a
     * "ghost" item in hand): it is done on the next tick.
     */
    private void later(Runnable action) {
        Bukkit.getScheduler().runTask(plugin, action);
    }

    /** The inventory events: the menu is read-only. */
    public static final class Events implements Listener {

        @EventHandler(priority = EventPriority.HIGH)
        public void onClick(InventoryClickEvent event) {
            if (OPEN.isEmpty()) {
                return;
            }
            SusMenu menu = OPEN.get(event.getView().getTopInventory());
            if (menu == null) {
                return;
            }
            // Everything cancelled, even clicks in one's own inventory: with
            // shift-click items could be moved into the menu.
            event.setCancelled(true);
            // equals and not ==: the inventory may arrive in a new wrapper.
            if (event.getClickedInventory() == null
                    || !event.getClickedInventory().equals(event.getView().getTopInventory())
                    || !event.getWhoClicked().getUniqueId().equals(menu.viewer.getUniqueId())) {
                return;
            }
            menu.click(event.getRawSlot(), event.getClick());
        }

        @EventHandler(priority = EventPriority.HIGH)
        public void onDrag(InventoryDragEvent event) {
            if (!OPEN.isEmpty() && OPEN.containsKey(event.getView().getTopInventory())) {
                event.setCancelled(true);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onClose(InventoryCloseEvent event) {
            if (!OPEN.isEmpty()) {
                OPEN.remove(event.getInventory());
            }
        }
    }
}
