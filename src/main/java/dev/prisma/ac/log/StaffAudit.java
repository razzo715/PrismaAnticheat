package dev.prisma.ac.log;

import dev.prisma.ac.data.CheckGate;
import dev.prisma.ac.gui.Lang;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * The staff audit log: who did what. Staff can be appointed without op ({@code /prisma staff add}), so the server
 * owner needs one place that says who banned, unbanned, exempted, appointed or changed a setting, and when.
 *
 * <h3>File</h3>
 * {@code staff-actions.log} in the plugin folder, one tab-separated line per action: date, who, action, target,
 * detail, UUID of who. It opens with a text editor; {@code /prisma audit} reads it filtered. Nothing in game deletes
 * it: only {@code keepDays} trims it, at startup. It never holds addresses or secrets: the callers pass names, and
 * configuration values go through the same masking as {@code config-changes.log}.
 *
 * <h3>Who calls it</h3>
 * Both platforms install one instance ({@link #install}); the hooks call the static {@link #log}, which does nothing
 * when none is installed (the benches) or the log is off. Exemptions asked by other plugins through the API are
 * not written one by one (a jump pad asks for one at every jump): {@link #apiExempt} adds them up per plugin and
 * writes a summary every {@code apiSummaryMinutes}; only an exemption from ALL checks of at least
 * {@code apiLongSeconds} gets a line of its own.
 *
 * <h3>Thread</h3>
 * {@link #log} can be called from any thread and only enqueues. A thread of its own writes to disk every two
 * seconds and does the reads, so a read always sees the actions just enqueued.
 */
public final class StaffAudit {

    public static final String FILE = DataFiles.STAFF_ACTIONS;

    // The action keys: written to the file as they are (stable, not translated), shown translated.
    public static final String BAN = "ban";
    public static final String KICK = "kick";
    public static final String WARN = "warn";
    public static final String UNBAN = "unban";
    public static final String BANWAVE_ADD = "banwave.add";
    public static final String BANWAVE_REMOVE = "banwave.remove";
    public static final String BANWAVE_START = "banwave.start";
    public static final String BANWAVE_CLEAR = "banwave.clear";
    public static final String STAFF_ADD = "staff.add";
    public static final String STAFF_REMOVE = "staff.remove";
    public static final String EXEMPT = "exempt";
    public static final String EXEMPT_OFF = "exempt.off";
    public static final String EXEMPT_API = "exempt.api";
    public static final String CONFIG = "config";
    public static final String RELOAD = "reload";
    public static final String FREEZE = "freeze";
    public static final String UNFREEZE = "unfreeze";
    public static final String VANISH = "vanish";
    public static final String UNVANISH = "unvanish";
    public static final String WATCH = "watch";
    public static final String UNWATCH = "unwatch";
    public static final String ALTS_FORGET = "alts.forget";
    public static final String TEST = "test";
    public static final String REPLAY = "replay";
    public static final String RECORD = "record";
    public static final String RECORD_STOP = "record.stop";

    /** Every action key, in the order of the list above (tab completion of {@code /prisma audit}). */
    public static final List<String> ACTIONS = List.of(BAN, KICK, WARN, UNBAN, BANWAVE_ADD, BANWAVE_REMOVE,
            BANWAVE_START, BANWAVE_CLEAR, STAFF_ADD, STAFF_REMOVE, EXEMPT, EXEMPT_OFF, EXEMPT_API, CONFIG, RELOAD,
            FREEZE, UNFREEZE, VANISH, UNVANISH, WATCH, UNWATCH, ALTS_FORGET, TEST, REPLAY, RECORD, RECORD_STOP);

    /** The file never grows past this many lines, even with {@code keepDays: 0} (the most recent are kept). */
    static final int MAX_LINES = 200_000;

    /** Configuration changes of one click written one per line; past this, one line says how many more. */
    public static final int CONFIG_LINES = 10;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd/MM HH:mm");
    private static final String NONE = "-";

    /** One action. {@code actorId} null = console, a plugin, or a name not online. */
    public record Entry(long time, String actor, UUID actorId, String action, String target, String detail) {
    }

    /** A page of results, most recent first. {@code filter} null = everything. */
    public record Page(String filter, List<Entry> entries, int total, int page, int pages) {
    }

    // ------------------------------------------------------------------
    // The installed log
    // ------------------------------------------------------------------

    private static volatile StaffAudit current;

    /** The platform installs its log at startup and removes it (null) on shutdown. */
    public static void install(StaffAudit audit) {
        current = audit;
    }

    /** The installed log, or null. */
    public static StaffAudit get() {
        return current;
    }

    /** An action by a staff member (or the console). Any thread; nothing happens without an installed log. */
    public static void log(String actor, UUID actorId, String action, String target, String detail) {
        StaffAudit audit = current;
        if (audit != null) {
            audit.record(new Entry(System.currentTimeMillis(), actor, actorId, action, target, detail));
        }
    }

    /**
     * An exemption asked by another plugin through the API. Any thread. Added to the plugin's summary; an exemption
     * from all checks of at least {@code apiLongSeconds} is written at once.
     */
    public static void apiExempt(String plugin, String player, String what, long millis) {
        StaffAudit audit = current;
        if (audit != null) {
            audit.onApiExempt(plugin, player, what, millis, System.currentTimeMillis());
        }
    }

    // ------------------------------------------------------------------
    // Instance
    // ------------------------------------------------------------------

    private final File file;
    private final Logger logger;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "PrismaAC-audit");
        thread.setDaemon(true);
        return thread;
    });
    private final Queue<String> pending = new ConcurrentLinkedQueue<>();
    private final Map<String, ApiTally> api = new ConcurrentHashMap<>();

    private volatile boolean enabled = true;
    private volatile int keepDays = 365;
    private volatile boolean discord = true;
    private volatile long apiLongMs = 60_000L;
    private volatile long apiSummaryMs = 600_000L;
    private volatile Consumer<String> notifier;
    private volatile long lastSummary = System.currentTimeMillis();

    public StaffAudit(File dataFolder, Logger logger) {
        this.file = DataFiles.pick(dataFolder, FILE);
        this.logger = logger;
    }

    /**
     * Reads the {@code audit} section (startup and reload).
     *
     * @param apiLongSeconds    API exemptions from all checks at least this long get a line of their own (0 = never)
     * @param apiSummaryMinutes the API summary is written every this many minutes
     */
    public void configure(boolean enabled, int keepDays, boolean discord, double apiLongSeconds,
                          double apiSummaryMinutes) {
        this.enabled = enabled;
        this.keepDays = Math.max(0, keepDays);
        this.discord = discord;
        this.apiLongMs = (long) (Math.max(0.0, apiLongSeconds) * 1000.0);
        this.apiSummaryMs = (long) (Math.max(1.0, apiSummaryMinutes) * 60_000.0);
        if (!enabled) {
            api.clear();
        }
    }

    /** Where risky actions are sent (Discord); null = nowhere. */
    public void setNotifier(Consumer<String> notifier) {
        this.notifier = notifier;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public File getFile() {
        return file;
    }

    /** On startup: trims the old lines, then writes every two seconds and sums up the API every minute. */
    public void start() {
        io.execute(() -> prune(System.currentTimeMillis()));
        io.scheduleWithFixedDelay(this::flushQuietly, 2L, 2L, TimeUnit.SECONDS);
        io.scheduleWithFixedDelay(() -> {
            try {
                summarizeApi(System.currentTimeMillis(), false);
            } catch (RuntimeException error) {
                logger.warning("Staff log: API summary failed: " + error);
            }
        }, 60L, 60L, TimeUnit.SECONDS);
    }

    /** An action. Any thread: it only enqueues (and hands a risky one to the notifier). */
    public void record(Entry entry) {
        if (!enabled || entry == null || entry.action() == null) {
            return;
        }
        pending.add(encode(entry));
        Consumer<String> sink = notifier;
        if (sink != null && discord && risky(entry)) {
            try {
                sink.accept(discordLine(entry));
            } catch (RuntimeException ignored) {
                // a notification never stops the log
            }
        }
    }

    /**
     * A page of the log, most recent first. {@code filter}: null = everything; an action key (or its group, such as
     * {@code banwave}) = that action; anything else = the name of whoever acted or of the target.
     */
    public CompletableFuture<Page> query(String filter, int page, int pageSize) {
        CompletableFuture<Page> result = new CompletableFuture<>();
        try {
            io.execute(() -> {
                try {
                    flush();
                    result.complete(read(filter, page, pageSize));
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException closed) {
            result.completeExceptionally(closed);
        }
        return result;
    }

    /** On shutdown: the pending API summary and the queue go to disk, then the thread stops. */
    public void shutdown() {
        try {
            io.execute(() -> {
                summarizeApi(System.currentTimeMillis(), true);
                flushQuietly();
            });
        } catch (RejectedExecutionException alreadyStopped) {
            return;
        }
        io.shutdown();
        try {
            io.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // Exemptions from the API
    // ------------------------------------------------------------------

    /** What one plugin asked since the last summary. */
    private static final class ApiTally {
        int count;
        long longest;
        final Set<String> players = new LinkedHashSet<>();
        final Map<String, Integer> perCheck = new LinkedHashMap<>();
    }

    void onApiExempt(String plugin, String player, String what, long millis, long now) {
        if (!enabled) {
            return;
        }
        String source = plugin == null || plugin.isBlank() ? "?" : plugin;
        String key = CheckGate.key(what);
        if (key.equals(CheckGate.ALL) && apiLongMs > 0L && millis >= apiLongMs) {
            record(new Entry(now, "API " + source, null, EXEMPT_API, player, CheckGate.ALL + " " + seconds(millis)));
            return;
        }
        ApiTally tally = api.computeIfAbsent(source, k -> new ApiTally());
        synchronized (tally) {
            tally.count++;
            tally.longest = Math.max(tally.longest, millis);
            if (tally.players.size() < 1000 && player != null) {
                tally.players.add(player);
            }
            if (tally.perCheck.size() < 50 || tally.perCheck.containsKey(key)) {
                tally.perCheck.merge(key, 1, Integer::sum);
            }
        }
    }

    /** One line per plugin with what it asked since the last summary (if the interval has passed, or forced). */
    void summarizeApi(long now, boolean force) {
        if (!force && now - lastSummary < apiSummaryMs) {
            return;
        }
        long since = lastSummary;
        lastSummary = now;
        for (String plugin : new ArrayList<>(api.keySet())) {
            ApiTally tally = api.remove(plugin);
            if (tally == null) {
                continue;
            }
            String detail;
            synchronized (tally) {
                if (tally.count == 0) {
                    continue;
                }
                StringBuilder checks = new StringBuilder();
                for (Map.Entry<String, Integer> e : tally.perCheck.entrySet()) {
                    checks.append(checks.length() == 0 ? "" : ", ").append(e.getKey()).append(' ').append(e.getValue());
                }
                detail = tally.count + Lang.t(" esenzioni in ", " exemptions in ") + Math.max(1L, (now - since) / 60_000L)
                        + Lang.t(" min su ", " min on ") + tally.players.size() + Lang.t(" giocatori (", " players (")
                        + checks + Lang.t("), la piu' lunga ", "), the longest ") + seconds(tally.longest);
            }
            if (enabled) {
                pending.add(encode(new Entry(now, "API " + plugin, null, EXEMPT_API, NONE, detail)));
            }
        }
    }

    // ------------------------------------------------------------------
    // Risky actions
    // ------------------------------------------------------------------

    /**
     * Sent to Discord too: appointments, exemptions from all checks, and changes to commands the console runs.
     * Punishments are not here: the Discord webhook already reports them on its own.
     */
    public static boolean risky(Entry e) {
        String action = e.action();
        String detail = e.detail() == null ? "" : e.detail();
        switch (action) {
            case STAFF_ADD:
            case STAFF_REMOVE:
                return true;
            case EXEMPT:
            case EXEMPT_API:
                return detail.startsWith(CheckGate.ALL + " ");
            case CONFIG: {
                // a command the console runs: punishment ladder steps, per-check punishments, and the external
                // ban plugin's commands of punishments.yml (external-commands.*, the switch included; comandi-esterni.*
                // in the lines of older builds)
                int colon = detail.indexOf(':');
                String path = (colon < 0 ? detail : detail.substring(0, colon)).toLowerCase(Locale.ROOT);
                String last = path.substring(path.lastIndexOf('.') + 1);
                return last.contains("command") || path.startsWith("external-commands.")
                        || path.startsWith("comandi-esterni.");
            }
            default:
                return false;
        }
    }

    static String discordLine(Entry e) {
        return ":shield: **" + e.actor() + "** " + label(e.action())
                + (isNone(e.target()) ? "" : " **" + e.target() + "**")
                + (e.detail() == null || e.detail().isEmpty() ? "" : " - " + e.detail());
    }

    // ------------------------------------------------------------------
    // Text for /prisma audit (both platforms)
    // ------------------------------------------------------------------

    public static String usage() {
        return Lang.t("&cUso: /prisma audit [staff|giocatore|azione] [pagina]",
                "&cUsage: /prisma audit [staff|player|action] [page]");
    }

    public static String off() {
        return Lang.t("&7Il registro dello staff e' spento (audit.enabled).",
                "&7The staff log is off (audit.enabled).");
    }

    public static String error(Throwable error) {
        return Lang.t("&cRegistro dello staff non leggibile: ", "&cCould not read the staff log: ") + error.getMessage();
    }

    public static String header(Page page) {
        return Lang.t("&8&m----------&r &bRegistro dello staff", "&8&m----------&r &bStaff log")
                + (page.filter() == null ? "" : " &7(" + page.filter() + ")") + " &8(" + page.total()
                + Lang.t(", pagina ", ", page ") + (page.page() + 1) + "/" + page.pages() + ") &8&m----------";
    }

    /** The line under the header when nothing matches, or null. */
    public static String empty(Page page) {
        if (page.total() > 0) {
            return null;
        }
        return page.filter() == null ? Lang.t("&7Nessuna azione registrata.", "&7No action recorded.")
                : Lang.t("&7Nessuna azione per ", "&7No action for ") + page.filter() + ".";
    }

    /** One action as a chat line. */
    public static String line(Entry e) {
        String color = risky(e) ? "&c" : "&e";
        return "&8" + Instant.ofEpochMilli(e.time()).atZone(ZoneId.systemDefault()).format(WHEN) + " &f" + e.actor()
                + " " + color + label(e.action()) + (isNone(e.target()) ? "" : " &f" + e.target())
                + (e.detail() == null || e.detail().isEmpty() ? "" : " &7" + e.detail());
    }

    /** Previous page, next page, remove the filter. */
    public static List<ToolText.Button> nav(Page page) {
        List<ToolText.Button> out = new ArrayList<>();
        String base = "/prisma audit " + (page.filter() == null ? "" : page.filter() + " ");
        if (page.page() > 0) {
            out.add(new ToolText.Button(Lang.t("&a[« Precedente] ", "&a[« Previous] "), base + page.page(),
                    Lang.t("&7Pagina ", "&7Page ") + page.page()));
        }
        if (page.page() + 1 < page.pages()) {
            out.add(new ToolText.Button(Lang.t("&a[Successiva »] ", "&a[Next »] "), base + (page.page() + 2),
                    Lang.t("&7Pagina ", "&7Page ") + (page.page() + 2)));
        }
        if (page.filter() != null) {
            out.add(new ToolText.Button(Lang.t("&e[Tutto] ", "&e[Everything] "), "/prisma audit",
                    Lang.t("&7Togli il filtro", "&7Remove the filter")));
        }
        return out;
    }

    /** The filter (null = none) and the page (from 0) of a {@code /prisma audit} request. */
    public record Query(String filter, int page) {
    }

    /** The arguments of {@code /prisma audit} from {@code from} on: a number is the page, anything else the filter. */
    public static Query parseQuery(String[] args, int from) {
        String filter = null;
        int page = 0;
        for (int i = from; i < args.length; i++) {
            try {
                page = Math.max(0, Integer.parseInt(args[i]) - 1);
            } catch (NumberFormatException notANumber) {
                filter = args[i].equals("*") || args[i].equalsIgnoreCase("all") || args[i].equalsIgnoreCase("tutto")
                        ? null : args[i];
            }
        }
        return new Query(filter, page);
    }

    /** The translated name of an action. */
    public static String label(String action) {
        switch (action) {
            case BAN: return Lang.t("ha bannato", "banned");
            case KICK: return Lang.t("ha espulso", "kicked");
            case WARN: return Lang.t("ha avvisato", "warned");
            case UNBAN: return Lang.t("ha sbannato", "unbanned");
            case BANWAVE_ADD: return Lang.t("ha messo in banwave", "queued for the banwave");
            case BANWAVE_REMOVE: return Lang.t("ha tolto dalla banwave", "removed from the banwave");
            case BANWAVE_START: return Lang.t("ha lanciato la banwave", "started the banwave");
            case BANWAVE_CLEAR: return Lang.t("ha svuotato la banwave", "cleared the banwave");
            case STAFF_ADD: return Lang.t("ha nominato staff", "appointed as staff");
            case STAFF_REMOVE: return Lang.t("ha tolto dallo staff", "removed from the staff");
            case EXEMPT: return Lang.t("ha esentato", "exempted");
            case EXEMPT_OFF: return Lang.t("ha tolto le esenzioni a", "removed the exemptions of");
            case EXEMPT_API: return Lang.t("esenzioni dall'API", "API exemptions");
            case CONFIG: return Lang.t("ha cambiato", "changed");
            case RELOAD: return Lang.t("ha ricaricato la config", "reloaded the config");
            case FREEZE: return Lang.t("ha bloccato", "froze");
            case UNFREEZE: return Lang.t("ha sbloccato", "released");
            case VANISH: return Lang.t("ha messo in vanish", "vanished");
            case UNVANISH: return Lang.t("ha tolto dal vanish", "unvanished");
            case WATCH: return Lang.t("sorveglia", "watches");
            case UNWATCH: return Lang.t("non sorveglia piu'", "stopped watching");
            case ALTS_FORGET: return Lang.t("ha cancellato le impronte di", "deleted the fingerprints of");
            case TEST: return Lang.t("ha provato", "tested");
            case REPLAY: return Lang.t("ha salvato il replay di", "saved the replay of");
            case RECORD: return Lang.t("ha avviato la registrazione di", "started recording");
            case RECORD_STOP: return Lang.t("ha fermato la registrazione di", "stopped recording");
            default: return action;
        }
    }

    // ------------------------------------------------------------------
    // On the log thread
    // ------------------------------------------------------------------

    private void flushQuietly() {
        try {
            flush();
        } catch (RuntimeException error) {
            logger.warning("Staff log: write failed: " + error);
        }
    }

    private void flush() {
        if (pending.isEmpty()) {
            return;
        }
        StringBuilder text = new StringBuilder();
        String line;
        while ((line = pending.poll()) != null) {
            text.append(line).append('\n');
        }
        File folder = file.getParentFile();
        if (folder != null && !folder.exists() && !folder.mkdirs()) {
            logger.warning(Lang.t("Registro dello staff: impossibile creare ", "Staff log: unable to create ")
                    + folder.getAbsolutePath());
            return;
        }
        try {
            Files.write(file.toPath(), text.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) {
            logger.warning(Lang.t("Registro dello staff: scrittura fallita: ", "Staff log: write failed: ")
                    + error.getMessage());
        }
    }

    private Page read(String filter, int page, int pageSize) throws IOException {
        List<Entry> matching = new ArrayList<>();
        if (file.exists()) {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                Entry e = decode(line);
                if (e != null && matches(e, filter)) {
                    matching.add(e);
                }
            }
        }
        Collections.reverse(matching);
        int size = Math.max(1, pageSize);
        int pages = Math.max(1, (matching.size() + size - 1) / size);
        int p = Math.max(0, Math.min(page, pages - 1));
        List<Entry> slice = matching.subList(Math.min(matching.size(), p * size),
                Math.min(matching.size(), p * size + size));
        return new Page(filter, new ArrayList<>(slice), matching.size(), p, pages);
    }

    /** An action key or its group ({@code banwave}), or whoever acted or was the target. */
    static boolean matches(Entry e, String filter) {
        if (filter == null) {
            return true;
        }
        String f = filter.toLowerCase(Locale.ROOT);
        String action = e.action().toLowerCase(Locale.ROOT);
        if (action.equals(f) || action.startsWith(f + ".")) {
            return true;
        }
        String actor = e.actor() == null ? "" : e.actor().toLowerCase(Locale.ROOT);
        return actor.equals(f) || actor.equals("api " + f) || f.equalsIgnoreCase(e.target());
    }

    /** Startup cleanup: lines older than keepDays, and the file never past MAX_LINES. */
    void prune(long now) {
        if (!file.exists()) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            long cutoff = keepDays > 0 ? now - keepDays * 86_400_000L : Long.MIN_VALUE;
            List<String> kept = new ArrayList<>(lines.size());
            for (String line : lines) {
                Entry e = decode(line);
                // a line that cannot be read is kept: the file is evidence, it is never thrown away by mistake
                if (e == null ? !line.isBlank() : e.time() >= cutoff) {
                    kept.add(line);
                }
            }
            if (kept.size() > MAX_LINES) {
                kept = new ArrayList<>(kept.subList(kept.size() - MAX_LINES, kept.size()));
            }
            if (kept.size() != lines.size()) {
                Files.write(file.toPath(), kept, StandardCharsets.UTF_8);
                logger.info(Lang.t("Registro dello staff: ", "Staff log: ") + (lines.size() - kept.size())
                        + Lang.t(" righe vecchie cancellate.", " old lines deleted."));
            }
        } catch (IOException error) {
            logger.warning(Lang.t("Registro dello staff: pulizia fallita: ", "Staff log: cleanup failed: ")
                    + error.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Line format
    // ------------------------------------------------------------------

    static String encode(Entry e) {
        String when = Instant.ofEpochMilli(e.time()).atZone(ZoneId.systemDefault()).format(STAMP);
        return when + "\t" + clean(e.actor()) + "\t" + clean(e.action()) + "\t" + clean(e.target()) + "\t"
                + clean(e.detail()) + "\t" + (e.actorId() == null ? NONE : e.actorId().toString());
    }

    static Entry decode(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length < 6) {
            return null;
        }
        try {
            long time = LocalDateTime.parse(parts[0], STAMP).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            UUID id = parts[5].equals(NONE) || parts[5].isEmpty() ? null : UUID.fromString(parts[5].trim());
            return new Entry(time, parts[1], id, parts[2], parts[3], parts[4].equals(NONE) ? "" : parts[4]);
        } catch (DateTimeParseException | IllegalArgumentException broken) {
            return null;
        }
    }

    private static String clean(String text) {
        if (text == null || text.isEmpty()) {
            return NONE;
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            out.append(c == '\t' || c == '\n' || c == '\r' ? ' ' : c);
        }
        return out.toString();
    }

    private static boolean isNone(String text) {
        return text == null || text.isEmpty() || text.equals(NONE);
    }

    /**
     * A configuration value for the detail column, as {@code config-changes.log} writes it: secrets (webhooks,
     * tokens, passwords) hidden, long text cut.
     */
    public static String shown(String path, String value) {
        if (value == null) {
            return Lang.t("(vuoto)", "(empty)");
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("webhook") || lower.contains("token") || lower.contains("password")
                || lower.contains("secret")) {
            return Lang.t("(nascosto)", "(hidden)");
        }
        return value.length() > 60 ? value.substring(0, 57) + "..." : value;
    }

    /** A duration for the detail column: "30 s", "1.5 s". */
    public static String seconds(long millis) {
        double s = millis / 1000.0;
        return (s == Math.rint(s) ? String.valueOf((long) s) : String.format(Locale.ROOT, "%.1f", s)) + " s";
    }
}
