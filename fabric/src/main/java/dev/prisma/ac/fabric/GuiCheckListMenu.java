package dev.prisma.ac.fabric;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** All checks, filterable by category (the plugin's CheckListMenu). */
final class GuiCheckListMenu extends GuiMenu {

    /** Filters: label, icon, code categories, English label. */
    private static final String[][] FILTERS = {
            {"Tutti", "BOOKSHELF", "", "All"},
            {"Mira", "SPYGLASS", "Aim", "Aim"},
            {"Movimento", "FEATHER", "Movement", "Movement"},
            {"Combattimento", "IRON_SWORD", "Combat", "Combat"},
            {"Mondo", "GRASS_BLOCK", "World,Scaffold", "World"},
            {"Pacchetti", "REPEATER", "BadPackets,Packet,Inventory", "Packets"},
    };

    private final GuiMenu parent;
    private final String filter;
    private int page;

    GuiCheckListMenu(PrismaFabric mod, ServerPlayer viewer, GuiMenu parent, String filter, int page) {
        super(mod, viewer);
        this.parent = parent;
        this.filter = filter == null ? "" : filter;
        this.page = page;
    }

    @Override
    protected String title() {
        return Lang.t("&8Check", "&8Checks") + (filter.isEmpty() ? "" : " &7- " + label(filter));
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        GuiConfig editor = mod.gui();
        List<GuiConfig.CheckInfo> list = new ArrayList<>();
        for (GuiConfig.CheckInfo info : editor.checks()) {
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
            GuiConfig.CheckInfo info = list.get(index);
            set(i, checkItem(mod, info), click -> {
                if (click == Click.RIGHT) {
                    boolean on = mod.settings().isCheckEnabled(info.name());
                    editor.set("checks." + info.name() + ".enabled", !on);
                    editor.saveAndApply();
                    redraw();
                } else {
                    new GuiCheckMenu(mod, viewer, this, info.name()).open();
                }
            });
        }
        back(45, parent);
        for (int i = 0; i < FILTERS.length; i++) {
            String[] f = FILTERS[i];
            boolean selected = f[2].equals(filter);
            set(46 + i, glow(item(f[1], (selected ? "&a" : "&7") + Lang.t(f[0], f[3]),
                            selected ? Lang.t("&aFiltro attivo", "&aFilter active")
                                    : Lang.t("&eClick: mostra solo questi", "&eClick: show only these")), selected),
                    click -> new GuiCheckListMenu(mod, viewer, parent, f[2], 0).open());
        }
        pager(52, page, pages, p -> {
            page = p;
            redraw();
        });
        fillRow(5);
    }

    private static ItemStack checkItem(PrismaFabric mod, GuiConfig.CheckInfo info) {
        GuiConfig editor = mod.gui();
        String base = "checks." + info.name();
        boolean on = mod.settings().isCheckEnabled(info.name());
        int own = editor.isSet(base + ".sensitivity") ? (int) editor.getDouble(base + ".sensitivity", 3) : 0;
        int mode = Levels.punishMode(editor.getDouble(base + ".punishable", 0), editor.getDouble(base + ".autoPunish", 1));
        boolean alerts = editor.getDouble(base + ".alerts", 1) >= 0.5;
        List<String> lore = new ArrayList<>();
        lore.add(Lang.t("&7Categoria: &f", "&7Category: &f") + label(info.category()));
        lore.add(Lang.t("&7Stato: ", "&7State: ") + (on ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")));
        lore.add(Lang.t("&7Sensibilita': ", "&7Sensitivity: ") + (own == 0 ? Lang.t("&8come la globale", "&8same as global") : Levels.name(own)));
        lore.add(Lang.t("&7Punizione: ", "&7Punishment: ") + Levels.punishName(mode));
        lore.add(Lang.t("&7Alert allo staff: ", "&7Staff alerts: ") + (alerts ? Lang.t("&asi", "&ayes") : "&cno"));
        int flags = flagsOnline(mod, info.name());
        if (flags > 0) {
            lore.add(Lang.t("&7Segnalazioni (giocatori online): &c", "&7Flags (online players): &c") + flags);
        }
        List<String> what = Lang.checkWhat(info.name());
        if (!what.isEmpty()) {
            lore.add("");
            List<String> wrapped = wrap(what.get(0), 40, "&8");
            lore.addAll(wrapped.subList(0, Math.min(3, wrapped.size())));
            if (wrapped.size() > 3) {
                lore.set(lore.size() - 1, lore.get(lore.size() - 1) + "...");
            }
        }
        lore.add("");
        lore.add(Lang.t("&eSinistro: apri   &eDestro: ", "&eLeft: open   &eRight: ")
                + (on ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on")));
        return glow(item(icon(info.category()), (on ? "&b" : "&8") + info.name(), lore), on);
    }

    static int flagsOnline(PrismaFabric mod, String name) {
        int total = 0;
        for (PlayerData data : mod.dataManager().all()) {
            for (Check check : data.getChecks()) {
                if (check.getName().equals(name)) {
                    total += (int) check.getViolations();
                }
            }
        }
        return total;
    }

    static String icon(String category) {
        return switch (category) {
            case "Aim" -> "SPYGLASS";
            case "Movement" -> "FEATHER";
            case "Combat" -> "IRON_SWORD";
            case "World" -> "GRASS_BLOCK";
            case "Scaffold" -> "SCAFFOLDING";
            case "BadPackets" -> "REPEATER";
            case "Packet" -> "COMPARATOR";
            case "Inventory" -> "CHEST";
            default -> "PAPER";
        };
    }

    static String label(String category) {
        if (Lang.english()) {
            return switch (category) {
                case "World", "World,Scaffold" -> "World";
                case "Scaffold" -> "World (scaffold)";
                case "BadPackets", "Packet", "BadPackets,Packet,Inventory" -> "Packets";
                default -> category;
            };
        }
        return switch (category) {
            case "Aim" -> "Mira";
            case "Movement" -> "Movimento";
            case "Combat" -> "Combattimento";
            case "World", "World,Scaffold" -> "Mondo";
            case "Scaffold" -> "Mondo (scaffold)";
            case "BadPackets", "Packet", "BadPackets,Packet,Inventory" -> "Pacchetti";
            case "Inventory" -> "Inventario";
            default -> category;
        };
    }
}
