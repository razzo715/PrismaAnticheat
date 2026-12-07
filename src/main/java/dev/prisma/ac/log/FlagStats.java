package dev.prisma.ac.log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Health of the checks on real players: how many flags per hour and, above all,
 * HOW MANY different PLAYERS each one flags out of how many were online. A check
 * that flags 20% of the server has not found 20% cheaters: it is badly
 * tuned (or there is a plugin doing something the check does not know about).
 *
 * The data lives in memory in 5-minute blocks for the last 24 hours (it
 * starts over at startup).
 *
 * <h3>0.12.1: true / false</h3>
 * On alerts the staff votes: {@code [V]} the alert was right, {@code [F]} it was
 * a false positive ({@code /prisma vero}, {@code /prisma fp}). The votes stay
 * on file ({@code flags/verdicts.log}; the old {@code false-positives.log}
 * count as "false") and give the PRECISION of every check: out of how many judged
 * alerts, how many were right. Also split by signal (the word before
 * the colon in the detail: "C:", "flight:"), so you can see which part of
 * a check is wrong. {@link Tuning} turns it into threshold suggestions.
 * The same staff member voting twice on the same alert within a minute: the
 * last vote counts (if they changed their mind) or nothing (if they clicked twice).
 *
 * Everything from the main thread, except writing the file.
 */
public final class FlagStats {

    public static final long BUCKET_MS = 5 * 60_000L;
    private static final int BUCKETS = 24 * 12 + 1;
    private static final long DAY_MS = 24 * 3_600_000L;
    /** Two votes by the same staff member on the same player and check within this time: the same alert. */
    private static final long SAME_ALERT_MS = 60_000L;

    /** One row of the table: a check in the chosen window. */
    public record Row(String check, String category, int flags, int players, int online, int fpWindow,
                      int fpTotal, int tpWindow, int tpTotal) {

        /** Percentage of the online players flagged. */
        public double percent() {
            return online <= 0 ? 0.0 : players * 100.0 / online;
        }

        /** Precision from all-time votes (NaN without votes). */
        public double precision() {
            int votes = tpTotal + fpTotal;
            return votes == 0 ? Double.NaN : tpTotal / (double) votes;
        }
    }

    /** A staff vote on an alert: right (true positive) or wrong (false positive). */
    public record Vote(long time, String staff, String player, String check, String info, boolean right) {
    }

    /** The precision of a check (or of one of its signals). */
    public record Precision(String check, String signal, int right, int wrong) {

        public int votes() {
            return right + wrong;
        }

        public double value() {
            return votes() == 0 ? Double.NaN : right / (double) votes();
        }
    }

    private static final class Bucket {
        final long start;
        final Map<String, int[]> flags = new HashMap<>();
        final Map<String, Set<UUID>> players = new HashMap<>();
        final Set<UUID> online = new HashSet<>();

        Bucket(long start) {
            this.start = start;
        }
    }

    private final Deque<Bucket> buckets = new ArrayDeque<>();
    private final Map<String, String> categories = new HashMap<>();
    /** check -> {right, wrong}, all-time */
    private final Map<String, int[]> totals = new HashMap<>();
    /** check + TAB + signal -> {right, wrong}, all-time */
    private final Map<String, int[]> signals = new HashMap<>();
    /** the votes of the last 24 hours (windows and double clicks) */
    private final List<Vote> recent = new ArrayList<>();
    /** Last detail per player and check: the vote attaches it. */
    private final Map<UUID, Map<String, String>> lastInfo = new HashMap<>();
    private final File fpFile;
    private final File votesFile;
    private long startedAt;

    /**
     * @param fpFile the old false positives file (null = in memory only, for the bench); the new votes
     *               go into {@code verdicts.log} next to it
     */
    public FlagStats(File fpFile) {
        this.fpFile = fpFile;
        this.votesFile = fpFile == null ? null : DataFiles.pick(fpFile.getParentFile(), DataFiles.VERDICTS);
    }

