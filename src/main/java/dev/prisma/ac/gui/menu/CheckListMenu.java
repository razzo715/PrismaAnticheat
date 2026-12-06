package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** All checks, filterable by category. */
public final class CheckListMenu extends Menu {

    /** Filters: label, icon, code categories, English label. */
    private static final String[][] FILTERS = {
            {"Tutti", "BOOKSHELF", "", "All"},
            {"Mira", "SPYGLASS", "Aim", "Aim"},
            {"Movimento", "FEATHER", "Movement", "Movement"},
            {"Combattimento", "IRON_SWORD", "Combat", "Combat"},
            {"Mondo", "GRASS_BLOCK", "World,Scaffold", "World"},
            {"Pacchetti", "REPEATER", "BadPackets,Packet,Inventory", "Packets"},
    };

    private final Menu parent;
    private final String filter;
    private int page;

    public CheckListMenu(PrismaPlugin plugin, Player viewer, Menu parent, String filter, int page) {
        super(plugin, viewer);
        this.parent = parent;
        this.filter = filter == null ? "" : filter;
        this.page = page;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Check", "&8Checks") + (filter.isEmpty() ? "" : " &7- " + label(filter));
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        List<ConfigEditor.CheckInfo> list = new ArrayList<>();
        for (ConfigEditor.CheckInfo info : editor.getChecks()) {
            if (filter.isEmpty() || Set.of(filter.split(",")).contains(info.category())) {
                list.add(info);
            }
        }
        int pages = Math.max(1, (list.size() + 44) / 45);
        page = Math.max(0, Math.min(page, pages - 1));
        for (int i = 0; i < 45; i++) {
            int index = page * 45 + i;
            if (index >= list.size()) {
                break;
            }
            ConfigEditor.CheckInfo info = list.get(index);
            set(i, checkItem(plugin, info), click -> {
                if (click == ClickType.RIGHT) {
                    boolean on = plugin.getSettings().isCheckEnabled(info.name());
                    editor.set("checks." + info.name() + ".enabled", !on);
                    editor.saveAndApply();
                    redraw();
                } else {
                    new CheckMenu(plugin, viewer, this, info.name()).open();
                }
            });
        }

        back(45, parent);
        for (int i = 0; i < FILTERS.length; i++) {
            String[] f = FILTERS[i];
            boolean selected = f[2].equals(filter);
            set(46 + i, Items.glow(Items.of(f[1], (selected ? "&a" : "&7") + Lang.t(f[0], f[3]),
                    selected ? Lang.t("&aFiltro attivo", "&aFilter active")
                            : Lang.t("&eClick: mostra solo questi", "&eClick: show only these")), selected),
                    click -> new CheckListMenu(plugin, viewer, parent, f[2], 0).open());
        }
        pager(52, page, pages, p -> {
            page = p;
            redraw();
        });
        fillRow(5);
    }

    static org.bukkit.inventory.ItemStack checkItem(PrismaPlugin plugin, ConfigEditor.CheckInfo info) {
        ConfigEditor editor = plugin.getStaff().getEditor();
        String base = "checks." + info.name();
        boolean on = plugin.getSettings().isCheckEnabled(info.name());
        int own = editor.cfg().isSet(base + ".sensitivity") ? (int) editor.getDouble(base + ".sensitivity", 3) : 0;
        int mode = Levels.punishMode(editor.getDouble(base + ".punishable", 0), editor.getDouble(base + ".autoPunish", 1));
        boolean alerts = editor.getDouble(base + ".alerts", 1) >= 0.5;
        List<String> lore = new ArrayList<>();
        lore.add(Lang.t("&7Categoria: &f", "&7Category: &f") + label(info.category()));
        lore.add(Lang.t("&7Stato: ", "&7State: ") + (on ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")));
        lore.add(Lang.t("&7Sensibilita': ", "&7Sensitivity: ") + (own == 0 ? Lang.t("&8come la globale", "&8same as global") : Levels.name(own)));
        lore.add(Lang.t("&7Punizione: ", "&7Punishment: ") + Levels.punishName(mode));
        lore.add(Lang.t("&7Alert allo staff: ", "&7Staff alerts: ") + (alerts ? Lang.t("&asi", "&ayes") : "&cno"));
        int flags = flagsOnline(plugin, info.name());
        if (flags > 0) {
            lore.add(Lang.t("&7Segnalazioni (giocatori online): &c", "&7Flags (online players): &c") + flags);
        }
        // 0.12.1: the first sentence of the explanation (lang/it.yml, lang/en.yml), to choose without opening
        List<String> what = Lang.checkWhat(info.name());
        if (!what.isEmpty()) {
            lore.add("");
            List<String> wrapped = dev.prisma.ac.staff.Text.wrap(what.get(0), 40, "&8");
            lore.addAll(wrapped.subList(0, Math.min(3, wrapped.size())));
            if (wrapped.size() > 3) {
                lore.set(lore.size() - 1, lore.get(lore.size() - 1) + "...");
            }
        }
        lore.add("");
        lore.add(Lang.t("&eSinistro: apri   &eDestro: ", "&eLeft: open   &eRight: ")
                + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
        return Items.glow(Items.of(icon(info.category()), (on ? "&b" : "&8") + info.name(), lore), on);
    }

    static int flagsOnline(PrismaPlugin plugin, String name) {
        int total = 0;
        for (PlayerData data : plugin.getDataManager().all()) {
            for (Check check : data.getChecks()) {
                if (check.getName().equals(name)) {
                    total += (int) check.getViolations();
                }
            }
        }
        return total;
    }

    static String icon(String category) {
        switch (category) {
            case "Aim": return "SPYGLASS";
            case "Movement": return "FEATHER";
            case "Combat": return "IRON_SWORD";
            case "World": return "GRASS_BLOCK";
            case "Scaffold": return "SCAFFOLDING";
            case "BadPackets": return "REPEATER";
            case "Packet": return "COMPARATOR";
            case "Inventory": return "CHEST";
            default: return "PAPER";
        }
    }

    static String label(String category) {
        if (Lang.english()) {
            switch (category) {
                case "Aim": return "Aim";
                case "Movement": return "Movement";
                case "Combat": return "Combat";
                case "World": case "World,Scaffold": return "World";
                case "Scaffold": return "World (scaffold)";
                case "BadPackets": case "Packet": case "BadPackets,Packet,Inventory": return "Packets";
                case "Inventory": return "Inventory";
                case "Client": return "Client";
                default: return category;
            }
        }
        switch (category) {
            case "Aim": return "Mira";
            case "Movement": return "Movimento";
            case "Combat": return "Combattimento";
            case "World": case "World,Scaffold": return "Mondo";
            case "Scaffold": return "Mondo (scaffold)";
            case "BadPackets": return "Pacchetti";
            case "Packet": return "Pacchetti";
            case "BadPackets,Packet,Inventory": return "Pacchetti";
            case "Inventory": return "Inventario";
            default: return category;
        }
    }
}
