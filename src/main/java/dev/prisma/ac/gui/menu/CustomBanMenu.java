package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.List;

/**
 * Ban made up on the spot: you pick the duration with a click, then type
 * the reason in chat, then confirm. No syntax to remember.
 */
public final class CustomBanMenu extends Menu {

    /** Preset durations: Italian label, English label, duration, icon (the label is picked when the menu opens). */
    private static final String[][] DURATIONS = {
            {"1 ora", "1 hour", "1h", "CLOCK"},
            {"12 ore", "12 hours", "12h", "CLOCK"},
            {"1 giorno", "1 day", "1d", "COAL"},
            {"3 giorni", "3 days", "3d", "IRON_INGOT"},
            {"7 giorni", "7 days", "7d", "GOLD_INGOT"},
            {"14 giorni", "14 days", "14d", "DIAMOND"},
            {"30 giorni", "30 days", "30d", "EMERALD"},
            {"Per sempre", "Forever", "perm", "NETHERITE_INGOT"},
    };

    private final Menu parent;
    private final String target;

    public CustomBanMenu(PrismaPlugin plugin, Player viewer, Menu parent, String target) {
        super(plugin, viewer);
        this.parent = parent;
        this.target = target;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Ban a &c", "&8Ban &c") + target + dev.prisma.ac.gui.Lang.t(" &8- durata", " &8- duration");
    }

    @Override
    protected int rows() {
        return 4;
    }

    @Override
    protected void build() {
        set(4, Items.of("NAME_TAG", dev.prisma.ac.gui.Lang.t("&c&lBan personalizzato", "&c&lCustom ban"),
                dev.prisma.ac.gui.Lang.t("&71. scegli la durata qui sotto", "&71. choose the duration below"),
                dev.prisma.ac.gui.Lang.t("&72. scrivi il motivo in chat", "&72. type the reason in chat"),
                dev.prisma.ac.gui.Lang.t("&73. conferma", "&73. confirm")));
        int[] slots = {10, 11, 12, 13, 19, 20, 21, 22};
        for (int i = 0; i < DURATIONS.length; i++) {
            String[] d = DURATIONS[i];
            long ms = Text.parseDuration(d[2]);
            set(slots[i], Items.of(d[3], "&f" + dev.prisma.ac.gui.Lang.t(d[0], d[1]), dev.prisma.ac.gui.Lang.t("&eClick: scegli", "&eClick: choose")), click -> askReason(ms));
        }
        set(15, Items.of("OAK_SIGN", dev.prisma.ac.gui.Lang.t("&eAltra durata", "&eOther duration"),
                dev.prisma.ac.gui.Lang.t("&7Scrivila in chat: 45m, 2d, 1d12h, 2w, 1mo...", "&7Type it in chat: 45m, 2d, 1d12h, 2w, 1mo..."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: type")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Durata del ban a ", "Ban duration for ") + target + dev.prisma.ac.gui.Lang.t(" (es. 45m, 2d, 1d12h, 2w, perm)", " (e.g. 45m, 2d, 1d12h, 2w, perm)"), text -> {
                    long ms = Text.parseDuration(text.trim());
                    if (ms < 0 || (ms > 0 && ms < 60_000L)) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cDurata non valida: ", "&cInvalid duration: ") + text + dev.prisma.ac.gui.Lang.t(" &7(minimo 1m)", " &7(minimum 1m)")));
                        open();
                        return;
                    }
                    askReason(ms);
                }, this::open));
        back(27, parent);
        fillEmpty();
    }

    private void askReason(long duration) {
        String what = "Ban " + Text.formatDuration(duration) + dev.prisma.ac.gui.Lang.t(" a ", ": ") + target;
        chat().ask(viewer, what + dev.prisma.ac.gui.Lang.t("\nScrivi il motivo (quello che leggera' il giocatore)\n", "\nType the reason (what the player will read)\n")
                + dev.prisma.ac.gui.Lang.t("Un punto '.' = \"Cheating\"", "A dot '.' = \"Cheating\""), text -> {
            String reason = text.trim().equals(".") || text.isBlank() ? "Cheating" : text.trim();
            new ConfirmMenu(plugin, viewer, this, what, List.of(dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + reason), () -> {
                String error = plugin.getStaff().getPunishments().ban(target, reason, duration, viewer.getName(),
                        dev.prisma.ac.log.DataFiles.CUSTOM_REASON);
                if (error != null) {
                    viewer.sendMessage(Text.color(Text.PREFIX + "&c" + error));
                }
            }).open();
        }, this::open);
    }
}
