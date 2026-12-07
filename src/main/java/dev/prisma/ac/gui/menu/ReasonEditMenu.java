package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.StaffPunishments;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Editing a reason: name, type, durations, text, icon. */
public final class ReasonEditMenu extends Menu {

    private final Menu parent;
    private final String id;

    public ReasonEditMenu(PrismaPlugin plugin, Player viewer, Menu parent, String id) {
        super(plugin, viewer);
        this.parent = parent;
        this.id = id;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Motivo &7", "&8Reason &7") + id;
    }

    @Override
    protected int rows() {
        return 4;
    }

    @Override
    protected void build() {
        StaffPunishments staff = plugin.getStaff().getPunishments();
        PunishReason reason = staff.getReason(id);
        if (reason == null) {
            set(13, Items.of("BARRIER", dev.prisma.ac.gui.Lang.t("&cMotivo eliminato", "&cReason deleted")));
            back(27, parent);
            return;
        }
        set(4, Items.of(reason.getIcon(), "&f" + reason.getName(), ReasonsMenu.describe(reason, null)));

        set(10, Items.of("NAME_TAG", dev.prisma.ac.gui.Lang.t("&bNome", "&bName"), "&f" + reason.getName(), "", dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: type")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nome del motivo (quello che vede lo staff nel menu)", "Reason name (what staff see in the menu)"), text -> {
                    reason.setName(text);
                    staff.saveReasons();
                    open();
                }, this::open));

        set(11, Items.of(typeIcon(reason.getType()), dev.prisma.ac.gui.Lang.t("&bTipo", "&bType"),
                (reason.getType() == PunishReason.Type.BAN ? "&a> " : "&8  ") + "Ban",
                (reason.getType() == PunishReason.Type.KICK ? "&a> " : "&8  ") + dev.prisma.ac.gui.Lang.t("Espulsione", "Kick"),
                (reason.getType() == PunishReason.Type.WARNING ? "&a> " : "&8  ") + dev.prisma.ac.gui.Lang.t("Avviso", "Warning"),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: cambia", "&eClick: change")), click -> {
            reason.setType(reason.getType().next());
            if (reason.getType() == PunishReason.Type.BAN && reason.getDurations().isEmpty()) {
                reason.setDurations("7d, 30d, perm"); // never a permanent ban by mistake
            }
            staff.saveReasons();
            redraw();
        });

        set(12, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bDurate", "&bDurations"),
                "&f" + (reason.getDurationsText().isEmpty() ? dev.prisma.ac.gui.Lang.t("permanente", "permanent") : reason.getDurationsText()),
                "",
                dev.prisma.ac.gui.Lang.t("&7Una durata per ogni recidiva, con la virgola.", "&7One duration per repeat offense, comma-separated."),
                dev.prisma.ac.gui.Lang.t("&7L'ultima vale anche per le volte dopo.", "&7The last one also applies to later offenses."),
                dev.prisma.ac.gui.Lang.t("&8m minuti, h ore, d giorni, w settimane,", "&8m minutes, h hours, d days, w weeks,"),
                dev.prisma.ac.gui.Lang.t("&8mo mesi, perm per sempre", "&8mo months, perm forever"),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: type")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Durate separate da virgola, es. 7d, 30d, perm\n(una sola = sempre quella)", "Durations separated by commas, e.g. 7d, 30d, perm\n(just one = always that one)"), text -> {
                    if (reason.getType() == PunishReason.Type.BAN && text.isBlank()) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cPer un ban serve almeno una durata (perm = per sempre).", "&cA ban needs at least one duration (perm = forever).")));
                    } else if (!reason.setDurations(text)) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNon ho capito le durate: ", "&cCould not understand the durations: ") + text));
                    } else {
                        staff.saveReasons();
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&aDurate: ", "&aDurations: ") + reason.getDurationsText()));
                    }
                    open();
                }, this::open));

        set(13, Items.of("WRITABLE_BOOK", dev.prisma.ac.gui.Lang.t("&bTesto del motivo", "&bReason text"),
                dev.prisma.ac.gui.Lang.t("&7Quello che legge il giocatore punito:", "&7What the punished player reads:"),
                "&f" + reason.getReason(),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: type")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Testo del motivo (lo legge il giocatore)", "Reason text (the player reads it)"), text -> {
                    reason.setReason(text);
                    staff.saveReasons();
                    open();
                }, this::open));

        set(14, Items.of("ITEM_FRAME", dev.prisma.ac.gui.Lang.t("&bIcona", "&bIcon"),
                dev.prisma.ac.gui.Lang.t("&7Ora: &f", "&7Current: &f") + reason.getIcon(),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: usa l'oggetto che hai in mano", "&eClick: use the item in your hand")), click -> {
            ItemStack hand = viewer.getInventory().getItemInMainHand();
            if (hand == null || hand.getType().name().endsWith("AIR")) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Prendi in mano l'oggetto da usare come icona.", "&7Hold the item to use as the icon.")));
                return;
            }
            reason.setIcon(hand.getType().name());
            staff.saveReasons();
            redraw();
        });

        set(16, Items.of("LAVA_BUCKET", dev.prisma.ac.gui.Lang.t("&cElimina motivo", "&cDelete reason"),
                dev.prisma.ac.gui.Lang.t("&7Lo storico dei giocatori resta.", "&7Player history is kept."),
                "",
                dev.prisma.ac.gui.Lang.t("&eShift+click: elimina", "&eShift+click: delete")), click -> {
            if (!click.isShiftClick()) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Per sicurezza serve &eshift+click&7.", "&7For safety, &eshift+click&7 is required.")));
                return;
            }
            staff.deleteReason(reason.getId());
            viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Motivo &f", "&7Reason &f") + reason.getName() + dev.prisma.ac.gui.Lang.t(" &7eliminato.", " &7deleted.")));
            parent.open();
        });

        back(27, parent);
        fillEmpty();
    }

    static String typeIcon(PunishReason.Type type) {
        switch (type) {
            case KICK: return "LEATHER_BOOTS";
            case WARNING: return "PAPER";
            default: return "IRON_AXE";
        }
    }
}
