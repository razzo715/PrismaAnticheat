package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.log.DataFiles;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * BANWAVE (optional, off by default).
 *
 * When on: AUTOMATIC bans (per-check punishment and the punishment ladder) do
 * not fire immediately but go into a queue; every {@code everyMinutes} minutes (0 = only
 * on command) they all fire together. A cheater cannot tell which cheat got
 * them caught. Kicks and warnings stay immediate; so do bans issued by hand
 * by staff, unless staff queue them themselves
 * ({@code /banwave add}, button in the ban menu).
 *
 * The queue lives in {@code banwave.yml}: it survives restarts. Everything on the main thread.
 */
public final class Banwave implements CommandExecutor, TabCompleter {

    private static final List<String> SUB = Arrays.asList("list", "add", "remove", "start", "clear");
    /** entries older than this are not applied at the wave (forgotten while the banwave was off) */
    static final long MAX_AGE = 30L * 86_400_000L;

    private final PrismaPlugin plugin;
    private final File file;
    private YamlConfiguration yml = new YamlConfiguration();
    private BanwaveQueue queue = new BanwaveQueue();
    /** the file was broken: it is not rewritten (the queue would be lost) */
    private boolean readOnly;
    private long nextRun;
    private boolean configured;
    /** the last save failed: on the next load the in-memory queue must not be lost */
    private boolean unsaved;
    /** during the wave (the wave's bans are not "bans issued elsewhere") */
    private boolean running;
    /** what the banwave was like when the next wave was computed (banwave.yml) */
    private int savedEvery = -1;
    private boolean savedEnabled;

    private volatile boolean enabled;
    private volatile int everyMinutes = 60;
    private volatile boolean announce = true;
    private volatile String message = dev.prisma.ac.gui.Lang.t("&c&lBANWAVE &8» &f%count% &7giocatori bannati per cheat.", "&c&lBANWAVE &8» &f%count% &7players banned for cheating.");

