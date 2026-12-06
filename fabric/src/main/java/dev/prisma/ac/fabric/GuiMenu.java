package dev.prisma.ac.fabric;

import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Theme;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.TooltipDisplay;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A chest menu on Fabric, as the plugin's Menu: each subclass draws its items in {@link #build()} and binds a click
 * action to each slot. Every click on the menu is cancelled (the client gets the real contents back), so an item can
 * never be taken; the action runs on the next tick, never inside the click.
 */
abstract class GuiMenu {

    /** The click kinds the menus react to (others: double click, number keys... do nothing). */
    enum Click {
        LEFT, RIGHT, SHIFT_LEFT, SHIFT_RIGHT, DROP, CONTROL_DROP;

        boolean isRight() {
            return this == RIGHT || this == SHIFT_RIGHT;
        }

        boolean isShift() {
            return this == SHIFT_LEFT || this == SHIFT_RIGHT;
        }

        boolean isDrop() {
            return this == DROP || this == CONTROL_DROP;
        }
    }

    @FunctionalInterface
    interface Action {
        void click(Click click);
    }

    protected final PrismaFabric mod;
    protected final ServerPlayer viewer;
    private final Map<Integer, Action> actions = new HashMap<>();
    private final Set<Integer> fillers = new HashSet<>();
    private SimpleContainer container;
    private Screen screen;

    GuiMenu(PrismaFabric mod, ServerPlayer viewer) {
        this.mod = mod;
        this.viewer = viewer;
    }

    protected abstract String title();

    /** Rows of 9 slots (1..6). */
    protected abstract int rows();

    /** Fills the menu with {@link #set}. */
    protected abstract void build();

    final void open() {
        mod.chat().cancel(viewer);
        container = new SimpleContainer(rows() * 9);
        draw();
        Component title = FabricPlatform.text(Theme.title(title()));
        viewer.openMenu(new SimpleMenuProvider((id, inventory, player) -> {
            screen = new Screen(this, id, inventory, container, rows());
            return screen;
        }, title));
    }

    /** Redraws in place, without closing and reopening. */
    final void redraw() {
        if (screen == null || viewer.containerMenu != screen) {
            open();
            return;
        }
        draw();
        screen.broadcastChanges();
    }

    final void close() {
        viewer.closeContainer();
    }

    private void draw() {
        actions.clear();
        fillers.clear();
        container.clearContent();
        build();
        frame();
    }

    /** "Close" at the bottom right if the slot is free; the purple glass at the sides of the top icon (dark theme). */
    private void frame() {
        int last = container.getContainerSize() - 1;
        if (isFree(last)) {
            set(last, item("BARRIER", Theme.closeName()), click -> close());
        }
        if (!Theme.dark() || container.getContainerSize() < 18 || isFree(4)) {
            return;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (slot != 4 && (!isFree(slot) || actions.containsKey(slot))) {
                return;
            }
        }
        container.setItem(3, item(Theme.accent(), " "));
        container.setItem(5, item(Theme.accent(), " "));
    }

    private boolean isFree(int slot) {
        return (container.getItem(slot).isEmpty() || fillers.contains(slot)) && !actions.containsKey(slot);
    }

