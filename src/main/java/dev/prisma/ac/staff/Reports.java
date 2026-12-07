package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.log.DataFiles;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 0.12.1: player reports become evidence.
 *
 * A player reports another ({@code /segnala}, {@code /report} if no other plugin uses it, or the command of
 * a report plugin, read without touching it). Then:
 * <ol>
 *   <li>staff with alerts on see it immediately, with [INFO] [LOG] [TP] (and Discord, if on);</li>
 *   <li>the last seconds of the reported player are saved (replay, as on bans);</li>
 *   <li>they join the watched players: recording and, at the next fight, the test bot. With {@code watchAfter} > 1
 *       it takes several DIFFERENT people in the last 24 hours; anyone staff removed by hand does not re-enter.</li>
 * </ol>
 * Limits against abuse: one report every {@code cooldownSeconds} per reporter, replay and Discord at
 * most every {@code targetMinutes} for the same reported player (all reports are counted). Everything in
 * {@code flags/reports.log}; never IP addresses.
 */
public final class Reports implements Listener, CommandExecutor, TabCompleter {

    private static final long DAY_MS = 24 * 3_600_000L;

    /** A report. */
    public record Report(long time, String reporter, UUID reporterId, String target, UUID targetId, String reason,
                         String source) {
    }

    /** Pure logic: the reports of the last 24 hours and the limits. Main thread. */
    public static final class Book {
        private final List<Report> recent = new ArrayList<>();
        private final Map<UUID, Long> lastByReporter = new HashMap<>();
        private final Map<UUID, Long> lastAction = new HashMap<>();
        /** {reporter (2 longs), when}: the watches started by them */
        private final List<long[]> watches = new ArrayList<>();

        /** Milliseconds left before this player can report again (0 = they can). */
        public long cooldownLeft(UUID reporter, long now, long cooldownMs) {
            Long last = reporter == null ? null : lastByReporter.get(reporter);
            return last == null ? 0L : Math.max(0L, last + cooldownMs - now);
        }

        public void add(Report r) {
            recent.add(r);
            if (r.reporterId() != null) {
                lastByReporter.merge(r.reporterId(), r.time(), Math::max);
            }
        }

        /** A player's reports in the last 24 hours, oldest first. */
        public List<Report> of(UUID target, long now) {
            prune(now);
            List<Report> out = new ArrayList<>();
            for (Report r : recent) {
                if (r.targetId().equals(target)) {
                    out.add(r);
                }
            }
            return out;
        }

        /** How many different people reported them in the last 24 hours. */
        public int distinctReporters(UUID target, long now) {
            Set<String> who = new LinkedHashSet<>();
            for (Report r : of(target, now)) {
                who.add(r.reporterId() == null ? r.reporter().toLowerCase(Locale.ROOT) : r.reporterId().toString());
            }
            return who.size();
        }

        /** A watch started by a report from this player. */
        public void markWatch(UUID reporter, long now) {
            if (reporter != null) {
                watches.add(new long[]{reporter.getMostSignificantBits(), reporter.getLeastSignificantBits(), now});
            }
        }

        /** How many players they got watched with their reports in the last 24 hours. */
        public int watchesBy(UUID reporter, long now) {
            if (reporter == null) {
                return 0;
            }
            int n = 0;
            for (long[] w : watches) {
                if (w[0] == reporter.getMostSignificantBits() && w[1] == reporter.getLeastSignificantBits()
                        && now - w[2] <= DAY_MS) {
                    n++;
                }
            }
            return n;
        }

        /** true (and records it) if for this reported player replay and Discord have not fired in the last everyMs. */
        public boolean actionDue(UUID target, long now, long everyMs) {
            Long last = lastAction.get(target);
            if (last != null && now - last < everyMs) {
                return false;
            }
            lastAction.put(target, now);
            return true;
        }

        void prune(long now) {
            recent.removeIf(r -> now - r.time() > DAY_MS);
            lastByReporter.values().removeIf(t -> now - t > DAY_MS);
            lastAction.values().removeIf(t -> now - t > DAY_MS);
            watches.removeIf(w -> now - w[2] > DAY_MS);
        }
    }

