package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.punish.PunishmentService;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.PunishReason;
import dev.prisma.ac.staff.StaffPunishments;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Punishments: manual/automatic, dry run, point scale, external commands. */
public final class PunishSettingsMenu extends Menu {

    private final Menu parent;

    public PunishSettingsMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return dev.prisma.ac.gui.Lang.t("&8Punizioni", "&8Punishments");
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        StaffPunishments staff = plugin.getStaff().getPunishments();

        List<String> autoChecks = new ArrayList<>();
        List<String> manualChecks = new ArrayList<>();
        for (ConfigEditor.CheckInfo info : editor.getChecks()) {
            String base = "checks." + info.name();
            int mode = Levels.punishMode(editor.getDouble(base + ".punishable", 0), editor.getDouble(base + ".autoPunish", 1));
            if (mode == Levels.AUTOMATIC) {
                autoChecks.add(info.name());
            } else if (mode == Levels.MANUAL) {
                manualChecks.add(info.name());
            }
        }

        set(4, Items.of("IRON_AXE", dev.prisma.ac.gui.Lang.t("&b&lPunizioni", "&b&lPunishments"),
                dev.prisma.ac.gui.Lang.t("&7I check che contano per la scala sommano", "&7The checks that count toward the ladder add"),
                dev.prisma.ac.gui.Lang.t("&7i loro VL in un punteggio a parte. Quando", "&7their VL into a separate score. When"),
                dev.prisma.ac.gui.Lang.t("&7si raggiunge un gradino:", "&7a step is reached:"),
                dev.prisma.ac.gui.Lang.t("&6- manuale&7: lo staff riceve [PUNISCI];", "&6- manual&7: staff get [PUNISH];"),
                dev.prisma.ac.gui.Lang.t("&c- automatica&7: la punizione parte da sola.", "&c- automatic&7: the punishment starts on its own."),
                "",
                dev.prisma.ac.gui.Lang.t("&7Check in automatico: &f", "&7Checks in automatic: &f") + (autoChecks.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : String.join(", ", autoChecks)),
                dev.prisma.ac.gui.Lang.t("&7Check in manuale: &f", "&7Checks in manual: &f") + (manualChecks.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : String.join(", ", manualChecks)),
                dev.prisma.ac.gui.Lang.t("&8La modalita' di ogni check si cambia", "&8Each check's mode is changed"),
                dev.prisma.ac.gui.Lang.t("&8dal suo menu (Check -> nome -> Punizione).", "&8from its menu (Checks -> name -> Punishment).")));

        boolean auto = editor.getBoolean("punish.enabled", false);
        set(10, Items.toggle(auto, dev.prisma.ac.gui.Lang.t("Punizioni automatiche", "Automatic punishments"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Spente: nessuno viene punito senza che", "&7Off: nobody is punished unless"),
                dev.prisma.ac.gui.Lang.t("&7lo decida una persona dello staff.", "&7a staff member decides so."),
                dev.prisma.ac.gui.Lang.t("&7Accese: i check in modalita' automatica", "&7On: checks in automatic mode"),
                dev.prisma.ac.gui.Lang.t("&7puniscono da soli alla soglia.", "&7punish on their own at the threshold."),
                dev.prisma.ac.gui.Lang.t("&cAccendile solo dopo giorni di alert puliti.", "&cTurn them on only after days of clean alerts."))), click -> {
            editor.set("punish.enabled", !auto);
            editor.saveAndApply();
            redraw();
        });

        boolean suggest = editor.getBoolean("punish.suggest", true);
        set(11, Items.toggle(suggest, dev.prisma.ac.gui.Lang.t("Suggerimenti allo staff", "Suggestions to staff"), List.of(
                dev.prisma.ac.gui.Lang.t("&7In manuale: messaggio con [PUNISCI]", "&7In manual: message with [PUNISH]"),
                dev.prisma.ac.gui.Lang.t("&7quando un giocatore raggiunge un gradino.", "&7when a player reaches a step."))), click -> {
            editor.set("punish.suggest", !suggest);
            editor.saveAndApply();
            redraw();
        });

        boolean dry = editor.getBoolean("punish.dryRun", true);
        set(12, Items.toggle(dry, dev.prisma.ac.gui.Lang.t("Prova a vuoto", "Dry run"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Le punizioni automatiche scrivono nel log", "&7Automatic punishments write to the log"),
                dev.prisma.ac.gui.Lang.t("&7cosa avrebbero fatto, senza farlo.", "&7what they would have done, without doing it."),
                dev.prisma.ac.gui.Lang.t("&8Non tocca le punizioni date dallo staff.", "&8Does not touch punishments given by staff."))), click -> {
            editor.set("punish.dryRun", !dry);
            editor.saveAndApply();
            redraw();
        });