    /** At startup: reads the votes already given (old false positives included). */
    public void load(long now) {
        startedAt = now;
        totals.clear();
        signals.clear();
        recent.clear();
        List<Vote> all = new ArrayList<>();
        for (File file : new File[]{fpFile, votesFile}) {
            if (file == null || !file.exists()) {
                continue;
            }
            try {
                for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                    Vote v = decode(line);
                    if (v != null) {
                        all.add(v);
                    }
                }
            } catch (IOException ignored) {
                // start over from zero: they are statistics
            }
        }
        all.sort(Comparator.comparingLong(Vote::time));
        for (Vote v : all) {
            apply(v);
        }
        recent.removeIf(v -> now - v.time() > DAY_MS);
    }

    /** A flag (main thread). */
    public void onFlag(String check, String category, UUID player, String info, long now) {
        Bucket b = current(now);
        b.flags.computeIfAbsent(check, k -> new int[1])[0]++;
        b.players.computeIfAbsent(check, k -> new HashSet<>()).add(player);
        b.online.add(player);
        categories.put(check, category);
        lastInfo.computeIfAbsent(player, k -> new HashMap<>()).put(check, info);
    }

    /** Who is online now (main thread, every minute): the denominator of the percentage. */
    public void sampleOnline(Iterable<UUID> online, long now) {
        Bucket b = current(now);
        for (UUID uuid : online) {
            b.online.add(uuid);
        }
    }

    public void forget(UUID player) {
        lastInfo.remove(player);
    }

    /** The last detail of a check on a player (for the vote). */
    public String lastInfo(UUID player, String check) {
        Map<String, String> map = lastInfo.get(player);
        return map == null ? null : map.get(check);
    }

    /** The [F] vote: false positive. See {@link #vote}. */
    public String markFalsePositive(String staff, String player, String check, String info, long now) {
        return vote(staff, player, check, info, false, now);
    }

    /** The [V] vote: the alert was right. See {@link #vote}. */
    public String markTrue(String staff, String player, String check, String info, long now) {
        return vote(staff, player, check, info, true, now);
    }

    /**
     * A staff vote. Returns the line to write to the file (the caller writes it, off the main thread) or
     * null if the same staff member already gave the SAME vote on the same alert less than a minute ago.
     */
    public String vote(String staff, String player, String check, String info, boolean right, long now) {
        Vote previous = sameAlert(staff, player, check, now);
        if (previous != null && previous.right() == right) {
            return null;
        }
        Vote v = new Vote(now, clean(staff), clean(player), clean(check).toLowerCase(Locale.ROOT),
                info == null ? "-" : clean(info), right);
        apply(v);
        return encode(v);
    }

    /** The vote enters the counts; on a change of mind about a vote under a minute old, that one is removed. */
    private void apply(Vote v) {
        Vote previous = sameAlert(v.staff(), v.player(), v.check(), v.time());
        if (previous != null) {
            if (previous.right() == v.right()) {
                return; // double click
            }
            recent.remove(previous);
            count(previous, -1);
        }
        recent.add(v);
        count(v, +1);
    }

    private Vote sameAlert(String staff, String player, String check, long now) {
        for (int i = recent.size() - 1; i >= 0; i--) {
            Vote v = recent.get(i);
            if (now - v.time() > SAME_ALERT_MS) {
                break;
            }
            if (v.staff().equals(staff) && v.player().equalsIgnoreCase(player) && v.check().equalsIgnoreCase(check)) {
                return v;
            }
        }
        return null;
    }

    private void count(Vote v, int delta) {
        int slot = v.right() ? 0 : 1;
        totals.computeIfAbsent(v.check(), k -> new int[2])[slot] += delta;
        signals.computeIfAbsent(v.check() + "\t" + signal(v.info()), k -> new int[2])[slot] += delta;
    }

    /**
     * The signal of a detail: the word before the colon if it is short ("C: faccia nascosta" -> "C",
     * "flight: volo" -> "flight", "A: knockback" -> "A"), otherwise "-".
     */
    public static String signal(String info) {
        if (info == null) {
            return "-";
        }
        String t = info.trim();
        int colon = t.indexOf(':');
        if (colon <= 0 || colon > 16) {
            return "-";
        }
        String word = t.substring(0, colon).trim();
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '-') {
                return "-";
            }
        }
        return word.isEmpty() ? "-" : word;
    }

    /** Writes a vote line (from any thread, not from the main one). */
    public void append(String line) {
        if (votesFile == null || line == null) {
            return;
        }
        try {
            File parent = votesFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.write(votesFile.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // it stays in the in-memory count
        }
    }

    /**
     * The table for the window {@code windowMs} (1 hour, 6, 24), starting from the check
     * that flags the most. Only the checks that flagged something or have
     * votes.
     */
    public List<Row> rows(long windowMs, long now) {
        prune(now);
        long from = now - windowMs;
        Map<String, Integer> flags = new HashMap<>();
        Map<String, Set<UUID>> players = new HashMap<>();
        Set<UUID> online = new HashSet<>();
        for (Bucket b : buckets) {
            if (b.start + BUCKET_MS <= from) {
                continue;
            }
            online.addAll(b.online);
            for (Map.Entry<String, int[]> e : b.flags.entrySet()) {
                flags.merge(e.getKey(), e.getValue()[0], Integer::sum);
            }
            for (Map.Entry<String, Set<UUID>> e : b.players.entrySet()) {
                players.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
            }
        }
        Map<String, int[]> window = new HashMap<>();
        for (Vote v : recent) {
            if (v.time() >= from) {
                window.computeIfAbsent(v.check(), k -> new int[2])[v.right() ? 0 : 1]++;
            }
        }
        Set<String> names = new HashSet<>(flags.keySet());
        names.addAll(window.keySet());
        List<Row> rows = new ArrayList<>();
        for (String name : names) {
            int[] w = window.getOrDefault(name, new int[2]);
            int[] t = totals.getOrDefault(name, new int[2]);
            rows.add(new Row(name, categories.getOrDefault(name, "?"), flags.getOrDefault(name, 0),
                    players.getOrDefault(name, Set.of()).size(), online.size(), w[1], t[1], w[0], t[0]));
        }
        rows.sort((a, b) -> a.flags() != b.flags() ? Integer.compare(b.flags(), a.flags())
                : a.check().compareTo(b.check()));
        return rows;
    }

    /** The precision of every voted check (all-time), worst first. */
    public List<Precision> precision() {
        List<Precision> out = new ArrayList<>();
        for (Map.Entry<String, int[]> e : totals.entrySet()) {
            if (e.getValue()[0] + e.getValue()[1] > 0) {
                out.add(new Precision(e.getKey(), null, e.getValue()[0], e.getValue()[1]));
            }
        }
        out.sort(Comparator.comparingDouble(Precision::value).thenComparing(Precision::check));
        return out;
    }

    /** The precision of every signal of a check (all-time), most wrong first. */
    public List<Precision> signals(String check) {
        Map<String, Precision> out = new TreeMap<>();
        String prefix = check.toLowerCase(Locale.ROOT) + "\t";
        for (Map.Entry<String, int[]> e : signals.entrySet()) {
            if (e.getKey().startsWith(prefix) && e.getValue()[0] + e.getValue()[1] > 0) {
                String s = e.getKey().substring(prefix.length());
                out.put(s, new Precision(check, s, e.getValue()[0], e.getValue()[1]));
            }
        }
        List<Precision> list = new ArrayList<>(out.values());
        list.sort((a, b) -> b.wrong() != a.wrong() ? Integer.compare(b.wrong(), a.wrong()) : a.signal().compareTo(b.signal()));
        return list;
    }

    /** How many ms of data are really in the window (after a restart, less than an hour). */
    public long coveredMs(long windowMs, long now) {
        return Math.min(windowMs, Math.max(0L, now - startedAt));
    }

    /** Total false positives of a check (including from previous days). */
    public int falsePositives(String check) {
        int[] t = totals.get(check.toLowerCase(Locale.ROOT));
        return t == null ? 0 : t[1];
    }

    /** Total correct alerts of a check. */
    public int truePositives(String check) {
        int[] t = totals.get(check.toLowerCase(Locale.ROOT));
        return t == null ? 0 : t[0];
    }

    private Bucket current(long now) {
        long start = now - Math.floorMod(now, BUCKET_MS);
        Bucket last = buckets.peekLast();
        if (last == null || last.start != start) {
            last = new Bucket(start);
            buckets.addLast(last);
            prune(now);
        }
        return last;
    }

    private void prune(long now) {
        while (buckets.size() > BUCKETS
                || (!buckets.isEmpty() && buckets.peekFirst().start + BUCKETS * BUCKET_MS < now)) {
            buckets.removeFirst();
        }
        recent.removeIf(v -> now - v.time() > DAY_MS);
    }

    /** time, staff, player, check, V|F, detail. */
    static String encode(Vote v) {
        return v.time() + "\t" + clean(v.staff()) + "\t" + clean(v.player()) + "\t" + clean(v.check()) + "\t"
                + (v.right() ? "V" : "F") + "\t" + clean(v.info());
    }

    /** Also the lines of the old falsi-positivi.log (5 fields, without V/F): they count as "false". */
    static Vote decode(String line) {
        String[] p = line == null ? new String[0] : line.split("\t", 6);
        if (p.length < 5) {
            return null;
        }
        try {
            long time = Long.parseLong(p[0]);
            if (p.length == 6 && (p[4].equals("V") || p[4].equals("F"))) {
                return new Vote(time, p[1], p[2], p[3].toLowerCase(Locale.ROOT), p[5], p[4].equals("V"));
            }
            String info = p.length == 6 ? p[4] + " " + p[5] : p[4];
            return new Vote(time, p[1], p[2], p[3].toLowerCase(Locale.ROOT), info, false);
        } catch (NumberFormatException broken) {
            return null;
        }
    }

    private static String clean(String text) {
        return text == null ? "-" : text.replace('\t', ' ').replace('\n', ' ');
    }
}
