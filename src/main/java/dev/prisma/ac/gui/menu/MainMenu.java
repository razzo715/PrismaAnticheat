package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Lang;
import dev.prisma.ac.gui.Levels;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** /prisma settings: the main panel. */
public final class MainMenu extends Menu {

    public MainMenu(PrismaPlugin plugin, Player viewer) {
        super(plugin, viewer);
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
        ConfigEditor editor = plugin.getStaff().getEditor();
        int total = editor.getChecks().size();
        int active = 0;
        for (ConfigEditor.CheckInfo info : editor.getChecks()) {
            if (plugin.getSettings().isCheckEnabled(info.name())) {
                active++;
            }
        }
        boolean auto = plugin.getPunishments().isEnabled();

        set(4, Items.of("NETHER_STAR", "&b&lPrismaAC &7" + plugin.getDescription().getVersion(),
                Lang.t("&7Check attivi: &f", "&7Active checks: &f") + active + "&7/&f" + total,
                Lang.t("&7Punizioni: ", "&7Punishments: ") + (auto ? Lang.t("&cautomatiche", "&cautomatic") + (plugin.getPunishments().isDryRun()
                        ? Lang.t(" &8(prova a vuoto)", " &8(dry run)") : "") : Lang.t("&6manuali &8(decide lo staff)", "&6manual &8(staff decides)")),
                Lang.t("&7Giocatori tracciati: &f", "&7Tracked players: &f") + plugin.getDataManager().all().size(),
                "",
                Lang.t("&8Ogni modifica si salva subito nel config.yml", "&8Every change is saved to config.yml at once"),
                Lang.t("&8e vale da subito, senza /prisma reload.", "&8and applies at once, no /prisma reload.")));

        set(10, Items.of("COMPASS", dev.prisma.ac.gui.Lang.t("&bCheck", "&bChecks"),
                Lang.t("&7Attivi: &f", "&7Active: &f") + active + "&7/&f" + total,
                "",
                Lang.t("&7Accendi e spegni i check, cambia", "&7Turn checks on and off, change"),
                Lang.t("&7sensibilita', alert, punizione e", "&7sensitivity, alerts, punishment and"),
                Lang.t("&7ogni singolo parametro, con la spiegazione", "&7every single setting, with what it does"),
                Lang.t("&7di cosa cambia alzandolo o abbassandolo.", "&7and what raising or lowering it changes."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new CheckListMenu(plugin, viewer, this, null, 0).open());

        int level = (int) Math.round(editor.getDouble("sensitivity", 3));
        set(12, Items.of("COMPARATOR", Lang.t("&bSensibilita' globale", "&bGlobal sensitivity"),
                Lang.t("&7Livello: ", "&7Level: ") + Levels.describe(level),
                "",
                String.join("\n", Levels.ladder(level)),
                "",
                Lang.t("&7Vale per tutti i check. Ogni check puo'", "&7Applies to every check. Each check can"),
                Lang.t("&7avere un livello suo: i due si moltiplicano.", "&7have its own level: the two multiply."),
                Lang.t("&9Bassa&7: servono piu' prove prima di un alert", "&9Low&7: more proofs needed before an alert"),
                Lang.t("&7(meno falsi positivi, cheat presi piu' tardi).", "&7(fewer false positives, cheats caught later)."),
                Lang.t("&cAlta&7: bastano meno prove.", "&cHigh&7: fewer proofs are enough."),
                Lang.t("&8Tocca solo le soglie di buffer (maxBuffer),", "&8Only scales buffer thresholds (maxBuffer),"),
                Lang.t("&8non le misure fisiche.", "&8not physical measurements."),
                "",
                Lang.t("&aSinistro: alza   &cDestro: abbassa", "&aLeft: raise   &cRight: lower")), click -> {
            int next = Levels.clamp(level + (click.isRightClick() ? -1 : 1));
            editor.set("sensitivity", next);
            editor.saveAndApply();
            redraw();
        });

        set(14, Items.of("IRON_AXE", Lang.t("&bPunizioni", "&bPunishments"),
                Lang.t("&7Automatiche: ", "&7Automatic: ") + (auto ? Lang.t("&cSI", "&cYES") : Lang.t("&aNO &8(decide lo staff)", "&aNO &8(staff decides)")),
                Lang.t("&7Prova a vuoto: ", "&7Dry run: ") + (plugin.getPunishments().isDryRun() ? Lang.t("&aSI", "&aYES") : "&cNO"),
                Lang.t("&7Gradini della scala: &f", "&7Ladder steps: &f") + plugin.getPunishments().getLadder().size(),
                "",
                Lang.t("&7Scala a punti, modalita' manuale o", "&7Points ladder, manual or automatic"),
                Lang.t("&7automatica, comandi di altri plugin.", "&7mode, commands of other plugins."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new PunishSettingsMenu(plugin, viewer, this).open());

        set(16, Items.of("WRITABLE_BOOK", Lang.t("&bMotivi di punizione", "&bPunishment reasons"),
                Lang.t("&7Motivi: &f", "&7Reasons: &f") + plugin.getStaff().getPunishments().getReasons().size(),
                "",
                Lang.t("&7I motivi pronti del menu /punish:", "&7The ready-made reasons of /punish:"),
                Lang.t("&7tipo, durate per le recidive, testo.", "&7type, durations for repeat offenders, text."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new ReasonsMenu(plugin, viewer, this).open());

        // --- row 2: staff at work ---
        set(19, Items.of("SPIDER_EYE", "&cSus list",
                Lang.t("&7Chi e' piu' probabile che stia barando", "&7Who is most likely cheating"),
                Lang.t("&7ADESSO (flag recenti, pesati).", "&7RIGHT NOW (recent flags, weighted)."),
                Lang.t("&7Sulla testa: sinistro teletrasporto in", "&7On a head: left click teleports in"),
                Lang.t("&7vanish, Q menu ban. Anche con &f/sus&7.", "&7vanish, Q ban menu. Also &f/sus&7."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> {
            viewer.closeInventory();
            dev.prisma.ac.sus.SusMenu.open(plugin, viewer);
        });

        set(21, Items.of("TOTEM_OF_UNDYING", Lang.t("&bProve attive", "&bActive tests"),
                "&7Autototem: " + (editor.getDouble("checks.autototem.challenge", 1) >= 0.5
                        ? Lang.t("&cautomatica", "&cautomatic") : Lang.t("&esolo comando", "&ecommand only")),
                "&7Knockback: " + (plugin.getStaff().getTests().isKnockbackAuto()
                        ? Lang.t("&cautomatica", "&cautomatic") : Lang.t("&esolo comando", "&ecommand only")),
                "",
                Lang.t("&7/prisma test <giocatore> autototem|knockback", "&7/prisma test <player> autototem|knockback"),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new TestsMenu(plugin, viewer, this).open());

        boolean mine = plugin.getAlertViewers().contains(viewer.getUniqueId());
        set(23, Items.of("BELL", Lang.t("&bAlert e notifiche", "&bAlerts and notifications"),
                Lang.t("&7I tuoi alert: ", "&7Your alerts: ") + (mine ? Lang.t("&aaccesi", "&aenabled") : Lang.t("&cspenti", "&cdisabled")),
                Lang.t("&7Click sull'alert: &f", "&7Alert click: &f") + clickLabel(plugin.getSettings().getAlertClick()),
                "",
                Lang.t("&7Formato, colori per gravita', click,", "&7Format, colors by severity, click,"),
                Lang.t("&7client all'ingresso, suggerimenti.", "&7client on join, suggestions."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new AlertsMenu(plugin, viewer, this).open());

        set(25, Items.of("OAK_SIGN", Lang.t("&bChat staff", "&bStaff chat"),
                Lang.t("&7Stato: ", "&7State: ") + (editor.getBoolean("staff-chat.enabled", true) ? Lang.t("&aaccesa", "&aenabled") : Lang.t("&cspenta", "&cdisabled")),
                "",
                Lang.t("&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pstaffchat") + " messaggio &7- scrivi allo staff",
                        "&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pstaffchat") + " message &7- write to staff"),
                Lang.t("&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pstaffchat") + " &7- tutto quello che scrivi va allo staff",
                        "&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pstaffchat") + " &7- everything you type goes to staff"),
                "&f" + editor.getString("staff-chat.prefix", "#") + Lang.t("messaggio &7- in chat, col prefisso", "message &7- in chat, with the prefix"),
                "",
                Lang.t("&eClick: impostazioni", "&eClick: settings")), click -> new SectionMenu(plugin, viewer, this, "staff-chat", dev.prisma.ac.gui.Lang.t("Chat staff", "Staff chat")).open());

        // --- row 3: protections ---
        boolean xray = editor.getBoolean("antiEsp.blocks.enabled", true);
        set(28, Items.of("DIAMOND_ORE", "&bAnti-xray",
                Lang.t("&7Stato: ", "&7State: ") + (xray ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")),
                "",
                Lang.t("&7Minerali finti nella roccia e niente", "&7Fake ores in the stone and no view"),
                Lang.t("&7vista sotto il deepslate.", "&7below the deepslate."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new AntiXrayMenu(plugin, viewer, this).open());

        boolean esp = editor.getBoolean("antiEsp.enabled", false);
        set(30, Items.of("ENDER_EYE", Lang.t("&bAnti-ESP (giocatori e mob)", "&bAnti-ESP (players and mobs)"),
                Lang.t("&7Stato: ", "&7State: ") + (esp ? Lang.t("&aacceso", "&aenabled") : Lang.t("&cspento", "&cdisabled")),
                "",
                Lang.t("&7Non manda al client chi e' dietro i", "&7Does not send the client who is behind"),
                Lang.t("&7muri: l'ESP non ha niente da disegnare.", "&7walls: ESP has nothing to draw."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new SectionMenu(plugin, viewer, this, "antiEsp", "Anti-ESP").open());

        boolean silent = editor.getBoolean("silent", false);
        set(32, Items.toggle(silent, Lang.t("Modalita' silenziosa", "Silent mode"), List.of(
                Lang.t("&7Accesa: i check non toccano il gioco.", "&7On: checks never touch the game."),
                Lang.t("&7Niente colpi annullati, niente setback,", "&7No cancelled hits, no setbacks,"),
                Lang.t("&7niente click annullati, niente prove sul", "&7no cancelled clicks, no totem"),
                Lang.t("&7totem. Alert e punizioni restano come", "&7tests. Alerts and punishments stay as"),
                Lang.t("&7li hai impostati (spegnile a parte).", "&7you set them (turn them off separately)."))), click -> {
            editor.set("silent", !silent);
            editor.saveAndApply();
            redraw();
        });

        boolean vanished = plugin.getVanish() != null && plugin.getVanish().isVanished(viewer);
        set(34, Items.of(vanished ? "ENDER_EYE" : "ENDER_PEARL", "&bVanish: " + (vanished ? Lang.t("&aattivo", "&aenabled") : Lang.t("&cspento", "&cdisabled")),
                Lang.t("&7Sparisci per i giocatori, anche", "&7Disappear for players, also"),
                Lang.t("&7dalla tab. Anche con &f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + "&7.",
                        "&7from the tab list. Also &f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + "&7."),
                "",
                "&eClick: " + (vanished ? Lang.t("torna visibile", "become visible") : Lang.t("entra in vanish", "vanish"))), click -> {
            if (plugin.getVanish() == null || !viewer.hasPermission("prisma.vanish")) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cServe prisma.vanish.", "&cRequires prisma.vanish.")));
                return;
            }
            plugin.getVanish().toggle(viewer);
            redraw();
        });

        // --- row 4: integrations and maintenance ---
        boolean discord = plugin.getStaff().getDiscord().isEnabled();
        set(37, Items.of("LIGHT_BLUE_DYE", "&bDiscord",
                Lang.t("&7Stato: ", "&7State: ") + (discord ? Lang.t("&aattivo", "&aenabled") : editor.getString("discord.webhook", "").isBlank()
                        ? Lang.t("&cmanca il webhook", "&cwebhook missing") : Lang.t("&cspento", "&cdisabled")),
                "",
                Lang.t("&7Alert, punizioni e chat staff su un", "&7Alerts, punishments and staff chat on a"),
                Lang.t("&7canale Discord privato.", "&7private Discord channel."),
                "",
                Lang.t("&eClick: apri", "&eClick: open")), click -> new DiscordMenu(plugin, viewer, this).open());

        boolean reset = editor.getBoolean("violation-reset.enabled", true);
        int minutes = (int) editor.getDouble("violation-reset.minutes", 8);
        set(39, Items.of("MILK_BUCKET", Lang.t("&bReset dei VL", "&bVL reset"),
                reset ? Lang.t("&7Chi non segnala per &f", "&7Who is not flagged for &f") + minutes + Lang.t(" minuti &7torna a 0.", " minutes &7goes back to 0.") : Lang.t("&cSpento: i VL calano piano.", "&cOff: VL go down slowly."),
                Lang.t("&a\u25B2 &fAlzando&7: i VL restano piu' a lungo.", "&a\u25B2 &fHigher&7: VL stay longer."),
                Lang.t("&c\u25BC &fAbbassando&7: si azzerano prima.", "&c\u25BC &fLower&7: they reset sooner."),
                "",
                Lang.t("&aSinistro: +1 minuto   &cDestro: -1", "&aLeft: +1 minute   &cRight: -1"),
                "&eShift+click: " + (reset ? Lang.t("spegni", "turn off") : Lang.t("accendi", "turn on"))), click -> {
            if (click.isShiftClick()) {
                editor.set("violation-reset.enabled", !reset);
            } else {
                editor.set("violation-reset.minutes", Math.max(1, minutes + (click.isRightClick() ? -1 : 1)));
            }
            editor.saveAndApply();
            redraw();
        });

        set(41, Items.of("ICE", "&bFreeze",
                Lang.t("&7Blocca un giocatore per un controllo:", "&7Freezes a player for a screenshare:"),
                Lang.t("&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pfreeze") + " <giocatore> &7(di nuovo per liberarlo)",
                        "&f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pfreeze") + " <player> &7(again to release)"),
                Lang.t("&7oppure dal menu &f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pban") + " <giocatore>&7.",
                        "&7or from the &f/" + dev.prisma.ac.staff.StaffCommandLabels.label("pban") + " <player> &7menu."),
                "",
                Lang.t("&eClick: impostazioni", "&eClick: settings")), click -> new SectionMenu(plugin, viewer, this, "freeze", "Freeze").open());

        dev.prisma.ac.staff.Banwave wave = plugin.getStaff().getBanwave();
        boolean waveOn = editor.getBoolean("banwave.enabled", false);
        List<String> waveLore = new ArrayList<>();
        waveLore.add(Lang.t("&7Stato: ", "&7State: ") + (waveOn ? Lang.t("&aaccesa", "&aenabled") : Lang.t("&cspenta &8(di fabbrica)", "&cdisabled &8(default)")));
        if (waveOn || wave.size() > 0) {
            waveLore.add(Lang.t("&7In coda: &f", "&7Queued: &f") + wave.size() + (waveOn ? Lang.t(" &7- ondata ", " &7- wave ") + wave.nextRunText() : ""));
        }
        waveLore.add("");
        waveLore.add(Lang.t("&7I ban automatici partono tutti", "&7Automatic bans all go out"));
        waveLore.add(Lang.t("&7insieme, a orario o a comando.", "&7together, on a schedule or on command."));
        waveLore.add("");
        waveLore.add(Lang.t("&eClick: apri", "&eClick: open"));
        set(43, Items.of("TNT", "&cBanwave", waveLore), click -> new BanwaveMenu(plugin, viewer, this).open());

        set(51, Items.of("CLOCK", Lang.t("&bRicarica dal disco", "&bReload from disk"),
                Lang.t("&7Rilegge config.yml, punizioni.yml,", "&7Reads config.yml, punizioni.yml,"),
                Lang.t("&7banwave.yml e il modello, se li hai", "&7banwave.yml and the model again, if you"),
                Lang.t("&7modificati a mano.", "&7edited them by hand."),
                "",
                Lang.t("&eClick: ricarica", "&eClick: reload")), click -> {
            plugin.getStaff().reloadAll();
            viewer.sendMessage(Text.color(Text.PREFIX + Lang.t("&aRicaricato.", "&aReloaded.")));
            redraw();
        });

        // 0.12: who changed what, and "annulla" (undo) for your own changes
        set(49, Items.of("KNOWLEDGE_BOOK", Lang.t("&bRegistro modifiche", "&bChange log"), historyLore(editor)), click -> {
            if (editor.lastEditOf(viewer.getUniqueId()) == null) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Non hai modifiche da annullare.", "&7You have no changes to undo.")));
                return;
            }
            if (!click.isShiftClick()) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Per annullare serve &eshift+click&7.", "&7Undoing needs &eshift+click&7.")));
                return;
            }
            int[] result = editor.undoLast(viewer);
            if (result == null) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&7Non hai modifiche da annullare.", "&7You have no changes to undo.")));
            } else {
                if (result[0] > 0) {
                    editor.saveAndApply();
                }
                viewer.sendMessage(Text.color(Text.PREFIX + (result[0] > 0 ? dev.prisma.ac.gui.Lang.t("&aAnnullata: ", "&aUndone: ") + result[0]
                        + (result[0] == 1 ? dev.prisma.ac.gui.Lang.t(" chiave rimessa", " key") : dev.prisma.ac.gui.Lang.t(" chiavi rimesse", " keys")) + dev.prisma.ac.gui.Lang.t(" com'erano.", " restored to the previous state.") : dev.prisma.ac.gui.Lang.t("&7Niente da rimettere.", "&7Nothing to restore."))
                        + (result[1] > 0 ? " &e" + result[1] + dev.prisma.ac.gui.Lang.t(" lasciate stare: cambiate ancora da allora.", " left alone: changed again since then.") : "")));
            }
            redraw();
        });

        // 0.12: check health (how many players each one flags) and false positives
        if (plugin.getTools() != null) {
            set(47, Items.of("SPYGLASS", Lang.t("&bStatistiche dei check", "&bCheck statistics"),
                    Lang.t("&7Per ogni check: flag all'ora e quanti", "&7For each check: flags per hour and how"),
                    Lang.t("&7giocatori diversi segnala su quanti", "&7many different players it flags out of"),
                    Lang.t("&7sono online. Se segnala il 20% del", "&7those online. If it flags 20% of the"),
                    Lang.t("&7server non sono tutti cheater: e' tarato", "&7server they are not all cheaters: it is"),
                    Lang.t("&7male. Con i falsi positivi segnati dallo", "&7badly tuned. With false positives marked"),
                    Lang.t("&7staff (&c[FP] &7sugli alert).", "&7by staff (&c[FP] &7on alerts)."),
                    "",
                    Lang.t("&f/prisma stats &7- &f/prisma logs <giocatore>", "&f/prisma stats &7- &f/prisma logs <player>"),
                    "",
                    Lang.t("&eClick: apri", "&eClick: open")), click -> new StatsMenu(plugin, viewer, this, 3_600_000L).open());
        }

        // 0.12: the look of the menus (gui.theme); "chiudi" (close) is placed by the frame at the bottom right
        boolean dark = dev.prisma.ac.gui.Theme.dark();
        set(45, Items.of(dark ? "BLACK_STAINED_GLASS" : "LIGHT_GRAY_STAINED_GLASS", Lang.t("&bAspetto dei menu", "&bMenu look"),
                Lang.t("&7Adesso: ", "&7Now: ") + (dark ? Lang.t("&fscuro", "&fdark") : Lang.t("&fclassico", "&fclassic")),
                "",
                Lang.t("&7Scuro: bordo nero, simboli, pallini", "&7Dark: black border, symbols, on/off"),
                Lang.t("&7acceso/spento. Classico: come prima.", "&7dots. Classic: as before."),
                "",
                "&eClick: " + (dark ? Lang.t("classico", "classic") : Lang.t("scuro", "dark"))), click -> {
            editor.set("gui.theme", dark ? "classico" : "scuro");
            editor.saveAndApply();
            open();
        });

        // 0.12.1: the menu language (gui.language): check and parameter explanations in Italian or English
        boolean english = Lang.english();
        set(46, Items.of(english ? "BLUE_BANNER" : "GREEN_BANNER", Lang.t("&bLingua dei menu", "&bMenu language"),
                Lang.t("&7Adesso: &fitaliano", "&7Now: &fEnglish"),
                "",
                Lang.t("&7Le spiegazioni di ogni check e di ogni", "&7The explanations of every check and"),
                Lang.t("&7parametro (cosa fa, cosa cambia alzandolo", "&7setting (what it does, what raising or"),
                Lang.t("&7o abbassandolo) e i menu dei check.", "&7lowering it changes) and the check menus."),
                Lang.t("&8Gli altri menu restano in italiano.", "&8The other menus are still in Italian."),
                "",
                "&eClick: " + (english ? "italiano" : "English")), click -> {
            editor.set("gui.language", english ? "it" : "en");
            editor.saveAndApply();
            open();
        });
        fillEmpty();
    }

    private List<String> historyLore(ConfigEditor editor) {
        List<String> lore = new ArrayList<>();
        List<ConfigEditor.Edit> edits = editor.getHistory();
        if (edits.isEmpty()) {
            lore.add(dev.prisma.ac.gui.Lang.t("&7Nessuna modifica dall'avvio.", "&7No changes since startup."));
        }
        java.time.format.DateTimeFormatter hm = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
        for (int i = 0; i < Math.min(8, edits.size()); i++) {
            ConfigEditor.Edit edit = edits.get(i);
            ConfigEditor.Change first = edit.changes().get(0);
            String when = java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(edit.at()),
                    java.time.ZoneId.systemDefault()).format(hm);
            lore.add("&8" + when + " &f" + edit.actor() + (edit.undo() ? dev.prisma.ac.gui.Lang.t(" &e(annulla)", " &e(undo)") : ""));
            lore.add("&8  " + describe(first) + (edit.changes().size() > 1
                    ? " &8+" + (edit.changes().size() - 1) + dev.prisma.ac.gui.Lang.t(" altre", " more") : ""));
        }
        lore.add("");
        lore.add(dev.prisma.ac.gui.Lang.t("&8Tutto in modifiche-config.log", "&8Full log in modifiche-config.log"));
        ConfigEditor.Edit mine = editor.lastEditOf(viewer.getUniqueId());
        if (mine != null) {
            lore.add("");
            lore.add(dev.prisma.ac.gui.Lang.t("&eShift+click: annulla la tua ultima", "&eShift+click: undo your last change"));
            lore.add("&8  " + describe(mine.changes().get(0)) + (mine.changes().size() > 1
                    ? " &8+" + (mine.changes().size() - 1) + dev.prisma.ac.gui.Lang.t(" altre", " more") : ""));
        }
        return lore;
    }

    /** "velocity.maxBuffer 4 -> 5", short enough for one lore line. */
    private static String describe(ConfigEditor.Change change) {
        String path = change.path().startsWith("checks.") ? change.path().substring(7) : change.path();
        if (path.length() > 28) {
            path = "..." + path.substring(path.length() - 25);
        }
        return "&7" + path + " &f" + cut(ConfigEditor.show(change.path(), change.before()))
                + " &8-> &f" + cut(ConfigEditor.show(change.path(), change.after()));
    }

    private static String cut(String text) {
        return text.length() > 14 ? text.substring(0, 12) + ".." : text;
    }

    static String clickLabel(String command) {
        if (command == null || command.isBlank()) {
            return dev.prisma.ac.gui.Lang.t("nessuna azione", "no action");
        }
        if (command.startsWith("/punish") || command.startsWith("/ban") || command.startsWith("/pban")) {
            return dev.prisma.ac.gui.Lang.t("menu punizioni", "punishment menu");
        }
        if (command.startsWith("/sus tp")) {
            return dev.prisma.ac.gui.Lang.t("teletrasporto in vanish", "teleport in vanish");
        }
        if (command.startsWith("/prisma info")) {
            return dev.prisma.ac.gui.Lang.t("info del giocatore", "player info");
        }
        if (command.startsWith("/tp")) {
            return dev.prisma.ac.gui.Lang.t("teletrasporto", "teleport");
        }
        return command;
    }
}
