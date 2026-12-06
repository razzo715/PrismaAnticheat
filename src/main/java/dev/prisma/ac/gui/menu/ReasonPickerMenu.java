package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.PunishReason;
import org.bukkit.entity.Player;

import java.util.function.Consumer;

/** Picks a reason and passes it to whoever asked for it. */
public final class ReasonPickerMenu extends Menu {

    private final Menu parent;
    private final Consumer<PunishReason> onPick;

    public ReasonPickerMenu(PrismaPlugin plugin, Player viewer, Menu parent, Consumer<PunishReason> onPick) {
        super(plugin, viewer);
        this.parent = parent;
        this.onPick = onPick;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Scegli un motivo", "&8Choose a reason");
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        int slot = 0;
        for (PunishReason reason : plugin.getStaff().getPunishments().getReasons()) {
            if (slot > 44) {
                break;
            }
            set(slot++, Items.of(reason.getIcon(), "&f" + reason.getName(),
                    reason.getType().color + reason.getType().label() + " &7" + reason.getDurationsText(),
                    "&7" + reason.getReason(),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scegli", "&eClick: choose")), click -> onPick.accept(reason));
        }
        back(45, parent);
        fillRow(5);
    }
}
