package dev.prisma.ac.command;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.log.FlagLog;
import dev.prisma.ac.log.FlagStats;
import dev.prisma.ac.log.ToolText;
import dev.prisma.ac.staff.AlertFilters;
import dev.prisma.ac.staff.StaffTools;
import dev.prisma.ac.staff.Text;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The /prisma subcommands added in 0.12:
 * <pre>
 *   /prisma logs &lt;player&gt; [check|category] [page]       flag history, even offline
 *   /prisma stats [1h|6h|24h]                           check health
 *   /prisma fp &lt;player&gt; &lt;check&gt;                         marks a false positive ([F])
 *   /prisma confirm &lt;player&gt; &lt;check&gt;                    0.12.1: the alert was right ([V]) (also: vero)
 *   /prisma tuning [check] | apply ...                   0.12.1: precision and threshold advice (also: taratura)
 *   /prisma exempt &lt;player&gt; &lt;check|category|*&gt; &lt;seconds&gt; | off
 *   /prisma replay &lt;player&gt; | list &lt;player&gt;             saves or lists the evidence
 *   /prisma alerts mute|unmute|focus ...                mutes or follows a player
 * </pre>
 */
public final class ToolsCommand {

    /** English names: PrismaCommand turns the Italian ones (vero, taratura...) into these before calling handle. */
    public static final List<String> SUBCOMMANDS = Arrays.asList("logs", "stats", "fp", "confirm", "tuning", "exempt",
            "replay", "audit");
    private static final int PAGE = 10;

    private final PrismaPlugin plugin;

    public ToolsCommand(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    /** true if {@code sub} is one of this class's commands (and it handled it). */
    public boolean handle(String sub, CommandSender sender, String[] args) {
        StaffTools tools = plugin.getTools();
        if (tools == null) {
            return false;
        }
        switch (sub) {
            case "logs":
            case "log":
            case "storico":
                logs(sender, args, tools);
                return true;
            case "stats":
            case "statistiche":
                stats(sender, args, tools);
                return true;
            case "fp":
            case "falso":
                vote(sender, args, tools, false);
                return true;
            case "confirm":
            case "vero":
            case "giusto":
                vote(sender, args, tools, true);
                return true;
            case "tuning":
            case "taratura":
            case "precisione":
                tuning(sender, args, tools);
                return true;
            case "exempt":
            case "esenta":
                exempt(sender, args);
                return true;
            case "replay":
                replay(sender, args, tools);
                return true;
            case "audit":
            case "registro":
                audit(sender, args, tools);
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------
    // /prisma audit [staff|player|action] [page]
    // ------------------------------------------------------------------

    private void audit(CommandSender sender, String[] args, StaffTools tools) {
        dev.prisma.ac.log.StaffAudit log = tools.getAudit();
        if (!log.isEnabled()) {
            send(sender, dev.prisma.ac.log.StaffAudit.off()); // what was written before stays readable
        }
        dev.prisma.ac.log.StaffAudit.Query query = dev.prisma.ac.log.StaffAudit.parseQuery(args, 1);
        log.query(query.filter(), query.page(), PAGE).whenComplete((page, error) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null) {
                        send(sender, dev.prisma.ac.log.StaffAudit.error(error));
                        return;
                    }
                    send(sender, dev.prisma.ac.log.StaffAudit.header(page));
                    String empty = dev.prisma.ac.log.StaffAudit.empty(page);
                    if (empty != null) {
                        send(sender, empty);
                    }
                    for (dev.prisma.ac.log.StaffAudit.Entry e : page.entries()) {
                        send(sender, dev.prisma.ac.log.StaffAudit.line(e));
                    }
                    TextComponent nav = new TextComponent("");
                    for (ToolText.Button b : dev.prisma.ac.log.StaffAudit.nav(page)) {
                        nav.addExtra(button(b.label(), b.command(), b.hover()));
                    }
                    if (nav.getExtra() != null && !nav.getExtra().isEmpty()) {
                        sendComponent(sender, nav);
                    }
                }));
    }

    // ------------------------------------------------------------------
    // /prisma logs
    // ------------------------------------------------------------------

