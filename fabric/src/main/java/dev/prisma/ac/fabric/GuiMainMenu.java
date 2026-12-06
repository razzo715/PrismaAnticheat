package dev.prisma.ac.fabric;

import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Theme;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

/**
 * /prisma settings on Fabric: the main panel. The same layout as the plugin's main menu for what the Fabric mod
 * has (checks, sensitivity, anti-xray, anti-ESP, mitigation, silent mode, VL reset, look and language); the staff
 * tools of the plugin are not here.
 */
final class GuiMainMenu extends GuiMenu {

    GuiMainMenu(PrismaFabric mod, ServerPlayer viewer) {
        super(mod, viewer);
    }

    @Override
    protected String title() {
        return Lang.t("&8PrismaAC &7- Impostazioni", "&8PrismaAC &7- Settings");
    }

    @Override
    protected int rows() {
        return 6;
    }

    @Override
    protected void build() {
        GuiConfig editor = mod.gui();
        int total = editor.checks().size();
        int active = 0;
        for (GuiConfig.CheckInfo info : editor.checks()) {
            if (mod.settings().isCheckEnabled(info.name())) {
                active++;
            }
        }
        String version = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("prismaac")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");
        set(4, item("NETHER_STAR", "&b&lPrismaAC &7" + version + " &8(Fabric)",
                Lang.t("&7Check attivi: &f", "&7Active checks: &f") + active + "&7/&f" + total,
                Lang.t("&7Giocatori tracciati: &f", "&7Tracked players: &f") + mod.dataManager().all().size(),
                "",
                Lang.t("&8Ogni modifica si salva subito nel config.yml", "&8Every change is saved to config.yml at once"),
                Lang.t("&8e vale da subito, senza /prisma reload.", "&8and applies at once, no /prisma reload.")));

        set(10, item("COMPASS", Lang.t("&bCheck", "&bChecks"),
                Lang.t("&7Attivi: &f", "&7Active: &f") + active + "&7/&f" + total,
                "",
                Lang.t("&7Accendi e spegni i check, cambia", "&7Turn checks on and off, change"),
                Lang.t("&7sensibilita', alert, punizione e", "&7sensitivity, alerts, punishment and"),
                Lang.t("&7ogni singolo parametro, con la spiegazione", "&7every single setting, with what it does"),
                Lang.t("&7di cosa cambia alzandolo o abbassandolo.", "&7and what raising or lowering it changes."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new GuiCheckListMenu(mod, viewer, this, null, 0).open());

        int level = (int) Math.round(editor.getDouble("sensitivity", 3));
        set(12, item("COMPARATOR", Lang.t("&bSensibilita' globale", "&bGlobal sensitivity"),
                Lang.t("&7Livello: ", "&7Level: ") + Levels.describe(level),
                "",
                String.join("\n", Levels.ladder(level)),
                "",
                Lang.t("&7Vale per tutti i check. Ogni check puo'", "&7Applies to every check. Each check can"),
                Lang.t("&7avere un livello suo: i due si moltiplicano.", "&7have its own level: the two multiply."),
                Lang.t("&9Bassa&7: servono piu' prove prima di un alert", "&9Low&7: more proofs needed before an alert"),
                Lang.t("&7(meno falsi positivi, cheat presi piu' tardi).", "&7(fewer false positives, cheats caught later)."),
                Lang.t("&cAlta&7: bastano meno prove.", "&cHigh&7: fewer proofs are enough."),
                "",
                Lang.t("&aSinistro: alza   &cDestro: abbassa", "&aLeft: raise   &cRight: lower")), click -> {
            editor.set("sensitivity", Levels.clamp(level + (click.isRight() ? -1 : 1)));
            editor.saveAndApply();
            redraw();
        });

        set(14, item("SHIELD", Lang.t("&bMitigazione", "&bMitigation"),
                Lang.t("&7Le correzioni dopo un flag: setback,", "&7The corrections after a flag: setback,"),
                Lang.t("&7colpi e blocchi annullati, discesa", "&7cancelled hits and blocks, forced"),
                Lang.t("&7forzata, danno da caduta.", "&7descent, fall damage."),
                "",
                Lang.t("&eClick: impostazioni", "&eClick: settings")),
                click -> new GuiSectionMenu(mod, viewer, this, "mitigation", Lang.t("Mitigazione", "Mitigation")).open());

        boolean byDefault = editor.getBoolean("alerts-by-default", true);
        set(16, toggle(byDefault, Lang.t("Alert all'ingresso", "Alerts on join"), List.of(
                Lang.t("&7Acceso: chi ha prisma.admin riceve gli", "&7On: whoever has prisma.admin gets the"),
                Lang.t("&7alert appena entra. Ognuno puo' sempre", "&7alerts on join. Everyone can still"),
                Lang.t("&7usare &f/prisma alerts&7.", "&7use &f/prisma alerts&7."))), click -> {
            editor.set("alerts-by-default", !byDefault);
            editor.saveAndApply();
            redraw();
        });

        boolean xray = editor.getBoolean("antiEsp.blocks.enabled", true);
        set(28, item("DIAMOND_ORE", "&bAnti-xray",
                Lang.t("&7Stato: ", "&7State: ") + (xray ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")),
                "",
                Lang.t("&7Minerali finti nella roccia e niente", "&7Fake ores in the stone and no view"),
                Lang.t("&7vista sotto il deepslate.", "&7below the deepslate."),
                Lang.t("&8Mondi su Fabric: overworld, the_nether, the_end.", "&8Worlds on Fabric: overworld, the_nether, the_end."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")),
                click -> new GuiSectionMenu(mod, viewer, this, "antiEsp.blocks", "Anti-xray").open());

        boolean esp = editor.getBoolean("antiEsp.enabled", true);
        set(30, item("ENDER_EYE", Lang.t("&bAnti-ESP (giocatori e mob)", "&bAnti-ESP (players and mobs)"),
                Lang.t("&7Stato: ", "&7State: ") + (esp ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")),
                "",
                Lang.t("&7Non manda al client chi e' dietro i", "&7Does not send the client who is behind"),
                Lang.t("&7muri: l'ESP non ha niente da disegnare.", "&7walls: ESP has nothing to draw."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")),
                click -> new GuiSectionMenu(mod, viewer, this, "antiEsp", "Anti-ESP").open());

        boolean silent = editor.getBoolean("silent", false);
        set(32, toggle(silent, Lang.t("Modalita' silenziosa", "Silent mode"), List.of(
                Lang.t("&7Accesa: i check non toccano il gioco.", "&7On: checks never touch the game."),
                Lang.t("&7Niente colpi annullati, niente setback,", "&7No cancelled hits, no setbacks,"),
                Lang.t("&7niente click annullati, niente prove sul", "&7no cancelled clicks, no totem"),
                Lang.t("&7totem. Alert e punizioni restano.", "&7tests. Alerts and punishments stay."))), click -> {
            editor.set("silent", !silent);
            editor.saveAndApply();
            redraw();
        });

        boolean reset = editor.getBoolean("violation-reset.enabled", true);
        int minutes = (int) editor.getDouble("violation-reset.minutes", 8);
        set(34, item("MILK_BUCKET", Lang.t("&bReset dei VL", "&bVL reset"),
                reset ? Lang.t("&7Chi non segnala per &f", "&7Who is not flagged for &f") + minutes
                        + Lang.t(" minuti &7torna a 0.", " minutes &7goes back to 0.")
                        : Lang.t("&cSpento: i VL calano piano.", "&cOff: VL go down slowly."),
                Lang.t("&a\u25B2 &fAlzando&7: i VL restano piu' a lungo.", "&a\u25B2 &fHigher&7: VL stay longer."),
                Lang.t("&c\u25BC &fAbbassando&7: si azzerano prima.", "&c\u25BC &fLower&7: they reset sooner."),
                "",
                Lang.t("&aSinistro: +1 minuto   &cDestro: -1", "&aLeft: +1 minute   &cRight: -1"),
                "&eShift+click: " + (reset ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on"))), click -> {
            if (click.isShift()) {
                editor.set("violation-reset.enabled", !reset);
            } else {
                editor.set("violation-reset.minutes", Math.max(1, minutes + (click.isRight() ? -1 : 1)));
            }
            editor.saveAndApply();
            redraw();
        });

        set(51, item("CLOCK", Lang.t("&bRicarica dal disco", "&bReload from disk"),
                Lang.t("&7Rilegge config.yml se l'hai", "&7Reads config.yml again if you"),
                Lang.t("&7modificato a mano.", "&7edited it by hand."),
                "",
                Lang.t("&eClick: ricarica", "&eClick: reload")), click -> {
            mod.reload();
            editor.load();
            message(Lang.t("&aRicaricato.", "&aReloaded."));
            redraw();
        });

        boolean dark = Theme.dark();
        set(45, item(dark ? "BLACK_STAINED_GLASS" : "LIGHT_GRAY_STAINED_GLASS", Lang.t("&bAspetto dei menu", "&bMenu look"),
                Lang.t("&7Adesso: ", "&7Now: ") + (dark ? Lang.t("&fscuro", "&fdark") : Lang.t("&fclassico", "&fclassic")),
                "",
                "&eClick: " + (dark ? Lang.t("classico", "classic") : Lang.t("scuro", "dark"))), click -> {
            editor.set("gui.theme", dark ? "classico" : "scuro");
            editor.saveAndApply();
            open();
        });

        boolean english = Lang.english();
        set(46, item(english ? "BLUE_BANNER" : "GREEN_BANNER", Lang.t("&bLingua dei menu", "&bMenu language"),
                Lang.t("&7Adesso: &fitaliano", "&7Now: &fEnglish"),
                "",
                "&eClick: " + (english ? "italiano" : "English")), click -> {
            editor.set("gui.language", english ? "it" : "en");
            editor.saveAndApply();
            open();
        });
        fillEmpty();
    }
}
