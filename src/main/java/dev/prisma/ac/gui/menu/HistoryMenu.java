package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.StaffPunishments;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A player's punishment history, most recent first. */
public final class HistoryMenu extends Menu {

    private final Menu parent;
    private final String target;
    private int page;

    public HistoryMenu(PrismaPlugin plugin, Player viewer, Menu parent, String target) {
        super(plugin, viewer);
        this.parent = parent;
        this.target = target;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Storico &7", "&8History &7") + target;
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        List<StaffPunishments.Entry> entries = new ArrayList<>(plugin.getStaff().getPunishments().history(target));
        Collections.reverse(entries);
        int pages = Math.max(1, (entries.size() + 44) / 45);
        page = Math.max(0, Math.min(page, pages - 1));
        for (int i = 0; i < 45; i++) {
            int index = page * 45 + i;
            if (index >= entries.size()) {
                break;
            }
            StaffPunishments.Entry entry = entries.get(index);
            set(i, Items.of(icon(entry.type()), "&f" + label(entry.type()) + " &7- " + entry.reason(),
                    dev.prisma.ac.gui.Lang.t("&7Quando: &f", "&7When: &f") + Text.formatDate(entry.when()),
                    "&7Staff: &f" + entry.staff(),
                    dev.prisma.ac.gui.Lang.t("&7Durata: &f", "&7Duration: &f") + entry.duration(),
                    dev.prisma.ac.gui.Lang.t("&8motivo: ", "&8reason: ") + entry.reasonId()));
        }
        if (entries.isEmpty()) {
            set(22, Items.of("LIME_DYE", dev.prisma.ac.gui.Lang.t("&aNessuna punizione", "&aNo punishments"), "&7" + target + dev.prisma.ac.gui.Lang.t(" non e' mai stato punito.", " has never been punished.")));
        }
        back(45, parent);
        pager(52, page, pages, p -> {
            page = p;
            redraw();
        });
        fillRow(5);
    }

    static String icon(String type) {
        switch (type) {
            case "BAN": return "IRON_AXE";
            case "KICK": return "LEATHER_BOOTS";
            case "WARNING":
            case "AVVISO": return "PAPER";
            case "UNBAN": return "MILK_BUCKET";
            default: return "BOOK";
        }
    }

    static String label(String type) {
        switch (type) {
            case "BAN": return "&cBan";
            case "KICK": return dev.prisma.ac.gui.Lang.t("&6Espulsione", "&6Kick");
            case "WARNING":
            case "AVVISO": return dev.prisma.ac.gui.Lang.t("&eAvviso", "&eWarning");
            case "UNBAN": return dev.prisma.ac.gui.Lang.t("&aSban", "&aUnban");
            default: return type;
        }
    }
}
