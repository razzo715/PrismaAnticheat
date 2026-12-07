package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.compat.ConfigUpgrade;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.gui.ParamEditor;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

/**
 * A step of the ladder. Three ways to punish:
 * <ul>
 *   <li><b>reason</b> from the /punish menu (recommended: durations, repeat offenses, history);</li>
 *   <li>free-form <b>command</b>, run from the console;</li>
 *   <li><b>internal ban</b> with its own duration and reason (the v8 way).</li>
 * </ul>
 */
public final class LadderStepMenu extends Menu {

    private final Menu parent;
    private final String key;

    public LadderStepMenu(PrismaPlugin plugin, Player viewer, Menu parent, String key) {
        super(plugin, viewer);
        this.parent = parent;
        this.key = key;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Gradino &7", "&8Step &7") + key;
    }

    @Override
    protected int rows() {
        return 4;
    }

    private String path(String sub) {
        return "punish.ladder." + key + "." + sub;
    }

    /** The step's reason id, under its key: the "motivo" of an older build goes away. */
    private void setReason(ConfigEditor editor, String id) {
        editor.set(path(ConfigUpgrade.STEP_REASON), id);
        if (editor.cfg().isSet(path(ConfigUpgrade.OLD_STEP_REASON))) {
            editor.set(path(ConfigUpgrade.OLD_STEP_REASON), null);
        }
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        double vl = editor.getDouble(path("vl"), 20);
        String reasonId = editor.getString(path(ConfigUpgrade.STEP_REASON),
                editor.getString(path(ConfigUpgrade.OLD_STEP_REASON), ""));
        boolean builtIn = editor.getBoolean(path("builtInBan"), false);
        String command = editor.getString(path("command"), "");
        int mode = !reasonId.isEmpty() ? 0 : builtIn ? 2 : 1;
        String[] modes = {dev.prisma.ac.gui.Lang.t("Motivo del menu /punish", "/punish menu reason"), dev.prisma.ac.gui.Lang.t("Comando", "Command"), dev.prisma.ac.gui.Lang.t("Ban interno", "Built-in ban")};

        set(4, Items.of("LADDER", "&c&l" + key,
                dev.prisma.ac.gui.Lang.t("&7Scatta da &f", "&7Triggers at &f") + Text.number(vl) + dev.prisma.ac.gui.Lang.t(" &7VL punizioni.", " &7punishment VL."),
                dev.prisma.ac.gui.Lang.t("&7Modo: &f", "&7Mode: &f") + modes[mode]));

        set(10, Items.of("EXPERIENCE_BOTTLE", dev.prisma.ac.gui.Lang.t("&bSoglia VL", "&bVL threshold"),
                "&7" + Text.number(vl) + dev.prisma.ac.gui.Lang.t(" VL punizioni", " punishment VL"),
                "",
                dev.prisma.ac.gui.Lang.t("&aSinistro: +5   &cDestro: -5", "&aLeft: +5   &cRight: -5"),
                dev.prisma.ac.gui.Lang.t("&eShift+click: scrivi", "&eShift+click: type")), click -> {
            if (click.isShiftClick()) {
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Soglia VL per ", "VL threshold for ") + key + dev.prisma.ac.gui.Lang.t(" (attuale ", " (current ") + Text.number(vl) + ")", text -> {
                    Double parsed = ParamEditor.parse(text);
                    if (parsed != null && parsed > 0) {
                        editor.set(path("vl"), parsed);
                        editor.saveAndApply();
                    } else {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNumero non valido.", "&cInvalid number.")));
                    }
                    open();
                }, this::open);
                return;
            }
            editor.set(path("vl"), Math.max(1, vl + (click.isRightClick() ? -5 : 5)));
            editor.saveAndApply();
            redraw();
        });

        set(12, Items.of("HOPPER", dev.prisma.ac.gui.Lang.t("&bModo", "&bMode"),
                (mode == 0 ? "&a> " : "&8  ") + modes[0] + dev.prisma.ac.gui.Lang.t(" &8(consigliato)", " &8(recommended)"),
                (mode == 1 ? "&a> " : "&8  ") + modes[1],
                (mode == 2 ? "&a> " : "&8  ") + modes[2],
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: cambia", "&eClick: change")), click -> {
            int next = (mode + 1) % 3;
            // Always EXPLICIT values: the plugin reads only the server's
            // file, and a null would make the menu show the jar's value.
            if (next == 0) {
                PunishReason first = plugin.getStaff().getPunishments().getReasons().stream().findFirst().orElse(null);
                setReason(editor, first == null ? "killaura" : first.getId());
                editor.set(path("builtInBan"), false);
            } else if (next == 1) {
                setReason(editor, "");
                editor.set(path("builtInBan"), false);
                if (command.isEmpty()) {
                    editor.set(path("command"), dev.prisma.ac.gui.Lang.t("kick %player% Comportamento sospetto", "kick %player% Suspicious behavior"));
                }
            } else {
                setReason(editor, "");
                editor.set(path("builtInBan"), true);
                if (!editor.cfg().isSet(path("banMinutes"))) {
                    editor.set(path("banMinutes"), 1440);
                    editor.set(path("reason"), dev.prisma.ac.gui.Lang.t("Comportamento sospetto", "Suspicious behavior"));
                }
            }
            editor.saveAndApply();
            redraw();
        });

