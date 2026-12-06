package dev.prisma.ac.gui;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.staff.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.Map;

/**
 * A chest menu. Each subclass draws its items in {@link #build()}
 * and binds to each slot what happens on click.
 *
 * The menu is the InventoryHolder of its own inventory: this way the listener
 * recognizes our menus without comparing titles (which another plugin
 * could copy) and cancels every click, so an item can never be taken
 * from the menus.
 */
public abstract class Menu implements InventoryHolder {

    /** What to do when a slot is clicked. */
    @FunctionalInterface
    public interface Action {
        void click(ClickType type);
    }

    /**
     * The open menus, per inventory. The listener finds them here instead of
     * calling getHolder(): on Spigot getHolder() of a chest builds a
     * copy of the block, and the listener runs on EVERY click of EVERY
     * inventory on the server. Main thread only.
     */
    private static final Map<Inventory, Menu> OPEN = new HashMap<>();

    static Menu find(Inventory top) {
        return OPEN.isEmpty() || top == null ? null : OPEN.get(top);
    }

    static void closed(Inventory inventory) {
        if (!OPEN.isEmpty()) {
            OPEN.remove(inventory);
        }
    }

    /** On shutdown: no menu stays open without something handling it. */
    public static void closeAll() {
        for (Menu menu : new java.util.ArrayList<>(OPEN.values())) {
            if (menu.viewer.isOnline() && menu.inventory.equals(menu.viewer.getOpenInventory().getTopInventory())) {
                menu.viewer.closeInventory();
            }
        }
        OPEN.clear();
    }

    protected final PrismaPlugin plugin;
    protected final Player viewer;
    private final Map<Integer, Action> actions = new HashMap<>();
    private Inventory inventory;

    protected Menu(PrismaPlugin plugin, Player viewer) {
        this.plugin = plugin;
        this.viewer = viewer;
    }

    protected abstract String title();

    /** Rows of 9 slots (1..6). */
    protected abstract int rows();

    /** Fills the menu with {@link #set}. */
    protected abstract void build();

    public final void open() {
        chat().cancel(viewer);
        String title = Text.color(Theme.title(title()));
        inventory = Bukkit.createInventory(this, rows() * 9, title.length() > 64 ? title.substring(0, 64) : title);
        draw();
        viewer.openInventory(inventory);
        // another plugin can cancel the opening: then it is not registered
        if (inventory.equals(viewer.getOpenInventory().getTopInventory())) {
            OPEN.put(inventory, this);
        }
    }

    /** Redraws in place, without closing and reopening. */
    public final void redraw() {
        if (inventory == null) {
            open();
            return;
        }
        draw();
    }

    private void draw() {
        actions.clear();
        inventory.clear();
        build();
        frame();
    }

    /**
     * 0.12: the same frame in every menu. At the bottom right "chiudi" (close)
     * (if the slot is free or only glass); in the dark theme, if the top row is
     * a border with an icon in the middle, two purple glass panes at its sides.
     */
    private void frame() {
        int last = inventory.getSize() - 1;
        if (Items.isFiller(inventory.getItem(last)) && !actions.containsKey(last)) {
            set(last, Items.of("BARRIER", Theme.closeName()), click -> viewer.closeInventory());
        }
        if (!Theme.dark() || inventory.getSize() < 18) {
            return;
        }
        ItemStack centre = inventory.getItem(4);
        if (centre == null || Items.isFiller(centre)) {
            return;
        }
        for (int slot = 0; slot < 9; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (slot != 4 && (item == null || !Items.isFiller(item) || actions.containsKey(slot))) {
                return;
            }
        }
        inventory.setItem(3, Items.accent());
        inventory.setItem(5, Items.accent());
    }

    protected final void set(int slot, ItemStack item, Action action) {
        if (slot < 0 || slot >= inventory.getSize()) {
            return;
        }
        inventory.setItem(slot, item);
        if (action != null) {
            actions.put(slot, action);
        }
    }

    protected final void set(int slot, ItemStack item) {
        set(slot, item, null);
    }

    /** Glass on the empty slots of a row (border). */
    protected final void fillRow(int row) {
        for (int slot = row * 9; slot < row * 9 + 9; slot++) {
            if (inventory.getItem(slot) == null) {
                inventory.setItem(slot, Items.filler());
            }
        }
    }

    protected final void fillEmpty() {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (inventory.getItem(slot) == null) {
                inventory.setItem(slot, Items.filler());
            }
        }
    }

    /**
     * 0.12: a single button for the pages (left click forward, right click back,
     * wrapping around), so there is room for "chiudi" at the bottom right.
     */
    protected final void pager(int slot, int page, int pages, java.util.function.IntConsumer goTo) {
        if (pages <= 1) {
            return;
        }
        set(slot, Items.of("ARROW", dev.prisma.ac.gui.Lang.t("&bPagina &f", "&bPage &f") + (page + 1) + "&7/&f" + pages,
                dev.prisma.ac.gui.Lang.t("&aSinistro: pagina dopo   &cDestro: pagina prima", "&aLeft: next page   &cRight: previous page")),
                click -> goTo.accept(click.isRightClick() ? (page + pages - 1) % pages : (page + 1) % pages));
    }

    /** "indietro" (back) button towards another menu. */
    protected final void back(int slot, Menu parent) {
        if (parent == null) {
            set(slot, Items.of("BARRIER", Theme.closeName()), click -> viewer.closeInventory());
        } else {
            set(slot, Items.of("ARROW", Theme.backName(),
                    "&8" + org.bukkit.ChatColor.stripColor(Text.color(parent.title()))),
                    click -> parent.open());
        }
    }

    /** Called by the listener. */
    final void handle(int slot, ClickType type) {
        // Only "intended" clicks: double click, number keys,
        // middle click and hand swap do nothing (a double click
        // counted as two steps).
        switch (type) {
            case LEFT:
            case RIGHT:
            case SHIFT_LEFT:
            case SHIFT_RIGHT:
            case DROP:
            case CONTROL_DROP:
                break;
            default:
                return;
        }
        Action action = actions.get(slot);
        if (action == null) {
            return;
        }
        // On the next tick: opening or closing inventories INSIDE the click event
        // is the classic source of ghost items.
        Bukkit.getScheduler().runTask(plugin, () -> {
            // The menu has been closed or replaced in the meantime (two clicks
            // in the same tick with lag): the second click does not count.
            if (find(viewer.getOpenInventory().getTopInventory()) != this) {
                return;
            }
            // 0.12: what the click changes in the config belongs to this staff member
            // (change log, "annulla").
            dev.prisma.ac.staff.ConfigEditor editor = plugin.getStaff().getEditor();
            editor.beginEdit(viewer);
            try {
                action.click(type);
            } catch (RuntimeException error) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cErrore nel menu: ", "&cMenu error: ") + error.getMessage()));
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Errore nel menu ", "Error in menu ") + getClass().getSimpleName() + ": " + error);
                error.printStackTrace();
            } finally {
                editor.endEdit();
            }
        });
    }

    protected final ChatInput chat() {
        return plugin.getStaff().getChat();
    }

    @Override
    public final Inventory getInventory() {
        return inventory;
    }
}
