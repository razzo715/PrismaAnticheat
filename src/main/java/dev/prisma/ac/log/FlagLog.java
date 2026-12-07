package dev.prisma.ac.log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * The flag history, on file: it survives quitting and restarts, and
 * can be looked up for offline players too ({@code /prisma logs}).
 *
 * <h3>How it is built</h3>
 * One file per player, {@code flags/<uuid>.log}, one tab-separated line per
 * flag: time, check, category, VL, ping, world, detail. This way a player's
 * history is read by opening a single file, even after months, and the
 * file can also be opened with a text editor. {@code flags/names.txt}
 * maps names to UUIDs (someone who changes name stays the same).
 *
 * No database: no drivers to look for (Spigot, Paper and future versions
 * remove them and add them back), nothing to configure, and the files can
 * be copied and deleted by hand.
 *
 * <h3>Thread</h3>
 * {@link #record} can be called from any thread and only enqueues. A thread
 * of its own writes to disk every few seconds and does the reads: writing
 * and reading never overlap, and a read always also sees the flags just
 * enqueued.
 *
 * <h3>Cleanup</h3>
 * On startup, lines older than {@code keepDays} days are removed, and
 * a file never exceeds {@code maxLinesPerPlayer} lines (it keeps the most
 * recent ones): someone cheating for hours does not fill the disk.
 */
public final class FlagLog {

    /** One line of the history. */
    public record Entry(long time, String check, String category, double vl, int ping, String world, String info) {
    }

    /** A page of results, most recent first. */
    public record Page(String name, UUID uuid, List<Entry> entries, int total, int page, int pages,
                       Map<String, Integer> perCheck, long first, long last) {
    }

    private record Pending(UUID uuid, String line) {
    }

    private final File folder;
    private final Logger logger;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "PrismaAC-flaglog");
        thread.setDaemon(true);
        return thread;
    });
    private final Queue<Pending> pending = new ConcurrentLinkedQueue<>();
    /** lowercase name -> uuid, and the last name seen for each uuid. */
    private final Map<String, UUID> byName = new ConcurrentHashMap<>();
    private final Map<UUID, String> nameOf = new ConcurrentHashMap<>();
    private final Queue<String> newNames = new ConcurrentLinkedQueue<>();

    private volatile boolean enabled = true;
    private volatile int keepDays = 30;
    private volatile int maxLinesPerPlayer = 20_000;

    public FlagLog(File dataFolder, Logger logger) {
        this.folder = new File(dataFolder, DataFiles.FLAGS);
        this.logger = logger;
    }

    public void configure(boolean enabled, int keepDays, int maxLinesPerPlayer) {
        this.enabled = enabled;
        this.keepDays = Math.max(0, keepDays);
        this.maxLinesPerPlayer = Math.max(100, maxLinesPerPlayer);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** On startup: known names and cleanup of old files (on the log thread). */
    public void start() {
        io.execute(() -> {
            loadNames();
            prune(System.currentTimeMillis());
        });
    }

    /** A flag. From any thread: it just enqueues. */
    public void record(UUID uuid, String name, Entry entry) {
        if (!enabled || uuid == null) {
            return;
        }
        remember(uuid, name);
        pending.add(new Pending(uuid, encode(entry)));
    }

    /** The name of a player seen at least once (for offline players). */
    public void remember(UUID uuid, String name) {
        if (uuid == null || name == null) {
            return;
        }
        String previous = nameOf.put(uuid, name);
        if (!name.equals(previous)) {
            byName.put(name.toLowerCase(Locale.ROOT), uuid);
            newNames.add(name + "\t" + uuid);
        }
    }

    /** The UUID of a name seen in the flags, or null. */
    public UUID uuidOf(String name) {
        return name == null ? null : byName.get(name.toLowerCase(Locale.ROOT));
    }

    public String nameOf(UUID uuid) {
        return nameOf.get(uuid);
    }

    /** Writes what is in the queue to disk (periodic task). */
    public void flushAsync() {
        if (!pending.isEmpty() || !newNames.isEmpty()) {
            io.execute(this::flush);
        }
    }

    /**
     * A page of a player's history, starting from the most recent flag.
     * {@code check} null = all checks; it can also be filtered by category.
     * {@code page} starts from 0.
     */
    public CompletableFuture<Page> query(UUID uuid, String check, int page, int pageSize) {
        CompletableFuture<Page> result = new CompletableFuture<>();
        io.execute(() -> {
            try {
                flush();
                result.complete(read(uuid, check, page, pageSize));
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    /** On shutdown: writes everything and stops the thread. */
    public void shutdown() {
        io.execute(this::flush);
        io.shutdown();
        try {
            io.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // On the log thread
    // ------------------------------------------------------------------

    private void flush() {
        if (pending.isEmpty() && newNames.isEmpty()) {
            return;
        }
        if (!folder.exists() && !folder.mkdirs()) {
            logger.warning(dev.prisma.ac.gui.Lang.t("Registro dei flag: impossibile creare ", "Flag log: unable to create ") + folder.getAbsolutePath());
            pending.clear();
            return;
        }
        Map<UUID, StringBuilder> byPlayer = new LinkedHashMap<>();
        Pending p;
        while ((p = pending.poll()) != null) {
            byPlayer.computeIfAbsent(p.uuid(), k -> new StringBuilder()).append(p.line()).append('\n');
        }
        for (Map.Entry<UUID, StringBuilder> e : byPlayer.entrySet()) {
            append(new File(folder, e.getKey() + ".log"), e.getValue().toString());
        }
        StringBuilder names = new StringBuilder();
        String n;
        while ((n = newNames.poll()) != null) {
            names.append(n).append('\n');
        }
        if (names.length() > 0) {
            append(DataFiles.pick(folder, DataFiles.FLAG_NAMES), names.toString());
        }
    }

    private void append(File file, String text) {
        try {
            Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) {
            logger.warning(dev.prisma.ac.gui.Lang.t("Registro dei flag: scrittura fallita su ", "Flag log: write failed on ") + file.getName() + ": " + error.getMessage());
        }
    }

    private void loadNames() {
        File file = DataFiles.pick(folder, DataFiles.FLAG_NAMES);
        if (!file.exists()) {
            return;
        }
        try {
            Map<String, UUID> names = new HashMap<>();
            Map<UUID, String> latest = new HashMap<>();
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab <= 0) {
                    continue;
                }
                try {
                    UUID uuid = UUID.fromString(line.substring(tab + 1).trim());
                    String name = line.substring(0, tab);
                    // the last line for a name wins (whoever took it later)
                    names.put(name.toLowerCase(Locale.ROOT), uuid);
                    latest.put(uuid, name);
                } catch (IllegalArgumentException ignored) {
                    // corrupted line: skipped
                }
            }
            // the one seen in this session (already in memory) takes precedence over the file
            names.forEach(byName::putIfAbsent);
            latest.forEach(nameOf::putIfAbsent);
        } catch (IOException error) {
            logger.warning(dev.prisma.ac.gui.Lang.t("Registro dei flag: ", "Flag log: ") + file.getName() + dev.prisma.ac.gui.Lang.t(" non letto: ", " not read: ") + error.getMessage());
        }
    }

    private Page read(UUID uuid, String check, int page, int pageSize) throws IOException {
        File file = new File(folder, uuid + ".log");
        List<Entry> all = new ArrayList<>();
        if (file.exists()) {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                Entry entry = decode(line);
                if (entry != null) {
                    all.add(entry);
                }
            }
        }
        Map<String, Integer> perCheck = new HashMap<>();
        long first = 0L;
        long last = 0L;
        for (Entry e : all) {
            perCheck.merge(e.check(), 1, Integer::sum);
            first = first == 0L ? e.time() : Math.min(first, e.time());
            last = Math.max(last, e.time());
        }
        List<Entry> matching = new ArrayList<>();
        String filter = check == null ? null : check.toLowerCase(Locale.ROOT);
        for (Entry e : all) {
            if (filter == null || e.check().equalsIgnoreCase(filter) || e.category().equalsIgnoreCase(filter)) {
                matching.add(e);
            }
        }
        Collections.reverse(matching);
        int size = Math.max(1, pageSize);
        int pages = Math.max(1, (matching.size() + size - 1) / size);
        int p = Math.max(0, Math.min(page, pages - 1));
        List<Entry> slice = matching.subList(Math.min(matching.size(), p * size),
                Math.min(matching.size(), p * size + size));
        Map<String, Integer> sorted = new LinkedHashMap<>();
        perCheck.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return new Page(nameOf.getOrDefault(uuid, uuid.toString()), uuid, new ArrayList<>(slice), matching.size(),
                p, pages, sorted, first, last);
    }

    /**
     * Cleanup: lines that are too old and files that are too long, in the players' logs only. flags/ also holds the
     * staff's votes, the reports and the old false positives file: their lines are not flag lines, so the cleanup
     * would empty them.
     */
    void prune(long now) {
        File[] files = folder.listFiles((dir, name) -> isPlayerLog(name));
        if (files == null) {
            return;
        }
        long cutoff = keepDays > 0 ? now - keepDays * 86_400_000L : Long.MIN_VALUE;
        int removedFiles = 0;
        for (File file : files) {
            try {
                if (keepDays > 0 && file.lastModified() < cutoff) {
                    if (file.delete()) {
                        removedFiles++;
                    }
                    continue;
                }
                List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
                List<String> kept = new ArrayList<>(lines.size());
                for (String line : lines) {
                    Entry e = decode(line);
                    if (e != null && e.time() >= cutoff) {
                        kept.add(line);
                    }
                }
                if (kept.size() > maxLinesPerPlayer) {
                    kept = new ArrayList<>(kept.subList(kept.size() - maxLinesPerPlayer, kept.size()));
                }
                if (kept.size() != lines.size()) {
                    Files.write(file.toPath(), kept, StandardCharsets.UTF_8);
                }
            } catch (IOException error) {
                logger.warning(dev.prisma.ac.gui.Lang.t("Registro dei flag: pulizia di ", "Flag log: cleanup of ") + file.getName() + dev.prisma.ac.gui.Lang.t(" fallita: ", " failed: ") + error.getMessage());
            }
        }
        if (removedFiles > 0) {
            logger.info(dev.prisma.ac.gui.Lang.t("Registro dei flag: ", "Flag log: ") + removedFiles + dev.prisma.ac.gui.Lang.t(" file piu' vecchi di ", " files older than ") + keepDays
                    + dev.prisma.ac.gui.Lang.t(" giorni cancellati.", " days deleted."));
        }
    }

    /** A player's flag log: {@code <uuid>.log}, as {@link #flush()} names it. */
    private static boolean isPlayerLog(String fileName) {
        if (!fileName.endsWith(".log")) {
            return false;
        }
        String base = fileName.substring(0, fileName.length() - 4);
        try {
            return UUID.fromString(base).toString().equalsIgnoreCase(base);
        } catch (IllegalArgumentException notUuid) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Line format
    // ------------------------------------------------------------------

    static String encode(Entry e) {
        return e.time() + "\t" + clean(e.check()) + "\t" + clean(e.category()) + "\t"
                + String.format(Locale.ROOT, "%.1f", e.vl()) + "\t" + e.ping() + "\t" + clean(e.world())
                + "\t" + clean(e.info());
    }

    static Entry decode(String line) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        String[] p = line.split("\t", 7);
        if (p.length < 7) {
            return null;
        }
        try {
            return new Entry(Long.parseLong(p[0]), p[1], p[2], Double.parseDouble(p[3]), Integer.parseInt(p[4]),
                    p[5], p[6]);
        } catch (NumberFormatException broken) {
            return null;
        }
    }

    private static String clean(String text) {
        if (text == null) {
            return "-";
        }
        return text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
