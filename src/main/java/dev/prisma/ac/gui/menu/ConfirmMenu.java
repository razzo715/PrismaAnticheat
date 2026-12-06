package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import org.bukkit.entity.Player;

import java.util.List;

/** Confirmation before a punishment. */
public final class ConfirmMenu extends Menu {

    private final Menu parent;
    private final String question;
    private final List<String> details;
    private final Runnable onConfirm;
    private boolean used;

    public ConfirmMenu(PrismaPlugin plugin, Player viewer, Menu parent, String question, List<String> details,
                       Runnable onConfirm) {
        super(plugin, viewer);
        this.parent = parent;
        this.question = question;
        this.details = details;
        this.onConfirm = onConfirm;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Confermi?", "&8Confirm?");
    }

    @Override
    protected int rows() {
        return 3;
    }

    @Override
    protected void build() {
        set(11, Items.of("LIME_CONCRETE", dev.prisma.ac.gui.Lang.t("&a&lCONFERMA", "&a&lCONFIRM"), details), click -> {
            // Only once: two clicks during lag must not punish twice.
            if (used) {
                return;
            }
            used = true;
            viewer.closeInventory();
            onConfirm.run();
        });
        set(13, Items.of("PAPER", "&f" + question, details));
        set(15, Items.of("RED_CONCRETE", dev.prisma.ac.gui.Lang.t("&c&lANNULLA", "&c&lCANCEL")), click -> {
            if (parent != null) {
                parent.open();
            } else {
                viewer.closeInventory();
            }
        });
        fillEmpty();
    }
}
