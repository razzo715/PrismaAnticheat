package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.gui.ParamEditor;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.List;

/**
 * A check: at the top the everyday buttons (enabled, alerts,
 * sensitivity, punishment, mitigation, weight), below each parameter.
 */
public final class CheckMenu extends Menu {

    private final Menu parent;
    private final String name;
    /** 0.12: parameters page (18 per page: velocity has almost 30). */
    private int page;

    public CheckMenu(PrismaPlugin plugin, Player viewer, Menu parent, String name) {
        super(plugin, viewer);
        this.parent = parent;
        this.name = name;
    }

    @Override
    protected String title() {
        return "&8Check &7" + name;
    }

    @Override
    protected int rows() {
        return 6;
    }

    private String path(String key) {
        return "checks." + name + "." + key;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        ConfigEditor.CheckInfo info = editor.getCheck(name);
        boolean on = plugin.getSettings().isCheckEnabled(name);

        // --- header with the explanation: lang/it.yml or lang/en.yml, otherwise the config comments ---
        List<String> header = new ArrayList<>();
        header.add(Lang.t("&7Categoria: &f", "&7Category: &f") + CheckListMenu.label(info.category()));
        if (!plugin.getSettings().hasSection(name)) {
            header.add(Lang.t("&8Il tuo config.yml non ha questa sezione:", "&8Your config.yml has no section for it:"));
            header.add(Lang.t("&8gira coi valori di fabbrica finche' non", "&8it runs with the default values until"));
            header.add(Lang.t("&8cambi qualcosa da qui.", "&8you change something here."));
        }
        List<String> explained = Lang.checkWhat(name);
        List<String> comments = explained.isEmpty() ? editor.comments("checks." + name) : explained;
        if (!comments.isEmpty()) {
            header.add("");
            int lines = 0;
            for (String line : comments) {
                for (String wrapped : Text.wrap(line, 44, "&7")) {
                    if (lines++ < 14) {
                        header.add(wrapped);
                    }
                }
            }
            if (lines > 14) {
                header.add(Lang.t("&8... (il resto nel config.yml)", "&8... (more in config.yml)"));
            }
        }
        header.add("");
        header.add(Lang.t("&8Passa sui parametri qui sotto: cosa fa", "&8Hover the settings below: what each"));
        header.add(Lang.t("&8ognuno e cosa cambia alzandolo o abbassandolo.", "&8one does, and what raising or lowering it changes."));
        set(4, Items.glow(Items.of(CheckListMenu.icon(info.category()), "&b&l" + name, header), on));

        // --- buttons ---
        set(10, Items.toggle(on, Lang.t("Check attivo", "Check enabled"), List.of(
                Lang.t("&7Spento: non guarda niente, niente alert", "&7Off: it looks at nothing, no alerts"),
                Lang.t("&7ne' VL da questo check.", "&7and no VL from this check."))), click -> {
            editor.set(path("enabled"), !on);
            editor.saveAndApply();
            redraw();
        });

        boolean alerts = editor.getDouble(path("alerts"), 1) >= 0.5;
        set(11, Items.toggle(alerts, Lang.t("Alert allo staff", "Staff alerts"), List.of(
                Lang.t("&7Spento: il check lavora e conta i VL,", "&7Off: the check keeps working and counting"),
                Lang.t("&7ma non manda messaggi allo staff", "&7VL, but sends no messages to staff"),
                Lang.t("&7(resta la riga nel log del server).", "&7(the line stays in the server log)."))), click -> {
            editor.set(path("alerts"), alerts ? 0 : 1);
            editor.saveAndApply();
            redraw();
        });

        boolean ownLevel = editor.cfg().isSet(path("sensitivity"));
        int level = ownLevel ? Levels.clamp((int) editor.getDouble(path("sensitivity"), 3)) : 3;
        int global = Levels.clamp((int) Math.round(editor.getDouble("sensitivity", 3)));
        set(12, Items.of("COMPARATOR", Lang.t("&bSensibilita'", "&bSensitivity"),
                Lang.t("&7Questo check: ", "&7This check: ") + (ownLevel ? Levels.describe(level)
                        : Lang.t("&8come la globale", "&8same as global")),
                Lang.t("&7Globale: ", "&7Global: ") + Levels.describe(global),
                String.join("\n", Levels.ladder(ownLevel ? level : 0)),
                Lang.t("&7In uso: soglie x", "&7In use: thresholds x") + Text.number(plugin.getSettings().getSensitivityFactor(name)),
                "",
                Lang.t("&a\u25B2 &fAlzando&7: bastano meno prove per un", "&a\u25B2 &fHigher&7: fewer proofs needed for an"),
                Lang.t("&7alert: cheat presi prima, piu' falsi flag.", "&7alert: cheats caught sooner, more false flags."),
                Lang.t("&c\u25BC &fAbbassando&7: ne servono di piu': meno", "&c\u25BC &fLower&7: more proofs needed: fewer"),
                Lang.t("&7falsi flag, cheat presi piu' tardi.", "&7false flags, cheats caught later."),
                Lang.t("&8Tocca le soglie dei buffer, non le misure.", "&8Scales buffer thresholds, not measurements."),
                "",
                Lang.t("&aSinistro: alza   &cDestro: abbassa", "&aLeft: raise   &cRight: lower"),
                Lang.t("&eShift+click: torna alla globale", "&eShift+click: back to global")), click -> {
            if (click.isShiftClick()) {
                editor.set(path("sensitivity"), null);
            } else {
                int next = Levels.clamp(level + (click.isRightClick() ? -1 : 1));
                editor.set(path("sensitivity"), next);
            }
            editor.saveAndApply();
            redraw();
        });

        int mode = Levels.punishMode(editor.getDouble(path("punishable"), 0), editor.getDouble(path("autoPunish"), 1));
        List<String> punishLore = new ArrayList<>();
        punishLore.add(Lang.t("&7Ora: ", "&7Now: ") + Levels.punishName(mode));
        punishLore.add("");
        punishLore.add(Lang.t("&7Solo alert&8: non conta per le punizioni.", "&7Alerts only&8: never counts for punishments."));
        punishLore.add(Lang.t("&6Manuale&8: conta; alla soglia lo staff riceve", "&6Manual&8: counts; at the threshold staff get"));
        punishLore.add(Lang.t("&8  [PUNISCI] e decide lui.", "&8  [PUNISH] and decide."));
        punishLore.add(Lang.t("&cAutomatica&8: conta; alla soglia punisce da solo", "&cAutomatic&8: counts; punishes by itself at"));
        punishLore.add(Lang.t("&8  (solo con le punizioni automatiche accese).", "&8  the threshold (only if auto punish is on)."));
        if (mode == Levels.AUTOMATIC && !plugin.getPunishments().isEnabled()) {
            punishLore.add("");
            punishLore.add(Lang.t("&eLe punizioni automatiche sono spente:", "&eAutomatic punishments are off:"));
            punishLore.add(Lang.t("&eper ora anche questo check chiede allo staff.", "&efor now this check asks staff too."));
        }
        punishLore.add("");
        punishLore.add(Lang.t("&eClick: cambia", "&eClick: change"));
        set(13, Items.of(mode == Levels.AUTOMATIC ? "NETHERITE_AXE" : mode == Levels.MANUAL ? "IRON_AXE" : "WOODEN_AXE",
                Lang.t("&bPunizione", "&bPunishment"), punishLore), click -> {
            int next = (mode + (click.isRightClick() ? 2 : 1)) % 3;
            editor.set(path("punishable"), next == Levels.ONLY_ALERT ? 0 : 1);
            editor.set(path("autoPunish"), next == Levels.AUTOMATIC ? 1 : 0);
            editor.saveAndApply();
            redraw();
        });

        double hitCancel = editor.getDouble(path("hitCancelMs"), 0);
        set(14, Items.of("SHIELD", Lang.t("&bMitigazione", "&bMitigation"),
                // 0.12.1: the correction for its type (mitigation section of the config)
                Lang.t("&7Correzione dopo un flag: &f", "&7Correction after a flag: &f")
                        + dev.prisma.ac.mitigation.Mitigation.describe(
                        dev.prisma.ac.mitigation.Mitigation.kindOf(info.category(), name), Lang.english()),
                Lang.t("&7Colpi annullati dopo un flag: &f", "&7Hits cancelled after a flag: &f")
                        + (hitCancel > 0 ? (long) hitCancel + " ms" : Lang.t("&7generale (mitigation)",
                        "&7general (mitigation)")),
                "",
                Lang.t("&7Invece di bannare, per un po' i colpi del", "&7Instead of banning, for a while the player's"),
                Lang.t("&7giocatore non fanno danno. Un innocente", "&7hits deal no damage. An innocent player"),
                Lang.t("&7perde qualche colpo, un cheater il vantaggio.", "&7loses a few hits, a cheater the advantage."),
                Lang.t("&a\u25B2 &fAlzando&7: il cheat rende meno a lungo,", "&a\u25B2 &fHigher&7: the cheat is useless for longer,"),
                Lang.t("&7un falso flag costa piu' colpi a un onesto.", "&7a false flag costs a legit player more hits."),
                Lang.t("&c\u25BC &fAbbassando&7: effetto piu' breve; 0 = spenta.", "&c\u25BC &fLower&7: shorter effect; 0 = disabled."),
                "",
                Lang.t("&aSinistro: +500 ms   &cDestro: -500 ms", "&aLeft: +500 ms   &cRight: -500 ms"),
                Lang.t("&eShift+click: scrivi   &eQ: fabbrica", "&eShift+click: type   &eQ: default")), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.resetToFactory(path("hitCancelMs"));
            } else if (click.isShiftClick()) {
                ParamEditor.click(plugin, this, viewer, path("hitCancelMs"), "hitCancelMs", click);
                return;
            } else {
                double next = Math.max(0, hitCancel + (click.isRightClick() ? -500 : 500));
                editor.set(path("hitCancelMs"), (long) next);
            }
            editor.saveAndApply();
            redraw();
        });

        double weight = editor.getDouble(path("vlWeight"), 1);
        set(15, Items.of("EXPERIENCE_BOTTLE", Lang.t("&bPeso VL", "&bVL weight"),
                Lang.t("&7Ogni flag aggiunge &f", "&7Each flag adds &f") + Text.number(weight) + " &7VL.",
                Lang.t("&7Conta per la scala di punizioni (se il", "&7It counts for the punishment ladder (if"),
                Lang.t("&7check non e' in \"solo alert\").", "&7the check is not \"alerts only\")."),
                Lang.t("&a\u25B2 &fAlzando&7: questo check porta prima ai", "&a\u25B2 &fHigher&7: this check reaches the ladder"),
                Lang.t("&7gradini della scala.", "&7steps sooner."),
                Lang.t("&c\u25BC &fAbbassando&7: pesa meno; 0 = non conta.", "&c\u25BC &fLower&7: weighs less; 0 = never counts."),
                "",
                Lang.t("&aSinistro: +0.5   &cDestro: -0.5", "&aLeft: +0.5   &cRight: -0.5"),
                Lang.t("&eShift+click: scrivi   &eQ: fabbrica", "&eShift+click: type   &eQ: default")), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.resetToFactory(path("vlWeight"));
            } else if (click.isShiftClick()) {
                ParamEditor.click(plugin, this, viewer, path("vlWeight"), "vlWeight", click);
                return;
            } else {
                double next = Math.max(0, weight + (click.isRightClick() ? -0.5 : 0.5));
                editor.set(path("vlWeight"), next);
            }
            editor.saveAndApply();
            redraw();
        });

        set(16, Items.of("WATER_BUCKET", Lang.t("&bValori di fabbrica", "&bDefault values"),
                Lang.t("&7Rimette tutti i parametri di questo check", "&7Puts every setting of this check back"),
                Lang.t("&7come nel config originale del plugin.", "&7as in the plugin's original config."),
                "",
                Lang.t("&eShift+click: ripristina", "&eShift+click: reset")), click -> {
            if (!click.isShiftClick()) {
                viewer.sendMessage(Text.color(Lang.t("&7Per sicurezza serve &eshift+click&7.", "&7To be safe it needs &eshift+click&7.")));
                return;
            }
            editor.resetToFactory("checks." + name);
            editor.saveAndApply();
            viewer.sendMessage(Text.color(Text.PREFIX + "&a" + name
                    + Lang.t(" riportato ai valori di fabbrica.", " reset to the default values.")));
            redraw();
        });

        // --- punishment for this check: "after N flags, this reason" ---
        int after = (int) Math.round(editor.getDouble(path("punishAfter"), 0));
        String reasonId = editor.getString(path("punishReason"),
                dev.prisma.ac.staff.StaffModule.defaultReason(name, info.category()));
        dev.prisma.ac.staff.PunishReason reason = plugin.getStaff().getPunishments().getReason(reasonId);
        List<String> afterLore = new ArrayList<>();
        afterLore.add(after > 0 ? Lang.t("&7Dopo &f", "&7After &f") + after + Lang.t(" &7flag di questo check", " &7flags of this check")
                : Lang.t("&7Spenta &8(conta solo la scala)", "&7Off &8(only the ladder counts)"));
        afterLore.add(Lang.t("&7Motivo: &f", "&7Reason: &f") + (reason == null ? "&c'" + reasonId + Lang.t("' non esiste", "' does not exist") : reason.getName()));
        afterLore.add(Lang.t("&a\u25B2 &fAlzando&7: servono piu' flag prima della", "&a\u25B2 &fHigher&7: more flags needed before the"));
        afterLore.add(Lang.t("&7punizione (piu' prudente).", "&7punishment (safer)."));
        afterLore.add(Lang.t("&c\u25BC &fAbbassando&7: punisce prima; 0 = mai.", "&c\u25BC &fLower&7: punishes sooner; 0 = never."));
        afterLore.add("");
        if (mode == Levels.ONLY_ALERT) {
            afterLore.add(Lang.t("&eIl check e' in \"solo alert\": metti Punizione", "&eThe check is \"alerts only\": set Punishment"));
            afterLore.add(Lang.t("&esu Manuale o Automatica perche' conti.", "&eto Manual or Automatic for this to count."));
        } else if (mode == Levels.MANUAL || !plugin.getPunishments().isEnabled()) {
            afterLore.add(Lang.t("&7Alla soglia lo staff riceve &c[PUNISCI]&7.", "&7At the threshold staff get &c[PUNISH]&7."));
        } else {
            afterLore.add(Lang.t("&7Alla soglia il motivo si applica da solo", "&7At the threshold the reason applies by itself")
                    + (plugin.getPunishments().isDryRun() ? Lang.t(" &8(prova a vuoto)", " &8(dry run)") : "") + ".");
        }
        afterLore.add("");
        afterLore.add(Lang.t("&aSinistro: +1   &cDestro: -1   &eShift: scrivi", "&aLeft: +1   &cRight: -1   &eShift: type"));
        set(19, Items.of("TARGET", Lang.t("&bPunisci dopo N flag", "&bPunish after N flags"), afterLore), click -> {
            if (click.isShiftClick()) {
                chat().ask(viewer, Lang.t("Dopo quanti flag di ", "After how many flags of ") + name
                        + Lang.t(" punire? (0 = mai)", " to punish? (0 = never)"), text -> {
                    Double parsed = ParamEditor.parse(text);
                    if (parsed == null || parsed < 0) {
                        viewer.sendMessage(Text.color(Lang.t("&cNumero non valido.", "&cInvalid number.")));
                    } else {
                        editor.set(path("punishAfter"), (int) Math.round(parsed));
                        editor.saveAndApply();
                    }
                    open();
                }, this::open);
                return;
            }
            editor.set(path("punishAfter"), Math.max(0, after + (click.isRightClick() ? -1 : 1)));
            editor.saveAndApply();
            redraw();
        });
        set(20, Items.of(reason == null ? "BARRIER" : reason.getIcon(), Lang.t("&bMotivo della punizione", "&bPunishment reason"),
                "&f" + (reason == null ? reasonId + Lang.t(" (non esiste)", " (does not exist)") : reason.getName()),
                reason == null ? "" : "&7" + reason.getType().label() + " " + reason.getDurationsText(),
                "",
                Lang.t("&eClick: scegli", "&eClick: choose")), click -> new ReasonPickerMenu(plugin, viewer, this, picked -> {
            editor.set(path("punishReason"), picked.getId());
            editor.saveAndApply();
            open();
        }).open());

        // --- parameters ---
        // 0.12: paged. Before, there was room for 18 and the rest disappeared without
        // warning: 10 velocity parameters could not be touched from the menu.
        List<String> params = new ArrayList<>();
        for (String key : editor.numericKeys("checks." + name)) {
            if (!editor.isManaged(key)) {
                params.add(key);
            }
        }
        int perPage = 18;
        int pages = Math.max(1, (params.size() + perPage - 1) / perPage);
        page = Math.max(0, Math.min(page, pages - 1));
        int slot = 27;
        for (int i = page * perPage; i < Math.min(params.size(), (page + 1) * perPage); i++) {
            String key = params.get(i);
            String p = path(key);
            set(slot++, ParamEditor.render(plugin, p, key, name),
                    click -> ParamEditor.click(plugin, this, viewer, p, key, click));
        }
        if (params.isEmpty()) {
            set(31, Items.of("BARRIER", Lang.t("&7Nessun parametro", "&7No settings"),
                    Lang.t("&7Questo check non ha soglie da tarare.", "&7This check has no thresholds to tune.")));
        }
        if (pages > 1) {
            set(47, Items.of("ARROW", Lang.t("&7Parametri precedenti", "&7Previous settings"),
                    Lang.t("&8Pagina ", "&8Page ") + (page + 1) + "/" + pages), click -> {
                page = (page + pages - 1) % pages;
                redraw();
            });
            set(51, Items.of("ARROW", Lang.t("&7Altri parametri", "&7More settings"),
                    Lang.t("&8Pagina ", "&8Page ") + (page + 1) + "/" + pages,
                    "&8" + params.size() + Lang.t(" parametri in tutto", " settings in total")), click -> {
                page = (page + 1) % pages;
                redraw();
            });
        }

        back(45, parent);
        set(49, Items.of("BOOK", Lang.t("&bCome si usa", "&bHow to use"),
                Lang.t("&aSinistro&7: aumenta di un passo", "&aLeft click&7: one step up"),
                Lang.t("&cDestro&7: diminuisce di un passo", "&cRight click&7: one step down"),
                Lang.t("&eShift+click&7: scrivi il valore esatto in chat", "&eShift+click&7: type the exact value in chat"),
                Lang.t("&eQ &7(tasto butta): valore di fabbrica", "&eQ &7(drop key): default value"),
                "",
                Lang.t("&7Ogni parametro spiega cosa fa e cosa", "&7Every setting explains what it does and"),
                Lang.t("&7cambia alzandolo &a\u25B2 &7o abbassandolo &c\u25BC&7.", "&7what raising &a\u25B2 &7or lowering &c\u25BC &7it changes."),
                Lang.t("&7Le carte &fbianche &7sono ai valori di fabbrica,", "&7White &fpaper &7= default value,"),
                Lang.t("&7la &cpolvere rossa &7indica un valore cambiato.", "&cred dust &7= a changed value."),
                Lang.t("&7Ogni modifica vale subito.", "&7Every change applies at once."),
                "",
                Lang.t("&8Lingua: gui.language (it/en), anche dal", "&8Language: gui.language (it/en), also from"),
                Lang.t("&8menu principale.", "&8the main menu.")));
        int flags = CheckListMenu.flagsOnline(plugin, name);
        set(52, Items.of("SPYGLASS", Lang.t("&bSegnalazioni ora", "&bFlags right now"),
                Lang.t("&7Flag di ", "&7Flags of ") + name + Lang.t(" sui giocatori online: &f", " on online players: &f") + flags,
                "",
                "&eClick: sus list"), click -> {
            viewer.closeInventory();
            dev.prisma.ac.sus.SusMenu.open(plugin, viewer);
        });
        fillRow(1);
        fillRow(2);
        fillRow(5);
    }
}