        double cooldown = editor.getDouble("punish.cooldownSeconds", 30);
        set(13, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bPausa fra due punizioni automatiche", "&bCooldown between two automatic punishments"),
                "&7" + Text.number(cooldown) + dev.prisma.ac.gui.Lang.t(" secondi per giocatore", " seconds per player"),
                "",
                dev.prisma.ac.gui.Lang.t("&aSinistro: +5   &cDestro: -5", "&aLeft: +5   &cRight: -5")), click -> {
            editor.set("punish.cooldownSeconds", Math.max(0, cooldown + (click.isRightClick() ? -5 : 5)));
            editor.saveAndApply();
            redraw();
        });

        boolean broadcast = staff.isPublicBroadcast();
        set(14, Items.toggle(broadcast, dev.prisma.ac.gui.Lang.t("Annuncio pubblico", "Public announcement"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Messaggio a tutto il server quando", "&7Message to the whole server when"),
                dev.prisma.ac.gui.Lang.t("&7qualcuno viene bannato o espulso.", "&7someone is banned or kicked."))), click -> {
            staff.setPublicBroadcast(!broadcast);
            redraw();
        });

        boolean external = staff.isExternalCommands();
        set(15, Items.toggle(external, dev.prisma.ac.gui.Lang.t("Usa un altro plugin di ban", "Use another ban plugin"), List.of(
                dev.prisma.ac.gui.Lang.t("&7Spento: ban list di Minecraft (funziona", "&7Off: Minecraft ban list (works"),
                dev.prisma.ac.gui.Lang.t("&7senza altri plugin).", "&7without other plugins)."),
                dev.prisma.ac.gui.Lang.t("&7Acceso: esegue i comandi di LiteBans,", "&7On: runs the commands of LiteBans,"),
                dev.prisma.ac.gui.Lang.t("&7EssentialsX... (li scegli qui sotto).", "&7EssentialsX... (you choose them below)."))), click -> {
            staff.setExternalCommands(!external);
            dev.prisma.ac.staff.Audit.log(viewer, dev.prisma.ac.log.StaffAudit.CONFIG, "-",
                    "external-commands.enabled: " + external + " -> " + !external + " (punishments.yml)");
            redraw();
        });

        String appeal = staff.message("appeal");
        set(16, Items.of("OAK_SIGN", dev.prisma.ac.gui.Lang.t("&bRiga del ricorso", "&bAppeal line"),
                dev.prisma.ac.gui.Lang.t("&7In fondo alla schermata di ban:", "&7At the bottom of the ban screen:"),
                "&f" + (appeal.isBlank() ? dev.prisma.ac.gui.Lang.t("&8(vuota)", "&8(empty)") : appeal),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: scrivi   &eQ: svuota", "&eClick: write   &eQ: clear")), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                staff.setMessage("appeal", "");
                redraw();
                return;
            }
            chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Riga del ricorso (colori con &, es. &7Ricorso: &bdiscord.gg/xxx)", "Appeal line (colors with &, e.g. &7Appeal: &bdiscord.gg/xxx)"), text -> {
                staff.setMessage("appeal", text);
                open();
            }, this::open);
        });

        // --- scale ---
        set(18, Items.of("LADDER", dev.prisma.ac.gui.Lang.t("&bScala a punti", "&bPoints ladder"),
                dev.prisma.ac.gui.Lang.t("&7Si applica il gradino piu' alto raggiunto.", "&7The highest step reached is applied."),
                dev.prisma.ac.gui.Lang.t("&7Click su un gradino per modificarlo.", "&7Click a step to edit it.")));
        List<PunishmentService.Step> ladder = new ArrayList<>(plugin.getPunishments().getLadder());
        ladder.sort((a, b) -> Double.compare(a.getVl(), b.getVl()));
        int slot = 19;
        for (PunishmentService.Step step : ladder) {
            if (slot > 25) {
                break;
            }
            List<String> lore = new ArrayList<>();
            lore.add(dev.prisma.ac.gui.Lang.t("&7Da &f", "&7From &f") + Text.number(step.getVl()) + dev.prisma.ac.gui.Lang.t(" &7VL punizioni", " &7punishment VL"));
            lore.add(dev.prisma.ac.gui.Lang.t("&7Azione: &f", "&7Action: &f") + step.describe());
            PunishReason reason = staff.getReason(step.getReasonId());
            if (reason != null) {
                lore.add("&8" + reason.getType().label() + " " + reason.getDurationsText());
            }
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&eClick: modifica", "&eClick: edit"));
            set(slot++, Items.of(reason != null ? reason.getIcon() : "IRON_BARS", "&c" + step.getKey(), lore),
                    click -> new LadderStepMenu(plugin, viewer, this, step.getKey()).open());
        }
        set(26, Items.of("LIME_DYE", dev.prisma.ac.gui.Lang.t("&aAggiungi gradino", "&aAdd step"), dev.prisma.ac.gui.Lang.t("&eClick: scegli il nome", "&eClick: choose the name")), click ->
                chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Nome del nuovo gradino (es. ban-grave)", "Name of the new step (e.g. severe-ban)"), text -> {
                    String key = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-");
                    if (key.isBlank() || editor.hasLadderStep(key)) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNome non valido o gia' usato.", "&cInvalid or already used name.")));
                        open();
                        return;
                    }
                    PunishReason first = staff.getReasons().stream().findFirst().orElse(null);
                    editor.set("punish.ladder." + key + ".vl", 150);
                    editor.set("punish.ladder." + key + "." + dev.prisma.ac.compat.ConfigUpgrade.STEP_REASON, first == null ? "" : first.getId());
                    editor.set("punish.ladder." + key + ".builtInBan", false);
                    if (first == null) {
                        editor.set("punish.ladder." + key + ".command", dev.prisma.ac.gui.Lang.t("kick %player% Comportamento sospetto", "kick %player% Suspicious behavior"));
                    }
                    editor.saveAndApply();
                    new LadderStepMenu(plugin, viewer, this, key).open();
                }, this::open));

        // --- external commands ---
        if (external) {
            String[][] commands = {
                    {"ban", dev.prisma.ac.gui.Lang.t("Ban permanente", "Permanent ban")}, {"tempban", dev.prisma.ac.gui.Lang.t("Ban a tempo", "Temporary ban")}, {"kick", dev.prisma.ac.gui.Lang.t("Espulsione", "Kick")}, {"unban", dev.prisma.ac.gui.Lang.t("Sban", "Unban")}};
            int s = 37;
            // 0.12.1 (security): these commands are run by the CONSOLE: writing them from the menu requires
            // prisma.admin.console (prisma.admin is not enough, since it is also given to moderators)
            boolean console = viewer.hasPermission("prisma.admin.console");
            for (String[] c : commands) {
                String current = staff.externalCommand(c[0]);
                set(s++, Items.of("COMMAND_BLOCK", "&b" + c[1],
                        "&f/" + current,
                        "",
                        "&8%player% %reason% %duration% (7d, 12h, perm)",
                        console ? dev.prisma.ac.gui.Lang.t("&eClick: scrivi il comando", "&eClick: write the command") : dev.prisma.ac.gui.Lang.t("&cPer cambiarlo serve prisma.admin.console", "&cChanging it requires prisma.admin.console")), click -> {
                    if (!console) {
                        viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cQuesti comandi li esegue la console: per cambiarli dal menu", "&cThese commands are run by the console: to change them from the menu")
                                + dev.prisma.ac.gui.Lang.t(" serve il permesso prisma.admin.console (o modificali in config.yml).", " you need the prisma.admin.console permission (or edit them in config.yml).")));
                        return;
                    }
                    chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Comando per: ", "Command for: ") + c[1] + dev.prisma.ac.gui.Lang.t(" (senza /)\nEs. tempban %player% %duration% %reason%", " (without /)\nE.g. tempban %player% %duration% %reason%"),
                            text -> {
                                String before = staff.externalCommand(c[0]);
                                staff.setExternalCommand(c[0], text.startsWith("/") ? text.substring(1) : text);
                                dev.prisma.ac.staff.Audit.log(viewer, dev.prisma.ac.log.StaffAudit.CONFIG, "-",
                                        "external-commands." + c[0] + ": " + before + " -> " + staff.externalCommand(c[0])
                                                + " (punishments.yml)");
                                open();
                            }, this::open);
                });
            }
        } else {
            set(40, Items.of("BOOKSHELF", dev.prisma.ac.gui.Lang.t("&7Ban con la ban list di Minecraft", "&7Ban with the Minecraft ban list"),
                    dev.prisma.ac.gui.Lang.t("&7Nessun altro plugin serve. Il giocatore", "&7No other plugin needed. The banned"),
                    dev.prisma.ac.gui.Lang.t("&7bannato vede la schermata di PrismaAC", "&7player sees the PrismaAC screen"),
                    dev.prisma.ac.gui.Lang.t("&7con motivo, durata e scadenza.", "&7with reason, duration and expiry.")));
        }
        back(45, parent);
        fillRow(0);
        fillRow(1);
        fillRow(5);
    }
}