    /**
     * Pure logic: a command of a report plugin. {@code rules}: "command" or "command:N" (N = position
     * of the name, 1 by default). Returns {command, name, reason} or null if it is not a report with a name.
     */
    public static String[] parse(String message, List<String> rules) {
        if (message == null || !message.startsWith("/")) {
            return null;
        }
        String[] parts = message.substring(1).trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) {
            return null;
        }
        String label = parts[0].toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1); // "advancedreports:report" -> "report"
        }
        for (String rule : rules) {
            String r = rule.trim().toLowerCase(Locale.ROOT);
            int position = 1;
            int c = r.lastIndexOf(':');
            if (c > 0) {
                try {
                    position = Math.max(1, Integer.parseInt(r.substring(c + 1)));
                    r = r.substring(0, c);
                } catch (NumberFormatException notPosition) {
                    // the colon is part of the name
                }
            }
            if (r.startsWith("/")) {
                r = r.substring(1);
            }
            if (!r.equals(label) || parts.length <= position) {
                continue;
            }
            String name = parts[position];
            if (!validName(name)) {
                return null;
            }
            String reason = parts.length > position + 1
                    ? String.join(" ", Arrays.copyOfRange(parts, position + 1, parts.length)) : "";
            return new String[]{label, name, reason};
        }
        return null;
    }

    /** A Minecraft name (Bedrock via Floodgate too, with its prefix). */
    public static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.*\\-]{2,20}");
    }

    /** The reason written by the player: no colors, no line breaks, at most 100 characters. */
    public static String cleanReason(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 100));
        for (int i = 0; i < raw.length() && out.length() < 100; i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7' || c == '&' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                continue;
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    // =====================================================================

    private final PrismaPlugin plugin;
    private final Book book = new Book();
    private final File file;
    private final Object fileLock = new Object();
    private volatile boolean enabled = true;
    private volatile boolean registerReport = true;
    private volatile boolean watch = true;
    private volatile int watchAfter = 1;
    private volatile int maxPerReporter = 3;
    private volatile boolean replay = true;
    private volatile boolean discord = true;
    private volatile long cooldownMs = 60_000L;
    private volatile long targetMs = 600_000L;
    private volatile List<String> intercept = List.of("report", "reportplayer", "playerreport", "preport");
    /** /report is ours (no other plugin had it): the command must not be intercepted twice. */
    private volatile boolean ownReport;

    public Reports(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.file = DataFiles.pick(new File(plugin.getDataFolder(), DataFiles.FLAGS), DataFiles.REPORTS);
    }

    public void load(FileConfiguration config) {
        enabled = config.getBoolean("reports.enabled", true);
        registerReport = config.getBoolean("reports.registerReport", true);
        watch = config.getBoolean("reports.watch", true);
        watchAfter = Math.max(1, config.getInt("reports.watchAfter", 1));
        maxPerReporter = Math.max(1, config.getInt("reports.maxPerReporter", 3));
        replay = config.getBoolean("reports.replay", true);
        discord = config.getBoolean("reports.discord", true);
        cooldownMs = (long) (Math.max(0.0, config.getDouble("reports.cooldownSeconds", 60.0)) * 1000.0);
        targetMs = (long) (Math.max(0.0, config.getDouble("reports.targetMinutes", 10.0)) * 60_000.0);
        if (config.isList("reports.intercept")) {
            intercept = new ArrayList<>(config.getStringList("reports.intercept"));
        }
    }

    public void enable() {
        loadFile();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        // on the first tick: all plugins are enabled, we know whether /report already belongs to someone
        Bukkit.getScheduler().runTask(plugin, this::registerReportIfFree);
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length < 1) {
            sender.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + label + dev.prisma.ac.gui.Lang.t(" <giocatore> [motivo]", " <player> [reason]")));
            return true;
        }
        String reason = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "";
        handle(sender, args[0], reason, "/" + label.toLowerCase(Locale.ROOT), true);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!p.equals(sender) && p.getName().toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) {
                names.add(p.getName());
            }
        }
        return names;
    }

    /** /report is ours only if it is free: we don't steal the command from a report plugin. */
    private void registerReportIfFree() {
        if (!registerReport) {
            return;
        }
        try {
            Object server = Bukkit.getServer();
            org.bukkit.command.CommandMap map = (org.bukkit.command.CommandMap)
                    server.getClass().getMethod("getCommandMap").invoke(server);
            Command existing = map.getCommand("report");
            if (existing != null) {
                plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[segnalazioni] /report e' gia' di un altro plugin: lo leggo senza toccarlo", "[reports] /report already belongs to another plugin: reading it without touching it")
                        + dev.prisma.ac.gui.Lang.t(" (reports.intercept). Prisma ha /segnala.", " (reports.intercept). Prisma has /segnala."));
                return;
            }
            Command report = new Command("report", dev.prisma.ac.gui.Lang.t("Segnala un giocatore allo staff", "Report a player to the staff"), dev.prisma.ac.gui.Lang.t("/report <giocatore> [motivo]", "/report <player> [reason]"),
                    Collections.emptyList()) {
                @Override
                public boolean execute(CommandSender sender, String label, String[] args) {
                    if (!testPermission(sender)) {
                        return true;
                    }
                    return onCommand(sender, this, label, args);
                }

                @Override
                public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                    return onTabComplete(sender, this, alias, args);
                }
            };
            report.setPermission("prisma.report");
            map.register("prismaac", report);
            ownReport = true;
            try {
                server.getClass().getMethod("syncCommands").invoke(server); // the suggestion in the chat
            } catch (Throwable notAvailable) {
                // the command works anyway
            }
        } catch (Throwable error) {
            plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[segnalazioni] /report non registrato (", "[reports] /report not registered (") + error.getClass().getSimpleName()
                    + dev.prisma.ac.gui.Lang.t("): resta /segnala.", "): /segnala is still available."));
        }
    }

    /** The commands of report plugins: they are only read (their plugin does its job). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommandSent(PlayerCommandPreprocessEvent event) {
        if (!enabled) {
            return;
        }
        String[] r = parse(event.getMessage(), intercept);
        if (r == null || r[0].equals("segnala") || r[0].equals("report") && ownReport) {
            return; // no report, or it is one of our commands (onCommand handles it)
        }
        handle(event.getPlayer(), r[1], r[2], "/" + r[0], false);
    }

    // ------------------------------------------------------------------ the report

    /** @param feedback reply to the reporter (our command); with another plugin's command, that plugin replies */
    void handle(CommandSender sender, String targetName, String rawReason, String source, boolean feedback) {
        if (!enabled) {
            if (feedback) {
                sender.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cLe segnalazioni sono spente su questo server.", "&cReports are disabled on this server.")));
            }
            return;
        }
        long now = System.currentTimeMillis();
        Player reporter = sender instanceof Player p ? p : null;
        UUID reporterId = reporter == null ? null : reporter.getUniqueId();
        if (!validName(targetName)) {
            if (feedback) {
                sender.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNome non valido.", "&cInvalid name.")));
            }
            return;
        }
        Player online = Bukkit.getPlayerExact(targetName);
        UUID target = online != null ? online.getUniqueId() : resolve(targetName);
        String name = online != null ? online.getName() : targetName;
        if (target == null) {
            if (feedback) {
                sender.sendMessage(Text.color("&c" + targetName + dev.prisma.ac.gui.Lang.t(" non e' mai entrato (o il nome e' sbagliato).", " has never joined (or the name is wrong).")));
            }
            return;
        }
        if (target.equals(reporterId)) {
            if (feedback) {
                sender.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNon puoi segnalare te stesso.", "&cYou cannot report yourself.")));
            }
            return;
        }
        long wait = book.cooldownLeft(reporterId, now, cooldownMs);
        if (wait > 0L) {
            if (feedback) {
                sender.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cAspetta ", "&cWait ") + Math.max(1L, wait / 1000L)
                        + dev.prisma.ac.gui.Lang.t(" s prima di un'altra segnalazione.", " s before another report.")));
            }
            return;
        }
        String reason = cleanReason(rawReason);
        String who = reporter == null ? sender.getName() : reporter.getName();
        Report report = new Report(now, who, reporterId, name, target, reason.isEmpty() ? "-" : reason, source);
        book.add(report);
        append(report);

        int count = book.of(target, now).size();
        int distinct = book.distinctReporters(target, now);
        boolean due = book.actionDue(target, now, targetMs);
        List<String> actions = new ArrayList<>();
        boolean bypass = online != null && online.hasPermission("prisma.bypass");
        Watchlist wl = plugin.getStaff() == null ? null : plugin.getStaff().getWatchlist();
        String why = dev.prisma.ac.gui.Lang.t("segnalato da ", "reported by ") + who + (reason.isEmpty() ? "" : ": " + reason);
        if (wl == null || !wl.isEnabled() || !watch) {
            actions.add(dev.prisma.ac.gui.Lang.t("sorveglianza spenta", "watchlist disabled"));
        } else if (bypass) {
            actions.add(dev.prisma.ac.gui.Lang.t("ha prisma.bypass: niente sorveglianza", "has prisma.bypass: not watched"));
        } else if (wl.isWatched(target)) {
            actions.add(dev.prisma.ac.gui.Lang.t("gia' sorvegliato", "already watched"));
        } else if (wl.isDismissed(target)) {
            actions.add(dev.prisma.ac.gui.Lang.t("tolto a mano dai sorvegliati: non ce lo rimetto", "manually removed from the watchlist: not adding it back"));
        } else if (distinct < watchAfter) {
            actions.add(dev.prisma.ac.gui.Lang.t("sorvegliato da ", "watched after ") + watchAfter + dev.prisma.ac.gui.Lang.t(" persone diverse (ora ", " distinct reporters (now ") + distinct + ")");
        } else if (book.watchesBy(reporterId, now) >= maxPerReporter) {
            // whoever reports in bursts does not fill the list (recordings and bots are costly)
            actions.add(who + dev.prisma.ac.gui.Lang.t(" ha gia' fatto sorvegliare ", " has already had ") + maxPerReporter + dev.prisma.ac.gui.Lang.t(" giocatori oggi: non sorvegliato", " players watched today: not watched"));
        } else {
            String refused = wl.add(name, "reports", why.length() > 120 ? why.substring(0, 120) : why);
            if (refused == null) {
                book.markWatch(reporterId, now);
                actions.add(dev.prisma.ac.gui.Lang.t("sorvegliato: registrazione", "watched: recording") + (online != null ? dev.prisma.ac.gui.Lang.t(" partita", " started") : dev.prisma.ac.gui.Lang.t(" al prossimo ingresso", " on next join"))
                        + dev.prisma.ac.gui.Lang.t(", bot di prova alla prossima lotta", ", test bot at the next fight"));
            } else {
                actions.add(dev.prisma.ac.gui.Lang.t("non sorvegliato: ", "not watched: ") + refused);
            }
        }
        if (replay && due && plugin.getTools() != null && plugin.getTools().getReplays().isEnabled()) {
            String saved = plugin.getTools().getReplays().save(target, name, why, "segnalazione");
            actions.add(saved != null ? dev.prisma.ac.gui.Lang.t("replay salvato (", "replay saved (") + saved + ")" : dev.prisma.ac.gui.Lang.t("replay: niente da salvare (offline da tempo)", "replay: nothing to save (offline for a while)"));
        }
        notifyStaff(report, count, distinct, actions);
        if (discord && due && plugin.getStaff() != null) {
            plugin.getStaff().getDiscord().info(dev.prisma.ac.gui.Lang.t("[Segnalazione] ", "[Report] ") + who + dev.prisma.ac.gui.Lang.t(" segnala ", " reports ") + name
                    + (reason.isEmpty() ? "" : ": " + reason) + " (" + count + " in 24 h)");
        }
        if (feedback) {
            sender.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Segnalazione di &f", "&7Your report on &f") + name
                    + dev.prisma.ac.gui.Lang.t(" &7inviata allo staff. Grazie!", " &7has been sent to the staff. Thank you!")));
        }
        plugin.getLogger().info(dev.prisma.ac.gui.Lang.t("[segnalazione] ", "[report] ") + who + " -> " + name + " (" + source + "): "
                + (reason.isEmpty() ? "-" : reason) + " | " + String.join("; ", actions));
    }

    private UUID resolve(String name) {
        UUID uuid = plugin.getTools() == null ? null : plugin.getTools().resolve(name);
        if (uuid == null && plugin.getStaff() != null) {
            uuid = plugin.getStaff().getWatchlist().uuidOf(name);
        }
        return uuid;
    }

    private void notifyStaff(Report r, int count, int distinct, List<String> actions) {
        TextComponent line = new TextComponent(TextComponent.fromLegacyText(Text.color(dev.prisma.ac.gui.Lang.t("&c[SEGNALAZIONE] &f", "&c[REPORT] &f")
                + r.reporter() + dev.prisma.ac.gui.Lang.t(" &7segnala &f", " &7reports &f") + r.target() + "&7: &f" + r.reason() + " &8(" + count + dev.prisma.ac.gui.Lang.t(" in 24 h, da ", " in 24 h, from ")
                + distinct + (distinct == 1 ? dev.prisma.ac.gui.Lang.t(" persona", " person") : dev.prisma.ac.gui.Lang.t(" persone", " people")) + ") ")));
        line.addExtra(button("&7[INFO]", "/prisma info " + r.target(), dev.prisma.ac.gui.Lang.t("&7Check, VL, client, sorveglianza", "&7Checks, VL, client, watchlist")));
        line.addExtra(new TextComponent(" "));
        line.addExtra(button("&7[LOG]", "/prisma logs " + r.target(), dev.prisma.ac.gui.Lang.t("&7Storico dei flag (anche offline)", "&7Flag history (offline too)")));
        line.addExtra(new TextComponent(" "));
        line.addExtra(button("&7[TP]", "/tp " + r.target(), dev.prisma.ac.gui.Lang.t("&7Ti teletrasporta da lui", "&7Teleports you to them")));
        TextComponent second = new TextComponent(TextComponent.fromLegacyText(Text.color("&8  \u2192 "
                + String.join(", ", actions))));
        for (UUID uuid : plugin.getAlertViewers()) {
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer != null) {
                viewer.spigot().sendMessage(line);
                viewer.spigot().sendMessage(second);
            }
        }
    }

    /** For /prisma info. null = no reports in the last 24 hours. */
    public String describe(UUID target) {
        List<Report> list = book.of(target, System.currentTimeMillis());
        if (list.isEmpty()) {
            return null;
        }
        Set<String> who = new LinkedHashSet<>();
        for (Report r : list) {
            who.add(r.reporter());
        }
        Report last = list.get(list.size() - 1);
        return "&c" + list.size() + dev.prisma.ac.gui.Lang.t(" &7nelle ultime 24 h, da &f", " &7in the last 24 h, from &f") + String.join(", ", who) + dev.prisma.ac.gui.Lang.t(" &8(ultima: ", " &8(last: ")
                + last.reason() + ")";
    }

    // ------------------------------------------------------------------ file

    private void append(Report r) {
        String line = r.time() + "\t" + tab(r.reporter()) + "\t" + (r.reporterId() == null ? "-" : r.reporterId())
                + "\t" + tab(r.target()) + "\t" + r.targetId() + "\t" + tab(r.source()) + "\t" + tab(r.reason());
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            synchronized (fileLock) {
                try {
                    Files.createDirectories(file.getParentFile().toPath());
                    Files.write(file.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException error) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[segnalazioni] non riesco a scrivere ", "[reports] cannot write ") + file.getName() + ": " + error);
                }
            }
        });
    }

    /** At startup: the reports of the last 24 hours (counts and distinct people). */
    private void loadFile() {
        if (!file.isFile()) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", 7);
                if (p.length < 7) {
                    continue;
                }
                long time = Long.parseLong(p[0]);
                if (now - time > DAY_MS) {
                    continue;
                }
                UUID reporterId = p[2].equals("-") ? null : UUID.fromString(p[2]);
                book.add(new Report(time, p[1], reporterId, p[3], UUID.fromString(p[4]), p[6], p[5]));
            }
        } catch (IOException | RuntimeException broken) {
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("[segnalazioni] ", "[reports] ") + file.getName() + dev.prisma.ac.gui.Lang.t(" letto in parte: ", " partially read: ") + broken);
        }
    }

    private static String tab(String s) {
        return s == null ? "-" : s.replace('\t', ' ').replace('\n', ' ');
    }

    private static TextComponent button(String label, String command, String hover) {
        TextComponent b = new TextComponent(TextComponent.fromLegacyText(Text.color(label)));
        b.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        b.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new net.md_5.bungee.api.chat.hover.content.Text(TextComponent.fromLegacyText(Text.color(hover)))));
        return b;
    }
}
