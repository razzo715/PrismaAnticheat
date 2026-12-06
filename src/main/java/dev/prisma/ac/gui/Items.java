package dev.prisma.ac.gui;

import dev.prisma.ac.staff.Text;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Building of the menu items.
 *
 * Materials are looked up by NAME (Material.matchMaterial): if a future
 * version renames an item, the menu shows a sheet of paper instead of
 * failing to load.
 */
public final class Items {

    private Items() {
    }

    public static Material material(String name) {
        Material material = name == null ? null : Material.matchMaterial(name);
        return material == null || !material.isItem() ? Material.PAPER : material;
    }

    public static ItemStack of(String material, String name, String... lore) {
        return of(material, name, Arrays.asList(lore));
    }

    public static ItemStack of(String material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material(material));
        return decorate(item, name, lore);
    }

    /** "On" item: it glows as if it were enchanted. */
    public static ItemStack glow(ItemStack item, boolean glow) {
        if (!glow) {
            return item;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            try {
                meta.setEnchantmentGlintOverride(true);
            } catch (Throwable ignored) {
                // versions without the forced glint: no glow
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    public static ItemStack head(OfflinePlayer owner, String name, List<String> lore) {
        ItemStack item = new ItemStack(material("PLAYER_HEAD"));
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof SkullMeta && owner != null) {
            try {
                ((SkullMeta) meta).setOwningPlayer(owner);
                item.setItemMeta(meta);
            } catch (Throwable ignored) {
                // generic head
            }
        }
        return decorate(item, name, lore);
    }

    /** Border glass (black in the dark theme, gray in the classic one). */
    public static ItemStack filler() {
        return of(Theme.border(), " ");
    }

    /** The purple glass at the sides of the top icon (dark theme). */
    public static ItemStack accent() {
        return of(Theme.accent(), " ");
    }

    /** true if the slot is empty or is a filler glass (border or accent). */
    public static boolean isFiller(ItemStack item) {
        if (item == null) {
            return true;
        }
        if (!item.getType().name().endsWith("_STAINED_GLASS_PANE")) {
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        return meta == null || !meta.hasDisplayName() || meta.getDisplayName().trim().isEmpty();
    }

    /** Toggle: green on / gray off. */
    public static ItemStack toggle(boolean on, String name, List<String> lore) {
        List<String> full = new ArrayList<>();
        full.add(Theme.toggleLine(on));
        full.addAll(lore);
        full.add("");
        full.add("&eClick: " + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
        return glow(of(on ? "LIME_DYE" : "GRAY_DYE", (on ? "&a" : "&7") + name, full), on);
    }

    private static ItemStack decorate(ItemStack item, String name, List<String> lore) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }
        meta.setDisplayName(Text.color(Theme.name(name)));
        List<String> lines = new ArrayList<>();
        for (String line : lore) {
            if (line == null) {
                continue;
            }
            for (String part : line.split("\n")) {
                lines.add(part.isEmpty() ? "" : (part.startsWith("&") ? part : "&7" + part));
            }
        }
        List<String> colored = new ArrayList<>();
        for (String line : Theme.lore(lines)) {
            colored.add(Text.color(line));
        }
        meta.setLore(colored);
        hideExtras(meta);
        item.setItemMeta(meta);
        return item;
    }

    /**
     * Only the tooltip lines that are not ours (attack damage of the axes, enchantments, dyes...). Never all the
     * flags: on Spigot ItemFlag also has HIDE_LORE, HIDE_CUSTOM_NAME and HIDE_ITEM_NAME, which would hide the
     * names and the explanations of the menus.
     */
    public static void hideExtras(ItemMeta meta) {
        for (String name : new String[]{"HIDE_ATTRIBUTES", "HIDE_ENCHANTS", "HIDE_UNBREAKABLE", "HIDE_DESTROYS",
                "HIDE_PLACED_ON", "HIDE_ADDITIONAL_TOOLTIP", "HIDE_DYE", "HIDE_ARMOR_TRIM"}) {
            try {
                meta.addItemFlags(ItemFlag.valueOf(name));
            } catch (IllegalArgumentException missing) {
                // not in this API version
            }
        }
    }
}