        if (mode == 0) {
            PunishReason reason = plugin.getStaff().getPunishments().getReason(reasonId);
            set(14, Items.of(reason == null ? "BARRIER" : reason.getIcon(), dev.prisma.ac.gui.Lang.t("&bMotivo", "&bReason"),
                    reason == null ? "&c'" + reasonId + dev.prisma.ac.gui.Lang.t("' non esiste", "' does not exist") : "&f" + reason.getName(),
                    reason == null ? "" : "&7" + reason.getType().label() + " " + reason.getDurationsText(),
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scegli", "&eClick: choose")), click -> new ReasonPickerMenu(plugin, viewer, this, picked -> {
                setReason(editor, picked.getId());
                editor.saveAndApply();
                open();
            }).open());
        } else if (mode == 1) {
            // 0.12.1 (security): the command is run by the CONSOLE: writing it from the menu requires
            // prisma.admin.console (prisma.admin is not enough, as it is also given to moderators)
            boolean console = viewer.hasPermission("prisma.admin.console");
            set(14, Items.of("COMMAND_BLOCK", dev.prisma.ac.gui.Lang.t("&bComando", "&bCommand"),
                    "&f/" + command,
                    dev.prisma.ac.gui.Lang.t("&8%player% = il giocatore", "&8%player% = the player"),
                    "",
                    console ? dev.prisma.ac.gui.Lang.t("&eClick: scrivi", "&eClick: type") : dev.prisma.ac.gui.Lang.t("&cPer cambiarlo serve prisma.admin.console", "&cChanging it requires prisma.admin.console"),
                    console ? "" : dev.prisma.ac.gui.Lang.t("&8(lo esegue la console)", "&8(run by the console)")), click -> {
                if (!console) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cQuesto comando lo esegue la console: per cambiarlo dal menu", "&cThis command is run by the console: to change it from the menu")
                            + dev.prisma.ac.gui.Lang.t(" serve il permesso prisma.admin.console (o modificalo in config.yml).", " you need the prisma.admin.console permission (or edit it in config.yml).")));
                    return;
                }
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Comando (senza /), es. kick %player% Cheating", "Command (without /), e.g. kick %player% Cheating"),
                        text -> {
                            editor.set(path("command"), text.startsWith("/") ? text.substring(1) : text);
                            editor.saveAndApply();
                            open();
                        }, this::open);
            });
        } else {
            long minutes = (long) editor.getDouble(path("banMinutes"), 0);
            String reasonText = editor.getString(path("reason"), "Cheating");
            set(14, Items.of("IRON_AXE", dev.prisma.ac.gui.Lang.t("&bBan interno", "&bBuilt-in ban"),
                    dev.prisma.ac.gui.Lang.t("&7Durata: &f", "&7Duration: &f") + Text.formatDuration(minutes * 60_000L),
                    dev.prisma.ac.gui.Lang.t("&7Motivo: &f", "&7Reason: &f") + reasonText,
                    "",
                    dev.prisma.ac.gui.Lang.t("&eClick: scrivi durata e motivo", "&eClick: type duration and reason"),
                    dev.prisma.ac.gui.Lang.t("&8es. 7d Comportamento sospetto", "&8e.g. 7d Suspicious behavior")), click ->
                    chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Durata e motivo, es. 7d Comportamento sospetto (perm = per sempre)", "Duration and reason, e.g. 7d Suspicious behavior (perm = forever)"), text -> {
                        String[] parts = text.split("\\s+", 2);
                        long ms = Text.parseDuration(parts[0]);
                        if (ms < 0 || (ms > 0 && ms < 60_000L)) {
                            // under a minute it would become 0 = permanent
                            viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cDurata non valida: ", "&cInvalid duration: ") + parts[0] + dev.prisma.ac.gui.Lang.t(" &7(minimo 1m, perm = per sempre)", " &7(minimum 1m, perm = forever)")));
                        } else {
                            editor.set(path("banMinutes"), ms / 60_000L);
                            if (parts.length > 1) {
                                editor.set(path("reason"), parts[1]);
                            }
                            editor.saveAndApply();
                        }
                        open();
                    }, this::open));
        }

        set(16, Items.of("LAVA_BUCKET", dev.prisma.ac.gui.Lang.t("&cElimina gradino", "&cDelete step"), dev.prisma.ac.gui.Lang.t("&eShift+click: elimina", "&eShift+click: delete")), click -> {
            if (!click.isShiftClick()) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Per sicurezza serve &eshift+click&7.", "&7For safety it takes &eshift+click&7.")));
                return;
            }
            editor.set("punish.ladder." + key, null);
            editor.saveAndApply();
            parent.open();
        });

        back(27, parent);
        fillEmpty();
    }
}
