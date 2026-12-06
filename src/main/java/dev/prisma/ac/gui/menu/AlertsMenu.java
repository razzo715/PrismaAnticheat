package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.List;

/** Alerts: mine, the default ones, format, click. */
public final class AlertsMenu extends Menu {

    private static final String[] CLICKS = {"/pban %player%", "/sus tp %player%", "/prisma info %player%", "/tp %player%", ""};

    private final Menu parent;

    public AlertsMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Alert", "&8Alerts");
    }

    @Override
    protected int rows() {
        return 4;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();

        boolean mine = plugin.getAlertViewers().contains(viewer.getUniqueId());
        set(10, Items.toggle(mine, dev.prisma.ac.gui.Lang.t("I miei alert", "My alerts"), List.of(dev.prisma.ac.gui.Lang.t("&7Come /prisma alerts.", "&7Same as /prisma alerts."))), click -> {
            if (mine) {
                plugin.getAlertViewers().remove(viewer.getUniqueId());
            } else {
                plugin.getAlertViewers().add(viewer.getUniqueId());
            }
            redraw();
        });

        boolean byDefault = editor.getBoolean("alerts-by-default", true);
        set(11, Items.toggle(byDefault, dev.prisma.ac.gui.Lang.t("Alert accesi all'ingresso", "Alerts on at join"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Lo staff (prisma.admin) riceve gli alert", "&7Staff (prisma.admin) receive alerts"),
                dev.prisma.ac.gui.Lang.t("&7appena entra, senza /prisma alerts.", "&7as soon as they join, without /prisma alerts."))), click -> {
            editor.set("alerts-by-default", !byDefault);
            editor.saveAndApply();
            redraw();
        });

        String current = plugin.getSettings().getAlertClick();
        List<String> lore = new ArrayList<>();
        lore.add(dev.prisma.ac.gui.Lang.t("&7Cosa succede cliccando un alert:", "&7What clicking an alert does:"));
        for (String option : CLICKS) {
            boolean selected = option.equals(current);
            lore.add((selected ? "&a> " : "&8  ") + MainMenu.clickLabel(option)
                    + (option.isEmpty() ? "" : " &8(" + option + ")"));
        }
        lore.add("");
        lore.add(dev.prisma.ac.gui.Lang.t("&eClick: cambia   &eShift+click: comando a scelta", "&eClick: change   &eShift+click: custom command"));
        set(12, Items.of("TRIPWIRE_HOOK", dev.prisma.ac.gui.Lang.t("&bClick sull'alert", "&bAlert click"), lore), click -> {
            if (click.isShiftClick()) {
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Comando da eseguire cliccando un alert (%player% = il sospetto)\nEs. /spectate %player%", "Command to run when clicking an alert (%player% = the suspect)\nE.g. /spectate %player%"),
                        text -> {
                            editor.set("alert-click", text.startsWith("/") ? text : "/" + text);
                            editor.saveAndApply();
                            open();
                        }, this::open);
                return;
            }
            int index = 0;
            for (int i = 0; i < CLICKS.length; i++) {
                if (CLICKS[i].equals(current)) {
                    index = i + 1;
                }
            }
            editor.set("alert-click", CLICKS[index % CLICKS.length]);
            editor.saveAndApply();
            redraw();
        });

        String format = plugin.getSettings().getAlertFormat();
        String example = format.replace("%player%", "Mario").replace("%check%", "Combat reach")
                .replace("%info%", dev.prisma.ac.gui.Lang.t("3.62 blocchi", "3.62 blocks")).replace("%vl%", "4.0");
        set(13, Items.of("OAK_SIGN", dev.prisma.ac.gui.Lang.t("&bFormato", "&bFormat"),
                dev.prisma.ac.gui.Lang.t("&7Esempio:", "&7Example:"),
                example,
                "",
                "&8%player% %check% %info% %vl% %ping% %tps% %client-brand%",
                dev.prisma.ac.gui.Lang.t("&eClick: scrivi   &eQ: fabbrica", "&eClick: type   &eQ: factory default")), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.resetToFactory("alert-format");
                editor.saveAndApply();
                redraw();
                return;
            }
            chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nuovo formato degli alert (colori con &)\n%player% %check% %info% %vl% %ping% %tps% %client-brand%", "New alert format (colors with &)\n%player% %check% %info% %vl% %ping% %tps% %client-brand%"), text -> {
                editor.set("alert-format", text);
                editor.saveAndApply();
                viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&aFormato salvato.", "&aFormat saved.")));
                open();
            }, this::open);
        });

        boolean suggest = editor.getBoolean("punish.suggest", true);
        set(14, Items.toggle(suggest, dev.prisma.ac.gui.Lang.t("Suggerimenti di punizione", "Punishment suggestions"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Con le punizioni in manuale: quando un", "&7With punishments in manual: when a"),
                dev.prisma.ac.gui.Lang.t("&7giocatore raggiunge un gradino della scala,", "&7player reaches a step of the ladder,"),
                dev.prisma.ac.gui.Lang.t("&7lo staff riceve [PUNISCI].", "&7staff get [PUNISH]."))), click -> {
            editor.set("punish.suggest", !suggest);
            editor.saveAndApply();
            redraw();
        });

        List<String> muted = new ArrayList<>();
        for (ConfigEditor.CheckInfo info : editor.getChecks()) {
            if (editor.getDouble("checks." + info.name() + ".alerts", 1) < 0.5) {
                muted.add(info.name());
            }
        }
        set(16, Items.of("GRAY_DYE", dev.prisma.ac.gui.Lang.t("&bCheck senza alert", "&bChecks without alerts"),
                muted.isEmpty() ? dev.prisma.ac.gui.Lang.t("&7Nessuno: tutti mandano alert.", "&7None: every check sends alerts.") : "&f" + String.join(", ", muted),
                "",
                dev.prisma.ac.gui.Lang.t("&7Si cambia dal menu di ogni check.", "&7Changed from each check's menu."),
                dev.prisma.ac.gui.Lang.t("&eClick: elenco dei check", "&eClick: list of checks")), click -> new CheckListMenu(plugin, viewer, this, null, 0).open());

        // --- colors by severity ---
        boolean severity = editor.getBoolean("alert-severity.enabled", true);
        double medium = editor.getDouble("alert-severity.medium", 5);
        double high = editor.getDouble("alert-severity.high", 15);
        set(19, Items.toggle(severity, dev.prisma.ac.gui.Lang.t("Colore del VL", "VL color"), List.of(
                "&a< " + Text.number(medium) + dev.prisma.ac.gui.Lang.t(" &7verde, &e", " &7green, &e") + Text.number(medium) + "-" + Text.number(high)
                        + dev.prisma.ac.gui.Lang.t(" &7giallo, &c", " &7yellow, &c") + Text.number(high) + dev.prisma.ac.gui.Lang.t("+ &7rosso", "+ &7red"))), click -> {
            editor.set("alert-severity.enabled", !severity);
            editor.saveAndApply();
            redraw();
        });
        set(20, Items.of("YELLOW_DYE", dev.prisma.ac.gui.Lang.t("&eGiallo da VL ", "&eYellow from VL ") + Text.number(medium),
                dev.prisma.ac.gui.Lang.t("&aSinistro: +1   &cDestro: -1", "&aLeft: +1   &cRight: -1")), click -> {
            editor.set("alert-severity.medium", Math.max(1, Math.min(high - 1, medium + (click.isRightClick() ? -1 : 1))));
            editor.saveAndApply();
            redraw();
        });
        set(21, Items.of("RED_DYE", dev.prisma.ac.gui.Lang.t("&cRosso da VL ", "&cRed from VL ") + Text.number(high),
                dev.prisma.ac.gui.Lang.t("&aSinistro: +1   &cDestro: -1", "&aLeft: +1   &cRight: -1")), click -> {
            editor.set("alert-severity.high", Math.max(medium + 1, high + (click.isRightClick() ? -1 : 1)));
            editor.saveAndApply();
            redraw();
        });

        // --- client declared on join ---
        boolean brand = editor.getBoolean("client-brand.alertOnJoin", true);
        set(23, Items.toggle(brand, dev.prisma.ac.gui.Lang.t("Client all'ingresso", "Client on join"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Quando uno entra: \"Mario entra con fabric\".", "&7When someone joins: \"Mario joined with fabric\"."),
                dev.prisma.ac.gui.Lang.t("&8E' quello che il client dichiara: un", "&8It is what the client declares: a"),
                dev.prisma.ac.gui.Lang.t("&8client truccato puo' dire \"vanilla\".", "&8hacked client can say \"vanilla\"."))), click -> {
            editor.set("client-brand.alertOnJoin", !brand);
            editor.saveAndApply();
            redraw();
        });
        boolean modded = editor.getBoolean("client-brand.onlyModded", false);
        set(24, Items.toggle(modded, dev.prisma.ac.gui.Lang.t("Solo client non vanilla", "Only non-vanilla clients"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Avvisa solo per fabric, forge, lunar...", "&7Alerts only for fabric, forge, lunar..."))), click -> {
            editor.set("client-brand.onlyModded", !modded);
            editor.saveAndApply();
            redraw();
        });

        back(27, parent);
        fillEmpty();
    }
}
