package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** List of the /punish menu reasons: create, edit, delete. */
public final class ReasonsMenu extends Menu {

    private final Menu parent;

    public ReasonsMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Motivi di punizione", "&8Punishment reasons");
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
            set(slot++, Items.of(reason.getIcon(), "&f" + reason.getName(), describe(reason, dev.prisma.ac.gui.Lang.t("&eClick: modifica", "&eClick: edit"))),
                    click -> new ReasonEditMenu(plugin, viewer, this, reason.getId()).open());
        }
        back(45, parent);
        set(49, Items.of("LIME_DYE", dev.prisma.ac.gui.Lang.t("&aNuovo motivo", "&aNew reason"),
                dev.prisma.ac.gui.Lang.t("&7Crea un motivo (parte come ban", "&7Create a reason (it starts as a ban of"),
                dev.prisma.ac.gui.Lang.t("&77 giorni, poi 30, poi per sempre)", "&77 days, then 30, then forever)"),
                dev.prisma.ac.gui.Lang.t("&7e lo modifichi subito dopo.", "&7and you edit it right after."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: scegli il nome", "&eClick: choose the name")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nome del nuovo motivo (es. Kill aura, X-ray, Insulti)", "Name of the new reason (e.g. Kill aura, X-ray, Insults)"), text -> {
                    PunishReason created = plugin.getStaff().getPunishments().createReason(text);
                    viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&aCreato il motivo &f", "&aCreated the reason &f") + created.getName()
                            + " &8(" + created.getId() + ")"));
                    new ReasonEditMenu(plugin, viewer, this, created.getId()).open();
                }, this::open));
        set(51, Items.of("BOOK", dev.prisma.ac.gui.Lang.t("&bCome funzionano", "&bHow they work"),
                dev.prisma.ac.gui.Lang.t("&7Lo staff scrive &f/punish <giocatore>&7, sceglie", "&7Staff types &f/punish <player>&7, picks"),
                dev.prisma.ac.gui.Lang.t("&7un motivo e conferma. La durata dipende da", "&7a reason and confirms. The duration depends on"),
                dev.prisma.ac.gui.Lang.t("&7quante volte il giocatore e' gia' stato", "&7how many times the player has already been"),
                dev.prisma.ac.gui.Lang.t("&7punito per QUEL motivo (vedi storico).", "&7punished for THAT reason (see history)."),
                "",
                dev.prisma.ac.gui.Lang.t("&7Esempio &f7d, 30d, perm&7:", "&7Example &f7d, 30d, perm&7:"),
                dev.prisma.ac.gui.Lang.t("&8 1a volta 7 giorni, 2a 30, poi per sempre.", "&8 1st time 7 days, 2nd 30, then forever."),
                "",
                dev.prisma.ac.gui.Lang.t("&7Anche la scala automatica puo' usarli.", "&7The automatic ladder can use them too.")));
        fillRow(5);
    }

    static List<String> describe(PunishReason reason, String action) {
        List<String> lore = new ArrayList<>();
        lore.add(reason.getType().color + reason.getType().label());
        if (reason.getType() == PunishReason.Type.BAN) {
            List<Long> durations = reason.getDurations();
            if (durations.isEmpty()) {
                lore.add(dev.prisma.ac.gui.Lang.t("&7Durata: &fpermanente", "&7Duration: &fpermanent"));
            } else {
                for (int i = 0; i < durations.size(); i++) {
                    boolean last = i == durations.size() - 1;
                    String when = durations.size() == 1 ? dev.prisma.ac.gui.Lang.t("Sempre", "Always") : last ? dev.prisma.ac.gui.Lang.t("Dalla ", "From ") + (i + 1) + dev.prisma.ac.gui.Lang.t("a volta", "x on") : (i + 1) + dev.prisma.ac.gui.Lang.t("a volta", "x");
                    lore.add("&7" + when + ": &f" + Text.formatDuration(durations.get(i)));
                }
            }
        }
        lore.add(dev.prisma.ac.gui.Lang.t("&7Testo: &f", "&7Text: &f") + reason.getReason());
        lore.add("&8id: " + reason.getId());
        if (action != null) {
            lore.add("");
            lore.add(action);
        }
        return lore;
    }
}