    private void logs(CommandSender sender, String[] args, StaffTools tools) {
        if (args.length < 2) {
            send(sender, ToolText.logsUsage());
            return;
        }
        String name = args[1];
        UUID uuid = tools.resolve(name);
        if (uuid == null) {
            send(sender, ToolText.logsUnknown(name));
            return;
        }
        ToolText.LogsQuery query = ToolText.logsQuery(args, 2);
        final String check = query.check();
        tools.getFlagLog().query(uuid, check, query.page(), PAGE).whenComplete((result, error) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null) {
                        send(sender, ToolText.logsError(error));
                        return;
                    }
                    printLogs(sender, result, check, tools);
                }));
    }

    private void printLogs(CommandSender sender, FlagLog.Page page, String check, StaffTools tools) {
        send(sender, ToolText.logsHeader(page, check));
        String summary = ToolText.logsSummary(page, check);
        if (summary != null) {
            send(sender, summary);
        }
        // the most frequent checks, clickable as a filter
        List<ToolText.Button> checks = ToolText.logsChecks(page);
        if (!checks.isEmpty()) {
            TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(ToolText.logsChecksLabel())));
            for (ToolText.Button b : checks) {
                line.addExtra(button(b.label(), b.command(), b.hover()));
            }
            sendComponent(sender, line);
        }
        for (FlagLog.Entry e : page.entries()) {
            TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(ToolText.logsEntry(e))));
            line.setHoverEvent(hover(ToolText.logsEntryHover(e)));
            sendComponent(sender, line);
        }
        TextComponent nav = new TextComponent("");
        for (ToolText.Button b : ToolText.logsNav(page, check)) {
            nav.addExtra(button(b.label(), b.command(), b.hover()));
        }
        List<File> replays = tools.getReplays().list(page.name());
        if (!replays.isEmpty()) {
            nav.addExtra(button(dev.prisma.ac.gui.Lang.t("&6[Prove salvate: ", "&6[Saved evidence: ") + replays.size() + "]", "/prisma replay list " + page.name(),
                    dev.prisma.ac.gui.Lang.t("&7Replay salvati ai ban\n&8ultimo: ", "&7Replays saved on bans\n&8latest: ") + replays.get(0).getName()));
        }
        if (nav.getExtra() != null && !nav.getExtra().isEmpty()) {
            sendComponent(sender, nav);
        }
    }

    // ------------------------------------------------------------------
    // /prisma stats
    // ------------------------------------------------------------------

    /** 1h, 6h, 24h (or just the number): the window in ms. */
    public static long window(String arg) {
        return ToolText.window(arg);
    }

    private void stats(CommandSender sender, String[] args, StaffTools tools) {
        long window = window(args.length > 1 ? args[1] : null);
        if (sender instanceof Player) {
            new dev.prisma.ac.gui.menu.StatsMenu(plugin, (Player) sender, null, window).open();
            return;
        }
        for (String line : ToolText.stats(tools.getStats(), window, System.currentTimeMillis(), tools.getWarnPercent())) {
            send(sender, line);
        }
        send(sender, dev.prisma.ac.gui.Lang.t("&8Voti [V]/[F] sugli alert -> /prisma taratura: precisione e consigli sulle soglie", "&8[V]/[F] votes on alerts -> /prisma tuning: precision and threshold advice"));
    }

    /** The colored dot for a check's health. */
    public static String health(FlagStats.Row r, double warnPercent) {
        return ToolText.health(r, warnPercent);
    }

    // ------------------------------------------------------------------
    // /prisma fp, /prisma vero (0.12.1: the [F] and [V] buttons on alerts)
    // ------------------------------------------------------------------

    private void vote(CommandSender sender, String[] args, StaffTools tools, boolean right) {
        if (args.length < 3) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma ", "&cUsage: /prisma ") + (right ? "vero" : "fp") + dev.prisma.ac.gui.Lang.t(" <giocatore> <check>", " <player> <check>"));
            return;
        }
        String name = args[1];
        String check = args[2].toLowerCase(Locale.ROOT);
        UUID uuid = tools.resolve(name);
        String info = uuid == null ? null : tools.getStats().lastInfo(uuid, check);
        String line = tools.getStats().vote(sender.getName(), name, check, info, right, System.currentTimeMillis());
        if (line == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&7Gia' votato da te meno di un minuto fa.", "&7You already voted less than a minute ago."));
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> tools.getStats().append(line));
        int good = tools.getStats().truePositives(check);
        int bad = tools.getStats().falsePositives(check);
        send(sender, Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Avviso di &f", "&7Alert from &f") + check + dev.prisma.ac.gui.Lang.t(" &7su &f", " &7on &f") + name + ": "
                + (right ? dev.prisma.ac.gui.Lang.t("&agiusto", "&acorrect") : dev.prisma.ac.gui.Lang.t("&cfalso positivo", "&cfalse positive")) + dev.prisma.ac.gui.Lang.t(" &8(precisione di ", " &8(precision of ") + check + ": "
                + dev.prisma.ac.log.Tuning.percent(good / (double) Math.max(1, good + bad)) + ", " + good
                + dev.prisma.ac.gui.Lang.t(" giusti, ", " correct, ") + bad + dev.prisma.ac.gui.Lang.t(" falsi)&7. Consigli: &f/prisma taratura&7.", " false)&7. Advice: &f/prisma tuning&7."));
    }

    // ------------------------------------------------------------------
    // /prisma taratura (0.12.1)
    // ------------------------------------------------------------------

    /** The current value of checks.&lt;check&gt;.&lt;key&gt; in the config, null if it is not there. */
    private Double current(String check, String key) {
        org.bukkit.configuration.file.FileConfiguration cfg = plugin.getStaff() != null
                ? plugin.getStaff().getEditor().cfg() : plugin.getConfig();
        String path = "checks." + check + "." + key;
        return cfg.isSet(path) ? cfg.getDouble(path) : null;
    }

    private int minVotes() {
        return Math.max(1, plugin.getConfig().getInt("stats.minVotes", 5));
    }

    private void tuning(CommandSender sender, String[] args, StaffTools tools) {
        if (args.length >= 5 && (args[1].equalsIgnoreCase("apply") || args[1].equalsIgnoreCase("applica"))) {
            applyAdvice(sender, args[2].toLowerCase(Locale.ROOT), args[3], args[4]);
            return;
        }
        List<dev.prisma.ac.log.FlagStats.Precision> all = tools.getStats().precision();
        if (args.length >= 2) {
            String check = args[1].toLowerCase(Locale.ROOT);
            send(sender, dev.prisma.ac.gui.Lang.t("&bPrecisione di &f", "&bPrecision of &f") + check + dev.prisma.ac.gui.Lang.t(" &8(voti [V]/[F] di sempre)", " &8([V]/[F] votes, all time)"));
            dev.prisma.ac.log.FlagStats.Precision p = null;
            for (dev.prisma.ac.log.FlagStats.Precision x : all) {
                if (x.check().equals(check)) {
                    p = x;
                }
            }
            if (p == null) {
                send(sender, dev.prisma.ac.gui.Lang.t("&7Nessun voto. Sugli alert: &a[V] &7giusto, &c[F] &7falso positivo.", "&7No votes. On alerts: &a[V] &7correct, &c[F] &7false positive."));
                return;
            }
            send(sender, dev.prisma.ac.gui.Lang.t("&7Totale: &f", "&7Total: &f") + dev.prisma.ac.log.Tuning.percent(p.value()) + " &8(" + p.right()
                    + dev.prisma.ac.gui.Lang.t(" giusti, ", " correct, ") + p.wrong() + dev.prisma.ac.gui.Lang.t(" falsi)", " false)"));
            for (dev.prisma.ac.log.FlagStats.Precision s : tools.getStats().signals(check)) {
                send(sender, dev.prisma.ac.gui.Lang.t("&8- &7segnale &f", "&8- &7signal &f") + s.signal() + "&7: " + dev.prisma.ac.log.Tuning.percent(s.value())
                        + " &8(" + s.right() + dev.prisma.ac.gui.Lang.t(" giusti, ", " correct, ") + s.wrong() + dev.prisma.ac.gui.Lang.t(" falsi)", " false)"));
            }
            dev.prisma.ac.log.Tuning.Advice a = dev.prisma.ac.log.Tuning.advise(p, tools.getStats().signals(check),
                    this::current, minVotes());
            sendAdvice(sender, a, check);
            return;
        }
        send(sender, dev.prisma.ac.gui.Lang.t("&bPrecisione dei check &8(voti [V]/[F] sugli alert, di sempre; dal peggiore)", "&bCheck precision &8([V]/[F] votes on alerts, all time; worst first)"));
        if (all.isEmpty()) {
            send(sender, dev.prisma.ac.gui.Lang.t("&7Nessun voto ancora. Sugli alert: &a[V] &7se era giusto, &c[F] &7se era un falso positivo.", "&7No votes yet. On alerts: &a[V] &7if it was correct, &c[F] &7if it was a false positive."));
            send(sender, dev.prisma.ac.gui.Lang.t("&7Con qualche voto per check, qui Prisma dice quali soglie alzare.", "&7With a few votes per check, Prisma tells you here which thresholds to raise."));
            return;
        }
        List<dev.prisma.ac.log.Tuning.Advice> advice = dev.prisma.ac.log.Tuning.advise(tools.getStats(),
                this::current, minVotes());
        for (dev.prisma.ac.log.FlagStats.Precision p : all) {
            dev.prisma.ac.log.Tuning.Advice a = null;
            for (dev.prisma.ac.log.Tuning.Advice x : advice) {
                if (x.check().equals(p.check())) {
                    a = x;
                }
            }
            String color = p.value() < dev.prisma.ac.log.Tuning.LOW ? "&c" : p.value() < dev.prisma.ac.log.Tuning.OK ? "&e" : "&a";
            TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(color + "\u25CF &f" + p.check()
                    + " &7" + dev.prisma.ac.log.Tuning.percent(p.value()) + " &8(" + p.right() + "/" + p.votes() + ") ")));
            line.addExtra(button(dev.prisma.ac.gui.Lang.t("&8[dettaglio]", "&8[details]"), "/prisma tuning " + p.check(), dev.prisma.ac.gui.Lang.t("&7Segnali e consiglio di &f", "&7Signals and advice for &f") + p.check()));
            sendComponent(sender, line);
            if (a != null && a.level() != dev.prisma.ac.log.Tuning.Level.POCHI_VOTI) {
                sendAdvice(sender, a, p.check());
            }
        }
        send(sender, dev.prisma.ac.gui.Lang.t("&8Pochi voti = nessun consiglio (stats.minVotes: ", "&8Few votes = no advice (stats.minVotes: ") + minVotes() + dev.prisma.ac.gui.Lang.t("). Dettaglio dei falsi: ", "). False positive details: ")
                + "flags/verdicts.log");
    }

    private void sendAdvice(CommandSender sender, dev.prisma.ac.log.Tuning.Advice a, String check) {
        if (a == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&a  a posto: nessuna soglia da cambiare", "&a  all good: no threshold to change"));
            return;
        }
        String color = switch (a.level()) {
            case ALZA -> "&c";
            case GUARDA -> "&e";
            case AFFIDABILE -> "&a";
            default -> "&7";
        };
        TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color("  " + color + "\u2192 &7" + a.text() + " ")));
        if (a.key() != null && a.to() != null && sender.hasPermission("prisma.admin")) {
            String value = dev.prisma.ac.log.Tuning.fmt(a.to());
            line.addExtra(button(dev.prisma.ac.gui.Lang.t("&a[Applica]", "&a[Apply]"), "/prisma tuning apply " + check + " " + a.key() + " " + value,
                    dev.prisma.ac.gui.Lang.t("&7Scrive &fchecks.", "&7Writes &fchecks.") + check + "." + a.key() + " = " + value
                            + dev.prisma.ac.gui.Lang.t("\n&8Si annulla dal menu (registro modifiche)", "\n&8Undo it from the menu (change log)")));
        }
        sendComponent(sender, line);
    }

    /** The [Applica] (Apply) button: only maxBuffer and punishable, only checks that exist, sensible values. */
    private void applyAdvice(CommandSender sender, String check, String key, String raw) {
        if (!sender.hasPermission("prisma.admin") || plugin.getStaff() == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cServe prisma.admin.", "&cRequires prisma.admin."));
            return;
        }
        if (!key.equals("maxBuffer") && !key.equals("punishable")) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cDa qui si cambiano solo maxBuffer e punishable (il resto dal menu).", "&cOnly maxBuffer and punishable can be changed from here (the rest from the menu)."));
            return;
        }
        dev.prisma.ac.staff.ConfigEditor editor = plugin.getStaff().getEditor();
        if (editor.getCheck(check) == null || current(check, key) == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cIl check ", "&cThe check ") + check + dev.prisma.ac.gui.Lang.t(" non ha ", " has no ") + key + dev.prisma.ac.gui.Lang.t(" nel config.", " in the config."));
            return;
        }
        double value;
        try {
            value = Double.parseDouble(raw);
        } catch (NumberFormatException wrong) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cValore non valido: ", "&cInvalid value: ") + raw);
            return;
        }
        if (key.equals("punishable") ? value != 0.0 && value != 1.0 : !(value > 0.0 && value <= 1000.0)) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cValore fuori misura: ", "&cValue out of range: ") + raw);
            return;
        }
        Double before = current(check, key);
        String path = "checks." + check + "." + key;
        editor.beginEdit(sender instanceof Player ? (Player) sender : null);
        editor.setNumber(path, value);
        editor.endEdit();
        editor.saveAndApply();
        send(sender, Text.PREFIX + "&f" + path + "&7: " + dev.prisma.ac.log.Tuning.fmt(before) + " &7-> &f"
                + dev.prisma.ac.log.Tuning.fmt(value) + dev.prisma.ac.gui.Lang.t(" &8(applicato subito; si annulla dal menu, registro modifiche)", " &8(applied immediately; undo it from the menu, change log)"));
        plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[taratura] ", "[tuning] ") + sender.getName() + ": " + path + " " + before + " -> " + value);
    }

    // ------------------------------------------------------------------
    // /prisma exempt
    // ------------------------------------------------------------------

    private void exempt(CommandSender sender, String[] args) {
        if (args.length < 2) {
            send(sender, ToolText.exemptUsage());
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        PlayerData data = target == null ? null : plugin.getDataManager().get(target.getUniqueId());
        if (data == null) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
            return;
        }
        send(sender, ToolText.exempt(data, target.getName(), args.length > 2 ? args[2] : null,
                args.length > 3 ? args[3] : null, dev.prisma.ac.util.Clock.millis(), sender.getName(),
                sender instanceof Player player ? player.getUniqueId() : null));
    }

    /** Keepalive and real ping (pingspoof check), in one line for /prisma info. */
    public static String describePing(PlayerData data) {
        long[] s = data.getPingSpoofCheck().getStats();
        if (s[0] == 0) {
            return dev.prisma.ac.gui.Lang.t("&7nessun keepalive giudicato ancora", "&7no keepalive judged yet");
        }
        return "&f" + s[1] + "&7/&f" + s[0] + dev.prisma.ac.gui.Lang.t(" &7trattenuti; ultimo ping dichiarato &f", " &7held; last declared ping &f") + s[2] + " ms"
                + (s[3] >= 0 ? dev.prisma.ac.gui.Lang.t("&7, vero &f", "&7, real &f") + s[3] + " ms" : "")
                + (data.getPingSpoofCheck().isHolding() ? dev.prisma.ac.gui.Lang.t(" &c(li sta trattenendo)", " &c(holding them)") : "")
                + (s.length > 4 && s[4] > 0 ? "&7; &c" + s[4] + dev.prisma.ac.gui.Lang.t(" knockback presi prima del PING", " knockbacks taken before the PING") : "");
    }

    /** A player's exemptions and zone, in one line (also for /prisma info). */
    public static String describeGate(PlayerData data, long now) {
        return ToolText.describeGate(data, now);
    }

    // ------------------------------------------------------------------
    // /prisma replay
    // ------------------------------------------------------------------

    private void replay(CommandSender sender, String[] args, StaffTools tools) {
        if (args.length < 2) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma replay <giocatore>  (salva adesso)  |  /prisma replay list <giocatore>", "&cUsage: /prisma replay <player>  (save now)  |  /prisma replay list <player>"));
            return;
        }
        if (args[1].equalsIgnoreCase("list") || args[1].equalsIgnoreCase("lista")) {
            if (args.length < 3) {
                send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma replay list <giocatore>", "&cUsage: /prisma replay list <player>"));
                return;
            }
            List<File> files = tools.getReplays().list(args[2]);
            if (files.isEmpty()) {
                send(sender, dev.prisma.ac.gui.Lang.t("&7Nessun replay salvato per &f", "&7No replay saved for &f") + args[2] + "&7.");
                return;
            }
            send(sender, dev.prisma.ac.gui.Lang.t("&bReplay di &f", "&bReplays of &f") + args[2] + " &8(plugins/PrismaAC/replay/)");
            for (int i = 0; i < Math.min(15, files.size()); i++) {
                File file = files.get(i);
                send(sender, "&8- &f" + file.getName() + " &8" + Math.max(1L, file.length() / 1024L) + " KB");
            }
            return;
        }
        String name = args[1];
        String file = tools.getReplays().save(tools.resolve(name), name, dev.prisma.ac.gui.Lang.t("salvato a mano", "saved manually"), sender.getName());
        if (file == null) {
            send(sender, tools.getReplays().isEnabled()
                    ? dev.prisma.ac.gui.Lang.t("&cNiente da salvare: ", "&cNothing to save: ") + name + dev.prisma.ac.gui.Lang.t(" non e' online e non e' uscito negli ultimi minuti.", " is not online and did not leave in the last few minutes.")
                    : dev.prisma.ac.gui.Lang.t("&cIl replay e' spento (replay.enabled nel config).", "&cReplay is off (replay.enabled in the config)."));
            return;
        }
        dev.prisma.ac.staff.Audit.log(sender, dev.prisma.ac.log.StaffAudit.REPLAY, name, file);
        send(sender, Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Ultimi secondi di &f", "&7Last seconds of &f") + name + dev.prisma.ac.gui.Lang.t(" &7salvati: &freplay/", " &7saved: &freplay/") + file);
    }

    // ------------------------------------------------------------------
    // /prisma alerts mute|unmute|focus
    // ------------------------------------------------------------------

    /** /prisma alerts with arguments. true if handled. */
    public boolean alerts(CommandSender sender, String[] args) {
        if (args.length < 2 || plugin.getStaff() == null) {
            return false;
        }
        if (!(sender instanceof Player)) {
            send(sender, dev.prisma.ac.gui.Lang.t("&cSolo in gioco.", "&cIn-game only."));
            return true;
        }
        Player viewer = (Player) sender;
        AlertFilters filters = plugin.getStaff().getAlerts().getFilters();
        String action = args[1].toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        switch (action) {
            case "mute":
            case "silenzia": {
                if (args.length < 3) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma alerts mute <giocatore> [minuti]", "&cUsage: /prisma alerts mute <player> [minutes]"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[2]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                double minutes = 10.0;
                if (args.length > 3) {
                    try {
                        minutes = Math.max(0.5, Math.min(24 * 60.0, Double.parseDouble(args[3])));
                    } catch (NumberFormatException wrong) {
                        send(sender, dev.prisma.ac.gui.Lang.t("&cMinuti non validi: ", "&cInvalid minutes: ") + args[3]);
                        return true;
                    }
                }
                filters.mute(viewer.getUniqueId(), target.getUniqueId(), now + (long) (minutes * 60_000L));
                TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(Text.PREFIX
                        + dev.prisma.ac.gui.Lang.t("&7Alert di &f", "&7Alerts of &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7silenziati per te per &f", " &7muted for you for &f") + Text.number(minutes)
                        + " min&7. ")));
                line.addExtra(button(dev.prisma.ac.gui.Lang.t("&a[Annulla]", "&a[Undo]"), "/prisma alerts unmute " + target.getName(),
                        dev.prisma.ac.gui.Lang.t("&7Rivedi subito i suoi alert", "&7See their alerts again right away")));
                sendComponent(sender, line);
                return true;
            }
            case "unmute": {
                Player target = args.length > 2 ? Bukkit.getPlayerExact(args[2]) : null;
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /prisma alerts unmute <giocatore>", "&cUsage: /prisma alerts unmute <player>"));
                    return true;
                }
                send(sender, filters.unmute(viewer.getUniqueId(), target.getUniqueId())
                        ? Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Alert di &f", "&7Alerts of &f") + target.getName() + dev.prisma.ac.gui.Lang.t(" &7di nuovo visibili.", " &7visible again.")
                        : dev.prisma.ac.gui.Lang.t("&7Non era silenziato.", "&7They were not muted."));
                return true;
            }
            case "focus":
            case "segui": {
                if (args.length < 3 || args[2].equalsIgnoreCase("off")) {
                    filters.focus(viewer.getUniqueId(), null);
                    send(sender, Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Ricevi di nuovo gli alert di &ftutti&7.", "&7You receive alerts from &feveryone&7 again."));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[2]);
                if (target == null) {
                    send(sender, dev.prisma.ac.gui.Lang.t("&cGiocatore non trovato.", "&cPlayer not found."));
                    return true;
                }
                filters.focus(viewer.getUniqueId(), target.getUniqueId());
                if (!plugin.getAlertViewers().contains(viewer.getUniqueId())) {
                    plugin.getAlertViewers().add(viewer.getUniqueId());
                }
                TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(Text.PREFIX
                        + dev.prisma.ac.gui.Lang.t("&7Segui solo &f", "&7Following only &f") + target.getName() + dev.prisma.ac.gui.Lang.t("&7: gli alert degli altri non arrivano. ", "&7: alerts from other players are hidden. "))));
                line.addExtra(button(dev.prisma.ac.gui.Lang.t("&a[Tutti]", "&a[Everyone]"), "/prisma alerts focus off", dev.prisma.ac.gui.Lang.t("&7Torna agli alert di tutti", "&7Back to everyone's alerts")));
                sendComponent(sender, line);
                return true;
            }
            case "filters":
            case "filtri": {
                UUID followed = filters.focusOf(viewer.getUniqueId());
                send(sender, dev.prisma.ac.gui.Lang.t("&7Segui: &f", "&7Following: &f") + (followed == null ? dev.prisma.ac.gui.Lang.t("tutti", "all") : nameOf(followed)));
                Map<UUID, Long> mutes = filters.mutesOf(viewer.getUniqueId(), now);
                send(sender, dev.prisma.ac.gui.Lang.t("&7Silenziati: &f", "&7Muted: &f") + (mutes.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : ""));
                mutes.forEach((uuid, left) -> send(sender, "&8- &f" + nameOf(uuid) + " &8(" + Text.formatDuration(left)
                        + ")"));
                return true;
            }
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------

    /** Tab completion for this class's subcommands. */
    public List<String> tab(String[] args) {
        List<String> out = new ArrayList<>();
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2 && sub.equals("alerts")) {
            out.addAll(Arrays.asList("mute", "unmute", "focus", dev.prisma.ac.gui.Lang.t("filtri", "filters")));
        } else if (args.length == 2 && sub.equals("stats")) {
            out.addAll(Arrays.asList("1h", "6h", "24h"));
        } else if (args.length == 2 && sub.equals("replay")) {
            out.add("list");
            out.addAll(online());
        } else if (args.length == 2 && (sub.equals("logs") || sub.equals("fp") || sub.equals("confirm")
                || sub.equals("exempt"))) {
            out.addAll(online());
        } else if (args.length == 2 && sub.equals("audit")) {
            out.addAll(online());
            out.addAll(dev.prisma.ac.log.StaffAudit.ACTIONS);
        } else if (args.length == 2 && sub.equals("tuning")) {
            out.addAll(dev.prisma.ac.api.PrismaAPI.getCheckNames());
        } else if (args.length == 3 && (sub.equals("alerts") || sub.equals("replay"))) {
            out.addAll(online());
            if (sub.equals("alerts")) {
                out.add("off");
            }
        } else if (args.length == 3 && (sub.equals("logs") || sub.equals("fp") || sub.equals("confirm")
                || sub.equals("exempt"))) {
            if (sub.equals("exempt")) {
                out.addAll(Arrays.asList("*", "off", "movement", "combat", "aim"));
            }
            out.addAll(dev.prisma.ac.api.PrismaAPI.getCheckNames());
        } else if (args.length == 4 && sub.equals("exempt")) {
            out.addAll(Arrays.asList("1", "3", "5", "10"));
        } else if (args.length == 4 && sub.equals("alerts")) {
            out.addAll(Arrays.asList("5", "10", "30"));
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out;
    }

    private static List<String> online() {
        List<String> names = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            names.add(player.getName());
        }
        return names;
    }

    private String nameOf(UUID uuid) {
        Player online = Bukkit.getPlayer(uuid);
        if (online != null) {
            return online.getName();
        }
        String name = plugin.getTools() == null ? null : plugin.getTools().getFlagLog().nameOf(uuid);
        return name == null ? uuid.toString() : name;
    }

    private static void send(CommandSender sender, String message) {
        sender.sendMessage(Text.color(message));
    }

    private static void sendComponent(CommandSender sender, TextComponent component) {
        if (sender instanceof Player) {
            ((Player) sender).spigot().sendMessage(component);
        } else {
            sender.sendMessage(component.toLegacyText());
        }
    }

    private static TextComponent button(String label, String command, String hoverText) {
        TextComponent button = new TextComponent(TextComponent.fromLegacyText(Text.color(label)));
        button.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        button.setHoverEvent(hover(hoverText));
        return button;
    }

    private static HoverEvent hover(String legacy) {
        return new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new net.md_5.bungee.api.chat.hover.content.Text(TextComponent.fromLegacyText(Text.color(legacy))));
    }
}
