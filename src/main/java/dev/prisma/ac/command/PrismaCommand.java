package dev.prisma.ac.command;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class PrismaCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS =
            Arrays.asList("alerts", "debug", "info", "record", "reload", "settings", "test", "sus",
                    "logs", "stats", "fp", "confirm", "tuning", "exempt", "replay", "modcheck", "esp",
                    "watch", "unwatch", "watchlist", "alts", "physics", "channels", "staff", "audit",
                    "target");

    /**
     * 0.12.1: the subcommands have English names; the Italian ones (and a few synonyms) keep working, so old chat
     * buttons and habits do not break. Everything after the dispatch sees the English name.
     */
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("fisica", "physics"),
            Map.entry("canali", "channels"),
            Map.entry("vero", "confirm"),
            Map.entry("giusto", "confirm"),
            Map.entry("taratura", "tuning"),
            Map.entry("precisione", "tuning"),
            Map.entry("falso", "fp"),
            Map.entry("storico", "logs"),
            Map.entry("log", "logs"),
            Map.entry("statistiche", "stats"),
            Map.entry("esenta", "exempt"),
            Map.entry("registro", "audit"),
            Map.entry("bersaglio", "target"),
            Map.entry("impostazioni", "settings"),
            Map.entry("gui", "settings"),
            Map.entry("menu", "settings"));

    /** The Italian name shown (help, tab completion) when the plugin speaks Italian. */
    private static final Map<String, String> ITALIAN_NAMES = Map.of(
            "physics", "fisica",
            "channels", "canali",
            "confirm", "vero",
            "tuning", "taratura",
            "audit", "registro",
            "target", "bersaglio");

    /** The English name of a subcommand typed with any of its names. */
    static String canonical(String typed) {
        String sub = typed.toLowerCase(Locale.ROOT);
        return ALIASES.getOrDefault(sub, sub);
    }

    /** The name of an (English) subcommand in the plugin's language. */
    static String shown(String sub) {
        return dev.prisma.ac.gui.Lang.t(ITALIAN_NAMES.getOrDefault(sub, sub), sub);
    }

    private final PrismaPlugin plugin;
    /** 0.12: logs, stats, fp, exempt, replay, alerts mute/focus. */
    private final ToolsCommand tools;

    public PrismaCommand(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.tools = new ToolsCommand(plugin);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("prisma.admin")) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
            return true;
        }

        if (args.length == 0) {
            send(sender, "&8&m--------------------");
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma alerts &8- &7attiva o disattiva gli alert", "&b/prisma alerts &8- &7turn alerts on or off"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma debug <player> &8- &7osserva i buffer in tempo reale", "&b/prisma debug <player> &8- &7watch the buffers in real time"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma info <player> &8- &7sensibilita', VL, stato", "&b/prisma info <player> &8- &7sensitivity, VL, status"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma reload &8- &7ricarica la config", "&b/prisma reload &8- &7reload the config"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma watch <player> [motivo] &8- &7sorvegliato: avviso all'ingresso, registrazione, bot di prova", "&b/prisma watch <player> [reason] &8- &7watched player: notice on join, recording, test bot"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma unwatch <player> &8| &b/prisma watchlist &8- &7toglie, elenca", "&b/prisma unwatch <player> &8| &b/prisma watchlist &8- &7remove, list"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma alts <player> &8- &7account visti dallo stesso indirizzo (bannati in rosso)", "&b/prisma alts <player> &8- &7accounts seen from the same address (banned in red)"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma fisica <player> &8- &7il motore esatto: tick giudicati, scarti, perche' non giudica", "&b/prisma physics <player> &8- &7the exact engine: judged ticks, offsets, why it doesn't judge"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma settings &8- &7tutte le impostazioni in un menu", "&b/prisma settings &8- &7all the settings in one menu"));
            if (dev.prisma.ac.staff.StaffAppointments.mayAppoint(sender)) {
                send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma staff add|remove|list &8- &7nomina staff chi non e' op (solo op e console)", "&b/prisma staff add|remove|list &8- &7appoint staff who are not op (ops and console only)"));
            }
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma test <player> <autototem|knockback|bot|lure> &8- &7prova attiva (lure: esca invisibile per aimbot e aim assist)", "&b/prisma test <player> <autototem|knockback|bot|lure> &8- &7active test (lure: invisible decoy for aimbots and aim assists)"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma bersaglio [lento|normale|veloce] [secondi] | stop &8- &7zombie che fa strafe attorno a te: prova la mira senza un secondo giocatore", "&b/prisma target [slow|normal|fast] [seconds] | stop &8- &7zombie strafing around you: try the aim without a second player"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/bot check <player> &8- &7bot invisibile sopra la nuca: solo un killaura lo colpisce", "&b/bot check <player> &8- &7invisible bot above the player's head: only a killaura hits it"));
            send(sender, "&b/" + dev.prisma.ac.staff.StaffCommandLabels.label("pban") + dev.prisma.ac.gui.Lang.t(" <player> &8- &7menu ban (suggeriti o inventato) &8| &b/", " <player> &8- &7ban menu (suggested or custom) &8| &b/")
                    + dev.prisma.ac.staff.StaffCommandLabels.label("punban") + " &8| &b/" + dev.prisma.ac.staff.StaffCommandLabels.label("pkick"));
            send(sender, "&b/" + dev.prisma.ac.staff.StaffCommandLabels.label("pstaffchat") + dev.prisma.ac.gui.Lang.t(" &8- &7chat staff &8| &b/", " &8- &7staff chat &8| &b/") + dev.prisma.ac.staff.StaffCommandLabels.label("pfreeze")
                    + dev.prisma.ac.gui.Lang.t(" <player> &8- &7blocca per un controllo", " <player> &8- &7freeze for an inspection"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/banwave &8- &7coda dei ban che partono tutti insieme (se accesa)", "&b/banwave &8- &7queue of bans that go out all at once (if enabled)"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma sus &8- &7la sus list (anche &f/sus&7)", "&b/prisma sus &8- &7the sus list (also &f/sus&7)"));
            send(sender, "&b/" + dev.prisma.ac.staff.StaffCommandLabels.label("pvanish") + dev.prisma.ac.gui.Lang.t(" &8- &7sparisci per i giocatori, anche dalla tab", " &8- &7disappear for players, tab list included"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma logs <player> [check] &8- &7storico dei flag, anche offline", "&b/prisma logs <player> [check] &8- &7flag history, offline players too"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma stats &8- &7quanti giocatori segnala ogni check (taratura)", "&b/prisma stats &8- &7how many players each check flags (tuning)"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma taratura [check] &8- &7precisione dai voti [V]/[F] sugli alert e soglie da alzare", "&b/prisma tuning [check] &8- &7precision from the [V]/[F] votes on alerts and thresholds to raise"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma vero|fp <player> <check> &8- &7l'avviso era giusto / un falso positivo", "&b/prisma confirm|fp <player> <check> &8- &7the alert was right / a false positive"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma alerts mute|focus <player> &8- &7silenzia o segui un giocatore", "&b/prisma alerts mute|focus <player> &8- &7mute or follow a player"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma exempt <player> <check|*> <s> &8- &7esenzione a tempo", "&b/prisma exempt <player> <check|*> <s> &8- &7timed exemption"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma registro [staff|giocatore|azione] &8- &7chi dello staff ha fatto cosa", "&b/prisma audit [staff|player|action] &8- &7who in the staff did what"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma replay <player> &8- &7salva gli ultimi secondi come prova", "&b/prisma replay <player> &8- &7save the last seconds as evidence"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma modcheck <player> &8- &7rifa' subito il controllo del client (cartello)", "&b/prisma modcheck <player> &8- &7rerun the client check (sign) right now"));
            send(sender, dev.prisma.ac.gui.Lang.t("&b/prisma canali [player|azzera] &8- &7brand e canali dei client: statistiche o dettaglio", "&b/prisma channels [player|reset] &8- &7client brands and channels: statistics or details"));
            send(sender, "&8&m--------------------");
            return true;
        }

        String sub = canonical(args[0]);
        args[0] = sub; // 0.12.1: the handlers below see the English name (Bukkit's array is ours)
        if (tools.handle(sub, sender, args)) {
            return true;
        }

        switch (sub) {
            case "alerts": {
                if (tools.alerts(sender, args)) {
                    return true; // mute, unmute, focus, filters
                }
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                Player player = (Player) sender;
                if (plugin.getAlertViewers().remove(player.getUniqueId())) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Alert &cdisattivati&7.", "&7Alerts &cdisabled&7."));
                } else {
                    plugin.getAlertViewers().add(player.getUniqueId());
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Alert &aattivati&7.", "&7Alerts &aenabled&7."));
                }
                return true;
            }

            case "debug": {
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                Player player = (Player) sender;
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma debug <giocatore>", "&cUsage: /prisma debug <player>"));
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                if (data.getDebugViewers().remove(player.getUniqueId())) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Debug su &f", "&7Debug on &f") + data.getName() + dev.prisma.ac.gui.Lang.t(" &cdisattivato&7.", " &cdisabled&7."));
                } else {
                    data.getDebugViewers().add(player.getUniqueId());
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Debug su &f", "&7Debug on &f") + data.getName() + dev.prisma.ac.gui.Lang.t(" &aattivato&7.", " &aenabled&7."));
                }
                return true;
            }

            case "modcheck": {
                // 0.12: the client check again, right now (for testing)
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma modcheck <giocatore>", "&cUsage: /prisma modcheck <player>"));
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null || plugin.getModCheck() == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                plugin.getModCheck().recheck(data.getUuid());
                send(sender, dev.prisma.ac.gui.Lang.t("&7Controllo client di &f", "&7Client check of &f") + data.getName()
                        + dev.prisma.ac.gui.Lang.t(" &7rimesso in coda: esito con &f/prisma info ", " &7queued again: result with &f/prisma info ") + data.getName());
                return true;
            }

            case "watch": {
                // 0.12.1: watchlist
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma watch <giocatore> [motivo]", "&cUsage: /prisma watch <player> [reason]"));
                    return true;
                }
                String reason = args.length > 2 ? String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)) : "";
                String error = plugin.getStaff().getWatchlist().add(args[1], sender.getName(), reason);
                if (error != null) {
                    send(sender, "&c" + error);
                } else {
                    dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.WATCH, args[1], reason);
                    send(sender, "&6[S] &f" + args[1] + dev.prisma.ac.gui.Lang.t(" &7e' sorvegliato", " &7is now watched") + (reason.isEmpty() ? "" : " &8(" + reason + ")")
                            + dev.prisma.ac.gui.Lang.t("&7: avviso quando entra, registrazione, bot di prova mentre combatte.", "&7: notice when they join, recording, test bot while they fight."));
                }
                return true;
            }
            case "unwatch": {
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma unwatch <giocatore>", "&cUsage: /prisma unwatch <player>"));
                    return true;
                }
                dev.prisma.ac.staff.Watchlist.Entry removed = plugin.getStaff().getWatchlist().remove(args[1]);
                if (removed != null) {
                    dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.UNWATCH, removed.name(), "");
                }
                send(sender, removed == null ? "&c" + args[1] + dev.prisma.ac.gui.Lang.t(" non era sorvegliato.", " was not watched.")
                        : "&7" + removed.name() + dev.prisma.ac.gui.Lang.t(" non e' piu' sorvegliato.", " is no longer watched."));
                return true;
            }
            case "alts": {
                // 0.12.1: accounts from the same address (fingerprints, never plaintext addresses)
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma alts <giocatore> | /prisma alts forget <giocatore>", "&cUsage: /prisma alts <player> | /prisma alts forget <player>"));
                    return true;
                }
                if (args[1].equalsIgnoreCase("forget") && args.length >= 3) {
                    int removed = plugin.getStaff().getAlts().forget(args[2]);
                    if (removed >= 0) {
                        dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.ALTS_FORGET, args[2],
                                removed + dev.prisma.ac.gui.Lang.t(" impronte", " fingerprints"));
                    }
                    send(sender, removed < 0 ? "&c" + args[2] + dev.prisma.ac.gui.Lang.t(" non e' mai stato visto.", " has never been seen.")
                            : dev.prisma.ac.gui.Lang.t("&7Cancellate le voci di &f", "&7Deleted the entries of &f") + args[2] + " &7(" + removed + dev.prisma.ac.gui.Lang.t(" impronte).", " fingerprints)."));
                    return true;
                }
                java.util.List<String> lines = plugin.getStaff().getAlts().lines(args[1]);
                if (lines == null) {
                    send(sender, "&c" + args[1] + dev.prisma.ac.gui.Lang.t(" non e' mai stato visto (o e' piu' vecchio della conservazione).", " has never been seen (or is older than the retention period)."));
                    return true;
                }
                send(sender, dev.prisma.ac.gui.Lang.t("&7Account visti dallo stesso indirizzo di &f", "&7Accounts seen from the same address as &f") + args[1] + "&7: &f" + lines.size()
                        + dev.prisma.ac.gui.Lang.t(" &8(stesso indirizzo non vuol dire stessa persona)", " &8(same address does not mean same person)"));
                for (String line : lines) {
                    send(sender, line);
                }
                return true;
            }
            case "watchlist": {
                java.util.List<String> lines = plugin.getStaff().getWatchlist().lines();
                send(sender, dev.prisma.ac.gui.Lang.t("&6Sorvegliati &8(", "&6Watched &8(") + lines.size() + ")" + (plugin.getStaff().getWatchlist().isEnabled()
                        ? "" : dev.prisma.ac.gui.Lang.t(" &c- spenti nel config (watchlist.enabled)", " &c- disabled in the config (watchlist.enabled)")));
                for (String line : lines) {
                    send(sender, line);
                }
                if (lines.isEmpty()) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Nessuno. Aggiungi con &f/prisma watch <player> [motivo]", "&7None. Add one with &f/prisma watch <player> [reason]"));
                }
                return true;
            }
            case "esp": {
                // 0.12: what the anti-ESP decides for the entities near a player
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma esp <giocatore>", "&cUsage: /prisma esp <player>"));
                    return true;
                }
                Player viewer = plugin.getServer().getPlayerExact(args[1]);
                if (viewer == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                if (plugin.getVisibility() == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cAnti-ESP non avviato.", "&cAnti-ESP not started."));
                    return true;
                }
                for (String line : plugin.getVisibility().diagnose(viewer, 14)) {
                    send(sender, line);
                }
                return true;
            }
            case "physics": {
                // 0.12.1: the exact engine's statistics, to tune it on real players
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.log.ToolText.physicsUsage());
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                for (String line : dev.prisma.ac.log.ToolText.physics(data)) {
                    send(sender, line);
                }
                return true;
            }
            case "target": {
                // a real zombie strafing around the caller, to try the aim alone
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                if (plugin.getStrafeTargets() == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cNon disponibile.", "&cNot available."));
                    return true;
                }
                plugin.getStrafeTargets().handle((Player) sender, args);
                return true;
            }
            case "channels": {
                // 0.12.1: client brands and channels (observe before deciding)
                dev.prisma.ac.client.ClientChannelService channels =
                        plugin.getStaff() == null ? null : plugin.getStaff().getChannels();
                if (channels == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cNon disponibile.", "&cNot available."));
                    return true;
                }
                send(sender, "&8&m--------------------");
                if (args.length < 2) {
                    for (String line : channels.statsLines()) {
                        send(sender, line);
                    }
                    return true;
                }
                if (args[1].equalsIgnoreCase("reset") || args[1].equalsIgnoreCase("azzera")) {
                    channels.resetStats();
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Statistiche di brand e canali azzerate (channels.log resta).", "&7Brand and channel statistics reset (channels.log is kept)."));
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                send(sender, dev.prisma.ac.gui.Lang.t("&7Brand e canali di &f", "&7Brand and channels of &f") + data.getName());
                for (String line : channels.playerLines(data.getUuid())) {
                    send(sender, line);
                }
                return true;
            }
            case "info": {
                if (args.length < 2) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma info <giocatore>", "&cUsage: /prisma info <player>"));
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                send(sender, "&8&m--------------------");
                send(sender, dev.prisma.ac.gui.Lang.t("&7Giocatore: &f", "&7Player: &f") + data.getName());
                if (data.getSensitivity().isLocked()) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sensibilita': &a", "&7Sensitivity: &a") + (int) Math.round(data.getSensitivity().getPercent()) + "%"
                            + dev.prisma.ac.gui.Lang.t(" &8(quanto ", " &8(quantum ") + MathUtil.round(data.getSensitivity().getQuantum(), 6) + dev.prisma.ac.gui.Lang.t(" gradi/scatto)", " degrees/step)"));
                } else if (data.getSensitivity().isUnquantized()) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sensibilita': &einput non quantizzato", "&7Sensitivity: &enon-quantized input"));
                    send(sender, dev.prisma.ac.gui.Lang.t("  &8trackpad, controller o raw input disattivato", "  &8trackpad, controller or raw input disabled"));
                    send(sender, dev.prisma.ac.gui.Lang.t("  &8il check quantization e' spento per lui", "  &8the quantization check is off for them"));
                } else {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sensibilita': &7in apprendimento &8(", "&7Sensitivity: &7learning &8(")
                            + data.getSensitivity().getSamples() + dev.prisma.ac.gui.Lang.t(" campioni)", " samples)"));
                }
                if (plugin.getModCheck() != null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Controllo client: &f", "&7Client check: &f") + plugin.getModCheck().describe(data.getUuid()));
                }
                // 0.12.1: brand, channels and the rules' verdict (detail: /prisma canali <player>)
                if (plugin.getStaff() != null) {
                    for (String line : plugin.getStaff().getChannels().infoLines(data.getUuid())) {
                        send(sender, line);
                    }
                }
                send(sender, dev.prisma.ac.gui.Lang.t("&7Telecamera cinematica: &f", "&7Cinematic camera: &f") + data.getCinematic().describe());
                send(sender, dev.prisma.ac.gui.Lang.t("&7In combattimento: &f", "&7In combat: &f") + data.isInCombat(3000L));
                // 0.12.1: whether hits reach the checks at all (26.x clients send them in their own packet)
                long hits = data.getHitsSeen();
                send(sender, dev.prisma.ac.gui.Lang.t("&7Colpi visti: &f", "&7Hits seen: &f") + hits + (hits == 0L ? ""
                        : dev.prisma.ac.gui.Lang.t(" &8(l'ultimo ", " &8(the last one ")
                        + (dev.prisma.ac.util.Clock.millis() - data.getLastAttack()) / 1000L
                        + dev.prisma.ac.gui.Lang.t(" s fa)", " s ago)")));
                String watched = plugin.getStaff().getWatchlist().describe(data.getUuid());
                if (watched != null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sorvegliato: ", "&7Watched: ") + watched);
                }
                // 0.12.1: player reports
                String reported = plugin.getStaff().getReports().describe(data.getUuid());
                if (reported != null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Segnalazioni: ", "&7Reports: ") + reported);
                }
                String alts = plugin.getStaff().getAlts().describe(data.getUuid());
                if (alts != null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Account dallo stesso indirizzo: ", "&7Accounts from the same address: ") + alts + " &8(/prisma alts " + data.getName() + ")");
                }
                send(sender, dev.prisma.ac.gui.Lang.t("&7Bersaglio noto: &f", "&7Known target: &f") + data.hasTarget());
                send(sender, "&7Ping: &f" + data.getTransactionPing() + "ms");
                // 0.12.1: the real network ping (TCP, from the operating system) and how much the client adds to it
                double tcp = data.getFakeLagCheck().getLastTcpMs();
                double extra = data.getFakeLagCheck().getLastExcessMs();
                send(sender, dev.prisma.ac.gui.Lang.t("&7Ping di rete (TCP): ", "&7Network ping (TCP): ") + (tcp > 0.0 ? "&f" + Math.round(tcp) + "ms"
                        + (Double.isNaN(extra) ? "" : dev.prisma.ac.gui.Lang.t(" &8(il client aggiunge ", " &8(the client adds ") + Math.round(extra) + "ms)")
                        : dev.prisma.ac.gui.Lang.t("&8non misurabile (Windows, proxy o Bedrock)", "&8not measurable (Windows, proxy or Bedrock)")));
                // 0.12: exemptions (API, /prisma exempt) and zones without checks
                send(sender, dev.prisma.ac.gui.Lang.t("&7Check fermati: ", "&7Checks paused: ") + ToolsCommand.describeGate(data, dev.prisma.ac.util.Clock.millis()));
                send(sender, "&7Keepalive: " + ToolsCommand.describePing(data));
                send(sender, dev.prisma.ac.gui.Lang.t("&7VL totale: &f", "&7Total VL: &f") + MathUtil.round(data.getTotalVl(), 1));
                if (plugin.getSuspicion() != null) {
                    double score = plugin.getSuspicion().scoreOf(data.getUuid());
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Sospetto (sus list): ", "&7Suspicion (sus list): ") + plugin.getSuspicion().color(score)
                            + dev.prisma.ac.sus.SuspicionService.round(score)
                            + " &8(" + plugin.getSuspicion().level(score) + ")");
                }
                int[] trigger = data.getTriggerBotCheck().getSample();
                send(sender, dev.prisma.ac.gui.Lang.t("&7Triggerbot, campione in corso: &f", "&7Triggerbot, current sample: &f") + trigger[0] + dev.prisma.ac.gui.Lang.t(" &7istantanei, &f", " &7instant, &f")
                        + trigger[1] + dev.prisma.ac.gui.Lang.t(" &7in ritardo, &f", " &7delayed, &f") + trigger[2] + dev.prisma.ac.gui.Lang.t(" &7ignorati, &f", " &7ignored, &f")
                        + trigger[3] + dev.prisma.ac.gui.Lang.t(" &7swing vicini", " &7close swings"));
                int[] back = data.getBacktrackCheck().getStats();
                double idleMs = data.getBacktrackCheck().getIdleMedian();
                send(sender, "&7Backtrack: &f" + back[0] + dev.prisma.ac.gui.Lang.t(" &7colpi puliti, &f", " &7clean hits, &f") + back[1]
                        + dev.prisma.ac.gui.Lang.t(" &7su posizioni vecchie; combo trattenute &f", " &7on old positions; combos held back &f") + back[2] + "/" + back[3]
                        + dev.prisma.ac.gui.Lang.t("&7; ritardo a riposo &f", "&7; idle delay &f")
                        + (idleMs < 0 ? "?" : Math.round(idleMs) + " ms"));
                // v9.3: version, knockback, keepsprint, mace, reach B
                int protocol = data.getClientProtocol();
                send(sender, "&7Client: &f" + (protocol < 0 ? "?" : dev.prisma.ac.gui.Lang.t("protocollo ", "protocol ") + protocol)
                        + (data.isModernClient() ? dev.prisma.ac.gui.Lang.t(" &8(1.21.2+: fine del tick e tasti)", " &8(1.21.2+: tick end and keys)")
                        : data.isLegacyCombatClient() ? " &e(1.8 via ViaVersion)" : dev.prisma.ac.gui.Lang.t(" &e(vecchio, via ViaVersion)", " &e(old, via ViaVersion)")));
                int[] vel = data.getVelocityCheck().getStats();
                int[] kbWin = data.getBacktrackCheck().getKnockbackWindowStats();
                send(sender, "&7Knockback: &f" + vel[1] + "/" + vel[0] + dev.prisma.ac.gui.Lang.t(" &7non presi (A), frenate &f", " &7not taken (A), reduced &f")
                        + vel[3] + "/" + vel[2] + dev.prisma.ac.gui.Lang.t(" &7tick (B), trattenute &f", " &7ticks (B), held back &f") + kbWin[1] + "/" + kbWin[0]
                        + dev.prisma.ac.gui.Lang.t(" &7(C), salti nel tick esatto &f", " &7(C), jumps on the exact tick &f") + vel[5] + "/" + vel[4] + " &7(D)");
                // v9.4: explosions, advantage and forced pushes
                send(sender, dev.prisma.ac.gui.Lang.t("&7Esplosioni: &f", "&7Explosions: &f") + vel[7] + "/" + vel[6] + dev.prisma.ac.gui.Lang.t(" &7non prese (E); spinte forzate: &f", " &7not taken (E); forced pushes: &f")
                        + vel[8] + dev.prisma.ac.gui.Lang.t(" &7(chieste ", " &7(requested ") + vel[9] + dev.prisma.ac.gui.Lang.t("), vantaggio &f", "), advantage &f")
                        + MathUtil.round(data.getVelocityCheck().getAdvantage(), 2));
                int[] ks = data.getKeepSprintCheck().getStats();
                int[] mace = data.getMaceCheck().getStats();
                int[] reachB = data.getReachCheck().getStatsB();
                send(sender, "&7Keepsprint: &f" + ks[1] + "/" + ks[0] + dev.prisma.ac.gui.Lang.t(" &7colpi senza rallentare; mazza: &f", " &7hits without slowing down; mace: &f")
                        + mace[1] + "/" + mace[0] + dev.prisma.ac.gui.Lang.t(" &7colpi con caduta finta; reach B: &f", " &7hits with a fake fall; reach B: &f") + reachB[1] + "/"
                        + reachB[0] + dev.prisma.ac.gui.Lang.t(" &7colpi oltre la portata", " &7hits beyond reach"));
                send(sender, dev.prisma.ac.gui.Lang.t("&7VL punizioni: &f", "&7Punishment VL: &f") + MathUtil.round(data.getPunishVl(), 1)
                        + (plugin.getPunishments().isDryRun() ? dev.prisma.ac.gui.Lang.t(" &8(prova a vuoto)", " &8(dry run)") : ""));
                if (data.areAttacksBlocked()) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Colpi annullati: &cSI &8(", "&7Hits cancelled: &cYES &8(") + data.getAttackBlockRemaining() + "ms)");
                }
                // 0.12.1: the post-flag corrections (mitigation)
                dev.prisma.ac.mitigation.PlayerMitigation m = data.getMitigation();
                double[] safe = m.getSafe();
                send(sender, dev.prisma.ac.gui.Lang.t("&7Correzioni: &f", "&7Corrections: &f") + m.getSetbacks() + dev.prisma.ac.gui.Lang.t(" &7riportato indietro, &f", " &7setbacks, &f") + m.getBlocksCancelled()
                        + dev.prisma.ac.gui.Lang.t(" &7blocchi annullati, &f", " &7blocks cancelled, &f") + m.getInstant() + dev.prisma.ac.gui.Lang.t(" &7spostamenti impossibili; posizione sicura: ", " &7impossible moves; safe position: ") + (safe == null ? dev.prisma.ac.gui.Lang.t("&8nessuna", "&8none")
                        : "&f" + MathUtil.round(safe[0], 1) + " " + MathUtil.round(safe[1], 1) + " "
                        + MathUtil.round(safe[2], 1) + " &8(" + Math.max(0L,
                        (dev.prisma.ac.util.Clock.millis() - m.getSafeAt()) / 1000L) + dev.prisma.ac.gui.Lang.t(" s fa)", " s ago)")));
                for (Check check : data.getChecks()) {
                    send(sender, "  &8- &b" + check.getName()
                            + " &7buffer &f" + MathUtil.round(check.getBuffer(), 2)
                            + " &7flag &f" + (int) check.getViolations());
                }
                send(sender, "&8&m--------------------");
                return true;
            }

            case "record": {
                if (args.length < 3) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma record <giocatore> <legit|cheat|off>", "&cUsage: /prisma record <player> <legit|cheat|off>"));
                    return true;
                }
                PlayerData data = findData(args[1]);
                if (data == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                if (args[2].equalsIgnoreCase("off")) {
                    plugin.getStaff().getWatchlist().forgetRecording(data.getUuid());
                    java.io.File file = plugin.getRecorder().stop(data.getUuid());
                    if (file == null) {
                        send(sender, dev.prisma.ac.gui.Lang.t("&cNon stava registrando.", "&cNo recording was running."));
                    } else {
                        dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.RECORD_STOP, data.getName(), file.getName());
                        send(sender, dev.prisma.ac.gui.Lang.t("&aTraccia salvata: &f", "&aTrace saved: &f") + file.getName());
                    }
                    return true;
                }
                if (plugin.getRecorder().isRecording(data.getUuid())) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSta gia' registrando. Fermala con &f/prisma record ", "&cAlready recording. Stop it with &f/prisma record ")
                            + data.getName() + " off");
                    return true;
                }
                java.io.File file = plugin.getRecorder().start(data, args[2]);
                // the file has an anonymous id instead of the name; the staff log (server only) keeps
                // which player the file belongs to, also when the recording is never stopped with off
                dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.RECORD, data.getName(), file.getName());
                send(sender, dev.prisma.ac.gui.Lang.t("&aRegistrazione di &f", "&aRecording of &f") + data.getName()
                        + dev.prisma.ac.gui.Lang.t(" &aavviata: &f", " &astarted: &f") + file.getName());
                send(sender, dev.prisma.ac.gui.Lang.t("&7Falla giocare almeno 20-30 minuti, poi ferma con &foff&7.", "&7Let them play for at least 20-30 minutes, then stop with &foff&7."));
                return true;
            }

            case "staff": {
                plugin.getAppointments().command(sender, args);
                return true;
            }

            case "settings":
            case "gui":
            case "menu":
            case "impostazioni": {
                if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
                    return true;
                }
                new dev.prisma.ac.gui.menu.MainMenu(plugin, (Player) sender).open();
                return true;
            }

            case "test": {
                if (args.length < 3) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma test <giocatore> <autototem|knockback|bot>", "&cUsage: /prisma test <player> <autototem|knockback|bot>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                String error = plugin.getStaff().getTests().start(args[2], target,
                        sender instanceof Player ? ((Player) sender).getUniqueId() : null, false);
                if (error != null) {
                    send(sender, "&c" + error);
                } else if (!(sender instanceof Player)) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&7Prova avviata: il risultato arriva nel log e allo staff con gli alert.", "&7Test started: the result goes to the log and to staff with the alerts."));
                }
                return true;
            }

            case "reload": {
                if (plugin.getStaff() != null) {
                    // 0.12: pending GUI changes go to disk before re-reading it
                    plugin.getStaff().getEditor().flushSave();
                }
                plugin.reloadConfig();
                dev.prisma.ac.compat.BukkitPlatform.loadSettings(plugin.getSettings(), plugin.getConfig());
                plugin.getModel().load(new java.io.File(plugin.getDataFolder(), "model.yml"), plugin.getLogger());
                plugin.getPunishments().load(plugin.getConfig());
                // Everything is shown again before reloading: if the anti-ESP gets
                // turned off by the config, nobody must stay invisible.
                plugin.getVisibility().showAll();
                plugin.getVisibility().load(plugin.getConfig());
                plugin.getAntiXray().load(plugin.getConfig());
                plugin.getFakeStats().load(new dev.prisma.ac.compat.BukkitConfigView(plugin.getConfig()));
                if (plugin.getStaff() != null) {
                    plugin.getStaff().reload();
                }
                plugin.getVanish().load(plugin.getConfig());
                plugin.getSuspicion().load(plugin.getConfig());
                plugin.getModCheck().load(plugin.getConfig());
                dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.RELOAD, "-", "");
                send(sender, dev.prisma.ac.gui.Lang.t("&aConfig, punizioni e modello ricaricati.", "&aConfig, punishments and model reloaded."));
                return true;
            }

            case "sus": {
                if (!sender.hasPermission("prisma.sus")) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cNon hai il permesso.", "&cYou don't have permission."));
                    return true;
                }
                if (sender instanceof Player) {
                    dev.prisma.ac.sus.SusMenu.open(plugin, (Player) sender);
                } else {
                    plugin.getSusCommand().printList(sender);
                }
                return true;
            }

            default:
                send(sender, dev.prisma.ac.gui.Lang.t("&cSottocomando sconosciuto.", "&cUnknown subcommand."));
                return true;
        }
    }

    private PlayerData findData(String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            return null;
        }
        return plugin.getDataManager().get(target.getUniqueId());
    }

    private void send(CommandSender sender, String message) {
        sender.sendMessage(ChatColor.translateAlternateColorCodes('&', message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("prisma.admin")) {
            return new ArrayList<>();
        }
        if (args.length == 1) {
            String typed = args[0].toLowerCase(Locale.ROOT);
            List<String> result = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                String name = shown(sub);
                if (name.startsWith(typed)) {
                    result.add(name);
                } else if (sub.startsWith(typed)) {
                    result.add(sub);
                }
            }
            return result;
        }
        String first = canonical(args[0]);
        args[0] = first;
        if (ToolsCommand.SUBCOMMANDS.contains(first) || (first.equals("alerts") && args.length >= 2)) {
            return tools.tab(args);
        }
        if (first.equals("staff")) {
            return dev.prisma.ac.staff.StaffAppointments.mayAppoint(sender) ? plugin.getAppointments().tab(args)
                    : new ArrayList<>();
        }
        if (first.equals("target") && plugin.getStrafeTargets() != null) {
            return plugin.getStrafeTargets().tab(args);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("record")) {
            return new ArrayList<>(Arrays.asList("legit", "cheat", "off"));
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("test")) {
            return new ArrayList<>(dev.prisma.ac.staff.test.ActiveTests.TYPES);
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("debug")
                || args[0].equalsIgnoreCase("info")
                || args[0].equalsIgnoreCase("esp")
                || args[0].equalsIgnoreCase("watch")
                || args[0].equalsIgnoreCase("alts")
                || args[0].equalsIgnoreCase("physics")
                || args[0].equalsIgnoreCase("channels")
                || args[0].equalsIgnoreCase("unwatch")
                || args[0].equalsIgnoreCase("modcheck")
                || args[0].equalsIgnoreCase("record")
                || args[0].equalsIgnoreCase("test"))) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    names.add(player.getName());
                }
            }
            return names;
        }
        return new ArrayList<>();
    }
}