    protected final void set(int slot, ItemStack item, Action action) {
        if (slot < 0 || slot >= container.getContainerSize()) {
            return;
        }
        container.setItem(slot, item);
        fillers.remove(slot);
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
            filler(slot);
        }
    }

    protected final void fillEmpty() {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            filler(slot);
        }
    }

    private void filler(int slot) {
        if (container.getItem(slot).isEmpty()) {
            container.setItem(slot, item(Theme.border(), " "));
            fillers.add(slot);
        }
    }

    /** One button for the pages: left click forward, right click back, wrapping around. */
    protected final void pager(int slot, int page, int pages, java.util.function.IntConsumer goTo) {
        if (pages <= 1) {
            return;
        }
        set(slot, item("ARROW", Lang.t("&bPagina &f", "&bPage &f") + (page + 1) + "&7/&f" + pages,
                        Lang.t("&aSinistro: pagina dopo   &cDestro: pagina prima", "&aLeft: next page   &cRight: previous page")),
                click -> goTo.accept(click.isRight() ? (page + pages - 1) % pages : (page + 1) % pages));
    }

    /** "Back" towards another menu (or "close" without one). */
    protected final void back(int slot, GuiMenu parent) {
        if (parent == null) {
            set(slot, item("BARRIER", Theme.closeName()), click -> close());
        } else {
            set(slot, item("ARROW", Theme.backName(), "&8" + strip(parent.title())), click -> parent.open());
        }
    }

    protected final void message(String text) {
        viewer.sendSystemMessage(FabricPlatform.text(text));
    }

    /** Called by the screen on the main thread; the action runs on the next tick. */
    private void handle(int slot, Click click) {
        Action action = actions.get(slot);
        if (action == null) {
            return;
        }
        Screen current = screen;
        mod.platform().runSync(() -> {
            // closed or replaced in the meantime (two clicks in the same tick with lag): the second does not count
            if (viewer.containerMenu != current) {
                return;
            }
            mod.gui().actor(viewer); // the settings changed by this click are the viewer's (staff log)
            try {
                action.click(click);
            } catch (RuntimeException error) {
                message(Lang.t("&cErrore nel menu: ", "&cMenu error: ") + error.getMessage());
                mod.logger().warning("Error in menu " + getClass().getSimpleName() + ": " + error);
            } finally {
                mod.gui().actor(null);
            }
        });
    }

    // =====================================================================
    //  items
    // =====================================================================

    /** The item of a (Bukkit-style) material name; a sheet of paper if this version does not have it. */
    static Item material(String name) {
        Identifier id = name == null ? null : Identifier.tryParse(name.toLowerCase(Locale.ROOT));
        Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        return item == null || item == Items.AIR ? Items.PAPER : item;
    }

    static ItemStack item(String material, String name, String... lore) {
        return item(material, name, Arrays.asList(lore));
    }

    static ItemStack item(String material, String name, List<String> lore) {
        ItemStack stack = new ItemStack(material(material));
        stack.set(DataComponents.CUSTOM_NAME, line(Theme.name(name)));
        List<String> lines = new ArrayList<>();
        for (String line : lore) {
            if (line == null) {
                continue;
            }
            for (String part : line.split("\n")) {
                lines.add(part.isEmpty() ? "" : (part.startsWith("&") ? part : "&7" + part));
            }
        }
        List<Component> components = new ArrayList<>();
        for (String line : Theme.lore(lines)) {
            components.add(line(line));
        }
        stack.set(DataComponents.LORE, new ItemLore(components));
        // tools and weapons: no "+7 attack damage" lines under the explanation
        stack.set(DataComponents.TOOLTIP_DISPLAY,
                TooltipDisplay.DEFAULT.withHidden(DataComponents.ATTRIBUTE_MODIFIERS, true));
        return stack;
    }

    /** One text line: not italic (item names and lore are italic by default). */
    private static Component line(String text) {
        return FabricPlatform.text(text == null ? "" : text).copy().withStyle(s -> s.withItalic(false));
    }

    /** "On" item: it glows as if enchanted. */
    static ItemStack glow(ItemStack stack, boolean glow) {
        if (glow) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return stack;
    }

    /** Toggle: green on / gray off. */
    static ItemStack toggle(boolean on, String name, List<String> lore) {
        List<String> full = new ArrayList<>();
        full.add(Theme.toggleLine(on));
        full.addAll(lore);
        full.add("");
        full.add("&eClick: " + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
        return glow(item(on ? "LIME_DYE" : "GRAY_DYE", (on ? "&a" : "&7") + name, full), on);
    }

    static String strip(String text) {
        return text == null ? "" : text.replaceAll("&[0-9a-fk-orA-FK-OR]", "");
    }

    /** Wraps a text in lines of about {@code width} characters, each starting with {@code color}. */
    static List<String> wrap(String text, int width, String color) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return lines;
        }
        StringBuilder line = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            if (line.length() > 0 && line.length() + word.length() + 1 > width) {
                lines.add(color + line);
                line.setLength(0);
            }
            if (line.length() > 0) {
                line.append(' ');
            }
            line.append(word);
        }
        if (line.length() > 0) {
            lines.add(color + line);
        }
        return lines;
    }

    // =====================================================================
    //  the chest
    // =====================================================================

    private static MenuType<ChestMenu> type(int rows) {
        return switch (rows) {
            case 1 -> MenuType.GENERIC_9x1;
            case 2 -> MenuType.GENERIC_9x2;
            case 3 -> MenuType.GENERIC_9x3;
            case 4 -> MenuType.GENERIC_9x4;
            case 5 -> MenuType.GENERIC_9x5;
            default -> MenuType.GENERIC_9x6;
        };
    }

    /** The open chest: every click is cancelled and handed to the menu. */
    private static final class Screen extends ChestMenu {

        private final GuiMenu menu;
        private final int size;

        Screen(GuiMenu menu, int id, Inventory inventory, SimpleContainer container, int rows) {
            super(type(rows), id, inventory, container, rows);
            this.menu = menu;
            this.size = rows * 9;
        }

        @Override
        public void clicked(int slot, int button, ContainerInput input, Player player) {
            if (slot >= 0 && slot < size) {
                Click click = null;
                if (input == ContainerInput.PICKUP) {
                    click = button == 1 ? Click.RIGHT : button == 0 ? Click.LEFT : null;
                } else if (input == ContainerInput.QUICK_MOVE) {
                    click = button == 1 ? Click.SHIFT_RIGHT : Click.SHIFT_LEFT;
                } else if (input == ContainerInput.THROW) {
                    click = button == 1 ? Click.CONTROL_DROP : Click.DROP;
                }
                if (click != null) {
                    menu.handle(slot, click);
                }
            }
            // nothing moves: the client gets the real contents (and an empty cursor) back
            sendAllDataToRemote();
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean stillValid(Player player) {
            return true;
        }
    }
}