    public Banwave(PrismaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), DataFiles.BANWAVE);
    }

    // ------------------------------------------------------------------
    // Startup, config, file
    // ------------------------------------------------------------------

    public void enable() {
        // every 30 seconds: is it time for the wave?
        Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(), 600L, 600L);
    }

    public void load(FileConfiguration config) {
        boolean wasEnabled = enabled;
        int wasEvery = everyMinutes;
        enabled = config.getBoolean("banwave.enabled", false);
        everyMinutes = Math.max(0, config.getInt("banwave.everyMinutes", 60));
        announce = config.getBoolean("banwave.announce", true);
        message = config.getString("banwave.message", message);
        long now = System.currentTimeMillis();
        if (!configured) {
            // First load: the saved time is kept (a restart must not
            // postpone the wave forever), but only if it had been
            // computed with the banwave on and with the same interval.
            configured = true;
            if (enabled && everyMinutes > 0
                    && (nextRun <= 0L || !savedEnabled || savedEvery != everyMinutes)) {
                nextRun = BanwaveQueue.nextRun(now, everyMinutes);
            }
            if (enabled || file.exists()) {
                saveFile();
            }
            if (!enabled && !queue.isEmpty()) {
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Banwave spenta ma con ", "Banwave off but with ") + queue.size() + dev.prisma.ac.gui.Lang.t(" giocatori in coda: ", " players in the queue: ")
                        + dev.prisma.ac.gui.Lang.t("lanciala (/banwave start) o svuotala (/banwave clear).", "run it (/banwave start) or empty it (/banwave clear)."));
            }
            return;
        }
        if (enabled != wasEnabled || everyMinutes != wasEvery) {
            if (enabled) {
                nextRun = BanwaveQueue.nextRun(now, everyMinutes);
            }
            if (enabled || file.exists()) {
                saveFile();
            }
        }
    }

    public void loadFile() {
        if (unsaved && !readOnly) {
            // the last save failed (disk): the in-memory queue is
            // newer than the one in the file, it is kept and the save is retried
            saveFile();
            return;
        }
        // file broken at load: the queue collected meanwhile is merged with the one from the fixed file
        BanwaveQueue previous = readOnly ? queue : null;
        readOnly = false;
        if (!file.exists()) {
            yml = new YamlConfiguration();
            queue = new BanwaveQueue();
            keep(previous);
            return;
        }
        YamlConfiguration loaded;
        try {
            loaded = DataYaml.load(file, DataFiles.Kind.WAVE);
        } catch (Exception error) {
            readOnly = true;
            File copy = new File(file.getParentFile(), file.getName() + DataFiles.BROKEN + System.currentTimeMillis());
            try {
                java.nio.file.Files.copy(file.toPath(), copy.toPath());
            } catch (IOException ignored) {
                // the copy is only a courtesy
            }
            plugin.getLogger().severe(dev.prisma.ac.gui.Lang.t("Non riesco a leggere banwave.yml: ", "Cannot read banwave.yml: ") + error.getMessage()
                    + dev.prisma.ac.gui.Lang.t(" - la coda non verra' salvata finche' non lo correggi (copia: ", " - the queue will not be saved until you fix it (copy: ") + copy.getName() + ").");
            yml = new YamlConfiguration();
            queue = previous != null ? previous : new BanwaveQueue();
            return;
        }
        yml = loaded;
        queue = BanwaveQueue.load(yml);
        nextRun = yml.getLong("next", 0L);
        savedEvery = yml.getInt("everyMinutes", -1);
        savedEnabled = yml.getBoolean("enabled", false);
        keep(previous);
    }

    private void keep(BanwaveQueue previous) {
        if (previous == null || previous.isEmpty()) {
            return;
        }
        for (BanwaveQueue.Entry entry : previous.snapshot()) {
            queue.add(entry);
        }
        saveFile();
    }

    private void saveFile() {
        if (readOnly) {
            unsaved = true;
            return;
        }
        queue.save(yml);
        yml.set("next", nextRun);
        yml.set("everyMinutes", everyMinutes);
        yml.set("enabled", enabled);
        savedEvery = everyMinutes;
        savedEnabled = enabled;
        try {
            yml.save(file);
            unsaved = false;
        } catch (IOException error) {
            unsaved = true;
            plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Non riesco a salvare banwave.yml: ", "Cannot save banwave.yml: ") + error.getMessage());
        }
    }

    private void tick() {
        if (!enabled || everyMinutes <= 0 || nextRun <= 0L) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextRun) {
            return;
        }
        nextRun = BanwaveQueue.nextRun(now, everyMinutes);
        if (queue.isEmpty()) {
            saveFile();
        } else {
            run(dev.prisma.ac.gui.Lang.t("automatica", "automatic"));
        }
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    public boolean isEnabled() {
        return enabled;
    }

    public int getEveryMinutes() {
        return everyMinutes;
    }

    public boolean isAnnounce() {
        return announce;
    }

    /** Time of the next automatic wave; 0 = only on command. */
    public long getNextRun() {
        return enabled && everyMinutes > 0 ? nextRun : 0L;
    }

    public List<BanwaveQueue.Entry> entries() {
        return queue.snapshot();
    }

    public int size() {
        return queue.size();
    }

    public BanwaveQueue.Entry find(UUID uuid, String name) {
        BanwaveQueue.Entry entry = queue.get(uuid);
        return entry != null ? entry : queue.findByName(name);
    }

    /** "tra 34 min" (in 34 min), "a comando" (on command). */
    public String nextRunText() {
        long next = getNextRun();
        if (next <= 0L) {
            return dev.prisma.ac.gui.Lang.t("solo a comando (/banwave start)", "only on command (/banwave start)");
        }
        long left = Math.max(0L, next - System.currentTimeMillis());
        return left < 60_000L ? dev.prisma.ac.gui.Lang.t("tra meno di un minuto", "in less than a minute") : dev.prisma.ac.gui.Lang.t("tra ", "in ") + Text.formatDuration(left);
    }

    // ------------------------------------------------------------------
    // In the queue
    // ------------------------------------------------------------------

    /** Automatic punishment with a reason: if it is a ban and the banwave is on, it goes into the queue. */
    public boolean offerReason(UUID uuid, String name, PunishReason reason, String source) {
        if (!enabled || reason == null || reason.getType() != PunishReason.Type.BAN) {
            return false;
        }
        if (immune(uuid)) {
            return true;
        }
        enqueue(BanwaveQueue.Entry.reason(uuid, name, reason.getId(), reason.getReason(),
                plugin.getStaff().getPunishments().nextDuration(name, reason), source, System.currentTimeMillis()));
        return true;
    }

    /** Internal ban from the ladder (fixed text and minutes). */
    public boolean offerBan(UUID uuid, String name, String text, long duration, String source) {
        if (!enabled) {
            return false;
        }
        if (immune(uuid)) {
            return true;
        }
        enqueue(BanwaveQueue.Entry.ban(uuid, name, text, duration, source, System.currentTimeMillis()));
        return true;
    }

    /** Ladder command: only if it is a ban (ban, tempban, ipban...). */
    public boolean offerCommand(UUID uuid, String name, String command, String source) {
        if (!enabled || !BanwaveQueue.looksLikeBan(command)) {
            return false;
        }
        if (immune(uuid)) {
            return true;
        }
        enqueue(BanwaveQueue.Entry.command(uuid, name, command, source, System.currentTimeMillis()));
        return true;
    }

    /** Whoever has prisma.immune does not go into the queue (they would not be banned anyway). */
    private boolean immune(UUID uuid) {
        Player online = uuid == null ? null : Bukkit.getPlayer(uuid);
        if (online != null && online.hasPermission("prisma.immune")) {
            plugin.getLogger().info("Banwave: " + online.getName() + dev.prisma.ac.gui.Lang.t(" non messo in coda (prisma.immune).", " not queued (prisma.immune)."));
            return true;
        }
        return false;
    }

    /** Queued by staff. @return null if ok, otherwise the error. */
    public String addManual(String target, PunishReason reason, String text, long duration, String staff) {
        if (!enabled) {
            return dev.prisma.ac.gui.Lang.t("La banwave e' spenta: accendila da /prisma settings -> Banwave.", "The banwave is off: turn it on from /prisma settings -> Banwave.");
        }
        Player online = Bukkit.getPlayerExact(target);
        if (online != null && online.hasPermission("prisma.immune")) {
            return online.getName() + dev.prisma.ac.gui.Lang.t(" e' protetto (prisma.immune).", " is protected (prisma.immune).");
        }
        String name = online != null ? online.getName() : target;
        UUID uuid = online != null ? online.getUniqueId() : plugin.getStaff().getPunishments().knownUuid(name);
        if (uuid == null) {
            // whoever has already joined at least once (without asking Mojang anything)
            for (org.bukkit.OfflinePlayer known : Bukkit.getOfflinePlayers()) {
                if (known.getName() != null && known.getName().equalsIgnoreCase(name)) {
                    uuid = known.getUniqueId();
                    name = known.getName();
                    break;
                }
            }
        }
        if (uuid == null) {
            return name + dev.prisma.ac.gui.Lang.t(" non e' mai entrato nel server (nome sbagliato?): non lo metto in coda.", " has never joined the server (wrong name?): not queuing them.");
        }
        if (queue.contains(uuid, name)) {
            return name + dev.prisma.ac.gui.Lang.t(" e' gia' in coda.", " is already in the queue.");
        }
        String source = "staff: " + staff;
        long now = System.currentTimeMillis();
        enqueue(reason != null
                ? BanwaveQueue.Entry.reason(uuid, name, reason.getId(), reason.getReason(),
                        plugin.getStaff().getPunishments().nextDuration(name, reason), source, now)
                : BanwaveQueue.Entry.ban(uuid, name, text, duration, source, now));
        Audit.log(staff, dev.prisma.ac.log.StaffAudit.BANWAVE_ADD, name,
                reason != null ? reason.getReason() : Text.formatDuration(duration) + ": " + text);
        return null;
    }

    /**
     * Someone banned them outside the wave (by hand, or the ladder with the
     * banwave off). If that ban covers the queued one (permanent, or
     * at least as long) it is removed; if it is shorter it stays in the queue.
     * Staff are notified in both cases.
     */
    public void bannedElsewhere(UUID uuid, String name, long duration) {
        if (running) {
            return; // it is the wave itself
        }
        BanwaveQueue.Entry entry = find(uuid, name);
        if (entry == null) {
            return;
        }
        boolean covers = duration <= 0L
                || (entry.kind() != BanwaveQueue.Kind.COMMAND && entry.duration() > 0L && duration >= entry.duration());
        if (!covers) {
            notifyStaff(Text.PREFIX + "&6[Banwave] &f" + entry.name() + dev.prisma.ac.gui.Lang.t(" &7resta in coda: il ban appena dato (", " &7stays in the queue: the ban just given (")
                    + Text.formatDuration(duration) + dev.prisma.ac.gui.Lang.t(") e' piu' corto di quello in coda (", ") is shorter than the queued one (") + describe(entry) + ").");
            return;
        }
        queue.remove(entry.uuid(), entry.name());
        saveFile();
        notifyStaff(Text.PREFIX + "&6[Banwave] &f" + entry.name() + dev.prisma.ac.gui.Lang.t(" &7tolto dalla coda: e' gia' stato bannato (", " &7removed from the queue: already banned (")
                + Text.formatDuration(duration) + ").");
    }

    private void enqueue(BanwaveQueue.Entry entry) {
        if (!queue.add(entry)) {
            return; // already in the queue: the first reason stays
        }
        saveFile();
        if (plugin.getTools() != null) {
            // 0.12: the evidence is saved now, not when the wave fires (maybe hours later, offline)
            plugin.getTools().onPunish(entry.uuid(), entry.name(), dev.prisma.ac.gui.Lang.t("in coda per la banwave: ", "queued for the banwave: ")
                    + org.bukkit.ChatColor.stripColor(Text.color(describe(entry))), "Banwave", true);
        }
        logFile(entry.name() + dev.prisma.ac.gui.Lang.t(" | IN CODA BANWAVE | ", " | QUEUED FOR BANWAVE | ") + org.bukkit.ChatColor.stripColor(Text.color(describe(entry)))
                + (entry.source().isEmpty() ? "" : " | " + entry.source()));
        String line = Text.PREFIX + "&6[Banwave] &f" + entry.name() + dev.prisma.ac.gui.Lang.t(" &7in coda: &f", " &7queued: &f") + describe(entry)
                + (entry.source().isEmpty() ? "" : " &8(" + entry.source() + ")") + dev.prisma.ac.gui.Lang.t("&7. Ondata ", "&7. Next wave ") + nextRunText() + ".";
        notifyStaff(line);
        plugin.getStaff().getDiscord().banwave(":hourglass: **" + entry.name() + dev.prisma.ac.gui.Lang.t("** in coda per la banwave: ", "** queued for the banwave: ")
                + org.bukkit.ChatColor.stripColor(Text.color(describe(entry))));
    }

    /** Removes from the queue. @return the removed entry, or null. */
    public BanwaveQueue.Entry remove(UUID uuid, String name) {
        BanwaveQueue.Entry removed = queue.remove(uuid, name);
        if (removed != null) {
            saveFile();
        }
        return removed;
    }

    public int clear() {
        int n = queue.size();
        queue.clear();
        saveFile();
        return n;
    }

    /** What happens to them at the wave, in short. */
    public String describe(BanwaveQueue.Entry entry) {
        switch (entry.kind()) {
            case REASON: {
                PunishReason reason = plugin.getStaff().getPunishments().getReason(entry.reasonId());
                return (reason != null ? reason.getName() : entry.reasonId())
                        + " (" + Text.formatDuration(entry.duration()) + ")";
            }
            case COMMAND:
                return "/" + entry.command().replaceFirst("^/", "");
            case BAN:
            default:
                return (entry.duration() > 0L ? "ban " + Text.formatDuration(entry.duration()) : dev.prisma.ac.gui.Lang.t("ban permanente", "permanent ban"))
                        + (entry.text().isEmpty() ? "" : ": " + entry.text());
        }
    }

    // ------------------------------------------------------------------
    // The wave
    // ------------------------------------------------------------------

    /**
     * Bans everyone in the queue. Each one leaves the queue only if the ban
     * succeeds: those that fail (ban plugin disabled, error) stay for the
     * next wave. @return how many were banned.
     */
    public int run(String by) {
        List<BanwaveQueue.Entry> list = queue.snapshot();
        if (list.isEmpty()) {
            return 0;
        }
        StaffPunishments staff = plugin.getStaff().getPunishments();
        List<String> banned = new ArrayList<>();
        List<String> already = new ArrayList<>();
        List<String> expired = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        Set<String> done = new HashSet<>();
        long now = System.currentTimeMillis();
        running = true;
        try {
            for (BanwaveQueue.Entry entry : list) {
                Player online = Bukkit.getPlayer(entry.uuid());
                String name = online != null ? online.getName() : entry.name();
                if (!done.add(name.toLowerCase(Locale.ROOT))) {
                    queue.remove(entry.uuid(), null); // duplicate (same name, different UUID)
                    continue;
                }
                // more than 30 days in the queue with automatic waves means that
                // the banwave stayed off: we don't ban for something old
                if (everyMinutes > 0 && entry.added() > 0L && now - entry.added() > MAX_AGE) {
                    queue.remove(entry.uuid(), entry.name());
                    expired.add(name);
                    logFile(name + dev.prisma.ac.gui.Lang.t(" | BANWAVE: voce di oltre 30 giorni, non applicata | ", " | BANWAVE: entry older than 30 days, not applied | ") + describePlain(entry));
                    continue;
                }
                org.bukkit.BanEntry<?> active = staff.activeBan(name);
                if (active != null && active.getExpiration() == null) {
                    queue.remove(entry.uuid(), entry.name());
                    already.add(name); // already banned permanently
                    continue;
                }
                String error;
                try {
                    error = apply(staff, entry, name);
                } catch (RuntimeException exception) {
                    error = exception.toString();
                }
                if (error != null && error.startsWith("Giocatore sconosciuto") || error != null && error.startsWith("Unknown player")) {
                    queue.remove(entry.uuid(), entry.name()); // not retried: they will never join
                    failed.add(name + dev.prisma.ac.gui.Lang.t(" (sconosciuto, tolto)", " (unknown, removed)"));
                    continue;
                }
                if (error == null) {
                    queue.remove(entry.uuid(), entry.name());
                    banned.add(name);
                    logFile(name + " | BANWAVE (" + by + ") | " + describePlain(entry));
                } else {
                    failed.add(name);
                    plugin.getLogger().warning("Banwave: " + name + dev.prisma.ac.gui.Lang.t(" non bannato (resta in coda): ", " not banned (stays in the queue): ") + error);
                }
            }
        } finally {
            running = false;
            saveFile();
        }
        StringBuilder summary = new StringBuilder(dev.prisma.ac.gui.Lang.t("&6[Banwave] &7Ondata ", "&6[Banwave] &7Wave ") + by + ": &f" + banned.size() + dev.prisma.ac.gui.Lang.t(" &7bannati", " &7banned"));
        if (!banned.isEmpty()) {
            summary.append(" &8(").append(String.join(", ", banned)).append(")");
        }
        if (!already.isEmpty()) {
            summary.append(dev.prisma.ac.gui.Lang.t("&7; gia' bannati: &f", "&7; already banned: &f")).append(String.join(", ", already));
        }
        if (!expired.isEmpty()) {
            summary.append(dev.prisma.ac.gui.Lang.t("&7; scaduti (oltre 30 giorni in coda): &f", "&7; expired (over 30 days in the queue): &f")).append(String.join(", ", expired));
        }
        if (!failed.isEmpty()) {
            summary.append(dev.prisma.ac.gui.Lang.t("&7; &cnon riusciti, restano in coda: ", "&7; &cfailed, still in the queue: ")).append(String.join(", ", failed))
                    .append(dev.prisma.ac.gui.Lang.t(" &8(vedi log)", " &8(see log)"));
        }
        notifyStaff(Text.PREFIX + summary);
        if (!banned.isEmpty()) {
            plugin.getStaff().getDiscord().banwave(":rotating_light: **Banwave**: " + banned.size() + dev.prisma.ac.gui.Lang.t(" bannati (", " banned (")
                    + String.join(", ", banned) + ")");
            if (announce && message != null && !message.isBlank()) {
                String line = Text.color(message.replace("%count%", String.valueOf(banned.size()))
                        .replace("%players%", String.join(", ", banned)));
                for (Player player : Bukkit.getOnlinePlayers()) {
                    player.sendMessage(line);
                }
            }
        }
        return banned.size();
    }

    private String apply(StaffPunishments staff, BanwaveQueue.Entry entry, String name) {
        switch (entry.kind()) {
            case REASON: {
                PunishReason reason = staff.getReason(entry.reasonId());
                if (reason != null && reason.getType() == PunishReason.Type.BAN) {
                    return staff.apply(name, reason, "Banwave");
                }
                // reason removed or changed in the meantime: the text and duration
                // it had when it was queued (never a random permanent ban)
                plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Banwave: il motivo '", "Banwave: the reason '") + entry.reasonId() + dev.prisma.ac.gui.Lang.t("' non c'e' piu' (o non e' un", "' no longer exists (or is not a")
                        + dev.prisma.ac.gui.Lang.t(" ban): uso testo e durata salvati per ", " ban): using the saved text and duration for ") + name + ".");
                return staff.ban(name, entry.text().isEmpty() ? "Cheating" : entry.text(), entry.duration(),
                        "Banwave", entry.reasonId().isEmpty() ? "banwave" : entry.reasonId());
            }
            case COMMAND: {
                // 0.12.1 (security): a name like "@a" does not get into a console command
                String line = dev.prisma.ac.util.ConsoleCommands.withPlayer(entry.command(), name, plugin.getLogger(), "banwave");
                if (line == null) {
                    return dev.prisma.ac.gui.Lang.t("il nome '", "the name '") + name + dev.prisma.ac.gui.Lang.t("' non si puo' mettere in un comando della console", "' cannot be put in a console command");
                }
                if (line.startsWith("/")) {
                    line = line.substring(1);
                }
                return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), line) ? null
                        : dev.prisma.ac.gui.Lang.t("il comando '/", "the command '/") + line + dev.prisma.ac.gui.Lang.t("' non e' andato a buon fine", "' did not succeed");
            }
            case BAN:
            default:
                return staff.ban(name, entry.text().isEmpty() ? "Cheating" : entry.text(), entry.duration(),
                        "Banwave", "banwave");
        }
    }

    private String describePlain(BanwaveQueue.Entry entry) {
        return org.bukkit.ChatColor.stripColor(Text.color(describe(entry)));
    }

    /** A line in punishments.log, like the other automatic punishments. */
    private void logFile(String text) {
        plugin.getPunishments().log(java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " | " + text);
    }

    private void notifyStaff(String line) {
        String text = Text.color(line);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("prisma.banwave") || player.hasPermission("prisma.punish")) {
                player.sendMessage(text);
            }
        }
        plugin.getLogger().info(org.bukkit.ChatColor.stripColor(text));
    }

    // ------------------------------------------------------------------
    // /banwave
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String by = sender instanceof Player ? sender.getName() : "Console";
        String sub = args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "add": {
                if (args.length < 2) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /banwave add <giocatore> [motivo | durata testo | testo]", "&cUsage: /banwave add <player> [reason | duration text | text]"));
                    return true;
                }
                String target = args[1];
                if (!enabled) {
                    Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&cLa banwave e' spenta: accendila da /prisma settings -> Banwave.", "&cThe banwave is off: turn it on from /prisma settings -> Banwave."));
                    return true;
                }
                if (args.length == 2 && sender instanceof Player) {
                    if (!sender.hasPermission("prisma.punish")) {
                        Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&cServe prisma.punish per scegliere un motivo.", "&cYou need prisma.punish to choose a reason."));
                        return true;
                    }
                    // in game: the reason is picked from the menu
                    new dev.prisma.ac.gui.menu.ReasonPickerMenu(plugin, (Player) sender, null, reason -> {
                        if (reason.getType() != PunishReason.Type.BAN) {
                            Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&cNella banwave vanno solo i ban: scegli un motivo di tipo ban.", "&cOnly bans go in the banwave: choose a ban-type reason."));
                            return;
                        }
                        ((Player) sender).closeInventory();
                        result(sender, addManual(target, reason, "", 0L, by), target);
                    }).open();
                    return true;
                }
                PunishReason reason = null;
                String text = "Cheating";
                long duration = 0L;
                if (args.length > 2) {
                    reason = plugin.getStaff().getPunishments().getReason(args[2]);
                    // a ready-made reason: like /ban <player> <reason>; made-up text or duration: like /ban <player> 7d ...
                    String need = reason != null ? "prisma.punish" : "prisma.ban";
                    if (!sender.hasPermission(need)) {
                        Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&cServe ", "&cYou need ") + need + (reason != null ? "."
                                : dev.prisma.ac.gui.Lang.t(" per un motivo o una durata inventati: usa un motivo pronto.", " for a made-up reason or duration: use a ready-made reason.")));
                        return true;
                    }
                    if (reason != null && reason.getType() != PunishReason.Type.BAN) {
                        Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&cNella banwave vanno solo i ban: '", "&cOnly bans go in the banwave: '") + args[2] + dev.prisma.ac.gui.Lang.t("' e' ", "' is ")
                                + reason.getType().label() + ".");
                        return true;
                    }
                    if (reason == null) {
                        long parsed = Text.parseDuration(args[2]);
                        if (parsed >= 0L) {
                            duration = parsed;
                            text = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length))
                                    : "Cheating";
                        } else {
                            text = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                        }
                    }
                }
                result(sender, addManual(target, reason, text, duration, by), target);
                return true;
            }
            case "remove": {
                if (args.length < 2) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /banwave remove <giocatore>", "&cUsage: /banwave remove <player>"));
                    return true;
                }
                BanwaveQueue.Entry removed = remove(null, args[1]);
                if (removed != null) {
                    Audit.log(sender, dev.prisma.ac.log.StaffAudit.BANWAVE_REMOVE, removed.name(), "");
                }
                Text.prefixed(sender, removed == null ? "&7" + args[1] + dev.prisma.ac.gui.Lang.t(" non e' in coda.", " is not in the queue.")
                        : "&a" + removed.name() + dev.prisma.ac.gui.Lang.t(" tolto dalla coda.", " removed from the queue."));
                return true;
            }
            case "start": {
                if (queue.isEmpty()) {
                    Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&7La coda e' vuota: nessuno da bannare.", "&7The queue is empty: nobody to ban."));
                    return true;
                }
                int n = run(dev.prisma.ac.gui.Lang.t("lanciata da ", "launched by ") + by);
                Audit.log(sender, dev.prisma.ac.log.StaffAudit.BANWAVE_START, "-",
                        n + dev.prisma.ac.gui.Lang.t(" bannati", " banned"));
                if (!(sender instanceof Player)) {
                    Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&aOndata fatta: ", "&aWave done: ") + n + dev.prisma.ac.gui.Lang.t(" bannati.", " banned."));
                }
                return true;
            }
            case "clear": {
                int cleared = clear();
                Audit.log(sender, dev.prisma.ac.log.StaffAudit.BANWAVE_CLEAR, "-",
                        cleared + dev.prisma.ac.gui.Lang.t(" tolti", " removed"));
                Text.prefixed(sender, dev.prisma.ac.gui.Lang.t("&aCoda svuotata (", "&aQueue cleared (") + cleared + dev.prisma.ac.gui.Lang.t(" tolti). Nessuno e' stato bannato.", " removed). Nobody was banned."));
                return true;
            }
            case "list":
            default:
                Text.send(sender, "&6&lBanwave &7- " + (enabled ? dev.prisma.ac.gui.Lang.t("&aaccesa", "&aon") : dev.prisma.ac.gui.Lang.t("&cspenta", "&coff"))
                        + dev.prisma.ac.gui.Lang.t(" &7- prossima ondata: &f", " &7- next wave: &f") + (enabled ? nextRunText() : "-"));
                List<BanwaveQueue.Entry> list = queue.snapshot();
                if (list.isEmpty()) {
                    Text.send(sender, dev.prisma.ac.gui.Lang.t("&7Nessuno in coda.", "&7Nobody in the queue."));
                } else {
                    for (BanwaveQueue.Entry entry : list) {
                        Text.send(sender, "&8- &f" + entry.name() + " &7" + describe(entry)
                                + (entry.source().isEmpty() ? "" : " &8(" + entry.source() + ")"));
                    }
                }
                Text.send(sender, dev.prisma.ac.gui.Lang.t("&7/banwave add <giocatore> [motivo] | remove <giocatore> | start | clear", "&7/banwave add <player> [reason] | remove <player> | start | clear"));
                return true;
        }
    }

    private void result(CommandSender sender, String error, String target) {
        if (error != null) {
            Text.prefixed(sender, "&c" + error);
        } else if (!(sender instanceof Player) || !sender.hasPermission("prisma.punish")) {
            Text.prefixed(sender, "&a" + target + dev.prisma.ac.gui.Lang.t(" in coda per la banwave.", " queued for the banwave."));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(SUB);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("add")) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                options.add(player.getName());
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("remove")) {
            for (BanwaveQueue.Entry entry : queue.snapshot()) {
                options.add(entry.name());
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("add")) {
            for (PunishReason reason : plugin.getStaff().getPunishments().getReasons()) {
                if (reason.getType() == PunishReason.Type.BAN) {
                    options.add(reason.getId());
                }
            }
            options.addAll(Arrays.asList("1d", "7d", "30d", "perm"));
        } else {
            return Collections.emptyList();
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(prefix));
        return options;
    }
}
