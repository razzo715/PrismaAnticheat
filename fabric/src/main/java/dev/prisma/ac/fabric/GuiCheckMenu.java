package dev.prisma.ac.fabric;

import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * A check (the plugin's CheckMenu): at the top the everyday buttons (enabled, alerts, sensitivity, punishment,
 * mitigation, weight, defaults), below each parameter, paged.
 */
final class GuiCheckMenu extends GuiMenu {

    private final GuiMenu parent;
    private final String name;
    private int page;

    GuiCheckMenu(PrismaFabric mod, ServerPlayer viewer, GuiMenu parent, String name) {
        super(mod, viewer);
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
        GuiConfig editor = mod.gui();
        GuiConfig.CheckInfo info = editor.check(name);
        boolean on = mod.settings().isCheckEnabled(name);

        // --- header with the explanation: lang/it.yml or lang/en.yml, otherwise the config comments ---
        List<String> header = new ArrayList<>();
        header.add(Lang.t("&7Categoria: &f", "&7Category: &f") + GuiCheckListMenu.label(info.category()));
        if (!mod.settings().hasSection(name)) {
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
                for (String wrapped : wrap(line, 44, "&7")) {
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
        set(4, glow(item(GuiCheckListMenu.icon(info.category()), "&b&l" + name, header), on));

        set(10, toggle(on, Lang.t("Check attivo", "Check enabled"), List.of(
                Lang.t("&7Spento: non guarda niente, niente alert", "&7Off: it looks at nothing, no alerts"),
                Lang.t("&7ne' VL da questo check.", "&7and no VL from this check."))), click -> {
            editor.set(path("enabled"), !on);
            editor.saveAndApply();
            redraw();
        });

        boolean alerts = editor.getDouble(path("alerts"), 1) >= 0.5;
        set(11, toggle(alerts, Lang.t("Alert allo staff", "Staff alerts"), List.of(
                Lang.t("&7Spento: il check lavora e conta i VL,", "&7Off: the check keeps working and counting"),
                Lang.t("&7ma non manda messaggi allo staff", "&7VL, but sends no messages to staff"),
                Lang.t("&7(resta la riga nel log del server).", "&7(the line stays in the server log)."))), click -> {
            editor.set(path("alerts"), alerts ? 0 : 1);
            editor.saveAndApply();
            redraw();
        });

        boolean ownLevel = editor.isSet(path("sensitivity"));
        int level = ownLevel ? Levels.clamp((int) editor.getDouble(path("sensitivity"), 3)) : 3;
        int global = Levels.clamp((int) Math.round(editor.getDouble("sensitivity", 3)));
        set(12, item("COMPARATOR", Lang.t("&bSensibilita'", "&bSensitivity"),
                Lang.t("&7Questo check: ", "&7This check: ") + (ownLevel ? Levels.describe(level)
                        : Lang.t("&8come la globale", "&8same as global")),
                Lang.t("&7Globale: ", "&7Global: ") + Levels.describe(global),
                String.join("\n", Levels.ladder(ownLevel ? level : 0)),
                Lang.t("&7In uso: soglie x", "&7In use: thresholds x") + Levels.number(mod.settings().getSensitivityFactor(name)),
                "",
                Lang.t("&a\u25B2 &fAlzando&7: bastano meno prove per un", "&a\u25B2 &fHigher&7: fewer proofs needed for an"),
                Lang.t("&7alert: cheat presi prima, piu' falsi flag.", "&7alert: cheats caught sooner, more false flags."),
                Lang.t("&c\u25BC &fAbbassando&7: ne servono di piu': meno", "&c\u25BC &fLower&7: more proofs needed: fewer"),
                Lang.t("&7falsi flag, cheat presi piu' tardi.", "&7false flags, cheats caught later."),
                Lang.t("&8Tocca le soglie dei buffer, non le misure.", "&8Scales buffer thresholds, not measurements."),
                "",
                Lang.t("&aSinistro: alza   &cDestro: abbassa", "&aLeft: raise   &cRight: lower"),
                Lang.t("&eShift+click: torna alla globale", "&eShift+click: back to global")), click -> {
            if (click.isShift()) {
                editor.set(path("sensitivity"), null);
            } else {
                editor.set(path("sensitivity"), Levels.clamp(level + (click.isRight() ? -1 : 1)));
            }
            editor.saveAndApply();
            redraw();
        });

        int mode = Levels.punishMode(editor.getDouble(path("punishable"), 0), editor.getDouble(path("autoPunish"), 1));
        set(13, item(mode == Levels.AUTOMATIC ? "NETHERITE_AXE" : mode == Levels.MANUAL ? "IRON_AXE" : "WOODEN_AXE",
                Lang.t("&bPunizione", "&bPunishment"),
                Lang.t("&7Ora: ", "&7Now: ") + Levels.punishName(mode),
                "",
                Lang.t("&7Solo alert&8: non conta per le punizioni.", "&7Alerts only&8: never counts for punishments."),
                Lang.t("&6Manuale&8: conta; alla soglia decide lo staff.", "&6Manual&8: counts; at the threshold staff decide."),
                Lang.t("&cAutomatica&8: conta; alla soglia punisce da solo", "&cAutomatic&8: counts; punishes by itself at"),
                Lang.t("&8  (punishments.yml).", "&8  the threshold (punishments.yml)."),
                "",
                Lang.t("&eClick: cambia", "&eClick: change")), click -> {
            int next = (mode + (click.isRight() ? 2 : 1)) % 3;
            editor.set(path("punishable"), next == Levels.ONLY_ALERT ? 0 : 1);
            editor.set(path("autoPunish"), next == Levels.AUTOMATIC ? 1 : 0);
            editor.saveAndApply();
            redraw();
        });

        double hitCancel = editor.getDouble(path("hitCancelMs"), 0);
        set(14, item("SHIELD", Lang.t("&bMitigazione", "&bMitigation"),
                Lang.t("&7Correzione dopo un flag: &f", "&7Correction after a flag: &f")
                        + dev.prisma.ac.mitigation.Mitigation.describe(
                        dev.prisma.ac.mitigation.Mitigation.kindOf(info.category(), name), Lang.english()),
                Lang.t("&7Colpi annullati dopo un flag: &f", "&7Hits cancelled after a flag: &f")
                        + (hitCancel > 0 ? (long) hitCancel + " ms" : Lang.t("&7generale (mitigation)", "&7general (mitigation)")),
                "",
                Lang.t("&7Invece di bannare, per un po' i colpi del", "&7Instead of banning, for a while the player's"),
                Lang.t("&7giocatore non fanno danno.", "&7hits deal no damage."),
                Lang.t("&c\u25BC &fAbbassando&7: effetto piu' breve; 0 = spenta.", "&c\u25BC &fLower&7: shorter effect; 0 = disabled."),
                "",
                Lang.t("&aSinistro: +500 ms   &cDestro: -500 ms", "&aLeft: +500 ms   &cRight: -500 ms"),
                Lang.t("&eShift+click: scrivi   &eQ: fabbrica", "&eShift+click: type   &eQ: default")), click -> {
            if (click.isDrop()) {
                editor.resetToFactory(path("hitCancelMs"));
            } else if (click.isShift()) {
                GuiParam.click(mod, this, viewer, path("hitCancelMs"), "hitCancelMs", click);
                return;
            } else {
                editor.set(path("hitCancelMs"), (long) Math.max(0, hitCancel + (click.isRight() ? -500 : 500)));
            }
            editor.saveAndApply();
            redraw();
        });

        double weight = editor.getDouble(path("vlWeight"), 1);
        set(15, item("EXPERIENCE_BOTTLE", Lang.t("&bPeso VL", "&bVL weight"),
                Lang.t("&7Ogni flag aggiunge &f", "&7Each flag adds &f") + Levels.number(weight) + " &7VL.",
                Lang.t("&a\u25B2 &fAlzando&7: porta prima alle punizioni.", "&a\u25B2 &fHigher&7: reaches punishments sooner."),
                Lang.t("&c\u25BC &fAbbassando&7: pesa meno; 0 = non conta.", "&c\u25BC &fLower&7: weighs less; 0 = never counts."),
                "",
                Lang.t("&aSinistro: +0.5   &cDestro: -0.5", "&aLeft: +0.5   &cRight: -0.5"),
                Lang.t("&eShift+click: scrivi   &eQ: fabbrica", "&eShift+click: type   &eQ: default")), click -> {
            if (click.isDrop()) {
                editor.resetToFactory(path("vlWeight"));
            } else if (click.isShift()) {
                GuiParam.click(mod, this, viewer, path("vlWeight"), "vlWeight", click);
                return;
            } else {
                editor.set(path("vlWeight"), Math.max(0, weight + (click.isRight() ? -0.5 : 0.5)));
            }
            editor.saveAndApply();
            redraw();
        });

        set(16, item("WATER_BUCKET", Lang.t("&bValori di fabbrica", "&bDefault values"),
                Lang.t("&7Rimette tutti i parametri di questo check", "&7Puts every setting of this check back"),
                Lang.t("&7come nel config originale.", "&7as in the original config."),
                "",
                Lang.t("&eShift+click: ripristina", "&eShift+click: reset")), click -> {
            if (!click.isShift()) {
                message(Lang.t("&7Per sicurezza serve &eshift+click&7.", "&7To be safe it needs &eshift+click&7."));
                return;
            }
            editor.resetToFactory("checks." + name);
            editor.saveAndApply();
            message("&a" + name + Lang.t(" riportato ai valori di fabbrica.", " reset to the default values."));
            redraw();
        });

        // --- parameters, paged ---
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
            set(slot++, GuiParam.render(mod, p, key, name), click -> GuiParam.click(mod, this, viewer, p, key, click));
        }
        if (params.isEmpty()) {
            set(31, item("BARRIER", Lang.t("&7Nessun parametro", "&7No settings"),
                    Lang.t("&7Questo check non ha soglie da tarare.", "&7This check has no thresholds to tune.")));
        }
        if (pages > 1) {
            set(47, item("ARROW", Lang.t("&7Parametri precedenti", "&7Previous settings"),
                    Lang.t("&8Pagina ", "&8Page ") + (page + 1) + "/" + pages), click -> {
                page = (page + pages - 1) % pages;
                redraw();
            });
            set(51, item("ARROW", Lang.t("&7Altri parametri", "&7More settings"),
                    Lang.t("&8Pagina ", "&8Page ") + (page + 1) + "/" + pages,
                    "&8" + params.size() + Lang.t(" parametri in tutto", " settings in total")), click -> {
                page = (page + 1) % pages;
                redraw();
            });
        }
        back(45, parent);
        set(49, item("BOOK", Lang.t("&bCome si usa", "&bHow to use"),
                Lang.t("&aSinistro&7: aumenta di un passo", "&aLeft click&7: one step up"),
                Lang.t("&cDestro&7: diminuisce di un passo", "&cRight click&7: one step down"),
                Lang.t("&eShift+click&7: scrivi il valore esatto in chat", "&eShift+click&7: type the exact value in chat"),
                Lang.t("&eQ &7(tasto butta): valore di fabbrica", "&eQ &7(drop key): default value"),
                "",
                Lang.t("&7Le carte &fbianche &7sono ai valori di fabbrica,", "&7White &fpaper &7= default value,"),
                Lang.t("&7la &cpolvere rossa &7indica un valore cambiato.", "&cred dust &7= a changed value."),
                Lang.t("&7Ogni modifica vale subito.", "&7Every change applies at once.")));
        int flags = GuiCheckListMenu.flagsOnline(mod, name);
        set(52, item("SPYGLASS", Lang.t("&bSegnalazioni ora", "&bFlags right now"),
                Lang.t("&7Flag di ", "&7Flags of ") + name + Lang.t(" sui giocatori online: &f", " on online players: &f") + flags));
        fillRow(1);
        fillRow(2);
        fillRow(5);
    }
}
